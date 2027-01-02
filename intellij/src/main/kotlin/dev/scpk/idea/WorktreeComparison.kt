package dev.scpk.idea

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTabbedPane

internal data class CheckoutTarget(val tree: TreeInfo, val settings: Effective, val lock: Inventory) {
    val label get() = tree.branch ?: "detached ${tree.head?.take(10) ?: "unknown"}"

    companion object {
        fun parse(tree: TreeInfo, root: Path, id: String, json: String): CheckoutTarget {
            val doc = contract(json)
            check(Path.of(doc["root"].asString) == root && doc["variant"].asString == id) {
                "Unexpected workspace or target in snapshot."
            }
            val target = doc["target"].takeUnless { it.isJsonNull }?.asJsonObject
                ?: error("Variant $id is missing in $tree. No dependency comparison is available.")
            val config = configuration(target["settings"].asJsonObject)
            val data = target["inventory"].asJsonObject
            val lock = Inventory.parse(data)
            check(config.id == id && (lock.status != "current" || id in lock.variantsAvailable)) {
                "Incomplete snapshot for $id in $tree."
            }
            val values = config.values.toMutableMap()
            for ((key, value) in target["overrides"].asJsonObject.entrySet())
                values["Override · $key"] = value.asString
            val requests = sortedMapOf<String, MutableSet<String>>()
            for (pin in lock.pins) for (consumer in pin.consumers) {
                if (consumer.variant != id) continue
                val classifier = consumer.classifier?.let { " · $it" }.orEmpty()
                val type = consumer.type?.let { " · type=$it" }.orEmpty()
                val key = "${consumer.scope} · ${consumer.mavenModule}$classifier$type"
                requests.getOrPut(key) { sortedSetOf() }.add(pin.current ?: "BOM-managed")
            }
            for ((key, versions) in requests) values[key] = versions.joinToString()
            data["workspaceDependencies"].asJsonObject[id]?.asJsonArray?.forEach {
                val edge = it.asJsonObject
                values["${edge["scope"].asString} · ${edge["module"].asString}"] =
                    if (edge["test"]?.asBoolean == true) "workspace:test" else "workspace:*"
            }
            return CheckoutTarget(tree, config.copy(values = values), lock)
        }
    }
}

internal data class WorktreeComparison(val left: CheckoutTarget, val right: CheckoutTarget) {
    fun ordered(scope: String, system: String): String {
        for (side in listOf(left, right)) {
            if (side.lock.status != "current") return "Lock ${side.lock.status} in ${side.label}. " +
                "Selected versions and classpath differences are unavailable."
            if (system !in side.lock.systems) return "System $system is absent from the lock in ${side.label}."
        }
        fun entries(side: CheckoutTarget) = side.lock.ordered(Projection(side.settings.id, scope, system)).map { key ->
            val selected = side.lock.artifacts[key] ?: return@map key // workspace entry
            val classifier = selected.classifier?.let { ":$it" }.orEmpty()
            val extension = selected.extension?.takeUnless { it == "jar" }?.let { "@$it" }.orEmpty()
            "${selected.module}:${selected.version}$classifier$extension"
        }
        return compareOrdered(entries(left), entries(right)).ifBlank { "Both classpaths are empty." }
    }

    fun panel(settings: JComponent, host: String): JComponent {
        val systems = (left.lock.systems + right.lock.systems).distinct()
        val system = ComboBox(systems.toTypedArray()).apply { if (host in systems) selectedItem = host }
        val scope = ComboBox(classpaths.keys.toTypedArray())
        val classpath = output().apply { lineWrap = false }
        fun refresh() {
            classpath.text = ordered(scope.selectedItem.toString(), system.selectedItem?.toString().orEmpty())
            classpath.caretPosition = 0
        }
        scope.addActionListener { refresh() }
        system.addActionListener { refresh() }
        refresh()
        val tabs = JTabbedPane()
        tabs.addTab("Settings and requests", settings)
        tabs.addTab("Selected versions and ordered classpath", JPanel(BorderLayout()).apply {
            add(row(scope, system), BorderLayout.NORTH)
            add(JBScrollPane(classpath))
        })
        return JPanel(BorderLayout(0, 6)).apply {
            add(output().apply {
                text = "− ${left.tree} · lock ${left.lock.status}\n+ ${right.tree} · lock ${right.lock.status}"
            }, BorderLayout.NORTH)
            add(tabs)
            add(JBLabel("Saved files only · an override applies across the workspace."), BorderLayout.SOUTH)
        }
    }
}

/** Run from the trusted open workspace, using -C solely to select the snapshot directory. */
internal fun readComparison(base: Path, current: TreeInfo, sibling: TreeInfo, variant: String,
                            read: (Path, List<String>) -> String): WorktreeComparison {
    val opened = base.toRealPath()
    val trees = runtimeTrees(opened, emptySet()) { read(it, listOf("worktree", "ls")) }
    check(trees.current == current && !current.stale && sibling.path in trees.sources && sibling in trees.rows) {
        trees.issue ?: "Checkout missing or changed. Refresh the worktree list."
    }
    val dest = seedDestination(opened, current.path, sibling.path)
    fun checkSibling() {
        check(Files.isDirectory(dest)) { "Sibling workspace directory missing or inaccessible at $dest." }
        check(sibling.path.toRealPath() == sibling.path && dest.toRealPath() == dest &&
            TrustedProjects.isProjectTrusted(sibling.path) && TrustedProjects.isProjectTrusted(dest)) {
            "Open and trust the sibling checkout in IDEA before comparing targets."
        }
    }
    fun snapshot(tree: TreeInfo, root: Path): CheckoutTarget {
        check(findRoot(root) == root) { "No scpk workspace at $root." }
        return CheckoutTarget.parse(tree, root, variant, read(root, listOf("ide", "snapshot", variant)))
    }
    checkSibling()
    val left = snapshot(current, opened)
    checkSibling()
    val right = snapshot(sibling, dest)
    checkSibling()
    return WorktreeComparison(left, right)
}
