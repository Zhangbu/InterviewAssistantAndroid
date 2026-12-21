package com.interviewassistant.android

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Pure, deterministic on-device policy for the study book (STUDY-01..08).
 * No network or Android dependencies so every rule is directly JVM-testable.
 */
internal object StudyBookPolicy {
    const val NEAR_DUPLICATE_THRESHOLD: Float = 0.72f
    const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    const val AGAIN_INTERVAL_MS: Long = 10L * 60L * 1000L
    const val MAX_MOCK_QUESTIONS: Int = 60

    private val whitespace = Regex("\\s+")
    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val asciiWord = Regex("[a-z0-9_]+")

    private val englishCanonical = listOf(
        Regex("\\bdifference\\s+between\\b") to " 区别 ",
        Regex("\\bwhat\\s+(?:is|are)\\b") to " ",
        Regex("\\b(?:please|explain|describe|tell\\s+me|talk\\s+about|about|the|a|an|is|are|of|to|in|and|or|how|why|do|does|can|you)\\b") to " ",
    )
    private val chineseCanonical = listOf(
        "有什么区别" to " 区别 ",
        "有啥区别" to " 区别 ",
        "区别是什么" to " 区别 ",
        "介绍一下" to " ",
        "解释一下" to " ",
        "为什么" to " ",
        "怎么样" to " ",
        "有哪些" to " ",
        "有什么" to " ",
        "什么是" to " ",
        "是什么" to " ",
        "哪些" to " ",
        "怎么" to " ",
        "如何" to " ",
        "什么" to " ",
        "是否" to " ",
        "区别" to " 区别 ",
        "差异" to " 区别 ",
        "不同" to " 区别 ",
        "请问" to " ",
        "说说" to " ",
        "谈谈" to " ",
        "讲讲" to " ",
        "解释" to " ",
        "一下" to " ",
        "请" to " ",
        "和" to " ",
        "与" to " ",
        "跟" to " ",
        "及" to " ",
        "的" to " ",
        "吗" to " ",
        "呢" to " ",
    )

    private val categoryKeywords: List<Pair<StudyCategory, List<String>>> = listOf(
        StudyCategory.JAVA to listOf("java", "spring", "mybatis", "jvm调优", "hashmap", "arraylist", "aqs", "juc", "synchronized", "volatile"),
        StudyCategory.KOTLIN to listOf("kotlin", "协程", "coroutine", "flow", "sealed class", "扩展函数", "lambda"),
        StudyCategory.ANDROID to listOf("android", "安卓", "activity", "fragment", "compose", "handler", "looper", "binder", "anr", "apk", "gradle", "viewmodel", "recyclerview", "生命周期"),
        StudyCategory.JVM to listOf("jvm", "垃圾回收", "garbage collection", "gc", "类加载", "classloader", "内存模型", "堆内存", "栈内存", "字节码"),
        StudyCategory.CONCURRENCY to listOf("并发", "线程", "线程池", "锁", "thread", "concurrent", "lock", "死锁", "cas", "原子", "async", "异步"),
        StudyCategory.REDIS to listOf("redis", "缓存", "cache", "哨兵", "cluster", "持久化", "rdb", "aof", "雪崩", "穿透"),
        StudyCategory.DATABASE to listOf("mysql", "sql", "数据库", "索引", "事务", "隔离级别", "explain", "慢查询", "分库分表", "mongodb", "postgres", "oracle", "innodb"),
        StudyCategory.NETWORK to listOf("tcp", "udp", "http", "https", "网络", "socket", "三次握手", "四次挥手", "dns", "tls", "ssl", "cdn"),
        StudyCategory.DISTRIBUTED to listOf("分布式", "微服务", "消息队列", "kafka", "rabbitmq", "rocketmq", "一致性", "raft", "paxos", "zookeeper", "限流", "熔断", "rpc", "dubbo", "nacos"),
        StudyCategory.SYSTEM_DESIGN to listOf("系统设计", "架构", "高可用", "高并发", "设计一个", "design", "architecture", "扩展性", "负载均衡"),
        StudyCategory.ALGORITHM to listOf("算法", "时间复杂度", "空间复杂度", "动态规划", "链表", "二叉树", "排序", "二分", "递归", "回溯", "贪心", "图论", "leetcode", "数组", "哈希表", "algorithm"),
        StudyCategory.FRONTEND to listOf("前端", "javascript", "typescript", "react", "vue", "css", "html", "浏览器", "dom", "webpack"),
        StudyCategory.DEVOPS to listOf("docker", "kubernetes", "k8s", "linux", "运维", "ci/cd", "jenkins", "nginx", "shell", "部署"),
        StudyCategory.PROJECT to listOf("项目", "难点", "star", "自我介绍", "职业规划", "优点", "缺点", "为什么选择"),
    )

    fun normalizedQuestion(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(whitespace, " ")

    fun questionFingerprint(text: String): String {
        val compact = normalizedQuestion(text).replace(nonWord, "")
        if (compact.isEmpty()) return "empty"
        return sha256Short(compact)
    }

    fun normalizedSourceId(type: StudySourceType, sourceId: String, question: String): String =
        sourceId.trim().ifBlank { "${type.wire}-${questionFingerprint(question)}" }

    fun sourceKey(type: StudySourceType, sourceId: String): String = "${type.wire}:${sourceId.trim()}"

    fun canonicalForSimilarity(text: String): String {
        var value = normalizedQuestion(text)
        englishCanonical.forEach { (regex, replacement) -> value = regex.replace(value, replacement) }
        chineseCanonical.forEach { (from, to) -> value = value.replace(from, to) }
        return value.replace(whitespace, " ").trim()
    }

    fun semanticTokens(text: String): Set<String> {
        val canonical = canonicalForSimilarity(text)
        val tokens = mutableSetOf<String>()
        val ascii = StringBuilder()
        val han = StringBuilder()

        fun flushAscii() {
            if (ascii.isNotEmpty()) {
                val word = ascii.toString()
                if (word.length >= 2 || word.all(Char::isDigit)) tokens += word
                ascii.clear()
            }
        }

        fun flushHan() {
            if (han.isNotEmpty()) {
                val run = han.toString()
                if (run.length == 1) {
                    tokens += run
                } else {
                    for (index in 0 until run.length - 1) tokens += run.substring(index, index + 2)
                }
                han.clear()
            }
        }

        for (ch in canonical) {
            when {
                ch in 'a'..'z' || ch in '0'..'9' || ch == '_' -> {
                    flushHan()
                    ascii.append(ch)
                }
                ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF -> {
                    flushAscii()
                    han.append(ch)
                }
                else -> {
                    flushAscii()
                    flushHan()
                }
            }
        }
        flushAscii()
        flushHan()
        return tokens
    }

    fun nearDuplicateSimilarity(first: String, second: String): Float {
        val a = semanticTokens(first)
        val b = semanticTokens(second)
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        val intersection = a.intersect(b).size
        if (intersection == 0) return 0f
        val union = a.union(b).size
        val jaccard = intersection.toFloat() / union.toFloat()
        val containment = intersection.toFloat() / min(a.size, b.size).toFloat()
        return if (intersection >= 2 && containment >= 0.85f) max(jaccard, containment) else jaccard
    }

    fun classify(question: String, answer: String = ""): StudyCategory {
        val text = "$question\n$answer".lowercase(Locale.ROOT)
        var bestCategory = StudyCategory.OTHER
        var bestScore = 0
        for ((category, keywords) in categoryKeywords) {
            var score = 0
            for (keyword in keywords) {
                if (text.contains(keyword)) score += if (keyword.length >= 4) 2 else 1
            }
            if (score > bestScore) {
                bestScore = score
                bestCategory = category
            }
        }
        return bestCategory
    }

    fun addQuestion(
        snapshot: StudyBookSnapshot,
        request: StudyFavoriteRequest,
        now: Long,
        idFactory: () -> String = ::newStudyQuestionId,
    ): Pair<StudyBookSnapshot, StudyAddOutcome> {
        val question = request.question.trim()
        if (question.isEmpty()) return snapshot to StudyAddOutcome.Rejected("empty_question")
        val answer = request.answer.trim()
        val sourceType = request.sourceType
        val sourceId = normalizedSourceId(sourceType, request.sourceId, question)
        val key = sourceKey(sourceType, sourceId)

        val existingBySource = snapshot.questions.firstOrNull { item ->
            item.sources.any { sourceKey(it.type, it.sourceId) == key }
        }
        if (existingBySource != null) {
            return snapshot to StudyAddOutcome.AlreadyExists(existingBySource.id)
        }

        val normalized = normalizedQuestion(question)
        var bestMatch: StudyQuestion? = null
        var bestSimilarity = 0f
        for (item in snapshot.questions) {
            val exact = normalizedQuestion(item.question) == normalized
            val similarity = if (exact) 1f else nearDuplicateSimilarity(item.question, question)
            if (similarity > bestSimilarity) {
                bestSimilarity = similarity
                bestMatch = item
            }
        }

        val source = StudyQuestionSource(
            type = sourceType,
            sourceId = sourceId,
            title = request.sourceTitle.trim(),
            questionSnapshot = request.sourceQuestionSnapshot.trim().ifBlank { question },
            answerSnapshot = request.sourceAnswerSnapshot.trim().ifBlank { answer },
            capturedAt = now,
        )

        if (bestMatch != null && bestSimilarity >= NEAR_DUPLICATE_THRESHOLD) {
            val mergedAnswer = bestMatch.answer.ifBlank { answer }
            val mergedCategory = if (bestMatch.category == StudyCategory.OTHER && !bestMatch.categoryManual) {
                classify(question, mergedAnswer)
            } else {
                bestMatch.category
            }
            val updated = bestMatch.copy(
                answer = mergedAnswer,
                category = mergedCategory,
                sources = bestMatch.sources + source,
                updatedAt = now,
            )
            val next = snapshot.copy(
                questions = snapshot.questions.map { if (it.id == bestMatch.id) updated else it },
            )
            return next to StudyAddOutcome.MergedDuplicate(bestMatch.id, bestSimilarity)
        }

        val category = request.categoryHint ?: classify(question, answer)
        val created = StudyQuestion(
            id = idFactory(),
            question = question,
            answer = answer,
            category = category,
            categoryManual = request.categoryHint != null,
            mastery = StudyMastery.NEW,
            sources = listOf(source),
            createdAt = now,
            updatedAt = now,
            nextReviewAt = now,
        )
        return snapshot.copy(questions = snapshot.questions + created) to StudyAddOutcome.Added(created.id)
    }

    fun updateCategory(
        snapshot: StudyBookSnapshot,
        questionId: String,
        category: StudyCategory,
        now: Long,
    ): StudyBookSnapshot = snapshot.copy(
        questions = snapshot.questions.map { item ->
            if (item.id == questionId) item.copy(category = category, categoryManual = true, updatedAt = now) else item
        },
    )

    fun setMastery(
        snapshot: StudyBookSnapshot,
        questionId: String,
        mastery: StudyMastery,
        now: Long,
    ): StudyBookSnapshot = snapshot.copy(
        questions = snapshot.questions.map { item ->
            if (item.id != questionId) return@map item
            // Manual mastery is a label for filtering and stats only. Review ratings own the
            // review schedule and consecutive-correct streak so the two rows never overwrite
            // each other's state.
            item.copy(
                mastery = mastery,
                updatedAt = now,
            )
        },
    )

    private data class ScheduledReview(
        val mastery: StudyMastery,
        val consecutiveGood: Int,
        val nextReviewAt: Long,
    )

    private data class PreviousReviewState(
        val mastery: StudyMastery,
        val nextReviewAt: Long,
        val lastReviewedAt: Long?,
        val consecutiveGood: Int,
        val reviewCount: Int,
    )

    private fun previousInterval(lastReviewedAt: Long?, nextReviewAt: Long): Long =
        lastReviewedAt?.let { last ->
            if (nextReviewAt > last) nextReviewAt - last else 0L
        } ?: 0L

    private fun scheduleReview(
        previousInterval: Long,
        previousConsecutiveGood: Int,
        rating: StudyReviewRating,
        reviewedAt: Long,
    ): ScheduledReview {
        val nextMastery: StudyMastery
        val nextStreak: Int
        val interval: Long
        when (rating) {
            StudyReviewRating.AGAIN -> {
                nextMastery = StudyMastery.LEARNING
                nextStreak = 0
                interval = AGAIN_INTERVAL_MS
            }
            StudyReviewRating.HARD -> {
                nextMastery = StudyMastery.LEARNING
                nextStreak = 0
                interval = max(DAY_MS, previousInterval + previousInterval / 5L)
            }
            StudyReviewRating.GOOD -> {
                nextStreak = previousConsecutiveGood + 1
                nextMastery = if (nextStreak >= 3) StudyMastery.MASTERED else StudyMastery.LEARNING
                interval = if (previousInterval <= 0L) DAY_MS else min(previousInterval * 2L, 60L * DAY_MS)
            }
            StudyReviewRating.EASY -> {
                nextStreak = previousConsecutiveGood + 1
                nextMastery = StudyMastery.MASTERED
                interval = max(4L * DAY_MS, previousInterval * 3L)
            }
        }
        return ScheduledReview(
            mastery = nextMastery,
            consecutiveGood = nextStreak,
            nextReviewAt = reviewedAt + interval,
        )
    }

    private fun previousReviewState(
        snapshot: StudyBookSnapshot,
        question: StudyQuestion,
        latestIndex: Int,
        latest: StudyReviewLog,
    ): PreviousReviewState {
        val earlierLogs = snapshot.reviewLogs.subList(0, latestIndex).filter { it.questionId == question.id }
        var replayedStreak = 0
        for (log in earlierLogs) {
            replayedStreak = when (log.rating) {
                StudyReviewRating.AGAIN, StudyReviewRating.HARD -> 0
                StudyReviewRating.GOOD, StudyReviewRating.EASY -> replayedStreak + 1
            }
        }
        val fallbackLastReviewedAt = earlierLogs.lastOrNull()?.reviewedAt
        return PreviousReviewState(
            mastery = latest.masteryBefore,
            nextReviewAt = latest.nextReviewAtBefore
                ?: earlierLogs.lastOrNull()?.nextReviewAt
                ?: question.createdAt,
            lastReviewedAt = latest.lastReviewedAtBefore ?: fallbackLastReviewedAt,
            consecutiveGood = latest.consecutiveGoodBefore ?: replayedStreak,
            reviewCount = latest.reviewCountBefore ?: max(0, question.reviewCount - 1),
        )
    }

    fun review(
        snapshot: StudyBookSnapshot,
        questionId: String,
        rating: StudyReviewRating,
        now: Long,
    ): Pair<StudyBookSnapshot, StudyQuestion?> {
        val current = snapshot.questions.firstOrNull { it.id == questionId } ?: return snapshot to null
        val previousInterval = previousInterval(current.lastReviewedAt, current.nextReviewAt)
        val scheduled = scheduleReview(previousInterval, current.consecutiveGood, rating, now)
        val updated = current.copy(
            mastery = scheduled.mastery,
            nextReviewAt = scheduled.nextReviewAt,
            lastReviewedAt = now,
            reviewCount = current.reviewCount + 1,
            consecutiveGood = scheduled.consecutiveGood,
            updatedAt = now,
        )
        val log = StudyReviewLog(
            id = "review-${snapshot.reviewLogs.size + 1}-${current.id.take(16)}-$now",
            questionId = current.id,
            reviewedAt = now,
            rating = rating,
            nextReviewAt = scheduled.nextReviewAt,
            masteryBefore = current.mastery,
            masteryAfter = scheduled.mastery,
            consecutiveGoodBefore = current.consecutiveGood,
            nextReviewAtBefore = current.nextReviewAt,
            lastReviewedAtBefore = current.lastReviewedAt,
            reviewCountBefore = current.reviewCount,
        )
        val next = snapshot.copy(
            questions = snapshot.questions.map { if (it.id == current.id) updated else it },
            reviewLogs = snapshot.reviewLogs + log,
        )
        return next to updated
    }

    /**
     * Corrects the latest review rating in place without appending a new log or incrementing
     * reviewCount, recomputing the question schedule/streak/mastery from the pre-review state.
     */
    fun correctLatestReview(
        snapshot: StudyBookSnapshot,
        questionId: String,
        rating: StudyReviewRating,
        now: Long,
    ): Pair<StudyBookSnapshot, StudyQuestion?> {
        val current = snapshot.questions.firstOrNull { it.id == questionId } ?: return snapshot to null
        val latestIndex = snapshot.reviewLogs.indexOfLast { it.questionId == questionId }
        if (latestIndex < 0) return snapshot to null
        val latest = snapshot.reviewLogs[latestIndex]
        if (latest.rating == rating) return snapshot to current
        val previous = previousReviewState(snapshot, current, latestIndex, latest)
        val scheduled = scheduleReview(
            previousInterval = previousInterval(previous.lastReviewedAt, previous.nextReviewAt),
            previousConsecutiveGood = previous.consecutiveGood,
            rating = rating,
            reviewedAt = latest.reviewedAt,
        )
        val updated = current.copy(
            mastery = scheduled.mastery,
            nextReviewAt = scheduled.nextReviewAt,
            lastReviewedAt = latest.reviewedAt,
            reviewCount = previous.reviewCount + 1,
            consecutiveGood = scheduled.consecutiveGood,
            updatedAt = now,
        )
        val correctedLog = latest.copy(
            rating = rating,
            nextReviewAt = scheduled.nextReviewAt,
            masteryBefore = previous.mastery,
            masteryAfter = scheduled.mastery,
        )
        val nextLogs = snapshot.reviewLogs.toMutableList().also { it[latestIndex] = correctedLog }
        val next = snapshot.copy(
            questions = snapshot.questions.map { if (it.id == questionId) updated else it },
            reviewLogs = nextLogs,
        )
        return next to updated
    }

    /**
     * Undoes the latest review for a question, restoring the pre-review mastery, next review
     * time, last review time, consecutive-correct count and review count and removing its log.
     */
    fun undoLatestReview(
        snapshot: StudyBookSnapshot,
        questionId: String,
        now: Long,
    ): Pair<StudyBookSnapshot, StudyQuestion?> {
        val current = snapshot.questions.firstOrNull { it.id == questionId } ?: return snapshot to null
        val latestIndex = snapshot.reviewLogs.indexOfLast { it.questionId == questionId }
        if (latestIndex < 0) return snapshot to null
        val latest = snapshot.reviewLogs[latestIndex]
        val previous = previousReviewState(snapshot, current, latestIndex, latest)
        val updated = current.copy(
            mastery = previous.mastery,
            nextReviewAt = previous.nextReviewAt,
            lastReviewedAt = previous.lastReviewedAt,
            reviewCount = previous.reviewCount,
            consecutiveGood = previous.consecutiveGood,
            updatedAt = now,
        )
        val nextLogs = snapshot.reviewLogs.toMutableList().also { it.removeAt(latestIndex) }
        val next = snapshot.copy(
            questions = snapshot.questions.map { if (it.id == questionId) updated else it },
            reviewLogs = nextLogs,
        )
        return next to updated
    }

    fun deleteQuestion(snapshot: StudyBookSnapshot, questionId: String): StudyBookSnapshot =
        snapshot.copy(
            questions = snapshot.questions.filterNot { it.id == questionId },
            reviewLogs = snapshot.reviewLogs.filterNot { it.questionId == questionId },
        )

    fun isDue(question: StudyQuestion, now: Long): Boolean =
        question.nextReviewAt <= now &&
            (question.reviewCount > 0 || question.mastery == StudyMastery.LEARNING)

    fun dueQuestions(snapshot: StudyBookSnapshot, now: Long): List<StudyQuestion> =
        snapshot.questions.filter { isDue(it, now) }.sortedWith(
            compareBy<StudyQuestion> { it.nextReviewAt }.thenBy { it.mastery.ordinal },
        )

    fun filterQuestions(
        questions: List<StudyQuestion>,
        category: StudyCategory? = null,
        mastery: StudyMastery? = null,
        dueOnly: Boolean = false,
        now: Long = 0L,
    ): List<StudyQuestion> = questions.filter { question ->
        (category == null || question.category == category) &&
            (mastery == null || question.mastery == mastery) &&
            (!dueOnly || isDue(question, now))
    }

    fun dailyRecommendations(
        snapshot: StudyBookSnapshot,
        now: Long,
        limit: Int = 5,
    ): List<StudyRecommendation> {
        if (limit <= 0 || snapshot.questions.isEmpty()) return emptyList()
        val result = mutableListOf<StudyRecommendation>()
        val used = mutableSetOf<String>()
        dueQuestions(snapshot, now).forEach { question ->
            if (result.size < limit && used.add(question.id)) {
                result += StudyRecommendation(question, StudyRecommendationReason.DUE)
            }
        }
        snapshot.questions
            .filter { it.mastery == StudyMastery.LEARNING && !isDue(it, now) && it.id !in used }
            .sortedBy { it.updatedAt }
            .forEach { question ->
                if (result.size < limit && used.add(question.id)) {
                    result += StudyRecommendation(question, StudyRecommendationReason.LEARNING)
                }
            }
        snapshot.questions
            .filter { it.mastery == StudyMastery.NEW && it.id !in used }
            .sortedBy { it.createdAt }
            .forEach { question ->
                if (result.size < limit && used.add(question.id)) {
                    result += StudyRecommendation(question, StudyRecommendationReason.NEW)
                }
            }
        return result
    }

    fun stats(
        snapshot: StudyBookSnapshot,
        now: Long,
        dayStart: Long,
        dayEnd: Long,
    ): StudyStats {
        val categoryCounts = snapshot.questions.groupingBy { it.category }.eachCount()
        return StudyStats(
            total = snapshot.questions.size,
            newCount = snapshot.questions.count { it.mastery == StudyMastery.NEW },
            learningCount = snapshot.questions.count { it.mastery == StudyMastery.LEARNING },
            masteredCount = snapshot.questions.count { it.mastery == StudyMastery.MASTERED },
            dueCount = snapshot.questions.count { isDue(it, now) },
            reviewedToday = snapshot.reviewLogs.count { it.reviewedAt in dayStart until dayEnd },
            totalReviews = snapshot.reviewLogs.size,
            reviewedQuestionCount = snapshot.questions.count { it.reviewCount > 0 },
            categoryCounts = categoryCounts,
        )
    }

    fun selectForMockInterview(
        questions: List<StudyQuestion>,
        selectedIds: List<String>,
    ): List<StudyQuestion> {
        if (selectedIds.isEmpty()) return emptyList()
        val byId = questions.associateBy { it.id }
        val seen = mutableSetOf<String>()
        val result = mutableListOf<StudyQuestion>()
        for (id in selectedIds) {
            if (!seen.add(id)) continue
            val question = byId[id] ?: continue
            if (question.question.isBlank()) continue
            result += question
            if (result.size >= MAX_MOCK_QUESTIONS) break
        }
        return result
    }

    private fun sha256Short(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
