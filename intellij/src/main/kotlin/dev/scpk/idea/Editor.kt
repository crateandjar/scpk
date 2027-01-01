package dev.scpk.idea

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLScalar
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.patterns.PlatformPatterns
import com.intellij.util.ProcessingContext
import com.jetbrains.jsonSchema.extension.*
import java.nio.file.Path

internal fun schemaFor(file: VirtualFile): String? = when (file.name) {
    "scpk-workspace.yaml" -> "workspace"
    "scpk.yaml" -> {
        val dirs = generateSequence(file.parent) { it.parent }
        if (dirs.any { it.findChild("scpk-workspace.yaml") != null }) "module" else "single-module"
    }
    "config.yaml" -> if (file.parent?.name == "scpk" && file.parent?.parent?.name in
        listOf(".config", "Roaming", "Application Support")) "user-config" else null
    else -> null
}

class Schemas : JsonSchemaProviderFactory, DumbAware {
    override fun getProviders(project: Project) = listOf("workspace", "module", "single-module", "user-config").map { kind ->
        object : JsonSchemaFileProvider {
            override fun getName() = "scpk $kind"
            override fun getSchemaType() = SchemaType.embeddedSchema
            override fun getSchemaFile() = JsonSchemaProviderFactory.getResourceFile(Schemas::class.java, "/schema/$kind.json")
            override fun isAvailable(file: VirtualFile) = schemaFor(file) == kind
        }
    }
}

private class Declarations(val model: Snapshot, val base: Path, val project: Project) {
    private fun manifest(path: Path): YAMLFile? {
        val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return null
        return PsiManager.getInstance(project).findFile(file) as? YAMLFile
    }

    private val roots by lazy {
        model.manifests.map { model.path(base, it) }
            .filter { it.parent == base || it.fileName.toString() != "scpk.yaml" }
            .mapNotNull { manifest(it)?.documents?.firstOrNull()?.topLevelValue as? YAMLMapping }
    }

    fun keys(section: String) = roots.flatMap {
        (it.getKeyValueByKey(section)?.value as? YAMLMapping)?.keyValues.orEmpty()
    }.map { it.keyText }

    private fun lookup(vararg keys: String): PsiElement? = roots.firstNotNullOfOrNull { root ->
        var map = root
        for (name in keys.dropLast(1)) {
            map = map.getKeyValueByKey(name)?.value as? YAMLMapping ?: return@firstNotNullOfOrNull null
        }
        map.getKeyValueByKey(keys.last())?.key
    }

    fun declaration(element: PsiElement): PsiElement? {
        val kv = PsiTreeUtil.getParentOfType(element, YAMLKeyValue::class.java) ?: return null
        val parent = PsiTreeUtil.getParentOfType(kv, YAMLKeyValue::class.java)?.keyText
        val key = kv.keyText
        if (parent == "use") return lookup("settings", key)
        val scalar = PsiTreeUtil.getParentOfType(element, YAMLScalar::class.java, false)?.textValue ?: return null
        return when {
            key == "extends" -> lookup("presets", scalar)
            key == "bundles" -> lookup("bundles", scalar)
            scalar == "workspace:*" || scalar == "workspace:test" -> {
                val module = model.modules.find { it.name == key } ?: return null
                manifest(model.path(base, module.dir).resolve("scpk.yaml"))
            }
            scalar in setOf("catalog", "catalog:", "catalog:default") -> lookup("catalog", key)
            scalar.startsWith("catalog:") -> lookup("catalogs", scalar.substringAfter(':'), key)
            else -> null
        }
    }
}

private fun contextFor(file: VirtualFile, project: Project): Declarations? {
    if (!file.isInLocalFileSystem) return null
    val model = project.service<Workspace>().model ?: return null
    val base = project.service<Settings>().linkedProjectsSettings.firstOrNull()?.externalProjectPath ?: model.root
    val root = Path.of(base)
    if (model.manifests.none { model.path(root, it) == file.toNioPath() }) return null
    return Declarations(model, root, project)
}

class DeclarationsHandler : GotoDeclarationHandler, DumbAware {
    override fun getGotoDeclarationTargets(element: PsiElement?, offset: Int, editor: Editor): Array<PsiElement>? {
        val target = element?.let { findDeclaration(it) } ?: return null
        return arrayOf(target)
    }

    internal fun findDeclaration(element: PsiElement): PsiElement? {
        val file = element.containingFile as? YAMLFile ?: return null
        return contextFor(file.virtualFile ?: return null, element.project)?.declaration(element)
    }
}

class Suggestions : CompletionContributor(), DumbAware {
    init {
        extend(CompletionType.BASIC, PlatformPatterns.psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(p: CompletionParameters, context: ProcessingContext, results: CompletionResultSet) {
                val file = p.originalFile.virtualFile ?: return
                val declarations = contextFor(file, p.originalFile.project) ?: return
                val model = declarations.model
                val self = model.modules.find {
                    model.path(declarations.base, it.dir).resolve("scpk.yaml") == file.toNioPath()
                }
                val before = p.editor.document.immutableCharSequence.subSequence(0, p.offset).toString()
                val line = before.substringAfterLast('\n')
                val key = line.substringBefore(": ").trim()
                val parent = before.lineSequence().toList().dropLast(1).asReversed().firstOrNull {
                    it.isNotBlank() && it.indentWidth() < line.indentWidth() && it.trimEnd().endsWith(':')
                }?.trim()?.removeSuffix(":")
                val values = when {
                    key == "primary" && parent == "ide" -> model.variants.filter { it.module == self?.name }
                        .map { it.id.substringAfter('@').substringAfter('-') }
                    parent == "use" && ": " !in line -> declarations.keys("settings")
                    key == "extends" || parent == "extends" -> declarations.keys("presets")
                    key == "bundles" || parent == "bundles" -> declarations.keys("bundles")
                    parent in setOf("dependencies","testDependencies","providedDependencies","runtimeDependencies") -> {
                        if (": " !in line) model.modules.map { it.name }.filter { it != self?.name } + declarations.keys("catalog")
                        else if (model.variants.any { it.module == key }) {
                            if (parent == "testDependencies") listOf("workspace:*", "workspace:test") else listOf("workspace:*")
                        } else listOf("catalog", "bom") + declarations.keys("catalogs").map { "catalog:$it" }
                    }
                    else -> return
                }
                values.distinct().forEach { results.addElement(LookupElementBuilder.create(it).withTypeText("scpk")) }
            }
        })
    }
    private fun String.indentWidth() = indexOfFirst { !it.isWhitespace() }.let { if (it < 0) length else it }
}
