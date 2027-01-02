package scpk.worker

import java.nio.file.{ Files, Path }
import java.util.concurrent.atomic.AtomicBoolean
import xsbti.compile.AnalysisContents

class JavaOnlySuite extends munit.FunSuite:
  private val workspace = FunFixture[Path](_ => Files.createTempDirectory("scpk-java"), d => sbt.io.IO.delete(d.toFile))

  test("the Zinc adapter exposes no compiler, libraries or worker classes") {
    val instance = JavaOnly.scalaInstance
    assertEquals(instance.actualVersion, "java-only-v1")
    assert(instance.libraryJars.isEmpty && instance.compilerJars.isEmpty && instance.otherJars.isEmpty)
    assert(instance.allJars.isEmpty)
    for loader <- List(instance.loader, instance.loaderLibraryOnly, instance.loaderCompilerOnly) do
      assert(loader eq ClassLoader.getPlatformClassLoader)
    assert(!JavaOnly.classpathOptions.autoBoot && !JavaOnly.classpathOptions.compiler)
  }

  workspace.test("old Java analyses rebuild once, then fresh workers reuse Zinc and roll back cancellation") { dir =>
    val source = dir.resolve("Api.java")
    def write(value: Int) =
      Files.writeString(source, s"public class Api { public static int value() { return $value; } }")
    write(1)
    val classes = dir.resolve("classes")
    val analysis = dir.resolve("analysis.zip")
    val params = CompileParams(
      "app@jvm#compile", CompileMode.Java, sources = List(source.toString),
      classesDir = classes.toString, analysisFile = analysis.toString, rootPaths = Map("WS" -> dir.toString)
    )
    def build() = ZincCompiler().compile(1, params, AtomicBoolean(false), _ => ())
    assertEquals(build().compiledSources, 1)
    val store = AnalysisCache()
    val previous = store.read(analysis).get
    assertEquals(previous.getMiniSetup.compilerVersion, "java-only-v1")
    store.write(analysis, AnalysisContents.create(previous.getAnalysis, previous.getMiniSetup.withCompilerVersion("2.13.18")))
    assertEquals(build().compiledSources, 1)
    assert(build().noop)

    val product = classes.resolve("Api.class")
    val before = Files.readAllBytes(product)
    val saved = Files.readAllBytes(analysis)
    write(2)
    val cancelled = AtomicBoolean(false)
    val result = ZincCompiler().compile(2, params, cancelled, {
      case Event.Log(_, _, "info", message) if message.contains("compiling") => cancelled.set(true)
      case _ => ()
    })
    assertEquals(result.status, CompileStatus.Cancelled)
    assert(Files.readAllBytes(product).sameElements(before))
    assert(Files.readAllBytes(analysis).sameElements(saved))
    assertEquals(build().compiledSources, 1)
    assert(!Files.readAllBytes(product).sameElements(before))
    assert(build().noop)
  }
