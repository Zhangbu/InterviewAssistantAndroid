package com.interviewassistant.android

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope

internal class ScreenshotQaViewModel(
    application: Application,
    private val postMainOverride: ((() -> Unit) -> Unit)? = null,
) : AndroidViewModel(application) {
    /**
     * JVM entry point required by AndroidX [androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory].
     */
    constructor(application: Application) : this(application, null)

    internal var credentialsOverride: Credentials? = null
    internal var localOcrOverride: (suspend (List<Uri>, (Int, Int) -> Unit) -> String)? = null
    internal var visionEncoderOverride: (suspend (List<Uri>, (Int, Int) -> Unit) -> List<JdAiImage>)? = null
    internal var textCallOverride: (
        (Credentials, String, String, (String) -> Unit, (String?) -> Unit) -> ScreenshotQaCall
    )? = null
    internal var visionCallOverride: (
        (
            Credentials,
            ScreenshotQaVisionTarget,
            String,
            String,
            List<JdAiImage>,
            (String) -> Unit,
            (String?) -> Unit,
        ) -> ScreenshotQaCall
    )? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val postMain: (() -> Unit) -> Unit = postMainOverride ?: { block -> main.post(block) }
    private val uriById = mutableMapOf<String, Uri>()
    private var selectionSequence = 0L

    private fun currentCredentials(): Credentials = credentialsOverride ?: runCatching {
        CredentialStore(getApplication()).load()
    }.getOrDefault(Credentials())

    private val controller = ScreenshotQaController(
        scope = viewModelScope,
        postMain = postMain,
        credentials = ::currentCredentials,
        localOcr = { images, onProgress ->
            val uris = images.map { image ->
                uriById[image.id] ?: throw IllegalStateException("所选图片已失效，请重新选择")
            }
            localOcrOverride?.invoke(uris, onProgress)
                ?: LocalJdOcrEngine(getApplication<Application>().contentResolver).recognize(uris, onProgress)
        },
        visionEncoder = { images, onProgress ->
            val uris = images.map { image ->
                uriById[image.id] ?: throw IllegalStateException("所选图片已失效，请重新选择")
            }
            visionEncoderOverride?.invoke(uris, onProgress)
                ?: JdVisionImageEncoder(getApplication<Application>().contentResolver).encode(uris, onProgress)
        },
        textCall = { credentials, system, question, onToken, onDone ->
            textCallOverride?.invoke(credentials, system, question, onToken, onDone) ?: run {
                val call = InterviewNetwork.requestAnswer(
                    credentials = credentials,
                    system = system,
                    question = question,
                    purpose = AnswerPurpose.SCREENSHOT_QA,
                    onToken = onToken,
                    onDone = onDone,
                )
                ScreenshotQaCall { call.cancel() }
            }
        },
        visionCall = { credentials, target, system, prompt, images, onToken, onDone ->
            visionCallOverride?.invoke(credentials, target, system, prompt, images, onToken, onDone) ?: run {
                val provider = selectedVisionProvider(credentials)
                    ?: throw IllegalArgumentException("请先配置并选择视觉 AI 服务商和模型")
                val request = JdAiNetwork.buildVisionRequest(
                    credentials = credentials,
                    prompt = prompt,
                    images = images,
                    systemPrompt = system,
                    maxTokens = SCREENSHOT_QA_VISION_MAX_TOKENS,
                )
                if (request.url.toString() != target.endpoint ||
                    provider.model != target.model ||
                    provider.name != target.providerName ||
                    provider.protocol != target.protocol) {
                    throw IllegalStateException("视觉目标服务地址或模型与确认时不一致，已拒绝发送，请重新确认上传。")
                }
                val call = InterviewNetwork.requestJdVision(
                    request = request,
                    provider = provider,
                    onToken = onToken,
                    onDone = onDone,
                    timeoutSeconds = AnswerPurpose.SCREENSHOT_QA.timeoutSeconds,
                    cancelMessage = "请求已取消，已保留图片与已生成内容。",
                )
                ScreenshotQaCall { call.cancel() }
            }
        },
    )

    val state = controller.state

    fun refreshProviders() = controller.refreshProviders()

    fun onImagesPicked(uris: List<Uri>) {
        if (uris.isEmpty()) {
            controller.onSelectionCancelled()
            return
        }
        if (controller.state.value.isBusy) return
        val sequence = ++selectionSequence
        val ids = uris.mapIndexed { index, _ -> "pick-$sequence-$index" }
        if (controller.setImages(ids)) {
            uriById.clear()
            uris.forEachIndexed { index, uri -> uriById[ids[index]] = uri }
        }
    }

    fun moveImage(index: Int, direction: Int) = controller.moveImage(index, direction)
    fun removeImage(index: Int) = controller.removeImage(index)
    fun setMode(mode: ScreenshotQaMode) = controller.setMode(mode)
    fun setFocus(focus: ScreenshotQaFocus) = controller.setFocus(focus)
    fun updateOcrText(text: String) = controller.updateOcrText(text)
    fun recognizeWithLocalOcr() = controller.recognizeWithLocalOcr()
    fun analyzeRecognizedText() = controller.analyzeRecognizedText()
    fun requestVisionAnalysis() = controller.requestVisionAnalysis()
    fun confirmUploadConsent() = controller.confirmUploadConsent()
    fun cancelUploadConsent() = controller.cancelUploadConsent()
    fun cancelActive() = controller.cancelActive()
    fun onPageLeft() = controller.onPageLeft()
    fun onHostStopped() = controller.onHostStopped()

    fun clearAll() {
        controller.clearAll()
        uriById.clear()
    }

    override fun onCleared() {
        controller.dispose()
        super.onCleared()
    }
}
