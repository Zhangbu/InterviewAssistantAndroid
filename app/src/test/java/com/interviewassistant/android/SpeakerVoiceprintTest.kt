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
}
