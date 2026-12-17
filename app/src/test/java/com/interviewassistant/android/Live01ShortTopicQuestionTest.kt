package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test

/** LIVE-01: short spoken technical topic prompts without interrogatives or a question mark. */
class Live01ShortTopicQuestionTest {
    private val englishPositives = listOf(
        "Principles of HashMap.",
        "Princiipples of hashmap.",
        "Princiipples of hashm.",
        "HashMap principles.",
        "HashMap internal structure.",
        "hashmap internal structure",
        "The HashMap underlying implementation.",
        "Kafka commit offset mechanism.",
        "Redis cluster failover mechanism.",
        "Internal structure of ConcurrentHashMap.",
        "Expllain HashMap.",
        "Abstract classes and interfaces.",
        "Abstract classes and interfaces",
        "Interfaces and abstract classes.",
        "Classes, interfaces and inheritance.",
        "Encapsulation, inheritance and polymorphism.",
        "Compare abstract classes and interfaces.",
    )

    private val chinesePositives = listOf(
        "HashMap 的底层原理",
        "HashMap 的底层原理。",
        "hashmap底层原理",
        "Redis 持久化的实现原理",
        "应用层协议的工作原理",
        "会话保持的实现机制",
        "ConcurrentHashMap 在 JDK8 中的数据结构",
        "那 HashMap 的底层原理",
    )

    private val negatives = listOf(
        "HashMap principles are simple.",
        "The principles of HashMap are important.",
        "We discussed HashMap internal structure.",
        "This is the HashMap internal structure.",
        "I explained the HashMap principles.",
        "My project architecture.",
        "Thanks for the principles.",
        "Good architecture.",
        "Good architeccture.",
        "We discussed HashMap internall structure.",
        "Good morning, nice to meet you.",
        "Thank you.",
        "I worked on payment service last year.",
        "这就是 HashMap 的底层原理",
        "我了解 HashMap 的底层原理",
        "我们用了 HashMap 的底层结构",
        "刚才讲了 HashMap 的底层原理",
        "其实就是数组加链表的数据结构",
        "数组加链表是 HashMap 的数据结构",
        "面试官讲了 Redis 的持久化机制",
        "今天天气不错",
        "我之前负责订单系统",
        "The system and the service.",
        "The design and the structure.",
        "A model and a view.",
        "The meeting starts soon.",
        "Coffee and tea.",
        "The weather is nice today.",
        "I like abstract classes and interfaces.",
        "Our team discussed classes and interfaces.",
    )

    @Test fun shortTopicPromptsAreRecognizedWithoutQuestionMarks() {
        (englishPositives + chinesePositives).forEach {
            assertNotEquals("Should be a question: $it", QuestionReason.NONE, classifyQuestion(it, true))
            assertNotEquals("Should be a question without context: $it", QuestionReason.NONE, classifyQuestion(it, false))
        }
    }

    @Test fun statementsReportedSpeechAndUnrelatedContentDoNotTrigger() {
        negatives.forEach {
            assertEquals("Should not trigger: $it", QuestionReason.NONE, classifyQuestion(it, true))
        }
    }

    @Test fun legitimateDoubleLettersStillMatchOriginalCues() {
        listOf(
            "Tell me about Kafka.",
            "Will you add a cache",
            "Walk me through the commit process",
            "What is the difference between Kafka and RabbitMQ",
            "Explain Kafka offset commit",
        ).forEach { assertNotEquals("Should be a question: $it", QuestionReason.NONE, classifyQuestion(it, false)) }
    }

    @Test fun queuedPromptKeepsTheOriginalTranscriptText() {
        listOf("Princiipples of hashm.", "HashMap 的底层原理", "HashMap internal structure.").forEach { text ->
            val queue = QuestionQueue()
            queue.collect(listOf(text), 1)
            assertEquals(text, queue.next())
            assertNull(queue.next())
        }
    }

    @Test fun repeatedLetterVariantOfTheSameQuestionIsDeduplicated() {
        val queue = QuestionQueue()
        val first = queue.collect(listOf("Princiipples of hashmap."), 1)
        assertEquals(SpeechDecision.QUESTION, first.single().decision)
        val second = queue.collect(listOf("Princiipples of hashmap.", "Principles of HashMap."), 2)
        assertEquals(SpeechDecision.DUPLICATE_RECENT, second.single().decision)
        val third = queue.collect(listOf("Princiipples of hashmap.", "Principles of HashMap.", "HashMap 的底层原理"), 3)
        assertEquals(SpeechDecision.QUESTION, third.single().decision)
        val fourth = queue.collect(
            listOf("Princiipples of hashmap.", "Principles of HashMap.", "HashMap 的底层原理", "HashMap 的底层原理。"),
            4,
        )
        assertEquals(SpeechDecision.DUPLICATE_RECENT, fourth.single().decision)
        assertEquals("Princiipples of hashmap.", queue.next())
        assertEquals("HashMap 的底层原理", queue.next())
        assertNull(queue.next())
    }

    @Test fun selfSpeakerShortTopicIsSkippedButRecoverable() {
        val queue = QuestionQueue()
        val result = queue.collectCorrected(
            finals = listOf("HashMap 的底层原理"),
            count = 1,
            contextHints = "",
            speakers = listOf(SpeakerIdentity.SELF),
            skipSelfSpeaker = true,
        )
        assertEquals(SpeechDecision.SELF_SPEAKER_SKIPPED, result.single().decision)
        assertNull(queue.next())
        assertEquals("HashMap 的底层原理", queue.confirmSkippedSelfCandidate(1)?.correctedText)
        assertEquals("HashMap 的底层原理", queue.next())
    }

    @Test fun transcriptToAnswerTriggerWithAutoLanguageForEachShortPrompt() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val calls = mutableListOf<String>()
        var generating = false
        val finals = mutableListOf("What type is string?")
        fun collect() = dispatcher.collect(
            transcript = TranscriptState(active = true, finalized = finals.toList(), finalizedCount = finals.size.toLong()),
            autoAssist = true,
            contextHints = "",
            isGenerating = { generating },
            submitAnswer = { calls += it; generating = true },
        )
        collect()
        assertEquals(1, calls.size)

        val prompts = listOf(
            "Princiipples of hashmap." to "en-US",
            "HashMap principles." to "en-US",
            "HashMap internal structure." to "en-US",
            "HashMap 的底层原理" to "zh-CN",
        )
        prompts.forEach { (text, language) ->
            generating = false
            finals += text
            collect()
            val submitted = calls.last()
            assertTrue("Answer should be triggered for $text", submitted.endsWith(text))
            assertEquals(language, BilingualTranslation.resolveEffectiveAnswerLanguage(InterviewLanguageMode.AUTO, submitted))
            assertEquals(
                language == "en-US",
                BilingualTranslation.shouldRequestQuestionChineseTranslation(InterviewLanguageMode.AUTO, submitted, false),
            )
        }
        assertEquals(1 + prompts.size, calls.size)
    }

    @Test fun shortTopicRecoversAfterFailureAndCanBeReaskedAfterCancel() {
        val dispatcher = TranscriptQuestionDispatcher(QuestionQueue())
        val calls = mutableListOf<String>()
        val finals = mutableListOf("HashMap internal structure.")
        fun collect(canSubmit: Boolean = true) = dispatcher.collect(
            transcript = TranscriptState(active = true, finalized = finals.toList(), finalizedCount = finals.size.toLong()),
            autoAssist = true,
            contextHints = "",
            isGenerating = { false },
            canSubmit = { canSubmit },
            submitAnswer = { calls += it },
        )
        collect()
        assertEquals(listOf("HashMap internal structure."), calls)

        dispatcher.onAnswerFailed()
        finals += "HashMap internal structure."
        collect(canSubmit = false)
        assertEquals(2, calls.size)
        assertTrue(dispatcher.recentEvents().any { it.kind == AutoQuestionEventKind.RECOVERED_AFTER_ERROR })

        dispatcher.onAnswerStopped()
        finals += "Princiipples of hashmap."
        collect()
        assertEquals(3, calls.size)
        assertTrue(calls.last().endsWith("Princiipples of hashmap."))
    }
}
