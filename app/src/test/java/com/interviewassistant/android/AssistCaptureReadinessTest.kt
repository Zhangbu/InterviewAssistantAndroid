package com.interviewassistant.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistCaptureReadinessTest {
    @Test fun ordinaryMediaFramesDoNotSatisfyTencentWorkflow() {
        val capture = CaptureState(running = true, frames = 1600, peak = 0, source = "MEDIA")

        assertNotNull(capture.assistAudioBlocker("BRIDGE"))
        assertTrue(capture.assistAudioStatus("BRIDGE").contains("桥接未连接"))
        assertNull(capture.assistAudioBlocker("MEDIA"))
        assertTrue(capture.assistAudioStatus("MEDIA").contains("尚未检测到声音"))
    }

    @Test fun ordinaryMediaFramesAreShownAsDisconnectedFromEmbeddedMeetingBackend() {
        val capture = CaptureState(running = true, frames = 1600, peak = 0, source = "MEDIA")

        assertNotNull(capture.assistAudioBlocker("EMBEDDED_ADB"))
        assertTrue(capture.assistAudioStatus("EMBEDDED_ADB").contains("内置无线 ADB 会议音频未连接"))
    }

    @Test fun bridgeRequiresFramesAndRunningServiceButAllowsSilence() {
        val connecting = CaptureState(running = true, source = "BRIDGE")
        val connected = connecting.copy(frames = 1600)

        assertNotNull(connecting.assistAudioBlocker("BRIDGE"))
        assertNull(connected.assistAudioBlocker("BRIDGE"))
        assertFalse(connected.copy(running = false).hasFramesFrom("BRIDGE"))
    }
}
