package com.interviewassistant.android

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production-path regression tests requested in the LIVE-02..10 review.
 *
 * These tests intentionally drive production classes rather than a self-counting replay harness:
 * - OfflineAsrTranscription (local provider, fake decoder) -> TranscriptStore -> TranscriptQuestionDispatcher
 * - TranscriptQuestionDispatcher -> SpokenQuestionSession -> QuestionQueue
 * - SpokenAnswerRequestCoordinator (the production owner delegated to by InterviewViewModel)
 * - InterviewNetwork.requestAnswer with an injectable fake OkHttp interceptor (no real network)
 * - SpokenQuestionSession / OralReviewState / OverlayCustomization
 *
 * Everything is offline and uses synthetic fixtures only. Not covered here (left to the user/Codex
 * device acceptance): real microphone capture, real multi-accent audio, real provider services and
 * the Android View layer of OverlayWindowManager/OverlayService.
 */
class ProductionOralPathTest {

    @Test
    fun offlineLocalAsrAndCorrectionNeverEmitNetworkWhileAuthorizedOnlineAnswerIsSeparate() {
        val transport = RecordingTransport { index, request ->
            if (index == 1) sseResponse(request, "Authorized online answer.")
            else error("unexpected extra network request #$index")
        }
        val initialCount = TranscriptStore.state.value.finalizedCount
        val localCredentials = Credentials(speechProviderId = LOCAL_ASR_ID)
        assertEquals(LOCAL_ASR_ID, selectedSpeechProvider(localCredentials))
        assertNull(asrConfigurationError(localCredentials))
        assertFalse(InterviewNetwork.hasActiveRequests())

        val decoded = AtomicInteger()
        val session = OfflineAsrTranscription({
            decoder {
                when (decoded.incrementAndGet()) {
                    1 -> "请说明 my sequel 和 radis 的区别？"
                    else -> "<|nospeech|>"
                }
            }
        }, {})
        try {
            feedOfflineQuestion(session)
            val state = awaitTranscriptState { it.finalizedCount == initialCount + 1 }
            assertEquals(TranscriptEntrySource.LOCAL_ASR, state.source)
            assertTrue(state.status.contains("本地离线转写"))
            assertTrue(state.finalized.last().contains("my sequel"))
            assertTrue(state.finalized.last().contains("radis"))
            assertEquals(0, transport.count)
            assertFalse(InterviewNetwork.hasActiveRequests())

            val queue = QuestionQueue(nowMs = { 50_000L })
            val oral = SpokenQuestionSession()
            val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { 50_000L }, oralSession = oral)
            dispatcher.baseline(initialCount)
            val prompts = mutableListOf<String>()
            dispatcher.collect(
                transcript = state,
                autoAssist = true,
                contextHints = "MySQL Redis Spring Boot database",
                isGenerating = { false },
                canSubmit = { true },
                submitAnswer = { prompt -> prompts += prompt },
            )
            // Local transcription, local term correction and classification produced no external request.
            assertEquals(0, transport.count)
            assertFalse(InterviewNetwork.hasActiveRequests())
            val prompt = prompts.single()
            assertTrue(prompt.contains("MySQL"))
            assertTrue(prompt.contains("Redis"))
            val record = oral.activeRecord!!
            assertTrue(record.rawText.contains("my sequel"))
            assertTrue(record.rawText.contains("radis"))
            assertTrue(record.displayText.contains("MySQL"))
            assertTrue(record.displayText.contains("Redis"))

            // Only an explicit user-authorized online answer uses the answer transport boundary.
            val coordinator = SpokenAnswerRequestCoordinator(oral, dispatcher, nowMs = { 50_100L })
            val started = coordinator.begin(
                candidateQuestionId = record.id,
                revision = record.revision,
                preservePartial = false,
                dispatchedDedupKey = null,
            )
            val output = StringBuilder()
            val done = CountDownLatch(1)
            var failure: String? = "not-called"
            coordinator.requestAnswer(
                credentials = Credentials(deepSeekKey = "offline-test"),
                systemPrompt = "fixture system",
                question = prompt,
                onToken = { token ->
                    output.append(token)
                    coordinator.appendAnswerChunk(record.id, record.revision, output.toString())
                },
                onDone = { error ->
                    failure = error
                    if (error == null) {
                        coordinator.complete(started.gateId, started.requestId, output.toString())
                    }
                    done.countDown()
                },
                requestClient = transport.client,
            )
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNull(failure)
            assertEquals(1, transport.count)
            val sent = transport.requests.single()
            assertEquals("https://api.deepseek.com/chat/completions", sent.url.toString())
            assertFalse(sent.url.toString().contains("/tools/asr"))
            val body = JSONObject(sent.bodyText())
            assertEquals(AnswerPurpose.INTERVIEW.maxTokens, body.getInt("max_tokens"))
            assertTrue(body.toString().contains("MySQL"))
            assertEquals(OralQuestionStatus.COMPLETED, oral.recordFor(record.id)!!.status)
            assertEquals("Authorized online answer.", oral.recordFor(record.id)!!.answer)
            awaitNoActiveRequests()
        } finally {
            session.stop()
            transport.shutdown()
        }
    }

    @Test
    fun unseenCustomTermAcrossFragmentsIsCorrectedLocallyWithoutNetwork() {
        val entry = TechnicalVocabularyEntry(
            id = "user:graphrag",
            term = "GraphRAG",
            category = TechnicalVocabularyCategory.AI,
            source = TechnicalVocabularySource.USER,
            status = TechnicalVocabularyStatus.ACTIVE,
            aliases = listOf(
                TechnicalVocabularyAlias(
                    text = "graph rag",
                    matchKind = AliasMatchKind.EXACT_SPELLING,
                    confirmedByUser = true,
                    requiresTechnicalContext = false,
                ),
            ),
        )
        val replay = TranscriptReplay(
            contextHints = "GraphRAG",
            vocabularyEntries = listOf(entry),
        )
        replay.say("请比较 graph rag 数据库", 10_000L)
        assertTrue("first fragment must wait for the comparison target", replay.prompts.isEmpty())
        replay.say("和向量检索的区别？", 10_500L)

        val prompt = replay.prompts.single()
        assertTrue(prompt.contains("GraphRAG"))
        assertFalse(prompt.contains("graph rag", ignoreCase = true))
        val record = replay.session.activeRecord!!
        assertTrue(record.displayText.contains("GraphRAG"))
        assertTrue(record.rawText.contains("向量检索"))
        assertFalse(InterviewNetwork.hasActiveRequests())
    }

    @Test
    fun accentVariantsAreCorrectedLocallyInFragmentedReplayAndPreserveRawSecondFragment() {
        val replay = TranscriptReplay(contextHints = "MySQL Redis Spring Boot database")
        replay.say("请比较 my sequel 数据库", 20_000L)
        assertTrue("first fragment must wait for the comparison target", replay.prompts.isEmpty())
        replay.say("和 radis 的区别？", 20_400L)

        val prompt = replay.prompts.single()
        assertTrue(prompt.contains("MySQL"))
        assertTrue(prompt.contains("Redis"))
        assertFalse(prompt.contains("radis", ignoreCase = true))
        val record = replay.session.activeRecord!!
        assertTrue(record.displayText.contains("MySQL"))
        assertTrue(record.displayText.contains("Redis"))
        assertTrue("raw second fragment is kept verbatim", record.rawText.contains("radis"))
        assertFalse(InterviewNetwork.hasActiveRequests())
    }

    @Test
    fun onlineFirstQuestionRealTimeoutPropagatesAndSecondQuestionAnswersWithoutStaleOverwrite() {
        val transport = RecordingTransport { index, request ->
            when (index) {
                1, 2, 3 -> timeoutAfterPartialResponse(request, "partial Q1")
                4 -> sseResponse(request, "GC reclaims unreachable objects.")
                else -> error("unexpected network request #$index")
            }
        }
        val driver = ProductionOralDriver(transport)
        try {
            driver.say("What is JVM?", 1_000L)
            val first = driver.dispatched.single()
            awaitCondition {
                driver.uiStatus == OralQuestionStatus.FAILED && !driver.generating
            }
            assertEquals("DeepSeek 请求超时，未能完成", driver.uiError)
            val firstRecord = driver.session.recordFor(first.questionId!!)!!
            assertEquals(OralQuestionStatus.FAILED, firstRecord.status)
            assertEquals("DeepSeek 请求超时，未能完成", firstRecord.answerError)
            val firstRequest = firstRecord.requests.last { it.kind == OralRequestKind.ANSWER }
            assertEquals(OralRequestStatus.FAILED, firstRequest.status)
            assertEquals("DeepSeek 请求超时，未能完成", firstRequest.error)
            assertEquals("partial Q1", firstRecord.answer)

            driver.say("How does GC work?", 2_000L)
            awaitCondition {
                driver.dispatched.size == 2 && driver.uiStatus == OralQuestionStatus.COMPLETED && !driver.generating
            }
            val second = driver.dispatched.last()
            assertTrue(second.questionId!! > first.questionId!!)
            val secondRecord = driver.session.recordFor(second.questionId!!)!!
            assertEquals(OralQuestionStatus.COMPLETED, secondRecord.status)
            assertEquals("GC reclaims unreachable objects.", secondRecord.answer)
            assertEquals(second.questionId, driver.session.activeQuestionId())
            assertEquals(4, transport.count)
            awaitNoActiveRequests()

            // A late completion/stream from the timed-out first question can never overwrite the second.
            assertFalse(driver.session.completeAnswerRequest(firstRequest.id, "Late JVM answer", 2_100L))
            assertFalse(driver.session.appendAnswerChunk(first.questionId!!, first.revision, "Late JVM stream"))
            assertEquals("GC reclaims unreachable objects.", driver.session.activeRecord!!.answer)
            assertEquals(second.questionId, driver.uiQuestionId)
            assertFalse(driver.coordinator.isCurrent(first.gateId))

            // Overlay review model keeps per-question status/text and layout keeps the action row clear.
            val review = OralReviewState(
                records = driver.session.history,
                activeQuestionId = driver.session.activeQuestionId(),
            )
            val older = review.reviewing(first.questionId!!)
            assertFalse(older.viewingLatest)
            assertTrue(older.newerQuestionAvailable)
            assertEquals("What is JVM?", older.viewed!!.displayText)
            assertEquals(OralQuestionStatus.FAILED, older.viewed!!.status)
            assertEquals("DeepSeek 请求超时，未能完成", older.viewed!!.answerError)
            val back = older.returnToLatest()
            assertTrue(back.viewingLatest)
            assertEquals("GC reclaims unreachable objects.", back.latest!!.answer)
            val layout = OverlayCustomization.oralOverlayLayout(
                panelHeight = 640,
                reservedActionRowPx = 56,
                buttonCount = 3,
                answerTextPx = 900,
            )
            assertTrue(layout.answerViewportBottom <= 640 - 56)
            assertTrue(layout.backgroundOverlayAlpha >= 150)
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun lateResultFromSupersededOnlineRequestNeverOverwritesSecondQuestion() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        val transport = RecordingTransport { index, request ->
            when (index) {
                1 -> gatedSseResponse(request, firstEntered, releaseFirst, "Late JVM answer")
                else -> sseResponse(request, "GC reclaims unreachable objects.")
            }
        }
        val firstGateId = java.util.concurrent.atomic.AtomicLong(-1L)
        val driver = ProductionOralDriver(transport, onDoneSeen = { gateId ->
            if (gateId == firstGateId.get()) firstDone.countDown() else secondDone.countDown()
        })
        try {
            driver.say("What is JVM?", 1_000L)
            val first = driver.dispatched.single()
            firstGateId.set(first.gateId)
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

            driver.say("How does GC work?", 2_000L)
            assertTrue(secondDone.await(5, TimeUnit.SECONDS))
            val second = driver.dispatched.last()
            assertTrue(second.questionId!! > first.questionId!!)
            assertEquals(OralQuestionStatus.COMPLETED, driver.session.recordFor(second.questionId!!)!!.status)
            assertEquals(OralQuestionStatus.SUPERSEDED, driver.session.recordFor(first.questionId!!)!!.status)
            assertEquals(OralRequestStatus.CANCELLED, driver.session.recordFor(first.questionId!!)!!.requests.single().status)

            releaseFirst.countDown()
            assertTrue(firstDone.await(5, TimeUnit.SECONDS))
            awaitNoActiveRequests()
            assertEquals("GC reclaims unreachable objects.", driver.session.activeRecord!!.answer)
            assertEquals(second.questionId, driver.session.activeQuestionId())
            assertEquals(OralQuestionStatus.SUPERSEDED, driver.session.recordFor(first.questionId!!)!!.status)
            assertEquals("", driver.session.recordFor(first.questionId!!)!!.answer)
            assertFalse(driver.coordinator.isCurrent(first.gateId))
            assertFalse(driver.session.completeAnswerRequest(first.requestId!!, "Late JVM answer", 2_500L))
            assertEquals("GC reclaims unreachable objects.", driver.session.activeRecord!!.answer)
        } finally {
            releaseFirst.countDown()
            transport.shutdown()
        }
    }

    @Test
    fun lateTranslationFromRealNetworkRequestStaysWithItsOwnQuestionAndDoesNotLeak() {
        val transport = RecordingTransport { index, request ->
            when (index) {
                1 -> sseResponse(request, "什么是 JVM？")
                2 -> sseResponse(request, "GC 如何工作？")
                else -> error("unexpected network request #$index")
            }
        }
        val replay = TranscriptReplay()
        replay.say("What is JVM?", 1_000L)
        val q1 = replay.session.recordFor(replay.session.activeQuestionId()!!)!!
        val tr1 = replay.session.beginQuestionTranslationRequest(q1.id, q1.revision, 1_010L)!!
        replay.say("How does GC work?", 2_000L)
        val q2 = replay.session.activeRecord!!
        assertTrue(q2.id != q1.id)
        val tr2 = replay.session.beginQuestionTranslationRequest(q2.id, q2.revision, 2_010L)!!
        try {
            // Q1's translation arrives late after Q2 is active, through the production network boundary.
            val lateOutput = StringBuilder()
            val lateDone = CountDownLatch(1)
            var lateError: String? = "not-called"
            InterviewNetwork.requestAnswer(
                credentials = Credentials(deepSeekKey = "offline-test"),
                system = "Translate the question to Chinese.",
                question = "What is JVM?",
                purpose = AnswerPurpose.BILINGUAL_TRANSLATION,
                onToken = { lateOutput.append(it) },
                onDone = { error ->
                    lateError = error
                    if (error == null) {
                        replay.session.completeQuestionTranslation(tr1.id, lateOutput.toString(), 2_100L)
                    }
                    lateDone.countDown()
                },
                requestClient = transport.client,
            )
            assertTrue(lateDone.await(5, TimeUnit.SECONDS))
            assertNull(lateError)
            assertEquals("什么是 JVM？", replay.session.recordFor(q1.id)!!.questionTranslation)
            assertEquals("", replay.session.recordFor(q2.id)!!.questionTranslation)
            val review = OralReviewState(
                records = replay.session.history,
                activeQuestionId = replay.session.activeQuestionId(),
            )
            assertEquals(q2.id, review.latest!!.id)
            assertEquals("", review.latest!!.questionTranslation)
            assertEquals("什么是 JVM？", review.reviewing(q1.id).viewed!!.questionTranslation)

            // Q2's own translation only updates Q2.
            val output2 = StringBuilder()
            val done2 = CountDownLatch(1)
            var error2: String? = "not-called"
            InterviewNetwork.requestAnswer(
                credentials = Credentials(deepSeekKey = "offline-test"),
                system = "Translate the question to Chinese.",
                question = "How does GC work?",
                purpose = AnswerPurpose.BILINGUAL_TRANSLATION,
                onToken = { output2.append(it) },
                onDone = { error ->
                    error2 = error
                    if (error == null) {
                        replay.session.completeQuestionTranslation(tr2.id, output2.toString(), 2_200L)
                    }
                    done2.countDown()
                },
                requestClient = transport.client,
            )
            assertTrue(done2.await(5, TimeUnit.SECONDS))
            assertNull(error2)
            assertEquals("GC 如何工作？", replay.session.recordFor(q2.id)!!.questionTranslation)
            assertEquals("什么是 JVM？", replay.session.recordFor(q1.id)!!.questionTranslation)
            assertEquals(2, transport.count)
            val bodies = transport.requests.map { JSONObject(it.bodyText()) }
            assertTrue(bodies.all { it.getInt("max_tokens") == AnswerPurpose.BILINGUAL_TRANSLATION.maxTokens })
            awaitNoActiveRequests()
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun live14AcceptanceSequenceAnswersEachQuestionExactlyOnceWithoutCrossTalk() {
        val transport = RecordingTransport { index, request ->
            when (index) {
                1 -> sseResponse(request, "Spring MVC advantages include a front controller, clear separation of concerns and easier testing.")
                2 -> sseResponse(request, "Java creates objects on the heap by allocating memory and running constructors.")
                3 -> sseResponse(request, "Dependency injection supplies required dependencies from an external container instead of creating them inside the class.")
                else -> error("unexpected extra network request #$index")
            }
        }
        val driver = ProductionOralDriver(transport)
        try {
            driver.say("Advantages of Spring MVC.", 1_000L)
            awaitCondition {
                driver.dispatched.size == 1 &&
                    driver.session.recordFor(driver.dispatched[0].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val q1 = driver.dispatched[0]
            assertFalse(q1.requiresSemanticCheck)
            val r1 = driver.session.recordFor(q1.questionId!!)!!
            assertTrue(r1.displayText.contains("Spring MVC"))
            assertTrue(r1.answer.startsWith("Spring MVC advantages"))
            assertEquals(1, transport.count)

            driver.say("Object creation in Java.", 5_000L)
            awaitCondition {
                driver.dispatched.size == 2 &&
                    driver.session.recordFor(driver.dispatched[1].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val q2 = driver.dispatched[1]
            assertFalse(q2.isFollowUp)
            assertEquals("", q2.inheritedContext)
            assertFalse(q2.requiresSemanticCheck)
            val r2 = driver.session.recordFor(q2.questionId!!)!!
            assertEquals("Object creation in Java.", r2.displayText)
            assertTrue(r2.answer.startsWith("Java creates objects"))
            assertEquals(2, transport.count)
            val system2 = JSONObject(transport.requests[1].bodyText())
                .getJSONArray("messages").getJSONObject(0).getString("content")
            assertFalse(system2.contains(BilingualTranslation.NON_QUESTION_TAG))

            driver.say("How does dependency injection work?", 8_000L)
            awaitCondition {
                driver.dispatched.size == 3 &&
                    driver.session.recordFor(driver.dispatched[2].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val q3 = driver.dispatched[2]
            assertFalse(q3.isFollowUp)
            assertEquals("", q3.inheritedContext)
            assertFalse(q3.requiresSemanticCheck)
            val r3 = driver.session.recordFor(q3.questionId!!)!!
            assertEquals("How does dependency injection work?", r3.displayText)
            assertTrue(r3.answer.startsWith("Dependency injection"))
            assertEquals(3, transport.count)

            val ids = listOf(q1.questionId!!, q2.questionId!!, q3.questionId!!)
            assertEquals(3, ids.toSet().size)
            assertEquals(3, driver.session.history.size)
            ids.forEach { id ->
                val record = driver.session.recordFor(id)!!
                assertEquals(1, record.requestCount)
                assertEquals(OralQuestionStatus.COMPLETED, record.status)
            }
            assertEquals(3, driver.recordedTurns.size)
            assertEquals(q3.questionId, driver.uiQuestionId)
            assertEquals(r3.answer, driver.uiAnswer)
            assertTrue(transport.requests.all { it.url.toString().contains("/chat/completions") })
            awaitNoActiveRequests()
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun live14StandaloneComparisonFollowUpsNoiseDuplicatesAndPauseStayBounded() {
        val transport = RecordingTransport { index, request ->
            when (index) {
                1 -> sseResponse(request, "StringBuilder is faster than StringBuffer; StringBuffer synchronizes its methods.")
                2 -> sseResponse(request, "HashMap allows null keys and one lock, while ConcurrentHashMap uses finer-grained locking for higher concurrency.")
                3 -> sseResponse(request, "ConcurrentHashMap performs better under concurrent reads and writes because it reduces lock contention.")
                4 -> sseResponse(request, "For example, ConcurrentHashMap locks individual buckets instead of the whole table.")
                5 -> sseResponse(request, "Spring MVC uses a front controller and handler mapping to route requests.")
                else -> error("unexpected extra network request #$index")
            }
        }
        val driver = ProductionOralDriver(transport)
        try {
            // Pause-safe comparison: the first fragment waits and merges once with the next segment.
            driver.say("What's the difference between String,", 1_000L)
            assertTrue(driver.dispatched.isEmpty())
            assertTrue(driver.actions.lastOrNull() is OralSessionAction.Wait)
            assertEquals(1, driver.session.history.size)
            driver.say("StringBuilder and StringBuffer?", 2_500L)
            awaitCondition {
                driver.dispatched.size == 1 &&
                    driver.session.recordFor(driver.dispatched[0].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            assertEquals(1, driver.session.history.size)
            val merged = driver.session.recordFor(driver.dispatched[0].questionId!!)!!
            assertTrue(merged.displayText.contains("String"))
            assertTrue(merged.displayText.contains("StringBuilder"))
            assertTrue(merged.displayText.contains("StringBuffer"))
            assertEquals("StringBuilder is faster than StringBuffer; StringBuffer synchronizes its methods.", merged.answer)
            assertEquals(1, transport.count)

            driver.say("HashMap and ConcurrentHashMap.", 10_000L)
            awaitCondition {
                driver.dispatched.size == 2 &&
                    driver.session.recordFor(driver.dispatched[1].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val comparison = driver.dispatched[1]
            assertFalse(comparison.requiresSemanticCheck)
            val comparisonRecord = driver.session.recordFor(comparison.questionId!!)!!
            assertEquals(OralIntent.DIFFERENCE, comparisonRecord.frame.intent)
            assertTrue(comparisonRecord.frame.topics.containsAll(listOf("HashMap", "ConcurrentHashMap")))
            assertEquals("", comparison.inheritedContext)

            driver.say("And performance?", 15_000L)
            awaitCondition {
                driver.dispatched.size == 3 &&
                    driver.session.recordFor(driver.dispatched[2].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val followPerformance = driver.dispatched[2]
            assertTrue(followPerformance.isFollowUp)
            assertTrue(followPerformance.inheritedContext.contains("HashMap"))
            assertTrue(followPerformance.inheritedContext.contains("ConcurrentHashMap"))
            val perfRecord = driver.session.recordFor(followPerformance.questionId!!)!!
            assertEquals(comparison.questionId, perfRecord.parentId)
            assertTrue(perfRecord.answer.startsWith("ConcurrentHashMap performs better"))

            driver.say("For example?", 20_000L)
            awaitCondition {
                driver.dispatched.size == 4 &&
                    driver.session.recordFor(driver.dispatched[3].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val followExample = driver.dispatched[3]
            assertTrue(followExample.isFollowUp)
            assertTrue(followExample.inheritedContext.contains("HashMap"))
            assertTrue(followExample.inheritedContext.contains("And performance?"))
            assertTrue(driver.session.recordFor(followExample.questionId!!)!!.answer.startsWith("For example"))

            // Conversation noise is ignored, never dispatched, never becomes context.
            val historyBeforeNoise = driver.session.history.size
            driver.say("OK, next.", 25_000L)
            assertTrue(driver.actions.last() is OralSessionAction.Ignore)
            assertEquals("conversation_noise", (driver.actions.last() as OralSessionAction.Ignore).reason)
            assertEquals(historyBeforeNoise, driver.session.history.size)
            assertEquals(4, transport.count)
            assertFalse(driver.generating)

            // Independent new topic after follow-ups breaks context and answers separately.
            driver.say("Advantages of Spring MVC.", 30_000L)
            awaitCondition {
                driver.dispatched.size == 5 &&
                    driver.session.recordFor(driver.dispatched[4].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val independent = driver.dispatched[4]
            assertFalse(independent.isFollowUp)
            assertEquals("", independent.inheritedContext)
            val independentRecord = driver.session.recordFor(independent.questionId!!)!!
            assertTrue(independentRecord.displayText.contains("Spring MVC"))
            assertTrue(independentRecord.answer.startsWith("Spring MVC uses a front controller"))
            assertEquals(5, transport.count)

            // Repeating the same question inside the duplicate window emits Duplicate, not a second request.
            driver.say("Advantages of Spring MVC.", 35_000L)
            assertTrue(driver.actions.last() is OralSessionAction.Duplicate)
            assertEquals(5, transport.count)
            assertEquals(5, driver.dispatched.size)
            awaitNoActiveRequests()
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun live14SemanticFallbackFiltersMarkerKeepsBilingualAnswerAndRecoversAfterTimeout() {
        val transport = RecordingTransport { index, request ->
            when (index) {
                1 -> sseResponse(request, "[非问题]")
                2 -> sseResponse(
                    request,
                    "[英文简答]Quantum computing uses qubits and superposition.\n" +
                        "[中文简答]量子计算使用量子比特和叠加态。\n" +
                        "[完整回答]Quantum computing uses qubits and superposition to speed up certain computations.\n" +
                        "- Qubits hold superpositions\n- Gates entangle qubits\n- Algorithms exploit interference\n" +
                        "[中文回答]量子计算利用量子比特和叠加态加速特定计算。",
                )
                3, 4, 5 -> timeoutAfterPartialResponse(request, "[非")
                6 -> sseResponse(request, "Object creation in Java allocates objects on the heap and runs constructors.")
                else -> error("unexpected extra network request #$index")
            }
        }
        val driver = ProductionOralDriver(transport)
        try {
            // Unknown non-technical candidate -> analyzer asks the single authorized model call; [非问题] skips.
            driver.say("Team building activities.", 1_000L)
            awaitCondition {
                driver.dispatched.size == 1 &&
                    driver.session.recordFor(driver.dispatched[0].questionId!!)?.status == OralQuestionStatus.SKIPPED &&
                    !driver.generating
            }
            val skippedDispatch = driver.dispatched[0]
            assertTrue(skippedDispatch.requiresSemanticCheck)
            val system1 = JSONObject(transport.requests[0].bodyText())
                .getJSONArray("messages").getJSONObject(0).getString("content")
            assertTrue(system1.contains(BilingualTranslation.NON_QUESTION_TAG))
            val skipped = driver.session.recordFor(skippedDispatch.questionId!!)!!
            assertEquals(OralQuestionStatus.SKIPPED, skipped.status)
            assertEquals("", skipped.answer)
            assertEquals("", skipped.answerChinese)
            assertEquals("", skipped.questionTranslation)
            assertEquals("", skipped.answerError)
            val skippedReq = skipped.requests.single()
            assertEquals(OralRequestStatus.SKIPPED, skippedReq.status)
            assertEquals("model_non_question", skippedReq.error)
            assertEquals(1, skipped.requestCount)
            assertEquals(1, transport.count)
            assertEquals("", driver.uiAnswer)
            assertEquals("", driver.uiShortAnswer)
            assertEquals("", driver.uiShortChineseAnswer)
            assertEquals("", driver.uiError)
            assertEquals(OralQuestionStatus.SKIPPED, driver.uiStatus)
            assertTrue(driver.recordedTurns.isEmpty())
            assertNull(driver.session.activeRecord)

            // Follow-up after a skipped record has no active context: needs detail, never guessed.
            driver.say("And performance?", 5_000L)
            assertEquals(1, driver.dispatched.size)
            assertTrue(driver.actions.last() is OralSessionAction.NeedsDetail)
            assertEquals(OralQuestionStatus.NEEDS_DETAIL, driver.uiStatus)
            assertEquals(1, transport.count)

            // Unknown technical topic -> same single request classifies and answers; short/full Chinese/English kept.
            driver.say("Quantum computing.", 10_000L)
            awaitCondition {
                driver.dispatched.size == 2 &&
                    driver.session.recordFor(driver.dispatched[1].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val answeredDispatch = driver.dispatched[1]
            assertTrue(answeredDispatch.requiresSemanticCheck)
            val answered = driver.session.recordFor(answeredDispatch.questionId!!)!!
            assertEquals(OralQuestionStatus.COMPLETED, answered.status)
            assertEquals(1, answered.requestCount)
            assertTrue(answered.answer.startsWith("Quantum computing uses qubits"))
            assertTrue(answered.answer.contains("Algorithms exploit interference"))
            assertTrue(answered.answerChinese.contains("量子计算利用量子比特"))
            assertEquals("Quantum computing uses qubits and superposition.", driver.uiShortAnswer)
            assertEquals("量子计算使用量子比特和叠加态。", driver.uiShortChineseAnswer)
            assertTrue(driver.uiAnswer.contains("Algorithms exploit interference"))
            assertEquals(2, transport.count)

            // Timeout with truncated marker: never treated as skip and never leaks marker text.
            driver.say("Kafka event sourcing.", 15_000L)
            awaitCondition {
                driver.dispatched.size == 3 &&
                    driver.session.recordFor(driver.dispatched[2].questionId!!)?.status == OralQuestionStatus.FAILED &&
                    !driver.generating
            }
            val timedOut = driver.session.recordFor(driver.dispatched[2].questionId!!)!!
            assertEquals(OralQuestionStatus.FAILED, timedOut.status)
            assertEquals("", timedOut.answer)
            assertEquals("DeepSeek 请求超时，未能完成", timedOut.answerError)
            assertEquals("", driver.uiAnswer)
            assertEquals("DeepSeek 请求超时，未能完成", driver.uiError)
            assertEquals(5, transport.count)

            // Recovery: next independent question answers normally exactly once.
            driver.say("Object creation in Java.", 20_000L)
            awaitCondition {
                driver.dispatched.size == 4 &&
                    driver.session.recordFor(driver.dispatched[3].questionId!!)?.status == OralQuestionStatus.COMPLETED &&
                    !driver.generating
            }
            val recovered = driver.session.recordFor(driver.dispatched[3].questionId!!)!!
            assertEquals(OralQuestionStatus.COMPLETED, recovered.status)
            assertTrue(recovered.answer.startsWith("Object creation in Java allocates"))
            assertFalse(driver.dispatched[3].requiresSemanticCheck)
            assertEquals(6, transport.count)
            awaitNoActiveRequests()
        } finally {
            transport.shutdown()
        }
    }

    @Test
    fun live19ManualImmediateAnswerAnswersThreeConsecutiveQuestionsOnceAndBypassesNonQuestionSkip() {
        val answers = listOf(
            "First manual answer.",
            "[非问题] Second manual answer.",
            "Third manual answer.",
            "Typed manual answer.",
            "Fourth transcript answer.",
        )
        val transport = RecordingTransport { index, request ->
            val answer = answers.getOrNull(index - 1) ?: error("unexpected extra network request #$index")
            sseResponse(request, answer)
        }
        var now = 10_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val coordinator = SpokenAnswerRequestCoordinator(session, dispatcher, nowMs = { now })
        val finals = mutableListOf<String>()
        val speakers = mutableListOf<SpeakerIdentity>()
        val parsedAnswers = mutableListOf<String>()
        fun state() = TranscriptState(
            active = true,
            finalized = finals.toList(),
            finalizedSpeakers = speakers.toList(),
            finalizedCount = finals.size.toLong(),
        )
        fun manual(typed: String? = null): TriggerDecision {
            val decision = dispatcher.submitManual(
                typedQuestion = typed,
                transcript = state(),
                mode = SpokenTriggerMode.AUTO,
                inFlight = false,
                topicKey = "turn:0",
                nowMs = now,
            )
            if (!decision.submitted) return decision
            val started = coordinator.begin(null, 1, false, null)
            val systemPrompt = interviewPrompt(
                resume = "",
                jd = "",
                language = "en-US",
                history = emptyList(),
                semanticNonQuestionGuard = false,
            )
            assertFalse(systemPrompt.contains(BilingualTranslation.NON_QUESTION_TAG))
            val output = StringBuilder()
            var error: String? = "not-called"
            val done = CountDownLatch(1)
            coordinator.requestAnswer(
                credentials = Credentials(deepSeekKey = "offline-test"),
                systemPrompt = systemPrompt,
                question = decision.question,
                onToken = { token -> output.append(token) },
                onDone = { failure ->
                    error = failure
                    if (failure == null) {
                        val parsed = BilingualTranslation.parseStreamingResponse(
                            output.toString(),
                            expectTranslationHeader = false,
                            isFinal = true,
                            allowNonQuestionMarker = false,
                        )
                        assertFalse(parsed.isNonQuestion)
                        parsedAnswers += parsed.answerBody.trim()
                        coordinator.complete(started.gateId, started.requestId, parsed.answerBody)
                    }
                    done.countDown()
                },
                requestClient = transport.client,
            )
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNull(error)
            dispatcher.onAnswerCompleted()
            return decision
        }

        try {
            // Three consecutive interviewer questions, one manual press each: exactly one request
            // per question, newest only, no cross-talk, and no old question re-sent afterwards.
            val questions = listOf(
                "What is JVM?",
                "How does GC work?",
                "Explain abstract classes and interfaces.",
            )
            questions.forEachIndexed { i, question ->
                now += 1_000L
                finals += question
                speakers += SpeakerIdentity.OTHER
                val decision = manual()
                assertTrue("manual answer should submit: $question", decision.submitted)
                assertEquals(question, decision.question)
                assertEquals("manual", decision.source)
            }
            assertEquals(questions, transport.requests.map { request ->
                val messages = JSONObject(request.bodyText()).getJSONArray("messages")
                messages.getJSONObject(messages.length() - 1).getString("content")
            })
            assertEquals(listOf("First manual answer.", "Second manual answer.", "Third manual answer."), parsedAnswers)
            assertEquals(3, transport.count)
            val repeated = manual()
            assertFalse(repeated.submitted)
            assertEquals(TriggerRejectReason.NO_PENDING_FRAGMENT, repeated.reason)
            assertEquals(3, transport.count)

            // Main-screen typed text wins over the latest transcript; the overlay button can still
            // answer the unconsumed transcript question afterwards.
            now += 1_000L
            finals += "What is a deadlock?"
            speakers += SpeakerIdentity.OTHER
            val typed = manual("Explain Redis persistence.")
            assertTrue(typed.submitted)
            assertEquals("Explain Redis persistence.", typed.question)
            val overlay = manual()
            assertTrue(overlay.submitted)
            assertEquals("What is a deadlock?", overlay.question)
            assertEquals(5, transport.count)
            assertEquals(
                listOf("Typed manual answer.", "Fourth transcript answer."),
                parsedAnswers.drop(3),
            )
            awaitNoActiveRequests()
        } finally {
            transport.shutdown()
        }
    }

    // ---- Test harnesses ----

    private class Dispatched(
        val prompt: String,
        val questionId: Long?,
        val revision: Int,
        val gateId: Long,
        val requestId: Long?,
        val inheritedContext: String = "",
        val isFollowUp: Boolean = false,
        val requiresSemanticCheck: Boolean = false,
    )

    private class RecordingTransport(
        private val responder: (Int, Request) -> Response,
    ) {
        val requests = CopyOnWriteArrayList<Request>()
        private val counter = AtomicInteger()
        val count: Int get() = requests.size
        val client: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val index = counter.incrementAndGet()
            requests += request
            responder(index, request)
        }.build()

        fun shutdown() {
            client.dispatcher.executorService.shutdown()
        }
    }

    private class TranscriptReplay(
        private val contextHints: String = "",
        private val vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
    ) {
        var now: Long = 1_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val prompts = mutableListOf<String>()
        private val finals = mutableListOf<String>()
        private val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)

        fun say(text: String, at: Long) {
            now = at
            finals += text
            val transcript = TranscriptState(
                active = true,
                finalized = finals.toList(),
                finalizedSpeakers = List(finals.size) { SpeakerIdentity.OTHER },
                finalizedCount = finals.size.toLong(),
            )
            dispatcher.collect(
                transcript = transcript,
                autoAssist = true,
                contextHints = contextHints,
                isGenerating = { false },
                canSubmit = { true },
                vocabularyEntries = vocabularyEntries,
                submitAnswer = { prompt -> prompts += prompt },
            )
        }
    }

    /**
     * Mirrors InterviewViewModel's spoken callback wiring while driving the real production
     * SpokenAnswerRequestCoordinator, SpokenQuestionSession, TranscriptQuestionDispatcher and
     * InterviewNetwork.requestAnswer (with a fake OkHttp transport).
     */
    private class ProductionOralDriver(
        private val transport: RecordingTransport,
        initialTimeMs: Long = 10_000L,
        private val vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
        private val contextHints: String = "MySQL Redis Spring Boot database",
        private val onDoneSeen: (Long) -> Unit = {},
    ) {
        private val lock = Any()
        var now: Long = initialTimeMs
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val actions = CopyOnWriteArrayList<OralSessionAction>()
        val dispatched = CopyOnWriteArrayList<Dispatched>()
        private val finals = ArrayList<String>()

        @Volatile var generating = false
        @Volatile var activeCall: Call? = null
        @Volatile var uiQuestionId: Long? = null
        @Volatile var uiQuestion: String = ""
        @Volatile var uiAnswer: String = ""
        @Volatile var uiQuestionTranslation: String = ""
        @Volatile var uiError: String = ""
        @Volatile var uiStatus: OralQuestionStatus = OralQuestionStatus.LISTENING
        @Volatile var uiShortAnswer: String = ""
        @Volatile var uiShortChineseAnswer: String = ""
        val recordedTurns = CopyOnWriteArrayList<Pair<Long, String>>()

        private val dispatcher: TranscriptQuestionDispatcher = TranscriptQuestionDispatcher(
            questions = queue,
            nowMs = { now },
            oralSession = session,
            onOralAction = ::onAction,
        )
        val coordinator = SpokenAnswerRequestCoordinator(
            session = session,
            dispatcher = dispatcher,
            nowMs = { now },
        )

        fun say(text: String, atMs: Long): List<SpeechClassification> = synchronized(lock) {
            now = atMs
            finals += text
            val transcript = TranscriptState(
                active = true,
                finalized = finals.toList(),
                finalizedSpeakers = List(finals.size) { SpeakerIdentity.OTHER },
                finalizedCount = finals.size.toLong(),
            )
            dispatcher.collect(
                transcript = transcript,
                autoAssist = true,
                contextHints = contextHints,
                isGenerating = { generating },
                canSubmit = { true },
                vocabularyEntries = vocabularyEntries,
                recentConversationContext = "",
                hasConversationContext = finals.size > 1,
                submitAnswer = ::submitAnswer,
            )
        }

        private fun onAction(action: OralSessionAction) {
            actions += action
            when (action) {
                is OralSessionAction.Wait -> {
                    cancelInFlightForOralChange(action.record.id, action.record.revision)
                    coordinator.setActiveQuestion(action.record.id, action.record.revision)
                    uiQuestionId = action.record.id
                    uiQuestion = action.record.displayText.ifBlank { action.record.rawText }
                    uiQuestionTranslation = ""
                    uiAnswer = ""
                    uiError = ""
                    uiStatus = OralQuestionStatus.LISTENING
                }
                is OralSessionAction.NeedsDetail -> {
                    cancelInFlightForOralChange(action.record.id, action.record.revision)
                    coordinator.setActiveQuestion(action.record.id, action.record.revision)
                    uiQuestionId = action.record.id
                    uiQuestion = action.record.displayText.ifBlank { action.record.rawText }
                    uiQuestionTranslation = ""
                    uiAnswer = ""
                    uiError = ""
                    uiStatus = OralQuestionStatus.NEEDS_DETAIL
                }
                is OralSessionAction.Submit -> {
                    if (action.record.id != coordinator.activeQuestionId) {
                        cancelInFlightForOralChange(action.record.id, action.record.revision)
                        queue.clearQueued()
                    }
                    coordinator.setActiveQuestion(action.record.id, action.record.revision)
                    uiQuestionId = action.record.id
                    uiQuestion = action.record.displayText.ifBlank { action.record.rawText }
                    uiQuestionTranslation = ""
                    uiAnswer = ""
                    uiError = ""
                    uiStatus = OralQuestionStatus.ANSWERING
                    generating = false
                }
                is OralSessionAction.Update, is OralSessionAction.Reanswer -> {
                    val record = when (action) {
                        is OralSessionAction.Update -> action.record
                        is OralSessionAction.Reanswer -> action.record
                        else -> error("unreachable")
                    }
                    cancelInFlightForOralChange(record.id, record.revision)
                    coordinator.setActiveQuestion(record.id, record.revision)
                    uiQuestionId = record.id
                    uiQuestion = record.displayText.ifBlank { record.rawText }
                    uiQuestionTranslation = ""
                    uiAnswer = ""
                    uiError = ""
                    uiStatus = OralQuestionStatus.ANSWERING
                    generating = false
                }
                is OralSessionAction.Duplicate -> Unit
                else -> Unit
            }
        }

        private fun cancelInFlightForOralChange(questionId: Long, revision: Int) {
            val same = coordinator.activeQuestionId == questionId && coordinator.activeRevision == revision
            if (same) return
            coordinator.invalidate()
            coordinator.cancelActiveRequest(now)
            activeCall?.cancel()
            activeCall = null
            val stoppedKey = coordinator.activeDedupKey
            coordinator.clearDedupKey()
            if (stoppedKey != null) dispatcher.onAnswerStopped(stoppedKey)
            if (generating) generating = false
        }

        private fun submitAnswer(prompt: String) {
            val dispatchedQuestion = dispatcher.currentDispatchedQuestion()
            val questionId = dispatchedQuestion?.questionId
            val revision = dispatchedQuestion?.revision ?: 1
            val dedupKey = dispatcher.currentDispatchedDedupKey()
            val inheritedContext = dispatchedQuestion?.inheritedContext.orEmpty()
            val isFollowUp = dispatchedQuestion?.isFollowUp == true
            val started = coordinator.begin(
                candidateQuestionId = questionId,
                revision = revision,
                preservePartial = false,
                dispatchedDedupKey = dedupKey,
            )
            val effectiveId = started.questionId
            val oralRecord = effectiveId?.let { session.recordFor(it) }
            val requiresSemanticCheck = oralRecord?.frame?.requiresSemanticCheck == true
            val systemPrompt = interviewPrompt(
                resume = "",
                jd = "",
                language = "en-US",
                history = emptyList(),
                semanticNonQuestionGuard = requiresSemanticCheck,
            )
            dispatched += Dispatched(
                prompt = prompt,
                questionId = effectiveId,
                revision = revision,
                gateId = started.gateId,
                requestId = started.requestId,
                inheritedContext = inheritedContext,
                isFollowUp = isFollowUp,
                requiresSemanticCheck = requiresSemanticCheck,
            )
            uiQuestionId = effectiveId
            uiQuestion = effectiveId?.let { session.recordFor(it)?.displayText } ?: prompt
            uiAnswer = ""
            uiShortAnswer = ""
            uiShortChineseAnswer = ""
            uiError = ""
            uiStatus = OralQuestionStatus.ANSWERING
            generating = true
            var output = ""
            val gateId = started.gateId
            val requestId = started.requestId
            val call = coordinator.requestAnswer(
                credentials = Credentials(deepSeekKey = "offline-test"),
                systemPrompt = systemPrompt,
                question = prompt,
                onToken = { token ->
                    synchronized(lock) {
                        if (coordinator.isCurrent(gateId)) {
                            output += token
                            val parsed = BilingualTranslation.parseStreamingResponse(
                                output,
                                expectTranslationHeader = false,
                                isFinal = false,
                            )
                            if (!parsed.awaitingMarker && !parsed.isNonQuestion) {
                                if (effectiveId != null) {
                                    coordinator.appendAnswerChunk(effectiveId, revision, parsed.answerBody)
                                }
                                uiAnswer = parsed.answerBody
                                uiShortAnswer = parsed.shortAnswer
                                uiShortChineseAnswer = parsed.shortChineseAnswer
                                uiQuestionTranslation = parsed.questionTranslation.ifBlank { uiQuestionTranslation }
                            }
                        }
                    }
                },
                onDone = { error ->
                    synchronized(lock) {
                        if (coordinator.isCurrent(gateId)) {
                            activeCall = null
                            if (error == null) {
                                val finalParsed = BilingualTranslation.parseStreamingResponse(
                                    output,
                                    expectTranslationHeader = false,
                                    isFinal = true,
                                )
                                if (finalParsed.isNonQuestion) {
                                    // Mirrors InterviewViewModel: the single authorized model call judged
                                    // the candidate as non-question -> SKIPPED with no answer/translation leak.
                                    val skipped = coordinator.skip(gateId, requestId, "model_non_question")
                                    uiAnswer = ""
                                    uiShortAnswer = ""
                                    uiShortChineseAnswer = ""
                                    uiQuestionTranslation = ""
                                    uiError = ""
                                    if (skipped && effectiveId != null) {
                                        uiStatus = session.recordFor(effectiveId)?.status ?: OralQuestionStatus.SKIPPED
                                    }
                                    generating = false
                                } else {
                                    val finalBody = finalParsed.answerBody.ifBlank { output }
                                    val accepted = if (effectiveId != null && requestId != null) {
                                        coordinator.complete(
                                            gateId = gateId,
                                            requestId = requestId,
                                            answer = finalBody,
                                            answerChinese = finalParsed.embeddedChineseAnswer,
                                        )
                                    } else true
                                    if (accepted && effectiveId != null) {
                                        val record = session.recordFor(effectiveId)
                                        recordedTurns += effectiveId to finalBody
                                        uiAnswer = record?.answer ?: finalBody
                                        uiShortAnswer = finalParsed.shortAnswer
                                        uiShortChineseAnswer = finalParsed.shortChineseAnswer
                                        uiQuestionTranslation = record?.questionTranslation.orEmpty()
                                        uiStatus = record?.status ?: OralQuestionStatus.COMPLETED
                                    }
                                    generating = false
                                }
                            } else {
                                coordinator.fail(gateId, dedupKey, error)
                                uiError = error
                                uiStatus = OralQuestionStatus.FAILED
                                generating = false
                            }
                        }
                    }
                    onDoneSeen(gateId)
                },
                onRetry = { _, _, _ ->
                    synchronized(lock) { output = "" }
                },
                requestClient = transport.client,
                retryBaseDelayMs = 1L,
            )
            activeCall = call
        }
    }

    private companion object {
        fun sseResponse(request: Request, content: String): Response {
            val frame = "data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(content)}},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n"
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .body(frame.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }

        fun timeoutAfterPartialResponse(request: Request, partial: String): Response {
            val frame = Buffer().writeUtf8(
                "data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(partial)}}}]}\n\n",
            )
            val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (frame.exhausted()) throw SocketTimeoutException()
                    return frame.read(sink, byteCount)
                }
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = "text/event-stream".toMediaType()
                override fun contentLength() = -1L
                override fun source() = source
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .body(body)
                .build()
        }

        fun gatedSseResponse(
            request: Request,
            entered: CountDownLatch,
            release: CountDownLatch,
            content: String,
        ): Response {
            val frame = Buffer().writeUtf8(
                "data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(content)}},\"finish_reason\":\"stop\"}]}\n\n" +
                    "data: [DONE]\n\n",
            )
            val source = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    entered.countDown()
                    if (frame.exhausted()) return -1L
                    check(release.await(5, TimeUnit.SECONDS))
                    if (frame.exhausted()) return -1L
                    return frame.read(sink, byteCount)
                }
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentType() = "text/event-stream".toMediaType()
                override fun contentLength() = -1L
                override fun source() = source
            }
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .body(body)
                .build()
        }

        fun Request.bodyText(): String = Buffer().also { body!!.writeTo(it) }.readUtf8()

        fun awaitNoActiveRequests() {
            awaitCondition { !InterviewNetwork.hasActiveRequests() }
            assertFalse(InterviewNetwork.hasActiveRequests())
        }

        fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("condition not met within ${timeoutMs}ms", condition())
        }

        fun decoder(onClose: () -> Unit = {}, decode: () -> String) = object : OfflineSpeechDecoder {
            override fun decode(pcm: ByteArray) = decode()
            override fun close() = onClose()
        }

        fun feedOfflineQuestion(session: OfflineAsrTranscription, chunkSize: Int = 1600) {
            val waveform = ShortArray(16_000) { if (it < 6400) (if (it % 2 == 0) 1200 else -1200) else 0 }
            val tail = waveform + ShortArray(3200)
            for (offset in tail.indices step chunkSize) {
                val chunk = tail.copyOfRange(offset, minOf(offset + chunkSize, tail.size))
                session.sendAudio(chunk, chunk.size)
            }
        }

        fun awaitTranscriptState(predicate: (TranscriptState) -> Boolean) = runBlocking {
            withTimeout(5000) { TranscriptStore.state.first(predicate) }
        }
    }
}
