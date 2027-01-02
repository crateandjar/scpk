package dev.scpk.idea

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.testFramework.HeavyPlatformTestCase
import java.nio.file.Path

class WorktreeComparisonTest : HeavyPlatformTestCase() {
    fun testOfflineSnapshotsInNestedAndDetachedWorktrees() {
        val tmp = createTempDir("scpk comparison").canonicalFile
        val repo = tmp.resolve("base").apply { mkdirs() }
        val detached = tmp.resolve("other")
        val source = repo.resolve("nested").apply { mkdirs() }
        val dest = detached.resolve("nested")
        val bin = System.getProperty("scpk.bin")
        fun run(vararg args: String): String {
            val builder = ProcessBuilder(*args).directory(source).redirectErrorStream(true)
            builder.environment().remove("CI")
            val process = builder.start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.waitFor())
            return output
        }
        fun git(vararg args: String) = run("git", "-C", repo.path, *args)
        val manifest = "name: demo\nscala: none\nrelease: 17\ndependencies:\n  junit:junit: 4.13.2\n"
        source.resolve("scpk.yaml").writeText(manifest)
        git("init")
        git("add", "nested/scpk.yaml")
        git("-c", "user.name=Test", "-c", "user.email=test@example.org", "commit", "-m", "test")
        git("worktree", "add", "--detach", detached.path)
        val override = "overrides:\n  junit:junit: 4.13.1\n"
        dest.resolve("scpk.yaml").writeText(manifest.replace("17", "11") + override)
        // Prepare both locks before measuring the read-only path.
        for (root in listOf(source, dest)) run(bin, "-C", root.path, "install")
        fun read(root: Path, args: List<String>): String {
            check(args == listOf("worktree", "ls") || args == listOf("ide", "snapshot", "demo@jvm"))
            return run(bin, "-C", root.toString(), *args.toTypedArray(), "--json")
        }
        val base = source.toPath()
        val entries = runtimeTrees(base, emptySet()) { read(it, listOf("worktree", "ls")) }
        val checkout = requireNotNull(entries.current)
        val sibling = entries.rows.single { it.path in entries.sources }
        assertNull(sibling.branch)
        fun files() = listOf(source, dest).flatMap { it.walkTopDown().toList() }.associate {
            it.path to (it.lastModified() to if (it.isFile) it.readBytes().contentHashCode() else 0)
        }
        fun compare(): WorktreeComparison {
            val before = files()
            try {
                return readComparison(base, checkout, sibling, "demo@jvm", ::read)
            } finally {
                assertEquals(before, files())
            }
        }
        val diff = compare()
        assertTrue(diff.right.label.startsWith("detached "))
        assertEquals("17", diff.left.settings.values["release"])
        assertEquals("11", diff.right.settings.values["release"])
        assertEquals("4.13.1", diff.right.settings.values["Override · junit:junit"])
        assertEquals("4.13.2", diff.right.settings.values["dependencies · junit:junit"])
        val system = diff.left.lock.systems.first()
        val ordered = diff.ordered("compile", system)
        assertTrue(ordered, "junit:junit:4.13.1" in ordered && "junit:junit:4.13.2" in ordered)
        assertTrue(diff.ordered("compile", "unknown").contains("absent"))
        dest.resolve("scpk.yaml").writeText(manifest)
        val stale = compare()
        assertEquals("stale", stale.right.lock.status)
        assertTrue("unavailable" in stale.ordered("compile", system))
        assertFalse("only here" in stale.ordered("compile", system))
        dest.resolve("scpk.yaml").writeText(manifest.replace("demo", "other"))
        assertTrue(runCatching { compare() }.exceptionOrNull()?.message.orEmpty().contains("Variant demo@jvm is missing"))

        val flag = TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY
        val previous = System.setProperty(flag, "false")
        try {
            TrustedProjects.setProjectTrusted(sibling.path, true)
            var readCurrent = false
            val revoked = runCatching {
                readComparison(base, checkout, sibling, "demo@jvm") { root, args ->
                    assertEquals(base, root)
                    read(root, args).also {
                        if (args.first() == "ide") {
                            readCurrent = true
                            TrustedProjects.setProjectTrusted(sibling.path, false)
                        }
                    }
                }
            }.exceptionOrNull()
            assertTrue(readCurrent)
            assertTrue(revoked?.message.orEmpty().contains("trust the sibling"))
            assertTrue(runCatching { compare() }.exceptionOrNull()?.message.orEmpty().contains("trust the sibling"))
        } finally {
            TrustedProjects.setProjectTrusted(sibling.path, true)
            if (previous == null) System.clearProperty(flag) else System.setProperty(flag, previous)
        }
        assertTrue(dest.renameTo(detached.resolve("moved-workspace")))
        assertTrue(runCatching { compare() }.exceptionOrNull()?.message.orEmpty().contains("workspace directory missing"))
        assertTrue(detached.renameTo(tmp.resolve("moved")))
        assertTrue(runCatching { compare() }.exceptionOrNull()?.message.orEmpty().contains("missing or changed"))
    }
}
