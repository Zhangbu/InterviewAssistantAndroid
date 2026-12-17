package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualTranslationTest {
    @Test
    fun detectsEnglishQuestionsAndExcludesChineseOrMixedChineseQuestions() {
        assertTrue(BilingualTranslation.isEnglishQuestion("How does garbage collection work in JVM?"))
        assertTrue(BilingualTranslation.isEnglishQuestion("Explain the trade-offs between Redis and Memcached."))
        assertTrue(BilingualTranslation.isEnglishQuestion("Why?"))
        assertTrue(BilingualTranslation.isEnglishQuestion("<spoken_background>\nWe use Kafka.\n</spoken_background>\nQuestion: How do you guarantee ordering?"))

        assertFalse(BilingualTranslation.isEnglishQuestion("Redis 和 MySQL 有什么区别？"))
        assertFalse(BilingualTranslation.isEnglishQuestion("请解释 Java JUC 线程池的核心参数"))
        assertFalse(BilingualTranslation.isEnglishQuestion("为什么选择 Spring Boot"))
    }

    @Test
    fun embedsFirstLineTranslationRuleInExistingSinglePromptWithoutExtraRequest() {
        val withTranslation = interviewPrompt(
            resume = "Resume",
            jd = "JD",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = true,
        )
        assertTrue(withTranslation.contains(BilingualTranslation.HEADER_TAG))
        assertTrue(withTranslation.contains("Simplified Chinese"))

        val withoutTranslation = interviewPrompt(
            resume = "Resume",
            jd = "JD",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = false,
        )
        assertFalse(withoutTranslation.contains(BilingualTranslation.HEADER_TAG))
    }

    @Test
    fun parsesStreamingFirstLineTranslationCleanlyAndFallsBackSafely() {
        // Streaming partial header tag does not leak raw bracket prefix into answer body
        val step1 = BilingualTranslation.parseStreamingResponse("[中文", expectTranslationHeader = true, isFinal = false)
        assertTrue(step1.waitingForHeaderLine)
        assertEquals("", step1.answerBody)

        // Streaming partial translation line
        val step2 = BilingualTranslation.parseStreamingResponse("[中文释义] JVM 中的垃圾回收", expectTranslationHeader = true, isFinal = false)
        assertEquals("JVM 中的垃圾回收", step2.questionTranslation)
        assertEquals("", step2.answerBody)

        // Complete response with blank line separator
        val full = "[中文释义] JVM 中的垃圾回收是如何工作的？\n\nI would explain generational GC first.\n- Point 1.\n- Point 2.\n- Point 3."
        val parsed = BilingualTranslation.parseStreamingResponse(full, expectTranslationHeader = true, isFinal = true)
        assertEquals("JVM 中的垃圾回收是如何工作的？", parsed.questionTranslation)
        assertEquals("I would explain generational GC first.\n- Point 1.\n- Point 2.\n- Point 3.", parsed.answerBody)

        // Fullwidth bracket variant also works
        val variant = "【中文释义】请说明缓存穿透的处理方式\n\n我会先布隆过滤器拦截。"
        val parsedVariant = BilingualTranslation.parseStreamingResponse(variant, expectTranslationHeader = true, isFinal = true)
        assertEquals("请说明缓存穿透的处理方式", parsedVariant.questionTranslation)
        assertEquals("我会先布隆过滤器拦截。", parsedVariant.answerBody)

        // Fallback when model ignores first-line rule: preserve full answer untouched!
        val plain = "I would measure latency first.\n- Check p95.\n- Check cache.\n- Check DB."
        val fallback = BilingualTranslation.parseStreamingResponse(plain, expectTranslationHeader = true, isFinal = true)
        assertEquals("", fallback.questionTranslation)
        assertEquals(plain, fallback.answerBody)
    }

    @Test
    fun bil01AndBil10LanguageModesClassifyPureAndMixedQuestionsWithoutMisclassifyingChineseTechTerms() {
        assertEquals(InterviewLanguageMode.ZH_CN, InterviewLanguageMode.fromWire("zh-CN"))
        assertEquals(InterviewLanguageMode.EN_US, InterviewLanguageMode.fromWire("en-US"))
        assertEquals(InterviewLanguageMode.AUTO, InterviewLanguageMode.fromWire("auto"))

        // Pure Chinese & Chinese with embedded English technical terms MUST stay zh-CN in AUTO mode!
        assertEquals(
            "zh-CN",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, "Redis 和 MySQL 有什么区别？"),
        )
        assertEquals(
            "zh-CN",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, "请解释 Kubernetes Pod 的调度流程与 OOM 排查"),
        )
        assertEquals(
            DetectedQuestionLanguage.MIXED_CHINESE_DOMINANT,
            BilingualTranslation.classifyQuestionLanguage("请说明 JVM GC 与 gRPC 超时重试的取舍"),
        )

        // Pure English & English-dominant mixed questions resolve to en-US in AUTO mode!
        assertEquals(
            "en-US",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, "How did you reduce p95 latency in your Redis pipeline?"),
        )
        assertEquals(
            DetectedQuestionLanguage.MIXED_ENGLISH_DOMINANT,
            BilingualTranslation.classifyQuestionLanguage("How did you optimize p95 latency in 订单系统?"),
        )
        assertEquals(
            "en-US",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, "How did you optimize p95 latency in 订单系统?"),
        )

        // Explicit mode overrides follow user selection (BIL-01 & BIL-10)
        assertEquals(
            "zh-CN",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.ZH_CN, "How does JVM GC work?"),
        )
        assertEquals(
            "en-US",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.EN_US, "介绍一下你的缓存架构"),
        )

        // BIL-02 question Chinese translation trigger rules
        assertTrue(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.EN_US, "Why did you choose Kafka?", bilingualTranslationEnabled = false))
        assertTrue(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.AUTO, "How did you optimize p95 latency in 订单系统?", bilingualTranslationEnabled = false))
        assertFalse(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.AUTO, "Redis 和 MySQL 有什么区别？", bilingualTranslationEnabled = true))
        assertFalse(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.ZH_CN, "Why did you choose Kafka?", bilingualTranslationEnabled = false))
        assertTrue(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.ZH_CN, "Why did you choose Kafka?", bilingualTranslationEnabled = true))
    }

    @Test
    fun englishTopicPromptUsesEnglishAnswerAndRequestsItsChineseMeaningInAutoMode() {
        val question = "Principles of HashMap."

        assertEquals(DetectedQuestionLanguage.ENGLISH, BilingualTranslation.classifyQuestionLanguage(question))
        assertEquals("en-US", BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, question))
        assertTrue(BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.AUTO, question, false))
    }

    @Test
    fun bil03Bil06Bil09PromptsReflectAllThreeEnglishSpokenStylesGroundingAndTermPreservation() {
        val simplePrompt = interviewPrompt(
            resume = "Reduced p95 latency by 38% to 42ms on Redis.",
            jd = "Backend Engineer",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = true,
            englishSpokenStyle = EnglishSpokenStyle.SIMPLE_SPOKEN,
            preserveTerms = listOf("Redis", "Kafka", "p95"),
        )
        val naturalPrompt = interviewPrompt(
            resume = "Reduced p95 latency by 38% to 42ms on Redis.",
            jd = "Backend Engineer",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = true,
            englishSpokenStyle = EnglishSpokenStyle.NATURAL,
            preserveTerms = listOf("Redis", "Kafka", "p95"),
        )
        val professionalPrompt = interviewPrompt(
            resume = "Reduced p95 latency by 38% to 42ms on Redis.",
            jd = "Backend Engineer",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = true,
            englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL,
            preserveTerms = listOf("Redis", "Kafka", "p95"),
        )

        assertTrue(simplePrompt.contains("SIMPLE SPOKEN"))
        assertTrue(naturalPrompt.contains("NATURAL"))
        assertTrue(professionalPrompt.contains("PROFESSIONAL"))
        assertTrue(simplePrompt != naturalPrompt && naturalPrompt != professionalPrompt)

        // Grounding (no fabrication) + verbatim tech term preservation
        listOf(simplePrompt, naturalPrompt, professionalPrompt).forEach { prompt ->
            assertTrue(prompt.contains("Use English"))
            assertTrue(prompt.contains("Use only supported experience, metrics, or claims from the résumé"))
            assertTrue(prompt.contains("Preserve technical terms, acronyms, abbreviations, and product/framework names verbatim"))
            assertTrue(prompt.contains("Redis, Kafka, p95"))
        }

        // Pure Chinese prompt stays unaffected by English spoken style
        val zhPrompt = interviewPrompt(
            resume = "优化 Redis p95 延迟 38%",
            jd = "后端工程师",
            language = "zh-CN",
            history = emptyList(),
            englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL,
        )
        assertTrue(zhPrompt.contains("Use Simplified Chinese"))
        assertFalse(zhPrompt.contains("English spoken style:"))
    }

    @Test
    fun bil04Bil05Bil06IncrementalParagraphExtractionFactConsistencyAndEmbeddedSplit() {
        // Streaming paragraph extraction: only completed newline-terminated paragraphs emit while streaming
        val partial1 = "I reduced p95 latency by 38% to 42ms using Redis."
        assertEquals(emptyList<String>(), BilingualTranslation.extractCompletedParagraphs(partial1, isFinal = false))

        val partial2 = "I reduced p95 latency by 38% to 42ms using Redis.\n- First, I added a local cache for 10000 QPS."
        assertEquals(
            listOf("I reduced p95 latency by 38% to 42ms using Redis."),
            BilingualTranslation.extractCompletedParagraphs(partial2, isFinal = false),
        )

        val finalAll = "$partial2\n- Second, I tuned Kafka batching to cut GC pauses by 25%."
        assertEquals(
            listOf(
                "I reduced p95 latency by 38% to 42ms using Redis.",
                "- First, I added a local cache for 10000 QPS.",
                "- Second, I tuned Kafka batching to cut GC pauses by 25%.",
            ),
            BilingualTranslation.extractCompletedParagraphs(finalAll, isFinal = true),
        )

        // Fenced code blocks stay atomic until closing fence
        val withOpenCode = "Approach: use sliding window.\n```kotlin\nval x = 1\n"
        assertEquals(
            listOf("Approach: use sliding window."),
            BilingualTranslation.extractCompletedParagraphs(withOpenCode, isFinal = false),
        )
        val withClosedCode = "${withOpenCode}```"
        assertEquals(
            listOf("Approach: use sliding window.", "```kotlin\nval x = 1\n```"),
            BilingualTranslation.extractCompletedParagraphs(withClosedCode, isFinal = true),
        )

        // Fact & number consistency check (BIL-04 & BIL-06)
        val zhConsistent = "我通过 Redis 将 p95 延迟降低了 38% 至 42ms，在 10000 QPS 下将 Kafka 批处理的 GC 停顿减少了 25%。"
        assertEquals(emptySet<String>(), BilingualTranslation.missingFactsOrNumbers(finalAll, zhConsistent))
        val zhMissingMetric = "我通过 Redis 降低了延迟，并优化了 Kafka 批处理。"
        assertTrue(BilingualTranslation.missingFactsOrNumbers(finalAll, zhMissingMetric).containsAll(setOf("p95", "38%", "42ms")))

        // Translation prompt enforces numeric consistency & term preservation
        val trPrompt = BilingualTranslation.chineseFollowUpTranslationPrompt(listOf("OkHttp", "SenseVoice"))
        assertTrue(trPrompt.contains("100% factual and numerical consistency"))
        assertTrue(trPrompt.contains("OkHttp, SenseVoice"))

        // Optional inline [中文回答] split works cleanly
        val inline = "[中文释义] 如何优化延迟？\n\nI used Redis to cut p95 by 38%.\n\n[中文回答]\n我用 Redis 把 p95 降低了 38%。"
        val split = BilingualTranslation.parseStreamingResponse(inline, expectTranslationHeader = true, isFinal = true)
        assertEquals("如何优化延迟？", split.questionTranslation)
        assertEquals("I used Redis to cut p95 by 38%.", split.answerBody)
        assertEquals("我用 Redis 把 p95 降低了 38%。", split.embeddedChineseAnswer)
    }

    @Test
    fun bil08HistoryStorageExportsBackupAndPrivacyGuardsPreserveBilingualAndSeparateCandidate() {
        val dir = java.io.File.createTempFile("bil08-his-", "").apply {
            delete()
            mkdirs()
        }
        try {
            val now = 1_799_000_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(company = "GlobalTech", position = "Staff Engineer", round = "System Design", language = "auto", persistImmediately = true).getOrThrow()
            val tok = ctrl.captureLiveWriteToken()!!
            val turnId = "turn-bil-1"
            assertTrue(
                ctrl.recordLiveTurnDetailed(
                    token = tok,
                    turn = HistoryTurnRecord(
                        id = turnId,
                        timestampEpochMs = now + 1_000L,
                        question = "How did you reduce p95 latency on Redis?",
                        questionTranslation = "你是如何降低 Redis 的 p95 延迟的？",
                        aiSuggestedAnswer = "I cut Redis p95 latency by 38% to 42ms.",
                        aiSuggestedAnswerChinese = "",
                        answerLanguage = "en-US",
                        englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL.wireValue,
                    ),
                    language = "en-US",
                ).isSaved,
            )

            // Late Chinese follow-up update succeeds while token is valid & does NOT touch candidateActualAnswer!
            assertTrue(
                ctrl.updateTurnAiSuggestedChinese(
                    token = tok,
                    turnId = turnId,
                    chineseAnswer = "我将 Redis 的 p95 延迟降低了 38% 至 42ms。",
                ).isSaved,
            )
            val savedTurn = ctrl.sessionById(sess.id)!!.turns.single()
            assertEquals("我将 Redis 的 p95 延迟降低了 38% 至 42ms。", savedTurn.aiSuggestedAnswerChinese)
            assertFalse("Bilingual AI suggestion MUST NEVER count as candidate actual answer", savedTurn.hasCandidateAnswerEvidence)

            // Search finds both English and Chinese AI suggestions
            assertEquals(1, InterviewHistorySearch.search(ctrl.state.value.sessions, "38% 42ms").size)
            assertEquals(1, InterviewHistorySearch.search(ctrl.state.value.sessions, "降低了 38%").size)

            // Supplement candidate actual answer separately
            assertTrue(ctrl.updateCandidateActualAnswer(sess.id, turnId, "My actual spoken answer about Redis pipeline.").isSuccess)
            val updatedSession = ctrl.sessionById(sess.id)!!

            // Markdown, PDF blocks, and JSON exports preserve bilingual AI fields & strictly separate Candidate Actual Answer!
            val mdZh = InterviewHistoryExporter.exportMarkdown(updatedSession, useChinese = true)
            assertTrue(mdZh.contains("你是如何降低 Redis 的 p95 延迟的？"))
            assertTrue(mdZh.contains("英文口述建议（专业表达）"))
            assertTrue(mdZh.contains("I cut Redis p95 latency by 38% to 42ms."))
            assertTrue(mdZh.contains("中文对照回答（AI 建议）"))
            assertTrue(mdZh.contains("我将 Redis 的 p95 延迟降低了 38% 至 42ms。"))
            assertTrue(mdZh.contains("#### 本人实际回答"))
            assertTrue(mdZh.contains("My actual spoken answer about Redis pipeline."))

            val pdfBlocks = InterviewHistoryExporter.buildPdfBlocks(updatedSession, useChinese = true)
            val pdfJoined = pdfBlocks.joinToString("\n") { it.text }
            assertTrue(pdfJoined.contains("AI 英文口述建议 · 专业表达（非本人实际作答）"))
            assertTrue(pdfJoined.contains("AI 中文对照回答（非本人实际作答）"))
            assertTrue(pdfJoined.contains("My actual spoken answer about Redis pipeline."))

            val exportedJson = InterviewHistoryExporter.exportSessionJson(updatedSession)
            assertTrue(exportedJson.contains("\"aiSuggestedAnswerChinese\""))
            assertTrue(exportedJson.contains("\"answerLanguage\": \"en-US\""))
            assertTrue(exportedJson.contains("\"englishSpokenStyle\": \"professional\""))

            // Backup export + previewRestore + idempotent merge preserves bilingual fields
            val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(listOf(updatedSession), "0.0.8", now + 2_000L).getOrThrow()
            val decoded = InterviewHistoryBackupCodec.previewRestore(backupBytes, emptyList()).getOrThrow().mergedSessions.single()
            assertEquals("我将 Redis 的 p95 延迟降低了 38% 至 42ms。", decoded.turns.single().aiSuggestedAnswerChinese)
            assertEquals("professional", decoded.turns.single().englishSpokenStyle)

            // HIS-10 privacy guards: recording OFF or session delete MUST reject late updateTurnAiSuggestedChinese!
            assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
            assertEquals(
                LiveTurnRecordStatus.PRIVACY_REJECTED,
                ctrl.updateTurnAiSuggestedChinese(tok, turnId, "关录后绝不能写入").status,
            )
            assertEquals("我将 Redis 的 p95 延迟降低了 38% 至 42ms。", ctrl.sessionById(sess.id)!!.turns.single().aiSuggestedAnswerChinese)

            assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
            assertTrue(ctrl.deleteSession(sess.id))
            assertEquals(
                LiveTurnRecordStatus.PRIVACY_REJECTED,
                ctrl.updateTurnAiSuggestedChinese(tok, turnId, "删除后绝不能复活").status,
            )
            assertNull("Deleted session MUST NOT be resurrected by late Chinese follow-up", ctrl.sessionById(sess.id))
            assertTrue("Unauthorized transcript timeline remains empty by default", updatedSession.transcriptTimeline.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAudit2NumericPercentageAndUnitConsistencyChecks() {
        // Exact matches & normalized unit equivalents pass
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "I cut p95 latency by 38% from 320 ms to 210 ms at 1,200 QPS (2.5x faster).",
                "我将 p95 延迟降低了 百分之 38，从 320 毫秒降至 210ms，支撑 1200 QPS（提速 2.5 倍）。",
            ).isConsistent,
        )
        // Newline after number MUST NOT falsely glue next-line leading letter as unit
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We ran 10\nsmoke checks on v2.1.",
                "我们在 v2.1 上跑了 10 次冒烟检查。",
            ).isConsistent,
        )

        // 38% -> 83% substitution MUST fail consistency check!
        val swappedPercent = BilingualTranslation.checkNumericConsistency(
            "We cut p95 latency by 38%.",
            "我们将 p95 延迟降低了 83%。",
        )
        assertFalse(swappedPercent.isConsistent)
        assertTrue(swappedPercent.missingInChinese.contains("38%"))
        assertTrue(swappedPercent.unexpectedInChinese.contains("83%"))

        // Dropped % unit MUST fail
        val droppedPercent = BilingualTranslation.checkNumericConsistency(
            "We improved throughput by 38%.",
            "我们将吞吐提升了 38。",
        )
        assertFalse(droppedPercent.isConsistent)
        assertTrue(droppedPercent.missingInChinese.contains("38%"))

        // Hallucinated extra metric MUST fail even when original 38% is present
        val hallucinated = BilingualTranslation.checkNumericConsistency(
            "We cut latency by 38%.",
            "我们将延迟降低了 38%（实际达到 83%）。",
        )
        assertFalse(hallucinated.isConsistent)
        assertTrue(hallucinated.unexpectedInChinese.contains("83%"))

        // Unit changes (ms -> s, GB -> MB, p95 -> p99, v2.1 -> v3.1) MUST fail
        assertFalse(BilingualTranslation.checkNumericConsistency("Latency was 320 ms.", "延迟为 320 s。").isConsistent)
        assertFalse(BilingualTranslation.checkNumericConsistency("Memory limit was 10 GB.", "内存上限为 10 MB。").isConsistent)
        assertFalse(BilingualTranslation.checkNumericConsistency("Tracked p95 latency.", "跟踪了 p99 延迟。").isConsistent)
        assertFalse(BilingualTranslation.checkNumericConsistency("Upgraded to v2.1.", "升级到了 v3.1。").isConsistent)
    }

    @Test
    fun completeAnswerDeliveryMarksQuestionTranslationReadyFailedOrNotNeeded() {
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        fun deliver(rawOutput: String, requestChineseTranslation: Boolean): InterviewState =
            coordinator.completeAnswerDelivery(
                completed = InterviewState(
                    language = "en-US",
                    activeAnswerEffectiveLanguage = "en-US",
                    generating = true,
                ),
                rawOutput = rawOutput,
                question = "How do you debug a latency spike?",
                displayQuestion = "How do you debug a latency spike?",
                requestChineseTranslation = requestChineseTranslation,
                historyWriteToken = null,
                turnStartedAt = 1_799_100_000_000L,
                selectedResumeName = "Resume",
                recordTurn = { _, _, _, _, _ -> LiveTurnRecordResult(LiveTurnRecordStatus.SAVED) },
                answerLanguage = "en-US",
                englishSpokenStyle = EnglishSpokenStyle.NATURAL.wireValue,
            )

        val ready = deliver(
            "[中文释义] 你如何排查延迟飙升？\n[英文简答] I would check metrics first.\n[完整回答] I would check metrics first.\n[中文回答] 我会先检查指标。",
            requestChineseTranslation = true,
        )
        assertEquals("你如何排查延迟飙升？", ready.activeQuestionTranslation)
        assertEquals(BilingualTranslationStatus.READY, ready.activeQuestionTranslationStatus)

        val failed = deliver(
            "I would check metrics first without the translation header.",
            requestChineseTranslation = true,
        )
        assertEquals("", failed.activeQuestionTranslation)
        assertEquals(BilingualTranslationStatus.FAILED, failed.activeQuestionTranslationStatus)
        assertTrue(failed.hasFailedTranslation())

        val notNeeded = deliver(
            "我会先检查监控指标。",
            requestChineseTranslation = false,
        )
        assertEquals("", notNeeded.activeQuestionTranslation)
        assertEquals(BilingualTranslationStatus.NOT_NEEDED, notNeeded.activeQuestionTranslationStatus)
        assertFalse(notNeeded.hasFailedTranslation())
    }

    @Test
    fun bilAudit3PendingTurnChineseUpdateAndSeparateBackfillRetryWithPrivacyGuards() {
        val dir = java.io.File.createTempFile("bil-audit3-", "").apply {
            delete()
            mkdirs()
        }
        try {
            val now = 1_799_100_000_000L
            val failSessionWrites = java.util.concurrent.atomic.AtomicBoolean(false)
            val ctrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dir,
                    atomicFileWriter = { file, bytes ->
                        if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw java.io.IOException("injected disk failure")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "RetryCorp",
                position = "Backend",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()
            val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })

            // 3A: Primary save fails (STORAGE_FAILED) -> late Chinese updates pendingTurns in-place -> retry writes turn ONCE with latest Chinese!
            val tok1 = ctrl.captureLiveWriteToken()!!
            failSessionWrites.set(true)
            var uiState = coordinator.completeAnswerDelivery(
                completed = InterviewState(language = "en-US", activeAnswerEffectiveLanguage = "en-US"),
                rawOutput = "I cut p95 latency by 38%.",
                question = "How did you cut latency?",
                displayQuestion = "How did you cut latency?",
                requestChineseTranslation = false,
                historyWriteToken = tok1,
                turnStartedAt = now + 1_000L,
                selectedResumeName = "ResumeA",
                recordTurn = { tok, turn, lang, res, jd ->
                    ctrl.recordLiveTurnDetailed(tok, turn, lang, res, jd)
                },
                turnId = "turn-3a",
                answerLanguage = "en-US",
                englishSpokenStyle = EnglishSpokenStyle.NATURAL.wireValue,
                answerChineseOverride = "",
            )
            assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
            assertEquals(1, uiState.unsavedHistoryTurnCount)
            assertEquals(0, coordinator.pendingChineseUpdateCount())
            assertTrue(uiState.unsavedHistoryCanRetrySave)

            // Late Chinese finishes while primary turn is still pending -> updates pending turn in-place without calling updateTurnAiSuggestedChinese!
            var separateBackfillCalls = 0
            val (updatedPending, stateAfterPendingZh) = coordinator.recordTurnChineseUpdate(
                currentState = uiState,
                controller = ctrl,
                token = tok1,
                turnId = "turn-3a",
                chineseAnswer = "我将 p95 延迟降低了 38%。",
                updateChinese = { _, _, _ ->
                    separateBackfillCalls++
                    LiveTurnRecordResult(LiveTurnRecordStatus.SAVED)
                },
            )
            assertTrue(updatedPending)
            assertEquals(0, separateBackfillCalls)
            assertEquals(1, stateAfterPendingZh.unsavedHistoryTurnCount)
            assertEquals(0, coordinator.pendingChineseUpdateCount())

            // Recover storage -> retry persists Turn 3A ONCE WITH the latest Chinese translation!
            failSessionWrites.set(false)
            val (retry3aOk, stateAfterRetry3a) = coordinator.retryPendingSaves(ctrl, stateAfterPendingZh)
            assertTrue(retry3aOk)
            assertEquals(LiveHistorySaveStatus.SAVED, stateAfterRetry3a.liveHistorySaveStatus)
            assertEquals(0, stateAfterRetry3a.unsavedHistoryTurnCount)
            val persistedAfter3a = ctrl.sessionById(sess.id)!!
            assertEquals(1, persistedAfter3a.turns.size)
            assertEquals("turn-3a", persistedAfter3a.turns.single().id)
            assertEquals("我将 p95 延迟降低了 38%。", persistedAfter3a.turns.single().aiSuggestedAnswerChinese)

            // 3B: Primary save SUCCEEDS -> separate Chinese backfill hits STORAGE_FAILED -> queued & deduplicated -> idempotent retry without duplicating turn!
            val tok2 = ctrl.captureLiveWriteToken()!!
            uiState = coordinator.completeAnswerDelivery(
                completed = stateAfterRetry3a,
                rawOutput = "We added Redis caching for 10000 QPS.",
                question = "How did you handle scale?",
                displayQuestion = "How did you handle scale?",
                requestChineseTranslation = false,
                historyWriteToken = tok2,
                turnStartedAt = now + 2_000L,
                selectedResumeName = "ResumeA",
                recordTurn = { tok, turn, lang, res, jd ->
                    ctrl.recordLiveTurnDetailed(tok, turn, lang, res, jd)
                },
                turnId = "turn-3b",
                answerLanguage = "en-US",
                englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL.wireValue,
                answerChineseOverride = "",
            )
            assertEquals(LiveHistorySaveStatus.SAVED, uiState.liveHistorySaveStatus)
            assertEquals(2, ctrl.sessionById(sess.id)!!.turns.size)

            failSessionWrites.set(true)
            val (saved1, failState1) = coordinator.recordTurnChineseUpdate(
                currentState = uiState,
                controller = ctrl,
                token = tok2,
                turnId = "turn-3b",
                chineseAnswer = "第一段：我们为 10000 QPS 增加了 Redis 缓存。",
                updateChinese = { tok, tid, zh -> ctrl.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertFalse(saved1)
            assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, failState1.liveHistorySaveStatus)
            assertEquals(1, failState1.unsavedHistoryTurnCount)
            assertEquals(1, coordinator.pendingChineseUpdateCount())
            assertTrue(failState1.unsavedHistoryCanRetrySave)

            // Second paragraph update while still failing deduplicates by turnId (still count == 1, latest Chinese wins!)
            val (saved2, failState2) = coordinator.recordTurnChineseUpdate(
                currentState = failState1,
                controller = ctrl,
                token = tok2,
                turnId = "turn-3b",
                chineseAnswer = "第一段：我们为 10000 QPS 增加了 Redis 缓存。\n第二段：并配置了降级策略。",
                updateChinese = { tok, tid, zh -> ctrl.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertFalse(saved2)
            assertEquals(1, failState2.unsavedHistoryTurnCount)
            assertEquals(1, coordinator.pendingChineseUpdateCount())

            // Recover storage -> retry writes Chinese ONLY (no duplicate turn!) and repeated retry is idempotent!
            failSessionWrites.set(false)
            val (retry3bOk, stateAfterRetry3b) = coordinator.retryPendingSaves(ctrl, failState2)
            assertTrue(retry3bOk)
            assertEquals(LiveHistorySaveStatus.SAVED, stateAfterRetry3b.liveHistorySaveStatus)
            assertEquals(0, stateAfterRetry3b.unsavedHistoryTurnCount)
            assertEquals(0, coordinator.pendingChineseUpdateCount())
            val turnsAfter3b = ctrl.sessionById(sess.id)!!.turns
            assertEquals("Retry MUST NOT duplicate turns", 2, turnsAfter3b.size)
            assertEquals(
                "第一段：我们为 10000 QPS 增加了 Redis 缓存。\n第二段：并配置了降级策略。",
                turnsAfter3b.first { it.id == "turn-3b" }.aiSuggestedAnswerChinese,
            )
            // Idempotent second retry
            val (retryAgainOk, _) = coordinator.retryPendingSaves(ctrl, stateAfterRetry3b)
            assertTrue(retryAgainOk)
            assertEquals(2, ctrl.sessionById(sess.id)!!.turns.size)

            // 3C: Privacy revocation (recording OFF -> ON) immediately purges pending Chinese backfill & blocks retry!
            failSessionWrites.set(true)
            val (_, failForRevoke) = coordinator.recordTurnChineseUpdate(
                currentState = stateAfterRetry3b,
                controller = ctrl,
                token = tok2,
                turnId = "turn-3b",
                chineseAnswer = "撤权前待补写内容-MUST-NOT-WRITE",
                updateChinese = { tok, tid, zh -> ctrl.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertEquals(1, coordinator.pendingChineseUpdateCount())
            failSessionWrites.set(false)
            assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
            val reconciledOff = coordinator.reconcile(ctrl, failForRevoke)
            assertEquals(0, coordinator.pendingChineseUpdateCount())
            assertEquals(0, reconciledOff.unsavedHistoryTurnCount)
            assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
            // Even calling update directly with stale token after OFF->ON MUST be PRIVACY_REJECTED!
            assertEquals(
                LiveTurnRecordStatus.PRIVACY_REJECTED,
                ctrl.updateTurnAiSuggestedChinese(tok2, "turn-3b", "撤权后重试-MUST-NOT-WRITE").status,
            )
            assertFalse(
                ctrl.sessionById(sess.id)!!.turns.first { it.id == "turn-3b" }.aiSuggestedAnswerChinese.contains("MUST-NOT-WRITE"),
            )

            // 3D: Session switch invalidates pending Chinese backfill (never leaks across sessions)
            val tok3 = ctrl.captureLiveWriteToken()!!
            // Create a fresh session & save turn so tok3 is valid on sess2
            val sess2 = ctrl.startNewLiveSessionDetailed(company = "Sess2", persistImmediately = true).getOrThrow()
            val tokSess2 = ctrl.captureLiveWriteToken()!!
            assertTrue(
                ctrl.recordLiveTurnDetailed(
                    tokSess2,
                    HistoryTurnRecord(id = "t-s2", timestampEpochMs = now + 3_000L, question = "Q2", aiSuggestedAnswer = "A2"),
                    "en-US",
                ).isSaved,
            )
            failSessionWrites.set(true)
            coordinator.recordTurnChineseUpdate(
                currentState = stateAfterRetry3b,
                controller = ctrl,
                token = tokSess2,
                turnId = "t-s2",
                chineseAnswer = "切场待补写-MUST-NOT-WRITE",
                updateChinese = { tok, tid, zh -> ctrl.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertEquals(1, coordinator.pendingChineseUpdateCount())
            failSessionWrites.set(false)
            // Switch to sess3 -> tokSess2 becomes invalid!
            val sess3 = ctrl.startNewLiveSessionDetailed(company = "Sess3", persistImmediately = true).getOrThrow()
            assertTrue(sess3.id != sess2.id && tok3.sessionId != sess3.id)
            coordinator.reconcile(ctrl, failForRevoke)
            assertEquals(0, coordinator.pendingChineseUpdateCount())
            assertEquals(
                LiveTurnRecordStatus.PRIVACY_REJECTED,
                ctrl.updateTurnAiSuggestedChinese(tokSess2, "t-s2", "切场后-MUST-NOT-WRITE").status,
            )
            assertEquals("", ctrl.sessionById(sess2.id)!!.turns.single().aiSuggestedAnswerChinese)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAudit5ChineseBackfillPreservesExistingAndInFlightAiReview() {
        val dir = java.io.File.createTempFile("bil-audit5-", "").apply {
            delete()
            mkdirs()
        }
        try {
            val now = 1_799_200_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "ReviewSafeCorp",
                position = "Staff Engineer",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()
            val tok = ctrl.captureLiveWriteToken()!!
            val turnId = "turn-review-1"
            assertTrue(
                ctrl.recordLiveTurnDetailed(
                    token = tok,
                    turn = HistoryTurnRecord(
                        id = turnId,
                        timestampEpochMs = now + 1_000L,
                        question = "How did you optimize Redis p95 latency?",
                        aiSuggestedAnswer = "I cut Redis p95 latency by 38% to 42ms.",
                        aiSuggestedAnswerChinese = "",
                        answerLanguage = "en-US",
                    ),
                    language = "en-US",
                ).isSaved,
            )
            assertTrue(
                ctrl.updateCandidateActualAnswer(
                    sess.id,
                    turnId,
                    "I added local caching and pipelining to reduce p95 by 38%.",
                ).isSuccess,
            )
            val reviewPayload = """
                {
                  "overallSummary": "候选人结合本地缓存与 pipelining 说明了 p95 降低 38% 的优化路径。",
                  "evidenceNotice": "已基于本人实际回答评估。",
                  "strengths": ["在 Redis p95 优化题中给出了量化结果 38%。"],
                  "gapsAndRisks": ["可进一步补充缓存一致性边界条件。"],
                  "actionItems": ["准备热点 key 击穿的口述案例。"],
                  "questionReviews": [
                    {
                      "turnId": "$turnId",
                      "evidenceStatus": "recorded",
                      "assessment": "回答紧扣 Redis p95 延迟优化并给出 38% 指标。",
                      "improvementSuggestions": ["补充压测 QPS 规模。"],
                      "followUpRecommendations": ["追问缓存雪崩防护。"]
                    }
                  ]
                }
            """.trimIndent()
            val creds = Credentials(deepSeekKey = "test-key", activeProviderId = DEEPSEEK_PROVIDER_ID)

            // 1. In-flight AI review MUST survive concurrent Chinese translation backfill (evidence unchanged)!
            var completeReview: ((Result<String>) -> Unit)? = null
            var reviewCancelled = false
            assertTrue(
                ctrl.triggerAiReview(sess.id, creds, runnerOverride = { _, _, _, onResult ->
                    completeReview = onResult
                    object : SessionReviewRequestHandle {
                        override fun cancel() {
                            reviewCancelled = true
                        }
                    }
                }),
            )
            assertTrue(
                ctrl.updateTurnAiSuggestedChinese(
                    token = tok,
                    turnId = turnId,
                    chineseAnswer = "我将 Redis 的 p95 延迟降低了 38% 至 42ms。",
                ).isSaved,
            )
            assertFalse("Chinese backfill MUST NOT cancel in-flight AI review", reviewCancelled)
            completeReview!!.invoke(Result.success(reviewPayload))
            val afterInFlight = ctrl.sessionById(sess.id)!!
            assertTrue("In-flight AI review MUST be saved when only Chinese translation was backfilled", afterInFlight.aiReview != null)
            val savedReview = afterInFlight.aiReview!!
            assertEquals("我将 Redis 的 p95 延迟降低了 38% 至 42ms。", afterInFlight.turns.single().aiSuggestedAnswerChinese)

            // 2. Subsequent Chinese translation update MUST NOT clear existing aiReview!
            assertTrue(
                ctrl.updateTurnAiSuggestedChinese(
                    token = tok,
                    turnId = turnId,
                    chineseAnswer = "我通过 Redis 优化将 p95 延迟降低了 38%，降至 42ms。",
                ).isSaved,
            )
            val afterSecondBackfill = ctrl.sessionById(sess.id)!!
            assertEquals(savedReview, afterSecondBackfill.aiReview)
            assertEquals("我通过 Redis 优化将 p95 延迟降低了 38%，降至 42ms。", afterSecondBackfill.turns.single().aiSuggestedAnswerChinese)

            // 3. Backup merge that only backfills aiSuggestedAnswerChinese MUST preserve aiReview!
            val withoutZhButReviewed = afterSecondBackfill.copy(
                turns = listOf(afterSecondBackfill.turns.single().copy(aiSuggestedAnswerChinese = "")),
            )
            val withZhNoReview = afterSecondBackfill.copy(aiReview = null)
            val merged = InterviewHistoryBackupCodec.mergeSessionIdempotently(withoutZhButReviewed, withZhNoReview)
            assertEquals(savedReview, merged.aiReview)
            assertEquals("我通过 Redis 优化将 p95 延迟降低了 38%，降至 42ms。", merged.turns.single().aiSuggestedAnswerChinese)

            // 4. Editing real evidence (candidateActualAnswer) STILL invalidates aiReview as required by HIS!
            assertTrue(
                ctrl.updateCandidateActualAnswer(
                    sess.id,
                    turnId,
                    "Changed my actual answer evidence completely.",
                ).isSuccess,
            )
            assertNull("Changing candidate actual answer MUST still invalidate stale aiReview", ctrl.sessionById(sess.id)!!.aiReview)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAudit3RestoreBlockedNonNullAndNullTokenInvariantsOnChineseBackfill() {
        val dir = java.io.File.createTempFile("bil-audit3-restore-", "").apply {
            delete()
            mkdirs()
        }
        try {
            val now = 1_799_300_000_000L
            val failRestoreWrite = java.util.concurrent.atomic.AtomicBoolean(false)
            val restoreWriteCounter = java.util.concurrent.atomic.AtomicInteger(0)
            val store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failRestoreWrite.get() &&
                        file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR &&
                        restoreWriteCounter.incrementAndGet() >= 2
                    ) {
                        throw java.io.IOException("simulated mid-restore failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            )
            val ctrl = InterviewHistoryController(store = store, nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(company = "OrigRestore", language = "en-US", persistImmediately = true).getOrThrow()
            val validTokenBeforeBlock = ctrl.captureLiveWriteToken()!!
            val turnId = "turn-restore-1"
            assertTrue(
                ctrl.recordLiveTurnDetailed(
                    token = validTokenBeforeBlock,
                    turn = HistoryTurnRecord(
                        id = turnId,
                        timestampEpochMs = now + 1_000L,
                        question = "Explain Redis eviction.",
                        aiSuggestedAnswer = "We use allkeys-lru with 10 GB cap.",
                        answerLanguage = "en-US",
                    ),
                    language = "en-US",
                ).isSaved,
            )

            // Trigger an interrupted restore so restoreRecoveryPending == true!
            val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
                listOf(
                    sess.copy(company = "UpdatedRestore", updatedAtEpochMs = now + 5_000L),
                    InterviewHistorySession(
                        id = "sess-extra-restore",
                        startedAtEpochMs = now,
                        updatedAtEpochMs = now + 4_000L,
                        turns = listOf(HistoryTurnRecord(id = "q-extra", question = "Extra Q")),
                    ),
                ),
                "0.0.8",
                now + 6_000L,
            ).getOrThrow()
            val preview = ctrl.previewBackupRestore(backupBytes).getOrThrow()
            failRestoreWrite.set(true)
            assertTrue(ctrl.applyBackupRestore(preview).isFailure)
            // Keep store failing during rollback check by reloading while blocked if rollback succeeded?
            // Note: applyBackupRestore rolls back cleanly unless rollback itself fails; verify interrupted journal case directly:
            failRestoreWrite.set(false)
            val failRollbackDir = java.io.File(dir, "interrupted-journal").apply { mkdirs() }
            val blockSessionWrites = java.util.concurrent.atomic.AtomicBoolean(false)
            val journalStore = InterviewHistoryStore(
                storageDir = failRollbackDir,
                atomicFileWriter = { file, bytes ->
                    if (blockSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw java.io.IOException("rollback blocked")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            )
            val ctrl2 = InterviewHistoryController(store = journalStore, nowProvider = { now })
            val s2 = ctrl2.startNewLiveSessionDetailed(company = "BlockedCo", language = "en-US", persistImmediately = true).getOrThrow()
            val tokBeforeBlock2 = ctrl2.captureLiveWriteToken()!!
            assertTrue(
                ctrl2.recordLiveTurnDetailed(
                    tokBeforeBlock2,
                    HistoryTurnRecord(id = "t-blk-1", timestampEpochMs = now + 1_000L, question = "Q", aiSuggestedAnswer = "A 38%"),
                    "en-US",
                ).isSaved,
            )
            // Stage an interrupted active restore journal on disk and reload ctrl2 so restoreRecoveryPending == true!
            val backup2 = InterviewHistoryBackupCodec.exportBackupBytes(
                listOf(
                    s2.copy(company = "NewCo", updatedAtEpochMs = now + 2_000L),
                    InterviewHistorySession(id = "sess-blk-extra", startedAtEpochMs = now, updatedAtEpochMs = now + 1_500L, turns = listOf(HistoryTurnRecord(id = "qe", question = "QE"))),
                ),
                "0.0.8",
                now + 3_000L,
            ).getOrThrow()
            val writes2 = java.util.concurrent.atomic.AtomicInteger(0)
            val failFailingApplyWrites = java.util.concurrent.atomic.AtomicBoolean(false)
            val failingApplyCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = failRollbackDir,
                    atomicFileWriter = { file, bytes ->
                        if (failFailingApplyWrites.get() &&
                            file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR &&
                            writes2.incrementAndGet() >= 2
                        ) {
                            throw java.io.IOException("mid-apply and rollback fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now + 3_500L },
            )
            // Capture a valid non-null token BEFORE the interrupted restore blocks storage!
            val nonNullTokenBeforeRestoreBlock = failingApplyCtrl.captureLiveWriteToken()!!
            failFailingApplyWrites.set(true)
            assertTrue(failingApplyCtrl.applyBackupRestore(failingApplyCtrl.previewBackupRestore(backup2).getOrThrow()).isFailure)
            assertTrue("Restore recovery MUST be pending after failed rollback", failingApplyCtrl.state.value.restoreRecoveryPending)

            // Non-null token captured BEFORE restore block -> Chinese backfill returns RESTORE_BLOCKED ->
            // queued in pendingChineseUpdates -> after I/O recovers, retryPendingSaves recovers restore & writes Chinese!
            val nonNullCoord = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
            val (savedBlocked, blockedState) = nonNullCoord.recordTurnChineseUpdate(
                currentState = InterviewState(language = "en-US"),
                controller = failingApplyCtrl,
                token = nonNullTokenBeforeRestoreBlock,
                turnId = "t-blk-1",
                chineseAnswer = "恢复后补写的 38% 中文对照。",
                updateChinese = { tok, tid, zh -> failingApplyCtrl.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertFalse(savedBlocked)
            assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, blockedState.liveHistorySaveStatus)
            assertEquals(1, nonNullCoord.pendingChineseUpdateCount())
            assertTrue(blockedState.unsavedHistoryCanRetrySave)

            failFailingApplyWrites.set(false)
            val (retryNonNullOk, afterNonNullRetry) = nonNullCoord.retryPendingSaves(failingApplyCtrl, blockedState)
            assertTrue(retryNonNullOk)
            assertFalse(failingApplyCtrl.state.value.restoreRecoveryPending)
            assertEquals(LiveHistorySaveStatus.SAVED, afterNonNullRetry.liveHistorySaveStatus)
            assertEquals(0, nonNullCoord.pendingChineseUpdateCount())
            assertEquals(1, failingApplyCtrl.sessionById(s2.id)!!.turns.size)
            assertEquals("恢复后补写的 38% 中文对照。", failingApplyCtrl.sessionById(s2.id)!!.turns.single().aiSuggestedAnswerChinese)

            // Now re-stage an interrupted restore journal (with newer timestamps so 2 sessions write & fail mid-restore) to test the null-token case!
            val backup3 = InterviewHistoryBackupCodec.exportBackupBytes(
                listOf(
                    s2.copy(company = "NewCo3", updatedAtEpochMs = now + 6_000L),
                    InterviewHistorySession(id = "sess-blk-extra-3", startedAtEpochMs = now, updatedAtEpochMs = now + 5_500L, turns = listOf(HistoryTurnRecord(id = "qe3", question = "QE3"))),
                ),
                "0.0.8",
                now + 6_500L,
            ).getOrThrow()
            writes2.set(0)
            failFailingApplyWrites.set(true)
            assertTrue(failingApplyCtrl.applyBackupRestore(failingApplyCtrl.previewBackupRestore(backup3).getOrThrow()).isFailure)
            assertTrue(failingApplyCtrl.state.value.restoreRecoveryPending)

            // Reload while session writes are still failing so restoreRecoveryPending stays true across restart
            blockSessionWrites.set(true)
            val blockedCtrlReloaded = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = failRollbackDir,
                    atomicFileWriter = { file, bytes ->
                        if (blockSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw java.io.IOException("still blocked")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now + 7_000L },
            )
            assertTrue(blockedCtrlReloaded.state.value.restoreRecoveryPending)

            // While restore is ALREADY blocked, captureLiveWriteToken() MUST return null!
            val nullTok = blockedCtrlReloaded.captureLiveWriteToken()
            assertNull("captureLiveWriteToken MUST return null while restore blocked", nullTok)
            val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
            val nullBlockState = coordinator.completeAnswerDelivery(
                completed = InterviewState(language = "en-US", activeAnswerEffectiveLanguage = "en-US"),
                rawOutput = "We cut latency by 38%.",
                question = "How?",
                displayQuestion = "How?",
                requestChineseTranslation = false,
                historyWriteToken = null,
                turnStartedAt = now + 4_200L,
                selectedResumeName = "",
                recordTurn = { tok, turn, lang, res, jd ->
                    blockedCtrlReloaded.recordLiveTurnDetailed(tok, turn, lang, res, jd)
                },
                turnId = "t-null-blk",
                answerLanguage = "en-US",
                answerChineseOverride = "",
            )
            assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, nullBlockState.liveHistorySaveStatus)
            assertFalse("Null-token restore-blocked turn MUST NOT be retry-writable", nullBlockState.unsavedHistoryCanRetrySave)
            // Late Chinese update with null token MUST NOT mint a token or make it retry-writable!
            val (zhUpdatedNull, afterNullZh) = coordinator.recordTurnChineseUpdate(
                currentState = nullBlockState,
                controller = blockedCtrlReloaded,
                token = null,
                turnId = "t-null-blk",
                chineseAnswer = "我们将延迟降低了 38%。",
                updateChinese = { tok, tid, zh -> blockedCtrlReloaded.updateTurnAiSuggestedChinese(tok, tid, zh) },
            )
            assertFalse(zhUpdatedNull)
            assertFalse(afterNullZh.unsavedHistoryCanRetrySave)
            assertEquals(0, coordinator.pendingChineseUpdateCount())

            // Even after storage recovers & retry clears restore block, null-token turn MUST NOT be written to disk!
            blockSessionWrites.set(false)
            val (recoveredOk, afterRecover) = coordinator.retryPendingSaves(blockedCtrlReloaded, afterNullZh)
            assertTrue(recoveredOk)
            assertFalse(blockedCtrlReloaded.state.value.restoreRecoveryPending)
            assertEquals(0, afterRecover.unsavedHistoryTurnCount)
            assertFalse(
                "Null-token turn MUST NEVER be auto-written after restore recovery",
                blockedCtrlReloaded.sessionById(s2.id)!!.turns.any { it.id == "t-null-blk" },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAuditSpelledEnglishAndChineseNumbersUnitsDuplicatesAndProseSafety() {
        // Exact audit example: "We reduced latency by thirty-eight percent."
        val en38 = "We reduced latency by thirty-eight percent."
        assertEquals(listOf("38%"), BilingualTranslation.extractNumericMetricTokens(en38))
        assertFalse("Omitted number in Chinese MUST be rejected", BilingualTranslation.checkNumericConsistency(en38, "我们降低了延迟。").isConsistent)
        assertFalse("Wrong percentage 83% MUST be rejected", BilingualTranslation.checkNumericConsistency(en38, "我们将延迟降低了 83%。").isConsistent)
        assertFalse("Wrong Chinese percentage 百分之八十三 MUST be rejected", BilingualTranslation.checkNumericConsistency(en38, "我们将延迟降低了百分之八十三。").isConsistent)
        assertTrue("38% MUST pass", BilingualTranslation.checkNumericConsistency(en38, "我们将延迟降低了 38%。").isConsistent)
        assertTrue("百分之三十八 MUST pass", BilingualTranslation.checkNumericConsistency(en38, "我们将延迟降低了百分之三十八。").isConsistent)

        // Compound numbers, hyphenated compounds, scales, decimals, and units
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We cut p95 latency from three hundred and twenty milliseconds to two hundred and ten milliseconds.",
                "我们将 p95 延迟从三百二十毫秒降至 210 ms。",
            ).isConsistent,
        )
        assertFalse(
            "Unit mismatch (milliseconds -> seconds) MUST fail",
            BilingualTranslation.checkNumericConsistency(
                "Latency dropped to three hundred and twenty milliseconds.",
                "延迟降至三百二十秒。",
            ).isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We scaled to two point five million QPS with ten gigabytes of RAM.",
                "我们用十 GB 内存支撑了二百五十万 QPS。",
            ).isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We scaled to 2.5 million QPS with 10 gigabytes of RAM.",
                "我们用 10 GB 内存支撑了 250 万 QPS。",
            ).isConsistent,
        )
        assertFalse(
            BilingualTranslation.checkNumericConsistency(
                "We scaled to two point five million QPS with ten gigabytes of RAM.",
                "我们用 10 MB 内存支撑了 250 万 QPS。",
            ).isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "A five-second timeout with a thirty-eight-percent drop and tenfold throughput, three times faster than before.",
                "5 秒超时下实现百分之三十八降幅与十倍吞吐，比之前快 3 倍。",
            ).isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "Zero point five percent error rate and one hundred percent compliance within one second.",
                "错误率 百分之零点五，在 1 秒内达到百分百合规。",
            ).isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We retried three times across three nodes.",
                "我们在三个节点上重试了三次。",
            ).isConsistent,
        )

        // Duplicate count fidelity
        val enDup = "We cut latency by thirty-eight percent and memory by thirty-eight percent."
        assertEquals(listOf("38%", "38%"), BilingualTranslation.extractNumericMetricTokens(enDup))
        assertFalse(
            "Missing second occurrence of 38% MUST fail",
            BilingualTranslation.checkNumericConsistency(enDup, "我们将延迟和内存降低了 38%。").isConsistent,
        )
        assertTrue(
            "Both occurrences preserved (38% + 百分之三十八) MUST pass",
            BilingualTranslation.checkNumericConsistency(enDup, "我们将延迟降低了 38%，内存降低了百分之三十八。").isConsistent,
        )

        // Ordinary English & Chinese prose words MUST NOT be misclassified as numbers,
        // while version numbers & real metrics remain strictly checked!
        assertEquals(
            emptyList<String>(),
            BilingualTranslation.extractNumericMetricTokens("Consistent latency often requires attention to weight and content."),
        )
        assertEquals(
            emptyList<String>(),
            BilingualTranslation.extractNumericMetricTokens("为了保证一致性，我们一般在第一阶段统一采用二进制协议，千万不要引入零散逻辑，十分稳定，还有一点需要注意。"),
        )
        val enProseAndMetrics = "One of our key zero-copy two-phase wins upgraded v2.1 to v3.2 and reduced latency by thirty-eight percent."
        assertEquals(listOf("v2.1", "v3.2", "38%"), BilingualTranslation.extractNumericMetricTokens(enProseAndMetrics))
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                enProseAndMetrics,
                "我们从 v2.1 升级到 v3.2，采用零拷贝和两阶段方案，这是核心收益之一，延迟降低了百分之三十八。",
            ).isConsistent,
        )
        assertFalse(
            "Version mismatch v2.1 -> v3.1 MUST still fail",
            BilingualTranslation.checkNumericConsistency(
                enProseAndMetrics,
                "我们从 v3.1 升级到 v3.2，延迟降低了百分之三十八。",
            ).isConsistent,
        )
    }

    @Test
    fun bilAuditContextualNumbersYearsCommasClassifiersMultipliersAndIdiomsParameterized() {
        // Positive parameterized matrix: all linguistically faithful translations MUST pass
        val shouldPass = listOf(
            // Spoken years <-> Chinese 4-digit years & Arabic years
            "In twenty twenty-four, we migrated the order cluster." to "二〇二四年，我们迁移了订单集群。",
            "In twenty twenty-four, we migrated the order cluster." to "二零二四年，我们迁移了订单集群。",
            "In twenty twenty-four, we migrated the order cluster." to "2024 年，我们迁移了订单集群。",
            "Since nineteen ninety-eight, the spec stayed backward compatible." to "自一九九八年起，该规范保持向后兼容。",
            "We launched the service in twenty oh-eight." to "我们在 2008 年上线了该服务。",
            // Comma-separated large numbers
            "We processed two thousand, five hundred events." to "我们处理了 2500 条事件。",
            "We processed two thousand, five hundred events." to "我们处理了两千五百条事件。",
            "Peak traffic hit one million, two hundred thousand, five hundred QPS." to "峰值流量达到 1200500 QPS。",
            // Countable nouns <-> Chinese classifiers (incl. 名, 种, 次, 个, 套, 项)
            "Five engineers led the migration." to "五名工程师主导了此次迁移。",
            "Five engineers led the migration." to "5 名工程师主导了此次迁移。",
            "We supported two types of storage." to "我们支持两种存储。",
            "We supported two types of storage." to "我们支持 2 种存储。",
            "We had one outage last quarter." to "上季度我们发生了一次中断。",
            "We had one outage last quarter." to "上季度我们发生了 1 次中断。",
            "We had zero outages last quarter." to "上季度我们发生了零次中断。",
            "We had zero outages last quarter." to "上季度我们发生了 0 次中断。",
            // Multipliers vs repetitions
            "The new pipeline is three times as fast." to "新流水线速度是原来的三倍。",
            "The new pipeline is three times as fast as the old one." to "新流水线比旧版快 3 倍。",
            "The new pipeline is 3 times as fast." to "新流水线快了三倍。",
            "The new design delivered three times the throughput." to "新设计带来了三倍吞吐量。",
            "We retried three times after timeout." to "超时后我们重试了三次。",
            "We retried three times after timeout." to "超时后我们重试了 3 次。",
            // Idioms, parallel numbers, year+clause separation, and English "a/an" <-> Chinese "一个/一种"
            "I added a local cache for 10000 QPS." to "我针对 10000 QPS 添加了一个本地缓存。",
            "We tested two thousand, three thousand, and five thousand QPS." to "我们测试了 2000、3000 和 5000 QPS。",
            "Latency ranged from twenty to twenty-four ms." to "延迟在 20 到 24 ms 之间波动。",
            "In two thousand, five engineers built v1.2." to "在 2000 年，五名工程师构建了 v1.2。",
            "We used unified APIs, unique instances, and zero-copy buffers without spare parts." to "我们采用统一接口、唯一实例和零拷贝缓冲，没有额外零件，这一次一次性完成了配置。",
            "We reduced latency by thirty-eight percent and memory by thirty-eight percent on v2.1." to "我们在 v2.1 上将延迟降低了 38%，并将内存降低了百分之三十八。",
        )
        shouldPass.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertTrue(
                "Expected PASS for EN='$en' <-> ZH='$zh', but got missing=${res.missingInChinese}, unexpected=${res.unexpectedInChinese}",
                res.isConsistent,
            )
        }

        // Negative parameterized matrix: wrong values, omissions, and multiplier/repetition swaps MUST fail
        val shouldReject = listOf(
            // Critical outage fact distortions & omissions
            "We had one outage last quarter." to "上季度我们发生了零次中断。",
            "We had one outage last quarter." to "上季度我们发生了零次故障。",
            "We had one outage last quarter." to "上季度我们实现了零故障。",
            "We had one outage last quarter." to "上季度我们发生了两次中断。",
            "We had one outage last quarter." to "上季度我们发生了中断。",
            "We had zero outages last quarter." to "上季度我们发生了一次中断。",
            "We had zero outages last quarter." to "上季度我们发生了中断。",
            // Year distortions & omissions
            "In twenty twenty-four, we migrated the order cluster." to "二〇二三年，我们迁移了订单集群。",
            "In twenty twenty-four, we migrated the order cluster." to "2025 年，我们迁移了订单集群。",
            "In twenty twenty-four, we migrated the order cluster." to "我们迁移了订单集群。",
            // Comma-separated large number distortions & omissions
            "We processed two thousand, five hundred events." to "我们处理了 2000 条事件。",
            "We processed two thousand, five hundred events." to "我们处理了 500 条事件。",
            "We processed two thousand, five hundred events." to "我们处理了 2600 条事件。",
            "We processed two thousand, five hundred events." to "我们处理了大量事件。",
            // Count distortions & omissions
            "Five engineers led the migration." to "三名工程师主导了此次迁移。",
            "Five engineers led the migration." to "工程师主导了此次迁移。",
            "We supported two types of storage." to "我们支持三种存储。",
            "We supported two types of storage." to "我们支持多种存储。",
            // Multiplier vs repetition confusion & omissions
            "The new pipeline is three times as fast." to "新流水线速度是原来的四倍。",
            "The new pipeline is three times as fast." to "新流水线运行了三次。",
            "The new pipeline is three times as fast." to "新流水线更快了。",
            "We retried three times after timeout." to "超时后速度提升了三倍。",
            "We retried three times after timeout." to "超时后我们重试了两次。",
            "We retried three times after timeout." to "超时后我们进行了重试。",
            // Percentages, versions, units, and duplicate count regressions
            "We reduced latency by thirty-eight percent." to "我们降低了延迟。",
            "We reduced latency by thirty-eight percent." to "我们将延迟降低了 83%。",
            "We cut latency by thirty-eight percent and memory by thirty-eight percent." to "我们将延迟和内存降低了 38%。",
            "Latency was 320 ms on v2.1." to "在 v2.1 上延迟为 320 s。",
            "Latency was 320 ms on v2.1." to "在 v3.1 上延迟为 320 ms。",
        )
        shouldReject.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertFalse(
                "Expected REJECT for EN='$en' <-> ZH='$zh', but consistency check passed!",
                res.isConsistent,
            )
        }
    }

    @Test
    fun bilAuditArticleDoesNotCancelUnrelatedQuantitiesCrossClauseAndSameClause() {
        val shouldPass = listOf(
            "We deployed a cache." to "我们部署了一个缓存。",
            "We deployed a cache." to "我们部署了缓存。",
            "We designed a tiered strategy." to "我们设计了一种分层策略。",
            "We built a monitoring suite." to "我们搭建了一套监控方案。",
            "We deployed a cache, and we had one outage." to "我们部署了一个缓存，发生了一次中断。",
            "We deployed a cache, and we had one outage." to "我们部署了缓存，发生了一次中断。",
            "We deployed one cache." to "我们部署了一个缓存。",
            "We deployed 1 cache." to "我们部署了 1 个缓存。",
        )
        shouldPass.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertTrue(
                "Expected PASS for EN='$en' <-> ZH='$zh', got missing=${res.missingInChinese}, unexpected=${res.unexpectedInChinese}",
                res.isConsistent,
            )
        }

        val shouldReject = listOf(
            // Exact audit case: a/an MUST NOT cancel fabricated "一次中断"
            "We deployed a cache." to "我们部署了缓存，发生了一次中断。",
            // Same-clause unrelated quantitative classifiers (event / headcount / duration / incident)
            "We deployed a cache." to "我们部署缓存时发生了一次中断。",
            "We deployed a cache." to "一名工程师部署了缓存。",
            "We deployed a cache." to "我们花了一年部署缓存。",
            "We deployed a cache." to "我们部署了缓存，出现了一个故障。",
            "We deployed a cache." to "我们仅一个缓存就部署完了。",
            // Arabic explicit "1" vs indefinite "a" & excess generic "一个"
            "We deployed a cache." to "我们部署了 1 个缓存。",
            "We deployed a cache." to "我们部署了一个缓存，新增了一个队列。",
            // Cross-clause & cross-sentence: earlier "a" MUST NOT license unrelated "一个" in a later clause/sentence
            "We deployed a cache, and latency dropped." to "我们部署了缓存，新增了一个模块。",
            "We deployed a cache. Latency dropped." to "我们部署了缓存。新增了一个模块。",
            // Cross-clause explicit "one" MUST NOT be masked by an earlier clause's generic "一个"
            "We deployed a cache, and we had one outage." to "我们部署了一个缓存，发生了中断。",
            // Explicit "one" omitted
            "We deployed one cache." to "我们部署了缓存。",
        )
        shouldReject.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertFalse(
                "Expected REJECT for EN='$en' <-> ZH='$zh', but consistency check passed!",
                res.isConsistent,
            )
        }
    }

    @Test
    fun bilAuditUnifiedSentenceClauseAlignmentProtectsDecimalsThousandsAndAbbreviations() {
        // Audit item 1: multi-sentence + intra-sentence comma clauses MUST catch omitted "one" (missing 1)
        val multiSentMissing = BilingualTranslation.checkNumericConsistency(
            "We deployed a cache, and we had one outage. Latency dropped.",
            "我们部署了一个缓存，发生了中断。延迟下降了。",
        )
        assertFalse("Multi-sentence intra-clause omitted 'one' MUST fail", multiSentMissing.isConsistent)
        assertEquals(listOf("1"), multiSentMissing.missingInChinese)

        // Audit item 1 positive: restoring "一次" MUST pass
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "We deployed a cache, and we had one outage. Latency dropped.",
                "我们部署了一个缓存，发生了一次中断。延迟下降了。",
            ).isConsistent,
        )

        // Audit item 1 controls preserved: single-sentence comma-clause & split two-sentence forms still report missing 1
        val singleSentControl = BilingualTranslation.checkNumericConsistency(
            "We deployed a cache, and we had one outage.",
            "我们部署了一个缓存，发生了中断。",
        )
        assertFalse(singleSentControl.isConsistent)
        assertEquals(listOf("1"), singleSentControl.missingInChinese)

        val twoSentControl = BilingualTranslation.checkNumericConsistency(
            "We deployed a cache. We had one outage.",
            "我们部署了一个缓存。发生了中断。",
        )
        assertFalse(twoSentControl.isConsistent)
        assertEquals(listOf("1"), twoSentControl.missingInChinese)

        // Audit item 2: decimals (1.5 seconds) MUST NOT break sentence splitting & cause false unexpected 1
        val decimalPass = BilingualTranslation.checkNumericConsistency(
            "A cache reduced latency by 1.5 seconds.",
            "延迟减少了 1.5 秒，得益于一个缓存。",
        )
        assertTrue(
            "Decimal 1.5 seconds MUST pass without unexpected 1, got missing=${decimalPass.missingInChinese}, unexpected=${decimalPass.unexpectedInChinese}",
            decimalPass.isConsistent,
        )
        assertTrue(
            BilingualTranslation.checkNumericConsistency(
                "A cache reduced latency by 2 seconds.",
                "延迟减少了 2 秒，得益于一个缓存。",
            ).isConsistent,
        )

        // Combined regressions: decimals + versions + thousands commas + spelled large commas + abbreviations + multi-sentence
        val combinedPass = listOf(
            "We used e.g. Redis v2.1 for 1,200 QPS, and a cache cut latency by 1.5 seconds. Throughput rose." to
                "我们用 Redis v2.1 支撑 1200 QPS，一个缓存将延迟降低了 1.5 秒。吞吐提升了。",
            "We processed two thousand, five hundred events with a queue, and we had one outage. Latency stayed at 1.5 seconds." to
                "我们用一个队列处理了 2500 条事件，发生了一次中断。延迟保持在 1.5 秒。",
            "Dr. Lin compared Redis vs. Memcached for a cache, cutting p95 by 1.5 seconds." to
                "Lin 博士对比了 Redis 与 Memcached 作为一个缓存，将 p95 降低了 1.5 秒。",
        )
        combinedPass.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertTrue(
                "Expected PASS for EN='$en' <-> ZH='$zh', got missing=${res.missingInChinese}, unexpected=${res.unexpectedInChinese}",
                res.isConsistent,
            )
        }

        // Combined negative regressions: omitted explicit "one" & unrelated cross-clause "一个" inside multi-sentence text
        val combinedMissingOne = BilingualTranslation.checkNumericConsistency(
            "We processed two thousand, five hundred events with a queue, and we had one outage. Latency stayed at 1.5 seconds.",
            "我们用一个队列处理了 2500 条事件，发生了中断。延迟保持在 1.5 秒。",
        )
        assertFalse(combinedMissingOne.isConsistent)
        assertEquals(listOf("1"), combinedMissingOne.missingInChinese)

        val combinedUnexpectedOne = BilingualTranslation.checkNumericConsistency(
            "We deployed a cache, and latency dropped by 1.5 seconds. Throughput hit 1,200 QPS.",
            "我们部署了缓存，新增了一个模块使延迟降低了 1.5 秒。吞吐达到 1200 QPS。",
        )
        assertFalse(combinedUnexpectedOne.isConsistent)
        assertEquals(listOf("1"), combinedUnexpectedOne.unexpectedInChinese)
    }

    @Test
    fun bilAuditPunctuationAgnosticExplicitQuantityTableDriven() {
        // Table-driven negative cases: ellipsis (.../……, …/…), mismatched punctuation (.../。),
        // dashes (—/——), no punctuation, mismatched segment counts, generic cross-segment,
        // omitted explicit "one cache", and quantity-range distortions MUST all fail.
        val mustReject = listOf(
            "We deployed a cache... We had one outage." to "我们部署了一个缓存……发生了中断。",
            "We deployed a cache… We had one outage." to "我们部署了一个缓存…发生了中断。",
            "We deployed a cache... We had one outage." to "我们部署了一个缓存。发生了中断。",
            "We deployed a cache — we had one outage." to "我们部署了一个缓存——发生了中断。",
            "We deployed a cache. We had one outage." to "我们部署了一个缓存。发生了中断。",
            "We deployed a cache and we had one outage." to "我们部署了一个缓存并发生了中断。",
            "We deployed a cache... We had one outage." to "我们部署了一个缓存并发生了中断。",
            "We deployed a queue... We deployed one cache." to "我们部署了一个队列……部署了缓存。",
            "We deployed a cache — latency dropped by 1.5 seconds." to "我们部署了缓存——新增了一个模块使延迟降低了 1.5 秒。",
            "We deployed one cache." to "我们部署了缓存。",
            "Latency was 10–20 ms across 1,200 QPS." to "在 1200 QPS 下延迟为 10–30 ms。",
            "We had 1–2 outages in e.g. Q3." to "例如 Q3 我们发生了 1–3 次中断。",
        )
        mustReject.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertFalse(
                "Expected REJECT for EN='$en' <-> ZH='$zh', but passed!",
                res.isConsistent,
            )
        }

        // Table-driven positive cases: restored "一次" across every punctuation pair, legitimate "一个缓存"/"缓存",
        // explicit "one cache", symmetric "one node", quantity ranges, decimals, abbreviations, and thousands.
        val mustPass = listOf(
            "We deployed a cache... We had one outage." to "我们部署了一个缓存……发生了一次中断。",
            "We deployed a cache… We had one outage." to "我们部署了一个缓存…发生了一次中断。",
            "We deployed a cache... We had one outage." to "我们部署了一个缓存。发生了一次中断。",
            "We deployed a cache — we had one outage." to "我们部署了一个缓存——发生了一次中断。",
            "We deployed a cache and we had one outage." to "我们部署了一个缓存并发生了一次中断。",
            "We deployed a cache." to "我们部署了一个缓存。",
            "We deployed a cache." to "我们部署了缓存。",
            "We deployed one cache." to "我们部署了一个缓存。",
            "We deployed one cache." to "我们部署了 1 个缓存。",
            "We deployed a cluster and one node." to "我们部署了一个集群和一个节点。",
            "A cache reduced latency by 1.5 seconds." to "延迟减少了 1.5 秒，得益于一个缓存。",
            "Latency was 10–20 ms across 1,200 QPS, e.g. Redis v2.1." to "例如 Redis v2.1 在 1200 QPS 下延迟为 10~20 毫秒。",
            "We had 1–2 outages over two thousand, five hundred runs." to "在 2500 次运行中我们发生了 1 到 2 次中断。",
        )
        mustPass.forEach { (en, zh) ->
            val res = BilingualTranslation.checkNumericConsistency(en, zh)
            assertTrue(
                "Expected PASS for EN='$en' <-> ZH='$zh', got missing=${res.missingInChinese}, unexpected=${res.unexpectedInChinese}",
                res.isConsistent,
            )
        }
    }

    @Test
    fun live14NonQuestionMarkerIsFilteredInStreamingHeaderAndFinalOutput() {
        val half = BilingualTranslation.parseStreamingResponse("[非", expectTranslationHeader = false, isFinal = false)
        assertTrue(half.awaitingMarker)
        assertFalse(half.isNonQuestion)
        assertEquals("", half.answerBody)

        val fullFinal = BilingualTranslation.parseStreamingResponse("[非问题]", expectTranslationHeader = false, isFinal = true)
        assertTrue(fullFinal.isNonQuestion)
        assertEquals("", fullFinal.answerBody)
        assertEquals("", fullFinal.shortAnswer)

        val variant = BilingualTranslation.parseStreamingResponse("  【非问题】\n多余解释", expectTranslationHeader = false, isFinal = true)
        assertTrue(variant.isNonQuestion)
        assertEquals("", variant.answerBody)
        val skipped = BilingualTranslation.parseStreamingResponse("[SKIP]", expectTranslationHeader = false, isFinal = true)
        assertTrue(skipped.isNonQuestion)

        val headerFinal = BilingualTranslation.parseStreamingResponse(
            "[中文释义] 团队建设活动\n[非问题]",
            expectTranslationHeader = true,
            isFinal = true,
        )
        assertTrue(headerFinal.isNonQuestion)
        assertEquals("", headerFinal.questionTranslation)

        val headerPartial = BilingualTranslation.parseStreamingResponse(
            "[中文释义] 团队建设活动\n[非",
            expectTranslationHeader = true,
            isFinal = false,
        )
        assertTrue(headerPartial.awaitingMarker)
        assertFalse(headerPartial.isNonQuestion)
        assertEquals("", headerPartial.answerBody)
        assertEquals("", headerPartial.questionTranslation)

        val headerPartialComplete = BilingualTranslation.parseStreamingResponse(
            "[中文释义] 团队建设活动\n[非问题]",
            expectTranslationHeader = true,
            isFinal = false,
        )
        assertTrue(headerPartialComplete.awaitingMarker)
        assertEquals("", headerPartialComplete.answerBody)

        val normal = BilingualTranslation.parseStreamingResponse(
            "[中文释义] Spring MVC 的优势\n[英文简答]Spring MVC uses a front controller.\n[完整回答]Full answer\n[中文回答]完整回答",
            expectTranslationHeader = true,
            isFinal = true,
        )
        assertFalse(normal.isNonQuestion)
        assertFalse(normal.awaitingMarker)
        assertTrue(normal.answerBody.contains("Full answer"))
        assertTrue(normal.shortAnswer.contains("front controller"))
        val inline = BilingualTranslation.parseStreamingResponse(
            "Explain how [非问题] would be used as a marker.",
            expectTranslationHeader = false,
            isFinal = true,
        )
        assertFalse(inline.isNonQuestion)
        assertTrue(inline.answerBody.contains("[非问题]"))
    }

    @Test
    fun manualRequestBypassesNonQuestionMarkerAndKeepsAnswerContent() {
        val manualFinal = BilingualTranslation.parseStreamingResponse(
            "[非问题]\n[英文简答]HashMap uses buckets.\n[完整回答]HashMap stores entries in buckets.",
            expectTranslationHeader = false,
            isFinal = true,
            allowNonQuestionMarker = false,
        )
        assertFalse(manualFinal.isNonQuestion)
        assertFalse(manualFinal.awaitingMarker)
        assertTrue(manualFinal.answerBody.contains("HashMap stores entries in buckets"))
        assertTrue(manualFinal.shortAnswer.contains("HashMap uses buckets"))

        val manualHeader = BilingualTranslation.parseStreamingResponse(
            "[中文释义] HashMap 如何工作\n[非问题] HashMap 使用桶数组。",
            expectTranslationHeader = true,
            isFinal = true,
            allowNonQuestionMarker = false,
        )
        assertFalse(manualHeader.isNonQuestion)
        assertEquals("HashMap 如何工作", manualHeader.questionTranslation)
        assertTrue(manualHeader.answerBody.contains("HashMap 使用桶数组"))

        // Even a marker-only manual response is not swallowed as an automatic skip.
        val markerOnly = BilingualTranslation.parseStreamingResponse(
            "[非问题]",
            expectTranslationHeader = false,
            isFinal = true,
            allowNonQuestionMarker = false,
        )
        assertFalse(markerOnly.isNonQuestion)
        assertEquals("", markerOnly.answerBody)
    }
}
