package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class ModelDirectoryTest {
    @Test
    fun openAiCompatibleDirectoryUsesConfiguredHostAndBearerKey() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"object":"list","data":[{"id":"alpha"},{"id":"beta"}]}""",
                "https://proxy.example.test/v1/models"),
        )

        val models = ModelDirectory(transport).list(
            "https://proxy.example.test/v1/chat/completions", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
        )

        assertEquals(listOf("alpha", "beta"), models)
        assertEquals("https://proxy.example.test/v1/models", transport.requests.single().url)
        assertEquals("Bearer test-key", transport.requests.single().headers["Authorization"])
    }

    @Test
    fun openAiCompatibleDirectoryFollowsCursorPagesWhenAnEndpointProvidesThem() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"data":[{"id":"one"}],"has_more":true,"last_id":"next"}""",
                "https://proxy.example.test/v1/models"),
            HttpResponse(200, """{"data":[{"id":"two"}],"has_more":false}""",
                "https://proxy.example.test/v1/models?after=next"),
        )

        val models = ModelDirectory(transport).list(
            "https://proxy.example.test/v1", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
        )

        assertEquals(listOf("one", "two"), models)
        assertTrue(transport.requests.last().url.contains("after=next"))
    }

    @Test
    fun anthropicDirectoryFollowsAfterIdCursor() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"data":[{"id":"claude-a"}],"has_more":true,"last_id":"cursor-1"}""",
                "https://api.anthropic.com/v1/models?limit=100"),
            HttpResponse(200, """{"data":[{"id":"claude-b"}],"has_more":false,"last_id":"cursor-2"}""",
                "https://api.anthropic.com/v1/models?limit=100&after_id=cursor-1"),
        )

        val models = ModelDirectory(transport).list(
            "https://api.anthropic.com/v1/messages", "test-key", ModelDiscoveryProtocol.ANTHROPIC,
        )

        assertEquals(listOf("claude-a", "claude-b"), models)
        assertEquals("test-key", transport.requests.first().headers["x-api-key"])
        assertEquals("2023-06-01", transport.requests.first().headers["anthropic-version"])
        assertTrue(transport.requests.last().url.contains("after_id=cursor-1"))
    }

    @Test
    fun geminiDirectoryUsesPageTokenAndDoesNotPutKeyInUrl() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"models":[{"name":"models/gemini-a","supportedGenerationMethods":["generateContent"]},{"name":"models/embed-a","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"page-2"}""",
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"),
            HttpResponse(200, """{"models":[{"name":"models/gemini-b","supportedGenerationMethods":["generateContent"]}]}""",
                "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&pageToken=page-2"),
        )

        val models = ModelDirectory(transport).list(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            "test-key", ModelDiscoveryProtocol.GEMINI,
        )

        assertEquals(listOf("gemini-a", "gemini-b"), models)
        assertEquals("test-key", transport.requests.first().headers["x-goog-api-key"])
        assertFalse(transport.requests.any { it.url.contains("test-key") })
        assertTrue(transport.requests.last().url.contains("pageToken=page-2"))
    }

    @Test
    fun nonHttpsAndCredentialBearingUrlsAreRejectedBeforeSendingCredentials() {
        val transport = FakeModelDirectoryTransport()
        val directory = ModelDirectory(transport)

        listOf("http://provider.example/v1", "https://user:pass@provider.example/v1",
            "https://provider.example/v1?api_key=embedded", "https://provider.example/v1#fragment").forEach { url ->
            assertThrows(ModelDirectoryException::class.java) {
                directory.list(url, "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE)
            }
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun redirectToAnotherHostIsRejected() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"data":[{"id":"leaked"}]}""", "https://attacker.example/models"),
        )

        assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).list(
                "https://provider.example/v1", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }
    }

    @Test
    fun presetAndExamplePlaceholderAddressesAreRejectedBeforeSendingCredentials() {
        val transport = FakeModelDirectoryTransport()

        assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).list(
                "https://workspace-id.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }
        assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).list(
                "https://api.example.com/v1", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun unsuccessfulResponseFailsWithoutTreatingModelsAsAnEmptyCache() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(401, "credential detail must not escape", "https://provider.example/v1/models"),
        )

        val error = assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).list(
                "https://provider.example/v1", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }

        assertEquals(401, error.httpCode)
        assertFalse(error.message.orEmpty().contains("credential detail"))
        assertFalse(error.message.orEmpty().contains("test-key"))
    }

    @Test
    fun failedRefreshLeavesCachedModelsAndSelectedModelUntouched() {
        val profile = ProviderProfile(
            "proxy", "Proxy", "https://provider.example/v1", "test-key",
            listOf("manual-model", "cached-model"), "cached-model",
            manualModels = listOf("manual-model"), discoveredModels = listOf("cached-model"),
            discoveryCacheKey = ModelDirectory().cacheKey("https://provider.example/v1", ModelDiscoveryProtocol.OPENAI_COMPATIBLE, "test-key"),
        )
        val failedDirectory = ModelDirectory(FakeModelDirectoryTransport(
            HttpResponse(503, "secret diagnostic", "https://provider.example/v1/models"),
        ))

        assertThrows(ModelDirectoryException::class.java) {
            refreshProviderModels(profile, "test-key", failedDirectory)
        }
        assertEquals(listOf("manual-model", "cached-model"), availableProviderModels(profile))
        assertEquals("cached-model", profile.selectedModel)
    }

    @Test
    fun discoveredCacheFromAnotherConfiguredServiceIsNotShown() {
        val profile = ProviderProfile(
            "proxy", "Proxy", "https://new-provider.example/v1", "test-key",
            listOf("manual-model", "old-provider-model"), "manual-model",
            manualModels = listOf("manual-model"), discoveredModels = listOf("old-provider-model"),
            discoveryCacheKey = ModelDirectory().cacheKey("https://old-provider.example/v1", ModelDiscoveryProtocol.OPENAI_COMPATIBLE, "test-key"),
        )

        assertEquals(listOf("manual-model", "old-provider-model"), profile.models)
        assertEquals(listOf("manual-model"), availableProviderModels(profile))
    }

    @Test
    fun discoveredCacheFromAnotherApiKeyIsNotShown() {
        val cacheKey = ModelDirectory().cacheKey("https://provider.example/v1", ModelDiscoveryProtocol.OPENAI_COMPATIBLE, "old-key")
        val profile = ProviderProfile("proxy", "Proxy", "https://provider.example/v1", "new-key",
            listOf("manual-model", "old-account-model"), "manual-model", manualModels = listOf("manual-model"),
            discoveredModels = listOf("old-account-model"), discoveryCacheKey = cacheKey)

        assertEquals(listOf("manual-model"), availableProviderModels(profile))
    }

    @Test
    fun successfulRefreshReplacesOnlyTheDirectoryCacheAndKeepsManualAndSelectedModels() {
        val profile = ProviderProfile("proxy", "Proxy", "https://provider.example/v1", "test-key",
            listOf("manual-model", "old-model"), "old-model", manualModels = listOf("manual-model"),
            discoveredModels = listOf("old-model"))
        val directory = ModelDirectory(FakeModelDirectoryTransport(
            HttpResponse(200, """{"data":[{"id":"new-model"}]}""", "https://provider.example/v1/models"),
        ))

        val updated = refreshProviderModels(profile, "test-key", directory)

        assertEquals("old-model", updated.selectedModel)
        assertEquals(listOf("manual-model"), updated.manualModels)
        assertEquals(listOf("new-model"), updated.discoveredModels)
        assertEquals(listOf("manual-model", "new-model", "old-model"), availableProviderModels(updated))
    }

    @Test
    fun credentialUpgradePreservesLegacyModelsAndSeparatesNewDiscoveryCacheFromAsrCredentials() {
        val legacyJson = JSONObject().put("deepSeekKey", "text-key")
            .put("deepSeekAsrKey", "separate-asr-key")
            .put("providers", JSONArray().put(JSONObject()
                .put("id", "proxy").put("name", "Proxy").put("baseUrl", "https://provider.example/v1")
                .put("apiKey", "provider-key").put("models", JSONArray().put("legacy-model"))
                .put("selectedModel", "legacy-model").put("protocol", ProviderProtocol.OPENAI_COMPATIBLE.name)))
        val upgraded = credentialsFromJson(legacyJson)
        val profile = upgraded.providers.single()
        val withCache = upgraded.copy(deepSeekDiscoveredModels = listOf("deepseek-new"), deepSeekDiscoveryCacheKey = "deepseek-cache",
            providers = listOf(profile.copy(discoveredModels = listOf("directory-model"), discoveryCacheKey = "cache-key")))
        val roundTrip = credentialsFromJson(credentialsToJson(withCache))

        assertEquals(listOf("legacy-model"), profile.manualModels)
        assertEquals("separate-asr-key", roundTrip.deepSeekAsrKey)
        assertEquals(listOf("deepseek-new"), roundTrip.deepSeekDiscoveredModels)
        assertEquals("deepseek-cache", roundTrip.deepSeekDiscoveryCacheKey)
        assertEquals(listOf("directory-model"), roundTrip.providers.single().discoveredModels)
        assertEquals("cache-key", roundTrip.providers.single().discoveryCacheKey)
    }
}

private data class CapturedRequest(val url: String, val headers: Map<String, String>)

private class FakeModelDirectoryTransport(vararg responses: HttpResponse) : ModelDirectoryTransport {
    private val responses = ArrayDeque(responses.toList())
    val requests = mutableListOf<CapturedRequest>()

    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        requests += CapturedRequest(url, headers)
        return responses.removeFirst()
    }
}
