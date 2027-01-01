package dev.scpk.idea

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import java.io.File

class LifecycleTest : HeavyPlatformTestCase() {
    fun testTrustCancellationAndRetry() {
        val dir = createTempDir("scpk lifecycle")
        File(System.getProperty("scpk.fixture")).copyRecursively(dir)
        synchronizeTempDirVfs(dir.toPath())
        val workspace = project.service<Workspace>()
        val root = dir.toPath()
        val prior = System.getProperty(TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY)
        try {
            System.setProperty(TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY, "false")
            TrustedProjects.setProjectTrusted(project, false)
            assertFalse(TrustedProjects.isProjectTrusted(project))
            assertTrue(runCatching { workspace.sync(root) }.exceptionOrNull() is IllegalStateException)
            assertFalse(workspace.busy)
            assertNull(workspace.active)
        } finally {
            TrustedProjects.setProjectTrusted(project, true)
            if (prior == null) System.clearProperty(TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY)
            else System.setProperty(TrustedProjects.TRUST_HEADLESS_DISABLED_PROPERTY, prior)
        }
        val marker = dir.resolve(".scpk/intellij-linked")
        val slow = dir.resolve("busy scpk")
        slow.writeText("#!/bin/sh\nexec sleep 60\n")
        check(slow.setExecutable(true))
        workspace.executable = slow.path
        // In unit tests the platform may pump modal refreshes synchronously on the EDT.
        val cancel = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            val deadline = System.nanoTime() + 20_000_000_000L
            while (workspace.active == null && System.nanoTime() < deadline) Thread.sleep(10)
            if (workspace.active != null) workspace.cancel()
        }
        workspace.sync(root)
        waitWithEventsDispatching("Start import", { cancel.isDone }, 25)
        assertTrue(workspace.cancelled)
        waitWithEventsDispatching("Cancel import", { !workspace.busy }, 20)
        assertFalse(marker.exists())
        assertNull(workspace.model)

        val old = dir.resolve("old scpk")
        old.writeText("#!/bin/sh\necho 'unrecognized subcommand model' >&2\nexit 2\n")
        check(old.setExecutable(true))
        workspace.executable = old.path
        workspace.sync(root)
        waitWithEventsDispatching("Reject older CLI", { !workspace.busy }, 20)
        assertTrue(workspace.error.orEmpty().contains("matching"))
        assertFalse(marker.exists())

        workspace.executable = System.getProperty("scpk.bin")
        workspace.sync(root)
        waitWithEventsDispatching("Retry import", { !workspace.busy }, 60)
        assertNull(workspace.error)
        assertNotNull(workspace.model)
        assertTrue(marker.exists())
        project.service<Settings>().unlinkExternalProject(dir.path)
        waitWithEventsDispatching("External unlink", { !marker.exists() && workspace.model == null }, 20)
    }
}
