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

internal data class AppliedRepair(val root: Path, val digest: String, val change: Change,
                                  val variants: Set<String>, val revision: String? = null) {
    // The first successful import after apply establishes the dependency revision.
    // Later reads may retain the action only for that same revision.
    fun reloaded(base: Path?, model: Snapshot, data: Inventory, stamp: String): AppliedRepair? {
        if (base != root || model.lockDigest != digest || data.status != "current" ||
            data.byId[change.id]?.current != change.to || (revision != null && revision != stamp)) return null
        return copy(revision = stamp)
    }

    fun tests(model: Snapshot): List<String> = if (revision == null || model.lockDigest != digest) emptyList()
        else model.variants.filter { it.hasTests && it.id in variants }.map { it.id }
}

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
    var linkage: LinkReport? = null
        private set
    var selected: String? = null
        private set
    var selectInBrowser: ((String) -> Unit)? = null
    @Volatile var inventory: Inventory? = null
        private set
    @Volatile private var offline: List<Finding>? = null
    private var appliedRepair: AppliedRepair? = null
    val affectedTests: List<String> get() {
        val model = workspace.model ?: return emptyList()
        return if (applying || !ready()) emptyList() else appliedRepair?.tests(model).orEmpty()
    }
    val conflictRoot get() = workspace.failedAttempt?.first ?: workspace.reload.inputs?.base
    val conflicts: List<Finding> get() = when {
        workspace.busy -> emptyList()
        workspace.error != null -> workspace.failedAttempt?.second.orEmpty()
        else -> offline ?: workspace.model?.findings.orEmpty()
    }
    private data class Hints(val source: List<Finding>) {
        val risks = buildMap {
            for (finding in source) if (finding.verdict == "incompatible") {
                for (owner in finding.owners) putIfAbsent(owner.location to owner.current, finding)
            }
        }
    }
    @Volatile private var hints: Hints? = null

    fun riskAt(location: Location, current: String): Finding? {
        val source = conflicts
        if (source.isEmpty()) return null
        val index = hints?.takeIf { it.source === source } ?: Hints(source).also { hints = it }
        return index.risks[location to current]
    }

    val evidenceLabel get() = when {
        workspace.busy -> "Syncing…"
        workspace.error != null -> if (conflicts.isEmpty()) "Sync failed · no conflict evidence" else
            "Failed sync · ${conflicts.size} evictions" + if (workspace.model != null) " · previous model is stale" else ""
        offline != null -> "Offline v2 lock · ${conflicts.size} evictions"
        conflicts.isNotEmpty() -> "Last sync · re-resolved variants only · ${conflicts.size} evictions"
        else -> inventory?.evidence ?: "Link a project to inspect dependency conflicts."
    }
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
        hints = null
        offline = null
        appliedRepair = null
        linkage = null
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
        val repair = appliedRepair
        reset()
        val model = workspace.model ?: return
        if (model.variants.none { it.id == selected }) selected = model.variants.firstOrNull()?.id
        query("Reading locked dependencies…", { root ->
            val json = invoke(root, listOf("deps"))
            val data = Inventory.parse(json)
            val locked = if (data.hasGraphs) runCatching {
                val result = contract(invoke(root, listOf("conflicts", "--offline")))
                check(result["status"].asString == "current") { "Lock evidence changed. Reload the workspace." }
                findings(result)
            } else null
            Triple(data, fingerprint(root, model, json), locked)
        }) { (data, stamp, locked) ->
            offline = locked?.getOrNull()
            highlight()
            inventory = data
            revision = stamp
            appliedRepair = repair?.reloaded(workspace.reload.inputs?.base, model, data, stamp)
            if (previous == stamp && cached != null) {
                report = cached
                highlight()
            }
            message = (data.warnings + listOfNotNull(locked?.exceptionOrNull()?.message)).joinToString("\n") { safeMessage(it) }
        }
    }

    private fun ready() = !disposed && !project.isDisposed && !workspace.busy && workspace.error == null &&
        workspace.model != null && TrustedProjects.isProjectTrusted(project)

    private fun saved(allFiles: Boolean = false) = FileDocumentManager.getInstance().unsavedDocuments.none { doc ->
        val file = FileDocumentManager.getInstance().getFile(doc)
        file != null && file.isInLocalFileSystem && workspace.reload.inputs?.let {
            val path = file.toNioPath()
            if (allFiles) path.startsWith(it.base) else path == it.lock || it.changed(path, false)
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
            // Never kill the CLI between manifest publication and commit or rollback.
            // A preview has a two-minute resolver budget plus planning and serialization.
            val output = when {
                write -> handler.runProcess()
                args.firstOrNull() == "repair" -> handler.runProcess(180_000)
                else -> handler.runProcess(120_000)
            }
            check(!output.isTimeout) { "scpk timed out" }
            check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
            return output.stdout
        } finally { handlers.remove(handler) }
    }

    private fun <T> query(label: String, work: (Path) -> T, repair: Boolean = false,
                          problem: (String) -> Unit = {}, done: (T) -> Unit) {
        val root = (if (repair) conflictRoot else workspace.reload.inputs?.base) ?: return
        if (working || if (repair) !canRepair() else !ready()) return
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
                runCatching { done(result.getOrThrow()) }.onFailure {
                    message = safeMessage(it.message ?: "scpk failed")
                    problem(message)
                }
                notifyViews()
            }
        }
    }

    fun chooseChangelist(lists: Changelists) {
        val model = workspace.model ?: return
        val base = workspace.reload.inputs?.base ?: return
        query("Reading local changes…", lists::choices, problem = { showText(project, "Test changelist", it) }) { choices ->
            if (workspace.model === model) showChangelists(project, base, model, lists, choices)
        }
    }

    fun previewAffected(model: Snapshot, read: () -> List<FileChange>, confirm: (TestSelection) -> Boolean,
                        run: (List<String>) -> Unit, problem: (String) -> Unit) {
        val executable = workspace.executable
        val token = generation
        fun valid() = ready() && !working && !applying && generation == token && workspace.model === model &&
            workspace.executable == executable && saved(allFiles = true)
        if (!valid()) {
            problem("Save workspace files and wait for sync before previewing tests.")
            return
        }
        fun selection(root: Path) = TestSelection.preview(model, read()) { invoke(root, it) }
        query("Finding affected tests…", ::selection, problem = problem) { first ->
            check(valid()) { "Workspace changed. Save and preview again." }
            if (!confirm(first) || first.arguments.isEmpty()) return@query
            check(valid()) { "Workspace changed. Save and preview again." }
            query("Rechecking changes…", ::selection, problem = problem) { latest ->
                check(valid() && first == latest) { "Changelist or test selection changed. Preview again." }
                run(first.arguments)
            }
        }
    }

    fun inspect(observation: Observation, baseline: Path? = null) {
        val data = inventory
        val model = workspace.model
        if (working) {
            showText(project, "JVM linkage", "Wait for the current dependency operation to finish and try again.")
            return
        }
        if (data == null || model == null || !ready() || !saved()) {
            showText(project, "JVM linkage", "Save build files and wait for a successful sync before inspecting.")
            return
        }
        val findings = conflicts
        query("Inspecting JVM linkage…", { root ->
            runCatching { observation.inspect(root, model, data, findings, baseline) }.getOrElse {
                LinkReport(observation, null, observation.heading() + "\n" + safeMessage(it.message ?: "Cannot inspect classpath"))
            }
        }) { result ->
            if (workspace.model !== model || inventory !== data || !ready() || !saved()) return@query
            linkage = result.takeIf { it.key != null }
            if (result.key == null) showText(project, "JVM linkage", result.text)
            else openGraph(project, observation.trace.variant)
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
        versions(id, pin.current, false, done)
    }

    fun repairCandidates(pin: ConflictOwner, done: (List<String>) -> Unit) {
        versions(pin.id, pin.current, true, done)
    }

    private fun versions(id: String, current: String?, repair: Boolean, done: (List<String>) -> Unit) {
        query("Checking compatible versions…", { root ->
            val result = contract(invoke(root, listOf("candidates", id, "--limit", "30")))
            check(result["id"].asString == id && result["current"].asString == current) { "Pin changed. Reload first." }
            result["candidates"].asJsonArray.map { it.asJsonObject["version"].asString }
        }, repair, done = done)
    }

    fun why(p: Projection, module: String, done: (String) -> Unit) {
        query("Reading locked paths…", { root ->
            val result = JsonParser.parseString(invoke(root, listOf("why", "--offline", module, "-F", p.variant, "--system", p.system))).asJsonObject
            result["paths"].asJsonArray.joinToString("\n") { item ->
                val path = item.asJsonObject
                "${path["declaredBy"]?.asString ?: p.variant} → " + path["chain"].asJsonArray.joinToString(" → ") { it.asString }
            }.ifBlank { "No offline path available." }
        }, done = done)
    }

    private fun canRepair() = !disposed && !project.isDisposed && !workspace.busy && !workspace.frozen &&
        TrustedProjects.isProjectTrusted(project) && conflicts.isNotEmpty()

    private fun savedForRepair(root: Path) = FileDocumentManager.getInstance().unsavedDocuments.none { doc ->
        val file = FileDocumentManager.getInstance().getFile(doc)
        file != null && file.isInLocalFileSystem && file.toNioPath().startsWith(root) &&
            file.extension in setOf("yaml", "yml")
    }

    fun repair(chosen: Finding, change: Change) {
        val base = conflictRoot ?: return
        if (!canRepair() || applying || working) return
        val token = generation
        val executable = workspace.executable
        val args = listOf("repair", "--id", change.id, "--from", change.from, "--to", change.to)
        fun validate() {
            check(token == generation && base == conflictRoot && canRepair() && executable == workspace.executable &&
                savedForRepair(base) && chosen in conflicts) { "Save build inputs and refresh before simulating a repair." }
        }
        updateResult = ""
        query("Simulating both resolutions…", { root ->
            validate()
            repairPreview(invoke(root, args), chosen, change)
        }, repair = true) { preview ->
            validate()
            val confirmation = preview.token
            if (!confirmText(project, "Repair simulation", preview.details, confirmation?.let { "Recheck and apply" }) ||
                confirmation == null) return@query
            validate()
            check(!working && !applying)
            appliedRepair = null
            applying = true
            workspace.update()
            query("Revalidating repair…", { root ->
                val outcome = runCatching {
                    validate()
                    val result = contract(invoke(root, args + listOf("--apply", confirmation), write = true))
                    check(result["install"]?.isJsonObject == true)
                    val variants = result["affectedVariants"].asJsonArray.map { it.asString }.toSet()
                    lockDigest(root.resolve("scpk-lock.yaml"))?.let { AppliedRepair(root, it, change, variants) }
                }
                try {
                    val files = listOf(root.resolve("scpk-lock.yaml").toFile()) +
                        chosen.owners.filter { it.id == change.id }.map { root.resolve(it.file).toFile() }
                    LocalFileSystem.getInstance().refreshIoFiles(files, false, false, null)
                } finally {
                    app.invokeLater {
                        applying = false
                        if (disposed || project.isDisposed || generation != token) return@invokeLater
                        updateResult = outcome.fold({
                            appliedRepair = it
                            "Repair applied."
                        }, { safeMessage(it.message ?: "Repair failed") })
                        if (TrustedProjects.isProjectTrusted(project)) workspace.sync(root) else workspace.update()
                    }
                }
            }, repair = true) {}
        }
    }

    fun suggest(site: ImportSite, current: () -> Boolean, choose: (Providers) -> AddCandidate?,
                confirm: (String) -> Boolean, problem: (String) -> Unit) {
        val model = workspace.model
        val data = inventory
        if (!ready() || model == null || data?.status != "current" || revision == null || working || applying) {
            problem("Wait for a successful sync with a current lockfile and try again.")
            return
        }
        if (workspace.frozen || !saved()) {
            problem(if (workspace.frozen) "Turn off Frozen lock to add dependencies." else "Save build files and try again.")
            return
        }
        val token = generation
        query("Looking for ${site.name}…", { root -> model.providers(project, root, data, site) }, problem = problem) { hits ->
            if (hits.options.isEmpty()) {
                problem("No local provider found for ${site.name}. ${hits.note}")
                return@query
            }
            val candidate = choose(hits) ?: return@query
            check(candidate in hits.options && generation == token && current() && !working && ready() &&
                !workspace.frozen && saved()) { "Project or import changed. Try again." }
            val args = candidate.args(site)
            edit(model, current, preview = { root ->
                check(candidate in model.providers(project, root, data, site, candidate).options) {
                    "The class provider changed. Search again."
                }
                candidate.preview(invoke(root, args + "--dry-run"), site, workspace.executable)
            }, evidence = { it }, confirm = confirm, write = { root, _ ->
                val result = JsonParser.parseString(invoke(root, args, write = true)).asJsonObject
                check(result["ok"].asBoolean && !result["dryRun"].asBoolean && result["install"]?.isJsonObject == true) {
                    "scpk did not confirm installation. Check the manifest and lockfile."
                }
            }, success = "Added ${candidate.coord}.", problem = problem)
        }
    }

    fun extractTestkit(edge: Edge, confirm: (TestkitPlan) -> Boolean, problem: (String) -> Unit) {
        val model = workspace.model
        if (!ready() || model == null || inventory?.status != "current" || revision == null || working || applying ||
            !edge.targetTest || edge !in model.edges) {
            problem("Choose a workspace:test edge after a successful sync with a current lockfile.")
            return
        }
        if (workspace.frozen || !saved(allFiles = true)) {
            problem(if (workspace.frozen) "Turn off Frozen lock to extract helpers." else "Save all workspace files before extracting helpers.")
            return
        }
        val source = model.variants.single { it.id == edge.to }.module
        val args = listOf("convert", "testkit", source)
        edit(model, { saved(allFiles = true) }, preview = { root ->
            TestkitPlan.parse(invoke(root, args + "--dry-run"), model, source)
        }, evidence = { it.planDigest }, confirm = confirm, write = { root, plan ->
            plan.checkApplied(invoke(root, args + listOf("--expect-plan", plan.planDigest), write = true))
        }, success = "Extracted shared test helpers from $source.", problem = problem, refresh = { it.refresh })
    }

    fun update(changes: List<Change>, confirm: (Preview) -> Boolean) {
        val model = workspace.model ?: return
        val data = inventory ?: return
        edit(model, { true }, preview = { root ->
            withPins(changes, true) { previewOf(invoke(root, it), changes, data) }
        }, evidence = { it.evidence }, confirm = confirm, write = { root, _ ->
            withPins(changes, false) {
                val result = contract(invoke(root, it, write = true))
                check(!result["dryRun"].asBoolean)
            }
        }, success = "Updated ${changes.size} pins.")
    }

    /** All single-workspace edits recheck the displayed plan, let the CLI own rollback,
     * and suppress intermediate VFS reloads until the writer exits. */
    private fun <T> edit(model: Snapshot, current: () -> Boolean, preview: (Path) -> T, evidence: (T) -> String,
                         confirm: (T) -> Boolean, write: (Path, T) -> Unit, success: String, problem: (String) -> Unit = {},
                         refresh: (T) -> List<String> = { emptyList() }) {
        val expected = revision ?: return
        if (workspace.frozen || working || applying) return
        updateResult = ""
        val token = generation
        val executable = workspace.executable
        fun unchanged() = ready() && !workspace.frozen && generation == token && executable == workspace.executable &&
            workspace.model === model && current() && saved()
        fun validate(root: Path) {
            check(unchanged() && fingerprint(root, model, invoke(root, listOf("deps"))) == expected && unchanged()) {
                "Workspace or import changed. Save build files, reload and preview again."
            }
        }
        query("Previewing changes…", { root -> validate(root); preview(root) }, problem = problem) { first ->
            check(unchanged()) { "Workspace changed. Preview again." }
            if (!confirm(first)) return@query
            check(unchanged() && !working) { "Workspace changed. Preview again." }
            appliedRepair = null
            applying = true
            workspace.update()
            query("Rechecking and applying changes…", { root ->
                try {
                    validate(root)
                    check(evidence(preview(root)) == evidence(first)) { "Preview changed. Check again." }
                    validate(root)
                    write(root, first)
                } catch (e: Exception) {
                    app.invokeLater {
                        if (!disposed && generation == token) updateResult = safeMessage(e.message ?: "Update failed")
                    }
                    throw e
                } finally {
                    try {
                        val files = (model.manifests + "scpk-lock.yaml" + refresh(first)).map { model.path(root, it).toFile() }
                        LocalFileSystem.getInstance().refreshIoFiles(files, false, false, null)
                    }
                    finally {
                        app.invokeLater {
                            applying = false
                            if (!disposed && !project.isDisposed && workspace.model === model) workspace.reload.schedule(root)
                            if (!disposed && !project.isDisposed) workspace.update()
                        }
                    }
                }
            }, problem = problem) { updateResult = success }
        }
    }
}
