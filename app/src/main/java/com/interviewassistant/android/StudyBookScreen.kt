@file:OptIn(ExperimentalLayoutApi::class)

package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun studyCategoryLabel(category: StudyCategory): String = stringResource(
    when (category) {
        StudyCategory.JAVA -> R.string.study_book_category_java
        StudyCategory.KOTLIN -> R.string.study_book_category_kotlin
        StudyCategory.ANDROID -> R.string.study_book_category_android
        StudyCategory.JVM -> R.string.study_book_category_jvm
        StudyCategory.CONCURRENCY -> R.string.study_book_category_concurrency
        StudyCategory.REDIS -> R.string.study_book_category_redis
        StudyCategory.DATABASE -> R.string.study_book_category_database
        StudyCategory.NETWORK -> R.string.study_book_category_network
        StudyCategory.DISTRIBUTED -> R.string.study_book_category_distributed
        StudyCategory.SYSTEM_DESIGN -> R.string.study_book_category_system_design
        StudyCategory.ALGORITHM -> R.string.study_book_category_algorithm
        StudyCategory.FRONTEND -> R.string.study_book_category_frontend
        StudyCategory.DEVOPS -> R.string.study_book_category_devops
        StudyCategory.PROJECT -> R.string.study_book_category_project
        StudyCategory.OTHER -> R.string.study_book_category_other
    },
)

@Composable
private fun studyMasteryLabel(mastery: StudyMastery): String = stringResource(
    when (mastery) {
        StudyMastery.NEW -> R.string.study_book_mastery_new
        StudyMastery.LEARNING -> R.string.study_book_mastery_learning
        StudyMastery.MASTERED -> R.string.study_book_mastery_mastered
    },
)

@Composable
private fun studySourceLabel(type: StudySourceType): String = stringResource(
    when (type) {
        StudySourceType.LIVE -> R.string.study_book_source_live_title
        StudySourceType.MOCK -> R.string.study_book_source_mock_title
        StudySourceType.SCREENSHOT_QA -> R.string.study_book_source_screenshot_title
        StudySourceType.HISTORY -> R.string.study_book_source_history_title
        StudySourceType.MANUAL -> R.string.study_book_source_manual_title
    },
)

@Composable
private fun studyRatingLabel(rating: StudyReviewRating): String = stringResource(
    when (rating) {
        StudyReviewRating.AGAIN -> R.string.study_book_review_again
        StudyReviewRating.HARD -> R.string.study_book_review_hard
        StudyReviewRating.GOOD -> R.string.study_book_review_good
        StudyReviewRating.EASY -> R.string.study_book_review_easy
    },
)

@Composable
private fun studyRecommendationReasonLabel(reason: StudyRecommendationReason): String = stringResource(
    when (reason) {
        StudyRecommendationReason.DUE -> R.string.study_book_recommendation_reason_due
        StudyRecommendationReason.LEARNING -> R.string.study_book_recommendation_reason_learning
        StudyRecommendationReason.NEW -> R.string.study_book_recommendation_reason_new
    },
)

private sealed interface StudyLastAction {
    data class MasterySet(val mastery: StudyMastery) : StudyLastAction
    data class Rated(val rating: StudyReviewRating) : StudyLastAction
    data class Corrected(val rating: StudyReviewRating) : StudyLastAction
    data object Undone : StudyLastAction
}

@Composable
private fun studyLastActionText(action: StudyLastAction): String = when (action) {
    is StudyLastAction.MasterySet -> stringResource(
        R.string.study_book_feedback_action_mastery,
        studyMasteryLabel(action.mastery),
    )
    is StudyLastAction.Rated -> stringResource(
        R.string.study_book_feedback_action_review,
        studyRatingLabel(action.rating),
    )
    is StudyLastAction.Corrected -> stringResource(
        R.string.study_book_feedback_action_corrected,
        studyRatingLabel(action.rating),
    )
    StudyLastAction.Undone -> stringResource(R.string.study_book_feedback_action_undone)
}

@Composable
private fun studyAddOutcomeText(outcome: StudyAddOutcome): String = when (outcome) {
    is StudyAddOutcome.Added -> stringResource(R.string.study_book_favorite_added)
    is StudyAddOutcome.AlreadyExists -> stringResource(R.string.study_book_favorite_already)
    is StudyAddOutcome.MergedDuplicate -> stringResource(R.string.study_book_favorite_merged)
    is StudyAddOutcome.Rejected -> stringResource(R.string.study_book_favorite_failed, outcome.reason)
}

@Composable
internal fun StudyFavoriteButton(
    controller: StudyBookController?,
    question: String,
    answer: String,
    sourceType: StudySourceType,
    sourceId: String,
    sourceTitle: String,
    modifier: Modifier = Modifier,
    categoryHint: StudyCategory? = null,
) {
    if (controller == null) return
    val palette = schemeBColors()
    val state by controller.state.collectAsState()
    val resolvedId = remember(sourceId, question) {
        StudyBookPolicy.normalizedSourceId(sourceType, sourceId, question)
    }
    val already = state.questions.any { item ->
        item.sources.any { it.type == sourceType && it.sourceId == resolvedId }
    }
    var outcome by remember(question, resolvedId) { mutableStateOf<StudyAddOutcome?>(null) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SchemeBSecondaryButton(
            text = stringResource(
                if (already) R.string.study_book_favorite_already else R.string.study_book_favorite_add,
            ),
            enabled = question.isNotBlank() && !state.storageCorrupted,
            irisTint = !already,
            onClick = {
                outcome = controller.addQuestion(
                    StudyFavoriteRequest(
                        question = question,
                        answer = answer,
                        sourceType = sourceType,
                        sourceId = resolvedId,
                        sourceTitle = sourceTitle,
                        sourceQuestionSnapshot = question,
                        sourceAnswerSnapshot = answer,
                        categoryHint = categoryHint,
                    ),
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        outcome?.let { result ->
            Text(
                text = studyAddOutcomeText(result),
                style = MaterialTheme.typography.bodySmall,
                color = if (result is StudyAddOutcome.Rejected) palette.semanticDangerInk else palette.accentIris,
            )
        }
    }
}

@Composable
internal fun StudyBookScreen(
    controller: StudyBookController,
    onBack: () -> Unit,
    onStartMockInterview: (List<String>) -> StudyMockStartOutcome,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    BackHandler(enabled = true, onBack = onBack)
    val state by controller.state.collectAsState()
    var selectedCategoryWire by rememberSaveable { mutableStateOf<String?>(null) }
    var masteryFilter by rememberSaveable { mutableStateOf("all") }
    var dueOnly by rememberSaveable { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var manualQuestion by rememberSaveable { mutableStateOf("") }
    var manualAnswer by rememberSaveable { mutableStateOf("") }
    var manualOutcome by remember { mutableStateOf<StudyAddOutcome?>(null) }
    var manualEmptyError by remember { mutableStateOf(false) }
    var selectionMessage by remember { mutableStateOf<String?>(null) }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var lastActionQuestionId by remember { mutableStateOf<String?>(null) }
    var lastAction by remember { mutableStateOf<StudyLastAction?>(null) }
    var failedActionQuestionId by remember { mutableStateOf<String?>(null) }
    var correctingQuestionId by remember { mutableStateOf<String?>(null) }
    var correctionError by remember { mutableStateOf<String?>(null) }

    val now = System.currentTimeMillis()
    val existingIds = remember(state.questions) { state.questions.map { it.id }.toSet() }
    val validSelection = selectedIds.filter { it in existingIds }.toSet()
    val filtered = StudyBookPolicy.filterQuestions(
        questions = state.questions,
        category = selectedCategoryWire?.let(StudyCategory::fromWire),
        mastery = masteryFilter.takeIf { it != "all" }?.let(StudyMastery::fromWire),
        dueOnly = dueOnly,
        now = now,
    )
    val lastActionQuestion = lastActionQuestionId?.let { id ->
        state.questions.firstOrNull { it.id == id }
    }
    val lastActionHidden = lastActionQuestion != null &&
        filtered.none { it.id == lastActionQuestion.id }
    val stats = remember(state.questions, state.reviewLogs, now) { controller.stats(now) }
    val recommendations = remember(state.questions, state.reviewLogs, now) {
        controller.recommendations(now, limit = 3)
    }

    pendingDeleteId?.let { deleteId ->
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text(stringResource(R.string.study_book_delete_title)) },
            text = { Text(stringResource(R.string.study_book_delete_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.deleteQuestion(deleteId)
                        selectedIds = selectedIds - deleteId
                        pendingDeleteId = null
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.study_book_action_delete), color = palette.semanticDangerInk)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteId = null },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    correctingQuestionId?.let { questionId ->
        val target = state.questions.firstOrNull { it.id == questionId }
        val latest = state.reviewLogs.lastOrNull { it.questionId == questionId }
        if (target != null && latest != null) {
            AlertDialog(
                onDismissRequest = {
                    correctingQuestionId = null
                    correctionError = null
                },
                title = { Text(stringResource(R.string.study_book_correction_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = target.question,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = stringResource(R.string.study_book_correction_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        Text(
                            text = stringResource(
                                R.string.study_book_correction_current,
                                studyRatingLabel(latest.rating),
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.inkPrimary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StudyReviewRating.entries.forEach { rating ->
                                SchemeBSecondaryButton(
                                    text = studyRatingLabel(rating),
                                    onClick = {
                                        val updated = controller.correctLatestReview(questionId, rating)
                                        if (updated != null) {
                                            lastActionQuestionId = questionId
                                            lastAction = StudyLastAction.Corrected(rating)
                                            failedActionQuestionId = null
                                            correctionError = null
                                            correctingQuestionId = null
                                        } else {
                                            correctionError = controller.state.value.lastError
                                                ?: "study_book_save_failed"
                                        }
                                    },
                                    irisTint = rating == latest.rating,
                                )
                            }
                        }
                        HorizontalDivider(color = palette.borderHairline)
                        Text(
                            text = stringResource(R.string.study_book_correction_undo_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                        TextButton(
                            onClick = {
                                val updated = controller.undoLatestReview(questionId)
                                if (updated != null) {
                                    lastActionQuestionId = questionId
                                    lastAction = StudyLastAction.Undone
                                    failedActionQuestionId = null
                                    correctionError = null
                                    correctingQuestionId = null
                                } else {
                                    correctionError = controller.state.value.lastError
                                        ?: "study_book_save_failed"
                                }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.study_book_action_undo_latest_review))
                        }
                        correctionError?.let { error ->
                            Text(
                                text = stringResource(R.string.study_book_error_prefix, error),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.semanticDangerInk,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            correctingQuestionId = null
                            correctionError = null
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                },
            )
        }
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
            title = stringResource(R.string.study_book_title),
            backLabel = stringResource(R.string.study_book_back),
            onBack = onBack,
        )

        SchemeBCard(title = stringResource(R.string.study_book_privacy_title)) {
            Text(
                text = stringResource(R.string.study_book_privacy_body),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        }

        if (state.storageCorrupted) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = palette.semanticDangerBg,
                border = BorderStroke(1.dp, palette.semanticDangerBorder),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.study_book_storage_corrupted),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                    TextButton(
                        onClick = { controller.resetStorage() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.study_book_action_reset_storage))
                    }
                }
            }
        } else if (!state.lastError.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.study_book_error_prefix, state.lastError.orEmpty()),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
        }

        SchemeBCard(title = stringResource(R.string.study_book_stats_title)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SchemeBStatusPill(
                    label = stringResource(R.string.study_book_stats_total, stats.total),
                    tone = SchemeBStatusTone.IRIS,
                )
                SchemeBStatusPill(
                    label = stringResource(R.string.study_book_stats_due, stats.dueCount),
                    tone = if (stats.dueCount > 0) SchemeBStatusTone.WARNING else SchemeBStatusTone.MUTED_DASHED,
                )
                SchemeBStatusPill(
                    label = stringResource(R.string.study_book_stats_mastered, stats.masteredCount),
                    tone = SchemeBStatusTone.SUCCESS,
                )
                SchemeBStatusPill(
                    label = stringResource(R.string.study_book_stats_reviewed_today, stats.reviewedToday),
                    tone = SchemeBStatusTone.IRIS,
                )
            }
            Text(
                text = stringResource(
                    R.string.study_book_stats_reviews_total,
                    stats.totalReviews,
                    stats.reviewedQuestionCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        }

        SchemeBCard(
            title = stringResource(R.string.study_book_recommendations_title),
            subtitle = stringResource(R.string.study_book_recommendations_subtitle),
        ) {
            if (recommendations.isEmpty()) {
                Text(
                    text = stringResource(R.string.study_book_recommendations_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
            } else {
                recommendations.forEach { recommendation ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.surfaceSubtle,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = studyRecommendationReasonLabel(recommendation.reason),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accentIris,
                                )
                                Text(
                                    text = studyCategoryLabel(recommendation.question.category),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.inkMuted,
                                )
                            }
                            Text(
                                text = recommendation.question.question,
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.inkPrimary,
                            )
                        }
                    }
                }
            }
        }

        SchemeBCard(title = stringResource(R.string.study_book_selection_title)) {
            Text(
                text = stringResource(R.string.study_book_selection_count, validSelection.size),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkPrimary,
            )
            Text(
                text = stringResource(R.string.study_book_selection_hint),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
            SchemeBPrimaryButton(
                text = stringResource(R.string.study_book_selection_start_mock),
                enabled = validSelection.isNotEmpty() && !state.storageCorrupted,
                onClick = {
                    if (validSelection.isEmpty()) {
                        selectionMessage = "empty"
                    } else {
                        when (val outcome = onStartMockInterview(validSelection.toList())) {
                            is StudyMockStartOutcome.Started -> {
                                selectionMessage = "started:${outcome.questionCount}"
                            }
                            StudyMockStartOutcome.EmptySelection -> selectionMessage = "empty"
                            StudyMockStartOutcome.NoMatchingQuestions -> selectionMessage = "no_match"
                        }
                    }
                },
            )
            when {
                validSelection.isEmpty() -> Text(
                    text = stringResource(R.string.study_book_selection_empty_error),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
                selectionMessage == "empty" -> Text(
                    text = stringResource(R.string.study_book_selection_empty_error),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticDangerInk,
                )
                selectionMessage == "no_match" -> Text(
                    text = stringResource(R.string.study_book_selection_no_match_error),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticDangerInk,
                )
                selectionMessage?.startsWith("started:") == true -> Text(
                    text = stringResource(
                        R.string.study_book_selection_started,
                        selectionMessage!!.substringAfter("started:").toIntOrNull() ?: validSelection.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.accentIris,
                )
            }
        }

        SchemeBCard(title = stringResource(R.string.study_book_manual_title)) {
            OutlinedTextField(
                value = manualQuestion,
                onValueChange = {
                    manualQuestion = it
                    manualEmptyError = false
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.study_book_manual_question_label)) },
                placeholder = { Text(stringResource(R.string.study_book_manual_question_placeholder)) },
                enabled = !state.storageCorrupted,
                minLines = 2,
            )
            OutlinedTextField(
                value = manualAnswer,
                onValueChange = { manualAnswer = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.study_book_manual_answer_label)) },
                placeholder = { Text(stringResource(R.string.study_book_manual_answer_placeholder)) },
                enabled = !state.storageCorrupted,
                minLines = 3,
            )
            if (manualEmptyError) {
                Text(
                    text = stringResource(R.string.study_book_manual_empty_error),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticDangerInk,
                )
            }
            SchemeBPrimaryButton(
                text = stringResource(R.string.study_book_manual_add_action),
                enabled = !state.storageCorrupted,
                onClick = {
                    if (manualQuestion.isBlank()) {
                        manualEmptyError = true
                    } else {
                        val result = controller.addManual(manualQuestion, manualAnswer)
                        manualOutcome = result
                        if (result is StudyAddOutcome.Added || result is StudyAddOutcome.MergedDuplicate) {
                            manualQuestion = ""
                            manualAnswer = ""
                        }
                    }
                },
            )
            manualOutcome?.let { result ->
                Text(
                    text = studyAddOutcomeText(result),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (result is StudyAddOutcome.Rejected) palette.semanticDangerInk else palette.accentIris,
                )
            }
        }

        SchemeBCard(title = stringResource(R.string.study_book_filter_title)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = selectedCategoryWire == null,
                    onClick = { selectedCategoryWire = null },
                    label = { Text(stringResource(R.string.study_book_filter_all)) },
                )
                StudyCategory.entries.forEach { category ->
                    FilterChip(
                        selected = selectedCategoryWire == category.wire,
                        onClick = { selectedCategoryWire = category.wire },
                        label = { Text(studyCategoryLabel(category)) },
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = dueOnly,
                    onClick = { dueOnly = !dueOnly },
                    label = { Text(stringResource(R.string.study_book_filter_due)) },
                )
                listOf(
                    "all" to R.string.study_book_filter_mastery_all,
                    StudyMastery.NEW.wire to R.string.study_book_filter_mastery_new,
                    StudyMastery.LEARNING.wire to R.string.study_book_filter_mastery_learning,
                    StudyMastery.MASTERED.wire to R.string.study_book_filter_mastery_mastered,
                ).forEach { (wire, labelRes) ->
                    FilterChip(
                        selected = masteryFilter == wire,
                        onClick = { masteryFilter = wire },
                        label = { Text(stringResource(labelRes)) },
                    )
                }
            }
        }

        lastActionQuestion?.let { question ->
            val actionText = lastAction?.let { studyLastActionText(it) }
            if (lastActionHidden) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = palette.semanticWarningBg,
                    border = BorderStroke(1.dp, palette.semanticWarningBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.study_book_feedback_hidden,
                                question.question,
                                actionText.orEmpty(),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticWarning,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TextButton(
                                onClick = {
                                    selectedCategoryWire = null
                                    masteryFilter = "all"
                                    dueOnly = false
                                    selectionMessage = null
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.study_book_action_show_question))
                            }
                            if (state.reviewLogs.any { it.questionId == question.id }) {
                                TextButton(
                                    onClick = {
                                        correctionError = null
                                        correctingQuestionId = question.id
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.study_book_action_correct_latest_review))
                                }
                            }
                        }
                    }
                }
            } else if (actionText != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = palette.surfaceSubtle,
                    border = BorderStroke(1.dp, palette.borderHairline),
                ) {
                    Text(
                        text = stringResource(
                            R.string.study_book_feedback_visible,
                            question.question,
                            actionText,
                        ),
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                }
            }
        }

        if (state.questions.isEmpty()) {
            SchemeBCard(title = stringResource(R.string.study_book_empty_title)) {
                Text(
                    text = stringResource(R.string.study_book_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                )
            }
        } else if (filtered.isEmpty()) {
            SchemeBCard {
                Text(
                    text = stringResource(R.string.study_book_filter_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                )
            }
        }

        filtered.forEach { question ->
            val selected = question.id in validSelection
            var categoryMenuOpen by remember(question.id) { mutableStateOf(false) }
            SchemeBCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { checked ->
                            selectedIds = if (checked) selectedIds + question.id else selectedIds - question.id
                            selectionMessage = null
                        },
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = question.question,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = palette.inkPrimary,
                            modifier = Modifier.semantics { heading() },
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SchemeBStatusPill(
                                label = studyCategoryLabel(question.category),
                                tone = SchemeBStatusTone.IRIS,
                            )
                            SchemeBStatusPill(
                                label = studyMasteryLabel(question.mastery),
                                tone = when (question.mastery) {
                                    StudyMastery.MASTERED -> SchemeBStatusTone.SUCCESS
                                    StudyMastery.LEARNING -> SchemeBStatusTone.WARNING
                                    StudyMastery.NEW -> SchemeBStatusTone.MUTED_DASHED
                                },
                            )
                        }
                    }
                }

                if (question.answer.isNotBlank()) {
                    Text(
                        text = question.answer,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkPrimary,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.study_book_question_no_answer),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                }

                Text(
                    text = stringResource(
                        R.string.study_book_question_sources_title,
                        question.sources.size,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.inkSecondary,
                )
                question.sources.forEach { source ->
                    Text(
                        text = "· " + source.title.ifBlank { studySourceLabel(source.type) } +
                            " (" + studySourceLabel(source.type) + ")",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkMuted,
                    )
                }

                val dueNow = StudyBookPolicy.isDue(question, now)
                Text(
                    text = if (dueNow) {
                        stringResource(R.string.study_book_next_review_due_now)
                    } else {
                        stringResource(
                            R.string.study_book_next_review,
                            InterviewHistoryExporter.formatTimestamp(question.nextReviewAt, "MM-dd HH:mm"),
                        )
                    } + " · " + stringResource(R.string.study_book_review_count, question.reviewCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dueNow) palette.semanticWarning else palette.inkSecondary,
                )

                val latestReview = state.reviewLogs.lastOrNull { it.questionId == question.id }
                Text(
                    text = stringResource(R.string.study_book_mastery_section_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.study_book_mastery_section_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StudyMastery.entries.forEach { mastery ->
                        FilterChip(
                            selected = question.mastery == mastery,
                            onClick = {
                                if (controller.setMastery(question.id, mastery)) {
                                    lastActionQuestionId = question.id
                                    lastAction = StudyLastAction.MasterySet(mastery)
                                    failedActionQuestionId = null
                                } else {
                                    failedActionQuestionId = question.id
                                }
                            },
                            label = { Text(studyMasteryLabel(mastery)) },
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.study_book_review_section_title),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.study_book_review_section_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                Text(
                    text = if (latestReview == null) {
                        stringResource(R.string.study_book_latest_review_none)
                    } else {
                        stringResource(
                            R.string.study_book_latest_review,
                            studyRatingLabel(latestReview.rating),
                            InterviewHistoryExporter.formatTimestamp(latestReview.reviewedAt, "MM-dd HH:mm"),
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StudyReviewRating.entries.forEach { rating ->
                        SchemeBSecondaryButton(
                            text = studyRatingLabel(rating),
                            onClick = {
                                val reviewed = controller.review(question.id, rating)
                                if (reviewed != null) {
                                    lastActionQuestionId = question.id
                                    lastAction = StudyLastAction.Rated(rating)
                                    failedActionQuestionId = null
                                } else {
                                    failedActionQuestionId = question.id
                                }
                            },
                            irisTint = rating == StudyReviewRating.GOOD,
                        )
                    }
                }
                if (latestReview != null) {
                    TextButton(
                        onClick = {
                            correctionError = null
                            correctingQuestionId = question.id
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.study_book_action_correct_latest_review),
                            color = palette.accentIris,
                        )
                    }
                }
                if (failedActionQuestionId == question.id && !state.lastError.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.study_book_error_prefix, state.lastError.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                }

                HorizontalDivider(color = palette.borderHairline)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box {
                        TextButton(
                            onClick = { categoryMenuOpen = true },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.study_book_action_change_category),
                                color = palette.accentIris,
                            )
                        }
                        DropdownMenu(
                            expanded = categoryMenuOpen,
                            onDismissRequest = { categoryMenuOpen = false },
                        ) {
                            StudyCategory.entries.forEach { category ->
                                DropdownMenuItem(
                                    text = { Text(studyCategoryLabel(category)) },
                                    onClick = {
                                        controller.updateCategory(question.id, category)
                                        categoryMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = { pendingDeleteId = question.id },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.study_book_action_delete),
                            color = palette.semanticDangerInk,
                        )
                    }
                }
            }
        }

        Text(
            text = stringResource(R.string.study_book_selection_hint),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkMuted,
            modifier = Modifier.padding(bottom = 16.dp),
        )
    }
}
