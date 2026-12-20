@file:OptIn(ExperimentalLayoutApi::class)

package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
private fun jobStageLabel(stage: JobStage): String = stringResource(
    when (stage) {
        JobStage.SAVED -> R.string.job_stage_saved
        JobStage.APPLIED -> R.string.job_stage_applied
        JobStage.SCREENING -> R.string.job_stage_screening
        JobStage.INTERVIEW_1 -> R.string.job_stage_interview_1
        JobStage.INTERVIEW_2 -> R.string.job_stage_interview_2
        JobStage.FINAL -> R.string.job_stage_final
        JobStage.HR -> R.string.job_stage_hr
        JobStage.OFFER -> R.string.job_stage_offer
        JobStage.CLOSED -> R.string.job_stage_closed
    },
)

@Composable
private fun jobTabLabel(tab: JobAnalysisTab): String = stringResource(
    when (tab) {
        JobAnalysisTab.PROFILE -> R.string.job_tab_profile
        JobAnalysisTab.MATCH -> R.string.job_tab_match
        JobAnalysisTab.QUESTIONS -> R.string.job_tab_questions
        JobAnalysisTab.INTRO -> R.string.job_tab_intro
        JobAnalysisTab.ASK -> R.string.job_tab_ask
        JobAnalysisTab.STAR -> R.string.job_tab_star
    },
)

private fun jobTabSection(tab: JobAnalysisTab): JobAnalysisSection? = when (tab) {
    JobAnalysisTab.PROFILE -> null
    JobAnalysisTab.MATCH -> JobAnalysisSection.MATCH
    JobAnalysisTab.QUESTIONS -> JobAnalysisSection.QUESTIONS
    JobAnalysisTab.INTRO -> JobAnalysisSection.INTRO
    JobAnalysisTab.ASK -> JobAnalysisSection.ASK
    JobAnalysisTab.STAR -> JobAnalysisSection.STAR
}

@Composable
private fun jobSectionTitle(section: JobAnalysisSection): String = stringResource(
    when (section) {
        JobAnalysisSection.MATCH -> R.string.job_analysis_match_title
        JobAnalysisSection.QUESTIONS -> R.string.job_analysis_questions_title
        JobAnalysisSection.INTRO -> R.string.job_analysis_intro_title
        JobAnalysisSection.ASK -> R.string.job_analysis_ask_title
        JobAnalysisSection.STAR -> R.string.job_analysis_star_title
    },
)

@Composable
private fun jobSectionSubtitle(section: JobAnalysisSection): String = stringResource(
    when (section) {
        JobAnalysisSection.MATCH -> R.string.job_analysis_match_subtitle
        JobAnalysisSection.QUESTIONS -> R.string.job_analysis_questions_subtitle
        JobAnalysisSection.INTRO -> R.string.job_analysis_intro_subtitle
        JobAnalysisSection.ASK -> R.string.job_analysis_ask_subtitle
        JobAnalysisSection.STAR -> R.string.job_analysis_star_subtitle
    },
)

private fun JobTarget.hasResultFor(section: JobAnalysisSection): Boolean = when (section) {
    JobAnalysisSection.MATCH -> matchScore >= 0 || matchSummary.isNotBlank() || skillGapReport.isNotBlank()
    JobAnalysisSection.QUESTIONS -> predictedQuestions.isNotBlank()
    JobAnalysisSection.INTRO -> introShort.isNotBlank() || introMedium.isNotBlank() || introLong.isNotBlank()
    JobAnalysisSection.ASK -> askQuestions.isNotBlank()
    JobAnalysisSection.STAR -> starStories.isNotBlank()
}

@Composable
private fun JobResultBlock(text: String, modifier: Modifier = Modifier) {
    val palette = schemeBColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.surfaceSubtle,
        border = BorderStroke(1.dp, palette.borderHairline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.inkPrimary,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun JobSkillChips(skills: List<String>, warning: Boolean) {
    val palette = schemeBColors()
    if (skills.isEmpty()) {
        Text(
            text = stringResource(R.string.job_analysis_skill_none),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        return
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        skills.forEach { skill ->
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (warning) palette.semanticWarningBg else palette.accentIrisSoft,
                border = BorderStroke(1.dp, if (warning) palette.semanticWarningBorder else palette.accentIrisBorder),
            ) {
                Text(
                    text = skill,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (warning) palette.semanticWarning else palette.accentIris,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
internal fun JobAnalysisScreen(
    state: JobAnalysisUiState,
    onBack: () -> Unit,
    onSelectJob: (String) -> Unit,
    onCreateJob: () -> String?,
    onDeleteJob: (String) -> Unit,
    onTabChange: (JobAnalysisTab) -> Unit,
    onTitleChange: (String) -> Unit,
    onCompanyChange: (CompanyProfile) -> Unit,
    onJdChange: (String) -> Unit,
    onStageChange: (JobStage) -> Unit,
    onNotesChange: (String) -> Unit,
    onImportSessionJd: () -> Unit,
    canImportSessionJd: Boolean,
    onSyncToSessionJd: () -> Unit,
    onAnalyzeLocal: (JobAnalysisSection) -> Unit,
    onAnalyzeAi: (JobAnalysisSection) -> Unit,
    onClearSection: (JobAnalysisSection) -> Unit,
    onCancelActive: () -> Unit,
    onUrlAutoFill: (String) -> Unit,
    onPickScreenshot: () -> Unit,
    onCopy: (String) -> Unit,
    onOpenProviderSettings: () -> Unit,
    onResetStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    BackHandler(enabled = true, onBack = onBack)
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var statusExpanded by rememberSaveable { mutableStateOf(false) }
    var expandedJobId by rememberSaveable { mutableStateOf<String?>(null) }
    val effectiveExpandedJobId = resolveExpandedJobId(expandedJobId, state)
    LaunchedEffect(effectiveExpandedJobId) {
        if (expandedJobId != effectiveExpandedJobId) {
            expandedJobId = effectiveExpandedJobId
        }
    }
    val createJobAndExpand: () -> Unit = {
        val createdId = onCreateJob()
        expandedJobId = nextExpandedJobAfterCreate(expandedJobId, createdId)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SchemeBSubPageTopBar(
            title = stringResource(R.string.job_analysis_title),
            backLabel = stringResource(R.string.job_analysis_back),
            onBack = onBack,
        )

        SchemeBCard {
            Text(
                text = stringResource(
                    R.string.job_analysis_status_summary,
                    state.textProviderLabel.ifBlank { stringResource(R.string.job_analysis_not_configured) },
                    if (state.resumeName.isNotBlank()) {
                        state.resumeName
                    } else {
                        stringResource(R.string.job_analysis_status_resume_none)
                    },
                    if (state.projectNames.isNotEmpty()) {
                        stringResource(R.string.job_analysis_status_projects_count, state.projectNames.size)
                    } else {
                        stringResource(R.string.job_analysis_status_projects_none)
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { statusExpanded = !statusExpanded },
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (statusExpanded) R.string.job_analysis_status_collapse
                            else R.string.job_analysis_status_expand,
                        ),
                        color = palette.accentIris,
                    )
                }
                TextButton(
                    onClick = onOpenProviderSettings,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.job_analysis_open_settings),
                        color = palette.accentIris,
                    )
                }
            }
            if (statusExpanded) {
                HorizontalDivider(color = palette.borderHairline)
                Text(
                    text = stringResource(R.string.job_analysis_privacy_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.job_analysis_privacy_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                Text(
                    text = stringResource(
                        R.string.job_analysis_provider_text,
                        state.textProviderLabel.ifBlank { stringResource(R.string.job_analysis_not_configured) },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.job_analysis_autofill_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                Text(
                    text = stringResource(R.string.job_analysis_autofill_public_only),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                Text(
                    text = stringResource(R.string.job_analysis_autofill_screenshot_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                HorizontalDivider(color = palette.borderHairline)
                Text(
                    text = stringResource(R.string.job_analysis_sources_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = if (state.resumeName.isNotBlank()) {
                        stringResource(R.string.job_analysis_sources_resume, state.resumeName)
                    } else {
                        stringResource(R.string.job_analysis_sources_resume_none)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkPrimary,
                )
                Text(
                    text = if (state.projectNames.isNotEmpty()) {
                        stringResource(
                            R.string.job_analysis_sources_projects,
                            state.projectNames.size,
                            state.projectNames.take(6).joinToString(", "),
                        )
                    } else {
                        stringResource(R.string.job_analysis_sources_projects_none)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.job_analysis_sources_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
            }
        }

        val jobsTitle = if (state.storageCorrupted) {
            stringResource(R.string.job_analysis_storage_corrupted_title)
        } else {
            stringResource(R.string.job_analysis_jobs_title, state.jobs.size, JOB_ANALYSIS_MAX_JOBS)
        }
        if (state.storageCorrupted) {
            SchemeBCard(title = jobsTitle) {
                Text(
                    text = stringResource(R.string.job_analysis_storage_corrupted_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticDangerInk,
                )
                SchemeBDangerButton(
                    text = stringResource(R.string.job_analysis_storage_reset_action),
                    onClick = { confirmReset = true },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            val canCreateJob = !state.isBusy && state.jobs.size < JOB_ANALYSIS_MAX_JOBS
            if (state.jobs.isEmpty()) {
                SchemeBCard(title = jobsTitle) {
                    Text(
                        text = stringResource(R.string.job_analysis_jobs_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    SchemeBPrimaryButton(
                        text = stringResource(R.string.job_analysis_new_job),
                        onClick = createJobAndExpand,
                        enabled = canCreateJob,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Text(
                    text = jobsTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                    modifier = Modifier.semantics { heading() },
                )
                state.jobs.forEach { job ->
                    JobAccordionCard(
                        job = job,
                        expanded = effectiveExpandedJobId == job.id,
                        state = state,
                        onHeaderClick = {
                            val outcome = jobCardHeaderClick(expandedJobId, job.id, state)
                            if (outcome != null) {
                                expandedJobId = outcome.expandedJobId
                                outcome.selectJobId?.let(onSelectJob)
                            }
                        },
                        onTabChange = onTabChange,
                        onTitleChange = onTitleChange,
                        onCompanyChange = onCompanyChange,
                        onJdChange = onJdChange,
                        onStageChange = onStageChange,
                        onNotesChange = onNotesChange,
                        onImportSessionJd = onImportSessionJd,
                        canImportSessionJd = canImportSessionJd,
                        onSyncToSessionJd = onSyncToSessionJd,
                        onAnalyzeLocal = onAnalyzeLocal,
                        onAnalyzeAi = onAnalyzeAi,
                        onClearSection = onClearSection,
                        onCancelActive = onCancelActive,
                        onUrlAutoFill = onUrlAutoFill,
                        onPickScreenshot = onPickScreenshot,
                        onCopy = onCopy,
                        onDeleteRequest = { confirmDelete = true },
                    )
                }
                SchemeBSecondaryButton(
                    text = stringResource(R.string.job_analysis_new_job),
                    onClick = createJobAndExpand,
                    enabled = canCreateJob,
                    irisTint = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (state.error.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = palette.semanticDangerBg,
                border = BorderStroke(1.dp, palette.semanticDangerBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.job_analysis_error_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.semanticDangerInk,
                    )
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                }
            }
        }

        if (state.notice.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = palette.semanticSuccessBg,
                border = BorderStroke(1.dp, palette.semanticSuccessBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = state.notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticSuccess,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        val selectedJob = state.selectedJob
        if (confirmDelete && selectedJob != null) {
            AlertDialog(
                onDismissRequest = { confirmDelete = false },
                title = { Text(stringResource(R.string.job_analysis_delete_confirm_title)) },
                text = { Text(stringResource(R.string.job_analysis_delete_confirm_body)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmDelete = false
                            expandedJobId = nextExpandedJobAfterDelete(expandedJobId, selectedJob.id)
                            onDeleteJob(selectedJob.id)
                        },
                    ) {
                        Text(stringResource(R.string.job_analysis_delete_confirm_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmDelete = false }) {
                        Text(stringResource(R.string.job_analysis_cancel))
                    }
                },
            )
        }
        if (confirmReset && state.storageCorrupted) {
            AlertDialog(
                onDismissRequest = { confirmReset = false },
                title = { Text(stringResource(R.string.job_analysis_storage_reset_confirm_title)) },
                text = { Text(stringResource(R.string.job_analysis_storage_reset_confirm_body)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmReset = false
                            onResetStorage()
                        },
                    ) {
                        Text(stringResource(R.string.job_analysis_storage_reset_confirm_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmReset = false }) {
                        Text(stringResource(R.string.job_analysis_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun JobAccordionCard(
    job: JobTarget,
    expanded: Boolean,
    state: JobAnalysisUiState,
    onHeaderClick: () -> Unit,
    onTabChange: (JobAnalysisTab) -> Unit,
    onTitleChange: (String) -> Unit,
    onCompanyChange: (CompanyProfile) -> Unit,
    onJdChange: (String) -> Unit,
    onStageChange: (JobStage) -> Unit,
    onNotesChange: (String) -> Unit,
    onImportSessionJd: () -> Unit,
    canImportSessionJd: Boolean,
    onSyncToSessionJd: () -> Unit,
    onAnalyzeLocal: (JobAnalysisSection) -> Unit,
    onAnalyzeAi: (JobAnalysisSection) -> Unit,
    onClearSection: (JobAnalysisSection) -> Unit,
    onCancelActive: () -> Unit,
    onUrlAutoFill: (String) -> Unit,
    onPickScreenshot: () -> Unit,
    onCopy: (String) -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val palette = schemeBColors()
    val displayTitle = job.title.ifBlank { stringResource(R.string.job_analysis_unnamed_job) }
    val expandAction = stringResource(
        if (expanded) R.string.job_analysis_job_collapse_action else R.string.job_analysis_job_expand_action,
        displayTitle,
    )
    val expandState = stringResource(
        if (expanded) R.string.job_analysis_job_expanded_state else R.string.job_analysis_job_collapsed_state,
    )
    val jdSummary = stringResource(R.string.job_analysis_job_jd_summary, job.jdText.length)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = palette.surfaceCard,
        border = BorderStroke(1.dp, if (expanded) palette.accentIrisBorder else palette.borderHairline),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = onHeaderClick,
                enabled = !state.isBusy,
                color = palette.surfaceCard,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = expandAction
                        stateDescription = expandState
                    },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = displayTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = palette.inkPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (job.company.name.isNotBlank()) {
                            Text(
                                text = job.company.name,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = palette.accentIrisSoft,
                                border = BorderStroke(1.dp, palette.accentIrisBorder),
                            ) {
                                Text(
                                    text = jobStageLabel(job.stage),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.accentIris,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                            Text(
                                text = jdSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        text = if (expanded) "▴" else "▾",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.accentIris,
                    )
                }
            }
            if (expanded) {
                HorizontalDivider(color = palette.borderHairline)
                JobExpandedContent(
                    job = job,
                    state = state,
                    onTabChange = onTabChange,
                    onTitleChange = onTitleChange,
                    onCompanyChange = onCompanyChange,
                    onJdChange = onJdChange,
                    onStageChange = onStageChange,
                    onNotesChange = onNotesChange,
                    onImportSessionJd = onImportSessionJd,
                    canImportSessionJd = canImportSessionJd,
                    onSyncToSessionJd = onSyncToSessionJd,
                    onAnalyzeLocal = onAnalyzeLocal,
                    onAnalyzeAi = onAnalyzeAi,
                    onClearSection = onClearSection,
                    onCancelActive = onCancelActive,
                    onUrlAutoFill = onUrlAutoFill,
                    onPickScreenshot = onPickScreenshot,
                    onCopy = onCopy,
                    onDeleteRequest = onDeleteRequest,
                )
            }
        }
    }
}

@Composable
private fun JobExpandedContent(
    job: JobTarget,
    state: JobAnalysisUiState,
    onTabChange: (JobAnalysisTab) -> Unit,
    onTitleChange: (String) -> Unit,
    onCompanyChange: (CompanyProfile) -> Unit,
    onJdChange: (String) -> Unit,
    onStageChange: (JobStage) -> Unit,
    onNotesChange: (String) -> Unit,
    onImportSessionJd: () -> Unit,
    canImportSessionJd: Boolean,
    onSyncToSessionJd: () -> Unit,
    onAnalyzeLocal: (JobAnalysisSection) -> Unit,
    onAnalyzeAi: (JobAnalysisSection) -> Unit,
    onClearSection: (JobAnalysisSection) -> Unit,
    onCancelActive: () -> Unit,
    onUrlAutoFill: (String) -> Unit,
    onPickScreenshot: () -> Unit,
    onCopy: (String) -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val palette = schemeBColors()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            JobAnalysisTab.entries.forEach { tab ->
                FilterChip(
                    selected = state.tab == tab,
                    onClick = { onTabChange(tab) },
                    label = { Text(jobTabLabel(tab)) },
                )
            }
        }

        if (state.isBusy) {
            Text(
                text = stringResource(R.string.job_analysis_busy_edit_hint),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        }

        val running = state.runningSection
        if (running != null) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.job_analysis_ai_running) + " · " + jobSectionTitle(running),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (state.streamingOutput.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.job_analysis_streaming_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.inkSecondary,
                    )
                    JobResultBlock(state.streamingOutput)
                }
                SchemeBDangerButton(
                    text = stringResource(R.string.job_analysis_cancel_active),
                    onClick = onCancelActive,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else if (state.streamingOutput.isNotBlank() && state.tab != JobAnalysisTab.PROFILE) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.job_analysis_streaming_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                JobResultBlock(state.streamingOutput)
            }
        }

        if (state.tab == JobAnalysisTab.PROFILE) {
            JobProfileTab(
                job = job,
                busy = state.isBusy,
                autoFill = state.autoFill,
                autoFillApplied = state.autoFillApplied,
                canUseAi = state.canUseAi,
                canImportSessionJd = canImportSessionJd,
                onTitleChange = onTitleChange,
                onCompanyChange = onCompanyChange,
                onJdChange = onJdChange,
                onStageChange = onStageChange,
                onNotesChange = onNotesChange,
                onImportSessionJd = onImportSessionJd,
                onSyncToSessionJd = onSyncToSessionJd,
                onUrlAutoFill = onUrlAutoFill,
                onPickScreenshot = onPickScreenshot,
                onCancelAutoFill = onCancelActive,
                canDelete = state.runningSection == null,
                onDelete = onDeleteRequest,
            )
        } else {
            val section = jobTabSection(state.tab)
            if (section != null) {
                JobSectionTab(
                    section = section,
                    job = job,
                    busy = state.isBusy,
                    canUseAi = state.canUseAi,
                    onAnalyzeLocal = { onAnalyzeLocal(section) },
                    onAnalyzeAi = { onAnalyzeAi(section) },
                    onClear = { onClearSection(section) },
                    onCopy = onCopy,
                )
            }
        }
    }
}

@Composable
private fun jobAutoFillFieldLabelRes(field: JobAutoFillField): String = stringResource(
    when (field) {
        JobAutoFillField.TITLE -> R.string.job_analysis_autofill_field_title
        JobAutoFillField.COMPANY_NAME -> R.string.job_analysis_autofill_field_company_name
        JobAutoFillField.INDUSTRY -> R.string.job_analysis_autofill_field_industry
        JobAutoFillField.LOCATION -> R.string.job_analysis_autofill_field_location
        JobAutoFillField.COMPANY_SIZE -> R.string.job_analysis_autofill_field_company_size
        JobAutoFillField.FOCUS_AREAS -> R.string.job_analysis_autofill_field_focus_areas
        JobAutoFillField.JD_TEXT -> R.string.job_analysis_autofill_field_jd_text
        JobAutoFillField.SOURCE_NOTE -> R.string.job_analysis_autofill_field_source_note
    },
)

@Composable
private fun jobAutoFillStageText(autoFill: JobAutoFillUiState): String = stringResource(
    when (autoFill.stage) {
        JobAutoFillStage.FETCHING_URL -> R.string.job_analysis_autofill_fetching
        JobAutoFillStage.EXTRACTING -> R.string.job_analysis_autofill_extracting
        JobAutoFillStage.RECOGNIZING_SCREENSHOT -> R.string.job_analysis_autofill_recognizing
    },
)

@Composable
private fun jobAutoFillRouteText(autoFill: JobAutoFillUiState): String {
    if (autoFill.source != JobAutoFillSource.SCREENSHOT) return ""
    val provider = autoFill.providerLabel.ifBlank { stringResource(R.string.job_analysis_not_configured) }
    return when (autoFill.screenshotRoute) {
        JobAutoFillScreenshotRoute.VISION -> stringResource(R.string.job_analysis_autofill_route_vision, provider)
        JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT -> stringResource(R.string.job_analysis_autofill_route_ocr, provider)
        JobAutoFillScreenshotRoute.NONE, null -> stringResource(R.string.job_analysis_autofill_route_none)
    }
}

@Composable
private fun JobProfileTab(
    job: JobTarget,
    busy: Boolean,
    autoFill: JobAutoFillUiState?,
    autoFillApplied: List<JobAutoFillField>,
    canUseAi: Boolean,
    canImportSessionJd: Boolean,
    onTitleChange: (String) -> Unit,
    onCompanyChange: (CompanyProfile) -> Unit,
    onJdChange: (String) -> Unit,
    onStageChange: (JobStage) -> Unit,
    onNotesChange: (String) -> Unit,
    onImportSessionJd: () -> Unit,
    onSyncToSessionJd: () -> Unit,
    onUrlAutoFill: (String) -> Unit,
    onPickScreenshot: () -> Unit,
    onCancelAutoFill: () -> Unit,
    canDelete: Boolean,
    onDelete: () -> Unit,
) {
    val palette = schemeBColors()
    val editable = !busy
    val canSyncToSessionJd = job.jdText.isNotBlank()
    var url by rememberSaveable { mutableStateOf("") }
    var stageExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(editable) {
        if (!editable) stageExpanded = false
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.job_analysis_unified_profile_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkPrimary,
        )
        Text(
            text = stringResource(R.string.job_analysis_autofill_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkPrimary,
        )
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.take(JOB_AUTOFILL_MAX_URL_CHARS) },
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_autofill_url_label)) },
            placeholder = { Text(stringResource(R.string.job_analysis_autofill_url_placeholder)) },
            singleLine = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SchemeBSecondaryButton(
                text = stringResource(R.string.job_analysis_autofill_url_action_short),
                onClick = { onUrlAutoFill(url) },
                enabled = editable && canUseAi,
                irisTint = true,
                modifier = Modifier.weight(1f),
            )
            SchemeBSecondaryButton(
                text = stringResource(R.string.job_analysis_autofill_screenshot_action_short),
                onClick = onPickScreenshot,
                enabled = editable,
                modifier = Modifier.weight(1f),
            )
        }
        if (!canUseAi) {
            Text(
                text = stringResource(R.string.job_analysis_autofill_url_need_provider),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticWarning,
            )
        }
        Text(
            text = stringResource(R.string.job_analysis_autofill_compact_hint),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        if (autoFill != null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                text = jobAutoFillStageText(autoFill),
                style = MaterialTheme.typography.labelLarge,
                color = palette.inkPrimary,
            )
            val routeText = jobAutoFillRouteText(autoFill)
            if (routeText.isNotBlank()) {
                Text(
                    text = routeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
            }
            SchemeBDangerButton(
                text = stringResource(R.string.job_analysis_autofill_cancel),
                onClick = onCancelAutoFill,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (autoFillApplied.isNotEmpty()) {
            Text(
                text = stringResource(R.string.job_analysis_autofill_applied_title),
                style = MaterialTheme.typography.labelLarge,
                color = palette.inkPrimary,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                autoFillApplied.forEach { field ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = palette.accentIrisSoft,
                        border = BorderStroke(1.dp, palette.accentIrisBorder),
                    ) {
                        Text(
                            text = jobAutoFillFieldLabelRes(field),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accentIris,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = palette.borderHairline)

        Text(
            text = stringResource(R.string.job_analysis_profile_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkPrimary,
        )
        OutlinedTextField(
            value = job.title,
            onValueChange = onTitleChange,
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_title_label)) },
            placeholder = { Text(stringResource(R.string.job_analysis_title_placeholder)) },
            singleLine = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.job_analysis_stage_label),
                style = MaterialTheme.typography.labelLarge,
                color = palette.inkPrimary,
            )
            Box {
                Surface(
                    onClick = { stageExpanded = true },
                    enabled = editable,
                    shape = RoundedCornerShape(999.dp),
                    color = palette.accentIrisSoft,
                    border = BorderStroke(1.dp, palette.accentIrisBorder),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = jobStageLabel(job.stage),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accentIris,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "▾",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.accentIris,
                        )
                    }
                }
                DropdownMenu(
                    expanded = stageExpanded && editable,
                    onDismissRequest = { stageExpanded = false },
                ) {
                    JobStage.entries.forEach { stage ->
                        val selected = stage == job.stage
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = jobStageLabel(stage),
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) palette.accentIris else palette.inkPrimary,
                                )
                            },
                            leadingIcon = if (selected) {
                                { Text(text = "✓", color = palette.accentIris) }
                            } else {
                                null
                            },
                            onClick = {
                                stageExpanded = false
                                onStageChange(stage)
                            },
                            enabled = editable,
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
        }
        OutlinedTextField(
            value = job.company.name,
            onValueChange = { onCompanyChange(job.company.copy(name = it)) },
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_company_name)) },
            singleLine = true,
        )
        OutlinedTextField(
            value = job.company.industry,
            onValueChange = { onCompanyChange(job.company.copy(industry = it)) },
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_company_industry)) },
            singleLine = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = job.company.location,
                onValueChange = { onCompanyChange(job.company.copy(location = it)) },
                enabled = editable,
                modifier = Modifier.weight(1f),
                label = { Text(stringResource(R.string.job_analysis_company_location)) },
                singleLine = true,
            )
            OutlinedTextField(
                value = job.company.size,
                onValueChange = { onCompanyChange(job.company.copy(size = it)) },
                enabled = editable,
                modifier = Modifier.weight(1f),
                label = { Text(stringResource(R.string.job_analysis_company_size)) },
                singleLine = true,
            )
        }
        OutlinedTextField(
            value = job.company.sourceNote,
            onValueChange = { onCompanyChange(job.company.copy(sourceNote = it)) },
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_company_source)) },
            placeholder = { Text(stringResource(R.string.job_analysis_company_source_placeholder)) },
            minLines = 2,
            maxLines = 4,
        )
        OutlinedTextField(
            value = job.company.notes,
            onValueChange = { onCompanyChange(job.company.copy(notes = it)) },
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_company_notes)) },
            placeholder = { Text(stringResource(R.string.job_analysis_company_notes_placeholder)) },
            minLines = 2,
            maxLines = 5,
        )

        HorizontalDivider(color = palette.borderHairline)

        Text(
            text = stringResource(R.string.job_analysis_jd_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkPrimary,
        )
        OutlinedTextField(
            value = job.jdText,
            onValueChange = onJdChange,
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_jd_label)) },
            placeholder = { Text(stringResource(R.string.job_analysis_jd_placeholder)) },
            supportingText = {
                Text(stringResource(R.string.job_analysis_jd_counter, job.jdText.length, JOB_ANALYSIS_MAX_JD_CHARS))
            },
            minLines = 6,
            maxLines = 14,
        )
        if (canImportSessionJd || canSyncToSessionJd) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (canImportSessionJd) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.job_analysis_import_session_jd),
                        onClick = onImportSessionJd,
                        enabled = editable,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (canSyncToSessionJd) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.job_analysis_sync_session_jd),
                        onClick = onSyncToSessionJd,
                        enabled = editable,
                        irisTint = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        HorizontalDivider(color = palette.borderHairline)

        OutlinedTextField(
            value = job.notes,
            onValueChange = onNotesChange,
            enabled = editable,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.job_analysis_notes_label)) },
            placeholder = { Text(stringResource(R.string.job_analysis_notes_placeholder)) },
            minLines = 2,
            maxLines = 5,
        )
        SchemeBDangerButton(
            text = stringResource(R.string.job_analysis_delete_job),
            onClick = onDelete,
            enabled = canDelete,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun JobSectionTab(
    section: JobAnalysisSection,
    job: JobTarget,
    busy: Boolean,
    canUseAi: Boolean,
    onAnalyzeLocal: () -> Unit,
    onAnalyzeAi: () -> Unit,
    onClear: () -> Unit,
    onCopy: (String) -> Unit,
) {
    val palette = schemeBColors()
    val hasResult = job.hasResultFor(section)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = jobSectionTitle(section),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkPrimary,
        )
        Text(
            text = jobSectionSubtitle(section),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        if (section == JobAnalysisSection.STAR) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.job_analysis_star_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkPrimary,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        SchemeBPrimaryButton(
            text = stringResource(R.string.job_analysis_local_action),
            onClick = onAnalyzeLocal,
            enabled = !busy,
        )
        SchemeBSecondaryButton(
            text = stringResource(R.string.job_analysis_ai_action),
            onClick = onAnalyzeAi,
            enabled = !busy && canUseAi,
            irisTint = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (!canUseAi) {
            Text(
                text = stringResource(R.string.job_analysis_ai_need_provider),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticWarning,
            )
        }

        if (!hasResult) {
            Text(
                text = stringResource(R.string.job_analysis_empty_result),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        } else {
            val copyText = jobSectionCopyText(section, job)
            when (section) {
                JobAnalysisSection.MATCH -> {
                    if (job.matchScore >= 0) {
                        Text(
                            text = stringResource(R.string.job_analysis_match_score, job.matchScore),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = palette.accentIris,
                        )
                    }
                    if (job.matchSummary.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.job_analysis_match_summary),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        JobResultBlock(job.matchSummary)
                    }
                    Text(
                        text = stringResource(R.string.job_analysis_matched_skills, job.matchedSkills.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    JobSkillChips(job.matchedSkills, warning = false)
                    Text(
                        text = stringResource(R.string.job_analysis_gap_skills, job.gapSkills.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    JobSkillChips(job.gapSkills, warning = true)
                    if (job.skillGapReport.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.job_analysis_gap_report),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        JobResultBlock(job.skillGapReport)
                    }
                }
                JobAnalysisSection.QUESTIONS -> JobResultBlock(job.predictedQuestions)
                JobAnalysisSection.INTRO -> {
                    if (job.introShort.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.job_analysis_intro_short),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        JobResultBlock(job.introShort)
                    }
                    if (job.introMedium.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.job_analysis_intro_medium),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        JobResultBlock(job.introMedium)
                    }
                    if (job.introLong.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.job_analysis_intro_long),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        JobResultBlock(job.introLong)
                    }
                }
                JobAnalysisSection.ASK -> JobResultBlock(job.askQuestions)
                JobAnalysisSection.STAR -> JobResultBlock(job.starStories)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SchemeBSecondaryButton(
                    text = stringResource(R.string.job_analysis_copy),
                    onClick = { onCopy(copyText) },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onClear,
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.job_analysis_clear_section))
                }
            }
        }
    }
}

@Composable
private fun jobSectionCopyText(section: JobAnalysisSection, job: JobTarget): String {
    val shortLabel = stringResource(R.string.job_analysis_intro_short)
    val mediumLabel = stringResource(R.string.job_analysis_intro_medium)
    val longLabel = stringResource(R.string.job_analysis_intro_long)
    val scoreLabel = if (job.matchScore >= 0) stringResource(R.string.job_analysis_match_score, job.matchScore) else ""
    val summaryLabel = stringResource(R.string.job_analysis_match_summary)
    val matchedLabel = stringResource(R.string.job_analysis_matched_skills, job.matchedSkills.size)
    val gapLabel = stringResource(R.string.job_analysis_gap_skills, job.gapSkills.size)
    val gapReportLabel = stringResource(R.string.job_analysis_gap_report)
    return when (section) {
        JobAnalysisSection.MATCH -> buildList {
            if (scoreLabel.isNotBlank()) add(scoreLabel)
            if (job.matchSummary.isNotBlank()) add("$summaryLabel\n${job.matchSummary}")
            add("$matchedLabel\n${job.matchedSkills.joinToString(", ")}")
            add("$gapLabel\n${job.gapSkills.joinToString(", ")}")
            if (job.skillGapReport.isNotBlank()) add("$gapReportLabel\n${job.skillGapReport}")
        }.joinToString("\n\n")
        JobAnalysisSection.QUESTIONS -> job.predictedQuestions
        JobAnalysisSection.INTRO -> buildList {
            if (job.introShort.isNotBlank()) add("$shortLabel\n${job.introShort}")
            if (job.introMedium.isNotBlank()) add("$mediumLabel\n${job.introMedium}")
            if (job.introLong.isNotBlank()) add("$longLabel\n${job.introLong}")
        }.joinToString("\n\n")
        JobAnalysisSection.ASK -> job.askQuestions
        JobAnalysisSection.STAR -> job.starStories
    }
}
