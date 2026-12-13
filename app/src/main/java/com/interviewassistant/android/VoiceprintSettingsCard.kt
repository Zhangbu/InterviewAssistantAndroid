package com.interviewassistant.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun VoiceprintSettingsCard(
    controller: VoiceprintController,
    meetingCaptureActive: () -> Boolean,
) {
    val palette = schemeBColors()
    val context = LocalContext.current
    val state by controller.state.collectAsState()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        controller.startMicrophoneEnrollment(context, meetingCaptureActive)
    }

    fun requestEnroll() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.startMicrophoneEnrollment(context, meetingCaptureActive)
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    SchemeBCard(
        title = stringResource(R.string.voiceprint_card_title),
        subtitle = stringResource(R.string.voiceprint_card_subtitle),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = palette.accentIrisSoft,
            border = BorderStroke(1.dp, palette.accentIrisBorder),
        ) {
            Text(
                text = stringResource(R.string.voiceprint_privacy_banner),
                style = MaterialTheme.typography.bodySmall,
                color = palette.accentIris,
                modifier = Modifier.padding(10.dp),
            )
        }

        when {
            state.pendingDelete || state.clearFailed -> SchemeBStatusPill(
                label = stringResource(R.string.voiceprint_status_pending_delete),
                tone = SchemeBStatusTone.DANGER,
            )
            state.enrolled -> SchemeBStatusPill(
                label = stringResource(R.string.voiceprint_status_enrolled, state.enrolledVoicedMillis / 1000f),
                tone = SchemeBStatusTone.SUCCESS,
            )
            state.awaitingRestartConfirmation -> SchemeBStatusPill(
                label = stringResource(
                    R.string.voiceprint_status_awaiting_confirmation,
                    state.storedProfileVoicedMillis / 1000f,
                ),
                tone = SchemeBStatusTone.WARNING,
            )
            else -> SchemeBStatusPill(
                label = stringResource(R.string.voiceprint_status_not_enrolled),
                tone = SchemeBStatusTone.MUTED_DASHED,
            )
        }

        if (state.pendingDelete || state.clearFailed) {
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
                    Text(
                        text = stringResource(
                            if (state.clearStatePersistFailed) {
                                R.string.voiceprint_notice_clear_and_state_failed
                            } else {
                                R.string.voiceprint_notice_clear_failed
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.semanticDangerInk,
                    )
                    SchemeBDangerButton(
                        text = stringResource(R.string.voiceprint_action_retry_clear),
                        onClick = { controller.clearVoiceprint() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (state.enrolling) {
            Text(
                text = stringResource(R.string.voiceprint_enroll_prompt),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkPrimary,
            )
            LinearProgressIndicator(
                progress = { state.enrollmentProgress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = palette.accentIris,
                trackColor = palette.surfaceTrack,
            )
            LinearProgressIndicator(
                progress = { (state.audioLevel * 3f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = palette.semanticSuccess,
                trackColor = palette.surfaceTrack,
            )
            SchemeBSecondaryButton(
                text = stringResource(R.string.voiceprint_action_cancel_enroll),
                onClick = controller::cancelEnrollment,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            if (state.enrolled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = stringResource(R.string.voiceprint_skip_self_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = stringResource(R.string.voiceprint_skip_self_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Switch(
                        checked = state.skipSelfSpeech,
                        onCheckedChange = controller::setSkipSelfSpeech,
                    )
                }

                SchemeBResponsiveTwoButtons(
                    first = { mod ->
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.voiceprint_action_reenroll),
                            onClick = ::requestEnroll,
                            irisTint = true,
                            modifier = mod,
                        )
                    },
                    second = { mod ->
                        SchemeBDangerButton(
                            text = stringResource(R.string.voiceprint_action_clear),
                            onClick = { controller.clearVoiceprint() },
                            modifier = mod,
                        )
                    },
                )
            } else if (state.awaitingRestartConfirmation) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = palette.semanticWarningBg,
                    border = BorderStroke(1.dp, palette.semanticWarningBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.voiceprint_restart_confirm_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticWarning,
                        )
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.voiceprint_action_confirm_stored),
                            onClick = { controller.confirmStoredVoiceprintForSession() },
                            irisTint = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.voiceprint_action_reenroll),
                                    onClick = ::requestEnroll,
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBDangerButton(
                                    text = stringResource(R.string.voiceprint_action_clear),
                                    onClick = { controller.clearVoiceprint() },
                                    modifier = mod,
                                )
                            },
                        )
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.voiceprint_enroll_prompt),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBSecondaryButton(
                    text = stringResource(R.string.voiceprint_action_enroll),
                    onClick = ::requestEnroll,
                    irisTint = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        val localizedNotice = when (state.noticeKind) {
            VoiceprintNoticeKind.NONE -> null
            VoiceprintNoticeKind.ENROLLING_PROMPT -> stringResource(R.string.voiceprint_notice_enrolling) to false
            VoiceprintNoticeKind.ENROLLED_SUCCESS -> stringResource(R.string.voiceprint_notice_enrolled) to false
            VoiceprintNoticeKind.SESSION_CONFIRMED -> stringResource(R.string.voiceprint_notice_session_confirmed) to false
            VoiceprintNoticeKind.CLEARED_SUCCESS -> stringResource(R.string.voiceprint_notice_cleared) to false
            VoiceprintNoticeKind.CANCELLED -> stringResource(R.string.voiceprint_notice_cancelled) to false
            VoiceprintNoticeKind.CLEAR_FAILED_RETRYABLE -> null // Shown in dedicated retry card above
            VoiceprintNoticeKind.CLEAR_AND_STATE_SAVE_FAILED_RETRYABLE -> null // Shown in dedicated retry card above
            VoiceprintNoticeKind.ENROLL_BLOCKED_CAPTURE_ACTIVE -> stringResource(R.string.voiceprint_notice_capture_active) to true
            VoiceprintNoticeKind.ENROLL_PERMISSION_DENIED -> stringResource(R.string.voiceprint_notice_permission_denied) to true
            VoiceprintNoticeKind.ENROLL_INSUFFICIENT_SPEECH -> stringResource(R.string.voiceprint_notice_insufficient_speech) to true
            VoiceprintNoticeKind.ENROLL_SAVE_FAILED -> stringResource(R.string.voiceprint_notice_save_failed) to true
            VoiceprintNoticeKind.ENROLL_RECORD_FAILED -> stringResource(R.string.voiceprint_notice_record_failed) to true
        }
        localizedNotice?.let { (text, isError) ->
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) palette.semanticDangerInk else palette.semanticSuccess,
            )
        }
    }
}
