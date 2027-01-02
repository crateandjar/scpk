package dev.scpk.idea

import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.*
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.awt.RelativePoint
import org.jetbrains.plugins.scala.lang.psi.api.base.literals.ScStringLiteral
import org.jetbrains.plugins.scala.lang.psi.api.expr.ScMethodCall
import org.jetbrains.plugins.scala.lang.psi.api.toplevel.ScNamedElement
import java.nio.file.Path

internal data class SourceAction(val target: String, val args: List<String>, val debug: Boolean) {
    override fun toString() = (if (debug) "Debug" else "Run") + " with scpk · $target"
}

internal fun Snapshot.actions(base: Path, file: Path, owner: String, case: String?, main: Boolean): List<SourceAction> {
    val task = if (main) "run" else "test"
    if (capabilities == null || "events-v1" !in capabilities || task !in capabilities) return emptyList()
    return variants.flatMap { v ->
        val dirs = if (main) v.mainDirs.orEmpty() else v.testDirs
        if (v.platform != "jvm" || dirs.none { file.startsWith(path(base, it)) } || (!main && !v.hasTests)) emptyList()
        else {
            val args = when {
                main -> listOf("run", v.id, "--main", owner)
                case != null -> listOf("test", "--ide-case", v.id, owner, case)
                else -> listOf("test", v.id, "--suite", owner)
            }
            listOf(SourceAction(v.id, args, false), SourceAction(v.id, args, true))
        }
    }
}

class Gutter : LineMarkerProvider {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) return null
        val declaration = element.parent
        if (declaration !is PsiClass && declaration !is PsiMethod && declaration !is ScStringLiteral) return null
        val project = element.project
        val workspace = project.getServiceIfCreated(Workspace::class.java) ?: return null
        if (workspace.busy || workspace.error != null || !TrustedProjects.isProjectTrusted(project)) return null
        val snapshot = workspace.model ?: return null
        val base = workspace.reload.inputs?.base ?: return null
        val file = element.containingFile.virtualFile?.takeIf { it.isInLocalFileSystem }?.toNioPath() ?: return null
        val clazz = PsiTreeUtil.getParentOfType(element, PsiClass::class.java)
        var owner = clazz?.let { com.intellij.psi.util.ClassUtil.getJVMClassName(it) }
        var case: String? = null
        var main = false
        when (declaration) {
            is ScStringLiteral -> {
                val call = PsiTreeUtil.getParentOfType(declaration, ScMethodCall::class.java) ?: return null
                if (call.getInvokedExpr().text != "test" || declaration.textOffset != element.textOffset) return null
                val args = call.argumentExpressions()
                if (args.isEmpty() || args.head() !== declaration) return null
                case = (declaration.value as? String)?.takeIf { it.isNotEmpty() } ?: return null
            }
            is PsiMethod -> {
                if (((declaration as? ScNamedElement)?.nameId() ?: declaration.nameIdentifier) != element) return null
                when {
                    declaration.hasAnnotation("scala.main") -> {
                        val pkg = (element.containingFile as? PsiClassOwner)?.packageName ?: return null
                        owner = listOf(pkg, declaration.name).filter(String::isNotEmpty).joinToString(".")
                        main = true
                    }
                    declaration.name == "main" -> main = true
                    declaration.hasAnnotation("org.junit.Test") -> case = declaration.name
                    else -> return null
                }
            }
            is PsiClass -> {
                if (((declaration as? ScNamedElement)?.nameId() ?: declaration.nameIdentifier) != element ||
                    declaration.isInterface || declaration.isAnnotationType ||
                    declaration.hasModifierProperty(PsiModifier.ABSTRACT)) return null
            }
        }
        val choices = snapshot.actions(base, file, owner ?: return null, case, main)
        if (choices.isEmpty()) return null
        val title = "scpk · ${case ?: owner}"
        return LineMarkerInfo(element, element.textRange, AllIcons.RunConfigurations.TestState.Run, { title },
            { event, _ ->
                if (workspace.model === snapshot && !workspace.busy && workspace.error == null) {
                    JBPopupFactory.getInstance().createPopupChooserBuilder(choices).setTitle(title)
                        .setItemChosenCallback { launch(project, base, it.args, false, debug = it.debug) }
                        .createPopup().show(RelativePoint(event))
                }
            }, GutterIconRenderer.Alignment.RIGHT) { title }
    }
}
