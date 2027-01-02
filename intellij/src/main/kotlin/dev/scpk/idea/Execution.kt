package dev.scpk.idea

import com.intellij.debugger.impl.GenericDebuggerRunner
import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.*
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.filters.RegexpFilter
import com.intellij.execution.process.*
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil
import com.intellij.execution.ui.ConsoleView
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Path

internal fun List<String>.verbIndex(): Int? {
    var i = 0
    while (i < size) {
        val arg = this[i++]
        when {
            arg in listOf("-C", "--dir", "-F", "--filter") -> i++
            arg == "--" -> return null
            !arg.startsWith("-") -> return i - 1
        }
    }
    return null
}

internal fun List<String>.verb() = verbIndex()?.let { this[it] }

class DebugRunner : GenericDebuggerRunner() {
    override fun getRunnerId() = "ScpkJvmDebug"
    override fun canRun(executorId: String, profile: RunProfile) =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is ScpkRun &&
            ParametersListUtil.parse(profile.arguments).verb() in listOf("test", "run")

    override fun createContentDescriptor(state: RunProfileState, environment: ExecutionEnvironment) =
        attachVirtualMachine(state, environment, (state as ScpkState).connection, 0L)
}

internal class ScpkState(private val run: ScpkRun, env: ExecutionEnvironment) : CommandLineState(env) {
    val connection = RemoteConnection(true, "127.0.0.1", "0", true)
    private val project = run.project
    private val workspace = project.getService(Workspace::class.java)
    private val root = Path.of(project.basePath!!).resolve(run.directory).normalize()
    private val args = ParametersListUtil.parse(run.arguments)
    private val verb = args.verb()
    private val live = workspace.model?.capabilities?.contains("events-v1") == true &&
        verb in listOf("compile", "test", "run", "package")
    private val linkage = if (live && verb in listOf("test", "run") && "--print-command" !in args.takeWhile { it != "--" })
        LinkageRun(verb == "run") else null
    private val tests = if (linkage != null && verb == "test")
        TestTree(run, env.executor, workspace.reload.inputs?.base ?: root) else null
    init {
        addConsoleFilters(RegexpFilter(project, "${RegexpFilter.FILE_PATH_MACROS}:${RegexpFilter.LINE_MACROS}:${RegexpFilter.COLUMN_MACROS}"))
    }
    override fun createConsole(executor: Executor): ConsoleView? =
        tests?.let { SMTestRunnerConnectionUtil.createConsole(it) } ?: super.createConsole(executor)

    override fun createActions(console: ConsoleView?, process: ProcessHandler, environment: Executor): Array<AnAction> {
        val standard = super.createActions(console, process, environment)
        val actions = if (linkage != null) standard + linkage.action(project, process) else standard
        val tree = tests ?: return actions
        return actions + object : DumbAwareAction("Rerun Failed scpk Cases", null, AllIcons.RunConfigurations.RerunFailedTests) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = process.isProcessTerminated && tree.failed.isNotEmpty()
            }
            override fun actionPerformed(e: AnActionEvent) {
                for (case in tree.failed) {
                    launch(project, root, case.arguments(args), false, run.variables)
                }
            }
        }
    }

    override fun startProcess(): KillableColoredProcessHandler {
        val debug = environment.executor.id == DefaultDebugExecutor.EXECUTOR_ID
        val arguments = if (debug) {
            if (!live) throw ExecutionException("Sync with an scpk CLI supporting events-v1 before debugging")
            val port = connection.debuggerAddress.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: throw ExecutionException("IDEA did not open a JDWP listener")
            val index = requireNotNull(args.verbIndex()) + 1
            args.take(index) + "--ide-debug-connect=$port" + args.drop(index)
        } else args
        val cli = command(project, root, arguments).withEnvironment(run.variables.envs)
        if (!run.variables.isPassParentEnvs) cli.withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.NONE)
        val label = "scpk ${verb.orEmpty()}"
        val handler = if (live) LiveProcess.start(cli, BuildFeed(project, workspace.reload.inputs?.base ?: root, label, tests, linkage))
            else KillableColoredProcessHandler(cli)
        handler.addProcessListener(object : ProcessListener {
            override fun processTerminated(event: ProcessEvent) {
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
