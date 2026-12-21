package com.interviewassistant.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.time.ZoneId

/**
 * Owns the local study book and commits every mutation only after the repository save succeeds.
 * A corrupted store or failed save never replaces the previous in-memory or on-disk data.
 */
internal class StudyBookController(
    private val repository: StudyBookRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idFactory: () -> String = ::newStudyQuestionId,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val mutable = MutableStateFlow(StudyBookUiState())
    val state = mutable.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        when (val result = runCatching { repository.load() }.getOrElse {
            StudyBookLoadResult.Corrupted(it.message ?: "load failed")
        }) {
            is StudyBookLoadResult.Loaded -> mutable.value = result.snapshot.toUiState()
            is StudyBookLoadResult.Corrupted -> mutable.value = StudyBookUiState(
                lastError = "study_book_load_failed: ${result.reason}",
                storageCorrupted = true,
            )
        }
    }

    fun addQuestion(request: StudyFavoriteRequest): StudyAddOutcome {
        val snapshot = state.value.toSnapshot()
        val (next, outcome) = StudyBookPolicy.addQuestion(snapshot, request, clock(), idFactory)
        if (outcome is StudyAddOutcome.Rejected) {
            setError("study_book_add_rejected: ${outcome.reason}")
            return outcome
        }
        if (outcome is StudyAddOutcome.AlreadyExists) {
            // Idempotent repeat: report success without rewriting the stored snapshot.
            return outcome
        }
        if (!commit(next)) {
            return StudyAddOutcome.Rejected("storage_failed")
        }
        return outcome
    }

    fun addManual(question: String, answer: String = "", category: StudyCategory? = null): StudyAddOutcome =
        addQuestion(
            StudyFavoriteRequest(
                question = question,
                answer = answer,
                sourceType = StudySourceType.MANUAL,
                sourceId = "",
                sourceTitle = "manual",
                categoryHint = category,
            ),
        )

    fun updateCategory(questionId: String, category: StudyCategory): Boolean {
        val next = StudyBookPolicy.updateCategory(state.value.toSnapshot(), questionId, category, clock())
        return commit(next)
    }

    fun setMastery(questionId: String, mastery: StudyMastery): Boolean {
        val next = StudyBookPolicy.setMastery(state.value.toSnapshot(), questionId, mastery, clock())
        return commit(next)
    }

    fun review(questionId: String, rating: StudyReviewRating): StudyQuestion? {
        val (next, updated) = StudyBookPolicy.review(state.value.toSnapshot(), questionId, rating, clock())
        if (updated == null) return null
        return if (commit(next)) updated else null
    }

    fun correctLatestReview(questionId: String, rating: StudyReviewRating): StudyQuestion? {
        val snapshot = state.value.toSnapshot()
        val (next, updated) = StudyBookPolicy.correctLatestReview(snapshot, questionId, rating, clock())
        if (updated == null) return null
        // Selecting the already-recorded rating is a no-op: do not rewrite storage or append a log.
        if (next == snapshot) return updated
        return if (commit(next)) updated else null
    }

    fun undoLatestReview(questionId: String): StudyQuestion? {
        val (next, updated) = StudyBookPolicy.undoLatestReview(state.value.toSnapshot(), questionId, clock())
        if (updated == null) return null
        return if (commit(next)) updated else null
    }

    fun latestReview(questionId: String): StudyReviewLog? =
        state.value.reviewLogs.lastOrNull { it.questionId == questionId }

    fun deleteQuestion(questionId: String): Boolean {
        val next = StudyBookPolicy.deleteQuestion(state.value.toSnapshot(), questionId)
        return commit(next)
    }

    fun resetStorage() {
        runCatching { repository.resetStorage() }
        mutable.value = StudyBookUiState()
    }

    fun containsSource(type: StudySourceType, sourceId: String): Boolean {
        val key = StudyBookPolicy.sourceKey(type, sourceId)
        return state.value.questions.any { question ->
            question.sources.any { StudyBookPolicy.sourceKey(it.type, it.sourceId) == key }
        }
    }

    fun dueQuestions(now: Long = clock()): List<StudyQuestion> =
        StudyBookPolicy.dueQuestions(state.value.toSnapshot(), now)

    fun recommendations(now: Long = clock(), limit: Int = 5): List<StudyRecommendation> =
        StudyBookPolicy.dailyRecommendations(state.value.toSnapshot(), now, limit)

    fun stats(now: Long = clock()): StudyStats {
        // Resolve the current system zone once per call so a runtime time-zone change is
        // reflected immediately, then use the next local midnight as the exclusive upper
        // bound so DST transition days (23h spring-forward, 25h fall-back) count exactly
        // the logs belonging to this local day.
        val zone = zoneProvider()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val dayStart = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val dayEnd = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return StudyBookPolicy.stats(
            snapshot = state.value.toSnapshot(),
            now = now,
            dayStart = dayStart,
            dayEnd = dayEnd,
        )
    }

    private fun commit(next: StudyBookSnapshot): Boolean {
        if (state.value.storageCorrupted) {
            setError("study_book_storage_corrupted")
            return false
        }
        val saved = runCatching { repository.save(next) }
        if (saved.isFailure) {
            setError("study_book_save_failed: ${saved.exceptionOrNull()?.message ?: "I/O error"}")
            return false
        }
        mutable.value = next.toUiState()
        return true
    }

    private fun setError(message: String) {
        mutable.value = mutable.value.copy(lastError = message)
    }
}
