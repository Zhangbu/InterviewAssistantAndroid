package com.interviewassistant.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** LIVE-13: user-selected speech routing mode. Persisted as its wire value. */
internal enum class SpeechRouteMode(val wire: String) {
    LOCAL_ONLY("local_only"),
    ONLINE_ONLY("online_only"),
    SMART_HYBRID("smart_hybrid"),
    DUAL_COMPARE("dual_compare");

    companion object {
        fun parse(value: String?): SpeechRouteMode? = entries.firstOrNull { it.wire == value || it.name == value }
    }
}

internal fun selectedSpeechRouteMode(credentials: Credentials): SpeechRouteMode =
    SpeechRouteMode.parse(credentials.speechRouteMode) ?: if (credentials.speechProviderId == LOCAL_ASR_ID) {
        SpeechRouteMode.LOCAL_ONLY
    } else {
        SpeechRouteMode.ONLINE_ONLY
    }

/** Provider actually used for the primary continuous transcription. Hybrid modes use local realtime. */
internal fun selectedSpeechProvider(credentials: Credentials): String = when (selectedSpeechRouteMode(credentials)) {
    SpeechRouteMode.LOCAL_ONLY -> LOCAL_ASR_ID
    SpeechRouteMode.ONLINE_ONLY -> onlineSpeechProviderId(credentials)
    SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE -> LOCAL_ASR_ID
}

internal fun onlineSpeechProviderId(credentials: Credentials): String =
    credentials.speechProviderId.takeIf { it == DEEPSEEK_ASR_ID || it == DOUBAO_ASR_ID } ?: DEEPSEEK_ASR_ID

internal fun onlineAsrConfigurationError(credentials: Credentials): String? {
    val unknownLegacyProvider = credentials.speechProviderId.isNotBlank() &&
        credentials.speechProviderId != LOCAL_ASR_ID &&
        credentials.speechProviderId != DEEPSEEK_ASR_ID &&
        credentials.speechProviderId != DOUBAO_ASR_ID
    if (unknownLegacyProvider && SpeechRouteMode.parse(credentials.speechRouteMode) == null) {
        return "不支持的语音转写服务"
    }
    return when (onlineSpeechProviderId(credentials)) {
        DOUBAO_ASR_ID -> if (credentials.doubaoAppId.isNotBlank() && credentials.doubaoToken.isNotBlank() &&
            credentials.doubaoResource.isNotBlank()) null else "请配置豆包语音识别 App ID、Token 和资源 ID"
        DEEPSEEK_ASR_ID -> if (credentials.deepSeekAsrKey.isNotBlank()) null else "请配置单独的 DeepSeek ASR Key"
        else -> "不支持的语音转写服务"
    }
}

/**
 * LIVE-13: choosing a route is explicit. Filling a text model key never changes it, and existing
 * installations keep their previously selected single provider until the user chooses otherwise.
 */
internal fun selectSpeechRoute(credentials: Credentials, mode: SpeechRouteMode): Credentials = when (mode) {
    SpeechRouteMode.LOCAL_ONLY -> credentials.copy(speechRouteMode = mode.wire, speechProviderId = LOCAL_ASR_ID)
    SpeechRouteMode.ONLINE_ONLY -> credentials.copy(
        speechRouteMode = mode.wire,
        speechProviderId = onlineSpeechProviderId(credentials),
    )
    SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE -> credentials.copy(
        speechRouteMode = mode.wire,
        speechProviderId = onlineSpeechProviderId(credentials),
    )
}

internal data class SpeechBinding(val questionId: Long, val segmentId: Long, val revision: Int)

internal enum class SpeechReviewSelection {
    LOCAL, ONLINE, BOTH_AGREE, LOCAL_FALLBACK, NONE_AVAILABLE, STALE_DROPPED, NOT_REVIEWED,
}

internal enum class SpeechRouteState { IDLE, LOCAL_REALTIME, WAITING_REVIEW, BOTH_AGREE, SELECTED_LOCAL, SELECTED_ONLINE, LOCAL_FALLBACK, FAILED }

internal data class SpeechReviewOutcome(
    val text: String? = null,
    val errorClass: String = "",
    val httpCode: Int? = null,
    val latencyMs: Long = 0,
    val rateLimited: Boolean = false,
)

internal interface SpeechReviewCancellation { fun cancel() }

internal interface SpeechReviewEngine {
    fun review(
        credentials: Credentials,
        pcm: ByteArray,
        language: String,
        callback: (SpeechReviewOutcome) -> Unit,
    ): SpeechReviewCancellation
}

/** Test/deterministic timeout seam. */
internal interface SpeechTimeoutScheduler {
    fun schedule(delayMs: Long, block: () -> Unit): SpeechReviewCancellation
}

private object DefaultSpeechTimeoutScheduler : SpeechTimeoutScheduler {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SpeechReviewTimeout").apply { isDaemon = true }
    }
    override fun schedule(delayMs: Long, block: () -> Unit): SpeechReviewCancellation {
        val future: ScheduledFuture<*> = executor.schedule(block, delayMs, TimeUnit.MILLISECONDS)
        return object : SpeechReviewCancellation {
            override fun cancel() { future.cancel(false) }
        }
    }
}

internal data class SpeechComparisonView(
    val binding: SpeechBinding,
    val localText: String,
    val onlineText: String,
    val selectedText: String,
    val selection: SpeechReviewSelection,
    val notice: String = "",
    val elapsedMs: Long = 0,
    val errorClass: String = "",
)

internal data class SpeechCollaborationState(
    val mode: SpeechRouteMode = SpeechRouteMode.ONLINE_ONLY,
    val status: SpeechRouteState = SpeechRouteState.IDLE,
    val providerLabel: String = "",
    val fallbackNotice: String = "",
    val comparisons: List<SpeechComparisonView> = emptyList(),
    val lastSelection: SpeechReviewSelection = SpeechReviewSelection.NOT_REVIEWED,
)

/** App-wide state consumed by the live screen/overlay/diagnostics without storing audio or transcripts after stop. */
internal object SpeechRouteRuntime {
    private val _state = MutableStateFlow(SpeechCollaborationState())
    val state = _state.asStateFlow()

    fun update(state: SpeechCollaborationState) { _state.value = state }
    fun reset(mode: SpeechRouteMode, providerLabel: String = "") {
        _state.value = SpeechCollaborationState(mode = mode, providerLabel = providerLabel)
    }
}

/**
 * LIVE-13 deterministic coordinator:
 * - local realtime transcript is primary; smart mode asks the online ASR to review only suspicious
 *   fragments (blank / trailing connector / very short / explicitly low-confidence) using the same PCM segment;
 * - dual mode concurrently sends the same segment PCM to the real online ASR and compares both results;
 * - every review is bound to (questionId, segmentId, revision); new question / revision / stop cancels
 *   in-flight reviews and late callbacks are dropped;
 * - concurrency is bounded and every request has a hard deadline;
 * - the coordinator never submits an answer and therefore cannot cause a second billed answer submission.
 */
internal class SpeechCollaborationCoordinator(
    private val mode: SpeechRouteMode,
    private val language: String = "zh-CN",
    private val engine: SpeechReviewEngine,
    private val timeoutMs: Long = 4_500L,
    private val maxConcurrent: Int = 2,
    private val scheduler: SpeechTimeoutScheduler = DefaultSpeechTimeoutScheduler,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val diagnostics: (
        LiveDiagnosticEventKind, SpeechBinding?, Long, String, String, String, String,
    ) -> Unit = { _, _, _, _, _, _, _ -> },
    private val onState: (SpeechCollaborationState) -> Unit = { SpeechRouteRuntime.update(it) },
) {
    private data class Active(
        val token: Long,
        val binding: SpeechBinding,
        val localText: String,
        val startedAt: Long,
        val engineCancel: AtomicLong = AtomicLong(0),
        val timeout: AtomicLong = AtomicLong(0),
    )

    private val lock = Any()
    private val tokens = AtomicLong(0)
    private val active = ConcurrentHashMap<Long, Active>()
    private val seenQuestionEpoch = AtomicLong(0)
    private var bindingEpoch = 0L
    private var currentQuestionId: Long? = null
    private var currentRevision: Int = 0
    private var latestSegmentId: Long = 0
    private var engineHandles = HashMap<Long, SpeechReviewCancellation>()
    private var timeoutHandles = HashMap<Long, SpeechReviewCancellation>()
    private var state = SpeechCollaborationState(mode = mode)

    val currentState: SpeechCollaborationState get() = synchronized(lock) { state }

    /** Suspicious local fragments only; never hard-coded to a particular question/topic. */
    fun needsOnlineReview(localText: String, lowConfidence: Boolean = false): Boolean {
        val text = localText.trim()
        if (mode == SpeechRouteMode.DUAL_COMPARE) return true
        if (mode != SpeechRouteMode.SMART_HYBRID) return false
        if (text.isEmpty() || lowConfidence) return true
        if (text.length <= 3) return true
        if (text.last() in ",，、;；:：") return true
        return TRAILING_CONNECTORS.any { text.endsWith(it) }
    }

    fun setMode(newMode: SpeechRouteMode, label: String) {
        synchronized(lock) {
            state = SpeechCollaborationState(mode = newMode, status = SpeechRouteState.IDLE, providerLabel = label)
            onState(state)
        }
    }

    /** A new stable oral question id or revision isolates all previous reviews. */
    fun beginQuestion(questionId: Long, revision: Int = 1, localText: String = "", elapsedMs: Long = 0) {
        synchronized(lock) {
            if (currentQuestionId == questionId && currentRevision == revision) return
            cancelLocked("question_changed")
            currentQuestionId = questionId
            currentRevision = revision
            bindingEpoch++
            state = state.copy(
                status = if (localText.isNotBlank()) SpeechRouteState.LOCAL_REALTIME else SpeechRouteState.WAITING_REVIEW,
                lastSelection = if (localText.isNotBlank()) SpeechReviewSelection.LOCAL else SpeechReviewSelection.NOT_REVIEWED,
            )
            onState(state)
            diagnostics(LiveDiagnosticEventKind.QUESTION_JUDGED, SpeechBinding(questionId, latestSegmentId, revision), elapsedMs,
                "local_available=${localText.isNotBlank()}", "", localText, "")
        }
    }

    fun submitReview(
        binding: SpeechBinding,
        pcm: ByteArray,
        localText: String,
        credentials: Credentials,
        lowConfidence: Boolean = false,
        onDecision: (SpeechComparisonView) -> Unit = {},
    ): Boolean {
        if (mode != SpeechRouteMode.SMART_HYBRID && mode != SpeechRouteMode.DUAL_COMPARE) return false
        if (!needsOnlineReview(localText, lowConfidence)) {
            synchronized(lock) {
                if (binding.questionId == currentQuestionId && binding.revision != currentRevision) return false
                val view = SpeechComparisonView(binding, localText, "", localText,
                    SpeechReviewSelection.NOT_REVIEWED, elapsedMs = 0)
                state = state.copy(status = SpeechRouteState.SELECTED_LOCAL, lastSelection = view.selection,
                    comparisons = (state.comparisons + view).takeLast(8))
                onState(state)
                onDecision(view)
            }
            return false
        }
        val token = tokens.incrementAndGet()
        val now = nowMs()
        synchronized(lock) {
            if (binding.questionId != currentQuestionId) {
                currentQuestionId = binding.questionId
                currentRevision = binding.revision
                bindingEpoch++
            }
            if (binding.revision != currentRevision) {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, 0, "revision_mismatch", "", localText, "")
                return false
            }
            if (active.size >= maxConcurrent) {
                val view = fallbackView(binding, localText, "复议并发已达上限，已使用本地结果", "CONCURRENCY_LIMIT", 0)
                diagnostics(LiveDiagnosticEventKind.REVIEW_FAILED, binding, 0, view.selection.name,
                    view.errorClass, localText, "")
                publishLocked(view, onDecision)
                return false
            }
            val record = Active(token, binding, localText, now)
            active[token] = record
            state = state.copy(status = SpeechRouteState.WAITING_REVIEW)
            onState(state)
            diagnostics(LiveDiagnosticEventKind.REVIEW_REQUESTED, binding, 0, mode.wire, "", localText, "")
        }

        val timeoutHandle = scheduler.schedule(timeoutMs) {
            synchronized(lock) { engineHandles.remove(token)?.cancel() }
            finish(token, binding, localText, now, SpeechReviewOutcome(errorClass = "TIMEOUT", latencyMs = timeoutMs), onDecision, forced = true)
        }
        synchronized(lock) {
            if (!active.containsKey(token)) timeoutHandle.cancel()
            else timeoutHandles[token] = timeoutHandle
        }
        if (!active.containsKey(token)) return false
        runCatching {
            val handle = engine.review(credentials, pcm, language) { outcome ->
                finish(token, binding, localText, now, outcome, onDecision, forced = false)
            }
            synchronized(lock) {
                if (active.containsKey(token)) engineHandles[token] = handle else handle.cancel()
            }
        }.onFailure { error ->
            finish(token, binding, localText, now,
                SpeechReviewOutcome(errorClass = error.javaClass.simpleName, latencyMs = nowMs() - now),
                onDecision, forced = false)
        }
        return true
    }

    private fun finish(
        token: Long,
        binding: SpeechBinding,
        localText: String,
        startedAt: Long,
        outcome: SpeechReviewOutcome,
        onDecision: (SpeechComparisonView) -> Unit,
        forced: Boolean,
    ) {
        val now = nowMs()
        val latency = (now - startedAt).coerceAtLeast(0)
        synchronized(lock) {
            val removed = active.remove(token) ?: run {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, latency, "duplicate_or_late", "",
                    localText, outcome.text.orEmpty())
                return
            }
            engineHandles.remove(token)?.cancel()
            timeoutHandles.remove(token)?.cancel()
            if (forced && removed.binding != binding) return
            if (binding.questionId != currentQuestionId || binding.revision != currentRevision) {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, latency, "question_or_revision_changed", "",
                    localText, outcome.text.orEmpty())
                val stale = SpeechComparisonView(binding, localText, outcome.text.orEmpty(), localText,
                    SpeechReviewSelection.STALE_DROPPED, elapsedMs = latency, errorClass = outcome.errorClass)
                state = state.copy(lastSelection = stale.selection, status = if (localText.isNotBlank()) SpeechRouteState.SELECTED_LOCAL else state.status)
                onState(state)
                return
            }
            val onlineText = outcome.text?.trim().orEmpty()
            val failed = outcome.errorClass.isNotBlank() || onlineText.isBlank()
            if (failed) {
                diagnostics(
                    when {
                        outcome.errorClass == "TIMEOUT" -> LiveDiagnosticEventKind.ASR_TIMEOUT
                        outcome.rateLimited || outcome.httpCode == 429 -> LiveDiagnosticEventKind.ASR_RATE_LIMITED
                        else -> LiveDiagnosticEventKind.REVIEW_FAILED
                    },
                    binding, latency, outcome.errorClass.ifBlank { "EMPTY" }, outcome.httpCode?.toString().orEmpty(),
                    localText, "",
                )
                val view = fallbackView(binding, localText, fallbackNotice(outcome), outcome.errorClass.ifBlank { "EMPTY" }, latency)
                publishLocked(view, onDecision)
                return
            }
            val normalizedLocal = localText.trim()
            val selection: SpeechReviewSelection
            val selected: String
            when {
                normalizedLocal.isEmpty() -> { selection = SpeechReviewSelection.ONLINE; selected = onlineText }
                normalizedLocal == onlineText -> { selection = SpeechReviewSelection.BOTH_AGREE; selected = normalizedLocal }
                mode == SpeechRouteMode.DUAL_COMPARE -> {
                    if (needsOnlineReview(normalizedLocal) && !needsOnlineReview(onlineText) && onlineText.length > normalizedLocal.length) {
                        selection = SpeechReviewSelection.ONLINE; selected = onlineText
                    } else {
                        selection = SpeechReviewSelection.LOCAL; selected = normalizedLocal
                    }
                }
                else -> {
                    // Smart review: accept online text only for a suspicious local fragment and when it is non-empty.
                    if (onlineText.length >= normalizedLocal.length || normalizedLocal.isEmpty()) {
                        selection = SpeechReviewSelection.ONLINE; selected = onlineText
                    } else {
                        selection = SpeechReviewSelection.LOCAL; selected = normalizedLocal
                    }
                }
            }
            val status = when (selection) {
                SpeechReviewSelection.BOTH_AGREE -> SpeechRouteState.BOTH_AGREE
                SpeechReviewSelection.ONLINE -> SpeechRouteState.SELECTED_ONLINE
                else -> SpeechRouteState.SELECTED_LOCAL
            }
            val notice = when (selection) {
                SpeechReviewSelection.BOTH_AGREE -> "本地与在线识别一致"
                SpeechReviewSelection.ONLINE -> "已采用在线复核结果"
                else -> "保留本地实时结果（已展示在线差异）"
            }
            val view = SpeechComparisonView(binding, normalizedLocal, onlineText, selected, selection, notice, latency)
            state = state.copy(status = status, fallbackNotice = "", lastSelection = selection,
                comparisons = (state.comparisons + view).takeLast(8))
            diagnostics(LiveDiagnosticEventKind.REVIEW_COMPLETED, binding, latency, selection.name,
                "localChars=${normalizedLocal.length},onlineChars=${onlineText.length},agree=${normalizedLocal == onlineText}",
                normalizedLocal, onlineText)
            onState(state)
            onDecision(view)
        }
    }

    private fun fallbackNotice(outcome: SpeechReviewOutcome): String {
        val reason = when {
            outcome.errorClass == "TIMEOUT" -> "在线复核超时"
            outcome.rateLimited || outcome.httpCode == 429 -> "在线复核触发限流 (429)"
            outcome.errorClass == "UNSUPPORTED" -> "当前在线服务暂不支持复核接口"
            outcome.errorClass == "NO_CONFIG" -> "在线复核未配置"
            outcome.errorClass.isNotBlank() -> "在线复核不可用 (${outcome.errorClass})"
            else -> "在线复核无结果"
        }
        return "$reason，已回退本地实时转写"
    }

    private fun fallbackView(
        binding: SpeechBinding,
        localText: String,
        notice: String,
        errorClass: String,
        latency: Long,
    ): SpeechComparisonView {
        val status = if (localText.isNotBlank()) SpeechRouteState.LOCAL_FALLBACK else SpeechRouteState.FAILED
        val selection = if (localText.isNotBlank()) SpeechReviewSelection.LOCAL_FALLBACK else SpeechReviewSelection.NONE_AVAILABLE
        state = state.copy(status = status, fallbackNotice = notice, lastSelection = selection)
        return SpeechComparisonView(binding, localText, "", localText, selection, notice, latency, errorClass)
    }

    private fun publishLocked(view: SpeechComparisonView, onDecision: (SpeechComparisonView) -> Unit) {
        state = state.copy(comparisons = (state.comparisons + view).takeLast(8))
        onState(state)
        onDecision(view)
    }

    fun cancelAll(reason: String = "stopped") {
        synchronized(lock) {
            cancelLocked(reason)
            state = state.copy(status = SpeechRouteState.IDLE, fallbackNotice = "")
            onState(state)
        }
    }

    private fun cancelLocked(reason: String) {
        val ids = active.keys.toList()
        val handles = engineHandles.values.toList()
        val timeouts = timeoutHandles.values.toList()
        engineHandles.clear()
        timeoutHandles.clear()
        val removedItems = ids.mapNotNull { active.remove(it) }
        handles.forEach { runCatching { it.cancel() } }
        timeouts.forEach { runCatching { it.cancel() } }
        removedItems.forEach { item ->
            diagnostics(LiveDiagnosticEventKind.REVIEW_CANCELLED, item.binding, 0, "review_cancelled", reason,
                item.localText, "")
        }
    }

    private companion object {
        val TRAILING_CONNECTORS = listOf(
            "的", "和", "与", "跟", "或", "或者", "及", "以及", "把", "被", "让", "给", "对",
            "对于", "关于", "那么", "就是", "然后", "但是", "因为", "所以", "如果", "虽然",
            "还是", "是", "在", "中", "里", "上", "下", "时", "用", "通过", "比如", "例如", "像",
        )
    }
}

/** Real online ASR reviewer reusing the existing DeepSeek `/v1/tools/asr` multipart WAV endpoint. */
internal class OnlineAsrReviewEngine(
    private val client: OkHttpClient = InterviewNetwork.client,
) : SpeechReviewEngine {
    override fun review(
        credentials: Credentials,
        pcm: ByteArray,
        language: String,
        callback: (SpeechReviewOutcome) -> Unit,
    ): SpeechReviewCancellation {
        if (onlineAsrConfigurationError(credentials) != null) {
            callback(SpeechReviewOutcome(errorClass = "NO_CONFIG"))
            return object : SpeechReviewCancellation { override fun cancel() {} }
        }
        if (onlineSpeechProviderId(credentials) != DEEPSEEK_ASR_ID) {
            // The online-only path keeps using DoubaoSession; cross-provider review currently only uses the
            // dedicated DeepSeek ASR endpoint so we never send audio to a text-chat endpoint.
            callback(SpeechReviewOutcome(errorClass = "UNSUPPORTED"))
            return object : SpeechReviewCancellation { override fun cancel() {} }
        }
        if (pcm.isEmpty()) {
            callback(SpeechReviewOutcome(text = ""))
            return object : SpeechReviewCancellation { override fun cancel() {} }
        }
        val started = System.currentTimeMillis()
        val wave = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
        wave.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
        wave.putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.size).put(pcm)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "review.wav", wave.array().toRequestBody("audio/wav".toMediaType()))
            .build()
        val request = Request.Builder().url("https://api.deepseek.com/v1/tools/asr")
            .header("Authorization", "Bearer " + credentials.deepSeekAsrKey)
            .post(body).build()
        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(SpeechReviewOutcome(errorClass = if (call.isCanceled()) "CANCELLED" else "NETWORK",
                    latencyMs = System.currentTimeMillis() - started))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val latency = System.currentTimeMillis() - started
                    if (!it.isSuccessful) {
                        callback(SpeechReviewOutcome(errorClass = "HTTP_${it.code}", httpCode = it.code,
                            rateLimited = it.code == 429, latencyMs = latency))
                        return
                    }
                    val text = runCatching { JSONObject(it.body?.string().orEmpty()).optString("text").trim() }
                        .getOrNull()
                    callback(SpeechReviewOutcome(text = text, errorClass = if (text.isNullOrBlank()) "EMPTY" else "",
                        latencyMs = latency))
                }
            }
        })
        return object : SpeechReviewCancellation {
            override fun cancel() { runCatching { call.cancel() } }
        }
    }
}

