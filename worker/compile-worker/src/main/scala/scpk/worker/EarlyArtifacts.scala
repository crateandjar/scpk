package scpk.worker

import java.nio.file.{ Files, Path }
import java.util.Optional
import java.util.jar.JarFile
import scala.util.Using
import scala.util.control.NonFatal
import xsbti.compile.{ AnalysisContents, AnalysisStore }

/**
 * Private to one Zinc invocation. Zinc may restore both its jar and store on a late
 * error, even after afterEarlyOutput(true). Give readers an immutable snapshot.
 * Never seed a partial incremental round or a no-op with an older run's pickles.
 */
private final class EarlyArtifacts(output: EarlyOutput, cache: AnalysisCache) extends AnalysisStore:
  private val jar = Path.of(output.jar)
  val work: Path = EarlyArtifacts.workJar(jar)
  @volatile private var current = Optional.empty[AnalysisContents]()

  def get(): Optional[AnalysisContents] = current
  def unsafeGet(): AnalysisContents = current.get()
  def set(contents: AnalysisContents): Unit = current = Optional.of(contents)

  def publish(): Boolean =
    try
      if current.isEmpty || !Files.isRegularFile(work) ||
          !Using.resource(new JarFile(work.toFile))(_.stream().anyMatch(_.getName.endsWith(".tasty")))
      then false
      else
        Files.copy(work, jar)
        cache.write(Path.of(output.analysisFile), current.get())
        true
    catch case NonFatal(_) => false

private object EarlyArtifacts:
  def workJar(jar: Path): Path = jar.resolveSibling(jar.getFileName.toString + ".work.jar")
