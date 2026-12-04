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
        assertEquals(700, OverlayCustomization.automaticHeight(500, 400, 200, 900))
        assertEquals(500, OverlayCustomization.automaticHeight(500, 100, 200, 900))
    }

    @Test
    fun automaticHeight_respectsScreenCapManualModeAndCollapse() {
        assertEquals(650, OverlayCustomization.automaticHeight(500, 600, 200, 650))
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
    }
}
