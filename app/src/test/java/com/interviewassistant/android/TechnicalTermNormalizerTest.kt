package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Test

class TechnicalTermNormalizerTest {
    @Test fun correctsKnownMixedLanguageTechnicalTermsWithoutChangingSourceMeaning() {
        assertEquals(
            "请说明 MySQL、Redis、Spring Boot 和 JWT 的使用。",
            normalizeTechnicalTerms(
                "请说明 my sequel、redis、springboot 和 jwt 的使用。",
                "MySQL Redis Spring Boot JWT",
            ),
        )
    }

    @Test fun preservesUnknownAmbiguousAndEmbeddedLatinWords() {
        val source = "spring 需要浇水。redistribution 不等于 Redis。my sequel?unknown"
        assertEquals(source, normalizeTechnicalTerms(source, "Spring Boot MySQL Redis"))
        assertEquals("聊聊 my sequel", normalizeTechnicalTerms("聊聊 my sequel"))
    }

    @Test fun normalizedTranscriptFlowsThroughClassificationAndQuestionSubmission() {
        val queue = QuestionQueue()
        queue.collectCorrected(listOf("你如何排查 my sequel 和 redis 的问题？"), 1, "MySQL Redis")

        assertEquals("你如何排查 MySQL 和 Redis 的问题？", queue.next())
    }
}
