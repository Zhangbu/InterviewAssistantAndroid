package com.interviewassistant.android

/**
 * ASR-08: English-question detector and zero-extra-cost single-request streaming parser
 * for first-line Simplified Chinese meaning ([中文释义] ...).
 */
internal data class BilingualAnswerSplit(
    val questionTranslation: String,
    val answerBody: String,
    val waitingForHeaderLine: Boolean = false,
)

internal object BilingualTranslation {
    const val HEADER_TAG: String = "[中文释义]"

    private val latinWordRegex = Regex("[A-Za-z]{2,}")
    private val hanRegex = Regex("\\p{IsHan}")
    private val shortEnglishInterrogative = Regex(
        "^(?:why|how|what|when|where|which|who|elaborate|continue|explain|clarify|example)[?.!]*$",
        RegexOption.IGNORE_CASE,
    )
    private val headerLineRegex = Regex(
        "^(?:\\[中文释义]|【中文释义】|中文释义\\s*[:：]|\\[chinese\\s+meaning])\\s*[:：-]?\\s*(.*)$",
        RegexOption.IGNORE_CASE,
    )
    private val possibleHeaderPrefixes = listOf(
        "[中文释义]",
        "【中文释义】",
        "中文释义：",
        "中文释义:",
        "[chinese meaning]",
    )

    /**
     * Returns true when the interviewer's question is predominantly English and benefits from
     * a synced Simplified Chinese meaning while preserving the original English question verbatim.
     */
    fun isEnglishQuestion(question: String): Boolean {
        val clean = question.substringAfterLast("\nQuestion: ").trim()
        if (clean.isEmpty()) return false
        val hanCount = hanRegex.findAll(clean).count()
        val latinLetters = clean.count { it in 'A'..'Z' || it in 'a'..'z' }
        val totalLetters = hanCount + latinLetters
        if (totalLetters == 0) return false
        if (hanCount > 2) return false
        val latinRatio = latinLetters.toDouble() / totalLetters.toDouble()
        if (latinRatio < 0.75) return false

        val words = latinWordRegex.findAll(clean).count()
        if (words >= 2 && latinLetters >= 6) return true
        return shortEnglishInterrogative.matches(clean)
    }

    /**
     * Parses a streaming or finalized LLM response that was instructed to place `[中文释义] ...`
     * on the first line before the actual interview answer.
     *
     * Guarantees:
     * - Never drops or hides answer text if the model ignores the first-line header format.
     * - Avoids flickering partial `[中文...` prefixes into the answer body while line 1 is streaming.
     */
    fun parseStreamingResponse(
        rawOutput: String,
        expectTranslationHeader: Boolean,
        isFinal: Boolean = false,
    ): BilingualAnswerSplit {
        if (!expectTranslationHeader || rawOutput.isEmpty()) {
            return BilingualAnswerSplit(questionTranslation = "", answerBody = rawOutput)
        }
        val trimmedStart = rawOutput.trimStart('\r', '\n', ' ', '\t')
        if (trimmedStart.isEmpty()) {
            return BilingualAnswerSplit(questionTranslation = "", answerBody = "", waitingForHeaderLine = !isFinal)
        }

        val newlineIndex = trimmedStart.indexOf('\n')
        val firstLine = if (newlineIndex >= 0) trimmedStart.substring(0, newlineIndex).trim() else trimmedStart.trim()

        val matched = headerLineRegex.matchEntire(firstLine)
        if (matched != null) {
            val translation = matched.groupValues[1].trim()
            val body = if (newlineIndex >= 0) {
                trimmedStart.substring(newlineIndex + 1).trimStart('\r', '\n')
            } else {
                ""
            }
            return BilingualAnswerSplit(
                questionTranslation = translation,
                answerBody = body,
                waitingForHeaderLine = newlineIndex < 0 && !isFinal,
            )
        }

        // Still receiving the very first line and it could still complete into a header tag
        if (newlineIndex < 0 && !isFinal) {
            val lower = firstLine.lowercase()
            val mightBeHeader = possibleHeaderPrefixes.any { prefix ->
                prefix.startsWith(lower) || lower.startsWith(prefix)
            }
            if (mightBeHeader) {
                return BilingualAnswerSplit(questionTranslation = "", answerBody = "", waitingForHeaderLine = true)
            }
        }

        // Fallback: model returned a normal answer without the header tag -> show everything intact.
        return BilingualAnswerSplit(questionTranslation = "", answerBody = rawOutput)
    }
}
