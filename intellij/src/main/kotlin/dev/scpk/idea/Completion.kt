package dev.scpk.idea

import com.intellij.openapi.progress.ProgressManager
import java.nio.file.Path

internal data class Suggestion(val text: String, val origin: String, val priority: Double)
internal data class Request(val prefix: String, val coordinate: String?, val scope: String)

internal interface LocalIndex {
    fun groups(): Collection<String>
    fun artifacts(group: String): Collection<String>
    fun versions(group: String, artifact: String): Collection<String>
}

private val sections = setOf("dependencies", "providedDependencies", "runtimeDependencies",
    "testDependencies", "compilerPlugins", "catalog", "boms")
private val coordinate = Regex("""[a-zA-Z0-9_.-]+:{1,3}[a-zA-Z0-9_.-]+""")
private val exact = Regex("""[A-Za-z0-9_.+-]+""")
private val dynamic = setOf("latest", "release", "latest.release", "latest.integration", "latest.stable")
private val separator = Regex(""":\s+""")
private val platformBinary = Regex("""_(?:sjs\d+|native\d+(?:\.\d+)*)_(?:3|2\.\d+)$""")

internal fun request(before: String): Request? {
    val lines = before.lines()
    val line = lines.last()
    val text = line.trimStart().trimStart('"', '\'')
    if (text.startsWith('#') || '#' in text || text.startsWith('-')) return null
    var indent = line.length - line.trimStart().length
    val ancestors = mutableListOf<String>()
    for (lineBefore in lines.dropLast(1).asReversed()) {
        val heading = lineBefore.trimStart()
        if (heading.isBlank() || heading.startsWith('#')) continue
        val width = lineBefore.length - heading.length
        if (width >= indent) continue
        val parent = heading.substringBefore(" #").trimEnd()
        if (!parent.endsWith(':')) return null
        ancestors.add(parent.dropLast(1).trim('"', '\''))
        if (width == 0 || ancestors.size == 3) break
        indent = width
    }
    val pair = separator.find(text)
    val key = pair?.let { text.substring(0, it.range.first).trim('"', '\'') }
    val nested = key == "version"
    val path = if (nested) ancestors.drop(1) else ancestors
    val section = path.firstOrNull() ?: return null
    if (section !in sections && path.getOrNull(1) !in setOf("catalogs", "bundles")) return null
    val coord = if (nested) ancestors.first() else key
    if (coord != null && !coordinate.matches(coord)) return null
    val prefix = if (pair == null) text else text.substring(pair.range.last + 1).trimStart('"', '\'')
    if (prefix.any { it.isWhitespace() }) return null
    return Request(prefix, coord, section)
}

private fun suffixes(targets: List<Target>) = buildMap {
    for (target in targets) {
        val full = target.scala ?: continue
        val binary = if (full.startsWith("3.")) "3" else full.split('.').take(2).joinToString(".")
        val platform = when (target.platform) { "js" -> "sjs1_"; "native" -> "native0.5_"; else -> "" }
        put("_$platform$binary", "::")
        put("_$full", ":::")
    }
}

internal fun suggestions(
    request: Request, targets: List<Target>, inventory: Inventory?, index: LocalIndex?,
    catalog: Map<String, String> = emptyMap()
): List<Suggestion> {
    val result = linkedMapOf<String, Suggestion>()
    val suffixes = suffixes(targets)
    val prefix = request.prefix
    val key = request.coordinate
    fun add(value: String, source: String, rank: Double) {
        if (key != null && (!exact.matches(value) || value.lowercase() in dynamic || value.endsWith('+') || ".x" in value)) return
        if (value.startsWith(prefix, true) && result.size < 150)
            result.putIfAbsent(value, Suggestion(value, source, rank))
    }
    fun module(value: String, source: String, rank: Double) {
        if (!coordinate.matches(value)) return
        add(value, source, rank)
        val name = value.substringAfter(':')
        // Recognize the entire platform suffix before checking the selected targets.
        // A JVM-only consumer must not interpret a JS sibling's _sjs1_3 as just _3.
        val suffix = platformBinary.find(name)?.value ?: suffixes.keys.firstOrNull { name.endsWith(it) } ?: return
        val sep = suffixes[suffix] ?: return
        if (name.length > suffix.length)
            add(value.substringBefore(':') + sep + name.removeSuffix(suffix), "$source · $name", rank)
    }
    if (key == null) {
        inventory?.byCoordinate?.forEach { (coord, pins) ->
            if (result.size < 150 && coord.startsWith(prefix, true)) add(coord, "Workspace · " +
                pins.flatMap { it.consumers }.map { it.mavenModule }.distinct().joinToString(), 100.0)
        }
        catalog.keys.forEach { add(it, "Catalog", 95.0) }
        inventory?.byArtifact?.keys?.asSequence()?.takeWhile { result.size < 150 }?.forEach {
            ProgressManager.checkCanceled()
            module(it, "Lock", 80.0)
        }
    } else {
        catalog[key]?.let { add(it, "Catalog", 95.0) }
        inventory?.byCoordinate?.get(key)?.forEach { pin -> pin.current?.let { add(it, "Workspace", 100.0) } }
    }
    val concrete = if (key == null) emptyList() else {
        val sep = ":".repeat(key.count { it == ':' })
        val base = key.replace(sep, ":")
        if (sep == ":") listOf(base) else suffixes.filterValues { it == sep }.keys.map { base + it }
    }
    concrete.forEach { name -> inventory?.byArtifact?.get(name)?.forEach { add(it.version, "Lock · $name", 80.0) } }
    if (index != null && result.size < 150) {
        // Only inspect an existing local GAV index. Never schedule an index refresh or remote search.
        if (key != null) {
            concrete.forEach { name ->
                index.versions(name.substringBefore(':'), name.substringAfter(':')).asSequence()
                    .onEach { ProgressManager.checkCanceled() }.filter { it.startsWith(prefix, true) }
                    .take(200).forEach { add(it, "Maven · $name", 5.0) }
            }
        } else if (prefix.length >= 2) {
            if (':' in prefix) {
                val group = prefix.substringBefore(':')
                val start = prefix.substringAfterLast(':')
                index.artifacts(group).asSequence().onEach { ProgressManager.checkCanceled() }
                    .filter { it.startsWith(start, true) }.take(200).forEach { module("$group:$it", "Maven", 5.0) }
            } else index.groups().asSequence().onEach { ProgressManager.checkCanceled() }
                .filter { it.startsWith(prefix, true) }.take(80).forEach { add("$it:", "Maven group", 5.0) }
        }
    }
    return result.values.toList()
}

internal fun Declarations.dependencySuggestions(file: Path, context: Request, index: LocalIndex?): List<Suggestion> {
    val module = model.modules.firstOrNull { model.path(base, it.dir).resolve("scpk.yaml") == file }
    val targets = model.variants.filter { module == null || it.module == module.name }
    return suggestions(context, targets, project.getServiceIfCreated(Workspace::class.java)?.dependencies?.inventory,
        index, catalogPins())
}
