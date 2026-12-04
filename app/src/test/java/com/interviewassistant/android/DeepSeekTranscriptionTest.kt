package com.interviewassistant.android

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DeepSeekTranscriptionTest {
    @Test fun stoppingLongQuestionClearsPartialWithoutFinalizing() {
        val client = OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"text\":\"unfinished\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            repeat(600) { session.sendAudio(ShortArray(320) { 1000 }, 320) }
            awaitCondition { TranscriptStore.state.value.partial == "unfinished" }
            assertEquals(AssistPipelineStage.SPEECH_SEGMENT_READY, TranscriptStore.state.value.stage)
            session.stop()
            repeat(35) { session.sendAudio(ShortArray(320), 320) }
            assertEquals("", TranscriptStore.state.value.partial)
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
            assertFalse(TranscriptStore.state.value.active)
        } finally { session.stop(); client.dispatcher.executorService.shutdown() }
    }
    @Test fun hardCutRemainsPartialUntilSilenceAndFinalizesOnlyOnce() {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            val number = requests.incrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"text\":\"part$number\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            repeat(600) { session.sendAudio(ShortArray(320) { 1000 }, 320) }
            awaitCondition { TranscriptStore.state.value.partial == "part1" }
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
            repeat(600) { session.sendAudio(ShortArray(320) { 1000 }, 320) }
            awaitCondition { TranscriptStore.state.value.partial == "part1 part2" }
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
            // Exact hard-cut ending: silence marks completion without another ASR request.
            repeat(35) { session.sendAudio(ShortArray(320), 320) }
            awaitCondition { TranscriptStore.state.value.finalizedCount == before + 1 }
            assertEquals(AssistPipelineStage.TRANSCRIPT_FINALIZED, TranscriptStore.state.value.stage)
            assertEquals("part1 part2", TranscriptStore.state.value.finalized.last())
            assertEquals("", TranscriptStore.state.value.partial)
            assertEquals(2, requests.get())
            utterance(session)
            awaitCondition { TranscriptStore.state.value.finalizedCount == before + 2 }
            assertEquals("part3", TranscriptStore.state.value.finalized.last())
        } finally { session.stop(); client.dispatcher.executorService.shutdown() }
    }

    @Test fun failedLongQuestionIsDiscardedAndNextQuestionIsIndependent() {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            val number = requests.incrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                .code(if (number == 2) 500 else 200).message("test")
                .body("{\"text\":\"part$number\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            repeat(600) { session.sendAudio(ShortArray(320) { 1000 }, 320) }
            awaitCondition { TranscriptStore.state.value.partial == "part1" }
            utterance(session) // remainder of same long question fails
            awaitCondition { TranscriptStore.state.value.status.contains("500") }
            assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
            assertEquals("", TranscriptStore.state.value.partial)
            utterance(session)
            awaitCondition { TranscriptStore.state.value.finalizedCount == before + 1 }
            assertEquals("part3", TranscriptStore.state.value.finalized.last())
        } finally { session.stop(); client.dispatcher.executorService.shutdown() }
    }
    private fun utterance(session: DeepSeekTranscription) {
        repeat(20) { session.sendAudio(ShortArray(320) { 1000 }, 320) }
        repeat(35) { session.sendAudio(ShortArray(320), 320) }
    }
    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition())
    }

    @Test fun queuedUtterancesSubmitSeriallyAndFinalizeInOrder() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            val number = requests.incrementAndGet()
            if (number == 1) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"text\":\"segment$number\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            utterance(session)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(AssistPipelineStage.ASR_IN_FLIGHT, TranscriptStore.state.value.stage)
            utterance(session)
            assertEquals(1, requests.get())
            release.countDown()
            awaitCondition { TranscriptStore.state.value.finalizedCount == before + 2 }
            assertEquals(listOf("segment1", "segment2"), TranscriptStore.state.value.finalized.takeLast(2))
            assertTrue(TranscriptStore.state.value.active)
        } finally { release.countDown(); session.stop(); client.dispatcher.executorService.shutdown() }
    }

    @Test fun silenceIsIdleAndQuotaStopsQueuedUploads() {
        val requests = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(429).message("quota")
                .body("{}".toResponseBody()).build()
        }.build()
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            repeat(3000) { session.sendAudio(ShortArray(1600), 1600) } // five minutes idle
            assertEquals(0, requests.get())
            assertEquals(AssistPipelineStage.WAITING_FOR_SPEECH, TranscriptStore.state.value.stage)
            utterance(session)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            utterance(session)
            release.countDown()
            awaitCondition { !TranscriptStore.state.value.active }
            assertEquals(1, requests.get())
            assertTrue(TranscriptStore.state.value.status.contains("429"))
            assertEquals(AssistPipelineStage.ASR_ERROR, TranscriptStore.state.value.stage)
            utterance(session)
            assertEquals(1, requests.get())
        } finally { release.countDown(); session.stop(); client.dispatcher.executorService.shutdown() }
    }

    @Test fun emptyRecognitionHasAVisibleNoTextStageAndSilenceNeverUploads() {
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"text\":\"\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            repeat(1000) { session.sendAudio(ShortArray(320), 320) }
            assertEquals(0, requests.get())
            assertEquals(AssistPipelineStage.WAITING_FOR_SPEECH, TranscriptStore.state.value.stage)
            utterance(session)
            awaitCondition { TranscriptStore.state.value.stage == AssistPipelineStage.ASR_NO_TEXT }
            assertEquals(1, requests.get())
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
        } finally { session.stop(); client.dispatcher.executorService.shutdown() }
    }

    @Test fun pauseDiscardsLateResultAndQueuedAudio() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet(); entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{\"text\":\"late\"}".toResponseBody()).build()
        }.build()
        val before = TranscriptStore.state.value.finalizedCount
        val session = DeepSeekTranscription(Credentials(deepSeekKey = "offline-test"), client)
        try {
            utterance(session)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            utterance(session)
            session.stop()
            release.countDown()
            awaitCondition { client.dispatcher.runningCallsCount() == 0 }
            assertEquals(before, TranscriptStore.state.value.finalizedCount)
            assertEquals(1, requests.get())
        } finally { release.countDown(); session.stop(); client.dispatcher.executorService.shutdown() }
    }
}
