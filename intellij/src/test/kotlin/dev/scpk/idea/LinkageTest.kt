package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider

class LinkageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val gson = Gson()
    private val failure = "java.lang.NoSuchMethodError: 'int example.Api.greet(int)'\n\tat example.Caller.call(Caller.java:4)"
    private fun event(variant: String, scope: String) = gson.toJsonTree(
        JvmTrace(".", "hash", variant, "linux", scope, emptyList())
    ).asJsonObject.apply { addProperty("t", "jvm.classpath") }

    @Test fun tracesAreInvocationAndTaskLocal() {
        val main = LinkageRun(true)
        main.stderr("Exception in thread \"main\" java.lang.")
        main.stderr(failure.removePrefix("java.lang."))
        main.event(event("app", "runtime"))
        main.finish()
        val observed = main.observations().single()
        assertEquals("example.Api", observed.error.owner)
        assertEquals("example.Caller", observed.error.caller)
        for (prefix in listOf("loader//", "loader/module@1/", "module@1/")) {
            assertEquals("example.Caller", linkError(failure.replace("at example", "at ${prefix}example"))?.caller)
        }
        assertNull(linkError("logging NoSuchMethodError: example.Api.greet()"))
        val test = LinkageRun(false)
        test.stderr(failure)
        test.event(event("app", "test-runtime"))
        test.event(event("util", "test-runtime"))
        for (target in listOf("unknown", "util", "app")) {
            test.event(JsonParser.parseString("""{"t":"test.case","task":"$target#test","status":"failed",
              "suite":"Example","name":"check","failure":{"stackTrace":${gson.toJson(failure)}}}""").asJsonObject)
        }
        test.finish()
        assertEquals(listOf("util", "app"), test.observations().map { it.trace.variant })
        assertNotEquals(observed.run, test.observations().first().run)
        val noTrace = LinkageRun(true)
        noTrace.stderr(failure)
        noTrace.finish()
        assertTrue(noTrace.observations().isEmpty())
    }

    private fun jar(name: String, type: String, source: String, dependency: Path? = null): Path {
        val dir = tmp.newFolder(name).toPath()
        val file = Files.writeString(dir.resolve("$type.java"), "package example; public class $type { $source }")
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
            "-classpath", (dependency ?: dir).toString(), "-d", dir.toString(), file.toString()))
        val jar = dir.resolve("$name.jar")
        JarOutputStream(Files.newOutputStream(jar)).use {
            val entry = "example/$type.class"
            it.putNextEntry(JarEntry(entry))
            Files.copy(dir.resolve(entry), it)
        }
        return jar
    }

    @Test fun rejectsOverridesBeyondTheIdeRuntime() {
        val jar = tmp.newFile("multi.jar").toPath()
        val manifest = Manifest().apply {
            mainAttributes.putValue("Manifest-Version", "1.0")
            mainAttributes.putValue("Multi-Release", "true")
        }
        JarOutputStream(Files.newOutputStream(jar), manifest).use {
            it.putNextEntry(JarEntry("META-INF/versions/30/example/Api.class"))
        }
        assertNull(LinkageProbe.read(jar, "example.Other"))
        assertThrows(java.io.IOException::class.java) { LinkageProbe.read(jar, "example.Api") }
    }

    @Test fun distinguishesMissingDeclarationsReferencesAndUnknownOwnership() {
        val root = tmp.root.toPath()
        val lock = Files.writeString(root.resolve("scpk-lock.yaml"), "current")
        val requested = jar("requested", "Api", "public int greet(int i) { return i; } public void unused() {}")
        val selected = jar("selected", "Api", "public int greet(long i) { return 0; }")
        val caller = jar("client", "Caller", "public int call() { return new Api().greet(1); }", requested)
        val trace = JvmTrace(root.toString(), lockDigest(lock), "app", "linux", "runtime", listOf(
            LaunchEntry(caller.toString(), "client", lockDigest(caller)),
            LaunchEntry(selected.toString(), "api", lockDigest(selected))))
        val model = gson.fromJson("""{"lockDigest":"${trace.lockDigest}","system":"linux"}""", Snapshot::class.java)
        val data = Inventory.parse("""{"schemaVersion":1,"ok":true,"dependencies":[],"resolution":{
            "status":"current","systems":["linux"],"variants":{"app":{"runtimeClasspath":["client","api"]}},
            "artifacts":{"client":{"group":"example","artifact":"client","version":"1"},
                         "api":{"group":"example","artifact":"lib","version":"2"}}}}""")
        fun inspect(text: String = failure, launch: JvmTrace = trace, baseline: Path? = null) =
            Observation("run", launch, null, linkError(text)!!).inspect(root, model, data, emptyList(), baseline)
        assertFalse(inspect().text.contains("unused"))
        for (invalid in listOf(caller, lock)) {
            val retry = inspect(baseline = invalid)
            assertEquals("api", retry.key)
            assertTrue(retry.text.contains("Comparison unavailable"))
            assertTrue(retry.text.contains("example.Caller.call()I"))
        }
        val report = inspect(baseline = requested)
        assertEquals("api", report.key)
        assertTrue(report.text.contains("greet(J)I"))
        assertTrue(report.text.contains("unused()V"))
        assertTrue(report.text.contains("example.Caller.call()I → example.Api.greet(I)I"))
        assertTrue(report.text.contains("References a removed declaration"))
        assertTrue(inspect("java.lang.NoClassDefFoundError: example/Gone").text.contains("No definition"))
        assertTrue(inspect("java.lang.NoClassDefFoundError: Could not initialize class example.Api")
            .text.contains("initialization failed"))
        val duplicate = trace.copy(entries = trace.entries + LaunchEntry(requested.toString(), null, null))
        assertThrows(IllegalArgumentException::class.java) { inspect(launch = duplicate) }
        Files.writeString(lock, "changed")
        assertNull(inspect().key)
        Files.writeString(lock, "current")
        Files.copy(requested, selected, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertThrows(IllegalArgumentException::class.java) { inspect() }
        Files.delete(selected)
        assertThrows(IllegalArgumentException::class.java) { inspect() }
    }
}
