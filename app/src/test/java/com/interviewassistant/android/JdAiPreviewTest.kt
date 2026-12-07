package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JdAiPreviewTest {
    @Test fun successfulOrganizationKeepsRawOcrSeparateFromEditableAiResult() {
        val original = JdOcrState.Preview("raw OCR requirements", 2, aiProcessing = true)

        val completed = finishJdAiPreview(original, "raw OCR requirements", "整理后的 JD", null)

        assertEquals("raw OCR requirements", completed?.draft)
        assertEquals("整理后的 JD", completed?.aiDraft)
        assertEquals(false, completed?.aiProcessing)
    }

    @Test fun blankAndFailedOrganizationKeepOriginalDraftWithoutAnAdoptableResult() {
        val original = JdOcrState.Preview("raw OCR", 1, aiProcessing = true)

        val empty = finishJdAiPreview(original, "raw OCR", "   ", null)
        val failed = finishJdAiPreview(original, "raw OCR", "partial", "HTTP 401")

        assertNull(empty?.aiDraft)
        assertTrue(empty?.aiError.orEmpty().isNotBlank())
        assertEquals("raw OCR", failed?.draft)
        assertNull(failed?.aiDraft)
        assertEquals("HTTP 401", failed?.aiError)
    }

    @Test fun changedSourceDraftRejectsAStaleOrganizationResult() {
        val current = JdOcrState.Preview("new draft", 1, aiProcessing = true)

        assertNull(finishJdAiPreview(current, "old draft", "stale result", null))
    }

    @Test fun cancellingOrganizationRetainsTheEditableOcrDraft() {
        val original = JdOcrState.Preview("raw OCR", 1, aiProcessing = true, aiDraft = "partial")

        val cancelled = cancelJdAiPreview(original)

        assertEquals("raw OCR", cancelled.draft)
        assertNull(cancelled.aiDraft)
        assertEquals(false, cancelled.aiProcessing)
    }

    @Test fun failedOrEmptyVisionResultReturnsToTheSameSelectedImages() {
        val images = emptyList<JdOcrImage>()
        val processing = JdOcrState.VisionProcessing(images, "Selected · vision-model")

        val failed = finishJdVisionResult(processing, "partial", "HTTP 401") as JdOcrState.Selection
        val empty = finishJdVisionResult(processing, "", null) as JdOcrState.Selection

        assertEquals(images, failed.images)
        assertTrue(failed.error.contains("401"))
        assertEquals(images, empty.images)
        assertTrue(empty.error.isNotBlank())
    }

    @Test fun completedVisionResultIsSeparatePreviewAndDoesNotMutateExistingJd() {
        val images = emptyList<JdOcrImage>()
        val processing = JdOcrState.VisionProcessing(images, "Selected · vision-model")
        val oldJd = "existing JD"

        val preview = finishJdVisionResult(processing, "AI result", null) as JdOcrState.Preview

        assertEquals("AI result", preview.aiDraft)
        assertTrue(preview.visionResult)
        assertEquals("existing JD", oldJd)
    }

    @Test fun cancellingVisionReturnsToSelectionSoImagesCanBeRetriedOrChanged() {
        val images = emptyList<JdOcrImage>()
        val processing = JdOcrState.VisionProcessing(images, "Selected · vision-model", output = "partial")

        val selection = cancelJdOcrState(processing) as JdOcrState.Selection

        assertEquals(images, selection.images)
        assertTrue(selection.error.contains("取消"))
    }


    @Test fun truncatedVisionRetainsVisibleTextAndWarningForManualReview() {
        val processing = JdOcrState.VisionProcessing(emptyList(), "DeepSeek")
        val warning = "DeepSeek 输出达到长度上限，回答可能不完整。请缩短材料后重试"
        val result = finishJdVisionResult(processing, "职责一：开发 API", warning)
        assertTrue(result is JdOcrState.Preview)
        val preview = result as JdOcrState.Preview
        assertEquals("职责一：开发 API", preview.aiDraft)
        assertEquals(warning, preview.aiError)
        assertTrue(preview.visionResult)
    }

    @Test fun truncatedOrganizationRetainsRawDraftAndPartialAiResult() {
        val original = JdOcrState.Preview("original OCR", 1, aiProcessing = true)
        val result = finishJdAiPreview(original, "original OCR", "职责一", "AI 输出达到长度上限")
        assertEquals("original OCR", result?.draft)
        assertEquals("职责一", result?.aiDraft)
        assertTrue(result!!.aiError.contains("长度上限"))
    }

    @Test fun truncationWithNoVisibleBodyNeverCreatesEmptyPreview() {
        val result = finishJdVisionResult(JdOcrState.VisionProcessing(emptyList(), "DeepSeek"),
            "", "DeepSeek 输出达到长度上限")
        assertTrue(result is JdOcrState.Selection)
    }

}
