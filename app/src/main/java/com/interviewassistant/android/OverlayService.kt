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
        OverlayService.ACTION_REFRESH_LOCALE -> { callbacks.refreshLocale(); true }
        else -> false
    }
}

class OverlayService : Service() {
    private var overlayWindow: OverlayWindowManager? = null
    private val scope = MainScope()
    private var answerUpdatesPaused = false
    private var hasPendingAnswer = false
    private var latestState: InterviewState? = null
    private var renderedState: InterviewState? = null
    private var renderedContentKey: String? = null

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
        val key = contentKey(
            state.activeQuestion,
            state.activeQuestionTranslation,
            state.answer,
            state.answerChinese,
            state.answerTranslationStatus.name,
            state.activeAnswerEffectiveLanguage,
            state.generating,
            status,
            state.showingOfflinePreview,
            state.activeQuestionId,
            state.activeQuestionRevision,
            state.oralStatus.name,
            state.activeQuestionRaw,
            state.activeQuestionNeedsDetail,
            state.answerShort,
            state.answerShortChinese,
            state.showFullAnswer,
        )
        if (answerUpdatesPaused) {
            hasPendingAnswer = key != renderedContentKey
            publishOverlayState()
            return
        }
        renderedState = state
        renderedContentKey = key
        hasPendingAnswer = false
        overlayWindow?.updateContent(
            question = state.activeQuestion,
            answer = state.answer,
            generating = state.generating,
            status = status,
            offlinePreview = state.showingOfflinePreview,
            questionTranslation = state.activeQuestionTranslation,
            answerChinese = state.answerChinese,
            translationStatus = state.answerTranslationStatus,
            effectiveLanguage = state.activeAnswerEffectiveLanguage,
            oralStatus = state.oralStatus,
            rawQuestion = state.activeQuestionRaw,
            questionId = state.activeQuestionId,
            oralHistory = state.oralHistory,
            answerShort = state.answerShort,
            answerShortChinese = state.answerShortChinese,
            showFullAnswer = state.showFullAnswer,
        )
        publishOverlayState()
    }

    private fun refreshLocale() {
        val window = overlayWindow ?: return
        val state = if (answerUpdatesPaused) renderedState ?: interviewSession.state.value
            else interviewSession.state.value
        runCatching {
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
                effectiveLanguage = state.activeAnswerEffectiveLanguage,
                oralStatus = state.oralStatus,
                rawQuestion = state.activeQuestionRaw,
                questionId = state.activeQuestionId,
                oralHistory = state.oralHistory,
                answerShort = state.answerShort,
                answerShortChinese = state.answerShortChinese,
                showFullAnswer = state.showFullAnswer,
            )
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

    private fun toggleFullAnswer() {
        interviewSession.toggleFullAnswer()
    }

    private fun contentKey(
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
    ) = listOf(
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
    ).joinToString("\u0000")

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
        const val ACTION_REFRESH_LOCALE = "refresh_overlay_locale"

        private const val OVERLAY_CHANNEL = "interview_overlay"
        private const val OVERLAY_NOTIFICATION_ID = 102

        private val overlayState = MutableStateFlow(OverlayState())
        val state = overlayState.asStateFlow()
    }
}
