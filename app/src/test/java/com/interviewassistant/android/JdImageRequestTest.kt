package com.interviewassistant.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class JdImageRequestTest {
    private val image: JdAiImage
        get() = JdAiImage(javaClass.getResourceAsStream("/synthetic-recruiting-screenshot.jpg")!!.use { it.readBytes() },
            "image/jpeg")

    @Test fun deepSeekFlashUsesItsExistingOpenAiCompatibleKeyAndBase64ImagePayload() {
        val credentials = Credentials(
            deepSeekKey = "existing-deepseek-key",
            model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true,
        )

        val request = JdAiNetwork.buildVisionRequest(credentials, "Read this screenshot", listOf(image))
        val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val content = body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")

        assertEquals("https://api.deepseek.com/chat/completions", request.url.toString())
        assertEquals("Bearer existing-deepseek-key", request.header("Authorization"))
        assertEquals(DEFAULT_DEEPSEEK_MODEL, body.getString("model"))
        assertEquals("data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(image.bytes),
            content.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }

    @Test fun deepSeekFlashVisionRequestDispatchesOnlyToItsOfficialHostInMockTransport() {
        val credentials = Credentials(
            deepSeekKey = "existing-deepseek-key",
            model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true,
        )
        val seen = AtomicReference<okhttp3.Request>()
        val finished = CountDownLatch(1)
        val error = AtomicReference<String?>()
        val mockClient = OkHttpClient.Builder().addInterceptor { chain ->
            seen.set(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"choices":[{"finish_reason":"stop","message":{"content":"Backend Engineer JD"}}]}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()

        InterviewNetwork.requestJdVision(JdAiNetwork.buildVisionRequest(credentials, "Read", listOf(image)),
            selectedTextProvider(credentials)!!, onToken = {}, onDone = { error.set(it); finished.countDown() },
            requestClient = mockClient)

        assertTrue("mock DeepSeek response should finish", finished.await(5, TimeUnit.SECONDS))
        assertEquals("api.deepseek.com", seen.get().url.host)
        assertEquals("Bearer existing-deepseek-key", seen.get().header("Authorization"))
        assertEquals(null, error.get())
    }

    @Test fun deepSeekVisionIsLimitedToDocumentedModelAndExplicitConfirmation() {
        val keyConfigured = Credentials(deepSeekKey = "existing-key", model = DEFAULT_DEEPSEEK_MODEL)
        val anotherDeepSeekModel = keyConfigured.copy(model = "deepseek-chat", deepSeekSupportsImages = true)
        val unconfirmedLegacyVisionModel = keyConfigured.copy(deepSeekSupportsImages = false)

        assertFalse(selectedTextProvider(keyConfigured)!!.supportsImages)
        assertFalse(selectedTextProvider(anotherDeepSeekModel)!!.supportsImages)
        assertFalse(selectedTextProvider(unconfirmedLegacyVisionModel)!!.supportsImages)
        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(anotherDeepSeekModel, "Read", listOf(image))
        }
    }

    @Test fun imageRequestsRequireAnExplicitlyEnabledSelectedModel() {
        val profile = ProviderProfile("custom", "Selected", "https://selected.example/v1", "selected-key",
            listOf("vision-model"), "vision-model")
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)

        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(credentials, "Summarize", listOf(image))
        }
    }

    @Test fun openAiCompatibleRequestIncludesOnlyExplicitImageDataAndSelectedCredentials() {
        val profile = ProviderProfile("custom", "Selected", "https://selected.example/v1", "selected-key",
            listOf("vision-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(deepSeekKey = "unused-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)

        val request = JdAiNetwork.buildVisionRequest(credentials, "Summarize this screenshot", listOf(image))
        val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val content = body.getJSONArray("messages").getJSONObject(1).getJSONArray("content")

        assertEquals("https://selected.example/v1/chat/completions", request.url.toString())
        assertEquals("Bearer selected-key", request.header("Authorization"))
        assertEquals("Summarize this screenshot", content.getJSONObject(0).getString("text"))
        val expectedImage = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(image.bytes)
        assertEquals(expectedImage, content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertTrue(body.getBoolean("stream"))
    }

    @Test fun anthropicRequestUsesBase64ImageBlocksAndNeverSendsOpenAiKey() {
        val profile = ProviderProfile("anthropic", "Selected Claude", ANTHROPIC_DEFAULT_BASE_URL, "selected-key",
            listOf(ANTHROPIC_DEFAULT_MODEL), ANTHROPIC_DEFAULT_MODEL, ProviderProtocol.ANTHROPIC_MESSAGES,
            supportsImages = true)
        val credentials = Credentials(deepSeekKey = "unused-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)

        val request = JdAiNetwork.buildVisionRequest(credentials, "Summarize", listOf(image))
        val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val content = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")

        assertEquals("https://api.anthropic.com/v1/messages", request.url.toString())
        assertEquals("selected-key", request.header("x-api-key"))
        assertEquals("2023-06-01", request.header("anthropic-version"))
        assertEquals(java.util.Base64.getEncoder().encodeToString(image.bytes),
            content.getJSONObject(0).getJSONObject("source").getString("data"))
        assertEquals("Summarize", content.getJSONObject(1).getString("text"))
        assertEquals(null, request.header("Authorization"))
    }

    @Test fun geminiRequestUsesNativeInlineDataProtocolAndSelectedKeyHeader() {
        val profile = ProviderProfile("gemini", "Selected Gemini", GEMINI_DEFAULT_BASE_URL, "selected-key",
            listOf("gemini-4-hydrogen"), "gemini-4-hydrogen", ProviderProtocol.GEMINI_GENERATE_CONTENT,
            supportsImages = true)
        val credentials = Credentials(deepSeekKey = "unused-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)

        val request = JdAiNetwork.buildVisionRequest(credentials, "Summarize", listOf(image))
        val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")

        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:streamGenerateContent?alt=sse",
            request.url.toString())
        assertEquals("selected-key", request.header("x-goog-api-key"))
        assertEquals("Summarize", parts.getJSONObject(0).getString("text"))
        assertEquals(java.util.Base64.getEncoder().encodeToString(image.bytes),
            parts.getJSONObject(1).getJSONObject("inlineData").getString("data"))
    }

    @Test fun selectedImageRequestsDisableRedirects() {
        val profile = ProviderProfile("custom", "Selected", "https://selected.example/v1", "selected-key",
            listOf("vision-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)
        val request = JdAiNetwork.buildVisionRequest(credentials, "Summarize", listOf(image))
        val finished = CountDownLatch(1)
        val observedHosts = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder().addInterceptor { chain ->
            observedHosts += chain.request().url.host
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Found")
                .header("Location", "https://attacker.example/collect")
                .body("".toResponseBody(null)).build()
        }.build()

        InterviewNetwork.requestJdVision(request, selectedTextProvider(credentials)!!,
            onToken = {}, onDone = { finished.countDown() }, requestClient = mockClient)

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("selected.example"), observedHosts)
    }

    @Test fun requestRejectsTooManyImagesAndOversizedPayloadBeforeBuildingBody() {
        val profile = ProviderProfile("custom", "Selected", "https://selected.example/v1", "selected-key",
            listOf("vision-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)

        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(credentials, "Summarize", List(33) { image })
        }
        assertThrows(IllegalArgumentException::class.java) {
            JdAiNetwork.buildVisionRequest(credentials, "Summarize", listOf(JdAiImage(ByteArray(7_340_033), "image/jpeg")))
        }
    }

    @Test fun mockedHttpDispatchKeepsImageBodyKeyAndHostOnTheSelectedProvider() {
        val profile = ProviderProfile("custom", "Selected", "https://vision.example.test/v1", "selected-key",
            listOf("vision-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(deepSeekKey = "unused-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)
        val request = JdAiNetwork.buildVisionRequest(credentials, "Read visible recruiting text", listOf(image))
        val seen = AtomicReference<okhttp3.Request>()
        val finished = CountDownLatch(1)
        val output = AtomicReference("")
        val error = AtomicReference<String?>()
        val mockClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            seen.set(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"choices":[{"finish_reason":"stop","message":{"content":"Backend Engineer"}}]}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }).build()

        InterviewNetwork.requestJdVision(request, selectedTextProvider(credentials)!!,
            onToken = { output.set(output.get() + it) }, onDone = { error.set(it); finished.countDown() },
            requestClient = mockClient)

        assertTrue("mock response should finish", finished.await(5, TimeUnit.SECONDS))
        val sent = seen.get()
        assertEquals("vision.example.test", sent.url.host)
        assertEquals("Bearer selected-key", sent.header("Authorization"))
        val sentBody = okio.Buffer().also { sent.body!!.writeTo(it) }.readUtf8()
        val sentContent = JSONObject(sentBody).getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(image.bytes),
            sentContent.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals("Backend Engineer", output.get())
        assertEquals(null, error.get())
    }

    @Test fun mockedOcrOrganizationSendsOnlyEditedTextToSelectedTextProvider() {
        val profile = ProviderProfile("custom", "Selected", "https://text.example.test/v1", "selected-text-key",
            listOf("text-model"), "text-model")
        val credentials = Credentials(deepSeekKey = "unused-key", providers = listOf(profile),
            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)
        val seen = AtomicReference<okhttp3.Request>()
        val finished = CountDownLatch(1)
        val output = AtomicReference("")
        val error = AtomicReference<String?>()
        val mockClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            seen.set(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"choices":[{"finish_reason":"stop","message":{"content":"Backend Engineer JD"}}]}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }).build()

        InterviewNetwork.requestAnswer(credentials, jobDescriptionOrganizationPrompt(),
            "可编辑的原始 OCR：熟悉 Kotlin 与 MySQL", AnswerPurpose.JD_ORGANIZE,
            onToken = { output.set(output.get() + it) }, onDone = { error.set(it); finished.countDown() },
            requestClient = mockClient)

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val sent = seen.get()
        assertEquals("text.example.test", sent.url.host)
        assertEquals("Bearer selected-text-key", sent.header("Authorization"))
        val body = JSONObject(okio.Buffer().also { sent.body!!.writeTo(it) }.readUtf8())
        val message = body.getJSONArray("messages").getJSONObject(1).getString("content")
        assertEquals("可编辑的原始 OCR：熟悉 Kotlin 与 MySQL", message)
        assertTrue(!message.contains("image_url"))
        assertEquals("Backend Engineer JD", output.get())
        assertEquals(null, error.get())
    }

    @Test fun cancellingMockHttpVisionCallReportsCancellationWithoutAcceptingOutput() {
        val profile = ProviderProfile("custom", "Selected", "https://vision.example.test/v1", "selected-key",
            listOf("vision-model"), "vision-model", supportsImages = true)
        val credentials = Credentials(providers = listOf(profile), activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val error = AtomicReference<String?>()
        val mockClient = OkHttpClient.Builder().addInterceptor { chain ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            if (chain.call().isCanceled()) throw IOException("cancelled")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body("""{"choices":[{"finish_reason":"stop","message":{"content":"stale"}}]}"""
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        val call = InterviewNetwork.requestJdVision(JdAiNetwork.buildVisionRequest(credentials, "Read", listOf(image)),
            selectedTextProvider(credentials)!!, onToken = {}, onDone = { error.set(it); finished.countDown() },
            requestClient = mockClient)

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        call.cancel()
        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertTrue(error.get().orEmpty().contains("已取消"))
    }

    @Test fun deepSeekOcrUsesNonThinkingBudgetWithoutChangingOtherRequestPurposes() {
        val credentials = Credentials(deepSeekKey = "test-key", model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true)
        val request = JdAiNetwork.buildVisionRequest(credentials, "Read", listOf(image))
        val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
        assertEquals(8192, body.getInt("max_tokens"))
        assertEquals(1200, AnswerPurpose.INTERVIEW.maxTokens)
    }

    @Test fun truncatedJsonReturnsVisibleContentBeforeReportingIncompleteOutput() {
        val tokens = StringBuilder()
        val error = assertThrows(IOException::class.java) {
            readAnswerJson("""{"choices":[{"finish_reason":"length","message":{"content":"职责一"}}]}""",
                { tokens.append(it) }, "DeepSeek", ProviderProtocol.OPENAI_COMPATIBLE)
        }
        assertEquals("职责一", tokens.toString())
        assertTrue(error.message!!.contains("输出达到长度上限"))
    }


    @Test fun anthropicTruncatedStreamReportsLimitWithoutLosingVisibleText() {
        val stream = """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"职责一"}}

data: {"type":"message_delta","delta":{"stop_reason":"max_tokens"}}

data: {"type":"message_stop"}

"""
        val tokens = StringBuilder()
        val error = assertThrows(IOException::class.java) {
            readAnswerStream(stream.reader().buffered(), { tokens.append(it) }, "Claude",
                ProviderProtocol.ANTHROPIC_MESSAGES)
        }
        assertEquals("职责一", tokens.toString())
        assertTrue(error.message!!.contains("输出达到长度上限"))
    }

}
