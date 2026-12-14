package com.interviewassistant.android

internal enum class OverlayTextSpanKind {
    BOLD,
    INLINE_CODE,
    CODE_BLOCK,
}

internal data class OverlayTextSpan(
    val start: Int,
    val end: Int,
    val kind: OverlayTextSpanKind,
)

internal data class OverlayFormattedText(
    val text: String,
    val spans: List<OverlayTextSpan>,
)

internal object OverlayCustomization {
    private const val AUTOMATIC_HEIGHT_RATIO = 0.55f
    const val DEFAULT_FONT_SIZE_SP = 15f
    const val MIN_FONT_SIZE_SP = 12f
    const val MAX_FONT_SIZE_SP = 22f

    fun automaticHeightLimit(availableHeight: Int): Int =
        (availableHeight * AUTOMATIC_HEIGHT_RATIO).toInt().coerceAtLeast(1)

    fun automaticHeight(
        baselineHeight: Int,
        renderedAnswerHeight: Int,
        baselineAnswerHeight: Int,
        availableHeight: Int,
        enabled: Boolean = true,
        collapsed: Boolean = false,
        collapsedHeight: Int = 0,
    ): Int {
        if (collapsed) return collapsedHeight.coerceAtMost(availableHeight)
        if (!enabled) return baselineHeight.coerceAtMost(availableHeight)
        val heightLimit = automaticHeightLimit(availableHeight)
        val cappedBaseline = baselineHeight.coerceAtMost(heightLimit)
        val growth = (renderedAnswerHeight - baselineAnswerHeight).coerceAtLeast(0)
        return (cappedBaseline + growth).coerceAtMost(heightLimit)
    }

    fun clampDimension(value: Int, minimum: Int, maximum: Int): Int =
        value.coerceIn(minimum.coerceAtMost(maximum), maximum)

    fun clampPosition(value: Int, panelSize: Int, availableSize: Int): Int =
        value.coerceIn(0, (availableSize - panelSize).coerceAtLeast(0))

    fun clampTransparency(value: Float): Float = value.coerceIn(0f, 0.75f)

    fun clampFontSizeSp(value: Float): Float = value.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP)

    fun questionFontSizeSp(answerFontSizeSp: Float): Float =
        (clampFontSizeSp(answerFontSizeSp) - 1f).coerceAtLeast(11f)

    fun windowFlags(baseFlags: Int, securePrivacy: Boolean, secureFlag: Int): Int =
        if (securePrivacy) baseFlags or secureFlag else baseFlags and secureFlag.inv()

    fun clampHistoryCursor(cursor: Int?, historySize: Int): Int? =
        if (cursor == null || historySize <= 0) null else cursor.coerceIn(0, historySize - 1)

    fun stepHistoryPrevious(
        currentCursor: Int?,
        historySize: Int,
        currentMatchesLastTurn: Boolean = false,
    ): Int? {
        if (historySize <= 0) return null
        if (currentCursor == null) {
            val target = if (currentMatchesLastTurn && historySize > 1) historySize - 2 else historySize - 1
            return target.coerceAtLeast(0)
        }
        return (currentCursor - 1).coerceAtLeast(0)
    }

    fun stepHistoryNext(currentCursor: Int?, historySize: Int): Int? {
        if (currentCursor == null || historySize <= 0) return null
        val next = currentCursor + 1
        return if (next >= historySize) null else next
    }
}

internal object OverlayMarkdown {
    private val blockRegex = Regex("```[^\\n]*\\r?\\n([\\s\\S]*?)```")
    private val inlineRegex = Regex("`([^`\\n]+)`|\\*\\*([^\\n*]+?)\\*\\*")
    private val headingRegex = Regex("^#{1,3}\\s+(.+)$")

    fun parse(raw: String): OverlayFormattedText {
        if (raw.isEmpty()) return OverlayFormattedText("", emptyList())
        val output = StringBuilder(raw.length)
        val spans = mutableListOf<OverlayTextSpan>()
        var cursor = 0
        for (match in blockRegex.findAll(raw)) {
            if (match.range.first > cursor) {
                appendProse(raw.substring(cursor, match.range.first), output, spans)
            }
            val code = match.groupValues[1].trimEnd('\r', '\n')
            val start = output.length
            output.append(code)
            val end = output.length
            if (end > start) {
                spans.add(OverlayTextSpan(start, end, OverlayTextSpanKind.CODE_BLOCK))
            }
            cursor = match.range.last + 1
        }
        if (cursor < raw.length) {
            appendProse(raw.substring(cursor), output, spans)
        }
        return OverlayFormattedText(output.toString(), spans)
    }

    private fun appendProse(
        text: String,
        output: StringBuilder,
        spans: MutableList<OverlayTextSpan>,
    ) {
        val lines = text.split('\n')
        lines.forEachIndexed { lineIndex, rawLine ->
            val heading = headingRegex.matchEntire(rawLine.trimEnd('\r'))
            if (heading != null) {
                val start = output.length
                appendInline(heading.groupValues[1], output, spans)
                val end = output.length
                if (end > start) {
                    spans.add(OverlayTextSpan(start, end, OverlayTextSpanKind.BOLD))
                }
            } else {
                appendInline(rawLine, output, spans)
            }
            if (lineIndex < lines.lastIndex) output.append('\n')
        }
    }

    private fun appendInline(
        line: String,
        output: StringBuilder,
        spans: MutableList<OverlayTextSpan>,
    ) {
        var cursor = 0
        for (match in inlineRegex.findAll(line)) {
            if (match.range.first > cursor) {
                output.append(line, cursor, match.range.first)
            }
            val code = match.groups[1]?.value
            val bold = match.groups[2]?.value
            val start = output.length
            if (code != null) {
                output.append(code)
                if (output.length > start) {
                    spans.add(OverlayTextSpan(start, output.length, OverlayTextSpanKind.INLINE_CODE))
                }
            } else if (bold != null) {
                output.append(bold)
                if (output.length > start) {
                    spans.add(OverlayTextSpan(start, output.length, OverlayTextSpanKind.BOLD))
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < line.length) {
            output.append(line, cursor, line.length)
        }
    }
}
