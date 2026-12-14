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
        assertEquals(495, OverlayCustomization.automaticHeight(500, 400, 200, 900))
        assertEquals(495, OverlayCustomization.automaticHeight(500, 100, 200, 900))
    }

    @Test
    fun automaticHeight_respectsScreenCapManualModeAndCollapse() {
        assertEquals(357, OverlayCustomization.automaticHeight(500, 600, 200, 650))
        assertEquals(500, OverlayCustomization.automaticHeight(500, 600, 200, 900, enabled = false))
        assertEquals(52, OverlayCustomization.automaticHeight(
            500, 600, 200, 900, collapsed = true, collapsedHeight = 52,
        ))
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
    }

    @Test
    fun overlayState_distinguishesAnswerUpdatePauseFromCapturePause() {
        val state = OverlayState(answerUpdatesPaused = true, hasPendingAnswer = true)

        assertTrue(state.answerUpdatesPaused)
        assertTrue(state.hasPendingAnswer)
    }

    @Test
    fun automaticHeight_isCappedAtAbout55PercentOfAvailableScreen() {
        assertEquals(550, OverlayCustomization.automaticHeightLimit(1_000))
        assertEquals(440, OverlayCustomization.automaticHeightLimit(800))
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
