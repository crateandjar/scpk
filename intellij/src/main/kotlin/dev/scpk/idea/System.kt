package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.SimpleJavaParameters
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*
import com.intellij.openapi.Disposable
import com.intellij.openapi.externalSystem.ExternalSystemManager
import com.intellij.openapi.externalSystem.importing.ImportSpecBuilder
import com.intellij.openapi.externalSystem.model.DataNode
import com.intellij.openapi.externalSystem.model.project.ProjectData
import com.intellij.openapi.externalSystem.model.settings.ExternalSystemExecutionSettings
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener
import com.intellij.openapi.externalSystem.service.project.ExternalSystemProjectResolver
import com.intellij.openapi.externalSystem.settings.*
import com.intellij.openapi.externalSystem.util.ExternalSystemUtil
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.util.Pair
import com.intellij.util.Function
import com.intellij.util.messages.Topic
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class Link : ExternalProjectSettings() {
    override fun clone() = Link().also { copyTo(it) }
}

interface LinkListener : ExternalSystemSettingsListener<Link>

internal fun localLink(root: Path?, saved: String?): Boolean =
    root != null && saved != null && runCatching { Path.of(saved).normalize() == root.normalize() }.getOrDefault(false)

class Links {
    var projects: MutableList<Link> = mutableListOf()
}

@State(name = "ScpkLinkedProjects", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class Settings(private val owner: Project) :
    AbstractExternalSystemSettings<Settings, Link, LinkListener>(TOPIC, owner), PersistentStateComponent<Links> {
    companion object {
        private val TOPIC = Topic.create("scpk links", LinkListener::class.java)
    }
    override fun subscribe(listener: ExternalSystemSettingsListener<Link>, parent: com.intellij.openapi.Disposable) {
        // Kotlin interface delegation skips Java default methods. Forward every event explicitly.
        doSubscribe(object : LinkListener {
            override fun onProjectRenamed(oldName: String, newName: String) = listener.onProjectRenamed(oldName, newName)
            override fun onProjectsLoaded(settings: Collection<Link>) = listener.onProjectsLoaded(settings)
            override fun onProjectsLinked(settings: Collection<Link>) = listener.onProjectsLinked(settings)
            override fun onProjectsUnlinked(paths: Set<String>) = listener.onProjectsUnlinked(paths)
            override fun onBulkChangeStart() = listener.onBulkChangeStart()
            override fun onBulkChangeEnd() = listener.onBulkChangeEnd()
        }, parent)
    }
    override fun copyExtraSettingsFrom(settings: Settings) {}
    override fun checkSettings(old: Link, new: Link) {}
    override fun getState() = Links().also { it.projects.addAll(linkedProjectsSettings) }
    override fun loadState(state: Links) {
        // A copied workspace.xml may still name the original checkout. Never
        // import or unlink it from this project. Re-link locally on demand.
        val local = owner.basePath?.let { findRoot(Path.of(it)) }
        state.projects.removeIf { link -> !localLink(local, link.externalProjectPath) }
        // The normal setter publishes link events synchronously and re-enters this service
        // during initialization. The platform restoration path defers those notifications.
        super.loadState(object : AbstractExternalSystemSettings.State<Link> {
            override fun getLinkedExternalProjectsSettings() = state.projects.toMutableSet()
            override fun setLinkedExternalProjectsSettings(settings: MutableSet<Link>) {
                state.projects = settings.toMutableList()
            }
        })
    }
}

class Local(project: Project) :
    AbstractExternalSystemLocalSettings<AbstractExternalSystemLocalSettings.State>(SYSTEM, project, State())

// The SCPK.system.in.process registry key keeps the resolver in IDEA so it can
// check project trust and use the user's executable. Only scpk runs externally.
class Manager : ExternalSystemManager<Link, LinkListener, Settings, Local, ExternalSystemExecutionSettings> {
    override fun getSystemId() = SYSTEM
    override fun getSettingsProvider() = Function<Project, Settings> { it.service() }
    override fun getLocalSettingsProvider() = Function<Project, Local> { it.service() }
    override fun getExecutionSettingsProvider() =
        Function<Pair<Project, String>, ExternalSystemExecutionSettings> { ExternalSystemExecutionSettings() }
    override fun getProjectResolverClass() = Resolver::class.java
    override fun getExternalProjectDescriptor() = FileChooserDescriptorFactory.createSingleFolderDescriptor()
    override fun enhanceRemoteProcessing(parameters: SimpleJavaParameters) {}

}

@Service(Service.Level.PROJECT)
class Workspace(private val project: Project) : Disposable {
    internal val dependencies = DependencySession(project, this)
    internal val reload = Reload(project, this)
    @Volatile var busy = false
        private set
    @Volatile internal var active: CapturingProcessHandler? = null
    @Volatile private var pending = false
    @Volatile internal var failedAttempt: kotlin.Pair<Path, List<Finding>>? = null
    @Volatile internal var resolved: Snapshot? = null
    @Volatile var lastBuild: String? = null
    @Volatile var cancelled = false
        private set
    fun cancel() {
        cancelled = true
        pending = false
        active?.destroyProcess()
    }
    var frozen: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean("scpk.frozen", false)
        set(value) = PropertiesComponent.getInstance(project).setValue("scpk.frozen", value, false)
    override fun dispose() { dependencies.dispose(); active?.destroyProcess() }

    @Volatile var model: Snapshot? = null
    @Volatile var error: String? = null
    var executable: String
        get() = PropertiesComponent.getInstance(project).getValue("scpk.executable", "scpk")
        set(value) = PropertiesComponent.getInstance(project).setValue("scpk.executable", value, "scpk")
    val subscribers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun update() {
        ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) subscribers.forEach { it() } }
    }
    init {
        project.service<Settings>().subscribe(object : LinkListener {
            override fun onProjectsUnlinked(linkedProjectPaths: Set<String>) {
                // Restored links can be removed before the first successful import.
                val paths = linkedProjectPaths.map { Path.of(it) }
                val root = reload.inputs?.base ?: paths.singleOrNull() ?: return
                if (!root.isAbsolute || root !in paths) return
                reload.inputs = null
                failedAttempt = null
                model = null
                dependencies.reset()
                if (busy && error == null) cancel()
                update()
                if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return
                ApplicationManager.getApplication().executeOnPooledThread {
                    try {
                        // A tool-window unlink already removed this marker. Never let the
                        // CLI walk up from a stale member path and unlink its parent.
                        if (!Files.isRegularFile(root.resolve(".scpk/intellij-linked"), LinkOption.NOFOLLOW_LINKS)) return@executeOnPooledThread
                        if (project.isDisposed || project.service<Settings>().getLinkedProjectSettings(root.toString()) != null) return@executeOnPooledThread
                        val handler = CapturingProcessHandler(command(project, root, listOf("ide", "unlink", "--json")))
                        val result = handler.runProcess(15000)
                        check(result.exitCode == 0 && !result.isTimeout) { failure(result.stdout, result.stderr) }
                    } catch (e: Exception) {
                        error = "Could not clear ownership. Run scpk ide unlink. " + safeMessage(e.message.orEmpty())
                        update()
                    }
                }
            }
        }, this)
    }

    internal fun superseded() = pending || cancelled || project.isDisposed

    internal fun startSyncProcess(commandLine: GeneralCommandLine): CapturingProcessHandler {
        if (superseded()) throw ProcessCanceledException()
        val handler = CapturingProcessHandler(commandLine)
        active = handler
        // Cancel may have run while the process was starting and active was null.
        // runProcess() delivers queued destruction when the handler starts notifying.
        if (superseded()) handler.destroyProcess()
        return handler
    }

    fun sync(base: Path) {
        checkTrusted(project)
        if (dependencies.applying) return
        if (busy) {
            pending = true
            return
        }
        val root = base.toString()
        val settings = project.service<Settings>()
        busy = true
        cancelled = false
        resolved = null
        failedAttempt = null
        error = null
        update()
        val completed = java.util.concurrent.CompletableFuture<Void>()
        val app = ApplicationManager.getApplication()
        fun finish(snapshot: Snapshot?, message: String?) = app.invokeLater {
            if (project.isDisposed) return@invokeLater
            if (snapshot != null && !superseded()) {
                reload.inputs = Inputs(base, snapshot)
                model = snapshot
            }
            busy = false
            error = when {
                cancelled -> "Sync cancelled"
                pending -> null
                else -> message
            }
            if (snapshot != null && model === snapshot && !superseded()) dependencies.load()
            else {
                if (superseded()) failedAttempt = null
                dependencies.reset()
            }
            if (pending) {
                pending = false
                reload.schedule(base)
            }
            update()
        }
        completed.whenComplete { _, problem ->
            val snapshot = resolved
            if (problem != null || snapshot == null || superseded()) {
                finish(null, error ?: "Import failed. See the Build window.")
            } else {
                // Claim XML ownership only after IDEA accepts the validated import.
                app.executeOnPooledThread {
                    try {
                        if (!superseded()) {
                            val link = startSyncProcess(command(project, base, listOf("ide", "link", "--json")))
                            val result = link.runProcess(15000)
                            check(!result.isTimeout && result.exitCode == 0) { failure(result.stdout, result.stderr) }
                            check(JsonParser.parseString(result.stdout).asJsonObject["linked"]?.asBoolean == true) {
                                "Unsupported scpk ide link response"
                            }
                        }
                        finish(snapshot, null)
                    } catch (e: Exception) {
                        finish(null, safeMessage(e.message ?: "Could not mark checkout linked"))
                    } finally {
                        active = null
                    }
                }
            }
        }
        try {
            val spec = ImportSpecBuilder(project, SYSTEM).withImportProjectData(true).withCallback(completed)
            if (settings.getLinkedProjectSettings(root) == null) {
                val link = Link().apply { externalProjectPath = root }
                ExternalSystemUtil.linkExternalProject(link, spec)
            } else {
                ExternalSystemUtil.refreshProject(root, spec)
            }
        } catch (e: Exception) {
            error = safeMessage(e.message ?: "Could not start scpk import")
            completed.completeExceptionally(e)
            if (e is ProcessCanceledException) throw e
        }
    }
}

fun checkTrusted(project: Project) {
    check(!project.isDisposed && TrustedProjects.isProjectTrusted(project)) { "Trust this project before running scpk." }
}

fun command(project: Project, root: Path, args: List<String>): GeneralCommandLine {
    checkTrusted(project)
    return GeneralCommandLine(listOf(project.service<Workspace>().executable) + args)
        .withWorkDirectory(root.toFile()).withCharset(Charsets.UTF_8)
}

private val userInfo = Regex("""(https?://)[^/\s@]+@""", RegexOption.IGNORE_CASE)
private val secret = Regex("""(?i)((?:password|token|secret|authorization|api[_-]?key)[\w.-]*\s*[=:]\s*)[^\s,;]+""")
internal fun safeMessage(text: String) = text.replace(userInfo, "$1***@").replace(secret, "$1***").take(3000)

internal fun failure(output: String, stderr: String): String {
    val detail = runCatching {
        JsonParser.parseString(output).asJsonObject["error"].asJsonObject["message"].asString
    }.getOrNull() ?: stderr.trim().ifBlank { "scpk failed. Check the executable and JDK." }
    // scpk appends rollback failures after the original error, which can span pages.
    val rollback = detail.lastIndexOf("\nincomplete rollback:")
    if (rollback >= 0 && detail.length > 3000) {
        return safeMessage(detail).take(1400) + "\n…" + safeMessage(detail.substring(rollback)).take(1500)
    }
    if ("unrecognized subcommand" in detail || "unexpected argument" in detail)
        return "This CLI lacks the requested scpk command. Select the matching build with CLI…"
    return safeMessage(detail)
}

class Resolver : ExternalSystemProjectResolver<ExternalSystemExecutionSettings> {
    private val processes = ConcurrentHashMap<ExternalSystemTaskId, CapturingProcessHandler>()

    override fun resolveProjectInfo(
        id: ExternalSystemTaskId, projectPath: String, isPreviewMode: Boolean,
        settings: ExternalSystemExecutionSettings?, listener: ExternalSystemTaskNotificationListener
    ): DataNode<ProjectData>? {
        if (isPreviewMode) return null
        val project = id.findProject() ?: error("Project closed")
        checkTrusted(project)
        val workspace = project.service<Workspace>()
        val base = Path.of(projectPath)
        try {
            val args = mutableListOf("ide", "model", "--json")
            if (workspace.frozen) args.add("--frozen")
            val handler = workspace.startSyncProcess(command(project, base, args))
            processes[id] = handler
            val output = handler.runProcess()
            if (processes.remove(id) == null || workspace.superseded()) throw ProcessCanceledException()
            if (output.exitCode != 0) {
                workspace.failedAttempt = base to failedFindings(output.stdout)
                error(failure(output.stdout, output.stderr))
            }
            val model = Snapshot.parse(output.stdout)
            require(Path.of(model.root).toRealPath() == base.toRealPath()) { "Open the scpk root at ${model.root}" }
            val sdk = com.intellij.openapi.application.ReadAction.computeBlocking<String?, RuntimeException> {
                val available = ProjectJdkTable.getInstance().allJdks.filter { it.sdkType.name == "JavaSDK" }
                available.firstOrNull { model.javaHome != null && it.homePath == model.javaHome }?.name
                    ?: ProjectRootManager.getInstance(project).projectSdk?.name
                    ?: available.firstOrNull { it.name == model.jdk }?.name
            }
            val result = model.toProject(base, sdk ?: model.jdk)
            if (workspace.superseded()) throw ProcessCanceledException()
            workspace.resolved = model
            return result
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            val message = safeMessage(e.message ?: "Import failed")
            workspace.error = message
            throw com.intellij.openapi.externalSystem.model.ExternalSystemException(message)
        } finally {
            workspace.active = null
            processes.remove(id)
            workspace.update()
        }
    }

    override fun cancelTask(id: ExternalSystemTaskId, listener: ExternalSystemTaskNotificationListener): Boolean {
        val handler = processes.remove(id) ?: return false
        handler.destroyProcess()
        return true
    }
}
