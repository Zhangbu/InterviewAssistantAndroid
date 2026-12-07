package com.interviewassistant.android

import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit.NANOSECONDS

internal interface OfflineSpeechDecoder : Closeable {
    fun decode(pcm: ByteArray): String
}

/** One recognizer per session. Capture buffers speech while its worker loads the model. */
internal class OfflineAsrTranscription(
    private val openDecoder: () -> OfflineSpeechDecoder,
    private val trace: (String) -> Unit,
) {
    constructor(modelDirectory: File, language: String) : this(
        { SenseVoiceDecoder(modelDirectory, language) },
        { if (BuildConfig.DEBUG) Log.d("InterviewOfflineAsr", it) },
    )

    private data class Pending(val segment: SpeechSegment, val enqueuedAt: Long)

    private val generation = TranscriptStore.begin()
    private val lock = java.lang.Object()
    private val pending = ArrayDeque<Pending>()
    private var stopped = false
    private var inputFull = false
    private val segmenter = SpeechSegmenter { segment ->
        if (pending.size >= MAX_PENDING_SEGMENTS) {
            // Keep the accepted work in order. Report the limit after draining it.
            inputFull = true
            trace("queue_limit=$MAX_PENDING_SEGMENTS")
        } else if (!inputFull) {
            pending.addLast(Pending(segment, System.nanoTime()))
        }
        lock.notifyAll()
    }

    init {
        TranscriptStore.update(generation) { it.copy(status = "正在加载本地离线模型，可开始说话") }
        Thread(::runRecognizer, "InterviewOfflineAsr").start()
    }

    fun sendAudio(samples: ShortArray, count: Int) = synchronized(lock) {
        if (!stopped && !inputFull) segmenter.accept(samples, count)
    }

    private fun runRecognizer() {
        try {
            val loadingAt = System.nanoTime()
            openDecoder().use { decoder ->
                trace("model_init_ms=${elapsedMs(loadingAt)}")
                synchronized(lock) {
                    if (stopped) return
                    TranscriptStore.update(generation) { it.copy(status = "本地离线转写中，音频不会上传") }
                }
                var utterance = ""
                while (true) {
                    val work = synchronized(lock) {
                        while (pending.isEmpty() && !stopped && !inputFull) lock.wait()
                        if (stopped) return
                        pending.removeFirstOrNull()
                    } ?: break
                    val segment = work.segment
                    val startedAt = System.nanoTime()
                    val text = if (segment.pcm.isEmpty()) "" else decoder.decode(segment.pcm)
                    val decodeMs = elapsedMs(startedAt)
                    synchronized(lock) {
                        if (stopped) return
                        utterance = mergeOfflineAsrText(utterance, text)
                        trace("pcm_ms=${segment.pcm.size / 32} queue_ms=${NANOSECONDS.toMillis(startedAt - work.enqueuedAt)} " +
                            "decode_ms=$decodeMs continuation=${segment.continuation} has_text=${utterance.isNotBlank()}")
                        publish(segment.continuation, utterance)
                        if (!segment.continuation) utterance = ""
                    }
                }
            }
            fail("离线转写积压达到上限，已处理排队片段；请重新开始辅助")
        } catch (error: Exception) {
            fail("本地离线转写失败，请检查模型后重新开始辅助")
        } catch (error: LinkageError) {
            fail("无法加载本地离线识别库")
        }
    }

    private fun publish(continuation: Boolean, utterance: String) {
        TranscriptStore.update(generation) { current ->
            when {
                continuation -> current.copy(partial = utterance, status = "本地识别中，等待后续语音",
                    stage = AssistPipelineStage.SPEECH_SEGMENT_READY)
                utterance.isNotBlank() -> current.copy(finalized = (current.finalized + utterance).takeLast(100),
                    finalizedCount = current.finalizedCount + 1, partial = "", status = "本地离线转写中",
                    stage = AssistPipelineStage.TRANSCRIPT_FINALIZED)
                else -> current.copy(partial = "", status = "本段未识别到语音；本地离线转写中",
                    stage = AssistPipelineStage.ASR_NO_TEXT)
            }
        }
    }

    private fun fail(message: String) = synchronized(lock) {
        if (stopped) return
        stopped = true
        pending.clear()
        TranscriptStore.update(generation) { it.copy(active = false, partial = "", status = message,
            stage = AssistPipelineStage.ASR_ERROR) }
    }

    fun stop() = synchronized(lock) {
        if (stopped) return
        stopped = true
        pending.clear()
        lock.notifyAll()
        TranscriptStore.update(generation) { it.copy(active = false, partial = "", status = "本地转写已暂停") }
    }

    private companion object {
        const val MAX_PENDING_SEGMENTS = 32
        fun elapsedMs(start: Long) = NANOSECONDS.toMillis(System.nanoTime() - start)
    }
}

private class SenseVoiceDecoder(modelDirectory: File, language: String) : OfflineSpeechDecoder {
    private val recognizer = OfflineRecognizer(null, OfflineRecognizerConfig().apply {
        modelConfig = OfflineModelConfig().apply {
            senseVoice = OfflineSenseVoiceModelConfig().apply {
                model = File(modelDirectory, "model.int8.onnx").absolutePath
                this.language = language
                useInverseTextNormalization = true
            }
            tokens = File(modelDirectory, "tokens.txt").absolutePath
            numThreads = 2
            provider = "cpu"
            debug = false
        }
    })

    override fun decode(pcm: ByteArray): String {
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val waveform = FloatArray(pcm.size / 2) { buffer.short / 32768.0f }
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(waveform, 16_000)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    override fun close() = recognizer.release()
}

// Control spellings from the bundled SenseVoice vocabulary. Preserve unknown markers and angle-bracket text.
private val senseVoiceTags = Regex("<\\|(?:zh|en|yue|minnan|wuyu|dialect|ja|ko|auto|nospeech|" +
    "AED|SER|/?Speech|/?BGM|/?Laughter|/?Applause|Speech_Noise|Cry|Sneeze|Breath|Cough|Sing|GBG|Event_UNK|" +
    "HAPPY|SAD|ANGRY|NEUTRAL|FEARFUL|DISGUSTED|SURPRISED|OTHER|EMO_UNKNOWN|withitn|woitn)\\|>")

internal fun mergeOfflineAsrText(previous: String, rawText: String): String {
    val next = senseVoiceTags.replace(rawText, "").trim()
    if (previous.isBlank()) return next
    if (next.isBlank()) return previous
    val maxOverlap = minOf(previous.length, next.length, 80)
    for (length in maxOverlap downTo 2) {
        if (previous.regionMatches(previous.length - length, next, 0, length, ignoreCase = false)) {
            return previous + next.drop(length)
        }
    }
    return "$previous $next"
}
