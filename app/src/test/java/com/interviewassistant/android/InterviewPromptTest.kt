package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

class InterviewPromptTest {
    @Test
    fun usesSelectedLanguageAndFourCompletedTurns() {
        val turns = (1..6).map { InterviewTurn("Question $it", "Answer $it") }
        val system = interviewPrompt("Synthetic résumé", "Synthetic JD", "en-US", turns)
        assertTrue(system.contains("Use English"))
        assertTrue(system.contains("Synthetic résumé"))
        assertTrue(system.contains("Synthetic JD"))
        assertTrue(system.contains("exactly three"))
        assertTrue(system.contains("Question 3"))
        assertTrue(system.contains("Question 6"))
        assertFalse(system.contains("Question 2"))
        assertTrue(interviewPrompt("Résumé", "JD", "zh-CN", turns).contains("Use Simplified Chinese"))
    }

    @Test
    fun parsesSseEventsAcrossLinesAndStopsAtDone() {
        val data = """
            : keep-alive
            data: {"choices":[
            data: {"delta":{"content":"结论"}}]}

            data: {"choices":[{"delta":{"reasoning_content":"hidden","content":null}}]}

            data: {"choices":[{"delta":{"content":"及要点"}}]}

            data: [DONE]

            data: {"choices":[{"delta":{"content":"ignored"}}]}
        """.trimIndent()
        val tokens = mutableListOf<String>()
        readAnswerStream(data.reader().buffered(), tokens::add)
        assertEquals(listOf("结论", "及要点"), tokens)
    }

    @Test
    fun deepSeekResumeSummaryRequestDisablesThinkingMode() {
        val request = InterviewNetwork.buildRequest(
            Credentials(deepSeekKey = "synthetic-key"),
            resumeSummaryPrompt(),
            "Synthetic résumé",
            AnswerPurpose.RESUME_SUMMARY,
        )

        val body = JSONObject(request.body!!.let { body ->
            val buffer = okio.Buffer()
            body.writeTo(buffer)
            buffer.readUtf8()
        })

        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        assertEquals("deepseek-flash", body.getString("model"))
        assertEquals(3_000, body.getInt("max_tokens"))
    }

    @Test
    fun deepSeekInterviewDisablesThinkingWithinExistingTokenBudget() {
        val request = InterviewNetwork.buildRequest(Credentials(deepSeekKey = "synthetic-key"), "Synthetic system", "Synthetic question")
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        val body = JSONObject(buffer.readUtf8())

        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        assertEquals(1_200, body.getInt("max_tokens"))
    }

    @Test
    fun streamFailuresPreserveVisibleTextAcrossProtocols() {
        val fixtures = listOf(
            Triple(ProviderProtocol.OPENAI_COMPATIBLE,
                """{"choices":[{"delta":{"content":"partial"},"finish_reason":"length"}]}""", "长度上限"),
            Triple(ProviderProtocol.ANTHROPIC_MESSAGES,
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"partial"}}""", "完成前中断"),
            Triple(ProviderProtocol.GEMINI_GENERATE_CONTENT,
                """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"thought":true,"text":"hidden"},{"text":"partial"}]}}]}""", "长度上限"),
        )
        for ((protocol, fixture, reason) in fixtures) {
            val output = StringBuilder()
            val failure = org.junit.Assert.assertThrows(IOException::class.java) {
                readAnswerStream("data: $fixture\n\n".reader().buffered(), { output.append(it) }, protocol = protocol)
            }
            assertTrue(failure.message.orEmpty().contains(reason))
            assertEquals("partial", output.toString())
        }
    }

    @Test
    fun abortedJsonPreservesPartialTextAndFails() {
        val output = StringBuilder()
        val failure = org.junit.Assert.assertThrows(IOException::class.java) {
            readAnswerJson("""{"choices":[{"finish_reason":"aborted","message":{"content":"partial"}}]}""",
                { output.append(it) }, "Synthetic provider", ProviderProtocol.OPENAI_COMPATIBLE)
        }
        assertEquals("partial", output.toString())
        assertTrue(failure.message.orEmpty().contains("中断了回答生成"))
    }

    @Test
    fun failedAnswerKeepsTranscriptionEnabledAndMakesPartialTextRetryable() {
        val state = InterviewState(autoAssist = true, generating = true,
            activeQuestion = "Synthetic question", answer = "Partial answer", queuedQuestions = 2)
        val failed = state.withAnswerFailure("响应在完成前中断")

        assertTrue(failed.autoAssist)
        assertFalse(failed.generating)
        assertEquals(2, failed.queuedQuestions)
        assertEquals(state.activeQuestion, failed.activeQuestion)
        assertEquals(state.answer, failed.answer)
        assertTrue(failed.answerStatus.contains("响应在完成前中断"))
    }

    @Test
    fun answerNetworkReportsTimeoutAfterDeliveringPartialText() {
        val frame = Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n")
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (frame.exhausted()) throw SocketTimeoutException()
                return frame.read(sink, byteCount)
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val body = object : ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source() = source
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        val completed = CountDownLatch(1)
        val output = StringBuilder()
        var failure: String? = null
        InterviewNetwork.requestAnswer(Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = { output.append(it) }, onDone = { failure = it; completed.countDown() }, requestClient = client)
        assertTrue(completed.await(5, TimeUnit.SECONDS))
        assertEquals("partial", output.toString())
        assertTrue(failure.orEmpty().contains("请求超时"))
    }

    @Test
    fun customProviderSummaryUsesItsNativeRequestWithoutDeepSeekFields() {
        val profile = ProviderProfile("fixture", "Synthetic provider", "https://api.example.test/v1", "synthetic-key",
            listOf("fixture-model"), "fixture-model")
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)
        val request = InterviewNetwork.buildRequest(credentials, "Synthetic system", "Synthetic material", AnswerPurpose.PROJECT_SUMMARY)
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        val body = JSONObject(buffer.readUtf8())

        assertEquals(2_200, body.getInt("max_tokens"))
        assertFalse(body.has("thinking"))
        assertEquals("fixture-model", body.getString("model"))
    }

    @Test
    fun summariesUseBoundedTaskSpecificBudgetsAndTimeouts() {
        assertEquals(3_000, AnswerPurpose.RESUME_SUMMARY.maxTokens)
        assertEquals(2_200, AnswerPurpose.PROJECT_SUMMARY.maxTokens)
        assertEquals(90, AnswerPurpose.RESUME_SUMMARY.timeoutSeconds)
        assertEquals(90, AnswerPurpose.PROJECT_SUMMARY.timeoutSeconds)
        assertEquals(0, AnswerPurpose.INTERVIEW.timeoutSeconds)
        assertEquals(8_000, AnswerPurpose.MOCK_INTERVIEW.maxTokens)
        assertEquals(180, AnswerPurpose.MOCK_INTERVIEW.timeoutSeconds)
    }

    @Test
    fun mockInterviewBudgetUsesEachConfiguredProviderProtocolOffline() {
        val anthropic = ProviderProfile("anthropic-fixture", "Anthropic fixture", "https://api.example.test", "synthetic-key",
            listOf("fixture-model"), "fixture-model", ProviderProtocol.ANTHROPIC_MESSAGES)
        val gemini = ProviderProfile("gemini-fixture", "Gemini fixture", "https://generativelanguage.googleapis.com/v1beta",
            "synthetic-key", listOf("fixture-model"), "fixture-model", ProviderProtocol.GEMINI_GENERATE_CONTENT)
        val providers = listOf(
            Credentials(deepSeekKey = "synthetic-key"),
            Credentials(providers = listOf(anthropic), activeProviderId = CUSTOM_PROVIDER_ID,
                activeCustomProviderId = anthropic.id),
            Credentials(providers = listOf(gemini), activeProviderId = CUSTOM_PROVIDER_ID,
                activeCustomProviderId = gemini.id),
        )

        providers.forEach { credentials ->
            val request = InterviewNetwork.buildRequest(credentials, "Synthetic system", "Synthetic fixture",
                AnswerPurpose.MOCK_INTERVIEW)
            val buffer = okio.Buffer()
            request.body!!.writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            val budget = when (selectedTextProvider(credentials)!!.protocol) {
                ProviderProtocol.OPENAI_COMPATIBLE, ProviderProtocol.ANTHROPIC_MESSAGES -> body.getInt("max_tokens")
                ProviderProtocol.GEMINI_GENERATE_CONTENT -> body.getJSONObject("generationConfig").getInt("maxOutputTokens")
                ProviderProtocol.UNKNOWN -> error("Unknown protocol fixture")
            }
            assertEquals(8_000, budget)
            assertTrue(request.url.encodedPath.isNotBlank())
        }
    }

    @Test
    fun recognizesJsonAndSseContentTypesAndRejectsUnsupportedFormats() {
        assertEquals(AnswerResponseFormat.JSON, answerResponseFormat("application/json; charset=utf-8".toMediaType()))
        assertEquals(AnswerResponseFormat.JSON, answerResponseFormat("application/problem+json".toMediaType()))
        assertEquals(AnswerResponseFormat.SERVER_SENT_EVENTS, answerResponseFormat("text/event-stream".toMediaType()))
        assertEquals(AnswerResponseFormat.UNSUPPORTED, answerResponseFormat("text/html".toMediaType()))
    }

    @Test
    fun parsesFinalSseFrameAtEofWithoutBlankLine() {
        val tokens = mutableListOf<String>()
        readAnswerStream(
            "data: {\"choices\":[{\"delta\":{\"content\":\"Synthetic summary\"},\"finish_reason\":\"stop\"}]}".reader().buffered(),
            tokens::add,
        )

        assertEquals(listOf("Synthetic summary"), tokens)
    }

    @Test
    fun parsesSseFramesSeparatedByCrLf() {
        val tokens = mutableListOf<String>()
        val fixture = "data: {\"choices\":[{\"delta\":{\"content\":\"Synthetic answer\"},\"finish_reason\":\"stop\"}]}\r\n\r\ndata: [DONE]\r\n\r\n"
        readAnswerStream(fixture.reader().buffered(), tokens::add)

        assertEquals(listOf("Synthetic answer"), tokens)
    }

    @Test
    fun reportsLengthLimitedThinkingOnlyResponseExplicitly() {
        val fixture = """
            data: {"choices":[{"delta":{"reasoning_content":"Synthetic reasoning"},"finish_reason":"length"}]}

            data: [DONE]

        """.trimIndent()

        try {
            readAnswerStream(fixture.reader().buffered(), {})
            fail("Expected the truncated reasoning-only response to be rejected")
        } catch (error: IOException) {
            assertTrue("Unexpected error: ${error.message}", error.message.orEmpty().contains("长度上限"))
        }
    }

    @Test
    fun distinguishesReasoningOnlyResponseFromAnEmptyAnswer() {
        val fixture = """
            data: {"choices":[{"delta":{"reasoning_content":"Synthetic reasoning"},"finish_reason":"stop"}]}

            data: [DONE]

        """.trimIndent()
        try {
            readAnswerStream(fixture.reader().buffered(), {})
            fail("Expected a reasoning-only response to be rejected")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("只返回了思考过程"))
        }
    }

    @Test
    fun acceptsOpenAiCompatibleJsonResponseWithoutExposingReasoning() {
        val visible = mutableListOf<String>()
        readAnswerJson(
            """{"choices":[{"message":{"reasoning_content":"Synthetic hidden reasoning","content":"Synthetic answer"},"finish_reason":"stop"}]}""",
            visible::add,
            "Synthetic provider",
            ProviderProtocol.OPENAI_COMPATIBLE,
        )

        assertEquals(listOf("Synthetic answer"), visible)
    }

    @Test
    fun classifiesJsonBlankBodyAsEmptyAnswer() {
        try {
            readAnswerJson(
                """{"choices":[{"message":{"reasoning_content":"Synthetic hidden reasoning","content":"   "},"finish_reason":"stop"}]}""",
                {},
                "Synthetic provider",
                ProviderProtocol.OPENAI_COMPATIBLE,
            )
            fail("Expected whitespace-only content to be rejected")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("没有生成可显示的正文"))
        }
    }

    @Test
    fun acceptsAnthropicJsonTextWithoutChangingItsNativeResponseShape() {
        val visible = mutableListOf<String>()
        readAnswerJson(
            """{"content":[{"type":"thinking","thinking":"Synthetic hidden reasoning"},{"type":"text","text":"Synthetic project summary"}],"stop_reason":"end_turn"}""",
            visible::add,
            "Synthetic provider",
            ProviderProtocol.ANTHROPIC_MESSAGES,
        )

        assertEquals(listOf("Synthetic project summary"), visible)
    }

    @Test
    fun doesNotExposeServerErrorPayload() {
        val fixture = """
            data: {"error":{"message":"Synthetic private provider detail"}}

            data: [DONE]

        """.trimIndent()
        try {
            readAnswerStream(fixture.reader().buffered(), {})
            fail("Expected a provider error event to fail")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("返回了服务错误"))
            assertFalse(error.message.orEmpty().contains("Synthetic private provider detail"))
        }
    }

    @Test
    fun openAiReasoningModelsAndMockJsonModeUseExpectedParameters() {
        val o3Profile = ProviderProfile(
            id = OPENAI_PRESET_ID,
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            apiKey = "synthetic-key",
            models = listOf("o3-mini"),
            selectedModel = "o3-mini",
        )
        val o3Credentials = Credentials(
            providers = listOf(o3Profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = OPENAI_PRESET_ID,
        )
        val o3Request = InterviewNetwork.buildRequest(o3Credentials, "sys", "q", AnswerPurpose.MOCK_INTERVIEW)
        val o3Body = JSONObject(Buffer().also { o3Request.body!!.writeTo(it) }.readUtf8())
        assertEquals("low", o3Body.getString("reasoning_effort"))
        assertEquals("json_object", o3Body.getJSONObject("response_format").getString("type"))

        assertEquals("minimal", openAiReasoningEffortFor("gpt-5"))
        assertEquals("minimal", openAiReasoningEffortFor("gpt-5-mini"))
        assertEquals("low", openAiReasoningEffortFor("o4-mini"))
        assertEquals(null, openAiReasoningEffortFor("gpt-4o"))
    }

    @Test
    fun geminiConfiguresZeroThinkingForFlashLiveAnswersAndJsonMimeForMockInterview() {
        val geminiProfile = ProviderProfile(
            id = GEMINI_PRESET_ID,
            name = "Google · Gemini",
            baseUrl = GEMINI_DEFAULT_BASE_URL,
            apiKey = "synthetic-key",
            models = listOf("gemini-2.5-flash"),
            selectedModel = "gemini-2.5-flash",
            protocol = ProviderProtocol.GEMINI_GENERATE_CONTENT,
        )
        val credentials = Credentials(
            providers = listOf(geminiProfile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = GEMINI_PRESET_ID,
        )

        val liveRequest = InterviewNetwork.buildRequest(credentials, "sys", "q", AnswerPurpose.INTERVIEW)
        val liveConfig = JSONObject(Buffer().also { liveRequest.body!!.writeTo(it) }.readUtf8())
            .getJSONObject("generationConfig")
        assertEquals(0, liveConfig.getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        assertFalse(liveConfig.has("responseMimeType"))

        val mockRequest = InterviewNetwork.buildRequest(credentials, "sys", "q", AnswerPurpose.MOCK_INTERVIEW)
        val mockConfig = JSONObject(Buffer().also { mockRequest.body!!.writeTo(it) }.readUtf8())
            .getJSONObject("generationConfig")
        assertEquals("application/json", mockConfig.getString("responseMimeType"))
        assertFalse(mockConfig.has("thinkingConfig"))
    }
}
