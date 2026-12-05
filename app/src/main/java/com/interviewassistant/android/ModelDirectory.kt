package com.interviewassistant.android

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal enum class ModelDiscoveryProtocol {
    OPENAI_COMPATIBLE,
    ANTHROPIC,
    GEMINI,
}

internal data class HttpResponse(val statusCode: Int, val body: String, val finalUrl: String)

internal fun interface ModelDirectoryTransport {
    fun get(url: String, headers: Map<String, String>): HttpResponse
}

internal class ModelDirectoryException(
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

internal class ModelDirectory(
    private val transport: ModelDirectoryTransport? = null,
) {
    fun cacheKey(baseUrl: String, protocol: ModelDiscoveryProtocol, apiKey: String): String {
        val base = parseConfiguredBase(baseUrl)
        val keyDigest = MessageDigest.getInstance("SHA-256").digest(apiKey.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        return "${protocol.name}:${modelsEndpoint(base, protocol)}:$keyDigest"
    }

    fun list(baseUrl: String, apiKey: String, protocol: ModelDiscoveryProtocol): List<String> {
        val normalizedApiKey = apiKey.trim()
        require(normalizedApiKey.isNotBlank()) { "请先配置此服务商的 API Key" }
        val base = parseConfiguredBase(baseUrl)
        val endpoint = modelsEndpoint(base, protocol)
        val headers = authHeaders(normalizedApiKey, protocol)
        val activeTransport = transport ?: OkHttpModelDirectoryTransport()
        val modelIds = linkedSetOf<String>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null

        repeat(MAX_PAGES) {
            val pageUrl = pageUrl(endpoint, protocol, cursor)
            val response = try {
                activeTransport.get(pageUrl.toString(), headers)
            } catch (error: ModelDirectoryException) {
                throw error
            } catch (error: Exception) {
                throw ModelDirectoryException("无法连接模型目录，请检查服务地址和网络。", cause = error)
            }

            validateResponseOrigin(base, response.finalUrl)
            if (response.statusCode !in 200..299) {
                throw ModelDirectoryException("模型目录请求失败（HTTP ${response.statusCode}）。", response.statusCode)
            }
            if (response.body.length > MAX_RESPONSE_CHARACTERS) {
                throw ModelDirectoryException("模型目录响应过大，未更新缓存。")
            }

            val page = try {
                parsePage(response.body, protocol)
            } catch (error: ModelDirectoryException) {
                throw error
            } catch (error: Exception) {
                throw ModelDirectoryException("模型目录响应格式无效，未更新缓存。", cause = error)
            }
            modelIds += page.modelIds
            if (modelIds.size > MAX_MODEL_IDS) throw ModelDirectoryException("模型目录项目过多，未更新缓存。")

            val nextCursor = page.nextCursor ?: return modelIds.toList()
            if (!seenCursors.add(nextCursor)) throw ModelDirectoryException("模型目录分页游标重复，未更新缓存。")
            cursor = nextCursor
        }
        throw ModelDirectoryException("模型目录分页超过安全限制，未更新缓存。")
    }

    private fun parseConfiguredBase(baseUrl: String): URI {
        val uri = runCatching { URI(baseUrl.trim()) }
            .getOrElse { throw ModelDirectoryException("服务地址格式无效。", cause = it) }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            throw ModelDirectoryException("模型发现只支持不含凭据或查询参数的 HTTPS 服务地址。")
        }
        if (uri.host.contains(QWEN_WORKSPACE_PLACEHOLDER, ignoreCase = true) ||
            uri.host.equals("api.example.com", ignoreCase = true)) {
            throw ModelDirectoryException("请先填写服务商提供的真实 HTTPS Base URL。")
        }
        return uri
    }

    private fun modelsEndpoint(base: URI, protocol: ModelDiscoveryProtocol): okhttp3.HttpUrl {
        val path = base.path.trimEnd('/')
        val modelsPath = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE -> when {
                path.endsWith("/chat/completions", ignoreCase = true) -> path.dropLast("/chat/completions".length) + "/models"
                path.endsWith("/models", ignoreCase = true) -> path
                path.endsWith("/v1", ignoreCase = true) -> "$path/models"
                else -> "$path/v1/models"
            }
            ModelDiscoveryProtocol.ANTHROPIC -> when {
                path.endsWith("/v1/messages", ignoreCase = true) -> path.dropLast("/messages".length) + "/models"
                path.endsWith("/v1/models", ignoreCase = true) -> path
                path.endsWith("/v1", ignoreCase = true) -> "$path/models"
                else -> "$path/v1/models"
            }
            ModelDiscoveryProtocol.GEMINI -> when {
                path.endsWith("/openai/chat/completions", ignoreCase = true) ->
                    path.dropLast("/openai/chat/completions".length) + "/models"
                path.endsWith("/v1beta/models", ignoreCase = true) -> path
                path.endsWith("/v1beta", ignoreCase = true) -> "$path/models"
                else -> "$path/v1beta/models"
            }
        }
        return okhttp3.HttpUrl.Builder()
            .scheme("https")
            .host(base.host)
            .port(if (base.port == -1) 443 else base.port)
            .encodedPath(modelsPath)
            .apply { if (protocol == ModelDiscoveryProtocol.GEMINI) addQueryParameter("pageSize", "100") }
            .build()
    }

    private fun authHeaders(apiKey: String, protocol: ModelDiscoveryProtocol): Map<String, String> = when (protocol) {
        ModelDiscoveryProtocol.OPENAI_COMPATIBLE -> mapOf("Authorization" to "Bearer $apiKey")
        ModelDiscoveryProtocol.ANTHROPIC -> mapOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION)
        ModelDiscoveryProtocol.GEMINI -> mapOf("x-goog-api-key" to apiKey)
    }

    private fun pageUrl(base: okhttp3.HttpUrl, protocol: ModelDiscoveryProtocol, cursor: String?): okhttp3.HttpUrl =
        base.newBuilder().apply {
            when (protocol) {
                ModelDiscoveryProtocol.OPENAI_COMPATIBLE -> if (cursor != null) addQueryParameter("after", cursor)
                ModelDiscoveryProtocol.ANTHROPIC -> {
                    addQueryParameter("limit", "100")
                    if (cursor != null) addQueryParameter("after_id", cursor)
                }
                ModelDiscoveryProtocol.GEMINI -> if (cursor != null) addQueryParameter("pageToken", cursor)
            }
        }.build()

    private fun parsePage(body: String, protocol: ModelDiscoveryProtocol): ModelPage {
        val json = JSONObject(body)
        val entries = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE, ModelDiscoveryProtocol.ANTHROPIC -> json.optJSONArray("data")
            ModelDiscoveryProtocol.GEMINI -> json.optJSONArray("models")
        } ?: throw ModelDirectoryException("模型目录响应缺少模型列表，未更新缓存。")

        val modelIds = buildList {
            for (index in 0 until entries.length()) {
                val model = entries.optJSONObject(index) ?: continue
                val id = when (protocol) {
                    ModelDiscoveryProtocol.GEMINI -> {
                        val methods = model.optJSONArray("supportedGenerationMethods")
                        if (methods != null && (0 until methods.length()).none { methods.optString(it) == "generateContent" }) continue
                        model.optString("baseModelId").ifBlank { model.optString("name").removePrefix("models/") }
                    }
                    else -> model.optString("id")
                }.trim()
                if (id.isNotEmpty() && id.length <= MAX_MODEL_ID_LENGTH && id.none(Char::isISOControl)) add(id)
            }
        }.distinct()
        if (entries.length() > 0 && modelIds.isEmpty()) {
            throw ModelDirectoryException("模型目录没有可用的模型 ID，未更新缓存。")
        }

        val nextCursor = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE, ModelDiscoveryProtocol.ANTHROPIC ->
                if (json.optBoolean("has_more")) json.optString("last_id").takeIf(String::isNotBlank) else null
            ModelDiscoveryProtocol.GEMINI -> json.optString("nextPageToken").takeIf(String::isNotBlank)
        }
        if ((protocol == ModelDiscoveryProtocol.ANTHROPIC || protocol == ModelDiscoveryProtocol.OPENAI_COMPATIBLE) &&
            json.optBoolean("has_more") && nextCursor == null) {
            throw ModelDirectoryException("模型目录分页信息无效，未更新缓存。")
        }
        return ModelPage(modelIds, nextCursor)
    }

    private fun validateResponseOrigin(configured: URI, finalUrl: String) {
        val response = runCatching { URI(finalUrl) }.getOrNull()
        if (response == null || !response.scheme.equals("https", ignoreCase = true) ||
            !response.host.equals(configured.host, ignoreCase = true) ||
            effectivePort(response) != effectivePort(configured)) {
            throw ModelDirectoryException("模型目录请求被重定向到不同服务，已拒绝响应。")
        }
    }

    private fun effectivePort(uri: URI): Int = if (uri.port == -1) 443 else uri.port

    private data class ModelPage(val modelIds: List<String>, val nextCursor: String?)

    private companion object {
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val MAX_PAGES = 20
        const val MAX_MODEL_IDS = 1_000
        const val MAX_MODEL_ID_LENGTH = 256
        const val MAX_RESPONSE_CHARACTERS = 1_000_000
    }
}

private class OkHttpModelDirectoryTransport : ModelDirectoryTransport {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val request = Request.Builder().url(url).get().apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        client.newCall(request).execute().use { response ->
            val responseBody = response.body
            val body = if (responseBody == null) "" else readLimited(responseBody.byteStream())
            return HttpResponse(response.code, body, response.request.url.toString())
        }
    }

    private fun readLimited(input: java.io.InputStream): String = input.use { stream ->
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(8_192)
        while (output.size() <= MAX_RESPONSE_BYTES) {
            val allowed = minOf(chunk.size, MAX_RESPONSE_BYTES + 1 - output.size())
            val count = stream.read(chunk, 0, allowed)
            if (count < 0) break
            output.write(chunk, 0, count)
        }
        if (output.size() > MAX_RESPONSE_BYTES) "x".repeat(MAX_RESPONSE_BYTES + 1)
        else output.toString(Charsets.UTF_8.name())
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 1_000_000
    }
}
