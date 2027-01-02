package dev.scpk.idea

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class DependencyTest {
    @Test fun catalogReferencesRequireTheExactKeywordOrSeparator() {
        assertEquals("", catalogReferenceName("catalog"))
        assertEquals("", catalogReferenceName("catalog:"))
        assertEquals("default", catalogReferenceName("catalog:default"))
        assertEquals("legacy", catalogReferenceName(" catalog:legacy "))
        for (text in listOf("catalogue", "catalog-1", "1.0")) assertNull(catalogReferenceName(text))
    }

    private val linux = Projection("lib@jvm-3", "compile", "linux-x86_64")
    private val fixture = """{
        "ok":true, "schemaVersion":1,
        "dependencies":[
          {"id":"one","coord":"org::lib","current":"1.0","file":"pins.yaml","path":["catalog"],"consumers":[
              {"variant":"lib@jvm-3","scope":"dependencies","mavenModule":"org:lib_3","file":"lib/scpk.yaml","path":["dependencies"]},
              {"variant":"lib@jvm-2.13","scope":"dependencies","mavenModule":"org:lib_2.13","file":"lib/scpk.yaml","path":["dependencies"]}]},
          {"id":"two","coord":"org::lib","current":"1.1","file":"lib/scpk.yaml","path":["testDependencies"],"consumers":[]}
        ],
        "resolution":{"status":"current","systems":["linux-x86_64","macos-aarch64"],
          "variants":{"lib@jvm-3":{
              "compileClasspath":["a",{"artifact":"b","systems":["linux-x86_64"]},{"module":"core","test":true}],
              "runtimeClasspath":{"bySystem":{"linux-x86_64":["a","b"],"macos-aarch64":["b","a"]}},
              "testRuntimeClasspath":["a","c"]}},
          "artifacts":{"a":{"group":"org","artifact":"lib_3","version":"1.2"},
              "b":{"group":"org","artifact":"util","version":"2.0"},
              "c":{"group":"org","artifact":"util","version":"3.0"}},
          "graphs":[{"contexts":[{"variant":"lib@jvm-3","classpath":"compile","systems":["linux-x86_64"]}],
             "roots":[0,1],"nodes":[{"artifact":"a","children":[2]},{"artifact":"a","children":[]},
                {"artifact":null,"children":[3]},{"artifact":"b","children":[0]}]}]}
    }"""
    private val inventory = Inventory.parse(fixture)
    private val target = Target("lib@jvm-3", "lib", "jvm", "3.9.0", true, true, null, emptyList())

    @Test fun compareScopedRequestsAndOpaqueArtifactKeys() {
        val inventory = com.google.gson.JsonParser.parseString(fixture).asJsonObject
        val pins = inventory["dependencies"].asJsonArray
        val consumer = pins[0].asJsonObject["consumers"].asJsonArray[0].asJsonObject
        pins[1].asJsonObject["consumers"].asJsonArray.add(consumer)
        pins[1].asJsonObject["consumers"].asJsonArray.add(consumer.deepCopy().apply { addProperty("type", "aar") })
        inventory.add("workspaceDependencies", com.google.gson.JsonObject())
        val root = Path.of("/tmp")
        val json = """{"schemaVersion":1,"ok":true,"root":"/tmp","variant":"lib@jvm-3",
            "target":{"settings":{"id":"lib@jvm-3"},"overrides":{},"inventory":$inventory}}"""
        val side = CheckoutTarget.parse(TreeInfo(root, "main", null, false), root, "lib@jvm-3", json)
        assertEquals(mapOf("dependencies · org:lib_3" to "1.0, 1.1", "dependencies · org:lib_3 · type=aar" to "1.1"),
            side.settings.values)
        val ordered = WorktreeComparison(side, side).ordered("compile", linux.system)
        assertTrue(ordered.contains("1   org:lib_3:1.2"))
        assertTrue(ordered.contains("2   org:util:2.0"))
        assertTrue(ordered.contains("3   workspace · core (tests)"))
    }

    @Test fun contextAndOccurrenceIdentity() {
        val graph = inventory.graph(linux)!!
        assertEquals(listOf(3), graph.parents[0])
        assertTrue(graph.parents[1].isEmpty())
        assertNull(graph.nodes[2].artifact)
        assertEquals(listOf(0, 1), graph.roots)
        val mac = linux.copy(system = "macos-aarch64")
        assertNull(inventory.graph(mac))
        assertEquals(listOf("a", "workspace · core (tests)"), inventory.ordered(mac))
        assertEquals(listOf("b", "a"), inventory.ordered(mac.copy(scope = "runtime")))
        assertTrue(compareOrdered(inventory.ordered(linux.copy(scope = "runtime")),
            inventory.ordered(linux.copy(scope = "test-runtime"))).contains("+ 2   c"))
        val artifact = inventory.artifacts.getValue("a")
        assertEquals("1.2", artifact.version)
        assertEquals("lib@jvm-3", inventory.possibleRequests(artifact).single().variant)
        assertTrue(inventory.possibleRequests(artifact.copy(classifier = "tests")).isEmpty())
        assertEquals(2, inventory.byCoordinate.getValue("org::lib").size)
        val legacy = Inventory.parse(fixture.replace("\"graphs\"", "\"future\""))
        assertNull(legacy.graph(linux))
        assertTrue(legacy.ordered(linux).isNotEmpty())
        for (status in listOf("stale", "missing")) {
            val doc = fixture.substringBefore("\"resolution\"") + """"resolution":{"status":"$status"}}"""
            val data = Inventory.parse(doc)
            assertEquals(2, data.pins.size)
            assertNull(data.graph(linux))
            assertTrue(data.ordered(linux).isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { Inventory.parse(fixture.replace("Version\":1", "Version\":2")) }
    }

    private val crossBuild = Snapshot.parse("""{
          "schemaVersion":1,"root":"/tmp","cliVersion":"test","snapshot":"a","system":"macos-aarch64",
          "sourceDirs":[],"lockDigest":"a","moduleGlobs":[],"manifests":[],"warnings":[],"libraries":{},"sdks":{},
          "modules":[{"name":"lib","dir":"lib"},{"name":"app","dir":"app"}],
          "variants":[{"id":"lib@jvm-3","module":"lib","hasTests":true},{"id":"lib@jvm-2.13","module":"lib","hasTests":true},
              {"id":"app@jvm-3","module":"app","hasTests":true},{"id":"unrelated","hasTests":true}],
          "edges":[{"from":"app@jvm-3","to":"lib@jvm-3","scope":"test","targetTest":true},
            {"from":"lib@jvm-3","to":"app@jvm-3","scope":"test","targetTest":true,
                "declaration":{"file":"lib/scpk.yaml","keys":["variants","3","testDependencies","app"]}}]}""")

    @Test fun affectedTestsRespectVariantAndCycles() {
        val model = crossBuild
        val graph = WorkspaceGraph(model)
        assertEquals(listOf("lib@jvm-3", "app@jvm-3"), graph.affected(target.id))
        assertEquals(listOf("testDependencies", "lib"), graph.declaration(model.edges.first())?.keys)
        assertEquals(Location("lib/scpk.yaml", listOf("variants", "3", "testDependencies", "app")),
            graph.declaration(model.edges.last()))
    }

    @Test fun affectedTestsBelongToTheAppliedRepair() {
        val root = Path.of(crossBuild.root)
        val repair = AppliedRepair(root, "a", Change("one", "0.9", "1.0"), setOf(target.id, "gone"))
        assertTrue(repair.tests(crossBuild).isEmpty())
        val loaded = requireNotNull(repair.reloaded(root, crossBuild, inventory, "after"))
        assertEquals(listOf(target.id), loaded.tests(crossBuild))
        assertEquals(loaded, loaded.reloaded(root, crossBuild, inventory, "after"))
        assertNull(loaded.reloaded(root, crossBuild, inventory, "later"))
        assertNull(repair.reloaded(root.resolve("other"), crossBuild, inventory, "after"))
        assertNull(repair.reloaded(root, crossBuild.copy(lockDigest = "b"), inventory, "after"))
        val changed = Inventory.parse(fixture.replace("\"1.0\"", "\"1.5\""))
        assertNull(repair.reloaded(root, crossBuild, changed, "after"))
    }

    @Test fun localCoordinatesAndIncompleteValues() {
        val index = object : LocalIndex {
            override fun groups() = List(2000) { "org.example$it" }
            override fun artifacts(group: String) = listOf("java", "lib_3", "plugin_3.9.0")
            override fun versions(group: String, artifact: String) = listOf("1.0", "LATEST", "1.8")
        }
        fun complete(text: String, local: LocalIndex? = index) =
            suggestions(request("dependencies:\n  $text")!!, listOf(target), inventory, local).map { it.text }
        assertTrue("org:java" in complete("org:j"))
        assertTrue("org:::plugin" in complete("org:::p"))
        assertTrue("org::lib" in complete("org::l", null))
        assertTrue("1.8" in complete("org::lib: 1."))
        assertEquals(listOf("1.0", "1.1", "1.2"), complete("org::lib: ", null))
        assertTrue("LATEST" !in complete("org::lib: "))
        assertTrue(complete("org").size <= 150)
        assertEquals("org::lib", request("dependencies:\n  org::lib:\n    version: ")?.coordinate)
        assertNull(request("unrelated:\n  org:"))
        assertNull(request("dependencies:\n  # stale"))
    }

    @Test fun platformSuffixesAreIndivisibleAcrossTargets() {
        for ((platform, prefix) in listOf("js" to "sjs1", "native" to "native0.5")) {
            val artifact = "cats-core_${prefix}_3"
            val lock = Inventory.parse(fixture.replace("\"artifact\":\"lib_3\"", "\"artifact\":\"$artifact\""))
            val cross = target.copy(platform = platform, id = "lib@$platform-3")
            val index = object : LocalIndex {
                override fun groups() = listOf("org")
                override fun artifacts(group: String) = listOf(artifact)
                override fun versions(group: String, artifact: String) = emptyList<String>()
            }
            fun complete(text: String, targets: List<Target>, local: LocalIndex? = null) =
                suggestions(request("dependencies:\n  $text")!!, targets, if (local == null) lock else null, local)
                    .map { it.text }.filter { text != "org:" || "cats-core" in it }
            for (local in listOf(null, index)) {
                assertEquals(listOf("org:$artifact"), complete("org:", listOf(target), local))
                assertEquals(listOf("org:$artifact", "org::cats-core"), complete("org:", listOf(target, cross), local))
            }
            assertEquals(listOf("1.2"), complete("org:$artifact: ", listOf(target)))
            assertEquals(listOf("1.2"), complete("org::cats-core: ", listOf(target, cross)))
            assertTrue(complete("org::cats-core: ", listOf(target)).isEmpty())
        }
    }

    @Test fun guardedPreviewsAndBatchCleanup() {
        val one = Change("one", "1.0", "1.3")
        val two = Change("two", "1.1", "1.3")
        val preview = """{"ok":true,"schemaVersion":1,"dryRun":true,"changes":[{"id":"one","from":"1.0","to":"1.3"}]}"""
        assertTrue(previewOf(preview, listOf(one), inventory).description.contains("lib@jvm-2.13"))
        assertThrows(IllegalArgumentException::class.java) { previewOf(preview, listOf(two), inventory) }
        withPins(listOf(one), true) { assertEquals(listOf("update", "--id", "one", "--from", "1.0", "--to", "1.3", "--dry-run"), it) }
        var path: Path? = null
        assertThrows(IllegalStateException::class.java) {
            withPins(listOf(one, two), false) {
                path = Path.of(it[2])
                assertTrue(Files.readString(path).contains("\"id\":\"two\""))
                error("simulated failure")
            }
        }
        assertFalse(Files.exists(path))
        val report = Report.parse("""{"ok":true,"schemaVersion":1,"checked":1,"outdated":[
            {"id":"one","current":"1.0","compatible":null,"latest":"2","schemeSource":"unavailable"}]}""")
        assertTrue(report.offers.getValue("one").description.contains("unknown"))
    }
}
