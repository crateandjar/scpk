package dev.scpk.idea.git

import dev.scpk.idea.*

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.dsl.builder.Panel
import com.intellij.openapi.roots.ProjectRootManager
import git4idea.workingTrees.GitWorktreeConfigCopyContext
import git4idea.workingTrees.dialog.GitWorktreeSettingsPanelHandle
import git4idea.workingTrees.dialog.GitWorktreeSettingsPanelProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** Only loaded when the bundled Git plugin is enabled. */
internal class GitTrees(private val project: Project) : NativeTrees {
    override fun roots(): Set<Path> {
        val roots = com.intellij.openapi.application.ReadAction.computeBlocking<List<Path>, RuntimeException> {
            ProjectRootManager.getInstance(project).contentRoots.filter { it.isInLocalFileSystem }.map { it.toNioPath() }
        }
        return roots.mapNotNull { path ->
            generateSequence(path) { it.parent }.firstOrNull { it.resolve(".git").toFile().exists() }
        }.toSet()
    }
}

internal class ReusePanel : GitWorktreeSettingsPanelProvider {
    override fun createPanel(panel: Panel, project: Project): GitWorktreeSettingsPanelHandle {
        return configure(panel, project, project.basePath?.let { findRoot(Path.of(it)) })
    }

    internal fun configure(panel: Panel, project: Project, base: Path?): GitWorktreeSettingsPanelHandle {
        val requested = AtomicBoolean()
        val trusted = base != null && TrustedProjects.isProjectTrusted(project)
        if (trusted) panel.row {
            checkBox("Reuse scpk build outputs").applyToComponent {
                addItemListener { requested.set(isSelected) }
            }.comment("For trusted destinations. You can also reuse outputs later in scpk → Runtime.")
        }
        return object : GitWorktreeSettingsPanelHandle {
            override suspend fun apply(context: GitWorktreeConfigCopyContext) {
                if (base == null || context.project !== project || !requested.compareAndSet(true, false)) return
                withContext(Dispatchers.IO) {
                    if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@withContext
                    val message = try {
                        val source = context.sourceRoot.toNioPath().toRealPath()
                        val target = context.targetWorktreeDir.toRealPath()
                        val dest = seedDestination(base.toRealPath(), source, target)
                        require(TrustedProjects.isProjectTrusted(target) && dest.toRealPath() == dest &&
                            findRoot(dest) == dest && target.resolve(".git").toFile().isFile) {
                            "Open and trust the new worktree, then choose Reuse outputs in scpk → Runtime."
                        }
                        seedOnce(project, base, dest, source)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        safeMessage(e.message ?: "Build output reuse failed. You can still build normally.")
                    }
                    if (!project.isDisposed) NotificationGroupManager.getInstance().getNotificationGroup("scpk Worktrees")
                        .createNotification("scpk build outputs", StringUtil.escapeXmlEntities(message), NotificationType.INFORMATION)
                        .notify(project)
                }
            }
        }
    }
}
