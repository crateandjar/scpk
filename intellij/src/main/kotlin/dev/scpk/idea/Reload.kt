package dev.scpk.idea

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.*
import com.intellij.util.Alarm
import java.nio.file.FileSystems
import java.nio.file.Path

class RestoreLinks : ProjectActivity {
    override suspend fun execute(project: Project) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return@invokeLater
            val root = project.service<Settings>().linkedProjectsSettings.singleOrNull() ?: return@invokeLater
            val base = project.basePath?.let { findRoot(Path.of(it)) }
            if (!localLink(base, root.externalProjectPath)) return@invokeLater
            val workspace = project.service<Workspace>()
            if (workspace.model == null && !workspace.busy) workspace.sync(Path.of(root.externalProjectPath))
        }
    }
}

// Read off the event thread. A lock rewrite can preserve both length and mtime.
internal fun lockDigest(lock: Path): String? = try {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    java.security.DigestInputStream(java.nio.file.Files.newInputStream(lock), digest).use {
        it.transferTo(java.io.OutputStream.nullOutputStream())
    }
    java.util.HexFormat.of().formatHex(digest.digest())
} catch (_: java.io.IOException) {
    null
}

/** Track saved inputs and directory membership, including paths which did not exist at import. */
internal class Inputs(val base: Path, model: Snapshot) {
    val lock = base.resolve("scpk-lock.yaml")
    private val revision = model.lockDigest
    private val files = model.manifests.map { model.path(base, it) }.toSet() + setOf(base.resolve("scpk-workspace.yaml"))
    private val dirs = model.sourceDirs.map { model.path(base, it) }.toSet()
    private val patterns = model.moduleGlobs.mapNotNull { glob ->
        // Fall back to checking any new manifest if Java doesn't understand a Rust glob.
        val pattern = glob.removePrefix("!").removePrefix("./").trimEnd('/')
        runCatching { glob.startsWith("!") to FileSystems.getDefault().getPathMatcher("glob:$pattern") }.getOrNull()
    }
    private val fallback = patterns.size != model.moduleGlobs.size

    fun lockChanged(): Boolean = lockDigest(lock) != revision

    fun changed(file: Path, directory: Boolean): Boolean {
        if (!file.startsWith(base) || file == base) return false
        if (file in files) return true
        val relative = base.relativize(file)
        if (relative.any { it.toString() in setOf(".scpk", ".idea", ".git") }) return false
        if (directory && (dirs.any { it.startsWith(file) } || files.any { it.startsWith(file) })) return true
        if (!directory && file.fileName.toString() != "scpk.yaml") return false
        val candidate = if (directory) relative else relative.parent ?: return false
        return fallback || (patterns.any { !it.first && it.second.matches(candidate) } &&
            patterns.none { it.first && it.second.matches(candidate) })
    }
}

internal class Reload(private val project: Project, private val owner: Workspace) : BulkFileListener {
    private val alarm = Alarm(owner)
    @Volatile var inputs: Inputs? = null

    init {
        ApplicationManager.getApplication().messageBus.connect(owner)
            .subscribe(VirtualFileManager.VFS_CHANGES, this)
    }

    override fun after(events: List<VFileEvent>) {
        if (owner.dependencies.applying) return
        val watch = inputs ?: return
        var lockEvent = false
        val reload = events.any { event ->
            if (event.fileSystem.protocol != "file") return@any false
            val file = event.file
            val directory = file?.isDirectory == true
            fun affected(path: String): Boolean {
                val candidate = Path.of(path)
                if (candidate != watch.lock) return watch.changed(candidate, directory)
                lockEvent = true
                return false
            }
            affected(event.path) || when (event) {
                is VFileMoveEvent -> affected(event.oldPath) || affected(event.newPath)
                is VFilePropertyChangeEvent -> event.isRename && (affected(event.oldPath) || affected(event.newPath))
                else -> false
            }
        }
        if (reload) schedule(watch.base)
        else if (lockEvent) {
            val app = ApplicationManager.getApplication()
            app.executeOnPooledThread {
                if (watch.lockChanged()) app.invokeLater {
                    if (!project.isDisposed && inputs === watch) schedule(watch.base)
                }
            }
        }
    }

    fun schedule(root: Path) {
        alarm.cancelAllRequests()
        alarm.addRequest({
            if (!project.isDisposed && TrustedProjects.isProjectTrusted(project) &&
                project.service<Settings>().getLinkedProjectSettings(root.toString()) != null) owner.sync(root)
        }, 350)
    }
}
