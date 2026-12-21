package com.interviewassistant.android

/**
 * Saveable interaction state for one flashcard session: the active bank, the current pager
 * position, and which question currently has its reference answer revealed. Kept free of Android
 * dependencies so swipe, tap, and mastery-state behavior can be verified in JVM tests.
 */
internal data class QuestionBankCardSession(
    val bankKey: String = "",
    val questionIndex: Int = 0,
    val revealedQuestionId: String = "",
) {
    fun selectBank(bankKey: String): QuestionBankCardSession =
        copy(bankKey = bankKey, questionIndex = 0, revealedQuestionId = "")

    fun clearBank(): QuestionBankCardSession =
        copy(bankKey = "", questionIndex = 0, revealedQuestionId = "")

    /**
     * Called when the pager shows a new question. Switching pages always collapses the answer so
     * the newly visible card starts question-first. Boundaries are clamped to the available range.
     */
    fun showQuestion(index: Int, questionCount: Int): QuestionBankCardSession {
        if (questionCount <= 0) return copy(questionIndex = 0, revealedQuestionId = "")
        val safeIndex = index.coerceIn(0, questionCount - 1)
        if (safeIndex == questionIndex) return this
        return copy(questionIndex = safeIndex, revealedQuestionId = "")
    }

    /**
     * Tapping the card toggles its answer in place. Cards without a reference answer never enter a
     * revealed state, so the UI can keep a concise no-answer hint instead of a dead tap target.
     */
    fun toggleAnswer(questionId: String, hasAnswer: Boolean): QuestionBankCardSession {
        if (!hasAnswer || questionId.isBlank()) return this
        val nextRevealed = if (revealedQuestionId == questionId) "" else questionId
        return copy(revealedQuestionId = nextRevealed)
    }

    fun isAnswerRevealed(questionId: String): Boolean =
        questionId.isNotBlank() && revealedQuestionId == questionId
}
