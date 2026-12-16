package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test

class SpeechSegmenterTest {
    @Test fun senseVoiceControlTokensDoNotCreateTextOrEraseTechnicalContent() {
        assertEquals("", mergeOfflineAsrText("", "<|zh|><|NEUTRAL|><|Speech|><|withitn|>"))
        assertEquals("解释 C++ 的 std::vector<T> 和 <|custom|>", mergeOfflineAsrText("",
            "<|zh|><|Speech|>解释 C++ 的 std::vector<T> 和 <|custom|><|withitn|>"))
        assertEquals("继续讲 JVM", mergeOfflineAsrText("继续讲 JVM", "<|nospeech|><|BGM|>"))
    }
    @Test fun hardCutMarksContinuationAndSilenceEndsItWithoutAudioUpload() {
        val segments = mutableListOf<SpeechSegment>()
        val gate = SpeechSegmenter(segments::add)
        feed(gate, 600, 1000)
        assertTrue(segments.single().continuation)
        feed(gate, 35, 0)
        assertEquals(2, segments.size)
        assertFalse(segments.last().continuation)
        assertTrue(segments.last().pcm.isEmpty())
        feed(gate, 1000, 0)
        assertEquals(2, segments.size)
    }
    private fun feed(segmenter: SpeechSegmenter, frames: Int, amplitude: Int) {
        repeat(frames) { segmenter.accept(ShortArray(320) { amplitude.toShort() }, 320) }
    }

    @Test fun silenceAndBriefClicksNeverUpload() {
        val segments = mutableListOf<ByteArray>()
        val gate = SpeechSegmenter { segments.add(it.pcm) }
        feed(gate, 1000, 0)
        feed(gate, 1, 2000)
        feed(gate, 40, 0)
        assertTrue(segments.isEmpty())
    }

    @Test fun lowBackgroundNoiseAndNaturalPausePreserveOneUtterance() {
        val segments = mutableListOf<SpeechSegment>()
        val gate = SpeechSegmenter(segments::add)
        val noise = ShortArray(320) { if (it % 2 == 0) 90 else -90 }
        repeat(50) { gate.accept(noise, noise.size) }
        assertTrue(segments.isEmpty())
        feed(gate, 12, 900)
        repeat(23) { gate.accept(noise, noise.size) }
        assertTrue(segments.isEmpty())
        feed(gate, 12, 1100)
        repeat(35) { gate.accept(noise, noise.size) }
        assertFalse(segments.single().continuation)
    }

    @Test fun waitingThroughSilenceAutomaticallyEmitsTheNextSpeechForAsr() {
        val segments = mutableListOf<SpeechSegment>()
        val segmenter = SpeechSegmenter(segments::add)

        feed(segmenter, 1000, 0)
        assertTrue(segments.isEmpty())

        feed(segmenter, 20, 1200)
        feed(segmenter, 35, 0)
        val speech = segments.single()
        assertFalse(speech.continuation)
        val waveform = java.nio.ByteBuffer.wrap(speech.pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(20 * 320, (0 until waveform.limit()).count { waveform.get(it) == 1200.toShort() })
    }

    @Test fun pauseFinalizesAndListeningContinuesInOrder() {
        val segments = mutableListOf<ByteArray>()
        val gate = SpeechSegmenter { segments.add(it.pcm) }
        feed(gate, 20, 1000)
        feed(gate, 35, 0)
        feed(gate, 20, 2000)
        feed(gate, 35, 0)
        assertEquals(2, segments.size)
        assertEquals(1000, (segments[0][0].toInt() and 255) or (segments[0][1].toInt() shl 8))
        assertEquals(2000, (segments[1][0].toInt() and 255) or (segments[1][1].toInt() shl 8))
    }

    @Test fun longSpeechIsBoundedAndSupportsFiveMinutes() {
        val segments = mutableListOf<ByteArray>()
        val gate = SpeechSegmenter { segments.add(it.pcm) }
        feed(gate, 16000, 1200)
        assertTrue(segments.size >= 26)
        assertTrue(segments.all { it.size <= 16000 * 2 * 12 })
    }

    @Test fun clearDropsBufferedAudioAndResetsState() {
        val segments = mutableListOf<SpeechSegment>()
        val gate = SpeechSegmenter(segments::add)
        feed(gate, 20, 1200)
        gate.clear()
        feed(gate, 35, 0)
        assertTrue("cleared partial speech must not emit a segment", segments.isEmpty())
        feed(gate, 20, 700)
        feed(gate, 35, 0)
        val speech = segments.single()
        // The 10 silence frames kept as pre-roll plus the 20 speech and 35 trailing silence frames.
        assertEquals((10 + 20 + 35) * 320 * 2, speech.pcm.size)
        assertTrue("cleared audio must not leak into the next segment", (0 until 10 * 320 * 2).all { speech.pcm[it] == 0.toByte() })
        val firstSpeechSample = (speech.pcm[10 * 320 * 2].toInt() and 255) or
            (speech.pcm[10 * 320 * 2 + 1].toInt() shl 8)
        assertEquals(700, firstSpeechSample)
    }

    @Test fun arbitraryChunkBoundariesPreservePcm() {
        val segments = mutableListOf<ByteArray>()
        val gate = SpeechSegmenter { segments.add(it.pcm) }
        repeat(6400) { gate.accept(shortArrayOf(1000), 1) }
        feed(gate, 35, 0)
        assertEquals(1, segments.size)
        assertEquals((6400 + 35 * 320) * 2, segments.single().size)
    }
}
