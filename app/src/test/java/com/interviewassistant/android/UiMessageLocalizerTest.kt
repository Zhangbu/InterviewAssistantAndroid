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
