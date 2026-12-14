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
    val reviewingSessionId: String? = null,
    val reviewErrorBySessionId: Map<String, String> = emptyMap(),
    val lastNotice: String? = null,
    val lastError: String? = null,
) {
    val activeLiveSession: InterviewHistorySession?
        get() = activeLiveSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
}

/**
 * Thread-safe coordinator for HIS-01..HIS-10:
 * - Per-session atomic persistence across app restarts (HIS-01)
 * - Editable company / position / round metadata (HIS-02)
 * - Explicit opt-in authorization for timestamped, source-attributed transcript timeline (HIS-03)
 * - User-triggered whole-session AI review with strict evidence guardrails (HIS-04, HIS-06)
 * - Candidate actual answer manual supplement separate from AI suggestion (HIS-05, HIS-06)
 * - Full-text search & SAF export helpers (HIS-07, HIS-08)
 * - Cross-device backup & idempotent failure-safe restore (HIS-09)
 * - Confirmed single-session delete, retention cleanup, disable recording, and async anti-revival (HIS-10)
 */
internal class InterviewHistoryController(
    private val store: InterviewHistoryStore,
    private val nowProvider: () -> Long = System::currentTimeMillis,
    private val reviewRunner: SessionReviewNetworkRunner? = null,
) {
    private val lock = Any()
    private var settings: HistorySettings
    private var sessions: MutableList<InterviewHistorySession>
    private var recordingGeneration: Long = 1L
    private var pendingLiveSessionId: String? = null
    private var activeReviewGeneration: Long = 0L
    private var activeReviewSessionId: String? = null
    private var activeReviewHandle: SessionReviewRequestHandle? = null

    private val _state: MutableStateFlow<InterviewHistoryUiState>
    val state: StateFlow<InterviewHistoryUiState> get() = _state.asStateFlow()

    init {
        val loadedSettings = store.loadSettings()
        val loadedSessions = store.loadAllSessions().toMutableList()
        val tombstones = loadedSettings.deletedSessionTombstones.toMutableSet()
        var settingsChanged = false

        // Remove any lingering files for tombstoned sessions so deleted items can never reappear.
        val iter = loadedSessions.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (s.id in tombstones) {
                store.deleteSession(s.id)
                iter.remove()
            }
        }

        // Apply configured retention policy on startup (HIS-10).
        val cutoff = loadedSettings.retentionPolicy.cutoffEpochMs(nowProvider())
        if (cutoff != null) {
            val expired = loadedSessions.filter { it.updatedAtEpochMs < cutoff }
            if (expired.isNotEmpty()) {
                expired.forEach { old ->
                    store.deleteSession(old.id)
                    tombstones.add(old.id)
                }
                loadedSessions.removeAll { it.updatedAtEpochMs < cutoff }
                settingsChanged = true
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
        )
        sessions = loadedSessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
        if (settingsChanged) {
            store.saveSettings(settings)
        }

        _state = MutableStateFlow(snapshotState())
    }

    fun isRecordingEnabled(): Boolean = synchronized(lock) { settings.recordingEnabled }

    fun isTranscriptTimelineAuthorized(): Boolean = synchronized(lock) { settings.transcriptTimelineAuthorized }

    fun activeLiveSession(): InterviewHistorySession? = synchronized(lock) {
        val id = settings.activeLiveSessionId ?: return null
        sessions.firstOrNull { it.id == id }
    }

    fun sessionById(sessionId: String): InterviewHistorySession? = synchronized(lock) {
        sessions.firstOrNull { it.id == sessionId }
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
        HistoryWriteToken(sessionId = targetId, recordingGeneration = recordingGeneration)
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
            settings = settings.copy(activeLiveSessionId = id)
            store.saveSettings(settings)
            publish()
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
        val effectiveToken = token ?: captureLiveWriteToken() ?: return false
        if (effectiveToken.recordingGeneration != recordingGeneration) return false
        if (effectiveToken.sessionId in settings.deletedSessionTombstones) return false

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
                turns = listOf(turn),
            )
        } else {
            val nextTurns = (existing.turns.filterNot { it.id == turn.id } + turn)
                .takeLast(HistoryLimits.MAX_TURNS_PER_SESSION)
            existing.copy(
                language = language.ifBlank { existing.language },
                updatedAtEpochMs = now,
                resumeName = existing.resumeName.ifBlank { HistoryLimits.sanitizeMeta(resumeName) },
                jdExcerpt = existing.jdExcerpt.ifBlank { HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH) },
                turns = nextTurns,
            )
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            publish(lastError = saveResult.exceptionOrNull()?.message ?: "面试记录落盘失败")
            return false
        }
        upsertInMemory(updated)
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id) {
            settings = settings.copy(activeLiveSessionId = updated.id)
            store.saveSettings(settings)
        }
        publish()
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
        val effectiveToken = token ?: captureLiveWriteToken() ?: return false
        if (effectiveToken.recordingGeneration != recordingGeneration) return false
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
            )
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            publish(lastError = saveResult.exceptionOrNull()?.message ?: "转写时间线保存失败")
            return false
        }
        upsertInMemory(updated)
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id) {
            settings = settings.copy(activeLiveSessionId = updated.id)
            store.saveSettings(settings)
        }
        publish()
        true
    }

    /**
     * Mirrors a Mock Interview session into the unified history store (respecting recording toggle & tombstones).
     */
    fun syncMockSession(mockSession: MockInterviewSession): Boolean = synchronized(lock) {
        if (!settings.recordingEnabled) return false
        if (mockSession.questions.isEmpty()) return false
        val historyId = mockSessionHistoryId(mockSession.id)
        if (historyId in settings.deletedSessionTombstones) return false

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
            val effectiveActual = userAnswer.ifBlank { existingTurn?.candidateActualAnswer.orEmpty() }
            val effectiveSource = when {
                userAnswer.isNotBlank() -> CandidateAnswerSource.MOCK_USER_ANSWER
                existingTurn?.hasCandidateAnswerEvidence == true -> existingTurn.candidateAnswerSource
                else -> CandidateAnswerSource.NONE
            }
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

        val mappedReview = existing?.aiReview ?: mockSession.report?.let { report ->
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
            turns = mappedTurns,
            transcriptTimeline = existing?.transcriptTimeline.orEmpty(),
            aiReview = mappedReview,
        )

        if (existing == updated) return true
        val saved = store.saveSession(updated)
        if (saved.isFailure) return false
        upsertInMemory(updated)
        publish()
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
        publish()
        Result.success(updated)
    }

    /**
     * Updates or clears the candidate's actual answer on a specific question (HIS-06).
     * Never alters [HistoryTurnRecord.aiSuggestedAnswer].
     */
    fun updateCandidateActualAnswer(
        sessionId: String,
        turnId: String,
        actualAnswer: String,
    ): Result<InterviewHistorySession> = synchronized(lock) {
        if (sessionId in settings.deletedSessionTombstones) {
            return Result.failure(IllegalStateException("该场次已删除"))
        }
        val existing = sessions.firstOrNull { it.id == sessionId }
            ?: return Result.failure(IllegalArgumentException("未找到对应场次"))
        val cleaned = HistoryLimits.sanitizeBody(actualAnswer)
        val now = nowProvider()
        var found = false
        val nextTurns = existing.turns.map { turn ->
            if (turn.id != turnId) {
                turn
            } else {
                found = true
                turn.copy(
                    candidateActualAnswer = cleaned,
                    candidateAnswerSource = if (cleaned.isBlank()) CandidateAnswerSource.NONE else CandidateAnswerSource.MANUAL_SUPPLEMENT,
                    candidateAnswerUpdatedAtEpochMs = if (cleaned.isBlank()) null else now,
                )
            }
        }
        if (!found) return Result.failure(IllegalArgumentException("未找到对应题目"))

        val updated = existing.copy(turns = nextTurns, updatedAtEpochMs = now)
        val saved = store.saveSession(updated)
        if (saved.isFailure) {
            val err = saved.exceptionOrNull() ?: IllegalStateException("本人回答保存失败")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        upsertInMemory(updated)
        publish()
        Result.success(updated)
    }

    /**
     * User-initiated whole-session AI review (HIS-04 & HIS-06).
     * Cancels cleanly and never revives deleted sessions if callbacks arrive late (HIS-10).
     */
    fun triggerAiReview(
        sessionId: String,
        credentials: Credentials,
        runnerOverride: SessionReviewNetworkRunner? = null,
        onComplete: ((Result<SessionAiReview>) -> Unit)? = null,
    ): Boolean {
        val (sessionSnapshot, reviewGen) = synchronized(lock) {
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
            activeReviewSessionId = sessionId
            publish(
                reviewingSessionId = sessionId,
                reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
            )
            target to nextGen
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
                    handleAiReviewResult(sessionId, reviewGen, result, onComplete)
                }
            } else {
                InterviewReviewAi.requestReview(
                    credentials = credentials,
                    session = sessionSnapshot,
                    nowProvider = nowProvider,
                ) { result ->
                    handleAiReviewResult(sessionId, reviewGen, result, onComplete)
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
        result: Result<SessionAiReview>,
        onComplete: ((Result<SessionAiReview>) -> Unit)?,
    ) {
        synchronized(lock) {
            if (activeReviewGeneration != expectedReviewGen || activeReviewSessionId != sessionId) {
                return
            }
            activeReviewSessionId = null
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

            result.onSuccess { review ->
                val updated = current.copy(aiReview = review, updatedAtEpochMs = nowProvider())
                val saved = store.saveSession(updated)
                if (saved.isSuccess) {
                    upsertInMemory(updated)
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
            activeReviewHandle = null
            publish(reviewingSessionId = null)
            h
        }
        runCatching { handleToCancel?.cancel() }
    }

    /**
     * Permanently deletes one session, writes a tombstone, cancels any in-flight review,
     * and bumps [recordingGeneration] so late callbacks can NEVER revive it (HIS-10).
     */
    fun deleteSession(sessionId: String): Boolean {
        val (deleted, reviewHandleToCancel) = synchronized(lock) {
            var handleToCancel: SessionReviewRequestHandle? = null
            if (activeReviewSessionId == sessionId) {
                handleToCancel = activeReviewHandle
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewGeneration++
            }
            if (settings.activeLiveSessionId == sessionId || pendingLiveSessionId == sessionId) {
                recordingGeneration++
                pendingLiveSessionId = null
            }

            val nextTombstones = (settings.deletedSessionTombstones + sessionId)
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            settings = settings.copy(
                activeLiveSessionId = settings.activeLiveSessionId.takeUnless { it == sessionId },
                deletedSessionTombstones = nextTombstones,
            )
            store.saveSettings(settings)

            val fileRemoved = store.deleteSession(sessionId)
            sessions.removeAll { it.id == sessionId }
            publish(
                reviewingSessionId = activeReviewSessionId,
                reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
                lastError = if (fileRemoved) null else "部分历史文件删除失败，已停用并屏蔽该场次",
            )
            fileRemoved to handleToCancel
        }
        runCatching { reviewHandleToCancel?.cancel() }
        return deleted
    }

    /**
     * Enables or disables local history persistence (HIS-10).
     * Turning OFF immediately stops future disk writes and invalidates in-flight live write tokens.
     */
    fun setRecordingEnabled(enabled: Boolean) = synchronized(lock) {
        if (settings.recordingEnabled == enabled) return
        recordingGeneration++
        if (!enabled) {
            pendingLiveSessionId = null
        }
        settings = settings.copy(
            recordingEnabled = enabled,
            activeLiveSessionId = if (enabled) settings.activeLiveSessionId else null,
        )
        store.saveSettings(settings)
        publish()
    }

    /**
     * Explicit opt-in switch for timestamped transcript timeline persistence (HIS-03).
     */
    fun setTranscriptTimelineAuthorized(authorized: Boolean) = synchronized(lock) {
        if (settings.transcriptTimelineAuthorized == authorized) return
        settings = settings.copy(transcriptTimelineAuthorized = authorized)
        store.saveSettings(settings)
        publish()
    }

    /**
     * Updates retention policy and immediately purges expired sessions with tombstones (HIS-10).
     * Returns the count of purged sessions.
     */
    fun setRetentionPolicy(policy: HistoryRetentionPolicy): Int {
        val (purgedCount, handleToCancel) = synchronized(lock) {
            var cancelHandle: SessionReviewRequestHandle? = null
            val cutoff = policy.cutoffEpochMs(nowProvider())
            val tombstones = settings.deletedSessionTombstones.toMutableSet()
            var purged = 0
            if (cutoff != null) {
                val expired = sessions.filter { it.updatedAtEpochMs < cutoff }
                expired.forEach { old ->
                    if (activeReviewSessionId == old.id) {
                        cancelHandle = activeReviewHandle
                        activeReviewHandle = null
                        activeReviewSessionId = null
                        activeReviewGeneration++
                    }
                    if (settings.activeLiveSessionId == old.id) {
                        recordingGeneration++
                    }
                    store.deleteSession(old.id)
                    tombstones.add(old.id)
                    purged++
                }
                if (expired.isNotEmpty()) {
                    sessions.removeAll { it.updatedAtEpochMs < cutoff }
                }
            }
            val nextActiveId = settings.activeLiveSessionId?.takeIf { id -> sessions.any { it.id == id } }
            settings = settings.copy(
                retentionPolicy = policy,
                activeLiveSessionId = nextActiveId,
                deletedSessionTombstones = tombstones.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            )
            store.saveSettings(settings)
            publish(reviewingSessionId = activeReviewSessionId)
            purged to cancelHandle
        }
        runCatching { handleToCancel?.cancel() }
        return purgedCount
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
    }

    /**
     * Commits a previously validated [HistoryBackupPreview] atomically and idempotently (HIS-09).
     * On any storage failure, pre-existing session files and in-memory state remain completely intact.
     */
    fun applyBackupRestore(preview: HistoryBackupPreview): Result<HistoryRestoreOutcome> = synchronized(lock) {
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
        val commitResult = store.commitMergedSessionsSafely(sessionsToWrite)
        if (commitResult.isFailure) {
            val err = commitResult.exceptionOrNull() ?: IllegalStateException("恢复备份失败，原有数据未被修改")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        // Only clear tombstones for IDs explicitly restored by user action.
        val nextTombstones = settings.deletedSessionTombstones - preview.restoredSessionIds
        if (nextTombstones != settings.deletedSessionTombstones) {
            settings = settings.copy(deletedSessionTombstones = nextTombstones)
            store.saveSettings(settings)
        }
        sessions = preview.mergedSessions.toMutableList()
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
        fun mockSessionHistoryId(mockId: String): String {
            val clean = mockId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "default" }
            return "mock-$clean"
        }

        fun create(context: Context): InterviewHistoryController =
            InterviewHistoryController(InterviewHistoryStore(context.applicationContext))

        private fun Set<String>.takeLastSet(limit: Int): Set<String> =
            if (size <= limit) toSet() else toList().takeLast(limit).toSet()
    }
}
