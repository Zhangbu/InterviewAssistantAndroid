package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LIVE-02..10 spoken question understanding / versioning replay tests.
 * All inputs are synthetic text; no audio, device or network is used.
 */
class SpokenQuestionSessionTest {

    private fun analyze(text: String, hints: String = "") =
        OralQuestionAnalyzer.analyze(text, text, hints)

    // ---- LIVE-02: accents / near-sound technical terms with raw comparison ----

    @Test
    fun live02_normalizesNearSoundTermsAndKeepsRawTranscript() {
        val raw = "卡夫卡怎么保证消息不丢"
        val frame = analyze(raw)
        assertTrue(frame.canonicalText.contains("Kafka"))
        assertEquals(raw, frame.rawText)
        assertTrue(frame.topics.contains("Kafka"))
        assertTrue(frame.corrections.any { it.original == "卡夫卡" && it.replacement == "Kafka" })

        val hash = analyze("Hash Map 的扩容原理")
        assertTrue(hash.canonicalText.contains("HashMap"))
        assertEquals("Hash Map 的扩容原理", hash.rawText)
        assertTrue(hash.topics.contains("HashMap"))

        val typo = analyze("kafak 怎么保证顺序")
        assertTrue(typo.canonicalText.contains("Kafka"))
        assertEquals("kafak 怎么保证顺序", typo.rawText)

        // Unknown near-sound tokens are not guessed.
        val unknown = analyze("foo bar baz 是什么")
        assertTrue(unknown.canonicalText.contains("foo bar baz"))
    }

    // ---- LIVE-03: spoken intent / object / action / relation / negation ----

    @Test
    fun live03_extractsIntentObjectsActionsRelationAndNegation() {
        val f1 = analyze("HashMap 怎么扩容？")
        assertTrue(f1.isQuestion)
        assertEquals("HashMap", f1.primaryTopic)
        assertEquals(OralIntent.MECHANISM, f1.intent)
        assertTrue(f1.actions.contains("scale"))
        assertEquals("mechanism", f1.relation)

        val f2 = analyze("HashMap 和 Hashtable 有什么区别？")
        assertTrue(f2.isQuestion)
        assertEquals(OralIntent.DIFFERENCE, f2.intent)
        assertEquals("difference", f2.relation)
        assertTrue(f2.compareTopics.containsAll(listOf("HashMap", "Hashtable")))

        val f3 = analyze("为什么 Redis 单线程还这么快？")
        assertTrue(f3.isQuestion)
        assertEquals(OralIntent.REASON, f3.intent)
        assertEquals("reason", f3.relation)
        assertTrue(f3.topics.contains("Redis"))

        val f4 = analyze("Kafka 不能保证 exactly once 吗？")
        assertTrue(f4.isQuestion)
        assertTrue(f4.negated)

        // A single technical word is not enough to become a full question.
        val bare = analyze("Kafka")
        assertFalse(bare.hasConcreteQuestion)
        assertFalse(bare.isQuestion)
    }

    // ---- LIVE-04: pauses / completeness ----

    @Test
    fun live04_shortCompleteQuestionAnswersWithoutWaiting() {
        val session = SpokenQuestionSession()
        val actions = session.ingest("HashMap 怎么扩容？", 1_000L)
        val submit = actions.filterIsInstance<OralSessionAction.Submit>()
        assertEquals(1, submit.size)
        assertFalse(session.hasPending)
        assertTrue(submit.single().record.frame.hasConcreteQuestion)
    }

    @Test
    fun live04_incompleteComparisonWaitsForAllThreeStringTypesThenSubmitsOnce() {
        val session = SpokenQuestionSession()
        val t0 = 10_000L
        val a1 = session.ingest("What's the difference between String,", t0)
        assertTrue(a1.any { it is OralSessionAction.Wait })
        assertTrue(session.hasPending)

        // 0.5s pause
        val a2 = session.ingest("StringBuilder,", t0 + 500)
        assertTrue(a2.any { it is OralSessionAction.Wait })
        assertTrue(session.hasPending)

        // 2s pause
        val a3 = session.ingest("and StringBuffer?", t0 + 2_500)
        val submits = a3.filterIsInstance<OralSessionAction.Submit>()
        assertEquals(1, submits.size)
        assertFalse(session.hasPending)
        val record = submits.single().record
        assertTrue(record.displayText.contains("String", ignoreCase = true))
        assertTrue(record.displayText.contains("StringBuilder", ignoreCase = true))
        assertTrue(record.displayText.contains("StringBuffer", ignoreCase = true))
        assertEquals(1, session.history.size)
        assertEquals(OralIntent.DIFFERENCE, record.frame.intent)
        assertTrue(record.frame.compareTopics.size >= 3)
    }

    @Test
    fun live04_fourSecondPauseStillMergesInsteadOfPrematureAnswer() {
        val session = SpokenQuestionSession()
        val t0 = 20_000L
        assertTrue(session.ingest("What's the difference between String,", t0).any { it is OralSessionAction.Wait })
        // 4s later still inside comparison wait; nothing expired on its own.
        assertTrue(session.tick(t0 + 4_000).isEmpty())
        val merged = session.ingest("StringBuilder and StringBuffer?", t0 + 4_000)
        assertEquals(1, merged.filterIsInstance<OralSessionAction.Submit>().size)
        assertFalse(session.hasPending)
    }

    @Test
    fun live04_incompleteComparisonTimesOutToNeedsDetailWithoutGuessingSecondObject() {
        val session = SpokenQuestionSession()
        val t0 = 30_000L
        val wait = session.ingest("What's the difference between String…", t0)
        assertTrue(wait.any { it is OralSessionAction.Wait })
        assertTrue(session.tick(t0 + 1_000).isEmpty())

        val expired = session.tick(t0 + 60_000)
        val detail = expired.filterIsInstance<OralSessionAction.NeedsDetail>().single()
        assertEquals(OralStatusSet.COMPARISON, detail.missing)
        assertEquals(OralQuestionStatus.NEEDS_DETAIL, detail.record.status)
        assertTrue(detail.detail.contains("比较对象"))
        assertTrue(detail.record.displayText.contains("String"))
        assertFalse(detail.record.displayText.contains("StringBuilder"))
        assertEquals(1, session.history.size)

        // A clear new question immediately switches away from the waiting one.
        val next = session.ingest("What is JVM?", t0 + 61_000)
        val submit = next.filterIsInstance<OralSessionAction.Submit>().single()
        assertEquals("JVM", submit.record.frame.primaryTopic)
        assertTrue(submit.record.id > detail.record.id)
        assertEquals(OralQuestionStatus.ANSWERING, submit.record.status)
        assertEquals(submit.record.id, session.activeQuestionId())
    }

    @Test
    fun live04_conditionAndListIncompletenessAreBounded() {
        val session = SpokenQuestionSession()
        val t0 = 40_000L
        val cond = session.ingest("如果 Redis 挂了", t0)
        assertTrue(cond.any { it is OralSessionAction.Wait })
        val condExpired = session.tick(t0 + 60_000).filterIsInstance<OralSessionAction.NeedsDetail>().single()
        assertTrue(OralMissing.CONDITION in condExpired.missing)

        val list = session.ingest("Redis 有哪些数据结构，比如", t0 + 61_000)
        assertTrue(list.any { it is OralSessionAction.Wait })
        val listExpired = session.tick(t0 + 120_000).filterIsInstance<OralSessionAction.NeedsDetail>().single()
        assertTrue(OralMissing.LIST_ITEM in listExpired.missing)
    }

    @Test
    fun live04_statementAndSelfAnswerDoNotEnterWaitOrQuestion() {
        val session = SpokenQuestionSession()
        val a = session.ingest("HashMap 的底层是数组加链表", 1_000L)
        assertTrue(a.filterIsInstance<OralSessionAction.Submit>().isEmpty())
        assertTrue(a.any { it is OralSessionAction.Ignore })
        assertFalse(session.hasPending)
        assertEquals(0, session.history.size)
    }

    // ---- Judgment table ----

    @Test
    fun judgmentTable_coverAllRequiredDiscourseCases() {
        // 1. "HashMap 的底层…" -> "数据结构" completes the same question.
        run {
            val s = SpokenQuestionSession()
            val w = s.ingest("HashMap 的底层…", 1_000L)
            assertTrue(w.any { it is OralSessionAction.Wait })
            val done = s.ingest("数据结构", 1_500L)
            val submit = done.filterIsInstance<OralSessionAction.Submit>().single()
            assertTrue(submit.record.displayText.contains("数据结构"))
            assertEquals("HashMap", submit.record.frame.primaryTopic)
            assertEquals(1, s.history.size)
            assertEquals(OralIntent.MECHANISM, submit.record.frame.intent)
        }

        // 2. "HashMap 怎么扩容？" -> "那性能呢？" inherits the expansion context as a related follow-up.
        run {
            val s = SpokenQuestionSession()
            val q1 = s.ingest("HashMap 怎么扩容？", 1_000L).filterIsInstance<OralSessionAction.Submit>().single()
            val q2 = s.ingest("那性能呢？", 2_000L).filterIsInstance<OralSessionAction.Submit>().single()
            assertTrue(q2.followUp)
            assertEquals(q1.record.id, q2.record.parentId)
            assertTrue(q2.record.inheritedContext.contains("HashMap"))
            assertTrue(q2.record.id > q1.record.id)
        }

        // 3. "Redis…" -> "Sorry, I mean Kafka. How does it handle retries?" uses only Kafka.
        run {
            val s = SpokenQuestionSession()
            val first = s.ingest("Redis 怎么保证消息不丢？", 1_000L).filterIsInstance<OralSessionAction.Submit>().single()
            val fixed = s.ingest("Sorry, I mean Kafka. How does it handle retries?", 2_000L)
                .filterIsInstance<OralSessionAction.Update>().single()
            assertEquals(first.record.id, fixed.record.id)
            assertEquals("Kafka", fixed.record.frame.primaryTopic)
            assertTrue(fixed.record.displayText.contains("Kafka"))
            assertFalse(fixed.record.displayText.contains("Redis"))
            assertEquals(2, fixed.record.revision)
        }

        // 4. "介绍一下你的项目" -> "What is JVM?" switches immediately to a new question id.
        run {
            val s = SpokenQuestionSession()
            val a = s.ingest("介绍一下你的项目", 1_000L).filterIsInstance<OralSessionAction.Submit>().single()
            val b = s.ingest("What is JVM?", 2_000L).filterIsInstance<OralSessionAction.Submit>().single()
            assertTrue(b.record.id > a.record.id)
            assertNull(b.record.parentId)
            assertEquals("JVM", b.record.frame.primaryTopic)
            assertEquals(OralIntent.PROJECT, a.record.frame.intent)
        }

        // 5. "We discussed HashMap internals." -> "Good architecture." is statement/evaluation, not auto-answered.
        run {
            val s = SpokenQuestionSession()
            val a = s.ingest("We discussed HashMap internals.", 1_000L)
            assertTrue(a.filterIsInstance<OralSessionAction.Submit>().isEmpty())
            assertTrue(a.any { it is OralSessionAction.Ignore })
            val b = s.ingest("Good architecture.", 2_000L)
            assertTrue(b.filterIsInstance<OralSessionAction.Submit>().isEmpty())
            assertTrue(b.any { it is OralSessionAction.Ignore })
            assertEquals(0, s.history.size)
        }

        // 6. Candidate self-answer never triggers a question.
        run {
            val s = SpokenQuestionSession()
            val a = s.ingest("我当时的做法是加了本地缓存和限流", 1_000L)
            assertTrue(a.filterIsInstance<OralSessionAction.Submit>().isEmpty())
            assertEquals(0, s.history.size)
            val b = s.ingest("I usually use Redis for caching in my project.", 2_000L)
            assertTrue(b.filterIsInstance<OralSessionAction.Submit>().isEmpty())
        }

        // 7. "And Redis?" only inherits when the previous turn explicitly compared cache options;
        //    without such context it asks for clarification instead of guessing.
        run {
            val cold = SpokenQuestionSession()
            val a = cold.ingest("And Redis?", 1_000L)
            val detail = a.filterIsInstance<OralSessionAction.NeedsDetail>().single()
            assertTrue(detail.missing.contains(OralMissing.QUESTION_FOCUS))
            assertTrue(a.filterIsInstance<OralSessionAction.Submit>().isEmpty())

            val warm = SpokenQuestionSession()
            warm.ingest("Redis 和 Memcached 有什么区别？", 1_000L)
            val b = warm.ingest("And Redis?", 2_000L)
            val submit = b.filterIsInstance<OralSessionAction.Submit>().single()
            assertTrue(submit.followUp)
            assertEquals("Redis", submit.record.frame.primaryTopic)

            val hash = SpokenQuestionSession()
            hash.ingest("HashMap 怎么扩容？", 1_000L)
            val c = hash.ingest("And Redis?", 2_000L)
            assertTrue(c.filterIsInstance<OralSessionAction.Submit>().isEmpty())
            assertTrue(c.any { it is OralSessionAction.NeedsDetail })
        }
    }

    // ---- LIVE-05: anti cross-question / anti auto replay ----

    @Test
    fun live05_missedQuestionAIsNeverReplayedAfterBAndC() {
        val session = SpokenQuestionSession()
        val t0 = 50_000L
        // A is only an incomplete fragment, then B clearly interrupts it.
        assertTrue(session.ingest("如果 Redis 挂了", t0).any { it is OralSessionAction.Wait })
        val b = session.ingest("What is JVM?", t0 + 1_000).filterIsInstance<OralSessionAction.Submit>().single()
        assertFalse(session.hasPending)
        assertEquals("JVM", b.record.frame.primaryTopic)
        val c = session.ingest("How does GC work?", t0 + 2_000).filterIsInstance<OralSessionAction.Submit>().single()
        assertEquals("GC", c.record.frame.primaryTopic)
        assertTrue(c.record.id > b.record.id)

        // Even long after, the old fragment must not be finalized/replayed automatically.
        assertTrue(session.tick(t0 + 500_000).isEmpty())
        assertEquals(2, session.history.count { it.status != OralQuestionStatus.SUPERSEDED })
        assertTrue(session.history.filter { it.status != OralQuestionStatus.SUPERSEDED }.none { it.displayText.contains("Redis") })
        assertTrue(session.history.filter { it.status == OralQuestionStatus.SUPERSEDED }.all { it.answer.isBlank() && it.requestCount == 0 })
    }

    @Test
    fun live05_followUpInheritsButIndependentNewQuestionDoesNotBorrowOldContext() {
        val session = SpokenQuestionSession()
        val t0 = 60_000L
        val a = session.ingest("HashMap 怎么扩容？", t0).filterIsInstance<OralSessionAction.Submit>().single()
        val b = session.ingest("那性能呢？", t0 + 1_000).filterIsInstance<OralSessionAction.Submit>().single()
        assertTrue(b.followUp)
        val c = session.ingest("Kafka 怎么保证消息不丢？", t0 + 2_000).filterIsInstance<OralSessionAction.Submit>().single()
        assertFalse(c.followUp)
        assertNull(c.record.parentId)
        assertEquals("Kafka", c.record.frame.primaryTopic)
        assertFalse(c.record.inheritedContext.contains("HashMap"))
        assertTrue(c.record.id > b.record.id)
        assertTrue(a.record.id < b.record.id)
    }

    // ---- LIVE-06: supplements / corrections ----

    @Test
    fun live06_notXButYAndExplicitSupplementUpdateRevisionOnlyWhenSubstantive() {
        val session = SpokenQuestionSession()
        val t0 = 70_000L
        val first = session.ingest("Redis 怎么保证消息不丢？", t0).filterIsInstance<OralSessionAction.Submit>().single()
        val corrected = session.ingest("不是 Redis，是 Kafka，它怎么保证消息不丢？", t0 + 1_000)
            .filterIsInstance<OralSessionAction.Update>().single()
        assertEquals(first.record.id, corrected.record.id)
        assertEquals(2, corrected.record.revision)
        assertEquals("Kafka", corrected.record.frame.primaryTopic)
        assertTrue(corrected.record.displayText.contains("Kafka"))
        assertFalse(corrected.record.displayText.contains("Redis"))

        val synced = session.ingest("补充一下，怎么保证消息不丢", t0 + 2_000)
            .filterIsInstance<OralSessionAction.Update>().single()
        assertEquals(3, synced.record.revision)
        assertTrue(synced.record.displayText.contains("Kafka"))
        assertTrue(synced.record.displayText.contains("消息不丢"))
        // Old revisions stay reviewable.
        assertTrue(synced.record.revisions.any { it.revision == 1 && it.displayText.contains("Redis") })
        assertTrue(synced.record.revisions.any { it.revision == 2 && it.displayText.contains("Kafka") })
    }

    @Test
    fun live06_rhetoricalBuShiQuestionIsNotTreatedAsCorrection() {
        val frame = analyze("HashMap 是不是线程安全的？")
        assertNull(frame.correction)
        assertTrue(frame.isQuestion)
        assertEquals("HashMap", frame.primaryTopic)
    }

    // ---- LIVE-07: question/answer consistency under late/out-of-order responses ----

    @Test
    fun live07_delayedOldAnswerAndRetryNeverOverwriteNewQuestion() {
        val session = SpokenQuestionSession()
        val t0 = 80_000L
        val a = session.ingest("What is JVM?", t0).filterIsInstance<OralSessionAction.Submit>().single().record
        val reqA = session.beginAnswerRequest(a.id, a.revision, t0 + 10)!!
        val b = session.ingest("How does GC work?", t0 + 100).filterIsInstance<OralSessionAction.Submit>().single().record
        val reqB = session.beginAnswerRequest(b.id, b.revision, t0 + 110)!!

        // A finishes late: must be marked STALE and must not touch B.
        assertFalse(session.completeAnswerRequest(reqA.id, "A late answer", t0 + 200, OralUsage(10, 20)))
        assertEquals(OralRequestStatus.STALE, reqA.status)
        assertEquals("", session.activeRecord!!.answer)
        assertTrue(session.activeRecord!!.answerError.isEmpty())

        // B succeeds.
        assertTrue(session.completeAnswerRequest(reqB.id, "B answer", t0 + 210, OralUsage(12, 30)))
        assertEquals("B answer", session.activeRecord!!.answer)
        assertEquals(OralQuestionStatus.COMPLETED, session.activeRecord!!.status)

        // A failed/retry cannot resurrect A over B.
        session.failAnswerRequest(reqA.id, "A failed late", t0 + 220)
        assertNull(session.retryAnswerRequest(a.id, t0 + 230))
        assertEquals(b.id, session.activeQuestionId())
        assertEquals("B answer", session.activeRecord!!.answer)
        assertEquals(1, b.requests.size)
        assertEquals(30, b.requests.single().usage?.outputTokens)
    }

    @Test
    fun live07_oldQuestionTranslationNeverOverwritesNewQuestion() {
        val session = SpokenQuestionSession()
        val t0 = 90_000L
        val a = session.ingest("What is JVM?", t0).filterIsInstance<OralSessionAction.Submit>().single().record
        val trA = session.beginQuestionTranslationRequest(a.id, a.revision, t0 + 10)!!
        val b = session.ingest("How does GC work?", t0 + 50).filterIsInstance<OralSessionAction.Submit>().single().record
        // A's delayed translation is stored on A only when still same revision; active B stays empty.
        assertTrue(session.completeQuestionTranslation(trA.id, "什么是 JVM？", t0 + 100))
        assertEquals("", session.activeQuestionTranslation())
        assertEquals("什么是 JVM？", session.recordFor(a.id)!!.questionTranslation)
        assertEquals("", b.questionTranslation)
    }

    @Test
    fun live07_retryOfFailedCurrentQuestionAndRevisionChangeInvalidatesOldRequest() {
        val session = SpokenQuestionSession()
        val t0 = 95_000L
        val a = session.ingest("Redis 怎么保证消息不丢？", t0).filterIsInstance<OralSessionAction.Submit>().single().record
        val req1 = session.beginAnswerRequest(a.id, a.revision, t0 + 10)!!
        assertTrue(session.failAnswerRequest(req1.id, "timeout", t0 + 20))
        assertEquals(OralQuestionStatus.FAILED, session.activeStatus())
        val retry = session.retryAnswerRequest(a.id, t0 + 30)!!
        assertEquals(OralRequestStatus.PENDING, retry.status)
        assertEquals(OralQuestionStatus.ANSWERING, session.activeStatus())

        // Revision bump while old request is pending makes old completion stale.
        val updated = session.ingest("Sorry, I mean Kafka. How does it handle retries?", t0 + 40)
            .filterIsInstance<OralSessionAction.Update>().single().record
        assertFalse(session.completeAnswerRequest(retry.id, "stale redis answer", t0 + 50))
        assertEquals(OralRequestStatus.STALE, retry.status)
        assertEquals("", session.activeRecord!!.answer)
        assertEquals(2, updated.revision)
    }

    // ---- LIVE-09: spoken-friendly prompts ----

    @Test
    fun live09_promptFavorsCoreFirstClarificationAndContextPriority() {
        val prompt = interviewPrompt("Resume", "JD", "en-US", emptyList())
        assertTrue(prompt.contains("Use English"))
        // Core answer first, then explanation/example.
        assertTrue(prompt.contains("first", ignoreCase = true))
        assertTrue(prompt.contains("example", ignoreCase = true))
        // One clarification sentence for ambiguous questions instead of listing guesses.
        assertTrue(prompt.contains("clarif", ignoreCase = true) || prompt.contains("澄清"))
        // Context priority: current utterance over related history over authorized materials.
        assertTrue(prompt.contains("current", ignoreCase = true) || prompt.contains("当前"))
    }

    // ---- LIVE-10: four visible states + review/back-to-latest model ----

    @Test
    fun live10_statusProgressionAndReviewStateAreExplicit() {
        val session = SpokenQuestionSession()
        val t0 = 100_000L
        val w = session.ingest("What's the difference between String…", t0)
        val listening = w.filterIsInstance<OralSessionAction.Wait>().single().record
        assertEquals(OralQuestionStatus.LISTENING, listening.status)
        session.tick(t0 + 60_000)
        assertEquals(OralQuestionStatus.NEEDS_DETAIL, session.activeStatus())

        val q = session.ingest("What is JVM?", t0 + 61_000).filterIsInstance<OralSessionAction.Submit>().single().record
        assertEquals(OralQuestionStatus.ANSWERING, session.activeStatus())
        val req = session.beginAnswerRequest(q.id, q.revision, t0 + 61_010)!!
        assertTrue(session.completeAnswerRequest(req.id, "JVM is a virtual machine.", t0 + 61_100))
        assertEquals(OralQuestionStatus.COMPLETED, session.activeStatus())

        val view = OralReviewState(records = session.history, activeQuestionId = session.activeQuestionId())
        // The earlier incomplete question transitioned to NEEDS_DETAIL after its bounded wait and keeps that state in review.
        assertEquals(OralQuestionStatus.NEEDS_DETAIL, view.recordFor(listening.id)!!.status)
        assertEquals(OralQuestionStatus.COMPLETED, view.latest?.status)
        // Reviewing an older question keeps its own status/text; a new answer only flags an update.
        val review = view.reviewing(listening.id)
        assertEquals(listening.id, review.viewedQuestionId)
        assertFalse(review.viewingLatest)
        assertTrue(review.newerQuestionAvailable)
        val back = review.returnToLatest()
        assertTrue(back.viewingLatest)
        assertNull(back.viewedQuestionId)
        assertEquals(q.id, back.latest?.id)
    }

    @Test
    fun live10_overlayLayoutModelDistinguishesFourPhasesAndAvoidsOverlap() {
        val states = listOf(
            OralQuestionStatus.LISTENING to "正在听…",
            OralQuestionStatus.NEEDS_DETAIL to "需要补充",
            OralQuestionStatus.ANSWERING to "正在回答…",
            OralQuestionStatus.COMPLETED to "已完成",
        )
        val labels = states.map { (status, label) -> status to label }
        assertEquals(4, labels.map { it.first }.distinct().size)

        // Latest button sits in reserved bottom action row, outside answer text viewport.
        val layout = OverlayCustomization.oralOverlayLayout(
            panelHeight = 600,
            reservedActionRowPx = 56,
            buttonCount = 3,
            answerTextPx = 900,
        )
        assertTrue(layout.answerViewportBottom <= 600 - 56)
        assertTrue(layout.buttonRowHeight >= 48)
        assertTrue(layout.buttonWidth > 0)
        assertTrue(layout.backgroundOverlayAlpha >= 150)
    }
    @Test
    fun live14AnalyzerHandlesStandaloneTopicsComparisonsFollowUpsAndNoise() {
        val objectCreation = analyze("Object creation in Java.")
        assertTrue(objectCreation.isQuestion)
        assertFalse(objectCreation.isStatement)
        assertFalse(objectCreation.needsContext)
        assertFalse(objectCreation.requiresSemanticCheck)
        assertEquals("Object creation in Java", objectCreation.primaryTopic)

        val spring = analyze("Advantages of Spring MVC.")
        assertTrue(spring.isQuestion)
        assertFalse(spring.requiresSemanticCheck)

        val dependency = analyze("How does dependency injection work?")
        assertTrue(dependency.isQuestion)
        assertFalse(dependency.needsContext)
        assertFalse(dependency.requiresSemanticCheck)

        val comparison = analyze("HashMap and ConcurrentHashMap.")
        assertTrue(comparison.isQuestion)
        assertEquals(OralIntent.DIFFERENCE, comparison.intent)
        assertTrue(comparison.topics.containsAll(listOf("HashMap", "ConcurrentHashMap")))
        assertFalse(comparison.requiresSemanticCheck)

        assertTrue(analyze("And performance?").needsContext)
        assertTrue(analyze("For example?").needsContext)

        val noise = analyze("OK, next.")
        assertTrue(noise.isConversationNoise)
        assertFalse(noise.isQuestion)
        assertTrue(noise.isStatement)

        val unknownNonTech = analyze("Team building activities.")
        assertTrue(unknownNonTech.isQuestion)
        assertTrue(unknownNonTech.requiresSemanticCheck)
        val unknownTech = analyze("Quantum computing.")
        assertTrue(unknownTech.isQuestion)
        assertTrue(unknownTech.requiresSemanticCheck)

        // LIVE-19: generic plural/coordinated technical topics without interrogatives are recognized,
        // while casual coordinated phrases with determiners are never guessed as questions.
        val abstractInterfaces = analyze("Abstract classes and interfaces.")
        assertTrue(abstractInterfaces.isQuestion)
        assertEquals(OralIntent.DIFFERENCE, abstractInterfaces.intent)
        assertFalse(abstractInterfaces.requiresSemanticCheck)
        val unknownShape = analyze("Zephyr RTOS scheduling.")
        assertTrue(unknownShape.isQuestion)
        listOf(
            "The system and the service.",
            "The design and the structure.",
            "A model and a view.",
            "The meeting starts soon.",
        ).forEach { text ->
            assertFalse("expected casual non-question: $text", analyze(text).isQuestion)
        }

        // Statements, personal mentions and near-sound fragments are never guessed as topics.
        listOf(
            "Object creation in my project.",
            "We discussed object creation in Java.",
            "I explained dependency injection.",
            "Good morning, nice to meet you.",
            "Thank you.",
            "Kafka",
            "Next.",
        ).forEach { text ->
            assertFalse("expected non-question: $text", analyze(text).isQuestion)
        }
    }

    @Test
    fun live14SkipAnswerRequestIsCurrentOnlyAndBlocksLateWrites() {
        val session = SpokenQuestionSession()
        val t0 = 110_000L
        val a = session.ingest("Quantum computing.", t0).filterIsInstance<OralSessionAction.Submit>().single().record
        assertTrue(a.frame.requiresSemanticCheck)
        val req = session.beginAnswerRequest(a.id, a.revision, t0 + 10)!!
        val tr = session.beginQuestionTranslationRequest(a.id, a.revision, t0 + 11)!!
        assertTrue(session.appendAnswerChunk(a.id, a.revision, "partial"))
        assertTrue(session.skipAnswerRequest(req.id, t0 + 20, "model_non_question"))
        assertEquals(OralQuestionStatus.SKIPPED, a.status)
        assertEquals(OralRequestStatus.SKIPPED, req.status)
        assertEquals(OralRequestStatus.CANCELLED, tr.status)
        assertEquals("", a.answer)
        assertEquals("", a.answerChinese)
        assertEquals("", a.questionTranslation)
        assertEquals("", a.answerError)
        assertNull(session.activeRecord)
        assertNull(session.activeQuestionId())
        assertNull(session.beginAnswerRequest(a.id, a.revision, t0 + 30))
        assertNull(session.beginQuestionTranslationRequest(a.id, a.revision, t0 + 31))
        assertFalse(session.appendAnswerChunk(a.id, a.revision, "late chunk"))
        assertFalse(session.updateAnswerChinese(a.id, a.revision, "迟到中文"))
        assertFalse(session.updateQuestionTranslation(a.id, a.revision, "迟到问题翻译"))
        assertFalse(session.completeQuestionTranslation(tr.id, "迟到问题翻译", t0 + 40))
        assertFalse(session.completeAnswerRequest(req.id, "late answer", t0 + 50))
        assertFalse(session.failAnswerRequest(req.id, "late failure", t0 + 51))
        assertFalse(session.skipAnswerRequest(req.id, t0 + 52))
        assertEquals(OralQuestionStatus.SKIPPED, session.history.single().status)

        // A delayed skip for an older in-flight request is STALE and cannot touch the newer active request.
        val b = session.ingest("How does GC work?", t0 + 100).filterIsInstance<OralSessionAction.Submit>().single().record
        val reqB = session.beginAnswerRequest(b.id, b.revision, t0 + 110)!!
        val c = session.ingest("What is JVM?", t0 + 200).filterIsInstance<OralSessionAction.Submit>().single().record
        val reqC = session.beginAnswerRequest(c.id, c.revision, t0 + 210)!!
        assertFalse(session.skipAnswerRequest(reqB.id, t0 + 220))
        assertEquals(OralRequestStatus.STALE, reqB.status)
        assertEquals(OralRequestStatus.PENDING, reqC.status)
        assertTrue(session.completeAnswerRequest(reqC.id, "JVM answer", t0 + 230))
        assertEquals("JVM answer", session.activeRecord!!.answer)
        assertEquals(OralQuestionStatus.COMPLETED, session.activeStatus())

        // No request id bound (e.g. pre-gate failure): marks the active question skipped and pending requests skipped.
        val d = session.ingest("Team building activities.", t0 + 300).filterIsInstance<OralSessionAction.Submit>().single().record
        val reqD = session.beginAnswerRequest(d.id, d.revision, t0 + 310)!!
        assertTrue(session.skipActiveQuestion(d.id, t0 + 320, "model_non_question"))
        assertEquals(OralQuestionStatus.SKIPPED, d.status)
        assertEquals(OralRequestStatus.SKIPPED, reqD.status)
        assertEquals("model_non_question", reqD.error)
        assertNull(session.activeQuestionId())
    }
}

private val OralStatusSet = object {
    val COMPARISON = setOf(OralMissing.COMPARISON_TARGET)
}
