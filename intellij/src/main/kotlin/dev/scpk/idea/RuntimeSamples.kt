package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.nio.file.Path
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.Timer

internal data class Worker(val key: String, val state: String, val pid: Long?, val workerPid: Long?,
    val cpuPercent: String?, val workerRssKb: Long?, val heapUsedBytes: Long?, val heapMaxBytes: Long?,
    val activeRequests: Long?, val clients: Long?, val requests: Long?, val uptimeSeconds: Long?,
    val idleSeconds: Long?, val workspaces: List<String>?) {
    fun continues(old: Worker) = pid != null && workerPid != null && key == old.key && pid == old.pid &&
        workerPid == old.workerPid && (uptimeSeconds == null || old.uptimeSeconds == null || uptimeSeconds >= old.uptimeSeconds)
}

private fun JsonObject.integer(name: String) =
    (get(name) as? JsonPrimitive)?.takeIf { it.isNumber }?.asString?.toLongOrNull()

internal data class Sample(val displayTime: String, val sharedSupported: Boolean, val daemons: List<Worker>) {
    companion object {
        private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

        fun parse(text: String): Sample {
            val obj = versioned(text)
            val seconds = obj.integer("timestampEpochSecs")
            require(seconds != null && seconds >= 0) { "Invalid daemon sample timestamp." }
            val time = try {
                Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()).format(clock)
            } catch (e: DateTimeException) {
                throw IllegalArgumentException("Invalid daemon sample timestamp.", e)
            }
            val shared = obj["sharedSupported"] as? JsonPrimitive
            require(shared != null && shared.isBoolean) { "Invalid daemon sharing flag." }
            val rows = obj["daemons"]
            require(rows is JsonArray) { "Invalid daemon list." }
            val gson = Gson()
            val workers = rows.map { row ->
                require(row is JsonObject) { "Invalid daemon entry." }
                for (name in listOf("key", "state")) {
                    val value = row[name] as? JsonPrimitive
                    require(value != null && value.isString && value.asString.isNotBlank()) { "Invalid daemon $name." }
                }
                val pid = row.integer("pid")
                require(row["pid"]?.isJsonNull == true || (pid != null && pid in 0L..UInt.MAX_VALUE.toLong())) {
                    "Invalid daemon PID."
                }
                gson.fromJson(row, Worker::class.java)
            }
            return Sample(time, shared.asBoolean, workers)
        }
    }
}

internal fun versioned(text: String) = JsonParser.parseString(text).asJsonObject.also {
    require(it.integer("schemaVersion") == 1L) { "Unsupported runtime schema. Use the matching scpk CLI." }
}

internal class WorkerHistory {
    private val rows = mutableMapOf<String, ArrayDeque<Worker>>()
    fun record(sample: Sample) {
        rows.keys.retainAll(sample.daemons.map { it.key }.toSet())
        for (worker in sample.daemons) {
            val series = rows.getOrPut(worker.key) { ArrayDeque() }
            if (series.isNotEmpty() && !worker.continues(series.last())) series.clear()
            if (series.size == 30) series.removeFirst()
            series.add(worker)
        }
    }
    fun series(key: String) = rows[key].orEmpty()

    fun render(sample: Sample) = buildString {
        if (!sample.sharedSupported) {
            append("This platform uses foreground workers only, as on Windows.")
            return@buildString
        }
        appendLine("Shared workers · ${sample.displayTime}")
        if (sample.daemons.isEmpty()) appendLine("No running daemons.")
        else appendLine("Totals across all workspaces · last 30 samples (dots mark gaps)")
        for (w in sample.daemons) {
            fun metric(label: String, unit: String, value: (Worker) -> Double?) {
                val points = series(w.key).map(value)
                val max = points.filterNotNull().maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
                val bars = points.joinToString("") { point ->
                    point?.let { "▁▂▃▄▅▆▇█"[(it / max * 7).toInt().coerceIn(0, 7)].toString() } ?: "·"
                }
                val current = value(w)?.let { "%.1f %s".format(it, unit) } ?: "unknown"
                appendLine("$label   $current    $bars")
            }
            appendLine()
            appendLine("${w.key} · ${w.state}")
            appendLine("PID ${w.pid ?: "unknown"}   Worker ${w.workerPid ?: "unknown"}")
            metric("CPU", "%") { it.cpuPercent?.replace(',', '.')?.toDoubleOrNull() }
            metric("RSS", "MiB") { it.workerRssKb?.div(1024.0) }
            metric("Heap", "MiB") { it.heapUsedBytes?.div(1048576.0) }
            appendLine("Heap limit ${w.heapMaxBytes?.takeIf { it in 1 until Long.MAX_VALUE }?.let { "${it / 1048576} MiB" } ?: "unknown"}")
            appendLine("Active ${w.activeRequests ?: "unknown"}   Clients ${w.clients ?: "unknown"}   Requests ${w.requests ?: "unknown"}")
            appendLine("Idle (s) ${w.idleSeconds ?: "unknown"}   Uptime (s) ${w.uptimeSeconds ?: "unknown"}")
            appendLine("Recent workspaces · ${w.workspaces?.size ?: "unknown"}")
            w.workspaces?.forEach { appendLine(it) }
        }
    }
}

internal data class Reading(val sample: Sample?, val text: String)
internal data class Observer(val project: Project, val root: Path, val receive: (Reading) -> Unit)

// The IDE process shares its environment across projects. Relative daemon overrides
// and relative executable paths depend on the command's working directory.
internal fun sampleKey(exe: String, root: Path): Pair<String, Path?> {
    val relative = listOf("SCPK_DAEMON_DIR", "SCPK_DAEMON_FALLBACK_DIR", "SCPK_CACHE_DIR", "XDG_CACHE_HOME")
        .mapNotNull(System::getenv).any { !Path.of(it).isAbsolute }
    return exe to root.takeIf { relative || (('/' in exe || '\\' in exe) && !Path.of(exe).isAbsolute) }
}

/** Subscription and publication run on the event thread. No project owns another window's timer. */
@Service(Service.Level.APP)
internal class RuntimeSamples : Disposable {
    private val streams = mutableMapOf<Pair<String, Path?>, Stream>()
    fun subscribe(observer: Observer): () -> Unit {
        val key = sampleKey(observer.project.service<Workspace>().executable, observer.root)
        val stream = streams.getOrPut(key) { Stream(key.first) }
        stream.observers.add(observer)
        stream.last?.let(observer.receive)
        stream.startIfIdle()
        return {
            stream.observers.remove(observer)
            if (stream.observers.isEmpty()) {
                stream.stop()
                streams.remove(key, stream)
            }
        }
    }

    internal val activeCount get() = streams.size
    override fun dispose() {
        streams.values.forEach { it.stop() }
        streams.clear()
    }

    private class Stream(private val executable: String) {
        val observers = mutableSetOf<Observer>()
        private val history = WorkerHistory()
        private val timer = Timer(5000) { poll() }.apply { isRepeats = false }
        private var pending = false
        @Volatile private var stopped = false
        @Volatile private var handler: CapturingProcessHandler? = null
        var last: Reading? = null
        fun stop() {
            stopped = true
            timer.stop()
            handler?.destroyProcess()
        }

        private fun valid(o: Observer) = !o.project.isDisposed && TrustedProjects.isProjectTrusted(o.project) &&
            o.project.service<Workspace>().executable == executable

        fun startIfIdle() { if (!timer.isRunning) poll() }

        private fun poll() {
            if (stopped || pending) return
            val source = observers.firstOrNull(::valid) ?: return
            pending = true
            val app = ApplicationManager.getApplication()
            app.executeOnPooledThread {
                val result = runCatching {
                    check(!stopped && valid(source))
                    val process = CapturingProcessHandler(command(source.project, source.root, listOf("daemon", "top", "--once", "--json")))
                    handler = process
                    if (stopped) process.destroyProcess()
                    val output = process.runProcess(15000)
                    check(!output.isTimeout) { "Daemon sample timed out." }
                    check(output.exitCode == 0) { failure(output.stdout, output.stderr) }
                    Sample.parse(output.stdout)
                }
                handler = null
                app.invokeLater {
                    if (stopped) return@invokeLater
                    pending = false
                    val reading = result.fold({
                        history.record(it)
                        Reading(it, history.render(it))
                    }, { Reading(null, safeMessage(it.message ?: "Sample failed")) })
                    last = reading
                    timer.initialDelay = if (result.isSuccess) 5000 else (timer.initialDelay * 2).coerceAtMost(60000)
                    timer.restart()
                    observers.toList().filter(::valid).forEach { it.receive(reading) }
                }
            }
        }
    }
}
