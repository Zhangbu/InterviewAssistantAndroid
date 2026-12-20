package com.interviewassistant.android

import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class QuestionBankRecommenderTest {
    private fun document(
        id: String,
        title: String,
        vararg questions: Pair<String, String>,
    ): KnowledgeDocument {
        val chunks = questions.mapIndexed { index, (heading, text) ->
            KnowledgeChunk(
                id = "$id#$index",
                chunkIndex = index,
                heading = heading,
                locator = "题目 #${index + 1}",
                text = text,
            )
        }
        return KnowledgeDocument(
            id = id,
            title = title,
            sourceType = KnowledgeSourceType.JSON,
            chunks = chunks,
        )
    }

    private fun library(
        vararg documents: KnowledgeDocument,
    ): KnowledgeLibrary = KnowledgeLibrary(
        id = "kb-test",
        name = "测试题库",
        enabled = true,
        documents = documents.toList(),
    )

    private fun library(
        id: String,
        name: String,
        enabled: Boolean,
        vararg documents: KnowledgeDocument,
    ): KnowledgeLibrary = KnowledgeLibrary(
        id = id,
        name = name,
        enabled = enabled,
        documents = documents.toList(),
    )

    private fun bundledRecommendedLibrary(): KnowledgeLibrary {
        val assetsRoot = listOf(
            File("src/main/assets/recommended_question_bank"),
            File("app/src/main/assets/recommended_question_bank"),
        ).firstOrNull { it.isDirectory } ?: error("recommended_question_bank assets not found")
        val snapshot = RecommendedKnowledgeSnapshotParser.parse(readAsset = { path ->
            val relative = path.removePrefix("${RecommendedKnowledgeBank.ASSET_ROOT}/")
            File(assetsRoot, relative).readText(Charsets.UTF_8)
        })
        val documents = snapshot.documents.mapIndexed { index, draft ->
            val documentId = "recommended-doc-$index"
            KnowledgeDocument(
                id = documentId,
                title = draft.title,
                sourceType = draft.sourceType,
                sourceUri = draft.sourceUri,
                sourcePath = draft.sourcePath,
                contentHash = draft.contentHash,
                chunks = KnowledgeChunker.chunk(documentId, draft.sections),
                metadata = draft.metadata,
                license = draft.license,
                originalChars = draft.originalChars,
            )
        }
        return KnowledgeLibrary(
            id = RecommendedKnowledgeBank.LIBRARY_ID,
            name = RecommendedKnowledgeBank.LIBRARY_NAME,
            enabled = true,
            documents = documents,
        )
    }

    private fun assertTermsFromInput(terms: List<String>, input: String) {
        val normalizedInput = input.lowercase().replace(Regex("[\\s-]+"), " ")
        terms.forEach { term ->
            val normalizedTerm = term.lowercase().replace(Regex("[\\s-]+"), " ")
            assertTrue(
                "Matched term '$term' must come from input '$input'",
                normalizedInput.contains(normalizedTerm),
            )
        }
    }

    @Test
    fun blankResumeAndJdReturnsEmptyProfileWithNoFabricatedResults() {
        val bank = library(
            document(
                "redis",
                "Redis 缓存实践",
                "Redis 缓存穿透" to "问题：如何解决 Redis 缓存穿透？\n答案：布隆过滤器与空值缓存。",
            ),
        )

        val result = QuestionBankRecommender.recommend("   ", "\n\t  ", listOf(bank))

        assertEquals(QuestionBankRecommendationState.EMPTY_PROFILE, result.state)
        assertTrue(result.categories.isEmpty())
        assertTrue(result.questions.isEmpty())
        assertTrue(result.matchedJdTerms.isEmpty())
        assertTrue(result.matchedResumeTerms.isEmpty())
        assertFalse(result.hasResults)

        val documentsResult = QuestionBankRecommender.recommend(
            resumeText = "",
            jdText = "",
            documents = bank.documents,
        )
        assertEquals(QuestionBankRecommendationState.EMPTY_PROFILE, documentsResult.state)
        assertTrue(documentsResult.questions.isEmpty())
    }

    @Test
    fun jdOnlyResumeOnlyAndCombinedRankingWeightJdHigherAndBoostOverlap() {
        val bank = library(
            document(
                "doc-kafka",
                "Kafka 题库",
                "Kafka 消息队列" to "问题：Kafka 分区与顺序消费\n答案：Kafka 消费者组与消息队列堆积。",
            ),
            document(
                "doc-redis",
                "Redis 题库",
                "Redis 缓存" to "问题：Redis 缓存一致性\n答案：Redis 持久化与缓存穿透。",
            ),
            document(
                "doc-mysql",
                "MySQL 题库",
                "MySQL 索引" to "问题：MySQL 索引与事务\n答案：MySQL InnoDB 覆盖索引与事务隔离级别。",
            ),
        )

        val jdOnly = QuestionBankRecommender.recommend("", "Kafka 消息队列", listOf(bank))
        assertEquals(QuestionBankRecommendationState.OK, jdOnly.state)
        assertTrue(jdOnly.questions.isNotEmpty())
        assertEquals("doc-kafka", jdOnly.questions.first().documentId)
        assertTrue(jdOnly.questions.first().matchedJdTerms.contains("Kafka"))
        assertTrue(jdOnly.questions.first().matchedResumeTerms.isEmpty())
        assertTrue(jdOnly.matchedResumeTerms.isEmpty())

        val resumeOnly = QuestionBankRecommender.recommend("Redis 缓存", "", listOf(bank))
        assertEquals(QuestionBankRecommendationState.OK, resumeOnly.state)
        assertEquals("doc-redis", resumeOnly.questions.first().documentId)
        assertTrue(resumeOnly.questions.first().matchedResumeTerms.contains("Redis"))
        assertTrue(resumeOnly.questions.first().matchedJdTerms.isEmpty())
        assertTrue(resumeOnly.matchedJdTerms.isEmpty())

        val jdKafkaOnly = QuestionBankRecommender.recommend("", "Kafka", listOf(bank))
        val resumeRedisOnly = QuestionBankRecommender.recommend("Redis", "", listOf(bank))
        val kafkaQuestion = jdKafkaOnly.questions.first { it.documentId == "doc-kafka" }
        val redisQuestion = resumeRedisOnly.questions.first { it.documentId == "doc-redis" }
        // Same term weight: a JD hit must outweigh an equal Resume hit.
        assertTrue(kafkaQuestion.score > redisQuestion.score)

        val combined = QuestionBankRecommender.recommend("Redis", "Kafka Redis", listOf(bank))
        val combinedRedis = combined.questions.first { it.documentId == "doc-redis" }
        val combinedKafka = combined.questions.first { it.documentId == "doc-kafka" }
        val combinedMysql = combined.questions.firstOrNull { it.documentId == "doc-mysql" }
        assertTrue(combinedRedis.matchedJdTerms.contains("Redis"))
        assertTrue(combinedRedis.matchedResumeTerms.contains("Redis"))
        assertTrue(combinedKafka.matchedJdTerms.contains("Kafka"))
        assertTrue(combinedKafka.matchedResumeTerms.isEmpty())
        assertTrue(combinedMysql == null || combinedMysql.matchedJdTerms.isEmpty())
        // Alignment bonus: Redis is in both JD and Resume, so it outranks Kafka (JD only).
        assertTrue(combinedRedis.score > combinedKafka.score)
        // Combined alignment also beats the JD-only score of the same term.
        assertTrue(combinedRedis.score > kafkaQuestion.score)
        assertEquals("doc-redis", combined.questions.first().documentId)
        assertEquals("doc-redis", combined.categories.first().id)
    }

    @Test
    fun chineseEnglishAndMixedProfilesMatchRealCategories() {
        val bundled = bundledRecommendedLibrary()

        val englishOnly = QuestionBankRecommender.recommend(
            resumeText = "",
            jdText = "Redis MySQL Kafka JVM Spring Boot Netty Kubernetes SQL RAG LLM",
            libraries = listOf(bundled),
            maxCategories = 21,
            maxQuestions = 20,
        )
        assertEquals(QuestionBankRecommendationState.OK, englishOnly.state)
        val englishTitles = englishOnly.categories.map { it.title }.toSet()
        assertTrue(englishTitles.contains("Redis 缓存实践"))
        assertTrue(englishTitles.contains("MySQL 与 SQL"))
        assertTrue(englishTitles.contains("JVM"))
        assertTrue(englishTitles.contains("Spring 与 Spring Boot"))
        assertTrue(englishTitles.contains("AI 应用开发"))
        assertTrue(englishTitles.contains("Netty"))
        assertTrue(englishTitles.contains("消息队列中间件"))
        assertTrue(englishOnly.matchedJdTerms.contains("Spring Boot"))
        assertTrue(englishOnly.matchedJdTerms.contains("MySQL"))
        assertTrue(englishOnly.matchedJdTerms.contains("Redis"))
        assertTrue(englishOnly.matchedJdTerms.contains("RAG"))
        assertTrue(englishOnly.matchedJdTerms.contains("LLM"))
        assertTrue(englishOnly.matchedResumeTerms.isEmpty())

        val chineseOnly = QuestionBankRecommender.recommend(
            resumeText = "",
            jdText = "负责缓存一致性与数据库索引事务优化，熟悉高并发多线程、垃圾回收与消息队列，有大模型检索增强应用经验",
            libraries = listOf(bundled),
            maxCategories = 21,
            maxQuestions = 20,
        )
        assertEquals(QuestionBankRecommendationState.OK, chineseOnly.state)
        val chineseTitles = chineseOnly.categories.map { it.title }.toSet()
        assertTrue(chineseTitles.contains("Redis 缓存实践"))
        assertTrue(chineseTitles.contains("MySQL 与 SQL"))
        assertTrue(chineseTitles.contains("JVM"))
        assertTrue(chineseTitles.contains("AI 应用开发"))
        val redisCategory = chineseOnly.categories.first { it.title == "Redis 缓存实践" }
        assertTrue(redisCategory.matchedJdTerms.any { it.contains("缓存") })
        val jvmCategory = chineseOnly.categories.first { it.title == "JVM" }
        assertTrue(jvmCategory.matchedJdTerms.contains("垃圾回收"))
        assertTrue(chineseOnly.questions.isNotEmpty())
        chineseOnly.questions.forEach { question ->
            assertTrue(question.title.isNotBlank())
            assertTrue(question.content.isNotBlank())
            assertTrue(question.matchedJdTerms.isNotEmpty())
            assertTrue(question.score > 0.0)
        }

        val jdText = "负责后端开发，要求熟悉 Java、Spring Boot、MySQL、Redis、Kafka、JVM 垃圾回收，" +
            "了解 Kubernetes 与微服务；有 RAG、LLM、向量检索和大模型应用经验。"
        val resumeText = "3 年 Java 后端经验，熟悉 Spring Boot、MySQL、Redis 缓存、JVM 调优；" +
            "参与 RAG 与 LLM 应用开发。"
        val mixed = QuestionBankRecommender.recommend(
            resumeText = resumeText,
            jdText = jdText,
            libraries = listOf(bundled),
            maxCategories = 21,
            maxQuestions = 20,
        )
        assertEquals(QuestionBankRecommendationState.OK, mixed.state)
        val mixedTitles = mixed.categories.map { it.title }.toSet()
        assertTrue(mixedTitles.contains("Redis 缓存实践"))
        assertTrue(mixedTitles.contains("MySQL 与 SQL"))
        assertTrue(mixedTitles.contains("JVM"))
        assertTrue(mixedTitles.contains("Spring 与 Spring Boot"))
        assertTrue(mixedTitles.contains("AI 应用开发"))
        assertTrue(mixed.questions.isNotEmpty())
        assertTrue(mixed.matchedJdTerms.isNotEmpty())
        assertTrue(mixed.matchedResumeTerms.isNotEmpty())
        // Aligned terms such as Redis/Spring Boot appear on both sides.
        assertTrue(mixed.matchedJdTerms.contains("Redis"))
        assertTrue(mixed.matchedResumeTerms.contains("Redis"))
        assertTrue(mixed.questions.any { it.matchedJdTerms.isNotEmpty() && it.matchedResumeTerms.isNotEmpty() })
        assertTrue(mixed.categories.all { it.questionCount > 0 && it.matchedQuestionCount > 0 })
        assertTermsFromInput(mixed.matchedJdTerms, jdText)
        assertTermsFromInput(mixed.matchedResumeTerms, resumeText)
        mixed.questions.forEach { question ->
            assertTermsFromInput(question.matchedJdTerms, jdText)
            assertTermsFromInput(question.matchedResumeTerms, resumeText)
        }
    }

    @Test
    fun matchedReasonsAccuratelyReflectInputTokensWithoutFabrication() {
        val bank = library(
            document(
                "spring",
                "Spring 题库",
                "Spring Boot 自动配置" to "问题：Spring Boot 自动配置原理？\n答案：Spring Boot 条件注解与 Bean 注册。",
            ),
            document(
                "mysql",
                "MySQL 题库",
                "MySQL 索引" to "问题：MySQL 索引与事务？\n答案：MySQL InnoDB 覆盖索引与事务隔离级别。",
            ),
            document(
                "redis",
                "Redis 题库",
                "Redis 缓存" to "问题：Redis 缓存一致性？\n答案：Redis 持久化与缓存穿透。",
            ),
        )
        val jdText = "spring boot 与 mysql 索引"
        val resumeText = "Redis 缓存"

        val result = QuestionBankRecommender.recommend(resumeText, jdText, listOf(bank))
        assertEquals(QuestionBankRecommendationState.OK, result.state)
        assertTrue(result.questions.isNotEmpty())

        assertTermsFromInput(result.matchedJdTerms, jdText)
        assertTermsFromInput(result.matchedResumeTerms, resumeText)
        assertTrue(result.matchedJdTerms.contains("Spring Boot"))
        assertTrue(result.matchedJdTerms.contains("MySQL"))
        assertTrue(result.matchedResumeTerms.contains("Redis"))
        assertFalse(result.matchedJdTerms.contains("Redis"))
        assertFalse(result.matchedResumeTerms.contains("Spring Boot"))
        assertFalse(result.matchedJdTerms.contains("Kubernetes"))

        result.questions.forEach { question ->
            assertTrue(question.matchedJdTerms.isNotEmpty() || question.matchedResumeTerms.isNotEmpty())
            assertTermsFromInput(question.matchedJdTerms, jdText)
            assertTermsFromInput(question.matchedResumeTerms, resumeText)
        }
        result.categories.forEach { category ->
            assertTermsFromInput(category.matchedJdTerms, jdText)
            assertTermsFromInput(category.matchedResumeTerms, resumeText)
        }
    }

    @Test
    fun deterministicTieBreakingAndFastOnLargeMultiCategoryBank() {
        val tiedBank = library(
            "kb-tie",
            "平局题库",
            true,
            document("doc-b", "Beta 分类", "Redis 缓存" to "问题：Redis 缓存？\n答案：Redis 缓存穿透。"),
            document("doc-a", "Alpha 分类", "Redis 缓存" to "问题：Redis 缓存？\n答案：Redis 缓存穿透。"),
        )
        val first = QuestionBankRecommender.recommend("", "Redis", listOf(tiedBank))
        val second = QuestionBankRecommender.recommend("", "Redis", listOf(tiedBank))
        assertEquals(first, second)
        assertEquals(listOf("doc-a", "doc-b"), first.questions.map { it.documentId })
        assertEquals(listOf("Alpha 分类", "Beta 分类"), first.categories.map { it.title })

        val largeDocuments = (0 until 21).map { docIndex ->
            val chunks = (0 until 26).map { questionIndex ->
                val topic = when (docIndex % 7) {
                    0 -> "Redis 缓存 缓存穿透 持久化 RDB AOF"
                    1 -> "MySQL 索引 事务 MVCC InnoDB 覆盖索引"
                    2 -> "JVM 垃圾回收 类加载 内存模型 G1"
                    3 -> "Spring Boot Spring Cloud 微服务 熔断 限流"
                    4 -> "Kafka 消息队列 顺序消费 幂等 堆积"
                    5 -> "RAG LLM 向量检索 大模型 提示词 微调"
                    else -> "Java 并发 多线程 线程池 锁 CAS AQS"
                }
                KnowledgeChunk(
                    id = "doc-$docIndex#$questionIndex",
                    chunkIndex = questionIndex,
                    heading = "问题 $docIndex-$questionIndex $topic",
                    locator = "题目 #${questionIndex + 1}",
                    text = "问题：请说明 $topic 在分布式系统中的应用与取舍？\n答案：$topic 的核心原理、常见问题与落地实践。",
                )
            }
            KnowledgeDocument(
                id = "doc-$docIndex",
                title = "分类 $docIndex",
                sourceType = KnowledgeSourceType.JSON,
                chunks = chunks,
            )
        }
        val largeLibrary = library(
            "kb-large",
            "大型题库",
            true,
            *largeDocuments.toTypedArray(),
        )
        val resume = "熟悉 Java、Spring Boot、MySQL、Redis、Kafka、JVM 与并发编程"
        val jd = "要求掌握 Redis 缓存、MySQL 索引事务、JVM 垃圾回收、Spring Boot 微服务、Kafka 消息队列、RAG LLM"
        val warmup = QuestionBankRecommender.recommend(resume, jd, listOf(largeLibrary), maxQuestions = 20)
        assertEquals(QuestionBankRecommendationState.OK, warmup.state)
        assertEquals(21 * 26, warmup.candidateQuestionCount)
        assertEquals(20, warmup.questions.size)
        val startedAt = System.nanoTime()
        val timed = QuestionBankRecommender.recommend(resume, jd, listOf(largeLibrary), maxQuestions = 20)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
        assertEquals(warmup, timed)
        assertTrue("Recommendation over 546 questions took ${elapsedMs}ms", elapsedMs < 1_000.0)

        val bundled = bundledRecommendedLibrary()
        val bundledWarmup = QuestionBankRecommender.recommend(resume, jd, listOf(bundled))
        assertEquals(QuestionBankRecommendationState.OK, bundledWarmup.state)
        assertTrue(bundledWarmup.candidateQuestionCount >= 500)
        val bundledStartedAt = System.nanoTime()
        val bundledTimed = QuestionBankRecommender.recommend(resume, jd, listOf(bundled))
        val bundledElapsedMs = (System.nanoTime() - bundledStartedAt) / 1_000_000.0
        assertEquals(bundledWarmup, bundledTimed)
        assertTrue(
            "Recommendation over ${bundledWarmup.candidateQuestionCount} bundled questions took ${bundledElapsedMs}ms",
            bundledElapsedMs < 1_000.0,
        )
    }

    @Test
    fun disabledLibrariesAreExcludedAndRecommendationNeverMutatesStoreOrNetwork() {
        val enabledDocument = document(
            "redis",
            "Redis 题库",
            "Redis 缓存" to "问题：Redis 缓存穿透？\n答案：布隆过滤器。",
        )
        val disabledDocument = document(
            "mysql",
            "MySQL 题库",
            "MySQL 索引" to "问题：MySQL 索引？\n答案：B+ 树索引。",
        )
        val libraries = listOf(
            library("kb-enabled", "启用题库", true, enabledDocument),
            library("kb-disabled", "停用题库", false, disabledDocument),
        )
        val result = QuestionBankRecommender.recommend(
            resumeText = "",
            jdText = "Redis MySQL",
            libraries = libraries,
        )
        assertEquals(QuestionBankRecommendationState.OK, result.state)
        assertTrue(result.questions.isNotEmpty())
        assertTrue(result.questions.all { it.libraryId == "kb-enabled" })
        assertTrue(result.categories.all { it.libraryId == "kb-enabled" })

        val persisted = KnowledgePersistedState(libraries = libraries)
        val storage = InMemoryKnowledgeStorage(persisted)
        val networkCalls = AtomicInteger(0)
        val http = object : KnowledgeHttpClient {
            override suspend fun get(url: String, maxBytes: Int, accept: String?): KnowledgeHttpResult {
                networkCalls.incrementAndGet()
                error("unexpected network call: $url")
            }
        }
        val controller = LocalKnowledgeController(
            storage = storage,
            remoteImporter = KnowledgeRemoteImporter(http),
            now = { 1_700_000_000_000L },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val beforeState = controller.state.value
        val beforePersisted = storage.persisted
        val beforeSaveCount = storage.saveCount

        val fromController = QuestionBankRecommender.recommend(
            resumeText = "熟悉 Redis 缓存",
            jdText = "要求掌握 MySQL 索引与 Redis",
            libraries = controller.state.value.libraries,
        )
        assertEquals(QuestionBankRecommendationState.OK, fromController.state)
        assertTrue(fromController.questions.any { it.libraryId == "kb-enabled" })
        assertFalse(fromController.questions.any { it.libraryId == "kb-disabled" })

        assertEquals(0, networkCalls.get())
        assertEquals(beforeSaveCount, storage.saveCount)
        assertEquals(beforePersisted, storage.persisted)
        assertEquals(beforeState.libraries, controller.state.value.libraries)
        assertNotNull(controller.state.value.libraries.firstOrNull { it.id == "kb-enabled" })
    }
}
