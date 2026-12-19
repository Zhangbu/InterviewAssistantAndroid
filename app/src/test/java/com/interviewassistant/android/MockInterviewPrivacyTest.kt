package com.interviewassistant.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MockInterviewPrivacyTest {
    private val sentinelPath = "/secret/SENTINEL_SOURCE_PATH.docx"
    private val sentinelUri = "content://SENTINEL_SOURCE_URI/doc"
    private val sentinelLocator = "SENTINEL_LOCATOR"
    private val sentinelAttribution = "SENTINEL_ATTRIBUTION"
    private val sentinels = listOf(sentinelPath, sentinelUri, sentinelLocator, sentinelAttribution)

    private val hit = KnowledgeSearchHit(
        chunk = KnowledgeChunk(
            id = "chunk-1",
            chunkIndex = 0,
            locator = sentinelLocator,
            text = "Safe Kotlin coroutine excerpt",
            attribution = sentinelAttribution,
        ),
        source = KnowledgeSourceRef(
            libraryId = "lib-1",
            libraryName = "Safe Library",
            documentId = "doc-1",
            documentTitle = "Safe Document",
            sourceType = KnowledgeSourceType.PDF,
            sourceUri = sentinelUri,
            sourcePath = sentinelPath,
            locator = sentinelLocator,
            attribution = sentinelAttribution,
        ),
        score = 1.0,
    )

    @Test
    fun renderedContextCanOmitLocalSourceLocationMetadataWhileKeepingSafeLabels() {
        val outcome = KnowledgeRetrievalOutcome(query = "kotlin", hits = listOf(hit))
        val (shared, _) = outcome.renderedContext()
        assertTrue(shared.contains("locator="))

        val (safe, included) = outcome.renderedContext(includeSourceLocation = false)
        assertEquals(1, included.size)
        assertTrue(safe.contains("Safe Document"))
        assertTrue(safe.contains("library=Safe Library"))
        assertTrue(safe.contains("source=pdf"))
        assertTrue(safe.contains("Safe Kotlin coroutine excerpt"))
        sentinels.forEach { sentinel ->
            assertFalse("location metadata leaked: $sentinel", safe.contains(sentinel))
        }
    }

    @Test
    fun legacyCachedLocalContextLosesLocationFieldsButKeepsSafeLabelsAndExcerpt() {
        val legacy = buildString {
            append("[LocalKB 1] Safe Document | library=Safe Library | source=pdf:$sentinelUri")
            append(" | locator=$sentinelLocator | attribution=$sentinelAttribution")
            append(" | path=$sentinelPath | sourcePath=$sentinelPath\n")
            append("Safe Kotlin coroutine excerpt")
        }
        val sanitized = sanitizeMockInterviewLocalContext(legacy)
        assertTrue(sanitized.contains("[LocalKB 1] Safe Document"))
        assertTrue(sanitized.contains("library=Safe Library"))
        assertTrue(sanitized.contains("source=pdf"))
        assertTrue(sanitized.contains("Safe Kotlin coroutine excerpt"))
        assertFalse(sanitized.contains("locator="))
        assertFalse(sanitized.contains("attribution="))
        assertFalse(sanitized.contains("path="))
        sentinels.forEach { sentinel ->
            assertFalse("legacy location metadata leaked: $sentinel", sanitized.contains(sentinel))
        }
    }

    @Test
    fun sessionCodecStripsLegacyLocalLocationsOnReadAndNeverPersistsThem() {
        val dirtyReference = MockInterviewRagReference(
            bindingKey = "binding",
            context = "remote context",
            sources = emptyList(),
            localSources = listOf(MockInterviewSourceReference("Safe Document", "Safe Library")),
            localContext = "[LocalKB 1] Safe Document | library=Safe Library | source=pdf:$sentinelUri" +
                " | locator=$sentinelLocator | attribution=$sentinelAttribution | path=$sentinelPath\n" +
                "Safe Kotlin coroutine excerpt",
        )
        val session = MockInterviewSession(
            id = "privacy-session",
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(MockInterviewQuestion("q1", "Question", "technical")),
            ragReference = dirtyReference,
        )
        val encoded = MockInterviewSessionCodec.encode(session)
        sentinels.forEach { sentinel ->
            assertFalse("persisted history leaked: $sentinel", encoded.contains(sentinel))
        }
        val localSources = JSONObject(encoded).getJSONObject("ragReference").getJSONArray("localSources")
        assertEquals(1, localSources.length())
        val persistedSource = localSources.getJSONObject(0)
        assertFalse(persistedSource.has("path"))
        assertFalse(persistedSource.has("locator"))
        assertFalse(persistedSource.has("sourceUri"))
        assertFalse(persistedSource.has("sourcePath"))

        val decoded = MockInterviewSessionCodec.decode(encoded)
        val decodedReference = requireNotNull(decoded.ragReference)
        assertEquals(listOf(MockInterviewSourceReference("Safe Document", "Safe Library")),
            decodedReference.localSources)
        assertTrue(decodedReference.localContext.contains("Safe Document"))
        assertTrue(decodedReference.localContext.contains("source=pdf"))
        assertTrue(decodedReference.localContext.contains("Safe Kotlin coroutine excerpt"))
        sentinels.forEach { sentinel ->
            assertFalse("decoded history leaked: $sentinel", decodedReference.localContext.contains(sentinel))
        }
    }

    @Test
    fun generationFollowUpAndEvaluationPromptsNeverCarryLocalLocationMetadata() {
        val settings = MockInterviewSettings(role = "Android Engineer", questionCount = 5, jobDescription = "Kotlin")
        val dirtyLegacyContext = "[LocalKB 1] Safe Document | library=Safe Library | source=pdf:$sentinelUri" +
            " | locator=$sentinelLocator | attribution=$sentinelAttribution | path=$sentinelPath\n" +
            "Safe Kotlin coroutine excerpt"
        val reference = MockInterviewRagReference(
            bindingKey = "binding",
            context = "remote context",
            sources = emptyList(),
            localSources = listOf(MockInterviewSourceReference("Safe Document", "Safe Library")),
            localContext = dirtyLegacyContext,
        )
        val context = mockInterviewContext(
            settings = settings,
            resumes = emptyList(),
            projects = emptyList(),
            ragReference = reference,
            localKnowledgeContext = dirtyLegacyContext,
            localKnowledgeSources = listOf(MockInterviewSourceReference("Safe Document", "Safe Library")),
        )
        val parent = MockInterviewQuestion("q1", "Explain coroutine cancellation.", "technical")
        val prompts = listOf(
            mockInterviewGenerationPrompt(settings, context),
            mockInterviewFollowUpPrompt(settings, parent, "I used structured concurrency.", context),
            mockInterviewEvaluationPrompt(settings, listOf(parent), mapOf("q1" to "I used structured concurrency."), context),
        )
        prompts.forEach { prompt ->
            assertTrue(prompt.contains("<local_knowledge_reference>"))
            assertTrue(prompt.contains("Safe Document"))
            assertTrue(prompt.contains("Safe Library"))
            assertTrue(prompt.contains("source=pdf"))
            assertTrue(prompt.contains("Safe Kotlin coroutine excerpt"))
            sentinels.forEach { sentinel ->
                assertFalse("prompt leaked local location metadata: $sentinel", prompt.contains(sentinel))
            }
        }
        assertTrue(context.localKnowledgeContext.contains("Safe Document"))
        assertTrue(context.ragReference!!.localContext.contains("Safe Document"))
        sentinels.forEach { sentinel ->
            assertFalse(context.localKnowledgeContext.contains(sentinel))
            assertFalse(context.ragReference!!.localContext.contains(sentinel))
        }
    }

    @Test
    fun retrievalPipelineDropsSentinelLocationsWhileKeepingSafeContextAndSourceLabels() {
        val outcome = KnowledgeRetrievalOutcome(
            query = "kotlin",
            hits = listOf(
                hit,
                hit.copy(
                    chunk = hit.chunk.copy(id = "chunk-1b", text = "dup safe excerpt"),
                    source = hit.source.copy(libraryId = "lib-x", documentId = "doc-x", sourcePath = ""),
                ),
                hit.copy(
                    chunk = hit.chunk.copy(id = "chunk-2", text = "second safe excerpt"),
                    source = hit.source.copy(
                        documentTitle = "Second Document",
                        libraryName = "Second Library",
                        sourceUri = "file:///SENTINEL_SECOND_URI",
                    ),
                ),
            ),
        )
        val local = mockInterviewLocalKnowledgeFromOutcome(outcome)
        assertTrue(local.hasContent)
        assertTrue(local.context.contains("[LocalKB 1] Safe Document | library=Safe Library | source=pdf"))
        assertTrue(local.context.contains("Safe Kotlin coroutine excerpt"))
        assertTrue(local.context.contains("second safe excerpt"))
        assertFalse(local.context.contains("locator="))
        assertFalse(local.context.contains("attribution="))
        assertEquals(
            listOf(
                MockInterviewSourceReference("Safe Document", "Safe Library"),
                MockInterviewSourceReference("Second Document", "Second Library"),
            ),
            local.sources,
        )
        sentinels.forEach { sentinel ->
            assertFalse("retrieved local context leaked: $sentinel", local.context.contains(sentinel))
        }
        assertFalse(local.context.contains("SENTINEL_SECOND_URI"))
    }

    @Test
    fun localKnowledgeSourceSanitizerDropsBlankAndDuplicateLabelsWithoutPaths() {
        val sanitized = sanitizeMockInterviewLocalSources(listOf(
            MockInterviewSourceReference("  Safe Document  ", "  Safe Library  "),
            MockInterviewSourceReference("Safe Document", "Safe Library"),
            MockInterviewSourceReference("", "Library"),
            MockInterviewSourceReference("Title", " "),
        ))
        assertEquals(listOf(MockInterviewSourceReference("Safe Document", "Safe Library")), sanitized)
    }
}
