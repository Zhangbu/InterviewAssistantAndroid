package com.interviewassistant.android

import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal const val TENCENT_ASR_HOST = "asr.cloud.tencent.com"
internal const val TENCENT_ASR_PATH_PREFIX = "/asr/v2"
internal const val TENCENT_ASR_ENGINE_ZH = "16k_zh"
internal const val TENCENT_ASR_ENGINE_EN = "16k_en"
internal const val TENCENT_ASR_ENGINE_ZH_EN = "16k_zh_en"
internal val TENCENT_ASR_ENGINE_MODELS = setOf(
    TENCENT_ASR_ENGINE_ZH,
    TENCENT_ASR_ENGINE_EN,
    TENCENT_ASR_ENGINE_ZH_EN,
)
internal const val TENCENT_ASR_SIGNATURE_EXPIRY_SECONDS = 86_400L

internal const val TENCENT_ASR_CONFIG_MISSING_MESSAGE =
    "请配置腾讯云语音识别 App ID、SecretId 和 SecretKey"
internal const val TENCENT_ASR_APP_ID_INVALID_MESSAGE = "腾讯云语音识别 App ID 必须为纯数字"
internal const val TENCENT_ASR_ENGINE_INVALID_MESSAGE =
    "腾讯云语音识别引擎模型无效，请填写 16k_zh、16k_en 或 16k_zh_en"
internal const val TENCENT_ASR_QUOTA_EXHAUSTED_MESSAGE =
    "腾讯云语音识别额度或资源包已用尽，请在腾讯云控制台检查额度与计费；不会自动切换到其他付费语音服务"

private val TENCENT_NONCE_RANDOM = SecureRandom()

private fun defaultTencentNonce(): Long = TENCENT_NONCE_RANDOM.nextLong() and Long.MAX_VALUE

private fun defaultTencentVoiceId(): String = UUID.randomUUID().toString()

/** Maps the interview language to Tencent Cloud standard realtime engine model. */
internal fun tencentAsrEngineModelForLanguage(language: String): String =
    when (InterviewLanguageMode.fromWire(language)) {
        InterviewLanguageMode.EN_US -> TENCENT_ASR_ENGINE_EN
        InterviewLanguageMode.AUTO -> TENCENT_ASR_ENGINE_ZH_EN
        InterviewLanguageMode.ZH_CN -> TENCENT_ASR_ENGINE_ZH
    }

/** Validates an optional explicit engine override; blank means auto-select by language. */
internal fun normalizeTencentAsrEngineModel(value: String): String {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return ""
    require(trimmed in TENCENT_ASR_ENGINE_MODELS) { TENCENT_ASR_ENGINE_INVALID_MESSAGE }
    return trimmed
}

internal fun resolveTencentAsrEngineModel(configured: String, language: String): String {
    val normalized = normalizeTencentAsrEngineModel(configured)
    return normalized.ifEmpty { tencentAsrEngineModelForLanguage(language) }
}

/** Validates the independent Tencent Cloud realtime ASR credentials and optional engine override. */
internal fun tencentAsrConfigurationError(credentials: Credentials): String? {
    val appId = credentials.tencentAsrAppId.trim()
    val secretId = credentials.tencentAsrSecretId.trim()
    val secretKey = credentials.tencentAsrSecretKey.trim()
    return when {
        appId.isEmpty() || secretId.isEmpty() || secretKey.isEmpty() -> TENCENT_ASR_CONFIG_MISSING_MESSAGE
        !appId.all { it in '0'..'9' } -> TENCENT_ASR_APP_ID_INVALID_MESSAGE
        else -> runCatching { normalizeTencentAsrEngineModel(credentials.tencentAsrEngineModel) }
            .exceptionOrNull()?.message
    }
}

internal enum class TencentAsrErrorKind { AUTH, QUOTA, TRANSIENT, FATAL }

/**
 * Classifies Tencent Cloud realtime ASR error codes/messages. Auth and quota failures are terminal:
 * the session stops cleanly and never reconnects or falls back to another paid ASR provider.
 */
internal fun classifyTencentAsrError(code: Int, message: String): TencentAsrErrorKind {
    val lower = message.lowercase()
    if (code == 4002) return TencentAsrErrorKind.AUTH
    if (code == 4003 || code == 4004 || code == 4008) return TencentAsrErrorKind.QUOTA
    val quotaMarkers = listOf(
        "quota", "balance", "insufficient", "exhaust", "欠费", "额度", "资源包", "未开通", "余额",
    )
    if (quotaMarkers.any { lower.contains(it) }) return TencentAsrErrorKind.QUOTA
    val authMarkers = listOf(
        "signature", "auth", "secret", "unauthorized", "forbidden", "签名", "鉴权", "密钥", "凭证", "appid",
    )
    if (authMarkers.any { lower.contains(it) }) return TencentAsrErrorKind.AUTH
    val transientMarkers = listOf(
        "server", "internal", "timeout", "busy", "temporar", "系统", "超时", "繁忙", "服务内部",
    )
    if (code in 5000..5999 || transientMarkers.any { lower.contains(it) }) {
        return TencentAsrErrorKind.TRANSIENT
    }
    return TencentAsrErrorKind.FATAL
}

/** HMAC-SHA1 followed by Base64, used by Tencent Cloud ASR query signing. */
internal fun tencentRealtimeHmacSha1(secretKey: String, payload: String): String {
    val mac = Mac.getInstance("HmacSHA1")
    mac.init(SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA1"))
    return Base64.getEncoder().encodeToString(mac.doFinal(payload.toByteArray(Charsets.UTF_8)))
}

/**
 * Builds the signed Tencent Cloud standard realtime ASR WebSocket URL:
 * `wss://asr.cloud.tencent.com/asr/v2/{appId}?<sorted query>&signature=<url-encoded base64>`.
 * All parameters except `signature` are sorted by ASCII key order before signing.
 */
internal fun buildTencentRealtimeSignedUrl(
    appId: String,
    secretId: String,
    secretKey: String,
    engineModel: String,
    timestampSeconds: Long,
    expiredSeconds: Long,
    nonce: Long,
    voiceId: String,
): String {
    val trimmedAppId = appId.trim()
    require(trimmedAppId.isNotEmpty() && trimmedAppId.all { it in '0'..'9' }) {
        TENCENT_ASR_APP_ID_INVALID_MESSAGE
    }
    val trimmedSecretId = secretId.trim()
    require(trimmedSecretId.isNotEmpty() && secretKey.isNotEmpty()) { TENCENT_ASR_CONFIG_MISSING_MESSAGE }
    require(engineModel in TENCENT_ASR_ENGINE_MODELS) { TENCENT_ASR_ENGINE_INVALID_MESSAGE }
    val sortedQuery = listOf(
        "engine_model_type" to engineModel,
        "expired" to expiredSeconds.toString(),
        "needvad" to "1",
        "nonce" to nonce.toString(),
        "secretid" to trimmedSecretId,
        "timestamp" to timestampSeconds.toString(),
        "voice_format" to "1",
        "voice_id" to voiceId,
    ).joinToString("&") { "${it.first}=${it.second}" }
    val original = "$TENCENT_ASR_HOST$TENCENT_ASR_PATH_PREFIX/$trimmedAppId?$sortedQuery"
    val signature = tencentRealtimeHmacSha1(secretKey, original)
    val encodedSignature = URLEncoder.encode(signature, "UTF-8")
    return "wss://$original&signature=$encodedSignature"
}

/**
 * AI-16: Tencent Cloud standard realtime ASR client (`wss://asr.cloud.tencent.com/asr/v2/{appid}`).
 *
 * - signs the WebSocket query with HMAC-SHA1 using the independent SecretKey (never sent in the
 *   URL, status, error messages or logs);
 * - streams 16 kHz mono PCM16 binary frames after the socket opens, buffering bounded audio before open;
 * - parses `code == 0` responses: `slice_type == 1` updates partial text and `slice_type == 2` emits
 *   each finalized sentence strictly once per `result.index` (with generation + socket identity guards);
 * - treats auth/signature errors and quota/balance/resource-package exhaustion as terminal notices;
 *   it never auto-switches or falls back to another paid ASR provider;
 * - recovers from transient network/server disconnects with a bounded single-socket reconnect loop;
 * - sends a best-effort `{"type":"end"}` and closes cleanly on [stop].
 */
internal class TencentRealtimeAsrSession(
    private val credentials: Credentials,
    private val language: String,
    private var onStartup: ((String?) -> Unit)?,
    private val transport: RealtimeWebSocketTransport = RealtimeWebSocketTransport { request, listener ->
        InterviewNetwork.client.newWebSocket(request, listener)
    },
    private val scheduler: RealtimeTaskScheduler = DefaultRealtimeTaskScheduler,
    private val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECT_ATTEMPTS,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val nonceGenerator: () -> Long = { defaultTencentNonce() },
    private val voiceIdGenerator: () -> String = { defaultTencentVoiceId() },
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
        clockSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
        nonceGenerator: () -> Long = { defaultTencentNonce() },
        voiceIdGenerator: () -> String = { defaultTencentVoiceId() },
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
        clockSeconds = clockSeconds,
        nonceGenerator = nonceGenerator,
        voiceIdGenerator = voiceIdGenerator,
        metricsTracker = metricsTracker,
        clockMs = clockMs,
    )

    private val generation = TranscriptStore.begin("正在连接腾讯云语音识别")
    private var socket: WebSocket? = null
    private var ready = false
    private var stopped = false
    private var reconnectAttempts = 0
    private var reconnectTask: RealtimeScheduledTask? = null
    private var connectionToken = 0L
    private var currentPartial = ""
    private val finalizedIndices = LinkedHashSet<Int>()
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
        tracker.recordFirstCharLatency(TENCENT_ASR_ID, (clockMs() - started).coerceAtLeast(0L))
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
        tencentAsrConfigurationError(credentials)?.let {
            failLocked(it)
            return
        }
        val appId = credentials.tencentAsrAppId.trim()
        val secretId = credentials.tencentAsrSecretId.trim()
        val secretKey = credentials.tencentAsrSecretKey.trim()
        val engineModel = runCatching {
            resolveTencentAsrEngineModel(credentials.tencentAsrEngineModel, language)
        }.getOrElse {
            failLocked(it.message ?: TENCENT_ASR_ENGINE_INVALID_MESSAGE)
            return
        }
        val timestamp = clockSeconds()
        val request = runCatching {
            val url = buildTencentRealtimeSignedUrl(
                appId = appId,
                secretId = secretId,
                secretKey = secretKey,
                engineModel = engineModel,
                timestampSeconds = timestamp,
                expiredSeconds = timestamp + TENCENT_ASR_SIGNATURE_EXPIRY_SECONDS,
                nonce = nonceGenerator(),
                voiceId = voiceIdGenerator(),
            )
            Request.Builder().url(url).build()
        }.getOrElse {
            failLocked("腾讯云语音识别配置无效，请在服务设置中检查凭证")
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
            failLocked("无法连接腾讯云语音识别，请检查网络后重试")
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
                failLocked("腾讯云转写连接积压，请重试")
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
                failLocked("腾讯云转写连接积压，请重试")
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
        reconnectTask?.cancel()
        reconnectTask = null
        finalizedIndices.clear()
        ready = true
        TranscriptStore.update(generation) {
            it.copy(
                status = if (reconnectAttempts > 0) "腾讯云重连成功，继续转写" else "腾讯云实时转写中",
                active = true,
                stage = AssistPipelineStage.WAITING_FOR_SPEECH,
            )
        }
        flushPendingAudioLocked()
        finishStartup(null)
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, text: String) {
        if (stopped || webSocket !== socket) return
        parseMessage(text)
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (stopped || webSocket !== socket) return
        parseMessage(bytes.utf8())
    }

    @Synchronized override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (stopped || webSocket !== socket) return
        handleDisconnectLocked(webSocket, null)
    }

    @Synchronized override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (stopped || webSocket !== socket) return
        handleDisconnectLocked(webSocket, response)
    }

    private fun parseMessage(text: String) {
        val event = runCatching { JSONObject(text) }.getOrElse {
            failLocked("腾讯云转写响应无效，请重试")
            return
        }
        val code = event.optInt("code", 0)
        if (code != 0) {
            handleServerErrorLocked(code, event.optString("message"))
            return
        }
        val result = event.optJSONObject("result") ?: return
        val sliceType = result.optInt("slice_type", -1)
        val content = result.optString("voice_text_str").trim()
        when (sliceType) {
            1 -> handlePartialLocked(content)
            2 -> handleFinalLocked(result.optInt("index", -1), content)
            else -> Unit
        }
    }

    private fun handlePartialLocked(text: String) {
        currentPartial = text
        if (text.isEmpty()) return
        recordFirstCharLocked(text)
        TranscriptStore.update(generation) {
            it.copy(
                status = "腾讯云实时转写中",
                active = true,
                partial = text,
                stage = AssistPipelineStage.ASR_IN_FLIGHT,
            )
        }
    }

    private fun handleFinalLocked(index: Int, text: String) {
        currentPartial = ""
        if (text.isEmpty()) {
            TranscriptStore.update(generation) {
                it.copy(partial = "", status = "本段没有识别出文字", stage = AssistPipelineStage.ASR_NO_TEXT)
            }
            return
        }
        if (index >= 0 && !recordFinalizedIndexLocked(index)) return
        recordFirstCharLocked(text)
        TranscriptStore.appendFinalized(
            id = generation,
            confirmed = listOf(text),
            speaker = SpeakerIdentity.UNCERTAIN,
            source = TranscriptEntrySource.TENCENT_ASR,
            partial = "",
            stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
            status = "腾讯云实时转写中",
            timestampEpochMs = System.currentTimeMillis(),
            maxUiItems = 60,
        )
        resetUtteranceLocked()
    }

    private fun recordFinalizedIndexLocked(index: Int): Boolean {
        if (!finalizedIndices.add(index)) return false
        if (finalizedIndices.size > MAX_TRACKED_ITEMS) {
            val oldest = finalizedIndices.firstOrNull() ?: return true
            finalizedIndices.remove(oldest)
        }
        return true
    }

    private fun handleServerErrorLocked(code: Int, message: String) {
        when (classifyTencentAsrError(code, message)) {
            TencentAsrErrorKind.AUTH ->
                failLocked("腾讯云凭证未通过验证，请在服务设置中检查凭证")
            TencentAsrErrorKind.QUOTA ->
                failLocked(TENCENT_ASR_QUOTA_EXHAUSTED_MESSAGE)
            TencentAsrErrorKind.TRANSIENT -> {
                val current = socket ?: return
                handleDisconnectLocked(current, null)
            }
            TencentAsrErrorKind.FATAL ->
                failLocked("腾讯云语音识别失败（$code）")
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
                failLocked("腾讯云凭证未通过验证，请在服务设置中检查凭证（HTTP $code）")
                return
            }
            code == 429 -> {
                failLocked("腾讯云语音识别请求受限（HTTP 429），请稍后重试")
                return
            }
            code != null && code in 400..499 -> {
                failLocked("腾讯云连接失败（HTTP $code）")
                return
            }
        }
        scheduleReconnectLocked()
    }

    private fun scheduleReconnectLocked() {
        if (stopped) return
        if (reconnectAttempts >= maxReconnectAttempts) {
            failLocked("腾讯云语音识别连接中断，请检查网络后重试")
            return
        }
        reconnectAttempts++
        val attempt = reconnectAttempts
        val token = ++connectionToken
        TranscriptStore.update(generation) {
            it.copy(
                status = "腾讯云连接中断，正在重连（$attempt/$maxReconnectAttempts）",
                active = true,
                stage = AssistPipelineStage.ASR_IN_FLIGHT,
            )
        }
        reconnectTask?.cancel()
        reconnectTask = scheduler.schedule(reconnectBaseDelayMs.coerceAtLeast(0L) * attempt) {
            synchronized(this@TencentRealtimeAsrSession) {
                if (stopped || token != connectionToken || socket != null) return@synchronized
                openSocketLocked()
            }
        }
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
        if (stopped) return
        stopped = true
        ready = false
        connectionToken++
        reconnectTask?.cancel()
        reconnectTask = null
        pendingAudio.clear()
        currentPartial = ""
        finalizedIndices.clear()
        resetUtteranceLocked()
        val current = socket
        socket = null
        if (current != null) {
            runCatching { current.send("""{"type":"end"}""") }
            val closed = runCatching { current.close(1000, "finished") }.getOrDefault(false)
            if (!closed) runCatching { current.cancel() }
        }
        TranscriptStore.update(generation) { it.copy(active = false, partial = "") }
    }

    private companion object {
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
