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
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.viewModels
import androidx.core.net.toUri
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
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
    private var showSetup by mutableStateOf(false)
    private var settingsRevision by mutableStateOf(0)
    private var localModeRevision by mutableStateOf(0)
    private val modelStore by lazy { OfflineAsrModelStore.get(this) }
    private val setupPreferences by lazy { getSharedPreferences("first_run_setup", MODE_PRIVATE) }
    private var shizukuPermissionPending = false
    private val phoneCaptureTimeout = Handler(Looper.getMainLooper())
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        shizukuPermissionPending = false
        settingsRevision++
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
    private val jdImagePicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { uris ->
        interview.prepareJdOcr(uris)
    }

    private fun discoverInstalledMeetingApps(): Set<MeetingPlatform> = MeetingPlatform.entries
        .filter { platform -> platform.packageName?.let { packageName ->
            runCatching {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }.isSuccess
        } ?: false }
        .toSet()

    private fun openMeetingLink(value: String, packageName: String? = null) {
        val meetingLink = MeetingLink.parse(value)
        if (meetingLink == null) {
            interview.notice("请输入有效的 HTTPS 会议链接。其他链接类型不会打开。")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, meetingLink.uri.toASCIIString().toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .apply { if (packageName != null) setPackage(packageName) }
        runCatching {
            startActivity(if (packageName == null) Intent.createChooser(intent, "选择会议应用或浏览器") else intent)
        }.onFailure {
            interview.notice("没有可打开此 HTTPS 链接的应用。请由你安装会议应用或浏览器后重试。")
        }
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
        settingsRevision++
        if (granted) showPairingNotification()
        else {
            EmbeddedAdbControls.message.value = "未授予通知权限。请在通知设置中允许后再开始配对。"
            EmbeddedAdbControls.needsAttention.value = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        phoneSource = getSharedPreferences("capture_backend", MODE_PRIVATE).getString("phone", "EMBEDDED_ADB")
            .takeIf { it == "BRIDGE" } ?: "EMBEDDED_ADB"
        showSetup = savedInstanceState?.getBoolean("show_first_run_setup") ?: (
            !setupPreferences.getBoolean("seen", false) && !PlaybackCaptureService.state.value.running &&
                (!isCaptureSetupReady() || !modelStore.state.value.installed)
            )
        modelStore.installBundled()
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
                    val meetingApps = remember { discoverInstalledMeetingApps() }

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
                     LaunchedEffect(capture.running, capture.frames, capture.source, capture.message) {
                         val currentCapture = PlaybackCaptureService.state.value
                         val token = phoneCaptureToken
                         if (phoneCapturePending && token != null &&
                             assistStartup.finishOnFirstPcm(token, currentCapture, pendingPhoneSource)) {
                             phoneCaptureTimeout.removeCallbacksAndMessages(null)
                             phoneCapturePending = false
                             phoneCaptureToken = null
                             val notices = startTranscriptionAssist(pendingPhoneSource)
                             if (notices.isNotEmpty()) {
                                 assistStartError = notices.joinToString("\n")
                                 interview.notice(assistStartError)
                             }
                         } else if (phoneCapturePending && !EmbeddedAdbControls.busy.value &&
                             !currentCapture.running && currentCapture.source == pendingPhoneSource &&
                             currentCapture.message != "尚未开始采集") {
                             failPhoneCaptureStart(token, currentCapture.message)
                         }
                         if (!currentCapture.running && interview.state.value.autoAssist && !assistStartup.isPending) {
                            interview.setAutoAssist(false)
                            pauseTranscription()
                        }
                    }
                     InterviewScreen(
                        session, capture, transcript, interview,
                        projects = projectState,
                        installedMeetingApps = meetingApps,
                        openMeetingLink = ::openMeetingLink,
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
                         importJdImages = {
                             jdImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                         },
                        startCapture = ::requestCapture,
                         connectPhoneCapture = ::requestPhoneCapture,
                         phoneSource = phoneSource,
                         choosePhoneSource = ::choosePhoneSource,
                         embeddedControls = { EmbeddedAdbPanel(capture, session.autoAssist || phoneCapturePending) },
                        openSetup = { showSetup = true },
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
                              assistStartError = ""
                            interview.setAutoAssist(false)
                            startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                        },
                          assistStarting = assistStartReply != null || phoneCapturePending,
                         assistStartError = assistStartError,
                        startAssist = ::startAssist,
                         pauseAssist = {
                              val wasConnectingCapture = phoneCapturePending
                              if (wasConnectingCapture && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
                              assistStartup.cancel()
                              phoneCaptureTimeout.removeCallbacksAndMessages(null)
                              phoneCapturePending = false
                              phoneCaptureToken = null
                              assistStartReply = null
                              assistStartError = ""
                            interview.setAutoAssist(false)
                            if (wasConnectingCapture) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                            else pauseTranscription()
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
                    if (showSetup) SetupDialog(capture, session.autoAssist || phoneCapturePending)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        settingsRevision++
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("show_first_run_setup", showSetup)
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

    override fun onStop() {
        interview.cancelJdOcr()
        super.onStop()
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
            embeddedSetupBlocker()?.let { showSetup = true; interview.notice(it); return }
            if (PlaybackCaptureService.state.value.running || EmbeddedAdbControls.busy.value) return
            connectEmbedded { connected ->
                if (connected) runCatching { launchPhoneCapture("EMBEDDED_ADB") }.onFailure {
                    interview.notice("无法启动采集，请保持应用在前台。")
                }
                else showSetup = true
            }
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
        !EmbeddedAdbRuntime.session(this).paired -> "请先完成内置无线 ADB 配对。"
        !adbConnectPort.isBlank() && !PairingInput.isValidPort(adbConnectPort.trim()) -> "请输入系统无线调试主页面的有效连接端口。"
        else -> null
    }

    private fun connectEmbedded(complete: (Boolean) -> Unit = {}) {
        // ADB transports are process-local and can die between the UI check and service startup.
        // Rebuild TLS on the user-initiated capture path; the paired identity remains persistent.
        EmbeddedAdbControls.connect(applicationContext, adbConnectPort, complete)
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
        if (EmbeddedAdbControls.showPairing(applicationContext, pairingPort)) openWirelessSettings()
    }

    private fun openPairingNotificationSettings() {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        val action = if (manager.areNotificationsEnabled()) Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
            else Settings.ACTION_APP_NOTIFICATION_SETTINGS
        runCatching { startActivity(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, EmbeddedAdbControls.CHANNEL)) }
            .onFailure { interview.notice("请打开系统应用通知设置，允许面试助手的无线调试配对通知。") }
    }

    private fun isCaptureSetupReady(): Boolean = if (phoneSource == "BRIDGE") {
        Shizuku.pingBinder() && hasShizukuPermission()
    } else Build.VERSION.SDK_INT >= 30 && EmbeddedAdbRuntime.session(this).paired

    @Composable
    private fun SetupDialog(capture: CaptureState, locked: Boolean) {
        val busy by EmbeddedAdbControls.busy.collectAsState()
        val message by EmbeddedAdbControls.message.collectAsState()
        val needsAttention by EmbeddedAdbControls.needsAttention.collectAsState()
        val connected by EmbeddedAdbRuntime.session(this).connected.collectAsState()
        val setupReady = remember(settingsRevision, busy, message, connected, phoneSource) { isCaptureSetupReady() }
        val localSelected = remember(localModeRevision) { interview.credentials().speechProviderId == LOCAL_ASR_ID }
        FirstRunSetupDialog(
            captureReady = setupReady && (phoneSource != "EMBEDDED_ADB" || !needsAttention),
            captureBusy = busy || (capture.running && capture.source == phoneSource && capture.frames == 0L),
            captureNeedsAttention = phoneSource == "EMBEDDED_ADB" && needsAttention,
            store = modelStore,
            localSelected = localSelected,
            selectLocal = { if (interview.selectLocalTranscription()) localModeRevision++ },
            captureControls = {
                if (phoneSource == "EMBEDDED_ADB") {
                    EmbeddedAdbPanel(capture, locked, inSetup = true)
                    if (!setupReady && !busy && !capture.running && !locked) {
                        TextButton(onClick = { choosePhoneSource("BRIDGE") }) { Text("使用 Shizuku 备用") }
                    }
                } else if (!setupReady) {
                    Text(shizukuStatus())
                    OutlinedButton(onClick = ::openShizuku, modifier = Modifier.fillMaxWidth()) { Text("打开 Shizuku") }
                    OutlinedButton(onClick = ::requestShizukuPermission, modifier = Modifier.fillMaxWidth()) { Text("授予 Shizuku 权限") }
                    if (Build.VERSION.SDK_INT >= 30) TextButton(onClick = { choosePhoneSource("EMBEDDED_ADB") }) {
                        Text("返回无线调试配对")
                    }
                }
                if (setupReady) {
                    if (capture.source == phoneSource && capture.running) {
                        Text(capture.assistAudioStatus(phoneSource), style = MaterialTheme.typography.bodySmall)
                        if (!locked) TextButton(onClick = { startService(captureIntent(PlaybackCaptureService.ACTION_STOP)) }) {
                            Text("停止采集检查")
                        }
                    } else if (!capture.running && !busy && !locked) {
                        OutlinedButton(onClick = ::requestPhoneCapture, modifier = Modifier.fillMaxWidth()) { Text("仅检查会议收音") }
                    }
                }
                Text("配对和连接只使用系统授权。收音检查只采集 PCM 音频，不启动转写或 AI 回答。",
                    style = MaterialTheme.typography.bodySmall)
            },
            close = {
                setupPreferences.edit().putBoolean("seen", true).apply()
                showSetup = false
            },
        )
    }

    @Composable
    private fun EmbeddedAdbPanel(capture: CaptureState, locked: Boolean, inSetup: Boolean = false) {
        val message by EmbeddedAdbControls.message.collectAsState()
        val busy by EmbeddedAdbControls.busy.collectAsState()
        val adb = EmbeddedAdbRuntime.session(this)
        val connected by adb.connected.collectAsState()
        val deadline by EmbeddedAdbControls.pairingDeadline.collectAsState()
        val seconds by produceState(0L, deadline) {
            while (deadline > 0) {
                value = ((deadline - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
                if (value == 0L) break
                delay(1000)
            }
        }
        val notificationsAvailable = remember(settingsRevision, busy) { EmbeddedAdbControls.notificationsAvailable(this) }
        val needsAttention by EmbeddedAdbControls.needsAttention.collectAsState()
        var manualPairPort by rememberSaveable { mutableStateOf("") }
        var advanced by rememberSaveable { mutableStateOf(false) }
        if (Build.VERSION.SDK_INT < 30) {
            Text("需要 Android 11 或更高版本。请选择 Shizuku 备用。")
            return
        }
        Text(if (connected) "本机 TLS 已连接" else if (adb.paired) "有本地配对身份，尚未连接" else "尚未配对")
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
        if (deadline > 0) Text("配对通知剩余 ${seconds / 60} 分 ${seconds % 60} 秒", style = MaterialTheme.typography.bodySmall)
        if ((!adb.paired || advanced || !inSetup || needsAttention) && !capture.running) {
            if (!adb.paired) Text("先开启系统无线调试。开始配对后，在系统里打开「使用配对码配对设备」，保持弹窗打开，从助手通知输入六位码。")
            OutlinedButton(onClick = ::openWirelessSettings, modifier = Modifier.fillMaxWidth()) { Text("打开系统开发者选项") }
            if (!notificationsAvailable || deadline > 0) {
                Text(if (notificationsAvailable) "找不到通知时，请展开已折叠的通知或检查配对类别。" else "配对需要应用通知及「无线调试配对」类别。")
                TextButton(onClick = ::openPairingNotificationSettings) { Text("打开配对通知设置") }
            }
            if (!adb.paired || advanced || !inSetup) {
                OutlinedButton(enabled = !busy && !locked &&
                    (manualPairPort.isEmpty() || PairingInput.isValidPort(manualPairPort)), onClick = {
                    pairingPort = manualPairPort.toIntOrNull()
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        pairingNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else showPairingNotification()
                }, modifier = Modifier.fillMaxWidth()) { Text(if (adb.paired) "重新配对" else "开始配对") }
            }
        }
        if (!capture.running && (!connected || !inSetup)) TextButton(onClick = { advanced = !advanced }) {
            Text(if (advanced) "收起高级选项" else "高级选项")
        }
        if (advanced && !capture.running) {
            OutlinedTextField(manualPairPort, { manualPairPort = it }, Modifier.fillMaxWidth(),
                enabled = !busy && !locked, singleLine = true, label = { Text("配对弹窗端口（备用）") })
            OutlinedTextField(adbConnectPort, { adbConnectPort = it }, Modifier.fillMaxWidth(),
                enabled = !busy && !locked, singleLine = true, label = { Text("无线调试主页面端口（备用）") },
                isError = adbConnectPort.isNotBlank() && !PairingInput.isValidPort(adbConnectPort.trim()))
        }
        if (!inSetup || (!connected && adb.paired && advanced)) {
            TextButton(enabled = !busy && !locked && !capture.running && embeddedSetupBlocker() == null,
                onClick = { EmbeddedAdbControls.connect(applicationContext, adbConnectPort) }) { Text("连接 / 重试") }
        }
        if (busy || connected || capture.source == "EMBEDDED_ADB" && capture.running) {
            TextButton(enabled = busy || connected || capture.source == "EMBEDDED_ADB" && capture.running, onClick = {
                if (capture.source == "EMBEDDED_ADB" && capture.running) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                if (phoneCapturePending) failPhoneCaptureStart(phoneCaptureToken, "已取消无线 ADB 启动。")
                EmbeddedAdbControls.disconnect(applicationContext)
            }) { Text(if (busy) "取消" else "断开") }
        }
        if (!inSetup && advanced) TextButton(enabled = !busy && !locked && !capture.running && adb.paired,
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

    private fun startAssist(source: String): List<String>? {
        if (assistStartup.isPending || interview.state.value.autoAssist) return emptyList()
        val capture = PlaybackCaptureService.state.value
        val missingModel = interview.credentials().speechProviderId == LOCAL_ASR_ID && !modelStore.state.value.installed
        val missingCapture = source != "MEDIA" && !capture.hasFramesFrom(source) && !isCaptureSetupReady()
        if (missingCapture || missingModel) {
            showSetup = true
            return null
        }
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
            assistStartError = "正在手机上连接会议收音服务…"
            phoneCaptureTimeout.postDelayed(Runnable {
                failPhoneCaptureStart(token, "手机会议音频启动超时。请检查所选后端，然后重试。")
            }, PHONE_CAPTURE_TIMEOUT_MS)
            if (capture.running) return emptyList()
            return try {
                if (source == "EMBEDDED_ADB") {
                    connectEmbedded { connected ->
                        if (phoneCaptureToken == token) {
                            if (!connected) {
                                failPhoneCaptureStart(token, EmbeddedAdbControls.message.value)
                                showSetup = true
                            }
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
                pauseTranscription()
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
                val capture = PlaybackCaptureService.state.value
                val transcript = TranscriptStore.state.value
                if (resultCode == 0 && capture.hasFramesFrom(source) && transcript.active) {
                    assistStartError = ""
                    interview.setAutoAssist(true)
                    if (!interview.state.value.autoAssist) {
                        pauseTranscription()
                        Toast.makeText(this@MainActivity, interview.state.value.notice, Toast.LENGTH_LONG).show()
                    }
                } else {
                    val notice = resultData?.getString(PlaybackCaptureService.EXTRA_ERROR)
                        ?: if (!capture.running && capture.source == source) capture.message
                        else capture.assistAudioBlocker(source) ?: transcript.status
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
private fun MeetingLinkSection(
    installedMeetingApps: Set<MeetingPlatform>,
    openMeetingLink: (String, String?) -> Unit,
) {
    var linkText by remember { mutableStateOf("") }
    val link = MeetingLink.parse(linkText)
    SectionCard("会议链接", "粘贴 HTTPS 链接后由你确认打开。链接不会自动访问、加入会议或发送给转写/问答服务。") {
        OutlinedTextField(
            value = linkText,
            onValueChange = { linkText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("HTTPS 会议链接") },
            singleLine = true,
            supportingText = {
                Text(when {
                    linkText.isBlank() -> "支持识别常见会议域名；链接中的内容只作为数据。"
                    link == null -> "链接无效。仅接受 HTTPS 主机地址，不接受其他 scheme。"
                    link.platform == MeetingPlatform.UNKNOWN -> "未识别平台（${link.host}）；可作为通用 HTTPS 链接打开。"
                    link.platform.packageName in installedMeetingApps.map { it.packageName } ->
                        "识别为${link.platform.label}；检测到常用客户端。是否能打开由系统链接路由决定。"
                    else -> "识别为${link.platform.label}；未检测到常用客户端，可安装后再试，或选择浏览器。"
                })
            },
        )
        if (link != null && link.platform != MeetingPlatform.UNKNOWN && link.platform.packageName != null) {
            OutlinedButton(
                onClick = { openMeetingLink(linkText.trim(), link.platform.packageName) },
                enabled = link.platform in installedMeetingApps,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("在${link.platform.label}中打开") }
        }
        Button(
            onClick = { openMeetingLink(linkText.trim(), null) },
            enabled = link != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("选择会议应用或浏览器") }
    }
}

@Composable
private fun InterviewScreen(
    session: InterviewState,
    capture: CaptureState,
    transcript: TranscriptState,
    interview: InterviewViewModel,
    projects: ProjectLibraryState,
    installedMeetingApps: Set<MeetingPlatform>,
    openMeetingLink: (String, String?) -> Unit,
    overlayEnabled: Boolean = false,
    overlayError: String? = null,
    importProject: () -> Unit,
    summarizeProject: (String) -> Unit,
    removeProject: (String) -> Unit,
    importResume: () -> Unit,
    importJdImages: () -> Unit,
    startCapture: () -> Unit,
    connectPhoneCapture: () -> Unit,
    phoneSource: String,
    choosePhoneSource: (String) -> Unit,
    embeddedControls: @Composable () -> Unit,
    openSetup: () -> Unit,
    shizukuStatus: () -> String,
    openShizuku: () -> Unit,
    openShizukuGuide: () -> Unit,
    requestShizukuPermission: () -> Unit,
    stopCapture: () -> Unit,
    assistStarting: Boolean,
    assistStartError: String,
    startAssist: (String) -> List<String>?,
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
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (document.aiSummary.startsWith("## Summary")) {
                        Text("这是已保存的旧版摘要。点击“重新整理”可提取没有链接的项目经历。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(resumeSummaryForDisplay(document.aiSummary))
                }
            },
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
    LaunchedEffect(page) {
        if (page != "准备") interview.cancelJdOcr()
    }
    var mediaSelected by rememberSaveable { mutableStateOf(false) }
    val audioSource = if (mediaSelected) "MEDIA" else phoneSource
    var startNotices by remember { mutableStateOf(emptyList<String>()) }
    var confirmClear by remember { mutableStateOf(false) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    when (val ocr = session.jdOcr) {
        JdOcrState.Hidden -> Unit
        is JdOcrState.Selection -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text("从截图识别岗位 JD") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("本机 OCR 会在设备上处理图片；AI 识图会直接发送截图，只有点击下方按钮后才发送给所选服务商。ML Kit 可能联系 Google 获取更新并发送性能使用指标。")
                    TextButton(onClick = importJdImages) { Text("重新选择截图") }
                    ocr.images.forEachIndexed { index, image ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("第 ${index + 1} 张 · ${image.label}", Modifier.weight(1f))
                            TextButton(onClick = { interview.moveJdOcrImage(index, -1) }, enabled = index > 0) {
                                Text("上移")
                            }
                            TextButton(onClick = { interview.moveJdOcrImage(index, 1) },
                                enabled = index < ocr.images.lastIndex) { Text("下移") }
                        }
                    }
                    if (ocr.error.isNotBlank()) Text(ocr.error, color = MaterialTheme.colorScheme.error)
                    val credentials = interview.credentials()
                    val aiVisionPrimary = jdImagePrimaryAction(credentials) == JdImagePrimaryAction.AI_VISION
                    val visionUnavailableReason = jdImageVisionUnavailableReason(credentials)
                    Text("当前文字模型：${selectedTextModelLabel(credentials) ?: "尚未选择"}",
                        style = MaterialTheme.typography.bodySmall)
                    if (!aiVisionPrimary) Text(when (visionUnavailableReason) {
                        JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> "当前服务商尚未配置 Key。可在服务设置配置视觉模型；应用不会自动切换服务或发送截图。"
                        JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> "当前所选模型尚未确认支持图片输入。可在服务设置为支持图片的所选模型开启视觉能力；应用不会自动切换服务或发送截图。"
                        JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> "当前服务协议不支持图片输入。可选择并配置支持图片的模型和协议；应用不会自动切换服务或发送截图。"
                        null -> ""
                    },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { showSettings = true }) { Text("服务设置 / 配置模型图片能力") }
                    Text("长截图会分段识别。你可以先编辑预览，再决定是否填入岗位 JD。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("只有点击“AI 识图并整理（发送截图）”才会上传所选截图，可能产生费用；仅选择截图不会联网。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                val credentials = interview.credentials()
                val aiVisionPrimary = jdImagePrimaryAction(credentials) == JdImagePrimaryAction.AI_VISION
                val visionUnavailableReason = jdImageVisionUnavailableReason(credentials)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End) {
                    if (aiVisionPrimary) {
                        Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImagesWithAi, enabled = ocr.images.isNotEmpty()) {
                            Text("AI 识图并整理（发送截图）")
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImages, enabled = ocr.images.isNotEmpty()) {
                            Text("改用本机 OCR")
                        }
                    } else {
                        Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImages, enabled = ocr.images.isNotEmpty()) {
                            Text("本机 OCR 识别")
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImagesWithAi, enabled = false) {
                            Text(when (visionUnavailableReason) {
                                JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> "AI 识图（先配置服务）"
                                JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> "AI 识图（先确认图片能力）"
                                JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> "AI 识图（协议不支持）"
                                null -> "AI 识图"
                            })
                        }
                    }
                    TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::cancelJdOcr) { Text("取消") }
                }
            },
        )
        is JdOcrState.Processing -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text("正在本机识别") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (ocr.totalSlices == 0 || ocr.completedSlices == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(
                        progress = { ocr.completedSlices.toFloat() / ocr.totalSlices },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        when {
                            ocr.totalSlices == 0 -> "正在读取图片…"
                            ocr.completedSlices == 0 -> "正在加载模型并识别第一段…"
                            else -> "正在识别第 ${ocr.completedSlices} / ${ocr.totalSlices} 段"
                        },
                    )
                    Text("当前步骤仅在本机运行 OCR，不会上传图片或文字。取消会停止后续识别，不会修改现有 JD。",
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = interview::cancelJdOcr) { Text("取消识别") } },
        )
        is JdOcrState.VisionProcessing -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text("AI 正在识图并整理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("所选服务：${ocr.providerLabel}")
                    if (ocr.totalSlices == 0 || ocr.completedSlices < ocr.totalSlices) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (ocr.totalSlices == 0) "正在读取并压缩截图…"
                            else "正在准备第 ${ocr.completedSlices} / ${ocr.totalSlices} 个图片分片…")
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (ocr.output.isBlank()) "截图已准备，正在发送给 AI 服务…" else "正在接收整理结果…")
                    }
                    if (ocr.output.isNotBlank()) Text(ocr.output.take(1_200), Modifier.heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState()))
                    Text("截图正在发送给所选服务，可能产生费用。取消不会修改现有 JD 或简历。",
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = interview::cancelJdOcr) { Text("取消") } },
        )
        is JdOcrState.Preview -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text("检查识别结果") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (ocr.visionResult) "AI 识图结果 · 来自 ${ocr.imageCount} 张图片 · 内容仅作为岗位要求"
                        else "本地 OCR · 来自 ${ocr.imageCount} 张图片 · 内容仅作为岗位要求")
                    if (ocr.aiError.isNotBlank()) Text(
                        if (isJdOutputLimitError(ocr.aiError)) "结果不完整，已保留返回的正文。请核对并编辑后，再决定是否填入 JD。"
                        else ocr.aiError, color = MaterialTheme.colorScheme.error)
                    if (!ocr.visionResult) OutlinedTextField(
                        value = ocr.draft, onValueChange = interview::updateJdOcrDraft,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 300.dp),
                        label = { Text("原始 OCR 草稿（可编辑）") }, minLines = 6, maxLines = 12,
                    )
                    if (!ocr.visionResult) {
                        Text("将识别文字发送给已配置AI，可能产生API费用",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        val selectedProvider = selectedTextProvider(interview.credentials())
                        Text("整理服务：${selectedProvider?.let { "${it.name} · ${it.model}" } ?: "尚未配置"}",
                            style = MaterialTheme.typography.bodySmall)
                        if (ocr.aiProcessing) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("正在整理；原始 OCR 草稿仍保留。")
                            TextButton(onClick = interview::cancelJdAiRequest) { Text("取消 AI 整理") }
                        }
                        TextButton(onClick = interview::organizeJdOcrWithAi,
                            enabled = ocr.draft.isNotBlank() && !ocr.aiProcessing) { Text("AI整理") }
                        if (ocr.aiError.contains("服务设置") || selectedProvider == null) {
                            TextButton(onClick = { showSettings = true }) { Text("打开服务设置") }
                        }
                    }
                    if (ocr.aiDraft != null) {
                        Text(if (ocr.visionResult) "AI 识图整理结果（可编辑）" else "AI 整理结果（可编辑）")
                        OutlinedTextField(value = ocr.aiDraft, onValueChange = interview::updateJdOcrAiDraft,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 280.dp),
                            label = { Text("独立 AI 结果预览") }, minLines = 5, maxLines = 12,
                            readOnly = ocr.aiProcessing)
                        Text("由 ${ocr.providerLabel} 生成 · 请核对是否与截图原文一致",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End) {
                    val sourceAvailable = !ocr.visionResult && ocr.draft.isNotBlank()
                    val aiAvailable = !ocr.aiDraft.isNullOrBlank()
                    val aiResultLabel = if (isJdOutputLimitError(ocr.aiError)) "不完整 AI 结果" else "AI 结果"
                    if (sourceAvailable && session.jd.isBlank()) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE) },
                            enabled = sourceAvailable) { Text("填入 OCR 草稿") }
                    } else if (sourceAvailable) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.APPEND) },
                            enabled = sourceAvailable) { Text("追加 OCR 草稿") }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE) },
                            enabled = sourceAvailable) { Text("用 OCR 草稿替换 JD") }
                    }
                    if (aiAvailable && session.jd.isBlank()) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE, useAiResult = true) }) {
                            Text("填入 $aiResultLabel")
                        }
                    } else if (aiAvailable) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.APPEND, useAiResult = true) }) {
                            Text("追加 $aiResultLabel")
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE, useAiResult = true) }) {
                            Text("用 $aiResultLabel 替换 JD")
                        }
                    }
                    TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::cancelJdOcr) { Text("取消") }
                }
            },
        )
    }
    if (showSettings) ProviderSettingsDialog(interview) { showSettings = false }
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
        startNotices = startAssist(audioSource) ?: return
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
                TextButton(onClick = openSetup) { Text("设置引导") }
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
                    OutlinedButton(onClick = importJdImages, enabled = !session.autoAssist &&
                        session.jdOcr is JdOcrState.Hidden, modifier = Modifier.fillMaxWidth()) {
                        Text("从截图识别")
                    }
                    TextButton(onClick = { interview.loadSample(); interview.setQuestion("") }) { Text("填入模拟资料") }
                }
                ProjectLibrarySection(projects, !session.autoAssist, importProject, summarizeProject, removeProject)
                SectionCard("回答语言", "同一场面试可随时切换，后续转写和回答使用所选语言。") {
                    LanguagePicker(session.language, changeLanguage, enabled = !assistStarting)
                }
                 SectionCard("会议收音", if (phoneSource == "BRIDGE") shizukuStatus() else "") {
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
                          Text("仅采集会议音频")
                     }
                     if (capture.running && capture.source == phoneSource) {
                         Text("PCM 帧：${capture.frames} · 峰值：${capture.peak}%", style = MaterialTheme.typography.bodySmall)
                         TextButton(onClick = stopCapture) { Text("停止收音") }
                     }
                     Text("采集手机上会议应用播放的系统声音。需获得系统允许，且应用本身允许播放采集；麦克风通话、静音 PCM 和配对状态都不代表已收到对端声音。")
                 }
                 MeetingLinkSection(installedMeetingApps, openMeetingLink)
                 SectionCard("普通媒体收音", "用于 Android 允许播放采集的其他媒体。") {
                    Text(capture.message, style = MaterialTheme.typography.bodyMedium)
                     if (audioSource == "MEDIA") TextButton(onClick = { mediaSelected = false },
                        enabled = !session.autoAssist && !assistStarting) {
                         Text("切换到会议收音")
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
                    session.autoAssist && transcript.stage == AssistPipelineStage.WAITING_FOR_SPEECH &&
                        !capture.hasAudibleSignalFrom(audioSource) -> "辅助已开启，等待播放声音"
                    session.autoAssist -> "聆听问题并自动生成回答"
                    assistStarting -> "正在启动转写…"
                    else -> audioStatus
                }) {
                    Text(capture.message, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { (capture.level / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                     Button(onClick = { if (session.autoAssist || assistStarting) pauseAssist() else beginAssist() },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(if (session.autoAssist) "暂停辅助" else if (assistStarting) "取消启动" else "开始辅助")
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
