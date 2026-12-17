package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM regressions for live overlay transcript, retry status, and content-free mic diagnostics. */
class LiveAssistRegressionTest {
    @Test
    fun latestLiveTranscriptPrefersPartialThenLatestNonSelfFinal() {
        assertEquals("" to false, latestLiveTranscript(TranscriptState()))
        assertEquals("" to false, latestLiveTranscript(
            TranscriptState(active = false, partial = "still partial", finalized = listOf("final"))
        ))
        assertEquals("partial line" to false, latestLiveTranscript(
            TranscriptState(
                active = true,
                partial = "  partial line  ",
                finalized = listOf("older final"),
                finalizedSpeakers = listOf(SpeakerIdentity.OTHER),
            )
        ))
        assertEquals("newest interviewer line" to true, latestLiveTranscript(
            TranscriptState(
                active = true,
                finalized = listOf("older", "my own answer", "  ", "newest interviewer line"),
                finalizedSpeakers = listOf(
                    SpeakerIdentity.OTHER,
                    SpeakerIdentity.SELF,
                    SpeakerIdentity.SELF,
                    SpeakerIdentity.OTHER,
                ),
            )
        ))
        // A self final after an interviewer final is skipped instead of hiding the interviewer line.
        assertEquals("latest interviewer" to true, latestLiveTranscript(
            TranscriptState(
                active = true,
                finalized = listOf("latest interviewer", "my answer"),
                finalizedSpeakers = listOf(SpeakerIdentity.OTHER, SpeakerIdentity.SELF),
            )
        ))
        // Without speaker metadata, finals are treated as uncertain (not SELF) and shown.
        assertEquals("plain final" to true, latestLiveTranscript(
            TranscriptState(active = true, finalized = listOf("plain final"))
        ))
        assertEquals("" to false, latestLiveTranscript(
            TranscriptState(active = true, finalized = listOf("my answer"), finalizedSpeakers = listOf(SpeakerIdentity.SELF))
        ))
    }

    @Test
    fun answerRetryStatusIsVisibleOnlyWhileGeneratingAndClearedByFailure() {
        assertEquals("请求超时，正在自动重试（1/2）", answerRetryStatusLabel(1, 2, "TIMEOUT"))
        assertEquals("请求过于频繁，正在自动重试（2/2）", answerRetryStatusLabel(2, 2, "RATE_LIMITED"))
        assertEquals("服务暂时不可用，正在自动重试（1/2）", answerRetryStatusLabel(1, 2, "HTTP_SERVER"))
        assertEquals("网络中断，正在自动重试（1/2）", answerRetryStatusLabel(1, 2, "NETWORK"))

        val retrying = InterviewState(generating = true, answerRetryAttempt = 1, answerRetryMax = 2,
            answerRetryReason = "TIMEOUT")
        assertEquals("请求超时，正在自动重试（1/2）", retrying.answerStatus)
        assertEquals(AssistPipelineStage.WAITING_FOR_SPEECH.label,
            retrying.copy(generating = false).answerStatus)

        val failed = retrying.copy(answer = "partial").withAnswerFailure("合成服务 请求超时，未能完成")
        assertEquals("partial", failed.answer)
        assertEquals(0, failed.answerRetryAttempt)
        assertEquals(0, failed.answerRetryMax)
        assertEquals("", failed.answerRetryReason)
        assertFalse(failed.generating)
        assertTrue(failed.answerStatus.contains("回答未完成，已保留收到的正文"))
        assertTrue(failed.answerStatus.contains("请求超时"))
    }

    @Test
    fun localMicStatusClassificationNeverLeaksRawText() {
        assertEquals("none", localMicStatusClass(""))
        assertEquals("none", localMicStatusClass("   "))
        assertEquals("route_changed", localMicStatusClass("检测到输入设备已切换（内置麦克风 → 蓝牙耳机麦克风），已安全停止本地麦克风并降级为立即回答按钮"))
        assertEquals("background_limited", localMicStatusClass("应用退到后台，本地麦克风触发已安全停止（未声明麦克风前台服务）；返回应用后可重新开启，仍可使用立即回答按钮"))
        assertEquals("background_limited", localMicStatusClass("应用不在前台，本地麦克风触发已暂停（未声明麦克风前台服务）；请返回应用后重试；仍可使用立即回答按钮"))
        assertEquals("muted", localMicStatusClass("麦克风已静音，已停止本地麦克风并降级为立即回答按钮"))
        assertEquals("conflict", localMicStatusClass("检测到其他应用正在占用麦克风（会议麦克风冲突），已停止本地麦克风并降级为立即回答按钮"))
        assertEquals("permission_missing", localMicStatusClass("未授予麦克风权限，已使用立即回答按钮"))
        assertEquals("model_missing", localMicStatusClass("未安装本地离线模型，请使用立即回答按钮"))
        assertEquals("started", localMicStatusClass("本地麦克风触发已开启：音频仅在本机内存处理，不上传不保存"))
        assertEquals("disabled", localMicStatusClass("本地麦克风触发已关闭"))
        assertEquals("exiting", localMicStatusClass("上一次本地麦克风触发正在安全退出，请稍后重试；仍可使用立即回答按钮"))
        assertEquals("interrupted", localMicStatusClass("本地麦克风触发中断，已降级为立即回答按钮"))
        assertEquals("model_missing", localMicStatusClass("本地离线识别不可用，请使用立即回答按钮"))
        assertEquals("unavailable", localMicStatusClass("本地麦克风触发不可用，请使用立即回答按钮"))

        val raw = "请回答我的私人项目 SecretProjectX 的面试题"
        val classified = localMicStatusClass(raw)
        assertEquals("status", classified)
        assertFalse(classified.contains("SecretProjectX"))
        assertFalse(classified.contains("私人项目"))
    }
}
