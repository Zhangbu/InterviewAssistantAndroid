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
    private val onToggleFullAnswer: () -> Unit = {},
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
    private var answerFontSizeSp = OverlayCustomization.resolveAnswerFontSizePreference(
        preferences.all[OverlayCustomization.FONT_SIZE_PREF_KEY],
        preferences.all[OverlayCustomization.LEGACY_FONT_SIZE_PREF_KEY],
    ).also { resolution ->
        if (resolution.migratedFromLegacy || resolution.legacyKeyPresent) {
            val editor = preferences.edit().putFloat(
                OverlayCustomization.FONT_SIZE_PREF_KEY,
                resolution.fontSizeSp,
            )
            if (resolution.legacyKeyPresent) {
                editor.remove(OverlayCustomization.LEGACY_FONT_SIZE_PREF_KEY)
            }
            editor.apply()
        }
    }.fontSizeSp
    private var securePrivacy = preferences.getBoolean("secure_privacy", false)
    private var answerUpdatesPaused = false
    private var hasNewAnswerContent = false
    private var hasNewQuestion = false
    private var chineseVisible = preferences.getBoolean("chinese_visible", false)
    private var moreMenuOpen = false
    private var lastBilingualVisible = false
    private var lastContentEnglish = false
    private var showRawQuestion = false
    private var oralHistory: List<OralHistoryItem> = emptyList()
    private var latestQuestionId: Long? = null
    private var viewedQuestionId: Long? = null
    private var latestContent: OverlayContent? = null
    private var rawQuestionControl: TextView? = null
    private var reviewControl: TextView? = null
    private var fullAnswerToggleControl: TextView? = null
    private var chineseVisibilityToggle: TextView? = null
    private var immediateAnswerControl: TextView? = null
    private var transcriptControl: TextView? = null
    private var micControl: TextView? = null
    private var headerRow: LinearLayout? = null
    private var bottomControlsContainer: LinearLayout? = null
    private var questionCardView: LinearLayout? = null
    private var questionScrollView: CappedScrollView? = null
    private var transcriptExpanded = false
    private var moreMenu: LinearLayout? = null

    /**
     * Question area lives inside a height-capped ScrollView so a long question plus its always
     * visible Chinese meaning can scroll within the card instead of squeezing the English answer
     * or the translation retry entry off a fixed 240x220dp narrow panel.
     */
    private class CappedScrollView(context: Context) : ScrollView(context) {
        var maxHeightPx: Int = Int.MAX_VALUE
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = maxHeightPx
            if (cap == Int.MAX_VALUE) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            } else {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap.coerceAtLeast(1), MeasureSpec.AT_MOST))
            }
        }
    }

    private var historyIndex: Int? = null
    private var historyCount: Int = 0

    private var questionText: TextView? = null
    private var questionRawText: TextView? = null
    private var questionTranslationText: TextView? = null
    private var translationNoticeControl: TextView? = null
    private var englishHeaderText: TextView? = null
    private var answerText: TextView? = null
    private var answerCardView: LinearLayout? = null
    private var answerLabelText: TextView? = null
    private var chineseSectionContainer: LinearLayout? = null
    private var chineseToggleControl: TextView? = null
    private var chineseAnswerText: TextView? = null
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
        applyCompactLayout()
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
            val initial = OverlayCustomization.initialPosition(
                preferredX = panelX,
                preferredY = panelY,
                panelWidth = panelWidth,
                panelHeight = renderedPanelHeight,
                availableWidth = bounds.first,
                availableHeight = bounds.second,
            )
            x = initial.first
            y = initial.second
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
                    textSize = 14f
                    setTextColor(primaryText)
                    setTypeface(typeface, Typeface.BOLD)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                })
                addView(control(context.getString(R.string.overlay_action_more), 48) { toggleMoreMenu() })
                addView(control(context.getString(R.string.overlay_action_collapse), 48) { updateCollapseState(true) })
                addView(control(context.getString(R.string.action_close), 48) { onCloseCallback?.invoke() ?: hide() })
            }
            headerRow = header
            addView(header)
            moreMenu = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground(cardColor, borderColor)
                setPadding(dp(8), dp(4), dp(8), dp(4))
                isVisible = false
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    pauseAnswerUpdatesControl = control(answerUpdatesLabel(), 0) { onPauseCallback?.invoke() }
                    addView(pauseAnswerUpdatesControl, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(control(context.getString(R.string.overlay_action_stop_generation), 0) {
                        onStopGenerationCallback?.invoke()
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                })
                addView(control(context.getString(R.string.overlay_action_stop_assist), 0) {
                    onStopAssistCallback?.invoke()
                }, LinearLayout.LayoutParams(-1, -2))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    reviewControl = control(context.getString(R.string.overlay_action_review_previous), 0) {
                        toggleReviewQuestion()
                    }.apply { minHeight = dp(44) }
                    addView(reviewControl, LinearLayout.LayoutParams(0, -2, 1f))
                    rawQuestionControl = control(context.getString(R.string.overlay_action_raw), 0) {
                        toggleRawQuestion()
                    }.apply { minHeight = dp(44) }
                    addView(rawQuestionControl, LinearLayout.LayoutParams(0, -2, 1f))
                })
                addView(control(context.getString(R.string.overlay_action_adjust), 0) { toggleAdjustments() },
                    LinearLayout.LayoutParams(-1, -2))
            }
            addView(moreMenu)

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

            // Compact live transcript row: independent of question judgment and answer status,
            // shows interim (partial) or latest other-speaker final line; tap to expand/collapse.
            transcriptControl = TextView(context).apply {
                text = context.getString(R.string.overlay_transcript_label_idle) + " · " +
                    context.getString(R.string.overlay_transcript_placeholder)
                textSize = 11f
                setTextColor(primaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = roundedBackground(cardColor, borderColor)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(4)
                }
                isClickable = true
                isFocusable = true
                contentDescription = context.getString(R.string.overlay_transcript_expand)
                setOnClickListener { toggleTranscriptExpanded() }
            }
            addView(transcriptControl)

            val questionCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedBackground(cardColor, borderColor)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(6)
                }
            }
            questionCardView = questionCard
            val questionScroll = CappedScrollView(context).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                isVerticalScrollBarEnabled = true
            }
            questionScrollView = questionScroll
            val questionContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(-1, -2)
            }
            questionText = TextView(context).apply {
                text = context.getString(R.string.overlay_waiting_question)
                textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            questionContainer.addView(questionText)
            questionRawText = TextView(context).apply {
                textSize = 11f
                setTextColor(secondaryText)
                setPadding(0, dp(4), 0, 0)
                isVisible = false
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            questionContainer.addView(questionRawText)
            questionTranslationText = TextView(context).apply {
                textSize = 12.5f
                setTextColor(primaryText)
                setPadding(0, dp(4), 0, 0)
                isVisible = false
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            questionContainer.addView(questionTranslationText)
            questionScroll.addView(questionContainer)
            questionCard.addView(questionScroll)
            addView(questionCard)

            translationNoticeControl = TextView(context).apply {
                textSize = 11f
                setTextColor(primaryText)
                setPadding(dp(8), dp(5), dp(8), dp(5))
                background = roundedBackground(cardColor, borderColor)
                isClickable = true
                isFocusable = true
                isVisible = false
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(4)
                }
                setOnClickListener { onRetryTranslationCallback?.invoke() }
            }
            addView(translationNoticeControl)

            statusText = TextView(context).apply {
                textSize = 10f
                setTextColor(secondaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(4), dp(2), dp(3))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            addView(statusText)

            val answerCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBackground(cardColor, borderColor)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            }
            answerCardView = answerCard
            val answerLabel = TextView(context).apply {
                text = context.getString(R.string.overlay_label_answer)
                textSize = 11f
                setTextColor(secondaryText)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, dp(6))
            }
            answerLabelText = answerLabel
            answerCard.addView(answerLabel)
            val scrollView = ScrollView(context).apply {
                isFillViewport = false
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                setOnScrollChangeListener { _, _, _, _, _ -> refreshLatestButton() }
            }
            answerScrollView = scrollView
            val answerContentContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(-1, -2)
            }
            englishHeaderText = TextView(context).apply {
                text = context.getString(R.string.bil_overlay_english_label)
                textSize = 11f
                setTextColor(secondaryText)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, dp(4))
                isVisible = false
            }
            answerContentContainer.addView(englishHeaderText)
            answerText = TextView(context).apply {
                text = context.getString(R.string.overlay_waiting_answer)
                textSize = answerFontSizeSp
                setTextColor(primaryText)
                setLineSpacing(dp(2).toFloat(), 1.0f)
                setTextIsSelectable(false)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            answerContentContainer.addView(answerText)
            chineseSectionContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                isVisible = false
                setPadding(0, dp(8), 0, 0)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                val chineseHeader = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(context).apply {
                        text = context.getString(R.string.bil_overlay_chinese_label)
                        textSize = 11f
                        setTextColor(secondaryText)
                        setTypeface(typeface, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    })
                    chineseToggleControl = control(chineseToggleLabel(), 64) { toggleChineseVisible() }
                    addView(chineseToggleControl)
                }
                addView(chineseHeader)
                chineseAnswerText = TextView(context).apply {
                    textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
                    setTextColor(secondaryText)
                    setLineSpacing(dp(2).toFloat(), 1.0f)
                    setTextIsSelectable(false)
                    isVisible = chineseVisible
                    layoutParams = LinearLayout.LayoutParams(-1, -2)
                }
                addView(chineseAnswerText)
            }
            answerContentContainer.addView(chineseSectionContainer)
            scrollView.addView(answerContentContainer)
            val answerViewport = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
                addView(scrollView, FrameLayout.LayoutParams(-1, -1))
            }
            answerCard.addView(answerViewport)
            addView(answerCard)
            val bottomControls = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) }
            }
            fullAnswerToggleControl = control(context.getString(R.string.bil_action_show_full_answer), 0) {
                onToggleFullAnswer()
            }.apply {
                minHeight = dp(44)
                isVisible = false
            }
            bottomControls.addView(fullAnswerToggleControl, LinearLayout.LayoutParams(0, -2, 1f))
            chineseVisibilityToggle = control(context.getString(R.string.overlay_action_show_chinese), 0) {
                toggleChineseVisible()
            }.apply {
                minHeight = dp(44)
                isVisible = false
            }
            bottomControls.addView(chineseVisibilityToggle, LinearLayout.LayoutParams(0, -2, 1f))
            answerLatestButton = control(context.getString(R.string.overlay_action_latest), 0) {
                returnToLatest()
            }.apply {
                minHeight = dp(44)
                isVisible = false
            }
            bottomControls.addView(answerLatestButton, LinearLayout.LayoutParams(0, -2, 1f))
            bottomControlsContainer = bottomControls
            addView(bottomControls)
            // Opt-in local-mic trigger status + explicit authorization entry, always visible in the
            // expanded panel so the state and fallback reason are clear without crowding the answer.
            micControl = control(context.getString(R.string.overlay_mic_off), 0) {
                onToggleLocalMicCallback?.invoke()
            }.apply {
                minHeight = dp(34)
                textSize = 11f
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(2), dp(8), dp(2))
                contentDescription = context.getString(R.string.overlay_mic_off)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
            }
            addView(micControl)
            // LIVE-19: persistent immediate-answer action, always visible in the expanded panel and
            // placed in its own reserved row (never inside "more", never overlapping answer text).
            immediateAnswerControl = control(context.getString(R.string.live_trigger_immediate_answer), 0) {
                onImmediateAnswerCallback?.invoke()
            }.apply {
                minHeight = dp(44)
                setTypeface(typeface, Typeface.BOLD)
                contentDescription = context.getString(R.string.live_trigger_immediate_answer)
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
            }
            addView(immediateAnswerControl)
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

    private fun toggleMoreMenu() {
        moreMenuOpen = !moreMenuOpen
        moreMenu?.isVisible = moreMenuOpen
        if (!moreMenuOpen) adjustPanel?.isVisible = false
        scheduleAnswerHeightUpdate()
    }

    private fun toggleAdjustments() {
        adjustPanel?.let {
            it.isVisible = !it.isVisible
            scheduleAnswerHeightUpdate()
        }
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
        chineseAnswerText?.textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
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
        chineseVisible = false
        securePrivacy = false
        preferences.edit()
            .putBoolean("automatic_height", true)
            .putBoolean("chinese_visible", false)
            .putBoolean("secure_privacy", false)
            .putInt("pos_x", panelX)
            .putInt("pos_y", panelY)
            .remove(OverlayCustomization.LEGACY_FONT_SIZE_PREF_KEY)
            .apply()
        persistCustomization()
        params?.let { current ->
            current.x = OverlayCustomization.clampPosition(panelX, panelWidth, bounds.first)
            current.y = OverlayCustomization.clampPosition(panelY, renderedPanelHeight, bounds.second)
            current.flags = OverlayCustomization.windowFlags(
                current.flags,
                securePrivacy,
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
            .putFloat(OverlayCustomization.FONT_SIZE_PREF_KEY, answerFontSizeSp)
            .remove(OverlayCustomization.LEGACY_FONT_SIZE_PREF_KEY)
            .apply()
    }

    private fun resizeWindow() {
        val current = params ?: return
        val bounds = availableBounds()
        panelWidth = normalizedWidth(panelWidth, bounds.first)
        panelHeight = normalizedHeight(panelHeight, bounds.second)
        val collapsedHeight = dp(52).coerceAtMost(bounds.second)
        current.width = normalizedWidth(panelWidth, bounds.first)
        current.height = if (isCollapsed) collapsedHeight else renderedPanelHeight.coerceAtMost(bounds.second)
        current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
        current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
        applyCompactLayout()
        refreshLatestButton()
        overlayView?.let { windowManager.updateViewLayout(it, current) }
    }

    private fun isCompactPanel(): Boolean {
        val bounds = availableBounds()
        return OverlayCustomization.isCompactOverlay(
            panelHeightPx = panelHeight,
            availableHeightPx = bounds.second,
            density = context.resources.displayMetrics.density,
        )
    }

    /**
     * Fixed narrow panel (down to 240x220dp): compact header/padding, hide secondary rows only
     * while keeping the capped scrollable question card, translation retry notice/entry, readable
     * answer viewport and immediate-answer action. Non-compact panels keep every existing row.
     */
    private fun applyCompactLayout() {
        val compact = isCompactPanel()
        val density = context.resources.displayMetrics.density
        val panel = fullPanel ?: return
        val padL = dp(if (compact) 8 else 16)
        val padT = dp(if (compact) 4 else 12)
        val padR = dp(if (compact) 8 else 16)
        val padB = dp(if (compact) 4 else 14)
        if (panel.paddingLeft != padL || panel.paddingTop != padT ||
            panel.paddingRight != padR || panel.paddingBottom != padB
        ) {
            panel.setPadding(padL, padT, padR, padB)
        }
        headerRow?.let { row ->
            val target = dp(if (compact) 32 else 44)
            for (index in 0 until row.childCount) {
                val child = row.getChildAt(index)
                if (child.minimumHeight != target) child.minimumHeight = target
            }
        }
        transcriptControl?.let { if (it.isVisible != !compact) it.isVisible = !compact }
        // Keep the bottom row in compact mode: it hosts the Chinese-visibility toggle ("点击显示中文")
        // and the full-answer toggle; only the "latest" button is hidden while not reviewing.
        bottomControlsContainer?.let { row ->
            val lp = row.layoutParams as? LinearLayout.LayoutParams
            val margin = dp(if (compact) 2 else 4)
            if (lp != null && lp.topMargin != margin) {
                lp.topMargin = margin
                row.layoutParams = lp
            }
            if (!row.isVisible) row.isVisible = true
        }
        micControl?.let { if (it.isVisible != !compact) it.isVisible = !compact }
        statusText?.let {
            val shouldShow = !compact && !it.text.isNullOrBlank()
            if (it.isVisible != shouldShow) it.isVisible = shouldShow
        }
        answerLabelText?.let { if (it.isVisible != !compact) it.isVisible = !compact }
        englishHeaderText?.let { if (it.isVisible != (!compact && lastBilingualVisible)) it.isVisible = !compact && lastBilingualVisible }
        questionCardView?.let { card ->
            val l = dp(if (compact) 8 else 10)
            val t = dp(if (compact) 2 else 6)
            if (card.paddingLeft != l || card.paddingTop != t || card.paddingRight != l || card.paddingBottom != t) {
                card.setPadding(l, t, l, t)
            }
        }
        answerCardView?.let { card ->
            val h = dp(if (compact) 8 else 10)
            val v = dp(if (compact) 4 else 8)
            if (card.paddingLeft != h || card.paddingTop != v || card.paddingRight != h || card.paddingBottom != v) {
                card.setPadding(h, v, h, v)
            }
        }
        translationNoticeControl?.let { notice ->
            val hPad = dp(if (compact) 4 else 8)
            val vPad = dp(if (compact) 2 else 5)
            if (notice.paddingLeft != hPad || notice.paddingTop != vPad ||
                notice.paddingRight != hPad || notice.paddingBottom != vPad
            ) {
                notice.setPadding(hPad, vPad, hPad, vPad)
            }
            val size = if (compact) 10f else 11f
            if (notice.textSize != size) notice.textSize = size
            val maxLines = if (compact) 2 else Int.MAX_VALUE
            if (notice.maxLines != maxLines) notice.maxLines = maxLines
            notice.ellipsize = if (compact) TextUtils.TruncateAt.END else null
            val minH = 0
            if (notice.minimumHeight != minH) notice.minimumHeight = minH
        }
        fun styleToggle(control: TextView?) {
            control?.let { tv ->
                val minH = dp(if (compact) 24 else 44)
                if (tv.minimumHeight != minH) tv.minimumHeight = minH
                val size = if (compact) 10f else 12f
                if (tv.textSize != size) tv.textSize = size
                val maxLines = if (compact) 1 else Int.MAX_VALUE
                if (tv.maxLines != maxLines) tv.maxLines = maxLines
                tv.ellipsize = if (compact) TextUtils.TruncateAt.END else null
            }
        }
        styleToggle(fullAnswerToggleControl)
        styleToggle(chineseVisibilityToggle)
        styleToggle(answerLatestButton)
        immediateAnswerControl?.let { action ->
            val minH = dp(if (compact) 30 else 44)
            if (action.minimumHeight != minH) action.minimumHeight = minH
            val size = if (compact) 11f else 12f
            if (action.textSize != size) action.textSize = size
        }
        questionScrollView?.let { scroll ->
            val height = if (isCollapsed) panelHeight
            else (params?.height ?: renderedPanelHeight).coerceAtLeast(1)
            val maxH = OverlayCustomization.questionScrollMaxHeight(height, density, compact)
            if (scroll.maxHeightPx != maxH) {
                scroll.maxHeightPx = maxH
                scroll.requestLayout()
            }
        }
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
        applyCompactLayout()
        updateCollapseState(isCollapsed)
        val reviewContent = viewedQuestionId?.let { id ->
            oralHistory.firstOrNull { it.id == id }?.let(::contentForReview)
        }
        (reviewContent ?: latestContent)?.let { renderContent(it, preserveScroll = true) }
        refreshReviewControl()
        refreshLatestButton()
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
            current.width = if (collapsed) dp(64).coerceAtMost(bounds.first) else normalizedWidth(panelWidth, bounds.first)
            renderedPanelHeight = if (collapsed) dp(52).coerceAtMost(bounds.second) else initialRenderedHeight(bounds.second)
            current.height = renderedPanelHeight
            current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
            current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
            applyCompactLayout()
            overlayView?.let { windowManager.updateViewLayout(it, current) }
        }
    }

    internal fun updateContent(
        question: String,
        answer: String,
        generating: Boolean,
        status: String,
        offlinePreview: Boolean = false,
        questionTranslation: String = "",
        answerChinese: String = "",
        translationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
        questionTranslationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
        answerTranslationError: String = "",
        effectiveLanguage: String = "zh-CN",
        oralStatus: OralQuestionStatus = OralQuestionStatus.LISTENING,
        rawQuestion: String = "",
        questionId: Long? = null,
        oralHistory: List<OralHistoryItem> = emptyList(),
        answerShort: String = answer,
        answerShortChinese: String = "",
        showFullAnswer: Boolean = false,
        transcriptLine: String = "",
        transcriptFinal: Boolean = false,
        localMicConsent: Boolean = false,
        localMicActive: Boolean = false,
        localMicStatus: String = "",
        revision: Int = 1,
        retryDisabled: Boolean = false,
        retryBlockedMessage: String = "",
    ) {
        val content = OverlayContent(
            question = question,
            answer = answer,
            generating = generating,
            status = status,
            offlinePreview = offlinePreview,
            questionTranslation = questionTranslation,
            answerChinese = answerChinese,
            translationStatus = translationStatus,
            questionTranslationStatus = questionTranslationStatus,
            answerTranslationError = answerTranslationError,
            effectiveLanguage = effectiveLanguage,
            oralStatus = oralStatus,
            rawQuestion = rawQuestion,
            questionId = questionId,
            oralHistory = oralHistory,
            answerShort = answerShort,
            answerShortChinese = answerShortChinese,
            showFullAnswer = showFullAnswer,
            transcriptLine = transcriptLine,
            transcriptFinal = transcriptFinal,
            localMicConsent = localMicConsent,
            localMicActive = localMicActive,
            localMicStatus = localMicStatus,
            revision = revision,
            retryDisabled = retryDisabled,
            retryBlockedMessage = retryBlockedMessage,
        )
        updateContent(content)
    }

    /** Single full-payload entry used by OverlayService for live updates, history paging and locale refresh. */
    internal fun updateContent(content: OverlayContent) {
        latestContent = content
        oralHistory = content.oralHistory
        val questionId = content.questionId
        val newQuestion = questionId != null && latestQuestionId != null && questionId != latestQuestionId
        if (questionId != null) latestQuestionId = questionId
        if (viewedQuestionId != null && oralHistory.none { it.id == viewedQuestionId }) {
            viewedQuestionId = null
        }
        if (content.historyTurnId != null && viewedQuestionId != null) {
            // Explicit history paging always wins over an older oral-history review selection.
            viewedQuestionId = null
            hasNewAnswerContent = false
            hasNewQuestion = false
        }
        if (viewedQuestionId != null) {
            // Manual review: never force-scroll or replace the viewed question; only flag the new one.
            // The live transcript and local-mic rows remain live and independent of the review state.
            renderLiveRows(content)
            if (newQuestion) {
                hasNewAnswerContent = true
                hasNewQuestion = true
            }
            refreshLatestButton()
            refreshReviewControl()
            return
        }
        renderContent(content)
        refreshReviewControl()
    }

    private fun renderLiveRows(content: OverlayContent) {
        val transcript = content.transcriptLine.trim()
        val transcriptLabel = context.getString(
            when {
                transcript.isBlank() -> R.string.overlay_transcript_label_idle
                content.transcriptFinal -> R.string.overlay_transcript_label_final
                else -> R.string.overlay_transcript_label_partial
            },
        )
        val body = transcript.ifBlank { context.getString(R.string.overlay_transcript_placeholder) }
        transcriptControl?.text = "$transcriptLabel · $body"
        transcriptControl?.maxLines = if (transcriptExpanded) 6 else 1
        transcriptControl?.ellipsize = if (transcriptExpanded) null else TextUtils.TruncateAt.END
        transcriptControl?.contentDescription = context.getString(
            if (transcriptExpanded) R.string.overlay_transcript_collapse
            else R.string.overlay_transcript_expand,
        )
        val micHeadline = context.getString(
            when {
                !content.localMicConsent -> R.string.overlay_mic_off
                content.localMicActive -> R.string.overlay_mic_on
                else -> R.string.overlay_mic_consented_inactive
            },
        )
        val originalMicStatus = content.localMicStatus.trim()
        val showMicReason = originalMicStatus.isNotBlank() &&
            !(content.localMicActive && originalMicStatus.startsWith("本地麦克风触发已开启")) &&
            !(!content.localMicConsent && originalMicStatus.startsWith("本地麦克风触发已关闭"))
        val shownMicStatus = if (showMicReason) UiMessageLocalizer.render(context, originalMicStatus).trim() else ""
        micControl?.text = if (shownMicStatus.isNotBlank()) "$micHeadline\n$shownMicStatus" else micHeadline
        micControl?.contentDescription = if (shownMicStatus.isNotBlank()) "$micHeadline，$shownMicStatus" else micHeadline
    }

    private fun toggleTranscriptExpanded() {
        transcriptExpanded = !transcriptExpanded
        latestContent?.let { renderLiveRows(it) }
        scheduleAnswerHeightUpdate()
    }

    private fun phaseLabel(status: OralQuestionStatus): String = context.getString(
        when (status) {
            OralQuestionStatus.LISTENING -> R.string.overlay_phase_listening
            OralQuestionStatus.NEEDS_DETAIL -> R.string.overlay_phase_needs_detail
            OralQuestionStatus.ANSWERING -> R.string.overlay_phase_answering
            OralQuestionStatus.COMPLETED -> R.string.overlay_phase_completed
            OralQuestionStatus.FAILED -> R.string.overlay_phase_failed
            OralQuestionStatus.SUPERSEDED -> R.string.overlay_phase_completed
            OralQuestionStatus.SKIPPED -> R.string.overlay_phase_skipped
        },
    )

    private fun renderContent(content: OverlayContent, preserveScroll: Boolean = false) {
        applyCompactLayout()
        val compactLayout = isCompactPanel()
        val cleanQuestion = content.question.substringAfterLast("\nQuestion: ").trim()
        val questionLabel = if (content.offlinePreview) context.getString(R.string.offline_preview_question) else cleanQuestion
        val questionPresentation = OverlayDisplayPolicy.questionPresentation(
            questionLabel = questionLabel,
            rawQuestion = content.rawQuestion,
            showRawQuestion = showRawQuestion,
            questionTranslation = content.questionTranslation,
        )
        val baseQuestion = if (questionLabel.isNotBlank()) context.getString(R.string.overlay_question_prefix, questionLabel)
            else context.getString(R.string.overlay_waiting_question)
        val rawText = if (questionPresentation.rawTranscriptLine.isNotBlank()) {
            context.getString(R.string.asr_raw_transcript_inline, questionPresentation.rawTranscriptLine)
        } else ""
        val translationText = if (questionPresentation.translationLine.isNotBlank()) {
            context.getString(R.string.asr_bilingual_translation_inline, questionPresentation.translationLine)
        } else ""
        val questionChanged = questionText?.text?.toString() != baseQuestion
        val oldAnswer = answerText?.text?.toString().orEmpty()
        val displayAnswer = OverlayDisplayPolicy.displayAnswer(
            fullAnswer = content.answer,
            shortAnswer = content.answerShort,
            showFullAnswer = content.showFullAnswer,
        ).ifBlank {
            when (content.oralStatus) {
                OralQuestionStatus.LISTENING -> context.getString(R.string.overlay_phase_listening)
                OralQuestionStatus.NEEDS_DETAIL -> context.getString(R.string.overlay_phase_needs_detail)
                OralQuestionStatus.ANSWERING -> context.getString(R.string.overlay_generating_answer)
                OralQuestionStatus.FAILED -> context.getString(R.string.overlay_phase_failed)
                OralQuestionStatus.SKIPPED -> context.getString(R.string.overlay_phase_skipped)
                else -> context.getString(if (content.generating) R.string.overlay_generating_answer else R.string.overlay_waiting_answer)
            }
        }
        val showBilingual = (content.effectiveLanguage == "en-US" || content.answerChinese.isNotBlank() ||
            content.answerShortChinese.isNotBlank()) &&
            (content.answer.isNotBlank() || content.generating || content.answerChinese.isNotBlank() ||
                content.answerShortChinese.isNotBlank() ||
                content.translationStatus == BilingualTranslationStatus.STREAMING ||
                content.translationStatus == BilingualTranslationStatus.FAILED)
        lastBilingualVisible = showBilingual
        val showingShortChinese = !content.showFullAnswer && content.answerShortChinese.isNotBlank()
        val baseChinese = if (showingShortChinese) content.answerShortChinese else content.answerChinese
        val displayChinese = when {
            showingShortChinese -> baseChinese
            content.answerChinese.isNotBlank() && content.translationStatus == BilingualTranslationStatus.STREAMING ->
                "${content.answerChinese}\n${context.getString(R.string.bil_translation_streaming)}"
            content.answerChinese.isNotBlank() && content.translationStatus == BilingualTranslationStatus.FAILED ->
                "${content.answerChinese}\n${context.getString(R.string.bil_translation_failed_non_blocking)}"
            content.answerChinese.isNotBlank() -> content.answerChinese
            content.translationStatus == BilingualTranslationStatus.STREAMING ->
                context.getString(R.string.bil_translation_streaming)
            content.translationStatus == BilingualTranslationStatus.FAILED ->
                context.getString(R.string.bil_translation_failed_non_blocking)
            else -> ""
        }
        val oldChinese = chineseAnswerText?.text?.toString().orEmpty()
        val answerChanged = OverlayDisplayPolicy.answerContentChanged(
            previousAnswerText = oldAnswer,
            previousChineseText = oldChinese,
            nextAnswerMarkdown = displayAnswer,
            nextChineseMarkdown = displayChinese,
        )
        val wasAtLatest = isAtLatest()
        renderLiveRows(content)
        questionText?.text = baseQuestion
        questionRawText?.text = rawText
        questionRawText?.isVisible = rawText.isNotBlank()
        questionTranslationText?.text = translationText
        questionTranslationText?.isVisible = translationText.isNotBlank()
        val notice = OverlayDisplayPolicy.translationNotice(
            questionTranslation = content.questionTranslation,
            questionTranslationStatus = content.questionTranslationStatus,
            answerTranslationStatus = content.translationStatus,
            hasAnswer = content.answer.isNotBlank() || content.answerShort.isNotBlank() || content.generating,
            isReviewing = viewedQuestionId != null,
            retryDisabled = content.retryDisabled,
            retryBlockedMessage = content.retryBlockedMessage,
        )
        val noticeMessages = buildList {
            if (notice.questionFailed) {
                add(context.getString(R.string.bil_question_translation_failed_non_blocking))
            }
            if (notice.answerFailed) {
                val base = context.getString(R.string.bil_translation_failed_non_blocking)
                val detail = UiMessageLocalizer.render(context, content.answerTranslationError.trim()).trim()
                add(if (detail.isNotBlank()) "$base $detail" else base)
            }
            if (notice.retryDisabled && notice.blockedMessage.isNotBlank()) {
                add(UiMessageLocalizer.render(context, notice.blockedMessage).trim())
            }
        }
        val retrySuffix = if (notice.retryable) {
            " · " + context.getString(R.string.bil_action_retry_translation)
        } else {
            ""
        }
        val noticeText = if (noticeMessages.isEmpty()) "" else noticeMessages.joinToString(" ") + retrySuffix
        translationNoticeControl?.text = noticeText
        translationNoticeControl?.contentDescription = noticeText
        translationNoticeControl?.isVisible = notice.visible && noticeText.isNotBlank()
        translationNoticeControl?.isEnabled = notice.retryable
        translationNoticeControl?.isClickable = notice.retryable
        translationNoticeControl?.isFocusable = notice.retryable
        translationNoticeControl?.alpha = if (notice.retryable) 1f else 0.6f
        if (!preserveScroll) {
            if (questionChanged) {
                hasNewAnswerContent = false
                hasNewQuestion = false
                answerScrollView?.post { answerScrollView?.scrollTo(0, 0) }
            } else if (answerChanged) {
                if (wasAtLatest) {
                    hasNewAnswerContent = false
                    answerScrollView?.post { answerScrollView?.fullScroll(View.FOCUS_DOWN) }
                } else {
                    hasNewAnswerContent = true
                }
            }
        }
        answerLabelText?.isVisible = !compactLayout
        englishHeaderText?.isVisible = showBilingual && !compactLayout
        answerText?.textSize = answerFontSizeSp
        answerText?.text = styledAnswer(displayAnswer)
        val hasChinese = showBilingual && displayChinese.isNotBlank()
        lastContentEnglish = content.effectiveLanguage == "en-US"
        val showChineseNow = OverlayDisplayPolicy.revealChinese(content.effectiveLanguage, chineseVisible)
        chineseSectionContainer?.isVisible = OverlayDisplayPolicy.showChineseSection(
            effectiveLanguage = content.effectiveLanguage,
            hasChinese = hasChinese,
            chineseVisible = chineseVisible,
        )
        chineseToggleControl?.text = chineseToggleLabel()
        chineseAnswerText?.textSize = OverlayCustomization.questionFontSizeSp(answerFontSizeSp)
        chineseAnswerText?.text = styledAnswer(displayChinese)
        chineseAnswerText?.isVisible = showChineseNow && displayChinese.isNotBlank()
        chineseVisibilityToggle?.text = context.getString(
            if (chineseVisible) R.string.overlay_action_hide_chinese else R.string.overlay_action_show_chinese,
        )
        chineseVisibilityToggle?.isVisible = OverlayDisplayPolicy.showChineseToggle(
            effectiveLanguage = content.effectiveLanguage,
            hasChinese = hasChinese,
            isReviewing = viewedQuestionId != null,
        )
        fullAnswerToggleControl?.text = context.getString(
            if (content.showFullAnswer) R.string.bil_action_collapse_full_answer
            else R.string.bil_action_show_full_answer,
        )
        fullAnswerToggleControl?.isVisible = viewedQuestionId == null &&
            OverlayDisplayPolicy.showFullAnswerToggle(
                fullAnswer = content.answer,
                shortAnswer = content.answerShort,
                showFullAnswer = content.showFullAnswer,
            )
        val phase = phaseLabel(content.oralStatus)
        val reviewLabel = when (SpeechRouteRuntime.state.value.status) {
            SpeechRouteState.WAITING_REVIEW -> context.getString(R.string.overlay_review_waiting)
            SpeechRouteState.LOCAL_FALLBACK -> context.getString(R.string.overlay_review_fallback)
            else -> ""
        }
        val statusLine = listOf(
            phase,
            UiMessageLocalizer.render(context, content.status),
            if (viewedQuestionId == null) reviewLabel else "",
        ).filter { it.isNotBlank() }.joinToString(" · ")
        statusText?.text = statusLine
        statusText?.isVisible = statusLine.isNotBlank() && !compactLayout
        rawQuestionControl?.text = context.getString(
            if (showRawQuestion) R.string.overlay_action_raw_hide else R.string.overlay_action_raw,
        )
        refreshLatestButton()
        scheduleAnswerHeightUpdate()
    }

    private fun contentForReview(item: OralHistoryItem): OverlayContent = OverlayContent(
        question = item.question,
        answer = item.answer,
        generating = item.status == OralQuestionStatus.ANSWERING,
        status = item.needsDetail.ifBlank { "" },
        offlinePreview = false,
        questionTranslation = item.questionTranslation,
        answerChinese = item.answerChinese,
        translationStatus = if (item.answerChinese.isNotBlank()) BilingualTranslationStatus.READY else BilingualTranslationStatus.IDLE,
        questionTranslationStatus = if (item.questionTranslation.isNotBlank()) BilingualTranslationStatus.READY else BilingualTranslationStatus.IDLE,
        effectiveLanguage = latestContent?.effectiveLanguage ?: "zh-CN",
        oralStatus = item.status,
        rawQuestion = item.rawText,
        answerShort = item.answer,
        answerShortChinese = item.answerChinese,
        showFullAnswer = true,
        transcriptLine = latestContent?.transcriptLine.orEmpty(),
        transcriptFinal = latestContent?.transcriptFinal ?: false,
        localMicConsent = latestContent?.localMicConsent ?: false,
        localMicActive = latestContent?.localMicActive ?: false,
        localMicStatus = latestContent?.localMicStatus.orEmpty(),
        revision = latestContent?.revision ?: 1,
    )

    private fun toggleRawQuestion() {
        showRawQuestion = !showRawQuestion
        val viewed = viewedQuestionId?.let { id -> oralHistory.firstOrNull { it.id == id } }
        val content = if (viewed != null) contentForReview(viewed) else latestContent
        if (content != null) renderContent(content, preserveScroll = true)
        rawQuestionControl?.text = context.getString(
            if (showRawQuestion) R.string.overlay_action_raw_hide else R.string.overlay_action_raw,
        )
    }

    private fun toggleReviewQuestion() {
        if (viewedQuestionId != null) {
            returnToLatest()
            return
        }
        val previous = oralHistory.lastOrNull { it.id != latestQuestionId } ?: return
        viewedQuestionId = previous.id
        hasNewAnswerContent = false
        hasNewQuestion = false
        renderContent(contentForReview(previous), preserveScroll = true)
        refreshReviewControl()
        refreshLatestButton()
    }

    private fun returnToLatest() {
        val wasReviewing = viewedQuestionId != null
        viewedQuestionId = null
        hasNewAnswerContent = false
        hasNewQuestion = false
        if (wasReviewing) {
            latestContent?.let { renderContent(it) }
        } else {
            scrollToLatest()
        }
        refreshReviewControl()
        refreshLatestButton()
    }

    private fun refreshReviewControl() {
        val control = reviewControl ?: return
        val hasPrevious = oralHistory.any { it.id != latestQuestionId }
        control.isVisible = viewedQuestionId != null || hasPrevious
        control.text = context.getString(
            if (viewedQuestionId != null) R.string.overlay_action_return_latest
            else R.string.overlay_action_review_previous,
        )
    }

    internal fun toggleChineseCollapsed() = toggleChineseVisible()

    internal fun toggleChineseVisible() {
        chineseVisible = !chineseVisible
        preferences.edit().putBoolean("chinese_visible", chineseVisible)
            .putBoolean("chinese_collapsed", !chineseVisible).apply()
        chineseToggleControl?.text = chineseToggleLabel()
        chineseVisibilityToggle?.text = context.getString(
            if (chineseVisible) R.string.overlay_action_hide_chinese else R.string.overlay_action_show_chinese,
        )
        val showChineseNow = OverlayDisplayPolicy.revealChinese(
            if (lastContentEnglish) "en-US" else "zh-CN",
            chineseVisible,
        )
        val hasChinese = lastBilingualVisible && !chineseAnswerText?.text.isNullOrBlank()
        chineseSectionContainer?.isVisible = hasChinese && showChineseNow
        chineseAnswerText?.isVisible = showChineseNow && !chineseAnswerText?.text.isNullOrBlank()
        scheduleAnswerHeightUpdate()
    }

    internal fun isChineseCollapsed(): Boolean = !chineseVisible

    private fun chineseToggleLabel(): String = context.getString(
        if (chineseVisible) R.string.bil_overlay_collapse_chinese
        else R.string.bil_overlay_expand_chinese,
    )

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

    /**
     * Pause-isolation gate: when overlay updates are paused showing turn A while live state moved
     * to turn B, disable and explain the retry entry without issuing any request against B.
     */
    internal fun setTranslationRetryBlocked(blocked: Boolean, message: String) {
        val content = latestContent ?: return
        if (content.retryDisabled == blocked && content.retryBlockedMessage == message) return
        val updated = content.copy(retryDisabled = blocked, retryBlockedMessage = message)
        latestContent = updated
        if (viewedQuestionId == null) renderContent(updated, preserveScroll = true)
    }

    internal fun refreshLocale(newContext: Context, content: OverlayContent) {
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
        updateContent(content)
        updateHistoryNavigation(historyIndex, historyCount)
    }

    internal fun refreshLocale(
        newContext: Context,
        question: String,
        answer: String,
        generating: Boolean,
        status: String,
        offlinePreview: Boolean,
        questionTranslation: String = "",
        answerChinese: String = "",
        translationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
        questionTranslationStatus: BilingualTranslationStatus = BilingualTranslationStatus.IDLE,
        answerTranslationError: String = "",
        effectiveLanguage: String = "zh-CN",
        oralStatus: OralQuestionStatus = OralQuestionStatus.LISTENING,
        rawQuestion: String = "",
        questionId: Long? = null,
        oralHistory: List<OralHistoryItem> = emptyList(),
        answerShort: String = answer,
        answerShortChinese: String = "",
        showFullAnswer: Boolean = false,
        transcriptLine: String = "",
        transcriptFinal: Boolean = false,
        localMicConsent: Boolean = false,
        localMicActive: Boolean = false,
        localMicStatus: String = "",
        revision: Int = 1,
        retryDisabled: Boolean = false,
        retryBlockedMessage: String = "",
    ) {
        refreshLocale(
            newContext = newContext,
            content = OverlayContent(
                question = question,
                answer = answer,
                generating = generating,
                status = status,
                offlinePreview = offlinePreview,
                questionTranslation = questionTranslation,
                answerChinese = answerChinese,
                translationStatus = translationStatus,
                questionTranslationStatus = questionTranslationStatus,
                answerTranslationError = answerTranslationError,
                effectiveLanguage = effectiveLanguage,
                oralStatus = oralStatus,
                rawQuestion = rawQuestion,
                questionId = questionId,
                oralHistory = oralHistory,
                answerShort = answerShort,
                answerShortChinese = answerShortChinese,
                showFullAnswer = showFullAnswer,
                transcriptLine = transcriptLine,
                transcriptFinal = transcriptFinal,
                localMicConsent = localMicConsent,
                localMicActive = localMicActive,
                localMicStatus = localMicStatus,
                revision = revision,
                retryDisabled = retryDisabled,
                retryBlockedMessage = retryBlockedMessage,
            ),
        )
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
        // Fixed chrome includes the reserved persistent immediate-answer row below the answer card,
        // so automatic height growth never squeezes or overlaps the answer viewport.
        val fixedHeight = OverlayCustomization.fixedChromeHeight(
            panelHeight = panel.height,
            scrollHeight = scroll.height,
            fallbackChromeHeight = viewportTop + scroll.marginBottom + card.paddingBottom +
                card.marginBottom + panel.paddingBottom + panel.marginBottom + root.paddingBottom +
                scroll.paddingTop + scroll.paddingBottom +
                (bottomControlsContainer?.takeIf { it.isVisible }?.height ?: 0) +
                (micControl?.height ?: 0) + dp(2) +
                (immediateAnswerControl?.height ?: 0) + dp(4),
        )
        // ScrollView lays out the content container at its full wrapped height independently of the viewport.
        val contentChild = scroll.getChildAt(0) ?: text
        val answerHeight = contentChild.height + contentChild.marginTop + contentChild.marginBottom
        val minimumHeight = maxOf(panelHeight, fixedHeight)
        val bounds = availableBounds()
        val horizontalChrome = panel.paddingLeft + panel.paddingRight + card.paddingLeft + card.paddingRight +
            scroll.paddingLeft + scroll.paddingRight + dp(16)
        val longestLine = text.text.toString().split('\n').maxOfOrNull { line ->
            runCatching { text.paint.measureText(line) }.getOrDefault(0f)
        } ?: 0f
        val desiredWidth = (longestLine + horizontalChrome).toInt().coerceAtLeast(panelWidth)
        val targetWidth = OverlayCustomization.automaticWidth(
            baselineWidth = panelWidth,
            desiredContentWidth = desiredWidth,
            availableWidth = bounds.first,
            minimumWidth = dp(240).coerceAtMost(bounds.first),
        )
        val widthChanged = current.width != targetWidth
        if (widthChanged) current.width = targetWidth
        val desired = OverlayCustomization.automaticHeight(
            baselineHeight = minimumHeight,
            renderedAnswerHeight = answerHeight,
            baselineAnswerHeight = minimumHeight - fixedHeight,
            availableHeight = bounds.second,
        )
        if (desired == renderedPanelHeight && !widthChanged) return
        renderedPanelHeight = desired
        current.height = desired
        applyCompactLayout()
        refreshLatestButton()
        current.x = OverlayCustomization.clampPosition(current.x, current.width, bounds.first)
        current.y = OverlayCustomization.clampPosition(current.y, current.height, bounds.second)
        windowManager.updateViewLayout(root, current)
        if (widthChanged) root.post { scheduleAnswerHeightUpdate() }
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
            scheduleAnswerHeightUpdate()
        }

        override fun onLowMemory() = Unit
    }

    private fun isAtLatest(): Boolean {
        val scroll = answerScrollView ?: return true
        val child = scroll.getChildAt(0) ?: return true
        return child.bottom - (scroll.height + scroll.scrollY) <= dp(12)
    }

    private fun refreshLatestButton() {
        val reviewing = viewedQuestionId != null
        answerLatestButton?.text = context.getString(
            when {
                reviewing && hasNewQuestion -> R.string.overlay_action_new_question
                reviewing && !hasNewAnswerContent -> R.string.overlay_action_return_latest
                else -> R.string.overlay_action_latest
            },
        )
        answerLatestButton?.isVisible = reviewing || (!isCompactPanel() && hasNewAnswerContent &&
            !answerUpdatesPaused && !isAtLatest())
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
    var onStopAssistCallback: (() -> Unit)? = null
    var onImmediateAnswerCallback: (() -> Unit)? = null
    var onToggleLocalMicCallback: (() -> Unit)? = null
    var onRetryTranslationCallback: (() -> Unit)? = null

    internal fun createPanelForTest(): View = createFullPanel().also { fullPanel = it }

    internal fun immediateAnswerVisibleForTest(): Boolean =
        immediateAnswerControl?.isVisible == true && immediateAnswerControl?.parent === fullPanel

    internal fun immediateAnswerInsideMoreMenuForTest(): Boolean =
        moreMenu?.let { menu -> immediateAnswerControl?.let { control -> isDescendantOf(menu, control) } } == true

    internal fun transcriptRowIsDirectChildForTest(): Boolean =
        transcriptControl?.let { control -> control.parent === fullPanel } == true

    internal fun micRowIsDirectChildForTest(): Boolean =
        micControl?.let { control -> control.parent === fullPanel } == true

    private fun isDescendantOf(parent: View, child: View): Boolean {
        var current: android.view.ViewParent? = child.parent
        while (current != null) {
            if (current === parent) return true
            current = current.parent
        }
        return false
    }

    internal fun chineseAnswerVisibleForTest(): Boolean =
        chineseSectionContainer?.isVisible == true && chineseAnswerText?.isVisible == true

    internal fun chineseSectionVisibleForTest(): Boolean =
        chineseSectionContainer?.isVisible == true

    internal fun questionTranslationVisibleForTest(): Boolean =
        questionTranslationText?.isVisible == true && !questionTranslationText?.text.isNullOrBlank()

    internal fun translationNoticeVisibleForTest(): Boolean =
        translationNoticeControl?.isVisible == true && !translationNoticeControl?.text.isNullOrBlank()

    var onHistoryPreviousCallback: (() -> Unit)? = null
    var onHistoryNextCallback: (() -> Unit)? = null
    var onHistoryLatestCallback: (() -> Unit)? = null

    private fun answerUpdatesLabel() = context.getString(
        if (answerUpdatesPaused) R.string.overlay_action_resume_answer_updates
        else R.string.overlay_action_pause_answer_updates,
    )
}
