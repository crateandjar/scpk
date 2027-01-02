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
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.awt.event.HierarchyEvent
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.swing.*

internal data class RuntimeTrees(val rows: List<TreeInfo>, val current: TreeInfo?, val sources: Set<Path>, val issue: String?)

/** Resolve aliases off the EDT. Only the query from the opened workspace identifies its checkout. */
internal fun runtimeTrees(base: Path, roots: Set<Path>, read: (Path) -> String): RuntimeTrees {
    val opened = base.toRealPath()
    var current: TreeInfo? = null
    val sources = mutableSetOf<Path>()
    var issue: String? = null
    val rows = mutableListOf<TreeInfo>()
    fun inspect(root: Path) {
        runCatching {
            val json = read(root)
            val entries = inventory(json)
            if (root == opened) {
                val path = Path.of(versioned(json)["current"].asString)
                current = entries.firstOrNull { it.path == path && opened.startsWith(path) }
                entries.filter { !it.stale && it.path != path }.mapTo(sources) { it.path }
            }
            rows.addAll(entries)
        }.onFailure { if (issue == null) issue = safeMessage(it.message ?: "Checkout inventory unavailable") }
    }
    // A nested repository may be missing from IDEA's roots. Never infer current from a parent.
    inspect(opened)
    roots.map { runCatching { it.toRealPath() }.getOrDefault(it) }.distinct()
        .filter { it != opened && it != current?.path }.forEach(::inspect)
    return RuntimeTrees(rows.distinctBy { it.path }, current, sources, issue)
}

internal class RuntimePanel(private val project: Project, private val base: Path) : JPanel(BorderLayout()), Disposable {
    private val app = ApplicationManager.getApplication()
    private val metrics = output()
    private val details = output()
    private val diagnostics = output().apply { rows = 3 }
    private val trees = JComboBox<TreeInfo>()
    private var inventory = emptyList<TreeInfo>()
    private var current: TreeInfo? = null
    private var sources = emptySet<Path>()
    private var workers = emptyList<Worker>()
    private var issue: String? = null
    private var subscription: (() -> Unit)? = null
    private var executable: String? = null
    private val readers = ConcurrentHashMap.newKeySet<CapturingProcessHandler>()
    @Volatile private var generation = 0
    @Volatile private var closed = false
    private var loading = false
    private var seeding = false
    private val compare = button("Compare target…") { compareTarget() }
    private val refresh = button("Refresh") { inspect() }
    private val reveal = button("Reveal") {
        selected()?.takeUnless { it.stale }?.let { RevealFileAction.openDirectory(it.path.toFile()) }
    }
    private val reuse = button("Reuse outputs…") { reuse() }

    init {
        reveal.toolTipText = "Reveal selected checkout in file manager"
        val actions = row(refresh, reveal, compare, reuse)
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
        if (key == executable && (key != null || metrics.text.isNotEmpty())) {
            // Workspace notifications call bind even when the CLI stays the same.
            if (key != null) describe()
            return
        }
        generation++
        subscription?.invoke()
        subscription = null
        readers.forEach { it.destroyProcess() }
        loading = false
        executable = key
        workers = emptyList()
        inventory = emptyList()
        current = null
        sources = emptySet()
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
        reuse.isEnabled = executable != null && !seeding && !loading && current?.stale == false && tree?.path in sources
        compare.isEnabled = reuse.isEnabled && project.service<Workspace>().model != null
        compare.toolTipText = "Compare saved settings and locked classpaths with a trusted sibling."
        reuse.toolTipText = "Select a trusted sibling to reuse its compiler outputs in the opened workspace."
        details.text = buildString {
            val live = inventory.count { !it.stale }
            appendLine("$live live worktrees · ${inventory.size - live} missing")
            issue?.let { appendLine(it) }
            if (tree != null) {
                appendLine(tree.path)
                if (tree == current) appendLine("Current checkout · select a sibling to reuse its outputs.")
                if (tree.source != null) appendLine("Seeded from ${tree.source} (${tree.mode})")
                val keys = associations(inventory, workers)[tree.path]
                appendLine("Recent workers · " + (keys?.joinToString() ?: "none reported"))
            }
        }
    }

    private fun read(root: Path, args: List<String>, token: Int): String {
        check(generation == token)
        val handler = CapturingProcessHandler(command(project, base, listOf("-C", root.toString()) + args + "--json"))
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
                val roots = runCatching { project.getService(NativeTrees::class.java)?.roots() }.getOrNull().orEmpty()
                runtimeTrees(base, roots) { root -> read(root, listOf("worktree", "ls"), token) }
            }
            val health = runCatching {
                val obj = JsonParser.parseString(read(base, listOf("doctor"), token)).asJsonObject
                obj["checks"].asJsonArray.map { it.asJsonObject }
                    .filter { it["category"].asString == "daemon" || it["status"].asString != "ok" }
                    .joinToString("\n") { safeMessage("${it["status"].asString} · ${it["message"].asString}") }
            }.getOrElse { safeMessage(it.message ?: "Doctor unavailable") }
            app.invokeLater {
                if (closed || generation != token || project.isDisposed) return@invokeLater
                val data = result.getOrNull()
                val prior = selected()?.path?.takeIf { current?.path == data?.current?.path }
                loading = false
                inventory = data?.rows.orEmpty()
                current = data?.current
                sources = data?.sources.orEmpty()
                issue = data?.issue ?: result.exceptionOrNull()?.let { safeMessage(it.message.orEmpty()) }
                trees.model = DefaultComboBoxModel(inventory.toTypedArray())
                trees.selectedItem = inventory.find { it.path == prior } ?: current ?: inventory.firstOrNull()
                if (!seeding) diagnostics.text = health
                describe()
            }
        }
    }

    private fun compareTarget() {
        val token = generation
        val checkout = current ?: return
        val other = selected()?.takeIf { it.path in sources } ?: return
        val workspace = project.service<Workspace>()
        val model = workspace.model ?: return
        val picker = ComboBox(model.variants.toTypedArray())
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Compare target with ${other.branch ?: "detached checkout"}"
                setOKButtonText("Compare")
                init()
            }
            override fun createCenterPanel() = picker
            override fun getPreferredFocusedComponent() = picker
        }
        if (!dialog.showAndGet() || generation != token || loading || workspace.model !== model) return
        val id = (picker.selectedItem as? Target)?.id ?: return
        loading = true
        diagnostics.text = "Reading saved snapshots for $id…"
        describe()
        app.executeOnPooledThread {
            val result = runCatching {
                readComparison(base, checkout, other, id) { root, args -> read(root, args, token) }
            }
            app.invokeLater {
                if (closed || generation != token || project.isDisposed) return@invokeLater
                if (!TrustedProjects.isProjectTrusted(project)) {
                    bind() // Clears the pending status and hides all data when trust is revoked.
                    return@invokeLater
                }
                loading = false
                describe()
                if (workspace.model !== model || selected() != other) {
                    diagnostics.text = "Selection or model changed. Compare again."
                    return@invokeLater
                }
                val diff = result.getOrElse {
                    diagnostics.text = safeMessage(it.message ?: "Cannot compare checkouts.")
                    return@invokeLater
                }
                diagnostics.text = ""
                Comparison(project, base, model, diff.left.settings, diff.right.settings, diff).show()
            }
        }
    }

    private fun reuse() {
        val token = generation
        val checkout = current?.takeUnless { it.stale } ?: return
        val source = selected()?.path?.takeIf { it in sources } ?: return
        if (seeding || loading || Messages.showYesNoDialog(project,
                "Reuse compiler outputs from $source\nin $base?\n\nOnly continue if you trust this build. Existing outputs are preserved.",
                "Reuse scpk Build Outputs", Messages.getQuestionIcon()) != Messages.YES ||
            token != generation || loading || current != checkout || selected()?.path != source ||
            source !in sources || !TrustedProjects.isProjectTrusted(project)) return
        seeding = true
        diagnostics.text = "Checking the selected build…"
        describe()
        app.executeOnPooledThread {
            val result = runCatching { seedOnce(project, base, base, source) }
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
