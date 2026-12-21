package com.interviewassistant.android

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import java.io.File

private const val MOCK_INTERVIEW_FOLLOW_UP_PROGRESS_NOTICE = "正在根据你的回答生成追问…"

internal fun interface MockInterviewEvaluationClient {
    fun evaluate(
        credentials: Credentials,
        settings: MockInterviewSettings,
        questions: List<MockInterviewQuestion>,
        answers: Map<String, String>,
        context: MockInterviewContext,
        onResult: (Result<MockInterviewReport>) -> Unit,
    ): Call
}

internal class MockInterviewViewModel(
    application: Application,
    storeOverride: MockInterviewSessionRepository? = null,
    private val postMainOverride: ((() -> Unit) -> Unit)? = null,
) : AndroidViewModel(application) {
    /**
     * JVM entry point required by AndroidX [androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory].
     * The injectable primary constructor above has default arguments, so Kotlin does not emit a
     * public `(Application)` overload for AndroidX reflection.
     */
    constructor(application: Application) : this(application, null, null)

    private val store: MockInterviewSessionRepository = storeOverride ?: MockInterviewSessionStore(application)
    internal var historyControllerOverride: InterviewHistoryController? = null
    internal var persistLegacyMockSession: (MockInterviewSession) -> Unit = store::save
    internal var followUpClient: MockInterviewFollowUpClient = MockInterviewAiFollowUpClient
    internal var credentialsOverride: Credentials? = null
    internal var interviewConfigOverride: InterviewState? = null
    private fun historyController(): InterviewHistoryController? =
        historyControllerOverride ?: (getApplication<Application>() as? InterviewApplication)?.historyController
    private fun localKnowledgeController(): LocalKnowledgeController? =
        (getApplication<Application>() as? InterviewApplication)?.localKnowledgeController
    private val saved = runCatching { loadVisibleMockSessions() }.getOrDefault(emptyList())
    private var session = saved.firstOrNull() ?: MockInterviewSession()
    private val mutable = MutableStateFlow(MockInterviewUiState())
    val state = mutable.asStateFlow()
    private val main = if (postMainOverride == null) Handler(Looper.getMainLooper()) else null
    private val postMain: (() -> Unit) -> Unit = postMainOverride ?: { block -> main!!.post(block) }
    private val followUpRequests = MockInterviewFollowUpCoordinator(post = postMain)
    private var request: Call? = null
    private var ragJob: Job? = null
    private var preparationJob: Job? = null
    private var preparationBindingKey: String? = null
    private var preparationGeneration = 0L
    private val preparedRagCache = MockInterviewPreparedRagCache()
    private var lastRagBindingKey: String? = null
    private val requestGate = MockInterviewRequestGate()
    private var microphone: MockInterviewRecordingSession? = null
    private var microphoneGeneration = 0L
    private var recordingQuestionId: String? = null
    private var recordingAudioFile: File? = null
    private var recordingAudioQuestionId: String? = null
    private var playback: MockInterviewPlayback? = null
    private var playbackToken = 0L
    private var ttsFailure: MockInterviewTtsFailure? = null
    private var resumes: List<ResumeDocument> = emptyList()
    private var projects: List<ProjectDocument> = emptyList()
    private var providerLabel: String? = null
    private var providerReady = false
    private var localAsrReady = false
    private var meetingActive = false
    private var initializeMaterialDefaults = saved.isEmpty()
    private var generationSourceSession: MockInterviewSession? = null
    private var pendingSaveRetryToken: HistoryWriteToken? = null
    private var pendingSaveRequiresToken: Boolean = false
    private var speaker: MockInterviewSpeaker? = null
    private var speakingToken = 0L
    private var latestInterview: InterviewViewModel? = null
    private var voicePhase: MockInterviewVoicePhase = MockInterviewVoicePhase.IDLE
    internal var speakerFactory: (() -> MockInterviewSpeaker)? = null
    /** Replaces only the microphone start side effect for JVM tests of TTS/recording hand-off. */
    internal var recordingStartOverride: ((() -> Boolean) -> Unit)? = null
    /** Replaces only the recording session construction/start boundary for ViewModel wiring tests. */
    internal var recordingSessionFactoryOverride: ((
        onTranscript: (TranscriptState) -> Unit,
        onAudioLevel: (Float, Int) -> Unit,
    ) -> MockInterviewRecordingSession)? = null
    internal var playbackFactory: (() -> MockInterviewPlayback)? = null
    internal var evaluationClient: MockInterviewEvaluationClient = MockInterviewEvaluationClient {
            credentials, settings, questions, answers, context, onResult ->
        MockInterviewAi.evaluate(credentials, settings, questions, answers, context, onResult)
    }

    private sealed class SaveSessionOutcome {
        data object Saved : SaveSessionOutcome()
        data object PolicyRejected : SaveSessionOutcome()
        data class StorageFailed(val uiError: MockInterviewUiError) : SaveSessionOutcome()

        val storageError: MockInterviewUiError?
            get() = (this as? StorageFailed)?.uiError
    }

    init {
        publish(history = saved)
        historyController()?.let { hc ->
            viewModelScope.launch {
                hc.state.collect { historyState ->
                    syncWithHistoryState(historyState)
                }
            }
        }
    }

    internal fun syncWithHistoryState(historyState: InterviewHistoryUiState) {
        val currentMockHistoryId = InterviewHistoryController.mockSessionHistoryId(session.id)
        if (currentMockHistoryId in historyState.deletedSessionTombstones) {
            cancelRequest(persist = false)
            stopSpeakingInternal()
            stopRecordingInternal(autoAdvance = false)
            cleanupVoiceArtifacts()
            session = MockInterviewSession(settings = session.settings)
            publish(recording = MockInterviewRecordingState())
        }
        val visible = runCatching { loadVisibleMockSessions(historyState.deletedSessionTombstones) }.getOrDefault(emptyList())
        if (visible.map { it.id to it.updatedAt } != state.value.history.map { it.sessionId to it.updatedAtMillis } ||
            currentMockHistoryId in historyState.deletedSessionTombstones
        ) {
            publish(history = visible)
        }
    }

    private fun loadVisibleMockSessions(
        tombstones: Set<String> = historyController()?.state?.value?.deletedSessionTombstones.orEmpty(),
    ): List<MockInterviewSession> = store.load().filterNot { item ->
        InterviewHistoryController.mockSessionHistoryId(item.id) in tombstones
    }

    fun refresh(materialState: InterviewState, projectState: ProjectLibraryState, captureActive: Boolean,
                modelReady: Boolean, textCredentials: Credentials) {
        if (captureActive && microphone != null) stopRecordingInternal(autoAdvance = false)
        resumes = materialState.resumes
        projects = projectState.documents
        if (initializeMaterialDefaults) {
            initializeMaterialDefaults = false
            session = session.copy(settings = session.settings.copy(
                resumeId = materialState.selectedResumeId?.takeIf { id -> resumes.any { it.id == id } }
                    ?: resumes.lastOrNull()?.id,
                projectIds = projects.takeLast(3).map { it.id },
            ))
            save()
        }
        meetingActive = captureActive
        if (captureActive && (microphone != null || state.value.isSpeaking || state.value.recording.isPlayingRecording)) {
            stopSpeakingInternal()
            stopRecordingInternal(autoAdvance = false)
            stopPlaybackInternal(publishState = false)
            if (session.settings.fullVoiceMode) voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
            publish(notice = if (session.settings.fullVoiceMode) "正在采集会议音频，已回退文字模式。" else state.value.notice)
        }
        val refreshedBindingKey = ragBindingKey(session.id, session.settings, materialState, textCredentials)
        if (lastRagBindingKey != null && lastRagBindingKey != refreshedBindingKey) {
            cancelQuestionBankPreparation()
            preparedRagCache.clear()
            if (session.ragReference != null) {
                session = session.copy(ragReference = null)
                save()
            }
        }
        lastRagBindingKey = refreshedBindingKey
        if (preparationJob != null && preparationBindingKey != refreshedBindingKey) {
            cancelQuestionBankPreparation()
        }
        localAsrReady = modelReady
        val provider = selectedTextProvider(textCredentials)
        providerReady = provider != null
        providerLabel = provider?.let { "${it.name} · ${it.model}" }
        publish()
    }

    fun dispatch(action: MockInterviewAction, interview: InterviewViewModel?, onExternal: (MockInterviewAction) -> Unit = {}) {
        latestInterview = interview
        when (action) {
            MockInterviewAction.NavigateBack -> {
                followUpCancelled()
                stopSpeakingInternal(); stopRecordingInternal(autoAdvance = false); cleanupVoiceArtifacts()
                publish(recording = MockInterviewRecordingState())
                onExternal(action)
            }
            MockInterviewAction.OpenProviderSettings, MockInterviewAction.OpenTtsSettings -> onExternal(action)
            MockInterviewAction.RequestImportResume, MockInterviewAction.RequestImportProject,
            MockInterviewAction.RequestImportJdFromScreenshots -> onExternal(action)
            MockInterviewAction.StartNewSession -> {
                cancelRequest(); stopSpeakingInternal(); stopRecordingInternal(autoAdvance = false)
                cleanupVoiceArtifacts()
                followUpCancelled()
                session = MockInterviewSession(settings = session.settings)
                voicePhase = MockInterviewVoicePhase.IDLE
                save(); publish(tab = MockInterviewTab.PRACTICE, recording = MockInterviewRecordingState())
            }
            is MockInterviewAction.SelectTab -> {
                if (action.tab != state.value.activeTab) {
                    stopSpeakingInternal()
                    stopPlaybackInternal(publishState = false)
                }
                publish(tab = action.tab)
            }
            is MockInterviewAction.UpdateRole -> updateSettings(session.settings.copy(role = action.role))
            is MockInterviewAction.SelectQuestionCount -> runCatching { updateSettings(session.settings.copy(questionCount = action.count)) }
                .onFailure { publish(error = MockInterviewUiError(it.message ?: "Invalid question count")) }
            is MockInterviewAction.SelectInterviewLanguage -> updateSettings(session.settings.copy(language = action.language))
            is MockInterviewAction.UpdateJobDescription -> updateSettings(session.settings.copy(jobDescription = action.jobDescription))
            is MockInterviewAction.SelectResume -> updateSettings(session.settings.copy(resumeId = action.resumeId))
            is MockInterviewAction.ToggleProject -> updateSettings(session.settings.copy(projectIds =
                if (action.projectId in session.settings.projectIds) session.settings.projectIds - action.projectId
                else session.settings.projectIds + action.projectId))
            is MockInterviewAction.SelectInterviewerRole -> updateSettings(session.settings.copy(interviewerRole = action.role))
            is MockInterviewAction.SelectDifficulty -> updateSettings(session.settings.copy(difficulty = action.difficulty))
            is MockInterviewAction.TogglePressureMode -> updateSettings(session.settings.copy(
                pressureMode = if (action.enabled) MockInterviewPressureMode.PRESSURE else MockInterviewPressureMode.NORMAL,
            ))
            is MockInterviewAction.ToggleFullVoiceMode -> updateSettings(session.settings.copy(fullVoiceMode = action.enabled))
            is MockInterviewAction.ToggleTts -> {
                if (!action.enabled) {
                    stopSpeakingInternal()
                    ttsFailure = null
                }
                updateSettings(session.settings.copy(ttsEnabled = action.enabled))
            }
            MockInterviewAction.RequestGenerateQuestions, MockInterviewAction.RetryError(MockInterviewRetryAction.GENERATE_QUESTIONS) -> generate(interview)
            MockInterviewAction.PrepareQuestionBank -> prepareQuestionBank(interview)
            MockInterviewAction.CancelQuestionBankPreparation -> cancelQuestionBankPreparation(showNotice = true)
            MockInterviewAction.RequestEvaluateAnswers, MockInterviewAction.RequestReEvaluate,
            MockInterviewAction.RetryError(MockInterviewRetryAction.EVALUATE_ANSWERS) -> evaluate(interview)
            MockInterviewAction.CancelActiveRequest -> cancelRequest()
            is MockInterviewAction.SelectQuestion -> {
                stopSpeakingInternal()
                finishRecordingForQuestionTransition()
                publish(questionIndex = action.index, recording = MockInterviewRecordingState())
                beginVoiceForCurrentQuestion()
            }
            MockInterviewAction.PreviousQuestion -> {
                stopSpeakingInternal()
                finishRecordingForQuestionTransition()
                publish(questionIndex = state.value.currentQuestionIndex - 1, recording = MockInterviewRecordingState())
                beginVoiceForCurrentQuestion()
            }
            MockInterviewAction.NextQuestion -> {
                stopSpeakingInternal()
                finishRecordingForQuestionTransition()
                publish(questionIndex = state.value.currentQuestionIndex + 1, recording = MockInterviewRecordingState())
                beginVoiceForCurrentQuestion()
            }
            is MockInterviewAction.UpdateAnswerDraft -> {
                val changed = session.answers[action.questionId].orEmpty() != action.draft
                val clearNotice = changed && invalidatePendingFollowUpForAnswer(action.questionId)
                session = session.withAnswerDraft(action.questionId, action.draft)
                save()
                publish(notice = if (clearNotice) null else state.value.notice)
            }
            is MockInterviewAction.ConfirmCurrentAnswer -> {
                if (microphone != null || state.value.recording.isActive) {
                    stopRecordingInternal(autoAdvance = false, preserveTranscript = true)
                    preserveStoppedRecordingIntoDraft()
                }
                confirmAnswer(
                    action.questionId,
                    autoAdvance = session.settings.fullVoiceMode,
                    interview = interview,
                )
            }
            is MockInterviewAction.AppendTranscriptToDraft -> {
                val boundQuestionId = state.value.recording.questionId
                if (!boundQuestionId.isNullOrBlank() && action.questionId != boundQuestionId) {
                    publish(notice = "当前录音转写只属于原题，请回到对应题目或重新录音。")
                } else {
                    val current = session.answers[action.questionId].orEmpty().trimEnd()
                    val incoming = action.transcript.trim()
                    val draft = listOf(current, incoming).filter(String::isNotBlank).joinToString("\n")
                    val changed = session.answers[action.questionId].orEmpty() != draft
                    val clearNotice = changed && invalidatePendingFollowUpForAnswer(action.questionId)
                    session = session.withAnswerDraft(action.questionId, draft)
                    save()
                    publish(
                        recording = state.value.recording.copy(
                            committedTranscript = "",
                            partialTranscript = "",
                            statusMessage = null,
                        ),
                        notice = if (clearNotice) null else state.value.notice,
                    )
                }
            }
            MockInterviewAction.ClearTranscriptPreview -> publish(
                recording = state.value.recording.copy(
                    committedTranscript = "",
                    partialTranscript = "",
                    statusMessage = null,
                ),
            )
            MockInterviewAction.StartRecording -> onExternal(action)
            MockInterviewAction.StopRecording -> stopRecordingInternal(autoAdvance = true)
            MockInterviewAction.PlayRecording -> playRecordedAnswer()
            MockInterviewAction.StopPlayback -> stopPlaybackInternal()
            MockInterviewAction.SpeakCurrentQuestion -> {
                stopSpeakingInternal()
                stopPlaybackInternal(publishState = false)
                if (session.stage == MockInterviewStage.ANSWERING) speakCurrentQuestion(force = true)
            }
            MockInterviewAction.StopSpeaking -> {
                stopSpeakingInternal()
                ttsFailure = null
                if (voicePhase == MockInterviewVoicePhase.TEXT_FALLBACK) voicePhase = MockInterviewVoicePhase.IDLE
                publish()
            }
            MockInterviewAction.InterruptSpeakingAndListen -> {
                stopSpeakingInternal()
                stopPlaybackInternal(publishState = false)
                if (session.stage == MockInterviewStage.ANSWERING) startRecordingInternal { meetingActive }
            }
            MockInterviewAction.ReturnToSetup -> {
                cancelRequest(); stopSpeakingInternal(); stopRecordingInternal(autoAdvance = false)
                cleanupVoiceArtifacts()
                followUpCancelled()
                voicePhase = MockInterviewVoicePhase.IDLE
                session = session.copy(stage = MockInterviewStage.SETUP); save(); publish(recording = MockInterviewRecordingState())
            }
            MockInterviewAction.ReturnToAnswering -> {
                stopPlaybackInternal(publishState = false)
                session = session.copy(stage = MockInterviewStage.ANSWERING); save()
                publish(recording = MockInterviewRecordingState())
                beginVoiceForCurrentQuestion()
            }
            is MockInterviewAction.ResumeHistorySession -> {
                savedSession(action.sessionId)?.let {
                    cancelRequest()
                    stopSpeakingInternal(); stopRecordingInternal(autoAdvance = false)
                    cleanupVoiceArtifacts()
                    followUpCancelled()
                    voicePhase = MockInterviewVoicePhase.IDLE
                    session = it
                    publish(tab = MockInterviewTab.PRACTICE, recording = MockInterviewRecordingState(), notice = null, error = null)
                }
            }
            is MockInterviewAction.DeleteHistorySession -> deleteSession(action.sessionId)
            is MockInterviewAction.RetryError -> when (action.retryAction) {
                MockInterviewRetryAction.GENERATE_QUESTIONS -> generate(interview)
                MockInterviewRetryAction.EVALUATE_ANSWERS -> evaluate(interview)
                MockInterviewRetryAction.START_RECORDING, MockInterviewRetryAction.LOAD_HISTORY,
                MockInterviewRetryAction.RESUME_SESSION -> onExternal(action)
                MockInterviewRetryAction.SAVE_SESSION -> {
                    when (val outcome = saveSessionDetailed(session, pendingSaveRetryToken, requireWriteToken = pendingSaveRequiresToken)) {
                        SaveSessionOutcome.Saved -> publish(error = null)
                        SaveSessionOutcome.PolicyRejected -> {
                            pendingSaveRetryToken = null
                            pendingSaveRequiresToken = false
                            publish(error = null)
                        }
                        is SaveSessionOutcome.StorageFailed -> publish(error = outcome.uiError)
                    }
                }
                MockInterviewRetryAction.NONE -> Unit
            }
            MockInterviewAction.DismissError -> publish(error = null)
            MockInterviewAction.DismissNotice -> publish(notice = null)
            is MockInterviewAction.CopySuggestedAnswer -> onExternal(action)
            is MockInterviewAction.StartWeaknessTraining -> startWeaknessTraining(action.weaknessId, interview)
        }
    }

    private fun startWeaknessTraining(weaknessId: String, interview: InterviewViewModel?) {
        val weakness = session.report?.weaknesses?.firstOrNull { it.id == weaknessId } ?: return
        if (session.stage != MockInterviewStage.REPORT && session.stage != MockInterviewStage.ANSWERING) return
        cancelRequest()
        stopSpeakingInternal()
        stopRecordingInternal(autoAdvance = false)
        cleanupVoiceArtifacts()
        followUpCancelled()
        voicePhase = MockInterviewVoicePhase.IDLE
        session = mockInterviewSessionForWeaknessTraining(session, weakness)
        save()
        publish(recording = MockInterviewRecordingState())
        generate(interview)
    }

    /**
     * STUDY-08: reuse the existing mock-interview practice flow with questions selected from the
     * wrong-question book. Empty or stale selections are rejected before any session is replaced.
     */
    fun startFromStudyQuestions(questions: List<StudyQuestion>): StudyMockStartOutcome {
        val requestedIds = questions.map { it.id }
        if (requestedIds.isEmpty()) return StudyMockStartOutcome.EmptySelection
        val selected = StudyBookPolicy.selectForMockInterview(questions, requestedIds)
        if (selected.isEmpty()) return StudyMockStartOutcome.NoMatchingQuestions
        cancelRequest()
        stopSpeakingInternal()
        stopRecordingInternal(autoAdvance = false)
        cleanupVoiceArtifacts()
        followUpCancelled()
        voicePhase = MockInterviewVoicePhase.IDLE
        val mapped = selected.mapIndexed { index, item ->
            val category = when (item.category) {
                StudyCategory.PROJECT -> "behavioral"
                StudyCategory.OTHER -> "general"
                else -> "technical"
            }
            val id = "sb_${index + 1}_${StudyBookPolicy.questionFingerprint(item.question).take(12)}"
            MockInterviewQuestion(
                id = id,
                text = item.question,
                category = category,
                source = MOCK_INTERVIEW_SOURCE_STUDY_BOOK,
            )
        }
        session = MockInterviewSession(
            settings = session.settings,
            stage = MockInterviewStage.ANSWERING,
            questions = mapped,
        )
        pendingSaveRetryToken = null
        pendingSaveRequiresToken = false
        save()
        publish(
            tab = MockInterviewTab.PRACTICE,
            questionIndex = 0,
            recording = MockInterviewRecordingState(),
            notice = null,
        )
        return StudyMockStartOutcome.Started(mapped.size)
    }

    private fun followUpCancelled() {
        followUpRequests.cancelAll()
    }

    /**
     * Editing, clearing, or transcribing an answer makes any in-flight follow-up request built
     * from the previous answer stale. Cancel only that question's request so other roots stay
     * in flight and the user can confirm the new answer immediately. Returns true when the
     * progress notice should be cleared as part of the update.
     */
    private fun invalidatePendingFollowUpForAnswer(questionId: String): Boolean {
        val question = session.questions.firstOrNull { it.id == questionId } ?: return false
        val rootId = mockInterviewFollowUpRootId(question)
        val canceled = followUpRequests.cancel(session.id, rootId, questionId)
        if (!canceled) return false
        return followUpRequests.activeCount == 0 && state.value.notice == MOCK_INTERVIEW_FOLLOW_UP_PROGRESS_NOTICE
    }

    fun startRecording(meetingCaptureActive: () -> Boolean) {
        startRecordingInternal(meetingCaptureActive)
    }

    private fun startRecordingInternal(meetingCaptureActive: () -> Boolean) {
        val override = recordingStartOverride
        if (override != null) {
            voicePhase = MockInterviewVoicePhase.LISTENING
            override(meetingCaptureActive)
            publish()
            return
        }
        if (microphone != null || state.value.recording.isActive) return
        val fullVoice = session.settings.fullVoiceMode
        val questionId = state.value.currentQuestion?.id
        if (meetingCaptureActive()) {
            voicePhase = if (fullVoice) MockInterviewVoicePhase.TEXT_FALLBACK else MockInterviewVoicePhase.IDLE
            publish(
                recording = MockInterviewRecordingState(
                    status = MockInterviewRecordingStatus.MEETING_CAPTURE_BUSY,
                    questionId = questionId,
                ),
                notice = if (fullVoice) "正在采集会议音频，已回退文字模式。" else state.value.notice,
            )
            return
        }
        val app = getApplication<Application>()
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            voicePhase = if (fullVoice) MockInterviewVoicePhase.TEXT_FALLBACK else MockInterviewVoicePhase.IDLE
            publish(
                recording = MockInterviewRecordingState(
                    status = MockInterviewRecordingStatus.PERMISSION_DENIED,
                    questionId = questionId,
                ),
                notice = if (fullVoice) "未授予麦克风权限，已回退文字模式；可点击录音授权并重试。" else state.value.notice,
            )
            return
        }
        // Re-recording, TTS or playback never overlaps the microphone; stale temporary audio is removed.
        stopSpeakingInternal()
        stopPlaybackInternal(publishState = false)
        cleanupRecordingAudio()
        recordingQuestionId = questionId
        voicePhase = MockInterviewVoicePhase.LISTENING
        val generation = ++microphoneGeneration
        publish(recording = MockInterviewRecordingState(
            status = MockInterviewRecordingStatus.STARTING,
            questionId = questionId,
        ))
        runCatching {
            val onTranscriptUpdate: (TranscriptState) -> Unit = { update -> onTranscript(generation, update) }
            val onLevelUpdate: (Float, Int) -> Unit = { level, seconds -> onAudioLevel(generation, level, seconds) }
            val created = recordingSessionFactoryOverride?.invoke(onTranscriptUpdate, onLevelUpdate) ?: run {
                val asrLanguage = if (session.settings.language == MOCK_INTERVIEW_LANG_EN) "en" else "zh"
                val store = OfflineAsrModelStore.get(app)
                MockInterviewMicrophone(app, store.resolveActiveModel(), asrLanguage,
                    meetingCaptureActive,
                    onTranscript = onTranscriptUpdate,
                    onAudioLevel = onLevelUpdate,
                    fallbackToInt8 = store::fallbackToInt8AfterFailure,
                )
            }
            microphone = created
            created.start()
            val file = created.recordingFile
            if (file != null) {
                recordingAudioFile = file
                recordingAudioQuestionId = questionId
            }
            val audioAvailable = file?.let { it.isFile && it.length() > WavFileRecorder.WAV_HEADER_BYTES } == true
            publish(recording = MockInterviewRecordingState(
                status = MockInterviewRecordingStatus.RECORDING,
                questionId = questionId,
                recordingAudioAvailable = audioAvailable,
            ))
        }.onFailure { failure ->
            val failedSession = microphone
            microphone = null
            ++microphoneGeneration
            runCatching { failedSession?.stop() }
            failedSession?.recordingFile?.let { file -> MockInterviewVoiceAudioFiles.releaseAndDelete(file) }
            if (recordingAudioQuestionId == questionId) {
                recordingAudioFile = null
                recordingAudioQuestionId = null
            }
            recordingQuestionId = null
            if (voicePhase == MockInterviewVoicePhase.LISTENING) {
                voicePhase = if (fullVoice) MockInterviewVoicePhase.TEXT_FALLBACK else MockInterviewVoicePhase.IDLE
            }
            val fallbackNotice = when {
                fullVoice -> "语音输入不可用，已回退文字模式；可重试录音或直接输入。"
                else -> state.value.notice
            }
            publish(
                recording = MockInterviewRecordingState(
                    if (!localAsrReady) MockInterviewRecordingStatus.MODEL_MISSING else MockInterviewRecordingStatus.ERROR,
                    statusMessage = failure.message ?: "无法开始录音，请重试。",
                    questionId = questionId,
                ),
                notice = fallbackNotice,
            )
        }
    }

    fun permissionDenied() {
        if (session.settings.fullVoiceMode) {
            voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
            publish(
                recording = MockInterviewRecordingState(MockInterviewRecordingStatus.PERMISSION_DENIED),
                notice = "未授予麦克风权限，已回退文字模式；可点击录音授权并重试。",
            )
        } else {
            publish(recording = MockInterviewRecordingState(MockInterviewRecordingStatus.PERMISSION_DENIED))
        }
    }

    fun stopRecording() {
        stopRecordingInternal(autoAdvance = true)
    }

    fun onHostBackgrounded() {
        stopSpeakingInternal()
        stopPlaybackInternal(publishState = false)
        stopRecordingInternal(autoAdvance = false)
        cleanupVoiceArtifacts()
        voicePhase = if (session.stage == MockInterviewStage.ANSWERING &&
            session.settings.fullVoiceMode && voicePhase == MockInterviewVoicePhase.LISTENING
        ) MockInterviewVoicePhase.TEXT_FALLBACK else MockInterviewVoicePhase.IDLE
        publish(recording = MockInterviewRecordingState())
    }

    private fun stopRecordingInternal(autoAdvance: Boolean, preserveTranscript: Boolean = false) {
        val mic = microphone
        val current = state.value.recording
        val hadActive = mic != null || current.isActive
        val boundQuestionId = recordingQuestionId ?: current.questionId ?: state.value.currentQuestion?.id
        val listening = voicePhase == MockInterviewVoicePhase.LISTENING
        if (!hadActive && mic == null) {
            if (listening) {
                voicePhase = MockInterviewVoicePhase.IDLE
                publish(recording = current.copy(status = MockInterviewRecordingStatus.IDLE, audioLevel = 0f))
            }
            return
        }
        if (hadActive) {
            publish(recording = current.copy(
                status = MockInterviewRecordingStatus.STOPPING,
                audioLevel = 0f,
                questionId = boundQuestionId,
            ))
        }
        ++microphoneGeneration
        val transcriptBefore = mic?.transcripts?.state?.value
        val drained = runCatching { mic?.stop() ?: true }.getOrDefault(false)
        val transcript = mic?.transcripts?.state?.value ?: transcriptBefore
        if (mic != null) {
            val file = mic.recordingFile
            if (file != null) {
                if (file.isFile && file.length() > WavFileRecorder.WAV_HEADER_BYTES) {
                    recordingAudioFile = file
                    recordingAudioQuestionId = boundQuestionId
                } else {
                    MockInterviewVoiceAudioFiles.releaseAndDelete(file)
                }
            }
            microphone = null
            recordingQuestionId = boundQuestionId
        }
        val committed = transcript?.finalized?.joinToString(" ").orEmpty()
        val partial = transcript?.partial.orEmpty()
        val spoken = committed.trim().ifBlank { partial.trim() }
        val failed = transcript != null && (transcript.stage == AssistPipelineStage.ASR_ERROR || !drained)
        val failureMessage = when {
            transcript?.stage == AssistPipelineStage.ASR_ERROR ->
                transcript.status?.takeIf(String::isNotBlank)
                    ?: "本地转写失败，已保留当前内容；可重试、补录或手动编辑。"
            !drained -> "本地转写超时，已停止等待并保留当前内容；可重试、补录或手动编辑。"
            else -> null
        }
        val audioAvailable = recordingAudioFile?.let {
            it.isFile && it.length() > WavFileRecorder.WAV_HEADER_BYTES
        } == true && (recordingAudioQuestionId == null || recordingAudioQuestionId == boundQuestionId)
        val recordingState = when {
            failed -> MockInterviewRecordingState(
                status = MockInterviewRecordingStatus.ERROR,
                partialTranscript = partial,
                committedTranscript = committed,
                statusMessage = failureMessage,
                recordingAudioAvailable = audioAvailable,
                questionId = boundQuestionId,
            )
            spoken.isBlank() -> MockInterviewRecordingState(
                status = MockInterviewRecordingStatus.IDLE,
                statusMessage = "未识别到语音内容；可重试录音、补录或手动编辑。",
                recordingAudioAvailable = audioAvailable,
                questionId = boundQuestionId,
            )
            else -> MockInterviewRecordingState(
                status = MockInterviewRecordingStatus.IDLE,
                partialTranscript = partial,
                committedTranscript = committed,
                statusMessage = if (preserveTranscript) null else "转写完成，可追加到答案后编辑确认。",
                recordingAudioAvailable = audioAvailable,
                questionId = boundQuestionId,
            )
        }
        if (listening) voicePhase = MockInterviewVoicePhase.IDLE
        publish(recording = recordingState)
        if (!autoAdvance || !hadActive || !listening) return
        if (session.settings.fullVoiceMode && session.stage == MockInterviewStage.ANSWERING) {
            val question = session.questions.firstOrNull { it.id == boundQuestionId }
                ?: session.questions.getOrNull(state.value.safeQuestionIndex)
            if (question == null) return
            if (failed) {
                voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
                publish(notice = failureMessage ?: "本地转写失败，已保留当前内容；可重试、补录或手动编辑。")
                return
            }
            if (spoken.isBlank()) {
                voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
                publish(notice = "未识别到语音内容，已回退文字模式；可重试录音或直接输入。")
                return
            }
            if (session.questions.getOrNull(state.value.safeQuestionIndex)?.id != question.id) {
                voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
                publish(notice = "转写结果属于其他题目，已保留在对应题目预览中，请返回对应题目确认。")
                return
            }
            // Full-voice stops on the current question with a visible preview, editable draft and
            // same-question replay; confirming the answer advances to the next question.
            publish(notice = "转写完成，可插入答案后编辑确认，或回听本题原声。")
        }
    }

    private fun onTranscript(generation: Long, transcript: TranscriptState) {
        postMain {
            if (generation != microphoneGeneration) return@postMain
            val current = state.value.recording
            val bound = recordingQuestionId ?: current.questionId
            if (transcript.stage == AssistPipelineStage.ASR_ERROR) {
                publish(recording = current.copy(
                    status = MockInterviewRecordingStatus.ERROR,
                    partialTranscript = transcript.partial,
                    committedTranscript = transcript.finalized.joinToString(" "),
                    statusMessage = transcript.status?.takeIf(String::isNotBlank)
                        ?: "本地转写失败，已保留当前内容；可重试、补录或手动编辑。",
                    questionId = bound,
                ))
                val wasListening = voicePhase == MockInterviewVoicePhase.LISTENING
                stopRecordingInternal(autoAdvance = false)
                if (wasListening && session.settings.fullVoiceMode && session.stage == MockInterviewStage.ANSWERING) {
                    voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
                    publish(notice = transcript.status?.takeIf(String::isNotBlank)
                        ?: "本地转写失败，已回退文字模式；可重试、补录或手动编辑。")
                }
                return@postMain
            }
            publish(recording = current.copy(
                status = if (transcript.active) MockInterviewRecordingStatus.RECORDING else MockInterviewRecordingStatus.IDLE,
                partialTranscript = transcript.partial,
                committedTranscript = transcript.finalized.joinToString(" "),
                statusMessage = transcript.status,
                questionId = bound ?: current.questionId,
            ))
        }
    }

    private fun onAudioLevel(generation: Long, level: Float, durationSeconds: Int) {
        postMain {
            if (generation == microphoneGeneration) {
                publish(recording = state.value.recording.copy(audioLevel = level, durationSeconds = durationSeconds))
            }
        }
    }

    private fun finishRecordingForQuestionTransition() {
        if (microphone != null || state.value.recording.isActive) {
            stopRecordingInternal(autoAdvance = false)
        }
        stopPlaybackInternal(publishState = false)
        cleanupRecordingAudio()
        recordingQuestionId = null
        ttsFailure = null
    }

    /** Deletes only this session's temporary original-answer WAV; never touches persistent storage. */
    private fun cleanupRecordingAudio() {
        stopPlaybackInternal(publishState = false)
        recordingAudioFile?.let { file -> MockInterviewVoiceAudioFiles.releaseAndDelete(file) }
        recordingAudioFile = null
        recordingAudioQuestionId = null
    }

    private fun cleanupVoiceArtifacts() {
        stopPlaybackInternal(publishState = false)
        runCatching { playback?.release() }
        playback = null
        recordingAudioFile?.let { file -> MockInterviewVoiceAudioFiles.releaseAndDelete(file) }
        recordingAudioFile = null
        recordingAudioQuestionId = null
        recordingQuestionId = null
        microphone?.recordingFile?.let { file -> MockInterviewVoiceAudioFiles.releaseAndDelete(file) }
        ttsFailure = null
    }

    private fun playRecordedAnswer() {
        val currentState = state.value
        if (currentState.stage != MockInterviewUiStage.ANSWERING) return
        val question = currentState.currentQuestion ?: return
        val recording = currentState.recording
        if (recording.isActive || currentState.isSpeaking || currentState.isSubmitting) return
        stopSpeakingInternal()
        stopPlaybackInternal(publishState = false)
        val file = recordingAudioFile
        if (recordingAudioQuestionId != question.id || file == null || !file.isFile ||
            file.length() <= WavFileRecorder.WAV_HEADER_BYTES) {
            publish(recording = recording.copy(
                isPlayingRecording = false,
                recordingAudioAvailable = false,
                playbackStatusMessage = "本题暂无可回听的原声，请重新录音。",
            ))
            return
        }
        val token = ++playbackToken
        publish(recording = recording.copy(
            isPlayingRecording = true,
            playbackStatusMessage = "正在回听本题原声…",
        ))
        val player = playback ?: (playbackFactory?.invoke() ?: AndroidMockInterviewPlayback()).also { playback = it }
        runCatching {
            player.play(file) { success -> postMain { onPlaybackDone(token, success) } }
        }.onFailure {
            postMain { onPlaybackDone(token, false) }
        }
    }

    private fun onPlaybackDone(token: Long, success: Boolean) {
        if (token != playbackToken) return
        val recording = state.value.recording
        publish(recording = recording.copy(
            isPlayingRecording = false,
            playbackStatusMessage = if (success) null else "无法播放原声，请重试录音或检查音量。",
        ))
    }

    private fun stopPlaybackInternal(publishState: Boolean = true) {
        playbackToken++
        runCatching { playback?.stop() }
        val recording = state.value.recording
        val cleared = recording.copy(isPlayingRecording = false, playbackStatusMessage = null)
        if (recording == cleared) return
        if (publishState) publish(recording = cleared)
        else mutable.value = mutable.value.copy(recording = cleared)
    }

    private fun speaker(): MockInterviewSpeaker =
        speaker ?: (speakerFactory?.invoke() ?: AndroidMockInterviewSpeaker(getApplication())).also { speaker = it }

    private fun stopSpeakingInternal() {
        speakingToken++
        runCatching { speaker?.stop() }
        if (voicePhase == MockInterviewVoicePhase.SPEAKING) voicePhase = MockInterviewVoicePhase.IDLE
    }

    private fun beginVoiceForCurrentQuestion() {
        if (session.stage != MockInterviewStage.ANSWERING) return
        val settings = session.settings
        when {
            settings.fullVoiceMode && !settings.ttsEnabled -> startRecordingInternal { meetingActive }
            settings.ttsEnabled || settings.fullVoiceMode -> speakCurrentQuestion(force = false)
        }
    }

    private fun speakCurrentQuestion(force: Boolean) {
        if (session.stage != MockInterviewStage.ANSWERING) return
        val question = session.questions.getOrNull(state.value.safeQuestionIndex) ?: return
        speakText(question.text, question.id)
    }

    private fun speakText(text: String, questionId: String) {
        val token = ++speakingToken
        ttsFailure = null
        voicePhase = MockInterviewVoicePhase.SPEAKING
        publish()
        val result = runCatching {
            speaker().speakResult(text, session.settings.language) { outcome ->
                postMain { onSpeechDone(token, questionId, outcome) }
            }
        }
        if (result.isFailure && token == speakingToken) {
            onSpeechDone(token, questionId, MockInterviewTtsResult.failure(MockInterviewTtsFailure.PLAYBACK_ERROR))
        }
    }

    private fun onSpeechDone(token: Long, questionId: String, result: MockInterviewTtsResult) {
        if (token != speakingToken) return
        if (!result.success) {
            ttsFailure = result.failure ?: MockInterviewTtsFailure.PLAYBACK_ERROR
            voicePhase = MockInterviewVoicePhase.TEXT_FALLBACK
            publish(notice = "语音朗读不可用，已回退文字模式；可查看文字题目继续作答。")
            return
        }
        ttsFailure = null
        val current = session.questions.getOrNull(state.value.safeQuestionIndex)
        if (voicePhase == MockInterviewVoicePhase.SPEAKING &&
            session.stage == MockInterviewStage.ANSWERING && session.settings.fullVoiceMode &&
            current?.id == questionId && !state.value.recording.isActive) {
            startRecordingInternal { meetingActive }
        } else {
            voicePhase = MockInterviewVoicePhase.IDLE
            publish()
        }
    }

    private fun confirmAnswer(questionId: String, autoAdvance: Boolean, interview: InterviewViewModel?) {
        stopSpeakingInternal()
        publish(confirmed = state.value.confirmedQuestionIds + questionId)
        val question = session.questions.firstOrNull { it.id == questionId }
        val credentials = credentialsOverride ?: interview?.credentials() ?: Credentials()
        val rootId = question?.let(::mockInterviewFollowUpRootId)
        if (question == null || rootId == null) {
            if (autoAdvance) advanceFullVoice()
            return
        }
        val answer = session.answers[questionId].orEmpty()
        // A second confirmation for the same answer while its request is in flight must neither
        // start a duplicate request nor advance away from the pending follow-up. If the answer
        // changed without a cancel edge, the stale request is canceled and the new answer may
        // start its own request; the old callback is then ignored by request identity/snapshot.
        val pending = followUpRequests.pendingRequest(session.id, rootId)
        if (pending != null) {
            val staleSnapshot = pending.parentQuestionId == questionId &&
                pending.answerSnapshot != null && pending.answerSnapshot != answer
            if (!staleSnapshot) return
            followUpRequests.cancel(session.id, rootId, questionId)
        }
        val canFollowUp = selectedTextProvider(credentials) != null &&
            mockInterviewFollowUpEligible(session, questionId)
        if (!canFollowUp) {
            if (autoAdvance) advanceFullVoice()
            return
        }
        val parent = question
        val root = rootId
        val parentSession = session
        val settings = parentSession.settings
        val context = mockInterviewContext(settings, resumes, projects, parentSession.ragReference,
            trainingFocus = parentSession.trainingFocus)
        publish(notice = MOCK_INTERVIEW_FOLLOW_UP_PROGRESS_NOTICE)
        val request = MockInterviewFollowUpRequest(
            sessionId = parentSession.id,
            rootId = root,
            parentQuestionId = parent.id,
            autoAdvance = autoAdvance,
            answerSnapshot = answer,
        )
        followUpRequests.start(
            request = request,
            submit = { onResult ->
                followUpClient.generateFollowUp(
                    credentials, settings, parent, answer, context,
                    mockInterviewNewFollowUpId(parentSession, parent),
                    onResult,
                )
            },
            onSuccess = { completed, raw -> onFollowUpSuccess(completed, raw) },
            onFailure = { completed, failure -> onFollowUpFailure(completed, failure) },
        )
    }

    private fun onFollowUpSuccess(request: MockInterviewFollowUpRequest, raw: MockInterviewQuestion) {
        when (val outcome = mockInterviewApplyFollowUpOutcome(
            session = session,
            request = request,
            raw = raw,
            currentQuestionId = state.value.currentQuestion?.id,
            currentQuestionIndex = state.value.currentQuestionIndex,
        )) {
            is MockInterviewFollowUpApplyOutcome.Applied -> {
                val applied = outcome.result
                session = applied.session
                save()
                if (applied.focusFollowUp) {
                    finishRecordingForQuestionTransition()
                    publish(questionIndex = applied.resultingQuestionIndex, recording = MockInterviewRecordingState(),
                        notice = "已根据你的回答生成追问。")
                    beginVoiceForCurrentQuestion()
                } else {
                    // Other roots may complete out of order. Preserve the question the user is viewing by
                    // ID instead of keeping a stale index after inserting a follow-up above it.
                    publish(questionIndex = applied.resultingQuestionIndex, notice = "已根据你的回答生成追问。")
                }
            }
            is MockInterviewFollowUpApplyOutcome.Rejected -> {
                val notice = outcome.reason.notice
                if (request.autoAdvance && state.value.currentQuestion?.id == request.parentQuestionId) {
                    advanceFullVoice(preservedNotice = notice)
                } else {
                    publish(notice = notice)
                }
            }
            MockInterviewFollowUpApplyOutcome.Ignored -> Unit
        }
    }

    private fun onFollowUpFailure(request: MockInterviewFollowUpRequest, failure: Throwable) {
        if (session.id != request.sessionId || session.stage != MockInterviewStage.ANSWERING) return
        // A failure for an answer that is no longer current is stale: do not show feedback or auto-advance.
        if (request.answerSnapshot != null &&
            session.answers[request.parentQuestionId].orEmpty() != request.answerSnapshot) return
        val notice = "追问生成失败：" + (failure.message ?: "请继续下一题。")
        if (request.autoAdvance && state.value.currentQuestion?.id == request.parentQuestionId) {
            advanceFullVoice(preservedNotice = notice)
        } else {
            publish(notice = notice)
        }
    }

    private fun advanceFullVoice(preservedNotice: String? = null) {
        if (session.stage != MockInterviewStage.ANSWERING) return
        val next = mockInterviewNextUnansweredIndex(session, state.value.safeQuestionIndex)
        if (next != null) {
            finishRecordingForQuestionTransition()
            publish(questionIndex = next, recording = MockInterviewRecordingState(),
                notice = preservedNotice ?: state.value.notice)
            beginVoiceForCurrentQuestion()
        } else {
            finishRecordingForQuestionTransition()
            voicePhase = MockInterviewVoicePhase.IDLE
            publish(recording = MockInterviewRecordingState(),
                notice = preservedNotice ?: "已完成全部题目，可点击完成评估。")
        }
    }

    private fun interviewConfig(interview: InterviewViewModel?): InterviewState =
        interviewConfigOverride ?: interview?.state?.value ?: InterviewState()

    private fun interviewCredentials(interview: InterviewViewModel?): Credentials =
        credentialsOverride ?: interview?.credentials() ?: Credentials()

    private fun generate(interview: InterviewViewModel?) {
        cancelRequest()
        followUpCancelled()
        stopSpeakingInternal()
        stopRecordingInternal(autoAdvance = false)
        cleanupVoiceArtifacts()
        voicePhase = MockInterviewVoicePhase.IDLE
        val operationId = requestGate.begin()
        val sourceSession = session
        val previous = mockInterviewSessionForGeneration(sourceSession)
        val writeToken = historyController()?.captureMockWriteToken(previous.id)
        val sourceWriteToken = historyController()?.captureMockWriteToken(sourceSession.id)
        generationSourceSession = sourceSession.takeIf { previous.id != it.id }
        val settings = previous.settings
        val interviewConfig = interviewConfig(interview)
        val credentials = interviewCredentials(interview)
        val bindingKey = ragBindingKey(previous.id, settings, interviewConfig, credentials)
        session = previous
        publish(submitting = true, recording = MockInterviewRecordingState(),
            notice = mockInterviewRagProgressNotice(settings,
            interviewConfig.remoteQuestionEnabled, interviewConfig.remoteQuestionBaseUrl))
        ragJob = viewModelScope.launch {
            val query = mockInterviewRagQuery(settings)
            val cached = previous.matchingRagReference(bindingKey)?.let {
                MockInterviewRagOutcome.Hit(it.context, it.sources)
            } ?: preparedRagCache.get(bindingKey, query)
            val outcome = cached ?: retrieveMockInterviewRag(settings, interviewConfig.remoteQuestionEnabled,
                interviewConfig.remoteQuestionBaseUrl)
            val localKnowledge = runCatching {
                withContext(Dispatchers.IO) {
                    retrieveMockInterviewLocalKnowledge(localKnowledgeController(), settings)
                }
            }.getOrDefault(MockInterviewLocalKnowledge())
            currentCoroutineContext().ensureActive()
            if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@launch
            val remoteContext = (outcome as? MockInterviewRagOutcome.Hit)?.let {
                preparedRagCache.put(bindingKey, query, it)
                it.context to it.sources
            }
            val reference = if (remoteContext != null || localKnowledge.hasContent) {
                MockInterviewRagReference(
                    bindingKey = bindingKey,
                    context = remoteContext?.first.orEmpty(),
                    sources = remoteContext?.second.orEmpty(),
                    localSources = localKnowledge.sources,
                    localContext = localKnowledge.context,
                )
            } else null
            val outcomeNotice = listOf(outcome.notice(), localKnowledge.notice())
                .filter(String::isNotBlank).joinToString(" ")
            publish(notice = outcomeNotice)
            val request = runCatching {
                MockInterviewAi.generate(credentials, settings,
                    mockInterviewContext(settings, resumes, projects, reference,
                        trainingFocus = previous.trainingFocus)) { result ->
                    postMain {
                        if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@postMain
                        result.onSuccess { questions ->
                            generationSourceSession?.let { saveSessionDetailed(it, sourceWriteToken, requireWriteToken = true) }
                            session = previous.copy(stage = MockInterviewStage.ANSWERING, questions = questions,
                                answers = emptyMap(), report = null, ragReference = reference)
                            generationSourceSession = null
                            val saveOutcome = saveSessionDetailed(session, writeToken, requireWriteToken = true)
                            publish(submitting = false, questionIndex = 0, error = saveOutcome.storageError, notice = outcomeNotice)
                            beginVoiceForCurrentQuestion()
                        }.onFailure {
                            session = generationSourceSession ?: sessionAfterGenerateCancelled(previous)
                            generationSourceSession = null
                            val saveOutcome = saveSessionDetailed(
                                session,
                                if (session.id == sourceSession.id) sourceWriteToken else writeToken,
                                requireWriteToken = true,
                            )
                            publish(submitting = false,
                                error = saveOutcome.storageError ?: MockInterviewUiError(it.message ?: "题目生成失败",
                                    retryAction = MockInterviewRetryAction.GENERATE_QUESTIONS), notice = outcomeNotice)
                        }
                        this@MockInterviewViewModel.request = null
                    }
                }
            }
            if (!requestGate.isCurrent(operationId) || session.id != previous.id) {
                request.getOrNull()?.cancel()
                return@launch
            }
            ragJob = null
            request.onSuccess { this@MockInterviewViewModel.request = it }
                .onFailure {
                    session = generationSourceSession ?: sessionAfterGenerateCancelled(session)
                    generationSourceSession = null
                    val saveOutcome = saveSessionDetailed(
                        session,
                        if (session.id == sourceSession.id) sourceWriteToken else writeToken,
                        requireWriteToken = true,
                    )
                    publish(submitting = false,
                        error = saveOutcome.storageError ?: MockInterviewUiError(it.message ?: "题目生成失败",
                            retryAction = MockInterviewRetryAction.GENERATE_QUESTIONS), notice = outcomeNotice)
                }
        }
    }

    private fun evaluate(interview: InterviewViewModel?) {
        if (session.questions.isEmpty()) return
        cancelRequest()
        stopSpeakingInternal()
        stopPlaybackInternal(publishState = false)
        if (microphone != null || state.value.recording.isActive) {
            stopRecordingInternal(autoAdvance = false)
        }
        preserveStoppedRecordingIntoDraft()
        cleanupVoiceArtifacts()
        voicePhase = MockInterviewVoicePhase.IDLE
        val operationId = requestGate.begin()
        val previous = session
        val writeToken = historyController()?.captureMockWriteToken(previous.id)
        val settings = previous.settings
        val interviewConfig = interviewConfig(interview)
        val credentials = interviewCredentials(interview)
        val hasAnswers = previous.answers.values.any(String::isNotBlank)
        val provider = selectedTextProvider(credentials)
        if (!hasAnswers || provider == null) {
            session = previous.copy(stage = MockInterviewStage.REPORT, report = null,
                updatedAt = System.currentTimeMillis())
            val saveOutcome = saveSessionDetailed(session, writeToken, requireWriteToken = true)
            val finishNotice = when {
                !hasAnswers && provider == null ->
                    "没有可评估的答案且未配置文字模型，已结束本次模拟面试并保留全部草稿。"
                !hasAnswers ->
                    "没有可评估的答案，已结束本次模拟面试并保留全部草稿。"
                else ->
                    "未配置文字模型，已结束本次模拟面试并保留全部答案草稿，未生成评分报告。"
            }
            request = null
            publish(submitting = false, recording = MockInterviewRecordingState(),
                error = saveOutcome.storageError, notice = finishNotice)
            return
        }
        val bindingKey = ragBindingKey(previous.id, settings, interviewConfig, credentials)
        val cachedReference = previous.matchingRagReference(bindingKey)
        session = previous.copy(stage = MockInterviewStage.EVALUATING)
        val notice = when {
            !interviewConfig.remoteQuestionEnabled -> MockInterviewRagOutcome.Disabled.notice()
            !RemoteQuestionLibrary.isValidBaseUrl(interviewConfig.remoteQuestionBaseUrl) -> MockInterviewRagOutcome.NotConfigured.notice()
            else -> mockInterviewRagCacheNotice(previous, bindingKey)
        }
        publish(submitting = true, recording = MockInterviewRecordingState(), notice = notice, error = null)
        runCatching {
            evaluationClient.evaluate(credentials, settings, previous.questions, previous.answers,
                mockInterviewContext(settings, resumes, projects, cachedReference,
                    trainingFocus = previous.trainingFocus)) { result ->
                postMain {
                    if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@postMain
                    result.onSuccess { report ->
                        session = session.copy(stage = MockInterviewStage.REPORT, report = report,
                            ragReference = cachedReference)
                        val saveOutcome = saveSessionDetailed(session, writeToken, requireWriteToken = true)
                        publish(submitting = false, error = saveOutcome.storageError)
                    }.onFailure {
                        session = previous.copy(stage = MockInterviewStage.ANSWERING, answers = session.answers)
                        val saveOutcome = saveSessionDetailed(session, writeToken, requireWriteToken = true)
                        publish(submitting = false,
                            error = saveOutcome.storageError ?: MockInterviewUiError(it.message ?: "评估失败",
                                retryAction = MockInterviewRetryAction.EVALUATE_ANSWERS))
                    }
                    request = null
                }
            }
        }.onSuccess { request = it }.onFailure {
            session = previous.copy(stage = MockInterviewStage.ANSWERING, answers = session.answers)
            publish(submitting = false, error = MockInterviewUiError(it.message ?: "评估失败",
                retryAction = MockInterviewRetryAction.EVALUATE_ANSWERS))
        }
    }

    private fun preserveStoppedRecordingIntoDraft() {
        val recording = state.value.recording
        val transcript = recording.combinedTranscriptPreview.trim()
        if (transcript.isBlank()) return
        val questionId = recording.questionId ?: recordingQuestionId ?: return
        if (session.questions.none { it.id == questionId }) return
        val existing = session.answers[questionId].orEmpty()
        if (existing.trim() == transcript || existing.contains(transcript)) return
        val draft = listOf(existing.trimEnd(), transcript).filter(String::isNotBlank).joinToString("\n")
        if (existing != draft) {
            invalidatePendingFollowUpForAnswer(questionId)
            session = session.withAnswerDraft(questionId, draft)
            save()
        }
    }

    private fun cancelRequest(persist: Boolean = true) {
        cancelQuestionBankPreparation()
        followUpCancelled()
        requestGate.invalidate()
        ragJob?.cancel(); ragJob = null
        request?.cancel(); request = null
        generationSourceSession?.let { source ->
            session = source
            generationSourceSession = null
        }
        if (session.stage == MockInterviewStage.GENERATING) session = sessionAfterGenerateCancelled(session)
        if (session.stage == MockInterviewStage.EVALUATING) session = session.retryAt(MockInterviewStage.ANSWERING)
        if (persist) save()
        publish(submitting = false, notice = null)
    }

    private fun updateSettings(settings: MockInterviewSettings) {
        if (settings != session.settings) cancelQuestionBankPreparation()
        val interruptedGenerationSource = generationSourceSession
        if (settings != session.settings && (ragJob != null || request != null ||
                session.stage == MockInterviewStage.GENERATING || session.stage == MockInterviewStage.EVALUATING)) {
            cancelRequest()
        }
        if (interruptedGenerationSource != null) {
            session = MockInterviewSession(settings = interruptedGenerationSource.settings)
        }
        val ragInputsChanged = settings.role != session.settings.role ||
            settings.jobDescription != session.settings.jobDescription ||
            settings.resumeId != session.settings.resumeId || settings.projectIds != session.settings.projectIds ||
            settings.questionCount != session.settings.questionCount || settings.language != session.settings.language
        session = session.copy(settings = settings, ragReference = if (ragInputsChanged) null else session.ragReference)
        if (ragInputsChanged) preparedRagCache.clear()
        lastRagBindingKey = null
        save(); publish()
    }

    private fun prepareQuestionBank(interview: InterviewViewModel?) {
        if (preparationJob?.isActive == true || session.stage != MockInterviewStage.SETUP) return
        val config = interviewConfig(interview)
        val settings = session.settings
        val query = mockInterviewRagQuery(settings)
        if (!config.remoteQuestionEnabled || !RemoteQuestionLibrary.isValidBaseUrl(config.remoteQuestionBaseUrl) || query.isBlank()) {
            val outcome = when {
                !config.remoteQuestionEnabled -> MockInterviewRagOutcome.Disabled
                !RemoteQuestionLibrary.isValidBaseUrl(config.remoteQuestionBaseUrl) -> MockInterviewRagOutcome.NotConfigured
                else -> MockInterviewRagOutcome.NoKeywords
            }
            publish(notice = outcome.notice())
            return
        }
        val credentials = interviewCredentials(interview)
        val expectedSessionId = session.id
        val bindingKey = ragBindingKey(expectedSessionId, settings, config, credentials)
        val cached = session.matchingRagReference(bindingKey)?.let {
            MockInterviewRagOutcome.Hit(it.context, it.sources)
        } ?: preparedRagCache.get(bindingKey, query)
        if (cached != null) {
            publish(notice = "题库已准备就绪；出题时会复用本场命中结果。")
            return
        }

        val generation = ++preparationGeneration
        val prepWriteToken = historyController()?.captureMockWriteToken(expectedSessionId)
        preparationBindingKey = bindingKey
        publish(isPreparingQuestionBank = true, notice = "正在准备题库；本次只发送岗位与JD技术关键词（最长2分钟）。")
        preparationJob = viewModelScope.launch {
            val outcome = retrieveMockInterviewRag(settings, true, config.remoteQuestionBaseUrl,
                timeoutMillis = RemoteQuestionLibrary.PREPARATION_TIMEOUT_MILLIS, preparation = true)
            currentCoroutineContext().ensureActive()
            val latestBinding = ragBindingKey(session.id, session.settings,
                interviewConfig(interview), interviewCredentials(interview))
            if (generation != preparationGeneration || session.id != expectedSessionId || latestBinding != bindingKey) return@launch
            preparationJob = null
            preparationBindingKey = null
            if (outcome is MockInterviewRagOutcome.Hit) {
                preparedRagCache.put(bindingKey, query, outcome)
                session = session.copy(ragReference = MockInterviewRagReference(bindingKey, outcome.context, outcome.sources))
                val saveOutcome = saveSessionDetailed(session, prepWriteToken, requireWriteToken = true)
                publish(isPreparingQuestionBank = false, error = saveOutcome.storageError, notice = "题库已准备就绪；出题时会复用本场命中结果。")
            } else {
                publish(isPreparingQuestionBank = false, notice = outcome.notice())
            }
        }
    }

    private fun cancelQuestionBankPreparation(showNotice: Boolean = false) {
        preparationGeneration++
        val wasPreparing = preparationJob != null
        preparationJob?.cancel()
        preparationJob = null
        preparationBindingKey = null
        if (wasPreparing || state.value.isPreparingQuestionBank) {
            publish(isPreparingQuestionBank = false,
                notice = if (showNotice) "题库准备已取消；可以稍后重试。" else null)
        }
    }

    private fun ragBindingKey(
        sessionId: String,
        settings: MockInterviewSettings,
        config: InterviewState,
        credentials: Credentials,
    ): String {
        val provider = selectedTextProvider(credentials)
        val providerId = if (credentials.activeProviderId == CUSTOM_PROVIDER_ID) {
            credentials.activeCustomProviderId
        } else credentials.activeProviderId
        return mockInterviewRagBindingKey(sessionId, settings, config.remoteQuestionEnabled,
            config.remoteQuestionBaseUrl, providerId, provider?.model, provider?.baseUrl, provider?.protocol)
    }
    private fun savedSession(id: String) = runCatching { loadVisibleMockSessions().firstOrNull { it.id == id } }.getOrNull()
    private fun deleteSession(id: String) {
        val hc = historyController()
        if (hc != null) {
            val deleted = hc.deleteSession(InterviewHistoryController.mockSessionHistoryId(id), exactMockId = id)
            if (!deleted) {
                publish(error = MockInterviewUiError(hc.state.value.lastError ?: "删除失败"))
            }
        } else {
            runCatching { store.delete(id) }.onFailure { publish(error = MockInterviewUiError(it.message ?: "删除失败")) }
        }
        publish(history = runCatching { loadVisibleMockSessions() }.getOrDefault(emptyList()))
    }

    internal fun persistMockSessionForTest(
        value: MockInterviewSession,
        writeToken: HistoryWriteToken? = null,
        requireWriteToken: Boolean = false,
    ): Boolean = saveSession(value, writeToken, requireWriteToken)

    internal fun persistAsyncMockSessionForTest(
        value: MockInterviewSession,
        writeToken: HistoryWriteToken?,
    ): Boolean = saveSession(value, writeToken, requireWriteToken = true)

    private fun save(
        writeToken: HistoryWriteToken? = null,
        requireWriteToken: Boolean = false,
    ): Boolean = saveSession(session, writeToken, requireWriteToken)

    private fun saveSession(
        value: MockInterviewSession,
        writeToken: HistoryWriteToken? = null,
        requireWriteToken: Boolean = false,
    ): Boolean = saveSessionDetailed(value, writeToken, requireWriteToken) == SaveSessionOutcome.Saved

    private fun saveSessionDetailed(
        value: MockInterviewSession,
        writeToken: HistoryWriteToken? = null,
        requireWriteToken: Boolean = false,
    ): SaveSessionOutcome {
        val hc = historyController()
        if (hc != null) {
            // Atomically check permission + write token, persist legacy SharedPreferences, and sync unified history
            // under InterviewHistoryController's lock so concurrent OFF / OFF->ON / delete / restore cannot race,
            // and async null tokens (requireWriteToken=true, writeToken=null) are strictly rejected fail-closed.
            val result = hc.persistMockSessionAtomically(
                mockSession = value,
                token = writeToken,
                requireToken = requireWriteToken,
                persistLegacy = persistLegacyMockSession,
            )
            return result.fold(
                onSuccess = { persisted ->
                    if (persisted) {
                        pendingSaveRetryToken = null
                        pendingSaveRequiresToken = false
                        SaveSessionOutcome.Saved
                    } else {
                        SaveSessionOutcome.PolicyRejected
                    }
                },
                onFailure = { err ->
                    pendingSaveRetryToken = writeToken
                    pendingSaveRequiresToken = requireWriteToken
                    val uiError = MockInterviewUiError(
                        err.message ?: "历史保存失败",
                        retryAction = MockInterviewRetryAction.SAVE_SESSION,
                    )
                    publish(error = uiError)
                    SaveSessionOutcome.StorageFailed(uiError)
                },
            )
        }
        val legacyResult = runCatching { persistLegacyMockSession(value) }
        return legacyResult.fold(
            onSuccess = {
                pendingSaveRetryToken = null
                pendingSaveRequiresToken = false
                SaveSessionOutcome.Saved
            },
            onFailure = { err ->
                val uiError = MockInterviewUiError(
                    err.message ?: "历史保存失败",
                    retryAction = MockInterviewRetryAction.SAVE_SESSION,
                )
                publish(error = uiError)
                SaveSessionOutcome.StorageFailed(uiError)
            },
        )
    }

    private fun publish(tab: MockInterviewTab = state.value.activeTab, questionIndex: Int = state.value.currentQuestionIndex,
                        confirmed: Set<String> = state.value.confirmedQuestionIds, recording: MockInterviewRecordingState = state.value.recording,
                         submitting: Boolean = state.value.isSubmitting, error: MockInterviewUiError? = state.value.error,
                         notice: String? = state.value.notice, isPreparingQuestionBank: Boolean = state.value.isPreparingQuestionBank,
                         history: List<MockInterviewSession> = runCatching { loadVisibleMockSessions() }.getOrDefault(emptyList())) {
        val localLibraryCount = runCatching {
            localKnowledgeController()?.state?.value?.selectedActiveLibraryCount
        }.getOrNull() ?: 0
        val options = MockInterviewUiSettings(
            role = session.settings.role, questionCount = session.settings.questionCount,
            language = session.settings.language, jobDescription = session.settings.jobDescription,
            selectedResumeId = session.settings.resumeId, selectedProjectIds = session.settings.projectIds,
            availableResumes = resumes.map { MockInterviewMaterialOption(it.id, it.name, hasSummary = it.aiSummary.isNotBlank()) },
            availableProjects = projects.map { MockInterviewMaterialOption(it.id, it.name, hasSummary = it.aiSummary.isNotBlank()) },
            textProviderLabel = providerLabel, textProviderReady = providerReady, localAsrModelReady = localAsrReady,
            interviewerRole = session.settings.interviewerRole,
            difficulty = session.settings.difficulty,
            pressureMode = session.settings.pressureMode,
            fullVoiceMode = session.settings.fullVoiceMode,
            ttsEnabled = session.settings.ttsEnabled,
            localKnowledgeLibraryCount = localLibraryCount,
        )
        val uiQuestions = session.questions.map { item ->
            MockInterviewUiQuestion(item.id, item.text, MockInterviewQuestionCategory.fromWireValue(item.category),
                source = item.source, parentQuestionId = item.parentQuestionId)
        }
        val uiReport = session.report?.let { report ->
            MockInterviewUiReport(
                overallScore = report.overallScore,
                summary = report.summary,
                strengths = report.strengths,
                improvements = report.improvements,
                answers = report.answers.map { answer ->
                    MockInterviewUiAnswerReport(answer.questionId, answer.score, answer.feedback, answer.suggestedAnswer,
                        dimensions = answer.dimensions, expressionFeedback = answer.expressionFeedback)
                },
                dimensions = report.dimensions,
                weaknesses = report.weaknesses,
            )
        }
        val uiHistory = history.map { item ->
            MockInterviewHistorySummary(item.id, item.settings.role, item.settings.language,
                MockInterviewUiStage.valueOf(item.stage.name), item.questions.size,
                item.answers.values.count(String::isNotBlank), item.report?.overallScore, item.updatedAt)
        }
        mutable.value = MockInterviewUiState(
            sessionId = session.id,
            activeTab = tab,
            stage = MockInterviewUiStage.valueOf(session.stage.name),
            settings = options,
            questions = uiQuestions,
            currentQuestionIndex = questionIndex.coerceIn(0, (session.questions.size - 1).coerceAtLeast(0)),
            answerDrafts = session.answers,
            confirmedQuestionIds = confirmed.filter { id -> session.answers[id].isNullOrBlank().not() }.toSet(),
            recording = recording,
            report = uiReport,
            history = uiHistory,
            error = error,
            notice = notice,
            isSubmitting = submitting,
            isPreparingQuestionBank = isPreparingQuestionBank,
            isMeetingCaptureActive = meetingActive,
            voicePhase = voicePhase,
            ttsFailure = ttsFailure,
        )
    }

    override fun onCleared() {
        cancelRequest()
        stopSpeakingInternal()
        stopPlaybackInternal(publishState = false)
        stopRecordingInternal(autoAdvance = false)
        cleanupVoiceArtifacts()
        runCatching { speaker?.shutdown() }
        speaker = null
        super.onCleared()
    }
}
