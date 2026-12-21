@file:OptIn(ExperimentalLayoutApi::class)

package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.launch

private val QuestionBankCardSessionSaver: Saver<QuestionBankCardSession, Any> =
    listSaver<QuestionBankCardSession, Any>(
        save = { session ->
            listOf(session.bankKey, session.questionIndex, session.revealedQuestionId)
        },
        restore = { values ->
            QuestionBankCardSession(
                bankKey = values[0] as String,
                questionIndex = values[1] as Int,
                revealedQuestionId = values[2] as String,
            )
        },
    )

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
    ) {
        if (banks.isEmpty()) {
            Text(
                text = stringResource(R.string.question_bank_cards_entry_empty),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuestionBankEntryCapsule(
                    text = stringResource(R.string.question_bank_cards_entry_stat_banks, banks.size),
                )
                QuestionBankEntryCapsule(
                    text = stringResource(R.string.question_bank_cards_entry_stat_questions, totalQuestions),
                )
                QuestionBankEntryCapsule(
                    text = stringResource(R.string.question_bank_cards_entry_stat_mastered, masteredCount),
                )
            }
        }
        SchemeBSecondaryButton(
            text = stringResource(R.string.question_bank_cards_entry_action),
            onClick = onOpen,
            irisTint = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun QuestionBankEntryCapsule(text: String) {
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
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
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
    var session by rememberSaveable(stateSaver = QuestionBankCardSessionSaver) {
        mutableStateOf(QuestionBankCardSession())
    }
    val activeBank = banks.firstOrNull { it.key == session.bankKey }
    val goBack: () -> Unit = {
        if (activeBank != null) {
            session = session.clearBank()
        } else {
            onBack()
        }
    }
    BackHandler(onBack = goBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bgCanvas)
            .safeDrawingPadding()
            .imePadding(),
    ) {
        if (activeBank == null) {
            QuestionBankPicker(
                banks = banks,
                state = state,
                onBack = onBack,
                onSelectBank = { bank -> session = session.selectBank(bank.key) },
                onResetStorage = { controller.resetStorage() },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else if (activeBank.questions.isEmpty()) {
            QuestionBankEmptyBank(
                title = activeBank.title,
                backLabel = stringResource(R.string.question_bank_cards_back_to_banks),
                onBack = goBack,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        } else {
            key(activeBank.key) {
                QuestionBankFlashcardDeck(
                    bank = activeBank,
                    state = state,
                    session = session,
                    onSessionChange = { updated -> session = updated },
                    onBack = goBack,
                    onSwitchBank = { session = session.clearBank() },
                    onSelectMastery = { questionId, mastery ->
                        controller.setMastery(
                            activeBank.libraryId,
                            activeBank.documentId,
                            questionId,
                            mastery,
                        )
                    },
                    onResetStorage = { controller.resetStorage() },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun QuestionBankPicker(
    banks: List<QuestionBankCard>,
    state: QuestionBankCardUiState,
    onBack: () -> Unit,
    onSelectBank: (QuestionBankCard) -> Unit,
    onResetStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        QuestionBankTopBar(
            title = stringResource(R.string.question_bank_cards_picker_title),
            backLabel = stringResource(R.string.question_bank_cards_back),
            onBack = onBack,
        )
        Text(
            text = stringResource(R.string.question_bank_cards_picker_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (banks.isEmpty()) {
            SchemeBCard(title = stringResource(R.string.question_bank_cards_picker_empty_title)) {
                Text(
                    text = stringResource(R.string.question_bank_cards_picker_empty_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                )
            }
        } else {
            banks.forEach { bank ->
                QuestionBankPickerRow(
                    bank = bank,
                    counts = state.countsFor(bank),
                    onClick = { onSelectBank(bank) },
                )
            }
        }
        QuestionBankPrivacyNote(stringResource(R.string.question_bank_cards_picker_privacy))
        Text(
            text = stringResource(R.string.question_bank_cards_practice_note),
            style = MaterialTheme.typography.labelSmall,
            color = palette.inkMuted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (state.storageCorrupted) {
            QuestionBankStorageCorruptedNotice(onReset = onResetStorage)
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun QuestionBankPickerRow(
    bank: QuestionBankCard,
    counts: QuestionBankCardMasteryCounts,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(role = Role.Button, onClick = onClick),
        shape = shape,
        color = palette.surfaceCard,
        border = BorderStroke(1.dp, palette.borderHairline),
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = bank.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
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
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SchemeBChevronRightIcon(tint = palette.accentIris, size = 18.dp)
        }
    }
}

@Composable
private fun QuestionBankTopBar(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickLabel: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = schemeBColors()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onBack)
                .semantics { contentDescription = backLabel },
            contentAlignment = Alignment.Center,
        ) {
            SchemeBChevronLeftIcon(tint = palette.accentIris, size = 22.dp)
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = if (onTitleClick != null) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = titleClickLabel,
                            onClick = onTitleClick,
                        )
                } else {
                    Modifier
                },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (onTitleClick != null) {
                    SchemeBChevronDownIcon(tint = palette.inkMuted, size = 16.dp)
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(4.dp))
            trailing()
        }
    }
}

@Composable
private fun QuestionBankEmptyBank(
    title: String,
    backLabel: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Column(
        modifier = modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        QuestionBankTopBar(title = title, backLabel = backLabel, onBack = onBack)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(vertical = 12.dp),
            shape = RoundedCornerShape(24.dp),
            color = palette.surfaceCard,
            border = BorderStroke(1.dp, palette.borderHairline),
            shadowElevation = 6.dp,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.question_bank_cards_empty_questions),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun QuestionBankFlashcardDeck(
    bank: QuestionBankCard,
    state: QuestionBankCardUiState,
    session: QuestionBankCardSession,
    onSessionChange: (QuestionBankCardSession) -> Unit,
    onBack: () -> Unit,
    onSwitchBank: () -> Unit,
    onSelectMastery: (String, StudyMastery) -> Unit,
    onResetStorage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val questionCount = bank.questions.size
    val safeIndex = session.questionIndex.coerceIn(0, questionCount - 1)
    val pagerState = rememberPagerState(initialPage = safeIndex, pageCount = { questionCount })
    val scope = rememberCoroutineScope()
    val currentSession by rememberUpdatedState(session)
    val currentOnSessionChange by rememberUpdatedState(onSessionChange)

    LaunchedEffect(pagerState, questionCount) {
        snapshotFlow { pagerState.currentPage }.collect { page ->
            val updated = currentSession.showQuestion(page, questionCount)
            if (updated != currentSession) {
                currentOnSessionChange(updated)
            }
        }
    }

    val counts = state.countsFor(bank)
    val currentQuestion = bank.questions[safeIndex]
    val currentMastery = state.masteryOf(bank.libraryId, bank.documentId, currentQuestion.id)
    val progress by animateFloatAsState(
        targetValue = (safeIndex + 1f) / questionCount.toFloat(),
        animationSpec = tween(durationMillis = 220),
        label = "questionBankCardProgress",
    )
    val masterySummary = stringResource(
        R.string.question_bank_cards_progress_summary,
        counts.masteredCount,
        counts.learningCount,
    )

    Column(modifier = modifier.padding(horizontal = 16.dp)) {
        QuestionBankTopBar(
            title = bank.title,
            backLabel = stringResource(R.string.question_bank_cards_back_to_banks),
            onBack = onBack,
            subtitle = masterySummary,
            onTitleClick = onSwitchBank,
            titleClickLabel = stringResource(R.string.question_bank_cards_switch_bank),
            trailing = {
                Text(
                    text = stringResource(
                        R.string.question_bank_cards_question_position,
                        safeIndex + 1,
                        questionCount,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = palette.inkPrimary,
                )
            },
        )
        Spacer(modifier = Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.surfaceTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accentIris),
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            pageSpacing = 12.dp,
            beyondViewportPageCount = 1,
        ) { page ->
            val question = bank.questions[page]
            val mastery = state.masteryOf(bank.libraryId, bank.documentId, question.id)
            val revealed = session.isAnswerRevealed(question.id)
            val hasAnswer = question.answer.isNotBlank()
            val answerScrollState = rememberScrollState()
            LaunchedEffect(revealed) {
                if (revealed) answerScrollState.scrollTo(0)
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                QuestionBankFlashcard(
                    question = question,
                    mastery = mastery,
                    revealed = revealed,
                    hasAnswer = hasAnswer,
                    answerScrollState = answerScrollState,
                    onToggleAnswer = {
                        onSessionChange(session.toggleAnswer(question.id, hasAnswer))
                    },
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .fillMaxHeight(),
                )
            }
        }
        PagerAssistRow(
            canGoPrevious = safeIndex > 0,
            canGoNext = safeIndex < questionCount - 1,
            onPrevious = {
                scope.launch {
                    if (pagerState.currentPage > 0) {
                        pagerState.animateScrollToPage(pagerState.currentPage - 1)
                    }
                }
            },
            onNext = {
                scope.launch {
                    if (pagerState.currentPage < questionCount - 1) {
                        pagerState.animateScrollToPage(pagerState.currentPage + 1)
                    }
                }
            },
        )
        if (state.storageCorrupted) {
            QuestionBankStorageCorruptedNotice(onReset = onResetStorage)
            Spacer(modifier = Modifier.height(8.dp))
        } else {
            state.lastError?.takeIf(String::isNotBlank)?.let { error ->
                Text(
                    text = stringResource(R.string.question_bank_cards_error, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.semanticDangerInk,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
        QuestionBankMasteryDock(
            selected = currentMastery,
            enabled = !state.storageCorrupted,
            onSelect = { selected -> onSelectMastery(currentQuestion.id, selected) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun QuestionBankFlashcard(
    question: QuestionBankCardQuestion,
    mastery: StudyMastery,
    revealed: Boolean,
    hasAnswer: Boolean,
    answerScrollState: ScrollState,
    onToggleAnswer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val shape = RoundedCornerShape(24.dp)
    val revealHint = stringResource(R.string.question_bank_cards_tap_to_reveal)
    val hideHint = stringResource(R.string.question_bank_cards_tap_to_hide)
    val answerLabel = stringResource(R.string.question_bank_cards_answer_label)
    val noAnswerLabel = stringResource(R.string.question_bank_cards_no_answer)
    val rawDifficulty = question.difficulty.trim()
    val difficulty = if (rawDifficulty.isNotBlank()) {
        questionBankDifficultyLabel(rawDifficulty)
    } else {
        null
    }
    val badges = buildList {
        if (difficulty != null) add(difficulty)
        question.tags.take(2).forEach { tag ->
            val clean = tag.trim()
            if (clean.isNotBlank()) add(clean.take(24))
        }
    }
    val cardModifier = modifier
        .clip(shape)
        .then(
            if (hasAnswer) {
                Modifier.clickable(
                    onClickLabel = if (revealed) hideHint else revealHint,
                    role = Role.Button,
                    onClick = onToggleAnswer,
                )
            } else {
                Modifier
            },
        )
    Surface(
        modifier = cardModifier,
        shape = shape,
        color = palette.surfaceCard,
        border = BorderStroke(1.dp, palette.borderHairline),
        shadowElevation = 12.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                badges.forEach { badge ->
                    SchemeBStatusPill(label = badge, tone = SchemeBStatusTone.MUTED_DASHED)
                }
                SchemeBMasteryPill(
                    mastery = mastery,
                    label = questionBankMasteryLabel(mastery),
                )
            }
            AnimatedContent(
                targetState = revealed && hasAnswer,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                transitionSpec = {
                    val enter = fadeIn(tween(durationMillis = 220)) +
                        slideInVertically(tween(durationMillis = 260)) { height ->
                            if (targetState) height / 12 else -height / 12
                        }
                    val exit = fadeOut(tween(durationMillis = 140)) +
                        slideOutVertically(tween(durationMillis = 180)) { height ->
                            if (targetState) -height / 14 else height / 14
                        }
                    enter togetherWith exit
                },
                label = "questionBankCardAnswer",
            ) { expanded ->
                if (expanded) {
                    ExpandedFlashcardBody(
                        question = question,
                        answerLabel = answerLabel,
                        hideHint = hideHint,
                        scrollState = answerScrollState,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    CollapsedFlashcardBody(
                        question = question,
                        hasAnswer = hasAnswer,
                        revealHint = revealHint,
                        noAnswerLabel = noAnswerLabel,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun CollapsedFlashcardBody(
    question: QuestionBankCardQuestion,
    hasAnswer: Boolean,
    revealHint: String,
    noAnswerLabel: String,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val questionScrollState = rememberScrollState()
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            val viewportHeight = maxHeight
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(questionScrollState),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = viewportHeight)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = question.question,
                        style = questionBankQuestionStyle(question.question),
                        color = palette.inkPrimary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { heading() },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasAnswer) {
                Text(
                    text = revealHint,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.inkMuted,
                )
                Spacer(modifier = Modifier.width(4.dp))
                SchemeBChevronDownIcon(tint = palette.inkMuted, size = 14.dp)
            } else {
                Text(
                    text = noAnswerLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.inkMuted,
                )
            }
        }
    }
}

@Composable
private fun ExpandedFlashcardBody(
    question: QuestionBankCardQuestion,
    answerLabel: String,
    hideHint: String,
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = question.question,
                style = MaterialTheme.typography.titleLarge.copy(lineHeight = 27.sp),
                color = palette.inkPrimary,
                modifier = Modifier.semantics { heading() },
            )
            HorizontalDivider(color = palette.borderHairline)
            Text(
                text = answerLabel,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.accentIris,
            )
            Text(
                text = question.answer.trim(),
                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp),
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = hideHint,
                style = MaterialTheme.typography.labelMedium,
                color = palette.inkMuted,
            )
            Spacer(modifier = Modifier.width(4.dp))
            SchemeBChevronDownIcon(tint = palette.inkMuted, size = 14.dp, expanded = true)
        }
    }
}

@Composable
private fun PagerAssistRow(
    canGoPrevious: Boolean,
    canGoNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        PagerAssistButton(
            description = stringResource(R.string.question_bank_cards_previous),
            enabled = canGoPrevious,
            onClick = onPrevious,
            icon = { tint -> SchemeBChevronLeftIcon(tint = tint, size = 20.dp) },
        )
        Text(
            text = stringResource(R.string.question_bank_cards_swipe_hint),
            style = MaterialTheme.typography.labelSmall,
            color = palette.inkMuted,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 6.dp),
        )
        PagerAssistButton(
            description = stringResource(R.string.question_bank_cards_next),
            enabled = canGoNext,
            onClick = onNext,
            icon = { tint -> SchemeBChevronRightIcon(tint = tint, size = 20.dp) },
        )
    }
}

@Composable
private fun PagerAssistButton(
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val tint = if (enabled) palette.inkSecondary else palette.inkMuted.copy(alpha = 0.35f)
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        icon(tint)
    }
}

@Composable
private fun QuestionBankMasteryDock(
    selected: StudyMastery,
    enabled: Boolean,
    onSelect: (StudyMastery) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = palette.surfaceCard,
        border = BorderStroke(1.dp, palette.borderHairline),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StudyMastery.entries.forEach { mastery ->
                SchemeBMasteryOption(
                    mastery = mastery,
                    label = questionBankMasteryLabel(mastery),
                    selected = mastery == selected,
                    enabled = enabled,
                    onClick = { onSelect(mastery) },
                    dense = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }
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
        shape = RoundedCornerShape(16.dp),
        color = palette.semanticDangerBg,
        border = BorderStroke(1.dp, palette.semanticDangerBorder),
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
        shape = RoundedCornerShape(14.dp),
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
private fun questionBankQuestionStyle(question: String): TextStyle {
    val longQuestion = question.length > 90
    return MaterialTheme.typography.headlineMedium.copy(
        fontSize = if (longQuestion) 19.sp else 22.sp,
        lineHeight = if (longQuestion) 28.sp else 32.sp,
        letterSpacing = (-0.2).sp,
    )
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
