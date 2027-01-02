package dev.scpk.idea

import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.*
import com.intellij.openapi.project.*
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.*
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.Dimension
import java.beans.PropertyChangeListener
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode as Node
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

internal class GraphFile : LightVirtualFile("scpk dependencies") {
    init { isWritable = false }
}

internal fun openGraph(project: Project, id: String) {
    val session = project.service<Workspace>().dependencies
    session.select(id, true)
    OpenFileDescriptor(project, session.graphFile).navigate(true)
}

class ExploreFile : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    private fun target(e: AnActionEvent): String? {
        val ws = e.project?.getServiceIfCreated(Workspace::class.java) ?: return null
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { it.isInLocalFileSystem } ?: return null
        return ws.model?.owningVariant(ws.reload.inputs?.base ?: return null, file.toNioPath())
    }
    override fun update(e: AnActionEvent) { e.presentation.isEnabledAndVisible = target(e) != null }
    override fun actionPerformed(e: AnActionEvent) { openGraph(e.project ?: return, target(e) ?: return) }
}

class GraphProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file is GraphFile
    override fun getEditorTypeId() = "scpk.graph"
    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
    override fun createEditor(project: Project, file: VirtualFile) = GraphEditor(project, file)
}

internal data class Item(val label: String, val id: String? = null, val location: Location? = null,
                         val key: String? = null, val index: Int? = null, val testEdge: Edge? = null) {
    override fun toString() = label
}

internal data class WorkspaceRequest(val variant: String, val scope: String, val version: String?, val location: Location) {
    override fun toString() = "$variant · $scope · ${version ?: "BOM"} · $location"
}

// A locked occurrence has no link to a particular declaration. Reconciliation can also change its version.
internal fun Inventory.possibleRequests(artifact: Artifact) = byModule[artifact.module].orEmpty().distinct().flatMap { pin ->
    pin.consumers.filter { it.mavenModule == artifact.module && it.classifier == artifact.classifier }
        .map { WorkspaceRequest(it.variant, it.scope, pin.current, pin.owner) }
}.distinct()

/** Materialize a single level at a time. Detect cycles along this path, never globally. */
internal class PathsTree : Tree() {
    private var expandable: (Item) -> Boolean = { false }
    private var neighbors: (Item) -> List<Item> = { emptyList() }
    private val root = Node()
    private val data = DefaultTreeModel(root)
    val current get() = (lastSelectedPathComponent as? Node)?.userObject as? Item
    init {
        model = data
        isRootVisible = false
        showsRootHandles = true
        getAccessibleContext().accessibleName = "Dependency paths"
        addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillCollapse(event: TreeExpansionEvent) {}
            override fun treeWillExpand(event: TreeExpansionEvent) {
                val node = event.path.lastPathComponent as Node
                if (node.childCount != 1 || (node.firstChild as Node).userObject != null) return
                node.removeAllChildren()
                val path = event.path.path.mapNotNull { (it as Node).userObject as? Item }
                neighbors(path.last()).forEach { child ->
                    val cycle = path.any { if (child.index != null) child.index == it.index else child.id != null && child.id == it.id }
                    node.add(if (cycle) Node(child.copy(label = "$child  ↩ cycle")) else branch(child))
                }
                data.nodeStructureChanged(node)
            }
        })
    }

    private fun branch(item: Item) = Node(item).apply {
        if (expandable(item)) add(Node())
    }
    fun selectArtifact(key: String) {
        val child = root.children().asSequence().filterIsInstance<Node>().firstOrNull {
            (it.userObject as? Item)?.key == key
        } ?: return
        selectionPath = TreePath(child.path)
        scrollPathToVisible(selectionPath)
    }
    fun display(roots: List<Item>, hasChildren: (Item) -> Boolean = { false }, children: (Item) -> List<Item>) {
        expandable = hasChildren
        neighbors = children
        root.removeAllChildren()
        roots.forEach { root.add(branch(it)) }
        data.reload()
        if (root.childCount > 0) selectionPath = TreePath((root.firstChild as Node).path)
    }
}

class GraphEditor(private val project: Project, private val source: VirtualFile) : UserDataHolderBase(), FileEditor {
    private val workspace = project.service<Workspace>()
    private val session = workspace.dependencies
    private val view = JPanel(BorderLayout())
    private val tree = PathsTree()
    private val variant = JComboBox<String>()
    private val scope = JComboBox(classpaths.keys.toTypedArray())
    private val system = JComboBox<String>()
    private val mode = JComboBox(arrayOf("Workspace", "Artifacts", "Ordered classpath", "Declarations"))
    private val reverse = JBCheckBox("Used by")
    private val search = JBTextField(18).apply { emptyText.text = "Filter or find a node" }
    private val details = output()
    private val status = JBLabel()
    private val jump = button("Declaration") { selectedLocation()?.let { navigate(project, it) } }
    private val extract = button("Extract shared test helpers…") {
        val edge = tree.current?.testEdge ?: return@button
        session.extractTestkit(edge, { plan ->
            confirmText(project, "Extract shared test helpers", plan.describe(), "Move files and install")
        }, { showText(project, "Extract shared test helpers", it) })
    }
    private val affected = button("Affected tests…") { testAffected() }
    private val compare = button("Compare…") { comparePaths() }
    private val diagnose = button("Compatibility") {
        val module = inventory?.artifacts?.get(tree.current?.key)?.module ?: return@button
        showCompatibility(project, module, projection())
    }
    private var shown: LinkReport? = null
    private val baseline = button("Compare JAR…") {
        val observation = shown?.observation ?: return@button
        val picker = JFileChooser().apply { dialogTitle = "Choose the requested JAR for local comparison" }
        if (picker.showOpenDialog(view) == JFileChooser.APPROVE_OPTION)
            session.inspect(observation, picker.selectedFile.toPath())
    }
    private val why = button("Why offline?") {
        val p = projection() ?: return@button
        val module = inventory?.artifacts?.get(tree.current?.key)?.module ?: return@button
        session.why(p, module) { showText(project, "Paths to $module · ${p.variant}", it) }
    }
    private var snapshot: Snapshot? = null
    private var inventory: Inventory? = null
    private var graph: WorkspaceGraph? = null
    private var changing = false
    private var closed = false
    private val listener: () -> Unit = { refresh() }

    init {
        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(row(variant, mode, scope, system))
            add(row(search, reverse, jump, affected, compare, why, diagnose, baseline))
            add(row(extract, status))
        }
        view.add(header, BorderLayout.NORTH)
        view.add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(tree), JBScrollPane(details)).apply {
            resizeWeight = 0.75
            bottomComponent.preferredSize = Dimension(300, 155)
        })
        variant.addActionListener { if (!changing) (variant.selectedItem as? String)?.let { session.select(it, true); render() } }
        listOf(mode, scope, system).forEach { it.addActionListener { if (!changing) render() } }
        reverse.addActionListener { render() }
        search.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) { if (!changing) render() }
        })
        tree.addTreeSelectionListener { describe() }
        tree.registerKeyboardAction({ jump.doClick() }, KeyStroke.getKeyStroke("ENTER"), JComponent.WHEN_FOCUSED)
        session.listeners.add(listener)
        workspace.subscribers.add(listener)
        refresh()
    }

    private fun refresh() {
        if (closed) return
        if (snapshot !== workspace.model || inventory !== session.inventory || variant.selectedItem != session.selected) {
            changing = true
            val old = system.selectedItem
            if (snapshot !== workspace.model) {
                snapshot = workspace.model
                graph = snapshot?.let(::WorkspaceGraph)
                variant.model = DefaultComboBoxModel(graph?.targets?.keys.orEmpty().toTypedArray())
            }
            inventory = session.inventory
            variant.selectedItem = session.selected
            val systems = inventory?.systems.orEmpty()
            system.model = DefaultComboBoxModel(systems.toTypedArray())
            system.selectedItem = listOf(old, snapshot?.system).firstOrNull { it in systems } ?: systems.firstOrNull()
            changing = false
            render()
        }
        if (shown !== session.linkage) {
            shown = session.linkage
            shown?.let { report ->
                changing = true
                mode.selectedIndex = 2
                scope.selectedItem = report.observation.trace.scope
                system.selectedItem = report.observation.trace.system
                search.text = ""
                changing = false
                render()
                report.key?.let(tree::selectArtifact)
            }
        }
        status.text = listOfNotNull(workspace.error?.let { "Sync failed · last import" },
            session.message.takeIf { it.isNotBlank() }?.lineSequence()?.first(),
            inventory?.evidence ?: if (snapshot == null) "Link an scpk workspace" else null).joinToString("  ·  ")
        describe()
    }

    private fun projection() = (variant.selectedItem as? String)?.let { id ->
        (system.selectedItem as? String)?.let { Projection(id, scope.selectedItem as String, it) }
    }

    private fun render() {
        val kind = mode.selectedIndex
        val data = inventory
        val p = projection()
        val id = variant.selectedItem as? String
        val filter = search.text.trim()
        scope.isEnabled = kind in 1..2 && p != null
        system.isEnabled = scope.isEnabled
        compare.isEnabled = p != null
        reverse.isEnabled = kind < 2
        affected.isVisible = kind == 0
        diagnose.isVisible = kind in 1..2
        why.isVisible = kind in 1..2
        val workspaceGraph = graph
        if (workspaceGraph == null || id == null) tree.display(emptyList()) { emptyList() }
        else if (kind == 0) {
            val upstream = !reverse.isSelected
            val edges = if (upstream) workspaceGraph.outgoing else workspaceGraph.incoming
            val starts = if (filter.isEmpty()) listOf(id) else workspaceGraph.targets.keys.filter { it.contains(filter, true) }
            tree.display(starts.map { Item(it, it) }, { it.id in edges }) { item ->
                edges[item.id].orEmpty().map { e ->
                    val next = if (upstream) e.to else e.from
                    Item("$next   ·  ${e.scope}" + if (e.targetTest) " → tests" else "", next, workspaceGraph.declaration(e),
                        testEdge = e.takeIf { it.targetTest })
                }
            }
            if (filter.isEmpty()) tree.expandRow(0)
        } else if (kind == 3 || p == null || data == null) {
            val declarations = data?.pins.orEmpty().filter { pin ->
                pin.consumers.any { it.variant == id } && pin.toString().contains(filter, true)
            }
            tree.display(declarations.map { Item(it.toString(), location = it.owner) }) { emptyList() }
        } else {
            val topology = data.graph(p)
            if (kind == 2 || topology == null) {
                val items = data.ordered(p).mapIndexed { i, key -> Item("${i + 1}.  $key", key = key) }
                tree.display(items.filter { it.label.contains(filter, true) }) { emptyList() }
            } else {
                val back = reverse.isSelected
                fun item(i: Int): Item {
                    val key = topology.nodes[i].artifact
                    return Item("${key ?: "POM or ambiguous publication"}   ·  #$i", key = key, index = i)
                }
                val starts = if (back || filter.isNotEmpty()) topology.nodes.indices.toList() else topology.roots
                fun adjacent(parent: Item): List<Int> {
                    val i = requireNotNull(parent.index)
                    return if (back) topology.parents[i] else topology.nodes[i].children
                }
                tree.display(starts.map(::item).filter { it.label.contains(filter, true) },
                    { adjacent(it).isNotEmpty() }) { adjacent(it).map(::item) }
            }
        }
        describe()
    }

    private fun declaration(item: Item): Location? {
        item.location?.let { return it }
        val module = graph?.modules?.get(graph?.targets?.get(item.id)?.module) ?: return null
        return Location(java.nio.file.Path.of(module.dir).resolve("scpk.yaml").toString(), emptyList())
    }

    private fun selectedLocation(): Location? {
        val item = tree.current ?: return null
        val data = inventory
        val artifact = data?.artifacts?.get(item.key) ?: return declaration(item)
        val options = data.possibleRequests(artifact)
        if (options.isEmpty()) return null
        val chosen = JOptionPane.showInputDialog(view,
            "Choose a request to inspect. It may belong to a different variant or classpath.",
            "Possible workspace requests for ${artifact.module}", JOptionPane.PLAIN_MESSAGE,
            null, options.toTypedArray(), options.first()) as? WorkspaceRequest
        return chosen?.location
    }

    private fun describe() {
        val item = tree.current
        val data = inventory
        val artifact = data?.artifacts?.get(item?.key)
        val requests = if (artifact == null) emptyList() else data.possibleRequests(artifact)
        jump.text = if (artifact == null) "Declaration" else "Possible workspace requests…"
        jump.isEnabled = if (artifact == null) item?.let(::declaration) != null else requests.isNotEmpty()
        extract.isVisible = item?.testEdge != null
        extract.isEnabled = workspace.error == null && !workspace.busy && !session.working && !session.applying
        affected.isEnabled = item?.id != null && workspace.error == null && !workspace.busy && !session.applying
        diagnose.isEnabled = artifact != null && !workspace.busy
        why.isEnabled = artifact != null && projection()?.let { it.scope == "test-runtime" && data.graph(it) != null } == true && !session.working
        val report = shown?.takeIf { it.key == item?.key && it.observation.trace.projection == projection() }
        baseline.isVisible = report != null
        baseline.isEnabled = !session.working
        details.text = buildString {
            if (report != null) appendLine(report.text)
            if (item == null) { append("No matches in this view."); return@buildString }
            appendLine(item)
            if (artifact != null) {
                appendLine("Selected ${artifact.version} · ${artifact.module}")
                if (requests.isEmpty()) appendLine("No matching direct request in this workspace.")
                else {
                    appendLine("Possible workspace requests · the lock does not identify which request led to this occurrence.")
                    requests.forEach { appendLine(it) }
                }
            } else declaration(item)?.let { appendLine(it) }
            if (item.index != null) appendLine("Only recorded edges are shown. Exclusion reasons are unavailable in this contract.")
        }
        details.caretPosition = 0
    }

    private fun testAffected() {
        val id = tree.current?.id ?: return
        val tests = graph?.affected(id).orEmpty()
        val base = workspace.reload.inputs?.base ?: return
        if (tests.isEmpty()) return showText(project, "Affected tests", "No test targets for $id or its dependents.")
        val before = snapshot
        if (confirmText(project, "Test ${tests.size} affected targets?", tests.joinToString("\n"), "Run tests") &&
            workspace.model === before && !workspace.busy && workspace.error == null && !session.applying)
            launch(project, base, listOf("test") + tests, false)
    }

    private fun comparePaths() {
        val data = inventory ?: return
        val first = projection() ?: return
        val target = JComboBox(data.variantsAvailable.toTypedArray()).apply { selectedItem = first.variant }
        val other = JComboBox(classpaths.keys.toTypedArray()).apply { selectedItem = "test-runtime" }
        val os = JComboBox(data.systems.toTypedArray()).apply { selectedItem = first.system }
        if (JOptionPane.showConfirmDialog(view, row(target, other, os), "Compare ordered classpaths",
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return
        val second = Projection(target.selectedItem as String, other.selectedItem as String, os.selectedItem as String)
        showText(project, "${first.variant} / ${first.scope} / ${first.system}  ↔  ${second.variant} / ${second.scope} / ${second.system}",
            compareOrdered(data.ordered(first), data.ordered(second)))
    }

    override fun getComponent() = view
    override fun getPreferredFocusedComponent(): JComponent = tree
    override fun getFile() = source
    override fun getName() = "scpk dependencies"
    override fun isModified() = false
    override fun isValid() = !closed
    override fun setState(state: FileEditorState) {}
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun dispose() {
        closed = true
        workspace.subscribers.remove(listener)
        session.listeners.remove(listener)
    }
}

internal fun compareOrdered(a: List<String>, b: List<String>) = buildString {
    val left = a.toSet()
    val right = b.toSet()
    fun line(i: Int, key: String, other: Set<String>, sign: String) {
        appendLine("   $sign ${i + 1}   $key" + if (key !in other) "  (only here)" else "")
    }
    repeat(maxOf(a.size, b.size)) { i ->
        val x = a.getOrNull(i)
        val y = b.getOrNull(i)
        if (x == y) appendLine("      ${i + 1}   $x")
        else {
            if (x != null) line(i, x, right, "−")
            if (y != null) line(i, y, left, "+")
        }
    }
}
