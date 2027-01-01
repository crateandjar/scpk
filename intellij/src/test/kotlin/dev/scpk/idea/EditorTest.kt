package dev.scpk.idea

import com.google.gson.Gson
import com.intellij.openapi.components.service
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.testFramework.HeavyPlatformTestCase
import java.io.File

/** Editor-only operations must work without starting a process or resolving any artifacts. */
class EditorTest : HeavyPlatformTestCase() {
    fun testManifestReferencesAndCompletion() {
        val dir = createTempDir("scpk yaml")
        File(System.getProperty("scpk.fixture")).copyRecursively(dir)
        val root = dir.toPath()
        val app = root.resolve("modules/app/scpk.yaml")
        app.toFile().appendText("extends: [extra, missing]\n")
        dir.resolve("config").mkdir()
        dir.resolve("config/scpk.yaml").writeText("presets:\n  extra:\n    release: 17\n")
        val manifest = dir.resolve("scpk-workspace.yaml")
        manifest.writeText(manifest.readText().replace("include:\n",
            "include:\n  config/scpk.yaml: [presets.extra]\n  typo.yaml: [settings.other]\n"))
        dir.resolve("unrelated.yaml").writeText("extends: [missing]\n")
        synchronizeTempDirVfs(root)
        val model = Snapshot.parse("""{
            "schemaVersion":1, "root":${Gson().toJson(root.toString())},
            "cliVersion":"fixture","snapshot":"fixture","system":"linux-x86_64",
            "lockDigest":"fixture","sourceDirs":[],
            "manifests":["scpk-workspace.yaml","pins.yaml","config/scpk.yaml","modules/app/scpk.yaml","modules/util/scpk.yaml"],
            "moduleGlobs":["modules/*"], "edges":[], "libraries":{}, "sdks":{}, "warnings":[],
            "modules":[{"name":"app","dir":"modules/app"},{"name":"util","dir":"modules/util"}],
            "variants":[{"module":"app","id":"app@jvm-3"},{"module":"app","id":"app@js-3"}]
        }""")
        val workspace = project.service<Workspace>()
        workspace.executable = dir.resolve("never-run").path
        workspace.model = model
        val yaml = requireNotNull(yamlFile(project, app))
        val pins = requireNotNull(yamlFile(project, root.resolve("pins.yaml")))
        val unrelated = requireNotNull(yamlFile(project, root.resolve("unrelated.yaml")))
        assertEquals("module", schemaFor(yaml.virtualFile, project))
        assertEquals("workspace", schemaFor(pins.virtualFile, project))
        val included = requireNotNull(yamlFile(project, root.resolve("config/scpk.yaml")))
        assertEquals("workspace", schemaFor(included.virtualFile, project))
        val workspaceYaml = requireNotNull(yamlFile(project, manifest.toPath()))
        fun includeLink(path: String) = requireNotNull(linkAt(workspaceYaml.findElementAt(workspaceYaml.text.indexOf(path))!!))
        assertEquals(included, includeLink("config/scpk.yaml").target)
        val unresolved = includeLink("typo.yaml")
        assertEquals("typo.yaml", unresolved.anchor.text)
        assertNull(unresolved.target)
        assertNull(schemaFor(unrelated.virtualFile, project))
        assertNull(linkAt(unrelated.findElementAt(unrelated.text.indexOf("missing"))!!))
        val context = requireNotNull(contextFor(yaml.virtualFile, project))
        fun complete(prefix: String) = context.completions(app, prefix)
        assertEquals(listOf("jvm-3", "js-3"), complete("ide:\n  primary: "))
        assertEquals(listOf("release"), complete("use:\n  shared: ["))
        assertEquals(listOf("release"), complete("use:\n  shared:\n    - "))
        assertTrue("windows-aarch64" in complete("lock:\n  systems: ["))
        assertTrue("settings.base" in complete("include:\n  pins.yaml: ["))
        assertEquals(listOf("workspace:*"), complete("dependencies:\n  util: "))
        assertTrue("workspace:test" in complete("testDependencies:\n  util: "))
        assertTrue("catalog:scala213" in complete("scala: ["))
        fun link(token: String) = requireNotNull(linkAt(yaml.findElementAt(yaml.text.indexOf(token))!!))
        assertEquals(included, link("extra").target?.containingFile)
        assertNull(link("missing").target)
        assertEquals("settings group", link("shared").kind)
        val release = requireNotNull(link("release").target)
        assertEquals(pins, release.containingFile)
        assertEquals("release", settingDeclaration(project, app, "use.shared[0]")?.text)
        assertEquals("release", settingDeclaration(project, root.resolve("pins.yaml"), "settings.base.release")?.text)
        val pin = requireNotNull(link("catalog").target)
        assertEquals(pins, pin.containingFile)
        assertTrue(YamlDocumentation().generateDoc(pin, link("catalog").anchor)!!.contains("pins.yaml"))
        val usages = ReferencesSearch.search(pin, LocalSearchScope(yaml), true).findAll()
        assertTrue(usages.any { it.element.text == "catalog" && it.resolve() == pin })
    }
}
