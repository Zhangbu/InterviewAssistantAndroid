package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Scheme B standalone management screen for Local Technical Vocabulary.
 *
 * Integration entrypoint for OpenCode:
 * - Navigate to this screen from Prepare / Settings / Materials subpages.
 * - Pass a remembered/retained `TechnicalVocabularyController` instance.
 * - Optionally pass `sessionMaterialText` (resume + JD + project text in memory) for one-tap local extraction.
 * - Optionally wire `onExportJsonToExternal` / `onRequestExternalImportJson` to SAF document pickers.
 */
@Composable
internal fun TechnicalVocabularyScreen(
    controller: TechnicalVocabularyController,
    sessionMaterialText: String = "",
    onBack: () -> Unit,
    onExportJsonToExternal: ((String) -> Unit)? = null,
    onRequestExternalImportJson: (((String) -> Unit) -> Unit)? = null,
    calibrationControllerOverride: AsrCalibrationController? = null,
) {
    val context = LocalContext.current
    val calibrationController = calibrationControllerOverride ?: remember(context, controller) {
        AsrCalibrationController.create(
            context = context,
            vocabularyController = controller,
            isCaptureConflictActive = {
                PlaybackCaptureService.state.value.running ||
                    (context.applicationContext as? InterviewApplication)?.voiceprintController?.state?.value?.enrolling == true
            },
        )
    }
    var showCalibrationScreen by rememberSaveable { mutableStateOf(false) }

    if (showCalibrationScreen) {
        AsrCalibrationScreen(
            controller = calibrationController,
            onBack = { showCalibrationScreen = false },
        )
        return
    }

    BackHandler(onBack = onBack)
    val state by controller.state.collectAsState()
    val palette = schemeBColors()
    val clipboard = LocalClipboardManager.current

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategoryKey by rememberSaveable { mutableStateOf("all") }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var showExtractDialog by rememberSaveable { mutableStateOf(false) }
    var showExportDialog by rememberSaveable { mutableStateOf(false) }
    var showImportDialog by rememberSaveable { mutableStateOf(false) }
    var showTesterCard by rememberSaveable { mutableStateOf(false) }
    var moreToolsExpanded by rememberSaveable { mutableStateOf(false) }
    var pendingExpanded by rememberSaveable { mutableStateOf(false) }
    var provenanceExpanded by rememberSaveable { mutableStateOf(false) }
    var localBannerMessage by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = moreToolsExpanded || pendingExpanded || provenanceExpanded) {
        moreToolsExpanded = false
        pendingExpanded = false
        provenanceExpanded = false
    }

    LaunchedEffect(sessionMaterialText) {
        if (sessionMaterialText.isNotBlank()) {
            controller.syncDynamicCandidatesFromMaterials(sessionMaterialText)
        }
    }

    val filteredEntries = remember(state.entries, searchQuery, selectedCategoryKey) {
        val needle = searchQuery.trim()
        state.entries.filter { entry ->
            val categoryMatch = selectedCategoryKey == "all" || entry.category.key == selectedCategoryKey
            val queryMatch = needle.isEmpty() ||
                entry.term.contains(needle, ignoreCase = true) ||
                entry.note.contains(needle, ignoreCase = true) ||
                entry.aliases.any { it.text.contains(needle, ignoreCase = true) }
            categoryMatch && queryMatch
        }
    }

    if (showAddDialog) {
        TechnicalVocabularyEditDialog(
            existing = null,
            onDismiss = { showAddDialog = false },
            onSave = { term, category, ambiguous, aliases, note ->
                val result = controller.addUserTerm(
                    rawTerm = term,
                    category = category,
                    ambiguous = ambiguous,
                    aliases = aliases,
                    note = note,
                )
                if (result.isSuccess) {
                    showAddDialog = false
                }
                result.exceptionOrNull()?.message
            },
        )
    }

    state.entries.firstOrNull { it.id == editingEntryId }?.let { entry ->
        TechnicalVocabularyEditDialog(
            existing = entry,
            onDismiss = { editingEntryId = null },
            onSave = { term, category, ambiguous, aliases, note ->
                val result = controller.updateEntry(
                    entryId = entry.id,
                    newTerm = if (entry.isBuiltIn) null else term,
                    newCategory = if (entry.isBuiltIn) null else category,
                    newAmbiguous = if (entry.isBuiltIn) null else ambiguous,
                    newAliases = aliases,
                    newNote = note,
                )
                if (result.isSuccess) {
                    editingEntryId = null
                }
                result.exceptionOrNull()?.message
            },
        )
    }

    state.entries.firstOrNull { it.id == deletingEntryId }?.let { entry ->
        AlertDialog(
            onDismissRequest = { deletingEntryId = null },
            title = { Text(stringResource(R.string.tech_vocab_delete_confirm_title)) },
            text = { Text(stringResource(R.string.tech_vocab_delete_confirm_body, entry.term)) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        controller.deleteUserTerm(entry.id)
                        deletingEntryId = null
                    },
                ) {
                    Text(
                        text = stringResource(R.string.tech_vocab_action_delete),
                        color = palette.semanticDangerInk,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { deletingEntryId = null },
                ) {
                    Text(stringResource(R.string.tech_vocab_action_cancel))
                }
            },
        )
    }

    if (showExtractDialog) {
        TechnicalVocabularyExtractDialog(
            prefilledText = sessionMaterialText,
            onDismiss = { showExtractDialog = false },
            onExtract = { rawText ->
                val report = controller.extractCandidatesFromMaterial(rawText)
                showExtractDialog = false
                if (report.candidates.isEmpty()) {
                    localBannerMessage = null
                }
                report
            },
        )
    }

    if (showExportDialog) {
        val exportedJson = remember(state.entries) { controller.exportUserVocabularyJson() }
        val copiedMessage = stringResource(R.string.tech_vocab_export_copied)
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text(stringResource(R.string.tech_vocab_export_dialog_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tech_vocab_export_dialog_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    Surface(
                        color = palette.surfaceSubtle,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Text(
                            text = exportedJson,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = palette.inkPrimary,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        clipboard.setText(AnnotatedString(exportedJson))
                        onExportJsonToExternal?.invoke(exportedJson)
                        localBannerMessage = copiedMessage
                        showExportDialog = false
                    },
                ) {
                    Text(stringResource(R.string.tech_vocab_action_copy))
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { showExportDialog = false },
                ) {
                    Text(stringResource(R.string.tech_vocab_action_close))
                }
            },
        )
    }

    if (showImportDialog) {
        TechnicalVocabularyImportDialog(
            onDismiss = { showImportDialog = false },
            onRequestExternalImportJson = onRequestExternalImportJson,
            onPreview = { rawJson -> controller.previewImportJson(rawJson) },
            onConfirmImport = { preview ->
                val result = controller.applyImportPreview(preview)
                if (result.isSuccess) {
                    showImportDialog = false
                }
                result.exceptionOrNull()?.message
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SchemeBSubPageTopBar(
            title = stringResource(R.string.tech_vocab_page_title),
            backLabel = stringResource(R.string.tech_vocab_back),
            onBack = onBack,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "overview") {
                SchemeBCard(
                    subtitle = stringResource(R.string.tech_vocab_subtitle),
                ) {
                    Surface(
                        color = palette.accentIrisSoft,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, palette.accentIrisBorder),
                    ) {
                        Text(
                            text = stringResource(R.string.tech_vocab_local_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                            modifier = Modifier.padding(10.dp),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SchemeBStatusPill(
                            label = stringResource(R.string.tech_vocab_stats_builtin, state.activeBuiltInCount),
                            tone = SchemeBStatusTone.SUCCESS,
                        )
                        SchemeBStatusPill(
                            label = stringResource(R.string.tech_vocab_stats_custom, state.customCount),
                            tone = SchemeBStatusTone.IRIS,
                        )
                        if (state.pendingCandidateCount > 0) {
                            SchemeBStatusPill(
                                label = stringResource(R.string.tech_vocab_stats_pending, state.pendingCandidateCount),
                                tone = SchemeBStatusTone.WARNING,
                            )
                        }
                        if (state.disabledCount > 0) {
                            SchemeBStatusPill(
                                label = stringResource(R.string.tech_vocab_stats_disabled, state.disabledCount),
                                tone = SchemeBStatusTone.MUTED_DASHED,
                            )
                        }
                    }

                    SchemeBPrimaryButton(
                        text = stringResource(R.string.tech_vocab_action_add),
                        onClick = { showAddDialog = true },
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { moreToolsExpanded = !moreToolsExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.tech_vocab_more_tools_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.inkPrimary,
                            )
                            if (!moreToolsExpanded) {
                                Text(
                                    text = stringResource(R.string.tech_vocab_more_tools_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                        }
                        SchemeBChevronDownIcon(
                            tint = palette.inkMuted,
                            size = 18.dp,
                            expanded = moreToolsExpanded,
                        )
                    }

                    if (moreToolsExpanded) {
                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.tech_vocab_action_extract_materials),
                                    onClick = { showExtractDialog = true },
                                    irisTint = true,
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.tech_vocab_action_import),
                                    onClick = { showImportDialog = true },
                                    modifier = mod,
                                )
                            },
                        )

                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.tech_vocab_action_export),
                                    onClick = { showExportDialog = true },
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(
                                        if (showTesterCard) R.string.tech_vocab_action_hide_test_preview
                                        else R.string.tech_vocab_action_test_preview,
                                    ),
                                    onClick = { showTesterCard = !showTesterCard },
                                    modifier = mod,
                                )
                            },
                        )

                        SchemeBSecondaryButton(
                            text = stringResource(R.string.asr_calibration_entry_button),
                            onClick = { showCalibrationScreen = true },
                            irisTint = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            val feedbackText = state.lastError ?: state.loadWarning ?: localBannerMessage ?: state.lastMessage
            if (!feedbackText.isNullOrBlank()) {
                item(key = "feedback") {
                    val isError = state.lastError != null || state.loadWarning != null
                    Surface(
                        color = if (isError) palette.semanticWarningBg else palette.semanticSuccessBg,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(
                            1.dp,
                            if (isError) palette.semanticWarningBorder else palette.semanticSuccessBorder,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = feedbackText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isError) palette.semanticWarning else palette.semanticSuccess,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                onClick = {
                                    localBannerMessage = null
                                    controller.clearNotice()
                                },
                            ) {
                                Text(stringResource(R.string.tech_vocab_action_dismiss))
                            }
                        }
                    }
                }
            }

            if (showTesterCard) {
                item(key = "tester") {
                    TechnicalVocabularyMatcherPreviewCard(controller = controller)
                }
            }

            if (state.pendingCandidates.isNotEmpty()) {
                item(key = "pending_candidates") {
                    SchemeBCollapsibleCard(
                        title = stringResource(R.string.tech_vocab_pending_title),
                        subtitle = stringResource(
                            R.string.tech_vocab_pending_summary,
                            state.pendingCandidates.size,
                        ),
                        expanded = pendingExpanded,
                        onToggle = { pendingExpanded = !pendingExpanded },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        ) {
                            TextButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                onClick = { controller.confirmAllPendingCandidates() },
                            ) {
                                Text(stringResource(R.string.tech_vocab_action_confirm_all))
                            }
                            TextButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                onClick = { controller.clearPendingCandidates() },
                            ) {
                                Text(stringResource(R.string.tech_vocab_action_clear_pending))
                            }
                        }
                        Text(
                            text = stringResource(R.string.tech_vocab_pending_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        state.pendingCandidates.forEachIndexed { idx, candidate ->
                            if (idx > 0) {
                                HorizontalDivider(color = palette.borderHairline, thickness = 1.dp)
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = candidate.term,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.inkPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    SchemeBStatusPill(
                                        label = stringResource(R.string.tech_vocab_badge_pending),
                                        tone = SchemeBStatusTone.WARNING,
                                    )
                                }
                                SchemeBResponsiveTwoButtons(
                                    first = { mod ->
                                        SchemeBSecondaryButton(
                                            text = stringResource(R.string.tech_vocab_action_confirm),
                                            onClick = { controller.confirmCandidate(candidate.id) },
                                            irisTint = true,
                                            modifier = mod,
                                        )
                                    },
                                    second = { mod ->
                                        SchemeBSecondaryButton(
                                            text = stringResource(R.string.tech_vocab_action_dismiss),
                                            onClick = { controller.dismissCandidate(candidate.id) },
                                            modifier = mod,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "search_and_filter") {
                SchemeBCard {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it.take(64) },
                        label = { Text(stringResource(R.string.tech_vocab_search_label)) },
                        placeholder = { Text(stringResource(R.string.tech_vocab_search_placeholder)) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val categories = listOf(
                            "all" to stringResource(R.string.tech_vocab_category_all),
                            TechnicalVocabularyCategory.AI.key to stringResource(R.string.tech_vocab_category_ai),
                            TechnicalVocabularyCategory.BACKEND.key to stringResource(R.string.tech_vocab_category_backend),
                            TechnicalVocabularyCategory.CLOUD.key to stringResource(R.string.tech_vocab_category_cloud),
                            TechnicalVocabularyCategory.DATABASE.key to stringResource(R.string.tech_vocab_category_database),
                            TechnicalVocabularyCategory.FRONTEND.key to stringResource(R.string.tech_vocab_category_frontend),
                            TechnicalVocabularyCategory.MOBILE.key to stringResource(R.string.tech_vocab_category_mobile),
                            TechnicalVocabularyCategory.CUSTOM.key to stringResource(R.string.tech_vocab_category_custom),
                        )
                        categories.forEach { (key, label) ->
                            TechnicalVocabularyFilterChip(
                                label = label,
                                selected = selectedCategoryKey == key,
                                onClick = { selectedCategoryKey = key },
                            )
                        }
                    }
                }
            }

            if (filteredEntries.isEmpty()) {
                item(key = "empty_list") {
                    SchemeBCard {
                        Text(
                            text = stringResource(R.string.tech_vocab_empty_search),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.inkSecondary,
                        )
                    }
                }
            } else {
                items(
                    items = filteredEntries,
                    key = { it.id },
                ) { entry ->
                    TechnicalVocabularyEntryCard(
                        entry = entry,
                        inMaterial = entry.id in state.matchedMaterialTermIds,
                        onToggleEnabled = { controller.setEntryEnabled(entry.id, !entry.isActive) },
                        onEdit = { editingEntryId = entry.id },
                        onDelete = if (entry.isDeletable) {
                            { deletingEntryId = entry.id }
                        } else {
                            null
                        },
                    )
                }
            }

            if (state.seedVerificationNote.isNotBlank()) {
                item(key = "provenance") {
                    SchemeBCollapsibleCard(
                        title = stringResource(R.string.tech_vocab_provenance_title),
                        subtitle = stringResource(R.string.tech_vocab_provenance_collapsed_hint),
                        expanded = provenanceExpanded,
                        onToggle = { provenanceExpanded = !provenanceExpanded },
                    ) {
                        Text(
                            text = state.seedVerificationNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        if (state.seedReferenceUrls.isNotEmpty()) {
                            Text(
                                text = state.seedReferenceUrls.joinToString("\n"),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = palette.inkMuted,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TechnicalVocabularyFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = schemeBColors()
    val shape = RoundedCornerShape(20.dp)
    Surface(
        color = if (selected) palette.ctaGraphite else palette.surfaceSubtle,
        contentColor = if (selected) palette.onCta else palette.inkSecondary,
        shape = shape,
        border = BorderStroke(1.dp, if (selected) palette.ctaGraphite else palette.borderHairline),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) palette.onCta else palette.inkSecondary,
            )
        }
    }
}

@Composable
private fun TechnicalVocabularyEntryCard(
    entry: TechnicalVocabularyEntry,
    inMaterial: Boolean,
    onToggleEnabled: () -> Unit,
    onEdit: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val palette = schemeBColors()
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    val subtitle = buildList {
        add(categoryDisplayName(entry.category))
        if (entry.isDisabled) add(stringResource(R.string.tech_vocab_badge_disabled))
        if (inMaterial) add(stringResource(R.string.tech_vocab_badge_in_material))
    }.joinToString(" · ")
    SchemeBCollapsibleCard(
        title = entry.term,
        subtitle = subtitle,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        containerColor = if (entry.isDisabled) palette.surfaceSubtle else palette.surfaceCard,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SchemeBStatusPill(
                label = stringResource(
                    if (entry.isBuiltIn) R.string.tech_vocab_badge_builtin
                    else R.string.tech_vocab_badge_custom,
                ),
                tone = if (entry.isBuiltIn) SchemeBStatusTone.MUTED_DASHED else SchemeBStatusTone.SUCCESS,
            )
            if (entry.isDisabled) {
                SchemeBStatusPill(
                    label = stringResource(R.string.tech_vocab_badge_disabled),
                    tone = SchemeBStatusTone.WARNING,
                )
            }
            if (entry.ambiguous) {
                SchemeBStatusPill(
                    label = stringResource(R.string.tech_vocab_badge_ambiguous),
                    tone = SchemeBStatusTone.WARNING,
                )
            }
            if (inMaterial) {
                SchemeBStatusPill(
                    label = stringResource(R.string.tech_vocab_badge_in_material),
                    tone = SchemeBStatusTone.SUCCESS,
                )
            }
        }

        val confirmedAliases = entry.confirmedAliases
        Text(
            text = if (confirmedAliases.isEmpty()) {
                stringResource(R.string.tech_vocab_aliases_none)
            } else {
                stringResource(
                    R.string.tech_vocab_aliases_label,
                    confirmedAliases.joinToString(", ") { it.text },
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )

        if (entry.note.isNotBlank()) {
            Text(
                text = entry.note,
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
            )
        }

        SchemeBResponsiveTwoButtons(
            first = { mod ->
                SchemeBSecondaryButton(
                    text = stringResource(
                        if (entry.isActive) R.string.tech_vocab_action_disable
                        else R.string.tech_vocab_action_enable,
                    ),
                    onClick = onToggleEnabled,
                    modifier = mod,
                )
            },
            second = { mod ->
                SchemeBSecondaryButton(
                    text = stringResource(R.string.tech_vocab_action_edit),
                    onClick = onEdit,
                    irisTint = true,
                    modifier = mod,
                )
            },
        )

        if (onDelete != null) {
            SchemeBDangerButton(
                text = stringResource(R.string.tech_vocab_action_delete),
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(
                text = stringResource(R.string.tech_vocab_builtin_cannot_delete),
                style = MaterialTheme.typography.labelSmall,
                color = palette.inkMuted,
            )
        }
    }
}

@Composable
private fun TechnicalVocabularyEditDialog(
    existing: TechnicalVocabularyEntry?,
    onDismiss: () -> Unit,
    onSave: (
        term: String,
        category: TechnicalVocabularyCategory,
        ambiguous: Boolean,
        aliases: List<TechnicalVocabularyAlias>,
        note: String,
    ) -> String?,
) {
    val palette = schemeBColors()
    val isBuiltIn = existing?.isBuiltIn == true
    var term by rememberSaveable { mutableStateOf(existing?.term.orEmpty()) }
    var categoryKey by rememberSaveable { mutableStateOf((existing?.category ?: TechnicalVocabularyCategory.CUSTOM).key) }
    var ambiguous by rememberSaveable { mutableStateOf(existing?.ambiguous ?: false) }
    var note by rememberSaveable { mutableStateOf(existing?.note.orEmpty()) }
    var aliases by remember { mutableStateOf(existing?.aliases ?: emptyList()) }
    var newAliasText by rememberSaveable { mutableStateOf("") }
    var newAliasPhonetic by rememberSaveable { mutableStateOf(false) }
    var newAliasConfirmed by rememberSaveable { mutableStateOf(false) }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = when {
                    existing == null -> stringResource(R.string.tech_vocab_dialog_add_title)
                    isBuiltIn -> stringResource(R.string.tech_vocab_dialog_edit_builtin_title, existing.term)
                    else -> stringResource(R.string.tech_vocab_dialog_edit_title)
                },
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!isBuiltIn) {
                    OutlinedTextField(
                        value = term,
                        onValueChange = {
                            term = it.take(TechnicalVocabularyLimits.MAX_TERM_LENGTH)
                            validationError = null
                        },
                        label = { Text(stringResource(R.string.tech_vocab_field_term)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = stringResource(R.string.tech_vocab_field_category),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TechnicalVocabularyCategory.entries.forEach { cat ->
                            TechnicalVocabularyFilterChip(
                                label = categoryDisplayName(cat),
                                selected = categoryKey == cat.key,
                                onClick = { categoryKey = cat.key },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = ambiguous,
                            onCheckedChange = { ambiguous = it },
                        )
                        Text(
                            text = stringResource(R.string.tech_vocab_field_ambiguous),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkPrimary,
                        )
                    }
                }

                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it.take(TechnicalVocabularyLimits.MAX_NOTE_LENGTH) },
                    label = { Text(stringResource(R.string.tech_vocab_field_note)) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                HorizontalDivider(color = palette.borderHairline, thickness = 1.dp)

                Text(
                    text = stringResource(R.string.tech_vocab_field_aliases_section),
                    style = MaterialTheme.typography.labelLarge,
                    color = palette.inkPrimary,
                )

                aliases.forEachIndexed { index, alias ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "${alias.text} (${
                                if (alias.matchKind == AliasMatchKind.PHONETIC_OR_FUZZY) {
                                    stringResource(R.string.tech_vocab_alias_kind_phonetic)
                                } else {
                                    stringResource(R.string.tech_vocab_alias_kind_exact)
                                }
                            })",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = { aliases = aliases.filterIndexed { i, _ -> i != index } },
                        ) {
                            Text(
                                text = stringResource(R.string.tech_vocab_action_remove_alias),
                                color = palette.semanticDangerInk,
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = newAliasText,
                    onValueChange = {
                        newAliasText = it.take(TechnicalVocabularyLimits.MAX_ALIAS_LENGTH)
                        validationError = null
                    },
                    label = { Text(stringResource(R.string.tech_vocab_field_alias_input)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                SchemeBSegmentedControl(
                    options = listOf(
                        "exact" to stringResource(R.string.tech_vocab_alias_kind_exact),
                        "phonetic" to stringResource(R.string.tech_vocab_alias_kind_phonetic),
                    ),
                    selected = if (newAliasPhonetic) "phonetic" else "exact",
                    onSelect = { newAliasPhonetic = (it == "phonetic") },
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = newAliasConfirmed,
                        onCheckedChange = { newAliasConfirmed = it },
                    )
                    Text(
                        text = stringResource(R.string.tech_vocab_alias_confirm_checkbox),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                }

                SchemeBSecondaryButton(
                    text = stringResource(R.string.tech_vocab_action_add_alias),
                    enabled = newAliasConfirmed && newAliasText.trim().length >= TechnicalVocabularyLimits.MIN_ALIAS_LENGTH,
                    onClick = {
                        val effectiveTerm = if (isBuiltIn) existing!!.term else term
                        val validated = TechnicalVocabularyValidator.validateAlias(newAliasText, effectiveTerm)
                        if (validated.isFailure) {
                            validationError = validated.exceptionOrNull()?.message
                        } else if (aliases.size >= TechnicalVocabularyLimits.MAX_ALIASES_PER_TERM) {
                            validationError = "Max ${TechnicalVocabularyLimits.MAX_ALIASES_PER_TERM} aliases per term"
                        } else {
                            val kind = if (newAliasPhonetic) {
                                AliasMatchKind.PHONETIC_OR_FUZZY
                            } else {
                                AliasMatchKind.EXACT_SPELLING
                            }
                            aliases = TechnicalVocabularyValidator.sanitizeAliases(
                                aliases + TechnicalVocabularyAlias(
                                    text = validated.getOrThrow(),
                                    matchKind = kind,
                                    confirmedByUser = true,
                                    requiresTechnicalContext = newAliasPhonetic,
                                ),
                                effectiveTerm,
                            )
                            newAliasText = ""
                            newAliasConfirmed = false
                            validationError = null
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!validationError.isNullOrBlank()) {
                    Text(
                        text = validationError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    val err = onSave(
                        term,
                        TechnicalVocabularyCategory.fromKey(categoryKey),
                        ambiguous,
                        aliases,
                        note,
                    )
                    if (err != null) validationError = err
                },
            ) {
                Text(stringResource(R.string.tech_vocab_action_save))
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.tech_vocab_action_cancel))
            }
        },
    )
}

@Composable
private fun TechnicalVocabularyExtractDialog(
    prefilledText: String,
    onDismiss: () -> Unit,
    onExtract: (String) -> TechnicalVocabularyExtractionReport,
) {
    val palette = schemeBColors()
    var inputText by rememberSaveable { mutableStateOf(prefilledText.take(TechnicalVocabularyLimits.MAX_EXTRACTION_INPUT_CHARS)) }
    var emptyNotice by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tech_vocab_extract_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.tech_vocab_extract_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                if (prefilledText.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.tech_vocab_extract_use_session_hint, prefilledText.length),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentIris,
                    )
                }
                OutlinedTextField(
                    value = inputText,
                    onValueChange = {
                        inputText = it.take(TechnicalVocabularyLimits.MAX_EXTRACTION_INPUT_CHARS)
                        emptyNotice = false
                    },
                    label = { Text(stringResource(R.string.tech_vocab_extract_input_label)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (emptyNotice) {
                    Text(
                        text = stringResource(R.string.tech_vocab_extract_empty_result),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = inputText.isNotBlank(),
                onClick = {
                    val report = onExtract(inputText)
                    if (report.candidates.isEmpty()) {
                        emptyNotice = true
                    }
                },
            ) {
                Text(stringResource(R.string.tech_vocab_action_run_extract))
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.tech_vocab_action_cancel))
            }
        },
    )
}

@Composable
private fun TechnicalVocabularyImportDialog(
    onDismiss: () -> Unit,
    onRequestExternalImportJson: (((String) -> Unit) -> Unit)?,
    onPreview: (String) -> Result<TechnicalVocabularyImportPreview>,
    onConfirmImport: (TechnicalVocabularyImportPreview) -> String?,
) {
    val palette = schemeBColors()
    var rawJson by rememberSaveable { mutableStateOf("") }
    var preview by remember { mutableStateOf<TechnicalVocabularyImportPreview?>(null) }
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tech_vocab_import_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.tech_vocab_import_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                if (onRequestExternalImportJson != null) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.tech_vocab_action_pick_file),
                        onClick = {
                            onRequestExternalImportJson { loaded ->
                                rawJson = loaded
                                preview = null
                                errorText = null
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = rawJson,
                    onValueChange = {
                        rawJson = it
                        preview = null
                        errorText = null
                    },
                    label = { Text(stringResource(R.string.tech_vocab_import_input_label)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBSecondaryButton(
                    text = stringResource(R.string.tech_vocab_action_preview_import),
                    enabled = rawJson.isNotBlank(),
                    irisTint = true,
                    onClick = {
                        val res = onPreview(rawJson)
                        if (res.isSuccess) {
                            preview = res.getOrThrow()
                            errorText = null
                        } else {
                            preview = null
                            errorText = res.exceptionOrNull()?.message ?: "Invalid JSON"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                }
                preview?.let { p ->
                    Surface(
                        color = palette.surfaceSubtle,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.tech_vocab_import_preview_summary,
                                    p.newUserEntries.size,
                                    p.updatedUserEntries.size,
                                    p.updatedBuiltInOverrides.size,
                                    p.skippedItems.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.inkPrimary,
                            )
                            if (p.totalApplicableChanges == 0) {
                                Text(
                                    text = stringResource(R.string.tech_vocab_import_preview_no_changes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            p.warnings.take(4).forEach { warning ->
                                Text(
                                    text = "• $warning",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.semanticWarning,
                                )
                            }
                            p.skippedItems.take(4).forEach { skipped ->
                                Text(
                                    text = "• ${skipped.rawLabel}: ${skipped.reason}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.inkMuted,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = preview != null && (preview?.totalApplicableChanges ?: 0) > 0,
                onClick = {
                    val p = preview ?: return@TextButton
                    val err = onConfirmImport(p)
                    if (err != null) errorText = err
                },
            ) {
                Text(stringResource(R.string.tech_vocab_action_confirm_import))
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.tech_vocab_action_cancel))
            }
        },
    )
}

@Composable
private fun TechnicalVocabularyMatcherPreviewCard(
    controller: TechnicalVocabularyController,
) {
    val palette = schemeBColors()
    var sampleText by rememberSaveable { mutableStateOf("") }
    var sampleHints by rememberSaveable { mutableStateOf("") }
    val result = remember(sampleText, sampleHints, controller.state.collectAsState().value.entries) {
        controller.suggestCorrection(sampleText, sampleHints)
    }

    SchemeBCard(title = stringResource(R.string.tech_vocab_tester_title)) {
        OutlinedTextField(
            value = sampleText,
            onValueChange = { sampleText = it.take(300) },
            label = { Text(stringResource(R.string.tech_vocab_tester_input_label)) },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = sampleHints,
            onValueChange = { sampleHints = it.take(120) },
            label = { Text(stringResource(R.string.tech_vocab_tester_hints_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (sampleText.isNotBlank()) {
            Text(
                text = stringResource(R.string.tech_vocab_tester_original, result.originalText),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
            Text(
                text = stringResource(R.string.tech_vocab_tester_suggested, result.suggestedText),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkPrimary,
            )
            if (result.hasChanges) {
                val summary = result.matches.joinToString("; ") { match ->
                    val ctx = if (match.contextEvidence.isEmpty()) "" else " [${match.contextEvidence.joinToString(",")}]"
                    "${match.originalSpan} -> ${match.replacement} (${match.basis.key})$ctx"
                }
                Text(
                    text = stringResource(R.string.tech_vocab_tester_basis, summary),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accentIris,
                )
            } else {
                Text(
                    text = stringResource(R.string.tech_vocab_tester_no_change),
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.inkMuted,
                )
            }
        }
    }
}

@Composable
private fun categoryDisplayName(category: TechnicalVocabularyCategory): String = when (category) {
    TechnicalVocabularyCategory.AI -> stringResource(R.string.tech_vocab_category_ai)
    TechnicalVocabularyCategory.BACKEND -> stringResource(R.string.tech_vocab_category_backend)
    TechnicalVocabularyCategory.CLOUD -> stringResource(R.string.tech_vocab_category_cloud)
    TechnicalVocabularyCategory.DATABASE -> stringResource(R.string.tech_vocab_category_database)
    TechnicalVocabularyCategory.FRONTEND -> stringResource(R.string.tech_vocab_category_frontend)
    TechnicalVocabularyCategory.MOBILE -> stringResource(R.string.tech_vocab_category_mobile)
    TechnicalVocabularyCategory.CUSTOM -> stringResource(R.string.tech_vocab_category_custom)
}
