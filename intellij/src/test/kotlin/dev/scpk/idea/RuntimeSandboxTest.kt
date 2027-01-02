package dev.scpk.idea

import com.google.gson.Gson
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import java.nio.file.Files
import java.nio.file.Path

class RuntimeSandboxTest : HeavyPlatformTestCase() {
    fun testNativeRegistrationAndDisabledGitFallback() {
        val enabled = !java.lang.Boolean.getBoolean("scpk.withoutGit")
        val native = project.getService(NativeTrees::class.java)
        assertEquals(enabled, native != null)
        if (enabled) {
            assertNotNull(ActionManager.getInstance().getAction("Git.Show.WorkingTrees"))
            val ep = ExtensionPointName.create<Any>("Git4Idea.worktreeSettingsPanelProvider")
            assertTrue(ep.extensionList.any { it.javaClass.name == "dev.scpk.idea.git.ReusePanel" })
            val query = ApplicationManager.getApplication().executeOnPooledThread(java.util.concurrent.Callable { native!!.roots() })
            waitWithEventsDispatching("Read Git repository inventory", { query.isDone }, 15)
            assertNotNull(query.get())
        }
        val base = createTempDir("scpk runtime")
        val panel = RuntimePanel(project, base.toPath())
        panel.bind()
        assertEquals(0, ApplicationManager.getApplication().service<RuntimeSamples>().activeCount)
        panel.dispose()
    }

    fun testAliasAndNestedCheckoutUseOnlyTheOpenedInventory() {
        val tmp = createTempDir("nested runtime").toPath().toRealPath()
        val nested = Files.createDirectory(tmp.resolve("repo"))
        // Windows can require elevated privileges to create a directory symlink.
        val alias = if (SystemInfo.isWindows) nested.resolve("..").resolve("repo")
            else Files.createSymbolicLink(tmp.resolve("alias"), nested)
        fun report(path: Path): String {
            val encoded = Gson().toJson(path.toString())
            return """{"schemaVersion":1,"current":$encoded,
                "worktrees":[{"path":$encoded,"branch":"main","stale":false}]}"""
        }
        val view = runtimeTrees(alias, setOf(tmp, nested)) { report(it) }
        assertEquals(nested, view.current?.path)
        assertTrue(view.sources.isEmpty()) // A different repository is never a seed source.
        assertEquals(2, view.rows.size)
        val failed = runtimeTrees(alias, setOf(tmp)) {
            if (it == nested) error("not available")
            report(it)
        }
        assertNull(failed.current)
        assertEquals(tmp, failed.rows.single().path)
    }

    fun testTwoVisibleObserversShareOneProcessUntilHidden() {
        val dir = createTempDir("shared runtime").toPath()
        assertFalse("Gradle must isolate daemon state", System.getenv("SCPK_DAEMON_DIR").isNullOrBlank())
        project.service<Workspace>().executable = System.getProperty("scpk.bin")
        val samples = ApplicationManager.getApplication().service<RuntimeSamples>()
        var first: Reading? = null
        var second: Reading? = null
        val hide = samples.subscribe(Observer(project, dir) { first = it })
        val hideSecond = samples.subscribe(Observer(project, dir) { second = it })
        try {
            assertEquals(1, samples.activeCount)
            waitWithEventsDispatching("Share a daemon snapshot", { first != null && second != null }, 20)
            val reading = requireNotNull(first)
            assertNotNull(reading.text, reading.sample)
            assertSame(reading, second)
            hide()
            assertEquals(1, samples.activeCount)
        } finally {
            hide()
            hideSecond()
        }
        assertEquals(0, samples.activeCount)
    }

    fun testGitCreatedCheckoutCanSeedOnceWithoutCopyingLink() {
        val tmp = createTempDir("scpk git")
        val src = tmp.resolve("base").apply { mkdirs() }
        val dst = tmp.resolve("second")
        fun git(vararg args: String) {
            val p = ProcessBuilder("git", *args).directory(src).redirectErrorStream(true).start()
            val output = p.inputStream.bufferedReader().readText()
            assertEquals(output, 0, p.waitFor())
        }
        src.resolve("scpk.yaml").writeText("name: app\nscala: none\n")
        git("init")
        git("add", "scpk.yaml")
        git("-c", "user.name=Test", "-c", "user.email=test@example.org", "commit", "-m", "test")
        git("worktree", "add", "--detach", dst.path)
        val classes = src.resolve(".scpk/out/app@jvm/classes").apply { mkdirs() }
        classes.resolve("A.class").writeText("A")
        src.resolve(".scpk/intellij-linked").writeText("original")
        project.service<Workspace>().executable = System.getProperty("scpk.bin")
        val source = src.toPath().toRealPath()
        val dest = dst.toPath().toRealPath()
        val flag = TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY
        val prior = System.setProperty(flag, "false")
        try {
            TrustedProjects.setProjectTrusted(source, false)
            val failure = runCatching { seedOnce(project, dest, dest, source) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty(), failure?.message?.contains("trust the source checkout") == true)
            assertFalse(dst.resolve(".scpk").exists())
        } finally {
            TrustedProjects.setProjectTrusted(source, true)
            if (prior == null) System.clearProperty(flag) else System.setProperty(flag, prior)
        }
        if (!java.lang.Boolean.getBoolean("scpk.withoutGit")) {
            val created = tmp.resolve("native")
            git("worktree", "add", "--detach", created.path)
            NativeCreation.exercise(project, source, created.toPath().toRealPath())
        }
        val query = ApplicationManager.getApplication().executeOnPooledThread(java.util.concurrent.Callable {
            val first = seedOnce(project, source, seedDestination(source, source, dest), source)
            val second = seedOnce(project, dest, dest, source)
            first to second
        })
        waitWithEventsDispatching("Seed external checkout", { query.isDone }, 20)
        assertTrue(query.get().first.startsWith("Reused"))
        assertTrue(query.get().second.startsWith("Existing"))
        assertFalse(dst.resolve(".scpk/intellij-linked").exists())
        assertTrue(dst.resolve(".scpk/out/app@jvm/classes/A.class").isFile)
        val copied = Links().apply { projects.add(Link().apply { externalProjectPath = source.toString() }) }
        project.service<Settings>().loadState(copied)
        assertTrue(project.service<Settings>().linkedProjectsSettings.isEmpty())
        assertEquals("original", src.resolve(".scpk/intellij-linked").readText())
    }
}
