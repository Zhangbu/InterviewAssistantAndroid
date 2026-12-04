package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistStartupTest {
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
