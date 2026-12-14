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
class OverlayWindowManager(
    private var context: Context,
    private val onLocaleChanged: () -> Unit,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var overlayView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var isVisible = false
    private var isCollapsed = false
    private var localeTags = context.resources.configuration.locales.toLanguageTags()
    private val preferences = context.getSharedPreferences("overlay_customization", Context.MODE_PRIVATE)
    private var panelWidth = preferences.getInt("width", dp(380))
    private var panelHeight = preferences.getInt("height", dp(560))
    private var panelX = preferences.getInt("pos_x", dp(16))
    private var panelY = preferences.getInt("pos_y", dp(80))
    private var automaticHeight = preferences.getBoolean("automatic_height", true)
    private var renderedPanelHeight = panelHeight
    private var transparency = OverlayCustomization.clampTransparency(
        preferences.getFloat("transparency", 0.18f)
    )
    private var answerFontSizeSp = OverlayCustomization.clampFontSizeSp(
        preferences.getFloat("font_size_sp", OverlayCustomization.DEFAULT_FONT_SIZE_SP)
    )
    private var securePrivacy = preferences.getBoolean("secure_privacy", false)
    private var answerUpdatesPaused = false
    private var hasNewAnswerContent = false
    private var historyIndex: Int? = null
    private var historyCount: Int = 0

    private var questionText: TextView? = null
    private var answerText: TextView? = null
    private var statusText: TextView? = null
    private var fullPanel: LinearLayout? = null
    private var compactLauncher: FrameLayout? = null
    private var panelBackground: GradientDrawable? = null
    private var adjustPanel: LinearLayout? = null
    private var heightLabel: TextView? = null
    private var autoHeightControl: TextView? = null
    private var privacyControl: TextView? = null
    private var historyBar: LinearLayout? = null
    private var historyPrevControl: TextView? = null
    private var historyIndicatorControl: TextView? = null
    private var historyNextControl: TextView? = null
    private var answerScrollView: ScrollView? = null
    private var answerLatestButton: TextView? = null
    private var pauseAnswerUpdatesControl: TextView? = null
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
            flags = OverlayCustomization.windowFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                securePrivacy,
                WindowManager.LayoutParams.FLAG_SECURE,
            )
            val bounds = availableBounds()
            panelWidth = normalizedWidth(panelWidth, bounds.first)
            panelHeight = normalizedHeight(panelHeight, bounds.second)
            renderedPanelHeight = initialRenderedHeight(bounds.second)
            width = panelWidth
            height = renderedPanelHeight
            x = OverlayCustomization.clampPosition(panelX, panelWidth, bounds.first)
            y = OverlayCustomization.clampPosition(panelY, renderedPanelHeight, bounds.second)
            gravity = Gravity.TOP or Gravity.START
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        rootView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params?.x ?: 0
                    initialY = params?.y ?: 0
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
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
                    panelX = currentParams.x
                    panelY = currentParams.y
                    moved = true
                    overlayView?.let { windowManager.updateViewLayout(it, currentParams) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        preferences.edit().putInt("pos_x", panelX).putInt("pos_y", panelY).apply()
                    }
                    moved = false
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
        val expandButton = control(context.getString(R.string.overlay_action_expand), 56) { updateCollapseState(false) }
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
                    text = context.getString(R.string.overlay_header_title)
                    textSize = 15f
                    setTextColor(primaryText)
                    setTypeface(typeface, Typeface.BOLD)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                addView(control(context.getString(R.string.overlay_action_adjust), 48) { toggleAdjustments() })
                addView(control(context.getString(R.string.overlay_action_collapse), 48) { updateCollapseState(true) })
                addView(control(context.getString(R.string.action_close), 48) { onCloseCallback?.invoke() ?: hide() })
            }
            addView(header)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                pauseAnswerUpdatesControl = control(answerUpdatesLabel(), 0) { onPauseCallback?.invoke() }
                addView(pauseAnswerUpdatesControl, LinearLayout.LayoutParams(0, -2, 1f))
                addView(control(context.getString(R.string.overlay_action_stop_generation), 0) {
                    onStopGenerationCallback?.invoke()
                }, LinearLayout.LayoutParams(0, -2, 1f))
            })

            historyBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isVisible = historyCount > 0
                historyPrevControl = control(context.getString(R.string.overlay_history_prev), 0) {
                    onHistoryPreviousCallback?.invoke()
                }
                historyIndicatorControl = control(historyIndicatorLabel(), 0) {
                    onHistoryLatestCallback?.invoke()
                }
                historyNextControl = control(context.getString(R.string.overlay_history_next), 0) {
                    onHistoryNextCallback?.invoke()
                }
                addView(historyPrevControl, LinearLayout.LayoutParams(0, -2, 1f))
                addView(historyIndicatorControl, LinearLayout.LayoutParams(0, -2, 1.3f))
                addView(historyNextControl, LinearLayout.LayoutParams(0, -2, 1f))
            }
            addView(historyBar)

            adjustPanel = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground(cardColor, borderColor)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isVisible = false
                val widthLabel = context.getString(R.string.overlay_label_width)
                addView(sliderRow(widthLabel, panelWidth, bounds.first, ::resizeWidth) {
                    "$widthLabel ${panelWidth / context.resources.displayMetrics.density.toInt().coerceAtLeast(1)} dp"
                })
                heightLabel = TextView(context).apply {
                    text = heightValueLabel()
                    textSize = 11f
                    setTextColor(secondaryText)
                    minWidth = dp(78)
                }
                val heightRow = sliderRow(heightTitle(), panelHeight, bounds.second, ::resizeHeight) {
                    heightValueLabel()
                }
                heightRow.removeViewAt(0)
                heightRow.addView(heightLabel, 0)
                addView(heightRow)
                val transparencyLabel = context.getString(R.string.overlay_label_transparency)
                addView(sliderRow(transparencyLabel, (transparency * 100).toInt(), 75, ::setTransparency) {
                    "$transparencyLabel ${(transparency * 100).toInt()}%"
                })
                val fontSizeLabel = context.getString(R.string.overlay_label_font_size)
                val fontRange = (OverlayCustomization.MAX_FONT_SIZE_SP - OverlayCustomization.MIN_FONT_SIZE_SP).toInt()
                addView(sliderRow(
                    fontSizeLabel,
                    (answerFontSizeSp - OverlayCustomization.MIN_FONT_SIZE_SP).toInt(),
                    fontRange,
                    ::setFontSizeProgress,
                ) {
                    "$fontSizeLabel ${answerFontSizeSp.toInt()} sp"
                })
                autoHeightControl = control(autoHeightLabel(), 112) { toggleAutomaticHeight() }
                addView(autoHeightControl)
                privacyControl = control(privacyLabel(), 112) { toggleSecurePrivacy() }
                addView(privacyControl)
                addView(control(context.getString(R.string.overlay_action_reset), 96) { resetCustomization() })
            }
            addView(adjustPanel)

            questionText = TextView(context).apply {
                text = context.getString(R.string.overlay_waiting_question)
                textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
                setTextColor(primaryText)
                maxLines = 4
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
                text = context.getString(R.string.overlay_label_answer)
                textSize = 11f
                setTextColor(secondaryText)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            }
            answerCard.addView(answerLabel)
            val scrollView = ScrollView(context).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                setOnScrollChangeListener { _, _, _, _, _ -> refreshLatestButton() }
            }
            answerScrollView = scrollView
            answerText = TextView(context).apply {
                text = context.getString(R.string.overlay_waiting_answer)
                textSize = answerFontSizeSp
                setTextColor(primaryText)
                setLineSpacing(dp(3).toFloat(), 1.0f)
                setTextIsSelectable(false)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            scrollView.addView(answerText)
            val answerViewport = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                addView(scrollView, FrameLayout.LayoutParams(-1, -1))
                answerLatestButton = control(context.getString(R.string.overlay_action_latest), 150) {
                    scrollToLatest()
                }.apply {
                    minHeight = dp(48)
                    isVisible = false
                }
                addView(answerLatestButton, FrameLayout.LayoutParams(-2, dp(48), Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dp(4)
                    bottomMargin = dp(4)
                })
            }
            answerCard.addView(answerViewport)
            addView(answerCard)

        }
    }

    private fun sliderRow(label: String, value: Int, maximum: Int, onChange: (Int) -> Unit, formatValue: () -> String) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val valueText = TextView(context).apply {
                text = formatValue()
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
                        valueText.text = formatValue()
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
        renderedPanelHeight = initialRenderedHeight(availableBounds().second)
        heightLabel?.text = heightValueLabel()
        persistCustomization()
        resizeWindow()
    }

    private fun toggleAutomaticHeight() {
        automaticHeight = !automaticHeight
        preferences.edit().putBoolean("automatic_height", automaticHeight).apply()
        autoHeightControl?.text = autoHeightLabel()
        heightLabel?.text = heightValueLabel()
        renderedPanelHeight = initialRenderedHeight(availableBounds().second)
        resizeWindow()
    }

    private fun autoHeightLabel() = context.getString(if (automaticHeight) R.string.overlay_auto_height_on else R.string.overlay_auto_height_off)

    private fun heightTitle() = context.getString(if (automaticHeight) R.string.overlay_label_min_height else R.string.overlay_label_height)

    private fun heightValueLabel() = "${heightTitle()} ${panelHeight / context.resources.displayMetrics.density.toInt().coerceAtLeast(1)} dp"

    private fun initialRenderedHeight(availableHeight: Int) =
        if (automaticHeight) panelHeight.coerceAtMost(OverlayCustomization.automaticHeightLimit(availableHeight)) else panelHeight

    private fun setTransparency(progress: Int) {
        transparency = OverlayCustomization.clampTransparency(progress / 100f)
        persistCustomization()
        refreshBackgrounds()
    }

    private fun setFontSizeProgress(progress: Int) {
        answerFontSizeSp = OverlayCustomization.clampFontSizeSp(OverlayCustomization.MIN_FONT_SIZE_SP + progress)
        persistCustomization()
        answerText?.textSize = answerFontSizeSp
        questionText?.textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
        scheduleAnswerHeightUpdate()
    }

    private fun toggleSecurePrivacy() {
        securePrivacy = !securePrivacy
        preferences.edit().putBoolean("secure_privacy", securePrivacy).apply()
        privacyControl?.text = privacyLabel()
        val current = params ?: return
        current.flags = OverlayCustomization.windowFlags(
            current.flags,
            securePrivacy,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
        overlayView?.let { windowManager.updateViewLayout(it, current) }
    }

    private fun privacyLabel() = context.getString(
        if (securePrivacy) R.string.overlay_privacy_on else R.string.overlay_privacy_off
    )

    private fun resetCustomization() {
        val bounds = availableBounds()
        panelWidth = normalizedWidth(dp(380), bounds.first)
        panelHeight = normalizedHeight(dp(560), bounds.second)
        panelX = dp(16)
        panelY = dp(80)
        automaticHeight = true
        renderedPanelHeight = initialRenderedHeight(bounds.second)
        transparency = 0.18f
        answerFontSizeSp = OverlayCustomization.DEFAULT_FONT_SIZE_SP
        securePrivacy = false
        preferences.edit()
            .putBoolean("automatic_height", true)
            .putBoolean("secure_privacy", false)
            .putInt("pos_x", panelX)
            .putInt("pos_y", panelY)
            .apply()
        persistCustomization()
        params?.let { current ->
            current.x = OverlayCustomization.clampPosition(panelX, panelWidth, bounds.first)
            current.y = OverlayCustomization.clampPosition(panelY, renderedPanelHeight, bounds.second)
            current.flags = OverlayCustomization.windowFlags(
                current.flags,
                false,
                WindowManager.LayoutParams.FLAG_SECURE,
            )
        }
        resizeWindow()
        refreshBackgrounds()
        recreatePanel()
    }

    private fun persistCustomization() {
        preferences.edit().putInt("width", panelWidth).putInt("height", panelHeight)
            .putFloat("transparency", transparency)
            .putFloat("font_size_sp", answerFontSizeSp)
            .apply()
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
        updateHistoryNavigation(historyIndex, historyCount)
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
            renderedPanelHeight = if (collapsed) dp(52) else initialRenderedHeight(bounds.second)
            current.height = renderedPanelHeight
            current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
            current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
            overlayView?.let { windowManager.updateViewLayout(it, current) }
        }
    }

    fun updateContent(
        question: String,
        answer: String,
        generating: Boolean,
        status: String,
        offlinePreview: Boolean = false,
        questionTranslation: String = "",
    ) {
        val cleanQuestion = question.substringAfterLast("\nQuestion: ").trim()
        val questionLabel = if (offlinePreview) context.getString(R.string.offline_preview_question) else cleanQuestion
        val baseQuestion = if (questionLabel.isNotBlank()) context.getString(R.string.overlay_question_prefix, questionLabel)
            else context.getString(R.string.overlay_waiting_question)
        val displayQuestion = if (!offlinePreview && questionTranslation.isNotBlank() && questionLabel.isNotBlank()) {
            "$baseQuestion\n${context.getString(R.string.asr_bilingual_translation_inline, questionTranslation)}"
        } else {
            baseQuestion
        }
        val questionChanged = questionText?.text != displayQuestion
        val oldAnswer = answerText?.text?.toString().orEmpty()
        val displayAnswer = answer.ifBlank {
            context.getString(if (generating) R.string.overlay_generating_answer else R.string.overlay_waiting_answer)
        }
        val answerChanged = oldAnswer != displayAnswer
        val wasAtLatest = isAtLatest()
        questionText?.text = displayQuestion
        if (questionChanged) {
            hasNewAnswerContent = false
            answerScrollView?.post { answerScrollView?.scrollTo(0, 0) }
        } else if (answerChanged) {
            if (wasAtLatest) {
                hasNewAnswerContent = false
                answerScrollView?.post { answerScrollView?.fullScroll(View.FOCUS_DOWN) }
            } else {
                hasNewAnswerContent = true
            }
        }
        answerText?.text = styledAnswer(displayAnswer)
        statusText?.text = UiMessageLocalizer.render(context, status)
        statusText?.isVisible = status.isNotBlank()
        refreshLatestButton()
        scheduleAnswerHeightUpdate()
    }

    fun setAnswerUpdatesPaused(paused: Boolean, pending: Boolean) {
        answerUpdatesPaused = paused
        pauseAnswerUpdatesControl?.text = answerUpdatesLabel()
        pauseAnswerUpdatesControl?.contentDescription = answerUpdatesLabel()
        refreshLatestButton()
    }

    fun updateHistoryNavigation(index: Int?, total: Int) {
        historyIndex = OverlayCustomization.clampHistoryCursor(index, total)
        historyCount = total.coerceAtLeast(0)
        historyBar?.isVisible = historyCount > 0
        historyIndicatorControl?.text = historyIndicatorLabel()
        val canStepPrev = historyCount > 0 && (historyIndex == null || historyIndex!! > 0)
        val canStepNext = historyIndex != null
        historyPrevControl?.isEnabled = canStepPrev
        historyPrevControl?.alpha = if (canStepPrev) 1f else 0.4f
        historyNextControl?.isEnabled = canStepNext
        historyNextControl?.alpha = if (canStepNext) 1f else 0.4f
    }

    private fun historyIndicatorLabel(): String {
        val index = historyIndex
        return if (index == null || historyCount <= 0) {
            context.getString(R.string.overlay_history_live)
        } else {
            context.getString(R.string.overlay_history_indicator, index + 1, historyCount)
        }
    }

    fun refreshLocale(
        newContext: Context,
        question: String,
        answer: String,
        generating: Boolean,
        status: String,
        offlinePreview: Boolean,
        questionTranslation: String = "",
    ) {
        if (!isVisible) {
            context = newContext
            localeTags = newContext.resources.configuration.locales.toLanguageTags()
            return
        }

        val oldParams = params
        val wasCollapsed = isCollapsed
        hide()
        context = newContext
        localeTags = newContext.resources.configuration.locales.toLanguageTags()
        show()
        if (oldParams != null) {
            params?.let { current ->
                current.x = oldParams.x
                current.y = oldParams.y
                overlayView?.let { windowManager.updateViewLayout(it, current) }
            }
        }
        updateCollapseState(wasCollapsed)
        updateContent(question, answer, generating, status, offlinePreview, questionTranslation)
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
        val card = scroll.parent.parent as LinearLayout
        val current = params ?: return
        if (root.isLayoutRequested || text.width <= 0) return

        // The viewport's top includes the laid-out chrome above it, even at zero height.
        val viewport = scroll.parent as FrameLayout
        val viewportTop = panel.top + card.top + viewport.top + scroll.top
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
            val newLocaleTags = newConfig.locales.toLanguageTags()
            if (newLocaleTags != localeTags) {
                localeTags = newLocaleTags
                onLocaleChanged()
            }
            val bounds = availableBounds()
            panelWidth = normalizedWidth(preferences.getInt("width", panelWidth), bounds.first)
            panelHeight = normalizedHeight(preferences.getInt("height", panelHeight), bounds.second)
            renderedPanelHeight = initialRenderedHeight(bounds.second)
            resizeWindow()
        }

        override fun onLowMemory() = Unit
    }

    private fun isAtLatest(): Boolean {
        val scroll = answerScrollView ?: return true
        val child = scroll.getChildAt(0) ?: return true
        return child.bottom - (scroll.height + scroll.scrollY) <= dp(12)
    }

    private fun refreshLatestButton() {
        answerLatestButton?.isVisible = hasNewAnswerContent && !answerUpdatesPaused && !isAtLatest()
    }

    private fun scrollToLatest() {
        hasNewAnswerContent = false
        answerScrollView?.post {
            answerScrollView?.fullScroll(View.FOCUS_DOWN)
            refreshLatestButton()
        }
    }

    private fun styledAnswer(answer: String): CharSequence {
        val parsed = OverlayMarkdown.parse(answer)
        val styled = SpannableString(parsed.text)
        val codeBg = if (isNightMode) 0xFF171D26.toInt() else 0xFFE5EAF0.toInt()
        for (span in parsed.spans) {
            when (span.kind) {
                OverlayTextSpanKind.BOLD -> {
                    styled.setSpan(StyleSpan(Typeface.BOLD), span.start, span.end, 0)
                }
                OverlayTextSpanKind.INLINE_CODE, OverlayTextSpanKind.CODE_BLOCK -> {
                    styled.setSpan(TypefaceSpan("monospace"), span.start, span.end, 0)
                    styled.setSpan(BackgroundColorSpan(codeBg), span.start, span.end, 0)
                    styled.setSpan(StyleSpan(Typeface.NORMAL), span.start, span.end, 0)
                }
            }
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

    var onCloseCallback: (() -> Unit)? = null
    var onPauseCallback: (() -> Unit)? = null
    var onStopGenerationCallback: (() -> Unit)? = null
    var onHistoryPreviousCallback: (() -> Unit)? = null
    var onHistoryNextCallback: (() -> Unit)? = null
    var onHistoryLatestCallback: (() -> Unit)? = null

    private fun answerUpdatesLabel() = context.getString(
        if (answerUpdatesPaused) R.string.overlay_action_resume_answer_updates
        else R.string.overlay_action_pause_answer_updates,
    )
}
