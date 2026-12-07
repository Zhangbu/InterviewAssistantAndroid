package com.interviewassistant.android

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class OfflineAsrPipelineTest {
    @Test fun firstQuestionIsBufferedDuringModelLoadAndSubmittedOnce() {
        val initializing = CountDownLatch(1)
        val allowInitialization = CountDownLatch(1)
        val recognized = AtomicInteger()
        val initialCount = TranscriptStore.state.value.finalizedCount
        val queue = QuestionQueue().apply { baseline(initialCount) }
        val aiRequests = mutableListOf<String>()
        val session = OfflineAsrTranscription({
            initializing.countDown()
            check(allowInitialization.await(5, SECONDS))
            decoder {
                if (recognized.incrementAndGet() == 1) "<|zh|><|Speech|>聊一聊什么是 JUC。" else "<|nospeech|><|BGM|>"
            }
        }, {})
        try {
            assertTrue("model should load before any PCM arrives", initializing.await(5, SECONDS))
            feedQuestion(session, chunkSize = 217)
            assertEquals(0, recognized.get())
            allowInitialization.countDown()
            val finalized = awaitState { it.finalizedCount == initialCount + 1 }
            repeat(2) {
                queue.collectCorrected(finalized.finalized, finalized.finalizedCount, "")
                queue.next()?.let(aiRequests::add)
            }
            assertEquals(listOf("聊一聊什么是 JUC。"), aiRequests)

            feedQuestion(session, chunkSize = 1600)
            val blank = awaitState { it.stage == AssistPipelineStage.ASR_NO_TEXT }
            queue.collectCorrected(blank.finalized, blank.finalizedCount, "")
            assertEquals(initialCount + 1, blank.finalizedCount)
            assertNull(queue.next())
        } finally {
            allowInitialization.countDown()
            session.stop()
        }
    }

    @Test fun stoppedDecodeCannotPublishIntoNextSession() {
        val enteredDecode = CountDownLatch(1)
        val allowDecode = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val initialCount = TranscriptStore.state.value.finalizedCount
        val session = OfflineAsrTranscription({
            decoder(onClose = closed::countDown) {
                enteredDecode.countDown()
                check(allowDecode.await(5, SECONDS))
                "Why?"
            }
        }, {})
        try {
            feedQuestion(session)
            assertTrue(enteredDecode.await(5, SECONDS))
            session.stop()
            val replacement = OfflineAsrTranscription({ decoder { error("no speech expected") } }, {})
            try {
                allowDecode.countDown()
                assertTrue(closed.await(5, SECONDS))
                assertEquals(initialCount, TranscriptStore.state.value.finalizedCount)
                assertTrue(TranscriptStore.state.value.active)
            } finally {
                replacement.stop()
            }
        } finally {
            allowDecode.countDown()
            session.stop()
        }
    }

    @Test fun hardCutPublishesAContinuationThenFinalizesTheWholeQuestionBeforeTheFollowup() {
        val decoded = AtomicInteger()
        val before = TranscriptStore.state.value.finalizedCount
        val session = OfflineAsrTranscription({
            decoder {
                when (decoded.incrementAndGet()) {
                    1 -> "请解释 Java 的线程池"
                    2 -> "线程池如何拒绝任务。"
                    else -> "那队列呢？"
                }
            }
        }, {})
        try {
            val voiced = ShortArray(1600) { if (it % 2 == 0) 1200 else -1200 }
            repeat(120) { session.sendAudio(voiced, voiced.size) }
            val continuation = awaitState { it.partial.isNotBlank() }
            assertEquals(before, continuation.finalizedCount)
            repeat(8) { session.sendAudio(voiced, voiced.size) }
            repeat(7) { session.sendAudio(ShortArray(1600), 1600) }
            feedQuestion(session)
            val state = awaitState { it.finalizedCount == before + 2 }
            val queue = QuestionQueue().apply { baseline(before) }
            queue.collect(state.finalized, state.finalizedCount)
            assertEquals("请解释 Java 的线程池如何拒绝任务。", queue.next())
            assertEquals("那队列呢？", queue.next())
            assertNull(queue.next())
        } finally {
            session.stop()
        }
    }

    @Test fun overloadDrainsTheAcceptedSegmentsInOrderThenPauses() {
        val enteredDecode = CountDownLatch(1)
        val allowDecode = CountDownLatch(1)
        val decoded = AtomicInteger()
        val initialCount = TranscriptStore.state.value.finalizedCount
        val session = OfflineAsrTranscription({
            decoder {
                val id = decoded.incrementAndGet()
                if (id == 1) {
                    enteredDecode.countDown()
                    check(allowDecode.await(5, SECONDS))
                }
                "Question $id?"
            }
        }, {})
        try {
            feedQuestion(session)
            assertTrue(enteredDecode.await(5, SECONDS))
            repeat(34) { feedQuestion(session) }
            allowDecode.countDown()
            val state = awaitState { it.stage == AssistPipelineStage.ASR_ERROR }
            assertEquals(33, decoded.get())
            assertEquals(initialCount + 33, state.finalizedCount)
            assertEquals((1..33).map { "Question $it?" }, state.finalized.takeLast(33))
            assertFalse(state.active)
        } finally {
            allowDecode.countDown()
            session.stop()
        }
    }

    private fun decoder(onClose: () -> Unit = {}, decode: () -> String) = object : OfflineSpeechDecoder {
        override fun decode(pcm: ByteArray) = decode()
        override fun close() = onClose()
    }

    private fun feedQuestion(session: OfflineAsrTranscription, chunkSize: Int = 1600) {
        val waveform = ShortArray(16_000) { if (it < 6400) (if (it % 2 == 0) 1200 else -1200) else 0 }
        val tail = waveform + ShortArray(3200)
        for (offset in tail.indices step chunkSize) {
            val chunk = tail.copyOfRange(offset, minOf(offset + chunkSize, tail.size))
            session.sendAudio(chunk, chunk.size)
        }
    }

    private fun awaitState(predicate: (TranscriptState) -> Boolean) = runBlocking {
        withTimeout(5000) { TranscriptStore.state.first(predicate) }
    }
}
