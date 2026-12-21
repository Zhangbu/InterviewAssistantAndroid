package com.interviewassistant.android

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main Scheme B Interview Screen:
 * - Tab 1 ("prepare"): Converged Home (01-home) with 1 primary Start CTA, Mock Interview card,
 *   Screenshot Q&A card, and 4 secondary navigation rows leading to dedicated full-screen subpages.
 * - Tab 2 ("live"): Parallel 3-pipeline status pills (triple-encoded), non-stealing answer scroller
 *   with floating 48dp "New content · Jump to latest" pill, pinned 3-action bar separating
 *   Pause capture / Stop generating / Close overlay, plus expandable transcript & manual input drawer.
 * - Tab 3 ("history"): Clean Q&A session history with confirmation clear dialog.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InterviewScreen(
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
    stopAssist: () -> Boolean,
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
    openMockInterview: () -> Unit = {},
    openScreenshotQa: () -> Unit = {},
    openJobAnalysis: () -> Unit = {},
    openStudyBook: () -> Unit = {},
    openProviderSettingsRequest: Boolean = false,
    clearProviderSettingsRequest: () -> Unit = {},
    modelStore: OfflineAsrModelStore,
    offlineModelInstalled: Boolean = false,
    captureSetupReady: Boolean = false,
    localAsrSelected: Boolean = false,
    selectLocalAsr: () -> Unit = {},
    requestMicPermission: () -> Unit = {},
    openNotificationSettings: () -> Unit = {},
    openOverlaySettings: () -> Unit = {},
    vocabularyController: TechnicalVocabularyController? = null,
    localKnowledgeController: LocalKnowledgeController? = null,
    historyController: InterviewHistoryController? = null,
    studyBookController: StudyBookController? = null,
    questionBankCardController: QuestionBankCardController? = null,
    pendingRestorePreview: HistoryBackupPreview? = null,
    historyBackupFeedback: String? = null,
    historyRestoreInProgress: Boolean = false,
    onExportHistorySession: (InterviewHistorySession, HistoryExportFormat) -> Unit = { _, _ -> },
    onRequestHistoryBackupExport: () -> Unit = {},
    onRequestHistoryBackupImport: () -> Unit = {},
    onConfirmHistoryBackupRestore: () -> Unit = {},
    onDismissHistoryBackupRestore: () -> Unit = {},
) {
    val palette = schemeBColors()
    var previewResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var removeResumeId by rememberSaveable { mutableStateOf<String?>(null) }
    var summaryResumeId by rememberSaveable { mutableStateOf<String?>(null) }

    session.resumes.firstOrNull { it.id == summaryResumeId }?.let { document ->
        AlertDialog(
            onDismissRequest = { summaryResumeId = null },
            title = { Text(stringResource(R.string.dialog_resume_summary_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (document.aiSummary.startsWith("## Summary")) {
                        Text(
                            stringResource(R.string.hint_legacy_resume_summary),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Text(resumeSummaryForDisplay(document.aiSummary), style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { summaryResumeId = null }) {
                    Text(stringResource(R.string.action_done))
                }
            },
        )
    }
    session.resumes.firstOrNull { it.id == previewResumeId }?.let { document ->
        AlertDialog(
            onDismissRequest = { previewResumeId = null },
            title = { Text(document.name) },
            text = { Text(document.text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { previewResumeId = null }) {
                    Text(stringResource(R.string.action_done))
                }
            },
        )
    }
    session.resumes.firstOrNull { it.id == removeResumeId }?.let { document ->
        AlertDialog(
            onDismissRequest = { removeResumeId = null },
            title = { Text(stringResource(R.string.dialog_remove_item_title, document.name)) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        interview.removeResume(document.id)
                        removeResumeId = null
                    },
                ) {
                    Text(stringResource(R.string.action_remove), color = palette.semanticDangerInk)
                }
            },
            dismissButton = {
                TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { removeResumeId = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var settingsInitialTabName by rememberSaveable { mutableStateOf(ModelConfigDomainTab.TEXT.name) }
    LaunchedEffect(openProviderSettingsRequest) {
        if (openProviderSettingsRequest) {
            settingsInitialTabName = ModelConfigDomainTab.TEXT.name
            showSettings = true
            clearProviderSettingsRequest()
        }
    }

    var page by rememberSaveable { mutableStateOf("prepare") }
    var prepareSubPage by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedHistorySessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var showHistorySettings by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(page) {
        if (page != "prepare") {
            interview.cancelJdOcr(preserveDraft = true)
            prepareSubPage = null
        }
    }

    var mediaSelected by rememberSaveable { mutableStateOf(false) }
    val audioSource = if (mediaSelected) "MEDIA" else phoneSource
    var startNotices by remember { mutableStateOf(emptyList<String>()) }
    var showDetails by rememberSaveable { mutableStateOf(false) }

    SchemeBJdOcrDialogs(
        session = session,
        interview = interview,
        visible = page == "prepare",
        importJdImages = importJdImages,
        openVisionSettings = {
            settingsInitialTabName = ModelConfigDomainTab.VISION.name
            showSettings = true
        },
    )

    if (startNotices.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { startNotices = emptyList() },
            title = { Text(stringResource(R.string.dialog_cannot_start_assist_title)) },
            text = { Text(runtimeMessage(startNotices.joinToString("\n\n")), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        startNotices = emptyList()
                        page = "prepare"
                    },
                ) {
                    Text(stringResource(R.string.action_back_to_prepare))
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        startNotices = emptyList()
                        settingsInitialTabName = ModelConfigDomainTab.TEXT.name
                        showSettings = true
                    },
                ) {
                    Text(stringResource(R.string.nav_settings))
                }
            },
        )
    }

    // Full-screen 3-domain Model Configuration & Service Settings
    if (showSettings) {
        SchemeBModelConfigScreen(
            interview = interview,
            initialTab = runCatching { ModelConfigDomainTab.valueOf(settingsInitialTabName) }
                .getOrDefault(ModelConfigDomainTab.TEXT),
            uiLanguage = uiLanguage,
            changeUiLanguage = changeUiLanguage,
            openUpdates = {
                showSettings = false
                openUpdates()
            },
            onDismiss = { showSettings = false },
        )
        return
    }

    // Full-screen History Privacy & Cross-Device Backup Settings
    if (showHistorySettings && historyController != null) {
        HistorySettingsScreen(
            historyController = historyController,
            pendingRestorePreview = pendingRestorePreview,
            backupFeedback = historyBackupFeedback,
            onRequestBackupExport = onRequestHistoryBackupExport,
            onRequestBackupImport = onRequestHistoryBackupImport,
            onConfirmBackupRestore = onConfirmHistoryBackupRestore,
            onDismissBackupRestore = onDismissHistoryBackupRestore,
            onBack = { showHistorySettings = false },
            restoreInProgress = historyRestoreInProgress,
        )
        return
    }

    // Full-screen History Session Detail & Review
    if (selectedHistorySessionId != null && historyController != null) {
        HistorySessionDetailScreen(
            sessionId = selectedHistorySessionId!!,
            historyController = historyController,
            credentials = interview.credentials(),
            onExportSession = onExportHistorySession,
            onOpenPrivacySettings = { showHistorySettings = true },
            onBack = { selectedHistorySessionId = null },
            studyBookController = studyBookController,
        )
        return
    }

    // Full-screen secondary subpages navigated from Prepare Home
    if (page == "prepare" && prepareSubPage != null) {
        when (prepareSubPage) {
            "materials" -> {
                SchemeBMaterialsSubPage(
                    session = session,
                    projects = projects,
                    interview = interview,
                    offlineModelInstalled = offlineModelInstalled,
                    importResume = importResume,
                    importJdImages = importJdImages,
                    importProject = importProject,
                    summarizeProject = summarizeProject,
                    removeProject = removeProject,
                    onPreviewResume = { previewResumeId = it },
                    onSummaryResume = { summaryResumeId = it },
                    onRemoveResume = { removeResumeId = it },
                    onBack = { prepareSubPage = null },
                )
                return
            }
            "capture" -> {
                SchemeBCaptureDiagnosticsSubPage(
                    capture = capture,
                    audioSource = audioSource,
                    phoneSource = phoneSource,
                    assistStarting = assistStarting,
                    autoAssist = session.autoAssist,
                    modelStore = modelStore,
                    localAsrSelected = localAsrSelected,
                    selectLocalAsr = selectLocalAsr,
                    choosePhoneSource = choosePhoneSource,
                    onClearMediaSource = { mediaSelected = false },
                    onSelectMediaSource = {
                        mediaSelected = true
                        if (!capture.running) startCapture()
                    },
                    connectPhoneCapture = connectPhoneCapture,
                    stopCapture = stopCapture,
                    shizukuStatus = shizukuStatus,
                    openShizuku = openShizuku,
                    openShizukuGuide = openShizukuGuide,
                    requestShizukuPermission = requestShizukuPermission,
                    onRequestMicPermission = requestMicPermission,
                    onOpenNotificationSettings = openNotificationSettings,
                    onOpenOverlaySettings = openOverlaySettings,
                    embeddedControls = embeddedControls,
                    onBack = { prepareSubPage = null },
                )
                return
            }
            "language_link" -> {
                SchemeBLanguageAndLinkSubPage(
                    language = session.language,
                    assistStarting = assistStarting,
                    installedMeetingApps = installedMeetingApps,
                    changeLanguage = changeLanguage,
                    openMeetingLink = openMeetingLink,
                    onBack = { prepareSubPage = null },
                )
                return
            }
            "vocabulary" -> {
                vocabularyController?.let { controller ->
                    TechnicalVocabularyScreen(
                        controller = controller,
                        sessionMaterialText = listOf(
                            session.resume,
                            session.jd,
                            projects.documents.joinToString(" ") { it.text },
                        ).filter(String::isNotBlank).joinToString("\n"),
                        onBack = { prepareSubPage = null },
                    )
                    return
                }
            }
            "knowledge" -> {
                localKnowledgeController?.let { controller ->
                    LocalKnowledgeScreen(
                        controller = controller,
                        onBack = { prepareSubPage = null },
                        remoteBaseUrl = session.remoteQuestionBaseUrl,
                        resumeText = session.resume,
                        jdText = session.jd,
                        questionBankCardController = questionBankCardController,
                    )
                    return
                }
            }
        }
    }

    val audioStatus = runtimeMessage(capture.assistAudioStatus(audioSource))
    fun beginAssist() {
        startNotices = startAssist(audioSource) ?: return
        if (startNotices.isEmpty()) page = "live"
    }

    val credentials = interview.credentials()
    val activeModelLabel = selectedTextModelLabel(credentials) ?: stringResource(R.string.status_not_configured)
    val activeLangLabel = stringResource(
        when (InterviewLanguageMode.fromWire(session.language)) {
            InterviewLanguageMode.ZH_CN -> R.string.bil_lang_mode_zh
            InterviewLanguageMode.EN_US -> R.string.bil_lang_mode_en
            InterviewLanguageMode.AUTO -> R.string.bil_lang_mode_auto
        },
    )
    val asrModeLabel = when (selectedSpeechRouteMode(credentials)) {
        SpeechRouteMode.LOCAL_ONLY -> stringResource(R.string.asr_option_local)
        SpeechRouteMode.SMART_HYBRID -> stringResource(R.string.speech_route_smart)
        SpeechRouteMode.DUAL_COMPARE -> stringResource(R.string.speech_route_dual)
        SpeechRouteMode.ONLINE_ONLY -> when (onlineSpeechProviderId(credentials)) {
            DOUBAO_ASR_ID -> stringResource(R.string.asr_option_doubao)
            QWEN_ASR_ID -> stringResource(R.string.asr_option_qwen)
            FUN_ASR_ID -> stringResource(R.string.asr_option_fun)
            TENCENT_ASR_ID -> stringResource(R.string.asr_option_tencent)
            else -> "DeepSeek ASR"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Top header bar (01-home)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = palette.inkPrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Surface(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable {
                        settingsInitialTabName = ModelConfigDomainTab.TEXT.name
                        showSettings = true
                    },
                shape = RoundedCornerShape(999.dp),
                color = palette.surfaceCard,
                border = BorderStroke(1.dp, palette.borderHairline),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SchemeBSettingsIcon(tint = palette.accentIris, size = 16.dp)
                    Text(
                        text = stringResource(if (updateReminder) R.string.nav_settings_update else R.string.nav_settings),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    if (updateReminder) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(palette.semanticDanger, CircleShape),
                        )
                    }
                }
            }
        }

        // Primary 3-tab segmented control
        SchemeBSegmentedControl(
            options = listOf(
                "prepare" to stringResource(R.string.tab_prepare),
                "live" to stringResource(R.string.tab_live),
                "history" to stringResource(R.string.tab_history),
            ),
            selected = page,
            onSelect = { page = it },
        )

        when (page) {
            "prepare" -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Single Hero Start Card (01-home: only ONE primary start CTA)
                    SchemeBCard {
                        val speechRoute = selectedSpeechRouteMode(credentials)
                        val speechReady = when (speechRoute) {
                            SpeechRouteMode.LOCAL_ONLY -> offlineModelInstalled
                            SpeechRouteMode.ONLINE_ONLY -> onlineAsrConfigurationError(credentials) == null
                            SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE ->
                                offlineModelInstalled || onlineAsrConfigurationError(credentials) == null
                        }
                        val readyForAssist = captureSetupReady && speechReady
                        when {
                            session.autoAssist -> SchemeBStatusPill(
                                label = stringResource(R.string.ui_b_home_live_active_badge),
                                tone = SchemeBStatusTone.IRIS,
                                icon = { c -> SchemeBWaveformIcon(c, 14.dp) },
                            )
                            readyForAssist -> SchemeBStatusPill(
                                label = stringResource(R.string.ui_b_home_ready_badge),
                                tone = SchemeBStatusTone.SUCCESS,
                                icon = { c -> SchemeBCheckIcon(c, 14.dp) },
                            )
                            else -> SchemeBStatusPill(
                                label = stringResource(R.string.ui_b_home_setup_needed_badge),
                                tone = SchemeBStatusTone.WARNING,
                                icon = { c -> SchemeBAlertTriangleIcon(c, 14.dp) },
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = stringResource(R.string.ui_b_home_live_title),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = palette.inkPrimary,
                            )
                            Text(
                                text = stringResource(R.string.ui_b_home_live_meta, activeModelLabel, activeLangLabel),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                            )
                            Text(
                                text = audioStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkMuted,
                            )
                        }

                        SchemeBPrimaryButton(
                            text = stringResource(
                                when {
                                    session.autoAssist -> R.string.action_view_live_assist
                                    assistStarting -> R.string.action_starting_assist
                                    else -> R.string.action_start_assist
                                },
                            ),
                            enabled = !assistStarting,
                            leadingIcon = { c -> SchemeBWaveformIcon(c, 18.dp) },
                            onClick = { if (session.autoAssist) page = "live" else beginAssist() },
                        )

                        if (assistStartError.isNotBlank()) {
                            Text(
                                text = runtimeMessage(assistStartError),
                                color = palette.semanticDangerInk,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            TextButton(
                                onClick = {
                                    interview.preview()
                                    page = "live"
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_b_home_offline_preview_link),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.accentIris,
                                )
                            }
                        }
                    }

                    // Standalone Mock Interview Entry Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = openMockInterview),
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surfaceCard,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                                modifier = Modifier.size(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    SchemeBPracticeIcon(tint = palette.accentIris, size = 20.dp)
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.mock_interview_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.ui_b_home_mock_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            SchemeBChevronRightIcon(tint = palette.accentIris, size = 20.dp)
                        }
                    }

                    // Screenshot Q&A Entry Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = openScreenshotQa),
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surfaceCard,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                                modifier = Modifier.size(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    SchemeBPracticeIcon(tint = palette.accentIris, size = 20.dp)
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.screenshot_qa_entry_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.screenshot_qa_entry_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            SchemeBChevronRightIcon(tint = palette.accentIris, size = 20.dp)
                        }
                    }

                    // Job Analysis Entry Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = openJobAnalysis),
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surfaceCard,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                                modifier = Modifier.size(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    SchemeBPracticeIcon(tint = palette.accentIris, size = 20.dp)
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.job_analysis_entry_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.job_analysis_entry_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            SchemeBChevronRightIcon(tint = palette.accentIris, size = 20.dp)
                        }
                    }

                    // Wrong-Question Book Entry Card
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = openStudyBook),
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surfaceCard,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 68.dp)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                                modifier = Modifier.size(42.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    SchemeBPracticeIcon(tint = palette.accentIris, size = 20.dp)
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.study_book_entry_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.study_book_entry_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            SchemeBChevronRightIcon(tint = palette.accentIris, size = 20.dp)
                        }
                    }

                    // Converged 4 Secondary Navigation Entries
                    val selectedResumeName = session.resumes.firstOrNull { it.id == session.selectedResumeId }?.name
                    val materialsSubtitle = if (selectedResumeName != null) {
                        stringResource(R.string.ui_b_nav_materials_summary, selectedResumeName)
                    } else if (session.jd.isNotBlank() || projects.documents.isNotEmpty()) {
                        stringResource(R.string.ui_b_nav_materials_summary, stringResource(R.string.ui_b_materials_jd_card_title))
                    } else {
                        stringResource(R.string.ui_b_nav_materials_empty)
                    }

                    SchemeBCard(title = stringResource(R.string.ui_b_home_group_prepare)) {
                        SchemeBNavigationRow(
                            title = stringResource(R.string.ui_b_nav_materials_title),
                            subtitle = materialsSubtitle,
                            onClick = { prepareSubPage = "materials" },
                            showDividerBelow = true,
                        )
                        SchemeBNavigationRow(
                            title = stringResource(R.string.ui_b_nav_capture_title),
                            subtitle = if (phoneSource == "EMBEDDED_ADB") {
                                stringResource(R.string.ui_b_nav_capture_adb_hint)
                            } else {
                                runtimeMessage(shizukuStatus())
                            },
                            onClick = { prepareSubPage = "capture" },
                            showDividerBelow = true,
                        )
                        SchemeBNavigationRow(
                            title = stringResource(R.string.ui_b_nav_language_title),
                            subtitle = stringResource(R.string.ui_b_nav_language_summary, activeLangLabel),
                            onClick = { prepareSubPage = "language_link" },
                            showDividerBelow = true,
                        )
                        if (localKnowledgeController != null) {
                            val knowledgeState by localKnowledgeController.state.collectAsState()
                            SchemeBNavigationRow(
                                title = stringResource(R.string.local_kb_nav_title),
                                subtitle = if (knowledgeState.libraries.isEmpty()) {
                                    stringResource(R.string.local_kb_nav_summary_empty)
                                } else {
                                    stringResource(
                                        R.string.local_kb_nav_summary,
                                        knowledgeState.selectedActiveLibraryCount,
                                        knowledgeState.totalDocumentCount,
                                    )
                                },
                                onClick = { prepareSubPage = "knowledge" },
                                showDividerBelow = true,
                            )
                        }
                        if (vocabularyController != null) {
                            val vocabState by vocabularyController.state.collectAsState()
                            SchemeBNavigationRow(
                                title = stringResource(R.string.tech_vocab_nav_title),
                                subtitle = if (vocabState.pendingCandidateCount > 0) {
                                    stringResource(R.string.tech_vocab_nav_summary_pending, vocabState.pendingCandidateCount)
                                } else {
                                    stringResource(R.string.tech_vocab_nav_summary)
                                },
                                onClick = { prepareSubPage = "vocabulary" },
                                showDividerBelow = true,
                            )
                        }
                        SchemeBNavigationRow(
                            title = stringResource(R.string.ui_b_nav_models_title),
                            subtitle = stringResource(R.string.ui_b_nav_models_summary, activeModelLabel, asrModeLabel),
                            onClick = {
                                settingsInitialTabName = ModelConfigDomainTab.TEXT.name
                                showSettings = true
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        TextButton(onClick = openSetup, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(
                                text = stringResource(R.string.action_setup_guide),
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.inkSecondary,
                            )
                        }
                    }

                    if (session.notice.isNotBlank()) {
                        NoticeSurface(runtimeMessage(session.notice))
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            "live" -> {
                SchemeBLiveTabContent(
                    session = session,
                    capture = capture,
                    transcript = transcript,
                    interview = interview,
                    audioSource = audioSource,
                    audioStatus = audioStatus,
                    overlayEnabled = overlayEnabled,
                    overlayError = overlayError,
                    assistStarting = assistStarting,
                    assistStartError = assistStartError,
                    isLocalAsr = selectedSpeechProvider(credentials) == LOCAL_ASR_ID,
                    showDetails = showDetails,
                    onToggleDetails = { showDetails = !showDetails },
                    beginAssist = ::beginAssist,
                    pauseAssist = pauseAssist,
                    stopAnswer = stopAnswer,
                    stopCapture = stopCapture,
                    stopAssist = stopAssist,
                    changeLanguage = changeLanguage,
                    toggleOverlay = toggleOverlay,
                    showOverlay = showOverlay,
                    onStoppedToHome = { page = "home" },
                    studyBookController = studyBookController,
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                if (historyController != null) {
                    HistoryTabContent(
                        historyController = historyController,
                        liveSessionBusy = session.generating || session.autoAssist,
                        onStartNewLiveSession = {
                            interview.setAutoAssist(false)
                            interview.resetInterview()
                        },
                        onOpenSession = { selectedHistorySessionId = it },
                        onOpenSettings = { showHistorySettings = true },
                        noticeText = session.notice,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        SchemeBCard(
                            title = stringResource(R.string.section_history_title),
                            subtitle = stringResource(R.string.section_history_subtitle),
                        ) {
                            Text(
                                text = stringResource(R.string.placeholder_no_history),
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.inkSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SchemeBLiveTabContent(
    session: InterviewState,
    capture: CaptureState,
    transcript: TranscriptState,
    interview: InterviewViewModel,
    audioSource: String,
    audioStatus: String,
    overlayEnabled: Boolean,
    overlayError: String?,
    assistStarting: Boolean,
    assistStartError: String,
    isLocalAsr: Boolean,
    showDetails: Boolean,
    onToggleDetails: () -> Unit,
    beginAssist: () -> Unit,
    pauseAssist: () -> Unit,
    stopAnswer: () -> Unit,
    stopCapture: () -> Unit,
    stopAssist: () -> Boolean,
    changeLanguage: (String) -> Unit,
    toggleOverlay: () -> Unit,
    showOverlay: () -> Unit,
    onStoppedToHome: () -> Unit = {},
    studyBookController: StudyBookController? = null,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val uiContext = LocalContext.current
    val localMicPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        interview.setLocalMicTriggerEnabled(true)
    }
    val scope = rememberCoroutineScope()
    val answerScrollState = rememberScrollState()

    // Non-stealing scroll tracker:
    // If user scrolls up while answer streams, DO NOT force-scroll to bottom;
    // show a 48dp floating "New content · Jump to latest" pill instead.
    val isAtBottom by remember {
        derivedStateOf {
            answerScrollState.maxValue == 0 || (answerScrollState.maxValue - answerScrollState.value) <= 48
        }
    }
    var autoFollowEnabled by remember { mutableStateOf(true) }
    var hasUnseenUpdate by remember { mutableStateOf(false) }
    var lastObservedLength by remember { mutableIntStateOf(session.answer.length) }

    LaunchedEffect(answerScrollState.value, answerScrollState.maxValue, answerScrollState.isScrollInProgress) {
        if (isAtBottom) {
            autoFollowEnabled = true
            hasUnseenUpdate = false
        } else if (answerScrollState.isScrollInProgress) {
            autoFollowEnabled = false
        }
    }

    LaunchedEffect(session.answer.length, session.activeQuestion) {
        val currentLen = session.answer.length
        if (currentLen == 0) {
            lastObservedLength = 0
            hasUnseenUpdate = false
            autoFollowEnabled = true
        } else if (currentLen > lastObservedLength) {
            lastObservedLength = currentLen
            if (autoFollowEnabled) {
                answerScrollState.scrollTo(answerScrollState.maxValue)
            } else {
                hasUnseenUpdate = true
            }
        } else {
            lastObservedLength = currentLen
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val liveContext = LocalContext.current
        val liveDiagnostics = (liveContext.applicationContext as? InterviewApplication)?.liveDiagnostics
        var showsDiagnosticsIndicator by remember { mutableStateOf(liveDiagnostics?.isRecording() == true) }
        LaunchedEffect(liveDiagnostics) {
            while (true) {
                delay(500)
                showsDiagnosticsIndicator = liveDiagnostics?.isRecording() == true
            }
        }
        if (showsDiagnosticsIndicator) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = palette.semanticDangerBg,
                border = BorderStroke(1.dp, palette.semanticDangerBorder),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "● " + stringResource(R.string.diag_rec_active),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.semanticDanger,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            scope.launch {
                                val succeeded = withContext(Dispatchers.IO) {
                                    liveDiagnostics?.let { runCatching { it.stop("live_page_stop") }.isSuccess } ?: false
                                }
                                val snapshot = liveDiagnostics?.snapshot()
                                showsDiagnosticsIndicator = snapshot?.recording == true
                                val ok = succeeded && snapshot != null && !snapshot.recording &&
                                    (snapshot.exportReady || snapshot.finalizing)
                                if (!ok) {
                                    Toast.makeText(liveContext, liveContext.getString(R.string.diag_rec_stop_failed), Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.diag_rec_stop)) }
                }
            }
        }
        val speechRouteState by SpeechRouteRuntime.state.collectAsState()
        if (speechRouteState.mode == SpeechRouteMode.SMART_HYBRID || speechRouteState.mode == SpeechRouteMode.DUAL_COMPARE ||
            speechRouteState.fallbackNotice.isNotBlank()) {
            val latestComparison = speechRouteState.comparisons.lastOrNull()
            SchemeBCard(
                title = stringResource(R.string.speech_route_live_title),
                subtitle = speechRouteState.providerLabel.ifBlank {
                    stringResource(when (speechRouteState.mode) {
                        SpeechRouteMode.SMART_HYBRID -> R.string.speech_route_smart
                        SpeechRouteMode.DUAL_COMPARE -> R.string.speech_route_dual
                        SpeechRouteMode.LOCAL_ONLY -> R.string.speech_route_local
                        SpeechRouteMode.ONLINE_ONLY -> R.string.speech_route_online
                    })
                },
            ) {
                if (speechRouteState.fallbackNotice.isNotBlank()) {
                    Text(
                        text = speechRouteState.fallbackNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                    )
                }
                if (latestComparison != null) {
                    Text(
                        text = stringResource(R.string.speech_route_local_label) + "：" + latestComparison.localText.ifBlank { "—" },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    if (latestComparison.onlineText.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.speech_route_online_label) + "：" + latestComparison.onlineText,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Text(
                        text = stringResource(R.string.speech_route_selected_label) + "：" +
                            latestComparison.selectedText.ifBlank { "—" } +
                            if (latestComparison.notice.isNotBlank()) " · " + latestComparison.notice else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                } else if (speechRouteState.fallbackNotice.isBlank()) {
                    Text(
                        text = runtimeMessage(transcript.status),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                }
            }
        }

        // 1. Parallel 3-Pipeline Status Row (triple-encoded: icon + text + solid/dashed border)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Capture pipeline status
            when {
                session.autoAssist && capture.running -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_listening),
                    tone = SchemeBStatusTone.IRIS,
                    icon = { c -> SchemeBWaveformIcon(c, 14.dp) },
                )
                capture.running -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_capture_paused),
                    tone = SchemeBStatusTone.MUTED_DASHED,
                    icon = { c -> SchemeBPauseBarsIcon(c, 13.dp) },
                )
                else -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_capture_idle),
                    tone = SchemeBStatusTone.MUTED_DASHED,
                    icon = { c -> SchemeBPauseBarsIcon(c, 13.dp) },
                )
            }

            // ASR pipeline status
            when {
                transcript.active -> SchemeBStatusPill(
                    label = stringResource(if (isLocalAsr) R.string.ui_b_live_pill_asr_offline else R.string.ui_b_live_pill_asr_online),
                    tone = SchemeBStatusTone.SUCCESS,
                    icon = { c -> SchemeBTextLinesIcon(c, 14.dp) },
                )
                else -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_asr_paused),
                    tone = SchemeBStatusTone.MUTED_DASHED,
                    icon = { c -> SchemeBPauseBarsIcon(c, 13.dp) },
                )
            }

            // AI Generation pipeline status
            when {
                session.generating -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_ai_generating),
                    tone = SchemeBStatusTone.WARNING,
                    icon = { c -> SchemeBSpinnerArcIcon(c, 14.dp) },
                )
                session.answerError.isNotBlank() -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_ai_error),
                    tone = SchemeBStatusTone.DANGER,
                    icon = { c -> SchemeBAlertTriangleIcon(c, 14.dp) },
                )
                else -> SchemeBStatusPill(
                    label = stringResource(R.string.ui_b_live_pill_ai_ready),
                    tone = SchemeBStatusTone.SUCCESS,
                    icon = { c -> SchemeBCheckIcon(c, 14.dp) },
                )
            }
        }

        if (session.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED ||
            session.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
        ) {
            LiveHistorySaveAlertCard(
                session = session,
                onRetry = { interview.retryUnsavedHistorySaves() },
            )
        }

        if (session.notice.isNotBlank()) {
            NoticeSurface(runtimeMessage(session.notice))
        }

        if (session.droppedTranscriptEntryCount > 0) {
            LiveTranscriptOverflowBannerCard(session = session)
        }

        // 2. Scrollable Answer Card (occupies remaining height; never pushes bottom action bar off-screen)
        Surface(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = palette.surfaceCard,
            border = BorderStroke(
                1.dp,
                if (session.answerError.isNotBlank()) palette.semanticDangerBorder else palette.borderHairline,
            ),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(answerScrollState)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    var showRawQuestion by rememberSaveable(session.activeQuestion) { mutableStateOf(false) }
                    val cleanActiveQuestion = session.activeQuestion.substringAfterLast("\nQuestion: ").trim()
                    val displayedQuestion = if (session.showingOfflinePreview) {
                        stringResource(R.string.offline_preview_question)
                    } else {
                        cleanActiveQuestion.ifBlank {
                            interview.correctedFinalized(transcript).lastOrNull()
                                ?: transcript.finalized.lastOrNull()
                                ?: stringResource(R.string.placeholder_waiting_question)
                        }
                    }
                    val liveFavoriteQuestion = if (session.showingOfflinePreview) {
                        ""
                    } else {
                        cleanActiveQuestion.ifBlank {
                            interview.correctedFinalized(transcript).lastOrNull()
                                ?: transcript.finalized.lastOrNull()
                                ?: ""
                        }
                    }
                    Text(
                        text = stringResource(R.string.label_current_question_prefix, displayedQuestion),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.inkPrimary,
                    )
                    if (!session.showingOfflinePreview && (session.autoAssist || session.activeQuestion.isNotBlank())) {
                        val phaseText = stringResource(
                            when (session.oralStatus) {
                                OralQuestionStatus.LISTENING -> R.string.overlay_phase_listening
                                OralQuestionStatus.NEEDS_DETAIL -> R.string.overlay_phase_needs_detail
                                OralQuestionStatus.ANSWERING -> R.string.overlay_phase_answering
                                OralQuestionStatus.COMPLETED -> R.string.overlay_phase_completed
                                OralQuestionStatus.FAILED -> R.string.overlay_phase_failed
                                OralQuestionStatus.SUPERSEDED -> R.string.overlay_phase_completed
                                OralQuestionStatus.SKIPPED -> R.string.overlay_phase_skipped
                            },
                        )
                        val detailSuffix = session.activeQuestionNeedsDetail.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        Text(
                            text = phaseText + detailSuffix,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (session.oralStatus == OralQuestionStatus.NEEDS_DETAIL) palette.semanticDangerInk else palette.accentIris,
                        )
                    }
                    if (session.activeQuestionTranslation.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = palette.accentIrisSoft,
                            border = BorderStroke(1.dp, palette.accentIrisBorder),
                        ) {
                            Text(
                                text = stringResource(R.string.asr_bilingual_translation_inline, session.activeQuestionTranslation),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.accentIris,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }
                    if (!session.showingOfflinePreview && session.activeQuestionIsFollowUp) {
                        SchemeBStatusPill(
                            label = stringResource(R.string.asr_followup_context_badge),
                            tone = SchemeBStatusTone.IRIS,
                        )
                    }
                    if (!session.showingOfflinePreview && session.skippedSelfCandidates.isNotEmpty()) {
                        SkippedSelfRecoveryCard(
                            candidates = session.skippedSelfCandidates,
                            overflowCount = session.skippedSelfOverflowCount,
                            onConfirmItem = interview::confirmSkippedSelfQuestion,
                            onDismissItem = interview::dismissSkippedSelfQuestion,
                            onDismissAll = interview::dismissAllSkippedSelfQuestions,
                        )
                    }
                    val hasRawDiff = !session.showingOfflinePreview &&
                        session.activeQuestionRaw.isNotBlank() &&
                        session.activeQuestionRaw != cleanActiveQuestion
                    if (hasRawDiff) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable { showRawQuestion = !showRawQuestion },
                                shape = RoundedCornerShape(999.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (showRawQuestion) R.string.asr_hide_raw_transcript
                                        else R.string.asr_view_raw_transcript,
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accentIris,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                            if (showRawQuestion) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = palette.surfaceSubtle,
                                    border = BorderStroke(1.dp, palette.borderHairline),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.asr_raw_transcript_inline, session.activeQuestionRaw),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                        if (session.activeQuestionCorrections.isNotEmpty()) {
                                            val diffText = session.activeQuestionCorrections.joinToString(" · ") {
                                                "${it.original} → ${it.replacement}"
                                            }
                                            Text(
                                                text = stringResource(R.string.asr_correction_spans_label, diffText),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = palette.accentIris,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.label_status_prefix, runtimeMessage(session.answerStatus)),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (session.answerError.isNotBlank()) palette.semanticDangerInk else palette.accentIris,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )

                    when (session.liveHistorySaveStatus) {
                        LiveHistorySaveStatus.SAVED -> Text(
                            text = stringResource(R.string.history_live_status_saved),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkSecondary,
                        )
                        LiveHistorySaveStatus.PRIVACY_SKIPPED -> Text(
                            text = stringResource(R.string.history_live_status_not_recorded),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkMuted,
                        )
                        else -> Unit
                    }

                    if (session.remoteQuestionStatus.isNotBlank()) {
                        Text(
                            text = runtimeMessage(session.remoteQuestionStatus),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }

                    if (session.localKnowledgeStatus.isNotBlank()) {
                        Text(
                            text = session.localKnowledgeStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }

                    if (session.generating) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.accentIris,
                            trackColor = palette.surfaceTrack,
                        )
                    }

                    val isBilingualAnswerView = (
                        session.activeAnswerEffectiveLanguage == "en-US" ||
                            session.answerChinese.isNotBlank() ||
                            session.answerShortChinese.isNotBlank()
                        ) && (
                        session.answer.isNotBlank() ||
                            session.answerShort.isNotBlank() ||
                            session.generating ||
                            session.answerChinese.isNotBlank() ||
                            session.answerTranslationStatus == BilingualTranslationStatus.STREAMING ||
                            session.answerTranslationStatus == BilingualTranslationStatus.FAILED
                        )
                    val showingFullAnswer = session.showFullAnswer
                    val visibleShortAnswer = session.answerShort.ifBlank { session.answer }
                    if (isBilingualAnswerView) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SchemeBStatusPill(
                                label = stringResource(R.string.bil_badge_english_answer),
                                tone = SchemeBStatusTone.IRIS,
                            )
                            val styleLabelRes = when (session.englishSpokenStyle) {
                                EnglishSpokenStyle.SIMPLE_SPOKEN -> R.string.bil_style_simple_spoken
                                EnglishSpokenStyle.NATURAL -> R.string.bil_style_natural
                                EnglishSpokenStyle.PROFESSIONAL -> R.string.bil_style_professional
                            }
                            SchemeBStatusPill(
                                label = stringResource(styleLabelRes),
                                tone = SchemeBStatusTone.MUTED_DASHED,
                            )
                        }
                        Text(
                            text = stringResource(
                                if (showingFullAnswer) R.string.bil_section_full_english_answer
                                else R.string.bil_section_short_english_answer,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accentIris,
                        )
                    }

                    SchemeBFormattedAnswer(
                        text = when {
                            showingFullAnswer -> session.answer
                            isBilingualAnswerView -> visibleShortAnswer
                            else -> visibleShortAnswer
                        },
                        placeholder = stringResource(R.string.placeholder_answer_empty),
                    )

                    if (isBilingualAnswerView && !showingFullAnswer) {
                        val shortChinese = session.answerShortChinese.ifBlank {
                            if (session.answerShortChinese.isBlank() && session.answerChinese.isNotBlank()) session.answerChinese else ""
                        }
                        if (shortChinese.isNotBlank()) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = palette.surfaceSubtle,
                                border = BorderStroke(1.dp, palette.borderHairline),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.bil_section_short_chinese_answer),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.accentIris,
                                    )
                                    SchemeBFormattedAnswer(text = shortChinese)
                                }
                            }
                        }
                    }

                    if (isBilingualAnswerView && showingFullAnswer) {
                        BilingualChineseReferenceCard(
                            chineseAnswer = session.answerChinese,
                            status = session.answerTranslationStatus,
                            errorDetail = session.answerTranslationError,
                        )
                    }

                    if (session.answer.isNotBlank()) {
                        SchemeBSecondaryButton(
                            text = stringResource(
                                if (showingFullAnswer) R.string.bil_action_collapse_full_answer
                                else R.string.bil_action_show_full_answer,
                            ),
                            onClick = interview::toggleFullAnswer,
                            modifier = Modifier.fillMaxWidth(),
                            irisTint = !showingFullAnswer,
                        )
                    }

                    if (liveFavoriteQuestion.isNotBlank()) {
                        StudyFavoriteButton(
                            controller = studyBookController,
                            question = liveFavoriteQuestion,
                            answer = session.answer.ifBlank { session.answerShort },
                            sourceType = StudySourceType.LIVE,
                            sourceId = session.activeQuestionId?.let { id ->
                                "live-$id-r${session.activeQuestionRevision}"
                            } ?: "live-${StudyBookPolicy.questionFingerprint(liveFavoriteQuestion)}",
                            sourceTitle = stringResource(R.string.study_book_source_live_title),
                        )
                    }

                    SchemeBSecondaryButton(
                        text = stringResource(R.string.live_trigger_immediate_answer),
                        enabled = !session.generating,
                        irisTint = true,
                        onClick = interview::triggerImmediateAnswer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    )
                    if (session.spokenTriggerMode != SpokenTriggerMode.AUTO && session.localMicTriggerStatus.isNotBlank()) {
                        Text(
                            text = session.localMicTriggerStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    if (session.spokenTriggerStatus.isNotBlank()) {
                        Text(
                            text = session.spokenTriggerStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }

                    if (session.remoteQuestionSources.isNotEmpty()) {
                        HorizontalDivider(color = palette.borderHairline)
                        Text(
                            text = stringResource(R.string.label_remote_sources),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.inkSecondary,
                        )
                        session.remoteQuestionSources.forEach { source ->
                            Text(
                                text = "${source.title} · ${source.path}",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkMuted,
                            )
                        }
                    }

                    if (session.localKnowledgeSources.isNotEmpty()) {
                        HorizontalDivider(color = palette.borderHairline)
                        Text(
                            text = stringResource(R.string.local_kb_live_sources_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.inkSecondary,
                        )
                        localKnowledgeSourceDisplayEntries(session.localKnowledgeSources).forEach { label ->
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkMuted,
                            )
                        }
                    }

                    if (session.queuedQuestions > 0) {
                        Text(
                            text = stringResource(R.string.status_queued_questions, session.queuedQuestions),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                        )
                    }

                    if (session.answerError.isNotBlank()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = palette.semanticDangerBg,
                            border = BorderStroke(1.dp, palette.semanticDangerBorder),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.ui_b_live_error_preserved_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.semanticDangerInk,
                                )
                                SchemeBDangerButton(
                                    text = stringResource(R.string.action_retry_question),
                                    onClick = interview::retryAnswer,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }

                    // Expandable transcript, audio meter, language & manual question drawer inside scroll
                    HorizontalDivider(color = palette.borderHairline)
                    TextButton(
                        onClick = onToggleDetails,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (showDetails) R.string.action_collapse_transcript_input
                                else R.string.action_expand_transcript_input,
                            ),
                            color = palette.accentIris,
                        )
                    }

                    if (showDetails) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            color = palette.surfaceSubtle,
                            border = BorderStroke(1.dp, palette.borderHairline),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = runtimeMessage(capture.message),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                                LinearProgressIndicator(
                                    progress = { (capture.level / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = palette.accentIris,
                                    trackColor = palette.surfaceTrack,
                                )
                                Text(
                                    text = stringResource(R.string.hint_start_assist_billing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                )
                                Text(
                                    text = stringResource(R.string.bil_lang_mode_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.inkSecondary,
                                )
                                SchemeBSegmentedControl(
                                    options = listOf(
                                        InterviewLanguageMode.ZH_CN.wireValue to stringResource(R.string.bil_lang_mode_zh),
                                        InterviewLanguageMode.EN_US.wireValue to stringResource(R.string.bil_lang_mode_en),
                                        InterviewLanguageMode.AUTO.wireValue to stringResource(R.string.bil_lang_mode_auto),
                                    ),
                                    selected = InterviewLanguageMode.fromWire(session.language).wireValue,
                                    enabled = !assistStarting,
                                    onSelect = changeLanguage,
                                )
                                Text(
                                    text = stringResource(R.string.bil_spoken_style_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.inkSecondary,
                                )
                                SchemeBSegmentedControl(
                                    options = listOf(
                                        EnglishSpokenStyle.SIMPLE_SPOKEN.wireValue to stringResource(R.string.bil_style_simple_spoken),
                                        EnglishSpokenStyle.NATURAL.wireValue to stringResource(R.string.bil_style_natural),
                                        EnglishSpokenStyle.PROFESSIONAL.wireValue to stringResource(R.string.bil_style_professional),
                                    ),
                                    selected = session.englishSpokenStyle.wireValue,
                                    enabled = true,
                                    onSelect = { wire -> interview.setEnglishSpokenStyle(EnglishSpokenStyle.fromWire(wire)) },
                                )
                                if (capture.running) {
                                    SchemeBDangerButton(
                                        text = stringResource(R.string.action_stop_capture_and_assist),
                                        onClick = stopCapture,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        interview.preview()
                                        showOverlay()
                                    },
                                    enabled = !session.generating,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.action_offline_preview_overlay))
                                }

                                HorizontalDivider(color = palette.borderHairline)
                                Text(
                                    text = "${stringResource(R.string.section_heard_questions_title)} · ${runtimeMessage(transcript.status)}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.inkPrimary,
                                )
                                val recentFinals = transcript.finalized.takeLast(3)
                                val recentSpeakers = if (transcript.finalizedSpeakers.size == transcript.finalized.size) {
                                    transcript.finalizedSpeakers.takeLast(3)
                                } else {
                                    List(recentFinals.size) { SpeakerIdentity.UNCERTAIN }
                                }
                                val voiceprintEnrolled = interview.voiceprint().isEnrolled()
                                val selfTag = stringResource(R.string.voiceprint_speaker_self)
                                val otherTag = stringResource(R.string.voiceprint_speaker_other)
                                val uncertainTag = stringResource(R.string.voiceprint_speaker_uncertain)
                                val latest = if (voiceprintEnrolled) {
                                    recentFinals.zip(recentSpeakers).joinToString("\n") { (line, speaker) ->
                                        val tag = when (speaker) {
                                            SpeakerIdentity.SELF -> "[$selfTag]"
                                            SpeakerIdentity.OTHER -> "[$otherTag]"
                                            SpeakerIdentity.UNCERTAIN -> "[$uncertainTag]"
                                        }
                                        "$tag $line"
                                    }
                                } else {
                                    recentFinals.joinToString("\n")
                                }
                                val corrected = interview.correctedFinalized(transcript).takeLast(3).joinToString("\n")
                                Text(
                                    text = stringResource(R.string.label_raw_transcript),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.inkSecondary,
                                )
                                Text(
                                    text = latest.ifBlank { stringResource(R.string.placeholder_waiting_transcript) },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.inkPrimary,
                                )
                                if (corrected.isNotBlank() && corrected != latest) {
                                    Text(
                                        text = stringResource(R.string.label_corrected_transcript),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.accentIris,
                                    )
                                    Text(corrected, style = MaterialTheme.typography.bodyMedium, color = palette.inkPrimary)
                                    val spans = interview.recentCorrectionSpans(transcript)
                                    if (spans.isNotEmpty()) {
                                        Text(
                                            text = stringResource(
                                                R.string.asr_correction_spans_label,
                                                spans.joinToString(" · ") { "${it.original} → ${it.replacement}" },
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.accentIris,
                                        )
                                    }
                                }
                                if (transcript.partial.isNotBlank()) {
                                    Text(
                                        text = transcript.partial,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.inkSecondary,
                                    )
                                }

                                HorizontalDivider(color = palette.borderHairline)
                                Text(
                                    text = stringResource(R.string.live_trigger_section_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.inkPrimary,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SpokenTriggerMode.entries.forEach { mode ->
                                        val selected = session.spokenTriggerMode == mode
                                        Surface(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { interview.setSpokenTriggerMode(mode) },
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (selected) palette.accentIrisSoft else palette.surfaceCard,
                                            border = BorderStroke(
                                                1.dp,
                                                if (selected) palette.accentIrisBorder else palette.borderHairline,
                                            ),
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    when (mode) {
                                                        SpokenTriggerMode.AUTO -> R.string.live_trigger_mode_auto
                                                        SpokenTriggerMode.SPOKEN_TRIGGER -> R.string.live_trigger_mode_spoken
                                                        SpokenTriggerMode.HYBRID -> R.string.live_trigger_mode_hybrid
                                                    },
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) palette.accentIris else palette.inkPrimary,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                            )
                                        }
                                    }
                                }
                                var triggerWordsDraft by rememberSaveable(session.spokenTriggerMode) {
                                    mutableStateOf(SpokenTriggerWords.format(session.spokenTriggerWords))
                                }
                                OutlinedTextField(
                                    value = triggerWordsDraft,
                                    onValueChange = {
                                        triggerWordsDraft = it
                                        interview.setSpokenTriggerWords(it)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.live_trigger_words_label)) },
                                    singleLine = true,
                                    enabled = session.spokenTriggerMode != SpokenTriggerMode.AUTO,
                                )
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            if (session.localMicTriggerConsent) {
                                                interview.setLocalMicTriggerEnabled(false)
                                            } else if (uiContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                                                PackageManager.PERMISSION_GRANTED) {
                                                interview.setLocalMicTriggerEnabled(true)
                                            } else {
                                                localMicPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            }
                                        },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (session.localMicTriggerConsent) palette.accentIrisSoft else palette.surfaceCard,
                                    border = BorderStroke(1.dp, palette.borderHairline),
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (session.localMicTriggerConsent) R.string.live_trigger_local_mic_on
                                            else R.string.live_trigger_local_mic_off,
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.inkPrimary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.live_trigger_local_mic_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.inkSecondary,
                                )
                                if (session.pendingTriggerQuestion.isNotBlank()) {
                                    Text(
                                        text = stringResource(R.string.live_trigger_pending_prefix) + session.pendingTriggerQuestion,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkPrimary,
                                    )
                                }

                                OutlinedTextField(
                                    value = session.question,
                                    onValueChange = interview::setQuestion,
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(stringResource(R.string.label_manual_question)) },
                                    minLines = 2,
                                    maxLines = 5,
                                )
                                SchemeBPrimaryButton(
                                    text = stringResource(R.string.action_submit_question),
                                    enabled = !session.generating,
                                    onClick = { interview.submit(transcript) },
                                )
                                SchemeBResponsiveTwoButtons(
                                    first = { mod ->
                                        SchemeBSecondaryButton(
                                            text = stringResource(R.string.action_answer_latest_transcript),
                                            enabled = !session.generating,
                                            onClick = { interview.submit(transcript, latestTranscript = true) },
                                            modifier = mod,
                                        )
                                    },
                                    second = { mod ->
                                        SchemeBSecondaryButton(
                                            text = stringResource(R.string.action_offline_preview_short),
                                            enabled = !session.generating,
                                            irisTint = true,
                                            onClick = interview::preview,
                                            modifier = mod,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    // Bottom spacer so floating jump pill never hides last lines
                    Spacer(modifier = Modifier.height(if (!autoFollowEnabled) 64.dp else 12.dp))
                }

                // Floating 48dp "New content · Jump to latest" pill when user scrolled up
                if (!autoFollowEnabled) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(palette.surfaceCard.copy(alpha = 0.94f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.ui_b_live_scroll_paused_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkSecondary,
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Button(
                            onClick = {
                                autoFollowEnabled = true
                                hasUnseenUpdate = false
                                scope.launch { answerScrollState.animateScrollTo(answerScrollState.maxValue) }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accentIris,
                                contentColor = Color.White,
                            ),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SchemeBArrowDownIcon(tint = Color.White, size = 15.dp)
                                Text(
                                    text = stringResource(R.string.ui_b_live_jump_to_latest),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Error / notice lines above pinned action bar
        if (assistStartError.isNotBlank()) {
            Text(
                text = runtimeMessage(assistStartError),
                color = palette.semanticDangerInk,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (overlayError != null) {
            Text(
                text = overlayError,
                color = palette.semanticDangerInk,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        // 3. Pinned Bottom 3-Action Bar (strictly distinguishes Pause capture / Stop generating / Close overlay)
        val pauseOrStartLabel = stringResource(
            when {
                session.autoAssist -> R.string.ui_b_live_action_pause_capture
                assistStarting -> R.string.action_cancel_start
                else -> R.string.action_start_assist
            },
        )
        val overlayLabel = stringResource(
            if (overlayEnabled) R.string.ui_b_live_action_close_overlay
            else R.string.ui_b_live_action_open_overlay,
        )

        val onStopAssistClick: () -> Unit = {
            stopAssist()
        }
        LaunchedEffect(session.stopAssistHomeEventId) {
            if (session.stopAssistHomeEventId > 0L) {
                interview.acknowledgeStopAssistHomeEvent()
                onStoppedToHome()
            }
        }

        if (shouldStackCompactActions()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SchemeBSecondaryButton(
                    text = pauseOrStartLabel,
                    irisTint = !session.autoAssist,
                    onClick = { if (session.autoAssist || assistStarting) pauseAssist() else beginAssist() },
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBDangerButton(
                    text = stringResource(R.string.ui_b_live_action_stop_generating),
                    enabled = session.generating,
                    onClick = stopAnswer,
                    leadingIcon = { c -> SchemeBStopSquareIcon(c, 13.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBDangerButton(
                    text = stringResource(R.string.ui_b_live_action_stop_assist),
                    onClick = onStopAssistClick,
                    leadingIcon = { c -> SchemeBStopSquareIcon(c, 13.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBSecondaryButton(
                    text = overlayLabel,
                    irisTint = overlayEnabled,
                    onClick = toggleOverlay,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SchemeBSecondaryButton(
                        text = pauseOrStartLabel,
                        irisTint = !session.autoAssist,
                        onClick = { if (session.autoAssist || assistStarting) pauseAssist() else beginAssist() },
                        modifier = Modifier.weight(1f),
                    )
                    SchemeBDangerButton(
                        text = stringResource(R.string.ui_b_live_action_stop_generating),
                        enabled = session.generating,
                        onClick = stopAnswer,
                        modifier = Modifier.weight(1f),
                    )
                    SchemeBSecondaryButton(
                        text = overlayLabel,
                        irisTint = overlayEnabled,
                        onClick = toggleOverlay,
                        modifier = Modifier.weight(1f),
                    )
                }
                SchemeBDangerButton(
                    text = stringResource(R.string.ui_b_live_action_stop_assist),
                    onClick = onStopAssistClick,
                    leadingIcon = { c -> SchemeBStopSquareIcon(c, 13.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun SkippedSelfRecoveryCard(
    candidates: List<SkippedSelfCandidate>,
    overflowCount: Int,
    onConfirmItem: (Long) -> Unit,
    onDismissItem: (Long) -> Unit,
    onDismissAll: () -> Unit,
) {
    val palette = schemeBColors()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val ordered = candidates.asReversed()
    val visibleItems = if (expanded || ordered.size <= 2) ordered else ordered.take(2)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.semanticWarningBg,
        border = BorderStroke(1.dp, palette.semanticWarningBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.voiceprint_skipped_self_list_title, candidates.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.semanticWarning,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismissAll,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(R.string.voiceprint_skipped_self_dismiss_all),
                        color = palette.inkSecondary,
                    )
                }
            }

            Text(
                text = stringResource(R.string.voiceprint_skipped_self_privacy_hint),
                style = MaterialTheme.typography.labelSmall,
                color = palette.inkSecondary,
            )

            if (overflowCount > 0) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp),
                    color = palette.semanticDangerBg,
                    border = BorderStroke(1.dp, palette.semanticDangerBorder),
                ) {
                    Text(
                        text = stringResource(
                            R.string.voiceprint_skipped_self_overflow_warning,
                            candidates.size,
                            QuestionQueue.MAX_SKIPPED_SELF_RECOVERY,
                            overflowCount,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.semanticDangerInk,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            visibleItems.forEachIndexed { idx, item ->
                if (idx > 0) {
                    HorizontalDivider(color = palette.borderHairline)
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = item.correctedText,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                    SchemeBResponsiveTwoButtons(
                        first = { mod ->
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.voiceprint_skipped_self_confirm),
                                irisTint = true,
                                onClick = { onConfirmItem(item.finalIndex) },
                                modifier = mod,
                            )
                        },
                        second = { mod ->
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.voiceprint_skipped_self_dismiss),
                                onClick = { onDismissItem(item.finalIndex) },
                                modifier = mod,
                            )
                        },
                    )
                }
            }

            if (ordered.size > 2) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (expanded) R.string.voiceprint_skipped_self_collapse_list
                            else R.string.voiceprint_skipped_self_expand_list,
                            ordered.size,
                        ),
                        color = palette.accentIris,
                    )
                }
            }
        }
    }
}

@Composable
private fun NoticeSurface(text: String) {
    val palette = schemeBColors()
    Surface(
        color = palette.accentIrisSoft,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, palette.accentIrisBorder),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(14.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = palette.inkPrimary,
        )
    }
}

@Composable
internal fun LiveHistorySaveAlertCard(
    session: InterviewState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val isRestoreBlocked = session.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED
    val count = session.unsavedHistoryTurnCount.coerceAtLeast(1)
    val transcriptOnlyFailed = !isRestoreBlocked &&
        session.unsavedTranscriptEntryCount > 0 &&
        session.unsavedTranscriptEntryCount == session.unsavedHistoryTurnCount
    val title = when {
        isRestoreBlocked -> stringResource(R.string.history_live_restore_blocked_title, count)
        transcriptOnlyFailed -> stringResource(R.string.history_live_transcript_save_failed_title, count)
        else -> stringResource(R.string.history_live_save_failed_title, count)
    }
    val body = when {
        !isRestoreBlocked -> stringResource(R.string.history_live_save_failed_body)
        session.unsavedHistoryCanRetrySave -> stringResource(R.string.history_live_restore_blocked_retry_save_body)
        else -> stringResource(R.string.history_live_restore_blocked_recover_only_body)
    }
    val actionLabel = when {
        !isRestoreBlocked -> stringResource(R.string.history_live_action_retry_save)
        session.unsavedHistoryCanRetrySave -> stringResource(R.string.history_live_action_retry_restore_and_save)
        else -> stringResource(R.string.history_action_retry_restore_recovery)
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(14.dp),
        color = palette.semanticDangerBg,
        border = BorderStroke(1.dp, palette.semanticDangerBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = palette.semanticDangerInk,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
            if (session.liveHistorySaveError.isNotBlank()) {
                Text(
                    text = session.liveHistorySaveError,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.semanticDangerInk,
                )
            }
            SchemeBSecondaryButton(
                text = actionLabel,
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun LiveTranscriptOverflowBannerCard(
    session: InterviewState,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val dropped = session.droppedTranscriptEntryCount.coerceAtLeast(1)
    val upstream = session.droppedUpstreamTranscriptCount
    val retryQueue = session.droppedRetryQueueTranscriptCount
    val localizedDetail = when {
        upstream > 0 && retryQueue > 0 -> stringResource(
            R.string.history_live_transcript_overflow_detail_mixed,
            TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS,
            HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION,
            upstream,
            retryQueue,
            dropped,
        )
        upstream > 0 -> stringResource(
            R.string.history_live_transcript_overflow_detail_upstream,
            TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS,
            upstream,
        )
        retryQueue > 0 -> stringResource(
            R.string.history_live_transcript_overflow_detail_retry_queue,
            HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION,
            retryQueue,
        )
        else -> session.transcriptOverflowWarning
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(14.dp),
        color = palette.semanticDangerBg,
        border = BorderStroke(1.dp, palette.semanticDangerBorder),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.history_live_transcript_overflow_title, dropped),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = palette.semanticDangerInk,
            )
            Text(
                text = stringResource(R.string.history_live_transcript_overflow_body),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
            if (localizedDetail.isNotBlank()) {
                Text(
                    text = localizedDetail,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.semanticDangerInk,
                )
            }
        }
    }
}

@Composable
internal fun BilingualChineseReferenceCard(
    chineseAnswer: String,
    status: BilingualTranslationStatus,
    errorDetail: String = "",
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.surfaceSubtle,
        border = BorderStroke(1.dp, palette.borderHairline),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.bil_section_chinese_reference),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkSecondary,
            )
            if (chineseAnswer.isNotBlank()) {
                SchemeBFormattedAnswer(text = chineseAnswer)
            }
            if (status == BilingualTranslationStatus.STREAMING) {
                Text(
                    text = stringResource(R.string.bil_translation_streaming),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accentIris,
                )
            } else if (status == BilingualTranslationStatus.FAILED) {
                Text(
                    text = stringResource(R.string.bil_translation_failed_non_blocking),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.inkMuted,
                )
                if (errorDetail.isNotBlank()) {
                    Text(
                        text = runtimeMessage(errorDetail),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.inkMuted,
                    )
                }
            }
        }
    }
}
