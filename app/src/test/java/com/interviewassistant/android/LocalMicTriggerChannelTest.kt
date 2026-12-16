package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production-path regressions for the opt-in local microphone trigger channel:
 * non-blocking stop while decode() is blocked (including conflict/destroy paths), confirmed exit
 * before re-entry, late-callback/PCM isolation, model release, and permission denial without
 * opening capture/model resources.
 */
class LocalMicTriggerChannelTest {

    @Test
    fun permissionDeniedStartFailsBeforeOpeningCaptureOrDecoder() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        var captureCreates = 0
        var decoderOpens = 0
        val channel = LocalMicTriggerChannel(
            openDecoder = {
                decoderOpens++
                FakeDecoder()
            },
            openCapture = {
                captureCreates++
                LocalMicCaptureResult.Ready(IdleCapture())
            },
            permissionGranted = { false },
            onStatus = { statuses += it },
            onUtterance = {},
        )

        assertFalse(channel.start())
        assertTrue(statuses.lastOrNull().orEmpty().contains("麦克风权限"))
        assertEquals(0, captureCreates)
        assertEquals(0, decoderOpens)
        assertFalse(channel.isRunning())
        assertTrue(channel.hasExited())
    }

    @Test
    fun blockingDecodeStopIsNonBlockingRejectsReentryAndDropsLateResult() {
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val capturedPcm = Collections.synchronizedList(mutableListOf<ByteArray>())
        val decoderA = FakeDecoder(
            block = releaseDecode,
            started = decodeStarted,
            capturedPcm = capturedPcm,
        )
        val captureA = ScriptedCapture()
        val captureACreates = AtomicInteger(0)
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val channelA = LocalMicTriggerChannel(
            openDecoder = { decoderA },
            openCapture = {
                captureACreates.incrementAndGet()
                LocalMicCaptureResult.Ready(captureA)
            },
            onStatus = { statuses += it },
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )
        var captureBCreates = 0
        var decoderBOpens = 0
        val captureB = IdleCapture()
        val decoderB = FakeDecoder()
        val channelB = LocalMicTriggerChannel(
            openDecoder = {
                decoderBOpens++
                decoderB
            },
            openCapture = {
                captureBCreates++
                LocalMicCaptureResult.Ready(captureB)
            },
            onStatus = {},
            onUtterance = {},
        )

        try {
            assertTrue(channelA.start())
            assertTrue("decoder should receive a segmented utterance", decodeStarted.await(2, TimeUnit.SECONDS))
            val pcmRef = capturedPcm.first()
            assertFalse("PCM should contain captured speech before stop", pcmRef.all { it == 0.toByte() })

            val stopStart = System.nanoTime()
            channelA.stop()
            val stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart)
            assertTrue("stop must not block the UI while decode() is blocked, took ${stopMs}ms", stopMs < 500)
            assertFalse(channelA.isRunning())
            assertTrue(channelA.isExiting())
            assertFalse(channelA.hasExited())
            assertEquals("exit callback must wait for decoder exit", 1L, exitLatch.count)
            assertEquals("decoder must not be closed concurrently with decode()", 0, decoderA.closeCalls.get())

            // A different channel instance must be refused until the old workers confirm exit.
            assertFalse(channelB.start())
            assertEquals(0, captureBCreates)
            assertEquals(0, decoderBOpens)
            assertFalse(channelB.isRunning())
            assertTrue(channelB.hasExited())
            // The same channel also refuses repeated re-entry while its decoder is still blocked.
            repeat(3) { assertFalse(channelA.start()) }
            assertTrue(statuses.any { it.contains("安全退出") })
            assertEquals("refused re-entry must not open another capture", 1, captureACreates.get())
            channelA.stop(notify = false) // repeated stop remains a non-blocking no-op

            releaseDecode.countDown()
            assertTrue("old channel should confirm exit after decode returns", exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channelA.awaitExitedForTest(2_000))
            assertTrue(channelA.hasExited())
            assertFalse(channelA.isRunning())
            assertEquals(1, decoderA.closeCalls.get())
            assertTrue("decoded PCM must be wiped after late decode returns", pcmRef.all { it == 0.toByte() })
            assertTrue("late decoded text must not be delivered after stop", utterances.isEmpty())
            assertEquals(1, captureA.releases.get())

            // Only after confirmed exit may a new local-mic channel start.
            assertTrue(channelB.start())
            assertTrue(channelB.isRunning())
            channelB.stop()
            assertTrue(channelB.awaitExitedForTest(2_000))
            assertEquals("decoderB must not decode after immediate stop", 0, decoderB.decodeCalls.get())
            assertEquals("decoderB must only close a model it actually opened", decoderBOpens, decoderB.closeCalls.get())
            assertEquals(1, captureB.releases.get())
        } finally {
            releaseDecode.countDown()
            runCatching { channelA.stop(notify = false) }
            runCatching { channelB.stop(notify = false) }
            channelA.awaitExitedForTest(2_000)
            channelB.awaitExitedForTest(2_000)
        }
    }

    @Test
    fun meetingCaptureConflictDuringBlockingDecodeStopsWithoutOverlapAndDropsResult() {
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val conflict = AtomicBoolean(false)
        val conflictReported = CountDownLatch(1)
        val capturedPcm = Collections.synchronizedList(mutableListOf<ByteArray>())
        val decoder = FakeDecoder(
            block = releaseDecode,
            started = decodeStarted,
            capturedPcm = capturedPcm,
        )
        val capture = ScriptedCapture()
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val channel = LocalMicTriggerChannel(
            openDecoder = { decoder },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            meetingCaptureRunning = { conflict.get() },
            onStatus = { if (it.contains("冲突")) conflictReported.countDown() },
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )

        try {
            assertTrue(channel.start())
            assertTrue(decodeStarted.await(2, TimeUnit.SECONDS))
            val pcmRef = capturedPcm.first()

            conflict.set(true)
            assertTrue(
                "capture reader must notice meeting-capture conflict while decode is blocked",
                conflictReported.await(2, TimeUnit.SECONDS),
            )
            assertTrue(channel.isExiting())
            assertFalse(channel.isRunning())
            assertFalse(channel.hasExited())
            assertEquals("conflict stop must not close the decoder during decode()", 0, decoder.closeCalls.get())
            assertEquals("conflict exit callback must wait for decoder worker", 1L, exitLatch.count)
            assertFalse("re-entry must be refused while conflict-exiting decode is blocked", channel.start())

            releaseDecode.countDown()
            assertTrue(exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertEquals("decoder closes only after its blocked decode returns", 1, decoder.closeCalls.get())
            assertTrue("conflict must drop late decoded text", utterances.isEmpty())
            assertTrue("conflict must wipe in-flight PCM", pcmRef.all { it == 0.toByte() })
            assertEquals(1, capture.releases.get())
        } finally {
            releaseDecode.countDown()
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }
    }

    @Test
    fun stopWhileModelOpeningClosesLateDecoderWithoutDecoding() {
        val openStarted = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val decoder = FakeDecoder()
        val capture = IdleCapture()
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val channel = LocalMicTriggerChannel(
            openDecoder = {
                openStarted.countDown()
                releaseOpen.await(2, TimeUnit.SECONDS)
                decoder
            },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            onStatus = {},
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )

        try {
            assertTrue(channel.start())
            assertTrue(openStarted.await(2, TimeUnit.SECONDS))
            val stopStart = System.nanoTime()
            channel.stop()
            val stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart)
            assertTrue("stop must not wait for model opening, took ${stopMs}ms", stopMs < 500)
            assertTrue(channel.isExiting())
            assertFalse(channel.hasExited())
            assertFalse(channel.start())

            releaseOpen.countDown()
            assertTrue(exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertEquals("late opened decoder must be released by its owning worker", 1, decoder.closeCalls.get())
            assertEquals("stopped channel must never decode", 0, decoder.decodeCalls.get())
            assertTrue(utterances.isEmpty())
            assertEquals(1, capture.releases.get())
        } finally {
            releaseOpen.countDown()
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }
    }

    private class FakeDecoder(
        private val block: CountDownLatch? = null,
        private val started: CountDownLatch? = null,
        private val capturedPcm: MutableList<ByteArray>? = null,
        private val result: String = "OK, tell me about HashMap",
    ) : OfflineSpeechDecoder {
        val decodeCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)

        override fun decode(pcm: ByteArray): String {
            decodeCalls.incrementAndGet()
            capturedPcm?.add(pcm)
            started?.countDown()
            block?.await(5, TimeUnit.SECONDS)
            return result
        }

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }

    private class IdleCapture : LocalMicCapture {
        val interrupts = AtomicInteger(0)
        val releases = AtomicInteger(0)
        private val monitor = java.lang.Object()
        @Volatile private var interrupted = false

        override fun startRecording() = Unit

        override fun read(samples: ShortArray, offset: Int, length: Int): Int {
            synchronized(monitor) {
                while (!interrupted && releases.get() == 0) monitor.wait(5)
            }
            return 0
        }

        override fun interrupt() {
            interrupts.incrementAndGet()
            interrupted = true
            synchronized(monitor) { monitor.notifyAll() }
        }

        override fun release() {
            releases.incrementAndGet()
            synchronized(monitor) { monitor.notifyAll() }
        }
    }

    /** Feeds 6 loud chunks (600ms) then 7 silent chunks so the real SpeechSegmenter emits one segment. */
    private class ScriptedCapture(
        private val loudChunks: Int = 6,
        private val quietChunks: Int = 7,
    ) : LocalMicCapture {
        val startedFlag = AtomicBoolean(false)
        val interrupts = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val readCalls = AtomicInteger(0)
        private val monitor = java.lang.Object()
        @Volatile private var interrupted = false

        override fun startRecording() {
            startedFlag.set(true)
        }

        override fun read(samples: ShortArray, offset: Int, length: Int): Int {
            val call = readCalls.getAndIncrement()
            if (call < loudChunks) {
                for (i in 0 until length) samples[offset + i] = 1000
                return length
            }
            if (call < loudChunks + quietChunks) {
                for (i in 0 until length) samples[offset + i] = 0
                return length
            }
            synchronized(monitor) {
                // Bounded wait so the reader periodically returns to its conflict/stop checks.
                if (!interrupted && releases.get() == 0) monitor.wait(5)
            }
            return 0
        }

        override fun interrupt() {
            interrupts.incrementAndGet()
            interrupted = true
            synchronized(monitor) { monitor.notifyAll() }
        }

        override fun release() {
            releases.incrementAndGet()
            synchronized(monitor) { monitor.notifyAll() }
        }
    }
}
