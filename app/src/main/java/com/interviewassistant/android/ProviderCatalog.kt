package com.interviewassistant.android

import java.net.URI

internal enum class ProviderProtocol {
    OPENAI_COMPATIBLE,
    ANTHROPIC_MESSAGES,
    GEMINI_GENERATE_CONTENT,
    UNKNOWN,
}

internal data class ProviderPreset(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val protocol: ProviderProtocol,
    val models: List<String>,
    val modelHint: String = "",
)

internal data class ProviderModelOption(
    val providerId: String,
    val providerName: String,
    val model: String,
    val protocol: ProviderProtocol,
    val configured: Boolean,
    val preset: Boolean,
    val directory: Boolean = false,
)

internal const val DEEPSEEK_ASR_ID = "deepseek"
internal const val DOUBAO_ASR_ID = "doubao"
internal const val LOCAL_ASR_ID = "local"
internal const val QWEN_ASR_ID = "qwen_realtime"
internal const val FUN_ASR_ID = "fun_asr_realtime"
internal const val TENCENT_ASR_ID = "tencent_realtime"
internal const val QWEN_REALTIME_MODEL = "qwen3-asr-flash-realtime"
internal const val FUN_ASR_REALTIME_MODEL = "fun-asr-realtime"
internal const val DEFAULT_DASHSCOPE_REALTIME_URL =
    "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=$QWEN_REALTIME_MODEL"
internal const val DEFAULT_DASHSCOPE_FUN_ASR_URL =
    "wss://dashscope.aliyuncs.com/api-ws/v1/inference/"
internal const val DOUBAO_PRESET_ID = "doubao-ark"
internal const val QWEN_PRESET_ID = "qwen"
internal const val OPENAI_PRESET_ID = "openai"
internal const val ANTHROPIC_PRESET_ID = "anthropic"
internal const val GEMINI_PRESET_ID = "gemini"
internal const val QWEN_WORKSPACE_PLACEHOLDER = "workspace-id"

internal const val ANTHROPIC_DEFAULT_MODEL = "claude-sonnet-5-5"
internal const val ANTHROPIC_DEFAULT_BASE_URL = "https://api.anthropic.com/v1"
internal const val GEMINI_DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
internal const val QWEN_DEFAULT_MODEL = "qwen-plus"
internal const val DEEPSEEK_MODELS_URL = "https://api.deepseek.com/models"
internal const val DEEPSEEK_PRESET_ID = DEEPSEEK_PROVIDER_ID

internal val PROVIDER_PRESETS = listOf(
    ProviderPreset(DOUBAO_PRESET_ID, "豆包 · 火山方舟",
        "https://ark.cn-beijing.volces.com/api/v3/chat/completions", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf("doubao-seed-2-0-lite-260428"), "可填写方舟控制台显示的模型 ID 或推理接入点 ID。"),
    ProviderPreset(DEEPSEEK_PRESET_ID, "DeepSeek",
        "https://api.deepseek.com", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf(DEFAULT_DEEPSEEK_MODEL, LEGACY_DEEPSEEK_VISION_MODEL), "复用现有 DeepSeek Key；图片能力仅适用于明确支持的模型。"),
    ProviderPreset(QWEN_PRESET_ID, "通义千问 · 百炼",
        "https://$QWEN_WORKSPACE_PLACEHOLDER.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf(QWEN_DEFAULT_MODEL), "请粘贴百炼控制台中与 API Key 同工作空间、同地域的兼容 Base URL。"),
    ProviderPreset(OPENAI_PRESET_ID, "OpenAI",
        "https://api.openai.com/v1", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf("gpt-5-mini")),
    ProviderPreset(ANTHROPIC_PRESET_ID, "Anthropic · Claude",
        ANTHROPIC_DEFAULT_BASE_URL, ProviderProtocol.ANTHROPIC_MESSAGES,
        listOf(ANTHROPIC_DEFAULT_MODEL, "claude-haiku-4-5")),
    ProviderPreset(GEMINI_PRESET_ID, "Google · Gemini",
        GEMINI_DEFAULT_BASE_URL, ProviderProtocol.GEMINI_GENERATE_CONTENT,
        listOf("gemini-4-hydrogen")),
)

internal fun selectTextModel(credentials: Credentials, providerId: String, model: String): Credentials {
    if (providerId == DEEPSEEK_PROVIDER_ID) return credentials.copy(
        activeProviderId = DEEPSEEK_PROVIDER_ID,
        activeCustomProviderId = "",
        model = model,
        deepSeekSupportsImages = credentials.deepSeekSupportsImages && model == credentials.model,
    )
    val profile = editableProvider(credentials, providerId) ?: return credentials
    val updated = profile.copy(selectedModel = model,
        supportsImages = model == profile.selectedModel && profile.supportsImages)
    return putProvider(credentials, updated.copy(models = availableProviderModels(updated))).copy(
        activeProviderId = CUSTOM_PROVIDER_ID,
        activeCustomProviderId = providerId,
    )
}

internal fun selectVisionModel(credentials: Credentials, providerId: String, model: String): Credentials {
    val previous = selectedVisionProvider(credentials)
    val currentProviderId = credentials.visionProviderId.ifBlank { credentials.activeProviderId }
    val currentCustomProviderId = credentials.visionCustomProviderId.ifBlank { credentials.activeCustomProviderId }
    val sameProvider = if (providerId == DEEPSEEK_PROVIDER_ID) {
        currentProviderId == DEEPSEEK_PROVIDER_ID
    } else {
        currentProviderId == CUSTOM_PROVIDER_ID && currentCustomProviderId == providerId
    }
    val sameSelection = sameProvider && previous?.model == model
    val profile = if (providerId == DEEPSEEK_PROVIDER_ID) null else editableProvider(credentials, providerId)
    if (providerId != DEEPSEEK_PROVIDER_ID && profile == null) return credentials
    return credentials.copy(
        visionProviderId = if (providerId == DEEPSEEK_PROVIDER_ID) DEEPSEEK_PROVIDER_ID else CUSTOM_PROVIDER_ID,
        visionCustomProviderId = if (providerId == DEEPSEEK_PROVIDER_ID) "" else providerId,
        visionModel = model,
        visionSupportsImages = sameSelection && previous?.supportsImages == true,
    )
}

internal fun editableProvider(credentials: Credentials, providerId: String): ProviderProfile? =
    credentials.providers.firstOrNull { it.id == providerId } ?: PROVIDER_PRESETS.firstOrNull { it.id == providerId }?.let {
        ProviderProfile(it.id, it.displayName, it.baseUrl, "", it.models, it.models.first(), it.protocol)
    }

internal fun searchProviderModels(query: String, credentials: Credentials): List<ProviderModelOption> {
    val normalizedQuery = query.trim()
    val deepSeekDirectory = visibleDeepSeekDirectory(credentials).toSet()
    val deepSeek = (listOf(DEFAULT_DEEPSEEK_MODEL, LEGACY_DEEPSEEK_VISION_MODEL, credentials.model) + deepSeekDirectory)
        .filter(String::isNotBlank).distinct().map { model ->
        ProviderModelOption(DEEPSEEK_PROVIDER_ID, "DeepSeek", model, ProviderProtocol.OPENAI_COMPATIBLE,
            credentials.deepSeekKey.isNotBlank(), model == DEFAULT_DEEPSEEK_MODEL, model in deepSeekDirectory)
    }
    val presets = PROVIDER_PRESETS.filterNot { it.id == DEEPSEEK_PRESET_ID }.flatMap { preset ->
        val profile = credentials.providers.firstOrNull { it.id == preset.id }
        val directory = profile?.let(::visibleProviderDirectory).orEmpty().toSet()
        (preset.models + profile?.let(::availableProviderModels).orEmpty()).distinct().map { model ->
            ProviderModelOption(preset.id, preset.displayName, model, preset.protocol,
                profile?.apiKey?.isNotBlank() == true, model in preset.models, model in directory)
        }
    }
    val custom = credentials.providers.filter { profile -> PROVIDER_PRESETS.none { it.id == profile.id } }
        .flatMap { profile ->
            val directory = visibleProviderDirectory(profile).toSet()
            availableProviderModels(profile).map { model -> ProviderModelOption(profile.id,
                profile.name, model, profile.protocol, profile.apiKey.isNotBlank(), false, model in directory) }
        }
    return (deepSeek + presets + custom).filter { option ->
        option.providerName.contains(normalizedQuery, true) || option.model.contains(normalizedQuery, true) ||
            option.providerId.contains(normalizedQuery, true)
    }
}

internal fun asrConfigurationError(credentials: Credentials): String? = when (selectedSpeechRouteMode(credentials)) {
    SpeechRouteMode.LOCAL_ONLY -> null
    SpeechRouteMode.ONLINE_ONLY -> onlineAsrConfigurationError(credentials)
    // Hybrid modes keep local realtime primary; missing online credentials fall back with a notice.
    SpeechRouteMode.SMART_HYBRID, SpeechRouteMode.DUAL_COMPARE -> null
}

internal fun modelDiscoveryProtocol(profile: ProviderProfile): ModelDiscoveryProtocol? {
    val base = runCatching { URI(profile.baseUrl.trim()) }.getOrNull()
    return when {
        profile.protocol == ProviderProtocol.UNKNOWN || profile.id == DOUBAO_PRESET_ID ||
            arkRuntimeHost.matches(base?.host.orEmpty().lowercase()) -> null
        profile.protocol == ProviderProtocol.ANTHROPIC_MESSAGES -> ModelDiscoveryProtocol.ANTHROPIC
        base?.host.equals(GEMINI_API_HOST, true) -> ModelDiscoveryProtocol.GEMINI
        base != null && isDashScopeInferenceOrigin(base) -> ModelDiscoveryProtocol.DASHSCOPE
        else -> ModelDiscoveryProtocol.OPENAI_COMPATIBLE
    }
}

private val arkRuntimeHost = Regex("ark\\.[a-z0-9-]+\\.volces\\.com")

private fun visibleProviderDirectory(profile: ProviderProfile): List<String> {
    if (profile.apiKey.isBlank() || profile.discoveredModels.isEmpty()) return emptyList()
    val protocol = modelDiscoveryProtocol(profile) ?: return emptyList()
    val expected = runCatching { ModelDirectory().cacheKey(profile.baseUrl, protocol, profile.apiKey) }.getOrNull()
    return profile.discoveredModels.takeIf { profile.discoveryCacheKey == expected }.orEmpty()
}

private fun visibleDeepSeekDirectory(credentials: Credentials): List<String> {
    if (credentials.deepSeekKey.isBlank() || credentials.deepSeekDiscoveredModels.isEmpty()) return emptyList()
    val expected = ModelDirectory().cacheKey(DEEPSEEK_MODELS_URL, ModelDiscoveryProtocol.OPENAI_COMPATIBLE, credentials.deepSeekKey)
    return credentials.deepSeekDiscoveredModels.takeIf { credentials.deepSeekDiscoveryCacheKey == expected }.orEmpty()
}

internal fun availableProviderModels(profile: ProviderProfile): List<String> =
    (profile.manualModels + visibleProviderDirectory(profile) + profile.selectedModel)
        .map(String::trim).filter(String::isNotBlank).distinct()

internal suspend fun refreshProviderModels(
    profile: ProviderProfile,
    directory: ModelDirectory = ModelDirectory(),
): ProviderProfile {
    val protocol = modelDiscoveryProtocol(profile)
        ?: throw ModelDirectoryException("此服务未配置受支持的模型目录，请手动填写模型或接入点 ID。")
    val cacheKey = directory.cacheKey(profile.baseUrl, protocol, profile.apiKey)
    val models = directory.list(profile.baseUrl, profile.apiKey, protocol)
    val updated = profile.copy(discoveredModels = models, discoveryCacheKey = cacheKey)
    return updated.copy(models = availableProviderModels(updated))
}

internal suspend fun refreshDeepSeekModels(
    credentials: Credentials,
    directory: ModelDirectory = ModelDirectory(),
): Credentials {
    val apiKey = credentials.deepSeekKey
    val models = directory.list(DEEPSEEK_MODELS_URL, apiKey, ModelDiscoveryProtocol.OPENAI_COMPATIBLE)
    val cacheKey = directory.cacheKey(DEEPSEEK_MODELS_URL, ModelDiscoveryProtocol.OPENAI_COMPATIBLE, apiKey)
    return credentials.copy(deepSeekDiscoveredModels = models, deepSeekDiscoveryCacheKey = cacheKey)
}
