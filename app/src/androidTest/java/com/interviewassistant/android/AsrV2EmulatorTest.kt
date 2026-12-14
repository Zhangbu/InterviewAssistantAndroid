package com.interviewassistant.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * On-emulator end-to-end verification suite for Voice Engine 2.0 (ASR-01..ASR-09),
 * version metadata (0.0.7 / code 36), bilingual resources, and Activity launch.
 * Never calls paid APIs or external networks.
 */
@RunWith(AndroidJUnit4::class)
class AsrV2EmulatorTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun appVersionAndBilingualUiResourcesAreValidOnDevice() {
        val pkg = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        assertEquals("0.0.8", pkg.versionName)
        assertEquals(37L, pkg.longVersionCode)

        // Verify both English and Simplified Chinese strings for ASR-01..09 resolve non-blank
        val keys = listOf(
            R.string.tech_vocab_nav_summary_pending,
            R.string.asr_view_raw_transcript,
            R.string.asr_followup_context_badge,
            R.string.voiceprint_card_title,
            R.string.voiceprint_privacy_banner,
            R.string.voiceprint_status_pending_delete,
            R.string.voiceprint_restart_confirm_hint,
            R.string.voiceprint_action_confirm_stored,
            R.string.voiceprint_action_retry_clear,
            R.string.voiceprint_notice_session_confirmed,
            R.string.voiceprint_notice_clear_failed,
            R.string.voiceprint_notice_clear_and_state_failed,
            R.string.voiceprint_notice_cleared,
            R.string.voiceprint_skipped_self_title,
            R.string.voiceprint_skipped_self_privacy_hint,
            R.string.voiceprint_skipped_self_confirm,
            R.string.voiceprint_skipped_self_dismiss,
            R.string.voiceprint_skipped_self_dismiss_all,
            R.string.asr_bilingual_card_title,
            R.string.asr_bilingual_translation_inline,
            R.string.asr_model_mgr_title,
            R.string.asr_model_variant_int8_title,
            R.string.asr_model_variant_fp32_title,
            R.string.asr_model_action_import_fp32,
            R.string.asr_calibration_entry_button,
            R.string.asr_calibration_title,
            R.string.asr_calibration_privacy_title,
            R.string.asr_calibration_privacy_body,
            R.string.asr_calibration_action_start,
            R.string.asr_calibration_action_confirm_item,
            R.string.asr_calibration_action_ignore_item,
            R.string.asr_calibration_error_no_model,
            R.string.asr_calibration_error_no_permission,
            R.string.asr_calibration_error_capture_conflict,
            R.string.asr_calibration_error_empty_audio,
        )
        listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE).forEach { locale ->
            val cfg = Configuration(context.resources.configuration).apply { setLocale(locale) }
            val localized = context.createConfigurationContext(cfg)
            keys.forEach { resId ->
                val text = localized.getString(resId)
                assertTrue("Blank string for resId=$resId locale=$locale", text.isNotBlank())
            }
            // Verify formatted strings with positional arguments also resolve cleanly in both locales
            assertTrue(localized.getString(R.string.voiceprint_status_awaiting_confirmation, 2.4f).contains("2.4"))
            assertTrue(localized.getString(R.string.asr_calibration_review_summary, 2, 4, 2).contains("4"))
            assertTrue(localized.getString(R.string.asr_calibration_recording_status, 3).contains("3"))
            assertTrue(localized.getString(R.string.voiceprint_skipped_self_list_title, 4).contains("4"))
            assertTrue(localized.getString(R.string.voiceprint_skipped_self_expand_list, 4).contains("4"))
            assertTrue(localized.getString(R.string.voiceprint_skipped_self_collapse_list, 4).contains("4"))
            assertTrue(localized.getString(R.string.voiceprint_skipped_self_overflow_warning, 32, 32, 2).contains("32"))
        }
    }

    @Test
    fun mainActivityLaunchesCleanlyWithApplicationSingletons() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val app = activity.application as InterviewApplication
                assertTrue(app.technicalVocabularyController.state.value.entries.size >= 150)
                assertNotNull(app.voiceprintController)
                assertNotNull(app.interviewSession)
            }
        }
    }

    @Test
    fun asr01To03HotwordsDynamicExtractionAndContextCorrectionOnDevice() {
        val seed = TechnicalVocabularySeedLoader.loadFromAssets(context)
        val scratchDir = File(context.cacheDir, "test-vocab-${System.nanoTime()}").apply { mkdirs() }
        try {
            val controller = TechnicalVocabularyController(seed, TechnicalVocabularyStore(scratchDir))
            val material = "项目使用 GraphRAG、ClickHouse 与 MySQL InnoDB B+树 索引，负责 Kotlin 协程调度。"
            controller.syncDynamicCandidatesFromMaterials(material)
            val pending = controller.state.value.pendingCandidates.map { it.term }.toSet()
            assertTrue("GraphRAG" in pending)
            assertTrue("ClickHouse" in pending)
            assertTrue("B+树" in pending)

            // Confirm GraphRAG -> participates in post-ASR correction while preserving raw transcript
            val graphRagId = controller.state.value.pendingCandidates.first { it.term == "GraphRAG" }.id
            assertTrue(controller.confirmCandidate(graphRagId).isSuccess)

            val raw = "高并发下瑞迪斯缓存和 graph rag 检索链路以及 Kotlin 携程调度怎么优化？"
            val result = AsrContextCorrector.correct(
                rawText = raw,
                contextHints = material,
                recentConversationContext = "刚才讲了 Kotlin 协程",
                vocabularyEntries = controller.state.value.entries,
            )
            assertEquals(raw, result.rawText)
            assertEquals("高并发下Redis缓存和 GraphRAG 检索链路以及 Kotlin 协程调度怎么优化？", result.correctedText)
            assertTrue(result.spans.size >= 3)
        } finally {
            scratchDir.deleteRecursively()
        }
    }

    @Test
    fun asr04To06FragmentMergingSemanticDetectionAndFollowUpInheritanceOnDevice() {
        var now = 1_000L
        val queue = QuestionQueue { now }
        assertEquals(SpeechDecision.BUFFERED_FRAGMENT, queue.collect(listOf("如果遇到高并发场景，"), 1).single().decision)
        now += 1_000L
        assertEquals(
            SpeechDecision.JOINED_FRAGMENT_QUESTION,
            queue.collect(listOf("如果遇到高并发场景，", "怎么保证缓存和数据库一致性"), 2).single().decision,
        )
        val mergedQuestion = queue.next()!!
        assertEquals("如果遇到高并发场景，怎么保证缓存和数据库一致性", mergedQuestion)

        // Follow-up context inheritance
        now += 3_000L
        val follow = queue.collectCorrected(
            finals = listOf(mergedQuestion, "具体怎么实现"),
            count = 3,
            contextHints = "Redis MySQL",
            hasConversationContext = true,
            topicContextKey = "turn:1",
        )
        assertEquals(SpeechDecision.QUESTION, follow.single().decision)
        assertEquals("具体怎么实现", queue.next())

        val lastTurn = InterviewTurn(mergedQuestion, "采用延迟双删与 Binlog 异步更新缓存。")
        val query = FollowUpContextResolver.buildRetrievalQuery("具体怎么实现", lastTurn)
        assertTrue(query.contains("缓存和数据库一致性"))
        val note = FollowUpContextResolver.buildPromptFollowUpNote("为什么", lastTurn)
        assertTrue(note.contains("缓存和数据库一致性"))
    }

    @Test
    fun asr07LocalVoiceprintEnrollVerifyClearAndNeverDropUncertainOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-voiceprint-${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = VoiceprintStore(dir)
            var skipSelf = false
            val controller = VoiceprintController(store, { skipSelf }, { skipSelf = it })

            val selfAudio = synthesizeVoice(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))
            val selfProbe = synthesizeVoice(1.1, 122.0, doubleArrayOf(535.0, 1470.0, 2530.0))
            val otherProbe = synthesizeVoice(1.1, 240.0, doubleArrayOf(820.0, 2250.0, 3400.0))

            assertTrue(controller.enrollFromSamples(selfAudio).isSuccess)
            // Default skipSelfSpeech is OFF until explicitly enabled
            assertFalse(controller.shouldSkipSelfSpeech())
            controller.setSkipSelfSpeech(true)
            assertTrue(controller.shouldSkipSelfSpeech())
            assertEquals(listOf(VoiceprintStore.PROFILE_FILE), dir.listFiles()?.map { it.name })
            assertEquals(SpeakerIdentity.SELF, controller.classifySegment(shortsToBytes(selfProbe)).identity)
            assertEquals(SpeakerIdentity.OTHER, controller.classifySegment(shortsToBytes(otherProbe)).identity)
            assertEquals(SpeakerIdentity.UNCERTAIN, controller.classifySegment(ByteArray(16_000)).identity)

            // Queue respects skipSelfSpeech (not auto-sent), never drops UNCERTAIN, and provides local manual recovery for SELF
            val queue = QuestionQueue()
            val decisions = queue.collectCorrected(
                finals = listOf("为什么选择 Redis？", "MySQL 索引怎么优化？"),
                count = 2,
                contextHints = "Redis MySQL",
                speakers = listOf(SpeakerIdentity.SELF, SpeakerIdentity.UNCERTAIN),
                skipSelfSpeaker = controller.shouldSkipSelfSpeech(),
            )
            assertEquals(SpeechDecision.SELF_SPEAKER_SKIPPED, decisions[0].decision)
            assertEquals(SpeechDecision.QUESTION, decisions[1].decision)
            assertEquals("MySQL 索引怎么优化？", queue.next())
            assertNull(queue.next())

            val skipped = queue.latestSkippedSelfCandidate()
            assertNotNull(skipped)
            assertEquals("为什么选择 Redis？", skipped!!.correctedText)
            assertNotNull(queue.confirmSkippedSelfCandidate(skipped.finalIndex))
            assertEquals("为什么选择 Redis？", queue.next())

            // Verify clear-vs-enroll race cannot write stale profile back to memory or disk
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val resultRef = AtomicReference<Result<VoiceprintProfile>>()
            val worker = Thread {
                resultRef.set(
                    controller.enrollFromSamples(selfAudio) {
                        entered.countDown()
                        assertTrue(proceed.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            worker.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller.clearVoiceprint()
            proceed.countDown()
            worker.join(5_000)

            assertTrue(resultRef.get().isFailure)
            assertFalse(controller.isEnrolled())
            assertNull(store.load())
            assertFalse(File(dir, VoiceprintStore.PROFILE_FILE).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun asr08BilingualSingleRequestPromptAndStreamingParserOnDevice() {
        val englishQ = "How would you design a distributed rate limiter?"
        assertTrue(BilingualTranslation.isEnglishQuestion(englishQ))
        val prompt = interviewPrompt("Resume", "JD", "en-US", emptyList(), includeChineseTranslation = true)
        assertTrue(prompt.contains(BilingualTranslation.HEADER_TAG))

        val simulatedResponse = "[中文释义] 你会如何设计一个分布式限流器？\n\nI would use a Redis token bucket.\n- Use Lua script.\n- Fallback locally.\n- Monitor p95."
        val parsed = BilingualTranslation.parseStreamingResponse(simulatedResponse, expectTranslationHeader = true, isFinal = true)
        assertEquals("你会如何设计一个分布式限流器？", parsed.questionTranslation)
        assertTrue(parsed.answerBody.startsWith("I would use a Redis token bucket."))
    }

    @Test
    fun asr09PinnedFp32ManifestAndModelSwitchingWithFallbackRecoveryOnDevice() {
        val manifest = Properties().apply { context.assets.open("sensevoice.properties").use(::load) }
        assertEquals(937617178L, manifest.getProperty("model.onnx.bytes").toLong())
        assertEquals(
            "977016bd9c79f9eb343430b5cc305e07ab64d5212dff41b0dcfa1694bee9a8cb",
            manifest.getProperty("model.onnx.sha256"),
        )

        val root = File(context.noBackupFilesDir, "test-asr-variants-${System.nanoTime()}").apply { mkdirs() }
        try {
            val base = File(root, "current").apply { mkdirs() }
            File(base, "model.int8.onnx").writeBytes("int8".toByteArray())
            File(base, "tokens.txt").writeText("0 <blank>\n")
            val fp32Payload = "synthetic-fp32-weights-for-device-test".toByteArray()
            val sha = MessageDigest.getInstance("SHA-256").digest(fp32Payload).joinToString("") { "%02x".format(it) }
            var selected = LocalAsrModelVariant.SENSEVOICE_INT8.id
            val manager = OfflineAsrVariantManager(
                root = root,
                baseModelDir = { base },
                isBaseInstalled = { true },
                fp32Spec = ModelFile("model.onnx", fp32Payload.size.toLong(), sha),
                availableBytes = { Long.MAX_VALUE },
                readSelectedId = { selected },
                writeSelectedId = { selected = it },
            )

            assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.resolveActiveModel().variant)
            manager.importFp32({ ByteArrayInputStream(fp32Payload) }, {}, {})
            val resolvedFp32 = manager.resolveActiveModel()
            assertEquals(LocalAsrModelVariant.SENSEVOICE_FP32, resolvedFp32.variant)
            assertEquals(File(base, "tokens.txt").absolutePath, resolvedFp32.tokensFile.absolutePath)

            // Corrupt FP32 -> automatic recovery to INT8
            resolvedFp32.modelFile.writeBytes("corrupt".toByteArray())
            val recovered = manager.resolveActiveModel()
            assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, recovered.variant)
            assertTrue(recovered.recoveredFromFallback)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun skippedSelfRecoveryCardUiInteractionRetainsFourItemsExpandsRecoversAndDismisses() {
        val queue = QuestionQueue(maxSkippedSelfCandidates = 4)
        val selfQuestions = listOf(
            "Redis 缓存穿透怎么解决？",
            "MySQL 事务隔离级别有哪些？",
            "Kafka 如何保证消息不丢失？",
            "JVM 垃圾回收器有哪些？",
            "HTTPS 握手流程是怎么样的？",
        )
        queue.collectCorrected(
            finals = selfQuestions,
            count = selfQuestions.size.toLong(),
            contextHints = "Redis MySQL Kafka JVM HTTPS",
            speakers = List(selfQuestions.size) { SpeakerIdentity.SELF },
            skipSelfSpeaker = true,
        )
        // Full capacity must NOT silently evict the 1st item; zero auto-send
        assertEquals(0, queue.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), queue.skippedSelfCandidates().map { it.finalIndex })
        assertEquals(1, queue.skippedSelfOverflowCount())

        val candidatesState = mutableStateOf(queue.skippedSelfCandidates())
        val overflowState = mutableIntStateOf(queue.skippedSelfOverflowCount())

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var listTitle4: String
            lateinit var listTitle3: String
            lateinit var listTitle2: String
            lateinit var expandLabel: String
            lateinit var collapseLabel: String
            lateinit var dismissLabel: String
            lateinit var confirmLabel: String
            lateinit var dismissAllLabel: String

            scenario.onActivity { activity ->
                listTitle4 = activity.getString(R.string.voiceprint_skipped_self_list_title, 4)
                listTitle3 = activity.getString(R.string.voiceprint_skipped_self_list_title, 3)
                listTitle2 = activity.getString(R.string.voiceprint_skipped_self_list_title, 2)
                expandLabel = activity.getString(R.string.voiceprint_skipped_self_expand_list, 4)
                collapseLabel = activity.getString(R.string.voiceprint_skipped_self_collapse_list, 4)
                dismissLabel = activity.getString(R.string.voiceprint_skipped_self_dismiss)
                confirmLabel = activity.getString(R.string.voiceprint_skipped_self_confirm)
                dismissAllLabel = activity.getString(R.string.voiceprint_skipped_self_dismiss_all)
                activity.setContent {
                    SchemeBTheme {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(16.dp),
                            ) {
                                if (candidatesState.value.isNotEmpty()) {
                                    SkippedSelfRecoveryCard(
                                        candidates = candidatesState.value,
                                        overflowCount = overflowState.intValue,
                                        onConfirmItem = { idx ->
                                            queue.confirmSkippedSelfCandidate(idx)
                                            candidatesState.value = queue.skippedSelfCandidates()
                                            overflowState.intValue = queue.skippedSelfOverflowCount()
                                        },
                                        onDismissItem = { idx ->
                                            queue.dismissSkippedSelfCandidate(idx)
                                            candidatesState.value = queue.skippedSelfCandidates()
                                            overflowState.intValue = queue.skippedSelfOverflowCount()
                                        },
                                        onDismissAll = {
                                            queue.dismissAllSkippedSelfCandidates()
                                            candidatesState.value = queue.skippedSelfCandidates()
                                            overflowState.intValue = queue.skippedSelfOverflowCount()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Expand list of 4 items and verify oldest item #1 is visible
            assertNotNull("Expected 4-item header", waitForNodeByExactText(listTitle4))
            assertTrue("Expected expand button: $expandLabel", clickNodeByExactText(expandLabel))
            assertNotNull("Expected collapse button after expand", waitForNodeByExactText(collapseLabel))
            assertNotNull("Expected 1st item still retained", waitForNodeByExactText("Redis 缓存穿透怎么解决？"))

            // Dismiss top item (#4) via real UI button click -> UI recomposes to 3 items, zero auto-send
            assertTrue("Expected dismiss button", clickNodeByExactText(dismissLabel))
            assertNotNull("Expected 3-item header after dismiss", waitForNodeByExactText(listTitle3))
            assertEquals(3, queue.skippedSelfCandidates().size)
            assertEquals(0, queue.size)

            // Confirm next top item (#3) via real UI button click -> UI recomposes to 2 items, 1 item enqueued
            assertTrue("Expected confirm button", clickNodeByExactText(confirmLabel))
            assertNotNull("Expected 2-item header after confirm", waitForNodeByExactText(listTitle2))
            assertEquals(2, queue.skippedSelfCandidates().size)
            assertEquals(1, queue.size)
            assertEquals("Kafka 如何保证消息不丢失？", queue.next())
            assertNull(queue.next())

            // Dismiss all remaining items via real UI button click -> list cleared, zero auto-send
            assertTrue("Expected dismiss-all button", clickNodeByExactText(dismissAllLabel))
            waitUntil { queue.skippedSelfCandidates().isEmpty() && queue.skippedSelfOverflowCount() == 0 }
            assertEquals(0, queue.size)
        }
    }

    @Test
    fun voiceprintSettingsCardUiInteractionShowsDeleteFailureBlocksRestartAndRetries() {
        val dir = File(context.noBackupFilesDir, "test-vp-ui-${System.nanoTime()}").apply { mkdirs() }
        val allowDelete = AtomicBoolean(false)
        val allowPrefCommit = AtomicBoolean(false)
        var skipSelf = true
        var pendingDelete = false
        try {
            val store = VoiceprintStore(dir, deleteFile = { file ->
                if (allowDelete.get()) file.delete() else false
            })
            fun newController() = VoiceprintController(
                store = store,
                readSkipSelfPref = { skipSelf },
                writeSkipSelfPref = { skipSelf = it },
                readPendingDeletePref = { pendingDelete },
                writePendingDeletePref = { value ->
                    if (allowPrefCommit.get()) {
                        pendingDelete = value
                        true
                    } else {
                        false
                    }
                },
            )
            val controller = newController()
            val selfAudio = synthesizeVoice(2.4, 120.0, doubleArrayOf(520.0, 1450.0, 2550.0))
            val selfProbe = synthesizeVoice(1.1, 122.0, doubleArrayOf(535.0, 1470.0, 2530.0))
            assertTrue(controller.enrollFromSamples(selfAudio).isSuccess)
            assertTrue(controller.isEnrolled())
            assertTrue(store.hasProfileFile())

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var clearLabel: String
                lateinit var retryClearLabel: String
                lateinit var dualFailNotice: String
                lateinit var clearedNotice: String
                lateinit var pendingDeleteStatus: String
                lateinit var confirmStoredLabel: String
                lateinit var sessionConfirmedNotice: String
                lateinit var restartHint: String
                val activeControllerState = mutableStateOf(controller)

                scenario.onActivity { activity ->
                    clearLabel = activity.getString(R.string.voiceprint_action_clear)
                    retryClearLabel = activity.getString(R.string.voiceprint_action_retry_clear)
                    dualFailNotice = activity.getString(R.string.voiceprint_notice_clear_and_state_failed)
                    clearedNotice = activity.getString(R.string.voiceprint_notice_cleared)
                    pendingDeleteStatus = activity.getString(R.string.voiceprint_status_pending_delete)
                    confirmStoredLabel = activity.getString(R.string.voiceprint_action_confirm_stored)
                    sessionConfirmedNotice = activity.getString(R.string.voiceprint_notice_session_confirmed)
                    restartHint = activity.getString(R.string.voiceprint_restart_confirm_hint)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(rememberScrollState())
                                        .padding(16.dp),
                                ) {
                                    VoiceprintSettingsCard(
                                        controller = activeControllerState.value,
                                        meetingCaptureActive = { false },
                                    )
                                }
                            }
                        }
                    }
                }

                // 1. DUAL FAILURE: tap Clear while BOTH pref commit AND disk delete fail
                assertTrue("Expected clear voiceprint button", clickNodeByExactText(clearLabel))
                waitUntil {
                    !controller.isEnrolled() &&
                        controller.isPendingDelete() &&
                        controller.state.value.clearFailed &&
                        controller.state.value.clearStatePersistFailed
                }
                assertFalse(pendingDelete)
                assertTrue(store.hasProfileFile())
                assertFalse(controller.shouldSkipSelfSpeech())
                assertEquals(SpeakerIdentity.UNCERTAIN, controller.classifySegment(shortsToBytes(selfProbe)).identity)
                assertNotNull("Expected pending-delete status pill", waitForNodeByExactText(pendingDeleteStatus))
                assertNotNull("Expected dual-failure notice", waitForNodeByExactText(dualFailNotice))
                assertNotNull("Expected retry-delete button", waitForNodeByExactText(retryClearLabel))

                // 2. RESTART AFTER DUAL FAILURE: stale file stays DISABLED (never auto-activated)
                val restartedAfterDualFailure = newController()
                assertFalse(restartedAfterDualFailure.isEnrolled())
                assertTrue(restartedAfterDualFailure.isAwaitingRestartConfirmation())
                assertEquals(SpeakerIdentity.UNCERTAIN, restartedAfterDualFailure.classifySegment(shortsToBytes(selfProbe)).identity)
                scenario.onActivity { activeControllerState.value = restartedAfterDualFailure }
                assertNotNull("Expected fail-closed restart hint", waitForNodeByExactText(restartHint))
                assertNotNull("Expected explicit confirm button", waitForNodeByExactText(confirmStoredLabel))

                // 3. Normal explicit confirmation enables stored profile for this session only
                assertTrue("Expected confirm stored button click", clickNodeByExactText(confirmStoredLabel))
                waitUntil { restartedAfterDualFailure.isEnrolled() && !restartedAfterDualFailure.isAwaitingRestartConfirmation() }
                assertEquals(SpeakerIdentity.SELF, restartedAfterDualFailure.classifySegment(shortsToBytes(selfProbe)).identity)
                assertNotNull("Expected session-confirmed notice", waitForNodeByExactText(sessionConfirmedNotice))

                // 4. Trigger delete failure then verify real UI Retry button deletes cleanly once storage recovers
                allowPrefCommit.set(true)
                assertTrue("Expected clear voiceprint button after confirm", clickNodeByExactText(clearLabel))
                waitUntil { !restartedAfterDualFailure.isEnrolled() && restartedAfterDualFailure.isPendingDelete() && restartedAfterDualFailure.state.value.clearFailed }
                assertNotNull("Expected retry-delete button before recovery", waitForNodeByExactText(retryClearLabel))
                allowDelete.set(true)
                assertTrue("Expected retry-delete button click", clickNodeByExactText(retryClearLabel))
                waitUntil { !restartedAfterDualFailure.isPendingDelete() && !restartedAfterDualFailure.state.value.clearFailed && !store.hasProfileFile() }
                assertFalse(pendingDelete)
                assertNotNull("Expected cleared notice", waitForNodeByExactText(clearedNotice))
            }
        } finally {
            allowDelete.set(true)
            allowPrefCommit.set(true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun asr10CalibrationScreenUiInteractionConfirmsPersistsAndAppliesInLivePipeline() {
        val dir = File(context.cacheDir, "test-cal-ui-${System.nanoTime()}").apply { mkdirs() }
        val captureConflict = AtomicBoolean(false)
        val syntheticVoiced = synthesizeVoice(1.0, 130.0, doubleArrayOf(520.0, 1450.0, 2550.0))
        try {
            val seed = TechnicalVocabularySeedLoader.loadFromAssets(context)
            val vocabController = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
            val calibrationController = AsrCalibrationController(
                vocabularyController = vocabController,
                isModelReady = { true },
                openDecoder = {
                    object : OfflineSpeechDecoder {
                        override fun decode(pcm: ByteArray): String =
                            "请问 circlecle 数据库和 post circle 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
                        override fun close() = Unit
                    }
                },
                hasMicPermission = { true },
                isCaptureConflictActive = { captureConflict.get() },
                startAudioCapture = { session ->
                    val stopLatch = CountDownLatch(1)
                    val handle = object : CalibrationAudioHandle {
                        override fun stop() = stopLatch.countDown()
                        override fun release() = Unit
                    }
                    if (!session.tryAttach(handle)) {
                        handle.release()
                        return@AsrCalibrationController Result.success(0)
                    }
                    try {
                        session.onChunk(syntheticVoiced, syntheticVoiced.size)
                        session.onLevel(0.4f, 1)
                        stopLatch.await(5, TimeUnit.SECONDS)
                        Result.success(syntheticVoiced.size)
                    } finally {
                        handle.stop()
                        handle.release()
                        session.detach(handle)
                    }
                },
            )
            val beforeFinals = TranscriptStore.state.value.finalizedCount

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var entryButton: String
                lateinit var privacyTitle: String
                lateinit var confirmItemLabel: String
                lateinit var ignoreItemLabel: String
                lateinit var confirmedCountOne: String
                lateinit var rereadButton: String
                lateinit var finishButton: String
                lateinit var conflictError: String

                scenario.onActivity { activity ->
                    entryButton = activity.getString(R.string.asr_calibration_entry_button)
                    privacyTitle = activity.getString(R.string.asr_calibration_privacy_title)
                    confirmItemLabel = activity.getString(R.string.asr_calibration_action_confirm_item)
                    ignoreItemLabel = activity.getString(R.string.asr_calibration_action_ignore_item)
                    confirmedCountOne = activity.getString(R.string.asr_calibration_confirmed_count, 1)
                    rereadButton = activity.getString(R.string.asr_calibration_action_reread)
                    finishButton = activity.getString(R.string.asr_calibration_action_finish)
                    conflictError = activity.getString(R.string.asr_calibration_error_capture_conflict)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                TechnicalVocabularyScreen(
                                    controller = vocabController,
                                    onBack = {},
                                    calibrationControllerOverride = calibrationController,
                                )
                            }
                        }
                    }
                }

                // 1. Open personal read-aloud calibration from Technical Vocabulary entry button
                assertTrue("Expected calibration entry button", clickNodeByExactText(entryButton))
                assertNotNull("Expected non-training privacy banner", waitForNodeByExactText(privacyTitle))

                // 2. Feed synthetic voiced PCM through the real calibration pipeline (no real audio/network)
                calibrationController.runCalibrationOnSamples(syntheticVoiced)
                assertNotNull("Expected circlecle -> Oracle mapping", waitForNodeByExactText("circlecle → Oracle"))
                assertNotNull("Expected post circle -> PostgreSQL mapping", waitForNodeByExactText("post circle → PostgreSQL"))

                // 3. Confirm 1st mapping via real UI click, then ignore 2nd mapping via real UI click
                assertTrue("Expected confirm mapping button", clickNodeByExactText(confirmItemLabel))
                assertNotNull("Expected confirmed count badge", waitForNodeByExactText(confirmedCountOne))
                assertTrue("Expected ignore mapping button", clickNodeByExactText(ignoreItemLabel))
                waitUntil {
                    calibrationController.state.value.candidates.count { it.status == CalibrationCandidateStatus.IGNORED } == 1
                }

                // 4. Real one-tap Read again button immediately starts a fresh recording, then Finish analyzes cleanly
                assertTrue("Expected one-tap Read again button", clickNodeByExactText(rereadButton))
                assertNotNull("Expected Finish button immediately after one-tap Read again", waitForNodeByExactText(finishButton))
                assertEquals(AsrCalibrationPhase.RECORDING, calibrationController.state.value.phase)
                assertTrue("Expected Finish & analyze button click", clickNodeByExactText(finishButton))
                assertNotNull("Expected review mapping after 2nd take", waitForNodeByExactText("circlecle → Oracle"))

                // 5. One-tap Read again preserves conflict check when meeting capture is active
                captureConflict.set(true)
                assertTrue("Expected Read again button under conflict", clickNodeByExactText(rereadButton))
                assertNotNull("Expected capture conflict error message", waitForNodeByExactText(conflictError))
                assertEquals(AsrCalibrationErrorKind.CAPTURE_CONFLICT, calibrationController.state.value.errorKind)
                captureConflict.set(false)

                // 6. Verify TranscriptStore untouched (no Q&A triggered) and confirmed mapping persists & works
                assertEquals(beforeFinals, TranscriptStore.state.value.finalizedCount)
                val reloaded = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
                val corrected = AsrContextCorrector.correct(
                    rawText = "circlecle数据库跟post circle数据库的区别。",
                    contextHints = "",
                    vocabularyEntries = reloaded.state.value.entries,
                )
                assertEquals("Oracle数据库跟PostgreSQL数据库的区别。", corrected.correctedText)
                assertEquals("circlecle数据库跟post circle数据库的区别。", corrected.rawText)
            }
        } finally {
            calibrationControllerCleanupSafe(dir)
        }
    }

    private fun calibrationControllerCleanupSafe(dir: File) {
        dir.deleteRecursively()
    }

    private fun waitForNodeByExactText(text: String, timeoutMs: Long = 5_000L): AccessibilityNodeInfo? {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val root = uiAutomation.rootInActiveWindow
            if (root != null) {
                val match = findNodeByExactText(root, text)
                if (match != null) return match
            }
            SystemClock.sleep(100)
        }
        return null
    }

    private fun clickNodeByExactText(text: String, timeoutMs: Long = 5_000L): Boolean {
        val node = waitForNodeByExactText(text, timeoutMs) ?: return false
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findNodeByExactText(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val nodeText = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if (nodeText == target || desc == target) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByExactText(child, target)
            if (found != null) return found
        }
        return null
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(80)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private fun synthesizeVoice(durationSeconds: Double, f0Hz: Double, formantsHz: DoubleArray): ShortArray {
        val sr = SpeakerVoiceprintEngine.SAMPLE_RATE
        val n = (sr * durationSeconds).toInt()
        return ShortArray(n) { i ->
            val t = i.toDouble() / sr
            val instF0 = f0Hz * (1.0 + 0.03 * sin(2.0 * PI * 1.4 * t))
            var sum = 0.0
            for (h in 1..14) {
                val freq = instF0 * h
                if (freq >= sr / 2.0 - 200.0) break
                var boost = 0.25
                for (f in formantsHz) {
                    val d = (freq - f) / 260.0
                    boost += exp(-d * d)
                }
                sum += (1.0 / (h * 0.7)) * boost * sin(2.0 * PI * freq * t)
            }
            (sum * 3000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun shortsToBytes(samples: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        return buf.array()
    }
}
