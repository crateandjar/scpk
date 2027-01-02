package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.psi.search.FilenameIndex
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.execution.ParametersListUtil
import org.jetbrains.plugins.scala.lang.psi.api.toplevel.imports.ScImportExpr
import java.nio.file.Path
import javax.swing.JOptionPane

internal data class CatalogEntry(val coord: String, val version: String, val spec: String)

internal data class ImportSite(val name: String, val target: Target, val test: Boolean, val selector: String?, val scala: Boolean) {
    val scope get() = if (test) "testDependencies" else "dependencies"
}

private val qualified = Regex("""[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)+""")

/** Only a plain, unresolved class import is evidence of the requested binary name. */
internal fun unresolvedImport(element: PsiElement): String? {
    val java = PsiTreeUtil.getParentOfType(element, PsiImportStatement::class.java)
    if (java != null) {
        if (java.isOnDemand || java.resolve() != null) return null
        return java.qualifiedName?.takeIf(qualified::matches)
    }
    val expr = PsiTreeUtil.getParentOfType(element, ScImportExpr::class.java) ?: return null
    val name = expr.text.removePrefix("_root_.")
    if (!qualified.matches(name) || expr.hasWildcardSelector() || expr.hasGivenSelector()) return null
    val ref = expr.reference()
    return name.takeIf { ref.isDefined && ref.get().multiResolveScala(false).isEmpty() }
}

private data class Source(val target: Target, val test: Boolean)

private fun Snapshot.source(base: Path, file: Path): Source? = variants.filter { it.primary && it.platform == "jvm" }
    .flatMap { target ->
        listOfNotNull(
            Source(target, false).takeIf { target.mainDirs.orEmpty().any { file.startsWith(path(base, it)) } },
            Source(target, true).takeIf { target.testDirs.any { file.startsWith(path(base, it)) } }
        )
    }.singleOrNull()

internal fun Snapshot.importSite(base: Path, file: Path, name: String): ImportSite? {
    val source = source(base, file) ?: return null
    val target = source.target
    val selector = if (variants.count { it.module == target.module } > 1) target.id.substringAfter('@') else null
    return ImportSite(name, target, source.test, selector, file.toString().endsWith(".scala"))
}

class AddMissingDependency : IntentionAction {
    override fun getText() = "Add missing dependency with scpk…"
    override fun getFamilyName() = "Add missing scpk dependency"
    override fun startInWriteAction() = false
    override fun generatePreview(project: Project, editor: Editor, file: PsiFile) = IntentionPreviewInfo.EMPTY

    private fun site(project: Project, editor: Editor?, file: PsiFile?): ImportSite? {
        val ws = project.getServiceIfCreated(Workspace::class.java) ?: return null
        val model = ws.model ?: return null
        if (file == null || editor == null || ws.busy || ws.error != null || ws.dependencies.applying ||
            !TrustedProjects.isProjectTrusted(project) || DumbService.isDumb(project)) return null
        val path = file.virtualFile?.takeIf { it.isInLocalFileSystem }?.toNioPath() ?: return null
        val offset = editor.caretModel.offset
        val at = file.findElementAt(offset)
        val element = if (offset > 0 && (at == null || at is PsiWhiteSpace)) file.findElementAt(offset - 1) else at
        val name = unresolvedImport(element ?: return null) ?: return null
        return model.importSite(ws.reload.inputs?.base ?: return null, path, name)
    }

    override fun isAvailable(project: Project, editor: Editor?, file: PsiFile?) = site(project, editor, file) != null

    override fun invoke(project: Project, editor: Editor?, file: PsiFile?) {
        if (editor == null || file == null) return
        val site = site(project, editor, file) ?: return
        val stamp = editor.document.modificationStamp
        val source = file.virtualFile
        val path = source.path
        project.service<Workspace>().dependencies.suggest(site, current = {
            !editor.isDisposed && source.isValid && source.path == path && editor.document.modificationStamp == stamp
        }, choose = { result ->
            JOptionPane.showInputDialog(editor.component,
                "Providers for ${site.name} · ${site.target.id} · ${site.scope}\n${result.note}",
                "Choose a dependency to preview", JOptionPane.PLAIN_MESSAGE, null,
                result.options.toTypedArray(), null) as? AddCandidate
        }, confirm = { confirmText(project, "Preview scpk add", it, "Add and install") },
            problem = { showText(project, "Add missing dependency", it) })
    }
}

internal data class AddCandidate(val coord: String, val spec: String, val origin: String,
                                 val key: String? = null, val version: String? = null) {
    override fun toString() = "$origin · $coord:$spec" + (key?.let { "  →  $it" } ?: "")

    fun args(site: ImportSite) = buildList {
        addAll(listOf("add", "-F", site.target.module))
        if (site.test) add("--test")
        site.selector?.let { addAll(listOf("--variant", it)) }
        add(if (spec == "workspace:*") coord else "$coord:$spec")
    }

    fun preview(json: String, site: ImportSite, executable: String): String {
        val result = JsonParser.parseString(json).asJsonObject
        val edit = result["changes"].asJsonArray.singleOrNull()?.asJsonObject
        check(result["ok"].asBoolean && result["dryRun"].asBoolean && edit != null &&
            edit.str("module") == site.target.module && edit.str("scope") == site.scope &&
            edit.str("coord") == coord && edit.str("spec") == spec && edit.str("resolvedVersion") == version &&
            edit.str("variant") == site.selector && edit["variants"].asJsonArray.map { it.asString } == listOf(site.target.id)) {
            "scpk proposed a different edit. Reload and try again."
        }
        return buildString {
            appendLine("Import ${site.name}")
            appendLine(this@AddCandidate)
            appendLine("${edit.str("file")} · ${site.target.id} · ${site.scope}")
            appendLine()
            appendLine(ParametersListUtil.join(listOf(executable) + args(site) + "--json"))
            appendLine()
            appendLine("scpk will edit the manifest, resolve dependencies and update the lockfile.")
            result["warnings"]?.asJsonArray?.forEach { appendLine(safeMessage(it.asString)) }
        }
    }
}

internal data class Providers(val options: List<AddCandidate>, val note: String)

/** Query IDEA for possible binary names, then verify both ownership and the actual class file.
 * FilenameIndex also sees nested classes and Scala module files with no Java PSI facade. */
private fun ImportSite.indexedJars(project: Project): Map<Path, Set<String>> {
    val scope = GlobalSearchScope.allScope(project)
    val hits = mutableMapOf<Path, MutableSet<String>>()
    var binary = name
    while (true) {
        for (candidate in if (scala) listOf(binary, "$binary$") else listOf(binary)) {
            val resource = candidate.replace('.', '/') + ".class"
            for (file in FilenameIndex.getVirtualFilesByName(resource.substringAfterLast('/'), scope)) {
                if (!file.path.endsWith("!/$resource")) continue
                val jar = JarFileSystem.getInstance().getVirtualFileForJar(file) ?: continue
                hits.getOrPut(jar.toNioPath()) { mutableSetOf() }.add(candidate)
            }
        }
        val dot = binary.lastIndexOf('.')
        if (dot < 0) return hits
        binary = binary.substring(0, dot) + "$" + binary.substring(dot + 1)
    }
}

private data class LocalClasses(val sources: List<Path>, val catalogs: List<CatalogEntry>, val jars: Map<Path, Set<String>>)

internal fun Snapshot.providers(project: Project, base: Path, data: Inventory, site: ImportSite,
                                recheck: AddCandidate? = null): Providers {
    // MavenGAVIndex indexes coordinates, not class names. Copy only plain values out of the read action.
    val index = try {
        ReadAction.computeBlocking<LocalClasses?, RuntimeException> {
            if (DumbService.isDumb(project)) return@computeBlocking null
            val sources = JavaPsiFacade.getInstance(project)
                .findClasses(site.name, GlobalSearchScope.projectScope(project)).mapNotNull {
                    it.containingFile?.virtualFile?.takeIf { file -> file.isInLocalFileSystem }?.toNioPath()
                }
            LocalClasses(sources, Declarations(this, base, project).catalogEntries(), site.indexedJars(project))
        }
    } catch (_: IndexNotReadyException) { null }
    return providers(base, data, site, index?.sources, index?.catalogs.orEmpty(), index?.jars.orEmpty(), recheck)
}

internal fun Snapshot.providers(base: Path, data: Inventory, site: ImportSite, sources: List<Path>?,
                                catalogs: List<CatalogEntry>, jars: Map<Path, Set<String>> = emptyMap(),
                                recheck: AddCandidate? = null): Providers {
    if (sources == null) return Providers(emptyList(), "Class index unavailable. Wait for indexing and try again.")
    val target = site.target
    val current = data.ordered(Projection(target.id, if (site.test) "test-compile" else "compile", system)).toSet()
    val siblings = sources.mapNotNull { file ->
        val hit = source(base, file) ?: return@mapNotNull null
        if (hit.target.module == target.module || (hit.test && !site.test)) return@mapNotNull null
        // A sibling can index a different Scala binary than the one the consumer would use.
        val provider = variants.singleOrNull {
            it.module == hit.target.module && it.platform == "jvm" &&
                (it.scala == null || it.scalaBinary == target.scalaBinary)
        } ?: return@mapNotNull null
        val roots = if (hit.test) provider.testDirs else provider.mainDirs.orEmpty()
        if (roots.none { file.startsWith(path(base, it)) }) return@mapNotNull null
        val existing = edges.filter { it.from == target.id && it.to == provider.id }
        if (!hit.test && existing.any { it.scope == "compile" }) return@mapNotNull null
        val tests = existing.filter { it.scope == "test" }
        if (site.test && tests.any { it.targetTest || !hit.test }) return@mapNotNull null
        val change = if (hit.test && tests.isNotEmpty()) " · replace workspace:* in test scope" else ""
        AddCandidate(provider.module, if (hit.test) "workspace:test" else "workspace:*", "Sibling · ${provider.id}$change")
    }
    val shared = mutableListOf<AddCandidate>()
    val declared = mutableListOf<AddCandidate>()
    val locked = mutableListOf<AddCandidate>()
    var unavailable = 0
    val accepted = suffixes(listOf(target))
    val incompatible = suffixes(variants).keys - accepted.keys
    for ((key, artifact) in data.artifacts) {
        if (recheck != null && recheck.key != key) continue
        if (key in current || artifact.classifier != null || artifact.extension != "jar" ||
            platformBinary.containsMatchIn(artifact.artifact) || incompatible.any { artifact.artifact.endsWith(it) }) continue
        val jar = libraries["scpk: $key"]?.binaries?.singleOrNull() ?: continue
        if (!jar.endsWith(".jar")) continue
        val file = path(base, jar)
        val names = jars[file] ?: continue
        val found = try {
            names.any { name ->
                val model = LinkageProbe.read(file, name) ?: return@any false
                LinkageProbe.matchesImport(model, site.name, site.scala)
            }
        } catch (_: java.io.IOException) { unavailable++; false }
          catch (_: IllegalArgumentException) { unavailable++; false }
        if (!found) continue
        val module = artifact.module
        val pins = data.byModule[module].orEmpty()
        if (pins.any { pin -> pin.consumers.any { it.variant == target.id && it.scope == site.scope && it.mavenModule == module } }) continue
        val coords = mutableSetOf(module)
        for ((suffix, separator) in accepted) {
            if (artifact.artifact.endsWith(suffix))
                coords.add(artifact.group + separator + artifact.artifact.removeSuffix(suffix))
        }
        val catalog = catalogs.filter { it.coord in coords && it.version == artifact.version }
        val workspace = pins.filter { it.coord in coords && it.current == artifact.version }
        when {
            catalog.isNotEmpty() -> catalog.forEach {
                shared.add(AddCandidate(it.coord, it.spec, "Catalog", key, it.version))
            }
            workspace.isNotEmpty() -> workspace.forEach {
                declared.add(AddCandidate(it.coord, artifact.version, "Workspace · ${it.file}", key, artifact.version))
            }
            else -> locked.add(AddCandidate(module, artifact.version, "Locked JAR", key, artifact.version))
        }
    }
    val note = if (unavailable > 0) "$unavailable JARs could not be inspected." else ""
    return Providers((siblings + shared + declared + locked).distinct(), note)
}
