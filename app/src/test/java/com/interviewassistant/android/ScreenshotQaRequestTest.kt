package com.interviewassistant.android

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotQaRequestTest {
    private fun bodyOf(request: okhttp3.Request): JSONObject =
        JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())

    @Test
    fun textRequestUsesScreenshotQaPurposeBudgetAndCustomSystemPrompt() {
        val credentials = Credentials(deepSeekKey = "text-key", model = DEFAULT_DEEPSEEK_MODEL)
        val request = InterviewNetwork.buildRequest(
            credentials = credentials,
            system = "截图问答系统提示",
            question = "识别到的题目",
            purpose = AnswerPurpose.SCREENSHOT_QA,
        )
        val body = bodyOf(request)
        val messages = body.getJSONArray("messages")

        assertEquals(6_000, AnswerPurpose.SCREENSHOT_QA.maxTokens)
        assertEquals(180L, AnswerPurpose.SCREENSHOT_QA.timeoutSeconds)
        assertEquals(6_000, body.getInt("max_tokens"))
        assertTrue(body.getBoolean("stream"))
        assertEquals("截图问答系统提示", messages.getJSONObject(0).getString("content"))
        assertEquals("识别到的题目", messages.getJSONObject(1).getString("content"))
        assertEquals("Bearer text-key", request.header("Authorization"))
    }

    @Test
    fun screenshotQaPurposeWorksForAnthropicAndGeminiWithoutMockJsonMode() {
        val anthropicProfile = ProviderProfile(
            id = "anthropic",
            name = "Anthropic",
            baseUrl = "https://api.anthropic.com/v1",
            apiKey = "anthropic-key",
            models = listOf("claude-test"),
            selectedModel = "claude-test",
            protocol = ProviderProtocol.ANTHROPIC_MESSAGES,
        )
        val anthropic = InterviewNetwork.buildRequest(
            credentials = Credentials(
                providers = listOf(anthropicProfile),
                activeProviderId = CUSTOM_PROVIDER_ID,
                activeCustomProviderId = anthropicProfile.id,
            ),
            system = "系统",
            question = "题目",
            purpose = AnswerPurpose.SCREENSHOT_QA,
        )
        val anthropicBody = bodyOf(anthropic)
        assertEquals("anthropic-key", anthropic.header("x-api-key"))
        assertEquals(6_000, anthropicBody.getInt("max_tokens"))
        assertEquals("系统", anthropicBody.getString("system"))

        val geminiProfile = ProviderProfile(
            id = "gemini",
            name = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            apiKey = "gemini-key",
            models = listOf("gemini-test"),
            selectedModel = "gemini-test",
            protocol = ProviderProtocol.GEMINI_GENERATE_CONTENT,
        )
        val gemini = InterviewNetwork.buildRequest(
            credentials = Credentials(
                providers = listOf(geminiProfile),
                activeProviderId = CUSTOM_PROVIDER_ID,
                activeCustomProviderId = geminiProfile.id,
            ),
            system = "系统",
            question = "题目",
            purpose = AnswerPurpose.SCREENSHOT_QA,
        )
        val geminiBody = bodyOf(gemini)
        assertTrue(gemini.url.toString().contains("streamGenerateContent"))
        assertEquals(6_000, geminiBody.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        assertFalse(geminiBody.getJSONObject("generationConfig").has("responseMimeType"))
    }

    @Test
    fun visionRequestSupportsScreenshotSystemPromptAndBudgetWithoutChangingJdDefaults() {
        val image = JdAiImage(byteArrayOf(1, 2, 3), "image/jpeg")
        val credentials = Credentials(
            deepSeekKey = "vision-key",
            model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true,
        )

        val custom = JdAiNetwork.buildVisionRequest(
            credentials = credentials,
            prompt = "截图问答用户提示",
            images = listOf(image),
            systemPrompt = "截图问答系统提示",
            maxTokens = SCREENSHOT_QA_VISION_MAX_TOKENS,
        )
        val customBody = bodyOf(custom)
        val customMessages = customBody.getJSONArray("messages")
        assertEquals("截图问答系统提示", customMessages.getJSONObject(0).getString("content"))
        assertEquals("截图问答用户提示",
            customMessages.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text"))
        assertEquals(6_000, customBody.getInt("max_tokens"))
        assertEquals("disabled", customBody.getJSONObject("thinking").getString("type"))

        val jdDefault = JdAiNetwork.buildVisionRequest(credentials, "Read this screenshot", listOf(image))
        val jdBody = bodyOf(jdDefault)
        assertEquals(jdAiSystemPrompt(), jdBody.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertEquals(8_192, jdBody.getInt("max_tokens"))
    }

    @Test
    fun visionTargetEndpointMatchesActualRequestUrlForAllProtocols() {
        val image = JdAiImage(byteArrayOf(1), "image/jpeg")
        val cases = listOf(
            Pair(
                ProviderProfile(
                    id = "openai", name = "OpenAI compatible", baseUrl = "https://api.example/v1",
                    apiKey = "key", models = listOf("vision-model"), selectedModel = "vision-model",
                    protocol = ProviderProtocol.OPENAI_COMPATIBLE, supportsImages = true,
                ),
                "https://api.example/v1/chat/completions",
            ),
            Pair(
                ProviderProfile(
                    id = "anthropic", name = "Anthropic", baseUrl = "https://api.anthropic.com/v1",
                    apiKey = "key", models = listOf("claude-vision"), selectedModel = "claude-vision",
                    protocol = ProviderProtocol.ANTHROPIC_MESSAGES, supportsImages = true,
                ),
                "https://api.anthropic.com/v1/messages",
            ),
            Pair(
                ProviderProfile(
                    id = "gemini", name = "Gemini",
                    baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                    apiKey = "key", models = listOf("gemini-vision"), selectedModel = "gemini-vision",
                    protocol = ProviderProtocol.GEMINI_GENERATE_CONTENT, supportsImages = true,
                ),
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-vision:streamGenerateContent?alt=sse",
            ),
        )
        cases.forEach { (profile, expectedEndpoint) ->
            val credentials = Credentials(
                providers = listOf(profile),
                activeProviderId = CUSTOM_PROVIDER_ID,
                activeCustomProviderId = profile.id,
                visionProviderId = CUSTOM_PROVIDER_ID,
                visionCustomProviderId = profile.id,
                visionModel = profile.selectedModel,
                visionSupportsImages = true,
            )
            val target = screenshotQaVisionTarget(credentials)!!
            assertEquals(expectedEndpoint, target.endpoint)
            assertEquals(profile.protocol, target.protocol)
            assertEquals("custom:${profile.id}", target.providerId)
            assertEquals(profile.selectedModel, target.model)
            val request = JdAiNetwork.buildVisionRequest(
                credentials = credentials,
                prompt = "prompt",
                images = listOf(image),
                systemPrompt = "system",
                maxTokens = SCREENSHOT_QA_VISION_MAX_TOKENS,
            )
            assertEquals(target.endpoint, request.url.toString())
        }
    }

    @Test
    fun visionRequestRejectsBlankOrOversizedCustomSystemPrompt() {
        val image = JdAiImage(byteArrayOf(1), "image/jpeg")
        val credentials = Credentials(
            deepSeekKey = "vision-key",
            model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true,
        )

        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(credentials, "prompt", listOf(image), systemPrompt = "   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(
                credentials,
                "prompt",
                listOf(image),
                systemPrompt = "x".repeat(12_001),
            )
        }
    }
}
