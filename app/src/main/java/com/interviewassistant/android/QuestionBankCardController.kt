package com.interviewassistant.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns question-bank card mastery and commits every mutation only after the repository save
 * succeeds. A corrupted store or failed save never replaces the previous in-memory or on-disk data.
 */
internal class QuestionBankCardController(
    private val repository: QuestionBankCardRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutable = MutableStateFlow(QuestionBankCardUiState())
    val state = mutable.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        when (val result = runCatching { repository.load() }.getOrElse {
            QuestionBankCardLoadResult.Corrupted(it.message ?: "load failed")
        }) {
            is QuestionBankCardLoadResult.Loaded -> mutable.value = result.snapshot.toUiState()
            is QuestionBankCardLoadResult.Corrupted -> mutable.value = QuestionBankCardUiState(
                lastError = "question_bank_card_load_failed: ${result.reason}",
                storageCorrupted = true,
            )
        }
    }

    fun setMastery(
        libraryId: String,
        documentId: String,
        questionId: String,
        mastery: StudyMastery,
    ): Boolean {
        val cleanLibraryId = libraryId.trim()
        val cleanDocumentId = documentId.trim()
        val cleanQuestionId = questionId.trim()
        if (cleanLibraryId.isEmpty() || cleanDocumentId.isEmpty() || cleanQuestionId.isEmpty()) {
            setError("question_bank_card_invalid_question_key")
            return false
        }
        if (state.value.storageCorrupted) {
            setError("question_bank_card_storage_corrupted")
            return false
        }
        val key = questionBankCardRecordKey(cleanLibraryId, cleanDocumentId, cleanQuestionId)
        val existing = state.value.records[key]
        if (existing != null && existing.mastery == mastery) return true
        val record = QuestionBankCardMasteryRecord(
            libraryId = cleanLibraryId,
            documentId = cleanDocumentId,
            questionId = cleanQuestionId,
            mastery = mastery,
            updatedAt = clock(),
        )
        val nextRecords = state.value.records + (key to record)
        val saved = runCatching { repository.save(QuestionBankCardSnapshot(records = nextRecords)) }
        if (saved.isFailure) {
            setError("question_bank_card_save_failed: ${saved.exceptionOrNull()?.message ?: "I/O error"}")
            return false
        }
        mutable.value = state.value.copy(records = nextRecords, lastError = null)
        return true
    }

    fun masteryOf(libraryId: String, documentId: String, questionId: String): StudyMastery =
        state.value.masteryOf(libraryId, documentId, questionId)

    fun resetStorage() {
        runCatching { repository.resetStorage() }
        mutable.value = QuestionBankCardUiState()
    }

    private fun setError(message: String) {
        mutable.value = mutable.value.copy(lastError = message)
    }
}
