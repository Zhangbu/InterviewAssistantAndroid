package com.interviewassistant.android

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call

internal class MockInterviewViewModel(application: Application) : AndroidViewModel(application) {
    private val store = MockInterviewSessionStore(application)
    internal var historyControllerOverride: InterviewHistoryController? = null
    internal var persistLegacyMockSession: (MockInterviewSession) -> Unit = store::save
    private fun historyController(): InterviewHistoryController? =
        historyControllerOverride ?: (getApplication<Application>() as? InterviewApplication)?.historyController
    private val saved = runCatching { loadVisibleMockSessions() }.getOrDefault(emptyList())
    private var session = saved.firstOrNull() ?: MockInterviewSession()
    private val mutable = MutableStateFlow(MockInterviewUiState())
    val state = mutable.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    private var request: Call? = null
    private var ragJob: Job? = null
    private var preparationJob: Job? = null
    private var preparationBindingKey: String? = null
    private var preparationGeneration = 0L
    private val preparedRagCache = MockInterviewPreparedRagCache()
    private var lastRagBindingKey: String? = null
    private val requestGate = MockInterviewRequestGate()
    private var microphone: MockInterviewMicrophone? = null
    private var microphoneGeneration = 0L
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
            stopRecording()
            session = MockInterviewSession(settings = session.settings)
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
        if (captureActive && microphone != null) stopRecording()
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

    fun dispatch(action: MockInterviewAction, interview: InterviewViewModel, onExternal: (MockInterviewAction) -> Unit = {}) {
        when (action) {
            MockInterviewAction.NavigateBack -> { stopRecording(); onExternal(action) }
            MockInterviewAction.OpenProviderSettings -> onExternal(action)
            MockInterviewAction.RequestImportResume, MockInterviewAction.RequestImportProject,
            MockInterviewAction.RequestImportJdFromScreenshots -> onExternal(action)
            MockInterviewAction.StartNewSession -> { cancelRequest(); stopRecording(); session = MockInterviewSession(settings = session.settings); save(); publish(tab = MockInterviewTab.PRACTICE) }
            is MockInterviewAction.SelectTab -> publish(tab = action.tab)
            is MockInterviewAction.UpdateRole -> updateSettings(session.settings.copy(role = action.role))
            is MockInterviewAction.SelectQuestionCount -> runCatching { updateSettings(session.settings.copy(questionCount = action.count)) }
                .onFailure { publish(error = MockInterviewUiError(it.message ?: "Invalid question count")) }
            is MockInterviewAction.SelectInterviewLanguage -> updateSettings(session.settings.copy(language = action.language))
            is MockInterviewAction.UpdateJobDescription -> updateSettings(session.settings.copy(jobDescription = action.jobDescription))
            is MockInterviewAction.SelectResume -> updateSettings(session.settings.copy(resumeId = action.resumeId))
            is MockInterviewAction.ToggleProject -> updateSettings(session.settings.copy(projectIds =
                if (action.projectId in session.settings.projectIds) session.settings.projectIds - action.projectId
                else session.settings.projectIds + action.projectId))
            MockInterviewAction.RequestGenerateQuestions, MockInterviewAction.RetryError(MockInterviewRetryAction.GENERATE_QUESTIONS) -> generate(interview)
            MockInterviewAction.PrepareQuestionBank -> prepareQuestionBank(interview)
            MockInterviewAction.CancelQuestionBankPreparation -> cancelQuestionBankPreparation(showNotice = true)
            MockInterviewAction.RequestEvaluateAnswers, MockInterviewAction.RequestReEvaluate,
            MockInterviewAction.RetryError(MockInterviewRetryAction.EVALUATE_ANSWERS) -> evaluate(interview)
            MockInterviewAction.CancelActiveRequest -> cancelRequest()
            is MockInterviewAction.SelectQuestion -> publish(questionIndex = action.index)
            MockInterviewAction.PreviousQuestion -> publish(questionIndex = state.value.currentQuestionIndex - 1)
            MockInterviewAction.NextQuestion -> publish(questionIndex = state.value.currentQuestionIndex + 1)
            is MockInterviewAction.UpdateAnswerDraft -> { session = session.withAnswerDraft(action.questionId, action.draft); save(); publish() }
            is MockInterviewAction.ConfirmCurrentAnswer -> { publish(confirmed = state.value.confirmedQuestionIds + action.questionId) }
            is MockInterviewAction.AppendTranscriptToDraft -> {
                val current = session.answers[action.questionId].orEmpty()
                session = session.withAnswerDraft(action.questionId, listOf(current.trim(), action.transcript.trim()).filter(String::isNotBlank).joinToString("\n"))
                save(); publish(recording = MockInterviewRecordingState())
            }
            MockInterviewAction.ClearTranscriptPreview -> publish(recording = MockInterviewRecordingState())
            MockInterviewAction.StartRecording -> onExternal(action)
            MockInterviewAction.StopRecording -> stopRecording()
            MockInterviewAction.ReturnToSetup -> { cancelRequest(); session = session.copy(stage = MockInterviewStage.SETUP); save(); publish() }
            MockInterviewAction.ReturnToAnswering -> { session = session.copy(stage = MockInterviewStage.ANSWERING); save(); publish() }
            is MockInterviewAction.ResumeHistorySession -> {
                savedSession(action.sessionId)?.let {
                    cancelRequest()
                    session = it
                    publish(tab = MockInterviewTab.PRACTICE, notice = null, error = null)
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
        }
    }

    fun startRecording(meetingCaptureActive: () -> Boolean) {
        if (meetingCaptureActive()) {
            publish(recording = MockInterviewRecordingState(MockInterviewRecordingStatus.MEETING_CAPTURE_BUSY))
            return
        }
        val app = getApplication<Application>()
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            publish(recording = MockInterviewRecordingState(MockInterviewRecordingStatus.PERMISSION_DENIED))
            return
        }
        publish(recording = MockInterviewRecordingState(MockInterviewRecordingStatus.STARTING))
        val generation = ++microphoneGeneration
        runCatching {
            val asrLanguage = if (session.settings.language == MOCK_INTERVIEW_LANG_EN) "en" else "zh"
            val store = OfflineAsrModelStore.get(app)
            MockInterviewMicrophone(app, store.resolveActiveModel(), asrLanguage,
                meetingCaptureActive,
                onTranscript = { update -> onTranscript(generation, update) },
                onAudioLevel = { level, seconds -> onAudioLevel(generation, level, seconds) },
                fallbackToInt8 = store::fallbackToInt8AfterFailure,
            ).also { microphone = it; it.start() }
        }.onFailure { publish(recording = MockInterviewRecordingState(
            if (!localAsrReady) MockInterviewRecordingStatus.MODEL_MISSING else MockInterviewRecordingStatus.ERROR,
            statusMessage = it.message)) }
    }

    fun permissionDenied() {
        publish(recording = MockInterviewRecordingState(MockInterviewRecordingStatus.PERMISSION_DENIED))
    }

    fun stopRecording() {
        microphoneGeneration++
        val transcript = microphone?.transcripts?.state?.value
        microphone?.stop()
        microphone = null
        publish(recording = if (transcript == null) MockInterviewRecordingState() else MockInterviewRecordingState(
            partialTranscript = transcript.partial, committedTranscript = transcript.finalized.joinToString(" "),
            statusMessage = transcript.status))
    }

    private fun onTranscript(generation: Long, transcript: TranscriptState) {
        main.post {
            if (generation != microphoneGeneration) return@post
        publish(recording = MockInterviewRecordingState(
                status = when {
                    transcript.stage == AssistPipelineStage.ASR_ERROR -> MockInterviewRecordingStatus.ERROR
                    transcript.active -> MockInterviewRecordingStatus.RECORDING
                    else -> MockInterviewRecordingStatus.IDLE
                },
                partialTranscript = transcript.partial,
                committedTranscript = transcript.finalized.joinToString(" "),
                statusMessage = transcript.status,
            ))
        }
    }

    private fun onAudioLevel(generation: Long, level: Float, durationSeconds: Int) {
        main.post {
            if (generation == microphoneGeneration) {
                publish(recording = state.value.recording.copy(audioLevel = level, durationSeconds = durationSeconds))
            }
        }
    }

    private fun generate(interview: InterviewViewModel) {
        cancelRequest()
        val operationId = requestGate.begin()
        val sourceSession = session
        val previous = mockInterviewSessionForGeneration(sourceSession)
        val writeToken = historyController()?.captureMockWriteToken(previous.id)
        val sourceWriteToken = historyController()?.captureMockWriteToken(sourceSession.id)
        generationSourceSession = sourceSession.takeIf { previous.id != it.id }
        val settings = previous.settings
        val interviewConfig = interview.state.value
            val credentials = interview.credentials()
            val bindingKey = ragBindingKey(previous.id, settings, interviewConfig, credentials)
        session = previous
        publish(submitting = true, notice = mockInterviewRagProgressNotice(settings,
            interviewConfig.remoteQuestionEnabled, interviewConfig.remoteQuestionBaseUrl))
        ragJob = viewModelScope.launch {
            val query = mockInterviewRagQuery(settings)
            val cached = previous.matchingRagReference(bindingKey)?.let {
                MockInterviewRagOutcome.Hit(it.context, it.sources)
            } ?: preparedRagCache.get(bindingKey, query)
            val outcome = cached ?: retrieveMockInterviewRag(settings, interviewConfig.remoteQuestionEnabled,
                interviewConfig.remoteQuestionBaseUrl)
            currentCoroutineContext().ensureActive()
            if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@launch
            val reference = (outcome as? MockInterviewRagOutcome.Hit)?.let {
                preparedRagCache.put(bindingKey, query, it)
                MockInterviewRagReference(bindingKey, it.context, it.sources)
            }
            publish(notice = outcome.notice())
            val request = runCatching {
                MockInterviewAi.generate(credentials, settings,
                    mockInterviewContext(settings, resumes, projects, reference)) { result ->
                    main.post {
                        if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@post
                        result.onSuccess { questions ->
                            generationSourceSession?.let { saveSessionDetailed(it, sourceWriteToken, requireWriteToken = true) }
                            session = previous.copy(stage = MockInterviewStage.ANSWERING, questions = questions,
                                answers = emptyMap(), report = null, ragReference = reference)
                            generationSourceSession = null
                            val saveOutcome = saveSessionDetailed(session, writeToken, requireWriteToken = true)
                            publish(submitting = false, error = saveOutcome.storageError, notice = outcome.notice())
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
                                    retryAction = MockInterviewRetryAction.GENERATE_QUESTIONS), notice = outcome.notice())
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
                            retryAction = MockInterviewRetryAction.GENERATE_QUESTIONS), notice = outcome.notice())
                }
        }
    }

    private fun evaluate(interview: InterviewViewModel) {
        if (session.questions.isEmpty()) return
        cancelRequest()
        val operationId = requestGate.begin()
        val previous = session
        val writeToken = historyController()?.captureMockWriteToken(previous.id)
        val settings = previous.settings
        val interviewConfig = interview.state.value
        val credentials = interview.credentials()
        val bindingKey = ragBindingKey(previous.id, settings, interviewConfig, credentials)
        val cachedReference = previous.matchingRagReference(bindingKey)
        session = session.copy(stage = MockInterviewStage.EVALUATING)
        val notice = when {
            !interviewConfig.remoteQuestionEnabled -> MockInterviewRagOutcome.Disabled.notice()
            !RemoteQuestionLibrary.isValidBaseUrl(interviewConfig.remoteQuestionBaseUrl) -> MockInterviewRagOutcome.NotConfigured.notice()
            else -> mockInterviewRagCacheNotice(previous, bindingKey)
        }
        publish(submitting = true, notice = notice, error = null)
        runCatching {
                MockInterviewAi.evaluate(credentials, settings, previous.questions, previous.answers,
                    mockInterviewContext(settings, resumes, projects, cachedReference)) { result ->
                    main.post {
                        if (!requestGate.isCurrent(operationId) || session.id != previous.id) return@post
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
            session = previous
            publish(submitting = false, error = MockInterviewUiError(it.message ?: "评估失败",
                retryAction = MockInterviewRetryAction.EVALUATE_ANSWERS))
        }
    }

    private fun cancelRequest(persist: Boolean = true) {
        cancelQuestionBankPreparation()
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

    private fun prepareQuestionBank(interview: InterviewViewModel) {
        if (preparationJob?.isActive == true || session.stage != MockInterviewStage.SETUP) return
        val config = interview.state.value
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
        val credentials = interview.credentials()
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
            val latestBinding = ragBindingKey(session.id, session.settings, interview.state.value, interview.credentials())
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
        val options = MockInterviewUiSettings(role = session.settings.role, questionCount = session.settings.questionCount,
            language = session.settings.language, jobDescription = session.settings.jobDescription,
            selectedResumeId = session.settings.resumeId, selectedProjectIds = session.settings.projectIds,
            availableResumes = resumes.map { MockInterviewMaterialOption(it.id, it.name, hasSummary = it.aiSummary.isNotBlank()) },
            availableProjects = projects.map { MockInterviewMaterialOption(it.id, it.name, hasSummary = it.aiSummary.isNotBlank()) },
            textProviderLabel = providerLabel, textProviderReady = providerReady, localAsrModelReady = localAsrReady)
        mutable.value = MockInterviewUiState(session.id, tab, MockInterviewUiStage.valueOf(session.stage.name), options,
            session.questions.map { MockInterviewUiQuestion(it.id, it.text, MockInterviewQuestionCategory.fromWireValue(it.category)) },
            questionIndex.coerceIn(0, (session.questions.size - 1).coerceAtLeast(0)), session.answers,
            confirmed.filter { id -> session.answers[id].isNullOrBlank().not() }.toSet(), recording,
            session.report?.let { MockInterviewUiReport(it.overallScore, it.summary, it.strengths, it.improvements,
                it.answers.map { answer -> MockInterviewUiAnswerReport(answer.questionId, answer.score, answer.feedback, answer.suggestedAnswer) }) },
            history.map { item -> MockInterviewHistorySummary(item.id, item.settings.role, item.settings.language,
                 MockInterviewUiStage.valueOf(item.stage.name), item.questions.size, item.answers.values.count(String::isNotBlank),
                 item.report?.overallScore, item.updatedAt) }, error = error, notice = notice, isSubmitting = submitting,
            isPreparingQuestionBank = isPreparingQuestionBank, isMeetingCaptureActive = meetingActive)
    }

    override fun onCleared() { cancelRequest(); stopRecording(); super.onCleared() }
}
