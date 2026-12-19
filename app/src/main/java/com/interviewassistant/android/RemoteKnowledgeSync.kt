package com.interviewassistant.android

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class RemoteExportFailure {
    EXPORT_UNSUPPORTED,
    CONNECTIVITY,
    TIMEOUT,
    HTTP_STATUS,
    MALFORMED_RESPONSE,
    EMPTY_RESPONSE,
    TOO_LARGE,
    INVALID_URL,
    BUSY,
    STORAGE_FAILURE,
}

internal data class RemoteExportDocument(
    val key: String,
    val id: String,
    val title: String,
    val path: String,
    val content: String,
    val updatedAt: String = "",
    val sha256: String = "",
)

internal data class RemoteExportPayload(
    val version: String = "",
    val exportedAt: String = "",
    val documents: List<RemoteExportDocument>,
)

internal data class RemoteExportResult(
    val payload: RemoteExportPayload? = null,
    val failure: RemoteExportFailure? = null,
    val httpStatus: Int? = null,
    val message: String = "",
    val elapsedMillis: Long = 0L,
) {
    val failed: Boolean get() = failure != null
}

internal sealed interface RemoteExportHttpResult {
    data class Success(val statusCode: Int, val body: String) : RemoteExportHttpResult
    data class Failure(
        val failure: RemoteExportFailure,
        val httpStatus: Int? = null,
    ) : RemoteExportHttpResult
}

/**
 * Injectable transport for `GET <baseUrl>/api/export`. Production uses [OkHttpRemoteExportTransport];
 * tests inject an offline fake. Implementations must never send a request body or local private data.
 */
internal interface RemoteExportTransport {
    suspend fun fetch(url: HttpUrl, maxBytes: Int): RemoteExportHttpResult
}

internal object RemoteKnowledgeSync {
    const val EXPORT_PATH: String = "api/export"
    const val MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024
    const val MAX_DOCUMENTS: Int = 200

    /** Per-document content bound reusing the parser-side webpage text budget. */
    const val MAX_DOCUMENT_CONTENT_CHARS: Int = KnowledgeTextLimits.MAX_WEBPAGE_BYTES

    private val DOCUMENT_ARRAY_KEYS = listOf("documents", "items", "docs")

    private class ExportTooLargeException : Exception()

    fun parseExport(
        statusCode: Int,
        body: String,
        byteLength: Int = body.toByteArray(Charsets.UTF_8).size,
    ): RemoteExportResult {
        when (statusCode) {
            404, 405, 501 -> return RemoteExportResult(
                failure = RemoteExportFailure.EXPORT_UNSUPPORTED,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.EXPORT_UNSUPPORTED, statusCode),
            )
            !in 200..299 -> return RemoteExportResult(
                failure = RemoteExportFailure.HTTP_STATUS,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.HTTP_STATUS, statusCode),
            )
        }
        if (byteLength > MAX_RESPONSE_BYTES) {
            return RemoteExportResult(
                failure = RemoteExportFailure.TOO_LARGE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.TOO_LARGE, statusCode),
            )
        }
        return try {
            parseBody(statusCode, body)
        } catch (_: ExportTooLargeException) {
            RemoteExportResult(
                failure = RemoteExportFailure.TOO_LARGE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.TOO_LARGE, statusCode),
            )
        } catch (_: Exception) {
            RemoteExportResult(
                failure = RemoteExportFailure.MALFORMED_RESPONSE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.MALFORMED_RESPONSE, statusCode),
            )
        }
    }

    private fun parseBody(statusCode: Int, body: String): RemoteExportResult {
        if (body.isBlank()) {
            return RemoteExportResult(
                failure = RemoteExportFailure.MALFORMED_RESPONSE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.MALFORMED_RESPONSE, statusCode),
            )
        }
        val root = JSONObject(body)
        val array = DOCUMENT_ARRAY_KEYS.firstNotNullOfOrNull { key ->
            if (!root.has(key) || root.isNull(key)) null else root.opt(key) as? JSONArray
        } ?: return RemoteExportResult(
            failure = RemoteExportFailure.MALFORMED_RESPONSE,
            httpStatus = statusCode,
            message = userMessage(RemoteExportFailure.MALFORMED_RESPONSE, statusCode),
        )
        if (array.length() > MAX_DOCUMENTS) {
            return RemoteExportResult(
                failure = RemoteExportFailure.TOO_LARGE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.TOO_LARGE, statusCode),
            )
        }
        if (array.length() == 0) {
            return RemoteExportResult(
                failure = RemoteExportFailure.EMPTY_RESPONSE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.EMPTY_RESPONSE, statusCode),
            )
        }
        val documents = LinkedHashMap<String, RemoteExportDocument>()
        for (index in 0 until array.length()) {
            val item = array.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("Invalid export document at $index")
            val document = parseDocument(item)
            // Deduplicate by stable remote key (id, falling back to path); last entry wins.
            documents[document.key] = document
        }
        if (documents.isEmpty()) {
            return RemoteExportResult(
                failure = RemoteExportFailure.EMPTY_RESPONSE,
                httpStatus = statusCode,
                message = userMessage(RemoteExportFailure.EMPTY_RESPONSE, statusCode),
            )
        }
        return RemoteExportResult(
            payload = RemoteExportPayload(
                version = optionalScalar(root, "version"),
                exportedAt = optionalScalar(root, "exportedAt"),
                documents = documents.values.toList(),
            ),
            httpStatus = statusCode,
        )
    }

    private fun parseDocument(item: JSONObject): RemoteExportDocument {
        val id = optionalString(item, "id").trim().take(200)
        val path = optionalString(item, "path").trim().take(500)
        val key = id.ifBlank { path }
        require(key.isNotBlank()) { "Export document missing id and path" }
        val content = optionalString(item, "content")
        require(content.isNotBlank()) { "Export document missing content" }
        if (content.length > MAX_DOCUMENT_CONTENT_CHARS) throw ExportTooLargeException()
        val fallbackTitle = path.substringAfterLast('/').substringBeforeLast('.')
            .ifBlank { path.substringAfterLast('/') }
            .ifBlank { id }
            .ifBlank { "远程文档" }
        val title = optionalString(item, "title").trim()
            .ifBlank { fallbackTitle }
            .take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
        val sha256 = optionalString(item, "sha256").trim().take(128)
        return RemoteExportDocument(
            key = key,
            id = id,
            title = title,
            path = path,
            content = content,
            updatedAt = optionalScalar(item, "updatedAt"),
            sha256 = sha256,
        )
    }

    private fun optionalString(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        val value = json.opt(key)
        require(value is String) { "Expected string field $key" }
        return value
    }

    private fun optionalScalar(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        return when (val value = json.opt(key)) {
            is String -> value.trim().take(120)
            is Number, is Boolean -> value.toString()
            else -> ""
        }
    }

    fun userMessage(failure: RemoteExportFailure, httpStatus: Int? = null): String = when (failure) {
        RemoteExportFailure.EXPORT_UNSUPPORTED ->
            "远程服务尚未提供 /api/export 导出接口（HTTP ${httpStatus ?: "?"}），未修改本地已同步内容；/api/ask 与本地知识库不受影响。"
        RemoteExportFailure.CONNECTIVITY ->
            "无法连接远程服务，未修改本地已同步内容。"
        RemoteExportFailure.TIMEOUT ->
            "远程同步请求超时，未修改本地已同步内容。"
        RemoteExportFailure.HTTP_STATUS ->
            "远程服务返回 HTTP ${httpStatus ?: "?"}，未修改本地已同步内容。"
        RemoteExportFailure.MALFORMED_RESPONSE ->
            "远程导出内容格式无效（缺少有效的文档数组），未修改本地已同步内容。"
        RemoteExportFailure.EMPTY_RESPONSE ->
            "远程导出内容为空（没有文档），未修改本地已同步内容。"
        RemoteExportFailure.TOO_LARGE ->
            "远程导出内容超过大小或数量限制，未修改本地已同步内容。"
        RemoteExportFailure.INVALID_URL ->
            "远程题库地址无效，请先在设置中配置有效的 http/https 远程地址。"
        RemoteExportFailure.BUSY ->
            "远程同步正在进行，请稍候。"
        RemoteExportFailure.STORAGE_FAILURE ->
            "本地知识库保存失败，远程同步未生效，已保留原有内容。"
    }
}

internal class OkHttpRemoteExportTransport(
    private val callFactory: Call.Factory = defaultClient,
) : RemoteExportTransport {
    override suspend fun fetch(url: HttpUrl, maxBytes: Int): RemoteExportHttpResult {
        val request = buildRequest(url)
        return suspendCancellableCoroutine { continuation ->
            val call = callFactory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val failure = if (e is SocketTimeoutException ||
                        (e is InterruptedIOException && e.message?.contains("timeout", ignoreCase = true) == true)
                    ) {
                        RemoteExportFailure.TIMEOUT
                    } else {
                        RemoteExportFailure.CONNECTIVITY
                    }
                    continuation.resume(RemoteExportHttpResult.Failure(failure))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        if (!continuation.isActive) return
                        val status = res.code
                        if (status !in 200..299) {
                            continuation.resume(RemoteExportHttpResult.Success(status, ""))
                            return
                        }
                        val declaredLength = res.header("Content-Length")?.toLongOrNull()
                        if (declaredLength != null && declaredLength > maxBytes) {
                            continuation.resume(
                                RemoteExportHttpResult.Failure(RemoteExportFailure.TOO_LARGE, status),
                            )
                            return
                        }
                        try {
                            val body = res.body
                            if (body == null) {
                                continuation.resume(RemoteExportHttpResult.Success(status, ""))
                                return
                            }
                            val output = ByteArrayOutputStream()
                            val buffer = ByteArray(8_192)
                            val input = body.byteStream()
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (output.size() + count > maxBytes) {
                                    call.cancel()
                                    if (continuation.isActive) {
                                        continuation.resume(
                                            RemoteExportHttpResult.Failure(RemoteExportFailure.TOO_LARGE, status),
                                        )
                                    }
                                    return
                                }
                                output.write(buffer, 0, count)
                            }
                            val text = output.toByteArray().toString(Charsets.UTF_8)
                            if (continuation.isActive) {
                                continuation.resume(RemoteExportHttpResult.Success(status, text))
                            }
                        } catch (error: IOException) {
                            if (!continuation.isActive) return
                            val failure = if (error is SocketTimeoutException) {
                                RemoteExportFailure.TIMEOUT
                            } else {
                                RemoteExportFailure.CONNECTIVITY
                            }
                            continuation.resume(RemoteExportHttpResult.Failure(failure, status))
                        } catch (_: Exception) {
                            if (continuation.isActive) {
                                continuation.resume(RemoteExportHttpResult.Failure(RemoteExportFailure.CONNECTIVITY, status))
                            }
                        }
                    }
                }
            })
        }
    }

    companion object {
        internal val defaultClient: OkHttpClient = InterviewNetwork.client.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

        /**
         * Explicit GET request with no body, no credentials, no cookies and no query parameters.
         * Local resumes, JDs and private documents are never attached.
         */
        internal fun buildRequest(url: HttpUrl): Request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "InterviewAssistantAndroid-LocalKnowledge")
            .get()
            .build()
    }
}
