package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class QuestionBankCardTest {
    private class InMemoryQuestionBankCardRepository(
        initial: QuestionBankCardSnapshot = QuestionBankCardSnapshot(),
    ) : QuestionBankCardRepository {
        var snapshot: QuestionBankCardSnapshot = initial
        var failLoad: Boolean = false
        var failSave: Boolean = false
        var saveCalls: Int = 0
        var resetCalls: Int = 0

        override fun load(): QuestionBankCardLoadResult {
            if (failLoad) return QuestionBankCardLoadResult.Corrupted("simulated load failure")
            return QuestionBankCardLoadResult.Loaded(snapshot)
        }

        override fun save(snapshot: QuestionBankCardSnapshot) {
            saveCalls += 1
            if (failSave) throw IOException("disk full")
            this.snapshot = snapshot
        }

        override fun resetStorage() {
            resetCalls += 1
            snapshot = QuestionBankCardSnapshot()
            failLoad = false
        }
    }

    private fun questionJson(
        id: String,
        question: String,
        answer: String,
        type: String = "technical",
        difficulty: String = "medium",
        tags: List<String> = listOf("java", "basics"),
        aliases: List<String> = emptyList(),
        keyPoints: List<String> = emptyList(),
        followUps: List<String> = emptyList(),
        references: List<String> = emptyList(),
        source: JSONObject? = null,
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("question", question)
        put("answer", answer)
        put("type", type)
        put("difficulty", difficulty)
        put("tags", JSONArray(tags))
        if (aliases.isNotEmpty()) put("aliases", JSONArray(aliases))
        if (keyPoints.isNotEmpty()) put("keyPoints", JSONArray(keyPoints))
        if (followUps.isNotEmpty()) put("followUps", JSONArray(followUps))
        if (references.isNotEmpty()) put("references", JSONArray(references))
        if (source != null) put("source", source)
    }

    private fun bankJson(
        bankId: String,
        title: String,
        questions: List<JSONObject>,
        language: String = "en",
    ): String = JSONObject().apply {
        put("schemaVersion", 1)
        put("bankId", bankId)
        put("title", title)
        put("language", language)
        put("version", 1)
        put("questions", JSONArray(questions))
    }.toString()

    private fun documentFromBankJson(
        documentId: String,
        bankJson: String,
        fileName: String = "bank.json",
    ): KnowledgeDocument {
        val parsed = KnowledgeDocumentParser.parseJson(fileName, bankJson)
        return KnowledgeDocument(
            id = documentId,
            title = parsed.suggestedTitle,
            sourceType = KnowledgeSourceType.JSON,
            chunks = KnowledgeChunker.chunk(documentId, parsed.sections),
            metadata = parsed.metadata,
            license = parsed.license,
            originalChars = parsed.originalChars,
        )
    }

    private fun bundledRecommendedAssetsDir(): File = listOf(
        File("src/main/assets/recommended_question_bank"),
        File("app/src/main/assets/recommended_question_bank"),
    ).firstOrNull { it.isDirectory } ?: error("recommended_question_bank assets not found")

    private fun source(path: String): String = listOf(
        File("src/main/java/com/interviewassistant/android/$path"),
        File("app/src/main/java/com/interviewassistant/android/$path"),
    ).firstOrNull { it.isFile }?.readText() ?: error("$path not found")

    private fun readme(name: String): String = listOf(File("../$name"), File(name))
        .firstOrNull { it.isFile }?.readText() ?: error("$name not found")

    private fun stringKeys(path: String): Set<String> {
        val file = listOf(File("src/main/res/$path"), File("app/src/main/res/$path"))
            .firstOrNull { it.isFile } ?: error("$path not found")
        return Regex("<string name=\"([^\"]+)\">").findAll(file.readText())
            .map { it.groupValues[1] }
            .toSet()
    }

    // QBC-01: existing question-bank JSON chunks are regrouped by base locator and merged back
    // into one question per item, with stable IDs, difficulty/tags, and no duplicate overlap.
    @Test
    fun parser_mergesLongAnswerChunksAndExtractsStableMetadata() {
        val longAnswer = buildString {
            append(
                (1..18).joinToString("") { number ->
                    "First part item $number: verify long answer chunk merging without duplication number $number. "
                },
            )
            append("\n\n")
            append(
                (19..36).joinToString("") { number ->
                    "Second part item $number: verify overlap removal and order preservation number $number. "
                },
            )
        }
        val json = bankJson(
            bankId = "java-test",
            title = "Java Test Bank",
            questions = listOf(
                questionJson(
                    id = "java-test-0001",
                    question = "Explain HashMap resizing in detail.",
                    answer = longAnswer,
                    difficulty = "hard",
                    tags = listOf("java", "collections"),
                    aliases = listOf("How does HashMap resize?"),
                    keyPoints = listOf("load factor", "treeify"),
                    followUps = listOf("What about concurrency?"),
                    references = listOf("https://example.invalid/ref"),
                    source = JSONObject().put("kind", "original"),
                ),
                questionJson(
                    id = "java-test-0002",
                    question = "What is a record?",
                    answer = "A concise data carrier.",
                    difficulty = "easy",
                    tags = listOf("java"),
                ),
            ),
        )
        val document = documentFromBankJson("doc-java-test", json)
        assertTrue("expected the long answer to be split into multiple chunks", document.chunks.size > 2)
        val library = KnowledgeLibrary(
            id = "lib-main",
            name = "Main Library",
            documents = listOf(document),
        )

        val banks = QuestionBankCardParser.collectBanks(listOf(library))
        assertEquals(1, banks.size)
        val bank = banks.single()
        assertEquals("lib-main", bank.libraryId)
        assertEquals("doc-java-test", bank.documentId)
        assertEquals("Java Test Bank", bank.title)
        assertEquals(2, bank.questions.size)

        val first = bank.questions[0]
        assertEquals("java-test-0001", first.id)
        assertEquals("Explain HashMap resizing in detail.", first.question)
        assertEquals("hard", first.difficulty)
        assertEquals(listOf("java", "collections"), first.tags)
        assertFalse("aliases must not leak into the question", first.question.contains("同义问法"))
        assertFalse("key points must not leak into the answer", first.answer.contains("load factor"))
        assertFalse("follow-ups must not leak into the answer", first.answer.contains("What about concurrency?"))
        assertFalse("references must not leak into the answer", first.answer.contains("example.invalid"))
        assertEquals(
            "merged answer must preserve all non-whitespace content exactly once",
            longAnswer.filterNot { it.isWhitespace() },
            first.answer.filterNot { it.isWhitespace() },
        )

        val second = bank.questions[1]
        assertEquals("java-test-0002", second.id)
        assertEquals("What is a record?", second.question)
        assertEquals("A concise data carrier.", second.answer)
        assertEquals("easy", second.difficulty)
        assertEquals(listOf("java"), second.tags)
    }

    // QBC-02: question-bank cards tolerate missing answers, missing explicit IDs and fallback
    // headings, while unrelated knowledge documents and empty questions are ignored.
    @Test
    fun parser_handlesMissingAnswerMissingIdFallbackHeadingAndIgnoresOtherDocuments() {
        val questionBankDoc = KnowledgeDocument(
            id = "doc-handmade",
            title = "Handmade Bank",
            sourceType = KnowledgeSourceType.JSON,
            metadata = mapOf("format" to "question-bank-json"),
            chunks = listOf(
                KnowledgeChunk(
                    id = "c-0",
                    chunkIndex = 0,
                    heading = "什么是 X？",
                    locator = "题目 #1 (q-no-answer) · technical · easy · 标签：基础,网络",
                    text = "什么是 X？\n问题：什么是 X？\n同义问法：X 是什么？\n答案：",
                ),
                KnowledgeChunk(
                    id = "c-1",
                    chunkIndex = 1,
                    heading = "如何处理冲突？",
                    locator = "题目 #2 · behavioral · medium · 标签：沟通",
                    text = "如何处理冲突？\n问题：如何处理冲突？\n答案：先倾听。",
                ),
                KnowledgeChunk(
                    id = "c-2",
                    chunkIndex = 2,
                    heading = "Only heading question",
                    locator = "题目 #3 (q-fallback) · hard",
                    text = "Only heading question",
                ),
                KnowledgeChunk(
                    id = "c-3",
                    chunkIndex = 3,
                    heading = "空题",
                    locator = "题目 #4 (q-blank) · easy",
                    text = "问题：\n答案：不应该出现",
                ),
            ),
        )
        val unrelatedDoc = KnowledgeDocument(
            id = "doc-markdown",
            title = "Ordinary notes",
            sourceType = KnowledgeSourceType.MARKDOWN,
            metadata = mapOf("format" to "markdown"),
            chunks = listOf(
                KnowledgeChunk(
                    id = "m-0",
                    chunkIndex = 0,
                    heading = "Intro",
                    locator = "章节：Intro",
                    text = "问题：这不是题库文档\n答案：不应被识别为题库卡片",
                ),
            ),
        )
        val emptyBankDoc = KnowledgeDocument(
            id = "doc-empty-bank",
            title = "Empty Bank",
            sourceType = KnowledgeSourceType.JSON,
            metadata = mapOf("format" to "question-bank-json"),
            chunks = listOf(
                KnowledgeChunk(
                    id = "e-0",
                    chunkIndex = 0,
                    heading = "",
                    locator = "题目 #1 (q-blank) · easy",
                    text = "问题：\n答案：x",
                ),
            ),
        )
        val library = KnowledgeLibrary(
            id = "lib-mixed",
            name = "Mixed Library",
            documents = listOf(questionBankDoc, unrelatedDoc, emptyBankDoc),
        )

        val banks = QuestionBankCardParser.collectBanks(listOf(library))
        assertEquals(1, banks.size)
        val bank = banks.single()
        assertEquals("doc-handmade", bank.documentId)
        assertEquals(3, bank.questions.size)

        val noAnswer = bank.questions[0]
        assertEquals("q-no-answer", noAnswer.id)
        assertEquals("什么是 X？", noAnswer.question)
        assertEquals("", noAnswer.answer)
        assertEquals("easy", noAnswer.difficulty)
        assertEquals(listOf("基础", "网络"), noAnswer.tags)

        val noExplicitId = bank.questions[1]
        assertTrue("missing ID should use a deterministic fallback", noExplicitId.id.startsWith("q-"))
        assertEquals("如何处理冲突？", noExplicitId.question)
        assertEquals("先倾听。", noExplicitId.answer)
        assertEquals("medium", noExplicitId.difficulty)
        assertEquals(listOf("沟通"), noExplicitId.tags)

        val fallback = bank.questions[2]
        assertEquals("q-fallback", fallback.id)
        assertEquals("Only heading question", fallback.question)
        assertEquals("", fallback.answer)
        assertEquals("hard", fallback.difficulty)
    }

    // QBC-03: the real bundled recommended snapshot parses into all 21 banks and 544 cards with
    // no lost question, duplicate ID, or leaked metadata section.
    @Test
    fun parser_readsBundledRecommendedQuestionBankWithoutLoss() {
        val root = bundledRecommendedAssetsDir()
        val snapshot = RecommendedKnowledgeSnapshotParser.parse(readAsset = { path ->
            val relative = path.removePrefix("${RecommendedKnowledgeBank.ASSET_ROOT}/")
            File(root, relative).readText(Charsets.UTF_8)
        })
        val documents = snapshot.documents.mapIndexed { index, draft ->
            val bankId = draft.metadata["bankId"].orEmpty().ifBlank { "bank-$index" }
            val documentId = "doc-recommended-$bankId"
            KnowledgeDocument(
                id = documentId,
                title = draft.title,
                sourceType = draft.sourceType,
                sourceUri = draft.sourceUri,
                sourcePath = draft.sourcePath,
                chunks = KnowledgeChunker.chunk(documentId, draft.sections),
                metadata = draft.metadata,
                license = draft.license,
                originalChars = draft.originalChars,
            )
        }
        val library = KnowledgeLibrary(
            id = RecommendedKnowledgeBank.LIBRARY_ID,
            name = "Recommended",
            documents = documents,
        )

        val rawQuestions = HashMap<String, Pair<String, String>>()
        snapshot.documents.forEach { draft ->
            val bank = JSONObject(File(root, draft.sourcePath).readText(Charsets.UTF_8).removePrefix("\uFEFF"))
            val questions = bank.getJSONArray("questions")
            for (index in 0 until questions.length()) {
                val item = questions.getJSONObject(index)
                rawQuestions[item.getString("id")] = item.getString("question") to item.getString("answer")
            }
        }
        assertEquals(544, rawQuestions.size)

        val banks = QuestionBankCardParser.collectBanks(listOf(library))
        assertEquals(21, banks.size)
        assertEquals(544, banks.sumOf { it.questions.size })
        banks.forEach { bank ->
            assertTrue("${bank.title} should contain questions", bank.questions.isNotEmpty())
            assertEquals(
                "${bank.title} should not contain duplicate question IDs",
                bank.questions.size,
                bank.questions.map { it.id }.toSet().size,
            )
            bank.questions.forEach { question ->
                assertTrue(question.question.isNotBlank())
                assertTrue(question.answer.isNotBlank())
                assertFalse(question.question.contains("问题："))
                assertFalse(question.question.contains("同义问法："))
                assertTrue(
                    "unexpected difficulty '${question.difficulty}' in ${bank.title}",
                    question.difficulty in setOf("easy", "medium", "hard"),
                )
                assertTrue("${bank.title} question should carry tags", question.tags.isNotEmpty())
                val raw = rawQuestions[question.id]
                assertNotNull("raw question missing for ${question.id}", raw)
                assertEquals(
                    "question text changed for ${question.id}",
                    raw!!.first.filterNot { it.isWhitespace() },
                    question.question.filterNot { it.isWhitespace() },
                )
                assertEquals(
                    "answer text changed for ${question.id}",
                    raw.second.filterNot { it.isWhitespace() },
                    question.answer.filterNot { it.isWhitespace() },
                )
            }
        }
        val behavioral = banks.firstOrNull { it.title == "行为面试" }
        assertNotNull("behavioral bank should be present", behavioral)
        assertEquals("behavioral-zh-cn-0001", behavioral!!.questions.first().id)
    }

    // QBC-04: mastery is keyed by library + document + stable question ID, saves only after
    // success, survives re-entry, and never merges across libraries or banks.
    @Test
    fun mastery_isScopedSavedImmediatelyAndRestoredAcrossReentry() {
        val repository = InMemoryQuestionBankCardRepository()
        var now = 1_000L
        val controller = QuestionBankCardController(repository, clock = { now })

        assertEquals(StudyMastery.NEW, controller.masteryOf("lib-a", "doc-a", "q-1"))
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.LEARNING))
        assertEquals(1, repository.saveCalls)
        assertEquals(1_000L, controller.state.value.records.values.single().updatedAt)
        assertEquals(StudyMastery.LEARNING, controller.masteryOf("lib-a", "doc-a", "q-1"))

        // Selecting the already active mastery is idempotent and does not write again.
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.LEARNING))
        assertEquals(1, repository.saveCalls)

        now = 2_000L
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.MASTERED))
        assertEquals(2, repository.saveCalls)
        assertEquals(StudyMastery.MASTERED, controller.masteryOf("lib-a", "doc-a", "q-1"))
        assertEquals(2_000L, controller.state.value.records.values.single().updatedAt)

        // Same question ID in a different library or document stays independent.
        assertEquals(StudyMastery.NEW, controller.masteryOf("lib-b", "doc-a", "q-1"))
        assertEquals(StudyMastery.NEW, controller.masteryOf("lib-a", "doc-b", "q-1"))
        assertEquals(StudyMastery.NEW, controller.masteryOf("lib-a", "doc-a", "q-2"))

        // A fresh controller (re-entry / app restart) restores the saved mastery.
        val reentered = QuestionBankCardController(repository, clock = { now })
        assertEquals(StudyMastery.MASTERED, reentered.masteryOf("lib-a", "doc-a", "q-1"))
        assertEquals(StudyMastery.NEW, reentered.masteryOf("lib-b", "doc-a", "q-1"))

        val bank = QuestionBankCard(
            libraryId = "lib-a",
            libraryName = "Lib A",
            documentId = "doc-a",
            title = "Bank A",
            questions = listOf(
                QuestionBankCardQuestion(id = "q-1", question = "Q1"),
                QuestionBankCardQuestion(id = "q-2", question = "Q2"),
            ),
        )
        assertTrue(reentered.setMastery("lib-a", "doc-a", "q-2", StudyMastery.LEARNING))
        val counts = reentered.state.value.countsFor(bank)
        assertEquals(2, counts.total)
        assertEquals(0, counts.newCount)
        assertEquals(1, counts.learningCount)
        assertEquals(1, counts.masteredCount)
        // The other library's identical question ID is not counted as mastered.
        val otherBank = bank.copy(libraryId = "lib-b")
        assertEquals(0, reentered.state.value.countsFor(otherBank).masteredCount)
    }

    @Test
    fun controller_keepsPreviousStateOnSaveFailureAndProtectsCorruptedStorage() {
        val repository = InMemoryQuestionBankCardRepository()
        val controller = QuestionBankCardController(repository, clock = { 1_000L })
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.LEARNING))

        repository.failSave = true
        assertFalse(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.MASTERED))
        assertEquals(StudyMastery.LEARNING, controller.masteryOf("lib-a", "doc-a", "q-1"))
        assertTrue(controller.state.value.lastError.orEmpty().contains("question_bank_card_save_failed"))
        assertEquals(StudyMastery.LEARNING, repository.snapshot.records.values.single().mastery)

        repository.failSave = false
        val corruptedRepository = InMemoryQuestionBankCardRepository()
        corruptedRepository.failLoad = true
        val corrupted = QuestionBankCardController(corruptedRepository)
        assertTrue(corrupted.state.value.storageCorrupted)
        assertFalse(corrupted.setMastery("lib-a", "doc-a", "q-1", StudyMastery.MASTERED))
        assertTrue(corrupted.state.value.lastError.orEmpty().contains("question_bank_card_storage_corrupted"))
        assertEquals(0, corruptedRepository.saveCalls)

        corrupted.resetStorage()
        assertFalse(corrupted.state.value.storageCorrupted)
        assertEquals(1, corruptedRepository.resetCalls)
        assertTrue(corrupted.setMastery("lib-a", "doc-a", "q-1", StudyMastery.MASTERED))
        assertEquals(StudyMastery.MASTERED, corrupted.masteryOf("lib-a", "doc-a", "q-1"))
        assertEquals(1, corruptedRepository.saveCalls)
    }

    @Test
    fun store_persistsAtomicallyFallsBackToBackupAndFailsClosedWhenCorrupted() {
        val directory = File(
            System.getProperty("java.io.tmpdir"),
            "question-bank-cards-${UUID.randomUUID()}",
        )
        try {
            val store = QuestionBankCardStore(directory)
            assertEquals(
                QuestionBankCardSnapshot(),
                (store.load() as QuestionBankCardLoadResult.Loaded).snapshot,
            )
            val primary = File(directory, "question_bank_cards.json")
            val backup = File(directory, "question_bank_cards.json.bak")
            val temp = File(directory, "question_bank_cards.json.tmp")

            val s1 = QuestionBankCardSnapshot(
                records = mapOf(
                    questionBankCardRecordKey("lib-a", "doc-a", "q-1") to QuestionBankCardMasteryRecord(
                        libraryId = "lib-a",
                        documentId = "doc-a",
                        questionId = "q-1",
                        mastery = StudyMastery.LEARNING,
                        updatedAt = 1_000L,
                    ),
                ),
            )
            store.save(s1)
            assertTrue(primary.isFile)
            assertFalse(backup.exists())
            assertEquals(s1, (store.load() as QuestionBankCardLoadResult.Loaded).snapshot)

            val s2 = s1.copy(
                records = s1.records + (
                    questionBankCardRecordKey("lib-a", "doc-a", "q-2") to QuestionBankCardMasteryRecord(
                        libraryId = "lib-a",
                        documentId = "doc-a",
                        questionId = "q-2",
                        mastery = StudyMastery.MASTERED,
                        updatedAt = 2_000L,
                    )
                ),
            )
            store.save(s2)
            assertTrue(backup.isFile)
            assertEquals(s2, (store.load() as QuestionBankCardLoadResult.Loaded).snapshot)
            assertEquals(s1, (QuestionBankCardCodec.decode(backup.readText()) as QuestionBankCardLoadResult.Loaded).snapshot)

            // Corrupt primary falls back to the last known-good backup.
            primary.writeText("{broken json")
            assertEquals(s1, (store.load() as QuestionBankCardLoadResult.Loaded).snapshot)

            // Saving after a corrupted primary keeps the good backup instead of rotating corruption into it.
            val s3 = s2.copy(
                records = s2.records + (
                    questionBankCardRecordKey("lib-a", "doc-a", "q-3") to QuestionBankCardMasteryRecord(
                        libraryId = "lib-a",
                        documentId = "doc-a",
                        questionId = "q-3",
                        mastery = StudyMastery.NEW,
                        updatedAt = 3_000L,
                    )
                ),
            )
            store.save(s3)
            assertEquals(s3, (store.load() as QuestionBankCardLoadResult.Loaded).snapshot)
            assertEquals(s1, (QuestionBankCardCodec.decode(backup.readText()) as QuestionBankCardLoadResult.Loaded).snapshot)

            // Failing writer leaves primary, backup and load result untouched and cleans up temp files.
            val failingWriter = QuestionBankCardStore(directory) { _, _ -> throw IOException("disk full") }
            try {
                failingWriter.save(s3.copy(records = emptyMap()))
                error("expected save failure")
            } catch (_: IOException) {
                // expected
            }
            assertEquals(s3, (store.load() as QuestionBankCardLoadResult.Loaded).snapshot)
            assertEquals(s3, (QuestionBankCardCodec.decode(primary.readText()) as QuestionBankCardLoadResult.Loaded).snapshot)
            assertEquals(s1, (QuestionBankCardCodec.decode(backup.readText()) as QuestionBankCardLoadResult.Loaded).snapshot)
            assertFalse(temp.exists())

            // Both files corrupted: fail closed with Corrupted.
            primary.writeText("not-json")
            backup.writeText("not-json")
            assertTrue(store.load() is QuestionBankCardLoadResult.Corrupted)

            // Reset removes primary, backup and temp files and returns to an empty store.
            store.resetStorage()
            assertEquals(
                QuestionBankCardSnapshot(),
                (store.load() as QuestionBankCardLoadResult.Loaded).snapshot,
            )
            assertFalse(primary.exists())
            assertFalse(backup.exists())
            assertFalse(temp.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun codecRoundTripsAndRejectsMalformedOrDuplicateData() {
        val snapshot = QuestionBankCardSnapshot(
            records = mapOf(
                questionBankCardRecordKey("lib-a", "doc-a", "q-1") to QuestionBankCardMasteryRecord(
                    libraryId = "lib-a",
                    documentId = "doc-a",
                    questionId = "q-1",
                    mastery = StudyMastery.MASTERED,
                    updatedAt = 1_234L,
                ),
            ),
        )
        val encoded = QuestionBankCardCodec.encode(snapshot)
        assertEquals(
            snapshot,
            (QuestionBankCardCodec.decode(encoded) as QuestionBankCardLoadResult.Loaded).snapshot,
        )
        assertTrue(QuestionBankCardCodec.decode("not-json") is QuestionBankCardLoadResult.Corrupted)
        assertTrue(QuestionBankCardCodec.decode("{}") is QuestionBankCardLoadResult.Corrupted)
        val duplicate = """
            {
              "schemaVersion": 1,
              "records": [
                {"libraryId":"lib-a","documentId":"doc-a","questionId":"q-1","mastery":"learning","updatedAt":1},
                {"libraryId":"lib-a","documentId":"doc-a","questionId":"q-1","mastery":"mastered","updatedAt":2}
              ]
            }
        """.trimIndent()
        assertTrue(QuestionBankCardCodec.decode(duplicate) is QuestionBankCardLoadResult.Corrupted)
        val invalidRecord = """{"schemaVersion":1,"records":[{"libraryId":"","documentId":"doc-a","questionId":"q-1","mastery":"learning","updatedAt":1}]}"""
        assertTrue(QuestionBankCardCodec.decode(invalidRecord) is QuestionBankCardLoadResult.Corrupted)
    }

    // QBC-05: UI/source guards: question first, answer expandable, three-state mastery, no
    // rating/scheduling controls, separate storage, and preserved existing entries.
    @Test
    fun sourceGuards_keepCardUiIsolatedAndBilingualStringsInSync() {
        val screen = source("QuestionBankCardScreen.kt")
        listOf(
            "QuestionBankCardScreen",
            "QuestionBankCardEntryCard",
            "QuestionBankCardSession",
            "HorizontalPager",
            "rememberPagerState",
            "AnimatedContent",
            "snapshotFlow",
            "animateScrollToPage",
            "question_bank_cards_question_position",
            "question_bank_cards_tap_to_reveal",
            "question_bank_cards_tap_to_hide",
            "question_bank_cards_swipe_hint",
            "question_bank_cards_switch_bank",
            "question_bank_cards_answer_label",
            "question_bank_cards_no_answer",
            "question_bank_cards_mastery_new",
            "question_bank_cards_mastery_learning",
            "question_bank_cards_mastery_mastered",
            "question_bank_cards_previous",
            "question_bank_cards_next",
            "question_bank_cards_practice_note",
            "question_bank_cards_storage_corrupted",
            "question_bank_cards_action_reset_storage",
            "BackHandler",
            "safeDrawingPadding",
            "imePadding",
            "verticalScroll",
            "FlowRow",
            "SchemeBMasteryPill",
            "SchemeBMasteryOption",
            "QuestionBankMasteryDock",
            "selectableGroup",
            "toggleAnswer",
            "showQuestion",
            "clearBank",
        ).forEach { marker ->
            assertTrue("QuestionBankCardScreen.kt missing $marker", screen.contains(marker))
        }
        // The bulky independent expand button and stacked explanation cards must stay removed.
        listOf(
            "question_bank_cards_show_answer",
            "question_bank_cards_hide_answer",
            "SchemeBResponsiveTwoButtons",
            "answerExpanded",
        ).forEach { removed ->
            assertFalse("QuestionBankCardScreen.kt must not restore old layout marker $removed", screen.contains(removed))
        }
        listOf(
            "StudyBookController",
            "StudyBookStore",
            "StudyBookRepository",
            "study_book_",
            "MockInterview",
            "InterviewHistory",
            "nextReview",
            "reviewRating",
            "ReviewRating",
            "rating",
            "schedule",
        ).forEach { forbidden ->
            assertFalse("QuestionBankCardScreen.kt must not reference $forbidden", screen.contains(forbidden))
        }

        val models = source("QuestionBankCardModels.kt")
        val store = source("QuestionBankCardStore.kt")
        val controller = source("QuestionBankCardController.kt")
        val sessionSource = source("QuestionBankCardSession.kt")
        listOf(models, store, controller, sessionSource).forEach { text ->
            listOf(
                "StudyBookController",
                "StudyBookStore",
                "StudyBookRepository",
                "MockInterview",
                "InterviewHistory",
                "study_book",
            ).forEach { forbidden ->
                assertFalse("question-bank card storage must stay separate from $forbidden", text.contains(forbidden))
            }
        }
        assertTrue(store.contains("question_bank_cards.json"))
        assertTrue(store.contains("question_bank_cards"))
        assertTrue(controller.contains("question_bank_card_storage_corrupted"))
        assertTrue(models.contains("StudyMastery"))
        assertTrue(models.contains("question-bank-json"))
        assertFalse("session helper must stay free of Android dependencies", sessionSource.contains("androidx."))
        assertFalse("session helper must stay free of Android dependencies", sessionSource.contains("import android."))

        val localKnowledge = source("LocalKnowledgeScreen.kt")
        listOf(
            "QuestionBankCardEntryCard",
            "QuestionBankCardScreen",
            "questionBankCardController",
            "ResumeJdRecommendationCard",
            "local_kb_local_only_banner",
            "showQuestionBankCards",
        ).forEach { marker ->
            assertTrue("LocalKnowledgeScreen.kt missing $marker", localKnowledge.contains(marker))
        }
        val app = source("InterviewApplication.kt")
        assertTrue(app.contains("val questionBankCardController"))
        assertTrue(app.contains("QuestionBankCardController(QuestionBankCardStore(this))"))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("questionBankCardController = (application as InterviewApplication).questionBankCardController"))
        val interviewScreen = source("SchemeBInterviewScreen.kt")
        assertTrue(interviewScreen.contains("questionBankCardController: QuestionBankCardController? = null"))
        assertTrue(interviewScreen.contains("questionBankCardController = questionBankCardController"))

        val enKeys = stringKeys("values/strings_question_bank_cards.xml")
        val zhKeys = stringKeys("values-zh-rCN/strings_question_bank_cards.xml")
        assertEquals(enKeys, zhKeys)
        assertTrue(
            enKeys.containsAll(
                setOf(
                    "question_bank_cards_entry_title",
                    "question_bank_cards_title",
                    "question_bank_cards_picker_title",
                    "question_bank_cards_picker_empty_title",
                    "question_bank_cards_picker_privacy",
                    "question_bank_cards_question_position",
                    "question_bank_cards_switch_bank",
                    "question_bank_cards_tap_to_reveal",
                    "question_bank_cards_tap_to_hide",
                    "question_bank_cards_swipe_hint",
                    "question_bank_cards_no_answer",
                    "question_bank_cards_mastery_new",
                    "question_bank_cards_mastery_learning",
                    "question_bank_cards_mastery_mastered",
                    "question_bank_cards_previous",
                    "question_bank_cards_next",
                    "question_bank_cards_practice_note",
                    "question_bank_cards_storage_corrupted",
                    "question_bank_cards_action_reset_storage",
                ),
            ),
        )
        assertTrue(enKeys.none { it == "question_bank_cards_show_answer" || it == "question_bank_cards_hide_answer" })
        assertTrue(
            enKeys.none { key ->
                key.contains("rating") || key.contains("review") || key.contains("schedule") || key.contains("due")
            },
        )

        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf(
            "题库卡片",
            "v0.0.14",
            "filesDir/question_bank_cards/question_bank_cards.json",
            "不评分",
            "不调度",
            "正式模拟面试记录",
            "错题本",
            "预览",
            "左右滑动",
            "点击卡片",
            "三档掌握度",
            "HTML 渲染",
        ).forEach { marker ->
            assertTrue("README.md missing $marker", zhReadme.contains(marker))
        }
        listOf(
            "Question-bank cards",
            "v0.0.14",
            "filesDir/question_bank_cards/question_bank_cards.json",
            "no rating",
            "no scheduling",
            "formal mock-interview history",
            "Wrong-Question Book",
            "preview",
            "Swipe left or right",
            "Tap the card",
            "three mastery states",
            "HTML-rendered",
        ).forEach { marker ->
            assertTrue("README.en.md missing $marker", enReadme.contains(marker))
        }
    }

    // AI-122: Mock Interview exposes a direct entry to the shared card page/controller and
    // returns to the original screen without touching mock-interview flow or session state.
    @Test
    fun mockInterviewEntry_reusesSharedCardScreenAndPreservesOriginalFlow() {
        val mock = source("MockInterviewScreen.kt")
        listOf(
            "localKnowledgeController: LocalKnowledgeController? = null",
            "questionBankCardController: QuestionBankCardController? = null",
            "showQuestionBankCards",
            "QuestionBankCardEntryCard(",
            "QuestionBankCardScreen(",
            "libraries = knowledgeLibraries",
            "controller = questionBankCardController",
            "onBack = { showQuestionBankCards = false }",
            "mock_interview_question_bank_cards_hint",
            "mock_interview_rag_prepare",
            "mock_interview_rag_prepare_hint",
            "MockInterviewAction.PrepareQuestionBank",
            "MockInterviewAction.RequestGenerateQuestions",
            "MockInterviewAction.NavigateBack",
            "MockInterviewAction.StartNewSession",
        ).forEach { marker ->
            assertTrue("MockInterviewScreen.kt missing $marker", mock.contains(marker))
        }
        assertFalse("MockInterviewScreen.kt must not declare a duplicate card screen", mock.contains("fun QuestionBankCardScreen"))
        assertFalse("MockInterviewScreen.kt must not write card mastery storage", mock.contains("QuestionBankCardStore"))

        val main = source("MainActivity.kt")
        assertTrue(
            "MainActivity must pass the shared card controller to both entry hosts",
            main.split("questionBankCardController = (application as InterviewApplication).questionBankCardController").size - 1 >= 2,
        )
        assertTrue(
            "MainActivity must pass local knowledge libraries to both entry hosts",
            main.split("localKnowledgeController = (application as InterviewApplication).localKnowledgeController").size - 1 >= 2,
        )

        val localKnowledge = source("LocalKnowledgeScreen.kt")
        listOf(
            "QuestionBankCardEntryCard",
            "QuestionBankCardScreen",
            "showQuestionBankCards",
        ).forEach { marker ->
            assertTrue("LocalKnowledgeScreen.kt must keep the existing card entry: $marker", localKnowledge.contains(marker))
        }
        val screen = source("QuestionBankCardScreen.kt")
        assertFalse("QuestionBankCardScreen.kt must stay reusable and not depend on MockInterview", screen.contains("MockInterview"))

        val enMockKeys = stringKeys("values/strings_mock_interview.xml")
        val zhMockKeys = stringKeys("values-zh-rCN/strings_mock_interview.xml")
        assertEquals(enMockKeys, zhMockKeys)
        assertTrue(enMockKeys.contains("mock_interview_question_bank_cards_hint"))

        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf(
            "模拟面试」准备页的题库区域",
            "返回时回到原模拟面试页面",
            "本场设置、题目、回答草稿与会话状态保持不变",
        ).forEach { marker ->
            assertTrue("README.md missing mock-interview entry marker: $marker", zhReadme.contains(marker))
        }
        listOf(
            "Mock Interview** setup page",
            "returns to the original mock-interview screen",
            "session, drafts, and flow are preserved",
        ).forEach { marker ->
            assertTrue("README.en.md missing mock-interview entry marker: $marker", enReadme.contains(marker))
        }
    }

    // QBC-06: flashcard interaction state: swiping to another question collapses the answer,
    // tapping the card toggles the answer in place, blank answers never reveal, and switching
    // banks resets the pager position and revealed state.
    @Test
    fun session_swipeCollapsesAnswerTapTogglesAndBlankAnswerStaysCollapsed() {
        val initial = QuestionBankCardSession()
        assertFalse(initial.isAnswerRevealed("q-1"))
        assertEquals(initial, initial.toggleAnswer("q-1", hasAnswer = false))
        assertEquals(initial, initial.toggleAnswer("", hasAnswer = true))

        var session = initial.selectBank("lib-a:doc-a")
        assertEquals("lib-a:doc-a", session.bankKey)
        assertEquals(0, session.questionIndex)

        session = session.toggleAnswer("q-1", hasAnswer = true)
        assertTrue(session.isAnswerRevealed("q-1"))
        // A repeated callback for the same page keeps the revealed answer.
        assertEquals(session, session.showQuestion(0, 3))
        // Tapping the same card again collapses the answer in place.
        val collapsed = session.toggleAnswer("q-1", hasAnswer = true)
        assertFalse(collapsed.isAnswerRevealed("q-1"))
        session = collapsed.toggleAnswer("q-1", hasAnswer = true)

        // Swiping to another question updates the page and collapses the answer by default.
        session = session.showQuestion(1, 3)
        assertEquals(1, session.questionIndex)
        assertFalse(session.isAnswerRevealed("q-1"))
        assertFalse(session.isAnswerRevealed("q-2"))

        // Only the active question can be revealed; neighboring pages stay collapsed.
        session = session.toggleAnswer("q-2", hasAnswer = true)
        assertTrue(session.isAnswerRevealed("q-2"))
        assertFalse(session.isAnswerRevealed("q-1"))

        // Out-of-range pager callbacks clamp and still collapse the revealed answer.
        session = session.showQuestion(9, 3)
        assertEquals(2, session.questionIndex)
        assertFalse(session.isAnswerRevealed("q-2"))
        session = session.showQuestion(-4, 3)
        assertEquals(0, session.questionIndex)
        assertFalse(session.showQuestion(2, 3).isAnswerRevealed("q-2"))

        // Switching banks resets position and revealed answer; clearing returns to the picker.
        val switched = session.selectBank("lib-b:doc-b")
        assertEquals("lib-b:doc-b", switched.bankKey)
        assertEquals(0, switched.questionIndex)
        assertEquals("", switched.revealedQuestionId)
        assertEquals(QuestionBankCardSession(), switched.clearBank())
        assertEquals(0, session.showQuestion(1, 0).questionIndex)
        assertEquals("", session.showQuestion(1, 0).revealedQuestionId)
    }

    // QBC-07: bottom three-state mastery dock saves immediately, refreshes counts and card
    // badge, keeps the current card in the deck, and restores after re-entry/navigation.
    @Test
    fun masteryDockSelectionSavesImmediatelyRefreshesCountsAndNeverRemovesTheCard() {
        val repository = InMemoryQuestionBankCardRepository()
        val controller = QuestionBankCardController(repository, clock = { 1_000L })
        val bank = QuestionBankCard(
            libraryId = "lib-a",
            libraryName = "Lib A",
            documentId = "doc-a",
            title = "Bank A",
            questions = listOf(
                QuestionBankCardQuestion(id = "q-1", question = "Q1", answer = "A1"),
                QuestionBankCardQuestion(id = "q-2", question = "Q2", answer = ""),
                QuestionBankCardQuestion(id = "q-3", question = "Q3", answer = "A3"),
            ),
        )
        // Dock order is left = Not mastered, center = Learning, right = Mastered.
        assertEquals(
            listOf(StudyMastery.NEW, StudyMastery.LEARNING, StudyMastery.MASTERED),
            StudyMastery.entries,
        )

        var session = QuestionBankCardSession().selectBank("lib-a:doc-a")
        var counts = controller.state.value.countsFor(bank)
        assertEquals(3, counts.newCount)
        assertEquals(0, counts.learningCount)
        assertEquals(0, counts.masteredCount)

        // Reveal q-1, then mark it Learning: the card stays on the same page and stays in the deck.
        session = session.toggleAnswer("q-1", hasAnswer = true)
        assertTrue(session.isAnswerRevealed("q-1"))
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.LEARNING))
        assertEquals(1, repository.saveCalls)
        assertEquals(0, session.questionIndex)
        assertEquals(3, bank.questions.size)
        assertEquals(StudyMastery.LEARNING, controller.masteryOf("lib-a", "doc-a", "q-1"))
        counts = controller.state.value.countsFor(bank)
        assertEquals(2, counts.newCount)
        assertEquals(1, counts.learningCount)
        assertEquals(0, counts.masteredCount)

        // Re-selecting the active state does not write again.
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-1", StudyMastery.LEARNING))
        assertEquals(1, repository.saveCalls)

        // Swipe to the blank-answer question: answer collapses, previous mastery persists.
        session = session.showQuestion(1, bank.questions.size)
        assertEquals(1, session.questionIndex)
        assertFalse(session.isAnswerRevealed("q-1"))
        assertEquals(StudyMastery.LEARNING, controller.masteryOf("lib-a", "doc-a", "q-1"))

        // Blank answer cannot reveal, but mastery still saves and counts refresh immediately.
        session = session.toggleAnswer("q-2", hasAnswer = bank.questions[1].answer.isNotBlank())
        assertFalse(session.isAnswerRevealed("q-2"))
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-2", StudyMastery.MASTERED))
        counts = controller.state.value.countsFor(bank)
        assertEquals(1, counts.newCount)
        assertEquals(1, counts.learningCount)
        assertEquals(1, counts.masteredCount)

        // Swipe to q-3 and switch Mastered -> Not mastered; all three states stay distinct.
        session = session.showQuestion(2, bank.questions.size)
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-3", StudyMastery.MASTERED))
        assertTrue(controller.setMastery("lib-a", "doc-a", "q-3", StudyMastery.NEW))
        counts = controller.state.value.countsFor(bank)
        assertEquals(1, counts.newCount)
        assertEquals(1, counts.learningCount)
        assertEquals(1, counts.masteredCount)
        assertEquals(StudyMastery.NEW, controller.masteryOf("lib-a", "doc-a", "q-3"))

        // Navigating back to the first card keeps its saved mastery and badge value.
        session = session.showQuestion(0, bank.questions.size)
        assertEquals(StudyMastery.LEARNING, controller.masteryOf("lib-a", "doc-a", "q-1"))
        assertFalse(session.isAnswerRevealed("q-1"))

        // A fresh controller restores all saved mastery after re-entry.
        val reentered = QuestionBankCardController(repository, clock = { 2_000L })
        val restored = reentered.state.value.countsFor(bank)
        assertEquals(1, restored.newCount)
        assertEquals(1, restored.learningCount)
        assertEquals(1, restored.masteredCount)
        assertEquals(StudyMastery.LEARNING, reentered.masteryOf("lib-a", "doc-a", "q-1"))
        assertEquals(StudyMastery.MASTERED, reentered.masteryOf("lib-a", "doc-a", "q-2"))
        assertEquals(StudyMastery.NEW, reentered.masteryOf("lib-a", "doc-a", "q-3"))
    }

    // QBC-08: flashcard badge/dock and Wrong-Question Book pills/selector/stats share the same
    // coral-red / amber / emerald mastery visual language and left-to-right order.
    @Test
    fun masteryVisuals_areSharedByFlashcardsAndWrongQuestionBookInCoralAmberEmeraldOrder() {
        val visuals = source("MasteryVisuals.kt")
        listOf(
            "MasteryVisualColors",
            "masteryVisualColors",
            "SchemeBMasteryIcon",
            "SchemeBMasteryPill",
            "SchemeBMasteryOption",
            "StudyMastery.NEW",
            "StudyMastery.LEARNING",
            "StudyMastery.MASTERED",
            "0xFFC94452",
            "0xFFB45309",
            "0xFF1F7A55",
            "Role.RadioButton",
        ).forEach { marker ->
            assertTrue("MasteryVisuals.kt missing $marker", visuals.contains(marker))
        }

        val screen = source("QuestionBankCardScreen.kt")
        listOf(
            "StudyMastery.entries.forEach",
            "QuestionBankMasteryDock",
            "SchemeBMasteryPill(",
            "SchemeBMasteryOption(",
        ).forEach { marker ->
            assertTrue("QuestionBankCardScreen.kt missing $marker", screen.contains(marker))
        }

        val study = source("StudyBookScreen.kt")
        listOf(
            "SchemeBMasteryPill(",
            "SchemeBMasteryOption(",
            "StudyMastery.entries.forEach",
            "selectableGroup()",
        ).forEach { marker ->
            assertTrue("StudyBookScreen.kt missing shared mastery marker $marker", study.contains(marker))
        }
        // The Wrong-Question Book no longer hardcodes the old neutral/warning/success tones.
        listOf(
            "StudyMastery.NEW -> SchemeBStatusTone.MUTED_DASHED",
            "StudyMastery.LEARNING -> SchemeBStatusTone.WARNING",
            "StudyMastery.MASTERED -> SchemeBStatusTone.SUCCESS",
        ).forEach { removed ->
            assertFalse("StudyBookScreen.kt must use shared mastery colors instead of $removed", study.contains(removed))
        }
    }
}
