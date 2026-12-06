package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrJdProcessingTest {
    @Test
    fun longScreenshotSlicesStayInReadingOrderAndOverlap() {
        assertEquals(
            listOf(0 until 1000, 800 until 1800, 1600 until 2400),
            ocrSliceRanges(imageHeight = 2400, sliceHeight = 1000, overlap = 200),
        )
    }

    @Test
    fun uprightSlicesMapToRawBoundsForAllEightExifOrientations() {
        val first = 50..149
        val second = 250..349

        assertEquals(OcrSliceBounds(0, 50, 400, 150), rawBoundsForUprightSlice(1, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 50, 400, 150), rawBoundsForUprightSlice(2, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 850, 400, 950), rawBoundsForUprightSlice(3, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 850, 400, 950), rawBoundsForUprightSlice(4, 400, 1000, first))
        assertEquals(OcrSliceBounds(50, 0, 150, 1000), rawBoundsForUprightSlice(5, 400, 1000, first))
        assertEquals(OcrSliceBounds(50, 0, 150, 1000), rawBoundsForUprightSlice(6, 400, 1000, first))
        assertEquals(OcrSliceBounds(250, 0, 350, 1000), rawBoundsForUprightSlice(7, 400, 1000, first))
        assertEquals(OcrSliceBounds(250, 0, 350, 1000), rawBoundsForUprightSlice(8, 400, 1000, first))

        val firstMirrored270 = rawBoundsForUprightSlice(7, 400, 1000, first)
        val secondMirrored270 = rawBoundsForUprightSlice(7, 400, 1000, second)
        assertTrue(secondMirrored270.left < firstMirrored270.left)
    }

    @Test
    fun adjacentSlicesRemoveRepeatedBoundaryLines() {
        assertEquals(
            "岗位职责\n负责后端开发\n任职要求\n熟悉 Kotlin",
            mergeOcrSliceText("岗位职责\n负责后端开发\n任职要求", "任职要求\n熟悉 Kotlin"),
        )
    }

    @Test
    fun overlappingSlicesRemoveRepeatedLinesEvenWhenOcrAddsLinesBeforeThem() {
        assertEquals(
            "岗位职责\n负责后端开发\n任职要求\n新片段识别到的唯一内容",
            mergeOcrSliceText(
                "岗位职责\n负责后端开发\n任职要求",
                "任职要求\n负责后端开发\n新片段识别到的唯一内容",
            ),
        )
    }

    @Test
    fun emptyAndWhitespaceOnlyLinesAreDiscarded() {
        assertEquals("Java\n中文沟通", cleanOcrText("  \nJava  \n \t\n中文沟通\n"))
        assertTrue(cleanOcrText(" \n\t ").isEmpty())
    }

    @Test
    fun chineseAndLatinResultsCombineWithoutRepeatingSharedLines() {
        assertEquals(
            "岗位职责\n使用 Kotlin\nBackend Engineer",
            combineOcrScripts("岗位职责\n使用 Kotlin", "使用 Kotlin\nBackend Engineer"),
        )
    }

    @Test
    fun latinRecognizerAlternateRenderingDoesNotRepeatTermsAlreadyReadInChineseLine() {
        assertEquals(
            "岗位要求：熟悉 Java、Kotlin 和 MySQL",
            combineOcrScripts(
                "岗位要求：熟悉 Java、Kotlin 和 MySQL",
                "R: Z Java, Kotlin žg MySQL",
            ),
        )
    }

    @Test
    fun cancelledOrSupersededRequestCannotApplyItsResult() {
        assertFalse(canApplyOcrResult(requestId = 4, currentRequestId = 5, cancelled = false))
        assertFalse(canApplyOcrResult(requestId = 5, currentRequestId = 5, cancelled = true))
        assertTrue(canApplyOcrResult(requestId = 5, currentRequestId = 5, cancelled = false))
    }

    @Test
    fun explicitAppendAndReplacePreserveExistingValueUntilChosen() {
        assertEquals("Existing JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.PREVIEW))
        assertEquals("Existing JD\n\nNew JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.APPEND))
        assertEquals("New JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.REPLACE))
    }
}
