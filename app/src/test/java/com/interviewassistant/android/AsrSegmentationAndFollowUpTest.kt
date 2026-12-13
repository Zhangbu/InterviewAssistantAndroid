package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrSegmentationAndFollowUpTest {
    @Test
    fun buffersIncompleteLeadInFragmentAndMergesWithContinuationIgnoringMidFiller() {
        var now = 10_000L
        val queue = QuestionQueue { now }

        val first = queue.collect(listOf("如果遇到高并发场景，"), 1)
        assertEquals(SpeechDecision.BUFFERED_FRAGMENT, first.single().decision)
        assertEquals(0, queue.size)
        assertTrue(queue.hasPendingFragment())

        now += 800L
        val filler = queue.collect(listOf("如果遇到高并发场景，", "嗯"), 2)
        assertEquals(SpeechDecision.FILLER, filler.single().decision)
        assertTrue(queue.hasPendingFragment())

        now += 900L
        val merged = queue.collect(listOf("如果遇到高并发场景，", "嗯", "怎么防止库存超卖"), 3)
        assertEquals(SpeechDecision.JOINED_FRAGMENT_QUESTION, merged.single().decision)
        assertFalse(queue.hasPendingFragment())
        assertEquals("如果遇到高并发场景，怎么防止库存超卖", queue.next())
    }

    @Test
    fun expiredIncompleteFragmentDegradesToBackgroundWithoutFalseAnswer() {
        var now = 20_000L
        val queue = QuestionQueue { now }

        val buffered = queue.collect(listOf("在你刚才提到的这个项目里，"), 1)
        assertEquals(SpeechDecision.BUFFERED_FRAGMENT, buffered.single().decision)
        assertEquals(0, queue.size)

        // Not expired yet
        now += 1_500L
        assertNull(queue.flushExpiredFragments())
        assertTrue(queue.hasPendingFragment())

        // Timeout expires -> degrades to background, does not false-trigger an answer
        now += 2_500L
        val flushed = queue.flushExpiredFragments()
        assertNotNull(flushed)
        assertEquals(SpeechDecision.BACKGROUND, flushed!!.decision)
        assertEquals(0, queue.size)
        assertFalse(queue.hasPendingFragment())

        // Next real question inherits that background cleanly
        queue.collect(listOf("在你刚才提到的这个项目里，", "核心瓶颈怎么定位"), 2)
        val prompt = queue.next().orEmpty()
        assertTrue(prompt.contains("在你刚才提到的这个项目里，"))
        assertTrue(prompt.endsWith("Question: 核心瓶颈怎么定位"))
    }

    @Test
    fun mergesEnglishSplitQuestionFragmentsCleanly() {
        var now = 30_000L
        val queue = QuestionQueue { now }

        val part1 = queue.collect(listOf("If you have a distributed cache,"), 1)
        assertEquals(SpeechDecision.BUFFERED_FRAGMENT, part1.single().decision)

        now += 1_200L
        val part2 = queue.collect(listOf("If you have a distributed cache,", "how would you prevent thundering herd"), 2)
        assertEquals(SpeechDecision.JOINED_FRAGMENT_QUESTION, part2.single().decision)
        assertEquals("If you have a distributed cache, how would you prevent thundering herd", queue.next())
    }

    @Test
    fun semanticQuestionClassifierCapturesSpokenPromptsAndBlocksCandidateNarration() {
        val shouldRecognize = listOf(
            "线上出现 OOM 一般怎么排查",
            "高并发下怎么保证数据一致性",
            "缓存和数据库双写一致性怎么保证",
            "分布式锁有哪些实现方式",
            "线程池的核心参数有哪些",
            "TCP 三次握手的过程讲一下",
            "如果 Redis 挂了怎么办",
            "In a microservices architecture, how do you handle distributed transactions",
            "Walk me through your system design",
        )
        shouldRecognize.forEach { prompt ->
            assertTrue("Expected question: $prompt", isUsefulQuestion(prompt))
        }

        val shouldNotTrigger = listOf(
            "我当时的做法是加了本地缓存和限流",
            "我们后来把索引改成了联合索引来排查慢查询",
            "我之前在项目里主要负责订单查询接口",
            "刚才已经讲过这个问题怎么处理",
            "收到",
            "got it",
        )
        shouldNotTrigger.forEach { statement ->
            assertFalse("Expected non-question: $statement", isUsefulQuestion(statement))
        }
    }

    @Test
    fun shortFollowUpsInheritPreviousTurnContextAndScopeDeduplicationByTopic() {
        var now = 50_000L
        val queue = QuestionQueue { now }

        // Context-only short follow-up must not fire cold without prior context
        assertFalse(isUsefulQuestion("还有吗", hasConversationContext = false))
        assertTrue(isUsefulQuestion("还有吗", hasConversationContext = true))
        assertTrue(isUsefulQuestion("为什么"))
        assertTrue(isUsefulQuestion("具体怎么实现"))
        assertTrue(isUsefulQuestion("Can you elaborate"))

        // Ask Topic A + follow-up "具体怎么实现"
        queue.collectCorrected(listOf("Redis 分布式锁怎么设计"), 1, "", topicContextKey = "turn:0")
        assertEquals("Redis 分布式锁怎么设计", queue.next())

        now += 5_000L
        val follow1 = queue.collectCorrected(
            listOf("Redis 分布式锁怎么设计", "具体怎么实现"),
            2,
            "",
            hasConversationContext = true,
            topicContextKey = "turn:1",
        )
        assertEquals(SpeechDecision.QUESTION, follow1.single().decision)
        assertEquals("具体怎么实现", queue.next())

        // Repeat same follow-up on SAME topic -> suppressed as duplicate
        now += 2_000L
        val repeatSameTopic = queue.collectCorrected(
            listOf("Redis 分布式锁怎么设计", "具体怎么实现", "具体怎么实现"),
            3,
            "",
            hasConversationContext = true,
            topicContextKey = "turn:1",
        )
        assertEquals(SpeechDecision.DUPLICATE_RECENT, repeatSameTopic.single().decision)

        // Move to Topic B -> same short follow-up "具体怎么实现" MUST be accepted again!
        now += 5_000L
        queue.collectCorrected(
            listOf("Kafka 怎么保证消息不丢失"),
            4,
            "",
            hasConversationContext = true,
            topicContextKey = "turn:2",
        )
        assertEquals("Kafka 怎么保证消息不丢失", queue.next())

        now += 3_000L
        val follow2 = queue.collectCorrected(
            listOf("Kafka 怎么保证消息不丢失", "具体怎么实现"),
            5,
            "",
            hasConversationContext = true,
            topicContextKey = "turn:3",
        )
        assertEquals(SpeechDecision.QUESTION, follow2.single().decision)
        assertEquals("具体怎么实现", queue.next())

        // Context inheritance for retrieval & LLM prompt
        val lastTurn = InterviewTurn(
            question = "Kafka 怎么保证消息不丢失",
            answer = "我会从生产者 ack=all、Broker 多副本刷盘和消费者手动提交位移三层保证。",
        )
        val retrievalQuery = FollowUpContextResolver.buildRetrievalQuery("具体怎么实现", lastTurn)
        assertTrue(retrievalQuery.contains("Kafka 怎么保证消息不丢失"))
        assertTrue(retrievalQuery.contains("具体怎么实现"))

        val promptNote = FollowUpContextResolver.buildPromptFollowUpNote("为什么", lastTurn)
        assertTrue(promptNote.contains("Kafka 怎么保证消息不丢失"))
        val systemPrompt = interviewPrompt("Resume", "JD", "zh-CN", listOf(lastTurn), followUpNote = promptNote)
        assertTrue(systemPrompt.contains("<followup_context>"))
        assertTrue(systemPrompt.contains("Kafka 怎么保证消息不丢失"))
    }
}
