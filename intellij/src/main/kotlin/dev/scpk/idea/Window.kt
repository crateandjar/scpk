package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.*
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode as Node
import javax.swing.tree.DefaultTreeModel

class Window : ToolWindowFactory, DumbAware {
    override suspend fun isApplicableAsync(project: Project) = project.basePath?.let { findRoot(Path.of(it)) } != null
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val base = project.basePath?.let { findRoot(Path.of(it)) } ?: return
        val view = Browser(project, base)
        val content = ContentFactory.getInstance().createContent(view, "", false)
        content.setDisposer(view)
        toolWindow.contentManager.addContent(content)
    }
}

internal fun row(vararg components: JComponent) = JPanel(FlowLayout(FlowLayout.LEADING, 3, 2)).apply {
    components.forEach { add(it) }
}
internal fun button(title: String, action: () -> Unit) = JButton(title).apply { addActionListener { action() } }
internal fun output() = JBTextArea().apply {
    isEditable = false
    border = JBUI.Borders.empty(8)
    lineWrap = true
    wrapStyleWord = true
}

internal class Browser(private val project: Project, private val base: Path) :
    JPanel(BorderLayout()), Disposable {
    private val workspace = project.service<Workspace>()
    private val settings = project.service<Settings>()
    private val linked get() = settings.getLinkedProjectSettings(base.toString()) != null
    private val status = JBLabel()
    private val search = JBTextField().apply { emptyText.text = "Filter modules and variants" }
    private val tree = Tree().apply { isRootVisible = false; showsRootHandles = true }
    private val details = output()
    private val runtime = output()
    private val dependencies = output()
    private val updates = Updates(project)
    private val compatibility = Compatibility(project)
    private val diagnose = button("Diagnose conflicts") { tabs.selectedComponent = compatibility }
    private val explore = button("Open graph") { current?.let { openGraph(project, it.id) } }
    private val session = workspace.dependencies
    private val refreshDeps = button("Read lock") { session.load() }
    private val updateControls: () -> Unit = {
        refreshDeps.isEnabled = !session.working && !session.applying && !workspace.busy &&
            workspace.error == null && workspace.model != null
    }
    private val link = button("Link project") { if (workspace.busy) workspace.cancel() else sync() }
    private val frozen = JBCheckBox("Frozen lock", workspace.frozen).apply {
        toolTipText = "Require a current lock. Missing artifacts can still be downloaded."
        addActionListener { workspace.frozen = isSelected; workspace.update() }
    }
    private val diagnostic = button("Open error") { openError() }
    private val follow = JBCheckBox("Follow editor")
    private val unlink = button("Unlink") { detach() }
    private val actions = JComboBox<Task>()
    private val execute = button("Execute") { runSelected(false) }
    private val save = button("Save") { runSelected(true) }
    private val copy = button("Copy") {
        arguments()?.let { CopyPasteManager.getInstance().setContents(StringSelection("scpk " + it.joinToString(" "))) }
    }
    private val tabs = JBTabbedPane()
    private val listener: () -> Unit = { render() }
    private val handlers = java.util.concurrent.ConcurrentHashMap.newKeySet<CapturingProcessHandler>()
    private val current get() = (tree.lastSelectedPathComponent as? Node)?.userObject as? Target
    @Volatile private var closed = false

    init {
        border = JBUI.Borders.empty(4)
        val configure = button("CLI…") {
            Messages.showInputDialog(project, "Executable for this project. Use an absolute path if IDEA and your shell have different PATHs.", "scpk Executable",
                null, workspace.executable, null)?.trim()?.takeIf { it.isNotEmpty() }?.let { workspace.executable = it; render() }
        }
        add(JPanel(BorderLayout()).apply {
            add(row(link, unlink, configure), BorderLayout.NORTH)
            add(row(frozen, follow, diagnostic, diagnose))
            add(status, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        val split = JBSplitter(true, 0.5f)
        split.firstComponent = JPanel(BorderLayout()).apply {
            val filter = JPanel(BorderLayout()).apply {
                add(search)
                add(button("Locate file") { locateFile() }, BorderLayout.EAST)
            }
            add(filter, BorderLayout.NORTH)
            add(JBScrollPane(tree))
        }
        split.secondComponent = JPanel(BorderLayout()).apply {
            add(row(button("Manifest") { openManifest() }, button("Settings") { settingsForTarget(false) }, button("Compare") { settingsForTarget(true) }), BorderLayout.NORTH)
            add(JBScrollPane(details))
        }
        val commands = JPanel(BorderLayout()).apply {
            add(actions, BorderLayout.NORTH)
            add(row(execute, save, copy), BorderLayout.SOUTH)
        }
        tabs.addTab("Workspace", JPanel(BorderLayout()).apply { add(split); add(commands, BorderLayout.SOUTH) })
        tabs.addTab("Dependencies", JPanel(BorderLayout()).apply {
            add(row(explore, refreshDeps), BorderLayout.NORTH)
            add(JBScrollPane(dependencies))
        })
        val worktrees = button("Git worktrees") {
            val manager = ActionManager.getInstance()
            manager.getAction("Git.Show.WorkingTrees")?.let { manager.tryToExecute(it, null, this, null, true) }
        }
        worktrees.isVisible = ActionManager.getInstance().getAction("Git.Show.WorkingTrees") != null
        tabs.addTab("Runtime", JPanel(BorderLayout()).apply {
            add(row(button("Refresh") { sample() }, worktrees), BorderLayout.NORTH)
            add(JBScrollPane(runtime))
        })
        tabs.addTab("Updates", updates)
        tabs.addTab("Compatibility", compatibility)
        session.listeners.add(compatibility.listener)
        workspace.subscribers.add(compatibility.listener)
        session.selectInBrowser = ::selectVariant
        session.listeners.add(updates.listener)
        session.listeners.add(updateControls)
        workspace.subscribers.add(updates.listener)
        tabs.addChangeListener { if (tabs.selectedIndex == 2) sample() }
        add(tabs)
        search.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = rebuildTree()
        })
        tree.addTreeSelectionListener { showSelection() }
        project.messageBus.connect(this).subscribe(com.intellij.openapi.fileEditor.FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : com.intellij.openapi.fileEditor.FileEditorManagerListener {
                override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) {
                    if (follow.isSelected) locateFile()
                }
            })
        follow.addActionListener { if (follow.isSelected) locateFile() }
        workspace.subscribers.add(listener)
        render()
        if (linked && workspace.model == null) ApplicationManager.getApplication().invokeLater {
            if (!closed && !project.isDisposed && linked && !workspace.busy && workspace.model == null &&
                workspace.error == null && TrustedProjects.isProjectTrusted(project)) sync()
        }
    }

    private fun sync() {
        if (!TrustedProjects.isProjectTrusted(project)) {
            status.text = "Trust the project to link scpk"
            return
        }
        if (!linked) {
            val overlap = listOf(".bsp/scpk.json", ".scpk/idea-out/generated", ".idea/modules.xml")
                .filter { base.resolve(it).toFile().exists() }
            val caution = if (overlap.isEmpty()) "" else
                "\n\nExisting project files: ${overlap.joinToString()}. Unlink any BSP import first. Existing XML files are retained."
            val mode = if (workspace.frozen) "Require a current lock." else "Allow scpk to update the lock."
            if (Messages.showYesNoDialog(project,
                "Use ${workspace.executable} to import $base? $mode Missing artifacts may be downloaded. " +
                    "Linking suspends XML generation even with ide.idea enabled. Choose No to keep the current setup.$caution",
                "Link scpk Project", Messages.getQuestionIcon()) != Messages.YES) return
        }
        status.text = "Importing…"
        workspace.sync(base)
    }

    private fun detach() {
        if (Messages.showYesNoDialog(project, "Stop importing and allow scpk to generate XML again?",
                "Unlink scpk", Messages.getQuestionIcon()) != Messages.YES) return
        query(listOf("ide", "unlink"), status::setText) {
            workspace.reload.inputs = null
            settings.unlinkExternalProject(base.toString())
            workspace.model = null
            session.reset()
            workspace.error = null
            render()
        }
    }

    private fun render() {
        updateControls()
        link.isEnabled = !session.applying
        link.text = if (workspace.busy) "Cancel" else if (linked) "Reload" else "Link project"
        unlink.isEnabled = !session.applying && !workspace.busy && (linked || base.resolve(".scpk/intellij-linked").toFile().exists())
        frozen.isEnabled = !session.applying && !workspace.busy
        diagnose.isVisible = workspace.error != null && session.conflicts.isNotEmpty()
        diagnostic.isVisible = errorLocation() != null
        status.text = if (workspace.busy) "Syncing…" else workspace.error?.let {
            if (workspace.model == null) "Link failed · check the CLI and manifest" else "Sync failed · last model retained"
        }
            ?: workspace.model?.let { "scpk ${it.cliVersion}  ·  ${it.system}  ·  ${it.variants.size} variants" }
            ?: "Open $base"
        status.toolTipText = workspace.error ?: workspace.executable
        rebuildTree()
    }

    private fun rebuildTree() {
        val selected = session.selected ?: current?.id
        val root = Node("scpk")
        val model = workspace.model
        model?.modules?.forEach { module ->
            val group = Node(module.name)
            model.variants.filter { it.module == module.name && it.id.contains(search.text.trim(), true) }
                .forEach { group.add(Node(it)) }
            if (group.childCount > 0) root.add(group)
        }
        tree.model = DefaultTreeModel(root)
        var i = 0
        var index = 1
        while (i < tree.rowCount) {
            tree.expandRow(i)
            val value = (tree.getPathForRow(i).lastPathComponent as Node).userObject
            if (value is Target && value.id == selected) index = i
            i++
        }
        if (tree.rowCount > 1) tree.setSelectionRow(index)
        showSelection()
    }

    private fun showSelection() {
        val model = workspace.model
        val t = current
        explore.isEnabled = t != null
        if (model != null && t != null) {
            session.select(t.id)
            val previous = actions.selectedItem as? Task
            val available = Task.entries.filter { it.supported(t, model.capabilities) }
            actions.model = DefaultComboBoxModel(available.toTypedArray()).apply {
                if (previous != null && previous in available) selectedItem = previous
            }
        }
        actions.isEnabled = workspace.error == null && !workspace.busy && arguments() != null
        listOf(execute, save, copy).forEach { it.isEnabled = actions.isEnabled }
        if (model == null || t == null) {
            details.text = workspace.error ?: if (model == null) "Link this workspace to load its targets." else "Select a variant"
            dependencies.text = "Select a workspace variant first."
            return
        }
        val module = model.modules.first { it.name == t.module }
        details.text = buildString {
            workspace.error?.let { appendLine(it); appendLine() }
            appendLine(t.id)
            appendLine("CLI  ${workspace.executable}")
            appendLine("Java  ${model.javaHome ?: "Check JAVA_HOME in IDEA"}")
            appendLine(if (workspace.frozen) "Frozen lock" else "Lock prepared on sync")
            workspace.lastBuild?.let { appendLine(it) }
            if (model.automaticIdeaXml) appendLine("ide.idea is suspended while linked")
            appendLine("JDK ${model.jdk ?: "default"}  ·  ${t.scala?.let { "Scala $it" } ?: "Java"}")
            if (t.primary) {
                appendLine("Release  ${module.release ?: "default"}")
                appendLine("Sources  " + module.sources.joinToString())
                appendLine("Tests  " + module.testSources.joinToString())
                if (module.generated.isNotEmpty()) appendLine("Generated  " + module.generated.joinToString())
                appendLine(safeMessage((module.scalac + module.javac).joinToString(" ")))
            } else appendLine("Indexed as ${module.variant}. Use Settings for this variant.")
            model.warnings.forEach { appendLine(it) }
        }
        details.caretPosition = 0
        dependencies.text = buildString {
            appendLine(t.id)
            appendLine("\nDepends on")
            model.edges.filter { it.from == t.id }.forEach { appendLine("→ ${it.to}  ·  ${it.scope}" + if (it.targetTest) " (tests)" else "") }
            appendLine("\nUsed by")
            model.edges.filter { it.to == t.id }.forEach { appendLine("← ${it.from}  ·  ${it.scope}") }
            if (t.primary) {
                module.classpaths.forEach { (name, entries) ->
                    appendLine("\n$name")
                    entries.forEach { appendLine(if (it.isJsonPrimitive) it.asString else it.toString()) }
                }
                appendLine("\nIndexed libraries")
                module.libraries.forEach { (name, scope) -> appendLine("$scope  ${name.removePrefix("scpk: ")}") }
            }
        }
        dependencies.caretPosition = 0
    }

    private fun arguments(): List<String>? {
        val task = actions.selectedItem as? Task ?: return null
        return task.arguments(workspace.model ?: return null, current ?: return null)
    }

    private fun errorLocation() = workspace.error?.let { Regex("""(?m)^(.+?\.ya?ml):(\d+):(\d+)""").find(it) }

    private fun openError() {
        val match = errorLocation()?.groupValues ?: return
        val path = base.resolve(match[1]).normalize()
        if (!path.startsWith(base)) return
        LocalFileSystem.getInstance().findFileByNioFile(path)?.let {
            OpenFileDescriptor(project, it, match[2].toInt() - 1, match[3].toInt() - 1).navigate(true)
        }
    }

    private fun runSelected(save: Boolean) {
        arguments()?.let { launch(project, base, it, save) }
    }

    private fun locateFile() {
        val file = FileEditorManager.getInstance(project).selectedFiles.firstOrNull() ?: return
        if (!file.isInLocalFileSystem) return
        val target = workspace.model?.owningVariant(base, file.toNioPath()) ?: return
        selectVariant(target)
    }

    private fun selectVariant(target: String) {
        if (search.text.isNotEmpty()) search.text = ""
        for (i in 0 until tree.rowCount) {
            val node = tree.getPathForRow(i).lastPathComponent as Node
            if ((node.userObject as? Target)?.id == target) {
                tree.setSelectionRow(i)
                tree.scrollRowToVisible(i)
                return
            }
        }
    }

    private fun openManifest() {
        val target = current ?: return
        val module = workspace.model?.modules?.find { it.name == target.module } ?: return
        val file = base.resolve(module.dir).resolve("scpk.yaml").normalize()
        LocalFileSystem.getInstance().findFileByNioFile(file)?.let { OpenFileDescriptor(project, it).navigate(true) }
    }

    private fun settingsForTarget(compare: Boolean) {
        val target = current ?: return
        val model = workspace.model ?: return
        val other = if (compare) {
            val options = model.variants.filter { it != target }.sortedBy { it.module != target.module }.map { it.id }
            if (options.isEmpty()) return
            JOptionPane.showInputDialog(this, "Compare ${target.id} with", "Compare Variants",
                JOptionPane.QUESTION_MESSAGE, null, options.toTypedArray(), options.first()) as? String ?: return
        } else null
        query(listOfNotNull("config", target.id, other), details::setText) {
            if (target != current || workspace.model !== model || workspace.busy) return@query
            val rows = configurations(it).associateBy { config -> config.id }
            Comparison(project, base, model, rows.getValue(target.id), other?.let(rows::getValue)).show()
        }
    }

    private fun sample() {
        query(listOf("daemon", "top", "--once"), runtime::setText) {
            val workers = JsonParser.parseString(it).asJsonObject["daemons"].asJsonArray
            runtime.text = buildString {
                appendLine("Shared workers")
                if (workers.size() == 0) appendLine("No running daemons")
                for (item in workers) {
                    val worker = item.asJsonObject
                    fun field(name: String) = worker[name]?.takeUnless { v -> v.isJsonNull }?.asString ?: "—"
                    fun mib(name: String, divisor: Long) = field(name).toLongOrNull()?.let { size -> "${size / divisor} MiB" } ?: "—"
                    appendLine("\n${field("key")}  ·  ${field("state")}")
                    appendLine("CPU %  ${field("cpuPercent")}    RSS  ${mib("workerRssKb", 1024)}")
                    appendLine("Heap  ${mib("heapUsedBytes", 1048576)} / ${mib("heapMaxBytes", 1048576)}")
                    appendLine("Active  ${field("activeRequests")}    Clients  ${field("clients")}")
                    appendLine("Idle (s)  ${field("idleSeconds")}    Uptime (s)  ${field("uptimeSeconds")}")
                    appendLine("Recent workspaces  ${worker["workspaces"]?.asJsonArray?.size() ?: 0}")
                    worker["workspaces"]?.asJsonArray?.forEach { path -> appendLine(path.asString) }
                }
            }
        }
    }

    private fun query(args: List<String>, failed: (String) -> Unit, done: (String) -> Unit) {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val result = runCatching {
                val handler = CapturingProcessHandler(command(project, base, args + "--json"))
                handlers.add(handler)
                try {
                    if (closed) handler.destroyProcess()
                    val output = handler.runProcess(30000)
                    check(!output.isTimeout) { "scpk timed out" }
                    check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
                    output.stdout
                } finally { handlers.remove(handler) }
            }
            app.invokeLater {
                if (!closed && !project.isDisposed) {
                    runCatching { done(result.getOrThrow()) }.onFailure { failed(safeMessage(it.message ?: "scpk failed")) }
                }
            }
        }
    }

    fun focusConflict(module: String, projection: Projection?) {
        tabs.selectedComponent = compatibility
        compatibility.focus(module, projection)
    }

    override fun dispose() {
        workspace.subscribers.remove(compatibility.listener)
        session.listeners.remove(compatibility.listener)
        closed = true
        workspace.subscribers.remove(listener)
        workspace.subscribers.remove(updates.listener)
        session.selectInBrowser = null
        session.listeners.remove(updates.listener)
        session.listeners.remove(updateControls)
        handlers.forEach { it.destroyProcess() }
    }
}
