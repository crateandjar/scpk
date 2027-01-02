package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.nio.file.Path

internal data class TestkitMove(val from: String, val to: String)
internal data class TestkitRewrite(val module: String, val file: String, val keys: List<String>)

/** The CLI owns classification and YAML editing. A single extraction affects every consumer. */
internal data class TestkitPlan(
    val sourceModule: String, val testkitModule: String, val testkitDir: String,
    val filesMoved: List<TestkitMove>, val filesKept: List<String>,
    val created: List<String>, val updated: List<String>, val declarationRewrites: List<TestkitRewrite>,
    val planDigest: String, val warnings: List<String>?
) {
    val refresh get() = created + filesMoved.flatMap { listOf(it.from, it.to) }

    fun describe() = buildString {
        appendLine("Create $testkitModule in $testkitDir and install dependencies.")
        appendLine("This changes the whole workspace, including other variants and consumers of $sourceModule.")
        appendLine("Review the CLI’s automatic selection. Cancel if a concrete suite appears under Move.")
        warnings.orEmpty().forEach { appendLine("Warning · ${safeMessage(it)}") }
        appendLine("\nMove")
        filesMoved.forEach { appendLine("  ${it.from} → ${it.to}") }
        if (filesKept.isNotEmpty()) {
            appendLine("\nKeep in $sourceModule")
            filesKept.forEach { appendLine("  $it") }
        }
        appendLine("\nRewrite downstream test dependencies")
        for (edit in declarationRewrites) {
            appendLine("  ${edit.module} · ${Location(edit.file, edit.keys.dropLast(1))}")
            appendLine("    $sourceModule: workspace:test → $testkitModule: workspace:*")
        }
        appendLine("\nManifests")
        created.forEach { appendLine("  Create $it") }
        updated.forEach { appendLine("  Update $it") }
        appendLine("\nInstallation may update scpk-lock.yaml. IDEA will reload the workspace.")
    }

    fun checkApplied(json: String) {
        val result = JsonParser.parseString(json).asJsonObject
        check(!result["dryRun"].asBoolean && result["install"]?.isJsonObject == true &&
            result["planDigest"]?.asString == planDigest) {
            "scpk did not confirm the planned conversion and installation. Check the files before retrying."
        }
    }

    companion object {
        fun parse(json: String, model: Snapshot, source: String): TestkitPlan {
            val result = JsonParser.parseString(json).asJsonObject
            check(result["dryRun"]?.asBoolean == true && result.has("declarationRewrites") &&
                result["planDigest"]?.asString?.matches(Regex("[a-f0-9]{64}")) == true) {
                "This CLI cannot guard a testkit preview. Select the matching scpk build."
            }
            val plan = Gson().fromJson(result, TestkitPlan::class.java)
            check(plan.sourceModule == source && Path.of(result["root"].asString) == Path.of(model.root)) {
                "The conversion targets a different workspace or module. Reload and try again."
            }
            check(plan.filesMoved.isNotEmpty()) { "No shared test helpers to extract." }
            // Inherited declarations may live outside the consumer's own manifest. Never
            // migrate a subset of the workspace:test edges shown by the current import.
            val modules = model.variants.associate { it.id to it.module }
            val consumers = model.edges.filter { it.targetTest && modules[it.to] == source }
            check(consumers.isNotEmpty() && consumers.all { edge ->
                plan.declarationRewrites.any { it.module == modules[edge.from] &&
                    Location(it.file, it.keys) == edge.declaration }
            }) { "scpk cannot rewrite every workspace:test declaration for $source. Check inherited dependencies and reload." }
            return plan
        }
    }
}
