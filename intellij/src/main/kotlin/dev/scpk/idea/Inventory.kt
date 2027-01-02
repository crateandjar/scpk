package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path

internal fun contract(json: String) = contract(JsonParser.parseString(json).asJsonObject)

internal fun contract(obj: JsonObject): JsonObject {
    require(obj["schemaVersion"]?.asInt == 1 && obj["ok"]?.asBoolean == true) {
        "Unsupported scpk dependency response. Check the CLI version."
    }
    return obj
}

data class Location(val file: String, val keys: List<String>) {
    override fun toString() = "$file  ›  " + keys.joinToString(" › ")
}

internal data class Consumer(val variant: String, val scope: String, val mavenModule: String,
                             val file: String, val path: List<String>, val classifier: String?, val type: String? = null)
internal data class Pin(val coord: String, val current: String?, val id: String?, val file: String,
                        val path: List<String>, val consumers: List<Consumer>) {
    val owner get() = Location(file, path + coord)
    val managed get() = id == null
    val bom get() = consumers.any { it.scope == "boms" }
    override fun toString() = "$coord  ·  ${current ?: "BOM"}  ·  $owner"
}

internal data class Artifact(val group: String, val artifact: String, val version: String, val classifier: String?,
                             val extension: String? = null) {
    val module get() = "$group:$artifact"
}
internal data class Projection(val variant: String, val scope: String, val system: String)
internal data class Context(val variant: String, val classpath: String, val systems: List<String>)
internal data class Occurrence(val artifact: String?, val children: List<Int>)
private data class GraphData(val contexts: List<Context>, val roots: List<Int>, val nodes: List<Occurrence>)
internal class Topology(val contexts: List<Context>, val roots: List<Int>, val nodes: List<Occurrence>) {
    val parents = run {
        val lists = List(nodes.size) { mutableListOf<Int>() }
        nodes.forEachIndexed { i, node -> node.children.forEach { lists[it].add(i) } }
        lists
    }
}

internal val classpaths = linkedMapOf("compile" to "compileClasspath", "runtime" to "runtimeClasspath",
    "test-compile" to "testCompileClasspath", "test-runtime" to "testRuntimeClasspath", "plugins" to "compilerPlugins")

internal class Inventory private constructor(
    val pins: List<Pin>, val status: String, val systems: List<String>,
    val artifacts: Map<String, Artifact>, private val variants: JsonObject,
    private val graphs: List<Topology>?, val warnings: List<String>
) {
    val byId = pins.mapNotNull { pin -> pin.id?.let { it to pin } }.toMap()
    val byModule = pins.flatMap { pin -> pin.consumers.map { it.mavenModule to pin } }.groupBy({ it.first }, { it.second })
    val byCoordinate = pins.groupBy { it.coord }
    val byArtifact = artifacts.values.groupBy { it.module }
    val variantsAvailable get() = variants.keySet()
    val hasGraphs get() = graphs != null
    val evidence get() = when {
        status != "current" -> "Lock $status · declarations only"
        graphs == null -> "Ordered classpaths only · install with --lock-graphs for paths"
        else -> "Locked paths · repeated occurrences retain their own children"
    }

    fun importsFor(member: Pin) = pins.filter { pin ->
        pin.bom && pin.consumers.any { bom -> member.consumers.any { it.variant == bom.variant } }
    }

    fun graph(p: Projection) = graphs?.firstOrNull { graph ->
        graph.contexts.any { it.variant == p.variant && it.classpath == p.scope && p.system in it.systems }
    }

    /** Decode order independently from topology. Even a current graph may omit native files. */
    fun ordered(p: Projection): List<String> {
        val cp = variants[p.variant]?.asJsonObject?.get(classpaths.getValue(p.scope)) ?: return emptyList()
        val entries = if (cp.isJsonArray) cp.asJsonArray else
            cp.asJsonObject["bySystem"].asJsonObject[p.system]?.asJsonArray ?: return emptyList()
        return entries.mapNotNull { item ->
            if (item.isJsonPrimitive) item.asString else {
                val obj = item.asJsonObject
                when {
                    obj.has("module") -> "workspace · " + obj["module"].asString +
                        if (obj["test"]?.asBoolean == true) " (tests)" else ""
                    obj["systems"].asJsonArray.any { it.asString == p.system } -> obj["artifact"].asString
                    else -> null
                }
            }
        }
    }

    companion object {
        fun parse(json: String): Inventory = parse(JsonParser.parseString(json).asJsonObject)

        fun parse(obj: JsonObject): Inventory {
            contract(obj)
            val gson = Gson()
            val res = obj["resolution"].asJsonObject
            val status = res["status"].asString
            require(status in setOf("current", "stale", "missing"))
            val graphs = res["graphs"]?.takeUnless { it.isJsonNull }?.asJsonArray?.map {
                gson.fromJson(it, GraphData::class.java).let { graph ->
                    require(graph.roots.all { id -> id in graph.nodes.indices } &&
                        graph.nodes.all { node -> node.children.all { id -> id in graph.nodes.indices } })
                    Topology(graph.contexts, graph.roots, graph.nodes)
                }
            }
            return Inventory(obj["dependencies"].asJsonArray.map { gson.fromJson(it, Pin::class.java) },
                status, res["systems"]?.asJsonArray?.toList().orEmpty().map { it.asString },
                res["artifacts"]?.asJsonObject?.entrySet().orEmpty().associate { it.key to gson.fromJson(it.value, Artifact::class.java) },
                res["variants"]?.asJsonObject ?: JsonObject(), graphs,
                obj["warnings"]?.asJsonArray?.toList().orEmpty().map { it.asString })
        }
    }
}

internal class WorkspaceGraph(model: Snapshot) {
    val targets = model.variants.associateBy { it.id }
    val modules = model.modules.associateBy { it.name }
    val outgoing = model.edges.groupBy { it.from }
    val incoming = model.edges.groupBy { it.to }

    fun affected(id: String): List<String> {
        val seen = linkedSetOf(id)
        val todo = ArrayDeque(listOf(id))
        while (todo.isNotEmpty()) {
            incoming[todo.removeFirst()].orEmpty().forEach { if (seen.add(it.from)) todo.add(it.from) }
        }
        return seen.filter { targets[it]?.hasTests == true }
    }

    fun declaration(edge: Edge): Location? {
        edge.declaration?.let { return it }
        // Older v1 snapshots contain only the resolved edge.
        val module = modules[targets[edge.from]?.module] ?: return null
        val sibling = targets[edge.to]?.module ?: return null
        val scope = when (edge.scope) {
            "compile" -> "dependencies"
            else -> edge.scope + "Dependencies"
        }
        return Location(Path.of(module.dir).resolve("scpk.yaml").normalize().toString(), listOf(scope, sibling))
    }
}
