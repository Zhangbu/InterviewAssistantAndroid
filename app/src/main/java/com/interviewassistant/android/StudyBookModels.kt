package com.interviewassistant.android

import java.util.UUID

internal enum class StudySourceType(val wire: String) {
    LIVE("live"),
    MOCK("mock"),
    SCREENSHOT_QA("screenshot_qa"),
    HISTORY("history"),
    MANUAL("manual");

    companion object {
        fun fromWire(value: String?): StudySourceType =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: MANUAL
    }
}

internal enum class StudyMastery(val wire: String) {
    NEW("new"),
    LEARNING("learning"),
    MASTERED("mastered");

    companion object {
        fun fromWire(value: String?): StudyMastery =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: NEW
    }
}

internal enum class StudyCategory(val wire: String) {
    JAVA("java"),
    KOTLIN("kotlin"),
    ANDROID("android"),
    JVM("jvm"),
    CONCURRENCY("concurrency"),
    REDIS("redis"),
    DATABASE("database"),
    NETWORK("network"),
    DISTRIBUTED("distributed"),
    SYSTEM_DESIGN("system_design"),
    ALGORITHM("algorithm"),
    FRONTEND("frontend"),
    DEVOPS("devops"),
    PROJECT("project"),
    OTHER("other");

    companion object {
        fun fromWire(value: String?): StudyCategory =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: OTHER
    }
}

/** Retained only to read and round-trip legacy review logs; the current UI records mastery only. */
internal enum class StudyReviewRating(val wire: String) {
    AGAIN("again"),
    HARD("hard"),
    GOOD("good"),
    EASY("easy");

    companion object {
        fun fromWire(value: String?): StudyReviewRating =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: GOOD
    }
}

internal data class StudyQuestionSource(
    val type: StudySourceType = StudySourceType.MANUAL,
    val sourceId: String = "",
    val title: String = "",
    val questionSnapshot: String = "",
    val answerSnapshot: String = "",
    val capturedAt: Long = 0L,
)

internal data class StudyQuestion(
    val id: String,
    val question: String,
    val answer: String = "",
    val category: StudyCategory = StudyCategory.OTHER,
    val categoryManual: Boolean = false,
    val mastery: StudyMastery = StudyMastery.NEW,
    val sources: List<StudyQuestionSource> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    // Legacy scheduling fields are kept only for reading and preserving older data; the current
    // mastery-only flow does not read, display or rewrite them.
    val lastReviewedAt: Long? = null,
    val nextReviewAt: Long = 0L,
    val reviewCount: Int = 0,
    val consecutiveGood: Int = 0,
)

internal data class StudyReviewLog(
    val id: String,
    val questionId: String,
    val reviewedAt: Long,
    val rating: StudyReviewRating,
    val nextReviewAt: Long,
    val masteryBefore: StudyMastery,
    val masteryAfter: StudyMastery,
    // Optional snapshot of the question state before this review so the latest review can be
    // corrected or undone exactly. Legacy logs omit these fields and use a deterministic fallback.
    val consecutiveGoodBefore: Int? = null,
    val nextReviewAtBefore: Long? = null,
    val lastReviewedAtBefore: Long? = null,
    val reviewCountBefore: Int? = null,
)

internal data class StudyBookSnapshot(
    val questions: List<StudyQuestion> = emptyList(),
    val reviewLogs: List<StudyReviewLog> = emptyList(),
)

internal data class StudyBookUiState(
    val questions: List<StudyQuestion> = emptyList(),
    val reviewLogs: List<StudyReviewLog> = emptyList(),
    val lastError: String? = null,
    val storageCorrupted: Boolean = false,
)

internal data class StudyFavoriteRequest(
    val question: String,
    val answer: String = "",
    val sourceType: StudySourceType = StudySourceType.MANUAL,
    val sourceId: String = "",
    val sourceTitle: String = "",
    val sourceQuestionSnapshot: String = question,
    val sourceAnswerSnapshot: String = answer,
    val categoryHint: StudyCategory? = null,
)

internal sealed interface StudyAddOutcome {
    data class Added(val questionId: String) : StudyAddOutcome
    data class AlreadyExists(val questionId: String) : StudyAddOutcome
    data class MergedDuplicate(val questionId: String, val similarity: Float) : StudyAddOutcome
    data class Rejected(val reason: String) : StudyAddOutcome
}

internal enum class StudyRecommendationReason {
    LEARNING,
    NEW,
}

internal data class StudyRecommendation(
    val question: StudyQuestion,
    val reason: StudyRecommendationReason,
)

internal data class StudyStats(
    val total: Int = 0,
    val newCount: Int = 0,
    val learningCount: Int = 0,
    val masteredCount: Int = 0,
    val categoryCounts: Map<StudyCategory, Int> = emptyMap(),
)

internal sealed interface StudyMockStartOutcome {
    data class Started(val questionCount: Int) : StudyMockStartOutcome
    data object EmptySelection : StudyMockStartOutcome
    data object NoMatchingQuestions : StudyMockStartOutcome
}

internal sealed interface StudyBookLoadResult {
    data class Loaded(val snapshot: StudyBookSnapshot) : StudyBookLoadResult
    data class Corrupted(val reason: String) : StudyBookLoadResult
}

internal interface StudyBookRepository {
    fun load(): StudyBookLoadResult
    fun save(snapshot: StudyBookSnapshot)
    fun resetStorage()
}

internal fun StudyBookSnapshot.toUiState(
    lastError: String? = null,
    storageCorrupted: Boolean = false,
): StudyBookUiState = StudyBookUiState(
    questions = questions,
    reviewLogs = reviewLogs,
    lastError = lastError,
    storageCorrupted = storageCorrupted,
)

internal fun StudyBookUiState.toSnapshot(): StudyBookSnapshot = StudyBookSnapshot(
    questions = questions,
    reviewLogs = reviewLogs,
)

internal fun StudyQuestion.sourceLabels(): List<String> = sources.map { source ->
    source.title.ifBlank { source.type.wire }.ifBlank { "source" }
}.distinct()

internal fun newStudyQuestionId(): String = "study-${UUID.randomUUID()}"
