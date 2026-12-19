package com.interviewassistant.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

internal enum class MockInterviewTtsFailure {
    ENGINE_UNAVAILABLE,
    LANGUAGE_UNAVAILABLE,
    PLAYBACK_ERROR,
    INTERRUPTED,
}

internal data class MockInterviewTtsResult(
    val success: Boolean,
    val failure: MockInterviewTtsFailure? = null,
) {
    companion object {
        val Success = MockInterviewTtsResult(success = true)
        fun failure(reason: MockInterviewTtsFailure) = MockInterviewTtsResult(success = false, failure = reason)
    }
}

/** Thin speaker abstraction so the mock interview flow can be driven without Android TTS in tests. */
internal interface MockInterviewSpeaker {
    fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit)
    fun speakResult(text: String, languageTag: String, onDone: (MockInterviewTtsResult) -> Unit) {
        speak(text, languageTag) { success ->
            onDone(if (success) MockInterviewTtsResult.Success else MockInterviewTtsResult.failure(MockInterviewTtsFailure.PLAYBACK_ERROR))
        }
    }
    fun stop()
    fun shutdown()
}

/** Injectable boundary around the platform TextToSpeech engine for JVM callback-path tests. */
internal interface MockInterviewTtsEngine {
    fun setListener(listener: MockInterviewTtsListener)
    fun setLanguage(locale: Locale): Boolean
    fun speak(text: String, utteranceId: String): Boolean
    fun stop()
    fun shutdown()
}

internal interface MockInterviewTtsListener {
    fun onStart(utteranceId: String?)
    fun onDone(utteranceId: String?)
    fun onError(utteranceId: String?, errorCode: Int)
    fun onStop(utteranceId: String?, interrupted: Boolean)
}

internal fun interface MockInterviewTtsEngineFactory {
    fun create(onInit: (Boolean) -> Unit): MockInterviewTtsEngine?
}

private class AndroidMockInterviewTtsEngine(
    context: Context,
    onInit: (Boolean) -> Unit,
) : MockInterviewTtsEngine {
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            onInit(status == TextToSpeech.SUCCESS)
        }
    }

    override fun setListener(listener: MockInterviewTtsListener) {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                listener.onStart(utteranceId)
            }

            override fun onDone(utteranceId: String?) {
                listener.onDone(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                listener.onError(utteranceId, TextToSpeech.ERROR)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                listener.onError(utteranceId, errorCode)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                listener.onStop(utteranceId, interrupted)
            }
        })
    }

    override fun setLanguage(locale: Locale): Boolean {
        val engine = tts ?: return false
        val result = runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        return result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun speak(text: String, utteranceId: String): Boolean {
        val engine = tts ?: return false
        val result = runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        return result != TextToSpeech.ERROR
    }

    override fun stop() {
        runCatching { tts?.stop() }
    }

    override fun shutdown() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
    }
}

/**
 * Android TextToSpeech adapter. All callbacks are delivered on the main looper and only for the
 * latest utterance; [stop] invalidates pending callbacks so interruption never triggers fallback.
 * Failures carry a typed reason so the UI can distinguish missing engines, missing language data
 * and playback errors while offering settings plus an explicit retry.
 */
internal class AndroidMockInterviewSpeaker(
    context: Context,
    engineFactory: MockInterviewTtsEngineFactory? = null,
    postToMain: ((() -> Unit) -> Unit)? = null,
) : MockInterviewSpeaker {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val dispatch: (() -> Unit) -> Unit = postToMain ?: { block -> mainHandler.post(block) }
    private val ttsEngineFactory = engineFactory ?: MockInterviewTtsEngineFactory { onInit ->
        AndroidMockInterviewTtsEngine(context.applicationContext, onInit)
    }
    private var engine: MockInterviewTtsEngine? = null
    private var ready = false
    private var failed = false
    private var failureReason: MockInterviewTtsFailure? = null
    private var constructing = true
    private var synchronousInit: Boolean? = null
    private var utteranceToken = 0L
    private var pending: Pending? = null
    private var active: Pending? = null

    private data class Pending(
        val token: Long,
        val text: String,
        val languageTag: String,
        val onDone: (MockInterviewTtsResult) -> Unit,
    )

    init {
        engine = runCatching {
            ttsEngineFactory.create { success ->
                if (constructing) synchronousInit = success else dispatch { handleInit(success) }
            }
        }.getOrNull()
        constructing = false
        if (engine == null) {
            failed = true
            failureReason = MockInterviewTtsFailure.ENGINE_UNAVAILABLE
        } else {
            synchronousInit?.let { handleInit(it) }
            synchronousInit = null
        }
    }

    private fun handleInit(success: Boolean) {
        if (!success || engine == null) {
            failed = true
            failureReason = MockInterviewTtsFailure.ENGINE_UNAVAILABLE
            failPending()
            return
        }
        ready = true
        failed = false
        failureReason = null
        configureListener()
        pending?.let { request ->
            pending = null
            speakInternal(request)
        }
    }

    private fun configureListener() {
        val currentEngine = engine ?: return
        currentEngine.setListener(object : MockInterviewTtsListener {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                dispatch { complete(utteranceId, MockInterviewTtsResult.Success) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                dispatch { complete(utteranceId, MockInterviewTtsResult.failure(MockInterviewTtsFailure.PLAYBACK_ERROR)) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                // A stopped utterance (interrupted by the client or by focus loss) is never a
                // normal completion, so it must not trigger fallback-free auto recording.
                dispatch { complete(utteranceId, MockInterviewTtsResult.failure(MockInterviewTtsFailure.INTERRUPTED)) }
            }
        })
    }

    override fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit) {
        speakResult(text, languageTag) { result -> onDone(result.success) }
    }

    override fun speakResult(text: String, languageTag: String, onDone: (MockInterviewTtsResult) -> Unit) {
        val clean = text.trim()
        if (clean.isBlank()) {
            dispatch { onDone(MockInterviewTtsResult.Success) }
            return
        }
        utteranceToken++
        val token = utteranceToken
        val request = Pending(token, clean, languageTag, onDone)
        if (failed) {
            val reason = failureReason ?: MockInterviewTtsFailure.ENGINE_UNAVAILABLE
            dispatch { onDone(MockInterviewTtsResult.failure(reason)) }
            return
        }
        if (!ready) {
            pending = request
            return
        }
        speakInternal(request)
    }

    private fun speakInternal(request: Pending) {
        val currentEngine = engine
        if (currentEngine == null) {
            failed = true
            failureReason = MockInterviewTtsFailure.ENGINE_UNAVAILABLE
            dispatch { request.onDone(MockInterviewTtsResult.failure(MockInterviewTtsFailure.ENGINE_UNAVAILABLE)) }
            return
        }
        active = request
        // Prefer the requested locale, then fall back across closely related installed variants
        // (for example Simplified Chinese -> generic Chinese -> Traditional Chinese).
        val candidates = if (request.languageTag == MOCK_INTERVIEW_LANG_EN) {
            listOf(Locale.US, Locale.UK, Locale.ENGLISH)
        } else {
            listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE, Locale.TRADITIONAL_CHINESE)
        }
        val locale = candidates.firstOrNull { candidate ->
            runCatching { currentEngine.setLanguage(candidate) }.getOrDefault(false)
        }
        if (locale == null) {
            active = null
            failureReason = MockInterviewTtsFailure.LANGUAGE_UNAVAILABLE
            dispatch { request.onDone(MockInterviewTtsResult.failure(MockInterviewTtsFailure.LANGUAGE_UNAVAILABLE)) }
            return
        }
        val utteranceId = "mock-${request.token}-${UUID.randomUUID()}"
        val accepted = runCatching { currentEngine.speak(request.text, utteranceId) }.getOrDefault(false)
        if (!accepted) {
            active = null
            failureReason = MockInterviewTtsFailure.PLAYBACK_ERROR
            dispatch { request.onDone(MockInterviewTtsResult.failure(MockInterviewTtsFailure.PLAYBACK_ERROR)) }
        }
    }

    private fun complete(utteranceId: String?, result: MockInterviewTtsResult) {
        // Only the active utterance callback matters; stale callbacks are ignored.
        if (utteranceId == null || !utteranceId.startsWith("mock-$utteranceToken-")) return
        val current = active ?: return
        if (current.token != utteranceToken) return
        active = null
        current.onDone(result)
    }

    private fun failPending() {
        val current = pending ?: active ?: return
        pending = null
        active = null
        val reason = failureReason ?: MockInterviewTtsFailure.ENGINE_UNAVAILABLE
        current.onDone(MockInterviewTtsResult.failure(reason))
    }

    override fun stop() {
        utteranceToken++
        pending = null
        active = null
        runCatching { engine?.stop() }
    }

    override fun shutdown() {
        utteranceToken++
        pending = null
        active = null
        val currentEngine = engine
        engine = null
        runCatching { currentEngine?.stop() }
        runCatching { currentEngine?.shutdown() }
        ready = false
        failed = true
        failureReason = MockInterviewTtsFailure.ENGINE_UNAVAILABLE
    }
}
