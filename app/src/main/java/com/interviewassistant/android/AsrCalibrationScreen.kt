package com.interviewassistant.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Lightweight on-device personal read-aloud calibration screen (ASR-10).
 *
 * Reuses only local SenseVoice offline ASR with explicit microphone authorization, zero paid/network
 * requests, zero stored recordings, Chinese-anchor alignment, and per-item user confirmation into
 * the existing editable/deletable local technical vocabulary.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AsrCalibrationScreen(
    controller: AsrCalibrationController,
    onBack: () -> Unit,
) {
    val palette = schemeBColors()
    val context = LocalContext.current
    val state by controller.state.collectAsState()

    fun handleBack() {
        controller.cancel()
        onBack()
    }

    BackHandler(onBack = ::handleBack)
    DisposableEffect(controller) {
        onDispose { controller.cancel() }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        controller.startReading()
    }

    fun requestStartReading() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.startReading()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SchemeBSubPageTopBar(
            title = stringResource(R.string.asr_calibration_title),
            backLabel = stringResource(R.string.tech_vocab_back),
            onBack = ::handleBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Review results card surfaces immediately at top once local analysis finishes
            if (state.phase == AsrCalibrationPhase.REVIEW) {
                SchemeBCard(
                    title = stringResource(R.string.asr_calibration_review_title),
                    subtitle = stringResource(
                        R.string.asr_calibration_review_summary,
                        state.matchedTargetsCount,
                        state.totalTargetsCount,
                        state.candidates.size,
                    ),
                ) {
                    Text(
                        text = stringResource(R.string.asr_calibration_reference_label, state.referenceText),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    Text(
                        text = stringResource(R.string.asr_calibration_recognized_label, state.recognizedText),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )

                    if (state.confirmedCount > 0) {
                        SchemeBStatusPill(
                            label = stringResource(R.string.asr_calibration_confirmed_count, state.confirmedCount),
                            tone = SchemeBStatusTone.SUCCESS,
                        )
                    }

                    HorizontalDivider(color = palette.borderHairline)

                    if (state.candidates.isEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = palette.semanticSuccessBg,
                            border = BorderStroke(1.dp, palette.semanticSuccessBorder),
                        ) {
                            Text(
                                text = stringResource(R.string.asr_calibration_no_candidates),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.semanticSuccess,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.asr_calibration_candidates_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.inkSecondary,
                        )
                        state.candidates.forEach { candidate ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = palette.surfaceSubtle,
                                border = BorderStroke(1.dp, palette.borderHairline),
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
                                            text = "${candidate.observedText} → ${candidate.targetTerm}",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = palette.inkPrimary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        when (candidate.status) {
                                            CalibrationCandidateStatus.CONFIRMED -> SchemeBStatusPill(
                                                label = stringResource(R.string.asr_calibration_status_confirmed),
                                                tone = SchemeBStatusTone.SUCCESS,
                                            )
                                            CalibrationCandidateStatus.IGNORED -> SchemeBStatusPill(
                                                label = stringResource(R.string.asr_calibration_status_ignored),
                                                tone = SchemeBStatusTone.MUTED_DASHED,
                                            )
                                            CalibrationCandidateStatus.PENDING -> Unit
                                        }
                                    }
                                    Text(
                                        text = stringResource(R.string.asr_calibration_anchor_snippet, candidate.anchorSnippet),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                    if (candidate.status == CalibrationCandidateStatus.PENDING) {
                                        SchemeBResponsiveTwoButtons(
                                            first = { mod ->
                                                SchemeBSecondaryButton(
                                                    text = stringResource(R.string.asr_calibration_action_confirm_item),
                                                    irisTint = true,
                                                    onClick = { controller.confirmCandidate(candidate.id) },
                                                    modifier = mod,
                                                )
                                            },
                                            second = { mod ->
                                                SchemeBSecondaryButton(
                                                    text = stringResource(R.string.asr_calibration_action_ignore_item),
                                                    onClick = { controller.ignoreCandidate(candidate.id) },
                                                    modifier = mod,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SchemeBSecondaryButton(
                        text = stringResource(R.string.asr_calibration_action_reread),
                        onClick = controller::retry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Usage & privacy disclosure banner
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = palette.accentIrisSoft,
                border = BorderStroke(1.dp, palette.accentIrisBorder),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.asr_calibration_privacy_title),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accentIris,
                    )
                    Text(
                        text = stringResource(R.string.asr_calibration_privacy_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkPrimary,
                    )
                }
            }

            // Preset selector card
            SchemeBCard(
                title = stringResource(R.string.asr_calibration_prompt_card_title),
                subtitle = stringResource(R.string.asr_calibration_prompt_card_subtitle),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val canSwitch = state.phase != AsrCalibrationPhase.RECORDING &&
                        state.phase != AsrCalibrationPhase.ANALYZING
                    state.presets.forEach { preset ->
                        val selected = preset.id == state.selectedPresetId
                        val labelRes = when (preset.id) {
                            AsrCalibrationPresets.DATABASE_SQL_ID -> R.string.asr_calibration_preset_db
                            AsrCalibrationPresets.BACKEND_CLOUD_ID -> R.string.asr_calibration_preset_backend
                            else -> R.string.asr_calibration_preset_ai_mobile
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (selected) palette.accentIrisSoft else palette.surfaceSubtle,
                            border = BorderStroke(
                                1.dp,
                                if (selected) palette.accentIris else palette.borderHairline,
                            ),
                            onClick = { if (canSwitch) controller.selectPreset(preset.id) },
                            enabled = canSwitch,
                        ) {
                            Text(
                                text = stringResource(labelRes),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) palette.accentIris else palette.inkSecondary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }

                // Annotated reference prompt
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = palette.surfaceSubtle,
                    border = BorderStroke(1.dp, palette.borderHairline),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = state.referenceText,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = palette.inkPrimary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            state.activePreset.targets.forEach { target ->
                                SchemeBStatusPill(
                                    label = target.canonicalTerm,
                                    tone = SchemeBStatusTone.IRIS,
                                )
                            }
                        }
                    }
                }

                // Error banner
                if (state.phase == AsrCalibrationPhase.ERROR && state.errorKind != AsrCalibrationErrorKind.NONE) {
                    val errorRes = when (state.errorKind) {
                        AsrCalibrationErrorKind.NO_LOCAL_MODEL -> R.string.asr_calibration_error_no_model
                        AsrCalibrationErrorKind.NO_MIC_PERMISSION -> R.string.asr_calibration_error_no_permission
                        AsrCalibrationErrorKind.CAPTURE_CONFLICT -> R.string.asr_calibration_error_capture_conflict
                        AsrCalibrationErrorKind.EMPTY_AUDIO -> R.string.asr_calibration_error_empty_audio
                        AsrCalibrationErrorKind.RECORD_FAILED -> R.string.asr_calibration_error_record_failed
                        AsrCalibrationErrorKind.DECODE_FAILED -> R.string.asr_calibration_error_decode_failed
                        AsrCalibrationErrorKind.NONE -> R.string.asr_calibration_error_decode_failed
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.semanticDangerBg,
                        border = BorderStroke(1.dp, palette.semanticDangerBorder),
                    ) {
                        Text(
                            text = stringResource(errorRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                // Phase-specific controls
                when (state.phase) {
                    AsrCalibrationPhase.IDLE, AsrCalibrationPhase.ERROR -> {
                        SchemeBPrimaryButton(
                            text = stringResource(
                                if (state.phase == AsrCalibrationPhase.ERROR) {
                                    R.string.asr_calibration_action_retry
                                } else {
                                    R.string.asr_calibration_action_start
                                },
                            ),
                            onClick = ::requestStartReading,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    AsrCalibrationPhase.RECORDING -> {
                        Text(
                            text = stringResource(R.string.asr_calibration_recording_status, state.recordingSeconds),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.accentIris,
                        )
                        LinearProgressIndicator(
                            progress = { (state.audioLevel * 3f).coerceIn(0.05f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.semanticSuccess,
                            trackColor = palette.surfaceTrack,
                        )
                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBPrimaryButton(
                                    text = stringResource(R.string.asr_calibration_action_finish),
                                    onClick = controller::finishAndAnalyze,
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.asr_calibration_action_cancel),
                                    onClick = controller::cancel,
                                    modifier = mod,
                                )
                            },
                        )
                    }

                    AsrCalibrationPhase.ANALYZING -> {
                        Text(
                            text = stringResource(R.string.asr_calibration_analyzing_status),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.accentIris,
                        )
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = palette.accentIris,
                            trackColor = palette.surfaceTrack,
                        )
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.asr_calibration_action_cancel),
                            onClick = controller::cancel,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    AsrCalibrationPhase.REVIEW -> Unit
                }
            }
        }
    }
}
