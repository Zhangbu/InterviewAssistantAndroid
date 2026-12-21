package com.interviewassistant.android

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ModelConfigDomainTab {
    TEXT,
    VISION,
    ASR,
}

/**
 * Scheme B full-screen Model Configuration & Service Settings screen.
 * Separates Text AI, Vision, and Voice ASR into 3 dedicated tabs.
 * Text AI tab contains zero vision declarations, zero upload cost warnings, and zero OCR fallbacks.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SchemeBModelConfigScreen(
    interview: InterviewViewModel,
    initialTab: ModelConfigDomainTab = ModelConfigDomainTab.TEXT,
    uiLanguage: AppLanguage = AppLanguage.SYSTEM,
    changeUiLanguage: (AppLanguage) -> Unit = {},
    openUpdates: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val palette = schemeBColors()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelStore = remember(context) { OfflineAsrModelStore.get(context) }
    val offlineModel by modelStore.state.collectAsState()
    val session by interview.state.collectAsState()

    var activeTabName by rememberSaveable(initialTab) { mutableStateOf(initialTab.name) }
    val activeTab = runCatching { ModelConfigDomainTab.valueOf(activeTabName) }.getOrDefault(ModelConfigDomainTab.TEXT)

    var credentials by remember { mutableStateOf(interview.credentials()) }
    var remoteEnabled by remember { mutableStateOf(session.remoteQuestionEnabled) }
    var remoteBaseUrl by remember { mutableStateOf(session.remoteQuestionBaseUrl) }
    var error by remember { mutableStateOf("") }
    var savedNotice by remember { mutableStateOf("") }
    var textCredentialsExpanded by rememberSaveable { mutableStateOf(false) }
    var visionDeclarationExpanded by rememberSaveable { mutableStateOf(false) }
    var speechPrivacyExpanded by rememberSaveable { mutableStateOf(false) }
    var generalSettingsExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(
        enabled = textCredentialsExpanded || visionDeclarationExpanded ||
            speechPrivacyExpanded || generalSettingsExpanded,
    ) {
        textCredentialsExpanded = false
        visionDeclarationExpanded = false
        speechPrivacyExpanded = false
        generalSettingsExpanded = false
    }

    // Inline dynamic searchable dropdown state (shared structure, domain-isolated rendering)
    var textDropdownExpanded by remember { mutableStateOf(false) }
    var visionDropdownExpanded by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var refreshJob by remember { mutableStateOf<Job?>(null) }
    var refreshStatusProvider by remember { mutableStateOf<String?>(null) }
    var refreshStatus by remember { mutableStateOf("") }

    // Modal editors (strictly separated: Text editor has NO vision checkbox!)
    var editingTextProfileId by remember { mutableStateOf<String?>(null) }
    var editingVisionProfileId by remember { mutableStateOf<String?>(null) }
    var addCustomProvider by remember { mutableStateOf(false) }
    var editSpeechProvider by remember { mutableStateOf(false) }

    val activeProfile = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }
    val isDeepSeekActive = credentials.activeProviderId == DEEPSEEK_PROVIDER_ID
    val activeProviderId = if (isDeepSeekActive) DEEPSEEK_PROVIDER_ID else credentials.activeCustomProviderId
    val activeProviderName = if (isDeepSeekActive) "DeepSeek" else activeProfile?.name ?: stringResource(R.string.settings_pick_model)
    val activeModel = if (isDeepSeekActive) credentials.model else activeProfile?.selectedModel.orEmpty()
    val activeBaseUrl = if (isDeepSeekActive) "https://api.deepseek.com" else activeProfile?.baseUrl.orEmpty()
    val activeConfigured = if (isDeepSeekActive) credentials.deepSeekKey.isNotBlank() else activeProfile?.apiKey?.isNotBlank() == true
    val activeSupportsImages = if (isDeepSeekActive) {
        credentials.deepSeekSupportsImages && supportsDeepSeekVision(credentials.model)
    } else {
        activeProfile?.supportsImages == true
    }
    val visionProvider = selectedVisionProvider(credentials)
    val visionProviderId = credentials.visionProviderId.ifBlank { credentials.activeProviderId }
    val visionCustomProviderId = credentials.visionCustomProviderId.ifBlank { credentials.activeCustomProviderId }
    val visionProfile = credentials.providers.firstOrNull { it.id == visionCustomProviderId }
    val isDeepSeekVisionActive = visionProviderId == DEEPSEEK_PROVIDER_ID
    val visionProviderName = visionProvider?.name ?: stringResource(R.string.settings_pick_model)
    val visionModel = visionProvider?.model.orEmpty()
    val visionBaseUrl = visionProvider?.baseUrl.orEmpty()
    val visionConfigured = visionProvider != null
    val visionSupportsImages = if (credentials.visionProviderId.isBlank()) activeSupportsImages
        else credentials.visionSupportsImages

    fun refreshProviderGroup(providerId: String, profile: ProviderProfile?) {
        if (refreshJob != null) return
        refreshStatusProvider = providerId
        refreshStatus = context.getString(R.string.picker_refreshing_directory)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val updated = withContext(Dispatchers.IO) {
                    if (profile == null) refreshDeepSeekModels(credentials)
                    else putProvider(credentials, refreshProviderModels(profile))
                }
                coroutineContext.ensureActive()
                credentials = updated
                refreshStatus = context.getString(R.string.picker_directory_updated)
            } catch (failure: ModelDirectoryException) {
                refreshStatus = context.getString(
                    R.string.picker_directory_failed,
                    UiMessageLocalizer.render(AppLocale.wrap(context.applicationContext), failure.message.orEmpty()),
                )
            } finally {
                refreshJob = null
            }
        }
        refreshJob = job
        job.start()
    }

    fun persistConfig(closeAfter: Boolean = false) {
        error = ""
        savedNotice = ""
        if (remoteBaseUrl.isNotBlank() && !RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) {
            error = context.getString(R.string.error_invalid_remote_url)
            return
        }
        if (interview.saveCredentials(credentials) && interview.setRemoteQuestionBaseUrl(remoteBaseUrl)) {
            interview.setRemoteQuestionEnabled(remoteEnabled && remoteBaseUrl.isNotBlank())
            if (remoteEnabled) interview.checkRemoteQuestionConnection()
            savedNotice = context.getString(R.string.ui_b_settings_saved_notice)
            if (closeAfter) {
                refreshJob?.cancel()
                onDismiss()
            }
        } else {
            error = context.getString(R.string.error_save_settings_failed)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = palette.bgCanvas,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val pageSubtitle = when (activeTab) {
                ModelConfigDomainTab.TEXT -> stringResource(R.string.ui_b_model_tab_text)
                ModelConfigDomainTab.VISION -> stringResource(R.string.ui_b_model_tab_vision)
                ModelConfigDomainTab.ASR -> stringResource(R.string.ui_b_model_tab_asr)
            }
            SchemeBSubPageTopBar(
                title = "${stringResource(R.string.ui_b_model_config_title)} · $pageSubtitle",
                backLabel = stringResource(R.string.mock_interview_action_back),
                onBack = {
                    refreshJob?.cancel()
                    onDismiss()
                },
            )

            SchemeBSegmentedControl(
                options = listOf(
                    ModelConfigDomainTab.TEXT.name to stringResource(R.string.ui_b_model_tab_text),
                    ModelConfigDomainTab.VISION.name to stringResource(R.string.ui_b_model_tab_vision),
                    ModelConfigDomainTab.ASR.name to stringResource(R.string.ui_b_model_tab_asr),
                ),
                selected = activeTab.name,
                onSelect = {
                    activeTabName = it
                    searchQuery = ""
                    error = ""
                    savedNotice = ""
                    textCredentialsExpanded = false
                    visionDeclarationExpanded = false
                    speechPrivacyExpanded = false
                    generalSettingsExpanded = false
                },
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (error.isNotBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = palette.semanticDangerBg,
                        border = BorderStroke(1.dp, palette.semanticDangerBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SchemeBAlertTriangleIcon(tint = palette.semanticDangerInk, size = 16.dp)
                            Text(
                                text = runtimeMessage(error),
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.semanticDangerInk,
                            )
                        }
                    }
                }

                if (savedNotice.isNotBlank()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = palette.semanticSuccessBg,
                        border = BorderStroke(1.dp, palette.semanticSuccessBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SchemeBCheckIcon(tint = palette.semanticSuccess, size = 16.dp)
                            Text(
                                text = savedNotice,
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.semanticSuccess,
                            )
                        }
                    }
                }

                when (activeTab) {
                    ModelConfigDomainTab.TEXT -> {
                        // Pure Text AI domain: ZERO vision claims, ZERO screenshot cost warnings, ZERO OCR fallback.
                        Text(
                            text = stringResource(R.string.ui_b_model_text_isolation_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )

                        SchemeBCard(title = stringResource(R.string.settings_group_text_ai)) {
                            ModelDropdownCard(
                                credentials = credentials,
                                activeProviderName = activeProviderName,
                                activeModel = activeModel,
                                activeConfigured = activeConfigured,
                                expanded = textDropdownExpanded,
                                onToggleExpand = { textDropdownExpanded = !textDropdownExpanded },
                                searchQuery = searchQuery,
                                onSearchQueryChange = { searchQuery = it },
                                refreshing = refreshJob != null,
                                refreshStatusProvider = refreshStatusProvider,
                                refreshStatus = refreshStatus,
                                onCancelRefresh = {
                                    refreshJob?.cancel()
                                    refreshJob = null
                                    refreshStatus = context.getString(R.string.picker_refresh_cancelled)
                                },
                                onRefreshActive = {
                                    refreshProviderGroup(activeProviderId, if (isDeepSeekActive) null else activeProfile)
                                },
                                onRefreshProvider = { id, profile -> refreshProviderGroup(id, profile) },
                                onEditProvider = { editingTextProfileId = it },
                                onAddCustom = { addCustomProvider = true },
                                onSelectModel = { providerId, model ->
                                    credentials = selectTextModel(credentials, providerId, model)
                                    textDropdownExpanded = false
                                    savedNotice = ""
                                },
                            )
                        }

                        SchemeBCollapsibleCard(
                            title = stringResource(R.string.ui_b_model_text_credentials_title),
                            subtitle = "$activeProviderName · ${
                                stringResource(
                                    if (activeConfigured) R.string.status_configured
                                    else R.string.status_key_required,
                                )
                            }",
                            expanded = textCredentialsExpanded,
                            onToggle = { textCredentialsExpanded = !textCredentialsExpanded },
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.ui_b_model_text_trusted_origin,
                                    activeBaseUrl.ifBlank { "—" },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                            )
                            Text(
                                text = stringResource(R.string.ui_b_model_text_domain_isolation_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                            )
                            SchemeBNavigationRow(
                                title = stringResource(R.string.ui_b_model_text_edit_creds),
                                subtitle = "$activeProviderName · ${stringResource(if (activeConfigured) R.string.status_configured else R.string.status_key_required)}",
                                onClick = {
                                    editingTextProfileId = if (isDeepSeekActive) DEEPSEEK_PROVIDER_ID
                                    else credentials.activeCustomProviderId
                                },
                            )

                            val customProfiles = credentials.providers.filter { p -> PROVIDER_PRESETS.none { it.id == p.id } }
                            if (customProfiles.isNotEmpty()) {
                                HorizontalDivider(color = palette.borderHairline)
                                Text(
                                    text = stringResource(R.string.settings_group_saved_providers),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.inkSecondary,
                                )
                                customProfiles.forEach { profile ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = profile.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = palette.inkPrimary,
                                            )
                                            Text(
                                                text = "${profile.selectedModel} · ${stringResource(if (profile.apiKey.isBlank()) R.string.status_not_configured else R.string.status_configured)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = palette.inkSecondary,
                                            )
                                        }
                                        TextButton(
                                            onClick = { editingTextProfileId = profile.id },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(R.string.action_edit))
                                        }
                                        TextButton(
                                            onClick = { credentials = removeProvider(credentials, profile.id) },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(stringResource(R.string.action_delete), color = palette.semanticDangerInk)
                                        }
                                    }
                                }
                            }
                        }

                        SchemeBPrimaryButton(
                            text = stringResource(R.string.ui_b_model_text_save_cta),
                            enabled = !session.generating && session.resumeAiId == null,
                            onClick = { persistConfig(closeAfter = true) },
                        )
                    }

                    ModelConfigDomainTab.VISION -> {
                        Text(
                            text = stringResource(R.string.ui_b_model_vision_isolation_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )

                        SchemeBCard(title = stringResource(R.string.ui_b_model_vision_picker_title)) {
                            ModelDropdownCard(
                                credentials = credentials,
                                activeProviderName = visionProviderName,
                                activeModel = visionModel,
                                activeConfigured = visionConfigured,
                                visionSelection = true,
                                expanded = visionDropdownExpanded,
                                onToggleExpand = { visionDropdownExpanded = !visionDropdownExpanded },
                                searchQuery = searchQuery,
                                onSearchQueryChange = { searchQuery = it },
                                refreshing = refreshJob != null,
                                refreshStatusProvider = refreshStatusProvider,
                                refreshStatus = refreshStatus,
                                onCancelRefresh = {
                                    refreshJob?.cancel()
                                    refreshJob = null
                                    refreshStatus = context.getString(R.string.picker_refresh_cancelled)
                                },
                                onRefreshActive = {
                                    refreshProviderGroup(visionProviderId,
                                        if (isDeepSeekVisionActive) null else visionProfile)
                                },
                                onRefreshProvider = { id, profile -> refreshProviderGroup(id, profile) },
                                onEditProvider = { editingVisionProfileId = it },
                                onAddCustom = { addCustomProvider = true },
                                onSelectModel = { providerId, model ->
                                    credentials = selectVisionModel(credentials, providerId, model)
                                    visionDropdownExpanded = false
                                    savedNotice = ""
                                },
                            )
                            SchemeBNavigationRow(
                                title = stringResource(R.string.ui_b_model_vision_edit_creds),
                                subtitle = "$visionProviderName · ${visionBaseUrl.ifBlank { "—" }}",
                                onClick = {
                                    editingVisionProfileId = if (isDeepSeekVisionActive) DEEPSEEK_PROVIDER_ID
                                    else visionCustomProviderId
                                },
                            )
                        }

                        SchemeBCollapsibleCard(
                            title = stringResource(R.string.ui_b_model_vision_declare_title),
                            subtitle = stringResource(
                                if (visionSupportsImages) R.string.ui_b_model_vision_declare_summary_on
                                else R.string.ui_b_model_vision_declare_summary_off,
                            ),
                            expanded = visionDeclarationExpanded,
                            onToggle = { visionDeclarationExpanded = !visionDeclarationExpanded },
                        ) {
                            val canToggleVision = if (isDeepSeekVisionActive) supportsDeepSeekVision(visionModel)
                                else visionProfile != null && visionConfigured
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = canToggleVision) {
                                        credentials = selectVisionModel(credentials, visionProviderId,
                                            visionModel).copy(visionSupportsImages = !visionSupportsImages)
                                    },
                                shape = RoundedCornerShape(12.dp),
                                color = palette.surfaceSubtle,
                                border = BorderStroke(1.dp, palette.borderHairline),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Checkbox(
                                        checked = visionSupportsImages,
                                        enabled = canToggleVision,
                                        onCheckedChange = { checked ->
                                            credentials = selectVisionModel(credentials, visionProviderId,
                                                visionModel).copy(visionSupportsImages = checked &&
                                                (!isDeepSeekVisionActive || supportsDeepSeekVision(visionModel)))
                                        },
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_vision_declare_label),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = palette.inkPrimary,
                                        )
                                        Text(
                                            text = if (isDeepSeekVisionActive && !supportsDeepSeekVision(visionModel)) {
                                                stringResource(R.string.editor_deepseek_vision_unsupported)
                                            } else {
                                                stringResource(R.string.ui_b_model_vision_declare_honest)
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.semanticWarning,
                                        )
                                    }
                                }
                            }

                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = palette.semanticWarningBg,
                                border = BorderStroke(1.dp, palette.semanticWarningBorder),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_vision_upload_title),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = palette.semanticWarning,
                                    )
                                    Text(
                                        text = stringResource(R.string.ui_b_model_vision_upload_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkPrimary,
                                    )
                                }
                            }

                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = palette.semanticDangerBg,
                                border = BorderStroke(1.dp, palette.semanticDangerBorder),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        SchemeBAlertTriangleIcon(tint = palette.semanticDangerInk, size = 15.dp)
                                        Text(
                                            text = stringResource(R.string.ui_b_model_vision_fallback_title),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = palette.semanticDangerInk,
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.ui_b_model_vision_fallback_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkPrimary,
                                    )
                                }
                            }
                        }

                        SchemeBPrimaryButton(
                            text = stringResource(R.string.ui_b_model_vision_save_cta),
                            enabled = !session.generating && session.resumeAiId == null,
                            onClick = { persistConfig(closeAfter = true) },
                        )
                    }

                    ModelConfigDomainTab.ASR -> {
                        Text(
                            text = stringResource(R.string.ui_b_model_asr_isolation_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )

                        // LIVE-13 explicit speech route (only local / only online / smart hybrid / dual compare)
                        val routeMode = selectedSpeechRouteMode(credentials)
                        SchemeBCard(title = stringResource(R.string.speech_route_title)) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(
                                    SpeechRouteMode.LOCAL_ONLY to stringResource(R.string.speech_route_local),
                                    SpeechRouteMode.ONLINE_ONLY to stringResource(R.string.speech_route_online),
                                    SpeechRouteMode.SMART_HYBRID to stringResource(R.string.speech_route_smart),
                                    SpeechRouteMode.DUAL_COMPARE to stringResource(R.string.speech_route_dual),
                                ).forEach { (mode, label) ->
                                    FilterChip(
                                        selected = routeMode == mode,
                                        onClick = { credentials = selectSpeechRoute(credentials, mode) },
                                        label = { Text(label) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { speechPrivacyExpanded = !speechPrivacyExpanded }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.speech_route_privacy_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.inkSecondary,
                                    modifier = Modifier.weight(1f),
                                )
                                SchemeBChevronDownIcon(
                                    tint = palette.inkMuted,
                                    size = 18.dp,
                                    expanded = speechPrivacyExpanded,
                                )
                            }
                            if (speechPrivacyExpanded) {
                                Text(
                                    text = stringResource(R.string.speech_route_privacy_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                                Text(
                                    text = stringResource(R.string.ui_b_model_asr_switch_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkSecondary,
                                )
                            }
                            if ((routeMode == SpeechRouteMode.SMART_HYBRID || routeMode == SpeechRouteMode.DUAL_COMPARE) &&
                                onlineAsrConfigurationError(credentials) != null) {
                                Text(
                                    text = stringResource(R.string.speech_route_missing_online),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.semanticWarning,
                                )
                            }
                            if ((routeMode == SpeechRouteMode.LOCAL_ONLY || routeMode == SpeechRouteMode.SMART_HYBRID ||
                                    routeMode == SpeechRouteMode.DUAL_COMPARE) && !offlineModel.installed) {
                                Text(
                                    text = stringResource(R.string.ui_b_model_asr_local_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.semanticWarning,
                                )
                            }
                        }

                        // Local Offline ASR card
                        val isLocal = credentials.speechProviderId == LOCAL_ASR_ID
                        SchemeBCard(
                            containerColor = if (isLocal) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isLocal) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isLocal,
                                        role = Role.RadioButton,
                                        onClick = { credentials = selectSpeechRoute(credentials, SpeechRouteMode.LOCAL_ONLY) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(
                                    selected = isLocal,
                                    onClick = null,
                                )
                                Text(
                                    text = stringResource(R.string.ui_b_model_asr_local_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = palette.inkPrimary,
                                )
                            }

                            if (isLocal) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (offlineModel.installed) palette.semanticSuccessBg else palette.semanticWarningBg,
                                    border = BorderStroke(
                                        1.dp,
                                        if (offlineModel.installed) palette.semanticSuccessBorder else palette.semanticWarningBorder,
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (offlineModel.installed) {
                                            SchemeBCheckIcon(tint = palette.semanticSuccess, size = 15.dp)
                                        } else {
                                            SchemeBAlertTriangleIcon(tint = palette.semanticWarning, size = 15.dp)
                                        }
                                        Text(
                                            text = stringResource(
                                                if (offlineModel.installed) R.string.ui_b_model_asr_local_ready
                                                else R.string.ui_b_model_asr_local_missing,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (offlineModel.installed) palette.semanticSuccess else palette.semanticWarning,
                                        )
                                    }
                                }

                                Text(
                                    text = stringResource(R.string.ui_b_model_asr_lang_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.inkSecondary,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(
                                        "auto" to stringResource(R.string.asr_lang_auto),
                                        "zh" to stringResource(R.string.asr_lang_zh),
                                        "en" to stringResource(R.string.asr_lang_en),
                                        "ja" to stringResource(R.string.asr_lang_ja),
                                        "ko" to stringResource(R.string.asr_lang_ko),
                                        "yue" to stringResource(R.string.asr_lang_yue),
                                    ).forEach { (code, label) ->
                                        FilterChip(
                                            selected = credentials.offlineAsrLanguage == code,
                                            onClick = { credentials = credentials.copy(offlineAsrLanguage = code) },
                                            label = { Text(label) },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        )
                                    }
                                }
                                OfflineModelControls(
                                    store = modelStore,
                                    localSelected = true,
                                    selectLocal = {
                                        if (!interview.selectLocalTranscription()) {
                                            error = context.getString(R.string.error_resave_local_asr)
                                        }
                                    },
                                    allowReplace = true,
                                )
                                LocalAsrModelManagerSection(store = modelStore)
                            }
                        }

                        // Doubao Online ASR card
                        val isDoubao = credentials.speechProviderId == DOUBAO_ASR_ID
                        val doubaoReady = credentials.doubaoAppId.isNotBlank() &&
                            credentials.doubaoToken.isNotBlank() &&
                            credentials.doubaoResource.isNotBlank()
                        SchemeBCard(
                            containerColor = if (isDoubao) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isDoubao) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isDoubao,
                                        role = Role.RadioButton,
                                        onClick = {
                                        credentials = selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                            .copy(speechProviderId = DOUBAO_ASR_ID)
                                    },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = isDoubao, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_asr_doubao_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                    )
                                    if (isDoubao) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_asr_doubao_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                }
                            }
                            if (isDoubao) {
                                Text(
                                    text = stringResource(if (doubaoReady) R.string.ui_b_model_asr_cred_ready else R.string.ui_b_model_asr_cred_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (doubaoReady) palette.semanticSuccess else palette.inkSecondary,
                                )
                            }
                            if (isDoubao) {
                                SchemeBSecondaryButton(
                                    text = stringResource(if (doubaoReady) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials),
                                    onClick = { editSpeechProvider = true },
                                    irisTint = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // DeepSeek Online ASR card
                        val isDeepSeekAsr = credentials.speechProviderId == DEEPSEEK_ASR_ID
                        val deepSeekAsrReady = credentials.deepSeekAsrKey.isNotBlank()
                        SchemeBCard(
                            containerColor = if (isDeepSeekAsr) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isDeepSeekAsr) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isDeepSeekAsr,
                                        role = Role.RadioButton,
                                        onClick = {
                                        credentials = selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                            .copy(speechProviderId = DEEPSEEK_ASR_ID)
                                    },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = isDeepSeekAsr, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_asr_deepseek_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                    )
                                    if (isDeepSeekAsr) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_asr_deepseek_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                }
                            }
                            if (isDeepSeekAsr) {
                                Text(
                                    text = stringResource(if (deepSeekAsrReady) R.string.ui_b_model_asr_cred_ready else R.string.ui_b_model_asr_cred_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (deepSeekAsrReady) palette.semanticSuccess else palette.inkSecondary,
                                )
                            }
                            if (isDeepSeekAsr) {
                                SchemeBSecondaryButton(
                                    text = stringResource(if (deepSeekAsrReady) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials),
                                    onClick = { editSpeechProvider = true },
                                    irisTint = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Qwen3-ASR-Flash-Realtime (Bailian/DashScope) Online ASR card
                        val isQwenAsr = credentials.speechProviderId == QWEN_ASR_ID
                        val qwenAsrReady = credentials.dashScopeAsrKey.isNotBlank() &&
                            runCatching { normalizeDashScopeRealtimeEndpoint(credentials.dashScopeAsrEndpoint) }.isSuccess
                        SchemeBCard(
                            containerColor = if (isQwenAsr) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isQwenAsr) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isQwenAsr,
                                        role = Role.RadioButton,
                                        onClick = {
                                            credentials = selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                                .copy(speechProviderId = QWEN_ASR_ID)
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = isQwenAsr, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_asr_qwen_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                    )
                                    if (isQwenAsr) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_asr_qwen_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                }
                            }
                            if (isQwenAsr) {
                                Text(
                                    text = stringResource(if (qwenAsrReady) R.string.ui_b_model_asr_cred_ready else R.string.ui_b_model_asr_cred_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (qwenAsrReady) palette.semanticSuccess else palette.inkSecondary,
                                )
                            }
                            if (isQwenAsr) {
                                SchemeBSecondaryButton(
                                    text = stringResource(if (qwenAsrReady) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials),
                                    onClick = { editSpeechProvider = true },
                                    irisTint = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Fun-ASR-Realtime (Bailian/DashScope Inference) Online ASR card
                        val isFunAsr = credentials.speechProviderId == FUN_ASR_ID
                        val funAsrReady = credentials.dashScopeAsrKey.isNotBlank() &&
                            runCatching { normalizeDashScopeFunAsrEndpoint(credentials.dashScopeFunAsrEndpoint) }.isSuccess
                        SchemeBCard(
                            containerColor = if (isFunAsr) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isFunAsr) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isFunAsr,
                                        role = Role.RadioButton,
                                        onClick = {
                                            credentials = selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                                .copy(speechProviderId = FUN_ASR_ID)
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = isFunAsr, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_asr_fun_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                    )
                                    if (isFunAsr) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_asr_fun_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                }
                            }
                            if (isFunAsr) {
                                Text(
                                    text = stringResource(if (funAsrReady) R.string.ui_b_model_asr_cred_ready else R.string.ui_b_model_asr_cred_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (funAsrReady) palette.semanticSuccess else palette.inkSecondary,
                                )
                            }
                            if (isFunAsr) {
                                SchemeBSecondaryButton(
                                    text = stringResource(if (funAsrReady) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials),
                                    onClick = { editSpeechProvider = true },
                                    irisTint = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Tencent Cloud standard realtime ASR card
                        val isTencentAsr = credentials.speechProviderId == TENCENT_ASR_ID
                        val tencentAsrReady = tencentAsrConfigurationError(credentials) == null
                        SchemeBCard(
                            containerColor = if (isTencentAsr) palette.surfaceCard else palette.surfaceSubtle,
                            borderColor = if (isTencentAsr) palette.accentIrisBorder else palette.borderHairline,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .selectable(
                                        selected = isTencentAsr,
                                        role = Role.RadioButton,
                                        onClick = {
                                            credentials = selectSpeechRoute(credentials, SpeechRouteMode.ONLINE_ONLY)
                                                .copy(speechProviderId = TENCENT_ASR_ID)
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = isTencentAsr, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.ui_b_model_asr_tencent_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.inkPrimary,
                                    )
                                    if (isTencentAsr) {
                                        Text(
                                            text = stringResource(R.string.ui_b_model_asr_tencent_desc),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                }
                            }
                            if (isTencentAsr) {
                                Text(
                                    text = stringResource(if (tencentAsrReady) R.string.ui_b_model_asr_cred_ready else R.string.ui_b_model_asr_cred_missing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (tencentAsrReady) palette.semanticSuccess else palette.inkSecondary,
                                )
                            }
                            if (isTencentAsr) {
                                SchemeBSecondaryButton(
                                    text = stringResource(if (tencentAsrReady) R.string.action_edit_asr_credentials_configured else R.string.action_configure_asr_credentials),
                                    onClick = { editSpeechProvider = true },
                                    irisTint = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Bilingual English Question Translation card (ASR-08)
                        SchemeBCard(
                            title = stringResource(R.string.asr_bilingual_card_title),
                            subtitle = stringResource(R.string.asr_bilingual_card_subtitle),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(
                                        text = stringResource(R.string.asr_bilingual_toggle_label),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.inkPrimary,
                                    )
                                    Text(
                                        text = stringResource(R.string.asr_bilingual_toggle_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.inkSecondary,
                                    )
                                }
                                Switch(
                                    checked = session.bilingualTranslationEnabled,
                                    onCheckedChange = interview::setBilingualTranslationEnabled,
                                )
                            }
                        }

                        // Local Voiceprint Recognition card (ASR-07)
                        VoiceprintSettingsCard(
                            controller = interview.voiceprint(),
                            meetingCaptureActive = { PlaybackCaptureService.state.value.running },
                        )

                        SchemeBPrimaryButton(
                            text = stringResource(R.string.ui_b_model_asr_save_cta),
                            enabled = !session.generating && session.resumeAiId == null,
                            onClick = { persistConfig(closeAfter = true) },
                        )
                    }
                }

                ConfigMigrationCard(
                    interview = interview,
                    onImported = { imported ->
                        credentials = imported
                        error = ""
                        savedNotice = context.getString(R.string.ui_b_settings_saved_notice)
                    },
                )

                // General App Settings card (App Language, Remote Question Library, App Updates)
                val currentLanguageLabel = stringResource(
                    when (uiLanguage) {
                        AppLanguage.SYSTEM -> R.string.ui_language_system
                        AppLanguage.ZH_CN -> R.string.ui_language_zh_cn
                        AppLanguage.EN -> R.string.ui_language_en
                    },
                )
                val remoteSummary = stringResource(
                    if (remoteEnabled && RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) {
                        R.string.ui_b_settings_remote_on
                    } else {
                        R.string.ui_b_settings_remote_off
                    },
                )
                SchemeBCollapsibleCard(
                    title = stringResource(R.string.ui_b_settings_general_title),
                    subtitle = stringResource(
                        R.string.ui_b_settings_general_summary,
                        currentLanguageLabel,
                        remoteSummary,
                    ),
                    expanded = generalSettingsExpanded,
                    onToggle = { generalSettingsExpanded = !generalSettingsExpanded },
                ) {
                    Text(
                        text = stringResource(R.string.ui_language_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    Text(
                        text = stringResource(R.string.ui_language_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(
                            AppLanguage.SYSTEM to stringResource(R.string.ui_language_system),
                            AppLanguage.ZH_CN to stringResource(R.string.ui_language_zh_cn),
                            AppLanguage.EN to stringResource(R.string.ui_language_en),
                        ).forEach { (option, label) ->
                            FilterChip(
                                selected = uiLanguage == option,
                                onClick = { changeUiLanguage(option) },
                                label = { Text(label) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }

                    HorizontalDivider(color = palette.borderHairline)

                    Text(
                        text = stringResource(R.string.settings_group_remote_library),
                        style = MaterialTheme.typography.labelLarge,
                        color = palette.inkPrimary,
                    )
                    OutlinedTextField(
                        value = remoteBaseUrl,
                        onValueChange = { remoteBaseUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.label_remote_library_url)) },
                        placeholder = { Text(stringResource(R.string.placeholder_http_or_https)) },
                    )
                    if (remoteBaseUrl.trim().startsWith("http://", ignoreCase = true)) {
                        Text(
                            text = stringResource(R.string.warning_remote_http_unencrypted),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = stringResource(R.string.hint_remote_question_only),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkPrimary,
                            )
                            Text(
                                text = stringResource(
                                    if (RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl)) R.string.status_url_valid
                                    else R.string.status_url_invalid_hint,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                            )
                        }
                        Switch(
                            checked = remoteEnabled,
                            enabled = remoteEnabled || RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl),
                            onCheckedChange = { remoteEnabled = it },
                        )
                    }
                    SchemeBSecondaryButton(
                        text = stringResource(R.string.action_check_remote_connection),
                        enabled = remoteEnabled && RemoteQuestionLibrary.isValidBaseUrl(remoteBaseUrl),
                        onClick = {
                            if (interview.setRemoteQuestionBaseUrl(remoteBaseUrl)) {
                                interview.setRemoteQuestionEnabled(remoteEnabled)
                                interview.checkRemoteQuestionConnection()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (session.remoteHealthStatus.isNotBlank()) {
                        Text(
                            text = runtimeMessage(session.remoteHealthStatus),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }

                    HorizontalDivider(color = palette.borderHairline)

                    SchemeBSecondaryButton(
                        text = stringResource(R.string.action_app_updates),
                        onClick = {
                            refreshJob?.cancel()
                            openUpdates()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Text-only profile editor (no vision checkbox!)
    editingTextProfileId?.let { profileId ->
        if (profileId == DEEPSEEK_PROVIDER_ID) {
            SchemeBDeepSeekEditorDialog(
                credentials = credentials,
                includeVisionDeclaration = false,
                visionDomain = false,
                onDismiss = { editingTextProfileId = null },
                onSave = { updated ->
                    credentials = updated
                    editingTextProfileId = null
                },
            )
        } else {
            editableProvider(credentials, profileId)?.let { profile ->
                SchemeBProviderEditorDialog(
                    profile = profile,
                    includeVisionDeclaration = false,
                    onDismiss = { editingTextProfileId = null },
                    onSave = { updated ->
                        credentials = putProvider(credentials, updated)
                        editingTextProfileId = null
                    },
                )
            }
        }
    }

    // Vision profile editor (includes honest vision declaration)
    editingVisionProfileId?.let { profileId ->
        if (profileId == DEEPSEEK_PROVIDER_ID) {
            SchemeBDeepSeekEditorDialog(
                credentials = credentials,
                includeVisionDeclaration = true,
                visionDomain = true,
                onDismiss = { editingVisionProfileId = null },
                onSave = { updated ->
                    credentials = updated
                    editingVisionProfileId = null
                },
            )
        } else {
            editableProvider(credentials, profileId)?.let { profile ->
                SchemeBProviderEditorDialog(
                    profile = profile,
                    includeVisionDeclaration = true,
                    onDismiss = { editingVisionProfileId = null },
                    onSave = { updated ->
                        credentials = putProvider(credentials, updated.copy(selectedModel = profile.selectedModel)).copy(
                            visionProviderId = CUSTOM_PROVIDER_ID,
                            visionCustomProviderId = profileId,
                            visionModel = credentials.visionModel.ifBlank { profile.selectedModel },
                            visionSupportsImages = updated.supportsImages,
                        )
                        editingVisionProfileId = null
                    },
                )
            }
        }
    }

    if (addCustomProvider) {
        val id = remember { UUID.randomUUID().toString() }
        val defaultName = stringResource(R.string.default_custom_provider_name)
        SchemeBProviderEditorDialog(
            profile = ProviderProfile(
                id = id,
                name = defaultName,
                baseUrl = "https://api.example.com/v1",
                apiKey = "",
                models = listOf("model-name"),
                selectedModel = "model-name",
            ),
            includeVisionDeclaration = false,
            onDismiss = { addCustomProvider = false },
            onSave = { profile ->
                credentials = if (activeTab == ModelConfigDomainTab.VISION) {
                    putProvider(credentials, profile).copy(
                        visionProviderId = CUSTOM_PROVIDER_ID,
                        visionCustomProviderId = profile.id,
                        visionModel = profile.selectedModel,
                        visionSupportsImages = false,
                    )
                } else {
                    putProvider(credentials, profile).copy(
                        activeProviderId = CUSTOM_PROVIDER_ID,
                        activeCustomProviderId = profile.id,
                    )
                }
                addCustomProvider = false
            },
        )
    }

    if (editSpeechProvider) {
        SchemeBSpeechEditorDialog(
            credentials = credentials,
            onDismiss = { editSpeechProvider = false },
            onSave = { updated ->
                credentials = updated
                editSpeechProvider = false
            },
        )
    }
}

@Composable
private fun ModelDropdownCard(
    credentials: Credentials,
    activeProviderName: String,
    activeModel: String,
    activeConfigured: Boolean,
    visionSelection: Boolean = false,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    refreshing: Boolean,
    refreshStatusProvider: String?,
    refreshStatus: String,
    onCancelRefresh: () -> Unit,
    onRefreshActive: () -> Unit,
    onRefreshProvider: (String, ProviderProfile?) -> Unit,
    onEditProvider: (String) -> Unit,
    onAddCustom: () -> Unit,
    onSelectModel: (String, String) -> Unit,
) {
    val palette = schemeBColors()
    val options = remember(searchQuery, credentials) { searchProviderModels(searchQuery, credentials) }

    // Collapsed / Trigger header
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onToggleExpand),
        shape = RoundedCornerShape(14.dp),
        color = palette.surfaceSubtle,
        border = BorderStroke(1.dp, if (expanded) palette.accentIrisBorder else palette.borderHairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (activeModel.isNotBlank()) "$activeProviderName · $activeModel"
                    else stringResource(R.string.settings_tap_to_pick_model),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(if (activeConfigured) R.string.status_configured else R.string.status_key_required),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (activeConfigured) palette.semanticSuccess else palette.semanticWarning,
                )
            }
            SchemeBChevronDownIcon(tint = palette.accentIris, size = 18.dp, expanded = expanded)
        }
    }

    if (expanded) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text(stringResource(R.string.picker_search_label)) },
                )
                SchemeBSecondaryButton(
                    text = stringResource(if (refreshing) R.string.action_cancel else R.string.ui_b_model_text_refresh_btn),
                    irisTint = true,
                    enabled = activeConfigured || refreshing,
                    onClick = { if (refreshing) onCancelRefresh() else onRefreshActive() },
                )
            }

            Text(
                text = stringResource(R.string.ui_b_model_text_providers_supported),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
            )

            if (options.isEmpty()) {
                Text(
                    text = stringResource(R.string.picker_no_matches),
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.inkSecondary,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    options.groupBy { it.providerId }.forEach { (providerId, group) ->
                        val profile = editableProvider(credentials, providerId)
                        val configured = group.first().configured
                        val supportsDirectory = profile == null || modelDiscoveryProtocol(profile) != null
                        val rawName = group.first().providerName
                        val heading = if (PROVIDER_PRESETS.any { it.id == providerId }) runtimeMessage(rawName) else rawName

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = heading,
                                style = MaterialTheme.typography.labelLarge,
                                color = palette.accentIris,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { onEditProvider(providerId) },
                                enabled = !refreshing,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.action_settings_manual_id))
                            }
                            if (supportsDirectory) {
                                TextButton(
                                    onClick = { onRefreshProvider(providerId, profile) },
                                    enabled = configured && !refreshing,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.ui_b_model_text_refresh_btn))
                                }
                            }
                        }

                        if (!supportsDirectory) {
                            Text(
                                text = stringResource(R.string.picker_manual_id_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkMuted,
                            )
                        }
                        if (refreshStatusProvider == providerId && refreshStatus.isNotBlank()) {
                            Text(
                                text = refreshStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.accentIris,
                            )
                        }

                        group.forEach { option ->
                            val selectedProviderId = if (visionSelection)
                                credentials.visionProviderId.ifBlank { credentials.activeProviderId }
                            else credentials.activeProviderId
                            val selectedCustomProviderId = if (visionSelection)
                                credentials.visionCustomProviderId.ifBlank { credentials.activeCustomProviderId }
                            else credentials.activeCustomProviderId
                            val selectedModel = if (visionSelection) credentials.visionModel
                                .ifBlank { if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.model
                                    else credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }?.selectedModel.orEmpty() }
                            else if (credentials.activeProviderId == DEEPSEEK_PROVIDER_ID) credentials.model
                                else credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }?.selectedModel.orEmpty()
                            val selected = if (option.providerId == DEEPSEEK_PROVIDER_ID) {
                                selectedProviderId == DEEPSEEK_PROVIDER_ID && selectedModel == option.model
                            } else {
                                selectedProviderId == CUSTOM_PROVIDER_ID && selectedCustomProviderId == option.providerId &&
                                    selectedModel == option.model
                            }
                            val sourceLabel = stringResource(
                                when {
                                    option.directory -> R.string.picker_source_directory
                                    option.preset -> R.string.picker_source_preset
                                    else -> R.string.picker_source_manual
                                },
                            )
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = !refreshing) {
                                        onSelectModel(option.providerId, option.model)
                                    },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) palette.accentIrisSoft else palette.surfaceCard,
                                border = BorderStroke(1.dp, if (selected) palette.accentIrisBorder else palette.borderHairline),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 50.dp)
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = option.model,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = palette.inkPrimary,
                                        )
                                        Text(
                                            text = if (option.configured) sourceLabel
                                            else "$sourceLabel · ${stringResource(R.string.status_key_required)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.inkSecondary,
                                        )
                                    }
                                    if (selected) {
                                        SchemeBCheckIcon(tint = palette.accentIris, size = 16.dp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SchemeBSecondaryButton(
                text = stringResource(R.string.ui_b_model_text_manual_add),
                enabled = !refreshing,
                onClick = onAddCustom,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.picker_refresh_note),
                style = MaterialTheme.typography.bodySmall,
                color = palette.inkMuted,
            )
        }
    }
}

@Composable
private fun SchemeBProviderEditorDialog(
    profile: ProviderProfile,
    includeVisionDeclaration: Boolean,
    onDismiss: () -> Unit,
    onSave: (ProviderProfile) -> Unit,
) {
    val palette = schemeBColors()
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
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.editor_key_storage_hint, draft.selectedModel),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
                SchemeBEditorField("API Key", draft.apiKey, secret = true) { draft = draft.copy(apiKey = it) }
                if (draft.protocol == ProviderProtocol.ANTHROPIC_MESSAGES) {
                    Text(
                        text = stringResource(R.string.editor_anthropic_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                }
                if (draft.protocol == ProviderProtocol.GEMINI_GENERATE_CONTENT) {
                    Text(
                        text = stringResource(R.string.editor_gemini_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                }
                if (includeVisionDeclaration) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { draft = draft.copy(supportsImages = !draft.supportsImages) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = draft.supportsImages,
                            onCheckedChange = { draft = draft.copy(supportsImages = it) },
                        )
                        Column {
                            Text(stringResource(R.string.editor_supports_images))
                            Text(
                                text = stringResource(R.string.ui_b_model_vision_declare_honest),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.semanticWarning,
                            )
                        }
                    }
                }
                TextButton(
                    onClick = { advanced = !advanced },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(if (advanced) R.string.action_hide_advanced_settings else R.string.action_show_advanced_settings))
                }
                if (advanced) {
                    if (preset == null) {
                        SchemeBEditorField(stringResource(R.string.label_provider_name), draft.name) {
                            draft = draft.copy(name = it)
                        }
                    }
                    SchemeBEditorField("HTTPS Base URL", draft.baseUrl) {
                        if (schemeBProviderOrigin(draft.baseUrl) != schemeBProviderOrigin(it) && draft.apiKey.isNotEmpty()) {
                            draft = draft.copy(baseUrl = it, apiKey = "")
                            error = context.getString(R.string.error_origin_changed_reenter_key)
                        } else {
                            draft = draft.copy(baseUrl = it)
                        }
                    }
                    SchemeBEditorField(stringResource(R.string.label_current_model_id), draft.selectedModel) {
                        draft = draft.copy(
                            selectedModel = it,
                            supportsImages = draft.supportsImages && it == draft.selectedModel,
                        )
                    }
                    SchemeBEditorField(stringResource(R.string.label_manual_model_ids), modelsText, multiline = true) {
                        modelsText = it
                    }
                    preset?.modelHint?.takeIf(String::isNotBlank)?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = palette.inkSecondary)
                    }
                }
                if (error.isNotBlank()) {
                    Text(runtimeMessage(error), color = palette.semanticDangerInk, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    val selected = draft.selectedModel.trim()
                    val manualModels = (modelsText.lineSequence().map(String::trim).filter(String::isNotBlank).toList() +
                        listOfNotNull(selected.takeIf { it != profile.selectedModel })).distinct()
                    val updated = draft.copy(
                        name = draft.name.trim(),
                        baseUrl = draft.baseUrl.trim(),
                        selectedModel = selected,
                        manualModels = manualModels,
                    )
                    val validUrl = runCatching {
                        when (updated.protocol) {
                            ProviderProtocol.ANTHROPIC_MESSAGES -> normalizeAnthropicMessagesUrl(updated.baseUrl)
                            ProviderProtocol.GEMINI_GENERATE_CONTENT -> normalizeGeminiGenerateContentUrl(
                                updated.baseUrl, updated.selectedModel, streaming = true,
                            )
                            ProviderProtocol.OPENAI_COMPATIBLE -> normalizeChatCompletionsUrl(updated.baseUrl)
                            ProviderProtocol.UNKNOWN -> throw IllegalArgumentException(context.getString(R.string.error_unknown_protocol))
                        }
                    }.isSuccess
                    if (!validUrl || updated.baseUrl.contains(QWEN_WORKSPACE_PLACEHOLDER, true) ||
                        schemeBProviderOrigin(updated.baseUrl)?.first == "api.example.com"
                    ) {
                        error = context.getString(R.string.error_invalid_https_base_url)
                    } else if (updated.name.isBlank() || updated.apiKey.isBlank() || updated.selectedModel.isBlank()) {
                        error = context.getString(R.string.error_incomplete_provider_fields)
                    } else if ((manualModels - profile.manualModels.toSet()).any { !isDirectoryModelId(it) } ||
                        (selected != profile.selectedModel && !isDirectoryModelId(selected))
                    ) {
                        error = context.getString(R.string.error_invalid_model_id)
                    } else {
                        onSave(updated.copy(models = availableProviderModels(updated)))
                    }
                },
            ) {
                Text(stringResource(R.string.action_save_provider))
            }
        },
        dismissButton = {
            TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun SchemeBDeepSeekEditorDialog(
    credentials: Credentials,
    includeVisionDeclaration: Boolean,
    visionDomain: Boolean,
    onDismiss: () -> Unit,
    onSave: (Credentials) -> Unit,
) {
    val palette = schemeBColors()
    var key by remember { mutableStateOf(credentials.deepSeekKey) }
    val currentModel = if (visionDomain) credentials.visionModel.ifBlank { credentials.model } else credentials.model
    var model by remember { mutableStateOf(currentModel) }
    var supportsImages by remember {
        mutableStateOf((if (visionDomain) credentials.visionSupportsImages else credentials.deepSeekSupportsImages) &&
            supportsDeepSeekVision(currentModel))
    }
    var error by remember { mutableStateOf("") }
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.editor_configure_deepseek_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SchemeBEditorField("API Key", key, secret = true) { key = it }
                SchemeBEditorField(stringResource(R.string.label_model_id), model) {
                    if (it.trim() != model.trim()) supportsImages = false
                    model = it
                }
                if (includeVisionDeclaration) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(enabled = supportsDeepSeekVision(model)) {
                                supportsImages = !supportsImages
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = supportsImages,
                            enabled = supportsDeepSeekVision(model),
                            onCheckedChange = { supportsImages = it },
                        )
                        Column {
                            Text(stringResource(R.string.editor_supports_images))
                            Text(
                                text = stringResource(
                                    if (supportsDeepSeekVision(model)) R.string.ui_b_model_vision_declare_honest
                                    else R.string.editor_deepseek_vision_unsupported,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.inkSecondary,
                            )
                        }
                    }
                }
                if (error.isNotBlank()) {
                    Text(runtimeMessage(error), color = palette.semanticDangerInk, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    if (key.isBlank() || model.isBlank()) {
                        error = context.getString(R.string.error_deepseek_key_model_required)
                    } else if (model.trim() != currentModel && !isDirectoryModelId(model.trim())) {
                        error = context.getString(R.string.error_invalid_model_id)
                    } else {
                        onSave(if (visionDomain) credentials.copy(
                            deepSeekKey = key.trim(),
                            visionProviderId = DEEPSEEK_PROVIDER_ID,
                            visionCustomProviderId = "",
                            visionModel = model.trim(),
                            visionSupportsImages = supportsImages && supportsDeepSeekVision(model),
                        ) else credentials.copy(
                            deepSeekKey = key.trim(),
                            model = model.trim(),
                            deepSeekSupportsImages = supportsImages && supportsDeepSeekVision(model),
                        ))
                    }
                },
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun SchemeBSpeechEditorDialog(
    credentials: Credentials,
    onDismiss: () -> Unit,
    onSave: (Credentials) -> Unit,
) {
    var draft by remember { mutableStateOf(credentials) }
    val providerId = draft.speechProviderId
    val title = when (providerId) {
        DOUBAO_ASR_ID -> R.string.editor_configure_doubao_asr_title
        QWEN_ASR_ID -> R.string.editor_configure_qwen_asr_title
        FUN_ASR_ID -> R.string.editor_configure_fun_asr_title
        TENCENT_ASR_ID -> R.string.editor_configure_tencent_asr_title
        else -> R.string.editor_configure_deepseek_asr_title
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (providerId) {
                    DOUBAO_ASR_ID -> {
                        SchemeBEditorField("App ID", draft.doubaoAppId) { draft = draft.copy(doubaoAppId = it) }
                        SchemeBEditorField("Access Token", draft.doubaoToken, secret = true) { draft = draft.copy(doubaoToken = it) }
                        SchemeBEditorField("Resource ID", draft.doubaoResource) { draft = draft.copy(doubaoResource = it) }
                    }
                    QWEN_ASR_ID -> {
                        SchemeBEditorField(stringResource(R.string.settings_qwen_asr_key_label), draft.dashScopeAsrKey, secret = true) {
                            draft = draft.copy(dashScopeAsrKey = it)
                        }
                        SchemeBEditorField(stringResource(R.string.settings_qwen_asr_endpoint_label), draft.dashScopeAsrEndpoint) {
                            draft = draft.copy(dashScopeAsrEndpoint = it)
                        }
                    }
                    FUN_ASR_ID -> {
                        SchemeBEditorField(stringResource(R.string.settings_qwen_asr_key_label), draft.dashScopeAsrKey, secret = true) {
                            draft = draft.copy(dashScopeAsrKey = it)
                        }
                        SchemeBEditorField(stringResource(R.string.settings_fun_asr_endpoint_label), draft.dashScopeFunAsrEndpoint) {
                            draft = draft.copy(dashScopeFunAsrEndpoint = it)
                        }
                    }
                    TENCENT_ASR_ID -> {
                        SchemeBEditorField(stringResource(R.string.settings_tencent_asr_app_id_label), draft.tencentAsrAppId) {
                            draft = draft.copy(tencentAsrAppId = it)
                        }
                        SchemeBEditorField(stringResource(R.string.settings_tencent_asr_secret_id_label), draft.tencentAsrSecretId) {
                            draft = draft.copy(tencentAsrSecretId = it)
                        }
                        SchemeBEditorField(stringResource(R.string.settings_tencent_asr_secret_key_label), draft.tencentAsrSecretKey, secret = true) {
                            draft = draft.copy(tencentAsrSecretKey = it)
                        }
                        SchemeBEditorField(stringResource(R.string.settings_tencent_asr_engine_model_label), draft.tencentAsrEngineModel) {
                            draft = draft.copy(tencentAsrEngineModel = it)
                        }
                    }
                    else -> {
                        SchemeBEditorField("DeepSeek ASR Key", draft.deepSeekAsrKey, secret = true) {
                            draft = draft.copy(deepSeekAsrKey = it)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = { onSave(draft) }) {
                Text(stringResource(R.string.action_save_asr_credentials))
            }
        },
        dismissButton = {
            TextButton(modifier = Modifier.heightIn(min = 48.dp), onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun SchemeBEditorField(
    label: String,
    value: String,
    secret: Boolean = false,
    multiline: Boolean = false,
    update: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = update,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    )
}

private fun schemeBProviderOrigin(url: String): Pair<String, Int>? = runCatching { URI(url.trim()) }.getOrNull()
    ?.takeIf { it.scheme.equals("https", true) }
    ?.let { uri -> uri.host?.lowercase()?.let { it to if (uri.port < 0) 443 else uri.port } }
