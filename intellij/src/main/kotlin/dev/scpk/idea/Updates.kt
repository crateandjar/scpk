package dev.scpk.idea

import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.*
import org.jetbrains.yaml.psi.YAMLMapping
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.*

internal fun navigate(project: Project, location: Location) {
    val ws = project.service<Workspace>()
    val base = ws.dependencies.conflictRoot ?: return
    val path = (ws.model?.path(base, location.file) ?: base.resolve(location.file)).normalize().takeIf { it.startsWith(base) } ?: return
    val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return
    var map = yamlFile(project, path)?.rootMapping()
    var offset = 0
    for (key in location.keys) {
        val entry = map?.getKeyValueByKey(key) ?: break
        offset = entry.textOffset
        map = entry.value as? YAMLMapping
    }
    OpenFileDescriptor(project, file, offset).navigate(true)
}

internal fun confirmText(project: Project, heading: String, text: String, action: String?): Boolean =
    object : DialogWrapper(project) {
        init {
            title = heading
            setOKButtonText(action ?: "Close")
            init()
        }
        override fun createActions() = if (action == null) arrayOf(okAction) else super.createActions()
        override fun createCenterPanel() = JBScrollPane(output().also {
            it.lineWrap = false
            it.text = text
            it.caretPosition = 0
        }).apply { preferredSize = Dimension(740, 380) }
    }.showAndGet()

internal fun showText(project: Project, heading: String, text: String) {
    confirmText(project, heading, text, null)
}

private data class Row(val pin: Pin, val offer: Offer?, val version: String?) {
    override fun toString() = "${pin.coord}   ${pin.current ?: "BOM"}" + (version?.let { " → $it" } ?: "")
}

internal class Updates(private val project: Project) : JPanel(BorderLayout()) {
    private val ws = project.service<Workspace>()
    private val session = ws.dependencies
    private val info = output()
    private val list = JBList<Row>()
    private val check = button("Check now") { session.checkUpdates() }
    private val auto = JBCheckBox("Daily", session.scheduled).apply {
        toolTipText = "Check configured repositories every 24 hours while this project is open"
        addActionListener { session.scheduled = isSelected }
    }
    private val open = button("Owner") {
        val pin = list.selectedValue?.pin ?: return@button
        if (!pin.managed) navigate(project, pin.owner)
        else {
            val imports = session.inventory?.importsFor(pin).orEmpty()
            val bom = JOptionPane.showInputDialog(this, "BOM imports in consuming variants. Source attribution is unavailable.",
                "Choose BOM", JOptionPane.PLAIN_MESSAGE, null, imports.toTypedArray(), imports.firstOrNull()) as? Pin
            bom?.let { navigate(project, it.owner) }
        }
    }
    private val chosen = mutableMapOf<String, String>()
    private val choose = button("Versions…") {
        val row = list.selectedValue ?: return@button
        val id = row.pin.id ?: return@button
        session.candidates(row.pin) { versions ->
            val options = (versions + listOfNotNull(row.offer?.compatible, row.offer?.latest)).distinct()
            if (options.isEmpty()) showText(project, row.pin.coord, "No eligible versions found.")
            else {
                val labeled = options.associateBy { version ->
                    when {
                        version in versions || version == row.offer?.compatible -> "$version · compatible"
                        else -> "$version · latest, possibly incompatible"
                    }
                }
                val key = JOptionPane.showInputDialog(this, row.pin.coord, "Choose exact version",
                    JOptionPane.PLAIN_MESSAGE, null, labeled.keys.toTypedArray(), labeled.keys.first()) as? String
                if (key != null) chosen[id] = labeled.getValue(key)
            }
        }
    }
    private val preview = button("Preview…") {
        val changes = list.selectedValuesList.map { Change(it.pin.id!!, it.pin.current!!, it.version!!) }
        session.update(changes) { plan ->
            confirmText(project, "Review ${changes.size} updates", plan.description +
                "\nExact pins may break compatibility. Applying installs dependencies and updates the lock.", "Apply and install")
        }
    }
    private var data: Inventory? = null
    private var report: Report? = null
    val listener: () -> Unit = { render() }

    init {
        add(row(check, auto), BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(list), JBScrollPane(info)).apply { resizeWeight = 0.56 })
        add(row(open, choose, preview), BorderLayout.SOUTH)
        list.addListSelectionListener { describe() }
        render()
    }

    private fun render() {
        val before = list.selectedValuesList.map { it.pin }.toSet()
        if (data !== session.inventory) {
            data = session.inventory
            chosen.clear()
        }
        report = session.report
        val rows = data?.pins.orEmpty().map { pin ->
            val offer = report?.offers?.get(pin.id)?.takeIf { it.current == pin.current }
            Row(pin, offer, chosen[pin.id] ?: offer?.compatible)
        }.sortedBy { it.offer == null }
        list.setListData(rows.toTypedArray())
        list.selectedIndices = rows.indices.filter { rows[it].pin in before }.toIntArray()
        if (list.isSelectionEmpty && rows.isNotEmpty()) list.selectedIndex = 0
        describe()
    }

    private fun describe() {
        val rows = list.selectedValuesList
        val row = rows.singleOrNull()
        val enabled = !session.working && !session.applying && data != null && !ws.busy && ws.error == null
        check.isEnabled = enabled
        choose.isEnabled = enabled && row?.pin?.id != null
        open.text = if (row?.pin?.managed == true) "BOMs…" else "Owner"
        open.isEnabled = row != null && (!row.pin.managed || data?.importsFor(row.pin)?.isNotEmpty() == true)
        preview.isEnabled = enabled && !ws.frozen && rows.isNotEmpty() && rows.all { it.version != null && it.pin.id != null && it.pin.current != null }
        info.text = buildString {
            if (session.updateResult.isNotBlank()) appendLine(session.updateResult)
            if (session.message.isNotBlank() && session.message != session.updateResult) appendLine(session.message)
            appendLine(report?.summary ?: "Check now queries your configured repositories.")
            if (ws.frozen) appendLine("Turn off Frozen lock before updating.")
            if (row != null) {
                appendLine(row.pin.owner)
                row.offer?.let { appendLine(it.description) }
                if (row.pin.managed) appendLine("Managed version. Inspect the imported BOMs to update it.")
                row.pin.consumers.forEach { appendLine("${it.variant} · ${it.scope} · ${it.mavenModule}") }
            } else if (rows.isNotEmpty()) appendLine("${rows.size} owners selected")
            appendLine("\nSelect one or more pins to preview. Only compatible suggestions are preselected.")
        }
        info.caretPosition = 0
    }
}
