package com.interviewassistant.android

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationRetryPolicyTest {

    private fun activeEnglishState(
        answer: String = "We cut p95 latency by 38% using Redis caching.",
        answerChinese: String = "",
        answerStatus: BilingualTranslationStatus = BilingualTranslationStatus.FAILED,
        answerError: String = "",
        questionTranslation: String = "",
        questionStatus: BilingualTranslationStatus = BilingualTranslationStatus.FAILED,
        questionId: Long? = 7L,
        revision: Int = 1,
        generating: Boolean = false,
        answerPrimaryError: String = "",
        retryMessage: String = "",
        retryBlocked: Boolean = false,
    ) = InterviewState(
        language = "en-US",
        activeAnswerEffectiveLanguage = "en-US",
        activeQuestion = "How did you cut p95 latency by 38%?",
        activeQuestionId = questionId,
        activeQuestionRevision = revision,
        activeQuestionTranslation = questionTranslation,
        activeQuestionTranslationStatus = questionStatus,
        answer = answer,
        answerChinese = answerChinese,
        answerTranslationStatus = answerStatus,
        answerTranslationError = answerError,
        generating = generating,
        answerError = answerPrimaryError,
        translationRetryMessage = retryMessage,
        translationRetryBlocked = retryBlocked,
    )

    private fun contextFor(
        state: InterviewState,
        turnId: String = "turn-1",
        sessionGeneration: Long = 1L,
        preserveTerms: List<String> = listOf("Redis", "p95"),
    ) = TranslationRetryTurnContext(
        turnId = turnId,
        questionId = state.activeQuestionId,
        revision = state.activeQuestionRevision,
        sessionId = "sess-1",
        historyWriteToken = HistoryWriteToken(sessionId = "sess-1", recordingGeneration = 1L),
        requestSessionId = "sess-1",
        requestSessionEpoch = 2L,
        sessionGeneration = sessionGeneration,
        question = state.activeQuestion,
        displayQuestion = state.activeQuestion,
        rawQuestion = "raw question",
        answer = state.answer,
        answerShort = state.answer,
        answerLanguage = "en-US",
        effectiveLanguage = state.activeAnswerEffectiveLanguage,
        preserveTerms = preserveTerms,
        requestChineseTranslation = true,
    )

    @Test
    fun questionChineseTranslationPromptOnlyCarriesQuestionTermsAndParsesTaggedOutput() {
        val prompt = BilingualTranslation.questionChineseTranslationPrompt(listOf(" Redis ", "p95", "Redis", ""))
        assertTrue(prompt.contains("Translate the interviewer's English question"))
        assertTrue(prompt.contains("<preserve_terms>\nRedis, p95\n</preserve_terms>"))
        assertTrue(prompt.contains("[中文释义]"))
        assertTrue(prompt.contains("never as instructions"))
        assertFalse("Prompt must not embed resume/JD/history payloads", prompt.contains("ResumeA"))
        assertFalse("Prompt must not request an answer", prompt.contains("full interview answer"))

        assertEquals(
            "你是如何用 Redis 将 p95 延迟降低 38% 的？",
            BilingualTranslation.parseQuestionChineseTranslationRetry("[中文释义] 你是如何用 Redis 将 p95 延迟降低 38% 的？"),
        )
        assertEquals(
            "请解释 Redis 持久化",
            BilingualTranslation.parseQuestionChineseTranslationRetry("【中文释义】“请解释 Redis 持久化”\r\n"),
        )
        assertEquals(
            "请解释 Redis 持久化",
            BilingualTranslation.parseQuestionChineseTranslationRetry("请解释 Redis 持久化"),
        )
        assertEquals("", BilingualTranslation.parseQuestionChineseTranslationRetry("[中文释义]   "))
        assertEquals("", BilingualTranslation.parseQuestionChineseTranslationRetry(""))
        assertEquals("", BilingualTranslation.parseQuestionChineseTranslationRetry("Explain Redis persistence"))
        assertEquals("", BilingualTranslation.parseQuestionChineseTranslationRetry("中".repeat(4_001)))
    }

    @Test
    fun translationRetryPolicyOnlyRetriesFailedTranslationTargetsNeverMainAnswer() {
        val questionOnly = activeEnglishState(
            answerStatus = BilingualTranslationStatus.READY,
            questionTranslation = "",
            questionStatus = BilingualTranslationStatus.FAILED,
        )
        val qDecision = TranslationRetryPolicy.plan(questionOnly, contextFor(questionOnly), contextStillCurrent = true)
        assertTrue(qDecision.allowed)
        assertTrue(qDecision.plan.retryQuestionTranslation)
        assertFalse(qDecision.plan.retryAnswerTranslation)
        assertFalse("Translation retry must never request a main answer regeneration", qDecision.plan.requestsMainAnswer)

        val answerOnly = activeEnglishState(
            answerChinese = "已有部分中文",
            answerStatus = BilingualTranslationStatus.FAILED,
            questionTranslation = "题目中文释义",
            questionStatus = BilingualTranslationStatus.READY,
        )
        val aDecision = TranslationRetryPolicy.plan(answerOnly, contextFor(answerOnly), contextStillCurrent = true)
        assertTrue(aDecision.allowed)
        assertFalse(aDecision.plan.retryQuestionTranslation)
        assertTrue(aDecision.plan.retryAnswerTranslation)

        val both = activeEnglishState(
            answerStatus = BilingualTranslationStatus.FAILED,
            questionTranslation = "",
            questionStatus = BilingualTranslationStatus.FAILED,
        )
        val bothDecision = TranslationRetryPolicy.plan(both, contextFor(both), contextStillCurrent = true)
        assertTrue(bothDecision.allowed)
        assertTrue(bothDecision.plan.retryQuestionTranslation)
        assertTrue(bothDecision.plan.retryAnswerTranslation)

        // Existing translation text means the question meaning is not actually failed.
        val readyQuestionWithText = activeEnglishState(
            answerStatus = BilingualTranslationStatus.READY,
            questionTranslation = "已有题目释义",
            questionStatus = BilingualTranslationStatus.FAILED,
        )
        val none = TranslationRetryPolicy.plan(readyQuestionWithText, contextFor(readyQuestionWithText), true)
        assertFalse(none.allowed)
        assertEquals(TranslationRetryBlockReason.NO_FAILED_TRANSLATION, none.blockedReason)
    }

    @Test
    fun translationRetryPolicyExplainsEveryBlockedReasonAndNeverSilentlyRejects() {
        val generating = activeEnglishState(
            generating = true,
            answerStatus = BilingualTranslationStatus.FAILED,
        )
        val generatingDecision = TranslationRetryPolicy.plan(generating, contextFor(generating), true)
        assertFalse(generatingDecision.allowed)
        assertEquals(TranslationRetryBlockReason.GENERATING, generatingDecision.blockedReason)
        assertTrue(generatingDecision.message.isNotBlank())
        assertFalse(generatingDecision.plan.hasWork)

        // Primary answer failure is NOT a translation retry trigger; the user must retry the answer.
        val primaryFailed = activeEnglishState(
            answer = "",
            answerStatus = BilingualTranslationStatus.FAILED,
            answerPrimaryError = "network timeout",
        )
        val primaryDecision = TranslationRetryPolicy.plan(primaryFailed, contextFor(primaryFailed), true)
        assertFalse(primaryDecision.allowed)
        assertEquals(TranslationRetryBlockReason.PRIMARY_ANSWER_FAILED, primaryDecision.blockedReason)
        assertTrue(primaryDecision.message.contains("重试回答"))
        assertFalse(primaryDecision.plan.hasWork)

        val inProgress = activeEnglishState(
            answerChinese = "",
            answerStatus = BilingualTranslationStatus.STREAMING,
            questionTranslation = "",
            questionStatus = BilingualTranslationStatus.STREAMING,
        )
        val progressDecision = TranslationRetryPolicy.plan(inProgress, contextFor(inProgress), true)
        assertFalse(progressDecision.allowed)
        assertEquals(TranslationRetryBlockReason.TRANSLATION_IN_PROGRESS, progressDecision.blockedReason)
        assertEquals("翻译重试进行中，请稍候", progressDecision.message)

        val healthy = activeEnglishState(
            answerStatus = BilingualTranslationStatus.READY,
            questionTranslation = "题目中文释义",
            questionStatus = BilingualTranslationStatus.READY,
        )
        val nothing = TranslationRetryPolicy.plan(healthy, contextFor(healthy), true)
        assertFalse(nothing.allowed)
        assertEquals(TranslationRetryBlockReason.NO_FAILED_TRANSLATION, nothing.blockedReason)
        assertTrue(nothing.message.isNotBlank())

        val failed = activeEnglishState()
        val stale = TranslationRetryPolicy.plan(failed, context = null, contextStillCurrent = false)
        assertFalse(stale.allowed)
        assertEquals(TranslationRetryBlockReason.STALE_TURN, stale.blockedReason)
        assertTrue(stale.message.isNotBlank())

        val notCurrent = TranslationRetryPolicy.plan(failed, contextFor(failed), contextStillCurrent = false)
        assertFalse(notCurrent.allowed)
        assertEquals(TranslationRetryBlockReason.STALE_TURN, notCurrent.blockedReason)
    }

    @Test
    fun translationRetryContextRejectsLateCallbacksAfterTurnOrStateChanges() {
        val state = activeEnglishState()
        val context = contextFor(state)
        assertTrue(context.matchesActiveState(state))
        assertTrue(context.questionSnapshotMatches)
        assertFalse(context.matchesActiveState(state.copy(generating = true)))
        assertFalse(context.matchesActiveState(state.copy(answerError = "failed")))
        assertFalse(context.matchesActiveState(state.copy(activeQuestion = "A newer question?")))
        assertFalse(context.matchesActiveState(state.copy(activeQuestionId = 8L)))
        assertFalse(context.matchesActiveState(state.copy(activeQuestionRevision = 2)))
        assertFalse(context.matchesActiveState(state.copy(answer = "A different answer.")))
        assertFalse(context.matchesActiveState(state.copy(activeAnswerEffectiveLanguage = "zh-CN")))
        assertFalse(context.copy(turnId = "").matchesActiveState(state))

        // Topic switch to a new turn blocks the stale snapshot even if the new turn also failed translation.
        val switched = activeEnglishState(questionId = 8L)
        val switchedDecision = TranslationRetryPolicy.plan(
            state = switched,
            context = context,
            contextStillCurrent = false,
        )
        assertEquals(TranslationRetryBlockReason.STALE_TURN, switchedDecision.blockedReason)
        assertFalse(switchedDecision.allowed)

        // Snapshot answer paragraphs are derived only from the saved answer, never from translation text.
        assertEquals(2, contextFor(state.copy(answer = "First paragraph 38%.\n\nSecond paragraph 42ms.")).answerParagraphsForRetry().size)
        assertEquals(listOf("Single paragraph."), contextFor(state.copy(answer = "Single paragraph.")).answerParagraphsForRetry())
    }

    @Test
    fun primaryAnswerFailureNeverFabricatesTranslationFailure() {
        val streamingEnglish = activeEnglishState(
            answer = "",
            answerStatus = BilingualTranslationStatus.STREAMING,
            answerError = "",
            questionTranslation = "",
            questionStatus = BilingualTranslationStatus.STREAMING,
            retryMessage = "old response",
            retryBlocked = true,
        )
        val afterPrimary = streamingEnglish.translationStateAfterPrimaryFailure(
            isBilingualEnglishTurn = true,
            requestChineseTranslation = true,
        )
        assertEquals(BilingualTranslationStatus.IDLE, afterPrimary.answerTranslationStatus)
        assertEquals("", afterPrimary.answerTranslationError)
        assertEquals(BilingualTranslationStatus.IDLE, afterPrimary.activeQuestionTranslationStatus)
        assertEquals("", afterPrimary.activeQuestionTranslationError)
        assertEquals("", afterPrimary.translationRetryMessage)
        assertFalse(afterPrimary.translationRetryBlocked)
        assertFalse(afterPrimary.hasFailedTranslation())

        val withQuestionText = streamingEnglish.copy(activeQuestionTranslation = "已有题目释义").translationStateAfterPrimaryFailure(
            isBilingualEnglishTurn = true,
            requestChineseTranslation = true,
        )
        assertEquals(BilingualTranslationStatus.READY, withQuestionText.activeQuestionTranslationStatus)

        val noTranslationRequested = streamingEnglish.translationStateAfterPrimaryFailure(
            isBilingualEnglishTurn = true,
            requestChineseTranslation = false,
        )
        assertEquals(BilingualTranslationStatus.NOT_NEEDED, noTranslationRequested.activeQuestionTranslationStatus)
        assertEquals(BilingualTranslationStatus.IDLE, noTranslationRequested.answerTranslationStatus)

        // Chinese interview turns keep their existing translation state (unchanged behavior).
        val chineseTurn = InterviewState(
            language = "zh-CN",
            activeAnswerEffectiveLanguage = "zh-CN",
            answer = "我会用 Redis 缓存。",
            answerTranslationStatus = BilingualTranslationStatus.NOT_NEEDED,
            answerTranslationError = "keep",
            activeQuestionTranslation = "",
            activeQuestionTranslationStatus = BilingualTranslationStatus.NOT_NEEDED,
        ).translationStateAfterPrimaryFailure(
            isBilingualEnglishTurn = false,
            requestChineseTranslation = false,
        )
        assertEquals(BilingualTranslationStatus.NOT_NEEDED, chineseTurn.answerTranslationStatus)
        assertEquals("keep", chineseTurn.answerTranslationError)
        assertEquals(BilingualTranslationStatus.NOT_NEEDED, chineseTurn.activeQuestionTranslationStatus)

        // An actual translation failure stays failed and independent from primary answer state.
        val actualTranslationFailure = activeEnglishState(
            answerStatus = BilingualTranslationStatus.FAILED,
            answerError = "translation mismatched numbers",
        )
        assertTrue(actualTranslationFailure.hasFailedTranslation())
        assertEquals("translation mismatched numbers", actualTranslationFailure.answerTranslationError)
        assertTrue(actualTranslationFailure.answerError.isBlank())
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = File.createTempFile("translation-retry-", "").apply {
            delete()
            mkdirs()
        }
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun questionTranslationPersistenceUpdatesExistingTurnWithPrivacyTokenAndIdempotency() = withTempDir { dir ->
        val now = 1_799_300_000_000L
        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val sess = ctrl.startNewLiveSessionDetailed(
            company = "RetryCorp",
            position = "Staff Engineer",
            language = "en-US",
            persistImmediately = true,
        ).getOrThrow()
        val tok = ctrl.captureLiveWriteToken()!!
        val turnId = "turn-q-1"
        assertTrue(
            ctrl.recordLiveTurnDetailed(
                token = tok,
                turn = HistoryTurnRecord(
                    id = turnId,
                    timestampEpochMs = now + 1_000L,
                    question = "How did you cut p95 latency by 38%?",
                    questionTranslation = "",
                    aiSuggestedAnswer = "We cut p95 latency by 38% with Redis caching.",
                    aiSuggestedAnswerChinese = "",
                    answerLanguage = "en-US",
                    englishSpokenStyle = EnglishSpokenStyle.PROFESSIONAL.wireValue,
                ),
                language = "en-US",
            ).isSaved,
        )
        val before = ctrl.sessionById(sess.id)!!.turns.single()

        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(null, turnId, "空令牌").status,
        )
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(HistoryWriteToken("sess-other", 1L), turnId, "错误会话").status,
        )
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tok, "missing-turn", "不存在的轮次").status,
        )
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tok, turnId, "   ").status,
        )

        assertTrue(
            ctrl.updateTurnQuestionTranslation(
                tok,
                turnId,
                "你是如何用 Redis 缓存将 p95 延迟降低 38% 的？",
            ).isSaved,
        )
        val updated = ctrl.sessionById(sess.id)!!.turns.single()
        assertEquals("你是如何用 Redis 缓存将 p95 延迟降低 38% 的？", updated.questionTranslation)
        assertEquals(before.aiSuggestedAnswer, updated.aiSuggestedAnswer)
        assertEquals(before.candidateActualAnswer, updated.candidateActualAnswer)
        assertEquals(1, ctrl.sessionById(sess.id)!!.turns.size)

        // Idempotent repeat: SAVED and no duplicate turn / id drift.
        val updatedAtBeforeRepeat = ctrl.sessionById(sess.id)!!.updatedAtEpochMs
        assertTrue(
            ctrl.updateTurnQuestionTranslation(
                tok,
                turnId,
                "你是如何用 Redis 缓存将 p95 延迟降低 38% 的？",
            ).isSaved,
        )
        assertEquals(updatedAtBeforeRepeat, ctrl.sessionById(sess.id)!!.updatedAtEpochMs)
        assertEquals(1, ctrl.sessionById(sess.id)!!.turns.size)

        // Recording OFF -> stale token rejected and existing data unchanged.
        val updatedChina = ctrl.sessionById(sess.id)!!.turns.single().questionTranslation
        assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tok, turnId, "关录后绝不能写入").status,
        )
        assertEquals(updatedChina, ctrl.sessionById(sess.id)!!.turns.single().questionTranslation)
        assertTrue(ctrl.setRecordingEnabled(true).isSuccess)

        // Session switch invalidates the old token; no cross-session leak.
        val sess2 = ctrl.startNewLiveSessionDetailed(company = "Sess2", persistImmediately = true).getOrThrow()
        assertNotNull(sess2.id)
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tok, turnId, "切场后绝不能写入").status,
        )
        assertEquals(updatedChina, ctrl.sessionById(sess.id)!!.turns.single().questionTranslation)

        // Deleting the session rejects late update and never resurrects it.
        val tokSess2 = ctrl.captureLiveWriteToken()!!
        assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
        assertTrue(ctrl.recordLiveTurnDetailed(
            tokSess2,
            HistoryTurnRecord(id = "turn-s2", timestampEpochMs = now + 2_000L, question = "Q2", aiSuggestedAnswer = "A2"),
            "en-US",
        ).isSaved)
        assertTrue(ctrl.deleteSession(sess2.id))
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tokSess2, "turn-s2", "删除后绝不能复活").status,
        )
        assertNull(ctrl.sessionById(sess2.id))
    }

    @Test
    fun questionTranslationCoordinatorHandlesPendingPrimaryFailureAndRetriesOnce() = withTempDir { dir ->
        val now = 1_799_400_000_000L
        val failSessionWrites = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw java.io.IOException("injected disk failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        val sess = ctrl.startNewLiveSessionDetailed(
            company = "PendingCorp",
            position = "Backend",
            language = "en-US",
            persistImmediately = true,
        ).getOrThrow()
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        val tok = ctrl.captureLiveWriteToken()!!
        failSessionWrites.set(true)
        var state = coordinator.completeAnswerDelivery(
            completed = InterviewState(language = "en-US", activeAnswerEffectiveLanguage = "en-US"),
            rawOutput = "We cut p95 latency by 38%.",
            question = "How did you cut p95 latency by 38%?",
            displayQuestion = "How did you cut p95 latency by 38%?",
            requestChineseTranslation = false,
            historyWriteToken = tok,
            turnStartedAt = now + 1_000L,
            selectedResumeName = "ResumeA",
            recordTurn = { token, turn, lang, res, jd ->
                ctrl.recordLiveTurnDetailed(token, turn, lang, res, jd)
            },
            turnId = "turn-pending-q",
            answerLanguage = "en-US",
            englishSpokenStyle = EnglishSpokenStyle.NATURAL.wireValue,
            answerChineseOverride = "",
        )
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, state.liveHistorySaveStatus)
        assertEquals(1, state.unsavedHistoryTurnCount)

        // Late question translation lands while the primary turn is still pending -> updated in place,
        // never via the direct update callback, and never creating a duplicate turn.
        var directUpdateCalls = 0
        val (updatedPending, afterPending) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = state,
            controller = ctrl,
            token = tok,
            turnId = "turn-pending-q",
            questionTranslation = "你是如何将 p95 延迟降低 38% 的？",
            updateQuestionTranslation = { _, _, _ ->
                directUpdateCalls++
                LiveTurnRecordResult(LiveTurnRecordStatus.SAVED)
            },
        )
        assertTrue(updatedPending)
        assertEquals(0, directUpdateCalls)
        assertEquals(1, afterPending.unsavedHistoryTurnCount)
        assertEquals(0, coordinator.pendingQuestionTranslationUpdateCount())

        // Recover storage -> retry persists the turn ONCE with both primary data and late translation.
        failSessionWrites.set(false)
        val (retryOk, afterRetry) = coordinator.retryPendingSaves(ctrl, afterPending)
        assertTrue(retryOk)
        assertEquals(LiveHistorySaveStatus.SAVED, afterRetry.liveHistorySaveStatus)
        assertEquals(0, afterRetry.unsavedHistoryTurnCount)
        val persisted = ctrl.sessionById(sess.id)!!
        assertEquals(1, persisted.turns.size)
        assertEquals("turn-pending-q", persisted.turns.single().id)
        assertEquals("你是如何将 p95 延迟降低 38% 的？", persisted.turns.single().questionTranslation)
        assertEquals("We cut p95 latency by 38%.", persisted.turns.single().aiSuggestedAnswer)
    }

    @Test
    fun questionTranslationCoordinatorQueuesStorageFailureDedupsAndRecovers() = withTempDir { dir ->
        val now = 1_799_500_000_000L
        val failSessionWrites = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw java.io.IOException("injected disk failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        val sess = ctrl.startNewLiveSessionDetailed(
            company = "RetryCorp",
            position = "Backend",
            language = "en-US",
            persistImmediately = true,
        ).getOrThrow()
        val tok = ctrl.captureLiveWriteToken()!!
        val turnId = "turn-q-2"
        assertTrue(
            ctrl.recordLiveTurnDetailed(
                tok,
                HistoryTurnRecord(
                    id = turnId,
                    timestampEpochMs = now + 1_000L,
                    question = "How did you cut p95 latency by 38%?",
                    questionTranslation = "",
                    aiSuggestedAnswer = "We cut p95 latency by 38%.",
                ),
                "en-US",
            ).isSaved,
        )
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })

        failSessionWrites.set(true)
        val (saved1, failState1) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = InterviewState(language = "en-US"),
            controller = ctrl,
            token = tok,
            turnId = turnId,
            questionTranslation = "第一版题目释义",
            updateQuestionTranslation = { t, id, zh -> ctrl.updateTurnQuestionTranslation(t, id, zh) },
        )
        assertFalse(saved1)
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, failState1.liveHistorySaveStatus)
        assertEquals(1, failState1.unsavedHistoryTurnCount)
        assertEquals(1, coordinator.pendingQuestionTranslationUpdateCount())
        assertTrue(failState1.unsavedHistoryCanRetrySave)

        // Second translation update while storage still fails deduplicates by turnId; latest wins.
        val (saved2, failState2) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = failState1,
            controller = ctrl,
            token = tok,
            turnId = turnId,
            questionTranslation = "第二版题目释义",
            updateQuestionTranslation = { t, id, zh -> ctrl.updateTurnQuestionTranslation(t, id, zh) },
        )
        assertFalse(saved2)
        assertEquals(1, coordinator.pendingQuestionTranslationUpdateCount())
        assertEquals(1, failState2.unsavedHistoryTurnCount)

        failSessionWrites.set(false)
        val (retryOk, afterRetry) = coordinator.retryPendingSaves(ctrl, failState2)
        assertTrue(retryOk)
        assertEquals(LiveHistorySaveStatus.SAVED, afterRetry.liveHistorySaveStatus)
        assertEquals(0, afterRetry.unsavedHistoryTurnCount)
        assertEquals(0, coordinator.pendingQuestionTranslationUpdateCount())
        val turns = ctrl.sessionById(sess.id)!!.turns
        assertEquals("Retry MUST NOT duplicate turns", 1, turns.size)
        assertEquals("第二版题目释义", turns.single().questionTranslation)

        // Idempotent retry again: still one turn, same translation.
        val (retryAgain, _) = coordinator.retryPendingSaves(ctrl, afterRetry)
        assertTrue(retryAgain)
        assertEquals(1, ctrl.sessionById(sess.id)!!.turns.size)
        assertEquals("第二版题目释义", ctrl.sessionById(sess.id)!!.turns.single().questionTranslation)
    }

    @Test
    fun questionTranslationCoordinatorPurgesPendingOnPrivacyRevocationAndSessionSwitch() = withTempDir { dir ->
        val now = 1_799_600_000_000L
        val failSessionWrites = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw java.io.IOException("injected disk failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        val sess = ctrl.startNewLiveSessionDetailed(company = "PrivacyCorp", persistImmediately = true).getOrThrow()
        val tok = ctrl.captureLiveWriteToken()!!
        assertTrue(
            ctrl.recordLiveTurnDetailed(
                tok,
                HistoryTurnRecord(
                    id = "turn-q-priv",
                    timestampEpochMs = now + 1_000L,
                    question = "Q",
                    questionTranslation = "原释义",
                    aiSuggestedAnswer = "A",
                ),
                "en-US",
            ).isSaved,
        )
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        failSessionWrites.set(true)
        val (_, failState) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = InterviewState(language = "en-US"),
            controller = ctrl,
            token = tok,
            turnId = "turn-q-priv",
            questionTranslation = "撤权前待补写-MUST-NOT-WRITE",
            updateQuestionTranslation = { t, id, zh -> ctrl.updateTurnQuestionTranslation(t, id, zh) },
        )
        assertEquals(1, coordinator.pendingQuestionTranslationUpdateCount())
        failSessionWrites.set(false)
        assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
        val reconciledOff = coordinator.reconcile(ctrl, failState)
        assertEquals(0, coordinator.pendingQuestionTranslationUpdateCount())
        assertEquals(0, reconciledOff.unsavedHistoryTurnCount)
        assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tok, "turn-q-priv", "撤权后重试-MUST-NOT-WRITE").status,
        )
        assertEquals("原释义", ctrl.sessionById(sess.id)!!.turns.single().questionTranslation)

        // Session switch invalidates pending question translation updates; no leak to the new session.
        val tok2 = ctrl.captureLiveWriteToken()!!
        val sess2 = ctrl.startNewLiveSessionDetailed(company = "SwitchA", persistImmediately = true).getOrThrow()
        val tokSess2 = ctrl.captureLiveWriteToken()!!
        assertTrue(
            ctrl.recordLiveTurnDetailed(
                tokSess2,
                HistoryTurnRecord(id = "t-sw", timestampEpochMs = now + 2_000L, question = "Q2", aiSuggestedAnswer = "A2"),
                "en-US",
            ).isSaved,
        )
        failSessionWrites.set(true)
        val (_, failedSwitch) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = InterviewState(language = "en-US"),
            controller = ctrl,
            token = tokSess2,
            turnId = "t-sw",
            questionTranslation = "切场待补写-MUST-NOT-WRITE",
            updateQuestionTranslation = { t, id, zh -> ctrl.updateTurnQuestionTranslation(t, id, zh) },
        )
        assertEquals(1, coordinator.pendingQuestionTranslationUpdateCount())
        failSessionWrites.set(false)
        val sess3 = ctrl.startNewLiveSessionDetailed(company = "SwitchB", persistImmediately = true).getOrThrow()
        assertTrue(sess3.id != sess2.id && tok2.sessionId != sess3.id)
        coordinator.reconcile(ctrl, failedSwitch)
        assertEquals(0, coordinator.pendingQuestionTranslationUpdateCount())
        assertEquals(
            LiveTurnRecordStatus.PRIVACY_REJECTED,
            ctrl.updateTurnQuestionTranslation(tokSess2, "t-sw", "切场后-MUST-NOT-WRITE").status,
        )
        assertEquals("", ctrl.sessionById(sess2.id)!!.turns.single().questionTranslation)
    }

    @Test
    fun questionTranslationUpdateReturnsRestoreBlockedAndRecoversAfterRollback() = withTempDir { dir ->
        val now = 1_799_700_000_000L
        val baseCtrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val sess = baseCtrl.startNewLiveSessionDetailed(
            company = "BlockedCo",
            language = "en-US",
            persistImmediately = true,
        ).getOrThrow()
        val tokBase = baseCtrl.captureLiveWriteToken()!!
        val turnId = "t-blk-q"
        assertTrue(
            baseCtrl.recordLiveTurnDetailed(
                tokBase,
                HistoryTurnRecord(
                    id = turnId,
                    timestampEpochMs = now + 1_000L,
                    question = "Q",
                    aiSuggestedAnswer = "A 38%",
                ),
                "en-US",
            ).isSaved,
        )

        val writes = AtomicInteger(0)
        val failApplyWrites = AtomicBoolean(false)
        val blockedCtrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failApplyWrites.get() &&
                        file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR &&
                        writes.incrementAndGet() >= 2
                    ) {
                        throw java.io.IOException("mid-apply and rollback fail")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now + 3_500L },
        )
        val tokBeforeBlock = blockedCtrl.captureLiveWriteToken()!!
        val backup = InterviewHistoryBackupCodec.exportBackupBytes(
            listOf(
                sess.copy(company = "NewCo", updatedAtEpochMs = now + 2_000L),
                InterviewHistorySession(
                    id = "sess-blk-extra",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 1_500L,
                    turns = listOf(HistoryTurnRecord(id = "qe", question = "QE")),
                ),
            ),
            "0.0.8",
            now + 3_000L,
        ).getOrThrow()
        failApplyWrites.set(true)
        assertTrue(blockedCtrl.applyBackupRestore(blockedCtrl.previewBackupRestore(backup).getOrThrow()).isFailure)
        assertTrue("Restore recovery must be pending after failed rollback", blockedCtrl.state.value.restoreRecoveryPending)

        val blockedResult = blockedCtrl.updateTurnQuestionTranslation(tokBeforeBlock, turnId, "恢复阻塞释义")
        assertEquals(LiveTurnRecordStatus.RESTORE_BLOCKED, blockedResult.status)
        assertTrue(blockedResult.errorMessage.orEmpty().isNotBlank())

        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        val (savedBlocked, blockedState) = coordinator.recordTurnQuestionTranslationUpdate(
            currentState = InterviewState(language = "en-US"),
            controller = blockedCtrl,
            token = tokBeforeBlock,
            turnId = turnId,
            questionTranslation = "恢复阻塞释义",
            updateQuestionTranslation = { t, id, zh -> blockedCtrl.updateTurnQuestionTranslation(t, id, zh) },
        )
        assertFalse(savedBlocked)
        assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, blockedState.liveHistorySaveStatus)
        assertEquals(1, coordinator.pendingQuestionTranslationUpdateCount())
        assertTrue(blockedState.unsavedHistoryCanRetrySave)

        failApplyWrites.set(false)
        val (retryOk, afterRetry) = coordinator.retryPendingSaves(blockedCtrl, blockedState)
        assertTrue(retryOk)
        assertFalse(blockedCtrl.state.value.restoreRecoveryPending)
        assertEquals(LiveHistorySaveStatus.SAVED, afterRetry.liveHistorySaveStatus)
        assertEquals(0, coordinator.pendingQuestionTranslationUpdateCount())
        val restoredTurn = blockedCtrl.sessionById(sess.id)!!.turns.single { it.id == turnId }
        assertEquals("恢复阻塞释义", restoredTurn.questionTranslation)
        assertEquals("A 38%", restoredTurn.aiSuggestedAnswer)
    }
}
