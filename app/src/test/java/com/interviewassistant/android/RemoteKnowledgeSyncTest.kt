package com.interviewassistant.android

import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class RemoteKnowledgeSyncTest {
    private class FakeTransport(
        var handler: suspend (HttpUrl) -> RemoteExportHttpResult,
    ) : RemoteExportTransport {
        val requests = ArrayList<HttpUrl>()
        override suspend fun fetch(url: HttpUrl, maxBytes: Int): RemoteExportHttpResult {
            requests.add(url)
            return handler(url)
        }
    }

    private class FailingHttpClient : KnowledgeHttpClient {
        override suspend fun get(url: String, maxBytes: Int, accept: String?): KnowledgeHttpResult =
            error("unexpected HTTP call: $url")
    }

    private fun newController(
        storage: LocalKnowledgeStorage = InMemoryKnowledgeStorage(),
        transport: RemoteExportTransport,
        now: () -> Long = { 1_700_000_000_000L },
    ): LocalKnowledgeController = LocalKnowledgeController(
        storage = storage,
        remoteImporter = KnowledgeRemoteImporter(FailingHttpClient(), now = now),
        semanticEncoder = HashedKnowledgeSemanticEncoder(),
        now = now,
        ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        remoteSyncTransport = transport,
    )

    private fun exportPayload(vararg documents: String): String =
        """{"version":1,"exportedAt":"2026-12-18T00:00:00Z","documents":[${documents.joinToString(",")}]}"""

    private fun document(
        id: String,
        title: String,
        path: String,
        content: String,
        sha256: String = "",
    ): String {
        val sha = if (sha256.isBlank()) "" else ",\"sha256\":\"$sha256\""
        val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"id":"$id","title":"$title","path":"$path","content":"$escaped","updatedAt":1700000000000$sha}"""
    }

    private fun success(body: String): RemoteExportHttpResult =
        RemoteExportHttpResult.Success(200, body)

    @Test
    fun endpointConstructionAndInvalidUrlRejection() = runBlocking {
        val https = requireNotNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid/base///"))
        assertEquals("https://rag.example.invalid/base/api/export", https.export.toString())
        assertEquals("https://rag.example.invalid/base/api/ask", https.ask.toString())
        assertEquals("https://rag.example.invalid/base/health", https.health.toString())

        val http = requireNotNull(RemoteQuestionLibrary.endpoints("http://rag.example.invalid:8080"))
        assertEquals("http://rag.example.invalid:8080/api/export", http.export.toString())

        assertNull(RemoteQuestionLibrary.endpoints("ftp://rag.example.invalid"))
        assertNull(RemoteQuestionLibrary.endpoints("https://user:pass@rag.example.invalid"))
        assertNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid/?token=x"))
        assertNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid/#frag"))

        val transport = FakeTransport { error("must not issue network request") }
        val controller = newController(transport = transport)
        val invalid = controller.syncRemoteContent("ftp://rag.example.invalid")
        assertFalse(invalid.successful)
        assertEquals(RemoteExportFailure.INVALID_URL.name, invalid.statusCode)
        assertEquals(0, invalid.uploadedDocumentCount)
        assertTrue(transport.requests.isEmpty())
        assertTrue(controller.state.value.libraries.isEmpty())
    }

    @Test
    fun firstSyncImportsDocumentsAndLocalRetrievalFindsThemWithProvenance() = runBlocking {
        val body = exportPayload(
            document(
                id = "doc-1",
                title = "Redis cache",
                path = "redis.md",
                content = "# Redis\n\nRedis cache penetration is mitigated with bloom filters.",
            ),
            document(
                id = "doc-2",
                title = "Kafka queue",
                path = "kafka.txt",
                content = "Kafka message queue partitions and consumer groups.",
            ),
        )
        val transport = FakeTransport { success(body) }
        val controller = newController(transport = transport)

        val result = controller.syncRemoteContent("https://rag.example.invalid/base")
        assertTrue(result.successful)
        assertEquals("SYNCED", result.statusCode)
        assertEquals(2, result.addedCount)
        assertEquals(0, result.updatedCount)
        assertEquals(0, result.unchangedCount)
        assertEquals(0, result.removedCount)
        assertEquals(2, result.documentCount)
        assertEquals(0, result.uploadedDocumentCount)
        assertEquals(1_700_000_000_000L, result.lastSyncedAtEpochMs)
        assertEquals(listOf("https://rag.example.invalid/base/api/export"), transport.requests.map { it.toString() })

        val library = controller.state.value.libraries.single { it.id == LocalKnowledgeController.REMOTE_SYNC_LIBRARY_ID }
        assertEquals(2, library.documentCount)
        assertEquals("https://rag.example.invalid/base", library.description.substringAfter("· "))

        controller.setLibrarySelectedForSession(library.id, true)
        val outcome = controller.search("Redis cache penetration")
        assertTrue(outcome.hits.isNotEmpty())
        val hit = outcome.hits.first { it.source.documentId == library.documents.first { it.sourcePath == "redis.md" }.id }
        assertEquals(LocalKnowledgeController.REMOTE_SYNC_LIBRARY_ID, hit.source.libraryId)
        assertEquals("Redis cache", hit.source.documentTitle)
        assertEquals(KnowledgeSourceType.MARKDOWN, hit.source.sourceType)
        assertEquals("redis.md", hit.source.sourcePath)
        assertEquals("doc-1", hit.source.metadata["remoteDocumentKey"])
        assertTrue(hit.chunk.attribution.contains("远程同步"))
        val rendered = localKnowledgeSourceDisplayEntries(listOf(hit.source)).single()
        assertTrue(rendered.contains("Redis cache"))
        assertTrue(rendered.contains(library.name))
    }

    @Test
    fun incrementalResyncSkipsUnchangedUpdatesModifiedPrunesRemovedAndLeavesOtherLibrariesUntouched() = runBlocking {
        val userDocument = KnowledgeDocument(
            id = "doc-user",
            title = "Private notes",
            sourceType = KnowledgeSourceType.TEXT,
            sourcePath = "private.txt",
            importedAtEpochMs = 1L,
            contentHash = "userhash",
            chunks = listOf(KnowledgeChunk(id = "doc-user#0", chunkIndex = 0, text = "私有笔记内容", charEnd = 6)),
        )
        val userLibrary = KnowledgeLibrary(
            id = "kb-user",
            name = "我的资料",
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 1L,
            documents = listOf(userDocument),
        )
        val recommendedLibrary = KnowledgeLibrary(
            id = RecommendedKnowledgeBank.LIBRARY_ID,
            name = "内置推荐题库",
            createdAtEpochMs = 2L,
            updatedAtEpochMs = 2L,
            documents = listOf(
                KnowledgeDocument(
                    id = "doc-recommended-bank",
                    title = "推荐题",
                    sourceType = KnowledgeSourceType.GITHUB,
                    sourcePath = "data/bank.json",
                    metadata = mapOf("recommendedRepositoryId" to RecommendedKnowledgeBank.REPOSITORY_ID),
                    chunks = listOf(KnowledgeChunk(id = "doc-recommended-bank#0", chunkIndex = 0, text = "推荐题库答案")),
                ),
            ),
        )
        val recommendedRecord = RecommendedBankRecord(
            repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID,
            decision = RecommendedBankDecision.SEEDED,
            libraryId = recommendedLibrary.id,
            snapshotCommit = RecommendedKnowledgeBank.SNAPSHOT_COMMIT,
            snapshotVersion = RecommendedKnowledgeBank.SNAPSHOT_VERSION,
            decidedAtEpochMs = 2L,
        )
        val initial = KnowledgePersistedState(
            libraries = listOf(userLibrary, recommendedLibrary),
            recommendedBanks = mapOf(RecommendedKnowledgeBank.REPOSITORY_ID to recommendedRecord),
        )
        val storage = InMemoryKnowledgeStorage(initial = initial)
        var currentBody = exportPayload(
            document("doc-1", "Doc One", "one.txt", "alpha cache content"),
            document("doc-2", "Doc Two", "two.txt", "beta queue content"),
        )
        val transport = FakeTransport { success(currentBody) }
        val controller = newController(storage = storage, transport = transport)

        val first = controller.syncRemoteContent("https://rag.example.invalid")
        assertTrue(first.successful)
        assertEquals(2, first.addedCount)
        val afterFirstLibrary = controller.state.value.libraries.single { it.id == LocalKnowledgeController.REMOTE_SYNC_LIBRARY_ID }
        val docOneFirst = afterFirstLibrary.documents.first { it.sourcePath == "one.txt" }
        val docTwoFirst = afterFirstLibrary.documents.first { it.sourcePath == "two.txt" }

        currentBody = exportPayload(
            document("doc-1", "Doc One", "one.txt", "alpha cache content"),
            document("doc-2", "Doc Two", "two.txt", "beta queue content updated with partitioning"),
            document("doc-3", "Doc Three", "three.txt", "gamma new remote document"),
        )
        val second = controller.syncRemoteContent("https://rag.example.invalid")
        assertTrue(second.successful)
        assertEquals(1, second.addedCount)
        assertEquals(1, second.updatedCount)
        assertEquals(1, second.unchangedCount)
        assertEquals(0, second.removedCount)
        assertEquals(3, second.documentCount)

        val afterSecond = controller.state.value.libraries.single { it.id == LocalKnowledgeController.REMOTE_SYNC_LIBRARY_ID }
        assertEquals(3, afterSecond.documents.size)
        val docOneSecond = afterSecond.documents.first { it.sourcePath == "one.txt" }
        assertEquals(docOneFirst.id, docOneSecond.id)
        assertEquals(docOneFirst.chunks, docOneSecond.chunks)
        val docTwoSecond = afterSecond.documents.first { it.sourcePath == "two.txt" }
        assertEquals(docTwoFirst.id, docTwoSecond.id)
        assertFalse(docTwoSecond.contentHash == docTwoFirst.contentHash)
        assertTrue(docTwoSecond.chunks.all { it.id.startsWith("${docTwoSecond.id}#") })
        assertEquals(docTwoSecond.chunks.size, docTwoSecond.chunks.map { it.id }.toSet().size)
        assertTrue(docTwoSecond.chunks.none { it.text.contains("beta queue content") && !it.text.contains("updated") })

        currentBody = exportPayload(
            document("doc-1", "Doc One", "one.txt", "alpha cache content"),
            document("doc-3", "Doc Three", "three.txt", "gamma new remote document"),
        )
        val third = controller.syncRemoteContent("https://rag.example.invalid")
        assertTrue(third.successful)
        assertEquals(0, third.addedCount)
        assertEquals(0, third.updatedCount)
        assertEquals(2, third.unchangedCount)
        assertEquals(1, third.removedCount)
        assertEquals(2, third.documentCount)

        val afterThird = controller.state.value.libraries
        val remoteLibrary = afterThird.single { it.id == LocalKnowledgeController.REMOTE_SYNC_LIBRARY_ID }
        assertEquals(setOf("one.txt", "three.txt"), remoteLibrary.documents.map { it.sourcePath }.toSet())
        assertEquals(userLibrary, afterThird.single { it.id == userLibrary.id })
        assertEquals(recommendedLibrary, afterThird.single { it.id == recommendedLibrary.id })
        assertEquals(initial.recommendedBanks, storage.persisted.recommendedBanks)
        assertEquals(userLibrary, storage.persisted.libraries.single { it.id == userLibrary.id })
        assertEquals(recommendedLibrary, storage.persisted.libraries.single { it.id == recommendedLibrary.id })
    }

    @Test
    fun exportUnsupportedStatusesReturnDistinctFailureWithoutMutatingSyncedData() = runBlocking {
        val body = exportPayload(document("doc-1", "Doc One", "one.txt", "existing remote content"))
        val storage = InMemoryKnowledgeStorage()
        val transport = FakeTransport { success(body) }
        val controller = newController(storage = storage, transport = transport)
        assertTrue(controller.syncRemoteContent("https://rag.example.invalid").successful)
        val librariesBefore = controller.state.value.libraries
        val persistedBefore = storage.persisted

        for (status in listOf(404, 405, 501)) {
            transport.handler = { RemoteExportHttpResult.Success(status, "") }
            val result = controller.syncRemoteContent("https://rag.example.invalid")
            assertFalse(result.successful)
            assertEquals(RemoteExportFailure.EXPORT_UNSUPPORTED.name, result.statusCode)
            assertEquals(status, result.httpStatus)
            assertTrue(result.message.contains("/api/export"))
            assertTrue(result.message.contains("未修改"))
            assertEquals(result.message, controller.state.value.remoteSyncStatus.lastError)
            assertEquals(result.message, controller.state.value.lastError)
            assertEquals(librariesBefore, controller.state.value.libraries)
            assertEquals(persistedBefore, storage.persisted)
        }
        // /api/ask endpoint remains usable independently of the missing export interface.
        assertEquals(
            "https://rag.example.invalid/api/ask",
            RemoteQuestionLibrary.endpoints("https://rag.example.invalid")?.ask?.toString(),
        )
    }

    @Test
    fun malformedOversizedTimeoutAndNetworkErrorsPreservePreviousLocalData() = runBlocking {
        val body = exportPayload(document("doc-1", "Doc One", "one.txt", "previous synced content"))
        val transport = FakeTransport { success(body) }
        val storage = InMemoryKnowledgeStorage()
        val controller = newController(storage = storage, transport = transport)
        assertTrue(controller.syncRemoteContent("https://rag.example.invalid").successful)
        val librariesBefore = controller.state.value.libraries
        val persistedBefore = storage.persisted

        fun assertPreserved(expectedStatus: String) {
            assertEquals(expectedStatus, controller.state.value.remoteSyncStatus.statusCode)
            assertTrue(controller.state.value.remoteSyncStatus.lastError.isNotBlank())
            assertEquals(librariesBefore, controller.state.value.libraries)
            assertEquals(persistedBefore, storage.persisted)
        }

        transport.handler = { success("not-json") }
        assertFalse(controller.syncRemoteContent("https://rag.example.invalid").successful)
        assertPreserved(RemoteExportFailure.MALFORMED_RESPONSE.name)

        transport.handler = { success("{}") }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.MALFORMED_RESPONSE.name)

        transport.handler = { success("""{"documents":[]}""") }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.EMPTY_RESPONSE.name)

        transport.handler = { success("x".repeat(RemoteKnowledgeSync.MAX_RESPONSE_BYTES + 1)) }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.TOO_LARGE.name)

        transport.handler = { RemoteExportHttpResult.Failure(RemoteExportFailure.TIMEOUT) }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.TIMEOUT.name)

        transport.handler = { RemoteExportHttpResult.Failure(RemoteExportFailure.CONNECTIVITY) }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.CONNECTIVITY.name)

        transport.handler = { throw SocketTimeoutException("timed out") }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.TIMEOUT.name)

        transport.handler = { throw IOException("offline") }
        controller.syncRemoteContent("https://rag.example.invalid")
        assertPreserved(RemoteExportFailure.CONNECTIVITY.name)
    }

    @Test
    fun parserToleratesAliasesAndRejectsOutOfBoundsPayloads() {
        val items = RemoteKnowledgeSync.parseExport(
            200,
            """{"items":[{"path":"alias.txt","content":"alias body"}]}""",
        )
        assertEquals("alias.txt", items.payload?.documents?.single()?.key)

        val docs = RemoteKnowledgeSync.parseExport(
            200,
            """{"docs":[{"id":"d1","content":"docs body"}]}""",
        )
        assertEquals("d1", docs.payload?.documents?.single()?.key)

        val missing = RemoteKnowledgeSync.parseExport(200, """{"other":[]}""")
        assertEquals(RemoteExportFailure.MALFORMED_RESPONSE, missing.failure)

        val tooManyDocsJson = (0..RemoteKnowledgeSync.MAX_DOCUMENTS).joinToString(",") {
            """{"id":"d$it","content":"body $it"}"""
        }
        val tooMany = RemoteKnowledgeSync.parseExport(
            200,
            """{"documents":[$tooManyDocsJson]}""",
        )
        assertEquals(RemoteExportFailure.TOO_LARGE, tooMany.failure)

        val oversizedDoc = RemoteKnowledgeSync.parseExport(
            200,
            """{"documents":[{"id":"d1","content":"${"x".repeat(RemoteKnowledgeSync.MAX_DOCUMENT_CONTENT_CHARS + 1)}"}]}""",
        )
        assertEquals(RemoteExportFailure.TOO_LARGE, oversizedDoc.failure)

        val oversizedResponse = RemoteKnowledgeSync.parseExport(
            200,
            "{}",
            byteLength = RemoteKnowledgeSync.MAX_RESPONSE_BYTES + 1,
        )
        assertEquals(RemoteExportFailure.TOO_LARGE, oversizedResponse.failure)

        val duplicate = RemoteKnowledgeSync.parseExport(
            200,
            """{"documents":[{"id":"same","content":"first"},{"id":"same","content":"second"}]}""",
        )
        assertEquals(1, duplicate.payload?.documents?.size)
        assertEquals("second", duplicate.payload?.documents?.single()?.content)
    }

    @Test
    fun exportRequestIsGetWithNoBodyAndNoPrivateUserData() = runBlocking {
        val exportUrl = requireNotNull(RemoteQuestionLibrary.endpoints("https://rag.example.invalid")).export
        val request = OkHttpRemoteExportTransport.buildRequest(exportUrl)
        assertEquals("GET", request.method)
        assertNull(request.body)
        assertNull(request.url.query)
        assertEquals("/api/export", request.url.encodedPath)
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))

        val factory = CapturingCallFactory(404)
        val transport = OkHttpRemoteExportTransport(factory)
        val controller = newController(transport = transport)
        val userLibrary = controller.createLibrary("Private").getOrThrow()
        controller.importLocalFile(
            userLibrary.id,
            "resume.txt",
            "PRIVATE_RESUME_AND_JD_CONTENT".toByteArray(),
        )

        val result = controller.syncRemoteContent("https://rag.example.invalid")
        assertFalse(result.successful)
        assertEquals(RemoteExportFailure.EXPORT_UNSUPPORTED.name, result.statusCode)
        val captured = factory.requests.single()
        assertEquals("GET", captured.method)
        assertNull(captured.body)
        assertEquals("https://rag.example.invalid/api/export", captured.url.toString())
        assertNull(captured.url.query)
        assertNull(captured.header("Authorization"))
        assertNull(captured.header("Cookie"))
        assertFalse(captured.url.toString().contains("PRIVATE_RESUME"))
        assertTrue(controller.state.value.libraries.any { it.id == userLibrary.id })
    }

    private class CapturingCallFactory(private val statusCode: Int) : Call.Factory {
        val requests = ArrayList<Request>()
        override fun newCall(request: Request): Call {
            requests.add(request)
            return object : Call {
                @Volatile private var cancelled = false
                override fun request(): Request = request
                override fun execute(): Response = throw IOException("not used")
                override fun enqueue(responseCallback: Callback) {
                    val response = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(statusCode)
                        .message("status")
                        .body("".toResponseBody())
                        .build()
                    responseCallback.onResponse(this, response)
                }
                override fun cancel() { cancelled = true }
                override fun isExecuted(): Boolean = true
                override fun isCanceled(): Boolean = cancelled
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
                override fun clone(): Call = this@CapturingCallFactory.newCall(request)
            }
        }
    }
}
