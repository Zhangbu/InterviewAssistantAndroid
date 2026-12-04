package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InterviewPromptTest {
    @Test
    fun usesSelectedLanguageAndFourCompletedTurns() {
        val turns = (1..6).map { InterviewTurn("Question $it", "Answer $it") }
        val system = interviewPrompt("Synthetic résumé", "Synthetic JD", "en-US", turns)
        assertTrue(system.contains("Use English"))
        assertTrue(system.contains("Synthetic résumé"))
        assertTrue(system.contains("Synthetic JD"))
        assertTrue(system.contains("exactly three"))
        assertTrue(system.contains("Question 3"))
        assertTrue(system.contains("Question 6"))
        assertFalse(system.contains("Question 2"))
        assertTrue(interviewPrompt("Résumé", "JD", "zh-CN", turns).contains("Use Simplified Chinese"))
    }

    @Test
    fun parsesSseEventsAcrossLinesAndStopsAtDone() {
        val data = """
            : keep-alive
            data: {"choices":[
            data: {"delta":{"content":"结论"}}]}

            data: {"choices":[{"delta":{"reasoning_content":"hidden","content":null}}]}

            data: {"choices":[{"delta":{"content":"及要点"}}]}

            data: [DONE]

            data: {"choices":[{"delta":{"content":"ignored"}}]}
        """.trimIndent()
        val tokens = mutableListOf<String>()
        readAnswerStream(data.reader().buffered(), tokens::add)
        assertEquals(listOf("结论", "及要点"), tokens)
    }
}
