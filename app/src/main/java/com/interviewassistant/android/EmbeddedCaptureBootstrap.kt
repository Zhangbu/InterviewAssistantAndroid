package com.interviewassistant.android

import android.os.Process
import java.io.InputStream

internal object EmbeddedCaptureProtocol {
    fun readLine(input: InputStream, maxBytes: Int): String {
        val line = ByteArray(maxBytes)
        for (index in line.indices) {
            val value = input.read()
            check(value >= 0) { "Capture control channel closed" }
            if (value == '\n'.code) return String(line, 0, index, Charsets.US_ASCII)
            line[index] = value.toByte()
        }
        error("Invalid capture control message")
    }

    fun readyPort(line: String): Int {
        require(line.startsWith("IA_READY "))
        val port = line.removePrefix("IA_READY ")
        require(PairingInput.isValidPort(port))
        return port.toInt()
    }
}

/** Started only as the fixed command on the app's authorized local adbd connection. */
class EmbeddedCaptureBootstrap {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            check(Process.myUid() == 2000 && args.size == 2)
            val (apkPath, session) = args
            EmbeddedAdbCommand.bootstrap(apkPath, session)
            val control = System.`in`
            val secret = EmbeddedCaptureProtocol.readLine(control, 33)
            check(PairingInput.isValidSession(secret))
            val capture = OwnedMeetingCapture()
            try {
                val port = capture.start(apkPath, session, secret)
                System.out.println("IA_READY $port")
                System.out.flush()
                control.read() // EOF when the owning ADB stream closes.
            } finally {
                capture.stop()
            }
        }
    }
}
