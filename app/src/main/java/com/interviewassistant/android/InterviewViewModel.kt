package com.interviewassistant.android

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Call

private const val STOP_ASSIST_FINAL_CALLBACK_SETTLE_MS = 50L

internal data class InterviewState(
    val language: String = "zh-CN",
    val resumes: List<ResumeDocument> = emptyList(),
    val selectedResumeId: String? = null,
    val importingResume: Boolean = false,
    val resumeAiId: String? = null,
    val resumeAiError: String = "",
    val jd: String = "",
    val question: String = "",
    val answer: String = "",
    val answerShort: String = "",
    val answerShortChinese: String = "",
    val showFullAnswer: Boolean = false,
    val answerError: String = "",
    val activeQuestion: String = "",
    val activeQuestionRaw: String = "",
    val activeQuestionCorrections: List<AsrCorrectionSpan> = emptyList(),
    val activeQuestionIsFollowUp: Boolean = false,
    val activeQuestionTranslation: String = "",
    val activeQuestionTranslationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
    val activeQuestionTranslationError: String = "",
    val activeQuestionId: Long? = null,
    val activeQuestionRevision: Int = 1,
    val translationRetryMessage: String = "",
    val translationRetryBlocked: Boolean = false,
    val oralStatus: OralQuestionStatus = OralQuestionStatus.LISTENING,
    val activeQuestionNeedsDetail: String = "",
    val oralHistory: List<OralHistoryItem> = emptyList(),
    val viewedQuestionId: Long? = null,
    val bilingualTranslationEnabled: Boolean = true,
    val skippedSelfCandidates: List<SkippedSelfCandidate> = emptyList(),
    val skippedSelfOverflowCount: Int = 0,
    val showingOfflinePreview: Boolean = false,
    val notice: String = "",
    val generating: Boolean = false,
    val answerRetryAttempt: Int = 0,
    val answerRetryMax: Int = 0,
    val answerRetryReason: String = "",
    val pipelineStage: AssistPipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
    val autoAssist: Boolean = false,
    val queuedQuestions: Int = 0,
    val history: List<InterviewTurn> = emptyList(),
    val remoteQuestionEnabled: Boolean = false,
    val remoteQuestionBaseUrl: String = RemoteQuestionLibrary.configuredBaseUrl,
    val remoteQuestionStatus: String = "",
    val remoteHealthStatus: String = "",
    val remoteQuestionSources: List<RemoteQuestionSource> = emptyList(),
    val localKnowledgeStatus: String = "",
    val localKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
    val spokenTriggerMode: SpokenTriggerMode = SpokenTriggerMode.HYBRID,
    val spokenTriggerWords: List<String> = SpokenTriggerWords.defaults,
    val spokenTriggerStatus: String = "",
    val pendingTriggerQuestion: String = "",
    val localMicTriggerConsent: Boolean = false,
    val localMicTriggerActive: Boolean = false,
    val localMicTriggerStatus: String = "",
    val latestTranscriptLine: String = "",
    val latestTranscriptFinal: Boolean = false,
    val jdOcr: JdOcrState = JdOcrState.Hidden,
    val liveHistorySaveStatus: LiveHistorySaveStatus = LiveHistorySaveStatus.IDLE,
    val answerChinese: String = "",
    val answerTranslationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
    val answerTranslationError: String = "",
    val activeAnswerEffectiveLanguage: String = "zh-CN",
    val englishSpokenStyle: EnglishSpokenStyle = EnglishSpokenStyle.NATURAL,
    val liveHistorySaveError: String = "",
    val unsavedHistoryTurnCount: Int = 0,
    val unsavedTranscriptEntryCount: Int = 0,
    val droppedTranscriptEntryCount: Int = 0,
    val droppedUpstreamTranscriptCount: Int = 0,
    val droppedRetryQueueTranscriptCount: Int = 0,
    val transcriptOverflowWarning: String = "",
    val unsavedHistoryCanRetrySave: Boolean = false,
    val stopAssistArchivePending: Boolean = false,
    val stopAssistAwaitingConfirmation: Boolean = false,
    val stopAssistHomeEventId: Long = 0L,
) {
    val resume get() = resumes.firstOrNull { it.id == selectedResumeId }?.contextText.orEmpty()
    val answerStatus get() = when {
        answerError.isNotBlank() -> {
            val status = if (answer.isBlank()) "回答生成失败" else "回答未完成，已保留收到的正文"
            "$status · $answerError"
        }
        generating && answerRetryAttempt > 0 ->
            answerRetryStatusLabel(answerRetryAttempt, answerRetryMax, answerRetryReason)
        else -> pipelineStage.label
    }

    fun withAnswerFailure(reason: String) = copy(generating = false, answerError = reason,
        pipelineStage = AssistPipelineStage.ANSWER_ERROR, answerRetryAttempt = 0, answerRetryMax = 0,
        answerRetryReason = "")
}

/** True only after an expected Chinese reference was actually marked failed (never during streaming). */
internal fun InterviewState.hasFailedTranslation(): Boolean =
    (activeQuestionTranslationStatus == BilingualTranslationStatus.FAILED && activeQuestionTranslation.isBlank()) ||
        answerTranslationStatus == BilingualTranslationStatus.FAILED

/** Latest live transcript line for the compact overlay strip: partial first, else latest non-self final. */
internal fun latestLiveTranscript(transcript: TranscriptState): Pair<String, Boolean> {
    if (!transcript.active) return "" to false
    val partial = transcript.partial.trim()
    if (partial.isNotEmpty()) return partial to false
    val texts = transcript.finalized
    for (index in texts.indices.reversed()) {
        val text = texts[index].trim()
        if (text.isEmpty()) continue
        val speaker = transcript.finalizedSpeakers.getOrNull(index) ?: SpeakerIdentity.UNCERTAIN
        if (speaker == SpeakerIdentity.SELF) continue
        return text to true
    }
    return "" to false
}

/** Content-free classification for local-mic diagnostics (never returns status text or transcript). */
internal fun localMicStatusClass(status: String): String = when {
    status.isBlank() -> "none"
    status.contains("切换") || status.contains("输入设备") -> "route_changed"
    status.contains("后台") || status.contains("前台") -> "background_limited"
    status.contains("静音") -> "muted"
    status.contains("通话") || status.contains("避让") || status.contains("冲突") || status.contains("占用") -> "conflict"
    status.contains("权限") -> "permission_missing"
    status.contains("模型") || status.contains("离线识别") -> "model_missing"
    status.contains("开启") -> "started"
    status.contains("关闭") -> "disabled"
    status.contains("安全退出") || status.contains("正在") -> "exiting"
    status.contains("中断") -> "interrupted"
    status.contains("不可用") || status.contains("不支持") || status.contains("无法") -> "unavailable"
    else -> "status"
}

internal fun answerRetryStatusLabel(attempt: Int, maxRetries: Int, reason: String): String {
    val label = when (reason) {
        "TIMEOUT" -> "请求超时"
        "RATE_LIMITED" -> "请求过于频繁"
        "HTTP_SERVER" -> "服务暂时不可用"
        else -> "网络中断"
    }
    return "$label，正在自动重试（$attempt/$maxRetries）"
}

internal typealias LiveAnswerRequester = (
    credentials: Credentials,
    systemPrompt: String,
    question: String,
    onToken: (String) -> Unit,
    onDone: (String?) -> Unit,
) -> Call?

/**
 * Coordinates live Q&A answer delivery with history persistence so:
 * - Answer delivery, dedup, and queue draining stay intact even when history persistence fails.
 * - Storage I/O errors and interrupted-restore blocks are surfaced cleanly with safe, non-LLM retries.
 * - Privacy/lifecycle rejections (recording OFF, deleted/switched session, stale/null token) NEVER
 *   misreport disk errors, mint new tokens, auto-backfill, or resurrect across sessions.
 */
internal fun InterviewState.copyHistorySaveFieldsFrom(other: InterviewState): InterviewState = copy(
    liveHistorySaveStatus = other.liveHistorySaveStatus,
    liveHistorySaveError = other.liveHistorySaveError,
    unsavedHistoryTurnCount = other.unsavedHistoryTurnCount,
    unsavedTranscriptEntryCount = other.unsavedTranscriptEntryCount,
    droppedTranscriptEntryCount = other.droppedTranscriptEntryCount,
    droppedUpstreamTranscriptCount = other.droppedUpstreamTranscriptCount,
    droppedRetryQueueTranscriptCount = other.droppedRetryQueueTranscriptCount,
    transcriptOverflowWarning = other.transcriptOverflowWarning,
    unsavedHistoryCanRetrySave = other.unsavedHistoryCanRetrySave,
    stopAssistArchivePending = other.stopAssistArchivePending,
    stopAssistAwaitingConfirmation = other.stopAssistAwaitingConfirmation,
    stopAssistHomeEventId = other.stopAssistHomeEventId,
)

internal class LiveHistorySaveCoordinator(
    private val isEnglishUiProvider: () -> Boolean = {
        java.util.Locale.getDefault().language.equals("en", ignoreCase = true)
    },
) {
    private val lock = Any()
    private val pendingTurns = ArrayList<PendingUnsavedLiveTurn>()
    private val pendingTranscripts = ArrayList<PendingUnsavedTranscriptEntry>()
    private val pendingChineseUpdates = ArrayList<PendingUnsavedTurnChineseUpdate>()
    private val pendingQuestionTranslationUpdates = ArrayList<PendingUnsavedTurnQuestionTranslationUpdate>()
    private var droppedUpstreamCount: Int = 0
    private var droppedRetryQueueCount: Int = 0
    private var droppedTranscriptWarning: String = ""
    private var droppedTranscriptSessionId: String? = null

    private val totalDroppedTranscriptCountLocked: Int
        get() = (droppedUpstreamCount.toLong() + droppedRetryQueueCount.toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun formatOverflowWarningLocked(): String {
        val total = totalDroppedTranscriptCountLocked
        if (total <= 0) return ""
        val useEnglish = runCatching { isEnglishUiProvider() }.getOrDefault(false)
        return when {
            droppedUpstreamCount > 0 && droppedRetryQueueCount > 0 -> if (useEnglish) {
                "Both the transcript buffer (${TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS} cap) and retry queue (${HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION} cap) overflowed: $droppedUpstreamCount lost in buffer and $droppedRetryQueueCount lost in retry queue ($total total, permanently lost and non-recoverable)."
            } else {
                "转写事件缓冲（上限 ${TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS} 条）与待重试转写队列（上限 ${HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION} 条）均发生溢出：缓冲丢失 $droppedUpstreamCount 条、待重试队列丢失 $droppedRetryQueueCount 条（共 $total 条已丢失且不可恢复）。"
            }
            droppedUpstreamCount > 0 -> if (useEnglish) {
                "Transcript event buffer reached its cap (${TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS} entries); $droppedUpstreamCount earlier authorized transcript entry(s) were permanently lost and cannot be recovered."
            } else {
                "转写事件缓冲达到上限（${TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS} 条），较早的 $droppedUpstreamCount 条已授权转写已丢失且不可恢复。"
            }
            else -> if (useEnglish) {
                "Pending transcript retry queue reached its cap (${HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION} entries); $droppedRetryQueueCount earlier authorized transcript entry(s) were permanently lost and cannot be recovered."
            } else {
                "待重试转写队列已达上限（${HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION} 条），较早的 $droppedRetryQueueCount 条已授权转写已丢失且不可恢复。"
            }
        }
    }

    private fun resetOverflowLocked() {
        droppedUpstreamCount = 0
        droppedRetryQueueCount = 0
        droppedTranscriptWarning = ""
        droppedTranscriptSessionId = null
    }

    fun completeAnswerDelivery(
        completed: InterviewState,
        rawOutput: String,
        question: String,
        displayQuestion: String,
        requestChineseTranslation: Boolean,
        historyWriteToken: HistoryWriteToken?,
        turnStartedAt: Long,
        selectedResumeName: String,
        recordTurn: (
            token: HistoryWriteToken?,
            turn: HistoryTurnRecord,
            language: String,
            resumeName: String,
            jdExcerpt: String,
        ) -> LiveTurnRecordResult,
        turnId: String = "turn-${java.util.UUID.randomUUID()}",
        answerLanguage: String = completed.activeAnswerEffectiveLanguage.ifBlank { completed.language },
        englishSpokenStyle: String = if (answerLanguage == "en-US") completed.englishSpokenStyle.wireValue else "",
        answerChineseOverride: String? = null,
        localKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
        derivedKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
        derivedKnowledgeLibraryIds: Set<String> = emptySet(),
    ): InterviewState {
        val parsed = BilingualTranslation.parseStreamingResponse(rawOutput, requestChineseTranslation, isFinal = true)
        val finalAnswer = parsed.answerBody.ifBlank { rawOutput }
        val finalTranslation = parsed.questionTranslation.ifBlank { completed.activeQuestionTranslation }
        val finalChinese = (answerChineseOverride ?: parsed.embeddedChineseAnswer.ifBlank { completed.answerChinese }).trim()
        val finalShortAnswer = parsed.shortAnswer.ifBlank { finalAnswer }
        val finalShortChinese = parsed.shortChineseAnswer.trim()
        val sanitizedRawQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(completed.activeQuestionRaw)
        val completedTurn = InterviewTurn(
            question = displayQuestion,
            answer = finalAnswer,
            rawQuestion = sanitizedRawQuestion,
            questionTranslation = finalTranslation,
            answerChinese = finalChinese,
            answerLanguage = answerLanguage,
            englishSpokenStyle = englishSpokenStyle,
            id = turnId,
            localKnowledgeSources = localKnowledgeSources,
            derivedKnowledgeSources = derivedKnowledgeSources,
            derivedKnowledgeLibraryIds = derivedKnowledgeLibraryIds,
        )
        val turnRecord = HistoryTurnRecord(
            id = turnId,
            timestampEpochMs = turnStartedAt,
            question = displayQuestion,
            rawQuestion = sanitizedRawQuestion,
            questionTranslation = finalTranslation,
            aiSuggestedAnswer = finalAnswer,
            aiSuggestedAnswerChinese = finalChinese,
            answerLanguage = answerLanguage,
            englishSpokenStyle = englishSpokenStyle,
            candidateActualAnswer = "",
            candidateAnswerSource = CandidateAnswerSource.NONE,
            localKnowledgeSources = localKnowledgeSources,
            derivedKnowledgeSources = derivedKnowledgeSources,
            derivedKnowledgeLibraryIds = derivedKnowledgeLibraryIds,
        )
        val recordResult = runCatching {
            recordTurn(
                historyWriteToken,
                turnRecord,
                answerLanguage,
                selectedResumeName,
                completed.jd,
            )
        }.getOrElse { error ->
            LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = error.message?.takeIf(String::isNotBlank) ?: "面试记录落盘失败",
                sessionId = historyWriteToken?.sessionId,
            )
        }

        val deliveredBase = completed.copy(
            generating = false,
            notice = "",
            answer = finalAnswer,
            answerShort = finalShortAnswer,
            answerShortChinese = finalShortChinese.ifBlank {
                if (answerLanguage == "en-US") finalChinese else ""
            },
            showFullAnswer = completed.showFullAnswer,
            answerChinese = finalChinese,
            answerError = "",
            activeQuestionTranslation = finalTranslation,
            activeQuestionTranslationStatus = when {
                !requestChineseTranslation -> BilingualTranslationStatus.NOT_NEEDED
                finalTranslation.isNotBlank() -> BilingualTranslationStatus.READY
                else -> BilingualTranslationStatus.FAILED
            },
            activeQuestionTranslationError = when {
                !requestChineseTranslation -> ""
                finalTranslation.isNotBlank() -> ""
                else -> "题目中文释义未返回"
            },
            translationRetryMessage = "",
            translationRetryBlocked = false,
            activeAnswerEffectiveLanguage = answerLanguage,
            pipelineStage = AssistPipelineStage.ANSWER_DELIVERED,
            history = (completed.history + completedTurn).takeLast(30),
            question = if (completed.question == question) "" else completed.question,
        )

        return synchronized(lock) {
            when (recordResult.status) {
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> {
                    pendingTurns.removeAll { it.id == turnRecord.id }
                    pendingChineseUpdates.removeAll { it.turnId == turnRecord.id }
                    pendingQuestionTranslationUpdates.removeAll { it.turnId == turnRecord.id }
                    pendingTurns.add(
                        PendingUnsavedLiveTurn(
                            id = turnRecord.id,
                            token = historyWriteToken,
                            turn = turnRecord,
                            language = answerLanguage,
                            resumeName = selectedResumeName,
                            jdExcerpt = completed.jd,
                            status = recordResult.status,
                            errorDetail = recordResult.errorMessage.orEmpty(),
                        ),
                    )
                    if (pendingTurns.size > 30) {
                        val dropCount = pendingTurns.size - 30
                        repeat(dropCount) { pendingTurns.removeAt(0) }
                    }
                    applyPendingSnapshotLocked(deliveredBase)
                }

                LiveTurnRecordStatus.SAVED -> {
                    pendingTurns.removeAll { it.id == turnRecord.id }
                    if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(deliveredBase)
                    } else {
                        deliveredBase.copy(
                            liveHistorySaveStatus = LiveHistorySaveStatus.SAVED,
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                            unsavedHistoryCanRetrySave = false,
                        )
                    }
                }

                LiveTurnRecordStatus.PRIVACY_REJECTED -> {
                    if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(deliveredBase)
                    } else {
                        deliveredBase.copy(
                            liveHistorySaveStatus = LiveHistorySaveStatus.PRIVACY_SKIPPED,
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                            unsavedHistoryCanRetrySave = false,
                        )
                    }
                }
            }
        }
    }

    /**
     * BIL-05 & BIL-08: Persists a validated late Chinese follow-up translation for [turnId]:
     * - If [turnId]'s primary save is still pending in [pendingTurns] with a valid matching token,
     *   updates the pending turn payload in-place so retrying writes the latest translation without duplicating turns.
     * - Otherwise invokes [updateChinese]; `STORAGE_FAILED` / `RESTORE_BLOCKED` with a valid non-null token is
     *   queued deduplicated by [turnId] in [pendingChineseUpdates] for visible, idempotent retry (never duplicating turns).
     * - Strictly preserves token, privacy-revocation, deletion, session-switch, and restore-block guards.
     *
     * Returns `Pair(persistedOrUpdatedPending, updatedState)`.
     */
    fun recordTurnChineseUpdate(
        currentState: InterviewState,
        controller: InterviewHistoryController,
        token: HistoryWriteToken?,
        turnId: String,
        chineseAnswer: String,
        updateChinese: (
            token: HistoryWriteToken?,
            turnId: String,
            chineseAnswer: String,
        ) -> LiveTurnRecordResult,
    ): Pair<Boolean, InterviewState> {
        val cleanChinese = HistoryLimits.sanitizeBody(chineseAnswer)
        if (cleanChinese.isBlank()) return false to currentState

        val pendingHandled: Pair<Boolean, InterviewState>? = synchronized(lock) {
            val idx = pendingTurns.indexOfFirst { it.id == turnId }
            if (idx < 0) return@synchronized null
            val entry = pendingTurns[idx]
            if (entry.token == null) {
                // Null-token RESTORE_BLOCKED turn: NEVER mint a token or make retry-writable.
                if ((controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed) && controller.isRecordingEnabled()) {
                    false to applyPendingSnapshotLocked(currentState)
                } else {
                    pendingTurns.removeAt(idx)
                    false to if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(currentState)
                    } else {
                        currentState.copy(
                            liveHistorySaveStatus = if (!controller.isRecordingEnabled()) {
                                LiveHistorySaveStatus.PRIVACY_SKIPPED
                            } else {
                                LiveHistorySaveStatus.IDLE
                            },
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            unsavedHistoryCanRetrySave = false,
                        )
                    }
                }
            } else if (!controller.isLiveWriteTokenValid(entry.token) || token != entry.token) {
                pendingTurns.removeAt(idx)
                false to if (hasPendingLocked()) {
                    applyPendingSnapshotLocked(currentState)
                } else {
                    currentState.copy(
                        liveHistorySaveStatus = if (!controller.isRecordingEnabled()) {
                            LiveHistorySaveStatus.PRIVACY_SKIPPED
                        } else {
                            LiveHistorySaveStatus.IDLE
                        },
                        liveHistorySaveError = "",
                        unsavedHistoryTurnCount = 0,
                        unsavedTranscriptEntryCount = 0,
                        unsavedHistoryCanRetrySave = false,
                    )
                }
            } else {
                pendingTurns[idx] = entry.copy(
                    turn = entry.turn.copy(aiSuggestedAnswerChinese = cleanChinese),
                )
                true to applyPendingSnapshotLocked(currentState)
            }
        }
        if (pendingHandled != null) return pendingHandled

        val result = runCatching {
            updateChinese(token, turnId, cleanChinese)
        }.getOrElse { error ->
            LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = error.message?.takeIf(String::isNotBlank) ?: "双语中文对照落盘失败",
                sessionId = token?.sessionId,
            )
        }
        return synchronized(lock) {
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> {
                    pendingChineseUpdates.removeAll { it.turnId == turnId }
                    true to if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(currentState)
                    } else if (currentState.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED ||
                        currentState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
                    ) {
                        currentState.copy(
                            liveHistorySaveStatus = LiveHistorySaveStatus.SAVED,
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                            unsavedHistoryCanRetrySave = false,
                        )
                    } else {
                        currentState
                    }
                }

                LiveTurnRecordStatus.PRIVACY_REJECTED -> {
                    pendingChineseUpdates.removeAll { it.turnId == turnId }
                    false to if (hasPendingLocked()) applyPendingSnapshotLocked(currentState) else currentState
                }

                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> {
                    if (token == null) {
                        false to if (hasPendingLocked()) applyPendingSnapshotLocked(currentState) else currentState
                    } else {
                        val detail = result.errorMessage?.takeIf(String::isNotBlank) ?: if (result.status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                            "存在未完成的备份恢复回滚，暂未更新双语中文对照"
                        } else {
                            "双语中文对照落盘失败，请重试保存到历史"
                        }
                        pendingChineseUpdates.removeAll { it.turnId == turnId }
                        pendingChineseUpdates.add(
                            PendingUnsavedTurnChineseUpdate(
                                turnId = turnId,
                                token = token,
                                chineseAnswer = cleanChinese,
                                status = result.status,
                                errorDetail = detail,
                            ),
                        )
                        if (pendingChineseUpdates.size > 30) {
                            val dropCount = pendingChineseUpdates.size - 30
                            repeat(dropCount) { pendingChineseUpdates.removeAt(0) }
                        }
                        false to applyPendingSnapshotLocked(currentState)
                    }
                }
            }
        }
    }

    /**
     * Translation-only retry persistence for the interviewer question Chinese meaning. Mirrors
     * [recordTurnChineseUpdate] guards: if the primary turn is still pending it updates that turn
     * in-place (never duplicating turns), otherwise updates the saved turn through [updateQuestionTranslation]
     * and queues deduplicated STORAGE_FAILED/RESTORE_BLOCKED updates for safe retry.
     */
    fun recordTurnQuestionTranslationUpdate(
        currentState: InterviewState,
        controller: InterviewHistoryController,
        token: HistoryWriteToken?,
        turnId: String,
        questionTranslation: String,
        updateQuestionTranslation: (
            token: HistoryWriteToken?,
            turnId: String,
            questionTranslation: String,
        ) -> LiveTurnRecordResult,
    ): Pair<Boolean, InterviewState> {
        val cleanTranslation = HistoryLimits.sanitizeBody(questionTranslation)
        if (cleanTranslation.isBlank()) return false to currentState

        val pendingHandled: Pair<Boolean, InterviewState>? = synchronized(lock) {
            val idx = pendingTurns.indexOfFirst { it.id == turnId }
            if (idx < 0) return@synchronized null
            val entry = pendingTurns[idx]
            if (entry.token == null) {
                if ((controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed) && controller.isRecordingEnabled()) {
                    false to applyPendingSnapshotLocked(currentState)
                } else {
                    pendingTurns.removeAt(idx)
                    pendingQuestionTranslationUpdates.removeAll { it.turnId == turnId }
                    false to if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(currentState)
                    } else {
                        currentState.copy(
                            liveHistorySaveStatus = if (!controller.isRecordingEnabled()) {
                                LiveHistorySaveStatus.PRIVACY_SKIPPED
                            } else {
                                LiveHistorySaveStatus.IDLE
                            },
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            unsavedHistoryCanRetrySave = false,
                        )
                    }
                }
            } else if (!controller.isLiveWriteTokenValid(entry.token) || token != entry.token) {
                pendingTurns.removeAt(idx)
                pendingQuestionTranslationUpdates.removeAll { it.turnId == turnId }
                false to if (hasPendingLocked()) {
                    applyPendingSnapshotLocked(currentState)
                } else {
                    currentState.copy(
                        liveHistorySaveStatus = if (!controller.isRecordingEnabled()) {
                            LiveHistorySaveStatus.PRIVACY_SKIPPED
                        } else {
                            LiveHistorySaveStatus.IDLE
                        },
                        liveHistorySaveError = "",
                        unsavedHistoryTurnCount = 0,
                        unsavedTranscriptEntryCount = 0,
                        unsavedHistoryCanRetrySave = false,
                    )
                }
            } else {
                pendingTurns[idx] = entry.copy(
                    turn = entry.turn.copy(questionTranslation = cleanTranslation),
                )
                true to applyPendingSnapshotLocked(currentState)
            }
        }
        if (pendingHandled != null) return pendingHandled

        val result = runCatching {
            updateQuestionTranslation(token, turnId, cleanTranslation)
        }.getOrElse { error ->
            LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = error.message?.takeIf(String::isNotBlank) ?: "题目中文释义落盘失败",
                sessionId = token?.sessionId,
            )
        }
        return synchronized(lock) {
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> {
                    pendingQuestionTranslationUpdates.removeAll { it.turnId == turnId }
                    true to if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(currentState)
                    } else if (currentState.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED ||
                        currentState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
                    ) {
                        currentState.copy(
                            liveHistorySaveStatus = LiveHistorySaveStatus.SAVED,
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                            unsavedHistoryCanRetrySave = false,
                        )
                    } else {
                        currentState
                    }
                }

                LiveTurnRecordStatus.PRIVACY_REJECTED -> {
                    pendingQuestionTranslationUpdates.removeAll { it.turnId == turnId }
                    false to if (hasPendingLocked()) applyPendingSnapshotLocked(currentState) else currentState
                }

                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> {
                    if (token == null) {
                        false to if (hasPendingLocked()) applyPendingSnapshotLocked(currentState) else currentState
                    } else {
                        val detail = result.errorMessage?.takeIf(String::isNotBlank) ?: if (result.status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                            "存在未完成的备份恢复回滚，暂未更新题目中文释义"
                        } else {
                            "题目中文释义落盘失败，请重试保存到历史"
                        }
                        pendingQuestionTranslationUpdates.removeAll { it.turnId == turnId }
                        pendingQuestionTranslationUpdates.add(
                            PendingUnsavedTurnQuestionTranslationUpdate(
                                turnId = turnId,
                                token = token,
                                questionTranslation = cleanTranslation,
                                status = result.status,
                                errorDetail = detail,
                            ),
                        )
                        if (pendingQuestionTranslationUpdates.size > 30) {
                            val dropCount = pendingQuestionTranslationUpdates.size - 30
                            repeat(dropCount) { pendingQuestionTranslationUpdates.removeAt(0) }
                        }
                        false to applyPendingSnapshotLocked(currentState)
                    }
                }
            }
        }
    }

    /**
     * Records a finalized transcript timeline entry with non-silent failure handling:
     * - Storage failures and interrupted-restore blocks are queued deduplicated by `entry.id`
     *   and surfaced immediately in [InterviewState] for safe, permission-checked retry.
     * - Privacy/token/tombstone rejections are never queued and never misreported as disk errors.
     */
    fun recordTranscriptEntry(
        currentState: InterviewState,
        token: HistoryWriteToken?,
        entry: HistoryTranscriptEntry,
        language: String,
        resumeName: String,
        jdExcerpt: String,
        recordEntry: (
            token: HistoryWriteToken?,
            entry: HistoryTranscriptEntry,
            language: String,
            resumeName: String,
            jdExcerpt: String,
        ) -> LiveTurnRecordResult,
    ): InterviewState {
        val result = runCatching {
            recordEntry(token, entry, language, resumeName, jdExcerpt)
        }.getOrElse { error ->
            LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = error.message?.takeIf(String::isNotBlank) ?: "转写时间线写入失败",
                sessionId = token?.sessionId,
            )
        }
        return synchronized(lock) {
            when (result.status) {
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> {
                    val detail = result.errorMessage?.takeIf(String::isNotBlank) ?: if (result.status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                        "存在未完成的备份恢复回滚，转写时间线暂未写入，请先完成恢复重试"
                    } else {
                        "转写时间线写入失败，请重试保存到历史"
                    }
                    pendingTranscripts.removeAll { it.id == entry.id }
                    pendingTranscripts.add(
                        PendingUnsavedTranscriptEntry(
                            id = entry.id,
                            token = token,
                            entry = entry,
                            language = language,
                            resumeName = resumeName,
                            jdExcerpt = jdExcerpt,
                            status = result.status,
                            errorDetail = detail,
                        ),
                    )
                    if (pendingTranscripts.size > HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION) {
                        val dropCount = pendingTranscripts.size - HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION
                        repeat(dropCount) { pendingTranscripts.removeAt(0) }
                        val overflowSessionId = token?.sessionId ?: result.sessionId
                        if (overflowSessionId != null &&
                            droppedTranscriptSessionId != null &&
                            droppedTranscriptSessionId != overflowSessionId
                        ) {
                            droppedUpstreamCount = 0
                            droppedRetryQueueCount = 0
                        }
                        if (overflowSessionId != null) {
                            droppedTranscriptSessionId = overflowSessionId
                        }
                        droppedRetryQueueCount += dropCount
                        droppedTranscriptWarning = formatOverflowWarningLocked()
                    }
                    applyPendingSnapshotLocked(currentState)
                }

                LiveTurnRecordStatus.SAVED -> {
                    pendingTranscripts.removeAll { it.id == entry.id }
                    if (hasPendingLocked()) {
                        applyPendingSnapshotLocked(currentState)
                    } else if (currentState.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED ||
                        currentState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
                    ) {
                        currentState.copy(
                            liveHistorySaveStatus = LiveHistorySaveStatus.SAVED,
                            liveHistorySaveError = "",
                            unsavedHistoryTurnCount = 0,
                            unsavedTranscriptEntryCount = 0,
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                            unsavedHistoryCanRetrySave = false,
                        )
                    } else {
                        currentState.copy(
                            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                            droppedUpstreamTranscriptCount = droppedUpstreamCount,
                            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                            transcriptOverflowWarning = droppedTranscriptWarning,
                        )
                    }
                }

                LiveTurnRecordStatus.PRIVACY_REJECTED -> {
                    if (hasPendingLocked()) applyPendingSnapshotLocked(currentState) else currentState
                }
            }
        }
    }

    /**
     * Records an explicit non-silent, non-recoverable overflow warning when authorized transcript events
     * overflow either the upstream [TranscriptStore] 10,000-item retention cap or the 2,000-item retry queue cap,
     * tracking each source separately (supporting accurate mixed overflow copy), cleanly isolated per session,
     * and decoupled from retryable disk write errors.
     */
    fun recordTranscriptOverflow(
        currentState: InterviewState,
        droppedCount: Int,
        isUpstreamBuffer: Boolean,
        sessionId: String? = null,
    ): InterviewState = synchronized(lock) {
        if (droppedCount <= 0) return@synchronized currentState
        if (sessionId != null &&
            droppedTranscriptSessionId != null &&
            droppedTranscriptSessionId != sessionId
        ) {
            droppedUpstreamCount = 0
            droppedRetryQueueCount = 0
        }
        if (sessionId != null) {
            droppedTranscriptSessionId = sessionId
        }
        if (isUpstreamBuffer) {
            droppedUpstreamCount += droppedCount
        } else {
            droppedRetryQueueCount += droppedCount
        }
        droppedTranscriptWarning = formatOverflowWarningLocked()
        if (hasPendingLocked()) {
            applyPendingSnapshotLocked(currentState)
        } else {
            currentState.copy(
                droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                droppedUpstreamTranscriptCount = droppedUpstreamCount,
                droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                transcriptOverflowWarning = droppedTranscriptWarning,
            )
        }
    }

    fun retryPendingSaves(
        controller: InterviewHistoryController,
        currentState: InterviewState,
    ): Pair<Boolean, InterviewState> = synchronized(lock) {
        if (!hasPendingLocked()) {
            if (currentState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED &&
                (controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed)
            ) {
                val recovery = runCatching {
                    if (controller.state.value.historyLoadFailed) controller.retryLoadHistory()
                    else controller.retryInterruptedRestoreRecovery()
                }.getOrElse { Result.failure(it) }
                return@synchronized if (recovery.isSuccess) {
                    true to currentState.copy(
                        liveHistorySaveStatus = LiveHistorySaveStatus.IDLE,
                        liveHistorySaveError = "",
                        unsavedHistoryTurnCount = 0,
                        unsavedTranscriptEntryCount = 0,
                        unsavedHistoryCanRetrySave = false,
                    )
                } else {
                    false to currentState.copy(
                        liveHistorySaveStatus = LiveHistorySaveStatus.RESTORE_BLOCKED,
                        liveHistorySaveError = recovery.exceptionOrNull()?.message.orEmpty(),
                    )
                }
            }
            if (currentState.unsavedHistoryTurnCount > 0 || currentState.unsavedTranscriptEntryCount > 0) {
                val clearedStatus = if (!controller.isRecordingEnabled() || !controller.isTranscriptTimelineAuthorized()) {
                    LiveHistorySaveStatus.PRIVACY_SKIPPED
                } else {
                    LiveHistorySaveStatus.IDLE
                }
                return@synchronized true to currentState.copy(
                    liveHistorySaveStatus = clearedStatus,
                    liveHistorySaveError = "",
                    unsavedHistoryTurnCount = 0,
                    unsavedTranscriptEntryCount = 0,
                    unsavedHistoryCanRetrySave = false,
                )
            }
            return@synchronized true to currentState
        }

        val needsRestoreRecovery = (
            pendingTurns.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
                pendingTranscripts.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
                pendingChineseUpdates.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
                pendingQuestionTranslationUpdates.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED }
            ) && (controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed)
        if (needsRestoreRecovery) {
            val recovery = runCatching {
                if (controller.state.value.historyLoadFailed) controller.retryLoadHistory()
                else controller.retryInterruptedRestoreRecovery()
            }.getOrElse { Result.failure(it) }
            if (recovery.isFailure) {
                val err = recovery.exceptionOrNull()?.message.orEmpty()
                for (idx in pendingTurns.indices) {
                    if (pendingTurns[idx].status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                        pendingTurns[idx] = pendingTurns[idx].copy(errorDetail = err)
                    }
                }
                for (idx in pendingTranscripts.indices) {
                    if (pendingTranscripts[idx].status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                        pendingTranscripts[idx] = pendingTranscripts[idx].copy(errorDetail = err)
                    }
                }
                for (idx in pendingChineseUpdates.indices) {
                    if (pendingChineseUpdates[idx].status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                        pendingChineseUpdates[idx] = pendingChineseUpdates[idx].copy(errorDetail = err)
                    }
                }
                for (idx in pendingQuestionTranslationUpdates.indices) {
                    if (pendingQuestionTranslationUpdates[idx].status == LiveTurnRecordStatus.RESTORE_BLOCKED) {
                        pendingQuestionTranslationUpdates[idx] = pendingQuestionTranslationUpdates[idx].copy(errorDetail = err)
                    }
                }
                return@synchronized false to applyPendingSnapshotLocked(currentState)
            }
        }

        val remainingTurns = ArrayList<PendingUnsavedLiveTurn>()
        val remainingTranscripts = ArrayList<PendingUnsavedTranscriptEntry>()
        val remainingChineseUpdates = ArrayList<PendingUnsavedTurnChineseUpdate>()
        val remainingQuestionTranslationUpdates = ArrayList<PendingUnsavedTurnQuestionTranslationUpdate>()
        var savedCount = 0
        var privacyDroppedCount = 0
        var clearedNullRestoreBlocked = false

        for (entry in pendingTurns) {
            if (entry.token == null) {
                // NEVER mint a replacement token or auto-write a null-token turn.
                if ((controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed) && controller.isRecordingEnabled()) {
                    remainingTurns.add(entry)
                } else {
                    clearedNullRestoreBlocked = true
                }
                continue
            }
            val result = runCatching {
                controller.recordLiveTurnDetailed(
                    token = entry.token,
                    turn = entry.turn,
                    language = entry.language,
                    resumeName = entry.resumeName,
                    jdExcerpt = entry.jdExcerpt,
                )
            }.getOrElse { error ->
                LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = error.message?.takeIf(String::isNotBlank) ?: "面试记录落盘失败",
                    sessionId = entry.token.sessionId,
                )
            }
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> savedCount++
                LiveTurnRecordStatus.PRIVACY_REJECTED -> privacyDroppedCount++
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> remainingTurns.add(
                    entry.copy(
                        status = result.status,
                        errorDetail = result.errorMessage.orEmpty(),
                    ),
                )
            }
        }

        for (entry in pendingTranscripts) {
            if (entry.token == null) {
                // NEVER mint a replacement token or auto-write a null-token transcript entry.
                if ((controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed) &&
                    controller.isRecordingEnabled() &&
                    controller.isTranscriptTimelineAuthorized()
                ) {
                    remainingTranscripts.add(entry)
                } else {
                    clearedNullRestoreBlocked = true
                }
                continue
            }
            val result = runCatching {
                controller.recordTranscriptEntryDetailed(
                    token = entry.token,
                    entry = entry.entry,
                    language = entry.language,
                    resumeName = entry.resumeName,
                    jdExcerpt = entry.jdExcerpt,
                )
            }.getOrElse { error ->
                LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = error.message?.takeIf(String::isNotBlank) ?: "转写时间线写入失败",
                    sessionId = entry.token.sessionId,
                )
            }
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> savedCount++
                LiveTurnRecordStatus.PRIVACY_REJECTED -> privacyDroppedCount++
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> remainingTranscripts.add(
                    entry.copy(
                        status = result.status,
                        errorDetail = result.errorMessage.orEmpty(),
                    ),
                )
            }
        }

        for (entry in pendingChineseUpdates) {
            val result = runCatching {
                controller.updateTurnAiSuggestedChinese(
                    token = entry.token,
                    turnId = entry.turnId,
                    chineseAnswer = entry.chineseAnswer,
                )
            }.getOrElse { error ->
                LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = error.message?.takeIf(String::isNotBlank) ?: "双语中文对照落盘失败",
                    sessionId = entry.token.sessionId,
                )
            }
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> savedCount++
                LiveTurnRecordStatus.PRIVACY_REJECTED -> privacyDroppedCount++
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> remainingChineseUpdates.add(
                    entry.copy(
                        status = result.status,
                        errorDetail = result.errorMessage.orEmpty(),
                    ),
                )
            }
        }

        for (entry in pendingQuestionTranslationUpdates) {
            val result = runCatching {
                controller.updateTurnQuestionTranslation(
                    token = entry.token,
                    turnId = entry.turnId,
                    questionTranslation = entry.questionTranslation,
                )
            }.getOrElse { error ->
                LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = error.message?.takeIf(String::isNotBlank) ?: "题目中文释义落盘失败",
                    sessionId = entry.token.sessionId,
                )
            }
            when (result.status) {
                LiveTurnRecordStatus.SAVED -> savedCount++
                LiveTurnRecordStatus.PRIVACY_REJECTED -> privacyDroppedCount++
                LiveTurnRecordStatus.STORAGE_FAILED,
                LiveTurnRecordStatus.RESTORE_BLOCKED -> remainingQuestionTranslationUpdates.add(
                    entry.copy(
                        status = result.status,
                        errorDetail = result.errorMessage.orEmpty(),
                    ),
                )
            }
        }

        pendingTurns.clear()
        pendingTurns.addAll(remainingTurns)
        pendingTranscripts.clear()
        pendingTranscripts.addAll(remainingTranscripts)
        pendingChineseUpdates.clear()
        pendingChineseUpdates.addAll(remainingChineseUpdates)
        pendingQuestionTranslationUpdates.clear()
        pendingQuestionTranslationUpdates.addAll(remainingQuestionTranslationUpdates)

        if (hasPendingLocked()) {
            false to applyPendingSnapshotLocked(currentState)
        } else {
            val resolvedStatus = when {
                savedCount > 0 -> LiveHistorySaveStatus.SAVED
                privacyDroppedCount > 0 -> LiveHistorySaveStatus.PRIVACY_SKIPPED
                else -> LiveHistorySaveStatus.IDLE
            }
            val succeeded = savedCount > 0 || clearedNullRestoreBlocked
            if (!controller.isRecordingEnabled() || !controller.isTranscriptTimelineAuthorized()) {
                resetOverflowLocked()
            }
            succeeded to currentState.copy(
                liveHistorySaveStatus = resolvedStatus,
                liveHistorySaveError = "",
                unsavedHistoryTurnCount = 0,
                unsavedTranscriptEntryCount = 0,
                droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
                droppedUpstreamTranscriptCount = droppedUpstreamCount,
                droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                transcriptOverflowWarning = droppedTranscriptWarning,
                unsavedHistoryCanRetrySave = false,
            )
        }
    }

    fun clearOverflowForSessionChange(currentState: InterviewState): InterviewState = synchronized(lock) {
        resetOverflowLocked()
        currentState.copy(
            droppedTranscriptEntryCount = 0,
            droppedUpstreamTranscriptCount = 0,
            droppedRetryQueueTranscriptCount = 0,
            transcriptOverflowWarning = "",
        )
    }

    fun reconcile(
        controller: InterviewHistoryController,
        currentState: InterviewState,
        boundSessionId: String? = null,
    ): InterviewState = synchronized(lock) {
        val timelinePermitted = controller.isRecordingEnabled() && controller.isTranscriptTimelineAuthorized()
        val historyState = controller.state.value
        val overflowSessionRevokedOrSwitched = droppedTranscriptSessionId != null && (
            droppedTranscriptSessionId in historyState.deletedSessionTombstones ||
                (boundSessionId != null && droppedTranscriptSessionId != boundSessionId) ||
                (historyState.activeLiveSessionId != null && historyState.activeLiveSessionId != droppedTranscriptSessionId)
            )
        if (!timelinePermitted || overflowSessionRevokedOrSwitched) {
            resetOverflowLocked()
        } else if (totalDroppedTranscriptCountLocked > 0) {
            droppedTranscriptWarning = formatOverflowWarningLocked()
        }
        val totalDropped = totalDroppedTranscriptCountLocked
        if (!hasPendingLocked()) {
            if (currentState.unsavedHistoryTurnCount == 0 &&
                currentState.unsavedTranscriptEntryCount == 0 &&
                currentState.droppedTranscriptEntryCount == totalDropped &&
                currentState.droppedUpstreamTranscriptCount == droppedUpstreamCount &&
                currentState.droppedRetryQueueTranscriptCount == droppedRetryQueueCount &&
                currentState.transcriptOverflowWarning == droppedTranscriptWarning
            ) {
                return@synchronized currentState
            }
            val clearedStatus = if (!timelinePermitted) {
                LiveHistorySaveStatus.PRIVACY_SKIPPED
            } else if (currentState.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED ||
                currentState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
            ) {
                LiveHistorySaveStatus.IDLE
            } else {
                currentState.liveHistorySaveStatus
            }
            return@synchronized currentState.copy(
                liveHistorySaveStatus = clearedStatus,
                liveHistorySaveError = "",
                unsavedHistoryTurnCount = 0,
                unsavedTranscriptEntryCount = 0,
                droppedTranscriptEntryCount = totalDropped,
                droppedUpstreamTranscriptCount = droppedUpstreamCount,
                droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                transcriptOverflowWarning = droppedTranscriptWarning,
                unsavedHistoryCanRetrySave = false,
            )
        }
        val beforeSize = pendingTurns.size + pendingTranscripts.size + pendingChineseUpdates.size +
            pendingQuestionTranslationUpdates.size
        pendingTurns.retainAll { entry ->
            if (entry.token != null) {
                controller.isLiveWriteTokenValid(entry.token)
            } else {
                entry.status == LiveTurnRecordStatus.RESTORE_BLOCKED &&
                    controller.isRecordingEnabled() &&
                    (controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed)
            }
        }
        pendingTranscripts.retainAll { entry ->
            if (entry.token != null) {
                controller.isTranscriptWriteTokenValid(entry.token)
            } else {
                entry.status == LiveTurnRecordStatus.RESTORE_BLOCKED &&
                    controller.isRecordingEnabled() &&
                    controller.isTranscriptTimelineAuthorized() &&
                    (controller.state.value.restoreRecoveryPending || controller.state.value.historyLoadFailed)
            }
        }
        pendingChineseUpdates.retainAll { entry ->
            controller.isLiveWriteTokenValid(entry.token)
        }
        pendingQuestionTranslationUpdates.retainAll { entry ->
            controller.isLiveWriteTokenValid(entry.token)
        }
        if (pendingTurns.size + pendingTranscripts.size + pendingChineseUpdates.size +
            pendingQuestionTranslationUpdates.size == beforeSize &&
            currentState.droppedTranscriptEntryCount == totalDropped &&
            currentState.droppedUpstreamTranscriptCount == droppedUpstreamCount &&
            currentState.droppedRetryQueueTranscriptCount == droppedRetryQueueCount &&
            currentState.transcriptOverflowWarning == droppedTranscriptWarning
        ) return@synchronized currentState
        if (hasPendingLocked()) {
            applyPendingSnapshotLocked(currentState)
        } else {
            val clearedStatus = if (!timelinePermitted) {
                LiveHistorySaveStatus.PRIVACY_SKIPPED
            } else {
                LiveHistorySaveStatus.IDLE
            }
            currentState.copy(
                liveHistorySaveStatus = clearedStatus,
                liveHistorySaveError = "",
                unsavedHistoryTurnCount = 0,
                unsavedTranscriptEntryCount = 0,
                droppedTranscriptEntryCount = totalDropped,
                droppedUpstreamTranscriptCount = droppedUpstreamCount,
                droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
                transcriptOverflowWarning = droppedTranscriptWarning,
                unsavedHistoryCanRetrySave = false,
            )
        }
    }

    fun clearAll(currentState: InterviewState): InterviewState = synchronized(lock) {
        pendingTurns.clear()
        pendingTranscripts.clear()
        pendingChineseUpdates.clear()
        pendingQuestionTranslationUpdates.clear()
        resetOverflowLocked()
        currentState.copy(
            liveHistorySaveStatus = LiveHistorySaveStatus.IDLE,
            liveHistorySaveError = "",
            unsavedHistoryTurnCount = 0,
            unsavedTranscriptEntryCount = 0,
            droppedTranscriptEntryCount = 0,
            droppedUpstreamTranscriptCount = 0,
            droppedRetryQueueTranscriptCount = 0,
            transcriptOverflowWarning = "",
            unsavedHistoryCanRetrySave = false,
        )
    }

    internal fun pendingCount(): Int = synchronized(lock) {
        pendingTurns.size + pendingTranscripts.size + pendingChineseUpdates.size +
            pendingQuestionTranslationUpdates.size
    }

    internal fun pendingTranscriptCount(): Int = synchronized(lock) { pendingTranscripts.size }

    internal fun pendingChineseUpdateCount(): Int = synchronized(lock) { pendingChineseUpdates.size }

    internal fun pendingQuestionTranslationUpdateCount(): Int =
        synchronized(lock) { pendingQuestionTranslationUpdates.size }

    internal fun droppedTranscriptCount(): Int = synchronized(lock) { totalDroppedTranscriptCountLocked }

    private fun hasPendingLocked(): Boolean =
        pendingTurns.isNotEmpty() || pendingTranscripts.isNotEmpty() ||
            pendingChineseUpdates.isNotEmpty() || pendingQuestionTranslationUpdates.isNotEmpty()

    private fun applyPendingSnapshotLocked(state: InterviewState): InterviewState {
        val hasRestoreBlock = pendingTurns.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
            pendingTranscripts.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
            pendingChineseUpdates.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED } ||
            pendingQuestionTranslationUpdates.any { it.status == LiveTurnRecordStatus.RESTORE_BLOCKED }
        val status = if (hasRestoreBlock) {
            LiveHistorySaveStatus.RESTORE_BLOCKED
        } else {
            LiveHistorySaveStatus.STORAGE_FAILED
        }
        val baseError = pendingQuestionTranslationUpdates.lastOrNull { it.errorDetail.isNotBlank() }?.errorDetail
            ?: pendingChineseUpdates.lastOrNull { it.errorDetail.isNotBlank() }?.errorDetail
            ?: pendingTranscripts.lastOrNull { it.errorDetail.isNotBlank() }?.errorDetail
            ?: pendingTurns.lastOrNull { it.errorDetail.isNotBlank() }?.errorDetail.orEmpty()
        return state.copy(
            liveHistorySaveStatus = status,
            liveHistorySaveError = baseError,
            unsavedHistoryTurnCount = pendingTurns.size + pendingTranscripts.size + pendingChineseUpdates.size +
                pendingQuestionTranslationUpdates.size,
            unsavedTranscriptEntryCount = pendingTranscripts.size,
            droppedTranscriptEntryCount = totalDroppedTranscriptCountLocked,
            droppedUpstreamTranscriptCount = droppedUpstreamCount,
            droppedRetryQueueTranscriptCount = droppedRetryQueueCount,
            transcriptOverflowWarning = droppedTranscriptWarning,
            unsavedHistoryCanRetrySave = pendingTurns.any { it.token != null } ||
                pendingTranscripts.any { it.token != null } ||
                pendingChineseUpdates.isNotEmpty() ||
                pendingQuestionTranslationUpdates.isNotEmpty(),
        )
    }
}

class InterviewViewModel(application: Application) : AndroidViewModel(application) {
    private val contextPrefs = application.getSharedPreferences("interview_context", Context.MODE_PRIVATE)
    private val savedResumes = readResumes()
    private val projects = ProjectLibrary(application)
    private val mutable = MutableStateFlow(InterviewState(
        language = InterviewLanguageMode.fromWire(contextPrefs.getString("language", "zh-CN")).wireValue,
        englishSpokenStyle = EnglishSpokenStyle.fromWire(contextPrefs.getString("english_spoken_style", null)),
        resumes = savedResumes,
        selectedResumeId = contextPrefs.getString("selected_resume", null)
            ?: savedResumes.firstOrNull()?.id,
        jd = contextPrefs.getString("jd", "") ?: "",
        bilingualTranslationEnabled = contextPrefs.getBoolean("bilingual_translation_enabled", true),
        remoteQuestionEnabled = contextPrefs.getBoolean("remote_question_enabled", false),
        remoteQuestionBaseUrl = RemoteQuestionLibrary.savedBaseUrl(
            contextPrefs.getString("remote_question_base_url", null), RemoteQuestionLibrary.configuredBaseUrl),
        spokenTriggerMode = SpokenTriggerMode.parse(contextPrefs.getString("spoken_trigger_mode", null)),
        spokenTriggerWords = SpokenTriggerWords.parse(contextPrefs.getString("spoken_trigger_words", null)),
        localMicTriggerConsent = contextPrefs.getBoolean("local_mic_trigger_consent", false),
    ))
    internal val state = mutable.asStateFlow()
    private val settings = CredentialStore(application)
    private val main = Handler(Looper.getMainLooper())
    private var request: Call? = null
    private var retrievalJob: kotlinx.coroutines.Job? = null
    private var healthCheckJob: kotlinx.coroutines.Job? = null
    private var fragmentFlushJob: kotlinx.coroutines.Job? = null
    private val answerRequests = AnswerRequestGate()
    private var resumeRequest: Call? = null
    private var resumeRequestId = 0L
    private val liveDiagnostics: LiveDiagnosticsRecorder?
        get() = (getApplication<Application>() as? InterviewApplication)?.liveDiagnostics
    private val questions = QuestionQueue().apply { baseline(TranscriptStore.state.value.finalizedCount) }
    private val oralSession = SpokenQuestionSession()
    private val transcriptQuestionDispatcher = TranscriptQuestionDispatcher(questions, diagnostics = { event ->
        // Debug-only, privacy-safe: enums, counters and timings only (no transcript/question/resume/key/audio).
        if (BuildConfig.DEBUG) android.util.Log.d("InterviewAutoQuestion", event.toLogLine())
        val blockedDecision = event.decision == SpeechDecision.DUPLICATE_RECENT ||
            event.decision == SpeechDecision.SELF_SPEAKER_SKIPPED ||
            event.decision == SpeechDecision.BUFFERED_FRAGMENT
        val kind = when (event.kind) {
            AutoQuestionEventKind.CLASSIFIED -> if (blockedDecision) LiveDiagnosticEventKind.SUBMIT_BLOCKED
            else LiveDiagnosticEventKind.QUESTION_JUDGED
            AutoQuestionEventKind.HELD -> LiveDiagnosticEventKind.SUBMIT_BLOCKED
            AutoQuestionEventKind.DISPATCHED, AutoQuestionEventKind.RETRY_DISPATCHED,
            AutoQuestionEventKind.RECOVERED_AFTER_ERROR -> LiveDiagnosticEventKind.QUESTION_JUDGED
            AutoQuestionEventKind.ANSWER_FAILED -> LiveDiagnosticEventKind.ANSWER_FAILED
            AutoQuestionEventKind.BASELINE -> null
        }
        if (kind != null) {
            liveDiagnostics?.record(
                kind,
                source = "QUESTION_QUEUE",
                questionId = event.finalIndex,
                elapsedMs = event.waitMs ?: event.sinceErrorMs,
                outcome = event.decision?.name ?: event.blockedBy.name,
                errorClass = event.reason?.name.orEmpty(),
                chars = event.charCount,
                count = event.queueSize,
            )
        }
    }, oralSession = oralSession, onOralAction = ::handleOralAction,
        liveDiagnostics = { kind, index, chars, outcome, rawText, correctedText ->
            liveDiagnostics?.record(kind, source = "ORAL_TRANSCRIPT", questionId = index, chars = chars,
                outcome = outcome, rawText = rawText, correctedText = correctedText)
        })
    private val oralAnswers = SpokenAnswerRequestCoordinator(
        session = oralSession,
        dispatcher = transcriptQuestionDispatcher,
        gate = answerRequests,
    )
    private var observedTranscriptCount = TranscriptStore.state.value.finalizedCount
    private var recordedTimelineCount = TranscriptStore.state.value.finalizedCount
    private var lastProcessedTimelineSeq = TranscriptStore.state.value.finalizedCount
    private val timelineConsumerId: Long = TranscriptStore.registerTimelineConsumer(lastProcessedTimelineSeq)
    private val timelineProcessLock = Any()
    private val historySyncLock = Any()
    private var jdOcrJob: kotlinx.coroutines.Job? = null
    private var jdOcrRequestId = 0L
    private var jdAiCall: Call? = null
    private var historyObserverJob: kotlinx.coroutines.Job? = null
    private val liveHistorySaveCoordinator = LiveHistorySaveCoordinator(
        isEnglishUiProvider = {
            when (runCatching { AppLocale.load(getApplication()) }.getOrDefault(AppLanguage.SYSTEM)) {
                AppLanguage.EN -> true
                AppLanguage.ZH_CN -> false
                AppLanguage.SYSTEM -> java.util.Locale.getDefault().language.equals("en", ignoreCase = true)
            }
        },
    )
    private var historyControllerOverrideForTest: InterviewHistoryController? = null
    private val stopAssistCoordinator = StopAssistCoordinator()
    private var stopAssistTimeoutRunnable: Runnable? = null
    private var stopAssistReceiver: ResultReceiver? = null
    private var stopAssistSettlePending: Boolean = false
    private var stopAssistFinalSequence: Long? = null
    internal var answerRequesterForTest: LiveAnswerRequester? = null
    internal var translationRequesterForTest: LiveAnswerRequester? = null
    internal var retrievalSuspendHookForTest: (suspend () -> Unit)? = null
    internal var preSendHookForTest: (() -> Unit)? = null
    private class TurnTranslationScope(
        val turnId: String,
        val requestId: Long,
        val sessionGeneration: Long,
        val requestSessionId: String?,
        val requestSessionEpoch: Long,
        val historyWriteToken: HistoryWriteToken?,
    ) {
        val lock = Any()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val calls = ArrayList<Call>()
        var dispatchedParagraphCount = 0
        var completedParagraphCount = 0
        var primaryCompleted = false
        var embeddedChineseDetected = false
        var embeddedChineseWon = false
        var embeddedChineseRejected = false
        var persistedTurnId: String? = null
        var lastPersistedChinese: String = ""
        val streamingParagraphs = java.util.TreeMap<Int, String>()
        val validatedParagraphs = java.util.TreeMap<Int, String>()
        val failedParagraphIndices = LinkedHashSet<Int>()
        var lastTranslationError = ""

        fun addCall(call: Call): Boolean {
            val added = synchronized(lock) {
                if (cancelled.get() || embeddedChineseWon || embeddedChineseRejected) {
                    false
                } else {
                    calls.add(call)
                    true
                }
            }
            if (!added) runCatching { call.cancel() }
            return added
        }

        fun cancelCallsOnly() {
            val toCancel = synchronized(lock) {
                val copy = calls.toList()
                calls.clear()
                copy
            }
            toCancel.forEach { runCatching { it.cancel() } }
        }

        fun cancelAll() {
            cancelled.set(true)
            cancelCallsOnly()
        }
    }

    private val turnTranslationScopes = java.util.concurrent.ConcurrentHashMap<String, TurnTranslationScope>()
    @Volatile
    private var activeUiTurnTranslationScope: TurnTranslationScope? = null
    private val sessionTranslationGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val translationRetryRequestId = java.util.concurrent.atomic.AtomicLong(0L)
    private val translationRetryLock = Any()
    private val translationRetryCalls = ArrayList<Call>()
    @Volatile
    private var activeTranslationRetryContext: TranslationRetryTurnContext? = null
    @Volatile
    private var boundLiveSessionId: String? = null
    @Volatile
    private var boundLiveSessionEpoch: Long = 0L
    @Volatile
    private var stopPartialTurn: HistoryTurnRecord? = null
    private var recommendedBankCheckJob: kotlinx.coroutines.Job? = null

    private fun cancelTranslationRetryCalls() {
        val calls = synchronized(translationRetryLock) {
            val copy = translationRetryCalls.toList()
            translationRetryCalls.clear()
            copy
        }
        calls.forEach { runCatching { it.cancel() } }
    }

    private fun registerTranslationRetryContext(
        turnId: String,
        questionId: Long?,
        revision: Int,
        sessionId: String?,
        historyWriteToken: HistoryWriteToken?,
        requestSessionId: String?,
        requestSessionEpoch: Long,
        sessionGeneration: Long,
        question: String,
        displayQuestion: String,
        rawQuestion: String,
        answer: String,
        answerShort: String,
        answerLanguage: String,
        effectiveLanguage: String,
        preserveTerms: List<String>,
        requestChineseTranslation: Boolean,
        knowledgeProvenance: AnswerPromptProvenance = AnswerPromptProvenance.EMPTY,
    ) {
        if (turnId.isBlank() || question.isBlank() || answer.isBlank() || effectiveLanguage != "en-US") return
        cancelTranslationRetryCalls()
        translationRetryRequestId.incrementAndGet()
        activeTranslationRetryContext = TranslationRetryTurnContext(
            turnId = turnId,
            questionId = questionId,
            revision = revision,
            sessionId = sessionId,
            historyWriteToken = historyWriteToken,
            requestSessionId = requestSessionId,
            requestSessionEpoch = requestSessionEpoch,
            sessionGeneration = sessionGeneration,
            question = question,
            displayQuestion = displayQuestion,
            rawQuestion = rawQuestion,
            answer = answer,
            answerShort = answerShort,
            answerLanguage = answerLanguage,
            effectiveLanguage = effectiveLanguage,
            preserveTerms = preserveTerms,
            requestChineseTranslation = requestChineseTranslation,
            knowledgeProvenance = knowledgeProvenance,
        )
    }

    /** Clears the immutable turn snapshot so late translation retries can never target a newer turn. */
    private fun clearTranslationRetryContext() {
        translationRetryRequestId.incrementAndGet()
        activeTranslationRetryContext = null
        cancelTranslationRetryCalls()
    }

    private fun registerTranslationRetryCall(call: Call?): Boolean {
        if (call == null) return true
        return synchronized(translationRetryLock) {
            translationRetryCalls.add(call)
            true
        }
    }

    private fun cancelActiveTranslations() {
        sessionTranslationGeneration.incrementAndGet()
        activeUiTurnTranslationScope = null
        val scopes = turnTranslationScopes.values.toList()
        turnTranslationScopes.clear()
        scopes.forEach { it.cancelAll() }
        clearTranslationRetryContext()
    }

    private fun cancelTurnTranslationScope(scope: TurnTranslationScope?) {
        if (scope == null) return
        turnTranslationScopes.remove(scope.turnId, scope)
        if (activeUiTurnTranslationScope === scope) {
            activeUiTurnTranslationScope = null
        }
        scope.cancelAll()
    }

    internal fun activeTranslationScopeCountForTest(): Int = turnTranslationScopes.size

    internal fun pendingHistoryChineseUpdateCountForTest(): Int =
        liveHistorySaveCoordinator.pendingChineseUpdateCount()

    init {
        TranscriptStore.setHistoryTokenProvider { runCatching { historyController().captureTranscriptWriteToken() }.getOrNull() }
        boundLiveSessionEpoch = runCatching { historyController().currentLiveSessionEpoch() }.getOrDefault(0L)
        observeHistoryController()
        syncDynamicHotwords()
        // HIS-01: restore active live session turns across app restarts.
        runCatching {
            val activeSession = historyController().activeLiveSession()
            boundLiveSessionId = activeSession?.id
            if (activeSession != null && activeSession.turns.isNotEmpty()) {
                mutable.value = mutable.value.copy(
                    history = activeSession.turns.takeLast(30).map { turn -> turn.toInterviewTurn() },
                )
            }
        }
        viewModelScope.launch {
            TranscriptStore.state.collect { transcript ->
                // HIS-03: persist timestamped & source-attributed transcript timeline ONLY when explicitly authorized,
                // surfacing storage failures / restore blocks for safe deduplicated retry instead of dropping silently.
                processTranscriptTimelineDelta(transcript)

                val live = if (mutable.value.autoAssist) latestLiveTranscript(transcript) else ("" to false)
                if (mutable.value.latestTranscriptLine != live.first ||
                    mutable.value.latestTranscriptFinal != live.second
                ) {
                    mutable.value = mutable.value.copy(
                        latestTranscriptLine = live.first,
                        latestTranscriptFinal = live.second,
                    )
                }
                if (mutable.value.autoAssist) {
                    if (!transcript.active) {
                        android.util.Log.i("InterviewLifecycle", "transcription_inactive")
                        setAutoAssist(false)
                        notice(transcript.status)
                        return@collect
                    }
                    val newFinalizedSpeech = transcript.finalizedCount > observedTranscriptCount
                    observedTranscriptCount = transcript.finalizedCount
                    val classifications = transcriptQuestionDispatcher.collect(
                        transcript,
                        autoAssist = true,
                        contextHints = normalizationHints(),
                        isGenerating = { mutable.value.generating },
                        canSubmit = { mutable.value.answerError.isBlank() },
                        vocabularyEntries = technicalVocabulary().state.value.entries,
                        recentConversationContext = recentConversationContext(),
                        hasConversationContext = mutable.value.history.isNotEmpty(),
                        topicContextKey = "live",
                        skipSelfSpeaker = voiceprint().shouldSkipSelfSpeech(),
                        triggerMode = mutable.value.spokenTriggerMode,
                        triggerWords = mutable.value.spokenTriggerWords,
                        onTriggerDecision = ::handleTriggerDecision,
                        submitAnswer = ::startAnswer,
                    )
                    scheduleFragmentFlushIfNeeded()
                    val updated = mutable.value
                    mutable.value = updated.copy(
                        pendingTriggerQuestion = transcriptQuestionDispatcher.pendingTriggerText().orEmpty(),
                        queuedQuestions = questions.size,
                        skippedSelfCandidates = questions.skippedSelfCandidates(),
                        skippedSelfOverflowCount = questions.skippedSelfOverflowCount(),
                        pipelineStage = resolveAutoAssistPipelineStage(
                            currentStage = updated.pipelineStage,
                            transcriptStage = transcript.stage,
                            newFinalizedSpeech = newFinalizedSpeech,
                            generating = updated.generating,
                            hasAnswerError = updated.answerError.isNotBlank(),
                            queuedQuestions = questions.size,
                            lastDecision = classifications.lastOrNull()?.decision,
                            hasActiveQuestion = updated.activeQuestion.isNotBlank(),
                        ),
                    )
                    drain()
                }
            }
        }
    }

    internal fun credentials(): Credentials = runCatching { settings.load() }.getOrDefault(Credentials())
    internal fun loadCredentialsForMigration(): CredentialLoadResult = settings.loadForMigration()
    internal fun saveCredentials(value: Credentials): Boolean = runCatching {
        check(!mutable.value.generating && mutable.value.resumeAiId == null && !InterviewNetwork.hasActiveRequests()) { "请先停止正在进行的文本生成" }
        val profiles = value.providers.map { profile ->
            val models = availableProviderModels(profile)
            check(profile.name.isNotBlank() && models.isNotEmpty()) { "请填写服务商名称和至少一个模型" }
            when (profile.protocol) {
                ProviderProtocol.OPENAI_COMPATIBLE -> normalizeChatCompletionsUrl(profile.baseUrl)
                ProviderProtocol.ANTHROPIC_MESSAGES -> normalizeAnthropicMessagesUrl(profile.baseUrl)
                ProviderProtocol.GEMINI_GENERATE_CONTENT -> normalizeGeminiGenerateContentUrl(profile.baseUrl,
                    profile.selectedModel, streaming = true)
                ProviderProtocol.UNKNOWN -> Unit // Preserve configurations from newer versions without sending their credentials.
            }
            check(profile.selectedModel in models) { "所选模型必须在模型列表中" }
            profile.copy(name = profile.name.trim(), baseUrl = profile.baseUrl.trim(), apiKey = profile.apiKey.trim(), models = models)
        }
        check(value.activeProviderId != CUSTOM_PROVIDER_ID || profiles.any { it.id == value.activeCustomProviderId }) { "请选择有效的自定义服务商" }
        check(value.visionProviderId != CUSTOM_PROVIDER_ID ||
            profiles.any { it.id == value.visionCustomProviderId }) { "请选择有效的视觉服务商" }
        val dashScopeEndpoint = value.dashScopeAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_REALTIME_URL }
        if (value.speechProviderId == QWEN_ASR_ID || value.dashScopeAsrKey.isNotBlank()) {
            normalizeDashScopeRealtimeEndpoint(dashScopeEndpoint)
        }
        val funAsrEndpoint = value.dashScopeFunAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_FUN_ASR_URL }
        if (value.speechProviderId == FUN_ASR_ID || value.dashScopeFunAsrEndpoint.isNotBlank()) {
            normalizeDashScopeFunAsrEndpoint(funAsrEndpoint)
        }
        val tencentAsrEngineModel = if (value.speechProviderId == TENCENT_ASR_ID ||
            value.tencentAsrEngineModel.isNotBlank()
        ) {
            normalizeTencentAsrEngineModel(value.tencentAsrEngineModel)
        } else {
            ""
        }
        settings.save(value.copy(deepSeekKey = value.deepSeekKey.trim(),
            deepSeekAsrKey = value.deepSeekAsrKey.trim(),
            dashScopeAsrKey = value.dashScopeAsrKey.trim(),
            dashScopeAsrEndpoint = dashScopeEndpoint,
            dashScopeFunAsrEndpoint = funAsrEndpoint,
            tencentAsrAppId = value.tencentAsrAppId.trim(),
            tencentAsrSecretId = value.tencentAsrSecretId.trim(),
            tencentAsrSecretKey = value.tencentAsrSecretKey.trim(),
            tencentAsrEngineModel = tencentAsrEngineModel,
            model = value.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL }, doubaoAppId = value.doubaoAppId.trim(),
            doubaoToken = value.doubaoToken.trim(), doubaoResource = value.doubaoResource.trim(), providers = profiles,
            speechProviderId = when (SpeechRouteMode.parse(value.speechRouteMode)) {
                SpeechRouteMode.LOCAL_ONLY -> LOCAL_ASR_ID
                SpeechRouteMode.ONLINE_ONLY, SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE -> onlineSpeechProviderId(value)
                null -> value.speechProviderId.takeIf { it in setOf(DOUBAO_ASR_ID, QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID, LOCAL_ASR_ID) } ?: DEEPSEEK_ASR_ID
            },
            speechRouteMode = SpeechRouteMode.parse(value.speechRouteMode)?.wire.orEmpty(),
            offlineAsrLanguage = value.offlineAsrLanguage.takeIf { it in setOf("auto", "zh", "en", "ko", "ja", "yue") } ?: "auto"))
    }.isSuccess

    internal fun selectLocalTranscription(): Boolean = runCatching {
        // The running recorder keeps its existing engine. Only update the choice for the next start.
        settings.save(selectSpeechRoute(settings.load(), SpeechRouteMode.LOCAL_ONLY))
    }.onFailure { notice("模型已安装，但无法保存本地转写选择。请在服务设置重试。") }.isSuccess

    fun notice(text: String) { mutable.value = mutable.value.copy(notice = text) }

    /** Non-blocking start-assist reminder naming the libraries actually selected for this session. */
    internal fun startAssistKnowledgeNotice(): String {
        val names = runCatching { localKnowledgeControllerOrNull()?.activeSelectedLibraryNames() }
            .getOrNull()
            .orEmpty()
        val useEnglish = when (runCatching { AppLocale.load(getApplication()) }.getOrDefault(AppLanguage.SYSTEM)) {
            AppLanguage.EN -> true
            AppLanguage.ZH_CN -> false
            AppLanguage.SYSTEM -> java.util.Locale.getDefault().language.equals("en", ignoreCase = true)
        }
        return formatStartAssistKnowledgeNotice(names, useEnglish)
    }
    fun setLanguage(value: String) {
        val normalized = InterviewLanguageMode.fromWire(value).wireValue
        mutable.value = mutable.value.copy(language = normalized)
        contextPrefs.edit().putString("language", normalized).apply()
    }

    fun setEnglishSpokenStyle(style: EnglishSpokenStyle) {
        mutable.value = mutable.value.copy(englishSpokenStyle = style)
        contextPrefs.edit().putString("english_spoken_style", style.wireValue).apply()
    }

    fun setBilingualTranslationEnabled(enabled: Boolean) {
        mutable.value = mutable.value.copy(bilingualTranslationEnabled = enabled)
        contextPrefs.edit().putBoolean("bilingual_translation_enabled", enabled).apply()
    }

    /** LIVE-12: live screen and overlay default to the short spoken answer; full answer is opt-in. */
    fun setFullAnswerExpanded(expanded: Boolean) {
        if (mutable.value.showFullAnswer == expanded) return
        mutable.value = mutable.value.copy(showFullAnswer = expanded)
    }

    fun toggleFullAnswer() = setFullAnswerExpanded(!mutable.value.showFullAnswer)
    private fun readResumes(): List<ResumeDocument> {
        val saved = contextPrefs.getString("resume_library", null)
        if (saved == null) {
            val legacy = contextPrefs.getString("resume", "").orEmpty().trim()
            return if (legacy.isEmpty()) emptyList()
                else listOf(ResumeDocument("legacy", "原有简历", legacy))
        }
        val entries = JSONArray(saved)
        return List(entries.length()) { index ->
            val item = entries.getJSONObject(index)
            ResumeDocument(item.getString("id"), item.getString("name"), item.getString("text"), item.optString("aiSummary", ""))
        }
    }

    private fun saveResumes(resumes: List<ResumeDocument>, selected: String?) {
        val entries = JSONArray()
        resumes.forEach {
            entries.put(JSONObject().put("id", it.id).put("name", it.name).put("text", it.text).put("aiSummary", it.aiSummary))
        }
        contextPrefs.edit().putString("resume_library", entries.toString())
            .putString("selected_resume", selected).remove("resume").apply()
        mutable.value = mutable.value.copy(resumes = resumes, selectedResumeId = selected)
        syncDynamicHotwords()
    }

    fun importResume(uri: Uri) {
        if (mutable.value.importingResume || mutable.value.autoAssist) return
        mutable.value = mutable.value.copy(importingResume = true, notice = "")
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { ResumeImporter.read(getApplication(), uri) }
            }
            result.onSuccess { document ->
                val entries = mutable.value.resumes
                val existing = entries.firstOrNull { it.name == document.name && it.text == document.text }
                saveResumes(if (existing == null) entries + document else entries, existing?.id ?: document.id)
                notice("已导入 ${document.name}，并选作本场简历")
            }.onFailure {
                notice("简历导入失败：${it.message ?: "请检查文件格式"}")
            }
            mutable.value = mutable.value.copy(importingResume = false)
        }
    }

    fun selectResume(id: String) {
        val current = mutable.value
        if (!current.autoAssist && current.resumes.any { it.id == id }) saveResumes(current.resumes, id)
    }

    fun removeResume(id: String) {
        val current = mutable.value
        if (current.autoAssist || current.importingResume) return
        val remaining = current.resumes.filterNot { it.id == id }
        saveResumes(remaining, current.selectedResumeId.takeUnless { it == id } ?: remaining.firstOrNull()?.id)
        notice("已从简历库移除")
    }

    fun summarizeResume(id: String) {
        val current = mutable.value
        if (current.resumeAiId != null || current.autoAssist || current.generating) return
        val document = current.resumes.firstOrNull { it.id == id } ?: return
        val secrets = credentials()
        if (selectedTextProvider(secrets) == null) {
            mutable.value = current.copy(resumeAiError = "请在服务设置中配置并选择文本 AI 服务商和模型")
            return
        }
        val token = ++resumeRequestId
        var output = ""
        mutable.value = current.copy(resumeAiId = id, resumeAiError = "", notice = "正在整理简历")
        resumeRequest = runCatching {
            InterviewNetwork.requestAnswer(secrets, resumeSummaryPrompt(), document.text.take(20_000),
                purpose = AnswerPurpose.RESUME_SUMMARY,
                onToken = { piece -> main.post { if (resumeRequestId == token) output += piece } },
                onDone = { error -> main.post {
                    if (resumeRequestId == token) {
                        resumeRequest = null
                        val result = runCatching {
                            check(error == null) { error.orEmpty() }
                            parseResumeSummary(output, document.text)
                        }
                        val latest = mutable.value
                        applyResumeSummaryResult(latest.resumes, id, document.text, result)?.let { updated ->
                            saveResumes(updated, latest.selectedResumeId)
                        }
                        mutable.value = mutable.value.copy(resumeAiId = null,
                            resumeAiError = resumeSummaryError(error, result.exceptionOrNull()),
                            notice = if (result.isSuccess) "简历 AI 整理完成，原文已保留" else "简历 AI 整理失败，原文和已有摘要已保留")
                    }
                } })
        }.getOrElse {
            mutable.value = mutable.value.copy(resumeAiId = null, resumeAiError = "请求配置无效，请检查模型和凭证")
            null
        }
    }

    fun clearResumeSummary(id: String) {
        if (mutable.value.autoAssist || mutable.value.generating || mutable.value.resumeAiId != null) return
        val current = mutable.value
        saveResumes(current.resumes.map { if (it.id == id) it.copy(aiSummary = "") else it }, current.selectedResumeId)
        mutable.value = mutable.value.copy(resumeAiError = "", notice = "已清除 AI 整理结果，原文已保留")
    }

    private fun loadProjectDocuments(): List<ProjectDocument> = runCatching { projects.load() }.getOrDefault(emptyList())

    private fun normalizationHints(): String {
        val current = mutable.value
        val activeVocabTerms = technicalVocabulary().state.value.let { vocab ->
            vocab.entries
                .filter { it.isActive && (it.id in vocab.matchedMaterialTermIds || !it.isBuiltIn) }
                .joinToString(" ") { it.term }
        }
        return listOf(current.resume, current.jd, loadProjectDocuments().joinToString(" ") { it.text }, activeVocabTerms)
            .filter(String::isNotBlank)
            .joinToString(" ")
    }

    private fun recentConversationContext(): String {
        val authorizedHistory = LocalKnowledgeHistoryGuard.authorizedHistory(
            mutable.value.history,
            localKnowledgeControllerOrNull(),
        )
        return authorizedHistory.takeLast(4)
            .joinToString("\n") {
                val question = stripLocalKnowledgeReferenceBlocks(it.question).take(240)
                val answer = stripLocalKnowledgeReferenceBlocks(it.answer).take(240)
                "$question $answer"
            }
    }

    private fun technicalVocabulary(): TechnicalVocabularyController =
        getApplication<InterviewApplication>().technicalVocabularyController

    private fun localKnowledgeControllerOrNull(): LocalKnowledgeController? =
        (getApplication<Application>() as? InterviewApplication)?.localKnowledgeController

    internal fun voiceprint(): VoiceprintController =
        getApplication<InterviewApplication>().voiceprintController

    internal fun historyController(): InterviewHistoryController =
        historyControllerOverrideForTest ?: getApplication<InterviewApplication>().historyController

    internal fun setHistoryControllerForTest(controller: InterviewHistoryController?) {
        synchronized(historySyncLock) {
            invalidateStopAssistPending()
            cancelActiveTranslations()
            historyObserverJob?.cancel()
            historyControllerOverrideForTest = controller
            val hc = runCatching { historyController() }.getOrNull()
            val activeSession = hc?.activeLiveSession()
            boundLiveSessionId = activeSession?.id
            boundLiveSessionEpoch = hc?.currentLiveSessionEpoch() ?: 0L
            synchronized(timelineProcessLock) {
                val baselineSeq = TranscriptStore.latestTimelineSequence()
                recordedTimelineCount = baselineSeq
                lastProcessedTimelineSeq = baselineSeq
                TranscriptStore.resetTimelineConsumer(timelineConsumerId, baselineSeq)
            }
            mutable.update { current ->
                liveHistorySaveCoordinator.clearAll(
                    current.copy(
                        stopAssistArchivePending = false,
                        stopAssistAwaitingConfirmation = false,
                        unsavedHistoryCanRetrySave = false,
                        history = activeSession?.turns.orEmpty().takeLast(30).map { turn -> turn.toInterviewTurn() },
                    ),
                )
            }
            observeHistoryController()
        }
    }

    private fun observeHistoryController() {
        historyObserverJob?.cancel()
        val controller = runCatching { historyController() }.getOrNull() ?: return
        historyObserverJob = viewModelScope.launch {
            controller.state.collect { historyState ->
                syncWithHistoryState(historyState, controller)
            }
        }
    }

    internal fun syncWithHistoryState(
        historyState: InterviewHistoryUiState = historyController().state.value,
        controller: InterviewHistoryController = historyController(),
    ) = synchronized(historySyncLock) {
        if (controller !== historyController()) return@synchronized
        val currentBoundId = boundLiveSessionId
        val wasDeleted = currentBoundId != null && currentBoundId in historyState.deletedSessionTombstones
        val switchedToDifferentActive = currentBoundId != null &&
            historyState.activeLiveSessionId != null &&
            historyState.activeLiveSessionId != currentBoundId
        val epochAdvanced = historyState.liveSessionEpoch != boundLiveSessionEpoch
        // Archiving or failing to clean up the active pointer advances the controller epoch for the
        // very session whose stop is pending. That is our own transition, not a session switch:
        // keep the pending stop/retry state and UI content until the stop flow itself finishes.
        val stopOwnsEpochAdvance = mutable.value.stopAssistArchivePending &&
            !wasDeleted &&
            !switchedToDifferentActive &&
            (historyState.activeLiveSessionId == null || historyState.activeLiveSessionId == currentBoundId)

        if (wasDeleted || switchedToDifferentActive || (epochAdvanced && !stopOwnsEpochAdvance)) {
            invalidateStopAssistPending()
            cancelActiveTranslations()
            answerRequests.invalidate()
            oralAnswers.clearDedupKey()
            retrievalJob?.cancel()
            retrievalJob = null
            request?.cancel()
            request = null
            val replacementSession = historyState.activeLiveSession
            boundLiveSessionId = replacementSession?.id
            boundLiveSessionEpoch = historyState.liveSessionEpoch
            val replacementTurns = replacementSession?.turns.orEmpty().takeLast(30).map { turn -> turn.toInterviewTurn() }
            mutable.update { current ->
                val overflowCleared = liveHistorySaveCoordinator.clearOverflowForSessionChange(current)
                liveHistorySaveCoordinator.reconcile(
                    controller = controller,
                    currentState = overflowCleared.copy(
                        stopAssistArchivePending = false,
                        stopAssistAwaitingConfirmation = false,
                        unsavedHistoryCanRetrySave = false,
                        generating = false,
                        answer = "",
                        answerShort = "",
                        answerShortChinese = "",
                        showFullAnswer = false,
                        answerChinese = "",
                        answerTranslationStatus = BilingualTranslationStatus.IDLE,
                        answerTranslationError = "",
                        answerError = "",
                        answerRetryAttempt = 0,
                        answerRetryMax = 0,
                        answerRetryReason = "",
                        activeQuestion = "",
                        activeQuestionRaw = "",
                        activeQuestionCorrections = emptyList(),
                        activeQuestionIsFollowUp = false,
                        activeQuestionTranslation = "",
                        activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                        activeQuestionTranslationError = "",
                        translationRetryMessage = "",
                        translationRetryBlocked = false,
                        showingOfflinePreview = false,
                        history = replacementTurns,
                        localKnowledgeStatus = "",
                        localKnowledgeSources = emptyList(),
                        pipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
                    ),
                    boundSessionId = boundLiveSessionId,
                )
            }
            localKnowledgeControllerOrNull()?.resetForNewSession()
            return@synchronized
        }

        if (currentBoundId == null && historyState.activeLiveSessionId != null) {
            boundLiveSessionId = historyState.activeLiveSessionId
            val activeTurns = historyState.activeLiveSession?.turns.orEmpty()
            if (activeTurns.isNotEmpty() && mutable.value.history.isEmpty()) {
                mutable.update { current ->
                    liveHistorySaveCoordinator.reconcile(
                        controller = controller,
                        currentState = current.copy(
                            history = activeTurns.takeLast(30).map { turn -> turn.toInterviewTurn() },
                        ),
                        boundSessionId = boundLiveSessionId,
                    )
                }
                return@synchronized
            }
        }

        mutable.update { current ->
            liveHistorySaveCoordinator.reconcile(
                controller = controller,
                currentState = current,
                boundSessionId = boundLiveSessionId,
            )
        }
    }

    internal fun retryUnsavedHistorySaves(): Boolean {
        val controller = runCatching { historyController() }.getOrNull() ?: return false
        if (mutable.value.stopAssistArchivePending) {
            return retryPendingStopAssist(controller)
        }
        val (succeeded, updatedState) = liveHistorySaveCoordinator.retryPendingSaves(controller, mutable.value)
        mutable.update { current ->
            current.copy(
                liveHistorySaveStatus = updatedState.liveHistorySaveStatus,
                liveHistorySaveError = updatedState.liveHistorySaveError,
                notice = if (updatedState.notice != current.notice && updatedState.notice.isNotBlank()) updatedState.notice else current.notice,
                unsavedHistoryTurnCount = updatedState.unsavedHistoryTurnCount,
                unsavedTranscriptEntryCount = updatedState.unsavedTranscriptEntryCount,
                droppedTranscriptEntryCount = updatedState.droppedTranscriptEntryCount,
                droppedUpstreamTranscriptCount = updatedState.droppedUpstreamTranscriptCount,
                droppedRetryQueueTranscriptCount = updatedState.droppedRetryQueueTranscriptCount,
                transcriptOverflowWarning = updatedState.transcriptOverflowWarning,
                unsavedHistoryCanRetrySave = updatedState.unsavedHistoryCanRetrySave,
            )
        }
        return succeeded
    }

    internal fun processTranscriptTimelineDelta(transcript: TranscriptState = TranscriptStore.state.value) = synchronized(timelineProcessLock) {
        val readResult = TranscriptStore.readTimelineEventsForConsumer(timelineConsumerId)
        val queuedEvents = readResult.events
        if (readResult.droppedAuthorizedCount > 0) {
            val controller = runCatching { historyController() }.getOrNull()
            if (controller != null && controller.isRecordingEnabled() && controller.isTranscriptTimelineAuthorized()) {
                val hcState = controller.state.value
                val currentSessionId = hcState.activeLiveSessionId ?: boundLiveSessionId
                val validDropsBySession = readResult.droppedAuthorizedBySession.filterKeys { sid ->
                    sid !in hcState.deletedSessionTombstones &&
                        (currentSessionId == null || sid == currentSessionId)
                }
                val droppedForCurrentSession = validDropsBySession.values.sum()
                val overflowSessionId = currentSessionId ?: validDropsBySession.keys.lastOrNull()
                if (droppedForCurrentSession > 0) {
                    val updated = liveHistorySaveCoordinator.recordTranscriptOverflow(
                        currentState = mutable.value,
                        droppedCount = droppedForCurrentSession,
                        isUpstreamBuffer = true,
                        sessionId = overflowSessionId,
                    )
                    mutable.update { current ->
                        current.copy(
                            liveHistorySaveStatus = updated.liveHistorySaveStatus,
                            liveHistorySaveError = updated.liveHistorySaveError,
                            unsavedHistoryTurnCount = updated.unsavedHistoryTurnCount,
                            unsavedTranscriptEntryCount = updated.unsavedTranscriptEntryCount,
                            droppedTranscriptEntryCount = updated.droppedTranscriptEntryCount,
                            droppedUpstreamTranscriptCount = updated.droppedUpstreamTranscriptCount,
                            droppedRetryQueueTranscriptCount = updated.droppedRetryQueueTranscriptCount,
                            transcriptOverflowWarning = updated.transcriptOverflowWarning,
                            unsavedHistoryCanRetrySave = updated.unsavedHistoryCanRetrySave,
                        )
                    }
                }
            }
        }
        val hints = normalizationHints()
        val recent = recentConversationContext()
        val entries = technicalVocabulary().state.value.entries
        val resumeTitle = mutable.value.resumes.firstOrNull { it.id == mutable.value.selectedResumeId }?.name.orEmpty()
        val controllerForFastSkip = runCatching { historyController() }.getOrNull()
        val surfaceRestoreBlockForNullToken = controllerForFastSkip != null &&
            controllerForFastSkip.isRecordingEnabled() &&
            controllerForFastSkip.isTranscriptTimelineAuthorized() &&
            (controllerForFastSkip.state.value.restoreRecoveryPending || controllerForFastSkip.state.value.historyLoadFailed)

        fun persistOneEvent(ev: FinalizedTranscriptEvent) {
            if (ev.historyToken == null && !surfaceRestoreBlockForNullToken) return
            val rawLine = ev.rawText.trim()
            if (rawLine.isBlank()) return
            val correctedLine = AsrContextCorrector.correct(rawLine, hints, recent, entries).correctedText.trim()
            val entry = HistoryTranscriptEntry(
                id = ev.entryId,
                timestampEpochMs = ev.timestampEpochMs,
                source = ev.source,
                speaker = ev.speaker,
                rawText = rawLine,
                correctedText = correctedLine.ifBlank { rawLine },
            )
            val snapshot = mutable.value
            val updated = liveHistorySaveCoordinator.recordTranscriptEntry(
                currentState = snapshot,
                token = ev.historyToken,
                entry = entry,
                language = snapshot.language,
                resumeName = resumeTitle,
                jdExcerpt = snapshot.jd,
                recordEntry = { tok, item, lang, resName, jdText ->
                    historyController().recordTranscriptEntryDetailed(
                        token = tok,
                        entry = item,
                        language = lang,
                        resumeName = resName,
                        jdExcerpt = jdText,
                    )
                },
            )
            if (ev.historyToken != null && boundLiveSessionId == null &&
                ev.historyToken.sessionId == historyController().state.value.activeLiveSessionId
            ) {
                boundLiveSessionId = ev.historyToken.sessionId
            }
            mutable.update { current ->
                current.copy(
                    liveHistorySaveStatus = updated.liveHistorySaveStatus,
                    liveHistorySaveError = updated.liveHistorySaveError,
                    unsavedHistoryTurnCount = updated.unsavedHistoryTurnCount,
                    unsavedTranscriptEntryCount = updated.unsavedTranscriptEntryCount,
                    droppedTranscriptEntryCount = updated.droppedTranscriptEntryCount,
                    droppedUpstreamTranscriptCount = updated.droppedUpstreamTranscriptCount,
                    droppedRetryQueueTranscriptCount = updated.droppedRetryQueueTranscriptCount,
                    transcriptOverflowWarning = updated.transcriptOverflowWarning,
                    unsavedHistoryCanRetrySave = updated.unsavedHistoryCanRetrySave,
                )
            }
        }

        if (queuedEvents.isNotEmpty()) {
            for (ev in queuedEvents) {
                if (ev.sequence <= lastProcessedTimelineSeq) continue
                lastProcessedTimelineSeq = ev.sequence
                recordedTimelineCount = maxOf(recordedTimelineCount, ev.sequence)
                persistOneEvent(ev)
            }
        }
        if (readResult.nextCursor > lastProcessedTimelineSeq) {
            lastProcessedTimelineSeq = readResult.nextCursor
            recordedTimelineCount = maxOf(recordedTimelineCount, readResult.nextCursor)
        }

        // Fallback for direct synthetic TranscriptState calls that bypassed TranscriptStore.update/appendFinalized.
        if (transcript.finalizedCount > lastProcessedTimelineSeq) {
            val delta = (transcript.finalizedCount - lastProcessedTimelineSeq).toInt()
                .coerceIn(0, transcript.finalized.size)
            val baseSeq = transcript.finalizedCount - delta
            lastProcessedTimelineSeq = transcript.finalizedCount
            recordedTimelineCount = transcript.finalizedCount
            TranscriptStore.advanceTimelineConsumer(timelineConsumerId, lastProcessedTimelineSeq)
            if (delta > 0) {
                val startIdx = (transcript.finalized.size - delta).coerceAtLeast(0)
                for (offset in 0 until delta) {
                    val i = startIdx + offset
                    val rawLine = transcript.finalized.getOrNull(i)?.trim().orEmpty()
                    if (rawLine.isBlank()) continue
                    val seq = baseSeq + offset + 1L
                    val speaker = transcript.finalizedSpeakers.getOrNull(i) ?: SpeakerIdentity.UNCERTAIN
                    val ts = transcript.finalizedTimestamps.getOrNull(i) ?: System.currentTimeMillis()
                    persistOneEvent(
                        FinalizedTranscriptEvent(
                            sequence = seq,
                            timestampEpochMs = ts,
                            source = transcript.source,
                            speaker = speaker,
                            rawText = rawLine,
                            historyToken = transcript.finalizedHistoryTokens.getOrNull(i),
                        ),
                    )
                }
            }
        } else if (transcript.finalizedCount < lastProcessedTimelineSeq && queuedEvents.isEmpty()) {
            lastProcessedTimelineSeq = transcript.finalizedCount
            recordedTimelineCount = transcript.finalizedCount
        }
    }

    internal fun syncDynamicHotwords(projectDocuments: List<ProjectDocument> = loadProjectDocuments()) {
        val current = mutable.value
        val combined = listOf(
            current.resume,
            current.jd,
            projectDocuments.joinToString("\n") { it.text },
        ).filter(String::isNotBlank).joinToString("\n")
        runCatching { technicalVocabulary().syncDynamicCandidatesFromMaterials(combined) }
    }

    internal fun correctionResultFor(rawText: String): AsrCorrectionResult = AsrContextCorrector.correct(
        rawText = rawText,
        contextHints = normalizationHints(),
        recentConversationContext = recentConversationContext(),
        vocabularyEntries = technicalVocabulary().state.value.entries,
    )

    internal fun correctedFinalized(transcript: TranscriptState): List<String> {
        val hints = normalizationHints()
        val recent = recentConversationContext()
        val entries = technicalVocabulary().state.value.entries
        return transcript.finalized.map { normalizeTechnicalTerms(it, hints, entries, recent) }
    }

    internal fun recentCorrectionSpans(transcript: TranscriptState): List<AsrCorrectionSpan> {
        val hints = normalizationHints()
        val recent = recentConversationContext()
        val entries = technicalVocabulary().state.value.entries
        return transcript.finalized.takeLast(3).flatMap {
            AsrContextCorrector.correct(it, hints, recent, entries).spans
        }.distinctBy { "${it.original}->${it.replacement}" }
    }

    fun setJd(value: String) {
        mutable.value = mutable.value.copy(jd = value)
        contextPrefs.edit().putString("jd", value).apply()
        syncDynamicHotwords()
    }

    fun prepareJdOcr(uris: List<Uri>) {
        if (mutable.value.jdOcr !is JdOcrState.Hidden && mutable.value.jdOcr !is JdOcrState.Selection) return
        if (uris.isEmpty()) return
        if (uris.size > 8) {
            mutable.value = mutable.value.copy(jdOcr = JdOcrState.Selection(emptyList(), "一次最多选择 8 张图片，请重新选择。"))
            return
        }
        val images = uris.mapIndexed { index, uri -> JdOcrImage(uri, "图片 ${index + 1}") }
        val currentSelection = mutable.value.jdOcr as? JdOcrState.Selection
        mutable.value = mutable.value.copy(jdOcr = currentSelection?.copy(images = images, error = "")
            ?: JdOcrState.Selection(images))
    }

    fun moveJdOcrImage(index: Int, direction: Int) {
        val selection = mutable.value.jdOcr as? JdOcrState.Selection ?: return
        val destination = index + direction
        if (index !in selection.images.indices || destination !in selection.images.indices) return
        val images = selection.images.toMutableList().apply {
            add(destination, removeAt(index))
        }
        mutable.value = mutable.value.copy(jdOcr = selection.copy(images = images))
    }

    fun recognizeJdImages() {
        val selection = mutable.value.jdOcr as? JdOcrState.Selection ?: return
        if (selection.images.isEmpty() || jdOcrJob?.isActive == true) return
        val requestId = ++jdOcrRequestId
        val images = selection.images
        mutable.value = mutable.value.copy(jdOcr = JdOcrState.Processing(0, 0, images))
        jdOcrJob = viewModelScope.launch {
            try {
                val text = LocalJdOcrEngine(getApplication<Application>().contentResolver).recognize(images.map { it.uri }) { completed, total ->
                    main.post {
                        if (canApplyOcrResult(requestId, jdOcrRequestId, cancelled = false) &&
                            mutable.value.jdOcr is JdOcrState.Processing) {
                            mutable.value = mutable.value.copy(jdOcr = JdOcrState.Processing(completed, total, images))
                        }
                    }
                }
                if (canApplyOcrResult(requestId, jdOcrRequestId, cancelled = false)) {
                    mutable.value = mutable.value.copy(jdOcr = if (text.isBlank()) {
                        JdOcrState.Selection(images, "没有识别到文字。请重新选择清晰、未遮挡的截图。")
                    } else JdOcrState.Preview(text, images.size))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (canApplyOcrResult(requestId, jdOcrRequestId, cancelled = false)) {
                    val message = error.message?.takeIf(String::isNotBlank) ?: "请检查图片后重试"
                    mutable.value = mutable.value.copy(jdOcr = JdOcrState.Selection(images, "识别失败：$message"))
                }
            }
        }
    }

    fun updateJdOcrDraft(text: String) {
        val preview = mutable.value.jdOcr as? JdOcrState.Preview ?: return
        if (preview.aiProcessing && text != preview.draft) {
            jdOcrRequestId += 1
            jdAiCall?.cancel()
            jdAiCall = null
            mutable.value = mutable.value.copy(jdOcr = preview.copy(draft = text, aiProcessing = false,
                aiDraft = null, aiError = "OCR 草稿已更改；AI 请求已取消。可重新点击 AI 整理。"))
        } else mutable.value = mutable.value.copy(jdOcr = preview.copy(draft = text))
    }

    fun updateJdOcrAiDraft(text: String) {
        val preview = mutable.value.jdOcr as? JdOcrState.Preview ?: return
        if (preview.aiProcessing) return
        mutable.value = mutable.value.copy(jdOcr = preview.copy(aiDraft = text))
    }

    fun cancelJdAiRequest() {
        val preview = mutable.value.jdOcr as? JdOcrState.Preview ?: return
        if (!preview.aiProcessing) return
        jdOcrRequestId += 1
        jdAiCall?.cancel()
        jdAiCall = null
        mutable.value = mutable.value.copy(jdOcr = cancelJdAiPreview(preview))
    }

    fun organizeJdOcrWithAi() {
        val preview = mutable.value.jdOcr as? JdOcrState.Preview ?: return
        if (preview.aiProcessing || preview.draft.isBlank()) return
        val secrets = credentials()
        val provider = selectedTextProvider(secrets)
        if (provider == null) {
            mutable.value = mutable.value.copy(jdOcr = preview.copy(aiError = "请先在服务设置中配置并选择文本 AI 服务商和模型。"))
            return
        }
        val id = ++jdOcrRequestId
        val sourceDraft = preview.draft
        var output = ""
        mutable.value = mutable.value.copy(jdOcr = preview.copy(aiDraft = "", aiProcessing = true,
            aiError = "", providerLabel = "${provider.name} · ${provider.model}"))
        jdAiCall = runCatching {
            InterviewNetwork.requestAnswer(secrets, jobDescriptionOrganizationPrompt(), sourceDraft,
                purpose = AnswerPurpose.JD_ORGANIZE,
                onToken = { token -> main.post {
                    val current = mutable.value.jdOcr as? JdOcrState.Preview
                    if (requestCanUpdateJd(id, current, sourceDraft)) {
                        output += token
                        mutable.value = mutable.value.copy(jdOcr = current!!.copy(aiDraft = output))
                    }
                } }, onDone = { error -> main.post {
                    val current = mutable.value.jdOcr as? JdOcrState.Preview
                    if (requestCanUpdateJd(id, current, sourceDraft)) {
                        jdAiCall = null
                        val completed = finishJdAiPreview(current!!, sourceDraft, output, error)
                        if (completed != null) mutable.value = mutable.value.copy(jdOcr = completed)
                    }
                } })
        }.getOrElse { error ->
            mutable.value = mutable.value.copy(jdOcr = preview.copy(aiProcessing = false,
                aiError = error.message?.takeIf(String::isNotBlank) ?: "AI 请求配置失败，请检查服务设置。"))
            null
        }
    }

    fun recognizeJdImagesWithAi() {
        val selection = mutable.value.jdOcr as? JdOcrState.Selection ?: return
        if (selection.images.isEmpty() || jdOcrJob?.isActive == true || jdAiCall != null) return
        val secrets = credentials()
        val unavailableReason = jdImageVisionUnavailableReason(secrets)
        if (unavailableReason != null) {
            val message = when (unavailableReason) {
                JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> "请先配置当前服务商的 API Key。"
                JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> "当前所选模型尚未确认支持图片输入；请在服务设置确认后再试，或改用本机 OCR。"
                JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> "当前服务协议不支持图片输入；请改用本机 OCR 或选择支持图片的服务。"
            }
            mutable.value = mutable.value.copy(jdOcr = selection.copy(error = message))
            return
        }
        val provider = selectedVisionProvider(secrets)
        if (provider == null) {
            mutable.value = mutable.value.copy(jdOcr = selection.copy(error = "请先在服务设置中配置并选择视觉 AI 服务商和模型。"))
            return
        }
        val id = ++jdOcrRequestId
        val images = selection.images
        val providerLabel = "${provider.name} · ${provider.model}"
        mutable.value = mutable.value.copy(jdOcr = JdOcrState.VisionProcessing(images, providerLabel))
        jdOcrJob = viewModelScope.launch {
            try {
                val payload = JdVisionImageEncoder(getApplication<Application>().contentResolver).encode(images.map { it.uri }) { done, total ->
                    main.post {
                        val current = mutable.value.jdOcr as? JdOcrState.VisionProcessing
                        if (requestCanUpdateVision(id, current)) mutable.value = mutable.value.copy(
                            jdOcr = current!!.copy(completedSlices = done, totalSlices = total))
                    }
                }
                if (!requestCanUpdateVision(id, mutable.value.jdOcr as? JdOcrState.VisionProcessing)) return@launch
                val request = JdAiNetwork.buildVisionRequest(secrets,
                    "请按系统要求读取这些招聘截图，并输出岗位 JD 正文。", payload)
                val output = StringBuilder()
                jdAiCall = InterviewNetwork.requestJdVision(request, provider,
                    onToken = { piece -> main.post {
                        val current = mutable.value.jdOcr as? JdOcrState.VisionProcessing
                        if (requestCanUpdateVision(id, current)) {
                            output.append(piece)
                            mutable.value = mutable.value.copy(jdOcr = current!!.copy(output = output.toString()))
                        }
                    } }, onDone = { error -> main.post {
                        val current = mutable.value.jdOcr as? JdOcrState.VisionProcessing
                        if (requestCanUpdateVision(id, current)) {
                            jdAiCall = null
                            jdOcrJob = null
                            mutable.value = mutable.value.copy(jdOcr = finishJdVisionResult(current!!, output.toString(), error))
                        }
                    } })
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (requestCanUpdateVision(id, mutable.value.jdOcr as? JdOcrState.VisionProcessing)) {
                    val current = mutable.value.jdOcr as? JdOcrState.VisionProcessing
                    if (current != null) mutable.value = mutable.value.copy(jdOcr = finishJdVisionResult(current,
                        "", error.message?.takeIf(String::isNotBlank) ?: "AI 识图失败，请检查图片或服务设置后重试。"))
                    jdOcrJob = null
                }
            }
        }
    }

    private fun requestCanUpdateJd(id: Long, current: JdOcrState.Preview?, sourceDraft: String): Boolean =
        id == jdOcrRequestId && current != null && current.aiProcessing && current.draft == sourceDraft

    private fun requestCanUpdateVision(id: Long, current: JdOcrState.VisionProcessing?): Boolean =
        id == jdOcrRequestId && current != null

    internal fun confirmJdOcr(choice: JdImportChoice, useAiResult: Boolean = false) {
        val preview = mutable.value.jdOcr as? JdOcrState.Preview ?: return
        if (choice == JdImportChoice.PREVIEW) return
        val selectedDraft = if (useAiResult) preview.aiDraft.orEmpty() else preview.draft
        if (selectedDraft.isBlank()) return
        setJd(applyOcrJd(mutable.value.jd, selectedDraft, choice))
        cancelJdOcr()
    }

    fun cancelJdOcr(preserveDraft: Boolean = false) {
        val current = mutable.value.jdOcr
        jdOcrRequestId += 1
        jdOcrJob?.cancel()
        jdOcrJob = null
        jdAiCall?.cancel()
        jdAiCall = null
        mutable.value = mutable.value.copy(jdOcr = cancelJdOcrState(current, preserveDraft))
    }

    fun setQuestion(value: String) { mutable.value = mutable.value.copy(question = value) }

    fun setRemoteQuestionEnabled(enabled: Boolean) {
        if (enabled && !RemoteQuestionLibrary.isValidBaseUrl(mutable.value.remoteQuestionBaseUrl)) return
        if (!enabled) {
            healthCheckJob?.cancel()
            healthCheckJob = null
        }
        contextPrefs.edit().putBoolean("remote_question_enabled", enabled).apply()
        mutable.value = mutable.value.copy(remoteQuestionEnabled = enabled,
            remoteQuestionStatus = if (enabled) "" else "题库已关闭",
            remoteHealthStatus = if (enabled) mutable.value.remoteHealthStatus else "题库已关闭",
            remoteQuestionSources = emptyList())
    }

    fun setRemoteQuestionBaseUrl(baseUrl: String): Boolean {
        val normalized = if (baseUrl.isBlank()) "" else RemoteQuestionLibrary.normalizeBaseUrl(baseUrl) ?: return false
        contextPrefs.edit().putString("remote_question_base_url", normalized).apply()
        mutable.value = mutable.value.copy(remoteQuestionBaseUrl = normalized)
        return true
    }

    fun checkRemoteQuestionConnection() {
        if (!mutable.value.remoteQuestionEnabled || healthCheckJob?.isActive == true) return
        healthCheckJob = viewModelScope.launch {
            mutable.value = mutable.value.copy(remoteHealthStatus = "正在连接题库…")
            val available = RemoteQuestionLibrary.checkHealthWithin(baseUrl = mutable.value.remoteQuestionBaseUrl) == true
            mutable.value = mutable.value.copy(remoteHealthStatus =
                if (available) "题库连接正常" else "题库暂不可用，回答仍可继续")
            healthCheckJob = null
        }
    }

    private fun syncOralHistory(state: InterviewState = mutable.value): InterviewState =
        state.copy(oralHistory = oralSession.history.map { it.toHistoryItem() })

    private fun cancelInFlightForOralChange(questionId: Long, revision: Int, now: Long) {
        val current = mutable.value
        val same = oralAnswers.activeQuestionId == questionId && oralAnswers.activeRevision == revision
        if (same) return
        cancelTurnTranslationScope(activeUiTurnTranslationScope)
        clearTranslationRetryContext()
        oralAnswers.invalidate()
        oralAnswers.cancelActiveRequest(now)
        retrievalJob?.cancel()
        retrievalJob = null
        healthCheckJob?.cancel()
        healthCheckJob = null
        request?.cancel()
        request = null
        val stoppedKey = oralAnswers.activeDedupKey
        oralAnswers.clearDedupKey()
        if (stoppedKey != null) transcriptQuestionDispatcher.onAnswerStopped(stoppedKey)
        if (current.generating) mutable.value = current.copy(
            generating = false,
            answerRetryAttempt = 0,
            answerRetryMax = 0,
            answerRetryReason = "",
        )
    }

    private fun handleOralAction(action: OralSessionAction) {
        val now = System.currentTimeMillis()
        when (action) {
            is OralSessionAction.Wait -> {
                liveDiagnostics?.record(LiveDiagnosticEventKind.SUBMIT_BLOCKED, source = "ORAL_SESSION",
                    questionId = action.record.id, revision = action.record.revision, outcome = "wait_fragment",
                    errorClass = action.missing.joinToString("|").take(32),
                    chars = action.record.rawText.length)
                cancelInFlightForOralChange(action.record.id, action.record.revision, now)
                oralAnswers.setActiveQuestion(action.record.id, action.record.revision)
                val updated = mutable.value.copy(
                    activeQuestion = action.record.displayText.ifBlank { action.record.rawText },
                    activeQuestionRaw = action.record.rawText,
                    activeQuestionCorrections = emptyList(),
                    activeQuestionIsFollowUp = action.record.isFollowUp,
                    activeQuestionTranslation = "",
                    activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                    activeQuestionId = action.record.id,
                    activeQuestionRevision = action.record.revision,
                    oralStatus = OralQuestionStatus.LISTENING,
                    activeQuestionNeedsDetail = "",
                    answer = "",
                    answerShort = "",
                    answerShortChinese = "",
                    showFullAnswer = false,
                    answerChinese = "",
                    answerTranslationStatus = BilingualTranslationStatus.IDLE,
                    answerTranslationError = "",
                    answerError = "",
                    generating = false,
                    translationRetryMessage = "",
                    translationRetryBlocked = false,
                    pipelineStage = AssistPipelineStage.SPEECH_SEGMENT_READY,
                    notice = "",
                )
                mutable.value = syncOralHistory(updated)
            }
            is OralSessionAction.NeedsDetail -> {
                liveDiagnostics?.record(LiveDiagnosticEventKind.SUBMIT_BLOCKED, source = "ORAL_SESSION",
                    questionId = action.record.id, revision = action.record.revision, outcome = "needs_detail",
                    chars = action.record.rawText.length)
                cancelInFlightForOralChange(action.record.id, action.record.revision, now)
                oralAnswers.setActiveQuestion(action.record.id, action.record.revision)
                val updated = mutable.value.copy(
                    activeQuestion = action.record.displayText.ifBlank { action.record.rawText },
                    activeQuestionRaw = action.record.rawText,
                    activeQuestionCorrections = emptyList(),
                    activeQuestionIsFollowUp = action.record.isFollowUp,
                    activeQuestionTranslation = "",
                    activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                    activeQuestionId = action.record.id,
                    activeQuestionRevision = action.record.revision,
                    oralStatus = OralQuestionStatus.NEEDS_DETAIL,
                    activeQuestionNeedsDetail = action.detail,
                    answer = "",
                    answerShort = "",
                    answerShortChinese = "",
                    showFullAnswer = false,
                    answerChinese = "",
                    answerTranslationStatus = BilingualTranslationStatus.IDLE,
                    answerTranslationError = "",
                    answerError = "",
                    generating = false,
                    translationRetryMessage = "",
                    translationRetryBlocked = false,
                    pipelineStage = AssistPipelineStage.NOT_QUESTION,
                    notice = action.detail,
                )
                mutable.value = syncOralHistory(updated)
            }
            is OralSessionAction.Submit -> {
                liveDiagnostics?.record(LiveDiagnosticEventKind.QUESTION_JUDGED, source = "ORAL_SESSION",
                    questionId = action.record.id, revision = action.record.revision,
                    outcome = if (action.followUp) "submit_followup" else "submit",
                    errorClass = if (action.record.frame.requiresSemanticCheck) "semantic_check" else "",
                    chars = action.record.rawText.length)
                if (action.record.id != oralAnswers.activeQuestionId) {
                    cancelInFlightForOralChange(action.record.id, action.record.revision, now)
                    questions.clearQueued()
                }
                oralAnswers.setActiveQuestion(action.record.id, action.record.revision)
                val updated = mutable.value.copy(
                    activeQuestion = action.record.displayText.ifBlank { action.record.rawText },
                    activeQuestionRaw = action.record.rawText,
                    activeQuestionCorrections = emptyList(),
                    activeQuestionIsFollowUp = action.followUp,
                    activeQuestionTranslation = "",
                    activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                    activeQuestionId = action.record.id,
                    activeQuestionRevision = action.record.revision,
                    oralStatus = OralQuestionStatus.ANSWERING,
                    activeQuestionNeedsDetail = "",
                    answer = "",
                    answerShort = "",
                    answerShortChinese = "",
                    showFullAnswer = false,
                    answerChinese = "",
                    answerTranslationStatus = BilingualTranslationStatus.IDLE,
                    answerTranslationError = "",
                    answerError = "",
                    generating = false,
                    translationRetryMessage = "",
                    translationRetryBlocked = false,
                    pipelineStage = AssistPipelineStage.ANSWER_PENDING,
                    notice = "",
                )
                mutable.value = syncOralHistory(updated)
            }
            is OralSessionAction.Update, is OralSessionAction.Reanswer -> {
                val record = when (action) {
                    is OralSessionAction.Update -> action.record
                    is OralSessionAction.Reanswer -> action.record
                    else -> error("unreachable")
                }
                val inPlaceCorrection = action is OralSessionAction.Update &&
                    action.previousRevision == record.revision
                if (inPlaceCorrection) {
                    // LIVE-13: selected online correction updates transcript/question text in place without
                    // cancelling the answer or triggering a second submission for the same question.
                    liveDiagnostics?.record(LiveDiagnosticEventKind.CORRECTION_APPLIED, source = "ORAL_SESSION",
                        questionId = record.id, revision = record.revision, outcome = "in_place",
                        chars = record.displayText.length)
                    val current = mutable.value
                    if (current.activeQuestionId == record.id) {
                        clearTranslationRetryContext()
                        mutable.value = syncOralHistory(current.copy(
                            activeQuestion = record.displayText.ifBlank { record.rawText },
                            activeQuestionRaw = record.rawText,
                            translationRetryMessage = "",
                            translationRetryBlocked = false,
                        ))
                    } else {
                        mutable.value = syncOralHistory(current)
                    }
                    return
                }
                cancelInFlightForOralChange(record.id, record.revision, now)
                oralAnswers.setActiveQuestion(record.id, record.revision)
                val updated = mutable.value.copy(
                    activeQuestion = record.displayText.ifBlank { record.rawText },
                    activeQuestionRaw = record.rawText,
                    activeQuestionCorrections = emptyList(),
                    activeQuestionIsFollowUp = record.isFollowUp,
                    activeQuestionTranslation = "",
                    activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                    activeQuestionId = record.id,
                    activeQuestionRevision = record.revision,
                    oralStatus = OralQuestionStatus.ANSWERING,
                    activeQuestionNeedsDetail = "",
                    answer = "",
                    answerShort = "",
                    answerShortChinese = "",
                    showFullAnswer = false,
                    answerChinese = "",
                    answerTranslationStatus = BilingualTranslationStatus.IDLE,
                    answerTranslationError = "",
                    answerError = "",
                    generating = false,
                    translationRetryMessage = "",
                    translationRetryBlocked = false,
                    pipelineStage = AssistPipelineStage.ANSWER_PENDING,
                    notice = "",
                )
                mutable.value = syncOralHistory(updated)
            }
            is OralSessionAction.Duplicate -> {
                liveDiagnostics?.record(LiveDiagnosticEventKind.SUBMIT_BLOCKED, source = "ORAL_SESSION",
                    questionId = action.record.id, revision = action.record.revision, outcome = "duplicate",
                    chars = action.record.rawText.length)
                mutable.value = syncOralHistory(mutable.value.copy(notice = "已识别为同一问题，未重复请求"))
            }
            is OralSessionAction.Ignore -> {
                val blocked = action.reason == "self_speaker" || action.reason == "filler"
                liveDiagnostics?.record(
                    if (blocked) LiveDiagnosticEventKind.SUBMIT_BLOCKED else LiveDiagnosticEventKind.QUESTION_JUDGED,
                    source = "ORAL_SESSION",
                    outcome = if (action.reason == "self_speaker") "voiceprint_self" else "ignore:${action.reason.take(24)}",
                    chars = action.rawText.length,
                )
            }
        }
    }

    private fun scheduleFragmentFlushIfNeeded() {
        fragmentFlushJob?.cancel()
        val oral = transcriptQuestionDispatcher.oralSession()
        val oralPending = oral != null && oral.hasPending
        if (!mutable.value.autoAssist || (!oralPending && !questions.hasPendingFragment())) {
            fragmentFlushJob = null
            return
        }
        if (oralPending) {
            val waitMs = ((oral?.pendingDeadlineMs ?: System.currentTimeMillis()) - System.currentTimeMillis() + 40L)
                .coerceAtLeast(40L)
            fragmentFlushJob = viewModelScope.launch {
                delay(waitMs)
                if (!mutable.value.autoAssist) return@launch
                val actions = transcriptQuestionDispatcher.tickOral(
                    isGenerating = { mutable.value.generating },
                    canSubmit = { mutable.value.answerError.isBlank() },
                    submitAnswer = ::startAnswer,
                )
                if (actions.isNotEmpty()) {
                    val updated = mutable.value
                    mutable.value = syncOralHistory(updated.copy(
                        queuedQuestions = questions.size,
                        pipelineStage = resolveAutoAssistPipelineStage(
                            currentStage = updated.pipelineStage,
                            transcriptStage = TranscriptStore.state.value.stage,
                            newFinalizedSpeech = true,
                            generating = updated.generating,
                            hasAnswerError = updated.answerError.isNotBlank(),
                            queuedQuestions = questions.size,
                            lastDecision = null,
                            hasActiveQuestion = updated.activeQuestion.isNotBlank(),
                        ),
                    ))
                    drain()
                }
                scheduleFragmentFlushIfNeeded()
            }
            return
        }
        fragmentFlushJob = viewModelScope.launch {
            delay(QuestionQueue.FRAGMENT_TIMEOUT_MS + 120L)
            if (!mutable.value.autoAssist) return@launch
            val flushed = transcriptQuestionDispatcher.flushExpiredFragments(
                isGenerating = { mutable.value.generating },
                canSubmit = { mutable.value.answerError.isBlank() },
                hasConversationContext = mutable.value.history.isNotEmpty(),
                topicContextKey = "live",
                submitAnswer = ::startAnswer,
            )
            if (flushed != null) {
                val updated = mutable.value
                mutable.value = updated.copy(
                    queuedQuestions = questions.size,
                    pipelineStage = resolveAutoAssistPipelineStage(
                        currentStage = updated.pipelineStage,
                        transcriptStage = TranscriptStore.state.value.stage,
                        newFinalizedSpeech = true,
                        generating = updated.generating,
                        hasAnswerError = updated.answerError.isNotBlank(),
                        queuedQuestions = questions.size,
                        lastDecision = flushed.decision,
                        hasActiveQuestion = updated.activeQuestion.isNotBlank(),
                    ),
                )
                drain()
            }
        }
    }

    fun setAutoAssist(enabled: Boolean, keepNotice: Boolean = false) {
        if (enabled == mutable.value.autoAssist) return
        if (enabled && !configured()) return
        fragmentFlushJob?.cancel()
        fragmentFlushJob = null
        questions.baseline(TranscriptStore.state.value.finalizedCount)
        observedTranscriptCount = TranscriptStore.state.value.finalizedCount
        if (enabled) transcriptQuestionDispatcher.resetOralSession(preserveConsumed = true)
        if (!enabled) stopLocalMicTrigger()
        val liveTranscript = if (enabled) latestLiveTranscript(TranscriptStore.state.value) else ("" to false)
        mutable.value = mutable.value.copy(
            autoAssist = enabled,
            queuedQuestions = 0,
            pendingTriggerQuestion = "",
            latestTranscriptLine = liveTranscript.first,
            latestTranscriptFinal = liveTranscript.second,
            localMicTriggerActive = if (enabled) mutable.value.localMicTriggerActive else false,
            localMicTriggerStatus = if (enabled) mutable.value.localMicTriggerStatus else "本地麦克风触发已关闭",
            skippedSelfCandidates = emptyList(),
            skippedSelfOverflowCount = 0,
            notice = when {
                keepNotice -> mutable.value.notice
                enabled -> "自动辅助已开启，等待新的转写定稿"
                else -> "自动辅助已暂停"
            },
        )
        if (enabled && mutable.value.localMicTriggerConsent &&
            mutable.value.spokenTriggerMode != SpokenTriggerMode.AUTO) {
            startLocalMicTriggerIfReady()
        }
    }

    /** LIVE-19: selects AUTO / SPOKEN_TRIGGER / HYBRID; persisted locally. Default HYBRID. */
    internal fun setSpokenTriggerMode(mode: SpokenTriggerMode) {
        contextPrefs.edit().putString("spoken_trigger_mode", mode.wire).apply()
        mutable.value = mutable.value.copy(spokenTriggerMode = mode, spokenTriggerStatus = "")
        if (mode == SpokenTriggerMode.AUTO) {
            stopLocalMicTrigger()
            mutable.value = mutable.value.copy(localMicTriggerActive = false, localMicTriggerStatus = "")
        } else if (mutable.value.localMicTriggerConsent && mutable.value.autoAssist) {
            startLocalMicTriggerIfReady()
        }
    }

    fun setSpokenTriggerWords(raw: String) {
        val words = SpokenTriggerWords.parse(raw)
        contextPrefs.edit().putString("spoken_trigger_words", SpokenTriggerWords.format(words)).apply()
        mutable.value = mutable.value.copy(spokenTriggerWords = words)
    }

    /** Standalone immediate-answer fallback button (no trigger word required, no microphone access). */
    fun triggerImmediateAnswer() {
        if (!configured()) return
        val current = mutable.value
        val transcript = TranscriptStore.state.value
        val decision = transcriptQuestionDispatcher.submitManual(
            typedQuestion = null,
            transcript = transcript,
            mode = current.spokenTriggerMode,
            inFlight = current.generating,
            topicKey = "live",
            correctedFinalized = correctedFinalized(transcript),
        )
        handleTriggerDecision(decision)
        if (decision.submitted) {
            startAnswer(decision.question, preservePartial = false, dispatchedDedupKey = null, manualRequest = true)
        } else {
            mutable.value = mutable.value.copy(pendingTriggerQuestion =
                transcriptQuestionDispatcher.pendingTriggerText().orEmpty())
        }
    }

    /** Explicit consent toggle for the optional local-mic trigger channel (default OFF). */
    fun setLocalMicTriggerEnabled(enabled: Boolean) {
        contextPrefs.edit().putBoolean("local_mic_trigger_consent", enabled).apply()
        mutable.value = mutable.value.copy(localMicTriggerConsent = enabled)
        recordLocalMicDiagnostic(if (enabled) "consent_enabled" else "consent_disabled")
        if (!enabled) {
            stopLocalMicTrigger()
            mutable.value = mutable.value.copy(localMicTriggerActive = false,
                localMicTriggerStatus = "本地麦克风触发已关闭")
            return
        }
        startLocalMicTriggerIfReady()
    }

    fun refreshLocalMicTriggerStatus() {
        if (mutable.value.localMicTriggerConsent) startLocalMicTriggerIfReady()
    }

    fun onAppForegrounded() {
        appInForeground = true
        if (mutable.value.localMicTriggerConsent && mutable.value.autoAssist &&
            mutable.value.spokenTriggerMode != SpokenTriggerMode.AUTO
        ) {
            startLocalMicTriggerIfReady()
        }
        triggerRecommendedBankDailyCheck()
    }

    private fun triggerRecommendedBankDailyCheck() {
        if (recommendedBankCheckJob?.isActive == true) return
        val controller = localKnowledgeControllerOrNull() ?: return
        recommendedBankCheckJob = viewModelScope.launch {
            runCatching { controller.checkRecommendedBankIfDue() }
        }
    }

    private fun recordLocalMicDiagnostic(outcome: String, errorClass: String = "") {
        liveDiagnostics?.record(
            LiveDiagnosticEventKind.LOCAL_MIC_STATUS,
            source = "LOCAL_MIC",
            outcome = outcome,
            errorClass = errorClass,
        )
    }

    fun onAppBackgrounded() {
        appInForeground = false
        if (!mutable.value.localMicTriggerConsent) return
        stopLocalMicTrigger()
        val status = "应用退到后台，本地麦克风触发已安全停止（未声明麦克风前台服务）；返回应用后可重新开启，仍可使用立即回答按钮"
        mutable.value = mutable.value.copy(localMicTriggerActive = false, localMicTriggerStatus = status)
        recordLocalMicDiagnostic("background_stop")
    }

    private var localMicTrigger: LocalMicTriggerChannel? = null
    private var localMicStartPending = false
    private var appInForeground = true
    private var viewModelCleared = false

    private fun startLocalMicTriggerIfReady() {
        if (viewModelCleared) return
        val current = mutable.value
        if (!current.autoAssist) {
            stopLocalMicTrigger()
            mutable.value = mutable.value.copy(
                localMicTriggerActive = false,
                localMicTriggerStatus = "自动辅助暂停中，本地麦克风触发未启动",
            )
            return
        }
        val existing = localMicTrigger
        if (existing != null) {
            if (existing.isRunning()) return
            if (!existing.hasExited()) {
                // The old capture/decoder worker is still exiting (for example a blocking decode).
                // Never stack a second channel on top of it; retry only after confirmed exit.
                localMicStartPending = true
                mutable.value = mutable.value.copy(
                    localMicTriggerActive = false,
                    localMicTriggerStatus = "上一次本地麦克风触发正在安全退出，退出后将自动重试；仍可使用立即回答按钮",
                )
                return
            }
            // Workers already released model/PCM (the exit callback may still be queued on main).
            localMicTrigger = null
        }
        val app = getApplication<Application>()
        val store = OfflineAsrModelStore.get(app)
        val conflict = LocalMicTriggerChannel.detectMicrophoneConflict(app)
        val warning = LocalMicTriggerChannel.readinessWarning(
            context = app,
            mode = current.spokenTriggerMode,
            consent = current.localMicTriggerConsent,
            modelInstalled = store.state.value.installed,
            meetingMicrophoneConflict = conflict.kind != MicConflictKind.NONE,
            appInForeground = appInForeground,
            conflictKind = conflict.kind,
        )
        if (warning != null) {
            stopLocalMicTrigger()
            mutable.value = mutable.value.copy(localMicTriggerActive = false,
                localMicTriggerStatus = "$warning；可继续使用立即回答按钮")
            recordLocalMicDiagnostic(
                "unavailable",
                errorClass = if (conflict.kind != MicConflictKind.NONE) {
                    conflict.diagnosticTag()
                } else {
                    localMicStatusClass(warning)
                },
            )
            return
        }
        var created: LocalMicTriggerChannel? = null
        val latestStatus = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val channel = LocalMicTriggerChannel.create(
            context = app,
            openDecoder = {
                val resolved = store.resolveActiveModel()
                SenseVoiceDecoder(resolved.modelFile, resolved.tokensFile, "auto")
            },
            onStatus = { status ->
                latestStatus.set(status)
                recordLocalMicDiagnostic("channel_status", errorClass = localMicStatusClass(status))
                main.post {
                    if (!viewModelCleared && localMicTrigger === created) {
                        mutable.value = mutable.value.copy(
                            localMicTriggerStatus = status,
                            localMicTriggerActive = created?.isRunning() == true,
                        )
                    }
                }
            },
            onUtterance = { text ->
                main.post {
                    if (!viewModelCleared && localMicTrigger === created && created?.isRunning() == true) {
                        handleLocalMicUtterance(text)
                    }
                }
            },
            onExited = {
                recordLocalMicDiagnostic("exited")
                main.post {
                    if (!viewModelCleared && localMicTrigger === created) {
                        localMicTrigger = null
                        if (localMicStartPending) {
                            localMicStartPending = false
                            startLocalMicTriggerIfReady()
                        } else {
                            mutable.value = mutable.value.copy(localMicTriggerActive = false)
                        }
                    }
                }
            },
        )
        created = channel
        localMicTrigger = channel
        localMicStartPending = false
        val started = channel.start()
        mutable.value = mutable.value.copy(
            localMicTriggerActive = started && channel.isRunning(),
            localMicTriggerStatus = if (started) {
                "本地麦克风触发已开启：音频仅在本机内存处理，不上传不保存"
            } else {
                // onStatus runs synchronously on failure; read the captured reason before the queued
                // main-thread update lands so a previous stale "已开启" status is never shown.
                latestStatus.get()?.takeIf { it.isNotBlank() }
                    ?: "本地麦克风触发不可用，请使用立即回答按钮"
            },
        )
    }

    private fun stopLocalMicTrigger() {
        localMicStartPending = false
        val channel = localMicTrigger ?: return
        channel.stop(notify = false)
        if (channel.hasExited()) {
            // If workers exited before we read state, drop the reference immediately; the queued
            // exit callback is identity-guarded and becomes a no-op.
            localMicTrigger = null
        }
    }

    private fun handleLocalMicUtterance(text: String) {
        if (!configured()) return
        val current = mutable.value
        if (!current.localMicTriggerConsent || current.spokenTriggerMode == SpokenTriggerMode.AUTO) return
        val decision = transcriptQuestionDispatcher.onVerifiedUserTrigger(
            text = text,
            mode = current.spokenTriggerMode,
            triggerWords = current.spokenTriggerWords,
            inFlight = current.generating,
            topicKey = "live",
        )
        handleTriggerDecision(decision)
        recordLocalMicDiagnostic(
            outcome = if (decision.submitted) "trigger_submitted" else "trigger_rejected",
            errorClass = if (decision.submitted) "" else decision.reason.name,
        )
        if (decision.submitted) {
            startAnswer(decision.question, preservePartial = false, dispatchedDedupKey = null)
        }
    }

    private fun handleTriggerDecision(decision: TriggerDecision) {
        val manual = decision.source == "manual"
        val status = when {
            decision.submitted -> if (manual) "已提交问题：${decision.question.take(48)}"
                else "语音触发已发送：${decision.question.take(48)}"
            decision.reason == TriggerRejectReason.CONCURRENT -> if (manual) "正在生成回答，请稍候再试"
                else "正在生成回答，已忽略重复触发"
            decision.reason == TriggerRejectReason.DUPLICATE -> if (manual) "重复提交已忽略"
                else "重复触发已忽略"
            decision.reason == TriggerRejectReason.STALE -> "该问题已回答，未重复发送"
            decision.reason == TriggerRejectReason.NO_PENDING_FRAGMENT -> if (manual)
                "暂无可回答的最新面试官问题，请等待转写或输入问题"
                else "暂无可回答的完整面试官问题"
            decision.reason == TriggerRejectReason.EMPTY_REQUEST -> "问题为空，未发送"
            decision.reason == TriggerRejectReason.FALSE_TRIGGER -> "识别到面试官确认语，未触发回答"
            decision.reason == TriggerRejectReason.NOT_USER -> "未确认为本人触发，已忽略（可使用立即回答按钮）"
            decision.reason == TriggerRejectReason.MODE_AUTO -> ""
            else -> ""
        }
        mutable.value = mutable.value.copy(
            spokenTriggerStatus = status,
            pendingTriggerQuestion = transcriptQuestionDispatcher.pendingTriggerText().orEmpty(),
        )
    }

    /** Manually confirms a specific locally held SELF-skipped question so misclassification never drops questions. */
    fun confirmSkippedSelfQuestion(finalIndex: Long) {
        if (!configured()) return
        val confirmed = questions.confirmSkippedSelfCandidate(finalIndex) ?: return
        mutable.value = mutable.value.copy(
            skippedSelfCandidates = questions.skippedSelfCandidates(),
            skippedSelfOverflowCount = questions.skippedSelfOverflowCount(),
            queuedQuestions = questions.size,
            pipelineStage = if (mutable.value.generating) mutable.value.pipelineStage else AssistPipelineStage.ANSWER_PENDING,
            notice = "",
        )
        if (!mutable.value.generating && mutable.value.answerError.isNotBlank()) {
            // If previous answer failed, start the user-confirmed question directly.
            val item = questions.nextQueued()
            mutable.value = mutable.value.copy(queuedQuestions = questions.size)
            startAnswer(item?.prompt ?: confirmed.correctedText, preservePartial = false, dispatchedDedupKey = null)
        } else {
            drain()
        }
    }

    /** Dismisses one locally held SELF-skipped candidate without sending anything to any provider. */
    fun dismissSkippedSelfQuestion(finalIndex: Long) {
        questions.dismissSkippedSelfCandidate(finalIndex)
        mutable.value = mutable.value.copy(
            skippedSelfCandidates = questions.skippedSelfCandidates(),
            skippedSelfOverflowCount = questions.skippedSelfOverflowCount(),
        )
    }

    /** Dismisses all locally held SELF-skipped candidates without sending anything to any provider. */
    fun dismissAllSkippedSelfQuestions() {
        questions.dismissAllSkippedSelfCandidates()
        mutable.value = mutable.value.copy(
            skippedSelfCandidates = emptyList(),
            skippedSelfOverflowCount = 0,
        )
    }

    internal fun assistSetupNotices(): List<String> = buildList {
        val current = mutable.value
        if (current.resume.isBlank()) add("请在准备页导入并选择本场简历")
        if (current.jd.isBlank()) add("请在准备页填写岗位 JD")
        val secrets = credentials()
        if (selectedTextProvider(secrets) == null) {
            add("请在服务设置中配置并选择文本 AI 服务商和模型")
        }
        asrConfigurationError(secrets)?.let(::add)
    }

    fun loadSample() {
        val sample = ResumeDocument("sample", "模拟简历", "林晓，后端开发工程师。负责 Java 订单查询服务的 MySQL 慢查询定位和 Redis 缓存降级。索引调优后压测 p95 从 320 ms 降至 210 ms。")
        saveResumes(mutable.value.resumes.filterNot { it.id == sample.id } + sample, sample.id)
        setJd("后端性能工程师。关注 MySQL 执行计划、索引、Redis 缓存和 p95 延迟。")
        setQuestion("请结合你的订单查询项目，说明怎么进一步提升服务性能。")
    }

    fun preview() {
        if (mutable.value.generating) return
        if (mutable.value.answerError.isNotBlank()) return notice("请先重试当前回答，或提交另一个问题")
        val previewEnglish = mutable.value.language != InterviewLanguageMode.ZH_CN.wireValue
        val previewRaw = mockAnswer(if (previewEnglish) "en-US" else "zh-CN")
        val previewParsed = BilingualTranslation.parseStreamingResponse(previewRaw, expectTranslationHeader = false, isFinal = true)
        val previewFull = previewParsed.answerBody.ifBlank { previewRaw }
        val previewFullChinese = if (previewEnglish) previewParsed.embeddedChineseAnswer else ""
        mutable.value = mutable.value.copy(
            answer = previewFull,
            answerShort = previewParsed.shortAnswer.ifBlank { previewFull },
            answerShortChinese = previewParsed.shortChineseAnswer,
            showFullAnswer = false,
            answerChinese = previewFullChinese,
            answerTranslationStatus = if (previewEnglish) BilingualTranslationStatus.READY else BilingualTranslationStatus.NOT_NEEDED,
            answerTranslationError = "",
            activeAnswerEffectiveLanguage = if (previewEnglish) "en-US" else "zh-CN",
            activeQuestion = "",
            activeQuestionTranslation = if (previewEnglish) "你会如何定位并验证线上性能瓶颈？" else "",
            activeQuestionTranslationStatus = if (previewEnglish) BilingualTranslationStatus.READY else BilingualTranslationStatus.IDLE,
            activeQuestionTranslationError = "",
            showingOfflinePreview = true,
            remoteQuestionSources = emptyList(),
            remoteQuestionStatus = "",
            localKnowledgeStatus = "",
            localKnowledgeSources = emptyList(),
            notice = "离线示例（固定模拟回答）",
        )
    }

    private fun configured(): Boolean {
        if (answerRequesterForTest != null) return true
        if (mutable.value.resume.isBlank() || mutable.value.jd.isBlank()) {
            notice("请先选择本场简历并填写岗位 JD"); return false
        }
        val secrets = credentials()
        if (selectedTextProvider(secrets) == null) {
            notice("请在服务设置中配置并选择文本 AI 服务商和模型"); return false
        }
        return true
    }

    internal fun enqueueQuestionForTest(question: String) {
        questions.enqueue(question)
        mutable.value = mutable.value.copy(queuedQuestions = questions.size)
        drain()
    }

    internal fun submit(transcript: TranscriptState, latestTranscript: Boolean = false) {
        if (!configured()) return
        val current = mutable.value
        val typed = current.question.trim()
        val typedQuestion = if (!latestTranscript && typed.isNotEmpty()) typed else null
        val decision = transcriptQuestionDispatcher.submitManual(
            typedQuestion = typedQuestion,
            transcript = transcript,
            mode = current.spokenTriggerMode,
            inFlight = current.generating,
            topicKey = "live",
            correctedFinalized = if (typedQuestion == null) correctedFinalized(transcript) else null,
        )
        handleTriggerDecision(decision)
        if (decision.submitted) {
            val preserve = current.answerError.isNotBlank() && decision.question == current.activeQuestion
            startAnswer(
                decision.question,
                preservePartial = preserve,
                dispatchedDedupKey = null,
                manualRequest = true,
            )
        } else {
            mutable.value = mutable.value.copy(pendingTriggerQuestion =
                transcriptQuestionDispatcher.pendingTriggerText().orEmpty())
        }
    }

    private fun drain() {
        if (mutable.value.answerError.isNotBlank()) return
        transcriptQuestionDispatcher.drain(
            isGenerating = { mutable.value.generating },
            canSubmit = { mutable.value.answerError.isBlank() },
            submitAnswer = ::startAnswer,
        )
    }
    internal fun exportAutoQuestionDiagnostics(): String =
        if (BuildConfig.DEBUG) transcriptQuestionDispatcher.exportDiagnostics() else ""

    internal fun retryAnswer() {
        val current = mutable.value
        if (current.generating || current.answerError.isBlank() || current.activeQuestion.isBlank() || !configured()) return
        transcriptQuestionDispatcher.onAnswerRetry()
        startAnswer(
            current.activeQuestion,
            preservePartial = true,
            oralQuestionIdParam = current.activeQuestionId,
            oralRevisionParam = current.activeQuestionRevision,
        )
    }

    /**
     * Translation-only retry: re-requests ONLY the failed Chinese translation target(s) for the
     * current turn snapshot. NEVER calls startAnswer/retryAnswer, NEVER re-sends resume/JD/history,
     * NEVER creates a new turn, and discards stale callbacks after topic/session/turn changes.
     */
    internal fun retryTranslation() {
        val current = mutable.value
        val context = activeTranslationRetryContext
        if (context != null &&
            !LocalKnowledgeHistoryGuard.isProvenanceAuthorized(
                context.knowledgeProvenance,
                localKnowledgeControllerOrNull(),
            )
        ) {
            val msg = "本地知识库授权已变更，无法重试上一轮翻译"
            mutable.value = current.copy(
                notice = msg,
                translationRetryMessage = msg,
                translationRetryBlocked = true,
            )
            return
        }
        val contextCurrent = context != null && isTranslationRetryContextCurrent(context)
        val decision = TranslationRetryPolicy.plan(current, context, contextCurrent)
        if (!decision.allowed) {
            val msg = decision.message
            mutable.value = current.copy(
                notice = msg,
                translationRetryMessage = msg,
                translationRetryBlocked = true,
            )
            return
        }
        if (translationRequesterForTest == null && !configured()) {
            val msg = "请先完成服务配置后再重试翻译"
            mutable.value = mutable.value.copy(
                notice = msg,
                translationRetryMessage = msg,
                translationRetryBlocked = true,
            )
            return
        }
        val snapshot = context ?: return
        val plan = decision.plan
        val requestId = translationRetryRequestId.incrementAndGet()
        cancelTranslationRetryCalls()
        val now = mutable.value
        mutable.value = now.copy(
            notice = "",
            translationRetryMessage = "",
            translationRetryBlocked = false,
            activeQuestionTranslationStatus = if (plan.retryQuestionTranslation) {
                BilingualTranslationStatus.STREAMING
            } else {
                now.activeQuestionTranslationStatus
            },
            activeQuestionTranslationError = if (plan.retryQuestionTranslation) "" else now.activeQuestionTranslationError,
            answerTranslationStatus = if (plan.retryAnswerTranslation) {
                BilingualTranslationStatus.STREAMING
            } else {
                now.answerTranslationStatus
            },
            answerTranslationError = if (plan.retryAnswerTranslation) "" else now.answerTranslationError,
        )
        if (plan.retryQuestionTranslation) launchQuestionTranslationRetry(requestId, snapshot)
        if (plan.retryAnswerTranslation) launchAnswerTranslationRetry(requestId, snapshot)
    }

    private fun isTranslationRetryContextCurrent(context: TranslationRetryTurnContext): Boolean {
        if (activeTranslationRetryContext !== context) return false
        if (context.sessionGeneration != sessionTranslationGeneration.get()) return false
        if (!context.matchesActiveState(mutable.value)) return false
        if (isRequestSessionDeletedOrSwitched(context.requestSessionId, context.historyWriteToken)) return false
        if (!LocalKnowledgeHistoryGuard.isProvenanceAuthorized(
                context.knowledgeProvenance,
                localKnowledgeControllerOrNull(),
            )
        ) {
            return false
        }
        val historyState = runCatching { historyController().state.value }.getOrNull()
        if (historyState != null) {
            if (historyState.liveSessionEpoch != context.requestSessionEpoch) return false
            if (context.sessionId != null && historyState.activeLiveSessionId != null &&
                historyState.activeLiveSessionId != context.sessionId
            ) {
                return false
            }
        }
        return true
    }

    private fun isTranslationRetryRequestValid(requestId: Long, context: TranslationRetryTurnContext): Boolean =
        translationRetryRequestId.get() == requestId && isTranslationRetryContextCurrent(context)

    private fun resolveTranslationRetryRequester(): LiveAnswerRequester? {
        translationRequesterForTest?.let { return it }
        if (answerRequesterForTest != null) return null
        return { creds, prompt, questionText, onTok, onDone ->
            InterviewNetwork.requestAnswer(
                creds,
                prompt,
                questionText,
                purpose = AnswerPurpose.BILINGUAL_TRANSLATION,
                onToken = onTok,
                onDone = onDone,
            )
        }
    }

    private fun launchQuestionTranslationRetry(requestId: Long, snapshot: TranslationRetryTurnContext) {
        val requester = resolveTranslationRetryRequester() ?: run {
            markQuestionTranslationRetryFailed(requestId, snapshot, "中文对照暂不可用")
            return
        }
        val creds = credentials()
        val prompt = BilingualTranslation.questionChineseTranslationPrompt(snapshot.preserveTerms)
        val authGate = TranslationAuthorizationGate(localKnowledgeControllerOrNull()) {
            snapshot.knowledgeProvenance
        }
        val buffer = StringBuilder()
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val onTok: (String) -> Unit = { token ->
            main.post {
                if (finished.get() || !isTranslationRetryRequestValid(requestId, snapshot)) return@post
                synchronized(buffer) { buffer.append(token) }
            }
        }
        val onDone: (String?) -> Unit = { error ->
            main.post {
                if (!finished.compareAndSet(false, true)) return@post
                if (!isTranslationRetryRequestValid(requestId, snapshot)) return@post
                if (!error.isNullOrBlank()) {
                    markQuestionTranslationRetryFailed(requestId, snapshot, error)
                    return@post
                }
                val raw = synchronized(buffer) { buffer.toString() }
                val parsed = BilingualTranslation.parseQuestionChineseTranslationRetry(raw)
                if (parsed.isBlank()) {
                    markQuestionTranslationRetryFailed(requestId, snapshot, "题目中文释义解析失败，请重试")
                    return@post
                }
                val consistency = BilingualTranslation.checkNumericConsistency(snapshot.displayQuestion, parsed)
                if (!consistency.isConsistent) {
                    markQuestionTranslationRetryFailed(requestId, snapshot, "题目中文释义与英文数字或单位不一致，请重试")
                    return@post
                }
                applyQuestionTranslationRetrySuccess(requestId, snapshot, parsed)
            }
        }
        var requesterFailed = false
        val call = authGate.sendIfAuthorized(
            recheck = { isTranslationRetryRequestValid(requestId, snapshot) },
            send = {
                runCatching {
                    requester(creds, prompt, snapshot.displayQuestion, onTok, onDone)
                }.onFailure { error ->
                    requesterFailed = true
                    onDone(error.message ?: "题目中文释义请求失败")
                }.getOrNull()
            },
        )
        if (call == null && !requesterFailed && !authGate.isAuthorizedNow()) {
            markTranslationAuthorizationBlocked(requestId, snapshot)
            return
        }
        if (isTranslationRetryRequestValid(requestId, snapshot)) {
            registerTranslationRetryCall(call)
        } else {
            runCatching { call?.cancel() }
        }
    }

    private fun markTranslationAuthorizationBlocked(requestId: Long, snapshot: TranslationRetryTurnContext) {
        if (translationRetryRequestId.get() != requestId || activeTranslationRetryContext !== snapshot) return
        val msg = "本地知识库授权已变更，翻译重试已停止"
        val now = mutable.value
        mutable.value = now.copy(
            activeQuestionTranslationStatus = if (now.activeQuestionTranslationStatus == BilingualTranslationStatus.STREAMING) {
                BilingualTranslationStatus.FAILED
            } else {
                now.activeQuestionTranslationStatus
            },
            activeQuestionTranslationError = if (now.activeQuestionTranslationStatus == BilingualTranslationStatus.STREAMING) {
                msg
            } else {
                now.activeQuestionTranslationError
            },
            answerTranslationStatus = if (now.answerTranslationStatus == BilingualTranslationStatus.STREAMING) {
                BilingualTranslationStatus.FAILED
            } else {
                now.answerTranslationStatus
            },
            answerTranslationError = if (now.answerTranslationStatus == BilingualTranslationStatus.STREAMING) {
                msg
            } else {
                now.answerTranslationError
            },
            translationRetryMessage = msg,
            translationRetryBlocked = true,
        )
    }

    private fun markQuestionTranslationRetryFailed(
        requestId: Long,
        snapshot: TranslationRetryTurnContext,
        message: String,
    ) {
        if (!isTranslationRetryRequestValid(requestId, snapshot)) return
        val safeMessage = message.takeIf(String::isNotBlank) ?: "题目中文释义生成失败，请重试"
        mutable.value = mutable.value.copy(
            activeQuestionTranslationStatus = BilingualTranslationStatus.FAILED,
            activeQuestionTranslationError = safeMessage,
            translationRetryMessage = "",
            translationRetryBlocked = false,
        )
    }

    private fun applyQuestionTranslationRetrySuccess(
        requestId: Long,
        snapshot: TranslationRetryTurnContext,
        translation: String,
    ) {
        if (!isTranslationRetryRequestValid(requestId, snapshot)) return
        val before = mutable.value
        val updatedHistory = before.history.map { turn ->
            if (turn.id == snapshot.turnId) turn.copy(questionTranslation = translation) else turn
        }
        mutable.value = before.copy(
            activeQuestionTranslation = translation,
            activeQuestionTranslationStatus = BilingualTranslationStatus.READY,
            activeQuestionTranslationError = "",
            translationRetryMessage = "",
            translationRetryBlocked = false,
            history = updatedHistory,
        )
        snapshot.questionId?.let { id ->
            oralAnswers.updateQuestionTranslation(id, snapshot.revision, translation)
        }
        val hc = runCatching { historyController() }.getOrNull() ?: return
        val (_, updatedSaveState) = liveHistorySaveCoordinator.recordTurnQuestionTranslationUpdate(
            currentState = mutable.value,
            controller = hc,
            token = snapshot.historyWriteToken,
            turnId = snapshot.turnId,
            questionTranslation = translation,
            updateQuestionTranslation = { tok, tid, zh -> hc.updateTurnQuestionTranslation(tok, tid, zh) },
        )
        mutable.update { cur -> cur.copyHistorySaveFieldsFrom(updatedSaveState) }
    }

    private fun launchAnswerTranslationRetry(requestId: Long, snapshot: TranslationRetryTurnContext) {
        val requester = resolveTranslationRetryRequester() ?: run {
            markAnswerTranslationRetryFailed(requestId, snapshot, "中文对照暂不可用")
            return
        }
        val paragraphs = snapshot.answerParagraphsForRetry()
        if (paragraphs.isEmpty()) {
            markAnswerTranslationRetryFailed(requestId, snapshot, "没有可重试翻译的英文回答")
            return
        }
        val creds = credentials()
        val prompt = BilingualTranslation.chineseFollowUpTranslationPrompt(snapshot.preserveTerms)
        val authGate = TranslationAuthorizationGate(localKnowledgeControllerOrNull()) {
            snapshot.knowledgeProvenance
        }
        val lock = Any()
        val validated = java.util.TreeMap<Int, String>()
        val failedIndices = LinkedHashSet<Int>()
        val errors = ArrayList<String>()
        var completed = 0
        val total = paragraphs.size
        for ((idx, paragraphText) in paragraphs.withIndex()) {
            if (!isTranslationRetryRequestValid(requestId, snapshot)) return
            val buffer = StringBuilder()
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            val onTok: (String) -> Unit = { token ->
                main.post {
                    if (finished.get() || !isTranslationRetryRequestValid(requestId, snapshot)) return@post
                    synchronized(lock) { buffer.append(token) }
                }
            }
            val onDone: (String?) -> Unit = { error ->
                main.post {
                    if (!finished.compareAndSet(false, true)) return@post
                    if (!isTranslationRetryRequestValid(requestId, snapshot)) return@post
                    val translated = synchronized(lock) { buffer.toString().trim() }
                    var validationError = ""
                    val ok = if (!error.isNullOrBlank()) {
                        validationError = error
                        false
                    } else if (translated.isBlank()) {
                        validationError = "中文对照生成失败，请重试"
                        false
                    } else {
                        val consistency = BilingualTranslation.checkNumericConsistency(paragraphText, translated)
                        if (consistency.isConsistent) {
                            true
                        } else {
                            validationError = "中文对照与英文数字或单位不一致，已跳过该段，请以英文为准"
                            false
                        }
                    }
                    var allDone = false
                    var joined = ""
                    var lastError = ""
                    synchronized(lock) {
                        completed++
                        if (ok) {
                            validated[idx] = translated
                            failedIndices.remove(idx)
                        } else {
                            validated.remove(idx)
                            failedIndices.add(idx)
                            if (validationError.isNotBlank()) errors.add(validationError)
                        }
                        allDone = completed >= total
                        if (allDone) {
                            joined = (0 until total).mapNotNull { i ->
                                if (i in failedIndices) null else validated[i]?.trim()?.takeIf(String::isNotBlank)
                            }.joinToString("\n")
                            lastError = errors.lastOrNull().orEmpty()
                        }
                    }
                    if (!allDone) return@post
                    applyAnswerTranslationRetryCompleted(
                        requestId = requestId,
                        snapshot = snapshot,
                        chineseAnswer = joined,
                        failedIndices = failedIndices.toSet(),
                        errorDetail = lastError,
                    )
                }
            }
            var requesterFailed = false
            val call = authGate.sendIfAuthorized(
                recheck = { isTranslationRetryRequestValid(requestId, snapshot) },
                send = {
                    runCatching {
                        requester(creds, prompt, paragraphText, onTok, onDone)
                    }.onFailure { error ->
                        requesterFailed = true
                        onDone(error.message ?: "中文对照请求失败")
                    }.getOrNull()
                },
            )
            if (call == null && !requesterFailed && !authGate.isAuthorizedNow()) {
                markTranslationAuthorizationBlocked(requestId, snapshot)
                return
            }
            if (isTranslationRetryRequestValid(requestId, snapshot)) {
                registerTranslationRetryCall(call)
            } else {
                runCatching { call?.cancel() }
            }
        }
    }

    private fun markAnswerTranslationRetryFailed(
        requestId: Long,
        snapshot: TranslationRetryTurnContext,
        message: String,
    ) {
        if (!isTranslationRetryRequestValid(requestId, snapshot)) return
        val safeMessage = message.takeIf(String::isNotBlank) ?: "中文对照生成失败，请重试"
        mutable.value = mutable.value.copy(
            answerTranslationStatus = BilingualTranslationStatus.FAILED,
            answerTranslationError = safeMessage,
            translationRetryMessage = "",
            translationRetryBlocked = false,
        )
    }

    private fun applyAnswerTranslationRetryCompleted(
        requestId: Long,
        snapshot: TranslationRetryTurnContext,
        chineseAnswer: String,
        failedIndices: Set<Int>,
        errorDetail: String,
    ) {
        if (!isTranslationRetryRequestValid(requestId, snapshot)) return
        val cleanChinese = chineseAnswer.trim()
        val success = failedIndices.isEmpty() && cleanChinese.isNotBlank()
        val before = mutable.value
        val updatedHistory = if (cleanChinese.isNotBlank()) {
            before.history.map { turn ->
                if (turn.id == snapshot.turnId) turn.copy(answerChinese = cleanChinese) else turn
            }
        } else {
            before.history
        }
        mutable.value = before.copy(
            answerChinese = if (cleanChinese.isNotBlank()) cleanChinese else before.answerChinese,
            answerTranslationStatus = if (success) BilingualTranslationStatus.READY else BilingualTranslationStatus.FAILED,
            answerTranslationError = if (success) "" else errorDetail.ifBlank { "中文对照生成失败，请重试" },
            translationRetryMessage = "",
            translationRetryBlocked = false,
            history = updatedHistory,
        )
        if (!success) return
        snapshot.questionId?.let { id ->
            oralAnswers.updateAnswerChinese(id, snapshot.revision, cleanChinese)
        }
        val hc = runCatching { historyController() }.getOrNull() ?: return
        val (_, updatedSaveState) = liveHistorySaveCoordinator.recordTurnChineseUpdate(
            currentState = mutable.value,
            controller = hc,
            token = snapshot.historyWriteToken,
            turnId = snapshot.turnId,
            chineseAnswer = cleanChinese,
            updateChinese = { tok, tid, zh -> hc.updateTurnAiSuggestedChinese(tok, tid, zh) },
        )
        mutable.update { cur -> cur.copyHistorySaveFieldsFrom(updatedSaveState) }
    }

    private fun isRequestSessionDeletedOrSwitched(requestSessionId: String?, token: HistoryWriteToken?): Boolean {
        val hcState = runCatching { historyController().state.value }.getOrNull() ?: return false
        val targetId = token?.sessionId ?: requestSessionId ?: return false
        if (targetId in hcState.deletedSessionTombstones) return true
        val currentActive = hcState.activeLiveSessionId
        if (currentActive != null && currentActive != targetId) return true
        return false
    }

    private fun startAnswer(
        question: String,
        preservePartial: Boolean = false,
        dispatchedDedupKey: String? = transcriptQuestionDispatcher.currentDispatchedDedupKey(),
        oralQuestionIdParam: Long? = null,
        oralRevisionParam: Int = 1,
        manualRequest: Boolean = false,
    ) {
        // P1: Synchronously reconcile against any permanently deleted or switched live session BEFORE
        // building prompt context so deleted Q&A turns can NEVER enter subsequent LLM requests.
        runCatching { syncWithHistoryState(historyController().state.value, historyController()) }
        val current = mutable.value
        val dispatchedQuestion = transcriptQuestionDispatcher.currentDispatchedQuestion()?.takeIf { it.automatic }
        val candidateOralId = if (oralQuestionIdParam != null) oralQuestionIdParam else dispatchedQuestion?.questionId
        val boundOralRevision = if (oralQuestionIdParam != null) oralRevisionParam else dispatchedQuestion?.revision ?: 1
        val requestCredentials = credentials()
        val cancelHealthCheck = healthCheckJob?.isActive == true
        val oralRecord = candidateOralId?.let { oralSession.recordFor(it) }
        val started = oralAnswers.begin(
            candidateQuestionId = candidateOralId,
            revision = boundOralRevision,
            preservePartial = preservePartial,
            dispatchedDedupKey = dispatchedDedupKey,
        )
        val id = started.gateId
        val effectiveOralQuestionId = started.questionId
        val startedOralRequestId = started.requestId
        liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_REQUESTED, source = "ANSWER",
            questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
            outcome = if (effectiveOralQuestionId != null) "oral" else "text")
        val historyWriteToken = runCatching { historyController().captureLiveWriteToken() }.getOrNull()
        val requestSessionEpoch = runCatching { historyController().currentLiveSessionEpoch() }.getOrDefault(boundLiveSessionEpoch)
        val currentActiveSessionId = runCatching { historyController().state.value.activeLiveSessionId }.getOrNull()
        if (historyWriteToken != null && (boundLiveSessionId == null || currentActiveSessionId == null)) {
            boundLiveSessionId = historyWriteToken.sessionId
        }
        val requestSessionId = historyWriteToken?.sessionId ?: boundLiveSessionId
        val turnId = "turn-${java.util.UUID.randomUUID()}"
        val languageModeSnapshot = InterviewLanguageMode.fromWire(current.language)
        val spokenStyleSnapshot = current.englishSpokenStyle
        val displayQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(question)
        val effectiveAnswerLanguage = BilingualTranslation.resolveEffectiveAnswerLanguage(
            mode = languageModeSnapshot,
            question = displayQuestion,
            fallbackLanguage = current.activeAnswerEffectiveLanguage,
        )
        val isBilingualEnglishTurn = effectiveAnswerLanguage == "en-US"
        val requestChineseTranslation = BilingualTranslation.shouldRequestQuestionChineseTranslation(
            mode = languageModeSnapshot,
            question = displayQuestion,
            bilingualTranslationEnabled = current.bilingualTranslationEnabled,
        )
        // BIL-05 & BIL-10: Isolate translation tasks per session AND per turn (do NOT cancel earlier
        // completed turns' in-flight final-paragraph translations in the same session when A -> B drains).
        val translationScope = TurnTranslationScope(
            turnId = turnId,
            requestId = id,
            sessionGeneration = sessionTranslationGeneration.get(),
            requestSessionId = requestSessionId,
            requestSessionEpoch = requestSessionEpoch,
            historyWriteToken = historyWriteToken,
        )
        if (isBilingualEnglishTurn) {
            turnTranslationScopes[turnId] = translationScope
            activeUiTurnTranslationScope = translationScope
        } else {
            activeUiTurnTranslationScope = null
        }
        val turnStartedAt = System.currentTimeMillis()
        val selectedResumeName = current.resumes.firstOrNull { it.id == current.selectedResumeId }?.name.orEmpty()
        var output = ""
        retrievalJob?.cancel()
        healthCheckJob?.cancel()
        healthCheckJob = null
        request?.cancel()
        request = null
        clearTranslationRetryContext()
        val matchedRaw = resolveRawQuestionAndCorrections(displayQuestion)
        val historyAuthorizationController = localKnowledgeControllerOrNull()
        val authorizedHistoryForRequest = LocalKnowledgeHistoryGuard.authorizedHistory(
            current.history,
            historyAuthorizationController,
        )
        val lastTurn = LocalKnowledgeHistoryGuard.followUpSourceTurn(
            current.history,
            historyAuthorizationController,
        )
        val hasUnauthorizedLastTurn = current.history.isNotEmpty() && lastTurn == null
        val isFollowUp = lastTurn != null && FollowUpContextResolver.isShortFollowUp(displayQuestion, hasConversationContext = true)
        val retrievalQuery = FollowUpContextResolver.buildRetrievalQuery(displayQuestion, lastTurn)
        val baseFollowUpNote = FollowUpContextResolver.buildPromptFollowUpNote(displayQuestion, lastTurn)
        val explicitInheritedContext = if (hasUnauthorizedLastTurn) {
            ""
        } else {
            stripLocalKnowledgeReferenceBlocks(
                dispatchedQuestion?.inheritedContext.orEmpty(),
            )
        }
        val followUpNote = if (explicitInheritedContext.isNotBlank()) {
            "Related previous question context (current question first, use only as context): $explicitInheritedContext\n$baseFollowUpNote"
        } else {
            baseFollowUpNote
        }
        val preserveTerms = runCatching {
            technicalVocabulary().state.value.entries
                .filter { it.isActive }
                .map { it.term }
                .take(30)
        }.getOrDefault(emptyList())
        mutable.value = syncOralHistory(current.copy(
            generating = true,
            answer = if (preservePartial) current.answer else "",
            answerShort = if (preservePartial) current.answerShort else "",
            answerShortChinese = if (preservePartial && isBilingualEnglishTurn) current.answerShortChinese else "",
            showFullAnswer = if (preservePartial) current.showFullAnswer else false,
            answerChinese = if (preservePartial && isBilingualEnglishTurn) current.answerChinese else "",
            answerTranslationStatus = if (isBilingualEnglishTurn) {
                BilingualTranslationStatus.STREAMING
            } else {
                BilingualTranslationStatus.NOT_NEEDED
            },
            answerTranslationError = "",
            activeQuestionTranslationError = "",
            activeAnswerEffectiveLanguage = effectiveAnswerLanguage,
            answerError = "",
            translationRetryMessage = "",
            translationRetryBlocked = false,
            answerRetryAttempt = 0,
            answerRetryMax = 0,
            answerRetryReason = "",
            activeQuestion = question,
            activeQuestionRaw = oralRecord?.rawText?.takeIf { it.isNotBlank() } ?: matchedRaw.first,
            activeQuestionCorrections = matchedRaw.second,
            activeQuestionIsFollowUp = oralRecord?.isFollowUp == true || isFollowUp,
            activeQuestionTranslation = if (preservePartial) current.activeQuestionTranslation else "",
            activeQuestionTranslationStatus = when {
                !requestChineseTranslation -> BilingualTranslationStatus.NOT_NEEDED
                preservePartial && current.activeQuestionTranslation.isNotBlank() -> BilingualTranslationStatus.READY
                else -> BilingualTranslationStatus.STREAMING
            },
            activeQuestionId = effectiveOralQuestionId,
            activeQuestionRevision = boundOralRevision,
            oralStatus = OralQuestionStatus.ANSWERING,
            activeQuestionNeedsDetail = "",
            showingOfflinePreview = false,
            remoteHealthStatus = if (cancelHealthCheck) "" else current.remoteHealthStatus,
            remoteQuestionStatus = if (current.remoteQuestionEnabled) "正在查找题库资料…" else "题库已关闭",
            remoteQuestionSources = emptyList(),
            localKnowledgeStatus = if (localKnowledgeControllerOrNull() != null) "正在查找本地知识库…" else "",
            localKnowledgeSources = emptyList(),
            notice = "",
            queuedQuestions = questions.size,
            pipelineStage = AssistPipelineStage.ANSWER_IN_FLIGHT,
            liveHistorySaveStatus = when (current.liveHistorySaveStatus) {
                LiveHistorySaveStatus.STORAGE_FAILED,
                LiveHistorySaveStatus.RESTORE_BLOCKED -> current.liveHistorySaveStatus
                else -> LiveHistorySaveStatus.IDLE
            },
        ))
        // Reload project documents to ensure fresh retrieval
        val activeProjects = loadProjectDocuments().filter { it.text.isNotBlank() }
        val projectContext = ProjectRetrieval.retrieve(activeProjects, retrievalQuery, authorizedHistoryForRequest, topK = 3, maxChars = 6_000)
        retrievalJob = viewModelScope.launch {
            val localController = localKnowledgeControllerOrNull()
            val pendingLocalInjection = if (localController != null) {
                withContext(Dispatchers.Default) {
                    KnowledgeAnswerInjectionResolver.retrieve(localController, retrievalQuery, topK = 5)
                }
            } else KnowledgeAnswerInjection.EMPTY
            val retrieved = if (current.remoteQuestionEnabled) {
                RemoteQuestionLibrary.retrieveWithin(retrievalQuery, baseUrl = current.remoteQuestionBaseUrl)
            } else null
            retrievalSuspendHookForTest?.invoke()
            currentCoroutineContext().ensureActive()
            val remoteContext = retrieved?.context.orEmpty().take(6_000)
            val sources = retrieved?.sources.orEmpty()
            // Authorization may have been revoked/changed while the remote question lookup was
            // suspended: re-validate against the controller's current access revision before use.
            val localInjection = if (localController != null) {
                KnowledgeAnswerInjectionResolver.afterRemoteSuspension(localController, pendingLocalInjection)
            } else KnowledgeAnswerInjection.EMPTY
            val localContext = localInjection.context
            val localSources = localInjection.sources
            val localStatus = localInjection.status
            lateinit var attemptGate: AnswerAttemptAuthorizationGate
            lateinit var translationAuthGate: TranslationAuthorizationGate
            if (!answerRequests.publishIfCurrent(id) {
                    mutable.value = mutable.value.copy(
                        remoteQuestionSources = sources,
                        remoteQuestionStatus = when {
                            !current.remoteQuestionEnabled -> "题库已关闭"
                            remoteContext.isNotBlank() -> "题库引用 ${sources.size} 个来源"
                            else -> "题库暂不可用或无匹配，使用本地资料继续回答"
                        },
                        localKnowledgeSources = localSources,
                        localKnowledgeStatus = localStatus)
                }) {
                cancelTurnTranslationScope(translationScope)
                return@launch
            }
            val onRetryCallback: (Int, Int, String) -> Unit = { retryAttempt, maxRetries, errorClass ->
                main.post {
                    val revokedOnRetry = isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken)
                    if (answerRequests.isCurrent(id) && !revokedOnRetry) {
                        // Discard the failed attempt's partial stream so the retried attempt replaces
                        // (never appends to) it; partial UI text stays visible until new tokens arrive.
                        output = ""
                        synchronized(translationScope.lock) {
                            translationScope.cancelCallsOnly()
                            translationScope.streamingParagraphs.clear()
                            translationScope.validatedParagraphs.clear()
                            translationScope.failedParagraphIndices.clear()
                            translationScope.dispatchedParagraphCount = 0
                            translationScope.completedParagraphCount = 0
                            translationScope.primaryCompleted = false
                            translationScope.embeddedChineseDetected = false
                            translationScope.embeddedChineseWon = false
                            translationScope.embeddedChineseRejected = false
                            translationScope.lastTranslationError = ""
                        }
                        liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_RETRY, source = "ANSWER",
                            questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                            elapsedMs = System.currentTimeMillis() - turnStartedAt,
                            outcome = "auto_retry", errorClass = errorClass, count = retryAttempt)
                        mutable.value = syncOralHistory(mutable.value.copy(
                            answerRetryAttempt = retryAttempt,
                            answerRetryMax = maxRetries,
                            answerRetryReason = errorClass,
                            answerChinese = "",
                            answerShortChinese = "",
                            answerTranslationStatus = if (isBilingualEnglishTurn) {
                                BilingualTranslationStatus.STREAMING
                            } else {
                                BilingualTranslationStatus.NOT_NEEDED
                            },
                            answerTranslationError = "",
                            activeQuestionTranslationStatus = when {
                                !requestChineseTranslation -> BilingualTranslationStatus.NOT_NEEDED
                                mutable.value.activeQuestionTranslation.isNotBlank() -> BilingualTranslationStatus.READY
                                else -> BilingualTranslationStatus.STREAMING
                            },
                        ))
                    }
                }
            }
            // Defense in depth across main-thread serialization & background deletion boundaries:
            // synchronously reconcile before building/sending the payload and abort if this session was deleted or switched.
            runCatching { syncWithHistoryState(historyController().state.value, historyController()) }
            if (isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken) || !answerRequests.isCurrent(id)) {
                cancelTurnTranslationScope(translationScope)
                return@launch
            }
            val liveStateBeforeRequest = mutable.value
            val rawHistoryBeforeRequest = liveStateBeforeRequest.history
            val semanticGuard = if (manualRequest) false else oralRecord?.frame?.requiresSemanticCheck == true
            // Render the prompt and its complete provenance together from the exact authorized
            // history window that interviewPrompt actually includes (takeLast 4) plus the exact
            // bounded local-knowledge injection. Called under the controller authorization lock
            // from the attempt gate so validation, rendering and enqueue are atomic.
            fun buildPromptWithLiveAuthorization(localInjection: KnowledgeAnswerInjection): RenderedAnswerPrompt {
                val safeHistory = LocalKnowledgeHistoryGuard.authorizedHistory(
                    rawHistoryBeforeRequest,
                    localController,
                )
                val safeLastTurn = LocalKnowledgeHistoryGuard.followUpSourceTurn(
                    rawHistoryBeforeRequest,
                    localController,
                )
                val derivedProvenance = LocalKnowledgeHistoryGuard.derivedProvenanceFor(
                    safeHistory,
                    localController,
                )
                val safeBaseFollowUpNote = FollowUpContextResolver.buildPromptFollowUpNote(
                    displayQuestion,
                    safeLastTurn,
                )
                val safeExplicitInherited = if (rawHistoryBeforeRequest.isNotEmpty() && safeLastTurn == null) {
                    ""
                } else {
                    explicitInheritedContext
                }
                val safeFollowUpNote = if (safeExplicitInherited.isNotBlank()) {
                    "Related previous question context (current question first, use only as context): $safeExplicitInherited\n$safeBaseFollowUpNote"
                } else {
                    safeBaseFollowUpNote
                }
                val safeRetrievalQuery = FollowUpContextResolver.buildRetrievalQuery(
                    displayQuestion,
                    safeLastTurn,
                )
                val safeProjectContext = ProjectRetrieval.retrieve(
                    activeProjects,
                    safeRetrievalQuery,
                    safeHistory,
                    topK = 3,
                    maxChars = 6_000,
                )
                val prompt = interviewPrompt(
                    liveStateBeforeRequest.resume,
                    liveStateBeforeRequest.jd,
                    effectiveAnswerLanguage,
                    safeHistory,
                    safeProjectContext,
                    remoteContext,
                    safeFollowUpNote,
                    requestChineseTranslation,
                    spokenStyleSnapshot,
                    preserveTerms,
                    semanticNonQuestionGuard = semanticGuard,
                    localKnowledgeContext = localInjection.context,
                )
                return RenderedAnswerPrompt(
                    prompt = prompt,
                    provenance = AnswerPromptProvenance(
                        localKnowledgeSources = localInjection.sources,
                        derivedKnowledgeSources = derivedProvenance.sources,
                        derivedKnowledgeLibraryIds = derivedProvenance.libraryIds,
                    ),
                )
            }
            fun renderPromptWithLiveAuthorizationLocked(localInjection: KnowledgeAnswerInjection): RenderedAnswerPrompt {
                val authorizationLock = localController?.authorizationLock
                return if (authorizationLock != null) {
                    synchronized(authorizationLock) { buildPromptWithLiveAuthorization(localInjection) }
                } else {
                    buildPromptWithLiveAuthorization(localInjection)
                }
            }
            // BIL-05 & BIL-10: Incremental paragraph-by-paragraph Chinese follow-up coordinator for English turns.
            // Streams English first with zero blocking; translation failures NEVER block or overwrite English.
            val translationRequester: LiveAnswerRequester? = if (!isBilingualEnglishTurn) {
                null
            } else {
                translationRequesterForTest ?: if (answerRequesterForTest != null) {
                    null
                } else {
                    { creds, prompt, paragraphText, onTok, onDone ->
                        InterviewNetwork.requestAnswer(
                            creds,
                            prompt,
                            paragraphText,
                            purpose = AnswerPurpose.BILINGUAL_TRANSLATION,
                            onToken = onTok,
                            onDone = onDone,
                        )
                    }
                }
            }
            val translationPrompt = if (isBilingualEnglishTurn) {
                BilingualTranslation.chineseFollowUpTranslationPrompt(preserveTerms)
            } else {
                ""
            }

            fun isTranslationStillValid(): Boolean =
                !translationScope.cancelled.get() &&
                    translationScope.sessionGeneration == sessionTranslationGeneration.get() &&
                    !isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken)

            fun isActiveUiTurn(): Boolean = answerRequests.isCurrent(id)

            fun joinedUiChineseLocked(): String =
                (0 until translationScope.dispatchedParagraphCount).mapNotNull { idx ->
                    if (idx in translationScope.failedParagraphIndices) {
                        null
                    } else {
                        (translationScope.validatedParagraphs[idx] ?: translationScope.streamingParagraphs[idx])
                            ?.trim()
                            ?.takeIf(String::isNotBlank)
                    }
                }.joinToString("\n")

            fun joinedValidatedChineseLocked(): String =
                (0 until translationScope.dispatchedParagraphCount).mapNotNull { idx ->
                    if (idx in translationScope.failedParagraphIndices) {
                        null
                    } else {
                        translationScope.validatedParagraphs[idx]?.trim()?.takeIf(String::isNotBlank)
                    }
                }.joinToString("\n")

            fun persistValidatedChineseForTurn(targetTurnId: String, validatedChinese: String) {
                if (!isTranslationStillValid()) return
                val blockedByEmbedded = synchronized(translationScope.lock) {
                    translationScope.embeddedChineseWon || translationScope.embeddedChineseRejected
                }
                if (blockedByEmbedded) return
                val hc = runCatching { historyController() }.getOrNull() ?: return
                val (persistedOrUpdated, updatedSaveState) = liveHistorySaveCoordinator.recordTurnChineseUpdate(
                    currentState = mutable.value,
                    controller = hc,
                    token = historyWriteToken,
                    turnId = targetTurnId,
                    chineseAnswer = validatedChinese,
                    updateChinese = { tok, tid, zh ->
                        hc.updateTurnAiSuggestedChinese(
                            token = tok,
                            turnId = tid,
                            chineseAnswer = zh,
                        )
                    },
                )
                if (persistedOrUpdated) {
                    synchronized(translationScope.lock) {
                        translationScope.lastPersistedChinese = validatedChinese
                    }
                }
                mutable.update { current -> current.copyHistorySaveFieldsFrom(updatedSaveState) }
            }

            fun publishTranslationProgress(persistToHistory: Boolean) {
                var uiJoined = ""
                var validatedJoined = ""
                var nextStatus = BilingualTranslationStatus.IDLE
                var errText = ""
                var suppressUiForStreamingEmbedded = false
                var targetTurnId: String? = null
                var shouldPersistValidated = false

                synchronized(translationScope.lock) {
                    if (!isTranslationStillValid()) return
                    if (translationScope.embeddedChineseWon || translationScope.embeddedChineseRejected) return
                    uiJoined = joinedUiChineseLocked()
                    validatedJoined = joinedValidatedChineseLocked()
                    val allDone = translationScope.primaryCompleted &&
                        translationScope.completedParagraphCount >= translationScope.dispatchedParagraphCount
                    nextStatus = when {
                        allDone && translationScope.failedParagraphIndices.isEmpty() && validatedJoined.isNotBlank() ->
                            BilingualTranslationStatus.READY
                        allDone && (translationScope.failedParagraphIndices.isNotEmpty() || validatedJoined.isBlank()) ->
                            BilingualTranslationStatus.FAILED
                        translationScope.failedParagraphIndices.isNotEmpty() ->
                            BilingualTranslationStatus.FAILED
                        translationScope.dispatchedParagraphCount > 0 || !translationScope.primaryCompleted ->
                            BilingualTranslationStatus.STREAMING
                        else -> BilingualTranslationStatus.IDLE
                    }
                    errText = if (nextStatus == BilingualTranslationStatus.FAILED) {
                        translationScope.lastTranslationError.ifBlank { "中文对照生成失败" }
                    } else {
                        ""
                    }
                    suppressUiForStreamingEmbedded = translationScope.embeddedChineseDetected
                    targetTurnId = translationScope.persistedTurnId
                    shouldPersistValidated = persistToHistory &&
                        targetTurnId != null &&
                        validatedJoined.isNotBlank() &&
                        validatedJoined != translationScope.lastPersistedChinese
                    if (allDone) {
                        turnTranslationScopes.remove(turnId, translationScope)
                    }
                }

                val activeUi = isActiveUiTurn()
                mutable.update { stateNow ->
                    val updatedHistory = if (persistToHistory && validatedJoined.isNotBlank() && stateNow.history.isNotEmpty()) {
                        var matched = false
                        val mapped = stateNow.history.map { turn ->
                            if (turn.id == turnId) {
                                matched = true
                                turn.copy(answerChinese = validatedJoined)
                            } else {
                                turn
                            }
                        }
                        if (matched) mapped else stateNow.history
                    } else {
                        stateNow.history
                    }
                    if (activeUi && !suppressUiForStreamingEmbedded) {
                        stateNow.copy(
                            answerChinese = uiJoined,
                            answerTranslationStatus = nextStatus,
                            answerTranslationError = errText,
                            history = updatedHistory,
                        )
                    } else {
                        stateNow.copy(history = updatedHistory)
                    }
                }
                if (activeUi && !suppressUiForStreamingEmbedded && effectiveOralQuestionId != null) {
                    oralAnswers.updateAnswerChinese(effectiveOralQuestionId, boundOralRevision, uiJoined)
                    mutable.value = syncOralHistory(mutable.value)
                }
                if (shouldPersistValidated && targetTurnId != null) {
                    persistValidatedChineseForTurn(targetTurnId!!, validatedJoined)
                }
            }

            fun dispatchChineseParagraphs(englishBody: String, isPrimaryFinal: Boolean) {
                if (!isBilingualEnglishTurn) return
                val toDispatch = ArrayList<Pair<Int, String>>()
                var triggerEmptyFinalPublish = false
                synchronized(translationScope.lock) {
                    if (translationScope.embeddedChineseDetected || translationScope.embeddedChineseWon || translationScope.embeddedChineseRejected) {
                        return
                    }
                    if (isPrimaryFinal) translationScope.primaryCompleted = true
                    val completedParagraphs = BilingualTranslation.extractCompletedParagraphs(englishBody, isFinal = isPrimaryFinal)
                    if (completedParagraphs.size > translationScope.dispatchedParagraphCount) {
                        for (idx in translationScope.dispatchedParagraphCount until completedParagraphs.size) {
                            toDispatch.add(idx to completedParagraphs[idx])
                        }
                        translationScope.dispatchedParagraphCount = completedParagraphs.size
                    }
                    if (toDispatch.isEmpty() && isPrimaryFinal && translationScope.dispatchedParagraphCount == 0) {
                        triggerEmptyFinalPublish = true
                    }
                }
                if (triggerEmptyFinalPublish) {
                    publishTranslationProgress(persistToHistory = false)
                }
                if (toDispatch.isEmpty()) return
                val trRequester = translationRequester
                if (trRequester == null) {
                    synchronized(translationScope.lock) {
                        toDispatch.forEach { (idx, _) ->
                            translationScope.failedParagraphIndices.add(idx)
                            translationScope.completedParagraphCount++
                        }
                        translationScope.lastTranslationError = "中文对照暂不可用"
                    }
                    publishTranslationProgress(persistToHistory = false)
                    return
                }
                val hc = runCatching { historyController() }.getOrNull()
                for ((paraIdx, paraText) in toDispatch) {
                    if (!isTranslationStillValid()) return
                    var requesterFailed = false
                    val paraBuffer = StringBuilder()
                    val paragraphFinished = java.util.concurrent.atomic.AtomicBoolean(false)
                    val onTrTok: (String) -> Unit = { trTok ->
                        main.post {
                            if (paragraphFinished.get() || !isTranslationStillValid()) return@post
                            val accepted = synchronized(translationScope.lock) {
                                if (paragraphFinished.get() || translationScope.embeddedChineseWon || translationScope.embeddedChineseRejected) {
                                    false
                                } else {
                                    paraBuffer.append(trTok)
                                    translationScope.streamingParagraphs[paraIdx] = paraBuffer.toString()
                                    true
                                }
                            }
                            if (accepted) {
                                publishTranslationProgress(persistToHistory = false)
                            }
                        }
                    }
                    val onTrDone: (String?) -> Unit = { trErr ->
                        main.post {
                            if (!paragraphFinished.compareAndSet(false, true)) return@post
                            if (!isTranslationStillValid()) return@post
                            var shouldPublish = false
                            var shouldPersist = false
                            synchronized(translationScope.lock) {
                                if (translationScope.embeddedChineseWon || translationScope.embeddedChineseRejected) {
                                    return@synchronized
                                }
                                shouldPublish = true
                                translationScope.completedParagraphCount++
                                translationScope.streamingParagraphs.remove(paraIdx)
                                val text = paraBuffer.toString().trim()
                                if (trErr == null && text.isNotBlank()) {
                                    val consistency = BilingualTranslation.checkNumericConsistency(paraText, text)
                                    if (consistency.isConsistent) {
                                        translationScope.validatedParagraphs[paraIdx] = text
                                        translationScope.failedParagraphIndices.remove(paraIdx)
                                    } else {
                                        translationScope.validatedParagraphs.remove(paraIdx)
                                        translationScope.failedParagraphIndices.add(paraIdx)
                                        translationScope.lastTranslationError = "中文对照与英文数字或单位不一致，已跳过该段，请以英文为准"
                                    }
                                } else {
                                    translationScope.validatedParagraphs.remove(paraIdx)
                                    translationScope.failedParagraphIndices.add(paraIdx)
                                    if (!trErr.isNullOrBlank()) translationScope.lastTranslationError = trErr
                                }
                                shouldPersist = translationScope.persistedTurnId != null && (
                                    (translationScope.primaryCompleted && translationScope.completedParagraphCount >= translationScope.dispatchedParagraphCount) ||
                                        translationScope.validatedParagraphs.containsKey(paraIdx)
                                    )
                            }
                            if (shouldPublish) {
                                publishTranslationProgress(persistToHistory = shouldPersist)
                            }
                        }
                    }
                    val invokeRequester: () -> Call? = {
                        runCatching {
                            trRequester(requestCredentials, translationPrompt, paraText, onTrTok, onTrDone)
                        }.onFailure { err ->
                            requesterFailed = true
                            onTrDone(err.message ?: "中文对照请求失败")
                        }.getOrNull()
                    }
                    val enqueuedCall = if (hc != null) {
                        hc.runIfLiveSessionNotDeletedOrSwitched(
                            sessionId = requestSessionId,
                            expectedSessionEpoch = requestSessionEpoch,
                        ) {
                            translationAuthGate.sendIfAuthorized(
                                recheck = { isTranslationStillValid() },
                                send = invokeRequester,
                            )
                        }
                    } else {
                        translationAuthGate.sendIfAuthorized(
                            recheck = { isTranslationStillValid() },
                            send = invokeRequester,
                        )
                    }
                    if (enqueuedCall == null) {
                        if (!isTranslationStillValid()) return
                        if (!requesterFailed && !translationAuthGate.isAuthorizedNow()) {
                            // Revocation blocks this and every remaining new translation paragraph.
                            synchronized(translationScope.lock) {
                                for ((pendingIdx, _) in toDispatch) {
                                    if (pendingIdx < paraIdx) continue
                                    if (translationScope.failedParagraphIndices.add(pendingIdx)) {
                                        translationScope.completedParagraphCount++
                                    }
                                }
                                translationScope.lastTranslationError = "本地知识库授权已变更，中文对照已停止"
                            }
                            publishTranslationProgress(persistToHistory = false)
                            return
                        }
                        if (!requesterFailed) return
                    } else if (isTranslationStillValid()) {
                        translationScope.addCall(enqueuedCall)
                    } else {
                        runCatching { enqueuedCall.cancel() }
                    }
                }
            }

            val onTokenCallback: (String) -> Unit = { token ->
                main.post {
                    val revokedWhileStreaming = isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken)
                    if (answerRequests.isCurrent(id) && !revokedWhileStreaming) {
                        output += token
                        val parsed = BilingualTranslation.parseStreamingResponse(
                            output,
                            requestChineseTranslation,
                            isFinal = false,
                            allowNonQuestionMarker = !manualRequest,
                        )
                        // LIVE-14: while a semantic-fallback skip marker is streaming, suppress all display
                        // updates so partial marker text never flickers into the answer area.
                        if (parsed.awaitingMarker || parsed.isNonQuestion) return@post
                        if (parsed.embeddedChineseAnswer.isNotBlank()) {
                            synchronized(translationScope.lock) { translationScope.embeddedChineseDetected = true }
                        }
                        if (effectiveOralQuestionId != null) {
                            oralAnswers.appendAnswerChunk(effectiveOralQuestionId, boundOralRevision, parsed.answerBody)
                            if (parsed.questionTranslation.isNotBlank()) {
                                oralAnswers.updateQuestionTranslation(effectiveOralQuestionId, boundOralRevision, parsed.questionTranslation)
                            }
                            if (parsed.embeddedChineseAnswer.isNotBlank()) {
                                oralAnswers.updateAnswerChinese(effectiveOralQuestionId, boundOralRevision, parsed.embeddedChineseAnswer)
                            }
                        }
                        if (!preservePartial || parsed.answerBody.isNotBlank() || parsed.questionTranslation.isNotBlank()) {
                            val streamedShort = parsed.shortAnswer.ifBlank {
                                if (parsed.answerBody.isNotBlank()) parsed.answerBody else mutable.value.answerShort
                            }
                            val streamedShortChinese = parsed.shortChineseAnswer.ifBlank { mutable.value.answerShortChinese }
                            mutable.value = syncOralHistory(mutable.value.copy(
                                answer = if (parsed.waitingForHeaderLine && preservePartial) mutable.value.answer else parsed.answerBody,
                                answerShort = streamedShort,
                                answerShortChinese = streamedShortChinese,
                                answerChinese = parsed.embeddedChineseAnswer.ifBlank { mutable.value.answerChinese },
                                answerTranslationStatus = if (parsed.embeddedChineseAnswer.isNotBlank()) {
                                    BilingualTranslationStatus.STREAMING
                                } else {
                                    mutable.value.answerTranslationStatus
                                },
                                activeQuestion = question,
                                activeQuestionTranslation = parsed.questionTranslation.ifBlank { mutable.value.activeQuestionTranslation },
                                activeQuestionTranslationStatus = when {
                                    !requestChineseTranslation -> mutable.value.activeQuestionTranslationStatus
                                    parsed.questionTranslation.isNotBlank() -> BilingualTranslationStatus.READY
                                    else -> mutable.value.activeQuestionTranslationStatus
                                },
                            ))
                        }
                        if (isBilingualEnglishTurn && !parsed.waitingForHeaderLine && parsed.embeddedChineseAnswer.isBlank()) {
                            dispatchChineseParagraphs(parsed.answerBody, isPrimaryFinal = false)
                        }
                    }
                }
            }
            val onDoneCallback: (String?) -> Unit = { error ->
                main.post {
                    val revokedBeforeDone = isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken)
                    if (answerRequests.isCurrent(id)) {
                        request = null
                        if (revokedBeforeDone) {
                            cancelActiveTranslations()
                            runCatching { syncWithHistoryState(historyController().state.value, historyController()) }
                            return@post
                        }
                        val completed = mutable.value
                        if (error == null) {
                            val finalParsed = BilingualTranslation.parseStreamingResponse(
                                output,
                                requestChineseTranslation,
                                isFinal = true,
                                allowNonQuestionMarker = !manualRequest,
                            )
                            if (!manualRequest && finalParsed.isNonQuestion) {
                                // LIVE-14: the single authorized answer request also judged the uncertain
                                // candidate. Non-question markers are filtered here: no answer/history/UI
                                // leakage, no translation call, bounded diagnostics, stale-safe.
                                cancelTurnTranslationScope(translationScope)
                                clearTranslationRetryContext()
                                val skippedAccepted = oralAnswers.skip(id, startedOralRequestId, "model_non_question")
                                if (!skippedAccepted) {
                                    oralAnswers.clearActiveRequest()
                                    mutable.value = syncOralHistory(mutable.value.copy(
                                        generating = false,
                                        answerRetryAttempt = 0,
                                        answerRetryMax = 0,
                                        answerRetryReason = "",
                                    ))
                                    return@post
                                }
                                oralAnswers.clearActiveRequest()
                                liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_SKIPPED, source = "ANSWER",
                                    questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                                    elapsedMs = System.currentTimeMillis() - turnStartedAt,
                                    outcome = "model_non_question", chars = output.length)
                                mutable.value = syncOralHistory(completed.copy(
                                    generating = false,
                                    answer = "",
                                    answerShort = "",
                                    answerShortChinese = "",
                                    answerChinese = "",
                                    showFullAnswer = false,
                                    answerError = "",
                                    answerTranslationStatus = if (isBilingualEnglishTurn) {
                                        BilingualTranslationStatus.IDLE
                                    } else {
                                        BilingualTranslationStatus.NOT_NEEDED
                                    },
                                    answerTranslationError = "",
                                    activeQuestionTranslation = "",
                                    activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                                    oralStatus = if (effectiveOralQuestionId != null) {
                                        OralQuestionStatus.SKIPPED
                                    } else {
                                        completed.oralStatus
                                    },
                                    pipelineStage = AssistPipelineStage.NOT_QUESTION,
                                    notice = "已过滤非问题片段",
                                    answerRetryAttempt = 0,
                                    answerRetryMax = 0,
                                    answerRetryReason = "",
                                ))
                                drain()
                                return@post
                            }
                            val finalBody = finalParsed.answerBody.ifBlank { output }
                            val rawEmbedded = finalParsed.embeddedChineseAnswer.trim()
                            var persistedInitialChinese = ""
                            var uiInitialChinese = ""
                            var postStatus = if (isBilingualEnglishTurn) {
                                completed.answerTranslationStatus
                            } else {
                                BilingualTranslationStatus.NOT_NEEDED
                            }
                            var postError = completed.answerTranslationError
                            var embeddedHandled = false

                            if (isBilingualEnglishTurn && rawEmbedded.isNotBlank()) {
                                embeddedHandled = true
                                val embeddedConsistency = BilingualTranslation.checkNumericConsistency(finalBody, rawEmbedded)
                                if (embeddedConsistency.isConsistent) {
                                    synchronized(translationScope.lock) {
                                        translationScope.embeddedChineseDetected = true
                                        translationScope.embeddedChineseWon = true
                                        translationScope.primaryCompleted = true
                                        translationScope.streamingParagraphs.clear()
                                        translationScope.validatedParagraphs.clear()
                                        translationScope.failedParagraphIndices.clear()
                                    }
                                    // Item 4: Cancel all previously dispatched paragraph calls so stale callbacks
                                    // can NEVER overwrite UI or history after valid embedded Chinese wins.
                                    translationScope.cancelCallsOnly()
                                    turnTranslationScopes.remove(turnId, translationScope)
                                    persistedInitialChinese = rawEmbedded
                                    uiInitialChinese = rawEmbedded
                                    postStatus = BilingualTranslationStatus.READY
                                    postError = ""
                                } else {
                                    val safeValidatedFallback = synchronized(translationScope.lock) {
                                        translationScope.embeddedChineseDetected = true
                                        translationScope.embeddedChineseRejected = true
                                        translationScope.primaryCompleted = true
                                        translationScope.streamingParagraphs.clear()
                                        translationScope.lastTranslationError = "中文对照与英文数字或单位不一致，请以英文原文为准"
                                        joinedValidatedChineseLocked()
                                    }
                                    translationScope.cancelCallsOnly()
                                    turnTranslationScopes.remove(turnId, translationScope)
                                    persistedInitialChinese = safeValidatedFallback
                                    uiInitialChinese = safeValidatedFallback
                                    postStatus = BilingualTranslationStatus.FAILED
                                    postError = "中文对照与英文数字或单位不一致，请以英文原文为准"
                                }
                            } else if (isBilingualEnglishTurn) {
                                synchronized(translationScope.lock) {
                                    persistedInitialChinese = joinedValidatedChineseLocked()
                                    uiInitialChinese = joinedUiChineseLocked()
                                }
                            } else {
                                persistedInitialChinese = ""
                                uiInitialChinese = ""
                                postStatus = BilingualTranslationStatus.NOT_NEEDED
                                postError = ""
                            }

                            val oralAccepted = if (effectiveOralQuestionId != null && startedOralRequestId != null) {
                                if (finalParsed.questionTranslation.isNotBlank()) {
                                    oralAnswers.updateQuestionTranslation(effectiveOralQuestionId, boundOralRevision, finalParsed.questionTranslation)
                                }
                                oralAnswers.complete(
                                    gateId = id,
                                    requestId = startedOralRequestId,
                                    answer = finalBody,
                                    answerChinese = uiInitialChinese,
                                    usage = estimateOralUsage(attemptGate.currentPrompt(), finalBody),
                                )
                            } else true
                            if (!oralAccepted) {
                                cancelTurnTranslationScope(translationScope)
                                clearTranslationRetryContext()
                                oralAnswers.clearActiveRequest()
                                mutable.value = syncOralHistory(mutable.value.copy(
                                    generating = false,
                                    answerRetryAttempt = 0,
                                    answerRetryMax = 0,
                                    answerRetryReason = "",
                                ))
                                return@post
                            }
                            oralAnswers.clearActiveRequest()
                            transcriptQuestionDispatcher.onAnswerCompleted()
                            // Record the provenance produced by the lock-protected prompt render of
                            // the attempt that actually succeeded (direct injection + rendered
                            // history window), never a pre-request snapshot or a truncated list.
                            val deliveredProvenance = attemptGate.currentProvenance()
                            val deliveredState = liveHistorySaveCoordinator.completeAnswerDelivery(
                                completed = completed,
                                rawOutput = output,
                                question = question,
                                displayQuestion = displayQuestion,
                                requestChineseTranslation = requestChineseTranslation,
                                historyWriteToken = historyWriteToken,
                                turnStartedAt = turnStartedAt,
                                selectedResumeName = selectedResumeName,
                                recordTurn = { tok, turn, lang, resumeTitle, jdText ->
                                    historyController().recordLiveTurnDetailed(
                                        token = tok,
                                        turn = turn,
                                        language = lang,
                                        resumeName = resumeTitle,
                                        jdExcerpt = jdText,
                                    )
                                },
                                turnId = turnId,
                                answerLanguage = effectiveAnswerLanguage,
                                englishSpokenStyle = if (isBilingualEnglishTurn) spokenStyleSnapshot.wireValue else "",
                                answerChineseOverride = persistedInitialChinese,
                                localKnowledgeSources = deliveredProvenance.localKnowledgeSources,
                                derivedKnowledgeSources = deliveredProvenance.derivedKnowledgeSources,
                                derivedKnowledgeLibraryIds = deliveredProvenance.derivedKnowledgeLibraryIds,
                            )
                            val finalShortAnswer = finalParsed.shortAnswer.ifBlank { finalBody }
                            val finalShortChinese = finalParsed.shortChineseAnswer.ifBlank {
                                if (isBilingualEnglishTurn) uiInitialChinese.takeIf { it.isNotBlank() }.orEmpty() else ""
                            }
                            mutable.value = syncOralHistory(deliveredState.copy(
                                answer = finalBody,
                                answerShort = finalShortAnswer,
                                answerShortChinese = finalShortChinese,
                                answerChinese = uiInitialChinese,
                                answerTranslationStatus = postStatus,
                                answerTranslationError = postError,
                                oralStatus = if (effectiveOralQuestionId != null) OralQuestionStatus.COMPLETED else deliveredState.oralStatus,
                                answerRetryAttempt = 0,
                                answerRetryMax = 0,
                                answerRetryReason = "",
                            ))
                            synchronized(translationScope.lock) {
                                translationScope.persistedTurnId = turnId
                                if (persistedInitialChinese.isNotBlank() &&
                                    deliveredState.liveHistorySaveStatus == LiveHistorySaveStatus.SAVED
                                ) {
                                    translationScope.lastPersistedChinese = persistedInitialChinese
                                }
                            }
                            if (isBilingualEnglishTurn) {
                                val deliveredSnapshot = mutable.value
                                registerTranslationRetryContext(
                                    turnId = turnId,
                                    questionId = effectiveOralQuestionId,
                                    revision = boundOralRevision,
                                    sessionId = historyWriteToken?.sessionId ?: requestSessionId,
                                    historyWriteToken = historyWriteToken,
                                    requestSessionId = requestSessionId,
                                    requestSessionEpoch = requestSessionEpoch,
                                    sessionGeneration = sessionTranslationGeneration.get(),
                                    question = question,
                                    displayQuestion = displayQuestion,
                                    rawQuestion = deliveredSnapshot.activeQuestionRaw,
                                    answer = deliveredSnapshot.answer,
                                    answerShort = deliveredSnapshot.answerShort,
                                    answerLanguage = effectiveAnswerLanguage,
                                    effectiveLanguage = deliveredSnapshot.activeAnswerEffectiveLanguage,
                                    preserveTerms = preserveTerms,
                                    requestChineseTranslation = requestChineseTranslation,
                                    knowledgeProvenance = deliveredProvenance,
                                )
                            }
                            if (isBilingualEnglishTurn && !embeddedHandled) {
                                dispatchChineseParagraphs(finalBody, isPrimaryFinal = true)
                                val alreadyAllDone = synchronized(translationScope.lock) {
                                    translationScope.completedParagraphCount >= translationScope.dispatchedParagraphCount
                                }
                                if (alreadyAllDone) {
                                    publishTranslationProgress(persistToHistory = true)
                                }
                            }
                            val postActiveId = runCatching { historyController().state.value.activeLiveSessionId }.getOrNull()
                            if (postActiveId != null) {
                                boundLiveSessionId = postActiveId
                            }
                            liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_COMPLETED, source = "ANSWER",
                                questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                                elapsedMs = System.currentTimeMillis() - turnStartedAt, outcome = "completed",
                                chars = finalBody.length)
                            drain()
                        } else {
                            cancelTurnTranslationScope(translationScope)
                            clearTranslationRetryContext()
                            oralAnswers.fail(id, dispatchedDedupKey, error)
                            liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_FAILED, source = "ANSWER",
                                questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                                elapsedMs = System.currentTimeMillis() - turnStartedAt,
                                outcome = "failed", errorClass = classifyLiveFailure(error.orEmpty()),
                                chars = completed.answer.length)
                            mutable.value = syncOralHistory(
                                completed.withAnswerFailure(error)
                                    .translationStateAfterPrimaryFailure(
                                        isBilingualEnglishTurn = isBilingualEnglishTurn,
                                        requestChineseTranslation = requestChineseTranslation,
                                    ).copy(
                                    oralStatus = if (effectiveOralQuestionId != null) OralQuestionStatus.FAILED else completed.oralStatus,
                                    spokenTriggerStatus = if (manualRequest) {
                                        "回答失败：${error.orEmpty().take(80)}"
                                    } else {
                                        completed.spokenTriggerStatus
                                    },
                                ),
                            )
                        }
                    } else {
                        liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_LATE_DROPPED, source = "ANSWER",
                            questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                            elapsedMs = System.currentTimeMillis() - turnStartedAt, outcome = "stale_callback",
                            errorClass = classifyLiveFailure(error.orEmpty()))
                    }
                }
            }
            // Hook invoked strictly AFTER payload construction and BEFORE the shared serialization boundary,
            // allowing deterministic concurrency tests to interleave deleteSession/sessionSwitch here.
            preSendHookForTest?.invoke()
            // Final authorization check immediately before the request payload is handed to the
            // requester. If library selection/enable/delete/document state changed after retrieval
            // (including while suspended or inside the hook), rebuild the prompt without revoked
            // local knowledge material and publish the corrected source list.
            var finalLocalInjection = localInjection
            val initialRendered: RenderedAnswerPrompt = if (localController != null) {
                synchronized(localController.authorizationLock) {
                    finalLocalInjection = KnowledgeAnswerInjectionResolver.beforeSend(localController, localInjection)
                    buildPromptWithLiveAuthorization(finalLocalInjection)
                }
            } else {
                buildPromptWithLiveAuthorization(finalLocalInjection)
            }
            if (localController != null &&
                (finalLocalInjection.context != localContext ||
                    finalLocalInjection.sources != localSources ||
                    finalLocalInjection.status != localStatus)
            ) {
                mutable.value = mutable.value.copy(
                    localKnowledgeSources = finalLocalInjection.sources,
                    localKnowledgeStatus = finalLocalInjection.status,
                )
            }
            val builtPrompt = initialRendered.prompt
            val attemptAuthorizationGate = AnswerAttemptAuthorizationGate(
                controller = localController,
                initialInjection = finalLocalInjection,
                initialRendered = initialRendered,
                isSessionValid = {
                    !isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken) &&
                        answerRequests.isCurrent(id)
                },
                renderPrompt = { nextInjection ->
                    buildPromptWithLiveAuthorization(nextInjection)
                },
                onInjectionChanged = { nextInjection ->
                    main.post {
                        if (answerRequests.isCurrent(id)) {
                            mutable.value = mutable.value.copy(
                                localKnowledgeSources = nextInjection.sources,
                                localKnowledgeStatus = nextInjection.status,
                            )
                        }
                    }
                },
            )
            attemptGate = attemptAuthorizationGate
            translationAuthGate = TranslationAuthorizationGate(localController) {
                attemptAuthorizationGate.currentProvenance()
            }
            val requester: LiveAnswerRequester = answerRequesterForTest ?: { creds, prompt, q, onTok, onDone ->
                oralAnswers.requestAnswer(
                    creds,
                    prompt,
                    q,
                    onTok,
                    onDone,
                    onRetry = onRetryCallback,
                    beforeAttempt = { attempt -> attemptAuthorizationGate.prepareAttempt(attempt) },
                    attemptSendLock = attemptAuthorizationGate.sendLock,
                )
            }
            var dispatched = false
            var syncDispatchFailure: Throwable? = null
            val controller = runCatching { historyController() }.getOrNull()
            val dispatchedCall: Call? = if (controller != null) {
                controller.runIfLiveSessionNotDeletedOrSwitched(
                    sessionId = requestSessionId,
                    expectedSessionEpoch = requestSessionEpoch,
                ) {
                    if (!answerRequests.isCurrent(id)) {
                        null
                    } else {
                        dispatched = true
                        runCatching {
                            requester(requestCredentials, builtPrompt, question, onTokenCallback, onDoneCallback)
                        }.getOrElse { error ->
                            syncDispatchFailure = error
                            null
                        }
                    }
                }
            } else if (answerRequests.isCurrent(id)) {
                dispatched = true
                runCatching {
                    requester(requestCredentials, builtPrompt, question, onTokenCallback, onDoneCallback)
                }.getOrElse { error ->
                    syncDispatchFailure = error
                    null
                }
            } else {
                null
            }
            if (!dispatched) {
                cancelTurnTranslationScope(translationScope)
                clearTranslationRetryContext()
                if (manualRequest) transcriptQuestionDispatcher.onManualAnswerFailed()
                runCatching { syncWithHistoryState(historyController().state.value, historyController()) }
                return@launch
            }
            if (syncDispatchFailure != null) {
                cancelTurnTranslationScope(translationScope)
                clearTranslationRetryContext()
                oralAnswers.fail(id, dispatchedDedupKey, "请求配置无效，请检查模型和凭证")
                liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_FAILED, source = "ANSWER",
                    questionId = effectiveOralQuestionId, requestId = id, revision = boundOralRevision,
                    outcome = "dispatch_failed", errorClass = "CONFIG_OR_DISPATCH",
                    elapsedMs = System.currentTimeMillis() - turnStartedAt)
                mutable.value = syncOralHistory(
                    mutable.value.withAnswerFailure("请求配置无效，请检查模型和凭证")
                        .translationStateAfterPrimaryFailure(
                            isBilingualEnglishTurn = isBilingualEnglishTurn,
                            requestChineseTranslation = requestChineseTranslation,
                        ).copy(
                        oralStatus = if (effectiveOralQuestionId != null) OralQuestionStatus.FAILED else mutable.value.oralStatus,
                        spokenTriggerStatus = if (manualRequest) "回答失败：请求配置无效，请检查模型和凭证" else mutable.value.spokenTriggerStatus,
                    ),
                )
                return@launch
            }
            if (isRequestSessionDeletedOrSwitched(requestSessionId, historyWriteToken) || !answerRequests.isCurrent(id)) {
                cancelTurnTranslationScope(translationScope)
                clearTranslationRetryContext()
                dispatchedCall?.cancel()
                request = null
                runCatching { syncWithHistoryState(historyController().state.value, historyController()) }
                return@launch
            }
            request = dispatchedCall
        }
    }

    fun cancel() {
        liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_CANCELLED, source = "SESSION",
            questionId = mutable.value.activeQuestionId, revision = mutable.value.activeQuestionRevision,
            outcome = "session_reset")
        cancelActiveTranslations()
        answerRequests.invalidate()
        oralAnswers.clearDedupKey()
        oralAnswers.cancelActiveRequest()
        oralAnswers.reset()
        transcriptQuestionDispatcher.resetOralSession()
        stopLocalMicTrigger()
        localMicStartPending = false
        recordLocalMicDiagnostic("session_stopped")
        retrievalJob?.cancel()
        retrievalJob = null
        request?.cancel()
        request = null
        healthCheckJob?.cancel()
        healthCheckJob = null
        questions.baseline(TranscriptStore.state.value.finalizedCount)
        mutable.value = mutable.value.copy(generating = false, autoAssist = false, queuedQuestions = 0, answerError = "",
            answerShort = "", answerShortChinese = "", showFullAnswer = false,
            answerRetryAttempt = 0, answerRetryMax = 0, answerRetryReason = "",
            latestTranscriptLine = "", latestTranscriptFinal = false,
            localMicTriggerActive = false,
            localMicTriggerStatus = if (mutable.value.localMicTriggerConsent) "会话已停止，本地麦克风触发已安全停止" else "本地麦克风触发已关闭",
            activeQuestionId = null, activeQuestionRevision = 1, oralStatus = OralQuestionStatus.LISTENING,
            activeQuestionNeedsDetail = "", oralHistory = emptyList(), viewedQuestionId = null,
            skippedSelfCandidates = emptyList(), skippedSelfOverflowCount = 0,
            pipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
            remoteQuestionSources = emptyList(), remoteQuestionStatus = "",
            localKnowledgeStatus = "", localKnowledgeSources = emptyList(), notice = "已停止回答",
            translationRetryMessage = "", translationRetryBlocked = false)
    }

    /** Stops the current answer request while keeping the live capture/assistant session running. */
    fun stopAnswerGeneration() {
        liveDiagnostics?.record(LiveDiagnosticEventKind.ANSWER_CANCELLED, source = "ANSWER",
            questionId = mutable.value.activeQuestionId, revision = mutable.value.activeQuestionRevision,
            outcome = "user_stop")
        cancelTurnTranslationScope(activeUiTurnTranslationScope)
        clearTranslationRetryContext()
        answerRequests.invalidate()
        oralAnswers.cancelActiveRequest()
        val stoppedKey = oralAnswers.activeDedupKey
        oralAnswers.clearDedupKey()
        transcriptQuestionDispatcher.onAnswerStopped(stoppedKey)
        retrievalJob?.cancel()
        retrievalJob = null
        healthCheckJob?.cancel()
        healthCheckJob = null
        request?.cancel()
        request = null
        val transcript = TranscriptStore.state.value
        mutable.value = syncOralHistory(mutable.value.copy(
            generating = false,
            answerError = "",
            answerRetryAttempt = 0,
            answerRetryMax = 0,
            answerRetryReason = "",
            oralStatus = if (mutable.value.activeQuestion.isNotBlank()) OralQuestionStatus.FAILED else mutable.value.oralStatus,
            pipelineStage = if (mutable.value.autoAssist) transcript.stage else AssistPipelineStage.WAITING_FOR_SPEECH,
            remoteQuestionSources = emptyList(),
            remoteQuestionStatus = "",
            localKnowledgeStatus = "",
            localKnowledgeSources = emptyList(),
            notice = "已停止回答",
            translationRetryMessage = "",
            translationRetryBlocked = false,
        ))
    }

    /**
     * Independent "停止辅助" action: ends the current capture/transcription/generation/translation
     * and background resources, preserves completed Q&A and saveable partial content, archives the
     * session under its stable session id with endedAt/duration, and returns to a startable state for
     * the next new session (re-applying default knowledge libraries). Pause/resume is NOT this path.
     * Returns true when the stop completed (record archived or explicitly no content); false when
     * content is preserved and archive save must be retried via [retryUnsavedHistorySaves].
     */
    internal fun stopAssist(): Boolean {
        liveDiagnostics?.record(
            LiveDiagnosticEventKind.ANSWER_CANCELLED,
            source = "SESSION",
            questionId = mutable.value.activeQuestionId,
            revision = mutable.value.activeQuestionRevision,
            outcome = "assist_stopped",
        )
        val hasPendingStop = stopAssistCoordinator.snapshot().requestId != null
        // 1. Immediately stop current generation, translations, retrieval, queued questions and mic.
        cancelActiveTranslations()
        answerRequests.invalidate()
        oralAnswers.cancelActiveRequest()
        oralAnswers.clearDedupKey()
        transcriptQuestionDispatcher.resetOralSession()
        stopLocalMicTrigger()
        localMicStartPending = false
        recordLocalMicDiagnostic("assist_stopped")
        retrievalJob?.cancel()
        retrievalJob = null
        request?.cancel()
        request = null
        healthCheckJob?.cancel()
        healthCheckJob = null
        fragmentFlushJob?.cancel()
        fragmentFlushJob = null
        questions.baseline(TranscriptStore.state.value.finalizedCount)
        observedTranscriptCount = TranscriptStore.state.value.finalizedCount
        setAutoAssist(false, keepNotice = true)
        runCatching {
            val app = getApplication<Application>()
            if (OverlayService.state.value.enabled) {
                app.startService(Intent(app, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
            }
        }
        mutable.value = mutable.value.copy(
            generating = false,
            queuedQuestions = 0,
            pendingTriggerQuestion = "",
            answerRetryAttempt = 0,
            answerRetryMax = 0,
            answerRetryReason = "",
            translationRetryMessage = "",
            translationRetryBlocked = false,
            pipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
        )
        val controller = runCatching { historyController() }.getOrNull()
        if (controller == null) {
            stopAssistCoordinator.invalidate()
            cancelStopAssistPendingResources()
            runCatching {
                val app = getApplication<Application>()
                app.startService(
                    Intent(app, PlaybackCaptureService::class.java)
                        .setAction(PlaybackCaptureService.ACTION_STOP_ASSIST),
                )
            }
            return finishStopAssistWithoutHistory("已停止辅助，本场没有可保存的问答内容，未生成历史记录。")
        }
        val decision = if (hasPendingStop) {
            stopAssistCoordinator.retryPending()
        } else {
            val sessionId = controller.activeLiveSession()?.id
                ?: controller.state.value.activeLiveSessionId
                ?: boundLiveSessionId
            val sessionEpoch = controller.currentLiveSessionEpoch()
            stopAssistCoordinator.beginStop(sessionId, sessionEpoch)
        } ?: return false
        return when (decision) {
            is StopAssistStartDecision.SendRequest -> dispatchStopAssistRequest(decision)
            is StopAssistStartDecision.AlreadyWaiting -> false
            is StopAssistStartDecision.AlreadyConfirmedRetryArchive -> {
                if (stopAssistSettlePending) return false
                completeConfirmedStopAssist(
                    controller = controller,
                    requestId = decision.requestId,
                    sessionId = decision.sessionId,
                    sessionEpoch = decision.sessionEpoch,
                    stopRequestedAtEpochMs = decision.stopRequestedAtEpochMs,
                    finalSequence = stopAssistFinalSequence,
                )
            }
        }
    }

    private fun retryPendingStopAssist(controller: InterviewHistoryController): Boolean {
        if (stopAssistSettlePending) return false
        val decision = stopAssistCoordinator.retryPending() ?: run {
            cancelStopAssistPendingResources()
            mutable.update {
                it.copy(
                    stopAssistArchivePending = false,
                    stopAssistAwaitingConfirmation = false,
                    unsavedHistoryCanRetrySave = false,
                )
            }
            return false
        }
        return when (decision) {
            is StopAssistStartDecision.SendRequest -> dispatchStopAssistRequest(decision)
            is StopAssistStartDecision.AlreadyWaiting -> false
            is StopAssistStartDecision.AlreadyConfirmedRetryArchive -> completeConfirmedStopAssist(
                controller = controller,
                requestId = decision.requestId,
                sessionId = decision.sessionId,
                sessionEpoch = decision.sessionEpoch,
                stopRequestedAtEpochMs = decision.stopRequestedAtEpochMs,
                finalSequence = stopAssistFinalSequence,
            )
        }
    }

    /**
     * Dispatches the bounded, non-blocking stop request to [PlaybackCaptureService] and waits for
     * its per-session confirmation result. The UI thread never sleeps; a handler timeout marks a
     * retryable failure while preserving all session data and the exact stop target.
     */
    private fun dispatchStopAssistRequest(decision: StopAssistStartDecision.SendRequest): Boolean {
        cancelStopAssistPendingResources()
        val app = getApplication<Application>()
        val reply = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (stopAssistReceiver !== this) return
                val requestId = resultData?.getLong(PlaybackCaptureService.EXTRA_STOP_REQUEST_ID, -1L) ?: -1L
                val sessionId = resultData?.getString(PlaybackCaptureService.EXTRA_STOP_SESSION_ID)
                val sessionEpoch = resultData?.getLong(PlaybackCaptureService.EXTRA_STOP_SESSION_EPOCH, -1L) ?: -1L
                if (resultCode == PlaybackCaptureService.STOP_ASSIST_RESULT_CONFIRMED) {
                    val finalSequence = resultData?.getLong(
                        PlaybackCaptureService.EXTRA_STOP_FINAL_SEQUENCE,
                        -1L,
                    ) ?: -1L
                    onStopAssistServiceConfirmed(requestId, sessionId, sessionEpoch, finalSequence)
                } else {
                    val message = resultData?.getString(PlaybackCaptureService.EXTRA_ERROR)
                        ?.takeIf { it.isNotBlank() }
                        ?: "采集服务未能确认停止辅助，请重试。"
                    onStopAssistServiceFailed(requestId, message)
                }
            }
        }
        stopAssistReceiver = reply
        mutable.update { current ->
            current.copy(
                stopAssistArchivePending = true,
                stopAssistAwaitingConfirmation = true,
                liveHistorySaveStatus = LiveHistorySaveStatus.IDLE,
                liveHistorySaveError = "",
                unsavedHistoryCanRetrySave = false,
                notice = "正在停止辅助，等待采集服务确认…",
            )
        }
        val intent = Intent(app, PlaybackCaptureService::class.java)
            .setAction(PlaybackCaptureService.ACTION_STOP_ASSIST)
            .putExtra(PlaybackCaptureService.EXTRA_STOP_REQUEST_ID, decision.requestId)
            .putExtra(PlaybackCaptureService.EXTRA_STOP_SESSION_ID, decision.sessionId)
            .putExtra(PlaybackCaptureService.EXTRA_STOP_SESSION_EPOCH, decision.sessionEpoch)
            .putExtra(PlaybackCaptureService.EXTRA_STOP_REQUESTED_AT_EPOCH_MS, decision.stopRequestedAtEpochMs)
            .putExtra(PlaybackCaptureService.EXTRA_STOP_REPLY, reply)
        val deliveryError = runCatching {
            checkNotNull(app.startService(intent)) { "无法发送停止辅助请求" }
        }.exceptionOrNull()
        if (deliveryError != null) {
            if (stopAssistReceiver === reply) stopAssistReceiver = null
            val marked = stopAssistCoordinator.onDeliveryFailure(decision.requestId) ==
                StopAssistTimeoutResult.MARKED_FAILED
            if (marked) {
                failStopAssistArchive(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    message = "停止辅助请求发送失败（${deliveryError.message ?: "系统服务不可用"}），本场内容已保留，请点击重试。",
                    noticeText = "停止辅助请求发送失败，本场内容已保留，请点击重试。",
                )
            }
            return false
        }
        val delayMs = (decision.deadlineEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val timeoutRunnable = Runnable {
            stopAssistTimeoutRunnable = null
            onStopAssistConfirmationTimeout(decision.requestId)
        }
        stopAssistTimeoutRunnable = timeoutRunnable
        main.postDelayed(timeoutRunnable, delayMs)
        return false
    }

    private fun onStopAssistConfirmationTimeout(requestId: Long) {
        if (stopAssistCoordinator.onTimeout(requestId) != StopAssistTimeoutResult.MARKED_FAILED) return
        cancelStopAssistPendingResources()
        failStopAssistArchive(
            status = LiveTurnRecordStatus.STORAGE_FAILED,
            message = "等待采集服务确认停止辅助超时，本场内容已保留，请点击重试。",
            noticeText = "等待采集服务停止确认超时，本场内容已保留，请点击重试。",
        )
    }

    private fun onStopAssistServiceFailed(requestId: Long, message: String) {
        if (stopAssistCoordinator.onServiceRejected(requestId) != StopAssistTimeoutResult.MARKED_FAILED) return
        cancelStopAssistPendingResources()
        failStopAssistArchive(
            status = LiveTurnRecordStatus.STORAGE_FAILED,
            message = "采集服务停止确认失败（$message），本场内容已保留，请点击重试。",
            noticeText = "采集服务未能确认停止辅助，本场内容已保留，请点击重试。",
        )
    }

    private fun onStopAssistServiceConfirmed(
        requestId: Long,
        sessionId: String?,
        sessionEpoch: Long,
        finalSequence: Long,
    ) {
        val result = stopAssistCoordinator.onServiceConfirmation(requestId, sessionId, sessionEpoch)
        if (result != StopAssistConfirmationResult.ACCEPTED) return
        cancelStopAssistPendingResources()
        stopAssistFinalSequence = finalSequence
        mutable.update { current ->
            current.copy(
                stopAssistArchivePending = true,
                stopAssistAwaitingConfirmation = false,
                notice = "正在停止辅助，正在保存最后记录…",
            )
        }
        // Let transcript finalization callbacks already queued before the service confirmation run
        // on the main looper, then flush those last valid callbacks before archiving the session.
        val settleRunnable = Runnable {
            stopAssistTimeoutRunnable = null
            stopAssistSettlePending = false
            completeConfirmedStopAssistAfterSettle(requestId, sessionId, sessionEpoch, finalSequence)
        }
        stopAssistSettlePending = true
        stopAssistTimeoutRunnable = settleRunnable
        main.postDelayed(settleRunnable, STOP_ASSIST_FINAL_CALLBACK_SETTLE_MS)
    }

    private fun completeConfirmedStopAssistAfterSettle(
        requestId: Long,
        sessionId: String?,
        sessionEpoch: Long,
        finalSequence: Long,
    ): Boolean {
        if (!stopAssistCoordinator.canFlushAndArchive(requestId, sessionId, sessionEpoch)) return false
        val controller = runCatching { historyController() }.getOrNull()
        if (controller == null) {
            return failStopAssistArchive(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                message = "历史存储不可用，停止辅助尚未完成，本场内容已保留，请点击重试。",
                noticeText = "停止辅助尚未完成，本场内容已保留，请点击重试。",
            )
        }
        val snapshot = stopAssistCoordinator.snapshot()
        val stopRequestedAt = snapshot.stopRequestedAtEpochMs ?: System.currentTimeMillis()
        // finalSequence is the service-confirmed transcript barrier; the consumer flush below
        // persists every retained event up to at least this sequence before archive.
        if (finalSequence < 0L) {
            return failStopAssistArchive(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                message = "采集服务未返回有效的停止确认序列，本场内容已保留，请点击重试。",
                noticeText = "停止辅助确认无效，本场内容已保留，请点击重试。",
            )
        }
        return completeConfirmedStopAssist(
            controller = controller,
            requestId = requestId,
            sessionId = sessionId,
            sessionEpoch = sessionEpoch,
            stopRequestedAtEpochMs = stopRequestedAt,
            finalSequence = finalSequence,
        )
    }

    private fun completeConfirmedStopAssist(
        controller: InterviewHistoryController,
        requestId: Long,
        sessionId: String?,
        sessionEpoch: Long,
        stopRequestedAtEpochMs: Long,
        finalSequence: Long? = null,
    ): Boolean {
        if (!stopAssistCoordinator.canFlushAndArchive(requestId, sessionId, sessionEpoch)) return false
        val targetSessionId = sessionId
            ?: controller.state.value.activeLiveSessionId
            ?: boundLiveSessionId
        val existingTarget = targetSessionId?.let { controller.sessionById(it) }
        val alreadyArchived = existingTarget?.endedAtEpochMs != null
        if (!alreadyArchived) {
            // Flush any finalized transcript events that arrived before the service stopped.
            val flushError = runCatching { processTranscriptTimelineDelta(TranscriptStore.state.value) }
                .exceptionOrNull()
            if (flushError != null) {
                return failStopAssistArchive(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    message = "停止辅助时最后转写回调保存失败（${flushError.message ?: "读取失败"}），本场内容已保留，请点击重试。",
                    noticeText = "停止辅助时最后记录保存失败，本场内容已保留，请点击重试。",
                )
            }
            if (finalSequence != null && lastProcessedTimelineSeq < finalSequence) {
                return failStopAssistArchive(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    message = "停止辅助时最后转写回调尚未落盘（已处理至 $lastProcessedTimelineSeq，服务确认至 $finalSequence），本场内容已保留，请点击重试。",
                    noticeText = "停止辅助时最后记录尚未保存完成，本场内容已保留，请点击重试。",
                )
            }
            // Flush any pending auto-save retries for the active session first.
            val (_, updatedState) = liveHistorySaveCoordinator.retryPendingSaves(controller, mutable.value)
            mutable.value = mutable.value.copyHistorySaveFieldsFrom(updatedState)
            if (liveHistorySaveCoordinator.pendingCount() > 0) {
                return failStopAssistArchive(
                    status = if (updatedState.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED) {
                        LiveTurnRecordStatus.RESTORE_BLOCKED
                    } else {
                        LiveTurnRecordStatus.STORAGE_FAILED
                    },
                    message = updatedState.liveHistorySaveError.ifBlank { "停止辅助时仍有问答尚未保存，请点击重试保存。" },
                )
            }
            // Save the currently visible partial answer if valid and not already persisted.
            val partialFailure = persistPartialAnswerForStop(controller)
            if (partialFailure != null) {
                return failStopAssistArchive(
                    status = partialFailure.status,
                    message = partialFailure.errorMessage ?: "停止辅助时当前问答保存失败，内容已保留，请点击重试保存。",
                )
            }
        }
        // Archive the active session in place under its stable id with explicit endedAt.
        val archive = controller.endActiveLiveSession(
            sessionId = targetSessionId ?: controller.state.value.activeLiveSessionId ?: boundLiveSessionId,
            endedAtEpochMs = stopRequestedAtEpochMs,
        )
        boundLiveSessionEpoch = controller.currentLiveSessionEpoch()
        return when (archive.status) {
            LiveSessionArchiveStatus.ARCHIVED,
            LiveSessionArchiveStatus.ALREADY_ARCHIVED -> {
                if (!stopAssistCoordinator.onArchiveSuccess(requestId)) return false
                finishStopAssistSuccess("已停止辅助，本场记录已保存到历史。")
            }
            LiveSessionArchiveStatus.NO_CONTENT -> {
                if (!stopAssistCoordinator.onArchiveSuccess(requestId)) return false
                finishStopAssistWithoutHistory(
                    if (controller.isRecordingEnabled()) {
                        "已停止辅助，本场没有可保存的问答内容，未生成历史记录。"
                    } else {
                        "已停止辅助，历史记录已关闭，本场未保存历史记录。"
                    },
                )
            }
            LiveSessionArchiveStatus.STORAGE_FAILED -> failStopAssistArchive(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                message = archive.errorMessage ?: "停止辅助时历史归档保存失败，内容已保留，请点击重试保存。",
            )
            LiveSessionArchiveStatus.RESTORE_BLOCKED -> failStopAssistArchive(
                status = LiveTurnRecordStatus.RESTORE_BLOCKED,
                message = archive.errorMessage ?: "停止辅助时历史保存受阻，内容已保留，请完成恢复后重试。",
                noticeText = "停止辅助时历史保存受阻，内容已保留，请完成恢复后重试。",
            )
            LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED -> {
                // Keep the exact bound session so retries only heal the pointer cleanup and never
                // re-save partial turns or re-mint write tokens for the already archived record.
                boundLiveSessionId = archive.sessionId ?: targetSessionId ?: boundLiveSessionId
                boundLiveSessionEpoch = controller.currentLiveSessionEpoch()
                failStopAssistArchive(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    message = archive.errorMessage ?: "本场记录已保存，但活动场次指针清理失败，请重试完成停止辅助。",
                    noticeText = "停止辅助时活动场次指针清理失败，本场尚未完成归档，请点击重试保存。",
                )
            }
        }
    }

    private fun persistPartialAnswerForStop(controller: InterviewHistoryController): LiveTurnRecordResult? {
        val current = mutable.value
        val displayQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(current.activeQuestion)
        val partialAnswer = current.answer.trim()
        if (displayQuestion.isBlank() || partialAnswer.isBlank()) return null
        val alreadyInUiHistory = current.history.any { turn ->
            HistoryLimits.stripSpokenBackgroundFromQuestion(turn.question) == displayQuestion &&
                turn.answer.trim() == partialAnswer
        }
        val alreadyPersisted = controller.activeLiveSession()?.turns?.any { turn ->
            HistoryLimits.stripSpokenBackgroundFromQuestion(turn.question) == displayQuestion &&
                turn.aiSuggestedAnswer.trim() == partialAnswer
        } == true
        if (alreadyInUiHistory || alreadyPersisted) {
            stopPartialTurn = null
            return null
        }
        val answerLanguage = current.activeAnswerEffectiveLanguage.ifBlank { current.language }
        val turn = stopPartialTurn ?: HistoryTurnRecord(
            id = "turn-${java.util.UUID.randomUUID()}",
            timestampEpochMs = System.currentTimeMillis(),
            question = displayQuestion,
            rawQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(current.activeQuestionRaw),
            questionTranslation = current.activeQuestionTranslation.trim(),
            aiSuggestedAnswer = partialAnswer,
            aiSuggestedAnswerChinese = current.answerChinese.trim(),
            answerLanguage = answerLanguage,
            englishSpokenStyle = if (answerLanguage == "en-US") current.englishSpokenStyle.wireValue else "",
            candidateActualAnswer = "",
            candidateAnswerSource = CandidateAnswerSource.NONE,
            localKnowledgeSources = current.localKnowledgeSources,
        ).also { stopPartialTurn = it }
        val token = controller.captureLiveWriteToken() ?: return null
        val resumeName = current.resumes.firstOrNull { it.id == current.selectedResumeId }?.name.orEmpty()
        val result = runCatching {
            controller.recordLiveTurnDetailed(
                token = token,
                turn = turn,
                language = current.language,
                resumeName = resumeName,
                jdExcerpt = current.jd,
            )
        }.getOrElse { error ->
            LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = error.message?.takeIf(String::isNotBlank) ?: "当前问答保存失败",
                sessionId = token.sessionId,
            )
        }
        return when (result.status) {
            LiveTurnRecordStatus.SAVED -> {
                stopPartialTurn = null
                null
            }
            LiveTurnRecordStatus.PRIVACY_REJECTED -> {
                stopPartialTurn = null
                null
            }
            LiveTurnRecordStatus.STORAGE_FAILED,
            LiveTurnRecordStatus.RESTORE_BLOCKED -> result
        }
    }

    private fun failStopAssistArchive(
        status: LiveTurnRecordStatus,
        message: String,
        noticeText: String? = null,
    ): Boolean {
        val isRestoreBlocked = status == LiveTurnRecordStatus.RESTORE_BLOCKED
        mutable.value = mutable.value.copy(
            stopAssistArchivePending = true,
            stopAssistAwaitingConfirmation = false,
            liveHistorySaveStatus = if (isRestoreBlocked) {
                LiveHistorySaveStatus.RESTORE_BLOCKED
            } else {
                LiveHistorySaveStatus.STORAGE_FAILED
            },
            liveHistorySaveError = message,
            unsavedHistoryTurnCount = maxOf(mutable.value.unsavedHistoryTurnCount, 1),
            unsavedHistoryCanRetrySave = true,
            notice = noticeText ?: if (isRestoreBlocked) {
                "停止辅助时历史保存受阻，内容已保留，请完成恢复后重试。"
            } else {
                "停止辅助时历史保存失败，内容已保留，请点击重试保存。"
            },
        )
        return false
    }

    private fun finishStopAssistSuccess(notice: String): Boolean {
        val controller = runCatching { historyController() }.getOrNull()
        cancelStopAssistPendingResources()
        boundLiveSessionId = null
        boundLiveSessionEpoch = controller?.currentLiveSessionEpoch() ?: boundLiveSessionEpoch
        stopPartialTurn = null
        val nextHomeEventId = mutable.value.stopAssistHomeEventId + 1L
        resetUiAfterStoppedAssist(notice, nextHomeEventId)
        localKnowledgeControllerOrNull()?.resetForNewSession()
        return true
    }

    private fun finishStopAssistWithoutHistory(notice: String): Boolean {
        val controller = runCatching { historyController() }.getOrNull()
        cancelStopAssistPendingResources()
        boundLiveSessionId = null
        boundLiveSessionEpoch = controller?.currentLiveSessionEpoch() ?: boundLiveSessionEpoch
        stopPartialTurn = null
        val effectiveNotice = if (mutable.value.notice.contains("已停止辅助")) mutable.value.notice else notice
        val nextHomeEventId = mutable.value.stopAssistHomeEventId + 1L
        resetUiAfterStoppedAssist(effectiveNotice, nextHomeEventId)
        localKnowledgeControllerOrNull()?.resetForNewSession()
        return true
    }

    private fun cancelStopAssistPendingResources() {
        stopAssistTimeoutRunnable?.let { main.removeCallbacks(it) }
        stopAssistTimeoutRunnable = null
        stopAssistReceiver = null
        stopAssistSettlePending = false
        stopAssistFinalSequence = null
    }

    private fun invalidateStopAssistPending() {
        stopAssistCoordinator.invalidate()
        cancelStopAssistPendingResources()
    }

    internal fun acknowledgeStopAssistHomeEvent() {
        mutable.update { current ->
            if (current.stopAssistHomeEventId == 0L) current else current.copy(stopAssistHomeEventId = 0L)
        }
    }

    private fun resetUiAfterStoppedAssist(notice: String, stopAssistHomeEventId: Long) {
        cancelActiveTranslations()
        answerRequests.invalidate()
        oralAnswers.cancelActiveRequest()
        oralAnswers.clearDedupKey()
        oralAnswers.reset()
        transcriptQuestionDispatcher.resetOralSession()
        questions.baseline(TranscriptStore.state.value.finalizedCount)
        observedTranscriptCount = TranscriptStore.state.value.finalizedCount
        synchronized(timelineProcessLock) {
            val seq = TranscriptStore.latestTimelineSequence()
            lastProcessedTimelineSeq = maxOf(lastProcessedTimelineSeq, seq)
            recordedTimelineCount = maxOf(recordedTimelineCount, seq)
            TranscriptStore.resetTimelineConsumer(timelineConsumerId, lastProcessedTimelineSeq)
        }
        mutable.value = liveHistorySaveCoordinator.clearAll(
            mutable.value.copy(
                question = "",
                answer = "",
                answerShort = "",
                answerShortChinese = "",
                showFullAnswer = false,
                answerChinese = "",
                answerError = "",
                answerTranslationStatus = BilingualTranslationStatus.IDLE,
                answerTranslationError = "",
                answerRetryAttempt = 0,
                answerRetryMax = 0,
                answerRetryReason = "",
                activeQuestion = "",
                activeQuestionRaw = "",
                activeQuestionCorrections = emptyList(),
                activeQuestionIsFollowUp = false,
                activeQuestionTranslation = "",
                activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                activeQuestionTranslationError = "",
                activeQuestionId = null,
                activeQuestionRevision = 1,
                oralStatus = OralQuestionStatus.LISTENING,
                activeQuestionNeedsDetail = "",
                oralHistory = emptyList(),
                viewedQuestionId = null,
                showingOfflinePreview = false,
                history = emptyList(),
                remoteQuestionSources = emptyList(),
                remoteQuestionStatus = "",
                localKnowledgeStatus = "",
                localKnowledgeSources = emptyList(),
                skippedSelfCandidates = emptyList(),
                skippedSelfOverflowCount = 0,
                pendingTriggerQuestion = "",
                latestTranscriptLine = "",
                latestTranscriptFinal = false,
                queuedQuestions = 0,
                generating = false,
                autoAssist = false,
                pipelineStage = AssistPipelineStage.WAITING_FOR_SPEECH,
                translationRetryMessage = "",
                translationRetryBlocked = false,
                liveHistorySaveStatus = LiveHistorySaveStatus.IDLE,
                liveHistorySaveError = "",
                unsavedHistoryTurnCount = 0,
                unsavedTranscriptEntryCount = 0,
                droppedTranscriptEntryCount = 0,
                droppedUpstreamTranscriptCount = 0,
                droppedRetryQueueTranscriptCount = 0,
                transcriptOverflowWarning = "",
                unsavedHistoryCanRetrySave = false,
                stopAssistArchivePending = false,
                stopAssistAwaitingConfirmation = false,
                stopAssistHomeEventId = stopAssistHomeEventId,
                notice = notice,
            ),
        )
    }

    private fun estimateOralUsage(prompt: String, answer: String): OralUsage {
        // Local estimate only; no extra provider call is made to obtain usage numbers.
        val input = (prompt.length / 4).coerceAtLeast(1)
        val output = (answer.length / 4).coerceAtLeast(1)
        return OralUsage(inputTokens = input, outputTokens = output)
    }

    private fun resolveRawQuestionAndCorrections(correctedDisplayQuestion: String): Pair<String, List<AsrCorrectionSpan>> {
        val recentFinals = TranscriptStore.state.value.finalized.takeLast(6).asReversed()
        val hints = normalizationHints()
        val recent = recentConversationContext()
        val entries = technicalVocabulary().state.value.entries
        for (raw in recentFinals) {
            val result = AsrContextCorrector.correct(raw, hints, recent, entries)
            if (result.correctedText.trim() == correctedDisplayQuestion) {
                return raw.trim() to result.spans
            }
        }
        // Check joined two-fragment tail if merged across adjacent finals (matching QuestionQueue.smartJoinFragments)
        if (recentFinals.size >= 2) {
            val candidateJoins = listOf(
                smartJoinFragments(recentFinals[1], recentFinals[0]),
                recentFinals[1].trimEnd('。', '.', '，', ',') + recentFinals[0].trim(),
            ).distinct()
            for (joinedRaw in candidateJoins) {
                val joinedResult = AsrContextCorrector.correct(joinedRaw, hints, recent, entries)
                if (joinedResult.correctedText.trim() == correctedDisplayQuestion) {
                    return joinedRaw.trim() to joinedResult.spans
                }
            }
        }
        return "" to emptyList()
    }

    fun resetInterview() {
        cancel()
        invalidateStopAssistPending()
        stopPartialTurn = null
        localKnowledgeControllerOrNull()?.resetForNewSession()
        fragmentFlushJob?.cancel()
        fragmentFlushJob = null
        boundLiveSessionId = null
        TranscriptStore.clear()
        synchronized(timelineProcessLock) {
            val resetSeq = TranscriptStore.state.value.finalizedCount
            recordedTimelineCount = resetSeq
            lastProcessedTimelineSeq = resetSeq
            TranscriptStore.resetTimelineConsumer(timelineConsumerId, resetSeq)
        }
        val current = mutable.value
        val resumeName = current.resumes.firstOrNull { it.id == current.selectedResumeId }?.name.orEmpty()
        runCatching {
            historyController().startNewLiveSession(
                language = current.language,
                resumeName = resumeName,
                jdExcerpt = current.jd,
            )
        }
        mutable.value = liveHistorySaveCoordinator.clearAll(
            mutable.value.copy(question = "", answer = "", answerShort = "", answerShortChinese = "",
                showFullAnswer = false, answerChinese = "",
                answerTranslationStatus = BilingualTranslationStatus.IDLE, answerTranslationError = "",
                activeQuestion = "",
                activeQuestionRaw = "", activeQuestionCorrections = emptyList(),
                activeQuestionIsFollowUp = false, activeQuestionTranslation = "",
                activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE,
                activeQuestionTranslationError = "",
                skippedSelfCandidates = emptyList(), skippedSelfOverflowCount = 0,
                showingOfflinePreview = false, history = emptyList(),
                remoteQuestionSources = emptyList(), remoteQuestionStatus = "",
                localKnowledgeStatus = "", localKnowledgeSources = emptyList(), notice = "已开始新会话",
                translationRetryMessage = "", translationRetryBlocked = false,
                stopAssistArchivePending = false, stopAssistAwaitingConfirmation = false,
                unsavedHistoryCanRetrySave = false),
        )
    }

    override fun onCleared() {
        viewModelCleared = true
        invalidateStopAssistPending()
        localMicStartPending = false
        stopLocalMicTrigger()
        cancelActiveTranslations()
        TranscriptStore.unregisterTimelineConsumer(timelineConsumerId)
        resumeRequestId++
        resumeRequest?.cancel()
        answerRequests.invalidate()
        request?.cancel()
        healthCheckJob?.cancel()
        super.onCleared()
    }
}
