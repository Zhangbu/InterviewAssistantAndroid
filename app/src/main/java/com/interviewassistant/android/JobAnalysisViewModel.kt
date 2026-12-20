package com.interviewassistant.android

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import java.util.Locale

internal class JobAnalysisViewModel(application: Application) : AndroidViewModel(application) {
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private val controller = JobAnalysisController(
        postMain = { block -> main.post(block) },
        repository = JobAnalysisStore(application),
        credentials = {
            runCatching { CredentialStore(application).load() }.getOrDefault(Credentials())
        },
        textProviderLabel = { secrets -> selectedTextModelLabel(secrets).orEmpty() },
        textCall = { credentials, system, prompt, onToken, onDone ->
            val call = InterviewNetwork.requestAnswer(
                credentials = credentials,
                system = system,
                question = prompt,
                purpose = AnswerPurpose.JOB_ANALYSIS,
                onToken = onToken,
                onDone = onDone,
            )
            JobAnalysisCall { call.cancel() }
        },
        preferredChinese = {
            runCatching {
                when (AppLocale.load(application)) {
                    AppLanguage.ZH_CN -> true
                    AppLanguage.EN -> false
                    AppLanguage.SYSTEM -> Locale.getDefault().language.lowercase(Locale.ROOT).startsWith("zh")
                }
            }.getOrDefault(Locale.getDefault().language.lowercase(Locale.ROOT).startsWith("zh"))
        },
    )

    val state = controller.state

    fun refreshProviders() = controller.refreshProviders()
    fun syncSources(resumeName: String, resumeText: String, projects: List<ProjectDocument>) =
        controller.syncSources(resumeName, resumeText, projects)
    fun selectJob(id: String) = controller.selectJob(id)
    fun setTab(tab: JobAnalysisTab) = controller.setTab(tab)
    fun createJob(): String? = controller.createJob()
    fun deleteJob(id: String) = controller.deleteJob(id)
    fun updateTitle(title: String) = controller.updateTitle(title)
    fun updateCompany(profile: CompanyProfile) = controller.updateCompany(profile)
    fun updateJd(text: String) = controller.updateJd(text)
    fun updateStage(stage: JobStage) = controller.updateStage(stage)
    fun updateNotes(text: String) = controller.updateNotes(text)
    fun clearSection(section: JobAnalysisSection) = controller.clearSection(section)
    fun analyzeLocal(section: JobAnalysisSection) = controller.analyzeLocal(section)
    fun analyzeWithAi(section: JobAnalysisSection) = controller.analyzeWithAi(section)
    fun cancelActive() = controller.cancelActive()
    fun onPageLeft() = controller.onPageLeft()
    fun onHostStopped() = controller.onHostStopped()
    fun resetStorage() = controller.resetStorage()

    override fun onCleared() {
        controller.dispose()
        super.onCleared()
    }
}
