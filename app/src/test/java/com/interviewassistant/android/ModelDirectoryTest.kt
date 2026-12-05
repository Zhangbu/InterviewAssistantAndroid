package com.interviewassistant.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ModelDirectoryTest {
    @Test
    fun geminiContinuesPastFilteredPageAndKeepsVersionedId() {
        val url = "https://generativelanguage.googleapis.com/v1beta/models"
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"models":[{"name":"models/embed","supportedGenerationMethods":["embedContent"]}],"nextPageToken":"next"}""", url),
            HttpResponse(200, """{"models":[{"name":"models/gemini-versioned","baseModelId":"gemini","supportedGenerationMethods":["generateContent"]}]}""", url),
        )
        assertEquals(listOf("gemini-versioned"), ModelDirectory(transport).listBlocking(
            "https://generativelanguage.googleapis.com/v1beta/openai/", "fixture-key", ModelDiscoveryProtocol.GEMINI,
        ))
    }

    @Test
    fun compatibleDirectoryPreservesEncodedPathAndRejectsNonStringIds() {
        val url = "https://proxy.example.test/tenant%2Fgroup/v2/models"
        val transport = FakeModelDirectoryTransport(HttpResponse(200,
            """{"data":[{"id":null},{"id":7},{"id":"chat"},{"id":"chat"}]}""", url))
        assertEquals(listOf("chat"), ModelDirectory(transport).listBlocking(
            "https://proxy.example.test/tenant%2Fgroup/v2/", "fixture-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
        ))
        assertEquals(url, transport.requests.single().url)
    }

    @Test
    fun openAiCompatibleDirectoryUsesConfiguredHostAndBearerKey() {
        val transport = FakeModelDirectoryTransport(
            HttpResponse(200, """{"object":"list","data":[{"id":"alpha"},{"id":"beta"}]}""",
                "https://proxy.example.test/v1/models"),
        )

        val models = ModelDirectory(transport).listBlocking(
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

        val models = ModelDirectory(transport).listBlocking(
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

        val models = ModelDirectory(transport).listBlocking(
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

        val models = ModelDirectory(transport).listBlocking(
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
                directory.listBlocking(url, "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE)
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
            ModelDirectory(transport).listBlocking(
                "https://provider.example/v1", "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }
    }

    @Test
    fun presetAndExamplePlaceholderAddressesAreRejectedBeforeSendingCredentials() {
        val transport = FakeModelDirectoryTransport()

        assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).listBlocking(
                "https://workspace-id.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                "test-key", ModelDiscoveryProtocol.OPENAI_COMPATIBLE,
            )
        }
        assertThrows(ModelDirectoryException::class.java) {
            ModelDirectory(transport).listBlocking(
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
            ModelDirectory(transport).listBlocking(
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
            "proxy", "Proxy", "https://provider.example/v1", "fixture-key",
            listOf("manual-model", "cached-model"), "cached-model",
            manualModels = listOf("manual-model"), discoveredModels = listOf("cached-model"),
            discoveryCacheKey = ModelDirectory().cacheKey("https://provider.example/v1", ModelDiscoveryProtocol.OPENAI_COMPATIBLE, "fixture-key"),
        )
        val failedDirectory = ModelDirectory(FakeModelDirectoryTransport(
            HttpResponse(503, "secret diagnostic", "https://provider.example/v1/models"),
        ))

        assertThrows(ModelDirectoryException::class.java) {
            runBlocking { refreshProviderModels(profile, failedDirectory) }
        }
        assertEquals(listOf("manual-model", "cached-model"), availableProviderModels(profile))
        assertEquals("cached-model", profile.selectedModel)
    }

    @Test
    fun refreshAlwaysUsesProfileBoundKeyNeverAnAlternateCallerCredential() = runBlocking {
        val profile = ProviderProfile("proxy", "Proxy", "https://provider.example/v1", "fixture-owner-key",
            listOf("manual"), "manual")
        val transport = FakeModelDirectoryTransport(HttpResponse(200, """{"data":[{"id":"chat"}]}""",
            "https://provider.example/v1/models"))

        refreshProviderModels(profile, ModelDirectory(transport))

        assertEquals("Bearer fixture-owner-key", transport.requests.single().headers["Authorization"])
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

        val updated = runBlocking { refreshProviderModels(profile, directory) }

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

    @Test
    fun dashScopeUsesSameWorkspaceAndFiltersUsingOfficialTextMetadata() = runBlocking {
        val host = "workspace-123.cn-beijing.maas.aliyuncs.com"
        val url = "https://$host/api/v1/models"
        val fixture = FakeModelDirectoryTransport(
            HttpResponse(200, """{"success":true,"output":{"page_no":1,"page_size":100,"total":101,
                "models":[{"model":"voice","inference_metadata":{"response_modality":["Audio"]}}]}}""", url),
            HttpResponse(200, """{"success":true,"output":{"page_no":2,"page_size":100,"total":101,
                "models":[{"model":"chat","inference_metadata":{"request_modality":["Text"],"response_modality":["Text"]}}]}}""", url),
        )
        val profile = ProviderProfile(QWEN_PRESET_ID, "Qwen", "https://$host/compatible-mode/v1", "fixture-key", listOf("manual"), "manual")
        assertEquals(listOf("chat"), refreshProviderModels(profile, ModelDirectory(fixture)).discoveredModels)
        assertEquals(listOf(
            "$url?capabilities=TG&page_no=1&page_size=100",
            "$url?capabilities=TG&page_no=2&page_size=100",
        ), fixture.requests.map { it.url })
        assertTrue(fixture.requests.all { it.headers == mapOf("Authorization" to "Bearer fixture-key") })
    }

    @Test
    fun deepSeekDirectoryUsesOnlyTextKeyAndFiltersNonTextOutput() = runBlocking {
        val fixture = FakeModelDirectoryTransport(HttpResponse(200, """{"data":[
            {"id":"voice","output_modalities":["audio"]},{"id":"chat","input_modalities":["text"],"output_modalities":["text"]}
            ]}""", DEEPSEEK_MODELS_URL))
        val configured = Credentials(deepSeekKey = "fixture-text", deepSeekAsrKey = "fixture-speech", model = "manual")
        val updated = refreshDeepSeekModels(configured, ModelDirectory(fixture))

        assertEquals("Bearer fixture-text", fixture.requests.single().headers["Authorization"])
        assertEquals("fixture-speech", updated.deepSeekAsrKey)
        assertEquals("manual", updated.model)
        assertEquals(listOf("chat"), updated.deepSeekDiscoveredModels)
        assertTrue(searchProviderModels("chat", updated).single().directory)
        assertTrue(searchProviderModels("chat", updated.copy(deepSeekKey = "other-account")).isEmpty())
    }

    @Test
    fun arkPresetAndUnknownStoredProtocolNeverProbeWithCredentials() {
        val fixture = FakeModelDirectoryTransport()
        val ark = editableProvider(Credentials(), DOUBAO_PRESET_ID)!!.copy(apiKey = "fixture-key")
        val saved = credentialsToJson(Credentials(providers = listOf(ark), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = ark.id))
        val savedProvider = saved.getJSONArray("providers").getJSONObject(0)
        savedProvider.put("protocol", "FUTURE_PROTOCOL")
        val restored = credentialsFromJson(saved)
        val unknown = restored.providers.single().copy(id = "other-service")

        for (profile in listOf(ark, unknown)) {
            assertThrows(ModelDirectoryException::class.java) { runBlocking { refreshProviderModels(profile, ModelDirectory(fixture)) } }
        }
        assertTrue(fixture.requests.isEmpty())
        assertEquals(ark.models, restored.providers.single().models)
        assertEquals(null, selectedTextProvider(restored))
        assertEquals("FUTURE_PROTOCOL", credentialsToJson(restored).getJSONArray("providers").getJSONObject(0).getString("protocol"))
        savedProvider.remove("protocol")
        assertEquals(ProviderProtocol.OPENAI_COMPATIBLE, credentialsFromJson(saved).providers.single().protocol)
    }

    @Test
    fun partialPagesAndInvalidPayloadsNeverReplaceTheCache() {
        val endpoint = "https://example.test/team/v1/models"
        val directory = ModelDirectory(FakeModelDirectoryTransport())
        val profile = ProviderProfile("custom-test", "Proxy", "https://example.test/team/v1", "fixture-key",
            listOf("manual", "cached"), "manual", manualModels = listOf("manual"), discoveredModels = listOf("cached"),
            discoveryCacheKey = directory.cacheKey(endpoint, ModelDiscoveryProtocol.OPENAI_COMPATIBLE, "fixture-key"))
        val first = """{"data":[{"id":"partial"}],"has_more":true,"last_id":"next"}"""
        for (later in listOf(first, "[]", """{"data":[]} trailing""", """{"error":{"message":"fixture-key"},"data":[]}""")) {
            val transport = FakeModelDirectoryTransport(HttpResponse(200, first, endpoint), HttpResponse(200, later, endpoint))
            val failure = assertThrows(ModelDirectoryException::class.java) { runBlocking { refreshProviderModels(profile, ModelDirectory(transport)) } }
            assertFalse(failure.toString().contains("fixture-key"))
            assertEquals(2, transport.requests.size)
            assertEquals(listOf("manual", "cached"), availableProviderModels(profile))
            assertEquals("manual", profile.selectedModel)
        }
    }

    @Test
    fun timeoutAndExplicitCancellationAbortInFlightPaginationWithoutPublishing() = runBlocking {
        val endpoint = "https://example.test/v1/models"
        val profile = ProviderProfile("custom-test", "Proxy", "https://example.test/v1", "fixture-key", listOf("manual"), "manual")
        val timeout = ModelDirectory(ModelDirectoryTransport { _, _ -> awaitCancellation() }, timeoutMillis = 25)
        val error = assertThrows(ModelDirectoryException::class.java) { runBlocking { refreshProviderModels(profile, timeout) } }
        assertTrue(error.message.orEmpty().contains("超时"))

        val secondPage = CompletableDeferred<Unit>()
        val canceled = CompletableDeferred<Unit>()
        val directory = ModelDirectory(ModelDirectoryTransport { url, _ ->
            if (url == endpoint) HttpResponse(200, """{"data":[{"id":"partial"}],"has_more":true,"last_id":"next"}""", url)
            else try {
                secondPage.complete(Unit)
                awaitCancellation()
            } finally {
                canceled.complete(Unit)
            }
        })
        val published = CompletableDeferred<ProviderProfile>()
        val job = launch { published.complete(refreshProviderModels(profile, directory)) }
        secondPage.await()
        job.cancelAndJoin()
        assertTrue(canceled.isCompleted)
        assertFalse(published.isCompleted)
    }

    @Test
    fun transportDoesNotFollowRedirectEvenWithCustomAuthHeaders() = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { destination ->
            ServerSocket(0, 1, loopback).use { initial ->
                val executor = Executors.newSingleThreadExecutor()
                try {
                    initial.soTimeout = 2_000
                    val origin = executor.submit {
                        initial.accept().use { socket ->
                            socket.soTimeout = 2_000
                            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                            val request = generateSequence(reader::readLine).takeWhile(String::isNotEmpty).toList()
                            assertEquals("GET /models HTTP/1.1", request.first())
                            assertTrue(request.any { it.equals("x-goog-api-key: fixture-key", true) })
                            val redirect = "HTTP/1.1 302 Found\r\nLocation: http://localhost:${destination.localPort}/models\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().write(redirect.toByteArray(Charsets.US_ASCII))
                        }
                    }
                    val response = OkHttpModelDirectoryTransport.get("http://127.0.0.1:${initial.localPort}/models",
                        mapOf("x-goog-api-key" to "fixture-key"))
                    origin.get(2, TimeUnit.SECONDS)
                    assertEquals(302, response.statusCode)
                    destination.soTimeout = 100
                    assertThrows(SocketTimeoutException::class.java) { destination.accept().close() }
                } finally {
                    executor.shutdownNow()
                }
            }
        }
        Unit
    }
}

private data class CapturedRequest(val url: String, val headers: Map<String, String>)

private class FakeModelDirectoryTransport(vararg responses: HttpResponse) : ModelDirectoryTransport {
    private val responses = ArrayDeque(responses.toList())
    val requests = mutableListOf<CapturedRequest>()

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
        requests += CapturedRequest(url, headers)
        return responses.removeFirst()
    }
}

private fun ModelDirectory.listBlocking(baseUrl: String, key: String, protocol: ModelDiscoveryProtocol): List<String> =
    runBlocking { list(baseUrl, key, protocol) }
