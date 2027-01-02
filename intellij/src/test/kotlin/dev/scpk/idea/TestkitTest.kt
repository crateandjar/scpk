package dev.scpk.idea

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching

class TestkitTest : HeavyPlatformTestCase() {
    fun testReviewAndExtract() = exercise(false)
    fun testFailedConversionReloadsOriginalFiles() = exercise(true)

    private fun exercise(excludeDestination: Boolean) {
        val dir = createTempDir("scpk testkit")
        val root = dir.toPath()
        fun write(path: String, contents: String) = dir.resolve(path).apply {
            parentFile.mkdirs()
            writeText(contents)
        }
        val exclude = if (excludeDestination) ", '!modules/core-testkit'" else ""
        write("scpk-workspace.yaml", "modules: ['modules/*'$exclude]\ntoolchain:\n  scala: 3.9.0\n")
        write("modules/core/scpk.yaml", "testDependencies:\n  org.scalameta::munit: 1.2.1\n")
        write("modules/core/src/main/scala/Core.scala", "object Core")
        val helper = write("modules/core/src/test/scala/Helper.scala", "trait Helper { val token = 42 }\n")
        val suite = write("modules/core/src/test/scala/CoreSuite.scala", "class CoreSuite extends munit.FunSuite with Helper")
        val manifest = write("modules/app/scpk.yaml", "testDependencies:\n  core: workspace:test\n")
        write("modules/app/src/test/scala/AppSuite.scala", """
            class AppSuite extends munit.FunSuite with Helper {
              test("uses helper") { assertEquals(token, 42) }
            }
        """.trimIndent())
        synchronizeTempDirVfs(root)
        val ws = project.service<Workspace>()
        val session = ws.dependencies
        ws.executable = System.getProperty("scpk.bin")
        ws.sync(root)
        fun awaitSync(old: Snapshot? = null) {
            waitWithEventsDispatching("Reload workspace", { !ws.busy && !session.working && (ws.model !== old || ws.error != null) }, 40)
            assertNull(ws.error)
        }
        awaitSync()
        val model = ws.model!!
        val edge = model.edges.single { it.targetTest }
        session.select(edge.from)
        val editor = GraphEditor(project, session.graphFile)
        try {
            val tree = editor.preferredFocusedComponent as PathsTree
            assertNull(tree.current?.testEdge)
            tree.setSelectionRow(1)
            assertEquals(edge, tree.current?.testEdge)
        } finally {
            editor.dispose()
        }

        var shown = ""
        var problem = ""
        fun request(decide: () -> Boolean) {
            shown = ""
            problem = ""
            session.extractTestkit(edge, { shown = it.describe(); decide() }, { problem = it })
            waitWithEventsDispatching("Extract helpers", { !session.working && !session.applying }, 40)
        }
        val dest = dir.resolve("modules/core-testkit")
        val lock = dir.resolve("scpk-lock.yaml")
        val original = lock.readText()
        request { false }
        assertEquals("", problem)
        assertTrue(shown, shown.contains("modules/core-testkit/scpk.yaml"))
        assertTrue(shown.contains("Helper.scala → modules/core-testkit/src/main/scala/Helper.scala"))
        assertTrue(shown.contains("Keep in core\n  modules/core/src/test/scala/CoreSuite.scala"))
        assertTrue(shown.contains("modules/app/scpk.yaml  ›  testDependencies"))
        assertTrue(shown.contains("core: workspace:test → core-testkit: workspace:*"))
        assertTrue(helper.isFile && !dest.exists())
        assertEquals(original, lock.readText())

        if (!excludeDestination) {
            val file = LocalFileSystem.getInstance().findFileByIoFile(helper)!!
            val documents = FileDocumentManager.getInstance()
            val document = documents.getDocument(file)!!
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "// unsaved\n") }
            request { true }
            assertTrue(problem, problem.contains("Save all workspace files"))
            assertEquals("", shown)
            documents.reloadFromDisk(document)
            request { helper.appendText("// newer save\n"); true }
            assertTrue(problem, problem.contains("Preview changed"))
            assertTrue(helper.isFile && !dest.exists())
            awaitSync(model)
        }
        val before = ws.model!!
        request { true }
        awaitSync(before)
        assertTrue(suite.isFile)
        if (excludeDestination) {
            assertTrue(problem, problem.contains("unknown workspace module"))
            assertTrue(helper.isFile && !dest.exists())
            assertTrue(manifest.readText().contains("core: workspace:test"))
            assertEquals(original, lock.readText())
            assertTrue(edge in ws.model!!.edges)
        } else {
            assertEquals("", problem)
            assertFalse(helper.exists())
            assertTrue(dest.resolve("src/main/scala/Helper.scala").isFile)
            assertTrue(manifest.readText().contains("core-testkit: workspace:*"))
            assertTrue(ws.model!!.modules.any { it.name == "core-testkit" })
            assertTrue(ws.model!!.edges.none { it.targetTest })
        }
        project.service<Settings>().unlinkExternalProject(dir.path)
    }
}
