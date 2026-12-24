package com.interviewassistant.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

/** Minimal recording-session seam so ViewModel flows can be driven in JVM tests. */
internal interface MockInterviewRecordingSession {
    val transcripts: MockInterviewTranscriptStore
    val recordingFile: File?
    fun start()
    /** Stops capture, flushes the tail and waits for local ASR to drain; false means timeout/failure. */
    fun stop(): Boolean
}

/** Injectable PCM capture boundary replacing only the platform AudioRecord for JVM wiring tests. */
internal interface MockInterviewPcmCapture {
    fun start()
    fun read(samples: ShortArray, offset: Int, size: Int): Int
    fun stop()
    fun release()
}

private class AudioRecordPcmCapture(private val record: AudioRecord) : MockInterviewPcmCapture {
    private val sessionId: Int = record.audioSessionId

    init {
        AppAudioSessionRegistry.register(sessionId)
    }

    override fun start() {
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "无法开始麦克风录音" }
    }

    override fun read(samples: ShortArray, offset: Int, size: Int): Int =
        record.read(samples, offset, size, AudioRecord.READ_BLOCKING)

    override fun stop() {
        runCatching { record.stop() }
    }

    override fun release() {
        runCatching { record.release() }
        AppAudioSessionRegistry.unregister(sessionId)
    }
}

/**
 * Owns only the mock interview temporary-answer directory inside app-private cache.
 * Active takes are protected under one lock; startup cleanup scans direct children of that single
 * directory only, refuses symlinked/escaped directories and deletes only our exact WAV naming shape.
 */
internal object MockInterviewVoiceAudioFiles {
    internal const val DIRECTORY_NAME = "mock_interview_voice"
    private val ANSWER_FILE_NAME = Regex("""answer-\d+--?\d+\.wav""")
    private val lock = Any()
    private val protectedFiles = mutableSetOf<String>()

    /** Reserves and protects a new unique file name before any component opens it for writing. */
    fun createRecordingFile(baseDir: File): File = synchronized(lock) {
        val dir = File(baseDir, DIRECTORY_NAME)
        check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) { "无法创建临时录音目录" }
        var file: File
        var offset = 0L
        do {
            val nonce = (System.nanoTime() and Long.MAX_VALUE) + offset
            file = File(dir, "answer-${System.currentTimeMillis()}-$nonce.wav")
            offset++
        } while (file.exists() && offset < 1_000L)
        check(!file.exists()) { "无法创建临时录音文件" }
        protectedFiles += key(file)
        file
    }

    /** Protects an injected/test recording file from startup cleanup while this process owns it. */
    fun protect(file: File): File = synchronized(lock) {
        protectedFiles += key(file)
        file
    }

    /** Releases ownership and deletes only the given temporary file, never a directory tree. */
    fun releaseAndDelete(file: File): Boolean = synchronized(lock) {
        protectedFiles -= key(file)
        runCatching { !file.exists() || (!file.isDirectory && file.delete()) }.getOrDefault(false)
    }

    /**
     * Deletes stale answer WAVs left by a crash or force-stop. Never recurses, never scans other
     * cache/project locations, and skips files currently protected by an active recording.
     */
    fun cleanupStale(cacheDir: File?): Int {
        if (cacheDir == null) return 0
        val base = runCatching { cacheDir.canonicalFile }.getOrNull() ?: return 0
        val dir = File(base, DIRECTORY_NAME)
        return synchronized(lock) {
            val dirCanonical = runCatching { dir.canonicalFile }.getOrNull() ?: return@synchronized 0
            if (dirCanonical.parentFile != base || !dirCanonical.isDirectory) return@synchronized 0
            val entries = runCatching { dirCanonical.listFiles() }.getOrNull() ?: return@synchronized 0
            var deleted = 0
            for (entry in entries) {
                if (!ANSWER_FILE_NAME.matches(entry.name)) continue
                val canonical = runCatching { entry.canonicalFile }.getOrNull() ?: continue
                if (canonical.parentFile != dirCanonical || !canonical.isFile) continue
                if (key(canonical) in protectedFiles) continue
                if (runCatching { entry.delete() }.getOrDefault(false)) deleted++
            }
            deleted
        }
    }

    private fun key(file: File): String = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
}

/**
 * Streams raw 16 kHz mono PCM into a temporary local WAV file for same-question playback.
 * The file is owned by the ViewModel lifetime and deleted on re-record, finish, background or exit.
 */
internal class WavFileRecorder(private val file: File) {
    private val output: RandomAccessFile
    private var dataBytes = 0L
    private var finalized = false

    init {
        file.parentFile?.let { parent -> if (!parent.exists()) parent.mkdirs() }
        val opened = RandomAccessFile(file, "rw")
        output = try {
            opened.setLength(0L)
            opened.write(ByteArray(WAV_HEADER_BYTES))
            opened
        } catch (failure: Throwable) {
            runCatching { opened.close() }
            throw failure
        }
    }

    @Synchronized fun write(samples: ShortArray, count: Int) {
        if (finalized || count <= 0) return
        val bytes = ByteArray(count * 2)
        for (index in 0 until count) {
            val value = samples[index].toInt()
            bytes[index * 2] = (value and 0xff).toByte()
            bytes[index * 2 + 1] = ((value ushr 8) and 0xff).toByte()
        }
        output.write(bytes)
        dataBytes += bytes.size
    }

    @Synchronized fun closeAndFinalize() {
        if (finalized) return
        finalized = true
        runCatching {
            output.seek(0L)
            output.write(header(dataBytes))
        }
        runCatching { output.close() }
    }

    private fun header(pcmBytes: Long): ByteArray {
        val byteRate = SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8
        val blockAlign = CHANNELS * BITS_PER_SAMPLE / 8
        return ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt((36L + pcmBytes).coerceAtMost(0xffffffffL).toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(CHANNELS.toShort())
            putInt(SAMPLE_RATE)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.coerceAtMost(0xffffffffL).toInt())
        }.array()
    }

    companion object {
        const val WAV_HEADER_BYTES = 44
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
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
    private val recordingFileFactory: (() -> File)? = null,
    private val captureFactory: (() -> MockInterviewPcmCapture)? = null,
    private val transcriptionFactory: ((OfflineAsrTranscriptPublisher) -> OfflineAsrTranscription)? = null,
    private val finishTimeoutMillis: Long = DEFAULT_FINISH_TIMEOUT_MS,
    private val fileProtector: (File) -> Unit = { MockInterviewVoiceAudioFiles.protect(it) },
) : MockInterviewRecordingSession {
    override val transcripts = MockInterviewTranscriptStore(onTranscript)
    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    @Volatile private var captureSource: MockInterviewPcmCapture? = null
    @Volatile private var transcription: OfflineAsrTranscription? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var wavRecorder: WavFileRecorder? = null
    @Volatile override var recordingFile: File? = null
        private set

    @Synchronized override fun start() {
        check(!running.get()) { "模拟面试麦克风已在录音" }
        check(appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "请允许麦克风权限后重试"
        }
        check(!meetingCaptureActive()) { "请先停止正式面试收音，再使用模拟面试麦克风" }
        check(resolvedModel.modelFile.isFile && resolvedModel.tokensFile.isFile) { "请先安装并验证本地离线语音模型" }

        val capture = captureFactory?.invoke() ?: openAudioRecordCapture()
        var captureStartAttempted = false
        var asr: OfflineAsrTranscription? = null
        var file: File? = null
        var wav: WavFileRecorder? = null
        try {
            asr = transcriptionFactory?.invoke(transcripts) ?: OfflineAsrTranscription(
                resolvedModel = resolvedModel,
                language = language,
                fallbackToInt8 = fallbackToInt8,
                transcriptPublisher = transcripts,
            )
            captureStartAttempted = true
            capture.start()
            val injected = recordingFileFactory?.invoke()
            if (injected != null) {
                file = injected
                fileProtector(injected)
            } else {
                file = defaultRecordingFile()
            }
            val recorder = WavFileRecorder(file!!)
            wav = recorder
            captureSource = capture
            transcription = asr
            wavRecorder = recorder
            recordingFile = file
            running.set(true)
            val thread = Thread({ readPcm(capture, asr, recorder) }, "MockInterviewMicrophone")
            captureThread = thread
            thread.start()
        } catch (failure: Throwable) {
            running.set(false)
            captureSource = null
            transcription = null
            wavRecorder = null
            recordingFile = null
            captureThread = null
            cleanupStartResources(capture, captureStartAttempted, asr, file, wav)
            throw failure
        }
    }

    /**
     * Best-effort cleanup for every resource acquired by an aborted start. Each release is
     * isolated so one failing cleanup step never skips the remaining ones or masks the original error.
     */
    private fun cleanupStartResources(
        capture: MockInterviewPcmCapture,
        captureStartAttempted: Boolean,
        asr: OfflineAsrTranscription?,
        file: File?,
        wav: WavFileRecorder?,
    ) {
        if (wav != null) runCatching { wav.closeAndFinalize() }
        if (file != null) runCatching { MockInterviewVoiceAudioFiles.releaseAndDelete(file) }
        if (asr != null) runCatching { asr.stop() }
        if (captureStartAttempted) runCatching { capture.stop() }
        runCatching { capture.release() }
    }

    @SuppressLint("MissingPermission") // start() verifies RECORD_AUDIO before invoking openAudioRecordCapture().
    private fun openAudioRecordCapture(): MockInterviewPcmCapture {
        val minimum = AudioRecord.getMinBufferSize(
            WavFileRecorder.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimum > 0) { "当前设备不支持 16 kHz 麦克风录音" }
        val audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(WavFileRecorder.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum, WavFileRecorder.SAMPLE_RATE / 2))
            .build()
        check(audioRecord.state == AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            "无法初始化麦克风录音"
        }
        return AudioRecordPcmCapture(audioRecord)
    }

    private fun defaultRecordingFile(): File {
        val base = appContext.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        return MockInterviewVoiceAudioFiles.createRecordingFile(base)
    }

    @Synchronized override fun stop(): Boolean {
        val wasRunning = running.getAndSet(false)
        if (!wasRunning) {
            wavRecorder?.closeAndFinalize()
            wavRecorder = null
            return true
        }
        val asr = transcription
        val capture = captureSource
        val thread = captureThread
        runCatching { capture?.stop() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(CAPTURE_STOP_JOIN_MS) }
        }
        runCatching { capture?.release() }
        captureSource = null
        captureThread = null
        wavRecorder?.closeAndFinalize()
        wavRecorder = null
        val alreadyError = transcripts.state.value.stage == AssistPipelineStage.ASR_ERROR
        val drained = runCatching { asr?.finish(finishTimeoutMillis) ?: true }.getOrDefault(false)
        if (!drained) {
            runCatching { asr?.stop() }
            if (!alreadyError && transcripts.state.value.stage != AssistPipelineStage.ASR_ERROR) {
                transcripts.fail("本地转写超时，已停止等待并保留当前内容；可重试、补录或手动编辑。",
                    transcripts.state.value.partial)
            }
        }
        transcription = null
        return drained
    }

    private fun readPcm(capture: MockInterviewPcmCapture, asr: OfflineAsrTranscription, wav: WavFileRecorder) {
        val samples = ShortArray(CHUNK_SAMPLES)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            while (running.get()) {
                val count = capture.read(samples, 0, samples.size)
                if (count > 0) {
                    asr.sendAudio(samples, count)
                    wav.write(samples, count)
                    if (running.get()) {
                        val peak = (0 until count).maxOf { kotlin.math.abs(samples[it].toInt()) } / Short.MAX_VALUE.toFloat()
                        val duration = ((android.os.SystemClock.elapsedRealtime() - startedAt) / 1_000L).toInt()
                        onAudioLevel(peak, duration)
                    }
                } else if (count < 0) {
                    throw IllegalStateException("麦克风读取失败")
                }
            }
        } catch (failure: Exception) {
            if (running.getAndSet(false)) {
                val partial = transcripts.state.value.partial
                wav.closeAndFinalize()
                wavRecorder = null
                runCatching { capture.stop() }
                runCatching { capture.release() }
                captureSource = null
                runCatching { transcription?.stop() }
                transcription = null
                captureThread = null
                transcripts.fail("麦克风录音失败，请检查系统麦克风状态", partial)
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = WavFileRecorder.SAMPLE_RATE
        const val CHUNK_SAMPLES = SAMPLE_RATE / 10
        const val CAPTURE_STOP_JOIN_MS = 400L
        const val DEFAULT_FINISH_TIMEOUT_MS = 2_500L
    }
}
