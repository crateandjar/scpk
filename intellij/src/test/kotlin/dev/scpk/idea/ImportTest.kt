package dev.scpk.idea

import com.intellij.openapi.externalSystem.model.ProjectKeys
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
        val badVersion = runCatching { Snapshot.parse("""{"schemaVersion":2}""") }.exceptionOrNull()
        assertTrue(badVersion is IllegalArgumentException)
        val data = model.toProject(dir.toPath(), null)
        assertEquals(3, data.children.count { it.key == ProjectKeys.MODULE })
        assertEquals(4, model.variants.size)
        assertNotNull(ExternalSystemApiUtil.getManager(SYSTEM))
        assertNotNull(project.getService(Settings::class.java))
        assertFalse(dir.resolve(".idea").exists())
        synchronizeTempDirVfs(dir.toPath())
        val manager = ProjectDataManager.getInstance()
        assertTrue(manager.findService(ScalaData.KEY).isNotEmpty())
        val settings = project.service<Settings>()
        val workspace = project.service<Workspace>()
        workspace.executable = System.getProperty("scpk.bin")
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Waiting for import", {
            workspace.error != null || ModuleManager.getInstance(project).findModuleByName("app") != null
        }, 30)
        assertNotNull(workspace.error ?: "Resolver was not invoked", workspace.model)
        assertTrue(dir.resolve(".scpk/intellij-linked").exists())
        val app = ModuleManager.getInstance(project).findModuleByName("app")!!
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
        val manifest = dir.resolve("scpk-workspace.yaml")
        manifest.writeText(manifest.readText().replace("2.13.0", "2.12.0"))
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Waiting for catalog change", {
            ModuleRootManager.getInstance(app).orderEntries.filterIsInstance<LibraryOrderEntry>()
                .any { it.libraryName?.contains("cats-core_3:2.12.0") == true }
        }, 30)
        val source = dir.resolve("modules/util/src/main/scala/util/Greeting.scala")
        assertEquals("util@jvm-3", model.owningVariant(dir.toPath(), source.toPath()))
        val previous = workspace.model
        val valid = manifest.readText()
        manifest.writeText("modules: [")
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Waiting for invalid YAML", { workspace.error != null }, 30)
        assertSame(previous, workspace.model)
        manifest.writeText(valid)
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Waiting for recovery", { workspace.error == null }, 30)
        val runs = RunManager.getInstance(project)
        launch(project, dir.toPath(), listOf("package", "--assembly", "app@jvm-3"), save = true)
        val saved = requireNotNull(runs.selectedConfiguration)
        val config = saved.configuration as ScpkRun
        assertEquals("package --assembly app@jvm-3", config.arguments)
        assertTrue(config.beforeRunTasks.isEmpty())
        runs.removeConfiguration(saved)
        val panel = Browser(project, dir.toPath())
        Disposer.dispose(panel)
        settings.unlinkExternalProject(dir.path)
    }
}
