package com.interviewassistant.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class ModelDiscoveryProtocol {
    OPENAI_COMPATIBLE,
    ANTHROPIC,
    GEMINI,
    DASHSCOPE,
}

internal data class HttpResponse(val statusCode: Int, val body: String, val finalUrl: String)

internal fun interface ModelDirectoryTransport {
    suspend fun get(url: String, headers: Map<String, String>): HttpResponse
}

internal class ModelDirectoryException(
    message: String,
    val httpCode: Int? = null,
) : Exception(message)

internal class ModelDirectory(
    private val transport: ModelDirectoryTransport = OkHttpModelDirectoryTransport,
    private val timeoutMillis: Long = 20_000,
) {
    fun cacheKey(baseUrl: String, protocol: ModelDiscoveryProtocol, apiKey: String): String {
        val base = parseConfiguredBase(baseUrl)
        val keyDigest = MessageDigest.getInstance("SHA-256").digest(apiKey.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
        return "${protocol.name}:${modelsEndpoint(base, protocol)}:$keyDigest"
    }

    suspend fun list(baseUrl: String, apiKey: String, protocol: ModelDiscoveryProtocol): List<String> =
        withTimeoutOrNull(timeoutMillis) { load(baseUrl, apiKey.trim(), protocol) }
            ?: throw ModelDirectoryException("查询模型目录超时，请重试。")

    private suspend fun load(baseUrl: String, apiKey: String, protocol: ModelDiscoveryProtocol): List<String> {
        if (apiKey.isBlank()) throw ModelDirectoryException("请先配置此服务商的文本 API Key。")
        val base = parseConfiguredBase(baseUrl)
        val endpoint = modelsEndpoint(base, protocol)
        val headers = authHeaders(apiKey, protocol)
        val modelIds = linkedSetOf<String>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null

        repeat(MAX_PAGES) { index ->
            currentCoroutineContext().ensureActive()
            val pageNumber = index + 1
            val pageUrl = pageUrl(endpoint, protocol, cursor, pageNumber)
            val response = try {
                transport.get(pageUrl.toString(), headers)
            } catch (error: CancellationException) {
                throw error
            } catch (error: ModelDirectoryException) {
                throw error
            } catch (_: Exception) {
                throw ModelDirectoryException("无法连接模型目录，请检查服务地址和网络。")
            }

            validateResponseOrigin(base, response.finalUrl)
            if (response.statusCode !in 200..299) {
                throw directoryHttpError(response.statusCode)
            }
            if (response.body.length > MAX_RESPONSE_CHARACTERS) {
                throw ModelDirectoryException("模型目录响应过大，未更新缓存。")
            }

            val page = try {
                parsePage(response.body, protocol, pageNumber)
            } catch (error: ModelDirectoryException) {
                throw error
            } catch (_: Exception) {
                throw ModelDirectoryException("模型目录响应格式无效。")
            }
            modelIds += page.modelIds.filterNot { apiKey in it }
            if (modelIds.size > MAX_MODEL_IDS) throw ModelDirectoryException("模型目录项目过多，未更新缓存。")

            val nextCursor = page.nextCursor ?: return modelIds.toList().also {
                if (it.isEmpty()) throw ModelDirectoryException("目录未返回可用的文本模型，请手动填写模型 ID。")
            }
            if (nextCursor.length > 4096 || apiKey in nextCursor) {
                throw ModelDirectoryException("模型目录分页信息无效。")
            }
            if (!seenCursors.add(nextCursor)) throw ModelDirectoryException("模型目录分页游标重复，未更新缓存。")
            cursor = nextCursor
        }
        throw ModelDirectoryException("模型目录分页超过安全限制，未更新缓存。")
    }

    private fun parseConfiguredBase(baseUrl: String): URI {
        val uri = runCatching { URI(baseUrl.trim()) }
            .getOrElse { throw ModelDirectoryException("服务地址格式无效。") }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null ||
            (uri.port != -1 && uri.port !in 1..65535)) {
            throw ModelDirectoryException("模型发现只支持不含凭据或查询参数的 HTTPS 服务地址。")
        }
        if (uri.host.contains(QWEN_WORKSPACE_PLACEHOLDER, ignoreCase = true) ||
            uri.host.equals("api.example.com", ignoreCase = true)) {
            throw ModelDirectoryException("请先填写服务商提供的真实 HTTPS Base URL。")
        }
        return uri
    }

    private fun modelsEndpoint(base: URI, protocol: ModelDiscoveryProtocol): HttpUrl {
        val path = base.rawPath.trimEnd('/')
        val modelsPath = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE -> when {
                path.endsWith("/chat/completions", ignoreCase = true) -> path.dropLast("/chat/completions".length) + "/models"
                path.endsWith("/models", ignoreCase = true) -> path
                path.isEmpty() -> "/v1/models"
                else -> "$path/models"
            }
            ModelDiscoveryProtocol.ANTHROPIC -> when {
                path.endsWith("/v1/messages", ignoreCase = true) -> path.dropLast("/messages".length) + "/models"
                path.endsWith("/v1/models", ignoreCase = true) -> path
                path.endsWith("/v1", ignoreCase = true) -> "$path/models"
                else -> "$path/v1/models"
            }
            ModelDiscoveryProtocol.GEMINI -> {
                if (!base.host.equals(GEMINI_API_HOST, true) || effectivePort(base) != 443 || path !in GEMINI_API_PATHS) {
                    throw ModelDirectoryException("Gemini 原生目录需要官方 Gemini API 地址。")
                }
                "/v1beta/models"
            }
            ModelDiscoveryProtocol.DASHSCOPE -> {
                if (!isDashScopeInferenceOrigin(base) || path !in DASHSCOPE_API_PATHS) {
                    throw ModelDirectoryException("请使用百炼控制台提供的同工作空间兼容地址，或手动填写模型 ID。")
                }
                "/api/v1/models"
            }
        }
        return HttpUrl.Builder()
            .scheme("https")
            .host(base.host)
            .port(if (base.port == -1) 443 else base.port)
            .encodedPath(modelsPath)
            .apply { if (protocol == ModelDiscoveryProtocol.GEMINI) addQueryParameter("pageSize", "100") }
            .build()
    }

    private fun authHeaders(apiKey: String, protocol: ModelDiscoveryProtocol): Map<String, String> = when (protocol) {
        ModelDiscoveryProtocol.OPENAI_COMPATIBLE, ModelDiscoveryProtocol.DASHSCOPE -> mapOf("Authorization" to "Bearer $apiKey")
        ModelDiscoveryProtocol.ANTHROPIC -> mapOf("x-api-key" to apiKey, "anthropic-version" to ANTHROPIC_VERSION)
        ModelDiscoveryProtocol.GEMINI -> mapOf("x-goog-api-key" to apiKey)
    }

    private fun pageUrl(base: HttpUrl, protocol: ModelDiscoveryProtocol, cursor: String?, page: Int): HttpUrl =
        base.newBuilder().apply {
            when (protocol) {
                ModelDiscoveryProtocol.OPENAI_COMPATIBLE -> if (cursor != null) addQueryParameter("after", cursor)
                ModelDiscoveryProtocol.ANTHROPIC -> {
                    addQueryParameter("limit", "100")
                    if (cursor != null) addQueryParameter("after_id", cursor)
                }
                ModelDiscoveryProtocol.GEMINI -> if (cursor != null) addQueryParameter("pageToken", cursor)
                ModelDiscoveryProtocol.DASHSCOPE -> {
                    addQueryParameter("capabilities", "TG")
                    addQueryParameter("page_no", page.toString())
                    addQueryParameter("page_size", DASHSCOPE_PAGE_SIZE.toString())
                }
            }
        }.build()

    private fun parsePage(body: String, protocol: ModelDiscoveryProtocol, pageNumber: Int): ModelPage {
        val tokens = JSONTokener(body)
        val json = tokens.nextValue() as JSONObject
        check(tokens.nextClean() == '\u0000')
        if (json.has("error") && !json.isNull("error")) throw ModelDirectoryException("服务返回了目录错误。")
        val output = if (protocol == ModelDiscoveryProtocol.DASHSCOPE) {
            check(json.opt("success") == true)
            json.getJSONObject("output")
        } else json
        val entries = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE, ModelDiscoveryProtocol.ANTHROPIC -> json.optJSONArray("data")
            ModelDiscoveryProtocol.GEMINI -> json.optJSONArray("models")
            ModelDiscoveryProtocol.DASHSCOPE -> output.optJSONArray("models")
        } ?: throw ModelDirectoryException("模型目录响应缺少模型列表，未更新缓存。")

        val modelIds = buildList {
            for (index in 0 until entries.length()) {
                val model = entries.getJSONObject(index)
                val id = when (protocol) {
                    ModelDiscoveryProtocol.GEMINI -> {
                        if (model.has("supportedGenerationMethods") &&
                            !model.getJSONArray("supportedGenerationMethods").containsString("generateContent")) continue
                        (model.opt("name") as? String)?.takeIf { it.startsWith("models/") }?.removePrefix("models/")
                    }
                    ModelDiscoveryProtocol.DASHSCOPE -> {
                        val metadata = model.optJSONObject("inference_metadata")
                        if (metadata != null && !supportsTextModalities(metadata, "request_modality", "response_modality")) continue
                        model.opt("model") as? String
                    }
                    else -> {
                        if (model.has("input_modalities") || model.has("output_modalities")) {
                            if (!supportsTextModalities(model, "input_modalities", "output_modalities")) continue
                        } else if (protocol == ModelDiscoveryProtocol.ANTHROPIC) {
                            val features = model.optJSONObject("capabilities")
                            if (features != null && features.has("messages") &&
                                features.optJSONObject("messages")?.opt("supported") == false) continue
                        }
                        model.opt("id") as? String
                    }
                } ?: continue
                if (isDirectoryModelId(id)) add(id)
            }
        }.distinct()
        val nextCursor = when (protocol) {
            ModelDiscoveryProtocol.OPENAI_COMPATIBLE, ModelDiscoveryProtocol.ANTHROPIC -> when (json.opt("has_more")) {
                null, false -> null
                true -> (json.opt("last_id") as? String)?.takeIf(String::isNotBlank)
                    ?: throw ModelDirectoryException("模型目录分页信息无效。")
                else -> throw ModelDirectoryException("模型目录分页信息无效。")
            }
            ModelDiscoveryProtocol.GEMINI -> when (val token = json.opt("nextPageToken")) {
                null, JSONObject.NULL -> null
                is String -> token.takeIf(String::isNotBlank)
                else -> throw ModelDirectoryException("模型目录分页信息无效。")
            }
            ModelDiscoveryProtocol.DASHSCOPE -> {
                val size = output.getInt("page_size")
                val total = output.getInt("total")
                check(output.getInt("page_no") == pageNumber && size == DASHSCOPE_PAGE_SIZE && total >= 0)
                check(entries.length() > 0 || total <= (pageNumber - 1) * size)
                (pageNumber + 1).toString().takeIf { pageNumber.toLong() * size < total }
            }
        }
        return ModelPage(modelIds, nextCursor)
    }

    private fun JSONArray.containsString(value: String): Boolean = (0 until length()).any { opt(it) == value }

    private fun supportsTextModalities(model: JSONObject, input: String, output: String): Boolean =
        listOf(input, output).all { field -> model.isNull(field) ||
            model.getJSONArray(field).let { it.containsString("text") || it.containsString("Text") } }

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
        const val DASHSCOPE_PAGE_SIZE = 100
        const val MAX_RESPONSE_CHARACTERS = 1_000_000
    }
}

internal const val GEMINI_API_HOST = "generativelanguage.googleapis.com"
private val GEMINI_API_PATHS = setOf("", "/v1beta", "/v1beta/models", "/v1beta/openai", "/v1beta/openai/chat/completions")
private val DASHSCOPE_API_PATHS = setOf("", "/compatible-mode/v1", "/compatible-mode/v1/chat/completions", "/api/v1/models")

internal fun isDashScopeInferenceOrigin(base: URI): Boolean = (base.port == -1 || base.port == 443) &&
    base.host.orEmpty().lowercase().let { host ->
        host in setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com") ||
            host.matches(Regex("[a-z0-9-]+\\.[a-z0-9-]+\\.maas\\.aliyuncs\\.com"))
    }

internal fun isDirectoryModelId(id: String): Boolean = id.isNotBlank() && id.length <= 256 && id == id.trim() &&
    id.none { it.isISOControl() || it.category == CharCategory.FORMAT }

private fun directoryHttpError(code: Int): ModelDirectoryException {
    val detail = when (code) {
        in 300..399 -> "已阻止模型目录重定向"
        401, 403 -> "目录鉴权失败，请检查文本 Key 与账号权限"
        404, 405, 501 -> "此地址未提供受支持的模型目录，请手动填写模型 ID"
        429 -> "目录请求受限，请稍后重试"
        else -> "模型目录请求失败"
    }
    return ModelDirectoryException("$detail（HTTP $code）。", code)
}

internal object OkHttpModelDirectoryTransport : ModelDirectoryTransport {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    override suspend fun get(url: String, headers: Map<String, String>): HttpResponse =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(url).get().apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val body = if (it.isSuccessful) it.body?.byteStream()?.let(::readLimited).orEmpty() else ""
                            HttpResponse(it.code, body, it.request.url.toString())
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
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
        if (output.size() > MAX_RESPONSE_BYTES) throw ModelDirectoryException("模型目录响应过大。")
        output.toString(Charsets.UTF_8.name())
    }

    private const val MAX_RESPONSE_BYTES = 1_000_000
}
