package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Assert.fail
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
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
    fun interviewRequestKeepsExistingThinkingDefaultsAndTokenBudget() {
        val request = InterviewNetwork.buildRequest(Credentials(deepSeekKey = "synthetic-key"), "Synthetic system", "Synthetic question")
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        val body = JSONObject(buffer.readUtf8())

        assertFalse(body.has("thinking"))
        assertEquals(1_200, body.getInt("max_tokens"))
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
}
