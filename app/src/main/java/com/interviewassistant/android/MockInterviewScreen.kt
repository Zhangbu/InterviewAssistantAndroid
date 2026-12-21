package com.interviewassistant.android

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure Jetpack Compose screen for the Mock Interview feature.
 *
 * All side effects (AI requests, local ASR microphone capture, file imports, clipboard copy,
 * persistence, and navigation) are delegated strictly through [onAction].
 */
@Composable
internal fun MockInterviewScreen(
    state: MockInterviewUiState,
    onAction: (MockInterviewAction) -> Unit,
    modifier: Modifier = Modifier,
    studyBookController: StudyBookController? = null,
    localKnowledgeController: LocalKnowledgeController? = null,
    questionBankCardController: QuestionBankCardController? = null,
) {
    val focusManager = LocalFocusManager.current
    var showEvaluateDialog by rememberSaveable { mutableStateOf(false) }
    var deleteSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var showQuestionBankCards by rememberSaveable { mutableStateOf(false) }
    val knowledgeLibraries = if (localKnowledgeController != null) {
        localKnowledgeController.state.collectAsState().value.libraries
    } else {
        emptyList()
    }

    val willEvaluate = state.canEvaluate
    if (showEvaluateDialog && state.stage == MockInterviewUiStage.ANSWERING && state.canFinishSession) {
        AlertDialog(
            onDismissRequest = { showEvaluateDialog = false },
            title = {
                Text(stringResource(
                    if (willEvaluate) R.string.mock_interview_dialog_evaluate_title
                    else R.string.mock_interview_dialog_finish_title,
                ))
            },
            text = {
                val body = when {
                    state.recording.isActive ->
                        stringResource(R.string.mock_interview_dialog_finish_recording_body)
                    willEvaluate && state.unansweredCount > 0 -> stringResource(
                        R.string.mock_interview_dialog_evaluate_partial_body,
                        state.answeredCount,
                        state.questions.size,
                        state.unansweredCount,
                    )
                    willEvaluate -> stringResource(
                        R.string.mock_interview_dialog_evaluate_all_body,
                        state.questions.size,
                    )
                    !state.settings.textProviderReady ->
                        stringResource(R.string.mock_interview_dialog_finish_provider_body)
                    state.answeredCount == 0 ->
                        stringResource(R.string.mock_interview_dialog_finish_empty_body)
                    else -> stringResource(
                        R.string.mock_interview_dialog_finish_partial_body,
                        state.answeredCount,
                        state.unansweredCount,
                    )
                }
                Text(body, style = MaterialTheme.typography.bodyMedium)
            },
            confirmButton = {
                Button(
                    onClick = {
                        showEvaluateDialog = false
                        focusManager.clearFocus()
                        onAction(MockInterviewAction.RequestEvaluateAnswers)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(
                        if (willEvaluate) R.string.mock_interview_action_confirm_evaluate
                        else R.string.mock_interview_action_confirm_finish,
                    ))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showEvaluateDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_cancel))
                }
            },
        )
    }

    deleteSessionId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { deleteSessionId = null },
            title = { Text(stringResource(R.string.mock_interview_dialog_delete_title)) },
            text = {
                Text(
                    stringResource(R.string.mock_interview_dialog_delete_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteSessionId = null
                        onAction(MockInterviewAction.DeleteHistorySession(targetId))
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        stringResource(R.string.mock_interview_action_confirm_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { deleteSessionId = null },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_cancel))
                }
            },
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MockInterviewTopBar(
                stage = state.stage,
                showNewSession = state.stage != MockInterviewUiStage.SETUP &&
                    state.stage != MockInterviewUiStage.GENERATING &&
                    state.stage != MockInterviewUiStage.EVALUATING &&
                    !state.isSubmitting &&
                    !state.recording.isActive,
                onBack = {
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.NavigateBack)
                },
                onNewSession = {
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.StartNewSession)
                },
            )

            if (state.isOfflineSyntheticPreview) {
                SyntheticPreviewBanner()
            }

            val historyTabLabel = if (state.history.isEmpty()) {
                stringResource(R.string.mock_interview_tab_history)
            } else {
                stringResource(R.string.mock_interview_tab_history_count, state.history.size)
            }
            MockSegmentedControl(
                options = listOf(
                    MockInterviewTab.PRACTICE.name to stringResource(R.string.mock_interview_tab_practice),
                    MockInterviewTab.HISTORY.name to historyTabLabel,
                ),
                selected = state.activeTab.name,
                enabled = !state.recording.isActive && !state.isSubmitting,
                onSelect = { key ->
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.SelectTab(MockInterviewTab.valueOf(key)))
                },
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                state.error?.let { error ->
                    MockInterviewErrorBanner(
                        error = error,
                        showDraftsPreserved = state.stage != MockInterviewUiStage.SETUP || state.history.isNotEmpty(),
                        onRetry = { onAction(MockInterviewAction.RetryError(error.retryAction)) },
                        onOpenSettings = { onAction(MockInterviewAction.OpenProviderSettings) },
                        onDismiss = { onAction(MockInterviewAction.DismissError) },
                    )
                }

                if (!state.notice.isNullOrBlank()) {
                    MockInterviewNoticeBanner(
                        notice = state.notice,
                        onDismiss = { onAction(MockInterviewAction.DismissNotice) },
                    )
                }

                when (state.activeTab) {
                    MockInterviewTab.HISTORY -> MockInterviewHistoryContent(
                        history = state.history,
                        busy = state.isSubmitting || state.recording.isActive,
                        onResume = { sessionId ->
                            focusManager.clearFocus()
                            onAction(MockInterviewAction.ResumeHistorySession(sessionId))
                        },
                        onRequestDelete = { sessionId -> deleteSessionId = sessionId },
                    )

                    MockInterviewTab.PRACTICE -> when (state.stage) {
                        MockInterviewUiStage.SETUP -> MockInterviewSetupContent(
                            state = state,
                            onAction = { action ->
                                if (action is MockInterviewAction.RequestGenerateQuestions) {
                                    focusManager.clearFocus()
                                }
                                onAction(action)
                            },
                            questionBankLibraries = knowledgeLibraries,
                            questionBankCardController = questionBankCardController,
                            onOpenQuestionBankCards = { showQuestionBankCards = true },
                        )

                        MockInterviewUiStage.GENERATING -> MockInterviewProgressContent(
                            title = stringResource(R.string.mock_interview_generating_title),
                            subtitle = stringResource(
                                R.string.mock_interview_generating_subtitle,
                                state.settings.normalizedQuestionCount,
                                state.settings.role.trim().ifBlank {
                                    stringResource(R.string.mock_interview_generating_default_role)
                                },
                            ),
                            statusText = state.progressStatusText,
                            hint = stringResource(R.string.mock_interview_generating_hint),
                            onCancel = { onAction(MockInterviewAction.CancelActiveRequest) },
                        )

                        MockInterviewUiStage.ANSWERING -> MockInterviewAnsweringContent(
                            state = state,
                            onAction = onAction,
                            onRequestEvaluateConfirmation = {
                                focusManager.clearFocus()
                                showEvaluateDialog = true
                            },
                            studyBookController = studyBookController,
                        )

                        MockInterviewUiStage.EVALUATING -> MockInterviewProgressContent(
                            title = stringResource(R.string.mock_interview_evaluating_title),
                            subtitle = stringResource(
                                R.string.mock_interview_evaluating_subtitle,
                                state.answeredCount,
                                state.questions.size,
                            ),
                            statusText = state.progressStatusText,
                            hint = stringResource(R.string.mock_interview_evaluating_hint),
                            onCancel = { onAction(MockInterviewAction.CancelActiveRequest) },
                        )

                        MockInterviewUiStage.REPORT -> MockInterviewReportContent(
                            state = state,
                            onAction = onAction,
                            studyBookController = studyBookController,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
    if (showQuestionBankCards && questionBankCardController != null) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            color = MaterialTheme.colorScheme.background,
        ) {
            QuestionBankCardScreen(
                libraries = knowledgeLibraries,
                controller = questionBankCardController,
                onBack = { showQuestionBankCards = false },
            )
        }
    }
    }
}

@Composable
private fun MockInterviewTopBar(
    stage: MockInterviewUiStage,
    showNewSession: Boolean,
    onBack: () -> Unit,
    onNewSession: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BackChevronIcon(
                        tint = MaterialTheme.colorScheme.primary,
                        size = 18.dp,
                    )
                    Text(stringResource(R.string.mock_interview_action_back))
                }
            }

            MockStatusPill(
                label = stageLabel(stage),
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (showNewSession) {
                TextButton(
                    onClick = onNewSession,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_new_session))
                }
            } else {
                Spacer(modifier = Modifier.width(64.dp))
            }
        }

        Text(
            text = stringResource(R.string.mock_interview_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.mock_interview_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SyntheticPreviewBanner() {
    val palette = mockSemanticColors()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.warningContainer,
        border = BorderStroke(1.dp, palette.warningAccent.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AlertCircleIcon(
                tint = palette.warningAccent,
                size = 18.dp,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.mock_interview_preview_banner_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.onWarningContainer,
                )
                Text(
                    text = stringResource(R.string.mock_interview_preview_banner_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.onWarningContainer,
                )
            }
        }
    }
}

@Composable
private fun MockInterviewErrorBanner(
    error: MockInterviewUiError,
    showDraftsPreserved: Boolean,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AlertCircleIcon(
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    size = 20.dp,
                )
                Text(
                    text = stringResource(R.string.mock_interview_error_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            Text(
                text = error.message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            if (!error.detail.isNullOrBlank()) {
                Text(
                    text = error.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                )
            }
            if (showDraftsPreserved) {
                Text(
                    text = stringResource(R.string.mock_interview_error_drafts_preserved),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (error.isRetryable) {
                    Button(
                        onClick = onRetry,
                        modifier = Modifier.heightIn(min = 44.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text(stringResource(R.string.mock_interview_action_retry))
                    }
                }
                if (error.canOpenSettings) {
                    OutlinedButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(stringResource(R.string.mock_interview_action_open_settings))
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                if (error.canDismiss) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(
                            stringResource(R.string.mock_interview_action_dismiss),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MockInterviewNoticeBanner(
    notice: String,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = notice,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(stringResource(R.string.mock_interview_action_dismiss))
            }
        }
    }
}

@Composable
private fun MockInterviewSetupContent(
    state: MockInterviewUiState,
    onAction: (MockInterviewAction) -> Unit,
    questionBankLibraries: List<KnowledgeLibrary> = emptyList(),
    questionBankCardController: QuestionBankCardController? = null,
    onOpenQuestionBankCards: () -> Unit = {},
) {
    val settings = state.settings
    val editable = !state.isSubmitting
    var materialsExpanded by rememberSaveable { mutableStateOf(false) }
    var styleExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = materialsExpanded || styleExpanded) {
        materialsExpanded = false
        styleExpanded = false
    }

    MockSectionCard(
        title = stringResource(R.string.mock_interview_setup_role_section),
        subtitle = stringResource(R.string.mock_interview_setup_role_subtitle),
    ) {
        OutlinedTextField(
            value = settings.role,
            onValueChange = { onAction(MockInterviewAction.UpdateRole(it)) },
            modifier = Modifier.fillMaxWidth(),
            enabled = editable,
            singleLine = true,
            label = { Text(stringResource(R.string.mock_interview_label_role)) },
            placeholder = { Text(stringResource(R.string.mock_interview_placeholder_role)) },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Words,
                imeAction = ImeAction.Next,
            ),
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.mock_interview_label_question_count),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MockSegmentedControl(
                options = MOCK_INTERVIEW_QUESTION_COUNTS.map { count ->
                    count.toString() to stringResource(R.string.mock_interview_count_option, count)
                },
                selected = settings.normalizedQuestionCount.toString(),
                enabled = editable,
                onSelect = { key ->
                    key.toIntOrNull()?.let { count ->
                        onAction(MockInterviewAction.SelectQuestionCount(count))
                    }
                },
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.mock_interview_label_language),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MockSegmentedControl(
                options = listOf(
                    MOCK_INTERVIEW_LANG_ZH to stringResource(R.string.mock_interview_language_zh),
                    MOCK_INTERVIEW_LANG_EN to stringResource(R.string.mock_interview_language_en),
                ),
                selected = settings.normalizedLanguage,
                enabled = editable,
                onSelect = { onAction(MockInterviewAction.SelectInterviewLanguage(it)) },
            )
            Text(
                text = stringResource(R.string.mock_interview_language_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    MockCollapsibleSectionCard(
        title = stringResource(R.string.mock_interview_setup_materials_section),
        subtitle = stringResource(R.string.mock_interview_setup_materials_collapsed_hint),
        expanded = materialsExpanded,
        onToggle = { materialsExpanded = !materialsExpanded },
    ) {
        Text(
            text = stringResource(R.string.mock_interview_setup_materials_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.mock_interview_label_resume_picker),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            MaterialSingleChoiceRow(
                title = stringResource(R.string.mock_interview_option_no_resume),
                subtitle = "",
                hasSummary = false,
                selected = settings.selectedResumeId == null,
                enabled = editable,
                onSelect = { onAction(MockInterviewAction.SelectResume(null)) },
            )
            settings.availableResumes.forEach { resume ->
                MaterialSingleChoiceRow(
                    title = resume.title,
                    subtitle = resume.subtitle,
                    hasSummary = resume.hasSummary,
                    selected = settings.selectedResumeId == resume.id,
                    enabled = editable,
                    onSelect = { onAction(MockInterviewAction.SelectResume(resume.id)) },
                )
            }
        }
        OutlinedButton(
            onClick = { onAction(MockInterviewAction.RequestImportResume) },
            enabled = editable,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.mock_interview_action_import_resume))
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

        Text(
            text = stringResource(
                R.string.mock_interview_label_projects_picker,
                settings.selectedProjectIds.size,
            ),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (settings.availableProjects.isEmpty()) {
            Text(
                text = stringResource(R.string.mock_interview_hint_no_projects),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                settings.availableProjects.forEach { project ->
                    MaterialMultiChoiceRow(
                        title = project.title,
                        subtitle = project.subtitle,
                        hasSummary = project.hasSummary,
                        checked = project.id in settings.selectedProjectIds,
                        enabled = editable,
                        onToggle = { onAction(MockInterviewAction.ToggleProject(project.id)) },
                    )
                }
            }
        }
        OutlinedButton(
            onClick = { onAction(MockInterviewAction.RequestImportProject) },
            enabled = editable,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.mock_interview_action_import_project))
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

        OutlinedTextField(
            value = settings.jobDescription,
            onValueChange = { onAction(MockInterviewAction.UpdateJobDescription(it)) },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp),
            enabled = editable,
            minLines = 4,
            maxLines = 8,
            label = { Text(stringResource(R.string.mock_interview_label_jd)) },
            placeholder = { Text(stringResource(R.string.mock_interview_placeholder_jd)) },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Default,
            ),
        )
        OutlinedButton(
            onClick = { onAction(MockInterviewAction.RequestImportJdFromScreenshots) },
            enabled = editable,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.mock_interview_action_import_jd_screenshots))
        }
    }

    MockCollapsibleSectionCard(
        title = stringResource(R.string.mock_interview_setup_style_section),
        subtitle = stringResource(R.string.mock_interview_setup_style_collapsed_hint),
        expanded = styleExpanded,
        onToggle = { styleExpanded = !styleExpanded },
    ) {
        Text(
            text = stringResource(R.string.mock_interview_setup_style_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.mock_interview_label_interviewer_role),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MockSegmentedControl(
                options = MockInterviewInterviewerRole.entries.map { role ->
                    role.name to interviewerRoleLabel(role)
                },
                selected = settings.interviewerRole.name,
                enabled = editable,
                onSelect = { key ->
                    runCatching { MockInterviewInterviewerRole.valueOf(key) }.getOrNull()?.let {
                        onAction(MockInterviewAction.SelectInterviewerRole(it))
                    }
                },
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.mock_interview_label_difficulty),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MockSegmentedControl(
                options = MockInterviewDifficulty.entries.map { difficulty ->
                    difficulty.name to difficultyLabel(difficulty)
                },
                selected = settings.difficulty.name,
                enabled = editable,
                onSelect = { key ->
                    runCatching { MockInterviewDifficulty.valueOf(key) }.getOrNull()?.let {
                        onAction(MockInterviewAction.SelectDifficulty(it))
                    }
                },
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.mock_interview_label_pressure_mode),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            MockSegmentedControl(
                options = listOf(
                    "false" to stringResource(R.string.mock_interview_pressure_normal),
                    "true" to stringResource(R.string.mock_interview_pressure_pressure),
                ),
                selected = (settings.pressureMode == MockInterviewPressureMode.PRESSURE).toString(),
                enabled = editable,
                onSelect = { key -> onAction(MockInterviewAction.TogglePressureMode(key.toBoolean())) },
            )
            if (settings.pressureMode == MockInterviewPressureMode.PRESSURE) {
                Text(
                    text = stringResource(R.string.mock_interview_pressure_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.mock_interview_label_tts),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = settings.ttsEnabled,
                    onCheckedChange = { onAction(MockInterviewAction.ToggleTts(it)) },
                    enabled = editable,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.mock_interview_label_full_voice),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                androidx.compose.material3.Switch(
                    checked = settings.fullVoiceMode,
                    onCheckedChange = { onAction(MockInterviewAction.ToggleFullVoiceMode(it)) },
                    enabled = editable,
                )
            }
            Text(
                text = stringResource(
                    if (settings.fullVoiceMode) R.string.mock_interview_full_voice_hint
                    else R.string.mock_interview_voice_auto_hint,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(
                    if (settings.localKnowledgeLibraryCount > 0) R.string.mock_interview_local_knowledge_ready
                    else R.string.mock_interview_local_knowledge_none,
                    settings.localKnowledgeLibraryCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    MockSectionCard(
        title = stringResource(R.string.mock_interview_setup_provider_section),
        subtitle = "",
    ) {
        if (settings.textProviderReady && !settings.textProviderLabel.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.mock_interview_provider_active, settings.textProviderLabel),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
        } else {
            Text(
                text = stringResource(R.string.mock_interview_provider_missing),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(
                onClick = { onAction(MockInterviewAction.OpenProviderSettings) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.mock_interview_action_open_settings))
            }
        }

        Text(
            text = stringResource(R.string.mock_interview_online_generate_disclosure),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            text = stringResource(
                if (settings.localAsrModelReady) {
                    R.string.mock_interview_local_asr_ready
                } else {
                    R.string.mock_interview_local_asr_missing
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SchemeBSecondaryButton(
            text = stringResource(if (state.isPreparingQuestionBank) R.string.mock_interview_rag_cancel_prepare
                else R.string.mock_interview_rag_prepare),
            irisTint = !state.isPreparingQuestionBank,
            enabled = !state.isSubmitting,
            onClick = {
                onAction(if (state.isPreparingQuestionBank) MockInterviewAction.CancelQuestionBankPreparation
                    else MockInterviewAction.PrepareQuestionBank)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(stringResource(R.string.mock_interview_rag_prepare_hint),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        questionBankCardController?.let { cardController ->
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            Text(
                text = stringResource(R.string.mock_interview_question_bank_cards_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            QuestionBankCardEntryCard(
                libraries = questionBankLibraries,
                controller = cardController,
                onOpen = onOpenQuestionBankCards,
            )
        }

        if (!settings.hasAnyMaterialOrRole) {
            Text(
                text = stringResource(R.string.mock_interview_generate_blocker_material),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SchemeBPrimaryButton(
            text = if (state.isSubmitting) {
                stringResource(R.string.mock_interview_action_generating_busy)
            } else {
                stringResource(
                    R.string.mock_interview_action_generate,
                    settings.normalizedQuestionCount,
                )
            },
            enabled = state.canGenerate,
            onClick = { onAction(MockInterviewAction.RequestGenerateQuestions) },
        )
    }
}

@Composable
private fun MockInterviewProgressContent(
    title: String,
    subtitle: String,
    statusText: String?,
    hint: String,
    onCancel: () -> Unit,
) {
    MockSectionCard(title = title, subtitle = subtitle) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(36.dp),
                strokeWidth = 3.dp,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (!statusText.isNullOrBlank()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.mock_interview_action_cancel_request))
            }
        }
    }
}

@Composable
private fun MockInterviewAnsweringContent(
    state: MockInterviewUiState,
    onAction: (MockInterviewAction) -> Unit,
    onRequestEvaluateConfirmation: () -> Unit,
    studyBookController: StudyBookController?,
) {
    val focusManager = LocalFocusManager.current
    val question = state.currentQuestion
    val totalCount = state.questions.size
    val currentNumber = if (totalCount == 0) 0 else state.safeQuestionIndex + 1
    val progressDescription = stringResource(
        R.string.mock_interview_cd_progress,
        state.answeredCount,
        totalCount,
    )

    MockSectionCard(
        title = stringResource(R.string.mock_interview_progress_title, currentNumber, totalCount),
        subtitle = "",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    R.string.mock_interview_progress_answered,
                    state.answeredCount,
                    totalCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.mock_interview_question_selector_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LinearProgressIndicator(
            progress = { state.progressFraction },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = progressDescription },
        )

        if (state.questions.isNotEmpty()) {
            QuestionNumberStrip(
                questions = state.questions,
                currentIndex = state.safeQuestionIndex,
                answerDrafts = state.answerDrafts,
                confirmedIds = state.confirmedQuestionIds,
                enabled = !state.recording.isActive && !state.isSubmitting,
                onSelectIndex = { index ->
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.SelectQuestion(index))
                },
            )
        }
    }

    if (question != null) {
        val draft = state.currentAnswerDraft
        val isConfirmed = question.id in state.confirmedQuestionIds
        val hasDraft = draft.isNotBlank()
        val palette = mockSemanticColors()
        val ttsFailureText = state.ttsFailure?.let { reason ->
            stringResource(when (reason) {
                MockInterviewTtsFailure.ENGINE_UNAVAILABLE -> R.string.mock_interview_tts_failure_engine_unavailable
                MockInterviewTtsFailure.LANGUAGE_UNAVAILABLE -> R.string.mock_interview_tts_failure_language_unavailable
                MockInterviewTtsFailure.PLAYBACK_ERROR -> R.string.mock_interview_tts_failure_playback_error
                MockInterviewTtsFailure.INTERRUPTED -> R.string.mock_interview_tts_failure_interrupted
            })
        }

        MockSectionCard(
            title = categoryLabel(question.category),
            subtitle = "",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MockStatusPill(
                    label = questionSourceLabel(question.source),
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (question.isFollowUp) {
                    MockStatusPill(
                        label = stringResource(R.string.mock_interview_badge_follow_up),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Text(
                text = question.text,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
            )
            studyBookController?.let { controller ->
                StudyFavoriteButton(
                    controller = controller,
                    question = question.text,
                    answer = draft,
                    sourceType = StudySourceType.MOCK,
                    sourceId = "${state.sessionId.orEmpty()}:${question.id}",
                    sourceTitle = stringResource(R.string.study_book_source_mock_title),
                )
            }

            when {
                state.isSpeaking -> Text(
                    text = stringResource(R.string.mock_interview_voice_speaking),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                state.isListening -> Text(
                    text = stringResource(R.string.mock_interview_voice_listening),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                state.isVoiceFallback -> Text(
                    text = stringResource(R.string.mock_interview_voice_fallback),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            if (state.ttsFailure != null && !state.isSpeaking && ttsFailureText != null) {
                Text(
                    text = ttsFailureText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onAction(MockInterviewAction.SpeakCurrentQuestion) },
                    enabled = state.canSpeakQuestion,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp),
                ) {
                    Text(stringResource(
                        if (state.ttsFailure != null) R.string.mock_interview_action_retry_speak
                        else R.string.mock_interview_action_speak_question,
                    ))
                }
                if (state.isSpeaking) {
                    OutlinedButton(
                        onClick = { onAction(MockInterviewAction.StopSpeaking) },
                        enabled = !state.isSubmitting,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp),
                    ) {
                        Text(stringResource(R.string.mock_interview_action_stop_speaking))
                    }
                }
            }
            if (state.ttsFailure != null) {
                OutlinedButton(
                    onClick = { onAction(MockInterviewAction.OpenTtsSettings) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_open_tts_settings))
                }
            }
            if (state.canInterruptSpeaking) {
                OutlinedButton(
                    onClick = {
                        focusManager.clearFocus()
                        onAction(MockInterviewAction.InterruptSpeakingAndListen)
                    },
                    enabled = state.settings.localAsrModelReady &&
                        !state.isMeetingCaptureActive &&
                        !state.recording.isActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_interrupt_listen))
                }
            }
        }

        MockSectionCard(
            title = stringResource(R.string.mock_interview_answer_section_title),
            subtitle = stringResource(R.string.mock_interview_answer_section_subtitle),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.mock_interview_char_count, draft.length),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (isConfirmed) {
                    MockStatusPill(
                        label = stringResource(R.string.mock_interview_badge_confirmed),
                        containerColor = palette.successContainer,
                        contentColor = palette.onSuccessContainer,
                    )
                } else if (hasDraft) {
                    MockStatusPill(
                        label = stringResource(R.string.mock_interview_badge_draft),
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { updated ->
                    onAction(MockInterviewAction.UpdateAnswerDraft(question.id, updated))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 148.dp),
                enabled = !state.isSubmitting,
                minLines = 5,
                maxLines = 12,
                label = { Text(stringResource(R.string.mock_interview_label_answer_input)) },
                placeholder = { Text(stringResource(R.string.mock_interview_placeholder_answer_input)) },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Default,
                ),
            )

            VoiceDictationPanel(
                questionId = question.id,
                recording = state.recording,
                canStartRecording = state.canStartRecording,
                canPlayRecording = state.canPlayRecording &&
                    (state.recording.questionId == null || state.recording.questionId == question.id),
                isMeetingCaptureActive = state.isMeetingCaptureActive,
                localAsrModelReady = state.settings.localAsrModelReady,
                onStartRecording = {
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.StartRecording)
                },
                onStopRecording = { onAction(MockInterviewAction.StopRecording) },
                onPlayRecording = { onAction(MockInterviewAction.PlayRecording) },
                onStopPlayback = { onAction(MockInterviewAction.StopPlayback) },
                onInsertTranscript = { transcript ->
                    onAction(MockInterviewAction.AppendTranscriptToDraft(question.id, transcript))
                },
                onClearTranscript = { onAction(MockInterviewAction.ClearTranscriptPreview) },
            )

            SchemeBResponsiveTwoButtons(
                first = { mod ->
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.mock_interview_action_prev_question),
                        enabled = state.safeQuestionIndex > 0 && !state.recording.isActive && !state.isSubmitting,
                        onClick = {
                            focusManager.clearFocus()
                            onAction(MockInterviewAction.PreviousQuestion)
                        },
                        modifier = mod,
                    )
                },
                second = { mod ->
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.mock_interview_action_next_question),
                        enabled = state.safeQuestionIndex < state.questions.lastIndex &&
                            !state.recording.isActive &&
                            !state.isSubmitting,
                        onClick = {
                            focusManager.clearFocus()
                            onAction(MockInterviewAction.NextQuestion)
                        },
                        modifier = mod,
                    )
                },
            )

            SchemeBPrimaryButton(
                text = stringResource(
                    if (state.safeQuestionIndex < state.questions.lastIndex) {
                        R.string.mock_interview_action_confirm_and_next
                    } else {
                        R.string.mock_interview_action_confirm_answer
                    },
                ),
                enabled = hasDraft && !state.recording.isActive && !state.isSubmitting,
                onClick = {
                    focusManager.clearFocus()
                    onAction(MockInterviewAction.ConfirmCurrentAnswer(question.id))
                },
            )
        }
    }

    MockSectionCard(
        title = stringResource(R.string.mock_interview_evaluate_card_title),
        subtitle = "",
    ) {
        val providerName = state.settings.textProviderLabel?.takeIf(String::isNotBlank)
            ?: stringResource(R.string.mock_interview_online_evaluate_provider_fallback)
        Text(
            text = stringResource(R.string.mock_interview_online_evaluate_disclosure, providerName),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        when {
            !state.settings.textProviderReady -> {
                Text(
                    text = stringResource(R.string.mock_interview_provider_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(
                    onClick = { onAction(MockInterviewAction.OpenProviderSettings) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.mock_interview_action_open_settings))
                }
            }

            state.recording.isActive -> {
                Text(
                    text = stringResource(R.string.mock_interview_evaluate_stop_mic_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.answeredCount == 0 -> {
                Text(
                    text = stringResource(R.string.mock_interview_evaluate_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SchemeBPrimaryButton(
            text = stringResource(
                if (state.canEvaluate) R.string.mock_interview_action_finish_evaluate
                else R.string.mock_interview_action_finish_session,
            ),
            enabled = state.canFinishSession,
            onClick = onRequestEvaluateConfirmation,
        )

        TextButton(
            onClick = {
                focusManager.clearFocus()
                onAction(MockInterviewAction.ReturnToSetup)
            },
            enabled = !state.recording.isActive && !state.isSubmitting,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.mock_interview_action_back_to_setup))
        }
    }
}

@Composable
private fun QuestionNumberStrip(
    questions: List<MockInterviewUiQuestion>,
    currentIndex: Int,
    answerDrafts: Map<String, String>,
    confirmedIds: Set<String>,
    enabled: Boolean,
    onSelectIndex: (Int) -> Unit,
) {
    val palette = mockSemanticColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        questions.forEachIndexed { index, item ->
            val selected = index == currentIndex
            val confirmed = item.id in confirmedIds
            val hasDraft = !answerDrafts[item.id].isNullOrBlank()
            val stateDesc = when {
                confirmed -> stringResource(R.string.mock_interview_question_state_confirmed)
                hasDraft -> stringResource(R.string.mock_interview_question_state_draft)
                else -> stringResource(R.string.mock_interview_question_state_unanswered)
            }
            val chipDescription = stringResource(
                R.string.mock_interview_question_chip_cd,
                index + 1,
                stateDesc,
            )

            val schemeB = schemeBColors()
            val containerColor = when {
                selected -> schemeB.ctaGraphite
                confirmed -> schemeB.semanticSuccessBg
                hasDraft -> schemeB.accentIrisSoft
                else -> schemeB.surfaceCard
            }
            val contentColor = when {
                selected -> schemeB.onCta
                confirmed -> schemeB.semanticSuccess
                hasDraft -> schemeB.accentIris
                else -> schemeB.inkPrimary
            }
            val border = when {
                selected -> null
                confirmed -> BorderStroke(1.dp, schemeB.semanticSuccessBorder)
                hasDraft -> BorderStroke(1.dp, schemeB.accentIrisBorder)
                else -> BorderStroke(1.dp, schemeB.borderHairline)
            }

            Surface(
                color = containerColor,
                contentColor = contentColor,
                shape = RoundedCornerShape(12.dp),
                border = border,
                modifier = Modifier
                    .widthIn(min = 48.dp)
                    .heightIn(min = 48.dp)
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.Tab,
                        onClick = { onSelectIndex(index) },
                    )
                    .semantics { contentDescription = chipDescription },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "${index + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    )
                    if (confirmed) {
                        SchemeBCheckIcon(
                            tint = if (selected) schemeB.onCta else schemeB.semanticSuccess,
                            size = 13.dp,
                        )
                    } else if (hasDraft) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .background(
                                    color = if (selected) schemeB.onCta else schemeB.accentIris,
                                    shape = CircleShape,
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceDictationPanel(
    questionId: String,
    recording: MockInterviewRecordingState,
    canStartRecording: Boolean,
    canPlayRecording: Boolean,
    isMeetingCaptureActive: Boolean,
    localAsrModelReady: Boolean,
    onStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onPlayRecording: () -> Unit,
    onStopPlayback: () -> Unit,
    onInsertTranscript: (String) -> Unit,
    onClearTranscript: () -> Unit,
) {
    val palette = mockSemanticColors()
    val belongsToQuestion = recording.questionId == null || recording.questionId == questionId
    val effectiveStatus = when {
        recording.status != MockInterviewRecordingStatus.IDLE -> recording.status
        isMeetingCaptureActive -> MockInterviewRecordingStatus.MEETING_CAPTURE_BUSY
        !localAsrModelReady -> MockInterviewRecordingStatus.MODEL_MISSING
        else -> MockInterviewRecordingStatus.IDLE
    }
    val statusText = recording.statusMessage?.takeIf(String::isNotBlank) ?: when (effectiveStatus) {
        MockInterviewRecordingStatus.IDLE -> stringResource(R.string.mock_interview_voice_status_idle)
        MockInterviewRecordingStatus.STARTING -> stringResource(R.string.mock_interview_voice_status_starting)
        MockInterviewRecordingStatus.RECORDING -> stringResource(
            R.string.mock_interview_voice_status_recording,
            formatDuration(recording.durationSeconds),
        )
        MockInterviewRecordingStatus.STOPPING -> stringResource(R.string.mock_interview_voice_status_stopping)
        MockInterviewRecordingStatus.PERMISSION_DENIED ->
            stringResource(R.string.mock_interview_voice_status_permission_denied)
        MockInterviewRecordingStatus.MODEL_MISSING ->
            stringResource(R.string.mock_interview_voice_status_model_missing)
        MockInterviewRecordingStatus.MEETING_CAPTURE_BUSY ->
            stringResource(R.string.mock_interview_voice_status_meeting_busy)
        MockInterviewRecordingStatus.ERROR -> stringResource(R.string.mock_interview_voice_status_error)
    }

    val isRecordingNow = recording.status == MockInterviewRecordingStatus.RECORDING
    val isWarningState = effectiveStatus == MockInterviewRecordingStatus.PERMISSION_DENIED ||
        effectiveStatus == MockInterviewRecordingStatus.MODEL_MISSING ||
        effectiveStatus == MockInterviewRecordingStatus.MEETING_CAPTURE_BUSY ||
        effectiveStatus == MockInterviewRecordingStatus.ERROR

    val schemeB = schemeBColors()
    val panelColor = when {
        isWarningState -> schemeB.semanticDangerBg
        recording.isActive -> schemeB.accentIrisSoft
        else -> schemeB.surfaceSubtle
    }
    val panelBorder = when {
        isWarningState -> schemeB.semanticDangerBorder
        recording.isActive -> schemeB.accentIrisBorder
        else -> schemeB.borderHairline
    }

    // Scheme B rule: Normal recording uses soft iris surface (#F5F2FA) + iris waveform (#625492).
    // Danger red (#C43E4B) is strictly limited to Stop Recording button, small recording dot, and real errors.
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = panelColor,
        border = BorderStroke(1.dp, panelBorder),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isWarningState) {
                    SchemeBAlertTriangleIcon(tint = schemeB.semanticDangerInk, size = 18.dp)
                } else {
                    MicIcon(
                        tint = schemeB.accentIris,
                        size = 18.dp,
                    )
                }
                Text(
                    text = stringResource(R.string.mock_interview_voice_section_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isWarningState) schemeB.semanticDangerInk else schemeB.inkPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (isRecordingNow) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(palette.recordingRed, CircleShape),
                    )
                }
            }

            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    isWarningState -> schemeB.semanticDangerInk
                    isRecordingNow -> schemeB.accentIris
                    else -> schemeB.inkSecondary
                },
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )

            if (!recording.isActive && (recording.status == MockInterviewRecordingStatus.ERROR ||
                    (belongsToQuestion && !recording.hasTranscriptPreview && !recording.statusMessage.isNullOrBlank()))) {
                Text(
                    text = stringResource(R.string.mock_interview_voice_retry_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = schemeB.inkSecondary,
                )
            }

            if (isRecordingNow) {
                val clampedLevel = recording.audioLevel.coerceIn(0f, 1f)
                val levelDesc = stringResource(
                    R.string.mock_interview_cd_audio_level,
                    (clampedLevel * 100f).roundToInt(),
                )
                LinearProgressIndicator(
                    progress = { clampedLevel },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = levelDesc },
                    color = schemeB.accentIris,
                    trackColor = schemeB.accentIrisBorder,
                )
            }

            if (recording.isActive) {
                SchemeBDangerButton(
                    text = stringResource(R.string.mock_interview_action_stop_recording),
                    enabled = recording.status != MockInterviewRecordingStatus.STOPPING,
                    filled = true,
                    onClick = onStopRecording,
                    leadingIcon = { c -> StopSquareIcon(tint = c, size = 14.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                val needsRetry = recording.status == MockInterviewRecordingStatus.ERROR ||
                    (belongsToQuestion && !recording.hasTranscriptPreview && !recording.statusMessage.isNullOrBlank())
                SchemeBSecondaryButton(
                    text = stringResource(
                        if (needsRetry) R.string.mock_interview_action_retry_recording
                        else R.string.mock_interview_action_start_recording,
                    ),
                    enabled = canStartRecording,
                    irisTint = true,
                    onClick = onStartRecording,
                    leadingIcon = { c -> MicIcon(tint = c, size = 18.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (!recording.isActive && belongsToQuestion && recording.recordingAudioAvailable) {
                if (recording.isPlayingRecording) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.mock_interview_action_stop_playback),
                        onClick = onStopPlayback,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.mock_interview_action_play_recording),
                        enabled = canPlayRecording,
                        onClick = onPlayRecording,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (belongsToQuestion) recording.playbackStatusMessage?.takeIf(String::isNotBlank)?.let { playbackMessage ->
                Text(
                    text = playbackMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = schemeB.inkSecondary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }

            if (belongsToQuestion && recording.hasTranscriptPreview) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = schemeB.surfaceCard,
                    border = BorderStroke(1.dp, schemeB.borderHairline),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.mock_interview_partial_transcript_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = schemeB.accentIris,
                        )
                        if (recording.committedTranscript.isNotBlank()) {
                            Text(
                                text = recording.committedTranscript,
                                style = MaterialTheme.typography.bodyMedium,
                                color = schemeB.inkPrimary,
                            )
                        }
                        if (recording.partialTranscript.isNotBlank()) {
                            Text(
                                text = recording.partialTranscript,
                                style = MaterialTheme.typography.bodyMedium,
                                fontStyle = FontStyle.Italic,
                                color = schemeB.inkSecondary,
                            )
                        }
                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.mock_interview_action_insert_transcript),
                                    irisTint = true,
                                    enabled = recording.combinedTranscriptPreview.isNotBlank(),
                                    onClick = {
                                        val combined = recording.combinedTranscriptPreview
                                        if (combined.isNotBlank() && questionId.isNotBlank()) {
                                            onInsertTranscript(combined)
                                        }
                                    },
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.mock_interview_action_clear_transcript),
                                    onClick = onClearTranscript,
                                    modifier = mod,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MockInterviewReportContent(
    state: MockInterviewUiState,
    onAction: (MockInterviewAction) -> Unit,
    studyBookController: StudyBookController?,
) {
    val report = state.report
    if (report == null || !report.isValidated) {
        val schemeB = schemeBColors()
        SchemeBCard(
            title = stringResource(R.string.mock_interview_report_missing_title),
            subtitle = stringResource(R.string.mock_interview_report_missing_body),
            containerColor = schemeB.semanticDangerBg,
            borderColor = schemeB.semanticDangerBorder,
        ) {
            SchemeBPrimaryButton(
                text = stringResource(R.string.mock_interview_action_re_evaluate),
                enabled = !state.isSubmitting && state.settings.textProviderReady,
                onClick = { onAction(MockInterviewAction.RequestReEvaluate) },
            )
            SchemeBSecondaryButton(
                text = stringResource(R.string.mock_interview_action_back_to_answers),
                enabled = !state.isSubmitting,
                onClick = { onAction(MockInterviewAction.ReturnToAnswering) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }

    val palette = mockSemanticColors()
    val scoreTone = scoreColors(report.overallScore, palette)
    var dimensionsExpanded by rememberSaveable { mutableStateOf(false) }
    var weaknessesExpanded by rememberSaveable { mutableStateOf(false) }
    var strengthsExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = dimensionsExpanded || weaknessesExpanded || strengthsExpanded) {
        dimensionsExpanded = false
        weaknessesExpanded = false
        strengthsExpanded = false
    }

    // Overall score & summary card
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.mock_interview_report_score_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.settings.role.isNotBlank()) {
                        Text(
                            text = state.settings.role,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.mock_interview_history_meta,
                            languageDisplayLabel(state.settings.normalizedLanguage),
                            state.answeredCount,
                            state.questions.size,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = scoreTone.container,
                    border = BorderStroke(1.dp, scoreTone.accent.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = report.overallScore.coerceIn(0, 100).toString(),
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = scoreTone.content,
                        )
                        Text(
                            text = stringResource(R.string.mock_interview_report_score_out_of),
                            style = MaterialTheme.typography.labelMedium,
                            color = scoreTone.content.copy(alpha = 0.8f),
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            Text(
                text = stringResource(R.string.mock_interview_report_summary_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = report.summary,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }

    report.dimensions?.let { dimensions ->
        MockCollapsibleSectionCard(
            title = stringResource(R.string.mock_interview_report_dimensions_title),
            subtitle = "",
            expanded = dimensionsExpanded,
            onToggle = { dimensionsExpanded = !dimensionsExpanded },
        ) {
            DimensionScoreRow(stringResource(R.string.mock_interview_dimension_technical), dimensions.technical)
            DimensionScoreRow(stringResource(R.string.mock_interview_dimension_logic), dimensions.logic)
            DimensionScoreRow(stringResource(R.string.mock_interview_dimension_communication), dimensions.communication)
            DimensionScoreRow(stringResource(R.string.mock_interview_dimension_job_fit), dimensions.jobFit)
        }
    }

    if (report.weaknesses.isNotEmpty()) {
        MockCollapsibleSectionCard(
            title = stringResource(R.string.mock_interview_report_weaknesses_title),
            subtitle = "",
            expanded = weaknessesExpanded,
            onToggle = { weaknessesExpanded = !weaknessesExpanded },
        ) {
            report.weaknesses.forEach { weakness ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = weakness.label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (weakness.evidence.isNotBlank()) {
                        Text(
                            text = weakness.evidence,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = { onAction(MockInterviewAction.StartWeaknessTraining(weakness.id)) },
                        enabled = !state.isSubmitting && state.settings.textProviderReady,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(stringResource(R.string.mock_interview_action_weakness_training))
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            }
        }
    }

    // Strengths & Improvements card
    if (report.strengths.isNotEmpty() || report.improvements.isNotEmpty()) {
        MockCollapsibleSectionCard(
            title = stringResource(R.string.mock_interview_report_strengths_title),
            subtitle = "",
            expanded = strengthsExpanded,
            onToggle = { strengthsExpanded = !strengthsExpanded },
        ) {
            report.strengths.forEach { item ->
                BulletRow(text = item, dotColor = palette.successAccent)
            }
            if (report.improvements.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Text(
                    text = stringResource(R.string.mock_interview_report_improvements_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                report.improvements.forEach { item ->
                    BulletRow(text = item, dotColor = palette.warningAccent)
                }
            }
        }
    }

    // Question-by-question review
    Text(
        text = stringResource(R.string.mock_interview_report_questions_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .semantics { heading() },
    )

    state.questions.forEachIndexed { index, question ->
        val itemReport = report.answerFor(question.id)
        val userAnswer = state.answerDrafts[question.id].orEmpty()
        var expanded by rememberSaveable(question.id) { mutableStateOf(false) }
        val itemScoreTone = itemReport?.let { scoreColors(it.score, palette) }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Q${index + 1}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        MockStatusPill(
                            label = categoryLabel(question.category),
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (itemReport != null && itemScoreTone != null) {
                        MockStatusPill(
                            label = stringResource(
                                R.string.mock_interview_history_score_badge,
                                itemReport.score.coerceIn(0, 100),
                            ),
                            containerColor = itemScoreTone.container,
                            contentColor = itemScoreTone.content,
                        )
                    }
                }

                Text(
                    text = question.text,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                studyBookController?.let { controller ->
                    StudyFavoriteButton(
                        controller = controller,
                        question = question.text,
                        answer = itemReport?.suggestedAnswer?.takeIf(String::isNotBlank) ?: userAnswer,
                        sourceType = StudySourceType.MOCK,
                        sourceId = "${state.sessionId.orEmpty()}:${question.id}",
                        sourceTitle = stringResource(R.string.study_book_source_mock_title),
                    )
                }

                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        stringResource(
                            if (expanded) {
                                R.string.mock_interview_action_collapse_detail
                            } else {
                                R.string.mock_interview_action_expand_detail
                            },
                        ),
                    )
                }

                if (expanded) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Text(
                        text = stringResource(R.string.mock_interview_report_your_answer),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    ) {
                        Text(
                            text = userAnswer.ifBlank {
                                stringResource(R.string.mock_interview_report_no_answer_recorded)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (userAnswer.isBlank()) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.padding(12.dp),
                        )
                    }

                    if (itemReport != null) {
                        Text(
                            text = stringResource(R.string.mock_interview_report_feedback),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = itemReport.feedback,
                            style = MaterialTheme.typography.bodyMedium,
                        )

                        itemReport.dimensions?.let { dims ->
                            Text(
                                text = stringResource(R.string.mock_interview_report_answer_dimensions),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = listOf(
                                    stringResource(R.string.mock_interview_dimension_technical) to dims.technical,
                                    stringResource(R.string.mock_interview_dimension_logic) to dims.logic,
                                    stringResource(R.string.mock_interview_dimension_communication) to dims.communication,
                                    stringResource(R.string.mock_interview_dimension_job_fit) to dims.jobFit,
                                ).joinToString(" · ") { (label, score) -> "$label $score" },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }

                        if (itemReport.expressionFeedback.isNotBlank()) {
                            Text(
                                text = stringResource(R.string.mock_interview_report_expression_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = itemReport.expressionFeedback,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }

                        Text(
                            text = stringResource(R.string.mock_interview_report_suggested_answer),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.mock_interview_report_suggested_disclaimer),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        ) {
                            Text(
                                text = itemReport.suggestedAnswer,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                onAction(
                                    MockInterviewAction.CopySuggestedAnswer(
                                        questionId = question.id,
                                        text = itemReport.suggestedAnswer,
                                    ),
                                )
                            },
                            modifier = Modifier.heightIn(min = 44.dp),
                        ) {
                            Text(stringResource(R.string.mock_interview_action_copy_suggested))
                        }
                    }
                }
            }
        }
    }

    // Bottom navigation actions
    MockSectionCard(title = stringResource(R.string.mock_interview_action_new_session), subtitle = "") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(
                onClick = { onAction(MockInterviewAction.ReturnToAnswering) },
                enabled = !state.isSubmitting,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.mock_interview_action_back_to_answers))
            }
            OutlinedButton(
                onClick = { onAction(MockInterviewAction.RequestReEvaluate) },
                enabled = !state.isSubmitting && state.settings.textProviderReady,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.mock_interview_action_re_evaluate))
            }
        }
        Button(
            onClick = { onAction(MockInterviewAction.StartNewSession) },
            enabled = !state.isSubmitting,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.mock_interview_action_new_session))
        }
    }
}

@Composable
private fun MockInterviewHistoryContent(
    history: List<MockInterviewHistorySummary>,
    busy: Boolean,
    onResume: (String) -> Unit,
    onRequestDelete: (String) -> Unit,
) {
    val palette = mockSemanticColors()
    MockSectionCard(
        title = stringResource(R.string.mock_interview_history_title),
        subtitle = stringResource(R.string.mock_interview_history_subtitle),
    ) {
        if (history.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.mock_interview_history_empty_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.mock_interview_history_empty_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                history.forEach { item ->
                    val scoreTone = item.overallScore?.let { scoreColors(it, palette) }
                    val timestampLabel = remember(item.updatedAtMillis) {
                        if (item.updatedAtMillis <= 0L) {
                            ""
                        } else {
                            DateUtils.getRelativeTimeSpanString(
                                item.updatedAtMillis,
                                System.currentTimeMillis(),
                                DateUtils.MINUTE_IN_MILLIS,
                                DateUtils.FORMAT_ABBREV_RELATIVE,
                            ).toString()
                        }
                    }

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = item.role.ifBlank {
                                        stringResource(R.string.mock_interview_history_role_fallback)
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                if (item.overallScore != null && scoreTone != null) {
                                    MockStatusPill(
                                        label = stringResource(
                                            R.string.mock_interview_history_score_badge,
                                            item.overallScore.coerceIn(0, 100),
                                        ),
                                        containerColor = scoreTone.container,
                                        contentColor = scoreTone.content,
                                    )
                                } else {
                                    MockStatusPill(
                                        label = stringResource(R.string.mock_interview_history_unscored_badge),
                                        containerColor = MaterialTheme.colorScheme.surface,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            Text(
                                text = buildString {
                                    append(
                                        stringResource(
                                            R.string.mock_interview_history_meta,
                                            languageDisplayLabel(item.language),
                                            item.answeredCount,
                                            item.questionCount,
                                        ),
                                    )
                                    if (timestampLabel.isNotBlank()) {
                                        append(" · ")
                                        append(timestampLabel)
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            SchemeBResponsiveTwoButtons(
                                first = { mod ->
                                    SchemeBPrimaryButton(
                                        text = stringResource(
                                            if (item.hasReport) {
                                                R.string.mock_interview_action_view_report
                                            } else {
                                                R.string.mock_interview_action_resume_session
                                            },
                                        ),
                                        enabled = !busy,
                                        onClick = { onResume(item.sessionId) },
                                        modifier = mod,
                                    )
                                },
                                second = { mod ->
                                    SchemeBDangerButton(
                                        text = stringResource(R.string.mock_interview_action_delete_session),
                                        enabled = !busy,
                                        onClick = { onRequestDelete(item.sessionId) },
                                        modifier = mod,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MaterialSingleChoiceRow(
    title: String,
    subtitle: String,
    hasSummary: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(
                    selected = selected,
                    enabled = enabled,
                    role = Role.RadioButton,
                    onClick = onSelect,
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (hasSummary) {
                MockStatusPill(
                    label = stringResource(R.string.mock_interview_badge_summary_ready),
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun MaterialMultiChoiceRow(
    title: String,
    subtitle: String,
    hasSummary: Boolean,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (checked) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (checked) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { onToggle() },
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (hasSummary) {
                MockStatusPill(
                    label = stringResource(R.string.mock_interview_badge_summary_ready),
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun BulletRow(text: String, dotColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(7.dp)
                .background(dotColor, CircleShape),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MockSectionCard(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    SchemeBCard(
        title = title,
        subtitle = subtitle,
    ) {
        content()
    }
}

@Composable
private fun MockCollapsibleSectionCard(
    title: String,
    subtitle: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    SchemeBCollapsibleCard(
        title = title,
        subtitle = subtitle,
        expanded = expanded,
        onToggle = onToggle,
    ) {
        content()
    }
}

@Composable
private fun MockSegmentedControl(
    options: List<Pair<String, String>>,
    selected: String,
    enabled: Boolean = true,
    onSelect: (String) -> Unit,
) {
    SchemeBSegmentedControl(
        options = options,
        selected = selected,
        enabled = enabled,
        onSelect = onSelect,
    )
}

@Composable
private fun MockStatusPill(
    label: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun stageLabel(stage: MockInterviewUiStage): String = when (stage) {
    MockInterviewUiStage.SETUP -> stringResource(R.string.mock_interview_stage_setup)
    MockInterviewUiStage.GENERATING -> stringResource(R.string.mock_interview_stage_generating)
    MockInterviewUiStage.ANSWERING -> stringResource(R.string.mock_interview_stage_answering)
    MockInterviewUiStage.EVALUATING -> stringResource(R.string.mock_interview_stage_evaluating)
    MockInterviewUiStage.REPORT -> stringResource(R.string.mock_interview_stage_report)
}

@Composable
private fun categoryLabel(category: MockInterviewQuestionCategory): String = when (category) {
    MockInterviewQuestionCategory.BEHAVIORAL -> stringResource(R.string.mock_interview_category_behavioral)
    MockInterviewQuestionCategory.TECHNICAL -> stringResource(R.string.mock_interview_category_technical)
    MockInterviewQuestionCategory.SITUATIONAL -> stringResource(R.string.mock_interview_category_situational)
    MockInterviewQuestionCategory.GENERAL -> stringResource(R.string.mock_interview_category_general)
}

@Composable
private fun DimensionScoreRow(label: String, score: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        Text(
            text = score.coerceIn(0, 100).toString(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun interviewerRoleLabel(role: MockInterviewInterviewerRole): String = when (role) {
    MockInterviewInterviewerRole.TECHNICAL -> stringResource(R.string.mock_interview_role_technical)
    MockInterviewInterviewerRole.HR -> stringResource(R.string.mock_interview_role_hr)
    MockInterviewInterviewerRole.HIRING_MANAGER -> stringResource(R.string.mock_interview_role_hiring_manager)
    MockInterviewInterviewerRole.PEER -> stringResource(R.string.mock_interview_role_peer)
}

@Composable
private fun difficultyLabel(difficulty: MockInterviewDifficulty): String = when (difficulty) {
    MockInterviewDifficulty.JUNIOR -> stringResource(R.string.mock_interview_difficulty_junior)
    MockInterviewDifficulty.INTERMEDIATE -> stringResource(R.string.mock_interview_difficulty_intermediate)
    MockInterviewDifficulty.SENIOR -> stringResource(R.string.mock_interview_difficulty_senior)
}

@Composable
private fun questionSourceLabel(source: String): String = when (source) {
    MOCK_INTERVIEW_SOURCE_RESUME -> stringResource(R.string.mock_interview_source_resume)
    MOCK_INTERVIEW_SOURCE_PROJECT -> stringResource(R.string.mock_interview_source_project)
    MOCK_INTERVIEW_SOURCE_JD -> stringResource(R.string.mock_interview_source_jd)
    MOCK_INTERVIEW_SOURCE_KNOWLEDGE -> stringResource(R.string.mock_interview_source_knowledge)
    MOCK_INTERVIEW_SOURCE_QUESTION_BANK -> stringResource(R.string.mock_interview_source_question_bank)
    MOCK_INTERVIEW_SOURCE_FOLLOW_UP -> stringResource(R.string.mock_interview_source_follow_up)
    MOCK_INTERVIEW_SOURCE_STUDY_BOOK -> stringResource(R.string.mock_interview_source_study_book)
    else -> stringResource(R.string.mock_interview_source_ai)
}

@Composable
private fun languageDisplayLabel(language: String): String = when (language) {
    MOCK_INTERVIEW_LANG_EN -> stringResource(R.string.mock_interview_language_en)
    else -> stringResource(R.string.mock_interview_language_zh)
}

private fun formatDuration(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val minutes = safe / 60
    val seconds = safe % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private data class MockSemanticColors(
    val successAccent: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
    val warningAccent: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val recordingRed: Color,
)

private data class ScoreColorSet(
    val accent: Color,
    val container: Color,
    val content: Color,
)

@Composable
private fun mockSemanticColors(): MockSemanticColors {
    val schemeB = schemeBColors()
    return MockSemanticColors(
        successAccent = schemeB.semanticSuccess,
        successContainer = schemeB.semanticSuccessBg,
        onSuccessContainer = schemeB.semanticSuccess,
        warningAccent = schemeB.semanticWarning,
        warningContainer = schemeB.semanticWarningBg,
        onWarningContainer = schemeB.semanticWarning,
        recordingRed = schemeB.semanticDanger,
    )
}

@Composable
private fun scoreColors(score: Int, palette: MockSemanticColors): ScoreColorSet = when {
    score >= 80 -> ScoreColorSet(
        accent = palette.successAccent,
        container = palette.successContainer,
        content = palette.onSuccessContainer,
    )
    score >= 60 -> ScoreColorSet(
        accent = MaterialTheme.colorScheme.primary,
        container = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
        content = MaterialTheme.colorScheme.primary,
    )
    else -> ScoreColorSet(
        accent = palette.warningAccent,
        container = palette.warningContainer,
        content = palette.onWarningContainer,
    )
}

// Lightweight zero-dependency iOS-style vector icons drawn via Compose Canvas.

@Composable
private fun BackChevronIcon(tint: Color, size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = this.size.minDimension * 0.13f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path().apply {
            moveTo(w * 0.65f, h * 0.20f)
            lineTo(w * 0.32f, h * 0.50f)
            lineTo(w * 0.65f, h * 0.80f)
        }
        drawPath(path = path, color = tint, style = stroke)
    }
}

@Composable
private fun MicIcon(tint: Color, size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = this.size.minDimension * 0.11f
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Capsule body
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.35f, h * 0.12f),
            size = Size(w * 0.30f, h * 0.44f),
            cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
            style = stroke,
        )
        // U-shaped cradle
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.26f),
            size = Size(w * 0.56f, h * 0.46f),
            style = stroke,
        )
        // Stem and base
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.72f),
            end = Offset(w * 0.50f, h * 0.88f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.34f, h * 0.88f),
            end = Offset(w * 0.66f, h * 0.88f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun StopSquareIcon(tint: Color, size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(size)) {
        val inset = this.size.minDimension * 0.14f
        val side = this.size.minDimension - inset * 2f
        drawRoundRect(
            color = tint,
            topLeft = Offset(inset, inset),
            size = Size(side, side),
            cornerRadius = CornerRadius(side * 0.22f, side * 0.22f),
        )
    }
}

@Composable
private fun AlertCircleIcon(tint: Color, size: Dp, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = this.size.minDimension * 0.11f
        drawCircle(
            color = tint,
            radius = this.size.minDimension * 0.42f,
            style = Stroke(width = strokeWidth),
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.28f),
            end = Offset(w * 0.50f, h * 0.56f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        drawCircle(
            color = tint,
            radius = strokeWidth * 0.65f,
            center = Offset(w * 0.50f, h * 0.71f),
        )
    }
}

/**
 * Pure offline synthetic state fixtures for UI verification and interactive preview.
 * Contains zero private user data, zero credentials, and always flags [MockInterviewUiState.isOfflineSyntheticPreview].
 */
internal object MockInterviewPreviewFixtures {
    private val syntheticResumes = listOf(
        MockInterviewMaterialOption(
            id = "sample-resume-1",
            title = "Synthetic_Android_Engineer_Resume.pdf",
            subtitle = "Updated sample · Synthetic preview fixture",
            hasSummary = true,
        ),
    )

    private val syntheticProjects = listOf(
        MockInterviewMaterialOption(
            id = "sample-proj-1",
            title = "Offline Speech Pipeline Architecture.md",
            subtitle = "Synthetic project brief",
            hasSummary = true,
        ),
        MockInterviewMaterialOption(
            id = "sample-proj-2",
            title = "Mobile Performance Case Study.pdf",
            subtitle = "Synthetic project brief",
            hasSummary = false,
        ),
    )

    private val syntheticQuestions = listOf(
        MockInterviewUiQuestion(
            id = "q1",
            text = "Walk through an Android performance bottleneck you diagnosed in production and explain how you verified the improvement.",
            category = MockInterviewQuestionCategory.TECHNICAL,
            source = MOCK_INTERVIEW_SOURCE_PROJECT,
        ),
        MockInterviewUiQuestion(
            id = "q2",
            text = "Tell me about a time you disagreed with a product or architecture proposal under a tight deadline. How did you resolve it?",
            category = MockInterviewQuestionCategory.BEHAVIORAL,
            source = MOCK_INTERVIEW_SOURCE_AI,
        ),
        MockInterviewUiQuestion(
            id = "q3",
            text = "Suppose a foreground audio feature fails intermittently on one OEM ROM after an OS update. How would you triage and mitigate it?",
            category = MockInterviewQuestionCategory.SITUATIONAL,
            source = MOCK_INTERVIEW_SOURCE_AI,
        ),
        MockInterviewUiQuestion(
            id = "q4",
            text = "How do you design local persistence so user drafts survive configuration changes and process death without blocking the main thread?",
            category = MockInterviewQuestionCategory.TECHNICAL,
            source = MOCK_INTERVIEW_SOURCE_JD,
        ),
        MockInterviewUiQuestion(
            id = "q5",
            text = "Describe how you prioritize reliability work alongside feature delivery when onboarding onto a legacy codebase.",
            category = MockInterviewQuestionCategory.BEHAVIORAL,
            source = MOCK_INTERVIEW_SOURCE_RESUME,
        ),
    )

    private val syntheticDrafts = mapOf(
        "q1" to "On a synthetic sample app, cold startup regressed by 420ms after adding synchronous disk reads on the main thread. I captured a Perfetto trace, isolated the blocking SharedPreferences initialization, moved non-critical hydration off the main thread, and added startup macrobenchmark regression alerts.",
        "q2" to "When an initial design proposed coupling UI state directly to network callbacks, I wrote a one-page trade-off note showing testability risks and proposed a pure state/action contract so UI and business layers could iterate in parallel.",
    )

    private val syntheticHistory = listOf(
        MockInterviewHistorySummary(
            sessionId = "sample-session-active",
            role = "Senior Android Engineer (Sample)",
            language = MOCK_INTERVIEW_LANG_EN,
            stage = MockInterviewUiStage.ANSWERING,
            questionCount = 5,
            answeredCount = 2,
            overallScore = null,
            updatedAtMillis = 1_733_650_000_000L,
        ),
        MockInterviewHistorySummary(
            sessionId = "sample-session-done",
            role = "Mobile Architecture Lead (Sample)",
            language = MOCK_INTERVIEW_LANG_ZH,
            stage = MockInterviewUiStage.REPORT,
            questionCount = 5,
            answeredCount = 5,
            overallScore = 84,
            updatedAtMillis = 1_733_560_000_000L,
        ),
    )

    private val syntheticReport = MockInterviewUiReport(
        overallScore = 84,
        summary = "Synthetic preview evaluation: clear problem framing and structured trade-off reasoning. Adding concrete failure-mode metrics and edge-case rollback plans would make answers stronger.",
        strengths = listOf(
            "Structured root-cause explanation using tracing evidence before optimizing.",
            "Clear separation of UI contracts from asynchronous side effects.",
        ),
        improvements = listOf(
            "Quantify user-facing p95 impact and rollback criteria more explicitly.",
            "Complete remaining situational questions for a full-coverage assessment.",
        ),
        answers = listOf(
            MockInterviewUiAnswerReport(
                questionId = "q1",
                score = 88,
                feedback = "Strong diagnostic sequence with concrete tooling and preventive regression checks.",
                suggestedAnswer = "Frame the baseline p50/p95 metric, show the trace evidence isolating main-thread contention, explain why the chosen fix was lowest risk, and close with the post-release verification numbers.",
                dimensions = MockInterviewScoreDimensions(90, 88, 84, 86),
                expressionFeedback = "Clear and structured English. Prefer active voice in the opening sentence and quantify the improvement with a concrete percentage.",
            ),
            MockInterviewUiAnswerReport(
                questionId = "q2",
                score = 82,
                feedback = "Good collaborative framing; add the final decision criteria agreed with stakeholders.",
                suggestedAnswer = "State the shared goal, summarize both options objectively with timeline impact, explain how the contract boundary reduced integration risk, and highlight the delivered outcome.",
                dimensions = MockInterviewScoreDimensions(78, 86, 84, 82),
                expressionFeedback = "Well-organized response. Use a shorter lead sentence and signpost the resolution with 'As a result'.",
            ),
            MockInterviewUiAnswerReport(
                questionId = "q3",
                score = 78,
                feedback = "Synthetic sample entry for preview inspection.",
                suggestedAnswer = "Separate device-specific lifecycle restrictions from audio focus conflicts, capture minimal diagnostic state without private audio content, and provide a safe fallback path.",
            ),
            MockInterviewUiAnswerReport(
                questionId = "q4",
                score = 86,
                feedback = "Synthetic sample entry for preview inspection.",
                suggestedAnswer = "Persist compact schema-versioned drafts atomically on a background dispatcher, keep UI state pure, and restore deterministically without copying large source bodies.",
            ),
            MockInterviewUiAnswerReport(
                questionId = "q5",
                score = 85,
                feedback = "Synthetic sample entry for preview inspection.",
                suggestedAnswer = "Triage reliability risks by user impact and blast radius, pair small safety nets with feature milestones, and track measurable reduction in crash or state-loss rates.",
            ),
        ),
        dimensions = MockInterviewScoreDimensions(84, 86, 82, 85),
        weaknesses = listOf(
            MockInterviewWeakness(
                id = "w1",
                dimension = "logic",
                label = "Quantify outcomes and decision criteria",
                evidence = "Answers describe actions clearly but rarely close with measurable results or the criteria used to choose an option.",
            ),
            MockInterviewWeakness(
                id = "w2",
                dimension = "communication",
                label = "Tighten interview answer structure",
                evidence = "Several answers bury the key point after background context; lead with the outcome first.",
            ),
        ),
    )

    private fun baseSettings() = MockInterviewUiSettings(
        role = "Senior Android Engineer (Sample)",
        questionCount = 5,
        language = MOCK_INTERVIEW_LANG_EN,
        jobDescription = "Synthetic sample JD: Build responsive Compose interfaces, clean state contracts, and reliable offline-first mobile workflows.",
        selectedResumeId = "sample-resume-1",
        selectedProjectIds = listOf("sample-proj-1"),
        availableResumes = syntheticResumes,
        availableProjects = syntheticProjects,
        textProviderLabel = "Synthetic Preview Provider (Offline)",
        textProviderReady = true,
        localAsrModelReady = true,
    )

    fun setupState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-setup",
        stage = MockInterviewUiStage.SETUP,
        settings = baseSettings(),
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun generatingState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-generating",
        stage = MockInterviewUiStage.GENERATING,
        settings = baseSettings(),
        progressStatusText = "Synthetic preview · Waiting for structured question set…",
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun answeringRecordingState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-answering",
        stage = MockInterviewUiStage.ANSWERING,
        settings = baseSettings(),
        questions = syntheticQuestions,
        currentQuestionIndex = 0,
        answerDrafts = syntheticDrafts,
        confirmedQuestionIds = setOf("q2"),
        recording = MockInterviewRecordingState(
            status = MockInterviewRecordingStatus.RECORDING,
            committedTranscript = "We also added a cold-start check in CI",
            partialTranscript = "so regressions are caught before release…",
            audioLevel = 0.64f,
            durationSeconds = 27,
        ),
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun evaluatingState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-evaluating",
        stage = MockInterviewUiStage.EVALUATING,
        settings = baseSettings(),
        questions = syntheticQuestions,
        answerDrafts = syntheticDrafts,
        progressStatusText = "Synthetic preview · Validating structured score schema…",
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun reportState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-report",
        stage = MockInterviewUiStage.REPORT,
        settings = baseSettings(),
        questions = syntheticQuestions,
        answerDrafts = syntheticDrafts,
        report = syntheticReport,
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun errorRetryState(): MockInterviewUiState = MockInterviewUiState(
        sessionId = "preview-error",
        stage = MockInterviewUiStage.REPORT,
        settings = baseSettings(),
        questions = syntheticQuestions,
        answerDrafts = syntheticDrafts,
        report = null,
        error = MockInterviewUiError(
            message = "Synthetic preview error: evaluation response was incomplete JSON.",
            detail = "No placeholder score is fabricated. Tap Retry or review your saved drafts.",
            retryAction = MockInterviewRetryAction.EVALUATE_ANSWERS,
            canOpenSettings = false,
            canDismiss = true,
        ),
        history = syntheticHistory,
        isOfflineSyntheticPreview = true,
    )

    fun historyState(): MockInterviewUiState = setupState().copy(
        activeTab = MockInterviewTab.HISTORY,
    )
}

/**
 * Interactive synthetic preview harness for visual QA without invoking any live AI,
 * microphone hardware, or private user data.
 *
 * Intentionally avoids `@Preview` tooling annotations because `androidx.compose.ui:ui-tooling-preview`
 * is not declared in `app/build.gradle.kts`.
 */
@Composable
internal fun MockInterviewInteractivePreview(
    modifier: Modifier = Modifier,
    onExitPreview: () -> Unit = {},
) {
    var preset by rememberSaveable { mutableStateOf("setup") }
    var state by remember { mutableStateOf(MockInterviewPreviewFixtures.setupState()) }

    fun applyPreset(key: String) {
        preset = key
        state = when (key) {
            "generating" -> MockInterviewPreviewFixtures.generatingState()
            "answering" -> MockInterviewPreviewFixtures.answeringRecordingState()
            "evaluating" -> MockInterviewPreviewFixtures.evaluatingState()
            "report" -> MockInterviewPreviewFixtures.reportState()
            "error" -> MockInterviewPreviewFixtures.errorRetryState()
            "history" -> MockInterviewPreviewFixtures.historyState()
            else -> MockInterviewPreviewFixtures.setupState()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 1.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.mock_interview_preview_stage_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 4.dp),
                )
                listOf(
                    "setup" to stringResource(R.string.mock_interview_stage_setup),
                    "generating" to stringResource(R.string.mock_interview_stage_generating),
                    "answering" to stringResource(R.string.mock_interview_stage_answering),
                    "evaluating" to stringResource(R.string.mock_interview_stage_evaluating),
                    "report" to stringResource(R.string.mock_interview_stage_report),
                    "error" to stringResource(R.string.mock_interview_action_retry),
                    "history" to stringResource(R.string.mock_interview_tab_history),
                ).forEach { (key, label) ->
                    val active = preset == key
                    Surface(
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .heightIn(min = 36.dp)
                            .selectable(
                                selected = active,
                                role = Role.Tab,
                                onClick = { applyPreset(key) },
                            ),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        MockInterviewScreen(
            state = state,
            modifier = Modifier.weight(1f),
            onAction = { action ->
                when (action) {
                    MockInterviewAction.NavigateBack -> onExitPreview()
                    is MockInterviewAction.SelectTab -> state = state.copy(activeTab = action.tab)
                    MockInterviewAction.OpenProviderSettings -> state = state.copy(
                        notice = "Synthetic preview: OpenProviderSettings action dispatched.",
                    )
                    MockInterviewAction.OpenTtsSettings -> state = state.copy(
                        notice = "Synthetic preview: OpenTtsSettings action dispatched.",
                    )
                    MockInterviewAction.StartNewSession -> applyPreset("setup")
                    is MockInterviewAction.UpdateRole -> state = state.copy(
                        settings = state.settings.copy(role = action.role),
                    )
                    is MockInterviewAction.SelectQuestionCount -> state = state.copy(
                        settings = state.settings.copy(questionCount = action.count),
                    )
                    is MockInterviewAction.SelectInterviewLanguage -> state = state.copy(
                        settings = state.settings.copy(language = action.language),
                    )
                    is MockInterviewAction.UpdateJobDescription -> state = state.copy(
                        settings = state.settings.copy(jobDescription = action.jobDescription),
                    )
                    is MockInterviewAction.SelectResume -> state = state.copy(
                        settings = state.settings.copy(selectedResumeId = action.resumeId),
                    )
                    is MockInterviewAction.ToggleProject -> {
                        val current = state.settings.selectedProjectIds
                        val next = if (action.projectId in current) {
                            current - action.projectId
                        } else {
                            current + action.projectId
                        }
                        state = state.copy(settings = state.settings.copy(selectedProjectIds = next))
                    }
                    is MockInterviewAction.SelectInterviewerRole -> state = state.copy(
                        settings = state.settings.copy(interviewerRole = action.role),
                    )
                    is MockInterviewAction.SelectDifficulty -> state = state.copy(
                        settings = state.settings.copy(difficulty = action.difficulty),
                    )
                    is MockInterviewAction.TogglePressureMode -> state = state.copy(
                        settings = state.settings.copy(
                            pressureMode = if (action.enabled) MockInterviewPressureMode.PRESSURE else MockInterviewPressureMode.NORMAL,
                        ),
                    )
                    is MockInterviewAction.ToggleFullVoiceMode -> state = state.copy(
                        settings = state.settings.copy(fullVoiceMode = action.enabled),
                    )
                    is MockInterviewAction.ToggleTts -> state = state.copy(
                        settings = state.settings.copy(ttsEnabled = action.enabled),
                    )
                    MockInterviewAction.RequestImportResume,
                    MockInterviewAction.RequestImportProject,
                    MockInterviewAction.RequestImportJdFromScreenshots,
                    -> state = state.copy(
                        notice = "Synthetic preview: import picker callback dispatched without accessing files.",
                    )
                    MockInterviewAction.RequestGenerateQuestions -> applyPreset("answering")
                    MockInterviewAction.PrepareQuestionBank -> state = state.copy(notice = "Synthetic preview: question bank preparation is explicit and sends no request.")
                    MockInterviewAction.CancelQuestionBankPreparation -> state = state.copy(notice = "Synthetic preview: preparation cancelled.")
                    MockInterviewAction.CancelActiveRequest -> {
                        if (state.stage == MockInterviewUiStage.GENERATING) {
                            applyPreset("setup")
                        } else {
                            state = state.copy(stage = MockInterviewUiStage.ANSWERING)
                        }
                    }
                    is MockInterviewAction.SelectQuestion -> state = state.copy(
                        currentQuestionIndex = action.index.coerceIn(0, (state.questions.size - 1).coerceAtLeast(0)),
                    )
                    MockInterviewAction.PreviousQuestion -> state = state.copy(
                        currentQuestionIndex = (state.safeQuestionIndex - 1).coerceAtLeast(0),
                    )
                    MockInterviewAction.NextQuestion -> state = state.copy(
                        currentQuestionIndex = (state.safeQuestionIndex + 1).coerceAtMost((state.questions.size - 1).coerceAtLeast(0)),
                    )
                    is MockInterviewAction.UpdateAnswerDraft -> state = state.copy(
                        answerDrafts = state.answerDrafts + (action.questionId to action.draft),
                        confirmedQuestionIds = state.confirmedQuestionIds - action.questionId,
                    )
                    is MockInterviewAction.ConfirmCurrentAnswer -> {
                        val nextIndex = (state.safeQuestionIndex + 1).coerceAtMost((state.questions.size - 1).coerceAtLeast(0))
                        state = state.copy(
                            confirmedQuestionIds = state.confirmedQuestionIds + action.questionId,
                            currentQuestionIndex = nextIndex,
                        )
                    }
                    is MockInterviewAction.AppendTranscriptToDraft -> {
                        val existing = state.answerDrafts[action.questionId].orEmpty().trimEnd()
                        val merged = if (existing.isBlank()) action.transcript else "$existing\n${action.transcript}"
                        state = state.copy(
                            answerDrafts = state.answerDrafts + (action.questionId to merged),
                            recording = state.recording.copy(committedTranscript = "", partialTranscript = ""),
                        )
                    }
                    MockInterviewAction.ClearTranscriptPreview -> state = state.copy(
                        recording = state.recording.copy(committedTranscript = "", partialTranscript = ""),
                    )
                    MockInterviewAction.StartRecording -> state = state.copy(
                        voicePhase = MockInterviewVoicePhase.LISTENING,
                        recording = MockInterviewRecordingState(
                            status = MockInterviewRecordingStatus.RECORDING,
                            committedTranscript = "Synthetic dictation sample:",
                            partialTranscript = "measuring startup latency before and after optimization…",
                            audioLevel = 0.58f,
                            durationSeconds = 12,
                            questionId = state.currentQuestion?.id,
                        ),
                    )
                    MockInterviewAction.StopRecording -> state = state.copy(
                        recording = state.recording.copy(
                            status = MockInterviewRecordingStatus.IDLE,
                            audioLevel = 0f,
                            statusMessage = null,
                            recordingAudioAvailable = true,
                            questionId = state.recording.questionId ?: state.currentQuestion?.id,
                        ),
                        voicePhase = MockInterviewVoicePhase.IDLE,
                    )
                    MockInterviewAction.PlayRecording -> state = state.copy(
                        recording = state.recording.copy(
                            isPlayingRecording = true,
                            playbackStatusMessage = "Synthetic preview: playing original answer.",
                        ),
                    )
                    MockInterviewAction.StopPlayback -> state = state.copy(
                        recording = state.recording.copy(
                            isPlayingRecording = false,
                            playbackStatusMessage = null,
                        ),
                    )
                    MockInterviewAction.SpeakCurrentQuestion -> state = state.copy(
                        voicePhase = MockInterviewVoicePhase.SPEAKING,
                    )
                    MockInterviewAction.StopSpeaking -> state = state.copy(
                        voicePhase = MockInterviewVoicePhase.IDLE,
                    )
                    MockInterviewAction.InterruptSpeakingAndListen -> state = state.copy(
                        voicePhase = MockInterviewVoicePhase.LISTENING,
                        recording = MockInterviewRecordingState(
                            status = MockInterviewRecordingStatus.RECORDING,
                            committedTranscript = "Synthetic dictation sample:",
                            partialTranscript = "answering before the interviewer finishes…",
                            audioLevel = 0.52f,
                            durationSeconds = 3,
                        ),
                    )
                    MockInterviewAction.RequestEvaluateAnswers,
                    MockInterviewAction.RequestReEvaluate,
                    -> applyPreset("report")
                    MockInterviewAction.ReturnToSetup -> state = state.copy(stage = MockInterviewUiStage.SETUP)
                    MockInterviewAction.ReturnToAnswering -> state = state.copy(
                        stage = MockInterviewUiStage.ANSWERING,
                        recording = MockInterviewRecordingState(),
                    )
                    is MockInterviewAction.CopySuggestedAnswer -> state = state.copy(
                        notice = "Synthetic preview: copy callback dispatched for ${action.questionId}.",
                    )
                    is MockInterviewAction.StartWeaknessTraining -> {
                        applyPreset("answering")
                        state = state.copy(
                            notice = "Synthetic preview: weakness training session dispatched (${action.weaknessId}).",
                        )
                    }
                    is MockInterviewAction.ResumeHistorySession -> {
                        val item = state.history.firstOrNull { it.sessionId == action.sessionId }
                        if (item?.hasReport == true) {
                            applyPreset("report")
                        } else {
                            applyPreset("answering")
                        }
                    }
                    is MockInterviewAction.DeleteHistorySession -> state = state.copy(
                        history = state.history.filterNot { it.sessionId == action.sessionId },
                    )
                    is MockInterviewAction.RetryError -> when (action.retryAction) {
                        MockInterviewRetryAction.EVALUATE_ANSWERS -> applyPreset("report")
                        MockInterviewRetryAction.GENERATE_QUESTIONS -> applyPreset("answering")
                        else -> state = state.copy(error = null)
                    }
                    MockInterviewAction.DismissError -> state = state.copy(error = null)
                    MockInterviewAction.DismissNotice -> state = state.copy(notice = null)
                }
            },
        )
    }
}
