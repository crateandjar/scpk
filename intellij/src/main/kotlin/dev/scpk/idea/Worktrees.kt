package dev.scpk.idea

import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.project.Project
import java.nio.file.Path

internal interface NativeTrees {
    fun roots(): Set<Path>
}

internal data class TreeInfo(val path: Path, val branch: String?, val head: String?, val stale: Boolean,
                             val source: String? = null, val mode: String? = null) {
    override fun toString(): String {
        val label = branch ?: "detached ${head?.take(10) ?: "unknown"}"
        return (if (stale) "Missing · " else "") + "$label · $path"
    }
}

internal fun inventory(json: String): List<TreeInfo> = versioned(json)["worktrees"].asJsonArray.map {
    val obj = it.asJsonObject
    fun field(key: String) = obj[key]?.takeUnless { v -> v.isJsonNull }?.asString
    TreeInfo(Path.of(obj["path"].asString), field("branch"), field("head"), obj["stale"].asBoolean,
        field("seededFrom"), field("mode"))
}

// Attribute only workspace visits, never CPU or memory. Nested checkouts win.
internal fun associations(trees: List<TreeInfo>, workers: List<Worker>): Map<Path, Set<String>> {
    val live = trees.filterNot { it.stale }.sortedByDescending { it.path.nameCount }
    val keys = mutableMapOf<Path, MutableSet<String>>()
    for (worker in workers) for (raw in worker.workspaces.orEmpty()) {
        val path = runCatching { Path.of(raw).normalize() }.getOrNull() ?: continue
        val tree = live.firstOrNull { path.startsWith(it.path) } ?: continue
        keys.getOrPut(tree.path) { sortedSetOf() }.add(worker.key)
    }
    return keys
}

internal fun seedDestination(base: Path, source: Path, target: Path): Path {
    require(base.startsWith(source) && source != target) { "Select the Git repository containing this scpk workspace." }
    return target.resolve(source.relativize(base))
}

// Never execute from a newly created checkout. Resolve the CLI in the trusted
// project and let scpk check the Git registration, source and build locks.
internal fun seedOnce(project: Project, base: Path, dest: Path, source: Path): String {
    val destination = dest.toRealPath()
    check(source.toRealPath() == source && TrustedProjects.isProjectTrusted(source)) {
        "Open and trust the source checkout in IDEA before reusing its compiler outputs."
    }
    val args = listOf("-C", destination.toString(), "worktree", "seed", "--require-root", "--json",
        "--from", source.toString())
    // Bound the UI wait but allow an in-flight publication to finish under its locks.
    val output = CapturingProcessHandler(command(project, base, args)).runProcess(180_000, false)
    check(!output.isTimeout) { "Reuse is still running. Refresh the worktree list before retrying." }
    check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
    val report = versioned(output.stdout)
    check(Path.of(report["workspace"].asString).toRealPath() == destination) { "Unexpected seed destination" }
    val seed = report["seed"].asJsonObject
    return when (report["outcome"].asString) {
        "seeded" -> "Reused ${seed["files"].asInt} files from ${seed["source"].asString} (${seed["mode"].asString})."
        "noOutputs" -> "No reusable compiler outputs in the selected checkout."
        "alreadyBuilt" -> "Existing outputs left untouched."
        "sourceBusy", "destinationBusy" -> "A build is in progress. Retry when it finishes."
        else -> "Unknown seed result. Check the CLI version."
    }
}
