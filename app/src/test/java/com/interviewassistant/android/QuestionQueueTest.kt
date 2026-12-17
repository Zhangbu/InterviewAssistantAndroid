package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test

class QuestionQueueTest {
    @Test fun startsAfterCurrentFinalAndNeverReplays() {
        val queue = QuestionQueue()
        queue.baseline(2)
        queue.collect(listOf("old", "older"), 2)
        assertNull(queue.next())
        queue.collect(listOf("older", "Why?"), 3)
        assertEquals("Why?", queue.next())
        queue.collect(listOf("older", "Why?"), 3)
        assertNull(queue.next())
    }
    @Test fun queuesFollowupsInOrderAndSkipsFiller() {
        val queue = QuestionQueue()
        queue.collect(listOf("嗯", "Explain indexes", "Why?", "okay."), 4)
        assertEquals(2, queue.size)
        assertEquals("Explain indexes", queue.next())
        assertEquals("Why?", queue.next())
    }
    @Test fun pauseResumeDropsPendingAndPausedFinals() {
        val queue = QuestionQueue()
        queue.collect(listOf("first"), 1)
        queue.baseline(3)
        queue.collect(listOf("first", "paused", "paused too", "How would you test this"), 4)
        assertEquals("How would you test this", queue.next())
        assertNull(queue.next())
    }
    @Test fun boundedTranscriptUsesCountNotTextDeduplication() {
        val queue = QuestionQueue()
        queue.baseline(40)
        queue.collect(listOf("Why?", "Why?"), 42)
        assertEquals("Why?", queue.next())
        assertEquals("Why?", queue.next())
    }
    @Test fun recognizesChineseAndEnglishPromptsWithoutQuestionMark() {
        listOf("为什么选择 Redis", "你会如何处理缓存穿透", "那索引呢", "请用 Java 实现二分查找", "说说你的项目",
            "How would you diagnose this", "Could you explain the tradeoffs", "Please describe your project",
            "Explain indexes", "And why", "What about failures", "Continue").forEach {
            assertTrue("Should recognize: $it", isUsefulQuestion(it))
        }
    }

    @Test fun recognizesOrdinaryMandarinPromptsWithoutQuestionMarks() {
        listOf("我们想了解一下你是如何处理线上故障的", "请结合一个实际案例谈谈你的设计思路",
            "介绍一下你在上个项目中的职责", "如果让你重新设计这个系统你会怎么做").forEach {
            assertTrue("Should recognize ordinary spoken prompt: $it", isUsefulQuestion(it))
        }
    }

    @Test fun recognizesSpokenTechnicalComparisonsWithoutQuestionMarks() {
        listOf(
            "Spring Boot跟Spring的区别。",
            "MySQL和Redis的区别。",
            "Spring Boot与Spring有什么不同。",
            "比较一下 MySQL 和 Redis。",
            "这两种缓存方案有什么差异。",
        ).forEach { phrase ->
            assertTrue("Should recognize comparison prompt: $phrase", isUsefulQuestion(phrase))
        }
    }

    @Test fun comparisonCueDoesNotTurnReportedStatementsIntoQuestions() {
        listOf(
            "我知道二者区别。",
            "刚才讨论过区别。",
            "我知道 Spring Boot 跟 Spring 的区别。",
            "MySQL 和 Redis 都用过。",
            "Spring Boot 用于构建服务。",
        ).forEach { phrase ->
            assertFalse("Should not auto-submit reported or declarative speech: $phrase", isUsefulQuestion(phrase))
        }
    }

    @Test fun recognizesQuestionClauseAtEndOfMultiSentenceFinalWithoutSubmittingNarrationAlone() {
        val queue = QuestionQueue()
        queue.collectCorrected(listOf("我们之前讨论过缓存。Spring Boot跟Spring的区别。"), 1, "Spring Boot")
        assertEquals(1, queue.size)
        val submitted = queue.next().orEmpty()
        assertEquals("我们之前讨论过缓存。Spring Boot跟Spring的区别。", submitted)

        queue.collectCorrected(
            listOf("我们之前讨论过缓存。Spring Boot跟Spring的区别。", "刚才讨论过区别。"),
            2,
            "Spring Boot",
        )
        assertNull(queue.next())
    }

    @Test fun recognizesEnglishTopicPromptsAndDoesNotReplayThemAsDuplicates() {
        val queue = QuestionQueue()
        queue.collect(listOf("What type is string?"), 1)
        assertEquals("What type is string?", queue.next())

        val topicPrompt = "Principles of Hahma."
        queue.collect(listOf("What type is string?", topicPrompt), 2)
        assertEquals(topicPrompt, queue.next())
        assertNull(queue.next())

        queue.collect(listOf("What type is string?", topicPrompt, topicPrompt), 3)
        assertNull(queue.next())

        listOf(
            "We discussed the principles of HashMap.",
            "I explained the principles of HashMap.",
            "The principles of HashMap are important.",
        ).forEach {
            assertFalse("Should not auto-submit reported speech: $it", isUsefulQuestion(it))
        }
    }

    @Test fun englishTopicPromptStillHonorsSelfSpeakerSkipAndExplicitRecovery() {
        val queue = QuestionQueue()
        val result = queue.collectCorrected(
            finals = listOf("Principles of HashMap."),
            count = 1,
            contextHints = "",
            speakers = listOf(SpeakerIdentity.SELF),
            skipSelfSpeaker = true,
        )

        assertEquals(SpeechDecision.SELF_SPEAKER_SKIPPED, result.single().decision)
        assertNull(queue.next())
        assertEquals("Principles of HashMap.", queue.confirmSkippedSelfCandidate(1)?.correctedText)
        assertEquals("Principles of HashMap.", queue.next())
    }

    @Test fun freshEnglishTopicPromptRecoversAfterPreviousRequestFailure() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val calls = mutableListOf<String>()
        dispatcher.collect(
            transcript = TranscriptState(active = true, finalized = listOf("What type is string?"), finalizedCount = 1),
            autoAssist = true,
            contextHints = "",
            isGenerating = { false },
            submitAnswer = { calls += it },
        )
        dispatcher.onAnswerFailed()

        dispatcher.collect(
            transcript = TranscriptState(
                active = true,
                finalized = listOf("What type is string?", "Principles of HashMap."),
                finalizedCount = 2,
            ),
            autoAssist = true,
            contextHints = "",
            isGenerating = { false },
            canSubmit = { false },
            submitAnswer = { calls += it },
        )

        assertEquals(listOf("What type is string?", "Principles of HashMap."), calls)
        assertTrue(dispatcher.recentEvents().any { it.kind == AutoQuestionEventKind.RECOVERED_AFTER_ERROR })
    }

    @Test fun englishTopicPromptDispatchesAsANewQuestionAfterThePreviousAnswer() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val calls = mutableListOf<String>()
        var generating = false

        dispatcher.collect(
            transcript = TranscriptState(active = true, finalized = listOf("What type is string?"), finalizedCount = 1),
            autoAssist = true,
            contextHints = "",
            isGenerating = { generating },
            submitAnswer = { calls += it; generating = true },
        )
        assertEquals(listOf("What type is string?"), calls)

        generating = false
        dispatcher.collect(
            transcript = TranscriptState(
                active = true,
                finalized = listOf("What type is string?", "Principles of HashMap."),
                finalizedCount = 2,
            ),
            autoAssist = true,
            contextHints = "",
            isGenerating = { generating },
            submitAnswer = { calls += it; generating = true },
        )

        assertEquals(listOf("What type is string?", "Principles of HashMap."), calls)
    }

    @Test fun transcriptStoreFinalDrainsThroughTheQueueIntoOneFakeAnswerCall() {
        TranscriptStore.clear()
        val initialCount = TranscriptStore.state.value.finalizedCount
        val generation = TranscriptStore.begin()
        val queue = QuestionQueue().apply { baseline(initialCount) }
        val dispatcher = TranscriptQuestionDispatcher(queue)
        var generating = false
        val answerCalls = mutableListOf<String>()
        val fakeAnswer: (String) -> Unit = { question -> answerCalls += question; generating = true }

        TranscriptStore.update(generation) {
            it.copy(active = true, finalized = listOf("Spring Boot跟Spring的区别。"), finalizedCount = initialCount + 1)
        }
        dispatcher.collect(TranscriptStore.state.value, true, "Spring Boot", { generating }, submitAnswer = fakeAnswer)

        assertEquals(1, answerCalls.size)
        assertTrue(answerCalls.single().contains("Spring Boot跟Spring的区别。"))

        TranscriptStore.update(generation) { it.copy(partial = "Spring Boot跟Spring的区别。") }
        dispatcher.collect(TranscriptStore.state.value, true, "Spring Boot", { generating }, submitAnswer = fakeAnswer)
        assertEquals(1, answerCalls.size)

        TranscriptStore.update(generation) { it.copy(partial = "", finalizedCount = initialCount + 1) }
        dispatcher.collect(TranscriptStore.state.value, true, "Spring Boot", { generating }, submitAnswer = fakeAnswer)
        assertEquals(0, queue.size)

        TranscriptStore.update(generation) {
            it.copy(finalized = it.finalized + "MySQL和Redis的区别。", finalizedCount = initialCount + 2)
        }
        dispatcher.collect(TranscriptStore.state.value, true, "MySQL Redis", { generating }, submitAnswer = fakeAnswer)
        assertEquals(1, queue.size)
        generating = false
        dispatcher.drain({ generating }, submitAnswer = fakeAnswer)
        assertEquals(2, answerCalls.size)
        assertTrue(answerCalls.last().contains("MySQL和Redis的区别。"))

        TranscriptStore.update(generation) {
            it.copy(finalized = it.finalized + "Spring Boot跟Spring的区别。", finalizedCount = initialCount + 3)
        }
        dispatcher.collect(TranscriptStore.state.value, false, "Spring Boot", { generating }, submitAnswer = fakeAnswer)
        assertEquals(2, answerCalls.size)
        assertEquals(0, queue.size)
    }

    @Test fun firstSpokenJucPromptSubmitsExactlyOnce() {
        val queue = QuestionQueue()
        val finals = listOf("聊一聊什么是 JUC。")
        queue.collectCorrected(finals, 1, "")
        assertEquals(finals.single(), queue.next())
        queue.collectCorrected(finals, 1, "")
        assertNull(queue.next())
    }

    @Test fun confirmedVocabularyCorrectionOnlyChangesTheQueuedCopyAndPreservesRawTranscript() {
        val entry = TechnicalVocabularyEntry(
            id = "user:redis",
            term = "Redis",
            category = TechnicalVocabularyCategory.DATABASE,
            source = TechnicalVocabularySource.USER,
            status = TechnicalVocabularyStatus.ACTIVE,
            aliases = listOf(TechnicalVocabularyAlias(
                text = "radis",
                matchKind = AliasMatchKind.PHONETIC_OR_FUZZY,
                confirmedByUser = true,
                requiresTechnicalContext = true,
            )),
        )
        val raw = "radis缓存的区别是什么。"
        val transcript = TranscriptState(active = true, finalized = listOf(raw), finalizedCount = 1)
        val queue = QuestionQueue().apply { baseline(0) }

        queue.collectCorrected(transcript.finalized, transcript.finalizedCount, "Redis 数据库", listOf(entry))

        assertEquals(raw, transcript.finalized.single())
        assertEquals("Redis缓存的区别是什么。", queue.next())
    }

    @Test fun topicFirstInterrogativeIsRecognizedWithoutQuestionMark() {
        assertTrue(isUsefulQuestion("Java JUC 是什么。"))
        assertFalse(isUsefulQuestion("我知道 Java JUC 是什么。"))
        assertFalse(isUsefulQuestion("先聊一聊，大家今天都到了。"))
    }
    @Test fun statementsAndAcknowledgmentsDoNotTriggerRequests() {
        listOf("我们主要使用 Java 和 MySQL", "你刚才提到了缓存", "这个项目需要高可用", "面试现在开始",
            "I work on the payments team", "We use Redis for caching", "You mentioned indexes", "That makes sense", "Thanks.", "嗯").forEach {
            assertFalse("Should wait: $it", isUsefulQuestion(it))
        }
    }
    @Test fun backgroundWaitsForQuestionAndIsUsedOnce() {
        val queue = QuestionQueue()
        queue.collect(listOf("We handle payments at high volume"), 1)
        assertEquals(0, queue.size)
        queue.collect(listOf("We handle payments at high volume", "How would you scale it"), 2)
        val question = queue.next()!!
        assertTrue(question.contains("We handle payments at high volume"))
        assertTrue(question.endsWith("Question: How would you scale it"))
        queue.collect(listOf("Why?"), 3)
        assertEquals("Why?", queue.next())
    }
    @Test fun retrievalRequestContainsOnlyQuestionNotSensitiveSpokenBackground() {
        val queue = QuestionQueue()
        queue.collect(listOf("PRIVATE_MEDICAL_DETAIL from candidate"), 1)
        queue.collect(listOf("PRIVATE_MEDICAL_DETAIL from candidate", "What is your design?"), 2)
        val bundledQuestion = queue.next()!!
        val request = RemoteQuestionLibrary.request(bundledQuestion, "https://rag.example.invalid")
        val body = okio.Buffer().also { request.body!!.writeTo(it) }

        val json = org.json.JSONObject(body.readUtf8())
        assertEquals("What is your design?", json.getString("question"))
        assertFalse(json.toString().contains("PRIVATE_MEDICAL_DETAIL"))
        assertTrue(bundledQuestion.contains("PRIVATE_MEDICAL_DETAIL"))
    }
    @Test fun boundedBackgroundAndManualCorrectionBypassClassifier() {
        val queue = QuestionQueue()
        queue.collect(listOf("old background", "a".repeat(500), "second context", "third context"), 4)
        assertNull(queue.next())
        queue.enqueue("Correction: discuss the other service")
        val question = queue.next()!!
        assertFalse(question.contains("old background"))
        assertFalse(question.contains("a".repeat(401)))
        assertTrue(question.endsWith("Question: Correction: discuss the other service"))
        queue.collect(listOf("discarded context"), 5)
        queue.baseline(5)
        queue.enqueue("manual correction")
        assertEquals("manual correction", queue.next())
    }
}
