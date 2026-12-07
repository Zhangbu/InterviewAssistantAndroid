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

internal data class OcrTextLine(
    val text: String,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
    val sliceIndex: Int = 0,
)

internal fun mergeOcrSliceLines(lines: List<OcrTextLine>, imageHeight: Int? = null): List<OcrTextLine> {
    val ordered = lines.filter { it.text.isNotBlank() }.sortedBy(OcrTextLine::top)
    val merged = mutableListOf<OcrTextLine>()
    ordered.forEach { candidate ->
        val duplicateIndex = merged.indexOfLast { existing -> existing.isSamePhysicalLine(candidate) }
        if (duplicateIndex < 0) {
            merged += candidate
        } else if (candidate.text.length > merged[duplicateIndex].text.length) {
            merged[duplicateIndex] = candidate
        }
    }

    val last = merged.lastOrNull()
    val medianHeight = merged.map { it.bottom - it.top }.sorted().let { heights ->
        heights.getOrNull(heights.size / 2) ?: 0
    }
    if (last != null && imageHeight != null && medianHeight > 0 &&
        imageHeight - last.bottom <= BOTTOM_EDGE_NOISE_MARGIN &&
        last.bottom - last.top < medianHeight * BOTTOM_NOISE_MAX_HEIGHT_RATIO &&
        last.right - last.left < imageWidthEstimate(merged) * BOTTOM_NOISE_MAX_WIDTH_RATIO
    ) {
        merged.removeAt(merged.lastIndex)
    }
    return merged
}

private fun OcrTextLine.isSamePhysicalLine(other: OcrTextLine): Boolean {
    if (sliceIndex == other.sliceIndex) return false
    val verticalOverlap = minOf(bottom, other.bottom) - maxOf(top, other.top)
    val shorterHeight = minOf(bottom - top, other.bottom - other.top)
    if (shorterHeight <= 0 || verticalOverlap.toFloat() / shorterHeight < MIN_LINE_VERTICAL_OVERLAP) return false
    val horizontalOverlap = minOf(right, other.right) - maxOf(left, other.left)
    val shorterWidth = minOf(right - left, other.right - other.left)
    return shorterWidth > 0 && horizontalOverlap.toFloat() / shorterWidth >= MIN_LINE_HORIZONTAL_OVERLAP
}

private fun imageWidthEstimate(lines: List<OcrTextLine>): Int = lines.maxOfOrNull(OcrTextLine::right) ?: 0

internal fun cleanOcrText(text: String): String = text.lineSequence()
    .map(String::trim)
    .filter(String::isNotEmpty)
    .map(String::removeOcrSeparatorBeforeHan)
    .joinToString("\n")

private fun String.removeOcrSeparatorBeforeHan(): String =
    if (startsWith('|') && getOrNull(1)?.isHanCharacter() == true) drop(1) else this

internal fun mergeOcrSliceText(previous: String, next: String): String {
    val previousLines = cleanOcrText(previous).lines()
    val nextLines = cleanOcrText(next).lines()
    val previousOverlapLines = previousLines.takeLast(MAX_OVERLAP_LINES)
    val previousNormalizedLines = previousOverlapLines.map(String::normalizedOcrLine).toSet()
    val uniqueNextLines = nextLines.filterIndexed { index, line ->
        index >= MAX_OVERLAP_LINES || line.normalizedOcrLine() !in previousNormalizedLines
    }
    return (previousLines + uniqueNextLines).joinToString("\n")
}

internal data class OcrScriptResult(
    val chinese: String,
    val latin: String,
    val chineseLines: List<OcrTextLine> = emptyList(),
    val latinLines: List<OcrTextLine> = emptyList(),
)

internal fun combineOcrScripts(chinese: String, latin: String): String {
    val cleanChinese = cleanOcrText(chinese)
    if (cleanChinese.any(Char::isHanCharacter)) return cleanChinese
    return cleanOcrText(latin).ifBlank { cleanChinese }
}

internal fun combineOcrImageSlices(slices: List<OcrScriptResult>, imageHeight: Int? = null): String {
    val useChinese = slices.any { slice -> cleanOcrText(slice.chinese).any(Char::isHanCharacter) }
    val selectedLines = slices.flatMap { slice ->
        if (useChinese) slice.chineseLines else slice.latinLines.ifEmpty { slice.chineseLines }
    }
    if (selectedLines.isNotEmpty()) {
        val mergedLines = mergeOcrSliceLines(selectedLines, imageHeight)
        return removeRecruitingScreenshotChrome(mergedLines.joinToString("\n", transform = OcrTextLine::text))
    }
    val selectedSlices = slices.map { slice ->
        if (useChinese) cleanOcrText(slice.chinese)
        else cleanOcrText(slice.latin).ifBlank { cleanOcrText(slice.chinese) }
    }
    val mergedSlices = selectedSlices.fold("") { previous, next -> mergeOcrSliceText(previous, next) }
    return removeRecruitingScreenshotChrome(mergedSlices)
}

internal fun removeRecruitingScreenshotChrome(text: String): String {
    val lines = cleanOcrText(text).lines()
    val detailsIndex = lines.indexOfFirst(String::isJobDetailsHeading)
    if (detailsIndex < 0) return lines.joinToString("\n")

    val bodyIndex = (detailsIndex + 1 until lines.size).firstOrNull { index ->
        lines[index].isJobDescriptionHeading() || lines[index].isLikelyJobDescriptionParagraph()
    } ?: return lines.joinToString("\n")
    return lines.drop(bodyIndex).joinToString("\n")
}

private fun String.normalizedOcrLine(): String = lowercase().filterNot(Char::isWhitespace)

private fun String.normalizedHeader(): String = filter(Char::isLetterOrDigit)

private fun String.isJobDetailsHeading(): Boolean {
    val normalized = normalizedHeader()
    return normalized == JOB_DETAILS_HEADING ||
        (normalized.length == JOB_DETAILS_HEADING.length && editDistance(normalized, JOB_DETAILS_HEADING) <= 1)
}

private fun String.isJobDescriptionHeading(): Boolean = normalizedHeader() in JD_SECTION_HEADINGS

private fun String.isLikelyJobDescriptionParagraph(): Boolean {
    val contentLength = count(Char::isLetterOrDigit)
    val bullet = firstOrNull()?.let { it in JD_BULLET_MARKERS } == true
    return contentLength >= if (bullet) MIN_BULLET_CONTENT_LENGTH else MIN_PARAGRAPH_CONTENT_LENGTH
}

private fun editDistance(first: String, second: String): Int {
    var previousRow = IntArray(second.length + 1) { it }
    var currentRow = IntArray(second.length + 1)
    for (firstIndex in first.indices) {
        currentRow[0] = firstIndex + 1
        for (secondIndex in second.indices) {
            val substitutionCost = if (first[firstIndex] == second[secondIndex]) 0 else 1
            currentRow[secondIndex + 1] = minOf(
                currentRow[secondIndex] + 1,
                previousRow[secondIndex + 1] + 1,
                previousRow[secondIndex] + substitutionCost,
            )
        }
        val oldPreviousRow = previousRow
        previousRow = currentRow
        currentRow = oldPreviousRow
    }
    return previousRow[second.length]
}

private fun Char.isHanCharacter(): Boolean = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

private const val MAX_OVERLAP_LINES = 8
private const val MIN_LINE_VERTICAL_OVERLAP = 0.55f
private const val MIN_LINE_HORIZONTAL_OVERLAP = 0.50f
private const val BOTTOM_EDGE_NOISE_MARGIN = 36
private const val BOTTOM_NOISE_MAX_HEIGHT_RATIO = 0.72f
private const val BOTTOM_NOISE_MAX_WIDTH_RATIO = 0.28f
private const val MIN_BULLET_CONTENT_LENGTH = 8
private const val MIN_PARAGRAPH_CONTENT_LENGTH = 18
private const val JOB_DETAILS_HEADING = "职位详情"
private val JD_BULLET_MARKERS = setOf('•', '·', '●', '▪', '-', '‐', '–', '—', ',', '，', '、', '|', '.')
private val JD_SECTION_HEADINGS = setOf("职责", "工作职责", "岗位职责", "职责描述", "职位描述",
    "任职要求", "岗位要求", "职位要求", "加分项", "优先条件")

internal fun canApplyOcrResult(requestId: Long, currentRequestId: Long, cancelled: Boolean): Boolean =
    !cancelled && requestId == currentRequestId

internal fun applyOcrJd(existing: String, recognized: String, choice: JdImportChoice): String = when (choice) {
    JdImportChoice.PREVIEW -> existing
    JdImportChoice.APPEND -> listOf(existing.trim(), recognized.trim())
        .filter(String::isNotEmpty)
        .joinToString("\n\n")
    JdImportChoice.REPLACE -> recognized.trim()
}

internal fun isJdOutputLimitError(error: String?): Boolean = error?.contains("输出达到长度上限") == true

internal fun finishJdAiPreview(
    preview: JdOcrState.Preview,
    sourceDraft: String,
    output: String,
    error: String?,
): JdOcrState.Preview? {
    if (!preview.aiProcessing || preview.draft != sourceDraft) return null
    return preview.copy(aiProcessing = false,
        aiDraft = output.takeIf { (error == null || isJdOutputLimitError(error)) && it.isNotBlank() },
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
): JdOcrState = if ((error == null || isJdOutputLimitError(error)) && output.isNotBlank()) {
    JdOcrState.Preview("", processing.images.size, aiDraft = output,
        providerLabel = processing.providerLabel, visionResult = true, aiError = error.orEmpty())
} else {
    JdOcrState.Selection(processing.images, error ?: "AI 没有返回可预览的正文，请重试。")
}

internal fun cancelJdOcrState(current: JdOcrState): JdOcrState = when (current) {
    is JdOcrState.VisionProcessing -> JdOcrState.Selection(current.images, "已取消 AI 识图；原截图选择仍保留。")
    else -> JdOcrState.Hidden
}
