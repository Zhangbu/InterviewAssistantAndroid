package com.interviewassistant.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Arrays
import kotlin.math.abs

internal enum class VoiceprintNoticeKind {
    NONE,
    ENROLLING_PROMPT,
    ENROLLED_SUCCESS,
    SESSION_CONFIRMED,
    CLEARED_SUCCESS,
    CANCELLED,
    CLEAR_FAILED_RETRYABLE,
    CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE,
    ENROLL_BLOCKED_CAPTURE_ACTIVE,
    ENROLL_PERMISSION_DENIED,
    ENROLL_INSUFFICIENT_SPEECH,
    ENROLL_SAVE_FAILED,
    ENROLL_RECORD_FAILED,
}

internal data class VoiceprintUiState(
    val enrolled: Boolean = false,
    val awaitingRestartConfirmation: Boolean = false,
    val storedProfileVoicedMillis: Int = 0,
    val skipSelfSpeech: Boolean = false,
    val pendingDelete: Boolean = false,
    val clearFailed: Boolean = false,
    val clearStatePersistFailed: Boolean = false,
    val enrolledAtEpochMs: Long = 0L,
    val enrolledVoicedMillis: Int = 0,
    val enrolling: Boolean = false,
    val enrollmentProgress: Float = 0f,
    val audioLevel: Float = 0f,
    val noticeKind: VoiceprintNoticeKind = VoiceprintNoticeKind.NONE,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * Local-only voiceprint profile store (ASR-07).
 *
 * Privacy boundaries:
 * - Stored strictly under `context.noBackupFilesDir/voiceprint/` so it is never backed up to cloud.
 * - Stores ONLY compact numeric acoustic statistics (JSON), never raw PCM or WAV recordings.
 * - Supports verified one-tap deletion and explicit failure reporting.
 */
internal class VoiceprintStore(
    private val storageDir: File,
    private val deleteFile: (File) -> Boolean = { it.delete() },
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, STORAGE_DIR))

    private val profileFile: File get() = File(storageDir, PROFILE_FILE)
    private val tempFile: File get() = File(storageDir, "$PROFILE_FILE.tmp")

    fun hasProfileFile(): Boolean = profileFile.exists()

    fun load(): VoiceprintProfile? {
        if (!profileFile.isFile) return null
        return runCatching {
            val json = JSONObject(profileFile.readText(StandardCharsets.UTF_8))
            val version = json.optInt("version", -1)
            if (version != VoiceprintProfile.PROFILE_VERSION) return null
            val meanArr = json.getJSONArray("featureMean")
            val stdArr = json.getJSONArray("featureStd")
            if (meanArr.length() != SpeakerVoiceprintEngine.FEATURE_DIM ||
                stdArr.length() != SpeakerVoiceprintEngine.FEATURE_DIM
            ) {
                return null
            }
            VoiceprintProfile(
                version = version,
                enrolledAtEpochMs = json.optLong("enrolledAtEpochMs", 0L),
                voicedMillis = json.optInt("voicedMillis", 0),
                featureMean = FloatArray(meanArr.length()) { meanArr.getDouble(it).toFloat() },
                featureStd = FloatArray(stdArr.length()) { stdArr.getDouble(it).toFloat() },
                medianPitchHz = json.optDouble("medianPitchHz", 0.0).toFloat(),
                pitchIqrHz = json.optDouble("pitchIqrHz", 0.0).toFloat(),
            )
        }.getOrNull()
    }

    fun save(profile: VoiceprintProfile): Result<Unit> = runCatching {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            error("Unable to create local voiceprint directory")
        }
        val payload = JSONObject().apply {
            put("version", profile.version)
            put("enrolledAtEpochMs", profile.enrolledAtEpochMs)
            put("voicedMillis", profile.voicedMillis)
            put("featureMean", JSONArray().apply { profile.featureMean.forEach { put(it.toDouble()) } })
            put("featureStd", JSONArray().apply { profile.featureStd.forEach { put(it.toDouble()) } })
            put("medianPitchHz", profile.medianPitchHz.toDouble())
            put("pitchIqrHz", profile.pitchIqrHz.toDouble())
        }.toString(2).toByteArray(StandardCharsets.UTF_8)

        FileOutputStream(tempFile).use { output ->
            output.write(payload)
            output.flush()
            output.fd.sync()
        }
        try {
            Files.move(
                tempFile.toPath(),
                profileFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                tempFile.toPath(),
                profileFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        Unit
    }.onFailure {
        runCatching { if (tempFile.exists()) deleteFile(tempFile) }
    }

    /**
     * Returns true ONLY when both profile and temporary files no longer exist on disk.
     * Never silently swallows deletion failures.
     */
    fun clear(): Boolean {
        val tempCleared = !tempFile.exists() || (runCatching { deleteFile(tempFile) }.getOrDefault(false) && !tempFile.exists())
        val profileCleared = !profileFile.exists() || (runCatching { deleteFile(profileFile) }.getOrDefault(false) && !profileFile.exists())
        return tempCleared && profileCleared
    }

    companion object {
        const val STORAGE_DIR: String = "voiceprint"
        const val PROFILE_FILE: String = "profile_v1.json"
    }
}

/**
 * Manages optional local voiceprint enrollment, verified deletion with checked persistence,
 * fail-closed startup (stored profiles remain disabled across restarts until explicitly confirmed
 * or re-enrolled), preference toggle (skipSelfSpeech defaults to false), and real-time classification.
 * Never persists raw recordings and always wipes transient enrollment PCM arrays in `finally`.
 */
internal class VoiceprintController(
    private val store: VoiceprintStore,
    private val readSkipSelfPref: () -> Boolean,
    private val writeSkipSelfPref: (Boolean) -> Unit,
    private val readPendingDeletePref: () -> Boolean = { false },
    private val writePendingDeletePref: (Boolean) -> Boolean = { true },
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val stateLock = Any()
    private var mutationGeneration = 0L
    private var activeEnrollmentGeneration: Long? = null

    @Volatile
    private var activeProfile: VoiceprintProfile? = null
    private var stagedSavedProfile: VoiceprintProfile? = null

    @Volatile
    private var activeRecorder: AudioRecord? = null

    private val _state: MutableStateFlow<VoiceprintUiState>
    val state: StateFlow<VoiceprintUiState> get() = _state.asStateFlow()

    init {
        // Fail-closed privacy invariant: never auto-activate a stored voiceprint on startup,
        // even if both deletion-marker persistence and file deletion previously failed.
        activeProfile = null
        val pendingDeleteOnStart = runCatching { readPendingDeletePref() }.getOrDefault(true)
        val initialPendingDelete: Boolean
        val initialClearFailed: Boolean
        val initialClearStatePersistFailed: Boolean
        val initialAwaitingConfirmation: Boolean
        val initialStoredVoicedMs: Int
        val initialNotice: VoiceprintNoticeKind
        val initialError: String?
        if (pendingDeleteOnStart) {
            stagedSavedProfile = null
            initialAwaitingConfirmation = false
            initialStoredVoicedMs = 0
            val cleaned = store.clear()
            if (cleaned) {
                val markerCleared = runCatching { writePendingDeletePref(false) }.getOrDefault(false)
                if (markerCleared) {
                    initialPendingDelete = false
                    initialClearFailed = false
                    initialClearStatePersistFailed = false
                    initialNotice = VoiceprintNoticeKind.NONE
                    initialError = null
                } else {
                    initialPendingDelete = true
                    initialClearFailed = true
                    initialClearStatePersistFailed = true
                    initialNotice = VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE
                    initialError = CLEAR_AND_STATE_SAVE_FAILED_MESSAGE
                }
            } else {
                initialPendingDelete = true
                initialClearFailed = true
                initialClearStatePersistFailed = false
                initialNotice = VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE
                initialError = CLEAR_FAILED_MESSAGE
            }
        } else {
            val stored = store.load()
            stagedSavedProfile = stored
            initialAwaitingConfirmation = stored != null
            initialStoredVoicedMs = stored?.voicedMillis ?: 0
            initialPendingDelete = false
            initialClearFailed = false
            initialClearStatePersistFailed = false
            initialNotice = VoiceprintNoticeKind.NONE
            initialError = null
        }

        _state = MutableStateFlow(
            VoiceprintUiState(
                enrolled = false,
                awaitingRestartConfirmation = initialAwaitingConfirmation,
                storedProfileVoicedMillis = initialStoredVoicedMs,
                skipSelfSpeech = readSkipSelfPref(),
                pendingDelete = initialPendingDelete,
                clearFailed = initialClearFailed,
                clearStatePersistFailed = initialClearStatePersistFailed,
                enrolledAtEpochMs = 0L,
                enrolledVoicedMillis = 0,
                noticeKind = initialNotice,
                errorMessage = initialError,
            ),
        )
    }

    fun isEnrolled(): Boolean = synchronized(stateLock) { activeProfile != null }

    fun isAwaitingRestartConfirmation(): Boolean = synchronized(stateLock) {
        stagedSavedProfile != null && activeProfile == null && !_state.value.pendingDelete && !_state.value.clearFailed
    }

    fun isPendingDelete(): Boolean = synchronized(stateLock) { _state.value.pendingDelete }

    fun shouldSkipSelfSpeech(): Boolean = synchronized(stateLock) {
        activeProfile != null && !_state.value.pendingDelete && !_state.value.clearFailed && _state.value.skipSelfSpeech
    }

    /**
     * Explicitly activates a stored on-device voiceprint for the current session after restart.
     * Never called automatically; rejected if deletion is pending or failed.
     */
    fun confirmStoredVoiceprintForSession(): Boolean = synchronized(stateLock) {
        if (_state.value.pendingDelete || _state.value.clearFailed || _state.value.enrolling) return false
        val stored = stagedSavedProfile ?: return false
        mutationGeneration++
        activeProfile = stored
        stagedSavedProfile = null
        _state.value = _state.value.copy(
            enrolled = true,
            awaitingRestartConfirmation = false,
            storedProfileVoicedMillis = 0,
            enrolledAtEpochMs = stored.enrolledAtEpochMs,
            enrolledVoicedMillis = stored.voicedMillis,
            noticeKind = VoiceprintNoticeKind.SESSION_CONFIRMED,
            statusMessage = "已确认启用本机已存声纹（仅限本次会话）",
            errorMessage = null,
        )
        true
    }

    fun setSkipSelfSpeech(enabled: Boolean) {
        synchronized(stateLock) {
            writeSkipSelfPref(enabled)
            _state.value = _state.value.copy(skipSelfSpeech = enabled)
        }
    }

    fun classifySegment(pcmBytes: ByteArray): SpeakerVerificationResult =
        SpeakerVoiceprintEngine.verify(pcmBytes, activeProfile)

    fun classifySamples(samples: ShortArray): SpeakerVerificationResult =
        SpeakerVoiceprintEngine.verifySamples(samples, activeProfile)

    fun enrollFromSamples(
        samples: ShortArray,
        beforeCommit: (() -> Unit)? = null,
    ): Result<VoiceprintProfile> {
        val token = synchronized(stateLock) { ++mutationGeneration }
        return enrollWithGeneration(samples, token, fromMicrophoneSession = false, beforeCommit = beforeCommit)
    }

    private fun enrollWithGeneration(
        samples: ShortArray,
        expectedGeneration: Long,
        fromMicrophoneSession: Boolean,
        beforeCommit: (() -> Unit)? = null,
    ): Result<VoiceprintProfile> {
        val result = SpeakerVoiceprintEngine.enrollFromPcm(samples, nowProvider())
        beforeCommit?.invoke()
        synchronized(stateLock) {
            val isStale = mutationGeneration != expectedGeneration ||
                (fromMicrophoneSession && activeEnrollmentGeneration != expectedGeneration)
            if (isStale) {
                return Result.failure(IllegalStateException("声纹注册已被取消或清除"))
            }
            if (fromMicrophoneSession) {
                activeEnrollmentGeneration = null
            }
            result.onSuccess { profile ->
                val saved = store.save(profile)
                if (saved.isFailure) {
                    val err = saved.exceptionOrNull()?.message ?: "本机声纹保存失败"
                    _state.value = _state.value.copy(
                        enrolling = false,
                        noticeKind = VoiceprintNoticeKind.ENROLL_SAVE_FAILED,
                        errorMessage = err,
                        statusMessage = null,
                    )
                    return Result.failure(saved.exceptionOrNull() ?: IllegalStateException(err))
                }
                val hasPersistedTombstone = runCatching { readPendingDeletePref() }.getOrDefault(true)
                if (hasPersistedTombstone) {
                    val clearedMarker = runCatching { writePendingDeletePref(false) }.getOrDefault(false)
                    if (!clearedMarker) {
                        activeProfile = null
                        stagedSavedProfile = null
                        _state.value = _state.value.copy(
                            enrolled = false,
                            awaitingRestartConfirmation = false,
                            storedProfileVoicedMillis = 0,
                            pendingDelete = true,
                            clearFailed = true,
                            clearStatePersistFailed = true,
                            enrolling = false,
                            enrollmentProgress = 0f,
                            audioLevel = 0f,
                            noticeKind = VoiceprintNoticeKind.ENROLL_SAVE_FAILED,
                            statusMessage = null,
                            errorMessage = CLEAR_AND_STATE_SAVE_FAILED_MESSAGE,
                        )
                        return Result.failure(IllegalStateException(CLEAR_AND_STATE_SAVE_FAILED_MESSAGE))
                    }
                }
                activeProfile = profile
                stagedSavedProfile = null
                _state.value = _state.value.copy(
                    enrolled = true,
                    awaitingRestartConfirmation = false,
                    storedProfileVoicedMillis = 0,
                    pendingDelete = false,
                    clearFailed = false,
                    clearStatePersistFailed = false,
                    enrolledAtEpochMs = profile.enrolledAtEpochMs,
                    enrolledVoicedMillis = profile.voicedMillis,
                    enrolling = false,
                    enrollmentProgress = 1f,
                    audioLevel = 0f,
                    noticeKind = VoiceprintNoticeKind.ENROLLED_SUCCESS,
                    statusMessage = "声纹已在本机注册完成（仅存数值特征，不保存录音）",
                    errorMessage = null,
                )
            }.onFailure { error ->
                _state.value = _state.value.copy(
                    enrolling = false,
                    enrollmentProgress = 0f,
                    audioLevel = 0f,
                    noticeKind = VoiceprintNoticeKind.ENROLL_INSUFFICIENT_SPEECH,
                    errorMessage = error.message ?: "声纹注册失败，请重试",
                    statusMessage = null,
                )
            }
            return result
        }
    }

    /**
     * Immediately disables and invalidates any active/staged/in-flight voiceprint, writes a checked
     * durable pending-delete tombstone before touching disk, and checks both file deletion and
     * tombstone persistence results. Even under dual failure (tombstone write fails AND file delete
     * fails), activeProfile is cleared immediately, the user is explicitly notified with a retry
     * control, and fail-closed startup prevents silent reactivation after restart.
     */
    fun clearVoiceprint(): Boolean {
        val (cleared, recorderToStop) = synchronized(stateLock) {
            mutationGeneration++
            activeEnrollmentGeneration = null
            val recorder = activeRecorder
            activeProfile = null
            stagedSavedProfile = null
            val tombstonePersisted = runCatching { writePendingDeletePref(true) }.getOrDefault(false)
            val fileDeleted = store.clear()
            if (fileDeleted) {
                val mustClearPersistedMarker = tombstonePersisted || runCatching { readPendingDeletePref() }.getOrDefault(true)
                val markerCleared = if (mustClearPersistedMarker) {
                    runCatching { writePendingDeletePref(false) }.getOrDefault(false)
                } else {
                    true
                }
                if (markerCleared) {
                    _state.value = _state.value.copy(
                        enrolled = false,
                        awaitingRestartConfirmation = false,
                        storedProfileVoicedMillis = 0,
                        pendingDelete = false,
                        clearFailed = false,
                        clearStatePersistFailed = false,
                        enrolledAtEpochMs = 0L,
                        enrolledVoicedMillis = 0,
                        enrolling = false,
                        enrollmentProgress = 0f,
                        audioLevel = 0f,
                        noticeKind = VoiceprintNoticeKind.CLEARED_SUCCESS,
                        statusMessage = "已清除本机声纹特征",
                        errorMessage = null,
                    )
                    true to recorder
                } else {
                    _state.value = _state.value.copy(
                        enrolled = false,
                        awaitingRestartConfirmation = false,
                        storedProfileVoicedMillis = 0,
                        pendingDelete = true,
                        clearFailed = true,
                        clearStatePersistFailed = true,
                        enrolledAtEpochMs = 0L,
                        enrolledVoicedMillis = 0,
                        enrolling = false,
                        enrollmentProgress = 0f,
                        audioLevel = 0f,
                        noticeKind = VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE,
                        statusMessage = null,
                        errorMessage = CLEAR_AND_STATE_SAVE_FAILED_MESSAGE,
                    )
                    false to recorder
                }
            } else {
                val dualFailure = !tombstonePersisted
                _state.value = _state.value.copy(
                    enrolled = false,
                    awaitingRestartConfirmation = false,
                    storedProfileVoicedMillis = 0,
                    pendingDelete = true,
                    clearFailed = true,
                    clearStatePersistFailed = dualFailure,
                    enrolledAtEpochMs = 0L,
                    enrolledVoicedMillis = 0,
                    enrolling = false,
                    enrollmentProgress = 0f,
                    audioLevel = 0f,
                    noticeKind = if (dualFailure) {
                        VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE
                    } else {
                        VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE
                    },
                    statusMessage = null,
                    errorMessage = if (dualFailure) CLEAR_AND_STATE_SAVE_FAILED_MESSAGE else CLEAR_FAILED_MESSAGE,
                )
                false to recorder
            }
        }
        runCatching { recorderToStop?.stop() }
        return cleared
    }

    fun clearNotice() {
        synchronized(stateLock) {
            if (_state.value.pendingDelete || _state.value.clearFailed) return
            _state.value = _state.value.copy(
                noticeKind = VoiceprintNoticeKind.NONE,
                statusMessage = null,
                errorMessage = null,
            )
        }
    }

    fun cancelEnrollment() {
        val recorderToStop = synchronized(stateLock) {
            if (activeEnrollmentGeneration == null) return
            mutationGeneration++
            activeEnrollmentGeneration = null
            val recorder = activeRecorder
            _state.value = _state.value.copy(
                enrolling = false,
                enrollmentProgress = 0f,
                audioLevel = 0f,
                noticeKind = VoiceprintNoticeKind.CANCELLED,
                statusMessage = "已取消声纹注册",
                errorMessage = null,
            )
            recorder
        }
        runCatching { recorderToStop?.stop() }
    }

    private fun isGenerationActive(expectedGeneration: Long): Boolean = synchronized(stateLock) {
        mutationGeneration == expectedGeneration && activeEnrollmentGeneration == expectedGeneration
    }

    @SuppressLint("MissingPermission")
    fun startMicrophoneEnrollment(context: Context, meetingCaptureActive: () -> Boolean) {
        if (meetingCaptureActive()) {
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    noticeKind = VoiceprintNoticeKind.ENROLL_BLOCKED_CAPTURE_ACTIVE,
                    errorMessage = "请先停止正在进行的会议收音，再注册本人声纹",
                    statusMessage = null,
                )
            }
            return
        }
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    noticeKind = VoiceprintNoticeKind.ENROLL_PERMISSION_DENIED,
                    errorMessage = "请先授予麦克风权限后再注册本人声纹",
                    statusMessage = null,
                )
            }
            return
        }
        val enrollmentGen = synchronized(stateLock) {
            if (activeEnrollmentGeneration != null) return
            val next = ++mutationGeneration
            activeEnrollmentGeneration = next
            _state.value = _state.value.copy(
                enrolling = true,
                enrollmentProgress = 0f,
                audioLevel = 0f,
                noticeKind = VoiceprintNoticeKind.ENROLLING_PROMPT,
                statusMessage = "请用平时面试语速清晰朗读屏幕上的句子…",
                errorMessage = null,
            )
            next
        }

        Thread({
            val maxSamples = SpeakerVoiceprintEngine.SAMPLE_RATE * MAX_ENROLL_SECONDS
            val captured = ShortArray(maxSamples)
            var filled = 0
            var recorder: AudioRecord? = null
            var recorderSessionId = 0
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SpeakerVoiceprintEngine.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                check(minBuf > 0) { "当前设备不支持 16 kHz 麦克风录音" }
                recorder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SpeakerVoiceprintEngine.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, CHUNK_SAMPLES * 4))
                    .build()
                check(recorder.state == AudioRecord.STATE_INITIALIZED) { "无法初始化麦克风录音" }
                recorderSessionId = recorder.audioSessionId
                AppAudioSessionRegistry.register(recorderSessionId)
                synchronized(stateLock) {
                    if (mutationGeneration != enrollmentGen || activeEnrollmentGeneration != enrollmentGen) return@Thread
                    activeRecorder = recorder
                }
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "无法开始麦克风录音" }

                val chunk = ShortArray(CHUNK_SAMPLES)
                while (isGenerationActive(enrollmentGen) && filled < maxSamples) {
                    val toRead = minOf(chunk.size, maxSamples - filled)
                    val read = recorder.read(chunk, 0, toRead, AudioRecord.READ_BLOCKING)
                    if (read <= 0) break
                    System.arraycopy(chunk, 0, captured, filled, read)
                    filled += read
                    val peak = (0 until read).maxOf { abs(chunk[it].toInt()) } / 32768f
                    val voicedMs = SpeakerVoiceprintEngine.voicedMillisEstimate(captured, filled)
                    val progress = maxOf(
                        filled.toFloat() / maxSamples,
                        voicedMs.toFloat() / TARGET_VOICED_MS,
                    ).coerceIn(0f, 1f)
                    synchronized(stateLock) {
                        if (mutationGeneration == enrollmentGen && activeEnrollmentGeneration == enrollmentGen) {
                            _state.value = _state.value.copy(
                                enrollmentProgress = progress,
                                audioLevel = peak,
                            )
                        }
                    }
                    if (voicedMs >= TARGET_VOICED_MS && filled >= SpeakerVoiceprintEngine.SAMPLE_RATE * 3) {
                        break
                    }
                }
                Arrays.fill(chunk, 0.toShort())

                if (isGenerationActive(enrollmentGen)) {
                    val effective = captured.copyOf(filled)
                    try {
                        enrollWithGeneration(effective, enrollmentGen, fromMicrophoneSession = true)
                    } finally {
                        Arrays.fill(effective, 0.toShort())
                    }
                }
            } catch (error: Exception) {
                synchronized(stateLock) {
                    if (mutationGeneration == enrollmentGen && activeEnrollmentGeneration == enrollmentGen) {
                        activeEnrollmentGeneration = null
                        _state.value = _state.value.copy(
                            enrolling = false,
                            enrollmentProgress = 0f,
                            audioLevel = 0f,
                            noticeKind = VoiceprintNoticeKind.ENROLL_RECORD_FAILED,
                            errorMessage = error.message ?: "声纹录制失败，请重试",
                            statusMessage = null,
                        )
                    }
                }
            } finally {
                // Privacy guarantee: immediately wipe all transient PCM samples from memory.
                Arrays.fill(captured, 0.toShort())
                synchronized(stateLock) {
                    if (activeRecorder === recorder) {
                        activeRecorder = null
                    }
                }
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                AppAudioSessionRegistry.unregister(recorderSessionId)
            }
        }, "VoiceprintEnrollment").start()
    }

    companion object {
        private const val CHUNK_SAMPLES = 1600 // 100 ms
        private const val MAX_ENROLL_SECONDS = 6
        private const val TARGET_VOICED_MS = 2_800
        private const val PREF_SKIP_SELF = "skip_self_speech"
        private const val PREF_PENDING_DELETE = "pending_delete_profile"
        private const val CLEAR_FAILED_MESSAGE = "未能删除本机声纹文件；已立即停用且重启不会自动启用旧档，请点击重试删除"
        private const val CLEAR_AND_STATE_SAVE_FAILED_MESSAGE =
            "删除本机声纹文件或持久化删除标记失败；已立即停用且重启默认禁用旧档，请点击重试删除"

        fun create(context: Context): VoiceprintController {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("voiceprint_prefs", Context.MODE_PRIVATE)
            return VoiceprintController(
                store = VoiceprintStore(app),
                readSkipSelfPref = { prefs.getBoolean(PREF_SKIP_SELF, false) },
                writeSkipSelfPref = { enabled -> prefs.edit().putBoolean(PREF_SKIP_SELF, enabled).apply() },
                readPendingDeletePref = { prefs.getBoolean(PREF_PENDING_DELETE, false) },
                writePendingDeletePref = { pending ->
                    runCatching { prefs.edit().putBoolean(PREF_PENDING_DELETE, pending).commit() }.getOrDefault(false)
                },
            )
        }
    }
}
