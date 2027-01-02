package dev.scpk.idea

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.*
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.GridLayout
import java.nio.file.Path
import javax.swing.*
import javax.swing.table.DefaultTableModel

internal data class Origin(val file: String, val key: String) {
    override fun toString() = "$file  ·  $key"
}
internal data class Effective(val id: String, val values: Map<String, String>, val sources: Map<String, List<Origin>>)

// Only display build settings. A config response can also contain environment and generator commands.
internal fun configurations(json: String): List<Effective> = JsonParser.parseString(json).asJsonArray.map { entry ->
    configuration(entry.asJsonObject)
}

internal fun configuration(item: JsonObject): Effective {
    val keys = listOf("module", "platform", "scala", "release", "mainClass", "scalacOptions", "javacOptions",
        "testWorkingDir", "testParallelism", "sources", "resources", "testSources", "testResources", "outDir", "versionScheme")
    val values = keys.mapNotNull { key ->
        item[key]?.let { value ->
            key to safeMessage(when {
                value.isJsonArray -> value.asJsonArray.joinToString("  ") { it.asString }
                value.isJsonPrimitive -> value.asString
                else -> value.toString()
            })
        }
    }.toMap()
    val sources = item.getAsJsonObject("settingSources")?.entrySet()?.associate { (name, steps) ->
        name to steps.asJsonArray.map { Origin(it.asJsonObject["file"].asString, it.asJsonObject["key"].asString) }
    }.orEmpty()
    return Effective(item["id"].asString, values, sources)
}

internal class Comparison(
    private val owner: Project, private val base: Path, private val snapshot: Snapshot,
    private val left: Effective, private val right: Effective?, private val trees: WorktreeComparison? = null
) : DialogWrapper(owner) {
    init {
        title = if (trees == null) "scpk Effective Settings" else "Compare ${left.id} across worktrees"
        init()
    }
    override fun createActions() = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val configs = listOfNotNull(left, right)
        val differences = JBCheckBox("Differences only").apply { isVisible = right != null }
        val table = JBTable()
        val trace = JPanel(GridLayout(0, 1))
        fun refreshTrace() {
            trace.removeAll()
            if (table.selectedRow >= 0) {
                val key = table.getValueAt(table.selectedRow, 0).toString()
                val config = configs.getOrNull(table.selectedColumn - 1) ?: left
                val origins = config.sources[key].orEmpty()
                if (origins.isEmpty()) trace.add(JBLabel("No shared origin reported for $key"))
                for (step in origins) {
                    if (trees != null) {
                        trace.add(JBLabel(step.toString()))
                        continue
                    }
                    trace.add(JButton(step.toString()).apply {
                        horizontalAlignment = SwingConstants.LEFT
                        addActionListener {
                            if (owner.service<Workspace>().model !== snapshot) {
                                setErrorText("Sync changed the workspace. Reopen Settings.")
                                return@addActionListener
                            }
                            val path = snapshot.path(base, step.file)
                            val psi = if (path.startsWith(base)) settingDeclaration(owner, path, step.key) else null
                            if (psi == null) setErrorText("Declaration unavailable. Save your changes and reload.")
                            else {
                                val descriptor = OpenFileDescriptor(owner, psi.containingFile.virtualFile, psi.textOffset)
                                close(OK_EXIT_CODE)
                                descriptor.navigate(true)
                            }
                        }
                    })
                }
            }
            trace.revalidate()
            trace.repaint()
        }
        fun populate() {
            val columns = if (trees == null) listOf("Setting") + configs.map { it.id }
                else listOf("Setting or request", "− ${trees.left.label}", "+ ${trees.right.label}")
            val rows = object : DefaultTableModel(columns.toTypedArray(), 0) {
                override fun isCellEditable(row: Int, column: Int) = false
            }
            for (key in configs.flatMap { it.values.keys }.distinct()) {
                val values = configs.map { it.values[key] ?: "—" }
                if (!differences.isSelected || values.distinct().size > 1)
                    rows.addRow((listOf(key) + values).toTypedArray())
            }
            table.model = rows
            if (rows.rowCount > 0) table.changeSelection(0, 1, false, false)
            refreshTrace()
        }
        table.cellSelectionEnabled = true
        table.selectionModel.addListSelectionListener { refreshTrace() }
        table.columnModel.selectionModel.addListSelectionListener { refreshTrace() }
        differences.addActionListener { populate() }
        populate()
        val settings = JPanel(BorderLayout(0, 6)).apply {
            preferredSize = JBUI.size(800, 500)
            add(differences, BorderLayout.NORTH)
            add(JBScrollPane(table))
            add(trace, BorderLayout.SOUTH)
        }
        return trees?.panel(settings, snapshot.system) ?: settings
    }
}
