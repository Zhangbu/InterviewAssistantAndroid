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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun ProviderSettingsDialog(
    interview: InterviewViewModel,
    uiLanguage: AppLanguage = AppLanguage.SYSTEM,
    changeUiLanguage: (AppLanguage) -> Unit = {},
    openUpdates: () -> Unit,
    dismiss: () -> Unit,
) {
    var credentials by remember { mutableStateOf(interview.credentials()) }
    var showPicker by remember { mutableStateOf(false) }
    var editingProfileId by remember { mutableStateOf<String?>(null) }
    var addCustom by remember { mutableStateOf(false) }
    var editSpeech by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val context = LocalContext.current
    val modelStore = remember(context) { OfflineAsrModelStore.get(context) }
    val session by interview.state.collectAsState()
    var remoteEnabled by remember { mutableStateOf(session.remoteQuestionEnabled) }
    var remoteBaseUrl by remember { mutableStateOf(session.remoteQuestionBaseUrl) }
    val activeProfile = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }
    val activeName = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) "DeepSeek" else activeProfile?.name ?: stringResource(R.string.settings_pick_model)
    val activeModel = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.model else activeProfile?.selectedModel.orEmpty()
    val activeConfigured = if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.deepSeekKey.isNotBlank()
        else activeProfile?.apiKey?.isNotBlank() == true

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.settings_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                OutlinedButton(onClick = openUpdates, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.action_app_updates))
                }
                SettingsGroup(stringResource(R.string.ui_language_title)) {
                    Text(stringResource(R.string.ui_language_subtitle), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            AppLanguage.SYSTEM to stringResource(R.string.ui_language_system),
                            AppLanguage.ZH_CN to stringResource(R.string.ui_language_zh_cn),
                            AppLanguage.EN to stringResource(R.string.ui_language_en),
                        ).forEach { (option, label) ->
                            FilterChip(
                                selected = uiLanguage == option,
                                onClick = { changeUiLanguage(option) },
                                label = { Text(label) },
                            )
                        }
                    }
                }
                Text(stringResource(R.string.settings_privacy_note))
                SettingsGroup(stringResource(R.string.settings_group_text_ai)) {
                    Text(stringResource(R.string.settings_label_model), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Card(onClick = { showPicker = true }, modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(activeModel.ifBlank { stringResource(R.string.settings_tap_to_pick_model) }, style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold)
                                Text("$activeName · ${stringResource(if (activeConfigured) R.string.status_configured else R.string.status_key_required)}",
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
                        Text(stringResource(if (activeConfigured) R.string.action_edit_current_provider else R.string.action_configure_current_model))
                    }
                }

                SettingsGroup(stringResource(R.string.settings_group_asr)) {
                    Text(stringResource(R.string.settings_asr_separate_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            DEEPSEEK_ASR_ID to "DeepSeek ASR",
                            DOUBAO_ASR_ID to stringResource(R.string.asr_option_doubao),
                            QWEN_ASR_ID to stringResource(R.string.asr_option_qwen),
                            FUN_ASR_ID to stringResource(R.string.asr_option_fun),
                            TENCENT_ASR_ID to stringResource(R.string.asr_option_tencent),
                            LOCAL_ASR_ID to stringResource(R.string.asr_option_local),
                        ).forEach { entry ->
                            FilterChip(selected = credentials.speechProviderId == entry.first,
                                onClick = {
                                    credentials = if (entry.first == LOCAL_ASR_ID) {
                                        selectSpeechRoute(credentials, SpeechRouteMode.LOCAL_ONLY)
                                    } else {
                                        selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                            .copy(speechProviderId = entry.first)
                                    }
                                },
                                label = { Text(entry.second) })
                        }
                    }
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            SpeechRouteMode.LOCAL_ONLY to stringResource(R.string.speech_route_local),
                            SpeechRouteMode.ONLINE_ONLY to stringResource(R.string.speech_route_online),
                            SpeechRouteMode.SMART_HYBRID to stringResource(R.string.speech_route_smart),
                            SpeechRouteMode.DUAL_COMPARE to stringResource(R.string.speech_route_dual),
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = selectedSpeechRouteMode(credentials) == mode,
                                onClick = { credentials = selectSpeechRoute(credentials, mode) },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(stringResource(R.string.speech_route_privacy_note), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (selectedSpeechRouteMode(credentials) in setOf(SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE) &&
                        onlineAsrConfigurationError(credentials) != null) {
                        Text(stringResource(R.string.speech_route_missing_online), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    if (credentials.speechProviderId == LOCAL_ASR_ID) {
                        Text(stringResource(R.string.settings_local_asr_privacy),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "auto" to stringResource(R.string.asr_lang_auto),
                                "zh" to stringResource(R.string.asr_lang_zh),
                                "en" to stringResource(R.string.asr_lang_en),
                                "ja" to stringResource(R.string.asr_lang_ja),
                                "ko" to stringResource(R.string.asr_lang_ko),
                                "yue" to stringResource(R.string.asr_lang_yue),
                            ).forEach { (code, label) ->
                                FilterChip(selected = credentials.offlineAsrLanguage == code,
                                    onClick = { credentials = credentials.copy(offlineAsrLanguage = code) }, label = { Text(label) })
                            }
                        }
                        OfflineModelControls(modelStore, localSelected = true, selectLocal = {
                            if (!interview.selectLocalTranscription()) error = context.getString(R.string.error_resave_local_asr)
                        }, allowReplace = true)
                    }
                    val speechError = asrConfigurationError(credentials)
                    if (credentials.speechProviderId != LOCAL_ASR_ID) {
                        OutlinedButton(onClick = { editSpeech = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(if (speechError == null) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials))
                        }
                    }
                }

                SettingsGroup(stringResource(R.string.settings_group_saved_providers)) {
                    val customProfiles = credentials.providers.filter { it.id !in PROVIDER_PRESETS.map { preset -> preset.id } }
                    if (customProfiles.isEmpty()) Text(stringResource(R.string.settings_custom_provider_empty), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    customProfiles.forEach { profile ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                                Text("${profile.selectedModel} · ${stringResource(if (profile.apiKey.isBlank()) R.string.status_not_configured else R.string.status_configured)}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { editingProfileId = profile.id }) { Text(stringResource(R.string.action_edit)) }
                            TextButton(onClick = {
                                credentials = removeProvider(credentials, profile.id)
                            }) { Text(stringResource(R.string.action_delete)) }
                        }
                    }
                    OutlinedButton(onClick = { addCustom = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.action_add_custom_provider))
                    }
                }

                SettingsGroup(stringResource(R.string.settings_group_remote_library)) {
                    OutlinedTextField(value = remoteBaseUrl, onValueChange = { remoteBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.label_remote_library_url)) }, placeholder = { Text(stringResource(R.string.placeholder_http_or_https)) })
                    if (remoteBaseUrl.trim().startsWith("http://", ignoreCase = true)) {
                        Text(stringResource(R.string.warning_remote_http_unencrypted),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.hint_remote_question_only), style = MaterialTheme.typography.bodySmall)
                            Text(stringResource(if (RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) R.string.status_url_valid
                                else R.string.status_url_invalid_hint), style = MaterialTheme.typography.bodySmall,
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
                        Text(stringResource(R.string.action_check_remote_connection))
                    }
                    if (session.remoteHealthStatus.isNotBlank()) Text(runtimeMessage(session.remoteHealthStatus))
                }
                if (error.isNotBlank()) Text(runtimeMessage(error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !session.generating && session.resumeAiId == null,
                onClick = {
                    if (remoteBaseUrl.isNotBlank() && !RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) {
                        error = context.getString(R.string.error_invalid_remote_url)
                    } else if (interview.saveCredentials(credentials) && interview.setRemoteQuestionBaseUrl(remoteBaseUrl)) {
                        interview.setRemoteQuestionEnabled(remoteEnabled && remoteBaseUrl.isNotBlank())
                        if (remoteEnabled) interview.checkRemoteQuestionConnection()
                        dismiss()
                    } else error = context.getString(R.string.error_save_settings_failed)
                }) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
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
        val defaultProviderName = stringResource(R.string.default_custom_provider_name)
        ProviderProfileEditorDialog(ProviderProfile(id, defaultProviderName, "https://api.example.com/v1", "",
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
    val context = LocalContext.current
    fun cancelRefresh() {
        refresh?.cancel()
        refresh = null
    }
    fun refreshGroup(id: String, profile: ProviderProfile?) {
        if (refresh != null) return
        statusProvider = id
        status = context.getString(R.string.picker_refreshing_directory)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val updated = withContext(Dispatchers.IO) {
                    if (profile == null) refreshDeepSeekModels(credentials)
                    else putProvider(credentials, refreshProviderModels(profile))
                }
                coroutineContext.ensureActive()
                onRefresh(updated)
                status = context.getString(R.string.picker_directory_updated)
            } catch (failure: ModelDirectoryException) {
                status = context.getString(R.string.picker_directory_failed,
                    UiMessageLocalizer.render(AppLocale.wrap(context.applicationContext), failure.message.orEmpty()))
            } finally {
                refresh = null
            }
        }
        refresh = job
        job.start()
    }
    val close = { cancelRefresh(); onDismiss() }
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.settings_pick_model)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.action_close)) } }, text = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(stringResource(R.string.picker_search_label)) })
            Text(stringResource(R.string.picker_refresh_note),
                style = MaterialTheme.typography.bodySmall)
            if (refresh != null) TextButton(onClick = {
                refresh?.cancel()
                status = context.getString(R.string.picker_refresh_cancelled)
            }) { Text(stringResource(R.string.action_cancel_refresh)) }
            if (options.isEmpty()) {
                Text(stringResource(R.string.picker_no_matches), Modifier.padding(vertical = 32.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                    options.groupBy { it.providerId }.forEach { (providerId, group) ->
                        item(key = "heading-$providerId") {
                            val profile = editableProvider(credentials, providerId)
                            val configured = group.first().configured
                            val supportsDirectory = profile == null || modelDiscoveryProtocol(profile) != null
                             val providerName = group.first().providerName
                             val heading = if (PROVIDER_PRESETS.any { it.id == providerId }) runtimeMessage(providerName) else providerName
                             Text(heading, Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onEdit(providerId) }, enabled = refresh == null) { Text(stringResource(R.string.action_settings_manual_id)) }
                                if (supportsDirectory) TextButton(onClick = { refreshGroup(providerId, profile) },
                                    enabled = configured && refresh == null) { Text(stringResource(R.string.action_refresh_directory)) }
                            }
                            if (!supportsDirectory) Text(stringResource(R.string.picker_manual_id_hint), style = MaterialTheme.typography.bodySmall)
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
                                    val source = stringResource(when {
                                        option.directory -> R.string.picker_source_directory
                                        option.preset -> R.string.picker_source_preset
                                        else -> R.string.picker_source_manual
                                    })
                                    Text(if (option.configured) source else "$source · ${stringResource(R.string.status_key_required)}",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            TextButton(onClick = onAdd, enabled = refresh == null) { Text(stringResource(R.string.action_add_custom_provider_short)) }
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
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_configure_provider_title, profile.name)) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.editor_key_storage_hint, draft.selectedModel), style = MaterialTheme.typography.bodySmall)
                SettingsField("API Key", draft.apiKey, secret = true) { draft = draft.copy(apiKey = it) }
                if (draft.protocol == ProviderProtocol.ANTHROPIC_MESSAGES) {
                    Text(stringResource(R.string.editor_anthropic_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (draft.protocol == ProviderProtocol.GEMINI_GENERATE_CONTENT) {
                    Text(stringResource(R.string.editor_gemini_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.fillMaxWidth().clickable { draft = draft.copy(supportsImages = !draft.supportsImages) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = draft.supportsImages,
                        onCheckedChange = { draft = draft.copy(supportsImages = it) })
                    Column {
                        Text(stringResource(R.string.editor_supports_images))
                        Text(stringResource(R.string.editor_supports_images_hint), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                TextButton(onClick = { advanced = !advanced }) { Text(stringResource(if (advanced) R.string.action_hide_advanced_settings else R.string.action_show_advanced_settings)) }
                if (advanced) {
                    if (preset == null) SettingsField(stringResource(R.string.label_provider_name), draft.name) { draft = draft.copy(name = it) }
                    SettingsField("HTTPS Base URL", draft.baseUrl) {
                        if (providerOrigin(draft.baseUrl) != providerOrigin(it) && draft.apiKey.isNotEmpty()) {
                            draft = draft.copy(baseUrl = it, apiKey = "")
                            error = context.getString(R.string.error_origin_changed_reenter_key)
                        } else draft = draft.copy(baseUrl = it)
                    }
                    SettingsField(stringResource(R.string.label_current_model_id), draft.selectedModel) {
                        draft = draft.copy(selectedModel = it,
                            supportsImages = draft.supportsImages && it == draft.selectedModel)
                    }
                    SettingsField(stringResource(R.string.label_manual_model_ids), modelsText, multiline = true) { modelsText = it }
                    preset?.modelHint?.takeIf(String::isNotBlank)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (error.isNotBlank()) Text(runtimeMessage(error), color = MaterialTheme.colorScheme.error)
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
                    ProviderProtocol.UNKNOWN -> throw IllegalArgumentException(context.getString(R.string.error_unknown_protocol))
                }
            }.isSuccess
            if (!validUrl || updated.baseUrl.contains(QWEN_WORKSPACE_PLACEHOLDER, true) ||
                providerOrigin(updated.baseUrl)?.first == "api.example.com") {
                error = context.getString(R.string.error_invalid_https_base_url)
            } else if (updated.name.isBlank() || updated.apiKey.isBlank() || updated.selectedModel.isBlank()) {
                error = context.getString(R.string.error_incomplete_provider_fields)
            } else if ((manualModels - profile.manualModels.toSet()).any { !isDirectoryModelId(it) } ||
                (selected != profile.selectedModel && !isDirectoryModelId(selected))) {
                error = context.getString(R.string.error_invalid_model_id)
            } else onSave(updated.copy(models = availableProviderModels(updated)))
        }) { Text(stringResource(R.string.action_save_provider)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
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
    val context = LocalContext.current
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.editor_configure_deepseek_title)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsField("API Key", key, secret = true) { key = it }
            SettingsField(stringResource(R.string.label_model_id), model) {
                if (it.trim() != model.trim()) supportsImages = false
                model = it
            }
            Row(Modifier.fillMaxWidth().clickable(enabled = supportsDeepSeekVision(model)) {
                supportsImages = !supportsImages
            }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = supportsImages, enabled = supportsDeepSeekVision(model),
                    onCheckedChange = { supportsImages = it })
                Column {
                    Text(stringResource(R.string.editor_supports_images))
                    Text(stringResource(if (supportsDeepSeekVision(model)) R.string.editor_deepseek_vision_supported
                        else R.string.editor_deepseek_vision_unsupported),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (error.isNotBlank()) Text(runtimeMessage(error), color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(onClick = {
            if (key.isBlank() || model.isBlank()) error = context.getString(R.string.error_deepseek_key_model_required)
            else if (model.trim() != credentials.model && !isDirectoryModelId(model.trim())) error = context.getString(R.string.error_invalid_model_id)
            else onSave(credentials.copy(deepSeekKey = key.trim(), model = model.trim(),
                deepSeekSupportsImages = supportsImages && supportsDeepSeekVision(model)))
        }) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } })
}

@Composable
private fun SpeechProfileEditorDialog(credentials: Credentials, onDismiss: () -> Unit, onSave: (Credentials) -> Unit) {
    var draft by remember { mutableStateOf(credentials) }
    val providerId = draft.speechProviderId
    val title = when (providerId) {
        DOUBAO_ASR_ID -> R.string.editor_configure_doubao_asr_title
        QWEN_ASR_ID -> R.string.editor_configure_qwen_asr_title
        FUN_ASR_ID -> R.string.editor_configure_fun_asr_title
        TENCENT_ASR_ID -> R.string.editor_configure_tencent_asr_title
        else -> R.string.editor_configure_deepseek_asr_title
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (providerId) {
                DOUBAO_ASR_ID -> {
                    SettingsField("App ID", draft.doubaoAppId) { draft = draft.copy(doubaoAppId = it) }
                    SettingsField("Access Token", draft.doubaoToken, secret = true) { draft = draft.copy(doubaoToken = it) }
                    SettingsField("Resource ID", draft.doubaoResource) { draft = draft.copy(doubaoResource = it) }
                }
                QWEN_ASR_ID -> {
                    SettingsField(stringResource(R.string.settings_qwen_asr_key_label), draft.dashScopeAsrKey, secret = true) {
                        draft = draft.copy(dashScopeAsrKey = it)
                    }
                    SettingsField(stringResource(R.string.settings_qwen_asr_endpoint_label), draft.dashScopeAsrEndpoint) {
                        draft = draft.copy(dashScopeAsrEndpoint = it)
                    }
                }
                FUN_ASR_ID -> {
                    SettingsField(stringResource(R.string.settings_qwen_asr_key_label), draft.dashScopeAsrKey, secret = true) {
                        draft = draft.copy(dashScopeAsrKey = it)
                    }
                    SettingsField(stringResource(R.string.settings_fun_asr_endpoint_label), draft.dashScopeFunAsrEndpoint) {
                        draft = draft.copy(dashScopeFunAsrEndpoint = it)
                    }
                }
                TENCENT_ASR_ID -> {
                    SettingsField(stringResource(R.string.settings_tencent_asr_app_id_label), draft.tencentAsrAppId) {
                        draft = draft.copy(tencentAsrAppId = it)
                    }
                    SettingsField(stringResource(R.string.settings_tencent_asr_secret_id_label), draft.tencentAsrSecretId) {
                        draft = draft.copy(tencentAsrSecretId = it)
                    }
                    SettingsField(stringResource(R.string.settings_tencent_asr_secret_key_label), draft.tencentAsrSecretKey, secret = true) {
                        draft = draft.copy(tencentAsrSecretKey = it)
                    }
                    SettingsField(stringResource(R.string.settings_tencent_asr_engine_model_label), draft.tencentAsrEngineModel) {
                        draft = draft.copy(tencentAsrEngineModel = it)
                    }
                }
                else -> {
                    SettingsField("DeepSeek ASR Key", draft.deepSeekAsrKey, secret = true) { draft = draft.copy(deepSeekAsrKey = it) }
                }
            }
        } },
        confirmButton = { TextButton(onClick = { onSave(draft) }) { Text(stringResource(R.string.action_save_asr_credentials)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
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
