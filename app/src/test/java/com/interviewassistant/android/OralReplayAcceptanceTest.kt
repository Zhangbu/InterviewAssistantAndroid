package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T01..T10 deterministic text replay + out-of-order async simulation.
 * No audio, device, provider or paid service is used; every request is a local fake.
 */
class OralReplayAcceptanceTest {

    private data class Dispatched(
        val prompt: String,
        val questionId: Long?,
        val revision: Int,
        val inheritedContext: String,
        val rawText: String,
        val atMs: Long,
    )

    private data class PendingAnswer(
        val dispatched: Dispatched,
        val oralRequestId: Long,
        var cancelled: Boolean = false,
    )

    private data class UiSnapshot(
        val questionId: Long? = null,
        val revision: Int = 1,
        val question: String = "",
        val questionTranslation: String = "",
        val answer: String = "",
        val answerChinese: String = "",
        val status: OralQuestionStatus = OralQuestionStatus.LISTENING,
    )

    private class ReplayHarness(
        var online: Boolean = true,
    ) {
        var now: Long = 1_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val actions = ArrayList<OralSessionAction>()
        val dispatched = ArrayList<Dispatched>()
        val completedAnswers = LinkedHashMap<Long, String>()
        val completedTranslations = LinkedHashMap<Long, String>()
        var externalRequests = 0
        var pendingAnswer: PendingAnswer? = null
        var inFlight: Boolean = false
        var ui = UiSnapshot()
        val finals = ArrayList<String>()
        val speakers = ArrayList<SpeakerIdentity>()
        var count = 0L
        var translations = LinkedHashMap<Long, String>()

        private val dispatcher = TranscriptQuestionDispatcher(
            questions = queue,
            nowMs = { now },
            oralSession = session,
            onOralAction = ::onAction,
        )

        private fun onAction(action: OralSessionAction) {
            actions += action
            when (action) {
                is OralSessionAction.Wait -> {
                    cancelPendingIfDifferent(action.record.id, action.record.revision)
                    ui = ui.copy(
                        questionId = action.record.id,
                        revision = action.record.revision,
                        question = action.record.displayText,
                        questionTranslation = "",
                        answer = "",
                        answerChinese = "",
                        status = OralQuestionStatus.LISTENING,
                    )
                }
                is OralSessionAction.NeedsDetail -> {
                    cancelPendingIfDifferent(action.record.id, action.record.revision)
                    ui = ui.copy(
                        questionId = action.record.id,
                        revision = action.record.revision,
                        question = action.record.displayText,
                        questionTranslation = "",
                        answer = "",
                        answerChinese = "",
                        status = OralQuestionStatus.NEEDS_DETAIL,
                    )
                }
                is OralSessionAction.Submit -> {
                    cancelPendingIfDifferent(action.record.id, action.record.revision)
                    ui = UiSnapshot(
                        questionId = action.record.id,
                        revision = action.record.revision,
                        question = action.record.displayText,
                        status = OralQuestionStatus.ANSWERING,
                    )
                }
                is OralSessionAction.Update -> {
                    cancelPendingIfDifferent(action.record.id, action.record.revision)
                    ui = UiSnapshot(
                        questionId = action.record.id,
                        revision = action.record.revision,
                        question = action.record.displayText,
                        status = OralQuestionStatus.ANSWERING,
                    )
                }
                is OralSessionAction.Reanswer -> {
                    cancelPendingIfDifferent(action.record.id, action.record.revision)
                    ui = UiSnapshot(
                        questionId = action.record.id,
                        revision = action.record.revision,
                        question = action.record.displayText,
                        status = OralQuestionStatus.ANSWERING,
                    )
                }
                else -> Unit
            }
        }

        private fun cancelPendingIfDifferent(questionId: Long, revision: Int) {
            val p = pendingAnswer ?: return
            if (p.dispatched.questionId == questionId && p.dispatched.revision == revision) return
            session.cancelAnswerRequest(p.oralRequestId, now)
            p.cancelled = true
            pendingAnswer = null
            inFlight = false
        }

        private fun onDispatch(prompt: String) {
            val q = dispatcher.currentDispatchedQuestion()
            val d = Dispatched(
                prompt = prompt,
                questionId = q?.questionId,
                revision = q?.revision ?: 1,
                inheritedContext = q?.inheritedContext.orEmpty(),
                rawText = q?.rawText.orEmpty(),
                atMs = now,
            )
            dispatched += d
            if (!online) return
            externalRequests++
            val qid = d.questionId ?: return
            val req = session.beginAnswerRequest(qid, d.revision, now) ?: return
            pendingAnswer = PendingAnswer(d, req.id)
            inFlight = true
        }

        private fun submit(question: String) {
            dispatcher.drain(
                isGenerating = { inFlight },
                canSubmit = { true },
                submitAnswer = ::onDispatch,
            )
        }

        fun say(text: String, atMs: Long): List<SpeechClassification> {
            now = atMs
            finals += text
            speakers += SpeakerIdentity.OTHER
            count = finals.size.toLong()
            val transcript = TranscriptState(
                active = true,
                finalized = finals.toList(),
                finalizedSpeakers = speakers.toList(),
                finalizedCount = count,
            )
            return dispatcher.collect(
                transcript = transcript,
                autoAssist = true,
                contextHints = "",
                isGenerating = { inFlight },
                canSubmit = { true },
                hasConversationContext = finals.size > 1,
                submitAnswer = ::onDispatch,
            )
        }

        fun tick(atMs: Long): List<OralSessionAction> {
            now = atMs
            val result = dispatcher.tickOral(
                nowMsOverride = atMs,
                isGenerating = { inFlight },
                canSubmit = { true },
                submitAnswer = ::onDispatch,
            )
            return result
        }

        fun complete(request: PendingAnswer, answer: String, chinese: String = "", atMs: Long): Boolean {
            now = atMs
            val accepted = session.completeAnswerRequest(
                requestId = request.oralRequestId,
                answer = answer,
                nowMs = atMs,
                usage = OralUsage(answer.length / 4, answer.length / 2),
                answerChinese = chinese,
            )
            if (accepted) {
                val record = session.recordFor(request.dispatched.questionId!!)!!
                ui = ui.copy(
                    questionId = record.id,
                    revision = record.revision,
                    question = record.displayText,
                    questionTranslation = record.questionTranslation,
                    answer = record.answer,
                    answerChinese = record.answerChinese,
                    status = record.status,
                )
                completedAnswers[record.id] = answer
                if (pendingAnswer === request) {
                    pendingAnswer = null
                    inFlight = false
                }
                submit("")
            } else {
                assertTrue(request.cancelled || session.recordFor(request.dispatched.questionId!!)?.revision != request.dispatched.revision ||
                    session.activeQuestionId() != request.dispatched.questionId)
            }
            return accepted
        }

        fun fail(request: PendingAnswer, error: String, atMs: Long): Boolean {
            now = atMs
            val accepted = session.failAnswerRequest(request.oralRequestId, error, atMs)
            if (accepted) {
                val record = session.recordFor(request.dispatched.questionId!!)!!
                ui = ui.copy(
                    questionId = record.id,
                    revision = record.revision,
                    question = record.displayText,
                    questionTranslation = record.questionTranslation,
                    answer = record.answer,
                    answerChinese = record.answerChinese,
                    status = record.status,
                )
                if (pendingAnswer === request) {
                    pendingAnswer = null
                    inFlight = false
                }
                submit("")
            }
            return accepted
        }

        fun beginTranslation(questionId: Long, revision: Int, atMs: Long): Long? {
            now = atMs
            return session.beginQuestionTranslationRequest(questionId, revision, atMs)?.id
        }

        fun completeTranslation(requestId: Long, translation: String, atMs: Long): Boolean {
            now = atMs
            val accepted = session.completeQuestionTranslation(requestId, translation, atMs)
            if (accepted) {
                val record = session.activeRecord
                if (record != null && session.activeQuestionId() == record.id &&
                    session.recordFor(record.id)?.questionTranslation == translation
                ) {
                    ui = ui.copy(questionTranslation = translation)
                }
                val req = session.history.flatMap { it.requests }.firstOrNull { it.id == requestId }
                if (req != null) completedTranslations[req.questionId] = translation
            }
            return accepted
        }

        fun activeQuestion(): OralQuestionRecord? = session.activeRecord
    }

    // ---- T01 ----

    @Test
    fun t01_two_questionsWithoutInterrogativeWordsAreAnsweredSeparately() {
        val h = ReplayHarness()
        h.say("HashMap, how it works", 1_000L)
        val first = h.dispatched.single()
        val firstReq = h.pendingAnswer!!
        assertTrue(h.complete(firstReq, "HashMap uses array plus linked list / tree bins.", atMs = 1_100L))
        assertEquals(first.questionId, h.ui.questionId)

        h.say("Your experience with Kafka", 2_000L)
        val second = h.dispatched.last()
        assertTrue(second.questionId != first.questionId)
        val secondReq = h.pendingAnswer!!
        assertTrue(h.complete(secondReq, "I used Kafka for order events with idempotent consumers.", atMs = 2_100L))

        assertEquals(2, h.completedAnswers.size)
        assertFalse(h.ui.question.contains("HashMap", ignoreCase = true))
        assertTrue(h.ui.question.contains("Kafka", ignoreCase = true))
        assertFalse(h.ui.answer.contains("HashMap", ignoreCase = true))
        assertTrue(h.dispatched.none { it.prompt.contains("HashMap") && it.prompt.contains("Kafka") })

        // Prompt rules still forbid inventing personal experience.
        val prompt = interviewPrompt("Resume: order service", "JD", "en-US", emptyList())
        assertTrue(prompt.contains("never invent experience", ignoreCase = true))
    }

    // ---- T02 ----

    @Test
    fun t02_pausesAfterFirstStringObjectNeverAnswerPrematurely() {
        for (pause in listOf(500L, 2_000L, 4_000L)) {
            val h = ReplayHarness()
            val t0 = 10_000L
            h.say("What's the difference between String,", t0)
            assertTrue(h.dispatched.isEmpty())
            assertTrue(h.tick(t0 + pause).isEmpty())
            assertTrue(h.dispatched.isEmpty())
            h.say("StringBuilder and StringBuffer?", t0 + pause + 100L)
            assertEquals(1, h.dispatched.size)
            val req = h.pendingAnswer!!
            assertTrue(h.complete(req, "String is immutable; StringBuilder is mutable and not synchronized; StringBuffer is synchronized.", atMs = t0 + pause + 500L))
            assertEquals(1, h.completedAnswers.size)
            assertEquals(1, h.session.history.size)
            assertTrue(h.session.history.single().displayText.contains("StringBuilder"))
            assertTrue(h.session.history.single().displayText.contains("StringBuffer"))
        }
    }

    // ---- T03 ----

    @Test
    fun t03_missingComparisonTimesOutToNeedsDetailThenJvmSwitchesImmediately() {
        val h = ReplayHarness()
        val t0 = 20_000L
        h.say("What's the difference between String…", t0)
        assertTrue(h.tick(t0 + 5_000L).filterIsInstance<OralSessionAction.NeedsDetail>().isNotEmpty())
        assertEquals(OralQuestionStatus.NEEDS_DETAIL, h.ui.status)
        assertTrue(h.dispatched.isEmpty())
        val waiting = h.activeQuestion()!!
        assertFalse(waiting.displayText.contains("StringBuilder"))
        assertFalse(waiting.displayText.contains("StringBuffer"))
        assertTrue(waiting.needsDetail.contains("比较对象"))

        h.say("What is JVM?", t0 + 6_000L)
        val d = h.dispatched.single()
        assertTrue(d.prompt.contains("JVM"))
        val req = h.pendingAnswer!!
        assertTrue(h.complete(req, "JVM runs Java bytecode.", atMs = t0 + 6_100L))
        assertEquals(d.questionId, h.ui.questionId)
        assertEquals("JVM runs Java bytecode.", h.ui.answer)
    }

    // ---- T04 ----

    @Test
    fun t04_missedQuestionAIsNeverAutoReplayedAfterBAndC() {
        val h = ReplayHarness()
        val t0 = 30_000L
        h.say("如果 Redis 挂了", t0)
        assertTrue(h.dispatched.isEmpty())
        h.say("What is JVM?", t0 + 1_000L)
        val b = h.dispatched.single()
        val bReq = h.pendingAnswer!!
        assertTrue(h.complete(bReq, "JVM is a virtual machine.", atMs = t0 + 1_100L))

        h.say("How does GC work?", t0 + 2_000L)
        assertEquals(2, h.dispatched.size)
        val c = h.dispatched.last()
        val cReq = h.pendingAnswer!!
        assertTrue(h.complete(cReq, "GC reclaims unreachable objects.", atMs = t0 + 2_100L))
        assertEquals("GC reclaims unreachable objects.", h.ui.answer)
        assertEquals(c.questionId, h.ui.questionId)

        // Long silence afterwards must not resurrect the missed fragment A.
        assertTrue(h.tick(t0 + 600_000L).isEmpty())
        assertEquals(2, h.dispatched.size)
        assertEquals(2, h.completedAnswers.size)
        assertTrue(h.session.history.none { it.displayText.contains("Redis") && it.answer.isNotBlank() })
        assertTrue(b.questionId != c.questionId)
    }

    // ---- T05 ----

    @Test
    fun t05_lateAnswerTranslationAndFailureRetryOfANeverOverwriteB() {
        val h = ReplayHarness()
        val t0 = 40_000L
        h.say("What is JVM?", t0)
        val a = h.dispatched.single()
        val aReq = h.pendingAnswer!!
        val aTr = h.beginTranslation(a.questionId!!, a.revision, t0 + 10L)!!

        h.say("How does GC work?", t0 + 100L)
        assertEquals(2, h.dispatched.size)
        val b = h.dispatched.last()
        val bReq = h.pendingAnswer!!
        assertTrue(h.complete(bReq, "GC frees unreachable objects.", "GC 回收不可达对象。", atMs = t0 + 200L))
        val bTr = h.beginTranslation(b.questionId!!, b.revision, t0 + 210L)!!
        assertTrue(h.completeTranslation(bTr, "GC 如何工作？", t0 + 250L))

        // A's answer arrives late: must be rejected/stale and cannot overwrite B.
        assertFalse(h.complete(aReq, "A late JVM answer", atMs = t0 + 300L))
        assertEquals(b.questionId, h.ui.questionId)
        assertEquals("GC frees unreachable objects.", h.ui.answer)
        assertEquals("GC 如何工作？", h.ui.questionTranslation)

        // A's translation arrives late: stored only on A, B UI stays intact.
        assertTrue(h.completeTranslation(aTr, "什么是 JVM？", t0 + 350L))
        assertEquals("GC 如何工作？", h.ui.questionTranslation)
        assertEquals("什么是 JVM？", h.session.recordFor(a.questionId!!)!!.questionTranslation)

        // A's late failure and retry attempt cannot resurrect A over B.
        assertFalse(h.fail(aReq, "late timeout", t0 + 400L))
        assertNull(h.session.retryAnswerRequest(a.questionId!!, t0 + 410L))
        assertEquals(b.questionId, h.ui.questionId)
        assertEquals("GC frees unreachable objects.", h.ui.answer)
        assertEquals(b.questionId, h.session.activeQuestionId())
    }

    // ---- T06 ----

    @Test
    fun t06_performanceFollowUpInheritsExpansionContextButKafkaIsIndependent() {
        val h = ReplayHarness()
        val t0 = 50_000L
        h.say("HashMap 怎么扩容？", t0)
        val q1 = h.dispatched.single()
        assertTrue(h.complete(h.pendingAnswer!!, "HashMap 扩容会 rehash。", atMs = t0 + 100L))

        h.say("那性能呢？", t0 + 500L)
        assertEquals(2, h.dispatched.size)
        val q2 = h.dispatched.last()
        assertTrue(q2.inheritedContext.contains("HashMap"))
        assertTrue(q2.inheritedContext.contains("扩容"))
        assertTrue(q2.questionId!! > q1.questionId!!)
        assertTrue(h.complete(h.pendingAnswer!!, "扩容时 rehash 可能带来停顿。", atMs = t0 + 600L))

        h.say("Kafka 怎么保证消息不丢？", t0 + 1_000L)
        val q3 = h.dispatched.last()
        assertTrue(q3.questionId!! > q2.questionId!!)
        assertTrue(q3.inheritedContext.isBlank())
        val rec3 = h.session.recordFor(q3.questionId!!)!!
        assertNull(rec3.parentId)
        assertTrue(h.complete(h.pendingAnswer!!, "Kafka 用副本和 acks 保证消息不丢。", atMs = t0 + 1_100L))
        assertFalse(h.ui.answer.contains("HashMap"))
    }

    // ---- T07 ----

    @Test
    fun t07_selfCorrectionToKafkaAndFillerRepeatDoNotDuplicateUntilExplicitReanswer() {
        val h = ReplayHarness()
        val t0 = 60_000L
        h.say("Redis 怎么保证消息不丢？", t0)
        val first = h.dispatched.single()
        assertTrue(h.complete(h.pendingAnswer!!, "Redis AOF/RDB...", atMs = t0 + 100L))

        h.say("Sorry, I mean Kafka. How does it handle retries?", t0 + 500L)
        val corrected = h.dispatched.last()
        assertEquals(first.questionId, corrected.questionId)
        assertEquals(2, corrected.revision)
        assertTrue(corrected.prompt.contains("Kafka"))
        assertFalse(corrected.prompt.contains("Redis"))
        assertTrue(h.complete(h.pendingAnswer!!, "Kafka retries via consumer groups and offset commits.", atMs = t0 + 600L))

        val requestsBeforeRepeat = h.externalRequests
        h.say("嗯，you know，Kafka 怎么处理重试？", t0 + 1_000L)
        assertEquals(requestsBeforeRepeat, h.externalRequests)
        assertTrue(h.actions.any { it is OralSessionAction.Duplicate })
        assertTrue(h.session.activeRecord!!.frame.primaryTopic.equals("Kafka", ignoreCase = true))
        assertEquals("Kafka retries via consumer groups and offset commits.", h.ui.answer)

        // Explicit re-answer request allows regeneration.
        h.say("请重新回答一遍 Kafka 怎么处理重试？", t0 + 1_500L)
        assertEquals(requestsBeforeRepeat + 1, h.externalRequests)
        val regen = h.dispatched.last()
        assertTrue(regen.prompt.contains("Kafka"))
        assertTrue(regen.revision >= 3)
        assertTrue(h.complete(h.pendingAnswer!!, "Kafka consumers retry with backoff and dead-letter topics.", atMs = t0 + 1_600L))
        assertTrue(h.ui.answer.contains("dead-letter"))
    }

    // ---- T08 ----

    @Test
    fun t08_statementsEvaluationsSelfAnswersAndColdNearSoundDoNotTriggerOrGuess() {
        val h = ReplayHarness()
        val t0 = 70_000L
        h.say("We discussed HashMap internals.", t0)
        h.say("Good architecture.", t0 + 200L)
        h.say("我当时的做法是加了本地缓存和限流。", t0 + 400L)
        h.say("Stam bill and stream buffer.", t0 + 600L)
        assertTrue(h.dispatched.isEmpty())
        assertTrue(h.completedAnswers.isEmpty())

        // Cold "And Redis?" asks for detail instead of guessing persistence/cluster.
        h.say("And Redis?", t0 + 800L)
        assertTrue(h.dispatched.isEmpty())
        assertEquals(OralQuestionStatus.NEEDS_DETAIL, h.ui.status)
        assertTrue(h.session.activeRecord!!.needsDetail.isNotBlank())

        // A real question afterwards still answers normally.
        h.say("What is JVM?", t0 + 1_200L)
        assertEquals(1, h.dispatched.size)
        assertTrue(h.complete(h.pendingAnswer!!, "JVM runs Java bytecode.", atMs = t0 + 1_300L))
        assertEquals("JVM runs Java bytecode.", h.ui.answer)
    }

    // ---- T09 ----

    @Test
    fun t09_englishFirstDelayedChineseTranslationAndReviewStayPerQuestion() {
        val h = ReplayHarness()
        val t0 = 80_000L
        h.say("What is JVM?", t0)
        val a = h.dispatched.single()
        val aTr = h.beginTranslation(a.questionId!!, a.revision, t0 + 10L)!!
        assertTrue(h.complete(h.pendingAnswer!!, "JVM executes Java bytecode.", atMs = t0 + 100L))
        // English is readable before the Chinese translation arrives.
        assertEquals("JVM executes Java bytecode.", h.ui.answer)
        assertEquals("", h.ui.questionTranslation)

        h.say("How does GC work?", t0 + 500L)
        val b = h.dispatched.last()
        val bReq = h.pendingAnswer!!
        val bTr = h.beginTranslation(b.questionId!!, b.revision, t0 + 510L)!!
        // A's delayed Chinese question translation must not appear under B.
        assertTrue(h.completeTranslation(aTr, "什么是 JVM？", t0 + 550L))
        assertEquals("", h.ui.questionTranslation)
        assertTrue(h.complete(bReq, "GC reclaims unreachable objects.", "GC 回收不可达对象。", atMs = t0 + 600L))
        assertTrue(h.completeTranslation(bTr, "GC 如何工作？", t0 + 650L))
        assertEquals("GC 如何工作？", h.ui.questionTranslation)
        assertEquals("GC 回收不可达对象。", h.ui.answerChinese)

        // Manual review of A shows A's own question/translation/answer, flags newer question,
        // and returning to latest restores B without mixing content.
        val review = OralReviewState(
            records = h.session.history,
            activeQuestionId = h.session.activeQuestionId(),
            viewedQuestionId = a.questionId,
        )
        assertFalse(review.viewingLatest)
        assertTrue(review.newerQuestionAvailable)
        val viewed = review.viewed!!
        assertEquals("What is JVM?", viewed.displayText)
        assertEquals("什么是 JVM？", viewed.questionTranslation)
        assertEquals("JVM executes Java bytecode.", viewed.answer)
        val back = review.returnToLatest()
        assertTrue(back.viewingLatest)
        assertEquals(b.questionId, back.latest!!.id)
        assertEquals("How does GC work?", back.latest!!.displayText)

        // Action row is reserved below the answer viewport and background remains readable.
        val layout = OverlayCustomization.oralOverlayLayout(
            panelHeight = 640,
            reservedActionRowPx = 56,
            buttonCount = 3,
            answerTextPx = 900,
        )
        assertTrue(layout.answerViewportBottom <= 640 - 56)
        assertTrue(layout.backgroundOverlayAlpha >= 150)
    }

    // ---- T10 ----

    @Test
    fun t10_offlineNoExternalCallsAndOnlineTimeoutRecoversWithoutBlockingSecondQuestion() {
        // Offline: local classification still works and no external request is emitted.
        val offline = ReplayHarness(online = false)
        offline.say("HashMap 怎么扩容？", 1_000L)
        offline.say("What is JVM?", 2_000L)
        assertEquals(0, offline.externalRequests)
        assertTrue(offline.completedAnswers.isEmpty())
        assertTrue(offline.dispatched.isNotEmpty())

        // Online: while Q1 is still in flight, Q2 is not blocked; Q2 takes over and Q1's late answer
        // can never overwrite Q2.
        val online = ReplayHarness(online = true)
        online.say("What is JVM?", 3_000L)
        val q1 = online.dispatched.single()
        val req1 = online.pendingAnswer!!
        online.say("How does GC work?", 3_100L)
        assertEquals(2, online.dispatched.size)
        val q2 = online.dispatched.last()
        assertTrue(q2.questionId!! > q1.questionId!!)
        val req2 = online.pendingAnswer!!
        assertFalse(online.complete(req1, "Late JVM answer", atMs = 3_150L))
        assertTrue(online.complete(req2, "GC reclaims unreachable objects.", atMs = 3_200L))
        assertEquals("GC reclaims unreachable objects.", online.ui.answer)
        assertEquals(q2.questionId, online.ui.questionId)

        // Online timeout on Q1 marks it failed; Q2 afterwards is answered without being blocked.
        val afterTimeout = ReplayHarness(online = true)
        afterTimeout.say("What is JVM?", 3_500L)
        val timedOutReq = afterTimeout.pendingAnswer!!
        assertTrue(afterTimeout.fail(timedOutReq, "请求超时", 3_600L))
        assertEquals(OralQuestionStatus.FAILED, afterTimeout.ui.status)
        afterTimeout.say("How does GC work?", 3_700L)
        assertEquals(2, afterTimeout.dispatched.size)
        val recoveredReq = afterTimeout.pendingAnswer!!
        assertTrue(afterTimeout.complete(recoveredReq, "GC reclaims unreachable objects.", atMs = 3_800L))
        assertEquals("GC reclaims unreachable objects.", afterTimeout.ui.answer)
        assertTrue(afterTimeout.session.history.any { it.id == timedOutReq.dispatched.questionId && it.status == OralQuestionStatus.FAILED })

        // Online failure of the current question is recoverable by explicit retry.
        val retry = ReplayHarness(online = true)
        retry.say("What is JVM?", 4_000L)
        val failedReq = retry.pendingAnswer!!
        assertTrue(retry.fail(failedReq, "请求超时", 4_100L))
        assertEquals(OralQuestionStatus.FAILED, retry.ui.status)
        val retryRecord = retry.session.activeRecord!!
        val retried = retry.session.retryAnswerRequest(retryRecord.id, 4_200L)
        assertNotNull(retried)
        assertTrue(retry.complete(PendingAnswer(retry.dispatched.single(), retried!!.id), "JVM runs bytecode.", atMs = 4_300L))
        assertEquals("JVM runs bytecode.", retry.ui.answer)
    }

    @Test
    fun replayIsDeterministicAcrossRepeatedRuns() {
        fun run(): List<String> {
            val h = ReplayHarness()
            h.say("HashMap 怎么扩容？", 1_000L)
            h.complete(h.pendingAnswer!!, "rehash", atMs = 1_100L)
            h.say("那性能呢？", 2_000L)
            h.complete(h.pendingAnswer!!, "resize pause", atMs = 2_100L)
            h.say("Kafka 怎么保证消息不丢？", 3_000L)
            h.complete(h.pendingAnswer!!, "replicas and acks", atMs = 3_100L)
            return h.session.history.map { "${it.id}:${it.revision}:${it.displayText}:${it.answer}:${it.status}" }
        }
        assertEquals(run(), run())
    }
}
