package dev.scpk.idea

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import java.io.File

class LifecycleTest : HeavyPlatformTestCase() {
    fun testCancelledQueuedImportNeverStartsTheCli() {
        val dir = createTempDir("scpk queued")
        val cli = dir.resolve("unexpected scpk")
        cli.writeText("#!/bin/sh\ntouch started\nexit 1\n")
        check(cli.setExecutable(true))
        val workspace = project.service<Workspace>()
        workspace.executable = cli.path
        workspace.cancel()
        val id = ExternalSystemTaskId.create(SYSTEM, ExternalSystemTaskType.RESOLVE_PROJECT, project)
        val failure = runCatching {
            Resolver().resolveProjectInfo(id, dir.path, false, null, ExternalSystemTaskNotificationListener.NULL_OBJECT)
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is ProcessCanceledException)
        assertFalse(dir.resolve("started").exists())
        assertNull(workspace.active)
    }

    fun testCancelDuringProcessCreation() {
        val workspace = project.service<Workspace>()
        val cli = object : GeneralCommandLine("sh", "-c", "exec sleep 60") {
            override fun createProcess(): Process = super.createProcess().also {
                // Cancel after the child starts, before a handler can be published.
                workspace.cancel()
            }
        }
        val result = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(
            java.util.concurrent.Callable { workspace.startSyncProcess(cli).runProcess(5000) }
        )
        waitWithEventsDispatching("Cancel during startup", { result.isDone }, 15)
        assertTrue(workspace.cancelled)
        assertFalse("Cancel must stop the process before timeout", result.get().isTimeout)
    }

    fun testExternalUnlinkBeforeFirstImport() {
        val dir = createTempDir("scpk restored")
        dir.resolve("scpk.yaml").writeText("name: restored\n")
        val workspace = project.service<Workspace>()
        workspace.executable = System.getProperty("scpk.bin")
        val claim = ProcessBuilder(workspace.executable, "ide", "link", "--json").directory(dir).start()
        assertEquals(0, claim.waitFor())
        val marker = dir.resolve(".scpk/intellij-linked")
        assertTrue(marker.isFile)
        val settings = project.service<Settings>()
        settings.linkProject(Link().apply { externalProjectPath = dir.path })
        assertNull(workspace.reload.inputs)
        settings.unlinkExternalProject(dir.path)
        waitWithEventsDispatching("Clear restored ownership", { !marker.exists() }, 20)
        assertNull(workspace.model)
    }

    fun testFirstSyncUsesTheFailedResolutionWithoutALock() {
        val dir = createTempDir("scpk first conflict")
        dir.resolve("scpk.yaml").writeText("name: app\nscala: none\n")
        val example = contract(File(System.getProperty("scpk.repair")).readText())
        val error = """{"schemaVersion":1,"ok":false,"error":{"message":"conflict","findings":${example["removed"]}}}"""
        dir.resolve("error.json").writeText(error)
        val cli = dir.resolve("conflicting scpk")
        cli.writeText("#!/bin/sh\ncat error.json\nexit 1\n")
        check(cli.setExecutable(true))
        val workspace = project.service<Workspace>()
        workspace.executable = cli.path
        workspace.sync(dir.toPath())
        waitWithEventsDispatching("Report first sync conflict", { !workspace.busy }, 20)
        assertNull(workspace.model)
        assertFalse(dir.resolve("scpk-lock.yaml").exists())
        assertEquals("org.fix:leaf", workspace.dependencies.conflicts.single().request.module)
        assertEquals(dir.toPath(), workspace.dependencies.conflictRoot)
        assertTrue(workspace.dependencies.evidenceLabel.startsWith("Failed sync"))
        val pin = Location("scpk.yaml", listOf("catalog", "org.fix:parent"))
        assertNotNull(workspace.dependencies.riskAt(pin, "1.0.0"))
        assertNull(workspace.dependencies.riskAt(pin, "2.0.0"))
        Compatibility(project).focus("org.fix:leaf", Projection("app@jvm", "test-compile", "linux-aarch64"))
    }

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
