package com.interviewassistant.android

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.resume

internal data class RemoteQuestionSource(val title: String, val path: String)
internal data class RemoteQuestionResult(val context: String?, val sources: List<RemoteQuestionSource>)
internal data class RemoteQuestionEndpoints(val ask: HttpUrl, val health: HttpUrl)

internal object RemoteQuestionLibrary {
    val configuredBaseUrl: String get() = BuildConfig.RAG_BASE_URL
    val isConfigured: Boolean get() = endpoints(configuredBaseUrl) != null
    const val MAX_QUESTION_CHARS = 800
    const val INTERACTIVE_TIMEOUT_MILLIS = 2_000L

    internal fun normalizeBaseUrl(baseUrl: String): String? {
        val normalized = baseUrl.trim().trimEnd('/')
        return normalized.takeIf { it.isNotBlank() && endpoints(it) != null }
    }

    internal fun isValidBaseUrl(baseUrl: String): Boolean = normalizeBaseUrl(baseUrl) != null

    internal fun savedBaseUrl(savedBaseUrl: String?, legacyBaseUrl: String): String {
        if (savedBaseUrl == "") return ""
        return normalizeBaseUrl(savedBaseUrl.orEmpty()) ?: normalizeBaseUrl(legacyBaseUrl).orEmpty()
    }

    private val client = InterviewNetwork.client.newBuilder()
        .connectTimeout(INTERACTIVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .readTimeout(INTERACTIVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .callTimeout(INTERACTIVE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .build()

    internal fun endpoints(baseUrl: String?): RemoteQuestionEndpoints? {
        val parsed = baseUrl?.trim()?.trimEnd('/')?.toHttpUrlOrNull() ?: return null
        if (parsed.scheme !in setOf("http", "https") || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.query != null || parsed.fragment != null) return null
        return RemoteQuestionEndpoints(
            parsed.newBuilder().addPathSegments("api/ask").build(),
            parsed.newBuilder().addPathSegments("health").build(),
        )
    }

    internal fun currentQuestion(question: String): String {
        val marker = Regex("(?s)^\\s*<spoken_background>.*?</spoken_background>\\s*Question:\\s*")
        return question.replaceFirst(marker, "").trim().take(MAX_QUESTION_CHARS)
    }

    fun request(question: String, baseUrl: String): Request = Request.Builder()
        .url(requireNotNull(endpoints(baseUrl)).ask)
        .header("Content-Type", "application/json; charset=utf-8")
        .post(JSONObject().put("question", currentQuestion(question))
            .toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        .build()

    fun parseResponse(statusCode: Int, body: String): RemoteQuestionResult {
        if (statusCode !in 200..299) return RemoteQuestionResult(null, emptyList())
        return runCatching {
            val json = JSONObject(body)
            val answer = json.optString("answer").trim()
            val context = if (json.optBoolean("key_set")) answer.takeIf(String::isNotBlank)
            else answer.substringAfter("Retrieved content:", "").trim().takeIf(String::isNotBlank)
                ?.takeUnless { it.startsWith("No relevant content found", ignoreCase = true) }
            val sources = json.optJSONArray("sources")?.let { array ->
                (0 until minOf(array.length(), 5)).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val title = item.optString("title").trim().take(160)
                    val path = item.optString("path").trim().take(240)
                    if (title.isBlank() || path.isBlank()) null else RemoteQuestionSource(title, path)
                }
            }.orEmpty()
            RemoteQuestionResult(context, if (context == null) emptyList() else sources)
        }.getOrElse { RemoteQuestionResult(null, emptyList()) }
    }

    suspend fun retrieve(question: String, baseUrl: String): RemoteQuestionResult =
        execute(request(question, baseUrl), ::parseResponse)

    internal fun effectiveTimeoutMillis(requested: Long): Long =
        requested.coerceAtMost(INTERACTIVE_TIMEOUT_MILLIS).coerceAtLeast(1L)

    suspend fun retrieveWithin(
        question: String,
        timeoutMillis: Long = INTERACTIVE_TIMEOUT_MILLIS,
        callFactory: Call.Factory = client,
        baseUrl: String? = configuredBaseUrl,
        retrieve: (suspend (String) -> RemoteQuestionResult)? = null,
    ): RemoteQuestionResult? {
        if (retrieve == null && endpoints(baseUrl) == null) return null
        return withTimeoutOrNull(effectiveTimeoutMillis(timeoutMillis)) {
            try {
                retrieve?.invoke(question) ?: execute(request(question, requireNotNull(baseUrl)), ::parseResponse, callFactory)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun checkHealth(baseUrl: String = configuredBaseUrl): Boolean {
        val endpoints = requireNotNull(endpoints(baseUrl))
        val request = Request.Builder().url(endpoints.health).get().build()
        return execute(request, { status, body ->
            status in 200..299 && runCatching {
                val json = JSONObject(body)
                json.optString("status") == "ok" && json.optBoolean("index_exists")
            }.getOrDefault(false)
        })
    }

    suspend fun checkHealthWithin(
        timeoutMillis: Long = INTERACTIVE_TIMEOUT_MILLIS,
        baseUrl: String = configuredBaseUrl,
    ): Boolean? {
        if (endpoints(baseUrl) == null) return false
        return withTimeoutOrNull(effectiveTimeoutMillis(timeoutMillis)) {
            try {
                checkHealth(baseUrl)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    private suspend fun <T> execute(request: Request, parse: (Int, String) -> T, callFactory: Call.Factory = client): T =
        suspendCancellableCoroutine { continuation ->
            val call = callFactory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(parse(0, ""))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val body = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
                        if (continuation.isActive) continuation.resume(parse(it.code, body))
                    }
                }
            })
        }
}
