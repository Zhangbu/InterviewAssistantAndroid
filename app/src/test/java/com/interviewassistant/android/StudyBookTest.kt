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
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.TimeZone
import java.util.UUID

class StudyBookTest {
    private val day = StudyBookPolicy.DAY_MS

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

    // STUDY-02: classify by technical direction and filter.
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
        val due = StudyBookPolicy.filterQuestions(
            controller.state.value.questions,
            dueOnly = true,
            now = 200L,
        )
        assertEquals(listOf(redis.id), due.map { it.id })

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

    // STUDY-04: record mastery and restore after restart.
    @Test
    fun study04_masteryAndReviewRecordsRestoreAfterRestart() {
        val directory = File(System.getProperty("java.io.tmpdir"), "study-book-restart-${UUID.randomUUID()}")
        try {
            val store = StudyBookStore(directory)
            var now = 5_000L
            val first = StudyBookController(store, clock = { now }, idFactory = { "q-1" })
            val added = first.addManual("How does Android ViewModel survive configuration changes?", "ViewModelStore")
            assertTrue(added is StudyAddOutcome.Added)
            assertTrue(first.setMastery("q-1", StudyMastery.LEARNING))
            val reviewed = first.review("q-1", StudyReviewRating.GOOD)
            assertNotNull(reviewed)
            assertEquals(StudyMastery.LEARNING, reviewed!!.mastery)
            assertEquals(now + day, reviewed.nextReviewAt)
            assertEquals(1, reviewed.reviewCount)
            assertEquals(now, reviewed.lastReviewedAt)

            // Restart: a brand new controller reading the same app-private store.
            val restarted = StudyBookController(store, clock = { now })
            val restored = restarted.state.value.questions.single()
            assertEquals("q-1", restored.id)
            assertEquals("How does Android ViewModel survive configuration changes?", restored.question)
            assertEquals("ViewModelStore", restored.answer)
            assertEquals(StudyCategory.ANDROID, restored.category)
            assertEquals(StudyMastery.LEARNING, restored.mastery)
            assertEquals(now + day, restored.nextReviewAt)
            assertEquals(now, restored.lastReviewedAt)
            assertEquals(1, restored.reviewCount)
            assertEquals(1, restored.consecutiveGood)
            assertEquals(1, restarted.state.value.reviewLogs.size)
            assertEquals(StudyReviewRating.GOOD, restarted.state.value.reviewLogs.single().rating)

            // Manual mastery override persists without rewriting the review schedule or streak.
            now = 6_000L
            assertTrue(restarted.setMastery("q-1", StudyMastery.MASTERED))
            val restartedAgain = StudyBookController(store, clock = { now })
            val mastered = restartedAgain.state.value.questions.single()
            assertEquals(StudyMastery.MASTERED, mastered.mastery)
            assertEquals(5_000L + day, mastered.nextReviewAt)
            assertEquals(5_000L, mastered.lastReviewedAt)
            assertEquals(1, mastered.reviewCount)
            assertEquals(1, mastered.consecutiveGood)
        } finally {
            directory.deleteRecursively()
        }
    }

    // STUDY-05: daily usable recommendations and empty-data fallback.
    @Test
    fun study05_dailyRecommendationsPrioritizeDueThenLearningThenNewAndHandleEmpty() {
        val now = 10_000L
        val due = studyQuestion(
            id = "due",
            question = "Due question",
            mastery = StudyMastery.LEARNING,
            nextReviewAt = now - 100L,
            reviewCount = 1,
            updatedAt = 50L,
        )
        val learning = studyQuestion(
            id = "learning",
            question = "Learning question",
            mastery = StudyMastery.LEARNING,
            nextReviewAt = now + day,
            reviewCount = 1,
            updatedAt = 40L,
        )
        val newQuestion = studyQuestion(
            id = "new",
            question = "New question",
            mastery = StudyMastery.NEW,
            nextReviewAt = 0L,
            reviewCount = 0,
            createdAt = 30L,
        )
        val mastered = studyQuestion(
            id = "mastered",
            question = "Mastered question",
            mastery = StudyMastery.MASTERED,
            nextReviewAt = now + 10L * day,
            reviewCount = 4,
        )
        val snapshot = StudyBookSnapshot(questions = listOf(newQuestion, mastered, learning, due))

        // Unreviewed new questions are not treated as overdue reviews.
        assertEquals(listOf("due"), StudyBookPolicy.dueQuestions(snapshot, now).map { it.id })

        val recommendations = StudyBookPolicy.dailyRecommendations(snapshot, now, limit = 5)
        assertEquals(listOf("due", "learning", "new"), recommendations.map { it.question.id })
        assertEquals(
            listOf(
                StudyRecommendationReason.DUE,
                StudyRecommendationReason.LEARNING,
                StudyRecommendationReason.NEW,
            ),
            recommendations.map { it.reason },
        )
        assertEquals(
            listOf("due", "learning"),
            StudyBookPolicy.dailyRecommendations(snapshot, now, limit = 2).map { it.question.id },
        )
        assertEquals(
            listOf("due"),
            StudyBookPolicy.dailyRecommendations(snapshot, now, limit = 1).map { it.question.id },
        )
        assertTrue(StudyBookPolicy.dailyRecommendations(snapshot, now, limit = 0).isEmpty())
        assertTrue(StudyBookPolicy.dailyRecommendations(StudyBookSnapshot(), now, limit = 5).isEmpty())
        assertTrue(
            StudyBookPolicy.dailyRecommendations(
                StudyBookSnapshot(questions = listOf(mastered)),
                now,
                limit = 5,
            ).isEmpty(),
        )

        // Controller recommendation works on empty state without throwing.
        val emptyController = StudyBookController(InMemoryStudyBookRepository(), clock = { now })
        assertTrue(emptyController.recommendations(now, limit = 5).isEmpty())
        assertEquals(StudyStats(), emptyController.stats(now))
    }

    // STUDY-06: review feedback updates next due date and supports due reviews.
    @Test
    fun study06_reviewRatingsUpdateNextDueDateAndDueQueue() {
        val base = 1_000_000L
        val repo = InMemoryStudyBookRepository()
        var now = base
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })
        controller.addManual("Explain Android Binder IPC")
        val initial = controller.state.value.questions.single()
        assertEquals(StudyMastery.NEW, initial.mastery)
        assertFalse(StudyBookPolicy.isDue(initial, base))
        assertTrue(controller.dueQuestions(base).isEmpty())

        val firstGood = controller.review("q-1", StudyReviewRating.GOOD)!!
        assertEquals(base + day, firstGood.nextReviewAt)
        assertEquals(StudyMastery.LEARNING, firstGood.mastery)
        assertEquals(1, firstGood.consecutiveGood)
        assertEquals(1, controller.state.value.reviewLogs.size)
        assertTrue(controller.dueQuestions(base + day - 1).isEmpty())
        assertEquals(listOf("q-1"), controller.dueQuestions(base + day).map { it.id })

        now = base + day
        val secondGood = controller.review("q-1", StudyReviewRating.GOOD)!!
        assertEquals(now + 2L * day, secondGood.nextReviewAt)
        assertEquals(StudyMastery.LEARNING, secondGood.mastery)
        assertEquals(2, secondGood.consecutiveGood)

        now = base + 3L * day
        val thirdGood = controller.review("q-1", StudyReviewRating.GOOD)!!
        assertEquals(now + 4L * day, thirdGood.nextReviewAt)
        assertEquals(StudyMastery.MASTERED, thirdGood.mastery)
        assertEquals(3, thirdGood.consecutiveGood)
        assertEquals(3, thirdGood.reviewCount)

        now = base + 7L * day
        val again = controller.review("q-1", StudyReviewRating.AGAIN)!!
        assertEquals(StudyMastery.LEARNING, again.mastery)
        assertEquals(now + StudyBookPolicy.AGAIN_INTERVAL_MS, again.nextReviewAt)
        assertEquals(0, again.consecutiveGood)
        assertEquals(listOf("q-1"), controller.dueQuestions(now + StudyBookPolicy.AGAIN_INTERVAL_MS).map { it.id })

        now += StudyBookPolicy.AGAIN_INTERVAL_MS
        val hard = controller.review("q-1", StudyReviewRating.HARD)!!
        assertEquals(StudyMastery.LEARNING, hard.mastery)
        assertTrue(hard.nextReviewAt >= now + day)
        assertEquals(0, hard.consecutiveGood)

        now = hard.nextReviewAt
        val easy = controller.review("q-1", StudyReviewRating.EASY)!!
        assertEquals(StudyMastery.MASTERED, easy.mastery)
        assertTrue(easy.nextReviewAt >= now + 4L * day)
        assertEquals(6, controller.state.value.reviewLogs.size)
        assertEquals(StudyReviewRating.EASY, controller.state.value.reviewLogs.last().rating)
        assertEquals(StudyMastery.LEARNING, controller.state.value.reviewLogs.last().masteryBefore)
        assertEquals(StudyMastery.MASTERED, controller.state.value.reviewLogs.last().masteryAfter)
        assertNull(controller.review("missing", StudyReviewRating.GOOD))
    }

    // STUDY-04/STUDY-06 rework regression: manual mastery and review rating are independent,
    // selecting Good can leave a mastery/due filter, and the question remains recoverable.
    @Test
    fun study04_study06_manualMasteryAndReviewRatingStayIndependentAfterGood() {
        val repo = InMemoryStudyBookRepository()
        var now = 1_000_000L
        var id = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-${++id}" })
        assertTrue(controller.addManual("Redis 持久化原理", "RDB 快照和 AOF 日志") is StudyAddOutcome.Added)
        val initial = controller.state.value.questions.single()
        assertEquals(StudyMastery.NEW, initial.mastery)
        assertEquals(now, initial.nextReviewAt)
        assertFalse(StudyBookPolicy.isDue(initial, now))
        assertEquals(listOf("q-1"), StudyBookPolicy.filterQuestions(
            controller.state.value.questions,
            mastery = StudyMastery.NEW,
        ).map { it.id })

        val reviewTime = now + 1_000L
        now = reviewTime
        val reviewed = controller.review("q-1", StudyReviewRating.GOOD)!!
        assertEquals(StudyMastery.LEARNING, reviewed.mastery)
        assertEquals(reviewTime + day, reviewed.nextReviewAt)
        assertEquals(1, reviewed.consecutiveGood)
        assertEquals(1, reviewed.reviewCount)
        assertEquals(reviewTime, reviewed.lastReviewedAt)
        assertEquals(StudyReviewRating.GOOD, controller.latestReview("q-1")?.rating)
        // Reproduction of the device report: under the "Not mastered" filter, Good removes the
        // card from the list because the rating now owns mastery and the schedule.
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

        // The question can still be re-entered and its mastery changed after Good, without
        // rewriting the next review time or resetting the consecutive-correct streak.
        val masteryTime = reviewTime + 500L
        now = masteryTime
        assertTrue(controller.setMastery("q-1", StudyMastery.NEW))
        val markedNew = controller.state.value.questions.single()
        assertEquals(StudyMastery.NEW, markedNew.mastery)
        assertEquals(reviewTime + day, markedNew.nextReviewAt)
        assertEquals(reviewTime, markedNew.lastReviewedAt)
        assertEquals(1, markedNew.reviewCount)
        assertEquals(1, markedNew.consecutiveGood)
        assertEquals(
            listOf("q-1"),
            StudyBookPolicy.filterQuestions(
                controller.state.value.questions,
                mastery = StudyMastery.NEW,
            ).map { it.id },
        )
        val statsAfterManualMark = controller.stats(masteryTime)
        assertEquals(1, statsAfterManualMark.total)
        assertEquals(1, statsAfterManualMark.newCount)
        assertEquals(0, statsAfterManualMark.learningCount)
        assertEquals(1, statsAfterManualMark.totalReviews)
        assertEquals(1, statsAfterManualMark.reviewedQuestionCount)
        assertEquals(0, statsAfterManualMark.dueCount)
        assertFalse(StudyBookPolicy.isDue(markedNew, masteryTime))

        // Manual mastery also never changes the schedule when marking Mastered.
        now = masteryTime + 100L
        assertTrue(controller.setMastery("q-1", StudyMastery.MASTERED))
        val markedMastered = controller.state.value.questions.single()
        assertEquals(StudyMastery.MASTERED, markedMastered.mastery)
        assertEquals(reviewTime + day, markedMastered.nextReviewAt)
        assertEquals(1, markedMastered.consecutiveGood)
        assertEquals(1, controller.stats(now).masteredCount)

        // An unreviewed question manually marked Mastered is not treated as due.
        assertTrue(controller.addManual("Kafka 消息顺序", "同一分区内有序") is StudyAddOutcome.Added)
        val unreviewed = controller.state.value.questions.first { it.id == "q-2" }
        assertEquals(now, unreviewed.nextReviewAt)
        assertTrue(controller.setMastery("q-2", StudyMastery.MASTERED))
        val unreviewedMastered = controller.state.value.questions.first { it.id == "q-2" }
        assertEquals(StudyMastery.MASTERED, unreviewedMastered.mastery)
        assertEquals(now, unreviewedMastered.nextReviewAt)
        assertEquals(0, unreviewedMastered.reviewCount)
        assertFalse(StudyBookPolicy.isDue(unreviewedMastered, now))
    }

    // STUDY-06 rework regression: correcting the latest rating replaces its log in place and
    // recomputes next review, streak, mastery and stats without appending or inflating records.
    @Test
    fun study06_correctLatestRatingReplacesLogWithoutInflatingStats() {
        val repo = InMemoryStudyBookRepository()
        val base = 1_000_000L
        val t1 = base
        val t2 = base + day
        var now = t1
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })
        assertTrue(controller.addManual("Explain Android Binder IPC") is StudyAddOutcome.Added)
        assertNotNull(controller.review("q-1", StudyReviewRating.GOOD))
        now = t2
        val secondGood = controller.review("q-1", StudyReviewRating.GOOD)!!
        assertEquals(StudyMastery.LEARNING, secondGood.mastery)
        assertEquals(t2 + 2L * day, secondGood.nextReviewAt)
        assertEquals(2, secondGood.consecutiveGood)
        assertEquals(2, secondGood.reviewCount)
        assertEquals(2, controller.state.value.reviewLogs.size)
        val latestLogId = controller.state.value.reviewLogs.last().id

        // Choosing the same rating is a no-op and does not save or append anything.
        val savesBeforeNoop = repo.saveCalls
        now = t2 + 500L
        assertNotNull(controller.correctLatestReview("q-1", StudyReviewRating.GOOD))
        assertEquals(savesBeforeNoop, repo.saveCalls)
        assertEquals(2, controller.state.value.reviewLogs.size)

        fun assertNoInflation() {
            val snapshot = controller.state.value.toSnapshot()
            assertEquals(2, snapshot.reviewLogs.size)
            assertEquals(2, snapshot.questions.single().reviewCount)
            val stats = StudyBookPolicy.stats(
                snapshot = snapshot,
                now = t2 + 10L,
                dayStart = t1 - 1_000L,
                dayEnd = t2 + day,
            )
            assertEquals(2, stats.totalReviews)
            assertEquals(2, stats.reviewedToday)
            assertEquals(1, stats.reviewedQuestionCount)
        }

        // Correct GOOD -> AGAIN: retry in about 10 minutes, streak resets, log count stays 2.
        now = t2 + 1_000L
        val correctedAgain = controller.correctLatestReview("q-1", StudyReviewRating.AGAIN)!!
        assertEquals(StudyMastery.LEARNING, correctedAgain.mastery)
        assertEquals(t2 + StudyBookPolicy.AGAIN_INTERVAL_MS, correctedAgain.nextReviewAt)
        assertEquals(0, correctedAgain.consecutiveGood)
        assertEquals(t2, correctedAgain.lastReviewedAt)
        assertEquals(2, correctedAgain.reviewCount)
        assertEquals(2, controller.state.value.reviewLogs.size)
        val againLog = controller.state.value.reviewLogs.last()
        assertEquals(latestLogId, againLog.id)
        assertEquals(StudyReviewRating.AGAIN, againLog.rating)
        assertEquals(t2, againLog.reviewedAt)
        assertEquals(t2 + StudyBookPolicy.AGAIN_INTERVAL_MS, againLog.nextReviewAt)
        assertEquals(StudyMastery.LEARNING, againLog.masteryBefore)
        assertEquals(StudyMastery.LEARNING, againLog.masteryAfter)
        assertNoInflation()
        assertFalse(StudyBookPolicy.isDue(correctedAgain, t2 + StudyBookPolicy.AGAIN_INTERVAL_MS - 1L))
        assertTrue(StudyBookPolicy.isDue(correctedAgain, t2 + StudyBookPolicy.AGAIN_INTERVAL_MS))

        // Correct AGAIN -> EASY: interval is computed from the pre-second-review interval (1 day).
        now = t2 + 2_000L
        val correctedEasy = controller.correctLatestReview("q-1", StudyReviewRating.EASY)!!
        assertEquals(StudyMastery.MASTERED, correctedEasy.mastery)
        assertEquals(t2 + 4L * day, correctedEasy.nextReviewAt)
        assertEquals(2, correctedEasy.consecutiveGood)
        assertEquals(2, correctedEasy.reviewCount)
        assertEquals(StudyReviewRating.EASY, controller.state.value.reviewLogs.last().rating)
        assertEquals(StudyMastery.MASTERED, controller.state.value.reviewLogs.last().masteryAfter)
        assertNoInflation()
        val easyStats = controller.stats(t2 + 2_000L)
        assertEquals(1, easyStats.masteredCount)

        // Correct EASY -> HARD: at least one day, 1.2 days here, streak resets.
        now = t2 + 3_000L
        val correctedHard = controller.correctLatestReview("q-1", StudyReviewRating.HARD)!!
        assertEquals(StudyMastery.LEARNING, correctedHard.mastery)
        assertEquals(t2 + day + day / 5L, correctedHard.nextReviewAt)
        assertEquals(0, correctedHard.consecutiveGood)
        assertEquals(2, correctedHard.reviewCount)
        assertEquals(StudyReviewRating.HARD, controller.state.value.reviewLogs.last().rating)
        assertNoInflation()
        assertEquals(0, controller.stats(t2 + 3_000L).masteredCount)

        // Correct back to GOOD: matches the original second-Good schedule/streak state exactly.
        now = t2 + 4_000L
        val correctedGood = controller.correctLatestReview("q-1", StudyReviewRating.GOOD)!!
        assertEquals(secondGood.mastery, correctedGood.mastery)
        assertEquals(secondGood.nextReviewAt, correctedGood.nextReviewAt)
        assertEquals(secondGood.lastReviewedAt, correctedGood.lastReviewedAt)
        assertEquals(secondGood.consecutiveGood, correctedGood.consecutiveGood)
        assertEquals(secondGood.reviewCount, correctedGood.reviewCount)
        assertEquals(latestLogId, controller.state.value.reviewLogs.last().id)
        assertNoInflation()

        assertNull(controller.correctLatestReview("missing", StudyReviewRating.AGAIN))
        assertNull(controller.undoLatestReview("missing"))
    }

    // STUDY-06 rework regression: correction and undo persist across restarts; legacy logs
    // without the new optional pre-review snapshot fields remain readable and editable.
    @Test
    fun study06_correctionAndUndoPersistAcrossRestartAndLegacyLogsStayCompatible() {
        val directory = File(System.getProperty("java.io.tmpdir"), "study-book-correction-${UUID.randomUUID()}")
        try {
            val store = StudyBookStore(directory)
            val base = 1_000_000L
            val t1 = base
            val t2 = base + day
            var now = t1
            val controller = StudyBookController(store, clock = { now }, idFactory = { "q-1" })
            assertTrue(controller.addManual("Explain Android Binder IPC") is StudyAddOutcome.Added)
            assertNotNull(controller.review("q-1", StudyReviewRating.GOOD))
            now = t2
            assertNotNull(controller.review("q-1", StudyReviewRating.GOOD))
            now = t2 + 100L
            val corrected = controller.correctLatestReview("q-1", StudyReviewRating.EASY)!!
            assertEquals(StudyMastery.MASTERED, corrected.mastery)
            assertEquals(t2 + 4L * day, corrected.nextReviewAt)

            // Restart after correction: corrected schedule, streak and log survive.
            val restarted = StudyBookController(store, clock = { t2 + 200L })
            val restored = restarted.state.value.questions.single()
            assertEquals(StudyMastery.MASTERED, restored.mastery)
            assertEquals(t2 + 4L * day, restored.nextReviewAt)
            assertEquals(t2, restored.lastReviewedAt)
            assertEquals(2, restored.reviewCount)
            assertEquals(2, restored.consecutiveGood)
            assertEquals(2, restarted.state.value.reviewLogs.size)
            assertEquals(StudyReviewRating.EASY, restarted.latestReview("q-1")?.rating)
            assertEquals(2, restarted.stats(t2 + 200L).totalReviews)
            assertEquals(1, restarted.stats(t2 + 200L).masteredCount)

            // Undo persists too: restores the state before the second review and removes its log.
            now = t2 + 300L
            assertNotNull(restarted.undoLatestReview("q-1"))
            val restartedAgain = StudyBookController(store, clock = { t2 + 400L })
            val undone = restartedAgain.state.value.questions.single()
            assertEquals(StudyMastery.LEARNING, undone.mastery)
            assertEquals(t2, undone.nextReviewAt)
            assertEquals(t1, undone.lastReviewedAt)
            assertEquals(1, undone.reviewCount)
            assertEquals(1, undone.consecutiveGood)
            assertEquals(1, restartedAgain.state.value.reviewLogs.size)
            assertEquals(StudyReviewRating.GOOD, restartedAgain.latestReview("q-1")?.rating)
            assertEquals(1, restartedAgain.stats(t2 + 400L).totalReviews)
            assertEquals(1, restartedAgain.stats(t2 + 400L).reviewedQuestionCount)
            assertEquals(0, restartedAgain.stats(t2 + 400L).masteredCount)

            // Legacy schemaVersion 1 JSON without the new optional log snapshot fields.
            val legacyJson = """
                {
                  "schemaVersion": 1,
                  "questions": [
                    {
                      "id": "legacy-1",
                      "question": "Legacy Redis question",
                      "answer": "RDB",
                      "category": "redis",
                      "categoryManual": false,
                      "mastery": "learning",
                      "sources": [],
                      "createdAt": 1000,
                      "updatedAt": 2000,
                      "lastReviewedAt": 2000,
                      "nextReviewAt": 86402000,
                      "reviewCount": 1,
                      "consecutiveGood": 1
                    }
                  ],
                  "reviewLogs": [
                    {
                      "id": "legacy-log-1",
                      "questionId": "legacy-1",
                      "reviewedAt": 2000,
                      "rating": "good",
                      "nextReviewAt": 86402000,
                      "masteryBefore": "new",
                      "masteryAfter": "learning"
                    }
                  ]
                }
            """.trimIndent()
            val decoded = StudyBookCodec.decode(legacyJson) as StudyBookLoadResult.Loaded
            val legacyLog = decoded.snapshot.reviewLogs.single()
            assertNull(legacyLog.consecutiveGoodBefore)
            assertNull(legacyLog.nextReviewAtBefore)
            assertNull(legacyLog.lastReviewedAtBefore)
            assertNull(legacyLog.reviewCountBefore)
            val legacyRepo = InMemoryStudyBookRepository(decoded.snapshot)
            var legacyNow = 3_000L
            val legacyController = StudyBookController(legacyRepo, clock = { legacyNow }, idFactory = { "new-id" })
            assertEquals(StudyReviewRating.GOOD, legacyController.latestReview("legacy-1")?.rating)
            legacyNow = 3_100L
            val correctedLegacy = legacyController.correctLatestReview("legacy-1", StudyReviewRating.AGAIN)!!
            assertEquals(StudyMastery.LEARNING, correctedLegacy.mastery)
            assertEquals(2_000L + StudyBookPolicy.AGAIN_INTERVAL_MS, correctedLegacy.nextReviewAt)
            assertEquals(0, correctedLegacy.consecutiveGood)
            assertEquals(1, correctedLegacy.reviewCount)
            assertEquals(1, legacyController.state.value.reviewLogs.size)
            assertEquals(StudyReviewRating.AGAIN, legacyController.state.value.reviewLogs.single().rating)
            assertEquals(1, legacyController.stats(legacyNow).totalReviews)
            assertEquals(1, legacyController.stats(legacyNow).reviewedQuestionCount)

            legacyNow = 3_200L
            val undoneLegacy = legacyController.undoLatestReview("legacy-1")!!
            assertEquals(StudyMastery.NEW, undoneLegacy.mastery)
            assertEquals(1_000L, undoneLegacy.nextReviewAt)
            assertNull(undoneLegacy.lastReviewedAt)
            assertEquals(0, undoneLegacy.reviewCount)
            assertEquals(0, undoneLegacy.consecutiveGood)
            assertTrue(legacyController.state.value.reviewLogs.isEmpty())
            assertEquals(0, legacyController.stats(legacyNow).totalReviews)
            assertEquals(0, legacyController.stats(legacyNow).reviewedQuestionCount)
            assertEquals(0, legacyController.stats(legacyNow).dueCount)
        } finally {
            directory.deleteRecursively()
        }
    }

    // STUDY-06 rework regression: failed saves never partially apply corrections/undo and leave
    // a visible error in controller state; a later successful save clears the error.
    @Test
    fun study06_correctionAndUndoRespectStorageFailureFeedback() {
        val repo = InMemoryStudyBookRepository()
        val base = 1_000_000L
        var now = base
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "q-1" })
        assertTrue(controller.addManual("Explain Android Binder IPC") is StudyAddOutcome.Added)
        assertNotNull(controller.review("q-1", StudyReviewRating.GOOD))
        val before = controller.state.value.toSnapshot()
        val savesBefore = repo.saveCalls

        repo.failSave = true
        now = base + 1_000L
        assertNull(controller.correctLatestReview("q-1", StudyReviewRating.AGAIN))
        assertEquals(before, controller.state.value.toSnapshot())
        assertEquals(before, repo.snapshot)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_save_failed"))
        assertNull(controller.undoLatestReview("q-1"))
        assertEquals(before, controller.state.value.toSnapshot())
        assertEquals(before, repo.snapshot)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_save_failed"))
        assertTrue(repo.saveCalls > savesBefore)

        repo.failSave = false
        val corrected = controller.correctLatestReview("q-1", StudyReviewRating.EASY)!!
        assertEquals(StudyMastery.MASTERED, corrected.mastery)
        assertNull(controller.state.value.lastError)
        assertEquals(1, controller.state.value.reviewLogs.size)
        assertEquals(StudyReviewRating.EASY, controller.latestReview("q-1")?.rating)
        assertEquals(controller.state.value.toSnapshot(), repo.snapshot)

        repo.failSave = true
        val afterCorrect = controller.state.value.toSnapshot()
        assertNull(controller.undoLatestReview("q-1"))
        assertEquals(afterCorrect, controller.state.value.toSnapshot())
        assertEquals(afterCorrect, repo.snapshot)
        assertTrue(controller.state.value.lastError.orEmpty().startsWith("study_book_save_failed"))

        val corruptedRepo = InMemoryStudyBookRepository()
        corruptedRepo.failLoad = true
        val corrupted = StudyBookController(corruptedRepo, clock = { now }, idFactory = { "q-2" })
        assertNull(corrupted.correctLatestReview("q-1", StudyReviewRating.GOOD))
        assertNull(corrupted.undoLatestReview("q-1"))
        assertEquals(0, corruptedRepo.saveCalls)
        assertTrue(corrupted.state.value.storageCorrupted)
    }

    // STUDY-07: statistics stay consistent with actual learning records.
    @Test
    fun study07_statisticsMatchActualLearningRecords() {
        val dayStart = 1_000_000L
        val dayEnd = dayStart + day
        val q1 = studyQuestion(
            id = "q1",
            question = "Redis question",
            category = StudyCategory.REDIS,
            mastery = StudyMastery.LEARNING,
            nextReviewAt = dayStart - 10L,
            reviewCount = 2,
        )
        val q2 = studyQuestion(
            id = "q2",
            question = "MySQL question",
            category = StudyCategory.DATABASE,
            mastery = StudyMastery.MASTERED,
            nextReviewAt = dayStart + 5L * day,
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
        val logs = listOf(
            StudyReviewLog("r1", "q1", dayStart - 1L, StudyReviewRating.GOOD, dayStart - 10L, StudyMastery.NEW, StudyMastery.LEARNING),
            StudyReviewLog("r2", "q1", dayStart + 10L, StudyReviewRating.AGAIN, dayStart + 100L, StudyMastery.LEARNING, StudyMastery.LEARNING),
            StudyReviewLog("r3", "q2", dayStart + 20L, StudyReviewRating.EASY, dayStart + 5L * day, StudyMastery.LEARNING, StudyMastery.MASTERED),
        )
        val snapshot = StudyBookSnapshot(questions = listOf(q1, q2, q3), reviewLogs = logs)
        val stats = StudyBookPolicy.stats(snapshot, now = dayStart + 50L, dayStart = dayStart, dayEnd = dayEnd)
        assertEquals(3, stats.total)
        assertEquals(1, stats.newCount)
        assertEquals(1, stats.learningCount)
        assertEquals(1, stats.masteredCount)
        assertEquals(1, stats.dueCount)
        assertEquals(2, stats.reviewedToday)
        assertEquals(3, stats.totalReviews)
        assertEquals(2, stats.reviewedQuestionCount)
        assertEquals(mapOf(StudyCategory.REDIS to 1, StudyCategory.DATABASE to 1, StudyCategory.ANDROID to 1), stats.categoryCounts)
        assertEquals(stats.total, stats.categoryCounts.values.sum())
        assertEquals(stats.total, stats.newCount + stats.learningCount + stats.masteredCount)

        // Controller stats reflect actual actions and deletion removes associated logs.
        val repo = InMemoryStudyBookRepository()
        var now = dayStart + 100L
        var controllerId = 0
        val controller = StudyBookController(repo, clock = { now }, idFactory = { "c-${controllerId++}" })
        controller.addManual("Redis 缓存问题")
        controller.addManual("MySQL 事务问题")
        controller.addManual("Android 生命周期问题")
        controller.review("c-0", StudyReviewRating.GOOD)
        controller.review("c-1", StudyReviewRating.AGAIN)
        now = dayStart + 200L
        controller.review("c-0", StudyReviewRating.GOOD)
        now = dayStart + 700_000L
        val liveStats = controller.stats(now)
        assertEquals(3, liveStats.total)
        assertEquals(2, liveStats.reviewedQuestionCount)
        assertEquals(3, liveStats.totalReviews)
        assertEquals(3, liveStats.reviewedToday)
        assertEquals(1, liveStats.dueCount) // c-1 reviewed AGAIN -> due in 10 minutes; c-0 next due tomorrow.
        assertEquals(liveStats.total, liveStats.categoryCounts.values.sum())

        assertTrue(controller.deleteQuestion("c-0"))
        val afterDelete = controller.stats(now)
        assertEquals(2, afterDelete.total)
        assertEquals(1, afterDelete.reviewedQuestionCount)
        assertEquals(1, afterDelete.totalReviews)
        assertEquals(1, afterDelete.reviewedToday)
        assertTrue(controller.state.value.reviewLogs.none { it.questionId == "c-0" })
    }

    // STUDY-07 P2 regression: a 23h spring-forward local day ends at the next local midnight.
    @Test
    fun study07_statsUseNextLocalMidnightAcrossSpringForwardDst() {
        val zone = ZoneId.of("America/New_York")
        fun local(year: Int, month: Int, dayOfMonth: Int, hour: Int, minute: Int): Long =
            ZonedDateTime.of(year, month, dayOfMonth, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

        var now = local(2026, 3, 8, 9, 0)
        var id = 0
        var zoneReads = 0
        val controller = StudyBookController(
            repository = InMemoryStudyBookRepository(),
            clock = { now },
            idFactory = { "dst-${id++}" },
            zoneProvider = { zoneReads++; zone },
        )
        controller.addManual("Spring forward question one")
        controller.addManual("Spring forward question two")
        now = local(2026, 3, 8, 10, 0)
        assertNotNull(controller.review("dst-0", StudyReviewRating.GOOD))
        // 2026-03-09 00:30 local is after this local day's exclusive end (next local midnight),
        // even though it is only 23.5h after 2026-03-08 00:00, a 23-hour local day.
        now = local(2026, 3, 9, 0, 30)
        assertNotNull(controller.review("dst-1", StudyReviewRating.GOOD))

        val stats = controller.stats(local(2026, 3, 8, 23, 59))
        // The injected zone is read once per stats() call.
        assertEquals(1, zoneReads)
        assertEquals(2, stats.totalReviews)
        assertEquals(1, stats.reviewedToday)
        // Confirm the day is 23h and a fixed +24h bound would have wrongly included 00:30.
        val dayStart = local(2026, 3, 8, 0, 0)
        val nextMidnight = local(2026, 3, 9, 0, 0)
        assertEquals(23L * 60 * 60 * 1000, nextMidnight - dayStart)
        assertTrue(local(2026, 3, 9, 0, 30) < dayStart + StudyBookPolicy.DAY_MS)
    }

    // STUDY-07 P2 regression: a 25h fall-back local day includes its final hour.
    @Test
    fun study07_statsIncludeFinalHourAcrossFallBackDst() {
        val zone = ZoneId.of("America/New_York")
        fun local(year: Int, month: Int, dayOfMonth: Int, hour: Int, minute: Int): Long =
            ZonedDateTime.of(year, month, dayOfMonth, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

        var now = local(2026, 11, 1, 9, 0)
        var id = 0
        val controller = StudyBookController(
            repository = InMemoryStudyBookRepository(),
            clock = { now },
            idFactory = { "fall-${id++}" },
            zoneProvider = { zone },
        )
        controller.addManual("Fall back question one")
        controller.addManual("Fall back question two")
        now = local(2026, 11, 1, 10, 0)
        assertNotNull(controller.review("fall-0", StudyReviewRating.GOOD))
        // 23:30 local is in the final hour of the 25-hour fall-back day; a fixed +24h bound
        // lands at 23:00 local and would wrongly drop it.
        now = local(2026, 11, 1, 23, 30)
        assertNotNull(controller.review("fall-1", StudyReviewRating.GOOD))

        val stats = controller.stats(local(2026, 11, 1, 23, 59))
        assertEquals(2, stats.totalReviews)
        assertEquals(2, stats.reviewedToday)
        val dayStart = local(2026, 11, 1, 0, 0)
        val nextMidnight = local(2026, 11, 2, 0, 0)
        assertEquals(25L * 60 * 60 * 1000, nextMidnight - dayStart)
        assertTrue(local(2026, 11, 1, 23, 30) > dayStart + StudyBookPolicy.DAY_MS)
    }

    // STUDY-07 P2 regression: the production default path follows runtime system time-zone
    // changes on the same controller instance (app-level lazy controller is not stuck on the
    // zone captured at construction time).
    @Test
    fun study07_statsFollowRuntimeDefaultTimeZoneChangesOnSameController() {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val shanghai = ZoneId.of("Asia/Shanghai")
            val losAngeles = ZoneId.of("America/Los_Angeles")
            // 2026-06-15 18:30 UTC: Shanghai local date is 2026-06-16, Los Angeles is 2026-06-15.
            val now = ZonedDateTime.of(2026, 6, 15, 18, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
            // L1 = 10:00 UTC belongs to Jun 15 in both zones.
            // L2 = 17:00 UTC belongs to Jun 15 in Los Angeles and Jun 16 in Shanghai.
            val l1 = ZonedDateTime.of(2026, 6, 15, 10, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
            val l2 = ZonedDateTime.of(2026, 6, 15, 17, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

            TimeZone.setDefault(TimeZone.getTimeZone(shanghai))
            var clockNow = l1
            var id = 0
            // No injected zoneProvider: exercise the production default path.
            val controller = StudyBookController(
                repository = InMemoryStudyBookRepository(),
                clock = { clockNow },
                idFactory = { "tz-${id++}" },
            )
            controller.addManual("Runtime zone question one")
            controller.addManual("Runtime zone question two")
            clockNow = l1
            assertNotNull(controller.review("tz-0", StudyReviewRating.GOOD))
            clockNow = l2
            assertNotNull(controller.review("tz-1", StudyReviewRating.GOOD))

            // Shanghai "today" is 2026-06-16, which only contains L2.
            assertEquals(1, controller.stats(now).reviewedToday)

            // Change the device time zone while the same controller instance stays alive.
            TimeZone.setDefault(TimeZone.getTimeZone(losAngeles))
            // Los Angeles "today" is 2026-06-15, which contains both L1 and L2.
            assertEquals(2, controller.stats(now).reviewedToday)

            // Switch back to Shanghai: the same instance reflects it again.
            TimeZone.setDefault(TimeZone.getTimeZone(shanghai))
            assertEquals(1, controller.stats(now).reviewedToday)
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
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

        val failedReview = controller.review("q-1", StudyReviewRating.GOOD)
        assertNull(failedReview)
        assertEquals(before, controller.state.value.questions)
        assertTrue(controller.state.value.reviewLogs.isEmpty())
        assertEquals(1, repo.snapshot.questions.size)

        assertFalse(controller.updateCategory("q-1", StudyCategory.DATABASE))
        assertFalse(controller.setMastery("q-1", StudyMastery.MASTERED))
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
        assertFalse(corrupted.updateCategory("missing", StudyCategory.REDIS))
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
    fun studyBookStringsAreBilingualAndReadmesDocumentV0014() {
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
                    "study_book_mastery_new",
                    "study_book_mastery_section_title",
                    "study_book_mastery_section_hint",
                    "study_book_review_section_title",
                    "study_book_review_section_hint",
                    "study_book_latest_review",
                    "study_book_action_correct_latest_review",
                    "study_book_action_undo_latest_review",
                    "study_book_correction_title",
                    "study_book_feedback_hidden",
                    "study_book_action_show_question",
                    "study_book_review_good",
                    "study_book_selection_empty_error",
                    "study_book_selection_start_mock",
                    "study_book_storage_corrupted",
                    "study_book_action_reset_storage",
                ),
            ),
        )
        val mockEn = stringKeys("values/strings_mock_interview.xml")
        val mockZh = stringKeys("values-zh-rCN/strings_mock_interview.xml")
        assertTrue("mock_interview_source_study_book" in mockEn)
        assertTrue("mock_interview_source_study_book" in mockZh)

        val screen = source("StudyBookScreen.kt")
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

        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf("错题本", "v0.0.14", "STUDY-01", "AI-97", "本机", "模拟面试", "截图问答", "历史", "隐私", "限制", "更正最近评分", "撤销最近复习", "清除筛选").forEach { marker ->
            assertTrue("README.md missing $marker", zhReadme.contains(marker))
        }
        listOf("Wrong-Question Book", "v0.0.14", "STUDY-01", "AI-97", "local", "mock interview", "Screenshot Q&A", "History", "Privacy", "Limitations", "Correct latest rating", "Undo latest review", "Clear filters").forEach { marker ->
            assertTrue("README.en.md missing $marker", enReadme.contains(marker))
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
