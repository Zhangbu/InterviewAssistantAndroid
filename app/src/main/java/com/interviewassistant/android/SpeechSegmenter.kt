package com.interviewassistant.android

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** Local energy gate; never uploads silence. Accepts 16 kHz mono PCM in any chunk size. */
internal data class SpeechSegment(val pcm: ByteArray, val continuation: Boolean)

private class WipeableByteArrayOutputStream : ByteArrayOutputStream() {
    fun wipe() {
        buf.fill(0)
        reset()
    }
}

internal class SpeechSegmenter(private val emit: (SpeechSegment) -> Unit) {
    private val frame = ShortArray(320) // 20 ms
    private var fill = 0
    private val preRoll = ArrayDeque<ShortArray>()
    private val audio = WipeableByteArrayOutputStream()
    private var voiced = 0
    private var quiet = 0
    private var continuing = false

    /** Clears all buffered PCM and zeroes the backing arrays after capture stops. */
    fun clear() {
        frame.fill(0)
        fill = 0
        preRoll.forEach { it.fill(0) }
        preRoll.clear()
        audio.wipe()
        voiced = 0
        quiet = 0
        continuing = false
    }

    fun accept(samples: ShortArray, count: Int) {
        require(count in 0..samples.size)
        for (i in 0 until count) {
            frame[fill++] = samples[i]
            if (fill == frame.size) { process(); fill = 0 }
        }
    }

    /**
     * Emits any buffered speech as a terminal segment (continuation = false) without waiting
     * for the normal trailing silence window. Called when capture stops so the last sentence
     * is not swallowed. Safe to call repeatedly; buffered PCM is zeroed afterwards.
     */
    fun flush() {
        if (fill > 0) {
            for (i in fill until frame.size) frame[i] = 0
            process()
            fill = 0
        }
        if (audio.size() > 0 && (voiced >= 3 || continuing)) {
            emit(SpeechSegment(audio.toByteArray(), continuation = false))
        } else if (continuing) {
            // Finalize the accumulated continuation utterance even when the hard-cut segment
            // already drained the audio buffer.
            emit(SpeechSegment(byteArrayOf(), continuation = false))
        }
        clear()
    }

    private fun process() {
        val speech = sqrt(frame.sumOf { it.toDouble() * it } / frame.size) >= 180
        if (audio.size() == 0 && !speech && !continuing) {
            preRoll.addLast(frame.copyOf())
            if (preRoll.size > 10) preRoll.removeFirst().fill(0)
            return
        }
        if (audio.size() == 0) {
            preRoll.forEach { append(it); it.fill(0) }
            preRoll.clear()
        }
        append(frame)
        if (speech) { voiced++; quiet = 0 } else quiet++
        if (quiet >= 35 || audio.size() >= 16000 * 2 * 12) {
            val continuation = quiet < 35
            if (voiced >= 15 || continuing) {
                // An exact hard-cut followed by silence still needs a terminal marker,
                // but must not upload a silence-only request.
                emit(SpeechSegment(if (voiced == 0) byteArrayOf() else audio.toByteArray(), continuation))
                continuing = continuation
            }
            audio.wipe(); voiced = 0; quiet = 0
        }
    }

    private fun append(samples: ShortArray) {
        samples.forEach { audio.write(it.toInt() and 255); audio.write((it.toInt() ushr 8) and 255) }
    }
}
