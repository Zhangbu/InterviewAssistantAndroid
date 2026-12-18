package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StopAssistCoordinatorTest {
    private fun source(name: String): String = listOf(
        File("src/main/java/com/interviewassistant/android/$name"),
        File("app/src/main/java/com/interviewassistant/android/$name"),
    ).firstOrNull { it.isFile }?.readText() ?: error("$name not found")

    @Test
    fun bankDefaults_duplicateStopTapsCoalesceAndTimeoutResendsWithFreshRequestId() {
        var now = 1_000L
        val coordinator = StopAssistCoordinator(clock = { now }, confirmationTimeoutMs = 3_000L)

        val first = coordinator.beginStop("sess-A", 7L) as StopAssistStartDecision.SendRequest
        assertEquals(1L, first.requestId)
        assertEquals(1_000L, first.stopRequestedAtEpochMs)
        assertEquals(4_000L, first.deadlineEpochMs)

        val duplicate = coordinator.beginStop("sess-A", 7L) as StopAssistStartDecision.AlreadyWaiting
        assertEquals(1L, duplicate.requestId)
        assertEquals(1_000L, duplicate.stopRequestedAtEpochMs)
        val retryWhileWaiting = coordinator.retryPending() as StopAssistStartDecision.AlreadyWaiting
        assertEquals(1L, retryWhileWaiting.requestId)
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_DUE, coordinator.onTimeout(1L))

        now = 3_999L
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_DUE, coordinator.onTimeout(1L))
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_CURRENT, coordinator.onTimeout(99L))

        now = 4_000L
        assertEquals(StopAssistTimeoutResult.MARKED_FAILED, coordinator.onTimeout(1L))
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(1L, "sess-A", 7L))
        val snapshotAfterTimeout = coordinator.snapshot()
        assertEquals("sess-A", snapshotAfterTimeout.sessionId)
        assertFalse(snapshotAfterTimeout.confirmed)
        assertFalse(snapshotAfterTimeout.awaitingConfirmation)
        assertEquals(1_000L, snapshotAfterTimeout.stopRequestedAtEpochMs)

        val resent = coordinator.retryPending() as StopAssistStartDecision.SendRequest
        assertEquals(2L, resent.requestId)
        assertEquals(1_000L, resent.stopRequestedAtEpochMs)
        assertEquals(7_000L, resent.deadlineEpochMs)
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(1L, "sess-A", 7L))
        assertEquals(StopAssistConfirmationResult.IGNORED_SESSION_MISMATCH, coordinator.onServiceConfirmation(2L, "sess-B", 7L))
        assertEquals(StopAssistConfirmationResult.IGNORED_SESSION_MISMATCH, coordinator.onServiceConfirmation(2L, "sess-A", 8L))
        assertEquals(StopAssistConfirmationResult.ACCEPTED, coordinator.onServiceConfirmation(2L, "sess-A", 7L))
        val confirmed = coordinator.snapshot()
        assertEquals(2L, confirmed.requestId)
        assertTrue(confirmed.confirmed)
        assertFalse(confirmed.awaitingConfirmation)
        assertNull(confirmed.deadlineEpochMs)
    }

    @Test
    fun bankDefaults_deliveryFailureServiceRejectionAndDuplicateConfirmationAreDeterministic() {
        var now = 2_000L
        val coordinator = StopAssistCoordinator(clock = { now }, confirmationTimeoutMs = 2_000L)
        val first = coordinator.beginStop("sess-B", 3L) as StopAssistStartDecision.SendRequest
        assertEquals(1L, first.requestId)
        assertEquals(StopAssistTimeoutResult.MARKED_FAILED, coordinator.onDeliveryFailure(1L))
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_CURRENT, coordinator.onDeliveryFailure(1L))
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(1L, "sess-B", 3L))

        val second = coordinator.retryPending() as StopAssistStartDecision.SendRequest
        assertEquals(2L, second.requestId)
        assertEquals(2_000L, second.stopRequestedAtEpochMs)
        assertEquals(StopAssistTimeoutResult.MARKED_FAILED, coordinator.onServiceRejected(2L))
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_CURRENT, coordinator.onServiceRejected(2L))

        val third = coordinator.retryPending() as StopAssistStartDecision.SendRequest
        assertEquals(3L, third.requestId)
        assertEquals(StopAssistConfirmationResult.ACCEPTED, coordinator.onServiceConfirmation(3L, "sess-B", 3L))
        assertEquals(StopAssistConfirmationResult.IGNORED_ALREADY_CONFIRMED, coordinator.onServiceConfirmation(3L, "sess-B", 3L))
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(2L, "sess-B", 3L))
        assertEquals(StopAssistTimeoutResult.IGNORED_ALREADY_CONFIRMED, coordinator.onServiceRejected(3L))
        assertEquals(StopAssistTimeoutResult.IGNORED_NOT_CURRENT, coordinator.onServiceRejected(1L))
        assertEquals(StopAssistTimeoutResult.IGNORED_ALREADY_CONFIRMED, coordinator.onTimeout(3L))

        assertTrue(coordinator.canFlushAndArchive(3L, "sess-B", 3L))
        assertFalse(coordinator.canFlushAndArchive(2L, "sess-B", 3L))
        assertFalse(coordinator.canFlushAndArchive(3L, "sess-B", 4L))
        assertTrue(coordinator.canArchiveConfirmed(3L))

        // Archive failure leaves confirmation intact so retry finishes the flush/archive without re-sending stop.
        val confirmedRetry = coordinator.retryPending() as StopAssistStartDecision.AlreadyConfirmedRetryArchive
        assertEquals(3L, confirmedRetry.requestId)
        assertEquals(2_000L, confirmedRetry.stopRequestedAtEpochMs)
        val duplicateBegin = coordinator.beginStop("sess-B", 3L) as StopAssistStartDecision.AlreadyConfirmedRetryArchive
        assertEquals(3L, duplicateBegin.requestId)
        assertEquals(2_000L, duplicateBegin.stopRequestedAtEpochMs)

        assertFalse(coordinator.onArchiveSuccess(2L))
        assertTrue(coordinator.canFlushAndArchive(3L, "sess-B", 3L))
        assertTrue(coordinator.onArchiveSuccess(3L))
        assertNull(coordinator.retryPending())
        assertFalse(coordinator.canFlushAndArchive(3L, "sess-B", 3L))
        assertFalse(coordinator.onArchiveSuccess(3L))
        assertEquals(StopAssistConfirmationResult.IGNORED_NO_PENDING, coordinator.onServiceConfirmation(3L, "sess-B", 3L))
    }

    @Test
    fun bankDefaults_crossSessionLateConfirmationAndNextSessionIsolationRejectStaleState() {
        var now = 1_000L
        val coordinator = StopAssistCoordinator(clock = { now }, confirmationTimeoutMs = 5_000L)
        val old = coordinator.beginStop("sess-A", 1L) as StopAssistStartDecision.SendRequest
        assertEquals(1L, old.requestId)

        // Switching target invalidates the old session even before invalidate() is called explicitly.
        now = 2_000L
        val current = coordinator.beginStop("sess-B", 2L) as StopAssistStartDecision.SendRequest
        assertEquals(2L, current.requestId)
        assertEquals(2_000L, current.stopRequestedAtEpochMs)
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(old.requestId, "sess-A", 1L))
        assertEquals(StopAssistConfirmationResult.IGNORED_SESSION_MISMATCH, coordinator.onServiceConfirmation(current.requestId, "sess-A", 1L))
        assertFalse(coordinator.canFlushAndArchive(old.requestId, "sess-A", 1L))
        assertFalse(coordinator.canFlushAndArchive(current.requestId, "sess-B", 2L))

        // Explicit invalidation (new session/reset/controller switch) drops even a confirmed stop.
        assertEquals(StopAssistConfirmationResult.ACCEPTED, coordinator.onServiceConfirmation(current.requestId, "sess-B", 2L))
        assertTrue(coordinator.canFlushAndArchive(current.requestId, "sess-B", 2L))
        val generationBefore = coordinator.generationForTest()
        val changed = coordinator.invalidate()
        assertTrue(changed > 0L)
        assertEquals(generationBefore + changed, coordinator.generationForTest())
        assertFalse(coordinator.canFlushAndArchive(current.requestId, "sess-B", 2L))
        assertFalse(coordinator.canArchiveConfirmed(current.requestId))
        assertEquals(StopAssistConfirmationResult.IGNORED_NO_PENDING, coordinator.onServiceConfirmation(current.requestId, "sess-B", 2L))
        assertNull(coordinator.retryPending())

        // Next session gets a fresh request id/timestamp; late replies from previous sessions still fail closed.
        now = 9_000L
        val next = coordinator.beginStop("sess-B", 3L) as StopAssistStartDecision.SendRequest
        assertTrue(next.requestId > current.requestId)
        assertEquals(9_000L, next.stopRequestedAtEpochMs)
        assertEquals(14_000L, next.deadlineEpochMs)
        assertEquals(StopAssistConfirmationResult.IGNORED_STALE_REQUEST, coordinator.onServiceConfirmation(current.requestId, "sess-B", 2L))
        assertEquals(StopAssistConfirmationResult.ACCEPTED, coordinator.onServiceConfirmation(next.requestId, "sess-B", 3L))
        assertTrue(coordinator.canFlushAndArchive(next.requestId, "sess-B", 3L))
        assertFalse(coordinator.canFlushAndArchive(next.requestId, "sess-B", 2L))
    }

    @Test
    fun bankDefaults_stopAssistWiringCoversNonBlockingConfirmationFinalCallbackAndPausedStop() {
        val viewModel = source("InterviewViewModel.kt")
        assertTrue(viewModel.contains("private val stopAssistCoordinator = StopAssistCoordinator()"))
        assertTrue(viewModel.contains("internal fun stopAssist(): Boolean"))
        assertTrue(viewModel.contains("if (stopAssistSettlePending) return false"))
        assertTrue(viewModel.contains("object : ResultReceiver(Handler(Looper.getMainLooper()))"))
        assertTrue(viewModel.contains("PlaybackCaptureService.STOP_ASSIST_RESULT_CONFIRMED"))
        assertTrue(viewModel.contains("PlaybackCaptureService.EXTRA_STOP_FINAL_SEQUENCE"))
        assertTrue(viewModel.contains("main.postDelayed(timeoutRunnable, delayMs)"))
        assertTrue(viewModel.contains("private fun onStopAssistConfirmationTimeout"))
        assertTrue(viewModel.contains("private fun onStopAssistServiceFailed"))
        assertTrue(viewModel.contains("private fun onStopAssistServiceConfirmed"))
        assertTrue(viewModel.contains("STOP_ASSIST_FINAL_CALLBACK_SETTLE_MS"))
        assertTrue(viewModel.contains("if (finalSequence != null && lastProcessedTimelineSeq < finalSequence)"))
        assertTrue(viewModel.contains("private fun completeConfirmedStopAssistAfterSettle"))
        assertTrue(viewModel.contains("LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED"))
        assertTrue(viewModel.contains("stopAssistCoordinator.onArchiveSuccess(requestId)"))
        assertTrue(viewModel.contains("resetUiAfterStoppedAssist"))
        assertTrue(viewModel.contains("TranscriptStore.resetTimelineConsumer(timelineConsumerId, lastProcessedTimelineSeq)"))
        assertTrue(viewModel.contains(".putExtra(PlaybackCaptureService.EXTRA_STOP_REQUESTED_AT_EPOCH_MS, decision.stopRequestedAtEpochMs)"))
        assertFalse(viewModel.contains("stopAssist() && onStoppedToHome"))

        val service = source("PlaybackCaptureService.kt")
        assertTrue(service.contains("ACTION_STOP_ASSIST -> stopAssistSession(intent)"))
        assertTrue(service.contains("private fun stopAssistSession(intent: Intent?)"))
        assertTrue(service.contains("val reply = intent?.getParcelableExtra<ResultReceiver>(EXTRA_STOP_REPLY)"))
        assertTrue(service.contains("if (requestedAt > 0L && lastAssistActivationAtEpochMs > requestedAt)"))
        assertTrue(service.contains("assistStopGeneration++"))
        assertTrue(service.contains("stopTranscription(\"已停止辅助\")"))
        assertTrue(service.contains("stopCapture(\"已停止辅助\", \"user_stop_assist\")"))
        assertTrue(service.contains("putLong(EXTRA_STOP_FINAL_SEQUENCE, TranscriptStore.latestTimelineSequence())"))
        assertTrue(service.contains("val resultCode = if (failureMessage == null) STOP_ASSIST_RESULT_CONFIRMED else STOP_ASSIST_RESULT_FAILED"))
        assertTrue(service.contains("runCatching { reply.send(resultCode, data) }"))
        assertTrue(Regex("markAssistActivation\\(\\)").findAll(service).count() >= 5)

        val main = source("MainActivity.kt")
        assertTrue(main.contains("if (interview.state.value.stopAssistArchivePending)"))
        assertTrue(main.contains("正在停止上一场辅助，请稍候再开始。"))

        val scheme = source("SchemeBInterviewScreen.kt")
        assertTrue(scheme.contains("LaunchedEffect(session.stopAssistHomeEventId)"))
        assertTrue(scheme.contains("interview.acknowledgeStopAssistHomeEvent()"))
        assertTrue(scheme.contains("onStoppedToHome()"))
        assertNotNull(scheme)

        val history = source("InterviewHistoryController.kt")
        assertTrue(history.contains("fun retryLoadHistory()"))
        assertTrue(history.contains("LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED"))
        assertTrue(history.contains("historyLoadFailed"))
    }
}
