package com.interviewassistant.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistCaptureReadinessTest {
    @Test fun silentOrdinaryMediaFramesDoNotSatisfyMeetingAudioReadiness() {
        val capture = CaptureState(running = true, frames = 1600, peak = 0, source = "MEDIA")

        assertNotNull(capture.assistAudioBlocker("BRIDGE"))
        assertTrue(capture.assistAudioStatus("BRIDGE").contains("手机会议收音服务未连接"))
        assertNotNull(capture.assistAudioBlocker("MEDIA"))
        assertTrue(capture.assistAudioStatus("MEDIA").contains("尚未检测到播放声音"))
        assertNull(capture.copy(signalDetected = true).assistAudioBlocker("MEDIA"))
    }

    @Test fun ordinaryMediaFramesAreShownAsDisconnectedFromMeetingBackend() {
        val capture = CaptureState(running = true, frames = 1600, peak = 0, source = "MEDIA")

        assertNotNull(capture.assistAudioBlocker("EMBEDDED_ADB"))
        assertTrue(capture.assistAudioStatus("EMBEDDED_ADB").contains("手机会议收音服务未连接"))
    }

    @Test fun meetingCaptureRequiresAudiblePcmInAdditionToFrames() {
        val connecting = CaptureState(running = true, source = "BRIDGE")
        val connected = connecting.copy(frames = 1600)
        val audible = connected.copy(signalDetected = true)

        assertNotNull(connecting.assistAudioBlocker("BRIDGE"))
        assertNotNull(connected.assistAudioBlocker("BRIDGE"))
        assertFalse(connected.hasAudibleSignalFrom("BRIDGE"))
        assertNull(audible.assistAudioBlocker("BRIDGE"))
        assertTrue(audible.hasAudibleSignalFrom("BRIDGE"))
        assertFalse(connected.copy(running = false).hasFramesFrom("BRIDGE"))
    }
}
