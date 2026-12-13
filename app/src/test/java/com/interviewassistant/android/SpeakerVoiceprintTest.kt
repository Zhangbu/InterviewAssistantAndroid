package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class SpeakerVoiceprintTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * Synthesizes a realistic harmonic voice waveform with distinct fundamental frequency (F0)
     * and formant resonance peaks so MFCC + spectral + pitch features reflect real speaker timbre.
     */
    private fun synthesizeSpeakerPcm(
        durationSeconds: Double,
        f0Hz: Double,
        formantsHz: DoubleArray,
        amplitude: Double = 9000.0,
    ): ShortArray {
        val sampleRate = SpeakerVoiceprintEngine.SAMPLE_RATE
        val totalSamples = (sampleRate * durationSeconds).toInt()
        val samples = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            // Mild natural prosody pitch modulation (+/- 3%)
            val instF0 = f0Hz * (1.0 + 0.03 * sin(2.0 * PI * 1.4 * t))
            var value = 0.0
            for (h in 1..16) {
                val freq = instF0 * h
                if (freq >= sampleRate / 2.0 - 200.0) break
                // Spectral envelope shaped by vocal tract formants
                var gain = 1.0 / (h * 0.7)
                var formantBoost = 0.25
                for (formant in formantsHz) {
                    val dist = (freq - formant) / 260.0
                    formantBoost += exp(-dist * dist)
                }
                value += gain * formantBoost * sin(2.0 * PI * freq * t)
            }
            samples[i] = (value * amplitude * 0.35).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return samples
    }

    private fun shortsToPcmBytes(samples: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        return buf.array()
    }

    @Test
    fun enrollsLocalNumericProfileAndDistinguishesSelfFromOtherAndUncertain() {
        val selfEnroll = synthesizeSpeakerPcm(
            durationSeconds = 2.6,
            f0Hz = 118.0,
            formantsHz = doubleArrayOf(520.0, 1450.0, 2550.0),
        )
        val selfTest = synthesizeSpeakerPcm(
            durationSeconds = 1.2,
            f0Hz = 121.0,
            formantsHz = doubleArrayOf(540.0, 1480.0, 2520.0),
            amplitude = 7500.0,
        )
        val otherSpeaker = synthesizeSpeakerPcm(
            durationSeconds = 1.2,
            f0Hz = 235.0,
            formantsHz = doubleArrayOf(820.0, 2250.0, 3400.0),
            amplitude = 8500.0,
        )
        val tooShort = synthesizeSpeakerPcm(
            durationSeconds = 0.2,
            f0Hz = 118.0,
            formantsHz = doubleArrayOf(520.0, 1450.0, 2550.0),
        )

        val profile = SpeakerVoiceprintEngine.enrollFromPcm(selfEnroll, nowEpochMs = 1_700_000_000_000L).getOrThrow()
        assertEquals(SpeakerVoiceprintEngine.FEATURE_DIM, profile.featureMean.size)
        assertTrue(profile.voicedMillis >= SpeakerVoiceprintEngine.MIN_ENROLL_VOICED_MS)

        val selfResult = SpeakerVoiceprintEngine.verify(shortsToPcmBytes(selfTest), profile)
        assertEquals("Expected SELF, got $selfResult", SpeakerIdentity.SELF, selfResult.identity)

        val otherResult = SpeakerVoiceprintEngine.verify(shortsToPcmBytes(otherSpeaker), profile)
        assertEquals("Expected OTHER, got $otherResult", SpeakerIdentity.OTHER, otherResult.identity)

        val shortResult = SpeakerVoiceprintEngine.verify(shortsToPcmBytes(tooShort), profile)
        assertEquals(SpeakerIdentity.UNCERTAIN, shortResult.identity)

        val silenceResult = SpeakerVoiceprintEngine.verify(ByteArray(32_000), profile)
        assertEquals(SpeakerIdentity.UNCERTAIN, silenceResult.identity)
    }

    @Test
    fun storePersistsOnlyNumericJsonWithoutRawAudioAndClearsCompletely() {
        assertEquals(false, VoiceprintUiState().skipSelfSpeech)
        val dir = tempFolder.newFolder("voiceprint")
        val store = VoiceprintStore(dir)
        var skipSelf = false
        val controller = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            nowProvider = { 1_700_000_000_000L },
        )

        assertFalse(controller.isEnrolled())
        val enrollAudio = synthesizeSpeakerPcm(2.4, 125.0, doubleArrayOf(500.0, 1400.0, 2500.0))
        assertTrue(controller.enrollFromSamples(enrollAudio).isSuccess)
        assertTrue(controller.isEnrolled())
        // Default is OFF (label-only) until user explicitly opts in
        assertFalse(controller.shouldSkipSelfSpeech())
        controller.setSkipSelfSpeech(true)
        assertTrue(controller.shouldSkipSelfSpeech())

        // Verify ONLY profile_v1.json exists (zero WAV/PCM files persisted)
        val files = dir.listFiles().orEmpty()
        assertEquals(listOf(VoiceprintStore.PROFILE_FILE), files.map { it.name })
        assertTrue(File(dir, VoiceprintStore.PROFILE_FILE).length() < 8_192)
        assertNotNull(store.load())

        controller.clearVoiceprint()
        assertFalse(controller.isEnrolled())
        assertFalse(controller.shouldSkipSelfSpeech())
        assertNull(store.load())
    }

    @Test
    fun questionQueueSkipsConfirmedSelfSpeechAndNeverDropsUncertainOrOtherSpeech() {
        val queue = QuestionQueue()
        val finals = listOf(
            "我先介绍一下我在订单系统的架构。",
            "Redis 缓存穿透怎么解决？",
            "MySQL 事务隔离级别有哪些？",
            "为什么选择 Redis？",
        )
        val speakers = listOf(
            SpeakerIdentity.SELF,
            SpeakerIdentity.SELF,       // Candidate echoing or asking rhetorically -> skipped when filter enabled
            SpeakerIdentity.UNCERTAIN,  // Uncertain MUST NEVER drop the question!
            SpeakerIdentity.OTHER,      // Interviewer -> answered normally
        )
        val classifications = queue.collectCorrected(
            finals = finals,
            count = 4,
            contextHints = "Redis MySQL",
            speakers = speakers,
            skipSelfSpeaker = true,
        )

        assertEquals(SpeechDecision.SELF_SPEAKER_SKIPPED, classifications[0].decision)
        assertEquals(SpeechDecision.SELF_SPEAKER_SKIPPED, classifications[1].decision)
        assertEquals(SpeechDecision.QUESTION, classifications[2].decision)
        assertEquals(SpeechDecision.QUESTION, classifications[3].decision)

        assertEquals("MySQL 事务隔离级别有哪些？", queue.next())
        assertEquals("为什么选择 Redis？", queue.next())
        assertNull(queue.next())

        // Mixed multi-segment speaker decision degrades conservatively to UNCERTAIN
        assertEquals(SpeakerIdentity.UNCERTAIN, mergeSpeakerIdentity(SpeakerIdentity.SELF, SpeakerIdentity.OTHER))
        assertEquals(SpeakerIdentity.SELF, mergeSpeakerIdentity(SpeakerIdentity.SELF, SpeakerIdentity.SELF))
        assertEquals(SpeakerIdentity.OTHER, mergeSpeakerIdentity(SpeakerIdentity.UNCERTAIN, SpeakerIdentity.OTHER))

        // Local manual recovery path: misclassified SELF question is never auto-sent, yet recoverable on one tap
        val skippedCandidate = queue.latestSkippedSelfCandidate()
        assertNotNull(skippedCandidate)
        assertEquals("Redis 缓存穿透怎么解决？", skippedCandidate!!.correctedText)
        assertEquals(2L, skippedCandidate.finalIndex)

        // Confirming explicitly enqueues it as a manual submission
        val recovered = queue.confirmSkippedSelfCandidate(skippedCandidate.finalIndex)
        assertNotNull(recovered)
        assertNull(queue.latestSkippedSelfCandidate())
        assertEquals("Redis 缓存穿透怎么解决？", queue.next())

        // Dismissing removes candidate without sending anything
        queue.collectCorrected(
            finals = listOf("如何排查内存泄漏？"),
            count = 5,
            contextHints = "JVM",
            speakers = listOf(SpeakerIdentity.SELF),
            skipSelfSpeaker = true,
        )
        val dismissed = queue.latestSkippedSelfCandidate()
        assertNotNull(dismissed)
        assertEquals(0, queue.size)
        queue.dismissSkippedSelfCandidate(dismissed!!.finalIndex)
        assertNull(queue.latestSkippedSelfCandidate())
        assertEquals(0, queue.size)
    }

    @Test
    fun clearVoiceprintDuringInFlightEnrollmentPreventsStaleMemoryAndDiskWriteBack() {
        val dir = tempFolder.newFolder("voiceprint-race")
        val store = VoiceprintStore(dir)
        var skipSelf = false
        val controller = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            nowProvider = { 1_700_000_000_000L },
        )
        val enrollAudio = synthesizeSpeakerPcm(2.4, 122.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        val reachedBeforeCommit = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val enrollResult = AtomicReference<Result<VoiceprintProfile>>()

        val worker = Thread {
            enrollResult.set(
                controller.enrollFromSamples(enrollAudio) {
                    reachedBeforeCommit.countDown()
                    assertTrue(allowCommit.await(5, TimeUnit.SECONDS))
                },
            )
        }
        worker.start()
        assertTrue(reachedBeforeCommit.await(5, TimeUnit.SECONDS))

        // Clear runs while enrollment already extracted features and is about to commit
        controller.clearVoiceprint()
        allowCommit.countDown()
        worker.join(5_000)

        assertTrue(enrollResult.get().isFailure)
        assertFalse(controller.isEnrolled())
        assertFalse(controller.state.value.enrolled)
        assertNull(store.load())
        assertFalse(File(dir, VoiceprintStore.PROFILE_FILE).exists())
    }

    @Test
    fun retainsFourOrMoreSkippedSelfCandidatesWithoutEvictionAndClearsOnSessionEnd() {
        val queue = QuestionQueue()
        val questions = listOf(
            "Redis 缓存穿透怎么解决？",
            "MySQL 事务隔离级别有哪些？",
            "Kafka 如何保证消息不丢失？",
            "JVM 垃圾回收器有哪些？",
            "HTTPS 握手流程是怎么样的？",
        )
        val classifications = queue.collectCorrected(
            finals = questions,
            count = questions.size.toLong(),
            contextHints = "Redis MySQL Kafka JVM HTTPS",
            speakers = List(questions.size) { SpeakerIdentity.SELF },
            skipSelfSpeaker = true,
        )

        assertTrue(classifications.all { it.decision == SpeechDecision.SELF_SPEAKER_SKIPPED })
        assertEquals(0, queue.size) // Zero auto-send for SELF-matched speech
        val retained = queue.skippedSelfCandidates()
        assertEquals(5, retained.size)
        // Item #1 must NOT be silently evicted when items #4 and #5 arrive
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), retained.map { it.finalIndex })
        assertEquals("Redis 缓存穿透怎么解决？", retained.first().correctedText)
        assertEquals(0, queue.skippedSelfOverflowCount())

        // Recovering item #1 explicitly only submits item #1 and keeps items #2..#5 intact
        val confirmedFirst = queue.confirmSkippedSelfCandidate(1L)
        assertNotNull(confirmedFirst)
        assertEquals("Redis 缓存穿透怎么解决？", queue.next())
        assertNull(queue.next())
        assertEquals(listOf(2L, 3L, 4L, 5L), queue.skippedSelfCandidates().map { it.finalIndex })

        // Dismissing item #3 removes only item #3 without enqueuing anything
        queue.dismissSkippedSelfCandidate(3L)
        assertEquals(0, queue.size)
        assertEquals(listOf(2L, 4L, 5L), queue.skippedSelfCandidates().map { it.finalIndex })

        // Dismiss all clears local memory list without sending anything
        queue.dismissAllSkippedSelfCandidates()
        assertTrue(queue.skippedSelfCandidates().isEmpty())
        assertEquals(0, queue.size)

        // Session end (baseline / clear) wipes all memory-only candidates
        queue.collectCorrected(
            finals = questions.take(4),
            count = 9L,
            contextHints = "Redis MySQL Kafka JVM",
            speakers = List(4) { SpeakerIdentity.SELF },
            skipSelfSpeaker = true,
        )
        assertEquals(4, queue.skippedSelfCandidates().size)
        queue.baseline(9L)
        assertTrue(queue.skippedSelfCandidates().isEmpty())
        assertEquals(0, queue.skippedSelfOverflowCount())
    }

    @Test
    fun fullCapacityDoesNotSilentlyEvictExistingSkippedSelfCandidatesAndTracksOverflow() {
        val queue = QuestionQueue(maxSkippedSelfCandidates = 4)
        val questions = listOf(
            "Redis 缓存穿透怎么解决？",
            "MySQL 事务隔离级别有哪些？",
            "Kafka 如何保证消息不丢失？",
            "JVM 垃圾回收器有哪些？",
            "HTTPS 握手流程是怎么样的？",
            "分布式锁有哪些实现方案？",
        )
        queue.collectCorrected(
            finals = questions,
            count = 6L,
            contextHints = "Redis MySQL Kafka JVM HTTPS",
            speakers = List(6) { SpeakerIdentity.SELF },
            skipSelfSpeaker = true,
        )

        // First 4 unconfirmed items MUST stay intact; overflow is tracked explicitly instead of evicting #1
        assertEquals(0, queue.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), queue.skippedSelfCandidates().map { it.finalIndex })
        assertEquals(2, queue.skippedSelfOverflowCount())

        // Dismissing one item frees one slot for a newly arriving candidate
        queue.dismissSkippedSelfCandidate(2L)
        assertEquals(listOf(1L, 3L, 4L), queue.skippedSelfCandidates().map { it.finalIndex })

        queue.collectCorrected(
            finals = listOf("如何排查内存泄漏？"),
            count = 7L,
            contextHints = "JVM",
            speakers = listOf(SpeakerIdentity.SELF),
            skipSelfSpeaker = true,
        )
        assertEquals(listOf(1L, 3L, 4L, 7L), queue.skippedSelfCandidates().map { it.finalIndex })
        assertEquals(0, queue.size)

        // Clearing remaining items individually resets overflow counter once empty
        listOf(1L, 3L, 4L, 7L).forEach { queue.dismissSkippedSelfCandidate(it) }
        assertTrue(queue.skippedSelfCandidates().isEmpty())
        assertEquals(0, queue.skippedSelfOverflowCount())
    }

    @Test
    fun concurrentSkippedSelfArrivalConfirmAndDismissPreservesInvariants() {
        val queue = QuestionQueue(maxSkippedSelfCandidates = 16)
        val errorRef = AtomicReference<Throwable?>(null)
        val done = AtomicBoolean(false)
        val startLatch = CountDownLatch(1)

        val producer = Thread {
            try {
                assertTrue(startLatch.await(5, TimeUnit.SECONDS))
                for (i in 1..40) {
                    val q = "高并发场景下第 $i 个 Redis 缓存问题怎么排查？"
                    queue.collectCorrected(
                        finals = listOf(q),
                        count = i.toLong(),
                        contextHints = "Redis",
                        speakers = listOf(SpeakerIdentity.SELF),
                        skipSelfSpeaker = true,
                    )
                }
            } catch (t: Throwable) {
                errorRef.compareAndSet(null, t)
            } finally {
                done.set(true)
            }
        }

        val consumer = Thread {
            try {
                assertTrue(startLatch.await(5, TimeUnit.SECONDS))
                var step = 0
                while (!done.get() || queue.skippedSelfCandidates().isNotEmpty()) {
                    val snapshot = queue.skippedSelfCandidates()
                    assertTrue(snapshot.size <= 16)
                    assertEquals(snapshot.size, snapshot.map { it.finalIndex }.toSet().size)
                    val first = snapshot.firstOrNull()
                    if (first != null) {
                        if (step % 2 == 0) {
                            queue.dismissSkippedSelfCandidate(first.finalIndex)
                        } else {
                            queue.confirmSkippedSelfCandidate(first.finalIndex)
                            queue.next()
                        }
                        step++
                    } else {
                        Thread.yield()
                    }
                }
            } catch (t: Throwable) {
                errorRef.compareAndSet(null, t)
            }
        }

        producer.start()
        consumer.start()
        startLatch.countDown()
        producer.join(5_000)
        consumer.join(5_000)

        assertNull("Unexpected concurrency error: ${errorRef.get()}", errorRef.get())
        assertTrue(queue.skippedSelfCandidates().isEmpty())
        assertEquals(0, queue.skippedSelfOverflowCount())
    }

    @Test
    fun clearFailureNotifiesUserDisablesImmediatelyBlocksRestartReloadAndSupportsRetry() {
        val dir = tempFolder.newFolder("voiceprint-clear-failure")
        val allowDelete = AtomicBoolean(false)
        val store = VoiceprintStore(dir, deleteFile = { file ->
            if (allowDelete.get()) file.delete() else false
        })
        var skipSelf = true
        var pendingDelete = false
        val selfAudio = synthesizeSpeakerPcm(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        val selfProbe = synthesizeSpeakerPcm(1.2, 122.0, doubleArrayOf(535.0, 1470.0, 2530.0))

        val controller = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
            nowProvider = { 1_700_000_000_000L },
        )
        assertTrue(controller.enrollFromSamples(selfAudio).isSuccess)
        assertTrue(controller.isEnrolled())
        assertTrue(controller.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.SELF, controller.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // Attempt deletion while disk refuses to delete
        val clearedFirstTry = controller.clearVoiceprint()
        assertFalse(clearedFirstTry)
        assertFalse(controller.isEnrolled())
        assertTrue(controller.isPendingDelete())
        assertTrue(pendingDelete)
        assertTrue(controller.state.value.clearFailed)
        assertEquals(VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE, controller.state.value.noticeKind)
        assertNotNull(controller.state.value.errorMessage)
        assertFalse(controller.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.UNCERTAIN, controller.classifySegment(shortsToPcmBytes(selfProbe)).identity)
        assertTrue(store.hasProfileFile())

        // clearNotice must NOT suppress the pending-delete failure state
        controller.clearNotice()
        assertTrue(controller.isPendingDelete())
        assertTrue(controller.state.value.clearFailed)
        assertEquals(VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE, controller.state.value.noticeKind)

        // Simulate app restart while file still cannot be deleted: stale file MUST NOT be loaded!
        val restartedStillBlocked = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
        )
        assertFalse(restartedStillBlocked.isEnrolled())
        assertTrue(restartedStillBlocked.isPendingDelete())
        assertTrue(restartedStillBlocked.state.value.clearFailed)
        assertEquals(VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE, restartedStillBlocked.state.value.noticeKind)
        assertFalse(restartedStillBlocked.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.UNCERTAIN, restartedStillBlocked.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // Retry deletion once disk allows delete
        allowDelete.set(true)
        assertTrue(restartedStillBlocked.clearVoiceprint())
        assertFalse(restartedStillBlocked.isEnrolled())
        assertFalse(restartedStillBlocked.isPendingDelete())
        assertFalse(pendingDelete)
        assertFalse(restartedStillBlocked.state.value.clearFailed)
        assertEquals(VoiceprintNoticeKind.CLEARED_SUCCESS, restartedStillBlocked.state.value.noticeKind)
        assertFalse(store.hasProfileFile())

        // Re-enroll -> fail clear -> disk recovers before restart -> restart auto-cleans stale file
        assertTrue(restartedStillBlocked.enrollFromSamples(selfAudio).isSuccess)
        allowDelete.set(false)
        assertFalse(restartedStillBlocked.clearVoiceprint())
        assertTrue(pendingDelete)
        assertTrue(store.hasProfileFile())

        allowDelete.set(true)
        val restartedAutoCleaned = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
        )
        assertFalse(restartedAutoCleaned.isEnrolled())
        assertFalse(restartedAutoCleaned.isPendingDelete())
        assertFalse(pendingDelete)
        assertFalse(restartedAutoCleaned.state.value.clearFailed)
        assertFalse(store.hasProfileFile())
    }

    @Test
    fun clearFailureRacingWithInFlightEnrollmentKeepsTombstoneAndBlocksResurrection() {
        val dir = tempFolder.newFolder("voiceprint-clear-fail-race")
        val allowDelete = AtomicBoolean(false)
        val store = VoiceprintStore(dir, deleteFile = { file ->
            if (allowDelete.get()) file.delete() else false
        })
        var skipSelf = true
        var pendingDelete = false
        val controller = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
        )
        val enrollAudio = synthesizeSpeakerPcm(2.4, 122.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        // Seed existing file on disk so clear() actually fails deletion
        assertTrue(controller.enrollFromSamples(enrollAudio).isSuccess)
        assertTrue(store.hasProfileFile())

        val reachedBeforeCommit = CountDownLatch(1)
        val allowCommit = CountDownLatch(1)
        val enrollResult = AtomicReference<Result<VoiceprintProfile>>()

        val worker = Thread {
            enrollResult.set(
                controller.enrollFromSamples(enrollAudio) {
                    reachedBeforeCommit.countDown()
                    assertTrue(allowCommit.await(5, TimeUnit.SECONDS))
                },
            )
        }
        worker.start()
        assertTrue(reachedBeforeCommit.await(5, TimeUnit.SECONDS))

        assertFalse(controller.clearVoiceprint())
        allowCommit.countDown()
        worker.join(5_000)

        assertTrue(enrollResult.get().isFailure)
        assertFalse(controller.isEnrolled())
        assertTrue(controller.isPendingDelete())
        assertTrue(pendingDelete)
        assertTrue(controller.state.value.clearFailed)

        // Restart still refuses to load stale profile
        val restarted = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
        )
        assertFalse(restarted.isEnrolled())
        assertTrue(restarted.isPendingDelete())
    }

    @Test
    fun dualFailureCommitAndDeleteStopsImmediatelyNeverReactivatesOnRestartAndSupportsRetryAndReEnroll() {
        val dir = tempFolder.newFolder("voiceprint-dual-failure")
        val allowDelete = AtomicBoolean(false)
        val allowPrefCommit = AtomicBoolean(false)
        val store = VoiceprintStore(dir, deleteFile = { file ->
            if (allowDelete.get()) file.delete() else false
        })
        var skipSelf = true
        var pendingDelete = false
        val selfAudio = synthesizeSpeakerPcm(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        val selfProbe = synthesizeSpeakerPcm(1.2, 122.0, doubleArrayOf(535.0, 1470.0, 2530.0))
        val otherAudio = synthesizeSpeakerPcm(2.4, 235.0, doubleArrayOf(820.0, 2250.0, 3400.0))
        val otherProbe = synthesizeSpeakerPcm(1.2, 238.0, doubleArrayOf(830.0, 2260.0, 3390.0))

        fun newController(): VoiceprintController = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { value ->
                if (allowPrefCommit.get()) {
                    pendingDelete = value
                    true
                } else {
                    false
                }
            },
            nowProvider = { 1_700_000_000_000L },
        )

        val controller = newController()
        assertTrue(controller.enrollFromSamples(selfAudio).isSuccess)
        assertTrue(controller.isEnrolled())
        assertTrue(controller.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.SELF, controller.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // DUAL FAILURE: both pending-delete pref commit AND file deletion fail
        assertFalse(controller.clearVoiceprint())
        assertFalse(pendingDelete) // Marker truly did NOT persist
        assertTrue(store.hasProfileFile()) // File truly was NOT deleted
        assertFalse(controller.isEnrolled()) // Stopped immediately
        assertFalse(controller.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.UNCERTAIN, controller.classifySegment(shortsToPcmBytes(selfProbe)).identity)
        assertTrue(controller.isPendingDelete())
        assertTrue(controller.state.value.clearFailed)
        assertTrue(controller.state.value.clearStatePersistFailed)
        assertEquals(VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE, controller.state.value.noticeKind)
        assertFalse(controller.confirmStoredVoiceprintForSession())

        // clearNotice must NOT hide dual failure
        controller.clearNotice()
        assertTrue(controller.state.value.clearFailed)
        assertTrue(controller.state.value.clearStatePersistFailed)

        // RESTART AFTER DUAL FAILURE: pendingDelete pref is false and old file is still on disk,
        // yet fail-closed startup MUST NOT silently activate the old voiceprint!
        val restartedAfterDualFailure = newController()
        assertFalse(restartedAfterDualFailure.isEnrolled())
        assertFalse(restartedAfterDualFailure.shouldSkipSelfSpeech())
        assertEquals(SpeakerIdentity.UNCERTAIN, restartedAfterDualFailure.classifySegment(shortsToPcmBytes(selfProbe)).identity)
        assertTrue(restartedAfterDualFailure.isAwaitingRestartConfirmation())
        assertTrue(restartedAfterDualFailure.state.value.awaitingRestartConfirmation)

        // Retry delete after restart while disk/pref still fail -> still disabled & reports dual failure
        assertFalse(restartedAfterDualFailure.clearVoiceprint())
        assertFalse(restartedAfterDualFailure.isEnrolled())
        assertFalse(restartedAfterDualFailure.isAwaitingRestartConfirmation())
        assertTrue(restartedAfterDualFailure.state.value.clearStatePersistFailed)

        // Retry delete succeeds once storage recovers
        allowDelete.set(true)
        allowPrefCommit.set(true)
        assertTrue(restartedAfterDualFailure.clearVoiceprint())
        assertFalse(store.hasProfileFile())
        assertFalse(restartedAfterDualFailure.isEnrolled())
        assertFalse(restartedAfterDualFailure.isPendingDelete())
        assertFalse(restartedAfterDualFailure.state.value.clearFailed)
        assertFalse(restartedAfterDualFailure.state.value.clearStatePersistFailed)
        assertEquals(VoiceprintNoticeKind.CLEARED_SUCCESS, restartedAfterDualFailure.state.value.noticeKind)

        // Re-enrollment after dual failure must NOT corrupt the newly enrolled profile
        assertTrue(restartedAfterDualFailure.enrollFromSamples(selfAudio).isSuccess)
        allowDelete.set(false)
        allowPrefCommit.set(false)
        assertFalse(restartedAfterDualFailure.clearVoiceprint())
        assertTrue(restartedAfterDualFailure.state.value.clearStatePersistFailed)
        assertTrue(restartedAfterDualFailure.enrollFromSamples(otherAudio).isSuccess)
        assertTrue(restartedAfterDualFailure.isEnrolled())
        assertFalse(restartedAfterDualFailure.isPendingDelete())
        assertFalse(restartedAfterDualFailure.state.value.clearFailed)
        assertEquals(SpeakerIdentity.SELF, restartedAfterDualFailure.classifySegment(shortsToPcmBytes(otherProbe)).identity)
        assertEquals(SpeakerIdentity.OTHER, restartedAfterDualFailure.classifySegment(shortsToPcmBytes(selfProbe)).identity)
    }

    @Test
    fun normalRestartKeepsStoredVoiceprintDisabledUntilExplicitConfirmationAndAllowsReEnroll() {
        val dir = tempFolder.newFolder("voiceprint-normal-restart")
        val store = VoiceprintStore(dir)
        var skipSelf = true
        var pendingDelete = false
        val selfAudio = synthesizeSpeakerPcm(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        val selfProbe = synthesizeSpeakerPcm(1.2, 122.0, doubleArrayOf(535.0, 1470.0, 2530.0))
        val otherAudio = synthesizeSpeakerPcm(2.4, 235.0, doubleArrayOf(820.0, 2250.0, 3400.0))
        val otherProbe = synthesizeSpeakerPcm(1.2, 238.0, doubleArrayOf(830.0, 2260.0, 3390.0))

        fun newController() = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { pendingDelete = it; true },
        )

        val firstSession = newController()
        assertTrue(firstSession.enrollFromSamples(selfAudio).isSuccess)
        assertTrue(firstSession.isEnrolled())
        assertEquals(SpeakerIdentity.SELF, firstSession.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // Normal restart: stored file stays disabled by default until user confirms
        val secondSession = newController()
        assertFalse(secondSession.isEnrolled())
        assertFalse(secondSession.shouldSkipSelfSpeech())
        assertTrue(secondSession.isAwaitingRestartConfirmation())
        assertEquals(SpeakerIdentity.UNCERTAIN, secondSession.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // Explicit 1-tap confirmation activates stored voiceprint for this session
        assertTrue(secondSession.confirmStoredVoiceprintForSession())
        assertTrue(secondSession.isEnrolled())
        assertFalse(secondSession.isAwaitingRestartConfirmation())
        assertTrue(secondSession.shouldSkipSelfSpeech())
        assertEquals(VoiceprintNoticeKind.SESSION_CONFIRMED, secondSession.state.value.noticeKind)
        assertEquals(SpeakerIdentity.SELF, secondSession.classifySegment(shortsToPcmBytes(selfProbe)).identity)

        // Another restart -> user chooses to re-enroll a different voice cleanly
        val thirdSession = newController()
        assertFalse(thirdSession.isEnrolled())
        assertTrue(thirdSession.isAwaitingRestartConfirmation())
        assertTrue(thirdSession.enrollFromSamples(otherAudio).isSuccess)
        assertTrue(thirdSession.isEnrolled())
        assertFalse(thirdSession.isAwaitingRestartConfirmation())
        assertEquals(SpeakerIdentity.SELF, thirdSession.classifySegment(shortsToPcmBytes(otherProbe)).identity)
    }

    @Test
    fun clearingPersistedMarkerFailureIsReportedHonestlyAndRetryable() {
        val dir = tempFolder.newFolder("voiceprint-marker-clear-fail")
        val store = VoiceprintStore(dir)
        var skipSelf = true
        var pendingDelete = false
        var failClearingMarker = false
        val selfAudio = synthesizeSpeakerPcm(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))

        val controller = VoiceprintController(
            store = store,
            readSkipSelfPref = { skipSelf },
            writeSkipSelfPref = { skipSelf = it },
            readPendingDeletePref = { pendingDelete },
            writePendingDeletePref = { value ->
                if (!value && failClearingMarker) {
                    false
                } else {
                    pendingDelete = value
                    true
                }
            },
        )
        assertTrue(controller.enrollFromSamples(selfAudio).isSuccess)

        // File deletes, tombstone=true persisted, but clearing tombstone=false fails -> reported honestly
        failClearingMarker = true
        assertFalse(controller.clearVoiceprint())
        assertFalse(store.hasProfileFile())
        assertTrue(pendingDelete)
        assertTrue(controller.isPendingDelete())
        assertTrue(controller.state.value.clearFailed)
        assertTrue(controller.state.value.clearStatePersistFailed)
        assertEquals(VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE, controller.state.value.noticeKind)

        // Re-enrolling while persisted tombstone cannot be cleared fails honestly instead of activating a doomed profile
        assertTrue(controller.enrollFromSamples(selfAudio).isFailure)
        assertFalse(controller.isEnrolled())
        assertTrue(controller.isPendingDelete())

        // Retry clear succeeds once pref commit recovers
        failClearingMarker = false
        assertTrue(controller.clearVoiceprint())
        assertFalse(pendingDelete)
        assertFalse(controller.isPendingDelete())
        assertFalse(controller.state.value.clearFailed)
        assertEquals(VoiceprintNoticeKind.CLEARED_SUCCESS, controller.state.value.noticeKind)
    }
}
