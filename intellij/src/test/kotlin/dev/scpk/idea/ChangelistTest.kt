package dev.scpk.idea

import com.intellij.openapi.components.service
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import java.io.File

class ChangelistTest : HeavyPlatformTestCase() {
    fun testPreviewAndRecheck() {
        val dir = createTempDir("scpk changes")
        File(System.getProperty("scpk.fixture")).copyRecursively(dir)
        dir.resolve("modules/app/src/test/scala").mkdirs()
        val root = dir.toPath()
        synchronizeTempDirVfs(root)
        val ws = project.service<Workspace>()
        val session = ws.dependencies
        ws.executable = System.getProperty("scpk.bin")
        ws.sync(root)
        waitWithEventsDispatching("Import workspace", { !ws.busy && !session.working }, 40)
        val model = ws.model ?: error(ws.error ?: "No model")
        assertNotNull(project.getService(Changelists::class.java))

        val suite = "modules/util/src/test/scala/util/GreetingSuite.scala"
        val edit = FileChange(suite, suite)
        val unknown = FileChange(null, "unknown.txt")
        var args: List<String>? = null
        var problem: String? = null
        fun preview(change: FileChange, confirm: Boolean = true, next: FileChange = change): TestSelection {
            args = null
            problem = null
            var shown: TestSelection? = null
            var reads = 0
            session.previewAffected(model, { listOf(if (reads++ == 0) change else next) },
                { shown = it; confirm }, { args = it }, { problem = it })
            waitWithEventsDispatching("Preview affected tests", { !session.working }, 40)
            return shown ?: error(problem ?: session.message)
        }

        val preview = preview(edit)
        assertEquals(listOf("test", "util@jvm-2.13", "util@jvm-3"), args)
        assertTrue(preview.describe(model, ws.executable).contains(" · not indexed"))
        preview(edit, confirm = false)
        assertNull(args)
        preview(edit, next = unknown)
        assertNull(args)
        assertTrue(problem.orEmpty().contains("Preview again"))
        val all = preview(unknown)
        assertTrue(all.fallback.isNotEmpty())
        assertEquals(listOf("test", "app@jvm-3", "util@jvm-2.13", "util@jvm-3"), args)
        val pins = dir.resolve("pins.yaml").readText()
        val same = preview(FileChange("pins.yaml", "pins.yaml", pins))
        assertTrue(same.arguments.isEmpty())
        assertNull(args)
    }
}
