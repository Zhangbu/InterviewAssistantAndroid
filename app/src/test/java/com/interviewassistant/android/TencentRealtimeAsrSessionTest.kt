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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

class TencentRealtimeAsrSessionTest {
    @Before
    fun resetTranscript() {
        TranscriptStore.clear()
        TranscriptStore.invalidate()
    }

    private fun tencentCreds(
        appId: String = "1250000000",
        secretId: String = "AKIDfakeTencentSecretId",
        secretKey: String = "fake-tencent-secret-key-Qz7",
        engineModel: String = "",
        providerId: String = TENCENT_ASR_ID,
        routeMode: String = SpeechRouteMode.ONLINE_ONLY.wire,
    ) = Credentials(
        deepSeekKey = "fake-text-key",
        model = "fake-text-model",
        tencentAsrAppId = appId,
        tencentAsrSecretId = secretId,
        tencentAsrSecretKey = secretKey,
        tencentAsrEngineModel = engineModel,
        speechProviderId = providerId,
        speechRouteMode = routeMode,
    )

    private fun newFinalized(baseline: Long): List<String> {
        val state = TranscriptStore.state.value
        val delta = (state.finalizedCount - baseline).toInt().coerceAtLeast(0)
        return if (delta == 0) emptyList() else state.finalized.takeLast(delta)
    }

    private fun tencentResult(sliceType: Int, index: Int, text: String): String =
        JSONObject()
            .put("code", 0)
            .put("message", "success")
            .put("voice_id", "voice-test-1")
            .put(
                "result",
                JSONObject()
                    .put("slice_type", sliceType)
                    .put("index", index)
                    .put("voice_text_str", text),
            )
            .toString()

    private class FakeWebSocket(
        private val request: Request,
        private val listener: WebSocketListener,
        private val sendResult: Boolean = true,
        private val queueSizeValue: Long = 0L,
    ) : WebSocket {
        val sentText = CopyOnWriteArrayList<String>()
        val sentBytes = CopyOnWriteArrayList<ByteString>()
        @Volatile var canceled = 0
        @Volatile var closed = 0

        override fun request(): Request = request
        override fun queueSize(): Long = queueSizeValue
        override fun send(text: String): Boolean {
            if (!sendResult) return false
            sentText += text
            return true
        }

        override fun send(bytes: ByteString): Boolean {
            if (!sendResult) return false
            sentBytes += bytes
            return true
        }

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
        val textProfile = ProviderProfile(
            QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL,
        )
        val creds = Credentials(
            deepSeekKey = "fake-text-key",
            model = "custom-text-model",
            providers = listOf(textProfile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
            tencentAsrAppId = "1250000000",
            tencentAsrSecretId = "AKIDfakeTencentSecretId",
            tencentAsrSecretKey = "fake-tencent-secret-key-Qz7",
            tencentAsrEngineModel = TENCENT_ASR_ENGINE_ZH_EN,
            speechProviderId = TENCENT_ASR_ID,
            speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
        )
        val json = credentialsToJson(creds)
        assertEquals("1250000000", json.getString("tencentAsrAppId"))
        assertEquals("AKIDfakeTencentSecretId", json.getString("tencentAsrSecretId"))
        assertEquals("fake-tencent-secret-key-Qz7", json.getString("tencentAsrSecretKey"))
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, json.getString("tencentAsrEngineModel"))
        val restored = credentialsFromJson(json)
        assertEquals("1250000000", restored.tencentAsrAppId)
        assertEquals("AKIDfakeTencentSecretId", restored.tencentAsrSecretId)
        assertEquals("fake-tencent-secret-key-Qz7", restored.tencentAsrSecretKey)
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, restored.tencentAsrEngineModel)
        assertEquals(TENCENT_ASR_ID, restored.speechProviderId)
        assertEquals(SpeechRouteMode.ONLINE_ONLY, selectedSpeechRouteMode(restored))
        assertEquals("fake-text-key", restored.deepSeekKey)
        assertEquals("fake-qwen-text-key", selectedTextProvider(restored)?.apiKey)
        val rendered = restored.toString()
        assertFalse(rendered.contains("1250000000"))
        assertFalse(rendered.contains("AKIDfakeTencentSecretId"))
        assertFalse(rendered.contains("fake-tencent-secret-key-Qz7"))
        assertFalse(rendered.contains("fake-text-key"))
        assertTrue(rendered.contains("tencentAsrAppId=[REDACTED]"))
        assertTrue(rendered.contains("tencentAsrSecretId=[REDACTED]"))
        assertTrue(rendered.contains("tencentAsrSecretKey=[REDACTED]"))

        val legacy = credentialsFromJson(
            JSONObject("""{"deepSeekKey":"fake-text","speechProviderId":"local"}"""),
        )
        assertEquals("", legacy.tencentAsrAppId)
        assertEquals("", legacy.tencentAsrSecretId)
        assertEquals("", legacy.tencentAsrSecretKey)
        assertEquals("", legacy.tencentAsrEngineModel)

        assertEquals(TENCENT_ASR_CONFIG_MISSING_MESSAGE, asrConfigurationError(Credentials(speechProviderId = TENCENT_ASR_ID)))
        assertEquals(
            TENCENT_ASR_CONFIG_MISSING_MESSAGE,
            asrConfigurationError(tencentCreds(secretKey = "   ")),
        )
        assertEquals(
            TENCENT_ASR_APP_ID_INVALID_MESSAGE,
            asrConfigurationError(tencentCreds(appId = "125abc")),
        )
        assertEquals(
            TENCENT_ASR_ENGINE_INVALID_MESSAGE,
            asrConfigurationError(tencentCreds(engineModel = "16k_zh_bad")),
        )
        assertNull(asrConfigurationError(tencentCreds()))
        assertNull(asrConfigurationError(tencentCreds(engineModel = TENCENT_ASR_ENGINE_ZH)))
    }

    @Test
    fun deterministicHmacSignatureAndSignedUrlOrder() {
        // RFC 2202 HMAC-SHA1 test vector 1: key = 0x0b * 20, data = "Hi There".
        assertEquals(
            "thcxhlUFcmTii8C2+zeMjvFGvgA=",
            tencentRealtimeHmacSha1("\u000b".repeat(20), "Hi There"),
        )

        val appId = "1250000000"
        val secretId = "AKIDfakeTencentSecretId"
        val secretKey = "fake-tencent-secret-key-Qz7"
        val engine = TENCENT_ASR_ENGINE_EN
        val timestamp = 1700000000L
        val expired = timestamp + TENCENT_ASR_SIGNATURE_EXPIRY_SECONDS
        val nonce = 123456789L
        val voiceId = "voice-test-1"
        val expectedQuery = "engine_model_type=16k_en&expired=1700086400&needvad=1&nonce=123456789" +
            "&secretid=AKIDfakeTencentSecretId&timestamp=1700000000&voice_format=1&voice_id=voice-test-1"
        val original = "asr.cloud.tencent.com/asr/v2/1250000000?$expectedQuery"
        val expectedSignature = tencentRealtimeHmacSha1(secretKey, original)
        val url = buildTencentRealtimeSignedUrl(
            appId = appId,
            secretId = secretId,
            secretKey = secretKey,
            engineModel = engine,
            timestampSeconds = timestamp,
            expiredSeconds = expired,
            nonce = nonce,
            voiceId = voiceId,
        )
        assertEquals(
            "wss://$original&signature=${URLEncoder.encode(expectedSignature, "UTF-8")}",
            url,
        )
        assertTrue(url.startsWith("wss://asr.cloud.tencent.com/asr/v2/1250000000?engine_model_type="))
        assertFalse(url.contains(secretKey))
        assertTrue(url.contains("&signature="))

        assertEquals(TencentAsrErrorKind.AUTH, classifyTencentAsrError(4002, "anything"))
        assertEquals(TencentAsrErrorKind.AUTH, classifyTencentAsrError(4001, "signature verification failed"))
        assertEquals(TencentAsrErrorKind.QUOTA, classifyTencentAsrError(4003, "no permission"))
        assertEquals(TencentAsrErrorKind.QUOTA, classifyTencentAsrError(4004, "insufficient balance"))
        assertEquals(TencentAsrErrorKind.QUOTA, classifyTencentAsrError(4008, "resource package exhausted"))
        assertEquals(TencentAsrErrorKind.QUOTA, classifyTencentAsrError(4001, "账户欠费，额度已用尽"))
        assertEquals(TencentAsrErrorKind.TRANSIENT, classifyTencentAsrError(5000, "internal error"))
        assertEquals(TencentAsrErrorKind.TRANSIENT, classifyTencentAsrError(4001, "server busy, timeout"))
        assertEquals(TencentAsrErrorKind.FATAL, classifyTencentAsrError(4001, "invalid parameter"))
    }

    @Test
    fun engineSelectionUsesLanguageOrExplicitOverride() {
        assertEquals(TENCENT_ASR_ENGINE_ZH, tencentAsrEngineModelForLanguage("zh-CN"))
        assertEquals(TENCENT_ASR_ENGINE_EN, tencentAsrEngineModelForLanguage("en-US"))
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, tencentAsrEngineModelForLanguage("auto"))
        assertEquals(TENCENT_ASR_ENGINE_ZH, resolveTencentAsrEngineModel("", "zh-CN"))
        assertEquals(TENCENT_ASR_ENGINE_EN, resolveTencentAsrEngineModel("", "en-US"))
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, resolveTencentAsrEngineModel("", "auto"))
        assertEquals(TENCENT_ASR_ENGINE_EN, resolveTencentAsrEngineModel(" 16k_en ", "zh-CN"))
        assertEquals(TENCENT_ASR_ENGINE_ZH_EN, resolveTencentAsrEngineModel("16k_zh_en", "en-US"))
    }

    @Test
    fun streamsBinaryPcmBuffersBeforeOpenAndEmitsFinalsStrictlyOnce() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "en-US",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
            clockSeconds = { 1700000000L },
            nonceGenerator = { 123456789L },
            voiceIdGenerator = { "voice-test-1" },
        )
        val baseline = TranscriptStore.state.value.finalizedCount
        session.connect()

        assertEquals(1, transport.requests.size)
        val request = transport.requests.single()
        assertEquals("asr.cloud.tencent.com", request.url.host)
        assertEquals("/asr/v2/1250000000", request.url.encodedPath)
        assertEquals("16k_en", request.url.queryParameter("engine_model_type"))
        assertEquals("1700000000", request.url.queryParameter("timestamp"))
        assertEquals("1700086400", request.url.queryParameter("expired"))
        assertEquals("1", request.url.queryParameter("needvad"))
        assertEquals("123456789", request.url.queryParameter("nonce"))
        assertEquals("AKIDfakeTencentSecretId", request.url.queryParameter("secretid"))
        assertEquals("1", request.url.queryParameter("voice_format"))
        assertEquals("voice-test-1", request.url.queryParameter("voice_id"))
        val signature = request.url.queryParameter("signature")
        assertNotNull(signature)
        assertTrue(request.url.isHttps)
        assertFalse(request.url.toString().contains("fake-tencent-secret-key-Qz7"))

        val socket = transport.sockets.single()
        // Audio before open is buffered and never streamed to the socket.
        val early = shortArrayOf(0x0102, -1, 0x7fff)
        session.sendAudio(early, early.size)
        assertTrue(socket.sentBytes.isEmpty())

        socket.open()
        assertNull(startup.single())
        assertEquals("腾讯云实时转写中", TranscriptStore.state.value.status)
        assertEquals(1, socket.sentBytes.size)
        assertArrayEquals(
            byteArrayOf(0x02, 0x01, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f),
            socket.sentBytes.single().toByteArray(),
        )

        val live = shortArrayOf(100, -200)
        session.sendAudio(live, live.size)
        assertEquals(2, socket.sentBytes.size)
        val livePcm = ByteBuffer.wrap(socket.sentBytes[1].toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(100.toShort(), livePcm.short)
        assertEquals((-200).toShort(), livePcm.short)

        // slice_type 0 (sentence start) does not emit text.
        socket.message(tencentResult(0, 0, ""))
        assertEquals("", TranscriptStore.state.value.partial)

        socket.message(tencentResult(1, 0, "I used Spring"))
        assertEquals("I used Spring", TranscriptStore.state.value.partial)

        socket.message(tencentResult(2, 0, "I used Spring Boot."))
        assertEquals("", TranscriptStore.state.value.partial)
        // Duplicate final for the same result.index is ignored.
        socket.message(tencentResult(2, 0, "I used Spring Boot."))

        socket.message(tencentResult(2, 1, "我负责 Kubernetes 集群。"))
        assertEquals(
            listOf("I used Spring Boot.", "我负责 Kubernetes 集群。"),
            newFinalized(baseline),
        )
        assertEquals(TranscriptEntrySource.TENCENT_ASR, TranscriptStore.state.value.source)

        // Empty final never appends a blank transcript entry.
        socket.message(tencentResult(2, 2, "   "))
        assertEquals(2, newFinalized(baseline).size)
        assertEquals(AssistPipelineStage.ASR_NO_TEXT, TranscriptStore.state.value.stage)

        session.stop()
        assertTrue(socket.sentText.any { JSONObject(it).optString("type") == "end" })
        assertTrue(socket.closed >= 1)

        // Late callbacks after stop never emit.
        socket.message(tencentResult(2, 3, "late after stop"))
        assertEquals(2, newFinalized(baseline).size)
        assertFalse(TranscriptStore.state.value.status.contains("fake-tencent-secret-key-Qz7"))
        assertFalse(TranscriptStore.state.value.status.contains(signature!!))
    }

    @Test
    fun authFailureIsTerminalWithoutReconnectOrSecretLeak() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "zh-CN",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
            clockSeconds = { 1700000000L },
            nonceGenerator = { 123456789L },
            voiceIdGenerator = { "voice-test-1" },
        )
        session.connect()
        val socket = transport.sockets.single()
        socket.open()
        assertNull(startup.single())
        val signature = transport.requests.single().url.queryParameter("signature")!!
        socket.message(
            JSONObject()
                .put("code", 4002)
                .put("message", "signature verification failed for fake-tencent-secret-key-Qz7 $signature")
                .toString(),
        )

        assertEquals(0, scheduler.pendingCount)
        assertEquals(1, transport.sockets.size)
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
        val status = TranscriptStore.state.value.status
        assertTrue(status.contains("凭证"))
        assertFalse(status.contains("fake-tencent-secret-key-Qz7"))
        assertFalse(status.contains(signature))
    }

    @Test
    fun handshakeAuthFailureIsTerminalWithoutReconnect() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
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
    fun quotaExhaustionStopsCleanlyWithoutAutoSwitchOrReconnect() {
        listOf(4003, 4004, 4008).forEach { code ->
            TranscriptStore.clear()
            TranscriptStore.invalidate()
            val transport = FakeTransport()
            val scheduler = ManualScheduler()
            val session = TencentRealtimeAsrSession(
                credentials = tencentCreds(),
                language = "auto",
                onStartup = null,
                transport = transport,
                scheduler = scheduler,
            )
            session.connect()
            val socket = transport.sockets.single()
            socket.open()
            socket.message(
                JSONObject()
                    .put("code", code)
                    .put("message", "resource package exhausted, insufficient balance, 欠费 额度 资源包")
                    .toString(),
            )

            assertEquals(0, scheduler.pendingCount)
            assertEquals(1, transport.sockets.size)
            assertEquals(1, transport.requests.size)
            assertFalse(TranscriptStore.state.value.active)
            assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
            val status = TranscriptStore.state.value.status
            assertTrue(status.contains("额度"))
            assertTrue(status.contains("腾讯云控制台"))
            assertTrue(status.contains("不会自动切换"))
            assertFalse(status.contains("fake-tencent-secret-key-Qz7"))
            assertFalse(status.contains(transport.requests.single().url.queryParameter("signature")!!))
        }

        // Message-based quota errors are also terminal without reconnect or provider fallback.
        TranscriptStore.clear()
        TranscriptStore.invalidate()
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val session = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transport,
            scheduler = scheduler,
        )
        session.connect()
        val socket = transport.sockets.single()
        socket.open()
        socket.message(JSONObject().put("code", 4001).put("message", "服务未开通").toString())
        assertEquals(0, scheduler.pendingCount)
        assertEquals(1, transport.sockets.size)
        assertTrue(TranscriptStore.state.value.status.contains("额度"))
        assertFalse(TranscriptStore.state.value.active)
    }

    @Test
    fun transientDisconnectReconnectsWithSingleBoundedSocketAndIgnoresLateFinals() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val session = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transport,
            scheduler = scheduler,
            maxReconnectAttempts = 2,
            reconnectBaseDelayMs = 10L,
            clockSeconds = { 1700000000L },
            nonceGenerator = { 123456789L },
            voiceIdGenerator = { "voice-test-1" },
        )
        val baseline = TranscriptStore.state.value.finalizedCount
        session.connect()
        assertEquals("16k_zh_en", transport.requests.single().url.queryParameter("engine_model_type"))
        val first = transport.sockets.single()
        first.open()

        first.failure(IOException("network drop"))
        assertTrue(first.canceled >= 1)
        assertEquals(1, transport.sockets.size)
        assertEquals(1, scheduler.pendingCount)
        assertTrue(scheduler.lastDelayMs in 1..5_000L)
        assertTrue(TranscriptStore.state.value.status.contains("正在重连"))

        // Audio while reconnecting is buffered, never sent to a parallel socket.
        val buffered = shortArrayOf(10, 20)
        session.sendAudio(buffered, buffered.size)
        assertEquals(1, transport.sockets.size)

        scheduler.runNext()
        assertEquals(2, transport.sockets.size)
        val second = transport.sockets[1]
        second.open()
        assertEquals("腾讯云重连成功，继续转写", TranscriptStore.state.value.status)
        assertEquals(1, second.sentBytes.size)

        // A late final from the closed socket is ignored by socket identity.
        first.message(tencentResult(2, 0, "stale duplicate"))
        assertTrue(newFinalized(baseline).isEmpty())

        second.message(tencentResult(2, 0, "recovered speech"))
        assertEquals(listOf("recovered speech"), newFinalized(baseline))

        // Transient server error triggers the second bounded reconnect attempt.
        second.message(JSONObject().put("code", 5000).put("message", "server internal error").toString())
        assertTrue(second.canceled >= 1)
        assertEquals(1, scheduler.pendingCount)
        scheduler.runNext()
        assertEquals(3, transport.sockets.size)
        val third = transport.sockets[2]
        third.open()

        // Third failure exhausts the recovery budget; no infinite reconnect loop starts.
        third.failure(IOException("drop 3"))
        assertEquals(0, scheduler.pendingCount)
        assertEquals(3, transport.sockets.size)
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
        assertTrue(TranscriptStore.state.value.status.contains("连接中断"))
        third.message(tencentResult(2, 1, "late after stop"))
        assertEquals(listOf("recovered speech"), newFinalized(baseline))
    }

    @Test
    fun stopAndProviderSwitchPreventLateAndDuplicateFinals() {
        // Tencent -> Tencent switch: previous connection closes immediately and stale finals are ignored.
        val transportA = FakeTransport()
        val sessionA = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transportA,
            scheduler = ManualScheduler(),
        )
        sessionA.connect()
        val socketA = transportA.sockets.single()
        socketA.open()

        val transportB = FakeTransport()
        val sessionB = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transportB,
            scheduler = ManualScheduler(),
        )
        val baselineB = TranscriptStore.state.value.finalizedCount
        sessionA.stop()
        assertTrue(socketA.closed >= 1)
        assertTrue(socketA.sentText.any { JSONObject(it).optString("type") == "end" })
        sessionB.connect()
        val socketB = transportB.sockets.single()
        socketB.open()

        socketA.message(tencentResult(2, 0, "stale A final"))
        assertTrue(newFinalized(baselineB).isEmpty())

        socketB.message(tencentResult(2, 0, "current B final"))
        socketB.message(tencentResult(2, 0, "current B final"))
        assertEquals(listOf("current B final"), newFinalized(baselineB))

        sessionB.stop()
        socketB.message(tencentResult(2, 1, "late B final"))
        assertEquals(listOf("current B final"), newFinalized(baselineB))

        // Qwen -> Tencent switch: Qwen session closes and cannot write after Tencent starts.
        val qwenTransport = FakeTransport()
        val qwen = QwenRealtimeAsrSession(
            credentials = Credentials(
                dashScopeAsrKey = "fake-bailian-qwen-key",
                speechProviderId = QWEN_ASR_ID,
                speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
            ),
            language = "auto",
            onStartup = null,
            transport = qwenTransport,
            scheduler = ManualScheduler(),
        )
        qwen.connect()
        val qwenSocket = qwenTransport.sockets.single()
        qwenSocket.open()

        val transportC = FakeTransport()
        val tencentSession = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transportC,
            scheduler = ManualScheduler(),
        )
        val baselineC = TranscriptStore.state.value.finalizedCount
        qwen.stop()
        assertTrue(qwenSocket.canceled >= 1)
        tencentSession.connect()
        val tencentSocket = transportC.sockets.single()
        tencentSocket.open()

        qwenSocket.message(
            JSONObject()
                .put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "qwen-1")
                .put("transcript", "stale qwen final")
                .toString(),
        )
        assertTrue(newFinalized(baselineC).isEmpty())
        tencentSocket.message(tencentResult(2, 0, "tencent after switch"))
        assertEquals(listOf("tencent after switch"), newFinalized(baselineC))
        tencentSession.stop()

        // Tencent -> Local switch: local generation invalidates the stopped Tencent session.
        val transportD = FakeTransport()
        val tencentBeforeLocal = TencentRealtimeAsrSession(
            credentials = tencentCreds(),
            language = "auto",
            onStartup = null,
            transport = transportD,
            scheduler = ManualScheduler(),
        )
        tencentBeforeLocal.connect()
        val socketD = transportD.sockets.single()
        socketD.open()
        val baselineLocal = TranscriptStore.state.value.finalizedCount
        TranscriptStore.begin("本地离线转写中")
        tencentBeforeLocal.stop()
        socketD.message(tencentResult(2, 0, "late tencent after local"))
        assertTrue(newFinalized(baselineLocal).isEmpty())
    }

    @Test
    fun selectingTencentAsrNeverAltersTextAnswerModelConfiguration() {
        val textProfile = ProviderProfile(
            QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL,
        )
        val base = Credentials(
            deepSeekKey = "fake-deepseek-text",
            model = "fake-text-model",
            providers = listOf(textProfile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
            tencentAsrAppId = "1250000000",
            tencentAsrSecretId = "AKIDfakeTencentSecretId",
            tencentAsrSecretKey = "fake-tencent-secret-key-Qz7",
            speechProviderId = QWEN_ASR_ID,
        )
        val tencentSelected = selectSpeechRoute(base, SpeechRouteMode.ONLINE_ONLY)
            .copy(speechProviderId = TENCENT_ASR_ID)
        assertEquals(TENCENT_ASR_ID, selectedSpeechProvider(tencentSelected))
        assertEquals(TENCENT_ASR_ID, onlineSpeechProviderId(tencentSelected))
        assertEquals(base.activeProviderId, tencentSelected.activeProviderId)
        assertEquals(base.activeCustomProviderId, tencentSelected.activeCustomProviderId)
        assertEquals(base.model, tencentSelected.model)
        assertEquals(base.providers, tencentSelected.providers)
        assertEquals(base.deepSeekKey, tencentSelected.deepSeekKey)
        assertEquals("fake-qwen-text-key", selectedTextProvider(tencentSelected)?.apiKey)
        assertEquals(QWEN_DEFAULT_MODEL, selectedTextProvider(tencentSelected)?.model)

        val restored = credentialsFromJson(credentialsToJson(tencentSelected))
        assertEquals(base.activeProviderId, restored.activeProviderId)
        assertEquals(base.activeCustomProviderId, restored.activeCustomProviderId)
        assertEquals(base.model, restored.model)
        assertEquals(base.providers, restored.providers)
        assertEquals(TENCENT_ASR_ID, restored.speechProviderId)
        assertEquals("1250000000", restored.tencentAsrAppId)
        assertEquals("AKIDfakeTencentSecretId", restored.tencentAsrSecretId)
        assertEquals("fake-tencent-secret-key-Qz7", restored.tencentAsrSecretKey)
        assertEquals(TranscriptEntrySource.TENCENT_ASR, TranscriptEntrySource.fromSpeechProviderId(TENCENT_ASR_ID))
        assertEquals(TranscriptEntrySource.TENCENT_ASR, TranscriptEntrySource.fromWire("tencent_asr"))
    }

    @Test
    fun reviewEngineTreatsTencentAsrAsUnsupportedWithoutSwitchingProviders() {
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
                    tencentAsrAppId = "1250000000",
                    tencentAsrSecretId = "AKIDfakeTencentSecretId",
                    tencentAsrSecretKey = "fake-tencent-secret-key-Qz7",
                    speechProviderId = TENCENT_ASR_ID,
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
    }

    @Test
    fun localizesTencentMessages() {
        val exact = listOf(
            "正在连接腾讯云语音识别" to R.string.runtime_asr_tencent_connecting,
            "腾讯云实时转写中" to R.string.runtime_asr_tencent_running,
            "腾讯云重连成功，继续转写" to R.string.runtime_asr_tencent_reconnected,
            "请配置腾讯云语音识别 App ID、SecretId 和 SecretKey" to R.string.runtime_asr_tencent_config,
            "腾讯云语音识别 App ID 必须为纯数字" to R.string.runtime_asr_tencent_app_id_invalid,
            "腾讯云语音识别引擎模型无效，请填写 16k_zh、16k_en 或 16k_zh_en" to R.string.runtime_asr_tencent_engine_invalid,
            "腾讯云语音识别配置无效，请在服务设置中检查凭证" to R.string.runtime_asr_tencent_credentials,
            "腾讯云凭证未通过验证，请在服务设置中检查凭证" to R.string.runtime_asr_tencent_credentials,
            "无法连接腾讯云语音识别，请检查网络后重试" to R.string.runtime_asr_tencent_unreachable,
            "腾讯云语音识别连接中断，请检查网络后重试" to R.string.runtime_asr_tencent_unreachable,
            "腾讯云语音识别失败，请重试" to R.string.runtime_asr_tencent_failed_generic,
            "腾讯云转写连接积压，请重试" to R.string.runtime_asr_tencent_backlog,
            "腾讯云转写响应无效，请重试" to R.string.runtime_asr_tencent_invalid,
            "腾讯云语音识别请求受限（HTTP 429），请稍后重试" to R.string.runtime_asr_tencent_rate_limited,
            TENCENT_ASR_QUOTA_EXHAUSTED_MESSAGE to R.string.runtime_asr_tencent_quota_exhausted,
        )
        exact.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
        }
        UiMessageLocalizer.render("腾讯云连接中断，正在重连（1/2）") { resource, args ->
            assertEquals(R.string.runtime_asr_tencent_reconnecting, resource)
            assertEquals(listOf("1", "2"), args.map { it.toString() })
            "localized"
        }
        UiMessageLocalizer.render("腾讯云凭证未通过验证，请在服务设置中检查凭证（HTTP 401）") { resource, args ->
            assertEquals(R.string.runtime_asr_tencent_http_auth, resource)
            assertEquals("401", args.single())
            "localized"
        }
        UiMessageLocalizer.render("腾讯云连接失败（HTTP 429）") { resource, args ->
            assertEquals(R.string.runtime_asr_tencent_http, resource)
            assertEquals("429", args.single())
            "localized"
        }
        UiMessageLocalizer.render("腾讯云语音识别失败（4001）") { resource, args ->
            assertEquals(R.string.runtime_asr_tencent_failed_code, resource)
            assertEquals("4001", args.single())
            "localized"
        }
    }
}
