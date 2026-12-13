package com.interviewassistant.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Session local transcript state. It never reads from or writes to the meeting transcript store. */
internal class MockInterviewTranscriptStore(private val onUpdate: (TranscriptState) -> Unit) : OfflineAsrTranscriptPublisher {
    private val mutable = MutableStateFlow(TranscriptState())
    val state = mutable.asStateFlow()
    private var generation = 0L

    @Synchronized override fun begin(): Long {
        generation++
        mutable.value = TranscriptState(status = "正在加载本地离线模型，可开始说话", active = true)
        onUpdate(mutable.value)
        return generation
    }

    @Synchronized override fun update(id: Long, transform: (TranscriptState) -> TranscriptState) {
        if (id == generation) {
            mutable.value = transform(mutable.value)
            onUpdate(mutable.value)
        }
    }

    @Synchronized fun stop(preservedPartial: String) {
        generation++
        mutable.value = mutable.value.copy(active = false, partial = preservedPartial, status = "模拟面试转写已暂停")
        onUpdate(mutable.value)
    }

    @Synchronized fun fail(message: String, preservedPartial: String) {
        generation++
        mutable.value = mutable.value.copy(active = false, partial = preservedPartial, status = message,
            stage = AssistPipelineStage.ASR_ERROR)
        onUpdate(mutable.value)
    }
}

/** Captures microphone PCM only and forwards it to the existing on-device SenseVoice pipeline. */
internal class MockInterviewMicrophone(
    context: Context,
    private val resolvedModel: ResolvedOfflineAsrModel,
    private val language: String,
    private val meetingCaptureActive: () -> Boolean,
    private val onTranscript: (TranscriptState) -> Unit,
    private val onAudioLevel: (Float, Int) -> Unit = { _, _ -> },
    private val fallbackToInt8: (() -> ResolvedOfflineAsrModel?)? = null,
) {
    val transcripts = MockInterviewTranscriptStore(onTranscript)
    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var transcription: OfflineAsrTranscription? = null
    @Volatile private var captureThread: Thread? = null

    @Synchronized fun start() {
        check(!running.get()) { "模拟面试麦克风已在录音" }
        check(appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "请允许麦克风权限后重试"
        }
        check(!meetingCaptureActive()) { "请先停止正式面试收音，再使用模拟面试麦克风" }
        check(resolvedModel.modelFile.isFile && resolvedModel.tokensFile.isFile) { "请先安装并验证本地离线语音模型" }

        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0) { "当前设备不支持 16 kHz 麦克风录音" }
        val audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, SAMPLE_RATE / 2))
            .build()
        check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            "无法初始化麦克风录音"
        }
        val asr = runCatching {
            OfflineAsrTranscription(
                resolvedModel = resolvedModel,
                language = language,
                fallbackToInt8 = fallbackToInt8,
                transcriptPublisher = transcripts,
            )
        }.getOrElse { audioRecord.release(); throw it }
        try {
            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "无法开始麦克风录音" }
        } catch (failure: Exception) {
            asr.stop()
            audioRecord.release()
            throw failure
        }
        recorder = audioRecord
        transcription = asr
        running.set(true)
        captureThread = Thread({ readPcm(audioRecord, asr) }, "MockInterviewMicrophone").apply { start() }
    }

    @Synchronized fun stop() {
        if (!running.getAndSet(false)) return
        val partial = transcripts.state.value.partial
        transcription?.stop()
        transcripts.stop(partial)
        runCatching { recorder?.stop() }
        captureThread?.interrupt()
        recorder?.release()
        recorder = null
        transcription = null
        captureThread = null
    }

    private fun readPcm(audioRecord: AudioRecord, asr: OfflineAsrTranscription) {
        val samples = ShortArray(CHUNK_SAMPLES)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            while (running.get()) {
                val count = audioRecord.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count > 0 && running.get()) {
                    asr.sendAudio(samples, count)
                    val peak = (0 until count).maxOf { kotlin.math.abs(samples[it].toInt()) } / Short.MAX_VALUE.toFloat()
                    val duration = ((android.os.SystemClock.elapsedRealtime() - startedAt) / 1_000L).toInt()
                    onAudioLevel(peak, duration)
                }
                else if (count < 0) throw IllegalStateException("麦克风读取失败")
            }
        } catch (failure: Exception) {
            if (running.get()) {
                val partial = transcripts.state.value.partial
                running.set(false)
                transcription?.stop()
                recorder?.release()
                recorder = null
                transcription = null
                transcripts.fail("麦克风录音失败，请检查系统麦克风状态", partial)
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = SAMPLE_RATE / 10
    }
}
