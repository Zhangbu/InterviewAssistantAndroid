package com.interviewassistant.android

internal enum class JdImportChoice { PREVIEW, APPEND, REPLACE }

internal fun ocrSliceRanges(
    imageHeight: Int,
    sliceHeight: Int = 2_400,
    overlap: Int = 240,
): List<IntRange> {
    require(imageHeight > 0) { "Image height must be positive" }
    require(sliceHeight > 0 && overlap >= 0 && overlap < sliceHeight) {
        "Slice overlap must be smaller than the slice height"
    }

    val slices = mutableListOf<IntRange>()
    var top = 0
    while (top < imageHeight) {
        val bottomExclusive = minOf(top + sliceHeight, imageHeight)
        slices += top until bottomExclusive
        if (bottomExclusive == imageHeight) break
        top = bottomExclusive - overlap
    }
    return slices
}

internal data class OcrSliceBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal fun rawBoundsForUprightSlice(
    exifOrientation: Int,
    rawWidth: Int,
    rawHeight: Int,
    uprightRange: IntRange,
): OcrSliceBounds {
    val start = uprightRange.first
    val endExclusive = uprightRange.last + 1
    return when (exifOrientation) {
        3, 4 -> OcrSliceBounds(0, rawHeight - endExclusive, rawWidth, rawHeight - start)
        5, 6 -> OcrSliceBounds(start, 0, endExclusive, rawHeight)
        7, 8 -> OcrSliceBounds(rawWidth - endExclusive, 0, rawWidth - start, rawHeight)
        else -> OcrSliceBounds(0, start, rawWidth, endExclusive)
    }
}

internal fun cleanOcrText(text: String): String = text.lineSequence()
    .map(String::trim)
    .filter(String::isNotEmpty)
    .joinToString("\n")

internal fun mergeOcrSliceText(previous: String, next: String): String {
    val previousLines = cleanOcrText(previous).lines()
    val nextLines = cleanOcrText(next).lines()
    val previousOverlapLines = previousLines.takeLast(MAX_OVERLAP_LINES)
        .map(String::normalizedOcrLine)
        .toSet()
    val uniqueNextLines = nextLines.filterIndexed { index, line ->
        index >= MAX_OVERLAP_LINES || line.normalizedOcrLine() !in previousOverlapLines
    }
    return (previousLines + uniqueNextLines).joinToString("\n")
}

internal fun combineOcrScripts(chinese: String, latin: String): String {
    val chineseLines = cleanOcrText(chinese).lines()
    val seen = chineseLines.map(String::normalizedOcrLine).toMutableSet()
    val additionalLatinLines = cleanOcrText(latin).lines().filter { line ->
        val normalizedLine = line.normalizedOcrLine()
        seen.add(normalizedLine) && chineseLines.none { chineseLine ->
            chineseLine.containsAllLatinTermsFrom(line)
        }
    }
    return (chineseLines + additionalLatinLines).joinToString("\n")
}

private fun String.normalizedOcrLine(): String = lowercase().filterNot(Char::isWhitespace)

private fun String.containsAllLatinTermsFrom(candidate: String): Boolean {
    val candidateTerms = candidate.latinTerms()
    val sharedTerms = latinTerms().intersect(candidateTerms)
    return sharedTerms.size >= MIN_SHARED_LATIN_TERMS &&
        sharedTerms.size.toFloat() / candidateTerms.size >= MIN_SHARED_LATIN_TERM_RATIO
}

private fun String.latinTerms(): Set<String> = LATIN_TERM_REGEX.findAll(this)
    .map { it.value.lowercase() }
    .toSet()

private val LATIN_TERM_REGEX = Regex("[\\p{IsLatin}\\p{N}]{2,}")
private const val MIN_SHARED_LATIN_TERMS = 2
private const val MIN_SHARED_LATIN_TERM_RATIO = 0.7f
private const val MAX_OVERLAP_LINES = 8

internal fun canApplyOcrResult(requestId: Long, currentRequestId: Long, cancelled: Boolean): Boolean =
    !cancelled && requestId == currentRequestId

internal fun applyOcrJd(existing: String, recognized: String, choice: JdImportChoice): String = when (choice) {
    JdImportChoice.PREVIEW -> existing
    JdImportChoice.APPEND -> listOf(existing.trim(), recognized.trim())
        .filter(String::isNotEmpty)
        .joinToString("\n\n")
    JdImportChoice.REPLACE -> recognized.trim()
}

internal fun finishJdAiPreview(
    preview: JdOcrState.Preview,
    sourceDraft: String,
    output: String,
    error: String?,
): JdOcrState.Preview? {
    if (!preview.aiProcessing || preview.draft != sourceDraft) return null
    return preview.copy(aiProcessing = false,
        aiDraft = output.takeIf { error == null && it.isNotBlank() },
        aiError = error ?: if (output.isBlank()) "AI 没有返回可预览的正文，请重试。" else "")
}

internal fun cancelJdAiPreview(preview: JdOcrState.Preview): JdOcrState.Preview = preview.copy(
    aiProcessing = false,
    aiDraft = null,
    aiError = "已取消 AI 整理，原始 OCR 草稿已保留。",
)

internal fun finishJdVisionResult(
    processing: JdOcrState.VisionProcessing,
    output: String,
    error: String?,
): JdOcrState = if (error == null && output.isNotBlank()) {
    JdOcrState.Preview("", processing.images.size, aiDraft = output,
        providerLabel = processing.providerLabel, visionResult = true)
} else {
    JdOcrState.Selection(processing.images, error ?: "AI 没有返回可预览的正文，请重试。")
}

internal fun cancelJdOcrState(current: JdOcrState): JdOcrState = when (current) {
    is JdOcrState.VisionProcessing -> JdOcrState.Selection(current.images, "已取消 AI 识图；原截图选择仍保留。")
    else -> JdOcrState.Hidden
}
