package com.interviewassistant.android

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
) {
    val visible: Boolean get() = questionFailed || answerFailed
    val retryable: Boolean get() = visible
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
    ): OverlayTranslationNotice {
        if (isReviewing) return OverlayTranslationNotice()
        val questionFailed = questionTranslation.isBlank() &&
            questionTranslationStatus == BilingualTranslationStatus.FAILED
        val answerFailed = hasAnswer &&
            answerTranslationStatus == BilingualTranslationStatus.FAILED
        return OverlayTranslationNotice(
            questionFailed = questionFailed,
            answerFailed = answerFailed,
        )
    }

    fun displayAnswer(fullAnswer: String, shortAnswer: String, showFullAnswer: Boolean): String {
        val short = normalizedShortAnswer(fullAnswer, shortAnswer)
        return if (showFullAnswer) fullAnswer.ifBlank { short } else short
    }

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
