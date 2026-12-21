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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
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
import kotlinx.coroutines.launch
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
    private val mockInterview by viewModels<MockInterviewViewModel>()
    private val screenshotQa by viewModels<ScreenshotQaViewModel>()
    private val jobAnalysis by viewModels<JobAnalysisViewModel>()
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
    private var showMockInterview by mutableStateOf(false)
    private var showScreenshotQa by mutableStateOf(false)
    private var showJobAnalysis by mutableStateOf(false)
    private var showStudyBook by mutableStateOf(false)
    private var openMockProviderSettings by mutableStateOf(false)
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
        if (uris.isEmpty() && pendingMockJdBaseline != null) {
            pendingMockJdBaseline = null
            showMockInterview = true
        } else interview.prepareJdOcr(uris)
    }
    private val screenshotQaImagePicker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { uris ->
        screenshotQa.onImagesPicked(uris)
    }
    private val jobAutoFillImagePicker = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(JOB_AUTOFILL_MAX_IMAGES),
    ) { uris ->
        if (uris.isNotEmpty()) {
            jobAnalysis.startScreenshotAutoFill(
                uris.take(JOB_AUTOFILL_MAX_IMAGES).mapIndexed { index, uri ->
                    JobAutoFillImage(uri.toString(), "Screenshot ${index + 1}")
                },
            )
        }
    }
    private var pendingMockJdBaseline: String? = null
    private var pendingExportSessionId: String? = null
    private var pendingExportFormat: HistoryExportFormat = HistoryExportFormat.MARKDOWN
    private var pendingRestorePreview by mutableStateOf<HistoryBackupPreview?>(null)
    private var historyBackupFeedback by mutableStateOf<String?>(null)
    private var historyRestoreInProgress by mutableStateOf(false)
    private val historyRestoreGuard = AtomicBoolean(false)

    private var historyControllerOverrideForTest: InterviewHistoryController? = null
    private val historyController get() = historyControllerOverrideForTest ?: (application as InterviewApplication).historyController

    private val exportMarkdownLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        writePendingHistoryExport(uri, HistoryExportFormat.MARKDOWN)
    }
    private val exportPdfLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        writePendingHistoryExport(uri, HistoryExportFormat.PDF)
    }
    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        writePendingHistoryExport(uri, HistoryExportFormat.JSON)
    }
    private val exportBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        writeBackupExportToUri(uri)
    }

    private fun writeBackupExportToUri(
        uri: Uri?,
        onFinished: ((Result<Int>) -> Unit)? = null,
    ) {
        if (uri == null) {
            onFinished?.invoke(Result.success(0))
            return
        }
        val controller = historyController
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val (bytes, exportedCount) = controller.exportBackupPayload().getOrThrow()
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: error("Cannot open output stream")
                    exportedCount
                }
            }
            val msg = result.fold(
                onSuccess = { exportedCount -> getString(R.string.history_backup_export_success, exportedCount) },
                onFailure = { getString(R.string.history_backup_export_failed, it.message ?: "I/O error") },
            )
            if (!isDestroyed && !isFinishing) {
                historyBackupFeedback = msg
            }
            interview.notice(msg)
            onFinished?.invoke(result)
        }
    }

    internal fun deliverBackupExportUriForTest(
        uri: Uri?,
        onFinished: ((Result<Int>) -> Unit)? = null,
    ) {
        writeBackupExportToUri(uri, onFinished)
    }
    private val importBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || historyRestoreInProgress) return@registerForActivityResult
        lifecycleScope.launch {
            val previewResult = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                        InterviewHistoryBackupCodec.readBoundedBytes(stream).getOrThrow()
                    } ?: error("Cannot open backup file")
                    historyController.previewBackupRestore(bytes).getOrThrow()
                }
            }
            previewResult.onSuccess { preview ->
                if (!historyRestoreInProgress) {
                    pendingRestorePreview = preview
                    historyBackupFeedback = null
                }
            }.onFailure { err ->
                val msg = getString(R.string.history_backup_import_failed, err.message ?: "Invalid backup")
                historyBackupFeedback = msg
                interview.notice(msg)
            }
        }
    }

    private fun startHistoryExport(session: InterviewHistorySession, format: HistoryExportFormat) {
        pendingExportSessionId = session.id
        pendingExportFormat = format
        val fileName = InterviewHistoryExporter.suggestFileName(session, format)
        when (format) {
            HistoryExportFormat.MARKDOWN -> exportMarkdownLauncher.launch(fileName)
            HistoryExportFormat.PDF -> exportPdfLauncher.launch(fileName)
            HistoryExportFormat.JSON -> exportJsonLauncher.launch(fileName)
        }
    }

    private fun writePendingHistoryExport(
        uri: Uri?,
        format: HistoryExportFormat,
        onFinished: ((Result<Int>) -> Unit)? = null,
    ) {
        val sessionId = pendingExportSessionId
        val effectiveFormat = pendingExportFormat
        pendingExportSessionId = null
        pendingExportFormat = HistoryExportFormat.MARKDOWN
        if (uri == null || sessionId.isNullOrBlank()) {
            onFinished?.invoke(Result.success(0))
            return
        }
        val target = historyController.sessionById(sessionId)
        if (target == null) {
            val missingReason = getString(R.string.history_export_session_missing)
            val msg = getString(R.string.history_export_failed, missingReason)
            interview.notice(msg)
            if (!isDestroyed && !isFinishing) {
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            onFinished?.invoke(Result.failure(IllegalStateException(missingReason)))
            return
        }
        val useChinese = resources.configuration.locales.get(0)?.language?.startsWith("zh", ignoreCase = true) ?: true
        val resolvedFormat = if (format == effectiveFormat) format else effectiveFormat
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        when (resolvedFormat) {
                            HistoryExportFormat.MARKDOWN -> {
                                val md = InterviewHistoryExporter.exportMarkdown(target, useChinese = useChinese)
                                out.write(md.toByteArray(Charsets.UTF_8))
                                out.flush()
                                0
                            }
                            HistoryExportFormat.JSON -> {
                                val json = InterviewHistoryExporter.exportSessionJson(target)
                                out.write(json.toByteArray(Charsets.UTF_8))
                                out.flush()
                                0
                            }
                            HistoryExportFormat.PDF -> {
                                HistoryPdfExporter.writePdf(target, out, useChinese = useChinese)
                            }
                        }
                    } ?: error("Cannot open output stream")
                }
            }
            val msg = result.fold(
                onSuccess = { pages ->
                    if (resolvedFormat == HistoryExportFormat.PDF) getString(R.string.history_export_pdf_success, pages)
                    else getString(R.string.history_export_success, resolvedFormat.extension.uppercase())
                },
                onFailure = { err ->
                    getString(R.string.history_export_failed, err.message ?: "I/O error")
                },
            )
            interview.notice(msg)
            if (!isDestroyed && !isFinishing) {
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
            onFinished?.invoke(result)
        }
    }

    internal fun setHistoryControllerForTest(controller: InterviewHistoryController?) {
        historyControllerOverrideForTest = controller
    }

    internal fun preparePendingExportForTest(sessionId: String, format: HistoryExportFormat) {
        pendingExportSessionId = sessionId
        pendingExportFormat = format
    }

    internal fun pendingExportStateForTest(): Pair<String?, HistoryExportFormat> =
        pendingExportSessionId to pendingExportFormat

    internal fun deliverPendingExportUriForTest(
        uri: Uri?,
        format: HistoryExportFormat,
        onFinished: ((Result<Int>) -> Unit)? = null,
    ) {
        writePendingHistoryExport(uri, format, onFinished)
    }

    internal fun setPendingRestorePreviewForTest(preview: HistoryBackupPreview?) {
        pendingRestorePreview = preview
    }

    internal fun isHistoryRestoreInProgressForTest(): Boolean = historyRestoreInProgress

    internal fun confirmHistoryBackupRestore(
        onDone: ((Result<HistoryRestoreOutcome>) -> Unit)? = null,
    ): Boolean {
        if (historyRestoreInProgress || !historyRestoreGuard.compareAndSet(false, true)) {
            return false
        }
        val preview = pendingRestorePreview
        if (preview == null) {
            historyRestoreGuard.set(false)
            return false
        }
        val controller = historyController
        val appContext = applicationContext
        historyRestoreInProgress = true
        lifecycleScope.launch {
            var outcome: Result<HistoryRestoreOutcome>? = null
            var msg = ""
            try {
                val completed = withContext(Dispatchers.IO + NonCancellable) {
                    val res = controller.applyBackupRestore(preview)
                    val noticeMsg = res.fold(
                        onSuccess = {
                            appContext.getString(
                                R.string.history_backup_import_success,
                                it.addedCount,
                                it.mergedCount,
                                it.unchangedCount,
                            )
                        },
                        onFailure = {
                            appContext.getString(R.string.history_backup_import_failed, it.message ?: "Restore error")
                        },
                    )
                    interview.notice(noticeMsg)
                    res to noticeMsg
                }
                outcome = completed.first
                msg = completed.second
            } finally {
                historyRestoreGuard.set(false)
                if (!isDestroyed && !isFinishing) {
                    pendingRestorePreview = null
                    historyRestoreInProgress = false
                    if (msg.isNotBlank()) historyBackupFeedback = msg
                }
                outcome?.let { onDone?.invoke(it) }
            }
        }
        return true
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
    private val mockMicrophonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && showMockInterview) mockInterview.startRecording { PlaybackCaptureService.state.value.running }
        else if (!granted) mockInterview.permissionDenied()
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
        showMockInterview = savedInstanceState?.getBoolean("show_mock_interview") ?: false
        showScreenshotQa = savedInstanceState?.getBoolean("show_screenshot_qa") ?: false
        showJobAnalysis = savedInstanceState?.getBoolean("show_job_analysis") ?: false
        showStudyBook = savedInstanceState?.getBoolean("show_study_book") ?: false
        pendingMockJdBaseline = savedInstanceState?.getString("pending_mock_jd_baseline")
        pendingExportSessionId = savedInstanceState?.getString("pending_export_session_id")
        pendingExportFormat = savedInstanceState?.getString("pending_export_format")
            ?.let { savedName -> HistoryExportFormat.entries.firstOrNull { it.name == savedName } }
            ?: HistoryExportFormat.MARKDOWN
        modelStore.installBundled()
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        if (savedInstanceState == null && intent.getBooleanExtra("audio_bridge", false)) {
            startForegroundService(captureIntent(PlaybackCaptureService.ACTION_BRIDGE))
        }
        setContent {
            SchemeBTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val session by interview.state.collectAsState()
                    val projectState by projects.state.collectAsState()
                    val capture by PlaybackCaptureService.state.collectAsState()
                    val transcript by TranscriptStore.state.collectAsState()
                    val overlayState by OverlayService.state.collectAsState()
                    val updateState by updates.state.collectAsState()
                    val offlineModel by modelStore.state.collectAsState()
                    val mockState by mockInterview.state.collectAsState()
                    val screenshotQaState by screenshotQa.state.collectAsState()
                    val jobAnalysisState by jobAnalysis.state.collectAsState()
                    var showUpdates by rememberSaveable { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        delay(2_000)
                        updates.check(manual = false)
                    }
                    LaunchedEffect(projectState.documents) {
                        interview.syncDynamicHotwords(projectState.documents)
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
                     LaunchedEffect(session.jd, session.jdOcr, pendingMockJdBaseline) {
                         val baseline = pendingMockJdBaseline
                         if (baseline != null && session.jd != baseline && session.jdOcr == JdOcrState.Hidden) {
                             mockInterview.dispatch(MockInterviewAction.UpdateJobDescription(session.jd), interview)
                             pendingMockJdBaseline = null
                             showMockInterview = true
                         }
                     }
                    LaunchedEffect(showScreenshotQa, settingsRevision) {
                        if (showScreenshotQa) screenshotQa.refreshProviders()
                    }
                    LaunchedEffect(showJobAnalysis, settingsRevision) {
                        if (showJobAnalysis) jobAnalysis.refreshProviders()
                    }
                    LaunchedEffect(showJobAnalysis, session.resumes, session.selectedResumeId, projectState.documents) {
                        if (showJobAnalysis) {
                            val resume = session.resumes.firstOrNull { it.id == session.selectedResumeId }
                            jobAnalysis.syncSources(
                                resumeName = resume?.name.orEmpty(),
                                resumeText = resume?.contextText.orEmpty(),
                                projects = projectState.documents,
                            )
                        }
                    }
                    if (showScreenshotQa) {
                        ScreenshotQaScreen(
                            state = screenshotQaState,
                            onBack = {
                                screenshotQa.onPageLeft()
                                showScreenshotQa = false
                            },
                            onPickImages = {
                                screenshotQaImagePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            onMoveImage = screenshotQa::moveImage,
                            onRemoveImage = screenshotQa::removeImage,
                            onModeChange = screenshotQa::setMode,
                            onFocusChange = screenshotQa::setFocus,
                            onLocalOcr = screenshotQa::recognizeWithLocalOcr,
                            onAnalyzeText = screenshotQa::analyzeRecognizedText,
                            onVisionAnalyze = screenshotQa::requestVisionAnalysis,
                            onConfirmUpload = { screenshotQa.confirmUploadConsent() },
                            onCancelUpload = screenshotQa::cancelUploadConsent,
                            onCancelActive = screenshotQa::cancelActive,
                            onOcrTextChange = screenshotQa::updateOcrText,
                            onClearAll = screenshotQa::clearAll,
                            onCopyCode = { text ->
                                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Screenshot Q&A code", text))
                                Toast.makeText(this, getString(R.string.screenshot_qa_copied), Toast.LENGTH_SHORT).show()
                            },
                            onOpenProviderSettings = {
                                screenshotQa.onPageLeft()
                                showScreenshotQa = false
                                openMockProviderSettings = true
                            },
                            studyBookController = (application as InterviewApplication).studyBookController,
                        )
                    } else if (showJobAnalysis) {
                        JobAnalysisScreen(
                            state = jobAnalysisState,
                            onBack = {
                                jobAnalysis.onPageLeft()
                                showJobAnalysis = false
                            },
                            onSelectJob = jobAnalysis::selectJob,
                            onCreateJob = { jobAnalysis.createJob() },
                            onDeleteJob = jobAnalysis::deleteJob,
                            onTabChange = jobAnalysis::setTab,
                            onTitleChange = jobAnalysis::updateTitle,
                            onCompanyChange = jobAnalysis::updateCompany,
                            onJdChange = jobAnalysis::updateJd,
                            onStageChange = jobAnalysis::updateStage,
                            onNotesChange = jobAnalysis::updateNotes,
                            onImportSessionJd = { jobAnalysis.updateJd(session.jd) },
                            canImportSessionJd = session.jd.isNotBlank(),
                            onSyncToSessionJd = {
                                val jd = jobAnalysisState.selectedJob?.jdText.orEmpty()
                                if (jd.isNotBlank()) {
                                    interview.setJd(jd)
                                    Toast.makeText(this, getString(R.string.job_analysis_sync_session_jd_done), Toast.LENGTH_SHORT).show()
                                }
                            },
                            onAnalyzeLocal = jobAnalysis::analyzeLocal,
                            onAnalyzeAi = jobAnalysis::analyzeWithAi,
                            onClearSection = jobAnalysis::clearSection,
                            onCancelActive = jobAnalysis::cancelActive,
                            onUrlAutoFill = jobAnalysis::startUrlAutoFill,
                            onPickScreenshot = {
                                jobAutoFillImagePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            onCopy = { text ->
                                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Job analysis", text))
                                Toast.makeText(this, getString(R.string.job_analysis_copied), Toast.LENGTH_SHORT).show()
                            },
                            onOpenProviderSettings = {
                                jobAnalysis.onPageLeft()
                                showJobAnalysis = false
                                openMockProviderSettings = true
                            },
                            onResetStorage = jobAnalysis::resetStorage,
                        )
                    } else if (showMockInterview) {
                         val mockProjectState by projects.state.collectAsState()
                         LaunchedEffect(session.resumes, mockProjectState.documents, capture.running,
                             offlineModel.installed, settingsRevision) {
                             mockInterview.refresh(session, mockProjectState, capture.running,
                                 offlineModel.installed, interview.credentials())
                         }
                         MockInterviewScreen(mockState, onAction = { action ->
                             when (action) {
                                 MockInterviewAction.NavigateBack -> showMockInterview = false
                                 MockInterviewAction.OpenProviderSettings -> { showMockInterview = false; openMockProviderSettings = true }
                                MockInterviewAction.OpenTtsSettings -> {
                                    val opened = runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }.isSuccess
                                    if (!opened) runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                }
                                 MockInterviewAction.RequestImportResume -> resumePicker.launch(arrayOf("application/pdf",
                                     "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "text/*", "application/octet-stream"))
                                 MockInterviewAction.RequestImportProject -> projectPicker.launch(arrayOf("application/pdf",
                                     "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "text/*", "application/octet-stream"))
                                  MockInterviewAction.RequestImportJdFromScreenshots -> {
                                      pendingMockJdBaseline = interview.state.value.jd
                                      showMockInterview = false
                                      jdImagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                  }
                                 MockInterviewAction.InterruptSpeakingAndListen -> {
                                     mockInterview.dispatch(MockInterviewAction.StopSpeaking, interview)
                                     if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                         mockInterview.startRecording { PlaybackCaptureService.state.value.running }
                                     } else mockMicrophonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                 }
                                 MockInterviewAction.StartRecording -> if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                     mockInterview.startRecording { PlaybackCaptureService.state.value.running }
                                 } else mockMicrophonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                 is MockInterviewAction.RetryError -> if (action.retryAction == MockInterviewRetryAction.START_RECORDING) {
                                     if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                         mockInterview.startRecording { PlaybackCaptureService.state.value.running }
                                     } else mockMicrophonePermission.launch(Manifest.permission.RECORD_AUDIO)
                                 } else mockInterview.dispatch(action, interview)
                                 is MockInterviewAction.CopySuggestedAnswer -> {
                                     val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                                     clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Suggested answer", action.text))
                                     interview.notice(getString(R.string.mock_interview_notice_copied))
                                 }
                                 else -> mockInterview.dispatch(action, interview)
                             }
                         }, studyBookController = (application as InterviewApplication).studyBookController,
                             localKnowledgeController = (application as InterviewApplication).localKnowledgeController,
                             questionBankCardController = (application as InterviewApplication).questionBankCardController)
                     } else if (showStudyBook) {
                        StudyBookScreen(
                            controller = (application as InterviewApplication).studyBookController,
                            onBack = { showStudyBook = false },
                            onStartMockInterview = { selectedIds ->
                                val studyBookController = (application as InterviewApplication).studyBookController
                                val selected = StudyBookPolicy.selectForMockInterview(
                                    studyBookController.state.value.questions,
                                    selectedIds,
                                )
                                when {
                                    selectedIds.isEmpty() -> StudyMockStartOutcome.EmptySelection
                                    selected.isEmpty() -> StudyMockStartOutcome.NoMatchingQuestions
                                    else -> {
                                        val outcome = mockInterview.startFromStudyQuestions(selected)
                                        if (outcome is StudyMockStartOutcome.Started) {
                                            showStudyBook = false
                                            showMockInterview = true
                                        }
                                        outcome
                                    }
                                }
                            },
                        )
                     } else InterviewScreen(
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
                             !session.generating && !session.autoAssist && !phoneCapturePending && !showSetup && !showMockInterview,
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
                             interview.stopAnswerGeneration()
                         },
                         stopAssist = {
                             if (phoneCapturePending && pendingPhoneSource == "EMBEDDED_ADB") EmbeddedAdbControls.disconnect(applicationContext)
                             assistStartup.cancel()
                             phoneCaptureTimeout.removeCallbacksAndMessages(null)
                             phoneCapturePending = false
                             phoneCaptureToken = null
                             assistStartReply = null
                             assistStartError = ""
                             interview.stopAssist()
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
                         openMockInterview = { showMockInterview = true },
                         openScreenshotQa = { showScreenshotQa = true },
                         openJobAnalysis = { showJobAnalysis = true },
                         openStudyBook = { showStudyBook = true },
                         studyBookController = (application as InterviewApplication).studyBookController,
                         openProviderSettingsRequest = openMockProviderSettings,
                         clearProviderSettingsRequest = { openMockProviderSettings = false },
                         modelStore = modelStore,
                         offlineModelInstalled = offlineModel.installed,
                         captureSetupReady = isCaptureSetupReady(),
                         localAsrSelected = remember(localModeRevision, settingsRevision) {
                             selectedSpeechRouteMode(interview.credentials()) == SpeechRouteMode.LOCAL_ONLY
                         },
                         selectLocalAsr = { if (interview.selectLocalTranscription()) localModeRevision++ },
                         requestMicPermission = {
                             if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                 microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                             }
                         },
                         openNotificationSettings = ::openPairingNotificationSettings,
                         openOverlaySettings = {
                             runCatching { OverlayPermissionHelper.requestOverlayPermission(this) }
                                 .onFailure { overlayNotice(getString(R.string.notice_overlay_permission_open_failed)) }
                         },
                         vocabularyController = (application as InterviewApplication).technicalVocabularyController,
                         localKnowledgeController = (application as InterviewApplication).localKnowledgeController,
                         questionBankCardController = (application as InterviewApplication).questionBankCardController,
                         historyController = historyController,
                         pendingRestorePreview = pendingRestorePreview,
                         historyBackupFeedback = historyBackupFeedback,
                         historyRestoreInProgress = historyRestoreInProgress,
                         onExportHistorySession = ::startHistoryExport,
                         onRequestHistoryBackupExport = {
                             if (!historyRestoreInProgress && !historyController.state.value.restoreRecoveryPending && !historyController.state.value.historyLoadFailed) {
                                 exportBackupLauncher.launch(InterviewHistoryExporter.suggestBackupFileName())
                             }
                         },
                         onRequestHistoryBackupImport = {
                             if (!historyRestoreInProgress && !historyController.state.value.restoreRecoveryPending && !historyController.state.value.historyLoadFailed) {
                                 importBackupLauncher.launch(arrayOf("application/json", "text/*", "application/octet-stream"))
                             }
                         },
                         onConfirmHistoryBackupRestore = { confirmHistoryBackupRestore() },
                         onDismissHistoryBackupRestore = {
                             if (!historyRestoreInProgress) pendingRestorePreview = null
                         },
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
        val mock = mockInterview.state.value
        return when {
            PlaybackCaptureService.state.value.running || TranscriptStore.state.value.active ||
                session.autoAssist || session.generating || assistStartReply != null || phoneCapturePending ||
                mock.recording.isActive || mock.isSubmitting ||
                showMockInterview && mock.stage == MockInterviewUiStage.ANSWERING ||
                screenshotQa.state.value.isBusy || screenshotQa.state.value.pendingConsent != null ||
                screenshotQa.state.value.approvedConsentFingerprint != null ||
                jobAnalysis.state.value.isBusy ->
                getString(R.string.update_blocker_active_session)
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing || isDestroyed ->
                getString(R.string.update_blocker_return_to_dialog)
            else -> null
        }
    }

    override fun onStart() {
        super.onStart()
        interview.onAppForegrounded()
    }

    override fun onResume() {
        super.onResume()
        settingsRevision++
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("show_first_run_setup", showSetup)
        outState.putBoolean("show_mock_interview", showMockInterview)
        outState.putBoolean("show_screenshot_qa", showScreenshotQa)
        outState.putBoolean("show_job_analysis", showJobAnalysis)
        outState.putBoolean("show_study_book", showStudyBook)
        outState.putString("pending_mock_jd_baseline", pendingMockJdBaseline)
        outState.putString("pending_export_session_id", pendingExportSessionId)
        outState.putString("pending_export_format", pendingExportFormat.name)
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
        interview.onAppBackgrounded()
        interview.cancelJdOcr(preserveDraft = true)
        mockInterview.onHostBackgrounded()
        screenshotQa.onHostStopped()
        jobAnalysis.onHostStopped()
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
        val localSelected = remember(localModeRevision, settingsRevision) {
            selectedSpeechRouteMode(interview.credentials()) == SpeechRouteMode.LOCAL_ONLY
        }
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
        val palette = schemeBColors()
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
            Text(stringResource(R.string.adb_panel_android_11_required), style = MaterialTheme.typography.bodyMedium)
            return
        }

        // Runtime single-state status pill + diagnostic message
        val statusLabel = when {
            connected -> stringResource(R.string.adb_status_connected)
            adb.paired -> stringResource(R.string.adb_status_paired_not_connected)
            else -> stringResource(R.string.adb_status_not_paired)
        }
        val statusTone = when {
            connected -> SchemeBStatusTone.SUCCESS
            needsAttention -> SchemeBStatusTone.DANGER
            adb.paired -> SchemeBStatusTone.WARNING
            else -> SchemeBStatusTone.MUTED_DASHED
        }
        SchemeBStatusPill(
            label = statusLabel,
            tone = statusTone,
            icon = { c ->
                when (statusTone) {
                    SchemeBStatusTone.SUCCESS -> SchemeBCheckIcon(c, 14.dp)
                    SchemeBStatusTone.DANGER, SchemeBStatusTone.WARNING -> SchemeBAlertTriangleIcon(c, 14.dp)
                    else -> SchemeBPauseBarsIcon(c, 14.dp)
                }
            },
        )
        message?.let {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = if (needsAttention) palette.semanticDangerBg else palette.surfaceSubtle,
                border = BorderStroke(1.dp, if (needsAttention) palette.semanticDangerBorder else palette.borderHairline),
            ) {
                Text(
                    text = it.appendDiagnostic(stringResource(it.resource)),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (needsAttention) palette.semanticDangerInk else palette.inkSecondary,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        if (deadline > 0) {
            Text(
                text = stringResource(R.string.adb_pairing_countdown, seconds / 60, seconds % 60),
                style = MaterialTheme.typography.bodySmall,
                color = palette.accentIris,
            )
        }

        // Priority 1 when already paired & disconnected: Retry connection reusing existing identity!
        if (adb.paired && !connected && !capture.running) {
            SchemeBPrimaryButton(
                text = stringResource(R.string.ui_b_diag_adb_retry_first),
                enabled = !busy && !locked && embeddedSetupBlocker() == null,
                onClick = { EmbeddedAdbControls.connect(applicationContext, adbConnectPort) },
            )
            Text(
                text = stringResource(R.string.ui_b_diag_adb_repair_note),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        }

        if ((!adb.paired || advanced || !inSetup || needsAttention) && !capture.running) {
            if (!adb.paired) {
                Text(stringResource(R.string.adb_pairing_guide), style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
            }
            if (!notificationsAvailable || deadline > 0) {
                Text(
                    text = stringResource(if (notificationsAvailable) R.string.adb_notif_hint_expand else R.string.adb_notif_hint_required),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticWarning,
                )
                TextButton(onClick = ::openPairingNotificationSettings, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.action_open_pairing_notif_settings))
                }
            }
            SchemeBResponsiveTwoButtons(
                first = { mod ->
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.action_open_dev_options),
                        onClick = ::openWirelessSettings,
                        modifier = mod,
                    )
                },
                second = { mod ->
                    if (!adb.paired || advanced || !inSetup || needsAttention) {
                        SchemeBSecondaryButton(
                            text = stringResource(
                                if (adb.paired) R.string.ui_b_diag_adb_repair_secondary
                                else R.string.action_start_pairing,
                            ),
                            irisTint = !adb.paired,
                            enabled = !busy && !locked && (manualPairPort.isEmpty() || PairingInput.isValidPort(manualPairPort)),
                            onClick = {
                                pairingPort = manualPairPort.toIntOrNull()
                                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                    pairingNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else showPairingNotification()
                            },
                            modifier = mod,
                        )
                    } else {
                        Spacer(mod)
                    }
                },
            )
        }

        if (!capture.running && (!connected || !inSetup)) {
            TextButton(onClick = { advanced = !advanced }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (advanced) R.string.action_hide_advanced else R.string.action_show_advanced))
            }
        }
        if (advanced && !capture.running) {
            OutlinedTextField(
                value = manualPairPort,
                onValueChange = { manualPairPort = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && !locked,
                singleLine = true,
                label = { Text(stringResource(R.string.label_manual_pair_port)) },
            )
            OutlinedTextField(
                value = adbConnectPort,
                onValueChange = { adbConnectPort = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && !locked,
                singleLine = true,
                label = { Text(stringResource(R.string.label_manual_connect_port)) },
                isError = adbConnectPort.isNotBlank() && !PairingInput.isValidPort(adbConnectPort.trim()),
            )
        }
        if (busy || connected || (capture.source == "EMBEDDED_ADB" && capture.running)) {
            SchemeBDangerButton(
                text = stringResource(if (busy) R.string.action_cancel else R.string.action_disconnect),
                enabled = busy || connected || (capture.source == "EMBEDDED_ADB" && capture.running),
                onClick = {
                    if (capture.source == "EMBEDDED_ADB" && capture.running) startService(captureIntent(PlaybackCaptureService.ACTION_STOP))
                    if (phoneCapturePending) failPhoneCaptureStart(phoneCaptureToken, getString(R.string.notice_embedded_adb_cancelled))
                    EmbeddedAdbControls.disconnect(applicationContext)
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (!inSetup && advanced) {
            TextButton(
                enabled = !busy && !locked && !capture.running && adb.paired,
                onClick = { EmbeddedAdbControls.disconnect(applicationContext, forget = true) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.action_forget_identity), color = palette.semanticDangerInk)
            }
        }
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
        if (interview.state.value.stopAssistArchivePending) {
            interview.notice("正在停止上一场辅助，请稍候再开始。")
            return null
        }
        val capture = PlaybackCaptureService.state.value
        val credentials = interview.credentials()
        val missingModel = when (selectedSpeechRouteMode(credentials)) {
            SpeechRouteMode.LOCAL_ONLY -> !modelStore.state.value.installed
            SpeechRouteMode.ONLINE_ONLY -> asrConfigurationError(credentials) != null
            SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE ->
                !modelStore.state.value.installed && onlineAsrConfigurationError(credentials) != null
        }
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
                    interview.notice(interview.startAssistKnowledgeNotice())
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
