package dev.scpk.idea

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Path

internal fun sampleFile(name: String) = File(System.getProperty("scpk.examples"), "daemon-$name.json")

class RuntimeTest {
    private fun sample(name: String) = Sample.parse(sampleFile(name).readText())

    @Test fun malformedSamplesFailDuringParsingBeforePublication() {
        fun snapshot(time: String = "0", shared: String = "true", rows: String = "[]") =
            """{"schemaVersion":1,"timestampEpochSecs":$time,"sharedSupported":$shared,"daemons":$rows}"""
        for (invalid in listOf(
            snapshot(time = Long.MAX_VALUE.toString()), snapshot(time = "-1"), snapshot(time = "null"),
            snapshot(time = "1.5"), snapshot(shared = "null"), snapshot(shared = "\"true\""),
            snapshot(rows = "null"), snapshot(rows = "[null]"),
            snapshot(rows = """[{"state":"running","pid":null}]"""),
            snapshot(rows = """[{"key":"a","pid":null}]"""),
            snapshot(rows = """[{"key":42,"state":"running","pid":null}]"""),
            snapshot(rows = """[{"key":"a","state":null,"pid":null}]"""),
            snapshot(rows = """[{"key":"a","state":"running","pid":-1}]""")
        )) {
            assertThrows(invalid, IllegalArgumentException::class.java) { Sample.parse(invalid) }
        }
        val valid = Sample.parse(snapshot(rows = """[{"key":"a","state":"starting","pid":null}]"""))
        assertTrue("a · starting" in WorkerHistory().render(valid))
    }

    @Test fun sharedTotalsAndHistoryFollowOneWorkerLifetime() {
        val shared = sample("shared")
        val worker = shared.daemons.single()
        val history = WorkerHistory()
        repeat(35) { history.record(shared) }
        assertEquals(30, history.series(worker.key).size)
        val summary = history.render(shared)
        assertEquals(1, Regex("RSS").findAll(summary).count())
        assertTrue("Recent workspaces · 2" in summary)
        assertTrue("256" in summary)
        history.record(shared.copy(daemons = listOf(worker.copy(workerPid = 1000))))
        assertEquals(1, history.series(worker.key).size)
        assertFalse(worker.copy(uptimeSeconds = 1).continues(worker))
        history.record(sample("empty"))
        assertTrue(history.series(worker.key).isEmpty())
        assertTrue("No running" in history.render(sample("empty")))
        assertTrue("foreground" in history.render(shared.copy(sharedSupported = false)))
        history.record(sample("unknown"))
        assertTrue("CPU   unknown" in history.render(sample("unknown")))
        assertThrows(IllegalArgumentException::class.java) { Sample.parse("""{"schemaVersion":2}""") }
    }

    @Test fun nestedRootsMissingWorktreesAndOtherRepositories() {
        val rows = inventory("""{"schemaVersion":1,"worktrees":[
            {"path":"/repo","branch":"main","stale":false},
            {"path":"/repo/app","head":"abc","stale":false},
            {"path":"/repo/missing","branch":"old","stale":true},
            {"path":"/checkouts/feature","seededFrom":"/repo","mode":"cow","stale":false},
            {"path":"/repo2","branch":"main","stale":false}]}""")
        val worker = sample("shared").daemons.single()
        val keys = associations(rows, listOf(worker))
        assertEquals(setOf(Path.of("/repo/app"), Path.of("/checkouts/feature")), keys.keys)
        assertTrue("detached abc" in rows[1].toString())
        assertEquals("/repo", rows[3].source)
        assertTrue(associations(rows, listOf(worker.copy(workspaces = listOf("/repo22")))).isEmpty())
        assertTrue(associations(listOf(rows[2]), listOf(worker.copy(workspaces = listOf("/repo/missing")))).isEmpty())
        assertEquals(Path.of("/new/app"), seedDestination(Path.of("/repo/app"), Path.of("/repo"), Path.of("/new")))
        assertThrows(IllegalArgumentException::class.java) {
            seedDestination(Path.of("/repo/app"), Path.of("/repo2"), Path.of("/new"))
        }
        assertTrue(localLink(Path.of("/new/app"), "/new/app"))
        assertFalse(localLink(Path.of("/new/app"), "/repo/app"))
        assertNotEquals(sampleKey("./scpk", Path.of("/repo")), sampleKey("./scpk", Path.of("/new")))
    }
}
