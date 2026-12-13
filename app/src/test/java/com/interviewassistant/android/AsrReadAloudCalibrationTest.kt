package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

class AsrReadAloudCalibrationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun loadSeed(): TechnicalVocabularySeedDocument {
        val file = listOf(
            File("src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
            File("app/src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate bundled ${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}")
        return TechnicalVocabularySeedLoader.parseSeedJson(file.readText(StandardCharsets.UTF_8))
    }

    private fun voicedPcmSamples(durationSec: Double = 1.0): ShortArray {
        val count = (AsrCalibrationController.SAMPLE_RATE * durationSec).toInt()
        return ShortArray(count) { i ->
            (sin(2.0 * PI * 220.0 * i / AsrCalibrationController.SAMPLE_RATE) * 10_000.0).toInt().toShort()
        }
    }

    // --- ASR-01 / ASR-03 Context-Bounded Positive & Negative Tests ---

    @Test
    fun contextBoundedDatabaseVariantsPreserveLowConfidenceAndCorrectWhenGrounded() {
        val seedEntries = loadSeed().entries
        val rawDbCompare = "circlecle数据库跟post circle数据库的区别。"
        val rawPgPartition = "你们有在PGCl上使用分区的功能吗？"

        // Without Oracle / PostgreSQL domain hints:
        // - post circle next to 数据库 is high-confidence PostgreSQL
        // - circlecle & PGCl stay UNTOUCHED (low confidence, never globally forced!)
        val lowConfCompare = AsrContextCorrector.correct(
            rawText = rawDbCompare,
            contextHints = "",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawDbCompare, lowConfCompare.rawText)
        assertEquals("circlecle数据库跟PostgreSQL数据库的区别。", lowConfCompare.correctedText)

        val lowConfPartition = AsrContextCorrector.correct(
            rawText = rawPgPartition,
            contextHints = "",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawPgPartition, lowConfPartition.rawText)
        assertEquals(rawPgPartition, lowConfPartition.correctedText)
        assertFalse(lowConfPartition.hasChanges)

        // With domain hints grounded in resume/JD/recent context: both rewrite accurately while preserving rawText
        val groundedCompare = AsrContextCorrector.correct(
            rawText = rawDbCompare,
            contextHints = "熟悉 Oracle 和 PostgreSQL 数据库调优",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawDbCompare, groundedCompare.rawText)
        assertEquals("Oracle数据库跟PostgreSQL数据库的区别。", groundedCompare.correctedText)
        assertEquals(2, groundedCompare.spans.size)

        val groundedPartition = AsrContextCorrector.correct(
            rawText = rawPgPartition,
            contextHints = "负责 PostgreSQL 千万级数据分区表设计",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawPgPartition, groundedPartition.rawText)
        assertEquals("你们有在PostgreSQL上使用分区的功能吗？", groundedPartition.correctedText)
    }

    @Test
    fun guardsNamesOrdinaryEnglishAcronymsAndCodeFromFalseRewrites() {
        val seedEntries = loadSeed().entries
        val hints = "Oracle PostgreSQL MySQL Redis SQL Spring Boot"
        val protectedCases = listOf(
            "Draw a post circle on the whiteboard for the database diagram.",
            "I really enjoyed the movie sequel about Oracle Park.",
            "She shared the photo with my circle of friends.",
            "This film is rated PG-13 and sponsored by P&G.",
            "Mr. Circle met Alice at the hotel.",
            "Call `PGCl.init()` and inspect `db.pgcl` or `/api/pgcl/v1` and `post_circle` and `circlecle_v2`.",
            "Check my-post-circle component and obj.post_circle() method.",
            "my circlecle database query", // Must NOT rewrite circlecle inside "my circlecle" into "my Oracle"
        )
        for (input in protectedCases) {
            val result = AsrContextCorrector.correct(
                rawText = input,
                contextHints = if (input.startsWith("my circlecle")) "Oracle" else hints,
                vocabularyEntries = seedEntries,
            )
            assertEquals("False rewrite on protected input: $input", input, result.correctedText)
        }
    }

    // --- ASR-10 Alignment & Reliable-Difference Extraction Tests ---

    @Test
    fun alignerExtractsOnlyReliableAnchoredDifferencesAndRejectsNoise() {
        val recognized = "<|zh|><|NEUTRAL|>请问 circlecle 数据库和 post circle 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
        val result = CalibrationAligner.extractCandidates(AsrCalibrationPresets.databaseSql, recognized)
        assertEquals(2, result.matchedTargetsCount) // MySQL and SQL matched cleanly
        assertEquals(4, result.totalTargetsCount)
        assertEquals(2, result.candidates.size)
        assertEquals("Oracle", result.candidates[0].targetTerm)
        assertEquals("circlecle", result.candidates[0].observedText)
        assertEquals("PostgreSQL", result.candidates[1].targetTerm)
        assertEquals("post circle", result.candidates[1].observedText)

        // Perfect recognition yields 0 candidates
        val exact = CalibrationAligner.extractCandidates(
            AsrCalibrationPresets.databaseSql,
            AsrCalibrationPresets.databaseSql.referenceText,
        )
        assertEquals(4, exact.matchedTargetsCount)
        assertTrue(exact.candidates.isEmpty())

        // Noisy / generic single-word stopwords ("post", "circle", single char "a", anchor keywords) are rejected
        val noisy = CalibrationAligner.extractCandidates(
            AsrCalibrationPresets.databaseSql,
            "请问 circle 数据库和 post 数据库以及 a 索引与 数据库 分区有什么区别。",
        )
        assertTrue("Expected noisy generic spans to be rejected, got ${noisy.candidates}", noisy.candidates.isEmpty())
    }

    // --- ASR-10 Error Handling, Isolation, Resource Release, Persistence & Real Q&A Pipeline ---

    @Test
    fun calibrationHandlesErrorsResourceReleaseAndNeverTriggersQaOrVoiceprint() {
        val dir = tempFolder.newFolder("vocab-cal-errors")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val vpDir = tempFolder.newFolder("vp-isolated")
        val voiceprint = VoiceprintController(VoiceprintStore(vpDir), { false }, {})

        TranscriptStore.clear()
        val initialTranscriptCount = TranscriptStore.state.value.finalizedCount

        // 1. No local model
        val noModel = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { false },
            openDecoder = { error("should not open") },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        assertFalse(noModel.startReading())
        assertEquals(AsrCalibrationErrorKind.NO_LOCAL_MODEL, noModel.state.value.errorKind)

        // 2. No microphone permission
        val noPerm = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = { error("should not open") },
            hasMicPermission = { false },
            isCaptureConflictActive = { false },
        )
        assertFalse(noPerm.startReading())
        assertEquals(AsrCalibrationErrorKind.NO_MIC_PERMISSION, noPerm.state.value.errorKind)

        // 3. Concurrent meeting capture / voiceprint conflict
        val conflict = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = { error("should not open") },
            hasMicPermission = { true },
            isCaptureConflictActive = { true },
        )
        assertFalse(conflict.startReading())
        assertEquals(AsrCalibrationErrorKind.CAPTURE_CONFLICT, conflict.state.value.errorKind)

        // 4. Empty / silent audio
        val decoderOpened = AtomicInteger(0)
        val decoderClosed = AtomicBoolean(false)
        val emptyController = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                decoderOpened.incrementAndGet()
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = ""
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        emptyController.runCalibrationOnSamples(ShortArray(16_000))
        assertEquals(AsrCalibrationErrorKind.EMPTY_AUDIO, emptyController.state.value.errorKind)
        assertEquals(0, decoderOpened.get()) // Silence rejected before even opening decoder

        // 5. Decoder exception closes decoder cleanly and reports DECODE_FAILED
        val failingController = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = error("native decode failure")
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        failingController.runCalibrationOnSamples(voicedPcmSamples())
        assertEquals(AsrCalibrationErrorKind.DECODE_FAILED, failingController.state.value.errorKind)
        assertTrue("Decoder must be closed in finally", decoderClosed.get())

        // Cancel resets cleanly to IDLE
        failingController.cancel()
        assertEquals(AsrCalibrationPhase.IDLE, failingController.state.value.phase)
        assertEquals(AsrCalibrationErrorKind.NONE, failingController.state.value.errorKind)

        // Isolation checks: calibration NEVER mutated TranscriptStore or VoiceprintController
        assertEquals(initialTranscriptCount, TranscriptStore.state.value.finalizedCount)
        assertFalse(voiceprint.isEnrolled())
        assertFalse(File(dir, "calibration.wav").exists())
    }

    @Test
    fun confirmedCalibrationMappingsPersistReloadEditDeleteAndApplyInRealQaPipeline() {
        val dir = tempFolder.newFolder("vocab-cal-persist")
        val seed = loadSeed()
        val vocab = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
        val decoderClosed = AtomicBoolean(false)

        val calibration = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String =
                        "请问 circlecle 数据库和 post circle 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )

        val alignment = calibration.runCalibrationOnSamples(voicedPcmSamples())
        assertNotNull(alignment)
        assertTrue(decoderClosed.get())
        assertEquals(AsrCalibrationPhase.REVIEW, calibration.state.value.phase)
        assertEquals(2, calibration.state.value.candidates.size)

        // Before confirmation: nothing auto-saved to vocabulary!
        assertFalse(vocab.state.value.entries.any { it.term == "Oracle" })

        // Confirm circlecle -> Oracle; ignore post circle -> PostgreSQL
        val oracleCandidate = calibration.state.value.candidates.first { it.targetTerm == "Oracle" }
        val pgCandidate = calibration.state.value.candidates.first { it.targetTerm == "PostgreSQL" }
        assertTrue(calibration.confirmCandidate(oracleCandidate.id).isSuccess)
        calibration.ignoreCandidate(pgCandidate.id)
        assertEquals(1, calibration.state.value.confirmedCount)

        // Simulate restart: brand-new controller reloads persisted local vocabulary from disk
        val reloadedVocab = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
        val oracleEntry = reloadedVocab.state.value.entries.firstOrNull { it.term == "Oracle" }
        assertNotNull("Confirmed Oracle entry must persist across restart", oracleEntry)
        assertTrue(oracleEntry!!.isDeletable)
        assertTrue(oracleEntry.aliases.any { it.text == "circlecle" && it.matchKind == AliasMatchKind.PHONETIC_OR_FUZZY && it.requiresTechnicalContext })

        // Ignored candidate was NOT added as a PostgreSQL alias
        val pgEntry = reloadedVocab.state.value.entries.first { it.term == "PostgreSQL" }
        assertFalse(pgEntry.aliases.any { it.text == "post circle" })

        // Confirm PGCl -> PostgreSQL directly as well, then test full TranscriptStore -> Dispatcher -> QuestionQueue pipeline
        assertTrue(
            reloadedVocab.confirmCalibrationAlias(
                canonicalTerm = "PostgreSQL",
                observedAlias = "PGCl",
                category = TechnicalVocabularyCategory.DATABASE,
            ).isSuccess,
        )

        TranscriptStore.clear()
        val generation = TranscriptStore.begin()
        val queue = QuestionQueue().apply { baseline(TranscriptStore.state.value.finalizedCount) }
        val dispatcher = TranscriptQuestionDispatcher(queue)
        val dispatchedQuestions = mutableListOf<String>()

        fun emitFinal(raw: String) {
            TranscriptStore.update(generation) {
                it.copy(
                    active = true,
                    partial = "",
                    finalized = it.finalized + raw,
                    finalizedCount = it.finalizedCount + 1,
                )
            }
            dispatcher.collect(
                transcript = TranscriptStore.state.value,
                autoAssist = true,
                contextHints = "", // Zero extra hints: calibrated local vocabulary + sentence DB cue suffices!
                isGenerating = { false },
                vocabularyEntries = reloadedVocab.state.value.entries,
                submitAnswer = { dispatchedQuestions += it },
            )
        }

        val raw1 = "circlecle数据库跟post circle数据库的区别。"
        val raw2 = "你们有在PGCl上使用分区的功能吗？"
        emitFinal(raw1)
        emitFinal(raw2)

        assertEquals(2, dispatchedQuestions.size)
        assertEquals("Oracle数据库跟PostgreSQL数据库的区别。", dispatchedQuestions[0])
        assertEquals("你们有在PostgreSQL上使用分区的功能吗？", dispatchedQuestions[1])
        // Raw transcripts stay verbatim in TranscriptStore
        assertEquals(listOf(raw1, raw2), TranscriptStore.state.value.finalized)

        // Code identifier safety STILL holds even after confirming PGCl -> PostgreSQL!
        val codeResult = AsrContextCorrector.correct(
            rawText = "检查 `PGCl.create()` 和 db.pgcl 的分区代码",
            vocabularyEntries = reloadedVocab.state.value.entries,
        )
        assertEquals("检查 `PGCl.create()` 和 db.pgcl 的分区代码", codeResult.correctedText)

        // Deleting the calibrated Oracle user term immediately removes the mapping
        assertTrue(reloadedVocab.deleteUserTerm(oracleEntry.id).isSuccess)
        val afterDelete = AsrContextCorrector.correct(
            rawText = raw1,
            contextHints = "",
            vocabularyEntries = reloadedVocab.state.value.entries,
        )
        assertEquals("circlecle数据库跟PostgreSQL数据库的区别。", afterDelete.correctedText)
    }

    private fun awaitUninterruptibly(latch: CountDownLatch, timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (true) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) return latch.count == 0L
                try {
                    return latch.await(remainingNanos, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun awaitStopOrInterrupt(latch: CountDownLatch, timeoutMs: Long): Boolean {
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            true
        }
    }

    @Test
    fun cancelBeforeCaptureStartsPreventsRecordingAndWipesPcm() {
        val dir = tempFolder.newFolder("vocab-cal-cancel-before-start")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val reachedBeforeCapture = CountDownLatch(1)
        val allowProceed = CountDownLatch(1)
        val pcmWiped = CountDownLatch(1)
        val pcmAllZero = AtomicBoolean(false)
        val captureEnteredCount = AtomicInteger(0)
        val backgroundFailure = AtomicReference<Throwable?>(null)

        val controller = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = { error("decoder must not open when cancelled before start") },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
            startAudioCapture = {
                captureEnteredCount.incrementAndGet()
                Result.success(0)
            },
            beforeAcquireCaptureHook = {
                try {
                    reachedBeforeCapture.countDown()
                    assertTrue(
                        "Timed out waiting for allowProceed in cancelBeforeCaptureStarts",
                        awaitUninterruptibly(allowProceed, 5_000L),
                    )
                } catch (t: Throwable) {
                    backgroundFailure.compareAndSet(null, t)
                    throw t
                }
            },
            onPcmWipedHook = { _, allZero ->
                pcmAllZero.set(allZero)
                pcmWiped.countDown()
            },
        )

        assertTrue(controller.startReading())
        assertTrue(reachedBeforeCapture.await(5, TimeUnit.SECONDS))
        controller.cancel()
        allowProceed.countDown()

        assertTrue(pcmWiped.await(5, TimeUnit.SECONDS))
        backgroundFailure.get()?.let { throw AssertionError("Background assertion failed", it) }
        assertEquals("Cancelled thread must NEVER start recording", 0, captureEnteredCount.get())
        assertTrue("Transient PCM buffer must be wiped to zeros", pcmAllZero.get())
        assertEquals(AsrCalibrationPhase.IDLE, controller.state.value.phase)
        assertEquals(null, controller.currentActiveCaptureGenerationForTest())
    }

    @Test
    fun rapidRestartSerializesReleaseBeforeNewCaptureWithoutBlockingCaller() {
        val dir = tempFolder.newFolder("vocab-cal-rapid-restart")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val session1Attached = CountDownLatch(1)
        val session1Stopped = CountDownLatch(1)
        val enteringRelease1 = CountDownLatch(1)
        val allowRelease1 = CountDownLatch(1)
        val release1Done = AtomicBoolean(false)
        val session2ReachedCaptureGate = CountDownLatch(1)
        val session2Started = AtomicBoolean(false)
        val session2Done = CountDownLatch(1)
        val bothGenerationsWiped = CountDownLatch(2)
        val activeRecorders = AtomicInteger(0)
        val maxConcurrentRecorders = AtomicInteger(0)
        val releasedHandles = AtomicInteger(0)
        val wipedResults = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val wipedGenerationIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val backgroundFailure = AtomicReference<Throwable?>(null)
        val sampleAudio = voicedPcmSamples(1.0)
        val callIndex = AtomicInteger(0)
        val hookCallIndex = AtomicInteger(0)

        fun recordBackgroundAssertion(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                backgroundFailure.compareAndSet(null, t)
                throw t
            }
        }

        val controller = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String =
                        "请问 circlecle 数据库和 PostgreSQL 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
                    override fun close() = Unit
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
            beforeAcquireCaptureHook = {
                if (hookCallIndex.incrementAndGet() == 2) {
                    session2ReachedCaptureGate.countDown()
                }
            },
            startAudioCapture = { session ->
                val runNum = callIndex.incrementAndGet()
                val stopLatch = CountDownLatch(1)
                val handle = object : CalibrationAudioHandle {
                    override fun stop() {
                        stopLatch.countDown()
                        if (runNum == 1) session1Stopped.countDown()
                    }
                    override fun release() {
                        recordBackgroundAssertion {
                            if (runNum == 1) {
                                enteringRelease1.countDown()
                                // Native AudioRecord.release() is non-interruptible; keep release blocked
                                // even if cancel()'s Thread.interrupt() arrives during release().
                                assertTrue(
                                    "Timed out waiting for allowRelease1 during simulated release()",
                                    awaitUninterruptibly(allowRelease1, 5_000L),
                                )
                                release1Done.set(true)
                            }
                            releasedHandles.incrementAndGet()
                        }
                    }
                }
                if (!session.tryAttach(handle)) {
                    handle.release()
                    return@AsrCalibrationController Result.success(0)
                }
                val concurrent = activeRecorders.incrementAndGet()
                maxConcurrentRecorders.accumulateAndGet(concurrent, ::maxOf)
                try {
                    recordBackgroundAssertion {
                        if (runNum == 1) {
                            session1Attached.countDown()
                            // Hold recording open until cancel/restart signals stop() or interrupt()
                            assertTrue(
                                "Timed out waiting for session 1 stop signal",
                                awaitStopOrInterrupt(stopLatch, 5_000L),
                            )
                        } else {
                            assertTrue(
                                "Session 2 must NOT start before session 1 finishes releasing",
                                release1Done.get(),
                            )
                            session2Started.set(true)
                            session.onChunk(sampleAudio, sampleAudio.size)
                        }
                    }
                    Result.success(sampleAudio.size)
                } finally {
                    activeRecorders.decrementAndGet()
                    handle.stop()
                    handle.release()
                    session.detach(handle)
                    if (runNum == 2) session2Done.countDown()
                }
            },
            onPcmWipedHook = { gen, allZero ->
                wipedResults.add(gen to allZero)
                if (wipedGenerationIds.add(gen)) {
                    bothGenerationsWiped.countDown()
                }
            },
        )

        assertTrue(controller.startReading())
        assertTrue(session1Attached.await(5, TimeUnit.SECONDS))

        // Rapid restart while session 1's release() is blocked: caller thread MUST NOT block!
        val restartStartMs = System.nanoTime()
        assertTrue(controller.restartReading())
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restartStartMs)
        assertTrue("restartReading() must not block caller thread (took ${elapsedMs}ms)", elapsedMs < 500L)

        // Deterministically verify session 1 is blocked inside release() AND session 2 has reached the capture gate
        // yet has NOT entered capture concurrently before allowRelease1 is released.
        assertTrue(session1Stopped.await(5, TimeUnit.SECONDS))
        assertTrue(enteringRelease1.await(5, TimeUnit.SECONDS))
        assertTrue(session2ReachedCaptureGate.await(5, TimeUnit.SECONDS))
        assertFalse("Session 2 started before session 1 released mic!", session2Started.get())
        assertEquals(1, maxConcurrentRecorders.get())

        // Allow session 1 to finish releasing -> session 2 now runs, reaches REVIEW, and both workers wipe PCM.
        allowRelease1.countDown()
        assertTrue(session2Done.await(5, TimeUnit.SECONDS))
        assertTrue("Timed out waiting for both generations to wipe PCM", bothGenerationsWiped.await(5, TimeUnit.SECONDS))
        backgroundFailure.get()?.let { throw AssertionError("Background thread assertion failed", it) }

        assertEquals(AsrCalibrationPhase.REVIEW, controller.state.value.phase)
        assertTrue(release1Done.get())
        assertTrue(session2Started.get())
        assertEquals(1, maxConcurrentRecorders.get())
        assertEquals(2, releasedHandles.get())
        assertEquals(1, controller.state.value.candidates.size)
        assertEquals("circlecle", controller.state.value.candidates.single().observedText)
        assertEquals("Expected exactly 2 wipe callbacks", 2, wipedResults.size)
        assertEquals("Expected 2 distinct generations wiped", 2, wipedGenerationIds.size)
        assertTrue("Expected all wiped PCM buffers to be all-zero", wipedResults.all { it.second })
    }

    @Test
    fun lateStaleThreadAttachOrDetachCannotClobberNewerRecorder() {
        val dir = tempFolder.newFolder("vocab-cal-stale-cleanup")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val staleSessionRef = AtomicReference<CalibrationCaptureSession>()
        val handle1Ref = AtomicReference<CalibrationAudioHandle>()
        val handle2Stopped = AtomicBoolean(false)
        val session1Captured = CountDownLatch(1)
        val session2Attached = CountDownLatch(1)
        val session2StopLatch = CountDownLatch(1)
        val backgroundFailure = AtomicReference<Throwable?>(null)
        val callNum = AtomicInteger(0)

        val controller = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = AsrCalibrationPresets.databaseSql.referenceText
                    override fun close() = Unit
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
            startAudioCapture = { session ->
                try {
                    val run = callNum.incrementAndGet()
                    if (run == 1) {
                        staleSessionRef.set(session)
                        val h1 = object : CalibrationAudioHandle {
                            override fun stop() = Unit
                            override fun release() = Unit
                        }
                        handle1Ref.set(h1)
                        assertTrue(session.tryAttach(h1))
                        session.detach(h1)
                        session1Captured.countDown()
                        Result.success(0)
                    } else {
                        val h2 = object : CalibrationAudioHandle {
                            override fun stop() {
                                handle2Stopped.set(true)
                                session2StopLatch.countDown()
                            }
                            override fun release() = Unit
                        }
                        assertTrue(session.tryAttach(h2))
                        session2Attached.countDown()
                        assertTrue(awaitStopOrInterrupt(session2StopLatch, 5_000L))
                        session.detach(h2)
                        Result.success(0)
                    }
                } catch (t: Throwable) {
                    backgroundFailure.compareAndSet(null, t)
                    throw t
                }
            },
        )

        // Run session 1 then cancel & start session 2
        assertTrue(controller.startReading())
        assertTrue(session1Captured.await(5, TimeUnit.SECONDS))
        assertTrue(controller.restartReading())
        assertTrue(session2Attached.await(5, TimeUnit.SECONDS))

        val activeGen2 = controller.currentActiveCaptureGenerationForTest()
        assertNotNull(activeGen2)
        val staleSession = staleSessionRef.get()!!
        val staleHandle = object : CalibrationAudioHandle {
            override fun stop() = Unit
            override fun release() = Unit
        }

        // Late stale thread attempts to attach a new handle OR detach old handle -> MUST NOT clobber gen 2!
        assertFalse(staleSession.tryAttach(staleHandle))
        staleSession.detach(handle1Ref.get()!!)
        assertEquals(activeGen2, controller.currentActiveCaptureGenerationForTest())

        // finishAndAnalyze() must still stop handle2 cleanly!
        controller.finishAndAnalyze()
        assertTrue(session2StopLatch.await(5, TimeUnit.SECONDS))
        backgroundFailure.get()?.let { throw AssertionError("Background thread assertion failed", it) }
        assertTrue("Active session 2 handle must still receive stop()", handle2Stopped.get())
    }

    @Test
    fun restartReadingPreservesConflictModelAndPermissionChecks() {
        val dir = tempFolder.newFolder("vocab-cal-restart-checks")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val conflict = AtomicBoolean(false)
        val modelReady = AtomicBoolean(true)
        val micPerm = AtomicBoolean(true)
        val stopCapture = CountDownLatch(1)

        val controller = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { modelReady.get() },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = AsrCalibrationPresets.databaseSql.referenceText
                    override fun close() = Unit
                }
            },
            hasMicPermission = { micPerm.get() },
            isCaptureConflictActive = { conflict.get() },
            startAudioCapture = { session ->
                val handle = object : CalibrationAudioHandle {
                    override fun stop() = stopCapture.countDown()
                    override fun release() = Unit
                }
                if (session.tryAttach(handle)) {
                    stopCapture.await(5, TimeUnit.SECONDS)
                    session.detach(handle)
                }
                Result.success(0)
            },
        )

        // Move to REVIEW first
        assertNotNull(controller.runCalibrationOnSamples(voicedPcmSamples()))
        assertEquals(AsrCalibrationPhase.REVIEW, controller.state.value.phase)

        // Conflict blocks one-tap restart
        conflict.set(true)
        assertFalse(controller.restartReading())
        assertEquals(AsrCalibrationErrorKind.CAPTURE_CONFLICT, controller.state.value.errorKind)
        conflict.set(false)

        // Missing model blocks one-tap restart
        modelReady.set(false)
        assertFalse(controller.restartReading())
        assertEquals(AsrCalibrationErrorKind.NO_LOCAL_MODEL, controller.state.value.errorKind)
        modelReady.set(true)

        // Missing permission blocks one-tap restart
        micPerm.set(false)
        assertFalse(controller.restartReading())
        assertEquals(AsrCalibrationErrorKind.NO_MIC_PERMISSION, controller.state.value.errorKind)
        micPerm.set(true)

        // When all checks pass, one-tap restartReading() transitions directly to RECORDING
        assertTrue(controller.restartReading())
        assertEquals(AsrCalibrationPhase.RECORDING, controller.state.value.phase)
        controller.cancel()
    }
}
