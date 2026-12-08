package com.interviewassistant.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import io.github.muntashirakon.adb.AdbConnection.ConnectStage
import io.github.muntashirakon.adb.AdbAuthenticationFailedException
import io.github.muntashirakon.adb.AdbPairingRequiredException
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.UUID
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal object EmbeddedAdbControls {
    val message = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    val pairingDeadline = MutableStateFlow(0L)
    val needsAttention = MutableStateFlow(false)
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var operation: Future<*>? = null
    private var releaseReceiver: (() -> Unit)? = null
    private val generations = AdbOperation()
    private var pairing: PairingRequest? = null
    private data class PairingRequest(val token: String, val port: Int?, val reply: PendingIntent, val expiresAt: Long)
    const val CHANNEL = "embedded_adb_pairing"
    private const val PAIRING_WINDOW_MS = 300_000L
    private const val NOTIFICATION = 342
    const val CODE = "wireless_pair_code"

    fun notificationsAvailable(context: Context): Boolean {
        val localized = AppLocale.wrap(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, localized.getString(R.string.adb_channel_name), NotificationManager.IMPORTANCE_HIGH))
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // Checked by notificationsAvailable after requesting permission.
    fun showPairing(context: Context, port: Int?): Boolean {
        val localized = AppLocale.wrap(context)
        if (!notificationsAvailable(context)) {
            message.value = localized.getString(R.string.adb_notifications_disabled)
            needsAttention.value = true
            return false
        }
        cancel(context)
        val token = UUID.randomUUID().toString()
        val reply = PendingIntent.getBroadcast(context, 0,
            Intent(context, EmbeddedAdbPairingReceiver::class.java).setAction(token),
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val expiresAt = SystemClock.elapsedRealtime() + PAIRING_WINDOW_MS
        pairing = PairingRequest(token, port, reply, expiresAt)
        pairingDeadline.value = expiresAt
        val notifications = context.getSystemService(NotificationManager::class.java)
        val action = Notification.Action.Builder(null, localized.getString(R.string.adb_action_enter_code), reply)
            .addRemoteInput(RemoteInput.Builder(CODE).setLabel(localized.getString(R.string.adb_remote_input_label)).build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(true)
        notifications.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(localized.getString(R.string.adb_notif_title))
            .setContentText(localized.getString(R.string.adb_notif_text))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle(localized.getString(R.string.app_name))
                .setContentText(localized.getString(R.string.adb_notif_public_text))
                .build())
            .setTimeoutAfter(PAIRING_WINDOW_MS)
            .addAction(action.build()).build())
        busy.value = true
        message.value = localized.getString(R.string.adb_waiting_for_code)
        main.postDelayed({
            if (pairing?.token == token) {
                cancel(context)
                message.value = localized.getString(R.string.adb_pairing_expired)
                needsAttention.value = true
            }
        }, PAIRING_WINDOW_MS)
        return true
    }

    fun submitPairing(context: Context, token: String?, reply: String?, finishReceiver: () -> Unit) {
        val localized = AppLocale.wrap(context)
        val request = pairing
        if (request == null || token != request.token) return finishReceiver()
        if (SystemClock.elapsedRealtime() >= request.expiresAt) {
            cancel(context)
            message.value = localized.getString(R.string.adb_pairing_expired_new_code)
            needsAttention.value = true
            return finishReceiver()
        }
        clearPairing(context)
        val input = reply?.trim()?.split(Regex(" +"), limit = 3).orEmpty()
        val code = input.lastOrNull()
        val overridePort = input.firstOrNull()?.takeIf { input.size == 2 && PairingInput.isValidPort(it) }?.toInt()
        if (code == null || !PairingInput.isValidCode(code) || (input.size != 1 && overridePort == null)) {
            busy.value = false
            message.value = localized.getString(R.string.adb_invalid_code)
            needsAttention.value = true
            return finishReceiver()
        }
        val missingPort = localized.getString(R.string.adb_missing_pairing_port)
        launch(context, localized.getString(R.string.adb_pairing_in_progress), localized.getString(R.string.adb_pairing_failed),
            receiver = finishReceiver, whenSuccessful = { receiver ->
                connect(context, "", pairedNow = true, receiver = receiver)
            }) { adb, call ->
            val port = overridePort ?: request.port ?: adb.discoverPairingPort()
                ?: return@launch missingPort
            check(adb.pair(call, port, code))
            ""
        }
    }

    fun connect(context: Context, portInput: String, complete: (Boolean) -> Unit = {},
                pairedNow: Boolean = false, receiver: (() -> Unit)? = null) {
        val localized = AppLocale.wrap(context)
        val port = try {
            PairingInput.parseOptionalPort(portInput)
        } catch (_: IllegalArgumentException) {
            message.value = localized.getString(R.string.blocker_embedded_adb_invalid_port)
            needsAttention.value = true
            complete(false)
            receiver?.invoke()
            return
        }
        val status = localized.getString(if (pairedNow) R.string.adb_paired_connecting else R.string.adb_connecting)
        launch(context, status, localized.getString(R.string.adb_connect_failed), complete,
            diagnoseConnect = true, receiver = receiver) { adb, call ->
            adb.connect(call, port)
            ""
        }
    }

    fun disconnect(context: Context, forget: Boolean = false) {
        val localized = AppLocale.wrap(context)
        cancel(context)
        val adb = EmbeddedAdbRuntime.session(context)
        val connection = adb.detachConnection()
        if (connection != null) worker.execute { runCatching { connection.close() } }
        if (forget) launch(context, localized.getString(R.string.adb_forgetting_identity), localized.getString(R.string.adb_forget_failed)) { _, _ ->
            adb.forgetIdentity()
            localized.getString(R.string.adb_identity_forgotten)
        } else {
            message.value = localized.getString(R.string.adb_disconnected)
        }
    }

    fun cancel(context: Context) {
        generations.cancel()
        EmbeddedAdbRuntime.session(context).cancelPendingOperations()
        operation?.cancel(true)
        operation = null
        releaseReceiver?.invoke()
        releaseReceiver = null
        clearPairing(context)
        busy.value = false
        needsAttention.value = false
    }

    private fun clearPairing(context: Context) {
        pairing?.reply?.cancel()
        pairing = null
        pairingDeadline.value = 0
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
    }

    private fun launch(
        context: Context, status: String, failure: String, complete: (Boolean) -> Unit = {},
        diagnoseConnect: Boolean = false,
        receiver: (() -> Unit)? = null,
        whenSuccessful: (((() -> Unit)?) -> Unit)? = null,
        block: (EmbeddedAdbSession, CancellableAdbCall) -> String,
    ) {
        val localized = AppLocale.wrap(context)
        cancel(context)
        val token = generations.begin()
        val adb = EmbeddedAdbRuntime.session(context)
        val call = adb.beginCall()
        releaseReceiver = receiver
        fun reportFailure(text: String, error: Throwable): String {
            if (!diagnoseConnect) return text
            val wirelessDisabled = runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", -1) == 0
            }.getOrDefault(false)
            if (wirelessDisabled) return localized.getString(R.string.adb_wireless_disabled)
            val stage = call.connectStage
            val diagnostic = connectDiagnostic(stage, error)
            val guidance = connectFailureGuidance(stage, error).ifBlank { text }
            return "$guidance ($diagnostic)"
        }
        busy.value = true
        message.value = status
        operation = worker.submit {
            val result = try {
                block(adb, call)
            } catch (error: AdbPairingRequiredException) {
                reportFailure(localized.getString(R.string.adb_identity_rejected), error)
            } catch (error: AdbAuthenticationFailedException) {
                reportFailure(localized.getString(R.string.adb_identity_auth_failed), error)
            } catch (error: Exception) {
                reportFailure(failure, error)
            } catch (error: LinkageError) {
                reportFailure(localized.getString(R.string.adb_native_init_failed), error)
            }
            main.post {
                if (generations.finish(token)) {
                    operation = null
                    val finishReceiver = releaseReceiver.also { releaseReceiver = null }
                    if (!adb.finishCall(call)) {
                        busy.value = false
                        finishReceiver?.invoke()
                        return@post
                    }
                    if (result.isEmpty() && whenSuccessful != null) {
                        whenSuccessful(finishReceiver)
                        return@post
                    }
                    val isConnected = adb.isConnected()
                    message.value = if (diagnoseConnect && result.isEmpty() && !isConnected) localized.getString(R.string.adb_connection_lost) else result
                    needsAttention.value = message.value.isNotEmpty() && !isConnected
                    busy.value = false
                    finishReceiver?.invoke()
                    complete(isConnected)
                }
            }
        }
        main.postDelayed({
            if (generations.finish(token)) {
                cancel(context)
                message.value = reportFailure(localized.getString(R.string.adb_operation_timeout), SocketTimeoutException())
                needsAttention.value = true
                complete(false)
            }
        }, if (diagnoseConnect) 28_000 else 24_000)
    }
}

class EmbeddedAdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(EmbeddedAdbControls.CODE)?.toString()
        val pending = goAsync()
        EmbeddedAdbControls.submitPairing(context.applicationContext, intent.action, code, pending::finish)
    }
}
