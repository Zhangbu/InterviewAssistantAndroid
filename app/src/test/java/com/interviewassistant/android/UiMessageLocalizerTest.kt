package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Test

class UiMessageLocalizerTest {
    @Test fun localizesCaptureAndTranscriptionStatesTogether() {
        val message = CaptureState().message + "\n\n" + TranscriptState().status

        assertEquals("Capture has not started\n\nTranscription has not started", render(message))
    }

    @Test fun preservesProviderNameAndHttpCode() {
        assertEquals("本地服务 request failed (HTTP 429)", render("本地服务 请求失败（HTTP 429）"))
    }

    @Test fun preservesUnknownDiagnosticWithinAnswerFailure() {
        assertEquals("Answer generation failed · 未知系统异常", render("回答生成失败 · 未知系统异常"))
    }

    @Test fun localizesQuestionBankFailureCategoriesAndElapsedTime() {
        val messages = listOf(
            "题库连接失败（约0.2秒），继续出题，不使用题库内容。" to R.string.mock_interview_rag_connectivity,
            "题库服务返回HTTP 503（约1.1秒），继续出题，不使用题库内容。" to R.string.mock_interview_rag_http,
            "题库响应格式无效（约0.1秒），继续出题，不使用题库内容。" to R.string.mock_interview_rag_format,
            "题库检索请求超时（约2.0秒），继续出题，不使用题库内容。" to R.string.mock_interview_rag_timeout,
        )

        messages.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
        }
    }

    @Test fun localizesV007Fp32AndVoiceprintRuntimeMessages() {
        val exactMessages = listOf(
            "SenseVoice FP32 高精度离线模型已就绪" to R.string.runtime_model_fp32_ready,
            "正在校验并导入 FP32 model.onnx" to R.string.runtime_model_fp32_importing,
            "FP32 权重不可用或校验未通过，已自动回退到默认 INT8 SenseVoice 模型" to R.string.runtime_model_fp32_fallback_unavailable,
            "FP32 模型运行初始化失败，已自动回退到默认 INT8 SenseVoice 模型" to R.string.runtime_model_fp32_fallback_runtime,
            "已移除 FP32 模型并恢复默认 INT8 模型" to R.string.runtime_model_fp32_removed,
            "录音过短，请清晰朗读 3 秒以上" to R.string.runtime_voiceprint_too_short,
            "声纹已在本机注册完成（仅存数值特征，不保存录音）" to R.string.runtime_voiceprint_enrolled,
            "请先停止正在进行的会议收音，再注册本人声纹" to R.string.runtime_voiceprint_stop_capture_first,
            "未能删除本机声纹文件；已立即停用且重启不会自动启用旧档，请点击重试删除" to R.string.runtime_voiceprint_clear_failed,
        )
        exactMessages.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
        }
        UiMessageLocalizer.render("有效人声不足（需至少 1.6 秒），请在安静环境下清晰朗读") { resource, args ->
            assertEquals(R.string.runtime_voiceprint_insufficient_speech, resource)
            assertEquals("1.6", args.single())
            "localized"
        }
    }

    private fun render(message: String): String = UiMessageLocalizer.render(message) { resource, args ->
        when (resource) {
            R.string.runtime_capture_not_started -> "Capture has not started"
            R.string.runtime_transcription_not_started -> "Transcription has not started"
            R.string.runtime_answer_http -> "${args[0]} request failed (HTTP ${args[1]})"
            R.string.runtime_pipeline_answer_failed -> "Answer generation failed"
            else -> error("Unexpected message resource $resource")
        }
    }
}
