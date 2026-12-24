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

    @Test fun localizesAnswerRetryStatusWithAttemptCounts() {
        val expected = mapOf(
            "TIMEOUT" to R.string.runtime_answer_retry_timeout,
            "RATE_LIMITED" to R.string.runtime_answer_retry_rate_limited,
            "HTTP_SERVER" to R.string.runtime_answer_retry_server,
            "NETWORK" to R.string.runtime_answer_retry_network,
        )
        expected.forEach { (reason, expectedResource) ->
            UiMessageLocalizer.render(answerRetryStatusLabel(1, 2, reason)) { resource, args ->
                assertEquals(expectedResource, resource)
                assertEquals(listOf("1", "2"), args.map { it.toString() })
                "localized"
            }
        }
    }

    @Test fun localizesForegroundBackgroundAndRouteChangeLocalMicStatuses() {
        val cases = listOf(
            "应用不在前台，本地麦克风触发已暂停（未声明麦克风前台服务）；请返回应用后重试；仍可使用立即回答按钮" to
                R.string.runtime_local_mic_foreground,
            "应用退到后台，本地麦克风触发已安全停止（未声明麦克风前台服务）；返回应用后可重新开启，仍可使用立即回答按钮" to
                R.string.runtime_local_mic_background,
            "麦克风已静音，已停止本地麦克风并降级为立即回答按钮" to R.string.runtime_local_mic_muted_stopped,
            "检测到其他应用正在占用麦克风（会议麦克风冲突），已停止本地麦克风并降级为立即回答按钮" to
                R.string.runtime_local_mic_conflict_stopped,
            "当前正在通话或会议中，为避免影响对方听见你的声音，本地麦克风触发已自动避让，请使用立即回答按钮" to
                R.string.runtime_local_mic_conflict_comm,
            "检测到通话或会议正在使用麦克风，为避免影响对方听见你的声音，已停止本地麦克风并降级为立即回答按钮" to
                R.string.runtime_local_mic_conflict_comm_stopped,
        )
        cases.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
        }

        val localizedRoute = UiMessageLocalizer.render(
            "检测到输入设备已切换（内置麦克风 → 有线耳机麦克风），已安全停止本地麦克风并降级为立即回答按钮",
        ) { resource, args ->
            when (resource) {
                R.string.runtime_route_builtin -> "built-in mic"
                R.string.runtime_route_wired -> "wired headset mic"
                R.string.runtime_local_mic_route_changed -> "Input device changed (${args[0]} → ${args[1]})"
                else -> error("Unexpected message resource $resource")
            }
        }
        assertEquals("Input device changed (built-in mic → wired headset mic)", localizedRoute)
    }

    @Test fun localizesTranslationRetryBlockedFeedback() {
        val cases = listOf(
            "正在生成回答，翻译重试已禁用，请等待生成完成" to R.string.runtime_translation_retry_generating,
            "回答生成失败，请先重试回答；翻译重试仅适用于已生成的回答内容" to R.string.runtime_translation_retry_primary_failed,
            "当前没有失败的中文翻译" to R.string.runtime_translation_retry_nothing_failed,
            "当前题目或会话已变化，无法重试上一轮翻译" to R.string.runtime_translation_retry_stale_turn,
            "请先完成服务配置后再重试翻译" to R.string.runtime_translation_retry_not_configured,
            "题目已更新，暂停中无法重试上一轮翻译；请先恢复更新" to R.string.bil_translation_retry_stale_paused,
            "翻译重试进行中，请稍候" to R.string.runtime_translation_retry_in_progress,
        )
        cases.forEach { (message, expectedResource) ->
            val rendered = UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
            assertEquals("localized", rendered)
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

    @Test fun localizesUpdateRateLimitFallbackAndThrottleMessages() {
        val cases = listOf(
            "GitHub API 请求已限流，请稍后重试" to R.string.runtime_update_rate_limited,
            "GitHub 附件请求已限流，请稍后重试" to R.string.runtime_update_asset_rate_limited,
            "GitHub API 已限流，暂时无法核对预发布版本，请稍后重试或打开官方 Release 页面" to R.string.runtime_update_prerelease_rate_limited,
            "官方 Release 信息校验失败，请打开官方 Release 页面" to R.string.runtime_update_fallback_invalid,
            "官方发布附件大小无效，请打开官方 Release 页面" to R.string.runtime_update_fallback_size_invalid,
            "官方 Release 跳转地址不受信任，请打开官方 Release 页面" to R.string.runtime_update_fallback_untrusted,
            "GitHub API 已限流或拒绝访问，已改用官方最新稳定版通道检查" to R.string.runtime_update_fallback_used,
            "GitHub API 已限流或拒绝访问，官方最新稳定版未发现高于当前版本的可更新版本" to R.string.runtime_update_fallback_no_update,
            "GitHub API 已限流或拒绝访问，已改用官方发布通道检查" to R.string.runtime_update_fallback_all_used,
            "GitHub API 已限流或拒绝访问，官方发布通道未发现高于当前版本的可更新版本" to R.string.runtime_update_fallback_all_no_update,
            "检查过于频繁，请稍后再试" to R.string.runtime_update_manual_throttled,
        )
        cases.forEach { (message, expectedResource) ->
            UiMessageLocalizer.render(message) { resource, _ ->
                assertEquals(expectedResource, resource)
                "localized"
            }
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
