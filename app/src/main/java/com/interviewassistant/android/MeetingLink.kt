package com.interviewassistant.android

import java.net.IDN
import java.net.URI
import java.util.Locale

internal enum class MeetingPlatform(val label: String, val packageName: String?, private val domains: Set<String>) {
    TENCENT("腾讯会议", "com.tencent.wemeet.app", setOf("meeting.tencent.com")),
    FEISHU("飞书", "com.ss.android.lark", setOf("vc.feishu.cn", "meetings.feishu.cn", "vc.larksuite.com", "meetings.larksuite.com")),
    DINGTALK("钉钉", "com.alibaba.android.rimet", setOf("meeting.dingtalk.com", "h5.dingtalk.com")),
    ZOOM("Zoom", "us.zoom.videomeetings", setOf("zoom.us", "zoom.com")),
    TEAMS("Microsoft Teams", "com.microsoft.teams", setOf("teams.microsoft.com")),
    GOOGLE_MEET("Google Meet", "com.google.android.apps.meetings", setOf("meet.google.com")),
    UNKNOWN("通用 HTTPS 会议链接", null, emptySet());

    fun matches(host: String): Boolean = domains.any { host == it || host.endsWith(".$it") }
}

internal data class MeetingLink(val uri: URI, val host: String, val port: Int?, val platform: MeetingPlatform) {
    companion object {
        private const val MAX_LINK_LENGTH = 4096

        fun parse(value: String): MeetingLink? {
            val input = value.trim()
            if (input.isEmpty() || input.length > MAX_LINK_LENGTH || input.any { it.isISOControl() }) return null
            val uri = runCatching { URI(input) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
            val authority = uri.rawAuthority ?: return null
            val hostAndPort = parseAuthority(authority) ?: return null
            val normalizedHost = normalizeHost(hostAndPort.first) ?: return null
            val port = hostAndPort.second
            if (port != null && port !in 1..65535) return null
            val platform = MeetingPlatform.entries.firstOrNull { it != MeetingPlatform.UNKNOWN && it.matches(normalizedHost) }
                ?: MeetingPlatform.UNKNOWN
            val hostForUri = if (normalizedHost.contains(':')) "[$normalizedHost]" else normalizedHost
            val authorityForUri = hostForUri + (port?.let { ":$it" } ?: "")
            val routedUri = runCatching {
                URI("https://$authorityForUri${uri.rawPath.orEmpty()}" +
                    (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: ""))
            }.getOrNull() ?: return null
            return MeetingLink(routedUri, normalizedHost, port, platform)
        }

        private fun parseAuthority(authority: String): Pair<String, Int?>? {
            if (authority.isBlank() || authority.contains('@')) return null
            if (authority.startsWith('[')) {
                val end = authority.indexOf(']')
                if (end < 0) return null
                val host = authority.substring(1, end)
                val remainder = authority.substring(end + 1)
                if (remainder.isEmpty()) return host to null
                if (!remainder.startsWith(':')) return null
                return host to remainder.drop(1).toIntOrNull()
            }
            val colon = authority.lastIndexOf(':')
            if (colon < 0) return authority to null
            if (authority.indexOf(':') != colon) return null
            val portText = authority.substring(colon + 1)
            if (portText.isEmpty() || portText.any { !it.isDigit() }) return null
            val port = portText.toIntOrNull() ?: return null
            return authority.substring(0, colon) to port
        }

        private fun normalizeHost(host: String): String? {
            if (host.startsWith('[') || host.contains(':')) return host.lowercase(Locale.ROOT)
            val withoutFinalDot = host.removeSuffix(".")
            if (withoutFinalDot.isEmpty()) return null
            return runCatching { IDN.toASCII(withoutFinalDot, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT) }
                .getOrNull()
                ?.takeIf { it.length <= 253 && it.split('.').all { label -> label.isNotEmpty() && label.length <= 63 } }
        }
    }
}
