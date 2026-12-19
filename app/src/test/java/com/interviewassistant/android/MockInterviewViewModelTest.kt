package com.interviewassistant.android

import android.app.Application
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale

class MockInterviewViewModelTest {
    private class InMemoryMockInterviewStore(
        initial: List<MockInterviewSession>,
    ) : MockInterviewSessionRepository {
        var sessions: List<MockInterviewSession> = initial
        val saved = mutableListOf<MockInterviewSession>()

        override fun load(): List<MockInterviewSession> = sessions
        override fun save(session: MockInterviewSession) {
            sessions = sessions.filterNot { it.id == session.id } + session
            saved += session
        }
        override fun delete(sessionId: String) {
            sessions = sessions.filterNot { it.id == sessionId }
        }
        override fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean {
            sessions = sessions.filterNot { it.id == exactMockId }
            return true
        }
    }

    private class FakeCall : Call {
        var canceled = false
            private set

        override fun request(): Request = Request.Builder().url("https://example.invalid/follow-up").build()
        override fun execute(): Response = error("unused in test")
        override fun enqueue(responseCallback: Callback) = error("unused in test")
        override fun cancel() {
            canceled = true
        }
        override fun isExecuted(): Boolean = false
        override fun isCanceled(): Boolean = canceled
        override fun timeout(): Timeout = Timeout()
        override fun clone(): Call = FakeCall()
    }

    private data class FollowUpInvocation(
        val parentQuestionId: String,
        val candidateAnswer: String,
        val callback: (Result<MockInterviewQuestion>) -> Unit,
        val call: FakeCall,
        val context: MockInterviewContext,
    )

    private class FakeFollowUpClient : MockInterviewFollowUpClient {
        val invocations = mutableListOf<FollowUpInvocation>()

        override fun generateFollowUp(
            credentials: Credentials,
            settings: MockInterviewSettings,
            parentQuestion: MockInterviewQuestion,
            candidateAnswer: String,
            context: MockInterviewContext,
            followUpId: String,
            onResult: (Result<MockInterviewQuestion>) -> Unit,
        ): Call {
            val call = FakeCall()
            invocations += FollowUpInvocation(parentQuestion.id, candidateAnswer, onResult, call, context)
            return call
        }
    }

    private class FakeSpeaker : MockInterviewSpeaker {
        val spoken = mutableListOf<Pair<String, String>>()
        var stopCalls = 0
            private set
        var shutdownCalls = 0
            private set
        private var onDone: ((Boolean) -> Unit)? = null

        override fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit) {
            spoken += text to languageTag
            this.onDone = onDone
        }
        override fun stop() {
            stopCalls++
        }
        override fun shutdown() {
            shutdownCalls++
        }
        fun finish(success: Boolean) {
            onDone?.invoke(success)
        }
    }

    private class FakeTtsEngine : MockInterviewTtsEngine {
        var ttsListener: MockInterviewTtsListener? = null
        val spoken = mutableListOf<Pair<String, String>>()
        val locales = mutableListOf<Locale>()
        var stopCalls = 0
            private set

        override fun setListener(listener: MockInterviewTtsListener) {
            this.ttsListener = listener
        }
        override fun setLanguage(locale: Locale): Boolean {
            locales += locale
            return true
        }
        override fun speak(text: String, utteranceId: String): Boolean {
            spoken += text to utteranceId
            return true
        }
        override fun stop() {
            stopCalls++
        }
        override fun shutdown() = Unit
    }

    private class Harness(
        session: MockInterviewSession,
        val speaker: FakeSpeaker? = null,
    ) {
        val store = InMemoryMockInterviewStore(listOf(session))
        val queue = ArrayDeque<() -> Unit>()
        val client = FakeFollowUpClient()
        val viewModel = MockInterviewViewModel(
            application = Application(),
            storeOverride = store,
            postMainOverride = { queue.addLast(it) },
        ).apply {
            credentialsOverride = Credentials(deepSeekKey = "test-key", model = "deepseek-chat")
            followUpClient = client
            speakerFactory = speaker?.let { { it } }
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().invoke()
        }
    }

    private fun question(id: String) = MockInterviewQuestion(id, "Question $id", "technical")

    private fun session(
        questions: List<MockInterviewQuestion>,
        answers: Map<String, String>,
        settings: MockInterviewSettings = MockInterviewSettings(
            role = "Android Engineer",
            questionCount = 5,
            ttsEnabled = false,
            fullVoiceMode = false,
        ),
    ) = MockInterviewSession(
        id = "session-1",
        settings = settings,
        stage = MockInterviewStage.ANSWERING,
        questions = questions,
        answers = answers,
    )

    @Test
    fun confirmActionRequestsFollowUpAndAppliesCallbackToUiState() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "My answer", "q2" to "Other")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)

        assertEquals(1, harness.client.invocations.size)
        val invocation = harness.client.invocations.single()
        assertEquals("q1", invocation.parentQuestionId)
        assertTrue("q1" in harness.viewModel.state.value.confirmedQuestionIds)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)
        assertEquals(2, harness.viewModel.state.value.questions.size)

        invocation.callback(Result.success(MockInterviewQuestion("raw", "Can you quantify the improvement?", "technical")))
        // Callback delivery goes through the injected main dispatcher before mutating UI state.
        assertEquals(2, harness.viewModel.state.value.questions.size)
        harness.drain()

        val state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q1_f1", "q2"), state.questions.map { it.id })
        assertEquals(1, state.currentQuestionIndex)
        assertEquals("q1_f1", state.currentQuestion?.id)
        assertEquals("已根据你的回答生成追问。", state.notice)
        assertEquals("My answer", state.answerDrafts["q1"])
        assertEquals(3, harness.store.saved.last().questions.size)
        assertEquals("q1", harness.store.saved.last().questions[1].parentQuestionId)
    }

    @Test
    fun concurrentRootsAtSixtyQuestionCapApplyFirstAndRejectSecondWithFeedback() {
        val questions = listOf(question("q1"), question("q2")) + (3..59).map { question("q$it") }
        val harness = Harness(session(questions, mapOf("q1" to "answer 1", "q2" to "answer 2")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q2"), null)
        assertEquals(2, harness.client.invocations.size)

        harness.client.invocations[0].callback(Result.success(MockInterviewQuestion("raw1", "Follow up 1", "technical")))
        harness.drain()
        assertEquals(60, harness.viewModel.state.value.questions.size)
        assertEquals("q1_f1", harness.viewModel.state.value.currentQuestion?.id)
        assertEquals("已根据你的回答生成追问。", harness.viewModel.state.value.notice)

        harness.client.invocations[1].callback(Result.success(MockInterviewQuestion("raw2", "Follow up 2", "technical")))
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(60, state.questions.size)
        assertTrue(state.questions.none { it.parentQuestionId == "q2" })
        assertEquals("q1_f1", state.currentQuestion?.id)
        assertEquals(MockInterviewFollowUpRejection.SESSION_FULL.notice, state.notice)
        assertEquals(60, harness.store.saved.last().questions.size)

        // No further follow-up can be requested once the session is full.
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q2"), null)
        assertEquals(2, harness.client.invocations.size)
    }

    @Test
    fun outOfOrderCallbacksPreserveViewedQuestionAndFocusOnlyOwnParent() {
        val harness = Harness(session(
            listOf(question("q1"), question("q2"), question("q3")),
            mapOf("q1" to "a1", "q2" to "a2", "q3" to "a3"),
        ))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q2"), null)
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(listOf("q2", "q1"), harness.client.invocations.map { it.parentQuestionId })

        harness.client.invocations[0].callback(Result.success(MockInterviewQuestion("raw2", "Follow up q2", "technical")))
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q2", "q2_f1", "q3"), state.questions.map { it.id })
        assertEquals("q1", state.currentQuestion?.id)
        assertEquals(0, state.currentQuestionIndex)
        assertEquals("已根据你的回答生成追问。", state.notice)

        harness.client.invocations[1].callback(Result.success(MockInterviewQuestion("raw1", "Follow up q1", "technical")))
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q1_f1", "q2", "q2_f1", "q3"), state.questions.map { it.id })
        assertEquals("q1_f1", state.currentQuestion?.id)
        assertEquals(1, state.currentQuestionIndex)
        assertEquals("已根据你的回答生成追问。", state.notice)
    }

    @Test
    fun cancelActiveRequestCancelsInFlightCallIgnoresLateCallbackAndAllowsRetry() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "a1")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()
        assertFalse(first.call.canceled)

        harness.viewModel.dispatch(MockInterviewAction.CancelActiveRequest, null)
        assertTrue(first.call.canceled)
        assertNull(harness.viewModel.state.value.notice)
        assertEquals(2, harness.viewModel.state.value.questions.size)

        first.callback(Result.success(MockInterviewQuestion("late", "Late follow up", "technical")))
        harness.drain()
        assertEquals(2, harness.viewModel.state.value.questions.size)
        assertNull(harness.viewModel.state.value.notice)

        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(2, harness.client.invocations.size)
        val second = harness.client.invocations[1]
        second.callback(Result.success(MockInterviewQuestion("fresh", "Fresh follow up", "technical")))
        harness.drain()
        assertEquals(3, harness.viewModel.state.value.questions.size)
        assertEquals("q1_f1", harness.viewModel.state.value.currentQuestion?.id)
        assertFalse(second.call.canceled)
    }

    @Test
    fun startNewSessionCancelsInFlightFollowUpAndLateCallbackCannotMutateFreshSession() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "a1")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val invocation = harness.client.invocations.single()

        harness.viewModel.dispatch(MockInterviewAction.StartNewSession, null)
        assertTrue(invocation.call.canceled)
        val fresh = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.SETUP, fresh.stage)
        assertTrue(fresh.questions.isEmpty())
        assertNull(fresh.notice)

        invocation.callback(Result.success(MockInterviewQuestion("late", "Late follow up", "technical")))
        harness.drain()
        assertEquals(MockInterviewUiStage.SETUP, harness.viewModel.state.value.stage)
        assertTrue(harness.viewModel.state.value.questions.isEmpty())
        assertNull(harness.viewModel.state.value.notice)
    }

    @Test
    fun editingAnswerInvalidatesPendingFollowUpAndAllowsReconfirmingNewAnswer() {
        val harness = Harness(session(
            listOf(question("q1"), question("q2")),
            mapOf("q1" to "answer A", "q2" to "other"),
        ))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()
        assertEquals("q1", first.parentQuestionId)
        assertEquals("answer A", first.candidateAnswer)
        assertFalse(first.call.canceled)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        harness.viewModel.dispatch(MockInterviewAction.UpdateAnswerDraft("q1", "answer B"), null)
        assertTrue(first.call.canceled)
        var state = harness.viewModel.state.value
        assertEquals("answer B", state.answerDrafts["q1"])
        assertEquals(2, state.questions.size)
        assertNull(state.notice)

        // The old callback for answer A arrives late: it must not insert or focus a follow-up.
        first.callback(Result.success(MockInterviewQuestion("lateA", "Late follow up A", "technical")))
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q2"), state.questions.map { it.id })
        assertEquals("q1", state.currentQuestion?.id)
        assertNull(state.notice)

        // Confirming answer B is not blocked by the invalidated request.
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(2, harness.client.invocations.size)
        val second = harness.client.invocations[1]
        assertEquals("answer B", second.candidateAnswer)
        assertFalse(second.call.canceled)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        // A repeated confirmation of the same pending answer stays deduplicated, and the old
        // callback cannot clear the replacement request or inject its stale result.
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(2, harness.client.invocations.size)
        first.callback(Result.success(MockInterviewQuestion("lateA2", "Late follow up A 2", "technical")))
        harness.drain()
        assertEquals(2, harness.viewModel.state.value.questions.size)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        second.callback(Result.success(MockInterviewQuestion("freshB", "Follow up B", "technical")))
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q1_f1", "q2"), state.questions.map { it.id })
        assertEquals("Follow up B", state.questions[1].text)
        assertEquals("q1_f1", state.currentQuestion?.id)
        assertEquals("已根据你的回答生成追问。", state.notice)
        assertFalse(second.call.canceled)
    }

    @Test
    fun clearingAnswerInvalidatesPendingFollowUpAndAllowsFreshConfirmation() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "answer A")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()

        harness.viewModel.dispatch(MockInterviewAction.UpdateAnswerDraft("q1", ""), null)
        assertTrue(first.call.canceled)
        var state = harness.viewModel.state.value
        assertEquals("", state.answerDrafts["q1"])
        assertFalse("q1" in state.confirmedQuestionIds)
        assertNull(state.notice)

        first.callback(Result.success(MockInterviewQuestion("late", "Late follow up", "technical")))
        harness.drain()
        assertEquals(2, harness.viewModel.state.value.questions.size)
        assertNull(harness.viewModel.state.value.notice)

        // A blank answer is not eligible for a follow-up request.
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(1, harness.client.invocations.size)

        harness.viewModel.dispatch(MockInterviewAction.UpdateAnswerDraft("q1", "answer B"), null)
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(2, harness.client.invocations.size)
        assertEquals("answer B", harness.client.invocations[1].candidateAnswer)
        harness.client.invocations[1].callback(Result.success(MockInterviewQuestion("new", "Fresh follow up", "technical")))
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q1_f1", "q2"), state.questions.map { it.id })
        assertEquals("q1_f1", state.currentQuestion?.id)
    }

    @Test
    fun appendTranscriptInvalidatesPendingFollowUpAndConfirmsTheUpdatedAnswer() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "first part")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()
        assertEquals("first part", first.candidateAnswer)

        harness.viewModel.dispatch(MockInterviewAction.AppendTranscriptToDraft("q1", "second part"), null)
        assertTrue(first.call.canceled)
        assertEquals("first part\nsecond part", harness.viewModel.state.value.answerDrafts["q1"])
        assertNull(harness.viewModel.state.value.notice)

        first.callback(Result.success(MockInterviewQuestion("late", "Late follow up", "technical")))
        harness.drain()
        assertEquals(2, harness.viewModel.state.value.questions.size)

        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val second = harness.client.invocations[1]
        assertEquals("first part\nsecond part", second.candidateAnswer)
        second.callback(Result.success(MockInterviewQuestion("fresh", "Transcript follow up", "technical")))
        harness.drain()
        assertEquals(listOf("q1", "q1_f1", "q2"), harness.viewModel.state.value.questions.map { it.id })
        assertEquals("Transcript follow up", harness.viewModel.state.value.questions[1].text)
    }

    @Test
    fun unchangedAnswerEditAndDuplicateConfirmationKeepPendingRequest() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "answer A")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()

        harness.viewModel.dispatch(MockInterviewAction.UpdateAnswerDraft("q1", "answer A"), null)
        assertFalse(first.call.canceled)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(1, harness.client.invocations.size)
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        first.callback(Result.success(MockInterviewQuestion("fresh", "Follow up", "technical")))
        harness.drain()
        assertEquals(listOf("q1", "q1_f1", "q2"), harness.viewModel.state.value.questions.map { it.id })
        assertEquals("q1_f1", harness.viewModel.state.value.currentQuestion?.id)
    }

    @Test
    fun editingOneRootCancelsOnlyThatRootAndPreservesOtherConcurrentRequests() {
        val harness = Harness(session(
            listOf(question("q1"), question("q2"), question("q3")),
            mapOf("q1" to "a1", "q2" to "a2", "q3" to "a3"),
        ))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q2"), null)
        val q1First = harness.client.invocations[0]
        val q2Request = harness.client.invocations[1]

        harness.viewModel.dispatch(MockInterviewAction.UpdateAnswerDraft("q1", "a1 edited"), null)
        assertTrue(q1First.call.canceled)
        assertFalse(q2Request.call.canceled)
        // Another root is still in flight, so the shared progress notice remains meaningful.
        assertEquals("正在根据你的回答生成追问…", harness.viewModel.state.value.notice)

        q1First.callback(Result.success(MockInterviewQuestion("stale1", "Stale q1", "technical")))
        harness.drain()
        assertEquals(3, harness.viewModel.state.value.questions.size)

        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(3, harness.client.invocations.size)
        val q1Replacement = harness.client.invocations[2]
        assertEquals("a1 edited", q1Replacement.candidateAnswer)
        assertFalse(q2Request.call.canceled)

        q1Replacement.callback(Result.success(MockInterviewQuestion("new1", "New q1", "technical")))
        harness.drain()
        assertEquals(listOf("q1", "q1_f1", "q2", "q3"), harness.viewModel.state.value.questions.map { it.id })
        assertEquals("q1_f1", harness.viewModel.state.value.currentQuestion?.id)

        // The untouched root completes out of order and still applies to its own root.
        q2Request.callback(Result.success(MockInterviewQuestion("new2", "New q2", "technical")))
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(listOf("q1", "q1_f1", "q2", "q2_f1", "q3"), state.questions.map { it.id })
        assertEquals("q1_f1", state.currentQuestion?.id)
        assertEquals("已根据你的回答生成追问。", state.notice)
    }

    @Test
    fun followUpFailureShowsFeedbackAndCleansUpForRetry() {
        val harness = Harness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "a1")))
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        val first = harness.client.invocations.single()
        first.callback(Result.failure(IOException("network down")))
        harness.drain()

        val state = harness.viewModel.state.value
        assertEquals("追问生成失败：network down", state.notice)
        assertEquals(2, state.questions.size)
        assertFalse(first.call.canceled)

        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        assertEquals(2, harness.client.invocations.size)
    }

    @Test
    fun speakActionUsesProductionSpeakerAndFailureFallsBackToText() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
            speaker = FakeSpeaker(),
        )
        val speaker = harness.speaker!!
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        assertEquals(listOf("Question q1" to MOCK_INTERVIEW_LANG_ZH), speaker.spoken)
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        assertTrue(harness.viewModel.state.value.isSpeaking)

        speaker.finish(false)
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
        assertTrue(state.isVoiceFallback)
        assertEquals("语音朗读不可用，已回退文字模式；可查看文字题目继续作答。", state.notice)
    }

    @Test
    fun stopSpeakingInterruptsAndIgnoresLateTtsCallback() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
            speaker = FakeSpeaker(),
        )
        val speaker = harness.speaker!!
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        assertEquals(0, speaker.stopCalls)

        harness.viewModel.dispatch(MockInterviewAction.StopSpeaking, null)
        assertEquals(1, speaker.stopCalls)
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        assertNull(harness.viewModel.state.value.notice)

        speaker.finish(true)
        harness.drain()
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        assertNull(harness.viewModel.state.value.notice)
        assertFalse(harness.viewModel.state.value.isVoiceFallback)
    }

    @Test
    fun productionAndroidSpeakerErrorCallbackDrivesViewModelTextFallback() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = false,
                ),
            ),
        )
        val engine = FakeTtsEngine()
        val speaker = AndroidMockInterviewSpeaker(
            Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { harness.queue.addLast(it) },
        )
        harness.viewModel.speakerFactory = { speaker }

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        val utteranceId = engine.spoken.single().second
        assertEquals("Question q1", engine.spoken.single().first)

        engine.ttsListener!!.onError(utteranceId, -5)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
        assertTrue(state.isVoiceFallback)
        assertEquals("语音朗读不可用，已回退文字模式；可查看文字题目继续作答。", state.notice)
    }

    @Test
    fun productionAndroidSpeakerInterruptionAndLateCallbacksCannotChangeViewModelState() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = false,
                ),
            ),
        )
        val engine = FakeTtsEngine()
        val speaker = AndroidMockInterviewSpeaker(
            Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { harness.queue.addLast(it) },
        )
        harness.viewModel.speakerFactory = { speaker }

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val firstUtterance = engine.spoken.single().second
        harness.viewModel.dispatch(MockInterviewAction.StopSpeaking, null)
        assertEquals(1, engine.stopCalls)
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        engine.ttsListener!!.onDone(firstUtterance)
        engine.ttsListener!!.onError(firstUtterance, -1)
        engine.ttsListener!!.onStop(firstUtterance, true)
        harness.drain()
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        assertNull(harness.viewModel.state.value.notice)
        assertFalse(harness.viewModel.state.value.isVoiceFallback)

        // A new question utterance supersedes the previous one; only its own completion is accepted.
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val secondUtterance = engine.spoken.last().second
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val thirdUtterance = engine.spoken.last().second
        assertTrue(secondUtterance != thirdUtterance)
        engine.ttsListener!!.onDone(secondUtterance)
        engine.ttsListener!!.onError(secondUtterance, -1)
        harness.drain()
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        engine.ttsListener!!.onDone(thirdUtterance)
        harness.drain()
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        assertNull(harness.viewModel.state.value.notice)
    }

    @Test
    fun speakSuccessCallbackReturnsToIdleWhenNotInFullVoiceMode() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = false,
                ),
            ),
            speaker = FakeSpeaker(),
        )
        val speaker = harness.speaker!!
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)
        speaker.finish(true)
        harness.drain()
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)
        assertNull(harness.viewModel.state.value.notice)
    }

    @Test
    fun productionSpeakerActiveOnStopFallsBackWithoutAutoRecordingForBothInterruptedFlags() {
        listOf(true, false).forEach { interrupted ->
            val harness = Harness(
                session(
                    listOf(question("q1"), question("q2")),
                    mapOf("q1" to "a1"),
                    settings = MockInterviewSettings(
                        role = "Android Engineer",
                        questionCount = 5,
                        ttsEnabled = true,
                        fullVoiceMode = true,
                    ),
                ),
            )
            var recordingStarts = 0
            harness.viewModel.recordingStartOverride = { recordingStarts++ }
            val engine = FakeTtsEngine()
            val speaker = AndroidMockInterviewSpeaker(
                Application(),
                engineFactory = MockInterviewTtsEngineFactory { onInit ->
                    onInit(true)
                    engine
                },
                postToMain = { harness.queue.addLast(it) },
            )
            harness.viewModel.speakerFactory = { speaker }

            harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
            val utteranceId = engine.spoken.single().second
            assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)

            engine.ttsListener!!.onStop(utteranceId, interrupted)
            harness.drain()
            var state = harness.viewModel.state.value
            assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
            assertTrue(state.isVoiceFallback)
            assertEquals("语音朗读不可用，已回退文字模式；可查看文字题目继续作答。", state.notice)
            assertEquals(0, recordingStarts)
            assertFalse(state.recording.isActive)

            // Late callbacks for the stopped utterance must not re-trigger recording or fallback.
            engine.ttsListener!!.onDone(utteranceId)
            engine.ttsListener!!.onError(utteranceId, -1)
            engine.ttsListener!!.onStop(utteranceId, interrupted)
            harness.drain()
            state = harness.viewModel.state.value
            assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
            assertEquals("语音朗读不可用，已回退文字模式；可查看文字题目继续作答。", state.notice)
            assertEquals(0, recordingStarts)
            assertEquals(1, engine.spoken.size)
        }
    }

    @Test
    fun productionSpeakerNormalDoneInFullVoiceAutoRecordsOnlyForCurrentUtterance() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2"), question("q3")),
                mapOf("q1" to "a1", "q2" to "a2", "q3" to "a3"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
        )
        var recordingStarts = 0
        harness.viewModel.recordingStartOverride = { recordingStarts++ }
        val engine = FakeTtsEngine()
        val speaker = AndroidMockInterviewSpeaker(
            Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { harness.queue.addLast(it) },
        )
        harness.viewModel.speakerFactory = { speaker }

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val firstUtterance = engine.spoken.single().second
        engine.ttsListener!!.onDone(firstUtterance)
        harness.drain()
        assertEquals(1, recordingStarts)

        // Duplicate or late stop/error events for the completed utterance are ignored.
        engine.ttsListener!!.onDone(firstUtterance)
        engine.ttsListener!!.onStop(firstUtterance, true)
        engine.ttsListener!!.onStop(firstUtterance, false)
        engine.ttsListener!!.onError(firstUtterance, -1)
        harness.drain()
        assertEquals(1, recordingStarts)

        // Changing the focused/current question supersedes the previous utterance.
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val supersededUtterance = engine.spoken.last().second
        harness.viewModel.dispatch(MockInterviewAction.NextQuestion, null)
        val secondUtterance = engine.spoken.last().second
        assertTrue(supersededUtterance != secondUtterance)
        engine.ttsListener!!.onDone(supersededUtterance)
        engine.ttsListener!!.onStop(supersededUtterance, false)
        harness.drain()
        assertEquals(1, recordingStarts)

        engine.ttsListener!!.onDone(secondUtterance)
        harness.drain()
        assertEquals(2, recordingStarts)
    }

    @Test
    fun hostBackgroundedDuringSpeechStopsSpeakingIgnoresLateCallbacksAndDoesNotAutoRecord() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
        )
        var recordingStarts = 0
        harness.viewModel.recordingStartOverride = { recordingStarts++ }
        val engine = FakeTtsEngine()
        val speaker = AndroidMockInterviewSpeaker(
            Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { harness.queue.addLast(it) },
        )
        harness.viewModel.speakerFactory = { speaker }

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val utteranceId = engine.spoken.single().second
        assertEquals(MockInterviewVoicePhase.SPEAKING, harness.viewModel.state.value.voicePhase)

        harness.viewModel.onHostBackgrounded()
        assertEquals(1, engine.stopCalls)
        assertEquals(MockInterviewVoicePhase.IDLE, harness.viewModel.state.value.voicePhase)

        engine.ttsListener!!.onStop(utteranceId, false)
        engine.ttsListener!!.onDone(utteranceId)
        engine.ttsListener!!.onStop(utteranceId, true)
        engine.ttsListener!!.onError(utteranceId, -5)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewVoicePhase.IDLE, state.voicePhase)
        assertFalse(state.isVoiceFallback)
        assertNull(state.notice)
        assertEquals(0, recordingStarts)
        assertFalse(state.recording.isActive)
    }

    @Test
    fun interruptSpeakingAndListenStartsRecordingAndIgnoresLateTtsCallbacks() {
        val harness = Harness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
        )
        var recordingStarts = 0
        harness.viewModel.recordingStartOverride = { recordingStarts++ }
        val engine = FakeTtsEngine()
        val speaker = AndroidMockInterviewSpeaker(
            Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { harness.queue.addLast(it) },
        )
        harness.viewModel.speakerFactory = { speaker }

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        val utteranceId = engine.spoken.single().second
        harness.viewModel.dispatch(MockInterviewAction.InterruptSpeakingAndListen, null)
        assertEquals(1, engine.stopCalls)
        assertEquals(1, recordingStarts)

        engine.ttsListener!!.onStop(utteranceId, false)
        engine.ttsListener!!.onDone(utteranceId)
        engine.ttsListener!!.onStop(utteranceId, true)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(1, recordingStarts)
        assertEquals(MockInterviewVoicePhase.LISTENING, state.voicePhase)
        assertFalse(state.isVoiceFallback)
        assertNull(state.notice)
    }
}
