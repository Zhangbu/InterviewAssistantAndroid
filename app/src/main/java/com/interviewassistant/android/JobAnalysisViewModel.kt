package com.interviewassistant.android

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Request
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class JobAnalysisViewModel(application: Application) : AndroidViewModel(application) {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val sourceFetcher by lazy { JobSourceFetcher(OkHttpKnowledgeHttpClient()) }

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
        sourceFetch = { url, onResult ->
            val job = viewModelScope.launch {
                val result = try {
                    sourceFetcher.fetch(url)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    JobSourceFetchResult.Failure(JobSourceFetchFailure.NETWORK)
                }
                onResult(result)
            }
            JobAnalysisCall { job.cancel() }
        },
        screenshotCall = { credentials, images, zh, onToken, onDone ->
            val job = viewModelScope.launch {
                try {
                    val uris = images.map { Uri.parse(it.ref) }
                    when (jobAutoFillScreenshotRoute(credentials)) {
                        JobAutoFillScreenshotRoute.VISION -> {
                            val payload = JdVisionImageEncoder(getApplication<Application>().contentResolver)
                                .encode(uris) { _, _ -> }
                            val provider = selectedVisionProvider(credentials)
                                ?: throw IllegalArgumentException("Vision provider is not configured")
                            val request = JdAiNetwork.buildVisionRequest(
                                credentials = credentials,
                                prompt = jobAutoFillVisionUserPrompt(zh),
                                images = payload,
                                systemPrompt = jobAutoFillVisionSystemPrompt(zh),
                                maxTokens = 4_096,
                            )
                            val error = awaitVisionRequest(request, provider, onToken)
                            onDone(error)
                        }
                        JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT -> {
                            val ocrText = LocalJdOcrEngine(getApplication<Application>().contentResolver)
                                .recognize(uris) { _, _ -> }
                            if (ocrText.isBlank()) {
                                onDone(
                                    if (zh) "没有识别到文字，请重新选择清晰、未遮挡的截图。"
                                    else "No text was recognized. Choose clear, unobstructed screenshots and try again.",
                                )
                                return@launch
                            }
                            val system = jobAutoFillSystemPrompt(zh, JobAutoFillSource.SCREENSHOT)
                            val prompt = jobAutoFillTextUserPrompt(ocrText, "", zh)
                            val error = awaitAnswerText(
                                credentials,
                                system,
                                prompt,
                                AnswerPurpose.JOB_ANALYSIS,
                                onToken,
                            )
                            onDone(error)
                        }
                        JobAutoFillScreenshotRoute.NONE -> onDone(
                            if (zh) "请先配置视觉模型，或配置文本模型以便在本机离线 OCR 后提取岗位信息。"
                            else "Configure a vision model, or configure a text model so local offline OCR can extract the job details.",
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    onDone(error.message?.takeIf(String::isNotBlank))
                }
            }
            JobAnalysisCall { job.cancel() }
        },
        screenshotRoute = { secrets -> jobAutoFillScreenshotRoute(secrets) },
        screenshotProviderLabel = { secrets, route ->
            when (route) {
                JobAutoFillScreenshotRoute.VISION -> selectedVisionModelLabel(secrets).orEmpty()
                JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT -> selectedTextModelLabel(secrets).orEmpty()
                JobAutoFillScreenshotRoute.NONE -> ""
            }
        },
    )

    private suspend fun awaitAnswerText(
        credentials: Credentials,
        system: String,
        prompt: String,
        purpose: AnswerPurpose,
        onToken: (String) -> Unit,
    ): String? = suspendCancellableCoroutine { continuation ->
        val call = try {
            InterviewNetwork.requestAnswer(
                credentials = credentials,
                system = system,
                question = prompt,
                purpose = purpose,
                onToken = { chunk -> if (continuation.isActive) onToken(chunk) },
                onDone = { error -> if (continuation.isActive) continuation.resume(error) },
            )
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
            return@suspendCancellableCoroutine
        }
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
    }

    private suspend fun awaitVisionRequest(
        request: Request,
        provider: TextProvider,
        onToken: (String) -> Unit,
    ): String? = suspendCancellableCoroutine { continuation ->
        val call = try {
            InterviewNetwork.requestJdVision(
                request = request,
                provider = provider,
                onToken = { piece -> if (continuation.isActive) onToken(piece) },
                onDone = { error -> if (continuation.isActive) continuation.resume(error) },
                timeoutSeconds = 120,
            )
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
            return@suspendCancellableCoroutine
        }
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
    }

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
    fun startUrlAutoFill(url: String) = controller.startUrlAutoFill(url)
    fun startScreenshotAutoFill(images: List<JobAutoFillImage>) = controller.startScreenshotAutoFill(images)
    fun cancelActive() = controller.cancelActive()
    fun onPageLeft() = controller.onPageLeft()
    fun onHostStopped() = controller.onHostStopped()
    fun resetStorage() = controller.resetStorage()

    override fun onCleared() {
        controller.dispose()
        super.onCleared()
    }
}
