package com.interviewassistant.android

import android.app.Application
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Behavioral regressions for the v0.0.11 voice acceptance feedback:
 * 1) TTS service visibility, init timing, locale fallback and typed failure reasons,
 * 2) tail flush/drain on stop, question binding, local original-answer playback and cleanup,
 * 3) finishing with recording/errors/timeout/zero answers/missing provider never fabricates a report.
 */
class MockInterviewVoiceRepairTest {
    private class FallbackEngine : MockInterviewTtsEngine {
        var ttsListener: MockInterviewTtsListener? = null
        val spoken = mutableListOf<String>()
        val attemptedLocales = mutableListOf<Locale>()
        var supportedLocales: Set<Locale> = setOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE)
        var lastLocale: Locale? = null
        var lastUtteranceId: String? = null

        override fun setListener(listener: MockInterviewTtsListener) {
            this.ttsListener = listener
        }
        override fun setLanguage(locale: Locale): Boolean {
            attemptedLocales += locale
            lastLocale = locale
            return locale in supportedLocales
        }
        override fun speak(text: String, utteranceId: String): Boolean {
            spoken += utteranceId
            lastUtteranceId = utteranceId
            return true
        }
        override fun stop() = Unit
        override fun shutdown() = Unit

        fun complete() {
            ttsListener?.onDone(lastUtteranceId)
        }
    }

    private class RecordingPublisher : OfflineAsrTranscriptPublisher {
        var state = TranscriptState()
        var generation = 0L
        override fun begin(): Long { generation++; return generation }
        override fun update(id: Long, transform: (TranscriptState) -> TranscriptState) {
            if (id == generation) state = transform(state)
        }
    }

    private class FakeCall : Call {
        var canceled = false
            private set

        override fun request(): Request = Request.Builder().url("https://example.invalid/evaluate").build()
        override fun execute(): Response = error("unused in test")
        override fun enqueue(responseCallback: Callback) = error("unused in test")
        override fun cancel() { canceled = true }
        override fun isExecuted(): Boolean = false
        override fun isCanceled(): Boolean = canceled
        override fun timeout(): Timeout = Timeout()
        override fun clone(): Call = FakeCall()
    }

    private class RepairStore(initial: List<MockInterviewSession>) : MockInterviewSessionRepository {
        var sessions: List<MockInterviewSession> = initial
        val saved = mutableListOf<MockInterviewSession>()
        override fun load(): List<MockInterviewSession> = sessions
        override fun save(session: MockInterviewSession) {
            sessions = sessions.filterNot { it.id == session.id } + session
            saved += session
        }
        override fun delete(sessionId: String) {
            sessions = sessions.filterNot { it.id == sessionId }
        }
        override fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean {
            sessions = sessions.filterNot { it.id == exactMockId }
            return true
        }
    }

    private class VoiceHarness(session: MockInterviewSession) {
        val store = RepairStore(listOf(session))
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

    private class RepairSpeaker : MockInterviewSpeaker {
        var nextResult: MockInterviewTtsResult = MockInterviewTtsResult.Success
        val spoken = mutableListOf<Pair<String, String>>()
        var stopCalls = 0
            private set
        var shutdownCalls = 0
            private set

        override fun speak(text: String, languageTag: String, onDone: (Boolean) -> Unit) {
            speakResult(text, languageTag) { onDone(it.success) }
        }

        override fun speakResult(text: String, languageTag: String, onDone: (MockInterviewTtsResult) -> Unit) {
            spoken += text to languageTag
            onDone(nextResult)
        }

        override fun stop() { stopCalls++ }
        override fun shutdown() { shutdownCalls++ }
    }

    private class FakePlayback : MockInterviewPlayback {
        val played = mutableListOf<File>()
        var stopCalls = 0
            private set
        var releaseCalls = 0
            private set
        var callback: ((Boolean) -> Unit)? = null

        override fun play(file: File, onDone: (Boolean) -> Unit) {
            played += file
            callback = onDone
        }
        override fun stop() {
            stopCalls++
            callback = null
        }
        override fun release() {
            releaseCalls++
            callback = null
        }
        fun finish(success: Boolean) {
            val current = callback
            callback = null
            current?.invoke(success)
        }
    }

    private class FakeRecordingSession(
        private val store: MockInterviewTranscriptStore,
        override val recordingFile: File?,
        private val onStop: (FakeRecordingSession) -> Boolean,
        private val onLevel: (Float, Int) -> Unit,
    ) : MockInterviewRecordingSession {
        override val transcripts: MockInterviewTranscriptStore get() = store
        var starts = 0
            private set
        var stopCalls = 0
            private set
        var generation = 0L
            private set

        override fun start() {
            starts++
            generation = transcripts.begin()
        }

        override fun stop(): Boolean {
            stopCalls++
            return onStop(this)
        }

        fun publish(transform: (TranscriptState) -> TranscriptState) {
            transcripts.update(generation, transform)
        }

        fun emitLevel(level: Float, seconds: Int) = onLevel(level, seconds)
    }

    private fun question(id: String) = MockInterviewQuestion(id, "Question $id", "technical")

    private fun session(
        questions: List<MockInterviewQuestion>,
        answers: Map<String, String>,
        settings: MockInterviewSettings = MockInterviewSettings(
            role = "Android Engineer",
            questionCount = 5,
            ttsEnabled = false,
            fullVoiceMode = false,
        ),
    ) = MockInterviewSession(
        id = "voice-repair-session",
        settings = settings,
        stage = MockInterviewStage.ANSWERING,
        questions = questions,
        answers = answers,
    )

    private companion object {
        fun tempWavFile(): File {
            val dir = File(System.getProperty("java.io.tmpdir") ?: ".", "voice-repair-test")
            dir.mkdirs()
            val file = File.createTempFile("answer-", ".wav", dir)
            file.writeBytes(ByteArray(WavFileRecorder.WAV_HEADER_BYTES + 64) { 7 })
            return file
        }
    }

    private class RecordingSetup(
        val harness: VoiceHarness,
        val sessions: MutableList<FakeRecordingSession> = mutableListOf(),
        val files: MutableList<File> = mutableListOf(),
        var tail: String? = "最后一句尾音",
        var drained: Boolean = true,
        var customStop: ((FakeRecordingSession) -> Boolean)? = null,
    ) {
        init {
            harness.viewModel.recordingSessionFactoryOverride = { onTranscript, onAudioLevel ->
                val file = tempWavFile()
                val store = MockInterviewTranscriptStore(onTranscript)
                FakeRecordingSession(store, file, onStop = { session ->
                    val custom = customStop
                    if (custom != null) {
                        custom(session)
                    } else {
                        val spoken = tail
                        session.publish { current ->
                            current.copy(
                                finalized = if (spoken.isNullOrBlank()) current.finalized
                                else current.finalized + spoken,
                                partial = "",
                                active = false,
                                status = if (spoken.isNullOrBlank()) "本段未识别到语音" else "本地转写已完成",
                                stage = if (spoken.isNullOrBlank()) AssistPipelineStage.ASR_NO_TEXT
                                else AssistPipelineStage.TRANSCRIPT_FINALIZED,
                            )
                        }
                        drained
                    }
                }, onLevel = onAudioLevel).also { session ->
                    sessions += session
                    files += file
                }
            }
        }
    }

    @Test
    fun manifestDeclaresTtsServiceQueryForAndroid11Visibility() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        val manifest = candidates.firstOrNull { it.isFile }
        assertNotNull("AndroidManifest.xml must be readable from the unit test working directory", manifest)
        val text = manifest!!.readText()
        assertTrue(
            "Android 11+ package visibility requires a <queries> intent for android.intent.action.TTS_SERVICE",
            text.contains("android.intent.action.TTS_SERVICE"),
        )
    }

    @Test
    fun speakerFallsBackToChineseLocaleBeforeReportingUnavailable() {
        val engine = FallbackEngine().apply {
            supportedLocales = setOf(Locale.CHINESE)
        }
        val queue = ArrayDeque<() -> Unit>()
        val speaker = AndroidMockInterviewSpeaker(
            context = Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { queue.addLast(it) },
        )
        var result: MockInterviewTtsResult? = null
        speaker.speakResult("请介绍一下你的项目", MOCK_INTERVIEW_LANG_ZH) { result = it }
        assertNull("TTS completion must come from the engine callback", result)
        assertEquals(listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE), engine.attemptedLocales)
        assertEquals(Locale.CHINESE, engine.lastLocale)
        assertEquals(1, engine.spoken.size)
        engine.complete()
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(MockInterviewTtsResult.Success, result)
    }

    @Test
    fun speakerReportsTypedLanguageAndEngineFailures() {
        val engine = FallbackEngine().apply { supportedLocales = emptySet() }
        val queue = ArrayDeque<() -> Unit>()
        val speaker = AndroidMockInterviewSpeaker(
            context = Application(),
            engineFactory = MockInterviewTtsEngineFactory { onInit ->
                onInit(true)
                engine
            },
            postToMain = { queue.addLast(it) },
        )
        val results = mutableListOf<MockInterviewTtsResult>()
        speaker.speakResult("请介绍一下你的项目", MOCK_INTERVIEW_LANG_ZH) { results += it }
        while (queue.isNotEmpty()) queue.removeFirst().invoke()
        assertEquals(
            listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINESE, Locale.TRADITIONAL_CHINESE),
            engine.attemptedLocales,
        )
        assertTrue(engine.spoken.isEmpty())
        assertEquals(MockInterviewTtsFailure.LANGUAGE_UNAVAILABLE, results.single().failure)

        val missingQueue = ArrayDeque<() -> Unit>()
        val missing = AndroidMockInterviewSpeaker(
            context = Application(),
            engineFactory = MockInterviewTtsEngineFactory { null },
            postToMain = { missingQueue.addLast(it) },
        )
        var missingResult: MockInterviewTtsResult? = null
        missing.speakResult("Hello", MOCK_INTERVIEW_LANG_EN) { missingResult = it }
        while (missingQueue.isNotEmpty()) missingQueue.removeFirst().invoke()
        assertEquals(MockInterviewTtsFailure.ENGINE_UNAVAILABLE, missingResult?.failure)
    }

    @Test
    fun ttsFailureFallsBackWithoutOpeningMicrophoneAndRetryClearsFailure() {
        val harness = VoiceHarness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "a1"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = true,
                    fullVoiceMode = true,
                ),
            ),
        )
        val speaker = RepairSpeaker().apply {
            nextResult = MockInterviewTtsResult.failure(MockInterviewTtsFailure.ENGINE_UNAVAILABLE)
        }
        harness.viewModel.speakerFactory = { speaker }
        var recordingStarts = 0
        harness.viewModel.recordingStartOverride = { recordingStarts++ }
        val external = mutableListOf<MockInterviewAction>()

        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null) { external += it }
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(MockInterviewTtsFailure.ENGINE_UNAVAILABLE, state.ttsFailure)
        assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
        assertTrue(state.isVoiceFallback)
        assertEquals("语音朗读不可用，已回退文字模式；可查看文字题目继续作答。", state.notice)
        assertEquals(0, recordingStarts)
        assertFalse(state.recording.isActive)

        harness.viewModel.dispatch(MockInterviewAction.OpenTtsSettings, null) { external += it }
        assertEquals(listOf<MockInterviewAction>(MockInterviewAction.OpenTtsSettings), external)

        speaker.nextResult = MockInterviewTtsResult.Success
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        harness.drain()
        state = harness.viewModel.state.value
        assertNull(state.ttsFailure)
        assertEquals(1, recordingStarts)
        assertEquals(MockInterviewVoicePhase.LISTENING, state.voicePhase)
    }

    @Test
    fun segmenterFlushEmitsShortTailBeforeSilenceWindow() {
        val segments = mutableListOf<SpeechSegment>()
        val gate = SpeechSegmenter(segments::add)
        repeat(20) { gate.accept(ShortArray(320) { 1200 }, 320) }
        assertTrue("speech shorter than the 700ms silence window is still buffered before flush", segments.isEmpty())
        gate.flush()
        assertEquals(1, segments.size)
        assertFalse(segments.single().continuation)
        assertTrue(segments.single().pcm.isNotEmpty())
    }

    @Test
    fun segmenterFlushFinalizesLongContinuationWithRemainingTail() {
        val segments = mutableListOf<SpeechSegment>()
        val gate = SpeechSegmenter(segments::add)
        val frame = ShortArray(320) { 1200 }
        repeat(600) { gate.accept(frame, frame.size) }
        assertTrue("long speech hard-cuts into a continuation segment", segments.any { it.continuation })
        val beforeTail = segments.size
        repeat(5) { gate.accept(frame, frame.size) }
        gate.flush()
        assertTrue(segments.size > beforeTail)
        val terminal = segments.last()
        assertFalse("flush closes the continuation with a terminal segment", terminal.continuation)
        assertTrue("remaining tail PCM must not be dropped", terminal.pcm.isNotEmpty())
    }

    @Test
    fun offlineAsrFinishFlushesQueuedTailAndPublishesItBeforeReturning() {
        val publisher = RecordingPublisher()
        val session = OfflineAsrTranscription(
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray) = "最后一句尾音"
                    override fun close() = Unit
                }
            },
            trace = {},
            transcriptPublisher = publisher,
        )
        try {
            val voiced = ShortArray(3200) { if (it % 2 == 0) 1200 else -1200 }
            session.sendAudio(voiced, voiced.size)
            val drained = session.finish(2000L)
            assertTrue(drained)
            assertTrue(publisher.state.finalized.any { it.contains("最后一句尾音") })
            assertFalse(publisher.state.active)
        } finally {
            session.stop()
        }
    }

    @Test
    fun offlineAsrFinishTimeoutStopsWorkerSoLateDecodeCannotPublish() {
        val publisher = RecordingPublisher()
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val session = OfflineAsrTranscription(
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String {
                        decodeStarted.countDown()
                        releaseDecode.await(2, TimeUnit.SECONDS)
                        return "迟到尾句"
                    }
                    override fun close() = Unit
                }
            },
            trace = {},
            transcriptPublisher = publisher,
        )
        try {
            val voiced = ShortArray(3200) { if (it % 2 == 0) 1200 else -1200 }
            session.sendAudio(voiced, voiced.size)
            val drained = session.finish(80L)
            assertFalse("blocked decoder must time out instead of hanging stop", drained)
            assertTrue("decode must start once the tail segment is flushed", decodeStarted.await(2, TimeUnit.SECONDS))
            assertFalse(publisher.state.finalized.any { it.contains("迟到尾句") })
            releaseDecode.countDown()
            Thread.sleep(120L)
            assertFalse("late decode result must be discarded after timeout stop",
                publisher.state.finalized.any { it.contains("迟到尾句") })
        } finally {
            releaseDecode.countDown()
            session.stop()
        }
    }

    @Test
    fun wavFileRecorderWritesTemporaryOriginalAudioWithValidHeader() {
        val dir = File(System.getProperty("java.io.tmpdir") ?: ".", "voice-repair-test")
        dir.mkdirs()
        val file = File.createTempFile("wav-record-", ".wav", dir)
        val recorder = WavFileRecorder(file)
        recorder.write(shortArrayOf(100, -200, 300), 3)
        recorder.closeAndFinalize()
        val bytes = file.readBytes()
        assertEquals(44 + 6, bytes.size)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals(6, ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        file.delete()
    }

    @Test
    fun manualStopFlushesTailShowsPreviewPreservesDraftAndReplaysLocalAudio() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        val setup = RecordingSetup(harness)
        val playback = FakePlayback()
        harness.viewModel.playbackFactory = { playback }

        harness.viewModel.startRecording { false }
        assertEquals(1, setup.sessions.size)
        val first = setup.sessions.single()
        assertEquals(1, first.starts)
        var state = harness.viewModel.state.value
        assertEquals(MockInterviewRecordingStatus.RECORDING, state.recording.status)
        assertTrue(state.recording.isActive)
        assertEquals("q1", state.recording.questionId)
        assertTrue(state.canFinishSession)

        first.emitLevel(0.7f, 4)
        harness.drain()
        assertEquals(0.7f, harness.viewModel.state.value.recording.audioLevel)
        assertEquals(4, harness.viewModel.state.value.recording.durationSeconds)

        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(1, first.stopCalls)
        assertFalse(state.recording.isActive)
        assertEquals(MockInterviewRecordingStatus.IDLE, state.recording.status)
        assertEquals("最后一句尾音", state.recording.committedTranscript)
        assertTrue(state.recording.statusMessage.orEmpty().contains("转写完成"))
        assertTrue(state.recording.recordingAudioAvailable)
        assertEquals("q1", state.recording.questionId)
        assertEquals("已有草稿", state.answerDrafts["q1"])
        assertTrue(first.recordingFile!!.isFile)
        assertTrue(state.canPlayRecording)

        // Late transcript/level callbacks after stop must not overwrite the finalized preview.
        first.emitLevel(0.2f, 99)
        first.publish { it.copy(finalized = listOf("迟到尾句"), partial = "迟到部分", active = false) }
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals("最后一句尾音", state.recording.committedTranscript)
        assertEquals("", state.recording.partialTranscript)
        assertEquals(0f, state.recording.audioLevel)
        assertEquals(0, state.recording.durationSeconds)
        assertFalse(state.recording.isActive)
        assertEquals("已有草稿", state.answerDrafts["q1"])

        harness.viewModel.dispatch(
            MockInterviewAction.AppendTranscriptToDraft("q1", state.recording.combinedTranscriptPreview),
            null,
        )
        state = harness.viewModel.state.value
        assertEquals("已有草稿\n最后一句尾音", state.answerDrafts["q1"])
        assertFalse("preview is cleared after inserting, draft keeps both parts", state.recording.hasTranscriptPreview)
        assertTrue("recorded audio stays available for same-question replay", state.recording.recordingAudioAvailable)

        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        state = harness.viewModel.state.value
        assertEquals(listOf(first.recordingFile), playback.played)
        assertTrue(state.recording.isPlayingRecording)
        assertTrue(state.recording.playbackStatusMessage.orEmpty().contains("正在回听"))
        playback.finish(true)
        harness.drain()
        state = harness.viewModel.state.value
        assertFalse(state.recording.isPlayingRecording)
        assertNull(state.recording.playbackStatusMessage)

        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        val activeCallback = playback.callback
        assertNotNull(activeCallback)
        val stopsBeforeExplicitStop = playback.stopCalls
        harness.viewModel.dispatch(MockInterviewAction.StopPlayback, null)
        assertEquals(stopsBeforeExplicitStop + 1, playback.stopCalls)
        activeCallback!!.invoke(false)
        harness.drain()
        state = harness.viewModel.state.value
        assertFalse(state.recording.isPlayingRecording)
        assertNull("late playback callback after explicit stop must be ignored", state.recording.playbackStatusMessage)
    }

    @Test
    fun originalAudioReplayIsStoppedByNewRecordingAndCleanedOnQuestionChangeAndExit() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        val setup = RecordingSetup(harness)
        val playback = FakePlayback()
        harness.viewModel.playbackFactory = { playback }

        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        val firstFile = setup.files.first()
        assertTrue(firstFile.isFile)
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertTrue(harness.viewModel.state.value.recording.isPlayingRecording)

        // Starting a new take stops playback and replaces the previous temporary file.
        harness.viewModel.startRecording { false }
        assertEquals(2, setup.sessions.size)
        assertTrue("previous playback must be stopped by re-record", playback.stopCalls >= 1)
        assertFalse(harness.viewModel.state.value.recording.isPlayingRecording)
        assertFalse("previous temporary original must be deleted on re-record", firstFile.exists())
        val secondFile = setup.files[1]
        assertTrue(secondFile.isFile)
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertEquals("recording and playback are mutually exclusive", 1, playback.played.size)
        assertFalse(harness.viewModel.state.value.recording.isPlayingRecording)

        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        // Next question removes the old take; playback never crosses questions.
        harness.viewModel.dispatch(MockInterviewAction.NextQuestion, null)
        harness.drain()
        assertTrue("temporary original must be deleted when leaving its question", !secondFile.exists())
        assertEquals("q2", harness.viewModel.state.value.currentQuestion?.id)
        assertFalse(harness.viewModel.state.value.recording.recordingAudioAvailable)
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertEquals(1, playback.played.size)
        assertTrue(harness.viewModel.state.value.recording.playbackStatusMessage.orEmpty().contains("暂无可回听"))

        // Recording on q2 then navigating back cleans the capture and temporary file.
        harness.viewModel.startRecording { false }
        assertEquals(3, setup.sessions.size)
        val thirdFile = setup.files[2]
        assertTrue(thirdFile.isFile)
        var external: MockInterviewAction? = null
        harness.viewModel.dispatch(MockInterviewAction.NavigateBack, null) { external = it }
        assertEquals(MockInterviewAction.NavigateBack, external)
        assertEquals(1, setup.sessions[2].stopCalls)
        assertFalse("temporary original must be deleted on screen exit", thirdFile.exists())
        assertFalse(harness.viewModel.state.value.recording.isActive)

        // Backgrounding also stops capture and cleans the temporary original.
        harness.viewModel.startRecording { false }
        assertEquals(4, setup.sessions.size)
        val fourthFile = setup.files[3]
        assertTrue(fourthFile.isFile)
        harness.viewModel.onHostBackgrounded()
        assertEquals(1, setup.sessions[3].stopCalls)
        assertFalse("temporary original must be deleted when app backgrounds", fourthFile.exists())
        assertFalse(harness.viewModel.state.value.recording.isActive)
    }

    @Test
    fun fullVoiceStopKeepsVisibleTailPreviewForEditAndReplayUntilExplicitConfirmAdvances() {
        val harness = VoiceHarness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "已有草稿"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = false,
                    fullVoiceMode = true,
                ),
            ),
        )
        val playback = FakePlayback()
        harness.viewModel.playbackFactory = { playback }
        val setup = RecordingSetup(harness, tail = "补充尾句")
        harness.viewModel.startRecording { false }
        assertEquals(1, setup.sessions.size)
        assertEquals("q1", harness.viewModel.state.value.recording.questionId)
        assertEquals(MockInterviewVoicePhase.LISTENING, harness.viewModel.state.value.voicePhase)

        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(1, setup.sessions[0].stopCalls)
        assertEquals("q1", state.currentQuestion?.id)
        assertEquals("existing draft is not overwritten before explicit insert", "已有草稿", state.answerDrafts["q1"])
        assertEquals(MockInterviewVoicePhase.IDLE, state.voicePhase)
        assertFalse(state.recording.isActive)
        assertEquals("补充尾句", state.recording.committedTranscript)
        assertEquals("q1", state.recording.questionId)
        assertTrue(state.recording.hasTranscriptPreview)
        assertTrue(state.recording.statusMessage.orEmpty().contains("转写完成"))
        assertTrue(state.recording.recordingAudioAvailable)
        assertTrue(state.canPlayRecording)
        assertTrue("full-voice stop must stay on the question until confirmed", setup.files[0].isFile)
        assertEquals(1, setup.sessions.size)
        assertNull(state.answerDrafts["q2"])

        // Original-answer replay works immediately after a full-voice stop.
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertTrue(harness.viewModel.state.value.recording.isPlayingRecording)
        assertEquals(listOf(setup.files[0]), playback.played)
        val activeCallback = playback.callback
        assertNotNull(activeCallback)
        harness.viewModel.dispatch(MockInterviewAction.StopPlayback, null)
        activeCallback!!.invoke(false)
        harness.drain()
        assertFalse(harness.viewModel.state.value.recording.isPlayingRecording)
        assertNull(harness.viewModel.state.value.recording.playbackStatusMessage)

        // Appending the visible preview preserves existing text and keeps the audio replayable.
        harness.viewModel.dispatch(
            MockInterviewAction.AppendTranscriptToDraft("q1", state.recording.combinedTranscriptPreview),
            null,
        )
        state = harness.viewModel.state.value
        assertEquals("已有草稿\n补充尾句", state.answerDrafts["q1"])
        assertFalse(state.recording.hasTranscriptPreview)
        assertTrue(state.recording.recordingAudioAvailable)
        assertTrue(state.canPlayRecording)

        // Explicit confirmation advances, cleans the previous take and starts recording on q2.
        harness.viewModel.dispatch(MockInterviewAction.ConfirmCurrentAnswer("q1"), null)
        harness.drain()
        state = harness.viewModel.state.value
        assertTrue("q1" in state.confirmedQuestionIds)
        assertEquals("q2", state.currentQuestion?.id)
        assertFalse("temporary original of the previous question is cleaned on advance",
            setup.files[0].exists())
        assertEquals("full-voice mode starts listening on the next unanswered question", 2, setup.sessions.size)
        assertEquals(1, setup.sessions[1].starts)
        assertEquals("q2", state.recording.questionId)
        assertEquals(MockInterviewRecordingStatus.RECORDING, state.recording.status)
        assertFalse("next question must not inherit the previous transcript preview",
            state.recording.hasTranscriptPreview)
        assertNull(state.answerDrafts["q2"])

        // A late callback from the previous question's session must not be attached to q2.
        setup.sessions[0].publish {
            it.copy(finalized = listOf("旧题迟到尾句"), partial = "旧题迟到部分", active = false)
        }
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals("q2", state.recording.questionId)
        assertFalse(state.recording.committedTranscript.contains("旧题"))
        assertFalse(state.recording.partialTranscript.contains("旧题"))
        assertEquals("q2", state.recording.questionId)

        // Empty recognition keeps the question, shows retry/manual hints, and preserves recorded audio.
        setup.tail = null
        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals("q2", state.currentQuestion?.id)
        assertNull(state.answerDrafts["q2"])
        assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
        assertEquals(MockInterviewRecordingStatus.IDLE, state.recording.status)
        assertEquals("q2", state.recording.questionId)
        assertTrue(state.recording.statusMessage.orEmpty().contains("未识别到语音内容"))
        assertTrue(state.recording.recordingAudioAvailable)
        assertFalse(state.recording.isActive)
        assertTrue("retry must be available after an empty result", state.recording.recordingAudioAvailable)

        harness.viewModel.startRecording { false }
        assertEquals(3, setup.sessions.size)
        assertEquals("q2", harness.viewModel.state.value.recording.questionId)
        assertEquals(MockInterviewRecordingStatus.RECORDING, harness.viewModel.state.value.recording.status)
        harness.viewModel.onHostBackgrounded()
    }

    @Test
    fun recordingTimeoutKeepsDraftAndAudioForReplayAndAllowsRetry() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        val setup = RecordingSetup(harness, drained = false)
        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(MockInterviewRecordingStatus.ERROR, state.recording.status)
        assertTrue(state.recording.statusMessage.orEmpty().contains("超时"))
        assertTrue(state.recording.recordingAudioAvailable)
        assertEquals("q1", state.recording.questionId)
        assertEquals("已有草稿", state.answerDrafts["q1"])
        assertFalse(state.recording.isActive)
        assertTrue(state.canPlayRecording)

        harness.viewModel.dispatch(MockInterviewAction.ClearTranscriptPreview, null)
        state = harness.viewModel.state.value
        assertTrue("clearing the preview must not delete the temporary original for replay",
            state.recording.recordingAudioAvailable)
        assertTrue(state.recording.recordingAudioAvailable)
        assertTrue(state.canPlayRecording)

        val oldFile = setup.files.single()
        harness.viewModel.startRecording { false }
        assertEquals(2, setup.sessions.size)
        assertFalse("retry recording deletes the timed-out temporary original", oldFile.exists())
        assertEquals(MockInterviewRecordingStatus.RECORDING, harness.viewModel.state.value.recording.status)
        harness.viewModel.onHostBackgrounded()
    }

    @Test
    fun asrErrorDuringRecordingStopsMicFallsBackAndStillAllowsOriginalReplay() {
        val harness = VoiceHarness(
            session(
                listOf(question("q1"), question("q2")),
                mapOf("q1" to "已有草稿"),
                settings = MockInterviewSettings(
                    role = "Android Engineer",
                    questionCount = 5,
                    ttsEnabled = false,
                    fullVoiceMode = true,
                ),
            ),
        )
        val setup = RecordingSetup(harness, customStop = { true })
        val playback = FakePlayback()
        harness.viewModel.playbackFactory = { playback }
        harness.viewModel.startRecording { false }
        val first = setup.sessions.single()

        first.publish {
            it.copy(
                stage = AssistPipelineStage.ASR_ERROR,
                status = "本地转写失败",
                active = false,
                finalized = listOf("已出的前句"),
                partial = "残句",
            )
        }
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(1, first.stopCalls)
        assertEquals(MockInterviewRecordingStatus.ERROR, state.recording.status)
        assertFalse(state.recording.isActive)
        assertEquals(MockInterviewVoicePhase.TEXT_FALLBACK, state.voicePhase)
        assertTrue(state.notice.orEmpty().contains("本地转写失败"))
        assertEquals("已出的前句", state.recording.committedTranscript)
        assertEquals("残句", state.recording.partialTranscript)
        assertEquals("本地转写失败", state.recording.statusMessage)
        assertTrue(state.recording.recordingAudioAvailable)
        assertEquals("q1", state.recording.questionId)
        assertEquals("已有草稿", state.answerDrafts["q1"])

        assertTrue("recognition failure still permits replaying the original answer", state.canPlayRecording)
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertTrue(harness.viewModel.state.value.recording.isPlayingRecording)
        assertEquals(listOf(first.recordingFile), playback.played)
        playback.finish(false)
        harness.drain()
        state = harness.viewModel.state.value
        assertFalse(state.recording.isPlayingRecording)
        assertTrue(state.recording.playbackStatusMessage.orEmpty().contains("无法播放原声"))

        harness.viewModel.startRecording { false }
        assertEquals(2, setup.sessions.size)
        assertEquals("q1", harness.viewModel.state.value.recording.questionId)
        assertEquals(MockInterviewRecordingStatus.RECORDING, harness.viewModel.state.value.recording.status)
        harness.viewModel.onHostBackgrounded()
    }

    @Test
    fun finishWithoutProviderOrAnswersEndsSessionWithoutFabricatedReport() {
        val harness = VoiceHarness(session(listOf(question("q1")), emptyMap()))
        var evaluationCalls = 0
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, _ ->
            evaluationCalls++
            FakeCall()
        }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertNull("No placeholder report may be fabricated when evaluation is skipped", state.report)
        assertEquals(0, evaluationCalls)
        assertEquals(emptyMap<String, String>(), state.answerDrafts)
        assertFalse(state.isSubmitting)
    }

    @Test
    fun finishWhileRecordingAppendsTailKeepsDraftAndSkipsEvaluationWhenProviderMissing() {
        val harness = VoiceHarness(
            session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")),
        )
        val setup = RecordingSetup(harness, tail = "结束前尾句")
        var evaluationCalls = 0
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, _ ->
            evaluationCalls++
            FakeCall()
        }
        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(1, setup.sessions.single().stopCalls)
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertNull(state.report)
        assertEquals(0, evaluationCalls)
        assertEquals("已有草稿\n结束前尾句", state.answerDrafts["q1"])
        assertFalse(state.recording.isActive)
        assertFalse(state.recording.recordingAudioAvailable)
        assertFalse("finishing deletes the temporary original", setup.files.single().exists())
        assertTrue(state.notice.orEmpty().contains("未配置文字模型"))
        assertNull(state.error)
        assertFalse(state.isSubmitting)
    }

    @Test
    fun finishWithZeroAnswersWhenProviderConfiguredDoesNotEvaluateOrFabricateReport() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), emptyMap()))
        harness.viewModel.credentialsOverride = Credentials(deepSeekKey = "test-key", model = "deepseek-chat")
        var evaluationCalls = 0
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, _ ->
            evaluationCalls++
            FakeCall()
        }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertNull(state.report)
        assertEquals("zero answers must never call the evaluation model", 0, evaluationCalls)
        assertTrue(state.notice.orEmpty().contains("没有可评估的答案"))
        assertTrue(state.answerDrafts.isEmpty())
        assertFalse(state.isSubmitting)
    }

    @Test
    fun finishWhileRecordingWithAnswersAndProviderAppendsTailBeforeEvaluation() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        harness.viewModel.credentialsOverride = Credentials(deepSeekKey = "test-key", model = "deepseek-chat")
        val setup = RecordingSetup(harness, tail = "尾句进入评估")
        var capturedAnswers: Map<String, String>? = null
        var pending: ((Result<MockInterviewReport>) -> Unit)? = null
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, answers, _, onResult ->
            capturedAnswers = answers
            pending = onResult
            FakeCall()
        }
        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        var state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.EVALUATING, state.stage)
        assertTrue(state.isSubmitting)
        assertEquals("已有草稿\n尾句进入评估", capturedAnswers?.get("q1"))
        assertFalse(state.recording.isActive)
        assertFalse("temporary audio is cleaned when finishing", setup.files.single().exists())

        pending!!.invoke(Result.success(MockInterviewReport(
            overallScore = 80,
            summary = "ok",
            strengths = emptyList(),
            improvements = emptyList(),
            answers = emptyList(),
        )))
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertEquals(80, state.report?.overallScore)
        assertEquals("已有草稿\n尾句进入评估", state.answerDrafts["q1"])
        assertFalse(state.isSubmitting)
    }

    @Test
    fun lateEvaluationCallbackAfterStartingNewSessionIsIgnored() {
        val harness = VoiceHarness(session(listOf(question("q1")), mapOf("q1" to "已有草稿")))
        harness.viewModel.credentialsOverride = Credentials(deepSeekKey = "test-key", model = "deepseek-chat")
        var pending: ((Result<MockInterviewReport>) -> Unit)? = null
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, onResult ->
            pending = onResult
            FakeCall()
        }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        assertEquals(MockInterviewUiStage.EVALUATING, harness.viewModel.state.value.stage)
        harness.viewModel.dispatch(MockInterviewAction.StartNewSession, null)
        pending!!.invoke(Result.success(MockInterviewReport(
            overallScore = 90,
            summary = "late",
            strengths = emptyList(),
            improvements = emptyList(),
            answers = emptyList(),
        )))
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.SETUP, state.stage)
        assertNull("late evaluation callback from a previous session must be ignored", state.report)
        assertFalse(state.isSubmitting)
    }

    @Test
    fun finishAfterAsrFailurePreservesPartialTailEndsSafelyAndDeletesTemporaryAudio() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        val setup = RecordingSetup(harness, customStop = { true })
        var evaluationCalls = 0
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, _ ->
            evaluationCalls++
            FakeCall()
        }
        harness.viewModel.startRecording { false }
        val first = setup.sessions.single()
        first.publish {
            it.copy(
                stage = AssistPipelineStage.ASR_ERROR,
                status = "本地转写失败",
                active = false,
                finalized = listOf("已出的前句"),
                partial = "残句",
            )
        }
        harness.drain()
        assertEquals(MockInterviewRecordingStatus.ERROR, harness.viewModel.state.value.recording.status)
        assertTrue(setup.files.single().isFile)

        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        harness.drain()
        val state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertNull("failed transcription must not produce a fabricated report", state.report)
        assertEquals(0, evaluationCalls)
        assertEquals("已有草稿\n已出的前句 残句", state.answerDrafts["q1"])
        assertFalse(state.recording.isActive)
        assertFalse(state.recording.recordingAudioAvailable)
        assertFalse("finishing deletes the temporary original", setup.files.single().exists())
        assertTrue(state.notice.orEmpty().contains("未配置文字模型"))
        assertNull(state.error)
        assertFalse(state.isSubmitting)
    }

    @Test
    fun evaluationFailureReturnsToAnsweringWithPreservedTailAndRetryCanSucceed() {
        val harness = VoiceHarness(session(listOf(question("q1"), question("q2")), mapOf("q1" to "已有草稿")))
        harness.viewModel.credentialsOverride = Credentials(deepSeekKey = "test-key", model = "deepseek-chat")
        val setup = RecordingSetup(harness, tail = "尾句保留")
        var capturedAnswers: Map<String, String>? = null
        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, answers, _, onResult ->
            capturedAnswers = answers
            onResult(Result.failure(IllegalStateException("评估网络失败")))
            FakeCall()
        }
        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.RequestEvaluateAnswers, null)
        harness.drain()
        var state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.ANSWERING, state.stage)
        assertFalse(state.isSubmitting)
        assertNull(state.report)
        assertTrue(state.error?.message.orEmpty().contains("评估网络失败"))
        assertEquals(MockInterviewRetryAction.EVALUATE_ANSWERS, state.error?.retryAction)
        assertEquals("已有草稿\n尾句保留", capturedAnswers?.get("q1"))
        assertEquals("已有草稿\n尾句保留", state.answerDrafts["q1"])
        assertFalse(state.recording.isActive)
        assertFalse("temporary original is cleaned even when evaluation fails", setup.files.single().exists())

        harness.viewModel.evaluationClient = MockInterviewEvaluationClient { _, _, _, _, _, onResult ->
            onResult(Result.success(MockInterviewReport(
                overallScore = 85,
                summary = "ok",
                strengths = emptyList(),
                improvements = emptyList(),
                answers = emptyList(),
            )))
            FakeCall()
        }
        harness.viewModel.dispatch(MockInterviewAction.RetryError(MockInterviewRetryAction.EVALUATE_ANSWERS), null)
        harness.drain()
        state = harness.viewModel.state.value
        assertEquals(MockInterviewUiStage.REPORT, state.stage)
        assertEquals(85, state.report?.overallScore)
        assertEquals("已有草稿\n尾句保留", state.answerDrafts["q1"])
        assertFalse(state.isSubmitting)
    }

    @Test
    fun returnToSetupResumeAndNewSessionCleanTemporaryAudioAndPlayback() {
        val returnHarness = VoiceHarness(session(listOf(question("q1")), mapOf("q1" to "已有草稿")))
        val returnSetup = RecordingSetup(returnHarness)
        val returnPlayback = FakePlayback()
        returnHarness.viewModel.playbackFactory = { returnPlayback }
        returnHarness.viewModel.startRecording { false }
        returnHarness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        returnHarness.drain()
        val returnFile = returnSetup.files.single()
        assertTrue(returnFile.isFile)
        returnHarness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertTrue(returnHarness.viewModel.state.value.recording.isPlayingRecording)
        returnHarness.viewModel.dispatch(MockInterviewAction.ReturnToSetup, null)
        var state = returnHarness.viewModel.state.value
        assertEquals(MockInterviewUiStage.SETUP, state.stage)
        assertFalse("temporary original must be deleted on returning to setup", returnFile.exists())
        assertFalse(state.recording.recordingAudioAvailable)
        assertFalse(state.recording.isPlayingRecording)
        assertFalse(state.recording.isActive)
        assertTrue(returnPlayback.stopCalls >= 1)

        val resumeHarness = VoiceHarness(session(listOf(question("q1")), mapOf("q1" to "已有草稿")))
        val resumeSetup = RecordingSetup(resumeHarness)
        val resumePlayback = FakePlayback()
        resumeHarness.viewModel.playbackFactory = { resumePlayback }
        resumeHarness.viewModel.startRecording { false }
        resumeHarness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        resumeHarness.drain()
        val resumeFile = resumeSetup.files.single()
        assertTrue(resumeFile.isFile)
        resumeHarness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        resumeHarness.viewModel.dispatch(MockInterviewAction.ResumeHistorySession("voice-repair-session"), null)
        state = resumeHarness.viewModel.state.value
        assertEquals("q1", state.currentQuestion?.id)
        assertFalse("temporary original must be deleted on resuming another session", resumeFile.exists())
        assertFalse(state.recording.recordingAudioAvailable)
        assertFalse(state.recording.isPlayingRecording)
        assertTrue(resumePlayback.stopCalls >= 1)

        resumeHarness.viewModel.startRecording { false }
        resumeHarness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        resumeHarness.drain()
        val secondFile = resumeSetup.files[1]
        assertTrue(secondFile.isFile)
        resumeHarness.viewModel.dispatch(MockInterviewAction.StartNewSession, null)
        state = resumeHarness.viewModel.state.value
        assertFalse("temporary original must be deleted on starting a new session", secondFile.exists())
        assertFalse(state.recording.recordingAudioAvailable)
        assertFalse(state.recording.isPlayingRecording)
        assertFalse(state.recording.isActive)
        assertEquals(MockInterviewUiStage.SETUP, state.stage)
    }

    @Test
    fun onClearedStopsCapturePlaybackDeletesTemporaryAudioAndShutsDownSpeaker() {
        val harness = VoiceHarness(session(listOf(question("q1")), mapOf("q1" to "已有草稿")))
        val setup = RecordingSetup(harness)
        val speaker = RepairSpeaker()
        val playback = FakePlayback()
        harness.viewModel.speakerFactory = { speaker }
        harness.viewModel.playbackFactory = { playback }
        harness.viewModel.dispatch(MockInterviewAction.SpeakCurrentQuestion, null)
        harness.drain()
        assertEquals(1, speaker.spoken.size)
        harness.viewModel.startRecording { false }
        harness.viewModel.dispatch(MockInterviewAction.StopRecording, null)
        harness.drain()
        val file = setup.files.single()
        assertTrue(file.isFile)
        harness.viewModel.dispatch(MockInterviewAction.PlayRecording, null)
        assertTrue(harness.viewModel.state.value.recording.isPlayingRecording)

        val onCleared = MockInterviewViewModel::class.java.getDeclaredMethod("onCleared")
        onCleared.isAccessible = true
        onCleared.invoke(harness.viewModel)

        assertFalse("temporary original must be deleted when ViewModel is cleared", file.exists())
        assertTrue("playback resources must be released on clear", playback.releaseCalls >= 1)
        assertEquals("speaker must be shut down on clear", 1, speaker.shutdownCalls)
    }

    @Test
    fun concretePlaybackRejectsMissingFileWithoutStartingPlayer() {
        val playback = AndroidMockInterviewPlayback()
        var done: Boolean? = null
        playback.play(File("missing-voice-repair.wav")) { done = it }
        assertEquals(false, done)
        playback.stop()
        playback.release()
    }

    @Test
    fun startupCleanupRemovesStaleAnswerWavsLeftByCrashOrForceStop() {
        val cache = File(System.getProperty("java.io.tmpdir") ?: ".", "voice-repair-restart-${System.nanoTime()}")
            .apply { mkdirs() }
        try {
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).apply { mkdirs() }
            val currentName = File(voiceDir, "answer-1730000000000-123456.wav")
            val legacyNegativeNonce = File(voiceDir, "answer-1730000000001--98765.wav")
            for (file in listOf(currentName, legacyNegativeNonce)) {
                val recorder = WavFileRecorder(file)
                recorder.write(shortArrayOf(100, -100, 200), 3)
                recorder.closeAndFinalize()
                assertTrue(file.isFile)
            }

            assertEquals(
                "a fresh process has no protected takes and removes only stale app-private WAVs",
                2,
                MockInterviewVoiceAudioFiles.cleanupStale(cache),
            )
            assertFalse(currentName.exists())
            assertFalse(legacyNegativeNonce.exists())
            assertEquals(0, MockInterviewVoiceAudioFiles.cleanupStale(cache))
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun startupCleanupProtectsActiveRecordingDuringConcurrentCleanupUntilReleased() {
        val cache = File(System.getProperty("java.io.tmpdir") ?: ".", "voice-repair-active-${System.nanoTime()}")
            .apply { mkdirs() }
        var activeFile: File? = null
        try {
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME)
            val active = MockInterviewVoiceAudioFiles.createRecordingFile(cache)
            activeFile = active
            assertEquals(voiceDir.canonicalFile, active.parentFile?.canonicalFile)
            val recorder = WavFileRecorder(active)
            recorder.write(shortArrayOf(300, -300), 2)
            recorder.closeAndFinalize()
            val stale = File(voiceDir, "answer-1-2.wav").apply { writeBytes(ByteArray(80) { 1 }) }

            val start = CountDownLatch(1)
            val cleaners = List(4) {
                Thread {
                    start.await()
                    repeat(50) { MockInterviewVoiceAudioFiles.cleanupStale(cache) }
                }
            }
            cleaners.forEach { it.start() }
            start.countDown()
            cleaners.forEach { it.join(5_000) }

            assertFalse("stale take is removed by concurrent startup cleanup", stale.exists())
            assertTrue("active recording must survive concurrent cleanup", active.isFile)
            assertTrue(active.length() > WavFileRecorder.WAV_HEADER_BYTES)

            assertTrue(MockInterviewVoiceAudioFiles.releaseAndDelete(active))
            assertFalse(active.exists())
            activeFile = null
            active.writeBytes(ByteArray(80) { 2 })
            assertEquals("released path is eligible for later crash-residue cleanup", 1,
                MockInterviewVoiceAudioFiles.cleanupStale(cache))
            assertFalse(active.exists())
        } finally {
            activeFile?.let { MockInterviewVoiceAudioFiles.releaseAndDelete(it) }
            cache.deleteRecursively()
        }
    }

    @Test
    fun startupCleanupNeverDeletesUnrelatedFilesOrTraversesOtherPrivateDirectories() {
        val cache = File(System.getProperty("java.io.tmpdir") ?: ".", "voice-repair-unrelated-${System.nanoTime()}")
            .apply { mkdirs() }
        try {
            val voiceDir = File(cache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).apply { mkdirs() }
            val stale = File(voiceDir, "answer-10-20.wav").apply { writeBytes(ByteArray(80) { 1 }) }
            val unrelated = listOf(
                "answer-notes.wav",
                "answer-10.wav",
                "answer-10-20.wav.bak",
                "answer-999-888.WAV",
                "answer--10-20.wav",
                "meeting-10-20.wav",
            ).map { name -> File(voiceDir, name).apply { writeBytes(ByteArray(32) { 2 }) } }
            val matchingDirectory = File(voiceDir, "answer-30-40.wav").apply { mkdirs() }
            val nestedInMatchingDirectory = File(matchingDirectory, "answer-50-60.wav")
                .apply { writeBytes(ByteArray(32) { 3 }) }
            val unrelatedSubdir = File(voiceDir, "archive").apply { mkdirs() }
            val nestedInUnrelatedSubdir = File(unrelatedSubdir, "answer-70-80.wav")
                .apply { writeBytes(ByteArray(32) { 4 }) }
            val outsideVoiceDir = File(cache, "answer-90-100.wav").apply { writeBytes(ByteArray(32) { 5 }) }
            val otherPrivateDir = File(cache, "other_private_cache").apply { mkdirs() }
            val otherPrivateAnswer = File(otherPrivateDir, "answer-110-120.wav")
                .apply { writeBytes(ByteArray(32) { 6 }) }

            assertEquals(1, MockInterviewVoiceAudioFiles.cleanupStale(cache))
            assertFalse(stale.exists())
            unrelated.forEach { assertTrue("unrelated file must remain: ${it.name}", it.isFile) }
            assertTrue(matchingDirectory.isDirectory)
            assertTrue(nestedInMatchingDirectory.isFile)
            assertTrue(nestedInUnrelatedSubdir.isFile)
            assertTrue(outsideVoiceDir.isFile)
            assertTrue(otherPrivateAnswer.isFile)

            val absentCache = File(cache, "absent")
            assertEquals("cleanup must not create or scan a missing cache directory", 0,
                MockInterviewVoiceAudioFiles.cleanupStale(absentCache))
            assertFalse(File(absentCache, MockInterviewVoiceAudioFiles.DIRECTORY_NAME).exists())
        } finally {
            cache.deleteRecursively()
        }
    }
}
