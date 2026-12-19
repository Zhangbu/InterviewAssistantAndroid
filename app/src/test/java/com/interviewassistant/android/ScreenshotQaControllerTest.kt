package com.interviewassistant.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotQaControllerTest {
    private class FakeCall : ScreenshotQaCall {
        var canceled = false
            private set

        override fun cancel() {
            canceled = true
        }
    }

    private data class TextInvocation(
        val credentials: Credentials,
        val system: String,
        val question: String,
        val onToken: (String) -> Unit,
        val onDone: (String?) -> Unit,
        val call: FakeCall,
    )

    private data class VisionInvocation(
        val credentials: Credentials,
        val system: String,
        val prompt: String,
        val images: List<JdAiImage>,
        val onToken: (String) -> Unit,
        val onDone: (String?) -> Unit,
        val call: FakeCall,
    )

    private class Harness(
        var credentials: Credentials = ScreenshotQaControllerTest.visionCredentials(),
    ) {
        var localOcrHandler: suspend (List<ScreenshotQaImage>, (Int, Int) -> Unit) -> String =
            { images, _ -> "题目：${images.joinToString(",") { it.id }}" }
        var encoderHandler: suspend (List<ScreenshotQaImage>, (Int, Int) -> Unit) -> List<JdAiImage> =
            { images, onProgress ->
                onProgress(images.size, images.size)
                images.map { JdAiImage(it.id.toByteArray(), "image/jpeg") }
            }

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ocrCalls = mutableListOf<List<String>>()
        val encoderCalls = mutableListOf<List<String>>()
        val textInvocations = mutableListOf<TextInvocation>()
        val visionInvocations = mutableListOf<VisionInvocation>()

        val controller = ScreenshotQaController(
            scope = scope,
            postMain = { it() },
            credentials = { credentials },
            localOcr = { images, onProgress ->
                ocrCalls += images.map { it.id }
                localOcrHandler(images, onProgress)
            },
            visionEncoder = { images, onProgress ->
                encoderCalls += images.map { it.id }
                encoderHandler(images, onProgress)
            },
            textCall = { credentials, system, question, onToken, onDone ->
                FakeCall().also { call ->
                    textInvocations += TextInvocation(credentials, system, question, onToken, onDone, call)
                }
            },
            visionCall = { credentials, system, prompt, images, onToken, onDone ->
                FakeCall().also { call ->
                    visionInvocations += VisionInvocation(
                        credentials, system, prompt, images, onToken, onDone, call,
                    )
                }
            },
        )
    }

    private companion object {
        fun visionCredentials() = Credentials(
            deepSeekKey = "text-secret-key",
            model = DEFAULT_DEEPSEEK_MODEL,
            deepSeekSupportsImages = true,
        )
    }

    @Test
    fun imagesKeepSelectionOrderAndRejectMoreThanEightWithoutReplacingCurrentSelection() {
        val harness = Harness()
        val controller = harness.controller

        assertFalse(controller.setImages(emptyList()))
        assertTrue(controller.state.value.images.isEmpty())

        assertTrue(controller.setImages((1..8).map { "img-$it" }))
        controller.moveImage(0, 1)
        assertEquals(listOf("img-2", "img-1", "img-3", "img-4", "img-5", "img-6", "img-7", "img-8"),
            controller.state.value.images.map { it.id })
        controller.removeImage(1)
        assertEquals(listOf("img-2", "img-3", "img-4", "img-5", "img-6", "img-7", "img-8"),
            controller.state.value.images.map { it.id })

        assertFalse(controller.setImages((1..9).map { "too-many-$it" }))
        assertEquals(7, controller.state.value.images.size)
        assertTrue(controller.state.value.error.contains("最多选择 8 张"))

        controller.onSelectionCancelled()
        assertEquals(7, controller.state.value.images.size)
        assertTrue(controller.state.value.notice.contains("保留当前内容"))
    }

    @Test
    fun localOcrRunsInOrderUpdatesProgressAndNeverCallsNetwork() {
        val harness = Harness()
        val controller = harness.controller
        var progressDuringRun: Pair<Int, Int>? = null
        harness.localOcrHandler = { _, onProgress ->
            onProgress(1, 2)
            progressDuringRun = controller.state.value.progressDone to controller.state.value.progressTotal
            "  题面文字  "
        }

        assertTrue(controller.setImages(listOf("first", "second")))
        controller.setMode(ScreenshotQaMode.LOCAL_OCR)
        controller.recognizeWithLocalOcr()

        assertEquals(listOf(listOf("first", "second")), harness.ocrCalls)
        assertEquals(1 to 2, progressDuringRun)
        val state = controller.state.value
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("  题面文字  ", state.ocrText)
        assertEquals(1, state.progressDone)
        assertEquals(2, state.progressTotal)
        assertTrue(state.notice.contains("图片未上传"))
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.textInvocations.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())
    }

    @Test
    fun localOcrFailureAndBlankResultSurfaceRetryableErrorsAndKeepImages() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("first", "second")))

        harness.localOcrHandler = { _, _ -> throw IllegalStateException("decoder failed sk-secret123456789") }
        controller.recognizeWithLocalOcr()
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.ERROR, state.phase)
        assertTrue(state.error.contains("本机 OCR 识别失败"))
        assertFalse(state.error.contains("sk-secret123456789"))
        assertEquals(listOf("first", "second"), state.images.map { it.id })
        assertFalse(state.isBusy)
        assertTrue(state.canStartLocalOcr)

        harness.localOcrHandler = { _, _ -> "   \n " }
        controller.recognizeWithLocalOcr()
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.ERROR, state.phase)
        assertTrue(state.error.contains("没有识别到文字"))
        assertEquals(2, state.images.size)
    }

    @Test
    fun localOcrCancellationIgnoresLateResult() {
        val harness = Harness()
        val controller = harness.controller
        val gate = CompletableDeferred<String>()
        harness.localOcrHandler = { _, onProgress ->
            onProgress(1, 2)
            gate.await()
        }
        assertTrue(controller.setImages(listOf("first")))
        controller.recognizeWithLocalOcr()
        assertEquals(ScreenshotQaPhase.OCR_RUNNING, controller.state.value.phase)

        controller.cancelActive()
        val canceled = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, canceled.phase)
        assertFalse(canceled.isBusy)
        assertTrue(canceled.notice.contains("已保留图片"))
        assertEquals(1, canceled.images.size)

        gate.complete("迟到文字")
        val state = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertEquals("", state.ocrText)
    }

    @Test
    fun analyzeTextRequiresConfiguredTextProviderAndSendsFocusSpecificPromptWithoutImages() {
        val harness = Harness(Credentials(model = DEFAULT_DEEPSEEK_MODEL))
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("img-1")))
        controller.updateOcrText("SELECT * FROM users")
        controller.analyzeRecognizedText()
        assertTrue(controller.state.value.error.contains("文字 AI 服务商"))
        assertTrue(harness.textInvocations.isEmpty())

        harness.credentials = visionCredentials()
        controller.refreshProviders()
        controller.setFocus(ScreenshotQaFocus.SQL)
        controller.analyzeRecognizedText()

        val invocation = harness.textInvocations.single()
        assertTrue(invocation.system.contains("优化后的 SQL"))
        assertTrue(invocation.system.contains("用户已选择 SQL 方向"))
        assertTrue(invocation.question.contains("SELECT * FROM users"))
        assertTrue(invocation.question.contains("SQL"))
        assertEquals("DeepSeek · $DEFAULT_DEEPSEEK_MODEL", controller.state.value.providerLabel)
        assertEquals(ScreenshotQaPhase.TEXT_RUNNING, controller.state.value.phase)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        invocation.onToken("思路")
        invocation.onToken("：答案")
        assertEquals("思路：答案", controller.state.value.answer)
        invocation.onDone(null)
        val state = controller.state.value
        assertEquals(ScreenshotQaPhase.DONE, state.phase)
        assertEquals("思路：答案", state.answer)
        assertTrue(state.notice.contains("未上传图片"))
        assertTrue(harness.visionInvocations.isEmpty())
    }

    @Test
    fun focusSpecificPromptsCoverAlgorithmSqlCodeReviewAndArchitecture() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("img-1")))
        controller.updateOcrText("题目文字")

        controller.setFocus(ScreenshotQaFocus.ALGORITHM)
        controller.analyzeRecognizedText()
        val algorithm = harness.textInvocations.last()
        assertTrue(algorithm.system.contains("时间与空间复杂度"))
        assertTrue(algorithm.system.contains("用户已选择算法题方向"))

        controller.setFocus(ScreenshotQaFocus.SQL)
        controller.analyzeRecognizedText()
        assertTrue(harness.textInvocations.last().system.contains("索引建议"))

        controller.setFocus(ScreenshotQaFocus.CODE_REVIEW)
        controller.analyzeRecognizedText()
        assertTrue(harness.textInvocations.last().system.contains("代码审查"))
        assertTrue(harness.textInvocations.last().system.contains("严重程度"))

        controller.setFocus(ScreenshotQaFocus.ARCHITECTURE)
        controller.analyzeRecognizedText()
        assertTrue(harness.textInvocations.last().system.contains("架构图"))
        assertTrue(harness.textInvocations.last().system.contains("单点"))
    }

    @Test
    fun visionUnavailableBlocksBeforeEncodingOrNetwork() {
        val harness = Harness(Credentials(model = DEFAULT_DEEPSEEK_MODEL, deepSeekSupportsImages = true))
        val controller = harness.controller
        controller.recognizeWithLocalOcr()
        assertTrue(controller.state.value.error.contains("至少一张截图"))

        assertTrue(controller.setImages(listOf("img-1")))
        controller.requestVisionAnalysis()
        assertTrue(controller.state.value.error.contains("API Key"))
        assertNull(controller.state.value.pendingConsent)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        harness.credentials = Credentials(deepSeekKey = "key", model = DEFAULT_DEEPSEEK_MODEL)
        controller.refreshProviders()
        controller.requestVisionAnalysis()
        assertTrue(controller.state.value.error.contains("尚未确认支持图片输入"))
        assertTrue(harness.encoderCalls.isEmpty())

        val unsupported = ProviderProfile(
            id = "unsupported",
            name = "Unknown protocol",
            baseUrl = "https://vision.example/v1",
            apiKey = "key",
            models = listOf("vision-model"),
            selectedModel = "vision-model",
            protocol = ProviderProtocol.UNKNOWN,
            supportsImages = true,
        )
        harness.credentials = Credentials(
            providers = listOf(unsupported),
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = unsupported.id,
            visionProviderId = CUSTOM_PROVIDER_ID,
            visionCustomProviderId = unsupported.id,
            visionModel = "vision-model",
            visionSupportsImages = true,
        )
        controller.refreshProviders()
        controller.requestVisionAnalysis()
        assertTrue(controller.state.value.error.contains("协议不支持图片输入"))
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())
    }

    @Test
    fun visionAnalysisRequiresExplicitConfirmationAndSendsOnlyAfterConfirm() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("first", "second")))
        controller.setFocus(ScreenshotQaFocus.SQL)
        controller.requestVisionAnalysis()

        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.AWAITING_CONSENT, state.phase)
        val consent = state.pendingConsent
        assertNotNull(consent)
        consent!!
        assertEquals("DeepSeek · $DEFAULT_DEEPSEEK_MODEL", consent.providerLabel)
        assertEquals(2, consent.imageCount)
        assertEquals(listOf("first", "second"), consent.imageIds)
        assertEquals(ScreenshotQaFocus.SQL, consent.focus)
        assertTrue(consent.token.isNotBlank())
        assertFalse(consent.providerLabel.contains("text-secret-key"))
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.confirmUploadConsent("wrong-token")
        assertEquals(ScreenshotQaPhase.AWAITING_CONSENT, controller.state.value.phase)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.confirmUploadConsent(consent.token)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.VISION_RUNNING, state.phase)
        assertEquals(listOf(listOf("first", "second")), harness.encoderCalls)
        val invocation = harness.visionInvocations.single()
        assertEquals(listOf("first", "second"), invocation.images.map { String(it.bytes) })
        assertEquals("image/jpeg", invocation.images.first().mimeType)
        assertTrue(invocation.system.contains("资深技术面试辅导"))
        assertFalse(invocation.system.contains("岗位 JD 正文"))
        assertTrue(invocation.system.contains("用户已选择 SQL 方向"))
        assertTrue(invocation.prompt.contains("共 2 张"))
        assertTrue(invocation.prompt.contains("SQL"))
        assertEquals("text-secret-key", invocation.credentials.deepSeekKey)

        invocation.onToken("识别到 ")
        invocation.onToken("题目")
        assertEquals("识别到 题目", controller.state.value.answer)
        invocation.onDone(null)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.DONE, state.phase)
        assertEquals("识别到 题目", state.answer)
        assertTrue(state.notice.contains("DeepSeek · $DEFAULT_DEEPSEEK_MODEL"))
        assertFalse(state.toString().contains("text-secret-key"))
    }

    @Test
    fun visionEncoderReceivesImagesInCurrentOrderAfterReorder() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a", "b", "c")))
        controller.moveImage(2, -1)
        assertEquals(listOf("a", "c", "b"), controller.state.value.images.map { it.id })

        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        assertEquals(listOf("a", "c", "b"), harness.encoderCalls.single())
        assertEquals(listOf("a", "c", "b"), harness.visionInvocations.single().images.map { String(it.bytes) })
    }

    @Test
    fun cancellingConsentNeverEncodesOrSends() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("first", "second")))
        controller.requestVisionAnalysis()
        val token = controller.state.value.pendingConsent!!.token

        controller.cancelUploadConsent()
        val state = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertNull(state.pendingConsent)
        assertTrue(state.notice.contains("未发送"))
        assertEquals(2, state.images.size)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.confirmUploadConsent(token)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())
    }

    @Test
    fun changingImagesModeOrFocusInvalidatesPendingConsent() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a", "b")))

        controller.requestVisionAnalysis()
        val firstToken = controller.state.value.pendingConsent!!.token
        controller.moveImage(0, 1)
        assertNull(controller.state.value.pendingConsent)
        assertEquals(ScreenshotQaPhase.IDLE, controller.state.value.phase)
        controller.confirmUploadConsent(firstToken)
        assertTrue(harness.encoderCalls.isEmpty())

        controller.requestVisionAnalysis()
        val secondToken = controller.state.value.pendingConsent!!.token
        controller.setFocus(ScreenshotQaFocus.CODE_REVIEW)
        assertNull(controller.state.value.pendingConsent)
        controller.confirmUploadConsent(secondToken)
        assertTrue(harness.encoderCalls.isEmpty())

        controller.requestVisionAnalysis()
        val thirdToken = controller.state.value.pendingConsent!!.token
        controller.setMode(ScreenshotQaMode.LOCAL_OCR)
        assertNull(controller.state.value.pendingConsent)
        controller.confirmUploadConsent(thirdToken)
        assertTrue(harness.encoderCalls.isEmpty())

        controller.setMode(ScreenshotQaMode.VISION_MODEL)
        controller.requestVisionAnalysis()
        val fourthToken = controller.state.value.pendingConsent!!.token
        controller.removeImage(0)
        assertNull(controller.state.value.pendingConsent)
        controller.confirmUploadConsent(fourthToken)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())
    }

    @Test
    fun visionUploadRequiresFreshConsentForEveryRequest() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.requestVisionAnalysis()
        val first = controller.state.value.pendingConsent!!
        controller.confirmUploadConsent(first.token)
        harness.visionInvocations.single().onDone(null)
        assertEquals(ScreenshotQaPhase.DONE, controller.state.value.phase)
        assertEquals(1, harness.visionInvocations.size)

        controller.requestVisionAnalysis()
        assertEquals(ScreenshotQaPhase.AWAITING_CONSENT, controller.state.value.phase)
        val second = controller.state.value.pendingConsent!!
        assertNotEquals(first.token, second.token)
        assertEquals(1, harness.visionInvocations.size)
        controller.confirmUploadConsent(second.token)
        assertEquals(2, harness.visionInvocations.size)
    }

    @Test
    fun visionFailureKeepsPartialOutputAndSanitizesSecrets() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        val invocation = harness.visionInvocations.single()

        invocation.onToken("部分答案")
        invocation.onDone("upstream failed with Bearer abc.def and sk-supersecret123456")
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.ERROR, state.phase)
        assertEquals("部分答案", state.answer)
        assertFalse(state.error.contains("abc.def"))
        assertFalse(state.error.contains("sk-supersecret123456"))
        assertTrue(state.error.contains("[REDACTED]"))
        assertFalse(state.isBusy)
        assertTrue(state.canStartVision)

        harness.encoderHandler = { _, _ -> throw IllegalStateException("decode failed sk-leakkey123456") }
        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.ERROR, state.phase)
        assertTrue(state.error.contains("视觉分析失败"))
        assertFalse(state.error.contains("sk-leakkey123456"))
        assertEquals(1, state.images.size)
        assertEquals(1, harness.visionInvocations.size)
    }

    @Test
    fun textFailureKeepsPartialOutputAndSanitizesSecrets() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.updateOcrText("题目")
        controller.analyzeRecognizedText()
        val invocation = harness.textInvocations.single()
        invocation.onToken("部分")
        invocation.onDone("Bearer secret-token-value")
        val state = controller.state.value
        assertEquals(ScreenshotQaPhase.ERROR, state.phase)
        assertEquals("部分", state.answer)
        assertFalse(state.error.contains("secret-token-value"))
        assertTrue(state.error.contains("Bearer [REDACTED]"))
    }

    @Test
    fun cancellingActiveVisionRequestCancelsCallAndIgnoresLateCallbacks() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a", "b")))
        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        val first = harness.visionInvocations.single()
        first.onToken("部分")
        assertEquals("部分", controller.state.value.answer)

        controller.cancelActive()
        assertTrue(first.call.canceled)
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertEquals("部分", state.answer)
        assertTrue(state.notice.contains("已保留图片与已生成内容"))
        assertEquals(2, state.images.size)

        first.onToken("迟到")
        first.onDone(null)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertEquals("部分", state.answer)

        controller.requestVisionAnalysis()
        val secondConsent = controller.state.value.pendingConsent!!
        controller.confirmUploadConsent(secondConsent.token)
        assertEquals(2, harness.visionInvocations.size)
        first.onDone("late error")
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.VISION_RUNNING, state.phase)
        assertEquals("", state.answer)

        val second = harness.visionInvocations[1]
        second.onToken("新答案")
        second.onDone(null)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.DONE, state.phase)
        assertEquals("新答案", state.answer)
    }

    @Test
    fun cancellingDuringEncodingPreventsVisionCall() {
        val harness = Harness()
        val controller = harness.controller
        val gate = CompletableDeferred<String>()
        harness.encoderHandler = { _, onProgress ->
            onProgress(1, 2)
            gate.await()
            listOf(JdAiImage(byteArrayOf(1), "image/jpeg"))
        }
        assertTrue(controller.setImages(listOf("a")))
        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.VISION_RUNNING, state.phase)
        assertEquals(1, state.progressDone)
        assertEquals(2, state.progressTotal)

        controller.cancelActive()
        assertEquals(ScreenshotQaPhase.IDLE, controller.state.value.phase)
        gate.complete("late")
        assertTrue(harness.visionInvocations.isEmpty())
        assertEquals(ScreenshotQaPhase.IDLE, controller.state.value.phase)
    }

    @Test
    fun cancellingActiveTextRequestIgnoresLateCallbacks() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.updateOcrText("题目")
        controller.analyzeRecognizedText()
        val invocation = harness.textInvocations.single()
        invocation.onToken("部分")

        controller.cancelActive()
        assertTrue(invocation.call.canceled)
        assertEquals(ScreenshotQaPhase.OCR_READY, controller.state.value.phase)
        assertEquals("部分", controller.state.value.answer)
        invocation.onToken("迟到")
        invocation.onDone(null)
        assertEquals(ScreenshotQaPhase.OCR_READY, controller.state.value.phase)
        assertEquals("部分", controller.state.value.answer)
    }

    @Test
    fun clearAllCancelsActiveRequestAndResetsState() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.updateOcrText("题目")
        controller.analyzeRecognizedText()
        val invocation = harness.textInvocations.single()
        invocation.onToken("部分")

        controller.clearAll()
        assertTrue(invocation.call.canceled)
        val state = controller.state.value
        assertTrue(state.images.isEmpty())
        assertEquals("", state.answer)
        assertEquals("", state.ocrText)
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        invocation.onToken("迟到")
        assertEquals("", controller.state.value.answer)
    }
}
