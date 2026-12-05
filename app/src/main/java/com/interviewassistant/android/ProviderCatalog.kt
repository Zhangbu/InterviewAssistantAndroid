package com.interviewassistant.android

internal enum class ProviderProtocol {
    OPENAI_COMPATIBLE,
    ANTHROPIC_MESSAGES,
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
)

internal const val DEEPSEEK_ASR_ID = "deepseek"
internal const val DOUBAO_ASR_ID = "doubao"
internal const val LOCAL_ASR_ID = "local"
internal const val DOUBAO_PRESET_ID = "doubao-ark"
internal const val QWEN_PRESET_ID = "qwen"
internal const val OPENAI_PRESET_ID = "openai"
internal const val ANTHROPIC_PRESET_ID = "anthropic"
internal const val GEMINI_PRESET_ID = "gemini"
internal const val QWEN_WORKSPACE_PLACEHOLDER = "workspace-id"

internal const val ANTHROPIC_DEFAULT_MODEL = "claude-sonnet-5-5"
internal const val ANTHROPIC_DEFAULT_BASE_URL = "https://api.anthropic.com/v1"
internal const val QWEN_DEFAULT_MODEL = "qwen-plus"
internal const val DEEPSEEK_MODELS_URL = "https://api.deepseek.com/models"

internal val PROVIDER_PRESETS = listOf(
    ProviderPreset(DOUBAO_PRESET_ID, "豆包 · 火山方舟",
        "https://ark.cn-beijing.volces.com/api/v3/chat/completions", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf("doubao-seed-2-0-lite-260428"), "可填写方舟控制台显示的模型 ID 或推理接入点 ID。"),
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
        "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", ProviderProtocol.OPENAI_COMPATIBLE,
        listOf("gemini-4-hydrogen")),
)

internal fun selectTextModel(credentials: Credentials, providerId: String, model: String): Credentials {
    if (providerId == DEEPSEEK_PROVIDER_ID) return credentials.copy(
        activeProviderId = DEEPSEEK_PROVIDER_ID,
        activeCustomProviderId = "",
        model = model,
    )
    val preset = PROVIDER_PRESETS.firstOrNull { it.id == providerId }
    val existing = credentials.providers.firstOrNull { it.id == providerId }
    val profile = existing ?: preset?.let {
        ProviderProfile(it.id, it.displayName, it.baseUrl, "", it.models, it.models.first(), it.protocol)
    } ?: return credentials
    val models = (profile.manualModels + profile.discoveredModels + model).distinct()
    return putProvider(credentials, profile.copy(models = models, selectedModel = model,
        manualModels = profile.manualModels, discoveredModels = profile.discoveredModels)).copy(
        activeProviderId = CUSTOM_PROVIDER_ID,
        activeCustomProviderId = providerId,
    )
}

internal fun searchProviderModels(query: String, credentials: Credentials): List<ProviderModelOption> {
    val normalizedQuery = query.trim()
    val deepSeekCacheKey = runCatching {
        ModelDirectory().cacheKey(DEEPSEEK_MODELS_URL, ModelDiscoveryProtocol.OPENAI_COMPATIBLE, credentials.deepSeekKey)
    }.getOrDefault("")
    val deepSeekDirectory = if (deepSeekCacheKey.isNotBlank() && deepSeekCacheKey == credentials.deepSeekDiscoveryCacheKey) {
        credentials.deepSeekDiscoveredModels
    } else emptyList()
    val deepSeek = (listOf(DEFAULT_DEEPSEEK_MODEL, credentials.model) + deepSeekDirectory)
        .filter(String::isNotBlank).distinct().map { model ->
        ProviderModelOption(DEEPSEEK_PROVIDER_ID, "DeepSeek", model, ProviderProtocol.OPENAI_COMPATIBLE,
            credentials.deepSeekKey.isNotBlank(), model == DEFAULT_DEEPSEEK_MODEL)
    }
    val presets = PROVIDER_PRESETS.flatMap { preset ->
        val profile = credentials.providers.firstOrNull { it.id == preset.id }
        (preset.models + profile?.let(::availableProviderModels).orEmpty()).distinct().map { model ->
            ProviderModelOption(preset.id, preset.displayName, model, preset.protocol,
                profile?.apiKey?.isNotBlank() == true, model in preset.models)
        }
    }
    val custom = credentials.providers.filter { profile -> PROVIDER_PRESETS.none { it.id == profile.id } }
        .flatMap { profile -> availableProviderModels(profile).map { model -> ProviderModelOption(profile.id,
            profile.name, model, profile.protocol, profile.apiKey.isNotBlank(), false) } }
    return (deepSeek + presets + custom).filter { option ->
        option.providerName.contains(normalizedQuery, true) || option.model.contains(normalizedQuery, true) ||
            option.providerId.contains(normalizedQuery, true)
    }
}

internal fun selectedSpeechProvider(credentials: Credentials): String = credentials.speechProviderId

internal fun asrConfigurationError(credentials: Credentials): String? = when (credentials.speechProviderId) {
    LOCAL_ASR_ID -> null
    DOUBAO_ASR_ID -> if (credentials.doubaoAppId.isNotBlank() && credentials.doubaoToken.isNotBlank() &&
        credentials.doubaoResource.isNotBlank()) null else "请配置豆包语音识别 App ID、Token 和资源 ID"
    DEEPSEEK_ASR_ID -> if (credentials.deepSeekAsrKey.isNotBlank()) null else "请配置单独的 DeepSeek ASR Key"
    else -> "不支持的语音转写服务"
}

internal fun modelDiscoveryProtocol(profile: ProviderProfile): ModelDiscoveryProtocol = when {
    profile.id == GEMINI_PRESET_ID -> ModelDiscoveryProtocol.GEMINI
    profile.protocol == ProviderProtocol.ANTHROPIC_MESSAGES -> ModelDiscoveryProtocol.ANTHROPIC
    else -> ModelDiscoveryProtocol.OPENAI_COMPATIBLE
}

internal fun availableProviderModels(profile: ProviderProfile): List<String> {
    val protocol = modelDiscoveryProtocol(profile)
    val expectedCacheKey = runCatching { ModelDirectory().cacheKey(profile.baseUrl, protocol, profile.apiKey) }.getOrDefault("")
    val cached = if (expectedCacheKey.isNotBlank() && profile.discoveryCacheKey == expectedCacheKey) {
        profile.discoveredModels
    } else emptyList()
    return (profile.manualModels + cached + profile.selectedModel).map(String::trim).filter(String::isNotBlank).distinct()
}

internal fun updateDiscoveredModels(profile: ProviderProfile, discovered: List<String>, cacheKey: String): ProviderProfile {
    val manual = profile.manualModels.map(String::trim).filter(String::isNotBlank).distinct()
    val validDiscovered = discovered.map(String::trim).filter(String::isNotBlank).distinct()
    val models = (manual + validDiscovered + profile.selectedModel.trim()).filter(String::isNotBlank).distinct()
    return profile.copy(models = models, manualModels = manual, discoveredModels = validDiscovered,
        discoveryCacheKey = cacheKey)
}

internal fun refreshProviderModels(
    profile: ProviderProfile,
    apiKey: String,
    directory: ModelDirectory = ModelDirectory(),
): ProviderProfile {
    val protocol = modelDiscoveryProtocol(profile)
    val cacheKey = directory.cacheKey(profile.baseUrl, protocol, apiKey)
    val models = directory.list(profile.baseUrl, apiKey, protocol)
    return updateDiscoveredModels(profile, models, cacheKey)
}

internal fun refreshDeepSeekModels(
    credentials: Credentials,
    apiKey: String,
    directory: ModelDirectory = ModelDirectory(),
): Credentials {
    val models = directory.list(DEEPSEEK_MODELS_URL, apiKey, ModelDiscoveryProtocol.OPENAI_COMPATIBLE)
    val cacheKey = directory.cacheKey(DEEPSEEK_MODELS_URL, ModelDiscoveryProtocol.OPENAI_COMPATIBLE, apiKey)
    return credentials.copy(deepSeekDiscoveredModels = models, deepSeekDiscoveryCacheKey = cacheKey)
}

internal fun addManualModel(profile: ProviderProfile, modelId: String): ProviderProfile {
    val model = modelId.trim()
    require(model.isNotEmpty() && model.length <= 256 && model.none(Char::isISOControl)) { "模型 ID 格式无效" }
    val manual = (profile.manualModels + model).distinct()
    return profile.copy(manualModels = manual, models = (manual + profile.discoveredModels + profile.selectedModel).distinct())
}
