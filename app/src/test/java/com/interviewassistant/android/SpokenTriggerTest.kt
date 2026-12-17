package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenTriggerTest {

    @Test
    fun parser_handlesObjectAccessSelfTriggersUnfamiliarPhraseAndFalseTriggers() {
        val defaults = SpokenTriggerWords.defaults
        val objectAccess = SpokenTriggerParser.parse("Object access and positioning.", defaults)
        assertFalse(objectAccess.triggered)

        val ok = SpokenTriggerParser.parse("OK, how does HashMap resize?", defaults)
        assertTrue(ok.triggered)
        assertEquals("OK", ok.matchedTrigger)
        assertEquals("how does HashMap resize?", ok.remainder)
        assertEquals("", ok.falseTriggerReason)

        val interviewerNext = SpokenTriggerParser.parse("OK next", defaults)
        assertTrue(interviewerNext.triggered)
        assertTrue(interviewerNext.falseTriggerReason.isNotBlank())

        val chinese = SpokenTriggerParser.parse("好的，HashMap 怎么扩容？", defaults)
        assertTrue(chinese.triggered)
        assertEquals("HashMap 怎么扩容？", chinese.remainder)

        val editable = SpokenTriggerParser.parse("Banana explain GC pauses", listOf("Banana", "OK"))
        assertTrue(editable.triggered)
        assertEquals("Banana", editable.matchedTrigger)
        assertEquals("explain GC pauses", editable.remainder)

        val repeated = SpokenTriggerParser.parse("OK, OK how does GC work?", defaults)
        assertTrue(repeated.triggered)
        assertEquals("how does GC work?", repeated.remainder)

        assertEquals(SpokenTriggerWords.defaults, SpokenTriggerWords.parse(null))
        assertEquals(listOf("Trigger", "好的"), SpokenTriggerWords.parse("Trigger, 好的, trigger"))
    }

    @Test
    fun modePolicy_defaultsToHybridAndRespectsAutoAndConsentGates() {
        assertEquals(SpokenTriggerMode.HYBRID, SpokenTriggerMode.parse(null))
        assertEquals(SpokenTriggerMode.AUTO, SpokenTriggerMode.parse("AUTO"))
        assertTrue(SpokenTriggerModePolicy.shouldUseAutomaticQuestions(SpokenTriggerMode.AUTO))
        assertTrue(SpokenTriggerModePolicy.shouldUseAutomaticQuestions(SpokenTriggerMode.HYBRID))
        assertFalse(SpokenTriggerModePolicy.shouldUseAutomaticQuestions(SpokenTriggerMode.SPOKEN_TRIGGER))
        assertFalse(SpokenTriggerModePolicy.shouldUseSpokenTriggers(SpokenTriggerMode.AUTO))
        assertTrue(SpokenTriggerModePolicy.shouldUseSpokenTriggers(SpokenTriggerMode.SPOKEN_TRIGGER))
        assertTrue(SpokenTriggerModePolicy.shouldUseSpokenTriggers(SpokenTriggerMode.HYBRID))
        assertFalse(SpokenTriggerModePolicy.shouldStartLocalMicTrigger(SpokenTriggerMode.HYBRID, consent = false))
        assertTrue(SpokenTriggerModePolicy.shouldStartLocalMicTrigger(SpokenTriggerMode.HYBRID, consent = true))
    }

    @Test
    fun localMicPolicy_degradesOnMissingConsentModelPermissionConflictOrMute() {
        fun gate(
            mode: SpokenTriggerMode = SpokenTriggerMode.HYBRID,
            consent: Boolean = true,
            model: Boolean = true,
            permission: Boolean = true,
            conflict: Boolean = false,
            muted: Boolean = false,
            capability: Boolean = true,
        ) = LocalMicTriggerPolicy.evaluate(mode, consent, model, permission, conflict, muted, capability)

        assertEquals(LocalMicTriggerGate.READY, gate())
        assertEquals(LocalMicTriggerGate.MODE_AUTO_DISABLED, gate(mode = SpokenTriggerMode.AUTO))
        assertEquals(LocalMicTriggerGate.CONSENT_REQUIRED, gate(consent = false))
        assertEquals(LocalMicTriggerGate.MODEL_MISSING, gate(model = false))
        assertEquals(LocalMicTriggerGate.PERMISSION_MISSING, gate(permission = false))
        assertEquals(LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT, gate(conflict = true))
        assertEquals(LocalMicTriggerGate.MICROPHONE_MUTED, gate(muted = true))
        assertEquals(LocalMicTriggerGate.CAPABILITY_MISSING, gate(capability = false))
    }

    @Test
    fun coordinator_ignoresInterviewerOkAndOkNextWhileKeepingPendingQuestion() {
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val topic = "turn:0"
        assertTrue(coordinator.observeInterviewerFragment(
            "Object access and positioning in the JVM.", 1L, SpeakerIdentity.OTHER, topic, 1_000L,
        ))
        // Interviewer acknowledgements are never pending fragments and never trigger.
        for ((index, text) in listOf("OK", "OK next", "OK, next question").withIndex()) {
            coordinator.onFinalizedUtterance(
                text = text, finalIndex = 10L + index, speaker = SpeakerIdentity.OTHER,
                mode = SpokenTriggerMode.HYBRID, triggerWords = words, inFlight = false,
                topicKey = topic, nowMs = 1_100L + index,
            )
        }
        assertEquals(1, coordinator.pendingCount(1_500L))
        // Unc ertain speaker acknowledgement is rejected.
        val uncertain = coordinator.onFinalizedUtterance(
            text = "OK", finalIndex = 20L, speaker = SpeakerIdentity.UNCERTAIN,
            mode = SpokenTriggerMode.HYBRID, triggerWords = words, inFlight = false,
            topicKey = topic, nowMs = 1_600L,
        )
        assertFalse(uncertain.submitted)
        assertEquals(TriggerRejectReason.NOT_USER, uncertain.reason)

        // Verified self trigger strips the trigger word and answers the pending interviewer question.
        val decision = coordinator.onFinalizedUtterance(
            text = "OK", finalIndex = 21L, speaker = SpeakerIdentity.SELF,
            mode = SpokenTriggerMode.HYBRID, triggerWords = words, inFlight = false,
            topicKey = topic, nowMs = 1_700L,
        )
        assertTrue(decision.submitted)
        assertEquals("Object access and positioning in the JVM.", decision.question)
        assertTrue(decision.usedPendingFragment)
        assertEquals(0, coordinator.pendingCount(1_800L))
    }

    @Test
    fun coordinator_autoModeRetainsIgnoredTopicForLaterTriggerAndCrossTopicClears() {
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val auto = coordinator.onFinalizedUtterance(
            text = "请介绍一下你的项目经验。", finalIndex = 1L, speaker = SpeakerIdentity.OTHER,
            mode = SpokenTriggerMode.AUTO, triggerWords = words, inFlight = false,
            topicKey = "turn:0", nowMs = 1_000L,
        )
        assertEquals(TriggerRejectReason.MODE_AUTO, auto.reason)
        assertEquals(1, coordinator.pendingCount(1_100L))

        // Different topic drops the old fragment.
        val crossTopic = coordinator.onVerifiedUserTrigger(
            text = "OK", mode = SpokenTriggerMode.HYBRID, triggerWords = words,
            inFlight = false, topicKey = "turn:1", nowMs = 1_200L,
        )
        assertFalse(crossTopic.submitted)
        assertEquals(TriggerRejectReason.NO_PENDING_FRAGMENT, crossTopic.reason)

        // Stale fragment expires.
        coordinator.observeInterviewerFragment(
            "How would you debug a slow SQL query?", 5L, SpeakerIdentity.OTHER, "turn:1", 2_000L,
        )
        val stale = coordinator.onVerifiedUserTrigger(
            text = "Sure", mode = SpokenTriggerMode.HYBRID, triggerWords = words,
            inFlight = false, topicKey = "turn:1", nowMs = 200_000L,
        )
        assertFalse(stale.submitted)
    }

    @Test
    fun coordinator_rejectsDuplicateConcurrentEmptyAndFiltersNonUserTriggers() {
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val topic = "turn:0"
        coordinator.observeInterviewerFragment(
            "Why does the G1 collector pause less than CMS?", 1L, SpeakerIdentity.OTHER, topic, 1_000L,
        )
        val concurrent = coordinator.onVerifiedUserTrigger(
            "OK", SpokenTriggerMode.HYBRID, words, inFlight = true, topicKey = topic, nowMs = 2_000L,
        )
        assertEquals(TriggerRejectReason.CONCURRENT, concurrent.reason)
        assertEquals(1, coordinator.pendingCount(2_100L))

        val submitted = coordinator.onVerifiedUserTrigger(
            "OK", SpokenTriggerMode.HYBRID, words, inFlight = false, topicKey = topic, nowMs = 2_500L,
        )
        assertTrue(submitted.submitted)
        assertEquals("Why does the G1 collector pause less than CMS?", submitted.question)

        // Repeated trigger after the fragment is consumed finds nothing (or duplicate) and never resends.
        val repeated = coordinator.onVerifiedUserTrigger(
            "OK", SpokenTriggerMode.HYBRID, words, inFlight = false, topicKey = topic, nowMs = 2_800L,
        )
        assertFalse(repeated.submitted)

        // Same question observed again inside the duplicate window is rejected.
        coordinator.observeInterviewerFragment(
            "Why does the G1 collector pause less than CMS?", 2L, SpeakerIdentity.OTHER, topic, 3_000L,
        )
        val duplicate = coordinator.onVerifiedUserTrigger(
            "Sure", SpokenTriggerMode.HYBRID, words, inFlight = false, topicKey = topic, nowMs = 3_200L,
        )
        assertFalse(duplicate.submitted)
        assertEquals(TriggerRejectReason.DUPLICATE, duplicate.reason)

        // Empty remainder with no pending fragment never sends an empty request.
        val empty = coordinator.onVerifiedUserTrigger(
            "Well", SpokenTriggerMode.HYBRID, words, inFlight = false, topicKey = topic, nowMs = 500_000L,
        )
        assertFalse(empty.submitted)
        assertTrue(empty.question.isEmpty())
    }

    @Test
    fun coordinator_threeConsecutiveQuestionsNeverMixAndManualFallbackWorks() {
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val topic = "turn:0"
        val fragments = listOf(
            "Explain how object access and positioning work in Java.",
            "How does HashMap handle collisions?",
            "What happens during a full GC pause?",
        )
        fragments.forEachIndexed { i, fragment ->
            val index = (i * 2 + 1).toLong()
            assertTrue(coordinator.observeInterviewerFragment(
                fragment, index, SpeakerIdentity.OTHER, topic, 1_000L + i * 1_000L,
            ))
            val decision = coordinator.onVerifiedUserTrigger(
                "OK", SpokenTriggerMode.HYBRID, words, inFlight = false,
                topicKey = topic, nowMs = 1_100L + i * 1_000L,
            )
            assertTrue(decision.submitted)
            assertEquals(fragment, decision.question)
            coordinator.onAnswerStarted(index)
            assertEquals(0, coordinator.pendingCount(1_200L + i * 1_000L))
        }

        // Manual immediate-answer fallback requires no trigger word.
        coordinator.observeInterviewerFragment(
            "Describe a production incident you debugged.", 9L, SpeakerIdentity.OTHER, topic, 10_000L,
        )
        val manual = coordinator.onManualImmediateAnswer(
            SpokenTriggerMode.HYBRID, inFlight = false, topicKey = topic, nowMs = 10_500L,
        )
        assertTrue(manual.submitted)
        assertEquals("Describe a production incident you debugged.", manual.question)
        assertEquals("manual", manual.source)
        val secondManual = coordinator.onManualImmediateAnswer(
            SpokenTriggerMode.HYBRID, inFlight = false, topicKey = topic, nowMs = 11_000L,
        )
        assertFalse(secondManual.submitted)
        assertEquals(TriggerRejectReason.NO_PENDING_FRAGMENT, secondManual.reason)
        // Explicit manual immediate answer works in AUTO mode too (no trigger word required).
        coordinator.observeInterviewerFragment(
            "Abstract classes and interfaces.", 11L, SpeakerIdentity.OTHER, topic, 11_500L,
        )
        val autoManual = coordinator.onManualImmediateAnswer(
            SpokenTriggerMode.AUTO, inFlight = false, topicKey = topic, nowMs = 12_000L,
        )
        assertTrue(autoManual.submitted)
        assertEquals("Abstract classes and interfaces.", autoManual.question)
        assertEquals("manual", autoManual.source)
        assertFalse(coordinator.onManualImmediateAnswer(
            SpokenTriggerMode.AUTO, inFlight = true, topicKey = topic, nowMs = 12_100L,
        ).submitted)
    }

    @Test
    fun coordinator_interviewerNeverTriggersWithThinkingPhraseAndStaysAvailableAsPendingFragment() {
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val topic = "turn:0"
        assertTrue(coordinator.observeInterviewerFragment(
            "Explain JVM memory areas.", 1L, SpeakerIdentity.OTHER, topic, 1_000L,
        ))
        // Interviewer saying a thinking-style trigger word (e.g. "Well, how does...") must never
        // trigger; the utterance remains eligible as the latest fragment, and no triggerText is
        // consumed so Hybrid's automatic pipeline can still classify it.
        for ((i, phrase) in listOf(
            "Well, how does class loading work?",
            "Let me think, explain GC roots.",
        ).withIndex()) {
            val decision = coordinator.onFinalizedUtterance(
                text = phrase, finalIndex = 10L + i, speaker = SpeakerIdentity.OTHER,
                mode = SpokenTriggerMode.HYBRID, triggerWords = words, inFlight = false,
                topicKey = topic, nowMs = 1_200L + i,
            )
            assertFalse(decision.submitted)
            assertEquals(TriggerRejectReason.NOT_USER, decision.reason)
            assertTrue(decision.triggerText.isEmpty())
        }
        val userTrigger = coordinator.onVerifiedUserTrigger(
            "OK", SpokenTriggerMode.HYBRID, words, inFlight = false, topicKey = topic, nowMs = 2_000L,
        )
        assertTrue(userTrigger.submitted)
        assertEquals("Let me think, explain GC roots.", userTrigger.question)
    }

    @Test
    fun productionDispatcher_unfamiliarEditablePhraseAndPauseGate() {
        var now = 10_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val submitted = ArrayList<String>()
        val finals = ArrayList<String>()
        val speakers = ArrayList<SpeakerIdentity>()
        var autoAssist = true
        var triggerWords = SpokenTriggerWords.defaults

        fun emit(text: String, speaker: SpeakerIdentity, at: Long) {
            now = at
            finals += text
            speakers += speaker
            dispatcher.collect(
                transcript = TranscriptState(
                    active = true,
                    finalized = finals.toList(),
                    finalizedSpeakers = speakers.toList(),
                    finalizedCount = finals.size.toLong(),
                ),
                autoAssist = autoAssist,
                contextHints = "",
                isGenerating = { false },
                submitAnswer = { submitted += it },
                topicContextKey = "turn:0",
                triggerMode = SpokenTriggerMode.SPOKEN_TRIGGER,
                triggerWords = triggerWords,
            )
        }

        // Paused: no pending fragments are collected or submitted.
        autoAssist = false
        emit("How do you verify object access in HotSpot?", SpeakerIdentity.OTHER, 10_000L)
        autoAssist = true
        assertTrue(submitted.isEmpty())
        val pausedTrigger = dispatcher.onVerifiedUserTrigger(
            "Let me think", SpokenTriggerMode.SPOKEN_TRIGGER, SpokenTriggerWords.defaults,
            inFlight = false, topicKey = "turn:0", nowMs = 10_500L,
        )
        assertFalse(pausedTrigger.submitted)

        emit("How do you verify object access in HotSpot?", SpeakerIdentity.OTHER, 11_000L)
        // Default editable trigger phrase "Let me think" answers the pending interviewer fragment.
        emit("Let me think", SpeakerIdentity.SELF, 11_500L)
        assertEquals(listOf("How do you verify object access in HotSpot?"), submitted)
        assertFalse(submitted.last().contains("Let me think"))

        // Editable custom trigger word works too.
        triggerWords = listOf("Banana", "OK")
        emit("Why is the G1 collector pause predictable?", SpeakerIdentity.OTHER, 12_000L)
        emit("Banana", SpeakerIdentity.SELF, 12_200L)
        assertEquals(listOf("Why is the G1 collector pause predictable?"), submitted.drop(1))
    }

    @Test
    fun productionDispatcher_hybridStillClassifiesInterviewerQuestionStartingWithOk() {
        var now = 10_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val submitted = ArrayList<String>()
        val finals = ArrayList<String>()
        val speakers = ArrayList<SpeakerIdentity>()

        fun emit(text: String, speaker: SpeakerIdentity, at: Long) {
            now = at
            finals += text
            speakers += speaker
            dispatcher.collect(
                transcript = TranscriptState(
                    active = true,
                    finalized = finals.toList(),
                    finalizedSpeakers = speakers.toList(),
                    finalizedCount = finals.size.toLong(),
                ),
                autoAssist = true,
                contextHints = "",
                isGenerating = { false },
                submitAnswer = { submitted += it },
                topicContextKey = "turn:0",
                triggerMode = SpokenTriggerMode.HYBRID,
                triggerWords = SpokenTriggerWords.defaults,
            )
        }

        emit("OK, how does HashMap resize its table?", SpeakerIdentity.OTHER, 10_000L)
        // Hybrid automatic path still answers the interviewer question even though it began with OK.
        assertTrue(submitted.any { it.contains("HashMap") })
        // Interviewer "OK next" / thinking phrase never submits a duplicate trigger answer.
        val count = submitted.size
        emit("OK next", SpeakerIdentity.OTHER, 11_000L)
        emit("Well, how does the G1 collector work?", SpeakerIdentity.OTHER, 11_500L)
        assertTrue(submitted.size <= count + 1)
        assertFalse(submitted.any { it.equals("OK next", ignoreCase = true) })
    }

    @Test
    fun productionDispatcher_spokenTriggerModeOnlyAnswersOnTriggerAndStripsTrigger() {
        var now = 10_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val submitted = ArrayList<String>()
        val decisions = ArrayList<TriggerDecision>()
        val finals = ArrayList<String>()
        val speakers = ArrayList<SpeakerIdentity>()

        fun emit(text: String, speaker: SpeakerIdentity, at: Long) {
            now = at
            finals += text
            speakers += speaker
            dispatcher.collect(
                transcript = TranscriptState(
                    active = true,
                    finalized = finals.toList(),
                    finalizedSpeakers = speakers.toList(),
                    finalizedCount = finals.size.toLong(),
                ),
                autoAssist = true,
                contextHints = "",
                isGenerating = { false },
                submitAnswer = { submitted += it },
                topicContextKey = "turn:0",
                triggerMode = SpokenTriggerMode.SPOKEN_TRIGGER,
                triggerWords = listOf("OK", "好的"),
                onTriggerDecision = { decisions += it },
            )
        }

        emit("Object access and positioning in HotSpot.", SpeakerIdentity.OTHER, 10_000L)
        // No trigger yet: automatic pipeline must not answer in SPOKEN_TRIGGER mode.
        assertTrue(submitted.isEmpty())
        emit("OK, how does the JVM verify object access?", SpeakerIdentity.SELF, 10_500L)
        assertEquals(listOf("how does the JVM verify object access?"), submitted)
        assertTrue(decisions.any { it.submitted })

        // Interviewer "OK next" never triggers or answers.
        emit("OK next", SpeakerIdentity.OTHER, 20_000L)
        assertEquals(1, submitted.size)

        // Local mic trigger uses the last complete interviewer fragment.
        emit("What is the difference between a process and a thread?", SpeakerIdentity.OTHER, 30_000L)
        val micDecision = dispatcher.onVerifiedUserTrigger(
            text = "好的", mode = SpokenTriggerMode.SPOKEN_TRIGGER, triggerWords = listOf("OK", "好的"),
            inFlight = false, topicKey = "turn:0", nowMs = 30_500L,
        )
        assertTrue(micDecision.submitted)
        assertEquals("What is the difference between a process and a thread?", micDecision.question)
        assertEquals("local_mic", micDecision.source)
    }

    @Test
    fun productionDispatcher_hybridStillAnswersAutomaticQuestionsButNotTriggerUtterances() {
        var now = 10_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val submitted = ArrayList<String>()
        val decisions = ArrayList<TriggerDecision>()
        val finals = ArrayList<String>()
        val speakers = ArrayList<SpeakerIdentity>()

        fun emit(text: String, speaker: SpeakerIdentity, at: Long) {
            now = at
            finals += text
            speakers += speaker
            dispatcher.collect(
                transcript = TranscriptState(
                    active = true,
                    finalized = finals.toList(),
                    finalizedSpeakers = speakers.toList(),
                    finalizedCount = finals.size.toLong(),
                ),
                autoAssist = true,
                contextHints = "",
                isGenerating = { false },
                submitAnswer = { submitted += it },
                topicContextKey = "turn:0",
                triggerMode = SpokenTriggerMode.HYBRID,
                triggerWords = SpokenTriggerWords.defaults,
                onTriggerDecision = { decisions += it },
            )
        }

        emit("What is JVM?", SpeakerIdentity.OTHER, 10_000L)
        assertTrue(submitted.isNotEmpty())
        // Trigger utterance from the self speaker must not be auto-answered as a question.
        val before = submitted.size
        emit("OK", SpeakerIdentity.SELF, 10_500L)
        assertEquals(before, submitted.size)

        // Verified local mic trigger answers the latest complete interviewer fragment that the
        // automatic path ignored, and strips the trigger word.
        emit("We use Kafka for order events and Redis for caching.", SpeakerIdentity.OTHER, 20_000L)
        val pending = dispatcher.pendingTriggerText(20_100L)
        assertTrue(pending != null && pending.contains("Kafka"))
        val decision = dispatcher.onVerifiedUserTrigger(
            "Sure", SpokenTriggerMode.HYBRID, SpokenTriggerWords.defaults,
            inFlight = false, topicKey = "turn:0", nowMs = 20_200L,
        )
        assertTrue(decision.submitted)
        assertTrue(decision.question.contains("Kafka"))
        assertFalse(decision.question.contains("Sure"))
    }

    @Test
    fun productionDispatcher_manualPathPrioritizesTypedAnswersOnceAndRestoresAfterFailure() {
        var now = 10_000L
        val dispatcher = TranscriptQuestionDispatcher(
            QuestionQueue(nowMs = { now }),
            nowMs = { now },
            oralSession = SpokenQuestionSession(),
        )
        fun transcript(vararg texts: String) = TranscriptState(
            active = true,
            finalized = texts.toList(),
            finalizedSpeakers = List(texts.size) { SpeakerIdentity.OTHER },
            finalizedCount = texts.size.toLong(),
        )
        val t1 = transcript("What is JVM?")

        // Main-screen typed question wins over the transcript and bypasses mode/classification.
        val typed = dispatcher.submitManual("  Explain HashMap  ", t1, SpokenTriggerMode.AUTO, false, "turn:0", now)
        assertTrue(typed.submitted)
        assertEquals("Explain HashMap", typed.question)
        assertEquals("manual", typed.source)

        // A second request while generating is rejected as concurrent and consumes nothing.
        val busy = dispatcher.submitManual(null, t1, SpokenTriggerMode.AUTO, true, "turn:0", now + 100)
        assertFalse(busy.submitted)
        assertEquals(TriggerRejectReason.CONCURRENT, busy.reason)
        dispatcher.onAnswerCompleted()

        // Overlay immediate-answer button shares the same coordinator and consumes the pending
        // transcript question once (typed question did not consume it).
        val overlay = dispatcher.submitManual(null, t1, SpokenTriggerMode.AUTO, false, "turn:0", now + 200)
        assertTrue(overlay.submitted)
        assertEquals("What is JVM?", overlay.question)
        assertEquals("manual", overlay.source)
        dispatcher.onAnswerCompleted()

        // Already-answered transcript entries are never re-sent by a later manual press.
        val old = dispatcher.submitManual(null, t1, SpokenTriggerMode.AUTO, false, "turn:0", now + 300)
        assertFalse(old.submitted)
        assertEquals(TriggerRejectReason.NO_PENDING_FRAGMENT, old.reason)

        // Duplicate typed text inside the duplicate window is ignored.
        val t2 = transcript("What is JVM?", "Explain GC roots.")
        val first = dispatcher.submitManual("Explain GC roots.", t2, SpokenTriggerMode.AUTO, false, "turn:0", now + 400)
        assertTrue(first.submitted)
        dispatcher.onAnswerCompleted()
        val duplicate = dispatcher.submitManual("explain gc roots.", t2, SpokenTriggerMode.AUTO, false, "turn:0", now + 500)
        assertFalse(duplicate.submitted)
        assertEquals(TriggerRejectReason.DUPLICATE, duplicate.reason)

        // After the duplicate window a manual transcript request is consumed; a failure/stop restores
        // it so the user can explicitly retry the exact same fragment.
        now += 9_000L
        val consumed = dispatcher.submitManual(null, t2, SpokenTriggerMode.AUTO, false, "turn:0", now)
        assertTrue(consumed.submitted)
        assertEquals("Explain GC roots.", consumed.question)
        dispatcher.onManualAnswerFailed()
        val retried = dispatcher.submitManual(null, t2, SpokenTriggerMode.AUTO, false, "turn:0", now + 100)
        assertTrue(retried.submitted)
        assertEquals("Explain GC roots.", retried.question)
        dispatcher.onAnswerCompleted()
        val afterRetry = dispatcher.submitManual(null, t2, SpokenTriggerMode.AUTO, false, "turn:0", now + 200)
        assertFalse(afterRetry.submitted)
    }

    @Test
    fun productionDispatcher_pauseResumeAndTopicChangeNeverReanswerOldQuestions() {
        var now = 20_000L
        val queue = QuestionQueue(nowMs = { now })
        val session = SpokenQuestionSession()
        val dispatcher = TranscriptQuestionDispatcher(queue, nowMs = { now }, oralSession = session)
        val finals = mutableListOf<String>()
        val speakers = mutableListOf<SpeakerIdentity>()
        fun state() = TranscriptState(
            active = true,
            finalized = finals.toList(),
            finalizedSpeakers = speakers.toList(),
            finalizedCount = finals.size.toLong(),
        )
        fun collect(
            autoAssist: Boolean,
            topic: String,
            triggerMode: SpokenTriggerMode = SpokenTriggerMode.SPOKEN_TRIGGER,
            submitAnswer: (String) -> Unit = {},
        ) = dispatcher.collect(
            transcript = state(),
            autoAssist = autoAssist,
            contextHints = "",
            isGenerating = { false },
            canSubmit = { true },
            submitAnswer = submitAnswer,
            topicContextKey = topic,
            triggerMode = triggerMode,
            triggerWords = SpokenTriggerWords.defaults,
        )

        // Q1 arrives in spoken-trigger mode: kept pending, never auto-answered.
        finals += "What is JVM?"
        speakers += SpeakerIdentity.OTHER
        collect(true, "turn:0")
        assertTrue(dispatcher.pendingTriggerText(now)!!.contains("JVM"))

        // Pause clears pending fragments. Q2 arrives while paused; manual fallback answers only the
        // newest unanswered question, never the older Q1.
        finals += "How does GC work?"
        speakers += SpeakerIdentity.OTHER
        now += 100
        collect(false, "turn:0")
        assertTrue(dispatcher.pendingTriggerText(now) == null)
        val pausedManual = dispatcher.submitManual(null, state(), SpokenTriggerMode.AUTO, false, "turn:0", now + 100)
        assertTrue(pausedManual.submitted)
        assertEquals("How does GC work?", pausedManual.question)
        dispatcher.onAnswerCompleted()
        val oldQ1 = dispatcher.submitManual(null, state(), SpokenTriggerMode.AUTO, false, "turn:0", now + 200)
        assertFalse(oldQ1.submitted)

        // Resuming does not re-answer the paused baseline; only a newly finalized question is eligible.
        val autoSubmitted = mutableListOf<String>()
        collect(true, "turn:0", SpokenTriggerMode.HYBRID, submitAnswer = { autoSubmitted += it })
        assertTrue(autoSubmitted.isEmpty())

        // Topic switch discards pending fragments from the old topic and cuts off old transcript
        // entries, while the new topic's question is still answerable.
        finals += "Explain abstract classes and interfaces."
        speakers += SpeakerIdentity.OTHER
        now += 100
        collect(true, "turn:1")
        val pending = dispatcher.pendingTriggerText(now)
        assertTrue(pending != null && pending.contains("abstract classes"))
        val newTopic = dispatcher.submitManual(
            null, state(), SpokenTriggerMode.SPOKEN_TRIGGER, false, "turn:1", now + 100,
        )
        assertTrue(newTopic.submitted)
        assertEquals("Explain abstract classes and interfaces.", newTopic.question)
        dispatcher.onAnswerCompleted()
        val repeated = dispatcher.submitManual(
            null, state(), SpokenTriggerMode.SPOKEN_TRIGGER, false, "turn:1", now + 200,
        )
        assertFalse(repeated.submitted)

        // Switching topic again before answering an old pending question drops it instead of
        // sending the old topic to the model.
        finals += "What is a deadlock?"
        speakers += SpeakerIdentity.OTHER
        now += 100
        collect(true, "turn:1")
        assertTrue(dispatcher.pendingTriggerText(now)!!.contains("deadlock"))
        val changedTopic = dispatcher.submitManual(
            null, state(), SpokenTriggerMode.SPOKEN_TRIGGER, false, "turn:2", now + 100,
        )
        assertFalse(changedTopic.submitted)
    }
}
