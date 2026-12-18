package com.interviewassistant.android

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class InterviewHistoryUiState(
    val sessions: List<InterviewHistorySession> = emptyList(),
    val activeLiveSessionId: String? = null,
    val recordingEnabled: Boolean = true,
    val transcriptTimelineAuthorized: Boolean = false,
    val retentionPolicy: HistoryRetentionPolicy = HistoryRetentionPolicy.FOREVER,
    val deletedSessionTombstones: Set<String> = emptySet(),
    val liveSessionEpoch: Long = 0L,
    val stateVersion: Long = 1L,
    val restoreRecoveryPending: Boolean = false,
    val historyLoadFailed: Boolean = false,
    val historyLoadError: String? = null,
    val pendingCleanupCount: Int = 0,
    val hasPendingPrivacySettingsSync: Boolean = false,
    val hasPendingActiveSessionSync: Boolean = false,
    val reviewingSessionId: String? = null,
    val reviewErrorBySessionId: Map<String, String> = emptyMap(),
    val lastNotice: String? = null,
    val lastError: String? = null,
) {
    val activeLiveSession: InterviewHistorySession?
        get() = activeLiveSessionId?.let { id -> sessions.firstOrNull { it.id == id } }

    val hasPendingCleanup: Boolean
        get() = pendingCleanupCount > 0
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
    private val readPendingCleanup: () -> PendingHistoryCleanupState = { PendingHistoryCleanupState() },
    private val writePendingCleanup: (PendingHistoryCleanupState) -> Boolean = { true },
    private val readActiveLivePointerFallback: () -> String? = { null },
    private val writeActiveLivePointerFallback: (String?) -> Boolean = { true },
) {
    private val lock = Any()
    private var settings: HistorySettings
    private var pendingCleanup: PendingHistoryCleanupState
    private var restoreRecoveryPending: Boolean = false
    private var historyLoadFailed: Boolean = false
    private var historyLoadErrorMessage: String? = null
    private var settingsCorruptedOnLoad: Boolean = false
    private var recordingOffPersistPending: Boolean = false
    private var timelineOffPersistPending: Boolean = false
    private var activeLivePointerPersistPending: Boolean = false
    private var sessions: MutableList<InterviewHistorySession>
    private var storeStateVersion: Long = 1L
    private var recordingGeneration: Long = 1L
    private var timelineGeneration: Long = 1L
    private var liveSessionEpoch: Long = 0L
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
        // P1-1: Recover/finalize any interrupted restore journal (sessions + settings + pendingCleanup)
        // BEFORE reading settings_v1.json and PendingHistoryCleanupState so startup never acts on stale state.
        val recovery = store.recoverInterruptedRestoreResult(writeCleanup = writePendingCleanup)
        restoreRecoveryPending = !recovery.isClean

        val initialPendingCleanup = runCatching { readPendingCleanup() }.getOrDefault(PendingHistoryCleanupState())
        val loadResult = store.loadSettingsResult(
            lockdownRecordingOff = lockdownRecording,
            lockdownTimelineOff = lockdownTimeline,
        )
        settingsCorruptedOnLoad = loadResult.corrupted
        val loadedSettings = loadResult.settings

        val sessionsLoad = if (restoreRecoveryPending) {
            HistorySessionsLoadResult()
        } else {
            store.loadAllSessionsResult()
        }
        historyLoadFailed = !restoreRecoveryPending && sessionsLoad.failed
        historyLoadErrorMessage = if (historyLoadFailed) {
            sessionsLoad.errorMessage ?: "历史会话读取失败；已保留原始文件且未当作空场，请重试加载。"
        } else {
            null
        }
        val loadedSessions = if (restoreRecoveryPending) {
            mutableListOf()
        } else {
            sessionsLoad.sessions.toMutableList()
        }
        val startupErrors = mutableListOf<String>()
        loadResult.errorMessage?.let(startupErrors::add)
        if (historyLoadFailed) {
            historyLoadErrorMessage?.let(startupErrors::add)
        }
        if (restoreRecoveryPending || historyLoadFailed) {
            if (restoreRecoveryPending) {
                startupErrors.add(recovery.errorMessage ?: "备份恢复回滚尚未完成，历史已暂时隐藏，请检查存储后重试")
            }
            // P2-6: While an interrupted restore recovery OR initial history load failure is pending,
            // perform ZERO destructive cleanup/settings-pointer side effects: do NOT delete session files
            // or legacy mock entries, do NOT write settings_v1.json, and do NOT mutate pending cleanup state.
            // Valid sessions that could still be read stay available (never treat failed load as an empty session).
            settings = loadedSettings
            pendingCleanup = initialPendingCleanup
            sessions = if (restoreRecoveryPending) mutableListOf() else loadedSessions
            _state = MutableStateFlow(
                snapshotState(
                    lastError = startupErrors.takeIf { it.isNotEmpty() }?.joinToString("；"),
                ),
            )
        } else {
            // Apply durable pending cleanup intent FIRST (P1-2) so failed delete/retention+settings never resurrect records.
        val effectiveRetentionPolicy = initialPendingCleanup.pendingRetentionPolicy ?: loadedSettings.retentionPolicy
        val effectiveNow = maxOf(nowProvider(), initialPendingCleanup.pendingRetentionAppliedAtEpochMs ?: 0L)
        val tombstones = (loadedSettings.deletedSessionTombstones + initialPendingCleanup.pendingDeleteSessionIds).toMutableSet()
        val remainingPendingDeleteIds = LinkedHashSet<String>()
        val remainingPendingMockMap = LinkedHashMap<String, String>()
        val remainingLegacyDeletes = LinkedHashSet<String>()
        var settingsChanged = effectiveRetentionPolicy != loadedSettings.retentionPolicy ||
            tombstones != loadedSettings.deletedSessionTombstones
        var failedCleanupCount = 0

        // 1. Prioritize explicitly pending single/retention deletes persisted in independent cleanup intent.
        val sessionsById = loadedSessions.associateBy { it.id }
        for (pendingId in initialPendingCleanup.pendingDeleteSessionIds) {
            val existingSession = sessionsById[pendingId]
            val exactMockId = initialPendingCleanup.pendingDeleteExactMockIds[pendingId]
                ?: existingSession?.sourceMockSessionId?.takeIf(String::isNotBlank)
            val fileRemoved = if (restoreRecoveryPending) false else store.deleteSession(pendingId)
            val isMock = existingSession?.kind == InterviewSessionKind.MOCK ||
                pendingId.startsWith("mock-") ||
                exactMockId != null
            val legacyRemoved = if (isMock) deleteLegacyMockSession(exactMockId, pendingId) else true
            if (!fileRemoved || !legacyRemoved) {
                remainingPendingDeleteIds.add(pendingId)
                if (exactMockId != null) remainingPendingMockMap[pendingId] = exactMockId
                if (!legacyRemoved && exactMockId != null) remainingLegacyDeletes.add(exactMockId)
                failedCleanupCount++
            }
            tombstones.add(pendingId)
        }

        // 2. Retry any legacy mock deletes stored in settings.pendingLegacyMockDeletes.
        for (exactId in loadedSettings.pendingLegacyMockDeletes) {
            if (!deleteLegacyMockSession(exactId, mockSessionHistoryId(exactId))) {
                remainingLegacyDeletes.add(exactId)
                val histId = mockSessionHistoryId(exactId)
                remainingPendingDeleteIds.add(histId)
                remainingPendingMockMap[histId] = exactId
            }
        }
        if (remainingLegacyDeletes != loadedSettings.pendingLegacyMockDeletes) settingsChanged = true

        // 3. Remove/hide any lingering files or legacy mock entries for tombstoned sessions.
        val iter = loadedSessions.iterator()
        while (iter.hasNext()) {
            val s = iter.next()
            if (s.id in tombstones) {
                val fileRemoved = if (restoreRecoveryPending) false else store.deleteSession(s.id)
                val exactMockId = s.sourceMockSessionId.takeIf(String::isNotBlank)
                    ?: initialPendingCleanup.pendingDeleteExactMockIds[s.id]
                val legacyRemoved = if (s.kind == InterviewSessionKind.MOCK) {
                    deleteLegacyMockSession(exactMockId, s.id)
                } else {
                    true
                }
                if (!fileRemoved || !legacyRemoved) {
                    remainingPendingDeleteIds.add(s.id)
                    if (exactMockId != null) remainingPendingMockMap[s.id] = exactMockId
                    if (!legacyRemoved && exactMockId != null) remainingLegacyDeletes.add(exactMockId)
                    failedCleanupCount++
                }
                iter.remove()
            }
        }

        // 4. Apply effective retention policy on startup (HIS-10, P1-2) — hiding expired records even on delete failure.
        val cutoff = effectiveRetentionPolicy.cutoffEpochMs(effectiveNow)
        if (cutoff != null && !restoreRecoveryPending) {
            val expired = loadedSessions.filter { it.updatedAtEpochMs < cutoff }
            if (expired.isNotEmpty()) {
                expired.forEach { old ->
                    val fileRemoved = store.deleteSession(old.id)
                    val exactMockId = old.sourceMockSessionId.takeIf(String::isNotBlank)
                    val legacyRemoved = if (old.kind == InterviewSessionKind.MOCK) {
                        deleteLegacyMockSession(exactMockId, old.id)
                    } else {
                        true
                    }
                    tombstones.add(old.id)
                    if (!fileRemoved || !legacyRemoved) {
                        remainingPendingDeleteIds.add(old.id)
                        if (exactMockId != null) remainingPendingMockMap[old.id] = exactMockId
                        if (!legacyRemoved && exactMockId != null) remainingLegacyDeletes.add(exactMockId)
                        failedCleanupCount++
                    }
                }
                loadedSessions.removeAll { it.updatedAtEpochMs < cutoff }
                settingsChanged = true
            }
        }

        if (failedCleanupCount > 0 || remainingLegacyDeletes.isNotEmpty()) {
            val totalRemaining = maxOf(remainingPendingDeleteIds.size, remainingLegacyDeletes.size)
            startupErrors.add("启动清理时有 $totalRemaining 条待清理的历史或关联模拟记录尚未完全清除，已隐藏残留，请重试清理")
        }

        val fallbackActivePointer = runCatching { readActiveLivePointerFallback() }.getOrNull()
        val candidateActiveId = when {
            restoreRecoveryPending -> loadedSettings.activeLiveSessionId
            fallbackActivePointer == ACTIVE_LIVE_POINTER_NONE -> null
            !fallbackActivePointer.isNullOrBlank() -> fallbackActivePointer
            else -> loadedSettings.activeLiveSessionId
        }
        val existingCandidateSession = candidateActiveId
            ?.takeIf { id -> id !in tombstones }
            ?.let { id ->
                loadedSessions.firstOrNull {
                    it.id == id && it.kind == InterviewSessionKind.LIVE && it.endedAtEpochMs == null
                }
            }
        // If settings_v1.json failed to update activeLiveSessionId after a newer LIVE session was written,
        // NEVER re-attach back to an older LIVE session on restart (including same-millisecond creation via monotonic startedAtEpochMs / updatedAtEpochMs)!
        val newerLiveOnDisk = if (!restoreRecoveryPending && fallbackActivePointer == null && existingCandidateSession != null) {
            loadedSessions
                .filter {
                    it.kind == InterviewSessionKind.LIVE &&
                        it.endedAtEpochMs == null &&
                        it.id !in tombstones &&
                        it.id != existingCandidateSession.id &&
                        (
                            it.startedAtEpochMs > existingCandidateSession.startedAtEpochMs ||
                                (it.startedAtEpochMs == existingCandidateSession.startedAtEpochMs &&
                                    it.updatedAtEpochMs > existingCandidateSession.updatedAtEpochMs)
                            )
                }
                .maxWithOrNull(compareBy<InterviewHistorySession> { it.startedAtEpochMs }.thenBy { it.updatedAtEpochMs })
        } else {
            null
        }
        val validActiveId = if (restoreRecoveryPending) {
            loadedSettings.activeLiveSessionId
        } else {
            newerLiveOnDisk?.id ?: existingCandidateSession?.id
        }
        if (validActiveId != loadedSettings.activeLiveSessionId || fallbackActivePointer != null) {
            settingsChanged = true
        }

        settings = loadedSettings.copy(
            retentionPolicy = effectiveRetentionPolicy,
            activeLiveSessionId = validActiveId,
            deletedSessionTombstones = tombstones.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingLegacyMockDeletes = remainingLegacyDeletes.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
        )
        sessions = loadedSessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()

        // Never silently overwrite a corrupted settings file on startup; preserve evidence & keep fail-closed.
        var settingsSyncOk = true
        if (settingsChanged && !loadResult.corrupted) {
            val saved = store.saveSettings(settings)
            if (saved.isFailure) {
                settingsSyncOk = false
                if (validActiveId != loadedSettings.activeLiveSessionId || fallbackActivePointer != null) {
                    activeLivePointerPersistPending = true
                }
                startupErrors.add(saved.exceptionOrNull()?.message ?: "启动同步历史设置失败")
            } else if (fallbackActivePointer != null) {
                runCatching { writeActiveLivePointerFallback(null) }
            }
        } else if (loadResult.corrupted && initialPendingCleanup.pendingRetentionPolicy != null) {
            settingsSyncOk = false
        }

        val keepPendingRetention = initialPendingCleanup.pendingRetentionPolicy != null &&
            (!settingsSyncOk || restoreRecoveryPending)
        pendingCleanup = PendingHistoryCleanupState(
            pendingDeleteSessionIds = remainingPendingDeleteIds.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingDeleteExactMockIds = remainingPendingMockMap,
            pendingRetentionPolicy = if (keepPendingRetention) initialPendingCleanup.pendingRetentionPolicy else null,
            pendingRetentionAppliedAtEpochMs = if (keepPendingRetention) initialPendingCleanup.pendingRetentionAppliedAtEpochMs else null,
        )
        if (pendingCleanup != initialPendingCleanup) {
            runCatching { writePendingCleanup(pendingCleanup) }
        }

        _state = MutableStateFlow(
            snapshotState(
                lastError = startupErrors.takeIf { it.isNotEmpty() }?.joinToString("；"),
            ),
        )
        }
    }

    private fun isRestoreBlockedLocked(): Boolean =
        restoreRecoveryPending || store.hasInterruptedRestore()

    private fun isWriteBlockedLocked(): Boolean =
        isRestoreBlockedLocked() || historyLoadFailed

    private fun writeBlockedMessageLocked(defaultRestoreMessage: String): String =
        if (historyLoadFailed) {
            historyLoadErrorMessage ?: "历史会话尚未成功加载，已保留原数据，请先在历史页重试加载。"
        } else {
            defaultRestoreMessage
        }

    fun isRecordingEnabled(): Boolean = synchronized(lock) { settings.recordingEnabled }

    fun isTranscriptTimelineAuthorized(): Boolean = synchronized(lock) { settings.transcriptTimelineAuthorized }

    fun captureTranscriptWriteToken(): HistoryWriteToken? = synchronized(lock) {
        if (isWriteBlockedLocked()) return null
        if (!settings.recordingEnabled || !settings.transcriptTimelineAuthorized) return null
        val targetId = settings.activeLiveSessionId ?: pendingLiveSessionId
            ?: "sess-${UUID.randomUUID()}".also { pendingLiveSessionId = it }
        HistoryWriteToken(targetId, recordingGeneration, timelineGeneration)
    }

    fun activeLiveSession(): InterviewHistorySession? = synchronized(lock) {
        val id = settings.activeLiveSessionId ?: return null
        sessions.firstOrNull { it.id == id && it.endedAtEpochMs == null }
    }

    fun sessionById(sessionId: String): InterviewHistorySession? = synchronized(lock) {
        sessions.firstOrNull { it.id == sessionId }
    }

    fun isMockSessionTombstoned(mockSessionId: String): Boolean = synchronized(lock) {
        val historyId = mockSessionHistoryId(mockSessionId)
        historyId in settings.deletedSessionTombstones || historyId in pendingCleanup.pendingDeleteSessionIds
    }

    /**
     * Captures a generation-bound write token before an async live operation starts.
     * Returns null when recording is OFF or interrupted restore recovery is pending.
     */
    fun captureLiveWriteToken(): HistoryWriteToken? = synchronized(lock) {
        if (isWriteBlockedLocked()) return null
        if (!settings.recordingEnabled) return null
        val targetId = settings.activeLiveSessionId
            ?: pendingLiveSessionId?.takeIf { it !in settings.deletedSessionTombstones }
            ?: "sess-${UUID.randomUUID()}".also { pendingLiveSessionId = it }
        HistoryWriteToken(sessionId = targetId, recordingGeneration = recordingGeneration, timelineGeneration = timelineGeneration)
    }

    fun currentLiveSessionEpoch(): Long = synchronized(lock) { liveSessionEpoch }

    /**
     * Atomically verifies that [sessionId] has NOT been deleted or switched away from, and invokes
     * the non-blocking [enqueueRequest] callback under the same [lock] as [deleteSession] and
     * [startNewLiveSession] / [startNewLiveSessionDetailed].
     *
     * Because [enqueueRequest] only enqueues an async network [Call] (never blocking on network I/O),
     * this provides a true shared serialization boundary between final permission check + request enqueue
     * and session deletion/switching without locking network waits.
     */
    fun <T> runIfLiveSessionNotDeletedOrSwitched(
        sessionId: String?,
        expectedSessionEpoch: Long? = null,
        enqueueRequest: () -> T,
    ): T? = synchronized(lock) {
        if (expectedSessionEpoch != null && expectedSessionEpoch != liveSessionEpoch) {
            return null
        }
        if (sessionId != null) {
            if (sessionId in settings.deletedSessionTombstones ||
                sessionId in pendingCleanup.pendingDeleteSessionIds
            ) {
                return null
            }
            val active = settings.activeLiveSessionId
            if (active != null && active != sessionId) {
                return null
            }
            val pending = pendingLiveSessionId
            if (active == null && pending != null && pending != sessionId) {
                return null
            }
        }
        enqueueRequest()
    }

    /**
     * Checks whether a previously captured live write token is still permitted by privacy/session lifecycle rules.
     * Does NOT check restore blocking so a valid in-flight token can safely wait for restore recovery without
     * minting a new token, while disabling recording, switching sessions, or deleting the session immediately
     * invalidates it.
     */
    fun isLiveWriteTokenValid(token: HistoryWriteToken?): Boolean = synchronized(lock) {
        if (token == null) return false
        if (!settings.recordingEnabled) return false
        if (token.recordingGeneration != recordingGeneration) return false
        if (token.sessionId in settings.deletedSessionTombstones || token.sessionId in pendingCleanup.pendingDeleteSessionIds) return false
        true
    }

    /**
     * Checks whether a previously captured transcript write token is still permitted by privacy/session lifecycle rules.
     * Does NOT check restore blocking so a valid in-flight token can safely wait for restore recovery without
     * minting a new token, while disabling recording, revoking timeline auth, switching sessions, or deleting
     * the session immediately invalidates it.
     */
    fun isTranscriptWriteTokenValid(token: HistoryWriteToken?): Boolean = synchronized(lock) {
        if (token == null) return false
        if (!settings.recordingEnabled || !settings.transcriptTimelineAuthorized) return false
        if (token.recordingGeneration != recordingGeneration || token.timelineGeneration != timelineGeneration) return false
        if (token.sessionId in settings.deletedSessionTombstones || token.sessionId in pendingCleanup.pendingDeleteSessionIds) return false
        true
    }

    /**
     * Captures a generation-bound write token before a mock interview async operation (P1-1).
     * Returns null if recording is OFF, restore recovery is pending, or the mock session is deleted/expired.
     */
    fun captureMockWriteToken(mockSessionId: String): HistoryWriteToken? = synchronized(lock) {
        if (isWriteBlockedLocked()) return null
        if (!settings.recordingEnabled) return null
        val historyId = mockSessionHistoryId(mockSessionId)
        if (historyId in settings.deletedSessionTombstones || historyId in pendingCleanup.pendingDeleteSessionIds) return null
        HistoryWriteToken(sessionId = historyId, recordingGeneration = recordingGeneration)
    }

    private fun canPersistMockWriteLocked(
        mockSessionId: String,
        token: HistoryWriteToken?,
        requireToken: Boolean,
    ): Boolean {
        if (isWriteBlockedLocked()) return false
        if (!settings.recordingEnabled) return false
        val historyId = mockSessionHistoryId(mockSessionId)
        if (historyId in settings.deletedSessionTombstones || historyId in pendingCleanup.pendingDeleteSessionIds) return false
        if (requireToken && token == null) return false
        if (token != null) {
            if (token.recordingGeneration != recordingGeneration) return false
            if (token.sessionId != historyId) return false
        }
        return true
    }

    /**
     * Checks whether a mock interview write (sync or legacy SharedPreferences) is permitted (P1-1 & P1-2).
     * If [token] was captured before an async call started, turning recording OFF (even if turned back ON later)
     * or deleting the session invalidates the token and blocks ALL disk persistence.
     * When [requireToken] is true (all async completions), a `null` token is strictly rejected (fail-closed).
     */
    fun canPersistMockWrite(
        mockSessionId: String,
        token: HistoryWriteToken? = null,
        requireToken: Boolean = false,
    ): Boolean = synchronized(lock) {
        canPersistMockWriteLocked(mockSessionId, token, requireToken)
    }

    /**
     * Atomically verifies permission + token generation, writes legacy mock storage, and syncs unified history
     * inside a single [lock] critical section so concurrent OFF / OFF->ON / delete / restore operations
     * can NEVER race between permission check, legacy persistence, and unified persistence.
     *
     * Returns:
     * - `Result.success(false)` when persistence is rejected by privacy/token/restore/tombstone policy (neither store written).
     * - `Result.success(true)` when persistence succeeded atomically.
     * - `Result.failure(err)` when storage I/O failed (caller may surface a retryable save error).
     */
    fun persistMockSessionAtomically(
        mockSession: MockInterviewSession,
        token: HistoryWriteToken? = null,
        requireToken: Boolean = false,
        persistLegacy: (MockInterviewSession) -> Unit,
    ): Result<Boolean> = synchronized(lock) {
        if (!canPersistMockWriteLocked(mockSession.id, token, requireToken)) {
            return Result.success(false)
        }
        val legacyResult = runCatching { persistLegacy(mockSession) }
        if (legacyResult.isFailure) {
            return Result.failure(legacyResult.exceptionOrNull() ?: IllegalStateException("历史保存失败"))
        }
        if (mockSession.questions.isEmpty()) {
            return Result.success(true)
        }
        val synced = syncMockSessionLocked(mockSession, token, requireToken)
        if (!synced) {
            return Result.failure(IllegalStateException(_state.value.lastError ?: "统一面试历史同步失败"))
        }
        Result.success(true)
    }

    private fun monotonicLiveSessionStartEpochMsLocked(now: Long): Long {
        val maxExistingLiveStart = sessions
            .asSequence()
            .filter { it.kind == InterviewSessionKind.LIVE }
            .maxOfOrNull { it.startedAtEpochMs }
            ?: 0L
        return if (now > maxExistingLiveStart) now else maxExistingLiveStart + 1L
    }

    private fun persistActiveLivePointerLocked(targetActiveId: String?): Result<Unit> {
        settings = settings.copy(activeLiveSessionId = targetActiveId)
        val savedSettings = store.saveSettings(settings)
        return if (savedSettings.isSuccess) {
            activeLivePointerPersistPending = false
            runCatching { writeActiveLivePointerFallback(null) }
            Result.success(Unit)
        } else {
            activeLivePointerPersistPending = true
            runCatching { writeActiveLivePointerFallback(targetActiveId ?: ACTIVE_LIVE_POINTER_NONE) }
            val err = savedSettings.exceptionOrNull()
                ?: IllegalStateException("活跃场次指针保存失败，请重试")
            Result.failure(err)
        }
    }

    /**
     * Retries persisting a dirty `activeLiveSessionId` pointer after an earlier `saveSettings` failure,
     * without rewriting or duplicating any session turns or transcript entries.
     */
    fun retryPendingActiveSessionSync(): Result<Unit> = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val err = IllegalStateException(writeBlockedMessageLocked("存在未完成的备份恢复回滚，请先完成恢复重试"))
            publish(lastError = err.message)
            return Result.failure(err)
        }
        if (!activeLivePointerPersistPending) return Result.success(Unit)
        val res = persistActiveLivePointerLocked(settings.activeLiveSessionId)
        if (res.isSuccess) {
            publish(lastError = null)
        } else {
            publish(lastError = res.exceptionOrNull()?.message ?: "活跃场次指针保存失败，请重试")
        }
        res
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
    ): InterviewHistorySession? {
        val shouldPersist = persistImmediately || company.isNotBlank() || position.isNotBlank() || round.isNotBlank()
        if (shouldPersist) {
            return startNewLiveSessionDetailed(
                company = company,
                position = position,
                round = round,
                language = language,
                resumeName = resumeName,
                jdExcerpt = jdExcerpt,
                persistImmediately = true,
            ).getOrNull()
        }
        return synchronized(lock) {
            if (isWriteBlockedLocked()) {
                publish(lastError = writeBlockedMessageLocked("存在未完成的备份恢复回滚，已禁止新建场次写入，请先完成恢复重试"))
                return null
            }
            recordingGeneration++
            liveSessionEpoch++
            pendingLiveSessionId = null
            if (!settings.recordingEnabled) {
                val ptrRes = persistActiveLivePointerLocked(null)
                publish(lastError = ptrRes.exceptionOrNull()?.message)
                return null
            }
            pendingLiveSessionId = "sess-${UUID.randomUUID()}"
            val ptrRes = persistActiveLivePointerLocked(null)
            publish(lastError = ptrRes.exceptionOrNull()?.message)
            null
        }
    }

    /**
     * Persists a new live session immediately and checks BOTH session file write AND
     * `activeLiveSessionId` settings persistence so callers (e.g. first-time metadata dialog)
     * NEVER falsely dismiss on storage failure or drop user inputs.
     */
    fun startNewLiveSessionDetailed(
        company: String = "",
        position: String = "",
        round: String = "",
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
        persistImmediately: Boolean = true,
    ): Result<InterviewHistorySession> = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val err = IllegalStateException(writeBlockedMessageLocked("存在未完成的备份恢复回滚，已禁止新建场次写入，请先完成恢复重试"))
            publish(lastError = err.message)
            return Result.failure(err)
        }
        if (!settings.recordingEnabled) {
            val err = IllegalStateException("本机历史记录已关闭，请先开启后再保存场次信息")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        val now = nowProvider()
        val sessionStart = monotonicLiveSessionStartEpochMsLocked(now)
        val id = "sess-${UUID.randomUUID()}"
        val session = InterviewHistorySession(
            id = id,
            kind = InterviewSessionKind.LIVE,
            company = HistoryLimits.sanitizeMeta(company),
            position = HistoryLimits.sanitizeMeta(position),
            round = HistoryLimits.sanitizeMeta(round),
            language = language.ifBlank { "zh-CN" },
            startedAtEpochMs = sessionStart,
            updatedAtEpochMs = maxOf(now, sessionStart),
            transcriptAuthorized = settings.transcriptTimelineAuthorized,
            resumeName = HistoryLimits.sanitizeMeta(resumeName),
            jdExcerpt = HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH),
        )
        if (!persistImmediately && company.isBlank() && position.isBlank() && round.isBlank()) {
            recordingGeneration++
            liveSessionEpoch++
            pendingLiveSessionId = id
            val ptrRes = persistActiveLivePointerLocked(null)
            publish(lastError = ptrRes.exceptionOrNull()?.message)
            return Result.success(session)
        }
        // Persist session file FIRST; if writing the new session fails, keep recordingGeneration,
        // liveSessionEpoch, and pendingLiveSessionId completely intact so the current live session,
        // in-flight requests, and pending retry queues are never disrupted or erroneously switched.
        val saved = store.saveSession(session)
        if (saved.isFailure) {
            val err = saved.exceptionOrNull() ?: IllegalStateException("保存面试场次失败")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        recordingGeneration++
        liveSessionEpoch++
        pendingLiveSessionId = null
        upsertInMemory(session)
        storeStateVersion++
        val ptrRes = persistActiveLivePointerLocked(id)
        if (ptrRes.isFailure) {
            val err = ptrRes.exceptionOrNull() ?: IllegalStateException("场次已创建，但活跃场次指针保存失败，请点击重试")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        publish(lastError = null)
        Result.success(session)
    }

    /**
     * Archives the active live session under its stable session id with an explicit end timestamp.
     * The existing auto-saved record is updated in place (never duplicated). Sessions without any
     * recorded Q&A or transcript content are not turned into empty history records. On storage
     * failure the active session stays untouched so callers can preserve content and retry.
     */
    fun endActiveLiveSession(
        sessionId: String? = null,
        endedAtEpochMs: Long? = null,
    ): LiveSessionArchiveResult = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val msg = writeBlockedMessageLocked(
                _state.value.lastError ?: "存在未完成的备份恢复回滚，已禁止归档本场记录，请先完成恢复重试",
            )
            publish(lastError = msg)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.RESTORE_BLOCKED,
                sessionId = sessionId ?: settings.activeLiveSessionId ?: pendingLiveSessionId,
                errorMessage = msg,
            )
        }
        val activeId = settings.activeLiveSessionId
        val pendingId = pendingLiveSessionId
        val targetId = sessionId ?: activeId ?: pendingId
        val existing = targetId?.let { id -> sessions.firstOrNull { it.id == id } }

        fun cleanupPointer(currentTargetId: String?): String? {
            val isBoundTarget = currentTargetId != null && (currentTargetId == activeId || currentTargetId == pendingId)
            if (isBoundTarget) {
                recordingGeneration++
                liveSessionEpoch++
                pendingLiveSessionId = null
                val ptrRes = persistActiveLivePointerLocked(null)
                return ptrRes.exceptionOrNull()?.message
            }
            if (activeLivePointerPersistPending) {
                // Heal a previously failed pointer cleanup on retry without rotating any other active session.
                val ptrRes = persistActiveLivePointerLocked(settings.activeLiveSessionId)
                return ptrRes.exceptionOrNull()?.message
            }
            return null
        }

        fun pointerFailure(session: InterviewHistorySession?, id: String?, msg: String): LiveSessionArchiveResult {
            publish(lastError = msg)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED,
                sessionId = id,
                errorMessage = msg,
                session = session,
            )
        }

        if (existing == null) {
            val boundToCurrent = targetId != null && (targetId == activeId || targetId == pendingId)
            if (boundToCurrent || activeLivePointerPersistPending) {
                val ptrErr = cleanupPointer(if (boundToCurrent) targetId else null)
                if (ptrErr != null) return pointerFailure(null, targetId, ptrErr)
            }
            publish(lastError = null)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.NO_CONTENT,
                sessionId = targetId,
            )
        }

        if (existing.endedAtEpochMs != null) {
            val ptrErr = cleanupPointer(existing.id)
            if (ptrErr != null) return pointerFailure(existing, existing.id, ptrErr)
            publish(lastError = null)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.ALREADY_ARCHIVED,
                sessionId = existing.id,
                session = existing,
            )
        }

        if (!existing.hasArchiveableContent) {
            val ptrErr = cleanupPointer(existing.id)
            if (ptrErr != null) return pointerFailure(existing, existing.id, ptrErr)
            publish(lastError = null)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.NO_CONTENT,
                sessionId = existing.id,
            )
        }

        val now = nowProvider()
        val endedAt = maxOf(endedAtEpochMs ?: now, existing.startedAtEpochMs)
        val archived = existing.copy(
            endedAtEpochMs = endedAt,
            updatedAtEpochMs = maxOf(existing.updatedAtEpochMs, endedAt),
        )
        val saveResult = store.saveSession(archived)
        if (saveResult.isFailure) {
            val msg = saveResult.exceptionOrNull()?.message ?: "停止辅助时历史归档保存失败"
            publish(lastError = msg)
            return LiveSessionArchiveResult(
                status = LiveSessionArchiveStatus.STORAGE_FAILED,
                sessionId = existing.id,
                errorMessage = msg,
            )
        }
        upsertInMemory(archived)
        storeStateVersion++
        val ptrErr = cleanupPointer(archived.id)
        if (ptrErr != null) return pointerFailure(archived, archived.id, ptrErr)
        publish(lastError = null)
        LiveSessionArchiveResult(
            status = LiveSessionArchiveStatus.ARCHIVED,
            sessionId = archived.id,
            errorMessage = null,
            session = archived,
        )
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
    ): Boolean = recordLiveTurnDetailed(
        token = token,
        turn = turn,
        language = language,
        resumeName = resumeName,
        jdExcerpt = jdExcerpt,
    ).isSaved

    /**
     * Structured variant of [recordLiveTurn] that explicitly distinguishes privacy/lifecycle rejections
     * (recording OFF, deleted/switched session, stale/null token) from interrupted-restore blocking and
     * storage I/O failures so the live screen can surface unsaved warnings and safe retries accurately.
     */
    fun recordLiveTurnDetailed(
        token: HistoryWriteToken?,
        turn: HistoryTurnRecord,
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
    ): LiveTurnRecordResult = synchronized(lock) {
        // 1. Privacy & token lifecycle checks take precedence over storage/restore errors.
        if (!settings.recordingEnabled) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (token != null) {
            if (token.recordingGeneration != recordingGeneration) {
                return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
            }
            if (token.sessionId in settings.deletedSessionTombstones || token.sessionId in pendingCleanup.pendingDeleteSessionIds) {
                return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
            }
        }
        // 2. Restore recovery blocking: when recording is enabled and the token was not privacy-rejected,
        //    surface RESTORE_BLOCKED so the live screen warns the user (even if token == null because
        //    restore was already blocked before the turn started).
        if (isWriteBlockedLocked()) {
            val msg = writeBlockedMessageLocked(_state.value.lastError ?: "存在未完成的备份恢复回滚，当前问答未写入历史，请先完成恢复重试")
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.RESTORE_BLOCKED,
                errorMessage = msg,
                sessionId = token?.sessionId,
            )
        }
        // 3. Empty/null token outside restore blocking is strictly a privacy/lifecycle refusal.
        val effectiveToken = token ?: return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)

        val sanitizedQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(turn.question)
        if (sanitizedQuestion.isBlank()) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        val sanitizedTurn = turn.copy(
            question = sanitizedQuestion,
            rawQuestion = HistoryLimits.stripSpokenBackgroundFromQuestion(turn.rawQuestion),
            aiSuggestedAnswerChinese = HistoryLimits.sanitizeBody(turn.aiSuggestedAnswerChinese),
            answerLanguage = HistoryLimits.sanitizeMeta(turn.answerLanguage).take(16),
            englishSpokenStyle = HistoryLimits.sanitizeMeta(turn.englishSpokenStyle).take(32),
        )

        val now = nowProvider()
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
        val alreadyPersistedSameTurn = existing != null && existing.turns.any { it.id == sanitizedTurn.id && it == sanitizedTurn }
        if (alreadyPersistedSameTurn) {
            val existingSession = existing!!
            if (settings.activeLiveSessionId != existingSession.id || activeLivePointerPersistPending) {
                val ptrRes = persistActiveLivePointerLocked(existingSession.id)
                if (ptrRes.isFailure) {
                    val msg = "面试记录正文已写入，但活跃场次指针保存失败，请重试：${ptrRes.exceptionOrNull()?.message ?: "存储写入失败"}"
                    publish(lastError = msg)
                    return LiveTurnRecordResult(
                        status = LiveTurnRecordStatus.STORAGE_FAILED,
                        errorMessage = msg,
                        sessionId = existingSession.id,
                    )
                }
            }
            publish(lastError = null)
            return LiveTurnRecordResult(status = LiveTurnRecordStatus.SAVED, sessionId = existingSession.id)
        }
        val updated = if (existing == null) {
            val sessionStart = monotonicLiveSessionStartEpochMsLocked(now)
            InterviewHistorySession(
                id = effectiveToken.sessionId,
                kind = InterviewSessionKind.LIVE,
                language = language.ifBlank { "zh-CN" },
                startedAtEpochMs = sessionStart,
                updatedAtEpochMs = maxOf(now, sessionStart),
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
                updatedAtEpochMs = maxOf(now, existing.updatedAtEpochMs),
                resumeName = existing.resumeName.ifBlank { HistoryLimits.sanitizeMeta(resumeName) },
                jdExcerpt = existing.jdExcerpt.ifBlank { HistoryLimits.sanitizeBody(jdExcerpt, HistoryLimits.MAX_JD_EXCERPT_LENGTH) },
                turns = nextTurns,
                aiReview = if (turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(nextTurns)) null else existing.aiReview,
            )
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            val msg = saveResult.exceptionOrNull()?.message ?: "面试记录落盘失败"
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = msg,
                sessionId = effectiveToken.sessionId,
            )
        }
        if (existing != null && turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(updated.turns) && activeReviewSessionId == existing.id) {
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewGeneration++
        }
        upsertInMemory(updated)
        storeStateVersion++
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id || activeLivePointerPersistPending) {
            val ptrRes = persistActiveLivePointerLocked(updated.id)
            if (ptrRes.isFailure) {
                val msg = "面试记录正文已写入，但活跃场次指针保存失败，请重试：${ptrRes.exceptionOrNull()?.message ?: "存储写入失败"}"
                publish(lastError = msg)
                return LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = msg,
                    sessionId = updated.id,
                )
            }
        }
        publish(lastError = null)
        LiveTurnRecordResult(status = LiveTurnRecordStatus.SAVED, sessionId = updated.id)
    }

    /**
     * BIL-05 & BIL-08: Appends or updates the synchronized Chinese AI reference answer for an already-saved
     * live turn ONLY if the original [HistoryWriteToken] is still valid (recording ON, same generation,
     * session not deleted/tombstoned, restore recovery clean). NEVER revives deleted sessions, NEVER writes
     * when recording is OFF, and NEVER modifies [HistoryTurnRecord.candidateActualAnswer].
     */
    fun updateTurnAiSuggestedChinese(
        token: HistoryWriteToken?,
        turnId: String,
        chineseAnswer: String,
    ): LiveTurnRecordResult = synchronized(lock) {
        val cleanChinese = HistoryLimits.sanitizeBody(chineseAnswer)
        if (cleanChinese.isBlank()) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (!settings.recordingEnabled) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        val effectiveToken = token ?: return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        if (effectiveToken.recordingGeneration != recordingGeneration) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (effectiveToken.sessionId in settings.deletedSessionTombstones ||
            effectiveToken.sessionId in pendingCleanup.pendingDeleteSessionIds
        ) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (settings.activeLiveSessionId != null && settings.activeLiveSessionId != effectiveToken.sessionId) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (isWriteBlockedLocked()) {
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.RESTORE_BLOCKED,
                errorMessage = "存在未完成的备份恢复回滚，暂未更新双语中文对照",
                sessionId = effectiveToken.sessionId,
            )
        }
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
            ?: return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        val targetIdx = existing.turns.indexOfFirst { it.id == turnId }
        if (targetIdx < 0) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        val targetTurn = existing.turns[targetIdx]
        if (targetTurn.aiSuggestedAnswerChinese == cleanChinese) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.SAVED, sessionId = existing.id)
        }
        val nextTurns = existing.turns.toMutableList().apply {
            this[targetIdx] = targetTurn.copy(aiSuggestedAnswerChinese = cleanChinese)
        }
        val now = nowProvider()
        val updated = existing.copy(
            updatedAtEpochMs = maxOf(now, existing.updatedAtEpochMs),
            turns = nextTurns,
            aiReview = if (turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(nextTurns)) null else existing.aiReview,
        )
        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            val msg = saveResult.exceptionOrNull()?.message ?: "双语中文对照落盘失败"
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = msg,
                sessionId = existing.id,
            )
        }
        upsertInMemory(updated)
        storeStateVersion++
        publish(lastError = null)
        LiveTurnRecordResult(LiveTurnRecordStatus.SAVED, sessionId = existing.id)
    }

    /**
     * Translation-only retry persistence for the interviewer question meaning. Enforces the same
     * privacy/token/delete/session-switch/restore guards as [updateTurnAiSuggestedChinese] and
     * only updates the existing turn's [HistoryTurnRecord.questionTranslation] (never duplicates
     * turns and never modifies answers).
     */
    fun updateTurnQuestionTranslation(
        token: HistoryWriteToken?,
        turnId: String,
        questionTranslation: String,
    ): LiveTurnRecordResult = synchronized(lock) {
        val cleanTranslation = HistoryLimits.sanitizeBody(questionTranslation)
        if (cleanTranslation.isBlank()) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (!settings.recordingEnabled) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        val effectiveToken = token ?: return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        if (effectiveToken.recordingGeneration != recordingGeneration) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (effectiveToken.sessionId in settings.deletedSessionTombstones ||
            effectiveToken.sessionId in pendingCleanup.pendingDeleteSessionIds
        ) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (settings.activeLiveSessionId != null && settings.activeLiveSessionId != effectiveToken.sessionId) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (isWriteBlockedLocked()) {
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.RESTORE_BLOCKED,
                errorMessage = "存在未完成的备份恢复回滚，暂未更新题目中文释义",
                sessionId = effectiveToken.sessionId,
            )
        }
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
            ?: return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        val targetIdx = existing.turns.indexOfFirst { it.id == turnId }
        if (targetIdx < 0) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        val targetTurn = existing.turns[targetIdx]
        if (targetTurn.questionTranslation == cleanTranslation) {
            return LiveTurnRecordResult(LiveTurnRecordStatus.SAVED, sessionId = existing.id)
        }
        val nextTurns = existing.turns.toMutableList().apply {
            this[targetIdx] = targetTurn.copy(questionTranslation = cleanTranslation)
        }
        val now = nowProvider()
        val updated = existing.copy(
            updatedAtEpochMs = maxOf(now, existing.updatedAtEpochMs),
            turns = nextTurns,
            aiReview = if (turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(nextTurns)) null else existing.aiReview,
        )
        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            val msg = saveResult.exceptionOrNull()?.message ?: "题目中文释义落盘失败"
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = msg,
                sessionId = existing.id,
            )
        }
        upsertInMemory(updated)
        storeStateVersion++
        publish(lastError = null)
        LiveTurnRecordResult(LiveTurnRecordStatus.SAVED, sessionId = existing.id)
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
    ): Boolean = recordTranscriptEntryDetailed(
        token = token,
        entry = entry,
        language = language,
        resumeName = resumeName,
        jdExcerpt = jdExcerpt,
    ).status == LiveTurnRecordStatus.SAVED

    /**
     * Persists a timestamped, source-attributed transcript timeline entry with structured status so
     * callers can surface storage failures / interrupted-restore blocks for safe deduplicated retry
     * while strictly rejecting revoked/stale/null tokens without silent loss or privilege escalation.
     */
    fun recordTranscriptEntryDetailed(
        token: HistoryWriteToken?,
        entry: HistoryTranscriptEntry,
        language: String = "zh-CN",
        resumeName: String = "",
        jdExcerpt: String = "",
    ): LiveTurnRecordResult = synchronized(lock) {
        if (entry.rawText.isBlank() && entry.correctedText.isBlank()) {
            return LiveTurnRecordResult(status = LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (!settings.recordingEnabled || !settings.transcriptTimelineAuthorized) {
            return LiveTurnRecordResult(status = LiveTurnRecordStatus.PRIVACY_REJECTED)
        }
        if (token != null) {
            if (token.recordingGeneration != recordingGeneration || token.timelineGeneration != timelineGeneration) {
                return LiveTurnRecordResult(status = LiveTurnRecordStatus.PRIVACY_REJECTED)
            }
            if (token.sessionId in settings.deletedSessionTombstones || token.sessionId in pendingCleanup.pendingDeleteSessionIds) {
                return LiveTurnRecordResult(status = LiveTurnRecordStatus.PRIVACY_REJECTED)
            }
        }
        if (isWriteBlockedLocked()) {
            val msg = writeBlockedMessageLocked("存在未完成的备份恢复回滚，转写时间线暂未写入，请先完成恢复重试")
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.RESTORE_BLOCKED,
                errorMessage = msg,
                sessionId = token?.sessionId,
            )
        }
        val effectiveToken = token
            ?: return LiveTurnRecordResult(status = LiveTurnRecordStatus.PRIVACY_REJECTED)

        val now = nowProvider()
        val existing = sessions.firstOrNull { it.id == effectiveToken.sessionId }
        val existingMatch = existing?.transcriptTimeline?.firstOrNull { it.id == entry.id }
        if (existingMatch != null && existingMatch == entry) {
            val existingSession = existing!!
            if (settings.activeLiveSessionId != existingSession.id || activeLivePointerPersistPending) {
                val ptrRes = persistActiveLivePointerLocked(existingSession.id)
                if (ptrRes.isFailure) {
                    val msg = "转写时间线正文已写入，但活跃场次指针保存失败，请重试：${ptrRes.exceptionOrNull()?.message ?: "存储写入失败"}"
                    publish(lastError = msg)
                    return LiveTurnRecordResult(
                        status = LiveTurnRecordStatus.STORAGE_FAILED,
                        errorMessage = msg,
                        sessionId = existingSession.id,
                    )
                }
            }
            publish(lastError = null)
            return LiveTurnRecordResult(status = LiveTurnRecordStatus.SAVED, sessionId = existingSession.id)
        }

        val updated = if (existing == null) {
            val sessionStart = monotonicLiveSessionStartEpochMsLocked(now)
            InterviewHistorySession(
                id = effectiveToken.sessionId,
                kind = InterviewSessionKind.LIVE,
                language = language.ifBlank { "zh-CN" },
                startedAtEpochMs = sessionStart,
                updatedAtEpochMs = maxOf(now, sessionStart),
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
                updatedAtEpochMs = maxOf(now, existing.updatedAtEpochMs),
                transcriptAuthorized = true,
                transcriptTimeline = nextTimeline,
                aiReview = if (existing.transcriptTimeline != nextTimeline) null else existing.aiReview,
            )
        }

        val saveResult = store.saveSession(updated)
        if (saveResult.isFailure) {
            val msg = saveResult.exceptionOrNull()?.message ?: "转写时间线保存失败"
            publish(lastError = msg)
            return LiveTurnRecordResult(
                status = LiveTurnRecordStatus.STORAGE_FAILED,
                errorMessage = msg,
                sessionId = effectiveToken.sessionId,
            )
        }
        if (existing != null && existing.transcriptTimeline != updated.transcriptTimeline && activeReviewSessionId == existing.id) {
            activeReviewHandle?.cancel()
            activeReviewHandle = null
            activeReviewSessionId = null
            activeReviewTurnsDigest = emptyList()
            activeReviewGeneration++
        }
        upsertInMemory(updated)
        storeStateVersion++
        pendingLiveSessionId = null
        if (settings.activeLiveSessionId != updated.id || activeLivePointerPersistPending) {
            val ptrRes = persistActiveLivePointerLocked(updated.id)
            if (ptrRes.isFailure) {
                val msg = "转写时间线正文已写入，但活跃场次指针保存失败，请重试：${ptrRes.exceptionOrNull()?.message ?: "存储写入失败"}"
                publish(lastError = msg)
                return LiveTurnRecordResult(
                    status = LiveTurnRecordStatus.STORAGE_FAILED,
                    errorMessage = msg,
                    sessionId = updated.id,
                )
            }
        }
        publish(lastError = null)
        LiveTurnRecordResult(status = LiveTurnRecordStatus.SAVED, sessionId = updated.id)
    }

    /**
     * Mirrors a Mock Interview session into the unified history store, strictly honoring
     * [recordingEnabled], [token] generation, and deletion tombstones (P1-1 & P1-2).
     */
    fun syncMockSession(
        mockSession: MockInterviewSession,
        token: HistoryWriteToken? = null,
        requireToken: Boolean = false,
    ): Boolean = synchronized(lock) {
        syncMockSessionLocked(mockSession, token, requireToken)
    }

    private fun syncMockSessionLocked(
        mockSession: MockInterviewSession,
        token: HistoryWriteToken?,
        requireToken: Boolean,
    ): Boolean {
        if (mockSession.questions.isEmpty()) return false
        if (!canPersistMockWriteLocked(mockSession.id, token, requireToken)) return false
        val historyId = mockSessionHistoryId(mockSession.id)

        val existing = sessions.firstOrNull { it.id == historyId }
        val existingTurnsById = existing?.turns?.associateBy { it.id }.orEmpty()
        val reportByQuestionId = mockSession.report?.answers?.associateBy { it.questionId }.orEmpty()
        val now = mockSession.updatedAt.coerceAtLeast(nowProvider().coerceAtMost(mockSession.updatedAt))

        val mappedTurns = mockSession.questions.mapIndexed { idx, q ->
            val turnId = "mockq-${q.id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(40).ifBlank { idx.toString() }}"
            val existingTurn = existingTurnsById[turnId]
            val rawMockAnswer = HistoryLimits.sanitizeBody(mockSession.answers[q.id].orEmpty())
            val incomingMockDigest = HistoryLimits.computeMockAnswerDigest(rawMockAnswer)
            val aiSuggested = reportByQuestionId[q.id]?.suggestedAnswer.orEmpty().ifBlank {
                existingTurn?.aiSuggestedAnswer.orEmpty()
            }

            val (effectiveActual, effectiveSource, effectiveUpdatedAt) = if (existingTurn == null) {
                Triple(
                    rawMockAnswer,
                    if (rawMockAnswer.isNotBlank()) CandidateAnswerSource.MOCK_USER_ANSWER else CandidateAnswerSource.NONE,
                    if (rawMockAnswer.isNotBlank()) now else null,
                )
            } else {
                val isManualOrExplicitlyCleared =
                    existingTurn.candidateAnswerSource == CandidateAnswerSource.MANUAL_SUPPLEMENT ||
                        existingTurn.candidateAnswerSource == CandidateAnswerSource.VERIFIED_SELF_TRANSCRIPT ||
                        (!existingTurn.hasCandidateAnswerEvidence && existingTurn.candidateAnswerUpdatedAtEpochMs != null)
                val baselineDigest = existingTurn.mockAnswerDigest ?: when {
                    existingTurn.candidateAnswerSource == CandidateAnswerSource.MOCK_USER_ANSWER ->
                        HistoryLimits.computeMockAnswerDigest(existingTurn.candidateActualAnswer)
                    isManualOrExplicitlyCleared -> incomingMockDigest
                    else -> HistoryLimits.computeMockAnswerDigest("")
                }
                val mockAnswerChanged = incomingMockDigest != baselineDigest
                when {
                    !mockAnswerChanged -> Triple(
                        existingTurn.candidateActualAnswer,
                        existingTurn.candidateAnswerSource,
                        existingTurn.candidateAnswerUpdatedAtEpochMs,
                    )
                    rawMockAnswer.isNotBlank() -> Triple(
                        rawMockAnswer,
                        CandidateAnswerSource.MOCK_USER_ANSWER,
                        now,
                    )
                    isManualOrExplicitlyCleared -> Triple(
                        existingTurn.candidateActualAnswer,
                        existingTurn.candidateAnswerSource,
                        existingTurn.candidateAnswerUpdatedAtEpochMs,
                    )
                    else -> Triple(
                        "",
                        CandidateAnswerSource.NONE,
                        now,
                    )
                }
            }

            HistoryTurnRecord(
                id = turnId,
                timestampEpochMs = existingTurn?.timestampEpochMs ?: (mockSession.updatedAt + idx),
                question = q.text,
                aiSuggestedAnswer = aiSuggested,
                candidateActualAnswer = effectiveActual,
                candidateAnswerSource = effectiveSource,
                candidateAnswerUpdatedAtEpochMs = effectiveUpdatedAt,
                mockAnswerDigest = incomingMockDigest,
            )
        }

        // If candidate answers changed relative to existing review, invalidate old review (P2-1).
        val turnsChanged = existing != null && turnsEvidenceDigest(existing.turns) != turnsEvidenceDigest(mappedTurns)
        val hasHistoryManagedReview = existing?.aiReview != null &&
            existing.aiReview.providerLabel != "模拟面试报告" &&
            existing.aiReview.providerLabel != "Mock Interview Report"
        val hasDivergedHistoryEdit = existing != null && mappedTurns.indices.any { idx ->
            val qId = mockSession.questions[idx].id
            val turn = mappedTurns[idx]
            val mockAns = HistoryLimits.sanitizeBody(mockSession.answers[qId].orEmpty())
            turn.candidateActualAnswer != mockAns ||
                turn.candidateAnswerSource == CandidateAnswerSource.MANUAL_SUPPLEMENT ||
                (!turn.hasCandidateAnswerEvidence && turn.candidateAnswerUpdatedAtEpochMs != null && mockAns.isNotBlank())
        }

        val mappedReview = if (hasHistoryManagedReview) {
            if (turnsChanged) null else existing?.aiReview
        } else if (mockSession.report != null && !hasDivergedHistoryEdit) {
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
        return true
    }

    /**
     * Updates company / position / round metadata on an existing session (HIS-02, P2-6).
     * When company, position, or round actually changes, invalidates any stale [SessionAiReview]
     * AND cancels/discards any in-flight AI review for this session.
     */
    fun updateSessionMetadata(
        sessionId: String,
        company: String,
        position: String,
        round: String,
    ): Result<InterviewHistorySession> {
        val (result, handleToCancel) = synchronized(lock) {
            if (isWriteBlockedLocked()) {
                val err = IllegalStateException("存在未完成的备份恢复回滚，已禁止修改场次，请先完成恢复重试")
                publish(lastError = err.message)
                return Result.failure(err)
            }
            if (sessionId in settings.deletedSessionTombstones) {
                return Result.failure(IllegalStateException("该场次已删除"))
            }
            val existing = sessions.firstOrNull { it.id == sessionId }
                ?: return Result.failure(IllegalArgumentException("未找到对应场次"))
            val nextCompany = HistoryLimits.sanitizeMeta(company)
            val nextPosition = HistoryLimits.sanitizeMeta(position)
            val nextRound = HistoryLimits.sanitizeMeta(round)
            val metadataChanged = existing.company != nextCompany ||
                existing.position != nextPosition ||
                existing.round != nextRound

            val updated = existing.copy(
                company = nextCompany,
                position = nextPosition,
                round = nextRound,
                aiReview = if (metadataChanged) null else existing.aiReview,
                updatedAtEpochMs = nowProvider(),
            )
            val saved = store.saveSession(updated)
            if (saved.isFailure) {
                val err = saved.exceptionOrNull() ?: IllegalStateException("场次信息保存失败")
                publish(reviewingSessionId = activeReviewSessionId, lastError = err.message)
                return@synchronized Result.failure<InterviewHistorySession>(err) to null
            }
            // Cancel ONLY after persistence succeeds, and ONLY for this exact sessionId (never cross-session!).
            var cancelReview: SessionReviewRequestHandle? = null
            if (metadataChanged && activeReviewSessionId == sessionId) {
                cancelReview = activeReviewHandle
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewTurnsDigest = emptyList()
                activeReviewGeneration++
            }
            upsertInMemory(updated)
            storeStateVersion++
            if (settings.activeLiveSessionId == updated.id && activeLivePointerPersistPending) {
                val ptrRes = persistActiveLivePointerLocked(updated.id)
                if (ptrRes.isFailure) {
                    val err = ptrRes.exceptionOrNull() ?: IllegalStateException("活跃场次指针保存失败，请重试")
                    publish(reviewingSessionId = activeReviewSessionId, lastError = err.message)
                    return@synchronized Result.failure<InterviewHistorySession>(err) to cancelReview
                }
            }
            publish(reviewingSessionId = activeReviewSessionId, lastError = null)
            Result.success(updated) to cancelReview
        }
        runCatching { handleToCancel?.cancel() }
        return result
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
            if (isWriteBlockedLocked()) {
                val err = IllegalStateException("存在未完成的备份恢复回滚，已禁止修改本人回答，请先完成恢复重试")
                publish(lastError = err.message)
                return Result.failure(err)
            }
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

            val updated = existing.copy(
                turns = nextTurns,
                aiReview = if (answerChanged) null else existing.aiReview,
                updatedAtEpochMs = now,
            )
            val saved = store.saveSession(updated)
            if (saved.isFailure) {
                val err = saved.exceptionOrNull() ?: IllegalStateException("本人回答保存失败")
                publish(reviewingSessionId = activeReviewSessionId, lastError = err.message)
                return@synchronized Result.failure<InterviewHistorySession>(err) to null
            }
            // Cancel ONLY after persistence succeeds, and ONLY for this exact sessionId (never cross-session!).
            var cancelReview: SessionReviewRequestHandle? = null
            if (answerChanged && activeReviewSessionId == sessionId) {
                cancelReview = activeReviewHandle
                activeReviewHandle = null
                activeReviewSessionId = null
                activeReviewTurnsDigest = emptyList()
                activeReviewGeneration++
            }
            upsertInMemory(updated)
            storeStateVersion++
            if (settings.activeLiveSessionId == updated.id && activeLivePointerPersistPending) {
                val ptrRes = persistActiveLivePointerLocked(updated.id)
                if (ptrRes.isFailure) {
                    val err = ptrRes.exceptionOrNull() ?: IllegalStateException("活跃场次指针保存失败，请重试")
                    publish(reviewingSessionId = activeReviewSessionId, lastError = err.message)
                    return@synchronized Result.failure<InterviewHistorySession>(err) to cancelReview
                }
            }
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
        val (sessionSnapshot, reviewGen, expectedRecordingGen, expectedDigest) = synchronized(lock) {
            if (isWriteBlockedLocked()) {
                publish(lastError = "存在未完成的备份恢复回滚，请先完成恢复重试后再发起复盘")
                return false
            }
            if (!settings.recordingEnabled) {
                publish(reviewErrors = _state.value.reviewErrorBySessionId + (sessionId to "已关闭历史记录，无法写入新的 AI 复盘"))
                return false
            }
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
            val recGen = recordingGeneration
            val digest = reviewEvidenceDigest(target)
            activeReviewSessionId = sessionId
            activeReviewTurnsDigest = digest
            publish(
                reviewingSessionId = sessionId,
                reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
            )
            ReviewLaunchSnapshot(target, nextGen, recGen, digest)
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
                    handleAiReviewResult(sessionId, reviewGen, expectedRecordingGen, expectedDigest, result, onComplete)
                }
            } else {
                InterviewReviewAi.requestReview(
                    credentials = credentials,
                    session = sessionSnapshot,
                    nowProvider = nowProvider,
                ) { result ->
                    handleAiReviewResult(sessionId, reviewGen, expectedRecordingGen, expectedDigest, result, onComplete)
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
        expectedRecordingGen: Long,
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

            // P1 privacy & HIS-10 anti-revival: discard completely if recording was turned OFF (or toggled OFF->ON),
            // restore recovery is blocked, or session was deleted while AI review was in flight.
            if (!settings.recordingEnabled || recordingGeneration != expectedRecordingGen || isWriteBlockedLocked()) {
                publish(reviewingSessionId = null)
                return
            }
            if (sessionId in settings.deletedSessionTombstones) {
                publish(reviewingSessionId = null)
                return
            }
            val current = sessions.firstOrNull { it.id == sessionId }
            if (current == null) {
                publish(reviewingSessionId = null)
                return
            }
            // P2-1 & P2-6: if session metadata (company/position/round) or turns changed while review was in flight, discard stale review.
            if (reviewEvidenceDigest(current) != expectedDigest) {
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
     * persists durable cleanup intent BEFORE deleting files, cancels any in-flight review, and bumps
     * generations so late callbacks can NEVER revive it (HIS-10). Never silently reports success when
     * persistence or deletion fails; preserves exact mock ID across retries.
     */
    fun deleteSession(sessionId: String, exactMockId: String? = null): Boolean {
        val (deletedCleanly, reviewHandleToCancel) = synchronized(lock) {
            if (isWriteBlockedLocked()) {
                publish(lastError = writeBlockedMessageLocked("存在未完成的备份恢复回滚，请先完成恢复重试后再删除场次"))
                return false
            }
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
                liveSessionEpoch++
                pendingLiveSessionId = null
            }
            val resolvedMockId = exactMockId?.takeIf(String::isNotBlank)
                ?: targetSession?.sourceMockSessionId?.takeIf(String::isNotBlank)
                ?: pendingCleanup.pendingDeleteExactMockIds[sessionId]
            val isMock = targetSession?.kind == InterviewSessionKind.MOCK ||
                sessionId.startsWith("mock-") ||
                resolvedMockId != null
            if (isMock) {
                recordingGeneration++
            }

            val nextTombstones = (settings.deletedSessionTombstones + sessionId)
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            val nextPendingLegacy = (settings.pendingLegacyMockDeletes + listOfNotNull(resolvedMockId))
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            val nextSettings = settings.copy(
                activeLiveSessionId = settings.activeLiveSessionId.takeUnless { it == sessionId },
                deletedSessionTombstones = nextTombstones,
                pendingLegacyMockDeletes = nextPendingLegacy,
            )
            val nextCleanup = pendingCleanup.copy(
                pendingDeleteSessionIds = (pendingCleanup.pendingDeleteSessionIds + sessionId)
                    .takeLastSet(HistoryLimits.MAX_TOMBSTONES),
                pendingDeleteExactMockIds = if (resolvedMockId != null) {
                    pendingCleanup.pendingDeleteExactMockIds + (sessionId to resolvedMockId)
                } else {
                    pendingCleanup.pendingDeleteExactMockIds
                },
            )

            // P1-2: Persist durable cleanup intent & tombstone BEFORE touching session files.
            val intentSaved = runCatching { writePendingCleanup(nextCleanup) }.getOrDefault(false)
            val initialSettingsSaved = store.saveSettings(nextSettings).isSuccess
            settings = nextSettings
            pendingCleanup = nextCleanup

            // Hide immediately in memory so user never sees deleted session in this process.
            val removedInMemory = sessions.removeAll { it.id == sessionId }
            if (removedInMemory || targetSession != null) {
                storeStateVersion++
            }

            if (!intentSaved && !initialSettingsSaved) {
                val msg = "无法持久化删除意图与设置，未完成删除，已在本次会话隐藏该场次，请检查存储后重试"
                publish(
                    reviewingSessionId = activeReviewSessionId,
                    reviewErrors = _state.value.reviewErrorBySessionId - sessionId,
                    lastError = msg,
                )
                return@synchronized false to handleToCancel
            }

            val fileRemoved = store.deleteSession(sessionId)
            val legacyMockRemoved = if (isMock) {
                deleteLegacyMockSession(resolvedMockId, sessionId)
            } else {
                true
            }

            var finalSettingsSaved = initialSettingsSaved
            if (fileRemoved && legacyMockRemoved) {
                val cleanedSettings = if (resolvedMockId != null) {
                    settings.copy(pendingLegacyMockDeletes = settings.pendingLegacyMockDeletes - resolvedMockId)
                } else {
                    settings
                }
                if (!initialSettingsSaved || cleanedSettings != settings) {
                    val savedAgain = store.saveSettings(cleanedSettings).isSuccess
                    if (savedAgain) {
                        settings = cleanedSettings
                        finalSettingsSaved = true
                    }
                }
                val cleanedIntent = pendingCleanup.copy(
                    pendingDeleteSessionIds = pendingCleanup.pendingDeleteSessionIds - sessionId,
                    pendingDeleteExactMockIds = pendingCleanup.pendingDeleteExactMockIds - sessionId,
                )
                pendingCleanup = cleanedIntent
                runCatching { writePendingCleanup(cleanedIntent) }
            }

            val allOk = finalSettingsSaved && fileRemoved && legacyMockRemoved
            val errorMsg = when {
                allOk -> null
                !fileRemoved && !legacyMockRemoved -> "删除历史文件与关联模拟记录失败，已持久记录清理意图并屏蔽该场次，请重试"
                !fileRemoved -> "删除本机历史文件失败，已持久记录清理意图并屏蔽该场次，请重试"
                !legacyMockRemoved -> "删除关联模拟面试记录失败，已持久记录清理意图并屏蔽该场次，请重试"
                else -> "保存删除设置失败，已通过独立清理保护记录该场次，重启将优先清理，请重试"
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
     * - Disabling immediately halts all disk writes in memory, cancels & invalidates any in-flight AI review,
     *   writes a fail-closed lockdown marker + settings, and tracks dirty persistence so calling
     *   `setRecordingEnabled(false)` again (or [retryPendingPrivacySettingsSync]) retries persistence after I/O recovers.
     * - Enabling requires checked settings persistence FIRST; on failure, stays OFF and reports error.
     */
    fun setRecordingEnabled(enabled: Boolean): Result<Unit> {
        val (result, reviewHandleToCancel) = synchronized(lock) {
            if (settings.recordingEnabled == enabled && !(!enabled && recordingOffPersistPending)) {
                return@synchronized Result.success(Unit) to null
            }
            if (enabled) {
                val candidate = settings.copy(recordingEnabled = true)
                val saved = store.saveSettings(candidate)
                if (saved.isFailure) {
                    val err = saved.exceptionOrNull() ?: IllegalStateException("保存开启历史记录设置失败")
                    publish(lastError = "无法保存历史记录设置，当前保持关闭状态：${err.message ?: "存储写入失败"}")
                    return@synchronized Result.failure<Unit>(err) to null
                }
                val clearedLockdown = runCatching { writeLockdownRecordingOff(false) }.getOrDefault(false)
                if (!clearedLockdown) {
                    val err = IllegalStateException("无法更新隐私保护标记，当前保持关闭记录状态")
                    publish(lastError = err.message)
                    return@synchronized Result.failure<Unit>(err) to null
                }
                recordingGeneration++
                recordingOffPersistPending = false
                settings = candidate
                publish(lastError = null)
                return@synchronized Result.success(Unit) to null
            } else {
                // Fail-closed: immediately stop recording, invalidate in-flight tokens, AND cancel in-flight AI review.
                recordingGeneration++
                pendingLiveSessionId = null
                val cancelReview = activeReviewHandle
                if (activeReviewHandle != null || activeReviewSessionId != null) {
                    activeReviewHandle = null
                    activeReviewSessionId = null
                    activeReviewTurnsDigest = emptyList()
                    activeReviewGeneration++
                }
                val candidate = settings.copy(recordingEnabled = false, activeLiveSessionId = null)
                settings = candidate
                val lockdownSaved = runCatching { writeLockdownRecordingOff(true) }.getOrDefault(false)
                val saved = store.saveSettings(candidate)
                if (saved.isSuccess && lockdownSaved) {
                    recordingOffPersistPending = false
                    publish(reviewingSessionId = null, lastError = null)
                    return@synchronized Result.success(Unit) to cancelReview
                } else {
                    recordingOffPersistPending = true
                    val err = saved.exceptionOrNull()
                        ?: IllegalStateException("保存关闭记录隐私标记失败，本次会话已立即停用落盘，请重试")
                    val msg = if (lockdownSaved) {
                        "历史设置文件写入失败（已启用重启防录制保护，本次会话已立即停止落盘）：${err.message ?: "存储写入失败"}"
                    } else {
                        "关闭历史记录持久化失败，本次会话已立即停止落盘，请检查存储后重试：${err.message ?: "存储写入失败"}"
                    }
                    publish(reviewingSessionId = null, lastError = msg)
                    return@synchronized Result.failure<Unit>(IllegalStateException(msg, err)) to cancelReview
                }
            }
        }
        runCatching { reviewHandleToCancel?.cancel() }
        return result
    }

    /**
     * Explicit opt-in switch for timestamped transcript timeline persistence with fail-closed semantics (HIS-03, P1-4).
     * Tracks failed disable persistence so retrying `setTranscriptTimelineAuthorized(false)` or
     * [retryPendingPrivacySettingsSync] actually writes both lockdown marker and settings once storage recovers.
     */
    fun setTranscriptTimelineAuthorized(authorized: Boolean): Result<Unit> = synchronized(lock) {
        if (settings.transcriptTimelineAuthorized == authorized && !(!authorized && timelineOffPersistPending)) {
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
            timelineOffPersistPending = false
            settings = candidate
            publish(lastError = null)
            return Result.success(Unit)
        } else {
            val candidate = settings.copy(transcriptTimelineAuthorized = false)
            settings = candidate
            val lockdownSaved = runCatching { writeLockdownTimelineOff(true) }.getOrDefault(false)
            val saved = store.saveSettings(candidate)
            return if (saved.isSuccess && lockdownSaved) {
                timelineOffPersistPending = false
                publish(lastError = null)
                Result.success(Unit)
            } else {
                timelineOffPersistPending = true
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
     * Retries persisting any fail-closed privacy disable switches (`recordingEnabled=false` /
     * `transcriptTimelineAuthorized=false`) whose previous settings + lockdown writes failed.
     */
    fun retryPendingPrivacySettingsSync(): Result<Unit> {
        val (needRec, needTimeline) = synchronized(lock) {
            recordingOffPersistPending to timelineOffPersistPending
        }
        var firstError: Throwable? = null
        if (needRec) {
            val res = setRecordingEnabled(false)
            if (res.isFailure) firstError = res.exceptionOrNull()
        }
        if (needTimeline) {
            val res = setTranscriptTimelineAuthorized(false)
            if (res.isFailure && firstError == null) firstError = res.exceptionOrNull()
        }
        return if (firstError != null) Result.failure(firstError) else Result.success(Unit)
    }

    /**
     * Updates retention policy and immediately purges expired sessions across both unified and legacy mock stores.
     * Persists durable cleanup intent BEFORE deleting any files so combined delete + settings failures
     * NEVER resurrect expired privacy records on restart; never counts failed deletes as purged (P1-2 & P2-3).
     */
    fun setRetentionPolicy(policy: HistoryRetentionPolicy): HistoryRetentionUpdateResult {
        val (result, handleToCancel) = synchronized(lock) {
            if (isWriteBlockedLocked()) {
                val msg = writeBlockedMessageLocked("存在未完成的备份恢复回滚，请先完成恢复重试后再修改保留期限")
                publish(lastError = msg)
                return HistoryRetentionUpdateResult(
                    policy = settings.retentionPolicy,
                    purgedCount = 0,
                    failedDeleteCount = 0,
                    settingsSaved = false,
                    errorMessage = msg,
                )
            }
            var cancelHandle: SessionReviewRequestHandle? = null
            val now = nowProvider()
            val cutoff = policy.cutoffEpochMs(now)
            val expired = if (cutoff != null) sessions.filter { it.updatedAtEpochMs < cutoff } else emptyList()
            val expiredIds = expired.map { it.id }
            val expiredMockMap = LinkedHashMap<String, String>()
            var mockMutated = false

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
                    old.sourceMockSessionId.takeIf(String::isNotBlank)?.let { exactId ->
                        expiredMockMap[old.id] = exactId
                    }
                }
            }
            if (mockMutated) {
                recordingGeneration++
            }

            val nextTombstones = (settings.deletedSessionTombstones + expiredIds)
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            val nextPendingLegacy = (settings.pendingLegacyMockDeletes + expiredMockMap.values)
                .takeLastSet(HistoryLimits.MAX_TOMBSTONES)
            val remainingSessions = if (expiredIds.isEmpty()) sessions.toList() else sessions.filterNot { it.id in expiredIds }
            val nextActiveId = settings.activeLiveSessionId?.takeIf { id -> remainingSessions.any { it.id == id } }
            val nextSettings = settings.copy(
                retentionPolicy = policy,
                activeLiveSessionId = nextActiveId,
                deletedSessionTombstones = nextTombstones,
                pendingLegacyMockDeletes = nextPendingLegacy,
            )
            val nextCleanup = pendingCleanup.copy(
                pendingDeleteSessionIds = (pendingCleanup.pendingDeleteSessionIds + expiredIds)
                    .takeLastSet(HistoryLimits.MAX_TOMBSTONES),
                pendingDeleteExactMockIds = pendingCleanup.pendingDeleteExactMockIds + expiredMockMap,
                pendingRetentionPolicy = policy,
                pendingRetentionAppliedAtEpochMs = now,
            )

            // P1-2: Persist durable cleanup intent & settings BEFORE deleting any files!
            val intentSaved = runCatching { writePendingCleanup(nextCleanup) }.getOrDefault(false)
            val initialSettingsResult = store.saveSettings(nextSettings)
            val initialSettingsSaved = initialSettingsResult.isSuccess

            if (expired.isNotEmpty()) {
                sessions.removeAll { it.id in expiredIds }
                storeStateVersion++
            }
            settings = nextSettings
            pendingCleanup = nextCleanup

            if (!intentSaved && !initialSettingsSaved) {
                val errMsg = "无法持久化保留期限与过期清理意图，未虚报清理，请检查存储后重试：${initialSettingsResult.exceptionOrNull()?.message ?: "存储写入失败"}"
                publish(
                    reviewingSessionId = activeReviewSessionId,
                    lastError = errMsg,
                )
                return@synchronized HistoryRetentionUpdateResult(
                    policy = policy,
                    purgedCount = 0,
                    failedDeleteCount = expired.size,
                    settingsSaved = false,
                    errorMessage = errMsg,
                ) to cancelHandle
            }

            var purged = 0
            var failedDeletes = 0
            val succeededIds = LinkedHashSet<String>()
            val succeededLegacyMockIds = LinkedHashSet<String>()
            for (old in expired) {
                val fileRemoved = store.deleteSession(old.id)
                val exactMockId = old.sourceMockSessionId.takeIf(String::isNotBlank)
                val legacyRemoved = if (old.kind == InterviewSessionKind.MOCK) {
                    deleteLegacyMockSession(exactMockId, old.id)
                } else {
                    true
                }
                if (legacyRemoved && exactMockId != null) {
                    succeededLegacyMockIds.add(exactMockId)
                }
                if (fileRemoved && legacyRemoved) {
                    purged++
                    succeededIds.add(old.id)
                } else {
                    failedDeletes++
                }
            }

            var finalSettingsSaved = initialSettingsSaved
            var settingsSaveError: Throwable? = initialSettingsResult.exceptionOrNull()
            val cleanedSettings = if (succeededLegacyMockIds.isNotEmpty()) {
                settings.copy(pendingLegacyMockDeletes = settings.pendingLegacyMockDeletes - succeededLegacyMockIds)
            } else {
                settings
            }
            if (!initialSettingsSaved || cleanedSettings != settings) {
                val retrySave = store.saveSettings(cleanedSettings)
                if (retrySave.isSuccess) {
                    settings = cleanedSettings
                    finalSettingsSaved = true
                    settingsSaveError = null
                } else if (!initialSettingsSaved) {
                    settingsSaveError = retrySave.exceptionOrNull()
                }
            }

            val keepPendingRetention = !finalSettingsSaved
            val finalCleanup = pendingCleanup.copy(
                pendingDeleteSessionIds = pendingCleanup.pendingDeleteSessionIds - succeededIds,
                pendingDeleteExactMockIds = pendingCleanup.pendingDeleteExactMockIds - succeededIds,
                pendingRetentionPolicy = if (keepPendingRetention) policy else null,
                pendingRetentionAppliedAtEpochMs = if (keepPendingRetention) now else null,
            )
            pendingCleanup = finalCleanup
            runCatching { writePendingCleanup(finalCleanup) }

            val errorMsg = buildList {
                if (failedDeletes > 0) add("有 $failedDeletes 场过期记录未能完全删除本机文件，已持久屏蔽并支持重试")
                if (!finalSettingsSaved) add("保留期限设置写入失败（已通过独立清理保护生效，重启将优先清理）：${settingsSaveError?.message ?: "存储错误"}")
            }.takeIf { it.isNotEmpty() }?.joinToString("；")

            publish(
                reviewingSessionId = activeReviewSessionId,
                lastError = errorMsg,
            )
            HistoryRetentionUpdateResult(
                policy = policy,
                purgedCount = purged,
                failedDeleteCount = failedDeletes,
                settingsSaved = finalSettingsSaved,
                errorMessage = errorMsg,
            ) to cancelHandle
        }
        runCatching { handleToCancel?.cancel() }
        return result
    }

    /**
     * Safely retries an interrupted backup restore recovery / journal cleanup (P1-1).
     * Once recovery and journal cleanup succeed, reloads sessions consistently and re-enforces
     * tombstones, pending cleanup, and retention policies.
     */
    fun retryInterruptedRestoreRecovery(): Result<Int> = synchronized(lock) {
        val recovery = store.recoverInterruptedRestoreResult(writeCleanup = writePendingCleanup)
        if (!recovery.isClean) {
            restoreRecoveryPending = true
            val msg = recovery.errorMessage ?: "备份恢复回滚或日志清理仍未完成，请检查存储后重试"
            publish(lastError = msg)
            return Result.failure(IOException(msg))
        }
        // Load sessions BEFORE mutating in-memory settings/pending state. If the session files
        // still cannot be read, keep fail-closed state (restoreRecoveryPending + historyLoadFailed)
        // without mutating memory metadata or performing any destructive cleanup.
        val sessionsReload = runCatching { store.loadAllSessionsResult() }
            .getOrElse { error ->
                val msg = error.message?.takeIf(String::isNotBlank)
                    ?: "历史会话读取失败；已保留原始文件且未当作空场，请重试加载。"
                historyLoadFailed = true
                historyLoadErrorMessage = msg
                publish(lastError = msg)
                return Result.failure(IOException(msg))
            }
        if (sessionsReload.failed) {
            historyLoadFailed = true
            historyLoadErrorMessage = sessionsReload.errorMessage
                ?: "历史会话读取失败；已保留原始文件且未当作空场，请重试加载。"
            if (sessionsReload.sessions.isNotEmpty() || sessions.isEmpty()) {
                sessions = sessionsReload.sessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
            }
            publish(lastError = historyLoadErrorMessage)
            return Result.failure(IOException(historyLoadErrorMessage))
        }
        restoreRecoveryPending = false
        // Preserve any unpersisted fail-closed privacy OFF intents (from earlier dual write failures)
        // so reloading disk settings during recovery NEVER re-enables recording or transcript timeline.
        val preserveRecordingOff = recordingOffPersistPending
        val preserveTimelineOff = timelineOffPersistPending
        // Reload post-recovery settings and pendingCleanup so memory matches the committed/rolled-back state.
        val lockdownRecording = runCatching { readLockdownRecordingOff() }.getOrDefault(true)
        val lockdownTimeline = runCatching { readLockdownTimelineOff() }.getOrDefault(true)
        val reloadedSettingsResult = store.loadSettingsResult(
            lockdownRecordingOff = lockdownRecording || preserveRecordingOff,
            lockdownTimelineOff = lockdownTimeline || preserveTimelineOff,
        )
        settingsCorruptedOnLoad = reloadedSettingsResult.corrupted
        val effectiveRecordingEnabled = if (preserveRecordingOff) false else reloadedSettingsResult.settings.recordingEnabled
        val effectiveTimelineAuthorized = if (preserveTimelineOff) false else reloadedSettingsResult.settings.transcriptTimelineAuthorized
        if (preserveRecordingOff) {
            recordingGeneration++
            liveSessionEpoch++
            pendingLiveSessionId = null
        }
        if (preserveTimelineOff) {
            timelineGeneration++
        }
        settings = reloadedSettingsResult.settings.copy(
            recordingEnabled = effectiveRecordingEnabled,
            transcriptTimelineAuthorized = effectiveTimelineAuthorized,
            activeLiveSessionId = if (!effectiveRecordingEnabled) null else reloadedSettingsResult.settings.activeLiveSessionId,
        )
        pendingCleanup = runCatching { readPendingCleanup() }.getOrDefault(pendingCleanup)

        historyLoadFailed = false
        historyLoadErrorMessage = null
        val reloaded = sessionsReload.sessions.toMutableList()
        val tombstones = (settings.deletedSessionTombstones + pendingCleanup.pendingDeleteSessionIds).toMutableSet()
        val remainingPending = LinkedHashSet<String>()
        val remainingMockMap = LinkedHashMap<String, String>()
        val remainingLegacy = LinkedHashSet(settings.pendingLegacyMockDeletes)

        val byId = reloaded.associateBy { it.id }
        for (pendingId in pendingCleanup.pendingDeleteSessionIds) {
            val existing = byId[pendingId]
            val exactMockId = pendingCleanup.pendingDeleteExactMockIds[pendingId]
                ?: existing?.sourceMockSessionId?.takeIf(String::isNotBlank)
            val fileRemoved = store.deleteSession(pendingId)
            val isMock = existing?.kind == InterviewSessionKind.MOCK || pendingId.startsWith("mock-") || exactMockId != null
            val legacyRemoved = if (isMock) deleteLegacyMockSession(exactMockId, pendingId) else true
            if (!fileRemoved || !legacyRemoved) {
                remainingPending.add(pendingId)
                if (exactMockId != null) remainingMockMap[pendingId] = exactMockId
            } else if (exactMockId != null) {
                remainingLegacy.remove(exactMockId)
            }
            tombstones.add(pendingId)
        }

        val effectivePolicy = pendingCleanup.pendingRetentionPolicy ?: settings.retentionPolicy
        val effectiveNow = maxOf(nowProvider(), pendingCleanup.pendingRetentionAppliedAtEpochMs ?: 0L)
        val cutoff = effectivePolicy.cutoffEpochMs(effectiveNow)
        reloaded.removeAll { s ->
            val removeByTombstone = s.id in tombstones
            val removeByRetention = cutoff != null && s.updatedAtEpochMs < cutoff
            if (removeByTombstone || removeByRetention) {
                val fileRemoved = store.deleteSession(s.id)
                val exactMockId = s.sourceMockSessionId.takeIf(String::isNotBlank)
                val legacyRemoved = if (s.kind == InterviewSessionKind.MOCK) {
                    deleteLegacyMockSession(exactMockId, s.id)
                } else {
                    true
                }
                tombstones.add(s.id)
                if (!fileRemoved || !legacyRemoved) {
                    remainingPending.add(s.id)
                    if (exactMockId != null) remainingMockMap[s.id] = exactMockId
                    if (!legacyRemoved && exactMockId != null) remainingLegacy.add(exactMockId)
                }
                true
            } else {
                false
            }
        }

        val nextSettings = settings.copy(
            recordingEnabled = effectiveRecordingEnabled,
            transcriptTimelineAuthorized = effectiveTimelineAuthorized,
            retentionPolicy = effectivePolicy,
            activeLiveSessionId = if (!effectiveRecordingEnabled) {
                null
            } else {
                settings.activeLiveSessionId?.takeIf { id ->
                    reloaded.any { it.id == id && it.endedAtEpochMs == null }
                }
            },
            deletedSessionTombstones = tombstones.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingLegacyMockDeletes = remainingLegacy.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
        )
        val recLockdownOk = if (preserveRecordingOff) {
            runCatching { writeLockdownRecordingOff(true) }.getOrDefault(false)
        } else {
            true
        }
        val timelineLockdownOk = if (preserveTimelineOff) {
            runCatching { writeLockdownTimelineOff(true) }.getOrDefault(false)
        } else {
            true
        }
        val settingsSaved = if (!settingsCorruptedOnLoad) store.saveSettings(nextSettings).isSuccess else false
        if (preserveRecordingOff) {
            recordingOffPersistPending = !(settingsSaved && recLockdownOk)
        }
        if (preserveTimelineOff) {
            timelineOffPersistPending = !(settingsSaved && timelineLockdownOk)
        }
        settings = nextSettings
        val keepPendingRetention = pendingCleanup.pendingRetentionPolicy != null && !settingsSaved
        pendingCleanup = PendingHistoryCleanupState(
            pendingDeleteSessionIds = remainingPending.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingDeleteExactMockIds = remainingMockMap,
            pendingRetentionPolicy = if (keepPendingRetention) pendingCleanup.pendingRetentionPolicy else null,
            pendingRetentionAppliedAtEpochMs = if (keepPendingRetention) pendingCleanup.pendingRetentionAppliedAtEpochMs else null,
        )
        runCatching { writePendingCleanup(pendingCleanup) }

        sessions = reloaded.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
        storeStateVersion++
        val remainingErrors = buildList {
            if (remainingPending.isNotEmpty() || keepPendingRetention) {
                add("历史数据已恢复，但仍有待完成的清理任务，请点击重试清理")
            }
            if (recordingOffPersistPending || timelineOffPersistPending) {
                add("已保留关闭记录/转写时间线设置，但持久化仍未完成，请重试保存隐私关闭设置")
            }
        }
        publish(lastError = remainingErrors.takeIf { it.isNotEmpty() }?.joinToString("；"))
        Result.success(sessions.size)
    }

    /**
     * Retries reading history after an initialization/load failure WITHOUT treating the failure as an
     * empty history, without overwriting or deleting any preserved files, and reloads safely once readable.
     */
    fun retryLoadHistory(): Result<Int> = synchronized(lock) {
        val recovery = runCatching { store.recoverInterruptedRestoreResult(writeCleanup = writePendingCleanup) }
            .getOrElse { error ->
                val msg = error.message?.takeIf(String::isNotBlank) ?: "检查备份恢复日志失败，请重试"
                historyLoadFailed = true
                historyLoadErrorMessage = msg
                publish(lastError = msg)
                return Result.failure(IOException(msg))
            }
        if (!recovery.isClean) {
            restoreRecoveryPending = true
            val msg = recovery.errorMessage ?: "备份恢复回滚或日志清理仍未完成，请检查存储后重试"
            publish(lastError = msg)
            return Result.failure(IOException(msg))
        }
        if (restoreRecoveryPending) {
            // A real interrupted-restore recovery is pending: run the full verified recovery path.
            return retryInterruptedRestoreRecovery()
        }
        // Only history loading failed. Retry is strictly read-only on failure: no file is deleted,
        // no settings_v1.json is rewritten and no active-session pointer is rotated/mutated.
        val reload = runCatching { store.loadAllSessionsResult() }
            .getOrElse { error ->
                val msg = error.message?.takeIf(String::isNotBlank) ?: "历史会话读取失败；已保留原始文件，请重试加载。"
                historyLoadFailed = true
                historyLoadErrorMessage = msg
                publish(lastError = msg)
                return Result.failure(IOException(msg))
            }
        if (reload.failed) {
            val msg = reload.errorMessage ?: "历史会话读取失败；已保留原始文件，请重试加载。"
            historyLoadFailed = true
            historyLoadErrorMessage = msg
            // Preserve already loaded valid sessions when a retry listing fails; if this retry did
            // read a partial valid subset, surface that subset without dropping any preserved file.
            if (reload.sessions.isNotEmpty() || sessions.isEmpty()) {
                sessions = reload.sessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
            }
            publish(lastError = msg)
            return Result.failure(IOException(msg))
        }
        restoreRecoveryPending = false
        historyLoadFailed = false
        historyLoadErrorMessage = null
        val reloaded = reload.sessions.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
        // Restore the previously active live session using the same fallback/newer-session rules as
        // startup, without deleting or overwriting any session file. Tombstoned and already ended
        // sessions are never re-attached as active.
        val fallbackActivePointer = runCatching { readActiveLivePointerFallback() }.getOrNull()
        val loadTombstones = settings.deletedSessionTombstones + pendingCleanup.pendingDeleteSessionIds
        val candidateActiveId = when {
            fallbackActivePointer == ACTIVE_LIVE_POINTER_NONE -> null
            !fallbackActivePointer.isNullOrBlank() -> fallbackActivePointer
            else -> settings.activeLiveSessionId
        }
        val existingCandidateSession = candidateActiveId
            ?.takeIf { id -> id !in loadTombstones }
            ?.let { id ->
                reloaded.firstOrNull {
                    it.id == id && it.kind == InterviewSessionKind.LIVE && it.endedAtEpochMs == null
                }
            }
        val newerLiveOnDisk = if (fallbackActivePointer == null && existingCandidateSession != null) {
            reloaded
                .filter {
                    it.kind == InterviewSessionKind.LIVE &&
                        it.endedAtEpochMs == null &&
                        it.id !in loadTombstones &&
                        it.id != existingCandidateSession.id &&
                        (
                            it.startedAtEpochMs > existingCandidateSession.startedAtEpochMs ||
                                (it.startedAtEpochMs == existingCandidateSession.startedAtEpochMs &&
                                    it.updatedAtEpochMs > existingCandidateSession.updatedAtEpochMs)
                            )
                }
                .maxWithOrNull(compareBy<InterviewHistorySession> { it.startedAtEpochMs }.thenBy { it.updatedAtEpochMs })
        } else {
            null
        }
        val validActiveId = newerLiveOnDisk?.id ?: existingCandidateSession?.id
        var pointerSyncWarning: String? = null
        if (validActiveId != settings.activeLiveSessionId || fallbackActivePointer != null) {
            settings = settings.copy(activeLiveSessionId = validActiveId)
            if (!settingsCorruptedOnLoad) {
                val saved = store.saveSettings(settings)
                if (saved.isFailure) {
                    activeLivePointerPersistPending = true
                    pointerSyncWarning = saved.exceptionOrNull()?.message ?: "活跃场次指针保存失败，请重试"
                } else if (fallbackActivePointer != null) {
                    runCatching { writeActiveLivePointerFallback(null) }
                }
            }
        }
        sessions = reloaded
        storeStateVersion++
        publish(lastError = pointerSyncWarning)
        Result.success(sessions.size)
    }

    /**
     * Retries any pending single-session deletes, legacy mock deletes, or retention settings sync (P1-2).
     */
    fun retryPendingCleanup(): HistoryRetentionUpdateResult = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val msg = writeBlockedMessageLocked("存在未完成的备份恢复回滚，请先完成恢复重试")
            publish(lastError = msg)
            return HistoryRetentionUpdateResult(
                policy = settings.retentionPolicy,
                purgedCount = 0,
                failedDeleteCount = pendingCleanup.pendingDeleteSessionIds.size,
                settingsSaved = false,
                errorMessage = msg,
            )
        }
        val effectivePolicy = pendingCleanup.pendingRetentionPolicy ?: settings.retentionPolicy
        val effectiveNow = maxOf(nowProvider(), pendingCleanup.pendingRetentionAppliedAtEpochMs ?: 0L)
        val cutoff = effectivePolicy.cutoffEpochMs(effectiveNow)
        val extraExpired = if (cutoff != null) sessions.filter { it.updatedAtEpochMs < cutoff } else emptyList()

        val targetIds = LinkedHashSet<String>()
        targetIds.addAll(pendingCleanup.pendingDeleteSessionIds)
        extraExpired.forEach { targetIds.add(it.id) }

        val exactMockMap = LinkedHashMap(pendingCleanup.pendingDeleteExactMockIds)
        extraExpired.forEach { old ->
            if (old.kind == InterviewSessionKind.MOCK && old.sourceMockSessionId.isNotBlank()) {
                exactMockMap[old.id] = old.sourceMockSessionId
            }
        }
        settings.pendingLegacyMockDeletes.forEach { exactId ->
            val histId = mockSessionHistoryId(exactId)
            targetIds.add(histId)
            exactMockMap[histId] = exactId
        }

        var purged = 0
        var failed = 0
        val remainingIds = LinkedHashSet<String>()
        val remainingMockMap = LinkedHashMap<String, String>()
        val remainingLegacy = LinkedHashSet<String>()

        for (id in targetIds) {
            val exactMockId = exactMockMap[id]
            val isMock = id.startsWith("mock-") || exactMockId != null
            val fileRemoved = store.deleteSession(id)
            val legacyRemoved = if (isMock) deleteLegacyMockSession(exactMockId, id) else true
            if (fileRemoved && legacyRemoved) {
                purged++
            } else {
                failed++
                remainingIds.add(id)
                if (exactMockId != null) remainingMockMap[id] = exactMockId
                if (!legacyRemoved && exactMockId != null) remainingLegacy.add(exactMockId)
            }
        }

        if (extraExpired.isNotEmpty()) {
            val extraSet = extraExpired.map { it.id }.toSet()
            sessions.removeAll { it.id in extraSet }
            storeStateVersion++
        }

        val nextSettings = settings.copy(
            retentionPolicy = effectivePolicy,
            activeLiveSessionId = settings.activeLiveSessionId?.takeIf { id -> sessions.any { it.id == id } },
            deletedSessionTombstones = (settings.deletedSessionTombstones + targetIds).takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingLegacyMockDeletes = remainingLegacy.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
        )
        val saveRes = store.saveSettings(nextSettings)
        val settingsSaved = saveRes.isSuccess
        settings = nextSettings
        val keepPendingRetention = pendingCleanup.pendingRetentionPolicy != null && !settingsSaved
        pendingCleanup = PendingHistoryCleanupState(
            pendingDeleteSessionIds = remainingIds.takeLastSet(HistoryLimits.MAX_TOMBSTONES),
            pendingDeleteExactMockIds = remainingMockMap,
            pendingRetentionPolicy = if (keepPendingRetention) effectivePolicy else null,
            pendingRetentionAppliedAtEpochMs = if (keepPendingRetention) effectiveNow else null,
        )
        runCatching { writePendingCleanup(pendingCleanup) }

        val errorMsg = buildList {
            if (failed > 0) add("仍有 $failed 项历史或模拟记录清理失败，请再次重试")
            if (!settingsSaved) add("保存清理设置失败：${saveRes.exceptionOrNull()?.message ?: "存储错误"}")
        }.takeIf { it.isNotEmpty() }?.joinToString("；")

        publish(lastError = errorMsg)
        HistoryRetentionUpdateResult(
            policy = effectivePolicy,
            purgedCount = purged,
            failedDeleteCount = failed,
            settingsSaved = settingsSaved,
            errorMessage = errorMsg,
        )
    }

    fun search(query: String, kindFilter: InterviewSessionKind? = null): List<HistorySearchMatch> =
        synchronized(lock) {
            InterviewHistorySearch.search(sessions.toList(), query, kindFilter)
        }

    fun exportBackupJson(
        appVersion: String = BuildConfig.VERSION_NAME,
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
    ): String = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val msg = writeBlockedMessageLocked("存在未完成的备份恢复回滚，当前历史暂不可导出，请先完成恢复重试")
            publish(lastError = msg)
            throw IllegalStateException(msg)
        }
        InterviewHistoryBackupCodec.exportBackupJson(sessions.toList(), appVersion, nowProvider(), maxBytes)
    }

    /**
     * Atomically snapshots sessions and serializes the final UTF-8 backup payload, enforcing the exact
     * same 16 MiB UTF-8 byte cap as import so oversized backups fail BEFORE touching the output file (P1-3),
     * and refusing export while an interrupted restore recovery is pending (P2-5).
     */
    fun exportBackupPayload(
        appVersion: String = BuildConfig.VERSION_NAME,
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
    ): Result<Pair<ByteArray, Int>> = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            val err = IllegalStateException(writeBlockedMessageLocked("存在未完成的备份恢复回滚，当前历史暂不可导出，请先完成恢复重试"))
            publish(lastError = err.message)
            return Result.failure(err)
        }
        val snapshot = sessions.toList()
        InterviewHistoryBackupCodec.exportBackupBytes(snapshot, appVersion, nowProvider(), maxBytes)
            .map { bytes -> bytes to snapshot.size }
    }

    fun previewBackupRestore(
        rawBytes: ByteArray,
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
    ): Result<HistoryBackupPreview> = synchronized(lock) {
        if (isWriteBlockedLocked()) {
            return Result.failure(IllegalStateException(writeBlockedMessageLocked("存在未完成的备份恢复回滚，请先完成恢复重试后再导入备份")))
        }
        val effectiveRetention = pendingCleanup.pendingRetentionPolicy ?: settings.retentionPolicy
        InterviewHistoryBackupCodec.previewRestore(
            rawBytes = rawBytes,
            existingSessions = sessions.toList(),
            maxBytes = maxBytes,
            retentionPolicy = effectiveRetention,
            nowEpochMs = nowProvider(),
        ).map { preview -> preview.copy(baseStateVersion = storeStateVersion) }
    }

    /**
     * Commits a previously validated [HistoryBackupPreview] atomically and idempotently (HIS-09, P1-1, P1-3).
     * Journals sessions together with tombstones, legacy mock delete intents, and [PendingHistoryCleanupState]
     * inside `restore_in_progress` BEFORE mutating live state so failures never report success, never leave
     * partial state, never re-delete restored sessions on restart, and strictly enforces target retention policy.
     */
    fun applyBackupRestore(preview: HistoryBackupPreview): Result<HistoryRestoreOutcome> = synchronized(lock) {
        // P1-1: NEVER mutate tombstones or start a new restore while a prior interrupted restore journal exists!
        if (isWriteBlockedLocked()) {
            if (isRestoreBlockedLocked()) restoreRecoveryPending = true
            val err = IllegalStateException(
                writeBlockedMessageLocked("存在未完成的备份恢复日志，已拒绝新恢复并保留原始快照，请先完成恢复重试"),
            )
            publish(lastError = err.message)
            return Result.failure(err)
        }
        if (preview.baseStateVersion != storeStateVersion) {
            val err = IllegalStateException("历史记录在预览后已发生变化，请重新选择备份文件并确认恢复")
            publish(lastError = err.message)
            return Result.failure(err)
        }
        // P1 retention enforcement: never import, persist, display, or re-export sessions expired under target retention policy.
        val effectiveRetention = pendingCleanup.pendingRetentionPolicy ?: settings.retentionPolicy
        val retentionCutoff = effectiveRetention.cutoffEpochMs(nowProvider())
        val sessionsToWrite = preview.mergedSessions.filter { s ->
            s.id in preview.restoredSessionIds && (retentionCutoff == null || s.updatedAtEpochMs >= retentionCutoff)
        }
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

        val writtenSessionIds = sessionsToWrite.map { it.id }.toSet()
        val existingIds = sessions.map { it.id }.toSet()
        val actualAdded = sessionsToWrite.count { it.id !in existingIds }
        val actualMerged = sessionsToWrite.size - actualAdded

        val restoredExactMockIds = buildSet {
            sessionsToWrite.forEach { s ->
                s.sourceMockSessionId.takeIf(String::isNotBlank)?.let(::add)
            }
            writtenSessionIds.forEach { id ->
                pendingCleanup.pendingDeleteExactMockIds[id]?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val previousSettings = settings
        val previousCleanup = pendingCleanup
        val nextSettings = settings.copy(
            deletedSessionTombstones = settings.deletedSessionTombstones - writtenSessionIds,
            pendingLegacyMockDeletes = settings.pendingLegacyMockDeletes.filterNotTo(LinkedHashSet()) { exactId ->
                exactId in restoredExactMockIds || mockSessionHistoryId(exactId) in writtenSessionIds
            },
        )
        val nextCleanup = pendingCleanup.copy(
            pendingDeleteSessionIds = pendingCleanup.pendingDeleteSessionIds - writtenSessionIds,
            pendingDeleteExactMockIds = pendingCleanup.pendingDeleteExactMockIds - writtenSessionIds,
        )
        val settingsChanged = nextSettings != previousSettings
        val cleanupChanged = nextCleanup != previousCleanup
        val metadataTransition = if (settingsChanged || cleanupChanged) {
            RestoreMetadataTransition(
                previousSettings = previousSettings,
                nextSettings = nextSettings,
                previousCleanup = previousCleanup,
                nextCleanup = nextCleanup,
                writeCleanup = writePendingCleanup,
                settingsChanged = settingsChanged,
                cleanupChanged = cleanupChanged,
            )
        } else {
            null
        }

        val commitResult = store.commitMergedSessionsSafely(sessionsToWrite, metadataTransition)
        if (commitResult.isFailure) {
            val err = commitResult.exceptionOrNull() ?: IllegalStateException("恢复备份失败，原有数据未被修改")
            val committedCleanupPending = err is RestoreCommittedCleanupPendingException
            if (committedCleanupPending) {
                // Restore IS durably committed (ALL-NEW); sync in-memory settings/cleanup/sessions with committed state.
                restoreRecoveryPending = true
                if (settingsChanged) settings = nextSettings
                if (cleanupChanged) pendingCleanup = nextCleanup
                val currentById = sessions.associateBy { it.id }.toMutableMap()
                sessionsToWrite.forEach { currentById[it.id] = it }
                sessions = currentById.values.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
                storeStateVersion++
                publish(lastError = err.message)
                return Result.failure(err)
            }
            if (store.hasInterruptedRestore()) {
                restoreRecoveryPending = true
            }
            publish(lastError = err.message)
            return Result.failure(err)
        }

        // Apply committed metadata and ONLY the restored/merged sessions on top of current in-memory sessions.
        if (settingsChanged) settings = nextSettings
        if (cleanupChanged) pendingCleanup = nextCleanup
        val currentById = sessions.associateBy { it.id }.toMutableMap()
        sessionsToWrite.forEach { currentById[it.id] = it }
        sessions = currentById.values.sortedByDescending { it.updatedAtEpochMs }.toMutableList()
        storeStateVersion++
        publish(lastError = null)
        Result.success(
            HistoryRestoreOutcome(
                addedCount = actualAdded,
                mergedCount = actualMerged,
                unchangedCount = preview.unchangedCount,
                totalSessions = sessions.size,
            ),
        )
    }

    fun clearNotices() = synchronized(lock) {
        publish(lastNotice = null, lastError = null)
    }

    private fun reviewEvidenceDigest(session: InterviewHistorySession): List<String> =
        listOf("meta\u0000${session.company}\u0000${session.position}\u0000${session.round}") +
            turnsEvidenceDigest(session.turns)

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
        liveSessionEpoch = liveSessionEpoch,
        stateVersion = storeStateVersion,
        restoreRecoveryPending = restoreRecoveryPending || store.hasInterruptedRestore(),
        historyLoadFailed = historyLoadFailed,
        historyLoadError = historyLoadErrorMessage,
        pendingCleanupCount = pendingCleanup.pendingDeleteSessionIds.size +
            (if (pendingCleanup.pendingRetentionPolicy != null) 1 else 0),
        hasPendingPrivacySettingsSync = recordingOffPersistPending || timelineOffPersistPending,
        hasPendingActiveSessionSync = activeLivePointerPersistPending,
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
        private const val KEY_PENDING_CLEANUP_JSON = "pending_cleanup_v1"
        private const val KEY_PENDING_ACTIVE_LIVE_POINTER = "pending_active_live_pointer_v1"
        internal const val ACTIVE_LIVE_POINTER_NONE = "__NONE__"

        fun mockSessionHistoryId(mockId: String): String {
            val clean = mockId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64).ifBlank { "default" }
            return "mock-$clean"
        }

        internal fun encodePendingCleanup(state: PendingHistoryCleanupState): String = JSONObject().apply {
            put("pendingDeleteSessionIds", JSONArray(state.pendingDeleteSessionIds.take(HistoryLimits.MAX_TOMBSTONES)))
            val mockMap = JSONObject()
            state.pendingDeleteExactMockIds.forEach { (histId, exactMockId) ->
                if (HistoryLimits.isSafeId(histId) && exactMockId.isNotBlank()) {
                    mockMap.put(histId, exactMockId)
                }
            }
            put("pendingDeleteExactMockIds", mockMap)
            state.pendingRetentionPolicy?.let { put("pendingRetentionPolicy", it.wireValue) }
            state.pendingRetentionAppliedAtEpochMs?.let { put("pendingRetentionAppliedAtEpochMs", it) }
        }.toString()

        internal fun decodePendingCleanup(raw: String?): PendingHistoryCleanupState {
            if (raw.isNullOrBlank()) return PendingHistoryCleanupState()
            return runCatching {
                val root = JSONObject(raw)
                val ids = LinkedHashSet<String>()
                root.optJSONArray("pendingDeleteSessionIds")?.let { arr ->
                    for (i in 0 until minOf(arr.length(), HistoryLimits.MAX_TOMBSTONES)) {
                        val id = arr.optString(i, "").trim()
                        if (HistoryLimits.isSafeId(id)) ids.add(id)
                    }
                }
                val mockMap = LinkedHashMap<String, String>()
                root.optJSONObject("pendingDeleteExactMockIds")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = obj.optString(key, "").trim()
                        if (HistoryLimits.isSafeId(key) && value.isNotBlank()) {
                            mockMap[key] = value
                        }
                    }
                }
                val policyWire = root.optString("pendingRetentionPolicy", "").trim()
                val policy = if (policyWire.isNotEmpty()) HistoryRetentionPolicy.fromWire(policyWire) else null
                val appliedAt = if (root.has("pendingRetentionAppliedAtEpochMs") && !root.isNull("pendingRetentionAppliedAtEpochMs")) {
                    root.optLong("pendingRetentionAppliedAtEpochMs", 0L).takeIf { it > 0L }
                } else {
                    null
                }
                PendingHistoryCleanupState(
                    pendingDeleteSessionIds = ids,
                    pendingDeleteExactMockIds = mockMap,
                    pendingRetentionPolicy = policy,
                    pendingRetentionAppliedAtEpochMs = appliedAt,
                )
            }.getOrDefault(PendingHistoryCleanupState())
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
                readPendingCleanup = { decodePendingCleanup(lockdownPrefs.getString(KEY_PENDING_CLEANUP_JSON, null)) },
                writePendingCleanup = { state ->
                    runCatching {
                        val editor = lockdownPrefs.edit()
                        if (state.isEmpty) editor.remove(KEY_PENDING_CLEANUP_JSON)
                        else editor.putString(KEY_PENDING_CLEANUP_JSON, encodePendingCleanup(state))
                        editor.commit()
                    }.getOrDefault(false)
                },
                readActiveLivePointerFallback = { lockdownPrefs.getString(KEY_PENDING_ACTIVE_LIVE_POINTER, null) },
                writeActiveLivePointerFallback = { value ->
                    runCatching {
                        val editor = lockdownPrefs.edit()
                        if (value == null) editor.remove(KEY_PENDING_ACTIVE_LIVE_POINTER)
                        else editor.putString(KEY_PENDING_ACTIVE_LIVE_POINTER, value)
                        editor.commit()
                    }.getOrDefault(false)
                },
            )
        }

        private fun Set<String>.takeLastSet(limit: Int): Set<String> =
            if (size <= limit) toSet() else toList().takeLast(limit).toSet()
    }

    private data class ReviewLaunchSnapshot(
        val session: InterviewHistorySession,
        val reviewGen: Long,
        val recordingGen: Long,
        val digest: List<String>,
    )
}
