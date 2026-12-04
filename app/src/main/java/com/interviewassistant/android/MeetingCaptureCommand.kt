package com.interviewassistant.android

internal object MeetingCaptureCommand {
    fun isValidSessionId(sessionId: String): Boolean =
        sessionId.matches(Regex("[a-f0-9]{32}"))

    fun arguments(sessionId: String): List<String> {
        require(isValidSessionId(sessionId))
        return listOf(
            "/system/bin/app_process", "/", "com.genymobile.scrcpy.Server", "5.0.1",
            "scid=${scidHex(sessionId)}", "video=false", "audio=true", "control=false",
            "audio_source=playback", "audio_codec=raw", "raw_stream=true",
            "tunnel_forward=true", "cleanup=false",
        )
    }

    fun scidHex(sessionId: String): String {
        require(isValidSessionId(sessionId))
        return (sessionId.take(8).toLong(16) and Int.MAX_VALUE.toLong())
            .toString(16).padStart(8, '0')
    }

    fun socketName(sessionId: String): String = "scrcpy_${scidHex(sessionId)}"
}

internal object CaptureRelayProtocol {
    private const val MAX_HEADER_BYTES = 64

    fun isValidHeader(header: ByteArray, secret: String): Boolean =
        header.size <= MAX_HEADER_BYTES && header.toString(Charsets.US_ASCII) == "$secret\n"

    fun readHeader(input: java.io.InputStream, secret: String): Boolean {
        val header = ArrayList<Byte>(secret.length + 1)
        while (header.size <= MAX_HEADER_BYTES) {
            val value = input.read()
            if (value < 0) return false
            header.add(value.toByte())
            if (value == '\n'.code) return isValidHeader(header.toByteArray(), secret)
        }
        return false
    }
}
