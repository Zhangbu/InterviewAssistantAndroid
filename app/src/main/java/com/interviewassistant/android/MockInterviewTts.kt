package com.interviewassistant.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

/** Thin speaker abstraction so the mock interview flow can be driven without Android TTS in tests. */
internal interface MockInterviewSpeaker {
    fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit)
    fun stop()
    fun shutdown()
}

/**
 * Android TextToSpeech adapter. All callbacks are delivered on the main looper and only for the
 * latest utterance; [stop] invalidates pending callbacks so interruption never triggers fallback.
 */
internal class AndroidMockInterviewSpeaker(context: Context) : MockInterviewSpeaker {
    private val main = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext
    private var tts: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private var utteranceToken = 0L
    private var pending: Pending? = null
    private var active: Pending? = null

    private data class Pending(
        val token: Long,
        val text: String,
        val languageTag: String,
        val onDone: (Boolean) -> Unit,
    )

    init {
        tts = TextToSpeech(appContext) { status ->
            main.post {
                if (status == TextToSpeech.SUCCESS) {
                    ready = true
                    configureListener()
                    pending?.let { request ->
                        pending = null
                        speakInternal(request)
                    }
                } else {
                    failed = true
                    failPending()
                }
            }
        }
    }

    private fun configureListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                main.post { complete(utteranceId, true) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { complete(utteranceId, false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { complete(utteranceId, false) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { complete(utteranceId, true) }
            }
        })
    }

    override fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit) {
        val clean = text.trim()
        if (clean.isBlank()) {
            main.post { onDone(true) }
            return
        }
        utteranceToken++
        val token = utteranceToken
        val request = Pending(token, clean, languageTag, onDone)
        if (failed) {
            main.post { onDone(false) }
            return
        }
        if (!ready) {
            pending = request
            return
        }
        speakInternal(request)
    }

    private fun speakInternal(request: Pending) {
        val engine = tts
        if (engine == null) {
            main.post { request.onDone(false) }
            return
        }
        active = request
        val locale = if (request.languageTag == MOCK_INTERVIEW_LANG_EN) Locale.US else Locale.SIMPLIFIED_CHINESE
        val languageResult = runCatching { engine.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (languageResult == TextToSpeech.LANG_MISSING_DATA || languageResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            active = null
            main.post { request.onDone(false) }
            return
        }
        val utteranceId = "mock-${request.token}-${UUID.randomUUID()}"
        val result = runCatching {
            engine.speak(request.text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result == TextToSpeech.ERROR) {
            active = null
            main.post { request.onDone(false) }
        }
    }

    private fun complete(utteranceId: String?, success: Boolean) {
        // Only the active utterance callback matters; stale callbacks are ignored.
        if (utteranceId == null || !utteranceId.startsWith("mock-$utteranceToken-")) return
        val current = active ?: return
        if (current.token != utteranceToken) return
        active = null
        current.onDone(success)
    }

    private fun failPending() {
        val current = pending ?: active ?: return
        pending = null
        active = null
        current.onDone(false)
    }

    override fun stop() {
        utteranceToken++
        pending = null
        active = null
        runCatching { tts?.stop() }
    }

    override fun shutdown() {
        utteranceToken++
        pending = null
        active = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }
}
