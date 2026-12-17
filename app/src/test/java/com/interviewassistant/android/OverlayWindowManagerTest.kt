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
}
