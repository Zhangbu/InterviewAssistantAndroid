package io.github.muntashirakon.adb

import com.interviewassistant.android.CancellableAdbCall
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.SSLContext

class EmbeddedAdbTransportTest {
    @Test fun nonAdbPortCannotBecomeConnected() = fakePeer({ socket ->
        socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
    }) { connection ->
        val stages = mutableListOf<AdbConnection.ConnectStage>()
        val failure = assertThrows(IOException::class.java) {
            connection.connect(3, SECONDS, true) { stages.add(it) }
        }
        assertTrue("Preserves the transport error from the reader thread", failure.cause is IOException)
        assertEquals(listOf(AdbConnection.ConnectStage.ADB_STLS), stages)
        assertFalse(connection.isConnectionEstablished)
    }

    @Test fun plaintextAdbCannotBecomeConnected() = fakePeer({ socket ->
        socket.getOutputStream().write(AdbProtocol.generateConnect(API))
    }) { connection ->
        assertThrows(IOException::class.java) { connection.connect(3, SECONDS, true) }
        assertFalse(connection.isConnectionEstablished)
    }

    @Test fun authorizationRejectionDoesNotSendLegacyKeyOrSignature() = fakePeer({ socket ->
        socket.getOutputStream().write(AdbProtocol.generateAuth(AdbProtocol.ADB_AUTH_TOKEN, ByteArray(20)))
        assertEquals(-1, socket.getInputStream().read())
    }) { connection ->
        assertThrows(AdbAuthenticationFailedException::class.java) { connection.connect(3, SECONDS, true) }
        assertFalse(connection.isConnectionEstablished)
    }

    @Test fun silentPeerTimesOutAndClosingReleasesSocket() = fakePeer({ socket ->
        assertEquals(-1, socket.getInputStream().read())
    }) { connection ->
        assertFalse(connection.connect(250, MILLISECONDS, true))
        assertFalse(connection.isConnectionEstablished)
    }

    @Test fun cancelledConnectClosesPendingSocket() {
        val receivedConnect = CountDownLatch(1)
        fakePeer({ socket ->
            receivedConnect.countDown()
            assertEquals(-1, socket.getInputStream().read())
        }) { connection ->
            val connecting = FutureTask {
                assertThrows(InterruptedException::class.java) { connection.connect(30, SECONDS, true) }
            }
            val worker = Thread(connecting).apply { isDaemon = true; start() }
            try {
                assertTrue(receivedConnect.await(3, SECONDS))
                worker.interrupt()
                connecting.get(3, SECONDS)
                assertFalse(connection.isConnectionEstablished)
            } finally {
                worker.interrupt()
            }
        }
    }

    @Test fun peerDeathDuringConnectFailsWithoutWaitingForDeadline() = fakePeer({ socket ->
        socket.shutdownOutput()
    }) { connection ->
        val closed = CountDownLatch(1)
        connection.setOnConnectionClosed { closed.countDown() }
        val attempt = FutureTask { assertThrows(IOException::class.java) { connection.connect(30, SECONDS, true) } }
        Thread(attempt).apply { isDaemon = true; start() }
        attempt.get(3, SECONDS)
        assertTrue(closed.await(3, SECONDS))
        assertFalse(connection.isConnectionEstablished)
    }

    @Test fun cancellationClosesManagerSocketWhileConnectIsWaitingForPeer() {
        val (keyPair, cert) = identity
        val manager = object : AbsAdbConnectionManager() {
            override fun getPrivateKey() = keyPair.private
            override fun getCertificate() = cert
            override fun getDeviceName() = "Offline test"
        }.apply {
            setApi(API)
            setTimeout(30, SECONDS)
        }
        val aborts = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                listener.soTimeout = 3_000
                Socket().use { transport ->
                    val call = CancellableAdbCall(aborts)
                    assertTrue(call.register(transport))
                    val attempt = FutureTask {
                        assertThrows(IOException::class.java) {
                            manager.connect(listener.inetAddress.hostAddress!!, listener.localPort, transport)
                        }
                    }
                    Thread(attempt).apply { isDaemon = true; start() }
                    listener.accept().use { peer ->
                        peer.soTimeout = 3_000
                        val hello = AdbProtocol.Message.parse(peer.getInputStream(),
                            AdbProtocol.A_VERSION_SKIP_CHECKSUM, 4096)
                        assertEquals(AdbProtocol.A_CNXN, hello.command)
                        call.cancel()
                        assertEquals(-1, peer.getInputStream().read())
                        attempt.get(3, SECONDS)
                        assertFalse(manager.isConnected)
                    }
                }
            }
        } finally {
            aborts.shutdownNow()
            manager.disconnect()
        }
    }

    @Test fun cancellationUnblocksPairingTlsHandshakeWithoutInterruptingWorker() {
        val (keyPair, cert) = identity
        val aborts = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                listener.soTimeout = 3_000
                Socket().use { transport ->
                    val call = CancellableAdbCall(aborts)
                    assertTrue(call.register(transport))
                    val attempt = FutureTask {
                        PairingConnectionCtx(listener.inetAddress.hostAddress!!, listener.localPort,
                            ByteArray(6), KeyPair(keyPair.private, cert), "Offline test", SSLContext.getDefault(),
                        ).use { pairing ->
                            assertThrows(IOException::class.java) { pairing.start(transport) }
                            assertFalse(Thread.currentThread().isInterrupted)
                        }
                    }
                    Thread(attempt).apply { isDaemon = true; start() }
                    listener.accept().use { peer ->
                        peer.soTimeout = 3_000
                        assertEquals(22, peer.getInputStream().read()) // TLS handshake record
                        call.cancel()
                        attempt.get(3, SECONDS)
                        assertTrue(transport.isClosed)
                    }
                }
            }
        } finally {
            aborts.shutdownNow()
        }
    }

    private fun fakePeer(respond: (Socket) -> Unit, exercise: (AdbConnection) -> Unit) {
        val (keyPair, cert) = identity
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val peer = FutureTask {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val hello = AdbProtocol.Message.parse(socket.getInputStream(),
                        AdbProtocol.A_VERSION_SKIP_CHECKSUM, 4096)
                    assertEquals(AdbProtocol.A_CNXN, hello.command)
                    respond(socket)
                }
            }
            Thread(peer).apply { isDaemon = true; start() }
            AdbConnection.Builder("127.0.0.1", listener.localPort).setApi(API)
                .setPrivateKey(keyPair.private).setCertificate(cert).build().use(exercise)
            peer.get(6, SECONDS)
        }
    }

    private companion object {
        const val API = 33
        val identity by lazy {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val name = X500Name("CN=Local unit test")
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
            val cert = JcaX509CertificateConverter().getCertificate(JcaX509v3CertificateBuilder(
                name, BigInteger.ONE, Date(0), Date(4_102_444_800_000L), name, pair.public,
            ).build(signer))
            pair to cert
        }
    }
}
