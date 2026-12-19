package com.interviewassistant.android

import androidx.compose.runtime.Immutable

internal const val MOCK_INTERVIEW_LANG_ZH = "zh-CN"
internal const val MOCK_INTERVIEW_LANG_EN = "en"
internal val MOCK_INTERVIEW_QUESTION_COUNTS: List<Int> = listOf(5, 10, 20)

/**
 * UI-layer stage matching [MockInterviewStage] 1:1 by enum name so the business
 * layer can map directly via `MockInterviewUiStage.valueOf(session.stage.name)`.
 */
internal enum class MockInterviewUiStage {
    SETUP,
    GENERATING,
    ANSWERING,
    EVALUATING,
    REPORT,
}

internal enum class MockInterviewTab {
    PRACTICE,
    HISTORY,
}

internal enum class MockInterviewQuestionCategory(val wireValue: String) {
    BEHAVIORAL("behavioral"),
    TECHNICAL("technical"),
    SITUATIONAL("situational"),
    GENERAL("general");

    companion object {
        fun fromWireValue(value: String?): MockInterviewQuestionCategory = when (value?.trim()?.lowercase()) {
            BEHAVIORAL.wireValue -> BEHAVIORAL
            TECHNICAL.wireValue -> TECHNICAL
            SITUATIONAL.wireValue -> SITUATIONAL
            else -> GENERAL
        }
    }
}

/**
 * Metadata-only selectable material option (resume or project document).
 * Raw document bodies and credentials must never be placed in UI contract DTOs.
 */
@Immutable
internal data class MockInterviewMaterialOption(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val hasSummary: Boolean = false,
)

/**
 * UI-layer settings compatible with [MockInterviewSettings].
 * Interview language (`"zh-CN"` / `"en"`), UI language, and model ID remain independent.
 */
internal enum class MockInterviewVoicePhase {
    IDLE,
    SPEAKING,
    LISTENING,
    TEXT_FALLBACK,
}

@Immutable
internal data class MockInterviewUiSettings(
    val role: String = "",
    val questionCount: Int = 10,
    val language: String = MOCK_INTERVIEW_LANG_ZH,
    val jobDescription: String = "",
    val selectedResumeId: String? = null,
    val selectedProjectIds: List<String> = emptyList(),
    val availableResumes: List<MockInterviewMaterialOption> = emptyList(),
    val availableProjects: List<MockInterviewMaterialOption> = emptyList(),
    val textProviderLabel: String? = null,
    val textProviderReady: Boolean = false,
    val localAsrModelReady: Boolean = false,
    val interviewerRole: MockInterviewInterviewerRole = MockInterviewInterviewerRole.TECHNICAL,
    val difficulty: MockInterviewDifficulty = MockInterviewDifficulty.INTERMEDIATE,
    val pressureMode: MockInterviewPressureMode = MockInterviewPressureMode.NORMAL,
    val fullVoiceMode: Boolean = false,
    val ttsEnabled: Boolean = true,
    val localKnowledgeLibraryCount: Int = 0,
) {
    val normalizedLanguage: String
        get() = if (language == MOCK_INTERVIEW_LANG_EN) MOCK_INTERVIEW_LANG_EN else MOCK_INTERVIEW_LANG_ZH

    val normalizedQuestionCount: Int
        get() = if (questionCount in MOCK_INTERVIEW_QUESTION_COUNTS) questionCount else 10

    val hasAnyMaterialOrRole: Boolean
        get() = role.isNotBlank() ||
            jobDescription.isNotBlank() ||
            !selectedResumeId.isNullOrBlank() ||
            selectedProjectIds.isNotEmpty()
}

@Immutable
internal data class MockInterviewUiQuestion(
    val id: String,
    val text: String,
    val category: MockInterviewQuestionCategory = MockInterviewQuestionCategory.GENERAL,
    val source: String = MOCK_INTERVIEW_SOURCE_AI,
    val parentQuestionId: String? = null,
) {
    val isFollowUp: Boolean
        get() = !parentQuestionId.isNullOrBlank()
}

internal enum class MockInterviewRecordingStatus {
    IDLE,
    STARTING,
    RECORDING,
    STOPPING,
    PERMISSION_DENIED,
    MODEL_MISSING,
    MEETING_CAPTURE_BUSY,
    ERROR,
}

@Immutable
internal data class MockInterviewRecordingState(
    val status: MockInterviewRecordingStatus = MockInterviewRecordingStatus.IDLE,
    val partialTranscript: String = "",
    val committedTranscript: String = "",
    val audioLevel: Float = 0f,
    val durationSeconds: Int = 0,
    val statusMessage: String? = null,
    /** True when the just-recorded original WAV is temporarily available for same-question playback. */
    val recordingAudioAvailable: Boolean = false,
    val isPlayingRecording: Boolean = false,
    val playbackStatusMessage: String? = null,
    /** Question this recording/preview/audio belongs to; prevents attaching results to another question. */
    val questionId: String? = null,
) {
    val isActive: Boolean
        get() = status == MockInterviewRecordingStatus.STARTING ||
            status == MockInterviewRecordingStatus.RECORDING ||
            status == MockInterviewRecordingStatus.STOPPING

    val hasTranscriptPreview: Boolean
        get() = committedTranscript.isNotBlank() || partialTranscript.isNotBlank()

    val combinedTranscriptPreview: String
        get() = listOf(committedTranscript.trim(), partialTranscript.trim())
            .filter(String::isNotBlank)
            .joinToString(" ")
}

internal enum class MockInterviewRetryAction {
    NONE,
    GENERATE_QUESTIONS,
    EVALUATE_ANSWERS,
    START_RECORDING,
    LOAD_HISTORY,
    RESUME_SESSION,
    SAVE_SESSION,
}

@Immutable
internal data class MockInterviewUiError(
    val message: String,
    val detail: String? = null,
    val retryAction: MockInterviewRetryAction = MockInterviewRetryAction.NONE,
    val canOpenSettings: Boolean = false,
    val canDismiss: Boolean = true,
) {
    val isRetryable: Boolean
        get() = retryAction != MockInterviewRetryAction.NONE
}

@Immutable
internal data class MockInterviewUiAnswerReport(
    val questionId: String,
    val score: Int,
    val feedback: String,
    val suggestedAnswer: String,
    val dimensions: MockInterviewScoreDimensions? = null,
    val expressionFeedback: String = "",
)

@Immutable
internal data class MockInterviewUiReport(
    val overallScore: Int,
    val summary: String,
    val strengths: List<String>,
    val improvements: List<String>,
    val answers: List<MockInterviewUiAnswerReport>,
    val isValidated: Boolean = true,
    val dimensions: MockInterviewScoreDimensions? = null,
    val weaknesses: List<MockInterviewWeakness> = emptyList(),
) {
    fun answerFor(questionId: String): MockInterviewUiAnswerReport? =
        answers.firstOrNull { it.questionId == questionId }
}

@Immutable
internal data class MockInterviewHistorySummary(
    val sessionId: String,
    val role: String,
    val language: String,
    val stage: MockInterviewUiStage,
    val questionCount: Int,
    val answeredCount: Int,
    val overallScore: Int? = null,
    val updatedAtMillis: Long,
) {
    val hasReport: Boolean
        get() = stage == MockInterviewUiStage.REPORT && overallScore != null
}

/**
 * Pure immutable UI state rendered by [MockInterviewScreen].
 * Contains no platform handles, network clients, audio recorders, secrets, or raw document bodies.
 */
@Immutable
internal data class MockInterviewUiState(
    val sessionId: String? = null,
    val activeTab: MockInterviewTab = MockInterviewTab.PRACTICE,
    val stage: MockInterviewUiStage = MockInterviewUiStage.SETUP,
    val settings: MockInterviewUiSettings = MockInterviewUiSettings(),
    val questions: List<MockInterviewUiQuestion> = emptyList(),
    val currentQuestionIndex: Int = 0,
    val answerDrafts: Map<String, String> = emptyMap(),
    val confirmedQuestionIds: Set<String> = emptySet(),
    val recording: MockInterviewRecordingState = MockInterviewRecordingState(),
    val report: MockInterviewUiReport? = null,
    val history: List<MockInterviewHistorySummary> = emptyList(),
    val error: MockInterviewUiError? = null,
    val notice: String? = null,
    val isSubmitting: Boolean = false,
    val isPreparingQuestionBank: Boolean = false,
    val isMeetingCaptureActive: Boolean = false,
    val progressStatusText: String? = null,
    val voicePhase: MockInterviewVoicePhase = MockInterviewVoicePhase.IDLE,
    val isOfflineSyntheticPreview: Boolean = false,
    val ttsFailure: MockInterviewTtsFailure? = null,
) {
    val isSpeaking: Boolean
        get() = voicePhase == MockInterviewVoicePhase.SPEAKING

    val isListening: Boolean
        get() = voicePhase == MockInterviewVoicePhase.LISTENING

    val isVoiceFallback: Boolean
        get() = voicePhase == MockInterviewVoicePhase.TEXT_FALLBACK

    val canSpeakQuestion: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING &&
            !isSubmitting &&
            !recording.isActive &&
            !isSpeaking &&
            !recording.isPlayingRecording &&
            currentQuestion != null

    val canInterruptSpeaking: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING &&
            !isSubmitting &&
            isSpeaking

    val safeQuestionIndex: Int
        get() = if (questions.isEmpty()) 0 else currentQuestionIndex.coerceIn(0, questions.lastIndex)

    val currentQuestion: MockInterviewUiQuestion?
        get() = questions.getOrNull(safeQuestionIndex)

    val currentAnswerDraft: String
        get() = currentQuestion?.let { answerDrafts[it.id].orEmpty() }.orEmpty()

    val answeredCount: Int
        get() = questions.count { !answerDrafts[it.id].isNullOrBlank() }

    val unansweredCount: Int
        get() = (questions.size - answeredCount).coerceAtLeast(0)

    val progressFraction: Float
        get() = if (questions.isEmpty()) 0f else (answeredCount.toFloat() / questions.size.toFloat()).coerceIn(0f, 1f)

    val canGenerate: Boolean
        get() = stage == MockInterviewUiStage.SETUP &&
            !isSubmitting &&
            settings.textProviderReady &&
            settings.questionCount in MOCK_INTERVIEW_QUESTION_COUNTS &&
            settings.hasAnyMaterialOrRole

    val canEvaluate: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING &&
            !isSubmitting &&
            !recording.isActive &&
            questions.isNotEmpty() &&
            answeredCount > 0 &&
            settings.textProviderReady

    /**
     * Finishing the session is decoupled from AI evaluation. Recording can be stopped and its
     * tail preserved, zero answers or a missing provider end safely with preserved drafts and no
     * fabricated report.
     */
    val canFinishSession: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING && !isSubmitting

    val canStartRecording: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING &&
            !isSubmitting &&
            !isMeetingCaptureActive &&
            settings.localAsrModelReady &&
            !recording.isActive &&
            !recording.isPlayingRecording

    val canPlayRecording: Boolean
        get() = stage == MockInterviewUiStage.ANSWERING &&
            !isSubmitting &&
            !recording.isActive &&
            !isSpeaking &&
            recording.recordingAudioAvailable &&
            !recording.isPlayingRecording &&
            (recording.questionId == null || recording.questionId == currentQuestion?.id)
}

/**
 * Pure user-intent events emitted by [MockInterviewScreen].
 * Every side effect (AI request, local ASR recording, document import, persistence, navigation)
 * is executed exclusively by the host / ViewModel.
 */
internal sealed interface MockInterviewAction {
    // Navigation & global controls
    data object NavigateBack : MockInterviewAction
    data class SelectTab(val tab: MockInterviewTab) : MockInterviewAction
    data object OpenProviderSettings : MockInterviewAction
    data object OpenTtsSettings : MockInterviewAction
    data object StartNewSession : MockInterviewAction

    // Setup stage
    data class UpdateRole(val role: String) : MockInterviewAction
    data class SelectQuestionCount(val count: Int) : MockInterviewAction
    data class SelectInterviewLanguage(val language: String) : MockInterviewAction
    data class UpdateJobDescription(val jobDescription: String) : MockInterviewAction
    data class SelectResume(val resumeId: String?) : MockInterviewAction
    data class ToggleProject(val projectId: String) : MockInterviewAction
    data object RequestImportResume : MockInterviewAction
    data object RequestImportProject : MockInterviewAction
    data object RequestImportJdFromScreenshots : MockInterviewAction
    data object RequestGenerateQuestions : MockInterviewAction
    data object PrepareQuestionBank : MockInterviewAction
    data object CancelQuestionBankPreparation : MockInterviewAction
    data class SelectInterviewerRole(val role: MockInterviewInterviewerRole) : MockInterviewAction
    data class SelectDifficulty(val difficulty: MockInterviewDifficulty) : MockInterviewAction
    data class TogglePressureMode(val enabled: Boolean) : MockInterviewAction
    data class ToggleFullVoiceMode(val enabled: Boolean) : MockInterviewAction
    data class ToggleTts(val enabled: Boolean) : MockInterviewAction

    // Generating / Evaluating cancellation
    data object CancelActiveRequest : MockInterviewAction

    // Answering & local microphone transcription
    data class SelectQuestion(val index: Int) : MockInterviewAction
    data object PreviousQuestion : MockInterviewAction
    data object NextQuestion : MockInterviewAction
    data class UpdateAnswerDraft(val questionId: String, val draft: String) : MockInterviewAction
    data class ConfirmCurrentAnswer(val questionId: String) : MockInterviewAction
    data class AppendTranscriptToDraft(val questionId: String, val transcript: String) : MockInterviewAction
    data object ClearTranscriptPreview : MockInterviewAction
    data object StartRecording : MockInterviewAction
    data object StopRecording : MockInterviewAction
    data object PlayRecording : MockInterviewAction
    data object StopPlayback : MockInterviewAction
    data object SpeakCurrentQuestion : MockInterviewAction
    data object StopSpeaking : MockInterviewAction
    data object InterruptSpeakingAndListen : MockInterviewAction
    data object RequestEvaluateAnswers : MockInterviewAction
    data object ReturnToSetup : MockInterviewAction

    // Report stage
    data object ReturnToAnswering : MockInterviewAction
    data object RequestReEvaluate : MockInterviewAction
    data class CopySuggestedAnswer(val questionId: String, val text: String) : MockInterviewAction
    data class StartWeaknessTraining(val weaknessId: String) : MockInterviewAction

    // History stage
    data class ResumeHistorySession(val sessionId: String) : MockInterviewAction
    data class DeleteHistorySession(val sessionId: String) : MockInterviewAction

    // Error & notice handling
    data class RetryError(val retryAction: MockInterviewRetryAction) : MockInterviewAction
    data object DismissError : MockInterviewAction
    data object DismissNotice : MockInterviewAction
}
