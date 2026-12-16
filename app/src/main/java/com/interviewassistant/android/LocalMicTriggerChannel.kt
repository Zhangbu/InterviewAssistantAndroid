package com.interviewassistant.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

/** Pure gating for the opt-in local microphone trigger channel (default OFF, explicit consent). */
internal enum class LocalMicTriggerGate {
    READY,
    MODE_AUTO_DISABLED,
    CONSENT_REQUIRED,
    MODEL_MISSING,
    PERMISSION_MISSING,
    MEETING_CAPTURE_CONFLICT,
    MICROPHONE_MUTED,
    CAPABILITY_MISSING,
}

internal object LocalMicTriggerPolicy {
    fun evaluate(
        mode: SpokenTriggerMode,
        consent: Boolean,
        modelInstalled: Boolean,
        hasPermission: Boolean,
        meetingCaptureRunning: Boolean,
        microphoneMuted: Boolean,
        capabilityAvailable: Boolean,
    ): LocalMicTriggerGate = when {
        !SpokenTriggerModePolicy.shouldUseSpokenTriggers(mode) -> LocalMicTriggerGate.MODE_AUTO_DISABLED
        !consent -> LocalMicTriggerGate.CONSENT_REQUIRED
        !capabilityAvailable -> LocalMicTriggerGate.CAPABILITY_MISSING
        !hasPermission -> LocalMicTriggerGate.PERMISSION_MISSING
        !modelInstalled -> LocalMicTriggerGate.MODEL_MISSING
        meetingCaptureRunning -> LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT
        microphoneMuted -> LocalMicTriggerGate.MICROPHONE_MUTED
        else -> LocalMicTriggerGate.READY
    }
}

/**
 * LIVE-19 optional local-mic trigger channel.
 *
 * - Requires explicit consent and starts only when the meeting playback capture is NOT running.
 * - Captures 16 kHz mono PCM in memory only, segments with [SpeechSegmenter] and decodes with the
 *   installed on-device model. Audio is never written to disk, logged, or uploaded.
 * - Any conflict/mute/missing capability stops capture and reports a warning so the UI falls back
 *   to the standalone immediate-answer button.
 */
internal class LocalMicTriggerChannel(
    private val context: Context,
    private val openDecoder: (() -> OfflineSpeechDecoder)?,
    private val onStatus: (String) -> Unit,
    private val onUtterance: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private val lock = java.lang.Object()
    private val segments = ArrayDeque<Pair<ByteArray, Boolean>>()
    private var recorder: AudioRecord? = null
    private var readerThread: Thread? = null
    private var decoderThread: Thread? = null

    fun start(): Boolean {
        if (running.get()) return true
        if (openDecoder == null) {
            onStatus("本地麦克风触发不可用：未安装本地离线模型，请使用立即回答按钮")
            return false
        }
        val audioManager = context.getSystemService(AudioManager::class.java)
        if (PlaybackCaptureService.state.value.running) {
            onStatus("会议音频采集中，不能同时占用麦克风，已降级为立即回答按钮")
            return false
        }
        if (audioManager?.isMicrophoneMute == true) {
            onStatus("麦克风已静音，已降级为立即回答按钮")
            return false
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            onStatus("当前设备不支持本地麦克风触发，请使用立即回答按钮")
            return false
        }
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, CHUNK_SAMPLES * Short.SIZE_BYTES * 2))
                .build()
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            onStatus("无法占用麦克风，已降级为立即回答按钮")
            return false
        }
        recorder = record
        running.set(true)
        readerThread = Thread({ readLoop(record) }, "LocalMicTriggerCapture").apply {
            isDaemon = true
            start()
        }
        decoderThread = Thread({ decodeLoop() }, "LocalMicTriggerDecode").apply {
            isDaemon = true
            start()
        }
        onStatus("本地麦克风触发已开启：音频仅在本机内存处理，不上传不保存")
        return true
    }

    private fun readLoop(record: AudioRecord) {
        val segmenter = SpeechSegmenter { segment ->
            synchronized(lock) {
                if (segments.size < MAX_PENDING) segments.addLast(segment.pcm to segment.continuation)
            }
        }
        val samples = ShortArray(CHUNK_SAMPLES)
        try {
            record.startRecording()
            while (running.get()) {
                if (PlaybackCaptureService.state.value.running) {
                    onStatus("会议音频采集与本地麦克风触发冲突，已停止本地麦克风并降级为立即回答按钮")
                    stopInternal()
                    return
                }
                val count = record.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) continue
                segmenter.accept(samples, count)
                synchronized(lock) { lock.notifyAll() }
            }
        } catch (_: Exception) {
            if (running.get()) {
                onStatus("本地麦克风触发中断，已降级为立即回答按钮")
                stopInternal()
            }
        } finally {
            runCatching { record.stop() }
            runCatching { record.release() }
            synchronized(lock) { lock.notifyAll() }
        }
    }

    private fun decodeLoop() {
        val decoder = runCatching { openDecoder?.invoke() }.getOrNull()
        if (decoder == null) {
            if (running.get()) {
                onStatus("本地离线识别不可用，请使用立即回答按钮")
                stopInternal()
            }
            return
        }
        decoder.use {
            var utterance = ""
            while (running.get() || synchronized(lock) { segments.isNotEmpty() }) {
                val next = synchronized(lock) {
                    while (segments.isEmpty() && running.get()) {
                        runCatching { lock.wait(250) }
                    }
                    segments.removeFirstOrNull()
                } ?: continue
                val text = if (next.first.isEmpty()) "" else runCatching { decoder.decode(next.first) }.getOrDefault("")
                utterance = mergeOfflineAsrText(utterance, text)
                if (!next.second) {
                    if (utterance.isNotBlank()) onUtterance(utterance)
                    utterance = ""
                }
            }
        }
    }

    /** Stops capture, releases microphone/decoder and drops all in-memory audio. */
    fun stop(notify: Boolean = true) {
        stopInternal()
        if (notify) onStatus("本地麦克风触发已关闭")
    }

    private fun stopInternal() {
        if (!running.getAndSet(false)) return
        readerThread?.let { thread ->
            runCatching { recorder?.stop() }
            if (thread !== Thread.currentThread()) runCatching { thread.join(400) }
        }
        runCatching { recorder?.release() }
        recorder = null
        readerThread = null
        decoderThread = null
        synchronized(lock) {
            segments.clear()
            lock.notifyAll()
        }
    }

    internal fun isRunning(): Boolean = running.get()

    internal companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 1_600
        const val MAX_PENDING = 16

        /**
         * Checks the preconditions that do not require capturing audio. Returns null when ready,
         * otherwise a user-facing warning that should also degrade to the immediate-answer button.
         */
        fun readinessWarning(
            context: Context,
            mode: SpokenTriggerMode,
            consent: Boolean,
            modelInstalled: Boolean,
            meetingCaptureRunning: Boolean,
        ): String? {
            val audioManager = context.getSystemService(AudioManager::class.java)
            val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            return when (LocalMicTriggerPolicy.evaluate(
                mode = mode,
                consent = consent,
                modelInstalled = modelInstalled,
                hasPermission = hasPermission,
                meetingCaptureRunning = meetingCaptureRunning,
                microphoneMuted = audioManager?.isMicrophoneMute == true,
                capabilityAvailable = true,
            )) {
                LocalMicTriggerGate.READY -> null
                LocalMicTriggerGate.MODE_AUTO_DISABLED -> "当前为自动模式，未启用语音触发"
                LocalMicTriggerGate.CONSENT_REQUIRED -> "请先确认本地麦克风触发授权"
                LocalMicTriggerGate.MODEL_MISSING -> "未安装本地离线模型，请使用立即回答按钮"
                LocalMicTriggerGate.PERMISSION_MISSING -> "未授予麦克风权限，请使用立即回答按钮"
                LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT -> "会议音频采集中，不能同时占用麦克风，已降级为立即回答按钮"
                LocalMicTriggerGate.MICROPHONE_MUTED -> "麦克风已静音，已降级为立即回答按钮"
                LocalMicTriggerGate.CAPABILITY_MISSING -> "当前设备不支持本地麦克风触发，请使用立即回答按钮"
            }
        }
    }
}
