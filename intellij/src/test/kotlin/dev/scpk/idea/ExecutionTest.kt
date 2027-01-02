package dev.scpk.idea

import com.intellij.util.execution.ParametersListUtil
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ExecutionTest {
    @Test fun rerunPreservesCliArgumentsAndReplacesOnlyPreviousCase() {
        val before = listOf("--no-daemon", "-F", "test", "-C", "dir", "test")
        val after = listOf("--suite", "*Suite", "--timeout", "33", "--jvm-opt", "-Xmx512m", "--", "--ide-case", "raw")
        val args = before + after
        val first = FailedCase("lib@jvm-3", "x.A", "a test")
        val second = first.copy(suite = "x.B", name = "β with spaces")
        val command = second.arguments(first.arguments(args))
        assertEquals(before + listOf("--ide-case", second.target, second.suite, second.name) + after, command)
        assertEquals(command, ParametersListUtil.parse(ParametersListUtil.join(command)))
        assertEquals("run", listOf("--filter", "test", "run", "--", "test").verb())
    }

    @Test fun partialUtf8AndInterleavedRuns() {
        val root = Files.createTempDirectory("scpk-tail")
        try {
            val a = root.resolve("a")
            val b = root.resolve("b")
            val one = mutableListOf<String>()
            val two = mutableListOf<String>()
            val left = Tail(a) { one.add(it.str("name")!!) }
            val right = Tail(b) { two.add(it.str("name")!!) }
            left.drain()
            val line = "{\"name\":\"α\"}\n".toByteArray()
            Files.write(a, line.copyOfRange(0, line.size - 4))
            left.drain()
            assertTrue(one.isEmpty())
            Files.writeString(b, "{\"name\":\"other\"}\n")
            right.drain()
            Files.write(a, line.copyOfRange(line.size - 4, line.size), java.nio.file.StandardOpenOption.APPEND)
            left.drain()
            left.drain()
            assertEquals(listOf("α"), one)
            assertEquals(listOf("other"), two)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
