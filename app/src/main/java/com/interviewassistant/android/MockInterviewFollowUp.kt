package com.interviewassistant.android

import okhttp3.Call

/** Injectable network boundary for production follow-up requests; defaults to [MockInterviewAi]. */
internal fun interface MockInterviewFollowUpClient {
    fun generateFollowUp(
        credentials: Credentials,
        settings: MockInterviewSettings,
        parentQuestion: MockInterviewQuestion,
        candidateAnswer: String,
        context: MockInterviewContext,
        followUpId: String,
        onResult: (Result<MockInterviewQuestion>) -> Unit,
    ): Call
}

internal object MockInterviewAiFollowUpClient : MockInterviewFollowUpClient {
    override fun generateFollowUp(
        credentials: Credentials,
        settings: MockInterviewSettings,
        parentQuestion: MockInterviewQuestion,
        candidateAnswer: String,
        context: MockInterviewContext,
        followUpId: String,
        onResult: (Result<MockInterviewQuestion>) -> Unit,
    ): Call = MockInterviewAi.generateFollowUp(
        credentials, settings, parentQuestion, candidateAnswer, context, followUpId, onResult,
    )
}

/**
 * Identifies one adaptive follow-up request. [sessionId] and [rootId] form the de-duplication key;
 * [parentQuestionId] and [autoAdvance] are returned unchanged with the callback so late or
 * out-of-order completions are always attributed to the root that requested them.
 */
internal data class MockInterviewFollowUpRequest(
    val sessionId: String,
    val rootId: String,
    val parentQuestionId: String,
    val autoAdvance: Boolean,
    /**
     * Exact answer text used to build this request. Null is kept only for legacy callers/tests;
     * production requests always snapshot the answer so stale callbacks can be rejected even if
     * a cancellation edge is missed.
     */
    val answerSnapshot: String? = null,
)

/**
 * Tracks adaptive follow-up requests per (session, root question).
 *
 * Guarantees:
 * - Different roots can be in flight concurrently and may complete in any order.
 * - At most one in-flight request exists per root; a duplicate start is rejected.
 * - Every completion, failure, synchronous throw, or cancellation removes its own entry.
 * - [cancelAll] invalidates every in-flight request (session switch / cancel / evaluate) and
 *   cancels every underlying OkHttp call; callbacks delivered afterwards are ignored.
 *
 * All state transitions are expected on the main thread. Callbacks are marshalled through [post]
 * (the ViewModel wires this to the main Looper) so state is always mutated on the same thread.
 */
internal class MockInterviewFollowUpCoordinator(
    private val post: (() -> Unit) -> Unit = { it() },
) {
    private class Entry(
        val request: MockInterviewFollowUpRequest,
        val epoch: Long,
    ) {
        var call: Call? = null
        var completed: Boolean = false
    }

    private val pending = mutableMapOf<String, Entry>()
    private var epoch = 0L

    val activeCount: Int
        get() = pending.size

    fun pendingRequest(sessionId: String, rootId: String): MockInterviewFollowUpRequest? =
        pending[key(sessionId, rootId)]?.request

    fun isPending(sessionId: String, rootId: String): Boolean =
        pending.containsKey(key(sessionId, rootId))

    /**
     * Cancels only the request for [sessionId]/[rootId] (optionally restricted to
     * [parentQuestionId]). Late callbacks from the canceled entry are ignored by [deliver],
     * while other roots stay active and a replacement request for the same key gets a fresh
     * entry identity.
     */
    fun cancel(sessionId: String, rootId: String, parentQuestionId: String? = null): Boolean {
        val key = key(sessionId, rootId)
        val entry = pending[key] ?: return false
        if (parentQuestionId != null && entry.request.parentQuestionId != parentQuestionId) return false
        pending.remove(key)
        entry.completed = true
        val call = entry.call
        entry.call = null
        if (call != null) runCatching { call.cancel() }
        return true
    }

    /**
     * Starts a follow-up request unless one is already pending for the same session and root.
     * Returns false when rejected as a duplicate.
     */
    fun start(
        request: MockInterviewFollowUpRequest,
        submit: ((Result<MockInterviewQuestion>) -> Unit) -> Call,
        onSuccess: (MockInterviewFollowUpRequest, MockInterviewQuestion) -> Unit,
        onFailure: (MockInterviewFollowUpRequest, Throwable) -> Unit,
    ): Boolean {
        val key = key(request.sessionId, request.rootId)
        if (pending.containsKey(key)) return false
        val entry = Entry(request, epoch)
        pending[key] = entry
        val callback: (Result<MockInterviewQuestion>) -> Unit = { result ->
            post { deliver(key, entry, result, onSuccess, onFailure) }
        }
        val call = try {
            submit(callback)
        } catch (failure: Throwable) {
            post { deliver(key, entry, Result.failure(failure), onSuccess, onFailure) }
            return true
        }
        // If the callback completed synchronously or cancelAll ran while submit was executing,
        // the entry is already gone; cancel the returned call so it cannot keep running.
        if (pending[key] === entry && !entry.completed) {
            entry.call = call
        } else {
            runCatching { call.cancel() }
        }
        return true
    }

    private fun deliver(
        key: String,
        entry: Entry,
        result: Result<MockInterviewQuestion>,
        onSuccess: (MockInterviewFollowUpRequest, MockInterviewQuestion) -> Unit,
        onFailure: (MockInterviewFollowUpRequest, Throwable) -> Unit,
    ) {
        if (pending[key] !== entry || entry.epoch != epoch || entry.completed) return
        entry.completed = true
        entry.call = null
        pending.remove(key)
        result.fold(
            onSuccess = { onSuccess(entry.request, it) },
            onFailure = { onFailure(entry.request, it) },
        )
    }

    /** Cancels and removes every in-flight follow-up request. Late callbacks become no-ops. */
    fun cancelAll() {
        epoch++
        val entries = pending.values.toList()
        pending.clear()
        entries.forEach { entry ->
            entry.completed = true
            val call = entry.call
            entry.call = null
            if (call != null) runCatching { call.cancel() }
        }
    }

    private companion object {
        fun key(sessionId: String, rootId: String): String = "$sessionId\u0000$rootId"
    }
}
