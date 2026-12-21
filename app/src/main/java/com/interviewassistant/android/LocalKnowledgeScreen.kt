package com.interviewassistant.android

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatRecommendedUpdateTime(epochMs: Long): String {
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    return format.format(Date(epochMs))
}

/**
 * Local knowledge base management: multiple libraries, local/remote imports, session-scoped
 * selection, retrieval test, source traceability and explicit remote-sync dependency status.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalKnowledgeScreen(
    controller: LocalKnowledgeController,
    onBack: () -> Unit,
    remoteBaseUrl: String = RemoteQuestionLibrary.configuredBaseUrl,
    resumeText: String = "",
    jdText: String = "",
    questionBankCardController: QuestionBankCardController? = null,
) {
    val palette = schemeBColors()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()
    var showQuestionBankCards by rememberSaveable { mutableStateOf(false) }
    var showRecommendedQuestions by rememberSaveable { mutableStateOf(false) }
    if (showQuestionBankCards && questionBankCardController != null) {
        QuestionBankCardScreen(
            libraries = state.libraries,
            controller = questionBankCardController,
            onBack = { showQuestionBankCards = false },
        )
        return
    }
    if (showRecommendedQuestions) {
        RecommendedQuestionsScreen(
            resumeText = resumeText,
            jdText = jdText,
            libraries = state.libraries,
            onBack = { showRecommendedQuestions = false },
        )
        return
    }
    var targetLibraryId by rememberSaveable { mutableStateOf("") }
    val targetLibrary = state.libraries.firstOrNull { it.id == targetLibraryId } ?: state.libraries.firstOrNull()
    var createDialogVisible by rememberSaveable { mutableStateOf(false) }
    var editLibraryId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteLibraryId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailDocumentId by rememberSaveable { mutableStateOf<String?>(null) }
    var githubUrl by rememberSaveable { mutableStateOf("") }
    var webUrl by rememberSaveable { mutableStateOf("") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var searchOutcome by remember { mutableStateOf<KnowledgeRetrievalOutcome?>(null) }
    var showGithubInput by rememberSaveable { mutableStateOf(false) }
    var showWebInput by rememberSaveable { mutableStateOf(false) }
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }
    var expandedLibraryId by rememberSaveable { mutableStateOf("") }
    var importExpanded by rememberSaveable { mutableStateOf(false) }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var remoteSyncExpanded by rememberSaveable { mutableStateOf(false) }
    val anySectionExpanded = privacyExpanded ||
        expandedLibraryId.isNotBlank() ||
        importExpanded ||
        searchExpanded ||
        remoteSyncExpanded
    BackHandler(onBack = onBack)
    BackHandler(enabled = anySectionExpanded) {
        privacyExpanded = false
        expandedLibraryId = ""
        importExpanded = false
        searchExpanded = false
        remoteSyncExpanded = false
    }
    var activeImportJob by remember { mutableStateOf<Job?>(null) }
    var pendingImportLibraryId by rememberSaveable { mutableStateOf("") }
    var reimportingRecommended by remember { mutableStateOf(false) }
    var refreshingRecommended by remember { mutableStateOf(false) }
    var recommendedUpdateResult by remember { mutableStateOf<RecommendedBankUpdateResult?>(null) }
    val recommendedLibrary = state.libraries.firstOrNull { it.id == RecommendedKnowledgeBank.LIBRARY_ID }
    val recommendedBanks = remember(recommendedLibrary) {
        recommendedLibrary?.let { QuestionBankCardParser.collectBanks(listOf(it)) }.orEmpty()
    }
    val recommendedQuestionCount = recommendedBanks.sumOf { it.questions.size }
    val recommendedCategoryCount = recommendedLibrary?.documents?.size ?: recommendedBanks.size
    val startRecommendedRefresh: () -> Unit = {
        if (!refreshingRecommended && !state.recommendedBankUpdating) {
            recommendedUpdateResult = null
            refreshingRecommended = true
            scope.launch {
                try {
                    recommendedUpdateResult = withContext(Dispatchers.IO) {
                        controller.refreshRecommendedBank()
                    }
                } finally {
                    refreshingRecommended = false
                }
            }
        }
    }
    val openRepositorySource: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, RecommendedKnowledgeBank.REPOSITORY_URL.toUri()),
            )
        }
    }
    val startRecommendedReimport: () -> Unit = {
        if (!reimportingRecommended) {
            reimportingRecommended = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        controller.reimportRecommendedBank()
                    }
                } finally {
                    reimportingRecommended = false
                }
            }
        }
    }

    // Any authorization/revision change (session selection, enable/disable, delete, import) must
    // immediately invalidate previously displayed hits so stale local material is never shown.
    LaunchedEffect(state.accessRevision) {
        searchOutcome = searchOutcome?.let { controller.revalidateForSend(it) }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pendingLibraryId = pendingImportLibraryId
        pendingImportLibraryId = ""
        if (uri == null) {
            controller.noteFilePickerCancelled()
        } else {
            val libraryId = resolveImportTargetLibraryId(
                pendingLibraryId = pendingLibraryId,
                targetLibraryId = targetLibrary?.id,
                libraries = state.libraries,
            )
            if (libraryId != null) {
                activeImportJob = scope.launch { controller.importLocalUri(context, libraryId, uri) }
            } else {
                controller.noteImportTargetUnavailable()
            }
        }
    }

    if (createDialogVisible) {
        LibraryEditDialog(
            title = stringResource(R.string.local_kb_dialog_create_title),
            initialName = "",
            initialDescription = "",
            onDismiss = { createDialogVisible = false },
            onConfirm = { name, description ->
                controller.createLibrary(name, description).onSuccess { created ->
                    targetLibraryId = created.id
                }
                createDialogVisible = false
            },
        )
    }
    editLibraryId?.let { id ->
        val existing = state.libraries.firstOrNull { it.id == id }
        if (existing == null) {
            editLibraryId = null
        } else {
            key(id) {
                LibraryEditDialog(
                    title = stringResource(R.string.local_kb_dialog_edit_title),
                    initialName = existing.name,
                    initialDescription = existing.description,
                    onDismiss = { editLibraryId = null },
                    onConfirm = { name, description ->
                        controller.updateLibrary(id, name, description)
                        editLibraryId = null
                    },
                )
            }
        }
    }
    deleteLibraryId?.let { id ->
        val existing = state.libraries.firstOrNull { it.id == id }
        if (existing == null) {
            deleteLibraryId = null
        } else {
            AlertDialog(
                onDismissRequest = { deleteLibraryId = null },
                title = { Text(stringResource(R.string.local_kb_dialog_delete_library_title, existing.name)) },
                text = { Text(stringResource(R.string.local_kb_dialog_delete_library_body)) },
                confirmButton = {
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = {
                            controller.deleteLibrary(id)
                            if (targetLibraryId == id) targetLibraryId = ""
                            deleteLibraryId = null
                        },
                    ) {
                        Text(stringResource(R.string.action_remove), color = palette.semanticDangerInk)
                    }
                },
                dismissButton = {
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        onClick = { deleteLibraryId = null },
                    ) { Text(stringResource(R.string.action_cancel)) }
                },
            )
        }
    }
    detailDocumentId?.let { documentId ->
        val document = state.libraries.asSequence().flatMap { it.documents.asSequence() }
            .firstOrNull { it.id == documentId }
        val library = state.libraries.firstOrNull { lib -> lib.documents.any { it.id == documentId } }
        if (document == null || library == null) {
            detailDocumentId = null
        } else {
            DocumentDetailDialog(
                library = library,
                document = document,
                onDismiss = { detailDocumentId = null },
            )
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
        SchemeBSubPageTopBar(
            title = stringResource(R.string.local_kb_page_title),
            backLabel = stringResource(R.string.tab_prepare),
            onBack = onBack,
        )

        // Single fixed feedback area outside the scrolling list: always visible at any scroll
        // position (including after picking a file at the bottom of a long library list).
        if (state.importing) {
            SchemeBCard {
                Text(
                    text = state.importStage.ifBlank { stringResource(R.string.local_kb_importing) },
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkPrimary,
                )
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accentIris,
                    trackColor = palette.surfaceTrack,
                )
                TextButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = { activeImportJob?.cancel() },
                ) {
                    Text(stringResource(R.string.local_kb_action_cancel_import), color = palette.semanticDangerInk)
                }
            }
        }
        if (state.lastError.isNotBlank()) {
            KnowledgeNotice(state.lastError, isError = true)
        } else if (state.lastNotice.isNotBlank()) {
            KnowledgeNotice(state.lastNotice, isError = false)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SchemeBCollapsibleCard(
                title = stringResource(R.string.local_kb_local_only_banner_title),
                expanded = privacyExpanded,
                onToggle = { privacyExpanded = !privacyExpanded },
                containerColor = palette.accentIrisSoft,
                borderColor = palette.accentIrisBorder,
            ) {
                Text(
                    text = stringResource(R.string.local_kb_local_only_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.accentIris,
                )
            }

            if (state.loadWarning.isNotBlank()) {
                KnowledgeNotice(state.loadWarning, isError = state.recoveryBlocked)
            }

            questionBankCardController?.let { cardController ->
                QuestionBankCardEntryCard(
                    libraries = state.libraries,
                    controller = cardController,
                    onOpen = { showQuestionBankCards = true },
                )
            }

            ResumeJdRecommendationCard(
                resumeText = resumeText,
                jdText = jdText,
                libraries = state.libraries,
                onOpen = { showRecommendedQuestions = true },
            )

            if (state.recommendedBankPromotionVisible) {
                RecommendedBankCard(
                    library = recommendedLibrary,
                    questionCount = recommendedQuestionCount,
                    categoryCount = recommendedCategoryCount,
                    state = state,
                    updating = state.recommendedBankUpdating || refreshingRecommended,
                    updateResult = recommendedUpdateResult,
                    reimporting = reimportingRecommended,
                    flashcardsAvailable = questionBankCardController != null,
                    onStartFlashcards = { showQuestionBankCards = true },
                    onRefresh = startRecommendedRefresh,
                    onReimport = startRecommendedReimport,
                    onOpenSource = openRepositorySource,
                    onDefaultSelectedChange = { checked ->
                        recommendedLibrary?.let { controller.setLibraryDefaultSelected(it.id, checked) }
                    },
                )
            }

            SchemeBCard(
                title = stringResource(R.string.local_kb_libraries_title),
                subtitle = stringResource(
                    R.string.local_kb_libraries_summary,
                    state.libraries.size,
                    state.totalDocumentCount,
                    state.totalChunkCount,
                ),
                trailing = {
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = !state.recoveryBlocked,
                        onClick = { createDialogVisible = true },
                    ) { Text(stringResource(R.string.local_kb_action_new_library), color = palette.accentIris) }
                },
            ) {
                if (state.libraries.isEmpty()) {
                    Text(
                        text = stringResource(R.string.local_kb_empty_libraries),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkSecondary,
                    )
                }
                state.libraries.forEach { library ->
                    val isTarget = targetLibrary?.id == library.id
                    val isSelectedForSession = state.selectedLibraryIds.contains(library.id)
                    val expanded = expandedLibraryId == library.id
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = if (isTarget) palette.accentIrisSoft else palette.surfaceCard,
                        border = BorderStroke(
                            1.dp,
                            if (isTarget) palette.accentIrisBorder else palette.borderHairline,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = library.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.local_kb_library_meta,
                                            library.documentCount,
                                            library.chunkCount,
                                            if (library.enabled) {
                                                stringResource(R.string.local_kb_status_enabled)
                                            } else {
                                                stringResource(R.string.local_kb_status_disabled)
                                            },
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.inkMuted,
                                    )
                                }
                                SchemeBStatusPill(
                                    label = if (library.enabled) {
                                        stringResource(R.string.local_kb_status_enabled)
                                    } else {
                                        stringResource(R.string.local_kb_status_disabled)
                                    },
                                    tone = if (library.enabled) {
                                        SchemeBStatusTone.SUCCESS
                                    } else {
                                        SchemeBStatusTone.MUTED_DASHED
                                    },
                                )
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Checkbox(
                                        checked = isSelectedForSession,
                                        enabled = !state.recoveryBlocked,
                                        onCheckedChange = { checked ->
                                            controller.setLibrarySelectedForSession(library.id, checked)
                                        },
                                    )
                                    Text(
                                        text = stringResource(R.string.local_kb_action_select_session),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Checkbox(
                                        checked = isTarget,
                                        enabled = !state.recoveryBlocked && !isTarget,
                                        onCheckedChange = { checked ->
                                            if (checked) targetLibraryId = library.id
                                        },
                                    )
                                    Text(
                                        text = if (isTarget) {
                                            stringResource(R.string.local_kb_target_current)
                                        } else {
                                            stringResource(R.string.local_kb_action_use_for_import)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(role = Role.Button) {
                                        expandedLibraryId = if (expanded) "" else library.id
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (expanded) R.string.local_kb_library_collapse_action
                                        else R.string.local_kb_library_expand_action,
                                    ),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.accentIris,
                                    modifier = Modifier.weight(1f),
                                )
                                SchemeBChevronDownIcon(
                                    tint = palette.accentIris,
                                    size = 20.dp,
                                    expanded = expanded,
                                )
                            }
                            if (expanded) {
                                HorizontalDivider(color = palette.borderHairline)
                                if (library.description.isNotBlank()) {
                                    Text(
                                        text = library.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                }
                                if (RecommendedKnowledgeBank.isRecommendedLibrary(library)) {
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        onClick = { openRepositorySource() },
                                    ) {
                                        Text(
                                            text = stringResource(R.string.local_kb_recommended_source_short),
                                            color = palette.accentIris,
                                        )
                                    }
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Checkbox(
                                        checked = state.defaultLibraryIds.contains(library.id),
                                        enabled = !state.recoveryBlocked,
                                        onCheckedChange = { checked ->
                                            controller.setLibraryDefaultSelected(library.id, checked)
                                        },
                                    )
                                    Text(
                                        text = stringResource(R.string.local_kb_action_select_default),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalArrangement = Arrangement.spacedBy(0.dp),
                                ) {
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        enabled = !state.recoveryBlocked,
                                        onClick = { controller.setLibraryEnabled(library.id, !library.enabled) },
                                    ) {
                                        Text(
                                            if (library.enabled) stringResource(R.string.local_kb_action_disable)
                                            else stringResource(R.string.local_kb_action_enable),
                                        )
                                    }
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        enabled = !state.recoveryBlocked,
                                        onClick = { editLibraryId = library.id },
                                    ) { Text(stringResource(R.string.local_kb_action_edit)) }
                                    TextButton(
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        enabled = !state.recoveryBlocked,
                                        onClick = { deleteLibraryId = library.id },
                                    ) { Text(stringResource(R.string.local_kb_action_delete), color = palette.semanticDangerInk) }
                                }
                                if (library.documents.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.local_kb_empty_documents),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkMuted,
                                    )
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        library.documents.forEach { document ->
                                            Surface(
                                                modifier = Modifier.fillMaxWidth(),
                                                shape = RoundedCornerShape(14.dp),
                                                color = palette.surfaceSubtle,
                                                border = BorderStroke(1.dp, palette.borderHairline),
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Text(
                                                        text = document.title,
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = palette.inkPrimary,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        text = buildString {
                                                            append(document.sourceType.wire)
                                                            append(" · ")
                                                            append(
                                                                stringResource(
                                                                    R.string.local_kb_chunk_count,
                                                                    document.chunkCount,
                                                                ),
                                                            )
                                                            val origin = document.sourceUri.ifBlank { document.sourcePath }
                                                            if (origin.isNotBlank()) append(" · ").append(origin.take(120))
                                                        },
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = palette.inkMuted,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                        TextButton(
                                                            modifier = Modifier.heightIn(min = 48.dp),
                                                            enabled = !state.recoveryBlocked,
                                                            onClick = { detailDocumentId = document.id },
                                                        ) { Text(stringResource(R.string.local_kb_action_details)) }
                                                        TextButton(
                                                            modifier = Modifier.heightIn(min = 48.dp),
                                                            enabled = !state.recoveryBlocked,
                                                            onClick = { controller.removeDocument(library.id, document.id) },
                                                        ) {
                                                            Text(
                                                                stringResource(R.string.local_kb_action_delete),
                                                                color = palette.semanticDangerInk,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (state.recommendedBankManualReimportVisible) {
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.local_kb_recommended_action_reimport_manual),
                        enabled = !state.recoveryBlocked && !state.importing && !reimportingRecommended,
                        irisTint = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = startRecommendedReimport,
                    )
                }
            }

            val importTargetSummary = if (targetLibrary != null) {
                stringResource(R.string.local_kb_import_target, targetLibrary.name)
            } else {
                stringResource(R.string.local_kb_import_no_target)
            }
            SchemeBCollapsibleCard(
                title = stringResource(R.string.local_kb_import_title),
                subtitle = "$importTargetSummary · ${stringResource(R.string.local_kb_import_collapsed_hint)}",
                expanded = importExpanded,
                onToggle = { importExpanded = !importExpanded },
            ) {
                val enabledForImport = targetLibrary != null && !state.importing && !state.recoveryBlocked
                Text(
                    text = stringResource(R.string.local_kb_import_formats_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBSecondaryButton(
                    text = stringResource(R.string.local_kb_action_pick_file),
                    onClick = {
                        // Accept any MIME type; vendors map .md to non-standard types. The parser
                        // still strictly validates supported formats and rejects legacy .doc.
                        pendingImportLibraryId = targetLibrary?.id.orEmpty()
                        filePicker.launch(localFilePickerMimeTypes())
                    },
                    enabled = enabledForImport,
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBSecondaryButton(
                    text = stringResource(R.string.local_kb_action_import_github),
                    onClick = { showGithubInput = !showGithubInput },
                    enabled = enabledForImport,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showGithubInput) {
                    OutlinedTextField(
                        value = githubUrl,
                        onValueChange = { githubUrl = it },
                        label = { Text(stringResource(R.string.local_kb_field_github_url)) },
                        placeholder = { Text("https://github.com/owner/repo") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.local_kb_github_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.local_kb_action_start_github),
                        enabled = enabledForImport && githubUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val libraryId = targetLibrary?.id ?: return@SchemeBSecondaryButton
                            val url = githubUrl.trim()
                            activeImportJob = scope.launch {
                                controller.importGitHub(libraryId, url)
                                githubUrl = ""
                            }
                        },
                    )
                }
                SchemeBSecondaryButton(
                    text = stringResource(R.string.local_kb_action_import_web),
                    onClick = { showWebInput = !showWebInput },
                    enabled = enabledForImport,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showWebInput) {
                    OutlinedTextField(
                        value = webUrl,
                        onValueChange = { webUrl = it },
                        label = { Text(stringResource(R.string.local_kb_field_web_url)) },
                        placeholder = { Text("https://example.com/article") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.local_kb_web_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.local_kb_action_start_web),
                        enabled = enabledForImport && webUrl.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val libraryId = targetLibrary?.id ?: return@SchemeBSecondaryButton
                            val url = webUrl.trim()
                            activeImportJob = scope.launch {
                                controller.importWebPage(libraryId, url)
                                webUrl = ""
                            }
                        },
                    )
                }
            }

            SchemeBCollapsibleCard(
                title = stringResource(R.string.local_kb_search_title),
                subtitle = stringResource(R.string.local_kb_search_collapsed_hint),
                expanded = searchExpanded,
                onToggle = { searchExpanded = !searchExpanded },
            ) {
                Text(
                    text = stringResource(R.string.local_kb_search_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = state.semanticSearchEnabled,
                        enabled = !state.recoveryBlocked,
                        onCheckedChange = { controller.setSemanticSearchEnabled(it) },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.local_kb_semantic_toggle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = state.semanticStatusLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                }
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(stringResource(R.string.local_kb_search_label)) },
                    placeholder = { Text(stringResource(R.string.local_kb_search_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SchemeBSecondaryButton(
                    text = stringResource(
                        if (searching) R.string.local_kb_action_searching else R.string.local_kb_action_search,
                    ),
                    enabled = searchQuery.isNotBlank() && !searching,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val query = searchQuery
                        searching = true
                        scope.launch {
                            try {
                                val outcome = withContext(Dispatchers.Default) {
                                    controller.search(query)
                                }
                                // A concurrent authorization change while searching must discard old hits.
                                searchOutcome = controller.revalidateForSend(outcome)
                            } finally {
                                searching = false
                            }
                        }
                    },
                )
                searchOutcome?.let { outcome ->
                    Text(
                        text = outcome.interviewStatusText(),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accentIris,
                    )
                    if (outcome.downgradedFromSemantic && outcome.downgradeReason.isNotBlank()) {
                        Text(
                            text = outcome.downgradeReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    if (outcome.hits.isEmpty()) {
                        Text(
                            text = stringResource(R.string.local_kb_search_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    outcome.hits.forEach { hit ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = palette.surfaceSubtle,
                            border = BorderStroke(1.dp, palette.borderHairline),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = hit.source.documentTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.inkPrimary,
                                )
                                Text(
                                    text = buildString {
                                        append(hit.source.libraryName)
                                        append(" · ").append(hit.source.sourceType.wire)
                                        if (hit.source.locator.isNotBlank()) append(" · ").append(hit.source.locator)
                                        append(" · ").append(hit.matchMode.name)
                                        append(" · ").append(String.format(Locale.US, "%.2f", hit.score))
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.inkMuted,
                                )
                                Text(
                                    text = hit.chunk.text.take(360),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                                val origin = hit.source.sourceUri.ifBlank { hit.source.sourcePath }
                                if (origin.isNotBlank()) {
                                    Text(
                                        text = stringResource(R.string.local_kb_source_origin, origin),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.inkMuted,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            SchemeBCollapsibleCard(
                title = stringResource(R.string.local_kb_remote_sync_title),
                subtitle = stringResource(R.string.local_kb_remote_sync_collapsed_hint),
                expanded = remoteSyncExpanded,
                onToggle = { remoteSyncExpanded = !remoteSyncExpanded },
            ) {
                Text(
                    text = stringResource(R.string.local_kb_remote_sync_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                val normalizedRemoteBaseUrl = RemoteQuestionLibrary.normalizeBaseUrl(remoteBaseUrl)
                if (normalizedRemoteBaseUrl == null) {
                    Text(
                        text = stringResource(R.string.local_kb_remote_sync_unconfigured),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                } else {
                    Text(
                        text = stringResource(
                            R.string.local_kb_remote_sync_endpoint,
                            "$normalizedRemoteBaseUrl/api/export",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.inkMuted,
                    )
                    if (normalizedRemoteBaseUrl.startsWith("http://", ignoreCase = true)) {
                        Text(
                            text = stringResource(R.string.local_kb_remote_sync_http_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                        )
                    }
                    Text(
                        text = stringResource(R.string.local_kb_remote_sync_local_only),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    if (state.remoteSyncInProgress) {
                        Text(
                            text = stringResource(R.string.local_kb_remote_sync_syncing),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                        )
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.accentIris,
                            trackColor = palette.surfaceTrack,
                        )
                    }
                    val syncStatus = state.remoteSyncStatus
                    if (syncStatus.lastSyncedAtEpochMs > 0L) {
                        Text(
                            text = stringResource(
                                R.string.local_kb_remote_sync_summary,
                                syncStatus.documentCount,
                                syncStatus.addedCount,
                                syncStatus.updatedCount,
                                syncStatus.unchangedCount,
                                syncStatus.removedCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        Text(
                            text = stringResource(
                                R.string.local_kb_remote_sync_last_time,
                                formatRecommendedUpdateTime(syncStatus.lastSyncedAtEpochMs),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkMuted,
                        )
                    }
                    if (syncStatus.lastError.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.local_kb_remote_sync_failed, syncStatus.lastError),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                        )
                    } else if (syncStatus.successful && syncStatus.message.isNotBlank()) {
                        Text(
                            text = syncStatus.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    SchemeBSecondaryButton(
                        text = stringResource(
                            if (state.remoteSyncInProgress) R.string.local_kb_remote_sync_syncing
                            else R.string.local_kb_remote_sync_action,
                        ),
                        enabled = !state.remoteSyncInProgress && !state.importing && !state.recoveryBlocked,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (!state.remoteSyncInProgress) {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        controller.syncRemoteContent(normalizedRemoteBaseUrl)
                                    }
                                }
                            }
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecommendedBankCard(
    library: KnowledgeLibrary?,
    questionCount: Int,
    categoryCount: Int,
    state: LocalKnowledgeUiState,
    updating: Boolean,
    updateResult: RecommendedBankUpdateResult?,
    reimporting: Boolean,
    flashcardsAvailable: Boolean,
    onStartFlashcards: () -> Unit,
    onRefresh: () -> Unit,
    onReimport: () -> Unit,
    onOpenSource: () -> Unit,
    onDefaultSelectedChange: (Boolean) -> Unit,
) {
    val palette = schemeBColors()
    val canRefresh = library != null &&
        state.recommendedBankDecision == RecommendedBankDecision.SEEDED &&
        !state.recoveryBlocked && !state.importing && !updating
    val defaultSelected = library != null && state.defaultLibraryIds.contains(library.id)
    val lastChecked = state.recommendedBankLastCheckedAtEpochMs
    val lastSuccess = state.recommendedBankLastSuccessAtEpochMs
    SchemeBCard(
        title = library?.name?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.local_kb_recommended_title),
        trailing = {
            SchemeBStatusPill(
                label = stringResource(R.string.local_kb_recommended_license_badge),
                tone = SchemeBStatusTone.IRIS,
            )
        },
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RecommendedStatCapsule(
                text = stringResource(R.string.local_kb_recommended_stat_questions, questionCount),
            )
            RecommendedStatCapsule(
                text = stringResource(R.string.local_kb_recommended_stat_categories, categoryCount),
            )
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(role = Role.Button, onClick = onOpenSource),
                shape = RoundedCornerShape(999.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
            ) {
                Text(
                    text = stringResource(R.string.local_kb_recommended_source_badge),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accentIris,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (lastSuccess > 0L) {
                    stringResource(
                        R.string.local_kb_recommended_last_success,
                        formatRecommendedUpdateTime(lastSuccess),
                    )
                } else {
                    stringResource(R.string.local_kb_recommended_never_updated)
                },
                style = MaterialTheme.typography.labelSmall,
                color = palette.inkMuted,
            )
            Text(
                text = if (lastChecked > 0L) {
                    stringResource(
                        R.string.local_kb_recommended_last_checked,
                        formatRecommendedUpdateTime(lastChecked),
                    )
                } else {
                    stringResource(R.string.local_kb_recommended_never_checked)
                },
                style = MaterialTheme.typography.labelSmall,
                color = palette.inkMuted,
            )
        }
        when {
            updating -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SchemeBSpinnerArcIcon(tint = palette.accentIris, size = 16.dp)
                Text(
                    text = stringResource(R.string.local_kb_recommended_updating),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accentIris,
                )
            }

            state.recommendedBankUpdateError.isNotBlank() -> Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = palette.semanticDangerBg,
                border = BorderStroke(1.dp, palette.semanticDangerBorder),
            ) {
                Column(
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.local_kb_recommended_update_failed,
                            state.recommendedBankUpdateError,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                    TextButton(
                        modifier = Modifier.heightIn(min = 48.dp),
                        enabled = canRefresh,
                        onClick = onRefresh,
                    ) {
                        Text(
                            text = stringResource(R.string.local_kb_recommended_action_retry),
                            color = palette.semanticDangerInk,
                        )
                    }
                }
            }

            updateResult?.status == RecommendedBankUpdateStatus.UPDATED -> SchemeBStatusPill(
                label = stringResource(
                    R.string.local_kb_recommended_status_updated,
                    updateResult.addedCount,
                    updateResult.updatedCount,
                ),
                tone = SchemeBStatusTone.SUCCESS,
                icon = { tint -> SchemeBCheckIcon(tint = tint, size = 14.dp) },
            )

            updateResult?.status == RecommendedBankUpdateStatus.UP_TO_DATE -> SchemeBStatusPill(
                label = stringResource(R.string.local_kb_recommended_status_latest),
                tone = SchemeBStatusTone.SUCCESS,
                icon = { tint -> SchemeBCheckIcon(tint = tint, size = 14.dp) },
            )
        }
        SchemeBResponsiveTwoButtons(
            first = { modifier ->
                SchemeBPrimaryButton(
                    text = stringResource(R.string.local_kb_recommended_action_start_flashcards),
                    onClick = onStartFlashcards,
                    enabled = flashcardsAvailable && !state.recoveryBlocked && library != null,
                    modifier = modifier,
                )
            },
            second = { modifier ->
                SchemeBSecondaryButton(
                    text = stringResource(
                        if (updating) R.string.local_kb_recommended_action_refreshing
                        else R.string.local_kb_recommended_action_refresh,
                    ),
                    onClick = onRefresh,
                    enabled = canRefresh,
                    irisTint = true,
                    modifier = modifier,
                    leadingIcon = if (updating) {
                        { tint -> SchemeBSpinnerArcIcon(tint = tint, size = 16.dp) }
                    } else {
                        null
                    },
                )
            },
        )
        HorizontalDivider(color = palette.borderHairline)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = defaultSelected,
                enabled = library != null && !state.recoveryBlocked,
                onCheckedChange = onDefaultSelectedChange,
            )
            Text(
                text = stringResource(R.string.local_kb_action_select_default),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onOpenSource,
            ) {
                Text(
                    text = stringResource(R.string.local_kb_recommended_source_short),
                    color = palette.accentIris,
                )
            }
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = !state.recoveryBlocked && !state.importing && !reimporting,
                onClick = onReimport,
            ) {
                Text(
                    text = stringResource(
                        if (library == null) R.string.local_kb_recommended_action_import
                        else R.string.local_kb_recommended_action_reimport,
                    ),
                    color = palette.accentIris,
                )
            }
        }
    }
}

@Composable
private fun RecommendedStatCapsule(text: String) {
    val palette = schemeBColors()
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = palette.surfaceSubtle,
        border = BorderStroke(1.dp, palette.borderHairline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun ResumeJdRecommendationCard(
    resumeText: String,
    jdText: String,
    libraries: List<KnowledgeLibrary>,
    onOpen: () -> Unit,
) {
    val palette = schemeBColors()
    val recommendation = remember(resumeText, jdText, libraries) {
        QuestionBankRecommender.recommend(resumeText, jdText, libraries)
    }
    val hasEnabledQuestionBank = libraries.any { it.enabled && it.chunkCount > 0 }
    SchemeBCard(
        title = stringResource(R.string.local_kb_recommend_title),
    ) {
        when (recommendation.state) {
            QuestionBankRecommendationState.EMPTY_PROFILE -> {
                Text(
                    text = stringResource(R.string.local_kb_recommend_empty_profile),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBPrimaryButton(
                    text = stringResource(R.string.local_kb_recommend_entry_action),
                    onClick = onOpen,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            QuestionBankRecommendationState.NO_MATCH -> {
                Text(
                    text = stringResource(
                        if (hasEnabledQuestionBank) {
                            R.string.local_kb_recommend_no_match
                        } else {
                            R.string.local_kb_recommend_no_libraries
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBPrimaryButton(
                    text = stringResource(R.string.local_kb_recommend_entry_action),
                    onClick = onOpen,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            QuestionBankRecommendationState.OK -> {
                RecommendedStatCapsule(
                    text = stringResource(
                        R.string.local_kb_recommend_entry_summary,
                        recommendation.categories.size,
                        recommendation.questions.size,
                    ),
                )
                SchemeBPrimaryButton(
                    text = stringResource(R.string.local_kb_recommend_entry_action),
                    onClick = onOpen,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun RecommendedBankCategory.categoryKey(): String = "$libraryId|$id"

private fun RecommendedBankQuestion.questionKey(): String = "$libraryId|$documentId|$id"

@Composable
private fun RecommendedQuestionsScreen(
    resumeText: String,
    jdText: String,
    libraries: List<KnowledgeLibrary>,
    onBack: () -> Unit,
) {
    val palette = schemeBColors()
    val recommendation = remember(resumeText, jdText, libraries) {
        QuestionBankRecommender.recommend(resumeText, jdText, libraries)
    }
    var selectedCategoryKey by rememberSaveable { mutableStateOf("") }
    var expandedQuestionKey by rememberSaveable { mutableStateOf("") }
    val activeCategory = recommendation.categories.firstOrNull {
        it.categoryKey() == selectedCategoryKey
    }
    val visibleQuestions = if (activeCategory == null) {
        recommendation.questions
    } else {
        recommendation.questions.filter {
            it.documentId == activeCategory.id && it.libraryId == activeCategory.libraryId
        }
    }
    val hasEnabledQuestionBank = libraries.any { it.enabled && it.chunkCount > 0 }
    BackHandler(onBack = onBack)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bgCanvas)
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SchemeBSubPageTopBar(
            title = stringResource(R.string.local_kb_recommend_page_title),
            backLabel = stringResource(R.string.local_kb_recommend_back),
            onBack = onBack,
        )
        when (recommendation.state) {
            QuestionBankRecommendationState.EMPTY_PROFILE -> RecommendedEmptyState(
                text = stringResource(R.string.local_kb_recommend_empty_profile),
            )

            QuestionBankRecommendationState.NO_MATCH -> RecommendedEmptyState(
                text = stringResource(
                    if (hasEnabledQuestionBank) {
                        R.string.local_kb_recommend_no_match
                    } else {
                        R.string.local_kb_recommend_no_libraries
                    },
                ),
            )

            QuestionBankRecommendationState.OK -> {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "recommendation-header") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            RecommendedStatCapsule(
                                text = stringResource(
                                    R.string.local_kb_recommend_entry_summary,
                                    recommendation.categories.size,
                                    recommendation.questions.size,
                                ),
                            )
                            Text(
                                text = stringResource(
                                    R.string.local_kb_recommend_profile_summary,
                                    recommendation.matchedJdTerms.size,
                                    recommendation.matchedResumeTerms.size,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (recommendation.categories.isNotEmpty()) {
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    contentPadding = PaddingValues(end = 8.dp),
                                ) {
                                    item(key = "category-all") {
                                        RecommendationChip(
                                            label = stringResource(R.string.local_kb_recommend_all_categories),
                                            selected = activeCategory == null,
                                            onClick = { selectedCategoryKey = "" },
                                        )
                                    }
                                    items(
                                        items = recommendation.categories,
                                        key = { category -> category.categoryKey() },
                                    ) { category ->
                                        val categoryKey = category.categoryKey()
                                        RecommendationChip(
                                            label = if (category.questionCount > 0) {
                                                stringResource(
                                                    R.string.local_kb_recommend_chip_count,
                                                    category.title,
                                                    category.questionCount,
                                                )
                                            } else {
                                                category.title
                                            },
                                            selected = selectedCategoryKey == categoryKey,
                                            onClick = {
                                                selectedCategoryKey = if (selectedCategoryKey == categoryKey) "" else categoryKey
                                            },
                                        )
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.local_kb_recommend_questions_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.inkPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = stringResource(
                                        R.string.local_kb_recommend_questions_count,
                                        visibleQuestions.size,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.inkMuted,
                                )
                            }
                        }
                    }
                    if (visibleQuestions.isEmpty()) {
                        item(key = "recommendation-empty") {
                            RecommendedEmptyState(
                                text = stringResource(R.string.local_kb_recommend_no_match),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else {
                        items(
                            items = visibleQuestions,
                            key = { question -> question.questionKey() },
                        ) { question ->
                            val questionKey = question.questionKey()
                            RecommendedQuestionCard(
                                question = question,
                                expanded = expandedQuestionKey == questionKey,
                                onToggle = {
                                    expandedQuestionKey = if (expandedQuestionKey == questionKey) "" else questionKey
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
private fun RecommendedEmptyState(
    text: String,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = palette.surfaceCard,
            border = BorderStroke(1.dp, palette.borderHairline),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.inkSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
            )
        }
    }
}

@Composable
private fun RecommendedQuestionCard(
    question: RecommendedBankQuestion,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val shape = RoundedCornerShape(20.dp)
    val hasAnswer = question.content.isNotBlank()
    val actionLabel = stringResource(
        if (expanded) {
            R.string.local_kb_recommend_action_collapse
        } else {
            R.string.local_kb_recommend_action_expand
        },
    )
    val matchTag = when {
        question.matchedJdTerms.isNotEmpty() -> stringResource(
            R.string.local_kb_recommend_jd_badge,
            question.matchedJdTerms.first(),
        )
        question.matchedResumeTerms.isNotEmpty() -> stringResource(
            R.string.local_kb_recommend_resume_badge,
            question.matchedResumeTerms.first(),
        )
        else -> stringResource(
            R.string.local_kb_recommend_score_badge,
            String.format(Locale.US, "%.2f", question.score),
        )
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(
                enabled = hasAnswer,
                role = Role.Button,
                onClickLabel = actionLabel,
                onClick = onToggle,
            ),
        shape = shape,
        color = palette.surfaceCard,
        border = BorderStroke(
            1.dp,
            if (expanded) palette.accentIrisBorder else palette.borderHairline,
        ),
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (question.categoryTitle.isNotBlank()) {
                    RecommendationTagCapsule(
                        text = question.categoryTitle,
                        background = palette.accentIrisSoft,
                        border = palette.accentIrisBorder,
                        ink = palette.accentIris,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                RecommendationTagCapsule(
                    text = matchTag,
                    background = palette.surfaceSubtle,
                    border = palette.borderHairline,
                    ink = palette.inkSecondary,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            Text(
                text = question.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkPrimary,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            AnimatedVisibility(
                visible = expanded && hasAnswer,
                enter = expandVertically(tween(durationMillis = 220)) + fadeIn(tween(durationMillis = 180)),
                exit = shrinkVertically(tween(durationMillis = 180)) + fadeOut(tween(durationMillis = 120)),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider(color = palette.borderHairline)
                    Text(
                        text = stringResource(R.string.local_kb_recommend_answer_label),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accentIris,
                    )
                    Text(
                        text = question.content,
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                        color = palette.inkPrimary,
                    )
                    if (question.attribution.isNotBlank()) {
                        Text(
                            text = question.attribution,
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkMuted,
                        )
                    }
                }
            }
            if (hasAnswer) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accentIris,
                    )
                    if (expanded) {
                        SchemeBChevronDownIcon(tint = palette.accentIris, size = 16.dp)
                    } else {
                        SchemeBChevronRightIcon(tint = palette.accentIris, size = 16.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun RecommendationChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = schemeBColors()
    Surface(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = if (selected) palette.accentIrisSoft else palette.surfaceSubtle,
        border = BorderStroke(1.dp, if (selected) palette.accentIrisBorder else palette.borderHairline),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) palette.accentIris else palette.inkSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun RecommendationTagCapsule(
    text: String,
    background: androidx.compose.ui.graphics.Color,
    border: androidx.compose.ui.graphics.Color,
    ink: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = background,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun KnowledgeNotice(text: String, isError: Boolean) {
    val palette = schemeBColors()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (isError) palette.semanticDangerBg else palette.surfaceSubtle,
        border = BorderStroke(1.dp, if (isError) palette.semanticDangerBorder else palette.borderHairline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) palette.semanticDangerInk else palette.inkSecondary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun LibraryEditDialog(
    title: String,
    initialName: String,
    initialDescription: String,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var description by rememberSaveable { mutableStateOf(initialDescription) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.local_kb_field_library_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.local_kb_field_library_description)) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                enabled = name.isNotBlank(),
                onClick = { onConfirm(name, description) },
            ) { Text(stringResource(R.string.local_kb_action_save)) }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = onDismiss,
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun DocumentDetailDialog(
    library: KnowledgeLibrary,
    document: KnowledgeDocument,
    onDismiss: () -> Unit,
) {
    val palette = schemeBColors()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(document.title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = buildString {
                        append(stringResource(R.string.local_kb_detail_library, library.name))
                        append("\n").append(stringResource(R.string.local_kb_detail_type, document.sourceType.wire))
                        append("\n").append(stringResource(R.string.local_kb_detail_chunks, document.chunkCount))
                        append("\n").append(stringResource(R.string.local_kb_detail_imported, document.importedAtEpochMs))
                        if (document.sourceUri.isNotBlank()) {
                            append("\n").append(stringResource(R.string.local_kb_detail_uri, document.sourceUri))
                        }
                        if (document.sourcePath.isNotBlank()) {
                            append("\n").append(stringResource(R.string.local_kb_detail_path, document.sourcePath))
                        }
                        if (document.license.isNotBlank()) {
                            append("\n").append(stringResource(R.string.local_kb_detail_license, document.license))
                        }
                        if (document.contentHash.isNotBlank()) {
                            append("\n").append(stringResource(R.string.local_kb_detail_hash, document.contentHash.take(16)))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                document.metadata.forEach { (key, value) ->
                    if (key != "licenseUrl") {
                        Text(
                            text = "$key: $value",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkMuted,
                        )
                    }
                }
                HorizontalDivider(color = palette.borderHairline)
                document.chunks.forEach { chunk ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = palette.surfaceSubtle,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = buildString {
                                    append(chunk.locator.ifBlank { "#${chunk.chunkIndex + 1}" })
                                    if (chunk.page != null) append(" · p.").append(chunk.page)
                                    append(" · ").append(chunk.charStart).append("-").append(chunk.charEnd)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.accentIris,
                            )
                            Text(
                                text = chunk.text,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkPrimary,
                            )
                            if (chunk.attribution.isNotBlank()) {
                                Text(
                                    text = chunk.attribution,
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
                onClick = onDismiss,
            ) { Text(stringResource(R.string.action_done)) }
        },
    )
}
