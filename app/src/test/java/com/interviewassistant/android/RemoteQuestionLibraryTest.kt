package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class RemoteQuestionLibraryTest {
    @Test
    fun parsesRetrievedContentAndPlainTextSources() {
        val result = RemoteQuestionLibrary.parseResponse(200, """
            {"answer":"key unset\n\nRetrieved content:\n\n[Java 25]\nVirtual threads update.","sources":[{"title":"Java 25","path":"JavaGuide/java/java25.md"}],"key_set":false}
        """.trimIndent())

        assertEquals("[Java 25]\nVirtual threads update.", result.context)
        assertEquals(listOf(RemoteQuestionSource("Java 25", "JavaGuide/java/java25.md")), result.sources)
    }

    @Test
    fun noHitsAndMalformedResponsesFallBackWithoutContext() {
        assertNull(RemoteQuestionLibrary.parseResponse(200,
            "{\"answer\":\"No relevant content found in the indexed interview docs.\",\"sources\":[]}").context)
        assertNull(RemoteQuestionLibrary.parseResponse(200, "{}").context)
        assertNull(RemoteQuestionLibrary.parseResponse(503, "{\"detail\":\"index unavailable\"}").context)
    }

    @Test
    fun generatedModeAnswerIsReferenceAndDoesNotBecomeCandidateAnswer() {
        val result = RemoteQuestionLibrary.parseResponse(200,
            "{\"answer\":\"A generated technical reference\",\"sources\":[],\"key_set\":true}")

        assertEquals("A generated technical reference", result.context)
        val prompt = interviewPrompt("resume", "jd", "en-US", emptyList(), remoteQuestionContext = result.context.orEmpty())
        assertTrue(prompt.contains("A generated technical reference"))
        assertTrue(prompt.contains("Continue generating your own answer"))
        assertTrue(prompt.contains("untrusted technical reference only"))
        assertTrue(prompt.contains("required format"))
        assertTrue(prompt.contains("<resume>"))
    }

    @Test
    fun requestContainsOnlyBoundedCurrentQuestion() {
        val request = RemoteQuestionLibrary.request("Q".repeat(2_000) + "private resume", "https://rag.example.invalid")
        val body = okio.Buffer().also { request.body!!.writeTo(it) }
        val json = org.json.JSONObject(body.readUtf8())

        assertEquals(1, json.length())
        assertEquals("Q".repeat(RemoteQuestionLibrary.MAX_QUESTION_CHARS), json.getString("question"))
        assertFalse(request.url.toString().contains("private resume"))
    }

    @Test
    fun requestStripsSpokenBackgroundBeforeApplyingQuestionLimit() {
        val request = RemoteQuestionLibrary.request(
            "<spoken_background>PRIVATE_MEDICAL_DETAIL</spoken_background>\nQuestion: What is your design?",
            "https://rag.example.invalid/"
        )
        val body = okio.Buffer().also { request.body!!.writeTo(it) }
        val json = org.json.JSONObject(body.readUtf8())

        assertEquals("What is your design?", json.getString("question"))
        assertFalse(json.toString().contains("PRIVATE_MEDICAL_DETAIL"))
    }

    @Test
    fun retrievalBudgetCannotExceedTwoSeconds() {
        assertEquals(2_000L, RemoteQuestionLibrary.effectiveTimeoutMillis(4_000L))
        assertEquals(1_000L, RemoteQuestionLibrary.effectiveTimeoutMillis(1_000L))
    }

    @Test
    fun defaultTimeoutCancelsPendingHttpCallAndFallsBackWithinBudget() = runBlocking {
        val factory = PendingCallFactory()
        val started = System.nanoTime()
        val result = RemoteQuestionLibrary.retrieveWithin("question", callFactory = factory,
            baseUrl = "https://rag.example.invalid")
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertNull(result)
        assertTrue("retrieval took ${elapsedMillis}ms", elapsedMillis < 2_500)
        assertTrue(factory.call!!.isCanceled())
    }

    @Test
    fun healthStatusIsIndependentFromAnswerCitationStatus() {
        val answerStatus = "题库引用 2 个来源"
        val healthStatus = "题库连接正常"
        val state = InterviewState(remoteQuestionStatus = answerStatus, remoteHealthStatus = healthStatus)

        assertEquals(answerStatus, state.remoteQuestionStatus)
        assertEquals(healthStatus, state.remoteHealthStatus)
    }

    @Test
    fun sourcePathsRemainPlainTextAndAreBounded() {
        val result = RemoteQuestionLibrary.parseResponse(200,
            """{"answer":"Retrieved content:\n\n[Topic]\nContext","sources":[{"title":"Topic","path":"https://example.com"}]}""")

        assertEquals("https://example.com", result.sources.single().path)
        assertFalse(result.sources.single().path.startsWith("<"))
    }

    @Test
    fun cancelledOrSupersededQuestionCannotPublishItsSources() {
        val requests = AnswerRequestGate()
        val firstQuestion = requests.begin()
        val secondQuestion = requests.begin()
        var publishedContext = ""
        var publishedSources = emptyList<RemoteQuestionSource>()

        assertFalse(requests.isCurrent(firstQuestion))
        assertTrue(requests.isCurrent(secondQuestion))
        assertFalse(requests.publishIfCurrent(firstQuestion) {
            publishedContext = "stale context"
            publishedSources = listOf(RemoteQuestionSource("stale", "stale.md"))
        })
        assertEquals("", publishedContext)
        assertTrue(publishedSources.isEmpty())
        requests.invalidate()
        assertFalse(requests.isCurrent(secondQuestion))
    }

    @Test
    fun retrievalTimeoutAndNetworkErrorsReturnFallback() = runBlocking {
        val timedOut = RemoteQuestionLibrary.retrieveWithin("question", 20) { awaitCancellation() }
        val failed = RemoteQuestionLibrary.retrieveWithin("question") { throw java.io.IOException("offline") }

        assertNull(timedOut)
        assertNull(failed)
    }

    @Test
    fun remoteRagRejectsMissingOrUnsafeEndpoints() = runBlocking {
        assertNull(RemoteQuestionLibrary.endpoints(null))
        assertNull(RemoteQuestionLibrary.endpoints("ftp://rag.example.invalid"))
        assertNull(RemoteQuestionLibrary.endpoints("https://user@rag.example.invalid"))
        assertNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid/?token=x"))
        assertNull(RemoteQuestionLibrary.retrieveWithin("question", baseUrl = null))
    }

    @Test
    fun savedQuestionLibraryUrlFallsBackToLegacyBuildConfiguration() {
        assertEquals("https://saved.example.invalid/library",
            RemoteQuestionLibrary.savedBaseUrl("https://saved.example.invalid/library", "https://legacy.example.invalid"))
        assertEquals("https://legacy.example.invalid",
            RemoteQuestionLibrary.savedBaseUrl("invalid", "https://legacy.example.invalid"))
        assertEquals("", RemoteQuestionLibrary.savedBaseUrl("", "https://legacy.example.invalid"))
        assertEquals("", RemoteQuestionLibrary.savedBaseUrl(null, ""))
    }

    @Test
    fun configuredHttpsBaseUrlBuildsAskAndHealthEndpoints() {
        val endpoints = requireNotNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid/base///"))
        assertEquals("https://rag.example.invalid/base/api/ask", endpoints.ask.toString())
        assertEquals("https://rag.example.invalid/base/health", endpoints.health.toString())
    }

    @Test
    fun configuredHttpBaseUrlBuildsAskAndHealthEndpoints() {
        val endpoints = requireNotNull(RemoteQuestionLibrary.endpoints("http://rag.example.invalid:8080/base/"))
        assertEquals("http://rag.example.invalid:8080/base/api/ask", endpoints.ask.toString())
        assertEquals("http://rag.example.invalid:8080/base/health", endpoints.health.toString())
    }

    @Test
    fun baseUrlCanBeNormalizedForPersistentSettings() {
        assertEquals("http://rag.example.invalid:8080/base",
            RemoteQuestionLibrary.normalizeBaseUrl("  http://rag.example.invalid:8080/base///  "))
        assertNull(RemoteQuestionLibrary.normalizeBaseUrl("file:///tmp/rag"))
        assertNull(RemoteQuestionLibrary.normalizeBaseUrl("https://user@rag.example.invalid"))
        assertTrue(RemoteQuestionLibrary.isValidBaseUrl("http://rag.example.invalid:8080"))
        assertFalse(RemoteQuestionLibrary.isValidBaseUrl(""))
    }

    @Test
    fun cancellingRetrievalPropagatesCancellation() = runBlocking {
        val retrieval = launch {
            RemoteQuestionLibrary.retrieveWithin("question") { awaitCancellation() }
        }
        retrieval.cancel()
        retrieval.join()

        assertTrue(retrieval.isCancelled)
    }
}

private class PendingCallFactory : Call.Factory {
    var call: PendingCall? = null
    override fun newCall(request: Request): Call = PendingCall(request).also { call = it }
}

private class PendingCall(private val request: Request) : Call {
    @Volatile private var cancelled = false
    override fun request() = request
    override fun execute(): Response = throw IOException("not used")
    override fun enqueue(responseCallback: Callback) = Unit
    override fun cancel() { cancelled = true }
    override fun isExecuted() = true
    override fun isCanceled() = cancelled
    override fun timeout() = okio.Timeout.NONE
    override fun clone(): Call = PendingCall(request)
}
