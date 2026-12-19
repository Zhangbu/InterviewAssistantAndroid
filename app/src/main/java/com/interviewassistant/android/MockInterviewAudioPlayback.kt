package com.interviewassistant.android

import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File

/** Local-only same-question original-answer playback boundary. */
internal interface MockInterviewPlayback {
    fun play(file: File, onDone: (Boolean) -> Unit)
    fun stop()
    fun release()
}

/** Plays the temporary local WAV file. It never references network or permanent storage. */
internal class AndroidMockInterviewPlayback : MockInterviewPlayback {
    private var player: MediaPlayer? = null
    private var callback: ((Boolean) -> Unit)? = null
    private var completed = true

    @Synchronized override fun play(file: File, onDone: (Boolean) -> Unit) {
        stopLocked()
        if (!file.isFile || file.length() <= WavFileRecorder.WAV_HEADER_BYTES) {
            onDone(false)
            return
        }
        val mediaPlayer = MediaPlayer()
        player = mediaPlayer
        callback = onDone
        completed = false
        mediaPlayer.setOnCompletionListener {
            synchronized(this) {
                if (player === mediaPlayer) finishLocked(true)
            }
        }
        mediaPlayer.setOnErrorListener { _, _, _ ->
            synchronized(this) {
                if (player === mediaPlayer) finishLocked(false)
            }
            true
        }
        try {
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mediaPlayer.setDataSource(file.absolutePath)
            mediaPlayer.prepare()
            mediaPlayer.start()
        } catch (_: Exception) {
            synchronized(this) {
                if (player === mediaPlayer) finishLocked(false)
            }
        }
    }

    private fun finishLocked(success: Boolean) {
        if (completed) return
        completed = true
        val current = player
        val deliver = callback
        player = null
        callback = null
        runCatching { current?.release() }
        deliver?.invoke(success)
    }

    private fun stopLocked() {
        completed = true
        val current = player
        player = null
        callback = null
        runCatching { current?.stop() }
        runCatching { current?.release() }
    }

    @Synchronized override fun stop() {
        stopLocked()
    }

    @Synchronized override fun release() {
        stopLocked()
    }
}
