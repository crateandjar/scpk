package dev.scpk.idea

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLSequence
import java.nio.file.Path

internal fun yamlFile(project: Project, file: Path): YAMLFile? {
    val virtualFile = LocalFileSystem.getInstance().findFileByNioFile(file) ?: return null
    return PsiManager.getInstance(project).findFile(virtualFile) as? YAMLFile
}

internal fun YAMLFile.rootMapping() = documents.firstOrNull()?.topLevelValue as? YAMLMapping

/** Follow scpk config's settingSources, including dotted variant selectors and use lists. */
internal fun settingDeclaration(project: Project, file: Path, key: String): PsiElement? {
    val document = yamlFile(project, file) ?: return null
    val index = key.substringAfterLast('[', "").removeSuffix("]").toIntOrNull()
    var path = if (index != null) key.substringBeforeLast('[') else key
    var map = document.rootMapping() ?: return null
    while (path.isNotEmpty()) {
        val entry = map.keyValues.filter {
            it.keyText.isNotEmpty() && (path == it.keyText || path.startsWith(it.keyText + "."))
        }.maxByOrNull { it.keyText.length } ?: return null
        if (entry.keyText == path) {
            if (index != null) (entry.value as? YAMLSequence)?.items?.getOrNull(index)?.let { return it.value }
            return entry.key
        }
        path = path.removePrefix(entry.keyText + ".")
        map = entry.value as? YAMLMapping ?: return null
    }
    return null
}
