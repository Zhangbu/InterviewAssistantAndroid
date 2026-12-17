package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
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
            onToken = { output.append(it) }, onDone = { failure = it; completed.countDown() }, requestClient = client,
            maxRetries = 0)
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
    fun live14SemanticNonQuestionGuardIsOptInAndUsesSingleRequestMarker() {
        val normal = interviewPrompt("Synthetic résumé", "Synthetic JD", "en-US", emptyList())
        assertFalse(normal.contains(BilingualTranslation.NON_QUESTION_TAG))
        val guarded = interviewPrompt(
            "Synthetic résumé",
            "Synthetic JD",
            "en-US",
            emptyList(),
            semanticNonQuestionGuard = true,
        )
        assertTrue(guarded.contains(BilingualTranslation.NON_QUESTION_TAG))
        assertTrue(guarded.contains("ONLY ${BilingualTranslation.NON_QUESTION_TAG}"))
        assertTrue(guarded.contains("Otherwise answer normally using the exact output format below"))
        // Guard adds instructions only; it never changes the answer format or adds a second request.
        assertTrue(guarded.contains("[英文简答]"))
        assertTrue(guarded.contains("[完整回答]"))
        assertTrue(guarded.contains("Use English"))
    }

    private fun sseBody(content: String): ResponseBody {
        val payload = "data: {\"choices\":[{\"delta\":{\"content\":\"$content\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        return payload.toResponseBody("text/event-stream; charset=utf-8".toMediaType())
    }

    private fun partialTimeoutBody(partial: String): ResponseBody {
        val frame = Buffer().writeUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"$partial\"}}]}\n\n")
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (frame.exhausted()) throw SocketTimeoutException()
                return frame.read(sink, byteCount)
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        return object : ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source() = source
        }
    }

    private fun response(chain: okhttp3.Interceptor.Chain, code: Int, message: String, body: ResponseBody,
                         retryAfter: String? = null): Response = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message(message)
        .apply { if (retryAfter != null) addHeader("Retry-After", retryAfter) }
        .body(body).build()

    @Test
    fun retryClassificationAndRetryAfterParsingStayBoundedAndContentFree() {
        assertTrue(isRetryableAnswerFailureMessage("合成服务 响应在完成前中断，请检查网络"))
        assertTrue(isRetryableAnswerFailureMessage("合成服务 响应处理中断，请检查网络"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 请求超时，未能完成"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 输出达到长度上限，回答未完成。请重试或缩短问题和上下文"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 返回了工具调用，回答未完成"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 未能生成回答，内容未通过服务端筛选"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 响应格式不受支持"))
        assertFalse(isRetryableAnswerFailureMessage("合成服务 请求失败（HTTP 500）"))

        assertEquals(5_000L, parseRetryAfterMs("5"))
        assertEquals(0L, parseRetryAfterMs("0"))
        assertEquals(60_000L, parseRetryAfterMs("120"))
        assertNull(parseRetryAfterMs("not-a-retry-after"))
        assertNull(parseRetryAfterMs(null))
        val now = 1_700_000_000_000L
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT")
        }
        assertEquals(3_000L, parseRetryAfterMs(format.format(Date(now + 3_000L)), now))
        assertEquals(60_000L, parseRetryAfterMs(format.format(Date(now + 300_000L)), now))
        assertEquals(0L, parseRetryAfterMs(format.format(Date(now - 3_000L)), now))

        assertEquals("RATE_LIMITED", classifyLiveFailure("合成服务 请求失败（HTTP 429）"))
        assertEquals("HTTP_SERVER", classifyLiveFailure("合成服务 请求失败（HTTP 503）"))
        assertEquals("HTTP", classifyLiveFailure("合成服务 请求失败（HTTP 401）"))
        assertEquals("TIMEOUT", classifyLiveFailure("合成服务 请求超时，未能完成"))
        assertEquals("NETWORK", classifyLiveFailure("合成服务 响应在完成前中断，请检查网络"))
        assertEquals("CONTENT_FILTER", classifyLiveFailure("合成服务 未能生成回答，内容未通过服务端筛选"))
        assertEquals("LENGTH_LIMIT", classifyLiveFailure("合成服务 输出达到长度上限，回答未完成"))
        assertEquals("TOOL_CALLS", classifyLiveFailure("合成服务 返回了工具调用，回答未完成"))
        assertEquals("FORMAT", classifyLiveFailure("合成服务 响应格式不受支持"))
        assertEquals("CONFIG", classifyLiveFailure("请先配置并选择文本 AI 服务商和模型"))
        assertEquals("CANCELLED", classifyLiveFailure("请求已取消，原资料和已有摘要已保留"))
        assertEquals("EMPTY", classifyLiveFailure(""))
        assertEquals("EMPTY_RESPONSE", classifyLiveFailure("合成服务 只返回了思考过程，没有生成可显示的正文"))
        assertEquals("UNKNOWN", classifyLiveFailure("合成服务 未知系统异常"))
    }

    @Test
    fun rateLimitedAnswerHonorsRetryAfterAndCompletesOnce() {
        val attempts = AtomicInteger(0)
        val retries = Collections.synchronizedList(mutableListOf<Triple<Int, Int, String>>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (attempts.incrementAndGet() == 1) {
                response(chain, 429, "Too Many Requests", "synthetic body".toResponseBody("text/plain".toMediaType()), "1")
            } else {
                response(chain, 200, "OK", sseBody("fixed answer"))
            }
        }.build()
        val done = CountDownLatch(1)
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        var failure: String? = null
        val startedAt = System.nanoTime()
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = { tokens += it },
            onDone = { failure = it; done.countDown() },
            requestClient = client,
            maxRetries = 2,
            retryBaseDelayMs = 1L,
            onRetry = { attempt, max, errorClass -> retries += Triple(attempt, max, errorClass) },
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

        assertNull(failure)
        assertEquals(listOf("fixed answer"), tokens)
        assertEquals(2, attempts.get())
        assertEquals(listOf(Triple(1, 2, "RATE_LIMITED")), retries)
        assertTrue("Retry-After seconds must be honored, elapsed=${elapsedMs}ms", elapsedMs >= 850)
    }

    @Test
    fun partialStreamTimeoutRetriesAndReplacesContentWithoutDuplicating() {
        val attempts = AtomicInteger(0)
        val retries = Collections.synchronizedList(mutableListOf<Triple<Int, Int, String>>())
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (attempts.incrementAndGet() == 1) {
                response(chain, 200, "OK", partialTimeoutBody("partial"))
            } else {
                response(chain, 200, "OK", sseBody("replacement answer"))
            }
        }.build()
        val done = CountDownLatch(1)
        var pending = StringBuilder()
        var retainedWhileRetrying = ""
        var finalAnswer = ""
        var failure: String? = null
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = { tokens += it; pending.append(it) },
            onDone = { result ->
                failure = result
                if (result == null) finalAnswer = pending.toString() else retainedWhileRetrying = pending.toString()
                done.countDown()
            },
            requestClient = client,
            maxRetries = 2,
            retryBaseDelayMs = 1L,
            onRetry = { attempt, max, errorClass ->
                retries += Triple(attempt, max, errorClass)
                // UI keeps the previous partial answer visible; the retried attempt starts a fresh buffer.
                retainedWhileRetrying = pending.toString()
                pending = StringBuilder()
            },
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))

        assertNull(failure)
        assertEquals("partial", retainedWhileRetrying)
        assertEquals("replacement answer", finalAnswer)
        assertFalse("retried content must not duplicate the failed attempt's partial text",
            finalAnswer.contains("partial"))
        assertEquals(listOf("partial", "replacement answer"), tokens)
        assertEquals(2, attempts.get())
        assertEquals(listOf(Triple(1, 2, "TIMEOUT")), retries)
    }

    @Test
    fun exhaustedRetriesReportTerminalFailureAndKeepLastPartialAnswer() {
        val attempts = AtomicInteger(0)
        val retryCount = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val n = attempts.incrementAndGet()
            response(chain, 200, "OK", partialTimeoutBody("partial-$n"))
        }.build()
        val done = CountDownLatch(1)
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        var failure: String? = null
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = { tokens += it },
            onDone = { failure = it; done.countDown() },
            requestClient = client,
            maxRetries = 1,
            retryBaseDelayMs = 1L,
            onRetry = { _, _, _ -> retryCount.incrementAndGet() },
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))

        assertEquals(2, attempts.get())
        assertEquals(1, retryCount.get())
        assertTrue(failure.orEmpty().contains("请求超时"))
        assertEquals(listOf("partial-1", "partial-2"), tokens)
        val kept = InterviewState(answer = "partial-2", generating = true).withAnswerFailure(failure.orEmpty())
        assertEquals("partial-2", kept.answer)
        assertFalse(kept.generating)
        assertTrue(kept.answerStatus.contains("回答未完成，已保留收到的正文"))
        assertEquals("TIMEOUT", classifyLiveFailure(failure.orEmpty()))
    }

    @Test
    fun permanentHttpAndContentFilterFailuresAreNotRetried() {
        val attempts = AtomicInteger(0)
        val retries = AtomicInteger(0)
        val done = CountDownLatch(1)
        var failure: String? = null
        val client400 = OkHttpClient.Builder().addInterceptor { chain ->
            attempts.incrementAndGet()
            response(chain, 400, "Bad Request", "synthetic bad request".toResponseBody("text/plain".toMediaType()))
        }.build()
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = {}, onDone = { failure = it; done.countDown() },
            requestClient = client400, maxRetries = 2, retryBaseDelayMs = 1L,
            onRetry = { _, _, _ -> retries.incrementAndGet() },
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, attempts.get())
        assertEquals(0, retries.get())
        assertTrue(failure.orEmpty().contains("HTTP 400"))

        attempts.set(0)
        retries.set(0)
        failure = null
        val filteredDone = CountDownLatch(1)
        val filteredClient = OkHttpClient.Builder().addInterceptor { chain ->
            attempts.incrementAndGet()
            val body = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"},\"finish_reason\":\"content_filter\"}]}\n\ndata: [DONE]\n\n"
                .toResponseBody("text/event-stream; charset=utf-8".toMediaType())
            response(chain, 200, "OK", body)
        }.build()
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = {}, onDone = { failure = it; filteredDone.countDown() },
            requestClient = filteredClient, maxRetries = 2, retryBaseDelayMs = 1L,
            onRetry = { _, _, _ -> retries.incrementAndGet() },
        )
        assertTrue(filteredDone.await(5, TimeUnit.SECONDS))
        assertEquals(1, attempts.get())
        assertEquals(0, retries.get())
        assertTrue(failure.orEmpty().contains("内容未通过服务端筛选"))
        assertEquals("CONTENT_FILTER", classifyLiveFailure(failure.orEmpty()))
    }

    @Test
    fun transientNetworkIOExceptionRetriesBeforeSucceeding() {
        val attempts = AtomicInteger(0)
        val retries = Collections.synchronizedList(mutableListOf<Triple<Int, Int, String>>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (attempts.incrementAndGet() == 1) throw IOException("synthetic connection reset")
            response(chain, 200, "OK", sseBody("network recovered"))
        }.build()
        val done = CountDownLatch(1)
        val tokens = Collections.synchronizedList(mutableListOf<String>())
        var failure: String? = null
        InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = { tokens += it }, onDone = { failure = it; done.countDown() },
            requestClient = client, maxRetries = 2, retryBaseDelayMs = 1L,
            onRetry = { attempt, max, errorClass -> retries += Triple(attempt, max, errorClass) },
        )
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertNull(failure)
        assertEquals(listOf("network recovered"), tokens)
        assertEquals(2, attempts.get())
        assertEquals(listOf(Triple(1, 2, "NETWORK")), retries)
    }

    @Test
    fun cancellationDuringRetryDelayStopsPendingRetryAndReportsOnce() {
        val attempts = AtomicInteger(0)
        val retryNotified = CountDownLatch(1)
        val done = CountDownLatch(1)
        val doneCalls = AtomicInteger(0)
        val callRef = AtomicReference<okhttp3.Call?>()
        var failure: String? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            attempts.incrementAndGet()
            response(chain, 503, "Service Unavailable", "synthetic unavailable".toResponseBody("text/plain".toMediaType()))
        }.build()
        val call = InterviewNetwork.requestAnswer(
            Credentials(deepSeekKey = "synthetic-key"), "fixture", "fixture",
            onToken = {},
            onDone = { result -> failure = result; doneCalls.incrementAndGet(); done.countDown() },
            requestClient = client,
            maxRetries = 2,
            retryBaseDelayMs = 5_000L,
            onRetry = { _, _, _ -> retryNotified.countDown() },
        )
        callRef.set(call)
        assertTrue(retryNotified.await(5, TimeUnit.SECONDS))
        callRef.get()!!.cancel()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(150)

        assertEquals("请求已取消，原资料和已有摘要已保留", failure)
        assertEquals(1, doneCalls.get())
        assertEquals(1, attempts.get())
        assertTrue(call.isCanceled())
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
