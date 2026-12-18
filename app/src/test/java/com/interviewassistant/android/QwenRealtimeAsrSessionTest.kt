package com.interviewassistant.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class QwenRealtimeAsrSessionTest {
    @Before
    fun resetTranscript() {
        TranscriptStore.clear()
        TranscriptStore.invalidate()
    }

    private fun qwenCreds(
        key: String = "fake-bailian-asr-key",
        endpoint: String = DEFAULT_DASHSCOPE_REALTIME_URL,
        providerId: String = QWEN_ASR_ID,
        routeMode: String = SpeechRouteMode.ONLINE_ONLY.wire,
    ) = Credentials(
        deepSeekKey = "fake-text-key",
        dashScopeAsrKey = key,
        dashScopeAsrEndpoint = endpoint,
        speechProviderId = providerId,
        speechRouteMode = routeMode,
    )

    private fun newFinalized(baseline: Long): List<String> {
        val state = TranscriptStore.state.value
        val delta = (state.finalizedCount - baseline).toInt().coerceAtLeast(0)
        return if (delta == 0) emptyList() else state.finalized.takeLast(delta)
    }

    private class FakeWebSocket(
        private val request: Request,
        private val listener: WebSocketListener,
        private val sendResult: Boolean = true,
        private val queueSizeValue: Long = 0L,
    ) : WebSocket {
        val sent = CopyOnWriteArrayList<String>()
        @Volatile var canceled = 0
        @Volatile var closed = 0

        override fun request(): Request = request
        override fun queueSize(): Long = queueSizeValue
        override fun send(text: String): Boolean {
            if (!sendResult) return false
            sent += text
            return true
        }

        override fun send(bytes: ByteString): Boolean = send(bytes.utf8())
        override fun close(code: Int, reason: String?): Boolean {
            closed++
            return true
        }

        override fun cancel() {
            canceled++
        }

        fun open() {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()
            listener.onOpen(this, response)
        }

        fun message(text: String) = listener.onMessage(this, text)
        fun failure(error: Throwable = IOException("simulated"), response: Response? = null) =
            listener.onFailure(this, error, response)

        fun closing(code: Int = 1000, reason: String = "") = listener.onClosing(this, code, reason)

        fun sentJson(): List<JSONObject> = sent.map { JSONObject(it) }
    }

    private class FakeTransport : RealtimeWebSocketTransport {
        val requests = ArrayList<Request>()
        val sockets = ArrayList<FakeWebSocket>()
        override fun connect(request: Request, listener: WebSocketListener): WebSocket {
            requests += request
            return FakeWebSocket(request, listener).also { sockets += it }
        }
    }

    private class ManualScheduler : RealtimeTaskScheduler {
        private class Task(val delayMs: Long, val block: () -> Unit) : RealtimeScheduledTask {
            var canceled = false
            override fun cancel() {
                canceled = true
            }
        }

        private val tasks = ArrayList<Task>()
        val pendingCount: Int get() = tasks.count { !it.canceled }
        val lastDelayMs: Long get() = tasks.lastOrNull()?.delayMs ?: -1L

        override fun schedule(delayMs: Long, task: () -> Unit): RealtimeScheduledTask =
            Task(delayMs, task).also { tasks += it }

        fun runNext() {
            val task = tasks.firstOrNull { !it.canceled } ?: return
            tasks.remove(task)
            task.block()
        }
    }

    @Test
    fun credentialJsonRoundTripRedactionAndConfigValidation() {
        val customEndpoint = "https://dashscope-intl.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime"
        val creds = Credentials(
            deepSeekKey = "fake-text-key",
            model = "custom-text-model",
            dashScopeAsrKey = "fake-bailian-asr-key",
            dashScopeAsrEndpoint = customEndpoint,
            speechProviderId = QWEN_ASR_ID,
            speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
            providers = listOf(
                ProviderProfile(
                    QWEN_PRESET_ID, "通义千问 · 百炼",
                    "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
                    listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL,
                ),
            ),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
        )
        val json = credentialsToJson(creds)
        assertEquals("fake-bailian-asr-key", json.getString("dashScopeAsrKey"))
        assertEquals(customEndpoint, json.getString("dashScopeAsrEndpoint"))
        val restored = credentialsFromJson(json)
        assertEquals("fake-bailian-asr-key", restored.dashScopeAsrKey)
        assertEquals(customEndpoint, restored.dashScopeAsrEndpoint)
        assertEquals(QWEN_ASR_ID, restored.speechProviderId)
        assertEquals(SpeechRouteMode.ONLINE_ONLY, selectedSpeechRouteMode(restored))
        assertEquals("fake-text-key", restored.deepSeekKey)
        assertEquals("fake-qwen-text-key", selectedTextProvider(restored)?.apiKey)
        assertFalse(restored.toString().contains("fake-bailian-asr-key"))
        assertFalse(restored.toString().contains("fake-text-key"))
        assertTrue(restored.toString().contains("dashScopeAsrKey=[REDACTED]"))

        val legacy = credentialsFromJson(
            JSONObject("""{"deepSeekKey":"fake-text","speechProviderId":"local"}"""),
        )
        assertEquals("", legacy.dashScopeAsrKey)
        assertEquals(DEFAULT_DASHSCOPE_REALTIME_URL, legacy.dashScopeAsrEndpoint)

        val selectedTextQwen = selectTextModel(Credentials(), QWEN_PRESET_ID, QWEN_DEFAULT_MODEL)
        val textOnlyQwen = putProvider(
            selectedTextQwen,
            selectedTextQwen.providers.single().copy(apiKey = "fake-qwen-text"),
        )
        assertEquals("", textOnlyQwen.dashScopeAsrKey)
        assertEquals("fake-qwen-text", selectedTextProvider(textOnlyQwen)?.apiKey)

        assertEquals(
            "请配置单独的百炼 Qwen 语音识别 API Key",
            asrConfigurationError(Credentials(speechProviderId = QWEN_ASR_ID)),
        )
        assertNull(asrConfigurationError(qwenCreds()))
        assertNull(
            asrConfigurationError(
                qwenCreds(endpoint = "https://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime"),
            ),
        )
        assertEquals(
            "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
            normalizeDashScopeRealtimeEndpoint(
                "https://dashscope.aliyuncs.com/api-ws/v1/realtime?model=qwen3-asr-flash-realtime",
            ),
        )
        listOf(
            "ws://dashscope.aliyuncs.com/api-ws/v1/realtime",
            "http://dashscope.aliyuncs.com/api-ws/v1/realtime",
            "wss://user:pass@dashscope.aliyuncs.com/api-ws/v1/realtime",
            "wss://dashscope.aliyuncs.com:8443/api-ws/v1/realtime",
            "wss:///api-ws/v1/realtime",
            "not a url",
        ).forEach { invalid ->
            assertNotNull("expected invalid endpoint: $invalid", asrConfigurationError(qwenCreds(endpoint = invalid)))
            assertThrows(IllegalArgumentException::class.java) { normalizeDashScopeRealtimeEndpoint(invalid) }
        }
    }

    @Test
    fun streamsPcmAndParsesEnglishMixedSpeechTechnicalTermsAndPauses() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = QwenRealtimeAsrSession(
            credentials = qwenCreds(),
            language = "en-US",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
        )
        val baseline = TranscriptStore.state.value.finalizedCount
        session.connect()

        assertEquals(1, transport.requests.size)
        val request = transport.requests.single()
        assertEquals("Bearer fake-bailian-asr-key", request.header("Authorization"))
        assertEquals("dashscope.aliyuncs.com", request.url.host)
        assertEquals("/api-ws/v1/realtime", request.url.encodedPath)
        assertEquals("qwen3-asr-flash-realtime", request.url.queryParameter("model"))
        assertTrue(request.url.isHttps)

        val socket = transport.sockets.single()
        socket.open()
        assertNull(startup.single())
        val update = socket.sentJson().single()
        assertEquals("session.update", update.getString("type"))
        val sessionObject = update.getJSONObject("session")
        assertEquals("pcm16", sessionObject.getString("input_audio_format"))
        assertEquals(16_000, sessionObject.getInt("sample_rate"))
        assertEquals("en", sessionObject.getJSONObject("input_audio_transcription").getString("language"))
        assertEquals("server_vad", sessionObject.getJSONObject("turn_detection").getString("type"))

        val samples = shortArrayOf(0x0102, -1, 0x7fff)
        session.sendAudio(samples, samples.size)
        val append = socket.sentJson()[1]
        assertEquals("input_audio_buffer.append", append.getString("type"))
        assertArrayEquals(
            byteArrayOf(0x02, 0x01, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f),
            Base64.getDecoder().decode(append.getString("audio")),
        )

        socket.message(
            JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "item-1").toString(),
        )
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.text")
                .put("item_id", "item-1").put("text", "I used ").put("stash", "Spring").toString(),
        )
        assertEquals("I used Spring", TranscriptStore.state.value.partial)
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.text")
                .put("item_id", "item-1").put("text", "I used Spring Boot").put("stash", "and Redis").toString(),
        )
        assertEquals("I used Spring Boot and Redis", TranscriptStore.state.value.partial)
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "item-1")
                .put("transcript", "I used Spring Boot and Redis to build a high-concurrency cache.").toString(),
        )
        assertEquals("", TranscriptStore.state.value.partial)

        // Pause boundary starts a new speech item with Chinese-English code-switching and technical terms.
        socket.message(
            JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "item-2").toString(),
        )
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.text")
                .put("item_id", "item-2").put("text", "我负责").put("stash", "Kubernetes").toString(),
        )
        assertEquals("我负责Kubernetes", TranscriptStore.state.value.partial)
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "item-2")
                .put("transcript", "我负责 Kubernetes 集群的灰度发布，使用 gRPC 和 MySQL InnoDB。").toString(),
        )
        // Duplicate completed for the same item is ignored.
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "item-2")
                .put("transcript", "我负责 Kubernetes 集群的灰度发布，使用 gRPC 和 MySQL InnoDB。").toString(),
        )
        assertEquals(
            listOf(
                "I used Spring Boot and Redis to build a high-concurrency cache.",
                "我负责 Kubernetes 集群的灰度发布，使用 gRPC 和 MySQL InnoDB。",
            ),
            newFinalized(baseline),
        )
        assertEquals(TranscriptEntrySource.QWEN_ASR, TranscriptStore.state.value.source)

        // A silent pause boundary with an empty transcript never appends a blank final.
        socket.message(
            JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "item-3").toString(),
        )
        socket.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "item-3").put("transcript", "   ").toString(),
        )
        assertEquals(2, newFinalized(baseline).size)
        assertEquals(AssistPipelineStage.ASR_NO_TEXT, TranscriptStore.state.value.stage)

        session.stop()
        assertTrue(socket.canceled >= 1)
    }

    @Test
    fun mapsLanguageModesAndJoinsTranscriptFragments() {
        assertEquals("zh", qwenRealtimeLanguage("zh-CN"))
        assertEquals("en", qwenRealtimeLanguage("en-US"))
        assertEquals("auto", qwenRealtimeLanguage("auto"))
        assertEquals("hello world", joinRealtimeTranscriptParts("hello", "world"))
        assertEquals("我用 Spring", joinRealtimeTranscriptParts("我用 ", "Spring"))
        assertEquals("我用Spring", joinRealtimeTranscriptParts("我用", "Spring"))
        assertEquals("你好世界", joinRealtimeTranscriptParts("你好", "世界"))
    }

    @Test
    fun recoversFromTransientDisconnectWithSingleBoundedSocketAndIgnoresLateFinals() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val session = QwenRealtimeAsrSession(
            credentials = qwenCreds(),
            language = "auto",
            onStartup = null,
            transport = transport,
            scheduler = scheduler,
            maxReconnectAttempts = 2,
            reconnectBaseDelayMs = 10L,
        )
        val baseline = TranscriptStore.state.value.finalizedCount
        session.connect()
        val first = transport.sockets.single()
        first.open()

        first.failure(IOException("network drop"))
        assertTrue(first.canceled >= 1)
        assertEquals(1, transport.sockets.size)
        assertEquals(1, scheduler.pendingCount)
        assertTrue(scheduler.lastDelayMs in 1..5_000L)
        assertTrue(TranscriptStore.state.value.status.contains("正在重连"))

        // Audio arriving while reconnecting is buffered rather than sent to a parallel socket.
        val buffered = shortArrayOf(10, 20)
        session.sendAudio(buffered, buffered.size)
        assertEquals(1, transport.sockets.size)

        scheduler.runNext()
        assertEquals(2, transport.sockets.size)
        val second = transport.sockets[1]
        second.open()
        val secondSent = second.sentJson()
        assertEquals("session.update", secondSent[0].getString("type"))
        assertTrue(secondSent.drop(1).any { it.getString("type") == "input_audio_buffer.append" })

        // A late final from the closed socket is ignored.
        first.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "stale-1").put("transcript", "stale duplicate").toString(),
        )
        assertTrue(newFinalized(baseline).isEmpty())

        second.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "item-a").put("transcript", "recovered speech").toString(),
        )
        assertEquals(listOf("recovered speech"), newFinalized(baseline))

        // Second transient failure consumes the last bounded reconnect attempt.
        second.failure(IOException("drop 2"))
        assertEquals(1, scheduler.pendingCount)
        scheduler.runNext()
        assertEquals(3, transport.sockets.size)
        val third = transport.sockets[2]
        third.open()

        // Third failure exhausts the bounded recovery budget; no infinite reconnect loop starts.
        third.failure(IOException("drop 3"))
        assertEquals(0, scheduler.pendingCount)
        assertEquals(3, transport.sockets.size)
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
        assertTrue(TranscriptStore.state.value.status.contains("连接中断"))
        third.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "late-3").put("transcript", "late after stop").toString(),
        )
        assertEquals(listOf("recovered speech"), newFinalized(baseline))
    }

    @Test
    fun handshakeAuthFailureIsTerminalWithoutReconnect() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = QwenRealtimeAsrSession(
            credentials = qwenCreds(),
            language = "zh-CN",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
        )
        session.connect()
        val socket = transport.sockets.single()
        val response = Response.Builder()
            .request(socket.request())
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("{}".toResponseBody("application/json".toMediaType()))
            .build()
        socket.failure(IOException("auth"), response)

        assertEquals(0, scheduler.pendingCount)
        assertTrue(startup.single().orEmpty().contains("凭证"))
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
        assertEquals(1, transport.sockets.size)
    }

    @Test
    fun stopAndGenerationGuardPreventLateAndDuplicateFinals() {
        val transportB = FakeTransport()
        val sessionB = QwenRealtimeAsrSession(
            credentials = qwenCreds(),
            language = "auto",
            onStartup = null,
            transport = transportB,
            scheduler = ManualScheduler(),
        )
        sessionB.connect()
        val socketB = transportB.sockets.single()
        socketB.open()

        // Starting a new session advances the TranscriptStore generation (provider/session switch).
        val transportC = FakeTransport()
        val sessionC = QwenRealtimeAsrSession(
            credentials = qwenCreds(),
            language = "auto",
            onStartup = null,
            transport = transportC,
            scheduler = ManualScheduler(),
        )
        val baselineC = TranscriptStore.state.value.finalizedCount
        sessionC.connect()
        val socketC = transportC.sockets.single()
        socketC.open()

        // Old session B is still open, but its generation is stale and must not emit finals.
        socketB.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "b-1").put("transcript", "stale B final").toString(),
        )
        assertTrue(newFinalized(baselineC).isEmpty())

        socketC.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "c-1").put("transcript", "current C final").toString(),
        )
        socketC.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "c-1").put("transcript", "current C final").toString(),
        )
        assertEquals(listOf("current C final"), newFinalized(baselineC))

        sessionC.stop()
        socketC.message(
            JSONObject().put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "c-2").put("transcript", "late C final").toString(),
        )
        assertEquals(listOf("current C final"), newFinalized(baselineC))
        sessionB.stop()
        assertTrue(socketB.canceled >= 1)
    }

    @Test
    fun preservesDoubaoLocalRoutesTextModelAndNeverAutoSwitchesReviewProvider() {
        assertNull(asrConfigurationError(Credentials(speechProviderId = LOCAL_ASR_ID)))
        assertEquals(
            "请配置豆包语音识别 App ID、Token 和资源 ID",
            asrConfigurationError(Credentials(speechProviderId = DOUBAO_ASR_ID)),
        )
        assertNull(
            asrConfigurationError(
                Credentials(
                    speechProviderId = DOUBAO_ASR_ID,
                    doubaoAppId = "fake-id",
                    doubaoToken = "fake-token",
                    doubaoResource = "fake-resource",
                ),
            ),
        )

        val base = Credentials(
            deepSeekKey = "fake-text",
            model = "fake-text-model",
            dashScopeAsrKey = "fake-bailian",
            speechProviderId = QWEN_ASR_ID,
        )
        assertEquals(QWEN_ASR_ID, onlineSpeechProviderId(base))
        val online = selectSpeechRoute(base, SpeechRouteMode.ONLINE_ONLY)
        assertEquals(QWEN_ASR_ID, online.speechProviderId)
        assertEquals(QWEN_ASR_ID, selectedSpeechProvider(online))
        val local = selectSpeechRoute(online, SpeechRouteMode.LOCAL_ONLY)
        assertEquals(LOCAL_ASR_ID, local.speechProviderId)
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(local))
        val hybrid = selectSpeechRoute(online, SpeechRouteMode.SMART_HYBRID)
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(hybrid))
        assertEquals(QWEN_ASR_ID, hybrid.speechProviderId)
        assertNull(asrConfigurationError(hybrid))
        val dual = selectSpeechRoute(online, SpeechRouteMode.DUAL_COMPARE)
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(dual))
        assertEquals(QWEN_ASR_ID, dual.speechProviderId)
        assertNull(asrConfigurationError(dual))

        // Selecting Qwen ASR leaves the text answer model and key untouched.
        assertEquals("fake-text", online.deepSeekKey)
        assertEquals("fake-text-model", online.model)
        assertEquals("fake-text", selectedTextProvider(online)?.apiKey)
        assertEquals("fake-text-model", selectedTextProvider(online)?.model)

        // Online review for Qwen never sends audio or falls back to another paid provider.
        val httpRequests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            httpRequests += chain.request()
            error("unexpected network request")
        }.build()
        try {
            val engine = OnlineAsrReviewEngine(
                client,
                openDoubaoWebSocket = { _, _ -> error("unexpected websocket") },
            )
            val outcomes = ArrayList<SpeechReviewOutcome>()
            engine.review(
                Credentials(
                    deepSeekAsrKey = "fake-deepseek-asr",
                    dashScopeAsrKey = "fake-bailian",
                    speechProviderId = QWEN_ASR_ID,
                    speechRouteMode = SpeechRouteMode.DUAL_COMPARE.wire,
                ),
                ByteArray(64) { 1 },
                "zh-CN",
            ) { outcomes += it }
            assertEquals("UNSUPPORTED", outcomes.single().errorClass)
            assertTrue(httpRequests.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
        }

        assertEquals(TranscriptEntrySource.QWEN_ASR, TranscriptEntrySource.fromSpeechProviderId(QWEN_ASR_ID))
        assertEquals(TranscriptEntrySource.QWEN_ASR, TranscriptEntrySource.fromWire("qwen_asr"))
    }
}
