package dev.scpk.idea

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.documentation.AbstractDocumentationProvider
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.*
import com.intellij.psi.search.PsiSearchScopeUtil
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import com.intellij.util.ProcessingContext
import com.intellij.util.Processor
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLScalar

internal class YamlLink(val anchor: PsiElement, val kind: String, val target: PsiElement?) {
    fun asReference(): PsiReference = object : PsiReferenceBase<PsiElement>(anchor, TextRange(0, anchor.textLength), true) {
        override fun resolve() = target

        // An indirect reference like "catalog" must never be replaced with the Maven coordinate.
        override fun handleElementRename(newElementName: String): PsiElement =
            throw IncorrectOperationException("Rename scpk references in their manifests")
    }
}

internal fun linkAt(element: PsiElement): YamlLink? {
    val file = element.containingFile as? YAMLFile ?: return null
    val entry = PsiTreeUtil.getParentOfType(element, YAMLKeyValue::class.java, false) ?: return null
    val declarations = contextFor(file.virtualFile ?: return null, element.project) ?: return null
    val scalar = PsiTreeUtil.getParentOfType(element, YAMLScalar::class.java, false)
    if (scalar == null && element != entry && !PsiTreeUtil.isAncestor(entry.key, element, false)) return null
    return declarations.reference(entry, scalar)
}

class YamlReferences : PsiReferenceContributor(), DumbAware {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(YAMLScalar::class.java),
            object : PsiReferenceProvider() {
                override fun getReferencesByElement(element: PsiElement, context: ProcessingContext): Array<PsiReference> {
                    val link = linkAt(element) ?: return PsiReference.EMPTY_ARRAY
                    return arrayOf(link.asReference())
                }
            })
    }
}

/** A pin's coordinate need not appear in the value that refers to it. Limit this search to linked manifests. */
class YamlUsages : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
    override fun processQuery(params: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
        val element = params.elementToSearch
        val file = element.containingFile as? YAMLFile ?: return
        val target = if (element is YAMLFile) element else
            PsiTreeUtil.getParentOfType(element, YAMLKeyValue::class.java, false) ?: return
        if (target != element && (target as? YAMLKeyValue)?.key != element) return
        val declarations = contextFor(file.virtualFile ?: return, params.project) ?: return
        val scope = params.effectiveSearchScope
        for (path in declarations.paths) {
            ProgressManager.checkCanceled()
            val manifest = yamlFile(params.project, path) ?: continue
            if (!scope.contains(manifest.virtualFile)) continue
            val finished = PsiTreeUtil.processElements(manifest) { node ->
                val scalar = node as? YAMLScalar
                val entry = when (node) {
                    is YAMLScalar -> PsiTreeUtil.getParentOfType(node, YAMLKeyValue::class.java)
                    is YAMLKeyValue -> node
                    else -> null
                } ?: return@processElements true
                val link = declarations.reference(entry, scalar) ?: return@processElements true
                link.target != target || !PsiSearchScopeUtil.isInScope(scope, link.anchor) || consumer.process(link.asReference())
            }
            if (!finished) return
        }
    }
}

class YamlDiagnostics : Annotator, DumbAware {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is YAMLKeyValue && element !is YAMLScalar) return
        val link = linkAt(element) ?: return
        if (link.target == null) {
            holder.newAnnotation(HighlightSeverity.WARNING, "Unknown scpk ${link.kind}").range(link.anchor).create()
        }
    }
}

class YamlDocumentation : AbstractDocumentationProvider(), DumbAware {
    override fun generateDoc(element: PsiElement, originalElement: PsiElement?): String? {
        val link = originalElement?.let { linkAt(it) } ?: linkAt(element) ?: return null
        val target = link.target ?: return null
        val path = target.containingFile.virtualFile?.path ?: return null
        val key = (target as? YAMLKeyValue)?.keyText.orEmpty()
        return "<b>scpk ${StringUtil.escapeXmlEntities(link.kind)}</b><br>" +
            "<code>${StringUtil.escapeXmlEntities(key)}</code><br>${StringUtil.escapeXmlEntities(path)}"
    }
}
