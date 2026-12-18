package com.interviewassistant.android

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for the v0.0.9 blocker "Chinese question answered in English".
 *
 * Root cause: `interviewPrompt` emitted the English short/full answer template even when the
 * resolved answer language was `zh-CN`, so the model received contradictory instructions
 * (`Use Simplified Chinese` plus `[英文简答]` / "Full English answer" / English sentences).
 * These tests drive the exact shared answer path (prompt -> wire request -> streaming parser ->
 * final delivery/history) for Chinese, mixed Chinese/English-term, follow-up/retry, local
 * knowledge/English-context, and explicit English/bilingual modes.
 */
class ChineseAnswerLanguageRegressionTest {
    private val resume = "林晓，后端工程师。负责订单查询服务的 MySQL 慢查询优化和 Redis 缓存降级，p95 延迟从 320ms 降至 210ms。"
    private val jd = "后端工程师，熟悉 Java、Spring Boot、MySQL、Redis、Kafka。"

    private fun assertChineseOnlyAnswerPrompt(prompt: String, context: String) {
        assertTrue("$context: must require Simplified Chinese", prompt.contains("Use Simplified Chinese"))
        assertTrue("$context: must include Chinese short marker", prompt.contains(BilingualTranslation.SHORT_ANSWER_TAG))
        assertTrue("$context: must include full answer marker", prompt.contains(BilingualTranslation.FULL_ANSWER_TAG))
        assertFalse(
            "$context: must not request the English short answer marker",
            prompt.contains(BilingualTranslation.ENGLISH_SHORT_ANSWER_TAG),
        )
        assertFalse(
            "$context: must not request English sentences in the answer template",
            prompt.contains("directly speakable English sentences"),
        )
        assertFalse(
            "$context: must not request a Full English answer template",
            prompt.contains("Full English answer"),
        )
        assertFalse(
            "$context: must not request Chinese translation of an English answer",
            prompt.contains("translation of the full English answer"),
        )
        assertFalse(
            "$context: must not request an English answer",
            prompt.contains("Use English for the entire answer"),
        )
    }

    @Test
    fun chineseQuestionsInChineseAndAutoModesBuildChineseOnlyPrompt() {
        val questions = listOf(
            "请说明 Redis 和 MySQL 有什么区别？",
            "请结合我的订单查询项目说明怎么优化 p95 延迟",
            "Redis 和 MySQL 有什么区别？",
            "为什么选择 Spring Boot？",
            "那 Redis 呢？",
        )
        val englishContextHistory = listOf(
            InterviewTurn(
                question = "How did you optimize Redis latency?",
                answer = "I used Redis caching and reduced p95 latency to 42ms.",
                answerLanguage = "en-US",
            ),
        )
        val englishReference = "Reference answer: Use Redis cache-aside and MySQL indexes for p95 latency."
        for (mode in listOf(InterviewLanguageMode.ZH_CN, InterviewLanguageMode.AUTO)) {
            for (question in questions) {
                val effective = BilingualTranslation.resolveEffectiveAnswerLanguage(mode, question)
                assertEquals("$mode / $question must resolve to Chinese", "zh-CN", effective)
                val requestTranslation = BilingualTranslation.shouldRequestQuestionChineseTranslation(
                    mode = mode,
                    question = question,
                    bilingualTranslationEnabled = true,
                )
                assertFalse("$mode / Chinese question must not request English answer translation", requestTranslation)
                val prompt = interviewPrompt(
                    resume = resume,
                    jd = jd,
                    language = effective,
                    history = englishContextHistory,
                    remoteQuestionContext = englishReference,
                    followUpNote = "Related previous question context (English): I used Redis caching.",
                    includeChineseTranslation = requestTranslation,
                    preserveTerms = listOf("Redis", "MySQL", "Spring Boot", "p95"),
                    localKnowledgeContext = "LOCAL_KNOWLEDGE_ENGLISH_REFERENCE: Redis + MySQL p95 tuning.",
                )
                assertChineseOnlyAnswerPrompt(prompt, "$mode / $question")
                assertTrue("$mode: tech terms must remain preserved", prompt.contains("Redis, MySQL, Spring Boot, p95"))
                assertTrue("$mode: English context may still be referenced", prompt.contains("How did you optimize Redis latency?"))
            }
        }
    }

    @Test
    fun chineseModeEnglishQuestionWithTranslationKeepsChineseAnswerAndQuestionMeaning() {
        val question = "How do you debug a Redis latency spike?"
        val effective = BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.ZH_CN, question)
        assertEquals("zh-CN", effective)
        val requestTranslation = BilingualTranslation.shouldRequestQuestionChineseTranslation(
            mode = InterviewLanguageMode.ZH_CN,
            question = question,
            bilingualTranslationEnabled = true,
        )
        assertTrue(requestTranslation)
        val prompt = interviewPrompt(
            resume = resume,
            jd = jd,
            language = effective,
            history = emptyList(),
            includeChineseTranslation = requestTranslation,
            preserveTerms = listOf("Redis", "MySQL"),
        )
        assertChineseOnlyAnswerPrompt(prompt, "ZH_CN English question with meaning")
        assertTrue(prompt.contains(BilingualTranslation.HEADER_TAG))
        assertFalse("must not ask for an English short answer", prompt.contains(BilingualTranslation.CHINESE_SHORT_ANSWER_TAG))
        assertFalse("must not ask for an English full answer translation", prompt.contains(BilingualTranslation.CHINESE_ANSWER_TAG))

        // The model following this prompt returns a Chinese answer with an optional question meaning header.
        val shortAnswer = "我会先看监控和日志定位延迟来源，再检查 Redis 慢查询与网络瓶颈，最后用小流量验证修复。"
        val fullAnswer = "我会先确认延迟飙升的时间点和影响范围，然后分层排查。\n- 我会先检查监控指标和错误日志，确认是 Redis 还是下游 MySQL 变慢。\n- 我会对比慢查询日志、连接池和缓存命中率，定位具体瓶颈。\n- 我会先在灰度流量验证修复，并准备好回滚方案。"
        val rawOutput = "${BilingualTranslation.HEADER_TAG} 你如何排查 Redis 延迟飙升？\n" +
            "${BilingualTranslation.SHORT_ANSWER_TAG}$shortAnswer\n" +
            "${BilingualTranslation.FULL_ANSWER_TAG}$fullAnswer"
        val parsed = BilingualTranslation.parseStreamingResponse(
            rawOutput,
            expectTranslationHeader = requestTranslation,
            isFinal = true,
        )
        assertEquals("你如何排查 Redis 延迟飙升？", parsed.questionTranslation)
        assertEquals(shortAnswer, parsed.shortAnswer)
        assertEquals(fullAnswer, parsed.answerBody)
        assertEquals("", parsed.embeddedChineseAnswer)
        assertTrue(parsed.hasStructuredShort)
        // Streaming partial output must never leak markers or switch to an English template.
        listOf(
            "[中文释义] 你如何排查",
            "[中文释义] 你如何排查 Redis 延迟飙升？\n[口语简答]我会先看监控",
            rawOutput.dropLast(4),
        ).forEach { prefix ->
            val partial = BilingualTranslation.parseStreamingResponse(
                prefix,
                expectTranslationHeader = requestTranslation,
                isFinal = false,
            )
            assertFalse(partial.answerBody.contains("[口语简答]"))
            assertFalse(partial.answerBody.contains("[完整回答]"))
            assertFalse(partial.shortAnswer.contains("[英文简答]"))
        }
    }

    @Test
    fun explicitEnglishAndBilingualTranslationPromptsArePreserved() {
        val englishQuestion = "How did you optimize p95 latency in your Redis pipeline?"
        val effectiveEnglish = BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.EN_US, englishQuestion)
        assertEquals("en-US", effectiveEnglish)
        val englishBilingual = interviewPrompt(
            resume = resume,
            jd = jd,
            language = effectiveEnglish,
            history = emptyList(),
            includeChineseTranslation = true,
            englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL,
            preserveTerms = listOf("Redis", "p95"),
        )
        assertTrue(englishBilingual.contains("Use English"))
        assertTrue(englishBilingual.contains(BilingualTranslation.HEADER_TAG))
        assertTrue(englishBilingual.contains(BilingualTranslation.ENGLISH_SHORT_ANSWER_TAG))
        assertTrue(englishBilingual.contains(BilingualTranslation.CHINESE_SHORT_ANSWER_TAG))
        assertTrue(englishBilingual.contains(BilingualTranslation.FULL_ANSWER_TAG))
        assertTrue(englishBilingual.contains(BilingualTranslation.CHINESE_ANSWER_TAG))
        assertTrue(englishBilingual.contains("PROFESSIONAL"))
        assertFalse("English prompt must not include the Chinese-only short marker", englishBilingual.contains(BilingualTranslation.SHORT_ANSWER_TAG))

        // Explicit English mode still answers in English even when the interviewer asks in Chinese.
        val chineseQuestion = "请介绍一下你的 Redis 缓存架构"
        val explicitEnglish = BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.EN_US, chineseQuestion)
        assertEquals("en-US", explicitEnglish)
        assertFalse(
            BilingualTranslation.shouldRequestQuestionChineseTranslation(
                InterviewLanguageMode.EN_US,
                chineseQuestion,
                bilingualTranslationEnabled = true,
            ),
        )
        val englishOnly = interviewPrompt(
            resume = resume,
            jd = jd,
            language = explicitEnglish,
            history = emptyList(),
            includeChineseTranslation = false,
        )
        assertTrue(englishOnly.contains("Use English"))
        assertTrue(englishOnly.contains(BilingualTranslation.ENGLISH_SHORT_ANSWER_TAG))
        assertTrue(englishOnly.contains("Full English answer"))
        assertFalse(englishOnly.contains(BilingualTranslation.SHORT_ANSWER_TAG))
        assertFalse(englishOnly.contains(BilingualTranslation.HEADER_TAG))

        // AUTO mode on an English-dominant mixed question still follows English and requests Chinese meaning.
        val mixedEnglish = "How did you optimize p95 latency in 订单系统?"
        assertEquals(
            "en-US",
            BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, mixedEnglish),
        )
        assertTrue(
            BilingualTranslation.shouldRequestQuestionChineseTranslation(
                InterviewLanguageMode.AUTO,
                mixedEnglish,
                bilingualTranslationEnabled = true,
            ),
        )
    }

    @Test
    fun wireRequestBodyForChineseQuestionCarriesChineseOnlySystemPromptAndOriginalQuestion() {
        val question = "请解释 Redis 和 MySQL 的区别"
        val prompt = interviewPrompt(
            resume = resume,
            jd = jd,
            language = "zh-CN",
            history = emptyList(),
            preserveTerms = listOf("Redis", "MySQL"),
        )
        assertChineseOnlyAnswerPrompt(prompt, "wire request")

        val request = InterviewNetwork.buildRequest(
            Credentials(deepSeekKey = "synthetic-key"),
            prompt,
            question,
            AnswerPurpose.INTERVIEW,
        )
        val buffer = Buffer()
        request.body!!.writeTo(buffer)
        val body = JSONObject(buffer.readUtf8())
        val messages = body.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals(prompt, messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals(question, messages.getJSONObject(1).getString("content"))
        assertChineseOnlyAnswerPrompt(messages.getJSONObject(0).getString("content"), "wire system message")
        assertTrue(body.getBoolean("stream"))
    }

    @Test
    fun streamingFinalDisplayAndHistoryKeepChineseAnswerWithEnglishTechTerms() {
        val shortAnswer = "我会先比较 Redis 和 MySQL 的读写模型：Redis 适合缓存热点数据，MySQL 适合事务和持久化。"
        val fullAnswer = "我会从访问模式和数据一致性两方面回答。Redis 基于内存，适合高频读缓存；MySQL 负责事务和持久化。比如订单服务里，我先用 Redis 缓存热点订单，再以 MySQL 为准落库。\n- 我会先确认读写比例和一致性要求。\n- 我会用 Redis 缓存热点数据并设置合理过期时间。\n- 我会通过 MySQL 索引和慢查询日志验证 p95 延迟。"
        val rawOutput = "${BilingualTranslation.SHORT_ANSWER_TAG}$shortAnswer\n" +
            "${BilingualTranslation.FULL_ANSWER_TAG}$fullAnswer"

        // Streaming: partial responses must never leak internal markers or an English answer template.
        val streamingPrefixes = listOf(
            "[",
            "[口",
            "[口语简答",
            "[口语简答]我会先比较 Redis",
            "[口语简答]$shortAnswer\n[完",
            "[口语简答]$shortAnswer\n[完整回答]我会从访问模式",
            rawOutput.dropLast(3),
        )
        for (prefix in streamingPrefixes) {
            val parsed = BilingualTranslation.parseStreamingResponse(
                prefix,
                expectTranslationHeader = false,
                isFinal = false,
            )
            listOf(parsed.answerBody, parsed.shortAnswer).forEach { visible ->
                assertFalse("streaming visible text must not leak marker: $visible", visible.contains("[口语"))
                assertFalse("streaming visible text must not leak marker: $visible", visible.contains("[完整"))
                assertFalse("streaming visible text must not leak English marker: $visible", visible.contains(BilingualTranslation.ENGLISH_SHORT_ANSWER_TAG))
                assertFalse("streaming visible text must not be an English answer template: $visible", visible.contains("Full English answer"))
            }
        }

        val finalParsed = BilingualTranslation.parseStreamingResponse(
            rawOutput,
            expectTranslationHeader = false,
            isFinal = true,
        )
        assertEquals(shortAnswer, finalParsed.shortAnswer)
        assertEquals(fullAnswer, finalParsed.answerBody)
        assertEquals("", finalParsed.questionTranslation)
        assertEquals("", finalParsed.embeddedChineseAnswer)
        assertTrue(finalParsed.hasStructuredShort)

        // Final delivery and history persistence use the same parser/coordinator as the ViewModel.
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        var recordedTurn: HistoryTurnRecord? = null
        var recordedLanguage: String? = null
        val delivered = coordinator.completeAnswerDelivery(
            completed = InterviewState(
                language = "zh-CN",
                activeAnswerEffectiveLanguage = "zh-CN",
                activeQuestionRaw = "请解释 Redis 和 MySQL 的区别",
                answerTranslationStatus = BilingualTranslationStatus.NOT_NEEDED,
                generating = true,
            ),
            rawOutput = rawOutput,
            question = "请解释 Redis 和 MySQL 的区别",
            displayQuestion = "请解释 Redis 和 MySQL 的区别",
            requestChineseTranslation = false,
            historyWriteToken = null,
            turnStartedAt = 1_799_200_000_000L,
            selectedResumeName = "Resume",
            recordTurn = { _, turn, language, _, _ ->
                recordedTurn = turn
                recordedLanguage = language
                LiveTurnRecordResult(LiveTurnRecordStatus.SAVED)
            },
            turnId = "turn-zh-1",
            answerLanguage = "zh-CN",
            englishSpokenStyle = "",
        )
        assertEquals(fullAnswer, delivered.answer)
        assertEquals(shortAnswer, delivered.answerShort)
        assertEquals("", delivered.answerShortChinese)
        assertEquals("", delivered.answerChinese)
        assertEquals(BilingualTranslationStatus.NOT_NEEDED, delivered.answerTranslationStatus)
        assertEquals("zh-CN", delivered.activeAnswerEffectiveLanguage)
        assertFalse(delivered.generating)
        assertEquals("", delivered.answerError)
        assertEquals("", delivered.activeQuestionTranslation)

        val historyTurn = delivered.history.single()
        assertEquals("请解释 Redis 和 MySQL 的区别", historyTurn.question)
        assertEquals(fullAnswer, historyTurn.answer)
        assertEquals("zh-CN", historyTurn.answerLanguage)
        assertEquals("", historyTurn.questionTranslation)
        assertEquals("", historyTurn.answerChinese)
        assertTrue(historyTurn.answer.contains("Redis"))
        assertTrue(historyTurn.answer.contains("MySQL"))

        assertEquals("zh-CN", recordedLanguage)
        val turnRecord = recordedTurn!!
        assertEquals(fullAnswer, turnRecord.aiSuggestedAnswer)
        assertEquals("", turnRecord.aiSuggestedAnswerChinese)
        assertEquals("zh-CN", turnRecord.answerLanguage)
        assertEquals("", turnRecord.englishSpokenStyle)
        assertEquals("", turnRecord.candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, turnRecord.candidateAnswerSource)
        assertEquals("请解释 Redis 和 MySQL 的区别", turnRecord.question)
        assertTrue(turnRecord.aiSuggestedAnswer.contains("Redis"))
        assertTrue(turnRecord.aiSuggestedAnswer.contains("MySQL"))
    }

    @Test
    fun chineseFollowUpAndRetryAfterEnglishTurnStayChineseWithRevokedLocalContextExcluded() {
        val previousEnglish = InterviewTurn(
            question = "How did you optimize Redis latency?",
            answer = "I used Redis caching and reduced p95 latency to 42ms.",
            id = "turn-en",
            answerLanguage = "en-US",
        )
        val followUp = "那 MySQL 慢查询怎么排查？"
        val followUpNote = FollowUpContextResolver.buildPromptFollowUpNote(followUp, previousEnglish)
        val effective = BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, followUp)
        assertEquals("zh-CN", effective)
        val prompt = interviewPrompt(
            resume = resume,
            jd = jd,
            language = effective,
            history = listOf(previousEnglish),
            followUpNote = followUpNote,
            includeChineseTranslation = false,
            preserveTerms = listOf("Redis", "MySQL"),
            localKnowledgeContext = "",
        )
        assertChineseOnlyAnswerPrompt(prompt, "AUTO follow-up after English turn")
        assertTrue(prompt.contains("How did you optimize Redis latency?"))

        // Retrying the same Chinese follow-up resolves to the same Chinese prompt.
        val retryEffective = BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, followUp)
        assertEquals("zh-CN", retryEffective)
        val retryPrompt = interviewPrompt(
            resume = resume,
            jd = jd,
            language = retryEffective,
            history = listOf(previousEnglish),
            followUpNote = followUpNote,
            includeChineseTranslation = false,
            preserveTerms = listOf("Redis", "MySQL"),
            localKnowledgeContext = "",
        )
        assertChineseOnlyAnswerPrompt(retryPrompt, "AUTO retry of Chinese follow-up")
        assertEquals(prompt, retryPrompt)

        // Revoked local-knowledge fragments echoed in prior turns/follow-up notes must not enter the prompt.
        val revokedTurn = previousEnglish.copy(
            answer = "Prior answer <local_knowledge_reference>REVOKED_LOCAL_SECRET SECRET_FRAGMENT</local_knowledge_reference>",
        )
        val revokedPrompt = interviewPrompt(
            resume = resume,
            jd = jd,
            language = "zh-CN",
            history = listOf(revokedTurn),
            followUpNote = "Related context <local_knowledge_reference>REVOKED_FOLLOWUP_SECRET SECRET_FRAGMENT</local_knowledge_reference>",
            includeChineseTranslation = false,
        )
        assertChineseOnlyAnswerPrompt(revokedPrompt, "revoked context")
        assertFalse(revokedPrompt.contains("REVOKED_LOCAL_SECRET"))
        assertFalse(revokedPrompt.contains("REVOKED_FOLLOWUP_SECRET"))
        assertFalse(revokedPrompt.contains("SECRET_FRAGMENT"))
        assertFalse(revokedPrompt.contains("local_knowledge_reference"))
    }
}
