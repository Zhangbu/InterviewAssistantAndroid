package com.interviewassistant.android

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** Shizuku loads this Binder in its shell-identity process. It exposes only capture start/stop. */
class MeetingCaptureUserService : Binder() {
    private val capture = OwnedMeetingCapture()

    init {
        attachInterface(null, DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_START -> {
                data.enforceInterface(DESCRIPTOR)
                val apkPath = data.readString().orEmpty()
                val requestedSession = data.readString().orEmpty()
                val port = runCatching { capture.start(apkPath, requestedSession, requestedSession) }.getOrElse {
                    reply?.writeException(IllegalStateException(it.message ?: "Capture startup failed"))
                    return true
                }
                reply?.writeNoException()
                reply?.writeInt(port)
                return true
            }
            TRANSACTION_STOP -> {
                data.enforceInterface(DESCRIPTOR)
                val requestedSession = data.readString().orEmpty()
                capture.stopIfOwned(requestedSession)
                reply?.writeNoException()
                return true
            }
            DESTROY_TRANSACTION -> {
                data.enforceInterface(DESCRIPTOR)
                capture.stop()
                System.exit(0)
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    companion object {
        private const val DESCRIPTOR = "com.interviewassistant.android.MeetingCaptureUserService"
        const val TRANSACTION_START = IBinder.FIRST_CALL_TRANSACTION
        const val TRANSACTION_STOP = IBinder.FIRST_CALL_TRANSACTION + 1
        const val DESTROY_TRANSACTION = 16777115
    }
}

internal class OwnedMeetingCapture {
    @Volatile private var sessionId: String? = null
    private var directory: File? = null
    private var serverProcess: Process? = null
    private var listener: ServerSocket? = null
    @Volatile private var relayClient: Socket? = null
    @Volatile private var relaySource: LocalSocket? = null
    private var relayThread: Thread? = null

    @Synchronized
    fun start(apkPath: String, requestedSession: String, secret: String): Int {
        check(MeetingCaptureCommand.isValidSessionId(requestedSession)) { "Invalid capture session" }
        check(apkPath.startsWith("/data/app/")) { "Application package path is unavailable" }
        stop()

        try {
            val workDirectory = File("/data/local/tmp/ia-capture-$requestedSession")
            check(workDirectory.mkdir()) { "Unable to create capture working directory" }
            directory = workDirectory
            sessionId = requestedSession
            val serverJar = File(workDirectory, "scrcpy-server.jar")
            ZipFile(apkPath).use { apk ->
                val entry = checkNotNull(apk.getEntry("assets/scrcpy-server")) { "Bundled scrcpy server is missing" }
                apk.getInputStream(entry).use { input ->
                    FileOutputStream(serverJar).use { output -> input.copyTo(output) }
                }
            }

            val tcpListener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            tcpListener.soTimeout = 15_000
            listener = tcpListener
            val processBuilder = ProcessBuilder(MeetingCaptureCommand.arguments(requestedSession))
                .directory(workDirectory)
                .redirectErrorStream(true)
                .redirectOutput(File(workDirectory, "scrcpy.log"))
            processBuilder.environment()["CLASSPATH"] = serverJar.absolutePath
            serverProcess = processBuilder.start()
            check(serverProcess?.isAlive == true) { "scrcpy playback server exited during startup" }

            relayThread = Thread({ relay(tcpListener, requestedSession, secret) }, "ia-capture-relay").apply {
                isDaemon = true
                start()
            }
            return tcpListener.localPort
        } catch (error: Exception) {
            stop()
            throw error
        }
    }

    private fun relay(tcpListener: ServerSocket, requestedSession: String, secret: String) {
        var client: Socket? = null
        var source: LocalSocket? = null
        try {
            while (client == null) {
                val candidate = tcpListener.accept()
                candidate.soTimeout = 2_000
                if (runCatching { CaptureRelayProtocol.readHeader(candidate.getInputStream(), secret) }.getOrDefault(false)) {
                    client = candidate
                } else {
                    runCatching { candidate.close() }
                }
            }
            val accepted = client
            synchronized(this) {
                check(sessionId == requestedSession)
                relayClient = accepted
                source = LocalSocket().also { relaySource = it }
            }
            val audioSocket = checkNotNull(source)
            // A stopped client can close the relay even if scrcpy has stopped producing frames.
            Thread({
                accepted.soTimeout = 0
                try { accepted.getInputStream().read() } catch (_: Exception) { } finally {
                    stopIfOwned(requestedSession)
                }
            }, "ia-capture-client-eof").apply { isDaemon = true; start() }
            val address = LocalSocketAddress(MeetingCaptureCommand.socketName(requestedSession), LocalSocketAddress.Namespace.ABSTRACT)
            var connected = false
            repeat(20) {
                if (!connected) {
                    runCatching { audioSocket.connect(address); connected = true }
                    if (!connected) Thread.sleep(250)
                }
            }
            check(connected) { "scrcpy playback socket did not become ready" }
            val input = audioSocket.getInputStream()
            val output = accepted.getOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        } catch (_: Exception) {
            // Closing the app-side socket reports a bounded failure to PlaybackCaptureService.
        } finally {
            runCatching { source?.close() }
            runCatching { client?.close() }
            if (relayClient === client) relayClient = null
            if (relaySource === source) relaySource = null
            stopIfOwned(requestedSession)
        }
    }

    @Synchronized
    fun stopIfOwned(session: String) {
        if (sessionId == session) stop()
    }

    @Synchronized
    fun stop() {
        runCatching { listener?.close() }
        listener = null
        runCatching { relayClient?.close() }
        relayClient = null
        runCatching { relaySource?.close() }
        relaySource = null
        relayThread?.interrupt()
        relayThread = null
        serverProcess?.let { process ->
            runCatching { process.destroy() }
            val exited = runCatching { process.waitFor(1, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited) {
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(1, TimeUnit.SECONDS) }
            }
        }
        serverProcess = null
        directory?.let { workDirectory ->
            val expected = sessionId?.let { File("/data/local/tmp/ia-capture-$it") }
            runCatching {
                if (sessionId != null && MeetingCaptureCommand.isValidSessionId(sessionId!!) &&
                    expected?.canonicalFile == workDirectory.canonicalFile &&
                    workDirectory.parentFile?.canonicalFile == File("/data/local/tmp").canonicalFile
                ) workDirectory.deleteRecursively()
            }
        }
        directory = null
        sessionId = null
    }
}
