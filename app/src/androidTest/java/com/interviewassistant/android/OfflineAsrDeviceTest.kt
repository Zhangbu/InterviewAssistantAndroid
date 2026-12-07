package com.interviewassistant.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class OfflineAsrDeviceTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun recognizesOfflineEnglishPcmAndReleasesRecognizerAfterStop() {
        val result = recognize("sensevoice-en.wav", "en", "morning")
        assertTrue("recognized text was empty", result.text.isNotBlank())
        assertTrue("expected English word was absent: ${result.text}", result.text.contains("morning", ignoreCase = true))
        awaitWorkerReleased()
        android.util.Log.i(TAG, "language=en decodeMillis=${result.decodeMillis} chars=${result.text.length} workerReleased=true")
    }

    @Test fun recognizesOfflineChinesePcmAndReleasesRecognizerAfterStop() {
        val result = recognize("sensevoice-zh.wav", "zh", "你好")
        assertTrue("recognized text was empty", result.text.isNotBlank())
        assertTrue("expected Chinese phrase was absent: ${result.text}", result.text.contains("你好"))
        awaitWorkerReleased()
        android.util.Log.i(TAG, "language=zh decodeMillis=${result.decodeMillis} chars=${result.text.length} workerReleased=true")
    }

    @Test fun offlineSpeechQueueStopsAtItsBoundInsteadOfGrowingWithoutLimit() {
        val session = newSession("en")
        try {
            val sample = readPcm("sensevoice-en.wav")
            feedUtterance(session, sample)
            awaitCondition("native recognizer did not initialize") {
                TranscriptStore.state.value.status == "本地离线转写中，音频不会上传"
            }

            repeat(48) { feedUtterance(session, sample) }

            awaitCondition("offline queue did not report its 32 segment limit") {
                TranscriptStore.state.value.stage == AssistPipelineStage.ASR_ERROR
            }
            assertFalse(TranscriptStore.state.value.active)
            session.stop()
            awaitWorkerReleased()
            android.util.Log.i(TAG, "queueLimit=32 overflowObserved=true workerReleased=true")
        } finally {
            session.stop()
        }
    }

    private fun recognize(asset: String, language: String, expected: String): RecognitionResult {
        val session = newSession(language)
        val sample = readPcm(asset)
        val before = TranscriptStore.state.value.finalizedCount
        val startedAt = System.nanoTime()
        try {
            feedUtterance(session, sample)
            awaitCondition("$language transcription did not finalize") {
                TranscriptStore.state.value.finalizedCount > before
            }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            val text = TranscriptStore.state.value.finalized.last()
            assertTrue("recognized text did not contain '$expected': $text", text.contains(expected, ignoreCase = true))
            session.stop()
            awaitWorkerReleased()
            return RecognitionResult(text, elapsed)
        } finally {
            session.stop()
        }
    }

    private fun newSession(language: String): OfflineAsrTranscription {
        val directory = OfflineAsrModelStore.get(context).modelDirectory()
        return OfflineAsrTranscription(directory, language)
    }

    private fun feedUtterance(session: OfflineAsrTranscription, samples: ShortArray) {
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(320, samples.size - offset)
            session.sendAudio(samples.copyOfRange(offset, offset + count), count)
            offset += count
        }
        val silence = ShortArray(320)
        repeat(45) { session.sendAudio(silence, silence.size) }
    }

    private fun readPcm(asset: String): ShortArray {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use { it.readBytes() }
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val chunk = String(bytes, offset, 4, Charsets.US_ASCII)
            val length = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val dataStart = offset + 8
            require(length >= 0 && dataStart + length <= bytes.size) { "Invalid WAV chunk" }
            if (chunk == "data") {
                require(length % 2 == 0) { "PCM data must contain complete 16-bit samples" }
                val pcm = ByteBuffer.wrap(bytes, dataStart, length).slice().order(ByteOrder.LITTLE_ENDIAN)
                return ShortArray(length / 2) { pcm.short }
            }
            offset = dataStart + length + (length and 1)
        }
        error("WAV data chunk was not found")
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(message, condition())
    }

    private fun awaitWorkerReleased() {
        awaitCondition("offline ASR worker did not exit after stop") {
            Thread.getAllStackTraces().keys.none { it.name == "InterviewOfflineAsr" && it.isAlive }
        }
    }

    private fun assertWorkerReleased() {
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == "InterviewOfflineAsr" && it.isAlive })
    }

    private data class RecognitionResult(val text: String, val decodeMillis: Long)

    private companion object {
        const val TAG = "OfflineAsrDeviceTest"
    }
}
