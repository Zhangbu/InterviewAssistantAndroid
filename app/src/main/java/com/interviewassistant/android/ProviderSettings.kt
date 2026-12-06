package com.interviewassistant.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.net.URI
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ProviderSettingsDialog(interview: InterviewViewModel, dismiss: () -> Unit) {
    var credentials by remember { mutableStateOf(interview.credentials()) }
    var showPicker by remember { mutableStateOf(false) }
    var editingProfileId by remember { mutableStateOf<String?>(null) }
    var addCustom by remember { mutableStateOf(false) }
    var editSpeech by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelStore = remember(context) { OfflineAsrModelStore(context.applicationContext) }
    DisposableEffect(modelStore) {
        onDispose { modelStore.cancelImport() }
    }
    var modelState by remember { mutableStateOf(modelStore.state) }
    val importModel = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            error = ""
            runCatching {
                withContext(Dispatchers.IO) { modelStore.import(uris) { modelState = it } }
            }.onFailure { error = it.message ?: "模型导入失败" }
        }
    }
    val session by interview.state.collectAsState()
    var remoteEnabled by remember { mutableStateOf(session.remoteQuestionEnabled) }
    var remoteBaseUrl by remember { mutableStateOf(session.remoteQuestionBaseUrl) }
    val activeProfile = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }
    val activeName = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) "DeepSeek" else activeProfile?.name ?: "选择模型"
    val activeModel = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.model else activeProfile?.selectedModel.orEmpty()
    val activeConfigured = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.deepSeekKey.isNotBlank()
        else activeProfile?.apiKey?.isNotBlank() == true

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("服务设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("回答、简历摘要和项目摘要会将所需资料发送给当前文本服务商。打开模型列表和编辑设置不会请求服务商。")
                SettingsGroup("文本 AI") {
                    Text("模型", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Card(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(activeModel.ifBlank { "点击选择模型" }, style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text("$activeName · ${if (activeConfigured) "已配置" else "需要配置密钥"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (activeConfigured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("›", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    OutlinedButton(onClick = {
                        editingProfileId = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) DEEPSEEK_PROVIDER_ID
                            else credentials.activeCustomProviderId
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (activeConfigured) "配置 / 编辑当前服务商" else "配置当前模型的密钥和参数")
                    }
                }

                SettingsGroup("语音转写") {
                    Text("转写服务与文本回答分别配置", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(DEEPSEEK_ASR_ID to "DeepSeek ASR", DOUBAO_ASR_ID to "豆包语音", LOCAL_ASR_ID to "本地离线").forEach { entry ->
                            FilterChip(selected = credentials.speechProviderId == entry.first,
                                onClick = { credentials = credentials.copy(speechProviderId = entry.first) },
                                label = { Text(entry.second) })
                        }
                    }
                    if (credentials.speechProviderId == LOCAL_ASR_ID) {
                        Text("模型只在本机运行；切换到本地模式后，采集音频不会发送到云端转写服务。首次使用请导入官方 SenseVoice int8 模型。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        listOf("auto" to "自动", "zh" to "中文", "en" to "英语", "ja" to "日语", "ko" to "韩语", "yue" to "粤语")
                            .chunked(3).forEach { row ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    row.forEach { (code, label) ->
                                        FilterChip(selected = credentials.offlineAsrLanguage == code,
                                            onClick = { credentials = credentials.copy(offlineAsrLanguage = code) }, label = { Text(label) })
                                    }
                                }
                            }
                        Text(modelState.message, style = MaterialTheme.typography.bodySmall)
                        Text("SenseVoiceSmall int8 · 模型约 228 MiB · 至少 245 MiB 可用空间（更换模型时另计现有模型占用）",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (modelState.importing) {
                            val progress = if (modelState.totalBytes > 0) modelState.copiedBytes.toFloat() / modelState.totalBytes else 0f
                            androidx.compose.material3.LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = modelStore::cancelImport, modifier = Modifier.fillMaxWidth()) { Text("取消导入") }
                        } else {
                            OutlinedButton(onClick = { importModel.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (modelState.installed) "更换离线模型" else "导入离线模型文件")
                            }
                            Text("在文件选择器中同时选择 model.int8.onnx、tokens.txt 和 LICENSE。", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val speechError = asrConfigurationError(credentials)
                    if (credentials.speechProviderId != LOCAL_ASR_ID) {
                        OutlinedButton(onClick = { editSpeech = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (speechError == null) "编辑转写凭证 · 已配置" else "配置转写凭证")
                        }
                    }
                }

                SettingsGroup("已保存的服务商") {
                    val customProfiles = credentials.providers.filter { it.id !in PROVIDER_PRESETS.map { preset -> preset.id } }
                    if (customProfiles.isEmpty()) Text("可添加自己的 OpenAI 兼容服务商。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    customProfiles.forEach { profile ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Text("${profile.selectedModel} · ${if (profile.apiKey.isBlank()) "未配置" else "已配置"}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { editingProfileId = profile.id }) { Text("编辑") }
                            TextButton(onClick = {
                                credentials = removeProvider(credentials, profile.id)
                            }) { Text("删除") }
                        }
                    }
                    OutlinedButton(onClick = { addCustom = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("添加自定义 OpenAI 兼容服务商")
                    }
                }

                SettingsGroup("远程面试题库") {
                    OutlinedTextField(value = remoteBaseUrl, onValueChange = { remoteBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("题库地址") }, placeholder = { Text("http:// 或 https://") })
                    if (remoteBaseUrl.trim().startsWith("http://", ignoreCase = true)) {
                        Text("HTTP 不加密传输当前问题；在可信网络中使用 HTTP，或优先选择 HTTPS。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("仅发送当前问题，不发送简历或项目资料", style = MaterialTheme.typography.bodySmall)
                            Text(if (RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) "地址有效"
                                else "请填写有效的 HTTP 或 HTTPS 题库地址", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        androidx.compose.material3.Switch(checked = remoteEnabled,
                            enabled = remoteEnabled || RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl),
                            onCheckedChange = { remoteEnabled = it })
                    }
                    OutlinedButton(onClick = {
                        if (interview.setRemoteQuestionBaseUrl(remoteBaseUrl)) {
                            interview.setRemoteQuestionEnabled(remoteEnabled)
                            interview.checkRemoteQuestionConnection()
                        }
                    }, modifier = Modifier.fillMaxWidth(),
                        enabled = remoteEnabled && RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) {
                        Text("检查题库连接")
                    }
                    if (session.remoteHealthStatus.isNotBlank()) Text(session.remoteHealthStatus)
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !session.generating && session.resumeAiId == null,
                onClick = {
                    if (remoteBaseUrl.isNotBlank() && !RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) {
                        error = "请填写有效的 HTTP 或 HTTPS 题库地址。"
                    } else if (interview.saveCredentials(credentials) && interview.setRemoteQuestionBaseUrl(remoteBaseUrl)) {
                        interview.setRemoteQuestionEnabled(remoteEnabled && remoteBaseUrl.isNotBlank())
                        if (remoteEnabled) interview.checkRemoteQuestionConnection()
                        dismiss()
                    } else error = "保存失败：请检查地址、模型 ID 和正在运行的生成任务。"
                }) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )

    if (showPicker) ProviderModelPicker(credentials, onDismiss = { showPicker = false },
        onEdit = { editingProfileId = it }, onAdd = { addCustom = true }, onRefresh = { credentials = it },
        onSelect = { providerId, model ->
            credentials = selectTextModel(credentials, providerId, model)
            showPicker = false
        })
    if (editSpeech) SpeechProfileEditorDialog(credentials, { editSpeech = false }) {
        credentials = it
        editSpeech = false
    }
    if (addCustom) {
        val id = remember { UUID.randomUUID().toString() }
        ProviderProfileEditorDialog(ProviderProfile(id, "自定义服务商", "https://api.example.com/v1", "",
            listOf("model-name"), "model-name"), onDismiss = { addCustom = false }, onSave = { profile ->
                credentials = putProvider(credentials, profile).copy(activeProviderId = CUSTOM_PROVIDER_ID,
                    activeCustomProviderId = profile.id)
                addCustom = false
            })
    }
    editingProfileId?.let { profileId ->
        if (profileId == DEEPSEEK_PROVIDER_ID) {
            DeepSeekProfileEditorDialog(credentials, { editingProfileId = null }, { updated ->
                credentials = updated
                editingProfileId = null
            })
        } else {
            editableProvider(credentials, profileId)?.let { profile ->
                ProviderProfileEditorDialog(profile, onDismiss = { editingProfileId = null }, onSave = { updated ->
                    credentials = putProvider(credentials, updated)
                    editingProfileId = null
                })
            }
        }
    }
}

@Composable
private fun ProviderModelPicker(
    credentials: Credentials,
    onDismiss: () -> Unit,
    onEdit: (String) -> Unit,
    onAdd: () -> Unit,
    onRefresh: (Credentials) -> Unit,
    onSelect: (String, String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val options = remember(query, credentials) { searchProviderModels(query, credentials) }
    var statusProvider by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf("") }
    var refresh by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    fun cancelRefresh() {
        refresh?.cancel()
        refresh = null
    }
    fun refreshGroup(id: String, profile: ProviderProfile?) {
        if (refresh != null) return
        statusProvider = id
        status = "正在刷新模型目录…"
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val updated = withContext(Dispatchers.IO) {
                    if (profile == null) refreshDeepSeekModels(credentials)
                    else putProvider(credentials, refreshProviderModels(profile))
                }
                coroutineContext.ensureActive()
                onRefresh(updated)
                status = "目录已更新。保存服务设置后可离线搜索。"
            } catch (failure: ModelDirectoryException) {
                status = "${failure.message} 保留原列表与所选模型。"
            } finally {
                refresh = null
            }
        }
        refresh = job
        job.start()
    }
    val close = { cancelRefresh(); onDismiss() }
    AlertDialog(onDismissRequest = close, title = { Text("选择模型") },
        confirmButton = { TextButton(onClick = close) { Text("关闭") } }, text = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("搜索服务商或模型") })
            Text("刷新只读取目录，不调用推理。目录可见性不保证聊天权限。",
                style = MaterialTheme.typography.bodySmall)
            if (refresh != null) TextButton(onClick = {
                refresh?.cancel()
                status = "已取消刷新，保留原列表与所选模型。"
            }) { Text("取消刷新") }
            if (options.isEmpty()) {
                Text("没有匹配的模型。可添加自定义 OpenAI 兼容服务商。", Modifier.padding(vertical = 32.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                    options.groupBy { it.providerId }.forEach { (providerId, group) ->
                        item(key = "heading-$providerId") {
                            val profile = editableProvider(credentials, providerId)
                            val configured = group.first().configured
                            val supportsDirectory = profile == null || modelDiscoveryProtocol(profile) != null
                            Text(group.first().providerName, Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onEdit(providerId) }, enabled = refresh == null) { Text("设置 / 手动 ID") }
                                if (supportsDirectory) TextButton(onClick = { refreshGroup(providerId, profile) },
                                    enabled = configured && refresh == null) { Text("刷新目录") }
                            }
                            if (!supportsDirectory) Text("此服务使用手动模型 ID 或接入点 ID。", style = MaterialTheme.typography.bodySmall)
                            if (statusProvider == providerId) Text(status, style = MaterialTheme.typography.bodySmall)
                        }
                        items(group, key = { "${it.providerId}:${it.model}" }) { option ->
                            val selected = if (option.providerId == DEEPSEEK_PROVIDER_ID) {
                                credentials.activeProviderId == DEEPSEEK_PROVIDER_ID && credentials.model == option.model
                            } else credentials.activeProviderId == CUSTOM_PROVIDER_ID &&
                                credentials.activeCustomProviderId == option.providerId &&
                                credentials.providers.firstOrNull { it.id == option.providerId }?.selectedModel == option.model
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = refresh == null) {
                                onSelect(option.providerId, option.model)
                            }.padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (selected) "✓" else "", Modifier.padding(end = 12.dp), color = MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)) {
                                    Text(option.model, style = MaterialTheme.typography.bodyLarge)
                                    val source = when {
                                        option.directory -> "目录缓存"
                                        option.preset -> "内置选项"
                                        else -> "手动 / 已保存"
                                    }
                                    Text(if (option.configured) source else "$source · 需要配置密钥",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            TextButton(onClick = onAdd, enabled = refresh == null) { Text("添加自定义服务商") }
            Spacer(Modifier.padding(bottom = 8.dp))
        }
    })
}

@Composable
private fun ProviderProfileEditorDialog(profile: ProviderProfile, onDismiss: () -> Unit, onSave: (ProviderProfile) -> Unit) {
    var draft by remember(profile.id) { mutableStateOf(profile) }
    val preset = PROVIDER_PRESETS.firstOrNull { it.id == profile.id }
    var advanced by remember { mutableStateOf(preset == null || profile.baseUrl.contains(QWEN_WORKSPACE_PLACEHOLDER)) }
    var modelsText by remember(profile.id) { mutableStateOf(profile.manualModels.joinToString("\n")) }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置 ${profile.name}") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("密钥保存在本机加密存储。当前模型：${draft.selectedModel}", style = MaterialTheme.typography.bodySmall)
                SettingsField("API Key", draft.apiKey, secret = true) { draft = draft.copy(apiKey = it) }
                if (draft.protocol == ProviderProtocol.ANTHROPIC_MESSAGES) {
                    Text("Claude 使用 Anthropic Messages API。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (draft.protocol == ProviderProtocol.GEMINI_GENERATE_CONTENT) {
                    Text("Gemini 使用 Google 原生 generateContent 图片协议。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().clickable { draft = draft.copy(supportsImages = !draft.supportsImages) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.supportsImages,
                        onCheckedChange = { draft = draft.copy(supportsImages = it) })
                    Column {
                        Text("所选模型支持图片输入")
                        Text("仅在确认模型和服务协议支持视觉时开启", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级设置" else "高级设置 · Base URL 与模型 ID") }
                if (advanced) {
                    if (preset == null) SettingsField("服务商名称", draft.name) { draft = draft.copy(name = it) }
                    SettingsField("HTTPS Base URL", draft.baseUrl) {
                        if (providerOrigin(draft.baseUrl) != providerOrigin(it) && draft.apiKey.isNotEmpty()) {
                            draft = draft.copy(baseUrl = it, apiKey = "")
                            error = "服务域名或端口已更改，请重新输入该服务的文本 API Key。"
                        } else draft = draft.copy(baseUrl = it)
                    }
                    SettingsField("当前模型 ID", draft.selectedModel) {
                        draft = draft.copy(selectedModel = it,
                            supportsImages = draft.supportsImages && it == draft.selectedModel)
                    }
                    SettingsField("手动模型 ID · 每行一个", modelsText, multiline = true) { modelsText = it }
                    preset?.modelHint?.takeIf(String::isNotBlank)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = {
            val selected = draft.selectedModel.trim()
            val manualModels = (modelsText.lineSequence().map(String::trim).filter(String::isNotBlank).toList() +
                listOfNotNull(selected.takeIf { it != profile.selectedModel })).distinct()
            val updated = draft.copy(name = draft.name.trim(), baseUrl = draft.baseUrl.trim(), selectedModel = selected,
                manualModels = manualModels)
            val validUrl = runCatching {
                when (updated.protocol) {
                    ProviderProtocol.ANTHROPIC_MESSAGES -> normalizeAnthropicMessagesUrl(updated.baseUrl)
                    ProviderProtocol.GEMINI_GENERATE_CONTENT -> normalizeGeminiGenerateContentUrl(
                        updated.baseUrl, updated.selectedModel, streaming = true)
                    ProviderProtocol.OPENAI_COMPATIBLE -> normalizeChatCompletionsUrl(updated.baseUrl)
                    ProviderProtocol.UNKNOWN -> throw IllegalArgumentException("服务协议未知")
                }
            }.isSuccess
            if (!validUrl || updated.baseUrl.contains(QWEN_WORKSPACE_PLACEHOLDER, true) ||
                providerOrigin(updated.baseUrl)?.first == "api.example.com") {
                error = "请填写服务商控制台显示的有效 HTTPS Base URL。"
            } else if (updated.name.isBlank() || updated.apiKey.isBlank() || updated.selectedModel.isBlank()) {
                error = "请填写名称、API Key、模型 ID 和有效的 HTTPS Base URL。"
            } else if ((manualModels - profile.manualModels.toSet()).any { !isDirectoryModelId(it) } ||
                (selected != profile.selectedModel && !isDirectoryModelId(selected))) {
                error = "模型 ID 过长或含不可用字符。"
            } else onSave(updated.copy(models = availableProviderModels(updated)))
        }) { Text("保存此服务商") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun providerOrigin(url: String): Pair<String, Int>? = runCatching { URI(url.trim()) }.getOrNull()
    ?.takeIf { it.scheme.equals("https", true) }
    ?.let { uri -> uri.host?.lowercase()?.let { it to if (uri.port < 0) 443 else uri.port } }

@Composable
private fun DeepSeekProfileEditorDialog(credentials: Credentials, onDismiss: () -> Unit, onSave: (Credentials) -> Unit) {
    var key by remember { mutableStateOf(credentials.deepSeekKey) }
    var model by remember { mutableStateOf(credentials.model) }
    var supportsImages by remember { mutableStateOf(
        credentials.deepSeekSupportsImages && supportsDeepSeekVision(credentials.model),
    ) }
    var error by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("配置 DeepSeek") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsField("API Key", key, secret = true) { key = it }
            SettingsField("模型 ID", model) {
                if (it.trim() != model.trim()) supportsImages = false
                model = it
            }
            Row(Modifier.fillMaxWidth().clickable(enabled = supportsDeepSeekVision(model)) {
                supportsImages = !supportsImages
            }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = supportsImages, enabled = supportsDeepSeekVision(model),
                    onCheckedChange = { supportsImages = it })
                Column {
                    Text("所选模型支持图片输入")
                    Text(if (supportsDeepSeekVision(model)) "deepseek-flash（及官方仍接受的旧别名）支持 Chat Completions 图片输入；仅确认后用于识图"
                        else "此 DeepSeek 模型未列为支持图片输入，不能启用视觉请求",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(onClick = {
            if (key.isBlank() || model.isBlank()) error = "请填写 API Key 和模型 ID。"
            else if (model.trim() != credentials.model && !isDirectoryModelId(model.trim())) error = "模型 ID 过长或含不可用字符。"
            else onSave(credentials.copy(deepSeekKey = key.trim(), model = model.trim(),
                deepSeekSupportsImages = supportsImages && supportsDeepSeekVision(model)))
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun SpeechProfileEditorDialog(credentials: Credentials, onDismiss: () -> Unit, onSave: (Credentials) -> Unit) {
    var draft by remember { mutableStateOf(credentials) }
    val doubao = draft.speechProviderId == DOUBAO_ASR_ID
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (doubao) "配置豆包语音" else "配置 DeepSeek 转写") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (doubao) {
                SettingsField("App ID", draft.doubaoAppId) { draft = draft.copy(doubaoAppId = it) }
                SettingsField("Access Token", draft.doubaoToken, secret = true) { draft = draft.copy(doubaoToken = it) }
                SettingsField("Resource ID", draft.doubaoResource) { draft = draft.copy(doubaoResource = it) }
            } else {
                SettingsField("DeepSeek ASR Key", draft.deepSeekAsrKey, secret = true) { draft = draft.copy(deepSeekAsrKey = it) }
            }
        } },
        confirmButton = { TextButton(onClick = { onSave(draft) }) { Text("保存转写凭证") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) { content() }
        }
    }
}

@Composable
private fun SettingsField(label: String, value: String, secret: Boolean = false, multiline: Boolean = false,
                          update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = !multiline, minLines = if (multiline) 3 else 1,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None)
}
