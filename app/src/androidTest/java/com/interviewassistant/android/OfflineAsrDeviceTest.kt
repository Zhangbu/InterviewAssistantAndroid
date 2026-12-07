package com.interviewassistant.android

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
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

    @Test fun isolatedCaptureContinuesAfterActivityRecreationAndExplicitPauseStaysPaused() {
        assumeTrue("Use the isolated lifecycle test host", context.packageName.endsWith(".lifecycletest"))
        val provider = ProviderProfile("fixture", "Loopback fixture", "https://127.0.0.1:1/v1", "fixture",
            listOf("fixture"), "fixture")
        val session = context.interviewSession
        val sample = readPcm("sensevoice-en.wav")
        val captureIntent = Intent(context, PlaybackCaptureService::class.java)

        ServerSocket(18764, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                try {
                    awaitCondition("bundled model did not install") { OfflineAsrModelStore.get(context).state.value.installed }
                    scenario.onActivity { activity ->
                        assertTrue(session.saveCredentials(Credentials(providers = listOf(provider),
                            activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = provider.id,
                            speechProviderId = LOCAL_ASR_ID, offlineAsrLanguage = "en")))
                        session.loadSample()
                        activity.startForegroundService(Intent(captureIntent).setAction(PlaybackCaptureService.ACTION_BRIDGE))
                    }
                    server.accept().use { bridge ->
                        val pcm = bridge.getOutputStream()
                        pcm.write(ByteArray(19_200))
                        awaitCondition("capture did not receive PCM") { PlaybackCaptureService.state.value.hasFramesFrom("BRIDGE") }
                        scenario.onActivity { activity ->
                            activity.startService(Intent(captureIntent).setAction(PlaybackCaptureService.ACTION_TRANSCRIBE)
                                .putExtra(PlaybackCaptureService.EXTRA_SOURCE, "BRIDGE")
                                .putExtra(PlaybackCaptureService.EXTRA_START_REPLY,
                                    android.os.ResultReceiver(android.os.Handler(android.os.Looper.getMainLooper()))))
                        }
                        awaitCondition("assist did not start") { session.state.value.autoAssist }
                        assertFinalizes(pcm, sample)

                        scenario.moveToState(Lifecycle.State.CREATED)
                        assertFinalizes(pcm, sample)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        scenario.recreate()
                        scenario.onActivity { assertTrue(it.interviewSession === session) }
                        assertTrue(session.state.value.autoAssist)
                        assertTrue(TranscriptStore.state.value.active)
                        assertFinalizes(pcm, sample)

                        if (InstrumentationRegistry.getArguments().getString("switchTencent") == "true") {
                            val meeting = checkNotNull(context.packageManager.getLaunchIntentForPackage("com.tencent.wemeet.app")?.component)
                            repeat(3) {
                                launchComponent(meeting.flattenToString())
                                awaitCondition("assistant did not background for Tencent Meeting") {
                                    scenario.state == Lifecycle.State.CREATED
                                }
                                assertFinalizes(pcm, sample)
                                launchComponent("${context.packageName}/${MainActivity::class.java.name}")
                                awaitCondition("assistant did not return from Tencent Meeting") {
                                    scenario.state == Lifecycle.State.RESUMED
                                }
                            }
                            assertFinalizes(pcm, sample)
                        }

                        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                        awaitCondition("assistant did not rotate to landscape") {
                            context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        }
                        assertFinalizes(pcm, sample)
                        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                        awaitCondition("assistant did not rotate back to portrait") {
                            context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                        }
                        assertFinalizes(pcm, sample)

                        scenario.onActivity { activity ->
                            activity.startService(Intent(captureIntent).setAction(PlaybackCaptureService.ACTION_PAUSE_TRANSCRIPTION))
                        }
                        awaitCondition("explicit pause did not stop transcription") {
                            !TranscriptStore.state.value.active && !session.state.value.autoAssist
                        }
                        val before = TranscriptStore.state.value.finalizedCount
                        val frames = PlaybackCaptureService.state.value.frames
                        scenario.recreate()
                        writeBridgeUtterance(pcm, sample)
                        awaitCondition("capture should still receive PCM after pause") {
                            PlaybackCaptureService.state.value.frames >= frames + sample.size + 16_000
                        }
                        assertFalse(TranscriptStore.state.value.active)
                        assertFalse(session.state.value.autoAssist)
                        assertEquals(before, TranscriptStore.state.value.finalizedCount)
                    }
                } finally {
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    scenario.onActivity {
                        it.startService(Intent(captureIntent).setAction(PlaybackCaptureService.ACTION_STOP))
                    }
                }
            }
        }
    }

    private fun launchComponent(component: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val output = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("am start -W -n $component"))
            .bufferedReader().use { it.readText() }
        assertTrue("Unable to start $component", output.contains("Status: ok") || output.contains("intent has been delivered"))
    }

    private fun assertFinalizes(pcm: OutputStream, sample: ShortArray) {
        val before = TranscriptStore.state.value.finalizedCount
        writeBridgeUtterance(pcm, sample)
        awaitCondition("capture did not produce another final transcript") {
            TranscriptStore.state.value.finalizedCount > before
        }
    }

    private fun writeBridgeUtterance(pcm: OutputStream, sample: ShortArray) {
        val frames = ((sample.size + 19_200 + 1_599) / 1_600) * 1_600
        val stereo = ByteBuffer.allocate(frames * 12).order(ByteOrder.LITTLE_ENDIAN)
        sample.forEach { value -> repeat(6) { stereo.putShort(value) } }
        pcm.write(stereo.array())
        pcm.flush()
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
