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
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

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
    credentials.speechProviderId.takeIf {
        it == DEEPSEEK_ASR_ID || it == DOUBAO_ASR_ID || it == QWEN_ASR_ID || it == FUN_ASR_ID ||
            it == TENCENT_ASR_ID
    } ?: DEEPSEEK_ASR_ID

internal fun onlineAsrConfigurationError(credentials: Credentials): String? {
    val unknownLegacyProvider = credentials.speechProviderId.isNotBlank() &&
        credentials.speechProviderId != LOCAL_ASR_ID &&
        credentials.speechProviderId != DEEPSEEK_ASR_ID &&
        credentials.speechProviderId != DOUBAO_ASR_ID &&
        credentials.speechProviderId != QWEN_ASR_ID &&
        credentials.speechProviderId != FUN_ASR_ID &&
        credentials.speechProviderId != TENCENT_ASR_ID
    if (unknownLegacyProvider && SpeechRouteMode.parse(credentials.speechRouteMode) == null) {
        return "不支持的语音转写服务"
    }
    return when (onlineSpeechProviderId(credentials)) {
        DOUBAO_ASR_ID -> if (credentials.doubaoAppId.isNotBlank() && credentials.doubaoToken.isNotBlank() &&
            credentials.doubaoResource.isNotBlank()) null else "请配置豆包语音识别 App ID、Token 和资源 ID"
        DEEPSEEK_ASR_ID -> if (credentials.deepSeekAsrKey.isNotBlank()) null else "请配置单独的 DeepSeek ASR Key"
        QWEN_ASR_ID -> when {
            credentials.dashScopeAsrKey.isBlank() -> "请配置单独的百炼 Qwen 语音识别 API Key"
            else -> runCatching { normalizeDashScopeRealtimeEndpoint(credentials.dashScopeAsrEndpoint) }
                .exceptionOrNull()?.message ?: null
        }
        FUN_ASR_ID -> when {
            credentials.dashScopeAsrKey.isBlank() -> "请配置单独的百炼 Fun-ASR 语音识别 API Key"
            else -> runCatching { normalizeDashScopeFunAsrEndpoint(credentials.dashScopeFunAsrEndpoint) }
                .exceptionOrNull()?.message ?: null
        }
        TENCENT_ASR_ID -> tencentAsrConfigurationError(credentials)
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

    /**
     * A new stable oral question id or revision isolates all previous reviews. When a newer segment
     * arrives for the same question/revision (PlaybackCaptureService emits several segments before a
     * final transcript lands), it supersedes and cancels every older-segment review so a late result
     * can never mutate current state or append a rescue.
     */
    fun beginQuestion(
        questionId: Long,
        revision: Int = 1,
        localText: String = "",
        elapsedMs: Long = 0,
        segmentId: Long? = null,
    ) {
        synchronized(lock) {
            val sameQuestion = currentQuestionId == questionId && currentRevision == revision
            if (sameQuestion) {
                if (segmentId == null || segmentId <= latestSegmentId) return
                latestSegmentId = segmentId
                cancelOlderSegmentsLocked(segmentId)
                state = state.copy(
                    status = if (localText.isNotBlank()) SpeechRouteState.LOCAL_REALTIME else SpeechRouteState.WAITING_REVIEW,
                    lastSelection = if (localText.isNotBlank()) SpeechReviewSelection.LOCAL else SpeechReviewSelection.NOT_REVIEWED,
                    fallbackNotice = "",
                )
                onState(state)
                diagnostics(LiveDiagnosticEventKind.QUESTION_JUDGED,
                    SpeechBinding(questionId, segmentId, revision), elapsedMs,
                    "local_available=${localText.isNotBlank()},segment_superseded", "", localText, "")
                return
            }
            cancelLocked("question_changed")
            currentQuestionId = questionId
            currentRevision = revision
            latestSegmentId = segmentId ?: 0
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
                if (binding.questionId == currentQuestionId && binding.revision == currentRevision) {
                    if (binding.segmentId < latestSegmentId) {
                        diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, 0, "segment_mismatch", "", localText, "")
                        return false
                    }
                    if (binding.segmentId > latestSegmentId) {
                        latestSegmentId = binding.segmentId
                    }
                }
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
                cancelLocked("question_changed")
                currentQuestionId = binding.questionId
                currentRevision = binding.revision
                latestSegmentId = 0
                bindingEpoch++
            }
            if (binding.revision != currentRevision) {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, 0, "revision_mismatch", "", localText, "")
                return false
            }
            if (binding.segmentId < latestSegmentId) {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, 0, "segment_mismatch", "", localText, "")
                return false
            }
            if (binding.segmentId > latestSegmentId) {
                // A newer segment becomes the only valid binding; older in-flight reviews stay bounded
                // by maxConcurrent/timeout but their late callbacks are dropped in finish().
                latestSegmentId = binding.segmentId
            } else if (active.values.any { it.binding == binding }) {
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, 0, "duplicate_segment_review", "", localText, "")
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
            if (binding.questionId != currentQuestionId || binding.revision != currentRevision ||
                binding.segmentId != latestSegmentId
            ) {
                // Same question/revision but an older segment (or old question): never mutate visible state
                // and never emit onDecision, so stale reviews cannot append a rescue or apply a correction.
                diagnostics(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED, binding, latency, "question_revision_or_segment_changed", "",
                    localText, outcome.text.orEmpty())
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

    /** A newer segment in the same question/revision makes every older in-flight segment stale. */
    private fun cancelOlderSegmentsLocked(keepSegmentId: Long) {
        val staleTokens = active.values.filter { it.binding.segmentId != keepSegmentId }.map { it.token }
        if (staleTokens.isEmpty()) return
        for (token in staleTokens) {
            val item = active.remove(token) ?: continue
            engineHandles.remove(token)?.let { runCatching { it.cancel() } }
            timeoutHandles.remove(token)?.let { runCatching { it.cancel() } }
            diagnostics(LiveDiagnosticEventKind.REVIEW_CANCELLED, item.binding, 0, "segment_superseded", "segment_changed",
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

/**
 * Real online ASR reviewer:
 * - DeepSeek reuses the existing `/v1/tools/asr` multipart WAV endpoint;
 * - Doubao reuses the existing `bigmodel_async` WebSocket protocol/frames from DoubaoSession;
 * - Qwen realtime reports UNSUPPORTED so hybrid/dual falls back to local without switching providers;
 * - never sends audio to a plain-text chat endpoint; missing explicit online/route configuration or
 *   credentials returns NO_CONFIG/NOT_AUTHORIZED without opening any connection;
 * - every call completes at most once, cancellation suppresses late callbacks, and all failures are
 *   classified for local fallback.
 */
internal class OnlineAsrReviewEngine(
    private val client: OkHttpClient = InterviewNetwork.client,
    private val openDoubaoWebSocket: (Request, WebSocketListener) -> WebSocket = { request, listener ->
        client.newWebSocket(request, listener)
    },
    private val nowMs: () -> Long = System::currentTimeMillis,
) : SpeechReviewEngine {
    override fun review(
        credentials: Credentials,
        pcm: ByteArray,
        language: String,
        callback: (SpeechReviewOutcome) -> Unit,
    ): SpeechReviewCancellation {
        if (selectedSpeechRouteMode(credentials) == SpeechRouteMode.LOCAL_ONLY) {
            callback(SpeechReviewOutcome(errorClass = "NOT_AUTHORIZED"))
            return NoopReviewCancellation
        }
        if (onlineAsrConfigurationError(credentials) != null) {
            callback(SpeechReviewOutcome(errorClass = "NO_CONFIG"))
            return NoopReviewCancellation
        }
        if (pcm.isEmpty()) {
            callback(SpeechReviewOutcome(text = "", errorClass = "EMPTY"))
            return NoopReviewCancellation
        }
        return when (onlineSpeechProviderId(credentials)) {
            DOUBAO_ASR_ID -> reviewWithDoubao(credentials, pcm, language, callback)
            QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID -> {
                // DashScope realtime providers are only used as the primary session; never switch
                // review traffic to another paid provider. Local realtime results remain authoritative.
                callback(SpeechReviewOutcome(errorClass = "UNSUPPORTED"))
                NoopReviewCancellation
            }
            else -> reviewWithDeepSeek(credentials, pcm, callback)
        }
    }

    private fun reviewWithDeepSeek(
        credentials: Credentials,
        pcm: ByteArray,
        callback: (SpeechReviewOutcome) -> Unit,
    ): SpeechReviewCancellation {
        val started = nowMs()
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
        val delivered = AtomicBoolean(false)
        val canceled = AtomicBoolean(false)
        fun deliver(outcome: SpeechReviewOutcome) {
            if (canceled.get()) return
            if (delivered.compareAndSet(false, true)) callback(outcome)
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (canceled.get() || call.isCanceled()) return
                deliver(SpeechReviewOutcome(errorClass = "NETWORK", latencyMs = nowMs() - started))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val latency = nowMs() - started
                    if (canceled.get()) return
                    if (!it.isSuccessful) {
                        deliver(SpeechReviewOutcome(errorClass = "HTTP_${it.code}", httpCode = it.code,
                            rateLimited = it.code == 429, latencyMs = latency))
                        return
                    }
                    val text = runCatching { JSONObject(it.body?.string().orEmpty()).optString("text").trim() }
                        .getOrNull()
                    deliver(SpeechReviewOutcome(text = text.orEmpty(),
                        errorClass = if (text.isNullOrBlank()) "EMPTY" else "", latencyMs = latency))
                }
            }
        })
        return object : SpeechReviewCancellation {
            override fun cancel() {
                canceled.set(true)
                runCatching { call.cancel() }
            }
        }
    }

    private fun reviewWithDoubao(
        credentials: Credentials,
        pcm: ByteArray,
        language: String,
        callback: (SpeechReviewOutcome) -> Unit,
    ): SpeechReviewCancellation {
        val started = nowMs()
        val id = UUID.randomUUID().toString()
        val request = runCatching {
            Request.Builder()
                .url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
                .header("X-Api-Request-Id", id)
                .header("X-Api-Connect-Id", id)
                .header("X-Api-Sequence", "-1")
                .header("X-Api-Resource-Id", credentials.doubaoResource)
                .header("X-Api-App-Key", credentials.doubaoAppId)
                .header("X-Api-Access-Key", credentials.doubaoToken)
                .build()
        }.getOrElse {
            callback(SpeechReviewOutcome(errorClass = "CONFIG"))
            return NoopReviewCancellation
        }
        val canceled = AtomicBoolean(false)
        val delivered = AtomicBoolean(false)
        val socketRef = AtomicReference<WebSocket?>(null)
        val parseLock = Any()
        var finalizedIndex = 0
        val confirmedParts = ArrayList<String>()
        var lastCumulative = ""
        var closeOutcome: SpeechReviewOutcome? = null

        fun deliver(outcome: SpeechReviewOutcome) {
            if (canceled.get()) return
            if (delivered.compareAndSet(false, true)) callback(outcome)
        }

        fun parseFrame(frame: ByteArray): SpeechReviewOutcome? {
            if (frame.size < 4) return SpeechReviewOutcome(errorClass = "FORMAT")
            val type = (frame[1].toInt() and 0xff) ushr 4
            if (type == 0x0f) {
                val code = if (frame.size >= 8) ByteBuffer.wrap(frame, 4, 4).int else null
                return SpeechReviewOutcome(
                    errorClass = if (code != null) "DOUBAO_$code" else "DOUBAO_ERROR",
                    httpCode = code,
                    rateLimited = code == 429,
                    latencyMs = nowMs() - started,
                )
            }
            val flags = frame[1].toInt() and 0x0f
            var offset = (frame[0].toInt() and 0x0f) * 4
            if (flags and 0x01 != 0) offset += 4
            if (flags and 0x04 != 0) offset += 4
            if (offset + 4 > frame.size) return null
            val size = ByteBuffer.wrap(frame, offset, 4).int
            offset += 4
            if (size < 0 || size > frame.size - offset) return null
            val payload = frame.copyOfRange(offset, offset + size)
            val decoded = runCatching {
                if ((frame[2].toInt() and 0x0f) == 1) {
                    GZIPInputStream(payload.inputStream()).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    payload.toString(Charsets.UTF_8)
                }
            }.getOrElse { return SpeechReviewOutcome(errorClass = "FORMAT", latencyMs = nowMs() - started) }
            val document = runCatching { JSONObject(decoded) }.getOrElse {
                return SpeechReviewOutcome(errorClass = "FORMAT", latencyMs = nowMs() - started)
            }
            val root = document.optString("payload_msg").takeIf { it.isNotBlank() }
                ?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() } ?: document
            val final = flags and 0x02 != 0 || root.optBoolean("is_last_package") ||
                document.optBoolean("is_last_package") || root.optBoolean("is_final") ||
                document.optBoolean("is_final")
            val resultObject = root.optJSONObject("result")
            val resultArray = root.optJSONArray("result")
            val results = if (resultObject != null) listOf(resultObject) else
                (0 until (resultArray?.length() ?: 0)).mapNotNull { resultArray?.optJSONObject(it) }
            val utterances = results.flatMap { result ->
                val list = result.optJSONArray("utterances")
                (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
            }
            val fullText: String
            if (utterances.isNotEmpty()) {
                if (finalizedIndex > utterances.size) finalizedIndex = 0
                while (finalizedIndex < utterances.size && utterances[finalizedIndex].optBoolean("definite")) {
                    val text = utterances[finalizedIndex++].optString("text").trim()
                    if (text.isNotEmpty()) confirmedParts += text
                }
                val partial = utterances.drop(finalizedIndex).joinToString(" ") { it.optString("text") }.trim()
                fullText = (confirmedParts + listOf(partial).filter { it.isNotBlank() }).joinToString(" ").trim()
                if (fullText.isNotBlank()) lastCumulative = fullText
            } else {
                val cumulative = results.joinToString(" ") { it.optString("text") }
                    .ifBlank { root.optString("text") }.trim()
                if (cumulative.isNotBlank()) lastCumulative = cumulative
                val candidate = cumulative.ifBlank { lastCumulative }
                fullText = if (final) {
                    candidate.ifBlank { confirmedParts.joinToString(" ") }.trim()
                } else candidate
            }
            if (!final) return null
            return SpeechReviewOutcome(
                text = fullText,
                errorClass = if (fullText.isBlank()) "EMPTY" else "",
                latencyMs = nowMs() - started,
            )
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (canceled.get()) {
                    runCatching { webSocket.cancel() }
                    return
                }
                val init = JSONObject()
                    .put("user", JSONObject().put("uid", "user_${UUID.randomUUID()}"))
                    .put("audio", JSONObject().put("format", "pcm").put("codec", "raw").put("rate", 16000)
                        .put("bits", 16).put("channel", 1).apply {
                            if (language != InterviewLanguageMode.AUTO.wireValue && language.isNotBlank()) put("language", language)
                        })
                    .put("request", JSONObject().put("model_name", "bigmodel").put("enable_itn", true)
                        .put("enable_punc", true).put("enable_ddc", true).put("show_utterances", true)
                        .put("enable_nonstream", true).put("end_window_size", 900).put("force_to_speech_time", 1000))
                var sequence = 1
                if (!webSocket.send(onlineReviewRequestFrame(0x11, 0x11, sequence, init.toString().toByteArray(Charsets.UTF_8)))) {
                    deliver(SpeechReviewOutcome(errorClass = "NETWORK", latencyMs = nowMs() - started))
                    return
                }
                val chunkSize = 3_200
                var offset = 0
                while (offset < pcm.size) {
                    val end = minOf(offset + chunkSize, pcm.size)
                    val chunk = pcm.copyOfRange(offset, end)
                    sequence++
                    if (!webSocket.send(onlineReviewRequestFrame(0x21, 0x01, sequence, chunk))) {
                        deliver(SpeechReviewOutcome(errorClass = "NETWORK", latencyMs = nowMs() - started))
                        return
                    }
                    offset = end
                }
                if (!webSocket.send(onlineReviewLastAudioFrame(-sequence))) {
                    deliver(SpeechReviewOutcome(errorClass = "NETWORK", latencyMs = nowMs() - started))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (canceled.get()) return
                val outcome = synchronized(parseLock) {
                    if (canceled.get()) return
                    parseFrame(bytes.toByteArray())
                } ?: return
                deliver(outcome)
                if (delivered.get()) runCatching { webSocket.close(1000, "done") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (canceled.get()) return
                val outcome = synchronized(parseLock) {
                    if (closeOutcome != null) return
                    closeOutcome = SpeechReviewOutcome(
                        errorClass = if (lastCumulative.isNotBlank() || confirmedParts.isNotEmpty()) "" else "CLOSED",
                        text = lastCumulative.ifBlank { confirmedParts.joinToString(" ") }.trim(),
                        latencyMs = nowMs() - started,
                    )
                    closeOutcome
                } ?: return
                deliver(outcome)
                runCatching { webSocket.close(1000, "closed") }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (canceled.get()) return
                val code = response?.code
                deliver(SpeechReviewOutcome(
                    errorClass = when (code) {
                        null -> "NETWORK"
                        else -> "HTTP_$code"
                    },
                    httpCode = code,
                    rateLimited = code == 429,
                    latencyMs = nowMs() - started,
                ))
            }
        }

        val socket = runCatching { openDoubaoWebSocket(request, listener) }.getOrElse {
            deliver(SpeechReviewOutcome(errorClass = "NETWORK", latencyMs = nowMs() - started))
            return NoopReviewCancellation
        }
        socketRef.set(socket)
        return object : SpeechReviewCancellation {
            override fun cancel() {
                canceled.set(true)
                runCatching { socketRef.getAndSet(null)?.cancel() }
            }
        }
    }

    private object NoopReviewCancellation : SpeechReviewCancellation {
        override fun cancel() {}
    }
}

private fun onlineReviewRequestFrame(
    typeAndFlags: Int,
    serializationAndCompression: Int,
    sequence: Int,
    raw: ByteArray,
): ByteString {
    val compressed = ByteArrayOutputStream()
    GZIPOutputStream(compressed).use { it.write(raw) }
    val payload = compressed.toByteArray()
    return ByteBuffer.allocate(12 + payload.size)
        .put(0x11).put(typeAndFlags.toByte()).put(serializationAndCompression.toByte()).put(0)
        .putInt(sequence).putInt(payload.size).put(payload).array().toByteString()
}

/** Last audio-only packet with positive/last flags and negative sequence per Doubao streaming protocol. */
private fun onlineReviewLastAudioFrame(negativeSequence: Int): ByteString =
    ByteBuffer.allocate(12)
        .put(0x11).put(0x23.toByte()).put(0x01).put(0)
        .putInt(negativeSequence).putInt(0).array().toByteString()
