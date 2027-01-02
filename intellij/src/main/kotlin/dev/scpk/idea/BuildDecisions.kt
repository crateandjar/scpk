package dev.scpk.idea

import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import com.intellij.pom.Navigatable

/** Each Build feed owns its supporting evidence. A later run can never change an old link. */
internal class BuildDecisions(private val project: Project, private val open: (Project, String, String) -> Unit = ::showText) {
    private val finished = mutableMapOf<String, Decision>()

    fun record(task: String, event: JsonObject): Decision? {
        val reasons = event.get("reasons")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val links = mutableListOf<Decision>()
        val lines = reasons.mapNotNull { element ->
            val reason = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val kind = reason.str("kind")
            val related = when (kind) {
                "generatedSourcesChanged", "upstreamChanged", "upstreamFailed" ->
                    reason.str("task")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                else -> null
            }
            val line = when (kind) {
                "cacheHit" -> "Cache checks passed. The task was up to date."
                "cacheDisabled" -> "Generator caching is disabled."
                "noFingerprint" -> "No readable fingerprint from a previous successful run."
                "historyUnavailable" -> "The previous inputs are unavailable. The exact change is unknown."
                "missingOutput" -> "The expected output directory was missing."
                "sourcesChanged" -> "Source paths or contents changed."
                "generatedSourcesChanged" -> "Generated sources changed for $related."
                "generatorRemoved" -> "A previous generator is no longer present."
                "optionsChanged" -> "Compiler options or files referenced by them changed."
                "toolchainChanged" -> "The JDK, compiler, bridge or worker identity changed."
                "classpathChanged" -> "The ordered compile classpath changed."
                "upstreamChanged" -> "The upstream fingerprint changed or was added for $related."
                "upstreamRemoved" -> "A previous upstream compile is no longer required."
                "upstreamFailed" -> "Skipped because $related did not succeed."
                "generatorInputsChanged" -> "Generator inputs, configuration, tools or upstream dependencies changed."
                "depfileInputChanged" -> "An input tracked by the generator depfile changed."
                "generatorOutputsChanged" -> "Generated files changed or were missing."
                else -> return@mapNotNull null
            }
            related?.let { finished[it] }?.let(links::add)
            safeMessage(line)
        }
        if (lines.isEmpty()) return null
        val compiled = event.str("compiledSources")?.toLongOrNull()
        return Decision(task, lines, compiled, links).also { finished[task] = it }
    }

    inner class Decision(
        private val task: String, private val lines: List<String>,
        private val compiled: Long?, private val links: List<Decision>
    ) : Navigatable {
        val summary = lines.first()
        override fun canNavigate() = !project.isDisposed
        override fun canNavigateToSource() = false
        override fun navigate(requestFocus: Boolean) {
            if (!canNavigate()) return
            val text = buildString {
                val pending = ArrayDeque<Decision>()
                val seen = mutableSetOf<Decision>()
                pending.add(this@Decision)
                while (pending.isNotEmpty()) {
                    val item = pending.removeFirst()
                    if (!seen.add(item)) continue
                    appendLine(item.task)
                    item.lines.forEach { appendLine("  $it") }
                    item.compiled?.let { appendLine("  Source files compiled: $it") }
                    appendLine()
                    pending.addAll(item.links)
                }
            }
            open(project, "Build decision · $task", text)
        }
    }
}
