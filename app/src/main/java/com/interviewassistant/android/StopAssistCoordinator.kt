package com.interviewassistant.android

/**
 * Pure, deterministic state machine for the asynchronous "停止辅助" handshake.
 *
 * The ViewModel never archives a live session immediately after dispatching the stop request.
 * Instead it waits for the capture service to confirm that capture/transcription stopped for the
 * exact session/epoch that initiated the stop, then flushes the last valid transcript callbacks
 * and only then archives the session. All transitions here are serialized so repeated taps,
 * delayed replies, timeout scheduling races and the next session cannot archive or resurrect the
 * wrong session.
 */
internal enum class StopAssistConfirmationResult {
    ACCEPTED,
    IGNORED_NO_PENDING,
    IGNORED_STALE_REQUEST,
    IGNORED_SESSION_MISMATCH,
    IGNORED_ALREADY_CONFIRMED,
}

internal enum class StopAssistTimeoutResult {
    MARKED_FAILED,
    IGNORED_NOT_CURRENT,
    IGNORED_NOT_DUE,
    IGNORED_ALREADY_CONFIRMED,
}

internal sealed interface StopAssistStartDecision {
    data class SendRequest(
        val requestId: Long,
        val sessionId: String?,
        val sessionEpoch: Long,
        val stopRequestedAtEpochMs: Long,
        val deadlineEpochMs: Long,
    ) : StopAssistStartDecision

    data class AlreadyWaiting(
        val requestId: Long,
        val sessionId: String?,
        val sessionEpoch: Long,
        val stopRequestedAtEpochMs: Long,
    ) : StopAssistStartDecision

    data class AlreadyConfirmedRetryArchive(
        val requestId: Long,
        val sessionId: String?,
        val sessionEpoch: Long,
        val stopRequestedAtEpochMs: Long,
    ) : StopAssistStartDecision
}

internal data class StopAssistSnapshot(
    val requestId: Long? = null,
    val sessionId: String? = null,
    val sessionEpoch: Long? = null,
    val stopRequestedAtEpochMs: Long? = null,
    val awaitingConfirmation: Boolean = false,
    val confirmed: Boolean = false,
    val deadlineEpochMs: Long? = null,
)

internal class StopAssistCoordinator(
    private val clock: () -> Long = System::currentTimeMillis,
    private val confirmationTimeoutMs: Long = 3_000L,
) {
    init {
        require(confirmationTimeoutMs > 0L) { "confirmationTimeoutMs must be positive" }
    }

    private data class Target(
        val sessionId: String?,
        val sessionEpoch: Long,
        val stopRequestedAtEpochMs: Long,
    )

    private var target: Target? = null
    private var waitingRequestId: Long? = null
    private var confirmedRequestId: Long? = null
    private var deadlineEpochMs: Long = 0L
    private var nextRequestId: Long = 0L
    private var generation: Long = 0L

    @Synchronized
    fun beginStop(sessionId: String?, sessionEpoch: Long): StopAssistStartDecision {
        val existing = target
        if (existing != null && existing.sessionId == sessionId && existing.sessionEpoch == sessionEpoch) {
            val confirmedId = confirmedRequestId
            if (confirmedId != null) {
                // The service already confirmed stop for this session. Retrying must only finish
                // the pending flush/archive, never send a second stop or mint a new request token.
                return StopAssistStartDecision.AlreadyConfirmedRetryArchive(
                    requestId = confirmedId,
                    sessionId = existing.sessionId,
                    sessionEpoch = existing.sessionEpoch,
                    stopRequestedAtEpochMs = existing.stopRequestedAtEpochMs,
                )
            }
            val waiting = waitingRequestId
            if (waiting != null) {
                return StopAssistStartDecision.AlreadyWaiting(
                    requestId = waiting,
                    sessionId = existing.sessionId,
                    sessionEpoch = existing.sessionEpoch,
                    stopRequestedAtEpochMs = existing.stopRequestedAtEpochMs,
                )
            }
            // Previous confirmation attempt timed out or failed to deliver: resend under a NEW
            // request id while preserving the exact same session identity/stop timestamp.
            return sendRequestLocked(existing)
        }
        // New stop target (or the caller switched sessions). Invalidate the previous target so any
        // late reply from an old session/request can never match again.
        generation++
        val newTarget = Target(
            sessionId = sessionId,
            sessionEpoch = sessionEpoch,
            stopRequestedAtEpochMs = clock(),
        )
        target = newTarget
        confirmedRequestId = null
        waitingRequestId = null
        return sendRequestLocked(newTarget)
    }

    /**
     * Retries the pending stop operation: coalesces while a confirmation is in flight, retries
     * archive only when already confirmed, or resends confirmation under a fresh request id after
     * a timeout/delivery failure. Returns null when there is nothing pending.
     */
    @Synchronized
    fun retryPending(): StopAssistStartDecision? {
        val current = target ?: return null
        val confirmedId = confirmedRequestId
        if (confirmedId != null) {
            return StopAssistStartDecision.AlreadyConfirmedRetryArchive(
                requestId = confirmedId,
                sessionId = current.sessionId,
                sessionEpoch = current.sessionEpoch,
                stopRequestedAtEpochMs = current.stopRequestedAtEpochMs,
            )
        }
        val waiting = waitingRequestId
        if (waiting != null) {
            return StopAssistStartDecision.AlreadyWaiting(
                requestId = waiting,
                sessionId = current.sessionId,
                sessionEpoch = current.sessionEpoch,
                stopRequestedAtEpochMs = current.stopRequestedAtEpochMs,
            )
        }
        return sendRequestLocked(current)
    }

    private fun sendRequestLocked(current: Target): StopAssistStartDecision.SendRequest {
        val id = ++nextRequestId
        waitingRequestId = id
        confirmedRequestId = null
        val now = clock()
        deadlineEpochMs = now + confirmationTimeoutMs
        return StopAssistStartDecision.SendRequest(
            requestId = id,
            sessionId = current.sessionId,
            sessionEpoch = current.sessionEpoch,
            stopRequestedAtEpochMs = current.stopRequestedAtEpochMs,
            deadlineEpochMs = deadlineEpochMs,
        )
    }

    @Synchronized
    fun onServiceConfirmation(
        requestId: Long,
        sessionId: String?,
        sessionEpoch: Long,
    ): StopAssistConfirmationResult {
        val current = target ?: return StopAssistConfirmationResult.IGNORED_NO_PENDING
        if (confirmedRequestId != null) {
            return if (confirmedRequestId == requestId) {
                StopAssistConfirmationResult.IGNORED_ALREADY_CONFIRMED
            } else {
                StopAssistConfirmationResult.IGNORED_STALE_REQUEST
            }
        }
        if (waitingRequestId != requestId) {
            return StopAssistConfirmationResult.IGNORED_STALE_REQUEST
        }
        if (current.sessionId != sessionId || current.sessionEpoch != sessionEpoch) {
            // A mismatched reply is never allowed to confirm a different session; keep waiting
            // for the real reply or bounded timeout for the exact bound session.
            return StopAssistConfirmationResult.IGNORED_SESSION_MISMATCH
        }
        waitingRequestId = null
        confirmedRequestId = requestId
        deadlineEpochMs = 0L
        return StopAssistConfirmationResult.ACCEPTED
    }

    @Synchronized
    fun onServiceRejected(requestId: Long): StopAssistTimeoutResult {
        if (confirmedRequestId != null) {
            return if (confirmedRequestId == requestId) {
                StopAssistTimeoutResult.IGNORED_ALREADY_CONFIRMED
            } else {
                StopAssistTimeoutResult.IGNORED_NOT_CURRENT
            }
        }
        if (waitingRequestId != requestId) return StopAssistTimeoutResult.IGNORED_NOT_CURRENT
        waitingRequestId = null
        deadlineEpochMs = 0L
        return StopAssistTimeoutResult.MARKED_FAILED
    }

    @Synchronized
    fun onDeliveryFailure(requestId: Long): StopAssistTimeoutResult =
        onServiceRejected(requestId)

    @Synchronized
    fun onTimeout(requestId: Long): StopAssistTimeoutResult {
        if (confirmedRequestId != null) {
            return if (confirmedRequestId == requestId) {
                StopAssistTimeoutResult.IGNORED_ALREADY_CONFIRMED
            } else {
                StopAssistTimeoutResult.IGNORED_NOT_CURRENT
            }
        }
        if (waitingRequestId != requestId) return StopAssistTimeoutResult.IGNORED_NOT_CURRENT
        if (clock() < deadlineEpochMs) return StopAssistTimeoutResult.IGNORED_NOT_DUE
        waitingRequestId = null
        deadlineEpochMs = 0L
        return StopAssistTimeoutResult.MARKED_FAILED
    }

    /**
     * True only for the exact request/target that received a matching service confirmation and
     * has not been invalidated by a timeout, session switch, or another stop request.
     */
    @Synchronized
    fun canFlushAndArchive(requestId: Long, sessionId: String?, sessionEpoch: Long): Boolean {
        val current = target ?: return false
        return confirmedRequestId == requestId &&
            current.sessionId == sessionId &&
            current.sessionEpoch == sessionEpoch
    }

    @Synchronized
    fun canArchiveConfirmed(requestId: Long): Boolean =
        target != null && confirmedRequestId == requestId

    @Synchronized
    fun onArchiveSuccess(requestId: Long): Boolean {
        if (target == null || confirmedRequestId != requestId) return false
        generation++
        target = null
        waitingRequestId = null
        confirmedRequestId = null
        deadlineEpochMs = 0L
        return true
    }

    /** Invalidates any pending stop (e.g. new session/reset/controller switch). */
    @Synchronized
    fun invalidate(): Long {
        val changed = if (target != null || waitingRequestId != null || confirmedRequestId != null) {
            generation += 1L
            1L
        } else {
            0L
        }
        target = null
        waitingRequestId = null
        confirmedRequestId = null
        deadlineEpochMs = 0L
        return changed
    }

    @Synchronized
    fun snapshot(): StopAssistSnapshot {
        val current = target
        return StopAssistSnapshot(
            requestId = confirmedRequestId ?: waitingRequestId,
            sessionId = current?.sessionId,
            sessionEpoch = current?.sessionEpoch,
            stopRequestedAtEpochMs = current?.stopRequestedAtEpochMs,
            awaitingConfirmation = waitingRequestId != null && confirmedRequestId == null,
            confirmed = confirmedRequestId != null,
            deadlineEpochMs = deadlineEpochMs.takeIf { it > 0L },
        )
    }

    @Synchronized
    internal fun generationForTest(): Long = generation
}
