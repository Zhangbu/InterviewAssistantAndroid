package com.interviewassistant.android

internal object OverlayCustomization {
    private const val AUTOMATIC_HEIGHT_RATIO = 0.55f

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
}
