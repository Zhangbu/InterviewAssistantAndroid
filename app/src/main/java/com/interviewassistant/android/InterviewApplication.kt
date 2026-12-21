package com.interviewassistant.android

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

class InterviewApplication : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    override fun onCreate() {
        super.onCreate()
        // Crash/force-stop can bypass ViewModel cleanup; remove only stale app-private temp WAVs.
        runCatching { MockInterviewVoiceAudioFiles.cleanupStale(cacheDir) }
    }

    internal val interviewSession by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))
            .get(InterviewViewModel::class.java)
    }

    internal val technicalVocabularyController by lazy {
        TechnicalVocabularyController.create(this)
    }

    internal val voiceprintController by lazy {
        VoiceprintController.create(this)
    }

    internal val historyController by lazy {
        InterviewHistoryController.create(this)
    }

    /** AI-17: local-only per-provider ASR benchmark metrics (never uploaded). */
    internal val asrMetricsTracker by lazy { AsrProviderMetricsTracker() }

    /** LIVE-11 local-only, explicit diagnostics (default OFF, bounded retention). */
    internal val liveDiagnostics by lazy {
        LiveDiagnosticsRecorder(
            java.io.File(filesDir, "live_diagnostics"),
            metricsTracker = asrMetricsTracker,
        )
    }

    internal val localKnowledgeController by lazy {
        LocalKnowledgeController.create(this)
    }

    /** AI-97..104: local-only wrong-question book; data never leaves the app-private directory. */
    internal val studyBookController by lazy {
        StudyBookController(StudyBookStore(this))
    }

    /** Local-only mastery for question-bank card browsing; separate from study book and history. */
    internal val questionBankCardController by lazy {
        QuestionBankCardController(QuestionBankCardStore(this))
    }
}

internal val Context.interviewSession: InterviewViewModel
    get() = (applicationContext as InterviewApplication).interviewSession
