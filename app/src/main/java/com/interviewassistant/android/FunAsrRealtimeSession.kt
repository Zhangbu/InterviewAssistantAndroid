package com.interviewassistant.android

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * AI-15: Fun-ASR-Realtime client for Bailian/DashScope Inference WebSocket protocol.
 *
 * - reuses the independent Bailian ASR key from AI-14 (never the text LLM key);
 * - connects to the configurable Fun-ASR Inference endpoint with strict WSS/HTTPS validation;
 * - sends `run-task`, waits for `task-started`, then streams binary 16 kHz mono PCM16 frames;
 * - parses `result-generated` `payload.output.sentence`: partials update the transcript, and each
 *   finalized sentence is emitted strictly once (deduplicated by sentence id/begin/end time, with
 *   socket identity and [TranscriptStore] generation guards);
 * - recovers from transient disconnects with a bounded single-socket reconnect loop and never opens
 *   parallel uploads or falls back to another paid ASR provider.
 */
internal class FunAsrRealtimeSession(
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

    private val generation = TranscriptStore.begin("正在连接 Fun-ASR")
    private var socket: WebSocket? = null
    private var ready = false
    private var stopped = false
    private var reconnectAttempts = 0
    private var reconnectTask: RealtimeScheduledTask? = null
    private var connectionToken = 0L
    private var taskId = UUID.randomUUID().toString()
    private var currentPartial = ""
    private val finalizedSentenceKeys = LinkedHashSet<String>()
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
        tracker.recordFirstCharLatency(FUN_ASR_ID, (clockMs() - started).coerceAtLeast(0L))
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
            failLocked("请配置单独的百炼 Fun-ASR 语音识别 API Key")
            return
        }
        val endpoint = runCatching { normalizeDashScopeFunAsrEndpoint(credentials.dashScopeFunAsrEndpoint) }
            .getOrElse {
                failLocked(it.message ?: "百炼 Fun-ASR 语音识别地址格式无效")
                return
            }
        val request = runCatching {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $key")
                .build()
        }.getOrElse {
            failLocked("Fun-ASR 语音识别配置无效，请在服务设置中检查凭证")
            return
        }
        val token = connectionToken
        val created = runCatching { transport.connect(request, this) }.getOrElse {
            handleConnectFailureLocked()
            return
        }
        if (stopped || token != connectionToken) {
            runCatching { created.cancel() }
            return
        }
        if (socket == null) socket = created
        else if (socket !== created) runCatching { created.cancel() }
    }

    private fun handleConnectFailureLocked() {
        if (stopped) return
        if (reconnectAttempts >= maxReconnectAttempts) {
            failLocked("无法连接 Fun-ASR 语音识别，请检查网络后重试")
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
                failLocked("Fun-ASR 转写连接积压，请重试")
                return
            }
            if (sendAudioChunkLocked(current, bytes)) return
            bufferPendingAudioLocked(bytes)
            handleDisconnectLocked(current, null)
        } else {
            // Buffer bounded audio until `task-started` confirms the task is ready for PCM frames.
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
                failLocked("Fun-ASR 转写连接积压，请重试")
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

    private fun sendAudioChunkLocked(current: WebSocket, bytes: ByteArray): Boolean =
        runCatching { current.send(bytes.toByteString()) }.getOrDefault(false)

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
        ready = false
        reconnectTask?.cancel()
        reconnectTask = null
        taskId = UUID.randomUUID().toString()
        val sent = runCatching { webSocket.send(buildRunTask()) }.getOrDefault(false)
        if (!sent) {
            handleDisconnectLocked(webSocket, null)
            return
        }
        // Startup completes only after the server acknowledges with `task-started`.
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
            failLocked("Fun-ASR 转写响应无效，请重试")
            return
        }
        val header = event.optJSONObject("header")
        val eventName = (header?.optString("event").orEmpty().ifBlank { header?.optString("action").orEmpty() })
            .ifBlank { event.optString("event") }
            .ifBlank { event.optString("type") }
            .trim()
            .lowercase()
        when (eventName) {
            "task-started" -> handleTaskStartedLocked()
            "result-generated" -> handleResultGenerated(event)
            "task-finished", "task-finished-event" -> handleTaskFinishedLocked()
            "task-failed", "error" -> failLocked(funErrorMessage(event))
            else -> {
                val sentence = event.optJSONObject("payload")
                    ?.optJSONObject("output")
                    ?.optJSONObject("sentence")
                if (sentence != null) handleResultGenerated(event)
            }
        }
    }

    private fun handleTaskStartedLocked() {
        if (stopped) return
        if (socket == null) return
        if (ready) return
        ready = true
        reconnectTask?.cancel()
        reconnectTask = null
        TranscriptStore.update(generation) {
            it.copy(
                status = if (reconnectAttempts > 0) "Fun-ASR 重连成功，继续转写" else "Fun-ASR 实时转写中",
                active = true,
                stage = AssistPipelineStage.WAITING_FOR_SPEECH,
            )
        }
        flushPendingAudioLocked()
        finishStartup(null)
    }

    private fun handleTaskFinishedLocked() {
        if (stopped) return
        val current = socket ?: return
        handleDisconnectLocked(current, null)
    }

    private fun handleResultGenerated(event: JSONObject) {
        val sentence = event.optJSONObject("payload")
            ?.optJSONObject("output")
            ?.optJSONObject("sentence")
            ?: return
        val text = sentence.optString("text").trim()
        val sentenceEnd = sentence.optBoolean("sentence_end", false)
        if (!sentenceEnd) {
            currentPartial = text
            if (text.isNotEmpty()) recordFirstCharLocked(text)
            TranscriptStore.update(generation) {
                it.copy(
                    status = "Fun-ASR 实时转写中",
                    active = true,
                    partial = text,
                    stage = AssistPipelineStage.ASR_IN_FLIGHT,
                )
            }
            return
        }
        currentPartial = ""
        if (text.isEmpty()) {
            TranscriptStore.update(generation) {
                it.copy(partial = "", status = "本段没有识别出文字", stage = AssistPipelineStage.ASR_NO_TEXT)
            }
            return
        }
        if (!recordFinalizedSentenceLocked(sentence, text)) return
        recordFirstCharLocked(text)
        TranscriptStore.appendFinalized(
            id = generation,
            confirmed = listOf(text),
            speaker = SpeakerIdentity.UNCERTAIN,
            source = TranscriptEntrySource.FUN_ASR,
            partial = "",
            stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
            status = "Fun-ASR 实时转写中",
            timestampEpochMs = System.currentTimeMillis(),
            maxUiItems = 60,
        )
        resetUtteranceLocked()
    }

    /**
     * Deduplicates finalized sentences by sentence id and begin/end times. A duplicate (or a late
     * repeat of the same sentence) returns false so the sentence can never be submitted twice.
     */
    private fun recordFinalizedSentenceLocked(sentence: JSONObject, text: String): Boolean {
        val keys = ArrayList<String>(3)
        sentenceId(sentence)?.let { keys += "id:$it" }
        sentence.optLongOrNull("begin_time")?.let { keys += "begin:$it" }
        sentence.optLongOrNull("end_time")?.let { keys += "end:$it" }
        if (keys.isEmpty()) keys += "text:$text"
        if (keys.any { it in finalizedSentenceKeys }) return false
        for (key in keys) {
            finalizedSentenceKeys.add(key)
            if (finalizedSentenceKeys.size > MAX_TRACKED_ITEMS) {
                val oldest = finalizedSentenceKeys.firstOrNull() ?: break
                finalizedSentenceKeys.remove(oldest)
            }
        }
        return true
    }

    private fun sentenceId(sentence: JSONObject): String? {
        val value = sentence.opt("sentence_id") ?: sentence.opt("id") ?: return null
        if (value == JSONObject.NULL) return null
        return value.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun funErrorMessage(event: JSONObject): String {
        val header = event.optJSONObject("header")
        val payload = event.optJSONObject("payload")
        val code = sequenceOf(
            header?.optString("error_code"),
            event.optString("error_code"),
            payload?.optString("error_code"),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty().lowercase()
        val detail = sequenceOf(
            header?.optString("error_message"),
            event.optString("error_message"),
            payload?.optString("error_message"),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty().lowercase()
        val status = header?.optInt("status", 0) ?: event.optInt("status", 0)
        val combined = "$code $detail"
        return when {
            status == 401 || status == 403 || combined.contains("auth") ||
                combined.contains("api_key") || combined.contains("apikey") ||
                combined.contains("unauthorized") || combined.contains("forbidden") ||
                combined.contains("invalidapikey") ->
                "Fun-ASR 凭证未通过验证，请在服务设置中检查凭证"
            status == 429 || combined.contains("rate") || combined.contains("limit") ||
                combined.contains("throttl") ->
                "Fun-ASR 语音识别请求受限（HTTP 429），请稍后重试"
            code.isNotBlank() -> "Fun-ASR 语音识别失败（$code）"
            else -> "Fun-ASR 语音识别失败，请重试"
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
                failLocked("Fun-ASR 凭证未通过验证，请在服务设置中检查凭证（HTTP $code）")
                return
            }
            code == 429 -> {
                failLocked("Fun-ASR 语音识别请求受限（HTTP 429），请稍后重试")
                return
            }
            code != null && code in 400..499 -> {
                failLocked("Fun-ASR 连接失败（HTTP $code）")
                return
            }
        }
        scheduleReconnectLocked()
    }

    private fun scheduleReconnectLocked() {
        if (stopped) return
        if (reconnectAttempts >= maxReconnectAttempts) {
            failLocked("Fun-ASR 语音识别连接中断，请检查网络后重试")
            return
        }
        reconnectAttempts++
        val attempt = reconnectAttempts
        val token = ++connectionToken
        TranscriptStore.update(generation) {
            it.copy(
                status = "Fun-ASR 连接中断，正在重连（$attempt/$maxReconnectAttempts）",
                active = true,
                stage = AssistPipelineStage.ASR_IN_FLIGHT,
            )
        }
        reconnectTask?.cancel()
        reconnectTask = scheduler.schedule(reconnectBaseDelayMs.coerceAtLeast(0L) * attempt) {
            synchronized(this@FunAsrRealtimeSession) {
                if (stopped || token != connectionToken || socket != null) return@synchronized
                openSocketLocked()
            }
        }
    }

    private fun buildRunTask(): String {
        val parameters = JSONObject()
            .put("format", "pcm")
            .put("sample_rate", SAMPLE_RATE)
            .put("language_hints", funAsrLanguageHints(language))
        return JSONObject()
            .put(
                "header",
                JSONObject()
                    .put("action", "run-task")
                    .put("task_id", taskId)
                    .put("streaming", "duplex"),
            )
            .put(
                "payload",
                JSONObject()
                    .put("task_group", "audio")
                    .put("task", "asr")
                    .put("function", "recognition")
                    .put("model", FUN_ASR_REALTIME_MODEL)
                    .put("parameters", parameters)
                    .put("input", JSONObject()),
            )
            .toString()
    }

    private fun buildFinishTask(): String = JSONObject()
        .put(
            "header",
            JSONObject()
                .put("action", "finish-task")
                .put("task_id", taskId)
                .put("streaming", "duplex"),
        )
        .put("payload", JSONObject().put("input", JSONObject()))
        .toString()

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
        if (stopped) return
        stopped = true
        ready = false
        connectionToken++
        reconnectTask?.cancel()
        reconnectTask = null
        pendingAudio.clear()
        currentPartial = ""
        resetUtteranceLocked()
        val current = socket
        socket = null
        if (current != null) {
            runCatching { current.send(buildFinishTask()) }
            val closed = runCatching { current.close(1000, "finished") }.getOrDefault(false)
            if (!closed) runCatching { current.cancel() }
        }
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

/** Maps the app language mode to DashScope Fun-ASR `language_hints`. */
internal fun funAsrLanguageHints(language: String): JSONArray = when (InterviewLanguageMode.fromWire(language)) {
    InterviewLanguageMode.ZH_CN -> JSONArray().put("zh")
    InterviewLanguageMode.EN_US -> JSONArray().put("en")
    InterviewLanguageMode.AUTO -> JSONArray().put("zh").put("en")
}

private fun JSONObject.optLongOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }
}
