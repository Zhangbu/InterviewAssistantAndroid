package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualTranslationTest {
    @Test
    fun detectsEnglishQuestionsAndExcludesChineseOrMixedChineseQuestions() {
        assertTrue(BilingualTranslation.isEnglishQuestion("How does garbage collection work in JVM?"))
        assertTrue(BilingualTranslation.isEnglishQuestion("Explain the trade-offs between Redis and Memcached."))
        assertTrue(BilingualTranslation.isEnglishQuestion("Why?"))
        assertTrue(BilingualTranslation.isEnglishQuestion("<spoken_background>\nWe use Kafka.\n</spoken_background>\nQuestion: How do you guarantee ordering?"))

        assertFalse(BilingualTranslation.isEnglishQuestion("Redis 和 MySQL 有什么区别？"))
        assertFalse(BilingualTranslation.isEnglishQuestion("请解释 Java JUC 线程池的核心参数"))
        assertFalse(BilingualTranslation.isEnglishQuestion("为什么选择 Spring Boot"))
    }

    @Test
    fun embedsFirstLineTranslationRuleInExistingSinglePromptWithoutExtraRequest() {
        val withTranslation = interviewPrompt(
            resume = "Resume",
            jd = "JD",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = true,
        )
        assertTrue(withTranslation.contains(BilingualTranslation.HEADER_TAG))
        assertTrue(withTranslation.contains("Simplified Chinese"))

        val withoutTranslation = interviewPrompt(
            resume = "Resume",
            jd = "JD",
            language = "en-US",
            history = emptyList(),
            includeChineseTranslation = false,
        )
        assertFalse(withoutTranslation.contains(BilingualTranslation.HEADER_TAG))
    }

    @Test
    fun parsesStreamingFirstLineTranslationCleanlyAndFallsBackSafely() {
        // Streaming partial header tag does not leak raw bracket prefix into answer body
        val step1 = BilingualTranslation.parseStreamingResponse("[中文", expectTranslationHeader = true, isFinal = false)
        assertTrue(step1.waitingForHeaderLine)
        assertEquals("", step1.answerBody)

        // Streaming partial translation line
        val step2 = BilingualTranslation.parseStreamingResponse("[中文释义] JVM 中的垃圾回收", expectTranslationHeader = true, isFinal = false)
        assertEquals("JVM 中的垃圾回收", step2.questionTranslation)
        assertEquals("", step2.answerBody)

        // Complete response with blank line separator
        val full = "[中文释义] JVM 中的垃圾回收是如何工作的？\n\nI would explain generational GC first.\n- Point 1.\n- Point 2.\n- Point 3."
        val parsed = BilingualTranslation.parseStreamingResponse(full, expectTranslationHeader = true, isFinal = true)
        assertEquals("JVM 中的垃圾回收是如何工作的？", parsed.questionTranslation)
        assertEquals("I would explain generational GC first.\n- Point 1.\n- Point 2.\n- Point 3.", parsed.answerBody)

        // Fullwidth bracket variant also works
        val variant = "【中文释义】请说明缓存穿透的处理方式\n\n我会先布隆过滤器拦截。"
        val parsedVariant = BilingualTranslation.parseStreamingResponse(variant, expectTranslationHeader = true, isFinal = true)
        assertEquals("请说明缓存穿透的处理方式", parsedVariant.questionTranslation)
        assertEquals("我会先布隆过滤器拦截。", parsedVariant.answerBody)

        // Fallback when model ignores first-line rule: preserve full answer untouched!
        val plain = "I would measure latency first.\n- Check p95.\n- Check cache.\n- Check DB."
        val fallback = BilingualTranslation.parseStreamingResponse(plain, expectTranslationHeader = true, isFinal = true)
        assertEquals("", fallback.questionTranslation)
        assertEquals(plain, fallback.answerBody)
    }
}
