package dev.scpk.idea

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.ProcessingContext
import com.jetbrains.jsonSchema.extension.*
import org.jetbrains.yaml.psi.*
import java.nio.file.Path

private fun userConfigPath(): Path? {
    fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    val home = Path.of(System.getProperty("user.home"))
    return runCatching {
        env("SCPK_CONFIG") ?: when {
            SystemInfo.isWindows -> env("APPDATA")
            SystemInfo.isMac -> home.resolve("Library/Application Support")
            else -> env("XDG_CONFIG_HOME")?.takeIf { it.isAbsolute } ?: home.resolve(".config")
        }?.resolve("scpk/config.yaml")
    }.getOrNull()?.normalize()
}

private val userConfig by lazy { userConfigPath() }

internal fun schemaFor(file: VirtualFile, project: Project? = null): String? {
    if (!file.isInLocalFileSystem) return null
    if (userConfig == file.toNioPath()) return "user-config"
    return when (file.name) {
        "scpk-workspace.yaml" -> "workspace"
        "scpk.yaml" -> {
            if (project != null && !project.isDefault) {
                val context = contextFor(file, project)
                if (context != null && file.toNioPath() in context.includes) return "workspace"
            }
            val dirs = generateSequence(file.parent) { it.parent }
            if (dirs.any { it.findChild("scpk-workspace.yaml") != null }) "module" else "single-module"
        }
        else -> if (project != null && !project.isDefault && contextFor(file, project) != null) "workspace" else null
    }
}

class Schemas : JsonSchemaProviderFactory, DumbAware {
    override fun getProviders(project: Project) = listOf("workspace", "module", "single-module", "user-config").map { kind ->
        object : JsonSchemaFileProvider {
            override fun getName() = "scpk $kind"
            override fun getSchemaType() = SchemaType.embeddedSchema
            override fun getSchemaFile() = JsonSchemaProviderFactory.getResourceFile(Schemas::class.java, "/schema/$kind.json")
            override fun isAvailable(file: VirtualFile) = schemaFor(file, project) == kind
        }
    }
}

private val dependencies = setOf("dependencies", "testDependencies", "providedDependencies", "runtimeDependencies")
private val systems = listOf("linux-aarch64", "linux-x86_64", "macos-aarch64", "macos-x86_64", "windows-aarch64", "windows-x86_64")
private val platforms = listOf("jvm", "js", "native")

internal fun catalogReferenceName(value: String): String? {
    val text = value.trim()
    return when {
        text == "catalog" -> ""
        text.startsWith("catalog:") -> text.substringAfter(':').trim()
        else -> null
    }
}

internal class Declarations(val model: Snapshot, val base: Path, val project: Project) {
    val paths by lazy { model.manifests.map { model.path(base, it) } }
    private val rootManifest by lazy {
        base.resolve("scpk-workspace.yaml").takeIf { it in paths } ?: base.resolve("scpk.yaml")
    }
    // A delegated file may itself be named scpk.yaml outside the module directories.
    val includes by lazy {
        val modules = model.modules.mapTo(hashSetOf()) { model.path(base, it.dir).resolve("scpk.yaml") }
        paths.filter { it != rootManifest && it !in modules }
    }
    private val roots by lazy {
        (listOf(rootManifest) + includes).mapNotNull { yamlFile(project, it)?.rootMapping() }
    }

    private fun groups(section: String) =
        roots.mapNotNull { it.getKeyValueByKey(section)?.value as? YAMLMapping }

    private fun keys(section: String) = groups(section).flatMap { group -> group.keyValues.map { it.keyText } }

    private fun lookup(section: String, key: String): YAMLKeyValue? =
        groups(section).firstNotNullOfOrNull { it.getKeyValueByKey(key) }

    private fun catalog(name: String, key: String): YAMLKeyValue? =
        if (name == "default" || name.isEmpty()) lookup("catalog", key)
        else (lookup("catalogs", name)?.value as? YAMLMapping)?.getKeyValueByKey(key)

    /** Follow inherited setting groups, even while an edit temporarily introduces a cycle. */
    private fun setting(group: String, name: String, seen: MutableSet<String> = mutableSetOf()): YAMLKeyValue? {
        if (!seen.add(group)) return null
        val map = lookup("settings", group)?.value as? YAMLMapping ?: return null
        map.getKeyValueByKey(name)?.let { return it }
        val use = map.getKeyValueByKey("use")?.value as? YAMLMapping ?: return null
        return use.keyValues.firstNotNullOfOrNull { parent ->
            if (name in parent.selectedSettings()) setting(parent.keyText, name, seen) else null
        }
    }

    private fun YAMLKeyValue.selectedSettings() =
        (value as? YAMLSequence)?.items.orEmpty().mapNotNull { (it.value as? YAMLScalar)?.textValue }

    private fun includedFile(key: String): YAMLFile? {
        val relative = key.removePrefix("./")
        val path = includes.find { base.relativize(it).joinToString("/") == relative } ?: return null
        return yamlFile(project, path)
    }

    internal fun reference(entry: YAMLKeyValue, value: YAMLScalar?): YamlLink? {
        val parent = PsiTreeUtil.getParentOfType(entry, YAMLKeyValue::class.java)
        val key = entry.keyText
        if (value == null) {
            val anchor = entry.key ?: return null
            if (parent?.keyText == "use") return YamlLink(anchor, "settings group", lookup("settings", key))
            if (parent?.keyText == "include") {
                return YamlLink(anchor, "included manifest", includedFile(key))
            }
            return null
        }
        val text = value.textValue
        if (text.isBlank()) return null
        val catalogName = catalogReferenceName(text)
        return when {
            parent?.keyText == "include" -> {
                val map = includedFile(key)?.rootMapping() ?: return null
                val section = map.getKeyValueByKey(text.substringBefore('.'))
                val target = if ('.' in text) (section?.value as? YAMLMapping)?.getKeyValueByKey(text.substringAfter('.')) else section
                YamlLink(value, "delegated setting in $key", target)
            }
            parent?.keyText == "use" -> YamlLink(value, "setting in $key", setting(key, text))
            key == "extends" -> YamlLink(value, "preset", lookup("presets", text))
            key == "bundles" && parent?.keyText in dependencies -> YamlLink(value, "bundle", lookup("bundles", text))
            (text == "workspace:*" || text == "workspace:test") && parent?.keyText in dependencies -> {
                val module = model.modules.find { it.name == key }
                YamlLink(value, "workspace module $key", module?.let { yamlFile(project, model.path(base, it.dir).resolve("scpk.yaml")) })
            }
            catalogName != null -> {
                val coordinate = if (key == "version") parent?.keyText ?: return null else key
                if (coordinate != "scala" && ':' !in coordinate) return null
                YamlLink(value, "catalog pin for $coordinate", catalog(catalogName, coordinate))
            }
            else -> null
        }
    }

    private fun availableSettings(group: String): List<String> {
        val map = lookup("settings", group)?.value as? YAMLMapping ?: return emptyList()
        return map.keyValues.flatMap { entry ->
            if (entry.keyText == "use") (entry.value as? YAMLMapping)?.keyValues.orEmpty().flatMap { it.selectedSettings() }
            else listOf(entry.keyText)
        }
    }

    fun completions(file: Path, before: String): List<String> {
        val self = model.modules.find { model.path(base, it.dir).resolve("scpk.yaml") == file }
        val line = before.substringAfterLast('\n')
        val key = line.substringBefore(": ").trim().trim('"', '\'')
        // Work from the unfinished line because the PSI may still contain a parse error.
        var indent = line.indentWidth()
        val ancestors = mutableListOf<String>()
        for (previous in before.lineSequence().toList().dropLast(1).asReversed()) {
            if (previous.isBlank() || previous.trimStart().startsWith('#') || previous.indentWidth() >= indent) continue
            indent = previous.indentWidth()
            val heading = previous.substringBefore(" #").trim()
            if (!heading.endsWith(':')) break
            ancestors.add(heading.dropLast(1).trim('"', '\''))
            if (indent == 0 || ancestors.size == 3) break
        }
        val parent = ancestors.firstOrNull()
        return when {
            key == "primary" && parent == "ide" ->
                model.variants.filter { it.module == self?.name }.map { it.id.substringAfter('@') }
            key == "platforms" || parent == "platforms" -> platforms
            key == "systems" || parent == "systems" || parent == "natives" -> systems
            parent == "include" && ": " in line -> {
                val map = includedFile(key)?.rootMapping() ?: return emptyList()
                map.keyValues.flatMap { entry ->
                    val name = entry.keyText
                    if (name in setOf("catalogs", "settings", "presets", "bundles", "tasks", "pipelines"))
                        listOf(name) + (entry.value as? YAMLMapping)?.keyValues.orEmpty().map { "$name.${it.keyText}" }
                    else listOf(name)
                }
            }
            parent == "use" && ": " !in line -> keys("settings")
            parent == "use" -> availableSettings(key)
            ancestors.getOrNull(1) == "use" -> availableSettings(ancestors.first())
            key == "extends" || parent == "extends" -> keys("presets")
            key == "bundles" || parent == "bundles" -> keys("bundles")
            parent in dependencies -> when {
                ": " !in line -> model.modules.map { it.name }.filter { it != self?.name } + keys("catalog").filter { ':' in it }
                model.modules.any { it.name == key } -> if (parent == "testDependencies")
                    listOf("workspace:*", "workspace:test") else listOf("workspace:*")
                else -> {
                    val selector = if (ancestors.getOrNull(2) == "variants") ancestors[1] else null
                    catalogValues(key) + if (hasBoms(self?.name, selector)) listOf("bom") else emptyList()
                }
            }
            key == "scala" || parent == "scala" -> catalogValues("scala")
            else -> emptyList()
        }
    }

    private fun hasBoms(module: String?, selector: String?): Boolean {
        val targets = model.variants.filter {
            it.module == module && (selector == null || it.matchesSelector(selector))
        }
        // Older snapshots lack hasBoms. Only trust imports consumed by the same variant.
        val pins = project.getServiceIfCreated(Workspace::class.java)?.dependencies?.inventory?.pins.orEmpty()
        return targets.isNotEmpty() && targets.all { target ->
            target.hasBoms ?: pins.any { pin ->
                pin.consumers.any { it.scope == "boms" && it.variant == target.id }
            }
        }
    }

    internal fun catalogEntries(): List<CatalogEntry> = buildList {
        fun collect(map: YAMLMapping, spec: String) {
            for (item in map.keyValues) {
                val version = (item.value as? YAMLScalar)?.textValue ?: continue
                if (':' in item.keyText) add(CatalogEntry(item.keyText, version, spec))
            }
        }
        groups("catalog").forEach { collect(it, "catalog") }
        groups("catalogs").flatMap { it.keyValues }.forEach { entry ->
            (entry.value as? YAMLMapping)?.let { collect(it, "catalog:${entry.keyText}") }
        }
    }

    internal fun catalogPins() = catalogEntries().groupBy({ it.coord }, { it.version })
        .mapValues { it.value.toSet() }

    private fun catalogValues(key: String) = buildList {
        if (lookup("catalog", key) != null) add("catalog")
        keys("catalogs").filter { catalog(it, key) != null }.forEach { add("catalog:$it") }
    }

    private fun String.indentWidth() = indexOfFirst { !it.isWhitespace() }.let { if (it < 0) length else it }
}

internal fun contextFor(file: VirtualFile, project: Project): Declarations? {
    if (!file.isInLocalFileSystem || project.isDisposed) return null
    val model = project.getServiceIfCreated(Workspace::class.java)?.model ?: return null
    val base = project.service<Settings>().linkedProjectsSettings.singleOrNull()?.externalProjectPath ?: model.root
    val root = Path.of(base)
    if (model.manifests.none { it.substringAfterLast('/').substringAfterLast('\\') == file.name && model.path(root, it) == file.toNioPath() }) return null
    return Declarations(model, root, project)
}

class DeclarationsHandler : GotoDeclarationHandler, DumbAware {
    override fun getGotoDeclarationTargets(element: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val target = element?.let { findDeclaration(it) } ?: return null
        return arrayOf(target)
    }

    internal fun findDeclaration(element: PsiElement): PsiElement? {
        val target = linkAt(element)?.target ?: return null
        return (target as? YAMLKeyValue)?.key ?: target
    }
}

class Suggestions : CompletionContributor(), DumbAware {
    init {
        extend(CompletionType.BASIC, PlatformPatterns.psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(p: CompletionParameters, context: ProcessingContext, results: CompletionResultSet) {
                val file = p.originalFile.virtualFile ?: return
                val declarations = contextFor(file, p.originalFile.project) ?: return
                val before = p.editor.document.immutableCharSequence.subSequence(0, p.offset).toString()
                val req = request(before)
                val output = req?.let { results.withPrefixMatcher(it.prefix) } ?: results
                val seen = mutableSetOf<String>()
                fun emit(s: Suggestion) {
                    if (seen.add(s.text)) output.addElement(PrioritizedLookupElement.withPriority(
                        LookupElementBuilder.create(s.text).withTypeText(s.origin), s.priority))
                }
                declarations.completions(file.toNioPath(), before).forEach {
                    if (req == null || req.coordinate != null || ':' !in it) emit(Suggestion(it, "scpk", 110.0))
                }
                if (req != null) {
                    val project = p.originalFile.project
                    val index = if (com.intellij.openapi.project.DumbService.isDumb(project) ||
                        !com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)) null
                        else project.getService(LocalIndex::class.java)
                    try {
                        declarations.dependencySuggestions(file.toNioPath(), req, index).forEach(::emit)
                    } catch (e: com.intellij.openapi.progress.ProcessCanceledException) {
                        throw e
                    } catch (_: RuntimeException) {
                        declarations.dependencySuggestions(file.toNioPath(), req, null).forEach(::emit)
                    }
                }
            }
        })
    }
}
