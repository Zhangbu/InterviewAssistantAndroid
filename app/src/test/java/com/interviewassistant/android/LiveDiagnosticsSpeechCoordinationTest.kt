package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

class LiveDiagnosticsSpeechCoordinationTest {
    private fun tempDir(): File = Files.createTempDirectory("live-diag-test").toFile()

    private fun awaitRecovery(recorder: LiveDiagnosticsRecorder) {
        val deadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < deadline && recorder.snapshot().recovering) {
            Thread.sleep(20L)
        }
        assertFalse("initial recovery must finish", recorder.snapshot().recovering)
    }

    @Test
    fun live11DiagnosticsIsExplicitBoundedAndContainsNoContent() {
        val dir = tempDir()
        val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 20_000,
            maxSegments = 4, maxSegmentBytes = 6_400, maxQueuedFrames = 8)
        awaitRecovery(recorder)
        assertFalse(recorder.isRecording())
        // Explicit start required; recording stays off until start() is invoked.
        recorder.offerPcm(ShortArray(1600) { 100 }, 1600, "MEDIA")
        assertEquals(0L, recorder.snapshot().pcmBytes)

        assertTrue(recorder.start("MEDIA"))
        assertTrue(recorder.isRecording())
        val block = ShortArray(1600) { index -> (index % 100).toShort() }
        repeat(20) { recorder.offerPcm(block, block.size, if (it < 10) "MEDIA" else "BRIDGE") }
        recorder.record(LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED, source = "ORAL", questionId = 1,
            chars = 11, outcome = "finalized", rawText = "spring mvc", correctedText = "Spring MVC")
        recorder.record(LiveDiagnosticEventKind.CORRECTION_APPLIED, source = "ORAL", questionId = 1,
            chars = 1, outcome = "conservative", elapsedMs = 12, rawText = "spring mvc", correctedText = "Spring MVC")
        recorder.stop("user_stop")
        assertFalse(recorder.isRecording())
        // After stop neither audio nor events are recorded/exported as new writes.
        recorder.record(LiveDiagnosticEventKind.ERROR, outcome = "after_stop_should_be_ignored")
        val stopped = recorder.snapshot()
        assertTrue(stopped.pcmBytes <= 20_000)
        assertTrue("bytes=${stopped.pcmBytes} reason=${stopped.limitReason}",
            stopped.pcmBytes > 0 && stopped.pcmBytes <= 20_000)
        // After stop, further audio is rejected.
        recorder.offerPcm(block, block.size, "MEDIA")
        assertEquals(stopped.pcmBytes, recorder.snapshot().pcmBytes)
        assertTrue(stopped.segmentCount in 1..4)
        assertTrue(stopped.eventCount >= 3)

        val sessionDir = stopped.sessionDirectory!!
        val wav = sessionDir.listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }.first()
        val header = wav.readBytes()
        assertEquals("RIFF", String(header.copyOfRange(0, 4), Charsets.US_ASCII))
        assertEquals("WAVE", String(header.copyOfRange(8, 12), Charsets.US_ASCII))
        assertEquals(44 + ByteBufferHeaderData(header).toInt(), header.size)
        assertTrue(header.size > 44)

        val manifest = File(sessionDir, "manifest.json").readText()
        assertTrue(manifest.contains("live-diagnostics-v1"))
        assertTrue(manifest.contains("schema"))
        val eventLines = recorder.recentEvents().joinToString("\n") { it.toLogLine() }
        assertTrue(eventLines.contains("CORRECTION_APPLIED"))
        assertTrue(eventLines.contains("chars=1"))
        assertFalse(eventLines.contains("after_stop_should_be_ignored"))
        // Normal/debug log representation stays content-free: no transcript / question / key text.
        assertFalse(eventLines.contains("Spring"))
        assertFalse(eventLines.contains("spring"))
        assertFalse(eventLines.contains("Bearer"))
        // Local opt-in diagnostic file allows side-by-side comparison of raw vs corrected transcript,
        // while still never storing credentials or raw error bodies. Each line must be strict JSON.
        val eventsFile = File(sessionDir, "events.jsonl").readText()
        val eventObjects = eventsFile.lines().filter { it.isNotBlank() }.map { JSONObject(it) }
        assertTrue(eventObjects.any {
            it.optString("event") == "TRANSCRIPTION_FINALIZED" &&
                it.optString("rawText") == "spring mvc" &&
                it.optString("correctedText") == "Spring MVC"
        })
        assertTrue(eventObjects.any {
            it.optString("event") == "CORRECTION_APPLIED" && it.optString("rawText") == "spring mvc"
        })
        assertFalse(eventsFile.contains("after_stop_should_be_ignored"))
        assertFalse(eventsFile.contains("Bearer"))
        val manifestJson = JSONObject(manifest)
        assertEquals("live-diagnostics-v1", manifestJson.getString("schema"))
        assertFalse(manifestJson.getBoolean("incomplete"))

        val zipBytes = recorder.exportZipBytes()
        val entries = ZipInputStream(zipBytes.inputStream()).use { zip ->
            generateSequence { zip.nextEntry?.name }.toList()
        }
        assertTrue(entries.contains("manifest.json"))
        assertTrue(entries.contains("events.jsonl"))
        assertTrue(entries.any { it.startsWith("segment-") && it.endsWith(".wav") })
        recorder.deleteAll()
        assertFalse(dir.exists())
    }

    @Test
    fun live14AnswerSkippedDiagnosticIsBoundedAndContentFree() {
        val dir = tempDir()
        val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 20_000)
        awaitRecovery(recorder)
        assertTrue(recorder.start("MEDIA"))
        recorder.record(
            LiveDiagnosticEventKind.ANSWER_SKIPPED,
            source = "ANSWER",
            questionId = 2,
            requestId = 7,
            revision = 1,
            elapsedMs = 42,
            outcome = "model_non_question",
            chars = 5,
        )
        recorder.stop("user_stop")
        val event = recorder.recentEvents().single { it.kind == LiveDiagnosticEventKind.ANSWER_SKIPPED }
        assertEquals("model_non_question", event.outcome)
        assertEquals(2L, event.questionId)
        assertEquals(7L, event.requestId)
        assertEquals(1, event.revision)
        assertEquals(42L, event.elapsedMs)
        assertEquals(5, event.chars)
        assertEquals("", event.rawText)
        assertEquals("", event.correctedText)
        val logLine = event.toLogLine()
        assertTrue(logLine.contains("ANSWER_SKIPPED"))
        assertTrue(logLine.contains("outcome=model_non_question"))
        assertTrue(logLine.contains("qid=2"))
        assertTrue(logLine.contains("rid=7"))
        assertTrue(logLine.contains("chars=5"))
        assertFalse(logLine.contains("[非问题]"))
        val sessionDir = recorder.snapshot().sessionDirectory!!
        val eventsFile = File(sessionDir, "events.jsonl").readText()
        val eventObjects = eventsFile.lines().filter { it.isNotBlank() }.map { JSONObject(it) }
        val skipped = eventObjects.single { it.optString("event") == "ANSWER_SKIPPED" }
        assertEquals("model_non_question", skipped.getString("outcome"))
        assertEquals(2L, skipped.getLong("questionId"))
        assertEquals(7L, skipped.getLong("requestId"))
        assertEquals(1, skipped.getInt("revision"))
        assertEquals(42L, skipped.getLong("elapsedMs"))
        assertEquals(5, skipped.getInt("chars"))
        assertFalse(eventsFile.contains("[非问题]"))
        recorder.deleteAll()
    }

    private fun ByteBufferHeaderData(header: ByteArray): Long =
        (header[40].toLong() and 0xff) or ((header[41].toLong() and 0xff) shl 8) or
            ((header[42].toLong() and 0xff) shl 16) or ((header[43].toLong() and 0xff) shl 24)

    @Test
    fun live11ContinuousSourceSwitchReconnectAndErrorRecovery() {
        val dir = tempDir()
        val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 1_000_000,
            maxSegments = 20, maxSegmentBytes = 3_200)
        awaitRecovery(recorder)
        // Continuous audio alternating real capture sources creates bounded segments without dropping recording.
        assertTrue(recorder.start("MEDIA"))
        val block = ShortArray(800) { 7 }
        repeat(8) { recorder.offerPcm(block, block.size, if (it % 2 == 0) "MEDIA" else "BRIDGE") }
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline &&
            (recorder.snapshot().segmentCount < 2 ||
                recorder.recentEvents().none { it.kind == LiveDiagnosticEventKind.SOURCE_CHANGED && it.source == "BRIDGE" } ||
                recorder.recentEvents().none { it.kind == LiveDiagnosticEventKind.SOURCE_CHANGED && it.source == "MEDIA" })) {
            Thread.sleep(20)
        }
        assertTrue(recorder.isRecording())
        val switched = recorder.snapshot()
        assertTrue("segments=${switched.segmentCount}", switched.segmentCount >= 2)
        assertTrue(recorder.recentEvents().any { it.kind == LiveDiagnosticEventKind.SOURCE_CHANGED && it.source == "BRIDGE" })
        assertTrue(recorder.recentEvents().any { it.kind == LiveDiagnosticEventKind.SOURCE_CHANGED && it.source == "MEDIA" })

        // Capture disconnect/release stops diagnostics and flushes a manifest; restart recovers a fresh session.
        recorder.stop("capture_released")
        assertFalse(recorder.isRecording())
        val firstDir = recorder.snapshot().sessionDirectory
        assertTrue(File(firstDir, "manifest.json").exists())
        assertTrue(File(firstDir, "events.jsonl").readText().contains("capture_released"))
        val firstBytes = recorder.snapshot().pcmBytes

        assertTrue(recorder.start("MEDIA"))
        repeat(2) { recorder.offerPcm(block, block.size, "MEDIA") }
        Thread.sleep(100)
        recorder.stop("reconnect_stop")
        assertTrue(recorder.snapshot().pcmBytes > 0)
        assertTrue(recorder.snapshot().pcmBytes <= firstBytes + 3_200)
        recorder.deleteAll()
        assertFalse(dir.exists())
        // Unwritable root fails cleanly and does not leave the recorder stuck in a recording state.
        val fileAsRoot = File(dir.parentFile, "not-a-directory-${System.nanoTime()}").apply { writeText("x") }
        val broken = LiveDiagnosticsRecorder(fileAsRoot)
        awaitRecovery(broken)
        assertFalse(broken.start("MEDIA"))
        assertFalse(broken.isRecording())
        broken.deleteAll()
        fileAsRoot.delete()
    }

    @Test
    fun live11RecorderEnforcesMaxDurationLimit() {
        var now = 1_000L
        val dir = tempDir()
        val recorder = LiveDiagnosticsRecorder(dir, clock = { now }, maxDurationMs = 500,
            maxBytes = 10_000_000, maxSegments = 20, maxSegmentBytes = 1_000_000)
        awaitRecovery(recorder)
        assertTrue(recorder.start("MEDIA"))
        recorder.offerPcm(ShortArray(800) { 1 }, 800, "MEDIA")
        Thread.sleep(80)
        now += 700
        recorder.offerPcm(ShortArray(800) { 1 }, 800, "MEDIA")
        val deadline = System.currentTimeMillis() + 2_000L
        while (recorder.isRecording() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L)
        }
        assertFalse("snapshot=${recorder.snapshot()}", recorder.isRecording())
        assertEquals("max_duration", recorder.snapshot().limitReason)
        recorder.stop("test_cleanup")
    }

    @Test
    fun live13CredentialsPreserveLegacyAndExplicitRouting() {
        val legacyLocal = Credentials(speechProviderId = LOCAL_ASR_ID)
        assertEquals(SpeechRouteMode.LOCAL_ONLY, selectedSpeechRouteMode(legacyLocal))
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(legacyLocal))
        assertNull(asrConfigurationError(legacyLocal))

        val legacyOnline = Credentials(deepSeekAsrKey = "fake-asr")
        assertEquals(SpeechRouteMode.ONLINE_ONLY, selectedSpeechRouteMode(legacyOnline))
        assertEquals(DEEPSEEK_ASR_ID, selectedSpeechProvider(legacyOnline))
        assertNull(asrConfigurationError(legacyOnline))
        assertNotNull(asrConfigurationError(Credentials().copy(deepSeekKey = "fake-text-only")))

        val hybrid = selectSpeechRoute(Credentials(deepSeekAsrKey = "fake-asr"), SpeechRouteMode.SMART_HYBRID)
        assertEquals(SpeechRouteMode.SMART_HYBRID, selectedSpeechRouteMode(hybrid))
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(hybrid))
        assertNull(asrConfigurationError(hybrid))
        // Filling/changing the text model key must not switch the explicit speech route.
        val afterTextEdit = selectTextModel(hybrid, DEEPSEEK_PROVIDER_ID, DEFAULT_DEEPSEEK_MODEL)
        assertEquals(SpeechRouteMode.SMART_HYBRID, selectedSpeechRouteMode(afterTextEdit))
        val restored = credentialsFromJson(credentialsToJson(hybrid))
        assertEquals(SpeechRouteMode.SMART_HYBRID, selectedSpeechRouteMode(restored))
        assertEquals(hybrid.speechProviderId, restored.speechProviderId)
        val dual = selectSpeechRoute(restored, SpeechRouteMode.DUAL_COMPARE)
        assertEquals(SpeechRouteMode.DUAL_COMPARE, selectedSpeechRouteMode(credentialsFromJson(credentialsToJson(dual))))
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(dual))
        // Text-only key without dedicated ASR key is allowed in hybrid (local primary) with fallback notice.
        val hybridNoOnline = selectSpeechRoute(Credentials().copy(deepSeekKey = "fake-text-only"),
            SpeechRouteMode.SMART_HYBRID)
        assertNull(asrConfigurationError(hybridNoOnline))
        assertNotNull(onlineAsrConfigurationError(hybridNoOnline))
        val onlineOnlyNoAsr = selectSpeechRoute(Credentials().copy(deepSeekKey = "fake-text-only"),
            SpeechRouteMode.ONLINE_ONLY)
        assertNotNull(asrConfigurationError(onlineOnlyNoAsr))
    }

    private class FakeScheduler : SpeechTimeoutScheduler {
        val blocks = ArrayList<() -> Unit>()
        var cancelCount = 0
        override fun schedule(delayMs: Long, block: () -> Unit): SpeechReviewCancellation {
            blocks += block
            return object : SpeechReviewCancellation {
                override fun cancel() { cancelCount++ }
            }
        }
    }

    private class FakeEngine : SpeechReviewEngine {
        data class Call(val callback: (SpeechReviewOutcome) -> Unit)
        val calls = ArrayList<Call>()
        var cancelCount = 0
        override fun review(
            credentials: Credentials,
            pcm: ByteArray,
            language: String,
            callback: (SpeechReviewOutcome) -> Unit,
        ): SpeechReviewCancellation {
            calls += Call(callback)
            return object : SpeechReviewCancellation {
                override fun cancel() { cancelCount++ }
            }
        }
    }

    private val fakeCreds = Credentials(deepSeekAsrKey = "fake-asr")

    @Test
    fun live13SmartHybridReviewsOnlySuspiciousFragmentsAndFallsBackWithNotice() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = SpeechCollaborationCoordinator(
            mode = SpeechRouteMode.SMART_HYBRID,
            engine = engine,
            scheduler = scheduler,
            onState = {},
        )
        coordinator.beginQuestion(1, 1, "Spring MVC")
        val decisions = ArrayList<SpeechComparisonView>()
        // Clear normal fragment: no online request is made (no extra billing).
        val requested = coordinator.submitReview(SpeechBinding(1, 1, 1), ByteArray(64) { 1 },
            "Spring MVC", fakeCreds) { decisions += it }
        assertFalse(requested)
        assertTrue(engine.calls.isEmpty())
        assertEquals(SpeechReviewSelection.NOT_REVIEWED, decisions.single().selection)

        // Suspicious trailing fragment: one bounded online review on the same PCM segment.
        val binding = SpeechBinding(1, 2, 1)
        assertTrue(coordinator.submitReview(binding, ByteArray(64) { 2 }, "Spring MVC 的", fakeCreds) { decisions += it })
        assertEquals(1, engine.calls.size)
        engine.calls.single().callback(SpeechReviewOutcome(text = "Spring MVC 的", latencyMs = 30))
        assertEquals(SpeechReviewSelection.BOTH_AGREE, decisions.last().selection)
        assertEquals("Spring MVC 的", decisions.last().selectedText)

        // 429/rate-limit: local result is kept and a visible fallback notice is produced.
        coordinator.beginQuestion(2, 1, "接口和抽象类")
        assertTrue(coordinator.submitReview(SpeechBinding(2, 3, 1), ByteArray(64) { 3 },
            "接口和抽象类，", fakeCreds) { decisions += it })
        engine.calls.last().callback(SpeechReviewOutcome(errorClass = "HTTP_429", httpCode = 429, rateLimited = true))
        val fallback = decisions.last()
        assertEquals(SpeechReviewSelection.LOCAL_FALLBACK, fallback.selection)
        assertEquals("接口和抽象类，", fallback.selectedText)
        assertTrue(fallback.notice.contains("429"))
        assertEquals(SpeechRouteState.LOCAL_FALLBACK, coordinator.currentState.status)
    }

    @Test
    fun live13DualCompareShowsBothPathsAndBoundsConcurrency() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = SpeechCollaborationCoordinator(
            mode = SpeechRouteMode.DUAL_COMPARE,
            engine = engine,
            scheduler = scheduler,
            maxConcurrent = 1,
            onState = {},
        )
        coordinator.beginQuestion(1, 1, "principle and pricing")
        val decisions = ArrayList<SpeechComparisonView>()
        assertTrue(coordinator.submitReview(SpeechBinding(1, 1, 1), ByteArray(32) { 4 },
            "principle and pricing", fakeCreds) { decisions += it })
        // Bounded concurrency: second concurrent request immediately falls back to the local path,
        // but it is the newer segment for the same question/revision so it becomes the only valid binding.
        assertFalse(coordinator.submitReview(SpeechBinding(1, 2, 1), ByteArray(32) { 5 },
            "principle and pricing", fakeCreds) { decisions += it })
        assertEquals(1, engine.calls.size)
        assertEquals(1, decisions.size)
        assertEquals(SpeechReviewSelection.LOCAL_FALLBACK, decisions.last().selection)
        assertTrue(decisions.last().notice.contains("并发"))
        val stateAfterFallback = coordinator.currentState

        // The older segment's late online result must be dropped: no state mutation and no onDecision
        // (so PlaybackCaptureService cannot apply a correction or append a rescue for segment 1).
        engine.calls.single().callback(SpeechReviewOutcome(text = "principle and pricing", latencyMs = 20))
        assertEquals(1, decisions.size)
        assertEquals(stateAfterFallback, coordinator.currentState)
        assertTrue(coordinator.currentState.comparisons.none { it.selection == SpeechReviewSelection.BOTH_AGREE })
        // Duplicate late callbacks for the stale segment stay ignored too.
        engine.calls.single().callback(SpeechReviewOutcome(text = "principle and pricing"))
        assertEquals(1, decisions.size)

        // The latest segment can still obtain one final decision once concurrency frees up, and duplicate
        // callbacks for it cannot publish a second decision.
        assertTrue(coordinator.submitReview(SpeechBinding(1, 3, 1), ByteArray(32) { 6 },
            "principle and pricing", fakeCreds) { decisions += it })
        assertEquals(2, engine.calls.size)
        engine.calls.last().callback(SpeechReviewOutcome(text = "principle and pricing", latencyMs = 20))
        val view = decisions.last()
        assertEquals(2, decisions.size)
        assertEquals("principle and pricing", view.localText)
        assertEquals("principle and pricing", view.onlineText)
        assertEquals(SpeechReviewSelection.BOTH_AGREE, view.selection)
        val countBefore = decisions.size
        engine.calls.last().callback(SpeechReviewOutcome(text = "principle and pricing"))
        assertEquals(countBefore, decisions.size)
    }

    @Test
    fun live13SameQuestionNewSegmentSupersedesOldAndDropsLateResultWithoutStateMutation() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val states = ArrayList<SpeechCollaborationState>()
        val diagnostics = ArrayList<LiveDiagnosticEventKind>()
        val coordinator = SpeechCollaborationCoordinator(
            mode = SpeechRouteMode.DUAL_COMPARE,
            engine = engine,
            scheduler = scheduler,
            diagnostics = { kind, _, _, _, _, _, _ -> diagnostics += kind },
            onState = { states += it },
        )
        coordinator.beginQuestion(7, 1, "本地原句", segmentId = 1)
        val decisions = ArrayList<SpeechComparisonView>()
        assertTrue(coordinator.submitReview(SpeechBinding(7, 1, 1), ByteArray(16) { 1 },
            "本地原句", fakeCreds) { decisions += it })
        // Same question and revision, newer segment: old in-flight segment is superseded immediately.
        coordinator.beginQuestion(7, 1, "本地原句", segmentId = 2)
        assertEquals(1, engine.cancelCount)
        val afterSupersede = coordinator.currentState
        val statesAfterSupersede = states.size
        assertTrue(afterSupersede.comparisons.isEmpty())
        assertEquals(SpeechRouteState.LOCAL_REALTIME, afterSupersede.status)

        // Late old-segment result: no decision, no state/comparisons/fallbackNotice/lastSelection change.
        engine.calls.single().callback(SpeechReviewOutcome(text = "迟到在线结果", latencyMs = 5))
        assertTrue(decisions.isEmpty())
        assertEquals(afterSupersede, coordinator.currentState)
        assertEquals(statesAfterSupersede, states.size)
        assertTrue(diagnostics.contains(LiveDiagnosticEventKind.REVIEW_LATE_DROPPED))

        // Newest segment still reviews normally and emits exactly one decision.
        assertTrue(coordinator.submitReview(SpeechBinding(7, 2, 1), ByteArray(16) { 2 },
            "本地原句", fakeCreds) { decisions += it })
        assertEquals(2, engine.calls.size)
        engine.calls.last().callback(SpeechReviewOutcome(text = "本地原句", latencyMs = 8))
        assertEquals(1, decisions.size)
        assertEquals(SpeechReviewSelection.BOTH_AGREE, decisions.single().selection)
        val settled = coordinator.currentState
        // Any late callback for either the old segment or the settled segment is ignored.
        engine.calls.first().callback(SpeechReviewOutcome(text = "旧片段迟到结果"))
        engine.calls.last().callback(SpeechReviewOutcome(text = "本地原句"))
        assertEquals(1, decisions.size)
        assertEquals(settled, coordinator.currentState)
    }

    @Test
    fun live13NewQuestionCancelsInFlightAndDropsLateReview() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = SpeechCollaborationCoordinator(
            mode = SpeechRouteMode.DUAL_COMPARE,
            engine = engine,
            scheduler = scheduler,
            onState = {},
        )
        coordinator.beginQuestion(10, 1, "Spring MVC")
        val decisions = ArrayList<SpeechComparisonView>()
        assertTrue(coordinator.submitReview(SpeechBinding(10, 1, 1), ByteArray(16) { 1 },
            "Spring MVC", fakeCreds) { decisions += it })
        coordinator.beginQuestion(11, 1, "HashMap")
        assertTrue(engine.cancelCount >= 1)
        // Cancelled in-flight review: late callback is dropped (no decision) and never overwrites current state.
        engine.calls.single().callback(SpeechReviewOutcome(text = "Spring MVC 原理"))
        assertTrue(decisions.isEmpty())
        assertTrue(coordinator.currentState.comparisons.isEmpty())
        assertEquals(SpeechRouteState.LOCAL_REALTIME, coordinator.currentState.status)
    }

    @Test
    fun live13TimeoutFallsBackLocalOnceAndLateOnlineCannotOverride() {
        val engine = FakeEngine()
        val scheduler = FakeScheduler()
        val coordinator = SpeechCollaborationCoordinator(
            mode = SpeechRouteMode.SMART_HYBRID,
            engine = engine,
            scheduler = scheduler,
            timeoutMs = 1_000,
            onState = {},
        )
        coordinator.beginQuestion(20, 1, "超时片段，")
        val decisions = ArrayList<SpeechComparisonView>()
        assertTrue(coordinator.submitReview(SpeechBinding(20, 1, 1), ByteArray(16) { 1 },
            "超时片段，", fakeCreds) { decisions += it })
        assertEquals(1, scheduler.blocks.size)
        scheduler.blocks.single().invoke()
        assertEquals(1, decisions.size)
        assertEquals(SpeechReviewSelection.LOCAL_FALLBACK, decisions.single().selection)
        assertEquals("TIMEOUT", decisions.single().errorClass)
        assertTrue("engine should be cancelled on timeout", engine.cancelCount >= 1)
        // The network response arriving after timeout is ignored (no second decision / no overwrite).
        engine.calls.single().callback(SpeechReviewOutcome(text = "迟到的在线结果"))
        assertEquals(1, decisions.size)
        assertEquals("超时片段，", coordinator.currentState.comparisons.single().selectedText)
    }

    @Test
    fun live13OnlineOnlyUnavailableConfigurationIsExplicit() {
        val onlineOnly = selectSpeechRoute(Credentials().copy(deepSeekKey = "fake-text-only"), SpeechRouteMode.ONLINE_ONLY)
        assertEquals(SpeechRouteMode.ONLINE_ONLY, selectedSpeechRouteMode(onlineOnly))
        assertNotNull(asrConfigurationError(onlineOnly))
        // Local fallback keeps working when online is missing in hybrid mode.
        val hybrid = selectSpeechRoute(onlineOnly, SpeechRouteMode.SMART_HYBRID)
        assertNull(asrConfigurationError(hybrid))
        assertFalse(selectedSpeechProvider(hybrid) == DEEPSEEK_ASR_ID)
    }

    @Test
    fun live12StructuredShortChineseAndEnglishStreamFallback() {
        val zh = "[口语简答]我先说核心：优先保证实时性。再说明取舍。\n[完整回答]第一段完整说明。\n- 要点一\n- 要点二\n- 要点三"
        val zhParsed = BilingualTranslation.parseStreamingResponse(zh, expectTranslationHeader = false, isFinal = true)
        assertTrue(zhParsed.hasStructuredShort)
        assertEquals("我先说核心：优先保证实时性。再说明取舍。", zhParsed.shortAnswer)
        assertTrue(zhParsed.answerBody.startsWith("第一段完整说明"))
        assertEquals("", zhParsed.shortChineseAnswer)

        val enRaw = "[中文释义] 解释 Spring MVC\n[英文简答] Spring MVC uses a front controller. Then it dispatches handlers.\n" +
            "[中文简答] Spring MVC 先由前端控制器接收请求，再分发给处理器。\n" +
            "[完整回答] Full English explanation.\n- One\n- Two\n- Three\n[中文回答] 完整中文回答"
        val enParsed = BilingualTranslation.parseStreamingResponse(enRaw, expectTranslationHeader = true, isFinal = true)
        assertEquals("解释 Spring MVC", enParsed.questionTranslation)
        assertTrue(enParsed.hasStructuredShort)
        assertEquals("Spring MVC uses a front controller. Then it dispatches handlers.", enParsed.shortAnswer)
        assertEquals("Spring MVC 先由前端控制器接收请求，再分发给处理器。", enParsed.shortChineseAnswer)
        assertEquals("Full English explanation.\n- One\n- Two\n- Three", enParsed.answerBody)
        assertEquals("完整中文回答", enParsed.embeddedChineseAnswer)

        // Streaming half-packet must never leak an incomplete internal tag into visible short answer/full body.
        val half = "[中文释义] 解释 JVM\n[英文简答] JVM GC tracks objects.\n[完整回答] JVM GC 完[英文简"
        val halfParsed = BilingualTranslation.parseStreamingResponse(half, expectTranslationHeader = true, isFinal = false)
        assertEquals("JVM GC tracks objects.", halfParsed.shortAnswer)
        assertFalse(halfParsed.answerBody.contains("[英文简"))
        // Missing markers falls back to the full content untouched (no hard character slicing).
        val plain = "Plain answer without any marker. Second sentence. Third sentence."
        val plainParsed = BilingualTranslation.parseStreamingResponse(plain, expectTranslationHeader = false, isFinal = true)
        assertFalse(plainParsed.hasStructuredShort)
        assertEquals(plain, plainParsed.shortAnswer)
        assertEquals(plain, plainParsed.answerBody)
    }
}
