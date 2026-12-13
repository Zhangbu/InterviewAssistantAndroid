package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

class AsrReadAloudCalibrationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun loadSeed(): TechnicalVocabularySeedDocument {
        val file = listOf(
            File("src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
            File("app/src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
        ).firstOrNull { it.isFile }
            ?: error("Could not locate bundled ${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}")
        return TechnicalVocabularySeedLoader.parseSeedJson(file.readText(StandardCharsets.UTF_8))
    }

    private fun voicedPcmSamples(durationSec: Double = 1.0): ShortArray {
        val count = (AsrCalibrationController.SAMPLE_RATE * durationSec).toInt()
        return ShortArray(count) { i ->
            (sin(2.0 * PI * 220.0 * i / AsrCalibrationController.SAMPLE_RATE) * 10_000.0).toInt().toShort()
        }
    }

    // --- ASR-01 / ASR-03 Context-Bounded Positive & Negative Tests ---

    @Test
    fun contextBoundedDatabaseVariantsPreserveLowConfidenceAndCorrectWhenGrounded() {
        val seedEntries = loadSeed().entries
        val rawDbCompare = "circlecle数据库跟post circle数据库的区别。"
        val rawPgPartition = "你们有在PGCl上使用分区的功能吗？"

        // Without Oracle / PostgreSQL domain hints:
        // - post circle next to 数据库 is high-confidence PostgreSQL
        // - circlecle & PGCl stay UNTOUCHED (low confidence, never globally forced!)
        val lowConfCompare = AsrContextCorrector.correct(
            rawText = rawDbCompare,
            contextHints = "",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawDbCompare, lowConfCompare.rawText)
        assertEquals("circlecle数据库跟PostgreSQL数据库的区别。", lowConfCompare.correctedText)

        val lowConfPartition = AsrContextCorrector.correct(
            rawText = rawPgPartition,
            contextHints = "",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawPgPartition, lowConfPartition.rawText)
        assertEquals(rawPgPartition, lowConfPartition.correctedText)
        assertFalse(lowConfPartition.hasChanges)

        // With domain hints grounded in resume/JD/recent context: both rewrite accurately while preserving rawText
        val groundedCompare = AsrContextCorrector.correct(
            rawText = rawDbCompare,
            contextHints = "熟悉 Oracle 和 PostgreSQL 数据库调优",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawDbCompare, groundedCompare.rawText)
        assertEquals("Oracle数据库跟PostgreSQL数据库的区别。", groundedCompare.correctedText)
        assertEquals(2, groundedCompare.spans.size)

        val groundedPartition = AsrContextCorrector.correct(
            rawText = rawPgPartition,
            contextHints = "负责 PostgreSQL 千万级数据分区表设计",
            vocabularyEntries = seedEntries,
        )
        assertEquals(rawPgPartition, groundedPartition.rawText)
        assertEquals("你们有在PostgreSQL上使用分区的功能吗？", groundedPartition.correctedText)
    }

    @Test
    fun guardsNamesOrdinaryEnglishAcronymsAndCodeFromFalseRewrites() {
        val seedEntries = loadSeed().entries
        val hints = "Oracle PostgreSQL MySQL Redis SQL Spring Boot"
        val protectedCases = listOf(
            "Draw a post circle on the whiteboard for the database diagram.",
            "I really enjoyed the movie sequel about Oracle Park.",
            "She shared the photo with my circle of friends.",
            "This film is rated PG-13 and sponsored by P&G.",
            "Mr. Circle met Alice at the hotel.",
            "Call `PGCl.init()` and inspect `db.pgcl` or `/api/pgcl/v1` and `post_circle` and `circlecle_v2`.",
            "Check my-post-circle component and obj.post_circle() method.",
            "my circlecle database query", // Must NOT rewrite circlecle inside "my circlecle" into "my Oracle"
        )
        for (input in protectedCases) {
            val result = AsrContextCorrector.correct(
                rawText = input,
                contextHints = if (input.startsWith("my circlecle")) "Oracle" else hints,
                vocabularyEntries = seedEntries,
            )
            assertEquals("False rewrite on protected input: $input", input, result.correctedText)
        }
    }

    // --- ASR-10 Alignment & Reliable-Difference Extraction Tests ---

    @Test
    fun alignerExtractsOnlyReliableAnchoredDifferencesAndRejectsNoise() {
        val recognized = "<|zh|><|NEUTRAL|>请问 circlecle 数据库和 post circle 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
        val result = CalibrationAligner.extractCandidates(AsrCalibrationPresets.databaseSql, recognized)
        assertEquals(2, result.matchedTargetsCount) // MySQL and SQL matched cleanly
        assertEquals(4, result.totalTargetsCount)
        assertEquals(2, result.candidates.size)
        assertEquals("Oracle", result.candidates[0].targetTerm)
        assertEquals("circlecle", result.candidates[0].observedText)
        assertEquals("PostgreSQL", result.candidates[1].targetTerm)
        assertEquals("post circle", result.candidates[1].observedText)

        // Perfect recognition yields 0 candidates
        val exact = CalibrationAligner.extractCandidates(
            AsrCalibrationPresets.databaseSql,
            AsrCalibrationPresets.databaseSql.referenceText,
        )
        assertEquals(4, exact.matchedTargetsCount)
        assertTrue(exact.candidates.isEmpty())

        // Noisy / generic single-word stopwords ("post", "circle", single char "a", anchor keywords) are rejected
        val noisy = CalibrationAligner.extractCandidates(
            AsrCalibrationPresets.databaseSql,
            "请问 circle 数据库和 post 数据库以及 a 索引与 数据库 分区有什么区别。",
        )
        assertTrue("Expected noisy generic spans to be rejected, got ${noisy.candidates}", noisy.candidates.isEmpty())
    }

    // --- ASR-10 Error Handling, Isolation, Resource Release, Persistence & Real Q&A Pipeline ---

    @Test
    fun calibrationHandlesErrorsResourceReleaseAndNeverTriggersQaOrVoiceprint() {
        val dir = tempFolder.newFolder("vocab-cal-errors")
        val vocab = TechnicalVocabularyController(loadSeed(), TechnicalVocabularyStore(dir))
        val vpDir = tempFolder.newFolder("vp-isolated")
        val voiceprint = VoiceprintController(VoiceprintStore(vpDir), { false }, {})

        TranscriptStore.clear()
        val initialTranscriptCount = TranscriptStore.state.value.finalizedCount

        // 1. No local model
        val noModel = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { false },
            openDecoder = { error("should not open") },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        assertFalse(noModel.startReading())
        assertEquals(AsrCalibrationErrorKind.NO_LOCAL_MODEL, noModel.state.value.errorKind)

        // 2. No microphone permission
        val noPerm = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = { error("should not open") },
            hasMicPermission = { false },
            isCaptureConflictActive = { false },
        )
        assertFalse(noPerm.startReading())
        assertEquals(AsrCalibrationErrorKind.NO_MIC_PERMISSION, noPerm.state.value.errorKind)

        // 3. Concurrent meeting capture / voiceprint conflict
        val conflict = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = { error("should not open") },
            hasMicPermission = { true },
            isCaptureConflictActive = { true },
        )
        assertFalse(conflict.startReading())
        assertEquals(AsrCalibrationErrorKind.CAPTURE_CONFLICT, conflict.state.value.errorKind)

        // 4. Empty / silent audio
        val decoderOpened = AtomicInteger(0)
        val decoderClosed = AtomicBoolean(false)
        val emptyController = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                decoderOpened.incrementAndGet()
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = ""
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        emptyController.runCalibrationOnSamples(ShortArray(16_000))
        assertEquals(AsrCalibrationErrorKind.EMPTY_AUDIO, emptyController.state.value.errorKind)
        assertEquals(0, decoderOpened.get()) // Silence rejected before even opening decoder

        // 5. Decoder exception closes decoder cleanly and reports DECODE_FAILED
        val failingController = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String = error("native decode failure")
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )
        failingController.runCalibrationOnSamples(voicedPcmSamples())
        assertEquals(AsrCalibrationErrorKind.DECODE_FAILED, failingController.state.value.errorKind)
        assertTrue("Decoder must be closed in finally", decoderClosed.get())

        // Retry resets cleanly to IDLE
        failingController.retry()
        assertEquals(AsrCalibrationPhase.IDLE, failingController.state.value.phase)
        assertEquals(AsrCalibrationErrorKind.NONE, failingController.state.value.errorKind)

        // Isolation checks: calibration NEVER mutated TranscriptStore or VoiceprintController
        assertEquals(initialTranscriptCount, TranscriptStore.state.value.finalizedCount)
        assertFalse(voiceprint.isEnrolled())
        assertFalse(File(dir, "calibration.wav").exists())
    }

    @Test
    fun confirmedCalibrationMappingsPersistReloadEditDeleteAndApplyInRealQaPipeline() {
        val dir = tempFolder.newFolder("vocab-cal-persist")
        val seed = loadSeed()
        val vocab = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
        val decoderClosed = AtomicBoolean(false)

        val calibration = AsrCalibrationController(
            vocabularyController = vocab,
            isModelReady = { true },
            openDecoder = {
                object : OfflineSpeechDecoder {
                    override fun decode(pcm: ByteArray): String =
                        "请问 circlecle 数据库和 post circle 数据库以及 MySQL 索引与 SQL 分区有什么区别。"
                    override fun close() { decoderClosed.set(true) }
                }
            },
            hasMicPermission = { true },
            isCaptureConflictActive = { false },
        )

        val alignment = calibration.runCalibrationOnSamples(voicedPcmSamples())
        assertNotNull(alignment)
        assertTrue(decoderClosed.get())
        assertEquals(AsrCalibrationPhase.REVIEW, calibration.state.value.phase)
        assertEquals(2, calibration.state.value.candidates.size)

        // Before confirmation: nothing auto-saved to vocabulary!
        assertFalse(vocab.state.value.entries.any { it.term == "Oracle" })

        // Confirm circlecle -> Oracle; ignore post circle -> PostgreSQL
        val oracleCandidate = calibration.state.value.candidates.first { it.targetTerm == "Oracle" }
        val pgCandidate = calibration.state.value.candidates.first { it.targetTerm == "PostgreSQL" }
        assertTrue(calibration.confirmCandidate(oracleCandidate.id).isSuccess)
        calibration.ignoreCandidate(pgCandidate.id)
        assertEquals(1, calibration.state.value.confirmedCount)

        // Simulate restart: brand-new controller reloads persisted local vocabulary from disk
        val reloadedVocab = TechnicalVocabularyController(seed, TechnicalVocabularyStore(dir))
        val oracleEntry = reloadedVocab.state.value.entries.firstOrNull { it.term == "Oracle" }
        assertNotNull("Confirmed Oracle entry must persist across restart", oracleEntry)
        assertTrue(oracleEntry!!.isDeletable)
        assertTrue(oracleEntry.aliases.any { it.text == "circlecle" && it.matchKind == AliasMatchKind.PHONETIC_OR_FUZZY && it.requiresTechnicalContext })

        // Ignored candidate was NOT added as a PostgreSQL alias
        val pgEntry = reloadedVocab.state.value.entries.first { it.term == "PostgreSQL" }
        assertFalse(pgEntry.aliases.any { it.text == "post circle" })

        // Confirm PGCl -> PostgreSQL directly as well, then test full TranscriptStore -> Dispatcher -> QuestionQueue pipeline
        assertTrue(
            reloadedVocab.confirmCalibrationAlias(
                canonicalTerm = "PostgreSQL",
                observedAlias = "PGCl",
                category = TechnicalVocabularyCategory.DATABASE,
            ).isSuccess,
        )

        TranscriptStore.clear()
        val generation = TranscriptStore.begin()
        val queue = QuestionQueue().apply { baseline(TranscriptStore.state.value.finalizedCount) }
        val dispatcher = TranscriptQuestionDispatcher(queue)
        val dispatchedQuestions = mutableListOf<String>()

        fun emitFinal(raw: String) {
            TranscriptStore.update(generation) {
                it.copy(
                    active = true,
                    partial = "",
                    finalized = it.finalized + raw,
                    finalizedCount = it.finalizedCount + 1,
                )
            }
            dispatcher.collect(
                transcript = TranscriptStore.state.value,
                autoAssist = true,
                contextHints = "", // Zero extra hints: calibrated local vocabulary + sentence DB cue suffices!
                isGenerating = { false },
                vocabularyEntries = reloadedVocab.state.value.entries,
                submitAnswer = { dispatchedQuestions += it },
            )
        }

        val raw1 = "circlecle数据库跟post circle数据库的区别。"
        val raw2 = "你们有在PGCl上使用分区的功能吗？"
        emitFinal(raw1)
        emitFinal(raw2)

        assertEquals(2, dispatchedQuestions.size)
        assertEquals("Oracle数据库跟PostgreSQL数据库的区别。", dispatchedQuestions[0])
        assertEquals("你们有在PostgreSQL上使用分区的功能吗？", dispatchedQuestions[1])
        // Raw transcripts stay verbatim in TranscriptStore
        assertEquals(listOf(raw1, raw2), TranscriptStore.state.value.finalized)

        // Code identifier safety STILL holds even after confirming PGCl -> PostgreSQL!
        val codeResult = AsrContextCorrector.correct(
            rawText = "检查 `PGCl.create()` 和 db.pgcl 的分区代码",
            vocabularyEntries = reloadedVocab.state.value.entries,
        )
        assertEquals("检查 `PGCl.create()` 和 db.pgcl 的分区代码", codeResult.correctedText)

        // Deleting the calibrated Oracle user term immediately removes the mapping
        assertTrue(reloadedVocab.deleteUserTerm(oracleEntry.id).isSuccess)
        val afterDelete = AsrContextCorrector.correct(
            rawText = raw1,
            contextHints = "",
            vocabularyEntries = reloadedVocab.state.value.entries,
        )
        assertEquals("circlecle数据库跟PostgreSQL数据库的区别。", afterDelete.correctedText)
    }
}
