package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishInterviewPromptTest {
    private fun dispatched(vararg finals: String): List<String> {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue(), oralSession = SpokenQuestionSession())
        val answers = mutableListOf<String>()
        finals.forEachIndexed { i, _ ->
            dispatcher.collect(
                TranscriptState(active = true, finalized = finals.take(i + 1), finalizedCount = i + 1L),
                autoAssist = true, contextHints = "", isGenerating = { false },
            ) { answers += it }
        }
        return answers
    }

    private val prompt = "Briefly explain what you know about class loaders."
    private val followUp = "Is it possible to bypass the parent delegation model, and if so, how?"

    @Test fun originalQuestions() {
        val questions = listOf("Object Creation？", "$prompt $followUp")
        assertEquals(questions, dispatched(*questions.toTypedArray()))
    }

    @Test fun noPunctuation() {
        val questions = listOf("object creation", "briefly explain what you know about class loaders is it possible to bypass the parent delegation model and if so how")
        assertEquals(questions, dispatched(*questions.toTypedArray()))
    }

    @Test fun separateFinals() {
        assertEquals(listOf(prompt, "$prompt $followUp"), dispatched(prompt, followUp))
    }

    @Test fun topicMentionsAndNarrationDoNotTriggerAnswers() {
        assertEquals(emptyList<String>(), dispatched("We discussed object creation.", "Object creation is expensive.",
            "I briefly explained class loaders.", "Good morning", "My object creation"))
    }

    @Test fun pauseBeforeTopicPreservesTheRequest() {
        val promptStart = "Briefly explain what you know about"
        assertEquals(listOf("$promptStart class loaders"), dispatched(promptStart, "class loaders"))
    }

    @Test fun differentSubjectsAreNotDuplicates() {
        val questions = listOf("Briefly explain class loaders", "Briefly explain object creation")
        assertEquals(questions, dispatched(*questions.toTypedArray()))
    }

    @Test fun phoneReplayDoesNotLoseFirstHalfOrResubmitCombinedFinal() {
        val second = "Is it possible to bypass the parent delegation model And if so, how."
        val repeated = "$prompt ${followUp.dropLast(1)}."
        assertEquals(listOf(prompt, "$prompt $second"), dispatched(prompt, second, repeated))
    }

    @Test fun unrelatedNextQuestionStaysSeparate() {
        val next = "Is it possible to prevent a deadlock."
        assertEquals(listOf(prompt, next), dispatched(prompt, next))
    }

    @Test fun repeatedAspectPromptDispatchesOnceAfterDifferentQuestion() {
        val previous = "What is the underlying reception of education."
        val next = "What is the underlying principle of annotations."
        val prompt = "Advantages of Spring MVC."
        assertEquals(listOf(previous, next, prompt), dispatched(previous, next, "Advantages of spring MVC.", prompt))
    }

    @Test fun nounPromptsKeepAspectAndSubjectDistinct() {
        val prompts = listOf("advantages of distributed tracing", "disadvantages of distributed tracing",
            "benefits of event sourcing", "event sourcing limitations", "purpose of annotations",
            "pros and cons of dependency injection", "use cases for distributed tracing")
        assertEquals(prompts, dispatched(*prompts.toTypedArray()))
    }

    @Test fun aspectStatementsDoNotTriggerAnswers() {
        assertEquals(emptyList<String>(), dispatched("I covered the advantages of Spring MVC.",
            "Benefits of caching include lower latency.", "Advantages of caching are obvious.",
            "We discussed the disadvantages of distributed tracing.", "my project benefits"))
    }

    @Test fun selfIntroductionPromptVariantsDispatchAndAnalyzeAsProjectQuestion() {
        val prompts = listOf(
            "Self-introduction",
            "The first question, please do a self-introduction in English.",
            "Please introduce yourself in English.",
            "Could you give a brief self-introduction in English?",
        )
        prompts.forEach { prompt ->
            assertEquals("dispatch $prompt", listOf(prompt), dispatched(prompt))
            val frame = OralQuestionAnalyzer.analyze(prompt)
            assertTrue("isQuestion $prompt", frame.isQuestion)
            assertTrue("hasConcreteQuestion $prompt", frame.hasConcreteQuestion)
            assertEquals("primaryTopic $prompt", "Self-introduction", frame.primaryTopic)
            assertTrue("topics $prompt", frame.topics.contains("Self-introduction"))
            assertEquals("intent $prompt", OralIntent.PROJECT, frame.intent)
            // Repeating the same request must keep a stable fingerprint for duplicate suppression.
            assertEquals(frame.fingerprint, OralQuestionAnalyzer.analyze(prompt).fingerprint)
        }
    }

    @Test fun selfIntroductionDispatchesAsNewQuestionAfterPreviousTopic() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val calls = mutableListOf<String>()
        val first = "How does HashMap resize?"
        val second = "The first question, please do a self-introduction in English."
        dispatcher.collect(
            TranscriptState(active = true, finalized = listOf(first), finalizedCount = 1),
            autoAssist = true, contextHints = "", isGenerating = { false },
            submitAnswer = { calls += it },
        )
        dispatcher.collect(
            TranscriptState(active = true, finalized = listOf(first, second), finalizedCount = 2),
            autoAssist = true, contextHints = "", isGenerating = { false },
            submitAnswer = { calls += it },
        )
        assertEquals(listOf(first, second), calls)
    }

    @Test fun normalizesJucSpokenVariantsWhilePreservingRawAndOrdinaryWords() {
        val variants = listOf(
            "What is J U C?" to "What is JUC?",
            "What is j.u.c?" to "What is JUC?",
            "what is j_u_c" to "what is JUC",
        )
        variants.forEach { (input, expected) ->
            val (normalized, corrections) = SpokenTermNormalizer.normalize(input)
            assertEquals(expected, normalized)
            assertTrue("expected a JUC correction for $input", corrections.any { it.replacement == "JUC" })
        }
        val (alreadyCanonical, _) = SpokenTermNormalizer.normalize("Explain JUC")
        assertEquals("Explain JUC", alreadyCanonical)

        listOf("Is this true?", "Jack and true story", "My true project").forEach { ordinary ->
            val (normalized, _) = SpokenTermNormalizer.normalize(ordinary)
            assertEquals(ordinary, normalized)
            assertFalse(normalized.contains("JUC"))
        }

        val frame = OralQuestionAnalyzer.analyze("What is J U C?", rawText = "What is J U C?")
        assertEquals("What is J U C?", frame.rawText)
        assertTrue(frame.canonicalText.contains("JUC"))
    }

    @Test fun lowConfidenceManualCorrectionSubmitsTypedQuestion() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val decision = dispatcher.submitManual(
            typedQuestion = "Please explain JUC",
            transcript = TranscriptState(
                active = true,
                finalized = listOf("Please explain j u c"),
                finalizedCount = 1,
            ),
            mode = SpokenTriggerMode.AUTO,
            inFlight = false,
            topicKey = "live",
            nowMs = 1_000L,
        )
        assertTrue(decision.submitted)
        assertEquals("Please explain JUC", decision.question)
    }
}
