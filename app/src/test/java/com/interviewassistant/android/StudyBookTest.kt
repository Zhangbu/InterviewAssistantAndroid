package com.interviewassistant.android

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class StudyBookTest {
    private val day = 24L * 60L * 60L * 1000L

    private class InMemoryStudyBookRepository(
        initial: StudyBookSnapshot = StudyBookSnapshot(),
    ) : StudyBookRepository {
        var snapshot: StudyBookSnapshot = initial
        var failSave: Boolean = false
        var failLoad: Boolean = false
        var saveCalls: Int = 0
        var resetCalls: Int = 0

        override fun load(): StudyBookLoadResult {
            if (failLoad) return StudyBookLoadResult.Corrupted("simulated load failure")
            return StudyBookLoadResult.Loaded(snapshot)
        }

        override fun save(snapshot: StudyBookSnapshot) {
            saveCalls++
            if (failSave) throw IOException("disk full")
            this.snapshot = snapshot
        }

        override fun resetStorage() {
            resetCalls++
            snapshot = StudyBookSnapshot()
            failLoad = false
        }
    }

    private class InMemoryMockInterviewStore(
        initial: List<MockInterviewSession>,
    ) : MockInterviewSessionRepository {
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

    private fun favorite(
        question: String,
        answer: String = "",
        type: StudySourceType = StudySourceType.LIVE,
        sourceId: String = "src-1",
        title: String = "Live interview",
        categoryHint: StudyCategory? = null,
    ) = StudyFavoriteRequest(
        question = question,
        answer = answer,
        sourceType = type,
        sourceId = sourceId,
        sourceTitle = title,
        sourceQuestionSnapshot = question,
        sourceAnswerSnapshot = answer,
        categoryHint = categoryHint,
    )

    private fun studyQuestion(
        id: String,
        question: String,
        answer: String = "answer-$id",
        category: StudyCategory = StudyCategory.ANDROID,
        mastery: StudyMastery = StudyMastery.NEW,
        nextReviewAt: Long = 0L,
        reviewCount: Int = 0,
        createdAt: Long = 0L,
        updatedAt: Long = 0L,
    ) = StudyQuestion(
        id = id,
        question = question,
        answer = answer,
        category = category,
        mastery = mastery,
        createdAt = createdAt,
        updatedAt = updatedAt,
        nextReviewAt = nextReviewAt,
        reviewCount = reviewCount,
    )

    // STUDY-01: manual favorite from existing question UIs, visible result and idempotent repeat.
    @Test
    fun study01_favoriteFromExistingSourcesShowsResultAndRepeatIsIdempotent() {
        val repo = InMemoryStudyBookRepository()
        var now = 1_000L
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })

        val first = controller.addQuestion(
            favorite(
                question = "What is the difference between HashMap and Hashtable?",
                answer = "HashMap is not synchronized; Hashtable is synchronized.",
                type = StudySourceType.LIVE,
                sourceId = "live-1",
                title = "Live interview",
            ),
        )
        assertTrue(first is StudyAddOutcome.Added)
        assertEquals("q-1", (first as StudyAddOutcome.Added).questionId)
        assertEquals(1, controller.state.value.questions.size)
        assertEquals(1, repo.saveCalls)

        val repeat = controller.addQuestion(
            favorite(
                question = "What is the difference between HashMap and Hashtable?",
                answer = "HashMap is not synchronized; Hashtable is synchronized.",
                type = StudySourceType.LIVE,
                sourceId = "live-1",
                title = "Live interview",
            ),
        )
        assertEquals(StudyAddOutcome.AlreadyExists("q-1"), repeat)
        assertEquals(1, controller.state.value.questions.size)
        assertEquals(1, repo.saveCalls)
        assertTrue(controller.containsSource(StudySourceType.LIVE, "live-1"))

        val mock = controller.addQuestion(
            favorite(
                question = "How does the Android Handler and Looper mechanism work?",
                answer = "Looper loops over the MessageQueue; Handler enqueues messages.",
                type = StudySourceType.MOCK,
                sourceId = "mock-session-1:q1",
                title = "Mock interview",
            ),
        )
        assertTrue(mock is StudyAddOutcome.Added)
        assertEquals(2, controller.state.value.questions.size)

        val screenshot = controller.addQuestion(
            favorite(
                question = "Explain TCP three-way handshake",
                answer = "SYN, SYN-ACK, ACK",
                type = StudySourceType.SCREENSHOT_QA,
                sourceId = "img-1",
                title = "Screenshot Q&A",
            ),
        )
        assertTrue(screenshot is StudyAddOutcome.Added)
        val history = controller.addQuestion(
            favorite(
                question = "Why do you want to join our team?",
                answer = "Career growth and product impact",
                type = StudySourceType.HISTORY,
                sourceId = "history-1:turn-1",
                title = "Interview history",
            ),
        )
        assertTrue(history is StudyAddOutcome.Added)
        assertEquals(4, controller.state.value.questions.size)
        assertTrue(controller.containsSource(StudySourceType.MOCK, "mock-session-1:q1"))
        assertTrue(controller.containsSource(StudySourceType.SCREENSHOT_QA, "img-1"))
        assertTrue(controller.containsSource(StudySourceType.HISTORY, "history-1:turn-1"))

        val manual = controller.addManual("What is a Java classloader?", "Loads classes lazily")
        assertTrue(manual is StudyAddOutcome.Added)
        assertEquals(5, controller.state.value.questions.size)
        assertTrue(controller.state.value.questions.any { it.sources.any { s -> s.type == StudySourceType.MANUAL } })
        assertTrue(controller.addManual("   ", "ignored") is StudyAddOutcome.Rejected)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_add_rejected"))
    }

    // STUDY-02: classify by technical direction and filter by direction or mastery.
    @Test
    fun study02_classifiesByTechnicalDirectionAndFilters() {
        assertEquals(StudyCategory.ANDROID, StudyBookPolicy.classify("How does Android Handler and Looper work?"))
        assertEquals(StudyCategory.KOTLIN, StudyBookPolicy.classify("Kotlin 协程和 Flow 有什么区别？"))
        assertEquals(StudyCategory.JAVA, StudyBookPolicy.classify("Java synchronized 和 volatile 的区别"))
        assertEquals(StudyCategory.JVM, StudyBookPolicy.classify("JVM 垃圾回收和类加载机制"))
        assertEquals(StudyCategory.CONCURRENCY, StudyBookPolicy.classify("线程池参数怎么设置？如何处理死锁？"))
        assertEquals(StudyCategory.REDIS, StudyBookPolicy.classify("Redis 缓存穿透和缓存雪崩怎么解决？"))
        assertEquals(StudyCategory.DATABASE, StudyBookPolicy.classify("MySQL 索引和事务隔离级别"))
        assertEquals(StudyCategory.NETWORK, StudyBookPolicy.classify("TCP 三次握手和四次挥手"))
        assertEquals(StudyCategory.DISTRIBUTED, StudyBookPolicy.classify("Kafka 消息队列如何保证一致性？"))
        assertEquals(StudyCategory.SYSTEM_DESIGN, StudyBookPolicy.classify("设计一个高并发秒杀系统架构"))
        assertEquals(StudyCategory.ALGORITHM, StudyBookPolicy.classify("动态规划算法时间复杂度怎么分析"))
        assertEquals(StudyCategory.FRONTEND, StudyBookPolicy.classify("React 和 Vue 的虚拟 DOM 区别"))
        assertEquals(StudyCategory.DEVOPS, StudyBookPolicy.classify("Docker 和 Kubernetes 部署实践"))
        assertEquals(StudyCategory.PROJECT, StudyBookPolicy.classify("介绍一下你的项目难点和职业规划"))
        assertEquals(StudyCategory.OTHER, StudyBookPolicy.classify("今天天气怎么样"))

        val repo = InMemoryStudyBookRepository()
        var now = 100L
        var id = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-${++id}" })
        controller.addManual("How does Android Binder work?")
        controller.addManual("MySQL 索引失效的场景")
        controller.addManual("Redis 持久化原理")
        assertEquals(3, controller.state.value.questions.size)

        val android = StudyBookPolicy.filterQuestions(controller.state.value.questions, category = StudyCategory.ANDROID)
        assertEquals(listOf("How does Android Binder work?"), android.map { it.question })
        val database = StudyBookPolicy.filterQuestions(controller.state.value.questions, category = StudyCategory.DATABASE)
        assertEquals(listOf("MySQL 索引失效的场景"), database.map { it.question })

        val redis = controller.state.value.questions.first { it.category == StudyCategory.REDIS }
        now = 200L
        assertTrue(controller.setMastery(redis.id, StudyMastery.LEARNING))
        val learning = StudyBookPolicy.filterQuestions(
            controller.state.value.questions,
            mastery = StudyMastery.LEARNING,
        )
        assertEquals(listOf(redis.id), learning.map { it.id })
        val allMastery = StudyBookPolicy.filterQuestions(controller.state.value.questions, mastery = null)
        assertEquals(3, allMastery.size)

        // Manual category override survives later near-duplicate merges.
        assertTrue(controller.updateCategory(redis.id, StudyCategory.DATABASE))
        val merged = controller.addQuestion(
            favorite(
                question = "Redis 持久化原理是什么？",
                answer = "RDB and AOF",
                type = StudySourceType.MOCK,
                sourceId = "mock-merge",
            ),
        )
        assertTrue(merged is StudyAddOutcome.MergedDuplicate)
        val mergedQuestion = controller.state.value.questions.first { it.id == redis.id }
        assertEquals(StudyCategory.DATABASE, mergedQuestion.category)
        assertTrue(mergedQuestion.categoryManual)
        // A blank existing answer is filled from the merged duplicate instead of being lost.
        assertEquals("RDB and AOF", mergedQuestion.answer)
        assertEquals(2, mergedQuestion.sources.size)
    }

    // STUDY-03: semantic near-duplicate detection on-device, preserve sources, never silently lose a question.
    @Test
    fun study03_nearDuplicateDetectionMergesAndPreservesAllSources() {
        assertTrue(
            StudyBookPolicy.nearDuplicateSimilarity(
                "什么是 Redis 持久化？",
                "Redis 持久化是什么",
            ) >= StudyBookPolicy.NEAR_DUPLICATE_THRESHOLD,
        )
        assertTrue(
            StudyBookPolicy.nearDuplicateSimilarity(
                "Explain the difference between HashMap and Hashtable",
                "What is the difference between HashMap and Hashtable?",
            ) >= StudyBookPolicy.NEAR_DUPLICATE_THRESHOLD,
        )
        assertTrue(
            StudyBookPolicy.nearDuplicateSimilarity("TCP 三次握手", "Redis 持久化原理") <
                StudyBookPolicy.NEAR_DUPLICATE_THRESHOLD,
        )

        val repo = InMemoryStudyBookRepository()
        val controller = StudyBookController(repo, clock = { 10_000L }, idFactory = { "q-1" })
        val added = controller.addQuestion(
            favorite(
                question = "什么是 Redis 持久化？",
                answer = "RDB 快照和 AOF 日志两种方式",
                type = StudySourceType.LIVE,
                sourceId = "live-redis",
                title = "Live interview",
            ),
        )
        assertTrue(added is StudyAddOutcome.Added)
        val duplicate = controller.addQuestion(
            favorite(
                question = "Redis 持久化是什么",
                answer = "AOF 只追加日志",
                type = StudySourceType.SCREENSHOT_QA,
                sourceId = "img-redis",
                title = "Screenshot Q&A",
            ),
        )
        assertTrue(duplicate is StudyAddOutcome.MergedDuplicate)
        val merged = duplicate as StudyAddOutcome.MergedDuplicate
        assertEquals("q-1", merged.questionId)
        assertTrue(merged.similarity >= StudyBookPolicy.NEAR_DUPLICATE_THRESHOLD)

        assertEquals(1, controller.state.value.questions.size)
        val question = controller.state.value.questions.single()
        // Existing answer is preserved; the duplicate never replaces it.
        assertEquals("RDB 快照和 AOF 日志两种方式", question.answer)
        assertEquals(2, question.sources.size)
        val live = question.sources.first { it.type == StudySourceType.LIVE }
        val screenshot = question.sources.first { it.type == StudySourceType.SCREENSHOT_QA }
        assertEquals("live-redis", live.sourceId)
        assertEquals("Live interview", live.title)
        assertEquals("什么是 Redis 持久化？", live.questionSnapshot)
        assertEquals("RDB 快照和 AOF 日志两种方式", live.answerSnapshot)
        assertEquals("img-redis", screenshot.sourceId)
        assertEquals("Screenshot Q&A", screenshot.title)
        assertEquals("Redis 持久化是什么", screenshot.questionSnapshot)
        assertEquals("AOF 只追加日志", screenshot.answerSnapshot)

        // Distinct question is never merged or dropped.
        val distinct = controller.addQuestion(
            favorite(
                question = "Kafka 如何保证消息顺序？",
                answer = "同一分区内有序",
                type = StudySourceType.MOCK,
                sourceId = "mock-kafka",
            ),
        )
        assertTrue(distinct is StudyAddOutcome.Added)
        assertEquals(2, controller.state.value.questions.size)
        // Repeated same source is idempotent, not another merge.
        val repeated = controller.addQuestion(
            favorite(
                question = "Redis 持久化是什么",
                answer = "AOF 只追加日志",
                type = StudySourceType.SCREENSHOT_QA,
                sourceId = "img-redis",
            ),
        )
        assertEquals(StudyAddOutcome.AlreadyExists("q-1"), repeated)
        assertEquals(2, controller.state.value.questions.first { it.id == "q-1" }.sources.size)
    }

    // STUDY-04: mastery is the only learning state; switching repeats freely, gives immediate
    // feedback state, appends no rating logs, and restores after restart.
    @Test
    fun study04_masterySwitchRepeatsImmediatelyAndRestoresAfterRestart() {
        val directory = File(System.getProperty("java.io.tmpdir"), "study-book-mastery-${UUID.randomUUID()}")
        try {
            val store = StudyBookStore(directory)
            var now = 5_000L
            val first = StudyBookController(store, clock = { now }, idFactory = { "q-1" })
            val added = first.addManual("How does Android ViewModel survive configuration changes?", "ViewModelStore")
            assertTrue(added is StudyAddOutcome.Added)
            val initial = first.state.value.questions.single()
            assertEquals(StudyMastery.NEW, initial.mastery)
            assertEquals(0L, initial.nextReviewAt)
            assertNull(initial.lastReviewedAt)
            assertEquals(0, initial.reviewCount)
            assertEquals(0, initial.consecutiveGood)
            assertTrue(first.state.value.reviewLogs.isEmpty())

            val sequence = listOf(
                StudyMastery.LEARNING,
                StudyMastery.MASTERED,
                StudyMastery.NEW,
                StudyMastery.LEARNING,
                StudyMastery.MASTERED,
                StudyMastery.LEARNING,
            )
            sequence.forEachIndexed { index, mastery ->
                now = 5_100L + index
                assertTrue(first.setMastery("q-1", mastery))
                val current = first.state.value.questions.single()
                assertEquals(mastery, current.mastery)
                assertEquals(now, current.updatedAt)
                // Mastery changes never create rating logs or touch legacy schedule fields.
                assertTrue(first.state.value.reviewLogs.isEmpty())
                assertEquals(0L, current.nextReviewAt)
                assertNull(current.lastReviewedAt)
                assertEquals(0, current.reviewCount)
                assertEquals(0, current.consecutiveGood)
                val stats = first.stats()
                assertEquals(1, stats.total)
                assertEquals(if (mastery == StudyMastery.NEW) 1 else 0, stats.newCount)
                assertEquals(if (mastery == StudyMastery.LEARNING) 1 else 0, stats.learningCount)
                assertEquals(if (mastery == StudyMastery.MASTERED) 1 else 0, stats.masteredCount)
            }

            // Restart: a brand new controller reading the same app-private store.
            val restarted = StudyBookController(store, clock = { now })
            val restored = restarted.state.value.questions.single()
            assertEquals("q-1", restored.id)
            assertEquals("How does Android ViewModel survive configuration changes?", restored.question)
            assertEquals("ViewModelStore", restored.answer)
            assertEquals(StudyCategory.ANDROID, restored.category)
            assertEquals(StudyMastery.LEARNING, restored.mastery)
            assertTrue(restarted.state.value.reviewLogs.isEmpty())
            assertEquals(0L, restored.nextReviewAt)
            assertNull(restored.lastReviewedAt)

            // Switching again after restart persists too.
            now = 6_000L
            assertTrue(restarted.setMastery("q-1", StudyMastery.MASTERED))
            val restartedAgain = StudyBookController(store, clock = { now })
            assertEquals(StudyMastery.MASTERED, restartedAgain.state.value.questions.single().mastery)
            assertEquals(6_000L, restartedAgain.state.value.questions.single().updatedAt)
        } finally {
            directory.deleteRecursively()
        }
    }

    // STUDY-04/05/07 rework regression: the UI and resources keep only the three mastery choices
    // and contain no review-rating row, correction/undo entry, or due/schedule controls.
    @Test
    fun study04_masteryOnlyUiAndResourcesRemoveReviewRatingAndScheduleControls() {
        val screen = source("StudyBookScreen.kt")
        listOf(
            "StudyMastery.entries",
            "controller.setMastery(",
            "study_book_mastery_section_title",
            "study_book_mastery_section_hint",
            "study_book_feedback_action_mastery",
            "study_book_feedback_hidden",
            "study_book_action_show_question",
        ).forEach { marker ->
            assertTrue("StudyBookScreen.kt missing $marker", screen.contains(marker))
        }
        listOf(
            "StudyReviewRating",
            "study_book_review_",
            "study_book_latest_review",
            "correctLatestReview",
            "undoLatestReview",
            "study_book_correction_",
            "study_book_action_correct_latest_review",
            "study_book_action_undo_latest_review",
            "dueOnly",
            "study_book_filter_due",
            "study_book_next_review",
            "study_book_review_count",
            "study_book_recommendation_reason_due",
            "study_book_stats_due",
            "study_book_stats_reviewed_today",
            "study_book_stats_reviews_total",
        ).forEach { forbidden ->
            assertFalse("StudyBookScreen.kt still contains $forbidden", screen.contains(forbidden))
        }

        val enKeys = stringKeys("values/strings_study_book.xml")
        val zhKeys = stringKeys("values-zh-rCN/strings_study_book.xml")
        assertEquals(enKeys, zhKeys)
        assertTrue(
            enKeys.containsAll(
                setOf(
                    "study_book_entry_title",
                    "study_book_title",
                    "study_book_privacy_body",
                    "study_book_favorite_add",
                    "study_book_favorite_added",
                    "study_book_favorite_already",
                    "study_book_favorite_merged",
                    "study_book_filter_title",
                    "study_book_filter_mastery_all",
                    "study_book_mastery_new",
                    "study_book_mastery_learning",
                    "study_book_mastery_mastered",
                    "study_book_mastery_section_title",
                    "study_book_mastery_section_hint",
                    "study_book_stats_total",
                    "study_book_stats_new",
                    "study_book_stats_learning",
                    "study_book_stats_mastered",
                    "study_book_recommendations_title",
                    "study_book_recommendations_subtitle",
                    "study_book_recommendation_reason_learning",
                    "study_book_recommendation_reason_new",
                    "study_book_feedback_action_mastery",
                    "study_book_feedback_hidden",
                    "study_book_action_show_question",
                    "study_book_selection_empty_error",
                    "study_book_selection_start_mock",
                    "study_book_storage_corrupted",
                    "study_book_action_reset_storage",
                ),
            ),
        )
        listOf(
            "study_book_review_section_title",
            "study_book_review_section_hint",
            "study_book_latest_review",
            "study_book_latest_review_none",
            "study_book_action_correct_latest_review",
            "study_book_action_undo_latest_review",
            "study_book_correction_title",
            "study_book_correction_body",
            "study_book_correction_current",
            "study_book_correction_undo_hint",
            "study_book_feedback_action_review",
            "study_book_feedback_action_corrected",
            "study_book_feedback_action_undone",
            "study_book_review_again",
            "study_book_review_hard",
            "study_book_review_good",
            "study_book_review_easy",
            "study_book_next_review",
            "study_book_next_review_due_now",
            "study_book_review_count",
            "study_book_filter_due",
            "study_book_stats_due",
            "study_book_stats_reviewed_today",
            "study_book_stats_reviews_total",
            "study_book_recommendation_reason_due",
        ).forEach { removedKey ->
            assertFalse("strings_study_book.xml still has $removedKey", removedKey in enKeys)
            assertFalse("zh strings_study_book.xml still has $removedKey", removedKey in zhKeys)
        }

        val referencedKeys = Regex("R\\.string\\.(study_book_[a-z0-9_]+)")
            .findAll(screen)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("Missing strings: ${referencedKeys - enKeys}", enKeys.containsAll(referencedKeys))
        assertFalse(Regex("[\\u4e00-\\u9fff]").containsMatchIn(screen))

        val otherSources = listOf(
            "SchemeBInterviewScreen.kt",
            "MockInterviewScreen.kt",
            "ScreenshotQaScreen.kt",
            "InterviewHistoryScreen.kt",
            "MainActivity.kt",
        ).joinToString("\n") { source(it) }
        val otherKeys = Regex("R\\.string\\.(study_book_[a-z0-9_]+)")
            .findAll(otherSources)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("Missing strings: ${otherKeys - enKeys}", enKeys.containsAll(otherKeys))
    }

    // STUDY-04 rework regression: changing mastery under an active mastery filter can remove the
    // card; the same concise "clear filters and show it" recovery remains, with no new review action.
    @Test
    fun study04_masteryFilterHidesCardAndClearFiltersRecovers() {
        val repo = InMemoryStudyBookRepository()
        var now = 1_000_000L
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })
        assertTrue(controller.addManual("Redis 持久化原理", "RDB 快照和 AOF 日志") is StudyAddOutcome.Added)
        assertEquals(
            listOf("q-1"),
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                mastery = StudyMastery.NEW,
            ).map { it.id },
        )

        now = 1_001_000L
        assertTrue(controller.setMastery("q-1", StudyMastery.LEARNING))
        assertTrue(
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                mastery = StudyMastery.NEW,
            ).isEmpty(),
        )
        assertEquals(
            listOf("q-1"),
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                mastery = StudyMastery.LEARNING,
            ).map { it.id },
        )
        // Clear filters (category=null, mastery=null) recovers the card immediately.
        assertEquals(
            listOf("q-1"),
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                category = null,
                mastery = null,
            ).map { it.id },
        )
        // Combined category + mastery filters hide and recover the same way.
        assertTrue(
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                category = StudyCategory.DATABASE,
                mastery = StudyMastery.LEARNING,
            ).isEmpty(),
        )
        assertEquals(
            listOf("q-1"),
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                category = StudyCategory.REDIS,
                mastery = null,
            ).map { it.id },
        )

        // The UI keeps only the hidden notice and the clear-filters action; no rating correction.
        val screen = source("StudyBookScreen.kt")
        val hiddenStart = screen.indexOf("study_book_feedback_hidden")
        assertTrue(hiddenStart > 0)
        val hiddenEnd = screen.indexOf("else if (actionText", hiddenStart)
        assertTrue(hiddenEnd > hiddenStart)
        val hiddenBlock = screen.substring(hiddenStart, hiddenEnd)
        assertTrue(hiddenBlock.contains("selectedCategoryWire = null"))
        assertTrue(hiddenBlock.contains("masteryFilter = \"all\""))
        assertTrue(hiddenBlock.contains("study_book_action_show_question"))
        assertFalse(hiddenBlock.contains("study_book_action_correct"))
        assertFalse(hiddenBlock.contains("reviewLogs"))
    }

    // STUDY-05/07 rework regression: recommendations, stats and filters follow mastery only;
    // legacy schedule fields and logs do not create due/review metrics or rating dependency.
    @Test
    fun study04_masteryChangesDriveRecommendationsStatsAndFiltersImmediately() {
        val repo = InMemoryStudyBookRepository()
        var now = 10_000L
        var id = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-${++id}" })
        assertTrue(controller.addManual("Redis 持久化原理") is StudyAddOutcome.Added)
        assertTrue(controller.addManual("MySQL 事务隔离级别") is StudyAddOutcome.Added)

        var recommendations = controller.recommendations(limit = 5)
        assertEquals(listOf("q-1", "q-2"), recommendations.map { it.question.id })
        assertEquals(
            listOf(StudyRecommendationReason.NEW, StudyRecommendationReason.NEW),
            recommendations.map { it.reason },
        )

        now = 11_000L
        assertTrue(controller.setMastery("q-1", StudyMastery.LEARNING))
        recommendations = controller.recommendations(limit = 5)
        assertEquals(listOf("q-1", "q-2"), recommendations.map { it.question.id })
        assertEquals(
            listOf(StudyRecommendationReason.LEARNING, StudyRecommendationReason.NEW),
            recommendations.map { it.reason },
        )
        assertEquals(listOf("q-1"), StudyBookPolicy.filterQuestions(
            controller.state.value.questions,
            mastery = StudyMastery.LEARNING,
        ).map { it.id })
        assertEquals(listOf("q-2"), StudyBookPolicy.filterQuestions(
            controller.state.value.questions,
            mastery = StudyMastery.NEW,
        ).map { it.id })

        now = 12_000L
        assertTrue(controller.setMastery("q-1", StudyMastery.MASTERED))
        recommendations = controller.recommendations(limit = 5)
        assertEquals(listOf("q-2"), recommendations.map { it.question.id })
        assertEquals(StudyRecommendationReason.NEW, recommendations.single().reason)
        var stats = controller.stats()
        assertEquals(2, stats.total)
        assertEquals(1, stats.newCount)
        assertEquals(0, stats.learningCount)
        assertEquals(1, stats.masteredCount)

        now = 13_000L
        assertTrue(controller.setMastery("q-2", StudyMastery.MASTERED))
        assertTrue(controller.recommendations(limit = 5).isEmpty())
        stats = controller.stats()
        assertEquals(2, stats.total)
        assertEquals(0, stats.newCount)
        assertEquals(0, stats.learningCount)
        assertEquals(2, stats.masteredCount)
        assertTrue(controller.state.value.reviewLogs.isEmpty())
    }

    // STUDY-05: daily recommendations prioritize learning then new by mastery, with empty fallback.
    @Test
    fun study05_dailyRecommendationsPrioritizeLearningThenNewAndHandleEmpty() {
        val now = 10_000L
        val new1 = studyQuestion(
            id = "new1",
            question = "New question one",
            mastery = StudyMastery.NEW,
            nextReviewAt = 0L,
            reviewCount = 0,
            createdAt = 30L,
        )
        val new2 = studyQuestion(
            id = "new2",
            question = "New question two",
            mastery = StudyMastery.NEW,
            // Legacy schedule in the past must not promote a NEW question into a due reason.
            nextReviewAt = now - 10_000L,
            reviewCount = 2,
            createdAt = 10L,
        )
        val learning1 = studyQuestion(
            id = "learning1",
            question = "Learning question one",
            mastery = StudyMastery.LEARNING,
            nextReviewAt = now + day,
            reviewCount = 1,
            updatedAt = 50L,
        )
        val learning2 = studyQuestion(
            id = "learning2",
            question = "Learning question two",
            mastery = StudyMastery.LEARNING,
            nextReviewAt = 0L,
            reviewCount = 0,
            updatedAt = 20L,
        )
        val mastered = studyQuestion(
            id = "mastered",
            question = "Mastered question",
            mastery = StudyMastery.MASTERED,
            nextReviewAt = now - 100L,
            reviewCount = 5,
        )
        val legacyLogs = listOf(
            StudyReviewLog(
                id = "legacy-log",
                questionId = "learning1",
                reviewedAt = now - 500L,
                rating = StudyReviewRating.GOOD,
                nextReviewAt = now + day,
                masteryBefore = StudyMastery.NEW,
                masteryAfter = StudyMastery.LEARNING,
            ),
        )
        val snapshot = StudyBookSnapshot(
            questions = listOf(new1, mastered, learning1, new2, learning2),
            reviewLogs = legacyLogs,
        )

        val recommendations = StudyBookPolicy.dailyRecommendations(snapshot, limit = 5)
        assertEquals(listOf("learning2", "learning1", "new2", "new1"), recommendations.map { it.question.id })
        assertEquals(
            listOf(
                StudyRecommendationReason.LEARNING,
                StudyRecommendationReason.LEARNING,
                StudyRecommendationReason.NEW,
                StudyRecommendationReason.NEW,
            ),
            recommendations.map { it.reason },
        )
        assertEquals(
            listOf("learning2", "learning1"),
            StudyBookPolicy.dailyRecommendations(snapshot, limit = 2).map { it.question.id },
        )
        assertEquals(
            listOf("learning2"),
            StudyBookPolicy.dailyRecommendations(snapshot, limit = 1).map { it.question.id },
        )
        assertTrue(StudyBookPolicy.dailyRecommendations(snapshot, limit = 0).isEmpty())
        assertTrue(StudyBookPolicy.dailyRecommendations(StudyBookSnapshot(), limit = 5).isEmpty())
        assertTrue(
            StudyBookPolicy.dailyRecommendations(
                StudyBookSnapshot(questions = listOf(mastered)),
                limit = 5,
            ).isEmpty(),
        )

        // Controller recommendation works on empty state without throwing.
        val emptyController = StudyBookController(InMemoryStudyBookRepository(), clock = { now })
        assertTrue(emptyController.recommendations(limit = 5).isEmpty())
        assertEquals(StudyStats(), emptyController.stats())
    }

    // STUDY-04/06 rework regression: changing mastery preserves all legacy schedule fields and
    // existing review logs exactly, and those logs never affect mastery-only stats.
    @Test
    fun study06_masteryChangePreservesLegacyReviewLogsAndFields() {
        val legacyQuestion = StudyQuestion(
            id = "legacy-1",
            question = "Legacy Redis question",
            answer = "RDB",
            category = StudyCategory.REDIS,
            categoryManual = true,
            mastery = StudyMastery.NEW,
            sources = listOf(
                StudyQuestionSource(
                    type = StudySourceType.LIVE,
                    sourceId = "live-1",
                    title = "Live interview",
                    questionSnapshot = "Legacy Redis question?",
                    answerSnapshot = "RDB",
                    capturedAt = 1_000L,
                ),
            ),
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastReviewedAt = 2_000L,
            nextReviewAt = 86_402_000L,
            reviewCount = 2,
            consecutiveGood = 1,
        )
        val legacyLogs = listOf(
            StudyReviewLog(
                id = "legacy-log-1",
                questionId = "legacy-1",
                reviewedAt = 1_500L,
                rating = StudyReviewRating.GOOD,
                nextReviewAt = 2_000L,
                masteryBefore = StudyMastery.NEW,
                masteryAfter = StudyMastery.LEARNING,
            ),
            StudyReviewLog(
                id = "legacy-log-2",
                questionId = "legacy-1",
                reviewedAt = 2_000L,
                rating = StudyReviewRating.AGAIN,
                nextReviewAt = 86_402_000L,
                masteryBefore = StudyMastery.LEARNING,
                masteryAfter = StudyMastery.LEARNING,
                consecutiveGoodBefore = 1,
                nextReviewAtBefore = 2_000L,
                lastReviewedAtBefore = 1_500L,
                reviewCountBefore = 1,
            ),
        )
        val initial = StudyBookSnapshot(questions = listOf(legacyQuestion), reviewLogs = legacyLogs)
        val repo = InMemoryStudyBookRepository(initial)
        var now = 3_000L
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "new-id" })
        assertEquals(initial, controller.state.value.toSnapshot())

        now = 3_100L
        assertTrue(controller.setMastery("legacy-1", StudyMastery.LEARNING))
        val afterLearning = controller.state.value.questions.single()
        assertEquals(StudyMastery.LEARNING, afterLearning.mastery)
        assertEquals(3_100L, afterLearning.updatedAt)
        assertEquals(2_000L, afterLearning.lastReviewedAt)
        assertEquals(86_402_000L, afterLearning.nextReviewAt)
        assertEquals(2, afterLearning.reviewCount)
        assertEquals(1, afterLearning.consecutiveGood)
        assertEquals(legacyLogs, controller.state.value.reviewLogs)
        assertEquals(legacyQuestion.sources, afterLearning.sources)
        assertEquals("RDB", afterLearning.answer)
        assertEquals(StudyCategory.REDIS, afterLearning.category)
        assertEquals(1, repo.saveCalls)

        now = 3_200L
        assertTrue(controller.setMastery("legacy-1", StudyMastery.MASTERED))
        val afterMastered = controller.state.value.questions.single()
        assertEquals(StudyMastery.MASTERED, afterMastered.mastery)
        assertEquals(86_402_000L, afterMastered.nextReviewAt)
        assertEquals(2, afterMastered.reviewCount)
        assertEquals(1, afterMastered.consecutiveGood)
        assertEquals(legacyLogs, controller.state.value.reviewLogs)
        assertEquals(legacyLogs, repo.snapshot.reviewLogs)
        assertEquals(2, repo.saveCalls)

        val stats = controller.stats()
        assertEquals(1, stats.total)
        assertEquals(0, stats.newCount)
        assertEquals(0, stats.learningCount)
        assertEquals(1, stats.masteredCount)
        assertEquals(mapOf(StudyCategory.REDIS to 1), stats.categoryCounts)
    }

    // Legacy compatibility: schemaVersion 1 JSON with old questions and review logs loads without
    // data loss, supports mastery-only edits and saves, and survives a restart unchanged.
    @Test
    fun study06_legacySchemaV1DataLoadsAndSurvivesMasteryEditsAndRestart() {
        val directory = File(System.getProperty("java.io.tmpdir"), "study-book-legacy-${UUID.randomUUID()}")
        try {
            val store = StudyBookStore(directory)
            val legacyJson = """
                {
                  "schemaVersion": 1,
                  "questions": [
                    {
                      "id": "legacy-1",
                      "question": "Legacy Redis question",
                      "answer": "RDB",
                      "category": "redis",
                      "categoryManual": true,
                      "mastery": "learning",
                      "sources": [
                        {
                          "type": "live",
                          "sourceId": "live-1",
                          "title": "Live interview",
                          "questionSnapshot": "Legacy Redis question?",
                          "answerSnapshot": "RDB",
                          "capturedAt": 1000
                        }
                      ],
                      "createdAt": 1000,
                      "updatedAt": 2000,
                      "lastReviewedAt": 2000,
                      "nextReviewAt": 86402000,
                      "reviewCount": 2,
                      "consecutiveGood": 1
                    }
                  ],
                  "reviewLogs": [
                    {
                      "id": "legacy-log-1",
                      "questionId": "legacy-1",
                      "reviewedAt": 1500,
                      "rating": "good",
                      "nextReviewAt": 2000,
                      "masteryBefore": "new",
                      "masteryAfter": "learning"
                    },
                    {
                      "id": "legacy-log-2",
                      "questionId": "legacy-1",
                      "reviewedAt": 2000,
                      "rating": "again",
                      "nextReviewAt": 86402000,
                      "masteryBefore": "learning",
                      "masteryAfter": "learning",
                      "consecutiveGoodBefore": 1,
                      "nextReviewAtBefore": 2000,
                      "lastReviewedAtBefore": 1500,
                      "reviewCountBefore": 1
                    }
                  ]
                }
            """.trimIndent()
            val primary = File(directory, "study_book.json")
            directory.mkdirs()
            primary.writeText(legacyJson)

            var now = 3_000L
            val controller = StudyBookController(store, clock = { now }, idFactory = { "new-id" })
            val loaded = controller.state.value.questions.single()
            assertEquals("legacy-1", loaded.id)
            assertEquals("Legacy Redis question", loaded.question)
            assertEquals("RDB", loaded.answer)
            assertEquals(StudyCategory.REDIS, loaded.category)
            assertTrue(loaded.categoryManual)
            assertEquals(StudyMastery.LEARNING, loaded.mastery)
            assertEquals(1, loaded.sources.size)
            assertEquals("live-1", loaded.sources.single().sourceId)
            assertEquals("Live interview", loaded.sources.single().title)
            assertEquals(1_000L, loaded.createdAt)
            assertEquals(2_000L, loaded.updatedAt)
            assertEquals(2_000L, loaded.lastReviewedAt)
            assertEquals(86_402_000L, loaded.nextReviewAt)
            assertEquals(2, loaded.reviewCount)
            assertEquals(1, loaded.consecutiveGood)
            val loadedLogs = controller.state.value.reviewLogs
            assertEquals(2, loadedLogs.size)
            assertEquals(StudyReviewRating.GOOD, loadedLogs[0].rating)
            assertNull(loadedLogs[0].consecutiveGoodBefore)
            assertNull(loadedLogs[0].nextReviewAtBefore)
            assertNull(loadedLogs[0].lastReviewedAtBefore)
            assertNull(loadedLogs[0].reviewCountBefore)
            assertEquals(StudyReviewRating.AGAIN, loadedLogs[1].rating)
            assertEquals(1, loadedLogs[1].consecutiveGoodBefore)
            assertEquals(2_000L, loadedLogs[1].nextReviewAtBefore)
            assertEquals(1_500L, loadedLogs[1].lastReviewedAtBefore)
            assertEquals(1, loadedLogs[1].reviewCountBefore)

            // Mastery-only edit plus a new question must not clear or rewrite old logs/schedule data.
            now = 3_100L
            assertTrue(controller.setMastery("legacy-1", StudyMastery.MASTERED))
            assertTrue(controller.addManual("Kafka 消息顺序", "同一分区内有序") is StudyAddOutcome.Added)
            assertEquals(2, controller.state.value.questions.size)
            assertEquals(loadedLogs, controller.state.value.reviewLogs)

            val restarted = StudyBookController(store, clock = { now })
            val restoredLegacy = restarted.state.value.questions.first { it.id == "legacy-1" }
            assertEquals(StudyMastery.MASTERED, restoredLegacy.mastery)
            assertEquals(3_100L, restoredLegacy.updatedAt)
            assertEquals(2_000L, restoredLegacy.lastReviewedAt)
            assertEquals(86_402_000L, restoredLegacy.nextReviewAt)
            assertEquals(2, restoredLegacy.reviewCount)
            assertEquals(1, restoredLegacy.consecutiveGood)
            assertEquals("RDB", restoredLegacy.answer)
            assertEquals(loaded.sources, restoredLegacy.sources)
            assertEquals(loadedLogs, restarted.state.value.reviewLogs)
            assertEquals(2, restarted.state.value.questions.size)
            val stats = restarted.stats()
            assertEquals(2, stats.total)
            assertEquals(1, stats.masteredCount)
            assertEquals(1, stats.newCount)

            // On-disk JSON stays schemaVersion 1 and still carries every legacy log entry.
            val rawAfter = primary.readText()
            assertTrue(rawAfter.contains("\"schemaVersion\":1"))
            assertTrue(rawAfter.contains("\"legacy-log-1\""))
            assertTrue(rawAfter.contains("\"legacy-log-2\""))
            val decoded = StudyBookCodec.decode(rawAfter) as StudyBookLoadResult.Loaded
            assertEquals(loadedLogs, decoded.snapshot.reviewLogs)
            assertEquals(StudyMastery.MASTERED, decoded.snapshot.questions.first { it.id == "legacy-1" }.mastery)
        } finally {
            directory.deleteRecursively()
        }
    }

    // STUDY-07: statistics stay consistent with actual mastery records and category totals.
    @Test
    fun study07_statisticsMatchActualMasteryRecords() {
        val q1 = studyQuestion(
            id = "q1",
            question = "Redis question",
            category = StudyCategory.REDIS,
            mastery = StudyMastery.LEARNING,
            nextReviewAt = 1_000L,
            reviewCount = 2,
        )
        val q2 = studyQuestion(
            id = "q2",
            question = "MySQL question",
            category = StudyCategory.DATABASE,
            mastery = StudyMastery.MASTERED,
            nextReviewAt = 5_000L,
            reviewCount = 1,
        )
        val q3 = studyQuestion(
            id = "q3",
            question = "Android question",
            category = StudyCategory.ANDROID,
            mastery = StudyMastery.NEW,
            nextReviewAt = 0L,
            reviewCount = 0,
        )
        // Legacy logs remain stored but mastery-only stats do not report due/review metrics.
        val legacyLogs = listOf(
            StudyReviewLog("r1", "q1", 1_000L, StudyReviewRating.GOOD, 1_100L, StudyMastery.NEW, StudyMastery.LEARNING),
            StudyReviewLog("r2", "q2", 1_200L, StudyReviewRating.EASY, 5_000L, StudyMastery.LEARNING, StudyMastery.MASTERED),
        )
        val snapshot = StudyBookSnapshot(questions = listOf(q1, q2, q3), reviewLogs = legacyLogs)
        val stats = StudyBookPolicy.stats(snapshot)
        assertEquals(3, stats.total)
        assertEquals(1, stats.newCount)
        assertEquals(1, stats.learningCount)
        assertEquals(1, stats.masteredCount)
        assertEquals(
            mapOf(StudyCategory.REDIS to 1, StudyCategory.DATABASE to 1, StudyCategory.ANDROID to 1),
            stats.categoryCounts,
        )
        assertEquals(stats.total, stats.categoryCounts.values.sum())
        assertEquals(stats.total, stats.newCount + stats.learningCount + stats.masteredCount)

        // Controller stats reflect actual mastery actions immediately.
        val repo = InMemoryStudyBookRepository()
        var now = 2_000L
        var controllerId = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "c-${controllerId++}" })
        controller.addManual("Redis 缓存问题")
        controller.addManual("MySQL 事务问题")
        controller.addManual("Android 生命周期问题")
        now = 2_100L
        assertTrue(controller.setMastery("c-0", StudyMastery.MASTERED))
        assertTrue(controller.setMastery("c-1", StudyMastery.LEARNING))
        assertTrue(controller.setMastery("c-2", StudyMastery.LEARNING))
        var liveStats = controller.stats()
        assertEquals(3, liveStats.total)
        assertEquals(0, liveStats.newCount)
        assertEquals(2, liveStats.learningCount)
        assertEquals(1, liveStats.masteredCount)
        assertEquals(liveStats.total, liveStats.categoryCounts.values.sum())

        now = 2_200L
        assertTrue(controller.setMastery("c-0", StudyMastery.NEW))
        liveStats = controller.stats()
        assertEquals(1, liveStats.newCount)
        assertEquals(2, liveStats.learningCount)
        assertEquals(0, liveStats.masteredCount)

        assertTrue(controller.deleteQuestion("c-0"))
        val afterDelete = controller.stats()
        assertEquals(2, afterDelete.total)
        assertEquals(0, afterDelete.newCount)
        assertEquals(2, afterDelete.learningCount)
        assertEquals(0, afterDelete.masteredCount)
        assertEquals(afterDelete.total, afterDelete.categoryCounts.values.sum())
    }

    // STUDY-08: selected questions reuse the existing mock interview flow with validation and state passing.
    @Test
    fun study08_selectionValidatesAndStartsExistingMockInterviewFlow() {
        val now = 50_000L
        val repo = InMemoryStudyBookRepository()
        var idCounter = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "id-${idCounter++}" })
        controller.addManual("How does Android Binder work?")
        controller.addManual("Tell me about a project challenge you solved.")
        controller.addManual("How do you handle conflict with a teammate?")
        val questions = controller.state.value.questions
        assertEquals(3, questions.size)

        // Selection validation: empty, stale/unknown, duplicate ids.
        assertTrue(StudyBookPolicy.selectForMockInterview(questions, emptyList()).isEmpty())
        assertTrue(StudyBookPolicy.selectForMockInterview(questions, listOf("missing")).isEmpty())
        val deduped = StudyBookPolicy.selectForMockInterview(
            questions,
            listOf(questions[0].id, questions[0].id, questions[1].id, "missing"),
        )
        assertEquals(listOf(questions[0].id, questions[1].id), deduped.map { it.id })

        // Cap at 60 selected questions.
        val many = (1..65).map { studyQuestion(id = "m$it", question = "Question $it") }
        val capped = StudyBookPolicy.selectForMockInterview(many, many.map { it.id })
        assertEquals(StudyBookPolicy.MAX_MOCK_QUESTIONS, capped.size)

        val existing = MockInterviewSession(
            id = "old-session",
            settings = MockInterviewSettings(role = "Android Engineer", questionCount = 5, ttsEnabled = false, fullVoiceMode = false),
            stage = MockInterviewStage.REPORT,
            questions = listOf(MockInterviewQuestion("old", "Old question", "technical")),
            answers = mapOf("old" to "old answer"),
            updatedAt = 1L,
        )
        val store = InMemoryMockInterviewStore(listOf(existing))
        val viewModel = MockInterviewViewModel(
            application = Application(),
            storeOverride = store,
            postMainOverride = { it() },
        )
        assertEquals("old-session", viewModel.state.value.sessionId)
        assertEquals(MockInterviewUiStage.REPORT, viewModel.state.value.stage)

        // Empty selection is rejected and never replaces the existing session.
        assertEquals(StudyMockStartOutcome.EmptySelection, viewModel.startFromStudyQuestions(emptyList()))
        assertEquals("old-session", viewModel.state.value.sessionId)
        assertEquals(MockInterviewUiStage.REPORT, viewModel.state.value.stage)
        assertTrue(store.saved.isEmpty())

        // Stale selection handled by the entry callback yields no questions to start.
        val staleSelection = StudyBookPolicy.selectForMockInterview(questions, listOf("gone"))
        assertTrue(staleSelection.isEmpty())
        assertEquals(StudyMockStartOutcome.EmptySelection, viewModel.startFromStudyQuestions(staleSelection))
        assertEquals("old-session", viewModel.state.value.sessionId)

        // Blank question is rejected before replacing session.
        val blank = studyQuestion(id = "blank", question = "   ")
        assertEquals(StudyMockStartOutcome.NoMatchingQuestions, viewModel.startFromStudyQuestions(listOf(blank)))
        assertEquals("old-session", viewModel.state.value.sessionId)
        assertTrue(store.saved.isEmpty())

        // Valid selection starts the existing mock-interview answering stage and persists it.
        val projectQuestion = questions[1].copy(category = StudyCategory.PROJECT)
        val selected = listOf(questions[0], projectQuestion, questions[2])
        val outcome = viewModel.startFromStudyQuestions(selected)
        assertEquals(StudyMockStartOutcome.Started(3), outcome)
        val state = viewModel.state.value
        assertNotEquals("old-session", state.sessionId)
        assertEquals(MockInterviewUiStage.ANSWERING, state.stage)
        assertEquals(MockInterviewTab.PRACTICE, state.activeTab)
        assertEquals(0, state.currentQuestionIndex)
        assertEquals(3, state.questions.size)
        assertEquals(selected.map { it.question }, state.questions.map { it.text })
        assertTrue(state.questions.all { it.source == MOCK_INTERVIEW_SOURCE_STUDY_BOOK })
        assertEquals(MockInterviewQuestionCategory.TECHNICAL, state.questions[0].category)
        assertEquals(MockInterviewQuestionCategory.BEHAVIORAL, state.questions[1].category)
        assertEquals(MockInterviewQuestionCategory.GENERAL, state.questions[2].category)
        val idPattern = Regex("[A-Za-z0-9_-]{1,40}")
        assertTrue(state.questions.all { idPattern.matches(it.id) })
        assertEquals(state.questions.size, state.questions.map { it.id }.toSet().size)
        assertTrue(state.questions.all { it.parentQuestionId == null })

        val persisted = store.saved.last()
        assertEquals(state.sessionId, persisted.id)
        assertEquals(MockInterviewStage.ANSWERING, persisted.stage)
        assertEquals(3, persisted.questions.size)
        assertTrue(persisted.questions.all { it.source == MOCK_INTERVIEW_SOURCE_STUDY_BOOK })
        assertEquals("Android Engineer", persisted.settings.role)
        assertTrue(persisted.answers.isEmpty())
        assertNull(persisted.report)

        // Existing mock-interview serialization accepts and round-trips the new source.
        assertTrue(MOCK_INTERVIEW_SOURCE_STUDY_BOOK in MOCK_INTERVIEW_SOURCES)
        val decoded = MockInterviewSessionCodec.decode(MockInterviewSessionCodec.encode(persisted))
        assertEquals(MockInterviewStage.ANSWERING, decoded.stage)
        assertEquals(persisted.questions.map { it.text }, decoded.questions.map { it.text })
        assertTrue(decoded.questions.all { it.source == MOCK_INTERVIEW_SOURCE_STUDY_BOOK })
        assertTrue(decoded.questions.all { it.category in setOf("technical", "behavioral", "general") })
        assertTrue(idPattern.matches(decoded.questions.first().id))

        // 65 selected questions are capped to 60 with valid unique ids and source.
        val cappedOutcome = viewModel.startFromStudyQuestions(many)
        assertEquals(StudyMockStartOutcome.Started(60), cappedOutcome)
        assertEquals(60, viewModel.state.value.questions.size)
        assertEquals(60, viewModel.state.value.questions.map { it.id }.toSet().size)
        assertTrue(viewModel.state.value.questions.all { idPattern.matches(it.id) })
        assertTrue(viewModel.state.value.questions.all { it.source == MOCK_INTERVIEW_SOURCE_STUDY_BOOK })
    }

    // Persistence: failure never overwrites previous data; corrupted storage fails closed until reset.
    @Test
    fun persistenceFailureAndCorruptionNeverOverwritePreviousData() {
        val repo = InMemoryStudyBookRepository()
        var now = 100L
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })
        assertTrue(controller.addManual("Android Handler 原理") is StudyAddOutcome.Added)
        val before = controller.state.value.questions
        assertEquals(1, repo.saveCalls)

        repo.failSave = true
        val failedAdd = controller.addManual("Redis 持久化原理")
        assertEquals(StudyAddOutcome.Rejected("storage_failed"), failedAdd)
        assertEquals(before, controller.state.value.questions)
        assertEquals(1, repo.snapshot.questions.size)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_save_failed"))

        assertFalse(controller.setMastery("q-1", StudyMastery.MASTERED))
        assertEquals(before, controller.state.value.questions)
        assertEquals(StudyMastery.NEW, repo.snapshot.questions.single().mastery)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_save_failed"))

        assertFalse(controller.updateCategory("q-1", StudyCategory.DATABASE))
        assertFalse(controller.deleteQuestion("q-1"))
        assertEquals(before, controller.state.value.questions)
        assertEquals(1, repo.snapshot.questions.size)

        // Corrupted storage: controller reports corruption and refuses writes, leaving the store untouched.
        repo.failSave = false
        val corruptedRepo = InMemoryStudyBookRepository()
        corruptedRepo.failLoad = true
        val corrupted = StudyBookController(corruptedRepo, clock = { now }, idFactory = { "q-2" })
        assertTrue(corrupted.state.value.storageCorrupted)
        assertTrue(corrupted.state.value.lastError.orEmpty().startsWith("study_book_load_failed"))
        assertEquals(StudyAddOutcome.Rejected("storage_failed"), corrupted.addManual("New question"))
        assertFalse(corrupted.setMastery("missing", StudyMastery.LEARNING))
        assertFalse(corrupted.updateCategory("missing", StudyCategory.REDIS))
        assertFalse(corrupted.deleteQuestion("missing"))
        assertTrue(corrupted.state.value.questions.isEmpty())
        assertEquals(0, corruptedRepo.saveCalls)
        assertEquals(StudyBookSnapshot(), corruptedRepo.snapshot)

        // Explicit reset clears corruption and allows saving again.
        corrupted.resetStorage()
        assertEquals(1, corruptedRepo.resetCalls)
        assertFalse(corrupted.state.value.storageCorrupted)
        assertTrue(corrupted.state.value.lastError == null)
        assertTrue(corrupted.addManual("Android 生命周期") is StudyAddOutcome.Added)
        assertEquals(1, corrupted.state.value.questions.size)
    }

    @Test
    fun storeWritesAtomicallyFallsBackToBackupAndNeverOverwritesGoodData() {
        val directory = File(System.getProperty("java.io.tmpdir"), "study-book-store-${UUID.randomUUID()}")
        try {
            val store = StudyBookStore(directory)
            assertEquals(StudyBookSnapshot(), (store.load() as StudyBookLoadResult.Loaded).snapshot)

            val q1 = studyQuestion(id = "q1", question = "Question one", answer = "Answer one")
            val q2 = studyQuestion(id = "q2", question = "Question two", answer = "Answer two")
            val q3 = studyQuestion(id = "q3", question = "Question three", answer = "Answer three")
            val s1 = StudyBookSnapshot(
                questions = listOf(q1),
                reviewLogs = listOf(
                    StudyReviewLog("r1", "q1", 100L, StudyReviewRating.GOOD, 200L, StudyMastery.NEW, StudyMastery.LEARNING),
                ),
            )
            val s2 = s1.copy(questions = listOf(q1, q2))
            store.save(s1)
            assertEquals(s1, (store.load() as StudyBookLoadResult.Loaded).snapshot)
            store.save(s2)
            assertEquals(s2, (store.load() as StudyBookLoadResult.Loaded).snapshot)

            val primary = File(directory, "study_book.json")
            val backup = File(directory, "study_book.json.bak")
            assertTrue(primary.isFile)
            assertTrue(backup.isFile)
            assertEquals(s1, (StudyBookCodec.decode(backup.readText()) as StudyBookLoadResult.Loaded).snapshot)

            // Corrupt primary falls back to the last known-good backup.
            primary.writeText("{broken json")
            assertEquals(s1, (store.load() as StudyBookLoadResult.Loaded).snapshot)

            // Saving after a corrupted primary keeps the good backup instead of rotating corruption into it.
            val s3 = s2.copy(questions = listOf(q1, q2, q3))
            store.save(s3)
            assertEquals(s3, (store.load() as StudyBookLoadResult.Loaded).snapshot)
            assertEquals(s1, (StudyBookCodec.decode(backup.readText()) as StudyBookLoadResult.Loaded).snapshot)

            // Failing writer leaves primary, backup and load result untouched and cleans up temp files.
            val failingWriter = StudyBookStore(directory) { _, _ -> throw IOException("disk full") }
            val s4 = s3.copy(questions = listOf(q1, q2, q3, studyQuestion(id = "q4", question = "Question four")))
            try {
                failingWriter.save(s4)
                fail("expected save failure")
            } catch (_: IOException) {
                // expected
            }
            assertEquals(s3, (store.load() as StudyBookLoadResult.Loaded).snapshot)
            assertEquals(s3, (StudyBookCodec.decode(primary.readText()) as StudyBookLoadResult.Loaded).snapshot)
            assertEquals(s1, (StudyBookCodec.decode(backup.readText()) as StudyBookLoadResult.Loaded).snapshot)
            assertFalse(File(directory, "study_book.json.tmp").exists())

            // Both files corrupted: fail closed with Corrupted.
            primary.writeText("not-json")
            backup.writeText("not-json")
            assertTrue(store.load() is StudyBookLoadResult.Corrupted)

            // Reset removes primary, backup and temp files and returns to an empty store.
            store.resetStorage()
            assertEquals(StudyBookSnapshot(), (store.load() as StudyBookLoadResult.Loaded).snapshot)
            assertFalse(primary.exists())
            assertFalse(backup.exists())
            assertFalse(File(directory, "study_book.json.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun codecRejectsMalformedOrDuplicateDataAndRoundTripsSources() {
        val source = StudyQuestionSource(
            type = StudySourceType.MOCK,
            sourceId = "session:q1",
            title = "Mock interview",
            questionSnapshot = "Question?",
            answerSnapshot = "Answer",
            capturedAt = 123L,
        )
        val question = StudyQuestion(
            id = "q1",
            question = "Question?",
            answer = "Answer",
            category = StudyCategory.REDIS,
            categoryManual = true,
            mastery = StudyMastery.LEARNING,
            sources = listOf(source),
            createdAt = 10L,
            updatedAt = 20L,
            lastReviewedAt = 30L,
            nextReviewAt = 40L,
            reviewCount = 2,
            consecutiveGood = 1,
        )
        val snapshot = StudyBookSnapshot(
            questions = listOf(question),
            reviewLogs = listOf(
                StudyReviewLog(
                    id = "r1",
                    questionId = "q1",
                    reviewedAt = 30L,
                    rating = StudyReviewRating.HARD,
                    nextReviewAt = 40L,
                    masteryBefore = StudyMastery.NEW,
                    masteryAfter = StudyMastery.LEARNING,
                    consecutiveGoodBefore = 0,
                    nextReviewAtBefore = 10L,
                    lastReviewedAtBefore = null,
                    reviewCountBefore = 1,
                ),
            ),
        )
        val encoded = StudyBookCodec.encode(snapshot)
        assertTrue(encoded.contains("\"schemaVersion\":1"))
        assertTrue(encoded.contains("\"consecutiveGoodBefore\":0"))
        assertTrue(encoded.contains("\"nextReviewAtBefore\":10"))
        assertTrue(encoded.contains("\"reviewCountBefore\":1"))
        assertEquals(snapshot, (StudyBookCodec.decode(encoded) as StudyBookLoadResult.Loaded).snapshot)
        assertTrue(StudyBookCodec.decode("[]") is StudyBookLoadResult.Corrupted)
        assertTrue(StudyBookCodec.decode("{}") is StudyBookLoadResult.Corrupted)
        assertTrue(StudyBookCodec.decode("{\"questions\":[{}]}") is StudyBookLoadResult.Corrupted)
        val duplicate = "{\"questions\":[{\"id\":\"q1\",\"question\":\"A\"},{\"id\":\"q1\",\"question\":\"B\"}]}"
        assertTrue(StudyBookCodec.decode(duplicate) is StudyBookLoadResult.Corrupted)
    }

    @Test
    fun studyBookStringsAndReadmesAreBilingualAndDocumentMasteryOnlyV0014() {
        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf(
            "错题本",
            "v0.0.14",
            "STUDY-01",
            "AI-97",
            "本机",
            "模拟面试",
            "截图问答",
            "历史",
            "隐私",
            "限制",
            "掌握度",
            "清除筛选",
            "旧版本",
            "学习记录",
        ).forEach { marker ->
            assertTrue("README.md missing $marker", zhReadme.contains(marker))
        }
        listOf(
            "Wrong-Question Book",
            "v0.0.14",
            "STUDY-01",
            "AI-97",
            "local",
            "mock interview",
            "Screenshot Q&A",
            "History",
            "Privacy",
            "Limitations",
            "mastery",
            "Clear filters",
            "legacy",
            "study records",
        ).forEach { marker ->
            assertTrue("README.en.md missing $marker", enReadme.contains(marker))
        }
        listOf(
            "更正最近评分",
            "撤销最近复习",
            "仅看今日到期",
            "复习评分（更新下次复习）",
            "忘记了",
        ).forEach { removed ->
            assertFalse("README.md still advertises $removed", zhReadme.contains(removed))
        }
        listOf(
            "Correct latest rating",
            "Undo latest review",
            "Due only",
            "Review rating (updates next review)",
            "Forgot",
        ).forEach { removed ->
            assertFalse("README.en.md still advertises $removed", enReadme.contains(removed))
        }
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }?.readText() ?: error("build.gradle.kts not found")
        assertTrue(gradle.contains("versionCode = 42"))
        assertTrue(gradle.contains("versionName = \"0.0.14\""))
    }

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
}
