package com.interviewassistant.android

import android.Manifest
import android.app.Activity
import android.content.Context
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
import androidx.lifecycle.Lifecycle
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import rikka.shizuku.Shizuku

class MainActivity : ComponentActivity() {
    companion object {
        private const val SHIZUKU_PERMISSION_REQUEST = 6724
        private const val PHONE_CAPTURE_TIMEOUT_MS = 52_000L
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    private fun changeUiLanguage(language: AppLanguage) {
        if (AppLocale.load(this) == language) return
        AppLocale.save(applicationContext, language)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (OverlayService.state.value.enabled) {
                startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_REFRESH_LOCALE))
            }
            recreate()
        }
    }

    private val interview get() = interviewSession
    private val projects by viewModels<ProjectLibraryViewModel>()
    private val updates by viewModels<AppUpdateViewModel>()
    private val updateSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updates.settingsReturned()
    }
    private val updateInstaller = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updates.installerReturned()
    }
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
            getString(R.string.notice_shizuku_granted)
        } else {
            getString(R.string.notice_shizuku_denied)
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
            interview.notice(getString(R.string.notice_invalid_meeting_link))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, meetingLink.uri.toASCIIString().toUri())
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .apply { if (packageName != null) setPackage(packageName) }
        runCatching {
            startActivity(if (packageName == null) Intent.createChooser(intent, getString(R.string.chooser_meeting_app)) else intent)
        }.onFailure {
            interview.notice(getString(R.string.notice_no_app_for_link))
        }
    }

    private val projectionResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val grant = result.data
        if (result.resultCode != Activity.RESULT_OK || grant == null) {
            interview.notice(getString(R.string.notice_projection_denied))
            return@registerForActivityResult
        }
        val intent = captureIntent(PlaybackCaptureService.ACTION_CAPTURE)
            .putExtra(PlaybackCaptureService.EXTRA_RESULT_CODE, result.resultCode)
            .putExtra(PlaybackCaptureService.EXTRA_RESULT, grant)
        runCatching { startForegroundService(intent) }
            .onFailure { interview.notice(getString(R.string.notice_cannot_start_foreground_capture)) }
    }

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestNotificationThenProjection()
        else interview.notice(getString(R.string.notice_record_audio_required))
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        requestProjection()
    }
    private val pairingNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        settingsRevision++
        if (granted) showPairingNotification()
        else {
            EmbeddedAdbControls.message.value = EmbeddedAdbControls.Message(R.string.notice_pairing_notification_denied)
            EmbeddedAdbControls.needsAttention.value = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates.initialize()
        phoneSource = getSharedPreferences("capture_backend", MODE_PRIVATE).getString("phone", "EMBEDDED_ADB")
            .takeIf { it == "BRIDGE" } ?: "EMBEDDED_ADB"
        showSetup = savedInstanceState?.getBoolean("show_first_run_setup") ?: (
            !setupPreferences.getBoolean("seen", false) && !PlaybackCaptureService.state.value.running &&
                (!isCaptureSetupReady() || !modelStore.state.value.installed)
            )
        modelStore.installBundled()
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        if (savedInstanceState == null && intent.getBooleanExtra("audio_bridge", false)) {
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
                    val updateState by updates.state.collectAsState()
                    var showUpdates by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        delay(2_000)
                        updates.check(manual = false)
                    }
                    val meetingApps = remember { discoverInstalledMeetingApps() }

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
                        openUpdates = { updates.hideReminder(); showUpdates = true },
                        updateReminder = updateState.remind && !capture.running && !transcript.active &&
                            !session.generating && !session.autoAssist && !phoneCapturePending && !showSetup,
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
                             if (wasConnectingCapture) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                             else pauseTranscription()
                         },
                         stopAnswer = {
                             interview.cancel()
                             if (TranscriptStore.state.value.active) pauseTranscription("answer_cancelled")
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
                        uiLanguage = AppLocale.load(this),
                        changeUiLanguage = ::changeUiLanguage,
                    )
                    if (showSetup) SetupDialog(capture, session.autoAssist || phoneCapturePending)
                    if (showUpdates) AppUpdateDialog(updates, updateState, openPage = { url ->
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                            .onFailure { Toast.makeText(this, getString(R.string.toast_cannot_open_github_release), Toast.LENGTH_SHORT).show() }
                    }, install = {
                        updates.install(
                            blocker = { if (showUpdates) updateInstallBlocker() else getString(R.string.update_blocker_return_to_dialog) },
                            openSettings = { updateSettings.launch(it) }, openInstaller = { updateInstaller.launch(it) },
                        )
                    }, dismiss = { showUpdates = false })
                }
            }
        }
    }

    private fun updateInstallBlocker(): String? {
        val session = interview.state.value
        return when {
            PlaybackCaptureService.state.value.running || TranscriptStore.state.value.active ||
                session.autoAssist || session.generating || assistStartReply != null || phoneCapturePending ->
                getString(R.string.update_blocker_active_session)
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing || isDestroyed ->
                getString(R.string.update_blocker_return_to_dialog)
            else -> null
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
        android.util.Log.i("InterviewLifecycle", "activity_destroy changingConfiguration=$isChangingConfigurations " +
            "finishing=$isFinishing transcriptActive=${TranscriptStore.state.value.active}")
        if (phoneCapturePending && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
        assistStartup.cancel()
        phoneCaptureTimeout.removeCallbacksAndMessages(null)
        phoneCapturePending = false
        phoneCaptureToken = null
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        assistStartReply = null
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

    private fun pauseTranscription(reason: String = "user_pause") {
        startService(captureIntent(PlaybackCaptureService.ACTION_PAUSE_TRANSCRIPTION)
            .putExtra(PlaybackCaptureService.EXTRA_PAUSE_REASON, reason))
    }

    private fun requestPhoneCapture() {
        if (phoneSource == "EMBEDDED_ADB") {
            embeddedSetupBlocker()?.let { showSetup = true; interview.notice(it); return }
            if (PlaybackCaptureService.state.value.running || EmbeddedAdbControls.busy.value) return
            connectEmbedded { connected ->
                if (connected) runCatching { launchPhoneCapture("EMBEDDED_ADB") }.onFailure {
                    interview.notice(getString(R.string.notice_cannot_start_capture_foreground))
                }
                else showSetup = true
            }
            return
        }
        when {
            !Shizuku.pingBinder() -> interview.notice(shizukuStatus())
            !hasShizukuPermission() -> interview.notice(getString(R.string.notice_grant_shizuku_first))
            else -> runCatching {
                checkNotNull(startForegroundService(captureIntent(PlaybackCaptureService.ACTION_PHONE_BRIDGE)))
            }.onFailure { interview.notice(getString(R.string.notice_cannot_start_phone_audio)) }
        }
    }

    private fun choosePhoneSource(source: String) {
        if (phoneSource == source) return
        phoneSource = source
        getSharedPreferences("capture_backend", MODE_PRIVATE).edit().putString("phone", source).apply()
        if (source == "BRIDGE") EmbeddedAdbControls.disconnect(applicationContext)
    }

    private fun embeddedSetupBlocker(): String? = when {
        Build.VERSION.SDK_INT < 30 -> getString(R.string.blocker_embedded_adb_android_11)
        !EmbeddedAdbRuntime.session(this).paired -> getString(R.string.blocker_embedded_adb_not_paired)
        !adbConnectPort.isBlank() && !PairingInput.isValidPort(adbConnectPort.trim()) -> getString(R.string.blocker_embedded_adb_invalid_port)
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
            .onFailure { interview.notice(getString(R.string.notice_open_wireless_settings_manually)) }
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
            .onFailure { interview.notice(getString(R.string.notice_open_notification_settings_manually)) }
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
                        TextButton(onClick = { choosePhoneSource("BRIDGE") }) { Text(stringResource(R.string.action_use_shizuku_fallback)) }
                    }
                } else if (!setupReady) {
                    Text(runtimeMessage(shizukuStatus()))
                    OutlinedButton(onClick = ::openShizuku, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_open_shizuku)) }
                    OutlinedButton(onClick = ::requestShizukuPermission, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_grant_shizuku_short)) }
                    if (Build.VERSION.SDK_INT >= 30) TextButton(onClick = { choosePhoneSource("EMBEDDED_ADB") }) {
                        Text(stringResource(R.string.action_back_to_wireless_pairing))
                    }
                }
                if (setupReady) {
                    if (capture.source == phoneSource && capture.running) {
                        Text(runtimeMessage(capture.assistAudioStatus(phoneSource)), style = MaterialTheme.typography.bodySmall)
                        if (!locked) TextButton(onClick = { startService(captureIntent(PlaybackCaptureService.ACTION_STOP)) }) {
                            Text(stringResource(R.string.action_stop_capture_check))
                        }
                    } else if (!capture.running && !busy && !locked) {
                        OutlinedButton(onClick = ::requestPhoneCapture, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_check_meeting_capture_only)) }
                    }
                }
                Text(stringResource(R.string.setup_capture_privacy_note),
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
            Text(stringResource(R.string.adb_panel_android_11_required))
            return
        }
        Text(when {
            connected -> stringResource(R.string.adb_status_connected)
            adb.paired -> stringResource(R.string.adb_status_paired_not_connected)
            else -> stringResource(R.string.adb_status_not_paired)
        })
        message?.let { Text(it.appendDiagnostic(stringResource(it.resource)), style = MaterialTheme.typography.bodySmall) }
        if (deadline > 0) Text(stringResource(R.string.adb_pairing_countdown, seconds / 60, seconds % 60), style = MaterialTheme.typography.bodySmall)
        if ((!adb.paired || advanced || !inSetup || needsAttention) && !capture.running) {
            if (!adb.paired) Text(stringResource(R.string.adb_pairing_guide))
            OutlinedButton(onClick = ::openWirelessSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_open_dev_options)) }
            if (!notificationsAvailable || deadline > 0) {
                Text(stringResource(if (notificationsAvailable) R.string.adb_notif_hint_expand else R.string.adb_notif_hint_required))
                TextButton(onClick = ::openPairingNotificationSettings) { Text(stringResource(R.string.action_open_pairing_notif_settings)) }
            }
            if (!adb.paired || advanced || !inSetup) {
                OutlinedButton(enabled = !busy && !locked &&
                    (manualPairPort.isEmpty() || PairingInput.isValidPort(manualPairPort)), onClick = {
                    pairingPort = manualPairPort.toIntOrNull()
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        pairingNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else showPairingNotification()
                }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(if (adb.paired) R.string.action_pair_again else R.string.action_start_pairing)) }
            }
        }
        if (!capture.running && (!connected || !inSetup)) TextButton(onClick = { advanced = !advanced }) {
            Text(stringResource(if (advanced) R.string.action_hide_advanced else R.string.action_show_advanced))
        }
        if (advanced && !capture.running) {
            OutlinedTextField(manualPairPort, { manualPairPort = it }, Modifier.fillMaxWidth(),
                enabled = !busy && !locked, singleLine = true, label = { Text(stringResource(R.string.label_manual_pair_port)) })
            OutlinedTextField(adbConnectPort, { adbConnectPort = it }, Modifier.fillMaxWidth(),
                enabled = !busy && !locked, singleLine = true, label = { Text(stringResource(R.string.label_manual_connect_port)) },
                isError = adbConnectPort.isNotBlank() && !PairingInput.isValidPort(adbConnectPort.trim()))
        }
        if (!inSetup || (!connected && adb.paired && advanced)) {
            TextButton(enabled = !busy && !locked && !capture.running && embeddedSetupBlocker() == null,
                onClick = { EmbeddedAdbControls.connect(applicationContext, adbConnectPort) }) { Text(stringResource(R.string.action_connect_retry)) }
        }
        if (busy || connected || capture.source == "EMBEDDED_ADB" && capture.running) {
            TextButton(enabled = busy || connected || capture.source == "EMBEDDED_ADB" && capture.running, onClick = {
                if (capture.source == "EMBEDDED_ADB" && capture.running) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                if (phoneCapturePending) failPhoneCaptureStart(phoneCaptureToken, getString(R.string.notice_embedded_adb_cancelled))
                EmbeddedAdbControls.disconnect(applicationContext)
            }) { Text(stringResource(if (busy) R.string.action_cancel else R.string.action_disconnect)) }
        }
        if (!inSetup && advanced) TextButton(enabled = !busy && !locked && !capture.running && adb.paired,
            onClick = { EmbeddedAdbControls.disconnect(applicationContext, forget = true) }) { Text(stringResource(R.string.action_forget_identity)) }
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
            .onFailure { interview.notice(getString(R.string.notice_open_shizuku_guide)) }
    }

    private fun requestShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            interview.notice(shizukuStatus())
            openShizuku()
            return
        }
        if (hasShizukuPermission()) {
            interview.notice(getString(R.string.notice_shizuku_already_granted))
            return
        }
        if (shizukuPermissionPending) return
        shizukuPermissionPending = true
        runCatching { Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST) }
            .onFailure {
                shizukuPermissionPending = false
                interview.notice(getString(R.string.notice_shizuku_request_failed))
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
            if (capture.running && capture.source != source) return listOf(getString(R.string.blocker_stop_other_audio_source))
            if (source == "BRIDGE" && (!Shizuku.pingBinder() || !hasShizukuPermission())) return listOf(shizukuStatus())
            if (source == "EMBEDDED_ADB") embeddedSetupBlocker()?.let { return listOf(it) }
            if (source == "EMBEDDED_ADB" && EmbeddedAdbControls.busy.value) return listOf(getString(R.string.blocker_embedded_adb_busy))

            val token = checkNotNull(assistStartup.begin())
            phoneCapturePending = true
            phoneCaptureToken = token
            pendingPhoneSource = source
            assistStartError = getString(R.string.status_connecting_phone_capture)
            phoneCaptureTimeout.postDelayed(Runnable {
                failPhoneCaptureStart(token, getString(R.string.error_phone_capture_timeout))
            }, PHONE_CAPTURE_TIMEOUT_MS)
            if (capture.running) return emptyList()
            return try {
                if (source == "EMBEDDED_ADB") {
                    connectEmbedded { connected ->
                        if (phoneCaptureToken == token) {
                            if (!connected) {
                                failPhoneCaptureStart(token, EmbeddedAdbControls.message.value?.render(this).orEmpty())
                                showSetup = true
                            }
                            else runCatching { launchPhoneCapture(source) }.onFailure {
                                failPhoneCaptureStart(token, getString(R.string.notice_cannot_start_capture_foreground))
                            }
                        }
                    }
                } else launchPhoneCapture(source)
                emptyList<String>()
            } catch (_: Exception) {
                failPhoneCaptureStart(token, getString(R.string.error_phone_capture_start_failed))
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
        val reply = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (assistStartReply !== this || !assistStartup.finish(token)) return
                assistStartReply = null
                val capture = PlaybackCaptureService.state.value
                val transcript = TranscriptStore.state.value
                if (resultCode == 0) {
                    assistStartError = ""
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
            assistStartReply = null
            val message = getString(R.string.error_transcription_start_failed)
            assistStartError = message
            listOf(message)
        }
    }

    private fun toggleOverlay() = setOverlayVisible(!OverlayService.state.value.enabled)

    private fun setOverlayVisible(visible: Boolean) {
        if (visible && !OverlayPermissionHelper.canDrawOverlays(this)) {
            runCatching { OverlayPermissionHelper.requestOverlayPermission(this) }
                .onSuccess { overlayNotice(getString(R.string.notice_overlay_permission_prompt)) }
                .onFailure { overlayNotice(getString(R.string.notice_overlay_permission_open_failed)) }
            return
        }
        if (visible == OverlayService.state.value.enabled) return
        val action = if (visible) OverlayService.ACTION_SHOW else OverlayService.ACTION_STOP
        runCatching { checkNotNull(startService(Intent(this, OverlayService::class.java).setAction(action))) }
            .onFailure { overlayNotice(getString(if (visible) R.string.notice_overlay_enable_failed else R.string.notice_overlay_disable_failed)) }
    }

    private fun overlayNotice(message: String) {
        interview.notice(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

}

@Composable
private fun MeetingLinkSection(
    installedMeetingApps: Set<MeetingPlatform>,
    openMeetingLink: (String, String?) -> Unit,
) {
    var linkText by remember { mutableStateOf("") }
    val link = MeetingLink.parse(linkText)
    SectionCard(stringResource(R.string.section_meeting_link_title), stringResource(R.string.section_meeting_link_subtitle)) {
        OutlinedTextField(
            value = linkText,
            onValueChange = { linkText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.label_https_meeting_link)) },
            singleLine = true,
            supportingText = {
                Text(when {
                    linkText.isBlank() -> stringResource(R.string.meeting_link_hint_empty)
                    link == null -> stringResource(R.string.meeting_link_hint_invalid)
                    link.platform == MeetingPlatform.UNKNOWN -> stringResource(R.string.meeting_link_hint_unknown, link.host)
                    link.platform.packageName in installedMeetingApps.map { it.packageName } ->
                        stringResource(R.string.meeting_link_hint_installed, runtimeMessage(link.platform.label))
                    else -> stringResource(R.string.meeting_link_hint_not_installed, runtimeMessage(link.platform.label))
                })
            },
        )
        if (link != null && link.platform != MeetingPlatform.UNKNOWN && link.platform.packageName != null) {
            OutlinedButton(
                onClick = { openMeetingLink(linkText.trim(), link.platform.packageName) },
                enabled = link.platform in installedMeetingApps,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.action_open_in_platform, runtimeMessage(link.platform.label))) }
        }
        Button(
            onClick = { openMeetingLink(linkText.trim(), null) },
            enabled = link != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.chooser_meeting_app)) }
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
    openUpdates: () -> Unit,
    updateReminder: Boolean,
    shizukuStatus: () -> String,
    openShizuku: () -> Unit,
    openShizukuGuide: () -> Unit,
    requestShizukuPermission: () -> Unit,
    stopCapture: () -> Unit,
    assistStarting: Boolean,
    assistStartError: String,
    startAssist: (String) -> List<String>?,
    pauseAssist: () -> Unit,
    stopAnswer: () -> Unit,
    changeLanguage: (String) -> Unit,
    toggleOverlay: () -> Unit = {},
    showOverlay: () -> Unit = {},
    uiLanguage: AppLanguage = AppLanguage.SYSTEM,
    changeUiLanguage: (AppLanguage) -> Unit = {},
) {
    var previewResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var removeResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var summaryResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    session.resumes.firstOrNull { it.id == summaryResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { summaryResumeId = null },
            title = { Text(stringResource(R.string.dialog_resume_summary_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (document.aiSummary.startsWith("## Summary")) {
                        Text(stringResource(R.string.hint_legacy_resume_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(resumeSummaryForDisplay(document.aiSummary))
                }
            },
            confirmButton = { TextButton(onClick = { summaryResumeId = null }) { Text(stringResource(R.string.action_done)) } })
    }
    session.resumes.firstOrNull { it.id == previewResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { previewResumeId = null },
            title = { Text(document.name) },
            text = { Text(document.text, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { previewResumeId = null }) { Text(stringResource(R.string.action_done)) } })
    }
    session.resumes.firstOrNull { it.id == removeResumeId }?.let { document ->
        AlertDialog(onDismissRequest = { removeResumeId = null },
            title = { Text(stringResource(R.string.dialog_remove_item_title, document.name)) },
            confirmButton = { TextButton(onClick = {
                interview.removeResume(document.id)
                removeResumeId = null
            }) { Text(stringResource(R.string.action_remove)) } },
            dismissButton = { TextButton(onClick = { removeResumeId = null }) { Text(stringResource(R.string.action_cancel)) } })
    }
    var showSettings by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf("prepare") }
    LaunchedEffect(page) {
        if (page != "prepare") interview.cancelJdOcr()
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
            title = { Text(stringResource(R.string.jd_ocr_selection_title)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.jd_ocr_selection_notice))
                    TextButton(onClick = importJdImages) { Text(stringResource(R.string.action_reselect_screenshots)) }
                    ocr.images.forEachIndexed { index, image ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.jd_ocr_image_item, index + 1, runtimeMessage(image.label)), Modifier.weight(1f))
                            TextButton(onClick = { interview.moveJdOcrImage(index, -1) }, enabled = index > 0) {
                                Text(stringResource(R.string.action_move_up))
                            }
                            TextButton(onClick = { interview.moveJdOcrImage(index, 1) },
                                enabled = index < ocr.images.lastIndex) { Text(stringResource(R.string.action_move_down)) }
                        }
                    }
                    if (ocr.error.isNotBlank()) Text(runtimeMessage(ocr.error), color = MaterialTheme.colorScheme.error)
                    val credentials = interview.credentials()
                    val aiVisionPrimary = jdImagePrimaryAction(credentials) == JdImagePrimaryAction.AI_VISION
                    val visionUnavailableReason = jdImageVisionUnavailableReason(credentials)
                    Text(stringResource(R.string.jd_ocr_current_model, selectedTextModelLabel(credentials) ?: stringResource(R.string.jd_ocr_model_unselected)),
                        style = MaterialTheme.typography.bodySmall)
                    if (!aiVisionPrimary) Text(when (visionUnavailableReason) {
                        JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> stringResource(R.string.jd_ocr_vision_key_missing)
                        JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> stringResource(R.string.jd_ocr_vision_not_enabled)
                        JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> stringResource(R.string.jd_ocr_vision_protocol_unsupported)
                        null -> ""
                    },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { showSettings = true }) { Text(stringResource(R.string.action_open_settings_vision)) }
                    Text(stringResource(R.string.jd_ocr_long_screenshot_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.jd_ocr_upload_cost_warning),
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
                            Text(stringResource(R.string.action_ai_vision_organize))
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImages, enabled = ocr.images.isNotEmpty()) {
                            Text(stringResource(R.string.action_use_local_ocr_instead))
                        }
                    } else {
                        Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImages, enabled = ocr.images.isNotEmpty()) {
                            Text(stringResource(R.string.action_local_ocr_recognize))
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::recognizeJdImagesWithAi, enabled = false) {
                            Text(when (visionUnavailableReason) {
                                JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> stringResource(R.string.action_ai_vision_need_config)
                                JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> stringResource(R.string.action_ai_vision_need_image_flag)
                                JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> stringResource(R.string.action_ai_vision_unsupported)
                                null -> stringResource(R.string.action_ai_vision_short)
                            })
                        }
                    }
                    TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::cancelJdOcr) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
        is JdOcrState.Processing -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text(stringResource(R.string.jd_ocr_processing_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (ocr.totalSlices == 0 || ocr.completedSlices == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LinearProgressIndicator(
                        progress = { ocr.completedSlices.toFloat() / ocr.totalSlices },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        when {
                            ocr.totalSlices == 0 -> stringResource(R.string.jd_ocr_reading_images)
                            ocr.completedSlices == 0 -> stringResource(R.string.jd_ocr_loading_first_slice)
                            else -> stringResource(R.string.jd_ocr_progress_slice, ocr.completedSlices, ocr.totalSlices)
                        },
                    )
                    Text(stringResource(R.string.jd_ocr_processing_hint),
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = interview::cancelJdOcr) { Text(stringResource(R.string.action_cancel_ocr)) } },
        )
        is JdOcrState.VisionProcessing -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text(stringResource(R.string.jd_vision_processing_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.jd_vision_provider_label, ocr.providerLabel))
                    if (ocr.totalSlices == 0 || ocr.completedSlices < ocr.totalSlices) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (ocr.totalSlices == 0) stringResource(R.string.jd_vision_compressing)
                            else stringResource(R.string.jd_vision_preparing_slice, ocr.completedSlices, ocr.totalSlices))
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(if (ocr.output.isBlank()) stringResource(R.string.jd_vision_sending) else stringResource(R.string.jd_vision_receiving))
                    }
                    if (ocr.output.isNotBlank()) Text(ocr.output.take(1_200), Modifier.heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState()))
                    Text(stringResource(R.string.jd_vision_processing_hint),
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = interview::cancelJdOcr) { Text(stringResource(R.string.action_cancel)) } },
        )
        is JdOcrState.Preview -> AlertDialog(
            onDismissRequest = interview::cancelJdOcr,
            title = { Text(stringResource(R.string.jd_preview_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (ocr.visionResult) R.string.jd_preview_vision_meta else R.string.jd_preview_ocr_meta, ocr.imageCount))
                    if (ocr.aiError.isNotBlank()) Text(
                        if (isJdOutputLimitError(ocr.aiError)) stringResource(R.string.jd_preview_truncated_notice)
                         else runtimeMessage(ocr.aiError), color = MaterialTheme.colorScheme.error)
                    if (!ocr.visionResult) OutlinedTextField(
                        value = ocr.draft, onValueChange = interview::updateJdOcrDraft,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 300.dp),
                        label = { Text(stringResource(R.string.label_raw_ocr_draft)) }, minLines = 6, maxLines = 12,
                    )
                    if (!ocr.visionResult) {
                        Text(stringResource(R.string.jd_preview_ai_cost_warning),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        val selectedProvider = selectedTextProvider(interview.credentials())
                        Text(stringResource(R.string.jd_preview_organizer_provider,
                            selectedProvider?.let { "${it.name} · ${it.model}" } ?: stringResource(R.string.status_not_configured)),
                            style = MaterialTheme.typography.bodySmall)
                        if (ocr.aiProcessing) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.jd_preview_ai_organizing))
                            TextButton(onClick = interview::cancelJdAiRequest) { Text(stringResource(R.string.action_cancel_ai_organize)) }
                        }
                        TextButton(onClick = interview::organizeJdOcrWithAi,
                            enabled = ocr.draft.isNotBlank() && !ocr.aiProcessing) { Text(stringResource(R.string.action_ai_organize)) }
                        if (ocr.aiError.contains("服务设置") || selectedProvider == null) {
                            TextButton(onClick = { showSettings = true }) { Text(stringResource(R.string.action_open_service_settings)) }
                        }
                    }
                    if (ocr.aiDraft != null) {
                        Text(stringResource(if (ocr.visionResult) R.string.label_ai_vision_result else R.string.label_ai_organized_result))
                        OutlinedTextField(value = ocr.aiDraft, onValueChange = interview::updateJdOcrAiDraft,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 150.dp, max = 280.dp),
                            label = { Text(stringResource(R.string.label_ai_result_preview)) }, minLines = 5, maxLines = 12,
                            readOnly = ocr.aiProcessing)
                        Text(stringResource(R.string.jd_preview_generated_by, ocr.providerLabel),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End) {
                    val sourceAvailable = !ocr.visionResult && ocr.draft.isNotBlank()
                    val aiAvailable = !ocr.aiDraft.isNullOrBlank()
                    val aiResultLabel = stringResource(if (isJdOutputLimitError(ocr.aiError)) R.string.label_incomplete_ai_result else R.string.label_ai_result)
                    if (sourceAvailable && session.jd.isBlank()) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE) },
                            enabled = sourceAvailable) { Text(stringResource(R.string.action_fill_ocr_draft)) }
                    } else if (sourceAvailable) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.APPEND) },
                            enabled = sourceAvailable) { Text(stringResource(R.string.action_append_ocr_draft)) }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE) },
                            enabled = sourceAvailable) { Text(stringResource(R.string.action_replace_with_ocr_draft)) }
                    }
                    if (aiAvailable && session.jd.isBlank()) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE, useAiResult = true) }) {
                            Text(stringResource(R.string.action_fill_ai_result, aiResultLabel))
                        }
                    } else if (aiAvailable) {
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.APPEND, useAiResult = true) }) {
                            Text(stringResource(R.string.action_append_ai_result, aiResultLabel))
                        }
                        TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = { interview.confirmJdOcr(JdImportChoice.REPLACE, useAiResult = true) }) {
                            Text(stringResource(R.string.action_replace_with_ai_result, aiResultLabel))
                        }
                    }
                    TextButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = interview::cancelJdOcr) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
    }
    if (showSettings) ProviderSettingsDialog(
        interview = interview,
        uiLanguage = uiLanguage,
        changeUiLanguage = changeUiLanguage,
        openUpdates = {
            showSettings = false
            openUpdates()
        },
        dismiss = { showSettings = false },
    )
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.dialog_clear_history_title)) },
        text = { Text(stringResource(R.string.dialog_clear_history_text)) },
        confirmButton = { TextButton(onClick = {
            interview.setAutoAssist(false)
            interview.resetInterview()
            confirmClear = false
        }) { Text(stringResource(R.string.action_confirm_clear_history)) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.action_keep)) } },
    )
    val audioStatus = runtimeMessage(capture.assistAudioStatus(audioSource))
    fun beginAssist() {
        startNotices = startAssist(audioSource) ?: return
        if (startNotices.isEmpty()) page = "live"
    }
    if (startNotices.isNotEmpty()) AlertDialog(
        onDismissRequest = { startNotices = emptyList() },
        title = { Text(stringResource(R.string.dialog_cannot_start_assist_title)) },
        text = { Text(runtimeMessage(startNotices.joinToString("\n\n"))) },
        confirmButton = { TextButton(onClick = {
            startNotices = emptyList()
            page = "prepare"
        }) { Text(stringResource(R.string.action_back_to_prepare)) } },
        dismissButton = { TextButton(onClick = {
            startNotices = emptyList()
            showSettings = true
        }) { Text(stringResource(R.string.nav_settings)) } },
    )
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f).padding(top = 12.dp)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            }
            TextButton(onClick = { showSettings = true }) { Text(stringResource(if (updateReminder) R.string.nav_settings_update else R.string.nav_settings)) }
        }
        SegmentedControl(
            listOf("prepare" to stringResource(R.string.tab_prepare), "live" to stringResource(R.string.tab_live), "history" to stringResource(R.string.tab_history)),
            page,
        ) { page = it }
        if (page == "prepare") {
            Text(audioStatus, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { if (session.autoAssist) page = "live" else beginAssist() },
                enabled = !assistStarting, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(when {
                    session.autoAssist -> R.string.action_view_live_assist
                    assistStarting -> R.string.action_starting_assist
                    else -> R.string.action_start_assist
                }))
            }
            if (assistStartError.isNotBlank()) Text(runtimeMessage(assistStartError), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        Column(Modifier.weight(1f).fillMaxWidth().align(Alignment.CenterHorizontally).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (page == "prepare") {
                TextButton(onClick = openSetup) { Text(stringResource(R.string.action_setup_guide)) }
                SectionCard(stringResource(R.string.section_materials_title), stringResource(R.string.section_materials_subtitle)) {
                    OutlinedButton(onClick = importResume, enabled = !session.importingResume && !session.autoAssist,
                        modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (session.importingResume) R.string.status_importing_resume else R.string.action_import_resume))
                    }
                    if (session.resumes.isEmpty()) Text(stringResource(R.string.hint_resume_formats))
                    session.resumes.forEach { document ->
                        Text(document.name, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { interview.selectResume(document.id) },
                                enabled = document.id != session.selectedResumeId && !session.autoAssist) {
                                Text(stringResource(if (document.id == session.selectedResumeId) R.string.resume_selected_badge else R.string.action_select_resume))
                            }
                            TextButton(onClick = { previewResumeId = document.id }) { Text(stringResource(R.string.action_preview)) }
                            TextButton(onClick = { removeResumeId = document.id },
                                enabled = !session.autoAssist && !session.importingResume) { Text(stringResource(R.string.action_remove)) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { interview.summarizeResume(document.id) },
                                enabled = session.resumeAiId == null && !session.autoAssist) {
                                Text(stringResource(when {
                                    session.resumeAiId == document.id -> R.string.status_summarizing_resume
                                    document.aiSummary.isBlank() -> R.string.action_generate_ai_summary
                                    else -> R.string.action_regenerate_summary
                                }))
                            }
                            if (document.aiSummary.isNotBlank()) {
                                TextButton(onClick = { summaryResumeId = document.id }) { Text(stringResource(R.string.action_view_summary)) }
                            }
                        }
                    }
                    if (session.resumeAiError.isNotBlank()) {
                        Text(runtimeMessage(session.resumeAiError), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(session.jd, interview::setJd, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.label_job_description)) }, minLines = 3, maxLines = 6)
                    OutlinedButton(onClick = importJdImages, enabled = !session.autoAssist &&
                        session.jdOcr is JdOcrState.Hidden, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.action_recognize_from_screenshots))
                    }
                    TextButton(onClick = { interview.loadSample(); interview.setQuestion("") }) { Text(stringResource(R.string.action_load_sample_materials)) }
                }
                ProjectLibrarySection(projects, !session.autoAssist, importProject, summarizeProject, removeProject)
                SectionCard(stringResource(R.string.section_answer_language_title), stringResource(R.string.section_answer_language_subtitle)) {
                    LanguagePicker(session.language, changeLanguage, enabled = !assistStarting)
                }
                 SectionCard(stringResource(R.string.section_meeting_capture_title), if (phoneSource == "BRIDGE") runtimeMessage(shizukuStatus()) else "") {
                     SegmentedControl(
                         listOf("EMBEDDED_ADB" to stringResource(R.string.backend_embedded_adb), "BRIDGE" to stringResource(R.string.backend_shizuku)),
                         if (phoneSource == "BRIDGE") "BRIDGE" else "EMBEDDED_ADB",
                     ) {
                         if (!capture.running && !assistStarting) {
                             mediaSelected = false
                             choosePhoneSource(it)
                         }
                     }
                     if (phoneSource == "EMBEDDED_ADB") embeddedControls() else {
                    Text(stringResource(R.string.shizuku_description))
                    OutlinedButton(onClick = openShizuku, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.action_open_shizuku))
                    }
                    TextButton(onClick = openShizukuGuide) {
                        Text(stringResource(R.string.action_open_shizuku_guide))
                    }
                     OutlinedButton(onClick = requestShizukuPermission, modifier = Modifier.fillMaxWidth()) {
                         Text(stringResource(R.string.action_grant_shizuku_shell))
                     }
                     }
                     Button(onClick = { mediaSelected = false; connectPhoneCapture() }, enabled = !capture.running && !assistStarting && !session.autoAssist,
                         modifier = Modifier.fillMaxWidth()) {
                          Text(stringResource(R.string.action_capture_meeting_only))
                     }
                     if (capture.running && capture.source == phoneSource) {
                         Text(stringResource(R.string.status_pcm_metrics, capture.frames, capture.peak), style = MaterialTheme.typography.bodySmall)
                         TextButton(onClick = stopCapture) { Text(stringResource(R.string.action_stop_capture)) }
                     }
                     Text(stringResource(R.string.hint_meeting_capture_limits))
                 }
                 MeetingLinkSection(installedMeetingApps, openMeetingLink)
                 SectionCard(stringResource(R.string.section_media_capture_title), stringResource(R.string.section_media_capture_subtitle)) {
                    Text(runtimeMessage(capture.message), style = MaterialTheme.typography.bodyMedium)
                     if (audioSource == "MEDIA") TextButton(onClick = { mediaSelected = false },
                        enabled = !session.autoAssist && !assistStarting) {
                         Text(stringResource(R.string.action_switch_to_meeting_capture))
                    }
                    if (!capture.running || (capture.source == "MEDIA" && audioSource != "MEDIA")) {
                        OutlinedButton(onClick = {
                             mediaSelected = true
                            if (!capture.running) startCapture()
                        }, enabled = !assistStarting && !session.autoAssist, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(if (capture.running) R.string.action_use_current_media_capture else R.string.action_capture_media_audio))
                        }
                    }
                    Text(stringResource(R.string.hint_media_capture_no_asr), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { interview.preview(); page = "live" }) { Text(stringResource(R.string.action_offline_preview_answer)) }
            } else if (page == "live") {
                SectionCard(stringResource(if (session.generating) R.string.section_generating_answer_title else R.string.section_suggested_answer_title), "") {
                    Text(stringResource(R.string.label_status_prefix, runtimeMessage(session.answerStatus)), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (session.remoteQuestionStatus.isNotBlank()) Text(runtimeMessage(session.remoteQuestionStatus),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(R.string.label_current_question_prefix,
                        if (session.showingOfflinePreview) stringResource(R.string.offline_preview_question)
                        else session.activeQuestion.ifBlank {
                            transcript.finalized.lastOrNull() ?: stringResource(R.string.placeholder_waiting_question)
                        }),
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (session.generating) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(session.answer.ifBlank { stringResource(R.string.placeholder_answer_empty) },
                        style = MaterialTheme.typography.bodyLarge,
                        fontFamily = if (session.answer.contains("```")) FontFamily.Monospace else FontFamily.Default)
                    if (session.remoteQuestionSources.isNotEmpty()) {
                        Text(stringResource(R.string.label_remote_sources), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        session.remoteQuestionSources.forEach { source ->
                            Text("${source.title} · ${source.path}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (session.queuedQuestions > 0) Text(stringResource(R.string.status_queued_questions, session.queuedQuestions), style = MaterialTheme.typography.bodySmall)
                    if (session.generating) TextButton(onClick = stopAnswer) { Text(stringResource(R.string.action_stop_current_answer)) }
                    if (session.answerError.isNotBlank()) {
                        OutlinedButton(onClick = interview::retryAnswer) { Text(stringResource(R.string.action_retry_question)) }
                    }
                }
                SectionCard(stringResource(R.string.section_live_assist_title), when {
                    session.autoAssist && transcript.stage == AssistPipelineStage.WAITING_FOR_SPEECH &&
                        !capture.hasAudibleSignalFrom(audioSource) -> stringResource(R.string.live_status_waiting_audio)
                    session.autoAssist && session.answerError.isNotBlank() -> stringResource(R.string.live_status_answer_error_waiting)
                    session.autoAssist -> stringResource(R.string.live_status_listening)
                    assistStarting -> stringResource(R.string.live_status_starting_asr)
                    else -> audioStatus
                }) {
                    Text(runtimeMessage(capture.message), style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress = { (capture.level / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                     Button(onClick = { if (session.autoAssist || assistStarting) pauseAssist() else beginAssist() },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(when {
                            session.autoAssist -> R.string.action_pause_assist
                            assistStarting -> R.string.action_cancel_start
                            else -> R.string.action_start_assist
                        }))
                     }
                     if (assistStartError.isNotBlank()) Text(runtimeMessage(assistStartError), color = MaterialTheme.colorScheme.error,
                         style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    Text(stringResource(R.string.hint_start_assist_billing),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    LanguagePicker(session.language, changeLanguage, enabled = !assistStarting)
                    if (capture.running) TextButton(onClick = stopCapture) { Text(stringResource(R.string.action_stop_capture_and_assist)) }
                }
                SectionCard(stringResource(R.string.section_overlay_title), stringResource(R.string.section_overlay_subtitle)) {
                    OutlinedButton(onClick = toggleOverlay, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (overlayEnabled) R.string.action_disable_overlay else R.string.action_enable_overlay))
                    }
                    if (!overlayEnabled) {
                        Text(stringResource(R.string.hint_overlay_permission),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (overlayEnabled) {
                        Text(stringResource(R.string.status_overlay_active),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary)
                    }
                    if (overlayError != null) Text(overlayError, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    TextButton(onClick = { interview.preview(); showOverlay() }, enabled = !session.generating) {
                        Text(stringResource(R.string.action_offline_preview_overlay))
                    }
                }
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(stringResource(if (showDetails) R.string.action_collapse_transcript_input else R.string.action_expand_transcript_input))
                }
                if (showDetails) {
                SectionCard(stringResource(R.string.section_heard_questions_title), runtimeMessage(transcript.status)) {
                    val latest = transcript.finalized.takeLast(3).joinToString("\n")
                    val corrected = interview.correctedFinalized(transcript).takeLast(3).joinToString("\n")
                    Text(stringResource(R.string.label_raw_transcript), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(latest.ifBlank { stringResource(R.string.placeholder_waiting_transcript) }, style = MaterialTheme.typography.bodyMedium)
                    if (corrected.isNotBlank() && corrected != latest) {
                        Text(stringResource(R.string.label_corrected_transcript), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary)
                        Text(corrected, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (transcript.partial.isNotBlank()) Text(transcript.partial,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(session.question, interview::setQuestion, Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.label_manual_question)) }, minLines = 2, maxLines = 5)
                    Button(onClick = { interview.submit(transcript) }, enabled = !session.generating,
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_submit_question)) }
                    OutlinedButton(onClick = { interview.submit(transcript, latestTranscript = true) },
                        enabled = !session.generating, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.action_answer_latest_transcript))
                    }
                    TextButton(onClick = interview::preview, enabled = !session.generating) { Text(stringResource(R.string.action_offline_preview_short)) }
                }
                }
            } else {
                SectionCard(stringResource(R.string.section_history_title), stringResource(R.string.section_history_subtitle)) {
                    if (session.history.isEmpty()) Text(stringResource(R.string.placeholder_no_history), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    session.history.asReversed().forEachIndexed { index, turn ->
                        Text("${session.history.size - index}. ${turn.question}", fontWeight = FontWeight.SemiBold)
                        Text(turn.answer, style = MaterialTheme.typography.bodyLarge)
                    }
                    TextButton(onClick = { confirmClear = true }, enabled = !session.generating && !session.autoAssist) {
                        Text(stringResource(R.string.action_clear_history), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            if (session.notice.isNotBlank()) Surface(
                color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            ) { Text(runtimeMessage(session.notice), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium) }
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
            title = { Text(if (showSummary) stringResource(R.string.dialog_project_summary_title) else document.name) },
            text = {
                Text(if (showSummary) document.aiSummary else document.text,
                    Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { previewId = null }) { Text(stringResource(R.string.action_done)) } },
        )
    }
    projects.documents.firstOrNull { it.id == removeId }?.let { document ->
        AlertDialog(
            onDismissRequest = { removeId = null },
            title = { Text(stringResource(R.string.dialog_remove_item_title, document.name)) },
            confirmButton = { TextButton(onClick = {
                removeProject(document.id)
                removeId = null
            }) { Text(stringResource(R.string.action_remove)) } },
            dismissButton = { TextButton(onClick = { removeId = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    SectionCard(stringResource(R.string.section_projects_title), stringResource(R.string.section_projects_subtitle)) {
        OutlinedButton(onClick = importProject, enabled = editable && !projects.busy,
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_import_project)) }
        if (projects.notice.isNotBlank()) Text(runtimeMessage(projects.notice), style = MaterialTheme.typography.bodySmall)
        projects.documents.forEach { document ->
            Text(document.name, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { showSummary = false; previewId = document.id }) { Text(stringResource(R.string.action_preview)) }
                TextButton(onClick = { removeId = document.id },
                    enabled = editable && !projects.busy) { Text(stringResource(R.string.action_remove)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { summarizeProject(document.id) }, enabled = editable && !projects.busy) {
                    Text(stringResource(if (document.aiSummary.isBlank()) R.string.action_generate_project_summary else R.string.action_regenerate_summary))
                }
                if (document.aiSummary.isNotBlank()) {
                    TextButton(onClick = { showSummary = true; previewId = document.id }) { Text(stringResource(R.string.action_view_summary)) }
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
private fun SegmentedControl(options: List<Pair<String, String>>, selected: String, enabled: Boolean = true, select: (String) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            options.forEach { (key, label) ->
                Surface(
                    color = if (selected == key) MaterialTheme.colorScheme.surface else Color.Transparent,
                    shape = RoundedCornerShape(9.dp),
                    shadowElevation = if (selected == key) 1.dp else 0.dp,
                    modifier = Modifier.weight(1f).selectable(selected == key, enabled = enabled, role = Role.Tab,
                        onClick = { select(key) }),
                ) {
                    androidx.compose.foundation.layout.Box(Modifier.heightIn(min = 44.dp).padding(8.dp),
                        contentAlignment = Alignment.Center) {
                        Text(label, style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected == key) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

@Composable
private fun LanguagePicker(language: String, change: (String) -> Unit, enabled: Boolean) {
    SegmentedControl(
        listOf("zh-CN" to stringResource(R.string.answer_language_mandarin), "en-US" to stringResource(R.string.answer_language_english)),
        if (language == "zh-CN") "zh-CN" else "en-US",
        enabled,
        change,
    )
}
