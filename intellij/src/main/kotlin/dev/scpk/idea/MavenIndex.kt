package dev.scpk.idea

import com.intellij.openapi.project.Project
import org.jetbrains.idea.maven.indices.MavenIndicesManager

/** Loaded only by the optional Maven descriptor. Do not bootstrap Maven for scpk workspaces. */
internal class MavenIndex(private val project: Project) : LocalIndex {
    private val index get() = MavenIndicesManager.getInstanceIfCreated(project)?.getCommonGavIndex()
    override fun groups() = index?.getGroupIds().orEmpty()
    override fun artifacts(group: String) = index?.getArtifactIds(group).orEmpty()
    override fun versions(group: String, artifact: String) = index?.getVersions(group, artifact).orEmpty()
}
