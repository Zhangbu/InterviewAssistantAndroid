package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MockInterviewIncrementTest {

    private fun dimensions(technical: Int = 80, logic: Int = 75, communication: Int = 70, jobFit: Int = 85) =
        MockInterviewScoreDimensions(technical, logic, communication, jobFit)

    private fun dimsJson(technical: Int = 80, logic: Int = 75, communication: Int = 70, jobFit: Int = 85) =
        JSONObject().put("technical", technical).put("logic", logic)
            .put("communication", communication).put("jobFit", jobFit)

    @Test
    fun extendedSessionRoundTripsThroughCodecKeepingSchemaVersionOne() {
        val session = MockInterviewSession(
            id = "session-ext",
            settings = MockInterviewSettings(
                role = "Android Engineer",
                questionCount = 5,
                language = MOCK_INTERVIEW_LANG_EN,
                jobDescription = "Kotlin, Compose",
                interviewerRole = MockInterviewInterviewerRole.HIRING_MANAGER,
                difficulty = MockInterviewDifficulty.SENIOR,
                pressureMode = MockInterviewPressureMode.PRESSURE,
                fullVoiceMode = true,
                ttsEnabled = false,
            ),
            stage = MockInterviewStage.REPORT,
            questions = listOf(
                MockInterviewQuestion("q1", "Resume deep dive", "behavioral", source = MOCK_INTERVIEW_SOURCE_RESUME),
                MockInterviewQuestion("q1_f1", "Follow up on metrics", "technical",
                    parentQuestionId = "q1", source = MOCK_INTERVIEW_SOURCE_FOLLOW_UP),
            ),
            answers = mapOf("q1" to "Answer", "q1_f1" to "Follow-up answer"),
            report = MockInterviewReport(
                overallScore = 82,
                summary = "Good structure",
                strengths = listOf("Clear evidence"),
                improvements = listOf("Quantify outcomes"),
                answers = listOf(
                    MockInterviewAnswerReport("q1", 84, "Solid", "Suggested", dimensions(), "Use active voice."),
                    MockInterviewAnswerReport("q1_f1", 80, "Concise", "Suggested 2", dimensions(78, 82, 74, 86), "Tighten opening."),
                ),
                dimensions = dimensions(81, 79, 72, 86),
                weaknesses = listOf(MockInterviewWeakness("w1", "communication", "Tighter structure", "Buried the lead.")),
            ),
            ragReference = MockInterviewRagReference(
                bindingKey = "binding",
                context = "remote",
                sources = listOf(RemoteQuestionSource("Remote", "remote.md")),
                localSources = listOf(MockInterviewSourceReference("Local Doc", "Local Library")),
                localContext = "local context",
            ),
            trainingFocus = MockInterviewWeakness("w1", "communication", "Tighter structure", "Buried the lead."),
        )

        val encoded = MockInterviewSessionCodec.encode(session)
        assertEquals(1, JSONObject(encoded).getInt("schemaVersion"))
        assertEquals(session, MockInterviewSessionCodec.decode(encoded))
        assertEquals(session, MockInterviewSessionCodec.decodeAll(MockInterviewSessionCodec.encodeAll(listOf(session))).single())
        // Round-trip again after decode to ensure derived fields never drift.
        assertEquals(session, MockInterviewSessionCodec.decode(MockInterviewSessionCodec.encode(
            MockInterviewSessionCodec.decode(encoded),
        )))
    }

    @Test
    fun legacyV1JsonWithoutIncrementFieldsDecodesWithSafeDefaults() {
        val legacy = JSONObject()
            .put("schemaVersion", 1)
            .put("id", "legacy-session")
            .put("settings", JSONObject()
                .put("role", "Backend")
                .put("questionCount", 5)
                .put("language", MOCK_INTERVIEW_LANG_ZH)
                .put("jobDescription", "Java")
                .put("resumeId", JSONObject.NULL)
                .put("projectIds", JSONArray()))
            .put("stage", "ANSWERING")
            .put("questions", JSONArray().put(JSONObject()
                .put("id", "q1").put("text", "Old question").put("category", "technical")))
            .put("answers", JSONObject().put("q1", "Old answer"))
            .put("updatedAt", 1_700_000_000_000L)
            .toString()

        val decoded = MockInterviewSessionCodec.decode(legacy)
        assertEquals(MockInterviewInterviewerRole.TECHNICAL, decoded.settings.interviewerRole)
        assertEquals(MockInterviewDifficulty.INTERMEDIATE, decoded.settings.difficulty)
        assertEquals(MockInterviewPressureMode.NORMAL, decoded.settings.pressureMode)
        assertFalse(decoded.settings.fullVoiceMode)
        assertTrue(decoded.settings.ttsEnabled)
        assertEquals(MOCK_INTERVIEW_SOURCE_AI, decoded.questions.single().source)
        assertNull(decoded.questions.single().parentQuestionId)
        assertFalse(decoded.questions.single().isFollowUp)
        assertNull(decoded.report)
        assertNull(decoded.trainingFocus)
        assertNull(decoded.ragReference)
    }

    @Test
    fun questionParserValidatesMultiSourceAndFollowUpParserMarksAdaptiveQuestion() {
        val sources = listOf(
            MOCK_INTERVIEW_SOURCE_AI, MOCK_INTERVIEW_SOURCE_RESUME, MOCK_INTERVIEW_SOURCE_PROJECT,
            MOCK_INTERVIEW_SOURCE_JD, MOCK_INTERVIEW_SOURCE_KNOWLEDGE, MOCK_INTERVIEW_SOURCE_QUESTION_BANK,
        )
        sources.forEach { source ->
            val body = JSONObject().put("questions", JSONArray().put(JSONObject()
                .put("id", "q1").put("text", "Question").put("category", "technical").put("source", source))).toString()
            assertEquals(source, parseMockInterviewQuestions(body, 1).single().source)
        }
        val defaultSource = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "Question").put("category", "technical"))).toString()
        assertEquals(MOCK_INTERVIEW_SOURCE_AI, parseMockInterviewQuestions(defaultSource, 1).single().source)

        val invalidSource = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "q1").put("text", "Question").put("category", "technical").put("source", "internet"))).toString()
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewQuestions(invalidSource, 1) }

        val parent = MockInterviewQuestion("q1", "First", "technical", source = MOCK_INTERVIEW_SOURCE_RESUME)
        val followUpBody = JSONObject().put("questions", JSONArray().put(JSONObject()
            .put("id", "f1").put("text", "Which metric moved most?").put("category", "technical")
            .put("source", "follow_up"))).toString()
        val followUp = parseMockInterviewFollowUp(followUpBody, parent, "q1_f1")
        assertEquals("q1_f1", followUp.id)
        assertEquals("q1", followUp.parentQuestionId)
        assertEquals(MOCK_INTERVIEW_SOURCE_FOLLOW_UP, followUp.source)
        assertTrue(followUp.isFollowUp)

        // A follow-up to a follow-up keeps the same root so chains stay bounded.
        val second = parseMockInterviewFollowUp(followUpBody, followUp, "q1_f2")
        assertEquals("q1", second.parentQuestionId)
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewFollowUp("{}", parent, "q1_f3") }
    }

    @Test
    fun followUpLimitsInsertionAndNextUnansweredHelpers() {
        val normal = MockInterviewSettings(pressureMode = MockInterviewPressureMode.NORMAL)
        val pressure = MockInterviewSettings(pressureMode = MockInterviewPressureMode.PRESSURE)
        assertEquals(1, mockInterviewMaxFollowUps(normal))
        assertEquals(2, mockInterviewMaxFollowUps(pressure))

        val q1 = MockInterviewQuestion("q1", "Q1", "technical")
        val q2 = MockInterviewQuestion("q2", "Q2", "behavioral")
        var session = MockInterviewSession(
            settings = normal,
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(q1, q2),
            answers = mapOf("q1" to "Real answer"),
        )
        assertTrue(mockInterviewFollowUpEligible(session, "q1"))
        assertFalse(mockInterviewFollowUpEligible(session, "q2")) // unanswered
        assertFalse(mockInterviewFollowUpEligible(session, "missing"))

        val first = MockInterviewQuestion("q1_f1", "Probe", "technical", parentQuestionId = "q1",
            source = MOCK_INTERVIEW_SOURCE_FOLLOW_UP)
        session = mockInterviewInsertFollowUp(session, q1, first)
        assertEquals(listOf("q1", "q1_f1", "q2"), session.questions.map { it.id })
        assertFalse(mockInterviewFollowUpEligible(session, "q1"))
        assertFalse(mockInterviewFollowUpEligible(session, "q1_f1"))

        val pressurized = session.copy(settings = pressure)
        assertTrue(mockInterviewFollowUpEligible(pressurized, "q1"))
        val secondId = mockInterviewNewFollowUpId(pressurized, q1)
        assertEquals("q1_f2", secondId)
        val second = MockInterviewQuestion(secondId, "Deeper probe", "technical", parentQuestionId = "q1",
            source = MOCK_INTERVIEW_SOURCE_FOLLOW_UP)
        val chained = mockInterviewInsertFollowUp(pressurized, q1, second)
        assertEquals(listOf("q1", "q1_f1", "q1_f2", "q2"), chained.questions.map { it.id })
        assertFalse(mockInterviewFollowUpEligible(chained, "q1"))

        val answeredAll = chained.copy(answers = mapOf(
            "q1" to "Real answer", "q1_f1" to "Probe answer", "q1_f2" to "Deeper answer", "q2" to "Second answer",
        ))
        assertNull(mockInterviewNextUnansweredIndex(answeredAll, 0))
        val onlySecondUnanswered = chained.copy(answers = mapOf("q1" to "a", "q1_f1" to "b", "q1_f2" to "c"))
        assertEquals(3, mockInterviewNextUnansweredIndex(onlySecondUnanswered, 0))
    }

    @Test
    fun reportParserAcceptsDimensionsWeaknessesAndExpressionFeedback() {
        val questions = listOf(
            MockInterviewQuestion("q1", "Question 1", "technical"),
            MockInterviewQuestion("q2", "Question 2", "behavioral"),
        )
        val q1Answer = JSONObject().put("questionId", "q1").put("score", 85)
            .put("feedback", "Good").put("suggestedAnswer", "Better")
            .put("dimensions", dimsJson(88, 84, 80, 86))
            .put("expressionFeedback", "Clear English; tighten the opening sentence.")
        val q2Answer = JSONObject().put("questionId", "q2").put("score", 70)
            .put("feedback", "Needs structure").put("suggestedAnswer", "Use STAR")
            .put("dimensions", dimsJson(68, 66, 64, 72))
            .put("expressionFeedback", "Use past tense consistently.")
        val answers = JSONArray().put(q1Answer).put(q2Answer)
        val body = JSONObject()
            .put("overallScore", 78)
            .put("summary", "Solid technical depth")
            .put("strengths", JSONArray().put("Clear diagnosis"))
            .put("improvements", JSONArray().put("Add metrics"))
            .put("dimensions", dimsJson(78, 75, 72, 79))
            .put("weaknesses", JSONArray()
                .put(JSONObject().put("id", "w1").put("dimension", "logic")
                    .put("label", "Tighter reasoning").put("evidence", "Jumps to solution."))
                .put(JSONObject().put("id", "w2").put("dimension", "communication")
                    .put("label", "Conciseness").put("evidence", "Long preamble.")))
            .put("answers", answers)
            .toString()

        val report = parseMockInterviewReport(body, questions)
        assertEquals(78, report.overallScore)
        assertEquals(dimensions(78, 75, 72, 79), report.dimensions)
        assertEquals(2, report.weaknesses.size)
        assertEquals("logic", report.weaknesses.first().dimension)
        assertEquals("Clear English; tighten the opening sentence.", report.answers.first().expressionFeedback)
        assertEquals(dimensions(88, 84, 80, 86), report.answers.first().dimensions)
        assertEquals(70, report.answers.last().score)

        // Root dimensions absent: aggregate per-answer dimensions and derive weaknesses for low scores.
        val legacyDerived = JSONObject(body)
        legacyDerived.put("dimensions", dimsJson(88, 84, 80, 86))
        legacyDerived.remove("weaknesses")
        legacyDerived.put("answers", JSONArray().put(JSONObject(q1Answer.toString())))
        val single = parseMockInterviewReport(legacyDerived.toString(), listOf(questions.first()))
        assertNotNull(single.dimensions)
        assertTrue(single.weaknesses.isEmpty())
        assertEquals(dimensions(88, 84, 80, 86), single.dimensions)

        val aggregated = JSONObject(body)
        aggregated.remove("dimensions")
        aggregated.remove("weaknesses")
        val withoutRootDimensions = parseMockInterviewReport(aggregated.toString(), questions)
        assertEquals(dimensions((88 + 68) / 2, (84 + 66) / 2, (80 + 64) / 2, (86 + 72) / 2),
            withoutRootDimensions.dimensions)
        assertTrue(withoutRootDimensions.weaknesses.isEmpty())

        // Derived weaknesses are created for the lowest dimensions below 70 when the model omits them.
        val lowReport = JSONObject()
            .put("overallScore", 55)
            .put("summary", "Needs work")
            .put("strengths", JSONArray().put("Basic idea"))
            .put("improvements", JSONArray().put("Be precise"))
            .put("answers", JSONArray().put(JSONObject().put("questionId", "q1").put("score", 55)
                .put("feedback", "Thin").put("suggestedAnswer", "Expand")
                .put("dimensions", dimsJson(50, 60, 70, 80))))
            .toString()
        val derived = parseMockInterviewReport(lowReport, listOf(questions.first()))
        assertEquals(listOf("technical", "logic"), derived.weaknesses.map { it.dimension })
        assertEquals("w1", derived.weaknesses.first().id)

        // Strict validation still rejects malformed new fields.
        val outOfRange = JSONObject(body).put("dimensions", dimsJson(101, 75, 72, 79))
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(outOfRange.toString(), questions) }
        val nonInteger = JSONObject(body).put("dimensions", dimsJson(80, 75, 72, 79).put("technical", 80.5))
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(nonInteger.toString(), questions) }
        val duplicateWeakness = JSONObject(body).put("weaknesses", JSONArray()
            .put(JSONObject().put("id", "w1").put("dimension", "logic").put("label", "A").put("evidence", "B"))
            .put(JSONObject().put("id", "w1").put("dimension", "logic").put("label", "C").put("evidence", "D")))
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(duplicateWeakness.toString(), questions) }
        val unknownDimension = JSONObject(body).put("weaknesses", JSONArray()
            .put(JSONObject().put("id", "w1").put("dimension", "charisma").put("label", "A").put("evidence", "B")))
        assertThrows(IllegalArgumentException::class.java) { parseMockInterviewReport(unknownDimension.toString(), questions) }
    }

    @Test
    fun scoreDimensionParserRejectsOutOfRangeAndAcceptsBoundaryValues() {
        val questions = listOf(MockInterviewQuestion("q1", "Question 1", "technical"))
        fun report(overallDims: JSONObject, answerDims: JSONObject): String = JSONObject()
            .put("overallScore", 80)
            .put("summary", "Solid")
            .put("strengths", JSONArray().put("Clear"))
            .put("improvements", JSONArray().put("Add metrics"))
            .put("dimensions", overallDims)
            .put("answers", JSONArray().put(JSONObject()
                .put("questionId", "q1")
                .put("score", 80)
                .put("feedback", "Good")
                .put("suggestedAnswer", "Better")
                .put("dimensions", answerDims)))
            .toString()

        // Overall dimensions: -1 and 101 are rejected on every dimension.
        listOf(
            dimsJson(technical = -1),
            dimsJson(logic = -1),
            dimsJson(communication = -1),
            dimsJson(jobFit = -1),
            dimsJson(technical = 101),
            dimsJson(logic = 101),
            dimsJson(communication = 101),
            dimsJson(jobFit = 101),
        ).forEach { dims ->
            assertThrows(IllegalArgumentException::class.java) {
                parseMockInterviewReport(report(dims, dimsJson()), questions)
            }
        }
        // Per-question dimensions: -1 and 101 are rejected on every dimension.
        listOf(
            dimsJson(technical = -1),
            dimsJson(logic = -1),
            dimsJson(communication = -1),
            dimsJson(jobFit = -1),
            dimsJson(technical = 101),
            dimsJson(logic = 101),
            dimsJson(communication = 101),
            dimsJson(jobFit = 101),
        ).forEach { dims ->
            assertThrows(IllegalArgumentException::class.java) {
                parseMockInterviewReport(report(dimsJson(), dims), questions)
            }
        }
        // Boundary values 0 and 100 are accepted for both overall and per-question dimensions.
        val zero = parseMockInterviewReport(report(dimsJson(0, 0, 0, 0), dimsJson(0, 0, 0, 0)), questions)
        assertEquals(dimensions(0, 0, 0, 0), zero.dimensions)
        assertEquals(dimensions(0, 0, 0, 0), zero.answers.single().dimensions)
        val hundred = parseMockInterviewReport(report(dimsJson(100, 100, 100, 100), dimsJson(100, 100, 100, 100)), questions)
        assertEquals(dimensions(100, 100, 100, 100), hundred.dimensions)
        assertEquals(dimensions(100, 100, 100, 100), hundred.answers.single().dimensions)
    }

    @Test
    fun weaknessTrainingSessionStartsFreshWithFocusAndPreservedSettings() {
        val settings = MockInterviewSettings(role = "Android", questionCount = 5,
            interviewerRole = MockInterviewInterviewerRole.TECHNICAL,
            difficulty = MockInterviewDifficulty.SENIOR,
            pressureMode = MockInterviewPressureMode.PRESSURE,
            fullVoiceMode = true, ttsEnabled = true)
        val weakness = MockInterviewWeakness("w1", "technical", "Deep technical accuracy", "Missed cache invalidation.")
        val previous = MockInterviewSession(
            id = "old-report",
            settings = settings,
            stage = MockInterviewStage.REPORT,
            questions = listOf(MockInterviewQuestion("q1", "Old", "technical")),
            answers = mapOf("q1" to "Old answer"),
            report = MockInterviewReport(60, "s", listOf("a"), listOf("b"),
                listOf(MockInterviewAnswerReport("q1", 60, "f", "s")),
                dimensions = dimensions(50, 70, 70, 70),
                weaknesses = listOf(weakness)),
        )
        val training = mockInterviewSessionForWeaknessTraining(previous, weakness)
        assertTrue(training.id != previous.id)
        assertEquals(MockInterviewStage.GENERATING, training.stage)
        assertEquals(settings, training.settings)
        assertEquals(weakness, training.trainingFocus)
        assertTrue(training.questions.isEmpty())
        assertTrue(training.answers.isEmpty())
        assertNull(training.report)

        val generating = mockInterviewSessionForGeneration(training)
        assertEquals(training.id, generating.id)
        assertEquals(weakness, generating.trainingFocus)
        assertEquals(MockInterviewStage.GENERATING, generating.stage)
        val cancelled = sessionAfterGenerateCancelled(generating)
        assertEquals(MockInterviewStage.SETUP, cancelled.stage)
        assertEquals(weakness, cancelled.trainingFocus)
    }

    @Test
    fun promptsEmbedRoleDifficultyPressureMultiSourceAndTrainingFocus() {
        val weakness = MockInterviewWeakness("w1", "technical", "Cache invalidation", "Missed stale reads.")
        val settings = MockInterviewSettings(
            role = "Android Engineer",
            questionCount = 5,
            language = MOCK_INTERVIEW_LANG_EN,
            jobDescription = "Kotlin Compose",
            interviewerRole = MockInterviewInterviewerRole.TECHNICAL,
            difficulty = MockInterviewDifficulty.SENIOR,
            pressureMode = MockInterviewPressureMode.PRESSURE,
        )
        val context = MockInterviewContext(
            resume = "Resume facts",
            projects = "Project facts",
            jobDescription = "JD facts",
            localKnowledgeContext = "Local knowledge content",
            localKnowledgeSources = listOf(MockInterviewSourceReference("Local Doc", "Library")),
            trainingFocus = weakness,
        )
        val generation = mockInterviewGenerationPrompt(settings, context)
        assertTrue(generation.contains("senior technical interviewer"))
        assertTrue(generation.contains("Difficulty: senior"))
        assertTrue(generation.contains("pressure interview"))
        assertTrue(generation.contains("Resume deep dive"))
        assertTrue(generation.contains("Project deep dive"))
        assertTrue(generation.contains("\"source\":\"ai|resume|project|jd|knowledge|question_bank\""))
        assertTrue(generation.contains("Local knowledge content"))
        assertTrue(generation.contains("Local Doc"))
        assertTrue(generation.contains("<training_focus>"))
        assertTrue(generation.contains("Cache invalidation"))

        val parent = MockInterviewQuestion("q1", "Explain stale cache handling.", "technical")
        val followUp = mockInterviewFollowUpPrompt(settings, parent, "I added a TTL cache and invalidated on write.", context)
        assertTrue(followUp.contains("adaptive follow-up"))
        assertTrue(followUp.contains("I added a TTL cache and invalidated on write."))
        assertTrue(followUp.contains("Explain stale cache handling."))
        assertTrue(followUp.contains("pressure interview"))
        assertTrue(followUp.contains("Candidate") || followUp.contains("candidate"))

        val evaluation = mockInterviewEvaluationPrompt(settings, listOf(parent),
            mapOf("q1" to "I used a cache."), context)
        assertTrue(evaluation.contains("\"dimensions\":{\"technical\":0,\"logic\":0,\"communication\":0,\"jobFit\":0}"))
        assertTrue(evaluation.contains("\"weaknesses\""))
        assertTrue(evaluation.contains("expressionFeedback"))
        assertTrue(evaluation.contains("grammar, vocabulary, sentence structure, fluency"))
        assertTrue(evaluation.contains("Local knowledge content"))
        assertTrue(evaluation.contains("Cache invalidation"))
        assertTrue(evaluation.contains("I used a cache."))
    }

    @Test
    fun localKnowledgeContextAndSourceHelpersAreSafeAndBounded() {
        assertEquals(MockInterviewLocalKnowledge(), retrieveMockInterviewLocalKnowledge(null, MockInterviewSettings()))

        val longText = "x".repeat(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS + 500)
        val sources = listOf(
            MockInterviewSourceReference("  Doc A  ", "  Library 1 "),
            MockInterviewSourceReference("", "Library"),
        )
        val context = mockInterviewContext(
            settings = MockInterviewSettings(role = "Android"),
            resumes = emptyList(),
            projects = emptyList(),
            localKnowledgeContext = longText,
            localKnowledgeSources = sources,
        )
        assertEquals(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS, context.localKnowledgeContext.length)
        assertEquals(1, context.localKnowledgeSources.size) // blank titles are dropped before prompting
        assertEquals("Doc A", context.localKnowledgeSources.single().title)

        val reference = MockInterviewSessionCodec.cleanRagReference(MockInterviewRagReference(
            bindingKey = "k".repeat(80),
            context = "c".repeat(MAX_RAG_REFERENCE_CHARS + 10),
            sources = emptyList(),
            localSources = listOf(MockInterviewSourceReference("  Doc A  ", "  Library 1 ")) +
                List(7) { MockInterviewSourceReference("T$it", "Lib") },
            localContext = longText,
        ))
        assertEquals(64, reference.bindingKey.length)
        assertEquals(MAX_RAG_REFERENCE_CHARS, reference.context.length)
        assertEquals(5, reference.localSources.size)
        assertEquals("Doc A", reference.localSources.first().title)
        assertEquals(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS, reference.localContext.length)
        assertTrue(reference.localSources.none { it.title.isBlank() || it.origin.isBlank() })
        val blankCleaned = MockInterviewSessionCodec.cleanRagReference(MockInterviewRagReference(
            bindingKey = "k", context = "ctx", sources = emptyList(),
            localSources = listOf(MockInterviewSourceReference("", "Lib"), MockInterviewSourceReference("T", " ")),
            localContext = "local",
        ))
        assertTrue(blankCleaned.localSources.isEmpty())

        assertEquals("已采用本地知识库参考（2 条来源）。", MockInterviewLocalKnowledge("ctx", sources).notice())
        assertEquals("", MockInterviewLocalKnowledge().notice())
        assertEquals(8, MOCK_INTERVIEW_SOURCES.size)
        assertEquals("动态追问", mockInterviewQuestionSourceLabel(MOCK_INTERVIEW_SOURCE_FOLLOW_UP))
        assertEquals("题库参考", mockInterviewQuestionSourceLabel(MOCK_INTERVIEW_SOURCE_QUESTION_BANK))
        assertEquals("错题本", mockInterviewQuestionSourceLabel(MOCK_INTERVIEW_SOURCE_STUDY_BOOK))
    }

    @Test
    fun uiVoiceStateDerivesSpeakingListeningFallbackAndSafeCapabilities() {
        val question = MockInterviewUiQuestion("q1", "Question", source = MOCK_INTERVIEW_SOURCE_PROJECT)
        val base = MockInterviewUiState(
            stage = MockInterviewUiStage.ANSWERING,
            questions = listOf(question),
            settings = MockInterviewUiSettings(fullVoiceMode = true, ttsEnabled = true),
        )
        assertFalse(question.isFollowUp)
        assertTrue(base.copy(questions = listOf(question.copy(parentQuestionId = "root"))).currentQuestion!!.isFollowUp)
        assertTrue(base.canSpeakQuestion)
        assertFalse(base.canInterruptSpeaking)

        val speaking = base.copy(voicePhase = MockInterviewVoicePhase.SPEAKING)
        assertTrue(speaking.isSpeaking)
        assertFalse(speaking.canSpeakQuestion)
        assertTrue(speaking.canInterruptSpeaking)
        assertFalse(speaking.copy(stage = MockInterviewUiStage.SETUP).canInterruptSpeaking)

        val listening = base.copy(voicePhase = MockInterviewVoicePhase.LISTENING)
        assertTrue(listening.isListening)
        assertTrue(listening.canSpeakQuestion)

        val listeningRecording = listening.copy(
            recording = MockInterviewRecordingState(status = MockInterviewRecordingStatus.RECORDING),
        )
        assertFalse(listeningRecording.canSpeakQuestion)

        val fallback = base.copy(voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK)
        assertTrue(fallback.isVoiceFallback)
        assertFalse(fallback.isSpeaking)
        assertFalse(fallback.canInterruptSpeaking)

        val noQuestion = base.copy(questions = emptyList())
        assertFalse(noQuestion.canSpeakQuestion)

        val settings = MockInterviewUiSettings()
        assertEquals(MockInterviewInterviewerRole.TECHNICAL, settings.interviewerRole)
        assertEquals(MockInterviewDifficulty.INTERMEDIATE, settings.difficulty)
        assertEquals(MockInterviewPressureMode.NORMAL, settings.pressureMode)
        assertFalse(settings.fullVoiceMode)
        assertTrue(settings.ttsEnabled)
    }

    @Test
    fun uiReportAndQuestionDtoExposeNewFieldsWithBackwardDefaults() {
        val legacyQuestion = MockInterviewUiQuestion("q1", "Text")
        assertEquals(MOCK_INTERVIEW_SOURCE_AI, legacyQuestion.source)
        assertNull(legacyQuestion.parentQuestionId)

        val report = MockInterviewUiReport(
            overallScore = 80,
            summary = "s",
            strengths = listOf("a"),
            improvements = listOf("b"),
            answers = listOf(MockInterviewUiAnswerReport("q1", 80, "f", "s")),
            dimensions = dimensions(),
            weaknesses = listOf(MockInterviewWeakness("w1", "logic", "L", "E")),
        )
        assertEquals(dimensions(), report.dimensions)
        assertEquals(1, report.weaknesses.size)
        assertEquals("", report.answers.single().expressionFeedback)
        assertNull(report.answers.single().dimensions)
        assertEquals("q1", report.answerFor("q1")?.questionId)
        assertNull(report.answerFor("missing"))
    }
}
