package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MockInterviewFollowUpCapTest {
    private fun question(id: String, parent: String? = null) = MockInterviewQuestion(
        id = id,
        text = "Question $id",
        category = "technical",
        parentQuestionId = parent,
        source = if (parent == null) MOCK_INTERVIEW_SOURCE_AI else MOCK_INTERVIEW_SOURCE_FOLLOW_UP,
    )

    private fun request(rootId: String, parentQuestionId: String = rootId) =
        MockInterviewFollowUpRequest("session-1", rootId, parentQuestionId, autoAdvance = false)

    private fun rawFollowUp() = MockInterviewQuestion("raw", "Follow up", "technical")

    @Test
    fun sessionFullAtSixtyRejectsSecondConcurrentRootCallbackAtDeliveryTime() {
        val questions = listOf(question("q1"), question("q2")) + (3..59).map { question("q$it") }
        assertEquals(59, questions.size)
        val session = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5),
            stage = MockInterviewStage.ANSWERING,
            questions = questions,
            answers = mapOf("q1" to "answer 1", "q2" to "answer 2"),
        )
        val q1Outcome = mockInterviewApplyFollowUpOutcome(session, request("q1"), rawFollowUp(), "q1", 0)
        assertTrue(q1Outcome is MockInterviewFollowUpApplyOutcome.Applied)
        val updated = (q1Outcome as MockInterviewFollowUpApplyOutcome.Applied).result.session
        assertEquals(60, updated.questions.size)
        assertEquals("q1_f1", updated.questions[1].id)

        val q2Outcome = mockInterviewApplyFollowUpOutcome(updated, request("q2"), rawFollowUp(), "q1_f1", 1)
        assertEquals(MockInterviewFollowUpApplyOutcome.Rejected(MockInterviewFollowUpRejection.SESSION_FULL), q2Outcome)
        assertEquals(60, updated.questions.size)
        assertTrue(updated.questions.none { it.parentQuestionId == "q2" })
        assertTrue(MockInterviewFollowUpRejection.SESSION_FULL.notice.contains("60"))
        assertEquals(null, mockInterviewApplyFollowUp(updated, request("q2"), rawFollowUp(), "q1_f1", 1))
        assertTrue(!mockInterviewFollowUpEligible(updated, "q2"))
    }

    @Test
    fun perRootLimitIsRevalidatedAtDeliveryForNormalAndPressureModes() {
        val normal = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5, pressureMode = MockInterviewPressureMode.NORMAL),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(question("q1"), question("q1_f1", "q1")),
            answers = mapOf("q1" to "a", "q1_f1" to "b"),
        )
        val normalOutcome = mockInterviewApplyFollowUpOutcome(normal, request("q1", "q1_f1"), rawFollowUp(), "q1", 0)
        assertEquals(MockInterviewFollowUpApplyOutcome.Rejected(MockInterviewFollowUpRejection.ROOT_LIMIT), normalOutcome)
        assertEquals(2, normal.questions.size)

        val pressure = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5, pressureMode = MockInterviewPressureMode.PRESSURE),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(question("q1"), question("q1_f1", "q1"), question("q1_f2", "q1")),
            answers = mapOf("q1" to "a", "q1_f1" to "b", "q1_f2" to "c"),
        )
        val pressureOutcome = mockInterviewApplyFollowUpOutcome(
            pressure, request("q1", "q1_f2"), rawFollowUp(), "q1", 0,
        )
        assertEquals(MockInterviewFollowUpApplyOutcome.Rejected(MockInterviewFollowUpRejection.ROOT_LIMIT), pressureOutcome)
        assertEquals(3, pressure.questions.size)
        assertTrue(MockInterviewFollowUpRejection.ROOT_LIMIT.notice.contains("追问"))
    }

    @Test
    fun callbacksForAnotherSessionStageOrRootAttributionAreIgnoredWithoutMutation() {
        val session = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(question("q1"), question("q2")),
            answers = mapOf("q1" to "a", "q2" to "b"),
        )
        val wrongSession = MockInterviewFollowUpRequest("session-other", "q1", "q1", autoAdvance = false)
        assertEquals(MockInterviewFollowUpApplyOutcome.Ignored,
            mockInterviewApplyFollowUpOutcome(session, wrongSession, rawFollowUp(), "q1", 0))
        val wrongStage = session.copy(stage = MockInterviewStage.REPORT)
        assertEquals(MockInterviewFollowUpApplyOutcome.Ignored,
            mockInterviewApplyFollowUpOutcome(wrongStage, request("q1"), rawFollowUp(), "q1", 0))
        val wrongRoot = MockInterviewFollowUpRequest("session-1", "q2", "q1", autoAdvance = false)
        assertEquals(MockInterviewFollowUpApplyOutcome.Ignored,
            mockInterviewApplyFollowUpOutcome(session, wrongRoot, rawFollowUp(), "q1", 0))
        val missingParent = request("q1", "missing")
        assertEquals(MockInterviewFollowUpApplyOutcome.Ignored,
            mockInterviewApplyFollowUpOutcome(session, missingParent, rawFollowUp(), "q1", 0))
        assertEquals(2, session.questions.size)
    }

    @Test
    fun staleAnswerSnapshotCallbackIsIgnoredBeforeCapChecksAndCurrentSnapshotStillApplies() {
        val session = MockInterviewSession(
            id = "session-1",
            settings = MockInterviewSettings(questionCount = 5),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(question("q1"), question("q2")) + (3..59).map { question("q$it") },
            answers = mapOf("q1" to "answer A", "q2" to "answer B"),
        )
        val staleRequest = MockInterviewFollowUpRequest(
            sessionId = "session-1",
            rootId = "q1",
            parentQuestionId = "q1",
            autoAdvance = false,
            answerSnapshot = "answer A",
        )
        val edited = session.copy(answers = session.answers + ("q1" to "answer B"))
        // The answer changed, so the old request is ignored entirely even at the 60-question boundary.
        assertEquals(MockInterviewFollowUpApplyOutcome.Ignored,
            mockInterviewApplyFollowUpOutcome(edited, staleRequest, rawFollowUp(), "q1", 0))
        assertTrue(edited.questions.none { it.parentQuestionId == "q1" })

        val currentRequest = staleRequest.copy(answerSnapshot = "answer B")
        val applied = mockInterviewApplyFollowUpOutcome(edited, currentRequest, rawFollowUp(), "q1", 0)
        assertTrue(applied is MockInterviewFollowUpApplyOutcome.Applied)
        val updated = (applied as MockInterviewFollowUpApplyOutcome.Applied).result.session
        assertEquals(60, updated.questions.size)
        assertEquals("q1_f1", updated.questions[1].id)
    }
}
