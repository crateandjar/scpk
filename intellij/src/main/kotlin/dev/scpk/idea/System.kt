package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.SimpleJavaParameters
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*
import com.intellij.openapi.externalSystem.ExternalSystemAutoImportAware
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
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class Link : ExternalProjectSettings() {
    override fun clone() = Link().also { copyTo(it) }
}

interface LinkListener : ExternalSystemSettingsListener<Link>

class Links {
    var projects: MutableList<Link> = mutableListOf()
}

@State(name = "ScpkLinkedProjects", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class Settings(project: Project) :
    AbstractExternalSystemSettings<Settings, Link, LinkListener>(TOPIC, project), PersistentStateComponent<Links> {
    companion object {
        private val TOPIC = Topic.create("scpk links", LinkListener::class.java)
    }
    override fun subscribe(listener: ExternalSystemSettingsListener<Link>, parent: com.intellij.openapi.Disposable) {
        doSubscribe(object : LinkListener, ExternalSystemSettingsListener<Link> by listener {}, parent)
    }
    override fun copyExtraSettingsFrom(settings: Settings) {}
    override fun checkSettings(old: Link, new: Link) {}
    override fun getState() = Links().also { it.projects.addAll(linkedProjectsSettings) }
    override fun loadState(state: Links) {
        linkedProjectsSettings = state.projects
    }
}

class Local(project: Project) :
    AbstractExternalSystemLocalSettings<AbstractExternalSystemLocalSettings.State>(SYSTEM, project, State())

// The SCPK.system.in.process registry key keeps the resolver in IDEA so it can
// check project trust and use the user's executable. Only scpk runs externally.
class Manager : ExternalSystemManager<Link, LinkListener, Settings, Local, ExternalSystemExecutionSettings>,
    ExternalSystemAutoImportAware {
    override fun getSystemId() = SYSTEM
    override fun getSettingsProvider() = Function<Project, Settings> { it.service() }
    override fun getLocalSettingsProvider() = Function<Project, Local> { it.service() }
    override fun getExecutionSettingsProvider() =
        Function<Pair<Project, String>, ExternalSystemExecutionSettings> { ExternalSystemExecutionSettings() }
    override fun getProjectResolverClass() = Resolver::class.java
    override fun getExternalProjectDescriptor() = FileChooserDescriptorFactory.createSingleFolderDescriptor()
    override fun enhanceRemoteProcessing(parameters: SimpleJavaParameters) {}

    override fun getAffectedExternalProjectFilePaths(projectPath: String, project: Project): List<Path> =
        project.service<Workspace>().inputs(Path.of(projectPath))

    override fun getAffectedExternalProjectPath(changed: String, project: Project): String? {
        val path = Path.of(changed)
        return project.service<Settings>().linkedProjectsSettings.firstOrNull {
            val root = Path.of(it.externalProjectPath)
            path.startsWith(root) && !path.startsWith(root.resolve(".scpk")) &&
                (path.fileName.toString() == "scpk.yaml" || path in project.service<Workspace>().inputs(root))
        }?.externalProjectPath
    }
}

@Service(Service.Level.PROJECT)
class Workspace(private val project: Project) {
    @Volatile var model: Snapshot? = null
    @Volatile var error: String? = null
    var executable: String
        get() = PropertiesComponent.getInstance().getValue("scpk.executable", "scpk")
        set(value) = PropertiesComponent.getInstance().setValue("scpk.executable", value, "scpk")
    val subscribers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun update() {
        ApplicationManager.getApplication().invokeLater { if (!project.isDisposed) subscribers.forEach { it() } }
    }
    fun inputs(root: Path): List<Path> {
        val current = model
        val files = current?.manifests ?: listOf("scpk.yaml", "scpk-workspace.yaml")
        return (files + "scpk-lock.yaml").map { root.resolve(it).normalize() }
    }
    fun sync(base: Path) {
        checkTrusted(project)
        val root = base.toString()
        val settings = project.service<Settings>()
        val spec = ImportSpecBuilder(project, SYSTEM).withImportProjectData(true)
        if (settings.getLinkedProjectSettings(root) == null) {
            val link = Link().apply { externalProjectPath = root }
            ExternalSystemUtil.linkExternalProject(link, spec)
        } else {
            ExternalSystemUtil.refreshProject(root, spec)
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

internal fun failure(output: String, stderr: String): String = runCatching {
    JsonParser.parseString(output).asJsonObject["error"].asJsonObject["message"].asString
}.getOrNull() ?: stderr.trim().take(1500).ifBlank { "scpk failed. Check the executable and JDK." }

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
            val handler = CapturingProcessHandler(command(project, base, listOf("ide", "model", "--link", "--json")))
            processes[id] = handler
            val output = handler.runProcess()
            if (processes.remove(id) == null) throw ProcessCanceledException()
            check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
            val model = Snapshot.parse(output.stdout)
            require(Path.of(model.root).toRealPath() == base.toRealPath()) { "Open the scpk root at ${model.root}" }
            val sdk = com.intellij.openapi.application.ReadAction.computeBlocking<String?, RuntimeException> {
                val available = ProjectJdkTable.getInstance().allJdks.filter { it.sdkType.name == "JavaSDK" }
                available.firstOrNull { model.javaHome != null && it.homePath == model.javaHome }?.name
                    ?: ProjectRootManager.getInstance(project).projectSdk?.name
                    ?: available.firstOrNull { it.name == model.jdk }?.name
            }
            val result = model.toProject(base, sdk ?: model.jdk)
            workspace.model = model
            workspace.error = null
            return result
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            workspace.error = e.message ?: "Import failed"
            throw e
        } finally {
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
