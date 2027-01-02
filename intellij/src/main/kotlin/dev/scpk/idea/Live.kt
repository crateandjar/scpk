package dev.scpk.idea

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.build.*
import com.intellij.build.progress.BuildProgress
import com.intellij.build.progress.BuildProgressDescriptor
import com.intellij.build.events.MessageEvent
import com.intellij.build.events.impl.*
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.*
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal fun JsonObject.str(key: String) = get(key)?.takeUnless { it.isJsonNull }?.asString

// The CLI creates the file exclusively. Never infer ownership from a PID, mtime or latest.ndjson.
internal class Tail(private val file: Path, private val accept: (JsonObject) -> Unit) {
    private var offset = 0L
    private val pending = ByteArrayOutputStream()
    private val buffer = ByteArray(16384)

    fun drain() {
        if (!Files.exists(file)) return
        Files.newInputStream(file).use { input ->
            input.skipNBytes(offset)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                offset += n
                for (i in 0 until n) {
                    if (buffer[i] == 10.toByte()) {
                        val line = pending.toString(Charsets.UTF_8)
                        pending.reset()
                        val obj = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                        if (obj != null) accept(obj)
                    } else pending.write(buffer[i].toInt())
                }
            }
        }
    }
}

internal class BuildFeed(private val project: Project, private val root: Path, private val title: String,
                        private val tests: TestTree? = null, private val linkage: LinkageRun? = null) : ProcessListener {
    private val build = BuildViewManager.createBuildProgress(project)
    private val tasks = mutableMapOf<String, BuildProgress<BuildProgressDescriptor>>()
    private val decisions = BuildDecisions(project)

    override fun startNotified(event: ProcessEvent) {
        val descriptor = DefaultBuildDescriptor(Any(), title, root.toString(), System.currentTimeMillis())
            .withAction(object : DumbAwareAction("Stop scpk", null, AllIcons.Actions.Suspend) {
                override fun actionPerformed(e: AnActionEvent) = event.processHandler.destroyProcess()
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = !event.processHandler.isProcessTerminated && !event.processHandler.isProcessTerminating
                }
            })
        build.start(object : BuildProgressDescriptor {
            override fun getTitle() = descriptor.title
            override fun getBuildDescriptor() = descriptor
        })
    }

    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
        // The handler's initial SYSTEM line can contain private program arguments.
        if (!project.isDisposed && outputType != ProcessOutputTypes.SYSTEM) {
            if (ProcessOutputType.isStderr(outputType)) linkage?.stderr(event.text)
            build.output(event.text, outputType as? ProcessOutputType ?: ProcessOutputType.STDOUT)
        }
    }

    fun accept(e: JsonObject) {
        if (project.isDisposed) return
        linkage?.event(e)
        val task = e.str("task") ?: return
        val owner = tasks[task] ?: build
        when (e.str("t")) {
            "task.start" -> tasks[task] = build.startChildProgress(task)
            "task.end" -> {
                val status = e.str("status")
                val result = when (status) {
                    "ok", "upToDate" -> SuccessResultImpl(status == "upToDate")
                    "skipped", "cancelled" -> SkippedResultImpl()
                    else -> FailureResultImpl(e.str("message") ?: status ?: task)
                }
                val duration = e.str("durationMs")?.toLongOrNull() ?: 0
                // Fingerprint hits skip the worker and only report task.end.
                val node = tasks.remove(task) ?: build.startChildProgress(task)
                decisions.record(task, e)?.let { why ->
                    node.message("Build decision · ${why.summary}", "Double-click to see why scpk chose this action.", MessageEvent.Kind.INFO, why)
                }
                node.finish("$task · $status · $duration ms", result)
            }
            "diagnostic" -> {
                val kind = when (e.str("severity")) {
                    "error" -> MessageEvent.Kind.ERROR
                    "warning" -> MessageEvent.Kind.WARNING
                    else -> MessageEvent.Kind.INFO
                }
                val message = e.str("message") ?: return
                val file = e.str("file")
                val start = e.getAsJsonObject("range")?.getAsJsonObject("start")
                fun index(key: String) = ((start?.get(key)?.asInt ?: 1) - 1).coerceAtLeast(0)
                if (file == null) owner.message(message, message, kind, null)
                else owner.fileMessage(message, message, kind, FilePosition(root.resolve(file), index("line"), index("col")))
            }
            "log" -> if (owner !== build) owner.output(e.str("message").orEmpty() + "\n", ProcessOutputType.STDOUT)
        }
        tests?.accept(task, e)
    }

    override fun processTerminated(event: ProcessEvent) {
        linkage?.finish()
        val cancelled = (event.processHandler as? LiveProcess)?.cancelled == true
        val result = when {
            cancelled -> SkippedResultImpl()
            event.exitCode == 0 -> SuccessResultImpl()
            else -> FailureResultImpl("scpk exited with code ${event.exitCode}")
        }
        val summary = if (cancelled) "cancelled" else "exit ${event.exitCode}"
        if (!project.isDisposed) build.finish("$title · $summary", result)
    }
}

internal class LiveProcess private constructor(cli: GeneralCommandLine, private val file: Path, feed: BuildFeed) :
    KillableColoredProcessHandler(cli) {
    @Volatile private var buildEnded = false
    private val tail = Tail(file) { event ->
        if (event.str("t") == "run.end") buildEnded = true
        feed.accept(event)
    }
    private val scheduler = AppExecutorUtil.getAppScheduledExecutorService()
    private var poll: ScheduledFuture<*>? = null
    @Volatile var cancelled = false
        private set
    private val stop = file.resolveSibling("events.cancel")

    init {
        addProcessListener(feed)
        addProcessListener(object : ProcessListener {
            override fun startNotified(event: ProcessEvent) {
                poll = scheduler.scheduleWithFixedDelay({ synchronized(tail) {
                    if (!isProcessTerminated) tail.drain()
                } }, 25, 70, TimeUnit.MILLISECONDS)
            }
        })
    }

    override fun destroyProcessImpl() {
        cancelled = true
        // After run.end the program may have replaced scpk. Give it normal IDEA soft termination
        // so that JVM shutdown hooks run, including if the handoff races the last poll.
        if (buildEnded || runCatching { Files.createFile(stop) }.isFailure) super.destroyProcessImpl()
        else scheduler.schedule({
            if (process.isAlive) {
                if (buildEnded) super.destroyProcessImpl() else killProcess()
            }
        }, 2, TimeUnit.SECONDS)
    }

    override fun notifyProcessTerminated(exitCode: Int) {
        poll?.cancel(false)
        try {
            synchronized(tail) { tail.drain() }
        } finally {
            listOf(stop, file, file.parent).forEach { runCatching { Files.deleteIfExists(it) } }
            super.notifyProcessTerminated(exitCode)
        }
    }

    companion object {
        fun start(cli: GeneralCommandLine, feed: BuildFeed): LiveProcess {
            val dir = Files.createTempDirectory("scpk-idea-")
            val file = dir.resolve("events")
            try {
                cli.parametersList.prependAll("--ide-events-v1", file.toString())
                return LiveProcess(cli, file, feed)
            } catch (e: Exception) {
                Files.deleteIfExists(dir)
                throw e
            }
        }
    }
}
