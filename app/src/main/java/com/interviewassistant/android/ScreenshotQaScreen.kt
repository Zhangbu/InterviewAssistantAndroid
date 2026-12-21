package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
private fun screenshotQaFocusLabel(focus: ScreenshotQaFocus): String = stringResource(
    when (focus) {
        ScreenshotQaFocus.AUTO -> R.string.screenshot_qa_focus_auto
        ScreenshotQaFocus.ALGORITHM -> R.string.screenshot_qa_focus_algorithm
        ScreenshotQaFocus.SQL -> R.string.screenshot_qa_focus_sql
        ScreenshotQaFocus.CODE_REVIEW -> R.string.screenshot_qa_focus_code_review
        ScreenshotQaFocus.ARCHITECTURE -> R.string.screenshot_qa_focus_architecture
    },
)

@Composable
private fun screenshotQaVisionReasonLabel(reason: JdImageVisionUnavailableReason): String = stringResource(
    when (reason) {
        JdImageVisionUnavailableReason.PROVIDER_KEY_MISSING -> R.string.screenshot_qa_vision_unavailable_hint
        JdImageVisionUnavailableReason.MODEL_IMAGE_INPUT_NOT_ENABLED -> R.string.screenshot_qa_vision_unavailable_hint
        JdImageVisionUnavailableReason.PROTOCOL_UNSUPPORTED -> R.string.screenshot_qa_vision_unavailable_hint
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScreenshotQaScreen(
    state: ScreenshotQaUiState,
    onBack: () -> Unit,
    onPickImages: () -> Unit,
    onMoveImage: (Int, Int) -> Unit,
    onRemoveImage: (Int) -> Unit,
    onModeChange: (ScreenshotQaMode) -> Unit,
    onFocusChange: (ScreenshotQaFocus) -> Unit,
    onLocalOcr: () -> Unit,
    onAnalyzeText: () -> Unit,
    onVisionAnalyze: () -> Unit,
    onConfirmUpload: () -> Unit,
    onCancelUpload: () -> Unit,
    onCancelActive: () -> Unit,
    onOcrTextChange: (String) -> Unit,
    onClearAll: () -> Unit,
    onCopyCode: (String) -> Unit,
    onOpenProviderSettings: () -> Unit,
    modifier: Modifier = Modifier,
    studyBookController: StudyBookController? = null,
) {
    val palette = schemeBColors()
    BackHandler(enabled = true, onBack = onBack)
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }
    var imagesExpanded by rememberSaveable { mutableStateOf(false) }
    var modeExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = privacyExpanded || imagesExpanded || modeExpanded) {
        privacyExpanded = false
        imagesExpanded = false
        modeExpanded = false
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
            title = stringResource(R.string.screenshot_qa_title),
            backLabel = stringResource(R.string.screenshot_qa_back),
            onBack = onBack,
        )

        SchemeBCollapsibleCard(
            title = stringResource(R.string.screenshot_qa_privacy_title),
            subtitle = stringResource(R.string.screenshot_qa_privacy_summary),
            expanded = privacyExpanded,
            onToggle = { privacyExpanded = !privacyExpanded },
        ) {
            Text(
                text = stringResource(R.string.screenshot_qa_privacy_body),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )
            Text(
                text = stringResource(
                    R.string.screenshot_qa_provider_text,
                    state.textProviderLabel.ifBlank { stringResource(R.string.screenshot_qa_not_configured) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkPrimary,
            )
            Text(
                text = stringResource(
                    R.string.screenshot_qa_provider_vision,
                    state.visionProviderLabel.ifBlank { stringResource(R.string.screenshot_qa_not_configured) },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkPrimary,
            )
            if (state.visionUnavailableReason != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.semanticWarningBg,
                    border = BorderStroke(1.dp, palette.semanticWarningBorder),
                ) {
                    Text(
                        text = stringResource(R.string.screenshot_qa_vision_unavailable_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticWarning,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
            TextButton(
                onClick = onOpenProviderSettings,
                modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.screenshot_qa_open_settings),
                    color = palette.accentIris,
                )
            }
        }

        SchemeBCollapsibleCard(
            title = stringResource(R.string.screenshot_qa_images_title),
            subtitle = stringResource(
                R.string.screenshot_qa_images_subtitle,
                state.images.size,
                SCREENSHOT_QA_MAX_IMAGES,
            ),
            expanded = imagesExpanded,
            onToggle = { imagesExpanded = !imagesExpanded },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SchemeBSecondaryButton(
                    text = stringResource(R.string.screenshot_qa_pick_images),
                    onClick = onPickImages,
                    enabled = state.canEditImages,
                    modifier = Modifier.weight(1f),
                )
                if (state.images.isNotEmpty()) {
                    TextButton(
                        onClick = onClearAll,
                        enabled = state.canEditImages,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.screenshot_qa_clear))
                    }
                }
            }
            if (state.images.isEmpty()) {
                Text(
                    text = stringResource(R.string.screenshot_qa_images_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
            }
            state.images.forEachIndexed { index, _ ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surfaceSubtle,
                    border = BorderStroke(1.dp, palette.borderHairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.screenshot_qa_image_label, index + 1),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.inkPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { onMoveImage(index, -1) },
                            enabled = state.canEditImages && index > 0,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.screenshot_qa_move_up), style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = { onMoveImage(index, 1) },
                            enabled = state.canEditImages && index < state.images.lastIndex,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(stringResource(R.string.screenshot_qa_move_down), style = MaterialTheme.typography.labelMedium)
                        }
                        TextButton(
                            onClick = { onRemoveImage(index) },
                            enabled = state.canEditImages,
                            modifier = Modifier.heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.screenshot_qa_remove),
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.semanticDangerInk,
                            )
                        }
                    }
                }
            }
        }

        SchemeBCollapsibleCard(
            title = stringResource(R.string.screenshot_qa_mode_title),
            subtitle = stringResource(
                if (state.mode == ScreenshotQaMode.LOCAL_OCR) R.string.screenshot_qa_mode_local
                else R.string.screenshot_qa_mode_vision,
            ) + " · " + screenshotQaFocusLabel(state.focus),
            expanded = modeExpanded,
            onToggle = { modeExpanded = !modeExpanded },
        ) {
            SchemeBSegmentedControl(
                options = listOf(
                    ScreenshotQaMode.LOCAL_OCR.name to stringResource(R.string.screenshot_qa_mode_local),
                    ScreenshotQaMode.VISION_MODEL.name to stringResource(R.string.screenshot_qa_mode_vision),
                ),
                selected = state.mode.name,
                enabled = state.canEditImages,
                onSelect = { key ->
                    ScreenshotQaMode.entries.firstOrNull { it.name == key }?.let(onModeChange)
                },
            )
            Text(
                text = stringResource(
                    if (state.mode == ScreenshotQaMode.LOCAL_OCR) R.string.screenshot_qa_mode_local_hint
                    else R.string.screenshot_qa_mode_vision_hint,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkSecondary,
            )

            Text(
                text = stringResource(R.string.screenshot_qa_focus_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = palette.inkPrimary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                ScreenshotQaFocus.entries.forEach { focus ->
                    FilterChip(
                        selected = state.focus == focus,
                        onClick = { onFocusChange(focus) },
                        enabled = state.canEditImages,
                        label = { Text(screenshotQaFocusLabel(focus)) },
                    )
                }
            }
            val detected = detectScreenshotQaFocus(state.ocrText)
            if (state.focus == ScreenshotQaFocus.AUTO && detected != ScreenshotQaFocus.AUTO) {
                Text(
                    text = stringResource(R.string.screenshot_qa_auto_detected, screenshotQaFocusLabel(detected)),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.accentIris,
                )
            }
        }

        if (state.mode == ScreenshotQaMode.LOCAL_OCR) {
            SchemeBCard(title = stringResource(R.string.screenshot_qa_analyze_title)) {
                SchemeBPrimaryButton(
                    text = stringResource(R.string.screenshot_qa_local_action),
                    onClick = onLocalOcr,
                    enabled = state.canStartLocalOcr,
                )
                if (state.ocrText.isNotBlank() || state.phase == ScreenshotQaPhase.OCR_READY) {
                    OutlinedTextField(
                        value = state.ocrText,
                        onValueChange = onOcrTextChange,
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.screenshot_qa_ocr_text_label)) },
                        supportingText = {
                            Text(
                                stringResource(
                                    R.string.screenshot_qa_ocr_text_hint,
                                    state.textProviderLabel.ifBlank { stringResource(R.string.screenshot_qa_not_configured) },
                                ),
                            )
                        },
                        minLines = 4,
                        maxLines = 10,
                    )
                    SchemeBPrimaryButton(
                        text = stringResource(R.string.screenshot_qa_analyze_text),
                        onClick = onAnalyzeText,
                        enabled = state.canAnalyzeText,
                    )
                }
            }
        } else {
            SchemeBCard(title = stringResource(R.string.screenshot_qa_analyze_title)) {
                SchemeBPrimaryButton(
                    text = stringResource(R.string.screenshot_qa_vision_action),
                    onClick = onVisionAnalyze,
                    enabled = state.canStartVision,
                )
                Text(
                    text = stringResource(R.string.screenshot_qa_mode_vision_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                state.visionUnavailableReason?.let { reason ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = palette.semanticWarningBg,
                        border = BorderStroke(1.dp, palette.semanticWarningBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = screenshotQaVisionReasonLabel(reason),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticWarning,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.screenshot_qa_use_local_fallback),
                        onClick = { onModeChange(ScreenshotQaMode.LOCAL_OCR) },
                        enabled = state.canEditImages,
                    )
                }
            }
        }

        if (state.isBusy) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.surfaceCard,
                border = BorderStroke(1.dp, palette.borderHairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val status = when (state.phase) {
                        ScreenshotQaPhase.OCR_RUNNING -> stringResource(
                            R.string.screenshot_qa_ocr_running,
                            state.progressDone,
                            state.progressTotal,
                        )
                        ScreenshotQaPhase.VISION_RUNNING -> stringResource(
                            R.string.screenshot_qa_vision_running,
                            state.progressDone,
                            state.progressTotal,
                        )
                        else -> stringResource(R.string.screenshot_qa_text_running)
                    }
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.inkPrimary,
                    )
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.screenshot_qa_cancel_active),
                        onClick = onCancelActive,
                    )
                }
            }
        }

        if (state.error.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.semanticDangerBg,
                border = BorderStroke(1.dp, palette.semanticDangerBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screenshot_qa_error_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.semanticDangerInk,
                    )
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.semanticDangerInk,
                    )
                }
            }
        }

        if (state.notice.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = state.notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkPrimary,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        if (state.answer.isNotBlank()) {
            SchemeBCard(
                title = stringResource(R.string.screenshot_qa_answer_title),
                subtitle = state.providerLabel.takeIf { it.isNotBlank() }?.let {
                    stringResource(R.string.screenshot_qa_answer_provider, it)
                }.orEmpty(),
            ) {
                ScreenshotQaAnswerContent(
                    text = state.answer,
                    onCopyCode = onCopyCode,
                )
                studyBookController?.let { controller ->
                    StudyFavoriteButton(
                        controller = controller,
                        question = state.ocrText,
                        answer = state.answer,
                        sourceType = StudySourceType.SCREENSHOT_QA,
                        sourceId = state.images.joinToString(",") { it.id }.ifBlank {
                            StudyBookPolicy.questionFingerprint(state.ocrText)
                        },
                        sourceTitle = stringResource(R.string.study_book_source_screenshot_title),
                    )
                }
            }
        }

        Box(modifier = Modifier.heightIn(min = 16.dp))
    }

    state.pendingConsent?.let { consent ->
        val focusLabel = screenshotQaFocusLabel(consent.focus)
        val imageLabels = consent.imageIds.indices.map { index ->
            stringResource(R.string.screenshot_qa_image_label, index + 1)
        }.joinToString(", ")
        AlertDialog(
            onDismissRequest = onCancelUpload,
            title = { Text(stringResource(R.string.screenshot_qa_consent_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(
                            R.string.screenshot_qa_consent_body,
                            consent.providerLabel,
                            consent.imageCount,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.screenshot_qa_consent_endpoint, consent.endpoint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    Text(
                        text = imageLabels,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    Text(
                        text = stringResource(R.string.screenshot_qa_focus_title) + " · " + focusLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmUpload,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.screenshot_qa_consent_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onCancelUpload,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.screenshot_qa_consent_cancel))
                }
            },
        )
    }
}

@Composable
private fun ScreenshotQaAnswerContent(
    text: String,
    onCopyCode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = schemeBColors()
    val segments = remember(text) { parseScreenshotQaAnswer(text) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        segments.forEach { segment ->
            when (segment) {
                is ScreenshotQaAnswerSegment.Prose -> {
                    Text(
                        text = segment.text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = palette.inkPrimary,
                    )
                }
                is ScreenshotQaAnswerSegment.Code -> {
                    ScreenshotQaCodeBlock(
                        language = segment.language,
                        code = segment.code,
                        onCopyCode = onCopyCode,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScreenshotQaCodeBlock(
    language: String,
    code: String,
    onCopyCode: (String) -> Unit,
) {
    val palette = schemeBColors()
    val lines = remember(code) { splitScreenshotQaCodeLines(code) }
    val tokenLines = remember(lines, language) {
        lines.map { line -> highlightScreenshotQaLine(line, language) }
    }
    val lineNumberWidth = remember(lines) { maxOf(1, lines.size.toString().length) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = palette.codeSurface,
    ) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = palette.codeKeyword,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { onCopyCode(screenshotQaCopyCode(ScreenshotQaAnswerSegment.Code(language, code))) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screenshot_qa_copy_code),
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.codeKeyword,
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
            ) {
                Column(modifier = Modifier.padding(end = 10.dp)) {
                    lines.forEachIndexed { index, _ ->
                        Text(
                            text = (index + 1).toString().padStart(lineNumberWidth),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = palette.inkMuted,
                            softWrap = false,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                ) {
                    Column {
                        tokenLines.forEach { tokens ->
                            val annotated = remember(tokens) {
                                buildAnnotatedString {
                                    tokens.forEach { token ->
                                        withStyle(SpanStyle(color = screenshotQaTokenColor(token.kind, palette))) {
                                            append(token.text)
                                        }
                                    }
                                }
                            }
                            Text(
                                text = annotated,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                lineHeight = 19.sp,
                                color = palette.codeText,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun screenshotQaTokenColor(kind: ScreenshotQaTokenKind, palette: SchemeBColorPalette): Color = when (kind) {
    ScreenshotQaTokenKind.PLAIN -> palette.codeText
    ScreenshotQaTokenKind.KEYWORD -> palette.codeKeyword
    ScreenshotQaTokenKind.STRING -> Color(0xFF9AD7A6)
    ScreenshotQaTokenKind.COMMENT -> Color(0xFFA7A3B3)
    ScreenshotQaTokenKind.NUMBER -> Color(0xFFF5C478)
    ScreenshotQaTokenKind.ANNOTATION -> Color(0xFF8FC7F0)
}
