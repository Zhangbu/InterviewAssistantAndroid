package com.interviewassistant.android

import okhttp3.MediaType.Companion.toMediaType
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

class FunAsrRealtimeSessionTest {
    @Before
    fun resetTranscript() {
        TranscriptStore.clear()
        TranscriptStore.invalidate()
    }

    private fun funCreds(
        key: String = "fake-bailian-fun-key",
        endpoint: String = DEFAULT_DASHSCOPE_FUN_ASR_URL,
        providerId: String = FUN_ASR_ID,
        routeMode: String = SpeechRouteMode.ONLINE_ONLY.wire,
    ) = Credentials(
        deepSeekKey = "fake-text-key",
        dashScopeAsrKey = key,
        dashScopeFunAsrEndpoint = endpoint,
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

        fun sentJson(): List<JSONObject> = sentText.map { JSONObject(it) }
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

    private fun taskStarted(socket: FakeWebSocket, taskId: String = "task-1") {
        socket.message(
            JSONObject()
                .put("header", JSONObject().put("event", "task-started").put("task_id", taskId))
                .put("payload", JSONObject())
                .toString(),
        )
    }

    private fun resultEvent(
        text: String,
        sentenceEnd: Boolean,
        sentenceId: Any? = 1,
        beginTime: Long? = 0L,
        endTime: Long? = 100L,
    ): String {
        val sentence = JSONObject()
            .put("text", text)
            .put("sentence_end", sentenceEnd)
        if (sentenceId != null) sentence.put("sentence_id", sentenceId)
        if (beginTime != null) sentence.put("begin_time", beginTime)
        if (endTime != null) sentence.put("end_time", endTime)
        return JSONObject()
            .put("header", JSONObject().put("event", "result-generated"))
            .put(
                "payload",
                JSONObject().put("output", JSONObject().put("sentence", sentence)),
            )
            .toString()
    }

    @Test
    fun credentialJsonRoundTripRedactionAndEndpointValidation() {
        val customEndpoint = "https://dashscope-intl.aliyuncs.com/api-ws/v1/inference/"
        val textProfile = ProviderProfile(
            QWEN_PRESET_ID, "通义千问 · 百炼",
            "https://workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", "fake-qwen-text-key",
            listOf(QWEN_DEFAULT_MODEL), QWEN_DEFAULT_MODEL,
        )
        val creds = Credentials(
            deepSeekKey = "fake-text-key",
            model = "custom-text-model",
            dashScopeAsrKey = "fake-bailian-fun-key",
            dashScopeFunAsrEndpoint = customEndpoint,
            speechProviderId = FUN_ASR_ID,
            speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
            providers = listOf(textProfile),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = QWEN_PRESET_ID,
        )
        val json = credentialsToJson(creds)
        assertEquals("fake-bailian-fun-key", json.getString("dashScopeAsrKey"))
        assertEquals(customEndpoint, json.getString("dashScopeFunAsrEndpoint"))
        val restored = credentialsFromJson(json)
        assertEquals("fake-bailian-fun-key", restored.dashScopeAsrKey)
        assertEquals(customEndpoint, restored.dashScopeFunAsrEndpoint)
        assertEquals(FUN_ASR_ID, restored.speechProviderId)
        assertEquals(SpeechRouteMode.ONLINE_ONLY, selectedSpeechRouteMode(restored))
        assertEquals("fake-text-key", restored.deepSeekKey)
        assertEquals("fake-qwen-text-key", selectedTextProvider(restored)?.apiKey)
        assertFalse(restored.toString().contains("fake-bailian-fun-key"))
        assertFalse(restored.toString().contains("fake-text-key"))
        assertTrue(restored.toString().contains("dashScopeFunAsrEndpoint=[REDACTED]"))

        val legacy = credentialsFromJson(
            JSONObject("""{"deepSeekKey":"fake-text","speechProviderId":"local"}"""),
        )
        assertEquals("", legacy.dashScopeAsrKey)
        assertEquals(DEFAULT_DASHSCOPE_FUN_ASR_URL, legacy.dashScopeFunAsrEndpoint)

        assertEquals(
            "请配置单独的百炼 Fun-ASR 语音识别 API Key",
            asrConfigurationError(Credentials(speechProviderId = FUN_ASR_ID)),
        )
        assertNull(asrConfigurationError(funCreds()))
        assertNull(asrConfigurationError(funCreds(endpoint = "https://dashscope.aliyuncs.com/api-ws/v1/inference/")))
        assertEquals(
            "wss://dashscope.aliyuncs.com/api-ws/v1/inference/",
            normalizeDashScopeFunAsrEndpoint("https://dashscope.aliyuncs.com/api-ws/v1/inference/"),
        )
        listOf(
            "ws://dashscope.aliyuncs.com/api-ws/v1/inference/",
            "http://dashscope.aliyuncs.com/api-ws/v1/inference/",
            "wss://user:pass@dashscope.aliyuncs.com/api-ws/v1/inference/",
            "wss://dashscope.aliyuncs.com:8443/api-ws/v1/inference/",
            "wss:///api-ws/v1/inference/",
            "not a url",
        ).forEach { invalid ->
            assertNotNull("expected invalid endpoint: $invalid", asrConfigurationError(funCreds(endpoint = invalid)))
            assertThrows(IllegalArgumentException::class.java) { normalizeDashScopeFunAsrEndpoint(invalid) }
        }
    }

    @Test
    fun runTaskWaitsForTaskStartedStreamsBinaryPcmAndEmitsFinalsStrictlyOnce() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "en-US",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
        )
        val baseline = TranscriptStore.state.value.finalizedCount
        session.connect()

        assertEquals(1, transport.requests.size)
        val request = transport.requests.single()
        assertEquals("Bearer fake-bailian-fun-key", request.header("Authorization"))
        assertEquals("dashscope.aliyuncs.com", request.url.host)
        assertEquals("/api-ws/v1/inference/", request.url.encodedPath)
        assertTrue(request.url.isHttps)

        val socket = transport.sockets.single()
        socket.open()
        val runTask = socket.sentJson().single()
        val header = runTask.getJSONObject("header")
        assertEquals("run-task", header.getString("action"))
        assertTrue(header.getString("task_id").isNotBlank())
        assertEquals("duplex", header.getString("streaming"))
        val payload = runTask.getJSONObject("payload")
        assertEquals("audio", payload.getString("task_group"))
        assertEquals("asr", payload.getString("task"))
        assertEquals("recognition", payload.getString("function"))
        assertEquals("fun-asr-realtime", payload.getString("model"))
        val parameters = payload.getJSONObject("parameters")
        assertEquals("pcm", parameters.getString("format"))
        assertEquals(16_000, parameters.getInt("sample_rate"))
        assertEquals(listOf("en"), parameters.getJSONArray("language_hints").let { array ->
            List(array.length()) { array.getString(it) }
        })
        assertTrue(payload.has("input"))
        assertTrue("startup must wait for task-started", startup.isEmpty())

        // Audio before task-started is buffered and never streamed to the socket.
        val early = shortArrayOf(0x0102, -1, 0x7fff)
        session.sendAudio(early, early.size)
        assertTrue(socket.sentBytes.isEmpty())

        taskStarted(socket)
        assertNull(startup.single())
        assertEquals(1, socket.sentBytes.size)
        assertArrayEquals(
            byteArrayOf(0x02, 0x01, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f),
            socket.sentBytes.single().toByteArray(),
        )
        assertEquals("Fun-ASR 实时转写中", TranscriptStore.state.value.status)

        val live = shortArrayOf(100, -200)
        session.sendAudio(live, live.size)
        assertEquals(2, socket.sentBytes.size)
        val livePcm = ByteBuffer.wrap(socket.sentBytes[1].toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(100.toShort(), livePcm.short)
        assertEquals((-200).toShort(), livePcm.short)

        socket.message(resultEvent("I used Spring", sentenceEnd = false, sentenceId = 1, beginTime = 0L, endTime = null))
        assertEquals("I used Spring", TranscriptStore.state.value.partial)

        socket.message(resultEvent("I used Spring Boot.", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 1_200L))
        assertEquals("", TranscriptStore.state.value.partial)
        // Duplicate final for the same sentence id/time range is ignored.
        socket.message(resultEvent("I used Spring Boot.", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 1_200L))

        socket.message(resultEvent("我负责 Kubernetes 集群。", sentenceEnd = true, sentenceId = 2, beginTime = 1_200L, endTime = 2_400L))
        assertEquals(
            listOf("I used Spring Boot.", "我负责 Kubernetes 集群。"),
            newFinalized(baseline),
        )
        assertEquals(TranscriptEntrySource.FUN_ASR, TranscriptStore.state.value.source)

        // Empty final never appends a blank transcript entry.
        socket.message(resultEvent("   ", sentenceEnd = true, sentenceId = 3, beginTime = 2_400L, endTime = 2_600L))
        assertEquals(2, newFinalized(baseline).size)
        assertEquals(AssistPipelineStage.ASR_NO_TEXT, TranscriptStore.state.value.stage)

        val taskId = header.getString("task_id")
        session.stop()
        val finishTask = socket.sentJson().last()
        assertEquals("finish-task", finishTask.getJSONObject("header").getString("action"))
        assertEquals(taskId, finishTask.getJSONObject("header").getString("task_id"))
        assertEquals("duplex", finishTask.getJSONObject("header").getString("streaming"))
        assertTrue(socket.closed >= 1)

        // Late callbacks after stop never emit.
        socket.message(resultEvent("late after stop", sentenceEnd = true, sentenceId = 4, beginTime = 3_000L, endTime = 4_000L))
        assertEquals(2, newFinalized(baseline).size)
    }

    @Test
    fun mapsLanguageHintsForAllModes() {
        fun hints(value: String) = funAsrLanguageHints(value).let { array ->
            List(array.length()) { array.getString(it) }
        }
        assertEquals(listOf("zh"), hints("zh-CN"))
        assertEquals(listOf("en"), hints("en-US"))
        assertEquals(listOf("zh", "en"), hints("auto"))
    }

    @Test
    fun recoversFromTransientDisconnectWithSingleBoundedSocketAndIgnoresLateFinals() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val session = FunAsrRealtimeSession(
            credentials = funCreds(),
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
        taskStarted(first)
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
        assertEquals("run-task", second.sentJson().single().getJSONObject("header").getString("action"))
        assertTrue(second.sentBytes.isEmpty())
        taskStarted(second)
        assertEquals(1, second.sentBytes.size)

        // A late final from the closed socket is ignored by socket identity.
        first.message(resultEvent("stale duplicate", sentenceEnd = true, sentenceId = 9, beginTime = 0L, endTime = 100L))
        assertTrue(newFinalized(baseline).isEmpty())

        second.message(resultEvent("recovered speech", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 500L))
        assertEquals(listOf("recovered speech"), newFinalized(baseline))

        // Second transient failure consumes the last bounded reconnect attempt.
        second.failure(IOException("drop 2"))
        assertEquals(1, scheduler.pendingCount)
        scheduler.runNext()
        assertEquals(3, transport.sockets.size)
        val third = transport.sockets[2]
        third.open()
        taskStarted(third)

        // Third failure exhausts the recovery budget; no infinite reconnect loop starts.
        third.failure(IOException("drop 3"))
        assertEquals(0, scheduler.pendingCount)
        assertEquals(3, transport.sockets.size)
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
        assertTrue(TranscriptStore.state.value.status.contains("连接中断"))
        third.message(resultEvent("late after stop", sentenceEnd = true, sentenceId = 10, beginTime = 0L, endTime = 100L))
        assertEquals(listOf("recovered speech"), newFinalized(baseline))
    }

    @Test
    fun handshakeAuthFailureIsTerminalWithoutReconnect() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = FunAsrRealtimeSession(
            credentials = funCreds(),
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
    fun taskFailedIsReportedWithoutReconnectOrFallback() {
        val transport = FakeTransport()
        val scheduler = ManualScheduler()
        val startup = ArrayList<String?>()
        val session = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "auto",
            onStartup = { startup += it },
            transport = transport,
            scheduler = scheduler,
        )
        session.connect()
        val socket = transport.sockets.single()
        socket.open()
        socket.message(
            JSONObject()
                .put(
                    "header",
                    JSONObject()
                        .put("event", "task-failed")
                        .put("error_code", "InvalidApiKey")
                        .put("error_message", "Invalid API key"),
                )
                .put("payload", JSONObject())
                .toString(),
        )
        assertEquals(0, scheduler.pendingCount)
        assertEquals(1, transport.sockets.size)
        assertTrue(startup.single().orEmpty().contains("凭证"))
        assertFalse(TranscriptStore.state.value.active)
        assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
    }

    @Test
    fun stopAndSwitchingProvidersPreventLateAndDuplicateFinals() {
        // Fun-ASR -> Fun-ASR switch: previous connection closes immediately and stale finals are ignored.
        val transportA = FakeTransport()
        val sessionA = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "auto",
            onStartup = null,
            transport = transportA,
            scheduler = ManualScheduler(),
        )
        sessionA.connect()
        val socketA = transportA.sockets.single()
        socketA.open()
        taskStarted(socketA)

        val transportB = FakeTransport()
        val sessionB = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "auto",
            onStartup = null,
            transport = transportB,
            scheduler = ManualScheduler(),
        )
        val baselineB = TranscriptStore.state.value.finalizedCount
        sessionA.stop()
        assertTrue(socketA.closed >= 1)
        sessionB.connect()
        val socketB = transportB.sockets.single()
        socketB.open()
        taskStarted(socketB)

        // Old session A is stopped and its generation is stale.
        socketA.message(resultEvent("stale A final", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 100L))
        assertTrue(newFinalized(baselineB).isEmpty())

        socketB.message(resultEvent("current B final", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 100L))
        socketB.message(resultEvent("current B final", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 100L))
        assertEquals(listOf("current B final"), newFinalized(baselineB))

        sessionB.stop()
        socketB.message(resultEvent("late B final", sentenceEnd = true, sentenceId = 2, beginTime = 100L, endTime = 200L))
        assertEquals(listOf("current B final"), newFinalized(baselineB))

        // Qwen -> Fun-ASR switch: Qwen session closes and cannot write after Fun-ASR starts.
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
        val funSession = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "auto",
            onStartup = null,
            transport = transportC,
            scheduler = ManualScheduler(),
        )
        val baselineC = TranscriptStore.state.value.finalizedCount
        qwen.stop()
        assertTrue(qwenSocket.canceled >= 1)
        funSession.connect()
        val funSocket = transportC.sockets.single()
        funSocket.open()
        taskStarted(funSocket)

        qwenSocket.message(
            JSONObject()
                .put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", "qwen-1")
                .put("transcript", "stale qwen final")
                .toString(),
        )
        assertTrue(newFinalized(baselineC).isEmpty())
        funSocket.message(resultEvent("fun after switch", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 200L))
        assertEquals(listOf("fun after switch"), newFinalized(baselineC))
        funSession.stop()

        // Fun-ASR -> Local switch: local generation invalidates the stopped Fun-ASR session.
        val transportD = FakeTransport()
        val funBeforeLocal = FunAsrRealtimeSession(
            credentials = funCreds(),
            language = "auto",
            onStartup = null,
            transport = transportD,
            scheduler = ManualScheduler(),
        )
        funBeforeLocal.connect()
        val socketD = transportD.sockets.single()
        socketD.open()
        taskStarted(socketD)
        val baselineLocal = TranscriptStore.state.value.finalizedCount
        TranscriptStore.begin("本地离线转写中")
        funBeforeLocal.stop()
        socketD.message(resultEvent("late fun after local", sentenceEnd = true, sentenceId = 1, beginTime = 0L, endTime = 100L))
        assertTrue(newFinalized(baselineLocal).isEmpty())
    }

    @Test
    fun selectingFunAsrNeverAltersTextAnswerModelConfiguration() {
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
            dashScopeAsrKey = "fake-bailian-fun-key",
            speechProviderId = QWEN_ASR_ID,
        )
        val funSelected = selectSpeechRoute(base, SpeechRouteMode.ONLINE_ONLY)
            .copy(speechProviderId = FUN_ASR_ID)
        assertEquals(FUN_ASR_ID, selectedSpeechProvider(funSelected))
        assertEquals(base.activeProviderId, funSelected.activeProviderId)
        assertEquals(base.activeCustomProviderId, funSelected.activeCustomProviderId)
        assertEquals(base.model, funSelected.model)
        assertEquals(base.providers, funSelected.providers)
        assertEquals(base.deepSeekKey, funSelected.deepSeekKey)
        assertEquals("fake-qwen-text-key", selectedTextProvider(funSelected)?.apiKey)
        assertEquals(QWEN_DEFAULT_MODEL, selectedTextProvider(funSelected)?.model)

        val restored = credentialsFromJson(credentialsToJson(funSelected))
        assertEquals(base.activeProviderId, restored.activeProviderId)
        assertEquals(base.activeCustomProviderId, restored.activeCustomProviderId)
        assertEquals(base.model, restored.model)
        assertEquals(base.providers, restored.providers)
        assertEquals(FUN_ASR_ID, restored.speechProviderId)
        assertEquals(DEFAULT_DASHSCOPE_FUN_ASR_URL, restored.dashScopeFunAsrEndpoint)
        assertEquals(TranscriptEntrySource.FUN_ASR, TranscriptEntrySource.fromSpeechProviderId(FUN_ASR_ID))
        assertEquals(TranscriptEntrySource.FUN_ASR, TranscriptEntrySource.fromWire("fun_asr"))
    }

    @Test
    fun reviewEngineTreatsFunAsrAsUnsupportedWithoutSwitchingProviders() {
        val httpRequests = CopyOnWriteArrayList<Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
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
                    dashScopeAsrKey = "fake-bailian-fun-key",
                    speechProviderId = FUN_ASR_ID,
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
    fun localizesFunAsrMessages() {
        val exact = listOf(
            "正在连接 Fun-ASR" to R.string.runtime_asr_fun_connecting,
            "Fun-ASR 实时转写中" to R.string.runtime_asr_fun_running,
            "Fun-ASR 正在识别语音" to R.string.runtime_asr_fun_recognizing,
            "Fun-ASR 重连成功，继续转写" to R.string.runtime_asr_fun_reconnected,
            "请配置单独的百炼 Fun-ASR 语音识别 API Key" to R.string.runtime_asr_fun_config,
            "百炼 Fun-ASR 语音识别地址不能为空" to R.string.runtime_asr_fun_endpoint_invalid,
            "Fun-ASR 凭证未通过验证，请在服务设置中检查凭证" to R.string.runtime_asr_fun_credentials,
            "无法连接 Fun-ASR 语音识别，请检查网络后重试" to R.string.runtime_asr_fun_unreachable,
            "Fun-ASR 语音识别失败，请重试" to R.string.runtime_asr_fun_failed_generic,
            "Fun-ASR 转写连接积压，请重试" to R.string.runtime_asr_fun_backlog,
            "Fun-ASR 转写响应无效，请重试" to R.string.runtime_asr_fun_invalid,
        )
        exact.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
        }
        UiMessageLocalizer.render("Fun-ASR 连接中断，正在重连（1/2）") { resource, args ->
            assertEquals(R.string.runtime_asr_fun_reconnecting, resource)
            assertEquals(listOf("1", "2"), args.map { it.toString() })
            "localized"
        }
        UiMessageLocalizer.render("Fun-ASR 凭证未通过验证，请在服务设置中检查凭证（HTTP 401）") { resource, args ->
            assertEquals(R.string.runtime_asr_fun_http_auth, resource)
            assertEquals("401", args.single())
            "localized"
        }
        UiMessageLocalizer.render("Fun-ASR 连接失败（HTTP 429）") { resource, args ->
            assertEquals(R.string.runtime_asr_fun_http, resource)
            assertEquals("429", args.single())
            "localized"
        }
        UiMessageLocalizer.render("Fun-ASR 语音识别失败（InvalidApiKey）") { resource, args ->
            assertEquals(R.string.runtime_asr_fun_failed_code, resource)
            assertEquals("InvalidApiKey", args.single())
            "localized"
        }
    }
}
