package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingCaptureCommandTest {
    @Test fun commandUsesOnlyFixedPlaybackCaptureArguments() {
        val command = MeetingCaptureCommand.arguments("0123456789abcdef0123456789abcdef")

        assertEquals(
            listOf(
                "/system/bin/app_process", "/", "com.genymobile.scrcpy.Server", "5.0.1",
                "scid=01234567", "video=false", "audio=true", "control=false",
                "audio_source=playback", "audio_codec=raw", "raw_stream=true",
                "tunnel_forward=true", "cleanup=false",
            ),
            command,
        )
    }

    @Test fun invalidOrUserSuppliedCommandDataIsRejected() {
        assertFalse(MeetingCaptureCommand.isValidSessionId("../../data/local/tmp"))
        assertFalse(MeetingCaptureCommand.isValidSessionId("0123456789abcdef0123456789abcde;id"))
        assertTrue(MeetingCaptureCommand.isValidSessionId("0123456789abcdef0123456789abcdef"))
    }

    @Test fun scidIsAlwaysA31BitValueAndSocketNameUsesTheSameCanonicalId() {
        val highPrefix = "ffffffff0123456789abcdef01234567"
        val lowPrefix = "0123456789abcdef0123456789abcdef"

        assertEquals("7fffffff", MeetingCaptureCommand.scidHex(highPrefix))
        assertEquals("scrcpy_7fffffff", MeetingCaptureCommand.socketName(highPrefix))
        assertTrue(MeetingCaptureCommand.arguments(highPrefix).contains("scid=7fffffff"))
        assertEquals("01234567", MeetingCaptureCommand.scidHex(lowPrefix))
        assertEquals("scrcpy_01234567", MeetingCaptureCommand.socketName(lowPrefix))
        assertTrue(MeetingCaptureCommand.scidHex(highPrefix).toLong(16) <= Int.MAX_VALUE)
    }

    @Test fun relayAuthenticationRequiresExactSessionSecretWithinBoundedHeader() {
        val secret = "a".repeat(32)

        assertTrue(CaptureRelayProtocol.isValidHeader("$secret\n".toByteArray(), secret))
        assertFalse(CaptureRelayProtocol.isValidHeader("wrong".toByteArray(), secret))
        assertFalse(CaptureRelayProtocol.isValidHeader(ByteArray(65), secret))
        assertTrue(CaptureRelayProtocol.readHeader("$secret\nPCM".byteInputStream(), secret))
        assertFalse(CaptureRelayProtocol.readHeader("wrong\n".byteInputStream(), secret))
        assertFalse(CaptureRelayProtocol.readHeader(ByteArray(128).inputStream(), secret))
    }
}
