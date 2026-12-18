package com.interviewassistant.android

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

internal object HistoryLimits {
    const val SCHEMA_VERSION: Int = 1
    const val SESSION_EXPORT_FORMAT: String = "interview_assistant_session_export"
    const val BACKUP_BUNDLE_FORMAT: String = "interview_assistant_history_backup"
    const val MAX_SESSIONS: Int = 500
    const val MAX_TURNS_PER_SESSION: Int = 200
    const val MAX_TIMELINE_ENTRIES_PER_SESSION: Int = 2_000
    const val MAX_BACKUP_BYTES: Int = 16 * 1024 * 1024 // 16 MiB hard cap
    const val MAX_SINGLE_SESSION_BYTES: Int = 4 * 1024 * 1024 // 4 MiB hard cap
    const val MAX_META_LENGTH: Int = 120
    const val MAX_TEXT_FIELD_LENGTH: Int = 16_000
    const val MAX_JD_EXCERPT_LENGTH: Int = 4_000
    const val MAX_TOMBSTONES: Int = 2_000
    val SAFE_ID_REGEX: Regex = Regex("^[A-Za-z0-9_-]{1,80}$")
    private val MOCK_ANSWER_DIGEST_REGEX: Regex = Regex("^[0-9a-f]{64}$")

    fun isSafeId(id: String): Boolean = SAFE_ID_REGEX.matches(id)

    fun isValidMockAnswerDigest(value: String?): Boolean =
        value != null && MOCK_ANSWER_DIGEST_REGEX.matches(value)

    fun computeMockAnswerDigest(answerText: String): String {
        val normalized = sanitizeBody(answerText)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun sanitizeMeta(value: String): String = value
        .replace('\r', ' ')
        .replace('\n', ' ')
        .trim()
        .take(MAX_META_LENGTH)

    fun sanitizeBody(value: String, maxLength: Int = MAX_TEXT_FIELD_LENGTH): String = value
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .trim()
        .take(maxLength)

    private val spokenBackgroundTagRegex = Regex(
        "<spoken_background>[\\s\\S]*?</spoken_background>\\s*",
        setOf(RegexOption.IGNORE_CASE),
    )

    /**
     * Strips any `<spoken_background>...</spoken_background>` prefix attached by [QuestionQueue]
     * so unauthorized ambient transcript snippets NEVER leak into persisted Q&A history (P2-2).
     */
    fun stripSpokenBackgroundFromQuestion(rawPrompt: String): String {
        val normalized = rawPrompt.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return ""
        val afterQuestionMarker = if (normalized.contains("<spoken_background>", ignoreCase = true) &&
            normalized.contains("\nQuestion: ")
        ) {
            normalized.substringAfterLast("\nQuestion: ").trim()
        } else {
            normalized
        }
        return spokenBackgroundTagRegex.replace(afterQuestionMarker, "")
            .removePrefix("Question:")
            .trim()
    }
}

internal enum class InterviewSessionKind(val wireValue: String) {
    LIVE("live"),
    MOCK("mock");

    companion object {
        fun fromWire(value: String?): InterviewSessionKind =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: LIVE
    }
}

internal enum class TranscriptEntrySource(val wireValue: String) {
    LOCAL_ASR("local_asr"),
    DOUBAO_ASR("doubao_asr"),
    DEEPSEEK_ASR("deepseek_asr"),
    QWEN_ASR("qwen_asr"),
    FUN_ASR("fun_asr"),
    TENCENT_ASR("tencent_asr"),
    MANUAL_INPUT("manual_input"),
    MOCK_MIC("mock_mic");

    companion object {
        fun fromWire(value: String?): TranscriptEntrySource =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: LOCAL_ASR

        fun fromSpeechProviderId(providerId: String?): TranscriptEntrySource = when (providerId) {
            LOCAL_ASR_ID -> LOCAL_ASR
            DOUBAO_ASR_ID -> DOUBAO_ASR
            QWEN_ASR_ID -> QWEN_ASR
            FUN_ASR_ID -> FUN_ASR
            TENCENT_ASR_ID -> TENCENT_ASR
            else -> DEEPSEEK_ASR
        }
    }
}

internal enum class CandidateAnswerSource(val wireValue: String) {
    NONE("none"),
    MANUAL_SUPPLEMENT("manual_supplement"),
    MOCK_USER_ANSWER("mock_user_answer"),
    VERIFIED_SELF_TRANSCRIPT("verified_self_transcript");

    companion object {
        fun fromWire(value: String?): CandidateAnswerSource =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: NONE
    }
}

internal enum class AnswerEvidenceStatus(val wireValue: String) {
    RECORDED("recorded"),
    NO_EVIDENCE("no_evidence");

    companion object {
        fun fromWire(value: String?): AnswerEvidenceStatus =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: NO_EVIDENCE
    }
}

internal enum class HistoryRetentionPolicy(val wireValue: String, val days: Int) {
    DAYS_7("7d", 7),
    DAYS_30("30d", 30),
    DAYS_90("90d", 90),
    FOREVER("forever", 0);

    fun cutoffEpochMs(nowEpochMs: Long): Long? =
        if (days <= 0) null else nowEpochMs - days.toLong() * MILLIS_PER_DAY

    companion object {
        const val MILLIS_PER_DAY: Long = 86_400_000L

        fun fromWire(value: String?): HistoryRetentionPolicy =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: FOREVER
    }
}

/**
 * A single interview Q&A turn.
 * Strictly separates [aiSuggestedAnswer] (assistant recommendation) from
 * [candidateActualAnswer] (what the user actually answered or explicitly supplemented).
 */
internal data class HistoryTurnRecord(
    val id: String = "turn-${UUID.randomUUID()}",
    val timestampEpochMs: Long = System.currentTimeMillis(),
    val question: String,
    val rawQuestion: String = "",
    val questionTranslation: String = "",
    val aiSuggestedAnswer: String = "",
    val aiSuggestedAnswerChinese: String = "",
    val answerLanguage: String = "",
    val englishSpokenStyle: String = "",
    val candidateActualAnswer: String = "",
    val candidateAnswerSource: CandidateAnswerSource = CandidateAnswerSource.NONE,
    val candidateAnswerUpdatedAtEpochMs: Long? = null,
    /**
     * Local-knowledge sources that were actually rendered into the prompt for this turn.
     * Empty for turns answered without authorized local knowledge material.
     */
    val localKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
    /**
     * Local-knowledge provenance inherited from an earlier turn through a follow-up/derived
     * question. Kept separate from direct citations so UI attribution stays accurate while
     * revocation can still withhold the derived turn.
     */
    val derivedKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
    val derivedKnowledgeLibraryIds: Set<String> = emptySet(),
    /**
     * False when a record cannot prove complete provenance: modern record missing its completeness
     * marker or any provenance collection (missing/null/corrupt entries), an explicit false marker,
     * or a legacy record that carries provenance fields without a completeness marker. Such turns
     * fail closed even when their decoded source lists happen to be empty.
     */
    val knowledgeProvenanceComplete: Boolean = true,
    /**
     * SHA-256 hex digest of the last synced `MockInterviewSession.answers[q.id]` value (normalized).
     * Allows [InterviewHistoryController.syncMockSession] to distinguish unchanged legacy mock drafts
     * from genuine new mock answers without retaining plaintext of cleared answers.
     */
    val mockAnswerDigest: String? = null,
) {
    val hasCandidateAnswerEvidence: Boolean
        get() = candidateActualAnswer.isNotBlank() && candidateAnswerSource != CandidateAnswerSource.NONE
}

internal fun HistoryTurnRecord.toInterviewTurn(): InterviewTurn = InterviewTurn(
    question = question,
    answer = aiSuggestedAnswer,
    rawQuestion = rawQuestion,
    questionTranslation = questionTranslation,
    answerChinese = aiSuggestedAnswerChinese,
    answerLanguage = answerLanguage,
    englishSpokenStyle = englishSpokenStyle,
    id = id,
    localKnowledgeSources = localKnowledgeSources,
    derivedKnowledgeSources = derivedKnowledgeSources,
    derivedKnowledgeLibraryIds = derivedKnowledgeLibraryIds,
    knowledgeProvenanceComplete = knowledgeProvenanceComplete,
)

/**
 * One finalized transcript utterance stored ONLY when the user explicitly authorized
 * transcript timeline persistence (HIS-03).
 */
internal data class HistoryTranscriptEntry(
    val id: String = "tr-${UUID.randomUUID()}",
    val timestampEpochMs: Long = System.currentTimeMillis(),
    val source: TranscriptEntrySource = TranscriptEntrySource.LOCAL_ASR,
    val speaker: SpeakerIdentity = SpeakerIdentity.UNCERTAIN,
    val rawText: String,
    val correctedText: String = rawText,
)

internal data class QuestionReviewItem(
    val turnId: String,
    val evidenceStatus: AnswerEvidenceStatus,
    val assessment: String,
    val improvementSuggestions: List<String> = emptyList(),
    val followUpRecommendations: List<String> = emptyList(),
)

internal data class SessionAiReview(
    val generatedAtEpochMs: Long,
    val providerLabel: String,
    val overallSummary: String,
    val evidenceNotice: String,
    val strengths: List<String> = emptyList(),
    val gapsAndRisks: List<String> = emptyList(),
    val actionItems: List<String> = emptyList(),
    val questionReviews: List<QuestionReviewItem> = emptyList(),
)

internal data class InterviewHistorySession(
    val id: String = "sess-${UUID.randomUUID()}",
    val kind: InterviewSessionKind = InterviewSessionKind.LIVE,
    val company: String = "",
    val position: String = "",
    val round: String = "",
    val language: String = "zh-CN",
    val startedAtEpochMs: Long = System.currentTimeMillis(),
    val updatedAtEpochMs: Long = startedAtEpochMs,
    /** Set when the live session was explicitly stopped and archived. Optional for legacy records. */
    val endedAtEpochMs: Long? = null,
    val transcriptAuthorized: Boolean = false,
    val resumeName: String = "",
    val jdExcerpt: String = "",
    val sourceMockSessionId: String = "",
    val turns: List<HistoryTurnRecord> = emptyList(),
    val transcriptTimeline: List<HistoryTranscriptEntry> = emptyList(),
    val aiReview: SessionAiReview? = null,
) {
    val recordedCandidateAnswerCount: Int
        get() = turns.count { it.hasCandidateAnswerEvidence }

    val isEnded: Boolean
        get() = endedAtEpochMs != null

    val durationMs: Long?
        get() = endedAtEpochMs?.let { (it - startedAtEpochMs).coerceAtLeast(0L) }

    val hasArchiveableContent: Boolean
        get() = turns.isNotEmpty() || transcriptTimeline.isNotEmpty()

    fun displayTitle(defaultLiveTitle: String, defaultMockTitle: String): String {
        val parts = listOf(company, position, round).map(String::trim).filter(String::isNotBlank)
        if (parts.isNotEmpty()) return parts.joinToString(" · ")
        return if (kind == InterviewSessionKind.MOCK) defaultMockTitle else defaultLiveTitle
    }
}

internal data class HistorySettings(
    val recordingEnabled: Boolean = true,
    val transcriptTimelineAuthorized: Boolean = false,
    val retentionPolicy: HistoryRetentionPolicy = HistoryRetentionPolicy.FOREVER,
    val activeLiveSessionId: String? = null,
    val deletedSessionTombstones: Set<String> = emptySet(),
    val pendingLegacyMockDeletes: Set<String> = emptySet(),
)

internal data class HistorySettingsLoadResult(
    val settings: HistorySettings,
    val corrupted: Boolean = false,
    val errorMessage: String? = null,
)

internal data class HistorySessionsLoadResult(
    val sessions: List<InterviewHistorySession> = emptyList(),
    val failed: Boolean = false,
    val errorMessage: String? = null,
    val failedFileNames: List<String> = emptyList(),
)

internal data class HistoryRetentionUpdateResult(
    val policy: HistoryRetentionPolicy,
    val purgedCount: Int,
    val failedDeleteCount: Int,
    val settingsSaved: Boolean,
    val errorMessage: String? = null,
) {
    val isCompleteSuccess: Boolean
        get() = failedDeleteCount == 0 && settingsSaved
}

/**
 * Result of checking/recovering an interrupted backup restore journal (`restore_in_progress`).
 */
internal data class RestoreRecoveryResult(
    val pending: Boolean,
    val recovered: Boolean,
    val cleanupFailed: Boolean = false,
    val errorMessage: String? = null,
) {
    val isClean: Boolean get() = !pending && recovered && !cleanupFailed
}

/**
 * Thrown by [InterviewHistoryStore.commitMergedSessionsSafely] when all restored sessions AND the
 * durable `committed` marker are on disk (ALL-NEW committed), but removing the recovery journal
 * failed partway. Callers MUST NOT revert tombstones/settings or roll back the committed sessions.
 */
internal class RestoreCommittedCleanupPendingException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Metadata (settings tombstones / pending legacy mock deletes + independent pending cleanup intent)
 * committed atomically alongside session files inside the `restore_in_progress` journal (P1-1).
 */
internal data class RestoreMetadataTransition(
    val previousSettings: HistorySettings,
    val nextSettings: HistorySettings,
    val previousCleanup: PendingHistoryCleanupState,
    val nextCleanup: PendingHistoryCleanupState,
    val writeCleanup: (PendingHistoryCleanupState) -> Boolean,
    val settingsChanged: Boolean,
    val cleanupChanged: Boolean,
)

/**
 * Independent durable cleanup intent stored outside `settings_v1.json` so combined
 * file-delete + settings-save failures can NEVER resurrect deleted or expired records on restart (P1-2).
 */
internal data class PendingHistoryCleanupState(
    val pendingDeleteSessionIds: Set<String> = emptySet(),
    val pendingDeleteExactMockIds: Map<String, String> = emptyMap(),
    val pendingRetentionPolicy: HistoryRetentionPolicy? = null,
    val pendingRetentionAppliedAtEpochMs: Long? = null,
) {
    val isEmpty: Boolean
        get() = pendingDeleteSessionIds.isEmpty() &&
            pendingDeleteExactMockIds.isEmpty() &&
            pendingRetentionPolicy == null
}

internal enum class HistorySearchField {
    METADATA,
    QUESTION,
    AI_SUGGESTION,
    CANDIDATE_ANSWER,
    TRANSCRIPT,
    AI_REVIEW,
}

internal data class HistorySearchMatch(
    val session: InterviewHistorySession,
    val matchCount: Int,
    val matchedFields: Set<HistorySearchField>,
    val snippet: String,
)

internal data class HistoryBackupPreview(
    val sourceAppVersion: String,
    val exportedAtEpochMs: Long,
    val incomingCount: Int,
    val addedCount: Int,
    val mergedCount: Int,
    val unchangedCount: Int,
    val warnings: List<String>,
    val mergedSessions: List<InterviewHistorySession>,
    val restoredSessionIds: Set<String>,
    val baseStateVersion: Long = 0L,
    val skippedExpiredCount: Int = 0,
)

internal data class HistoryRestoreOutcome(
    val addedCount: Int,
    val mergedCount: Int,
    val unchangedCount: Int,
    val totalSessions: Int,
)

/**
 * Snapshot token captured before launching an async operation (live answer, transcript, or AI review)
 * so stale or deleted/disabled sessions can NEVER be revived when callbacks finish late (HIS-10).
 */
internal data class HistoryWriteToken(
    val sessionId: String,
    val recordingGeneration: Long,
    val timelineGeneration: Long = 0L,
)

/**
 * Distinguishes normal live-turn persistence, privacy/lifecycle refusal, restore-recovery blocking,
 * and disk I/O failure so the live interview screen NEVER swallows storage failures AND NEVER
 * misreports privacy refusals as disk errors or mints replacement tokens.
 */
internal enum class LiveTurnRecordStatus {
    SAVED,
    PRIVACY_REJECTED,
    RESTORE_BLOCKED,
    STORAGE_FAILED,
}

internal data class LiveTurnRecordResult(
    val status: LiveTurnRecordStatus,
    val errorMessage: String? = null,
    val sessionId: String? = null,
) {
    val isSaved: Boolean get() = status == LiveTurnRecordStatus.SAVED
}

internal enum class LiveSessionArchiveStatus {
    ARCHIVED,
    ALREADY_ARCHIVED,
    NO_CONTENT,
    STORAGE_FAILED,
    RESTORE_BLOCKED,
    POINTER_CLEANUP_FAILED,
}

internal data class LiveSessionArchiveResult(
    val status: LiveSessionArchiveStatus,
    val sessionId: String? = null,
    val errorMessage: String? = null,
    val session: InterviewHistorySession? = null,
) {
    val isArchived: Boolean
        get() = (status == LiveSessionArchiveStatus.ARCHIVED || status == LiveSessionArchiveStatus.ALREADY_ARCHIVED) &&
            errorMessage == null
}

internal enum class LiveHistorySaveStatus {
    IDLE,
    SAVED,
    PRIVACY_SKIPPED,
    STORAGE_FAILED,
    RESTORE_BLOCKED,
}

internal data class PendingUnsavedLiveTurn(
    val id: String,
    val token: HistoryWriteToken?,
    val turn: HistoryTurnRecord,
    val language: String,
    val resumeName: String,
    val jdExcerpt: String,
    val status: LiveTurnRecordStatus,
    val errorDetail: String = "",
)

internal data class PendingUnsavedTranscriptEntry(
    val id: String,
    val token: HistoryWriteToken?,
    val entry: HistoryTranscriptEntry,
    val language: String,
    val resumeName: String,
    val jdExcerpt: String,
    val status: LiveTurnRecordStatus,
    val errorDetail: String = "",
)

internal data class PendingUnsavedTurnChineseUpdate(
    val turnId: String,
    val token: HistoryWriteToken,
    val chineseAnswer: String,
    val status: LiveTurnRecordStatus,
    val errorDetail: String = "",
)

internal data class PendingUnsavedTurnQuestionTranslationUpdate(
    val turnId: String,
    val token: HistoryWriteToken,
    val questionTranslation: String,
    val status: LiveTurnRecordStatus,
    val errorDetail: String = "",
)
