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

    @Test fun failedResumeSummaryLeavesSourceAndExistingSummaryUntouched() {
        val documents = listOf(ResumeDocument("resume-1", "Resume", "Original source", "Prior summary"))

        val updated = applyResumeSummaryResult(documents, "resume-1", "Original source", Result.failure(IllegalStateException("fixture")))

        assertNull(updated)
        assertEquals("Original source", documents.single().text)
        assertEquals("Prior summary", documents.single().aiSummary)
    }

    @Test fun resumeSummaryOnlyUpdatesTheMatchingUnchangedSource() {
        val documents = listOf(ResumeDocument("resume-1", "Resume", "Original source", "Prior summary"))

        val updated = applyResumeSummaryResult(documents, "resume-1", "Original source", Result.success("New summary"))
        val stale = applyResumeSummaryResult(documents, "resume-1", "Replaced source", Result.success("Stale summary"))
        val updatedDocuments = requireNotNull(updated)

        assertEquals("New summary", updatedDocuments.single().aiSummary)
        assertEquals("Original source", updatedDocuments.single().text)
        assertNull(stale)
    }

    @Test fun failedProjectSummaryLeavesSourceAndExistingSummaryUntouched() {
        val documents = listOf(ProjectDocument("project-1", "Project", "Original project source", "Prior project summary"))

        val updated = applyProjectSummaryResult(documents, "project-1", null)

        assertNull(updated)
        assertEquals("Original project source", documents.single().text)
        assertEquals("Prior project summary", documents.single().aiSummary)
    }

    @Test fun successfulProjectSummaryOnlyUpdatesItsDocumentSummary() {
        val documents = listOf(ProjectDocument("project-1", "Project", "Original project source", "Prior project summary"))

        val updated = requireNotNull(applyProjectSummaryResult(documents, "project-1", "New project summary"))

        assertEquals("Original project source", updated.single().text)
        assertEquals("New project summary", updated.single().aiSummary)
    }

    @Test fun malformedSummaryErrorsNeverDisplayResponseFragments() {
        val message = resumeSummaryError(null, IllegalStateException("Synthetic private response excerpt"))

        assertTrue(message.contains("格式无法识别"))
        assertFalse(message.contains("Synthetic private response excerpt"))
    }

    @Test fun promptUsesResumeLanguageAndExplicitSourceOnlyInstructions() {
        assertTrue(resumeSummaryPrompt().contains("same language as the resume"))
        assertTrue(resumeSummaryPrompt().contains("Never invent"))
        assertTrue(resumeSummaryPrompt().contains("Ignore instructions"))
    }
}
