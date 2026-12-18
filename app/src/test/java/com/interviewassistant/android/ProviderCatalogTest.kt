package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderCatalogTest {
    @Test fun catalogSearchKeepsProviderGroupsAndCustomModels() {
        val custom = ProviderProfile("proxy", "自建代理", "https://proxy.invalid/v1", "fake-key",
            listOf("claude-compatible-model"), "claude-compatible-model")
        val results = searchProviderModels("claude", Credentials(providers = listOf(custom)))
        assertEquals(listOf("Anthropic · Claude", "自建代理"), results.map { it.providerName }.distinct())
        assertEquals(ProviderProtocol.OPENAI_COMPATIBLE, results.last().protocol)
    }

    @Test fun selectingPresetModelAtomicallySelectsProviderAndKeepsOtherKeys() {
        val prior = Credentials(deepSeekKey = "fake-asr", doubaoToken = "fake-doubao", doubaoAppId = "id",
            doubaoResource = "resource", speechProviderId = DOUBAO_ASR_ID)
        val selected = selectTextModel(prior, QWEN_PRESET_ID, QWEN_DEFAULT_MODEL)
        assertEquals(CUSTOM_PROVIDER_ID, selected.activeProviderId)
        assertEquals(QWEN_PRESET_ID, selected.activeCustomProviderId)
        assertEquals(QWEN_DEFAULT_MODEL, selected.providers.single().selectedModel)
        assertEquals(DEEPSEEK_PROVIDER_ID, prior.activeProviderId)
        assertTrue(prior.providers.isEmpty())
        assertEquals("", selected.providers.single().apiKey)
        assertEquals("fake-asr", selected.deepSeekKey)
        assertEquals("fake-doubao", selected.doubaoToken)
        assertEquals(DOUBAO_ASR_ID, selected.speechProviderId)
    }

    @Test fun deepSeekFlashVisionAppearsInUnifiedModelPickerAndReusesLegacyCredentials() {
        val credentials = Credentials(deepSeekKey = "existing-key", deepSeekSupportsImages = true)

        val options = searchProviderModels("deepseek", credentials)

        assertTrue(options.any { it.providerId == DEEPSEEK_PROVIDER_ID && it.model == DEFAULT_DEEPSEEK_MODEL })
        assertTrue(options.any { it.providerId == DEEPSEEK_PROVIDER_ID && it.model == LEGACY_DEEPSEEK_VISION_MODEL })
        assertEquals("existing-key", selectTextModel(credentials, DEEPSEEK_PROVIDER_ID,
            DEFAULT_DEEPSEEK_MODEL).deepSeekKey)
    }

    @Test fun pickerSearchHasEmptyAndNoResultsStates() {
        assertTrue(searchProviderModels("", Credentials()).isNotEmpty())
        assertTrue(searchProviderModels("no-provider-or-model", Credentials()).isEmpty())
    }

    @Test fun savedPresetModelAndLegacyDeepSeekModelAreSearchable() {
        val preset = selectTextModel(Credentials(deepSeekKey = "fake-text", model = "legacy-model"),
            DOUBAO_PRESET_ID, "ep-example")
        assertTrue(searchProviderModels("legacy-model", preset).single().configured)
        assertEquals("ep-example", searchProviderModels("ep-example", preset).single().model)
    }

    @Test fun localAsrNeedsNoCloudCredentialAndSurvivesCredentialJsonRoundTrip() {
        val local = Credentials(speechProviderId = LOCAL_ASR_ID)
        assertEquals(null, asrConfigurationError(local))
        assertEquals(LOCAL_ASR_ID, credentialsFromJson(credentialsToJson(local)).speechProviderId)
    }

    @Test fun localAsrNeedsNoCloudCredentialAndIsPreservedInCredentialJson() {
        val local = Credentials(speechProviderId = LOCAL_ASR_ID, deepSeekAsrKey = "")

        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(local))
        assertEquals(null, asrConfigurationError(local))
        assertEquals(LOCAL_ASR_ID, credentialsFromJson(credentialsToJson(local)).speechProviderId)
    }

    @Test fun offlineAsrContinuationMergesRepeatedBoundaryWithoutDuplicatingText() {
        assertEquals("今天讨论模型部署", mergeOfflineAsrText("今天讨论模型", "模型部署"))
        assertEquals("hello world", mergeOfflineAsrText("hello", "world"))
    }

    @Test fun unknownSpeechProviderIsRejectedInsteadOfFallingBackToDeepSeek() {
        val unknown = Credentials(speechProviderId = "unknown", deepSeekAsrKey = "")

        assertEquals("不支持的语音转写服务", asrConfigurationError(unknown))
    }

    @Test fun qwenRealtimeAsrOptionIsIndependentAndValidatesConfig() {
        val qwen = Credentials(
            deepSeekKey = "fake-text",
            dashScopeAsrKey = "fake-bailian",
            speechProviderId = QWEN_ASR_ID,
        )
        assertEquals(QWEN_ASR_ID, selectedSpeechProvider(qwen))
        assertNull(asrConfigurationError(qwen))
        assertNotNull(asrConfigurationError(qwen.copy(dashScopeAsrKey = "")))
        assertNotNull(asrConfigurationError(qwen.copy(dashScopeAsrEndpoint = "http://dashscope.aliyuncs.com/api-ws/v1/realtime")))

        val restored = credentialsFromJson(credentialsToJson(qwen))
        assertEquals("fake-bailian", restored.dashScopeAsrKey)
        assertEquals(DEFAULT_DASHSCOPE_REALTIME_URL, restored.dashScopeAsrEndpoint)
        assertEquals(QWEN_ASR_ID, restored.speechProviderId)
        assertFalse(qwen.toString().contains("fake-bailian"))

        // Existing Doubao, DeepSeek, local and route behaviors remain intact.
        assertNull(asrConfigurationError(Credentials(speechProviderId = LOCAL_ASR_ID)))
        assertNotNull(asrConfigurationError(Credentials(speechProviderId = DOUBAO_ASR_ID)))
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(selectSpeechRoute(qwen, SpeechRouteMode.SMART_HYBRID)))
    }
}
