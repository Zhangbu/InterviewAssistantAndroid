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

    @Test fun keepsRecentProjectsWithoutLinksAndSortsDatedProjectsNewestFirst() {
        val source = "Project Alpha 2025.08–2026.11; Kotlin and Compose. Project Beta 2024.01–2025.07; Python. Project Gamma 2022.01–2024.02 https://example.com/gamma"
        val raw = """{"summary":"工程师","projects":[
            {"name":"Project Gamma","startDate":"2022.01","endDate":"2024.02","role":"维护者","responsibilities":"维护旧系统","technologies":["Java"],"url":"https://example.com/gamma"},
            {"name":"Project Alpha","startDate":"2025.08","endDate":"2026.11","role":"负责人","responsibilities":"设计移动端","technologies":["Kotlin","Compose"]},
            {"name":"Project Beta","startDate":"2024.01","endDate":"2025.07","responsibilities":"开发分析工具","url":"javascript:alert(1)"}
        ]}"""

        val result = parseResumeSummary(raw, source)

        assertTrue(result.contains("项目经历"))
        assertTrue(result.indexOf("Project Alpha") < result.indexOf("Project Beta"))
        assertTrue(result.indexOf("Project Beta") < result.indexOf("Project Gamma"))
        assertTrue(result.contains("2025.08"))
        assertTrue(result.contains("负责人"))
        assertTrue(result.contains("设计移动端"))
        assertTrue(result.contains("Kotlin、Compose"))
        assertTrue(result.contains("https://example.com/gamma"))
        assertFalse(result.contains("javascript:"))
    }

    @Test fun projectNameEvidenceAllowsPunctuationAndChineseAndUnknownDatesStayAfterDated() {
        val source = "星河项目（2023.04–2024.10）负责服务升级；Blue-Sky Project，负责数据平台；Orion (2021.01–2022.12)"
        val raw = """{"summary":"经历","projects":[
            {"name":"Blue Sky Project","responsibilities":"负责数据平台"},
            {"name":"Orion","startDate":"2021.01","endDate":"2022.12"},
            {"name":"星河-项目","startDate":"2023.04","endDate":"2024.10","responsibilities":"负责服务升级"},
            {"name":"Fabricated Project","responsibilities":"不存在于原文"}
        ]}"""

        val result = parseResumeSummary(raw, source)

        assertTrue(result.indexOf("星河-项目") < result.indexOf("Orion"))
        assertTrue(result.indexOf("Orion") < result.indexOf("Blue Sky Project"))
        assertFalse(result.contains("Fabricated Project"))
        assertTrue(result.contains("时间未注明"))
    }

    @Test fun invalidOrPersonalProfileUrlDoesNotDiscardARealProject() {
        val source = "Project Delta improved release time. https://github.com/example-user"
        val raw = """{"summary":"工程师","projects":[
            {"name":"Project Delta","url":"https://github.com/example-user","description":"release automation"}
        ]}"""

        val result = parseResumeSummary(raw, source)

        assertTrue(result.contains("Project Delta"))
        assertTrue(result.contains("release automation"))
        assertFalse(result.contains("https://github.com/example-user"))
    }

    @Test fun legacyProjectSchemaRemainsReadableAndExactDuplicatesAreCollapsed() {
        val source = "Orders service https://example.com/orders handled checkout"
        val raw = """{"summary":"Backend","skills":["Java"],"projects":[
            {"name":"Orders service","url":"https://example.com/orders","description":"handled checkout"},
            {"name":"Orders service","url":"https://example.com/orders","description":"handled checkout"}
        ]}"""

        val result = parseResumeSummary(raw, source)

        assertTrue(result.contains("技能"))
        assertEquals(1, Regex("Orders service").findAll(result).count())
        assertTrue(result.contains("https://example.com/orders"))
    }

    @Test fun legacySavedSummaryHeadingsDisplayInChinese() {
        val legacy = "## Summary\nBackend\n\n## Skills\nKotlin\n\n## Linked projects\n- Orders"

        val displayed = resumeSummaryForDisplay(legacy)

        assertTrue(displayed.contains("摘要"))
        assertTrue(displayed.contains("技能"))
        assertTrue(displayed.contains("项目经历"))
        assertFalse(displayed.contains("##"))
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
        assertFalse(resumeSummaryPrompt().contains("linked projects only"))
    }
}
