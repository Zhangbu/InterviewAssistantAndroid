package com.interviewassistant.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

internal fun interface ScreenshotQaCall {
    fun cancel()
}

/**
 * State machine for Screenshot Q&A. It is deliberately free of Android UI/logging dependencies
 * so upload consent, ordering, cancellation and late-callback behaviour can be unit tested.
 */
internal class ScreenshotQaController(
    private val scope: CoroutineScope,
    private val postMain: (() -> Unit) -> Unit,
    private val credentials: () -> Credentials,
    private val localOcr: suspend (images: List<ScreenshotQaImage>, onProgress: (Int, Int) -> Unit) -> String,
    private val visionEncoder: suspend (images: List<ScreenshotQaImage>, onProgress: (Int, Int) -> Unit) -> List<JdAiImage>,
    private val textCall: (
        credentials: Credentials,
        system: String,
        question: String,
        onToken: (String) -> Unit,
        onDone: (String?) -> Unit,
    ) -> ScreenshotQaCall,
    private val visionCall: (
        credentials: Credentials,
        target: ScreenshotQaVisionTarget,
        system: String,
        prompt: String,
        images: List<JdAiImage>,
        onToken: (String) -> Unit,
        onDone: (String?) -> Unit,
    ) -> ScreenshotQaCall,
) {
    private val mutable = MutableStateFlow(ScreenshotQaUiState())
    val state: StateFlow<ScreenshotQaUiState> = mutable.asStateFlow()

    private var activeJob: Job? = null
    private var activeCall: ScreenshotQaCall? = null
    private var requestId = 0L
    private var consentTokenCounter = 0L

    init {
        refreshProviders()
    }

    fun refreshProviders() {
        val secrets = credentials()
        val current = mutable.value
        val pending = current.pendingConsent
        val target = runCatching { screenshotQaVisionTarget(secrets) }.getOrNull()
        val consentStillValid = pending == null || (target != null && target.matches(pending))
        mutable.value = current.copy(
            textProviderLabel = selectedTextModelLabel(secrets).orEmpty(),
            visionProviderLabel = selectedVisionModelLabel(secrets).orEmpty(),
            visionUnavailableReason = jdImageVisionUnavailableReason(secrets),
            phase = if (!consentStillValid && current.phase == ScreenshotQaPhase.AWAITING_CONSENT) {
                if (current.ocrText.isNotBlank()) ScreenshotQaPhase.OCR_READY else ScreenshotQaPhase.IDLE
            } else {
                current.phase
            },
            pendingConsent = if (consentStillValid) current.pendingConsent else null,
            approvedConsentFingerprint = if (consentStillValid) current.approvedConsentFingerprint else null,
            error = if (!consentStillValid) {
                "视觉模型或目标服务地址已变更，请重新点击识题并确认上传。"
            } else {
                current.error
            },
            notice = if (!consentStillValid) "" else current.notice,
        )
    }

    fun onSelectionCancelled() {
        val current = mutable.value
        if (current.isBusy) return
        mutable.value = current.copy(notice = "未选择图片，已保留当前内容。", error = "")
    }

    fun setImages(ids: List<String>): Boolean {
        val current = mutable.value
        if (current.isBusy) return false
        if (ids.isEmpty()) return false
        if (ids.size > SCREENSHOT_QA_MAX_IMAGES) {
            mutable.value = current.copy(error = "一次最多选择 $SCREENSHOT_QA_MAX_IMAGES 张图片，请重新选择。", notice = "")
            return false
        }
        mutable.value = current.copy(
            images = ids.map(::ScreenshotQaImage),
            phase = ScreenshotQaPhase.IDLE,
            ocrText = "",
            answer = "",
            error = "",
            notice = "",
            providerLabel = "",
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
        return true
    }

    fun moveImage(index: Int, direction: Int) {
        val current = mutable.value
        if (current.isBusy) return
        val destination = index + direction
        if (index !in current.images.indices || destination !in current.images.indices) return
        val reordered = current.images.toMutableList().apply { add(destination, removeAt(index)) }
        mutable.value = current.copy(
            images = reordered,
            phase = ScreenshotQaPhase.IDLE,
            ocrText = "",
            answer = "",
            error = "",
            notice = "图片顺序已更新，请重新识题。",
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
    }

    fun removeImage(index: Int) {
        val current = mutable.value
        if (current.isBusy || index !in current.images.indices) return
        val remaining = current.images.toMutableList().apply { removeAt(index) }
        mutable.value = current.copy(
            images = remaining,
            phase = ScreenshotQaPhase.IDLE,
            ocrText = "",
            answer = "",
            error = "",
            notice = if (remaining.isEmpty()) "已移除全部图片。" else "已移除图片，请重新识题。",
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
    }

    fun setMode(mode: ScreenshotQaMode) {
        val current = mutable.value
        if (current.isBusy || current.mode == mode) return
        mutable.value = current.copy(
            mode = mode,
            phase = if (mode == ScreenshotQaMode.LOCAL_OCR && current.ocrText.isNotBlank()) {
                ScreenshotQaPhase.OCR_READY
            } else {
                ScreenshotQaPhase.IDLE
            },
            answer = "",
            error = "",
            notice = "",
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
    }

    fun setFocus(focus: ScreenshotQaFocus) {
        val current = mutable.value
        if (current.isBusy || current.focus == focus) return
        mutable.value = current.copy(
            focus = focus,
            phase = when {
                current.mode == ScreenshotQaMode.LOCAL_OCR && current.ocrText.isNotBlank() -> ScreenshotQaPhase.OCR_READY
                current.phase == ScreenshotQaPhase.AWAITING_CONSENT -> ScreenshotQaPhase.IDLE
                else -> current.phase
            },
            answer = "",
            error = "",
            notice = "",
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
    }

    fun updateOcrText(text: String) {
        val current = mutable.value
        if (current.isBusy) return
        val changed = text != current.ocrText
        val charCount = text.trim().length
        mutable.value = current.copy(
            ocrText = text,
            phase = if (text.isBlank()) ScreenshotQaPhase.IDLE else ScreenshotQaPhase.OCR_READY,
            answer = if (changed) "" else current.answer,
            error = if (charCount > SCREENSHOT_QA_MAX_TEXT_CHARS) {
                screenshotQaTextTooLongMessage(charCount)
            } else {
                ""
            },
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
    }

    fun recognizeWithLocalOcr() {
        val current = mutable.value
        if (current.isBusy) return
        if (current.images.isEmpty()) {
            mutable.value = current.copy(error = "请先从相册选择至少一张截图。", notice = "")
            return
        }
        val id = ++requestId
        val images = current.images
        mutable.value = current.copy(
            phase = ScreenshotQaPhase.OCR_RUNNING,
            ocrText = "",
            answer = "",
            error = "",
            notice = "",
            providerLabel = "",
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
        activeJob = scope.launch {
            try {
                val text = localOcr(images) { done, total ->
                    postMain {
                        if (id == requestId && mutable.value.phase == ScreenshotQaPhase.OCR_RUNNING) {
                            mutable.value = mutable.value.copy(progressDone = done, progressTotal = total)
                        }
                    }
                }
                postMain {
                    if (id == requestId && mutable.value.phase == ScreenshotQaPhase.OCR_RUNNING) {
                        activeJob = null
                        if (text.isBlank()) {
                            mutable.value = mutable.value.copy(
                                phase = ScreenshotQaPhase.ERROR,
                                error = "没有识别到文字，请重新选择清晰、完整的截图。",
                            )
                        } else {
                            val charCount = text.trim().length
                            mutable.value = mutable.value.copy(
                                phase = ScreenshotQaPhase.OCR_READY,
                                ocrText = text,
                                notice = "本机 OCR 识题完成，图片未上传。可校对文字后开始分析。",
                                error = if (charCount > SCREENSHOT_QA_MAX_TEXT_CHARS) {
                                    screenshotQaTextTooLongMessage(charCount)
                                } else {
                                    ""
                                },
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                postMain {
                    if (id == requestId && mutable.value.phase == ScreenshotQaPhase.OCR_RUNNING) {
                        activeJob = null
                        mutable.value = mutable.value.copy(
                            phase = ScreenshotQaPhase.ERROR,
                            error = "本机 OCR 识别失败：${screenshotQaSafeErrorMessage(error)}",
                        )
                    }
                }
            }
        }
    }

    fun analyzeRecognizedText() {
        val current = mutable.value
        if (current.isBusy) return
        if (current.ocrText.isBlank()) {
            mutable.value = current.copy(error = "请先完成本机 OCR 识题，或输入题目文字。", notice = "")
            return
        }
        val charCount = current.ocrText.trim().length
        if (charCount > SCREENSHOT_QA_MAX_TEXT_CHARS) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.OCR_READY,
                error = screenshotQaTextTooLongMessage(charCount),
                notice = "",
            )
            return
        }
        val secrets = credentials()
        if (selectedTextProvider(secrets) == null) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.OCR_READY,
                error = "请先配置并选择文字 AI 服务商和模型，再开始分析。",
                notice = "",
            )
            return
        }
        val providerLabel = selectedTextModelLabel(secrets).orEmpty().ifBlank { "文字模型" }
        val focus = effectiveScreenshotQaFocus(current.focus, current.ocrText)
        val system = screenshotQaSystemPrompt(focus)
        val user = screenshotQaTextUserPrompt(focus, current.ocrText, current.images.size)
        val id = ++requestId
        val output = StringBuilder()
        mutable.value = current.copy(
            phase = ScreenshotQaPhase.TEXT_RUNNING,
            answer = "",
            error = "",
            notice = "",
            providerLabel = providerLabel,
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
        try {
            val call = textCall(
                secrets,
                system,
                user,
                { token ->
                    postMain {
                        if (id == requestId && mutable.value.phase == ScreenshotQaPhase.TEXT_RUNNING) {
                            output.append(token)
                            mutable.value = mutable.value.copy(answer = output.toString())
                        }
                    }
                },
                { error ->
                    postMain {
                        if (id == requestId && mutable.value.phase == ScreenshotQaPhase.TEXT_RUNNING) {
                            activeCall = null
                            val text = output.toString()
                            if (error == null) {
                                mutable.value = mutable.value.copy(
                                    phase = ScreenshotQaPhase.DONE,
                                    answer = text,
                                    notice = "分析完成。本次仅发送了识别文字，未上传图片。",
                                )
                            } else {
                                mutable.value = mutable.value.copy(
                                    phase = ScreenshotQaPhase.ERROR,
                                    answer = text,
                                    error = screenshotQaSafeErrorText(error).ifBlank { "分析失败，请稍后重试。" },
                                )
                            }
                        }
                    }
                },
            )
            if (id == requestId && mutable.value.phase == ScreenshotQaPhase.TEXT_RUNNING) {
                activeCall = call
            } else {
                runCatching { call.cancel() }
            }
        } catch (error: Exception) {
            mutable.value = mutable.value.copy(
                phase = ScreenshotQaPhase.ERROR,
                error = "分析请求配置失败：${screenshotQaSafeErrorMessage(error)}",
            )
        }
    }

    /**
     * First tap only prepares an upload consent prompt. The vision request is never created or
     * sent until [confirmUploadConsent] approves the exact provider/model/image/order fingerprint.
     */
    fun requestVisionAnalysis() {
        val current = mutable.value
        if (current.isBusy) return
        if (current.images.isEmpty()) {
            mutable.value = current.copy(error = "请先从相册选择至少一张截图。", notice = "")
            return
        }
        val secrets = credentials()
        val unavailable = jdImageVisionUnavailableReason(secrets)
        if (unavailable != null) {
            mutable.value = current.copy(
                phase = if (current.answer.isNotBlank()) current.phase else ScreenshotQaPhase.IDLE,
                error = screenshotQaVisionUnavailableMessage(unavailable),
                notice = "",
                pendingConsent = null,
                approvedConsentFingerprint = null,
            )
            return
        }
        val target = try {
            screenshotQaVisionTarget(secrets)
        } catch (error: Exception) {
            mutable.value = current.copy(
                phase = if (current.answer.isNotBlank()) current.phase else ScreenshotQaPhase.IDLE,
                error = "视觉服务地址配置无效：${screenshotQaSafeErrorMessage(error)}",
                notice = "",
                pendingConsent = null,
                approvedConsentFingerprint = null,
            )
            return
        }
        if (target == null) {
            mutable.value = current.copy(
                phase = if (current.answer.isNotBlank()) current.phase else ScreenshotQaPhase.IDLE,
                error = "请先在模型配置中配置并选择视觉 AI 服务商和模型，或改用本机 OCR 识题。",
                notice = "",
                pendingConsent = null,
                approvedConsentFingerprint = null,
            )
            return
        }
        val consent = screenshotQaUploadConsent(
            target = target,
            focus = current.focus,
            images = current.images,
            token = "consent-${++consentTokenCounter}",
        )
        // Every vision upload requires a fresh explicit confirmation for this exact
        // provider/model/endpoint/focus/image-order fingerprint. Nothing is encoded before confirm.
        mutable.value = current.copy(
            mode = ScreenshotQaMode.VISION_MODEL,
            phase = ScreenshotQaPhase.AWAITING_CONSENT,
            error = "",
            notice = "",
            providerLabel = target.label,
            pendingConsent = consent,
            approvedConsentFingerprint = null,
        )
    }

    fun confirmUploadConsent(token: String? = null) {
        val current = mutable.value
        val pending = current.pendingConsent ?: return
        if (current.isBusy) return
        if (token != null && token != pending.token) return
        if (current.mode != ScreenshotQaMode.VISION_MODEL ||
            current.focus != pending.focus ||
            current.images.map { it.id } != pending.imageIds) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = "图片、顺序或题型已变化，请重新确认上传。",
            )
            return
        }
        val secrets = credentials()
        val unavailable = jdImageVisionUnavailableReason(secrets)
        if (unavailable != null) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = screenshotQaVisionUnavailableMessage(unavailable),
            )
            return
        }
        val target = try {
            screenshotQaVisionTarget(secrets)
        } catch (error: Exception) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = "视觉服务地址配置无效：${screenshotQaSafeErrorMessage(error)}",
            )
            return
        }
        if (target == null || !target.matches(pending)) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = "视觉模型或目标服务地址已变更，请重新点击识题并确认上传。",
            )
            return
        }
        mutable.value = current.copy(
            pendingConsent = null,
            approvedConsentFingerprint = pending.fingerprint,
            error = "",
            notice = "",
        )
        startVisionAnalysis(secrets, target, pending)
    }

    fun cancelUploadConsent() {
        val current = mutable.value
        if (current.pendingConsent == null || current.isBusy) return
        mutable.value = current.copy(
            phase = if (current.ocrText.isNotBlank()) ScreenshotQaPhase.OCR_READY else ScreenshotQaPhase.IDLE,
            pendingConsent = null,
            approvedConsentFingerprint = null,
            notice = "已取消上传，截图未发送。",
            error = "",
        )
    }

    private fun startVisionAnalysis(
        secrets: Credentials,
        target: ScreenshotQaVisionTarget,
        consent: ScreenshotQaUploadConsent,
    ) {
        val current = mutable.value
        if (current.approvedConsentFingerprint != consent.fingerprint) return
        if (current.mode != ScreenshotQaMode.VISION_MODEL ||
            current.focus != consent.focus ||
            current.images.map { it.id } != consent.imageIds
        ) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = "图片、顺序或题型已变化，请重新确认上传。",
            )
            return
        }
        val currentTarget = try {
            screenshotQaVisionTarget(secrets)
        } catch (_: Exception) {
            null
        }
        if (jdImageVisionUnavailableReason(secrets) != null ||
            currentTarget == null ||
            currentTarget != target ||
            !currentTarget.matches(consent)) {
            mutable.value = current.copy(
                phase = ScreenshotQaPhase.IDLE,
                pendingConsent = null,
                approvedConsentFingerprint = null,
                error = "视觉模型或目标服务地址已变更，请重新点击识题并确认上传。",
            )
            return
        }
        val id = ++requestId
        val images = current.images
        val focus = current.focus
        val output = StringBuilder()
        mutable.value = current.copy(
            phase = ScreenshotQaPhase.VISION_RUNNING,
            answer = "",
            error = "",
            notice = "",
            providerLabel = consent.providerLabel,
            progressDone = 0,
            progressTotal = 0,
            pendingConsent = null,
            approvedConsentFingerprint = null,
        )
        activeJob = scope.launch {
            try {
                val payload = visionEncoder(images) { done, total ->
                    postMain {
                        if (id == requestId && mutable.value.phase == ScreenshotQaPhase.VISION_RUNNING) {
                            mutable.value = mutable.value.copy(progressDone = done, progressTotal = total)
                        }
                    }
                }
                coroutineContext.ensureActive()
                if (id != requestId || mutable.value.phase != ScreenshotQaPhase.VISION_RUNNING) return@launch
                val system = screenshotQaSystemPrompt(focus)
                val prompt = screenshotQaVisionPrompt(focus, images.size)
                val call = visionCall(
                    secrets,
                    target,
                    system,
                    prompt,
                    payload,
                    { token ->
                        postMain {
                            if (id == requestId && mutable.value.phase == ScreenshotQaPhase.VISION_RUNNING) {
                                output.append(token)
                                mutable.value = mutable.value.copy(answer = output.toString())
                            }
                        }
                    },
                    { error ->
                        postMain {
                            if (id == requestId && mutable.value.phase == ScreenshotQaPhase.VISION_RUNNING) {
                                activeCall = null
                                val text = output.toString()
                                if (error == null) {
                                    mutable.value = mutable.value.copy(
                                        phase = ScreenshotQaPhase.DONE,
                                        answer = text,
                                        notice = "视觉模型分析完成。截图已按确认发送至 ${consent.providerLabel}（${consent.endpoint}）。",
                                    )
                                } else {
                                    mutable.value = mutable.value.copy(
                                        phase = ScreenshotQaPhase.ERROR,
                                        answer = text,
                                        error = screenshotQaSafeErrorText(error).ifBlank { "视觉模型分析失败，请稍后重试。" },
                                    )
                                }
                            }
                        }
                    },
                )
                if (id == requestId && mutable.value.phase == ScreenshotQaPhase.VISION_RUNNING) {
                    activeCall = call
                } else {
                    runCatching { call.cancel() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                postMain {
                    if (id == requestId && mutable.value.phase == ScreenshotQaPhase.VISION_RUNNING) {
                        activeJob = null
                        mutable.value = mutable.value.copy(
                            phase = ScreenshotQaPhase.ERROR,
                            error = "视觉分析失败：${screenshotQaSafeErrorMessage(error)}",
                        )
                    }
                }
            }
        }
    }

    fun cancelActive() {
        val current = mutable.value
        if (!current.isBusy && current.pendingConsent == null && current.approvedConsentFingerprint == null) return
        cancelWorkAndInvalidateConsent()
    }

    /**
     * Leaving the screenshot Q&A page or navigating to model settings cancels active OCR/network
     * work, invalidates pending and already-approved upload consent, and bumps the request id so
     * late callbacks can never restore a result. Images and editable OCR drafts are preserved.
     */
    fun onPageLeft() {
        cancelWorkAndInvalidateConsent()
    }

    /**
     * Host background/stop (including launching the system photo picker) cancels active OCR or
     * network work and invalidates upload consent while keeping images and OCR drafts intact.
     */
    fun onHostStopped() {
        cancelWorkAndInvalidateConsent()
    }

    private fun cancelWorkAndInvalidateConsent() {
        val current = mutable.value
        val wasBusy = current.isBusy
        val hadPendingConsent = current.pendingConsent != null
        val hadApprovedConsent = current.approvedConsentFingerprint != null
        val hadConsent = hadPendingConsent || hadApprovedConsent
        requestId += 1
        activeJob?.cancel()
        activeJob = null
        activeCall?.cancel()
        activeCall = null
        val nextPhase = when {
            wasBusy || current.phase == ScreenshotQaPhase.AWAITING_CONSENT ->
                if (current.ocrText.isNotBlank()) ScreenshotQaPhase.OCR_READY else ScreenshotQaPhase.IDLE
            else -> current.phase
        }
        val nextNotice = when {
            wasBusy && hadConsent -> "已取消当前请求并作废上传授权，已保留图片与已生成内容。"
            wasBusy -> "已取消当前请求，已保留图片与已生成内容。"
            hadPendingConsent -> "已取消上传，截图未发送。"
            hadApprovedConsent -> "已作废上传授权，截图未发送。"
            else -> current.notice
        }
        mutable.value = current.copy(
            phase = nextPhase,
            pendingConsent = null,
            approvedConsentFingerprint = null,
            notice = nextNotice,
            error = if (wasBusy || hadConsent) "" else current.error,
        )
    }

    fun clearAll() {
        if (mutable.value.isBusy) {
            requestId += 1
            activeJob?.cancel()
            activeJob = null
            activeCall?.cancel()
            activeCall = null
        }
        val current = mutable.value
        val secrets = credentials()
        mutable.value = ScreenshotQaUiState(
            mode = current.mode,
            focus = current.focus,
            textProviderLabel = selectedTextModelLabel(secrets).orEmpty(),
            visionProviderLabel = selectedVisionModelLabel(secrets).orEmpty(),
            visionUnavailableReason = jdImageVisionUnavailableReason(secrets),
        )
    }

    fun dispose() {
        requestId += 1
        activeJob?.cancel()
        activeJob = null
        activeCall?.cancel()
        activeCall = null
        val current = mutable.value
        mutable.value = current.copy(pendingConsent = null, approvedConsentFingerprint = null)
    }
}
