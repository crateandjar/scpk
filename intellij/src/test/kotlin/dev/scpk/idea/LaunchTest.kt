package dev.scpk.idea

import com.intellij.debugger.ui.breakpoints.JavaLineBreakpointType
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.XDebuggerUtil

class LaunchTest : HeavyPlatformTestCase() {
    fun testDebuggerAndForkedTests() {
        val dir = createTempDir("scpk launch")
        dir.resolve("scpk.yaml").writeText("name: sample\nscala: 3.9.0\nmainClass: Probe\ntestDependencies:\n  org.scalameta::munit: 1.2.1\n")
        val main = dir.resolve("src/main/java/Probe.java")
        main.parentFile.mkdirs()
        main.writeText("""
            public class Probe {
              public static void main(String[] args) {
                System.out.println("break here");
                if (args.length > 0 && args[0].equals("link"))
                  throw new NoSuchMethodError("int scala.Option.greet(int)");
                if (args.length > 0) {
                  Runtime.getRuntime().addShutdownHook(new Thread(() -> new java.io.File("stopped").mkdir()));
                  new java.io.File("started").mkdir();
                  try { Thread.sleep(60000); } catch (InterruptedException ignored) {}
                }
              }
            }
        """.trimIndent())
        val suite = dir.resolve("src/test/scala/ProbeSuite.scala")
        suite.parentFile.mkdirs()
        suite.writeText("""
            class ProbeSuite extends munit.FunSuite:
              test("probe") { Probe.main(Array.empty[String]) }
              test("other") {
                Probe.main(Array.empty[String])
                val ignored = "body literal"
                fail("selected failure")
              }
              test("linkage") { Probe.main(Array("link")) }
        """.trimIndent())
        synchronizeTempDirVfs(dir.toPath())
        val workspace = project.service<Workspace>()
        workspace.executable = System.getProperty("scpk.bin")
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Sync", { !workspace.busy && (workspace.model != null || workspace.error != null) }, 40)
        val model = workspace.model ?: error(workspace.error ?: "sync failed")
        val id = model.variants.single().id
        val file = LocalFileSystem.getInstance().findFileByIoFile(main)!!
        val module = com.intellij.openapi.module.ModuleManager.getInstance(project).findModuleByName("sample")!!
        val task = com.intellij.task.ProjectTaskManager.getInstance(project).build(module)
        var built: Boolean? = null
        task.onSuccess { built = !it.hasErrors() && !it.isAborted }
        waitWithEventsDispatching("Delegate Build Module", { built != null }, 60)
        assertEquals(true, built)
        assertTrue(dir.resolve(".scpk/out/$id").isDirectory)
        assertFalse(dir.resolve(".scpk/idea-out/$id").exists())
        val psi = com.intellij.psi.PsiManager.getInstance(project)
        for ((source, text) in listOf(main to "main(", suite to "ProbeSuite", suite to "\"probe\"")) {
            val element = psi.findFile(LocalFileSystem.getInstance().findFileByIoFile(source)!!)!!
                .findElementAt(source.readText().indexOf(text))!!
            assertNotNull("Missing gutter for $text on $element under ${element.parent.javaClass} with ${model.variants.first().testDirs}", Gutter().getLineMarkerInfo(element))
        }
        val testPsi = psi.findFile(LocalFileSystem.getInstance().findFileByIoFile(suite)!!)!!
        val body = testPsi.findElementAt(suite.readText().indexOf("\"body literal\""))!!
        assertNull(Gutter().getLineMarkerInfo(body))
        if (com.intellij.openapi.util.SystemInfo.isUnix) {
            val cli = command(project, dir.toPath(), listOf("run", id, "--", "wait"))
            val process = LiveProcess.start(cli, BuildFeed(project, dir.toPath(), "Stop main"))
            process.startNotify()
            try {
                waitWithEventsDispatching("Main started", { dir.resolve("started").exists() }, 20)
                process.destroyProcess()
                waitWithEventsDispatching("Stop main", { process.isProcessTerminated }, 10)
                assertTrue("Shutdown hook ran", dir.resolve("stopped").isDirectory)
            } finally {
                if (!process.isProcessTerminated) process.killProcess()
            }
        }
        // Exercise both real event transports. The artificial exception identifies a class
        // on the locked classpath, but there is no call to greet in Probe.
        for (args in listOf(listOf("run", id, "--", "link"), listOf("test", "--ide-case", id, "ProbeSuite", "linkage"))) {
            val mainRun = args.first() == "run"
            val capture = LinkageRun(mainRun)
            val feed = BuildFeed(project, dir.toPath(), "Linkage", linkage = capture)
            val process = LiveProcess.start(command(project, dir.toPath(), args), feed)
            process.startNotify()
            try {
                waitWithEventsDispatching("Collect linkage evidence", { process.isProcessTerminated }, 60)
                val observation = capture.observations().single()
                assertEquals(if (mainRun) "runtime" else "test-runtime", observation.trace.scope)
                assertEquals(id, observation.trace.variant)
                assertEquals("Probe", observation.error.caller)
                val session = workspace.dependencies
                waitWithEventsDispatching("Dependency inventory", { !session.working }, 20)
                session.inspect(observation)
                waitWithEventsDispatching("Inspect class ownership", { !session.working }, 20)
                val report = session.linkage ?: error(session.message)
                assertEquals(observation, report.observation)
                assertTrue(report.text.contains("No matching direct invocation"))
                assertTrue(report.key.orEmpty().startsWith("org.scala-lang:scala-library:"))
            } finally {
                if (!process.isProcessTerminated) process.killProcess()
                workspace.lastBuild = null
            }
        }
        val debugger = XDebuggerManager.getInstance(project)
        val type = XDebuggerUtil.getInstance().findBreakpointType(JavaLineBreakpointType::class.java)
        val breakpoint = WriteAction.computeAndWait<com.intellij.xdebugger.breakpoints.XLineBreakpoint<*>, RuntimeException> {
            debugger.breakpointManager.addLineBreakpoint(type, file.url, 2, type.createBreakpointProperties(file, 2))
        }
        try {
            val test = listOf("test", "--ide-case", id, "ProbeSuite", "probe", "--timeout", "60")
            val failing = FailedCase(id, "ProbeSuite", "other").arguments(test)
            for (args in listOf(listOf("run", id, "--main", "Probe"), test, failing)) {
                launch(project, dir.toPath(), args, false, debug = true)
                waitWithEventsDispatching("Hit breakpoint in $args, last build ${workspace.lastBuild}", {
                    debugger.debugSessions.any { it.isSuspended } || workspace.lastBuild != null
                }, 55)
                val session = debugger.debugSessions.singleOrNull { it.isSuspended }
                    ?: error("Did not suspend for $args. ${workspace.lastBuild}")
                val handler = session.debugProcess.processHandler
                val console = session.runContentDescriptor.executionConsole
                session.resume()
                waitWithEventsDispatching("Exit debug process", { handler.isProcessTerminated }, 30)
                assertEquals(if (args == failing) 1 else 0, handler.exitCode)
                if (args.first() == "test") {
                    val name = args[4]
                    val tree = (console as SMTRunnerConsoleView).resultsViewer.testsRootNode
                    waitWithEventsDispatching("Populate test tree", { tree.allTests.any { it.name == name } }, 10)
                    val leaf = tree.allTests.single { it.name == name }
                    assertEquals("ProbeSuite", leaf.parent.name)
                    assertEquals(id, leaf.parent.parent.name)
                    if (args == failing) {
                        assertTrue(leaf.isDefect)
                        val location = leaf.getLocation(project, com.intellij.psi.search.GlobalSearchScope.projectScope(project))
                            ?: error("Unresolved test location ${leaf.locationUrl}")
                        val source = location.psiElement
                        assertEquals(suite.canonicalPath, source.containingFile.virtualFile.canonicalPath)
                        assertEquals(5, source.containingFile.viewProvider.document!!.getLineNumber(source.textOffset))
                    } else assertTrue(leaf.isPassed)
                }
                workspace.lastBuild = null
            }
        } finally {
            debugger.debugSessions.forEach { it.stop() }
            WriteAction.run<RuntimeException> { debugger.breakpointManager.removeBreakpoint(breakpoint) }
        }
    }
}
