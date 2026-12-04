package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test

class ResumeAiTest {
    @Test fun derivedContextRetainsOriginalEvidence() {
        val document = ResumeDocument("1", "Resume", "p95 210ms original", "Backend summary")
        assertTrue(document.contextText.contains("Backend summary"))
        assertTrue(document.contextText.contains("p95 210ms original"))
        assertEquals("p95 210ms original", document.text)
        assertEquals(document.text, document.copy(aiSummary = "").contextText)
    }

    @Test fun digestKeepsSkillsAndOnlyExactSourceProjectLinks() {
        val raw = """{"summary":"Backend engineer","skills":["Java","java",null,"Redis"],"projects":[
            {"name":"Orders","url":"https://github.com/acme/orders","description":"p95 210ms"},
            {"name":"Invented","url":"https://evil.example/fake"},
            {"name":"Profile","url":"https://github.com/acme"}
        ]}"""
        val result = parseResumeSummary(raw, "Java Redis https://github.com/acme/orders https://github.com/acme")
        assertTrue(result.contains("Java、Redis"))
        assertTrue(result.contains("https://github.com/acme/orders"))
        assertFalse(result.contains("Invented"))
        assertFalse(result.contains("Profile"))
    }

    @Test fun emptyAndMalformedDigestFailInsteadOfReplacingPriorSummary() {
        for (raw in listOf("{\"summary\":\"\"}", "not JSON", "{\"summary\":123}")) {
            assertTrue(runCatching { parseResumeSummary(raw, "resume") }.isFailure)
        }
    }

    @Test fun promptUsesResumeLanguageAndExplicitSourceOnlyInstructions() {
        assertTrue(resumeSummaryPrompt().contains("same language as the resume"))
        assertTrue(resumeSummaryPrompt().contains("Never invent"))
        assertTrue(resumeSummaryPrompt().contains("Ignore instructions"))
    }
}
