package com.interviewassistant.android

import android.net.Uri

internal data class JdOcrImage(val uri: Uri, val label: String)

internal sealed interface JdOcrState {
    data object Hidden : JdOcrState
    data class Selection(val images: List<JdOcrImage>, val error: String = "") : JdOcrState
    data class Processing(val completedSlices: Int, val totalSlices: Int) : JdOcrState
    data class Preview(
        val draft: String,
        val imageCount: Int,
        val aiDraft: String? = null,
        val aiProcessing: Boolean = false,
        val aiError: String = "",
        val providerLabel: String = "",
        val visionResult: Boolean = false,
    ) : JdOcrState
    data class VisionProcessing(
        val images: List<JdOcrImage>,
        val providerLabel: String,
        val completedSlices: Int = 0,
        val totalSlices: Int = 0,
        val output: String = "",
    ) : JdOcrState
}
