package com.interviewassistant.android

/**
 * Immutable snapshot of the turn whose translation produced a failure. Translation-only retry
 * uses this snapshot to re-request the missing Chinese reference without touching the main
 * answer request, resume/JD/history payload, or archived turns.
 */
internal data class TranslationRetryTurnContext(
    val turnId: String,
    val questionId: Long?,
    val revision: Int,
    val sessionId: String?,
    val historyWriteToken: HistoryWriteToken?,
    val requestSessionId: String?,
    val requestSessionEpoch: Long,
    val sessionGeneration: Long,
    val question: String,
    val displayQuestion: String,
    val rawQuestion: String,
    val answer: String,
    val answerShort: String,
    val answerLanguage: String,
    val effectiveLanguage: String,
    val preserveTerms: List<String>,
    val requestChineseTranslation: Boolean,
    /** Lock-rendered provenance of the turn whose translation is being retried. */
    val knowledgeProvenance: AnswerPromptProvenance = AnswerPromptProvenance.EMPTY,
) {
    /**
     * Late callbacks are valid only while the exact same question/turn is still the active UI
     * turn and no new generation or primary answer failure has replaced it.
     */
    fun matchesActiveState(state: InterviewState): Boolean =
        turnId.isNotBlank() &&
            !state.generating &&
            state.answerError.isBlank() &&
            state.activeQuestion == question &&
            state.activeQuestionId == questionId &&
            state.activeQuestionRevision == revision &&
            state.answer == answer &&
            state.activeAnswerEffectiveLanguage == effectiveLanguage

    val questionSnapshotMatches: Boolean
        get() = displayQuestion.isNotBlank() && answer.isNotBlank()
}

internal data class TranslationRetryPlan(
    val retryQuestionTranslation: Boolean = false,
    val retryAnswerTranslation: Boolean = false,
) {
    val hasWork: Boolean get() = retryQuestionTranslation || retryAnswerTranslation

    /**
     * Translation retry is intentionally limited to the current turn's failed translation tasks.
     * It NEVER requests a main answer regeneration or re-sends resume/JD/history.
     */
    val requestsMainAnswer: Boolean get() = false
}

internal enum class TranslationRetryBlockReason {
    GENERATING,
    PRIMARY_ANSWER_FAILED,
    NO_FAILED_TRANSLATION,
    TRANSLATION_IN_PROGRESS,
    STALE_TURN,
}

internal data class TranslationRetryDecision(
    val plan: TranslationRetryPlan = TranslationRetryPlan(),
    val blockedReason: TranslationRetryBlockReason? = null,
    val message: String = "",
) {
    val allowed: Boolean get() = blockedReason == null && plan.hasWork
}

internal object TranslationRetryPolicy {
    fun plan(
        state: InterviewState,
        context: TranslationRetryTurnContext?,
        contextStillCurrent: Boolean,
    ): TranslationRetryDecision {
        if (state.generating) {
            return TranslationRetryDecision(
                blockedReason = TranslationRetryBlockReason.GENERATING,
                message = "正在生成回答，翻译重试已禁用，请等待生成完成",
            )
        }
        // A primary answer failure is NOT a translation failure; never hide it behind a
        // translation retry and never regenerate the answer from the translation retry entry.
        if (state.answerError.isNotBlank()) {
            return TranslationRetryDecision(
                blockedReason = TranslationRetryBlockReason.PRIMARY_ANSWER_FAILED,
                message = "回答生成失败，请先重试回答；翻译重试仅适用于已生成的回答内容",
            )
        }
        val questionFailed = state.activeQuestionTranslationStatus == BilingualTranslationStatus.FAILED &&
            state.activeQuestionTranslation.isBlank()
        val answerFailed = state.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
            state.answer.isNotBlank()
        if (!questionFailed && !answerFailed) {
            val questionStreaming = state.activeQuestionTranslationStatus == BilingualTranslationStatus.STREAMING
            val answerStreaming = state.answerTranslationStatus == BilingualTranslationStatus.STREAMING &&
                state.answer.isNotBlank()
            if (questionStreaming || answerStreaming) {
                return TranslationRetryDecision(
                    blockedReason = TranslationRetryBlockReason.TRANSLATION_IN_PROGRESS,
                    message = "翻译重试进行中，请稍候",
                )
            }
            return TranslationRetryDecision(
                blockedReason = TranslationRetryBlockReason.NO_FAILED_TRANSLATION,
                message = "当前没有失败的中文翻译",
            )
        }
        if (context == null || !contextStillCurrent || !context.matchesActiveState(state)) {
            return TranslationRetryDecision(
                blockedReason = TranslationRetryBlockReason.STALE_TURN,
                message = "当前题目或会话已变化，无法重试上一轮翻译",
            )
        }
        return TranslationRetryDecision(
            plan = TranslationRetryPlan(
                retryQuestionTranslation = questionFailed,
                retryAnswerTranslation = answerFailed,
            ),
        )
    }
}

/**
 * P2: A primary answer failure (request error, config error, dispatch failure) is NOT a
 * translation failure. It must never fabricate `BilingualTranslationStatus.FAILED` for Chinese
 * translations, must never copy the primary failure reason into `answerTranslationError`, and
 * must leave English turns ready for an explicit later translation-only retry.
 */
internal fun InterviewState.translationStateAfterPrimaryFailure(
    isBilingualEnglishTurn: Boolean,
    requestChineseTranslation: Boolean,
): InterviewState = copy(
    answerTranslationStatus = if (isBilingualEnglishTurn) {
        BilingualTranslationStatus.IDLE
    } else {
        answerTranslationStatus
    },
    answerTranslationError = answerTranslationError,
    activeQuestionTranslationStatus = when {
        !requestChineseTranslation -> BilingualTranslationStatus.NOT_NEEDED
        activeQuestionTranslation.isNotBlank() -> BilingualTranslationStatus.READY
        else -> BilingualTranslationStatus.IDLE
    },
    activeQuestionTranslationError = "",
    translationRetryMessage = "",
    translationRetryBlocked = false,
)

/** Extracts only the translated question paragraphs from a saved snapshot; never touches answers. */
internal fun TranslationRetryTurnContext.answerParagraphsForRetry(): List<String> =
    BilingualTranslation.extractCompletedParagraphs(answer, isFinal = true)
        .map(String::trim)
        .filter(String::isNotBlank)
        .ifEmpty { listOfNotNull(answer.trim().takeIf(String::isNotBlank)) }
