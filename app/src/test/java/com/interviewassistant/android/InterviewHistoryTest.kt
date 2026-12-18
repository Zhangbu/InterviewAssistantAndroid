package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class InterviewHistoryTest {
    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("history-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testCredentials(): Credentials = Credentials(
        activeProviderId = DEEPSEEK_PROVIDER_ID,
        deepSeekKey = "sk-test-offline-only",
        model = DEFAULT_DEEPSEEK_MODEL,
    )

    @Test
    fun his01And02PerSessionPersistenceSurvivesRestartAndSupportsMetadataEdit() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val store = InterviewHistoryStore(dir)
        val controller = InterviewHistoryController(store, nowProvider = { now })

        val token = controller.captureLiveWriteToken()
        assertNotNull(token)
        assertTrue(
            controller.recordLiveTurn(
                token = token,
                turn = HistoryTurnRecord(
                    id = "turn-1",
                    timestampEpochMs = now,
                    question = "Redis 缓存穿透如何解决？",
                    aiSuggestedAnswer = "使用布隆过滤器与空值缓存。",
                ),
                language = "zh-CN",
                resumeName = "backend_resume.pdf",
                jdExcerpt = "负责高并发后端架构",
            ),
        )

        val sessionId = controller.activeLiveSession()!!.id
        now += 1_000L
        val edited = controller.updateSessionMetadata(sessionId, "字节跳动", "Android 高级工程师", "技术一面")
        assertTrue(edited.isSuccess)

        // Also verify Mock Interview sync persists alongside Live sessions
        val mockSession = MockInterviewSession(
            id = "mock-abc-1",
            settings = MockInterviewSettings(role = "Kotlin 架构师", questionCount = 5, language = "zh-CN"),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(MockInterviewQuestion("q1", "请介绍协程调度原理", "technical")),
            answers = mapOf("q1" to "我使用 Dispatchers.IO 和结构化并发管理任务生命周期。"),
            updatedAt = now + 2_000L,
        )
        assertTrue(controller.syncMockSession(mockSession))

        // Simulate full app process restart by creating a new controller on the same directory
        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 5_000L })
        assertEquals(2, restarted.state.value.sessions.size)
        val restoredLive = restarted.sessionById(sessionId)!!
        assertEquals("字节跳动", restoredLive.company)
        assertEquals("Android 高级工程师", restoredLive.position)
        assertEquals("技术一面", restoredLive.round)
        assertEquals(1, restoredLive.turns.size)
        assertEquals("Redis 缓存穿透如何解决？", restoredLive.turns.single().question)
        assertEquals(sessionId, restarted.state.value.activeLiveSessionId)

        val restoredMock = restarted.sessionById(InterviewHistoryController.mockSessionHistoryId("mock-abc-1"))!!
        assertEquals(InterviewSessionKind.MOCK, restoredMock.kind)
        assertEquals("Kotlin 架构师", restoredMock.position)
        assertEquals(CandidateAnswerSource.MOCK_USER_ANSWER, restoredMock.turns.single().candidateAnswerSource)
        assertTrue(restoredMock.turns.single().hasCandidateAnswerEvidence)
    }

    @Test
    fun his03TranscriptTimelineRequiresExplicitAuthorizationBeforePersisting() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })

        // Default must be FALSE (opt-in only)
        assertFalse(controller.isTranscriptTimelineAuthorized())

        val token = controller.captureLiveWriteToken()
        assertFalse(
            controller.recordTranscriptEntry(
                token = token,
                entry = HistoryTranscriptEntry(
                    id = "tr-unauth-1",
                    timestampEpochMs = now,
                    source = TranscriptEntrySource.LOCAL_ASR,
                    speaker = SpeakerIdentity.OTHER,
                    rawText = "未授权期间的语音转写",
                    correctedText = "未授权期间的语音转写",
                ),
            ),
        )
        assertTrue(controller.state.value.sessions.isEmpty())

        // Explicitly authorize transcript timeline storage
        controller.setTranscriptTimelineAuthorized(true)
        assertTrue(controller.isTranscriptTimelineAuthorized())
        val authorizedToken = controller.captureTranscriptWriteToken()

        assertTrue(
            controller.recordTranscriptEntry(
                token = authorizedToken,
                entry = HistoryTranscriptEntry(
                    id = "tr-auth-1",
                    timestampEpochMs = now + 500L,
                    source = TranscriptEntrySource.DOUBAO_ASR,
                    speaker = SpeakerIdentity.OTHER,
                    rawText = "请介绍一下瑞迪斯集群",
                    correctedText = "请介绍一下 Redis 集群",
                ),
            ),
        )

        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 1_000L })
        assertTrue(restarted.isTranscriptTimelineAuthorized())
        val savedSession = restarted.state.value.sessions.single()
        assertTrue(savedSession.transcriptAuthorized)
        assertEquals(1, savedSession.transcriptTimeline.size)
        val entry = savedSession.transcriptTimeline.single()
        assertEquals(now + 500L, entry.timestampEpochMs)
        assertEquals(TranscriptEntrySource.DOUBAO_ASR, entry.source)
        assertEquals(SpeakerIdentity.OTHER, entry.speaker)
        assertEquals("请介绍一下瑞迪斯集群", entry.rawText)
        assertEquals("请介绍一下 Redis 集群", entry.correctedText)
    }

    @Test
    fun his04To06ManualAiReviewStrictlySeparatesAiSuggestionsAndForbidsInferenceWithoutEvidence() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val token = controller.captureLiveWriteToken()

        controller.recordLiveTurn(
            token,
            HistoryTurnRecord(
                id = "t1",
                timestampEpochMs = now,
                question = "JVM 垃圾回收有哪些常见算法？",
                aiSuggestedAnswer = "常见算法包括标记清除、复制、标记整理和分代收集。",
            ),
        )
        controller.recordLiveTurn(
            token,
            HistoryTurnRecord(
                id = "t2",
                timestampEpochMs = now + 1_000L,
                question = "MySQL 聚簇索引与二级索引区别？",
                aiSuggestedAnswer = "InnoDB 主键索引叶子节点存整行，二级索引存主键值需回表。",
            ),
        )
        val sessionId = controller.activeLiveSession()!!.id

        // Verify prompt strictly separates AI suggestion from candidate actual answer
        val promptBeforeSupplement = buildSessionReviewPrompt(controller.sessionById(sessionId)!!, "zh-CN")
        assertTrue(promptBeforeSupplement.contains("<ai_suggested_answer"))
        assertTrue(promptBeforeSupplement.contains("<candidate_actual_answer"))
        assertTrue(promptBeforeSupplement.contains(NO_CANDIDATE_ANSWER_SENTINEL))

        // Even if an LLM erroneously claims "recorded" and fabricates strengths when 0 answers exist,
        // code-level guardrails MUST enforce NO_EVIDENCE and strip fabricated strengths!
        val fakeMisbehavingModelJson = JSONObject().apply {
            put("overallSummary", "本场考察了 JVM 与 MySQL 基础。")
            put("evidenceNotice", "")
            put("strengths", JSONArray(listOf("回答流利准确")))
            put("gapsAndRisks", JSONArray(listOf("需要补充实战调优案例")))
            put("actionItems", JSONArray(listOf("整理线上 GC 调优数据")))
            put(
                "questionReviews",
                JSONArray().apply {
                    put(
                        JSONObject()
                            .put("turnId", "t1")
                            .put("evidenceStatus", "recorded") // intentionally wrong from model
                            .put("assessment", "建议覆盖 G1 与 ZGC 停顿差异。")
                            .put("improvementSuggestions", JSONArray(listOf("补充 GC 日志分析")))
                            .put("followUpRecommendations", JSONArray(listOf("SafePoint 原理"))),
                    )
                    put(
                        JSONObject()
                            .put("turnId", "t2")
                            .put("evidenceStatus", "recorded") // intentionally wrong from model
                            .put("assessment", "建议结合覆盖索引说明避免回表。")
                            .put("improvementSuggestions", JSONArray(listOf("举例说明联合索引最左前缀")))
                            .put("followUpRecommendations", JSONArray(listOf("索引下推 ICP"))),
                    )
                },
            )
        }.toString()

        val triggered = controller.triggerAiReview(
            sessionId = sessionId,
            credentials = testCredentials(),
            runnerOverride = { _, _, _, onResult ->
                onResult(Result.success(fakeMisbehavingModelJson))
                object : SessionReviewRequestHandle {
                    override fun cancel() = Unit
                }
            },
        )
        assertTrue(triggered)

        val reviewNoEvidence = controller.sessionById(sessionId)!!.aiReview!!
        assertTrue("Strengths must be stripped when zero candidate answers are recorded", reviewNoEvidence.strengths.isEmpty())
        assertTrue(reviewNoEvidence.questionReviews.all { it.evidenceStatus == AnswerEvidenceStatus.NO_EVIDENCE })
        assertTrue(reviewNoEvidence.questionReviews.all { it.assessment.contains("无本人作答证据") })
        assertTrue(reviewNoEvidence.evidenceNotice.contains("未记录本人实际回答"))

        // Now candidate manually supplements actual answer for t1 only (HIS-06)
        now += 5_000L
        assertTrue(
            controller.updateCandidateActualAnswer(
                sessionId = sessionId,
                turnId = "t1",
                actualAnswer = "我当时重点讲了 G1 的 Region 划分和 Mixed GC，忘记讲 ZGC 染色指针。",
            ).isSuccess,
        )

        val afterSupplement = controller.sessionById(sessionId)!!
        assertEquals("常见算法包括标记清除、复制、标记整理和分代收集。", afterSupplement.turns[0].aiSuggestedAnswer)
        assertEquals("我当时重点讲了 G1 的 Region 划分和 Mixed GC，忘记讲 ZGC 染色指针。", afterSupplement.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, afterSupplement.turns[0].candidateAnswerSource)
        assertFalse(afterSupplement.turns[1].hasCandidateAnswerEvidence)

        // Re-run review -> t1 becomes RECORDED while t2 stays NO_EVIDENCE.
        // Under partial evidence, unanchored generic praise ("回答流利准确") MUST be rejected,
        // while verifiably grounded t1 strengths ("第1题清晰阐述了 G1 Region 划分与 Mixed GC") are preserved!
        val partialGroundedJson = JSONObject(fakeMisbehavingModelJson).apply {
            put("strengths", JSONArray(listOf("回答流利准确", "第1题清晰阐述了 G1 Region 划分与 Mixed GC")))
        }.toString()
        controller.triggerAiReview(
            sessionId = sessionId,
            credentials = testCredentials(),
            runnerOverride = { _, _, _, onResult ->
                onResult(Result.success(partialGroundedJson))
                object : SessionReviewRequestHandle {
                    override fun cancel() = Unit
                }
            },
        )
        val reviewPartial = controller.sessionById(sessionId)!!.aiReview!!
        assertEquals(AnswerEvidenceStatus.RECORDED, reviewPartial.questionReviews[0].evidenceStatus)
        assertEquals(AnswerEvidenceStatus.NO_EVIDENCE, reviewPartial.questionReviews[1].evidenceStatus)
        assertEquals(listOf("第1题清晰阐述了 G1 Region 划分与 Mixed GC"), reviewPartial.strengths)
    }

    @Test
    fun his07FullTextSearchMatchesAllFieldsAndFiltersByKind() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        controller.setTranscriptTimelineAuthorized(true)

        val token = controller.captureLiveWriteToken()
        controller.recordLiveTurn(
            token,
            HistoryTurnRecord(
                id = "t1",
                timestampEpochMs = now,
                question = "Kafka 如何避免消息重复消费？",
                aiSuggestedAnswer = "使用幂等键与数据库唯一约束去重。",
                candidateActualAnswer = "我在支付服务中用 Redis Lua 做了幂等校验。",
                candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
            ),
        )
        controller.recordTranscriptEntry(
            token,
            HistoryTranscriptEntry(
                id = "tr1",
                timestampEpochMs = now + 100,
                source = TranscriptEntrySource.LOCAL_ASR,
                speaker = SpeakerIdentity.OTHER,
                rawText = "线上高峰 QPS 是多少",
                correctedText = "线上高峰 QPS 是多少",
            ),
        )
        val liveId = controller.activeLiveSession()!!.id
        controller.updateSessionMetadata(liveId, "美团", "Java 后端", "二面")

        controller.syncMockSession(
            MockInterviewSession(
                id = "m1",
                settings = MockInterviewSettings(role = "Android 开发", questionCount = 5, language = "zh-CN"),
                questions = listOf(MockInterviewQuestion("q1", "Compose 重组优化方案", "technical")),
                answers = mapOf("q1" to "使用 Immutable 注解和 remember 稳定状态。"),
                updatedAt = now + 500,
            ),
        )

        val liveMatch = controller.search("美团 Redis Lua")
        assertEquals(1, liveMatch.size)
        assertEquals(liveId, liveMatch.single().session.id)
        assertTrue(HistorySearchField.METADATA in liveMatch.single().matchedFields)
        assertTrue(HistorySearchField.CANDIDATE_ANSWER in liveMatch.single().matchedFields)
        assertTrue(liveMatch.single().snippet.isNotBlank())

        val transcriptMatch = controller.search("高峰 QPS")
        assertEquals(1, transcriptMatch.size)
        assertTrue(HistorySearchField.TRANSCRIPT in transcriptMatch.single().matchedFields)

        val mockOnly = controller.search("Compose", kindFilter = InterviewSessionKind.MOCK)
        assertEquals(1, mockOnly.size)
        assertEquals(InterviewSessionKind.MOCK, mockOnly.single().session.kind)
        assertTrue(controller.search("Compose", kindFilter = InterviewSessionKind.LIVE).isEmpty())
    }

    @Test
    fun his08MarkdownJsonAndMultiPageChinesePdfPlanningAreComplete() {
        val now = 1_700_000_000_000L
        val turns = (1..12).map { i ->
            HistoryTurnRecord(
                id = "t-$i",
                timestampEpochMs = now + i * 1_000L,
                question = "第 $i 题：在高并发微服务场景下如何设计限流、熔断与降级策略？",
                aiSuggestedAnswer = "建议采用令牌桶结合滑动窗口限流，并配置多级熔断与本地兜底缓存。".repeat(3),
                candidateActualAnswer = if (i % 2 == 0) "我在订单链路中采用 Sentinel 实现了热点参数限流。" else "",
                candidateAnswerSource = if (i % 2 == 0) CandidateAnswerSource.MANUAL_SUPPLEMENT else CandidateAnswerSource.NONE,
            )
        }
        val session = InterviewHistorySession(
            id = "sess-export-1",
            kind = InterviewSessionKind.LIVE,
            company = "腾讯",
            position = "后台开发工程师",
            round = "三面",
            language = "zh-CN",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 20_000L,
            transcriptAuthorized = true,
            turns = turns,
            transcriptTimeline = listOf(
                HistoryTranscriptEntry(
                    id = "tr-1",
                    timestampEpochMs = now + 500L,
                    source = TranscriptEntrySource.LOCAL_ASR,
                    speaker = SpeakerIdentity.OTHER,
                    rawText = "请介绍高并发限流方案",
                    correctedText = "请介绍高并发限流方案",
                ),
            ),
        )

        val md = InterviewHistoryExporter.exportMarkdown(session, useChinese = true, timeZone = TimeZone.getTimeZone("Asia/Shanghai"))
        assertTrue(md.contains("# 腾讯 · 后台开发工程师 · 三面"))
        assertTrue(md.contains("AI 建议回答（非本人实际作答）"))
        assertTrue(md.contains("未记录本人实际回答"))
        assertTrue(md.contains("我在订单链路中采用 Sentinel"))
        assertTrue(md.contains("本地 SenseVoice"))

        val json = InterviewHistoryExporter.exportSessionJson(session, appVersion = "0.0.8")
        val parsed = JSONObject(json)
        assertEquals(HistoryLimits.SESSION_EXPORT_FORMAT, parsed.getString("format"))
        assertFalse(parsed.getBoolean("includesCredentials"))
        assertEquals(12, parsed.getJSONObject("session").getJSONArray("turns").length())

        val blocks = InterviewHistoryExporter.buildPdfBlocks(session, useChinese = true)
        val pages = InterviewHistoryExporter.planPages(
            blocks = blocks,
            maxHeightPerPage = 700,
            measureBlockHeight = { block -> 20 + (block.text.length / 28) * 16 },
        )
        assertTrue("Long Chinese session must paginate across >= 2 pages", pages.size >= 2)
        assertEquals(pages.size, pages.first().totalPages)
        assertEquals(pages.size, pages.last().pageNumber)
    }

    @Test
    fun his09CrossDeviceBackupValidatesRejectsCorruptMergesIdempotentlyAndPreservesOldDataOnFailure() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val sourceDir = File(dir, "deviceA").apply { mkdirs() }
        val targetDir = File(dir, "deviceB").apply { mkdirs() }

        val deviceA = InterviewHistoryController(InterviewHistoryStore(sourceDir), nowProvider = { now })
        val tokA = deviceA.captureLiveWriteToken()
        deviceA.recordLiveTurn(
            tokA,
            HistoryTurnRecord(
                id = "turn-shared",
                timestampEpochMs = now,
                question = "TCP 四次挥手为什么需要 TIME_WAIT？",
                aiSuggestedAnswer = "确保最后一个 ACK 到达并防止旧连接报文干扰。",
                candidateActualAnswer = "我解释了 2MSL 等待时间和旧报文消逝。",
                candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                candidateAnswerUpdatedAtEpochMs = now + 500L,
            ),
        )
        val sharedId = deviceA.activeLiveSession()!!.id
        deviceA.updateSessionMetadata(sharedId, "阿里", "网络研发", "一面")

        val backupJson = deviceA.exportBackupJson(appVersion = "0.0.8")
        val backupObj = JSONObject(backupJson)
        assertEquals(HistoryLimits.BACKUP_BUNDLE_FORMAT, backupObj.getString("format"))
        assertFalse(backupObj.getBoolean("includesCredentials"))
        assertTrue(backupObj.getString("privacyNotice").contains("Plaintext"))
        assertTrue(backupObj.getString("sha256").length == 64)

        // Device B starts with an existing local session
        val deviceB = InterviewHistoryController(InterviewHistoryStore(targetDir), nowProvider = { now })
        val tokB = deviceB.captureLiveWriteToken()
        deviceB.recordLiveTurn(
            tokB,
            HistoryTurnRecord(
                id = "turn-local",
                timestampEpochMs = now,
                question = "Android Binder 机制原理？",
                aiSuggestedAnswer = "基于 mmap 一次拷贝实现跨进程通信。",
            ),
        )
        val localId = deviceB.activeLiveSession()!!.id

        // 1. Validation rejections (empty, malformed, wrong format, tampered sha256, oversized, path traversal)
        assertTrue(deviceB.previewBackupRestore(ByteArray(0)).isFailure)
        assertTrue(deviceB.previewBackupRestore("not-json".toByteArray()).isFailure)
        assertTrue(deviceB.previewBackupRestore("""{"format":"wrong","schemaVersion":1,"sessions":[]}""".toByteArray()).isFailure)
        assertTrue(deviceB.previewBackupRestore(backupJson.replace("TIME_WAIT", "TAMPERED").toByteArray()).isFailure)
        assertTrue(
            InterviewHistoryBackupCodec.readBoundedBytes(
                ByteArrayInputStream(ByteArray(1024)),
                maxBytes = 128,
            ).isFailure,
        )
        val badIdBackup = JSONObject().apply {
            put("format", HistoryLimits.BACKUP_BUNDLE_FORMAT)
            put("schemaVersion", HistoryLimits.SCHEMA_VERSION)
            put(
                "sessions",
                JSONArray().put(
                    JSONObject()
                        .put("schemaVersion", 1)
                        .put("id", "../escape")
                        .put("turns", JSONArray()),
                ),
            )
        }.toString()
        assertTrue(deviceB.previewBackupRestore(badIdBackup.toByteArray()).isFailure)

        // Existing Device B data must be completely untouched after failed validations
        assertEquals(1, deviceB.state.value.sessions.size)
        assertEquals(localId, deviceB.state.value.sessions.single().id)

        // 2. Successful restore + idempotent re-restore
        val preview1 = deviceB.previewBackupRestore(backupJson.toByteArray(StandardCharsets.UTF_8)).getOrThrow()
        assertEquals(1, preview1.addedCount)
        assertEquals(0, preview1.mergedCount)
        val outcome1 = deviceB.applyBackupRestore(preview1).getOrThrow()
        assertEquals(1, outcome1.addedCount)
        assertEquals(2, deviceB.state.value.sessions.size)

        // Re-importing the exact same backup must be 100% idempotent (0 added, 0 merged, 1 unchanged)
        val preview2 = deviceB.previewBackupRestore(backupJson.toByteArray(StandardCharsets.UTF_8)).getOrThrow()
        assertEquals(0, preview2.addedCount)
        assertEquals(0, preview2.mergedCount)
        assertEquals(1, preview2.unchangedCount)
        val outcome2 = deviceB.applyBackupRestore(preview2).getOrThrow()
        assertEquals(0, outcome2.addedCount)
        assertEquals(2, deviceB.state.value.sessions.size)

        // 3. Failure-safe rollback when storage write throws mid-restore
        val failOnSecondWrite = AtomicInteger(0)
        val flakyStore = InterviewHistoryStore(
            storageDir = targetDir,
            atomicFileWriter = { file, bytes ->
                if (failOnSecondWrite.incrementAndGet() >= 1) {
                    throw IOException("Simulated disk full during restore")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val flakyController = InterviewHistoryController(flakyStore, nowProvider = { now })
        val anotherSession = InterviewHistorySession(
            id = "sess-new-fail",
            turns = listOf(HistoryTurnRecord(id = "tf1", question = "新题")),
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        val failingBackup = InterviewHistoryBackupCodec.exportBackupJson(listOf(anotherSession))
        val failPreview = flakyController.previewBackupRestore(failingBackup.toByteArray()).getOrThrow()
        assertTrue(flakyController.applyBackupRestore(failPreview).isFailure)

        // Verify original 2 sessions on disk remain intact and readable
        val reloadedClean = InterviewHistoryController(InterviewHistoryStore(targetDir), nowProvider = { now })
        assertEquals(2, reloadedClean.state.value.sessions.size)
        assertNotNull(reloadedClean.sessionById(localId))
        assertNotNull(reloadedClean.sessionById(sharedId))
        assertNull(reloadedClean.sessionById("sess-new-fail"))
    }

    @Test
    fun his10DeleteRetentionDisableRecordingAndAsyncCallbacksNeverRevive() = withTempDir { dir ->
        val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
        var now = 1_700_000_000_000L
        val store = InterviewHistoryStore(dir)
        val controller = InterviewHistoryController(store, nowProvider = { now })

        // Create an old session (40 days ago) and a recent session (2 days ago)
        val oldSession = InterviewHistorySession(
            id = "sess-old-40d",
            startedAtEpochMs = now - 40 * dayMs,
            updatedAtEpochMs = now - 40 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "old-t1", question = "旧题")),
        )
        val recentSession = InterviewHistorySession(
            id = "sess-recent-2d",
            startedAtEpochMs = now - 2 * dayMs,
            updatedAtEpochMs = now - 2 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "rec-t1", question = "新题")),
        )
        assertTrue(store.saveSession(oldSession).isSuccess)
        assertTrue(store.saveSession(recentSession).isSuccess)

        val reloaded = InterviewHistoryController(store, nowProvider = { now })
        assertEquals(2, reloaded.state.value.sessions.size)

        // 1. Retention policy 30 days purges 40-day-old session immediately
        val retentionResult = reloaded.setRetentionPolicy(HistoryRetentionPolicy.DAYS_30)
        assertTrue(retentionResult.isCompleteSuccess)
        assertEquals(1, retentionResult.purgedCount)
        assertEquals(0, retentionResult.failedDeleteCount)
        assertEquals(1, reloaded.state.value.sessions.size)
        assertFalse(store.hasSessionFile("sess-old-40d"))
        assertTrue(store.hasSessionFile("sess-recent-2d"))

        // 2. Async AI review callback arriving AFTER confirmed delete MUST NOT revive deleted session
        var delayedReviewCallback: ((Result<String>) -> Unit)? = null
        var cancelCalled = false
        assertTrue(
            reloaded.triggerAiReview(
                sessionId = "sess-recent-2d",
                credentials = testCredentials(),
                runnerOverride = { _, _, _, onResult ->
                    delayedReviewCallback = onResult
                    object : SessionReviewRequestHandle {
                        override fun cancel() {
                            cancelCalled = true
                        }
                    }
                },
            ),
        )
        assertTrue(reloaded.deleteSession("sess-recent-2d"))
        assertTrue("Deleting session must cancel active review handle", cancelCalled)
        assertFalse(store.hasSessionFile("sess-recent-2d"))

        // Now fire the late async callback anyway
        delayedReviewCallback?.invoke(
            Result.success(
                """{"overallSummary":"Late","evidenceNotice":"","strengths":[],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"rec-t1","evidenceStatus":"no_evidence","assessment":"late"}]}""",
            ),
        )
        assertFalse("Late review callback must NOT revive deleted session file", store.hasSessionFile("sess-recent-2d"))
        assertNull(reloaded.sessionById("sess-recent-2d"))

        // 3. Async live turn callback arriving AFTER delete MUST NOT revive deleted session
        val liveToken = reloaded.captureLiveWriteToken()!!
        reloaded.recordLiveTurn(liveToken, HistoryTurnRecord(id = "live-1", question = "首题", aiSuggestedAnswer = "建议"))
        val liveId = reloaded.activeLiveSession()!!.id
        val inFlightToken = reloaded.captureLiveWriteToken()!!
        assertTrue(reloaded.deleteSession(liveId))
        assertFalse(
            reloaded.recordLiveTurn(
                inFlightToken,
                HistoryTurnRecord(id = "live-2", question = "迟到回调题", aiSuggestedAnswer = "迟到建议"),
            ),
        )
        assertFalse(store.hasSessionFile(liveId))
        assertNull(reloaded.sessionById(liveId))

        // 4. Disabling recording immediately stops disk writes & blocks in-flight callbacks
        val tokenBeforeDisable = reloaded.captureLiveWriteToken()!!
        reloaded.setRecordingEnabled(false)
        assertFalse(reloaded.isRecordingEnabled())
        assertNull(reloaded.captureLiveWriteToken())
        assertFalse(
            reloaded.recordLiveTurn(
                tokenBeforeDisable,
                HistoryTurnRecord(id = "live-off", question = "关闭记录后不应落盘"),
            ),
        )
        assertFalse(
            reloaded.syncMockSession(
                MockInterviewSession(
                    id = "mock-off",
                    questions = listOf(MockInterviewQuestion("q1", "不应同步", "general")),
                ),
            ),
        )
        assertTrue(reloaded.state.value.sessions.isEmpty())
    }

    @Test
    fun p1MockWriteTokensBlockedWhenRecordingDisabledAndStaleAfterReEnable() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val mockSession = MockInterviewSession(
            id = "mock-async-1",
            settings = MockInterviewSettings(role = "Android 工程师", questionCount = 5, language = "zh-CN"),
            questions = listOf(MockInterviewQuestion("q1", "Binder 原理？", "technical")),
            updatedAt = now,
        )

        // Capture token while recording is ON, then toggle OFF -> ON before late async callback finishes
        val tokenBeforeToggle = controller.captureMockWriteToken(mockSession.id)
        assertNotNull(tokenBeforeToggle)
        assertTrue(controller.setRecordingEnabled(false).isSuccess)
        assertFalse(controller.canPersistMockWrite(mockSession.id, tokenBeforeToggle))
        assertFalse(controller.canPersistMockWrite(mockSession.id, null))
        assertFalse(controller.syncMockSession(mockSession, tokenBeforeToggle))
        assertFalse(controller.syncMockSession(mockSession, null))

        // Even after re-enabling recording, the old token from before disable MUST remain rejected!
        assertTrue(controller.setRecordingEnabled(true).isSuccess)
        assertFalse(controller.canPersistMockWrite(mockSession.id, tokenBeforeToggle))
        assertFalse(controller.syncMockSession(mockSession, tokenBeforeToggle))
        assertTrue(controller.state.value.sessions.isEmpty())

        // Fresh token captured AFTER re-enable succeeds cleanly
        val freshToken = controller.captureMockWriteToken(mockSession.id)
        assertNotNull(freshToken)
        assertTrue(controller.canPersistMockWrite(mockSession.id, freshToken))
        assertTrue(controller.syncMockSession(mockSession, freshToken))
        assertEquals(1, controller.state.value.sessions.size)
    }

    @Test
    fun liveWriteRequiresTokenCapturedBeforeRecordingToggleAndRejectsDeletedSession() = withTempDir { dir ->
        val controller = InterviewHistoryController(InterviewHistoryStore(dir))
        val token = controller.captureLiveWriteToken()!!
        assertTrue(controller.setRecordingEnabled(false).isSuccess)
        assertTrue(controller.setRecordingEnabled(true).isSuccess)
        assertFalse(controller.recordLiveTurn(token, HistoryTurnRecord(id = "late", question = "迟到回答")))
        assertFalse(controller.recordLiveTurn(null, HistoryTurnRecord(id = "missing-token", question = "无令牌")))

        val freshToken = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(freshToken, HistoryTurnRecord(id = "saved", question = "正常保存")))
        val sessionId = controller.activeLiveSession()!!.id
        val deletedToken = controller.captureLiveWriteToken()!!
        assertTrue(controller.deleteSession(sessionId))
        assertFalse(controller.recordLiveTurn(deletedToken, HistoryTurnRecord(id = "revived", question = "删除后迟到")))
        assertNull(controller.sessionById(sessionId))
    }

    @Test
    fun clearedAnswerSurvivesOldBackupReimportRestartAndDropsStaleReview() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val store = InterviewHistoryStore(dir)
        val source = InterviewHistorySession(
            id = "sess-backup-clear",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(HistoryTurnRecord(
                id = "turn-clear",
                question = "旧问题",
                candidateActualAnswer = "旧回答",
                candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                candidateAnswerUpdatedAtEpochMs = now,
            )),
            aiReview = SessionAiReview(
                generatedAtEpochMs = now,
                providerLabel = "test",
                overallSummary = "旧复盘",
                evidenceNotice = "记录本人回答",
                questionReviews = listOf(QuestionReviewItem("turn-clear", AnswerEvidenceStatus.RECORDED, "旧评价")),
            ),
        )
        val backup = InterviewHistoryBackupCodec.exportBackupJson(listOf(source), exportedAtEpochMs = now)
        store.saveSession(source).getOrThrow()
        val controller = InterviewHistoryController(store, nowProvider = { now })
        assertTrue(controller.updateCandidateActualAnswer("sess-backup-clear", "turn-clear", "").isSuccess)

        repeat(2) {
            val preview = controller.previewBackupRestore(backup.toByteArray()).getOrThrow()
            controller.applyBackupRestore(preview).getOrThrow()
            val currentTurn = controller.sessionById("sess-backup-clear")!!.turns.single()
            assertEquals("", currentTurn.candidateActualAnswer)
            assertEquals(CandidateAnswerSource.NONE, currentTurn.candidateAnswerSource)
            assertEquals(now, currentTurn.candidateAnswerUpdatedAtEpochMs)
            assertNull(controller.sessionById("sess-backup-clear")!!.aiReview)
        }

        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertEquals("", restarted.sessionById("sess-backup-clear")!!.turns.single().candidateActualAnswer)
        assertNull(restarted.sessionById("sess-backup-clear")!!.aiReview)
    }

    @Test
    fun addingQuestionInvalidatesSavedAndInFlightReviews() = withTempDir { dir ->
        val store = InterviewHistoryStore(dir)
        val source = InterviewHistorySession(
            id = "review-turns-change",
            turns = listOf(HistoryTurnRecord(id = "q1", question = "初始问题")),
            aiReview = SessionAiReview(1L, "test", "旧复盘", "notice", questionReviews = listOf(
                QuestionReviewItem("q1", AnswerEvidenceStatus.NO_EVIDENCE, "旧评价"),
            )),
        )
        store.saveSession(source).getOrThrow()
        store.saveSettings(HistorySettings(activeLiveSessionId = source.id)).getOrThrow()
        val controller = InterviewHistoryController(store)
        var late: ((Result<String>) -> Unit)? = null
        assertTrue(controller.triggerAiReview("review-turns-change", testCredentials(), runnerOverride = { _, _, _, callback ->
            late = callback
            object : SessionReviewRequestHandle { override fun cancel() = Unit }
        }))
        val token = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(token, HistoryTurnRecord(id = "q2", question = "新增问题")))
        assertNull(controller.sessionById("review-turns-change")!!.aiReview)
        late?.invoke(Result.success("""{"overallSummary":"迟到","evidenceNotice":"","questionReviews":[{"turnId":"q1","evidenceStatus":"no_evidence","assessment":"late"}]}"""))
        assertNull(controller.sessionById("review-turns-change")!!.aiReview)
    }

    @Test
    fun explicitAnswerClearWinsEqualAndClockSkewedBackupMergesInEitherDirection() {
        val editedAt = 1_700_000_000_000L
        val answered = HistoryTurnRecord(
            id = "same-turn", question = "题目", candidateActualAnswer = "已回答",
            candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
            candidateAnswerUpdatedAtEpochMs = editedAt,
        )
        val cleared = answered.copy(candidateActualAnswer = "", candidateAnswerSource = CandidateAnswerSource.NONE)
        val original = InterviewHistorySession(id = "merge-clear", turns = listOf(answered), updatedAtEpochMs = editedAt)
        val clearedSession = original.copy(turns = listOf(cleared), updatedAtEpochMs = editedAt)
        val oldAnswerBackup = InterviewHistoryBackupCodec.exportBackupJson(listOf(original))
        val clearBackup = InterviewHistoryBackupCodec.exportBackupJson(listOf(clearedSession))
        val clearedLocal = InterviewHistoryBackupCodec.previewRestore(oldAnswerBackup.toByteArray(), listOf(clearedSession)).getOrThrow()
            .mergedSessions.single().turns.single()
        val clearedIncoming = InterviewHistoryBackupCodec.previewRestore(clearBackup.toByteArray(), listOf(original)).getOrThrow()
            .mergedSessions.single().turns.single()
        assertEquals("", clearedLocal.candidateActualAnswer)
        assertEquals("", clearedIncoming.candidateActualAnswer)

        val futureAnswer = answered.copy(candidateAnswerUpdatedAtEpochMs = editedAt + 86_400_000L)
        val skewed = InterviewHistoryBackupCodec.previewRestore(
            InterviewHistoryBackupCodec.exportBackupJson(listOf(original.copy(turns = listOf(futureAnswer)))).toByteArray(),
            listOf(clearedSession),
        ).getOrThrow().mergedSessions.single().turns.single()
        assertEquals("", skewed.candidateActualAnswer)
    }

    @Test
    fun transcriptFinalizationCarriesAuthorizationSnapshotAcrossDelayedConsumption() = withTempDir { dir ->
        val controller = InterviewHistoryController(InterviewHistoryStore(dir))
        assertTrue(controller.setTranscriptTimelineAuthorized(true).isSuccess)
        TranscriptStore.setHistoryTokenProvider(controller::captureTranscriptWriteToken)
        try {
            val generation = TranscriptStore.begin()
            TranscriptStore.update(generation) { it.copy(finalized = listOf("遅延转写"), finalizedCount = it.finalizedCount + 1) }
            val token = TranscriptStore.state.value.finalizedHistoryTokens.single()
            assertNotNull(token)
            assertTrue(controller.setTranscriptTimelineAuthorized(false).isSuccess)
            assertTrue(controller.setTranscriptTimelineAuthorized(true).isSuccess)
            assertFalse(controller.recordTranscriptEntry(token, HistoryTranscriptEntry(
                id = "delayed-final", timestampEpochMs = 1L, rawText = "遅延转写", correctedText = "延迟转写",
            )))
            assertTrue(controller.state.value.sessions.isEmpty())
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
        }
    }

    @Test
    fun backupRequiresValidSha256AndPendingMockDeleteRetriesAfterRestart() = withTempDir { dir ->
        val store = InterviewHistoryStore(dir)
        val session = InterviewHistorySession(
            id = InterviewHistoryController.mockSessionHistoryId("exact-id"),
            kind = InterviewSessionKind.MOCK,
            sourceMockSessionId = "exact-id",
            turns = listOf(HistoryTurnRecord(id = "q", question = "问题")),
        )
        store.saveSession(session).getOrThrow()
        var legacyDeleteCount = 0
        var allowDelete = false
        val controller = InterviewHistoryController(store, deleteLegacyMockSession = { exactId, _ ->
            assertEquals("exact-id", exactId)
            legacyDeleteCount++
            allowDelete
        })
        assertFalse(controller.deleteSession(session.id))
        assertEquals(setOf("exact-id"), controller.state.value.sessions.let { store.loadSettingsResult(false, false).settings.pendingLegacyMockDeletes })
        val restartedWhileFailing = InterviewHistoryController(store, deleteLegacyMockSession = { _, _ -> legacyDeleteCount++; false })
        assertTrue(restartedWhileFailing.state.value.lastError.orEmpty().contains("待清理"))
        allowDelete = true
        val restartedAfterRetry = InterviewHistoryController(store, deleteLegacyMockSession = { _, _ -> true })
        assertTrue(restartedAfterRetry.state.value.sessions.isEmpty())
        assertEquals(2, legacyDeleteCount)

        val validBackup = InterviewHistoryBackupCodec.exportBackupJson(listOf(session))
        val root = JSONObject(validBackup)
        root.remove("sha256")
        assertTrue(InterviewHistoryBackupCodec.previewRestore(root.toString().toByteArray(), emptyList()).isFailure)
        root.put("sha256", "")
        assertTrue(InterviewHistoryBackupCodec.previewRestore(root.toString().toByteArray(), emptyList()).isFailure)
        root.put("sha256", "z".repeat(64))
        assertTrue(InterviewHistoryBackupCodec.previewRestore(root.toString().toByteArray(), emptyList()).isFailure)
    }

    @Test
    fun interruptedRestoreRecoversPreviousSessionsBeforeReloading() = withTempDir { dir ->
        val baseStore = InterviewHistoryStore(dir)
        val original = listOf("restore-a", "restore-b").map { id ->
            InterviewHistorySession(id = id, turns = listOf(HistoryTurnRecord(id = "q-$id", question = "原始 $id")))
        }
        original.forEach { baseStore.saveSession(it).getOrThrow() }
        val writes = AtomicInteger()
        val flakyStore = InterviewHistoryStore(dir, atomicFileWriter = { target, bytes ->
            when (writes.incrementAndGet()) {
                4, 5 -> throw IOException("injected mid-restore and rollback failure")
                else -> InterviewHistoryStore.defaultAtomicWrite(target, bytes)
            }
        })
        val controller = InterviewHistoryController(flakyStore)
        val replacement = original.map { it.copy(turns = listOf(HistoryTurnRecord(id = "new-${it.id}", question = "未提交"))) }
        val backup = InterviewHistoryBackupCodec.exportBackupJson(replacement)
        val preview = controller.previewBackupRestore(backup.toByteArray()).getOrThrow()
        assertTrue(controller.applyBackupRestore(preview).isFailure)

        val restarted = InterviewHistoryController(InterviewHistoryStore(dir))
        original.forEach { expected ->
            assertEquals(expected.turns.single().question, restarted.sessionById(expected.id)?.turns?.single()?.question)
        }
        assertFalse(File(dir, "restore_in_progress").exists())
    }

    @Test
    fun p1DeleteAndRetentionSyncLegacyMockStoreAndReportFailures() = withTempDir { dir ->
        val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
        val now = 1_700_000_000_000L
        val legacyDeletedIds = mutableListOf<Pair<String?, String>>()
        var allowLegacyDelete = true

        val controller = InterviewHistoryController(
            store = InterviewHistoryStore(dir),
            nowProvider = { now },
            deleteLegacyMockSession = { exactMockId, historyId ->
                if (!allowLegacyDelete) return@InterviewHistoryController false
                legacyDeletedIds += exactMockId to historyId
                true
            },
        )
        val oldMock = MockInterviewSession(
            id = "orig-mock-old",
            settings = MockInterviewSettings(role = "后端", questionCount = 5, language = "zh-CN"),
            questions = listOf(MockInterviewQuestion("q1", "旧模拟题", "technical")),
            updatedAt = now - 20 * dayMs,
        )
        val recentMock = MockInterviewSession(
            id = "orig-mock-recent",
            settings = MockInterviewSettings(role = "前端", questionCount = 5, language = "zh-CN"),
            questions = listOf(MockInterviewQuestion("q1", "新模拟题", "technical")),
            updatedAt = now - dayMs,
        )
        assertTrue(controller.syncMockSession(oldMock))
        assertTrue(controller.syncMockSession(recentMock))

        // Retention purge deletes oldMock in BOTH unified store and legacy mock store (using exact sourceMockSessionId)
        val retention = controller.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7)
        assertTrue(retention.isCompleteSuccess)
        assertEquals(1, retention.purgedCount)
        assertEquals(listOf("orig-mock-old" to InterviewHistoryController.mockSessionHistoryId("orig-mock-old")), legacyDeletedIds)

        // Late sync for purged mock session must be rejected (no resurrection)
        assertFalse(controller.syncMockSession(oldMock))

        // Legacy mock delete failure on manual delete must return false and surface explicit error
        allowLegacyDelete = false
        val recentHistoryId = InterviewHistoryController.mockSessionHistoryId("orig-mock-recent")
        assertFalse(controller.deleteSession(recentHistoryId))
        assertNotNull(controller.state.value.lastError)
        assertTrue(controller.state.value.lastError!!.contains("模拟"))
        assertNull(controller.sessionById(recentHistoryId))
    }

    @Test
    fun p1StaleBackupPreviewRejectedWhenSessionsMutateBetweenPreviewAndConfirm() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val store = InterviewHistoryStore(dir)
        val controller = InterviewHistoryController(store, nowProvider = { now })

        // Create two local sessions: sessKeep (will be edited) and sessToDelete (will be deleted after preview)
        val tok1 = controller.captureLiveWriteToken()!!
        controller.recordLiveTurn(tok1, HistoryTurnRecord(id = "t1", question = "保留题", aiSuggestedAnswer = "建议1"))
        val keepId = controller.activeLiveSession()!!.id
        controller.updateSessionMetadata(keepId, "旧公司", "Android", "一面")

        controller.startNewLiveSession(persistImmediately = true)
        val tok2 = controller.captureLiveWriteToken()!!
        controller.recordLiveTurn(tok2, HistoryTurnRecord(id = "t2", question = "待删题", aiSuggestedAnswer = "建议2"))
        val deleteId = controller.activeLiveSession()!!.id

        // External backup contains one unrelated session
        val backupSession = InterviewHistorySession(
            id = "sess-from-other-device",
            company = "外部公司",
            turns = listOf(HistoryTurnRecord(id = "tb1", question = "跨设备题")),
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(listOf(backupSession)).toByteArray(StandardCharsets.UTF_8)

        // T0: User generates restore preview
        val stalePreview = controller.previewBackupRestore(backupBytes).getOrThrow()

        // Between T0 and T1: edit keepId AND delete deleteId!
        assertTrue(controller.updateSessionMetadata(keepId, "新公司-不可覆盖", "Android", "二面").isSuccess)
        assertTrue(controller.deleteSession(deleteId))

        // T1: Applying stale preview MUST FAIL — never overwrite edit, never resurrect deleteId!
        val staleOutcome = controller.applyBackupRestore(stalePreview)
        assertTrue(staleOutcome.isFailure)
        assertEquals("新公司-不可覆盖", controller.sessionById(keepId)!!.company)
        assertNull(controller.sessionById(deleteId))
        assertNull(controller.sessionById("sess-from-other-device"))

        // Verify restarted disk matches memory 100%
        val restartedAfterReject = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertEquals(1, restartedAfterReject.state.value.sessions.size)
        assertEquals("新公司-不可覆盖", restartedAfterReject.sessionById(keepId)!!.company)
        assertNull(restartedAfterReject.sessionById(deleteId))

        // Re-previewing after mutation succeeds cleanly and preserves both edit and deletion
        val freshPreview = controller.previewBackupRestore(backupBytes).getOrThrow()
        assertTrue(controller.applyBackupRestore(freshPreview).isSuccess)
        val restartedAfterFresh = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertEquals(2, restartedAfterFresh.state.value.sessions.size)
        assertEquals("新公司-不可覆盖", restartedAfterFresh.sessionById(keepId)!!.company)
        assertNull(restartedAfterFresh.sessionById(deleteId))
        assertNotNull(restartedAfterFresh.sessionById("sess-from-other-device"))
    }

    @Test
    fun p1CorruptedSettingsAndWriteFailureEnforceFailClosedPrivacyOnRestart() = withTempDir { dir ->
        val now = 1_700_000_000_000L

        // Case A: Corrupted settings_v1.json on disk -> fail-closed on restart (recording OFF, timeline OFF, explicit error)
        File(dir, InterviewHistoryStore.SETTINGS_FILE).writeText("{corrupted json", StandardCharsets.UTF_8)
        val afterCorrupt = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertFalse(afterCorrupt.isRecordingEnabled())
        assertFalse(afterCorrupt.isTranscriptTimelineAuthorized())
        assertNotNull(afterCorrupt.state.value.lastError)
        assertNull(afterCorrupt.captureLiveWriteToken())

        // Case B: Settings file write failure when disabling recording -> immediately stops in memory,
        // reports explicit error, writes lockdown flag, and stays OFF after restart!
        val dirB = File(dir, "caseB").apply { mkdirs() }
        var failSettingsWrites = false
        var lockdownRecOff = false
        var lockdownTimelineOff = false
        fun makeController() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dirB,
                atomicFileWriter = { file, bytes ->
                    if (failSettingsWrites && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Simulated settings write failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
            readLockdownRecordingOff = { lockdownRecOff },
            writeLockdownRecordingOff = { lockdownRecOff = it; true },
            readLockdownTimelineOff = { lockdownTimelineOff },
            writeLockdownTimelineOff = { lockdownTimelineOff = it; true },
        )

        val ctrlB = makeController()
        assertTrue(ctrlB.isRecordingEnabled())
        assertTrue(ctrlB.setTranscriptTimelineAuthorized(true).isSuccess)
        assertTrue(ctrlB.isTranscriptTimelineAuthorized())

        // Now fail settings writes when disabling recording & timeline
        failSettingsWrites = true
        val disableRec = ctrlB.setRecordingEnabled(false)
        assertTrue(disableRec.isFailure)
        assertFalse(ctrlB.isRecordingEnabled())
        assertNotNull(ctrlB.state.value.lastError)

        val disableTimeline = ctrlB.setTranscriptTimelineAuthorized(false)
        assertTrue(disableTimeline.isFailure)
        assertFalse(ctrlB.isTranscriptTimelineAuthorized())

        // Restarting MUST stay fail-closed (recording OFF, timeline OFF) rather than restoring old settings_v1.json!
        val restartedB = makeController()
        assertFalse(restartedB.isRecordingEnabled())
        assertFalse(restartedB.isTranscriptTimelineAuthorized())

        // Enabling while settings write still fails MUST fail and keep it OFF in memory
        assertTrue(restartedB.setRecordingEnabled(true).isFailure)
        assertFalse(restartedB.isRecordingEnabled())
    }

    @Test
    fun p2EditingOrClearingCandidateAnswerInvalidatesStaleReviewAndCancelsInFlightReview() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val tok = controller.captureLiveWriteToken()!!
        controller.recordLiveTurn(tok, HistoryTurnRecord(id = "t1", question = "GC 调优思路？", aiSuggestedAnswer = "减少短命对象。"))
        val sessionId = controller.activeLiveSession()!!.id
        assertTrue(controller.updateCandidateActualAnswer(sessionId, "t1", "我讲了 G1 调优").isSuccess)

        val validReviewJson = """{"overallSummary":"ok","evidenceNotice":"ok","strengths":["好"],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"t1","evidenceStatus":"recorded","assessment":"不错"}]}"""
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                onResult(Result.success(validReviewJson))
                object : SessionReviewRequestHandle {
                    override fun cancel() = Unit
                }
            }),
        )
        assertNotNull(controller.sessionById(sessionId)!!.aiReview)

        // Clearing candidate answer MUST invalidate stale aiReview on both memory and disk!
        assertTrue(controller.updateCandidateActualAnswer(sessionId, "t1", "").isSuccess)
        assertNull(controller.sessionById(sessionId)!!.aiReview)
        val reloaded = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertNull(reloaded.sessionById(sessionId)!!.aiReview)

        // In-flight review cancelled & late callback discarded when candidate answer is edited before completion
        var lateCallback: ((Result<String>) -> Unit)? = null
        var cancelled = false
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                lateCallback = onResult
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        cancelled = true
                    }
                }
            }),
        )
        assertTrue(controller.updateCandidateActualAnswer(sessionId, "t1", "补录的新回答").isSuccess)
        assertTrue(cancelled)
        lateCallback?.invoke(Result.success(validReviewJson))
        assertNull("Stale in-flight review must be discarded after answer edit", controller.sessionById(sessionId)!!.aiReview)
    }

    @Test
    fun p2SpokenBackgroundStrippedBeforePersistingLiveQuestion() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertFalse(controller.isTranscriptTimelineAuthorized())

        val contextualPrompt = "<spoken_background>\n这是面试官前面的未授权背景闲聊内容\n</spoken_background>\nQuestion: Redis RDB 和 AOF 有什么区别？"
        val tok = controller.captureLiveWriteToken()!!
        assertTrue(
            controller.recordLiveTurn(
                tok,
                HistoryTurnRecord(
                    id = "t-bg-1",
                    timestampEpochMs = now,
                    question = contextualPrompt,
                    rawQuestion = contextualPrompt,
                    aiSuggestedAnswer = "RDB 是快照，AOF 是追加写日志。",
                ),
            ),
        )
        val saved = controller.activeLiveSession()!!.turns.single()
        assertEquals("Redis RDB 和 AOF 有什么区别？", saved.question)
        assertFalse(saved.question.contains("spoken_background"))
        assertFalse(saved.question.contains("未授权背景闲聊内容"))
        assertFalse(saved.rawQuestion.contains("spoken_background"))
    }

    @Test
    fun p2RetentionPurgeFailureDoesNotCountAsPurgedOrReportSuccess() = withTempDir { dir ->
        val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
        val now = 1_700_000_000_000L
        val seedStore = InterviewHistoryStore(dir)
        seedStore.saveSession(
            InterviewHistorySession(
                id = "sess-stuck-old",
                startedAtEpochMs = now - 30 * dayMs,
                updatedAtEpochMs = now - 30 * dayMs,
                turns = listOf(HistoryTurnRecord(id = "t1", question = "无法删除的旧题")),
            ),
        )

        val failingDeleteStore = InterviewHistoryStore(dir, deleteFile = { false })
        val controller = InterviewHistoryController(failingDeleteStore, nowProvider = { now })
        val result = controller.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7)
        assertFalse(result.isCompleteSuccess)
        assertEquals(0, result.purgedCount)
        assertEquals(1, result.failedDeleteCount)
        assertNotNull(result.errorMessage)
        assertNotNull(controller.state.value.lastError)
    }

    @Test
    fun p1Audit2PersistentRestoreFailureProtectsJournalBlocksCommitsAndTombstonesThenRecoversCleanly() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val seedStore = InterviewHistoryStore(dir)
        val originalS1 = InterviewHistorySession(
            id = "sess-orig-1",
            company = "原始公司A",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(HistoryTurnRecord(id = "q1", question = "原始问题A")),
        )
        seedStore.saveSession(originalS1).getOrThrow()
        seedStore.saveSettings(HistorySettings(deletedSessionTombstones = setOf("sess-deleted-keep"))).getOrThrow()

        var blockSessionWrites = false
        var blockDeletes = false
        fun makeStore() = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { target, bytes ->
                if (blockSessionWrites && target.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    throw IOException("Persistent session write failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(target, bytes)
            },
            deleteFile = { file ->
                if (blockDeletes) false else file.delete()
            },
        )

        // 1. Trigger real mid-restore failure + incomplete rollback:
        //    write #1 overwrites sess-orig-1.json with uncommitted data, write #2 (sess-deleted-keep) throws,
        //    and rollback write #3 (restoring sess-orig-1.json) also throws -> journal stays active with original snapshot!
        val writesToSessions = AtomicInteger(0)
        val firstFailStore = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { target, bytes ->
                if (target.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && writesToSessions.incrementAndGet() >= 2) {
                    throw IOException("Injected mid-restore & rollback failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(target, bytes)
            },
        )
        val ctrl1 = InterviewHistoryController(firstFailStore, nowProvider = { now })
        val backup1 = InterviewHistoryBackupCodec.exportBackupJson(
            listOf(
                originalS1.copy(company = "被替换公司", updatedAtEpochMs = now + 2_000L),
                InterviewHistorySession(
                    id = "sess-deleted-keep",
                    company = "试图复活",
                    startedAtEpochMs = now + 500L,
                    updatedAtEpochMs = now + 500L,
                    turns = listOf(HistoryTurnRecord(id = "qd", question = "题")),
                ),
            ),
        ).toByteArray(StandardCharsets.UTF_8)
        val preview1 = ctrl1.previewBackupRestore(backup1).getOrThrow()
        assertTrue(ctrl1.applyBackupRestore(preview1).isFailure)
        assertTrue(firstFailStore.hasInterruptedRestore())

        val snapshotFile = File(File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR), "sess-orig-1.snapshot")
        assertTrue("Original rollback snapshot must exist", snapshotFile.isFile)
        val snapshotBytesBefore = snapshotFile.readBytes()

        // 2. Restart while fault persists -> sessions hidden, restoreRecoveryPending=true, snapshot untouched
        blockSessionWrites = true
        val restartedFailing = InterviewHistoryController(makeStore(), nowProvider = { now + 2_000L })
        assertTrue(restartedFailing.state.value.restoreRecoveryPending)
        assertTrue(restartedFailing.state.value.sessions.isEmpty())
        assertNotNull(restartedFailing.state.value.lastError)
        assertTrue(snapshotFile.readBytes().contentEquals(snapshotBytesBefore))

        // 3. Re-attempting commit/apply/writes while incomplete MUST be rejected, snapshot byte-for-byte untouched,
        // and tombstones MUST NOT be mutated!
        assertTrue(makeStore().commitMergedSessionsSafely(listOf(originalS1.copy(company = "篡改"))).isFailure)
        assertTrue(restartedFailing.previewBackupRestore(backup1).isFailure)
        assertTrue(restartedFailing.applyBackupRestore(preview1).isFailure)
        assertTrue("Tombstone must NOT be cleared while restore recovery is pending", "sess-deleted-keep" in restartedFailing.state.value.deletedSessionTombstones)
        assertNull(restartedFailing.captureLiveWriteToken())
        assertNull(restartedFailing.startNewLiveSession(company = "冲突写入", persistImmediately = true))
        assertTrue(restartedFailing.updateSessionMetadata("sess-orig-1", "冲突", "岗", "面").isFailure)
        assertTrue(makeStore().saveSession(originalS1).isFailure)
        assertTrue("Snapshot must remain byte-for-byte intact after rejected calls", snapshotFile.readBytes().contentEquals(snapshotBytesBefore))

        // 4. Clear write fault but inject journal cleanup delete fault -> recovery reports cleanup failure explicitly!
        blockSessionWrites = false
        blockDeletes = true
        val cleanupFail = restartedFailing.retryInterruptedRestoreRecovery()
        assertTrue(cleanupFail.isFailure)
        assertTrue(restartedFailing.state.value.restoreRecoveryPending)
        assertNotNull(restartedFailing.state.value.lastError)

        // 5. Clear delete fault -> safe retry cleans journal and reloads original S1 consistently!
        blockDeletes = false
        val recovered = restartedFailing.retryInterruptedRestoreRecovery()
        assertTrue(recovered.isSuccess)
        assertFalse(restartedFailing.state.value.restoreRecoveryPending)
        assertFalse(makeStore().hasInterruptedRestore())
        assertFalse(File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR).exists())
        assertEquals(1, restartedFailing.state.value.sessions.size)
        assertEquals("原始公司A", restartedFailing.sessionById("sess-orig-1")?.company)
        assertTrue("sess-deleted-keep" in restartedFailing.state.value.deletedSessionTombstones)

        // Fresh restart after recovery matches memory 100%
        val afterRestart = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 5_000L })
        assertFalse(afterRestart.state.value.restoreRecoveryPending)
        assertEquals(1, afterRestart.state.value.sessions.size)
        assertEquals("原始公司A", afterRestart.sessionById("sess-orig-1")?.company)
    }

    @Test
    fun p1Audit2CombinedRetentionDeleteAndSettingsFailurePersistsIntentHidesOnRestartAndRetries() = withTempDir { dir ->
        val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
        val now = 1_700_000_000_000L
        val seedStore = InterviewHistoryStore(dir)
        val expiredLive = InterviewHistorySession(
            id = "sess-exp-live",
            kind = InterviewSessionKind.LIVE,
            startedAtEpochMs = now - 30 * dayMs,
            updatedAtEpochMs = now - 30 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "tl1", question = "过期实战隐私题")),
        )
        val expiredMock = InterviewHistorySession(
            id = InterviewHistoryController.mockSessionHistoryId("orig-mock-exp"),
            kind = InterviewSessionKind.MOCK,
            sourceMockSessionId = "orig-mock-exp",
            startedAtEpochMs = now - 25 * dayMs,
            updatedAtEpochMs = now - 25 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "tm1", question = "过期模拟隐私题")),
        )
        val recentLive = InterviewHistorySession(
            id = "sess-recent-keep",
            kind = InterviewSessionKind.LIVE,
            startedAtEpochMs = now - dayMs,
            updatedAtEpochMs = now - dayMs,
            turns = listOf(HistoryTurnRecord(id = "tk1", question = "近期保留题")),
        )
        seedStore.saveSession(expiredLive).getOrThrow()
        seedStore.saveSession(expiredMock).getOrThrow()
        seedStore.saveSession(recentLive).getOrThrow()
        seedStore.saveSettings(HistorySettings(retentionPolicy = HistoryRetentionPolicy.FOREVER)).getOrThrow()

        var failSettingsWrite = true
        var failFileDelete = true
        var failLegacyDelete = true
        var allowIntentWrite = true
        var persistedCleanup = PendingHistoryCleanupState()
        val legacyDeletedExactIds = mutableListOf<String?>()

        fun makeController() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSettingsWrite && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Injected settings write failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
                deleteFile = { file -> if (failFileDelete) false else file.delete() },
            ),
            nowProvider = { now },
            deleteLegacyMockSession = { exactMockId, _ ->
                if (failLegacyDelete) false else {
                    legacyDeletedExactIds += exactMockId
                    true
                }
            },
            readPendingCleanup = { persistedCleanup },
            writePendingCleanup = { state ->
                if (!allowIntentWrite) false else {
                    persistedCleanup = state
                    true
                }
            },
        )

        // Part A: Combined delete + settings failure while independent cleanup intent succeeds
        val ctrl = makeController()
        assertEquals(3, ctrl.state.value.sessions.size)
        val outcome = ctrl.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7)
        assertFalse(outcome.isCompleteSuccess)
        assertEquals(0, outcome.purgedCount)
        assertEquals(2, outcome.failedDeleteCount)
        assertFalse(outcome.settingsSaved)
        assertNotNull(outcome.errorMessage)
        assertEquals(listOf("sess-recent-keep"), ctrl.state.value.sessions.map { it.id })
        assertTrue(ctrl.state.value.hasPendingCleanup)

        // Restart while faults STILL persist: settings_v1.json still says FOREVER, yet expired records MUST stay hidden!
        val restartedStillFailing = makeController()
        assertEquals(listOf("sess-recent-keep"), restartedStillFailing.state.value.sessions.map { it.id })
        assertEquals(HistoryRetentionPolicy.DAYS_7, restartedStillFailing.state.value.retentionPolicy)
        assertTrue(restartedStillFailing.state.value.hasPendingCleanup)
        assertNotNull(restartedStillFailing.state.value.lastError)

        // Faults clear -> retryPendingCleanup deletes both files + exact mock ID & persists settings cleanly!
        failSettingsWrite = false
        failFileDelete = false
        failLegacyDelete = false
        val retryOutcome = restartedStillFailing.retryPendingCleanup()
        assertTrue(retryOutcome.isCompleteSuccess)
        assertEquals(2, retryOutcome.purgedCount)
        assertEquals(0, retryOutcome.failedDeleteCount)
        assertEquals(listOf("orig-mock-exp"), legacyDeletedExactIds)
        assertFalse(seedStore.hasSessionFile("sess-exp-live"))
        assertFalse(seedStore.hasSessionFile(expiredMock.id))
        assertTrue(seedStore.hasSessionFile("sess-recent-keep"))
        assertFalse(restartedStillFailing.state.value.hasPendingCleanup)
        assertEquals(HistoryRetentionPolicy.DAYS_7, seedStore.loadSettings().retentionPolicy)

        // Part B: When BOTH settings AND independent cleanup intent fail to persist, report explicit error & 0 purged!
        val oldExtra = expiredLive.copy(id = "sess-total-fail", updatedAtEpochMs = now - 40 * dayMs)
        seedStore.saveSession(oldExtra).getOrThrow()
        seedStore.saveSettings(HistorySettings(retentionPolicy = HistoryRetentionPolicy.FOREVER)).getOrThrow()
        persistedCleanup = PendingHistoryCleanupState()
        val ctrlTotalFail = makeController()
        failSettingsWrite = true
        allowIntentWrite = false
        val totalFail = ctrlTotalFail.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7)
        assertFalse(totalFail.isCompleteSuccess)
        assertEquals(0, totalFail.purgedCount)
        assertFalse(totalFail.settingsSaved)
        assertNotNull(totalFail.errorMessage)
    }

    @Test
    fun p1Audit2CombinedSingleDeleteAndSettingsFailureHidesOnRestartPreservesExactMockIdAndRetries() = withTempDir { dir ->
        val now = 1_700_000_000_000L
        val seedStore = InterviewHistoryStore(dir)
        val mockHistoryId = InterviewHistoryController.mockSessionHistoryId("exact-mock-99")
        seedStore.saveSession(
            InterviewHistorySession(
                id = mockHistoryId,
                kind = InterviewSessionKind.MOCK,
                sourceMockSessionId = "exact-mock-99",
                startedAtEpochMs = now,
                updatedAtEpochMs = now,
                turns = listOf(HistoryTurnRecord(id = "q1", question = "模拟隐私题")),
            ),
        ).getOrThrow()

        var failSettingsWrite = true
        var failFileDelete = true
        var failLegacyDelete = true
        var persistedCleanup = PendingHistoryCleanupState()
        val deletedExactIds = mutableListOf<String?>()

        fun makeController() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSettingsWrite && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Injected settings failure on single delete")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
                deleteFile = { file -> if (failFileDelete) false else file.delete() },
            ),
            nowProvider = { now },
            deleteLegacyMockSession = { exactId, _ ->
                if (failLegacyDelete) false else {
                    deletedExactIds += exactId
                    true
                }
            },
            readPendingCleanup = { persistedCleanup },
            writePendingCleanup = { persistedCleanup = it; true },
        )

        val ctrl = makeController()
        assertFalse(ctrl.deleteSession(mockHistoryId))
        assertNotNull(ctrl.state.value.lastError)
        assertTrue(ctrl.state.value.sessions.isEmpty())
        assertTrue(ctrl.state.value.hasPendingCleanup)

        // Restart while faults persist -> deleted session stays hidden!
        val restartedStillFailing = makeController()
        assertTrue(restartedStillFailing.state.value.sessions.isEmpty())
        assertTrue(restartedStillFailing.state.value.hasPendingCleanup)

        // Clear faults and retry deleteSession(mockHistoryId) WITHOUT passing exactMockId explicitly ->
        // must still pass exact "exact-mock-99" preserved in pendingCleanup!
        failSettingsWrite = false
        failFileDelete = false
        failLegacyDelete = false
        assertTrue(restartedStillFailing.deleteSession(mockHistoryId))
        assertEquals(listOf("exact-mock-99"), deletedExactIds)
        assertFalse(seedStore.hasSessionFile(mockHistoryId))
        assertFalse(restartedStillFailing.state.value.hasPendingCleanup)
        assertNull(restartedStillFailing.state.value.lastError)
    }

    @Test
    fun p1Audit3LiveTurnAtomicWriterFailurePreservesAnswerSurvivesDrainAndRetriesAcrossRestart() = withTempDir { dir ->
        var failSessionWrite = false
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (failSessionWrite && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    throw IOException("Injected live turn disk full")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val controller = InterviewHistoryController(store = store, nowProvider = { 1_750_000_000_000L })
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })

        // 1. Normal save path: answer delivered AND history saved.
        val token1 = controller.captureLiveWriteToken()!!
        var uiState = InterviewState(language = "zh-CN", jd = "Android 架构", activeQuestion = "Q1: 协程取消机制？", generating = true)
        uiState = coordinator.completeAnswerDelivery(
            completed = uiState,
            rawOutput = "A1: 协程取消是协作式的，通过 CancellationException 传播。",
            question = "Q1: 协程取消机制？",
            displayQuestion = "Q1: 协程取消机制？",
            requestChineseTranslation = false,
            historyWriteToken = token1,
            turnStartedAt = 1_750_000_001_000L,
            selectedResumeName = "简历A",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, uiState.pipelineStage)
        assertEquals("", uiState.answerError)
        assertEquals("A1: 协程取消是协作式的，通过 CancellationException 传播。", uiState.answer)
        assertEquals(LiveHistorySaveStatus.SAVED, uiState.liveHistorySaveStatus)
        assertEquals(0, uiState.unsavedHistoryTurnCount)
        assertFalse(uiState.unsavedHistoryCanRetrySave)

        // 2. Inject atomicFileWriter failure on Q2: answer MUST still be delivered, history status MUST show STORAGE_FAILED.
        failSessionWrite = true
        val token2 = controller.captureLiveWriteToken()!!
        uiState = coordinator.completeAnswerDelivery(
            completed = uiState.copy(generating = true, activeQuestion = "Q2: Binder 一次拷贝原理？"),
            rawOutput = "A2: 通过 mmap 将内核缓冲区映射到接收进程用户空间。",
            question = "Q2: Binder 一次拷贝原理？",
            displayQuestion = "Q2: Binder 一次拷贝原理？",
            requestChineseTranslation = false,
            historyWriteToken = token2,
            turnStartedAt = 1_750_000_002_000L,
            selectedResumeName = "简历A",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, uiState.pipelineStage)
        assertEquals("", uiState.answerError)
        assertEquals("A2: 通过 mmap 将内核缓冲区映射到接收进程用户空间。", uiState.answer)
        assertEquals(2, uiState.history.size)
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertEquals(1, uiState.unsavedHistoryTurnCount)
        assertTrue(uiState.unsavedHistoryCanRetrySave)
        assertTrue(uiState.liveHistorySaveError.contains("Injected live turn disk full"))

        // Before retry, restarting sees Q1 only (Q2 missing on disk as expected while write failed).
        val beforeRetryRestart = InterviewHistoryController(InterviewHistoryStore(dir))
        assertEquals(listOf("Q1: 协程取消机制？"), beforeRetryRestart.activeLiveSession()?.turns?.map { it.question })

        // 3. Simulate drain() starting and finishing Q3 after disk recovers: MUST NOT wipe Q2's unsaved alert!
        failSessionWrite = false
        val token3 = controller.captureLiveWriteToken()!!
        val drainingState = uiState.copy(
            generating = true,
            activeQuestion = "Q3: Compose 重组稳定性？",
            notice = "",
            pipelineStage = AssistPipelineStage.ANSWER_IN_FLIGHT,
        )
        uiState = coordinator.completeAnswerDelivery(
            completed = drainingState,
            rawOutput = "A3: 使用不可变数据结构并避免不必要的状态读取。",
            question = "Q3: Compose 重组稳定性？",
            displayQuestion = "Q3: Compose 重组稳定性？",
            requestChineseTranslation = false,
            historyWriteToken = token3,
            turnStartedAt = 1_750_000_003_000L,
            selectedResumeName = "简历A",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, uiState.pipelineStage)
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertEquals(1, uiState.unsavedHistoryTurnCount)
        assertTrue(uiState.unsavedHistoryCanRetrySave)

        // 4. Unexpected exception from recordTurn must ALSO be surfaced as STORAGE_FAILED (never silently swallowed).
        val token4 = controller.captureLiveWriteToken()!!
        uiState = coordinator.completeAnswerDelivery(
            completed = uiState.copy(generating = true, activeQuestion = "Q4: 异常落盘？"),
            rawOutput = "A4: 异常不能吞掉。",
            question = "Q4: 异常落盘？",
            displayQuestion = "Q4: 异常落盘？",
            requestChineseTranslation = false,
            historyWriteToken = token4,
            turnStartedAt = 1_750_000_004_000L,
            selectedResumeName = "简历A",
            recordTurn = { _, _, _, _, _ -> throw IllegalStateException("Injected runtime save crash") },
        )
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertEquals(2, uiState.unsavedHistoryTurnCount)
        assertTrue(uiState.liveHistorySaveError.contains("Injected runtime save crash"))

        // 5. Retry while fault is active -> remains STORAGE_FAILED; clear fault -> retries BOTH Q2 & Q4 cleanly!
        failSessionWrite = true
        val (retryFailOk, stateAfterFailedRetry) = coordinator.retryPendingSaves(controller, uiState)
        assertFalse(retryFailOk)
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, stateAfterFailedRetry.liveHistorySaveStatus)
        assertEquals(2, stateAfterFailedRetry.unsavedHistoryTurnCount)

        failSessionWrite = false
        val (retryOk, stateAfterRetry) = coordinator.retryPendingSaves(controller, stateAfterFailedRetry)
        assertTrue(retryOk)
        assertEquals(LiveHistorySaveStatus.SAVED, stateAfterRetry.liveHistorySaveStatus)
        assertEquals("", stateAfterRetry.liveHistorySaveError)
        assertEquals(0, stateAfterRetry.unsavedHistoryTurnCount)
        assertFalse(stateAfterRetry.unsavedHistoryCanRetrySave)

        // Restart from disk: all 4 Q&A turns are persisted with zero duplicates!
        val afterRetryRestart = InterviewHistoryController(InterviewHistoryStore(dir))
        val savedQuestions = afterRetryRestart.activeLiveSession()?.turns?.map { it.question }.orEmpty()
        assertEquals(4, savedQuestions.size)
        assertTrue(savedQuestions.containsAll(listOf(
            "Q1: 协程取消机制？",
            "Q2: Binder 一次拷贝原理？",
            "Q3: Compose 重组稳定性？",
            "Q4: 异常落盘？",
        )))
    }

    @Test
    fun p1Audit3LiveTurnRestoreBlockedWithAndWithoutTokenAndSafeRecovery() = withTempDir { dir ->
        val now = 1_750_000_100_000L
        val seedStore = InterviewHistoryStore(dir)
        val existingSession = InterviewHistorySession(
            id = "sess-live-orig",
            kind = InterviewSessionKind.LIVE,
            company = "原公司",
            startedAtEpochMs = now - 5_000L,
            updatedAtEpochMs = now + 2_000L,
            turns = listOf(HistoryTurnRecord(id = "t-orig", question = "原题", aiSuggestedAnswer = "原答")),
        )
        seedStore.saveSession(existingSession).getOrThrow()
        seedStore.saveSettings(HistorySettings(recordingEnabled = true, activeLiveSessionId = existingSession.id)).getOrThrow()

        var failRestoreWrites = false
        var writeCounter = 0
        val faultyStore = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (failRestoreWrites && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    writeCounter++
                    if (writeCounter >= 2) throw IOException("Injected mid-restore write/rollback failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val controller = InterviewHistoryController(store = faultyStore, nowProvider = { now })

        // Part A: Token captured BEFORE restore failed -> mid-flight restore blocks turn -> safe recovery + save!
        val preBlockToken = controller.captureLiveWriteToken()!!
        assertEquals(existingSession.id, preBlockToken.sessionId)

        val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
            listOf(
                existingSession.copy(company = "待回滚公司", updatedAtEpochMs = now + 3_000L),
                InterviewHistorySession(
                    id = "sess-incoming-2",
                    kind = InterviewSessionKind.LIVE,
                    company = "导入2",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 500L,
                    turns = listOf(HistoryTurnRecord(id = "t-in-2", question = "导入题")),
                ),
            ),
            appVersion = "0.0.8",
            exportedAtEpochMs = now + 4_000L,
        ).toByteArray(StandardCharsets.UTF_8)
        val preview = controller.previewBackupRestore(backupBytes).getOrThrow()
        failRestoreWrites = true
        assertTrue(controller.applyBackupRestore(preview).isFailure)
        assertTrue(controller.state.value.restoreRecoveryPending)

        val coordinatorA = LiveHistorySaveCoordinator()
        var stateA = coordinatorA.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "恢复阻塞题A"),
            rawOutput = "回答A",
            question = "恢复阻塞题A",
            displayQuestion = "恢复阻塞题A",
            requestChineseTranslation = false,
            historyWriteToken = preBlockToken,
            turnStartedAt = now + 5_000L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, stateA.pipelineStage)
        assertEquals("回答A", stateA.answer)
        assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, stateA.liveHistorySaveStatus)
        assertEquals(1, stateA.unsavedHistoryTurnCount)
        assertTrue(stateA.unsavedHistoryCanRetrySave)

        // Retry while restore fault STILL persists -> stays RESTORE_BLOCKED and keeps journal intact.
        val (failRetry, stateStillBlocked) = coordinatorA.retryPendingSaves(controller, stateA)
        assertFalse(failRetry)
        assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, stateStillBlocked.liveHistorySaveStatus)
        assertTrue(File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR).exists())

        // Clear fault -> retry recovers restore journal AND saves turn A with original token!
        failRestoreWrites = false
        val (okRetry, stateRecovered) = coordinatorA.retryPendingSaves(controller, stateStillBlocked)
        assertTrue(okRetry)
        assertEquals(LiveHistorySaveStatus.SAVED, stateRecovered.liveHistorySaveStatus)
        assertEquals(0, stateRecovered.unsavedHistoryTurnCount)
        assertFalse(controller.state.value.restoreRecoveryPending)
        assertFalse(File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR).exists())

        val reloadedA = InterviewHistoryController(InterviewHistoryStore(dir))
        assertEquals("原公司", reloadedA.sessionById(existingSession.id)?.company)
        assertTrue(reloadedA.sessionById(existingSession.id)?.turns?.any { it.question == "恢复阻塞题A" } == true)

        // Part B: Restore ALREADY blocked BEFORE turn starts -> captureLiveWriteToken returns null!
        // Must still surface RESTORE_BLOCKED warning, and retrying recovers journal ONLY without minting a token or auto-writing!
        writeCounter = 0
        val preview2 = controller.previewBackupRestore(backupBytes).getOrThrow()
        failRestoreWrites = true
        assertTrue(controller.applyBackupRestore(preview2).isFailure)
        assertNull(controller.captureLiveWriteToken())

        val coordinatorB = LiveHistorySaveCoordinator()
        val stateB = coordinatorB.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "无令牌阻塞题B"),
            rawOutput = "回答B",
            question = "无令牌阻塞题B",
            displayQuestion = "无令牌阻塞题B",
            requestChineseTranslation = false,
            historyWriteToken = null,
            turnStartedAt = now + 6_000L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, stateB.pipelineStage)
        assertEquals(LiveHistorySaveStatus.RESTORE_BLOCKED, stateB.liveHistorySaveStatus)
        assertEquals(1, stateB.unsavedHistoryTurnCount)
        assertFalse(stateB.unsavedHistoryCanRetrySave)

        failRestoreWrites = false
        val (recoveredOnly, stateBAfter) = coordinatorB.retryPendingSaves(controller, stateB)
        assertTrue(recoveredOnly)
        assertEquals(LiveHistorySaveStatus.IDLE, stateBAfter.liveHistorySaveStatus)
        assertEquals(0, stateBAfter.unsavedHistoryTurnCount)
        assertFalse(controller.state.value.restoreRecoveryPending)

        // Verify null-token turn B was NEVER auto-written or given a minted token!
        val reloadedB = InterviewHistoryController(InterviewHistoryStore(dir))
        assertTrue(reloadedB.state.value.sessions.flatMap { it.turns }.none { it.question == "无令牌阻塞题B" })
    }

    @Test
    fun p1Audit3LiveTurnPrivacyRejectionsAndConcurrentTokenInvalidationNeverMisreportOrRevive() = withTempDir { dir ->
        var failWrites = false
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (failWrites && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    throw IOException("Injected disk error")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val controller = InterviewHistoryController(store = store, nowProvider = { 1_750_000_200_000L })

        // 1. Null token outside restore-blocking -> PRIVACY_SKIPPED (never disk error, never writes).
        val coord1 = LiveHistorySaveCoordinator()
        val sNull = coord1.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "空令牌题"),
            rawOutput = "空令牌答",
            question = "空令牌题",
            displayQuestion = "空令牌题",
            requestChineseTranslation = false,
            historyWriteToken = null,
            turnStartedAt = 1L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(AssistPipelineStage.ANSWER_DELIVERED, sNull.pipelineStage)
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, sNull.liveHistorySaveStatus)
        assertEquals(0, sNull.unsavedHistoryTurnCount)
        assertTrue(controller.state.value.sessions.isEmpty())

        // 2. Recording turned OFF mid-flight -> PRIVACY_SKIPPED (even if disk writer is failing!).
        val tokOff = controller.captureLiveWriteToken()!!
        controller.setRecordingEnabled(false)
        failWrites = true
        val sOff = coord1.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "关闭记录题"),
            rawOutput = "关闭记录答",
            question = "关闭记录题",
            displayQuestion = "关闭记录题",
            requestChineseTranslation = false,
            historyWriteToken = tokOff,
            turnStartedAt = 2L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, sOff.liveHistorySaveStatus)
        assertEquals(0, sOff.unsavedHistoryTurnCount)

        // 3. Recording toggled OFF -> ON mid-flight (stale generation token) -> PRIVACY_SKIPPED.
        failWrites = false
        controller.setRecordingEnabled(true)
        val tokToggled = controller.captureLiveWriteToken()!!
        controller.setRecordingEnabled(false)
        controller.setRecordingEnabled(true)
        val sToggled = coord1.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "并发切换令牌题"),
            rawOutput = "并发切换答",
            question = "并发切换令牌题",
            displayQuestion = "并发切换令牌题",
            requestChineseTranslation = false,
            historyWriteToken = tokToggled,
            turnStartedAt = 3L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, sToggled.liveHistorySaveStatus)
        assertTrue(controller.state.value.sessions.isEmpty())

        // 4. Session deleted mid-flight -> PRIVACY_SKIPPED, never revives.
        val tokSeed = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(tokSeed, HistoryTurnRecord(id = "t-del-seed", question = "先存一题")))
        val deletedSessionId = tokSeed.sessionId
        val tokInFlightDel = controller.captureLiveWriteToken()!!
        assertTrue(controller.deleteSession(deletedSessionId))
        val sDeleted = coord1.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "删除后迟到题"),
            rawOutput = "删除后迟到答",
            question = "删除后迟到题",
            displayQuestion = "删除后迟到题",
            requestChineseTranslation = false,
            historyWriteToken = tokInFlightDel,
            turnStartedAt = 4L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, sDeleted.liveHistorySaveStatus)
        assertNull(controller.sessionById(deletedSessionId))

        // 5. Session switched (startNewLiveSession) mid-flight -> PRIVACY_SKIPPED, never writes across sessions.
        val tokBeforeSwitch = controller.captureLiveWriteToken()!!
        controller.startNewLiveSession()
        val sSwitched = coord1.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "切场迟到题"),
            rawOutput = "切场迟到答",
            question = "切场迟到题",
            displayQuestion = "切场迟到题",
            requestChineseTranslation = false,
            historyWriteToken = tokBeforeSwitch,
            turnStartedAt = 5L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, sSwitched.liveHistorySaveStatus)
        assertTrue(controller.state.value.sessions.isEmpty())

        // 6. Pending failed save invalidated BEFORE retry (toggle / switch / delete) -> retry drops silently without reviving!
        val tokPendingFail = controller.captureLiveWriteToken()!!
        failWrites = true
        val coordFail = LiveHistorySaveCoordinator()
        val sFailed = coordFail.completeAnswerDelivery(
            completed = InterviewState(generating = true, activeQuestion = "待重试后失效题"),
            rawOutput = "待重试后失效答",
            question = "待重试后失效题",
            displayQuestion = "待重试后失效题",
            requestChineseTranslation = false,
            historyWriteToken = tokPendingFail,
            turnStartedAt = 6L,
            selectedResumeName = "",
            recordTurn = controller::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, sFailed.liveHistorySaveStatus)
        assertEquals(1, sFailed.unsavedHistoryTurnCount)

        // Switch session AND clear disk fault -> retrying MUST drop via PRIVACY_REJECTED, NOT write to disk!
        failWrites = false
        controller.startNewLiveSession()
        val (retriedAfterSwitch, stateAfterSwitchRetry) = coordFail.retryPendingSaves(controller, sFailed)
        assertFalse(retriedAfterSwitch)
        assertEquals(LiveHistorySaveStatus.PRIVACY_SKIPPED, stateAfterSwitchRetry.liveHistorySaveStatus)
        assertEquals(0, stateAfterSwitchRetry.unsavedHistoryTurnCount)
        assertTrue(controller.state.value.sessions.isEmpty())
        assertTrue(InterviewHistoryController(InterviewHistoryStore(dir)).state.value.sessions.isEmpty())
    }

    @Test
    fun p1Audit4SyncMockSessionPreservesManualEditsExplicitClearsAndReviewAcrossSavesStageSwitchesRestartAndBackup() = withTempDir { dir ->
        var now = 1_760_000_000_000L
        val mockId = "mock-audit4-sync"
        val historyId = InterviewHistoryController.mockSessionHistoryId(mockId)
        val questions = listOf(
            MockInterviewQuestion(id = "q1", text = "请讲讲 Binder 机制", category = "technical"),
            MockInterviewQuestion(id = "q2", text = "请讲讲 OkHttp 拦截器链", category = "technical"),
            MockInterviewQuestion(id = "q3", text = "请讲讲 Jetpack Compose 重组", category = "technical"),
        )
        val initialReport = MockInterviewReport(
            overallScore = 82,
            summary = "旧模拟总评（基于旧答案1与旧答案2）",
            strengths = listOf("旧优点"),
            improvements = listOf("旧建议"),
            answers = listOf(
                MockInterviewAnswerReport("q1", 85, "旧反馈1", "AI建议1"),
                MockInterviewAnswerReport("q2", 80, "旧反馈2", "AI建议2"),
                MockInterviewAnswerReport("q3", 0, "未作答", "AI建议3"),
            ),
        )
        val initialMock = MockInterviewSession(
            id = mockId,
            settings = MockInterviewSettings(role = "Android 工程师", questionCount = 5, language = "zh-CN"),
            stage = MockInterviewStage.ANSWERING,
            questions = questions,
            answers = mapOf("q1" to "旧模拟回答1", "q2" to "旧模拟回答2"),
            report = initialReport,
            updatedAt = now,
        )

        val validReviewJson = """
            {
              "overallSummary": "整场复盘总结",
              "evidenceNotice": "严格基于已记录本人回答",
              "strengths": ["人工补录扎实"],
              "gapsAndRisks": ["Q2 已清空无证据"],
              "actionItems": ["补充 Q2 复盘"],
              "questionReviews": [
                {"turnId": "mockq-q1", "evidenceStatus": "recorded", "assessment": "基于人工补录回答复盘"},
                {"turnId": "mockq-q2", "evidenceStatus": "no_evidence", "assessment": "无作答证据"},
                {"turnId": "mockq-q3", "evidenceStatus": "no_evidence", "assessment": "无作答证据"}
              ]
            }
        """.trimIndent()

        val controller = InterviewHistoryController(
            store = InterviewHistoryStore(dir),
            nowProvider = { now },
        )
        assertTrue(controller.syncMockSession(initialMock))
        val preEditBackupBytes = controller.exportBackupJson(appVersion = "0.0.8").toByteArray(StandardCharsets.UTF_8)

        val syncedInitial = controller.sessionById(historyId)!!
        assertEquals("旧模拟回答1", syncedInitial.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MOCK_USER_ANSWER, syncedInitial.turns[0].candidateAnswerSource)
        assertEquals(HistoryLimits.computeMockAnswerDigest("旧模拟回答1"), syncedInitial.turns[0].mockAnswerDigest)
        assertEquals("旧模拟回答2", syncedInitial.turns[1].candidateActualAnswer)
        assertNotNull(syncedInitial.aiReview)

        // 1. User manually supplements Q1 and explicitly clears Q2 in History Detail.
        now += 10_000L
        val manualEditAt = now
        assertTrue(controller.updateCandidateActualAnswer(historyId, "mockq-q1", "人工补充后的完整回答1").isSuccess)
        now += 5_000L
        val explicitClearAt = now
        assertTrue(controller.updateCandidateActualAnswer(historyId, "mockq-q2", "").isSuccess)

        val afterEdit = controller.sessionById(historyId)!!
        assertEquals("人工补充后的完整回答1", afterEdit.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, afterEdit.turns[0].candidateAnswerSource)
        assertEquals(manualEditAt, afterEdit.turns[0].candidateAnswerUpdatedAtEpochMs)
        assertEquals("", afterEdit.turns[1].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, afterEdit.turns[1].candidateAnswerSource)
        assertEquals(explicitClearAt, afterEdit.turns[1].candidateAnswerUpdatedAtEpochMs)
        assertNull("Manual edit/clear MUST invalidate stale mock report", afterEdit.aiReview)

        // 2. Original mock session saves again & switches stage (still holding old answers & old report!).
        now += 20_000L
        val resavedStageSwitch = initialMock.copy(
            stage = MockInterviewStage.REPORT,
            updatedAt = now,
        )
        assertTrue(controller.syncMockSession(resavedStageSwitch))
        val afterResync = controller.sessionById(historyId)!!
        assertEquals("人工补充后的完整回答1", afterResync.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, afterResync.turns[0].candidateAnswerSource)
        assertEquals(manualEditAt, afterResync.turns[0].candidateAnswerUpdatedAtEpochMs)
        assertEquals("", afterResync.turns[1].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, afterResync.turns[1].candidateAnswerSource)
        assertEquals(explicitClearAt, afterResync.turns[1].candidateAnswerUpdatedAtEpochMs)
        assertNull("Stale mock report MUST NOT resurrect after manual edit/clear", afterResync.aiReview)

        // 3. Generate a fresh whole-session AI review in History, then re-save mock session again -> review & edits preserved!
        now += 5_000L
        assertTrue(
            controller.triggerAiReview(historyId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                onResult(Result.success(validReviewJson))
                object : SessionReviewRequestHandle {
                    override fun cancel() = Unit
                }
            }),
        )
        val afterReview = controller.sessionById(historyId)!!
        assertNotNull(afterReview.aiReview)
        val historyReviewLabel = afterReview.aiReview!!.providerLabel
        assertTrue(historyReviewLabel != "模拟面试报告" && historyReviewLabel != "Mock Interview Report")
        assertEquals(AnswerEvidenceStatus.RECORDED, afterReview.aiReview?.questionReviews?.get(0)?.evidenceStatus)
        assertEquals(AnswerEvidenceStatus.NO_EVIDENCE, afterReview.aiReview?.questionReviews?.get(1)?.evidenceStatus)

        now += 5_000L
        assertTrue(controller.syncMockSession(resavedStageSwitch.copy(updatedAt = now)))
        val afterSecondResync = controller.sessionById(historyId)!!
        assertEquals(historyReviewLabel, afterSecondResync.aiReview?.providerLabel)
        assertEquals("人工补充后的完整回答1", afterSecondResync.turns[0].candidateActualAnswer)
        assertEquals("", afterSecondResync.turns[1].candidateActualAnswer)

        // 4. Restart from disk & re-import OLD pre-edit backup -> old answers & stale review MUST NOT resurrect!
        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 1_000L })
        val previewOldBackup = restarted.previewBackupRestore(preEditBackupBytes).getOrThrow()
        assertTrue(restarted.applyBackupRestore(previewOldBackup).isSuccess)
        val afterOldBackup = restarted.sessionById(historyId)!!
        assertEquals("人工补充后的完整回答1", afterOldBackup.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, afterOldBackup.turns[0].candidateAnswerSource)
        assertEquals(manualEditAt, afterOldBackup.turns[0].candidateAnswerUpdatedAtEpochMs)
        assertEquals("", afterOldBackup.turns[1].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, afterOldBackup.turns[1].candidateAnswerSource)
        assertEquals(explicitClearAt, afterOldBackup.turns[1].candidateAnswerUpdatedAtEpochMs)
        assertEquals(historyReviewLabel, afterOldBackup.aiReview?.providerLabel)

        // Subsequent mock sync after restart + old backup restore STILL does not resurrect old Q2!
        now += 10_000L
        assertTrue(restarted.syncMockSession(resavedStageSwitch.copy(updatedAt = now)))
        assertEquals("", restarted.sessionById(historyId)!!.turns[1].candidateActualAnswer)
        assertEquals(explicitClearAt, restarted.sessionById(historyId)!!.turns[1].candidateAnswerUpdatedAtEpochMs)

        // 5. Genuine NEW mock answer on Q3 and modified answer on Q1 DO update as MOCK_USER_ANSWER,
        // while untouched Q2 stays explicitly cleared and stale review invalidates!
        now += 10_000L
        val genuineNewAnswerMock = resavedStageSwitch.copy(
            stage = MockInterviewStage.ANSWERING,
            answers = mapOf(
                "q1" to "真实重答后的新模拟回答1",
                "q2" to "旧模拟回答2", // unchanged in mock -> MUST stay explicitly cleared!
                "q3" to "真实新模拟回答3",
            ),
            report = null,
            updatedAt = now,
        )
        assertTrue(restarted.syncMockSession(genuineNewAnswerMock))
        val afterGenuineNew = restarted.sessionById(historyId)!!
        assertEquals("真实重答后的新模拟回答1", afterGenuineNew.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MOCK_USER_ANSWER, afterGenuineNew.turns[0].candidateAnswerSource)
        assertEquals(now, afterGenuineNew.turns[0].candidateAnswerUpdatedAtEpochMs)
        assertEquals("", afterGenuineNew.turns[1].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, afterGenuineNew.turns[1].candidateAnswerSource)
        assertEquals(explicitClearAt, afterGenuineNew.turns[1].candidateAnswerUpdatedAtEpochMs)
        assertEquals("真实新模拟回答3", afterGenuineNew.turns[2].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MOCK_USER_ANSWER, afterGenuineNew.turns[2].candidateAnswerSource)
        assertNull("Genuine new mock answer must invalidate stale review", afterGenuineNew.aiReview)

        // 6. Legacy session without mockAnswerDigest on disk preserves manual edits & explicit clears on first sync.
        val legacyDir = File(dir, "legacy-digest").apply { mkdirs() }
        val legacyStore = InterviewHistoryStore(legacyDir)
        val legacySession = InterviewHistorySession(
            id = historyId,
            kind = InterviewSessionKind.MOCK,
            sourceMockSessionId = mockId,
            startedAtEpochMs = 1000L,
            updatedAtEpochMs = 2000L,
            turns = listOf(
                HistoryTurnRecord(
                    id = "mockq-q1",
                    timestampEpochMs = 1000L,
                    question = "请讲讲 Binder 机制",
                    candidateActualAnswer = "历史手工补录",
                    candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                    candidateAnswerUpdatedAtEpochMs = 1500L,
                    mockAnswerDigest = null,
                ),
                HistoryTurnRecord(
                    id = "mockq-q2",
                    timestampEpochMs = 1001L,
                    question = "请讲讲 OkHttp 拦截器链",
                    candidateActualAnswer = "",
                    candidateAnswerSource = CandidateAnswerSource.NONE,
                    candidateAnswerUpdatedAtEpochMs = 1600L,
                    mockAnswerDigest = null,
                ),
            ),
        )
        legacyStore.saveSession(legacySession).getOrThrow()
        val legacyCtrl = InterviewHistoryController(legacyStore, nowProvider = { 3000L })
        assertTrue(legacyCtrl.syncMockSession(initialMock.copy(questions = questions.take(2), updatedAt = 3000L)))
        val legacyAfter = legacyCtrl.sessionById(historyId)!!
        assertEquals("历史手工补录", legacyAfter.turns[0].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, legacyAfter.turns[0].candidateAnswerSource)
        assertEquals(1500L, legacyAfter.turns[0].candidateAnswerUpdatedAtEpochMs)
        assertEquals("", legacyAfter.turns[1].candidateActualAnswer)
        assertEquals(CandidateAnswerSource.NONE, legacyAfter.turns[1].candidateAnswerSource)
        assertEquals(1600L, legacyAfter.turns[1].candidateAnswerUpdatedAtEpochMs)
    }

    @Test
    fun p1Audit4RestoreCommittedMarkerFailureAndPartialCleanupFaultsGuaranteeAllOldOrAllNewAcrossRestarts() = withTempDir { dir ->
        val now = 1_760_000_500_000L
        val seedStore = InterviewHistoryStore(dir)
        val old1 = InterviewHistorySession(
            id = "sess-old-1",
            company = "旧公司1",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 2_000L,
            turns = listOf(HistoryTurnRecord(id = "q1", question = "旧题1")),
        )
        val old2 = InterviewHistorySession(
            id = "sess-old-2",
            company = "旧公司2",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 1_000L,
            turns = listOf(HistoryTurnRecord(id = "q2", question = "旧题2")),
        )
        seedStore.saveSession(old1).getOrThrow()
        seedStore.saveSession(old2).getOrThrow()
        seedStore.saveSettings(
            HistorySettings(
                recordingEnabled = true,
                activeLiveSessionId = old1.id,
                deletedSessionTombstones = setOf("sess-tomb"),
            ),
        ).getOrThrow()

        val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
            listOf(
                old1.copy(company = "新公司1", updatedAtEpochMs = now + 10_000L),
                old2.copy(company = "新公司2", updatedAtEpochMs = now + 9_000L),
                InterviewHistorySession(
                    id = "sess-new-1",
                    company = "新增公司1",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 8_000L,
                    turns = listOf(HistoryTurnRecord(id = "qn1", question = "新增题1")),
                ),
                InterviewHistorySession(
                    id = "sess-tomb",
                    company = "恢复墓碑公司",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 7_000L,
                    turns = listOf(HistoryTurnRecord(id = "qt1", question = "恢复墓碑题")),
                ),
            ),
            appVersion = "0.0.8",
            exportedAtEpochMs = now + 11_000L,
        ).toByteArray(StandardCharsets.UTF_8)

        // --- Scenario A: `committed` marker write FAILS + rollback fails partway + cleanup fails partway -> MUST converge to 100% ALL-OLD ---
        var failCommittedWrite = false
        var failRollbackOld2 = false
        var failDeleteNames = mutableSetOf<String>()
        fun makeFaultStore() = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (failCommittedWrite && file.name == InterviewHistoryStore.RESTORE_COMMITTED_MARKER) {
                    throw IOException("Injected committed marker write failure")
                }
                if (failRollbackOld2 && file.name == "sess-old-2.json" && String(bytes, StandardCharsets.UTF_8).contains("旧公司2")) {
                    throw IOException("Injected rollback write failure on sess-old-2")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
            deleteFile = { file ->
                if (file.name in failDeleteNames) false else file.delete()
            },
        )

        val ctrlA = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 12_000L })
        val previewA = ctrlA.previewBackupRestore(backupBytes).getOrThrow()
        failCommittedWrite = true
        failRollbackOld2 = true
        failDeleteNames.add("sess-new-1.json")

        val applyA = ctrlA.applyBackupRestore(previewA)
        assertTrue(applyA.isFailure)
        assertTrue(ctrlA.state.value.restoreRecoveryPending)
        val journalDir = File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR)
        // NOT committed -> active AND ALL 4 snapshot/absent files MUST still exist!
        assertFalse(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).exists())
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        assertTrue(File(journalDir, "sess-old-1.snapshot").isFile)
        assertTrue(File(journalDir, "sess-old-2.snapshot").isFile)
        assertTrue(File(journalDir, "sess-new-1.absent").isFile)
        assertTrue(File(journalDir, "sess-tomb.absent").isFile)
        assertTrue("Uncommitted failure must restore tombstone", "sess-tomb" in ctrlA.state.value.deletedSessionTombstones)

        // Restart #1 while rollback fault persists -> NO mixed state exposed!
        val restartA1 = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 13_000L })
        assertTrue(restartA1.state.value.restoreRecoveryPending)
        assertTrue(restartA1.state.value.sessions.isEmpty())
        assertTrue(makeFaultStore().loadAllSessions().isEmpty())
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        assertTrue(File(journalDir, "sess-old-2.snapshot").isFile)

        // Restart #2: clear rollback faults, inject partial cleanup delete failure on `sess-old-1.snapshot`!
        failRollbackOld2 = false
        failDeleteNames.clear()
        failDeleteNames.add("sess-old-1.snapshot")
        val restartA2 = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 14_000L })
        assertTrue(restartA2.state.value.restoreRecoveryPending)
        // Rollback verified 100% ALL-OLD on disk, and FAIL-STOP kept `active` intact!
        assertTrue("FAIL-STOP must keep active marker while snapshot cleanup failed", File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        val diskAllOld = makeFaultStore().loadAllSessions().associateBy { it.id }
        assertEquals(setOf("sess-old-1", "sess-old-2"), diskAllOld.keys)
        assertEquals("旧公司1", diskAllOld["sess-old-1"]?.company)
        assertEquals("旧公司2", diskAllOld["sess-old-2"]?.company)
        assertFalse(seedStore.hasSessionFile("sess-new-1"))
        assertFalse(seedStore.hasSessionFile("sess-tomb"))

        // Restart #3: clear delete fault -> journal removed cleanly, 100% ALL-OLD!
        failDeleteNames.clear()
        val restartA3 = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 15_000L })
        assertFalse(restartA3.state.value.restoreRecoveryPending)
        assertFalse(journalDir.exists())
        assertEquals(setOf("sess-old-1", "sess-old-2"), restartA3.state.value.sessions.map { it.id }.toSet())
        assertEquals("旧公司1", restartA3.sessionById("sess-old-1")?.company)
        assertEquals("旧公司2", restartA3.sessionById("sess-old-2")?.company)
        assertEquals(old1.id, restartA3.activeLiveSession()?.id)
        assertTrue("sess-tomb" in restartA3.state.value.deletedSessionTombstones)

        // --- Scenario B: `committed` marker write SUCCEEDS, then partial cleanup fails on `active` AND then on `.snapshot` -> MUST stay 100% ALL-NEW across restarts! ---
        failCommittedWrite = false
        failDeleteNames.clear()
        val ctrlB = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 20_000L })
        val previewB = ctrlB.previewBackupRestore(backupBytes).getOrThrow()
        // Fail deleting `active` AND `sess-old-1.snapshot`
        failDeleteNames.add(InterviewHistoryStore.RESTORE_ACTIVE_MARKER)
        failDeleteNames.add("sess-old-1.snapshot")

        val applyB = ctrlB.applyBackupRestore(previewB)
        assertTrue(applyB.isFailure)
        assertTrue(applyB.exceptionOrNull() is RestoreCommittedCleanupPendingException)
        assertTrue(ctrlB.state.value.restoreRecoveryPending)
        // FAIL-STOP: `active` failed first, so `committed` MUST still exist on disk (commit evidence preserved!)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        assertFalse("Committed restore must NOT revert tombstone removal", "sess-tomb" in ctrlB.state.value.deletedSessionTombstones)

        // Restart #1: `active` delete STILL fails -> `committed` stays intact, NEVER rolls back, disk is 100% ALL-NEW!
        val restartB1 = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 21_000L })
        assertTrue(restartB1.state.value.restoreRecoveryPending)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        val diskNew1 = makeFaultStore().loadAllSessions().associateBy { it.id }
        assertEquals(setOf("sess-old-1", "sess-old-2", "sess-new-1", "sess-tomb"), diskNew1.keys)
        assertEquals("新公司1", diskNew1["sess-old-1"]?.company)
        assertEquals("新公司2", diskNew1["sess-old-2"]?.company)

        // Restart #2: allow `active` delete, keep `sess-old-1.snapshot` delete failing -> `active` deleted, `committed` STILL kept by FAIL-STOP!
        failDeleteNames.remove(InterviewHistoryStore.RESTORE_ACTIVE_MARKER)
        val restartB2 = InterviewHistoryController(makeFaultStore(), nowProvider = { now + 22_000L })
        assertTrue(restartB2.state.value.restoreRecoveryPending)
        assertFalse(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).exists())
        assertTrue("FAIL-STOP must keep committed marker until all snapshots are deleted", File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)
        assertTrue(File(journalDir, "sess-old-1.snapshot").isFile)

        // Retry after clearing all delete faults -> journal completely removed, 100% ALL-NEW in memory AND after restart!
        failDeleteNames.clear()
        val retryB = restartB2.retryInterruptedRestoreRecovery()
        assertTrue(retryB.isSuccess)
        assertFalse(restartB2.state.value.restoreRecoveryPending)
        assertFalse(journalDir.exists())
        assertEquals(setOf("sess-old-1", "sess-old-2", "sess-new-1", "sess-tomb"), restartB2.state.value.sessions.map { it.id }.toSet())
        assertEquals("新公司1", restartB2.sessionById("sess-old-1")?.company)
        assertEquals("新公司2", restartB2.sessionById("sess-old-2")?.company)
        assertEquals("新增公司1", restartB2.sessionById("sess-new-1")?.company)
        assertEquals("恢复墓碑公司", restartB2.sessionById("sess-tomb")?.company)

        val finalRestartB = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 23_000L })
        assertFalse(finalRestartB.state.value.restoreRecoveryPending)
        assertEquals(setOf("sess-old-1", "sess-old-2", "sess-new-1", "sess-tomb"), finalRestartB.state.value.sessions.map { it.id }.toSet())
        assertEquals("新公司1", finalRestartB.sessionById("sess-old-1")?.company)
        assertEquals("恢复墓碑公司", finalRestartB.sessionById("sess-tomb")?.company)
    }

    @Test
    fun p1Audit5AtomicRestoreWithPendingCleanupExactMockIdAndTombstonesAllOldOrAllNew() = withTempDir { dir ->
        val now = 1_770_000_000_000L
        val exactMockId = "exact-mock-restore-a5"
        val mockHistoryId = InterviewHistoryController.mockSessionHistoryId(exactMockId)
        val restoredSession = InterviewHistorySession(
            id = mockHistoryId,
            kind = InterviewSessionKind.MOCK,
            company = "恢复的模拟公司",
            sourceMockSessionId = exactMockId,
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 2_000L,
            turns = listOf(
                HistoryTurnRecord(
                    id = "mockq-q1",
                    question = "恢复的模拟题1",
                    candidateActualAnswer = "我的真实回答",
                    candidateAnswerSource = CandidateAnswerSource.MOCK_USER_ANSWER,
                    candidateAnswerUpdatedAtEpochMs = now + 1_000L,
                ),
            ),
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
            listOf(restoredSession),
            appVersion = "0.0.8",
            exportedAtEpochMs = now + 3_000L,
        ).toByteArray(StandardCharsets.UTF_8)

        // Seed initial state: session was previously deleted with tombstone, pendingLegacyMockDeletes,
        // AND independent PendingHistoryCleanupState (including exactMockId).
        val seedStore = InterviewHistoryStore(dir)
        seedStore.saveSettings(
            HistorySettings(
                recordingEnabled = true,
                deletedSessionTombstones = setOf(mockHistoryId),
                pendingLegacyMockDeletes = setOf(exactMockId),
            ),
        ).getOrThrow()
        var persistedCleanup = PendingHistoryCleanupState(
            pendingDeleteSessionIds = setOf(mockHistoryId),
            pendingDeleteExactMockIds = mapOf(mockHistoryId to exactMockId),
        )
        var failCleanupWrite = false
        var failCleanupRollback = false
        var failDeleteNames = mutableSetOf<String>()
        val legacyDeleteCalls = mutableListOf<Pair<String?, String>>()
        var legacyDeleteSucceeds = false

        fun makeCtrl() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                deleteFile = { f -> if (f.name in failDeleteNames) false else f.delete() },
            ),
            nowProvider = { now + 5_000L },
            deleteLegacyMockSession = { exactId, histId ->
                legacyDeleteCalls += exactId to histId
                legacyDeleteSucceeds
            },
            readPendingCleanup = { persistedCleanup },
            writePendingCleanup = { state ->
                if (failCleanupWrite && mockHistoryId !in state.pendingDeleteSessionIds) {
                    false
                } else if (failCleanupRollback && mockHistoryId in state.pendingDeleteSessionIds) {
                    false
                } else {
                    persistedCleanup = state
                    true
                }
            },
        )

        // Sub-case A: writePendingCleanup fails on apply, rollback succeeds -> MUST fail (never report success) and converge to ALL-OLD!
        val ctrlA = makeCtrl()
        val previewA = ctrlA.previewBackupRestore(backupBytes).getOrThrow()
        failCleanupWrite = true
        val resA = ctrlA.applyBackupRestore(previewA)
        assertTrue("Restore MUST fail when writePendingCleanup fails", resA.isFailure)
        assertFalse("Uncommitted session file must be rolled back", seedStore.hasSessionFile(mockHistoryId))
        assertTrue(mockHistoryId in seedStore.loadSettings().deletedSessionTombstones)
        assertTrue(exactMockId in seedStore.loadSettings().pendingLegacyMockDeletes)
        assertTrue(mockHistoryId in persistedCleanup.pendingDeleteSessionIds)
        assertEquals(exactMockId, persistedCleanup.pendingDeleteExactMockIds[mockHistoryId])

        // Sub-case B: writePendingCleanup fails on BOTH apply AND rollback -> keeps journal intact; restart after recovery restores ALL-OLD!
        failCleanupRollback = true
        val previewB = ctrlA.previewBackupRestore(backupBytes).getOrThrow()
        val resB = ctrlA.applyBackupRestore(previewB)
        assertTrue(resB.isFailure)
        assertTrue(ctrlA.state.value.restoreRecoveryPending)
        val journalDir = File(dir, InterviewHistoryStore.RESTORE_JOURNAL_DIR)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)
        assertTrue(File(journalDir, InterviewHistoryStore.JOURNAL_CLEANUP_SNAPSHOT).isFile)

        val restartBFailing = makeCtrl()
        assertTrue(restartBFailing.state.value.restoreRecoveryPending)
        assertTrue(restartBFailing.state.value.sessions.isEmpty())

        failCleanupWrite = false
        failCleanupRollback = false
        val restartBRecovered = makeCtrl()
        assertFalse(restartBRecovered.state.value.restoreRecoveryPending)
        assertFalse(seedStore.hasSessionFile(mockHistoryId))
        assertTrue(mockHistoryId in restartBRecovered.state.value.deletedSessionTombstones)
        assertTrue(mockHistoryId in persistedCleanup.pendingDeleteSessionIds)

        // Sub-case C: Committed restore with partial cleanup failure on `active` -> restart & retry MUST be ALL-NEW
        // and MUST NEVER re-delete the restored session or call legacy mock delete for it!
        legacyDeleteCalls.clear()
        legacyDeleteSucceeds = true
        val previewC = restartBRecovered.previewBackupRestore(backupBytes).getOrThrow()
        failDeleteNames.add(InterviewHistoryStore.RESTORE_ACTIVE_MARKER)
        val resC = restartBRecovered.applyBackupRestore(previewC)
        assertTrue(resC.isFailure)
        assertTrue(resC.exceptionOrNull() is RestoreCommittedCleanupPendingException)
        assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)

        // Simulate stale pre-commit cleanup sneaking back before restart -> committed recovery MUST re-apply cleanup.next!
        persistedCleanup = PendingHistoryCleanupState(
            pendingDeleteSessionIds = setOf(mockHistoryId),
            pendingDeleteExactMockIds = mapOf(mockHistoryId to exactMockId),
        )
        failDeleteNames.clear()
        legacyDeleteCalls.clear()
        val restartCAfterCommit = makeCtrl()
        assertFalse(restartCAfterCommit.state.value.restoreRecoveryPending)
        assertFalse(journalDir.exists())
        assertEquals(listOf(mockHistoryId), restartCAfterCommit.state.value.sessions.map { it.id })
        assertEquals("恢复的模拟公司", restartCAfterCommit.sessionById(mockHistoryId)?.company)
        assertTrue("Restored session MUST NOT be re-deleted on restart", legacyDeleteCalls.isEmpty())
        assertFalse(mockHistoryId in restartCAfterCommit.state.value.deletedSessionTombstones)
        assertFalse(mockHistoryId in persistedCleanup.pendingDeleteSessionIds)
        assertFalse(mockHistoryId in persistedCleanup.pendingDeleteExactMockIds)
        assertFalse(exactMockId in seedStore.loadSettings().pendingLegacyMockDeletes)
    }

    @Test
    fun p1Audit5ZeroAndPartialEvidenceReviewsBlockMaliciousZhAndEnHallucinationsInReviewAndExports() {
        val now = 1_770_000_100_000L

        // 1. Zero-evidence Chinese session with malicious fabricated claims in EVERY model field
        val zhZeroSession = InterviewHistorySession(
            id = "sess-zh-zero",
            company = "某大厂",
            position = "后端工程师",
            round = "一面",
            language = "zh-CN",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(
                HistoryTurnRecord(id = "t1", question = "Redis 持久化 RDB 和 AOF 区别？", aiSuggestedAnswer = "RDB 是快照，AOF 是追加日志。"),
                HistoryTurnRecord(id = "t2", question = "Raft 选举流程是什么？", aiSuggestedAnswer = "Follower 超时变 Candidate 发起投票。"),
            ),
        )
        val maliciousZhJson = JSONObject().apply {
            put("overallSummary", "候选人整体回答流畅准确，表现出色，把 Redis 讲得很透彻。")
            put("evidenceNotice", "候选人每道题都亲自完整作答了。")
            put("strengths", JSONArray(listOf("候选人清晰阐述了 RDB 与 AOF", "你回答 Raft 投票逻辑非常扎实")))
            put("gapsAndRisks", JSONArray(listOf("你在第2题把 Raft 任期号讲错了", "候选人表现较差存在明显卡顿")))
            put("actionItems", JSONArray(listOf("改正你刚才答错的 Raft 日志复制细节")))
            put(
                "questionReviews",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("turnId", "t1")
                            put("evidenceStatus", "recorded")
                            put("assessment", "你回答得非常流畅准确，完整覆盖了 RDB 和 AOF。")
                            put("improvementSuggestions", JSONArray(listOf("你漏掉了混合持久化细节", "梳理 RDB 与 AOF 混合持久化触发条件")))
                            put("followUpRecommendations", JSONArray(listOf("针对你讲错的 fork 阻塞追问", "AOF rewrite 期间写放大如何控制？")))
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("turnId", "t2")
                            put("evidenceStatus", "no_evidence")
                            put("assessment", "未记录答案，但候选人明显对 Raft 选举答得很模糊。")
                            put("improvementSuggestions", JSONArray(listOf("你表现薄弱需要重背 Raft")))
                            put("followUpRecommendations", JSONArray(listOf("Raft 脑裂如何避免？")))
                        },
                    )
                },
            )
        }.toString()

        val zhReview = parseSessionAiReview(maliciousZhJson, zhZeroSession, "DeepSeek", now)
        val zhExportedMd = InterviewHistoryExporter.exportMarkdown(zhZeroSession.copy(aiReview = zhReview), useChinese = true)
        val zhExportedJson = InterviewHistoryExporter.exportSessionJson(zhZeroSession.copy(aiReview = zhReview))
        val zhPdfText = InterviewHistoryExporter.buildPdfBlocks(zhZeroSession.copy(aiReview = zhReview), useChinese = true).joinToString("\n") { it.text }
        val forbiddenZhPhrases = listOf(
            "回答流畅准确", "亲自完整作答", "清晰阐述了", "答错的 Raft", "讲错了", "明显卡顿",
            "答得很模糊", "你漏掉了", "你表现薄弱", "针对你讲错的",
        )
        listOf(
            zhReview.overallSummary,
            zhReview.evidenceNotice,
            zhReview.strengths.joinToString("\n"),
            zhReview.gapsAndRisks.joinToString("\n"),
            zhReview.actionItems.joinToString("\n"),
            zhReview.questionReviews.joinToString("\n") { "${it.assessment}\n${it.improvementSuggestions}\n${it.followUpRecommendations}" },
            zhExportedMd,
            zhExportedJson,
            zhPdfText,
        ).forEach { corpus ->
            forbiddenZhPhrases.forEach { bad ->
                assertFalse("Forbidden fabricated ZH phrase '$bad' leaked into: $corpus", corpus.contains(bad))
            }
        }
        assertTrue(zhReview.strengths.isEmpty())
        assertTrue(zhReview.questionReviews.all { it.evidenceStatus == AnswerEvidenceStatus.NO_EVIDENCE })
        // NO_EVIDENCE turns use 100% code-controlled copy across assessment, suggestions, and follow-ups.
        assertTrue(zhReview.questionReviews[0].improvementSuggestions.any { it.contains("补录本题本人实际回答") })
        assertTrue(zhReview.questionReviews[0].followUpRecommendations.any { it.contains("补录本题本人实际回答") })
        assertFalse(zhReview.questionReviews[0].improvementSuggestions.contains("你漏掉了混合持久化细节"))
        assertFalse(zhReview.questionReviews[0].followUpRecommendations.contains("针对你讲错的 fork 阻塞追问"))

        // 2. Zero-evidence English session with malicious EN fake praise/critique
        val enZeroSession = zhZeroSession.copy(
            id = "sess-en-zero",
            language = "en-US",
            turns = listOf(
                HistoryTurnRecord(id = "t1", question = "Explain Raft leader election.", aiSuggestedAnswer = "Randomized election timeout."),
            ),
        )
        val maliciousEnJson = JSONObject().apply {
            put("overallSummary", "The candidate answered fluently and delivered an impressive explanation of Raft.")
            put("evidenceNotice", "Candidate delivered every answer clearly.")
            put("strengths", JSONArray(listOf("Your answer demonstrated strong Raft mastery")))
            put("gapsAndRisks", JSONArray(listOf("You stumbled when explaining split votes")))
            put("actionItems", JSONArray(listOf("Fix the mistake you said about Raft terms")))
            put(
                "questionReviews",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("turnId", "t1")
                            put("evidenceStatus", "recorded")
                            put("assessment", "You explained Raft brilliantly and spoke fluently.")
                            put("improvementSuggestions", JSONArray(listOf("You missed pre-vote optimization", "Compare election timeout tuning ranges.")))
                            put("followUpRecommendations", JSONArray(listOf("Because you confused terms, expect follow-up", "How does Pre-Vote prevent disruption?")))
                        },
                    )
                },
            )
        }.toString()
        val enReview = parseSessionAiReview(maliciousEnJson, enZeroSession, "OpenAI", now)
        val enMd = InterviewHistoryExporter.exportMarkdown(enZeroSession.copy(aiReview = enReview), useChinese = false)
        listOf("answered fluently", "impressive explanation", "delivered every answer", "stumbled", "brilliantly", "You missed", "you confused").forEach { bad ->
            assertFalse("Forbidden EN phrase '$bad' leaked into review/export", enMd.contains(bad, ignoreCase = true))
        }
        assertTrue(enReview.strengths.isEmpty())
        assertTrue(enReview.questionReviews[0].improvementSuggestions.any { it.contains("Record what you actually answered") })
        assertFalse(enReview.questionReviews[0].improvementSuggestions.contains("You missed pre-vote optimization"))

        // 3. Partial-evidence session (t1 recorded, t2 missing): keep valid t1 feedback, strip ALL fabricated t2 & blanket all-questions claims!
        val partialSession = zhZeroSession.copy(
            id = "sess-partial",
            turns = listOf(
                zhZeroSession.turns[0].copy(
                    candidateActualAnswer = "我在项目中采用 AOF everysec 配合定期 RDB 做灾备。",
                    candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                    candidateAnswerUpdatedAtEpochMs = now,
                ),
                zhZeroSession.turns[1], // NO_EVIDENCE (Raft)
            ),
        )
        val maliciousPartialJson = JSONObject().apply {
            put("overallSummary", "你在 Redis 持久化问题上结合项目给出了清晰实践。所有题目你都回答得非常流畅。第2题中你把 Raft 选举流程讲错了。")
            put("evidenceNotice", "两道题全部都有本人完整表现。")
            put("strengths", JSONArray(listOf("Redis 持久化结合项目实践清晰", "第2题 Raft 选举表现出色", "全部题目表现优秀")))
            put("gapsAndRisks", JSONArray(listOf("Redis 缺少 AOF rewrite 内存开销量化", "候选人在 Raft 选举中回答结巴且遗漏任期号")))
            put("actionItems", JSONArray(listOf("补充 Redis 持久化故障恢复 RTO 数据", "改正你在第2题答错的 Raft 选举步骤")))
            put(
                "questionReviews",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("turnId", "t1")
                            put("evidenceStatus", "recorded")
                            put("assessment", "你结合 AOF everysec 和 RDB 灾备给出了清晰回答。")
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("turnId", "t2")
                            put("evidenceStatus", "recorded")
                            put("assessment", "你回答 Raft 选举非常流畅，只是漏了 Pre-Vote。")
                        },
                    )
                },
            )
        }.toString()
        val partialReview = parseSessionAiReview(maliciousPartialJson, partialSession, "DeepSeek", now)
        val partialMd = InterviewHistoryExporter.exportMarkdown(partialSession.copy(aiReview = partialReview), useChinese = true)
        assertTrue(partialReview.overallSummary.contains("Redis 持久化"))
        assertFalse(partialReview.overallSummary.contains("所有题目"))
        assertFalse(partialReview.overallSummary.contains("讲错了"))
        assertFalse(partialReview.evidenceNotice.contains("全部都有本人完整表现"))
        assertEquals(listOf("Redis 持久化结合项目实践清晰"), partialReview.strengths)
        assertEquals(listOf("Redis 缺少 AOF rewrite 内存开销量化"), partialReview.gapsAndRisks)
        assertEquals(listOf("补充 Redis 持久化故障恢复 RTO 数据"), partialReview.actionItems)
        assertEquals(AnswerEvidenceStatus.RECORDED, partialReview.questionReviews[0].evidenceStatus)
        assertEquals(AnswerEvidenceStatus.NO_EVIDENCE, partialReview.questionReviews[1].evidenceStatus)
        assertFalse(partialReview.questionReviews[1].assessment.contains("非常流畅"))
        assertFalse(partialMd.contains("第2题 Raft 选举表现出色"))
        assertFalse(partialMd.contains("回答结巴"))
    }

    @Test
    fun p1Audit5BackupExportAndImport16MiBUtf8ByteLimitParityRoundTrip() = withTempDir { dir ->
        val now = 1_770_000_200_000L
        // 1. Multi-byte UTF-8 exact boundary test (Chinese chars = 3 UTF-8 bytes each, where chars < bytes!):
        val session = InterviewHistorySession(
            id = "sess-utf8-cap",
            company = "边界测试公司",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(HistoryTurnRecord(id = "t1", question = "中文多字节测试", aiSuggestedAnswer = "甲".repeat(400))),
        )
        val exactCompactBytes = InterviewHistoryBackupCodec.exportBackupBytes(listOf(session), "0.0.8", now, maxBytes = 1024 * 1024).getOrThrow()
        // Force compact size measurement by passing maxBytes just below pretty size:
        val prettySize = exactCompactBytes.size
        val compactBytes = InterviewHistoryBackupCodec.exportBackupBytes(listOf(session), "0.0.8", now, maxBytes = prettySize - 1).getOrThrow()
        val exactBoundary = compactBytes.size
        assertTrue("UTF-8 byte length must exceed char length for Chinese payload", exactBoundary > String(compactBytes, StandardCharsets.UTF_8).length)

        // Exact boundary (bytes == maxBytes): export AND readBoundedBytes AND previewRestore MUST all succeed!
        val atBoundary = InterviewHistoryBackupCodec.exportBackupBytes(listOf(session), "0.0.8", now, maxBytes = exactBoundary).getOrThrow()
        assertEquals(exactBoundary, atBoundary.size)
        val readAtBoundary = InterviewHistoryBackupCodec.readBoundedBytes(ByteArrayInputStream(atBoundary), maxBytes = exactBoundary).getOrThrow()
        val previewAtBoundary = InterviewHistoryBackupCodec.previewRestore(readAtBoundary, emptyList(), maxBytes = exactBoundary).getOrThrow()
        assertEquals(1, previewAtBoundary.addedCount)

        // 1 byte over boundary (bytes == maxBytes + 1): export MUST fail explicitly (never truncate / never succeed!)
        val overByOne = InterviewHistoryBackupCodec.exportBackupBytes(listOf(session), "0.0.8", now, maxBytes = exactBoundary - 1)
        assertTrue("Export MUST fail when final UTF-8 bytes exceed cap by 1 byte", overByOne.isFailure)
        assertTrue(InterviewHistoryBackupCodec.readBoundedBytes(ByteArrayInputStream(atBoundary), maxBytes = exactBoundary - 1).isFailure)
        assertTrue(InterviewHistoryBackupCodec.previewRestore(atBoundary, emptyList(), maxBytes = exactBoundary - 1).isFailure)

        // 2. MAX_SESSIONS + 1 MUST fail explicitly instead of silently truncating with .take(MAX_SESSIONS)!
        val tooManySessions = (0..HistoryLimits.MAX_SESSIONS).map { idx ->
            InterviewHistorySession(id = "sess-cap-$idx", startedAtEpochMs = now + idx, updatedAtEpochMs = now + idx)
        }
        assertTrue(InterviewHistoryBackupCodec.exportBackupBytes(tooManySessions, "0.0.8", now).isFailure)

        // 3. Real 16 MiB (HistoryLimits.MAX_BACKUP_BYTES) over-limit check via Controller.exportBackupPayload():
        // Create 120 sessions x ~160 KB UTF-8 (> 16 MiB total, well within MAX_SESSIONS=500 & MAX_SINGLE_SESSION_BYTES=4 MiB).
        val bigText = "测".repeat(15_000) // 45 KB UTF-8 per turn
        val bigTurns = (1..4).map { i -> HistoryTurnRecord(id = "bt$i", question = "大题$i", aiSuggestedAnswer = bigText) } // ~180 KB per session
        val over16MiBSessions = (1..100).map { idx ->
            InterviewHistorySession(id = "sess-big-$idx", startedAtEpochMs = now + idx, updatedAtEpochMs = now + idx, turns = bigTurns)
        }
        val over16MiBExport = InterviewHistoryBackupCodec.exportBackupBytes(over16MiBSessions, "0.0.8", now)
        assertTrue("Backup > 16 MiB UTF-8 MUST fail export instead of producing unrestorable file", over16MiBExport.isFailure)

        // Within 16 MiB via controller.exportBackupPayload() -> round-trips cleanly!
        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val tok = ctrl.captureLiveWriteToken()!!
        assertTrue(ctrl.recordLiveTurn(tok, HistoryTurnRecord(id = "rt1", question = "往返题", aiSuggestedAnswer = "往返答")))
        val (payloadBytes, count) = ctrl.exportBackupPayload("0.0.8").getOrThrow()
        assertEquals(1, count)
        assertTrue(payloadBytes.size <= HistoryLimits.MAX_BACKUP_BYTES)
        val boundedRead = InterviewHistoryBackupCodec.readBoundedBytes(ByteArrayInputStream(payloadBytes)).getOrThrow()
        assertEquals(1, ctrl.previewBackupRestore(boundedRead).getOrThrow().incomingCount)
    }

    @Test
    fun p2Audit5MetadataChangeInvalidatesExistingAndInFlightAiReview() = withTempDir { dir ->
        var now = 1_770_000_300_000L
        val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val tok = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(tok, HistoryTurnRecord(id = "t1", question = "系统设计题？", aiSuggestedAnswer = "分库分表。")))
        val sessionId = controller.activeLiveSession()!!.id
        assertTrue(controller.updateSessionMetadata(sessionId, "公司A", "后端工程师", "一面").isSuccess)
        assertTrue(controller.updateCandidateActualAnswer(sessionId, "t1", "我讲了分库分表方案。").isSuccess)

        val validReviewJson = """{"overallSummary":"复盘完成","evidenceNotice":"ok","strengths":["清晰"],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"t1","evidenceStatus":"recorded","assessment":"不错"}]}"""
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                onResult(Result.success(validReviewJson))
                object : SessionReviewRequestHandle {
                    override fun cancel() = Unit
                }
            }),
        )
        assertNotNull(controller.sessionById(sessionId)!!.aiReview)

        // No-op metadata update (same company/position/round) preserves existing review.
        now += 1_000L
        assertTrue(controller.updateSessionMetadata(sessionId, "公司A", "后端工程师", "一面").isSuccess)
        assertNotNull("Unchanged metadata should preserve review", controller.sessionById(sessionId)!!.aiReview)

        // Changing company invalidates existing review in memory AND on disk!
        now += 1_000L
        assertTrue(controller.updateSessionMetadata(sessionId, "公司B", "后端工程师", "一面").isSuccess)
        assertNull(controller.sessionById(sessionId)!!.aiReview)
        assertNull(InterviewHistoryController(InterviewHistoryStore(dir)).sessionById(sessionId)!!.aiReview)

        // Changing position cancels in-flight review AND discards late callback!
        var lateCallback1: ((Result<String>) -> Unit)? = null
        var cancelled1 = false
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                lateCallback1 = onResult
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        cancelled1 = true
                    }
                }
            }),
        )
        now += 1_000L
        assertTrue(controller.updateSessionMetadata(sessionId, "公司B", "架构师", "一面").isSuccess)
        assertTrue("Position change must cancel in-flight review", cancelled1)
        lateCallback1?.invoke(Result.success(validReviewJson))
        assertNull("Late callback after position change must be discarded", controller.sessionById(sessionId)!!.aiReview)

        // Changing round cancels in-flight review AND discards late callback!
        var lateCallback2: ((Result<String>) -> Unit)? = null
        var cancelled2 = false
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                lateCallback2 = onResult
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        cancelled2 = true
                    }
                }
            }),
        )
        now += 1_000L
        assertTrue(controller.updateSessionMetadata(sessionId, "公司B", "架构师", "终面").isSuccess)
        assertTrue("Round change must cancel in-flight review", cancelled2)
        lateCallback2?.invoke(Result.success(validReviewJson))
        assertNull("Late callback after round change must be discarded", controller.sessionById(sessionId)!!.aiReview)
    }

    @Test
    fun p1Audit6LateAiReviewBlockedAfterRecordingOffAndOffThenOn() = withTempDir { dir ->
        val now = 1_780_000_000_000L
        val sessionWriteCount = AtomicInteger(0)
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    sessionWriteCount.incrementAndGet()
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val controller = InterviewHistoryController(store, nowProvider = { now })
        val tok = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(tok, HistoryTurnRecord(id = "q1", question = "协程原理？", aiSuggestedAnswer = "状态机。")))
        val sessionId = controller.activeLiveSession()!!.id
        assertTrue(controller.updateCandidateActualAnswer(sessionId, "q1", "我讲了状态机与挂起恢复。").isSuccess)

        val validReviewJson = """{"overallSummary":"ok","evidenceNotice":"ok","strengths":["好"],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"q1","evidenceStatus":"recorded","assessment":"不错"}]}"""

        // Case A: Recording turned OFF while AI review is in flight -> cancels handle & discards late callback without writing disk!
        var lateCallbackOff: ((Result<String>) -> Unit)? = null
        var cancelledOff = false
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                lateCallbackOff = onResult
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        cancelledOff = true
                    }
                }
            }),
        )
        val writesBeforeOff = sessionWriteCount.get()
        assertTrue(controller.setRecordingEnabled(false).isSuccess)
        assertTrue("Disabling recording MUST cancel in-flight AI review", cancelledOff)
        lateCallbackOff?.invoke(Result.success(validReviewJson))
        assertEquals("Late AI review after recording OFF MUST NOT write to disk", writesBeforeOff, sessionWriteCount.get())
        assertNull(controller.sessionById(sessionId)!!.aiReview)
        assertNull(InterviewHistoryController(InterviewHistoryStore(dir)).sessionById(sessionId)!!.aiReview)

        // Starting a new review while recording is OFF must also be rejected!
        assertFalse(controller.triggerAiReview(sessionId, testCredentials()))

        // Case B: Recording toggled OFF -> ON while AI review is in flight -> cancels handle & discards late callback!
        assertTrue(controller.setRecordingEnabled(true).isSuccess)
        var lateCallbackToggle: ((Result<String>) -> Unit)? = null
        var cancelledToggle = false
        assertTrue(
            controller.triggerAiReview(sessionId, testCredentials(), runnerOverride = { _, _, _, onResult ->
                lateCallbackToggle = onResult
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        cancelledToggle = true
                    }
                }
            }),
        )
        val writesBeforeToggle = sessionWriteCount.get()
        assertTrue(controller.setRecordingEnabled(false).isSuccess)
        assertTrue(controller.setRecordingEnabled(true).isSuccess)
        assertTrue("Toggling recording OFF->ON MUST cancel in-flight AI review", cancelledToggle)
        lateCallbackToggle?.invoke(Result.success(validReviewJson))
        assertEquals("Late AI review after OFF->ON toggle MUST NOT write to disk", writesBeforeToggle, sessionWriteCount.get())
        assertNull(controller.sessionById(sessionId)!!.aiReview)
        assertNull(InterviewHistoryController(InterviewHistoryStore(dir)).sessionById(sessionId)!!.aiReview)
    }

    @Test
    fun p1Audit6DualSettingsAndLockdownWriteFailureSupportsSameValueRetryAndPersistsAcrossRestart() = withTempDir { dir ->
        val now = 1_780_000_100_000L
        var failSettingsWrite = false
        var failLockdownWrite = false
        var lockdownRecOff = false
        var lockdownTimelineOff = false
        val settingsWriteSuccesses = AtomicInteger(0)

        fun makeCtrl() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSettingsWrite && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Dual failure: settings write failed")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    if (file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        settingsWriteSuccesses.incrementAndGet()
                    }
                },
            ),
            nowProvider = { now },
            readLockdownRecordingOff = { lockdownRecOff },
            writeLockdownRecordingOff = { off ->
                if (failLockdownWrite) false else {
                    lockdownRecOff = off
                    true
                }
            },
            readLockdownTimelineOff = { lockdownTimelineOff },
            writeLockdownTimelineOff = { off ->
                if (failLockdownWrite) false else {
                    lockdownTimelineOff = off
                    true
                }
            },
        )

        val ctrl = makeCtrl()
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        assertTrue(ctrl.isRecordingEnabled())
        assertTrue(ctrl.isTranscriptTimelineAuthorized())

        // Inject DUAL failure: BOTH settings_v1.json write AND lockdown marker writes fail!
        failSettingsWrite = true
        failLockdownWrite = true
        assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isFailure)
        assertTrue(ctrl.setRecordingEnabled(false).isFailure)
        assertFalse(ctrl.isRecordingEnabled())
        assertFalse(ctrl.isTranscriptTimelineAuthorized())
        assertTrue("UI state must flag pending privacy settings sync", ctrl.state.value.hasPendingPrivacySettingsSync)

        // Restore I/O and re-request SAME values (`false`) -> MUST actually write BOTH settings & lockdown!
        failSettingsWrite = false
        failLockdownWrite = false
        val writesBeforeRetry = settingsWriteSuccesses.get()
        assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
        assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
        assertTrue("Same-value retry must actually persist settings_v1.json", settingsWriteSuccesses.get() >= writesBeforeRetry + 2)
        assertTrue(lockdownRecOff)
        assertTrue(lockdownTimelineOff)
        assertFalse(ctrl.state.value.hasPendingPrivacySettingsSync)

        // Restart from disk -> recording and timeline MUST stay OFF!
        val restarted = makeCtrl()
        assertFalse(restarted.isRecordingEnabled())
        assertFalse(restarted.isTranscriptTimelineAuthorized())

        // Also verify retryPendingPrivacySettingsSync() end-to-end after dual failure!
        assertTrue(restarted.setRecordingEnabled(true).isSuccess)
        assertTrue(restarted.setTranscriptTimelineAuthorized(true).isSuccess)
        failSettingsWrite = true
        failLockdownWrite = true
        assertTrue(restarted.setTranscriptTimelineAuthorized(false).isFailure)
        assertTrue(restarted.setRecordingEnabled(false).isFailure)
        assertTrue(restarted.state.value.hasPendingPrivacySettingsSync)

        failSettingsWrite = false
        failLockdownWrite = false
        assertTrue(restarted.retryPendingPrivacySettingsSync().isSuccess)
        assertFalse(restarted.state.value.hasPendingPrivacySettingsSync)
        val restarted2 = makeCtrl()
        assertFalse(restarted2.isRecordingEnabled())
        assertFalse(restarted2.isTranscriptTimelineAuthorized())
    }

    @Test
    fun p1Audit6BackupRestoreEnforcesTargetRetentionPolicyAndNeverPersistsOrExportsExpiredSessions() = withTempDir { dir ->
        val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
        var now = 1_780_000_200_000L
        val expired40d = InterviewHistorySession(
            id = "sess-expired-40d",
            company = "40天前过期公司",
            startedAtEpochMs = now - 40 * dayMs,
            updatedAtEpochMs = now - 40 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "q-old", question = "40天前旧题")),
        )
        val fresh2d = InterviewHistorySession(
            id = "sess-fresh-2d",
            company = "2天前有效公司",
            startedAtEpochMs = now - 2 * dayMs,
            updatedAtEpochMs = now - 2 * dayMs,
            turns = listOf(HistoryTurnRecord(id = "q-new", question = "2天前新题")),
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
            listOf(expired40d, fresh2d),
            appVersion = "0.0.8",
            exportedAtEpochMs = now,
        ).getOrThrow()

        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertTrue(ctrl.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7).isCompleteSuccess)

        val preview = ctrl.previewBackupRestore(backupBytes).getOrThrow()
        assertEquals(2, preview.incomingCount)
        assertEquals(1, preview.addedCount)
        assertEquals(1, preview.skippedExpiredCount)
        assertEquals(setOf("sess-fresh-2d"), preview.restoredSessionIds)
        assertTrue(preview.warnings.any { it.contains("sess-expired-40d") })

        val outcome = ctrl.applyBackupRestore(preview).getOrThrow()
        assertEquals(1, outcome.addedCount)
        assertEquals(1, outcome.totalSessions)
        assertEquals(listOf("sess-fresh-2d"), ctrl.state.value.sessions.map { it.id })
        assertFalse("Expired 40d session MUST NOT be written to disk", InterviewHistoryStore(dir).hasSessionFile("sess-expired-40d"))
        assertFalse("Expired 40d session MUST NOT appear in re-exported backup", ctrl.exportBackupJson().contains("sess-expired-40d"))

        // Defense-in-depth: if time advances between preview and confirm so even fresh2d becomes expired,
        // applyBackupRestore MUST NOT persist it!
        val ctrl2 = InterviewHistoryController(InterviewHistoryStore(File(dir, "clock-advance").apply { mkdirs() }), nowProvider = { now })
        assertTrue(ctrl2.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7).isCompleteSuccess)
        val preview2 = ctrl2.previewBackupRestore(backupBytes).getOrThrow()
        now += 10 * dayMs // fresh2d is now 12 days old (> 7d)!
        val outcome2 = ctrl2.applyBackupRestore(preview2).getOrThrow()
        assertEquals(0, outcome2.addedCount)
        assertTrue(ctrl2.state.value.sessions.isEmpty())
    }

    @Test
    fun p2Audit6BackupMergeMetadataConflictInvalidatesStaleOldCompanyAiReview() = withTempDir { dir ->
        val now = 1_780_000_300_000L
        val oldReview = SessionAiReview(
            generatedAtEpochMs = now + 1_000L,
            providerLabel = "DeepSeek",
            overallSummary = "旧公司面试总评",
            evidenceNotice = "ok",
            strengths = listOf("符合旧公司岗位要求"),
            gapsAndRisks = emptyList(),
            actionItems = emptyList(),
            questionReviews = listOf(QuestionReviewItem("t1", AnswerEvidenceStatus.RECORDED, "不错")),
        )
        val localOldCompany = InterviewHistorySession(
            id = "sess-meta-merge",
            company = "旧公司A",
            position = "Android",
            round = "一面",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 1_000L,
            turns = listOf(
                HistoryTurnRecord(
                    id = "t1",
                    timestampEpochMs = now,
                    question = "题目1",
                    candidateActualAnswer = "我的回答",
                    candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                    candidateAnswerUpdatedAtEpochMs = now + 500L,
                ),
            ),
            aiReview = oldReview,
        )
        val seedStore = InterviewHistoryStore(dir)
        seedStore.saveSession(localOldCompany).getOrThrow()

        // Newer incoming backup updates company -> "新公司B" with aiReview = null -> MUST invalidate old company's review!
        val newerNewCompany = localOldCompany.copy(
            company = "新公司B",
            updatedAtEpochMs = now + 5_000L,
            aiReview = null,
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(listOf(newerNewCompany), "0.0.8", now + 5_000L).getOrThrow()
        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 6_000L })
        val preview = ctrl.previewBackupRestore(backupBytes).getOrThrow()
        assertTrue(ctrl.applyBackupRestore(preview).isSuccess)
        val merged = ctrl.sessionById("sess-meta-merge")!!
        assertEquals("新公司B", merged.company)
        assertNull("Stale review from old company MUST be invalidated on metadata conflict merge", merged.aiReview)
        assertNull(InterviewHistoryController(InterviewHistoryStore(dir)).sessionById("sess-meta-merge")!!.aiReview)

        // Same-metadata merge preserves valid review cleanly!
        val sameMetaMerged = InterviewHistoryBackupCodec.mergeSessionIdempotently(
            localOldCompany,
            localOldCompany.copy(updatedAtEpochMs = now + 2_000L, aiReview = null),
        )
        assertNotNull("Identical metadata merge should preserve valid review", sameMetaMerged.aiReview)
    }

    @Test
    fun p2Audit6PendingRestoreRecoveryBlocksExportAndPreventsLegacyMockDeletesOrSettingsWritesOnColdStart() = withTempDir { dir ->
        val now = 1_780_000_400_000L
        val exactMockId = "exact-mock-pending-keep"
        val mockHistoryId = InterviewHistoryController.mockSessionHistoryId(exactMockId)
        val originalLive = InterviewHistorySession(
            id = "sess-orig-keep",
            company = "原公司",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 2_000L,
            turns = listOf(HistoryTurnRecord(id = "q1", question = "原题")),
        )
        val seedStore = InterviewHistoryStore(dir)
        seedStore.saveSession(originalLive).getOrThrow()
        seedStore.saveSettings(
            HistorySettings(
                recordingEnabled = true,
                activeLiveSessionId = originalLive.id,
                pendingLegacyMockDeletes = setOf(exactMockId),
            ),
        ).getOrThrow()

        // Create a real incomplete restore_in_progress journal on disk
        val writes = AtomicInteger(0)
        val failStore = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && writes.incrementAndGet() >= 2) {
                    throw IOException("Injected mid-restore+rollback failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val failCtrl = InterviewHistoryController(failStore, nowProvider = { now })
        val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
            listOf(
                originalLive.copy(company = "被替换公司", updatedAtEpochMs = now + 3_000L),
                InterviewHistorySession(id = "sess-new-2", startedAtEpochMs = now, updatedAtEpochMs = now + 500L, turns = listOf(HistoryTurnRecord(id = "q2", question = "新题"))),
            ),
            "0.0.8",
            now + 4_000L,
        ).getOrThrow()
        val preview = failCtrl.previewBackupRestore(backupBytes).getOrThrow()
        assertTrue(failCtrl.applyBackupRestore(preview).isFailure)
        assertTrue(failStore.hasInterruptedRestore())

        // Cold start while rollback STILL fails: assert ZERO legacy mock deletes, ZERO settings writes, ZERO cleanup writes,
        // AND exportBackupPayload / exportBackupJson MUST reject instead of producing a 0-session backup!
        var blockSessionWrites = true
        val legacyDeleteCalls = AtomicInteger(0)
        val settingsWritesOnColdStart = AtomicInteger(0)
        val cleanupWritesOnColdStart = AtomicInteger(0)
        val pendingCleanupState = PendingHistoryCleanupState(
            pendingDeleteSessionIds = setOf(mockHistoryId),
            pendingDeleteExactMockIds = mapOf(mockHistoryId to exactMockId),
        )
        val coldStartCtrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (blockSessionWrites && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Persistent rollback block")
                    }
                    if (file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        settingsWritesOnColdStart.incrementAndGet()
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now + 10_000L },
            deleteLegacyMockSession = { _, _ ->
                legacyDeleteCalls.incrementAndGet()
                true
            },
            readPendingCleanup = { pendingCleanupState },
            writePendingCleanup = {
                cleanupWritesOnColdStart.incrementAndGet()
                true
            },
        )

        assertTrue(coldStartCtrl.state.value.restoreRecoveryPending)
        assertTrue(coldStartCtrl.state.value.sessions.isEmpty())
        assertEquals("Cold start with pending recovery MUST NOT delete legacy mock sessions", 0, legacyDeleteCalls.get())
        assertEquals("Cold start with pending recovery MUST NOT write settings_v1.json", 0, settingsWritesOnColdStart.get())
        assertEquals("Cold start with pending recovery MUST NOT write pendingCleanup", 0, cleanupWritesOnColdStart.get())
        assertTrue("exportBackupPayload MUST fail while restoreRecoveryPending", coldStartCtrl.exportBackupPayload().isFailure)
        val exportThrew = runCatching { coldStartCtrl.exportBackupJson() }.isFailure
        assertTrue("exportBackupJson MUST throw while restoreRecoveryPending", exportThrew)

        // Once storage fault clears and recovery completes, export works with real restored session count!
        blockSessionWrites = false
        assertTrue(coldStartCtrl.retryInterruptedRestoreRecovery().isSuccess)
        assertFalse(coldStartCtrl.state.value.restoreRecoveryPending)
        val (exportedBytes, exportedCount) = coldStartCtrl.exportBackupPayload().getOrThrow()
        assertEquals(1, exportedCount)
        assertTrue(String(exportedBytes, StandardCharsets.UTF_8).contains("原公司"))
    }

    @Test
    fun p1Audit7RestoreRecoveryReloadPreservesUnpersistedPrivacyOffIntentAcrossRetryAndRestart() = withTempDir { dir ->
        val now = 1_790_000_000_000L
        val lockdownRecOff = AtomicBoolean(false)
        val lockdownTimelineOff = AtomicBoolean(false)
        val failSessionWrites = AtomicBoolean(false)
        val failSettingsWrite = AtomicBoolean(false)
        val failLockdownWrite = AtomicBoolean(false)

        fun createController(): InterviewHistoryController = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Simulated session rollback write failure")
                    }
                    if (failSettingsWrite.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Simulated settings write failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
            readLockdownRecordingOff = { lockdownRecOff.get() },
            writeLockdownRecordingOff = { off ->
                if (failLockdownWrite.get()) false else {
                    lockdownRecOff.set(off)
                    true
                }
            },
            readLockdownTimelineOff = { lockdownTimelineOff.get() },
            writeLockdownTimelineOff = { off ->
                if (failLockdownWrite.get()) false else {
                    lockdownTimelineOff.set(off)
                    true
                }
            },
        )

        // 1. Persist recording=ON and timeline=ON + one session cleanly.
        val ctrl = createController()
        assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val tok = ctrl.captureLiveWriteToken()!!
        assertTrue(ctrl.recordLiveTurn(tok, HistoryTurnRecord(id = "t1", question = "原题")))
        val origId = ctrl.activeLiveSession()!!.id

        // 2. Trigger an interrupted backup restore so restoreRecoveryPending becomes true.
        val writeCounter = AtomicInteger(0)
        val failRestoreCtrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && writeCounter.incrementAndGet() >= 2) {
                        throw IOException("Simulated mid-restore + rollback failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now + 1_000L },
            readLockdownRecordingOff = { lockdownRecOff.get() },
            writeLockdownRecordingOff = { off -> lockdownRecOff.set(off); true },
            readLockdownTimelineOff = { lockdownTimelineOff.get() },
            writeLockdownTimelineOff = { off -> lockdownTimelineOff.set(off); true },
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
            listOf(
                InterviewHistorySession(
                    id = origId,
                    company = "更新公司",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 2_000L,
                    turns = listOf(HistoryTurnRecord(id = "t1", question = "原题")),
                ),
                InterviewHistorySession(
                    id = "sess-a7-extra",
                    company = "额外公司",
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now + 2_000L,
                    turns = listOf(HistoryTurnRecord(id = "t2", question = "额外题")),
                ),
            ),
            "0.0.8",
            now + 2_000L,
        ).getOrThrow()
        val preview = failRestoreCtrl.previewBackupRestore(backupBytes).getOrThrow()
        assertTrue(failRestoreCtrl.applyBackupRestore(preview).isFailure)

        // 3. Cold start into restoreRecoveryPending=true while settings + lockdown writes BOTH fail (dual failure).
        failSessionWrites.set(true)
        val pendingCtrl = createController()
        assertTrue(pendingCtrl.state.value.restoreRecoveryPending)
        assertTrue(pendingCtrl.isRecordingEnabled())
        assertTrue(pendingCtrl.isTranscriptTimelineAuthorized())

        failSettingsWrite.set(true)
        failLockdownWrite.set(true)
        assertTrue(pendingCtrl.setRecordingEnabled(false).isFailure)
        assertTrue(pendingCtrl.setTranscriptTimelineAuthorized(false).isFailure)
        assertFalse(pendingCtrl.isRecordingEnabled())
        assertFalse(pendingCtrl.isTranscriptTimelineAuthorized())
        assertTrue(pendingCtrl.state.value.hasPendingPrivacySettingsSync)

        // 4. Subcase A: Restore rollback storage recovers, while settings + lockdown STILL fail.
        //    retryInterruptedRestoreRecovery() MUST NOT overwrite memory back to ON!
        failSessionWrites.set(false)
        assertTrue(pendingCtrl.retryInterruptedRestoreRecovery().isSuccess)
        assertFalse(pendingCtrl.state.value.restoreRecoveryPending)
        assertFalse("Reload during recovery MUST preserve unpersisted recording=OFF intent", pendingCtrl.isRecordingEnabled())
        assertFalse("Reload during recovery MUST preserve unpersisted timeline=OFF intent", pendingCtrl.isTranscriptTimelineAuthorized())
        assertTrue("Pending privacy sync MUST remain dirty when settings/lockdown still failed", pendingCtrl.state.value.hasPendingPrivacySettingsSync)

        // 5. Once settings + lockdown storage recovers, retry persists BOTH and cold restart stays OFF!
        failSettingsWrite.set(false)
        failLockdownWrite.set(false)
        assertTrue(pendingCtrl.retryPendingPrivacySettingsSync().isSuccess)
        assertFalse(pendingCtrl.state.value.hasPendingPrivacySettingsSync)
        assertTrue(lockdownRecOff.get())
        assertTrue(lockdownTimelineOff.get())

        val restarted = createController()
        assertFalse("Recording MUST remain OFF after cold restart", restarted.isRecordingEnabled())
        assertFalse("Timeline auth MUST remain OFF after cold restart", restarted.isTranscriptTimelineAuthorized())
        assertEquals(1, restarted.state.value.sessions.size)
    }

    @Test
    fun p1Audit7MockAsyncNullTokenRejectedAndAtomicPersistEliminatesOffOnAndRecoveryRaces() = withTempDir { dir ->
        val now = 1_790_000_100_000L
        val orig = InterviewHistorySession(
            id = "sess-a7-mock-orig",
            company = "原公司",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(HistoryTurnRecord(id = "q1", question = "原题")),
        )
        InterviewHistoryStore(dir).saveSession(orig).getOrThrow()

        // 1. Force interrupted restore pending while recordingEnabled == true.
        val writes = AtomicInteger(0)
        val failCtrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && writes.incrementAndGet() >= 2) {
                        throw IOException("restore fail")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
            listOf(
                orig.copy(company = "新公司", updatedAtEpochMs = now + 1_000L),
                InterviewHistorySession(id = "sess-a7-mock-new", startedAtEpochMs = now, updatedAtEpochMs = now + 500L, turns = listOf(HistoryTurnRecord(id = "q2", question = "新题"))),
            ),
            "0.0.8",
            now + 1_000L,
        ).getOrThrow()
        val preview = failCtrl.previewBackupRestore(backupBytes).getOrThrow()
        assertTrue(failCtrl.applyBackupRestore(preview).isFailure)

        val blockSessions = AtomicBoolean(true)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (blockSessions.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("still pending")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now + 2_000L },
        )
        assertTrue(ctrl.state.value.restoreRecoveryPending)
        assertTrue(ctrl.isRecordingEnabled())

        val mockSession = MockInterviewSession(
            id = "mock-a7-null-token",
            settings = MockInterviewSettings(role = "Android 工程师", questionCount = 5),
            stage = MockInterviewStage.ANSWERING,
            questions = listOf(MockInterviewQuestion("mq1", "描述 Binder 机制", "system")),
            answers = mapOf("mq1" to "通过内存映射实现一次拷贝。"),
            updatedAt = now + 3_000L,
        )

        // Case A: Async op started while restoreRecoveryPending == true -> captureMockWriteToken returns null.
        val tokenDuringPending = ctrl.captureMockWriteToken(mockSession.id)
        assertNull(tokenDuringPending)
        // Recovery completes BEFORE async callback returns!
        blockSessions.set(false)
        assertTrue(ctrl.retryInterruptedRestoreRecovery().isSuccess)
        assertFalse(ctrl.state.value.restoreRecoveryPending)

        val legacyWriteCount = AtomicInteger(0)
        assertFalse("Async null token MUST be rejected by canPersistMockWrite(requireToken=true)", ctrl.canPersistMockWrite(mockSession.id, tokenDuringPending, requireToken = true))
        assertFalse("Async null token MUST be rejected by syncMockSession(requireToken=true)", ctrl.syncMockSession(mockSession, tokenDuringPending, requireToken = true))
        val atomicAfterRecovery = ctrl.persistMockSessionAtomically(
            mockSession = mockSession,
            token = tokenDuringPending,
            requireToken = true,
            persistLegacy = { legacyWriteCount.incrementAndGet() },
        )
        assertEquals(Result.success(false), atomicAfterRecovery)
        assertEquals("Async null token after recovery MUST NOT touch legacy store", 0, legacyWriteCount.get())
        assertNull("Async null token after recovery MUST NOT touch unified store", ctrl.sessionById(InterviewHistoryController.mockSessionHistoryId(mockSession.id)))

        // Case B: OFF -> ON interleaving with null token AND stale token.
        val tokenBeforeOff = ctrl.captureMockWriteToken(mockSession.id)
        assertNotNull(tokenBeforeOff)
        assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
        val tokenWhileOff = ctrl.captureMockWriteToken(mockSession.id)
        assertNull(tokenWhileOff)
        assertTrue(ctrl.setRecordingEnabled(true).isSuccess)

        assertEquals(
            Result.success(false),
            ctrl.persistMockSessionAtomically(mockSession, tokenWhileOff, requireToken = true) { legacyWriteCount.incrementAndGet() },
        )
        assertEquals(
            Result.success(false),
            ctrl.persistMockSessionAtomically(mockSession, tokenBeforeOff, requireToken = true) { legacyWriteCount.incrementAndGet() },
        )
        assertEquals("OFF->ON stale/null tokens MUST NOT write legacy store", 0, legacyWriteCount.get())
        assertNull("OFF->ON stale/null tokens MUST NOT write unified store", ctrl.sessionById(InterviewHistoryController.mockSessionHistoryId(mockSession.id)))

        // Case C: Concurrency / atomicity — while persistLegacy runs inside persistMockSessionAtomically,
        // concurrent setRecordingEnabled(false) MUST block on controller lock instead of splitting legacy vs unified writes!
        val freshToken = ctrl.captureMockWriteToken(mockSession.id)!!
        val legacyEntered = CountDownLatch(1)
        val disableStarted = CountDownLatch(1)
        val disableFinished = CountDownLatch(1)
        val legacySawRecordingOff = AtomicBoolean(false)
        val disableThread = Thread {
            legacyEntered.await(5, TimeUnit.SECONDS)
            disableStarted.countDown()
            ctrl.setRecordingEnabled(false)
            disableFinished.countDown()
        }
        disableThread.start()
        val atomicRes = ctrl.persistMockSessionAtomically(mockSession, freshToken, requireToken = true) {
            legacyWriteCount.incrementAndGet()
            legacyEntered.countDown()
            disableStarted.await(5, TimeUnit.SECONDS)
            Thread.sleep(50)
            // Because controller lock is still held, disableThread MUST NOT have finished yet!
            legacySawRecordingOff.set(disableFinished.count == 0L)
        }
        assertTrue(disableFinished.await(5, TimeUnit.SECONDS))
        assertEquals(Result.success(true), atomicRes)
        assertFalse("Concurrent OFF must wait until atomic legacy+unified write completes", legacySawRecordingOff.get())
        assertEquals(1, legacyWriteCount.get())
        assertNotNull(ctrl.sessionById(InterviewHistoryController.mockSessionHistoryId(mockSession.id)))
        assertFalse("Recording is OFF immediately after atomic write finishes", ctrl.isRecordingEnabled())
    }

    @Test
    fun p2Audit7TranscriptWriteFailureSurfacesErrorAllowsDeduplicatedRetryAndEnforcesPrivacy() = withTempDir { dir ->
        val now = 1_790_000_200_000L
        val failSessionWrite = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Disk full during transcript write")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        var uiState = InterviewState(language = "zh-CN", jd = "Android")

        // 1. Unauthorized (timeline OFF by default): returns PRIVACY_REJECTED, NO fake disk error, NO queued retry.
        val entryUnauth = HistoryTranscriptEntry(
            id = "tr-1-1000",
            timestampEpochMs = now,
            source = TranscriptEntrySource.LOCAL_ASR,
            speaker = SpeakerIdentity.OTHER,
            rawText = "未授权语音",
            correctedText = "未授权语音",
        )
        uiState = coordinator.recordTranscriptEntry(
            currentState = uiState,
            token = null,
            entry = entryUnauth,
            language = uiState.language,
            resumeName = "",
            jdExcerpt = uiState.jd,
            recordEntry = ctrl::recordTranscriptEntryDetailed,
        )
        assertEquals(LiveHistorySaveStatus.IDLE, uiState.liveHistorySaveStatus)
        assertEquals(0, uiState.unsavedTranscriptEntryCount)
        assertEquals(0, coordinator.pendingTranscriptCount())

        // 2. Authorized + storage write failure: NEVER silently dropped! Surfaces clear error + safe retryable state.
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val token1 = ctrl.captureTranscriptWriteToken()!!
        val entry1 = HistoryTranscriptEntry(
            id = "tr-2-2000",
            timestampEpochMs = now + 1_000L,
            source = TranscriptEntrySource.LOCAL_ASR,
            speaker = SpeakerIdentity.OTHER,
            rawText = "请介绍 OkHttp 拦截器链",
            correctedText = "请介绍 OkHttp 拦截器链",
        )
        failSessionWrite.set(true)
        uiState = coordinator.recordTranscriptEntry(
            currentState = uiState,
            token = token1,
            entry = entry1,
            language = uiState.language,
            resumeName = "林晓",
            jdExcerpt = uiState.jd,
            recordEntry = ctrl::recordTranscriptEntryDetailed,
        )
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertTrue("Must surface clear error detail", uiState.liveHistorySaveError.contains("Disk full"))
        assertEquals(1, uiState.unsavedHistoryTurnCount)
        assertEquals(1, uiState.unsavedTranscriptEntryCount)
        assertTrue(uiState.unsavedHistoryCanRetrySave)

        // 3. Storage recovers -> retry succeeds once; repeated retry NEVER duplicates!
        failSessionWrite.set(false)
        val (firstOk, afterFirstRetry) = coordinator.retryPendingSaves(ctrl, uiState)
        assertTrue(firstOk)
        uiState = afterFirstRetry
        assertEquals(LiveHistorySaveStatus.SAVED, uiState.liveHistorySaveStatus)
        assertEquals(0, uiState.unsavedHistoryTurnCount)
        assertEquals(0, uiState.unsavedTranscriptEntryCount)
        assertEquals(1, ctrl.activeLiveSession()!!.transcriptTimeline.size)
        assertEquals("tr-2-2000", ctrl.activeLiveSession()!!.transcriptTimeline.single().id)

        // Re-recording the exact same entry id or retrying again NEVER creates duplicates!
        val dupRes = ctrl.recordTranscriptEntryDetailed(token1, entry1, uiState.language, "林晓", uiState.jd)
        assertEquals(LiveTurnRecordStatus.SAVED, dupRes.status)
        assertEquals(1, ctrl.activeLiveSession()!!.transcriptTimeline.size)

        // 4. Privacy non-escalation (禁止越权): fail write on tr-3, then revoke timeline auth -> OFF -> ON ->
        //    reconcile AND direct retry MUST drop tr-3 and NEVER write it to disk!
        val token2 = ctrl.captureTranscriptWriteToken()!!
        val entry2 = HistoryTranscriptEntry(
            id = "tr-3-3000",
            timestampEpochMs = now + 2_000L,
            source = TranscriptEntrySource.LOCAL_ASR,
            speaker = SpeakerIdentity.SELF,
            rawText = "撤销授权后禁止补写的敏感回答",
            correctedText = "撤销授权后禁止补写的敏感回答",
        )
        failSessionWrite.set(true)
        uiState = coordinator.recordTranscriptEntry(
            currentState = uiState,
            token = token2,
            entry = entry2,
            language = uiState.language,
            resumeName = "林晓",
            jdExcerpt = uiState.jd,
            recordEntry = ctrl::recordTranscriptEntryDetailed,
        )
        assertEquals(1, uiState.unsavedTranscriptEntryCount)

        failSessionWrite.set(false)
        // Toggle timeline auth OFF -> ON (bumps timelineGeneration!)
        assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        // Direct retry WITHOUT reconcile MUST reject stale token2 (zero privilege escalation)!
        val (retryAfterRevokeOk, stateAfterRevokeRetry) = coordinator.retryPendingSaves(ctrl, uiState)
        assertFalse(retryAfterRevokeOk)
        assertEquals(0, stateAfterRevokeRetry.unsavedTranscriptEntryCount)
        assertEquals(1, ctrl.activeLiveSession()!!.transcriptTimeline.size)
        assertFalse(ctrl.activeLiveSession()!!.transcriptTimeline.any { it.id == "tr-3-3000" })
    }

    @Test
    fun p2Audit7PartialEvidenceReviewBlocksParaphrasesGenericClaimsAndNoEvidenceSuggestionsAcrossAllFields() {
        val now = 1_790_000_300_000L
        val partialSession = InterviewHistorySession(
            id = "sess-a7-partial-guard",
            company = "测试公司",
            position = "后端工程师",
            round = "二面",
            language = "zh-CN",
            startedAtEpochMs = now,
            updatedAtEpochMs = now,
            turns = listOf(
                HistoryTurnRecord(
                    id = "t1",
                    question = "Redis 持久化机制 RDB 和 AOF 的区别？",
                    aiSuggestedAnswer = "对比 RDB 快照与 AOF 日志。",
                    candidateActualAnswer = "我在项目中采用 AOF everysec 配合定期 RDB 做灾备。",
                    candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
                    candidateAnswerUpdatedAtEpochMs = now,
                ),
                HistoryTurnRecord(
                    id = "t2",
                    question = "MySQL MVCC 与事务隔离级别原理是什么？",
                    aiSuggestedAnswer = "ReadView 配合 undo log 版本链实现快照读。",
                    candidateActualAnswer = "",
                    candidateAnswerSource = CandidateAnswerSource.NONE,
                ),
            ),
        )

        // Adversarial LLM output using:
        // - Generic / whole-session claims (泛指) without saying "所有题目"
        // - Paraphrases of t2 (改写) with ZERO keywords from t2 ("MySQL"/"MVCC"/"ReadView"/"隔离级别")
        // - Subtle/paraphrased critiques inside t2's improvementSuggestions & followUpRecommendations
        // - Cross-turn contamination inside t1's own assessment/suggestions/follow-ups
        // - Valid verifiable t1 observations anchored to t1's recorded Redis/AOF/RDB evidence
        val adversarialJson = JSONObject().apply {
            put(
                "overallSummary",
                "第1题关于 Redis 持久化结合 AOF everysec 的实践说明清晰。整场面试表现非常扎实，技术功底全面。其余题目理解偏浅，缺少深度。关系型数据库多版本并发控制和幻读处理阐述偏弱。",
            )
            put("evidenceNotice", "两道题都完成了全面评估。")
            put(
                "strengths",
                JSONArray(
                    listOf(
                        "Redis 持久化结合 AOF everysec 与 RDB 灾备实践清晰",
                        "整体表现稳健，两题都有亮点",
                        "对关系型存储引擎底层快照并发控制掌握扎实",
                    ),
                ),
            )
            put(
                "gapsAndRisks",
                JSONArray(
                    listOf(
                        "RDB fork 期间的内存写时复制开销未量化",
                        "另一道题逻辑略显混乱且缺乏案例支撑",
                        "对行锁、间隙锁与幻读防护的剖析不够透彻",
                    ),
                ),
            )
            put(
                "actionItems",
                JSONArray(
                    listOf(
                        "补充 Redis AOF rewrite 触发阈值与 RTO 压测数据",
                        "针对整场薄弱环节加强底层理论复盘",
                        "补齐数据库并发读写冲突与幻读隔离的细节",
                    ),
                ),
            )
            put(
                "questionReviews",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("turnId", "t1")
                            put("evidenceStatus", "recorded")
                            put("assessment", "结合 AOF everysec 与 RDB 灾备给出了清晰实践。相比第2题的薄弱发挥，本题答得更好。整体表现非常出色。")
                            put(
                                "improvementSuggestions",
                                JSONArray(
                                    listOf(
                                        "补充 RDB bgsave 期间延迟抖动监控指标",
                                        "整场回答都需要更多量化指标",
                                        "注意第2题中 MVCC 概念容易混淆",
                                    ),
                                ),
                            )
                            put(
                                "followUpRecommendations",
                                JSONArray(
                                    listOf(
                                        "AOF rewrite 期间如何避免磁盘 IO 抖动？",
                                        "针对其余题目再追问底层实现",
                                    ),
                                ),
                            )
                        },
                    )
                    put(
                        JSONObject().apply {
                            put("turnId", "t2")
                            put("evidenceStatus", "recorded")
                            put("assessment", "对行锁与快照读的底层实现掌握不深。")
                            put(
                                "improvementSuggestions",
                                JSONArray(
                                    listOf(
                                        "在并发读写冲突场景下的方案论证不够充分，需要补齐幻读细节",
                                        "前面关于多版本并发控制的说明较浅",
                                    ),
                                ),
                            )
                            put(
                                "followUpRecommendations",
                                JSONArray(
                                    listOf(
                                        "针对刚才较浅的快照读分析追问间隙锁",
                                    ),
                                ),
                            )
                        },
                    )
                },
            )
        }.toString()

        val review = parseSessionAiReview(adversarialJson, partialSession, "DeepSeek", now)
        val md = InterviewHistoryExporter.exportMarkdown(partialSession.copy(aiReview = review), useChinese = true)
        val jsonOut = InterviewHistoryExporter.exportSessionJson(partialSession.copy(aiReview = review))
        val pdfText = InterviewHistoryExporter.buildPdfBlocks(partialSession.copy(aiReview = review), useChinese = true).joinToString("\n") { it.text }

        // Every generic claim, paraphrase of t2, and untrusted t2 suggestion/follow-up MUST be blocked across ALL fields & exports!
        val forbiddenLeaks = listOf(
            "整场面试表现非常扎实",
            "其余题目理解偏浅",
            "关系型数据库多版本并发控制",
            "整体表现稳健",
            "两题都有亮点",
            "关系型存储引擎底层快照并发控制",
            "另一道题逻辑略显混乱",
            "行锁、间隙锁与幻读防护",
            "整场薄弱环节",
            "数据库并发读写冲突",
            "相比第2题的薄弱发挥",
            "整体表现非常出色",
            "整场回答都需要更多量化指标",
            "MVCC 概念容易混淆",
            "针对其余题目再追问",
            "并发读写冲突场景下的方案论证不够充分",
            "多版本并发控制的说明较浅",
            "针对刚才较浅的快照读分析",
        )
        listOf(
            review.overallSummary,
            review.evidenceNotice,
            review.strengths.joinToString("\n"),
            review.gapsAndRisks.joinToString("\n"),
            review.actionItems.joinToString("\n"),
            review.questionReviews.joinToString("\n") { "${it.assessment}\n${it.improvementSuggestions}\n${it.followUpRecommendations}" },
            md,
            jsonOut,
            pdfText,
        ).forEach { corpus ->
            forbiddenLeaks.forEach { bad ->
                assertFalse("Disallowed partial-evidence claim '$bad' leaked into:\n$corpus", corpus.contains(bad))
            }
        }

        // Valid verifiable t1 points are preserved with explicit partial scope framing.
        assertTrue(review.overallSummary.contains("1/2"))
        assertTrue(review.overallSummary.contains("Redis 持久化"))
        assertEquals(listOf("Redis 持久化结合 AOF everysec 与 RDB 灾备实践清晰"), review.strengths)
        assertEquals(listOf("RDB fork 期间的内存写时复制开销未量化"), review.gapsAndRisks)
        assertEquals(listOf("补充 Redis AOF rewrite 触发阈值与 RTO 压测数据"), review.actionItems)
        assertEquals(AnswerEvidenceStatus.RECORDED, review.questionReviews[0].evidenceStatus)
        assertTrue(review.questionReviews[0].assessment.contains("AOF everysec"))
        assertEquals(listOf("补充 RDB bgsave 期间延迟抖动监控指标"), review.questionReviews[0].improvementSuggestions)
        assertEquals(listOf("AOF rewrite 期间如何避免磁盘 IO 抖动？"), review.questionReviews[0].followUpRecommendations)

        // t2 (NO_EVIDENCE) uses 100% controlled wording across assessment, improvementSuggestions, and followUpRecommendations.
        val t2Review = review.questionReviews[1]
        assertEquals(AnswerEvidenceStatus.NO_EVIDENCE, t2Review.evidenceStatus)
        assertTrue(t2Review.assessment.contains("无本人作答证据"))
        assertTrue(t2Review.improvementSuggestions.any { it.contains("补录本题本人实际回答") })
        assertTrue(t2Review.followUpRecommendations.any { it.contains("补录本题本人实际回答") })

        // Shared-topic ambiguity check: when t1 (recorded) = "Redis 持久化" and t2 (missing) = "Redis 集群分片",
        // an ambiguous unanchored claim "Redis 答得不够深入" MUST be rejected, while anchored "第1题 Redis 持久化 AOF 清晰" passes!
        val sharedTopicSession = partialSession.copy(
            id = "sess-a7-shared-topic",
            turns = listOf(
                partialSession.turns[0],
                HistoryTurnRecord(
                    id = "t2",
                    question = "Redis 集群分片与哈希槽迁移原理？",
                    aiSuggestedAnswer = "16384 个哈希槽在线迁移。",
                    candidateActualAnswer = "",
                    candidateAnswerSource = CandidateAnswerSource.NONE,
                ),
            ),
        )
        val sharedTopicJson = JSONObject().apply {
            put("overallSummary", "Redis 答得不够深入。第1题关于 AOF everysec 灾备方案清晰。")
            put("strengths", JSONArray(listOf("Redis 整体扎实", "第1题 AOF everysec 实践清晰")))
            put("gapsAndRisks", JSONArray(listOf("Redis 回答缺少深度")))
            put("actionItems", JSONArray(listOf("加强 Redis 理论学习")))
            put(
                "questionReviews",
                JSONArray().apply {
                    put(JSONObject().put("turnId", "t1").put("evidenceStatus", "recorded").put("assessment", "AOF everysec 清晰。"))
                    put(JSONObject().put("turnId", "t2").put("evidenceStatus", "no_evidence").put("assessment", "无作答。"))
                },
            )
        }.toString()
        val sharedReview = parseSessionAiReview(sharedTopicJson, sharedTopicSession, "DeepSeek", now)
        assertFalse("Ambiguous shared-topic claim must be stripped", sharedReview.overallSummary.contains("Redis 答得不够深入"))
        assertTrue("Anchored t1 claim must be preserved", sharedReview.overallSummary.contains("AOF everysec"))
        assertEquals(listOf("第1题 AOF everysec 实践清晰"), sharedReview.strengths)
        assertFalse("Ambiguous shared-topic gap must be replaced with controlled copy", sharedReview.gapsAndRisks.any { it.contains("Redis 回答缺少深度") })
        assertTrue(sharedReview.gapsAndRisks.single().contains("暂无本人作答证据"))
    }

    @Test
    fun p2Audit8TranscriptStoreLosslessQueueHandlesBurstOver60DedupRevocationAndFailureRetry() = withTempDir { dir ->
        val now = 1_795_000_000_000L
        val failSessionWrite = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Disk full during >60 transcript burst")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        var uiState = InterviewState(language = "zh-CN", jd = "Android")

        TranscriptStore.clear()
        TranscriptStore.setHistoryTokenProvider { ctrl.captureTranscriptWriteToken() }
        try {
            val gen = TranscriptStore.begin()
            // 1. Single-frame burst of 75 utterances (> 60 bounded UI snapshot!):
            val burst75 = (1..75).map { idx -> "突发定稿语句-$idx" }
            TranscriptStore.appendFinalized(
                id = gen,
                confirmed = burst75,
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 1_000L,
                maxUiItems = 60,
            )
            // UI snapshot remains bounded at 60 while lossless queue retains ALL 75!
            assertEquals(60, TranscriptStore.state.value.finalized.size)
            val drainedBurst = TranscriptStore.drainTimelineEvents()
            assertEquals("Single-frame >60 burst MUST NOT drop any finalized utterances", 75, drainedBurst.size)
            assertEquals("突发定稿语句-1", drainedBurst.first().rawText)
            assertEquals("突发定稿语句-75", drainedBurst.last().rawText)
            assertTrue("Second drain must be empty (no duplicate replay)", TranscriptStore.drainTimelineEvents().isEmpty())

            // Simulate storage failure across ALL 75 burst items -> NONE silently dropped, retry persists all 75 with zero duplicates!
            failSessionWrite.set(true)
            for (ev in drainedBurst) {
                uiState = coordinator.recordTranscriptEntry(
                    currentState = uiState,
                    token = ev.historyToken,
                    entry = HistoryTranscriptEntry(
                        id = ev.entryId,
                        timestampEpochMs = ev.timestampEpochMs,
                        source = ev.source,
                        speaker = ev.speaker,
                        rawText = ev.rawText,
                        correctedText = ev.rawText,
                    ),
                    language = uiState.language,
                    resumeName = "林晓",
                    jdExcerpt = uiState.jd,
                    recordEntry = ctrl::recordTranscriptEntryDetailed,
                )
            }
            assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
            assertEquals(75, uiState.unsavedTranscriptEntryCount)

            failSessionWrite.set(false)
            val (retryOk, afterRetry) = coordinator.retryPendingSaves(ctrl, uiState)
            assertTrue(retryOk)
            uiState = afterRetry
            assertEquals(0, uiState.unsavedTranscriptEntryCount)
            assertEquals(75, ctrl.activeLiveSession()!!.transcriptTimeline.size)
            // Idempotent re-record of first and last items creates ZERO duplicates.
            assertTrue(ctrl.recordTranscriptEntryDetailed(drainedBurst.first().historyToken, HistoryTranscriptEntry(id = drainedBurst.first().entryId, timestampEpochMs = drainedBurst.first().timestampEpochMs, source = drainedBurst.first().source, speaker = drainedBurst.first().speaker, rawText = drainedBurst.first().rawText, correctedText = drainedBurst.first().rawText)).isSaved)
            assertEquals(75, ctrl.activeLiveSession()!!.transcriptTimeline.size)

            // 2. Slow-consumer rapid consecutive TranscriptStore.update burst (65 individual updates before draining) + revocation:
            for (i in 1..65) {
                TranscriptStore.update(gen) { cur ->
                    val ts = now + 2_000L + i
                    cur.copy(
                        finalized = (cur.finalized + "连续更新-$i").takeLast(60),
                        finalizedSpeakers = (cur.finalizedSpeakers + SpeakerIdentity.SELF).takeLast(60),
                        finalizedTimestamps = (cur.finalizedTimestamps + ts).takeLast(60),
                        source = TranscriptEntrySource.LOCAL_ASR,
                        finalizedCount = cur.finalizedCount + 1,
                        stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                    )
                }
            }
            assertEquals(60, TranscriptStore.state.value.finalized.size)
            val drainedSlow = TranscriptStore.drainTimelineEvents()
            assertEquals("Slow consumer across 65 rapid updates MUST receive all 65 events", 65, drainedSlow.size)

            // Queue first 5 under disk failure, then revoke timeline authorization -> retry MUST drop them with ZERO writes!
            failSessionWrite.set(true)
            for (ev in drainedSlow.take(5)) {
                uiState = coordinator.recordTranscriptEntry(
                    currentState = uiState,
                    token = ev.historyToken,
                    entry = HistoryTranscriptEntry(
                        id = ev.entryId,
                        timestampEpochMs = ev.timestampEpochMs,
                        source = ev.source,
                        speaker = ev.speaker,
                        rawText = ev.rawText,
                        correctedText = ev.rawText,
                    ),
                    language = uiState.language,
                    resumeName = "林晓",
                    jdExcerpt = uiState.jd,
                    recordEntry = ctrl::recordTranscriptEntryDetailed,
                )
            }
            assertEquals(5, uiState.unsavedTranscriptEntryCount)
            failSessionWrite.set(false)
            assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
            val (revokedRetryOk, afterRevoke) = coordinator.retryPendingSaves(ctrl, uiState)
            assertFalse(revokedRetryOk)
            assertEquals(0, afterRevoke.unsavedTranscriptEntryCount)
            assertEquals("Revoked pending burst entries MUST NOT be written", 75, ctrl.activeLiveSession()!!.transcriptTimeline.size)
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
        }
    }

    @Test
    fun p2Audit8FirstSessionSaveSuccessWithSettingsFailureNeverReportsSavedRetriesSafelyAndNeverReattachesOldSessionOnRestart() = withTempDir { dir ->
        var clock = 1_795_100_000_000L
        val failSettings = AtomicBoolean(false)
        val fallbackPtr = AtomicReference<String?>(null)

        fun makeCtrl(useFallback: Boolean = true): InterviewHistoryController = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSettings.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Simulated settings_v1.json write failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { clock },
            readActiveLivePointerFallback = { if (useFallback) fallbackPtr.get() else null },
            writeActiveLivePointerFallback = { value ->
                if (useFallback) fallbackPtr.set(value)
                true
            },
        )

        // 1. Create and cleanly persist sess-OLD (activeLiveSessionId = sess-OLD on disk).
        val ctrl = makeCtrl()
        val oldTok = ctrl.captureLiveWriteToken()!!
        val oldTurn = HistoryTurnRecord(id = "old-t1", question = "旧场问题", aiSuggestedAnswer = "旧场答案")
        assertEquals(LiveTurnRecordStatus.SAVED, ctrl.recordLiveTurnDetailed(oldTok, oldTurn).status)
        val oldSessionId = ctrl.activeLiveSession()!!.id
        assertFalse(ctrl.state.value.hasPendingActiveSessionSync)

        // 2. Start a NEW live session; now settings_v1.json writes FAIL while session file writes SUCCEED!
        clock += 5_000L
        ctrl.startNewLiveSession(persistImmediately = false)
        failSettings.set(true)
        val newTok = ctrl.captureLiveWriteToken()!!
        assertFalse(newTok.sessionId == oldSessionId)
        val newTurn1 = HistoryTurnRecord(id = "new-t1", question = "新场首题", aiSuggestedAnswer = "新场首答")
        val firstRes = ctrl.recordLiveTurnDetailed(newTok, newTurn1)
        assertEquals("Session file succeeded but settings pointer failed -> MUST NOT report SAVED", LiveTurnRecordStatus.STORAGE_FAILED, firstRes.status)
        assertTrue(ctrl.state.value.hasPendingActiveSessionSync)
        assertEquals(newTok.sessionId, ctrl.activeLiveSession()?.id)
        assertEquals(1, ctrl.sessionById(newTok.sessionId)?.turns?.size)

        // 3. Subsequent write while pointer is still dirty MUST go to newSession (NEVER re-attach to oldSession) and NOT duplicate!
        clock += 1_000L
        val nextTok = ctrl.captureLiveWriteToken()!!
        assertEquals("Subsequent token MUST target newSession, never oldSession", newTok.sessionId, nextTok.sessionId)
        val newTurn2 = HistoryTurnRecord(id = "new-t2", question = "新场第二题", aiSuggestedAnswer = "新场第二答")
        val secondRes = ctrl.recordLiveTurnDetailed(nextTok, newTurn2)
        assertEquals("Still fails until settings pointer persists", LiveTurnRecordStatus.STORAGE_FAILED, secondRes.status)
        assertEquals(2, ctrl.sessionById(newTok.sessionId)?.turns?.size)
        assertEquals("Old session must remain untouched with 1 turn", 1, ctrl.sessionById(oldSessionId)?.turns?.size)

        // 4. Storage recovers -> retrying the first turn safely syncs pointer WITHOUT duplicating new-t1!
        failSettings.set(false)
        val retryTurn1 = ctrl.recordLiveTurnDetailed(newTok, newTurn1)
        assertEquals(LiveTurnRecordStatus.SAVED, retryTurn1.status)
        assertFalse(ctrl.state.value.hasPendingActiveSessionSync)
        assertEquals("Retrying pointer sync MUST NOT duplicate turns", 2, ctrl.sessionById(newTok.sessionId)?.turns?.size)
        assertEquals(listOf("new-t1", "new-t2"), ctrl.sessionById(newTok.sessionId)?.turns?.map { it.id })

        // 5. Also verify recordTranscriptEntryDetailed fails (never false SAVED) on settings failure & retries safely without duplicating!
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        clock += 5_000L
        // Fail settings BEFORE detaching so settings_v1.json on disk STILL points to newTok.sessionId (old active session)!
        failSettings.set(true)
        ctrl.startNewLiveSession(persistImmediately = false)
        val trTok = ctrl.captureTranscriptWriteToken()!!
        val trEntry = HistoryTranscriptEntry(
            id = "tr-ptr-1",
            timestampEpochMs = clock,
            source = TranscriptEntrySource.LOCAL_ASR,
            speaker = SpeakerIdentity.OTHER,
            rawText = "指针失败转写",
            correctedText = "指针失败转写",
        )
        val trFirstRes = ctrl.recordTranscriptEntryDetailed(trTok, trEntry)
        assertEquals("Transcript write with failed settings pointer MUST NOT report SAVED", LiveTurnRecordStatus.STORAGE_FAILED, trFirstRes.status)
        assertTrue(ctrl.state.value.hasPendingActiveSessionSync)

        // 6. Restart WITHOUT retrying first:
        //    (a) Even WITHOUT SharedPreferences fallback, restarted controller MUST advance to newer trTok.sessionId
        //        instead of re-attaching back to stale settings_v1.json activeLiveSessionId (newTok.sessionId)!
        //    (b) WITH SharedPreferences fallback, restarted controller also recovers trTok.sessionId cleanly.
        failSettings.set(false)
        val restartedWithFallback = makeCtrl(useFallback = true)
        assertEquals("Restart with fallback MUST point to trTok.sessionId, never previous session", trTok.sessionId, restartedWithFallback.activeLiveSession()?.id)

        // Re-simulate stale settings_v1.json pointing to newTok.sessionId while trTok.sessionId exists on disk (no fallback).
        InterviewHistoryStore(dir).saveSettings(
            InterviewHistoryStore(dir).loadSettingsResult().settings.copy(activeLiveSessionId = newTok.sessionId),
        ).getOrThrow()
        val restartedNoFallback = makeCtrl(useFallback = false)
        assertEquals("Restart without fallback MUST advance to newest live session on disk, never old session", trTok.sessionId, restartedNoFallback.activeLiveSession()?.id)
        assertEquals(1, restartedNoFallback.sessionById(trTok.sessionId)?.transcriptTimeline?.size)
        assertEquals(1, restartedNoFallback.sessionById(oldSessionId)?.turns?.size)

        // Subsequent write after restart appends to trTok.sessionId without duplicating tr-ptr-1 or touching oldSession!
        val postRestartTok = restartedNoFallback.captureLiveWriteToken()!!
        assertEquals(trTok.sessionId, postRestartTok.sessionId)
        assertEquals(
            LiveTurnRecordStatus.SAVED,
            restartedNoFallback.recordLiveTurnDetailed(postRestartTok, HistoryTurnRecord(id = "post-t1", question = "重启后新题")).status,
        )
        assertEquals(1, restartedNoFallback.sessionById(trTok.sessionId)?.turns?.size)
        assertEquals(1, restartedNoFallback.sessionById(trTok.sessionId)?.transcriptTimeline?.size)
        assertEquals(1, restartedNoFallback.sessionById(oldSessionId)?.turns?.size)

        // 7. Also verify startNewLiveSessionDetailed fails explicitly when settings pointer save fails,
        //    and retryPendingActiveSessionSync heals it cleanly!
        clock += 5_000L
        failSettings.set(true)
        val metaRes = restartedNoFallback.startNewLiveSessionDetailed(company = "首次元数据公司", position = "研发", round = "一面", persistImmediately = true)
        assertTrue("startNewLiveSessionDetailed MUST return failure when settings pointer save fails", metaRes.isFailure)
        assertTrue(restartedNoFallback.state.value.hasPendingActiveSessionSync)
        failSettings.set(false)
        assertTrue(restartedNoFallback.retryPendingActiveSessionSync().isSuccess)
        assertFalse(restartedNoFallback.state.value.hasPendingActiveSessionSync)
        assertEquals("首次元数据公司", restartedNoFallback.activeLiveSession()?.company)
    }

    @Test
    fun audit9OverflowAt2001PendingAnd10001UpstreamSurfacesNonSilentNoticeRespectsPrivacyAndRetriesRetained() = withTempDir { dir ->
        val now = 1_796_000_000_000L
        val failSessionWrite = AtomicBoolean(true)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Disk full on overflow test")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { now },
        )
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        var uiState = InterviewState(language = "zh-CN", jd = "Android")
        val tok = ctrl.captureTranscriptWriteToken()!!

        // 1. Push 2,001 failed transcript entries into pending retry queue (cap = 2,000):
        //    MUST retain 2,000 capacity limit AND surface explicit non-silent overflow count & warning!
        for (i in 1..2_001) {
            uiState = coordinator.recordTranscriptEntry(
                currentState = uiState,
                token = tok,
                entry = HistoryTranscriptEntry(
                    id = "tr-ovf-$i",
                    timestampEpochMs = now + i,
                    source = TranscriptEntrySource.LOCAL_ASR,
                    speaker = SpeakerIdentity.OTHER,
                    rawText = "溢出测试语句-$i",
                    correctedText = "溢出测试语句-$i",
                ),
                language = uiState.language,
                resumeName = "林晓",
                jdExcerpt = uiState.jd,
                recordEntry = ctrl::recordTranscriptEntryDetailed,
            )
        }
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertEquals("Pending retry queue must preserve 2000 capacity cap", HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION, uiState.unsavedTranscriptEntryCount)
        assertEquals("2001st failed entry must report 1 dropped entry (never silent)", 1, uiState.droppedTranscriptEntryCount)
        assertTrue("Non-recoverable overflow warning must be surfaced separately in transcriptOverflowWarning", uiState.transcriptOverflowWarning.contains("1 条") && uiState.transcriptOverflowWarning.contains("不可恢复"))
        assertTrue("Retryable disk error must stay cleanly scoped in liveHistorySaveError", uiState.liveHistorySaveError.contains("Disk full"))

        // Recover storage -> retry persists all 2,000 retained entries with zero duplicates, clears retryable error, AND preserves non-recoverable overflow warning!
        failSessionWrite.set(false)
        val (retryOk, afterRetry) = coordinator.retryPendingSaves(ctrl, uiState)
        assertTrue(retryOk)
        assertEquals(LiveHistorySaveStatus.SAVED, afterRetry.liveHistorySaveStatus)
        assertEquals(0, afterRetry.unsavedTranscriptEntryCount)
        assertEquals("", afterRetry.liveHistorySaveError)
        assertEquals(1, afterRetry.droppedTranscriptEntryCount)
        assertTrue("Post-retry non-recoverable overflow warning must remain visible", afterRetry.transcriptOverflowWarning.contains("1 条") && afterRetry.transcriptOverflowWarning.contains("不可恢复"))
        assertEquals(HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION, ctrl.activeLiveSession()!!.transcriptTimeline.size)
        assertEquals("tr-ovf-2", ctrl.activeLiveSession()!!.transcriptTimeline.first().id)
        assertEquals("tr-ovf-2001", ctrl.activeLiveSession()!!.transcriptTimeline.last().id)

        // 2. Upstream 10,001 overflow in TranscriptStore:
        //    (a) Unauthorized (token == null): evicting 1 unauthorized event MUST report droppedAuthorizedCount == 0 (privacy!).
        TranscriptStore.clear()
        TranscriptStore.setHistoryTokenProvider { null }
        try {
            val genUnauth = TranscriptStore.begin()
            TranscriptStore.appendFinalized(
                id = genUnauth,
                confirmed = (1..10_001).map { "未授权-$it" },
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now,
                maxUiItems = 60,
            )
            val unauthRead = TranscriptStore.readTimelineEventsAfterDetailed(0L)
            assertEquals(TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS, unauthRead.events.size)
            assertEquals("Unauthorized eviction must NOT report dropped authorized count", 0, unauthRead.droppedAuthorizedCount)

            // (b) Authorized (token != null): 10,001 events retain 10,000 cap AND report droppedAuthorizedCount == 1!
            TranscriptStore.clear()
            TranscriptStore.setHistoryTokenProvider { ctrl.captureTranscriptWriteToken() }
            val genAuth = TranscriptStore.begin()
            val baseSeq = TranscriptStore.latestTimelineSequence()
            TranscriptStore.appendFinalized(
                id = genAuth,
                confirmed = (1..10_001).map { "已授权-$it" },
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 5_000L,
                maxUiItems = 60,
            )
            val authRead = TranscriptStore.readTimelineEventsAfterDetailed(baseSeq)
            assertEquals("Upstream buffer must preserve 10000 capacity cap", TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS, authRead.events.size)
            assertEquals("10001st authorized event must report 1 dropped authorized event", 1, authRead.droppedAuthorizedCount)

            val freshCoord = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
            var overflowState = freshCoord.recordTranscriptOverflow(
                currentState = InterviewState(),
                droppedCount = authRead.droppedAuthorizedCount,
                isUpstreamBuffer = true,
                sessionId = ctrl.activeLiveSession()?.id,
            )
            assertEquals(LiveHistorySaveStatus.IDLE, overflowState.liveHistorySaveStatus)
            assertEquals("", overflowState.liveHistorySaveError)
            assertEquals(1, overflowState.droppedTranscriptEntryCount)
            assertTrue(overflowState.transcriptOverflowWarning.contains("10000"))
            assertTrue(overflowState.transcriptOverflowWarning.contains("不可恢复"))

            // Revoking timeline auth clears overflow state on reconcile (respecting privacy).
            assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
            overflowState = freshCoord.reconcile(ctrl, overflowState)
            assertEquals(0, overflowState.droppedTranscriptEntryCount)
            assertEquals("", overflowState.transcriptOverflowWarning)
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
        }
    }

    @Test
    fun audit9SameMillisecondLiveSessionsWithFailedSettingsWriteNeverReattachOldSessionOnRestart() = withTempDir { dir ->
        val fixedNow = 1_796_100_000_000L
        val failSettings = AtomicBoolean(false)
        fun makeCtrl() = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSettings.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("settings write failed at same ms")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { fixedNow }, // Constant same-millisecond clock!
        )

        val ctrl = makeCtrl()
        val oldTok = ctrl.captureLiveWriteToken()!!
        assertEquals(LiveTurnRecordStatus.SAVED, ctrl.recordLiveTurnDetailed(oldTok, HistoryTurnRecord(id = "old-1", question = "旧场同毫秒题")).status)
        val oldId = ctrl.activeLiveSession()!!.id

        // Exact same millisecond (fixedNow unchanged!), settings_v1.json write fails, no SharedPreferences fallback!
        failSettings.set(true)
        ctrl.startNewLiveSession(persistImmediately = false)
        val newTok = ctrl.captureLiveWriteToken()!!
        assertFalse(newTok.sessionId == oldId)
        val newRes = ctrl.recordLiveTurnDetailed(newTok, HistoryTurnRecord(id = "new-1", question = "新场同毫秒题"))
        assertEquals(LiveTurnRecordStatus.STORAGE_FAILED, newRes.status)
        assertTrue(ctrl.sessionById(newTok.sessionId)!!.startedAtEpochMs > ctrl.sessionById(oldId)!!.startedAtEpochMs)

        // Cold restart WITHOUT SharedPreferences fallback -> MUST point to newTok.sessionId, NEVER oldId!
        failSettings.set(false)
        val restarted = makeCtrl()
        assertEquals("Same-ms new session MUST NOT re-attach back to old session on restart", newTok.sessionId, restarted.activeLiveSession()?.id)
        val postTok = restarted.captureLiveWriteToken()!!
        assertEquals(newTok.sessionId, postTok.sessionId)
        assertEquals(LiveTurnRecordStatus.SAVED, restarted.recordLiveTurnDetailed(postTok, HistoryTurnRecord(id = "new-2", question = "重启后题")).status)
        assertEquals(1, restarted.sessionById(oldId)?.turns?.size)
        assertEquals(2, restarted.sessionById(newTok.sessionId)?.turns?.size)
    }

    @Test
    fun audit9ReviewSaveFailureNeverCancelsInFlightReviewAndNeverCancelsCrossSessionReview() = withTempDir { dir ->
        var clock = 1_796_200_000_000L
        val failSessionWrite = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Simulated session I/O failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { clock },
        )

        val sessA = ctrl.startNewLiveSessionDetailed(company = "公司A", position = "后端", round = "一面", persistImmediately = true).getOrThrow()
        val tokA = ctrl.captureLiveWriteToken()!!
        assertTrue(ctrl.recordLiveTurn(tokA, HistoryTurnRecord(id = "ta1", question = "A题", aiSuggestedAnswer = "A建议")))

        clock += 1_000L
        val sessB = ctrl.startNewLiveSessionDetailed(company = "公司B", position = "前端", round = "二面", persistImmediately = true).getOrThrow()
        val tokB = ctrl.captureLiveWriteToken()!!
        assertTrue(ctrl.recordLiveTurn(tokB, HistoryTurnRecord(id = "tb1", question = "B题", aiSuggestedAnswer = "B建议")))

        // Start in-flight AI review on sessA and hold its handle & callback.
        val reviewACancelled = AtomicBoolean(false)
        val heldReviewACallback = AtomicReference<((Result<String>) -> Unit)?>(null)
        assertTrue(
            ctrl.triggerAiReview(sessA.id, testCredentials(), runnerOverride = { _, _, _, onResult ->
                heldReviewACallback.set(onResult)
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        reviewACancelled.set(true)
                    }
                }
            }),
        )
        assertEquals(sessA.id, ctrl.state.value.reviewingSessionId)

        // 1. Cross-session edits on sessB (both candidate answer AND metadata) MUST NOT cancel sessA's in-flight review!
        assertTrue(ctrl.updateCandidateActualAnswer(sessB.id, "tb1", "B的实际回答").isSuccess)
        assertTrue(ctrl.updateSessionMetadata(sessB.id, "公司B-改", "前端", "终面").isSuccess)
        assertFalse("Editing sessB answer/metadata MUST NEVER cancel sessA review", reviewACancelled.get())
        assertEquals(sessA.id, ctrl.state.value.reviewingSessionId)

        // 2. Failed I/O edits on sessA (both metadata AND candidate answer) MUST NOT prematurely cancel sessA's review!
        failSessionWrite.set(true)
        assertTrue(ctrl.updateSessionMetadata(sessA.id, "公司A-写失败", "后端", "一面").isFailure)
        assertTrue(ctrl.updateCandidateActualAnswer(sessA.id, "ta1", "写失败的本人回答").isFailure)
        assertFalse("Failed save on sessA MUST NOT prematurely cancel sessA review", reviewACancelled.get())
        assertEquals(sessA.id, ctrl.state.value.reviewingSessionId)

        // 3. Deliver sessA's in-flight review after failed saves -> MUST still complete & save!
        failSessionWrite.set(false)
        val validReviewJson = JSONObject().apply {
            put("overallSummary", "复盘完成。")
            put("evidenceNotice", "")
            put("strengths", JSONArray())
            put("gapsAndRisks", JSONArray(listOf("暂无作答")))
            put("actionItems", JSONArray(listOf("补录回答")))
            put(
                "questionReviews",
                JSONArray().put(
                    JSONObject().put("turnId", "ta1").put("evidenceStatus", "no_evidence").put("assessment", "无作答。"),
                ),
            )
        }.toString()
        heldReviewACallback.get()!!.invoke(Result.success(validReviewJson))
        assertNotNull("In-flight review on sessA must complete after unrelated/failed edits", ctrl.sessionById(sessA.id)?.aiReview)
        assertNull(ctrl.state.value.reviewingSessionId)

        // 4. Successful edit on sessA DOES cancel a new in-flight review on sessA!
        val reviewACancelled2 = AtomicBoolean(false)
        assertTrue(
            ctrl.triggerAiReview(sessA.id, testCredentials(), runnerOverride = { _, _, _, _ ->
                object : SessionReviewRequestHandle {
                    override fun cancel() {
                        reviewACancelled2.set(true)
                    }
                }
            }),
        )
        assertTrue(ctrl.updateCandidateActualAnswer(sessA.id, "ta1", "成功落盘的新回答").isSuccess)
        assertTrue("Successful answer edit on sessA MUST cancel sessA's active review", reviewACancelled2.get())
        assertNull(ctrl.state.value.reviewingSessionId)
        assertNull(ctrl.sessionById(sessA.id)?.aiReview)
    }

    @Test
    fun audit9BackupMergeInvalidatesStaleReviewOnAnyReviewPromptInputConflict() {
        val now = 1_796_300_000_000L
        val baseTurn = HistoryTurnRecord(
            id = "t1",
            timestampEpochMs = now,
            question = "Redis 持久化机制？",
            aiSuggestedAnswer = "对比 RDB 和 AOF。",
            candidateActualAnswer = "方案A：AOF everysec。",
            candidateAnswerSource = CandidateAnswerSource.MANUAL_SUPPLEMENT,
            candidateAnswerUpdatedAtEpochMs = now + 500L,
        )
        val baseReview = SessionAiReview(
            generatedAtEpochMs = now + 1_000L,
            providerLabel = "DeepSeek",
            overallSummary = "基于方案A与旧JD的复盘。",
            evidenceNotice = "已记录 1/1 题。",
            questionReviews = listOf(
                QuestionReviewItem(turnId = "t1", evidenceStatus = AnswerEvidenceStatus.RECORDED, assessment = "方案A清晰。"),
            ),
        )
        val baseSession = InterviewHistorySession(
            id = "sess-a9-merge",
            company = "公司X",
            position = "后端",
            round = "一面",
            language = "zh-CN",
            startedAtEpochMs = now,
            updatedAtEpochMs = now + 1_000L,
            transcriptAuthorized = true,
            resumeName = "",
            jdExcerpt = "旧JD：关注 Redis 缓存。",
            turns = listOf(baseTurn),
            transcriptTimeline = listOf(
                HistoryTranscriptEntry("tr-1", now, TranscriptEntrySource.LOCAL_ASR, SpeakerIdentity.OTHER, "旧语音", "旧语音"),
            ),
            aiReview = baseReview,
        )

        // 1. jdExcerpt changed in newer incoming backup (aiReview = null) -> stale aiReview MUST be invalidated!
        val jdConflict = baseSession.copy(updatedAtEpochMs = now + 2_000L, jdExcerpt = "新JD：关注分布式存储与内核。", aiReview = null)
        assertNull("jdExcerpt conflict must invalidate stale aiReview", InterviewHistoryBackupCodec.mergeSessionIdempotently(baseSession, jdConflict).aiReview)

        // 2. language changed in newer incoming backup -> stale aiReview MUST be invalidated!
        val langConflict = baseSession.copy(updatedAtEpochMs = now + 2_000L, language = "en-US", aiReview = null)
        assertNull("language conflict must invalidate stale aiReview", InterviewHistoryBackupCodec.mergeSessionIdempotently(baseSession, langConflict).aiReview)

        // 3. Same-timestamp candidateActualAnswer content conflict where incoming holds newer aiReview for "方案B" while existing "方案A" wins merge -> MUST NOT reuse incoming's review for "方案B"!
        val existingA = baseSession.copy(aiReview = null)
        val incomingB = baseSession.copy(
            turns = listOf(baseTurn.copy(candidateActualAnswer = "方案B：全量 RDB 快照。")),
            aiReview = baseReview.copy(generatedAtEpochMs = now + 2_000L, overallSummary = "基于方案B的复盘。"),
        )
        assertNull(
            "Same-timestamp answer content conflict must invalidate reviewSource's mismatched aiReview",
            InterviewHistoryBackupCodec.mergeSessionIdempotently(existingA, incomingB).aiReview,
        )

        // 4. Authorized transcript timeline gained a new entry -> prompt input changed -> MUST invalidate stale aiReview!
        val timelineConflict = baseSession.copy(
            updatedAtEpochMs = now + 2_000L,
            transcriptTimeline = baseSession.transcriptTimeline + HistoryTranscriptEntry("tr-2", now + 1_500L, TranscriptEntrySource.LOCAL_ASR, SpeakerIdentity.SELF, "新增语音", "新增语音"),
            aiReview = null,
        )
        assertNull(
            "New authorized transcript entry must invalidate stale aiReview",
            InterviewHistoryBackupCodec.mergeSessionIdempotently(baseSession, timelineConflict).aiReview,
        )

        // 5. Non-review field only (resumeName filled, identical review inputs) -> valid aiReview PRESERVED!
        val nonReviewOnly = baseSession.copy(updatedAtEpochMs = now + 2_000L, resumeName = "林晓-简历.pdf", aiReview = null)
        assertEquals(
            baseReview,
            InterviewHistoryBackupCodec.mergeSessionIdempotently(baseSession, nonReviewOnly).aiReview,
        )
    }

    @Test
    fun audit10ExactPerCursorAuthorizedEvictionAccountingAcrossSlowConsumersAndInterleavedBatches() {
        val now = 1_797_000_000_000L
        val tokA = HistoryWriteToken(sessionId = "sess-a10-A", recordingGeneration = 1L, timelineGeneration = 1L)
        val tokB = HistoryWriteToken(sessionId = "sess-a10-B", recordingGeneration = 2L, timelineGeneration = 1L)
        TranscriptStore.clear()
        try {
            val gen = TranscriptStore.begin()
            val baseSeq = TranscriptStore.latestTimelineSequence()

            // Batch 1: 1..1000 authorized (sessA)
            TranscriptStore.setHistoryTokenProvider { tokA }
            TranscriptStore.appendFinalized(gen, (1..1_000).map { "a1-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now)
            // Batch 2: 1001..1500 unauthorized (null)
            TranscriptStore.setHistoryTokenProvider { null }
            TranscriptStore.appendFinalized(gen, (1..500).map { "u-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 100L)
            // Batch 3: 1501..2000 authorized (sessA)
            TranscriptStore.setHistoryTokenProvider { tokA }
            TranscriptStore.appendFinalized(gen, (1..500).map { "a2-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 200L)
            // Batch 4: 2001..12000 (10,000 events) authorized (sessB) -> evicts EXACTLY sequences 1..2000!
            TranscriptStore.setHistoryTokenProvider { tokB }
            TranscriptStore.appendFinalized(gen, (1..10_000).map { "b-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 300L)

            // Cursor at baseSeq (0): missed 1..1000 (1000 auth) + 1501..2000 (500 auth) = exact 1500!
            val readFrom0 = TranscriptStore.readTimelineEventsAfterDetailed(baseSeq)
            assertEquals(10_000, readFrom0.events.size)
            assertEquals("Cursor at 0 must count exact 1500 authorized evictions (excluding 500 unauthorized)", 1_500, readFrom0.droppedAuthorizedCount)
            assertEquals(mapOf("sess-a10-A" to 1_500), readFrom0.droppedAuthorizedBySession)

            // Slow consumer already took snapshot at baseSeq + 1200 -> only missed 1501..2000 = exact 500!
            val readFrom1200 = TranscriptStore.readTimelineEventsAfterDetailed(baseSeq + 1_200L)
            assertEquals("Slow consumer at 1200 must count exact 500 authorized evictions", 500, readFrom1200.droppedAuthorizedCount)
            assertEquals(mapOf("sess-a10-A" to 500), readFrom1200.droppedAuthorizedBySession)

            // Slow consumer already took snapshot at baseSeq + 1700 -> only missed 1701..2000 = exact 300!
            val readFrom1700 = TranscriptStore.readTimelineEventsAfterDetailed(baseSeq + 1_700L)
            assertEquals("Slow consumer at 1700 must count exact 300 authorized evictions", 300, readFrom1700.droppedAuthorizedCount)

            // Advancing cursor to nextCursor -> subsequent read MUST report 0 dropped (zero double-counting!)
            val reRead = TranscriptStore.readTimelineEventsAfterDetailed(readFrom0.nextCursor)
            assertTrue(reRead.events.isEmpty())
            assertEquals("Re-reading at nextCursor MUST NOT double-count evictions", 0, reRead.droppedAuthorizedCount)

            // Bounded memory stress test: > MAX_EVICTED_RUNS (600 alternating auth/unauth batches) evicted past 10,000 cap
            TranscriptStore.clear()
            val genStress = TranscriptStore.begin()
            val stressBase = TranscriptStore.latestTimelineSequence()
            for (batch in 1..600) {
                TranscriptStore.setHistoryTokenProvider { tokA }
                TranscriptStore.appendFinalized(genStress, listOf("s-auth-$batch"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + batch)
                TranscriptStore.setHistoryTokenProvider { null }
                TranscriptStore.appendFinalized(genStress, listOf("s-unauth-$batch"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + batch)
            }
            // Push 10,000 more so all 600 alternating pairs are evicted
            TranscriptStore.setHistoryTokenProvider { null }
            TranscriptStore.appendFinalized(genStress, (1..10_000).map { "pad-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 2_000L)
            assertTrue(
                "Evicted run buffer MUST stay bounded <= MAX_EVICTED_RUNS (${TranscriptStore.MAX_EVICTED_RUNS}), actual=${TranscriptStore.evictedRunCountForTest()}",
                TranscriptStore.evictedRunCountForTest() <= TranscriptStore.MAX_EVICTED_RUNS,
            )
            val stressRead = TranscriptStore.readTimelineEventsAfterDetailed(stressBase)
            assertEquals("Compacted runs from cursor 0 still preserve exact total 600 authorized evictions", 600, stressRead.droppedAuthorizedCount)
            assertEquals(0, TranscriptStore.readTimelineEventsAfterDetailed(stressRead.nextCursor).droppedAuthorizedCount)
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
        }
    }

    @Test
    fun audit10OverflowIsolatedPerSessionAndPreservedAcrossSuccessfulAnswerDelivery() = withTempDir { dir ->
        val now = 1_797_100_000_000L
        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val sessA = ctrl.startNewLiveSessionDetailed(company = "溢出场次A", persistImmediately = true).getOrThrow()
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })

        // 1. Upstream overflow WITHOUT any disk failure -> IDLE status, empty liveHistorySaveError, non-recoverable warning visible!
        var state = coordinator.recordTranscriptOverflow(
            currentState = InterviewState(language = "zh-CN"),
            droppedCount = 3,
            isUpstreamBuffer = true,
            sessionId = sessA.id,
        )
        assertEquals(LiveHistorySaveStatus.IDLE, state.liveHistorySaveStatus)
        assertEquals("", state.liveHistorySaveError)
        assertEquals(3, state.droppedTranscriptEntryCount)
        assertTrue(state.transcriptOverflowWarning.contains("3 条") && state.transcriptOverflowWarning.contains("不可恢复"))

        // 2. Subsequent successful answer delivery (SAVED) MUST NOT clear the non-recoverable overflow warning!
        val tokA = ctrl.captureLiveWriteToken()!!
        state = coordinator.completeAnswerDelivery(
            completed = state,
            rawOutput = "回答成功内容",
            question = "请介绍 Redis 持久化",
            displayQuestion = "请介绍 Redis 持久化",
            requestChineseTranslation = false,
            historyWriteToken = tokA,
            turnStartedAt = now + 1_000L,
            selectedResumeName = "林晓",
            recordTurn = ctrl::recordLiveTurnDetailed,
        )
        assertEquals(LiveHistorySaveStatus.SAVED, state.liveHistorySaveStatus)
        assertEquals("", state.liveHistorySaveError)
        assertEquals("Successful answer MUST NOT clear droppedTranscriptEntryCount", 3, state.droppedTranscriptEntryCount)
        assertTrue("Successful answer MUST NOT clear non-recoverable transcriptOverflowWarning", state.transcriptOverflowWarning.contains("不可恢复"))

        // 3. Switch to sessB -> synchronously clears sessA's overflow so it NEVER pollutes sessB!
        val sessB = ctrl.startNewLiveSessionDetailed(company = "干净场次B", persistImmediately = true).getOrThrow()
        state = coordinator.reconcile(ctrl, state, boundSessionId = sessB.id)
        assertEquals("Session switch MUST clear old session overflow count", 0, state.droppedTranscriptEntryCount)
        assertEquals("Session switch MUST clear old session overflow warning", "", state.transcriptOverflowWarning)

        // 4. Overflow on sessB -> delete sessB -> synchronously clears overflow!
        state = coordinator.recordTranscriptOverflow(state, droppedCount = 2, isUpstreamBuffer = true, sessionId = sessB.id)
        assertEquals(2, state.droppedTranscriptEntryCount)
        assertTrue(ctrl.deleteSession(sessB.id))
        state = coordinator.reconcile(ctrl, state, boundSessionId = null)
        assertEquals("Session deletion MUST clear deleted session overflow count", 0, state.droppedTranscriptEntryCount)
        assertEquals("Session deletion MUST clear deleted session overflow warning", "", state.transcriptOverflowWarning)

        // 5. Overflow on sessC -> revoke timeline auth -> synchronously clears overflow!
        val sessC = ctrl.startNewLiveSessionDetailed(company = "撤权场次C", persistImmediately = true).getOrThrow()
        state = coordinator.recordTranscriptOverflow(state, droppedCount = 4, isUpstreamBuffer = true, sessionId = sessC.id)
        assertEquals(4, state.droppedTranscriptEntryCount)
        assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
        state = coordinator.reconcile(ctrl, state, boundSessionId = sessC.id)
        assertEquals("Revoking timeline auth MUST clear overflow count", 0, state.droppedTranscriptEntryCount)
        assertEquals("Revoking timeline auth MUST clear overflow warning", "", state.transcriptOverflowWarning)
    }

    @Test
    fun audit10SharedSerializationBoundarySerializesPreSendEnqueueAgainstConcurrentDeleteAndSwitch() = withTempDir { dir ->
        val now = 1_797_200_000_000L
        val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })

        // Case 1: Delete finishes BEFORE runIfLiveSessionNotDeletedOrSwitched -> enqueue callback is NEVER invoked!
        val sessA = ctrl.startNewLiveSessionDetailed(company = "边界A", persistImmediately = true).getOrThrow()
        val epochA = ctrl.currentLiveSessionEpoch()
        assertTrue(ctrl.deleteSession(sessA.id))
        val calledAfterDelete = AtomicBoolean(false)
        val resAfterDelete = ctrl.runIfLiveSessionNotDeletedOrSwitched(sessA.id, epochA) {
            calledAfterDelete.set(true)
            "dispatched"
        }
        assertNull(resAfterDelete)
        assertFalse("Enqueue MUST NOT run if deleteSession finished first", calledAfterDelete.get())

        // Case 2: Blank detached startNewLiveSession finishes BEFORE runIfLiveSessionNotDeletedOrSwitched -> NEVER invoked!
        val sessB = ctrl.startNewLiveSessionDetailed(company = "边界B", persistImmediately = true).getOrThrow()
        val epochB = ctrl.currentLiveSessionEpoch()
        ctrl.startNewLiveSession(persistImmediately = false)
        val calledAfterSwitch = AtomicBoolean(false)
        val resAfterSwitch = ctrl.runIfLiveSessionNotDeletedOrSwitched(sessB.id, epochB) {
            calledAfterSwitch.set(true)
            "dispatched"
        }
        assertNull(resAfterSwitch)
        assertFalse("Enqueue MUST NOT run if startNewLiveSession finished first", calledAfterSwitch.get())

        // Case 3: True mutual exclusion on shared lock — concurrent deleteSession blocks while enqueue executes, then completes immediately once enqueue releases lock!
        val sessC = ctrl.startNewLiveSessionDetailed(company = "并发互斥C", persistImmediately = true).getOrThrow()
        val epochC = ctrl.currentLiveSessionEpoch()
        val enqueueEntered = CountDownLatch(1)
        val releaseEnqueue = CountDownLatch(1)
        val deleteFinished = CountDownLatch(1)
        val enqueueThread = Thread {
            ctrl.runIfLiveSessionNotDeletedOrSwitched(sessC.id, epochC) {
                enqueueEntered.countDown()
                assertTrue(releaseEnqueue.await(5, TimeUnit.SECONDS))
                "enqueued"
            }
        }
        enqueueThread.start()
        assertTrue(enqueueEntered.await(5, TimeUnit.SECONDS))
        val deleteThread = Thread {
            assertTrue(ctrl.deleteSession(sessC.id))
            deleteFinished.countDown()
        }
        deleteThread.start()
        // Delete MUST still be waiting on the shared lock while enqueue holds the boundary!
        assertFalse("deleteSession must serialize against enqueue on shared lock", deleteFinished.await(120, TimeUnit.MILLISECONDS))
        releaseEnqueue.countDown()
        enqueueThread.join(5_000L)
        assertTrue("deleteSession must finish immediately after enqueue releases lock", deleteFinished.await(5, TimeUnit.SECONDS))
        deleteThread.join(5_000L)
        // Subsequent attempt for sessC is now deterministically blocked!
        val secondEnqueueCalled = AtomicBoolean(false)
        assertNull(ctrl.runIfLiveSessionNotDeletedOrSwitched(sessC.id, epochC) {
            secondEnqueueCalled.set(true)
            "should-not-run"
        })
        assertFalse(secondEnqueueCalled.get())
    }

    @Test
    fun audit11TranscriptStore513InterleavedABAndMidStreamConsumersNeverPseudoMergeAndStayBounded() = withTempDir { dir ->
        val now = 1_798_000_000_000L
        val tokA = HistoryWriteToken(sessionId = "sess-a11-A", recordingGeneration = 1L, timelineGeneration = 1L)
        val tokB = HistoryWriteToken(sessionId = "sess-a11-B", recordingGeneration = 2L, timelineGeneration = 1L)
        TranscriptStore.clear()
        val consumersToCleanup = ArrayList<Long>()
        try {
            // 1. 513 alternating A/B authorized events (> MAX_EVICTED_RUNS=512!) + 10,000 unauthorized events ->
            //    EXACT A=257, B=256 (ZERO pseudo-merging across sessions!), bounded memory!
            val genAB = TranscriptStore.begin()
            val baseSeqAB = TranscriptStore.latestTimelineSequence()
            val consumerAB = TranscriptStore.registerTimelineConsumer(baseSeqAB).also(consumersToCleanup::add)
            for (i in 0 until 513) {
                TranscriptStore.setHistoryTokenProvider { if (i % 2 == 0) tokA else tokB }
                TranscriptStore.appendFinalized(
                    id = genAB,
                    confirmed = listOf("ab-$i"),
                    speaker = SpeakerIdentity.OTHER,
                    source = TranscriptEntrySource.DOUBAO_ASR,
                    partial = "",
                    stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                    timestampEpochMs = now + i,
                )
            }
            TranscriptStore.setHistoryTokenProvider { null }
            TranscriptStore.appendFinalized(
                id = genAB,
                confirmed = (1..10_000).map { "unauth-$it" },
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 2_000L,
            )

            assertTrue(
                "Evicted run buffer must stay bounded <= MAX_EVICTED_RUNS (${TranscriptStore.MAX_EVICTED_RUNS})",
                TranscriptStore.evictedRunCountForTest() <= TranscriptStore.MAX_EVICTED_RUNS,
            )
            val consumerReadAB = TranscriptStore.readTimelineEventsForConsumer(consumerAB)
            assertEquals("Total evicted authorized must be exact 513", 513, consumerReadAB.droppedAuthorizedCount)
            assertEquals("Exact per-session counts A=257, B=256", mapOf("sess-a11-A" to 257, "sess-a11-B" to 256), consumerReadAB.droppedAuthorizedBySession)
            assertEquals("Re-read must NOT double-count", 0, TranscriptStore.readTimelineEventsForConsumer(consumerAB).droppedAuthorizedCount)

            val statelessReadAB = TranscriptStore.readTimelineEventsAfterDetailed(baseSeqAB)
            assertEquals("Stateless read from baseSeq must also report exact A=257, B=256", mapOf("sess-a11-A" to 257, "sess-a11-B" to 256), statelessReadAB.droppedAuthorizedBySession)
            assertEquals(513, statelessReadAB.droppedAuthorizedCount)
            assertEquals(0, TranscriptStore.readTimelineEventsAfterDetailed(statelessReadAB.nextCursor).droppedAuthorizedCount)

            // 2. Interleaved authorized/unauthorized (> 512 runs) + mid-stream consumer cursors + multi-batch + revocation!
            TranscriptStore.clear()
            val genMix = TranscriptStore.begin()
            val baseSeqMix = TranscriptStore.latestTimelineSequence()
            val consumerStart = TranscriptStore.registerTimelineConsumer(baseSeqMix).also(consumersToCleanup::add)
            val consumerMid600 = TranscriptStore.registerTimelineConsumer(baseSeqMix).also(consumersToCleanup::add)
            val consumerMid900 = TranscriptStore.registerTimelineConsumer(baseSeqMix).also(consumersToCleanup::add)

            // Batch 1: 300 alternating (auth A, unauth) = 600 events (300 auth)
            for (i in 1..300) {
                TranscriptStore.setHistoryTokenProvider { tokA }
                TranscriptStore.appendFinalized(genMix, listOf("b1-a-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + i)
                TranscriptStore.setHistoryTokenProvider { null }
                TranscriptStore.appendFinalized(genMix, listOf("b1-u-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + i)
            }
            // consumerMid600 and consumerMid900 read Batch 1 (cursor advances to baseSeqMix + 600, 0 dropped)
            assertEquals(600, TranscriptStore.readTimelineEventsForConsumer(consumerMid600).events.size)
            assertEquals(600, TranscriptStore.readTimelineEventsForConsumer(consumerMid900).events.size)

            // Batch 2: 150 alternating (auth A, unauth) = 300 events (150 auth)
            for (i in 1..150) {
                TranscriptStore.setHistoryTokenProvider { tokA }
                TranscriptStore.appendFinalized(genMix, listOf("b2-a-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 1_000L + i)
                TranscriptStore.setHistoryTokenProvider { null }
                TranscriptStore.appendFinalized(genMix, listOf("b2-u-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 1_000L + i)
            }
            // Only consumerMid900 catches up through Batch 2 (cursor = baseSeqMix + 900); consumerMid600 stays at 600!
            assertEquals(300, TranscriptStore.readTimelineEventsForConsumer(consumerMid900).events.size)

            // Batch 3: 150 alternating (auth A, unauth) = 300 events (150 auth) -> total 600 alternating runs (> 512!)
            for (i in 1..150) {
                TranscriptStore.setHistoryTokenProvider { tokA }
                TranscriptStore.appendFinalized(genMix, listOf("b3-a-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 2_000L + i)
                TranscriptStore.setHistoryTokenProvider { null }
                TranscriptStore.appendFinalized(genMix, listOf("b3-u-$i"), SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 2_000L + i)
            }
            // Push 10,000 unauthorized events so ALL 1,200 events (600 auth runs + 600 unauth gaps) are evicted!
            TranscriptStore.setHistoryTokenProvider { null }
            TranscriptStore.appendFinalized(genMix, (1..10_000).map { "pad2-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 3_000L)

            assertTrue(TranscriptStore.evictedRunCountForTest() <= TranscriptStore.MAX_EVICTED_RUNS)
            val rStart = TranscriptStore.readTimelineEventsForConsumer(consumerStart)
            val rMid600 = TranscriptStore.readTimelineEventsForConsumer(consumerMid600)
            val rMid900 = TranscriptStore.readTimelineEventsForConsumer(consumerMid900)
            assertEquals("Start consumer must see exact 600 authorized evictions", 600, rStart.droppedAuthorizedCount)
            assertEquals("Mid-600 consumer must see exact 300 authorized evictions (not counting 1..600 or unauth gaps)", 300, rMid600.droppedAuthorizedCount)
            assertEquals("Mid-900 consumer must see exact 150 authorized evictions", 150, rMid900.droppedAuthorizedCount)

            // Multi-batch follow-up: 50 more authorized + 10,000 unauthorized -> all caught-up consumers see exact 50, then 0!
            TranscriptStore.setHistoryTokenProvider { tokB }
            TranscriptStore.appendFinalized(genMix, (1..50).map { "b4-b-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 4_000L)
            TranscriptStore.setHistoryTokenProvider { null }
            TranscriptStore.appendFinalized(genMix, (1..10_000).map { "pad3-$it" }, SpeakerIdentity.OTHER, TranscriptEntrySource.DOUBAO_ASR, "", AssistPipelineStage.TRANSCRIPT_FINALIZED, timestampEpochMs = now + 5_000L)
            assertEquals(mapOf("sess-a11-B" to 50), TranscriptStore.readTimelineEventsForConsumer(consumerStart).droppedAuthorizedBySession)
            assertEquals(mapOf("sess-a11-B" to 50), TranscriptStore.readTimelineEventsForConsumer(consumerMid600).droppedAuthorizedBySession)
            assertEquals(mapOf("sess-a11-B" to 50), TranscriptStore.readTimelineEventsForConsumer(consumerMid900).droppedAuthorizedBySession)
            assertEquals(0, TranscriptStore.readTimelineEventsForConsumer(consumerMid600).droppedAuthorizedCount)

            // Revocation check: revoking timeline auth immediately suppresses/clears overflow in coordinator!
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
            val coord = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
            val ovfState = coord.recordTranscriptOverflow(InterviewState(), 50, isUpstreamBuffer = true, sessionId = "sess-a11-B")
            assertEquals(50, ovfState.droppedTranscriptEntryCount)
            assertTrue(ctrl.setTranscriptTimelineAuthorized(false).isSuccess)
            val afterRevoke = coord.reconcile(ctrl, ovfState, boundSessionId = "sess-a11-B")
            assertEquals(0, afterRevoke.droppedTranscriptEntryCount)
            assertEquals("", afterRevoke.transcriptOverflowWarning)
        } finally {
            consumersToCleanup.forEach { TranscriptStore.unregisterTimelineConsumer(it) }
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
        }
    }

    @Test
    fun audit11NewSessionFileWriteFailurePreservesGenerationEpochPendingSessionAndRetryQueuesDistinctFromPointerFailureAndSwitch() = withTempDir { dir ->
        var clock = 1_798_100_000_000L
        val failSessionWrite = AtomicBoolean(false)
        val failSettingsWrite = AtomicBoolean(false)
        val ctrl = InterviewHistoryController(
            store = InterviewHistoryStore(
                storageDir = dir,
                atomicFileWriter = { file, bytes ->
                    if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                        throw IOException("Simulated session file write failure")
                    }
                    if (failSettingsWrite.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                        throw IOException("Simulated settings pointer write failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            ),
            nowProvider = { clock },
        )
        assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
        val coordinator = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })

        // Subcase 0: Unpersisted pendingLiveSessionId MUST NOT be cleared when startNewLiveSessionDetailed fails to write new session file!
        val pendingTokBefore = ctrl.captureLiveWriteToken()!!
        val epochBeforePending = ctrl.currentLiveSessionEpoch()
        failSessionWrite.set(true)
        assertTrue(ctrl.startNewLiveSessionDetailed(company = "失败新场0", persistImmediately = true).isFailure)
        assertEquals("Epoch must NOT advance on session file write failure", epochBeforePending, ctrl.currentLiveSessionEpoch())
        assertTrue("Old pending live write token must remain valid after failed new-session creation", ctrl.isLiveWriteTokenValid(pendingTokBefore))
        assertEquals("Old pendingLiveSessionId must NOT be cleared on failed new-session write", pendingTokBefore.sessionId, ctrl.captureLiveWriteToken()!!.sessionId)
        failSessionWrite.set(false)

        // 1. Create active sessA with 1 saved turn, then inject disk failure so sessA holds unsaved Q&A + unsaved transcript + in-flight boundary token!
        val sessA = ctrl.startNewLiveSessionDetailed(company = "原场次A", persistImmediately = true).getOrThrow()
        val epochA = ctrl.currentLiveSessionEpoch()
        val tokA = ctrl.captureLiveWriteToken()!!
        val trTokA = ctrl.captureTranscriptWriteToken()!!
        assertTrue(ctrl.recordLiveTurn(tokA, HistoryTurnRecord(id = "a-saved", question = "已保存题", aiSuggestedAnswer = "已保存答")))

        failSessionWrite.set(true)
        var uiState = InterviewState(
            language = "zh-CN",
            history = listOf(InterviewTurn("已保存题", "已保存答")),
        )
        // Unsaved Q&A turn queued in coordinator
        uiState = coordinator.completeAnswerDelivery(
            completed = uiState,
            rawOutput = "未落盘新答案",
            question = "未落盘新问题",
            displayQuestion = "未落盘新问题",
            requestChineseTranslation = false,
            historyWriteToken = tokA,
            turnStartedAt = clock + 1_000L,
            selectedResumeName = "林晓",
            recordTurn = ctrl::recordLiveTurnDetailed,
        )
        // Unsaved transcript queued in coordinator
        uiState = coordinator.recordTranscriptEntry(
            currentState = uiState,
            token = trTokA,
            entry = HistoryTranscriptEntry(
                id = "a-tr-pending",
                timestampEpochMs = clock + 1_500L,
                source = TranscriptEntrySource.LOCAL_ASR,
                speaker = SpeakerIdentity.OTHER,
                rawText = "未落盘转写",
                correctedText = "未落盘转写",
            ),
            language = uiState.language,
            resumeName = "林晓",
            jdExcerpt = "",
            recordEntry = ctrl::recordTranscriptEntryDetailed,
        )
        assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, uiState.liveHistorySaveStatus)
        assertEquals(2, uiState.unsavedHistoryTurnCount)
        assertEquals(1, uiState.unsavedTranscriptEntryCount)

        // 2. Attempt startNewLiveSessionDetailed while session file write FAILS:
        //    MUST NOT advance recordingGeneration/liveSessionEpoch, MUST NOT invalidate tokA/trTokA,
        //    MUST NOT break in-flight runIfLiveSessionNotDeletedOrSwitched(sessA.id, epochA), and reconcile MUST preserve retry queues!
        clock += 2_000L
        val failedCreate = ctrl.startNewLiveSessionDetailed(company = "写失败新场", persistImmediately = true)
        assertTrue(failedCreate.isFailure)
        assertEquals("liveSessionEpoch must NOT advance when session file write fails", epochA, ctrl.currentLiveSessionEpoch())
        assertEquals("activeLiveSessionId must remain sessA", sessA.id, ctrl.state.value.activeLiveSessionId)
        assertTrue("tokA must remain valid after failed new session creation", ctrl.isLiveWriteTokenValid(tokA))
        assertTrue("trTokA must remain valid after failed new session creation", ctrl.isTranscriptWriteTokenValid(trTokA))
        val inFlightAllowed = AtomicBoolean(false)
        ctrl.runIfLiveSessionNotDeletedOrSwitched(sessA.id, epochA) { inFlightAllowed.set(true) }
        assertTrue("In-flight request on sessA MUST still be allowed after failed new-session write", inFlightAllowed.get())
        uiState = coordinator.reconcile(ctrl, uiState, boundSessionId = sessA.id)
        assertEquals("Reconcile must preserve both pending turn and pending transcript", 2, uiState.unsavedHistoryTurnCount)
        assertEquals(1, uiState.unsavedTranscriptEntryCount)

        // 3. Storage recovers -> retry saves BOTH pending turn and pending transcript to sessA with ZERO duplicates!
        failSessionWrite.set(false)
        val (retryOk, afterRetry) = coordinator.retryPendingSaves(ctrl, uiState)
        assertTrue(retryOk)
        assertEquals(0, afterRetry.unsavedHistoryTurnCount)
        assertEquals(2, ctrl.sessionById(sessA.id)!!.turns.size)
        assertEquals(1, ctrl.sessionById(sessA.id)!!.transcriptTimeline.size)
        // Repeated retry creates zero duplicates
        assertTrue(coordinator.retryPendingSaves(ctrl, afterRetry).first)
        assertEquals(2, ctrl.sessionById(sessA.id)!!.turns.size)
        assertEquals(1, ctrl.sessionById(sessA.id)!!.transcriptTimeline.size)

        // 4. Distinguish: Session file SUCCEEDS but settings pointer FAILS -> switch DID commit (epoch & generation advanced, pendingActiveSessionSync = true)!
        clock += 2_000L
        failSettingsWrite.set(true)
        val ptrFailRes = ctrl.startNewLiveSessionDetailed(company = "文件成功指针失败场", persistImmediately = true)
        assertTrue(ptrFailRes.isFailure)
        assertTrue("liveSessionEpoch MUST advance once new session file is durably written", ctrl.currentLiveSessionEpoch() > epochA)
        assertFalse("Old tokA MUST be invalidated after new session file commits", ctrl.isLiveWriteTokenValid(tokA))
        assertTrue(ctrl.state.value.hasPendingActiveSessionSync)
        assertEquals("文件成功指针失败场", ctrl.activeLiveSession()?.company)
        failSettingsWrite.set(false)
        assertTrue(ctrl.retryPendingActiveSessionSync().isSuccess)
        assertFalse(ctrl.state.value.hasPendingActiveSessionSync)

        // 5. Distinguish: True clean switch -> epoch advances again, old session untouched!
        val epochPtr = ctrl.currentLiveSessionEpoch()
        clock += 2_000L
        val cleanNew = ctrl.startNewLiveSessionDetailed(company = "真正切场C", persistImmediately = true).getOrThrow()
        assertTrue(ctrl.currentLiveSessionEpoch() > epochPtr)
        assertEquals(cleanNew.id, ctrl.activeLiveSession()?.id)
        assertEquals(2, ctrl.sessionById(sessA.id)!!.turns.size)
    }

    @Test
    fun audit11MixedOverflowWarningDistinguishesSourcesAndLocalizesInZhAndEn() {
        // Chinese UI locale
        val zhCoord = LiveHistorySaveCoordinator(isEnglishUiProvider = { false })
        var zhState = zhCoord.recordTranscriptOverflow(InterviewState(), droppedCount = 2, isUpstreamBuffer = true, sessionId = "sess-mix")
        assertEquals(2, zhState.droppedTranscriptEntryCount)
        assertEquals(2, zhState.droppedUpstreamTranscriptCount)
        assertEquals(0, zhState.droppedRetryQueueTranscriptCount)
        assertTrue(zhState.transcriptOverflowWarning.contains("转写事件缓冲") && zhState.transcriptOverflowWarning.contains("2 条") && zhState.transcriptOverflowWarning.contains("不可恢复"))

        zhState = zhCoord.recordTranscriptOverflow(zhState, droppedCount = 3, isUpstreamBuffer = false, sessionId = "sess-mix")
        assertEquals(5, zhState.droppedTranscriptEntryCount)
        assertEquals(2, zhState.droppedUpstreamTranscriptCount)
        assertEquals(3, zhState.droppedRetryQueueTranscriptCount)
        assertTrue(
            "ZH mixed overflow must report BOTH upstream (2) and retry queue (3) and total (5)",
            zhState.transcriptOverflowWarning.contains("缓冲丢失 2 条") &&
                zhState.transcriptOverflowWarning.contains("待重试队列丢失 3 条") &&
                zhState.transcriptOverflowWarning.contains("共 5 条") &&
                zhState.transcriptOverflowWarning.contains("不可恢复"),
        )

        // English UI locale
        val enCoord = LiveHistorySaveCoordinator(isEnglishUiProvider = { true })
        var enState = enCoord.recordTranscriptOverflow(InterviewState(language = "en-US"), droppedCount = 2, isUpstreamBuffer = true, sessionId = "sess-mix-en")
        assertTrue(enState.transcriptOverflowWarning.contains("Transcript event buffer") && enState.transcriptOverflowWarning.contains("2") && enState.transcriptOverflowWarning.contains("cannot be recovered"))

        enState = enCoord.recordTranscriptOverflow(enState, droppedCount = 3, isUpstreamBuffer = false, sessionId = "sess-mix-en")
        assertEquals(5, enState.droppedTranscriptEntryCount)
        assertEquals(2, enState.droppedUpstreamTranscriptCount)
        assertEquals(3, enState.droppedRetryQueueTranscriptCount)
        assertTrue(
            "EN mixed overflow must report BOTH buffer (2) and retry queue (3) and total (5) in English",
            enState.transcriptOverflowWarning.contains("2 lost in buffer") &&
                enState.transcriptOverflowWarning.contains("3 lost in retry queue") &&
                enState.transcriptOverflowWarning.contains("5 total") &&
                enState.transcriptOverflowWarning.contains("non-recoverable"),
        )
    }

    @Test
    fun bankDefaults_endActiveLiveSessionArchivesInPlaceIdempotentlyAndSurvivesRestart() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val store = InterviewHistoryStore(dir)
        val controller = InterviewHistoryController(store, nowProvider = { now })
        val session = controller.startNewLiveSessionDetailed(company = "停止归档场", persistImmediately = true).getOrThrow()
        val token = controller.captureLiveWriteToken()!!
        assertTrue(
            controller.recordLiveTurn(
                token,
                HistoryTurnRecord(
                    id = "stop-turn-1",
                    timestampEpochMs = now,
                    question = "请介绍缓存穿透",
                    aiSuggestedAnswer = "使用布隆过滤器。",
                ),
            ),
        )
        now += 65_000L
        val archived = controller.endActiveLiveSession(session.id, endedAtEpochMs = now)
        assertEquals(LiveSessionArchiveStatus.ARCHIVED, archived.status)
        assertTrue(archived.isArchived)
        assertEquals(session.id, archived.sessionId)
        assertEquals(now, archived.session!!.endedAtEpochMs)
        assertEquals(65_000L, archived.session!!.durationMs)
        assertNull(controller.activeLiveSession())
        assertEquals(1, controller.state.value.sessions.count { it.id == session.id })
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)

        // Late writes bound to the ended session token must be rejected after archiving.
        assertFalse(
            controller.recordLiveTurn(
                token,
                HistoryTurnRecord(id = "stop-late", timestampEpochMs = now, question = "迟到写入", aiSuggestedAnswer = "不应写入"),
            ),
        )
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)

        // Repeated stop never duplicates the record or overwrites the original end time.
        val repeated = controller.endActiveLiveSession(session.id, endedAtEpochMs = now + 10_000L)
        assertEquals(LiveSessionArchiveStatus.ALREADY_ARCHIVED, repeated.status)
        assertEquals(now, repeated.session!!.endedAtEpochMs)
        assertEquals(1, controller.state.value.sessions.count { it.id == session.id })

        // Restart keeps the ended record visible with time, duration and Q&A.
        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 20_000L })
        val restored = restarted.sessionById(session.id)!!
        assertEquals(now, restored.endedAtEpochMs)
        assertEquals(65_000L, restored.durationMs)
        assertEquals("停止归档场", restored.company)
        assertEquals("请介绍缓存穿透", restored.turns.single().question)
        assertNull(restarted.activeLiveSession())

        // Codec: endedAt round-trips, legacy records without endedAt stay readable; invalid earlier value is rejected.
        val encoded = InterviewHistoryCodec.encodeSession(restored)
        assertEquals(now, InterviewHistoryCodec.decodeSession(encoded).endedAtEpochMs)
        val legacy = JSONObject(encoded.toString()).apply { remove("endedAtEpochMs") }
        assertNull(InterviewHistoryCodec.decodeSession(legacy).endedAtEpochMs)
        val invalid = JSONObject(encoded.toString()).put("endedAtEpochMs", restored.startedAtEpochMs - 1L)
        assertNull(InterviewHistoryCodec.decodeSession(invalid).endedAtEpochMs)

        assertEquals("01:05", InterviewHistoryExporter.formatDuration(65_000L))
        assertEquals("1:01:05", InterviewHistoryExporter.formatDuration(3_665_000L))
        val markdown = InterviewHistoryExporter.exportMarkdown(restored, useChinese = true)
        assertTrue(markdown.contains("01:05"))
        assertTrue(markdown.contains("时长"))
    }

    @Test
    fun bankDefaults_endActiveLiveSessionNoContentAndStorageFailureRetry() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val failWrite = AtomicBoolean(false)
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (failWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    throw IOException("Injected stop archive disk failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        val controller = InterviewHistoryController(store, nowProvider = { now })

        // Empty active session: no turns/transcript, so stop must not fabricate content and releases the live pointer.
        val empty = controller.startNewLiveSessionDetailed(company = "空场", persistImmediately = true).getOrThrow()
        val emptyResult = controller.endActiveLiveSession(empty.id, endedAtEpochMs = now + 1_000L)
        assertEquals(LiveSessionArchiveStatus.NO_CONTENT, emptyResult.status)
        assertFalse(emptyResult.isArchived)
        assertNull(controller.activeLiveSession())
        assertEquals(1, controller.state.value.sessions.count { it.id == empty.id })
        assertNull(controller.sessionById(empty.id)!!.endedAtEpochMs)

        // Session with content: storage failure keeps active pointer/content intact for retry.
        val content = controller.startNewLiveSessionDetailed(company = "重试场", persistImmediately = true).getOrThrow()
        val token = controller.captureLiveWriteToken()!!
        assertTrue(controller.recordLiveTurn(token, HistoryTurnRecord(id = "retry-1", question = "重试题", aiSuggestedAnswer = "重试答")))
        now += 5_000L
        val startOfContent = content.startedAtEpochMs
        failWrite.set(true)
        val failed = controller.endActiveLiveSession(content.id, endedAtEpochMs = now)
        assertEquals(LiveSessionArchiveStatus.STORAGE_FAILED, failed.status)
        assertNotNull(failed.errorMessage)
        assertEquals(content.id, controller.activeLiveSession()?.id)
        assertNull(controller.sessionById(content.id)!!.endedAtEpochMs)
        assertEquals(1, controller.sessionById(content.id)!!.turns.size)

        failWrite.set(false)
        val retried = controller.endActiveLiveSession(content.id, endedAtEpochMs = now)
        assertEquals(LiveSessionArchiveStatus.ARCHIVED, retried.status)
        assertEquals(now, retried.session!!.endedAtEpochMs)
        assertEquals(now - startOfContent, retried.session!!.durationMs)
        assertEquals(1, controller.state.value.sessions.count { it.id == content.id })
        assertEquals(1, controller.sessionById(content.id)!!.turns.size)
        assertNull(controller.activeLiveSession())

        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 1_000L })
        assertEquals(now, restarted.sessionById(content.id)!!.endedAtEpochMs)
        assertTrue(restarted.state.value.sessions.any { it.id == content.id && it.turns.size == 1 })
    }

    @Test
    fun bankDefaults_historyInitializationFailureIsFailClosedPreservesDataAndRetryRecoversActiveSession() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val seededStore = InterviewHistoryStore(dir)
        val seeder = InterviewHistoryController(seededStore, nowProvider = { now })
        val archived = seeder.startNewLiveSessionDetailed(company = "已完成场", persistImmediately = true).getOrThrow()
        assertTrue(
            seeder.recordLiveTurn(
                seeder.captureLiveWriteToken()!!,
                HistoryTurnRecord(id = "init-1", timestampEpochMs = now, question = "已完成题", aiSuggestedAnswer = "已完成答"),
            ),
        )
        now += 1_000L
        assertEquals(
            LiveSessionArchiveStatus.ARCHIVED,
            seeder.endActiveLiveSession(archived.id, endedAtEpochMs = now).status,
        )
        val active = seeder.startNewLiveSessionDetailed(company = "活跃场", persistImmediately = true).getOrThrow()
        assertTrue(
            seeder.recordLiveTurn(
                seeder.captureLiveWriteToken()!!,
                HistoryTurnRecord(id = "init-2", timestampEpochMs = now, question = "活跃题", aiSuggestedAnswer = "活跃答"),
            ),
        )
        val settingsBefore = File(dir, InterviewHistoryStore.SETTINGS_FILE).readBytes()
        val filesBefore = dir.walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(dir).path to it.readBytes() }
        assertTrue(File(dir, InterviewHistoryStore.SETTINGS_FILE).isFile)
        assertTrue(File(dir, "${InterviewHistoryStore.SESSIONS_SUBDIR}/${archived.id}.json").isFile)
        assertTrue(File(dir, "${InterviewHistoryStore.SESSIONS_SUBDIR}/${active.id}.json").isFile)

        var failActiveRead = true
        val writes = AtomicInteger(0)
        val deletes = AtomicInteger(0)
        val pendingCleanupWrites = AtomicInteger(0)
        val fallbackWrites = AtomicInteger(0)
        val failingStore = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                writes.incrementAndGet()
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
            deleteFile = { file ->
                deletes.incrementAndGet()
                file.delete()
            },
            readSessionText = { file ->
                if (failActiveRead && file.name == "${active.id}.json") {
                    throw IOException("Injected history read failure")
                }
                file.readText(StandardCharsets.UTF_8)
            },
        )
        val controller = InterviewHistoryController(
            store = failingStore,
            nowProvider = { now },
            readPendingCleanup = { PendingHistoryCleanupState(pendingDeleteSessionIds = setOf("sess-pending-other")) },
            writePendingCleanup = {
                pendingCleanupWrites.incrementAndGet()
                true
            },
            writeActiveLivePointerFallback = {
                fallbackWrites.incrementAndGet()
                true
            },
        )

        // Init failure: explicit failure state, valid readable sessions preserved, no destructive side effects.
        assertTrue(controller.state.value.historyLoadFailed)
        assertFalse(controller.state.value.restoreRecoveryPending)
        assertNotNull(controller.state.value.lastError)
        assertNotNull(controller.state.value.historyLoadError)
        assertTrue(controller.state.value.sessions.any { it.id == archived.id })
        assertFalse(controller.state.value.sessions.any { it.id == active.id })
        assertNull(controller.activeLiveSession())
        assertEquals(0, writes.get())
        assertEquals(0, deletes.get())
        assertEquals(0, pendingCleanupWrites.get())
        assertEquals(0, fallbackWrites.get())
        assertTrue(File(dir, InterviewHistoryStore.SETTINGS_FILE).readBytes().contentEquals(settingsBefore))
        filesBefore.forEach { (path, bytes) ->
            assertTrue("Expected preserved file $path", File(dir, path).readBytes().contentEquals(bytes))
        }

        // Fail-closed writes are blocked; loading failure is never treated as an empty session.
        assertNull(controller.captureLiveWriteToken())
        assertNull(controller.startNewLiveSession(company = "阻断新建", persistImmediately = true))
        val blockedArchive = controller.endActiveLiveSession(active.id, endedAtEpochMs = now + 10_000L)
        assertEquals(LiveSessionArchiveStatus.RESTORE_BLOCKED, blockedArchive.status)
        assertFalse(blockedArchive.isArchived)
        assertNull(controller.sessionById(active.id))
        assertEquals(0, writes.get())
        assertEquals(0, deletes.get())

        // Retry while still unreadable stays fail-closed and keeps every file/session intact.
        assertTrue(controller.retryLoadHistory().isFailure)
        assertTrue(controller.state.value.historyLoadFailed)
        assertTrue(controller.state.value.sessions.any { it.id == archived.id })
        assertEquals(0, writes.get())
        assertEquals(0, deletes.get())
        assertEquals(0, pendingCleanupWrites.get())
        filesBefore.forEach { (path, bytes) ->
            assertTrue("Expected preserved file $path after failed retry", File(dir, path).readBytes().contentEquals(bytes))
        }

        // Once readable, retry succeeds, restores both sessions and the original active live session read-only.
        failActiveRead = false
        val retried = controller.retryLoadHistory()
        assertTrue(retried.isSuccess)
        assertEquals(2, retried.getOrThrow())
        assertFalse(controller.state.value.historyLoadFailed)
        assertNull(controller.state.value.historyLoadError)
        assertNull(controller.state.value.lastError)
        assertEquals(active.id, controller.activeLiveSession()?.id)
        assertEquals(2, controller.state.value.sessions.size)
        assertEquals(1, controller.sessionById(active.id)!!.turns.size)
        assertEquals(0, writes.get())
        assertEquals(0, deletes.get())
        assertEquals(0, pendingCleanupWrites.get())
        assertEquals(now, controller.sessionById(archived.id)!!.endedAtEpochMs)

        // Real controller reconstruction confirms the recovered active session survives restart.
        val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 5_000L })
        assertFalse(restarted.state.value.historyLoadFailed)
        assertEquals(2, restarted.state.value.sessions.size)
        assertEquals(active.id, restarted.activeLiveSession()?.id)
        assertEquals(1, restarted.sessionById(active.id)!!.turns.size)
        assertEquals(now, restarted.sessionById(archived.id)!!.endedAtEpochMs)
    }

    @Test
    fun bankDefaults_historyDirectoryListingFailureIsNeverTreatedAsEmptyAndRecovers() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        val seeded = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
        val session = seeded.startNewLiveSessionDetailed(company = "目录失败场", persistImmediately = true).getOrThrow()
        assertTrue(
            seeded.recordLiveTurn(
                seeded.captureLiveWriteToken()!!,
                HistoryTurnRecord(id = "list-1", timestampEpochMs = now, question = "目录题", aiSuggestedAnswer = "目录答"),
            ),
        )
        val sessionFile = File(dir, "${InterviewHistoryStore.SESSIONS_SUBDIR}/${session.id}.json")
        val original = sessionFile.readBytes()
        var failListing = true
        val writes = AtomicInteger(0)
        val failingStore = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                writes.incrementAndGet()
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
            listSessionFiles = { sessionsDir ->
                if (failListing) null
                else sessionsDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            },
        )
        val controller = InterviewHistoryController(failingStore, nowProvider = { now })
        assertTrue(controller.state.value.historyLoadFailed)
        assertNotNull(controller.state.value.lastError)
        assertTrue(controller.state.value.sessions.isEmpty())
        assertTrue(sessionFile.readBytes().contentEquals(original))
        assertNull(controller.captureLiveWriteToken())
        assertEquals(0, writes.get())

        assertTrue(controller.retryLoadHistory().isFailure)
        assertTrue(controller.state.value.historyLoadFailed)
        assertTrue(sessionFile.readBytes().contentEquals(original))
        assertEquals(0, writes.get())

        failListing = false
        assertTrue(controller.retryLoadHistory().isSuccess)
        assertFalse(controller.state.value.historyLoadFailed)
        assertEquals(session.id, controller.activeLiveSession()?.id)
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)
        assertEquals(0, writes.get())
    }

    @Test
    fun bankDefaults_archivePointerCleanupFailureIsNeverSuccessAndRetryOrRestartHealsWithoutDuplicates() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        var failSettingsWrite = false
        val sessionWrites = AtomicInteger(0)
        val fallback = AtomicReference<String?>(null)
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (file.name == InterviewHistoryStore.SETTINGS_FILE && failSettingsWrite) {
                    throw IOException("Injected active pointer settings write failure")
                }
                if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                    sessionWrites.incrementAndGet()
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        fun newController(historyStore: InterviewHistoryStore, at: Long = now) = InterviewHistoryController(
            store = historyStore,
            nowProvider = { at },
            readActiveLivePointerFallback = { fallback.get() },
            writeActiveLivePointerFallback = { value ->
                fallback.set(value)
                true
            },
        )
        val controller = newController(store)
        val session = controller.startNewLiveSessionDetailed(company = "指针失败归档场", persistImmediately = true).getOrThrow()
        assertTrue(
            controller.recordLiveTurn(
                controller.captureLiveWriteToken()!!,
                HistoryTurnRecord(id = "ptr-1", timestampEpochMs = now, question = "指针题", aiSuggestedAnswer = "指针答"),
            ),
        )
        now += 5_000L
        val baselineSessionWrites = sessionWrites.get()
        failSettingsWrite = true

        val pointerFailed = controller.endActiveLiveSession(session.id, endedAtEpochMs = now)
        assertEquals(LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED, pointerFailed.status)
        assertFalse(pointerFailed.isArchived)
        assertNotNull(pointerFailed.errorMessage)
        assertEquals(session.id, pointerFailed.sessionId)
        assertEquals(now, controller.sessionById(session.id)!!.endedAtEpochMs)
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)
        assertNull(controller.activeLiveSession())
        assertTrue(controller.state.value.hasPendingActiveSessionSync)
        assertEquals(InterviewHistoryController.ACTIVE_LIVE_POINTER_NONE, fallback.get())
        assertEquals(baselineSessionWrites + 1, sessionWrites.get())

        // Repeated stop while pointer save still fails never rewrites the archived session or changes endedAt.
        val repeatedFailed = controller.endActiveLiveSession(session.id, endedAtEpochMs = now + 99_000L)
        assertEquals(LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED, repeatedFailed.status)
        assertFalse(repeatedFailed.isArchived)
        assertNotNull(repeatedFailed.errorMessage)
        assertEquals(now, controller.sessionById(session.id)!!.endedAtEpochMs)
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)
        assertEquals(baselineSessionWrites + 1, sessionWrites.get())

        // Restart after pointer failure: disk settings still had the old active pointer, fallback says NONE.
        // Startup must clear it, never re-attach or duplicate the already archived session.
        val restartedAfterFailure = newController(InterviewHistoryStore(dir), at = now + 1_000L)
        assertFalse(restartedAfterFailure.state.value.historyLoadFailed)
        assertNull(restartedAfterFailure.activeLiveSession())
        assertNull(restartedAfterFailure.state.value.activeLiveSessionId)
        assertNull(fallback.get())
        assertEquals(1, restartedAfterFailure.state.value.sessions.count { it.id == session.id })
        assertEquals(now, restartedAfterFailure.sessionById(session.id)!!.endedAtEpochMs)
        assertEquals(1, restartedAfterFailure.sessionById(session.id)!!.turns.size)
        assertEquals(baselineSessionWrites + 1, sessionWrites.get())

        // Retry in the original controller after storage recovers only heals the pointer, no duplicate archive.
        failSettingsWrite = false
        val healed = controller.endActiveLiveSession(session.id, endedAtEpochMs = now + 120_000L)
        assertEquals(LiveSessionArchiveStatus.ALREADY_ARCHIVED, healed.status)
        assertTrue(healed.isArchived)
        assertNull(healed.errorMessage)
        assertEquals(now, healed.session!!.endedAtEpochMs)
        assertEquals(now, controller.sessionById(session.id)!!.endedAtEpochMs)
        assertEquals(1, controller.sessionById(session.id)!!.turns.size)
        assertFalse(controller.state.value.hasPendingActiveSessionSync)
        assertNull(controller.activeLiveSession())
        assertNull(fallback.get())
        assertEquals(baselineSessionWrites + 1, sessionWrites.get())
        assertEquals(1, controller.state.value.sessions.count { it.id == session.id })

        val restartedAfterHeal = newController(InterviewHistoryStore(dir), at = now + 2_000L)
        assertEquals(1, restartedAfterHeal.state.value.sessions.count { it.id == session.id })
        assertEquals(now, restartedAfterHeal.sessionById(session.id)!!.endedAtEpochMs)
        assertNull(restartedAfterHeal.activeLiveSession())
    }

    @Test
    fun bankDefaults_emptyAndAlreadyArchivedPointerCleanupFailureStayDistinctFromSuccess() = withTempDir { dir ->
        var now = 1_700_000_000_000L
        var failSettingsWrite = false
        val fallback = AtomicReference<String?>(null)
        val store = InterviewHistoryStore(
            storageDir = dir,
            atomicFileWriter = { file, bytes ->
                if (file.name == InterviewHistoryStore.SETTINGS_FILE && failSettingsWrite) {
                    throw IOException("Injected pointer settings write failure")
                }
                InterviewHistoryStore.defaultAtomicWrite(file, bytes)
            },
        )
        fun newController(historyStore: InterviewHistoryStore, at: Long = now) = InterviewHistoryController(
            store = historyStore,
            nowProvider = { at },
            readActiveLivePointerFallback = { fallback.get() },
            writeActiveLivePointerFallback = { value ->
                fallback.set(value)
                true
            },
        )
        val controller = newController(store)

        // Empty session: pointer cleanup failure must surface as POINTER_CLEANUP_FAILED, not NO_CONTENT success.
        val empty = controller.startNewLiveSessionDetailed(company = "空场指针失败", persistImmediately = true).getOrThrow()
        val sessionFile = File(dir, "${InterviewHistoryStore.SESSIONS_SUBDIR}/${empty.id}.json")
        val emptyOriginal = sessionFile.readBytes()
        failSettingsWrite = true
        val emptyFailed = controller.endActiveLiveSession(empty.id, endedAtEpochMs = now + 1_000L)
        assertEquals(LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED, emptyFailed.status)
        assertFalse(emptyFailed.isArchived)
        assertNotNull(emptyFailed.errorMessage)
        assertNull(controller.sessionById(empty.id)!!.endedAtEpochMs)
        assertTrue(controller.state.value.hasPendingActiveSessionSync)
        assertTrue(sessionFile.readBytes().contentEquals(emptyOriginal))

        failSettingsWrite = false
        val emptyHealed = controller.endActiveLiveSession(empty.id, endedAtEpochMs = now + 2_000L)
        assertEquals(LiveSessionArchiveStatus.NO_CONTENT, emptyHealed.status)
        assertFalse(emptyHealed.isArchived)
        assertNull(emptyHealed.errorMessage)
        assertFalse(controller.state.value.hasPendingActiveSessionSync)
        assertNull(controller.activeLiveSession())
        assertNull(controller.sessionById(empty.id)!!.endedAtEpochMs)

        // Already archived session with a stale persisted active pointer: cleanup failure must not report
        // ALREADY_ARCHIVED success and retry must neither rewrite nor change endedAt or duplicate turns.
        val archived = controller.startNewLiveSessionDetailed(company = "已归档指针场", persistImmediately = true).getOrThrow()
        assertTrue(
            controller.recordLiveTurn(
                controller.captureLiveWriteToken()!!,
                HistoryTurnRecord(id = "arch-1", timestampEpochMs = now, question = "归档题", aiSuggestedAnswer = "归档答"),
            ),
        )
        now += 3_000L
        assertEquals(LiveSessionArchiveStatus.ARCHIVED, controller.endActiveLiveSession(archived.id, endedAtEpochMs = now).status)
        val archivedFile = File(dir, "${InterviewHistoryStore.SESSIONS_SUBDIR}/${archived.id}.json")
        val archivedBytes = archivedFile.readBytes()
        // Simulate a stale settings pointer left behind by a crash before pointer persistence.
        val seededSettings = InterviewHistoryStore(dir).loadSettings().copy(activeLiveSessionId = archived.id)
        assertTrue(InterviewHistoryStore(dir).saveSettings(seededSettings).isSuccess)

        failSettingsWrite = true
        val staleController = newController(store, at = now + 100L)
        assertTrue(staleController.state.value.hasPendingActiveSessionSync)
        assertNull(staleController.activeLiveSession())
        val alreadyFailed = staleController.endActiveLiveSession(archived.id, endedAtEpochMs = now + 50_000L)
        assertEquals(LiveSessionArchiveStatus.POINTER_CLEANUP_FAILED, alreadyFailed.status)
        assertFalse(alreadyFailed.isArchived)
        assertNotNull(alreadyFailed.errorMessage)
        assertEquals(now, staleController.sessionById(archived.id)!!.endedAtEpochMs)
        assertEquals(1, staleController.sessionById(archived.id)!!.turns.size)
        assertTrue(archivedFile.readBytes().contentEquals(archivedBytes))

        failSettingsWrite = false
        val alreadyHealed = staleController.endActiveLiveSession(archived.id, endedAtEpochMs = now + 60_000L)
        assertEquals(LiveSessionArchiveStatus.ALREADY_ARCHIVED, alreadyHealed.status)
        assertTrue(alreadyHealed.isArchived)
        assertEquals(now, alreadyHealed.session!!.endedAtEpochMs)
        assertEquals(now, staleController.sessionById(archived.id)!!.endedAtEpochMs)
        assertEquals(1, staleController.sessionById(archived.id)!!.turns.size)
        assertFalse(staleController.state.value.hasPendingActiveSessionSync)
        assertTrue(archivedFile.readBytes().contentEquals(archivedBytes))
        assertNull(staleController.activeLiveSession())
    }
}
