package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.lang.classfile.ClassModel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal data class LaunchEntry(val path: String, val key: String?, val sha256: String?)
internal data class JvmTrace(val root: String, val lockDigest: String?, val variant: String,
                             val system: String, val scope: String, val entries: List<LaunchEntry>) {
    val projection get() = Projection(variant, scope, system)
}

internal data class LinkError(val kind: String, val symbol: String, val owner: String?,
                              val method: String?, val caller: String?, val frame: String?) {
    val initialization get() = kind == "NoClassDefFoundError" && symbol.startsWith("Could not initialize class ")
}

private val problem = Regex("""(?m)^[ \t]*(?:Exception in thread "[^"\r\n]+" |Caused by: )?(?:java\.lang\.)?(NoSuchMethodError|NoClassDefFoundError):\s*([^\r\n]+)""")
private val signature = Regex("""([\w$.]+)\.([\w$<>]+)\(""")
private val frame = Regex("""\s*at (?:[^/\s]+/(?:[^/\s]*/)?)?([\w$.]+)\.([\w$<>]+)\(""")

internal fun linkError(text: String): LinkError? {
    val match = problem.find(text) ?: return null
    val kind = match.groupValues[1]
    val symbol = safeMessage(match.groupValues[2].trim()).take(500)
    val method = if (kind == "NoSuchMethodError") signature.find(symbol) else null
    val owner = if (kind == "NoClassDefFoundError") symbol.takeIf { it.matches(Regex("""[\w.$/]+""")) }
        ?.replace('/', '.') else method?.groupValues?.get(1)
    val first = text.substring(match.range.last + 1).lineSequence().firstOrNull { it.isNotBlank() }
        ?.let { frame.matchAt(it, 0) }
    return LinkError(kind, symbol, owner, method?.groupValues?.get(2), first?.groupValues?.get(1), first?.groupValues?.get(2))
}

internal data class Observation(val run: String, val trace: JvmTrace, val test: String?, val error: LinkError) {
    override fun toString() = "${trace.variant} · ${test ?: "main"} · ${error.kind} · ${error.symbol}"
    fun heading() = "Run $run · ${trace.scope} · ${trace.system}\nObserved output · $this"
}

/** Scoped to one process. Test stderr can interleave, so only structured failures identify test cases. */
internal class LinkageRun(private val main: Boolean) {
    private val id = UUID.randomUUID().toString()
    private var stderr = StringBuilder()
    private val traces = mutableMapOf<String, JvmTrace>()
    private val failures = linkedSetOf<Observation>()

    @Synchronized fun stderr(text: String) {
        if (!main) return
        stderr.append(text.takeLast(65536))
        if (stderr.length > 65536) stderr.delete(0, stderr.length - 65536)
    }

    @Synchronized fun event(e: JsonObject) {
        when (e.str("t")) {
            "jvm.classpath" -> {
                val trace = Gson().fromJson(e, JvmTrace::class.java)
                if (trace.scope == (if (main) "runtime" else "test-runtime")) traces[trace.variant] = trace
            }
            "test.case" -> {
                if (main || failures.size >= 50 || e.str("status") !in listOf("failed", "error")) return
                val trace = traces[e.str("task")?.removeSuffix("#test")] ?: return
                val failure = e.getAsJsonObject("failure") ?: return
                val error = linkError(failure.str("stackTrace").orEmpty()) ?: linkError(failure.str("message").orEmpty()) ?: return
                failures.add(Observation(id, trace, safeMessage("${e.str("suite")} · ${e.str("name")}"), error))
            }
        }
    }

    @Synchronized fun finish() {
        if (main) {
            val error = linkError(stderr.toString())
            stderr = StringBuilder()
            val trace = traces.values.singleOrNull()
            if (error != null && trace != null) failures.add(Observation(id, trace, null, error))
        }
        traces.clear()
    }

    @Synchronized fun observations(): List<Observation> {
        return failures.toList()
    }

    fun action(project: Project, process: com.intellij.execution.process.ProcessHandler) =
        object : DumbAwareAction("Show in Dependency Graph", null, AllIcons.Actions.Find) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = process.isProcessTerminated && observations().isNotEmpty()
            }
            override fun actionPerformed(e: AnActionEvent) {
                val choices = observations()
                val session = project.service<Workspace>().dependencies
                if (choices.size == 1) session.inspect(choices.single())
                else if (choices.isNotEmpty()) JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
                    .setTitle("Linkage failures").setItemChosenCallback { session.inspect(it) }.createPopup()
                    .showInBestPositionFor(e.dataContext)
            }
        }
}

internal data class LinkReport(val observation: Observation, val key: String?, val text: String)

private data class Definition(val entry: LaunchEntry, val model: ClassModel)

private fun JvmTrace.verifyEntries() {
    for (entry in entries) {
        val file = Path.of(entry.path)
        require(Files.exists(file)) { "Missing classpath entry ${entry.key ?: file.fileName}. Ownership is unknown." }
        if (entry.key != null) require(entry.sha256 != null && lockDigest(file) == entry.sha256) {
            "Changed artifact ${entry.key}. Run again."
        }
    }
}

private fun JvmTrace.definition(owner: String): Definition? {
    val matches = entries.mapNotNull { entry ->
        LinkageProbe.read(Path.of(entry.path), owner)?.let { Definition(entry, it) }
    }
    require(matches.size <= 1) {
        "Multiple definitions of $owner · " + matches.joinToString { it.entry.key ?: "workspace or bootstrap" }
    }
    return matches.singleOrNull()
}

internal fun Observation.inspect(base: Path, model: Snapshot, data: Inventory, conflicts: List<Finding>,
                                 baseline: Path? = null): LinkReport {
    val p = trace.projection
    val info = StringBuilder(heading()).appendLine()
    fun unavailable(message: String) = LinkReport(this, null, info.toString() + "\n" + message)
    if (error.initialization) return unavailable("Class initialization failed. Check the first initializer exception. This does not establish a missing dependency.")
    val owner = error.owner ?: return unavailable("No unambiguous JVM owner in the reported symbol.")
    fun current() = trace.lockDigest != null && trace.lockDigest == model.lockDigest &&
        trace.lockDigest == lockDigest(base.resolve("scpk-lock.yaml"))
    if (!Files.isSameFile(base, Path.of(trace.root)) || !current() || data.status != "current" ||
        p.system != model.system || p.variant !in data.variantsAvailable ||
        trace.entries.mapNotNull { it.key } != data.ordered(p).filter { it in data.artifacts }) {
        return unavailable("Workspace, lock or classpath changed. Reload and reproduce the failure.")
    }
    trace.verifyEntries()
    val selected = trace.definition(owner)
        ?: return unavailable("No definition of $owner on this classpath. There is no selected owner to attribute.")
    val key = selected.entry.key ?: return unavailable("$owner belongs to workspace output or the test launcher.")
    val artifact = data.artifacts[key] ?: return unavailable("Selected artifact unavailable in the current inventory.")
    info.appendLine("Selected class owner · $key")
    info.appendLine("Classpath evidence only. A custom class loader may load another definition.")
    val declarations = LinkageProbe.declarations(selected.model)
    val method = error.method
    if (method != null) {
        info.appendLine("\nSelected declarations · $owner")
        val relevant = declarations.filter { it.startsWith("$method(") }
        info.appendLine(relevant.joinToString("\n").ifEmpty { "No direct declaration named $method" })
    }
    val changes = if (baseline == null) emptySet() else runCatching {
        require(Files.isRegularFile(baseline)) { "Select a local JAR file." }
        val requested = LinkageProbe.read(baseline, owner) ?: error("Comparison JAR has no $owner")
        val diff = LinkageProbe.declarations(requested) - declarations
        info.appendLine("\nDeclared in ${baseline.fileName}, absent from selected class · user-supplied baseline")
        info.appendLine(diff.sorted().take(100).joinToString("\n").ifEmpty { "No removed declarations" })
        diff
    }.getOrElse {
        // The local comparison is optional. Keep the verified classpath and retry action.
        info.appendLine("\nComparison unavailable · " + safeMessage(it.message ?: "Cannot read baseline JAR"))
        emptySet()
    }
    info.appendLine("\nConsumer instructions · current bytecode")
    val caller = error.caller
    val source = caller?.let { trace.definition(it) }
    val calls = source?.let { LinkageProbe.references(it.model, owner) }.orEmpty().filter {
        it.caller().startsWith("${error.frame}(") && (method == null || it.method().startsWith("$method("))
    }
    when {
        caller == null -> info.appendLine("First stack frame unavailable.")
        source == null -> info.appendLine("Caller bytecode unavailable for $caller.")
        calls.isEmpty() -> info.appendLine("No matching direct invocation in the first stack frame.")
    }
    for (call in calls) {
        info.appendLine("${source?.entry?.key ?: "local"} · $caller.${call.caller()} → $owner.${call.method()}")
        if (call.method() in changes) info.appendLine("References a removed declaration.")
        else if (call.method() !in declarations) info.appendLine("No direct declaration in selected class. Inheritance was not checked.")
    }
    info.appendLine("\nScheme and requesting paths")
    val findings = conflicts.filter { it.variant == p.variant && it.classpath == p.scope && it.system == p.system &&
        it.request.module == artifact.module && it.request.selected == artifact.version }
    if (findings.isEmpty()) info.appendLine("No recorded eviction for this module and classpath.")
    for (finding in findings) info.appendLine(finding.describe())
    if (!current()) return LinkReport(this, null, heading() + "\nLock changed during inspection. Reload and run again.")
    return LinkReport(this, key, info.toString())
}
