package dev.scpk.idea

import com.intellij.execution.Executor
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.configurations.*
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.filters.RegexpFilter
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.ui.components.JBTextField
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.FormBuilder
import org.jdom.Element
import java.nio.file.Path

class ScpkType : SimpleConfigurationType("ScpkCommand", "scpk", "Run an scpk command",
    NotNullLazyValue.createValue { AllIcons.Actions.Execute }) {
    override fun createTemplateConfiguration(project: Project) = ScpkRun(project, this, "scpk")
}

class ScpkRun(project: Project, factory: ConfigurationFactory, name: String) :
    RunConfigurationBase<Any>(project, factory, name) {
    var arguments = "compile"
    var directory = "."
    var variables = com.intellij.execution.configuration.EnvironmentVariablesData.DEFAULT
    init { beforeRunTasks = emptyList() }

    override fun readExternal(element: Element) {
        super.readExternal(element)
        variables = com.intellij.execution.configuration.EnvironmentVariablesData.readExternal(element)
        arguments = element.getAttributeValue("arguments", "compile")
        directory = element.getAttributeValue("directory", ".")
    }

    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        variables.writeExternal(element)
        element.setAttribute("arguments", arguments)
        element.setAttribute("directory", directory)
    }

    override fun getConfigurationEditor() = object : SettingsEditor<ScpkRun>() {
        private val env = com.intellij.execution.configuration.EnvironmentVariablesComponent(project)
        private val args = JBTextField()
        private val cwd = JBTextField()
        override fun createEditor() = FormBuilder.createFormBuilder()
            .addLabeledComponent("scpk arguments", args).addLabeledComponent("Working directory", cwd)
            .addComponent(env)
            .addComponentFillVertically(javax.swing.JPanel(), 0).panel
        override fun resetEditorFrom(s: ScpkRun) {
            env.envData = s.variables
            args.text = s.arguments
            cwd.text = s.directory
        }
        override fun applyEditorTo(s: ScpkRun) {
            s.variables = env.envData
            s.arguments = args.text
            s.directory = cwd.text
        }
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment) = object : CommandLineState(environment) {
        init {
            addConsoleFilters(RegexpFilter(project, "${RegexpFilter.FILE_PATH_MACROS}:${RegexpFilter.LINE_MACROS}:${RegexpFilter.COLUMN_MACROS}"))
        }
        override fun startProcess(): KillableColoredProcessHandler {
            val root = Path.of(project.basePath!!).resolve(directory).normalize()
            val cli = command(project, root, ParametersListUtil.parse(arguments)).withEnvironment(variables.envs)
            if (!variables.isPassParentEnvs) cli.withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
            val handler = KillableColoredProcessHandler(cli)
            val workspace = project.getService(Workspace::class.java)
            val label = safeMessage(name)
            handler.addProcessListener(object : com.intellij.execution.process.ProcessListener {
                override fun processTerminated(event: com.intellij.execution.process.ProcessEvent) {
                    if (!project.isDisposed) {
                        workspace.lastBuild = "$label  ·  exit ${event.exitCode}"
                        workspace.update()
                    }
                }
            })
            ProcessTerminatedListener.attach(handler)
            return handler
        }
    }
}

internal fun launch(project: Project, root: Path, args: List<String>, save: Boolean) {
    checkTrusted(project)
    val manager = RunManager.getInstance(project)
    val settings = manager.createConfiguration("scpk " + args.joinToString(" "), ScpkType::class.java)
    val run = settings.configuration as ScpkRun
    run.directory = Path.of(project.basePath!!).relativize(root).toString().ifEmpty { "." }
    run.arguments = ParametersListUtil.join(args)
    run.beforeRunTasks = emptyList()
    if (save) {
        manager.addConfiguration(settings)
        manager.selectedConfiguration = settings
    } else {
        ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
    }
}

internal enum class Task(private val label: String, private val command: String, private val flag: String? = null) {
    COMPILE("Compile", "compile"),
    COMPILE_TESTS("Compile tests", "compile", "--tests"),
    TEST("Test", "test"),
    RUN("Run", "run"),
    JAR("Package JAR", "package"),
    APPLICATION("Package application", "package", "--app"),
    ASSEMBLY("Package assembly", "package", "--assembly");

    override fun toString() = label

    fun supported(target: Target, capabilities: List<String>?): Boolean {
        val capability = if (this == COMPILE_TESTS) "compile-tests" else command
        if (capabilities != null && capability !in capabilities) return false
        if (command == "package" && target.platform != "jvm") return false
        return when (this) {
            TEST -> target.hasTests
            RUN, APPLICATION -> target.mainClass != null
            else -> true
        }
    }

    fun arguments(snapshot: Snapshot, target: Target) =
        if (supported(target, snapshot.capabilities)) listOfNotNull(command, flag, target.id) else null
}

abstract class FileTask internal constructor(private val task: Task) : com.intellij.openapi.project.DumbAwareAction() {
    override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT

    private fun invocation(event: com.intellij.openapi.actionSystem.AnActionEvent): Pair<Path, List<String>>? {
        val project = event.project ?: return null
        val service = project.getServiceIfCreated(Workspace::class.java) ?: return null
        if (service.busy || service.error != null || !com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)) return null
        val snapshot = service.model ?: return null
        val file = event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.VIRTUAL_FILE) ?: return null
        if (!file.isInLocalFileSystem) return null
        val base = service.reload.inputs?.base ?: return null
        val id = snapshot.owningVariant(base, file.toNioPath()) ?: return null
        val target = snapshot.variants.firstOrNull { it.id == id } ?: return null
        return base to (task.arguments(snapshot, target) ?: return null)
    }
    override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) {
        val args = invocation(e)?.second
        e.presentation.isEnabledAndVisible = args != null
        if (args != null) e.presentation.text = "scpk " + args.joinToString(" ")
    }
    override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) {
        val (root, args) = invocation(e) ?: return
        launch(e.project ?: return, root, args, false)
    }
}
class CompileFile : FileTask(Task.COMPILE)
class CompileTests : FileTask(Task.COMPILE_TESTS)
class TestFile : FileTask(Task.TEST)
class RunFile : FileTask(Task.RUN)
