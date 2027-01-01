package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.*
import java.awt.BorderLayout
import javax.swing.*

data class ConflictOwner(val id: String, val coord: String, val current: String, val file: String,
                         val path: List<String>, val variant: String, val scope: String) {
    val location get() = Location(file, path + coord)
    override fun toString() = "$coord · $current · $scope · $file"
}

data class RequestStep(val module: String, val declared: String, val requested: String, val selected: String,
                       val parent: Int?, val index: Int, val node: Int, val owner: ConflictOwner?,
                       val management: String?, val managedVersion: String?) {
    val pair get() = "$module   $requested → $selected"
    fun occurrence(other: RequestStep) = parent == other.parent && index == other.index && node == other.node
}

data class Finding(val variant: String, val classpath: String, val system: String, val request: RequestStep,
                   val scheme: String?, val schemeSource: String, val policy: String, val severity: String,
                   val verdict: String, val force: String?, val paths: List<List<RequestStep>>, val truncated: Boolean) {
    val group get() = request.pair
    val context get() = "$variant · $classpath · $system"
    val owners get() = paths.sortedByDescending { it.lastOrNull()?.occurrence(request) == true }
        .flatten().mapNotNull { it.owner }.plus(listOfNotNull(request.owner)).distinctBy { it.id }
    val risk get() = when (verdict) {
        "incompatible" -> "Binary compatibility risk"
        "compatible" -> "Compatible by scheme"
        else -> "Compatibility unknown"
    }
    override fun toString() = "$context · $risk"
    fun describe() = buildString {
        appendLine(request.pair)
        appendLine(context)
        appendLine("$risk · ${scheme ?: "no scheme"} ($schemeSource)")
        appendLine("Policy $policy · $severity")
        force?.let { appendLine("Forced by $it. Forcing a version does not establish compatibility.") }
        appendLine("Changing enforcement to warn or off leaves the selected code unchanged.")
        for (path in paths) {
            val losing = path.lastOrNull()?.occurrence(request) == true
            appendLine()
            appendLine(if (losing) "Losing request" else "Competing request")
            for (edge in path) {
                appendLine("  #${edge.node}  ${edge.module}  ${edge.requested} → ${edge.selected}")
                edge.management?.let { appendLine("    ${edge.declared.ifBlank { "managed" }} · $it → ${edge.managedVersion}") }
                edge.owner?.let { appendLine("    ${it.variant} · ${it.scope} · ${it.location}") }
            }
        }
        if (truncated) appendLine("Partial paths · cycle or path limit. Losing edge ${request.parent ?: "root"}[${request.index}] → #${request.node}")
    }
}

internal fun findings(obj: JsonObject, key: String = "findings"): List<Finding> {
    val gson = Gson()
    return obj[key]?.asJsonArray?.map { gson.fromJson(it, Finding::class.java) }.orEmpty()
}

internal fun failedFindings(json: String) = runCatching {
    val obj = JsonParser.parseString(json).asJsonObject
    require(obj["schemaVersion"].asInt == 1 && !obj["ok"].asBoolean)
    findings(obj["error"].asJsonObject)
}.getOrDefault(emptyList())

internal data class Repair(val details: String, val token: String?, val variants: List<String>)

internal fun repairPreview(json: String, chosen: Finding, change: Change): Repair {
    val obj = contract(json)
    val actual = obj["changes"].asJsonArray.single().asJsonObject
    require(Gson().fromJson(actual, Change::class.java) == change && obj["install"].isJsonNull)
    val variants = obj["affectedVariants"].asJsonArray.map { it.asString }
    val removed = findings(obj, "removed")
    val introduced = findings(obj, "introduced")
    val verified = obj["policyPassed"].asBoolean && introduced.all { it.verdict == "compatible" } &&
        removed.any { it.group == chosen.group && it.context == chosen.context && it.verdict == chosen.verdict }
    val token = obj["confirmation"]?.takeIf { verified && !it.isJsonNull }?.asString
    val details = buildString {
        appendLine("${actual["coord"].asString}   ${change.from} → ${change.to}")
        appendLine("Pin consumers · ${actual["variants"].asJsonArray.joinToString { it.asString }}")
        appendLine("Affected test targets · ${variants.joinToString()}")
        appendLine(if (obj["policyPassed"].asBoolean) "Conflict policy passed" else "Blocked by conflict policy")
        if (token == null) appendLine("Unverified repair. Apply is disabled.")
        for ((label, rows) in listOf("Removed" to removed, "Persistent" to findings(obj, "persistent"), "Introduced" to introduced)) {
            appendLine("\n$label · ${rows.size}")
            rows.forEach { appendLine("  ${it.group} · $it${it.force?.let { reason -> " · forced by $reason" }.orEmpty()}") }
        }
        for (item in obj["classpaths"].asJsonArray) {
            val cp = item.asJsonObject
            appendLine("\n${cp["variant"].asString} · ${cp["classpath"].asString} · ${cp["system"].asString}")
            appendLine(compareOrdered(cp["before"].asJsonArray.map { it.asString }, cp["after"].asJsonArray.map { it.asString }))
        }
        obj["warnings"]?.asJsonArray?.forEach { appendLine(safeMessage(it.asString)) }
    }
    return Repair(details, token, variants)
}

internal fun showCompatibility(project: Project, module: String, projection: Projection? = null) {
    val window = ToolWindowManager.getInstance(project).getToolWindow("scpk") ?: return
    window.activate({ (window.contentManager.selectedContent?.component as? Browser)?.focusConflict(module, projection) })
}

internal class Compatibility(private val project: Project) : JPanel(BorderLayout()) {
    private val workspace = project.service<Workspace>()
    private val session = workspace.dependencies
    private val filter = JComboBox(arrayOf("All evictions", "Violations", "Unknown metadata", "Forced"))
    private val groups = JComboBox<String>()
    private val contexts = JBList<Finding>()
    private val explanation = output()
    private val source = output().apply { rows = 2 }
    private val pins = JComboBox<ConflictOwner>()
    private val version = JBTextField(12).apply { emptyText.text = "Exact version" }
    private val suggest = button("Versions…") {
        val pin = owner() ?: return@button
        session.repairCandidates(pin) { versions ->
            if (versions.isEmpty()) return@repairCandidates showText(project, "Candidate versions",
                "No compatible upgrades found. You can simulate an exact version.")
            val chosen = JOptionPane.showInputDialog(this, "Candidate versions are unverified until simulated.",
                "Candidate upgrades", JOptionPane.PLAIN_MESSAGE, null, versions.toTypedArray(), versions.first()) as? String
            if (chosen != null && owner() == pin) version.text = chosen
        }
    }
    private val jump = button("Open pin") { owner()?.let { navigate(project, it.location) } }
    private val preview = button("Simulate…") {
        val pin = owner() ?: return@button
        val to = version.text.trim()
        if (to.isNotEmpty()) session.repair(contexts.selectedValue ?: return@button, Change(pin.id, pin.current, to))
    }
    private val tests = button("Run affected tests…") {
        val model = workspace.model ?: return@button
        val root = workspace.reload.inputs?.base ?: return@button
        val targets = model.variants.filter { it.hasTests && it.id in session.affected }.map { it.id }
        if (targets.isEmpty()) return@button showText(project, "Affected tests", "No affected targets with tests.")
        if (confirmText(project, "Run affected tests?", targets.joinToString("\n"), "Run tests") &&
            workspace.model === model && !workspace.busy && workspace.error == null && !session.applying)
            launch(project, root, listOf("test") + targets, false)
    }
    private fun owner() = pins.selectedItem as? ConflictOwner
    private var visibleRows = emptyList<Finding>()
    private var rebuilding = false
    val listener: () -> Unit = { refresh() }
    init {
        val header = JPanel(BorderLayout()).apply {
            add(JBScrollPane(source), BorderLayout.NORTH)
            add(filter, BorderLayout.WEST)
            add(groups)
        }
        add(header, BorderLayout.NORTH)
        add(JBSplitter(true, 0.32f).apply {
            firstComponent = JBScrollPane(contexts)
            secondComponent = JBScrollPane(explanation)
        })
        add(JPanel(BorderLayout()).apply {
            add(pins, BorderLayout.NORTH)
            add(row(jump, suggest, tests))
            add(row(JBLabel("Hypothesis"), version, preview), BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        filter.addActionListener { refresh() }
        groups.addActionListener { if (!rebuilding) selectGroup() }
        contexts.addListSelectionListener { if (!rebuilding && !it.valueIsAdjusting) describe() }
        pins.addActionListener { version.text = "" }
        refresh()
    }

    fun focus(module: String, projection: Projection?) {
        filter.selectedIndex = 0
        val match = visibleRows.find { it.request.module == module && (projection == null ||
            it.variant == projection.variant && it.classpath == projection.scope && it.system == projection.system) }
        if (match == null) {
            groups.selectedIndex = -1
            explanation.text = "No eviction recorded for $module in this context."
        } else {
            groups.selectedItem = match.group
            contexts.setSelectedValue(match, true)
        }
    }

    private fun refresh() {
        val old = groups.selectedItem
        source.text = listOf(session.evidenceLabel, session.message, session.updateResult).filter { it.isNotBlank() }.joinToString("\n")
        visibleRows = session.conflicts.filter {
            when (filter.selectedIndex) {
                1 -> it.verdict == "incompatible"
                2 -> it.verdict == "unknown"
                3 -> it.force != null
                else -> true
            }
        }
        val keys = visibleRows.map { it.group }.distinct()
        rebuilding = true
        groups.model = DefaultComboBoxModel(keys.toTypedArray())
        if (old in keys) groups.selectedItem = old
        selectGroup()
        tests.isEnabled = session.affected.isNotEmpty() && workspace.error == null && !workspace.busy && !session.applying
    }

    private fun selectGroup() {
        val old = contexts.selectedValue
        val rows = visibleRows.filter { it.group == groups.selectedItem }
        rebuilding = true
        contexts.setListData(rows.toTypedArray())
        contexts.selectedIndex = rows.indexOf(old).takeIf { it >= 0 } ?: if (rows.isEmpty()) -1 else 0
        rebuilding = false
        describe()
    }

    private fun describe() {
        val f = contexts.selectedValue
        explanation.text = f?.describe().orEmpty()
        explanation.caretPosition = 0
        val options = f?.owners.orEmpty()
        if (options != (0 until pins.itemCount).map { pins.getItemAt(it) }) {
            pins.model = DefaultComboBoxModel(options.toTypedArray())
            version.text = ""
        }
        jump.isEnabled = pins.itemCount > 0
        suggest.isEnabled = jump.isEnabled && !session.working && !session.applying && !workspace.busy && !workspace.frozen
        preview.isEnabled = suggest.isEnabled
    }
}
