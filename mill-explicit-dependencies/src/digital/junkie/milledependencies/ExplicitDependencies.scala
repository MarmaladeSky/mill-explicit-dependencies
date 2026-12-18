/*
 * Copyright 2026 David Akermann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Portions of this code are derived from sbt-explicit-dependencies
 * (https://github.com/cb372/sbt-explicit-dependencies)
 * Licensed under the Apache License 2.0.
 */

package digital.junkie.milledependencies
import mill.*
import sbt.internal.inc.Analysis
import sbt.internal.inc.consistent.ConsistentFileAnalysisStore
import xsbti.compile.analysis.ReadWriteMappers
import mill.javalib.Dep
import java.io.File
import scala.xml.XML
import mill.javalib.Lib
import mill.api.daemon.Result
import mill.api.daemon.Logger
import mill.api.MappedRoots

final case class Dependency(
    organization: String,
    fullName: String,
    classifier: Option[String],
    version: String,
    presentation: String
) {

  override def equals(obj: Any): Boolean = {
    obj match {
      case o: Dependency =>
        o.organization == organization &&
        o.fullName == fullName &&
        o.version == version &&
        o.classifier == classifier
      case _ =>
        false
    }
  }

  override def hashCode(): Int = {
    (organization, fullName, classifier, version).hashCode()
  }

}

object Dependency {

  implicit val rw: upickle.default.ReadWriter[Dependency] =
    upickle.default.macroRW

}

sealed trait Report

final case class UnusedReport(
    dependencies: Set[Dependency],
    modules: Set[String]
) extends Report

final case class UndeclaredReport(
    dependencies: Set[Dependency],
    modules: Set[String]
) extends Report

object Report {

  implicit val r: upickle.default.Reader[Report] =
    upickle.default.Reader.derived[Report]

  implicit val w: upickle.default.Writer[Report] =
    upickle.default.Writer.derived[Report]

}

trait ExplicitDependencies extends mill.scalalib.ScalaModule {

  private def versionCompatibilityWarning: Option[String] = {
    val pluginVersion =
      digital.junkie.milledependencies.BuildInfo.version.split("[-.]")
    val runtimeVersion = mill.api.BuildInfo.millVersion.split("[-.]")
    val expectedMillVersion = pluginVersion.take(3)
    val versionMatch = runtimeVersion
      .zip(pluginVersion)
      .takeWhile(_ == _)
      .length

    val invalidMatch = pluginVersion.length >= 3 &&
      runtimeVersion.length >= 3 &&
      versionMatch < 3

    Option.when(invalidMatch) {
      s"mill-explicit-dependencies was compiled for Mill ${expectedMillVersion.mkString(".")} " +
        s"but running on Mill ${runtimeVersion.mkString(".")}. " +
        s"This may cause binary incompatibility in transitive dependencies. " +
        s"Consider using ${runtimeVersion.take(3).mkString(".")} version of plugin. " +
        "You can also declare plugin as 'digital.junkie::mill-explicit-dependencies:$MILL_VERSION'."
    }
  }

  private def scalaBinaryVersionOf(sv: String): String = {
    if (sv.startsWith("3.")) "3"
    else sv.split('.').take(2).mkString(".")
  }

  private def makeDependency(
      organization: String,
      name: String,
      classifier: Option[String],
      version: String,
      sv: String
  ): Dependency = {
    val sbv = scalaBinaryVersionOf(sv)
    if (name.endsWith(s"_$sbv")) {
      val baseName = name.dropRight(sbv.length + 1)
      Dependency(
        organization,
        name,
        classifier,
        version,
        s"$organization::$baseName:$version" + classifier
          .map(c => s";classifier=$c")
          .getOrElse("")
      )
    } else {
      Dependency(
        organization,
        name,
        classifier,
        version,
        s"$organization:$name:$version" + classifier
          .map(c => s";classifier=$c")
          .getOrElse("")
      )
    }
  }

  private def findPomFile(jarFile: File): Option[File] = {
    // pom file should be in the same directory as the jar, with the same filename but a .pom extension
    val filenames = jarFile.getName
      .dropRight(4)
      .split('-')
      .inits
      .filter(_.nonEmpty)
      .map(_.mkString("-") + ".pom")
      .toList
    val pomFiles =
      filenames.map(filename => new File(jarFile.getParentFile, filename))
    pomFiles.find(_.exists)
  }

  private def findIvyFileInIvyCache(jarFile: File): Option[File] = {
    // Ivy file should be in the parent directory, with the filename ivy-$version.xml
    val artifactVersion = jarFile.getName.dropRight(4).split('-').tail
    val potentialVersions =
      (artifactVersion.tails.toList.reverse ++ artifactVersion.inits.toList.tail)
        .filter(_.nonEmpty)
        .map(_.mkString("-"))
    val potentialIvyFiles = potentialVersions.map(version =>
      new File(jarFile.getParentFile.getParentFile, s"ivy-$version.xml")
    )
    potentialIvyFiles.find(_.exists)
  }

  private def findIvyFileInIvyLocal(jarFile: File): Option[File] = {
    // Jar file will be in 'jars' directory. Ivy file should be in the sibling 'ivys' directory, with the filename ivy.xml
    val ivysDirectory = new File(jarFile.getParentFile.getParentFile, "ivys")
    Some(new File(ivysDirectory, "ivy.xml")).filter(_.exists)
  }

  private def parsePomFile(
      pomFile: File,
      jarFile: File,
      sv: String
  ): Option[Dependency] = {
    try {
      val xml = XML.loadFile(pomFile)

      val artifactId = (xml \ "artifactId").text

      val organization = {
        val groupId = (xml \ "groupId").text
        if (groupId.nonEmpty) groupId else (xml \ "parent" \ "groupId").text
      }

      // We use the parent dir to get the version because it's sometimes not present in the pom file
      val version = pomFile.getParentFile.getName

      val jarName = jarFile.getName()
      val classifierPrefix = version + "-"
      val classifierPrefixIndex = jarName.lastIndexOf(classifierPrefix)
      val classifier = Option
        .when(classifierPrefixIndex > 0) {
          jarName
            .substring(classifierPrefixIndex + classifierPrefix.size)
            .stripSuffix(".jar")
        }
        .filter(_.nonEmpty)

      Some(makeDependency(organization, artifactId, classifier, version, sv))
    } catch { case _: Exception => None }
  }

  private def parseIvyFile(
      file: File,
      jarFile: File,
      scalaVersion: String
  ): Seq[Dependency] = {
    try {
      val xml = XML.loadFile(file)
      val organization = xml \ "info" \@ "organisation"
      val artifactId = xml \ "info" \@ "module"
      val version = xml \ "info" \@ "revision"
      val artifacts = xml \ "publications" \\ "artifact"

      artifacts.flatMap { a =>
        val extenstion = (a \@ "ext")
        val dType = (a \@ "type")
        val name = (a \@ "name")
        val classifier = a
          .attribute("http://ant.apache.org/ivy/extra", "classifier")
          .flatMap(_.headOption.map(_.text))
          .filter(_.nonEmpty)

        val expectedFileName = (
          Seq(name) ++
            classifier.map("-" + _) ++
            Seq(".", extenstion)
        ).mkString

        if (dType == "jar" && jarFile.getName() == expectedFileName) {
          Some {
            makeDependency(
              organization,
              artifactId,
              classifier,
              version,
              scalaVersion
            )
          }
        } else {
          None
        }

      }
    } catch { case _: Exception => Seq.empty }
  }

  private def jarToDependency(
      jarFile: File,
      scalaVersion: String
  ): Seq[Dependency] = {
    if (jarFile.getAbsolutePath.endsWith(".jar")) {
      val fromIvy = findIvyFileInIvyCache(jarFile)
        .orElse { findIvyFileInIvyLocal(jarFile) }
        .map { parseIvyFile(_, jarFile, scalaVersion) }
        .getOrElse(Seq.empty)

      if (fromIvy.nonEmpty) {
        fromIvy
      } else {
        findPomFile(jarFile)
          .flatMap(parsePomFile(_, jarFile, scalaVersion))
          .toSeq
      }
    } else {
      Seq.empty
    }
  }

  private val implicitModules = Seq(
    "scala-library",
    "scalajs-library",
    "scala3-library"
  )

  def undeclaredCompileDependenciesFilter: Seq[Dep] = Seq.empty

  def unusedCompileDependenciesFilter: Seq[Dep] = Seq.empty

  def undeclaredCompileModulesFilter: Seq[Module] = Seq.empty

  def unusedCompileModulesFilter: Seq[Module] = Seq.empty

  private def dependencyFromMill(dep: Dep, sv: String, ps: String) = {
    val resolved = Lib.depToDependency(dep, sv, ps)
    val isCross = dep.cross.isBinary || dep.cross.isConstant
    val org = dep.organization
    val name = dep.name
    val version = dep.version
    val classifier = Option(
      resolved.publication.classifier.value
    ).filter(_.nonEmpty)
    val classifierPrefix = classifier
      .map(c => s";classifier=$c")
      .getOrElse("")

    Dependency(
      resolved.module.organization.value,
      resolved.module.name.value,
      classifier,
      resolved.versionConstraint.asString,
      if (isCross) {
        s"$org::$name:$version" + classifierPrefix
      } else {
        s"$org:$name:$version" + classifierPrefix
      }
    )
  }

  private def declared(
      deps: Seq[Dep],
      sv: String,
      ps: String
  ): Set[Dependency] = {
    deps.map { dependencyFromMill(_, sv, ps) }.toSet
  }

  private def readAnalysis(analysisFile: os.Path): Analysis = {
    val store = ConsistentFileAnalysisStore.binary(
      analysisFile.toIO,
      ReadWriteMappers.getEmptyMappers
    )
    val analysisContents = store.get()
    if (analysisContents.isPresent) {
      analysisContents.get().getAnalysis.asInstanceOf[Analysis]
    } else {
      throw new Exception("Zinc analysis not available")
    }
  }

  private def decodeMappedRoots(path: String): String = {
    MappedRoots.get.foldLeft(path) { (decoded, root) =>
      decoded.replace(s"$${${root.key}}", root.path.toString)
    }
  }

  private def usedDependencies(
      analysisFile: os.Path,
      sv: String
  ): Set[Dependency] = {
    val analysis = readAnalysis(analysisFile)
    analysis.relations.allLibraryDeps
      .map(d => os.Path(decodeMappedRoots(d.id())))
      .map(_.toIO)
      .flatMap(jarToDependency(_, sv))
      .toSet
  }

  private def usedModuleClasses(analysisFile: os.Path): Set[String] = {
    val analysis = readAnalysis(analysisFile)
    analysis.relations.allExternalDeps.toSet
  }

  private def moduleClasses(
      moduleAnalyses: Seq[(String, os.Path)]
  ): Map[String, Set[String]] = {
    moduleAnalyses
      .map { case (name, analysisFile) =>
        val analysis = readAnalysis(analysisFile)
        val classes = analysis.relations.productClassName._2s.toSet
        name -> classes
      }
      .toMap[String, Set[String]]
  }

  private def undeclaredModules(
      analysisFile: os.Path,
      moduleAnalyses: Seq[(String, os.Path)]
  ): Set[String] = {
    val modules = moduleClasses(moduleAnalyses)
    val usedClasses = usedModuleClasses(analysisFile)
    val declaredModulesDeps = moduleDeps.map(_.moduleSegments.render).toSet

    modules
      .filter { case (_, moduleClasses) =>
        usedClasses.intersect(moduleClasses).nonEmpty
      }
      .keySet
      .filter(!declaredModulesDeps.contains(_))
  }

  def undeclaredCompileDependenciesAnon: Task[UndeclaredReport] = Task.Anon {
    val analysis = compile().analysisFile
    val sv = scalaVersion()
    val ps = platformSuffix()
    val declaredDeps = declared(mvnDeps(), sv, ps)
    val usedDeps = usedDependencies(analysis, sv)
    val undeclaredDeps = (usedDeps -- declaredDeps)
      .filter { d => !implicitModules.exists(m => d.fullName.startsWith(m)) }
      .filter { d =>
        !undeclaredCompileDependenciesFilter
          .map(dependencyFromMill(_, sv, ps))
          .contains(d)
      }

    val moduleCompiles =
      Task.traverse(transitiveModuleRunModuleDeps)(_.compile)()
    val moduleAnalyses =
      transitiveModuleRunModuleDeps.zip(moduleCompiles).map {
        case (mod, compileResult) =>
          mod.moduleSegments.render -> compileResult.analysisFile
      }

    val undeclaredMods = undeclaredModules(analysis, moduleAnalyses)
      .filter { m =>
        !undeclaredCompileModulesFilter.exists(_.moduleSegments.render == m)
      }

    UndeclaredReport(undeclaredDeps, undeclaredMods)
  }

  private def logUndeclared(log: Logger, report: UndeclaredReport): Unit = {
    import log._
    if (report.dependencies.isEmpty && report.modules.isEmpty) {
      info(
        "The project explicitly declares all the libraries that it directly depends on for compilation. Good job!"
      )
    } else {
      if (report.dependencies.nonEmpty) {
        warn(
          "The project depends on the following libraries for compilation but they are not declared:"
        )
        report.dependencies.toSeq
          .sortBy(d => (d.organization, d.fullName))
          .foreach { d => log.warn(d.presentation) }
      }
      if (report.modules.nonEmpty) {
        warn(
          "The project depends on the following modules for compilation but they are not declared:"
        )
        report.modules.toSeq.sorted.foreach { log.warn }
      }
    }
  }

  def undeclaredCompileDependencies(): Task.Command[Unit] = Task.Command {
    val log = Task.ctx().log

    versionCompatibilityWarning.foreach(log.warn)

    val report = undeclaredCompileDependenciesAnon()
    logUndeclared(log, report)
  }

  def undeclaredCompileDependenciesTest: Task.Simple[UndeclaredReport] = Task {
    val log = Task.ctx().log

    versionCompatibilityWarning.foreach(log.warn)

    val report = undeclaredCompileDependenciesAnon()
    logUndeclared(log, report)
    if (report.dependencies.nonEmpty) {
      Result.Failure(
        "Failing the build because undeclared dependencies were found"
      )
    } else {
      Result.Success(report)
    }
  }

  private def unusedModules(
      analysisFile: os.Path,
      declaredModulesAnalyses: Seq[(String, os.Path)]
  ): Set[String] = {
    val modules = moduleClasses(declaredModulesAnalyses)
    val usedClasses = usedModuleClasses(analysisFile)

    modules.filter { case (_, moduleClasses) =>
      usedClasses.intersect(moduleClasses).isEmpty
    }.keySet
  }

  def unusedCompileDependenciesAnon: Task[UnusedReport] = Task.Anon {
    val sv = scalaVersion()
    val ps = platformSuffix()
    val analysis = compile().analysisFile

    val declaredDeps = declared(mvnDeps(), sv, ps)
    val usedDeps = usedDependencies(analysis, sv)
    val unusedDeps = (declaredDeps -- usedDeps)
      .filter { d =>
        !unusedCompileDependenciesFilter
          .map(dependencyFromMill(_, sv, ps))
          .contains(d)
      }

    val moduleCompiles = Task.traverse(moduleDeps)(_.compile)()
    val moduleAnalyses =
      moduleDeps.zip(moduleCompiles).map { case (mod, compileResult) =>
        mod.moduleSegments.render -> compileResult.analysisFile
      }
    val unusedMods = unusedModules(analysis, moduleAnalyses)
      .filter { m =>
        !unusedCompileModulesFilter.exists(_.moduleSegments.render == m)
      }

    UnusedReport(unusedDeps, unusedMods)
  }

  private def logUnused(log: Logger, report: UnusedReport): Unit = {
    import log._
    if (report.dependencies.isEmpty && report.modules.isEmpty) {
      info(
        "The project has no unused dependencies declared in libraryDependencies. Good job!"
      )
    } else {
      if (report.dependencies.nonEmpty) {
        warn(
          "The following libraries are declared but are not needed for compilation:"
        )
        report.dependencies.toSeq
          .sortBy(d => (d.organization, d.fullName))
          .foreach { d => log.warn(d.presentation) }
      }
      if (report.modules.nonEmpty) {
        warn(
          "The following modules are declared but are not needed for compilation:"
        )
        report.modules.toSeq.sorted.foreach { log.warn }
      }
    }
  }

  def unusedCompileDependencies(): Task.Command[Unit] = Task.Command {
    val log = Task.ctx().log

    versionCompatibilityWarning.foreach(log.warn)

    val report = unusedCompileDependenciesAnon()
    logUnused(log, report)
  }

  def unusedCompileDependenciesTest: Task.Simple[UnusedReport] = Task {
    val log = Task.ctx().log

    versionCompatibilityWarning.foreach(log.warn)

    val report = unusedCompileDependenciesAnon()
    logUnused(log, report)

    if (report.dependencies.nonEmpty) {
      Result.Failure("Failing the build because unused dependencies were found")
    } else {
      Result.Success(report)
    }
  }

}
