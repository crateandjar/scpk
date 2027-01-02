package dev.scpk.idea

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import java.io.File

class MissingDependencyTest : HeavyPlatformTestCase() {
    fun testFindPreviewAndInstall() {
        val dir = createTempDir("scpk import fix")
        val root = dir.toPath()
        File(System.getProperty("scpk.fixture")).copyRecursively(dir)
        val manifest = dir.resolve("modules/app/scpk.yaml")
        val original = "scalacOptions: [-deprecation]\n"
        manifest.writeText(original)
        fun source(path: String, text: String) = dir.resolve("modules/$path").apply {
            parentFile.mkdirs()
            writeText(text)
        }
        for (module in listOf("first", "second")) {
            source("$module/scpk.yaml", "scala: none\n")
            source("$module/src/main/java/example/Widget.java", "package example; public class Widget {}")
        }
        source("dependent/scpk.yaml", "dependencies:\n  app: workspace:*\n")
        source("dependent/src/main/scala/Cycle.scala", "package example\nclass Cycle")
        val java = source("app/src/main/java/Use.java", "import example.Widget;\nimport example.Cycle;\nimport example.*;\nclass Use {}")
        val scala = source("app/src/test/scala/Spec.scala", "import munit.FunSuite\nimport munit.*\nimport scala.concurrent.Future\nclass Spec")
        synchronizeTempDirVfs(root)
        val ws = project.service<Workspace>()
        val session = ws.dependencies
        ws.executable = System.getProperty("scpk.bin")
        ws.sync(root)
        waitWithEventsDispatching("Import workspace", { !ws.busy && !session.working }, 40)
        com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
        val model = ws.model ?: error(ws.error ?: "No model")
        val data = session.inventory ?: error(session.message)
        fun file(f: File) = LocalFileSystem.getInstance().findFileByIoFile(f)!!
        fun unresolved(f: File, token: String): String? {
            val psi = PsiManager.getInstance(project).findFile(file(f))!!
            return unresolvedImport(psi.findElementAt(psi.text.indexOf(token))!!)
        }
        assertNull(unresolved(java, "*"))
        assertNull(unresolved(scala, "*"))
        assertNull(unresolved(scala, "Future"))
        assertEquals("example.Widget", unresolved(java, "Widget"))
        assertEquals("munit.FunSuite", unresolved(scala, "FunSuite"))
        val factory = com.intellij.openapi.editor.EditorFactory.getInstance()
        val editor = factory.createEditor(FileDocumentManager.getInstance().getDocument(file(scala))!!, project)
        try {
            editor.caretModel.moveToOffset(scala.readText().indexOf('\n'))
            assertTrue(AddMissingDependency().isAvailable(project, editor, PsiManager.getInstance(project).findFile(file(scala))))
        } finally {
            factory.releaseEditor(editor)
        }
        val main = model.importSite(root, java.toPath(), "example.Widget")!!
        val test = model.importSite(root, scala.toPath(), "munit.FunSuite")!!
        val choices = model.providers(project, root, data, main)
        assertEquals(setOf("first", "second"), choices.options.map { it.coord }.toSet())
        assertTrue(choices.options.all { it.spec == "workspace:*" && "--test" !in it.args(main) })
        val unavailable = model.providers(root, data, main, null, emptyList())
        assertTrue(unavailable.note.contains("unavailable"))
        assertTrue(unavailable.options.isEmpty())
        assertNull(project.getService(LocalIndex::class.java))
        val nested = test.copy(name = "org.junit.Test.None")
        assertEquals("junit:junit:4.13.2", model.providers(project, root, data, nested).options.single().key)
        val helper = root.resolve("modules/first/src/test/java/Helper.java")
        val edge = Edge(test.target.id, "first@jvm", "test", false)
        fun helperOptions(edge: Edge) = model.copy(edges = listOf(edge))
            .providers(root, data, test.copy(name = "example.Helper"), listOf(helper), emptyList()).options
        assertEquals("workspace:test", helperOptions(edge).single().spec)
        assertTrue(helperOptions(edge.copy(targetTest = true)).isEmpty())
        val module = test.copy(name = "munit.internal.io.PlatformIO.Files")
        assertEquals("org.scalameta:munit_3:1.2.1", model.providers(project, root, data, module).options.single().key)
        assertTrue(model.providers(project, root, data, module.copy(scala = false)).options.isEmpty())
        val candidate = model.providers(project, root, data, test).options.single()
        assertEquals("org.scalameta:munit_3:1.2.1", candidate.key)
        assertEquals(listOf("add", "-F", "app", "--test", "org.scalameta::munit:catalog"), candidate.args(test))
        val cross = model.importSite(root, root.resolve("modules/util/src/test/scala/Spec.scala"), "example.Widget")!!
        assertEquals("jvm-3", cross.selector)
        assertTrue("--variant" in choices.options.first().args(cross))

        var preview = ""
        var problem = ""
        fun request(site: ImportSite, allow: Boolean, stale: Boolean = false) {
            var active = true
            preview = ""
            problem = ""
            session.suggest(site, { active }, { it.options.first() }, {
                preview = it
                if (stale) active = false
                allow
            }, { problem = it })
            waitWithEventsDispatching("Preview or apply", { !session.working && !session.applying }, 40)
        }
        request(main, false)
        assertEquals("", problem)
        assertTrue(preview.contains("workspace:*"))
        assertEquals(original, manifest.readText())
        request(main, true, stale = true)
        assertTrue(problem, problem.contains("changed"))
        assertEquals(original, manifest.readText())
        val document = FileDocumentManager.getInstance().getDocument(file(manifest))!!
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "# unsaved\n") }
        request(test, true)
        assertTrue(problem, problem.contains("Save build files"))
        assertEquals("", preview)
        assertEquals(original, manifest.readText())
        FileDocumentManager.getInstance().reloadFromDisk(document)

        request(test, true)
        assertEquals("", problem)
        assertTrue(preview, preview.contains("app@jvm-3 · testDependencies"))
        assertTrue(preview.contains("org.scalameta::munit:catalog"))
        assertTrue(manifest.readText().contains("org.scalameta::munit: catalog"))
        waitWithEventsDispatching("Reload after add", { ws.model !== model && !ws.busy && !session.working }, 40)
        assertNull(ws.error)
        com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
        assertNull(unresolved(scala, "FunSuite"))
        assertTrue(ws.model!!.providers(project, root, session.inventory!!, test).options.isEmpty())

        // A dry run can plan this edit, but scpk rejects the cycle on installation.
        val installed = manifest.readText()
        val before = ws.model
        request(main.copy(name = "example.Cycle"), true)
        assertTrue(problem, problem.contains("dependency cycle"))
        assertEquals(installed, manifest.readText())
        waitWithEventsDispatching("Refresh after rollback", { ws.model !== before && !ws.busy && !session.working }, 40)
        assertNull(ws.error)
        project.service<Settings>().unlinkExternalProject(dir.path)
    }
}
