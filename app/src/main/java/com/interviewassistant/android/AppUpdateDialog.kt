package com.interviewassistant.android

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun AppUpdateDialog(
    vm: AppUpdateViewModel,
    state: AppUpdateState,
    openPage: (String) -> Unit,
    install: () -> Unit,
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val offer = state.offer
    val idle = state.phase == UpdatePhase.IDLE
    var confirm by remember(offer) { mutableStateOf<UpdateAsset?>(null) }
    val action = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.update_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.update_current_version, state.installedVersion))
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(state.includeTests, enabled = idle, role = Role.Switch, onValueChange = vm::setIncludeTests)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.update_include_prereleases))
                            Text(stringResource(if (state.includeTests) R.string.update_channel_all else R.string.update_channel_stable), style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(state.includeTests, onCheckedChange = null, enabled = idle)
                    }
                }
                OutlinedButton(onClick = { vm.check(manual = true) }, modifier = action,
                    enabled = idle && state.readyVersion == null) { Text(stringResource(R.string.action_check_updates)) }
                when (state.phase) {
                    UpdatePhase.CHECKING -> Text(stringResource(R.string.update_phase_checking))
                    UpdatePhase.DOWNLOADING -> {
                        LinearProgressIndicator(progress = { state.downloaded.toFloat() / state.total.coerceAtLeast(1) },
                            modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.update_downloaded_progress, size(state.downloaded), size(state.total)))
                        OutlinedButton(onClick = vm::cancelDownload, modifier = action) { Text(stringResource(R.string.action_cancel_download)) }
                    }
                    UpdatePhase.VERIFYING -> Text(stringResource(R.string.update_phase_verifying))
                    UpdatePhase.INSTALLER -> Text(stringResource(R.string.update_phase_installer))
                    UpdatePhase.IDLE -> Unit
                }
                if (state.phase == UpdatePhase.CHECKING || state.phase == UpdatePhase.VERIFYING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (state.notice.isNotBlank()) Text(runtimeMessage(state.notice), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (state.error.isNotBlank()) Text(runtimeMessage(state.error), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error)
                if (offer != null) {
                    val release = offer.release
                    val channel = stringResource(if (release.prerelease) R.string.update_channel_beta_label else R.string.update_channel_stable_label)
                    Text("${release.version} · $channel", style = MaterialTheme.typography.titleMedium)
                    if (offer.versionCode == null && state.readyVersion == null) {
                        Text(stringResource(R.string.update_missing_version_code))
                    }
                    if (release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodySmall)
                    if (offer.packages.isEmpty()) Text(stringResource(R.string.update_no_verifiable_apk))
                    if (state.readyVersion == null) {
                        offer.packages.forEach { asset ->
                            val label = stringResource(if (asset.name == release.fullName) R.string.update_package_full else R.string.update_package_standard)
                            OutlinedButton(onClick = { confirm = asset }, modifier = action, enabled = idle) {
                                Text(stringResource(R.string.action_download_package, label, size(asset.bytes)))
                            }
                        }
                        if (offer.packages.isNotEmpty()) Text(stringResource(R.string.update_standard_enough_hint), style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text(stringResource(R.string.update_apk_verified, state.readyVersion))
                        Button(onClick = install, modifier = action, enabled = idle) { Text(stringResource(R.string.action_install_update)) }
                    }
                    if (idle) {
                        TextButton(onClick = { vm.defer(skip = false); dismiss() }, modifier = action) { Text(stringResource(R.string.action_later)) }
                        TextButton(onClick = { vm.defer(skip = true); dismiss() }, modifier = action) { Text(stringResource(R.string.action_skip_version)) }
                    }
                }
                TextButton(onClick = { openPage(offer?.release?.page ?: UpdatePolicy.RELEASES_PAGE) }, modifier = action) {
                    Text(stringResource(R.string.action_open_github_release))
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.action_close)) } },
    )
    confirm?.let { asset ->
        val metered = vm.isMetered()
        val title = stringResource(if (metered) R.string.update_confirm_metered_title else R.string.update_confirm_download_title)
        val label = stringResource(if (asset.name == offer?.release?.fullName) R.string.update_package_full_short else R.string.update_package_standard)
        val suffix = if (metered) stringResource(R.string.update_confirm_metered_suffix) else ""
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text("$label · ${size(asset.bytes)}$suffix") },
            confirmButton = { TextButton(onClick = { confirm = null; vm.download(asset, meteredApproved = metered) }) { Text(stringResource(R.string.action_confirm_download)) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
