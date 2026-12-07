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
        title = { Text("首次设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SetupStatus("会议收音准备", when {
                    captureBusy -> "操作中"
                    captureReady -> "已就绪"
                    captureNeedsAttention -> "需要处理"
                    else -> "未完成"
                })
                captureControls()
                SetupStatus("离线转写准备", when {
                    model.importing -> "操作中"
                    model.installed -> "已就绪"
                    model.message == "尚未安装离线模型" -> "未完成"
                    else -> "需要处理"
                })
                OfflineModelControls(store, localSelected, selectLocal)
                SetupStatus("检查完成", if (ready) "已就绪" else "未完成")
                if (ready) Text("可以返回准备页。开始辅助前，请按需选择回答服务并填写本场资料。")
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(if (ready) "完成" else "稍后设置") } },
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
        title = { Text("允许按流量下载？") },
        text = { Text("模型需要下载 ${formatModelBytes(store.downloadBytes)}。运营商可能收取流量费。") },
        confirmButton = { TextButton(onClick = {
            confirmMetered = false
            store.download(allowMetered = true, enabled = selectLocal)
        }) { Text("确认下载") } },
        dismissButton = { TextButton(onClick = { confirmMetered = false }) { Text("取消") } },
    )
    if (showLicense) {
        val agreement = remember(context) { context.assets.open("SenseVoice-MODEL-LICENSE.txt").bufferedReader().use { it.readText() } }
        AlertDialog(onDismissRequest = { showLicense = false }, title = { Text("FunASR 模型开源协议") },
            text = { Text(agreement, modifier = Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { showLicense = false }) { Text("关闭") } })
    }

    if (!state.installed || allowReplace || state.importing) Text(state.message, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    if (state.importing) {
        LinearProgressIndicator(progress = { (state.copiedBytes.toDouble() / state.totalBytes).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Text("${state.copiedBytes} / ${state.totalBytes} 字节", style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = store::cancelImport, modifier = Modifier.fillMaxWidth()) { Text("取消模型安装") }
        return
    }
    if (state.installed && !localSelected) {
        OutlinedButton(onClick = selectLocal, modifier = Modifier.fillMaxWidth()) { Text("启用本地离线转写") }
    }
    if (!state.installed) {
        Text("转写引擎已随应用安装。SenseVoiceSmall int8（2024-07-17）用于本机转写，无需账号或 API Key。文本回答使用另行选择的服务。")
        if (store.bundled) {
            OutlinedButton(onClick = store::installBundled, modifier = Modifier.fillMaxWidth()) {
                Text("从安装包校验并安装模型")
            }
        } else {
            Text("下载 ${formatModelBytes(store.downloadBytes)}，需要 ${formatModelBytes(store.requiredDownloadBytes)} 可用空间。当前可用 ${formatModelBytes(store.availableBytes())}。失败或取消后需重新下载。")
            Button(onClick = {
                networkMessage = ""
                when (store.network()) {
                    ModelNetwork.OFFLINE -> networkMessage = "没有可用网络。可连接网络后重试，或手动导入。"
                    ModelNetwork.METERED -> confirmMetered = true
                    ModelNetwork.UNMETERED -> store.download(allowMetered = false, enabled = selectLocal)
                }
            }, modifier = Modifier.fillMaxWidth()) { Text("一键下载并启用离线转写") }
        }
        if (networkMessage.isNotBlank()) Text(networkMessage, color = MaterialTheme.colorScheme.error)
        Text("模型来源：Tongyi Lab / Alibaba Group · sherpa-onnx 官方转换包。许可：FunASR 模型开源协议。",
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { showLicense = true }) { Text("查看模型许可") }
    }
    if (!state.installed || allowReplace) {
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.installed) "手动更换模型文件" else "手动导入模型文件")
        }
        Text("同时选择官方包内的 model.int8.onnx、tokens.txt 和 LICENSE。", style = MaterialTheme.typography.bodySmall)
    }
}

private fun formatModelBytes(bytes: Long): String = "${(bytes + 1_048_575) / 1_048_576} MiB"
