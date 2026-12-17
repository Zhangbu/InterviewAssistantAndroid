package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MockInterviewCoreTest {
    @Test
    fun settingsOnlyAcceptSupportedQuestionCountsAndLanguages() {
        assertEquals(5, MockInterviewSettings(questionCount = 5).questionCount)
        assertThrows(IllegalArgumentException::class.java) { MockInterviewSettings(questionCount = 7) }
        assertThrows(IllegalArgumentException::class.java) { MockInterviewSettings(language = "fr") }
    }

    @Test
    fun scoreParserRequiresCompleteSchemaAndValidRanges() {
        val questions = listOf(MockInterviewQuestion("q1", "Question", "behavioral"))
        val valid = JSONObject().put("overallScore", 82).put("summary", "有清晰的分析过程")
            .put("strengths", JSONArray().put("说明了验证步骤"))
            .put("improvements", JSONArray().put("补充结果指标"))
            .put("answers", JSONArray().put(JSONObject().put("questionId", "q1")
                .put("score", 82).put("feedback", "结构清楚")
                .put("suggestedAnswer", "我会先定位瓶颈，再验证改动。")))
        assertEquals(82, parseMockInterviewReport(valid.toString(), questions).overallScore)

        val missing = JSONObject(valid.toString()).put("answers", JSONArray())
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(missing.toString(), questions) }
        val outOfRange = JSONObject(valid.toString()).put("overallScore", 101)
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(outOfRange.toString(), questions) }
        val stringScore = JSONObject(valid.toString()).put("overallScore", "82")
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(stringScore.toString(), questions) }
    }

    @Test
    fun questionParserRequiresExactCountUniqueIdsAndKnownCategories() {
        val valid = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "请说明一次技术决策。").put("category", "behavioral")))
        assertEquals("q1", parseMockInterviewQuestions(valid.toString(), 1).single().id)

        val invalidCategory = JSONObject(valid.toString()).getJSONArray("questions").getJSONObject(0)
            .put("category", "unknown")
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewQuestions(JSONObject().put("questions", JSONArray().put(invalidCategory)).toString(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewQuestions(valid.toString(), 5) }

        val general = JSONObject(valid.toString()).getJSONArray("questions").getJSONObject(0)
            .put("category", "general")
        assertEquals("general", parseMockInterviewQuestions(
            JSONObject().put("questions", JSONArray().put(general)).toString(), 1,
        ).single().category)
    }

    @Test
    fun contextUsesOnlyExplicitlySelectedMaterials() {
        val resumes = listOf(ResumeDocument("old", "Old", "旧简历事实"), ResumeDocument("new", "New", "新简历事实"))
        val projects = listOf(ProjectDocument("p1", "One", "旧项目事实"), ProjectDocument("p2", "Two", "新项目事实"))

        val empty = mockInterviewContext(MockInterviewSettings(), resumes, projects)
        assertEquals("", empty.resume)
        assertEquals("", empty.projects)

        val selected = mockInterviewContext(MockInterviewSettings(resumeId = "new", projectIds = listOf("p2")), resumes, projects)
        assertEquals("新简历事实", selected.resume)
        assertEquals("Two\n新项目事实", selected.projects)
        val alsoSelected = mockInterviewContext(MockInterviewSettings(resumeId = "old", projectIds = listOf("p1")), resumes, projects)
        assertEquals("旧简历事实", alsoSelected.resume)
        assertEquals("One\n旧项目事实", alsoSelected.projects)
    }

    @Test
    fun sessionCodecPreservesDraftAndUsesItsOwnSchema() {
        val session = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(MockInterviewQuestion("q1", "Question", "behavioral")),
            answers = mapOf("q1" to "未提交的回答草稿"),
            ragReference = MockInterviewRagReference("binding", "技术参考", listOf(RemoteQuestionSource("来源", "guide.md"))),
        )

        val encoded = MockInterviewSessionCodec.encode(session)
        assertEquals(1, JSONObject(encoded).getInt("schemaVersion"))
        assertEquals(session, MockInterviewSessionCodec.decode(encoded))
        assertEquals(emptyList<MockInterviewSession>(), MockInterviewSessionCodec.decodeAll("[]"))
        val retried = session.retryAt(MockInterviewStage.ANSWERING).withAnswerDraft("q1", "编辑后的草稿")
        assertEquals("未提交的回答草稿", session.answers.getValue("q1"))
        assertEquals("编辑后的草稿", retried.answers.getValue("q1"))
        assertEquals(session.ragReference, retried.ragReference)
        assertEquals(session.ragReference, session.retryAt(MockInterviewStage.SETUP).ragReference)

        val legacyObject = JSONObject(encoded).also { it.remove("ragReference") }
        val legacy = legacyObject.toString()
        assertEquals(null, MockInterviewSessionCodec.decode(legacy).ragReference)
    }

    @Test
    fun generatingAgainStartsANewSessionInsteadOfReplacingSavedAnswers() {
        val saved = MockInterviewSession(
            id = "completed-session",
            settings = MockInterviewSettings(role = "Backend", questionCount = 5),
            stage = MockInterviewStage.REPORT,
            questions = listOf(MockInterviewQuestion("q1", "Old question", "technical")),
            answers = mapOf("q1" to "candidate draft"),
            report = MockInterviewReport(70, "summary", listOf("strength"), listOf("improve"),
                listOf(MockInterviewAnswerReport("q1", 70, "feedback", "suggestion"))),
        )

        val generating = mockInterviewSessionForGeneration(saved)

        assertTrue(generating.id != saved.id)
        assertEquals(MockInterviewStage.GENERATING, generating.stage)
        assertEquals(saved.settings, generating.settings)
        assertEquals(emptyList<MockInterviewQuestion>(), generating.questions)
        assertEquals(emptyMap<String, String>(), generating.answers)
        assertEquals(null, generating.report)
        assertEquals("candidate draft", saved.answers["q1"])
    }

    @Test
    fun generatingFromPreparedSetupKeepsTheMatchingQuestionBankReference() {
        val reference = MockInterviewRagReference("binding", "matched reference", emptyList())
        val setup = MockInterviewSession(ragReference = reference)

        val generating = mockInterviewSessionForGeneration(setup)

        assertEquals(reference, generating.ragReference)
        assertEquals(reference, sessionAfterGenerateCancelled(generating).ragReference)
    }

    @Test
    fun microphoneTranscriptStoreIsSessionLocalAndKeepsPartialTextOnStop() {
        val emitted = mutableListOf<TranscriptState>()
        val store = MockInterviewTranscriptStore(emitted::add)
        val generation = store.begin()
        store.update(generation) { it.copy(partial = "本地识别草稿") }

        store.stop(store.state.value.partial)
        store.update(generation) { it.copy(finalized = listOf("过期识别结果")) }

        assertEquals("本地识别草稿", store.state.value.partial)
        assertEquals(false, store.state.value.active)
        assertEquals(emptyList<String>(), store.state.value.finalized)
        assertEquals("本地识别草稿", emitted.last().partial)
    }

    @Test
    fun parsersAcceptMarkdownFencedJsonAndPreambleWithoutRelaxingSchema() {
        val rawQuestions = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "请介绍 Redis 持久化机制。").put("category", "technical"))).toString()
        val fencedQuestions = "Here is the JSON:\n```json\n$rawQuestions\n```\n"
        assertEquals("q1", parseMockInterviewQuestions(fencedQuestions, 1).single().id)

        val questions = listOf(MockInterviewQuestion("q1", "Question", "technical"))
        val rawReport = JSONObject().put("overallScore", 88).put("summary", "表达清晰")
            .put("strengths", JSONArray().put("覆盖 RDB 与 AOF"))
            .put("improvements", JSONArray().put("补充刷盘策略对比"))
            .put("answers", JSONArray().put(JSONObject().put("questionId", "q1")
                .put("score", 88).put("feedback", "重点明确")
                .put("suggestedAnswer", "我会结合业务容忍度权衡 RDB 与 AOF。"))).toString()
        val wrappedReport = "\uFEFF```\n$rawReport\n```"
        assertEquals(88, parseMockInterviewReport(wrappedReport, questions).overallScore)

        val fencedInvalidScore = "```json\n${JSONObject(rawReport).put("overallScore", 150)}\n```"
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(fencedInvalidScore, questions) }
    }

    @Test
    fun jsonExtractionRejectsTopLevelArraysAndAmbiguousObjectsAndSelectsUniqueValidJsonFence() {
        val questionObject = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "请说明一次技术决策。").put("category", "technical")))
        val rawQuestions = questionObject.toString()
        val arrayPayload = JSONArray().put(questionObject).toString()

        assertThrows(IllegalArgumentException::class.java) { extractJsonObjectPayload(arrayPayload) }
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewQuestions(arrayPayload, 1) }
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewQuestions("```json\n$arrayPayload\n```\n", 1)
        }
        // A malformed top-level array must not donate its nested object as the payload.
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewQuestions("```json\n[${questionObject}\n```\n", 1)
        }

        val questions = listOf(MockInterviewQuestion("q1", "Question", "technical"))
        val validReport = JSONObject().put("overallScore", 88).put("summary", "表达清晰")
            .put("strengths", JSONArray().put("说明了验证步骤"))
            .put("improvements", JSONArray().put("补充结果指标"))
            .put("answers", JSONArray().put(JSONObject().put("questionId", "q1")
                .put("score", 88).put("feedback", "重点明确").put("suggestedAnswer", "我会先验证再上线。")))
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewReport(JSONArray().put(validReport).toString(), questions)
        }

        val secondQuestionObject = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q2").put("text", "第二个问题").put("category", "behavioral")))
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewQuestions("$rawQuestions\n$secondQuestionObject", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseMockInterviewQuestions("```json\n$rawQuestions\n```\n```json\n$secondQuestionObject\n```", 1)
        }

        val uniqueFenceAmongMultiple = """
            说明文字在这里。
            ```text
            scratch {not: valid json} and [broken
            ```
            ```json
            $rawQuestions
            ```
        """.trimIndent()
        assertEquals("q1", parseMockInterviewQuestions(uniqueFenceAmongMultiple, 1).single().id)

        val arrayFenceThenObjectFence = """
            ```json
            ${JSONArray().put(JSONObject().put("note", "not the payload")).toString()}
            ```
            ```json
            $rawQuestions
            ```
        """.trimIndent()
        assertEquals("q1", parseMockInterviewQuestions(arrayFenceThenObjectFence, 1).single().id)

        val bracesInString = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "Use {braces} and [brackets] safely.").put("category", "technical")))
        val withSurroundingProse = "Prefix note\n$bracesInString\nTrailing note"
        assertEquals(
            "Use {braces} and [brackets] safely.",
            parseMockInterviewQuestions(withSurroundingProse, 1).single().text,
        )

        // Strict validation must still accept ordinary JSON numbers, literals and escapes.
        val ordinaryJson = """{"a":-1.5e2,"b":true,"c":null,"d":[1,0],"e":"quote \" slash \\"}"""
        assertEquals(ordinaryJson, extractJsonObjectPayload(ordinaryJson))
    }
}
