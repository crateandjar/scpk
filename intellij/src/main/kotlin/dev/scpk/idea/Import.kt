package dev.scpk.idea

import com.intellij.externalSystem.JavaModuleData
import com.intellij.openapi.externalSystem.model.DataNode
import com.intellij.openapi.externalSystem.model.Key
import com.intellij.openapi.externalSystem.model.ProjectKeys
import com.intellij.openapi.externalSystem.model.ProjectSystemId
import com.intellij.openapi.externalSystem.model.project.*
import com.intellij.openapi.externalSystem.service.project.IdeModifiableModelsProvider
import com.intellij.openapi.externalSystem.service.project.manage.AbstractProjectDataService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.DependencyScope
import com.intellij.pom.java.LanguageLevel
import org.jetbrains.plugins.scala.compiler.data.CompileOrder
import org.jetbrains.plugins.scala.project.ReplClasspath
import org.jetbrains.plugins.scala.project.external.ScalaSdkUtils
import org.jetbrains.plugins.scala.project.settings.ScalaCompilerConfiguration
import org.jetbrains.plugins.scala.project.settings.ScalaCompilerSettings
import scala.Option
import scala.jdk.javaapi.CollectionConverters
import java.nio.file.Path

val SYSTEM = ProjectSystemId("SCPK", "scpk")

class ScalaData(
    val version: String, val compiler: List<String>, val bridge: String?, val options: List<String>
) : AbstractExternalEntityData(SYSTEM) {
    companion object {
        val KEY = Key.create(ScalaData::class.java, ProjectKeys.LIBRARY_DEPENDENCY.processingWeight + 1)
    }
}

class ScalaImport : AbstractProjectDataService<ScalaData, Unit>() {
    override fun getTargetDataKey() = ScalaData.KEY

    override fun importData(
        nodes: Collection<DataNode<ScalaData>>, projectData: ProjectData?,
        project: Project, models: IdeModifiableModelsProvider
    ) {
        for (node in nodes) {
            val module = models.findIdeModule(node.getParent(ModuleData::class.java)!!.data) ?: continue
            val data = node.data
            val jars = CollectionConverters.asScala(data.compiler.map { Path.of(it) }).toSeq()
            ScalaSdkUtils.configureScalaSdk(module, data.version, jars, jars,
                Option.apply(data.bridge?.let { Path.of(it) }), ReplClasspath.Provided(jars), "scpk", models)
            val settings = ScalaCompilerSettings.fromOptions(CollectionConverters.asScala(data.options).toSeq(), CompileOrder.Mixed)
            ScalaCompilerConfiguration.instanceIn(project).configureSettingsForModule(module, "scpk", settings)
        }
    }
}

internal fun Snapshot.toProject(base: Path, sdkName: String?): DataNode<ProjectData> {
    fun local(value: String) = path(base, value).toString()
    val rootPath = base.toString()
    val project = DataNode(ProjectKeys.PROJECT, ProjectData(SYSTEM, base.fileName.toString(), rootPath, rootPath), null)
    if (sdkName != null) project.createChild(ProjectSdkData.KEY, ProjectSdkData(sdkName))
    // scpk ide idea owns .idea/modules, including files retained during migration.
    val moduleFiles = local(".idea/scpk-modules")
    val byName = modules.associate { m ->
        val dir = local(m.dir)
        val mod = ModuleData(m.name, SYSTEM, "JAVA_MODULE", m.name, moduleFiles, dir)
        mod.isInheritProjectCompileOutputPath = false
        mod.setCompileOutputPath(ExternalSystemSourceType.SOURCE, local(m.ideOutputs[0]))
        mod.setCompileOutputPath(ExternalSystemSourceType.TEST, local(m.ideOutputs[1]))
        m.name to project.createChild(ProjectKeys.MODULE, mod)
    }
    val claimed = mutableSetOf<Path>()
    for (m in modules) {
        val node = byName.getValue(m.name)
        val dir = path(base, m.dir)
        val main = ContentRootData(SYSTEM, dir.toString())
        node.createChild(ProjectKeys.CONTENT_ROOT, main)
        val generated = m.generated.map { path(base, it) }.toSet()
        fun roots(paths: List<String>, kind: ExternalSystemSourceType) {
            for (value in paths) {
                val p = path(base, value)
                if (!claimed.add(p)) continue
                val content = if (p.startsWith(dir)) main else ContentRootData(SYSTEM, p.toString()).also {
                    node.createChild(ProjectKeys.CONTENT_ROOT, it)
                }
                val type = if (p in generated) ExternalSystemSourceType.valueOf(kind.name + "_GENERATED") else kind
                content.storePath(type, p.toString())
            }
        }
        roots(m.sources, ExternalSystemSourceType.SOURCE)
        roots(m.resources, ExternalSystemSourceType.RESOURCE)
        roots(m.testSources, ExternalSystemSourceType.TEST)
        roots(m.testResources, ExternalSystemSourceType.TEST_RESOURCE)
        m.excludes.map { path(base, it) }.filter { excluded -> generated.none { it.startsWith(excluded) } }
            .forEach { main.storePath(ExternalSystemSourceType.EXCLUDED, it.toString()) }
        if (m.release != null || m.javac.isNotEmpty()) {
            val level = m.release?.let { LanguageLevel.parse(it) }
            node.createChild(JavaModuleData.KEY, JavaModuleData(SYSTEM, level, m.release, m.javac))
        }
        m.scala?.let { version ->
            val sdk = sdks.getValue(version)
            node.createChild(ScalaData.KEY, ScalaData(version, sdk.compiler.map(::local), sdk.bridge?.let(::local),
                m.scalac + m.plugins.map { "-Xplugin:" + local(it) }))
        }
        var order = 0
        for ((name, scope) in m.libraries) {
            val entry = libraries.getValue(name)
            val library = LibraryData(SYSTEM, name)
            entry.binaries.forEach { library.addPath(LibraryPathType.BINARY, local(it)) }
            entry.sources?.let { library.addPath(LibraryPathType.SOURCE, local(it)) }
            val dep = LibraryDependencyData(node.data, library, LibraryLevel.MODULE)
            dep.scope = DependencyScope.valueOf(scope)
            dep.order = order++
            node.createChild(ProjectKeys.LIBRARY_DEPENDENCY, dep)
        }
        for ((name, scope) in m.siblings) {
            val dep = ModuleDependencyData(node.data, byName.getValue(name).data)
            dep.scope = DependencyScope.valueOf(scope)
            dep.order = order++
            node.createChild(ProjectKeys.MODULE_DEPENDENCY, dep)
        }
    }
    return project
}
