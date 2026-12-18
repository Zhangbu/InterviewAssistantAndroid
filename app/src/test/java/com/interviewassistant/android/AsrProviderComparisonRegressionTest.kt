package com.interviewassistant.android

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipInputStream

/**
 * AI-17 / LIVE-18: same-sample offline comparison and regression suite for realtime ASR providers.
 *
 * Every provider replays the exact same deterministic interview samples through its real protocol
 * parser using fake transports; no audio leaves the process and no paid endpoint is contacted.
 * Finalized outputs from [TranscriptStore] are fed through the real [QuestionQueue] and
 * [SpokenQuestionSession] pipeline, and metrics are asserted separately per provider.
 */
class AsrProviderComparisonRegressionTest {
    private class MutableClock(var nowMs: Long = 0L) {
        fun advance(ms: Long) {
            nowMs += ms
        }
    }

    private data class SampleTurn(
        val id: String,
        val referenceText: String,
        val pauseBeforeMs: Long,
        val latencyOffsetMs: Long,
        val expectedMarkers: List<String>,
        val inheritedMarkersAllowed: List<String> = emptyList(),
        val duplicateFinal: Boolean = false,
        val transientReconnect: Boolean = false,
    )

    private data class ProviderSpec(
        val id: String,
        val baseLatencyMs: Long,
        val supportsReconnect: Boolean,
    )

    private data class TurnOutput(
        val turn: SampleTurn,
        val turnIndex: Int,
        val finalizedTexts: List<String>,
    )

    private data class ProviderReplay(
        val providerId: String,
        val turnOutputs: List<TurnOutput>,
    )

    private val samples = listOf(
        SampleTurn(
            id = "english_distributed_lock",
            referenceText = "How do you design a distributed lock with Redis to avoid race conditions?",
            pauseBeforeMs = 0L,
            latencyOffsetMs = 0L,
            expectedMarkers = listOf("distributed lock"),
        ),
        SampleTurn(
            id = "mixed_k8s_redis_spring_sql",
            referenceText = "如何在 Kubernetes 集群里用 Redis 和 Spring Boot 保证 SQL 查询的一致性？",
            pauseBeforeMs = 800L,
            latencyOffsetMs = 10L,
            expectedMarkers = listOf("kubernetes", "spring boot", "sql"),
        ),
        SampleTurn(
            id = "jvm_gc_pause",
            referenceText = "What happens during a JVM garbage collection pause?",
            pauseBeforeMs = 1_500L,
            latencyOffsetMs = 20L,
            expectedMarkers = listOf("jvm", "garbage"),
        ),
        SampleTurn(
            id = "follow_up_after_pause",
            referenceText = "具体怎么实现？",
            pauseBeforeMs = 4_000L,
            latencyOffsetMs = 30L,
            expectedMarkers = listOf("具体怎么实现"),
            inheritedMarkersAllowed = listOf("jvm", "garbage"),
        ),
        SampleTurn(
            id = "english_raft_consensus",
            referenceText = "Explain how Raft achieves consensus after a leader failure?",
            pauseBeforeMs = 1_200L,
            latencyOffsetMs = 40L,
            expectedMarkers = listOf("raft", "consensus"),
        ),
        SampleTurn(
            id = "reconnect_duplicate_kafka",
            referenceText = "Why does Kafka guarantee message ordering within a partition?",
            pauseBeforeMs = 900L,
            latencyOffsetMs = 50L,
            expectedMarkers = listOf("kafka", "ordering"),
            duplicateFinal = true,
            transientReconnect = true,
        ),
    )

    private val providerSpecs = listOf(
        ProviderSpec(LOCAL_ASR_ID, baseLatencyMs = 70L, supportsReconnect = false),
        ProviderSpec(DOUBAO_ASR_ID, baseLatencyMs = 150L, supportsReconnect = false),
        ProviderSpec(QWEN_ASR_ID, baseLatencyMs = 110L, supportsReconnect = true),
        ProviderSpec(FUN_ASR_ID, baseLatencyMs = 170L, supportsReconnect = true),
        ProviderSpec(TENCENT_ASR_ID, baseLatencyMs = 130L, supportsReconnect = true),
    )

    @Before
    fun resetTranscript() {
        TranscriptStore.clear()
        TranscriptStore.invalidate()
    }

    @After
    fun cleanupTranscript() {
        TranscriptStore.clear()
        TranscriptStore.invalidate()
    }

    @Test
    fun replaysSameSamplesAcrossAllProvidersWithZeroMissedBleedAndDuplicateRequests() {
        val clock = MutableClock()
        val tracker = AsrProviderMetricsTracker { clock.nowMs }
        val expectedDurations = LinkedHashMap<String, Long>()
        val replays = ArrayList<ProviderReplay>()

        for (spec in providerSpecs) {
            TranscriptStore.clear()
            TranscriptStore.invalidate()
            val providerStart = clock.nowMs
            tracker.switchProvider(spec.id)
            val replay = replayProvider(spec, tracker, clock)
            expectedDurations[spec.id] = clock.nowMs - providerStart
            replays += replay
            evaluatePipeline(spec.id, replay, tracker)
        }
        tracker.stop()

        for ((spec, replay) in providerSpecs.zip(replays)) {
            val snapshot = tracker.snapshot(spec.id)
            val totalFinals = replay.turnOutputs.sumOf { it.finalizedTexts.size }
            assertEquals(
                "${spec.id}: duplicate final injection must be deduplicated at the protocol layer",
                samples.size,
                totalFinals,
            )
            assertTrue("${spec.id}: expected usage duration to be tracked", snapshot.usageDurationMs > 0L)
            assertEquals(
                "${spec.id}: provider usage interval must be isolated across switches",
                expectedDurations.getValue(spec.id),
                snapshot.usageDurationMs,
            )
            assertFalse("${spec.id}: stopped tracker must not report an active provider", snapshot.active)

            assertEquals(
                "${spec.id}: one first-char latency sample per utterance",
                samples.size,
                snapshot.firstCharLatencyMs.size,
            )
            assertTrue(
                "${spec.id}: latency samples must reflect simulated first-char delay",
                snapshot.firstCharLatencyMs.all { it >= spec.baseLatencyMs },
            )
            assertNotNull("${spec.id}: p50 latency recorded", snapshot.firstCharLatencyP50Ms)
            assertNotNull("${spec.id}: p95 latency recorded", snapshot.firstCharLatencyP95Ms)
            assertNotNull("${spec.id}: avg latency recorded", snapshot.firstCharLatencyAvgMs)
            assertTrue("${spec.id}: accuracy should meet threshold", snapshot.transcriptAccuracyScore >= 0.95)
            assertEquals("${spec.id}: accuracy samples", samples.size, snapshot.accuracySampleCount)
            assertEquals("${spec.id}: missed answers", 0, snapshot.missedAnswers)
            assertEquals("${spec.id}: cross-question bleed", 0, snapshot.crossQuestionBleed)
            assertEquals("${spec.id}: duplicate requests", 0, snapshot.duplicateRequests)
        }
        assertEquals(
            "sum of provider usage durations must equal total tracked elapsed time",
            expectedDurations.values.sum(),
            clock.nowMs,
        )

        // Report generation separates all metrics by provider in Markdown and plain text.
        val snapshots = tracker.snapshots()
        assertEquals(providerSpecs.map { it.id }, snapshots.map { it.providerId })
        val markdown = formatAsrProviderComparisonReport(snapshots)
        val text = formatAsrProviderComparisonText(snapshots)
        assertTrue(markdown.contains("| Provider | Usage (ms) |"))
        assertTrue(markdown.contains("Missed answers"))
        assertTrue(markdown.contains("Cross-question bleed"))
        assertTrue(markdown.contains("Duplicate requests"))
        assertTrue(text.contains("provider | usage_ms |"))
        providerSpecs.forEach { spec ->
            assertTrue("report must include ${spec.id}", markdown.contains("`${spec.id}`"))
            assertTrue("text report must include ${spec.id}", text.contains(spec.id))
        }
    }

    @Test
    fun metricsTrackerClosesIntervalsOnSwitchAndNeverDoubleCounts() {
        var now = 1_000L
        val tracker = AsrProviderMetricsTracker { now }

        tracker.switchProvider(QWEN_ASR_ID)
        now += 500L
        // Selecting the same provider again is a no-op and must not restart or double-count.
        tracker.switchProvider(QWEN_ASR_ID)
        now += 500L
        tracker.switchProvider(FUN_ASR_ID) // closes qwen at exactly 1_000 ms
        now += 2_000L
        tracker.switchProvider(TENCENT_ASR_ID)
        now += 750L
        tracker.stop()
        now += 5_000L
        tracker.stop() // idempotent

        assertEquals(1_000L, tracker.snapshot(QWEN_ASR_ID).usageDurationMs)
        assertEquals(2_000L, tracker.snapshot(FUN_ASR_ID).usageDurationMs)
        assertEquals(750L, tracker.snapshot(TENCENT_ASR_ID).usageDurationMs)
        assertEquals(0L, tracker.snapshot(DEEPSEEK_ASR_ID).usageDurationMs)
        assertFalse(tracker.snapshot(TENCENT_ASR_ID).active)

        // stopProvider only closes the matching active provider.
        tracker.switchProvider(DOUBAO_ASR_ID)
        now += 300L
        tracker.stopProvider(QWEN_ASR_ID)
        assertEquals(300L, tracker.snapshot(DOUBAO_ASR_ID).usageDurationMs)
        now += 200L
        tracker.stop()
        assertEquals(500L, tracker.snapshot(DOUBAO_ASR_ID).usageDurationMs)
        assertTrue(tracker.snapshot(DOUBAO_ASR_ID).firstCharLatencyMs.isEmpty())
    }

    @Test
    fun accuracyAndLatencyStatisticsAreDeterministic() {
        val tracker = AsrProviderMetricsTracker { 0L }
        tracker.recordFirstCharLatency(DEEPSEEK_ASR_ID, 100L)
        tracker.recordFirstCharLatency(DEEPSEEK_ASR_ID, 200L)
        tracker.recordFirstCharLatency(DEEPSEEK_ASR_ID, 300L)
        tracker.recordFirstCharLatency(DEEPSEEK_ASR_ID, 400L)
        val snapshot = tracker.snapshot(DEEPSEEK_ASR_ID)
        assertEquals(listOf(100L, 200L, 300L, 400L), snapshot.firstCharLatencyMs)
        assertEquals(200L, snapshot.firstCharLatencyP50Ms)
        assertEquals(400L, snapshot.firstCharLatencyP95Ms)
        assertEquals(250.0, snapshot.firstCharLatencyAvgMs!!, 0.001)

        assertEquals(1.0, transcriptAccuracyScore("Redis 分布式锁", "redis分布式锁！"), 0.0001)
        val near = transcriptAccuracyScore("Kubernetes cluster", "Kubernetes cluter")
        assertTrue("near match should be high accuracy, was $near", near in 0.90..0.999)
        assertEquals(0.0, transcriptAccuracyScore("Kafka", ""), 0.0001)
    }

    @Test
    fun comparisonReportFormatsEveryMetricColumnPerProvider() {
        val snapshots = listOf(
            AsrProviderMetricsSnapshot(
                providerId = QWEN_ASR_ID,
                usageDurationMs = 1_234L,
                firstCharLatencyMs = listOf(100L, 200L, 300L),
                transcriptAccuracyScore = 0.97,
                accuracySampleCount = 3,
                missedAnswers = 0,
                crossQuestionBleed = 0,
                duplicateRequests = 0,
            ),
            AsrProviderMetricsSnapshot(
                providerId = FUN_ASR_ID,
                usageDurationMs = 2_345L,
                firstCharLatencyMs = listOf(150L, 250L),
                transcriptAccuracyScore = 0.91,
                accuracySampleCount = 2,
                missedAnswers = 1,
                crossQuestionBleed = 2,
                duplicateRequests = 3,
            ),
        )
        val markdown = formatAsrProviderComparisonReport(snapshots)
        assertTrue(
            markdown.contains(
                "| Qwen3-ASR-Flash-Realtime (`qwen_realtime`) | 1234 | 200 | 300 | 200.0 | 0.970 | 0 | 0 | 0 |",
            ),
        )
        assertTrue(
            markdown.contains(
                "| Fun-ASR-Realtime (`fun_asr_realtime`) | 2345 | 150 | 250 | 200.0 | 0.910 | 1 | 2 | 3 |",
            ),
        )
        val text = formatAsrProviderComparisonText(snapshots)
        assertTrue(text.contains("qwen_realtime | 1234 | 200 | 300 | 200.0 | 0.970 | 0 | 0 | 0"))
        assertTrue(text.contains("fun_asr_realtime | 2345 | 150 | 250 | 200.0 | 0.910 | 1 | 2 | 3"))
    }

    @Test
    fun liveDiagnosticsSnapshotExposesProviderUsageWithoutChangingExportSchema() {
        val dir: File = Files.createTempDirectory("ai17-live-diag").toFile()
        var now = 0L
        val tracker = AsrProviderMetricsTracker { now }
        val recorder = LiveDiagnosticsRecorder(
            dir,
            maxDurationMs = 60_000L,
            maxBytes = 1_000_000L,
            metricsTracker = tracker,
        )
        val deadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < deadline && recorder.snapshot().recovering) {
            Thread.sleep(20L)
        }
        assertFalse(recorder.snapshot().recovering)
        assertTrue(recorder.start("MEDIA"))
        recorder.offerPcm(ShortArray(160) { 1 }, 160, "MEDIA")
        recorder.record(LiveDiagnosticEventKind.PROVIDER_CHANGED, source = QWEN_ASR_ID, outcome = "online_only")
        tracker.switchProvider(QWEN_ASR_ID)
        now += 1_000L
        recorder.stop("test_stop")

        val snapshot = recorder.snapshot()
        assertEquals(mapOf(QWEN_ASR_ID to 1_000L), snapshot.providerUsageDurationMs)
        assertEquals(1, recorder.providerMetricsSnapshots().size)
        assertEquals(QWEN_ASR_ID, recorder.providerMetricsSnapshots().single().providerId)

        val manifestText = readZipEntry(recorder.exportZipBytes(), "manifest.json")
        assertFalse("new metrics must stay out of the v1 export manifest", manifestText.contains("providerUsage"))
        recorder.deleteAll()
        dir.deleteRecursively()
    }

    // ---- Provider replay drivers ----

    private fun replayProvider(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay = when (spec.id) {
        LOCAL_ASR_ID -> replayLocal(spec, tracker, clock)
        DOUBAO_ASR_ID -> replayDoubao(spec, tracker, clock)
        QWEN_ASR_ID -> replayQwen(spec, tracker, clock)
        FUN_ASR_ID -> replayFunAsr(spec, tracker, clock)
        TENCENT_ASR_ID -> replayTencent(spec, tracker, clock)
        else -> error("unsupported provider ${spec.id}")
    }

    private fun replayLocal(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay {
        val generation = TranscriptStore.begin("本地离线转写")
        val outputs = ArrayList<TurnOutput>()
        for ((index, turn) in samples.withIndex()) {
            clock.advance(turn.pauseBeforeMs)
            val before = TranscriptStore.state.value.finalizedCount
            val latency = spec.baseLatencyMs + turn.latencyOffsetMs
            clock.advance(latency)
            tracker.recordFirstCharLatency(LOCAL_ASR_ID, latency)
            TranscriptStore.appendFinalized(
                id = generation,
                confirmed = listOf(turn.referenceText),
                speaker = SpeakerIdentity.UNCERTAIN,
                source = TranscriptEntrySource.LOCAL_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                status = "本地离线转写中",
                timestampEpochMs = clock.nowMs,
                maxUiItems = 60,
            )
            // Duplicate injection is deduplicated by the local publisher; no second append.
            clock.advance(POST_FINAL_MS)
            outputs += captureTurn(turn, index, before)
        }
        return ProviderReplay(spec.id, outputs)
    }

    private fun replayQwen(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay {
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
            metricsTracker = tracker,
            clockMs = { clock.nowMs },
        )
        session.connect()
        var socket = transport.sockets.single().also { it.open() }
        val outputs = ArrayList<TurnOutput>()
        for ((index, turn) in samples.withIndex()) {
            clock.advance(turn.pauseBeforeMs)
            if (turn.transientReconnect) {
                socket.failure()
                scheduler.runNext()
                socket = transport.sockets.last().also { it.open() }
            }
            val before = TranscriptStore.state.value.finalizedCount
            val itemId = "qwen-item-$index"
            socket.message(
                JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", itemId).toString(),
            )
            session.sendAudio(PCM_CHUNK, PCM_CHUNK.size)
            clock.advance(spec.baseLatencyMs + turn.latencyOffsetMs)
            socket.message(
                JSONObject()
                    .put("type", "conversation.item.input_audio_transcription.text")
                    .put("item_id", itemId)
                    .put("text", partialText(turn.referenceText))
                    .toString(),
            )
            clock.advance(POST_PARTIAL_MS)
            val completed = JSONObject()
                .put("type", "conversation.item.input_audio_transcription.completed")
                .put("item_id", itemId)
                .put("transcript", turn.referenceText)
                .toString()
            socket.message(completed)
            if (turn.duplicateFinal) socket.message(completed)
            clock.advance(POST_FINAL_MS)
            outputs += captureTurn(turn, index, before)
        }
        session.stop()
        return ProviderReplay(spec.id, outputs)
    }

    private fun replayFunAsr(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay {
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
            metricsTracker = tracker,
            clockMs = { clock.nowMs },
        )
        session.connect()
        var socket = transport.sockets.single().also {
            it.open()
            it.message(funTaskStarted())
        }
        val outputs = ArrayList<TurnOutput>()
        for ((index, turn) in samples.withIndex()) {
            clock.advance(turn.pauseBeforeMs)
            if (turn.transientReconnect) {
                socket.failure()
                scheduler.runNext()
                socket = transport.sockets.last().also {
                    it.open()
                    it.message(funTaskStarted())
                }
            }
            val before = TranscriptStore.state.value.finalizedCount
            session.sendAudio(PCM_CHUNK, PCM_CHUNK.size)
            clock.advance(spec.baseLatencyMs + turn.latencyOffsetMs)
            socket.message(
                funResultEvent(
                    text = partialText(turn.referenceText),
                    sentenceEnd = false,
                    sentenceId = index,
                    beginTime = index * 1_000L,
                    endTime = index * 1_000L + 500L,
                ),
            )
            clock.advance(POST_PARTIAL_MS)
            val finalEvent = funResultEvent(
                text = turn.referenceText,
                sentenceEnd = true,
                sentenceId = index,
                beginTime = index * 1_000L,
                endTime = index * 1_000L + 900L,
            )
            socket.message(finalEvent)
            if (turn.duplicateFinal) socket.message(finalEvent)
            clock.advance(POST_FINAL_MS)
            outputs += captureTurn(turn, index, before)
        }
        session.stop()
        return ProviderReplay(spec.id, outputs)
    }

    private fun replayTencent(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay {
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
            clockSeconds = { 1_700_000_000L },
            nonceGenerator = { 123_456_789L },
            voiceIdGenerator = { "voice-test-1" },
            metricsTracker = tracker,
            clockMs = { clock.nowMs },
        )
        session.connect()
        var socket = transport.sockets.single().also { it.open() }
        val outputs = ArrayList<TurnOutput>()
        for ((index, turn) in samples.withIndex()) {
            clock.advance(turn.pauseBeforeMs)
            if (turn.transientReconnect) {
                socket.failure()
                scheduler.runNext()
                socket = transport.sockets.last().also { it.open() }
            }
            val before = TranscriptStore.state.value.finalizedCount
            session.sendAudio(PCM_CHUNK, PCM_CHUNK.size)
            clock.advance(spec.baseLatencyMs + turn.latencyOffsetMs)
            socket.message(tencentResult(1, index, partialText(turn.referenceText)))
            clock.advance(POST_PARTIAL_MS)
            val finalMessage = tencentResult(2, index, turn.referenceText)
            socket.message(finalMessage)
            if (turn.duplicateFinal) socket.message(finalMessage)
            clock.advance(POST_FINAL_MS)
            outputs += captureTurn(turn, index, before)
        }
        session.stop()
        return ProviderReplay(spec.id, outputs)
    }

    private fun replayDoubao(
        spec: ProviderSpec,
        tracker: AsrProviderMetricsTracker,
        clock: MutableClock,
    ): ProviderReplay {
        val transport = FakeTransport()
        val session = DoubaoSession(
            credentials = doubaoCreds(),
            language = "auto",
            onStartup = null,
            transport = transport,
            startupScheduler = NoopDoubaoStartupScheduler,
            metricsTracker = tracker,
            clockMs = { clock.nowMs },
        )
        session.connect()
        val socket = transport.sockets.single()
        socket.open()
        socket.message(doubaoAckFrame())
        val outputs = ArrayList<TurnOutput>()
        val finalizedUtterances = ArrayList<JSONObject>()
        for ((index, turn) in samples.withIndex()) {
            clock.advance(turn.pauseBeforeMs)
            val before = TranscriptStore.state.value.finalizedCount
            session.sendAudio(PCM_CHUNK, PCM_CHUNK.size)
            clock.advance(spec.baseLatencyMs + turn.latencyOffsetMs)
            val partialUtterances = finalizedUtterances + JSONObject()
                .put("text", partialText(turn.referenceText))
                .put("definite", false)
            socket.message(doubaoSuccessFrame(partialUtterances, final = false))
            clock.advance(POST_PARTIAL_MS)
            finalizedUtterances += JSONObject()
                .put("text", turn.referenceText)
                .put("definite", true)
            val finalFrame = doubaoSuccessFrame(finalizedUtterances, final = index == samples.lastIndex)
            socket.message(finalFrame)
            if (turn.duplicateFinal) socket.message(finalFrame)
            clock.advance(POST_FINAL_MS)
            outputs += captureTurn(turn, index, before)
        }
        session.stop()
        return ProviderReplay(spec.id, outputs)
    }

    private fun captureTurn(turn: SampleTurn, turnIndex: Int, beforeCount: Long): TurnOutput {
        val state = TranscriptStore.state.value
        val delta = (state.finalizedCount - beforeCount).toInt().coerceAtLeast(0)
        val texts = if (delta == 0) emptyList() else state.finalized.takeLast(delta)
        return TurnOutput(turn, turnIndex, texts)
    }

    // ---- Real QuestionQueue / SpokenQuestionSession pipeline evaluation ----

    private fun evaluatePipeline(
        providerId: String,
        replay: ProviderReplay,
        tracker: AsrProviderMetricsTracker,
    ) {
        var nowMs = 0L
        val queue = QuestionQueue(nowMs = { nowMs })
        val oral = SpokenQuestionSession()
        val allFinals = ArrayList<String>()
        var missedAnswers = 0
        var crossQuestionBleed = 0
        var duplicateRequests = 0

        for (output in replay.turnOutputs) {
            nowMs += output.turn.pauseBeforeMs
            var queueAnswered = false
            var oralAnswered = false
            var turnBleed = false
            var turnDuplicate = false
            var turnSubmits = 0

            for (text in output.finalizedTexts) {
                tracker.recordTranscriptAccuracy(providerId, output.turn.referenceText, text)
                allFinals += text
                val classifications = queue.collectCorrected(
                    finals = allFinals,
                    count = allFinals.size.toLong(),
                    contextHints = "",
                    hasConversationContext = output.turnIndex > 0,
                    topicContextKey = "turn-${output.turnIndex}",
                )
                for (classification in classifications) {
                    when (classification.decision) {
                        SpeechDecision.QUESTION, SpeechDecision.JOINED_FRAGMENT_QUESTION -> {
                            val prompt = queue.next()
                            if (prompt != null) {
                                queueAnswered = true
                                if (isWrongQuestion(prompt, output.turn, replay.turnOutputs)) turnBleed = true
                            }
                        }
                        SpeechDecision.DUPLICATE_RECENT -> turnDuplicate = true
                        else -> Unit
                    }
                }

                val actions = oral.ingest(
                    text = text,
                    nowMs = nowMs,
                    hasConversationContext = output.turnIndex > 0,
                )
                for (action in actions) {
                    when (action) {
                        is OralSessionAction.Submit -> {
                            oralAnswered = true
                            turnSubmits++
                            val prompt = action.record.displayText + " " + action.record.inheritedContext
                            if (isWrongQuestion(prompt, output.turn, replay.turnOutputs)) turnBleed = true
                        }
                        is OralSessionAction.Duplicate -> turnDuplicate = true
                        else -> Unit
                    }
                }
                nowMs += POST_PARTIAL_MS + POST_FINAL_MS
            }

            if (!queueAnswered || !oralAnswered) missedAnswers++
            if (turnSubmits > 1) turnDuplicate = true
            if (turnBleed) crossQuestionBleed++
            if (turnDuplicate) duplicateRequests++
        }

        tracker.recordMissedAnswer(providerId, missedAnswers)
        tracker.recordCrossQuestionBleed(providerId, crossQuestionBleed)
        tracker.recordDuplicateRequest(providerId, duplicateRequests)
    }

    private fun isWrongQuestion(
        text: String,
        turn: SampleTurn,
        allTurns: List<TurnOutput>,
    ): Boolean {
        val normalized = normalizeTranscriptForAccuracy(text)
        val expectedHit = turn.expectedMarkers.any {
            normalized.contains(normalizeTranscriptForAccuracy(it))
        }
        val allowed = (turn.expectedMarkers + turn.inheritedMarkersAllowed)
            .map { normalizeTranscriptForAccuracy(it) }
            .toSet()
        val otherMarkers = allTurns
            .flatMap { it.turn.expectedMarkers }
            .map { normalizeTranscriptForAccuracy(it) }
            .filter { it !in allowed }
            .distinct()
        val bleedHit = otherMarkers.any { normalized.contains(it) }
        return !expectedHit || bleedHit
    }

    // ---- Fake transports / protocol payload helpers ----

    private fun partialText(reference: String): String =
        reference.take(6).trim().ifBlank { reference.take(1) }

    private fun readZipEntry(bytes: ByteArray, name: String): String {
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == name) return zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        error("missing zip entry $name")
    }

    private fun qwenCreds() = Credentials(
        deepSeekKey = "fake-text-key",
        dashScopeAsrKey = "fake-bailian-asr-key",
        dashScopeAsrEndpoint = DEFAULT_DASHSCOPE_REALTIME_URL,
        speechProviderId = QWEN_ASR_ID,
        speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
    )

    private fun funCreds() = Credentials(
        deepSeekKey = "fake-text-key",
        dashScopeAsrKey = "fake-bailian-fun-key",
        dashScopeFunAsrEndpoint = DEFAULT_DASHSCOPE_FUN_ASR_URL,
        speechProviderId = FUN_ASR_ID,
        speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
    )

    private fun tencentCreds() = Credentials(
        deepSeekKey = "fake-text-key",
        tencentAsrAppId = "1250000000",
        tencentAsrSecretId = "AKIDfakeTencentSecretId",
        tencentAsrSecretKey = "fake-tencent-secret-key-Qz7",
        speechProviderId = TENCENT_ASR_ID,
        speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
    )

    private fun doubaoCreds() = Credentials(
        doubaoAppId = "fake-app",
        doubaoToken = "fake-token",
        doubaoResource = "fake-resource",
        speechProviderId = DOUBAO_ASR_ID,
        speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
    )

    private fun funTaskStarted(taskId: String = "task-1"): String = JSONObject()
        .put("header", JSONObject().put("event", "task-started").put("task_id", taskId))
        .put("payload", JSONObject())
        .toString()

    private fun funResultEvent(
        text: String,
        sentenceEnd: Boolean,
        sentenceId: Int,
        beginTime: Long,
        endTime: Long,
    ): String {
        val sentence = JSONObject()
            .put("text", text)
            .put("sentence_end", sentenceEnd)
            .put("sentence_id", sentenceId)
            .put("begin_time", beginTime)
            .put("end_time", endTime)
        return JSONObject()
            .put("header", JSONObject().put("event", "result-generated"))
            .put("payload", JSONObject().put("output", JSONObject().put("sentence", sentence)))
            .toString()
    }

    private fun tencentResult(sliceType: Int, index: Int, text: String): String = JSONObject()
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

    private fun gzip(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun doubaoFrame(
        payload: ByteArray,
        type: Int = 0x09,
        flags: Int = 0x03,
        sequence: Int = 1,
    ): ByteString {
        val body = gzip(payload)
        return ByteBuffer.allocate(12 + body.size)
            .put(0x11)
            .put(((type shl 4) or (flags and 0x0f)).toByte())
            .put(0x11)
            .put(0)
            .putInt(sequence)
            .putInt(body.size)
            .put(body)
            .array()
            .toByteString()
    }

    private fun doubaoAckFrame(): ByteString =
        doubaoFrame("{}".toByteArray(Charsets.UTF_8), type = 0x09, flags = 0x01)

    private fun doubaoSuccessFrame(
        utterances: List<JSONObject>,
        final: Boolean,
    ): ByteString {
        val array = JSONArray()
        utterances.forEach { array.put(JSONObject(it.toString())) }
        val result = JSONObject().put("utterances", array)
        val inner = JSONObject().put("result", result).apply {
            if (final) put("is_last_package", true)
        }
        val outer = JSONObject().put("payload_msg", inner.toString()).apply {
            if (final) put("is_last_package", true)
        }
        return doubaoFrame(
            outer.toString().toByteArray(Charsets.UTF_8),
            flags = if (final) 0x03 else 0x01,
        )
    }

    private class FakeSocket(
        private val request: Request,
        private val listener: WebSocketListener,
    ) : WebSocket {
        val sentText = CopyOnWriteArrayList<String>()
        val sentBytes = CopyOnWriteArrayList<ByteString>()
        @Volatile var canceled = 0
        @Volatile var closed = 0

        override fun request(): Request = request
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean {
            sentText += text
            return true
        }

        override fun send(bytes: ByteString): Boolean {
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
        fun message(bytes: ByteString) = listener.onMessage(this, bytes)
        fun failure() = listener.onFailure(this, IOException("simulated transient disconnect"), null)
    }

    private class FakeTransport : RealtimeWebSocketTransport {
        val requests = ArrayList<Request>()
        val sockets = ArrayList<FakeSocket>()
        override fun connect(request: Request, listener: WebSocketListener): WebSocket =
            FakeSocket(request, listener).also {
                requests += request
                sockets += it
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

        override fun schedule(delayMs: Long, task: () -> Unit): RealtimeScheduledTask =
            Task(delayMs, task).also { tasks += it }

        fun runNext() {
            val task = tasks.firstOrNull { !it.canceled } ?: return
            tasks.remove(task)
            task.block()
        }
    }

    private object NoopDoubaoStartupScheduler : DoubaoStartupScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit = {}
    }

    private companion object {
        val PCM_CHUNK = shortArrayOf(0x0102, -1, 0x7fff)
        const val POST_PARTIAL_MS = 40L
        const val POST_FINAL_MS = 60L
    }
}
