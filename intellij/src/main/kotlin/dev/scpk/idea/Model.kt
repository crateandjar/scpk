package dev.scpk.idea

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.nio.file.Path

data class Target(
    val id: String, val module: String, val platform: String, val scala: String?,
    val primary: Boolean, val hasTests: Boolean, val mainClass: String?, val testDirs: List<String>,
    val hasBoms: Boolean? = null, val mainDirs: List<String>? = null
) {
    val scalaBinary: String? get() = scala?.let {
        if (it.startsWith("3.")) "3" else it.split('.').take(2).joinToString(".")
    }

    fun matchesSelector(selector: String): Boolean {
        if (selector == platform) return true
        val version = selector.removePrefix("$platform-")
        return version == scala || version == scalaBinary
    }

    override fun toString() = id + if (primary) "  ·  indexed" else ""
}

data class Edge(val from: String, val to: String, val scope: String, val targetTest: Boolean, val declaration: Location? = null)
data class Library(val binaries: List<String>, val sources: String?)
data class Sdk(val compiler: List<String>, val bridge: String?)
data class IdeModule(
    val name: String, val dir: String, val variant: String, val scala: String?, val release: String?,
    val scalac: List<String>, val javac: List<String>, val plugins: List<String>,
    val sources: List<String>, val resources: List<String>, val testSources: List<String>,
    val testResources: List<String>, val generated: List<String>, val excludes: List<String>,
    val classpaths: Map<String, List<com.google.gson.JsonElement>>,
    val ideOutputs: List<String>, val siblings: Map<String, String>, val libraries: Map<String, String>
)

data class Snapshot(
    val snapshot: String, val cliVersion: String, val root: String, val system: String,
    val javaHome: String?, val jdk: String?, val manifests: List<String>, val variants: List<Target>,
    val capabilities: List<String>?, val automaticIdeaXml: Boolean,
    val moduleGlobs: List<String>, val lockDigest: String, val sourceDirs: List<String>,
    val edges: List<Edge>, val modules: List<IdeModule>, val libraries: Map<String, Library>,
    val sdks: Map<String, Sdk>, val warnings: List<String>,
    val findings: List<Finding>? = null
) {
    fun path(base: Path, value: String): Path {
        val p = Path.of(value)
        return when {
            !p.isAbsolute -> base.resolve(p)
            p.startsWith(Path.of(root)) -> base.resolve(Path.of(root).relativize(p))
            else -> p
        }.normalize()
    }

    fun owningVariant(base: Path, file: Path): String? = modules.flatMap { module ->
        (module.sources + module.resources + module.testSources + module.testResources + module.dir)
            .map { path(base, it) to module.variant }
    }.filter { file.startsWith(it.first) }.maxByOrNull { it.first.nameCount }?.second

    companion object {
        fun parse(json: String): Snapshot {
            val obj = runCatching { JsonParser.parseString(json).asJsonObject }
                .getOrNull() ?: error("Invalid JSON from scpk ide model. Check the CLI path.")
            val version = obj.get("schemaVersion")?.asInt
            require(version == 1) { "Unsupported scpk ide model schema $version. Check the CLI and plugin versions." }
            require(listOf("snapshot", "cliVersion", "root", "modules", "variants", "moduleGlobs", "manifests", "lockDigest", "sourceDirs",
                "edges", "libraries", "sdks", "warnings", "system").all { obj.get(it)?.isJsonNull == false }) {
                "Incomplete scpk import. Select the matching CLI build."
            }
            val model = Gson().fromJson(obj, Snapshot::class.java)
            require(model.modules.isNotEmpty() && model.variants.isNotEmpty()) { "Empty scpk workspace" }
            return model
        }
    }
}

fun findRoot(start: Path): Path? {
    val ancestors = generateSequence(start) { it.parent }
    return ancestors.firstOrNull { it.resolve("scpk-workspace.yaml").toFile().isFile }
        ?: ancestors.firstOrNull { it.resolve("scpk.yaml").toFile().isFile }
}
