package com.interviewassistant.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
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
        assertEquals("0.0.7", pkg.versionName)
        assertEquals(36L, pkg.longVersionCode)

        // Verify both English and Simplified Chinese strings for ASR-01..09 resolve non-blank
        val keys = listOf(
            R.string.tech_vocab_nav_summary_pending,
            R.string.asr_view_raw_transcript,
            R.string.asr_followup_context_badge,
            R.string.voiceprint_card_title,
            R.string.voiceprint_privacy_banner,
            R.string.voiceprint_skipped_self_title,
            R.string.voiceprint_skipped_self_confirm,
            R.string.voiceprint_skipped_self_dismiss,
            R.string.asr_bilingual_card_title,
            R.string.asr_bilingual_translation_inline,
            R.string.asr_model_mgr_title,
            R.string.asr_model_variant_int8_title,
            R.string.asr_model_variant_fp32_title,
            R.string.asr_model_action_import_fp32,
        )
        listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE).forEach { locale ->
            val cfg = Configuration(context.resources.configuration).apply { setLocale(locale) }
            val localized = context.createConfigurationContext(cfg)
            keys.forEach { resId ->
                val text = localized.getString(resId)
                assertTrue("Blank string for resId=$resId locale=$locale", text.isNotBlank())
            }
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
