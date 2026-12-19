package com.interviewassistant.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Regressions for production microphone start cleanup, retry and UI rollback after failure. */
class MockInterviewMicrophoneStartCleanupTest {
    private class TestContext(
        private val cache: File?,
    ) : ContextWrapper(Application()) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File? = cache
        override fun checkSelfPermission(permission: String): Int =
            if (permission == android.Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_GRANTED
            else PackageManager.PERMISSION_DENIED
    }

    private class TrackingPublisher(
        private val throwOnStop: Boolean = false,
    ) : OfflineAsrTranscriptPublisher {
        var state = TranscriptState()
        var generation = 0L
        var pausedUpdates = 0
            private set

        override fun begin(): Long {
            generation++
            state = TranscriptState(status = "正在加载本地离线模型，可开始说话", active = true)
            return generation
        }

        override fun update(id: Long, transform: (TranscriptState) -> TranscriptState) {
            if (id != generation) return
            val next = transform(state)
            state = next
            if (next.status == "本地转写已暂停") {
                pausedUpdates++
                if (throwOnStop) throw IllegalStateException("asr stop failed")
            }
        }
    }

    private class FakeDecoder(
        private val closed: CountDownLatch? = null,
    ) : OfflineSpeechDecoder {
        override fun decode(pcm: ByteArray): String = ""
        override fun close() {
            closed?.countDown()
        }
    }

    private class TrackingCapture(
        private val startFailure: Throwable? = null,
        private val stopFailure: Throwable? = null,
        private val releaseFailure: Throwable? = null,
        private val samplesToDeliver: Int = 0,
    ) : MockInterviewPcmCapture {
        private val gate = CountDownLatch(1)
        val firstRead = CountDownLatch(1)
        var startCalls = 0
            private set
        var stopCalls = 0
            private set
        var releaseCalls = 0
            private set
        private var delivered = false

        override fun start() {
            startCalls++
            startFailure?.let { throw it }
        }

        override fun read(samples: ShortArray, offset: Int, size: Int): Int {
            if (!delivered && samplesToDeliver > 0) {
                delivered = true
                val count = minOf(size, samplesToDeliver)
                for (index in 0 until count) samples[offset + index] = 100
                firstRead.countDown()
                return count
            }
            gate.await(2, TimeUnit.SECONDS)
            return 0
        }

        override fun stop() {
            stopCalls++
            gate.countDown()
            stopFailure?.let { throw it }
        }

        override fun release() {
            releaseCalls++
            gate.countDown()
            releaseFailure?.let { throw it }
        }
    }

    private class UiStore(initial: List<MockInterviewSession>) : MockInterviewSessionRepository {
        var sessions: List<MockInterviewSession> = initial
        override fun load(): List<MockInterviewSession> = sessions
        override fun save(session: MockInterviewSession) {
            sessions = sessions.filterNot { it.id == session.id } + session
        }
        override fun delete(sessionId: String) {
            sessions = sessions.filterNot { it.id == sessionId }
        }
        override fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean {
            sessions = sessions.filterNot { it.id == exactMockId }
            return true
        }
    }

    private class UiHarness(session: MockInterviewSession) {
        val store = UiStore(listOf(session))
        val queue = ArrayDeque<() -> Unit>()
        val viewModel = MockInterviewViewModel(
            application = Application(),
            storeOverride = store,
            postMainOverride = { queue.addLast(it) },
        )

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().invoke()
        }
    }

    private fun testRoot(prefix: String): File =
        File(System.getProperty("java.io.tmpdir") ?: ".", "$prefix-${System.nanoTime()}").apply { mkdirs() }

    private fun modelFiles(root: File): ResolvedOfflineAsrModel {
        val directory = File(root, "models").apply { mkdirs() }
        val model = File(directory, "model.int8.onnx").apply { writeBytes(ByteArray(8) { 1 }) }
        val tokens = File(directory, "tokens.txt").apply { writeText("token 1\n") }
        return ResolvedOfflineAsrModel(LocalAsrModelVariant.SENSEVOICE_INT8, model, tokens)
    }

    private fun transcription(
        publisher: OfflineAsrTranscriptPublisher,
        decoderClosed: CountDownLatch,
        transcriptions: MutableList<OfflineAsrTranscription>,
    ): OfflineAsrTranscription = OfflineAsrTranscription(
        openDecoder = { FakeDecoder(decoderClosed) },
        trace = {},
        transcriptPublisher = publisher,
    ).also { transcriptions += it }

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit): T {
        try {
            block()
        } catch (failure: Throwable) {
            if (failure is T) return failure
            throw AssertionError("Expected ${T::class.java.simpleName}, got ${failure.javaClass.name}", failure)
        }
        throw AssertionError("Expected ${T::class.java.simpleName} to be thrown")
    }

    @Test
    fun productionStartReleasesCaptureAndAsrWhenFileResolutionFailsAtEachInjectedPoint() {
        // 1) recordingFileFactory throws during temporary-file allocation.
        val root1 = testRoot("voice-start-factory")
        val transcriptions = mutableListOf<OfflineAsrTranscription>()
        var microphone1: MockInterviewMicrophone? = null
        try {
            val cache = File(root1, "cache").apply { mkdirs() }
            val capture = TrackingCapture()
            val publisher = TrackingPublisher()
            val decoderClosed = CountDownLatch(1)
            val mic = MockInterviewMicrophone(
                context = TestContext(cache),
                resolvedModel = modelFiles(root1),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions) },
                recordingFileFactory = { throw IllegalStateException("file allocation failed") },
            )
            microphone1 = mic
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("file allocation failed", failure.message)
            assertEquals(1, capture.startCalls)
            assertEquals(1, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertEquals(1, publisher.pausedUpdates)
            assertNull(mic.recordingFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))
            assertTrue(mic.stop())
            assertEquals("stop after a failed start must not release twice", 1, capture.stopCalls)
            assertEquals("stop after a failed start must not release twice", 1, capture.releaseCalls)
        } finally {
            microphone1?.let { runCatching { it.stop() } }
            transcriptions.forEach { runCatching { it.stop() } }
            root1.deleteRecursively()
        }

        // 2) defaultRecordingFile fails because the private cache directory cannot be created.
        val root2 = testRoot("voice-start-default")
        val transcriptions2 = mutableListOf<OfflineAsrTranscription>()
        try {
            val cacheBlocker = File(root2, "cache-is-a-file").apply { writeText("not a directory") }
            val capture = TrackingCapture()
            val publisher = TrackingPublisher()
            val decoderClosed = CountDownLatch(1)
            val mic = MockInterviewMicrophone(
                context = TestContext(cacheBlocker),
                resolvedModel = modelFiles(root2),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions2) },
            )
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("无法创建临时录音目录", failure.message)
            assertEquals(1, capture.startCalls)
            assertEquals(1, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertEquals(1, publisher.pausedUpdates)
            assertNull(mic.recordingFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))
        } finally {
            transcriptions2.forEach { runCatching { it.stop() } }
            root2.deleteRecursively()
        }

        // 3) protect throws after reserving the file: temp file/protection are cleaned, unrelated file kept.
        val root3 = testRoot("voice-start-protect")
        val transcriptions3 = mutableListOf<OfflineAsrTranscription>()
        var microphone3: MockInterviewMicrophone? = null
        try {
            val cache = File(root3, "cache").apply { mkdirs() }
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).apply { mkdirs() }
            val owned = File(voiceDir, "answer-1730000000000-12345.wav").apply { writeBytes(ByteArray(64) { 1 }) }
            val unrelated = File(voiceDir, "unrelated-answer.wav").apply { writeBytes(ByteArray(32) { 2 }) }
            val capture = TrackingCapture()
            val publisher = TrackingPublisher()
            val decoderClosed = CountDownLatch(1)
            var protectCalls = 0
            val mic = MockInterviewMicrophone(
                context = TestContext(cache),
                resolvedModel = modelFiles(root3),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions3) },
                recordingFileFactory = { owned },
                fileProtector = { file ->
                    protectCalls++
                    MockInterviewVoiceAudioFiles.protect(file)
                    throw IllegalStateException("protect failed")
                },
            )
            microphone3 = mic
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("protect failed", failure.message)
            assertEquals(1, protectCalls)
            assertEquals(1, capture.startCalls)
            assertEquals(1, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertEquals(1, publisher.pausedUpdates)
            assertNull(mic.recordingFile)
            assertFalse("owned temporary file must be removed", owned.exists())
            assertTrue("unrelated file in the same directory must remain", unrelated.isFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))

            owned.writeBytes(ByteArray(64) { 3 })
            assertEquals(
                "failed start must clear protection so later startup cleanup can delete stale files",
                1,
                MockInterviewVoiceAudioFiles.cleanupStale(cache),
            )
            assertFalse(owned.exists())
            assertTrue(unrelated.isFile)
        } finally {
            microphone3?.let { runCatching { it.stop() } }
            transcriptions3.forEach { runCatching { it.stop() } }
            root3.deleteRecursively()
        }
    }

    @Test
    fun productionStartReleasesAcquiredResourcesWhenAsrOrCaptureStartFails() {
        // ASR construction failure after capture acquisition releases the unopened capture.
        val root1 = testRoot("voice-start-asr")
        val transcriptions1 = mutableListOf<OfflineAsrTranscription>()
        var microphone1: MockInterviewMicrophone? = null
        try {
            val capture = TrackingCapture()
            val mic = MockInterviewMicrophone(
                context = TestContext(File(root1, "cache").apply { mkdirs() }),
                resolvedModel = modelFiles(root1),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { throw IllegalStateException("asr init failed") },
            )
            microphone1 = mic
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("asr init failed", failure.message)
            assertEquals(0, capture.startCalls)
            assertEquals(0, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertNull(mic.recordingFile)
            assertTrue(mic.stop())
            assertEquals(1, capture.releaseCalls)
        } finally {
            microphone1?.let { runCatching { it.stop() } }
            transcriptions1.forEach { runCatching { it.stop() } }
            root1.deleteRecursively()
        }

        // capture.start failure stops ASR and still attempts stop/release even if both throw.
        val root2 = testRoot("voice-start-capture")
        val transcriptions2 = mutableListOf<OfflineAsrTranscription>()
        try {
            val cache = File(root2, "cache").apply { mkdirs() }
            val capture = TrackingCapture(
                startFailure = IllegalStateException("capture start failed"),
                stopFailure = IllegalStateException("capture stop failed"),
                releaseFailure = IllegalStateException("capture release failed"),
            )
            val publisher = TrackingPublisher()
            val decoderClosed = CountDownLatch(1)
            val mic = MockInterviewMicrophone(
                context = TestContext(cache),
                resolvedModel = modelFiles(root2),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions2) },
            )
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("original start failure must not be masked by cleanup", "capture start failed", failure.message)
            assertEquals(1, capture.startCalls)
            assertEquals(1, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertEquals(1, publisher.pausedUpdates)
            assertNull(mic.recordingFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))
            assertFalse(File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).exists())
        } finally {
            transcriptions2.forEach { runCatching { it.stop() } }
            root2.deleteRecursively()
        }
    }

    @Test
    fun productionStartCleanupRunsEveryReleaseEvenWhenIndividualCleanupStepsThrow() {
        val root = testRoot("voice-start-cleanup-isolation")
        val transcriptions = mutableListOf<OfflineAsrTranscription>()
        var microphone: MockInterviewMicrophone? = null
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).apply { mkdirs() }
            val owned = File(voiceDir, "answer-1730000000100-45678.wav").apply { writeBytes(ByteArray(64) { 1 }) }
            val unrelated = File(voiceDir, "unrelated-keep.wav").apply { writeBytes(ByteArray(32) { 2 }) }
            val capture = TrackingCapture(
                stopFailure = IllegalStateException("capture stop failed"),
                releaseFailure = IllegalStateException("capture release failed"),
            )
            val publisher = TrackingPublisher(throwOnStop = true)
            val decoderClosed = CountDownLatch(1)
            val mic = MockInterviewMicrophone(
                context = TestContext(cache),
                resolvedModel = modelFiles(root),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions) },
                recordingFileFactory = { owned },
                fileProtector = { file ->
                    MockInterviewVoiceAudioFiles.protect(file)
                    throw IllegalStateException("protect failed")
                },
            )
            microphone = mic
            val failure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("original failure must not be masked by cleanup failures", "protect failed", failure.message)
            assertEquals(1, publisher.pausedUpdates)
            assertEquals("capture stop must be attempted despite prior cleanup failures", 1, capture.stopCalls)
            assertEquals("capture release must run even when stop/asr cleanup throws", 1, capture.releaseCalls)
            assertFalse(owned.exists())
            assertTrue(unrelated.isFile)
            assertNull(mic.recordingFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))

            owned.writeBytes(ByteArray(64) { 3 })
            assertEquals(1, MockInterviewVoiceAudioFiles.cleanupStale(cache))
            assertFalse(owned.exists())
            assertTrue(unrelated.isFile)
        } finally {
            microphone?.let { runCatching { it.stop() } }
            transcriptions.forEach { runCatching { it.stop() } }
            root.deleteRecursively()
        }
    }

    @Test
    fun productionStartReleasesResourcesWhenWavRecorderOpenFailsEvenIfCaptureStopThrows() {
        val root = testRoot("voice-start-recorder")
        val transcriptions = mutableListOf<OfflineAsrTranscription>()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).apply { mkdirs() }
            val blockedPath = File(voiceDir, "answer-1730000000200-99999.wav").apply { mkdirs() }
            val nestedUnrelated = File(blockedPath, "keep.txt").apply { writeText("do not delete") }
            val capture = TrackingCapture(stopFailure = IllegalStateException("capture stop failed"))
            val publisher = TrackingPublisher()
            val decoderClosed = CountDownLatch(1)
            val mic = MockInterviewMicrophone(
                context = TestContext(cache),
                resolvedModel = modelFiles(root),
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = { capture },
                transcriptionFactory = { transcription(publisher, decoderClosed, transcriptions) },
                recordingFileFactory = { blockedPath },
            )
            val failure = expectThrows<Throwable> { mic.start() }
            assertFalse("cleanup exception must not replace the recorder failure", failure.message == "capture stop failed")
            assertEquals(1, capture.startCalls)
            assertEquals(1, capture.stopCalls)
            assertEquals(1, capture.releaseCalls)
            assertEquals(1, publisher.pausedUpdates)
            assertTrue("non-empty directory and its unrelated child must remain intact", nestedUnrelated.isFile)
            assertNull(mic.recordingFile)
            assertTrue(decoderClosed.await(2, TimeUnit.SECONDS))

            nestedUnrelated.delete()
            blockedPath.delete()
            blockedPath.writeBytes(ByteArray(64) { 4 })
            assertEquals(
                "recorder failure must release the reserved protection for later cleanup",
                1,
                MockInterviewVoiceAudioFiles.cleanupStale(cache),
            )
            assertFalse(blockedPath.exists())
        } finally {
            transcriptions.forEach { runCatching { it.stop() } }
            root.deleteRecursively()
        }
    }

    @Test
    fun productionStartFailureResetsStateAndSameInstanceRetrySucceedsThenStopReleasesOnce() {
        val root = testRoot("voice-start-retry")
        val transcriptions = mutableListOf<OfflineAsrTranscription>()
        var microphone: MockInterviewMicrophone? = null
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val context = TestContext(cache)
            val model = modelFiles(root)
            var failFileFactory = true
            val captures = mutableListOf<TrackingCapture>()
            val publishers = mutableListOf<TrackingPublisher>()
            val decoderLatches = mutableListOf<CountDownLatch>()
            val mic = MockInterviewMicrophone(
                context = context,
                resolvedModel = model,
                language = "zh",
                meetingCaptureActive = { false },
                onTranscript = {},
                captureFactory = {
                    TrackingCapture(samplesToDeliver = if (captures.isEmpty()) 0 else 320).also { captures += it }
                },
                transcriptionFactory = { _ ->
                    val publisher = TrackingPublisher().also { publishers += it }
                    val decoderClosed = CountDownLatch(1).also { decoderLatches += it }
                    transcription(publisher, decoderClosed, transcriptions)
                },
                recordingFileFactory = {
                    if (failFileFactory) throw IllegalStateException("file allocation failed")
                    MockInterviewVoiceAudioFiles.createRecordingFile(cache)
                },
            )
            microphone = mic

            val firstFailure = expectThrows<IllegalStateException> { mic.start() }
            assertEquals("file allocation failed", firstFailure.message)
            val firstCapture = captures.single()
            assertEquals(1, firstCapture.startCalls)
            assertEquals(1, firstCapture.stopCalls)
            assertEquals(1, firstCapture.releaseCalls)
            assertEquals(1, publishers.single().pausedUpdates)
            assertNull(mic.recordingFile)
            assertTrue(decoderLatches.single().await(2, TimeUnit.SECONDS))
            assertTrue(mic.stop())
            assertEquals("a failed start must leave no stale capture to stop twice", 1, firstCapture.stopCalls)
            assertEquals("a failed start must leave no stale capture to release twice", 1, firstCapture.releaseCalls)

            failFileFactory = false
            mic.start()
            val retryCapture = captures[1]
            val retryPublisher = publishers[1]
            val file = mic.recordingFile
            assertNotNull(file)
            assertTrue(file!!.isFile)
            assertEquals(1, retryCapture.startCalls)
            assertEquals(0, retryCapture.stopCalls)
            assertTrue("retry recording thread must start reading audio", retryCapture.firstRead.await(2, TimeUnit.SECONDS))

            assertTrue(mic.stop())
            assertEquals(1, retryCapture.stopCalls)
            assertEquals(1, retryCapture.releaseCalls)
            assertEquals(0, retryCapture.startCalls - 1)
            assertTrue(decoderLatches[1].await(2, TimeUnit.SECONDS))
            assertTrue(file.length() > WavFileRecorder.WAV_HEADER_BYTES)
            assertFalse(retryPublisher.state.active)
            assertTrue(MockInterviewVoiceAudioFiles.releaseAndDelete(file))
            assertFalse(file.exists())

            file.writeBytes(ByteArray(64) { 5 })
            assertEquals(1, MockInterviewVoiceAudioFiles.cleanupStale(cache))
            assertFalse(file.exists())
        } finally {
            microphone?.let { runCatching { it.stop() } }
            transcriptions.forEach { runCatching { it.stop() } }
            root.deleteRecursively()
        }
    }

    @Test
    fun viewModelStartFailureRollsBackUiPreservesDraftIgnoresLateCallbacksAndSupportsRetryManualEditAndSafeFinish() {
        val root = testRoot("voice-start-ui")
        val transcriptions = mutableListOf<OfflineAsrTranscription>()
        val captures = mutableListOf<TrackingCapture>()
        val publishers = mutableListOf<TrackingPublisher>()
        val decoderLatches = mutableListOf<CountDownLatch>()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val context = TestContext(cache)
            val model = modelFiles(root)
            val session = MockInterviewSession(
                id = "start-failure-ui",
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = false,
                    fullVoiceMode = true,
                ),
                stage = MockInterviewStage.ANSWERING,
                questions = listOf(
                    MockInterviewQuestion("q1", "Question q1", "technical"),
                    MockInterviewQuestion("q2", "Question q2", "technical"),
                ),
                answers = mapOf("q1" to "已有草稿"),
            )
            val harness = UiHarness(session)
            harness.viewModel.refresh(
                materialState = InterviewState(),
                projectState = ProjectLibraryState(),
                captureActive = false,
                modelReady = true,
                textCredentials = Credentials(),
            )
            var failStart = true
            var lateTranscriptCallback: ((TranscriptState) -> Unit)? = null
            var lateLevelCallback: ((Float, Int) -> Unit)? = null
            harness.viewModel.recordingSessionFactoryOverride = { onTranscript, onAudioLevel ->
                lateTranscriptCallback = onTranscript
                lateLevelCallback = onAudioLevel
                val fileFactory: (() -> File)? = if (failStart) {
                    { throw IllegalStateException("无法分配临时录音文件") }
                } else {
                    null
                }
                val capture = TrackingCapture(samplesToDeliver = if (failStart) 0 else 320).also { captures += it }
                val publisher = TrackingPublisher().also { publishers += it }
                val decoderClosed = CountDownLatch(1).also { decoderLatches += it }
                MockInterviewMicrophone(
                    context = context,
                    resolvedModel = model,
                    language = "zh",
                    meetingCaptureActive = { false },
                    onTranscript = onTranscript,
                    onAudioLevel = onAudioLevel,
                    recordingFileFactory = fileFactory,
                    captureFactory = { capture },
                    transcriptionFactory = { _ -> transcription(publisher, decoderClosed, transcriptions) },
                )
            }

            harness.viewModel.startRecording { false }
            harness.drain()
            var state = harness.viewModel.state.value
            val failedCapture = captures.single()
            assertEquals(1, failedCapture.startCalls)
            assertEquals(1, failedCapture.stopCalls)
            assertEquals(1, failedCapture.releaseCalls)
            assertEquals(1, publishers.single().pausedUpdates)
            assertEquals(MockInterviewRecordingStatus.ERROR, state.recording.status)
            assertFalse(state.recording.isActive)
            assertEquals("无法分配临时录音文件", state.recording.statusMessage)
            assertEquals("q1", state.recording.questionId)
            assertEquals("已有草稿", state.answerDrafts["q1"])
            assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
            assertTrue(state.notice.orEmpty().contains("回退文字模式"))
            assertTrue("UI must offer retry recording after start failure", state.canStartRecording)
            assertTrue("UI must still allow safe finish after start failure", state.canFinishSession)
            assertTrue(decoderLatches.single().await(2, TimeUnit.SECONDS))

            harness.viewModel.dispatch(
                MockInterviewAction.UpdateAnswerDraft("q1", "已有草稿\n手填补充"),
                null,
            )
            state = harness.viewModel.state.value
            assertEquals("已有草稿\n手填补充", state.answerDrafts["q1"])

            val oldTranscript = lateTranscriptCallback!!
            val oldLevel = lateLevelCallback!!
            oldTranscript(
                TranscriptState(
                    status = "迟到的转写",
                    finalized = listOf("迟到串题"),
                    partial = "迟到残句",
                    active = true,
                    stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                ),
            )
            oldLevel(0.9f, 77)
            harness.drain()
            state = harness.viewModel.state.value
            assertEquals(MockInterviewRecordingStatus.ERROR, state.recording.status)
            assertFalse(state.recording.committedTranscript.contains("迟到"))
            assertFalse(state.recording.partialTranscript.contains("迟到"))
            assertEquals("q1", state.recording.questionId)
            assertEquals("已有草稿\n手填补充", state.answerDrafts["q1"])
            assertNull(state.answerDrafts["q2"])
            assertEquals(0f, state.recording.audioLevel)

            // Retry uses the production default recording file and succeeds on the same ViewModel.
            failStart = false
            harness.viewModel.startRecording { false }
            harness.drain()
            state = harness.viewModel.state.value
            val retryCapture = captures[1]
            assertEquals(2, captures.size)
            assertEquals(MockInterviewRecordingStatus.RECORDING, state.recording.status)
            assertTrue(state.recording.isActive)
            assertEquals("q1", state.recording.questionId)
            assertEquals("已有草稿\n手填补充", state.answerDrafts["q1"])
            assertEquals(MockInterviewVoicePhase.LISTENING, state.voicePhase)
            assertEquals(1, retryCapture.startCalls)
            assertEquals(0, retryCapture.stopCalls)
            assertTrue("retry recording must deliver audio", retryCapture.firstRead.await(2, TimeUnit.SECONDS))

            harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
            harness.drain()
            state = harness.viewModel.state.value
            assertEquals(1, retryCapture.stopCalls)
            assertEquals(1, retryCapture.releaseCalls)
            assertFalse(state.recording.isActive)
            assertEquals(MockInterviewRecordingStatus.IDLE, state.recording.status)
            assertEquals("q1", state.recording.questionId)
            assertEquals("已有草稿\n手填补充", state.answerDrafts["q1"])
            assertTrue(state.recording.recordingAudioAvailable)
            val audioFiles = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME)
                .listFiles()
                ?.filter { it.isFile && it.name.startsWith("answer-") }
                .orEmpty()
            assertEquals("retry recording must leave one temporary answer file for replay", 1, audioFiles.size)

            var evaluationCalls = 0
            harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, _ ->
                evaluationCalls++
                throw AssertionError("zero provider answers must not be evaluated")
            }
            harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
            harness.drain()
            state = harness.viewModel.state.value
            assertEquals(MockInterviewUiStage.REPORT, state.stage)
            assertNull(state.report)
            assertEquals(0, evaluationCalls)
            assertEquals("已有草稿\n手填补充", state.answerDrafts["q1"])
            assertFalse(state.recording.isActive)
            assertFalse(state.recording.recordingAudioAvailable)
            assertFalse("safe finish must delete the temporary original", audioFiles.single().exists())
            assertTrue(state.notice.orEmpty().contains("未配置文字模型"))
        } finally {
            transcriptions.forEach { runCatching { it.stop() } }
            root.deleteRecursively()
        }
    }
}
