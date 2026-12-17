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
    /** LIVE-20: adaptive overlay may grow up to 82% of available height (>75% answer focus). */
    private const val AUTOMATIC_HEIGHT_RATIO = 0.82f

    internal data class OralOverlayLayout(
        val answerViewportBottom: Int,
        val buttonRowHeight: Int,
        val buttonWidth: Int,
        val backgroundOverlayAlpha: Int,
    )

    /**
     * LIVE-10: the action row (latest/raw/return) is reserved below the answer viewport so buttons
     * never cover answer text, and the panel background stays opaque enough to keep text readable.
     */
    fun oralOverlayLayout(
        panelHeight: Int,
        reservedActionRowPx: Int,
        buttonCount: Int,
        answerTextPx: Int,
    ): OralOverlayLayout {
        val row = reservedActionRowPx.coerceAtLeast(48).coerceAtMost(panelHeight.coerceAtLeast(1))
        val viewportBottom = (panelHeight - row).coerceAtLeast(0)
        val width = if (buttonCount <= 0) 0 else ((panelHeight.coerceAtLeast(320) - 64) / buttonCount).coerceAtLeast(64)
        val alpha = 232.coerceAtMost(255)
        return OralOverlayLayout(viewportBottom, row, width, alpha)
    }
    const val DEFAULT_FONT_SIZE_SP = 15f
    const val MIN_FONT_SIZE_SP = 12f
    const val MAX_FONT_SIZE_SP = 22f
    const val FONT_SIZE_PREF_KEY = "font_size_sp"
    const val LEGACY_FONT_SIZE_PREF_KEY = "answer_font_size"

    data class FontSizePreferenceResolution(
        val fontSizeSp: Float,
        val migratedFromLegacy: Boolean,
        val legacyKeyPresent: Boolean,
    )

    private fun preferenceFloat(value: Any?): Float? = when (value) {
        is Number -> value.toFloat()
        is String -> value.trim().toFloatOrNull()
        else -> null
    }?.takeIf { it.isFinite() }

    /** Migrates the pre-merge answer_font_size preference into font_size_sp without losing the user's choice. */
    fun resolveAnswerFontSizePreference(newValue: Any?, legacyValue: Any?): FontSizePreferenceResolution {
        val newSize = preferenceFloat(newValue)?.let(::clampFontSizeSp)
        val legacySize = preferenceFloat(legacyValue)?.let(::clampFontSizeSp)
        return when {
            newSize != null -> FontSizePreferenceResolution(newSize, migratedFromLegacy = false, legacyKeyPresent = legacyValue != null)
            legacySize != null -> FontSizePreferenceResolution(legacySize, migratedFromLegacy = true, legacyKeyPresent = true)
            else -> FontSizePreferenceResolution(DEFAULT_FONT_SIZE_SP, migratedFromLegacy = false, legacyKeyPresent = legacyValue != null)
        }
    }
    fun automaticHeightLimit(availableHeight: Int): Int =
        (availableHeight * AUTOMATIC_HEIGHT_RATIO).toInt().coerceAtLeast(1)

    /** LIVE-20: widens beyond the manual baseline only when content requires it, clamped to bounds. */
    fun automaticWidth(
        baselineWidth: Int,
        desiredContentWidth: Int,
        availableWidth: Int,
        minimumWidth: Int = 0,
    ): Int {
        val max = availableWidth.coerceAtLeast(1)
        val min = minimumWidth.coerceIn(0, max)
        return maxOf(baselineWidth, desiredContentWidth).coerceIn(min, max)
    }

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

    /**
     * Fixed overlay chrome (header/actions plus the persistent immediate-answer row) that must stay
     * reserved below the answer viewport. When laid out, the real non-scroll height wins; otherwise
     * the computed fallback (which includes the persistent row) is used.
     */
    fun fixedChromeHeight(panelHeight: Int, scrollHeight: Int, fallbackChromeHeight: Int): Int =
        if (panelHeight > 0 && scrollHeight > 0) {
            (panelHeight - scrollHeight).coerceAtLeast(0)
        } else {
            fallbackChromeHeight.coerceAtLeast(0)
        }

    fun clampPosition(value: Int, panelSize: Int, availableSize: Int): Int =
        value.coerceIn(0, (availableSize - panelSize).coerceAtLeast(0))

    /** Initial placement stays fully visible on small screens and after rotation. */
    fun initialPosition(
        preferredX: Int,
        preferredY: Int,
        panelWidth: Int,
        panelHeight: Int,
        availableWidth: Int,
        availableHeight: Int,
    ): Pair<Int, Int> = clampPosition(preferredX, panelWidth, availableWidth) to
        clampPosition(preferredY, panelHeight, availableHeight)

    fun clampTransparency(value: Float): Float = value.coerceIn(0f, 0.75f)

    /**
     * P1 fixed narrow window (240x220dp floor): when the panel baseline/available height is
     * constrained, reserve space for the question area, retry notice and readable English answer,
     * and hide secondary chrome rows instead of letting the question card squeeze the answer to 0.
     */
    fun isCompactOverlay(panelHeightPx: Int, availableHeightPx: Int, density: Float): Boolean {
        val scale = density.coerceAtLeast(0.5f)
        val threshold = (340f * scale).toInt().coerceAtLeast(1)
        return minOf(panelHeightPx, availableHeightPx).coerceAtLeast(0) < threshold
    }

    fun compactHeaderHeight(density: Float): Int =
        (32f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

    fun compactImmediateHeight(density: Float): Int =
        (30f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

    /**
     * Readable English answer floor in compact mode: the answer label is hidden in compact so a
     * 44dp card keeps ~2 lines of 13sp answer text visible (and scrollable) above the controls.
     */
    fun compactAnswerMinHeight(density: Float): Int =
        (44f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

    /** One compact two-line translation notice (maxLines=2 at 10sp) + its top margin. */
    fun compactNoticeReservedHeight(density: Float): Int =
        (36f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

    /** Compact row holding the Chinese-visibility / full-answer toggles (24dp + 2dp top margin). */
    fun compactBottomControlsHeight(density: Float): Int =
        (26f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

    /**
     * Question card total height cap (card height excluding its top margin). The question body,
     * raw transcript and Chinese meaning live inside a capped ScrollView, so long English
     * questions + always-visible translation can never push the answer/retry notice off a fixed
     * 240x220dp narrow panel.
     */
    fun questionAreaMaxHeight(panelHeightPx: Int, density: Float, compact: Boolean): Int {
        val scale = density.coerceAtLeast(0.5f)
        fun dp(value: Int): Int = (value * scale).toInt().coerceAtLeast(1)
        return if (compact) {
            // Budget inside the 220dp floor panel:
            // panel padding (4+4) + compact header (32) + question card top margin (6) +
            // two-line retry notice (36) + readable answer floor (44) + bottom toggle row (26) +
            // immediate-answer row (30+2).
            val reserved = dp(8) + compactHeaderHeight(scale) + dp(6) + compactNoticeReservedHeight(scale) +
                compactAnswerMinHeight(scale) + compactBottomControlsHeight(scale) +
                compactImmediateHeight(scale) + dp(2)
            (panelHeightPx - reserved).coerceIn(dp(20), dp(72))
        } else {
            (panelHeightPx * 0.30f).toInt().coerceIn(dp(60), dp(180))
        }
    }

    /** Scroll viewport cap inside the question card (vertical card padding is excluded). */
    fun questionScrollMaxHeight(panelHeightPx: Int, density: Float, compact: Boolean): Int {
        val scale = density.coerceAtLeast(0.5f)
        val verticalCardPadding = if (compact) (4f * scale).toInt().coerceAtLeast(1)
        else (12f * scale).toInt().coerceAtLeast(1)
        return (questionAreaMaxHeight(panelHeightPx, density, compact) - verticalCardPadding).coerceAtLeast(1)
    }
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

/** Identity of the rendered/live turn used to gate retry while overlay updates are paused. */
internal data class OverlayTurnIdentity(
    val questionId: Long? = null,
    val revision: Int = 1,
    val question: String = "",
)

internal fun InterviewState.toOverlayTurnIdentity(): OverlayTurnIdentity = OverlayTurnIdentity(
    questionId = activeQuestionId,
    revision = activeQuestionRevision,
    question = activeQuestion,
)

internal data class OverlayPauseRetryGate(
    val allowed: Boolean = true,
    val stale: Boolean = false,
)

internal object OverlayPauseRetryPolicy {
    fun sameTurn(rendered: OverlayTurnIdentity?, live: OverlayTurnIdentity?): Boolean {
        if (rendered == null || live == null) return false
        if (rendered.questionId != live.questionId) return false
        if (rendered.revision != live.revision) return false
        return rendered.question.trim().isNotEmpty() &&
            rendered.question.trim() == live.question.trim()
    }

    /**
     * When updates are paused while showing turn A and live state advances to turn B, retry must
     * never fire against B; the overlay entry is disabled and explained as stale instead.
     */
    fun evaluate(
        paused: Boolean,
        rendered: OverlayTurnIdentity?,
        live: OverlayTurnIdentity?,
    ): OverlayPauseRetryGate {
        if (!paused) return OverlayPauseRetryGate(allowed = true, stale = false)
        return if (sameTurn(rendered, live)) {
            OverlayPauseRetryGate(allowed = true, stale = false)
        } else {
            OverlayPauseRetryGate(allowed = false, stale = true)
        }
    }
}

/** LIVE-20 pure display policy: brief spoken English by default, Chinese reference opt-in, Chinese interviews unchanged. */
internal data class OverlayQuestionPresentation(
    val questionBody: String,
    val rawTranscriptLine: String,
    val translationLine: String,
)

internal data class OverlayTranslationNotice(
    val questionFailed: Boolean = false,
    val answerFailed: Boolean = false,
    val retryDisabled: Boolean = false,
    val blockedMessage: String = "",
) {
    val visible: Boolean get() = questionFailed || answerFailed || (retryDisabled && blockedMessage.isNotBlank())
    val retryable: Boolean get() = (questionFailed || answerFailed) && !retryDisabled
}

internal object OverlayDisplayPolicy {
    fun normalizedShortAnswer(fullAnswer: String, shortAnswer: String): String =
        shortAnswer.ifBlank { fullAnswer }

    /**
     * Question meaning is rendered in its own field so long wrapped English questions can never
     * clip the Chinese translation behind a line-limited question TextView.
     */
    fun questionPresentation(
        questionLabel: String,
        rawQuestion: String,
        showRawQuestion: Boolean,
        questionTranslation: String,
    ): OverlayQuestionPresentation {
        val label = questionLabel.trim()
        val raw = rawQuestion.trim()
        val translation = questionTranslation.trim()
        return OverlayQuestionPresentation(
            questionBody = label,
            rawTranscriptLine = if (showRawQuestion && label.isNotBlank() && raw.isNotBlank() && raw != label) raw else "",
            translationLine = if (label.isNotBlank() && translation.isNotBlank()) translation else "",
        )
    }

    /** Failure feedback stays visible even while the Chinese reference is collapsed by default. */
    fun translationNotice(
        questionTranslation: String,
        questionTranslationStatus: BilingualTranslationStatus,
        answerTranslationStatus: BilingualTranslationStatus,
        hasAnswer: Boolean,
        isReviewing: Boolean = false,
        retryDisabled: Boolean = false,
        retryBlockedMessage: String = "",
    ): OverlayTranslationNotice {
        if (isReviewing) return OverlayTranslationNotice()
        val questionFailed = questionTranslation.isBlank() &&
            questionTranslationStatus == BilingualTranslationStatus.FAILED
        val answerFailed = hasAnswer &&
            answerTranslationStatus == BilingualTranslationStatus.FAILED
        val blocked = retryBlockedMessage.trim()
        return OverlayTranslationNotice(
            questionFailed = questionFailed,
            answerFailed = answerFailed,
            retryDisabled = retryDisabled,
            blockedMessage = if (retryDisabled) blocked else "",
        )
    }

    fun displayAnswer(fullAnswer: String, shortAnswer: String, showFullAnswer: Boolean): String {
        val short = normalizedShortAnswer(fullAnswer, shortAnswer)
        return if (showFullAnswer) fullAnswer.ifBlank { short } else short
    }

    /**
     * Compares rendered plain text, not raw Markdown, so redrawing identical Markdown never
     * reports new answer content just because styling markers were stripped on the first render.
     */
    fun answerContentChanged(
        previousAnswerText: String,
        previousChineseText: String,
        nextAnswerMarkdown: String,
        nextChineseMarkdown: String,
    ): Boolean = previousAnswerText != OverlayMarkdown.parse(nextAnswerMarkdown).text ||
        previousChineseText != OverlayMarkdown.parse(nextChineseMarkdown).text

    fun revealChinese(effectiveLanguage: String, chineseVisible: Boolean): Boolean =
        effectiveLanguage != "en-US" || chineseVisible

    fun showChineseSection(
        effectiveLanguage: String,
        hasChinese: Boolean,
        chineseVisible: Boolean,
    ): Boolean = hasChinese && revealChinese(effectiveLanguage, chineseVisible)

    fun showChineseToggle(effectiveLanguage: String, hasChinese: Boolean, isReviewing: Boolean): Boolean =
        hasChinese && !isReviewing && effectiveLanguage == "en-US"

    fun showFullAnswerToggle(fullAnswer: String, shortAnswer: String, showFullAnswer: Boolean): Boolean {
        val short = normalizedShortAnswer(fullAnswer, shortAnswer)
        return fullAnswer.isNotBlank() && (fullAnswer != short || showFullAnswer)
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
