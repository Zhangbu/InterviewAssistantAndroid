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
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "无线调试配对", NotificationManager.IMPORTANCE_HIGH))
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
    }

    @SuppressLint("MissingPermission") // Checked by notificationsAvailable after requesting permission.
    fun showPairing(context: Context, port: Int?): Boolean {
        if (!notificationsAvailable(context)) {
            message.value = "配对通知被关闭。请允许应用通知及「无线调试配对」类别后重试。"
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
        val action = Notification.Action.Builder(null, "输入配对码", reply)
            .addRemoteInput(RemoteInput.Builder(CODE).setLabel("六位码，或：端口 六位码").build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(true)
        notifications.notify(NOTIFICATION, Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("内置无线 ADB 配对")
            .setContentText("保持系统配对弹窗打开，从通知输入六位码")
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("面试助手")
                .setContentText("解锁后查看通知")
                .build())
            .setTimeoutAfter(PAIRING_WINDOW_MS)
            .addAction(action.build()).build())
        busy.value = true
        message.value = "等待配对码：在开发者选项 → 无线调试打开配对弹窗，再下拉通知栏输入。MIUI 上请先展开「不重要通知」。若仍找不到，请检查「无线调试配对」类别的通知权限；仍不可用可切换 Shizuku。"
        main.postDelayed({
            if (pairing?.token == token) {
                cancel(context)
                message.value = "配对通知已过期，请重新开始。"
                needsAttention.value = true
            }
        }, PAIRING_WINDOW_MS)
        return true
    }

    fun submitPairing(context: Context, token: String?, reply: String?, finishReceiver: () -> Unit) {
        val request = pairing
        if (request == null || token != request.token) return finishReceiver()
        if (SystemClock.elapsedRealtime() >= request.expiresAt) {
            cancel(context)
            message.value = "配对通知已过期，请重新开始并使用系统新显示的配对码。"
            needsAttention.value = true
            return finishReceiver()
        }
        clearPairing(context)
        val input = reply?.trim()?.split(Regex(" +"), limit = 3).orEmpty()
        val code = input.lastOrNull()
        val overridePort = input.firstOrNull()?.takeIf { input.size == 2 && PairingInput.isValidPort(it) }?.toInt()
        if (code == null || !PairingInput.isValidCode(code) || (input.size != 1 && overridePort == null)) {
            busy.value = false
            message.value = "配对码必须为六位数字，请重新开始。"
            needsAttention.value = true
            return finishReceiver()
        }
        val missingPort = "找不到本机配对端口。保持系统配对弹窗打开，或使用高级选项手动填写配对端口。"
        launch(context, "正在配对…", "配对失败：重新打开系统配对弹窗，使用当前六位码后重试。",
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
        val port = try {
            PairingInput.parseOptionalPort(portInput)
        } catch (_: IllegalArgumentException) {
            message.value = "请输入系统无线调试主页面的有效连接端口。"
            needsAttention.value = true
            complete(false)
            receiver?.invoke()
            return
        }
        val status = if (pairedNow) "配对成功，正在自动连接本机无线调试…" else "正在连接本机无线调试…"
        launch(context, status, "连接失败：确认无线调试已开启且仍连接 Wi-Fi，使用主页面连接端口。", complete,
            diagnoseConnect = true, receiver = receiver) { adb, call ->
            adb.connect(call, port)
            ""
        }
    }

    fun disconnect(context: Context, forget: Boolean = false) {
        cancel(context)
        val adb = EmbeddedAdbRuntime.session(context)
        val connection = adb.detachConnection()
        if (connection != null) worker.execute { runCatching { connection.close() } }
        if (forget) launch(context, "正在删除本地身份…", "无法删除本地身份，请重试。") { _, _ ->
            adb.forgetIdentity()
            "已忘记本地身份。也可在系统无线调试删除配对记录。"
        } else {
            message.value = "已断开无线 ADB。"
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
            if (wirelessDisabled) return "系统无线调试已关闭。请在开发者选项重新开启，再尝试连接。原有配对身份已保留。"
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
                reportFailure("系统未接受此身份。请重新配对。", error)
            } catch (error: AdbAuthenticationFailedException) {
                reportFailure("系统未接受此身份。请确认连接端口或重新配对。", error)
            } catch (error: Exception) {
                reportFailure(failure, error)
            } catch (error: LinkageError) {
                reportFailure("无线 ADB 原生组件初始化失败。请使用 Shizuku 备用。", error)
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
                    message.value = if (diagnoseConnect && result.isEmpty() && !isConnected) "无线 ADB 连接已断开。" else result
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
                message.value = reportFailure("无线 ADB 操作超时，请重试。", SocketTimeoutException())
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
