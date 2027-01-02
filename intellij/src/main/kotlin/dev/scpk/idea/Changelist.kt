package dev.scpk.idea

import com.google.gson.Gson
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import java.nio.file.Path

internal data class FileChange(val before: String?, val after: String?, val previous: String? = null)
internal data class ChangeChoice(val id: String?, val label: String, val count: Int) {
    override fun toString() = "$label ($count)"
}

internal interface Changelists {
    fun choices(base: Path): List<ChangeChoice>
    fun read(base: Path, model: Snapshot, choice: ChangeChoice): List<FileChange>
}

internal data class TestSelection(val changes: List<FileChange>, val fallback: List<String>,
                                  val reasons: Map<String, List<String>>) {
    val arguments get() = if (reasons.isEmpty()) emptyList() else listOf("test") + reasons.keys

    fun describe(model: Snapshot, executable: String) = buildString {
        if (fallback.isNotEmpty()) {
            appendLine("Full workspace recommended")
            fallback.forEach { appendLine("  $it") }
            appendLine()
        }
        if (arguments.isEmpty()) appendLine("No affected test targets.")
        else appendLine(ParametersListUtil.join(listOf(executable) + arguments))
        appendLine("Tests use saved files, including edits from other changelists.")
        val indexed = model.variants.filter { it.primary }.map { it.id }.toSet()
        for ((target, why) in reasons) {
            appendLine()
            appendLine(target + if (target in indexed) "" else " · not indexed")
            why.forEach { appendLine("  $it") }
        }
        appendLine("\nChanged files")
        for (change in changes) appendLine(listOfNotNull(change.before, change.after).distinct().joinToString(" → "))
    }

    companion object {
        fun preview(model: Snapshot, changes: List<FileChange>, invoke: (List<String>) -> String): TestSelection {
            check(changes.isNotEmpty()) { "No changes remain in this workspace." }
            val input = Files.createTempFile("scpk-changes-", ".json")
            try {
                Files.writeString(input, Gson().toJson(mapOf("schemaVersion" to 1, "changes" to changes)))
                val result = contract(invoke(listOf("ide", "affected", "--changes", input.toString())))
                val fallback = result["fallback"].asJsonArray.map { it.asString }
                val reasons = result["targets"].asJsonObject.entrySet().associate { entry ->
                    entry.key to entry.value.asJsonArray.map { it.asString }
                }
                val tests = model.variants.filter { it.hasTests }.map { it.id }.toSet()
                check(tests.containsAll(reasons.keys) && reasons.values.none { it.isEmpty() } &&
                    (fallback.isEmpty() || reasons.keys == tests)) { "Test targets changed. Reload and preview again." }
                return TestSelection(changes, fallback, reasons)
            } finally {
                Files.deleteIfExists(input)
            }
        }
    }
}

internal fun showChangelists(project: Project, base: Path, model: Snapshot, lists: Changelists, choices: List<ChangeChoice>) {
    val workspace = project.service<Workspace>()
    if (choices.isEmpty()) return showText(project, "Test changelist", "No local changes in this workspace.")
    val picker = ComboBox(choices.toTypedArray())
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Test changelist"
            setOKButtonText("Preview tests")
            init()
        }
        override fun createCenterPanel() = picker
        override fun getPreferredFocusedComponent() = picker
    }
    if (!dialog.showAndGet()) return
    val selected = picker.selectedItem as? ChangeChoice ?: return
    workspace.dependencies.previewAffected(model, { lists.read(base, model, selected) }, { plan ->
        val action = when {
            plan.arguments.isEmpty() -> null
            plan.fallback.isNotEmpty() -> "Test full workspace"
            else -> "Run ${plan.reasons.size} targets"
        }
        confirmText(project, "Test changelist · ${selected.label}", plan.describe(model, workspace.executable), action)
    }, { args -> launch(project, base, args, false) }, { showText(project, "Test changelist", it) })
}
