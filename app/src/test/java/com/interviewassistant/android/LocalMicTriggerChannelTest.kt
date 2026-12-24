package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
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
            meetingMicrophoneInUse = { _ -> conflict.get() },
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

    @Test
    fun policyRequiresExplicitConsentAndReportsEveryGateReasonInOrder() {
        fun evaluate(
            mode: SpokenTriggerMode = SpokenTriggerMode.HYBRID,
            consent: Boolean = true,
            modelInstalled: Boolean = true,
            hasPermission: Boolean = true,
            meetingMicrophoneInUse: Boolean = false,
            microphoneMuted: Boolean = false,
            capabilityAvailable: Boolean = true,
        ) = LocalMicTriggerPolicy.evaluate(
            mode = mode,
            consent = consent,
            modelInstalled = modelInstalled,
            hasPermission = hasPermission,
            meetingMicrophoneInUse = meetingMicrophoneInUse,
            microphoneMuted = microphoneMuted,
            capabilityAvailable = capabilityAvailable,
        )

        // Default OFF: without explicit consent the channel never opens capture or model.
        assertEquals(LocalMicTriggerGate.CONSENT_REQUIRED, evaluate(consent = false))
        assertEquals(LocalMicTriggerGate.MODE_AUTO_DISABLED, evaluate(mode = SpokenTriggerMode.AUTO))
        assertEquals(LocalMicTriggerGate.CAPABILITY_MISSING, evaluate(capabilityAvailable = false))
        assertEquals(LocalMicTriggerGate.PERMISSION_MISSING, evaluate(hasPermission = false))
        assertEquals(LocalMicTriggerGate.MODEL_MISSING, evaluate(modelInstalled = false))
        assertEquals(LocalMicTriggerGate.MEETING_CAPTURE_CONFLICT, evaluate(meetingMicrophoneInUse = true))
        assertEquals(LocalMicTriggerGate.MICROPHONE_MUTED, evaluate(microphoneMuted = true))
        // Internal playback capture is not a microphone conflict: when only the meeting microphone
        // flag is clear, an authorized/available configuration is READY.
        assertEquals(LocalMicTriggerGate.READY, evaluate())
        assertEquals(LocalMicTriggerGate.READY, evaluate(mode = SpokenTriggerMode.SPOKEN_TRIGGER))
    }

    @Test
    fun activeRecordingRuleIgnoresPlaybackCaptureAndOwnSessionButDetectsOtherMic() {
        val own = 77
        // Another app recording from a microphone source is a real meeting-microphone conflict.
        assertTrue(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.MIC, 12, own))
        assertTrue(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.VOICE_RECOGNITION, 13, own))
        assertTrue(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 14, own))
        // Internal playback capture (REMOTE_SUBMIX / media projection) is not microphone capture.
        assertFalse(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.REMOTE_SUBMIX, 15, own))
        assertFalse(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.DEFAULT, 16, own))
        // This channel's own AudioRecord session never conflicts with itself.
        assertFalse(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.VOICE_RECOGNITION, own, own))
        // Unknown own session (0) must not accidentally exclude a real other capture.
        assertTrue(LocalMicTriggerChannel.isOtherAppMicrophoneRecording(MediaRecorder.AudioSource.MIC, 0, 0))
    }

    @Test
    fun silencedClientAndOwnAppSessionsAreIgnoredAsConflicts() {
        try {
            AppAudioSessionRegistry.clearForTest()
            // Silenced background assistants are not actually capturing the microphone.
            assertFalse(
                LocalMicTriggerChannel.isOtherAppMicrophoneRecording(
                    source = MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    recordingSessionId = 501,
                    ownAudioSessionId = 0,
                    isClientSilenced = true,
                ),
            )
            assertEquals(
                MicConflictKind.NONE,
                LocalMicTriggerChannel.classifyMicrophoneConflict(
                    recordings = listOf(
                        ActiveRecordingSnapshot(MediaRecorder.AudioSource.VOICE_RECOGNITION, 501, isClientSilenced = true),
                    ),
                    ownAudioSessionId = 0,
                    audioMode = AudioManager.MODE_NORMAL,
                ).kind,
            )

            // In-app transient captures registered by this process must not self-conflict.
            AppAudioSessionRegistry.register(0)
            AppAudioSessionRegistry.register(-1)
            AppAudioSessionRegistry.register(777)
            AppAudioSessionRegistry.register(888)
            assertEquals(setOf(777, 888), AppAudioSessionRegistry.snapshot())
            val recordings = listOf(
                ActiveRecordingSnapshot(MediaRecorder.AudioSource.MIC, 777, isClientSilenced = false),
                ActiveRecordingSnapshot(MediaRecorder.AudioSource.VOICE_RECOGNITION, 888, isClientSilenced = false),
            )
            assertFalse(
                LocalMicTriggerChannel.isOtherAppMicrophoneRecording(
                    source = MediaRecorder.AudioSource.MIC,
                    recordingSessionId = 777,
                    ownAudioSessionId = 0,
                    ownAppSessionIds = AppAudioSessionRegistry.snapshot(),
                ),
            )
            assertEquals(
                MicConflictKind.NONE,
                LocalMicTriggerChannel.classifyMicrophoneConflict(
                    recordings = recordings,
                    ownAudioSessionId = 0,
                    audioMode = AudioManager.MODE_NORMAL,
                    ownAppSessionIds = AppAudioSessionRegistry.snapshot(),
                ).kind,
            )

            AppAudioSessionRegistry.unregister(777)
            assertEquals(setOf(888), AppAudioSessionRegistry.snapshot())
            // Once released, another active mic capture is again attributed as a conflict.
            val other = LocalMicTriggerChannel.classifyMicrophoneConflict(
                recordings = listOf(ActiveRecordingSnapshot(MediaRecorder.AudioSource.MIC, 777, false)),
                ownAudioSessionId = 0,
                audioMode = AudioManager.MODE_NORMAL,
                ownAppSessionIds = AppAudioSessionRegistry.snapshot(),
            )
            assertEquals(MicConflictKind.OTHER_ACTIVE_MIC, other.kind)
        } finally {
            AppAudioSessionRegistry.clearForTest()
        }
    }

    @Test
    fun communicationMeetingAndOtherActiveMicAreClassifiedWithContentFreeTags() {
        val commBySource = LocalMicTriggerChannel.classifyMicrophoneConflict(
            recordings = listOf(
                ActiveRecordingSnapshot(MediaRecorder.AudioSource.MIC, 10, false),
                ActiveRecordingSnapshot(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 11, false),
            ),
            ownAudioSessionId = 0,
            audioMode = AudioManager.MODE_NORMAL,
        )
        assertEquals(MicConflictKind.COMMUNICATION_MEETING, commBySource.kind)
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, commBySource.audioSource)
        assertEquals(11, commBySource.audioSessionId)
        assertEquals(
            "conflict_comm_src${MediaRecorder.AudioSource.VOICE_COMMUNICATION}_mode${AudioManager.MODE_NORMAL}",
            commBySource.diagnosticTag(),
        )

        val commByMode = LocalMicTriggerChannel.classifyMicrophoneConflict(
            recordings = listOf(ActiveRecordingSnapshot(MediaRecorder.AudioSource.MIC, 12, false)),
            ownAudioSessionId = 0,
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
        )
        assertEquals(MicConflictKind.COMMUNICATION_MEETING, commByMode.kind)
        assertEquals(
            "conflict_comm_src${MediaRecorder.AudioSource.MIC}_mode${AudioManager.MODE_IN_COMMUNICATION}",
            commByMode.diagnosticTag(),
        )

        val otherMic = LocalMicTriggerChannel.classifyMicrophoneConflict(
            recordings = listOf(ActiveRecordingSnapshot(MediaRecorder.AudioSource.VOICE_RECOGNITION, 13, false)),
            ownAudioSessionId = 0,
            audioMode = AudioManager.MODE_NORMAL,
        )
        assertEquals(MicConflictKind.OTHER_ACTIVE_MIC, otherMic.kind)
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, otherMic.audioSource)
        assertEquals(
            "conflict_mic_src${MediaRecorder.AudioSource.VOICE_RECOGNITION}_mode${AudioManager.MODE_NORMAL}",
            otherMic.diagnosticTag(),
        )
        assertEquals("", MicConflictSnapshot().diagnosticTag())
    }

    @Test
    fun communicationMeetingYieldsSafelyBeforeStartAndMidSession() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val conflictSnapshot = MicConflictSnapshot(
            kind = MicConflictKind.COMMUNICATION_MEETING,
            audioSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            audioSessionId = 21,
            audioMode = AudioManager.MODE_IN_COMMUNICATION,
        )
        val channel = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(IdleCapture()) },
            conflictDetector = { conflictSnapshot },
            onStatus = { statuses += it },
            onUtterance = {},
        )
        assertFalse(channel.start())
        assertTrue(
            "expected safe-yield communication status, got $statuses",
            statuses.lastOrNull().orEmpty().contains("通话或会议") &&
                statuses.lastOrNull().orEmpty().contains("自动避让"),
        )

        val midStatuses = Collections.synchronizedList(mutableListOf<String>())
        val active = AtomicBoolean(false)
        val exitLatch = CountDownLatch(1)
        val capture = ControlledRouteCapture(
            routes = List(1000) { LocalMicInputRoute.BUILTIN },
            readWaitMs = 20L,
        )
        val live = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            conflictDetector = { _ -> if (active.get()) conflictSnapshot else MicConflictSnapshot() },
            onStatus = { midStatuses += it },
            onUtterance = {},
            onExited = { exitLatch.countDown() },
        )
        try {
            assertTrue(live.start())
            assertTrue("capture reader should be active", capture.firstRead.await(2, TimeUnit.SECONDS))
            active.set(true)
            assertTrue("communication conflict must stop the channel", exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(live.awaitExitedForTest(2_000))
            assertTrue(
                "expected mid-session safe-yield status, got $midStatuses",
                midStatuses.any {
                    it.contains("检测到通话或会议正在使用麦克风") &&
                        it.contains("已停止本地麦克风并降级为立即回答按钮")
                },
            )
        } finally {
            runCatching { live.stop(notify = false) }
            live.awaitExitedForTest(2_000)
        }
    }

    @Test
    fun communicationYieldStatusesClassifyAsConflict() {
        assertEquals(
            "conflict",
            localMicStatusClass("当前正在通话或会议中，为避免影响对方听见你的声音，本地麦克风触发已自动避让，请使用立即回答按钮"),
        )
        assertEquals(
            "conflict",
            localMicStatusClass("检测到通话或会议正在使用麦克风，为避免影响对方听见你的声音，已停止本地麦克风并降级为立即回答按钮"),
        )
    }

    @Test
    fun startFailuresReportConcreteReasonAndOpenNoResources() {
        fun assertFailure(
            expected: String,
            expectedCaptureOpens: Int = 0,
            openDecoder: (() -> OfflineSpeechDecoder)? = { FakeDecoder() },
            permissionGranted: () -> Boolean = { true },
            meetingMicrophoneInUse: (Int) -> Boolean = { false },
            microphoneMuted: () -> Boolean = { false },
            openCapture: () -> LocalMicCaptureResult = { LocalMicCaptureResult.Ready(IdleCapture()) },
        ) {
            val statuses = Collections.synchronizedList(mutableListOf<String>())
            var captureOpens = 0
            val channel = LocalMicTriggerChannel(
                openDecoder = openDecoder,
                openCapture = {
                    captureOpens++
                    openCapture()
                },
                permissionGranted = permissionGranted,
                meetingMicrophoneInUse = meetingMicrophoneInUse,
                microphoneMuted = microphoneMuted,
                onStatus = { statuses += it },
                onUtterance = {},
            )
            assertFalse(channel.start())
            assertFalse(channel.isRunning())
            assertTrue(channel.hasExited())
            assertTrue("expected status containing '$expected', got ${statuses.lastOrNull()}",
                statuses.lastOrNull().orEmpty().contains(expected))
            assertEquals("gate failures must not open capture", expectedCaptureOpens, captureOpens)
        }

        assertFailure("本地离线模型", openDecoder = null)
        assertFailure("麦克风权限", permissionGranted = { false })
        assertFailure("会议麦克风冲突", meetingMicrophoneInUse = { true })
        assertFailure("麦克风已静音", microphoneMuted = { true })
        assertFailure(
            "无法占用麦克风",
            expectedCaptureOpens = 1,
            openCapture = { LocalMicCaptureResult.Unavailable("无法占用麦克风，已降级为立即回答按钮") },
        )
    }

    @Test
    fun ownAudioSessionIdIsPassedToConflictCheckAndOtherSpeakerOkNeverTriggers() {
        val observedSessionIds = Collections.synchronizedList(mutableListOf<Int>())
        val conflict = AtomicBoolean(false)
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val capture = ScriptedCapture(audioSessionId = 4242)
        val channel = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            meetingMicrophoneInUse = { id ->
                observedSessionIds += id
                conflict.get()
            },
            onStatus = { statuses += it },
            onUtterance = {},
            onExited = { exitLatch.countDown() },
        )
        try {
            assertTrue(channel.start())
            val deadline = System.currentTimeMillis() + 2_000
            while (observedSessionIds.none { it == 4242 } && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertTrue("reader loop must pass its own AudioRecord session id", observedSessionIds.contains(4242))
            conflict.set(true)
            assertTrue(exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertTrue(statuses.any { it.contains("会议麦克风冲突") && it.contains("立即回答按钮") })
        } finally {
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }

        // Interviewer playback saying OK/OK next never triggers; only the verified user
        // (SELF voiceprint or local-mic transcript) can trigger the pending question.
        val coordinator = SpokenTriggerCoordinator()
        val words = SpokenTriggerWords.defaults
        val topic = "turn:0"
        assertTrue(coordinator.observeInterviewerFragment(
            "How does HashMap resize?", 1L, SpeakerIdentity.OTHER, topic, 1_000L,
        ))
        listOf("OK", "OK next").forEachIndexed { i, text ->
            val decision = coordinator.onFinalizedUtterance(
                text = text,
                finalIndex = 10L + i,
                speaker = SpeakerIdentity.OTHER,
                mode = SpokenTriggerMode.HYBRID,
                triggerWords = words,
                inFlight = false,
                topicKey = topic,
                nowMs = 2_000L + i * 100L,
                verifiedUser = false,
            )
            assertFalse("interviewer '$text' must not trigger", decision.submitted)
        }
        // An interviewer utterance with a trigger prefix and a question is still not a user trigger.
        val repeated = coordinator.onFinalizedUtterance(
            text = "OK, how does HashMap resize?",
            finalIndex = 12L,
            speaker = SpeakerIdentity.OTHER,
            mode = SpokenTriggerMode.HYBRID,
            triggerWords = words,
            inFlight = false,
            topicKey = topic,
            nowMs = 2_300L,
            verifiedUser = false,
        )
        assertFalse("interviewer question with trigger prefix must not trigger", repeated.submitted)
        assertEquals("OK, how does HashMap resize?", coordinator.latestPendingText(3_000L))
        val selfDecision = coordinator.onFinalizedUtterance(
            text = "OK",
            finalIndex = 20L,
            speaker = SpeakerIdentity.SELF,
            mode = SpokenTriggerMode.HYBRID,
            triggerWords = words,
            inFlight = false,
            topicKey = topic,
            nowMs = 3_100L,
        )
        assertTrue(selfDecision.submitted)
        assertEquals("OK, how does HashMap resize?", selfDecision.question)
    }

    @Test
    fun foregroundGateIsRequiredBeforePermissionModelConflictOrMute() {
        fun evaluate(
            mode: SpokenTriggerMode = SpokenTriggerMode.HYBRID,
            consent: Boolean = true,
            modelInstalled: Boolean = true,
            hasPermission: Boolean = true,
            meetingMicrophoneInUse: Boolean = false,
            microphoneMuted: Boolean = false,
            capabilityAvailable: Boolean = true,
            appInForeground: Boolean = true,
        ) = LocalMicTriggerPolicy.evaluate(
            mode = mode,
            consent = consent,
            modelInstalled = modelInstalled,
            hasPermission = hasPermission,
            meetingMicrophoneInUse = meetingMicrophoneInUse,
            microphoneMuted = microphoneMuted,
            capabilityAvailable = capabilityAvailable,
            appInForeground = appInForeground,
        )

        assertEquals(LocalMicTriggerGate.READY, evaluate())
        // Backgrounded app without a microphone foreground service must pause capture even when
        // permission/model/conflict/mute are otherwise satisfied; reason is foreground-specific.
        assertEquals(LocalMicTriggerGate.FOREGROUND_REQUIRED, evaluate(appInForeground = false))
        assertEquals(LocalMicTriggerGate.FOREGROUND_REQUIRED,
            evaluate(appInForeground = false, hasPermission = false, modelInstalled = false,
                meetingMicrophoneInUse = true, microphoneMuted = true))
        // Earlier gates keep precedence: mode auto, missing consent, missing capability.
        assertEquals(LocalMicTriggerGate.MODE_AUTO_DISABLED,
            evaluate(mode = SpokenTriggerMode.AUTO, appInForeground = false))
        assertEquals(LocalMicTriggerGate.CONSENT_REQUIRED,
            evaluate(consent = false, appInForeground = false))
        assertEquals(LocalMicTriggerGate.CAPABILITY_MISSING,
            evaluate(capabilityAvailable = false, appInForeground = false))
    }

    @Test
    fun mapsAudioInputDeviceTypesToStableRouteLabels() {
        assertEquals(LocalMicInputRoute.BUILTIN, localMicInputRouteForType(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertEquals(LocalMicInputRoute.WIRED_HEADSET, localMicInputRouteForType(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(LocalMicInputRoute.BLUETOOTH_HEADSET, localMicInputRouteForType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(LocalMicInputRoute.BLUETOOTH_HEADSET, localMicInputRouteForType(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals(LocalMicInputRoute.USB_HEADSET, localMicInputRouteForType(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(LocalMicInputRoute.USB_MIC, localMicInputRouteForType(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertEquals(LocalMicInputRoute.UNKNOWN, localMicInputRouteForType(null))
        assertEquals(LocalMicInputRoute.OTHER, localMicInputRouteForType(9999))
        val olderCapture = object : LocalMicCapture {
            override fun startRecording() = Unit
            override fun read(samples: ShortArray, offset: Int, length: Int): Int = 0
            override fun interrupt() = Unit
            override fun release() = Unit
        }
        assertEquals("older captures without routedInputRoute stay compatible",
            LocalMicInputRoute.UNKNOWN, olderCapture.routedInputRoute())
    }

    @Test
    fun inputRouteSwitchMidSessionStopsSafelyBeforeCapturingFromNewHeadset() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val capture = ControlledRouteCapture(
            routes = listOf(LocalMicInputRoute.BUILTIN, LocalMicInputRoute.WIRED_HEADSET),
            readWaitMs = 1L,
        )
        val channel = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            onStatus = { statuses += it },
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )
        try {
            assertTrue(channel.start())
            assertTrue("route switch must stop and confirm exit", exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertFalse(channel.isRunning())
            assertTrue(
                "expected route-change fallback status, got $statuses",
                statuses.any {
                    it.contains("检测到输入设备已切换（内置麦克风 → 有线耳机麦克风）") &&
                        it.contains("已安全停止本地麦克风并降级为立即回答按钮")
                },
            )
            assertEquals("must stop before reading from the switched headset", 1, capture.readCalls.get())
            assertEquals(1, capture.releases.get())
            assertTrue("route-change stop must not deliver an utterance", utterances.isEmpty())
        } finally {
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }
    }

    @Test
    fun unknownInputRouteStaysCompatibleWithCaptureFakes() {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val capture = ControlledRouteCapture(
            routes = List(1000) { LocalMicInputRoute.UNKNOWN },
            readWaitMs = 2L,
        )
        val channel = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            onStatus = { statuses += it },
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )
        try {
            assertTrue(channel.start())
            val deadline = System.currentTimeMillis() + 2_000
            while (capture.readCalls.get() < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5)
            assertTrue(capture.readCalls.get() >= 3)
            assertTrue("UNKNOWN route must not be treated as a device switch", channel.isRunning())
            assertTrue(statuses.none { it.contains("切换") })
            channel.stop()
            assertTrue(exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertEquals(1, capture.releases.get())
            assertTrue(utterances.isEmpty())
        } finally {
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }
    }

    @Test
    fun microphoneMutedMidSessionStopsAndFallsBackToImmediateAnswer() {
        val muted = AtomicBoolean(false)
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val utterances = Collections.synchronizedList(mutableListOf<String>())
        val exitLatch = CountDownLatch(1)
        val capture = ControlledRouteCapture(
            routes = List(1000) { LocalMicInputRoute.BUILTIN },
            readWaitMs = 20L,
        )
        val channel = LocalMicTriggerChannel(
            openDecoder = { FakeDecoder() },
            openCapture = { LocalMicCaptureResult.Ready(capture) },
            microphoneMuted = { muted.get() },
            onStatus = { statuses += it },
            onUtterance = { utterances += it },
            onExited = { exitLatch.countDown() },
        )
        try {
            assertTrue(channel.start())
            assertTrue("capture reader should be active", capture.firstRead.await(2, TimeUnit.SECONDS))
            muted.set(true)
            assertTrue("runtime mute must stop channel", exitLatch.await(2, TimeUnit.SECONDS))
            assertTrue(channel.awaitExitedForTest(2_000))
            assertFalse(channel.isRunning())
            assertTrue(statuses.any {
                it.contains("麦克风已静音，已停止本地麦克风并降级为立即回答按钮")
            })
            assertEquals(1, capture.releases.get())
            assertTrue(utterances.isEmpty())
        } finally {
            runCatching { channel.stop(notify = false) }
            channel.awaitExitedForTest(2_000)
        }
    }

    private class ControlledRouteCapture(
        private val routes: List<LocalMicInputRoute>,
        private val readWaitMs: Long = 10L,
        override val audioSessionId: Int = 0,
    ) : LocalMicCapture {
        val firstRead = CountDownLatch(1)
        val interrupts = AtomicInteger(0)
        val releases = AtomicInteger(0)
        val readCalls = AtomicInteger(0)
        private val monitor = java.lang.Object()
        @Volatile private var interrupted = false

        override fun startRecording() = Unit

        override fun routedInputRoute(): LocalMicInputRoute =
            routes.getOrElse(readCalls.get()) { routes.last() }

        override fun read(samples: ShortArray, offset: Int, length: Int): Int {
            readCalls.incrementAndGet()
            for (i in 0 until length) samples[offset + i] = 0
            firstRead.countDown()
            synchronized(monitor) {
                if (!interrupted && releases.get() == 0) {
                    runCatching { monitor.wait(readWaitMs) }
                }
            }
            return length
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

    private class IdleCapture(override val audioSessionId: Int = 0) : LocalMicCapture {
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
        override val audioSessionId: Int = 0,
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
