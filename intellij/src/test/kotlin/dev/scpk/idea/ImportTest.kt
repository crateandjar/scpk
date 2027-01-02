package dev.scpk.idea

import com.intellij.openapi.externalSystem.model.ProjectKeys
import com.intellij.openapi.externalSystem.model.project.ModuleData
import com.intellij.openapi.externalSystem.util.ExternalSystemApiUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.openapi.externalSystem.service.project.ProjectDataManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.LibraryOrderEntry
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import com.intellij.execution.RunManager
import java.io.File

class ImportTest : HeavyPlatformTestCase() {
    fun testModelAndRegistration() {
        val dir = createTempDir("scpk example")
        File(System.getProperty("scpk.fixture")).copyRecursively(dir)
        val process = ProcessBuilder(System.getProperty("scpk.bin"), "ide", "model", "--json")
            .directory(dir).redirectError(ProcessBuilder.Redirect.INHERIT)
        process.environment().remove("CI")
        val child = process.start()
        val json = child.inputStream.bufferedReader().readText()
        assertEquals(json.take(500), 0, child.waitFor())
        val model = Snapshot.parse(json)
        val watch = Inputs(dir.toPath(), model)
        assertTrue(watch.changed(dir.resolve("modules/app/src/main/scala-3").toPath(), true))
        val lock = watch.lock.toFile()
        assertFalse(watch.lockChanged())
        val original = lock.readBytes()
        val timestamp = lock.lastModified()
        lock.writeBytes(original.copyOf().also { it[0] = (it[0] + 1).toByte() })
        check(lock.setLastModified(timestamp))
        assertTrue(watch.lockChanged())
        lock.writeBytes(original)
        val badVersion = runCatching { Snapshot.parse("""{"schemaVersion":2}""") }.exceptionOrNull()
        assertTrue(badVersion is IllegalArgumentException)
        val data = model.toProject(dir.toPath(), null)
        val importedModules = data.children.filter { it.key == ProjectKeys.MODULE }
        assertEquals(2, importedModules.size)
        for (node in importedModules) {
            val directory = (node.data as ModuleData).moduleFileDirectoryPath
            assertEquals(dir.resolve(".idea/scpk-modules").canonicalFile, File(directory).canonicalFile)
        }
        assertEquals(3, model.variants.size)
        assertNotNull(ExternalSystemApiUtil.getManager(SYSTEM))
        assertNotNull(project.getService(Settings::class.java))
        assertFalse(dir.resolve(".idea").exists())
        val retained = dir.resolve(".idea/modules/app.iml")
        retained.parentFile.mkdirs()
        retained.writeText("<module><!-- retained XML --></module>")
        synchronizeTempDirVfs(dir.toPath())
        val manager = ProjectDataManager.getInstance()
        assertTrue(manager.findService(ScalaData.KEY).isNotEmpty())
        val settings = project.service<Settings>()
        val workspace = project.service<Workspace>()
        workspace.executable = System.getProperty("scpk.bin")
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Waiting for import", {
            workspace.error != null || (!workspace.busy && workspace.model != null && ModuleManager.getInstance(project).findModuleByName("app") != null)
        }, 30)
        assertNotNull(workspace.error ?: "Resolver was not invoked", workspace.model)
        assertTrue(dir.resolve(".scpk/intellij-linked").exists())
        val app = ModuleManager.getInstance(project).findModuleByName("app")!!
        assertTrue(model.sdks.getValue("3.9.0").bridge!!.contains("scala3-sbt-bridge"))
        assertTrue("-deprecation" in model.modules.first { it.name == "app" }.scalac)
        val alt = model.variants.first { !it.primary }
        val shared = dir.resolve("modules/util/src/main/scala/util/Greeting.scala").toPath()
        val runnable = model.actions(dir.toPath(), shared, "util.Example", null, true)
        assertTrue(runnable.any { it.target == alt.id && it.debug })
        assertEquals(listOf("compile", "--tests", "app@jvm-3"), model.buildArguments(listOf("app"), true))
        assertEquals(listOf("compile", "app@jvm-3"), model.buildArguments(listOf("app"), false))
        assertEquals(listOf("test", "util@jvm-2.13"), Task.TEST.arguments(model, alt))
        val configProcess = ProcessBuilder(workspace.executable, "config", "app@jvm-3", alt.id, "--json")
            .directory(dir).start()
        val settingsRows = configurations(configProcess.inputStream.bufferedReader().readText())
        assertEquals(0, configProcess.waitFor())
        val appSettings = settingsRows.first { it.id == "app@jvm-3" }
        assertEquals("17", appSettings.values["release"])
        assertEquals("pins.yaml", appSettings.sources.getValue("release").last().file)
        val entries = ModuleRootManager.getInstance(app).orderEntries
        assertTrue(entries.filterIsInstance<LibraryOrderEntry>().any { it.libraryName?.contains("cats-core") == true })
        assertTrue(entries.filterIsInstance<LibraryOrderEntry>().any { it.libraryName?.contains("scala-sdk") == true })
        assertTrue(ModuleRootManager.getInstance(app).dependencies.any { it.name == "util" })
        assertTrue(Schemas().getProviders(project).all { it.schemaFile != null })
        fun goTo(text: String): com.intellij.psi.PsiElement {
            val file = LocalFileSystem.getInstance().findFileByIoFile(dir.resolve("modules/app/scpk.yaml"))!!
            val yaml = PsiManager.getInstance(project).findFile(file)!!
            val element = yaml.findElementAt(yaml.text.indexOf(text))!!
            return requireNotNull(DeclarationsHandler().findDeclaration(element)) { "Cannot navigate from $text" }
        }
        assertEquals("org.scalameta::munit", goTo("catalog").text)
        assertEquals("util", goTo("workspace:*").containingFile.virtualFile.parent.name)
        assertEquals("pins.yaml", goTo("catalog").containingFile.name)
        val manifest = dir.resolve("pins.yaml")
        val vfs = LocalFileSystem.getInstance().findFileByIoFile(manifest)!!
        fun save(text: String) {
            com.intellij.openapi.application.ApplicationManager.getApplication().runWriteAction {
                com.intellij.openapi.vfs.VfsUtil.saveText(vfs, text)
            }
        }
        val started = System.nanoTime()
        save(manifest.readText().replace("2.13.0", "2.12.0"))
        waitWithEventsDispatching("Waiting for catalog change", {
            ModuleRootManager.getInstance(app).orderEntries.filterIsInstance<LibraryOrderEntry>()
                .any { it.libraryName?.contains("cats-core_3:2.12.0") == true }
        }, 30)
        println("Automatic catalog reload took ${(System.nanoTime() - started) / 1_000_000} ms")
        val source = dir.resolve("modules/util/src/main/scala/util/Greeting.scala")
        assertEquals("util@jvm-3", model.owningVariant(dir.toPath(), source.toPath()))
        waitWithEventsDispatching("Finish catalog reload", { !workspace.busy }, 30)
        val valid = manifest.readText()
        val previous = workspace.model
        save("modules: [")
        waitWithEventsDispatching("Waiting for invalid YAML", { workspace.error != null }, 30)
        assertSame(previous, workspace.model)
        save(valid)
        waitWithEventsDispatching("Waiting for recovery", { workspace.model !== previous && workspace.error == null }, 30)
        waitWithEventsDispatching("Finish reload", { !workspace.busy }, 30)
        val modules = LocalFileSystem.getInstance().findFileByIoFile(dir.resolve("modules"))!!
        val extra = com.intellij.openapi.application.ApplicationManager.getApplication().runWriteAction<com.intellij.openapi.vfs.VirtualFile> {
            val folder = modules.createChildDirectory(this, "extra")
            com.intellij.openapi.vfs.VfsUtil.saveText(folder.createChildData(this, "scpk.yaml"), "scala: none\n")
            folder
        }
        waitWithEventsDispatching("New module", {
            ModuleManager.getInstance(project).findModuleByName("extra") != null
        }, 30)
        com.intellij.openapi.application.ApplicationManager.getApplication().runWriteAction { extra.delete(this) }
        waitWithEventsDispatching("Removed module", {
            !workspace.busy && ModuleManager.getInstance(project).findModuleByName("extra") == null
        }, 30)
        val runs = RunManager.getInstance(project)
        launch(project, dir.toPath(), listOf("package", "--assembly", "app@jvm-3"), save = true)
        val saved = requireNotNull(runs.selectedConfiguration)
        val config = saved.configuration as ScpkRun
        assertEquals("package --assembly app@jvm-3", config.arguments)
        assertTrue(config.beforeRunTasks.isEmpty())
        runs.removeConfiguration(saved)
        val panel = Browser(project, dir.toPath())
        val session = workspace.dependencies
        waitWithEventsDispatching("Read dependencies", { !session.working }, 30)
        val inventory = requireNotNull(session.inventory) { session.message }
        val cats = inventory.byCoordinate.getValue("org.typelevel::cats-core").single()
        assertEquals("2.12.0", cats.current)
        assertTrue(inventory.byCoordinate.getValue("org.scalameta::munit").single().consumers.size >= 3)
        session.select(alt.id, true)
        val editor = GraphProvider().createEditor(project, session.graphFile)
        assertTrue(editor.component.isVisible)
        val tree = editor.preferredFocusedComponent as PathsTree
        assertTrue(tree.current?.id == alt.id)
        session.select("util@jvm-3", true)
        assertEquals("util@jvm-3", tree.current?.id)
        val plan = listOf(Change(requireNotNull(cats.id), "2.12.0", "2.13.0"))
        var inspected = false
        session.update(plan) { preview ->
            inspected = preview.description.contains("util@jvm-2.13")
            false
        }
        waitWithEventsDispatching("Preview shared pin", { !session.working }, 30)
        assertTrue(session.message, inspected)
        assertEquals(valid, manifest.readText())
        // An external edit during the confirmation dialog must invalidate the reviewed batch.
        val beforeStaleUpdate = requireNotNull(workspace.model)
        session.update(plan) {
            manifest.appendText("# changed outside IDEA\n")
            true
        }
        waitWithEventsDispatching("Reject stale update", { !session.working && !session.applying }, 30)
        assertTrue(session.message, session.message.contains("changed"))
        assertEquals(valid + "# changed outside IDEA\n", manifest.readText())
        manifest.writeText(valid)
        synchronizeTempDirVfs(dir.toPath())
        // Cleanup schedules a debounced reload. Both busy flags can be false before it starts.
        waitWithEventsDispatching("Ready after stale update", {
            !workspace.busy && workspace.error == null && workspace.model != null && workspace.model !== beforeStaleUpdate &&
                !session.working && !session.applying && session.inventory != null && session.inventory !== inventory
        }, 60)
        val previousModel = workspace.model
        session.update(plan) { true }
        waitWithEventsDispatching("Apply and reload", {
            !session.working && !workspace.busy && workspace.model !== previousModel && session.inventory != null
        }, 60)
        assertEquals("2.13.0", session.inventory!!.byId.getValue(cats.id).current)
        assertEquals("util@jvm-3", session.selected)
        assertEquals("util@jvm-3", tree.current?.id)
        assertTrue(manifest.readText().contains("2.13.0"))
        Disposer.dispose(editor)
        Disposer.dispose(panel)
        com.intellij.testFramework.IndexingTestUtil.waitUntilIndexesAreReady(project)
        val facade = com.intellij.psi.JavaPsiFacade.getInstance(project)
        val scope = com.intellij.psi.search.GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(app)
        assertNotNull("Sibling class", facade.findClass("util.Greeting", scope))
        assertNotNull("Library class", facade.findClass("cats.Functor", scope))
        assertEquals("<module><!-- retained XML --></module>", retained.readText())
        println("After reload, used heap in MiB = ${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576}")
        settings.unlinkExternalProject(dir.path)
    }
}
