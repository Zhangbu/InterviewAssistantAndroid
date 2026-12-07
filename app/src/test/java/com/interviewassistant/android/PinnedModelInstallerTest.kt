package com.interviewassistant.android

import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PinnedModelInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    private val expected = "valid".toByteArray()
    private val entry = ModelFile("model.int8.onnx", expected.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) })

    @Test fun corruptBytesNeverReplaceCurrentModel() {
        val root = folder.newFolder()
        val previous = File(root, "current").apply { mkdir() }
        File(previous, "existing").writeText("keep")
        val installer = PinnedModelInstaller(root, listOf(entry), { Long.MAX_VALUE })
        assertThrows(IllegalStateException::class.java) {
            installer.install({ ByteArrayInputStream("wrong".toByteArray()) }, {}, {})
        }
        assertEquals("keep", File(previous, "existing").readText())
        assertEquals(listOf("current"), root.list()!!.toList())
    }

    @Test fun insufficientSpaceDoesNotOpenSource() {
        val installer = PinnedModelInstaller(folder.newFolder(), listOf(entry), { 0 })
        assertThrows(IllegalStateException::class.java) {
            installer.install({ error("opened source") }, {}, {})
        }.also { assertTrue(it.message!!.contains("空间")) }
    }

    @Test fun cancellationDuringCopyDiscardsStaging() {
        val root = folder.newFolder()
        val installer = PinnedModelInstaller(root, listOf(entry), { Long.MAX_VALUE })
        var copied = 0L
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            installer.install({ ByteArrayInputStream(expected) }, {
                if (copied > 0) throw java.util.concurrent.CancellationException()
            }, { copied = it })
        }
        assertTrue(root.list()!!.isEmpty())
    }

    @Test fun verifiedBytesAreActivatedFromStreamsWithoutNetwork() {
        val root = folder.newFolder()
        PinnedModelInstaller(root, listOf(entry), { Long.MAX_VALUE })
            .install({ ByteArrayInputStream(expected) }, {}, {})
        assertArrayEquals(expected, File(root, "current/${entry.name}").readBytes())
    }

    @Test fun wrongHashIsRejectedAfterReadingActualHttpResponseBytes() {
        val bytes = "wrong".toByteArray()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                    while (!input.readLine().isNullOrEmpty()) { /* Consume request headers. */ }
                    val headers = "HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(bytes) }
                }
            }
            val call = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/model").build())
            var transferred = 0L
            val failure = assertThrows(IllegalStateException::class.java) {
                downloadModelArchive(call, entry, File(folder.root, "archive"), {}, { transferred = it })
            }
            assertTrue(failure.message!!.contains("SHA-256"))
            assertEquals(bytes.size.toLong(), transferred)
            responder.join(5_000)
        }
    }

    @Test fun recoversPreviousModelAfterInterruptedActivation() {
        val root = folder.newFolder()
        val previous = File(root, "previous").apply { mkdir() }
        File(previous, entry.name).writeBytes(expected)
        File(previous, "verified.sha256").writeText("${entry.sha256}\n")
        File(root, "staging-incomplete").mkdir()
        val installer = PinnedModelInstaller(root, listOf(entry), { Long.MAX_VALUE })
        installer.recover()
        assertTrue(installer.isInstalled())
        assertEquals(listOf("current"), root.list()!!.toList())
    }
}
