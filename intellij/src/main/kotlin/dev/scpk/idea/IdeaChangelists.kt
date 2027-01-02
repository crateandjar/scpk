package dev.scpk.idea

import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsException
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.changes.LocalChangeList
import java.nio.file.Path

/** Loaded only when IDEA's Version Control plugin is available. */
internal class IdeaChangelists(project: Project) : Changelists {
    private val manager = ChangeListManager.getInstance(project)

    private fun relative(base: Path, file: Path?): String? = file?.normalize()
        ?.takeIf { it != base && it.startsWith(base) }?.let { base.relativize(it).joinToString("/") }

    private fun changes(base: Path, list: LocalChangeList?): List<Pair<FileChange, ContentRevision?>> {
        check(!manager.isInUpdate) { "IDEA is updating local changes. Try again after the refresh." }
        if (list == null) return manager.unversionedFilesPaths.mapNotNull { file ->
            relative(base, file.ioFile.toPath())?.let { FileChange(null, it) to null }
        }
        return list.changes.mapNotNull { change ->
            val before = relative(base, change.beforeRevision?.file?.ioFile?.toPath())
            val after = relative(base, change.afterRevision?.file?.ioFile?.toPath())
            if (before == null && after == null) null else FileChange(before, after) to change.beforeRevision
        }
    }

    override fun choices(base: Path): List<ChangeChoice> = buildList {
        for (list in manager.changeLists.sortedByDescending { it.isDefault }) {
            val count = changes(base, list).size
            if (count > 0) add(ChangeChoice(list.id, list.name, count))
        }
        val count = changes(base, null).size
        if (count > 0) add(ChangeChoice(null, "Unversioned files", count))
    }

    override fun read(base: Path, model: Snapshot, choice: ChangeChoice): List<FileChange> {
        val manifests = model.manifests.map { relative(base, model.path(base, it)) }.toSet() + "scpk-lock.yaml"
        val list = choice.id?.let { id ->
            manager.changeLists.firstOrNull { it.id == id } ?: error("Changelist no longer available.")
        }
        return changes(base, list).map { (change, revision) ->
            // Never request source bodies. Missing before revisions trigger a conservative CLI plan.
            if (change.before != null && change.before == change.after && change.before in manifests) {
                val text = try { revision?.content } catch (_: VcsException) { null }
                change.copy(previous = text)
            } else change
        }.sortedWith(compareBy({ it.before }, { it.after }))
    }
}
