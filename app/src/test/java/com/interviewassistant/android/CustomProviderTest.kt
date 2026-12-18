package com.interviewassistant.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomProviderTest {
    @Test fun oldCredentialJsonKeepsLegacyValuesAndUsesDefaults() {
        val old = credentialsFromJson(JSONObject("""{"deepSeekKey":"fake-deepseek","model":"","doubaoAppId":"fake-id","doubaoToken":"fake-token","doubaoResource":"resource"}"""))
        assertEquals("fake-deepseek", old.deepSeekKey)
        assertEquals("fake-deepseek", old.deepSeekAsrKey)
        assertEquals(DEFAULT_DEEPSEEK_MODEL, old.model)
        assertEquals("fake-id", old.doubaoAppId)
        assertTrue(old.providers.isEmpty())
        assertEquals("https://api.deepseek.com/chat/completions", InterviewNetwork.buildRequest(old, "sys", "q").url.toString())
        assertEquals(DOUBAO_ASR_ID, old.speechProviderId)
    }

    @Test fun customProvidersAndSelectionRoundTripWithoutLosingLegacyCredentials() {
        val profile = ProviderProfile("stable-id", "Example", "https://api.example.invalid/v1", "fake-custom-key",
            listOf("model-a", "model-b"), "model-b")
        val credentials = Credentials("fake-asr-key", "deepseek-flash", "fake-doubao-id", "fake-doubao-token", "resource",
            listOf(profile), CUSTOM_PROVIDER_ID, profile.id)
        val loaded = credentialsFromJson(credentialsToJson(credentials))
        assertEquals(credentials, loaded)
        assertEquals("model-b", selectedTextProvider(loaded)?.model)
        assertFalse(loaded.toString().contains("fake-asr-key"))
        assertFalse(profile.toString().contains("fake-custom-key"))
    }

    @Test fun visionCapabilityIsExplicitlyStoredAndClearedWhenSelectingAnotherModel() {
        val profile = ProviderProfile("vision", "Vision provider", "https://api.example.invalid/v1", "fake-key",
            listOf("vision-model", "text-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)

        assertTrue(credentialsFromJson(credentialsToJson(credentials)).providers.single().supportsImages)
        assertEquals(false, selectTextModel(credentials, profile.id, "text-model")
            .providers.single().supportsImages)
    }

    @Test fun geminiPresetDeclaresNativeGenerateContentProtocolAndApiOrigin() {
        val preset = PROVIDER_PRESETS.single { it.id == GEMINI_PRESET_ID }

        assertEquals(ProviderProtocol.GEMINI_GENERATE_CONTENT, preset.protocol)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", preset.baseUrl)
    }

    @Test fun geminiNativeJsonAndSseResponsesAreParsedAsText() {
        val jsonText = StringBuilder()
        readAnswerJson("""{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"Gemini JD"}]}}]}""",
            jsonText::append, "Gemini", ProviderProtocol.GEMINI_GENERATE_CONTENT)
        assertEquals("Gemini JD", jsonText.toString())

        val streamText = StringBuilder()
        readAnswerStream(java.io.BufferedReader(java.io.StringReader(
            "data: {\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"Gemini stream\"}]}}]}\n\n")),
            streamText::append, "Gemini", ProviderProtocol.GEMINI_GENERATE_CONTENT)
        assertEquals("Gemini stream", streamText.toString())
    }

    @Test fun endpointNormalizationSupportsVersionedAndExplicitRoutes() {
        assertEquals("https://api.example.invalid/v1/chat/completions", normalizeChatCompletionsUrl("https://api.example.invalid/v1/"))
        assertEquals("https://api.example.invalid/v1/chat/completions", normalizeChatCompletionsUrl("https://api.example.invalid"))
        assertEquals("https://api.deepseek.com/chat/completions", normalizeChatCompletionsUrl("https://api.deepseek.com/chat/completions"))
    }

    @Test fun endpointRejectsCleartextAndUrlCredentialsOrParameters() {
        listOf("http://api.example.invalid", "https://user@api.example.invalid/v1", "https://api.example.invalid/v1?key=x",
            "https://api.example.invalid/v1#frag", "not a url").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { normalizeChatCompletionsUrl(value) }
        }
    }

    @Test fun credentialBearingClientDoesNotFollowSameHostOrCrossHostRedirects() {
        assertFalse(InterviewNetwork.client.followRedirects)
        assertFalse(InterviewNetwork.client.followSslRedirects)
    }

    @Test fun selectedCustomProviderRoutesModelKeyAndOpenAiBody() {
        val profile = ProviderProfile("id", "Custom", "https://api.example.invalid/v1", "fake-custom-key", listOf("custom-model"), "custom-model")
        val credentials = Credentials(deepSeekKey = "fake-independent-asr-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)
        val request = InterviewNetwork.buildRequest(credentials, "system prompt", "question")
        assertEquals("https://api.example.invalid/v1/chat/completions", request.url.toString())
        assertEquals("Bearer fake-custom-key", request.header("Authorization"))
        val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals("custom-model", body.getString("model"))
        assertTrue(body.getBoolean("stream"))
        assertFalse(body.has("thinking"))
        assertEquals("system prompt", body.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    @Test fun anthropicPresetBuildsNativeMessagesRequestAndParsesTextDeltas() {
        val credentials = selectTextModel(Credentials(), ANTHROPIC_PRESET_ID, ANTHROPIC_DEFAULT_MODEL)
            .copy(providers = listOf(ProviderProfile(ANTHROPIC_PRESET_ID, "Anthropic / Claude",
                ANTHROPIC_DEFAULT_BASE_URL, "fake-anthropic-key", listOf(ANTHROPIC_DEFAULT_MODEL),
                ANTHROPIC_DEFAULT_MODEL, ProviderProtocol.ANTHROPIC_MESSAGES)))
        val request = InterviewNetwork.buildRequest(credentials, "system prompt", "question")
        assertEquals("https://api.anthropic.com/v1/messages", request.url.toString())
        assertEquals("fake-anthropic-key", request.header("x-api-key"))
        assertEquals("2023-06-01", request.header("anthropic-version"))
        assertNull(request.header("Authorization"))
        val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
        assertEquals(ANTHROPIC_DEFAULT_MODEL, body.getString("model"))
        assertEquals("system prompt", body.getString("system"))
        assertEquals("question", body.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertTrue(body.getBoolean("stream"))
        val tokens = mutableListOf<String>()
        readAnswerStream(("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"hello\"}}\n\n" +
            "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n").byteInputStream().bufferedReader(),
            tokens::add, "Claude", ProviderProtocol.ANTHROPIC_MESSAGES)
        assertEquals(listOf("hello"), tokens)
    }

    @Test fun speechProviderMigrationAndSelectionRemainIndependentOfTextProfiles() {
        val legacyDoubao = credentialsFromJson(JSONObject("""{"doubaoAppId":"fake-id","doubaoToken":"fake-token","doubaoResource":"resource","deepSeekKey":""}"""))
        assertEquals(DOUBAO_ASR_ID, legacyDoubao.speechProviderId)
        val explicitDeepSeek = legacyDoubao.copy(speechProviderId = DEEPSEEK_ASR_ID)
        assertEquals(DEEPSEEK_ASR_ID, credentialsFromJson(credentialsToJson(explicitDeepSeek)).speechProviderId)
        assertEquals("请配置单独的 DeepSeek ASR Key", asrConfigurationError(explicitDeepSeek))
        assertNull(asrConfigurationError(legacyDoubao))
        val customText = ProviderProfile("custom-id", "Custom", "https://api.example.invalid/v1", "fake-text-key",
            listOf("model"), "model")
        val customOnly = Credentials(providers = listOf(customText), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = customText.id)
        assertEquals("fake-text-key", selectedTextProvider(customOnly)?.apiKey)
        assertEquals("请配置单独的 DeepSeek ASR Key", asrConfigurationError(customOnly))
    }

    @Test fun partialLegacyDoubaoUsesDeepSeekAndExplicitBlankAsrKeySurvives() {
        val legacy = credentialsFromJson(JSONObject("""{"doubaoAppId":"fake-id","deepSeekKey":"fake-text"}"""))
        assertEquals(DEEPSEEK_ASR_ID, legacy.speechProviderId)
        assertEquals("fake-text", legacy.deepSeekAsrKey)
        val loaded = credentialsFromJson(credentialsToJson(legacy.copy(deepSeekAsrKey = "")))
        assertEquals("fake-text", selectedTextProvider(loaded)?.apiKey)
        assertEquals("请配置单独的 DeepSeek ASR Key", asrConfigurationError(loaded))
    }

    @Test fun compatiblePresetRoutesUseDocumentedPaths() {
        val paths = mapOf(
            DOUBAO_PRESET_ID to "/api/v3/chat/completions",
            QWEN_PRESET_ID to "/compatible-mode/v1/chat/completions",
            OPENAI_PRESET_ID to "/v1/chat/completions",
        )
        for ((id, path) in paths) {
            val preset = PROVIDER_PRESETS.single { it.id == id }
            val draft = selectTextModel(Credentials(), id, preset.models.first())
            val configured = putProvider(draft, draft.providers.single().copy(apiKey = "fake-provider-key",
                baseUrl = preset.baseUrl.replace(QWEN_WORKSPACE_PLACEHOLDER, "test-workspace")))
            val request = InterviewNetwork.buildRequest(configured, "system", "question")
            assertEquals(path, request.url.encodedPath)
            assertEquals("Bearer fake-provider-key", request.header("Authorization"))
            val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8().let(::JSONObject)
            assertEquals(id == OPENAI_PRESET_ID, body.has("max_completion_tokens"))
        }
        val gemini = selectTextModel(Credentials(), GEMINI_PRESET_ID, "gemini-4-hydrogen")
        val configuredGemini = putProvider(gemini, gemini.providers.single().copy(apiKey = "fake-gemini-key"))
        val geminiRequest = InterviewNetwork.buildRequest(configuredGemini, "system", "question")
        assertEquals("/v1beta/models/gemini-4-hydrogen:streamGenerateContent", geminiRequest.url.encodedPath)
        assertEquals("fake-gemini-key", geminiRequest.header("x-goog-api-key"))
    }

    @Test fun incompleteCustomSelectionCannotFallbackAndDoubaoWorksWithoutDeepseekAsrKey() {
        val credentials = Credentials(providers = emptyList(), activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = "missing")
        assertNull(selectedTextProvider(credentials))
        val withDoubao = Credentials(doubaoAppId = "fake-id", doubaoToken = "fake-token", doubaoResource = "resource")
        assertTrue(withDoubao.deepSeekKey.isBlank())
        assertTrue(withDoubao.doubaoAppId.isNotBlank() && withDoubao.doubaoToken.isNotBlank() && withDoubao.doubaoResource.isNotBlank())
    }

    @Test fun qwenRealtimeAsrCredentialsRoundTripIndependentlyFromTextQwenKey() {
        val profile = ProviderProfile(QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL)
        val credentials = Credentials(
            deepSeekKey = "fake-deepseek",
            providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
            speechProviderId = QWEN_ASR_ID,
            dashScopeAsrKey = "fake-bailian-asr",
            dashScopeAsrEndpoint = "wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
        )
        val loaded = credentialsFromJson(credentialsToJson(credentials))
        assertEquals("fake-bailian-asr", loaded.dashScopeAsrKey)
        assertEquals(credentials.dashScopeAsrEndpoint, loaded.dashScopeAsrEndpoint)
        assertEquals("fake-qwen-text-key", selectedTextProvider(loaded)?.apiKey)
        assertEquals("fake-deepseek", loaded.deepSeekKey)
        assertEquals(QWEN_ASR_ID, loaded.speechProviderId)
        assertFalse(credentials.toString().contains("fake-bailian-asr"))
        assertFalse(credentials.toString().contains("fake-qwen-text-key"))

        val legacy = credentialsFromJson(JSONObject("""{"deepSeekKey":"fake-deepseek"}"""))
        assertEquals("", legacy.dashScopeAsrKey)
        assertEquals(DEFAULT_DASHSCOPE_REALTIME_URL, legacy.dashScopeAsrEndpoint)
        assertEquals(DEFAULT_DASHSCOPE_FUN_ASR_URL, legacy.dashScopeFunAsrEndpoint)
    }

    @Test fun funAsrRealtimeReusesBailianKeyAndKeepsTextQwenConfigurationUntouched() {
        val profile = ProviderProfile(QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL)
        val credentials = Credentials(
            deepSeekKey = "fake-deepseek",
            model = "fake-text-model",
            providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
            speechProviderId = FUN_ASR_ID,
            dashScopeAsrKey = "fake-bailian-asr",
            dashScopeFunAsrEndpoint = "https://dashscope-intl.aliyuncs.com/api-ws/v1/inference/",
        )
        val loaded = credentialsFromJson(credentialsToJson(credentials))
        assertEquals("fake-bailian-asr", loaded.dashScopeAsrKey)
        assertEquals(credentials.dashScopeFunAsrEndpoint, loaded.dashScopeFunAsrEndpoint)
        assertEquals(FUN_ASR_ID, loaded.speechProviderId)
        assertEquals("fake-qwen-text-key", selectedTextProvider(loaded)?.apiKey)
        assertEquals("fake-deepseek", loaded.deepSeekKey)
        assertEquals("fake-text-model", loaded.model)
        assertEquals(CUSTOM_PROVIDER_ID, loaded.activeProviderId)
        assertEquals(QWEN_PRESET_ID, loaded.activeCustomProviderId)
        assertEquals(credentials.providers, loaded.providers)
        assertFalse(credentials.toString().contains("fake-bailian-asr"))
        assertFalse(credentials.toString().contains("fake-qwen-text-key"))
    }

    @Test fun tencentRealtimeAsrCredentialsRoundTripIndependentlyFromTextProviders() {
        val profile = ProviderProfile(QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL)
        val credentials = Credentials(
            deepSeekKey = "fake-deepseek",
            model = "fake-text-model",
            providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
            speechProviderId = TENCENT_ASR_ID,
            tencentAsrAppId = "1250000000",
            tencentAsrSecretId = "AKIDfakeTencentSecretId",
            tencentAsrSecretKey = "fake-tencent-secret-key-Qz7",
            tencentAsrEngineModel = TENCENT_ASR_ENGINE_ZH_EN,
        )
        val loaded = credentialsFromJson(credentialsToJson(credentials))
        assertEquals("1250000000", loaded.tencentAsrAppId)
        assertEquals("AKIDfakeTencentSecretId", loaded.tencentAsrSecretId)
        assertEquals("fake-tencent-secret-key-Qz7", loaded.tencentAsrSecretKey)
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, loaded.tencentAsrEngineModel)
        assertEquals(TENCENT_ASR_ID, loaded.speechProviderId)
        assertEquals("fake-qwen-text-key", selectedTextProvider(loaded)?.apiKey)
        assertEquals("fake-deepseek", loaded.deepSeekKey)
        assertEquals("fake-text-model", loaded.model)
        assertEquals(CUSTOM_PROVIDER_ID, loaded.activeProviderId)
        assertEquals(QWEN_PRESET_ID, loaded.activeCustomProviderId)
        assertEquals(credentials.providers, loaded.providers)
        val rendered = credentials.toString()
        assertFalse(rendered.contains("1250000000"))
        assertFalse(rendered.contains("AKIDfakeTencentSecretId"))
        assertFalse(rendered.contains("fake-tencent-secret-key-Qz7"))
        assertFalse(rendered.contains("fake-qwen-text-key"))

        val legacy = credentialsFromJson(JSONObject("""{"deepSeekKey":"fake-deepseek"}"""))
        assertEquals("", legacy.tencentAsrAppId)
        assertEquals("", legacy.tencentAsrSecretId)
        assertEquals("", legacy.tencentAsrSecretKey)
        assertEquals("", legacy.tencentAsrEngineModel)
    }

    @Test fun providerCrudPreservesSelectionAndDeletingActiveProfileFallsBackToDeepseek() {
        val first = ProviderProfile("one", "One", "https://one.invalid/v1", "fake-one", listOf("a"), "a")
        val second = ProviderProfile("two", "Two", "https://two.invalid/v1", "fake-two", listOf("b"), "b")
        val initial = putProvider(Credentials(), first)
        val changed = putProvider(initial, first.copy(name = "Renamed"))
        assertEquals(1, changed.providers.size)
        assertEquals("Renamed", changed.providers.single().name)
        val withSecond = putProvider(changed.copy(activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = first.id), second)
        val afterOtherDelete = removeProvider(withSecond, second.id)
        assertEquals(CUSTOM_PROVIDER_ID, afterOtherDelete.activeProviderId)
        assertEquals(first.id, afterOtherDelete.activeCustomProviderId)
        val afterActiveDelete = removeProvider(afterOtherDelete, first.id)
        assertTrue(afterActiveDelete.providers.isEmpty())
        assertEquals(DEEPSEEK_PROVIDER_ID, afterActiveDelete.activeProviderId)
        assertEquals("", afterActiveDelete.activeCustomProviderId)
    }
}
