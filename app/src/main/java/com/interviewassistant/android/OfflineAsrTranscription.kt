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

internal interface OfflineAsrTranscriptPublisher {
    fun begin(): Long
    fun update(id: Long, transform: (TranscriptState) -> TranscriptState)
}

private val meetingTranscriptPublisher = object : OfflineAsrTranscriptPublisher {
    override fun begin() = TranscriptStore.begin()
    override fun update(id: Long, transform: (TranscriptState) -> TranscriptState) = TranscriptStore.update(id, transform)
}

/** One recognizer per session. Capture buffers speech while its worker loads the model. */
internal class OfflineAsrTranscription(
    private val openDecoder: () -> OfflineSpeechDecoder,
    private val trace: (String) -> Unit,
    private val transcriptPublisher: OfflineAsrTranscriptPublisher = meetingTranscriptPublisher,
    private val classifySpeaker: (ByteArray) -> SpeakerIdentity = { SpeakerIdentity.UNCERTAIN },
) {
    constructor(modelDirectory: File, language: String,
                transcriptPublisher: OfflineAsrTranscriptPublisher = meetingTranscriptPublisher,
                classifySpeaker: (ByteArray) -> SpeakerIdentity = { SpeakerIdentity.UNCERTAIN }) : this(
        { SenseVoiceDecoder(modelDirectory, language) },
        { if (BuildConfig.DEBUG) Log.d("InterviewOfflineAsr", it) },
        transcriptPublisher,
        classifySpeaker,
    )

    constructor(
        resolvedModel: ResolvedOfflineAsrModel,
        language: String,
        fallbackToInt8: (() -> ResolvedOfflineAsrModel?)? = null,
        transcriptPublisher: OfflineAsrTranscriptPublisher = meetingTranscriptPublisher,
        classifySpeaker: (ByteArray) -> SpeakerIdentity = { SpeakerIdentity.UNCERTAIN },
    ) : this(
        openDecoder = {
            try {
                SenseVoiceDecoder(resolvedModel.modelFile, resolvedModel.tokensFile, language)
            } catch (error: Exception) {
                if (resolvedModel.variant == LocalAsrModelVariant.SENSEVOICE_FP32 && fallbackToInt8 != null) {
                    val fallback = fallbackToInt8() ?: throw error
                    SenseVoiceDecoder(fallback.modelFile, fallback.tokensFile, language)
                } else {
                    throw error
                }
            }
        },
        trace = { if (BuildConfig.DEBUG) Log.d("InterviewOfflineAsr", it) },
        transcriptPublisher = transcriptPublisher,
        classifySpeaker = classifySpeaker,
    )

    private data class Pending(val segment: SpeechSegment, val enqueuedAt: Long)

    private val generation = transcriptPublisher.begin()
    private val lock = java.lang.Object()
    private val pending = ArrayDeque<Pending>()
    private var stopped = false
    private var finishing = false
    private var workerDone = false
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
        transcriptPublisher.update(generation) { it.copy(status = "正在加载本地离线模型，可开始说话") }
        Thread(::runRecognizer, "InterviewOfflineAsr").start()
    }

    fun sendAudio(samples: ShortArray, count: Int) = synchronized(lock) {
        if (!stopped && !finishing && !inputFull) segmenter.accept(samples, count)
    }

    /**
     * Flushes the segmenter tail, waits for queued segments to decode and publish, and marks the
     * transcript inactive. Returns false when the worker already failed, was stopped, or did not
     * drain within [timeoutMillis]. On timeout the session is stopped so late workers cannot publish.
     */
    fun finish(timeoutMillis: Long): Boolean = synchronized(lock) {
        if (stopped) return false
        if (!finishing) {
            finishing = true
            segmenter.flush()
            lock.notifyAll()
        }
        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(0L) * 1_000_000L
        while (!stopped && !workerDone) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) break
            lock.wait(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
        }
        val drained = !stopped && workerDone && pending.isEmpty()
        if (!drained) {
            stopped = true
            pending.clear()
            segmenter.clear()
            lock.notifyAll()
        }
        drained
    }

    private fun runRecognizer() {
        try {
            val loadingAt = System.nanoTime()
            openDecoder().use { decoder ->
                trace("model_init_ms=${elapsedMs(loadingAt)}")
                synchronized(lock) {
                    if (stopped) return
                    transcriptPublisher.update(generation) { it.copy(status = "本地离线转写中，音频不会上传") }
                }
                var utterance = ""
                var utteranceSpeaker = SpeakerIdentity.UNCERTAIN
                while (true) {
                    val work = synchronized(lock) {
                        while (pending.isEmpty() && !stopped && !inputFull && !finishing) lock.wait()
                        if (stopped) return
                        val next = pending.removeFirstOrNull()
                        if (next == null && finishing) {
                            workerDone = true
                            lock.notifyAll()
                            transcriptPublisher.update(generation) {
                                it.copy(active = false, partial = "", status = "本地转写已完成")
                            }
                            return
                        }
                        next
                    } ?: break
                    val segment = work.segment
                    val startedAt = System.nanoTime()
                    val text = if (segment.pcm.isEmpty()) "" else decoder.decode(segment.pcm)
                    val segmentSpeaker = if (segment.pcm.isEmpty()) SpeakerIdentity.UNCERTAIN else runCatching {
                        classifySpeaker(segment.pcm)
                    }.getOrDefault(SpeakerIdentity.UNCERTAIN)
                    val decodeMs = elapsedMs(startedAt)
                    synchronized(lock) {
                        if (stopped) return
                        utterance = mergeOfflineAsrText(utterance, text)
                        utteranceSpeaker = mergeSpeakerIdentity(utteranceSpeaker, segmentSpeaker)
                        trace("pcm_ms=${segment.pcm.size / 32} queue_ms=${NANOSECONDS.toMillis(startedAt - work.enqueuedAt)} " +
                            "decode_ms=$decodeMs continuation=${segment.continuation} has_text=${utterance.isNotBlank()} speaker=${utteranceSpeaker.key}")
                        publish(segment.continuation, utterance, utteranceSpeaker)
                        if (!segment.continuation) {
                            utterance = ""
                            utteranceSpeaker = SpeakerIdentity.UNCERTAIN
                        }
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

    private fun publish(continuation: Boolean, utterance: String, speaker: SpeakerIdentity) {
        transcriptPublisher.update(generation) { current ->
            when {
                continuation -> current.copy(partial = utterance, lastSpeaker = speaker,
                    status = "本地识别中，等待后续语音",
                    stage = AssistPipelineStage.SPEECH_SEGMENT_READY)
                utterance.isNotBlank() -> {
                    val alignedSpeakers = if (current.finalizedSpeakers.size == current.finalized.size) {
                        current.finalizedSpeakers
                    } else {
                        List(current.finalized.size) { SpeakerIdentity.UNCERTAIN }
                    }
                    val now = System.currentTimeMillis()
                    val alignedTimestamps = if (current.finalizedTimestamps.size == current.finalized.size) {
                        current.finalizedTimestamps
                    } else {
                        List(current.finalized.size) { now }
                    }
                    current.copy(
                        finalized = (current.finalized + utterance).takeLast(100),
                        finalizedSpeakers = (alignedSpeakers + speaker).takeLast(100),
                        finalizedTimestamps = (alignedTimestamps + now).takeLast(100),
                        source = TranscriptEntrySource.LOCAL_ASR,
                        lastSpeaker = speaker,
                        finalizedCount = current.finalizedCount + 1,
                        partial = "",
                        status = "本地离线转写中",
                        stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                    )
                }
                else -> current.copy(partial = "", status = "本段未识别到语音；本地离线转写中",
                    stage = AssistPipelineStage.ASR_NO_TEXT)
            }
        }
    }

    private fun fail(message: String) = synchronized(lock) {
        if (stopped) return
        stopped = true
        finishing = false
        workerDone = true
        pending.clear()
        segmenter.clear()
        lock.notifyAll()
        transcriptPublisher.update(generation) { it.copy(active = false, partial = "", status = message,
            stage = AssistPipelineStage.ASR_ERROR) }
    }

    fun stop() = synchronized(lock) {
        if (stopped) {
            workerDone = true
            lock.notifyAll()
            return
        }
        stopped = true
        finishing = false
        workerDone = true
        pending.clear()
        segmenter.clear()
        lock.notifyAll()
        transcriptPublisher.update(generation) { it.copy(active = false, partial = "", status = "本地转写已暂停") }
    }

    private companion object {
        const val MAX_PENDING_SEGMENTS = 32
        fun elapsedMs(start: Long) = NANOSECONDS.toMillis(System.nanoTime() - start)
    }
}

internal class SenseVoiceDecoder(modelFile: File, tokensFile: File, language: String) : OfflineSpeechDecoder {
    constructor(modelDirectory: File, language: String) : this(
        File(modelDirectory, LocalAsrModelVariant.SENSEVOICE_INT8.fileName),
        File(modelDirectory, "tokens.txt"),
        language,
    )

    private val recognizer = OfflineRecognizer(null, OfflineRecognizerConfig().apply {
        modelConfig = OfflineModelConfig().apply {
            senseVoice = OfflineSenseVoiceModelConfig().apply {
                model = modelFile.absolutePath
                this.language = language
                useInverseTextNormalization = true
            }
            tokens = tokensFile.absolutePath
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
