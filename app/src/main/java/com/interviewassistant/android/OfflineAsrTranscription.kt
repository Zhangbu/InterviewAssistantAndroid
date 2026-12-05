package com.interviewassistant.android

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs one native recognizer on a single worker and bounds queued speech to 32 segments. */
internal class OfflineAsrTranscription(
    private val context: Context,
    private val modelDirectory: File,
    language: String,
) {
    private val generation = TranscriptStore.begin()
    private val pending = ArrayDeque<SpeechSegment>()
    private var stopped = false
    private var worker: Thread? = null
    private var failure: String? = null
    private var recognizedUtterance = ""
    private val segmenter = SpeechSegmenter { segment ->
        synchronized(this) {
            if (stopped) return@SpeechSegmenter
            if (pending.size >= MAX_PENDING_SEGMENTS) {
                stopped = true
                pending.clear()
                TranscriptStore.update(generation) { it.copy(active = false, status = "离线转写积压过多，已暂停", stage = AssistPipelineStage.ASR_ERROR) }
            } else {
                pending.addLast(segment)
                if (worker == null) Thread({ runRecognizer(language) }, "InterviewOfflineAsr").also {
                    worker = it
                    it.start()
                }
                (this as java.lang.Object).notifyAll()
            }
        }
    }

    init {
        TranscriptStore.update(generation) { it.copy(status = "正在准备本地离线转写", active = true,
            stage = AssistPipelineStage.WAITING_FOR_SPEECH) }
    }

    @Synchronized fun sendAudio(samples: ShortArray, count: Int) {
        if (!stopped && failure == null) segmenter.accept(samples, count)
    }

    private fun runRecognizer(language: String) {
        var recognizer: OfflineRecognizer? = null
        try {
            val senseVoice = OfflineSenseVoiceModelConfig().apply {
                model = File(modelDirectory, MODEL_FILE).absolutePath
                this.language = language
                useInverseTextNormalization = true
            }
            val model = OfflineModelConfig().apply {
                this.senseVoice = senseVoice
                tokens = File(modelDirectory, TOKENS_FILE).absolutePath
                numThreads = 2
                provider = "cpu"
                debug = false
            }
            val config = OfflineRecognizerConfig().apply { modelConfig = model }
            recognizer = OfflineRecognizer(context.assets, config)
            TranscriptStore.update(generation) { it.copy(status = "本地离线转写中，音频不会上传", active = true) }
            while (true) {
                val segment = synchronized(this) {
                    while (pending.isEmpty() && !stopped) (this as java.lang.Object).wait()
                    if (stopped) null else pending.removeFirst()
                } ?: break
                val text = if (segment.pcm.isEmpty()) "" else recognize(recognizer, segment.pcm)
                val keepRunning = synchronized(this) {
                    if (stopped) false else {
                    recognizedUtterance = mergeOfflineAsrText(recognizedUtterance, text)
                    TranscriptStore.update(generation) { current ->
                        when {
                            segment.continuation -> current.copy(partial = recognizedUtterance, status = if (recognizedUtterance.isBlank())
                                "本地识别中，等待后续语音" else "本地识别中", stage = AssistPipelineStage.SPEECH_SEGMENT_READY)
                            recognizedUtterance.isNotBlank() -> current.copy(finalized = (current.finalized + recognizedUtterance).takeLast(100),
                                finalizedCount = current.finalizedCount + 1, partial = "", status = "本地离线转写中",
                                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED)
                            else -> current.copy(partial = "", status = "本段未识别到语音；本地离线转写中",
                                stage = AssistPipelineStage.ASR_NO_TEXT)
                        }
                    }
                    if (!segment.continuation) recognizedUtterance = ""
                    true
                    }
                }
                if (!keepRunning) break
            }
        } catch (error: Throwable) {
            val reportFailure = synchronized(this) {
                if (stopped) false else {
                    failure = error.message ?: "无法加载本地模型"
                    stopped = true
                    pending.clear()
                    true
                }
            }
            if (reportFailure) TranscriptStore.update(generation) { it.copy(active = false, partial = "",
                status = "本地离线模型启动失败：${failure ?: "无法加载本地模型"}", stage = AssistPipelineStage.ASR_ERROR) }
        } finally {
            recognizer?.release()
        }
    }

    private fun recognize(recognizer: OfflineRecognizer, pcm: ByteArray): String {
        val buffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val waveform = FloatArray(pcm.size / 2)
        for (index in waveform.indices) waveform[index] = buffer.short / 32768.0f
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(waveform, SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    fun stop() {
        synchronized(this) {
            if (stopped) return
            stopped = true
            pending.clear()
            (this as java.lang.Object).notifyAll()
        }
        TranscriptStore.update(generation) { it.copy(active = false, partial = "", status = "本地转写已暂停") }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_PENDING_SEGMENTS = 32
        const val MODEL_FILE = "model.int8.onnx"
        const val TOKENS_FILE = "tokens.txt"
    }
}

internal fun mergeOfflineAsrText(previous: String, next: String): String {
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
