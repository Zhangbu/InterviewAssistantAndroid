package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistStartupTest {
    @Test fun firstSilentPcmHandsOffToTranscriptionOnlyOnceForTheSelectedSource() {
        val startup = AssistStartup()
        val token = startup.begin()!!
        val connecting = CaptureState(running = true, source = "EMBEDDED_ADB")
        val silentPcm = connecting.copy(frames = 1600)

        assertFalse(startup.finishOnFirstPcm(token, connecting, "EMBEDDED_ADB"))
        assertFalse(startup.finishOnFirstPcm(token, silentPcm.copy(source = "MEDIA"), "EMBEDDED_ADB"))
        assertFalse(startup.finishOnFirstPcm(token, silentPcm.copy(running = false), "EMBEDDED_ADB"))
        assertTrue(startup.finishOnFirstPcm(token, silentPcm, "EMBEDDED_ADB"))
        assertNull(silentPcm.assistAudioBlocker("EMBEDDED_ADB"))

        val transcription = startup.begin()!!
        assertFalse(startup.finishOnFirstPcm(token, silentPcm, "EMBEDDED_ADB"))
        assertTrue(startup.finish(transcription))
    }

    @Test fun cancelledPhoneStartCannotHandOffLatePcmToTheNextAttempt() {
        val startup = AssistStartup()
        val first = startup.begin()!!
        startup.cancel()
        val second = startup.begin()!!
        val silentPcm = CaptureState(running = true, frames = 1600, source = "EMBEDDED_ADB")

        assertFalse(startup.finishOnFirstPcm(first, silentPcm, "EMBEDDED_ADB"))
        assertFalse(startup.finish(first))
        assertTrue(startup.isPending)
        assertTrue(startup.finishOnFirstPcm(second, silentPcm, "EMBEDDED_ADB"))
    }

    @Test fun quickDeepSeekAckActivatesOnceAndKeepsFirstNewQuestion() {
        val startup = AssistStartup()
        var activations = 0
        val queue = QuestionQueue().apply { baseline(0) }
        val token = startup.begin()!!

        assertTrue(startup.finish(token))
        activations++
        queue.collect(listOf("How would you scale this service?"), 1)
        assertFalse(startup.finish(token))

        assertEquals(1, activations)
        assertEquals("How would you scale this service?", queue.next())
    }

    @Test fun failedOrTimedOutStartCanBeRetried() {
        val startup = AssistStartup()
        val failed = startup.begin()!!
        assertTrue(startup.finish(failed))
        assertFalse(startup.isPending)

        val timedOut = startup.begin()!!
        assertTrue(startup.finish(timedOut))
        assertFalse(startup.finish(timedOut))
        assertFalse(startup.isPending)
        assertTrue(startup.begin() != null)
    }

    @Test fun stopInvalidatesLateCallbackAndAllowsOneLaterActivation() {
        val startup = AssistStartup()
        var activations = 0
        val stopped = startup.begin()!!
        startup.cancel()
        assertFalse(startup.finish(stopped))
        assertEquals(0, activations)

        val later = startup.begin()!!
        if (startup.finish(later)) activations++
        assertFalse(startup.finish(later))
        assertEquals(1, activations)
        assertNull(startup.finish(stopped).takeIf { it })
    }
}
