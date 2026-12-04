package com.interviewassistant.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.widget.Toast
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST = 6724
        private const val PHONE_CAPTURE_TIMEOUT_MS = 52_000L
    }

    private val interview by viewModels<InterviewViewModel>()
    private val projects by viewModels<ProjectLibraryViewModel>()
    private var assistStartReply by mutableStateOf<ResultReceiver?>(null)
    private val assistStartup = AssistStartup()
    private var assistStartError by mutableStateOf("")
    private var phoneCapturePending by mutableStateOf(false)
    private var phoneCaptureToken: Long? = null
    private var pendingPhoneSource = "EMBEDDED_ADB"
    private var phoneSource by mutableStateOf("EMBEDDED_ADB")
    private var adbConnectPort by mutableStateOf("")
    private var pairingPort: Int? = null
    private var shizukuPermissionPending = false
    private val phoneCaptureTimeout = Handler(Looper.getMainLooper())
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        shizukuPermissionPending = false
        val message = if (result == PackageManager.PERMISSION_GRANTED) {
            "Shizuku shell 权限已授予。点击「开始辅助」重试。"
        } else {
            "Shizuku shell 权限未授予。请在 Shizuku 授权提示中允许后重试。"
        }
        assistStartError = message
        interview.notice(message)
    }
    private val projectPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(projects::importDocument)
    }
    private val resumePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(interview::importResume)
    }

    private val projectionResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val grant = result.data
        if (result.resultCode != Activity.RESULT_OK || grant == null) {
            interview.notice("未授予系统播放音频采集权限")
            return@registerForActivityResult
        }
        val intent = captureIntent(PlaybackCaptureService.ACTION_CAPTURE)
            .putExtra(PlaybackCaptureService.EXTRA_RESULT_CODE, result.resultCode)
            .putExtra(PlaybackCaptureService.EXTRA_RESULT, grant)
        runCatching { startForegroundService(intent) }
            .onFailure { interview.notice("无法启动前台采集，请保持应用可见后重试") }
    }

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestNotificationThenProjection()
        else interview.notice("Android 的播放音频采集需要录音权限")
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        requestProjection()
    }
    private val pairingNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showPairingNotification() else interview.notice("请允许通知，以便在系统配对弹窗打开时输入配对码。")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        phoneSource = getSharedPreferences("capture_backend", MODE_PRIVATE).getString("phone", "EMBEDDED_ADB")
            .takeIf { it == "BRIDGE" } ?: "EMBEDDED_ADB"
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        if (intent.getBooleanExtra("audio_bridge", false)) {
            startForegroundService(captureIntent(PlaybackCaptureService.ACTION_BRIDGE))
        }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme(
                primary = Color(0xFF8AB4FF), background = Color(0xFF000000), surface = Color(0xFF1C1C1E),
                surfaceVariant = Color(0xFF2C2C2E), onSurface = Color(0xFFF2F2F7), onSurfaceVariant = Color(0xFFBCBCC4),
            ) else lightColorScheme(
                primary = Color(0xFF0064D9), background = Color(0xFFF2F2F7), surface = Color.White,
                surfaceVariant = Color(0xFFE5E5EA), onSurface = Color(0xFF1C1C1E), onSurfaceVariant = Color(0xFF636366),
            )) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val session by interview.state.collectAsState()
                    val projectState by projects.state.collectAsState()
                    val capture by PlaybackCaptureService.state.collectAsState()
                    val transcript by TranscriptStore.state.collectAsState()
                    val overlayState by OverlayService.state.collectAsState()

                    // Update overlay when interview state changes
                    LaunchedEffect(session.activeQuestion, session.answer, session.generating, session.pipelineStage,
                        overlayState.enabled) {
                        if (overlayState.enabled) {
                            updateOverlay(session.activeQuestion, session.answer, session.generating,
                                session.pipelineStage.label)
                        }
                    }

                     LaunchedEffect(session.autoAssist, transcript.active, assistStartReply) {
                         if (!interview.state.value.autoAssist && transcript.active && !assistStartup.isPending) pauseTranscription()
                     }
                     LaunchedEffect(transcript.active) {
                         if (!transcript.active && interview.state.value.autoAssist && !assistStartup.isPending) {
                             interview.setAutoAssist(false)
                             interview.notice(transcript.status)
                         }
                     }
                     LaunchedEffect(capture.running, capture.frames, capture.source) {
                         val token = phoneCaptureToken
                         if (phoneCapturePending && token != null && capture.hasFramesFrom(pendingPhoneSource)) {
                             phoneCaptureTimeout.removeCallbacksAndMessages(null)
                             phoneCapturePending = false
                             phoneCaptureToken = null
                             if (assistStartup.finish(token)) {
                                 val notices = startTranscriptionAssist(pendingPhoneSource)
                                 if (notices.isNotEmpty()) {
                                     assistStartError = notices.joinToString("\n")
                                     interview.notice(assistStartError)
                                 }
                             }
                         } else if (phoneCapturePending && !EmbeddedAdbControls.busy.value &&
                             !capture.running && capture.source == pendingPhoneSource && capture.message != "尚未开始采集") {
                             failPhoneCaptureStart(token, capture.message)
                         }
                         if (!capture.running && interview.state.value.autoAssist && !assistStartup.isPending) {
                            interview.setAutoAssist(false)
                            pauseTranscription()
                        }
                    }
                    InterviewScreen(
                        session, capture, transcript, interview,
                        projects = projectState,
                        overlayEnabled = overlayState.enabled,
                        overlayError = overlayState.error,
                        importProject = { projectPicker.launch(arrayOf("application/pdf",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            "text/*", "application/octet-stream")) },
                        summarizeProject = { projects.summarizeDocument(it, interview.credentials(), session.language) },
                        removeProject = projects::removeDocument,
                        importResume = { resumePicker.launch(arrayOf("application/pdf",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                            "text/*", "application/octet-stream")) },
                        startCapture = ::requestCapture,
                         connectPhoneCapture = ::requestPhoneCapture,
                         phoneSource = phoneSource,
                         choosePhoneSource = ::choosePhoneSource,
                         embeddedControls = { EmbeddedAdbPanel(capture, session.autoAssist || phoneCapturePending) },
                        shizukuStatus = ::shizukuStatus,
                        openShizuku = ::openShizuku,
                        openShizukuGuide = ::openShizukuGuide,
                        requestShizukuPermission = ::requestShizukuPermission,
                         stopCapture = {
                              if (phoneCapturePending && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
                              assistStartup.cancel()
                              phoneCaptureTimeout.removeCallbacksAndMessages(null)
                              phoneCapturePending = false
                              phoneCaptureToken = null
                              assistStartReply = null
                            interview.setAutoAssist(false)
                            startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                        },
                          assistStarting = assistStartReply != null || phoneCapturePending,
                         assistStartError = assistStartError,
                        startAssist = ::startAssist,
                         pauseAssist = {
                              if (phoneCapturePending && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
                              assistStartup.cancel()
                              phoneCaptureTimeout.removeCallbacksAndMessages(null)
                              phoneCapturePending = false
                              phoneCaptureToken = null
                              assistStartReply = null
                            interview.setAutoAssist(false)
                            pauseTranscription()
                        },
                        changeLanguage = {
                            if (assistStartReply == null) {
                                interview.setLanguage(it)
                                if (session.autoAssist && transcript.active && it != session.language) {
                                    startService(transcriptionIntent(it, capture.source))
                                }
                            }
                        },
                        toggleOverlay = ::toggleOverlay,
                        showOverlay = { setOverlayVisible(true) },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        // A recreated/closed screen must not leave paid transcription running unseen.
        val wasStarting = assistStartup.isPending
        if (phoneCapturePending && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
        assistStartup.cancel()
        phoneCaptureTimeout.removeCallbacksAndMessages(null)
        phoneCapturePending = false
        phoneCaptureToken = null
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        assistStartReply = null
        interview.setAutoAssist(false)
        if (wasStarting || TranscriptStore.state.value.active) pauseTranscription()
        // Stop overlay when activity is destroyed
        if (OverlayService.state.value.enabled) {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
        }
        super.onDestroy()
    }

    private fun requestCapture() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestNotificationThenProjection()
        } else {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestNotificationThenProjection() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            projectionResult.launch(manager.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay()
            ))
        } else {
            projectionResult.launch(manager.createScreenCaptureIntent())
        }
    }

    private fun captureIntent(action: String) = Intent(this, PlaybackCaptureService::class.java).setAction(action)

    private fun pauseTranscription() {
        startService(captureIntent(PlaybackCaptureService.ACTION_PAUSE_TRANSCRIPTION))
    }

    private fun requestPhoneCapture() {
        if (phoneSource == "EMBEDDED_ADB") {
            embeddedSetupBlocker()?.let { interview.notice(it); return }
            if (PlaybackCaptureService.state.value.running || EmbeddedAdbControls.busy.value) return
            connectEmbedded { if (it) runCatching { launchPhoneCapture("EMBEDDED_ADB") }.onFailure {
                interview.notice("无法启动采集，请保持应用在前台。")
            } }
            return
        }
        when {
            !Shizuku.pingBinder() -> interview.notice(shizukuStatus())
            !hasShizukuPermission() -> interview.notice("请先点击「授予 Shizuku 权限」，再连接会议音频。")
            else -> runCatching {
                checkNotNull(startForegroundService(captureIntent(PlaybackCaptureService.ACTION_PHONE_BRIDGE)))
            }.onFailure { interview.notice("无法启动手机会议音频。请保持助手在前台后重试。") }
        }
    }

    private fun choosePhoneSource(source: String) {
        if (phoneSource == source) return
        phoneSource = source
        getSharedPreferences("capture_backend", MODE_PRIVATE).edit().putString("phone", source).apply()
        if (source == "BRIDGE") EmbeddedAdbControls.disconnect(applicationContext)
    }

    private fun embeddedSetupBlocker(): String? = when {
        Build.VERSION.SDK_INT < 30 -> "内置无线 ADB 需要 Android 11 或更高版本。请选择 Shizuku 备用。"
        !EmbeddedAdbRuntime.session(this).paired -> "请先在准备页完成内置无线 ADB 配对。"
        !adbConnectPort.isBlank() && !PairingInput.isValidPort(adbConnectPort.trim()) -> "请输入系统无线调试主页面的有效连接端口。"
        else -> null
    }

    private fun connectEmbedded(complete: (Boolean) -> Unit = {}) {
        val adb = EmbeddedAdbRuntime.session(this)
        if (adb.isConnected()) complete(true)
        else EmbeddedAdbControls.connect(applicationContext, adbConnectPort, complete)
    }

    private fun launchPhoneCapture(source: String) {
        val action = if (source == "EMBEDDED_ADB") PlaybackCaptureService.ACTION_EMBEDDED_ADB_BRIDGE
        else PlaybackCaptureService.ACTION_PHONE_BRIDGE
        checkNotNull(startForegroundService(captureIntent(action)))
    }

    private fun openWirelessSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
            .onFailure { interview.notice("请手动打开系统设置 → 开发者选项 → 无线调试。") }
    }

    private fun showPairingNotification() {
        val notifications = getSystemService(android.app.NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) {
            interview.notice("请在系统设置允许本应用发送配对通知。")
            return
        }
        EmbeddedAdbControls.showPairing(applicationContext, pairingPort)
        openWirelessSettings()
    }

    @Composable
    private fun EmbeddedAdbPanel(capture: CaptureState, locked: Boolean) {
        val message by EmbeddedAdbControls.message.collectAsState()
        val busy by EmbeddedAdbControls.busy.collectAsState()
        val adb = EmbeddedAdbRuntime.session(this)
        val connected by adb.connected.collectAsState()
        var manualPairPort by remember { mutableStateOf("") }
        if (Build.VERSION.SDK_INT < 30) {
            Text("需要 Android 11 或更高版本。请选择 Shizuku 备用。")
            return
        }
        Text(if (connected) "本机 TLS 已连接" else if (adb.paired) "有本地配对身份，尚未连接" else "尚未配对")
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = ::openWirelessSettings) { Text("打开系统开发者选项") }
        OutlinedTextField(manualPairPort, { manualPairPort = it }, Modifier.fillMaxWidth(),
            enabled = !busy && !locked, singleLine = true, label = { Text("配对端口（可选）") })
        OutlinedButton(enabled = !busy && !locked && !capture.running &&
            (manualPairPort.isEmpty() || PairingInput.isValidPort(manualPairPort)), onClick = {
            pairingPort = manualPairPort.toIntOrNull()
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                pairingNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else showPairingNotification()
        }) { Text("开始配对") }
        OutlinedTextField(adbConnectPort, { adbConnectPort = it }, Modifier.fillMaxWidth(),
            enabled = !busy && !locked, singleLine = true, label = { Text("连接端口（可选）") },
            isError = adbConnectPort.isNotBlank() && !PairingInput.isValidPort(adbConnectPort.trim()))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(enabled = !busy && !locked && !capture.running && embeddedSetupBlocker() == null,
                onClick = { EmbeddedAdbControls.connect(applicationContext, adbConnectPort) }) { Text("连接 / 重试") }
            TextButton(enabled = busy || connected || capture.source == "EMBEDDED_ADB" && capture.running, onClick = {
                if (capture.source == "EMBEDDED_ADB" && capture.running) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                if (phoneCapturePending) failPhoneCaptureStart(phoneCaptureToken, "已取消无线 ADB 启动。")
                EmbeddedAdbControls.disconnect(applicationContext)
            }) { Text(if (busy) "取消" else "断开") }
        }
        TextButton(enabled = !busy && !locked && !capture.running && adb.paired,
            onClick = { EmbeddedAdbControls.disconnect(applicationContext, forget = true) }) { Text("忘记本地身份") }
    }

    private fun hasShizukuPermission(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun shizukuStatus(): String {
        val installed = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        }.isSuccess
        return ShizukuCaptureReadiness.status(installed, Shizuku.pingBinder(), hasShizukuPermission())
    }

    private fun openShizuku() {
        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launch != null) startActivity(launch) else openShizukuGuide()
    }

    private fun openShizukuGuide() {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/guide/setup/"))) }
            .onFailure { interview.notice("请在浏览器打开 https://shizuku.rikka.app/guide/setup/") }
    }

    private fun requestShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            interview.notice(shizukuStatus())
            openShizuku()
            return
        }
        if (hasShizukuPermission()) {
            interview.notice("Shizuku shell 权限已授予。可以连接会议音频。")
            return
        }
        if (shizukuPermissionPending) return
        shizukuPermissionPending = true
        runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST) }
            .onFailure {
                shizukuPermissionPending = false
                interview.notice("无法请求 Shizuku 权限。请确认 Shizuku 正在运行，然后重试。")
            }
    }

    private fun failPhoneCaptureStart(token: Long?, message: String) {
        if (token == null || !assistStartup.finish(token)) return
        phoneCaptureTimeout.removeCallbacksAndMessages(null)
        phoneCapturePending = false
        phoneCaptureToken = null
        if (pendingPhoneSource == "EMBEDDED_ADB" && EmbeddedAdbControls.busy.value) {
            EmbeddedAdbControls.disconnect(applicationContext)
        }
        runCatching { startService(captureIntent(PlaybackCaptureService.ACTION_STOP)) }
        assistStartError = message
        interview.notice(message)
    }

    private fun transcriptionIntent(language: String, source: String) =
        captureIntent(PlaybackCaptureService.ACTION_TRANSCRIBE)
            .putExtra(PlaybackCaptureService.EXTRA_LANGUAGE, language)
            .putExtra(PlaybackCaptureService.EXTRA_SOURCE, source)

    private fun startAssist(source: String): List<String> {
        if (assistStartup.isPending || interview.state.value.autoAssist) return emptyList()
        val capture = PlaybackCaptureService.state.value
        if (source != "MEDIA" && !capture.hasFramesFrom(source)) {
            val blockers = interview.assistSetupNotices()
            if (blockers.isNotEmpty()) return blockers
            if (capture.running && capture.source != source) return listOf("请先停止正在使用的音频来源。")
            if (source == "BRIDGE" && (!Shizuku.pingBinder() || !hasShizukuPermission())) return listOf(shizukuStatus())
            if (source == "EMBEDDED_ADB") embeddedSetupBlocker()?.let { return listOf(it) }
            if (source == "EMBEDDED_ADB" && EmbeddedAdbControls.busy.value) return listOf("请等待或取消当前无线 ADB 操作。")

            val token = checkNotNull(assistStartup.begin())
            phoneCapturePending = true
            phoneCaptureToken = token
            pendingPhoneSource = source
            assistStartError = "正在手机上连接腾讯会议音频…"
            phoneCaptureTimeout.postDelayed(Runnable {
                failPhoneCaptureStart(token, "手机会议音频启动超时。请检查所选后端，然后重试。")
            }, PHONE_CAPTURE_TIMEOUT_MS)
            return try {
                if (source == "EMBEDDED_ADB") {
                    connectEmbedded { connected ->
                        if (phoneCaptureToken == token) {
                            if (!connected) failPhoneCaptureStart(token, EmbeddedAdbControls.message.value)
                            else runCatching { launchPhoneCapture(source) }.onFailure {
                                failPhoneCaptureStart(token, "无法启动采集，请保持应用在前台。")
                            }
                        }
                    }
                } else launchPhoneCapture(source)
                emptyList<String>()
            } catch (_: Exception) {
                failPhoneCaptureStart(token, "无法启动手机会议音频服务，请保持助手在前台后重试。")
                listOf(assistStartError)
            }
        }
        return startTranscriptionAssist(source)
    }

    private fun startTranscriptionAssist(source: String): List<String> {
        if (interview.state.value.autoAssist) return emptyList()
        val blockers = interview.assistSetupNotices() +
            listOfNotNull(PlaybackCaptureService.state.value.assistAudioBlocker(source))
        if (blockers.isNotEmpty()) {
            PlaybackCaptureService.recordAssistStart(source, blockers.first(), "blocked")
            return blockers
        }

        val token = checkNotNull(assistStartup.begin())
        assistStartError = ""
        val timeout = Runnable {
            if (assistStartup.finish(token)) {
                assistStartReply = null
                assistStartError = "启动转写超时，请检查网络和服务配置后重试"
                PlaybackCaptureService.recordAssistStart(source, "none", "timeout")
                interview.notice(assistStartError)
            }
        }
        Handler(Looper.getMainLooper()).postDelayed(timeout, 15_000)

        val reply = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (assistStartReply !== this || !assistStartup.finish(token)) return
                Handler(Looper.getMainLooper()).removeCallbacks(timeout)
                assistStartReply = null
                PlaybackCaptureService.recordAssistStart(source, "none", "ack:$resultCode")
                if (resultCode == 0) {
                    assistStartError = ""
                    interview.setAutoAssist(true)
                    if (!interview.state.value.autoAssist) {
                        pauseTranscription()
                        Toast.makeText(this@MainActivity, interview.state.value.notice, Toast.LENGTH_LONG).show()
                    }
                } else {
                    val notice = resultData?.getString(PlaybackCaptureService.EXTRA_ERROR)
                        ?: TranscriptStore.state.value.status
                    Toast.makeText(this@MainActivity, notice, Toast.LENGTH_LONG).show()
                    interview.notice(notice)
                    assistStartError = notice
                }
            }
        }
        assistStartReply = reply
        PlaybackCaptureService.recordAssistStart(source, "none", "requested")
        return runCatching {
            val intent = transcriptionIntent(interview.state.value.language, source)
                .putExtra(PlaybackCaptureService.EXTRA_START_REPLY, reply)
            checkNotNull(startService(intent))
            emptyList<String>()
        }.getOrElse {
            assistStartup.cancel()
            Handler(Looper.getMainLooper()).removeCallbacks(timeout)
            assistStartReply = null
            assistStartError = "无法启动转写服务，请保持应用可见后重试"
            listOf("无法启动转写服务，请保持应用可见后重试")
        }
    }

    private fun toggleOverlay() = setOverlayVisible(!OverlayService.state.value.enabled)

    private fun setOverlayVisible(visible: Boolean) {
        if (visible && !OverlayPermissionHelper.canDrawOverlays(this)) {
            runCatching { OverlayPermissionHelper.requestOverlayPermission(this) }
                .onSuccess { overlayNotice("请授予悬浮窗权限，返回后再点击开启") }
                .onFailure { overlayNotice("无法打开权限设置，请在系统设置中授予悬浮窗权限") }
            return
        }
        if (visible == OverlayService.state.value.enabled) return
        val action = if (visible) OverlayService.ACTION_SHOW else OverlayService.ACTION_STOP
        runCatching { checkNotNull(startService(Intent(this, OverlayService::class.java).setAction(action))) }
            .onFailure { overlayNotice("无法${if (visible) "开启" else "关闭"}悬浮窗，请重试") }
    }

    private fun overlayNotice(message: String) {
        interview.notice(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun updateOverlay(question: String, answer: String, generating: Boolean, status: String) {
        if (OverlayService.state.value.enabled) {
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_UPDATE
                putExtra("question", question)
                putExtra("answer", answer)
                putExtra("generating", generating)
                putExtra("status", status)
            }
            startService(intent)
        }
    }
}

@Composable
private fun InterviewScreen(
    session: InterviewState,
    capture: CaptureState,
    transcript: TranscriptState,
    interview: InterviewViewModel,
    projects: ProjectLibraryState,
    overlayEnabled: Boolean = false,
    overlayError: String? = null,
    importProject: () -> Unit,
    summarizeProject: (String) -> Unit,
    removeProject: (String) -> Unit,
    importResume: () -> Unit,
    startCapture: () -> Unit,
    connectPhoneCapture: () -> Unit,
    phoneSource: String,
    choosePhoneSource: (String) -> Unit,
    embeddedControls: @Composable () -> Unit,
    shizukuStatus: () -> String,
    openShizuku: () -> Unit,
    openShizukuGuide: () -> Unit,
    requestShizukuPermission: () -> Unit,
    stopCapture: () -> Unit,
    assistStarting: Boolean,
    assistStartError: String,
    startAssist: (String) -> List<String>,
    pauseAssist: () -> Unit,
    changeLanguage: (String) -> Unit,
    toggleOverlay: () -> Unit = {},
    showOverlay: () -> Unit = {},
) {
    var previewResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var removeResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var summaryResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    session.resumes.firstOrNull { it.id == summaryResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { summaryResumeId = null },
            title = { Text("AI 简历摘要") },
            text = { Text(document.aiSummary, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { summaryResumeId = null }) { Text("完成") } })
    }
    session.resumes.firstOrNull { it.id == previewResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { previewResumeId = null },
            title = { Text(document.name) },
            text = { Text(document.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { previewResumeId = null }) { Text("完成") } })
    }
    session.resumes.firstOrNull { it.id == removeResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { removeResumeId = null },
            title = { Text("移除 ${document.name}？") },
            confirmButton = { TextButton(onClick = {
                interview.removeResume(document.id)
                removeResumeId = null
            }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removeResumeId = null }) { Text("取消") } })
    }
    var showSettings by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf("准备") }
    var mediaSelected by rememberSaveable { mutableStateOf(false) }
    val audioSource = if (mediaSelected) "MEDIA" else phoneSource
    var startNotices by remember { mutableStateOf(emptyList<String>()) }
    var confirmClear by remember { mutableStateOf(false) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    if (showSettings) CredentialsDialog(interview) { showSettings = false }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("清空本场问答？") },
        text = { Text("清空转写和回答历史，保留简历、岗位 JD 与服务设置。") },
        confirmButton = { TextButton(onClick = {
            interview.setAutoAssist(false)
            interview.resetInterview()
            confirmClear = false
        }) { Text("清空问答") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("保留") } },
    )
    val audioStatus = capture.assistAudioStatus(audioSource)
    fun beginAssist() {
        startNotices = startAssist(audioSource)
        if (startNotices.isEmpty()) page = "实时"
    }
    if (startNotices.isNotEmpty()) AlertDialog(
        onDismissRequest = { startNotices = emptyList() },
        title = { Text("暂时无法开始辅助") },
        text = { Text(startNotices.joinToString("\n\n")) },
        confirmButton = { TextButton(onClick = {
            startNotices = emptyList()
            page = "准备"
        }) { Text("返回准备") } },
        dismissButton = { TextButton(onClick = {
            startNotices = emptyList()
            showSettings = true
        }) { Text("服务设置") } },
    )
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f).padding(top = 12.dp)) {
                Text("面试助手", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = { showSettings = true }) { Text("服务设置") }
        }
        SegmentedControl(listOf("准备", "实时", "历史"), page) { page = it }
        if (page == "准备") {
            Text(audioStatus, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { if (session.autoAssist) page = "实时" else beginAssist() },
                enabled = !assistStarting, modifier = Modifier.fillMaxWidth()) {
                Text(if (session.autoAssist) "查看实时辅助" else if (assistStarting) "正在启动辅助…" else "开始辅助")
            }
            if (assistStartError.isNotBlank()) Text(assistStartError, color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Column(Modifier.weight(1f).fillMaxWidth().align(Alignment.CenterHorizontally).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (page == "准备") {
                SectionCard("本场资料", "回答会结合你的经历和岗位要求。资料保存在本机。") {
                    OutlinedButton(onClick = importResume, enabled = !session.importingResume && !session.autoAssist,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (session.importingResume) "正在提取简历正文…" else "导入简历")
                    }
                    if (session.resumes.isEmpty()) Text("支持 PDF、DOCX、TXT 和 Markdown。")
                    session.resumes.forEach { document ->
                        Text(document.name, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { interview.selectResume(document.id) },
                                enabled = document.id != session.selectedResumeId && !session.autoAssist) {
                                Text(if (document.id == session.selectedResumeId) "本场使用" else "用于本场")
                            }
                            TextButton(onClick = { previewResumeId = document.id }) { Text("预览") }
                            TextButton(onClick = { removeResumeId = document.id },
                                enabled = !session.autoAssist && !session.importingResume) { Text("移除") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { interview.summarizeResume(document.id) },
                                enabled = session.resumeAiId == null && !session.autoAssist) {
                                Text(when {
                                    session.resumeAiId == document.id -> "整理中…"
                                    document.aiSummary.isBlank() -> "生成 AI 摘要"
                                    else -> "重新整理"
                                })
                            }
                            if (document.aiSummary.isNotBlank()) {
                                TextButton(onClick = { summaryResumeId = document.id }) { Text("查看摘要") }
                            }
                        }
                    }
                    if (session.resumeAiError.isNotBlank()) {
                        Text(session.resumeAiError, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(session.jd, interview::setJd, Modifier.fillMaxWidth(),
                        label = { Text("岗位 JD") }, minLines = 3, maxLines = 6)
                    TextButton(onClick = { interview.loadSample(); interview.setQuestion("") }) { Text("填入模拟资料") }
                }
                ProjectLibrarySection(projects, !session.autoAssist, importProject, summarizeProject, removeProject)
                SectionCard("回答语言", "同一场面试可随时切换，后续转写和回答使用所选语言。") {
                    LanguagePicker(session.language, changeLanguage, enabled = !assistStarting)
                }
                 SectionCard("腾讯会议手机收音", if (phoneSource == "BRIDGE") shizukuStatus() else "") {
                     SegmentedControl(listOf("内置无线 ADB", "Shizuku 备用"),
                         if (phoneSource == "BRIDGE") "Shizuku 备用" else "内置无线 ADB") {
                         if (!capture.running && !assistStarting) {
                             mediaSelected = false
                             choosePhoneSource(if (it == "Shizuku 备用") "BRIDGE" else "EMBEDDED_ADB")
                         }
                     }
                     if (phoneSource == "EMBEDDED_ADB") embeddedControls() else {
                    Text("在手机安装并启动 Shizuku 后，可由助手在手机启动音频采集。Android 11+ 可通过无线调试启动；手机重启后需重新启动 Shizuku。")
                    OutlinedButton(onClick = openShizuku, modifier = Modifier.fillMaxWidth()) {
                        Text("打开 Shizuku")
                    }
                    TextButton(onClick = openShizukuGuide) {
                        Text("查看官方安装与无线调试步骤")
                    }
                     OutlinedButton(onClick = requestShizukuPermission, modifier = Modifier.fillMaxWidth()) {
                         Text("授予 Shizuku shell 权限")
                     }
                     }
                     Button(onClick = { mediaSelected = false; connectPhoneCapture() }, enabled = !capture.running && !assistStarting && !session.autoAssist,
                         modifier = Modifier.fillMaxWidth()) {
                         Text("仅采集腾讯会议音频")
                     }
                     if (capture.running && capture.source == phoneSource) {
                         Text("PCM 帧：${capture.frames} · 峰值：${capture.peak}%", style = MaterialTheme.typography.bodySmall)
                         TextButton(onClick = stopCapture) { Text("停止收音") }
                     }
                    Text("会议音频只在本机经 shell 服务转发到助手。启动转写与自动回答仍需点击「开始辅助」，会使用已配置的在线服务。")
                }
                SectionCard("普通媒体收音", "适用于 Android 允许播放采集的媒体。腾讯会议通话使用手机会议收音。") {
                    Text(capture.message, style = MaterialTheme.typography.bodyMedium)
                     if (audioSource == "MEDIA") TextButton(onClick = { mediaSelected = false },
                        enabled = !session.autoAssist && !assistStarting) {
                        Text("切换到腾讯会议桥接")
                    }
                    if (!capture.running || (capture.source == "MEDIA" && audioSource != "MEDIA")) {
                        OutlinedButton(onClick = {
                             mediaSelected = true
                            if (!capture.running) startCapture()
                        }, enabled = !assistStarting && !session.autoAssist, modifier = Modifier.fillMaxWidth()) {
                            Text(if (capture.running) "使用当前普通媒体收音" else "采集普通媒体音频")
                        }
                    }
                    Text("普通媒体收音不会自动启动转写。", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { interview.preview(); page = "实时" }) { Text("离线预览回答 · 不调用 API") }
            } else if (page == "实时") {
                SectionCard(if (session.generating) "正在生成回答" else "建议回答", "") {
                    Text("状态：${session.pipelineStage.label}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (session.remoteQuestionStatus.isNotBlank()) Text(session.remoteQuestionStatus,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("本题：" + session.activeQuestion.ifBlank { transcript.finalized.lastOrNull() ?: "等待问题" },
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (session.generating) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(session.answer.ifBlank { "回答会显示在这里。你也可以手动输入问题，或使用离线预览。" },
                        style = MaterialTheme.typography.bodyLarge,
                        fontFamily = if (session.answer.contains("```")) FontFamily.Monospace else FontFamily.Default)
                    if (session.remoteQuestionSources.isNotEmpty()) {
                        Text("题库来源", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        session.remoteQuestionSources.forEach { source ->
                            Text("${source.title} · ${source.path}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (session.queuedQuestions > 0) Text("还有 ${session.queuedQuestions} 个问题等待回答", style = MaterialTheme.typography.bodySmall)
                    if (session.generating) TextButton(onClick = interview::cancel) { Text("停止当前回答") }
                }
                SectionCard("实时辅助", when {
                    session.autoAssist -> "聆听问题并自动生成回答"
                    assistStarting -> "正在启动转写…"
                    else -> audioStatus
                }) {
                    Text(capture.message, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { (capture.level / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                     Button(onClick = { if (session.autoAssist) pauseAssist() else beginAssist() },
                        enabled = !assistStarting,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (session.autoAssist) "暂停辅助" else if (assistStarting) "正在启动辅助…" else "开始辅助")
                     }
                     if (assistStartError.isNotBlank()) Text(assistStartError, color = MaterialTheme.colorScheme.error,
                         style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Text("开始辅助会启用在线转写和 DeepSeek 自动回答，按服务计费。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LanguagePicker(session.language, changeLanguage, enabled = !assistStarting)
                    if (capture.running) TextButton(onClick = stopCapture) { Text("结束收音与辅助") }
                }
                SectionCard("悬浮窗显示", "在其他应用（如腾讯会议）上方显示回答，支持拖动、收起和暂停。") {
                    OutlinedButton(onClick = toggleOverlay, modifier = Modifier.fillMaxWidth()) {
                        Text(if (overlayEnabled) "关闭悬浮窗" else "开启悬浮窗")
                    }
                    if (!overlayEnabled) {
                        Text("首次使用需授予悬浮窗权限。点击后按系统提示操作。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (overlayEnabled) {
                        Text("悬浮窗已开启，可切换到其他应用查看。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    if (overlayError != null) Text(overlayError, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    TextButton(onClick = { interview.preview(); showOverlay() }, enabled = !session.generating) {
                        Text("离线预览悬浮窗 · 不调用 API")
                    }
                }
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(if (showDetails) "收起转写与手动输入" else "展开转写与手动输入")
                }
                if (showDetails) {
                SectionCard("听到的问题", transcript.status) {
                    val latest = transcript.finalized.takeLast(3).joinToString("\n")
                    val corrected = interview.correctedFinalized(transcript).takeLast(3).joinToString("\n")
                    Text("原始转写", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(latest.ifBlank { "等待转写定稿…" }, style = MaterialTheme.typography.bodyMedium)
                    if (corrected.isNotBlank() && corrected != latest) {
                        Text("校正后 · 用于分类与回答", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary)
                        Text(corrected, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (transcript.partial.isNotBlank()) Text(transcript.partial,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(session.question, interview::setQuestion, Modifier.fillMaxWidth(),
                        label = { Text("手动补充问题") }, minLines = 2, maxLines = 5)
                    Button(onClick = { interview.submit(transcript) }, enabled = !session.generating,
                        modifier = Modifier.fillMaxWidth()) { Text("提交本题") }
                    OutlinedButton(onClick = { interview.submit(transcript, latestTranscript = true) },
                        enabled = !session.generating, modifier = Modifier.fillMaxWidth()) {
                        Text("按最新转写回答")
                    }
                    TextButton(onClick = interview::preview, enabled = !session.generating) { Text("离线预览 · 不调用 API") }
                }
                }
            } else {
                SectionCard("本场问答", "保留最近的问答，帮助衔接追问。") {
                    if (session.history.isEmpty()) Text("还没有问答记录。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    session.history.asReversed().forEachIndexed { index, turn ->
                        Text("${session.history.size - index}. ${turn.question}", fontWeight = FontWeight.SemiBold)
                        Text(turn.answer, style = MaterialTheme.typography.bodyLarge)
                    }
                    TextButton(onClick = { confirmClear = true }, enabled = !session.generating && !session.autoAssist) {
                        Text("清空本场问答", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (session.notice.isNotBlank()) Surface(
                color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            ) { Text(session.notice, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun ProjectLibrarySection(
    projects: ProjectLibraryState,
    editable: Boolean,
    importProject: () -> Unit,
    summarizeProject: (String) -> Unit,
    removeProject: (String) -> Unit,
) {
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    var showSummary by rememberSaveable { mutableStateOf(false) }
    var removeId by rememberSaveable { mutableStateOf<String?>(null) }
    projects.documents.firstOrNull { it.id == previewId }?.let { document ->
        AlertDialog(
            onDismissRequest = { previewId = null },
            title = { Text(if (showSummary) "项目 AI 摘要" else document.name) },
            text = {
                Text(if (showSummary) document.aiSummary else document.text,
                    Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { previewId = null }) { Text("完成") } },
        )
    }
    projects.documents.firstOrNull { it.id == removeId }?.let { document ->
        AlertDialog(
            onDismissRequest = { removeId = null },
            title = { Text("移除 ${document.name}？") },
            confirmButton = { TextButton(onClick = {
                removeProject(document.id)
                removeId = null
            }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removeId = null }) { Text("取消") } },
        )
    }
    SectionCard("项目资料", "回答项目问题时，助手会从这里查找相关资料。") {
        OutlinedButton(onClick = importProject, enabled = editable && !projects.busy,
            modifier = Modifier.fillMaxWidth()) { Text("导入项目资料") }
        if (projects.notice.isNotBlank()) Text(projects.notice, style = MaterialTheme.typography.bodySmall)
        projects.documents.forEach { document ->
            Text(document.name, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { showSummary = false; previewId = document.id }) { Text("预览") }
                TextButton(onClick = { removeId = document.id },
                    enabled = editable && !projects.busy) { Text("移除") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { summarizeProject(document.id) }, enabled = editable && !projects.busy) {
                    Text(if (document.aiSummary.isBlank()) "生成项目摘要" else "重新整理")
                }
                if (document.aiSummary.isNotBlank()) {
                    TextButton(onClick = { showSummary = true; previewId = document.id }) { Text("查看摘要") }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, subtitle: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun SegmentedControl(options: List<String>, selected: String, enabled: Boolean = true, select: (String) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            options.forEach { option ->
                Surface(
                    color = if (selected == option) MaterialTheme.colorScheme.surface else Color.Transparent,
                    shape = RoundedCornerShape(9.dp),
                    shadowElevation = if (selected == option) 1.dp else 0.dp,
                    modifier = Modifier.weight(1f).selectable(selected == option, enabled = enabled, role = Role.Tab,
                        onClick = { select(option) }),
                ) {
                    androidx.compose.foundation.layout.Box(Modifier.heightIn(min = 44.dp).padding(8.dp),
                        contentAlignment = Alignment.Center) {
                        Text(option, style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected == option) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguagePicker(language: String, change: (String) -> Unit, enabled: Boolean) {
    SegmentedControl(listOf("普通话", "English"), if (language == "zh-CN") "普通话" else "English", enabled) {
        change(if (it == "普通话") "zh-CN" else "en-US")
    }
}

@Composable
private fun CredentialsDialog(interview: InterviewViewModel, dismiss: () -> Unit) {
    var credentials by remember { mutableStateOf(interview.credentials()) }
    var error by remember { mutableStateOf(false) }
    val session by interview.state.collectAsState()
    val activeCustom = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("服务设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("文本回答、简历摘要和项目摘要会发送给当前选中的服务商，并可能包含简历、JD、问题、项目资料及相关上下文。请确认服务商的数据处理方式。自定义服务商只用于文本 AI；语音转写独立使用豆包或下方 DeepSeek ASR Key。")
                Text("文本 AI 服务商", style = MaterialTheme.typography.titleSmall)
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.RadioButton(selected = credentials.activeProviderId == DEEPSEEK_PROVIDER_ID,
                            onClick = { credentials = credentials.copy(activeProviderId = DEEPSEEK_PROVIDER_ID) })
                        Text("内置 DeepSeek", modifier = Modifier.clickable {
                            credentials = credentials.copy(activeProviderId = DEEPSEEK_PROVIDER_ID)
                        })
                    }
                    credentials.providers.forEach { profile ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.RadioButton(
                                selected = credentials.activeProviderId == CUSTOM_PROVIDER_ID && credentials.activeCustomProviderId == profile.id,
                                onClick = { credentials = credentials.copy(activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id) })
                            Text(profile.name, modifier = Modifier.clickable {
                                credentials = credentials.copy(activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = profile.id)
                            })
                        }
                    }
                }
                ConfigField("内置 DeepSeek Key（也可用于转写）", credentials.deepSeekKey, true) { credentials = credentials.copy(deepSeekKey = it) }
                ConfigField("内置 DeepSeek 模型名", credentials.model) { credentials = credentials.copy(model = it) }
                credentials.providers.forEach { profile ->
                    Text("自定义服务商", style = MaterialTheme.typography.titleSmall)
                    ConfigField("服务商名称", profile.name) { updated -> credentials = putProvider(credentials, profile.copy(name = updated)) }
                    ConfigField("HTTPS Base URL", profile.baseUrl) { updated -> credentials = putProvider(credentials, profile.copy(baseUrl = updated)) }
                    ConfigField("API Key", profile.apiKey, true) { updated -> credentials = putProvider(credentials, profile.copy(apiKey = updated)) }
                    ConfigField("模型列表（英文逗号分隔）", profile.models.joinToString(",")) { updated ->
                        val models = updated.split(',').map(String::trim).filter(String::isNotBlank).distinct()
                        val selected = profile.selectedModel.takeIf { it in models } ?: models.firstOrNull().orEmpty()
                        credentials = putProvider(credentials, profile.copy(models = models, selectedModel = selected))
                    }
                    if (profile.models.isNotEmpty()) {
                        profile.models.forEach { model ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.RadioButton(selected = profile.selectedModel == model,
                                    onClick = { credentials = putProvider(credentials, profile.copy(selectedModel = model)) })
                                Text(model)
                            }
                        }
                    }
                    TextButton(onClick = {
                        credentials = removeProvider(credentials, profile.id)
                    }) { Text("删除此服务商") }
                }
                OutlinedButton(onClick = {
                    val id = java.util.UUID.randomUUID().toString()
                    val profile = ProviderProfile(id, "新服务商", "https://api.example.com/v1", "", listOf("model-name"), "model-name")
                    credentials = putProvider(credentials, profile).copy(
                        activeProviderId = CUSTOM_PROVIDER_ID, activeCustomProviderId = id)
                }, modifier = Modifier.fillMaxWidth()) { Text("添加自定义服务商") }
                activeCustom?.let { Text("当前模型：${it.selectedModel}", style = MaterialTheme.typography.bodySmall) }
                ConfigField("豆包 App ID", credentials.doubaoAppId) { credentials = credentials.copy(doubaoAppId = it) }
                ConfigField("豆包 Token", credentials.doubaoToken, true) { credentials = credentials.copy(doubaoToken = it) }
                ConfigField("豆包资源 ID", credentials.doubaoResource) { credentials = credentials.copy(doubaoResource = it) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("远程面试题库")
                        Text("仅发送当前问题，不发送个人资料", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    androidx.compose.material3.Switch(checked = session.remoteQuestionEnabled,
                        enabled = RemoteQuestionLibrary.isConfigured,
                        onCheckedChange = interview::setRemoteQuestionEnabled)
                }
                Text(if (RemoteQuestionLibrary.isConfigured) RemoteQuestionLibrary.configuredBaseUrl
                    else "未配置远程题库；可在项目根目录创建 rag.properties 后重新构建。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = interview::checkRemoteQuestionConnection, modifier = Modifier.fillMaxWidth()) {
                    Text("检查题库连接")
                }
                if (session.remoteHealthStatus.isNotBlank()) Text(session.remoteHealthStatus,
                    style = MaterialTheme.typography.bodySmall)
                if (error) Text("无法保存：请检查 HTTPS 地址、名称、API Key 和模型列表", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(enabled = !session.generating && session.resumeAiId == null,
            onClick = { if (interview.saveCredentials(credentials)) dismiss() else error = true }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
private fun ConfigField(label: String, value: String, secret: Boolean = false, update: (String) -> Unit) {
    OutlinedTextField(
        value, update, label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    )
}
