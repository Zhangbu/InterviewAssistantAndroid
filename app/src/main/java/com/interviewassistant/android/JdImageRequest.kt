package com.interviewassistant.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal data class JdAiImage(val bytes: ByteArray, val mimeType: String)

internal object JdAiNetwork {
    private const val MAX_IMAGES = 32
    private const val MAX_IMAGE_BYTES = 7 * 1024 * 1024
    private const val MAX_PROMPT_CHARS = 12_000

    internal fun buildVisionRequest(
        credentials: Credentials,
        prompt: String,
        images: List<JdAiImage>,
        systemPrompt: String = jdAiSystemPrompt(),
        maxTokens: Int = 0,
    ): Request {
        val deepSeekVision = credentials.visionProviderId.ifBlank { credentials.activeProviderId } == DEEPSEEK_PROVIDER_ID
        val provider = selectedVisionProvider(credentials)
            ?: throw IllegalArgumentException("请先配置并选择视觉 AI 服务商和模型")
        require(provider.supportsImages) { "当前所选模型未标记支持图片输入，请在服务设置中确认并开启该能力" }
        require(provider.protocol != ProviderProtocol.UNKNOWN) { "当前服务协议不支持图片输入" }
        require(images.isNotEmpty() && images.size <= MAX_IMAGES) { "一次最多发送 $MAX_IMAGES 张图片" }
        require(prompt.length <= MAX_PROMPT_CHARS) { "请求说明过长，请重新选择图片" }
        require(systemPrompt.isNotBlank() && systemPrompt.length <= MAX_PROMPT_CHARS) { "系统说明过长或为空" }
        require(images.all { it.bytes.isNotEmpty() && it.mimeType in SUPPORTED_IMAGE_TYPES }) { "图片格式不受支持" }
        require(images.sumOf { it.bytes.size.toLong() } <= MAX_IMAGE_BYTES) {
            "压缩后的截图总量超过发送上限；可改用本地 OCR 链路"
        }
        val outputTokens = if (maxTokens > 0) maxTokens else if (deepSeekVision) 8_192 else 3_000

        val request = Request.Builder()
        val body = when (provider.protocol) {
            ProviderProtocol.OPENAI_COMPATIBLE -> {
                request.url(normalizeChatCompletionsUrl(provider.baseUrl))
                    .header("Authorization", "Bearer ${provider.apiKey}")
                val parts = JSONArray().put(JSONObject().put("type", "text").put("text", prompt))
                images.forEach { image ->
                    val data = Base64.getEncoder().encodeToString(image.bytes)
                    parts.put(JSONObject().put("type", "image_url").put("image_url",
                        JSONObject().put("url", "data:${image.mimeType};base64,$data").put("detail", "high")))
                }
                JSONObject().put("model", provider.model)
                    .put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
                        .put(JSONObject().put("role", "user").put("content", parts)))
                    .put("stream", true).put("max_tokens", outputTokens)
                    .apply {
                        if (deepSeekVision) {
                            put("thinking", JSONObject().put("type", "disabled"))
                        }
                    }
            }
            ProviderProtocol.ANTHROPIC_MESSAGES -> {
                request.url(normalizeAnthropicMessagesUrl(provider.baseUrl))
                    .header("x-api-key", provider.apiKey)
                    .header("anthropic-version", "2023-06-01")
                val parts = JSONArray()
                images.forEach { image ->
                    parts.put(JSONObject().put("type", "image").put("source", JSONObject()
                        .put("type", "base64").put("media_type", image.mimeType)
                        .put("data", Base64.getEncoder().encodeToString(image.bytes))))
                }
                parts.put(JSONObject().put("type", "text").put("text", prompt))
                JSONObject().put("model", provider.model).put("system", systemPrompt)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", parts)))
                    .put("stream", true).put("max_tokens", outputTokens)
            }
            ProviderProtocol.GEMINI_GENERATE_CONTENT -> {
                request.url(normalizeGeminiGenerateContentUrl(provider.baseUrl, provider.model, streaming = true))
                    .header("x-goog-api-key", provider.apiKey)
                val parts = JSONArray().put(JSONObject().put("text", prompt))
                images.forEach { image ->
                    parts.put(JSONObject().put("inlineData", JSONObject()
                        .put("mimeType", image.mimeType)
                        .put("data", Base64.getEncoder().encodeToString(image.bytes))))
                }
                JSONObject().put("systemInstruction", JSONObject().put("parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))))
                    .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                    .put("generationConfig", JSONObject().put("maxOutputTokens", outputTokens))
            }
            ProviderProtocol.UNKNOWN -> throw IllegalArgumentException("当前服务协议不支持图片输入")
        }
        return request.post(body.toString().toRequestBody("application/json".toMediaType())).build()
    }

    private val SUPPORTED_IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/webp")
}
