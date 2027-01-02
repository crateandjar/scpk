package dev.scpk.idea

import com.google.gson.JsonParser
import com.intellij.testFramework.HeavyPlatformTestCase

class BuildDecisionsTest : HeavyPlatformTestCase() {
    fun testOpenRecordedEvidence() {
        var shown = ""
        val decisions = BuildDecisions(project) { _, title, text -> shown = "$title\n$text" }
        fun record(task: String, fields: String) = decisions.record(task, JsonParser.parseString(fields).asJsonObject)

        assertNull(record("old#compile", """{"status":"ok"}"""))
        assertNull(record("future#compile", """{"reasons":[{"kind":"future","secret":"never show"}]}"""))
        assertNull(record("incomplete#compile", """{"reasons":[{"kind":"upstreamChanged"},{"kind":"upstreamFailed","task":""}]}"""))
        record("core#gen:emit", """{"reasons":[{"kind":"generatorInputsChanged"}]}""")
        record("core@jvm#compile", """{"reasons":[{"kind":"generatedSourcesChanged","task":"core#gen:emit"}]}""")
        val link = record("app@jvm#compile", """{
            "compiledSources":0,"message":"never show",
            "reasons":[{"kind":"optionsChanged"},{"kind":"upstreamChanged","task":"core@jvm#compile"}]
        }""")!!
        val hit = record("core@jvm#compile", """{"reasons":[{"kind":"cacheHit"}]}""")!!
        assertTrue(link.canNavigate())
        link.navigate(true)
        assertTrue(shown.contains("Compiler options"))
        assertTrue(shown.contains("Source files compiled: 0"))
        assertTrue(shown.contains("core@jvm#compile"))
        assertTrue(shown.contains("Generated sources changed for core#gen:emit"))
        assertTrue(shown.contains("Generator inputs"))
        assertFalse(shown.contains("never show"))
        assertFalse(shown.contains("up to date"))
        hit.navigate(true)
        assertTrue(shown.contains("up to date"))
        val missing = record("app@jvm#compile", """{"reasons":[{"kind":"historyUnavailable"}]}""")!!
        missing.navigate(true)
        assertTrue(shown.contains("unknown"))
    }
}
