package com.interviewassistant.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember

@Composable
internal fun FirstRunSetupDialog(
    captureReady: Boolean, captureBusy: Boolean, captureNeedsAttention: Boolean,
    store: OfflineAsrModelStore, localSelected: Boolean, selectLocal: () -> Unit,
    captureControls: @Composable () -> Unit, close: () -> Unit,
) {
    val model by store.state.collectAsState()
    val ready = captureReady && model.installed
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.setup_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SetupStatus(stringResource(R.string.setup_step_capture), stringResource(when {
                    captureBusy -> R.string.setup_status_busy
                    captureReady -> R.string.setup_status_ready
                    captureNeedsAttention -> R.string.setup_status_attention
                    else -> R.string.setup_status_incomplete
                }))
                captureControls()
                SetupStatus(stringResource(R.string.setup_step_offline_asr), stringResource(when {
                    model.importing -> R.string.setup_status_busy
                    model.installed -> R.string.setup_status_ready
                    model.message == "尚未安装离线模型" -> R.string.setup_status_incomplete
                    else -> R.string.setup_status_attention
                }))
                OfflineModelControls(store, localSelected, selectLocal)
                SetupStatus(stringResource(R.string.setup_step_complete), stringResource(if (ready) R.string.setup_status_ready else R.string.setup_status_incomplete))
                if (ready) Text(stringResource(R.string.setup_ready_hint))
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(if (ready) R.string.action_done else R.string.action_setup_later)) } },
    )
}

@Composable
private fun SetupStatus(label: String, status: String) {
    Text("$label · $status", style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun OfflineModelControls(
    store: OfflineAsrModelStore, localSelected: Boolean, selectLocal: () -> Unit, allowReplace: Boolean = false,
) {
    val state by store.state.collectAsState()
    val context = LocalContext.current
    var confirmMetered by rememberSaveable { mutableStateOf(false) }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var networkMessage by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            networkMessage = ""
            store.import(uris)
        }
    }
    if (confirmMetered) AlertDialog(
        onDismissRequest = { confirmMetered = false },
        title = { Text(stringResource(R.string.model_metered_title)) },
        text = { Text(stringResource(R.string.model_metered_text, formatModelBytes(store.downloadBytes))) },
        confirmButton = { TextButton(onClick = {
            confirmMetered = false
            store.download(allowMetered = true, enabled = selectLocal)
        }) { Text(stringResource(R.string.action_confirm_download)) } },
        dismissButton = { TextButton(onClick = { confirmMetered = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
    if (showLicense) {
        val agreement = remember(context) { context.assets.open("SenseVoice-MODEL-LICENSE.txt").bufferedReader().use { it.readText() } }
        AlertDialog(onDismissRequest = { showLicense = false }, title = { Text(stringResource(R.string.model_license_title)) },
            text = { Text(agreement, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { showLicense = false }) { Text(stringResource(R.string.action_close)) } })
    }

    if (!state.installed || allowReplace || state.importing) Text(runtimeMessage(state.message), style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (state.importing) {
        LinearProgressIndicator(progress = { (state.copiedBytes.toDouble() / state.totalBytes).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Text(stringResource(R.string.model_bytes_progress, state.copiedBytes, state.totalBytes), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = store::cancelImport, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel_model_install)) }
        return
    }
    if (state.installed && !localSelected) {
        OutlinedButton(onClick = selectLocal, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_enable_offline_asr)) }
    }
    if (!state.installed) {
        Text(stringResource(R.string.model_engine_intro))
        if (store.bundled) {
            OutlinedButton(onClick = store::installBundled, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_install_bundled_model))
            }
        } else {
            Text(stringResource(R.string.model_download_space_info,
                formatModelBytes(store.downloadBytes), formatModelBytes(store.requiredDownloadBytes), formatModelBytes(store.availableBytes())))
            Button(onClick = {
                networkMessage = ""
                when (store.network()) {
                    ModelNetwork.OFFLINE -> networkMessage = context.getString(R.string.model_network_offline)
                    ModelNetwork.METERED -> confirmMetered = true
                    ModelNetwork.UNMETERED -> store.download(allowMetered = false, enabled = selectLocal)
                }
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_one_tap_download_model)) }
        }
        if (networkMessage.isNotBlank()) Text(networkMessage, color = MaterialTheme.colorScheme.error)
        Text(stringResource(R.string.model_source_license_note),
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { showLicense = true }) { Text(stringResource(R.string.action_view_model_license)) }
    }
    if (!state.installed || allowReplace) {
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (state.installed) R.string.action_replace_model_manual else R.string.action_import_model_manual))
        }
        Text(stringResource(R.string.model_manual_files_hint), style = MaterialTheme.typography.bodySmall)
    }
}

private fun formatModelBytes(bytes: Long): String = "${(bytes + 1_048_575) / 1_048_576} MiB"
