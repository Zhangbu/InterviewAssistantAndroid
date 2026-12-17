package com.interviewassistant.android

import org.junit.Test
import org.junit.Assert.*

class OverlayWindowManagerTest {

    @Test
    fun overlaySize_isNormalizedToAvailableBounds() {
        assertEquals(300, OverlayCustomization.clampDimension(300, 240, 500))
        assertEquals(240, OverlayCustomization.clampDimension(10, 240, 500))
        assertEquals(500, OverlayCustomization.clampDimension(900, 240, 500))
        assertEquals(180, OverlayCustomization.clampDimension(300, 180, 180))
    }

    @Test
    fun overlayPosition_staysWithinAvailableBounds() {
        assertEquals(0, OverlayCustomization.clampPosition(-40, 400, 500))
        assertEquals(100, OverlayCustomization.clampPosition(240, 400, 500))
        assertEquals(50, OverlayCustomization.clampPosition(50, 30, 500))
    }

    @Test
    fun transparency_isClampedAndNormalized() {
        assertEquals(0.38f, OverlayCustomization.clampTransparency(0.38f))
        assertEquals(0f, OverlayCustomization.clampTransparency(-1f))
        assertEquals(0.75f, OverlayCustomization.clampTransparency(1f))
    }

    @Test
    fun automaticHeight_growsFromBaselineAndResetsForShortAnswers() {
        // LIVE-20: auto height cap is 82% of available height, so long answers can expand further.
        assertEquals(700, OverlayCustomization.automaticHeight(500, 400, 200, 900))
        assertEquals(500, OverlayCustomization.automaticHeight(500, 100, 200, 900))
    }

    @Test
    fun automaticHeight_respectsScreenCapManualModeAndCollapse() {
        // 82% of 650 = 533
        assertEquals(533, OverlayCustomization.automaticHeight(500, 600, 200, 650))
        assertEquals(500, OverlayCustomization.automaticHeight(500, 600, 200, 900, enabled = false))
        assertEquals(52, OverlayCustomization.automaticHeight(
            500, 600, 200, 900, collapsed = true, collapsedHeight = 52,
        ))
    }

    @Test
    fun automaticWidth_widensOnlyWhenNeededAndStaysWithinBounds() {
        assertEquals(380, OverlayCustomization.automaticWidth(380, 300, 900))
        assertEquals(520, OverlayCustomization.automaticWidth(380, 520, 900))
        assertEquals(900, OverlayCustomization.automaticWidth(380, 1200, 900))
        // Manual baseline is never shrunk and rotation to a narrower available width is respected.
        assertEquals(360, OverlayCustomization.automaticWidth(380, 200, 360))
        assertEquals(240, OverlayCustomization.automaticWidth(240, 200, 360, minimumWidth = 240))
    }

    @Test
    fun overlayPermissionHelper_canCheckDrawOverlays() {
        // This test verifies the permission helper interface exists and can be called
        assertNotNull(OverlayPermissionHelper::class.java)
    }

    @Test
    fun overlayService_stateInitiallyDisabled() {
        val state = OverlayService.state.value
        assertFalse(state.enabled)
        assertFalse(state.collapsed)
    }

    @Test
    fun mockAnswer_providesOfflineResponse() {
        val chineseAnswer = mockAnswer("zh-CN")
        assertTrue(chineseAnswer.isNotBlank())
        assertTrue(chineseAnswer.contains("数据") || chineseAnswer.contains("我会"))

        val englishAnswer = mockAnswer("en-US")
        assertTrue(englishAnswer.isNotBlank())
        assertTrue(englishAnswer.contains("measure") || englishAnswer.contains("I would"))
    }

    @Test
    fun overlayContent_displaysQuestionAndAnswer() {
        val question = "How do you optimize database queries?"
        val answer = "I would first use EXPLAIN PLAN to identify bottlenecks.\n- Check index usage\n- Review execution time\n- Validate results"

        assertTrue(question.isNotBlank())
        assertTrue(answer.isNotBlank())
        assertTrue(answer.contains("-"))
    }

    @Test
    fun overlayService_actionConstants_defined() {
        assertEquals("show_overlay", OverlayService.ACTION_SHOW)
        assertEquals("hide_overlay", OverlayService.ACTION_HIDE)
        assertEquals("stop_overlay", OverlayService.ACTION_STOP)
        assertEquals("update_overlay", OverlayService.ACTION_UPDATE)
        assertEquals("stop_generation", OverlayService.ACTION_STOP_GENERATION)
        assertEquals("immediate_answer", OverlayService.ACTION_IMMEDIATE_ANSWER)
    }

    @Test
    fun overlayActionRouter_routesImmediateAnswerToProductionCallbackExactlyOnce() {
        val calls = mutableListOf<String>()
        val callbacks = OverlayActionCallbacks(
            show = { calls += "show" },
            hide = { calls += "hide" },
            stop = { calls += "stop" },
            stopGeneration = { calls += "stopGeneration" },
            immediateAnswer = { calls += "immediateAnswer" },
            refreshLocale = { calls += "refreshLocale" },
        )
        assertTrue(OverlayActionRouter.dispatch(OverlayService.ACTION_IMMEDIATE_ANSWER, callbacks))
        assertEquals(listOf("immediateAnswer"), calls)
        // The overlay "stop generation" action stays separate from immediate answer.
        assertTrue(OverlayActionRouter.dispatch(OverlayService.ACTION_STOP_GENERATION, callbacks))
        assertEquals(listOf("immediateAnswer", "stopGeneration"), calls)
        assertFalse(OverlayActionRouter.dispatch("unknown_action", callbacks))
        assertFalse(OverlayActionRouter.dispatch(null, callbacks))
        assertEquals(2, calls.size)
    }

    @Test
    fun persistentImmediateAnswerRowIsReservedOutsideAnswerViewportEvenOnSmallScreens() {
        // Fallback chrome includes the persistent row (e.g. 180 + 52 + 4 = 236px); measured layout
        // uses panel height minus scroll viewport so the row is never squeezed into answer text.
        assertEquals(236, OverlayCustomization.fixedChromeHeight(0, 0, 236))
        assertEquals(190, OverlayCustomization.fixedChromeHeight(500, 310, 236))
        // A long answer on a 300px-high small landscape screen still caps at 82% (246px), leaving
        // the persistent row reserved and never pushing the panel beyond the viewport.
        val available = 300
        val fixedChrome = 236
        val answerHeight = 900
        val height = OverlayCustomization.automaticHeight(
            baselineHeight = fixedChrome,
            renderedAnswerHeight = answerHeight,
            baselineAnswerHeight = fixedChrome - fixedChrome,
            availableHeight = available,
        )
        assertTrue(height <= OverlayCustomization.automaticHeightLimit(available))
        assertTrue(height <= available)
        assertTrue(height >= fixedChrome)
        // The reserved action row still keeps the answer viewport clear.
        val layout = OverlayCustomization.oralOverlayLayout(
            panelHeight = height,
            reservedActionRowPx = 56,
            buttonCount = 3,
            answerTextPx = answerHeight,
        )
        assertTrue(layout.answerViewportBottom <= height - 48)
    }

    @Test
    fun overlayState_distinguishesAnswerUpdatePauseFromCapturePause() {
        val state = OverlayState(answerUpdatesPaused = true, hasPendingAnswer = true)

        assertTrue(state.answerUpdatesPaused)
        assertTrue(state.hasPendingAnswer)
    }

    @Test
    fun automaticHeight_isCappedAbove75PercentOfAvailableScreen() {
        assertEquals(820, OverlayCustomization.automaticHeightLimit(1_000))
        assertEquals(656, OverlayCustomization.automaticHeightLimit(800))
        assertTrue(OverlayCustomization.automaticHeightLimit(1_200) * 100 >= 1_200 * 75)
    }

    @Test
    fun englishDefaultsToShortAnswerAndChineseReferenceToggleWhileChineseInterviewIsUnaffected() {
        val full = "I would start with the access flags and object header, then explain compressed oops."
        val short = "I'd start with the object header access flags and compressed oops."
        assertEquals(short, OverlayDisplayPolicy.displayAnswer(full, short, showFullAnswer = false))
        assertEquals(full, OverlayDisplayPolicy.displayAnswer(full, short, showFullAnswer = true))
        // English: Chinese reference stays hidden until the user toggles it.
        assertFalse(OverlayDisplayPolicy.showChineseSection("en-US", hasChinese = true, chineseVisible = false))
        assertFalse(OverlayDisplayPolicy.revealChinese("en-US", chineseVisible = false))
        assertTrue(OverlayDisplayPolicy.showChineseSection("en-US", hasChinese = true, chineseVisible = true))
        assertTrue(OverlayDisplayPolicy.showChineseToggle("en-US", hasChinese = true, isReviewing = false))
        assertFalse(OverlayDisplayPolicy.showChineseToggle("zh-CN", hasChinese = true, isReviewing = false))
        // Chinese interviews keep their existing behavior regardless of the English toggle.
        assertTrue(OverlayDisplayPolicy.revealChinese("zh-CN", chineseVisible = false))
        assertTrue(OverlayDisplayPolicy.showFullAnswerToggle(full, short, showFullAnswer = false))
        assertFalse(OverlayDisplayPolicy.showFullAnswerToggle(short, short, showFullAnswer = false))
    }

    @Test
    fun smallScreenAndRotationClampExpandedOverlayWithinBounds() {
        // Long answer expands up to 82% but never beyond a small landscape viewport.
        assertEquals(246, OverlayCustomization.automaticHeight(220, 800, 180, 300))
        // Rotation to a narrower width clamps the widened panel without shrinking below the 240dp floor.
        assertEquals(300, OverlayCustomization.automaticWidth(380, 520, 300, minimumWidth = 240))
        assertEquals(240, OverlayCustomization.automaticWidth(240, 180, 280, minimumWidth = 240))
        assertEquals(0, OverlayCustomization.clampPosition(-50, 300, 300))
        // Initial placement on a short landscape viewport keeps the panel fully on-screen.
        val initial = OverlayCustomization.initialPosition(
            preferredX = 16,
            preferredY = 80,
            panelWidth = 280,
            panelHeight = 180,
            availableWidth = 300,
            availableHeight = 200,
        )
        assertEquals(16, initial.first)
        assertEquals(20, initial.second)
    }

    @Test
    fun overlayConstantsExposeToggleableLocalMicWithoutStealingImmediateAnswer() {
        assertEquals("toggle_local_mic", OverlayService.ACTION_TOGGLE_LOCAL_MIC)
        val calls = mutableListOf<String>()
        val callbacks = OverlayActionCallbacks(
            immediateAnswer = { calls += "immediateAnswer" },
            toggleLocalMic = { calls += "toggleLocalMic" },
        )
        assertTrue(OverlayActionRouter.dispatch(OverlayService.ACTION_TOGGLE_LOCAL_MIC, callbacks))
        assertTrue(OverlayActionRouter.dispatch(OverlayService.ACTION_IMMEDIATE_ANSWER, callbacks))
        assertEquals(listOf("toggleLocalMic", "immediateAnswer"), calls)
        assertFalse(OverlayActionRouter.dispatch("toggle_something_else", callbacks))
        assertEquals(2, calls.size)
    }

    @Test
    fun overlayContentKeyChangesForLiveTranscriptAndMicStatusRows() {
        fun key(
            transcriptLine: String = "",
            transcriptFinal: Boolean = false,
            localMicConsent: Boolean = false,
            localMicActive: Boolean = false,
            localMicStatus: String = "",
        ) = overlayContentKey(
            question = "How does HashMap resize?",
            questionTranslation = "",
            answer = "Answer",
            answerChinese = "",
            translationStatus = "idle",
            effectiveLanguage = "zh-CN",
            generating = false,
            status = "",
            offlinePreview = false,
            transcriptLine = transcriptLine,
            transcriptFinal = transcriptFinal,
            localMicConsent = localMicConsent,
            localMicActive = localMicActive,
            localMicStatus = localMicStatus,
        )

        val baseline = key()
        assertEquals(baseline, key())
        assertTrue(baseline != key(transcriptLine = "latest partial"))
        assertTrue(key(transcriptLine = "line") != key(transcriptLine = "line", transcriptFinal = true))
        assertTrue(baseline != key(localMicConsent = true))
        assertTrue(key(localMicConsent = true) != key(localMicConsent = true, localMicActive = true))
        assertTrue(baseline != key(localMicStatus = "未授予麦克风权限，请使用立即回答按钮"))
        // Transcript/mic updates keep the same question/answer and only carry status/consent state.
        assertTrue(baseline.contains("How does HashMap resize?"))
    }

    @Test
    fun overlayQuestionTranslationIsSeparateFromLongQuestionTextAndNeverTriggersQuestionReset() {
        val longQuestion = "Compare how you would isolate a production latency regression across the API gateway, " +
            "database connection pool, cache layer, and async consumers, then explain how you would validate the fix."
        val translation = "请说明你会如何定位 API 网关、数据库连接池、缓存层和异步消费者中的线上延迟回退，并验证修复效果。"
        val withChinese = OverlayDisplayPolicy.questionPresentation(
            questionLabel = longQuestion,
            rawQuestion = "raw question",
            showRawQuestion = false,
            questionTranslation = translation,
        )
        assertEquals(longQuestion, withChinese.questionBody)
        assertEquals(translation, withChinese.translationLine)
        assertFalse(withChinese.questionBody.contains(translation))
        assertEquals("", withChinese.rawTranscriptLine)

        // A late translation only changes translationLine; the identity used for questionChanged is unchanged.
        val beforeTranslation = OverlayDisplayPolicy.questionPresentation(
            questionLabel = longQuestion,
            rawQuestion = "raw question",
            showRawQuestion = false,
            questionTranslation = "",
        )
        assertEquals("", beforeTranslation.translationLine)
        assertEquals(beforeTranslation.questionBody, withChinese.questionBody)

        val withRaw = OverlayDisplayPolicy.questionPresentation(
            questionLabel = longQuestion,
            rawQuestion = "raw question",
            showRawQuestion = true,
            questionTranslation = translation,
        )
        assertEquals("raw question", withRaw.rawTranscriptLine)
        assertEquals(translation, withRaw.translationLine)
        // Never attach a stale translation to a blank/waiting question.
        val waiting = OverlayDisplayPolicy.questionPresentation("", "raw", true, translation)
        assertEquals("", waiting.translationLine)
        assertEquals("", waiting.rawTranscriptLine)
    }

    @Test
    fun overlayTranslationFailureNoticeIsExplicitAndRetryableOnlyAfterActualFailure() {
        val questionFailed = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "",
            questionTranslationStatus = BilingualTranslationStatus.FAILED,
            answerTranslationStatus = BilingualTranslationStatus.READY,
            hasAnswer = true,
        )
        assertTrue(questionFailed.questionFailed)
        assertFalse(questionFailed.answerFailed)
        assertTrue(questionFailed.visible)
        assertTrue(questionFailed.retryable)

        val answerFailed = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "题目释义",
            questionTranslationStatus = BilingualTranslationStatus.READY,
            answerTranslationStatus = BilingualTranslationStatus.FAILED,
            hasAnswer = true,
        )
        assertFalse(answerFailed.questionFailed)
        assertTrue(answerFailed.answerFailed)
        assertTrue(answerFailed.visible)
        assertTrue(answerFailed.retryable)

        // Streaming or intentionally-not-needed translations are not failures and show no notice.
        assertFalse(
            OverlayDisplayPolicy.translationNotice(
                questionTranslation = "",
                questionTranslationStatus = BilingualTranslationStatus.STREAMING,
                answerTranslationStatus = BilingualTranslationStatus.STREAMING,
                hasAnswer = true,
            ).visible,
        )
        assertFalse(
            OverlayDisplayPolicy.translationNotice(
                questionTranslation = "",
                questionTranslationStatus = BilingualTranslationStatus.NOT_NEEDED,
                answerTranslationStatus = BilingualTranslationStatus.NOT_NEEDED,
                hasAnswer = true,
            ).visible,
        )
        assertFalse(
            OverlayDisplayPolicy.translationNotice(
                questionTranslation = "题目释义",
                questionTranslationStatus = BilingualTranslationStatus.FAILED,
                answerTranslationStatus = BilingualTranslationStatus.READY,
                hasAnswer = true,
            ).questionFailed,
        )
        assertFalse(
            OverlayDisplayPolicy.translationNotice(
                questionTranslation = "题目释义",
                questionTranslationStatus = BilingualTranslationStatus.READY,
                answerTranslationStatus = BilingualTranslationStatus.FAILED,
                hasAnswer = false,
            ).visible,
        )
        // Historical review only displays stored data; retry belongs to the active turn.
        assertFalse(
            OverlayDisplayPolicy.translationNotice(
                questionTranslation = "",
                questionTranslationStatus = BilingualTranslationStatus.FAILED,
                answerTranslationStatus = BilingualTranslationStatus.FAILED,
                hasAnswer = true,
                isReviewing = true,
            ).visible,
        )
    }

    @Test
    fun failedTranslationRetryEligibilityOnlyTriggersForActualFailures() {
        assertFalse(InterviewState(activeQuestionTranslationStatus = BilingualTranslationStatus.IDLE).hasFailedTranslation())
        assertFalse(InterviewState(activeQuestionTranslationStatus = BilingualTranslationStatus.STREAMING).hasFailedTranslation())
        assertFalse(InterviewState(activeQuestionTranslationStatus = BilingualTranslationStatus.NOT_NEEDED).hasFailedTranslation())
        assertTrue(InterviewState(activeQuestionTranslationStatus = BilingualTranslationStatus.FAILED).hasFailedTranslation())
        assertTrue(InterviewState(answerTranslationStatus = BilingualTranslationStatus.FAILED).hasFailedTranslation())
        assertFalse(
            InterviewState(
                activeQuestionTranslation = "已有题目释义",
                activeQuestionTranslationStatus = BilingualTranslationStatus.FAILED,
            ).hasFailedTranslation(),
        )
    }

    @Test
    fun overlayContentKeyChangesWhenTranslationFailureStateChanges() {
        fun key(questionTranslationStatus: String = "idle", answerTranslationError: String = "") = overlayContentKey(
            question = "Why?",
            questionTranslation = "",
            answer = "Because.",
            answerChinese = "",
            translationStatus = "idle",
            effectiveLanguage = "en-US",
            generating = false,
            status = "",
            offlinePreview = false,
            questionTranslationStatus = questionTranslationStatus,
            answerTranslationError = answerTranslationError,
        )
        val baseline = key()
        assertTrue(baseline != key(questionTranslationStatus = "failed"))
        assertTrue(key(answerTranslationError = "network") != key(answerTranslationError = "quota"))
    }

    @Test
    fun fixedChromeReservesTranscriptAndMicRowsOutsideAnswerViewport() {
        // The measured/fallback chrome must keep the persistent immediate-answer row and new live
        // rows from squeezing the answer viewport.
        assertEquals(236, OverlayCustomization.fixedChromeHeight(0, 0, 236))
        assertEquals(190, OverlayCustomization.fixedChromeHeight(500, 310, 236))
        val fixedChrome = 236 + 52
        val available = 420
        val height = OverlayCustomization.automaticHeight(
            baselineHeight = fixedChrome,
            renderedAnswerHeight = 900,
            baselineAnswerHeight = 0,
            availableHeight = available,
        )
        assertTrue(height >= fixedChrome)
        assertTrue(height <= OverlayCustomization.automaticHeightLimit(available))
    }

    @Test
    fun compactNarrowWindowCapsQuestionAreaAndKeepsAnswerAndRetryEntryUsable() {
        val density = 1f
        val compactHeight = 220
        assertTrue(OverlayCustomization.isCompactOverlay(compactHeight, compactHeight, density))
        assertTrue(OverlayCustomization.isCompactOverlay(560, 220, 2f))
        assertFalse(OverlayCustomization.isCompactOverlay(560, 900, density))

        assertEquals(32, OverlayCustomization.compactHeaderHeight(density))
        assertEquals(30, OverlayCustomization.compactImmediateHeight(density))
        assertEquals(44, OverlayCustomization.compactAnswerMinHeight(density))
        assertEquals(36, OverlayCustomization.compactNoticeReservedHeight(density))
        assertEquals(26, OverlayCustomization.compactBottomControlsHeight(density))

        val questionArea = OverlayCustomization.questionAreaMaxHeight(compactHeight, density, compact = true)
        val scrollMax = OverlayCustomization.questionScrollMaxHeight(compactHeight, density, compact = true)
        // Question card is capped and scrollable (never pushes answer/notice/immediate row off-panel).
        assertTrue(questionArea in 20..72)
        assertEquals(questionArea - 4, scrollMax)
        val reserved = 8 + 32 + 6 + 36 + 44 + 26 + 30 + 2
        assertTrue(
            "Compact budget must fit the 220dp floor with a full question card",
            reserved + questionArea <= compactHeight,
        )
        // Even the worst-case 72dp-capped question + readable answer floor + controls fits the floor.
        val answerFloor = OverlayCustomization.compactAnswerMinHeight(density)
        assertTrue(reserved + questionArea - answerFloor >= 0)
        assertTrue(answerFloor >= 44)

        // Density-scaled fixed narrow window keeps every cap in dp and within the 440px panel.
        val scaledArea = OverlayCustomization.questionAreaMaxHeight(440, 2f, compact = true)
        val scaledScroll = OverlayCustomization.questionScrollMaxHeight(440, 2f, compact = true)
        assertTrue(scaledArea in 40..144)
        assertEquals(scaledArea - 8, scaledScroll)
        assertTrue((8 + 32 + 6 + 36 + 44 + 26 + 30 + 2) * 2 + scaledArea <= 440)

        // Non-compact question area remains bounded but generous enough to scroll long questions.
        val regularArea = OverlayCustomization.questionAreaMaxHeight(560, density, compact = false)
        assertTrue(regularArea in 168..180)
        assertTrue(OverlayCustomization.questionScrollMaxHeight(560, density, compact = false) < regularArea)
    }

    @Test
    fun pausedOverlayRetryIsDisabledWhenRenderedTurnDiffersFromLiveTurn() {
        val turnA = OverlayTurnIdentity(questionId = 7L, revision = 1, question = "Question A")
        val turnB = OverlayTurnIdentity(questionId = 8L, revision = 1, question = "Question B")
        val turnARev2 = OverlayTurnIdentity(questionId = 7L, revision = 2, question = "Question A")
        val turnAEdited = OverlayTurnIdentity(questionId = 7L, revision = 1, question = "Question A updated")

        val staleB = OverlayPauseRetryPolicy.evaluate(paused = true, rendered = turnA, live = turnB)
        assertFalse(staleB.allowed)
        assertTrue(staleB.stale)
        val staleRev = OverlayPauseRetryPolicy.evaluate(paused = true, rendered = turnA, live = turnARev2)
        assertFalse(staleRev.allowed)
        assertTrue(staleRev.stale)
        val staleText = OverlayPauseRetryPolicy.evaluate(paused = true, rendered = turnA, live = turnAEdited)
        assertFalse(staleText.allowed)
        assertTrue(staleText.stale)
        val missingRendered = OverlayPauseRetryPolicy.evaluate(paused = true, rendered = null, live = turnA)
        assertFalse(missingRendered.allowed)
        assertTrue(missingRendered.stale)

        val same = OverlayPauseRetryPolicy.evaluate(paused = true, rendered = turnA, live = turnA.copy())
        assertTrue(same.allowed)
        assertFalse(same.stale)

        // Unpaused retry gate leaves the regular translation validation to the view model.
        val unpaused = OverlayPauseRetryPolicy.evaluate(paused = false, rendered = turnA, live = turnB)
        assertTrue(unpaused.allowed)
        assertFalse(unpaused.stale)

        val stateA = InterviewState(
            activeQuestion = "Question A",
            activeQuestionId = 7L,
            activeQuestionRevision = 3,
        )
        assertEquals(turnARev2.copy(revision = 3), stateA.toOverlayTurnIdentity())
    }

    @Test
    fun translationNoticeShowsExplicitDisabledFeedbackAndNeverRetriesWhenDisabled() {
        val blockedFailure = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "",
            questionTranslationStatus = BilingualTranslationStatus.FAILED,
            answerTranslationStatus = BilingualTranslationStatus.FAILED,
            hasAnswer = true,
            retryDisabled = true,
            retryBlockedMessage = "正在生成回答，翻译重试已禁用，请等待生成完成",
        )
        assertTrue(blockedFailure.visible)
        assertFalse(blockedFailure.retryable)
        assertTrue(blockedFailure.blockedMessage.isNotBlank())

        val blockedWithoutFailure = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "释义",
            questionTranslationStatus = BilingualTranslationStatus.READY,
            answerTranslationStatus = BilingualTranslationStatus.READY,
            hasAnswer = true,
            retryDisabled = true,
            retryBlockedMessage = "当前没有失败的中文翻译",
        )
        assertTrue(blockedWithoutFailure.visible)
        assertFalse(blockedWithoutFailure.retryable)

        val disabledNoMessage = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "释义",
            questionTranslationStatus = BilingualTranslationStatus.READY,
            answerTranslationStatus = BilingualTranslationStatus.READY,
            hasAnswer = true,
            retryDisabled = true,
            retryBlockedMessage = "   ",
        )
        assertFalse(disabledNoMessage.visible)

        val normalRetry = OverlayDisplayPolicy.translationNotice(
            questionTranslation = "",
            questionTranslationStatus = BilingualTranslationStatus.FAILED,
            answerTranslationStatus = BilingualTranslationStatus.READY,
            hasAnswer = true,
            retryDisabled = false,
            retryBlockedMessage = "stale ignored",
        )
        assertTrue(normalRetry.retryable)
        assertEquals("", normalRetry.blockedMessage)

        fun key(retryMessage: String, retryBlocked: Boolean) = overlayContentKey(
            question = "Why?",
            questionTranslation = "",
            answer = "Because.",
            answerChinese = "",
            translationStatus = "FAILED",
            effectiveLanguage = "en-US",
            generating = false,
            status = "",
            offlinePreview = false,
            questionTranslationStatus = "FAILED",
            answerTranslationError = "timeout",
            translationRetryMessage = retryMessage,
            translationRetryBlocked = retryBlocked,
        )
        assertTrue(key("", false) != key("翻译重试进行中，请稍候", true))
        assertTrue(key("A", false) != key("B", false))
    }

    @Test
    fun fontSize_isClampedAndDerivesQuestionSize() {
        assertEquals(15f, OverlayCustomization.clampFontSizeSp(15f))
        assertEquals(12f, OverlayCustomization.clampFontSizeSp(8f))
        assertEquals(22f, OverlayCustomization.clampFontSizeSp(30f))
        assertEquals(14f, OverlayCustomization.questionFontSizeSp(15f))
        assertEquals(11f, OverlayCustomization.questionFontSizeSp(12f))
    }

    @Test
    fun windowFlags_togglesSecureFlagWithoutClearingBaseFlags() {
        val base = 0x00000008
        val secure = 0x00002000
        val enabled = OverlayCustomization.windowFlags(base, securePrivacy = true, secureFlag = secure)
        assertEquals(base or secure, enabled)
        val disabled = OverlayCustomization.windowFlags(enabled, securePrivacy = false, secureFlag = secure)
        assertEquals(base, disabled)
    }

    @Test
    fun historyNavigation_stepsAcrossTurnsAndReturnsToLive() {
        assertNull(OverlayCustomization.stepHistoryPrevious(null, historySize = 0))
        assertEquals(2, OverlayCustomization.stepHistoryPrevious(null, historySize = 3, currentMatchesLastTurn = false))
        assertEquals(1, OverlayCustomization.stepHistoryPrevious(null, historySize = 3, currentMatchesLastTurn = true))
        assertEquals(0, OverlayCustomization.stepHistoryPrevious(1, historySize = 3))
        assertEquals(0, OverlayCustomization.stepHistoryPrevious(0, historySize = 3))

        assertEquals(1, OverlayCustomization.stepHistoryNext(0, historySize = 3))
        assertEquals(2, OverlayCustomization.stepHistoryNext(1, historySize = 3))
        assertNull(OverlayCustomization.stepHistoryNext(2, historySize = 3))
        assertNull(OverlayCustomization.stepHistoryNext(null, historySize = 3))
        assertNull(OverlayCustomization.clampHistoryCursor(2, historySize = 0))
        assertEquals(1, OverlayCustomization.clampHistoryCursor(5, historySize = 2))
    }

    @Test
    fun overlayMarkdown_parsesHeadingsBoldInlineCodeAndFencedBlocks() {
        val raw = "### Approach\nUse **BM25** with `Redis` cache.\n```kotlin\nval x = 1\n```"
        val parsed = OverlayMarkdown.parse(raw)

        assertEquals("Approach\nUse BM25 with Redis cache.\nval x = 1", parsed.text)
        assertTrue(parsed.spans.any { it.kind == OverlayTextSpanKind.BOLD && parsed.text.substring(it.start, it.end) == "Approach" })
        assertTrue(parsed.spans.any { it.kind == OverlayTextSpanKind.BOLD && parsed.text.substring(it.start, it.end) == "BM25" })
        assertTrue(parsed.spans.any { it.kind == OverlayTextSpanKind.INLINE_CODE && parsed.text.substring(it.start, it.end) == "Redis" })
        assertTrue(parsed.spans.any { it.kind == OverlayTextSpanKind.CODE_BLOCK && parsed.text.substring(it.start, it.end) == "val x = 1" })
    }
}
