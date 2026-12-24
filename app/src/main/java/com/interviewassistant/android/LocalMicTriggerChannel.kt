package com.interviewassistant.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat

/** Pure gating for the opt-in local microphone trigger channel (default OFF, explicit consent). */
internal enum class LocalMicTriggerGate {
    READY,
    MODE_AUTO_DISABLED,
    CONSENT_REQUIRED,
    FOREGROUND_REQUIRED,
    MODEL_MISSING,
    PERMISSION_MISSING,
    MEETING_CAPTURE_CONFLICT,
    MICROPHONE_MUTED,
    CAPABILITY_MISSING,
}

/** Input route seen from AudioRecord.routedDevice; used to stop safely when headsets switch. */
internal enum class LocalMicInputRoute(val label: String) {
    BUILTIN("内置麦克风"),
    WIRED_HEADSET("有线耳机麦克风"),
    BLUETOOTH_HEADSET("蓝牙耳机麦克风"),
    USB_HEADSET("USB 耳机麦克风"),
    USB_MIC("USB 麦克风"),
    OTHER("其他输入设备"),
    UNKNOWN("默认输入"),
}

/** Pure mapping from AudioDeviceInfo.TYPE_* so input-route behavior is JVM-testable. */
internal fun localMicInputRouteForType(type: Int?): LocalMicInputRoute = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> LocalMicInputRoute.BUILTIN
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> LocalMicInputRoute.WIRED_HEADSET
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> LocalMicInputRoute.BLUETOOTH_HEADSET
    AudioDeviceInfo.TYPE_USB_HEADSET -> LocalMicInputRoute.USB_HEADSET
    AudioDeviceInfo.TYPE_USB_DEVICE -> LocalMicInputRoute.USB_MIC
    null -> LocalMicInputRoute.UNKNOWN
    else -> LocalMicInputRoute.OTHER
}

/**
 * Tracks AudioRecord session ids opened by this app so transient in-app capture (local mic trigger,
 * calibration, mock interview, voiceprint enrollment) is never mistaken for another app occupying
 * the microphone. Thread-safe and ignores invalid/non-positive session ids.
 */
internal object AppAudioSessionRegistry {
    private val sessions = mutableSetOf<Int>()
    private val lock = Any()

    fun register(sessionId: Int) {
        if (sessionId <= 0) return
        synchronized(lock) { sessions += sessionId }
    }

    fun unregister(sessionId: Int) {
        if (sessionId <= 0) return
        synchronized(lock) { sessions -= sessionId }
    }

    fun snapshot(): Set<Int> = synchronized(lock) { sessions.toSet() }

    fun clearForTest() = synchronized(lock) { sessions.clear() }
}

/** Content-free classification of why local microphone capture must yield to another capture. */
internal enum class MicConflictKind {
    NONE,
    COMMUNICATION_MEETING,
    OTHER_ACTIVE_MIC,
}

/** Content-free conflict attribution: never contains package names, status text, or audio data. */
internal data class MicConflictSnapshot(
    val kind: MicConflictKind = MicConflictKind.NONE,
    val audioSource: Int = -1,
    val audioSessionId: Int = 0,
    val audioMode: Int = AudioManager.MODE_NORMAL,
) {
    fun diagnosticTag(): String = when (kind) {
        MicConflictKind.NONE -> ""
        MicConflictKind.COMMUNICATION_MEETING -> "conflict_comm_src${audioSource}_mode${audioMode}"
        MicConflictKind.OTHER_ACTIVE_MIC -> "conflict_mic_src${audioSource}_mode${audioMode}"
    }
}

/** Tiny JVM-testable projection of AudioRecordingConfiguration for conflict classification. */
internal data class ActiveRecordingSnapshot(
    val source: Int,
    val sessionId: Int,
    val isClientSilenced: Boolean,
)

internal object LocalMicTriggerPolicy {
    fun evaluate(
        mode: SpokenTriggerMode,
        consent: Boolean,
        modelInstalled: Boolean,
        hasPermission: Boolean,
        meetingMicrophoneInUse: Boolean,
        microphoneMuted: Boolean,
        capabilityAvailable: Boolean,
        appInForeground: Boolean = true,
    ): LocalMicTriggerGate = when {
        !SpokenTriggerModePolicy.shouldUseSpokenTriggers(mode) -> LocalMicTriggerGate.MODE_AUTO_DISABLED
        !consent -> LocalMicTriggerGate.CONSENT_REQUIRED
        !capabilityAvailable -> LocalMicTriggerGate.CAPABILITY_MISSING
        // No microphone foreground-service type is declared: capture must never run hidden in background.
        !appInForeground -> LocalMicTriggerGate.FOREGROUND_REQUIRED
        !hasPermission -> LocalMicTriggerGate.PERMISSION_MISSING
        !modelInstalled -> LocalMicTriggerGate.MODEL_MISSING
        // Only another app actually capturing the meeting microphone is a conflict. Internal
        // playback capture (REMOTE_SUBMIX/media projection) does not occupy the microphone.
        meetingMicrophoneInUse -> LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT
        microphoneMuted -> LocalMicTriggerGate.MICROPHONE_MUTED
        else -> LocalMicTriggerGate.READY
    }
}

/** Injectable capture boundary so production concurrency/cancellation is testable on the JVM. */
internal interface LocalMicCapture {
    /** AudioRecord session id so active-recording checks can ignore this channel's own capture. */
    val audioSessionId: Int get() = 0
    fun startRecording()
    fun read(samples: ShortArray, offset: Int, length: Int): Int
    fun interrupt()
    fun release()
    /** Actual routed input device; UNKNOWN keeps older/fake captures compatible. */
    fun routedInputRoute(): LocalMicInputRoute = LocalMicInputRoute.UNKNOWN
}

internal sealed interface LocalMicCaptureResult {
    data class Ready(val capture: LocalMicCapture) : LocalMicCaptureResult
    data class Unavailable(val status: String) : LocalMicCaptureResult
}

private object LocalMicTriggerAdmission {
    private val lock = Any()
    private var owner: LocalMicTriggerChannel? = null

    fun acquire(channel: LocalMicTriggerChannel): Boolean = synchronized(lock) {
        val current = owner
        if (current == null || current === channel) {
            owner = channel
            true
        } else {
            false
        }
    }

    fun release(channel: LocalMicTriggerChannel) = synchronized(lock) {
        if (owner === channel) owner = null
    }
}

/**
 * LIVE-19 optional local-mic trigger channel.
 *
 * - Requires explicit consent, a granted runtime permission, an unmuted microphone, an installed
 *   on-device model, and no other app currently occupying the meeting microphone. Internal playback
 *   capture does not occupy the microphone and is therefore not treated as a conflict.
 * - Captures 16 kHz mono PCM in memory only, segments with [SpeechSegmenter] and decodes with the
 *   installed on-device model. Audio is never written to disk, logged, or uploaded.
 * - Stop requests are non-blocking and never close a decoder while decode() is running. The decoder
 *   closes itself on its owning worker only after an in-flight decode returns; until both capture and
 *   decoder workers have confirmed exit, re-entry is refused and late results/callbacks are dropped.
 * - Any conflict/mute/missing capability stops capture and reports a warning so the UI falls back
 *   to the standalone immediate-answer button.
 */
internal class LocalMicTriggerChannel(
    private val openDecoder: (() -> OfflineSpeechDecoder)?,
    private val openCapture: () -> LocalMicCaptureResult,
    private val permissionGranted: () -> Boolean = { true },
    private val meetingMicrophoneInUse: (Int) -> Boolean = { false },
    private val microphoneMuted: () -> Boolean = { false },
    private val conflictDetector: ((Int) -> MicConflictSnapshot)? = null,
    private val onStatus: (String) -> Unit,
    private val onUtterance: (String) -> Unit,
    private val onExited: () -> Unit = {},
) {
    private fun detectConflict(ownAudioSessionId: Int): MicConflictSnapshot {
        conflictDetector?.let { return it(ownAudioSessionId) }
        // Backward-compatible fallback for injected meetingMicrophoneInUse lambdas/tests.
        return if (meetingMicrophoneInUse(ownAudioSessionId)) {
            MicConflictSnapshot(MicConflictKind.OTHER_ACTIVE_MIC)
        } else {
            MicConflictSnapshot()
        }
    }
    private enum class State { IDLE, RUNNING, STOPPING }

    private val lock = java.lang.Object()
    private val captureLifecycleLock = java.lang.Object()
    private val segments = ArrayDeque<Pair<ByteArray, Boolean>>()
    @Volatile private var state = State.IDLE
    @Volatile private var activeGeneration = 0L
    private var generationCounter = 0L
    private var aliveWorkers = 0
    private var capture: LocalMicCapture? = null
    private var captureReleased = true
    private var readerThread: Thread? = null
    private var decoderThread: Thread? = null

    /**
     * Starts capture and decoding. Never blocks waiting for a previous session: while the previous
     * decoder is still returning from decode(), start() returns false with a retry warning.
     */
    fun start(): Boolean {
        var interruptAfterLock: LocalMicCapture? = null
        var startedOk = false
        synchronized(lock) {
            if (state == State.RUNNING) return true
            if (state == State.STOPPING || aliveWorkers > 0) {
                onStatus("上一次本地麦克风触发正在安全退出，请稍后重试；仍可使用立即回答按钮")
                return false
            }
            if (!LocalMicTriggerAdmission.acquire(this)) {
                onStatus("上一次本地麦克风触发正在安全退出，请稍后重试；仍可使用立即回答按钮")
                return false
            }
            val conflict = detectConflict(0)
            val failure = when {
                openDecoder == null -> "本地麦克风触发不可用：未安装本地离线模型，请使用立即回答按钮"
                !permissionGranted() -> "未授予麦克风权限，已使用立即回答按钮"
                conflict.kind == MicConflictKind.COMMUNICATION_MEETING ->
                    "当前正在通话或会议中，为避免影响对方听见你的声音，本地麦克风触发已自动避让，请使用立即回答按钮"
                conflict.kind != MicConflictKind.NONE ->
                    "检测到其他应用正在占用麦克风（会议麦克风冲突），已降级为立即回答按钮"
                microphoneMuted() -> "麦克风已静音，已降级为立即回答按钮"
                else -> null
            }
            if (failure != null) {
                LocalMicTriggerAdmission.release(this)
                onStatus(failure)
                return false
            }
            val captureResult = runCatching { openCapture() }.getOrElse {
                LocalMicCaptureResult.Unavailable("无法占用麦克风，已降级为立即回答按钮")
            }
            if (captureResult is LocalMicCaptureResult.Unavailable) {
                LocalMicTriggerAdmission.release(this)
                onStatus(captureResult.status)
                return false
            }
            val newCapture = (captureResult as LocalMicCaptureResult.Ready).capture
            val generation = ++generationCounter
            activeGeneration = generation
            capture = newCapture
            synchronized(captureLifecycleLock) { captureReleased = false }
            clearSegmentsLocked()
            val reader = Thread({ readLoop(newCapture, generation) }, "LocalMicTriggerCapture").apply {
                isDaemon = true
            }
            val decoder = Thread({ decodeLoop(generation) }, "LocalMicTriggerDecode").apply {
                isDaemon = true
            }
            readerThread = reader
            decoderThread = decoder
            aliveWorkers = 2
            state = State.RUNNING
            var startedWorkers = 0
            try {
                reader.start()
                startedWorkers = 1
                decoder.start()
                startedWorkers = 2
            } catch (_: Throwable) {
                aliveWorkers = startedWorkers
            }
            if (startedWorkers < 2) {
                clearSegmentsLocked()
                if (startedWorkers == 0) {
                    releaseCaptureWithoutWorkerLocked(newCapture)
                    capture = null
                    activeGeneration = 0L
                    aliveWorkers = 0
                    readerThread = null
                    decoderThread = null
                    state = State.IDLE
                    LocalMicTriggerAdmission.release(this)
                    onStatus("无法启动本地麦克风触发，请使用立即回答按钮")
                    return false
                }
                state = State.STOPPING
                interruptAfterLock = newCapture
                onStatus("无法启动本地麦克风触发，已使用立即回答按钮")
            } else {
                startedOk = true
                onStatus("本地麦克风触发已开启：音频仅在本机内存处理，不上传不保存")
            }
        }
        interruptAfterLock?.let(::interruptCapture)
        return startedOk
    }

    private fun readLoop(input: LocalMicCapture, generation: Long) {
        val segmenter = SpeechSegmenter { segment ->
            var accepted = false
            synchronized(lock) {
                if (isActiveLocked(generation) && segments.size < MAX_PENDING) {
                    segments.addLast(segment.pcm to segment.continuation)
                    accepted = true
                }
            }
            if (!accepted) segment.pcm.fill(0)
        }
        val samples = ShortArray(CHUNK_SAMPLES)
        try {
            // Serialize startRecording() with stop()/release() and never start a microphone
            // after the session was already stopped.
            if (!isActive(generation)) return
            synchronized(captureLifecycleLock) {
                if (!captureReleased && state == State.RUNNING && activeGeneration == generation) {
                    input.startRecording()
                }
            }
            var establishedRoute: LocalMicInputRoute? = null
            while (isActive(generation)) {
                val conflict = detectConflict(input.audioSessionId)
                if (conflict.kind != MicConflictKind.NONE) {
                    requestStopInternal(
                        generation = generation,
                        status = if (conflict.kind == MicConflictKind.COMMUNICATION_MEETING) {
                            "检测到通话或会议正在使用麦克风，为避免影响对方听见你的声音，已停止本地麦克风并降级为立即回答按钮"
                        } else {
                            "检测到其他应用正在占用麦克风（会议麦克风冲突），已停止本地麦克风并降级为立即回答按钮"
                        },
                    )
                    return
                }
                if (microphoneMuted()) {
                    requestStopInternal(generation, "麦克风已静音，已停止本地麦克风并降级为立即回答按钮")
                    return
                }
                val route = input.routedInputRoute()
                if (route != LocalMicInputRoute.UNKNOWN) {
                    val previous = establishedRoute
                    if (previous == null) {
                        establishedRoute = route
                    } else if (previous != route) {
                        // Plugging/unplugging a headset or switching Bluetooth SCO changes the real
                        // input route mid-session: stop safely instead of capturing from a surprise mic.
                        requestStopInternal(
                            generation,
                            "检测到输入设备已切换（${previous.label} → ${route.label}），已安全停止本地麦克风并降级为立即回答按钮",
                        )
                        return
                    }
                }
                val count = input.read(samples, 0, samples.size)
                if (!isActive(generation)) break
                if (count < 0) {
                    requestStopInternal(generation, "本地麦克风触发中断，已降级为立即回答按钮")
                    return
                }
                if (count == 0) continue
                segmenter.accept(samples, count)
                synchronized(lock) {
                    if (isActiveLocked(generation)) lock.notifyAll()
                }
            }
        } catch (_: Exception) {
            requestStopInternal(generation, "本地麦克风触发中断，已降级为立即回答按钮")
        } finally {
            samples.fill(0)
            segmenter.clear()
            releaseCaptureOnce(input)
            onWorkerExited(generation)
        }
    }

    private fun decodeLoop(generation: Long) {
        var opened: OfflineSpeechDecoder? = null
        try {
            if (!isActive(generation)) return
            val decoder = runCatching { openDecoder?.invoke() }.getOrNull()
            opened = decoder
            if (decoder == null) {
                if (isActive(generation)) {
                    requestStopInternal(generation, "本地离线识别不可用，请使用立即回答按钮")
                }
                return
            }
            var utterance = ""
            while (true) {
                val next = synchronized(lock) {
                    if (!isActiveLocked(generation)) return@synchronized null
                    while (segments.isEmpty() && isActiveLocked(generation)) {
                        runCatching { lock.wait(250) }
                    }
                    if (!isActiveLocked(generation)) null else segments.removeFirstOrNull()
                } ?: break
                val text: String
                try {
                    if (!isActive(generation)) break
                    text = if (next.first.isEmpty()) "" else runCatching { decoder.decode(next.first) }.getOrDefault("")
                } finally {
                    // The PCM buffer stays owned by this worker until native decode returns; wipe it
                    // immediately afterwards even when a stop was requested during decode().
                    next.first.fill(0)
                }
                if (!isActive(generation)) break
                utterance = mergeOfflineAsrText(utterance, text)
                if (!next.second) {
                    val finalized = utterance
                    utterance = ""
                    if (finalized.isNotBlank()) {
                        synchronized(lock) {
                            if (isActiveLocked(generation)) onUtterance(finalized)
                        }
                    }
                }
            }
        } finally {
            if (opened != null) runCatching { opened.close() }
            onWorkerExited(generation)
        }
    }

    /** Requests stop without joining workers or closing a decoder during decode(). */
    fun stop(notify: Boolean = true) {
        var interruptAfterLock: LocalMicCapture? = null
        synchronized(lock) {
            when (state) {
                State.RUNNING -> {
                    state = State.STOPPING
                    clearSegmentsLocked()
                    if (notify) onStatus("本地麦克风触发已关闭")
                    interruptAfterLock = capture
                    lock.notifyAll()
                }
                State.IDLE -> if (notify) onStatus("本地麦克风触发已关闭")
                State.STOPPING -> Unit
            }
        }
        interruptAfterLock?.let(::interruptCapture)
    }

    private fun requestStopInternal(generation: Long? = null, status: String? = null) {
        var interruptAfterLock: LocalMicCapture? = null
        synchronized(lock) {
            if (generation != null && activeGeneration != generation) return
            if (state != State.RUNNING) return
            state = State.STOPPING
            clearSegmentsLocked()
            if (status != null) onStatus(status)
            interruptAfterLock = capture
            lock.notifyAll()
        }
        interruptAfterLock?.let(::interruptCapture)
    }

    private fun clearSegmentsLocked() {
        while (segments.isNotEmpty()) {
            segments.removeFirst().first.fill(0)
        }
    }

    private fun interruptCapture(target: LocalMicCapture) {
        synchronized(captureLifecycleLock) {
            if (!captureReleased) runCatching { target.interrupt() }
        }
    }

    private fun releaseCaptureOnce(input: LocalMicCapture) {
        synchronized(captureLifecycleLock) {
            if (!captureReleased) {
                runCatching { input.interrupt() }
                runCatching { input.release() }
                captureReleased = true
            }
        }
        synchronized(lock) {
            if (capture === input) capture = null
        }
    }

    private fun releaseCaptureWithoutWorkerLocked(input: LocalMicCapture) {
        synchronized(captureLifecycleLock) {
            if (!captureReleased) {
                runCatching { input.release() }
                captureReleased = true
            }
        }
    }

    private fun onWorkerExited(generation: Long) {
        var confirmedExit = false
        synchronized(lock) {
            if (generation != activeGeneration) return
            if (aliveWorkers > 0) aliveWorkers--
            if (aliveWorkers == 0) {
                clearSegmentsLocked()
                readerThread = null
                decoderThread = null
                capture = null
                activeGeneration = 0L
                state = State.IDLE
                confirmedExit = true
            }
            lock.notifyAll()
        }
        if (confirmedExit) {
            LocalMicTriggerAdmission.release(this)
            onExited()
        }
    }

    private fun isActive(generation: Long): Boolean = synchronized(lock) { isActiveLocked(generation) }

    private fun isActiveLocked(generation: Long): Boolean =
        state == State.RUNNING && activeGeneration == generation

    internal fun isRunning(): Boolean = synchronized(lock) { state == State.RUNNING }

    internal fun isExiting(): Boolean = synchronized(lock) { state == State.STOPPING }

    internal fun hasExited(): Boolean = synchronized(lock) {
        state == State.IDLE && aliveWorkers == 0
    }

    /** Test-only bounded wait that never waits on itself from a capture/decoder worker. */
    internal fun awaitExitedForTest(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (state != State.IDLE || aliveWorkers != 0) {
                val current = Thread.currentThread()
                if (current === readerThread || current === decoderThread) return false
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return false
                runCatching { lock.wait(remaining) }
            }
            return true
        }
    }

    internal companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 1_600
        const val MAX_PENDING = 16

        /** Production factory: wires Android AudioRecord and permission/meeting checks into the channel. */
        fun create(
            context: Context,
            openDecoder: (() -> OfflineSpeechDecoder)?,
            onStatus: (String) -> Unit,
            onUtterance: (String) -> Unit,
            onExited: () -> Unit = {},
        ): LocalMicTriggerChannel {
            val appContext = context.applicationContext ?: context
            val audioManager = appContext.getSystemService(AudioManager::class.java)
            return LocalMicTriggerChannel(
                openDecoder = openDecoder,
                openCapture = { createAndroidCapture(appContext) },
                permissionGranted = {
                    ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED
                },
                meetingMicrophoneInUse = { ownSessionId -> isMeetingMicrophoneInUse(appContext, ownSessionId) },
                microphoneMuted = { audioManager?.isMicrophoneMute == true },
                conflictDetector = { ownSessionId -> detectMicrophoneConflict(appContext, ownSessionId) },
                onStatus = onStatus,
                onUtterance = onUtterance,
                onExited = onExited,
            )
        }

        /**
         * Returns true only when another app is actively recording from the microphone. Internal
         * playback capture (AudioPlaybackCapture / REMOTE_SUBMIX) is not a microphone capture, and
         * this channel's own AudioRecord is excluded by its audio session id. On Android < 10 the
         * active recording list is unavailable, so only permission/mute checks apply.
         */
        fun isMeetingMicrophoneInUse(context: Context, ownAudioSessionId: Int = 0): Boolean =
            detectMicrophoneConflict(context, ownAudioSessionId).kind != MicConflictKind.NONE

        /**
         * Attributes an active microphone conflict without leaking package names or audio data.
         * Silenced clients and this app's own AudioRecord sessions are ignored. On Android < 10 the
         * active recording list is unavailable, so no conflict is reported.
         */
        fun detectMicrophoneConflict(context: Context, ownAudioSessionId: Int = 0): MicConflictSnapshot {
            val appContext = context.applicationContext ?: context
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return MicConflictSnapshot()
            val audioManager = appContext.getSystemService(AudioManager::class.java) ?: return MicConflictSnapshot()
            return runCatching {
                val audioMode = audioManager.mode
                val recordings = audioManager.activeRecordingConfigurations.map { config ->
                    ActiveRecordingSnapshot(
                        source = config.clientAudioSource,
                        sessionId = config.clientAudioSessionId,
                        isClientSilenced = config.isClientSilenced,
                    )
                }
                classifyMicrophoneConflict(
                    recordings = recordings,
                    ownAudioSessionId = ownAudioSessionId,
                    audioMode = audioMode,
                    ownAppSessionIds = AppAudioSessionRegistry.snapshot(),
                )
            }.getOrDefault(MicConflictSnapshot())
        }

        /**
         * Pure classifier behind [detectMicrophoneConflict]. A communication source or an in-call /
         * in-communication audio mode yields safely to an active call/meeting; any other non-own
         * microphone capture is a generic active-mic conflict.
         */
        internal fun classifyMicrophoneConflict(
            recordings: List<ActiveRecordingSnapshot>,
            ownAudioSessionId: Int,
            audioMode: Int,
            ownAppSessionIds: Set<Int> = emptySet(),
        ): MicConflictSnapshot {
            val active = recordings.filter { recording ->
                isOtherAppMicrophoneRecording(
                    source = recording.source,
                    recordingSessionId = recording.sessionId,
                    ownAudioSessionId = ownAudioSessionId,
                    isClientSilenced = recording.isClientSilenced,
                    ownAppSessionIds = ownAppSessionIds,
                )
            }
            if (active.isEmpty()) return MicConflictSnapshot()
            val communicationSource = active.firstOrNull {
                it.source == MediaRecorder.AudioSource.VOICE_COMMUNICATION
            }
            val communicationMode = audioMode == AudioManager.MODE_IN_COMMUNICATION ||
                audioMode == AudioManager.MODE_IN_CALL
            if (communicationSource != null || communicationMode) {
                val attributed = communicationSource ?: active.first()
                return MicConflictSnapshot(
                    kind = MicConflictKind.COMMUNICATION_MEETING,
                    audioSource = attributed.source,
                    audioSessionId = attributed.sessionId,
                    audioMode = audioMode,
                )
            }
            val attributed = active.first()
            return MicConflictSnapshot(
                kind = MicConflictKind.OTHER_ACTIVE_MIC,
                audioSource = attributed.source,
                audioSessionId = attributed.sessionId,
                audioMode = audioMode,
            )
        }

        /**
         * Pure rule behind conflict detection: only another app's microphone-source capture
         * conflicts. Playback capture (REMOTE_SUBMIX/media projection), silenced clients, and this
         * app's own AudioRecord sessions are never treated as a meeting-microphone conflict.
         */
        internal fun isOtherAppMicrophoneRecording(
            source: Int,
            recordingSessionId: Int,
            ownAudioSessionId: Int,
            isClientSilenced: Boolean = false,
            ownAppSessionIds: Set<Int> = emptySet(),
        ): Boolean {
            if (isClientSilenced) return false
            if (recordingSessionId != 0 &&
                (recordingSessionId == ownAudioSessionId || recordingSessionId in ownAppSessionIds)
            ) {
                return false
            }
            return source == MediaRecorder.AudioSource.MIC ||
                source == MediaRecorder.AudioSource.VOICE_RECOGNITION ||
                source == MediaRecorder.AudioSource.VOICE_COMMUNICATION ||
                source == MediaRecorder.AudioSource.CAMCORDER ||
                source == MediaRecorder.AudioSource.UNPROCESSED
        }

        private fun createAndroidCapture(context: Context): LocalMicCaptureResult {
            val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                return LocalMicCaptureResult.Unavailable("未授予麦克风权限，请使用立即回答按钮")
            }
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) {
                return LocalMicCaptureResult.Unavailable("当前设备不支持本地麦克风触发，请使用立即回答按钮")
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
                return LocalMicCaptureResult.Unavailable("无法占用麦克风，已降级为立即回答按钮")
            }
            return LocalMicCaptureResult.Ready(AudioRecordCapture(record))
        }

        /**
         * Checks the preconditions that do not require capturing audio. Returns null when ready,
         * otherwise a user-facing warning that should also degrade to the immediate-answer button.
         */
        fun readinessWarning(
            context: Context,
            mode: SpokenTriggerMode,
            consent: Boolean,
            modelInstalled: Boolean,
            meetingMicrophoneConflict: Boolean,
            appInForeground: Boolean = true,
            conflictKind: MicConflictKind = MicConflictKind.NONE,
        ): String? {
            val audioManager = context.getSystemService(AudioManager::class.java)
            val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            return when (LocalMicTriggerPolicy.evaluate(
                mode = mode,
                consent = consent,
                modelInstalled = modelInstalled,
                hasPermission = hasPermission,
                meetingMicrophoneInUse = meetingMicrophoneConflict,
                microphoneMuted = audioManager?.isMicrophoneMute == true,
                capabilityAvailable = true,
                appInForeground = appInForeground,
            )) {
                LocalMicTriggerGate.READY -> null
                LocalMicTriggerGate.MODE_AUTO_DISABLED -> "当前为自动模式，未启用语音触发"
                LocalMicTriggerGate.CONSENT_REQUIRED -> "请先确认本地麦克风触发授权"
                LocalMicTriggerGate.FOREGROUND_REQUIRED -> "应用不在前台，本地麦克风触发已暂停（未声明麦克风前台服务）；请返回应用后重试；仍可使用立即回答按钮"
                LocalMicTriggerGate.MODEL_MISSING -> "未安装本地离线模型，请使用立即回答按钮"
                LocalMicTriggerGate.PERMISSION_MISSING -> "未授予麦克风权限，请使用立即回答按钮"
                LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT ->
                    if (conflictKind == MicConflictKind.COMMUNICATION_MEETING) {
                        "当前正在通话或会议中，为避免影响对方听见你的声音，本地麦克风触发已自动避让，请使用立即回答按钮"
                    } else {
                        "检测到其他应用正在占用麦克风（会议麦克风冲突），已降级为立即回答按钮"
                    }
                LocalMicTriggerGate.MICROPHONE_MUTED -> "麦克风已静音，已降级为立即回答按钮"
                LocalMicTriggerGate.CAPABILITY_MISSING -> "当前设备不支持本地麦克风触发，请使用立即回答按钮"
            }
        }
    }
}

private class AudioRecordCapture(private val record: AudioRecord) : LocalMicCapture {
    private val sessionId: Int = record.audioSessionId

    init {
        AppAudioSessionRegistry.register(sessionId)
    }

    override val audioSessionId: Int get() = sessionId

    override fun startRecording() = record.startRecording()

    override fun read(samples: ShortArray, offset: Int, length: Int): Int =
        record.read(samples, offset, length, AudioRecord.READ_BLOCKING)

    override fun routedInputRoute(): LocalMicInputRoute =
        localMicInputRouteForType(record.routedDevice?.type)

    override fun interrupt() {
        runCatching { record.stop() }
    }

    override fun release() {
        runCatching { record.release() }
        AppAudioSessionRegistry.unregister(sessionId)
    }
}
