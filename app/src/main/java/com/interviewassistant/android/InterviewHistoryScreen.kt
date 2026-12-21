package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Tab 3 ("History") main content inside Scheme B InterviewScreen.
 * Covers HIS-01 (session list across restarts), HIS-02 (quick edit active session metadata),
 * HIS-03/10 (status pills + entry to Privacy & Backup), and HIS-07 (full-text search & filtering).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HistoryTabContent(
    historyController: InterviewHistoryController,
    liveSessionBusy: Boolean,
    onStartNewLiveSession: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenSettings: () -> Unit,
    noticeText: String,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val historyState by historyController.state.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var kindFilterKey by rememberSaveable { mutableStateOf("all") }
    var editingActiveMeta by rememberSaveable { mutableStateOf(false) }
    var activeMetaDialogError by rememberSaveable { mutableStateOf<String?>(null) }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = searchExpanded) { searchExpanded = false }

    val kindFilter = when (kindFilterKey) {
        "live" -> InterviewSessionKind.LIVE
        "mock" -> InterviewSessionKind.MOCK
        else -> null
    }
    val matches = remember(historyState.sessions, query, kindFilter) {
        InterviewHistorySearch.search(historyState.sessions, query, kindFilter)
    }

    if (editingActiveMeta) {
        val active = historyState.activeLiveSession
        SessionMetadataEditDialog(
            initialCompany = active?.company.orEmpty(),
            initialPosition = active?.position.orEmpty(),
            initialRound = active?.round.orEmpty(),
            errorMessage = activeMetaDialogError ?: historyState.lastError,
            onDismiss = {
                activeMetaDialogError = null
                editingActiveMeta = false
            },
            onSave = { company, position, round ->
                val result = if (active != null) {
                    historyController.updateSessionMetadata(active.id, company, position, round)
                } else {
                    historyController.startNewLiveSessionDetailed(
                        company = company,
                        position = position,
                        round = round,
                        persistImmediately = true,
                    )
                }
                if (result.isFailure) {
                    activeMetaDialogError = result.exceptionOrNull()?.message
                        ?: historyController.state.value.lastError
                        ?: "保存场次信息失败，请检查存储后重试"
                    return@SessionMetadataEditDialog
                }
                activeMetaDialogError = null
                editingActiveMeta = false
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Status & Privacy/Backup Hub Card
        SchemeBCard(
            title = stringResource(R.string.history_hub_title),
            subtitle = stringResource(R.string.history_hub_subtitle),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SchemeBStatusPill(
                    label = stringResource(
                        if (historyState.recordingEnabled) R.string.history_status_recording_on
                        else R.string.history_status_recording_off,
                    ),
                    tone = if (historyState.recordingEnabled) SchemeBStatusTone.SUCCESS else SchemeBStatusTone.WARNING,
                )
                SchemeBStatusPill(
                    label = stringResource(
                        if (historyState.transcriptTimelineAuthorized) R.string.history_status_timeline_on
                        else R.string.history_status_timeline_off,
                    ),
                    tone = if (historyState.transcriptTimelineAuthorized) SchemeBStatusTone.IRIS else SchemeBStatusTone.MUTED_DASHED,
                )
            }

            if (historyState.historyLoadFailed || historyState.restoreRecoveryPending || historyState.hasPendingCleanup) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = palette.semanticDangerBg,
                    border = BorderStroke(1.dp, palette.semanticDangerBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!historyState.lastError.isNullOrBlank()) {
                            Text(
                                text = runtimeMessage(historyState.lastError!!),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.semanticDangerInk,
                            )
                        }
                        if (historyState.historyLoadFailed) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_load_history),
                                irisTint = true,
                                onClick = { historyController.retryLoadHistory() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (historyState.restoreRecoveryPending) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_restore_recovery),
                                irisTint = true,
                                onClick = { historyController.retryInterruptedRestoreRecovery() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (historyState.hasPendingCleanup && !historyState.restoreRecoveryPending) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_pending_cleanup),
                                irisTint = true,
                                onClick = { historyController.retryPendingCleanup() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            if (!historyState.recordingEnabled) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = palette.semanticWarningBg,
                    border = BorderStroke(1.dp, palette.semanticWarningBorder),
                ) {
                    Text(
                        text = stringResource(R.string.history_recording_off_banner),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            // Active live session quick bar
            val active = historyState.activeLiveSession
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
                        text = stringResource(R.string.history_active_session_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.inkSecondary,
                    )
                    Text(
                        text = active?.displayTitle(
                            defaultLiveTitle = stringResource(R.string.history_default_live_title),
                            defaultMockTitle = stringResource(R.string.history_default_mock_title),
                        ) ?: stringResource(R.string.history_active_session_none),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.inkPrimary,
                    )
                    SchemeBResponsiveTwoButtons(
                        first = { mod ->
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_edit_meta),
                                enabled = historyState.recordingEnabled,
                                onClick = { editingActiveMeta = true },
                                modifier = mod,
                            )
                        },
                        second = { mod ->
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_new_session),
                                enabled = !liveSessionBusy,
                                onClick = onStartNewLiveSession,
                                modifier = mod,
                            )
                        },
                    )
                }
            }

            SchemeBSecondaryButton(
                text = stringResource(R.string.history_action_settings_backup),
                irisTint = true,
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Full-Text Search & Filter Card (HIS-07)
        SchemeBCollapsibleCard(
            title = stringResource(R.string.history_search_section_title),
            subtitle = if (query.isNotBlank()) {
                stringResource(R.string.history_search_count, matches.size)
            } else {
                stringResource(R.string.history_search_section_summary)
            },
            expanded = searchExpanded,
            onToggle = { searchExpanded = !searchExpanded },
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.history_search_label)) },
                trailingIcon = if (query.isNotBlank()) {
                    {
                        TextButton(onClick = { query = "" }) {
                            Text(stringResource(R.string.history_search_clear))
                        }
                    }
                } else {
                    null
                },
            )
            SchemeBSegmentedControl(
                options = listOf(
                    "all" to stringResource(R.string.history_filter_all),
                    "live" to stringResource(R.string.history_filter_live),
                    "mock" to stringResource(R.string.history_filter_mock),
                ),
                selected = kindFilterKey,
                onSelect = { kindFilterKey = it },
            )
            if (query.isNotBlank()) {
                Text(
                    text = stringResource(R.string.history_search_count, matches.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accentIris,
                )
            }
        }

        // Session List
        if (matches.isEmpty()) {
            SchemeBCard {
                Text(
                    text = stringResource(
                        if (query.isNotBlank()) R.string.history_search_empty else R.string.history_empty_list,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                )
            }
        } else {
            matches.forEach { match ->
                HistorySessionListCard(
                    match = match,
                    isActiveLive = match.session.id == historyState.activeLiveSessionId,
                    onClick = { onOpenSession(match.session.id) },
                )
            }
        }

        val combinedNotice = historyState.lastError ?: historyState.lastNotice ?: noticeText.takeIf(String::isNotBlank)
        if (!combinedNotice.isNullOrBlank()) {
            Surface(
                color = if (historyState.lastError != null) palette.semanticDangerBg else palette.accentIrisSoft,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(
                    1.dp,
                    if (historyState.lastError != null) palette.semanticDangerBorder else palette.accentIrisBorder,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = runtimeMessage(combinedNotice),
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (historyState.lastError != null) palette.semanticDangerInk else palette.inkPrimary,
                )
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistorySessionListCard(
    match: HistorySearchMatch,
    isActiveLive: Boolean,
    onClick: () -> Unit,
) {
    val palette = schemeBColors()
    val session = match.session
    val title = session.displayTitle(
        defaultLiveTitle = stringResource(R.string.history_default_live_title),
        defaultMockTitle = stringResource(R.string.history_default_mock_title),
    )
    val dateText = remember(session.startedAtEpochMs) {
        InterviewHistoryExporter.formatTimestamp(session.startedAtEpochMs, "yyyy-MM-dd HH:mm")
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = palette.surfaceCard,
        border = BorderStroke(
            1.dp,
            if (isActiveLive) palette.accentIrisBorder else palette.borderHairline,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SchemeBChevronRightIcon(tint = palette.accentIris, size = 18.dp)
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SchemeBStatusPill(
                    label = stringResource(
                        if (session.kind == InterviewSessionKind.MOCK) R.string.history_kind_mock
                        else R.string.history_kind_live,
                    ),
                    tone = if (session.kind == InterviewSessionKind.MOCK) SchemeBStatusTone.IRIS else SchemeBStatusTone.SUCCESS,
                )
                if (session.aiReview != null) {
                    SchemeBStatusPill(
                        label = stringResource(R.string.history_badge_reviewed),
                        tone = SchemeBStatusTone.IRIS,
                    )
                }
                if (session.transcriptTimeline.isNotEmpty()) {
                    SchemeBStatusPill(
                        label = stringResource(R.string.history_badge_timeline_count, session.transcriptTimeline.size),
                        tone = SchemeBStatusTone.MUTED_DASHED,
                    )
                }
            }

            val dateLine = buildString {
                append(dateText)
                session.durationMs?.let { duration ->
                    append(" · ")
                    append(stringResource(R.string.history_duration_value, InterviewHistoryExporter.formatDuration(duration)))
                }
                append(" · ")
                append(stringResource(R.string.history_session_counts, session.turns.size, session.recordedCandidateAnswerCount))
            }
            Text(
                text = dateLine,
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )

            if (match.matchCount > 0) {
                val fieldLabels = match.matchedFields.map { field ->
                    when (field) {
                        HistorySearchField.METADATA -> stringResource(R.string.history_field_metadata)
                        HistorySearchField.QUESTION -> stringResource(R.string.history_field_question)
                        HistorySearchField.AI_SUGGESTION -> stringResource(R.string.history_field_ai_suggestion)
                        HistorySearchField.CANDIDATE_ANSWER -> stringResource(R.string.history_field_candidate_answer)
                        HistorySearchField.TRANSCRIPT -> stringResource(R.string.history_field_transcript)
                        HistorySearchField.AI_REVIEW -> stringResource(R.string.history_field_ai_review)
                    }
                }.joinToString(" · ")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = palette.accentIrisSoft,
                    border = BorderStroke(1.dp, palette.accentIrisBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${stringResource(R.string.history_match_hits, match.matchCount)} · $fieldLabels",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.accentIris,
                        )
                        if (match.snippet.isNotBlank()) {
                            Text(
                                text = match.snippet,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Full-screen Session Detail & Post-Interview Review screen (HIS-02, HIS-03, HIS-04, HIS-05, HIS-06, HIS-08, HIS-10).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HistorySessionDetailScreen(
    sessionId: String,
    historyController: InterviewHistoryController,
    credentials: Credentials,
    onExportSession: (InterviewHistorySession, HistoryExportFormat) -> Unit,
    onOpenPrivacySettings: () -> Unit,
    onBack: () -> Unit,
    studyBookController: StudyBookController? = null,
) {
    BackHandler(onBack = onBack)
    val palette = schemeBColors()
    val historyState by historyController.state.collectAsState()
    val session = historyState.sessions.firstOrNull { it.id == sessionId }

    if (session == null) {
        if (sessionId in historyState.deletedSessionTombstones && historyState.lastError != null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(historyState.lastError.orEmpty(), color = schemeBColors().semanticDangerInk)
                SchemeBSecondaryButton(
                    text = stringResource(R.string.history_delete_confirm),
                    onClick = { historyController.deleteSession(sessionId) },
                )
                SchemeBSecondaryButton(text = stringResource(R.string.action_cancel), onClick = onBack)
            }
        } else {
            onBack()
        }
        return
    }

    var activeTab by rememberSaveable(sessionId) { mutableStateOf("questions") }
    var currentQuestionIndex by rememberSaveable(sessionId) { mutableIntStateOf(0) }
    var showEditMeta by rememberSaveable(sessionId) { mutableStateOf(false) }
    var showExportDialog by rememberSaveable(sessionId) { mutableStateOf(false) }
    var showDeleteConfirm by rememberSaveable(sessionId) { mutableStateOf(false) }
    var editingTurnId by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }

    val safeIndex = currentQuestionIndex.coerceIn(0, (session.turns.size - 1).coerceAtLeast(0))
    val title = session.displayTitle(
        defaultLiveTitle = stringResource(R.string.history_default_live_title),
        defaultMockTitle = stringResource(R.string.history_default_mock_title),
    )

    if (showEditMeta) {
        var detailMetaError by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
        SessionMetadataEditDialog(
            initialCompany = session.company,
            initialPosition = session.position,
            initialRound = session.round,
            errorMessage = detailMetaError ?: historyState.lastError,
            onDismiss = {
                detailMetaError = null
                showEditMeta = false
            },
            onSave = { company, position, round ->
                val result = historyController.updateSessionMetadata(session.id, company, position, round)
                if (result.isSuccess) {
                    detailMetaError = null
                    showEditMeta = false
                } else {
                    detailMetaError = result.exceptionOrNull()?.message
                        ?: historyController.state.value.lastError
                        ?: "场次信息保存失败，请重试"
                }
            },
        )
    }

    editingTurnId?.let { turnId ->
        val turn = session.turns.firstOrNull { it.id == turnId }
        if (turn != null) {
            CandidateAnswerEditDialog(
                question = turn.question,
                initialAnswer = turn.candidateActualAnswer,
                errorMessage = historyState.lastError,
                onDismiss = { editingTurnId = null },
                onSave = { updatedAnswer ->
                    if (historyController.updateCandidateActualAnswer(session.id, turn.id, updatedAnswer).isSuccess) editingTurnId = null
                },
            )
        } else {
            editingTurnId = null
        }
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text(stringResource(R.string.history_export_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.history_export_privacy_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_export_markdown),
                        irisTint = true,
                        onClick = {
                            showExportDialog = false
                            onExportSession(session, HistoryExportFormat.MARKDOWN)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_export_pdf),
                        irisTint = true,
                        onClick = {
                            showExportDialog = false
                            onExportSession(session, HistoryExportFormat.PDF)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_export_json),
                        onClick = {
                            showExportDialog = false
                            onExportSession(session, HistoryExportFormat.JSON)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showExportDialog = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.history_delete_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = stringResource(R.string.history_delete_dialog_text, title), style = MaterialTheme.typography.bodyMedium)
                    historyState.lastError?.let { Text(it, color = palette.semanticDangerInk, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (historyController.deleteSession(session.id)) {
                            showDeleteConfirm = false
                            onBack()
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.history_delete_confirm), color = palette.semanticDangerInk)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        historyState.lastError?.let { error ->
            Text(error, color = palette.semanticDangerInk, style = MaterialTheme.typography.bodySmall)
        }
        SchemeBSubPageTopBar(
            title = title,
            backLabel = stringResource(R.string.history_detail_back),
            onBack = onBack,
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { showEditMeta = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.history_action_edit_meta), color = palette.accentIris)
                    }
                    TextButton(onClick = { showExportDialog = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.history_action_export), color = palette.accentIris)
                    }
                }
            },
        )

        val detailDateLine = buildString {
            append(stringResource(
                R.string.history_detail_started_at,
                InterviewHistoryExporter.formatTimestamp(session.startedAtEpochMs, "yyyy-MM-dd HH:mm"),
            ))
            session.endedAtEpochMs?.let { endedAt ->
                append(" · ")
                append(stringResource(
                    R.string.history_detail_ended_at,
                    InterviewHistoryExporter.formatTimestamp(endedAt, "yyyy-MM-dd HH:mm"),
                ))
            }
            session.durationMs?.let { duration ->
                append(" · ")
                append(stringResource(R.string.history_duration_value, InterviewHistoryExporter.formatDuration(duration)))
            }
            append(" · ")
            append(stringResource(R.string.history_session_counts, session.turns.size, session.recordedCandidateAnswerCount))
        }
        Text(
            text = detailDateLine,
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )

        SchemeBSegmentedControl(
            options = listOf(
                "questions" to stringResource(R.string.history_detail_tab_questions),
                "review" to stringResource(R.string.history_detail_tab_review),
                "timeline" to stringResource(R.string.history_detail_tab_timeline),
            ),
            selected = activeTab,
            onSelect = { activeTab = it },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (activeTab) {
                "questions" -> QuestionByQuestionSection(
                    session = session,
                    currentIndex = safeIndex,
                    onSelectIndex = { currentQuestionIndex = it },
                    onEditCandidateAnswer = { turnId -> editingTurnId = turnId },
                    studyBookController = studyBookController,
                )
                "review" -> WholeSessionReviewSection(
                    session = session,
                    credentials = credentials,
                    isReviewing = historyState.reviewingSessionId == session.id,
                    reviewError = historyState.reviewErrorBySessionId[session.id],
                    onTriggerReview = { historyController.triggerAiReview(session.id, credentials) },
                    onCancelReview = { historyController.cancelAiReview() },
                )
                else -> TranscriptTimelineSection(
                    session = session,
                    timelineAuthorized = historyState.transcriptTimelineAuthorized,
                    onOpenSettings = onOpenPrivacySettings,
                )
            }

            SchemeBDangerButton(
                text = stringResource(R.string.history_action_delete_session),
                onClick = { showDeleteConfirm = true },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionByQuestionSection(
    session: InterviewHistorySession,
    currentIndex: Int,
    onSelectIndex: (Int) -> Unit,
    onEditCandidateAnswer: (String) -> Unit,
    studyBookController: StudyBookController?,
) {
    val palette = schemeBColors()
    if (session.turns.isEmpty()) {
        SchemeBCard {
            Text(
                text = stringResource(R.string.history_q_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkSecondary,
            )
        }
        return
    }

    val turn = session.turns[currentIndex]
    val qReview = session.aiReview?.questionReviews?.firstOrNull { it.turnId == turn.id }

    SchemeBCard(
        title = stringResource(R.string.history_q_progress, currentIndex + 1, session.turns.size),
    ) {
        if (session.turns.size > 1) {
            SchemeBResponsiveTwoButtons(
                first = { mod ->
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_q_prev),
                        enabled = currentIndex > 0,
                        onClick = { onSelectIndex(currentIndex - 1) },
                        modifier = mod,
                    )
                },
                second = { mod ->
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_q_next),
                        enabled = currentIndex < session.turns.lastIndex,
                        onClick = { onSelectIndex(currentIndex + 1) },
                        modifier = mod,
                    )
                },
            )
        }

        // Question header
        Text(
            text = turn.question,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = palette.inkPrimary,
        )
        if (turn.questionTranslation.isNotBlank()) {
            Text(
                text = stringResource(R.string.asr_bilingual_translation_inline, turn.questionTranslation),
                style = MaterialTheme.typography.bodySmall,
                color = palette.accentIris,
            )
        }
        if (turn.rawQuestion.isNotBlank() && turn.rawQuestion != turn.question) {
            Text(
                text = stringResource(R.string.asr_raw_transcript_inline, turn.rawQuestion),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
            )
        }

        HorizontalDivider(color = palette.borderHairline)

        // 1. AI Suggested Answer (strictly badged as AI suggestion, NOT candidate's actual answer)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = palette.surfaceSubtle,
            border = BorderStroke(1.dp, palette.borderHairline),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.history_ai_suggestion_heading),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.inkPrimary,
                    )
                    SchemeBStatusPill(
                        label = stringResource(R.string.history_ai_suggestion_badge),
                        tone = SchemeBStatusTone.IRIS,
                    )
                    val styleRes = when (turn.englishSpokenStyle) {
                        EnglishSpokenStyle.SIMPLE_SPOKEN.wireValue -> R.string.bil_style_simple_spoken
                        EnglishSpokenStyle.NATURAL.wireValue -> R.string.bil_style_natural
                        EnglishSpokenStyle.PROFESSIONAL.wireValue -> R.string.bil_style_professional
                        else -> null
                    }
                    if (styleRes != null) {
                        SchemeBStatusPill(
                            label = stringResource(styleRes),
                            tone = SchemeBStatusTone.MUTED_DASHED,
                        )
                    }
                }
                if (turn.aiSuggestedAnswer.isNotBlank()) {
                    if (turn.aiSuggestedAnswerChinese.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.bil_history_english_ai_label),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accentIris,
                        )
                    }
                    SchemeBFormattedAnswer(text = turn.aiSuggestedAnswer)
                    if (turn.aiSuggestedAnswerChinese.isNotBlank()) {
                        HorizontalDivider(color = palette.borderHairline)
                        Text(
                            text = stringResource(R.string.bil_history_chinese_ai_label),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.inkSecondary,
                        )
                        SchemeBFormattedAnswer(text = turn.aiSuggestedAnswerChinese)
                    }
                } else {
                    Text(
                        text = stringResource(R.string.history_ai_suggestion_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                }
            }
        }

        if (turn.localKnowledgeSources.isNotEmpty()) {
            HorizontalDivider(color = palette.borderHairline)
            Text(
                text = stringResource(R.string.local_kb_live_sources_title),
                style = MaterialTheme.typography.labelMedium,
                color = palette.inkSecondary,
            )
            localKnowledgeSourceDisplayEntries(turn.localKnowledgeSources).forEach { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
            }
        }

        // 2. Candidate Actual Answer (strictly separated with evidence badge + manual supplement action)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = if (turn.hasCandidateAnswerEvidence) palette.semanticSuccessBg else palette.semanticWarningBg,
            border = BorderStroke(
                1.dp,
                if (turn.hasCandidateAnswerEvidence) palette.semanticSuccessBorder else palette.semanticWarningBorder,
            ),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.history_candidate_answer_heading),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.inkPrimary,
                    )
                    SchemeBStatusPill(
                        label = stringResource(
                            if (turn.hasCandidateAnswerEvidence) R.string.history_candidate_badge_recorded
                            else R.string.history_candidate_badge_missing,
                        ),
                        tone = if (turn.hasCandidateAnswerEvidence) SchemeBStatusTone.SUCCESS else SchemeBStatusTone.WARNING,
                    )
                }
                if (turn.hasCandidateAnswerEvidence) {
                    val sourceLabel = when (turn.candidateAnswerSource) {
                        CandidateAnswerSource.MANUAL_SUPPLEMENT -> stringResource(R.string.history_candidate_source_manual)
                        CandidateAnswerSource.MOCK_USER_ANSWER -> stringResource(R.string.history_candidate_source_mock)
                        CandidateAnswerSource.VERIFIED_SELF_TRANSCRIPT -> stringResource(R.string.history_candidate_source_transcript)
                        CandidateAnswerSource.NONE -> ""
                    }
                    if (sourceLabel.isNotBlank()) {
                        Text(
                            text = sourceLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.semanticSuccess,
                        )
                    }
                    Text(
                        text = turn.candidateActualAnswer,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkPrimary,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.history_candidate_answer_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                    )
                }
                SchemeBSecondaryButton(
                    text = stringResource(
                        if (turn.hasCandidateAnswerEvidence) R.string.history_action_edit_candidate_answer
                        else R.string.history_action_add_candidate_answer,
                    ),
                    irisTint = !turn.hasCandidateAnswerEvidence,
                    onClick = { onEditCandidateAnswer(turn.id) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        studyBookController?.let { controller ->
            StudyFavoriteButton(
                controller = controller,
                question = turn.question,
                answer = turn.aiSuggestedAnswer.ifBlank { turn.candidateActualAnswer },
                sourceType = StudySourceType.HISTORY,
                sourceId = "${session.id}:${turn.id}",
                sourceTitle = stringResource(R.string.study_book_source_history_title),
            )
        }

        // 3. Per-question AI review feedback (if generated)
        if (qReview != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.history_q_review_heading),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.inkPrimary,
                        )
                        SchemeBStatusPill(
                            label = stringResource(
                                if (qReview.evidenceStatus == AnswerEvidenceStatus.RECORDED) {
                                    R.string.history_q_review_evidence_recorded
                                } else {
                                    R.string.history_q_review_evidence_missing
                                },
                            ),
                            tone = if (qReview.evidenceStatus == AnswerEvidenceStatus.RECORDED) {
                                SchemeBStatusTone.SUCCESS
                            } else {
                                SchemeBStatusTone.WARNING
                            },
                        )
                    }
                    Text(
                        text = qReview.assessment,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkPrimary,
                    )
                    if (qReview.improvementSuggestions.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.history_q_review_improvements),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.accentIris,
                        )
                        qReview.improvementSuggestions.forEach { tip ->
                            Text("• $tip", style = MaterialTheme.typography.bodySmall, color = palette.inkPrimary)
                        }
                    }
                    if (qReview.followUpRecommendations.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.history_q_review_followups),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.accentIris,
                        )
                        qReview.followUpRecommendations.forEach { follow ->
                            Text("• $follow", style = MaterialTheme.typography.bodySmall, color = palette.inkPrimary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WholeSessionReviewSection(
    session: InterviewHistorySession,
    credentials: Credentials,
    isReviewing: Boolean,
    reviewError: String?,
    onTriggerReview: () -> Unit,
    onCancelReview: () -> Unit,
) {
    val palette = schemeBColors()
    val provider = selectedTextProvider(credentials)
    val missingCount = session.turns.size - session.recordedCandidateAnswerCount

    SchemeBCard(
        title = stringResource(R.string.history_review_card_title),
        subtitle = stringResource(R.string.history_review_card_subtitle),
    ) {
        Text(
            text = if (provider != null) {
                stringResource(R.string.history_review_provider_label, "${provider.name} · ${provider.model}")
            } else {
                stringResource(R.string.history_review_provider_missing)
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (provider != null) palette.accentIris else palette.semanticDangerInk,
        )

        if (session.turns.isNotEmpty() && missingCount > 0) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = palette.semanticWarningBg,
                border = BorderStroke(1.dp, palette.semanticWarningBorder),
            ) {
                Text(
                    text = stringResource(R.string.history_review_no_evidence_warning, missingCount, session.turns.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticWarning,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }

        if (isReviewing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                text = stringResource(R.string.history_review_generating),
                style = MaterialTheme.typography.bodySmall,
                color = palette.accentIris,
            )
            SchemeBDangerButton(
                text = stringResource(R.string.history_review_action_cancel),
                onClick = onCancelReview,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            SchemeBPrimaryButton(
                text = stringResource(
                    if (session.aiReview == null) R.string.history_review_action_generate
                    else R.string.history_review_action_regenerate,
                ),
                enabled = provider != null && session.turns.isNotEmpty(),
                onClick = onTriggerReview,
            )
        }

        if (!reviewError.isNullOrBlank()) {
            Text(
                text = runtimeMessage(reviewError),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
        }
    }

    val review = session.aiReview
    if (review == null) {
        SchemeBCard {
            Text(
                text = stringResource(R.string.history_review_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkSecondary,
            )
        }
    } else {
        SchemeBCard(title = stringResource(R.string.history_review_summary_heading)) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.history_review_evidence_heading),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentIris,
                    )
                    Text(
                        text = review.evidenceNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                }
            }

            Text(
                text = review.overallSummary,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkPrimary,
            )

            if (review.strengths.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.history_review_strengths_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.semanticSuccess,
                )
                review.strengths.forEach { item ->
                    Text("• $item", style = MaterialTheme.typography.bodyMedium, color = palette.inkPrimary)
                }
            }
            if (review.gapsAndRisks.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.history_review_gaps_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.semanticWarning,
                )
                review.gapsAndRisks.forEach { item ->
                    Text("• $item", style = MaterialTheme.typography.bodyMedium, color = palette.inkPrimary)
                }
            }
            if (review.actionItems.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.history_review_actions_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = palette.accentIris,
                )
                review.actionItems.forEach { item ->
                    Text("• $item", style = MaterialTheme.typography.bodyMedium, color = palette.inkPrimary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TranscriptTimelineSection(
    session: InterviewHistorySession,
    timelineAuthorized: Boolean,
    onOpenSettings: () -> Unit,
) {
    val palette = schemeBColors()
    SchemeBCard(title = stringResource(R.string.history_timeline_card_title)) {
        if (session.transcriptTimeline.isEmpty()) {
            Text(
                text = stringResource(
                    if (timelineAuthorized) R.string.history_timeline_empty_authorized
                    else R.string.history_timeline_unauthorized_notice,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkSecondary,
            )
            SchemeBSecondaryButton(
                text = stringResource(R.string.history_timeline_open_settings),
                irisTint = true,
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            session.transcriptTimeline.forEachIndexed { idx, entry ->
                if (idx > 0) HorizontalDivider(color = palette.borderHairline)
                val ts = InterviewHistoryExporter.formatTimestamp(entry.timestampEpochMs, "HH:mm:ss")
                val sourceLabel = when (entry.source) {
                    TranscriptEntrySource.LOCAL_ASR -> stringResource(R.string.history_source_local_asr)
                    TranscriptEntrySource.DOUBAO_ASR -> stringResource(R.string.history_source_doubao_asr)
                    TranscriptEntrySource.DEEPSEEK_ASR -> stringResource(R.string.history_source_deepseek_asr)
                    TranscriptEntrySource.QWEN_ASR -> stringResource(R.string.history_source_qwen_asr)
                    TranscriptEntrySource.FUN_ASR -> stringResource(R.string.history_source_fun_asr)
                    TranscriptEntrySource.TENCENT_ASR -> stringResource(R.string.history_source_tencent_asr)
                    TranscriptEntrySource.MANUAL_INPUT -> stringResource(R.string.history_source_manual)
                    TranscriptEntrySource.MOCK_MIC -> stringResource(R.string.history_source_mock_mic)
                }
                val speakerLabel = when (entry.speaker) {
                    SpeakerIdentity.SELF -> stringResource(R.string.history_speaker_self)
                    SpeakerIdentity.OTHER -> stringResource(R.string.history_speaker_other)
                    SpeakerIdentity.UNCERTAIN -> stringResource(R.string.history_speaker_uncertain)
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = ts,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.accentIris,
                        )
                        Text(
                            text = "$sourceLabel · $speakerLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Text(
                        text = entry.correctedText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkPrimary,
                    )
                    if (entry.rawText.isNotBlank() && entry.rawText != entry.correctedText) {
                        Text(
                            text = stringResource(R.string.asr_raw_transcript_inline, entry.rawText),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkMuted,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-screen History Privacy, Retention & Cross-Device Backup Settings screen (HIS-03, HIS-09, HIS-10).
 */
@Composable
internal fun HistorySettingsScreen(
    historyController: InterviewHistoryController,
    pendingRestorePreview: HistoryBackupPreview?,
    backupFeedback: String?,
    onRequestBackupExport: () -> Unit,
    onRequestBackupImport: () -> Unit,
    onConfirmBackupRestore: () -> Unit,
    onDismissBackupRestore: () -> Unit,
    onBack: () -> Unit,
    restoreInProgress: Boolean = false,
) {
    BackHandler(onBack = onBack)
    val palette = schemeBColors()
    val state by historyController.state.collectAsState()
    var showExportPrivacyConfirm by rememberSaveable { mutableStateOf(false) }
    var retentionNotice by rememberSaveable { mutableStateOf("") }
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }
    var retentionExpanded by rememberSaveable { mutableStateOf(false) }
    var backupExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = privacyExpanded || retentionExpanded || backupExpanded) {
        privacyExpanded = false
        retentionExpanded = false
        backupExpanded = false
    }

    if (showExportPrivacyConfirm) {
        AlertDialog(
            onDismissRequest = { showExportPrivacyConfirm = false },
            title = { Text(stringResource(R.string.history_backup_export_confirm_title)) },
            text = {
                Text(
                    text = stringResource(R.string.history_backup_export_confirm_body, state.sessions.size),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !restoreInProgress && !state.restoreRecoveryPending && !state.historyLoadFailed,
                    onClick = {
                        showExportPrivacyConfirm = false
                        onRequestBackupExport()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.history_backup_export_confirm_action), color = palette.accentIris)
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportPrivacyConfirm = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (pendingRestorePreview != null) {
        AlertDialog(
            onDismissRequest = { if (!restoreInProgress) onDismissBackupRestore() },
            title = { Text(stringResource(R.string.history_backup_import_preview_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(
                            R.string.history_backup_import_preview_body,
                            pendingRestorePreview.sourceAppVersion,
                            pendingRestorePreview.incomingCount,
                            pendingRestorePreview.addedCount,
                            pendingRestorePreview.mergedCount,
                            pendingRestorePreview.unchangedCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (pendingRestorePreview.warnings.isNotEmpty()) {
                        Text(
                            text = pendingRestorePreview.warnings.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticWarning,
                        )
                    }
                    if (restoreInProgress) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = stringResource(R.string.history_backup_restoring),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmBackupRestore,
                    enabled = !restoreInProgress,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.history_backup_import_confirm_action), color = palette.accentIris)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissBackupRestore,
                    enabled = !restoreInProgress,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SchemeBSubPageTopBar(
            title = stringResource(R.string.history_settings_title),
            backLabel = stringResource(R.string.history_detail_back),
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Explicit error banner + recovery/cleanup retry controls (P1-1, P1-2, P1-4, P2-3)
            if (!state.lastError.isNullOrBlank() || state.restoreRecoveryPending || state.historyLoadFailed || state.hasPendingCleanup) {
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
                        if (!state.lastError.isNullOrBlank()) {
                            Text(
                                text = runtimeMessage(state.lastError!!),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.semanticDangerInk,
                            )
                        }
                        if (state.historyLoadFailed) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_load_history),
                                irisTint = true,
                                onClick = { historyController.retryLoadHistory() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (state.restoreRecoveryPending) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_restore_recovery),
                                irisTint = true,
                                onClick = { historyController.retryInterruptedRestoreRecovery() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (state.hasPendingCleanup && !state.restoreRecoveryPending) {
                            SchemeBSecondaryButton(
                                text = stringResource(R.string.history_action_retry_pending_cleanup),
                                irisTint = true,
                                onClick = { historyController.retryPendingCleanup() },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            // Recording & Transcript Timeline Authorization (HIS-03 & HIS-10)
            val privacyStatusSummary = stringResource(
                if (state.recordingEnabled) R.string.history_status_recording_on
                else R.string.history_status_recording_off,
            ) + " · " + stringResource(
                if (state.transcriptTimelineAuthorized) R.string.history_status_timeline_on
                else R.string.history_status_timeline_off,
            )
            SchemeBCollapsibleCard(
                title = stringResource(R.string.history_settings_privacy_section_title),
                subtitle = privacyStatusSummary,
                expanded = privacyExpanded,
                onToggle = { privacyExpanded = !privacyExpanded },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.history_settings_recording_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = stringResource(R.string.history_settings_recording_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Switch(
                        checked = state.recordingEnabled,
                        onCheckedChange = { historyController.setRecordingEnabled(it) },
                    )
                }

                HorizontalDivider(color = palette.borderHairline)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.history_settings_timeline_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = stringResource(R.string.history_settings_timeline_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Switch(
                        checked = state.transcriptTimelineAuthorized,
                        enabled = state.recordingEnabled,
                        onCheckedChange = { historyController.setTranscriptTimelineAuthorized(it) },
                    )
                }
                if (state.hasPendingPrivacySettingsSync) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.history_action_retry_privacy_sync),
                        onClick = { historyController.retryPendingPrivacySettingsSync() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Retention Policy (HIS-10, P2-3)
            val purgedMsgTemplate = stringResource(R.string.history_retention_purged_notice, 0)
            val updatedMsg = stringResource(R.string.history_retention_updated_notice)
            var retentionNoticeIsError by rememberSaveable { mutableStateOf(false) }
            val currentRetentionLabel = stringResource(
                when (state.retentionPolicy) {
                    HistoryRetentionPolicy.DAYS_7 -> R.string.history_retention_7d
                    HistoryRetentionPolicy.DAYS_30 -> R.string.history_retention_30d
                    HistoryRetentionPolicy.DAYS_90 -> R.string.history_retention_90d
                    HistoryRetentionPolicy.FOREVER -> R.string.history_retention_forever
                },
            )
            SchemeBCollapsibleCard(
                title = stringResource(R.string.history_settings_retention_title),
                subtitle = stringResource(R.string.history_retention_current, currentRetentionLabel),
                expanded = retentionExpanded,
                onToggle = { retentionExpanded = !retentionExpanded },
            ) {
                Text(
                    text = stringResource(R.string.history_settings_retention_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBSegmentedControl(
                    options = listOf(
                        HistoryRetentionPolicy.DAYS_7.wireValue to stringResource(R.string.history_retention_7d),
                        HistoryRetentionPolicy.DAYS_30.wireValue to stringResource(R.string.history_retention_30d),
                        HistoryRetentionPolicy.DAYS_90.wireValue to stringResource(R.string.history_retention_90d),
                        HistoryRetentionPolicy.FOREVER.wireValue to stringResource(R.string.history_retention_forever),
                    ),
                    selected = state.retentionPolicy.wireValue,
                    onSelect = { wire ->
                        val policy = HistoryRetentionPolicy.fromWire(wire)
                        val outcome = historyController.setRetentionPolicy(policy)
                        if (!outcome.isCompleteSuccess) {
                            retentionNoticeIsError = true
                            retentionNotice = outcome.errorMessage ?: "保留期限应用失败，请重试"
                        } else {
                            retentionNoticeIsError = false
                            retentionNotice = if (outcome.purgedCount > 0) {
                                purgedMsgTemplate.replace("0", outcome.purgedCount.toString())
                            } else {
                                updatedMsg
                            }
                        }
                    },
                )
                if (retentionNotice.isNotBlank()) {
                    Text(
                        text = retentionNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (retentionNoticeIsError) palette.semanticDangerInk else palette.accentIris,
                    )
                }
            }

            // Cross-device Backup & Restore (HIS-09)
            SchemeBCollapsibleCard(
                title = stringResource(R.string.history_backup_card_title),
                subtitle = stringResource(R.string.history_backup_collapsed_hint),
                expanded = backupExpanded,
                onToggle = { backupExpanded = !backupExpanded },
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = palette.semanticWarningBg,
                    border = BorderStroke(1.dp, palette.semanticWarningBorder),
                ) {
                    Text(
                        text = stringResource(R.string.history_backup_privacy_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                SchemeBResponsiveTwoButtons(
                    first = { mod ->
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.history_backup_action_export),
                            enabled = !restoreInProgress && !state.restoreRecoveryPending && !state.historyLoadFailed,
                            irisTint = true,
                            onClick = { showExportPrivacyConfirm = true },
                            modifier = mod,
                        )
                    },
                    second = { mod ->
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.history_backup_action_import),
                            enabled = !restoreInProgress && !state.restoreRecoveryPending && !state.historyLoadFailed,
                            onClick = onRequestBackupImport,
                            modifier = mod,
                        )
                    },
                )
                if (!backupFeedback.isNullOrBlank()) {
                    Text(
                        text = backupFeedback,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SessionMetadataEditDialog(
    initialCompany: String,
    initialPosition: String,
    initialRound: String,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (company: String, position: String, round: String) -> Unit,
) {
    var company by remember { mutableStateOf(initialCompany) }
    var position by remember { mutableStateOf(initialPosition) }
    var round by remember { mutableStateOf(initialRound) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_meta_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                errorMessage?.let { Text(it, color = schemeBColors().semanticDangerInk, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(
                    value = company,
                    onValueChange = { company = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.history_meta_company_label)) },
                )
                OutlinedTextField(
                    value = position,
                    onValueChange = { position = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.history_meta_position_label)) },
                )
                OutlinedTextField(
                    value = round,
                    onValueChange = { round = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(stringResource(R.string.history_meta_round_label)) },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(company, position, round) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.history_meta_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun CandidateAnswerEditDialog(
    question: String,
    initialAnswer: String,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(initialAnswer) }
    val palette = schemeBColors()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.history_candidate_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = question,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.history_candidate_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                errorMessage?.let { Text(it, color = palette.semanticDangerInk, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 4,
                    maxLines = 8,
                    label = { Text(stringResource(R.string.history_candidate_dialog_field)) },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(draft) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.history_meta_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
