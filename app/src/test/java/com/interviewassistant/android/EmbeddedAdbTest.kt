package com.interviewassistant.android

import io.github.muntashirakon.adb.AdbConnection.ConnectStage
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class EmbeddedAdbTest {
    @Test fun cachedPortRequiresARecentValidSuccess() {
        val now = 100_000_000L
        assertEquals(37123, CachedAdbPort(37123, now - 1).usablePort(now))
        assertNull(CachedAdbPort(37123, now - 86_400_000).usablePort(now))
        assertNull(CachedAdbPort(37123, now + 1).usablePort(now))
        assertNull(CachedAdbPort(5555, now).usablePort(now))
        assertNull(CachedAdbPort(0, 0).usablePort(now))
    }

    @Test fun cachedTransportFailureFallsThroughAndAllowsAnotherSocket() {
        val call = CancellableAdbCall(Executor { it.run() })
        val failedSocket = Closeable { }
        call.connectStage = io.github.muntashirakon.adb.AdbConnection.ConnectStage.TCP
        var fallbackCount = 0
        assertFalse(tryAdbEndpoint(call, {
            assertTrue(call.register(failedSocket))
            call.release(failedSocket)
            throw java.net.ConnectException()
        }) { _, _ -> fallbackCount++ })
        assertEquals(1, fallbackCount)
        assertTrue(call.register(Closeable { }))
        call.cancel()
    }

    @Test fun cachedAttemptFailureAfterCancellationDoesNotFallThrough() {
        val call = CancellableAdbCall(Executor { it.run() })
        assertThrows(InterruptedException::class.java) {
            tryAdbEndpoint(call, {
                call.cancel()
                throw java.net.SocketException()
            }) { _, _ -> fail("Cancelled operation must not invalidate or retry the cached port") }
        }
    }

    @Test fun onlySuccessfulCurrentPublicationCanSaveCachedPort() {
        val call = CancellableAdbCall(Executor { it.run() })
        var saved: CachedAdbPort? = null
        assertTrue(tryAdbEndpoint(call, {
            assertTrue(call.stagePublication { saved = CachedAdbPort(37123, 1000) })
        }) { _, _ -> fail("Successful cached connection should not fall through") })
        assertNull(saved)
        assertTrue(call.complete())
        assertEquals(37123, saved?.usablePort(1000))

        val cancelled = CancellableAdbCall(Executor { it.run() })
        assertTrue(cancelled.stagePublication { saved = CachedAdbPort(37124, 1001) })
        cancelled.cancel()
        assertFalse(cancelled.complete())
        assertEquals(37123, saved?.usablePort(1001))
    }

    private val own = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))

    @Test fun aCandidateThatCompletesAfterTheDeadlineCannotReportSuccess() {
        val call = CancellableAdbCall(Executor { it.run() })
        LocalAdbDiscovery(setOf(own)).use { discovery ->
            assertTrue(discovery.offer(own, 37123))
            assertThrows(SocketTimeoutException::class.java) {
                discovery.connect(call, 100, { _, budget -> Thread.sleep(budget + 10) }) { _, _ -> }
            }
        }
    }

    @Test fun withdrawnCandidateCannotPublishAndDiscoveryFallsBackToAnotherService() {
        val call = CancellableAdbCall(Executor { it.run() })
        val attempts = mutableListOf<Int>()
        LocalAdbDiscovery(setOf(own)).use { discovery ->
            assertTrue(discovery.offer(own, 37123, "stale"))
            assertTrue(discovery.offer(own, 37124, "current"))
            discovery.connect(call, 2_000, { target, _ ->
                attempts += target.second
                if (target.second == 37123) discovery.remove("stale")
            }) { _, _ -> fail("A withdrawn but authenticated service must not publish as ready") }
        }
        assertEquals(listOf(37123, 37124), attempts)
    }

    @Test fun discoveryTriesNewPortAfterStaleEndpointFails() {
        val call = CancellableAdbCall(Executor { it.run() })
        val attempts = mutableListOf<Pair<String, Int>>()
        val stale = ConnectException()
        val failures = mutableListOf<Pair<ConnectStage, Exception>>()
        var savedPort: Int? = null

        LocalAdbDiscovery(setOf(own)).use { discovery ->
            assertTrue(discovery.offer(own, 37123))
            assertTrue(discovery.offer(own, 37124))
            discovery.connect(call, 2_000, { target, _ ->
                attempts.add(target)
                call.connectStage = ConnectStage.TCP
                if (target.second == 37123) throw stale
                assertTrue(call.stagePublication { savedPort = target.second })
            }) { stage, error -> failures.add(stage to error) }
        }

        assertEquals(listOf(own.hostAddress to 37123, own.hostAddress to 37124), attempts)
        assertEquals(listOf(ConnectStage.TCP to stale), failures)
        assertNull(savedPort)
        assertTrue(call.complete())
        assertEquals(37124, savedPort)
    }

    @Test fun discoveryWaitsForCandidateAnnouncedAfterFailure() {
        val call = CancellableAdbCall(Executor { it.run() })
        val failed = CountDownLatch(1)
        LocalAdbDiscovery(setOf(own)).use { discovery ->
            assertTrue(discovery.offer(own, 37123))
            val worker = FutureTask {
                val attempts = mutableListOf<Int>()
                discovery.connect(call, 5_000, { target, _ ->
                    attempts.add(target.second)
                    if (target.second == 37123) throw ConnectException()
                }) { _, _ -> failed.countDown() }
                attempts.toList()
            }
            Thread(worker).apply { isDaemon = true; start() }
            assertTrue(failed.await(2, TimeUnit.SECONDS))
            assertTrue(discovery.offer(own, 37124))
            assertEquals(listOf(37123, 37124), worker.get(2, TimeUnit.SECONDS))
        }
    }

    @Test fun discoveryRejectsNonlocalExcludedInvalidAndDuplicateEndpointsAndCapsAttempts() {
        val call = CancellableAdbCall(Executor { it.run() })
        val other = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 2))
        val ports = 37123..37130
        val attempts = mutableListOf<Int>()
        val failed = ConnectException()

        LocalAdbDiscovery(setOf(own), excludedPort = 37122).use { discovery ->
            assertFalse(discovery.offer(other, ports.first))
            assertFalse(discovery.offer(null, ports.first))
            assertFalse(discovery.offer(own, 37122))
            assertFalse(discovery.offer(own, 5555))
            assertFalse(discovery.offer(own, -1))
            for (port in ports) {
                assertTrue(discovery.offer(own, port))
                assertFalse(discovery.offer(own, port))
            }
            assertFalse(discovery.offer(own, ports.last + 1))
            assertSame(failed, assertThrows(ConnectException::class.java) {
                discovery.connect(call, 2_000, { target, _ ->
                    attempts.add(target.second)
                    throw failed
                }) { _, _ -> }
            })
        }
        assertEquals(ports.toList(), attempts)
    }

    @Test fun cancellingDiscoveryClosesQueueAndSocketAndDiscardsStagedSuccess() {
        val call = CancellableAdbCall(Executor { it.run() })
        val discovery = LocalAdbDiscovery(setOf(own))
        val socket = Socket()
        var savedPort: Int? = null
        var connected = false
        assertTrue(call.register(discovery))
        assertTrue(discovery.offer(own, 37123))
        assertTrue(discovery.offer(own, 37124))

        assertThrows(InterruptedException::class.java) {
            discovery.connect(call, 2_000, { target, _ ->
                assertEquals(37123, target.second)
                assertTrue(call.register(socket))
                assertTrue(call.stagePublication {
                    savedPort = target.second
                    connected = true
                })
                call.cancel()
            }) { _, _ -> fail("Cancellation must not advance to the next candidate") }
        }

        assertTrue(socket.isClosed)
        assertFalse(discovery.offer(own, 37125))
        assertFalse(call.complete())
        assertNull(savedPort)
        assertFalse(connected)
    }

    @Test(timeout = 3_000) fun discoveryTimesOutWithoutAnEndpoint() {
        val call = CancellableAdbCall(Executor { it.run() })
        LocalAdbDiscovery(setOf(own)).use { discovery ->
            assertThrows(SocketTimeoutException::class.java) {
                discovery.connect(call, 30, { _, _ -> fail("No candidate was offered") }) { _, _ ->
                    fail("No connection was attempted")
                }
            }
        }
    }

    @Test fun connectionDiagnosticUsesStageAndCauseClassOnly() {
        val cause = javax.net.ssl.SSLHandshakeException("sensitive cause detail")
        val failure = java.io.IOException("sensitive wrapper detail", cause)
        assertEquals(
            "stage=TLS_HANDSHAKE error=SSLHandshakeException",
            connectDiagnostic(io.github.muntashirakon.adb.AdbConnection.ConnectStage.TLS_HANDSHAKE, failure),
        )
    }

    @Test fun discoveryTimeoutExplainsServiceReadinessWithoutAskingToPairAgain() {
        val guidance = connectFailureGuidance(ConnectStage.DISCOVERY, SocketTimeoutException())

        assertTrue(guidance.contains("无线调试"))
        assertTrue(guidance.contains("Wi-Fi"))
        assertTrue(guidance.contains("主页面"))
        assertTrue(guidance.contains("配对身份会保留"))
        assertFalse(guidance.contains("请重新配对"))
    }

    private val apk = "/data/app/~~example==/com.interviewassistant.android-example==/base.apk"
    private val session = "0123456789abcdef0123456789abcdef"

    @Test fun codeIsExactlySixAsciiDigits() {
        assertTrue(PairingInput.isValidCode("012345"))
        listOf("12345", "1234567", "１２３４５６", "12345\n", " 123456").forEach {
            assertFalse(PairingInput.isValidCode(it))
        }
    }

    @Test fun portMustBeLocalNumericAndNotLegacyAdb() {
        assertTrue(PairingInput.isValidPort("37123"))
        listOf("0", "65536", "5555", "+123", "1.2.3.4:1234", "1234;id", "-1").forEach {
            assertFalse(PairingInput.isValidPort(it))
        }
    }

    @Test fun optionalConnectPortUsesDiscoveryOnlyForBlankInput() {
        assertNull(PairingInput.parseOptionalPort(" \t"))
        assertEquals(37123, PairingInput.parseOptionalPort(" 37123 "))
        listOf("3712x", "5555", "65536", "192.0.2.1:37123").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { PairingInput.parseOptionalPort(invalid) }
        }
    }

    @Test fun fixedCommandRejectsShellMetacharactersAndTraversal() {
        val command = EmbeddedAdbCommand.bootstrap(apk, session)
        assertEquals(listOf("trap '' HUP;", "exec", "env", "CLASSPATH=$apk", "/system/bin/app_process", "/system/bin",
            "com.interviewassistant.android.EmbeddedCaptureBootstrap", apk, session), command)
        listOf("$apk;id", "/data/app/../tmp/base.apk", "/data/app/a\nb/base.apk", "/tmp/base.apk").forEach {
            assertThrows(IllegalArgumentException::class.java) { EmbeddedAdbCommand.bootstrap(it, session) }
        }
        assertThrows(IllegalArgumentException::class.java) { EmbeddedAdbCommand.bootstrap(apk, "\$(id)") }
    }

    @Test fun readinessIsBoundedAndMustBeAValidPort() {
        assertEquals(37123, EmbeddedCaptureProtocol.readyPort("IA_READY 37123"))
        listOf("IA_READY 5555", "IA_READY 0", "wrong 37123", "IA_READY 37123 ").forEach {
            assertThrows(IllegalArgumentException::class.java) { EmbeddedCaptureProtocol.readyPort(it) }
        }
        assertThrows(IllegalStateException::class.java) {
            EmbeddedCaptureProtocol.readLine(ByteArrayInputStream("IA_READY".toByteArray()), 48)
        }
        assertThrows(IllegalStateException::class.java) {
            EmbeddedCaptureProtocol.readLine(ByteArrayInputStream(ByteArray(49)), 48)
        }
    }

    @Test fun timeoutWinsOnceAndIgnoresStaleConnectCallback() {
        val operation = AdbOperation()
        val timedOut = operation.begin()
        assertTrue(operation.finish(timedOut))
        val retry = operation.begin()
        assertFalse(operation.finish(timedOut))
        assertTrue(operation.finish(retry))
    }

    @Test fun cancelledPairingCannotCompleteAfterNewStart() {
        val operation = AdbOperation()
        val cancelled = operation.begin()
        operation.cancel()
        val active = operation.begin()
        assertFalse(operation.finish(cancelled))
        assertTrue(operation.finish(active))
        assertFalse(operation.finish(active))
    }

    @Test fun pendingTransportIsClosedWhenCancelledBeforeRegistration() {
        val pending = CancellableAdbCall(Executor { it.run() })
        pending.cancel()
        var closed = false

        assertFalse(pending.register(Closeable { closed = true }))
        assertTrue(closed)
        assertFalse(pending.complete())
    }

    @Test fun cancellationClosesRegisteredTransportAndRejectsStaleCompletion() {
        val aborts = mutableListOf<Runnable>()
        val pending = CancellableAdbCall(Executor { aborts.add(it) })
        var closed = false
        var published = false
        assertTrue(pending.register(Closeable { closed = true }))
        assertTrue(pending.stagePublication { published = true })

        pending.cancel()

        assertFalse(closed)
        assertFalse(pending.complete())
        assertFalse(pending.stagePublication { published = true })
        assertFalse(published)
        aborts.single().run()
        assertTrue(closed)
    }

    @Test fun acceptedConnectionTransfersOwnershipWithoutClosingTransport() {
        val pending = CancellableAdbCall(Executor { it.run() })
        var closed = false
        var publications = 0
        assertTrue(pending.register(Closeable { closed = true }))
        assertTrue(pending.stagePublication { publications++ })

        assertEquals(0, publications)
        assertTrue(pending.complete())
        assertFalse(pending.complete())
        pending.cancel()

        assertEquals(1, publications)
        assertFalse(closed)
    }

    @Test fun pcOrShizukuFramesDoNotSatisfyEmbeddedCapture() {
        val shizuku = CaptureState(true, frames = 100, source = "BRIDGE")
        assertFalse(shizuku.hasFramesFrom("EMBEDDED_ADB"))
        assertFalse(shizuku.copy(source = "EMBEDDED_ADB", frames = 0).hasFramesFrom("EMBEDDED_ADB"))
        assertTrue(shizuku.copy(source = "EMBEDDED_ADB").hasFramesFrom("EMBEDDED_ADB"))
        assertFalse(shizuku.copy(source = "EMBEDDED_ADB", running = false).hasFramesFrom("EMBEDDED_ADB"))
    }
}
