package dev.scpk.idea

import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.openapi.project.Project
import com.intellij.task.*
import org.jetbrains.concurrency.AsyncPromise
import java.nio.file.Path

internal fun Snapshot.buildArguments(names: List<String>, tests: Boolean): List<String> {
    val task = if (tests) Task.COMPILE_TESTS else Task.COMPILE
    val ids = names.distinct().map { name ->
        val id = modules.singleOrNull { it.name == name }?.variant
        val variant = variants.singleOrNull { it.id == id && it.primary }
        require(variant != null && task.supported(variant, capabilities)) { "No supported primary JVM target for $name" }
        variant.id
    }
    require(ids.isNotEmpty()) { "No scpk modules selected" }
    return listOfNotNull("compile", "--tests".takeIf { tests }) + ids
}

class Delegate : ProjectTaskRunner() {
    override fun canRun(project: Project, task: ProjectTask, context: ProjectTaskContext?) = task is ModuleBuildTask &&
        ExternalSystemApiUtil.isExternalSystemAwareModule(SYSTEM, task.module)

    override fun run(project: Project, context: ProjectTaskContext, vararg tasks: ProjectTask): AsyncPromise<Result> {
        val promise = AsyncPromise<Result>()
        fun finish(failed: Boolean, stopped: Boolean = false) {
            promise.setResult(object : Result {
                override fun hasErrors() = failed
                override fun isAborted() = stopped
            })
        }
        val workspace = project.getService(Workspace::class.java)
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val model = workspace.model
                val root = workspace.reload.inputs?.base
                require(model != null && root != null && !workspace.busy && workspace.error == null &&
                    model.capabilities?.contains("events-v1") == true) { "Sync with an events-v1 capable scpk before building" }
                val modules = tasks.map { it as ModuleBuildTask }
                require(modules.all { it.isIncrementalBuild && it !is ModuleFilesBuildTask }) {
                    "Use Build Project or Build Module. scpk does not support single-file builds or IDEA Rebuild."
                }
                val tests = modules.map { it.isIncludeTests }.distinct().singleOrNull()
                require(tests != null) { "Build main and test selections separately" }
                val names = ApplicationManager.getApplication().runReadAction<List<String>> {
                    modules.map {
                        require(ExternalSystemApiUtil.getExternalRootProjectPath(it.module)?.let(Path::of) == root) {
                            "Build one linked scpk workspace at a time"
                        }
                        ExternalSystemApiUtil.getExternalProjectId(it.module) ?: error("Missing scpk module ID")
                    }
                }
                val args = model.buildArguments(names, tests)
                val process = LiveProcess.start(command(project, root, args), BuildFeed(project, root, "scpk build"))
                process.addProcessListener(object : ProcessListener {
                    override fun processTerminated(event: ProcessEvent) = finish(event.exitCode != 0, process.cancelled)
                })
                process.startNotify()
                promise.onError { if (!process.isProcessTerminated) process.destroyProcess() }
            } catch (e: Exception) {
                if (!project.isDisposed) NotificationGroupManager.getInstance().getNotificationGroup("scpk Builds")
                    .createNotification(safeMessage(e.message ?: "Cannot build with scpk"), NotificationType.ERROR).notify(project)
                finish(true)
            }
        }
        return promise
    }
}
