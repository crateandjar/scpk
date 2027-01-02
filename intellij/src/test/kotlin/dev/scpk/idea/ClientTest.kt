package dev.scpk.idea

import com.intellij.util.execution.ParametersListUtil
import org.junit.Assert.*
import org.junit.Test

class ClientTest {
    @Test fun commandsMatchTargetAndCliCapabilities() {
        val library = Target("lib@jvm-3", "lib", "jvm", "3", true, false, null, emptyList())
        val commands = listOf("compile", "compile-tests", "test", "run", "package")
        assertEquals(listOf(Task.COMPILE, Task.COMPILE_TESTS, Task.JAR, Task.ASSEMBLY),
            Task.entries.filter { it.supported(library, commands) })
        val app = library.copy(hasTests = true, mainClass = "app.Main")
        assertTrue(Task.entries.all { it.supported(app, commands) })
        assertFalse(Task.APPLICATION.supported(app.copy(platform = "js"), commands))
        for (platform in listOf("js", "native")) {
            assertTrue(Task.entries.none { it.supported(app.copy(platform = platform), commands) })
        }
        assertFalse(Task.COMPILE_TESTS.supported(app, listOf("compile")))
        assertFalse(Task.TEST.supported(app, commands - "test"))
    }

    @Test fun rejectedModelsAndDiagnostics() {
        listOf("oops", "{}", """{"schemaVersion":1}""", """{"schemaVersion":2}""").forEach { input ->
            assertThrows(Exception::class.java) { Snapshot.parse(input) }
        }
        assertTrue(failure("", "error: unrecognized subcommand 'model'").contains("matching"))
        val message = failure("""{"error":{"message":"pins.yaml:3:1: https://user:key@repo.invalid token=1234"}}""", "")
        assertTrue(message.startsWith("pins.yaml:3:1:"))
        assertFalse("user:key" in message || "1234" in message)
    }

    @Test fun longInstallErrorPreservesRollbackDiagnostics() {
        val detail = "Install failed " + "x".repeat(4000) +
            "\nincomplete rollback:\n  app/scpk.yaml has a newer save token=secret\nReview files and rerun scpk install."
        val message = failure(com.google.gson.Gson().toJson(mapOf("error" to mapOf("message" to detail))), "")
        assertTrue(message.startsWith("Install failed"))
        assertTrue("incomplete rollback" in message && "app/scpk.yaml" in message && "scpk install" in message)
        assertFalse("secret" in message)
    }

    @Test fun argumentsAndSettingsStayIsolated() {
        val args = listOf("-F", "util", "test", "--suite", "*Suite", "--timeout", "60", "--", "a b", "-q")
        assertEquals(args, ParametersListUtil.parse(ParametersListUtil.join(args)))
        val result = configurations("""[{"id":"sample","release":17,"env":{"TOKEN":"private"},"jvmOptions":["-Dtoken=private"]}]""")
        assertEquals(mapOf("release" to "17"), result.single().values)
    }
}
