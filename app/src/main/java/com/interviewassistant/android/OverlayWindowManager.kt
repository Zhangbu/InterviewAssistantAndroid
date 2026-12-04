package com.interviewassistant.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.marginBottom
import androidx.core.view.marginTop

@SuppressLint("ClickableViewAccessibility")
class OverlayWindowManager(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var overlayView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var isVisible = false
    private var isCollapsed = false
    private val preferences = context.getSharedPreferences("overlay_customization", Context.MODE_PRIVATE)
    private var panelWidth = preferences.getInt("width", dp(380))
    private var panelHeight = preferences.getInt("height", dp(560))
    private var automaticHeight = preferences.getBoolean("automatic_height", true)
    private var renderedPanelHeight = panelHeight
    private var transparency = OverlayCustomization.clampTransparency(
        preferences.getFloat("transparency", 0.18f)
    )

    private var questionText: TextView? = null
    private var answerText: TextView? = null
    private var statusText: TextView? = null
    private var fullPanel: LinearLayout? = null
    private var compactLauncher: FrameLayout? = null
    private var panelBackground: GradientDrawable? = null
    private var adjustPanel: LinearLayout? = null
    private var heightLabel: TextView? = null
    private var autoHeightControl: TextView? = null
    private var answerScrollView: ScrollView? = null
    private val resizeForAnswer = Runnable { updateHeightForAnswer() }
    private val answerLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        scheduleAnswerHeightUpdate()
    }

    private val isNightMode: Boolean
        get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    fun show() {
        if (isVisible) return

        val rootView = FrameLayout(context).apply { setBackgroundColor(0x00000000) }
        compactLauncher = createCompactLauncher()
        rootView.addView(compactLauncher)
        fullPanel = createFullPanel()
        rootView.addView(fullPanel)
        overlayView = rootView
        updateCollapseState(false)

        params = WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            val bounds = availableBounds()
            panelWidth = normalizedWidth(panelWidth, bounds.first)
            panelHeight = normalizedHeight(panelHeight, bounds.second)
            renderedPanelHeight = panelHeight
            width = panelWidth
            height = renderedPanelHeight
            x = dp(16)
            y = dp(80)
            gravity = Gravity.TOP or Gravity.START
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        rootView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params?.x ?: 0
                    initialY = params?.y ?: 0
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val currentParams = params ?: return@setOnTouchListener false
                    val bounds = availableBounds()
                    currentParams.x = OverlayCustomization.clampPosition(
                        initialX + (event.rawX - initialTouchX).toInt(), currentParams.width, bounds.first
                    )
                    currentParams.y = OverlayCustomization.clampPosition(
                        initialY + (event.rawY - initialTouchY).toInt(), currentParams.height, bounds.second
                    )
                    overlayView?.let { windowManager.updateViewLayout(it, currentParams) }
                    true
                }
                else -> false
            }
        }

        rootView.viewTreeObserver.addOnGlobalLayoutListener(answerLayoutListener)
        windowManager.addView(rootView, params)
        isVisible = true
        context.registerComponentCallbacks(configurationCallbacks)
    }

    private fun createCompactLauncher() = FrameLayout(context).apply {
        layoutParams = FrameLayout.LayoutParams(dp(64), dp(52))
        background = roundedBackground(if (isNightMode) 0xF2222934.toInt() else 0xF2FFFFFF.toInt())
        val expandButton = control("展开", 56) { updateCollapseState(false) }
        addView(expandButton, FrameLayout.LayoutParams(-1, -1))
    }

    private fun createFullPanel(): LinearLayout {
        val bounds = availableBounds()
        panelWidth = normalizedWidth(panelWidth, bounds.first)
        panelHeight = normalizedHeight(panelHeight, bounds.second)
        val primaryText = if (isNightMode) 0xFFF3F5F8.toInt() else 0xFF17202C.toInt()
        val secondaryText = if (isNightMode) 0xFFB6C0CC.toInt() else 0xFF536174.toInt()
        val panelAlpha = (255 * (1f - transparency)).toInt().coerceIn(64, 255)
        val cardAlpha = (panelAlpha * 0.62f).toInt()
        val panelColor = (panelAlpha shl 24) or if (isNightMode) 0x001C232D else 0x00FFFFFF
        val cardColor = (cardAlpha shl 24) or if (isNightMode) 0x0029323E else 0x00F5F7FA
        val borderColor = if (isNightMode) 0x664B5868 else 0x553B4B60

        return LinearLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            panelBackground = roundedBackground(panelColor, borderColor)
            background = panelBackground
            elevation = dp(10).toFloat()

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    text = "建议回答"
                    textSize = 15f
                    setTextColor(primaryText)
                    setTypeface(typeface, Typeface.BOLD)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                addView(control("暂停", 48) { notifyPause() })
                addView(control("调整", 48) { toggleAdjustments() })
                addView(control("收起", 48) { updateCollapseState(true) })
                addView(control("关闭", 48) { onCloseCallback?.invoke() ?: hide() })
            }
            addView(header)

            adjustPanel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground(cardColor, borderColor)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isVisible = false
                addView(sliderRow("宽度", panelWidth, bounds.first, ::resizeWidth))
                heightLabel = TextView(context).apply {
                    text = heightValueLabel()
                    textSize = 11f
                    setTextColor(secondaryText)
                    minWidth = dp(78)
                }
                val heightRow = sliderRow(heightTitle(), panelHeight, bounds.second, ::resizeHeight)
                heightRow.removeViewAt(0)
                heightRow.addView(heightLabel, 0)
                addView(heightRow)
                addView(sliderRow("背景透明度", (transparency * 100).toInt(), 75, ::setTransparency))
                autoHeightControl = control(autoHeightLabel(), 112) { toggleAutomaticHeight() }
                addView(autoHeightControl)
                addView(control("恢复默认", 96) { resetCustomization() })
            }
            addView(adjustPanel)

            questionText = TextView(context).apply {
                text = "等待问题…"
                textSize = 14f
                setTextColor(primaryText)
                maxLines = 3
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundedBackground(cardColor, borderColor)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(8)
                }
            }
            addView(questionText)

            statusText = TextView(context).apply {
                textSize = 11f
                setTextColor(secondaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(7), dp(2), dp(5))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            addView(statusText)

            val answerCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground(cardColor, borderColor)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            }
            val answerLabel = TextView(context).apply {
                text = "回答"
                textSize = 11f
                setTextColor(secondaryText)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            }
            answerCard.addView(answerLabel)
            val scrollView = ScrollView(context).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            }
            answerScrollView = scrollView
            answerText = TextView(context).apply {
                text = "等待回答…"
                textSize = 15f
                setTextColor(primaryText)
                setLineSpacing(dp(3).toFloat(), 1.0f)
                setTextIsSelectable(false)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            scrollView.addView(answerText)
            answerCard.addView(scrollView)
            addView(answerCard)

        }
    }

    private fun sliderRow(label: String, value: Int, maximum: Int, onChange: (Int) -> Unit) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val valueText = TextView(context).apply {
                text = "$label ${if (label == "背景透明度") "$value%" else "${value / context.resources.displayMetrics.density.toInt().coerceAtLeast(1)} dp"}"
                textSize = 11f
                setTextColor(if (isNightMode) 0xFFE2E8F0.toInt() else 0xFF344256.toInt())
                minWidth = dp(78)
            }
            addView(valueText)
            addView(SeekBar(context).apply {
                progress = value.coerceIn(0, maximum)
                max = maximum
                contentDescription = label
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        onChange(progress)
                        valueText.text = "$label ${if (label == "背景透明度") "${(transparency * 100).toInt()}%" else "${(if (label == "宽度") panelWidth else panelHeight) / context.resources.displayMetrics.density.toInt().coerceAtLeast(1)} dp"}"
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            })
        }

    private fun toggleAdjustments() {
        adjustPanel?.let { it.isVisible = !it.isVisible }
    }

    private fun resizeWidth(progress: Int) {
        panelWidth = normalizedWidth(progress, availableBounds().first)
        persistCustomization()
        resizeWindow()
    }

    private fun resizeHeight(progress: Int) {
        panelHeight = normalizedHeight(progress, availableBounds().second)
        renderedPanelHeight = panelHeight
        heightLabel?.text = heightValueLabel()
        persistCustomization()
        resizeWindow()
    }

    private fun toggleAutomaticHeight() {
        automaticHeight = !automaticHeight
        preferences.edit().putBoolean("automatic_height", automaticHeight).apply()
        autoHeightControl?.text = autoHeightLabel()
        heightLabel?.text = heightValueLabel()
        renderedPanelHeight = panelHeight
        resizeWindow()
    }

    private fun autoHeightLabel() = "自动增高：${if (automaticHeight) "开" else "关"}"

    private fun heightTitle() = if (automaticHeight) "最小高度" else "高度"

    private fun heightValueLabel() = "${heightTitle()} ${panelHeight / context.resources.displayMetrics.density.toInt().coerceAtLeast(1)} dp"

    private fun setTransparency(progress: Int) {
        transparency = OverlayCustomization.clampTransparency(progress / 100f)
        persistCustomization()
        refreshBackgrounds()
    }

    private fun resetCustomization() {
        val bounds = availableBounds()
        panelWidth = normalizedWidth(dp(380), bounds.first)
        panelHeight = normalizedHeight(dp(560), bounds.second)
        renderedPanelHeight = panelHeight
        automaticHeight = true
        transparency = 0.18f
        preferences.edit().putBoolean("automatic_height", true).apply()
        persistCustomization()
        resizeWindow()
        refreshBackgrounds()
        recreatePanel()
    }

    private fun persistCustomization() {
        preferences.edit().putInt("width", panelWidth).putInt("height", panelHeight)
            .putFloat("transparency", transparency).apply()
    }

    private fun resizeWindow() {
        val current = params ?: return
        val bounds = availableBounds()
        current.width = panelWidth
        current.height = if (isCollapsed) dp(52) else renderedPanelHeight
        current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
        current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
        overlayView?.let { windowManager.updateViewLayout(it, current) }
    }

    private fun refreshBackgrounds() {
        val alpha = (255 * (1f - transparency)).toInt().coerceIn(64, 255)
        panelBackground?.setColor((alpha shl 24) or if (isNightMode) 0x001C232D else 0x00FFFFFF)
    }

    private fun recreatePanel() {
        val root = overlayView as? FrameLayout ?: return
        fullPanel?.let(root::removeView)
        fullPanel = createFullPanel()
        root.addView(fullPanel)
        updateCollapseState(isCollapsed)
    }

    private fun availableBounds(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars())
            return (metrics.bounds.width() - insets.left - insets.right - dp(16)).coerceAtLeast(1) to
                (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
        }
        val metrics = context.resources.displayMetrics
        return (metrics.widthPixels - dp(16)).coerceAtLeast(1) to
            (metrics.heightPixels - dp(48)).coerceAtLeast(1)
    }

    private fun normalizedWidth(value: Int, available: Int) =
        OverlayCustomization.clampDimension(value, dp(240).coerceAtMost(available), available)

    private fun normalizedHeight(value: Int, available: Int) =
        OverlayCustomization.clampDimension(value, dp(220).coerceAtMost(available), available)

    private fun control(label: String, widthDp: Int, onClick: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(widthDp)
        setPadding(dp(3), 0, dp(3), 0)
        setTextColor(if (isNightMode) 0xFFE2E8F0.toInt() else 0xFF344256.toInt())
        background = context.getDrawable(android.R.drawable.list_selector_background)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun roundedBackground(color: Int, stroke: Int = 0x00000000) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(18).toFloat()
        if (stroke ushr 24 != 0) setStroke(dp(1), stroke)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private fun updateCollapseState(collapsed: Boolean) {
        isCollapsed = collapsed
        compactLauncher?.isVisible = collapsed
        fullPanel?.isVisible = !collapsed
        val current = params
        if (current != null && isVisible) {
            val bounds = availableBounds()
            current.width = if (collapsed) dp(64) else panelWidth
            renderedPanelHeight = if (collapsed) dp(52) else panelHeight
            current.height = renderedPanelHeight
            current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
            current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
            overlayView?.let { windowManager.updateViewLayout(it, current) }
        }
    }

    fun updateContent(question: String, answer: String, generating: Boolean, status: String) {
        val questionChanged = questionText?.text != if (question.isNotBlank()) "问题：$question" else "等待问题…"
        questionText?.text = if (question.isNotBlank()) "问题：$question" else "等待问题…"
        if (questionChanged) answerScrollView?.scrollTo(0, 0)
        answerText?.text = styledAnswer(answer.ifBlank {
            if (generating) "正在生成回答…" else "等待回答…"
        })
        statusText?.text = status
        statusText?.isVisible = status.isNotBlank()
    }

    private fun scheduleAnswerHeightUpdate() {
        if (!automaticHeight || isCollapsed || !isVisible) return
        val view = overlayView ?: return
        view.removeCallbacks(resizeForAnswer)
        view.postOnAnimation(resizeForAnswer)
    }

    private fun updateHeightForAnswer() {
        if (!automaticHeight || isCollapsed || !isVisible) return
        val root = overlayView ?: return
        val panel = fullPanel ?: return
        val text = answerText ?: return
        val scroll = answerScrollView ?: return
        val card = scroll.parent as LinearLayout
        val current = params ?: return
        if (root.isLayoutRequested || text.width <= 0) return

        // The viewport's top includes the laid-out chrome above it, even at zero height.
        val viewportTop = panel.top + card.top + scroll.top
        val fixedHeight = viewportTop + scroll.marginBottom + card.paddingBottom +
            card.marginBottom + panel.paddingBottom + panel.marginBottom + root.paddingBottom +
            scroll.paddingTop + scroll.paddingBottom
        // ScrollView lays out the text at its full wrapped height independently of the viewport.
        val answerHeight = text.height + text.marginTop + text.marginBottom
        val minimumHeight = maxOf(panelHeight, fixedHeight)
        val bounds = availableBounds()
        val desired = OverlayCustomization.automaticHeight(
            baselineHeight = minimumHeight,
            renderedAnswerHeight = answerHeight,
            baselineAnswerHeight = minimumHeight - fixedHeight,
            availableHeight = bounds.second,
        )
        if (desired == renderedPanelHeight) return
        renderedPanelHeight = desired
        current.height = desired
        current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
        current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
        windowManager.updateViewLayout(root, current)
    }

    private val configurationCallbacks = object : android.content.ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val bounds = availableBounds()
            panelWidth = normalizedWidth(preferences.getInt("width", panelWidth), bounds.first)
            panelHeight = normalizedHeight(preferences.getInt("height", panelHeight), bounds.second)
            renderedPanelHeight = panelHeight
            resizeWindow()
        }

        override fun onLowMemory() = Unit
    }

    private fun styledAnswer(answer: String): CharSequence {
        val styled = SpannableString(answer)
        val code = Regex("```[^\\n]*\\n([\\s\\S]*?)```|`([^`]+)`")
        code.findAll(answer).forEach { match ->
            val start = match.range.first
            val end = match.range.last + 1
            styled.setSpan(TypefaceSpan("monospace"), start, end, 0)
            styled.setSpan(BackgroundColorSpan(if (isNightMode) 0xFF171D26.toInt() else 0xFFE5EAF0.toInt()),
                start, end, 0)
            styled.setSpan(StyleSpan(Typeface.NORMAL), start, end, 0)
        }
        return styled
    }

    fun hide() {
        if (!isVisible) return
        context.unregisterComponentCallbacks(configurationCallbacks)
        overlayView?.let {
            it.viewTreeObserver.removeOnGlobalLayoutListener(answerLayoutListener)
            it.removeCallbacks(resizeForAnswer)
            windowManager.removeView(it)
        }
        overlayView = null
        isVisible = false
    }

    fun remove() {
        hide()
        onCloseCallback?.invoke()
    }

    private fun notifyPause() {
        onPauseCallback?.invoke()
    }

    var onCloseCallback: (() -> Unit)? = null
    var onPauseCallback: (() -> Unit)? = null
}
