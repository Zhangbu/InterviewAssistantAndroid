package com.interviewassistant.android

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MockInterviewTtsTest {
    private class FakeEngine : MockInterviewTtsEngine {
        var ttsListener: MockInterviewTtsListener? = null
        var languageSupported = true
        var speakAccepted = true
        var throwOnSetLanguage = false
        var throwOnSpeak = false
        var stopCalls = 0
            private set
        var shutdownCalls = 0
            private set
        var lastLocale: Locale? = null
            private set
        val spoken = mutableListOf<Pair<String, String>>()

        override fun setListener(listener: MockInterviewTtsListener) {
            this.ttsListener = listener
        }
        override fun setLanguage(locale: Locale): Boolean {
            lastLocale = locale
            if (throwOnSetLanguage) throw IllegalStateException("language failed")
            return languageSupported
        }
        override fun speak(text: String, utteranceId: String): Boolean {
            if (throwOnSpeak) throw IllegalStateException("speak failed")
            spoken += text to utteranceId
            return speakAccepted
        }
        override fun stop() {
            stopCalls++
        }
        override fun shutdown() {
            shutdownCalls++
        }
    }

    private class Harness(
        synchronousInit: Boolean = false,
        val engine: FakeEngine = FakeEngine(),
        factoryThrows: Boolean = false,
        factoryReturnsNull: Boolean = false,
    ) {
        val queue = ArrayDeque<() -> Unit>()
        private var initCallback: ((Boolean) -> Unit)? = null
        val speaker = AndroidMockInterviewSpeaker(
            context = Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                if (factoryThrows) throw IllegalStateException("tts unavailable")
                if (factoryReturnsNull) return@MockInterviewTtsEngineFactory null
                if (synchronousInit) onInit(true) else initCallback = onInit
                engine
            },
            postToMain = { queue.addLast(it) },
        )

        fun init(success: Boolean) {
            initCallback!!(success)
            drain()
        }
        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().invoke()
        }
    }

    @Test
    fun pendingSpeakWaitsForAsyncInitThenDeliversOnDoneOnMainQueue() {
        val h = Harness()
        var done: Boolean? = null
        h.speaker.speak("Hello", MOCK_INTERVIEW_LANG_EN) { done = it }
        assertNull(done)
        assertTrue(h.engine.spoken.isEmpty())
        assertNull(h.engine.ttsListener)

        h.init(true)
        assertEquals(1, h.engine.spoken.size)
        assertEquals("Hello", h.engine.spoken.single().first)
        val utteranceId = h.engine.spoken.single().second
        assertTrue(utteranceId.startsWith("mock-1-"))
        assertEquals(Locale.US, h.engine.lastLocale)
        assertNotNull(h.engine.ttsListener)
        assertNull(done)

        h.engine.ttsListener!!.onDone(utteranceId)
        assertNull(done)
        h.drain()
        assertEquals(true, done)
    }

    @Test
    fun initFailureFailsPendingAndSubsequentSpeaksReportFalse() {
        val h = Harness()
        val results = mutableListOf<Boolean>()
        h.speaker.speak("Pending", MOCK_INTERVIEW_LANG_ZH) { results += it }
        h.init(false)
        assertEquals(listOf(false), results)
        assertTrue(h.engine.spoken.isEmpty())

        h.speaker.speak("Later", MOCK_INTERVIEW_LANG_ZH) { results += it }
        assertTrue(h.engine.spoken.isEmpty())
        h.drain()
        assertEquals(listOf(false, false), results)
    }

    @Test
    fun synchronousInitSuccessIsSupported() {
        val h = Harness(synchronousInit = true)
        var done: Boolean? = null
        h.speaker.speak("Hi", MOCK_INTERVIEW_LANG_EN) { done = it }
        assertEquals(1, h.engine.spoken.size)
        val utteranceId = h.engine.spoken.single().second
        assertNotNull(h.engine.ttsListener)
        h.engine.ttsListener!!.onDone(utteranceId)
        h.drain()
        assertEquals(true, done)
    }

    @Test
    fun activeOnStopReportsFailureForBothInterruptedFlagsAndIgnoresLateCallbacks() {
        listOf(true, false).forEach { interrupted ->
            val h = Harness(synchronousInit = true)
            val results = mutableListOf<Boolean>()
            h.speaker.speak("Active", MOCK_INTERVIEW_LANG_EN) { results += it }
            val utteranceId = h.engine.spoken.single().second
            val listener = h.engine.ttsListener!!

            listener.onStop(utteranceId, interrupted)
            h.drain()
            assertEquals(listOf(false), results)

            // Late callbacks for the stopped utterance are ignored; they cannot turn it into success.
            listener.onDone(utteranceId)
            listener.onError(utteranceId, -5)
            listener.onStop(utteranceId, interrupted)
            h.drain()
            assertEquals(listOf(false), results)

            // A new utterance still works normally after the stopped one.
            h.speaker.speak("Next", MOCK_INTERVIEW_LANG_EN) { results += it }
            val nextId = h.engine.spoken.last().second
            listener.onDone(nextId)
            h.drain()
            assertEquals(listOf(false, true), results)
        }
    }

    @Test
    fun stopInvalidatesActiveUtteranceAndLateCallbacksAreIgnored() {
        val h = Harness(synchronousInit = true)
        val results = mutableListOf<Pair<String, Boolean>>()
        h.speaker.speak("First", MOCK_INTERVIEW_LANG_EN) { results += "first" to it }
        val firstId = h.engine.spoken.single().second
        val listener = h.engine.ttsListener!!

        h.speaker.stop()
        assertEquals(1, h.engine.stopCalls)
        listener.onDone(firstId)
        listener.onError(firstId, -1)
        listener.onStop(firstId, true)
        h.drain()
        assertTrue(results.isEmpty())

        h.speaker.speak("Second", MOCK_INTERVIEW_LANG_EN) { results += "second" to it }
        val secondId = h.engine.spoken.last().second
        listener.onDone(firstId)
        listener.onError(firstId, -1)
        h.drain()
        assertTrue(results.isEmpty())
        listener.onDone(secondId)
        h.drain()
        assertEquals(listOf("second" to true), results)
    }

    @Test
    fun newSpeakSupersedesPreviousAndOldCallbacksCannotCompleteNewOne() {
        val h = Harness(synchronousInit = true)
        val results = mutableListOf<Pair<String, Boolean>>()
        h.speaker.speak("First", MOCK_INTERVIEW_LANG_EN) { results += "first" to it }
        val firstId = h.engine.spoken.single().second
        h.speaker.speak("Second", MOCK_INTERVIEW_LANG_EN) { results += "second" to it }
        val secondId = h.engine.spoken.last().second
        val listener = h.engine.ttsListener!!

        listener.onDone(firstId)
        listener.onStop(firstId, true)
        h.drain()
        assertTrue(results.isEmpty())
        listener.onDone(secondId)
        h.drain()
        assertEquals(listOf("second" to true), results)
        assertFalse(results.any { it.first == "first" })
    }

    @Test
    fun languageSpeakAndExceptionFailuresFallbackToFalse() {
        val h = Harness(synchronousInit = true)
        val results = mutableListOf<Boolean>()
        h.engine.languageSupported = false
        h.speaker.speak("a", MOCK_INTERVIEW_LANG_EN) { results += it }
        h.drain()
        assertEquals(listOf(false), results)

        h.engine.languageSupported = true
        h.engine.speakAccepted = false
        h.speaker.speak("b", MOCK_INTERVIEW_LANG_EN) { results += it }
        h.drain()
        assertEquals(listOf(false, false), results)

        h.engine.speakAccepted = true
        h.engine.throwOnSpeak = true
        h.speaker.speak("c", MOCK_INTERVIEW_LANG_EN) { results += it }
        h.drain()
        assertEquals(3, results.size)
        assertFalse(results.last())

        h.engine.throwOnSpeak = false
        h.engine.throwOnSetLanguage = true
        h.speaker.speak("d", MOCK_INTERVIEW_LANG_EN) { results += it }
        h.drain()
        assertEquals(4, results.size)
        assertFalse(results.last())

        h.engine.throwOnSetLanguage = false
        h.speaker.speak("e", MOCK_INTERVIEW_LANG_EN) { results += it }
        val utteranceId = h.engine.spoken.last().second
        h.engine.ttsListener!!.onError(utteranceId, -5)
        h.drain()
        assertEquals(5, results.size)
        assertFalse(results.last())
    }

    @Test
    fun engineFactoryFailureOrNullFallsBackToFalse() {
        listOf(Harness(factoryThrows = true), Harness(factoryReturnsNull = true)).forEach { h ->
            var done: Boolean? = null
            h.speaker.speak("Hello", MOCK_INTERVIEW_LANG_EN) { done = it }
            h.drain()
            assertEquals(false, done)
            assertTrue(h.engine.spoken.isEmpty())
        }
    }

    @Test
    fun shutdownStopsEngineIgnoresLateCallbackAndRejectsLaterSpeaks() {
        val h = Harness(synchronousInit = true)
        val results = mutableListOf<Boolean>()
        h.speaker.speak("First", MOCK_INTERVIEW_LANG_EN) { results += it }
        val utteranceId = h.engine.spoken.single().second
        val listener = h.engine.ttsListener!!

        h.speaker.shutdown()
        assertEquals(1, h.engine.stopCalls)
        assertEquals(1, h.engine.shutdownCalls)
        listener.onDone(utteranceId)
        h.drain()
        assertTrue(results.isEmpty())

        h.speaker.speak("After shutdown", MOCK_INTERVIEW_LANG_EN) { results += it }
        h.drain()
        assertEquals(listOf(false), results)
        assertEquals(1, h.engine.spoken.size)
    }

    @Test
    fun blankTextCompletesSuccessfullyWithoutCallingEngine() {
        val h = Harness(synchronousInit = true)
        var done: Boolean? = null
        h.speaker.speak("   ", MOCK_INTERVIEW_LANG_ZH) { done = it }
        assertNull(done)
        h.drain()
        assertEquals(true, done)
        assertTrue(h.engine.spoken.isEmpty())
    }
}
