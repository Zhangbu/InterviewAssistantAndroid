@file:OptIn(ExperimentalLayoutApi::class)

package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun QuestionBankCardEntryCard(
    libraries: List<KnowledgeLibrary>,
    controller: QuestionBankCardController,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val state by controller.state.collectAsState()
    val banks = remember(libraries) { QuestionBankCardParser.collectBanks(libraries) }
    val totalQuestions = banks.sumOf { it.questions.size }
    val masteredCount = banks.sumOf { state.countsFor(it).masteredCount }
    SchemeBCard(
        modifier = modifier,
        title = stringResource(R.string.question_bank_cards_entry_title),
        subtitle = stringResource(R.string.question_bank_cards_entry_subtitle),
    ) {
        Text(
            text = if (banks.isEmpty()) {
                stringResource(R.string.question_bank_cards_entry_empty)
            } else {
                stringResource(
                    R.string.question_bank_cards_entry_summary,
                    banks.size,
                    totalQuestions,
                    masteredCount,
                )
            },
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        SchemeBSecondaryButton(
            text = stringResource(R.string.question_bank_cards_entry_action),
            onClick = onOpen,
            irisTint = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun QuestionBankCardScreen(
    libraries: List<KnowledgeLibrary>,
    controller: QuestionBankCardController,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val state by controller.state.collectAsState()
    val banks = remember(libraries) { QuestionBankCardParser.collectBanks(libraries) }
    var selectedBankKey by rememberSaveable { mutableStateOf("") }
    var questionIndex by rememberSaveable { mutableIntStateOf(0) }
    var answerExpanded by rememberSaveable { mutableStateOf(false) }
    val activeBank = banks.firstOrNull { it.key == selectedBankKey }
    val goBack: () -> Unit = {
        if (activeBank != null) {
            selectedBankKey = ""
            questionIndex = 0
            answerExpanded = false
        } else {
            onBack()
        }
    }
    BackHandler(onBack = goBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SchemeBSubPageTopBar(
            title = activeBank?.title ?: stringResource(R.string.question_bank_cards_title),
            backLabel = if (activeBank != null) {
                stringResource(R.string.question_bank_cards_back_to_banks)
            } else {
                stringResource(R.string.question_bank_cards_back)
            },
            onBack = goBack,
        )

        if (activeBank == null) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (banks.isEmpty()) {
                    SchemeBCard(title = stringResource(R.string.question_bank_cards_picker_empty_title)) {
                        Text(
                            text = stringResource(R.string.question_bank_cards_picker_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.inkSecondary,
                        )
                    }
                } else {
                    SchemeBCard(
                        title = stringResource(R.string.question_bank_cards_picker_title),
                        subtitle = stringResource(R.string.question_bank_cards_picker_subtitle),
                    ) {
                        banks.forEach { bank ->
                            val counts = state.countsFor(bank)
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        selectedBankKey = bank.key
                                        questionIndex = 0
                                        answerExpanded = false
                                    },
                                shape = RoundedCornerShape(14.dp),
                                color = palette.surfaceSubtle,
                                border = BorderStroke(1.dp, palette.borderHairline),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 64.dp)
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = bank.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.inkPrimary,
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.question_bank_cards_bank_meta,
                                                bank.libraryName.ifBlank { bank.title },
                                                bank.questions.size,
                                                counts.masteredCount,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.inkMuted,
                                        )
                                    }
                                    SchemeBChevronRightIcon(tint = palette.inkMuted, size = 18.dp)
                                }
                            }
                        }
                    }
                }
                QuestionBankPrivacyNote(stringResource(R.string.question_bank_cards_picker_privacy))
                if (state.storageCorrupted) {
                    QuestionBankStorageCorruptedNotice(onReset = { controller.resetStorage() })
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
            return@Column
        }

        val questionCount = activeBank.questions.size
        if (questionCount == 0) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                SchemeBCard {
                    Text(
                        text = stringResource(R.string.question_bank_cards_empty_questions),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkSecondary,
                    )
                }
            }
            return@Column
        }

        val safeIndex = questionIndex.coerceIn(0, questionCount - 1)
        val question = activeBank.questions[safeIndex]
        val counts = state.countsFor(activeBank)
        val mastery = state.masteryOf(activeBank.libraryId, activeBank.documentId, question.id)
        val scrollState = rememberScrollState()
        LaunchedEffect(activeBank.key, safeIndex) {
            scrollState.scrollTo(0)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SchemeBCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            R.string.question_bank_cards_question_position,
                            safeIndex + 1,
                            questionCount,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.inkPrimary,
                    )
                    Text(
                        text = stringResource(
                            R.string.question_bank_cards_progress_summary,
                            counts.masteredCount,
                            counts.learningCount,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.inkSecondary,
                    )
                }
                LinearProgressIndicator(
                    progress = { (safeIndex + 1).toFloat() / questionCount.toFloat() },
                    modifier = Modifier.fillMaxWidth(),
                    color = palette.accentIris,
                    trackColor = palette.surfaceTrack,
                )
            }

            SchemeBCard {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SchemeBStatusPill(
                        label = stringResource(R.string.question_bank_cards_question_number_pill, safeIndex + 1),
                        tone = SchemeBStatusTone.IRIS,
                    )
                    if (question.difficulty.isNotBlank()) {
                        SchemeBStatusPill(
                            label = questionBankDifficultyLabel(question.difficulty),
                            tone = SchemeBStatusTone.MUTED_DASHED,
                        )
                    }
                    question.tags.take(2).forEach { tag ->
                        SchemeBStatusPill(
                            label = tag.take(24),
                            tone = SchemeBStatusTone.MUTED_DASHED,
                        )
                    }
                }
                Text(
                    text = question.question,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                    modifier = Modifier.semantics { heading() },
                )

                val answer = question.answer.trim()
                if (answer.isNotBlank()) {
                    SchemeBSecondaryButton(
                        text = stringResource(
                            if (answerExpanded) {
                                R.string.question_bank_cards_hide_answer
                            } else {
                                R.string.question_bank_cards_show_answer
                            },
                        ),
                        onClick = { answerExpanded = !answerExpanded },
                        irisTint = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (answerExpanded) {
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
                                    text = stringResource(R.string.question_bank_cards_answer_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.accentIris,
                                )
                                Text(
                                    text = answer,
                                    style = MaterialTheme.typography.bodyMedium,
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
                    }
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.surfaceSubtle,
                        border = BorderStroke(1.dp, palette.borderHairline),
                    ) {
                        Text(
                            text = stringResource(R.string.question_bank_cards_no_answer),
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.inkMuted,
                        )
                    }
                }

                HorizontalDivider(color = palette.borderHairline)
                Text(
                    text = stringResource(R.string.question_bank_cards_mastery_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                QuestionBankMasterySelector(
                    selected = mastery,
                    enabled = !state.storageCorrupted,
                    onSelect = { selected ->
                        controller.setMastery(
                            activeBank.libraryId,
                            activeBank.documentId,
                            question.id,
                            selected,
                        )
                    },
                )
                if (state.storageCorrupted) {
                    QuestionBankStorageCorruptedNotice(onReset = { controller.resetStorage() })
                } else {
                    state.lastError?.takeIf(String::isNotBlank)?.let { error ->
                        Text(
                            text = stringResource(R.string.question_bank_cards_error, error),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.question_bank_cards_practice_note),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        SchemeBResponsiveTwoButtons(
            modifier = Modifier.padding(bottom = 12.dp),
            first = { buttonModifier ->
                SchemeBSecondaryButton(
                    text = stringResource(R.string.question_bank_cards_previous),
                    enabled = safeIndex > 0,
                    modifier = buttonModifier,
                    onClick = {
                        if (safeIndex > 0) {
                            questionIndex = safeIndex - 1
                            answerExpanded = false
                        }
                    },
                )
            },
            second = { buttonModifier ->
                SchemeBPrimaryButton(
                    text = stringResource(R.string.question_bank_cards_next),
                    enabled = safeIndex < questionCount - 1,
                    modifier = buttonModifier,
                    onClick = {
                        if (safeIndex < questionCount - 1) {
                            questionIndex = safeIndex + 1
                            answerExpanded = false
                        }
                    },
                )
            },
        )
    }
}

@Composable
private fun QuestionBankStorageCorruptedNotice(
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.surfaceSubtle,
        border = BorderStroke(1.dp, palette.semanticDangerInk),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.question_bank_cards_storage_corrupted),
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
            SchemeBSecondaryButton(
                text = stringResource(R.string.question_bank_cards_action_reset_storage),
                onClick = onReset,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun QuestionBankPrivacyNote(text: String, modifier: Modifier = Modifier) {
    val palette = schemeBColors()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.accentIrisSoft,
        border = BorderStroke(1.dp, palette.accentIrisBorder),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = palette.accentIris,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun QuestionBankMasterySelector(
    selected: StudyMastery,
    enabled: Boolean,
    onSelect: (StudyMastery) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StudyMastery.entries.forEach { mastery ->
            val isSelected = mastery == selected
            val background = if (isSelected) palette.accentIrisSoftAlt else palette.surfaceSubtle
            val foreground = when {
                !enabled -> palette.inkMuted
                isSelected -> palette.accentIris
                else -> palette.inkSecondary
            }
            val border = if (isSelected) palette.accentIris else palette.borderHairline
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .selectable(
                        selected = isSelected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(mastery) },
                    ),
                shape = RoundedCornerShape(12.dp),
                color = background,
                border = BorderStroke(1.dp, border),
            ) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isSelected) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(foreground),
                        )
                    }
                    Text(
                        text = questionBankMasteryLabel(mastery),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = foreground,
                    )
                }
            }
        }
    }
}

@Composable
private fun questionBankMasteryLabel(mastery: StudyMastery): String = stringResource(
    when (mastery) {
        StudyMastery.NEW -> R.string.question_bank_cards_mastery_new
        StudyMastery.LEARNING -> R.string.question_bank_cards_mastery_learning
        StudyMastery.MASTERED -> R.string.question_bank_cards_mastery_mastered
    },
)

@Composable
private fun questionBankDifficultyLabel(difficulty: String): String {
    return when (difficulty.trim().lowercase(Locale.ROOT)) {
        "easy" -> stringResource(R.string.question_bank_cards_difficulty_easy)
        "medium" -> stringResource(R.string.question_bank_cards_difficulty_medium)
        "hard" -> stringResource(R.string.question_bank_cards_difficulty_hard)
        else -> difficulty.trim()
    }
}
