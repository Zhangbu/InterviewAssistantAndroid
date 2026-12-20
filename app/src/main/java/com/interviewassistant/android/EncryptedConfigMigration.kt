package com.interviewassistant.android

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val CONFIG_MIGRATION_ENVELOPE_FORMAT = "interview-assistant.encrypted-config"
internal const val CONFIG_MIGRATION_PAYLOAD_FORMAT = "interview-assistant.config-payload"
internal const val CONFIG_MIGRATION_VERSION = 1
internal const val CONFIG_MIGRATION_KDF_ALGORITHM = "PBKDF2-HMAC-SHA256"
internal const val CONFIG_MIGRATION_CIPHER_ALGORITHM = "AES-256-GCM"
internal const val CONFIG_MIGRATION_DEFAULT_ITERATIONS = 210_000
internal const val CONFIG_MIGRATION_MIN_ITERATIONS = 100_000
internal const val CONFIG_MIGRATION_MAX_ITERATIONS = 1_000_000
internal const val CONFIG_MIGRATION_SALT_BYTES = 16
internal const val CONFIG_MIGRATION_NONCE_BYTES = 12
internal const val CONFIG_MIGRATION_TAG_BITS = 128
internal const val CONFIG_MIGRATION_MIN_PASSPHRASE_CHARS = 8
internal const val CONFIG_MIGRATION_MAX_FILE_BYTES = 256 * 1024

internal const val CONFIG_MIGRATION_MAX_SECRET_CHARS = 8192
internal const val CONFIG_MIGRATION_MAX_PROVIDERS = 100
internal const val CONFIG_MIGRATION_MAX_MODELS = 2000
internal const val CONFIG_MIGRATION_MAX_MANUAL_MODELS = 500
internal const val CONFIG_MIGRATION_MAX_DISCOVERED_MODELS = 1000
private val CONFIG_MIGRATION_ASR_LANGUAGES = setOf("auto", "zh", "en", "ko", "ja", "yue")

internal enum class ConfigMigrationError {
    PASSPHRASE_TOO_SHORT,
    PASSPHRASE_MISMATCH,
    INVALID_FORMAT,
    UNSUPPORTED_VERSION,
    INVALID_KDF,
    INVALID_CIPHER,
    WRONG_PASSPHRASE_OR_TAMPERED,
    INVALID_PAYLOAD,
    INVALID_CREDENTIALS,
    FILE_TOO_LARGE,
    IO_FAILURE,
}

internal class ConfigMigrationException(val reason: ConfigMigrationError) : Exception(reason.name)

internal data class ConfigMigrationPreview(
    val exportedAtEpochMs: Long,
    val appVersion: String,
    val includesSecrets: Boolean,
    val textProviderName: String,
    val activeTextModel: String,
    val customProviderCount: Int,
    val providerNames: List<String>,
    val visionModel: String,
    val speechRouteMode: String,
    val speechProviderId: String,
    val offlineAsrLanguage: String,
) {
    override fun toString(): String =
        "ConfigMigrationPreview(exportedAtEpochMs=$exportedAtEpochMs, appVersion=$appVersion, " +
            "includesSecrets=$includesSecrets, textProviderName=$textProviderName, activeTextModel=$activeTextModel, " +
            "customProviderCount=$customProviderCount, visionModel=$visionModel, speechRouteMode=$speechRouteMode, " +
            "speechProviderId=$speechProviderId, offlineAsrLanguage=$offlineAsrLanguage)"
}

internal data class ConfigMigrationImport(
    val preview: ConfigMigrationPreview,
    val exportedCredentials: Credentials,
    val includesSecrets: Boolean,
) {
    fun mergeInto(existing: Credentials): Credentials =
        mergeImportedCredentials(existing, exportedCredentials, includesSecrets)

    override fun toString(): String =
        "ConfigMigrationImport(preview=$preview, includesSecrets=$includesSecrets, exportedCredentials=[REDACTED])"
}

/**
 * Decrypts, validates and previews an encrypted configuration file without touching any app state.
 * The caller must obtain explicit user confirmation before calling [ConfigMigrationImport.mergeInto]
 * and persisting the result through [CredentialStore].
 */
internal object EncryptedConfigMigration {
    fun createEnvelope(
        credentials: Credentials,
        passphrase: String,
        includeSecrets: Boolean,
        appVersion: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        iterations: Int = CONFIG_MIGRATION_DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): String {
        validatePassphrase(passphrase)
        validateIterations(iterations)
        if (nowEpochMs < 0) throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        val exported = if (includeSecrets) credentials else withoutSecrets(credentials)
        val payload = JSONObject()
            .put("format", CONFIG_MIGRATION_PAYLOAD_FORMAT)
            .put("version", CONFIG_MIGRATION_VERSION)
            .put("exportedAtEpochMs", nowEpochMs)
            .put("appVersion", appVersion.take(64))
            .put("includesSecrets", includeSecrets)
            .put("credentials", credentialsToJson(exported))
        return sealPayload(payload.toString(), passphrase, iterations, random)
    }

    /**
     * Seals an arbitrary UTF-8 payload into the versioned encrypted envelope. Exposed internally so
     * payload/version validation can be tested without weakening the public export path.
     */
    fun sealPayload(
        payloadText: String,
        passphrase: String,
        iterations: Int = CONFIG_MIGRATION_DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): String {
        validatePassphrase(passphrase)
        validateIterations(iterations)
        val plaintext = payloadText.toByteArray(Charsets.UTF_8)
        if (plaintext.size > CONFIG_MIGRATION_MAX_FILE_BYTES) {
            throw ConfigMigrationException(ConfigMigrationError.FILE_TOO_LARGE)
        }
        val salt = ByteArray(CONFIG_MIGRATION_SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(CONFIG_MIGRATION_NONCE_BYTES).also(random::nextBytes)
        val saltEncoded = Base64.getEncoder().encodeToString(salt)
        val nonceEncoded = Base64.getEncoder().encodeToString(nonce)
        val header = envelopeHeader(
            format = CONFIG_MIGRATION_ENVELOPE_FORMAT,
            version = CONFIG_MIGRATION_VERSION,
            kdfAlgorithm = CONFIG_MIGRATION_KDF_ALGORITHM,
            iterations = iterations,
            saltEncoded = saltEncoded,
            cipherAlgorithm = CONFIG_MIGRATION_CIPHER_ALGORITHM,
            nonceEncoded = nonceEncoded,
        )
        val key = deriveKey(passphrase, salt, iterations)
        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(CONFIG_MIGRATION_TAG_BITS, nonce),
            )
            cipher.updateAAD(header.toByteArray(Charsets.UTF_8))
            cipher.doFinal(plaintext)
        } catch (failure: GeneralSecurityException) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        } finally {
            key.fill(0)
        }
        val envelope = JSONObject()
            .put("format", CONFIG_MIGRATION_ENVELOPE_FORMAT)
            .put("version", CONFIG_MIGRATION_VERSION)
            .put(
                "kdf",
                JSONObject()
                    .put("algorithm", CONFIG_MIGRATION_KDF_ALGORITHM)
                    .put("iterations", iterations)
                    .put("salt", saltEncoded),
            )
            .put(
                "cipher",
                JSONObject()
                    .put("algorithm", CONFIG_MIGRATION_CIPHER_ALGORITHM)
                    .put("nonce", nonceEncoded)
                    .put("ciphertext", Base64.getEncoder().encodeToString(ciphertext)),
            )
            .toString(2)
        if (envelope.toByteArray(Charsets.UTF_8).size > CONFIG_MIGRATION_MAX_FILE_BYTES) {
            throw ConfigMigrationException(ConfigMigrationError.FILE_TOO_LARGE)
        }
        return envelope
    }

    fun readEnvelope(envelopeText: String, passphrase: String): ConfigMigrationImport {
        validatePassphrase(passphrase)
        if (envelopeText.length > CONFIG_MIGRATION_MAX_FILE_BYTES ||
            envelopeText.toByteArray(Charsets.UTF_8).size > CONFIG_MIGRATION_MAX_FILE_BYTES
        ) {
            throw ConfigMigrationException(ConfigMigrationError.FILE_TOO_LARGE)
        }
        val root = try {
            JSONObject(envelopeText)
        } catch (_: Exception) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_FORMAT)
        }
        val format = requireString(root, "format", ConfigMigrationError.INVALID_FORMAT)
        if (format != CONFIG_MIGRATION_ENVELOPE_FORMAT) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_FORMAT)
        }
        val version = requireInt(root, "version", ConfigMigrationError.INVALID_FORMAT)
        if (version != CONFIG_MIGRATION_VERSION) {
            throw ConfigMigrationException(ConfigMigrationError.UNSUPPORTED_VERSION)
        }
        val kdf = root.optJSONObject("kdf")
            ?: throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        val kdfAlgorithm = requireString(kdf, "algorithm", ConfigMigrationError.INVALID_KDF)
        if (kdfAlgorithm != CONFIG_MIGRATION_KDF_ALGORITHM) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        }
        val iterations = requireInt(kdf, "iterations", ConfigMigrationError.INVALID_KDF)
        if (iterations !in CONFIG_MIGRATION_MIN_ITERATIONS..CONFIG_MIGRATION_MAX_ITERATIONS) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        }
        val saltEncoded = requireString(kdf, "salt", ConfigMigrationError.INVALID_KDF)
        val salt = decodeBase64(saltEncoded)
        if (salt == null || salt.size != CONFIG_MIGRATION_SALT_BYTES) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        }

        val cipherObject = root.optJSONObject("cipher")
            ?: throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        val cipherAlgorithm = requireString(cipherObject, "algorithm", ConfigMigrationError.INVALID_CIPHER)
        if (cipherAlgorithm != CONFIG_MIGRATION_CIPHER_ALGORITHM) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        }
        val nonceEncoded = requireString(cipherObject, "nonce", ConfigMigrationError.INVALID_CIPHER)
        val nonce = decodeBase64(nonceEncoded)
        if (nonce == null || nonce.size != CONFIG_MIGRATION_NONCE_BYTES) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        }
        val ciphertextEncoded = requireString(cipherObject, "ciphertext", ConfigMigrationError.INVALID_CIPHER)
        val ciphertext = decodeBase64(ciphertextEncoded)
        if (ciphertext == null || ciphertext.size <= CONFIG_MIGRATION_TAG_BITS / 8) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        }

        val header = envelopeHeader(
            format = format,
            version = version,
            kdfAlgorithm = kdfAlgorithm,
            iterations = iterations,
            saltEncoded = saltEncoded,
            cipherAlgorithm = cipherAlgorithm,
            nonceEncoded = nonceEncoded,
        )
        val key = deriveKey(passphrase, salt, iterations)
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(CONFIG_MIGRATION_TAG_BITS, nonce),
            )
            cipher.updateAAD(header.toByteArray(Charsets.UTF_8))
            cipher.doFinal(ciphertext)
        } catch (_: BadPaddingException) {
            throw ConfigMigrationException(ConfigMigrationError.WRONG_PASSPHRASE_OR_TAMPERED)
        } catch (_: GeneralSecurityException) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_CIPHER)
        } finally {
            key.fill(0)
        }

        val payload = try {
            JSONObject(String(plaintext, Charsets.UTF_8))
        } catch (_: Exception) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        }
        val payloadFormat = requireString(payload, "format", ConfigMigrationError.INVALID_PAYLOAD)
        if (payloadFormat != CONFIG_MIGRATION_PAYLOAD_FORMAT) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        }
        val payloadVersion = requireInt(payload, "version", ConfigMigrationError.INVALID_PAYLOAD)
        if (payloadVersion != CONFIG_MIGRATION_VERSION) {
            throw ConfigMigrationException(ConfigMigrationError.UNSUPPORTED_VERSION)
        }
        val exportedAtEpochMs = requireLong(payload, "exportedAtEpochMs", ConfigMigrationError.INVALID_PAYLOAD)
        if (exportedAtEpochMs < 0) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        }
        val appVersion = requireString(payload, "appVersion", ConfigMigrationError.INVALID_PAYLOAD)
        if (appVersion.length > 64) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        }
        val includesSecrets = requireBoolean(payload, "includesSecrets", ConfigMigrationError.INVALID_PAYLOAD)
        val credentialsObject = payload.optJSONObject("credentials")
            ?: throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        val parsed = try {
            credentialsFromJson(credentialsObject)
        } catch (_: Exception) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_PAYLOAD)
        }
        validateImportedCredentials(parsed)
        val normalized = normalizeImportedCredentials(parsed)
        validateImportedCredentials(normalized)
        val exportedCredentials = if (includesSecrets) normalized else {
            withoutSecrets(normalized).also(::validateImportedCredentials)
        }
        val preview = previewOf(exportedCredentials, exportedAtEpochMs, appVersion, includesSecrets)
        return ConfigMigrationImport(preview, exportedCredentials, includesSecrets)
    }

    private fun envelopeHeader(
        format: String,
        version: Int,
        kdfAlgorithm: String,
        iterations: Int,
        saltEncoded: String,
        cipherAlgorithm: String,
        nonceEncoded: String,
    ): String = listOf(
        format,
        version.toString(),
        kdfAlgorithm,
        iterations.toString(),
        saltEncoded,
        cipherAlgorithm,
        nonceEncoded,
    ).joinToString("\n")

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (_: GeneralSecurityException) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        } finally {
            spec.clearPassword()
        }
    }

    private fun validatePassphrase(passphrase: String) {
        if (passphrase.length < CONFIG_MIGRATION_MIN_PASSPHRASE_CHARS) {
            throw ConfigMigrationException(ConfigMigrationError.PASSPHRASE_TOO_SHORT)
        }
    }

    private fun validateIterations(iterations: Int) {
        if (iterations !in CONFIG_MIGRATION_MIN_ITERATIONS..CONFIG_MIGRATION_MAX_ITERATIONS) {
            throw ConfigMigrationException(ConfigMigrationError.INVALID_KDF)
        }
    }

    private fun decodeBase64(value: String): ByteArray? = try {
        Base64.getDecoder().decode(value)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun requireString(obj: JSONObject, key: String, error: ConfigMigrationError): String {
        val value = obj.opt(key)
        if (value !is String) throw ConfigMigrationException(error)
        return value
    }

    private fun requireInt(obj: JSONObject, key: String, error: ConfigMigrationError): Int {
        val value = obj.opt(key)
        if (value !is Number) throw ConfigMigrationException(error)
        val doubleValue = value.toDouble()
        if (!doubleValue.isFinite() || doubleValue != doubleValue.toLong().toDouble()) {
            throw ConfigMigrationException(error)
        }
        val longValue = value.toLong()
        if (longValue < Int.MIN_VALUE || longValue > Int.MAX_VALUE) {
            throw ConfigMigrationException(error)
        }
        return longValue.toInt()
    }

    private fun requireLong(obj: JSONObject, key: String, error: ConfigMigrationError): Long {
        val value = obj.opt(key)
        if (value !is Number) throw ConfigMigrationException(error)
        val doubleValue = value.toDouble()
        if (!doubleValue.isFinite() || doubleValue != doubleValue.toLong().toDouble()) {
            throw ConfigMigrationException(error)
        }
        return value.toLong()
    }

    private fun requireBoolean(obj: JSONObject, key: String, error: ConfigMigrationError): Boolean {
        val value = obj.opt(key)
        if (value !is Boolean) throw ConfigMigrationException(error)
        return value
    }
}

internal sealed interface ConfigMigrationApplyResult {
    data class Applied(val credentials: Credentials) : ConfigMigrationApplyResult
    data object NoPendingImport : ConfigMigrationApplyResult
    data object ExistingConfigUnreadable : ConfigMigrationApplyResult
    data object Failed : ConfigMigrationApplyResult
}

/**
 * Keeps pending previews in memory only. Cancelling drops the decrypted copy, and confirmation only
 * commits through [save] after a complete merge, so failed or cancelled imports never mutate the
 * caller's existing configuration.
 */
internal class ConfigMigrationImportSession {
    var pending: ConfigMigrationImport? = null
        private set

    fun prepare(envelopeText: String, passphrase: String): ConfigMigrationImport {
        pending = null
        val plan = EncryptedConfigMigration.readEnvelope(envelopeText, passphrase)
        pending = plan
        return plan
    }

    fun cancel() {
        pending = null
    }

    fun confirm(existing: Credentials, save: (Credentials) -> Boolean): Boolean =
        confirm({ CredentialLoadResult.Loaded(existing) }, save) is ConfigMigrationApplyResult.Applied

    fun confirm(
        loadExisting: () -> CredentialLoadResult,
        save: (Credentials) -> Boolean,
    ): ConfigMigrationApplyResult {
        val plan = pending ?: return ConfigMigrationApplyResult.NoPendingImport
        val loaded = runCatching { loadExisting() }.getOrElse { CredentialLoadResult.Failed }
        val existing = when (loaded) {
            is CredentialLoadResult.Loaded -> loaded.credentials
            CredentialLoadResult.Empty -> Credentials()
            CredentialLoadResult.Failed -> return ConfigMigrationApplyResult.ExistingConfigUnreadable
        }
        val merged = runCatching { plan.mergeInto(existing) }.getOrNull()
            ?: return ConfigMigrationApplyResult.Failed
        val saved = runCatching { save(merged) }.getOrDefault(false)
        if (!saved) return ConfigMigrationApplyResult.Failed
        pending = null
        return ConfigMigrationApplyResult.Applied(merged)
    }
}

/**
 * Removes every API key, token and key-derived cache while preserving model, endpoint, route and
 * provider selection fields. Device keys, pairing identities, sessions and personal data are never
 * part of [Credentials] and are therefore excluded by construction.
 */
internal fun withoutSecrets(value: Credentials): Credentials = value.copy(
    deepSeekKey = "",
    deepSeekAsrKey = "",
    doubaoToken = "",
    dashScopeAsrKey = "",
    tencentAsrSecretId = "",
    tencentAsrSecretKey = "",
    deepSeekDiscoveredModels = emptyList(),
    deepSeekDiscoveryCacheKey = "",
    providers = value.providers.map { profile ->
        val manualModels = cleanModelList(profile.manualModels + profile.selectedModel)
        profile.copy(
            apiKey = "",
            models = manualModels,
            manualModels = manualModels,
            discoveredModels = emptyList(),
            discoveryCacheKey = "",
        )
    },
)

internal fun mergeImportedCredentials(
    existing: Credentials,
    imported: Credentials,
    includesSecrets: Boolean,
): Credentials {
    if (includesSecrets) return imported
    val existingProviders = existing.providers.associateBy { it.id }
    val providers = imported.providers.map { profile ->
        val previous = existingProviders[profile.id]
        val sameEndpoint = previous != null &&
            previous.baseUrl.trim() == profile.baseUrl.trim() &&
            previous.protocol == profile.protocol &&
            previous.unrecognizedProtocol == profile.unrecognizedProtocol
        val restored = profile.copy(
            apiKey = if (sameEndpoint) previous?.apiKey.orEmpty() else "",
            discoveredModels = if (sameEndpoint) previous?.discoveredModels.orEmpty() else emptyList(),
            discoveryCacheKey = if (sameEndpoint) previous?.discoveryCacheKey.orEmpty() else "",
        )
        restored.copy(models = availableProviderModels(restored))
    }
    return imported.copy(
        deepSeekKey = existing.deepSeekKey,
        deepSeekAsrKey = existing.deepSeekAsrKey,
        doubaoToken = existing.doubaoToken,
        dashScopeAsrKey = existing.dashScopeAsrKey,
        tencentAsrSecretId = existing.tencentAsrSecretId,
        tencentAsrSecretKey = existing.tencentAsrSecretKey,
        deepSeekDiscoveredModels = existing.deepSeekDiscoveredModels,
        deepSeekDiscoveryCacheKey = existing.deepSeekDiscoveryCacheKey,
        providers = providers,
    )
}

internal fun normalizeImportedCredentials(value: Credentials): Credentials {
    val providers = value.providers.map { profile ->
        val normalized = profile.copy(
            id = profile.id.trim(),
            name = profile.name.trim(),
            baseUrl = profile.baseUrl.trim(),
            apiKey = profile.apiKey.trim(),
            models = cleanModelList(profile.models),
            selectedModel = profile.selectedModel.trim(),
            manualModels = cleanModelList(profile.manualModels),
            discoveredModels = cleanModelList(profile.discoveredModels),
            discoveryCacheKey = profile.discoveryCacheKey.trim(),
            unrecognizedProtocol = profile.unrecognizedProtocol?.trim(),
        )
        normalized.copy(models = availableProviderModels(normalized))
    }
    val mode = SpeechRouteMode.parse(value.speechRouteMode)
    val normalized = value.copy(
        deepSeekKey = value.deepSeekKey.trim(),
        model = value.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL },
        doubaoAppId = value.doubaoAppId.trim(),
        doubaoToken = value.doubaoToken.trim(),
        doubaoResource = value.doubaoResource.trim(),
        dashScopeAsrKey = value.dashScopeAsrKey.trim(),
        dashScopeAsrEndpoint = value.dashScopeAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_REALTIME_URL },
        dashScopeFunAsrEndpoint = value.dashScopeFunAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_FUN_ASR_URL },
        tencentAsrAppId = value.tencentAsrAppId.trim(),
        tencentAsrSecretId = value.tencentAsrSecretId.trim(),
        tencentAsrSecretKey = value.tencentAsrSecretKey.trim(),
        tencentAsrEngineModel = value.tencentAsrEngineModel.trim(),
        providers = providers,
        activeCustomProviderId = value.activeCustomProviderId.trim(),
        deepSeekAsrKey = value.deepSeekAsrKey.trim(),
        offlineAsrLanguage = value.offlineAsrLanguage.takeIf { it in CONFIG_MIGRATION_ASR_LANGUAGES } ?: "auto",
        deepSeekDiscoveredModels = cleanModelList(value.deepSeekDiscoveredModels),
        deepSeekDiscoveryCacheKey = value.deepSeekDiscoveryCacheKey.trim(),
        visionProviderId = value.visionProviderId.trim(),
        visionCustomProviderId = value.visionCustomProviderId.trim(),
        speechRouteMode = mode?.wire.orEmpty(),
    )
    val speechProviderId = when (mode) {
        SpeechRouteMode.LOCAL_ONLY -> LOCAL_ASR_ID
        SpeechRouteMode.ONLINE_ONLY, SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE ->
            onlineSpeechProviderId(normalized)
        null -> normalized.speechProviderId.takeIf { it in setOf(DOUBAO_ASR_ID, QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID, LOCAL_ASR_ID) } ?: DEEPSEEK_ASR_ID
    }
    return normalized.copy(speechProviderId = speechProviderId)
}

private fun cleanModelList(values: List<String>): List<String> =
    values.map(String::trim).filter(String::isNotBlank).distinct()

internal fun validateImportedCredentials(value: Credentials) {
    fun invalid(): Nothing = throw ConfigMigrationException(ConfigMigrationError.INVALID_CREDENTIALS)
    fun checkText(text: String, max: Int, allowBlank: Boolean = false) {
        if (text.length > max || (!allowBlank && text.isBlank())) invalid()
    }
    fun checkModels(models: List<String>, max: Int, allowEmpty: Boolean) {
        if ((!allowEmpty && models.isEmpty()) || models.size > max ||
            models.any { it.isBlank() || it.length > 256 }
        ) invalid()
    }

    if (value.activeProviderId !in setOf(DEEPSEEK_PROVIDER_ID, CUSTOM_PROVIDER_ID)) invalid()
    if (value.speechProviderId !in setOf(DEEPSEEK_ASR_ID, DOUBAO_ASR_ID, QWEN_ASR_ID, FUN_ASR_ID, TENCENT_ASR_ID, LOCAL_ASR_ID)) invalid()
    if (value.speechRouteMode.isNotBlank() && SpeechRouteMode.parse(value.speechRouteMode) == null) invalid()
    if (value.offlineAsrLanguage !in CONFIG_MIGRATION_ASR_LANGUAGES) invalid()
    if (value.visionProviderId.isNotBlank() && value.visionProviderId !in setOf(DEEPSEEK_PROVIDER_ID, CUSTOM_PROVIDER_ID)) invalid()
    checkText(value.model, 256)
    checkText(value.deepSeekKey, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.deepSeekAsrKey, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.doubaoAppId, 256, allowBlank = true)
    checkText(value.doubaoToken, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.doubaoResource, 512, allowBlank = true)
    checkText(value.dashScopeAsrKey, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.dashScopeAsrEndpoint, 2048, allowBlank = true)
    checkText(value.dashScopeFunAsrEndpoint, 2048, allowBlank = true)
    checkText(value.tencentAsrAppId, 256, allowBlank = true)
    checkText(value.tencentAsrSecretId, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.tencentAsrSecretKey, CONFIG_MIGRATION_MAX_SECRET_CHARS, allowBlank = true)
    checkText(value.tencentAsrEngineModel, 128, allowBlank = true)
    checkModels(value.deepSeekDiscoveredModels, CONFIG_MIGRATION_MAX_DISCOVERED_MODELS, allowEmpty = true)
    checkText(value.deepSeekDiscoveryCacheKey, 512, allowBlank = true)
    if (value.providers.size > CONFIG_MIGRATION_MAX_PROVIDERS) invalid()
    val providerIds = HashSet<String>()
    value.providers.forEach { profile ->
        checkText(profile.id, 128)
        if (!providerIds.add(profile.id)) invalid()
        checkText(profile.name, 200)
        checkText(profile.baseUrl, 2048)
        checkText(profile.selectedModel, 256)
        checkModels(profile.models, CONFIG_MIGRATION_MAX_MODELS, allowEmpty = false)
        if (profile.selectedModel !in profile.models) invalid()
        checkModels(profile.manualModels, CONFIG_MIGRATION_MAX_MANUAL_MODELS, allowEmpty = true)
        checkModels(profile.discoveredModels, CONFIG_MIGRATION_MAX_DISCOVERED_MODELS, allowEmpty = true)
        checkText(profile.discoveryCacheKey, 512, allowBlank = true)
        profile.unrecognizedProtocol?.let { checkText(it, 64, allowBlank = true) }
        when (profile.protocol) {
            ProviderProtocol.OPENAI_COMPATIBLE ->
                runCatching { normalizeChatCompletionsUrl(profile.baseUrl) }.getOrElse { invalid() }
            ProviderProtocol.ANTHROPIC_MESSAGES ->
                runCatching { normalizeAnthropicMessagesUrl(profile.baseUrl) }.getOrElse { invalid() }
            ProviderProtocol.GEMINI_GENERATE_CONTENT ->
                runCatching { normalizeGeminiGenerateContentUrl(profile.baseUrl, profile.selectedModel, streaming = true) }
                    .getOrElse { invalid() }
            ProviderProtocol.UNKNOWN -> Unit
        }
    }
    if (value.activeProviderId == CUSTOM_PROVIDER_ID && value.activeCustomProviderId !in providerIds) invalid()
    if (value.visionProviderId == CUSTOM_PROVIDER_ID && value.visionCustomProviderId !in providerIds) invalid()
}

private fun previewOf(
    credentials: Credentials,
    exportedAtEpochMs: Long,
    appVersion: String,
    includesSecrets: Boolean,
): ConfigMigrationPreview {
    val activeProfile = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId }
    val isDeepSeek = credentials.activeProviderId == DEEPSEEK_PROVIDER_ID
    val textProviderName = if (isDeepSeek) "DeepSeek" else activeProfile?.name.orEmpty()
    val activeTextModel = if (isDeepSeek) credentials.model else activeProfile?.selectedModel.orEmpty()
    val visionModel = if (credentials.visionProviderId.isBlank()) activeTextModel else credentials.visionModel
    val customProviderCount = credentials.providers.count { profile ->
        PROVIDER_PRESETS.none { it.id == profile.id }
    }
    return ConfigMigrationPreview(
        exportedAtEpochMs = exportedAtEpochMs,
        appVersion = appVersion,
        includesSecrets = includesSecrets,
        textProviderName = textProviderName,
        activeTextModel = activeTextModel,
        customProviderCount = customProviderCount,
        providerNames = credentials.providers.map { it.name },
        visionModel = visionModel,
        speechRouteMode = selectedSpeechRouteMode(credentials).wire,
        speechProviderId = credentials.speechProviderId,
        offlineAsrLanguage = credentials.offlineAsrLanguage,
    )
}

internal fun readConfigMigrationText(
    input: InputStream,
    maxBytes: Int = CONFIG_MIGRATION_MAX_FILE_BYTES,
): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (output.size() + count > maxBytes) {
            throw ConfigMigrationException(ConfigMigrationError.FILE_TOO_LARGE)
        }
        output.write(buffer, 0, count)
    }
    return output.toString(Charsets.UTF_8.name())
}

internal fun suggestConfigMigrationFileName(
    nowEpochMs: Long = System.currentTimeMillis(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val formatter = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { this.timeZone = timeZone }
    return "interview-config-${formatter.format(Date(nowEpochMs))}.iacfg"
}
