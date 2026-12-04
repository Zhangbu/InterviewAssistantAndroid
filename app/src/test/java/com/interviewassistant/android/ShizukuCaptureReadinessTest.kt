package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShizukuCaptureReadinessTest {
    @Test fun missingShizukuHasPhoneSetupInstructions() {
        assertEquals(
            "需要安装并启动 Shizuku。Android 11+ 可用无线调试；手机重启后需重新启动 Shizuku。",
            ShizukuCaptureReadiness.blocker(installed = false, running = false, authorized = false),
        )
    }

    @Test fun inactiveAndUnauthorizedShizukuHaveSeparateRetryGuidance() {
        assertEquals(
            "Shizuku 已安装但当前未运行。请打开 Shizuku，在手机上启动服务后返回重试。",
            ShizukuCaptureReadiness.blocker(installed = true, running = false, authorized = false),
        )
        assertEquals(
            "Shizuku 正在运行，但尚未授权 Interview Assistant 使用 shell。",
            ShizukuCaptureReadiness.blocker(installed = true, running = true, authorized = false),
        )
    }

    @Test fun authorizedShizukuCanStartAndNeedsNoBlocker() {
        assertNull(ShizukuCaptureReadiness.blocker(installed = true, running = true, authorized = true))
        assertEquals(
            "Shizuku shell 已授权，助手会在手机上准备会议音频。",
            ShizukuCaptureReadiness.status(installed = true, running = true, authorized = true),
        )
    }

    @Test fun activeSuiBackendDoesNotRequireTheShizukuAppPackage() {
        assertNull(ShizukuCaptureReadiness.blocker(installed = false, running = true, authorized = true))
    }
}
