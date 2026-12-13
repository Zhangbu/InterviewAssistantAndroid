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

internal data class VoiceprintUiState(
    val enrolled: Boolean = false,
    val skipSelfSpeech: Boolean = false,
    val enrolledAtEpochMs: Long = 0L,
    val enrolledVoicedMillis: Int = 0,
    val enrolling: Boolean = false,
    val enrollmentProgress: Float = 0f,
    val audioLevel: Float = 0f,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

/**
 * Local-only voiceprint profile store (ASR-07).
 *
 * Privacy boundaries:
 * - Stored strictly under `context.noBackupFilesDir/voiceprint/` so it is never backed up to cloud.
 * - Stores ONLY compact numeric acoustic statistics (JSON), never raw PCM or WAV recordings.
 * - Supports instant one-tap deletion.
 */
internal class VoiceprintStore(
    private val storageDir: File,
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, STORAGE_DIR))

    private val profileFile: File get() = File(storageDir, PROFILE_FILE)
    private val tempFile: File get() = File(storageDir, "$PROFILE_FILE.tmp")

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
            error("无法创建本机声纹目录")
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
        runCatching { if (tempFile.exists()) tempFile.delete() }
    }

    fun clear(): Boolean {
        runCatching { if (tempFile.exists()) tempFile.delete() }
        return !profileFile.exists() || profileFile.delete()
    }

    companion object {
        const val STORAGE_DIR: String = "voiceprint"
        const val PROFILE_FILE: String = "profile_v1.json"
    }
}

/**
 * Manages optional local voiceprint enrollment, deletion, preference toggle, and real-time classification.
 * Never persists raw recordings and always wipes transient enrollment PCM arrays in `finally`.
 */
internal class VoiceprintController(
    private val store: VoiceprintStore,
    private val readSkipSelfPref: () -> Boolean,
    private val writeSkipSelfPref: (Boolean) -> Unit,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    private val stateLock = Any()
    private var mutationGeneration = 0L
    private var activeEnrollmentGeneration: Long? = null

    @Volatile
    private var activeProfile: VoiceprintProfile? = store.load()

    @Volatile
    private var activeRecorder: AudioRecord? = null

    private val _state = MutableStateFlow(
        VoiceprintUiState(
            enrolled = activeProfile != null,
            skipSelfSpeech = readSkipSelfPref(),
            enrolledAtEpochMs = activeProfile?.enrolledAtEpochMs ?: 0L,
            enrolledVoicedMillis = activeProfile?.voicedMillis ?: 0,
        ),
    )
    val state: StateFlow<VoiceprintUiState> = _state.asStateFlow()

    fun isEnrolled(): Boolean = synchronized(stateLock) { activeProfile != null }

    fun shouldSkipSelfSpeech(): Boolean = synchronized(stateLock) {
        activeProfile != null && _state.value.skipSelfSpeech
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
                    _state.value = _state.value.copy(enrolling = false, errorMessage = err, statusMessage = null)
                    return Result.failure(saved.exceptionOrNull() ?: IllegalStateException(err))
                }
                activeProfile = profile
                _state.value = _state.value.copy(
                    enrolled = true,
                    enrolledAtEpochMs = profile.enrolledAtEpochMs,
                    enrolledVoicedMillis = profile.voicedMillis,
                    enrolling = false,
                    enrollmentProgress = 1f,
                    audioLevel = 0f,
                    statusMessage = "声纹已在本机注册完成（仅存数值特征，不保存录音）",
                    errorMessage = null,
                )
            }.onFailure { error ->
                _state.value = _state.value.copy(
                    enrolling = false,
                    enrollmentProgress = 0f,
                    audioLevel = 0f,
                    errorMessage = error.message ?: "声纹注册失败，请重试",
                    statusMessage = null,
                )
            }
            return result
        }
    }

    fun clearVoiceprint() {
        val recorderToStop = synchronized(stateLock) {
            mutationGeneration++
            activeEnrollmentGeneration = null
            val recorder = activeRecorder
            store.clear()
            activeProfile = null
            _state.value = _state.value.copy(
                enrolled = false,
                enrolledAtEpochMs = 0L,
                enrolledVoicedMillis = 0,
                enrolling = false,
                enrollmentProgress = 0f,
                audioLevel = 0f,
                statusMessage = "已清除本机声纹特征",
                errorMessage = null,
            )
            recorder
        }
        runCatching { recorderToStop?.stop() }
    }

    fun clearNotice() {
        synchronized(stateLock) {
            _state.value = _state.value.copy(statusMessage = null, errorMessage = null)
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
            }
        }, "VoiceprintEnrollment").start()
    }

    companion object {
        private const val CHUNK_SAMPLES = 1600 // 100 ms
        private const val MAX_ENROLL_SECONDS = 6
        private const val TARGET_VOICED_MS = 2_800

        fun create(context: Context): VoiceprintController {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("voiceprint_prefs", Context.MODE_PRIVATE)
            return VoiceprintController(
                store = VoiceprintStore(app),
                readSkipSelfPref = { prefs.getBoolean("skip_self_speech", false) },
                writeSkipSelfPref = { enabled -> prefs.edit().putBoolean("skip_self_speech", enabled).apply() },
            )
        }
    }
}
