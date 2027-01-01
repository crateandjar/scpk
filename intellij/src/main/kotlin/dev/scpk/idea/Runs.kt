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

    override fun readExternal(element: Element) {
        super.readExternal(element)
        arguments = element.getAttributeValue("arguments", "compile")
        directory = element.getAttributeValue("directory", ".")
    }

    override fun writeExternal(element: Element) {
        super.writeExternal(element)
        element.setAttribute("arguments", arguments)
        element.setAttribute("directory", directory)
    }

    override fun getConfigurationEditor() = object : SettingsEditor<ScpkRun>() {
        private val args = JBTextField()
        private val cwd = JBTextField()
        override fun createEditor() = FormBuilder.createFormBuilder()
            .addLabeledComponent("scpk arguments", args).addLabeledComponent("Working directory", cwd)
            .addComponentFillVertically(javax.swing.JPanel(), 0).panel
        override fun resetEditorFrom(s: ScpkRun) {
            args.text = s.arguments
            cwd.text = s.directory
        }
        override fun applyEditorTo(s: ScpkRun) {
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
            val handler = KillableColoredProcessHandler(command(project, root, ParametersListUtil.parse(arguments)))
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
