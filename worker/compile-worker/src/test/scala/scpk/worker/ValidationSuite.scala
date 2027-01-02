package scpk.worker

import java.nio.file.Files

class ValidationSuite extends munit.FunSuite:
  private val jar = Files.createTempFile("scpk", ".jar").toString
  private val src = Files.createTempFile("scpk", ".scala")

  private val valid = CompileParams(
    target = "t",
    mode = CompileMode.Scala,
    scalaVersion = Some("3.9.0"),
    scalaCompilerClasspath = Some(List(jar)),
    scalaLibraryClasspath = Some(List(jar)),
    compilerBridge = Some(jar),
    sources = List(src.toString),
    classesDir = src.getParent.resolve("scpk-out/classes").toString,
    analysisFile = src.getParent.resolve("scpk-out/analysis.zip").toString
  )

  test("a request with existing toolchain jars and sources is valid") {
    assertEquals(Validation.compile(valid), Nil)
  }

  test("missing toolchain jars and relative paths are reported by field") {
    val problems = Validation.compile(
      valid.copy(compilerBridge = Some("/nope/bridge.jar"), classesDir = "out/classes", classpath = List("lib.jar"))
    )
    assertEquals(
      problems,
      List(
        "classesDir: not an absolute path: out/classes",
        "compilerBridge: no such file: /nope/bridge.jar",
        "classpath: not an absolute path: lib.jar"
      )
    )
  }

  test("sources inside classesDir are refused, since it is wiped") {
    val problems = Validation.compile(valid.copy(classesDir = src.getParent.toString))
    assert(problems.exists(_.contains("inside classesDir")), problems)
  }

  test("sources inside classesDir are refused however classesDir is spelled") {
    val dir = src.getParent
    val link = Files.createTempDirectory("scpk-link").resolve("out")
    Files.createSymbolicLink(link, dir)
    for classesDir <- List(dir.resolve("."), dir.resolve("sub/.."), link, dir.resolve(s"../${dir.getFileName}")) do
      val problems = Validation.compile(valid.copy(classesDir = classesDir.toString))
      assert(problems.exists(_.contains("inside classesDir")), s"$classesDir: $problems")
  }

  test("a classesDir next to the sources is fine, even before it exists") {
    val dir = Files.createTempDirectory("scpk-ws")
    val source = Files.createDirectories(dir.resolve("src")).resolve("A.scala")
    Files.writeString(source, "object A")
    val params = valid.copy(sources = List(source.toString), classesDir = dir.resolve("out/../outx/classes").toString)
    assertEquals(Validation.compile(params), Nil)
  }

  test("Java mode rejects Scala inputs and toolchain fields before touching outputs") {
    val errors = Validation.compile(valid.copy(mode = CompileMode.Java, scalacOptions = Some(Nil)))
    assertEquals(errors.map(_.takeWhile(_ != ':')),
      List("scalaVersion", "scalaCompilerClasspath", "scalaLibraryClasspath", "compilerBridge", "scalacOptions", "sources"))
  }

  test("Scala mode requires the toolchain even without Scala sources") {
    val params = valid.copy(sources = Nil, scalaLibraryClasspath = None, compilerBridge = None)
    assertEquals(Validation.compile(params), List("scalaLibraryClasspath: must be an array", "compilerBridge: required"))
  }

  test("pipeline files are fresh, isolated and Scala-only") {
    val dir = Files.createTempDirectory("scpk-early")
    val jar = dir.resolve("api.jar")
    val output = EarlyOutput(jar.toString, dir.resolve("api.zip").toString)
    val params = valid.copy(earlyOutput = Some(output), pendingAnalysisFile = Some(dir.resolve("pending.zip").toString))
    assertEquals(Validation.compile(params), Nil)
    assert(Validation.compile(params.copy(scalaVersion = Some("3.3.9"))).nonEmpty)
    assert(Validation.compile(params.copy(sources = List(src.toString, Files.createFile(dir.resolve("A.java")).toString))).nonEmpty)
    assert(Validation.compile(params.copy(mode = CompileMode.Java)).exists(_.startsWith("earlyOutput:")))
    assert(Validation.compile(params.copy(pendingAnalysisFile = Some(valid.analysisFile))).nonEmpty)
    assert(Validation.compile(params.copy(pendingAnalysisFile = Some(output.jar))).nonEmpty)
    Files.createFile(EarlyArtifacts.workJar(jar))
    assert(Validation.compile(params).nonEmpty)
  }
