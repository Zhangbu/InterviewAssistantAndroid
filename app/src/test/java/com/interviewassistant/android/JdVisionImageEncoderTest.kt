package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class JdVisionImageEncoderTest {
    @Test fun visionSlicesStayReadableWithoutUpscalingSmallImages() {
        assertEquals(1600 to 800, scaledVisionSize(3200, 1600))
        assertEquals(213 to 1600, scaledVisionSize(800, 6000))
        assertEquals(480 to 240, scaledVisionSize(480, 240))
    }

    @Test fun extremeLandscapeSlicesAreRejectedBeforeOversizedRegionDecode() {
        assertThrows(IllegalArgumentException::class.java) { visionSliceHeight(10_500) }
    }
}
