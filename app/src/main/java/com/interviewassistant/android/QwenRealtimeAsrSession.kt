package com.interviewassistant.android

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AI-14: injectable WebSocket transport so realtime ASR protocol logic can be verified offline.
 */
internal fun interface RealtimeWebSocketTransport {
    fun connect(request: Request, listener: WebSocketListener): WebSocket
}

internal interface RealtimeScheduledTask {
    fun cancel()
}

internal interface RealtimeTaskScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): RealtimeScheduledTask
}

internal object DefaultRealtimeTaskScheduler : RealtimeTaskScheduler {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "QwenRealtimeAsr").apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): RealtimeScheduledTask {
        val future = executor.schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        return object : RealtimeScheduledTask {
            override fun cancel() {
                future.cancel(false)
            }
        }
    }
}

/**
 * Validates the configurable Bailian/DashScope realtime endpoint. Only encrypted WebSocket
 * transports are accepted so the Bearer key can never be sent over plaintext. HTTPS is normalized
 * to WSS for the WebSocket handshake while preserving path and query parameters.
 */
internal fun normalizeDashScopeRealtimeEndpoint(endpoint: String): String =
    normalizeDashScopeAsrEndpoint(endpoint, "Qwen")

internal fun normalizeDashScopeFunAsrEndpoint(endpoint: String): String =
    normalizeDashScopeAsrEndpoint(endpoint, "Fun-ASR")

private fun normalizeDashScopeAsrEndpoint(endpoint: String, providerLabel: String): String {
    val trimmed = endpoint.trim()
    require(trimmed.isNotEmpty()) { "百炼 $providerLabel 语音识别地址不能为空" }
    val uri = runCatching { URI(trimmed) }.getOrElse {
        throw IllegalArgumentException("百炼 $providerLabel 语音识别地址格式无效")
    }
    val scheme = uri.scheme?.lowercase()
    require(scheme == "wss" || scheme == "https") { "百炼 $providerLabel 语音识别地址必须使用 WSS 或 HTTPS" }
    require(!uri.host.isNullOrBlank()) { "百炼 $providerLabel 语音识别地址主机名无效" }
    require(uri.rawUserInfo == null) { "百炼 $providerLabel 语音识别地址不能包含账号信息" }
    require(uri.rawFragment == null) { "百炼 $providerLabel 语音识别地址不能包含片段" }
    require(uri.port == -1 || uri.port == 443) { "百炼 $providerLabel 语音识别地址必须使用标准端口" }
    if (scheme == "https") {
        val colon = trimmed.indexOf(':')
        return "wss" + trimmed.substring(colon)
    }
    return trimmed
}

internal fun qwenRealtimeLanguage(language: String): String = when (InterviewLanguageMode.fromWire(language)) {
    InterviewLanguageMode.ZH_CN -> "zh"
    InterviewLanguageMode.EN_US -> "en"
    InterviewLanguageMode.AUTO -> "auto"
}

/** Joins stable/partial transcript fragments without gluing English words or splitting CJK text. */
internal fun joinRealtimeTranscriptParts(left: String, right: String): String {
    if (left.isEmpty()) return right
    if (right.isEmpty()) return left
    val last = left.last()
    val first = right.first()
    val needsSpace = (last.isAsciiWordChar() && first.isAsciiWordChar()) ||
        (last in ",.!?;:" && first.isAsciiWordChar())
    return if (needsSpace) "$left $right" else left + right
}

private fun Char.isAsciiWordChar(): Boolean = code < 128 && isLetterOrDigit()

/**
 * AI-14: Qwen3-ASR-Flash-Realtime client for Bailian/DashScope.
 *
 * - connects with an independent Bailian ASR key (never the text LLM Qwen key);
 * - streams 16 kHz mono PCM16 chunks as base64 `input_audio_buffer.append` events;
 * - parses partial (`conversation.item.input_audio_transcription.text`) and finalized
 *   (`conversation.item.input_audio_transcription.completed`) events;
 * - writes finalized text to [TranscriptStore] under a generation guard and ignores callbacks
 *   from replaced/closed sockets so late or duplicate finals can never be emitted;
 * - recovers from transient disconnects with a bounded, single-socket reconnect loop;
 * - never opens parallel uploads and never falls back to another paid ASR provider.
 */
internal class QwenRealtimeAsrSession(
    private val credentials: Credentials,
    private val language: String,
    private var onStartup: ((String?) -> Unit)?,
    private val transport: RealtimeWebSocketTransport = RealtimeWebSocketTransport { request, listener ->
        InterviewNetwork.client.newWebSocket(request, listener)
    },
    private val scheduler: RealtimeTaskScheduler = DefaultRealtimeTaskScheduler,
    private val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val metricsTracker: AsrProviderMetricsTracker? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : WebSocketListener(), RealtimeAsrSession {
    constructor(
        credentials: Credentials,
        language: String,
        onStartup: ((String?) -> Unit)?,
        openWebSocket: (Request, WebSocketListener) -> WebSocket,
        scheduler: RealtimeTaskScheduler = DefaultRealtimeTaskScheduler,
        maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
        reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
        metricsTracker: AsrProviderMetricsTracker? = null,
        clockMs: () -> Long = System::currentTimeMillis,
    ) : this(
        credentials = credentials,
        language = language,
        onStartup = onStartup,
        transport = RealtimeWebSocketTransport { request, listener -> openWebSocket(request, listener) },
        scheduler = scheduler,
        maxReconnectAttempts = maxReconnectAttempts,
        reconnectBaseDelayMs = reconnectBaseDelayMs,
        metricsTracker = metricsTracker,
        clockMs = clockMs,
    )

    private val generation = TranscriptStore.begin("正在连接千问")
    private var socket: WebSocket? = null
    private var ready = false
    private var stopped = false
    private var reconnectAttempts = 0
    private var reconnectTask: RealtimeScheduledTask? = null
    private var connectionToken = 0L
    private var currentPartial = ""
    private var currentItemId: String? = null
    private var lastCompletedKey: String? = null
    private val finalizedItemIds = LinkedHashSet<String>()
    private val pendingAudio = ArrayDeque<ByteArray>()
    private var utteranceStartedAtMs: Long? = null
    private var firstCharRecorded = false

    private fun markUtteranceActivityLocked() {
        if (utteranceStartedAtMs == null) {
            utteranceStartedAtMs = clockMs()
            firstCharRecorded = false
        }
    }

    private fun recordFirstCharLocked(text: String) {
        val tracker = metricsTracker ?: return
        if (text.isEmpty() || firstCharRecorded) return
        val started = utteranceStartedAtMs ?: clockMs().also { utteranceStartedAtMs = it }
        firstCharRecorded = true
        tracker.recordFirstCharLatency(QWEN_ASR_ID, (clockMs() - started).coerceAtLeast(0L))
    }

    private fun resetUtteranceLocked() {
        utteranceStartedAtMs = null
        firstCharRecorded = false
    }

    @Synchronized fun connect() {
        if (stopped || socket != null) return
        connectionToken++
        reconnectTask?.cancel()
        reconnectTask = null
        openSocketLocked()
    }

    private fun openSocketLocked() {
        if (stopped || socket != null) return
        val key = credentials.dashScopeAsrKey.trim()
        if (key.isBlank()) {
            failLocked("请配置单独的百炼 Qwen 语音识别 API Key")
            return
        }
        val endpoint = runCatching { normalizeDashScopeRealtimeEndpoint(credentials.dashScopeAsrEndpoint) }
            .getOrElse {
                failLocked(it.message ?: "百炼 Qwen 语音识别地址无效")
                return
            }
        val request = runCatching {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $key")
                .build()
        }.getOrElse {
            failLocked("千问语音识别配置无效，请在服务设置中检查凭证")
            return
        }
        val created = runCatching { transport.connect(request, this) }.getOrElse {
            handleConnectFailureLocked()
            return
        }
        if (stopped) {
            runCatching { created.cancel() }
            return
        }
        if (socket == null) socket = created
        else if (socket !== created) runCatching { created.cancel() }
    }

    private fun handleConnectFailureLocked() {
        if (stopped) return
        if (reconnectAttempts >= maxReconnectAttempts) {
            failLocked("无法连接千问语音识别，请检查网络后重试")
            return
        }
        scheduleReconnectLocked()
    }

    @Synchronized override fun sendAudio(samples: ShortArray, count: Int) {
        if (stopped || count <= 0) return
        val safeCount = count.coerceAtMost(samples.size)
        if (safeCount <= 0) return
        markUtteranceActivityLocked()
        val bytes = pcm16Bytes(samples, safeCount)
        val current = socket
        if (ready && current != null) {
            if (current.queueSize() > MAX_QUEUED_BYTES) {
                failLocked("千问转写连接积压，请重试")
                return
            }
            if (sendAudioChunkLocked(current, bytes)) return
            bufferPendingAudioLocked(bytes)
            handleDisconnectLocked(current, null)
        } else {
            bufferPendingAudioLocked(bytes)
        }
    }

    private fun bufferPendingAudioLocked(bytes: ByteArray) {
        if (pendingAudio.size >= MAX_PENDING_AUDIO_CHUNKS) pendingAudio.removeFirst()
        pendingAudio.addLast(bytes)
    }

    private fun flushPendingAudioLocked() {
        val current = socket ?: return
        if (!ready) return
        while (pendingAudio.isNotEmpty()) {
            if (stopped || socket !== current || !ready) return
            if (current.queueSize() > MAX_QUEUED_BYTES) {
                failLocked("千问转写连接积压，请重试")
                return
            }
            val chunk = pendingAudio.first()
            if (!sendAudioChunkLocked(current, chunk)) {
                handleDisconnectLocked(current, null)
                return
            }
            pendingAudio.removeFirst()
        }
    }

    private fun sendAudioChunkLocked(current: WebSocket, bytes: ByteArray): Boolean {
        val payload = JSONObject()
            .put("event_id", "event_${UUID.randomUUID()}")
            .put("type", "input_audio_buffer.append")
            .put("audio", Base64.getEncoder().encodeToString(bytes))
            .toString()
        return runCatching { current.send(payload) }.getOrDefault(false)
    }

    @Synchronized override fun onOpen(webSocket: WebSocket, response: Response) {
        if (stopped) {
            runCatching { webSocket.cancel() }
            return
        }
        if (socket != null && socket !== webSocket) {
            runCatching { webSocket.cancel() }
            return
        }
        socket = webSocket
        reconnectTask?.cancel()
        reconnectTask = null
        val sent = runCatching { webSocket.send(buildSessionUpdate()) }.getOrDefault(false)
        if (!sent) {
            handleDisconnectLocked(webSocket, null)
            return
        }
        ready = true
        TranscriptStore.update(generation) {
            it.copy(
                status = if (reconnectAttempts > 0) "千问重连成功，继续转写" else "千问实时转写中",
                active = true,
                stage = AssistPipelineStage.WAITING_FOR_SPEECH,
            )
        }
        flushPendingAudioLocked()
        finishStartup(null)
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, text: String) {
        if (stopped || webSocket !== socket) return
        parseEvent(text)
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (stopped || webSocket !== socket) return
        parseEvent(bytes.utf8())
    }

    @Synchronized override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (stopped || webSocket !== socket) return
        handleDisconnectLocked(webSocket, null)
    }

    @Synchronized override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (stopped || webSocket !== socket) return
        handleDisconnectLocked(webSocket, response)
    }

    private fun parseEvent(text: String) {
        val event = runCatching { JSONObject(text) }.getOrElse {
            failLocked("千问转写响应无效，请重试")
            return
        }
        val type = event.optString("type")
        when (type) {
            "session.created", "session.updated" -> {
                finishStartup(null)
                TranscriptStore.update(generation) {
                    it.copy(status = "千问实时转写中", active = true)
                }
            }
            "input_audio_buffer.speech_started" -> {
                currentPartial = ""
                currentItemId = event.optString("item_id").takeIf { it.isNotBlank() }
                lastCompletedKey = null
                utteranceStartedAtMs = clockMs()
                firstCharRecorded = false
                TranscriptStore.update(generation) {
                    it.copy(
                        status = "千问正在识别语音",
                        active = true,
                        partial = "",
                        stage = AssistPipelineStage.ASR_IN_FLIGHT,
                    )
                }
            }
            "input_audio_buffer.speech_stopped" -> {
                TranscriptStore.update(generation) {
                    it.copy(partial = currentPartial.trim(), stage = AssistPipelineStage.ASR_IN_FLIGHT)
                }
            }
            "conversation.item.input_audio_transcription.text",
            "conversation.item.input_audio_transcription.delta" -> handlePartialEvent(event, type)
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.done" -> handleCompletedEvent(event)
            "conversation.item.input_audio_transcription.failed" -> failLocked(qwenErrorMessage(event))
            "error" -> failLocked(qwenErrorMessage(event))
            else -> when {
                type.contains("completed", true) && (event.has("transcript") || event.has("text")) ->
                    handleCompletedEvent(event)
                event.has("transcript") && type.isBlank() -> handleCompletedEvent(event)
                event.has("text") && type.contains("transcription", true) ->
                    handlePartialEvent(event, type)
            }
        }
    }

    private fun handlePartialEvent(event: JSONObject, type: String) {
        val itemId = event.optString("item_id").takeIf { it.isNotBlank() }
        if (itemId != null && itemId != currentItemId) {
            if (currentItemId != null) lastCompletedKey = null
            currentItemId = itemId
            currentPartial = ""
        }
        val text = event.optString("text")
        val stash = event.optString("stash")
        val delta = event.optString("delta")
        val rawPartial = when {
            type.endsWith(".delta") && delta.isNotEmpty() -> {
                currentPartial += delta
                currentPartial
            }
            stash.isNotEmpty() || text.isNotEmpty() -> when {
                text.isNotEmpty() && stash.isNotEmpty() -> joinRealtimeTranscriptParts(text, stash)
                text.isNotEmpty() -> text
                else -> stash
            }
            event.has("transcript") -> event.optString("transcript")
            else -> currentPartial
        }
        currentPartial = rawPartial
        val partial = rawPartial.trim()
        if (partial.isEmpty()) return
        recordFirstCharLocked(partial)
        TranscriptStore.update(generation) {
            it.copy(
                status = "千问实时转写中",
                active = true,
                partial = partial,
                stage = AssistPipelineStage.ASR_IN_FLIGHT,
            )
        }
    }

    private fun handleCompletedEvent(event: JSONObject) {
        val itemId = event.optString("item_id").takeIf { it.isNotBlank() }
        val transcript = event.optString("transcript")
            .ifBlank { event.optString("text") }
            .trim()
        currentPartial = ""
        currentItemId = null
        if (transcript.isEmpty()) {
            TranscriptStore.update(generation) {
                it.copy(partial = "", status = "本段没有识别出文字", stage = AssistPipelineStage.ASR_NO_TEXT)
            }
            return
        }
        if (itemId != null && !recordFinalizedItemLocked(itemId)) return
        val key = itemId ?: transcript
        if (key == lastCompletedKey) return
        lastCompletedKey = key
        recordFirstCharLocked(transcript)
        TranscriptStore.appendFinalized(
            id = generation,
            confirmed = listOf(transcript),
            speaker = SpeakerIdentity.UNCERTAIN,
            source = TranscriptEntrySource.QWEN_ASR,
            partial = "",
            stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
            status = "千问实时转写中",
            timestampEpochMs = System.currentTimeMillis(),
            maxUiItems = 60,
        )
        resetUtteranceLocked()
    }

    private fun recordFinalizedItemLocked(itemId: String): Boolean {
        if (!finalizedItemIds.add(itemId)) return false
        if (finalizedItemIds.size > MAX_TRACKED_ITEMS) {
            val oldest = finalizedItemIds.firstOrNull() ?: return true
            finalizedItemIds.remove(oldest)
        }
        return true
    }

    private fun qwenErrorMessage(event: JSONObject): String {
        val error = event.optJSONObject("error")
        val code = (error?.optString("code") ?: event.optString("code")).lowercase()
        val status = error?.optInt("status", 0) ?: event.optInt("status", 0)
        return when {
            status == 401 || status == 403 || code.contains("auth", true) ||
                code.contains("api_key", true) || code.contains("unauthorized", true) ->
                "千问凭证未通过验证，请在服务设置中检查凭证"
            status == 429 || code.contains("rate", true) || code.contains("limit", true) ->
                "千问语音识别请求受限（HTTP 429），请稍后重试"
            code.isNotBlank() -> "千问语音识别失败（$code）"
            else -> "千问语音识别失败，请重试"
        }
    }

    private fun handleDisconnectLocked(webSocket: WebSocket, response: Response?) {
        if (stopped || webSocket !== socket) return
        socket = null
        ready = false
        runCatching { webSocket.cancel() }
        val code = response?.code
        when {
            code == 401 || code == 403 -> {
                failLocked("千问凭证未通过验证，请在服务设置中检查凭证（HTTP $code）")
                return
            }
            code == 429 -> {
                failLocked("千问语音识别请求受限（HTTP 429），请稍后重试")
                return
            }
            code != null && code in 400..499 -> {
                failLocked("千问连接失败（HTTP $code）")
                return
            }
        }
        scheduleReconnectLocked()
    }

    private fun scheduleReconnectLocked() {
        if (stopped) return
        if (reconnectAttempts >= maxReconnectAttempts) {
            failLocked("千问语音识别连接中断，请检查网络后重试")
            return
        }
        reconnectAttempts++
        val attempt = reconnectAttempts
        val token = ++connectionToken
        TranscriptStore.update(generation) {
            it.copy(
                status = "千问连接中断，正在重连（$attempt/$maxReconnectAttempts）",
                active = true,
                stage = AssistPipelineStage.ASR_IN_FLIGHT,
            )
        }
        reconnectTask?.cancel()
        reconnectTask = scheduler.schedule(reconnectBaseDelayMs.coerceAtLeast(0L) * attempt) {
            synchronized(this@QwenRealtimeAsrSession) {
                if (stopped || token != connectionToken || socket != null) return@synchronized
                openSocketLocked()
            }
        }
    }

    private fun buildSessionUpdate(): String {
        val session = JSONObject()
            .put("modalities", org.json.JSONArray().put("text"))
            .put("input_audio_format", "pcm16")
            .put("sample_rate", SAMPLE_RATE)
            .put("input_audio_transcription", JSONObject().put("language", qwenRealtimeLanguage(language)))
            .put(
                "turn_detection",
                JSONObject()
                    .put("type", "server_vad")
                    .put("threshold", 0.5)
                    .put("prefix_padding_ms", 300)
                    .put("silence_duration_ms", 500),
            )
        return JSONObject()
            .put("event_id", "event_${UUID.randomUUID()}")
            .put("type", "session.update")
            .put("session", session)
            .toString()
    }

    private fun failLocked(message: String) {
        if (stopped) return
        TranscriptStore.update(generation) {
            it.copy(status = message, active = false, partial = "", stage = AssistPipelineStage.ASR_ERROR)
        }
        finishStartup(message)
        stopLocked()
    }

    private fun finishStartup(error: String?) {
        val callback = onStartup ?: return
        onStartup = null
        callback(error)
    }

    @Synchronized override fun stop() {
        finishStartup("转写启动已取消，请重试")
        stopLocked()
    }

    private fun stopLocked() {
        stopped = true
        ready = false
        connectionToken++
        reconnectTask?.cancel()
        reconnectTask = null
        pendingAudio.clear()
        currentPartial = ""
        currentItemId = null
        resetUtteranceLocked()
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        TranscriptStore.update(generation) { it.copy(active = false, partial = "") }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_QUEUED_BYTES = 64_000L
        const val MAX_PENDING_AUDIO_CHUNKS = 32
        const val MAX_TRACKED_ITEMS = 256
        const val DEFAULT_MAX_RECONNECT_ATTEMPTS = 2
        const val DEFAULT_RECONNECT_BASE_DELAY_MS = 300L

        fun pcm16Bytes(samples: ShortArray, count: Int): ByteArray {
            val buffer = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (index in 0 until count) buffer.putShort(samples[index])
            return buffer.array()
        }
    }
}
