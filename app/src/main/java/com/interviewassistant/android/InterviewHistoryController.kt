package com.interviewassistant.android

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class InterviewHistoryUiState(
    val sessions: List<InterviewHistorySession> = emptyList(),
    val activeLiveSessionId: String? = null,
    val recordingEnabled: Boolean = true,
    val transcriptTimelineAuthorized: Boolean = false,
    val retentionPolicy: HistoryRetentionPolicy = HistoryRetentionPolicy.FOREVER,
    val deletedSessionTombstones: Set<String> = emptySet(),
    val stateVersion: Long = 1L,
    val reviewingSessionId: String? = null,
    val reviewErrorBySessionId: Map<String, String> = emptyMap(),
    val lastNotice: String? = null,
    val lastError: String? = null,
) {
    val activeLiveSession: InterviewHistorySession?
        get() = activeLiveSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
}

/**
 * Thread-safe coordinator for HIS-01..HIS-10 with fail-closed privacy guarantees:
 * - Per-session atomic persistence across app restarts (HIS-01)
 * - Editable company / position / round metadata (HIS-02)
 * - Explicit opt-in authorization for timestamped, source-attributed transcript timeline (HIS-03)
 * - User-triggered whole-session AI review with strict evidence guardrails & answer-edit invalidation (HIS-04, HIS-06)
 * - Candidate actual answer manual supplement separate from AI suggestion (HIS-05, HIS-06)
 * - Full-text search & SAF export helpers (HIS-07, HIS-08)
 * - Cross-device backup & version-checked idempotent failure-safe restore (HIS-09)
 * - Confirmed single-session delete (synced with legacy mock store), retention cleanup with checked deletes,
 *   fail-closed recording/timeline settings, and async anti-revival guards (HIS-10)
 */
internal class InterviewHistoryController(
    private val store: InterviewHistoryStore,
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val reviewRunner: SessionReviewNetworkRunner? = null,
    private val deleteLegacyMockSession: (exactMockId: String?, historyId: String) -> Boolean = { _, _ -> true },
    private val readLockdownRecordingOff: () -> Boolean = { false },
    private val writeLockdownRecordingOff: (Boolean) -> Boolean = { true },
    private val readLockdownTimelineOff: () -> Boolean = { false },
    private val writeLockdownTimelineOff: (Boolean) -> Boolean = { true },
) {
    private val lock = Any()
    private var settings: HistorySettings
    private var sessions: MutableList<InterviewHistorySession>
    private var storeStateVersion: Long = 1L
    private var recordingGeneration: Long = 1L
    private var timelineGeneration: Long = 1L
    private var pendingLiveSessionId: String? = null
    private var activeReviewGeneration: Long = 0L
    private var activeReviewSessionId: String? = null
    private var activeReviewTurnsDigest: List<String> = emptyList()
    private var activeReviewHandle: SessionReviewRequestHandle? = null

    private val _state: MutableStateFlow<InterviewHistoryUiState>
    val state: StateFlow<InterviewHistoryUiState> get() = _state.asStateFlow()

    init {
        val lockdownRecording = runCatching { readLockdownRecordingOff() }.getOrDefault(true)
        val lockdownTimeline = runCatching { readLockdownTimelineOff() }.getOrDefault(true)
        val loadResult = store.loadSettingsResult(
            lockdownRecordingOff = lockdownRecording,
            lockdownTimelineOff = lockdownTimeline,
        )
        val loadedSettings = loadResult.settings
        val loadedSessions = store.loadAllSessions().toMutableList()
        val tombstones = loadedSettings.deletedSessionTombstones.toMutableSet()
        var settingsChanged = false
        val startupErrors = mutableListOf<String>()
        loadResult.errorMessage?.let(startupErrors::add)
        if (store.hasInterruptedRestore()) startupErrors.add("备份恢复回滚尚未完成，历史已暂时隐藏，请检查存储后重试")
        val pendingLegacyDeletes = loadedSettings.pendingLegacyMockDeletes.filterTo(LinkedHashSet()) { exactId ->
            !deleteLegacyMockSession(exactId, mockSessionHistoryId(exactId))
        }
        if (pendingLegacyDeletes.isNotEmpty()) startupErrors.add("有 ${pendingLegacyDeletes.size} 条关联模拟记录待清理，请重试")
        if (pendingLegacyDeletes != loadedSettings.pendingLegacyMockDeletes) settingsChanged = true

        // Remove any lingering files or legacy mock entries for tombstoned sessions.
        val iter = loadedSessions.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (s.id in tombstones) {
                store.deleteSession(s.id)
                if (s.kind == InterviewSessionKind.MOCK) {
                    deleteLegacyMockSession(s.sourceMockSessionId.takeIf(String::isNotBlank), s.id)
                }
                iter.remove()
            }
        }

        // Apply configured retention policy on startup (HIS-10).
        val cutoff = loadedSettings.retentionPolicy.cutoffEpochMs(nowProvider())
        if (cutoff != null) {
            val expired = loadedSessions.filter { it.updatedAtEpochMs < cutoff }
            if (expired.isNotEmpty()) {
                var startupFailedDeletes = 0
                expired.forEach { old ->
                    val fileRemoved = store.deleteSession(old.id)
                    val legacyRemoved = if (old.kind == InterviewSessionKind.MOCK) {
                        deleteLegacyMockSession(old.sourceMockSessionId.takeIf(String::isNotBlank), old.id)
                    } else {
                        true
                    }
                    if (!fileRemoved || !legacyRemoved) {
                        startupFailedDeletes++
                    }
                    tombstones.add(old.id)
                }
                loadedSessions.removeAll { it.updatedAtEpochMs < cutoff }
                settingsChanged = true
                if (startupFailedDeletes > 0) {
                    startupErrors.add("启动清理过期历史时有 $startupFailedDeletes 场未能完全删除文件，已在本次会话屏蔽")
                }
            }
        }

        val validActiveId = loadedSettings.activeLiveSessionId
            ?.takeIf { id -> id !in tombstones && loadedSessions.any { it.id == id && it.kind == InterviewSessionKind.LIVE } }
        if (validActiveId != loadedSettings.activeLiveSessionId) {
            settingsChanged = true
        }

        settings = loadedSettings.copy(
            activeLiveSessionId = validActiveId,
            deletedSessionTombstones = tombstones.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingLegacyMockDeletes = pendingLegacyDeletes,
        )
        sessions = loadedSessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()

        // Never silently overwrite a corrupted settings file on startup; preserve evidence & keep fail-closed.
        if (settingsChanged && !loadResult.corrupted) {
            val saved = store.saveSettings(settings)
            if (saved.isFailure) {
                startupErrors.add(saved.exceptionOrNull()?.message ?: "启动同步历史设置失败")
            }
        }

        _state = MutableStateFlow(
            snapshotState(
                lastError = startupErrors.takeIf { it.isNotEmpty() }?.joinToString("；"),
            ),
        )
    }

    fun isRecordingEnabled(): Boolean = synchronized(lock) { settings.recordingEnabled }

    fun isTranscriptTimelineAuthorized(): Boolean = synchronized(lock) { settings.transcriptTimelineAuthorized }

    fun captureTranscriptWriteToken(): HistoryWriteToken? = synchronized(lock) {
        if (!settings.recordingEnabled || !settings.transcriptTimelineAuthorized) return null
        val targetId = settings.activeLiveSessionId ?: pendingLiveSessionId
            ?: "sess-${UUID.randomUUID()}".also { pendingLiveSessionId = it }
        HistoryWriteToken(targetId, recordingGeneration, timelineGeneration)
    }

    fun activeLiveSession(): InterviewHistorySession? = synchronized(lock) {
        val id = settings.activeLiveSessionId ?: return null
        sessions.firstOrNull { it.id == id }
    }

    fun sessionById(sessionId: String): InterviewHistorySession? = synchronized(lock) {
        sessions.firstOrNull { it.id == sessionId }
    }

    fun isMockSessionTombstoned(mockSessionId: String): Boolean = synchronized(lock) {
        val historyId = mockSessionHistoryId(mockSessionId)
        historyId in settings.deletedSessionTombstones
    }

    /**
     * Captures a generation-bound write token before an async live operation starts.
     * Returns null when recording is OFF so no disk write will occur.
     */
    fun captureLiveWriteToken(): HistoryWriteToken? = synchronized(lock) {
        if (!settings.recordingEnabled) return null
        val targetId = settings.activeLiveSessionId
            ?: pendingLiveSessionId?.takeIf { it !in settings.deletedSessionTombstones }
            ?: "sess-${UUID.randomUUID()}".also { pendingLiveSessionId = it }
        HistoryWriteToken(sessionId = targetId, recordingGeneration = recordingGeneration, timelineGeneration = timelineGeneration)
    }

    /**
     * Captures a generation-bound write token before a mock interview async operation (P1-1).
     * Returns null if recording is OFF or the mock session has been deleted/expired.
     */
    fun captureMockWriteToken(mockSessionId: String): HistoryWriteToken? = synchronized(lock) {
        if (!settings.recordingEnabled) return null
        val historyId = mockSessionHistoryId(mockSessionId)
        if (historyId in settings.deletedSessionTombstones) return null
        HistoryWriteToken(sessionId = historyId, recordingGeneration = recordingGeneration)
    }

    /**
     * Checks whether a mock interview write (sync or legacy SharedPreferences) is permitted (P1-1 & P1-2).
     * If [token] was captured before an async call started, turning recording OFF (even if turned back ON later)
     * or deleting the session invalidates the token and blocks ALL disk persistence.
     */
    fun canPersistMockWrite(mockSessionId: String, token: HistoryWriteToken? = null): Boolean = synchronized(lock) {
        if (!settings.recordingEnabled) return false
        val historyId = mockSessionHistoryId(mockSessionId)
        if (historyId in settings.deletedSessionTombstones) return false
        if (token != null) {
            if (token.recordingGeneration != recordingGeneration) return false
            if (token.sessionId != historyId) return false
        }
        true
    }

    /**
     * Starts a fresh live session (detaching from any previous saved session without deleting it).
     */
    fun startNewLiveSession(
        company: String = "",
        position: String = "",
        round: String = "",
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
        persistImmediately: Boolean = false,
    ): InterviewHistorySession? = synchronized(lock) {
        recordingGeneration++
        pendingLiveSessionId = null
        if (!settings.recordingEnabled) {
            settings = settings.copy(activeLiveSessionId = null)
            store.saveSettings(settings)
            publish()
            return null
        }
        val now = nowProvider()
        val id = "sess-${UUID.randomUUID()}"
        val session = InterviewHistorySession(
            id = id,
            kind = InterviewSessionKind.LIVE,
            company = HistoryLimits.sanitizeMeta(company),
            position = HistoryLimits.sanitizeMeta(position),
            round = HistoryLimits.sanitizeMeta(round),
            language = language.ifBlank { "zh-CN" },
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            transcriptAuthorized = settings.transcriptTimelineAuthorized,
            resumeName = HistoryLimits.sanitizeMeta(resumeName),
            jdExcerpt = HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH),
        )
        if (persistImmediately || company.isNotBlank() || position.isNotBlank() || round.isNotBlank()) {
            val saved = store.saveSession(session)
            if (saved.isFailure) {
                publish(lastError = saved.exceptionOrNull()?.message ?: "保存面试场次失败")
                return null
            }
            upsertInMemory(session)
            storeStateVersion++
            settings = settings.copy(activeLiveSessionId = id)
            val settingsSaved = store.saveSettings(settings)
            publish(lastError = settingsSaved.exceptionOrNull()?.message)
            session
        } else {
            pendingLiveSessionId = id
            settings = settings.copy(activeLiveSessionId = null)
            store.saveSettings(settings)
            publish()
            null
        }
    }

    /**
     * Persists a completed live Q&A turn using a pre-captured [HistoryWriteToken].
     * Strips any `<spoken_background>` wrapper so unauthorized ambient speech never leaks into history (P2-2).
     * Discards silently if recording was disabled or the session was deleted while in-flight (HIS-10).
     */
    fun recordLiveTurn(
        token: HistoryWriteToken?,
        turn: HistoryTurnRecord,
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
    ): Boolean = synchronized(lock) {
        if (!settings.recordingEnabled) return false
        val effectiveToken = token ?: return false
        if (effectiveToken.recordingGeneration != recordingGeneration) return false
        if (effectiveToken.sessionId in settings.deletedSessionTombstones) return false

        val sanitizedQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(turn.question)
        if (sanitizedQuestion.isBlank()) return false
        val sanitizedTurn = turn.copy(
            question = sanitizedQuestion,
            rawQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(turn.rawQuestion),
        )

        val now = nowProvider()
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
        val updated = if (existing == null) {
            InterviewHistorySession(
                id = effectiveToken.sessionId,
                kind = InterviewSessionKind.LIVE,
                language = language.ifBlank { "zh-CN" },
                startedAtEpochMs = now,
                updatedAtEpochMs = now,
                transcriptAuthorized = settings.transcriptTimelineAuthorized,
                resumeName = HistoryLimits.sanitizeMeta(resumeName),
                jdExcerpt = HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH),
                turns = listOf(sanitizedTurn),
            )
        } else {
            val nextTurns = (existing.turns.filterNot { it.id == sanitizedTurn.id } + sanitizedTurn)
                .takeLast(HistoryLimits.MAX_TURNS_PER_SESSION)
            existing.copy(
                language = language.ifBlank { existing.language },
                updatedAtEpochMs = now,
                resumeName = existing.resumeName.ifBlank { HistoryLimits.sanitizeMeta(resumeName) },
                jdExcerpt = existing.jdExcerpt.ifBlank { HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH) },
                turns = nextTurns,
                aiReview = if (existing.turns != nextTurns) null else existing.aiReview,
            )
        }

        if (existing != null && turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(updated.turns) && activeReviewSessionId == existing.id) {
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewGeneration++
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            publish(lastError = saveResult.exceptionOrNull()?.message ?: "面试记录落盘失败")
            return false
        }
        upsertInMemory(updated)
        storeStateVersion++
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id) {
            settings = settings.copy(activeLiveSessionId = updated.id)
            store.saveSettings(settings)
        }
        publish(lastError = null)
        true
    }

    /**
     * Persists a timestamped, source-attributed transcript timeline entry ONLY when BOTH
     * [recordingEnabled] AND explicit [transcriptTimelineAuthorized] are true (HIS-03 & HIS-10).
     */
    fun recordTranscriptEntry(
        token: HistoryWriteToken?,
        entry: HistoryTranscriptEntry,
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
    ): Boolean = synchronized(lock) {
        if (!settings.recordingEnabled || !settings.transcriptTimelineAuthorized) return false
        val effectiveToken = token ?: return false
        if (effectiveToken.recordingGeneration != recordingGeneration || effectiveToken.timelineGeneration != timelineGeneration) return false
        if (effectiveToken.sessionId in settings.deletedSessionTombstones) return false
        if (entry.rawText.isBlank() && entry.correctedText.isBlank()) return false

        val now = nowProvider()
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
        val updated = if (existing == null) {
            InterviewHistorySession(
                id = effectiveToken.sessionId,
                kind = InterviewSessionKind.LIVE,
                language = language.ifBlank { "zh-CN" },
                startedAtEpochMs = now,
                updatedAtEpochMs = now,
                transcriptAuthorized = true,
                resumeName = HistoryLimits.sanitizeMeta(resumeName),
                jdExcerpt = HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH),
                transcriptTimeline = listOf(entry),
            )
        } else {
            val nextTimeline = (existing.transcriptTimeline.filterNot { it.id == entry.id } + entry)
                .sortedBy { it.timestampEpochMs }
                .takeLast(HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION)
            existing.copy(
                updatedAtEpochMs = now,
                transcriptAuthorized = true,
                transcriptTimeline = nextTimeline,
                aiReview = if (existing.transcriptTimeline != nextTimeline) null else existing.aiReview,
            )
        }

        if (existing != null && existing.transcriptTimeline != updated.transcriptTimeline && activeReviewSessionId == existing.id) {
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewGeneration++
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            publish(lastError = saveResult.exceptionOrNull()?.message ?: "转写时间线保存失败")
            return false
        }
        upsertInMemory(updated)
        storeStateVersion++
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id) {
            settings = settings.copy(activeLiveSessionId = updated.id)
            store.saveSettings(settings)
        }
        publish(lastError = null)
        true
    }

    /**
     * Mirrors a Mock Interview session into the unified history store, strictly honoring
     * [recordingEnabled], [token] generation, and deletion tombstones (P1-1 & P1-2).
     */
    fun syncMockSession(mockSession: MockInterviewSession, token: HistoryWriteToken? = null): Boolean = synchronized(lock) {
        if (mockSession.questions.isEmpty()) return false
        if (!canPersistMockWrite(mockSession.id, token)) return false
        val historyId = mockSessionHistoryId(mockSession.id)

        val existing = sessions.firstOrNull { it.id == historyId }
        val existingTurnsById = existing?.turns?.associateBy { it.id }.orEmpty()
        val reportByQuestionId = mockSession.report?.answers?.associateBy { it.questionId }.orEmpty()
        val now = mockSession.updatedAt.coerceAtLeast(nowProvider().coerceAtMost(mockSession.updatedAt))

        val mappedTurns = mockSession.questions.mapIndexed { idx, q ->
            val turnId = "mockq-${q.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40).ifBlank { idx.toString() }}"
            val existingTurn = existingTurnsById[turnId]
            val userAnswer = mockSession.answers[q.id].orEmpty().trim()
            val aiSuggested = reportByQuestionId[q.id]?.suggestedAnswer.orEmpty().ifBlank {
                existingTurn?.aiSuggestedAnswer.orEmpty()
            }
            val effectiveActual = userAnswer
            val effectiveSource = if (userAnswer.isNotBlank()) CandidateAnswerSource.MOCK_USER_ANSWER else CandidateAnswerSource.NONE
            HistoryTurnRecord(
                id = turnId,
                timestampEpochMs = existingTurn?.timestampEpochMs ?: (mockSession.updatedAt + idx),
                question = q.text,
                aiSuggestedAnswer = aiSuggested,
                candidateActualAnswer = effectiveActual,
                candidateAnswerSource = effectiveSource,
                candidateAnswerUpdatedAtEpochMs = if (effectiveActual.isNotBlank()) now else null,
            )
        }

        // If candidate answers changed relative to existing review, invalidate old review (P2-1).
        val turnsChanged = existing != null && turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(mappedTurns)

        val mappedReview = if (mockSession.report != null) {
            val report = mockSession.report
            val useChinese = mockSession.settings.language.startsWith("zh", ignoreCase = true)
            val questionReviews = mappedTurns.mapIndexed { idx, turn ->
                val qId = mockSession.questions[idx].id
                val item = reportByQuestionId[qId]
                val status = if (turn.hasCandidateAnswerEvidence) AnswerEvidenceStatus.RECORDED else AnswerEvidenceStatus.NO_EVIDENCE
                QuestionReviewItem(
                    turnId = turn.id,
                    evidenceStatus = status,
                    assessment = if (status == AnswerEvidenceStatus.RECORDED) {
                        item?.feedback.orEmpty().ifBlank { if (useChinese) "已完成模拟评估。" else "Mock evaluation completed." }
                    } else {
                        if (useChinese) "【无本人作答证据，禁止推断发挥】该模拟题未记录本人回答。" else "[No candidate answer recorded; delivery not inferred]"
                    },
                )
            }
            SessionAiReview(
                generatedAtEpochMs = now,
                providerLabel = if (useChinese) "模拟面试报告" else "Mock Interview Report",
                overallSummary = report.summary,
                evidenceNotice = if (useChinese) {
                    "来自模拟面试报告：已记录 ${mappedTurns.count { it.hasCandidateAnswerEvidence }}/${mappedTurns.size} 题本人作答。"
                } else {
                    "Imported from mock interview report: ${mappedTurns.count { it.hasCandidateAnswerEvidence }}/${mappedTurns.size} candidate answers recorded."
                },
                strengths = if (mappedTurns.any { it.hasCandidateAnswerEvidence }) report.strengths else emptyList(),
                gapsAndRisks = report.improvements,
                actionItems = report.improvements,
                questionReviews = questionReviews,
            )
        } else if (turnsChanged) {
            null
        } else {
            existing?.aiReview
        }

        val updated = InterviewHistorySession(
            id = historyId,
            kind = InterviewSessionKind.MOCK,
            company = existing?.company.orEmpty(),
            position = existing?.position?.ifBlank { HistoryLimits.sanitizeMeta(mockSession.settings.role) }
                ?: HistoryLimits.sanitizeMeta(mockSession.settings.role),
            round = existing?.round.orEmpty().ifBlank { "模拟面试" },
            language = mockSession.settings.language,
            startedAtEpochMs = existing?.startedAtEpochMs ?: now,
            updatedAtEpochMs = maxOf(existing?.updatedAtEpochMs ?: 0L, now),
            transcriptAuthorized = existing?.transcriptAuthorized ?: false,
            resumeName = existing?.resumeName.orEmpty(),
            jdExcerpt = HistoryLimits.sanitizeBody(mockSession.settings.jobDescription, HistoryLimits.MAX_JD_EXCERPT_LENGTH),
            sourceMockSessionId = mockSession.id,
            turns = mappedTurns,
            transcriptTimeline = existing?.transcriptTimeline.orEmpty(),
            aiReview = mappedReview,
        )

        if (turnsChanged && activeReviewSessionId == historyId) {
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewGeneration++
        }

        if (existing == updated) return true
        val saved = store.saveSession(updated)
        if (saved.isFailure) {
            publish(lastError = saved.exceptionOrNull()?.message ?: "模拟面试同步历史失败")
            return false
        }
        upsertInMemory(updated)
        storeStateVersion++
        publish(lastError = null)
        true
    }

    /**
     * Updates company / position / round metadata on an existing session (HIS-02).
     */
    fun updateSessionMetadata(
        sessionId: String,
        company: String,
        position: String,
        round: String,
    ): Result<InterviewHistorySession> = synchronized(lock) {
        if (sessionId in settings.deletedSessionTombstones) {
            return Result.failure(IllegalStateException("该场次已删除"))
        }
        val existing = sessions.firstOrNull { it.id == sessionId }
            ?: return Result.failure(IllegalArgumentException("未找到对应场次"))
        val updated = existing.copy(
            company = HistoryLimits.sanitizeMeta(company),
            position = HistoryLimits.sanitizeMeta(position),
            round = HistoryLimits.sanitizeMeta(round),
            updatedAtEpochMs = nowProvider(),
        )
        val saved = store.saveSession(updated)
        if (saved.isFailure) {
            val err = saved.exceptionOrNull() ?: IllegalStateException("场次信息保存失败")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        upsertInMemory(updated)
        storeStateVersion++
        publish(lastError = null)
        Result.success(updated)
    }

    /**
     * Updates or clears the candidate's actual answer on a specific question (HIS-06).
     * Never alters [HistoryTurnRecord.aiSuggestedAnswer].
     * When the answer changes or is cleared, invalidates any stale [SessionAiReview]
     * AND cancels/invalidates any in-flight AI review callback for this session (P2-1).
     */
    fun updateCandidateActualAnswer(
        sessionId: String,
        turnId: String,
        actualAnswer: String,
    ): Result<InterviewHistorySession> {
        val (result, handleToCancel) = synchronized(lock) {
            if (sessionId in settings.deletedSessionTombstones) {
                return Result.failure(IllegalStateException("该场次已删除"))
            }
            val existing = sessions.firstOrNull { it.id == sessionId }
                ?: return Result.failure(IllegalArgumentException("未找到对应场次"))
            val cleaned = HistoryLimits.sanitizeBody(actualAnswer)
            val now = nowProvider()
            var found = false
            var answerChanged = false
            val nextTurns = existing.turns.map { turn ->
                if (turn.id != turnId) {
                    turn
                } else {
                    found = true
                    val nextSource = if (cleaned.isBlank()) CandidateAnswerSource.NONE else CandidateAnswerSource.MANUAL_SUPPLEMENT
                    if (turn.candidateActualAnswer != cleaned || turn.candidateAnswerSource != nextSource) {
                        answerChanged = true
                    }
                    turn.copy(
                        candidateActualAnswer = cleaned,
                        candidateAnswerSource = nextSource,
                        candidateAnswerUpdatedAtEpochMs = now,
                    )
                }
            }
            if (!found) return Result.failure(IllegalArgumentException("未找到对应题目"))

            // P2-1: invalidate stale AI review and cancel any in-flight review when candidate answer changes.
            var cancelReview: SessionReviewRequestHandle? = null
            if (answerChanged && activeReviewSessionId == sessionId) {
                cancelReview = activeReviewHandle
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewTurnsDigest = emptyList()
                activeReviewGeneration++
            }

            val updated = existing.copy(
                turns = nextTurns,
                aiReview = if (answerChanged) null else existing.aiReview,
                updatedAtEpochMs = now,
            )
            if (answerChanged && activeReviewSessionId != null) {
                activeReviewHandle?.cancel()
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewTurnsDigest = emptyList()
                activeReviewGeneration++
            }
            val saved = store.saveSession(updated)
            if (saved.isFailure) {
                val err = saved.exceptionOrNull() ?: IllegalStateException("本人回答保存失败")
                publish(reviewingSessionId = activeReviewSessionId, lastError = err.message)
                return@synchronized Result.failure<InterviewHistorySession>(err) to cancelReview
            }
            upsertInMemory(updated)
            storeStateVersion++
            publish(reviewingSessionId = activeReviewSessionId, lastError = null)
            Result.success(updated) to cancelReview
        }
        runCatching { handleToCancel?.cancel() }
        return result
    }

    /**
     * User-initiated whole-session AI review (HIS-04 & HIS-06).
     * Cancels cleanly, validates answer-evidence snapshot, and never revives deleted sessions (HIS-10, P2-1).
     */
    fun triggerAiReview(
        sessionId: String,
        credentials: Credentials,
        runnerOverride: SessionReviewNetworkRunner? = null,
        onComplete: ((Result<SessionAiReview>) -> Unit)? = null,
    ): Boolean {
        val (sessionSnapshot, reviewGen, expectedDigest) = synchronized(lock) {
            if (sessionId in settings.deletedSessionTombstones) return false
            val target = sessions.firstOrNull { it.id == sessionId } ?: return false
            if (target.turns.isEmpty()) {
                publish(reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to "本场暂无可复盘的面试题目"))
                return false
            }
            if (selectedTextProvider(credentials) == null) {
                publish(reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to "请先在服务设置中配置并选择文本 AI 服务商和模型"))
                return false
            }
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            val nextGen = ++activeReviewGeneration
            val digest = turnsEvidenceDigest(target.turns)
            activeReviewSessionId = sessionId
            activeReviewTurnsDigest = digest
            publish(
                reviewingSessionId = sessionId,
                reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
            )
            Triple(target, nextGen, digest)
        }

        val effectiveRunner = runnerOverride ?: reviewRunner
        val handleResult = runCatching {
            if (effectiveRunner != null) {
                InterviewReviewAi.requestReview(
                    credentials = credentials,
                    session = sessionSnapshot,
                    runner = effectiveRunner,
                    nowProvider = nowProvider,
                ) { result ->
                    handleAiReviewResult(sessionId, reviewGen, expectedDigest, result, onComplete)
                }
            } else {
                InterviewReviewAi.requestReview(
                    credentials = credentials,
                    session = sessionSnapshot,
                    nowProvider = nowProvider,
                ) { result ->
                    handleAiReviewResult(sessionId, reviewGen, expectedDigest, result, onComplete)
                }
            }
        }

        handleResult.onSuccess { handle ->
            var shouldCancelImmediately = false
            synchronized(lock) {
                if (activeReviewGeneration == reviewGen && activeReviewSessionId == sessionId) {
                    activeReviewHandle = handle
                } else {
                    shouldCancelImmediately = true
                }
            }
            if (shouldCancelImmediately) {
                runCatching { handle.cancel() }
            }
            return true
        }.onFailure { error ->
            synchronized(lock) {
                if (activeReviewGeneration == reviewGen) {
                    activeReviewSessionId = null
                    activeReviewTurnsDigest = emptyList()
                    activeReviewHandle = null
                    publish(
                        reviewingSessionId = null,
                        reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to (error.message ?: "整场复盘请求启动失败")),
                    )
                }
            }
            onComplete?.invoke(Result.failure(error))
            return false
        }
        return false
    }

    private fun handleAiReviewResult(
        sessionId: String,
        expectedReviewGen: Long,
        expectedDigest: List<String>,
        result: Result<SessionAiReview>,
        onComplete: ((Result<SessionAiReview>) -> Unit)?,
    ) {
        synchronized(lock) {
            if (activeReviewGeneration != expectedReviewGen || activeReviewSessionId != sessionId) {
                return
            }
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewHandle = null

            // HIS-10 anti-revival: if session was deleted while AI review was in flight, discard completely.
            if (sessionId in settings.deletedSessionTombstones) {
                publish(reviewingSessionId = null)
                return
            }
            val current = sessions.firstOrNull { it.id == sessionId }
            if (current == null) {
                publish(reviewingSessionId = null)
                return
            }
            // P2-1: if candidate answers or turns changed while review was in flight, discard stale review.
            if (turnsEvidenceDigest(current.turns) != expectedDigest) {
                publish(reviewingSessionId = null)
                return
            }

            result.onSuccess { review ->
                val updated = current.copy(aiReview = review, updatedAtEpochMs = nowProvider())
                val saved = store.saveSession(updated)
                if (saved.isSuccess) {
                    upsertInMemory(updated)
                    storeStateVersion++
                    publish(
                        reviewingSessionId = null,
                        reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
                    )
                } else {
                    val err = saved.exceptionOrNull()?.message ?: "AI 复盘结果保存失败"
                    publish(
                        reviewingSessionId = null,
                        reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to err),
                    )
                }
            }.onFailure { error ->
                val msg = error.message?.takeIf(String::isNotBlank) ?: "整场 AI 复盘生成失败"
                publish(
                    reviewingSessionId = null,
                    reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to msg),
                )
            }
        }
        onComplete?.invoke(result)
    }

    fun cancelAiReview() {
        val handleToCancel = synchronized(lock) {
            val h = activeReviewHandle
            activeReviewGeneration++
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewHandle = null
            publish(reviewingSessionId = null)
            h
        }
        runCatching { handleToCancel?.cancel() }
    }

    /**
     * Permanently deletes one session across BOTH unified history store AND legacy mock store (P1-2),
     * persists a tombstone, cancels any in-flight review, and bumps generations so late callbacks
     * can NEVER revive it (HIS-10). Never silently reports success when file, legacy mock, or
     * tombstone persistence fails.
     */
    fun deleteSession(sessionId: String, exactMockId: String? = null): Boolean {
        val (deletedCleanly, reviewHandleToCancel) = synchronized(lock) {
            val targetSession = sessions.firstOrNull { it.id == sessionId }
            var handleToCancel: SessionReviewRequestHandle? = null
            if (activeReviewSessionId == sessionId) {
                handleToCancel = activeReviewHandle
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewTurnsDigest = emptyList()
                activeReviewGeneration++
            }
            if (settings.activeLiveSessionId == sessionId || pendingLiveSessionId == sessionId) {
                recordingGeneration++
                pendingLiveSessionId = null
            }
            if (targetSession?.kind == InterviewSessionKind.MOCK || sessionId.startsWith("mock-")) {
                recordingGeneration++
            }

            val nextTombstones = (settings.deletedSessionTombstones + sessionId)
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            val resolvedMockId = exactMockId?.takeIf(String::isNotBlank)
                ?: targetSession?.sourceMockSessionId?.takeIf(String::isNotBlank)
            settings = settings.copy(
                activeLiveSessionId = settings.activeLiveSessionId.takeUnless { it == sessionId },
                deletedSessionTombstones = nextTombstones,
                pendingLegacyMockDeletes = (settings.pendingLegacyMockDeletes + listOfNotNull(resolvedMockId))
                    .takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            )
            val tombstoneSaved = store.saveSettings(settings).isSuccess
            val fileRemoved = store.deleteSession(sessionId)
            val legacyMockRemoved = if (targetSession?.kind == InterviewSessionKind.MOCK ||
                sessionId.startsWith("mock-") ||
                resolvedMockId != null
            ) {
                deleteLegacyMockSession(resolvedMockId, sessionId)
            } else {
                true
            }
            if (legacyMockRemoved && resolvedMockId != null) {
                val cleared = settings.copy(pendingLegacyMockDeletes = settings.pendingLegacyMockDeletes - resolvedMockId)
                if (store.saveSettings(cleared).isSuccess) settings = cleared
            }

            sessions.removeAll { it.id == sessionId }
            storeStateVersion++

            val allOk = tombstoneSaved && fileRemoved && legacyMockRemoved
            val errorMsg = when {
                allOk -> null
                !fileRemoved && !legacyMockRemoved -> "删除历史文件与关联模拟记录失败，已在本次会话屏蔽该场次，请重试"
                !fileRemoved -> "删除本机历史文件失败，已在本次会话屏蔽该场次，请重试"
                !legacyMockRemoved -> "删除关联模拟面试记录失败，已屏蔽该场次，请重试"
                else -> "保存删除状态失败，已在本次会话屏蔽该场次，请检查存储后重试"
            }
            publish(
                reviewingSessionId = activeReviewSessionId,
                reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
                lastError = errorMsg,
            )
            allOk to handleToCancel
        }
        runCatching { reviewHandleToCancel?.cancel() }
        return deletedCleanly
    }

    /**
     * Enables or disables local history persistence with fail-closed semantics (HIS-10, P1-4):
     * - Disabling immediately halts all disk writes in memory, writes a fail-closed lockdown marker,
     *   and surfaces explicit failure if settings file persistence fails.
     * - Enabling requires checked settings persistence FIRST; on failure, stays OFF and reports error.
     */
    fun setRecordingEnabled(enabled: Boolean): Result<Unit> = synchronized(lock) {
        if (settings.recordingEnabled == enabled) {
            return Result.success(Unit)
        }
        if (enabled) {
            val candidate = settings.copy(recordingEnabled = true)
            val saved = store.saveSettings(candidate)
            if (saved.isFailure) {
                val err = saved.exceptionOrNull() ?: IllegalStateException("保存开启历史记录设置失败")
                publish(lastError = "无法保存历史记录设置，当前保持关闭状态：${err.message ?: "存储写入失败"}")
                return Result.failure(err)
            }
            val clearedLockdown = runCatching { writeLockdownRecordingOff(false) }.getOrDefault(false)
            if (!clearedLockdown) {
                val err = IllegalStateException("无法更新隐私保护标记，当前保持关闭记录状态")
                publish(lastError = err.message)
                return Result.failure(err)
            }
            recordingGeneration++
            settings = candidate
            publish(lastError = null)
            return Result.success(Unit)
        } else {
            // Fail-closed: immediately stop recording & invalidate in-flight tokens in memory.
            recordingGeneration++
            pendingLiveSessionId = null
            val candidate = settings.copy(recordingEnabled = false, activeLiveSessionId = null)
            settings = candidate
            val lockdownSaved = runCatching { writeLockdownRecordingOff(true) }.getOrDefault(false)
            val saved = store.saveSettings(candidate)
            return if (saved.isSuccess && lockdownSaved) {
                publish(lastError = null)
                Result.success(Unit)
            } else {
                val err = saved.exceptionOrNull()
                    ?: IllegalStateException("保存关闭记录隐私标记失败，本次会话已立即停用落盘，请重试")
                val msg = if (lockdownSaved) {
                    "历史设置文件写入失败（已启用重启防录制保护，本次会话已立即停止落盘）：${err.message ?: "存储写入失败"}"
                } else {
                    "关闭历史记录持久化失败，本次会话已立即停止落盘，请检查存储后重试：${err.message ?: "存储写入失败"}"
                }
                publish(lastError = msg)
                Result.failure(IllegalStateException(msg, err))
            }
        }
    }

    /**
     * Explicit opt-in switch for timestamped transcript timeline persistence with fail-closed semantics (HIS-03, P1-4).
     */
    fun setTranscriptTimelineAuthorized(authorized: Boolean): Result<Unit> = synchronized(lock) {
        if (settings.transcriptTimelineAuthorized == authorized) {
            return Result.success(Unit)
        }
        timelineGeneration++
        if (authorized) {
            if (!settings.recordingEnabled) {
                val err = IllegalStateException("请先开启本机历史记录，再授权保存转写时间线")
                publish(lastError = err.message)
                return Result.failure(err)
            }
            val candidate = settings.copy(transcriptTimelineAuthorized = true)
            val saved = store.saveSettings(candidate)
            if (saved.isFailure) {
                val err = saved.exceptionOrNull() ?: IllegalStateException("保存转写时间线授权失败")
                publish(lastError = "无法保存转写时间线授权，当前保持关闭：${err.message ?: "存储写入失败"}")
                return Result.failure(err)
            }
            val clearedLockdown = runCatching { writeLockdownTimelineOff(false) }.getOrDefault(false)
            if (!clearedLockdown) {
                val err = IllegalStateException("无法更新转写时间线隐私标记，当前保持关闭")
                publish(lastError = err.message)
                return Result.failure(err)
            }
            settings = candidate
            publish(lastError = null)
            return Result.success(Unit)
        } else {
            val candidate = settings.copy(transcriptTimelineAuthorized = false)
            settings = candidate
            val lockdownSaved = runCatching { writeLockdownTimelineOff(true) }.getOrDefault(false)
            val saved = store.saveSettings(candidate)
            return if (saved.isSuccess && lockdownSaved) {
                publish(lastError = null)
                Result.success(Unit)
            } else {
                val err = saved.exceptionOrNull()
                    ?: IllegalStateException("关闭转写时间线授权保存失败，本次会话已立即停止写入")
                val msg = if (lockdownSaved) {
                    "转写时间线设置文件写入失败（已启用重启防写入保护，本次会话已停止写入）：${err.message ?: "存储写入失败"}"
                } else {
                    "关闭转写时间线授权持久化失败，本次会话已立即停止写入，请重试：${err.message ?: "存储写入失败"}"
                }
                publish(lastError = msg)
                Result.failure(IllegalStateException(msg, err))
            }
        }
    }

    /**
     * Updates retention policy and immediately purges expired sessions across both unified and legacy mock stores.
     * Failed deletes are NEVER counted as purged and never silently reported as success (P1-2 & P2-3).
     */
    fun setRetentionPolicy(policy: HistoryRetentionPolicy): HistoryRetentionUpdateResult {
        val (result, handleToCancel) = synchronized(lock) {
            var cancelHandle: SessionReviewRequestHandle? = null
            val cutoff = policy.cutoffEpochMs(nowProvider())
            val tombstones = settings.deletedSessionTombstones.toMutableSet()
            var purged = 0
            var failedDeletes = 0
            var mockMutated = false

            if (cutoff != null) {
                val expired = sessions.filter { it.updatedAtEpochMs < cutoff }
                expired.forEach { old ->
                    if (activeReviewSessionId == old.id) {
                        cancelHandle = activeReviewHandle
                        activeReviewHandle = null
                        activeReviewSessionId = null
                        activeReviewTurnsDigest = emptyList()
                        activeReviewGeneration++
                    }
                    if (settings.activeLiveSessionId == old.id) {
                        recordingGeneration++
                    }
                    if (old.kind == InterviewSessionKind.MOCK) {
                        mockMutated = true
                    }
                    val fileRemoved = store.deleteSession(old.id)
                    val legacyRemoved = if (old.kind == InterviewSessionKind.MOCK) {
                        deleteLegacyMockSession(old.sourceMockSessionId.takeIf(String::isNotBlank), old.id)
                    } else {
                        true
                    }
                    // Fail-closed tombstone regardless of disk delete outcome so expired records cannot revive.
                    tombstones.add(old.id)
                    if (fileRemoved && legacyRemoved) {
                        purged++
                    } else {
                        failedDeletes++
                    }
                }
                if (expired.isNotEmpty()) {
                    sessions.removeAll { it.updatedAtEpochMs < cutoff }
                    storeStateVersion++
                }
            }
            if (mockMutated) {
                recordingGeneration++
            }

            val nextActiveId = settings.activeLiveSessionId?.takeIf { id -> sessions.any { it.id == id } }
            val nextSettings = settings.copy(
                retentionPolicy = policy,
                activeLiveSessionId = nextActiveId,
                deletedSessionTombstones = tombstones.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            )
            settings = nextSettings
            val saveResult = store.saveSettings(nextSettings)
            val settingsSaved = saveResult.isSuccess

            val errorMsg = buildList {
                if (failedDeletes > 0) add("有 $failedDeletes 场过期记录未能完全删除本机文件，已屏蔽")
                if (!settingsSaved) add("保留期限设置写入失败：${saveResult.exceptionOrNull()?.message ?: "存储错误"}")
            }.takeIf { it.isNotEmpty() }?.joinToString("；")

            publish(
                reviewingSessionId = activeReviewSessionId,
                lastError = errorMsg,
            )
            HistoryRetentionUpdateResult(
                policy = policy,
                purgedCount = purged,
                failedDeleteCount = failedDeletes,
                settingsSaved = settingsSaved,
                errorMessage = errorMsg,
            ) to cancelHandle
        }
        runCatching { handleToCancel?.cancel() }
        return result
    }

    fun search(query: String, kindFilter: InterviewSessionKind? = null): List<HistorySearchMatch> =
        synchronized(lock) {
            InterviewHistorySearch.search(sessions.toList(), query, kindFilter)
        }

    fun exportBackupJson(appVersion: String = BuildConfig.VERSION_NAME): String = synchronized(lock) {
        InterviewHistoryBackupCodec.exportBackupJson(sessions.toList(), appVersion, nowProvider())
    }

    fun previewBackupRestore(rawBytes: ByteArray): Result<HistoryBackupPreview> = synchronized(lock) {
        InterviewHistoryBackupCodec.previewRestore(rawBytes, sessions.toList())
            .map { preview -> preview.copy(baseStateVersion = storeStateVersion) }
    }

    /**
     * Commits a previously validated [HistoryBackupPreview] atomically and idempotently (HIS-09, P1-3).
     * Strictly verifies [HistoryBackupPreview.baseStateVersion] under lock so any session created,
     * edited, or deleted between preview and confirm rejects the stale preview instead of overwriting
     * fresh edits or resurrecting deleted sessions.
     */
    fun applyBackupRestore(preview: HistoryBackupPreview): Result<HistoryRestoreOutcome> = synchronized(lock) {
        if (preview.baseStateVersion != storeStateVersion) {
            val err = IllegalStateException("历史记录在预览后已发生变化，请重新选择备份文件并确认恢复")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        val sessionsToWrite = preview.mergedSessions.filter { it.id in preview.restoredSessionIds }
        if (sessionsToWrite.isEmpty()) {
            return Result.success(
                HistoryRestoreOutcome(
                    addedCount = 0,
                    mergedCount = 0,
                    unchangedCount = preview.unchangedCount,
                    totalSessions = sessions.size,
                ),
            )
        }

        // Persist tombstone cleanup FIRST if needed so restored sessions won't be wiped on restart.
        val previousSettings = settings
        val nextTombstones = settings.deletedSessionTombstones - preview.restoredSessionIds
        val tombstonesChanged = nextTombstones != settings.deletedSessionTombstones
        if (tombstonesChanged) {
            val updatedSettings = settings.copy(deletedSessionTombstones = nextTombstones)
            val savedSettings = store.saveSettings(updatedSettings)
            if (savedSettings.isFailure) {
                val err = savedSettings.exceptionOrNull() ?: IllegalStateException("保存恢复状态失败，原有数据未被修改")
                publish(lastError = err.message)
                return Result.failure(err)
            }
            settings = updatedSettings
        }

        val commitResult = store.commitMergedSessionsSafely(sessionsToWrite)
        if (commitResult.isFailure) {
            if (tombstonesChanged) {
                settings = previousSettings
                store.saveSettings(previousSettings)
            }
            val err = commitResult.exceptionOrNull() ?: IllegalStateException("恢复备份失败，原有数据未被修改")
            publish(lastError = err.message)
            return Result.failure(err)
        }

        // Apply ONLY the restored/merged sessions on top of current in-memory sessions.
        val currentById = sessions.associateBy { it.id }.toMutableMap()
        sessionsToWrite.forEach { currentById[it.id] = it }
        sessions = currentById.values.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
        storeStateVersion++
        publish(lastError = null)
        Result.success(
            HistoryRestoreOutcome(
                addedCount = preview.addedCount,
                mergedCount = preview.mergedCount,
                unchangedCount = preview.unchangedCount,
                totalSessions = sessions.size,
            ),
        )
    }

    fun clearNotices() = synchronized(lock) {
        publish(lastNotice = null, lastError = null)
    }

    private fun turnsEvidenceDigest(turns: List<HistoryTurnRecord>): List<String> =
        turns.map { "${it.id}\u0000${it.question}\u0000${it.timestampEpochMs}\u0000${it.candidateActualAnswer}\u0000${it.candidateAnswerSource}\u0000${it.aiSuggestedAnswer}" }

    private fun upsertInMemory(session: InterviewHistorySession) {
        sessions.removeAll { it.id == session.id }
        sessions.add(session)
        sessions.sortByDescending { it.updatedAtEpochMs }
        if (sessions.size > HistoryLimits.MAX_SESSIONS) {
            val overflow = sessions.drop(HistoryLimits.MAX_SESSIONS)
            overflow.forEach { store.deleteSession(it.id) }
            sessions = sessions.take(HistoryLimits.MAX_SESSIONS).toMutableList()
        }
    }

    private fun snapshotState(
        reviewingSessionId: String? = activeReviewSessionId,
        reviewErrors: Map<String, String> = emptyMap(),
        lastNotice: String? = null,
        lastError: String? = null,
    ): InterviewHistoryUiState = InterviewHistoryUiState(
        sessions = sessions.toList(),
        activeLiveSessionId = settings.activeLiveSessionId,
        recordingEnabled = settings.recordingEnabled,
        transcriptTimelineAuthorized = settings.transcriptTimelineAuthorized,
        retentionPolicy = settings.retentionPolicy,
        deletedSessionTombstones = settings.deletedSessionTombstones,
        stateVersion = storeStateVersion,
        reviewingSessionId = reviewingSessionId,
        reviewErrorBySessionId = reviewErrors,
        lastNotice = lastNotice,
        lastError = lastError,
    )

    private fun publish(
        reviewingSessionId: String? = activeReviewSessionId,
        reviewErrors: Map<String, String> = _state.value.reviewErrorBySessionId,
        lastNotice: String? = _state.value.lastNotice,
        lastError: String? = _state.value.lastError,
    ) {
        _state.value = snapshotState(
            reviewingSessionId = reviewingSessionId,
            reviewErrors = reviewErrors,
            lastNotice = lastNotice,
            lastError = lastError,
        )
    }

    companion object {
        private const val LOCKDOWN_PREFS = "history_privacy_lockdown_v1"
        private const val KEY_LOCKDOWN_RECORDING_OFF = "lockdown_recording_off"
        private const val KEY_LOCKDOWN_TIMELINE_OFF = "lockdown_timeline_off"

        fun mockSessionHistoryId(mockId: String): String {
            val clean = mockId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "default" }
            return "mock-$clean"
        }

        fun create(context: Context): InterviewHistoryController {
            val app = context.applicationContext
            val mockStore = MockInterviewSessionStore(app)
            val lockdownPrefs = app.getSharedPreferences(LOCKDOWN_PREFS, Context.MODE_PRIVATE)
            return InterviewHistoryController(
                store = InterviewHistoryStore(app),
                deleteLegacyMockSession = { exactMockId, historyId ->
                    mockStore.deleteByExactOrMappedId(exactMockId, historyId)
                },
                readLockdownRecordingOff = { lockdownPrefs.getBoolean(KEY_LOCKDOWN_RECORDING_OFF, false) },
                writeLockdownRecordingOff = { off ->
                    runCatching { lockdownPrefs.edit().putBoolean(KEY_LOCKDOWN_RECORDING_OFF, off).commit() }.getOrDefault(false)
                },
                readLockdownTimelineOff = { lockdownPrefs.getBoolean(KEY_LOCKDOWN_TIMELINE_OFF, false) },
                writeLockdownTimelineOff = { off ->
                    runCatching { lockdownPrefs.edit().putBoolean(KEY_LOCKDOWN_TIMELINE_OFF, off).commit() }.getOrDefault(false)
                },
            )
        }

        private fun Set<String>.takeLastSet(limit: Int): Set<String> =
            if (size <= limit) toSet() else toList().takeLast(limit).toSet()
    }
}
