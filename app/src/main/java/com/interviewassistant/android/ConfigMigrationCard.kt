package com.interviewassistant.android

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class PendingConfigExport(
    val passphrase: String,
    val includeSecrets: Boolean,
) {
    override fun toString(): String =
        "PendingConfigExport(includeSecrets=$includeSecrets, passphrase=[REDACTED])"
}

/**
 * User-initiated cross-device encrypted configuration export/import card.
 * Passphrases and decrypted payloads stay in memory only; exported files contain ciphertext.
 */
@Composable
internal fun ConfigMigrationCard(
    interview: InterviewViewModel,
    onImported: (Credentials) -> Unit,
) {
    val palette = schemeBColors()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportPassphrase by remember { mutableStateOf("") }
    var exportConfirm by remember { mutableStateOf("") }
    var includeSecrets by remember { mutableStateOf(false) }
    var importPassphrase by remember { mutableStateOf("") }
    var pendingExport by remember { mutableStateOf<PendingConfigExport?>(null) }
    var pendingImport by remember { mutableStateOf<ConfigMigrationImport?>(null) }
    val importSession = remember { ConfigMigrationImportSession() }
    var previewError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }

    fun errorMessage(failure: Throwable): String = context.getString(configMigrationErrorResource(failure))

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val request = pendingExport
        pendingExport = null
        if (uri == null || request == null) {
            feedback = context.getString(R.string.config_migration_export_cancelled)
            return@rememberLauncherForActivityResult
        }
        busy = true
        error = ""
        feedback = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val envelope = EncryptedConfigMigration.createEnvelope(
                        credentials = interview.credentials(),
                        passphrase = request.passphrase,
                        includeSecrets = request.includeSecrets,
                        appVersion = BuildConfig.VERSION_NAME,
                    )
                    val output = context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw ConfigMigrationException(ConfigMigrationError.IO_FAILURE)
                    output.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
                }
            }
            busy = false
            result.fold(
                onSuccess = {
                    exportPassphrase = ""
                    exportConfirm = ""
                    includeSecrets = false
                    feedback = context.getString(R.string.config_migration_export_success)
                },
                onFailure = { failure ->
                    if (failure is CancellationException) throw failure
                    error = context.getString(R.string.config_migration_export_failed)
                },
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) {
            feedback = context.getString(R.string.config_migration_import_cancelled)
            return@rememberLauncherForActivityResult
        }
        val passphrase = importPassphrase
        if (passphrase.length < CONFIG_MIGRATION_MIN_PASSPHRASE_CHARS) {
            error = context.getString(R.string.config_migration_error_passphrase_too_short)
            return@rememberLauncherForActivityResult
        }
        importSession.cancel()
        pendingImport = null
        previewError = ""
        busy = true
        error = ""
        feedback = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = context.contentResolver.openInputStream(uri)?.use { input ->
                        readConfigMigrationText(input)
                    } ?: throw ConfigMigrationException(ConfigMigrationError.IO_FAILURE)
                    importSession.prepare(text, passphrase)
                }
            }
            busy = false
            result.fold(
                onSuccess = { plan -> pendingImport = plan },
                onFailure = { failure ->
                    if (failure is CancellationException) throw failure
                    importSession.cancel()
                    pendingImport = null
                    error = errorMessage(failure)
                },
            )
        }
    }

    fun startExport() {
        error = ""
        feedback = ""
        when {
            exportPassphrase.length < CONFIG_MIGRATION_MIN_PASSPHRASE_CHARS ->
                error = context.getString(R.string.config_migration_error_passphrase_too_short)
            exportPassphrase != exportConfirm ->
                error = context.getString(R.string.config_migration_error_passphrase_mismatch)
            else -> {
                pendingExport = PendingConfigExport(exportPassphrase, includeSecrets)
                exportLauncher.launch(suggestConfigMigrationFileName())
            }
        }
    }

    fun startImport() {
        error = ""
        feedback = ""
        previewError = ""
        if (importPassphrase.length < CONFIG_MIGRATION_MIN_PASSPHRASE_CHARS) {
            error = context.getString(R.string.config_migration_error_passphrase_too_short)
            return
        }
        importSession.cancel()
        pendingImport = null
        importLauncher.launch(arrayOf("*/*"))
    }

    SchemeBCollapsibleCard(
        title = stringResource(R.string.config_migration_title),
        subtitle = stringResource(R.string.config_migration_collapsed_hint),
        expanded = expanded,
        onToggle = { expanded = !expanded },
    ) {
        Text(
            text = stringResource(R.string.config_migration_scope_note),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        Text(
            text = stringResource(R.string.config_migration_export_heading),
            style = MaterialTheme.typography.labelLarge,
            color = palette.inkPrimary,
        )
        Text(
            text = stringResource(R.string.config_migration_export_saved_note),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
        OutlinedTextField(
            value = exportPassphrase,
            onValueChange = { exportPassphrase = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.config_migration_passphrase_label)) },
            visualTransformation = PasswordVisualTransformation(),
        )
        OutlinedTextField(
            value = exportConfirm,
            onValueChange = { exportConfirm = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.config_migration_passphrase_confirm_label)) },
            visualTransformation = PasswordVisualTransformation(),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = !busy) { includeSecrets = !includeSecrets }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = includeSecrets,
                enabled = !busy,
                onCheckedChange = { includeSecrets = it },
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.config_migration_include_secrets_label),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.inkPrimary,
                )
                Text(
                    text = stringResource(R.string.config_migration_include_secrets_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkSecondary,
                )
            }
        }
        SchemeBSecondaryButton(
            text = stringResource(R.string.config_migration_export_action),
            enabled = !busy,
            onClick = { startExport() },
            modifier = Modifier.fillMaxWidth(),
        )
        HorizontalDivider(color = palette.borderHairline)
        Text(
            text = stringResource(R.string.config_migration_import_heading),
            style = MaterialTheme.typography.labelLarge,
            color = palette.inkPrimary,
        )
        OutlinedTextField(
            value = importPassphrase,
            onValueChange = { importPassphrase = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = !busy,
            label = { Text(stringResource(R.string.config_migration_import_passphrase_label)) },
            visualTransformation = PasswordVisualTransformation(),
        )
        SchemeBSecondaryButton(
            text = stringResource(R.string.config_migration_import_action),
            enabled = !busy,
            onClick = { startImport() },
            modifier = Modifier.fillMaxWidth(),
        )
        if (feedback.isNotBlank()) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticSuccess,
            )
        }
        if (error.isNotBlank()) {
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = palette.semanticDangerInk,
            )
        }
        Text(
            text = stringResource(R.string.config_migration_no_plaintext_note),
            style = MaterialTheme.typography.bodySmall,
            color = palette.inkSecondary,
        )
    }

    pendingImport?.let { plan ->
        val preview = plan.preview
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    importSession.cancel()
                    pendingImport = null
                    previewError = ""
                    feedback = context.getString(R.string.config_migration_import_cancelled)
                }
            },
            title = { Text(stringResource(R.string.config_migration_preview_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(
                            R.string.config_migration_preview_source,
                            formatMigrationTime(preview.exportedAtEpochMs),
                            preview.appVersion.ifBlank { "—" },
                        ),
                    )
                    Text(
                        text = stringResource(
                            R.string.config_migration_preview_secrets,
                            stringResource(
                                if (preview.includesSecrets) R.string.config_migration_secrets_included
                                else R.string.config_migration_secrets_excluded,
                            ),
                        ),
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (!preview.includesSecrets) {
                        Text(
                            text = stringResource(R.string.config_migration_keep_target_secrets_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Text(
                        stringResource(
                            R.string.config_migration_preview_text,
                            preview.textProviderName.ifBlank { "—" },
                            preview.activeTextModel.ifBlank { "—" },
                        ),
                    )
                    Text(stringResource(R.string.config_migration_preview_providers, preview.customProviderCount))
                    if (preview.providerNames.isNotEmpty()) {
                        Text(
                            stringResource(
                                R.string.config_migration_preview_provider_names,
                                preview.providerNames.joinToString(" · "),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.inkSecondary,
                        )
                    }
                    Text(stringResource(R.string.config_migration_preview_vision, preview.visionModel.ifBlank { "—" }))
                    Text(
                        stringResource(
                            R.string.config_migration_preview_speech,
                            speechPreviewLabel(preview.speechProviderId),
                            routePreviewLabel(preview.speechRouteMode),
                            languagePreviewLabel(preview.offlineAsrLanguage),
                        ),
                    )
                    Text(
                        text = stringResource(R.string.config_migration_preview_exclusions),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.inkSecondary,
                    )
                    if (previewError.isNotBlank()) {
                        Text(
                            text = previewError,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.semanticDangerInk,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        previewError = ""
                        when (val result = importSession.confirm(
                            loadExisting = { interview.loadCredentialsForMigration() },
                            save = { merged -> interview.saveCredentials(merged) },
                        )) {
                            is ConfigMigrationApplyResult.Applied -> {
                                pendingImport = null
                                importPassphrase = ""
                                feedback = context.getString(R.string.config_migration_import_success)
                                error = ""
                                onImported(result.credentials)
                            }
                            ConfigMigrationApplyResult.ExistingConfigUnreadable -> {
                                previewError = context.getString(
                                    R.string.config_migration_error_existing_config_unreadable,
                                )
                            }
                            ConfigMigrationApplyResult.NoPendingImport,
                            ConfigMigrationApplyResult.Failed -> {
                                previewError = context.getString(R.string.config_migration_import_failed)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.config_migration_preview_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        importSession.cancel()
                        pendingImport = null
                        previewError = ""
                        feedback = context.getString(R.string.config_migration_import_cancelled)
                    },
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

private fun configMigrationErrorResource(failure: Throwable): Int = when ((failure as? ConfigMigrationException)?.reason) {
    ConfigMigrationError.PASSPHRASE_TOO_SHORT -> R.string.config_migration_error_passphrase_too_short
    ConfigMigrationError.PASSPHRASE_MISMATCH -> R.string.config_migration_error_passphrase_mismatch
    ConfigMigrationError.INVALID_FORMAT -> R.string.config_migration_error_invalid_format
    ConfigMigrationError.UNSUPPORTED_VERSION -> R.string.config_migration_error_unsupported_version
    ConfigMigrationError.INVALID_KDF, ConfigMigrationError.INVALID_CIPHER ->
        R.string.config_migration_error_invalid_format
    ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED ->
        R.string.config_migration_error_wrong_passphrase_or_tampered
    ConfigMigrationError.INVALID_PAYLOAD, ConfigMigrationError.INVALID_CREDENTIALS ->
        R.string.config_migration_error_invalid_payload
    ConfigMigrationError.FILE_TOO_LARGE -> R.string.config_migration_error_file_too_large
    ConfigMigrationError.IO_FAILURE, null -> R.string.config_migration_error_io
}

private fun formatMigrationTime(epochMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(epochMs))

@Composable
private fun speechPreviewLabel(providerId: String): String = when (providerId) {
    LOCAL_ASR_ID -> stringResource(R.string.asr_option_local)
    DOUBAO_ASR_ID -> stringResource(R.string.asr_option_doubao)
    QWEN_ASR_ID -> stringResource(R.string.asr_option_qwen)
    FUN_ASR_ID -> stringResource(R.string.asr_option_fun)
    TENCENT_ASR_ID -> stringResource(R.string.asr_option_tencent)
    else -> stringResource(R.string.config_migration_speech_deepseek)
}

@Composable
private fun routePreviewLabel(wire: String): String = when (SpeechRouteMode.parse(wire)) {
    SpeechRouteMode.LOCAL_ONLY -> stringResource(R.string.speech_route_local)
    SpeechRouteMode.ONLINE_ONLY -> stringResource(R.string.speech_route_online)
    SpeechRouteMode.SMART_HYBRID -> stringResource(R.string.speech_route_smart)
    SpeechRouteMode.DUAL_COMPARE -> stringResource(R.string.speech_route_dual)
    null -> wire
}

@Composable
private fun languagePreviewLabel(code: String): String = when (code) {
    "zh" -> stringResource(R.string.asr_lang_zh)
    "en" -> stringResource(R.string.asr_lang_en)
    "ja" -> stringResource(R.string.asr_lang_ja)
    "ko" -> stringResource(R.string.asr_lang_ko)
    "yue" -> stringResource(R.string.asr_lang_yue)
    else -> stringResource(R.string.asr_lang_auto)
}
