package dev.scpk.idea

import com.google.gson.JsonObject
import com.intellij.execution.Executor
import com.intellij.execution.testframework.JavaTestLocator
import com.intellij.execution.testframework.TestConsoleProperties
import com.intellij.execution.testframework.sm.SMCustomMessagesParsing
import com.intellij.execution.testframework.sm.runner.*
import com.intellij.execution.testframework.sm.runner.events.*
import com.intellij.openapi.util.Key
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArraySet

internal data class FailedCase(val target: String, val suite: String, val name: String) {
    fun arguments(args: List<String>): List<String> {
        // Keep the original selectors (including exclusions) and framework argument boundary.
        val position = requireNotNull(args.verbIndex()) + 1
        val tail = args.drop(position)
        val rest = if (tail.firstOrNull() == "--ide-case") tail.drop(4) else tail
        return args.take(position) + listOf("--ide-case", target, suite, name) + rest
    }
}

// Each console owns its processor, node ids and rerun selection. Process output is always text,
// including strings resembling TeamCity service messages printed by a test.
internal class TestTree(run: ScpkRun, executor: Executor, private val root: Path) :
    SMTRunnerConsoleProperties(run, "scpk", executor), SMCustomMessagesParsing {
    private var next = 0
    private val targets = mutableMapOf<String, String>()
    private val suites = mutableMapOf<Pair<String, String>, String>()
    val failed = CopyOnWriteArraySet<FailedCase>()
    @Volatile private var sink: GeneralTestEventsProcessor? = null
    init { isIdBasedTestTree = true }
    override fun getTestLocator() = JavaTestLocator.INSTANCE
    override fun createTestEventsConverter(framework: String, properties: TestConsoleProperties) =
        object : OutputToGeneralTestEventsConverter(framework, properties) {
            override fun setProcessor(processor: GeneralTestEventsProcessor?) {
                super.setProcessor(processor)
                sink = processor
            }
            override fun process(text: String, outputType: Key<*>) {
                fireOnUncapturedOutput(text, outputType)
            }
        }

    fun accept(task: String, e: JsonObject) {
        val p = sink ?: return
        if (!task.endsWith("#test")) return
        val target = task.removeSuffix("#test")
        val parent = targets.getOrPut(task) {
            (++next).toString().also {
                p.onSuiteStarted(TestSuiteStartedEvent(target, it, "0", null, null, null, null, true))
            }
        }
        val duration = e.str("durationMs")?.toLongOrNull()
        val type = e.str("t")
        if (type == "task.end") {
            if (e.str("status") !in listOf("crashed", "cancelled")) {
                p.onSuiteFinished(TestSuiteFinishedEvent(target, parent, duration))
            }
            return
        }
        if (type == "log") {
            p.onTestOutput(TestOutputEvent(target, parent, e.str("message").orEmpty() + "\n", e.str("level") != "error"))
            return
        }
        val suite = e.str("suite") ?: return
        val location = "${JavaTestLocator.SUITE_PROTOCOL}://$suite"
        val suiteId = suites.getOrPut(task to suite) {
            (++next).toString().also {
                p.onSuiteStarted(TestSuiteStartedEvent(suite, it, parent, location, null, null, null, true))
            }
        }
        if (type == "test.suite.end") {
            suites.remove(task to suite)
            p.onSuiteFinished(TestSuiteFinishedEvent(suite, suiteId, duration))
        }
        if (type != "test.case") return
        val id = (++next).toString()
        val name = e.str("name") ?: return
        val failure = e.getAsJsonObject("failure")
        val url = failure?.str("file")?.let { "file://${root.resolve(it)}:${failure.str("line") ?: 1}" } ?: location
        p.onTestStarted(TestStartedEvent(name, id, suiteId, url, null, null, null, true))
        when (val status = e.str("status")) {
            "failed", "error" -> {
                failed += FailedCase(target, suite, name)
                p.onTestFailure(TestFailedEvent(name, id, failure?.str("message") ?: status, failure?.str("stackTrace"),
                    status == "error", null, null, null, null, false, false, duration ?: 0))
            }
            "passed" -> Unit
            else -> p.onTestIgnored(TestIgnoredEvent(name, id, status, null))
        }
        p.onTestFinished(TestFinishedEvent(name, id, duration))
    }
}
