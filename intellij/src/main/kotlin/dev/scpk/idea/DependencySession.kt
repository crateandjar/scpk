package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.Alarm
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap

internal data class Offer(val id: String, val current: String, val compatible: String?, val latest: String?,
                          val schemeSource: String) {
    val description get() = "compatible ${compatible ?: "—"} · latest ${latest ?: "—"}" +
        if (schemeSource == "unavailable") " · compatibility unknown" else ""
}
internal data class Report(val offers: Map<String, Offer>, val summary: String) {
    companion object {
        fun parse(json: String): Report {
            val obj = contract(json)
            val gson = Gson()
            val offers = obj["outdated"].asJsonArray.map { gson.fromJson(it, Offer::class.java) }.associateBy { it.id }
            val warnings = obj["warnings"]?.asJsonArray?.toList().orEmpty().joinToString("\n") { safeMessage(it.asString) }
            return Report(offers, "Checked ${LocalTime.now().withNano(0)} · ${obj["checked"].asInt} checked · ${offers.size} pins with updates\n$warnings")
        }
    }
}

internal data class Change(val id: String, val from: String, val to: String)
internal data class Preview(val changes: List<Change>, val description: String, val evidence: String)

internal fun <T> withPins(changes: List<Change>, preview: Boolean, block: (List<String>) -> T): T {
    require(changes.isNotEmpty() && changes.distinctBy { it.id }.size == changes.size)
    val flags = if (preview) listOf("--dry-run") else emptyList()
    if (changes.size == 1) {
        val c = changes.single()
        return block(listOf("update", "--id", c.id, "--from", c.from, "--to", c.to) + flags)
    }
    val batch = Files.createTempFile("scpk-pins-", ".json")
    try {
        Files.writeString(batch, Gson().toJson(changes))
        return block(listOf("update", "--batch", batch.toString()) + flags)
    } finally {
        Files.deleteIfExists(batch)
    }
}

internal fun previewOf(json: String, changes: List<Change>, inventory: Inventory): Preview {
    val result = contract(json)
    val actual = result["changes"].asJsonArray.map { it.asJsonObject }
    val pins = actual.map { Change(it["id"].asString, it["from"].asString, it["to"].asString) }
    require(result["dryRun"].asBoolean && pins.size == changes.size && pins.toSet() == changes.toSet()) {
        "Preview did not match the requested pins. Reload and check again."
    }
    val description = buildString {
        for (change in pins) {
            val pin = inventory.byId.getValue(change.id)
            require(pin.current == change.from)
            appendLine("${pin.coord}    ${change.from} → ${change.to}")
            appendLine(pin.owner)
            pin.consumers.forEach { appendLine("    ${it.variant} · ${it.scope} · ${it.mavenModule}") }
            appendLine()
        }
        result["warnings"]?.asJsonArray?.forEach { appendLine(safeMessage(it.asString)) }
    }
    return Preview(changes, description, result["changes"].toString())
}

/** All CLI queries run outside read actions. Completion and annotation only read finished snapshots. */
internal class DependencySession(private val project: Project, private val workspace: Workspace) {
    private val app = ApplicationManager.getApplication()
    private val handlers = ConcurrentHashMap.newKeySet<CapturingProcessHandler>()
    private val timer = Alarm(workspace)
    val listeners = mutableListOf<() -> Unit>()
    val graphFile by lazy { GraphFile() }
    var selected: String? = null
        private set
    var selectInBrowser: ((String) -> Unit)? = null
    @Volatile var inventory: Inventory? = null
        private set
    @Volatile var report: Report? = null
        private set
    @Volatile var applying = false
        private set
    @Volatile private var disposed = false
    @Volatile private var generation = 0
    private var revision: String? = null
    var message = ""
        private set
    var updateResult = ""
        private set
    var working = false
        private set
    var scheduled = false
        set(value) {
            field = value
            schedule()
        }

    private fun schedule() {
        timer.cancelAllRequests()
        if (scheduled && !disposed) timer.addRequest({
            if (ready() && !working && inventory != null && saved()) checkUpdates()
            schedule()
        }, 24 * 60 * 60 * 1000)
    }

    fun dispose() {
        disposed = true
        handlers.forEach { it.destroyProcess() }
        listeners.clear()
    }

    fun select(id: String, reveal: Boolean = false) {
        if (selected == id) return
        selected = id
        if (reveal) selectInBrowser?.invoke(id)
        notifyViews()
    }

    private fun notifyViews() = listeners.toList().forEach { it() }
    private fun highlight() {
        DaemonCodeAnalyzer.getInstance(project).restart(this)
    }

    fun reset() {
        generation++
        handlers.forEach { it.destroyProcess() }
        report = null
        inventory = null
        revision = null
        message = ""
        working = false
        highlight()
        notifyViews()
    }

    fun load() {
        if (applying) return
        val previous = revision
        val cached = report
        reset()
        val model = workspace.model ?: return
        if (model.variants.none { it.id == selected }) selected = model.variants.firstOrNull()?.id
        query("Reading locked dependencies…", { root ->
            val json = invoke(root, listOf("deps"))
            Inventory.parse(json) to fingerprint(root, model, json)
        }) { (data, stamp) ->
            inventory = data
            revision = stamp
            if (previous == stamp && cached != null) {
                report = cached
                highlight()
            }
            message = data.warnings.joinToString("\n") { safeMessage(it) }
        }
    }

    private fun ready() = !disposed && !project.isDisposed && !workspace.busy && workspace.error == null &&
        workspace.model != null && TrustedProjects.isProjectTrusted(project)

    private fun saved() = FileDocumentManager.getInstance().unsavedDocuments.none { doc ->
        val file = FileDocumentManager.getInstance().getFile(doc)
        file != null && file.isInLocalFileSystem && workspace.reload.inputs?.let {
            val path = file.toNioPath()
            path == it.lock || it.changed(path, false)
        } == true
    }

    private fun fingerprint(root: Path, model: Snapshot, json: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(json.toByteArray())
        for (file in model.manifests + "scpk-lock.yaml") {
            val path = model.path(root, file)
            if (Files.exists(path)) digest.update(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
        }
        return java.util.HexFormat.of().formatHex(digest.digest())
    }

    private fun invoke(root: Path, args: List<String>, write: Boolean = false): String {
        val handler = CapturingProcessHandler(command(project, root, args + "--json"))
        // Let an acknowledged write finish or roll back even if the user closes the project.
        if (!write) handlers.add(handler)
        try {
            if (!write && disposed) handler.destroyProcess()
            val output = handler.runProcess(if (write) 15 * 60_000 else 120_000)
            check(!output.isTimeout) {
                if (write) "Update timed out. Inspect the manifest and lock before retrying." else "scpk timed out"
            }
            check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
            return output.stdout
        } finally { handlers.remove(handler) }
    }

    private fun <T> query(label: String, work: (Path) -> T, done: (T) -> Unit) {
        val root = workspace.reload.inputs?.base ?: return
        if (!ready() || working) return
        val token = generation
        working = true
        message = label
        notifyViews()
        app.executeOnPooledThread {
            val result = runCatching { work(root) }
            app.invokeLater {
                if (disposed || project.isDisposed || generation != token) return@invokeLater
                working = false
                message = ""
                runCatching { done(result.getOrThrow()) }.onFailure { message = safeMessage(it.message ?: "scpk failed") }
                notifyViews()
            }
        }
    }

    fun checkUpdates() {
        if (working || !ready()) return
        if (!saved()) {
            message = "Save your build files before checking for updates."
            notifyViews()
            return
        }
        updateResult = ""
        query("Checking configured repositories…", { root ->
            Report.parse(invoke(root, listOf("outdated")))
        }) {
            report = it
            highlight()
            schedule()
        }
    }

    fun candidates(pin: Pin, done: (List<String>) -> Unit) {
        val id = pin.id ?: return
        query("Checking compatible versions…", { root ->
            val result = contract(invoke(root, listOf("candidates", id, "--limit", "30")))
            check(result["id"].asString == id && result["current"].asString == pin.current) { "Pin changed. Reload first." }
            result["candidates"].asJsonArray.map { it.asJsonObject["version"].asString }
        }, done)
    }

    fun why(p: Projection, module: String, done: (String) -> Unit) {
        query("Reading locked paths…", { root ->
            val result = JsonParser.parseString(invoke(root, listOf("why", "--offline", module, "-F", p.variant, "--system", p.system))).asJsonObject
            result["paths"].asJsonArray.joinToString("\n") { item ->
                val path = item.asJsonObject
                "${path["declaredBy"]?.asString ?: p.variant} → " + path["chain"].asJsonArray.joinToString(" → ") { it.asString }
            }.ifBlank { "No offline path available." }
        }, done)
    }

    fun update(changes: List<Change>, confirm: (Preview) -> Boolean) {
        val model = workspace.model ?: return
        val data = inventory ?: return
        val expected = revision ?: return
        if (workspace.frozen || working || applying) return
        updateResult = ""
        val token = generation
        val executable = workspace.executable
        fun validate(root: Path) {
            check(ready() && !workspace.frozen && generation == token && executable == workspace.executable && saved() &&
                fingerprint(root, model, invoke(root, listOf("deps"))) == expected) {
                "Workspace changed or has unsaved files. Save, reload and preview again."
            }
        }
        fun preview(root: Path): Preview {
            validate(root)
            return withPins(changes, true) { previewOf(invoke(root, it), changes, data) }
        }
        query("Previewing changes…", ::preview) { first ->
            if (!ready() || !saved() || !confirm(first)) return@query
            check(generation == token && ready() && !working && !workspace.frozen && saved()) { "Workspace changed. Preview again." }
            applying = true
            workspace.update()
            query("Rechecking and applying changes…", { root ->
                try {
                    check(preview(root).evidence == first.evidence) { "Preview changed. Check again." }
                    withPins(changes, false) {
                        validate(root)
                        val result = contract(invoke(root, it, write = true))
                        check(!result["dryRun"].asBoolean)
                    }
                } catch (e: Exception) {
                    app.invokeLater {
                        if (!disposed && generation == token) updateResult = safeMessage(e.message ?: "Update failed")
                    }
                    throw e
                } finally {
                    val files = (model.manifests + "scpk-lock.yaml").map { model.path(root, it).toFile() }
                    try { LocalFileSystem.getInstance().refreshIoFiles(files, false, false, null) }
                    finally {
                        app.invokeLater {
                            applying = false
                            if (!disposed && !project.isDisposed && workspace.model === model) workspace.reload.schedule(root)
                            if (!disposed && !project.isDisposed) workspace.update()
                        }
                    }
                }
            }) { updateResult = "Updated ${changes.size} pins." }
        }
    }
}
