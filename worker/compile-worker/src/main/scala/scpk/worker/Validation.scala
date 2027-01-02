package scpk.worker

import java.io.IOException
import java.nio.file.{ Files, InvalidPathException, Path }
import scala.annotation.tailrec

/** Checks a request before it is queued, so path mistakes come back as `bad_request`. */
object Validation:
  def compile(p: CompileParams): List[String] =
    def absolute(field: String, value: String): Either[String, Path] =
      try
        val path = Path.of(value)
        Either.cond(path.isAbsolute, path, s"$field: not an absolute path: $value")
      catch case _: InvalidPathException => Left(s"$field: not a valid path: $value")
    def existing(field: String, value: String): Either[String, Path] =
      absolute(field, value).filterOrElse(Files.exists(_), s"$field: no such file: $value")
    def all(field: String, values: Seq[String], check: (String, String) => Either[String, Path]) =
      values.map(check(field, _))

    val classesDir = absolute("classesDir", p.classesDir)
    val sources = all("sources", p.sources, existing)
    val sourceInsideOutput =
      for
        dir <- classesDir.toOption.toList
        canonicalDir = canonical(dir)
        source <- sources.flatMap(_.toOption) if canonical(source).startsWith(canonicalDir)
      yield s"sources: $source is inside classesDir, which is wiped for full compiles"
    val modeErrors = p.mode match
      case CompileMode.Java =>
        val fields = List(
          "scalaVersion" -> p.scalaVersion,
          "scalaCompilerClasspath" -> p.scalaCompilerClasspath,
          "scalaLibraryClasspath" -> p.scalaLibraryClasspath,
          "compilerBridge" -> p.compilerBridge,
          "scalacOptions" -> p.scalacOptions,
          "earlyOutput" -> p.earlyOutput,
          "pendingAnalysisFile" -> p.pendingAnalysisFile
        )
        fields.collect { case (name, Some(_)) => s"$name: unexpected in Java mode" } ++
          p.sources.collect { case s if !s.endsWith(".java") => s"sources: expected a .java file in Java mode: $s" }
      case CompileMode.Scala =>
        List(
          Option.when(p.scalaVersion.forall(_.isBlank))("scalaVersion: required"),
          Option.when(p.scalaCompilerClasspath.forall(_.isEmpty))("scalaCompilerClasspath: missing or empty"),
          Option.when(p.scalaLibraryClasspath.isEmpty)("scalaLibraryClasspath: must be an array"),
          Option.when((p.earlyOutput.isDefined || p.pendingAnalysisFile.isDefined) &&
            (!p.scalaVersion.contains("3.9.0") || p.sources.isEmpty || !p.sources.forall(_.endsWith(".scala"))))(
            "pipelining requires Scala 3.9.0 sources only"
          ),
          Option.when(p.compilerBridge.isEmpty)("compilerBridge: required")
        ).flatten
    val pipelinePaths = all("earlyOutput.jar", p.earlyOutput.map(_.jar).toList, absolute) ++
      all("earlyOutput.analysisFile", p.earlyOutput.map(_.analysisFile).toList, absolute) ++
      all("pendingAnalysisFile", p.pendingAnalysisFile.toList, absolute)
    val work = p.earlyOutput.flatMap(e => absolute("earlyOutput.jar", e.jar).toOption).map(EarlyArtifacts.workJar)
    val paths = (pipelinePaths.flatMap(_.toOption) ++ work).map(canonical)
    val conflicts = Option.when(paths.distinct.size != paths.size || paths.exists(path =>
      classesDir.toOption.exists(dir => path.startsWith(canonical(dir))) ||
      absolute("analysisFile", p.analysisFile).toOption.exists(file => canonical(file) == path) ||
      Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
    ))("pipeline outputs must be fresh and separate from final products").toList
    val checked = pipelinePaths.toList ++
      List(classesDir, absolute("analysisFile", p.analysisFile)) ++
        all("compilerBridge", p.compilerBridge.toList, existing) ++
        all("scalaCompilerClasspath", p.scalaCompilerClasspath.getOrElse(Nil), existing) ++
        all("scalaLibraryClasspath", p.scalaLibraryClasspath.getOrElse(Nil), existing) ++
        sources ++
        all("classpath", p.classpath, absolute) ++
        all("javaHome", p.javaHome.toList, existing) ++
        all("rootPaths", p.rootPaths.values.toList, absolute) ++
        all("upstreamAnalyses.classesDir", p.upstreamAnalyses.map(_.classesDir), absolute) ++
        all("upstreamAnalyses.analysisFile", p.upstreamAnalyses.map(_.analysisFile), absolute)
    checked.flatMap(_.left.toOption) ++ sourceInsideOutput ++ modeErrors ++ conflicts

  /**
   * `path` with symbolic links, `.` and `..` resolved, so that different spellings of one
   * location compare equal. A part that does not exist yet is only normalized.
   */
  private[worker] def canonical(path: Path): Path =
    @tailrec def resolve(existing: Path, rest: List[Path]): Path =
      if existing == null then path.normalize
      else if Files.exists(existing) then rest.foldLeft(existing.toRealPath())(_.resolve(_)).normalize
      else resolve(existing.getParent, existing.getFileName :: rest)
    try resolve(path, Nil)
    catch case _: IOException => path.normalize
