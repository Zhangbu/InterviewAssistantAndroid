package com.interviewassistant.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class OverlayState(
    val enabled: Boolean = false,
    val collapsed: Boolean = false,
    val error: String? = null,
    val answerUpdatesPaused: Boolean = false,
    val hasPendingAnswer: Boolean = false,
)

internal data class OverlayActionCallbacks(
    val show: () -> Unit = {},
    val hide: () -> Unit = {},
    val stop: () -> Unit = {},
    val stopGeneration: () -> Unit = {},
    val immediateAnswer: () -> Unit = {},
    val toggleLocalMic: () -> Unit = {},
    val refreshLocale: () -> Unit = {},
)

/** Pure production action routing shared by OverlayService and JVM wiring tests. */
internal object OverlayActionRouter {
    fun dispatch(action: String?, callbacks: OverlayActionCallbacks): Boolean = when (action) {
        OverlayService.ACTION_SHOW -> { callbacks.show(); true }
        OverlayService.ACTION_HIDE -> { callbacks.hide(); true }
        OverlayService.ACTION_STOP -> { callbacks.stop(); true }
        OverlayService.ACTION_STOP_GENERATION -> { callbacks.stopGeneration(); true }
        OverlayService.ACTION_IMMEDIATE_ANSWER -> { callbacks.immediateAnswer(); true }
        OverlayService.ACTION_TOGGLE_LOCAL_MIC -> { callbacks.toggleLocalMic(); true }
        OverlayService.ACTION_REFRESH_LOCALE -> { callbacks.refreshLocale(); true }
        else -> false
    }
}

/** Content-free change key so live-transcript and mic-status updates reach the overlay panel. */
internal fun overlayContentKey(
    question: String,
    questionTranslation: String,
    answer: String,
    answerChinese: String,
    translationStatus: String,
    effectiveLanguage: String,
    generating: Boolean,
    status: String,
    offlinePreview: Boolean,
    questionId: Long? = null,
    revision: Int = 1,
    oralStatus: String = "",
    rawQuestion: String = "",
    needsDetail: String = "",
    answerShort: String = "",
    answerShortChinese: String = "",
    showFullAnswer: Boolean = false,
    transcriptLine: String = "",
    transcriptFinal: Boolean = false,
    localMicConsent: Boolean = false,
    localMicActive: Boolean = false,
    localMicStatus: String = "",
    questionTranslationStatus: String = "",
    answerTranslationError: String = "",
    translationRetryMessage: String = "",
    translationRetryBlocked: Boolean = false,
): String = listOf(
    question,
    questionTranslation,
    answer,
    answerChinese,
    translationStatus,
    effectiveLanguage,
    generating,
    status,
    offlinePreview,
    questionId,
    revision,
    oralStatus,
    rawQuestion,
    needsDetail,
    answerShort,
    answerShortChinese,
    showFullAnswer,
    transcriptLine,
    transcriptFinal,
    localMicConsent,
    localMicActive,
    localMicStatus,
    questionTranslationStatus,
    answerTranslationError,
    translationRetryMessage,
    translationRetryBlocked,
).joinToString("\u0000")

class OverlayService : Service() {
    private var overlayWindow: OverlayWindowManager? = null
    private val scope = MainScope()
    private var answerUpdatesPaused = false
    private var hasPendingAnswer = false
    private var latestState: InterviewState? = null
    private var renderedState: InterviewState? = null
    private var renderedContentKey: String? = null
    private var historyCursor: Int? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch { interviewSession.state.collect(::updateContent) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val handled = OverlayActionRouter.dispatch(
            action,
            OverlayActionCallbacks(
                show = ::showOverlay,
                hide = ::hideOverlay,
                stop = { stopOverlay() },
                stopGeneration = ::stopAnswerGeneration,
                immediateAnswer = ::triggerImmediateAnswer,
                toggleLocalMic = ::toggleLocalMic,
                refreshLocale = ::refreshLocale,
            ),
        )
        if (!handled) {
            when (action) {
                ACTION_UPDATE -> {
                    val updatedAnswer = intent.getStringExtra("answer").orEmpty()
                    updateContent(interviewSession.state.value.copy(
                        activeQuestion = intent.getStringExtra("question").orEmpty(),
                        answer = updatedAnswer,
                        answerShort = updatedAnswer,
                        showFullAnswer = false,
                        generating = intent.getBooleanExtra("generating", false),
                    ), intent.getStringExtra("status").orEmpty())
                }
                else -> stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        runCatching {
            startForeground(OVERLAY_NOTIFICATION_ID, overlayNotification())
            val window = overlayWindow ?: OverlayWindowManager(this, ::refreshLocale, ::toggleFullAnswer).apply {
                onCloseCallback = { stopOverlay() }
                onPauseCallback = ::toggleAnswerUpdates
                onStopGenerationCallback = ::stopAnswerGeneration
                onImmediateAnswerCallback = ::triggerImmediateAnswer
                onToggleLocalMicCallback = ::toggleLocalMic
                onRetryTranslationCallback = ::retryTranslation
                onHistoryPreviousCallback = ::showPreviousHistoryTurn
                onHistoryNextCallback = ::showNextHistoryTurn
                onHistoryLatestCallback = ::showLiveTurn
            }
            window.show()
            overlayWindow = window
            window.setAnswerUpdatesPaused(answerUpdatesPaused, hasPendingAnswer)
            overlayState.value = OverlayState(enabled = true)
            updateContent(interviewSession.state.value)
        }.onFailure {
            stopOverlay(getString(R.string.overlay_error_show_failed))
        }
    }

    private fun updateContent(state: InterviewState, status: String = state.answerStatus) {
        latestState = state
        historyCursor = OverlayCustomization.clampHistoryCursor(historyCursor, state.history.size)
        overlayWindow?.updateHistoryNavigation(historyCursor, state.history.size)
        if (historyCursor != null) {
            renderHistoryTurn(state, historyCursor!!)
            publishOverlayState()
            return
        }
        val key = overlayContentKey(
            question = state.activeQuestion,
            questionTranslation = state.activeQuestionTranslation,
            answer = state.answer,
            answerChinese = state.answerChinese,
            translationStatus = state.answerTranslationStatus.name,
            effectiveLanguage = state.activeAnswerEffectiveLanguage,
            generating = state.generating,
            status = status,
            offlinePreview = state.showingOfflinePreview,
            questionId = state.activeQuestionId,
            revision = state.activeQuestionRevision,
            oralStatus = state.oralStatus.name,
            rawQuestion = state.activeQuestionRaw,
            needsDetail = state.activeQuestionNeedsDetail,
            answerShort = state.answerShort,
            answerShortChinese = state.answerShortChinese,
            showFullAnswer = state.showFullAnswer,
            transcriptLine = state.latestTranscriptLine,
            transcriptFinal = state.latestTranscriptFinal,
            localMicConsent = state.localMicTriggerConsent,
            localMicActive = state.localMicTriggerActive,
            localMicStatus = state.localMicTriggerStatus,
            questionTranslationStatus = state.activeQuestionTranslationStatus.name,
            answerTranslationError = state.answerTranslationError,
            translationRetryMessage = state.translationRetryMessage,
            translationRetryBlocked = state.translationRetryBlocked,
        )
        if (answerUpdatesPaused) {
            hasPendingAnswer = key != renderedContentKey
            syncPauseRetryGate()
            publishOverlayState()
            return
        }
        renderedState = state
        renderedContentKey = key
        hasPendingAnswer = false
        val retryBlock = translationRetryBlock(state)
        overlayWindow?.updateContent(
            question = state.activeQuestion,
            answer = state.answer,
            generating = state.generating,
            status = status,
            offlinePreview = state.showingOfflinePreview,
            questionTranslation = state.activeQuestionTranslation,
            answerChinese = state.answerChinese,
            translationStatus = state.answerTranslationStatus,
            questionTranslationStatus = state.activeQuestionTranslationStatus,
            answerTranslationError = state.answerTranslationError,
            effectiveLanguage = state.activeAnswerEffectiveLanguage,
            oralStatus = state.oralStatus,
            rawQuestion = state.activeQuestionRaw,
            questionId = state.activeQuestionId,
            oralHistory = state.oralHistory,
            answerShort = state.answerShort,
            answerShortChinese = state.answerShortChinese,
            showFullAnswer = state.showFullAnswer,
            transcriptLine = state.latestTranscriptLine,
            transcriptFinal = state.latestTranscriptFinal,
            localMicConsent = state.localMicTriggerConsent,
            localMicActive = state.localMicTriggerActive,
            localMicStatus = state.localMicTriggerStatus,
            revision = state.activeQuestionRevision,
            retryDisabled = retryBlock.first,
            retryBlockedMessage = retryBlock.second,
        )
        publishOverlayState()
    }

    /** True when the retry entry must be disabled with an explicit, non-silent reason. */
    private fun translationRetryBlock(state: InterviewState): Pair<Boolean, String> {
        if (state.translationRetryBlocked && state.translationRetryMessage.isNotBlank()) {
            return true to state.translationRetryMessage
        }
        if (state.hasFailedTranslation()) {
            if (state.generating) {
                return true to getString(R.string.runtime_translation_retry_generating)
            }
            if (state.answerError.isNotBlank()) {
                return true to getString(R.string.runtime_translation_retry_primary_failed)
            }
        }
        return false to ""
    }

    /**
     * Pause isolation: when paused, renderedState A stays visible while latestState may be B.
     * If identity (questionId/revision/question text) diverged, disable and explain retry; never
     * apply B to A's notice except as an explicit stale-disabled message.
     */
    private fun syncPauseRetryGate() {
        val rendered = renderedState ?: return
        val live = latestState ?: rendered
        val gate = OverlayPauseRetryPolicy.evaluate(
            paused = true,
            rendered = rendered.toOverlayTurnIdentity(),
            live = live.toOverlayTurnIdentity(),
        )
        if (gate.stale) {
            overlayWindow?.setTranslationRetryBlocked(
                true,
                getString(R.string.bil_translation_retry_stale_paused),
            )
        } else {
            val block = translationRetryBlock(rendered)
            overlayWindow?.setTranslationRetryBlocked(block.first, block.second)
        }
    }

    private fun renderHistoryTurn(state: InterviewState, index: Int) {
        val turn = state.history.getOrNull(index) ?: return
        overlayWindow?.updateContent(
            question = turn.question,
            answer = turn.answer,
            generating = false,
            status = "",
            offlinePreview = false,
            questionTranslation = turn.questionTranslation,
        )
    }

    private fun showPreviousHistoryTurn() {
        val state = latestState ?: interviewSession.state.value
        val lastTurn = state.history.lastOrNull()
        val matchesLast = lastTurn != null && !state.generating &&
            state.activeQuestion == lastTurn.question && state.answer == lastTurn.answer
        val nextCursor = OverlayCustomization.stepHistoryPrevious(historyCursor, state.history.size, matchesLast)
            ?: return
        historyCursor = nextCursor
        overlayWindow?.updateHistoryNavigation(historyCursor, state.history.size)
        renderHistoryTurn(state, nextCursor)
    }

    private fun showNextHistoryTurn() {
        val state = latestState ?: interviewSession.state.value
        historyCursor = OverlayCustomization.stepHistoryNext(historyCursor, state.history.size)
        overlayWindow?.updateHistoryNavigation(historyCursor, state.history.size)
        val cursor = historyCursor
        if (cursor != null) {
            renderHistoryTurn(state, cursor)
        } else {
            updateContent(state)
        }
    }

    private fun showLiveTurn() {
        if (historyCursor == null) return
        historyCursor = null
        val state = latestState ?: interviewSession.state.value
        updateContent(state)
    }

    private fun refreshLocale() {
        val window = overlayWindow ?: return
        val state = if (answerUpdatesPaused) renderedState ?: interviewSession.state.value
            else interviewSession.state.value
        runCatching {
            val liveForGate = interviewSession.state.value
            val gate = OverlayPauseRetryPolicy.evaluate(
                paused = answerUpdatesPaused,
                rendered = state.toOverlayTurnIdentity(),
                live = liveForGate.toOverlayTurnIdentity(),
            )
            val retryBlock = if (!gate.allowed) {
                true to getString(R.string.bil_translation_retry_stale_paused)
            } else {
                translationRetryBlock(state)
            }
            val activeHistoryTurn = historyCursor?.let { state.history.getOrNull(it) }
            if (activeHistoryTurn != null) {
                window.refreshLocale(
                    newContext = AppLocale.wrap(applicationContext),
                    question = activeHistoryTurn.question,
                    answer = activeHistoryTurn.answer,
                    generating = false,
                    status = "",
                    offlinePreview = false,
                    questionTranslation = activeHistoryTurn.questionTranslation,
                    retryDisabled = retryBlock.first,
                    retryBlockedMessage = retryBlock.second,
                )
            } else {
                window.refreshLocale(
                    newContext = AppLocale.wrap(applicationContext),
                    question = state.activeQuestion,
                    answer = state.answer,
                    generating = state.generating,
                    status = state.answerStatus,
                    offlinePreview = state.showingOfflinePreview,
                    questionTranslation = state.activeQuestionTranslation,
                    answerChinese = state.answerChinese,
                    translationStatus = state.answerTranslationStatus,
                    questionTranslationStatus = state.activeQuestionTranslationStatus,
                    answerTranslationError = state.answerTranslationError,
                    effectiveLanguage = state.activeAnswerEffectiveLanguage,
                    oralStatus = state.oralStatus,
                    rawQuestion = state.activeQuestionRaw,
                    questionId = state.activeQuestionId,
                    oralHistory = state.oralHistory,
                    answerShort = state.answerShort,
                    answerShortChinese = state.answerShortChinese,
                    showFullAnswer = state.showFullAnswer,
                    transcriptLine = state.latestTranscriptLine,
                    transcriptFinal = state.latestTranscriptFinal,
                    localMicConsent = state.localMicTriggerConsent,
                    localMicActive = state.localMicTriggerActive,
                    localMicStatus = state.localMicTriggerStatus,
                    revision = state.activeQuestionRevision,
                    retryDisabled = retryBlock.first,
                    retryBlockedMessage = retryBlock.second,
                )
            }
            window.updateHistoryNavigation(historyCursor, state.history.size)
            startForeground(OVERLAY_NOTIFICATION_ID, overlayNotification())
        }.onFailure {
            stopOverlay(getString(R.string.overlay_error_show_failed))
        }
    }

    private fun hideOverlay() {
        stopOverlay()
    }

    private fun stopOverlay(error: String? = null) {
        if (runCatching { overlayWindow?.hide() }.isFailure) {
            overlayState.value = overlayState.value.copy(error = getString(R.string.overlay_error_hide_failed))
            return
        }
        overlayWindow = null
        answerUpdatesPaused = false
        hasPendingAnswer = false
        latestState = null
        renderedState = null
        renderedContentKey = null
        historyCursor = null
        overlayState.value = OverlayState(error = error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun toggleAnswerUpdates() {
        answerUpdatesPaused = !answerUpdatesPaused
        if (!answerUpdatesPaused) {
            hasPendingAnswer = false
            latestState?.let(::updateContent)
        } else {
            publishOverlayState()
        }
    }

    private fun stopAnswerGeneration() {
        interviewSession.stopAnswerGeneration()
    }

    private fun triggerImmediateAnswer() {
        interviewSession.triggerImmediateAnswer()
    }

    private fun toggleLocalMic() {
        interviewSession.setLocalMicTriggerEnabled(!interviewSession.state.value.localMicTriggerConsent)
    }

    private fun toggleFullAnswer() {
        interviewSession.toggleFullAnswer()
    }

    private fun retryTranslation() {
        val live = interviewSession.state.value
        val rendered = if (answerUpdatesPaused) renderedState else live
        val gate = OverlayPauseRetryPolicy.evaluate(
            paused = answerUpdatesPaused,
            rendered = rendered?.toOverlayTurnIdentity(),
            live = live.toOverlayTurnIdentity(),
        )
        if (!gate.allowed) {
            // Paused panel is showing turn A while live state is B: never request B from A's entry.
            overlayWindow?.setTranslationRetryBlocked(
                true,
                getString(R.string.bil_translation_retry_stale_paused),
            )
            return
        }
        interviewSession.retryTranslation()
        if (answerUpdatesPaused) {
            val after = interviewSession.state.value
            val gateAfter = OverlayPauseRetryPolicy.evaluate(
                paused = true,
                rendered = rendered?.toOverlayTurnIdentity(),
                live = after.toOverlayTurnIdentity(),
            )
            if (gateAfter.stale) {
                overlayWindow?.setTranslationRetryBlocked(
                    true,
                    getString(R.string.bil_translation_retry_stale_paused),
                )
            } else {
                val block = translationRetryBlock(after)
                overlayWindow?.setTranslationRetryBlocked(block.first, block.second)
            }
        }
    }

    private fun publishOverlayState() {
        overlayWindow?.setAnswerUpdatesPaused(answerUpdatesPaused, hasPendingAnswer)
        overlayState.value = overlayState.value.copy(
            answerUpdatesPaused = answerUpdatesPaused,
            hasPendingAnswer = hasPendingAnswer,
        )
    }

    // F-03: minimal foreground notification so the overlay service survives backgrounding
    private fun overlayNotification(): Notification {
        val localized = AppLocale.wrap(applicationContext)
        val channel = NotificationChannel(OVERLAY_CHANNEL, localized.getString(R.string.overlay_channel_name), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), pendingFlags
        )
        return Notification.Builder(this, OVERLAY_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(localized.getString(R.string.overlay_notif_title))
            .setContentText(localized.getString(R.string.overlay_notif_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        // F-01: never call remove() here — the close-button path may have already removed
        // the view via stopOverlay()'s handler task. hide() is idempotent and cannot
        // double-remove or re-enter onCloseCallback.
        runCatching { overlayWindow?.hide() }
        overlayWindow = null
        answerUpdatesPaused = false
        hasPendingAnswer = false
        latestState = null
        renderedState = null
        renderedContentKey = null
        historyCursor = null
        overlayState.value = overlayState.value.copy(
            enabled = false,
            answerUpdatesPaused = false,
            hasPendingAnswer = false,
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHOW = "show_overlay"
        const val ACTION_HIDE = "hide_overlay"
        const val ACTION_STOP = "stop_overlay"
        const val ACTION_UPDATE = "update_overlay"
        const val ACTION_STOP_GENERATION = "stop_generation"
        const val ACTION_IMMEDIATE_ANSWER = "immediate_answer"
        const val ACTION_TOGGLE_LOCAL_MIC = "toggle_local_mic"
        const val ACTION_REFRESH_LOCALE = "refresh_overlay_locale"

        private const val OVERLAY_CHANNEL = "interview_overlay"
        private const val OVERLAY_NOTIFICATION_ID = 102

        private val overlayState = MutableStateFlow(OverlayState())
        val state = overlayState.asStateFlow()
    }
}
