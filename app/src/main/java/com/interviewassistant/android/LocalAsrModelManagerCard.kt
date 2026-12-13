package com.interviewassistant.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun LocalAsrModelManagerSection(
    store: OfflineAsrModelStore,
) {
    val palette = schemeBColors()
    val state by store.state.collectAsState()
    val fp32Picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            store.importFp32(uri)
        }
    }

    HorizontalDivider(color = palette.borderHairline)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.asr_model_mgr_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = palette.inkPrimary,
        )
        Text(
            text = stringResource(R.string.asr_model_mgr_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )

        // Variant 1: Default SenseVoice INT8
        val int8Selected = state.activeVariant == LocalAsrModelVariant.SENSEVOICE_INT8
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = if (int8Selected) palette.accentIrisSoft else palette.surfaceSubtle,
            border = BorderStroke(1.dp, if (int8Selected) palette.accentIrisBorder else palette.borderHairline),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .selectable(
                        selected = int8Selected,
                        enabled = state.installed && !state.importing,
                        role = Role.RadioButton,
                        onClick = { store.selectModelVariant(LocalAsrModelVariant.SENSEVOICE_INT8) },
                    )
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(selected = int8Selected, enabled = state.installed && !state.importing, onClick = null)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.asr_model_variant_int8_title),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.inkPrimary,
                    )
                    Text(
                        text = stringResource(
                            if (state.installed) R.string.asr_model_variant_int8_ready
                            else R.string.asr_model_variant_int8_missing,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.installed) palette.semanticSuccess else palette.inkSecondary,
                    )
                }
            }
        }

        // Variant 2: High-Precision SenseVoice FP32 (SAF import only, reuses verified tokens.txt)
        val fp32Selected = state.activeVariant == LocalAsrModelVariant.SENSEVOICE_FP32
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = if (fp32Selected) palette.accentIrisSoft else palette.surfaceSubtle,
            border = BorderStroke(1.dp, if (fp32Selected) palette.accentIrisBorder else palette.borderHairline),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = fp32Selected,
                            enabled = state.fp32Installed && !state.importing,
                            role = Role.RadioButton,
                            onClick = { store.selectModelVariant(LocalAsrModelVariant.SENSEVOICE_FP32) },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RadioButton(selected = fp32Selected, enabled = state.fp32Installed && !state.importing, onClick = null)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.asr_model_variant_fp32_title),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.inkPrimary,
                        )
                        Text(
                            text = stringResource(
                                if (state.fp32Installed) R.string.asr_model_variant_fp32_ready
                                else R.string.asr_model_variant_fp32_missing,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.fp32Installed) palette.semanticSuccess else palette.inkSecondary,
                        )
                    }
                }

                Text(
                    text = stringResource(
                        R.string.asr_model_variant_fp32_verification_note,
                        state.fp32Source.ifBlank { "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/model.onnx" },
                        (state.fp32Bytes + 1_048_575) / 1_048_576,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )

                if (!state.importing) {
                    if (state.fp32Installed) {
                        SchemeBResponsiveTwoButtons(
                            first = { mod ->
                                SchemeBSecondaryButton(
                                    text = stringResource(R.string.asr_model_action_replace_fp32),
                                    enabled = state.installed,
                                    irisTint = true,
                                    onClick = { fp32Picker.launch(arrayOf("*/*")) },
                                    modifier = mod,
                                )
                            },
                            second = { mod ->
                                SchemeBDangerButton(
                                    text = stringResource(R.string.asr_model_action_remove_fp32),
                                    onClick = store::removeFp32Model,
                                    modifier = mod,
                                )
                            },
                        )
                    } else {
                        SchemeBSecondaryButton(
                            text = stringResource(R.string.asr_model_action_import_fp32),
                            enabled = state.installed,
                            irisTint = true,
                            onClick = { fp32Picker.launch(arrayOf("*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}
