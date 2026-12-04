package com.interviewassistant.android

internal object ShizukuCaptureReadiness {
    fun blocker(installed: Boolean, running: Boolean, authorized: Boolean): String? = when {
        !running && !installed -> "需要安装并启动 Shizuku。Android 11+ 可用无线调试；手机重启后需重新启动 Shizuku。"
        !running -> "Shizuku 已安装但当前未运行。请打开 Shizuku，在手机上启动服务后返回重试。"
        !authorized -> "Shizuku 正在运行，但尚未授权 Interview Assistant 使用 shell。"
        else -> null
    }

    fun status(installed: Boolean, running: Boolean, authorized: Boolean): String =
        blocker(installed, running, authorized) ?: "Shizuku shell 已授权，助手会在手机上准备会议音频。"
}
