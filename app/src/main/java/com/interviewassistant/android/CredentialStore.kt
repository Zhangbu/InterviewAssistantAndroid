package com.interviewassistant.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.net.URI

internal const val DEFAULT_DEEPSEEK_MODEL = "deepseek-flash"
internal const val LEGACY_DEEPSEEK_VISION_MODEL = "deepseek-v4-flash-vision-exp"

internal fun supportsDeepSeekVision(model: String): Boolean =
    model.trim() == DEFAULT_DEEPSEEK_MODEL || model.trim() == LEGACY_DEEPSEEK_VISION_MODEL

internal data class ProviderProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val models: List<String>,
    val selectedModel: String,
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI_COMPATIBLE,
    val manualModels: List<String> = models,
    val discoveredModels: List<String> = emptyList(),
    val discoveryCacheKey: String = "",
    val unrecognizedProtocol: String? = null,
    val supportsImages: Boolean = false,
) {
    override fun toString() = "ProviderProfile(id=$id, name=$name, baseUrl=$baseUrl, apiKey=[REDACTED], models=$models, selectedModel=$selectedModel)"
}

internal data class TextProvider(
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI_COMPATIBLE,
    val supportsImages: Boolean = false,
) {
    override fun toString() = "TextProvider(name=$name, baseUrl=$baseUrl, apiKey=[REDACTED], model=$model)"
}

internal fun selectedTextProvider(credentials: Credentials): TextProvider? {
    if (credentials.activeProviderId == CUSTOM_PROVIDER_ID) {
        val profile = credentials.providers.firstOrNull { it.id == credentials.activeCustomProviderId } ?: return null
        if (profile.apiKey.isBlank() || profile.protocol == ProviderProtocol.UNKNOWN) return null
        return TextProvider(profile.name, profile.baseUrl, profile.apiKey, profile.selectedModel, profile.protocol,
            profile.supportsImages)
    }
    if (credentials.deepSeekKey.isBlank() || credentials.model.isBlank()) return null
    return TextProvider("DeepSeek", "https://api.deepseek.com/chat/completions", credentials.deepSeekKey,
        credentials.model, ProviderProtocol.OPENAI_COMPATIBLE,
        supportsImages = credentials.deepSeekSupportsImages && supportsDeepSeekVision(credentials.model))
}

internal fun selectedVisionProvider(credentials: Credentials): TextProvider? {
    if (credentials.visionProviderId.isBlank()) return selectedTextProvider(credentials)
    val model = credentials.visionModel.trim()
    if (model.isBlank()) return null
    if (credentials.visionProviderId == DEEPSEEK_PROVIDER_ID) {
        if (credentials.deepSeekKey.isBlank()) return null
        return TextProvider(
            "DeepSeek", "https://api.deepseek.com/chat/completions", credentials.deepSeekKey, model,
            ProviderProtocol.OPENAI_COMPATIBLE,
            credentials.visionSupportsImages && supportsDeepSeekVision(model),
        )
    }
    if (credentials.visionProviderId != CUSTOM_PROVIDER_ID) return null
    val profile = credentials.providers.firstOrNull { it.id == credentials.visionCustomProviderId } ?: return null
    if (profile.apiKey.isBlank() || profile.protocol == ProviderProtocol.UNKNOWN) return null
    return TextProvider(
        profile.name, profile.baseUrl, profile.apiKey, model, profile.protocol,
        credentials.visionSupportsImages,
    )
}

internal fun normalizeChatCompletionsUrl(baseUrl: String): String {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrElse { throw IllegalArgumentException("Base URL 格式无效") }
    require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) { "Base URL 必须是有效的 HTTPS 地址" }
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "Base URL 不能包含账号、查询参数或片段" }
    val path = uri.path.trimEnd('/')
    val normalizedPath = when {
        path.endsWith("/chat/completions", true) -> path
        path.endsWith("/v1", true) -> "$path/chat/completions"
        else -> "$path/v1/chat/completions"
    }
    return URI("https", null, uri.host, uri.port, normalizedPath, null, null).toASCIIString()
}

internal fun normalizeAnthropicMessagesUrl(baseUrl: String): String {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrElse { throw IllegalArgumentException("Base URL 格式无效") }
    require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) { "Base URL 必须是有效的 HTTPS 地址" }
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "Base URL 不能包含账号、查询参数或片段" }
    val path = uri.path.trimEnd('/')
    val normalizedPath = when {
        path.endsWith("/v1/messages", true) -> path
        path.endsWith("/v1", true) -> "$path/messages"
        else -> "$path/v1/messages"
    }
    return URI("https", null, uri.host, uri.port, normalizedPath, null, null).toASCIIString()
}

internal fun normalizeGeminiGenerateContentUrl(baseUrl: String, model: String, streaming: Boolean): String {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrElse { throw IllegalArgumentException("Base URL 格式无效") }
    require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
        "Base URL 必须是有效的 HTTPS 地址"
    }
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
        "Base URL 不能包含账号、查询参数或片段"
    }
    require(uri.host.equals("generativelanguage.googleapis.com", true)) {
        "Gemini 原生图片协议仅连接 Google Generative Language API"
    }
    require(uri.port == -1 || uri.port == 443) { "Gemini API 必须使用标准 HTTPS 端口" }
    require(model.isNotBlank() && model.none { it == '/' || it == ':' }) { "Gemini 模型 ID 无效" }
    val basePath = uri.path.trimEnd('/')
    val prefix = "/v1beta"
    require(basePath.isEmpty() || basePath.equals(prefix, true)) { "Gemini 原生 API Base URL 必须是 v1beta 根地址" }
    val action = if (streaming) "streamGenerateContent?alt=sse" else "generateContent"
    return "https://generativelanguage.googleapis.com/v1beta/models/${java.net.URLEncoder.encode(model, "UTF-8")}:$action"
        .replace("+", "%20")
}

internal const val CUSTOM_PROVIDER_ID = "custom"
internal const val DEEPSEEK_PROVIDER_ID = "deepseek"

internal fun putProvider(credentials: Credentials, profile: ProviderProfile): Credentials = credentials.copy(
    providers = credentials.providers.filterNot { it.id == profile.id } + profile,
)

internal fun removeProvider(credentials: Credentials, profileId: String): Credentials {
    val removedActive = credentials.activeProviderId == CUSTOM_PROVIDER_ID && credentials.activeCustomProviderId == profileId
    return credentials.copy(providers = credentials.providers.filterNot { it.id == profileId },
        activeProviderId = if (removedActive) DEEPSEEK_PROVIDER_ID else credentials.activeProviderId,
        activeCustomProviderId = if (removedActive) "" else credentials.activeCustomProviderId,
        visionProviderId = if (credentials.visionProviderId == CUSTOM_PROVIDER_ID &&
            credentials.visionCustomProviderId == profileId) "" else credentials.visionProviderId,
        visionCustomProviderId = if (credentials.visionProviderId == CUSTOM_PROVIDER_ID &&
            credentials.visionCustomProviderId == profileId) "" else credentials.visionCustomProviderId,
        visionModel = if (credentials.visionProviderId == CUSTOM_PROVIDER_ID &&
            credentials.visionCustomProviderId == profileId) "" else credentials.visionModel,
        visionSupportsImages = if (credentials.visionProviderId == CUSTOM_PROVIDER_ID &&
            credentials.visionCustomProviderId == profileId) false else credentials.visionSupportsImages)
}

internal data class Credentials(
    val deepSeekKey: String = "",
    val model: String = DEFAULT_DEEPSEEK_MODEL,
    val doubaoAppId: String = "",
    val doubaoToken: String = "",
    val doubaoResource: String = "",
    val providers: List<ProviderProfile> = emptyList(),
    val activeProviderId: String = DEEPSEEK_PROVIDER_ID,
    val activeCustomProviderId: String = "",
    val speechProviderId: String = DEEPSEEK_ASR_ID,
    val deepSeekAsrKey: String = deepSeekKey,
    /** AI-14: independent Bailian/DashScope realtime ASR credentials; never shared with text Qwen keys. */
    val dashScopeAsrKey: String = "",
    val dashScopeAsrEndpoint: String = DEFAULT_DASHSCOPE_REALTIME_URL,
    val offlineAsrLanguage: String = "auto",
    val deepSeekDiscoveredModels: List<String> = emptyList(),
    val deepSeekDiscoveryCacheKey: String = "",
    val deepSeekSupportsImages: Boolean = false,
    val visionProviderId: String = "",
    val visionCustomProviderId: String = "",
    val visionModel: String = "",
    val visionSupportsImages: Boolean = false,
    /** LIVE-13 explicit route mode; blank preserves the legacy single-provider selection. */
    val speechRouteMode: String = "",
    /** AI-15: independent DashScope Fun-ASR Inference endpoint; reuses dashScopeAsrKey. */
    val dashScopeFunAsrEndpoint: String = DEFAULT_DASHSCOPE_FUN_ASR_URL,
    /** AI-16: independent Tencent Cloud realtime ASR credentials; never shared with text providers. */
    val tencentAsrAppId: String = "",
    val tencentAsrSecretId: String = "",
    val tencentAsrSecretKey: String = "",
    /** Optional engine override; blank auto-selects from interview language. */
    val tencentAsrEngineModel: String = "",
) {
    override fun toString() = "Credentials(deepSeekKey=[REDACTED], model=$model, doubaoAppId=[REDACTED], doubaoToken=[REDACTED], doubaoResource=$doubaoResource, dashScopeAsrKey=[REDACTED], dashScopeAsrEndpoint=[REDACTED], dashScopeFunAsrEndpoint=[REDACTED], tencentAsrAppId=[REDACTED], tencentAsrSecretId=[REDACTED], tencentAsrSecretKey=[REDACTED], tencentAsrEngineModel=$tencentAsrEngineModel, providers=${providers.size}, activeProviderId=$activeProviderId)"
}

internal fun credentialsFromJson(json: JSONObject): Credentials = Credentials(
    json.optString("deepSeekKey"), json.optString("model").trim().ifBlank { DEFAULT_DEEPSEEK_MODEL },
    json.optString("doubaoAppId"), json.optString("doubaoToken"), json.optString("doubaoResource"),
    json.optJSONArray("providers")?.let { array -> List(array.length()) { index ->
        val item = array.getJSONObject(index)
        val protocolName = if (item.has("protocol")) item.opt("protocol") as? String else ProviderProtocol.OPENAI_COMPATIBLE.name
        val protocol = ProviderProtocol.entries.firstOrNull { it.name == protocolName } ?: ProviderProtocol.UNKNOWN
        ProviderProfile(item.getString("id"), item.getString("name"), item.getString("baseUrl"), item.getString("apiKey"),
            item.getJSONArray("models").let { models -> List(models.length()) { models.getString(it) } }, item.getString("selectedModel"),
            protocol,
            item.optJSONArray("manualModels")?.let { models -> List(models.length()) { models.getString(it) } }
                ?: item.getJSONArray("models").let { models -> List(models.length()) { models.getString(it) } },
            item.optJSONArray("discoveredModels")?.let { models -> List(models.length()) { models.getString(it) } }.orEmpty(),
            item.optString("discoveryCacheKey"), protocolName.takeIf { protocol == ProviderProtocol.UNKNOWN },
            item.optBoolean("supportsImages", false))
    } }.orEmpty(), json.optString("activeProviderId", DEEPSEEK_PROVIDER_ID), json.optString("activeCustomProviderId"),
    json.optString("speechProviderId").ifBlank {
        if (json.optString("doubaoAppId").isNotBlank() && json.optString("doubaoToken").isNotBlank() &&
            json.optString("doubaoResource").isNotBlank()) DOUBAO_ASR_ID else DEEPSEEK_ASR_ID
    },
    json.optString("deepSeekAsrKey", json.optString("deepSeekKey")),
    json.optString("dashScopeAsrKey"),
    json.optString("dashScopeAsrEndpoint").trim().ifBlank { DEFAULT_DASHSCOPE_REALTIME_URL },
    json.optString("offlineAsrLanguage", "auto").takeIf { it in setOf("auto", "zh", "en", "ko", "ja", "yue") } ?: "auto",
    json.optJSONArray("deepSeekDiscoveredModels")?.let { models -> List(models.length()) { models.getString(it) } }.orEmpty(),
    json.optString("deepSeekDiscoveryCacheKey"),
    json.optBoolean("deepSeekSupportsImages", false),
    json.optString("visionProviderId"),
    json.optString("visionCustomProviderId"),
    json.optString("visionModel"),
    json.optBoolean("visionSupportsImages", false),
    SpeechRouteMode.parse(json.optString("speechRouteMode"))?.wire.orEmpty(),
    json.optString("dashScopeFunAsrEndpoint").trim().ifBlank { DEFAULT_DASHSCOPE_FUN_ASR_URL },
    json.optString("tencentAsrAppId"),
    json.optString("tencentAsrSecretId"),
    json.optString("tencentAsrSecretKey"),
    json.optString("tencentAsrEngineModel"),
)

internal fun credentialsToJson(value: Credentials): JSONObject = JSONObject()
    .put("deepSeekKey", value.deepSeekKey).put("model", value.model.trim().ifBlank { DEFAULT_DEEPSEEK_MODEL })
    .put("doubaoAppId", value.doubaoAppId).put("doubaoToken", value.doubaoToken).put("doubaoResource", value.doubaoResource)
    .put("providers", org.json.JSONArray().also { array -> value.providers.forEach { profile ->
        array.put(JSONObject().put("id", profile.id).put("name", profile.name).put("baseUrl", profile.baseUrl).put("apiKey", profile.apiKey)
            .put("models", org.json.JSONArray(profile.models)).put("selectedModel", profile.selectedModel)
            .put("protocol", profile.unrecognizedProtocol ?: profile.protocol.name).put("manualModels", org.json.JSONArray(profile.manualModels))
            .put("discoveredModels", org.json.JSONArray(profile.discoveredModels))
             .put("discoveryCacheKey", profile.discoveryCacheKey).put("supportsImages", profile.supportsImages))
    } }).put("activeProviderId", value.activeProviderId).put("activeCustomProviderId", value.activeCustomProviderId)
    .put("speechProviderId", value.speechProviderId)
    .put("deepSeekAsrKey", value.deepSeekAsrKey)
    .put("dashScopeAsrKey", value.dashScopeAsrKey)
    .put("dashScopeAsrEndpoint", value.dashScopeAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_REALTIME_URL })
    .put("offlineAsrLanguage", value.offlineAsrLanguage)
    .put("deepSeekDiscoveredModels", org.json.JSONArray(value.deepSeekDiscoveredModels))
    .put("deepSeekDiscoveryCacheKey", value.deepSeekDiscoveryCacheKey)
    .put("deepSeekSupportsImages", value.deepSeekSupportsImages && supportsDeepSeekVision(value.model))
    .put("visionProviderId", value.visionProviderId)
    .put("visionCustomProviderId", value.visionCustomProviderId)
    .put("visionModel", value.visionModel)
    .put("visionSupportsImages", value.visionSupportsImages &&
        (value.visionProviderId != DEEPSEEK_PROVIDER_ID || supportsDeepSeekVision(value.visionModel)))
    .put("speechRouteMode", SpeechRouteMode.parse(value.speechRouteMode)?.wire.orEmpty())
    .put("dashScopeFunAsrEndpoint", value.dashScopeFunAsrEndpoint.trim().ifBlank { DEFAULT_DASHSCOPE_FUN_ASR_URL })
    .put("tencentAsrAppId", value.tencentAsrAppId)
    .put("tencentAsrSecretId", value.tencentAsrSecretId)
    .put("tencentAsrSecretKey", value.tencentAsrSecretKey)
    .put("tencentAsrEngineModel", value.tencentAsrEngineModel)

internal sealed interface CredentialLoadResult {
    data class Loaded(val credentials: Credentials) : CredentialLoadResult
    data object Empty : CredentialLoadResult
    data object Failed : CredentialLoadResult
}

internal class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("provider_credentials", Context.MODE_PRIVATE)

    fun load(): Credentials {
        val encoded = prefs.getString("credentials", null) ?: return Credentials()
        return decode(encoded)
    }

    /**
     * Distinguishes a first-run empty store from a stored credential that exists but cannot be
     * decoded, decrypted or parsed. Callers that merge into the current configuration must abort
     * on [CredentialLoadResult.Failed] instead of replacing the unreadable value.
     */
    fun loadForMigration(): CredentialLoadResult {
        val encoded = try {
            prefs.getString("credentials", null)
        } catch (_: Exception) {
            return CredentialLoadResult.Failed
        } ?: return CredentialLoadResult.Empty
        return runCatching { decode(encoded) }.fold(
            onSuccess = { CredentialLoadResult.Loaded(it) },
            onFailure = { CredentialLoadResult.Failed },
        )
    }

    private fun decode(encoded: String): Credentials {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, IV_SIZE)))
        val json = JSONObject(String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE), Charsets.UTF_8))
        return credentialsFromJson(json)
    }

    @android.annotation.SuppressLint("UseKtx") // Require commit's success result before confirming save.
    fun save(value: Credentials) {
        val json = credentialsToJson(value)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV_SIZE)
        val encrypted = cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("credentials", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit())
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val params = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(params) }
            .generateKey()
    }

    private companion object {
        const val KEY_ALIAS = "interview_assistant_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
