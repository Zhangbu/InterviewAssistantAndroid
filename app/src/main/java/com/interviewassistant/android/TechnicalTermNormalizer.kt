package com.interviewassistant.android

/** Conservative offline spelling and context fixes for mixed-language spoken technical terms. */
internal fun normalizeTechnicalTerms(
    text: String,
    contextHints: String = "",
    vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
    recentConversationContext: String = "",
): String = AsrContextCorrector.correct(
    rawText = text,
    contextHints = contextHints,
    recentConversationContext = recentConversationContext,
    vocabularyEntries = vocabularyEntries,
).correctedText
