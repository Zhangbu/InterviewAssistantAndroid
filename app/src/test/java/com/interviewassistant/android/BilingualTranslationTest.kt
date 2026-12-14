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
}
