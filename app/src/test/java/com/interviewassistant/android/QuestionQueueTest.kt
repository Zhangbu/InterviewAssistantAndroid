package com.interviewassistant.android

import org.junit.Assert.*
import org.junit.Test

class QuestionQueueTest {
    @Test fun startsAfterCurrentFinalAndNeverReplays() {
        val queue = QuestionQueue()
        queue.baseline(2)
        queue.collect(listOf("old", "older"), 2)
        assertNull(queue.next())
        queue.collect(listOf("older", "Why?"), 3)
        assertEquals("Why?", queue.next())
        queue.collect(listOf("older", "Why?"), 3)
        assertNull(queue.next())
    }
    @Test fun queuesFollowupsInOrderAndSkipsFiller() {
        val queue = QuestionQueue()
        queue.collect(listOf("嗯", "Explain indexes", "Why?", "okay."), 4)
        assertEquals(2, queue.size)
        assertEquals("Explain indexes", queue.next())
        assertEquals("Why?", queue.next())
    }
    @Test fun pauseResumeDropsPendingAndPausedFinals() {
        val queue = QuestionQueue()
        queue.collect(listOf("first"), 1)
        queue.baseline(3)
        queue.collect(listOf("first", "paused", "paused too", "How would you test this"), 4)
        assertEquals("How would you test this", queue.next())
        assertNull(queue.next())
    }
    @Test fun boundedTranscriptUsesCountNotTextDeduplication() {
        val queue = QuestionQueue()
        queue.baseline(40)
        queue.collect(listOf("Why?", "Why?"), 42)
        assertEquals("Why?", queue.next())
        assertEquals("Why?", queue.next())
    }
    @Test fun recognizesChineseAndEnglishPromptsWithoutQuestionMark() {
        listOf("为什么选择 Redis", "你会如何处理缓存穿透", "那索引呢", "请用 Java 实现二分查找", "说说你的项目",
            "How would you diagnose this", "Could you explain the tradeoffs", "Please describe your project",
            "Explain indexes", "And why", "What about failures", "Continue").forEach {
            assertTrue("Should recognize: $it", isUsefulQuestion(it))
        }
    }

    @Test fun recognizesOrdinaryMandarinPromptsWithoutQuestionMarks() {
        listOf("我们想了解一下你是如何处理线上故障的", "请结合一个实际案例谈谈你的设计思路",
            "介绍一下你在上个项目中的职责", "如果让你重新设计这个系统你会怎么做").forEach {
            assertTrue("Should recognize ordinary spoken prompt: $it", isUsefulQuestion(it))
        }
    }

    @Test fun firstSpokenJucPromptSubmitsExactlyOnce() {
        val queue = QuestionQueue()
        val finals = listOf("聊一聊什么是 JUC。")
        queue.collectCorrected(finals, 1, "")
        assertEquals(finals.single(), queue.next())
        queue.collectCorrected(finals, 1, "")
        assertNull(queue.next())
    }

    @Test fun topicFirstInterrogativeIsRecognizedWithoutQuestionMark() {
        assertTrue(isUsefulQuestion("Java JUC 是什么。"))
        assertFalse(isUsefulQuestion("我知道 Java JUC 是什么。"))
        assertFalse(isUsefulQuestion("先聊一聊，大家今天都到了。"))
    }
    @Test fun statementsAndAcknowledgmentsDoNotTriggerRequests() {
        listOf("我们主要使用 Java 和 MySQL", "你刚才提到了缓存", "这个项目需要高可用", "面试现在开始",
            "I work on the payments team", "We use Redis for caching", "You mentioned indexes", "That makes sense", "Thanks.", "嗯").forEach {
            assertFalse("Should wait: $it", isUsefulQuestion(it))
        }
    }
    @Test fun backgroundWaitsForQuestionAndIsUsedOnce() {
        val queue = QuestionQueue()
        queue.collect(listOf("We handle payments at high volume"), 1)
        assertEquals(0, queue.size)
        queue.collect(listOf("We handle payments at high volume", "How would you scale it"), 2)
        val question = queue.next()!!
        assertTrue(question.contains("We handle payments at high volume"))
        assertTrue(question.endsWith("Question: How would you scale it"))
        queue.collect(listOf("Why?"), 3)
        assertEquals("Why?", queue.next())
    }
    @Test fun retrievalRequestContainsOnlyQuestionNotSensitiveSpokenBackground() {
        val queue = QuestionQueue()
        queue.collect(listOf("PRIVATE_MEDICAL_DETAIL from candidate"), 1)
        queue.collect(listOf("PRIVATE_MEDICAL_DETAIL from candidate", "What is your design?"), 2)
        val bundledQuestion = queue.next()!!
        val request = RemoteQuestionLibrary.request(bundledQuestion, "https://rag.example.invalid")
        val body = okio.Buffer().also { request.body!!.writeTo(it) }

        val json = org.json.JSONObject(body.readUtf8())
        assertEquals("What is your design?", json.getString("question"))
        assertFalse(json.toString().contains("PRIVATE_MEDICAL_DETAIL"))
        assertTrue(bundledQuestion.contains("PRIVATE_MEDICAL_DETAIL"))
    }
    @Test fun boundedBackgroundAndManualCorrectionBypassClassifier() {
        val queue = QuestionQueue()
        queue.collect(listOf("old background", "a".repeat(500), "second context", "third context"), 4)
        assertNull(queue.next())
        queue.enqueue("Correction: discuss the other service")
        val question = queue.next()!!
        assertFalse(question.contains("old background"))
        assertFalse(question.contains("a".repeat(401)))
        assertTrue(question.endsWith("Question: Correction: discuss the other service"))
        queue.collect(listOf("discarded context"), 5)
        queue.baseline(5)
        queue.enqueue("manual correction")
        assertEquals("manual correction", queue.next())
    }
}
