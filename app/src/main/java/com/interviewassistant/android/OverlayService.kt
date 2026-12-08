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
)

class OverlayService : Service() {
    private var overlayWindow: OverlayWindowManager? = null
    private val scope = MainScope()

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
            ACTION_UPDATE -> overlayWindow?.updateContent(
                intent.getStringExtra("question").orEmpty(),
                intent.getStringExtra("answer").orEmpty(),
                intent.getBooleanExtra("generating", false),
                intent.getStringExtra("status").orEmpty(),
            )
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
                onPauseCallback = ::notifyPause
            }
            window.show()
            overlayWindow = window
            updateContent(interviewSession.state.value)
            overlayState.value = OverlayState(enabled = true)
        }.onFailure {
            stopOverlay(getString(R.string.overlay_error_show_failed))
        }
    }

    private fun updateContent(state: InterviewState) {
        overlayWindow?.updateContent(state.activeQuestion, state.answer, state.generating, state.answerStatus, state.showingOfflinePreview)
    }

    private fun refreshLocale() {
        val window = overlayWindow ?: return
        val state = interviewSession.state.value
        runCatching {
            window.refreshLocale(
                AppLocale.wrap(applicationContext), state.activeQuestion, state.answer, state.generating,
                state.answerStatus, state.showingOfflinePreview,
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
        overlayState.value = OverlayState(error = error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notifyPause() {
        val intent = captureIntent(PlaybackCaptureService.ACTION_PAUSE_TRANSCRIPTION)
            .putExtra(PlaybackCaptureService.EXTRA_PAUSE_REASON, "overlay_pause")
        startService(intent)
    }

    private fun captureIntent(action: String) = Intent(this, PlaybackCaptureService::class.java).setAction(action)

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
        overlayState.value = overlayState.value.copy(enabled = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHOW = "show_overlay"
        const val ACTION_HIDE = "hide_overlay"
        const val ACTION_STOP = "stop_overlay"
        const val ACTION_UPDATE = "update_overlay"
        const val ACTION_REFRESH_LOCALE = "refresh_overlay_locale"

        private const val OVERLAY_CHANNEL = "interview_overlay"
        private const val OVERLAY_NOTIFICATION_ID = 102

        private val overlayState = MutableStateFlow(OverlayState())
        val state = overlayState.asStateFlow()
    }
}
