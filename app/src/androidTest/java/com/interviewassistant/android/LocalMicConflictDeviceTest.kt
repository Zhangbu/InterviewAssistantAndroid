package com.interviewassistant.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AI-118 device verification: in-app AudioRecord sessions are excluded from microphone conflict
 * detection, unregistered microphone captures are attributed, and a meeting-style
 * VOICE_COMMUNICATION capture triggers the communication yield warning.
 *
 * Silent by design: only records into an internal buffer and never plays audio back.
 * Grant the permission before running, e.g.
 * `adb shell pm grant com.interviewassistant.android android.permission.RECORD_AUDIO`.
 */
@RunWith(AndroidJUnit4::class)
class LocalMicConflictDeviceTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun idleDeviceReportsNoMicrophoneConflict() {
        assumeMicTestPreconditions()
        try {
            AppAudioSessionRegistry.clearForTest()
            // A previous test's AudioRecord release can take ~100-300ms to propagate in AudioService.
            val snapshot = awaitConflict(timeoutMs = 3_000) { it.kind == MicConflictKind.NONE }
            assertEquals(
                "expected no microphone conflict on an idle device, got ${snapshot.diagnosticTag()}",
                MicConflictKind.NONE,
                snapshot.kind,
            )
        } finally {
            AppAudioSessionRegistry.clearForTest()
        }
    }

    @Test
    fun registeredInAppAudioRecordIsExcludedAndUnregisteredMicIsDetected() {
        assumeMicTestPreconditions()
        var record: AudioRecord? = null
        try {
            AppAudioSessionRegistry.clearForTest()
            val recorder = openRecording(MediaRecorder.AudioSource.MIC)
            record = recorder
            val sessionId = recorder.audioSessionId
            assertTrue("AudioRecord did not expose a valid session id", sessionId > 0)
            AppAudioSessionRegistry.register(sessionId)

            assertTrue(
                "AudioService did not list the active in-app recording within 2s",
                awaitActiveRecordingListed(sessionId, timeoutMs = 2_000),
            )
            val registered = LocalMicTriggerChannel.detectMicrophoneConflict(context)
            assertEquals(
                "registered in-app AudioRecord must be excluded, got ${registered.diagnosticTag()}",
                MicConflictKind.NONE,
                registered.kind,
            )

            AppAudioSessionRegistry.unregister(sessionId)
            val unregistered = LocalMicTriggerChannel.detectMicrophoneConflict(context)
            assertEquals(MicConflictKind.OTHER_ACTIVE_MIC, unregistered.kind)
            assertEquals(MediaRecorder.AudioSource.MIC, unregistered.audioSource)
            assertTrue(
                "unexpected diagnostic tag: ${unregistered.diagnosticTag()}",
                unregistered.diagnosticTag().startsWith("conflict_mic_src1_mode"),
            )
        } finally {
            releaseQuietly(record)
            AppAudioSessionRegistry.clearForTest()
        }
    }

    @Test
    fun unregisteredVoiceCommunicationRecordingTriggersCommunicationYield() {
        assumeMicTestPreconditions()
        var record: AudioRecord? = null
        try {
            AppAudioSessionRegistry.clearForTest()
            // Intentionally not registered: simulates another meeting app (e.g. Google Meet) capturing.
            val recorder = openRecording(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            record = recorder
            val conflict = awaitConflict(timeoutMs = 2_000) {
                it.kind == MicConflictKind.COMMUNICATION_MEETING
            }
            assertEquals(
                "expected COMMUNICATION_MEETING conflict, got ${conflict.diagnosticTag()}",
                MicConflictKind.COMMUNICATION_MEETING,
                conflict.kind,
            )
            assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, conflict.audioSource)
            assertTrue(
                "unexpected diagnostic tag: ${conflict.diagnosticTag()}",
                conflict.diagnosticTag().startsWith("conflict_comm_src7_mode"),
            )

            val warning = LocalMicTriggerChannel.readinessWarning(
                context = context,
                mode = SpokenTriggerMode.HYBRID,
                consent = true,
                modelInstalled = true,
                meetingMicrophoneConflict = true,
                appInForeground = true,
                conflictKind = conflict.kind,
            )
            assertNotNull("expected a readiness warning for communication conflict", warning)
            assertTrue(
                "readiness warning should mention call/meeting: $warning",
                warning.orEmpty().contains("通话或会议"),
            )
        } finally {
            releaseQuietly(record)
            AppAudioSessionRegistry.clearForTest()
        }
    }

    private fun assumeMicTestPreconditions() {
        assumeTrue(
            "Requires Android 10 (API 29) or newer",
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        )
        assumeTrue(
            "RECORD_AUDIO permission must be granted: adb shell pm grant " +
                "${context.packageName} android.permission.RECORD_AUDIO",
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    private fun openRecording(source: Int): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        assertTrue("AudioRecord min buffer size unavailable: $minBuffer", minBuffer > 0)
        val record = AudioRecord.Builder()
            .setAudioSource(source)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuffer * 2, SAMPLE_RATE * Short.SIZE_BYTES))
            .build()
        try {
            assertEquals(
                "AudioRecord for source $source failed to initialize",
                AudioRecord.STATE_INITIALIZED,
                record.state,
            )
            record.startRecording()
            assertEquals(
                "AudioRecord for source $source did not enter recording state",
                AudioRecord.RECORDSTATE_RECORDING,
                record.recordingState,
            )
        } catch (t: Throwable) {
            releaseQuietly(record)
            throw t
        }
        return record
    }

    private fun awaitConflict(
        timeoutMs: Long,
        condition: (MicConflictSnapshot) -> Boolean,
    ): MicConflictSnapshot {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var snapshot = LocalMicTriggerChannel.detectMicrophoneConflict(context)
        while (!condition(snapshot) && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(POLL_INTERVAL_MS)
            snapshot = LocalMicTriggerChannel.detectMicrophoneConflict(context)
        }
        return snapshot
    }

    private fun awaitActiveRecordingListed(sessionId: Int, timeoutMs: Long): Boolean {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val listed = runCatching {
                audioManager.activeRecordingConfigurations.any {
                    it.clientAudioSessionId == sessionId
                }
            }.getOrDefault(false)
            if (listed) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun releaseQuietly(record: AudioRecord?) {
        if (record == null) return
        runCatching { record.stop() }
        runCatching { record.release() }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val POLL_INTERVAL_MS = 50L
    }
}
