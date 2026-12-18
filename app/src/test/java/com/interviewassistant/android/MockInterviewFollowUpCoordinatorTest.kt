package com.interviewassistant.android

import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import okhttp3.Callback
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MockInterviewFollowUpCoordinatorTest {

    private class FakeCall(private val onCancel: () -> Unit = {}) : Call {
        var canceled = false
            private set

        override fun request(): Request = Request.Builder().url("https://example.invalid/follow-up").build()
        override fun execute(): Response = error("unused in test")
        override fun enqueue(responseCallback: Callback) = error("unused in test")
        override fun cancel() {
            canceled = true
            onCancel()
        }
        override fun isExecuted(): Boolean = false
        override fun isCanceled(): Boolean = canceled
        override fun timeout(): Timeout = Timeout()
        override fun clone(): Call = FakeCall(onCancel)
    }

    private class Harness(
        private val cancelHook: (Harness, String) -> Unit = { _, _ -> },
    ) {
        val queued = ArrayDeque<() -> Unit>()
        val coordinator = MockInterviewFollowUpCoordinator { queued.addLast(it) }
        val callbacks = mutableMapOf<String, (Result<MockInterviewQuestion>) -> Unit>()
        val calls = mutableMapOf<String, FakeCall>()
        val successes = mutableListOf<Pair<MockInterviewFollowUpRequest, MockInterviewQuestion>>()
        val failures = mutableListOf<Pair<MockInterviewFollowUpRequest, Throwable>>()
        var submitInvocations = 0

        fun start(
            rootId: String,
            sessionId: String = "session-1",
            parentQuestionId: String = rootId,
            autoAdvance: Boolean = false,
        ): Boolean {
            val request = MockInterviewFollowUpRequest(
                sessionId = sessionId,
                rootId = rootId,
                parentQuestionId = parentQuestionId,
                autoAdvance = autoAdvance,
            )
            return coordinator.start(
                request = request,
                submit = { callback ->
                    submitInvocations++
                    callbacks[rootId] = callback
                    FakeCall { cancelHook(this, rootId) }.also { calls[rootId] = it }
                },
                onSuccess = { requestMeta, question -> successes += requestMeta to question },
                onFailure = { requestMeta, error -> failures += requestMeta to error },
            )
        }

        fun complete(rootId: String, text: String = "Question for $rootId") {
            callbacks.getValue(rootId)(Result.success(question(rootId, text)))
        }

        fun fail(rootId: String, message: String = "network down") {
            callbacks.getValue(rootId)(Result.failure(IOException(message)))
        }

        fun drain() {
            while (queued.isNotEmpty()) queued.removeFirst().invoke()
        }

        fun question(id: String, text: String): MockInterviewQuestion =
            MockInterviewQuestion(id, text, "technical")
    }

    @Test
    fun differentRootsRunConcurrentlyAndOutOfOrderCallbacksKeepTheirOwnRootAttribution() {
        val h = Harness()
        assertTrue(h.start("q1", parentQuestionId = "q1"))
        assertTrue(h.start("q2", parentQuestionId = "q2"))
        assertEquals(2, h.coordinator.activeCount)
        assertEquals(2, h.submitInvocations)
        assertTrue(h.coordinator.isPending("session-1", "q1"))
        assertTrue(h.coordinator.isPending("session-1", "q2"))

        // Q2 returns first while Q1 is still in flight.
        h.complete("q2", "Follow up on Q2")
        h.drain()
        assertEquals(1, h.successes.size)
        assertEquals("q2", h.successes.single().first.rootId)
        assertEquals("q2", h.successes.single().first.parentQuestionId)
        assertEquals("Follow up on Q2", h.successes.single().second.text)
        assertEquals(1, h.coordinator.activeCount)
        assertFalse(h.coordinator.isPending("session-1", "q2"))
        assertTrue(h.coordinator.isPending("session-1", "q1"))

        // Q1 arrives late; it must still be delivered instead of being dropped by a global generation.
        h.complete("q1", "Follow up on Q1")
        h.drain()
        assertEquals(2, h.successes.size)
        assertEquals(listOf("q2", "q1"), h.successes.map { it.first.rootId })
        assertEquals(listOf("Q2", "Q1"), h.successes.map { it.second.text.substringAfter("on ") })
        assertEquals("q1", h.successes.last().first.parentQuestionId)
        assertEquals(0, h.coordinator.activeCount)
        assertFalse(h.coordinator.isPending("session-1", "q1"))
        assertEquals(0, h.failures.size)
        assertFalse(h.calls.getValue("q1").canceled)
        assertFalse(h.calls.getValue("q2").canceled)

        // Each root can request another follow-up afterwards (pressure chains are bounded elsewhere).
        assertTrue(h.start("q1"))
        assertEquals(1, h.coordinator.activeCount)
        assertEquals(3, h.submitInvocations)
    }

    @Test
    fun sameRootDuplicateIsRejectedAndCompletionCleansUpExactlyOnce() {
        val h = Harness()
        assertTrue(h.start("q1"))
        assertFalse(h.start("q1"))
        assertEquals(1, h.submitInvocations)
        assertEquals(1, h.coordinator.activeCount)

        // Invoking the callback twice (duplicate network callback) must deliver only once.
        h.callbacks.getValue("q1")(Result.success(h.question("f1", "One follow-up")))
        h.callbacks.getValue("q1")(Result.success(h.question("f1-dup", "Duplicate callback")))
        h.drain()
        assertEquals(1, h.successes.size)
        assertEquals("One follow-up", h.successes.single().second.text)
        assertEquals(0, h.coordinator.activeCount)
        assertFalse(h.coordinator.isPending("session-1", "q1"))

        // After cleanup the same root can start a new request.
        assertTrue(h.start("q1"))
        assertEquals(2, h.submitInvocations)
        h.complete("q1", "Second follow-up")
        h.drain()
        assertEquals(2, h.successes.size)
        assertEquals("Second follow-up", h.successes.last().second.text)
    }

    @Test
    fun failureAndSynchronousSubmitThrowBothCleanUpAndAllowRetry() {
        val h = Harness()
        assertTrue(h.start("q1"))
        h.fail("q1", "timeout")
        h.drain()
        assertEquals(1, h.failures.size)
        assertEquals("q1", h.failures.single().first.rootId)
        assertEquals("timeout", h.failures.single().second.message)
        assertEquals(0, h.successes.size)
        assertEquals(0, h.coordinator.activeCount)
        assertFalse(h.coordinator.isPending("session-1", "q1"))
        // Late success after a failed callback is ignored.
        h.complete("q1", "late success")
        h.drain()
        assertEquals(0, h.successes.size)

        val request = MockInterviewFollowUpRequest("session-1", "q2", "q2", autoAdvance = true)
        var failed = false
        val accepted = h.coordinator.start(
            request = request,
            submit = { throw IllegalStateException("provider missing") },
            onSuccess = { _, _ -> failed = true },
            onFailure = { meta, error ->
                failed = true
                assertEquals("q2", meta.rootId)
                assertTrue(meta.autoAdvance)
                assertEquals("provider missing", error.message)
            },
        )
        assertTrue(accepted)
        // Failure delivery is marshalled to the main post queue; until drained the key stays reserved.
        assertEquals(1, h.coordinator.activeCount)
        assertTrue(h.coordinator.isPending("session-1", "q2"))
        h.drain()
        assertTrue(failed)
        assertEquals(0, h.coordinator.activeCount)
        assertTrue(h.start("q2"))
        h.complete("q2")
        h.drain()
        assertEquals(1, h.successes.count { it.first.rootId == "q2" })
    }

    @Test
    fun cancelInvalidatesOnlyTargetRootAndReplacementRequestRejectsOldCallbacks() {
        val h = Harness()
        assertTrue(h.start("q1"))
        assertTrue(h.start("q2"))
        val oldQ1Callback = h.callbacks.getValue("q1")
        val q1Call = h.calls.getValue("q1")
        val q2Call = h.calls.getValue("q2")

        // Parent mismatch does not cancel the pending request.
        assertFalse(h.coordinator.cancel("session-1", "q1", "other-parent"))
        assertFalse(q1Call.canceled)
        assertEquals(2, h.coordinator.activeCount)

        assertTrue(h.coordinator.cancel("session-1", "q1", "q1"))
        assertTrue(q1Call.canceled)
        assertFalse(q2Call.canceled)
        assertFalse(h.coordinator.isPending("session-1", "q1"))
        assertTrue(h.coordinator.isPending("session-1", "q2"))
        assertEquals(1, h.coordinator.activeCount)

        // Negative callback delivered synchronously from cancel() is ignored.
        h.drain()
        assertEquals(0, h.failures.size)

        // A replacement request for the same root gets a fresh entry identity.
        assertTrue(h.start("q1"))
        val newQ1Callback = h.callbacks.getValue("q1")
        assertFalse(oldQ1Callback === newQ1Callback)
        assertEquals(2, h.coordinator.activeCount)

        oldQ1Callback(Result.success(h.question("old", "Old follow-up")))
        h.drain()
        assertEquals(0, h.successes.size)
        assertEquals(2, h.coordinator.activeCount)

        newQ1Callback(Result.success(h.question("new", "New follow-up")))
        h.drain()
        assertEquals(1, h.successes.size)
        assertEquals("New follow-up", h.successes.single().second.text)
        assertEquals("q1", h.successes.single().first.rootId)
        assertTrue(h.coordinator.isPending("session-1", "q2"))

        h.complete("q2", "Q2 follow-up")
        h.drain()
        assertEquals(2, h.successes.size)
        assertEquals(0, h.coordinator.activeCount)
    }

    @Test
    fun cancelAllCancelsEveryInFlightCallYieldsNoFailureCallbacksAndClearsRoots() {
        val h = Harness(cancelHook = { harness, root ->
            // Simulate OkHttp delivering onFailure synchronously from cancel().
            harness.fail(root, "Canceled")
        })
        assertTrue(h.start("q1"))
        assertTrue(h.start("q2"))
        assertEquals(2, h.coordinator.activeCount)

        h.coordinator.cancelAll()
        assertTrue(h.calls.getValue("q1").canceled)
        assertTrue(h.calls.getValue("q2").canceled)
        assertEquals(0, h.coordinator.activeCount)
        assertFalse(h.coordinator.isPending("session-1", "q1"))
        assertFalse(h.coordinator.isPending("session-1", "q2"))

        // Cancellation callbacks already ran synchronously (queued in Harness) and are ignored.
        h.drain()
        assertEquals(0, h.failures.size)
        assertEquals(0, h.successes.size)

        // Stale callback delivered directly after cancelAll is ignored as well.
        h.complete("q1", "late q1")
        h.drain()
        assertEquals(0, h.successes.size)

        assertTrue(h.start("q1"))
        assertTrue(h.start("q2"))
        assertEquals(2, h.coordinator.activeCount)
        h.complete("q1", "fresh q1")
        h.complete("q2", "fresh q2")
        h.drain()
        assertEquals(2, h.successes.size)
        assertEquals(0, h.coordinator.activeCount)
    }

    @Test
    fun lateCallbacksAfterSessionSwitchDoNotCompleteNewSessionRequests() {
        val h = Harness()
        assertTrue(h.start("q1", sessionId = "session-A"))
        val staleCallback = h.callbacks.getValue("q1")

        // Switching session cancels all in-flight requests.
        h.coordinator.cancelAll()
        assertTrue(h.calls.getValue("q1").canceled)
        assertTrue(h.start("q1", sessionId = "session-B"))
        val freshCallback = h.callbacks.getValue("q1")
        assertFalse(staleCallback === freshCallback)

        // Old session callback arrives after the new session started the same root.
        staleCallback(Result.success(h.question("old", "Stale follow-up from A")))
        h.drain()
        assertEquals(0, h.successes.size)
        assertEquals(1, h.coordinator.activeCount)
        assertTrue(h.coordinator.isPending("session-B", "q1"))

        freshCallback(Result.success(h.question("new", "Fresh follow-up from B")))
        h.drain()
        assertEquals(1, h.successes.size)
        assertEquals("session-B", h.successes.single().first.sessionId)
        assertEquals("Fresh follow-up from B", h.successes.single().second.text)
        assertEquals(0, h.coordinator.activeCount)
    }

    @Test
    fun lateCallbackForSameSessionIdAfterCancelAllCannotTouchReplacementEntry() {
        val h = Harness()
        assertTrue(h.start("q1", sessionId = "session-1"))
        val oldCallback = h.callbacks.getValue("q1")
        h.coordinator.cancelAll()

        // Re-entering the same session ID and confirming the same root starts a new entry.
        assertTrue(h.start("q1", sessionId = "session-1"))
        val newCallback = h.callbacks.getValue("q1")
        oldCallback(Result.failure(IOException("old canceled")))
        oldCallback(Result.success(h.question("old", "Old result")))
        h.drain()
        assertEquals(0, h.failures.size)
        assertEquals(0, h.successes.size)
        assertEquals(1, h.coordinator.activeCount)

        newCallback(Result.success(h.question("new", "New result")))
        h.drain()
        assertEquals(1, h.successes.size)
        assertEquals("New result", h.successes.single().second.text)
        assertEquals(0, h.coordinator.activeCount)
    }

    @Test
    fun synchronousCompletionInsideSubmitCancelsReturnedCallAndCleansUp() {
        val coordinator = MockInterviewFollowUpCoordinator()
        var returnedCall: FakeCall? = null
        val successes = mutableListOf<MockInterviewQuestion>()
        val request = MockInterviewFollowUpRequest("session-sync", "q1", "q1", autoAdvance = false)
        val accepted = coordinator.start(
            request = request,
            submit = { callback ->
                callback(Result.success(MockInterviewQuestion("f1", "Immediate", "technical")))
                FakeCall().also { returnedCall = it }
            },
            onSuccess = { meta, question ->
                assertEquals("session-sync", meta.sessionId)
                successes += question
            },
            onFailure = { _, _ -> error("unexpected failure") },
        )
        assertTrue(accepted)
        assertTrue(returnedCall!!.canceled)
        assertEquals(listOf("Immediate"), successes.map { it.text })
        assertEquals(0, coordinator.activeCount)
        assertFalse(coordinator.isPending("session-sync", "q1"))
    }

    @Test
    fun outOfOrderCallbacksApplyFollowUpsToTheirOwnRootsAndPreserveViewedQuestion() {
        val q1 = MockInterviewQuestion("q1", "Q1", "technical")
        val q2 = MockInterviewQuestion("q2", "Q2", "behavioral")
        val session = MockInterviewSession(
            id = "session-1",
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(q1, q2),
            answers = mapOf("q1" to "Answer 1", "q2" to "Answer 2"),
        )
        val h = Harness()
        assertTrue(h.start("q1", parentQuestionId = "q1"))
        assertTrue(h.start("q2", parentQuestionId = "q2"))

        // Q2 returns first while the user is still viewing Q1.
        h.complete("q2", "Follow up Q2")
        h.drain()
        var currentQuestionId = "q1"
        var currentIndex = 0
        var updated = mockInterviewApplyFollowUp(
            session, h.successes.single().first, h.successes.single().second, currentQuestionId, currentIndex,
        )!!
        assertEquals("q2_f1", updated.followUpId)
        assertEquals("q1", updated.session.questions[updated.resultingQuestionIndex].id)
        assertFalse(updated.focusFollowUp)
        assertEquals("q2", updated.session.questions[updated.followUpIndex].parentQuestionId)
        assertEquals(listOf("q1", "q2", "q2_f1"), updated.session.questions.map { it.id })

        // Q1 arrives later and must still insert under q1 and focus it while it is being viewed.
        h.complete("q1", "Follow up Q1")
        h.drain()
        val second = h.successes.last()
        assertEquals("q1", second.first.rootId)
        assertEquals("q1", second.first.parentQuestionId)
        val applied = mockInterviewApplyFollowUp(
            updated.session, second.first, second.second, currentQuestionId, currentIndex,
        )!!
        assertEquals("q1_f1", applied.followUpId)
        assertEquals(listOf("q1", "q1_f1", "q2", "q2_f1"), applied.session.questions.map { it.id })
        assertEquals("q1_f1", applied.session.questions[applied.resultingQuestionIndex].id)
        assertEquals("q1", applied.session.questions[applied.followUpIndex].parentQuestionId)
        assertTrue(applied.focusFollowUp)
        assertEquals(0, h.coordinator.activeCount)
        updated = applied
        currentQuestionId = "q2_f1"
        currentIndex = applied.session.questions.indexOfFirst { it.id == "q2_f1" }

        // A late callback from another session is isolated even if root IDs match.
        val stale = MockInterviewFollowUpRequest("session-other", "q1", "q1", autoAdvance = false)
        assertNull(mockInterviewApplyFollowUp(updated.session, stale, h.question("f", "Stale"), "q2_f1", currentIndex))
        // A late callback after leaving ANSWERING is ignored.
        val notAnswering = updated.session.copy(stage = MockInterviewStage.REPORT)
        assertNull(mockInterviewApplyFollowUp(notAnswering, second.first, second.second, "q1", 0))
    }
}
