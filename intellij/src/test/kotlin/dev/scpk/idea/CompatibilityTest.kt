package dev.scpk.idea

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CompatibilityTest {
    private val example = File(System.getProperty("scpk.repair")).readText()
    private val result = contract(example)
    private val change = Gson().fromJson(result["changes"].asJsonArray.single(), Change::class.java)
    private val chosen = findings(result, "removed").single()

    @Test fun firstFailurePreservesTheLosingParentAndSharedPin() {
        val error = """{"ok":false,"schemaVersion":1,"error":{"message":"conflict","findings":${result["removed"]}}}"""
        assertEquals(chosen, failedFindings(error).single())
        assertTrue(failedFindings("{}").isEmpty())
        assertEquals("test-compile", chosen.classpath)
        assertEquals(change.id, chosen.owners.first().id)
        assertEquals(Location("scpk.yaml", listOf("catalog", "org.fix:parent")), chosen.owners.first().location)
        assertTrue("Losing request" in chosen.describe())
        assertTrue("Competing request" in chosen.describe())
        assertTrue("Binary compatibility risk" in chosen.describe())
        assertEquals("Compatibility unknown", chosen.copy(verdict = "unknown").risk)
        assertEquals("Compatible by scheme", chosen.copy(verdict = "compatible").risk)
        assertTrue("Forced by override" in chosen.copy(force = "override").describe())
    }

    @Test fun onlyConfirmRemovalInTheChosenProjection() {
        val preview = repairPreview(example, chosen, change)
        assertEquals("example-only", preview.token)
        assertTrue("org.fix:parent:2.0.0" in preview.details)
        assertEquals(listOf("app@jvm"), preview.variants)
        assertNull(repairPreview(example, chosen.copy(classpath = "compile"), change).token)
        assertNull(repairPreview(example, chosen.copy(system = "macos-aarch64"), change).token)
        assertTrue(runCatching { repairPreview(example, chosen, change.copy(from = "1.1.0")) }.isFailure)
        val empty = result["persistent"]
        result.add("persistent", result["removed"])
        assertNull(repairPreview(result.toString(), chosen, change).token)
        result.add("persistent", empty)
        result.add("introduced", result["removed"])
        assertNull(repairPreview(result.toString(), chosen, change).token)
        result.add("introduced", result["persistent"])
        result.addProperty("policyPassed", false)
        assertNull(repairPreview(result.toString(), chosen, change).token)
    }
}
