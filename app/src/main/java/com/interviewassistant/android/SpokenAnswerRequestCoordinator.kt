package com.interviewassistant.android

import okhttp3.Call
import okhttp3.OkHttpClient

/**
 * Production owner of the spoken-question answer request lifecycle (LIVE-05/07/08/10).
 *
 * Extracted from [InterviewViewModel] so the real online request boundary can be exercised by
 * JVM regression tests through [requestAnswer]'s injectable OkHttp client:
 * - the active question/revision and request gate token,
 * - creation/retry/cancellation of the [OralRequestRecord],
 * - accepting only the latest request's completion/failure,
 * - forgetting the failed dispatch dedup key so the interviewer may repeat the question.
 *
 * It never performs local ASR correction and never issues a request by itself: only an explicit
 * user-authorized online answer calls [requestAnswer]. Local transcription and local term
 * correction stay completely offline.
 */
internal class SpokenAnswerRequestCoordinator(
    private val session: SpokenQuestionSession,
    private val dispatcher: TranscriptQuestionDispatcher,
    private val gate: AnswerRequestGate = AnswerRequestGate(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class Started(
        val gateId: Long,
        val questionId: Long?,
        val revision: Int,
        val requestId: Long?,
    )

    var activeQuestionId: Long? = null
        private set
    var activeRevision: Int = 1
        private set
    var activeRequestId: Long? = null
        private set
    var activeDedupKey: String? = null
        private set

    fun begin(
        candidateQuestionId: Long?,
        revision: Int,
        preservePartial: Boolean,
        dispatchedDedupKey: String?,
    ): Started {
        val gateId = gate.begin()
        val oralRequest = if (candidateQuestionId != null) {
            val now = nowMs()
            session.supersedeOtherPending(candidateQuestionId, now)
            if (preservePartial && session.recordFor(candidateQuestionId)?.status == OralQuestionStatus.FAILED) {
                session.retryAnswerRequest(candidateQuestionId, now)
                    ?: session.beginAnswerRequest(candidateQuestionId, revision, now)
            } else {
                session.beginAnswerRequest(candidateQuestionId, revision, now)
            }
        } else null
        val effectiveQuestionId = if (oralRequest != null) candidateQuestionId else null
        activeQuestionId = effectiveQuestionId
        activeRevision = revision
        activeRequestId = oralRequest?.id
        activeDedupKey = dispatchedDedupKey
        return Started(gateId, effectiveQuestionId, revision, oralRequest?.id)
    }

    fun isCurrent(gateId: Long): Boolean = gate.isCurrent(gateId)

    fun publishIfCurrent(gateId: Long, publish: () -> Unit): Boolean =
        gate.publishIfCurrent(gateId, publish)

    fun invalidate() = gate.invalidate()

    /** Updates the active question/revision when speech actions change the displayed question. */
    fun setActiveQuestion(questionId: Long, revision: Int) {
        activeQuestionId = questionId
        activeRevision = revision
        activeRequestId = null
    }

    fun appendAnswerChunk(questionId: Long, revision: Int, text: String): Boolean =
        session.appendAnswerChunk(questionId, revision, text)

    fun updateQuestionTranslation(questionId: Long, revision: Int, translation: String): Boolean =
        session.updateQuestionTranslation(questionId, revision, translation)

    fun updateAnswerChinese(questionId: Long, revision: Int, text: String): Boolean =
        session.updateAnswerChinese(questionId, revision, text)

    /**
     * Completes the active oral request only when [gateId] is still current. A stale/late
     * completion is rejected by the session (marked STALE) and never clears the newer request.
     */
    fun complete(
        gateId: Long,
        requestId: Long?,
        answer: String,
        answerChinese: String = "",
        usage: OralUsage? = null,
    ): Boolean {
        if (!gate.isCurrent(gateId)) return false
        val accepted = if (requestId == null) {
            true
        } else {
            session.completeAnswerRequest(
                requestId = requestId,
                answer = answer,
                nowMs = nowMs(),
                usage = usage,
                answerChinese = answerChinese,
            )
        }
        activeRequestId = null
        return accepted
    }

    /**
     * LIVE-14: completes the single authorized answer request with a model "not a question" marker.
     * The current record is marked SKIPPED (no answer/history is kept); stale results are rejected.
     */
    fun skip(
        gateId: Long,
        requestId: Long?,
        reason: String = "model_non_question",
    ): Boolean {
        if (!gate.isCurrent(gateId)) return false
        val accepted = if (requestId == null) {
            activeQuestionId?.let { session.skipActiveQuestion(it, nowMs(), reason) } ?: true
        } else {
            session.skipAnswerRequest(requestId = requestId, nowMs = nowMs(), reason = reason)
        }
        activeRequestId = null
        return accepted
    }

    /**
     * Propagates a real network timeout/failure into the spoken question state. Only the current
     * gate may fail; a late failure from an older question is ignored.
     */
    fun fail(gateId: Long, dispatchedDedupKey: String?, error: String): Boolean {
        if (!gate.isCurrent(gateId)) return false
        dispatcher.onAnswerFailed(dispatchedDedupKey)
        activeRequestId?.let { rid -> session.failAnswerRequest(rid, error, nowMs()) }
        activeRequestId = null
        return true
    }

    /** Cancels the active request (e.g. new question/cancel/stop) and clears its id. */
    fun cancelActiveRequest(nowMs: Long = nowMs()) {
        activeRequestId?.let { rid -> session.cancelAnswerRequest(rid, nowMs) }
        activeRequestId = null
    }

    fun clearActiveRequest() {
        activeRequestId = null
    }

    fun clearDedupKey() {
        activeDedupKey = null
    }

    fun reset() {
        activeQuestionId = null
        activeRevision = 1
        activeRequestId = null
        activeDedupKey = null
    }

    /**
     * The only network boundary for spoken answers. Used by InterviewViewModel's default
     * requester; tests inject a fake OkHttp interceptor through [requestClient].
     */
    fun requestAnswer(
        credentials: Credentials,
        systemPrompt: String,
        question: String,
        onToken: (String) -> Unit,
        onDone: (String?) -> Unit,
        requestClient: OkHttpClient = InterviewNetwork.client,
        maxRetries: Int = 2,
        retryBaseDelayMs: Long = 800L,
        onRetry: ((retryAttempt: Int, maxRetries: Int, errorClass: String) -> Unit)? = null,
        beforeAttempt: ((attemptIndex: Int) -> String?)? = null,
        attemptSendLock: Any? = null,
    ): Call = InterviewNetwork.requestAnswer(
        credentials = credentials,
        system = systemPrompt,
        question = question,
        purpose = AnswerPurpose.INTERVIEW,
        onToken = onToken,
        onDone = onDone,
        requestClient = requestClient,
        maxRetries = maxRetries,
        retryBaseDelayMs = retryBaseDelayMs,
        onRetry = onRetry,
        beforeAttempt = beforeAttempt,
        attemptSendLock = attemptSendLock,
    )
}
