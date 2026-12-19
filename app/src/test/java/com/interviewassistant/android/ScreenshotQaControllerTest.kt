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
        val target: ScreenshotQaVisionTarget,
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
            visionCall = { credentials, target, system, prompt, images, onToken, onDone ->
                FakeCall().also { call ->
                    visionInvocations += VisionInvocation(
                        credentials, target, system, prompt, images, onToken, onDone, call,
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

        fun visionProfile(
            id: String,
            name: String = "Acme Vision",
            baseUrl: String = "https://a.example/v1",
            model: String = "vision-1",
        ) = ProviderProfile(
            id = id,
            name = name,
            baseUrl = baseUrl,
            apiKey = "vision-secret-key",
            models = listOf(model),
            selectedModel = model,
            protocol = ProviderProtocol.OPENAI_COMPATIBLE,
            supportsImages = true,
        )

        fun customVisionCredentials(
            profile: ProviderProfile,
            vararg extraProfiles: ProviderProfile,
        ) = Credentials(
            providers = listOf(profile) + extraProfiles,
            activeProviderId = CUSTOM_PROVIDER_ID,
            activeCustomProviderId = profile.id,
            visionProviderId = CUSTOM_PROVIDER_ID,
            visionCustomProviderId = profile.id,
            visionModel = profile.selectedModel,
            visionSupportsImages = true,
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
        algorithm.onDone(null)

        controller.setFocus(ScreenshotQaFocus.SQL)
        controller.analyzeRecognizedText()
        val sql = harness.textInvocations.last()
        assertTrue(sql.system.contains("索引与执行计划"))
        assertTrue(sql.system.contains("用户已选择 SQL 方向"))
        sql.onDone(null)

        controller.setFocus(ScreenshotQaFocus.CODE_REVIEW)
        controller.analyzeRecognizedText()
        val review = harness.textInvocations.last()
        assertTrue(review.system.contains("代码审查"))
        assertTrue(review.system.contains("严重程度"))
        assertTrue(review.system.contains("用户已选择代码审查方向"))
        review.onDone(null)

        controller.setFocus(ScreenshotQaFocus.ARCHITECTURE)
        controller.analyzeRecognizedText()
        val architecture = harness.textInvocations.last()
        assertTrue(architecture.system.contains("架构图"))
        assertTrue(architecture.system.contains("风险与对策"))
        assertTrue(architecture.system.contains("用户已选择架构图方向"))
        assertEquals(4, harness.textInvocations.size)
    }

    @Test
    fun ocrAndVisionPromptsBothRequireConciseDirectAnswersWithMultiQuestionAndCodeRules() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("first", "second")))
        controller.updateOcrText("1. 什么是消息队列？\n2. 手写二分查找")

        controller.analyzeRecognizedText()
        val textInvocation = harness.textInvocations.single()
        listOf(
            "直接给关键结论",
            "可口述",
            "不要复述题目",
            "不要输出“识题结果”“识别与校对”",
            "多题必须逐题回答",
            "不得只答第一题或遗漏题目",
            "完整可复制",
            "不机械截字",
            "不要使用 Markdown 标题",
        ).forEach { rule -> assertTrue("OCR system prompt missing: $rule", textInvocation.system.contains(rule)) }
        assertTrue(textInvocation.question.contains("不要复述上述题目文字"))
        assertTrue(textInvocation.question.contains("多题按题号逐题作答"))
        assertTrue(textInvocation.question.contains("不要输出识题、校对或“识题结果”段落"))
        assertFalse(textInvocation.question.contains("请先校对 OCR 文本中的明显错误"))
        textInvocation.onDone(null)

        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        val visionInvocation = harness.visionInvocations.single()
        listOf(
            "直接给关键结论",
            "可口述",
            "不要复述题目",
            "不要输出“识题结果”“识别与校对”",
            "多题必须逐题回答",
            "不得只答第一题或遗漏题目",
            "完整可复制",
            "不机械截字",
            "不要使用 Markdown 标题",
        ).forEach { rule -> assertTrue("vision system prompt missing: $rule", visionInvocation.system.contains(rule)) }
        assertTrue(visionInvocation.prompt.contains("逐题直接回答"))
        assertTrue(visionInvocation.prompt.contains("确保每题都不遗漏"))
        assertTrue(visionInvocation.prompt.contains("不要复述图片题目"))
        assertTrue(visionInvocation.prompt.contains("不要长篇推导或模板堆叠"))
        assertTrue(visionInvocation.prompt.contains("必要的代码/SQL"))
        assertFalse(visionInvocation.prompt.contains("先在开头用简短一段说明“识题结果"))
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
        assertEquals(DEEPSEEK_PROVIDER_ID, consent.providerId)
        assertEquals("DeepSeek", consent.providerName)
        assertEquals(DEFAULT_DEEPSEEK_MODEL, consent.model)
        assertEquals("https://api.deepseek.com/chat/completions", consent.endpoint)
        assertEquals(ProviderProtocol.OPENAI_COMPATIBLE, consent.protocol)
        assertEquals(2, consent.imageCount)
        assertEquals(listOf("first", "second"), consent.imageIds)
        assertEquals(ScreenshotQaFocus.SQL, consent.focus)
        assertTrue(consent.token.isNotBlank())
        assertTrue(consent.fingerprint.contains(consent.endpoint))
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
        assertNull(controller.state.value.approvedConsentFingerprint)
        harness.visionInvocations.single().onDone(null)
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.DONE, state.phase)
        assertEquals(1, harness.visionInvocations.size)
        assertNull(state.pendingConsent)
        assertNull(state.approvedConsentFingerprint)
        controller.confirmUploadConsent(first.token)
        assertEquals(1, harness.visionInvocations.size)

        controller.requestVisionAnalysis()
        assertEquals(ScreenshotQaPhase.AWAITING_CONSENT, controller.state.value.phase)
        val second = controller.state.value.pendingConsent!!
        assertNotEquals(first.token, second.token)
        assertEquals(1, harness.visionInvocations.size)
        controller.confirmUploadConsent(second.token)
        assertEquals(2, harness.visionInvocations.size)
        state = controller.state.value
        assertNull(state.approvedConsentFingerprint)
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

    @Test
    fun sameNamedProviderWithDifferentBaseUrlRejectsOldConsentAndSendsOnlyToNewEndpoint() {
        val firstProfile = visionProfile(id = "a", baseUrl = "https://a.example/v1")
        val secondProfile = visionProfile(id = "b", baseUrl = "https://b.example/v1")
        val harness = Harness(customVisionCredentials(firstProfile, secondProfile))
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("first", "second")))
        controller.requestVisionAnalysis()

        val firstConsent = controller.state.value.pendingConsent!!
        assertEquals("Acme Vision · vision-1", firstConsent.providerLabel)
        assertEquals("custom:a", firstConsent.providerId)
        assertEquals("https://a.example/v1/chat/completions", firstConsent.endpoint)
        assertEquals("Acme Vision", firstConsent.providerName)

        // Same display name and model, but a different provider/base URL: the old prompt must not
        // authorize a send to the new address.
        harness.credentials = customVisionCredentials(secondProfile, firstProfile)
        controller.confirmUploadConsent(firstConsent.token)
        assertTrue(controller.state.value.error.contains("目标服务地址已变更"))
        assertNull(controller.state.value.pendingConsent)
        assertNull(controller.state.value.approvedConsentFingerprint)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.requestVisionAnalysis()
        val secondConsent = controller.state.value.pendingConsent!!
        assertEquals("custom:b", secondConsent.providerId)
        assertEquals("https://b.example/v1/chat/completions", secondConsent.endpoint)
        assertNotEquals(firstConsent.token, secondConsent.token)
        assertNotEquals(firstConsent.fingerprint, secondConsent.fingerprint)

        // Old token is still refused after a new prompt appears.
        controller.confirmUploadConsent(firstConsent.token)
        assertTrue(harness.encoderCalls.isEmpty())
        controller.confirmUploadConsent(secondConsent.token)
        val invocation = harness.visionInvocations.single()
        assertEquals("https://b.example/v1/chat/completions", invocation.target.endpoint)
        assertEquals("custom:b", invocation.target.providerId)
        assertEquals("b", invocation.credentials.visionCustomProviderId)
    }

    @Test
    fun editingBaseUrlOfSameProviderInvalidatesPendingConsentAndRequiresReconfirm() {
        val original = visionProfile(id = "a", baseUrl = "https://a.example/v1")
        val harness = Harness(customVisionCredentials(original))
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("img-1")))
        controller.requestVisionAnalysis()
        val oldConsent = controller.state.value.pendingConsent!!

        val edited = original.copy(baseUrl = "https://a.example/v2/v1")
        harness.credentials = customVisionCredentials(edited)
        controller.refreshProviders()
        assertNull(controller.state.value.pendingConsent)
        assertEquals(ScreenshotQaPhase.IDLE, controller.state.value.phase)
        assertTrue(controller.state.value.error.contains("目标服务地址已变更"))

        controller.confirmUploadConsent(oldConsent.token)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.requestVisionAnalysis()
        val newConsent = controller.state.value.pendingConsent!!
        assertEquals("custom:a", newConsent.providerId)
        assertEquals("https://a.example/v2/v1/chat/completions", newConsent.endpoint)
        assertNotEquals(oldConsent.fingerprint, newConsent.fingerprint)
        controller.confirmUploadConsent(newConsent.token)
        val invocation = harness.visionInvocations.single()
        assertEquals("https://a.example/v2/v1/chat/completions", invocation.target.endpoint)
    }

    @Test
    fun confirmedConsentIsNotRetainedAfterSuccessFailureOrCancel() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        controller.requestVisionAnalysis()
        val consent = controller.state.value.pendingConsent!!
        controller.confirmUploadConsent(consent.token)
        val invocation = harness.visionInvocations.single()
        assertEquals(consent.fingerprint, invocation.target.let { target ->
            screenshotQaUploadConsent(target, ScreenshotQaFocus.AUTO, listOf(ScreenshotQaImage("a"))).fingerprint
        })
        assertNull(controller.state.value.approvedConsentFingerprint)

        invocation.onDone("failed")
        assertEquals(ScreenshotQaPhase.ERROR, controller.state.value.phase)
        assertNull(controller.state.value.pendingConsent)
        assertNull(controller.state.value.approvedConsentFingerprint)
        controller.confirmUploadConsent(consent.token)
        assertEquals(1, harness.visionInvocations.size)

        controller.requestVisionAnalysis()
        val retry = controller.state.value.pendingConsent!!
        controller.confirmUploadConsent(retry.token)
        assertEquals(2, harness.visionInvocations.size)
        controller.onPageLeft()
        assertNull(controller.state.value.pendingConsent)
        assertNull(controller.state.value.approvedConsentFingerprint)
        controller.confirmUploadConsent(retry.token)
        assertEquals(2, harness.visionInvocations.size)
    }

    @Test
    fun onPageLeftCancelsActiveVisionInvalidatesConsentAndPreservesDraft() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a", "b")))
        controller.updateOcrText("保留的 OCR 草稿")
        controller.requestVisionAnalysis()
        assertEquals(ScreenshotQaPhase.AWAITING_CONSENT, controller.state.value.phase)
        val pendingToken = controller.state.value.pendingConsent!!.token

        controller.onPageLeft()
        var state = controller.state.value
        assertNull(state.pendingConsent)
        assertNull(state.approvedConsentFingerprint)
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("保留的 OCR 草稿", state.ocrText)
        assertEquals(listOf("a", "b"), state.images.map { it.id })
        controller.confirmUploadConsent(pendingToken)
        assertTrue(harness.encoderCalls.isEmpty())
        assertTrue(harness.visionInvocations.isEmpty())

        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        val invocation = harness.visionInvocations.single()
        invocation.onToken("部分答案")
        controller.onPageLeft()
        state = controller.state.value
        assertTrue(invocation.call.canceled)
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertNull(state.pendingConsent)
        assertNull(state.approvedConsentFingerprint)
        assertEquals("保留的 OCR 草稿", state.ocrText)
        assertEquals("部分答案", state.answer)
        assertEquals(listOf("a", "b"), state.images.map { it.id })

        invocation.onToken("迟到 token")
        invocation.onDone(null)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("部分答案", state.answer)
        assertEquals("保留的 OCR 草稿", state.ocrText)
    }

    @Test
    fun onHostStoppedCancelsOcrTextAndVisionWorkAndIgnoresLateCallbacks() {
        val harness = Harness()
        val controller = harness.controller

        // Active local OCR: late result after onStop must not restore text.
        val ocrGate = CompletableDeferred<String>()
        harness.localOcrHandler = { _, _ -> ocrGate.await() }
        assertTrue(controller.setImages(listOf("a", "b")))
        controller.recognizeWithLocalOcr()
        assertEquals(ScreenshotQaPhase.OCR_RUNNING, controller.state.value.phase)
        controller.onHostStopped()
        var state = controller.state.value
        assertFalse(state.isBusy)
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertEquals(listOf("a", "b"), state.images.map { it.id })
        ocrGate.complete("迟到 OCR")
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.IDLE, state.phase)
        assertEquals("", state.ocrText)

        // Active text analysis: call canceled, draft and partial answer preserved, late ignored.
        controller.updateOcrText("保留草稿")
        controller.analyzeRecognizedText()
        val textInvocation = harness.textInvocations.single()
        textInvocation.onToken("部分")
        controller.onHostStopped()
        state = controller.state.value
        assertTrue(textInvocation.call.canceled)
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("保留草稿", state.ocrText)
        assertEquals("部分", state.answer)
        textInvocation.onToken("迟到")
        textInvocation.onDone(null)
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("部分", state.answer)

        // Active vision encoding: canceled before network call.
        val encodeGate = CompletableDeferred<String>()
        harness.encoderHandler = { _, _ ->
            encodeGate.await()
            listOf(JdAiImage(byteArrayOf(1), "image/jpeg"))
        }
        controller.requestVisionAnalysis()
        controller.confirmUploadConsent()
        assertEquals(ScreenshotQaPhase.VISION_RUNNING, controller.state.value.phase)
        controller.onHostStopped()
        assertFalse(controller.state.value.isBusy)
        assertNull(controller.state.value.pendingConsent)
        assertNull(controller.state.value.approvedConsentFingerprint)
        encodeGate.complete("late")
        assertTrue(harness.visionInvocations.isEmpty())
        assertEquals(ScreenshotQaPhase.OCR_READY, controller.state.value.phase)
        assertEquals("保留草稿", controller.state.value.ocrText)
    }

    @Test
    fun onHostStoppedForPhotoPickerKeepsSelectionAndDraftAndAllowsReselect() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a", "b")))
        controller.updateOcrText("草稿内容")
        controller.onHostStopped()
        var state = controller.state.value
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals("草稿内容", state.ocrText)
        assertEquals(listOf("a", "b"), state.images.map { it.id })
        assertFalse(state.isBusy)

        controller.onSelectionCancelled()
        state = controller.state.value
        assertEquals("草稿内容", state.ocrText)
        assertEquals(listOf("a", "b"), state.images.map { it.id })
        assertTrue(state.notice.contains("保留当前内容"))

        assertTrue(controller.setImages(listOf("c")))
        assertEquals(listOf("c"), controller.state.value.images.map { it.id })
    }

    @Test
    fun overLimitOcrOrEditedTextShowsExplicitErrorAndNeverSendsTruncatedContent() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))

        val atLimit = "a".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS)
        controller.updateOcrText(atLimit)
        var state = controller.state.value
        assertEquals("", state.error)
        assertTrue(state.canAnalyzeText)
        controller.analyzeRecognizedText()
        var invocation = harness.textInvocations.single()
        assertTrue(invocation.question.contains(atLimit))
        invocation.onDone(null)

        val overLimit = "b".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS + 1)
        controller.updateOcrText(overLimit)
        state = controller.state.value
        assertEquals(overLimit, state.ocrText)
        assertFalse(state.canAnalyzeText)
        assertTrue(state.error.contains("${SCREENSHOT_QA_MAX_TEXT_CHARS + 1}"))
        assertTrue(state.error.contains("超过 $SCREENSHOT_QA_MAX_TEXT_CHARS"))
        assertTrue(state.error.contains("不会发送截断内容"))
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        controller.analyzeRecognizedText()
        assertEquals(1, harness.textInvocations.size)
        assertTrue(controller.state.value.error.contains("不会发送截断内容"))
        assertEquals("", controller.state.value.answer)

        // Editing down to exactly the limit restores analysis and sends the full text.
        controller.updateOcrText(atLimit)
        assertTrue(controller.state.value.canAnalyzeText)
        assertEquals("", controller.state.value.error)
        controller.analyzeRecognizedText()
        invocation = harness.textInvocations[1]
        assertTrue(invocation.question.contains(atLimit))
        invocation.onDone(null)

        // OCR result over the limit keeps full editable text and refuses to send.
        harness.localOcrHandler = { _, _ -> "c".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS + 1) }
        controller.recognizeWithLocalOcr()
        state = controller.state.value
        assertEquals(ScreenshotQaPhase.OCR_READY, state.phase)
        assertEquals(SCREENSHOT_QA_MAX_TEXT_CHARS + 1, state.ocrText.length)
        assertFalse(state.canAnalyzeText)
        assertTrue(state.error.contains("不会发送截断内容"))
        controller.analyzeRecognizedText()
        assertEquals(2, harness.textInvocations.size)
        assertEquals(SCREENSHOT_QA_MAX_TEXT_CHARS + 1, controller.state.value.ocrText.length)
    }

    @Test
    fun trimmedTextAtLimitIsAllowedAndWhitespaceDoesNotTruncate() {
        val harness = Harness()
        val controller = harness.controller
        assertTrue(controller.setImages(listOf("a")))
        val padded = "  \n" + "z".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS) + "\t "
        controller.updateOcrText(padded)
        val state = controller.state.value
        assertEquals("", state.error)
        assertEquals(padded, state.ocrText)
        assertTrue(state.canAnalyzeText)
        controller.analyzeRecognizedText()
        val question = harness.textInvocations.single().question
        assertTrue(question.contains("z".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS)))
        assertFalse(question.contains("z".repeat(SCREENSHOT_QA_MAX_TEXT_CHARS + 1)))
    }
}
