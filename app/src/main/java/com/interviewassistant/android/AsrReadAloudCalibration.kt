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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale
import kotlin.math.abs

internal data class CalibrationTargetSlot(
    val canonicalTerm: String,
    val category: TechnicalVocabularyCategory,
    val ambiguous: Boolean = TechnicalVocabularyValidator.isLikelyAmbiguousTerm(canonicalTerm),
    val leftAnchors: List<String>,
    val rightAnchors: List<String>,
)

internal data class CalibrationPromptPreset(
    val id: String,
    val referenceText: String,
    val targets: List<CalibrationTargetSlot>,
)

internal enum class CalibrationCandidateStatus {
    PENDING,
    CONFIRMED,
    IGNORED,
}

internal data class CalibrationCandidateMapping(
    val id: String,
    val targetTerm: String,
    val targetCategory: TechnicalVocabularyCategory,
    val targetAmbiguous: Boolean,
    val observedText: String,
    val anchorSnippet: String,
    val status: CalibrationCandidateStatus = CalibrationCandidateStatus.PENDING,
)

internal data class CalibrationAlignmentResult(
    val referenceText: String,
    val recognizedText: String,
    val candidates: List<CalibrationCandidateMapping>,
    val matchedTargetsCount: Int,
    val totalTargetsCount: Int,
)

internal enum class AsrCalibrationPhase {
    IDLE,
    RECORDING,
    ANALYZING,
    REVIEW,
    ERROR,
}

internal enum class AsrCalibrationErrorKind {
    NONE,
    NO_LOCAL_MODEL,
    NO_MIC_PERMISSION,
    CAPTURE_CONFLICT,
    EMPTY_AUDIO,
    RECORD_FAILED,
    DECODE_FAILED,
}

internal data class AsrCalibrationUiState(
    val selectedPresetId: String = AsrCalibrationPresets.DATABASE_SQL_ID,
    val presets: List<CalibrationPromptPreset> = AsrCalibrationPresets.all,
    val phase: AsrCalibrationPhase = AsrCalibrationPhase.IDLE,
    val audioLevel: Float = 0f,
    val recordingSeconds: Int = 0,
    val referenceText: String = AsrCalibrationPresets.default.referenceText,
    val recognizedText: String = "",
    val candidates: List<CalibrationCandidateMapping> = emptyList(),
    val matchedTargetsCount: Int = 0,
    val totalTargetsCount: Int = AsrCalibrationPresets.default.targets.size,
    val errorKind: AsrCalibrationErrorKind = AsrCalibrationErrorKind.NONE,
    val confirmedCount: Int = 0,
) {
    val activePreset: CalibrationPromptPreset
        get() = presets.firstOrNull { it.id == selectedPresetId } ?: AsrCalibrationPresets.default
}

internal object AsrCalibrationPresets {
    const val DATABASE_SQL_ID = "database_sql"
    const val BACKEND_CLOUD_ID = "backend_cloud"
    const val AI_MOBILE_ID = "ai_mobile"

    val databaseSql = CalibrationPromptPreset(
        id = DATABASE_SQL_ID,
        referenceText = "请问 Oracle 数据库和 PostgreSQL 数据库以及 MySQL 索引与 SQL 分区有什么区别。",
        targets = listOf(
            CalibrationTargetSlot(
                canonicalTerm = "Oracle",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = false,
                leftAnchors = listOf("请问", "问"),
                rightAnchors = listOf("数据库和", "数据库跟", "数据库"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "PostgreSQL",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = false,
                leftAnchors = listOf("数据库和", "数据库跟", "数据库与", "和", "跟"),
                rightAnchors = listOf("数据库以及", "数据库", "以及"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "MySQL",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = false,
                leftAnchors = listOf("数据库以及", "以及", "和", "跟"),
                rightAnchors = listOf("索引与", "索引和", "索引"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "SQL",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = true,
                leftAnchors = listOf("索引与", "索引和", "索引跟", "索引"),
                rightAnchors = listOf("分区有什么", "分区"),
            ),
        ),
    )

    val backendCloud = CalibrationPromptPreset(
        id = BACKEND_CLOUD_ID,
        referenceText = "我们在 Redis 缓存和 Kafka 消息队列以及 Spring Boot 微服务与 Kubernetes 集群上做优化。",
        targets = listOf(
            CalibrationTargetSlot(
                canonicalTerm = "Redis",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = false,
                leftAnchors = listOf("我们在", "在"),
                rightAnchors = listOf("缓存和", "缓存跟", "缓存"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "Kafka",
                category = TechnicalVocabularyCategory.BACKEND,
                ambiguous = false,
                leftAnchors = listOf("缓存和", "缓存跟", "缓存与", "缓存"),
                rightAnchors = listOf("消息队列以及", "消息队列", "队列"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "Spring Boot",
                category = TechnicalVocabularyCategory.BACKEND,
                ambiguous = false,
                leftAnchors = listOf("消息队列以及", "以及", "队列和", "队列"),
                rightAnchors = listOf("微服务与", "微服务和", "微服务"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "Kubernetes",
                category = TechnicalVocabularyCategory.CLOUD,
                ambiguous = false,
                leftAnchors = listOf("微服务与", "微服务和", "微服务跟", "微服务"),
                rightAnchors = listOf("集群上", "集群"),
            ),
        ),
    )

    val aiMobile = CalibrationPromptPreset(
        id = AI_MOBILE_ID,
        referenceText = "项目里用了 Kotlin 协程和 GraphRAG 检索以及 PyTorch 推理与 ClickHouse 分析。",
        targets = listOf(
            CalibrationTargetSlot(
                canonicalTerm = "Kotlin",
                category = TechnicalVocabularyCategory.MOBILE,
                ambiguous = false,
                leftAnchors = listOf("项目里用了", "用了"),
                rightAnchors = listOf("协程和", "携程和", "协程", "携程"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "GraphRAG",
                category = TechnicalVocabularyCategory.AI,
                ambiguous = false,
                leftAnchors = listOf("协程和", "携程和", "协程跟", "协程", "携程"),
                rightAnchors = listOf("检索以及", "检索"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "PyTorch",
                category = TechnicalVocabularyCategory.AI,
                ambiguous = false,
                leftAnchors = listOf("检索以及", "以及", "检索和", "检索"),
                rightAnchors = listOf("推理与", "推理和", "推理"),
            ),
            CalibrationTargetSlot(
                canonicalTerm = "ClickHouse",
                category = TechnicalVocabularyCategory.DATABASE,
                ambiguous = false,
                leftAnchors = listOf("推理与", "推理和", "推理跟", "推理"),
                rightAnchors = listOf("分析"),
            ),
        ),
    )

    val all: List<CalibrationPromptPreset> = listOf(databaseSql, backendCloud, aiMobile)
    val default: CalibrationPromptPreset = databaseSql
}

/**
 * Deterministic Chinese-anchor alignment engine for ASR-10 personal read-aloud calibration.
 * Aligns recognized text against known Chinese anchors around target technical terms and extracts
 * ONLY reliable, safe-to-confirm difference mappings (never auto-saving anything).
 */
internal object CalibrationAligner {
    private val boundaryTrimChars = charArrayOf(
        ' ', '\t', '\r', '\n', '，', ',', '。', '.', '、', '！', '!', '？', '?', ';', '；', ':', '：',
        '"', '\'', '“', '”', '‘', '’', '（', '）', '(', ')', '[', ']', '·', '-',
    )
    private val disallowedInternalPunctuation = Regex("[。？！?!;；\\n\\r]")
    private val whitespaceCollapse = Regex("\\s+")
    private val cjkRegex = Regex("[\\p{IsHan}]")

    private val edgeChineseConnectors = setOf('的', '和', '跟', '与', '在', '上', '里', '中', '有', '用', '把', '对')

    private val forbiddenObservedKeywords = setOf(
        "数据库", "索引", "分区", "区别", "缓存", "消息队列", "微服务", "集群", "协程", "检索", "推理", "分析",
        "请问", "什么", "以及", "我们", "项目", "优化", "可以", "这个", "那个", "功能",
    )

    private val forbiddenSingleEnglishWords = setOf(
        "the", "and", "for", "with", "from", "this", "that", "have", "has", "was", "were", "are", "is",
        "post", "circle", "go", "run", "get", "set", "map", "list", "use", "read", "data", "base", "sql",
        "spring", "boot", "click", "house", "graph", "rag", "ai", "db", "pg",
    )

    private data class AnchorSpan(val start: Int, val end: Int)

    fun extractCandidates(
        preset: CalibrationPromptPreset,
        rawRecognizedText: String,
    ): CalibrationAlignmentResult {
        val cleanedRecognized = mergeOfflineAsrText("", rawRecognizedText).trim()
        if (cleanedRecognized.isBlank()) {
            return CalibrationAlignmentResult(
                referenceText = preset.referenceText,
                recognizedText = "",
                candidates = emptyList(),
                matchedTargetsCount = 0,
                totalTargetsCount = preset.targets.size,
            )
        }

        val candidates = ArrayList<CalibrationCandidateMapping>()
        val seenKeys = LinkedHashSet<String>()
        var matchedCount = 0
        var cursor = 0

        preset.targets.forEachIndexed { index, slot ->
            val leftMatch = findAnchor(cleanedRecognized, slot.leftAnchors, fromIndex = cursor)
            val rightSearchFrom = leftMatch?.end ?: cursor
            val rightMatch = findAnchor(cleanedRecognized, slot.rightAnchors, fromIndex = rightSearchFrom)

            // Require reliable anchor bounding:
            // - Right anchor MUST be found (anchors the end of the technical term slot).
            // - Left anchor MUST be found for slots after index 0; for slot 0, allow start-of-string if prefix was clipped.
            if (rightMatch == null) return@forEachIndexed
            if (index > 0 && leftMatch == null) return@forEachIndexed

            val sliceStart = leftMatch?.end ?: cursor
            val sliceEnd = rightMatch.start
            if (sliceEnd <= sliceStart) {
                cursor = rightMatch.start
                return@forEachIndexed
            }

            val rawObserved = cleanedRecognized.substring(sliceStart, sliceEnd)
            val normalizedObserved = normalizeObservedSpan(rawObserved)
            cursor = rightMatch.start

            if (normalizedObserved.isEmpty()) return@forEachIndexed

            if (isCanonicalMatch(normalizedObserved, slot.canonicalTerm)) {
                matchedCount++
                return@forEachIndexed
            }

            if (!isReliableObservedCandidate(normalizedObserved, slot.canonicalTerm)) {
                return@forEachIndexed
            }

            val dedupKey = "${TechnicalVocabularyValidator.canonicalKey(slot.canonicalTerm)}->${TechnicalVocabularyValidator.canonicalKey(normalizedObserved)}"
            if (!seenKeys.add(dedupKey)) return@forEachIndexed

            val leftPreview = leftMatch?.let { cleanedRecognized.substring(it.start, it.end) }.orEmpty()
            val rightPreview = cleanedRecognized.substring(rightMatch.start, rightMatch.end)
            val snippet = "$leftPreview [$normalizedObserved] $rightPreview".trim()

            candidates.add(
                CalibrationCandidateMapping(
                    id = "cal:${TechnicalVocabularyValidator.slugify(slot.canonicalTerm)}:${TechnicalVocabularyValidator.slugify(normalizedObserved)}:$index",
                    targetTerm = slot.canonicalTerm,
                    targetCategory = slot.category,
                    targetAmbiguous = slot.ambiguous,
                    observedText = normalizedObserved,
                    anchorSnippet = snippet,
                ),
            )
        }

        return CalibrationAlignmentResult(
            referenceText = preset.referenceText,
            recognizedText = cleanedRecognized,
            candidates = candidates,
            matchedTargetsCount = matchedCount,
            totalTargetsCount = preset.targets.size,
        )
    }

    private fun findAnchor(text: String, anchors: List<String>, fromIndex: Int): AnchorSpan? {
        if (fromIndex >= text.length) return null
        // Pass 1: exact match, preferring the first matching anchor in priority order
        for (anchor in anchors) {
            if (anchor.isEmpty()) continue
            val idx = text.indexOf(anchor, startIndex = fromIndex)
            if (idx >= 0) {
                return AnchorSpan(idx, idx + anchor.length)
            }
        }
        // Pass 2: 1-character substitution tolerance for >= 3-char Chinese anchors
        for (anchor in anchors) {
            if (anchor.length < 3 || !anchor.all { cjkRegex.matches(it.toString()) }) continue
            val maxStart = text.length - anchor.length
            for (pos in fromIndex..maxStart) {
                var diffs = 0
                for (k in anchor.indices) {
                    if (text[pos + k] != anchor[k]) {
                        diffs++
                        if (diffs > 1) break
                    }
                }
                if (diffs == 1) {
                    return AnchorSpan(pos, pos + anchor.length)
                }
            }
        }
        return null
    }

    private fun normalizeObservedSpan(raw: String): String {
        var s = whitespaceCollapse.replace(raw, " ").trim(*boundaryTrimChars)
        // Trim stray single Chinese particle leaked on boundary ONLY if remaining content still has ASCII or >= 2 chars
        while (s.length >= 3 && s.first() in edgeChineseConnectors) {
            val rest = s.substring(1).trim(*boundaryTrimChars)
            if (rest.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                s = rest
            } else {
                break
            }
        }
        while (s.length >= 3 && s.last() in edgeChineseConnectors) {
            val rest = s.dropLast(1).trim(*boundaryTrimChars)
            if (rest.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                s = rest
            } else {
                break
            }
        }
        return s
    }

    private fun isCanonicalMatch(observed: String, canonical: String): Boolean {
        val obsKey = TechnicalVocabularyValidator.canonicalKey(observed)
        val canKey = TechnicalVocabularyValidator.canonicalKey(canonical)
        return obsKey == canKey
    }

    private fun isReliableObservedCandidate(observed: String, canonical: String): Boolean {
        if (observed.length < TechnicalVocabularyLimits.MIN_ALIAS_LENGTH || observed.length > 32) return false
        if (disallowedInternalPunctuation.containsMatchIn(observed)) return false
        val words = observed.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 3) return false
        val cjkCount = cjkRegex.findAll(observed).count()
        if (cjkCount > 8) return false

        // Reject alignment drift containing surrounding anchor/prompt keywords
        if (forbiddenObservedKeywords.any { observed.contains(it) }) return false

        // Reject common single-word English stopwords or fragments (multi-word like "post circle" is allowed)
        if (words.size == 1 && observed.lowercase(Locale.ROOT) in forbiddenSingleEnglishWords) return false

        // Reject pure digits or symbols
        if (observed.none { it.isLetter() || cjkRegex.matches(it.toString()) }) return false

        // Must pass vocabulary alias validation
        return TechnicalVocabularyValidator.validateAlias(observed, canonical).isSuccess
    }
}

internal interface CalibrationAudioHandle {
    fun stop()
    fun release()
}

internal class CalibrationCaptureSession internal constructor(
    val generation: Long,
    private val controller: AsrCalibrationController,
    private val onChunkCallback: (ShortArray, Int) -> Unit,
    private val onLevelCallback: (Float, Int) -> Unit,
    private val shouldContinueCallback: () -> Boolean,
) {
    fun isCurrentForRecording(): Boolean = shouldContinueCallback()
    fun shouldContinue(): Boolean = shouldContinueCallback()
    fun tryAttach(handle: CalibrationAudioHandle): Boolean = controller.tryAttachCaptureHandle(generation, handle)
    fun detach(handle: CalibrationAudioHandle) = controller.detachCaptureHandle(generation, handle)
    fun onChunk(chunk: ShortArray, count: Int) = onChunkCallback(chunk, count)
    fun onLevel(peak: Float, seconds: Int) = onLevelCallback(peak, seconds)
}

/**
 * Isolated on-device personal read-aloud calibration controller (ASR-10).
 *
 * Strict boundaries:
 * - Reuses ONLY the local offline SenseVoice model (INT8 or verified FP32 with INT8 fallback).
 * - Zero paid API calls, zero network calls, zero persistent audio recordings (PCM wiped in `finally`).
 * - Completely isolated from live Q&A (`TranscriptStore`, `QuestionQueue`, `InterviewViewModel`) and
 *   completely isolated from local `VoiceprintController`.
 * - Generation-scoped capture ownership + off-main-thread exclusive capture lock ensure cancelled
 *   threads never start recording or clobber a newer recorder, and old mic resources finish releasing
 *   before a new capture begins without blocking the UI thread.
 * - Not model training or fine-tuning; outputs user-confirmed text alias mappings into the existing
 *   editable/deletable local technical vocabulary only.
 */
internal class AsrCalibrationController(
    private val vocabularyController: TechnicalVocabularyController,
    private val isModelReady: () -> Boolean,
    private val openDecoder: () -> OfflineSpeechDecoder,
    private val hasMicPermission: () -> Boolean,
    private val isCaptureConflictActive: () -> Boolean,
    private val startAudioCapture: (CalibrationCaptureSession) -> Result<Int> = { _ ->
        Result.failure(IllegalStateException("Audio capture not configured"))
    },
    private val beforeAcquireCaptureHook: ((Long) -> Unit)? = null,
    private val onPcmWipedHook: ((Long, Boolean) -> Unit)? = null,
) {
    private val lock = Any()
    private val captureExclusiveLock = java.util.concurrent.locks.ReentrantLock()
    private var sessionGeneration = 0L
    @Volatile
    private var recordingRequested = false
    @Volatile
    private var finishRequested = false
    private var activeCaptureGeneration: Long? = null
    private var activeCaptureHandle: CalibrationAudioHandle? = null
    private var activeWorkerGeneration: Long? = null
    private var activeWorker: Thread? = null

    private val _state = MutableStateFlow(AsrCalibrationUiState())
    val state: StateFlow<AsrCalibrationUiState> get() = _state.asStateFlow()

    internal fun hasMicPermissionGranted(): Boolean = hasMicPermission()

    fun selectPreset(presetId: String) {
        synchronized(lock) {
            if (_state.value.phase == AsrCalibrationPhase.RECORDING || _state.value.phase == AsrCalibrationPhase.ANALYZING) {
                return
            }
            val preset = _state.value.presets.firstOrNull { it.id == presetId } ?: return
            _state.value = AsrCalibrationUiState(
                selectedPresetId = preset.id,
                presets = _state.value.presets,
                phase = AsrCalibrationPhase.IDLE,
                referenceText = preset.referenceText,
                totalTargetsCount = preset.targets.size,
            )
        }
    }

    fun startReading(): Boolean {
        val (gen, preset) = synchronized(lock) {
            if (_state.value.phase == AsrCalibrationPhase.RECORDING || _state.value.phase == AsrCalibrationPhase.ANALYZING) {
                return false
            }
            if (isCaptureConflictActive()) {
                _state.value = _state.value.copy(
                    phase = AsrCalibrationPhase.ERROR,
                    errorKind = AsrCalibrationErrorKind.CAPTURE_CONFLICT,
                )
                return false
            }
            if (!isModelReady()) {
                _state.value = _state.value.copy(
                    phase = AsrCalibrationPhase.ERROR,
                    errorKind = AsrCalibrationErrorKind.NO_LOCAL_MODEL,
                )
                return false
            }
            if (!hasMicPermission()) {
                _state.value = _state.value.copy(
                    phase = AsrCalibrationPhase.ERROR,
                    errorKind = AsrCalibrationErrorKind.NO_MIC_PERMISSION,
                )
                return false
            }
            val nextGen = ++sessionGeneration
            recordingRequested = true
            finishRequested = false
            val currentPreset = _state.value.activePreset
            _state.value = _state.value.copy(
                phase = AsrCalibrationPhase.RECORDING,
                audioLevel = 0f,
                recordingSeconds = 0,
                referenceText = currentPreset.referenceText,
                recognizedText = "",
                candidates = emptyList(),
                matchedTargetsCount = 0,
                totalTargetsCount = currentPreset.targets.size,
                errorKind = AsrCalibrationErrorKind.NONE,
                confirmedCount = 0,
            )
            nextGen to currentPreset
        }

        val worker = Thread({
            val captured = ShortArray(MAX_CAPTURE_SAMPLES)
            var filled = 0
            try {
                beforeAcquireCaptureHook?.invoke(gen)
                if (!isRecordingActiveFor(gen)) return@Thread

                // Serialize microphone hardware lifecycle strictly off the caller/main thread so
                // an older cancelled session finishes stop()+release() before any new capture opens.
                captureExclusiveLock.lock()
                val captureResult: Result<Int>
                try {
                    if (!isRecordingActiveFor(gen)) return@Thread
                    if (isCaptureConflictActive()) {
                        failIfCurrent(gen, AsrCalibrationErrorKind.CAPTURE_CONFLICT)
                        return@Thread
                    }
                    val session = CalibrationCaptureSession(
                        generation = gen,
                        controller = this,
                        onChunkCallback = { chunk, count ->
                            if (!isRecordingActiveFor(gen)) return@CalibrationCaptureSession
                            val copyLen = minOf(count, captured.size - filled)
                            if (copyLen > 0) {
                                System.arraycopy(chunk, 0, captured, filled, copyLen)
                                filled += copyLen
                            }
                        },
                        onLevelCallback = { peak, seconds ->
                            synchronized(lock) {
                                if (sessionGeneration == gen && _state.value.phase == AsrCalibrationPhase.RECORDING) {
                                    _state.value = _state.value.copy(audioLevel = peak, recordingSeconds = seconds)
                                }
                            }
                        },
                        shouldContinueCallback = {
                            synchronized(lock) {
                                sessionGeneration == gen && recordingRequested && !finishRequested && filled < MAX_CAPTURE_SAMPLES
                            }
                        },
                    )
                    captureResult = startAudioCapture(session)
                } finally {
                    clearCaptureHandleForGeneration(gen)
                    captureExclusiveLock.unlock()
                }

                if (!isSessionCurrent(gen)) return@Thread
                if (captureResult.isFailure) {
                    failIfCurrent(gen, AsrCalibrationErrorKind.RECORD_FAILED)
                    return@Thread
                }
                val effectiveCount = minOf(filled, captured.size)
                val effectiveSamples = captured.copyOf(effectiveCount)
                try {
                    analyzeSamplesForGeneration(gen, preset, effectiveSamples)
                } finally {
                    Arrays.fill(effectiveSamples, 0.toShort())
                }
            } catch (_: Exception) {
                failIfCurrent(gen, AsrCalibrationErrorKind.RECORD_FAILED)
            } finally {
                // Privacy guarantee: immediately wipe all transient PCM from memory; zero disk persistence.
                Arrays.fill(captured, 0.toShort())
                onPcmWipedHook?.invoke(gen, captured.all { it == 0.toShort() })
                synchronized(lock) {
                    if (sessionGeneration == gen) {
                        recordingRequested = false
                        finishRequested = false
                    }
                    if (activeWorkerGeneration == gen && activeWorker === Thread.currentThread()) {
                        activeWorkerGeneration = null
                        activeWorker = null
                    }
                }
            }
        }, "AsrReadAloudCalibration-$gen")
        synchronized(lock) {
            if (sessionGeneration != gen) {
                // Cancelled between state transition and worker launch: never start the stale thread!
                return false
            }
            activeWorkerGeneration = gen
            activeWorker = worker
        }
        worker.start()
        return true
    }

    /**
     * Safely cancels any previous session (without blocking the UI thread) and immediately starts
     * a new single-take recording, preserving capture-conflict, local-model, and mic-permission checks.
     */
    fun restartReading(): Boolean {
        cancel()
        return startReading()
    }

    fun finishAndAnalyze() {
        val handleToStop = synchronized(lock) {
            if (_state.value.phase != AsrCalibrationPhase.RECORDING) return
            finishRequested = true
            recordingRequested = false
            _state.value = _state.value.copy(
                phase = AsrCalibrationPhase.ANALYZING,
                audioLevel = 0f,
            )
            if (activeCaptureGeneration == sessionGeneration) activeCaptureHandle else null
        }
        runCatching { handleToStop?.stop() }
    }

    /**
     * Synchronous entry point for offline tests and simulator harnesses that feed synthetic PCM
     * directly through the exact decoder -> aligner -> review pipeline (zero paid API / zero disk audio).
     */
    internal fun runCalibrationOnSamples(samples: ShortArray): CalibrationAlignmentResult? {
        val (gen, preset) = synchronized(lock) {
            if (isCaptureConflictActive()) {
                _state.value = _state.value.copy(
                    phase = AsrCalibrationPhase.ERROR,
                    errorKind = AsrCalibrationErrorKind.CAPTURE_CONFLICT,
                )
                return null
            }
            if (!isModelReady()) {
                _state.value = _state.value.copy(
                    phase = AsrCalibrationPhase.ERROR,
                    errorKind = AsrCalibrationErrorKind.NO_LOCAL_MODEL,
                )
                return null
            }
            val nextGen = ++sessionGeneration
            val currentPreset = _state.value.activePreset
            _state.value = _state.value.copy(
                phase = AsrCalibrationPhase.ANALYZING,
                referenceText = currentPreset.referenceText,
                recognizedText = "",
                candidates = emptyList(),
                matchedTargetsCount = 0,
                totalTargetsCount = currentPreset.targets.size,
                errorKind = AsrCalibrationErrorKind.NONE,
                confirmedCount = 0,
            )
            nextGen to currentPreset
        }
        return analyzeSamplesForGeneration(gen, preset, samples)
    }

    private fun analyzeSamplesForGeneration(
        gen: Long,
        preset: CalibrationPromptPreset,
        samples: ShortArray,
    ): CalibrationAlignmentResult? {
        if (!isSessionCurrent(gen)) return null
        if (!hasUsableSpeech(samples)) {
            failIfCurrent(gen, AsrCalibrationErrorKind.EMPTY_AUDIO)
            return null
        }
        synchronized(lock) {
            if (sessionGeneration != gen) return null
            _state.value = _state.value.copy(phase = AsrCalibrationPhase.ANALYZING, audioLevel = 0f)
        }
        val pcmBytes = shortsToPcm16Le(samples)
        val recognized = try {
            openDecoder().use { decoder ->
                if (!isSessionCurrent(gen)) return null
                decodeWithLocalAsr(decoder, pcmBytes)
            }
        } catch (_: Exception) {
            failIfCurrent(gen, AsrCalibrationErrorKind.DECODE_FAILED)
            return null
        } catch (_: LinkageError) {
            failIfCurrent(gen, AsrCalibrationErrorKind.DECODE_FAILED)
            return null
        } finally {
            Arrays.fill(pcmBytes, 0.toByte())
        }

        if (!isSessionCurrent(gen)) return null
        if (recognized.isBlank()) {
            failIfCurrent(gen, AsrCalibrationErrorKind.EMPTY_AUDIO)
            return null
        }

        val alignment = CalibrationAligner.extractCandidates(preset, recognized)
        synchronized(lock) {
            if (sessionGeneration != gen) return null
            _state.value = _state.value.copy(
                phase = AsrCalibrationPhase.REVIEW,
                referenceText = alignment.referenceText,
                recognizedText = alignment.recognizedText,
                candidates = alignment.candidates,
                matchedTargetsCount = alignment.matchedTargetsCount,
                totalTargetsCount = alignment.totalTargetsCount,
                errorKind = AsrCalibrationErrorKind.NONE,
                confirmedCount = 0,
            )
        }
        return alignment
    }

    fun confirmCandidate(candidateId: String): Result<TechnicalVocabularyEntry> {
        val candidate = synchronized(lock) {
            _state.value.candidates.firstOrNull { it.id == candidateId }
        } ?: return Result.failure(IllegalArgumentException("Calibration candidate not found"))

        if (candidate.status == CalibrationCandidateStatus.CONFIRMED) {
            val existing = vocabularyController.state.value.entries.firstOrNull {
                TechnicalVocabularyValidator.canonicalKey(it.term) == TechnicalVocabularyValidator.canonicalKey(candidate.targetTerm)
            }
            if (existing != null) return Result.success(existing)
        }

        val result = vocabularyController.confirmCalibrationAlias(
            canonicalTerm = candidate.targetTerm,
            observedAlias = candidate.observedText,
            category = candidate.targetCategory,
            ambiguous = candidate.targetAmbiguous,
        )
        if (result.isSuccess) {
            synchronized(lock) {
                val updated = _state.value.candidates.map {
                    if (it.id == candidateId) it.copy(status = CalibrationCandidateStatus.CONFIRMED) else it
                }
                _state.value = _state.value.copy(
                    candidates = updated,
                    confirmedCount = updated.count { it.status == CalibrationCandidateStatus.CONFIRMED },
                )
            }
        }
        return result
    }

    fun ignoreCandidate(candidateId: String) {
        synchronized(lock) {
            val updated = _state.value.candidates.map {
                if (it.id == candidateId) it.copy(status = CalibrationCandidateStatus.IGNORED) else it
            }
            _state.value = _state.value.copy(candidates = updated)
        }
    }

    fun retry(): Boolean = restartReading()

    fun cancel() {
        val (handleToStop, workerToInterrupt) = synchronized(lock) {
            sessionGeneration++
            recordingRequested = false
            finishRequested = false
            val handle = activeCaptureHandle
            activeCaptureGeneration = null
            activeCaptureHandle = null
            val worker = activeWorker
            activeWorkerGeneration = null
            activeWorker = null
            val preset = _state.value.activePreset
            _state.value = AsrCalibrationUiState(
                selectedPresetId = preset.id,
                presets = _state.value.presets,
                phase = AsrCalibrationPhase.IDLE,
                referenceText = preset.referenceText,
                totalTargetsCount = preset.targets.size,
            )
            handle to worker
        }
        runCatching { handleToStop?.stop() }
        workerToInterrupt?.interrupt()
    }

    private fun isSessionCurrent(gen: Long): Boolean = synchronized(lock) { sessionGeneration == gen }

    private fun isRecordingActiveFor(gen: Long): Boolean = synchronized(lock) {
        sessionGeneration == gen && recordingRequested && !finishRequested
    }

    private fun failIfCurrent(gen: Long, kind: AsrCalibrationErrorKind) {
        synchronized(lock) {
            if (sessionGeneration != gen) return
            recordingRequested = false
            finishRequested = false
            _state.value = _state.value.copy(
                phase = AsrCalibrationPhase.ERROR,
                audioLevel = 0f,
                errorKind = kind,
            )
        }
    }

    internal fun tryAttachCaptureHandle(gen: Long, handle: CalibrationAudioHandle): Boolean = synchronized(lock) {
        if (sessionGeneration != gen || !recordingRequested || finishRequested) {
            false
        } else {
            activeCaptureGeneration = gen
            activeCaptureHandle = handle
            true
        }
    }

    internal fun detachCaptureHandle(gen: Long, handle: CalibrationAudioHandle) {
        synchronized(lock) {
            if (activeCaptureGeneration == gen && activeCaptureHandle === handle) {
                activeCaptureGeneration = null
                activeCaptureHandle = null
            }
        }
    }

    private fun clearCaptureHandleForGeneration(gen: Long) {
        synchronized(lock) {
            if (activeCaptureGeneration == gen) {
                activeCaptureGeneration = null
                activeCaptureHandle = null
            }
        }
    }

    internal fun currentActiveCaptureGenerationForTest(): Long? = synchronized(lock) { activeCaptureGeneration }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 1_600 // 100 ms
        private const val MAX_CAPTURE_SECONDS = 15
        private const val MAX_CAPTURE_SAMPLES = SAMPLE_RATE * MAX_CAPTURE_SECONDS
        private const val MIN_SPEECH_SAMPLES = SAMPLE_RATE / 2 // 0.5 s
        private const val SPEECH_PEAK_THRESHOLD = 450

        internal fun hasUsableSpeech(samples: ShortArray): Boolean {
            if (samples.size < MIN_SPEECH_SAMPLES) return false
            var activeFrames = 0
            var idx = 0
            val frameSize = 320 // 20 ms
            while (idx + frameSize <= samples.size) {
                var peak = 0
                for (i in idx until idx + frameSize) {
                    val v = abs(samples[i].toInt())
                    if (v > peak) peak = v
                }
                if (peak >= SPEECH_PEAK_THRESHOLD) activeFrames++
                idx += frameSize
            }
            return activeFrames >= 10 // >= 200 ms voiced energy
        }

        internal fun shortsToPcm16Le(samples: ShortArray): ByteArray {
            val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) buf.putShort(s)
            return buf.array()
        }

        internal fun decodeWithLocalAsr(decoder: OfflineSpeechDecoder, pcmBytes: ByteArray): String {
            // SenseVoice handles up to ~15s cleanly in a single offline pass without splitting words mid-utterance.
            return mergeOfflineAsrText("", decoder.decode(pcmBytes))
        }

        @SuppressLint("MissingPermission")
        fun create(
            context: Context,
            vocabularyController: TechnicalVocabularyController,
            isCaptureConflictActive: () -> Boolean,
        ): AsrCalibrationController {
            val app = context.applicationContext
            val modelStore = OfflineAsrModelStore.get(app)
            val credentials = runCatching { CredentialStore(app).load() }.getOrDefault(Credentials())
            val language = credentials.offlineAsrLanguage.ifBlank { "auto" }
            lateinit var controller: AsrCalibrationController
            controller = AsrCalibrationController(
                vocabularyController = vocabularyController,
                isModelReady = {
                    runCatching { modelStore.resolveActiveModel() }.isSuccess
                },
                openDecoder = {
                    val resolved = modelStore.resolveActiveModel()
                    try {
                        SenseVoiceDecoder(resolved.modelFile, resolved.tokensFile, language)
                    } catch (error: Exception) {
                        if (resolved.variant == LocalAsrModelVariant.SENSEVOICE_FP32) {
                            val fallback = modelStore.fallbackToInt8AfterFailure() ?: throw error
                            SenseVoiceDecoder(fallback.modelFile, fallback.tokensFile, language)
                        } else {
                            throw error
                        }
                    }
                },
                hasMicPermission = {
                    app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                },
                isCaptureConflictActive = isCaptureConflictActive,
                startAudioCapture = { session ->
                    runCatching {
                        if (!session.isCurrentForRecording()) return@runCatching 0
                        val minBuf = AudioRecord.getMinBufferSize(
                            SAMPLE_RATE,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                        )
                        check(minBuf > 0) { "16 kHz microphone capture unsupported" }
                        val recorder = AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.MIC)
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setSampleRate(SAMPLE_RATE)
                                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .build(),
                            )
                            .setBufferSizeInBytes(maxOf(minBuf * 2, CHUNK_SAMPLES * 4))
                            .build()
                        check(recorder.state == AudioRecord.STATE_INITIALIZED) {
                            recorder.release()
                            "Unable to initialize AudioRecord"
                        }
                        val recorderSessionId = recorder.audioSessionId
                        AppAudioSessionRegistry.register(recorderSessionId)
                        val handle = object : CalibrationAudioHandle {
                            override fun stop() {
                                runCatching { recorder.stop() }
                            }
                            override fun release() {
                                runCatching { recorder.release() }
                                AppAudioSessionRegistry.unregister(recorderSessionId)
                            }
                        }
                        if (!session.tryAttach(handle)) {
                            // Cancelled before recording started: release immediately without ever starting mic!
                            handle.release()
                            return@runCatching 0
                        }
                        val chunk = ShortArray(CHUNK_SAMPLES)
                        var totalRead = 0
                        val startedAt = android.os.SystemClock.elapsedRealtime()
                        try {
                            if (!session.isCurrentForRecording()) return@runCatching 0
                            recorder.startRecording()
                            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                "Unable to start AudioRecord"
                            }
                            while (session.shouldContinue()) {
                                val read = recorder.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                                if (read <= 0) break
                                session.onChunk(chunk, read)
                                totalRead += read
                                val peak = (0 until read).maxOf { abs(chunk[it].toInt()) } / 32768f
                                val elapsedSec = ((android.os.SystemClock.elapsedRealtime() - startedAt) / 1_000L).toInt()
                                session.onLevel(peak, elapsedSec)
                            }
                            totalRead
                        } finally {
                            Arrays.fill(chunk, 0.toShort())
                            handle.stop()
                            handle.release()
                            session.detach(handle)
                        }
                    }
                },
            )
            return controller
        }
    }
}
