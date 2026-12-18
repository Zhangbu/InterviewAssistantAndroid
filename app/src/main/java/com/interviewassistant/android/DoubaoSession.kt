package com.interviewassistant.android

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class TranscriptState(
    val status: String = "尚未开始转写",
    val active: Boolean = false,
    val finalized: List<String> = emptyList(),
    val finalizedRaw: List<String> = emptyList(),
    val finalizedSpeakers: List<SpeakerIdentity> = emptyList(),
    val finalizedTimestamps: List<Long> = emptyList(),
    val finalizedHistoryTokens: List<HistoryWriteToken?> = emptyList(),
    val source: TranscriptEntrySource = TranscriptEntrySource.LOCAL_ASR,
    val lastSpeaker: SpeakerIdentity = SpeakerIdentity.UNCERTAIN,
    val partial: String = "",
    val finalizedCount: Long = 0,
    val stage: AssistPipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
)

/** Raw original text for a finalized entry: online corrections replace display text but never this. */
internal fun TranscriptState.rawFinalizedAt(index: Int): String =
    if (finalizedRaw.size == finalized.size) finalizedRaw.getOrNull(index) ?: ""
    else finalized.getOrNull(index).orEmpty()

internal enum class AssistPipelineStage(val label: String) {
    WAITING_FOR_SPEECH("等待对方讲话"),
    SPEECH_SEGMENT_READY("语音片段已就绪"),
    ASR_IN_FLIGHT("正在识别语音"),
    ASR_NO_TEXT("本段没有识别出文字"),
    ASR_ERROR("语音识别失败"),
    TRANSCRIPT_FINALIZED("转写已定稿"),
    NOT_QUESTION("已听到内容，暂未识别为问题"),
    ANSWER_PENDING("问题已识别，等待生成回答"),
    ANSWER_IN_FLIGHT("正在生成回答"),
    ANSWER_DELIVERED("回答已生成"),
    ANSWER_ERROR("回答生成失败"),
}

internal data class FinalizedTranscriptEvent(
    val sequence: Long,
    val timestampEpochMs: Long,
    val source: TranscriptEntrySource,
    val speaker: SpeakerIdentity,
    val rawText: String,
    val historyToken: HistoryWriteToken?,
) {
    val entryId: String get() = "tr-$sequence-$timestampEpochMs"
}

internal data class TimelineReadResult(
    val events: List<FinalizedTranscriptEvent>,
    val droppedAuthorizedCount: Int = 0,
    val droppedAuthorizedBySession: Map<String, Int> = emptyMap(),
    val nextCursor: Long = 0L,
)

private data class AuthorizedEvictionRun(
    val startSeq: Long,
    val endSeq: Long,
    val count: Long,
    val sessionId: String,
)

private class TimelineConsumerState(
    var cursorSeq: Long,
    val droppedBySession: LinkedHashMap<String, Int> = LinkedHashMap(),
)

internal object TranscriptStore {
    internal const val MAX_QUEUED_TIMELINE_EVENTS = 10_000
    internal const val MAX_EVICTED_RUNS = 512
    internal const val MAX_TRACKED_SESSIONS = 256
    private val transcript = MutableStateFlow(TranscriptState())
    val state = transcript.asStateFlow()
    private val timelineQueue = ArrayDeque<FinalizedTranscriptEvent>()
    private val evictedAuthorizedRuns = ArrayDeque<AuthorizedEvictionRun>()
    private val totalEvictedAuthorizedBySession = LinkedHashMap<String, Int>()
    private val consumers = LinkedHashMap<Long, TimelineConsumerState>()
    private var nextConsumerId = 1L
    private var firstEvictedSeq = 0L
    private var maxEvictedSeq = 0L
    private var generation = 0L
    private var historyTokenProvider: (() -> HistoryWriteToken?)? = null

    @Synchronized fun setHistoryTokenProvider(provider: (() -> HistoryWriteToken?)?) {
        historyTokenProvider = provider
    }

    @Synchronized fun registerTimelineConsumer(initialAfterSequence: Long = latestTimelineSequence()): Long {
        val id = nextConsumerId++
        val dropped = LinkedHashMap<String, Int>()
        if (maxEvictedSeq > initialAfterSequence) {
            if (firstEvictedSeq > 0L && initialAfterSequence < firstEvictedSeq) {
                dropped.putAll(totalEvictedAuthorizedBySession)
            } else {
                accumulateExactRunsLocked(initialAfterSequence, dropped)
            }
        }
        consumers[id] = TimelineConsumerState(cursorSeq = initialAfterSequence, droppedBySession = dropped)
        return id
    }

    @Synchronized fun resetTimelineConsumer(consumerId: Long, afterSequence: Long) {
        val c = consumers[consumerId] ?: return
        c.cursorSeq = afterSequence
        c.droppedBySession.clear()
    }

    @Synchronized fun advanceTimelineConsumer(consumerId: Long, upToSequence: Long) {
        val c = consumers[consumerId] ?: return
        if (upToSequence > c.cursorSeq) {
            c.cursorSeq = upToSequence
            if (upToSequence >= maxEvictedSeq) {
                c.droppedBySession.clear()
            }
        }
    }

    @Synchronized fun unregisterTimelineConsumer(consumerId: Long) {
        consumers.remove(consumerId)
    }

    /**
     * Exact per-consumer and per-session read of retained timeline events and authorized evictions
     * strictly after this consumer's real cursor. Evictions are accounted directly against active
     * consumer cursors and session IDs at eviction time (never pseudo-merging across sessions or
     * unauthorized gaps), keeping memory O(consumers * sessions) and counts 100% exact across
     * arbitrary numbers of interleaved sessions and authorized/unauthorized bursts.
     */
    @Synchronized fun readTimelineEventsForConsumer(consumerId: Long): TimelineReadResult {
        val c = consumers[consumerId] ?: return readTimelineEventsAfterDetailed(latestTimelineSequence())
        val afterSequence = c.cursorSeq
        val events = if (timelineQueue.isEmpty()) emptyList() else timelineQueue.filter { it.sequence > afterSequence }
        val droppedBySession = LinkedHashMap(c.droppedBySession)
        val totalDropped = droppedBySession.values.fold(0L) { acc, v -> acc + v }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val nextCursor = maxOf(
            afterSequence,
            events.lastOrNull()?.sequence ?: afterSequence,
            maxEvictedSeq,
        )
        c.cursorSeq = nextCursor
        c.droppedBySession.clear()
        return TimelineReadResult(
            events = events,
            droppedAuthorizedCount = totalDropped,
            droppedAuthorizedBySession = droppedBySession,
            nextCursor = nextCursor,
        )
    }

    @Synchronized fun drainTimelineEvents(): List<FinalizedTranscriptEvent> {
        if (timelineQueue.isEmpty()) return emptyList()
        val drained = ArrayList<FinalizedTranscriptEvent>(timelineQueue.size)
        while (timelineQueue.isNotEmpty()) {
            drained.add(timelineQueue.removeFirst())
        }
        return drained
    }

    @Synchronized fun readTimelineEventsAfter(afterSequence: Long): List<FinalizedTranscriptEvent> =
        readTimelineEventsAfterDetailed(afterSequence).events

    /**
     * Stateless read of retained timeline events and authorized evictions strictly after
     * [afterSequence]. For cursors before all evictions, returns exact per-session totals;
     * for mid-stream cursors within the exact non-merged suffix, computes exact counts without
     * ever pseudo-merging across sessions or unauthorized gaps. Long-lived / slow consumers
     * should use [registerTimelineConsumer] + [readTimelineEventsForConsumer].
     */
    @Synchronized fun readTimelineEventsAfterDetailed(afterSequence: Long): TimelineReadResult {
        val events = if (timelineQueue.isEmpty()) emptyList() else timelineQueue.filter { it.sequence > afterSequence }
        val droppedBySession = LinkedHashMap<String, Int>()
        if (maxEvictedSeq > afterSequence) {
            if (firstEvictedSeq > 0L && afterSequence < firstEvictedSeq) {
                droppedBySession.putAll(totalEvictedAuthorizedBySession)
            } else {
                accumulateExactRunsLocked(afterSequence, droppedBySession)
            }
        }
        val totalDropped = droppedBySession.values.fold(0L) { acc, v -> acc + v }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val nextCursor = maxOf(
            afterSequence,
            events.lastOrNull()?.sequence ?: afterSequence,
            maxEvictedSeq,
        )
        return TimelineReadResult(
            events = events,
            droppedAuthorizedCount = totalDropped,
            droppedAuthorizedBySession = droppedBySession,
            nextCursor = nextCursor,
        )
    }

    @Synchronized fun latestTimelineSequence(): Long =
        maxOf(transcript.value.finalizedCount, timelineQueue.lastOrNull()?.sequence ?: 0L, maxEvictedSeq)

    @Synchronized internal fun evictedRunCountForTest(): Int = evictedAuthorizedRuns.size

    @Synchronized internal fun registeredConsumerCountForTest(): Int = consumers.size

    private fun accumulateExactRunsLocked(afterSequence: Long, out: LinkedHashMap<String, Int>) {
        for (run in evictedAuthorizedRuns) {
            if (run.endSeq <= afterSequence) continue
            // Every run in evictedAuthorizedRuns is guaranteed contiguous & single-session (never pseudo-merged).
            val missedInRun = if (run.startSeq > afterSequence) {
                run.count
            } else {
                run.endSeq - afterSequence
            }
            if (missedInRun > 0L) {
                val prev = out[run.sessionId] ?: 0
                val added = missedInRun.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                out[run.sessionId] = (prev.toLong() + added.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        }
    }

    private fun incrementSessionDropLocked(map: LinkedHashMap<String, Int>, sessionId: String) {
        val prev = map[sessionId] ?: 0
        if (prev == 0 && map.size >= MAX_TRACKED_SESSIONS) {
            val oldestKey = map.entries.firstOrNull()?.key
            if (oldestKey != null) map.remove(oldestKey)
        }
        map[sessionId] = (prev.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    @Synchronized private fun enqueueTimelineEventLocked(event: FinalizedTranscriptEvent) {
        if (timelineQueue.size >= MAX_QUEUED_TIMELINE_EVENTS) {
            val evicted = timelineQueue.removeFirst()
            if (firstEvictedSeq == 0L || evicted.sequence < firstEvictedSeq) {
                firstEvictedSeq = evicted.sequence
            }
            if (evicted.sequence > maxEvictedSeq) {
                maxEvictedSeq = evicted.sequence
            }
            val token = evicted.historyToken
            if (token != null) {
                incrementSessionDropLocked(totalEvictedAuthorizedBySession, token.sessionId)
                for (consumer in consumers.values) {
                    if (evicted.sequence > consumer.cursorSeq) {
                        incrementSessionDropLocked(consumer.droppedBySession, token.sessionId)
                    }
                }
                val last = evictedAuthorizedRuns.lastOrNull()
                if (last != null &&
                    last.sessionId == token.sessionId &&
                    evicted.sequence == last.endSeq + 1L
                ) {
                    evictedAuthorizedRuns[evictedAuthorizedRuns.lastIndex] = last.copy(
                        endSeq = evicted.sequence,
                        count = last.count + 1L,
                    )
                } else {
                    evictedAuthorizedRuns.addLast(
                        AuthorizedEvictionRun(
                            startSeq = evicted.sequence,
                            endSeq = evicted.sequence,
                            count = 1L,
                            sessionId = token.sessionId,
                        ),
                    )
                    if (evictedAuthorizedRuns.size > MAX_EVICTED_RUNS) {
                        // Drop oldest exact run cleanly rather than pseudo-merging across sessions or unauthorized gaps.
                        evictedAuthorizedRuns.removeFirst()
                    }
                }
            }
        }
        timelineQueue.addLast(event)
    }

    @Synchronized fun begin(initialStatus: String = "正在连接豆包"): Long {
        generation++
        transcript.value = transcript.value.copy(status = initialStatus, active = true, partial = "",
            stage = AssistPipelineStage.WAITING_FOR_SPEECH)
        return generation
    }

    @Synchronized fun status(message: String) {
        generation++
        transcript.value = transcript.value.copy(status = message, active = false, partial = "")
    }

    @Synchronized fun invalidate() {
        generation++
    }

    /**
     * Atomically appends an arbitrarily large burst of finalized utterances (including >60 items
     * in a single frame or rapid consecutive bursts) to the lossless timeline event queue BEFORE
     * updating the bounded UI [TranscriptState] snapshot.
     */
    @Synchronized fun appendFinalized(
        id: Long,
        confirmed: List<String>,
        speaker: SpeakerIdentity,
        source: TranscriptEntrySource,
        partial: String,
        stage: AssistPipelineStage,
        status: String? = null,
        timestampEpochMs: Long = System.currentTimeMillis(),
        maxUiItems: Int = 60,
        rawTextOverride: String? = null,
    ) {
        if (id != generation) return
        val previous = transcript.value
        val cleaned = confirmed.map(String::trim).filter(String::isNotEmpty)
        val newRaw = if (rawTextOverride != null && cleaned.size == 1) {
            listOf(rawTextOverride.trim().ifBlank { cleaned.single() })
        } else cleaned
        val newTokens = ArrayList<HistoryWriteToken?>(cleaned.size)
        for (idx in cleaned.indices) {
            val seq = previous.finalizedCount + idx + 1L
            val token = historyTokenProvider?.invoke()
            newTokens.add(token)
            enqueueTimelineEventLocked(
                FinalizedTranscriptEvent(
                    sequence = seq,
                    timestampEpochMs = timestampEpochMs,
                    source = source,
                    speaker = speaker,
                    rawText = cleaned[idx],
                    historyToken = token,
                ),
            )
        }
        val alignedSpeakers = if (previous.finalizedSpeakers.size == previous.finalized.size) {
            previous.finalizedSpeakers
        } else {
            List(previous.finalized.size) { SpeakerIdentity.UNCERTAIN }
        }
        val alignedTimestamps = if (previous.finalizedTimestamps.size == previous.finalized.size) {
            previous.finalizedTimestamps
        } else {
            List(previous.finalized.size) { timestampEpochMs }
        }
        val alignedTokens = if (previous.finalizedHistoryTokens.size == previous.finalized.size) {
            previous.finalizedHistoryTokens
        } else {
            emptyList()
        }
        val alignedRaw = if (previous.finalizedRaw.size == previous.finalized.size) {
            previous.finalizedRaw
        } else {
            previous.finalized
        }
        val nextFinalized = (previous.finalized + cleaned).takeLast(maxUiItems)
        val nextRaw = if (cleaned.isNotEmpty()) (alignedRaw + newRaw).takeLast(nextFinalized.size) else alignedRaw.takeLast(nextFinalized.size)
        val nextSpeakers = if (cleaned.isNotEmpty()) (alignedSpeakers + List(cleaned.size) { speaker }).takeLast(maxUiItems) else previous.finalizedSpeakers
        val nextTimestamps = if (cleaned.isNotEmpty()) (alignedTimestamps + List(cleaned.size) { timestampEpochMs }).takeLast(maxUiItems) else previous.finalizedTimestamps
        val nextTokens = if (cleaned.isNotEmpty()) (alignedTokens + newTokens).takeLast(nextFinalized.size) else previous.finalizedHistoryTokens
        transcript.value = previous.copy(
            finalized = nextFinalized,
            finalizedRaw = nextRaw,
            finalizedSpeakers = nextSpeakers,
            finalizedTimestamps = nextTimestamps,
            finalizedHistoryTokens = nextTokens,
            source = source,
            lastSpeaker = if (cleaned.isNotEmpty()) speaker else previous.lastSpeaker,
            partial = partial,
            finalizedCount = previous.finalizedCount + cleaned.size,
            status = status ?: previous.status,
            stage = stage,
        )
    }

    /**
     * LIVE-13: replace one finalized entry's display text with a user-selected online correction.
     * The original raw text is retained in finalizedRaw (and in the timeline event) and finalizedCount
     * is unchanged, so collectors re-judge in place and never treat this as a second utterance.
     */
    @Synchronized fun applyOnlineCorrection(sequence: Long, correctedText: String): Boolean {
        val cleaned = correctedText.trim()
        if (cleaned.isEmpty()) return false
        val current = transcript.value
        val size = current.finalized.size
        if (size == 0) return false
        val offsetFromEnd = current.finalizedCount - sequence
        if (offsetFromEnd < 0 || offsetFromEnd >= size) return false
        val index = size - 1 - offsetFromEnd.toInt()
        val existingRaw = if (current.finalizedRaw.size == size) current.finalizedRaw else current.finalized
        val originalRaw = existingRaw[index].trim().ifBlank { current.finalized[index] }
        if (current.finalized[index] == cleaned && current.finalizedRaw.getOrNull(index) == originalRaw) {
            // Already corrected: report success without emitting or appending a duplicate rescue.
            return true
        }
        val nextFinalized = current.finalized.toMutableList().apply { this[index] = cleaned }
        val nextRaw = existingRaw.toMutableList().apply { this[index] = originalRaw }
        transcript.value = current.copy(finalized = nextFinalized, finalizedRaw = nextRaw)
        return true
    }

    /** LIVE-13: append an online-review rescue with the original local partial preserved as raw text. */
    @Synchronized fun appendRescuedFinalizedWithRaw(
        correctedText: String,
        rawText: String,
        source: TranscriptEntrySource,
    ): Boolean {
        val cleaned = correctedText.trim()
        if (cleaned.isEmpty()) return false
        appendFinalized(
            id = generation,
            confirmed = listOf(cleaned),
            speaker = SpeakerIdentity.UNCERTAIN,
            source = source,
            partial = "",
            stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
            status = "在线复核已补回转写",
            rawTextOverride = rawText,
        )
        return true
    }

    /** LIVE-13: append an online-review rescue only when the local realtime path produced no text. */
    @Synchronized fun appendRescuedFinalized(text: String, source: TranscriptEntrySource): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        appendFinalized(generation, listOf(cleaned), SpeakerIdentity.UNCERTAIN, source, "",
            AssistPipelineStage.TRANSCRIPT_FINALIZED, "在线复核已补回转写")
        return true
    }

    @Synchronized fun update(id: Long, transform: (TranscriptState) -> TranscriptState) {
        if (id == generation) {
            val previous = transcript.value
            val updated = transform(previous)
            if (updated.finalizedCount > previous.finalizedCount) {
                val delta = (updated.finalizedCount - previous.finalizedCount).toInt().coerceAtMost(updated.finalized.size)
                val base = if (previous.finalizedHistoryTokens.size == previous.finalized.size) previous.finalizedHistoryTokens else emptyList()
                val added = ArrayList<HistoryWriteToken?>(delta)
                val startIdx = (updated.finalized.size - delta).coerceAtLeast(0)
                val nowFallback = System.currentTimeMillis()
                for (offset in 0 until delta) {
                    val idx = startIdx + offset
                    val token = historyTokenProvider?.invoke()
                    added.add(token)
                    val rawLine = updated.finalized.getOrNull(idx)?.trim().orEmpty()
                    if (rawLine.isNotBlank()) {
                        val seq = updated.finalizedCount - (delta - 1 - offset)
                        val speaker = updated.finalizedSpeakers.getOrNull(idx) ?: updated.lastSpeaker
                        val ts = updated.finalizedTimestamps.getOrNull(idx) ?: nowFallback
                        enqueueTimelineEventLocked(
                            FinalizedTranscriptEvent(
                                sequence = seq,
                                timestampEpochMs = ts,
                                source = updated.source,
                                speaker = speaker,
                                rawText = rawLine,
                                historyToken = token,
                            ),
                        )
                    }
                }
                val rawBase = if (previous.finalizedRaw.size == previous.finalized.size) previous.finalizedRaw else previous.finalized
                val addedRaw = ArrayList<String>(delta)
                for (offset in 0 until delta) {
                    val idx = startIdx + offset
                    addedRaw.add(updated.finalized.getOrNull(idx)?.trim().orEmpty())
                }
                transcript.value = updated.copy(
                    finalizedRaw = (rawBase + addedRaw).takeLast(updated.finalized.size),
                    finalizedHistoryTokens = (base + added).takeLast(updated.finalized.size),
                )
            } else {
                transcript.value = updated
            }
        }
    }

    @Synchronized fun clear() {
        timelineQueue.clear()
        evictedAuthorizedRuns.clear()
        totalEvictedAuthorizedBySession.clear()
        firstEvictedSeq = 0L
        maxEvictedSeq = 0L
        val current = transcript.value
        for (consumer in consumers.values) {
            consumer.droppedBySession.clear()
            if (current.finalizedCount > consumer.cursorSeq) {
                consumer.cursorSeq = current.finalizedCount
            }
        }
        transcript.value = current.copy(
            finalized = emptyList(),
            finalizedRaw = emptyList(),
            finalizedSpeakers = emptyList(),
            finalizedTimestamps = emptyList(),
            finalizedHistoryTokens = emptyList(),
            lastSpeaker = SpeakerIdentity.UNCERTAIN,
            partial = "",
        )
    }
}

/** AI-17: injectable startup timeout scheduler so DoubaoSession can be replayed offline in tests. */
internal interface DoubaoStartupScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

internal class HandlerDoubaoStartupScheduler : DoubaoStartupScheduler {
    private val handler = Handler(Looper.getMainLooper())
    override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
        val runnable = Runnable { task() }
        handler.postDelayed(runnable, delayMs)
        return { handler.removeCallbacks(runnable) }
    }
}

internal class DoubaoSession(
    private val credentials: Credentials,
    private val language: String,
    private var onStartup: ((String?) -> Unit)?,
    private val transport: RealtimeWebSocketTransport = RealtimeWebSocketTransport { request, listener ->
        InterviewNetwork.client.newWebSocket(request, listener)
    },
    private val startupScheduler: DoubaoStartupScheduler = HandlerDoubaoStartupScheduler(),
    private val metricsTracker: AsrProviderMetricsTracker? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val classifySpeaker: (ShortArray) -> SpeakerIdentity = { SpeakerIdentity.UNCERTAIN },
) : WebSocketListener(), RealtimeAsrSession {
    private val generation = TranscriptStore.begin()
    private var cancelStartupTimeout: (() -> Unit)? = null
    private var socket: WebSocket? = null
    private var ready = false
    private var stopped = false
    private var sequence = 0
    private var finalizedIndex = 0
    private var acceptedFinal = ""
    private var utteranceStartedAtMs: Long? = null
    private var firstCharRecorded = false
    private val rollingPcm = ShortArray(40_000) // transient 2.5s local ring buffer for ASR-07; wiped on stop
    private var rollingPos = 0
    private var rollingFilled = 0

    private fun markUtteranceActivity() {
        if (utteranceStartedAtMs == null) {
            utteranceStartedAtMs = clockMs()
            firstCharRecorded = false
        }
    }

    private fun recordFirstChar(text: String) {
        val tracker = metricsTracker ?: return
        if (text.isEmpty() || firstCharRecorded) return
        val started = utteranceStartedAtMs ?: clockMs().also { utteranceStartedAtMs = it }
        firstCharRecorded = true
        tracker.recordFirstCharLatency(DOUBAO_ASR_ID, (clockMs() - started).coerceAtLeast(0L))
    }

    private fun resetUtterance() {
        utteranceStartedAtMs = null
        firstCharRecorded = false
    }

    @Synchronized fun connect() {
        if (stopped) return
        val id = UUID.randomUUID().toString()
        val request = runCatching { Request.Builder()
            .url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
            .header("X-Api-Request-Id", id)
            .header("X-Api-Connect-Id", id)
            .header("X-Api-Sequence", "-1")
            .header("X-Api-Resource-Id", credentials.doubaoResource)
            .header("X-Api-App-Key", credentials.doubaoAppId)
            .header("X-Api-Access-Key", credentials.doubaoToken)
            .build() }.getOrElse {
            return fail("豆包配置无效，请在服务设置中检查凭证")
        }
        cancelStartupTimeout = startupScheduler.schedule(30_000) {
            synchronized(this) {
                if (onStartup != null) fail("豆包启动超时，请检查网络和服务设置后重试")
            }
        }
        socket = transport.connect(request, this)
    }

    @Synchronized override fun onOpen(webSocket: WebSocket, response: Response) {
        if (stopped || socket !== webSocket) {
            webSocket.cancel()
            return
        }
        val json = JSONObject()
            .put("user", JSONObject().put("uid", "user_${UUID.randomUUID()}"))
            .put("audio", JSONObject().put("format", "pcm").put("codec", "raw").put("rate", 16000)
                .put("bits", 16).put("channel", 1).apply { if (language != InterviewLanguageMode.AUTO.wireValue && language.isNotBlank()) put("language", language) })
            .put("request", JSONObject().put("model_name", "bigmodel").put("enable_itn", true)
                .put("enable_punc", true).put("enable_ddc", true).put("show_utterances", true)
                .put("enable_nonstream", true).put("end_window_size", 900).put("force_to_speech_time", 1000))
        ready = webSocket.send(requestFrame(0x11, 0x11, ++sequence, json.toString().toByteArray(Charsets.UTF_8)))
        if (ready) {
            TranscriptStore.update(generation) { it.copy(status = "正在转写", active = true,
                stage = AssistPipelineStage.WAITING_FOR_SPEECH) }
        } else {
            fail("无法初始化转写，请重试")
        }
    }

    @Synchronized override fun sendAudio(samples: ShortArray, count: Int) {
        val current = socket ?: return
        if (!ready || stopped) return
        if (current.queueSize() > 64_000) {
            fail("转写连接积压，请重试")
            return
        }
        markUtteranceActivity()
        for (i in 0 until count) {
            rollingPcm[rollingPos] = samples[i]
            rollingPos = (rollingPos + 1) % rollingPcm.size
            if (rollingFilled < rollingPcm.size) rollingFilled++
        }
        val pcm = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until count) pcm.putShort(samples[index])
        if (!current.send(requestFrame(0x21, 0x01, ++sequence, pcm.array()))) {
            fail("转写连接已中断，请重试")
        }
    }

    private fun classifyRecentRollingAudio(): SpeakerIdentity {
        if (rollingFilled < 6_400) return SpeakerIdentity.UNCERTAIN
        val snapshot = ShortArray(rollingFilled)
        val start = if (rollingFilled == rollingPcm.size) rollingPos else 0
        for (i in 0 until rollingFilled) {
            snapshot[i] = rollingPcm[(start + i) % rollingPcm.size]
        }
        return try {
            classifySpeaker(snapshot)
        } finally {
            java.util.Arrays.fill(snapshot, 0.toShort())
        }
    }

    @Synchronized override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (stopped || socket !== webSocket) return
        runCatching { parse(bytes.toByteArray()) }.onFailure { fail("无法读取转写响应，请重试") }
    }

    @Synchronized override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        if (!stopped && socket === webSocket) fail("转写连接已结束，请重试")
    }

    @Synchronized override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (!stopped && socket === webSocket) {
            val code = response?.code
            fail(when (code) {
                null -> "无法连接豆包，请检查网络"
                401, 403 -> "豆包凭证未通过验证，请在服务设置中检查凭证（HTTP $code）"
                else -> "豆包连接失败（HTTP $code）"
            })
        }
    }

    private fun parse(frame: ByteArray) {
        require(frame.size >= 4)
        val type = (frame[1].toInt() and 0xff) ushr 4
        if (type == 0x0f) {
            val code = if (frame.size >= 8) ByteBuffer.wrap(frame, 4, 4).int else null
            val error = if (code == null) "豆包转写失败" else "豆包转写失败（$code）"
            fail(if (onStartup != null) "$error，请检查服务设置后重试" else error)
            return
        }
        val flags = frame[1].toInt() and 0x0f
        var offset = (frame[0].toInt() and 0x0f) * 4
        if (flags and 0x01 != 0) offset += 4
        if (flags and 0x04 != 0) offset += 4
        if (offset + 4 > frame.size) return
        val size = ByteBuffer.wrap(frame, offset, 4).int
        offset += 4
        if (size <= 0 || size > frame.size - offset) return
        val payload = frame.copyOfRange(offset, offset + size)
        val decoded = if ((frame[2].toInt() and 0x0f) == 1) {
            GZIPInputStream(payload.inputStream()).bufferedReader().use { it.readText() }
        } else {
            payload.toString(Charsets.UTF_8)
        }
        val document = JSONObject(decoded)
        val root = document.optString("payload_msg").takeIf { it.isNotBlank() }?.let(::JSONObject) ?: document
        if (type == 0x09) finishStartup(null)
        val final = flags and 0x02 != 0 || root.optBoolean("is_last_package")
        val resultObject = root.optJSONObject("result")
        val resultArray = root.optJSONArray("result")
        val results = if (resultObject != null) listOf(resultObject) else
            (0 until (resultArray?.length() ?: 0)).mapNotNull { resultArray?.optJSONObject(it) }
        val utterances = results.flatMap { result ->
            val list = result.optJSONArray("utterances")
            (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
        }
        val confirmed = mutableListOf<String>()
        var partial: String
        if (utterances.isNotEmpty()) {
            if (finalizedIndex > utterances.size) finalizedIndex = 0
            while (finalizedIndex < utterances.size && utterances[finalizedIndex].optBoolean("definite")) {
                val text = utterances[finalizedIndex++].optString("text").trim()
                if (text.isNotEmpty()) confirmed += text
            }
            partial = utterances.drop(finalizedIndex).joinToString(" ") { it.optString("text") }.trim()
        } else {
            val cumulative = results.joinToString(" ") { it.optString("text") }.ifBlank { root.optString("text") }.trim()
            partial = cumulative.removePrefix(acceptedFinal).trim()
            if (cumulative.isBlank() && !final) return
            if (final) acceptedFinal = cumulative
        }
        if (final && partial.isNotBlank()) {
            confirmed += partial
            partial = ""
        }
        val speaker = if (confirmed.isNotEmpty()) classifyRecentRollingAudio() else SpeakerIdentity.UNCERTAIN
        val stage = when {
            confirmed.isNotEmpty() -> AssistPipelineStage.TRANSCRIPT_FINALIZED
            partial.isNotBlank() -> AssistPipelineStage.ASR_IN_FLIGHT
            final -> AssistPipelineStage.ASR_NO_TEXT
            else -> TranscriptStore.state.value.stage
        }
        if (partial.isNotBlank()) recordFirstChar(partial)
        if (confirmed.isNotEmpty()) recordFirstChar(confirmed.first())
        TranscriptStore.appendFinalized(
            id = generation,
            confirmed = confirmed,
            speaker = speaker,
            source = TranscriptEntrySource.DOUBAO_ASR,
            partial = partial,
            stage = stage,
            status = if (stage == AssistPipelineStage.ASR_NO_TEXT) "本段没有识别出文字" else null,
            timestampEpochMs = System.currentTimeMillis(),
            maxUiItems = 60,
        )
        if (confirmed.isNotEmpty()) resetUtterance()
    }

    private fun fail(message: String) {
        TranscriptStore.update(generation) { it.copy(status = message, active = false, partial = "",
            stage = AssistPipelineStage.ASR_ERROR) }
        finishStartup(message)
        stop()
    }

    private fun finishStartup(error: String?) {
        val callback = onStartup ?: return
        onStartup = null
        cancelStartupTimeout?.invoke()
        cancelStartupTimeout = null
        callback(error)
    }

    @Synchronized override fun stop() {
        finishStartup("转写启动已取消，请重试")
        stopped = true
        ready = false
        resetUtterance()
        java.util.Arrays.fill(rollingPcm, 0.toShort())
        rollingPos = 0
        rollingFilled = 0
        socket?.cancel()
        socket = null
    }
}

private fun requestFrame(typeAndFlags: Int, serializationAndCompression: Int, sequence: Int, raw: ByteArray): ByteString {
    val output = ByteArrayOutputStream()
    GZIPOutputStream(output).use { it.write(raw) }
    val payload = output.toByteArray()
    return ByteBuffer.allocate(12 + payload.size)
        .put(0x11).put(typeAndFlags.toByte()).put(serializationAndCompression.toByte()).put(0)
        .putInt(sequence).putInt(payload.size).put(payload).array().toByteString()
}
