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
            invocations += FollowUpInvocation(parentQuestion.id, onResult, call, context)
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
}
