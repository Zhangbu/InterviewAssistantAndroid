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
        title = { Text("App 更新") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("当前版本 ${state.installedVersion}")
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(state.includeTests, enabled = idle, role = Role.Switch, onValueChange = vm::setIncludeTests)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("包含测试版")
                            Text(if (state.includeTests) "正式版和预发布" else "仅正式版", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(state.includeTests, onCheckedChange = null, enabled = idle)
                    }
                }
                OutlinedButton(onClick = { vm.check(manual = true) }, modifier = action,
                    enabled = idle && state.readyVersion == null) { Text("检查更新") }
                when (state.phase) {
                    UpdatePhase.CHECKING -> Text("正在检查 GitHub Releases…")
                    UpdatePhase.DOWNLOADING -> {
                        LinearProgressIndicator(progress = { state.downloaded.toFloat() / state.total.coerceAtLeast(1) },
                            modifier = Modifier.fillMaxWidth())
                        Text("已下载 ${size(state.downloaded)} / ${size(state.total)}")
                        OutlinedButton(onClick = vm::cancelDownload, modifier = action) { Text("取消下载") }
                    }
                    UpdatePhase.VERIFYING -> Text("正在校验 APK…")
                    UpdatePhase.INSTALLER -> Text("等待 Android 系统安装确认")
                    UpdatePhase.IDLE -> Unit
                }
                if (state.phase == UpdatePhase.CHECKING || state.phase == UpdatePhase.VERIFYING) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (state.notice.isNotBlank()) Text(state.notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (state.error.isNotBlank()) Text(state.error, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error)
                if (offer != null) {
                    val release = offer.release
                    val channel = if (release.prerelease) "测试版" else "正式版"
                    Text("${release.version} · $channel", style = MaterialTheme.typography.titleMedium)
                    if (offer.versionCode == null && state.readyVersion == null) {
                        Text("发布缺少可确认的版本代码，能否升级以校验后的 APK 为准。")
                    }
                    if (release.notes.isNotBlank()) Text(release.notes, style = MaterialTheme.typography.bodySmall)
                    if (offer.packages.isEmpty()) Text("此发布没有可校验的 APK 附件，可打开 GitHub 发布页查看。")
                    if (state.readyVersion == null) {
                        offer.packages.forEach { asset ->
                            val label = if (asset.name == release.fullName) "离线完整包（含模型）" else "标准包"
                            OutlinedButton(onClick = { confirm = asset }, modifier = action, enabled = idle) {
                                Text("下载$label · ${size(asset.bytes)}")
                            }
                        }
                        if (offer.packages.isNotEmpty()) Text("已安装离线模型时可选标准包。", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("APK 已校验 · 版本代码 ${state.readyVersion}。安装由 Android 系统确认。")
                        Button(onClick = install, modifier = action, enabled = idle) { Text("安装更新") }
                    }
                    TextButton(onClick = { openPage(release.page) }, modifier = action) { Text("查看 GitHub 发布页") }
                    if (idle) {
                        TextButton(onClick = { vm.defer(skip = false); dismiss() }, modifier = action) { Text("稍后") }
                        TextButton(onClick = { vm.defer(skip = true); dismiss() }, modifier = action) { Text("跳过此版本") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("关闭") } },
    )
    confirm?.let { asset ->
        val metered = vm.isMetered()
        val title = if (metered) "通过计费网络下载？" else "下载更新？"
        val label = if (asset.name == offer?.release?.fullName) "离线完整包" else "标准包"
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text("$label · ${size(asset.bytes)}${if (metered) "。此下载可能产生流量费用。" else ""}") },
            confirmButton = { TextButton(onClick = { confirm = null; vm.download(asset, meteredApproved = metered) }) { Text("确认下载") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}
