package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.swing.*

internal class RuntimePanel(private val project: Project, private val base: Path) : JPanel(BorderLayout()), Disposable {
    private val app = ApplicationManager.getApplication()
    private val metrics = output()
    private val details = output()
    private val diagnostics = output().apply { rows = 3 }
    private val trees = JComboBox<TreeInfo>()
    private var inventory = emptyList<TreeInfo>()
    private var workers = emptyList<Worker>()
    private var issue: String? = null
    private var subscription: (() -> Unit)? = null
    private var executable: String? = null
    private val readers = ConcurrentHashMap.newKeySet<CapturingProcessHandler>()
    @Volatile private var generation = 0
    @Volatile private var closed = false
    private var loading = false
    private var seeding = false
    private val refresh = button("Refresh") { inspect() }
    private val reveal = button("Reveal") {
        selected()?.takeUnless { it.stale }?.let { RevealFileAction.openDirectory(it.path.toFile()) }
    }
    private val reuse = button("Reuse outputs…") { reuse() }

    init {
        reveal.toolTipText = "Reveal selected checkout in file manager"
        val actions = row(refresh, reveal, reuse)
        val manager = ActionManager.getInstance()
        manager.getAction("Git.Show.WorkingTrees")?.let { native ->
            // The action toolbar runs the native update() for this project and
            // respects dumb mode, disabled actions and changes to Git support.
            val toolbar = manager.createActionToolbar("ScpkWorktrees", DefaultActionGroup(native), true)
            toolbar.targetComponent = this
            actions.add(toolbar.component)
        }
        trees.addActionListener { describe() }
        val lower = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply { add(actions, BorderLayout.NORTH); add(trees) }, BorderLayout.NORTH)
            add(JBScrollPane(details))
            add(JBScrollPane(diagnostics), BorderLayout.SOUTH)
        }
        add(JBSplitter(true, 0.52f).apply { firstComponent = JBScrollPane(metrics); secondComponent = lower })
        addHierarchyListener { if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) bind() }
    }

    fun bind() {
        if (closed) return
        val key = if (isShowing && !project.isDisposed && TrustedProjects.isProjectTrusted(project))
            project.service<Workspace>().executable else null
        if (key == executable && (key != null || metrics.text.isNotEmpty())) return
        generation++
        subscription?.invoke()
        subscription = null
        readers.forEach { it.destroyProcess() }
        loading = false
        executable = key
        workers = emptyList()
        inventory = emptyList()
        trees.model = DefaultComboBoxModel()
        diagnostics.text = ""
        issue = null
        metrics.text = if (key == null) "Show this tab in a trusted project to read runtime information." else "Reading shared workers…"
        describe()
        if (key != null) {
            subscription = app.service<RuntimeSamples>().subscribe(Observer(project, base) {
                metrics.text = it.text
                workers = it.sample?.daemons.orEmpty()
                describe()
            })
            inspect()
        }
    }

    private fun selected() = trees.selectedItem as? TreeInfo

    private fun describe() {
        val tree = selected()
        refresh.isEnabled = executable != null && !loading
        reveal.isEnabled = tree != null && !tree.stale
        reuse.isEnabled = executable != null && !seeding && !loading && inventory.any { !it.stale && base.startsWith(it.path) }
        details.text = buildString {
            val live = inventory.count { !it.stale }
            appendLine("$live live worktrees · ${inventory.size - live} missing")
            issue?.let { appendLine(it) }
            if (tree != null) {
                appendLine(tree.path)
                if (tree.source != null) appendLine("Seeded from ${tree.source} (${tree.mode})")
                val keys = associations(inventory, workers)[tree.path]
                appendLine("Recent workers · " + (keys?.joinToString() ?: "none reported"))
            }
        }
    }

    private fun read(root: Path, args: List<String>, token: Int): String {
        check(generation == token)
        val handler = CapturingProcessHandler(command(project, root, args + "--json"))
        readers.add(handler)
        try {
            if (generation != token) handler.destroyProcess()
            val result = handler.runProcess(20000)
            check(!result.isTimeout) { "scpk timed out" }
            check(result.exitCode == 0 || args.first() == "doctor" && result.exitCode == 1) {
                failure(result.stdout, result.stderr)
            }
            return result.stdout
        } finally { readers.remove(handler) }
    }

    private fun inspect() {
        if (loading || executable == null) return
        loading = true
        describe()
        val token = generation
        app.executeOnPooledThread {
            val result = runCatching {
                val native = runCatching { project.getService(NativeTrees::class.java)?.inventory() }.getOrNull().orEmpty()
                val roots = native.keys.toMutableSet()
                // The opened root may itself be a nested repository that IDEA
                // has not discovered yet.
                roots.add(base)
                val errors = mutableListOf<String>()
                val rows = roots.flatMap { root ->
                    runCatching { inventory(read(root, listOf("worktree", "ls"), token)) }.getOrElse { e ->
                        errors.add(safeMessage(e.message ?: "Checkout inventory unavailable"))
                        native[root].orEmpty()
                    }
                }.distinctBy { it.path }
                rows to errors.firstOrNull()
            }
            val health = runCatching {
                val obj = JsonParser.parseString(read(base, listOf("doctor"), token)).asJsonObject
                obj["checks"].asJsonArray.map { it.asJsonObject }
                    .filter { it["category"].asString == "daemon" || it["status"].asString != "ok" }
                    .joinToString("\n") { safeMessage("${it["status"].asString} · ${it["message"].asString}") }
            }.getOrElse { safeMessage(it.message ?: "Doctor unavailable") }
            app.invokeLater {
                if (closed || generation != token || project.isDisposed) return@invokeLater
                val prior = selected()?.path
                loading = false
                inventory = result.getOrNull()?.first.orEmpty()
                issue = result.getOrNull()?.second ?: result.exceptionOrNull()?.let { safeMessage(it.message.orEmpty()) }
                trees.model = DefaultComboBoxModel(inventory.toTypedArray())
                trees.selectedItem = inventory.find { it.path == prior } ?: inventory.filter { base.startsWith(it.path) }
                    .maxByOrNull { it.path.nameCount } ?: inventory.firstOrNull()
                if (!seeding) diagnostics.text = health
                describe()
            }
        }
    }

    private fun reuse() {
        val token = generation
        if (seeding || Messages.showYesNoDialog(project,
                "Reuse compiler outputs in $base from the nearest sibling with a build? Existing outputs are preserved.",
                "Reuse scpk Build Outputs", Messages.getQuestionIcon()) != Messages.YES ||
            token != generation || !TrustedProjects.isProjectTrusted(project)) return
        seeding = true
        diagnostics.text = "Checking sibling builds…"
        describe()
        app.executeOnPooledThread {
            val result = runCatching { seedOnce(project, base, base, null) }
            app.invokeLater {
                if (closed || project.isDisposed) return@invokeLater
                seeding = false
                if (token == generation) diagnostics.text = result.getOrElse { safeMessage(it.message ?: "Reuse failed") }
                describe()
            }
        }
    }

    override fun dispose() {
        closed = true
        generation++
        subscription?.invoke()
        readers.forEach { it.destroyProcess() }
    }
}
