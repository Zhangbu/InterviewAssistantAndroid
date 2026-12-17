package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

class AsrContextCorrectorTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun loadSeed(): TechnicalVocabularySeedDocument {
        val candidates = listOf(
            File("src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
            File("app/src/main/assets/${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate bundled ${TechnicalVocabularySeedLoader.ASSET_FILE_NAME}")
        return TechnicalVocabularySeedLoader.parseSeedJson(file.readText(StandardCharsets.UTF_8))
    }

    @Test
    fun enhancesMixedLanguageHotwordsAndPreservesRawTranscript() {
        val seedEntries = loadSeed().entries
        val raw = "高并发场景下，瑞迪斯缓存穿透和麦斯扣的 b加树 索引怎么优化？卡夫卡消费组如何保证顺序？"
        val result = AsrContextCorrector.correct(
            rawText = raw,
            contextHints = "Redis MySQL Kafka",
            vocabularyEntries = seedEntries,
        )

        assertEquals(raw, result.rawText)
        assertEquals(
            "高并发场景下，Redis缓存穿透和MySQL的 B+树 索引怎么优化？Kafka消费组如何保证顺序？",
            result.correctedText,
        )
        assertTrue(result.hasChanges)
        assertTrue(result.spans.any { it.original == "瑞迪斯" && it.replacement == "Redis" })
        assertTrue(result.spans.any { it.original == "麦斯扣" && it.replacement == "MySQL" })
        assertTrue(result.spans.any { it.original == "卡夫卡" && it.replacement == "Kafka" })
    }

    @Test
    fun contextDisambiguationUsesConversationHistoryAndProtectsNonTechnicalProse() {
        val seedEntries = loadSeed().entries

        // Travel prose must NEVER rewrite 携程 -> 协程
        val travel = "我昨天在携程订了去上海的机票和酒店。"
        val travelResult = AsrContextCorrector.correct(
            rawText = travel,
            contextHints = "Kotlin Android Coroutines",
            recentConversationContext = "Kotlin 协程调度原理",
            vocabularyEntries = seedEntries,
        )
        assertFalse(travelResult.hasChanges)
        assertEquals(travel, travelResult.correctedText)

        // Technical conversation context disambiguates 携程 -> 协程 and 刀客 -> Docker
        val coroutineQ = "Kotlin 里的携程挂起和线程池调度有什么区别？"
        val coroutineResult = AsrContextCorrector.correct(
            rawText = coroutineQ,
            recentConversationContext = "刚才讲了 Android Kotlin 异步架构",
            vocabularyEntries = seedEntries,
        )
        assertEquals("Kotlin 里的协程挂起和线程池调度有什么区别？", coroutineResult.correctedText)
        assertEquals(coroutineQ, coroutineResult.rawText)

        val dockerQ = "你们线上服务是怎么用刀客镜像做集群部署的？"
        val dockerResult = AsrContextCorrector.correct(
            rawText = dockerQ,
            contextHints = "Docker Kubernetes",
            vocabularyEntries = seedEntries,
        )
        assertEquals("你们线上服务是怎么用Docker镜像做集群部署的？", dockerResult.correctedText)
    }

    @Test
    fun respectsDisabledBuiltInTermsAndDynamicConfirmedCamelCaseSplits() {
        val store = TechnicalVocabularyStore(tempFolder.newFolder())
        val controller = TechnicalVocabularyController(loadSeed(), store, nowProvider = { 1_700_000_000_000L })

        // Dynamic extraction from Resume + JD + Project stays pending until confirmed
        val material = "负责基于 GraphRAG 与 ClickHouse 的向量检索平台，优化 MySQL InnoDB 的 B+树 索引与 Redis Cluster。"
        controller.syncDynamicCandidatesFromMaterials(material)
        val pendingTerms = controller.state.value.pendingCandidates.map { it.term }.toSet()
        assertTrue("GraphRAG" in pendingTerms)
        assertTrue("ClickHouse" in pendingTerms)
        assertTrue("B+树" in pendingTerms)

        // Dismissed candidate stays dismissed across re-syncs
        val clickHouseId = controller.state.value.pendingCandidates.first { it.term == "ClickHouse" }.id
        controller.dismissCandidate(clickHouseId)
        controller.syncDynamicCandidatesFromMaterials("$material 补充说明")
        assertTrue(controller.state.value.pendingCandidates.none { it.term == "ClickHouse" })

        // Confirm GraphRAG -> now spaced ASR split "graph rag" normalizes to "GraphRAG"
        val graphRagId = controller.state.value.pendingCandidates.first { it.term == "GraphRAG" }.id
        assertTrue(controller.confirmCandidate(graphRagId).isSuccess)
        val spacedResult = AsrContextCorrector.correct(
            rawText = "请介绍一下你们项目里的 graph rag 检索链路。",
            vocabularyEntries = controller.state.value.entries,
        )
        assertEquals("请介绍一下你们项目里的 GraphRAG 检索链路。", spacedResult.correctedText)

        // Disabling Redis prevents rewriting 瑞迪斯 or redis -> Redis
        assertTrue(controller.setEntryEnabled("builtin:redis", false).isSuccess)
        val disabledResult = AsrContextCorrector.correct(
            rawText = "请说说瑞迪斯和 redis 缓存策略。",
            contextHints = "Redis",
            vocabularyEntries = controller.state.value.entries,
        )
        assertEquals("请说说瑞迪斯和 redis 缓存策略。", disabledResult.correctedText)
    }

    @Test
    fun normalizesSpacedJucWithTechnicalContextWithoutTouchingTrueOrJack() {
        val seedEntries = loadSeed().entries
        val raw = "请讲讲 J U C 里的线程池和锁"
        val juc = AsrContextCorrector.correct(
            rawText = raw,
            contextHints = "Java 并发 线程池",
            vocabularyEntries = seedEntries,
        )
        assertEquals(raw, juc.rawText)
        assertTrue("expected JUC in ${juc.correctedText}", juc.correctedText.contains("JUC"))
        assertTrue(juc.spans.any { it.original.equals("J U C", ignoreCase = true) && it.replacement == "JUC" })

        val ordinary = "Is it true that Jack wrote this?"
        val ordinaryResult = AsrContextCorrector.correct(
            rawText = ordinary,
            contextHints = "Java 线程池",
            vocabularyEntries = seedEntries,
        )
        assertEquals(ordinary, ordinaryResult.rawText)
        assertEquals(ordinary, ordinaryResult.correctedText)
        assertFalse(ordinaryResult.correctedText.contains("JUC"))
    }
}
