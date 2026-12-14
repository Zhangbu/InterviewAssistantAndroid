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
        when (intent?.action) {
            ACTION_SHOW -> showOverlay()
            ACTION_HIDE -> hideOverlay()
            ACTION_STOP -> stopOverlay()
            ACTION_UPDATE -> updateContent(interviewSession.state.value.copy(
                activeQuestion = intent.getStringExtra("question").orEmpty(),
                answer = intent.getStringExtra("answer").orEmpty(),
                generating = intent.getBooleanExtra("generating", false),
            ), intent.getStringExtra("status").orEmpty())
            ACTION_STOP_GENERATION -> interviewSession.stopAnswerGeneration()
            ACTION_REFRESH_LOCALE -> refreshLocale()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        runCatching {
            startForeground(OVERLAY_NOTIFICATION_ID, overlayNotification())
            val window = overlayWindow ?: OverlayWindowManager(this, ::refreshLocale).apply {
                onCloseCallback = { stopOverlay() }
                onPauseCallback = ::toggleAnswerUpdates
                onStopGenerationCallback = ::stopAnswerGeneration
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
        val key = contentKey(state.activeQuestion, state.activeQuestionTranslation, state.answer, state.generating, status, state.showingOfflinePreview)
        if (answerUpdatesPaused) {
            hasPendingAnswer = key != renderedContentKey
            publishOverlayState()
            return
        }
        renderedState = state
        renderedContentKey = key
        hasPendingAnswer = false
        overlayWindow?.updateContent(
            state.activeQuestion,
            state.answer,
            state.generating,
            status,
            state.showingOfflinePreview,
            state.activeQuestionTranslation,
        )
        publishOverlayState()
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
            val activeHistoryTurn = historyCursor?.let { state.history.getOrNull(it) }
            if (activeHistoryTurn != null) {
                window.refreshLocale(
                    AppLocale.wrap(applicationContext), activeHistoryTurn.question, activeHistoryTurn.answer,
                    false, "", false, activeHistoryTurn.questionTranslation,
                )
            } else {
                window.refreshLocale(
                    AppLocale.wrap(applicationContext), state.activeQuestion, state.answer, state.generating,
                    state.answerStatus, state.showingOfflinePreview, state.activeQuestionTranslation,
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

    private fun contentKey(
        question: String,
        questionTranslation: String,
        answer: String,
        generating: Boolean,
        status: String,
        offlinePreview: Boolean,
    ) = listOf(question, questionTranslation, answer, generating, status, offlinePreview).joinToString("\u0000")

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
        const val ACTION_REFRESH_LOCALE = "refresh_overlay_locale"

        private const val OVERLAY_CHANNEL = "interview_overlay"
        private const val OVERLAY_NOTIFICATION_ID = 102

        private val overlayState = MutableStateFlow(OverlayState())
        val state = overlayState.asStateFlow()
    }
}
