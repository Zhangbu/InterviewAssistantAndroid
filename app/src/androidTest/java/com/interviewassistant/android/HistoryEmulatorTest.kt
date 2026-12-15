package com.interviewassistant.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-emulator end-to-end verification suite for Release 0.0.8 (versionCode 37)
 * covering HIS-01 through HIS-10, bilingual strings, real Compose UI interactions,
 * multi-page Chinese PDF rendering via Android PdfDocument + PdfRenderer,
 * cross-device backup validation & failure safety, and async anti-revival guards.
 * Never performs paid API requests or touches real devices.
 */
@RunWith(AndroidJUnit4::class)
class HistoryEmulatorTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun testCredentials(): Credentials = Credentials(
        activeProviderId = DEEPSEEK_PROVIDER_ID,
        deepSeekKey = "sk-emulator-test-offline",
        model = DEFAULT_DEEPSEEK_MODEL,
    )

    @Test
    fun version008Code37AndBilingualHistoryResourcesResolveOnDevice() {
        val pkg = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
        assertEquals("0.0.8", pkg.versionName)
        assertEquals(37L, pkg.longVersionCode)

        val keys = listOf(
            R.string.history_hub_title,
            R.string.history_hub_subtitle,
            R.string.history_status_recording_on,
            R.string.history_status_recording_off,
            R.string.history_status_timeline_on,
            R.string.history_status_timeline_off,
            R.string.history_action_settings_backup,
            R.string.history_action_new_session,
            R.string.history_action_edit_meta,
            R.string.history_search_label,
            R.string.history_meta_dialog_title,
            R.string.history_detail_tab_questions,
            R.string.history_detail_tab_review,
            R.string.history_detail_tab_timeline,
            R.string.history_ai_suggestion_heading,
            R.string.history_ai_suggestion_badge,
            R.string.history_candidate_answer_heading,
            R.string.history_candidate_badge_recorded,
            R.string.history_candidate_badge_missing,
            R.string.history_action_add_candidate_answer,
            R.string.history_action_edit_candidate_answer,
            R.string.history_review_card_title,
            R.string.history_review_action_generate,
            R.string.history_timeline_unauthorized_notice,
            R.string.history_export_dialog_title,
            R.string.history_export_markdown,
            R.string.history_export_pdf,
            R.string.history_export_json,
            R.string.history_delete_dialog_title,
            R.string.history_delete_confirm,
            R.string.history_settings_title,
            R.string.history_settings_recording_title,
            R.string.history_settings_timeline_title,
            R.string.history_settings_retention_title,
            R.string.history_backup_card_title,
            R.string.history_backup_privacy_warning,
            R.string.history_backup_action_export,
            R.string.history_backup_action_import,
            R.string.history_action_retry_restore_recovery,
            R.string.history_action_retry_pending_cleanup,
            R.string.history_action_retry_privacy_sync,
            R.string.history_live_status_saved,
            R.string.history_live_status_not_recorded,
            R.string.history_live_save_failed_body,
            R.string.history_live_action_retry_save,
            R.string.history_live_restore_blocked_retry_save_body,
            R.string.history_live_restore_blocked_recover_only_body,
            R.string.history_live_action_retry_restore_and_save,
            R.string.history_live_transcript_save_failed_title,
            R.string.history_live_transcript_overflow_body,
            R.string.history_export_session_missing,
            R.string.history_backup_restoring,
            R.string.bil_lang_mode_label,
            R.string.bil_lang_mode_zh,
            R.string.bil_lang_mode_en,
            R.string.bil_lang_mode_auto,
            R.string.bil_spoken_style_label,
            R.string.bil_style_simple_spoken,
            R.string.bil_style_natural,
            R.string.bil_style_professional,
            R.string.bil_badge_english_answer,
            R.string.bil_badge_chinese_answer,
            R.string.bil_section_english_answer,
            R.string.bil_section_chinese_reference,
            R.string.bil_translation_streaming,
            R.string.bil_translation_failed_non_blocking,
            R.string.bil_overlay_collapse_chinese,
            R.string.bil_overlay_expand_chinese,
            R.string.bil_overlay_english_label,
            R.string.bil_overlay_chinese_label,
            R.string.bil_history_english_ai_label,
            R.string.bil_history_chinese_ai_label,
        )
        listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE).forEach { locale ->
            val cfg = Configuration(context.resources.configuration).apply { setLocale(locale) }
            val localized = context.createConfigurationContext(cfg)
            keys.forEach { resId ->
                val value = localized.getString(resId)
                assertTrue("Blank string for resId=$resId locale=$locale", value.isNotBlank())
            }
            assertTrue(localized.getString(R.string.history_session_counts, 5, 2).contains("5"))
            assertTrue(localized.getString(R.string.history_q_progress, 2, 5).contains("2"))
            assertTrue(localized.getString(R.string.history_review_no_evidence_warning, 3, 5).contains("3"))
            assertTrue(localized.getString(R.string.history_export_pdf_success, 3).contains("3"))
            assertTrue(localized.getString(R.string.history_backup_import_preview_body, "0.0.8", 4, 2, 1, 1).contains("0.0.8"))
            assertTrue(localized.getString(R.string.history_retention_purged_notice, 2).contains("2"))
            assertTrue(localized.getString(R.string.history_live_save_failed_title, 2).contains("2"))
            assertTrue(localized.getString(R.string.history_live_restore_blocked_title, 1).contains("1"))
            assertTrue(localized.getString(R.string.history_live_transcript_overflow_title, 3).contains("3"))
            assertTrue(localized.getString(R.string.history_live_transcript_overflow_detail_upstream, 10_000, 2).contains("10000"))
            assertTrue(localized.getString(R.string.history_live_transcript_overflow_detail_retry_queue, 2_000, 3).contains("2000"))
            val mixed = localized.getString(R.string.history_live_transcript_overflow_detail_mixed, 10_000, 2_000, 2, 3, 5)
            assertTrue(mixed.contains("2") && mixed.contains("3") && mixed.contains("5"))
        }
    }

    @Test
    fun his01To03RestartPersistenceEditableMetadataAndOptInTimelineOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-his01-03-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = System.currentTimeMillis()
            val controller = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })

            // HIS-03: timeline opt-in is OFF by default; unauthorized utterances must NOT persist
            assertFalse(controller.isTranscriptTimelineAuthorized())
            val tok = controller.captureLiveWriteToken()!!
            assertFalse(
                controller.recordTranscriptEntry(
                    tok,
                    HistoryTranscriptEntry(
                        id = "tr-blocked",
                        timestampEpochMs = now,
                        source = TranscriptEntrySource.LOCAL_ASR,
                        speaker = SpeakerIdentity.OTHER,
                        rawText = "未授权语音不应落盘",
                    ),
                ),
            )
            assertTrue(controller.state.value.sessions.isEmpty())

            // HIS-01: record live Q&A turn and edit company/position/round (HIS-02)
            assertTrue(
                controller.recordLiveTurn(
                    tok,
                    HistoryTurnRecord(
                        id = "turn-1",
                        timestampEpochMs = now,
                        question = "Android Handler Looper 的阻塞与唤醒机制是什么？",
                        aiSuggestedAnswer = "底层通过 Linux epoll 的 nativePollOnce 休眠，有新消息时通过 pipe/eventfd 唤醒。",
                    ),
                    language = "zh-CN",
                ),
            )
            val liveId = controller.activeLiveSession()!!.id
            assertTrue(controller.updateSessionMetadata(liveId, "华为", "Android 系统研发", "技术二面").isSuccess)

            // HIS-03: enable explicit authorization -> subsequent timeline entries persist with timestamp & source
            controller.setTranscriptTimelineAuthorized(true)
            val authorizedTimelineToken = controller.captureTranscriptWriteToken()
            assertTrue(
                controller.recordTranscriptEntry(
                    authorizedTimelineToken,
                    HistoryTranscriptEntry(
                        id = "tr-allowed",
                        timestampEpochMs = now + 1_500L,
                        source = TranscriptEntrySource.LOCAL_ASR,
                        speaker = SpeakerIdentity.OTHER,
                        rawText = "请讲讲 nativePollOnce 和 epoll 唤醒",
                        correctedText = "请讲讲 nativePollOnce 和 epoll 唤醒",
                    ),
                ),
            )

            // Also verify Application singleton exists on real MainActivity launch
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val app = activity.application as InterviewApplication
                    assertNotNull(app.historyController)
                }
            }

            // Simulate process restart on same noBackupFilesDir
            val restarted = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now + 5_000L })
            val reloaded = restarted.sessionById(liveId)
            assertNotNull(reloaded)
            assertEquals("华为", reloaded!!.company)
            assertEquals("Android 系统研发", reloaded.position)
            assertEquals("技术二面", reloaded.round)
            assertEquals(1, reloaded.turns.size)
            assertEquals(1, reloaded.transcriptTimeline.size)
            assertEquals(TranscriptEntrySource.LOCAL_ASR, reloaded.transcriptTimeline.single().source)
            assertEquals(now + 1_500L, reloaded.transcriptTimeline.single().timestampEpochMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun his04To06QuestionByQuestionUiSupplementAndStrictNoEvidenceAiReviewOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-his04-06-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = System.currentTimeMillis()
            val fakeReviewJson = JSONObject().apply {
                put("overallSummary", "覆盖了 Kotlin 协程与内存泄漏排查两个核心主题。")
                put("evidenceNotice", "")
                put("strengths", JSONArray(listOf("能结合结构化并发说明取消传播")))
                put("gapsAndRisks", JSONArray(listOf("可补充线上 OOM 排查工具链")))
                put("actionItems", JSONArray(listOf("复习 LeakCanary ReferenceQueue 原理")))
                put(
                    "questionReviews",
                    JSONArray().apply {
                        put(
                            JSONObject()
                                .put("turnId", "q-1")
                                .put("evidenceStatus", "recorded")
                                .put("assessment", "本人回答准确覆盖了 SupervisorJob 与结构化并发。")
                                .put("improvementSuggestions", JSONArray(listOf("可补充异常处理器示例")))
                                .put("followUpRecommendations", JSONArray(listOf("CoroutineExceptionHandler 传播边界"))),
                        )
                        put(
                            JSONObject()
                                .put("turnId", "q-2")
                                .put("evidenceStatus", "recorded") // deliberately wrong to verify code guardrail!
                                .put("assessment", "建议准备 Handler 与静态 Context 泄漏案例。")
                                .put("improvementSuggestions", JSONArray(listOf("准备 MAT/Profiler 截图分析")))
                                .put("followUpRecommendations", JSONArray(listOf("WeakReference 回收时机"))),
                        )
                    },
                )
            }.toString()

            val controller = InterviewHistoryController(
                store = InterviewHistoryStore(dir),
                nowProvider = { now },
                reviewRunner = { _, _, _, onResult ->
                    onResult(Result.success(fakeReviewJson))
                    object : SessionReviewRequestHandle {
                        override fun cancel() = Unit
                    }
                },
            )
            val tok = controller.captureLiveWriteToken()!!
            controller.recordLiveTurn(
                tok,
                HistoryTurnRecord(
                    id = "q-1",
                    timestampEpochMs = now,
                    question = "Kotlin 协程结构化并发的核心优势？",
                    aiSuggestedAnswer = "父子协程生命周期绑定，取消与异常自动传播，避免协程泄漏。",
                ),
            )
            controller.recordLiveTurn(
                tok,
                HistoryTurnRecord(
                    id = "q-2",
                    timestampEpochMs = now + 1_000L,
                    question = "Android 常见内存泄漏场景怎么定位？",
                    aiSuggestedAnswer = "排查非静态内部类、未反注册广播及 LeakCanary/Profiler 引用链。",
                ),
            )
            val sessionId = controller.activeLiveSession()!!.id
            controller.updateSessionMetadata(sessionId, "小红书", "Android 架构师", "一面")

            // Supplement Q1 via controller (leaving Q2 without candidate answer evidence)
            assertTrue(
                controller.updateCandidateActualAnswer(
                    sessionId,
                    "q-1",
                    "我回答了 SupervisorJob 防止子协程互相影响，以及 viewModelScope 自动取消。",
                ).isSuccess,
            )

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var nextQuestionLabel: String
                lateinit var aiSuggestionBadge: String
                lateinit var recordedBadge: String
                lateinit var missingBadge: String
                lateinit var reviewTabLabel: String
                lateinit var generateReviewLabel: String

                scenario.onActivity { activity ->
                    nextQuestionLabel = activity.getString(R.string.history_q_next)
                    aiSuggestionBadge = activity.getString(R.string.history_ai_suggestion_badge)
                    recordedBadge = activity.getString(R.string.history_candidate_badge_recorded)
                    missingBadge = activity.getString(R.string.history_candidate_badge_missing)
                    reviewTabLabel = activity.getString(R.string.history_detail_tab_review)
                    generateReviewLabel = activity.getString(R.string.history_review_action_generate)

                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistorySessionDetailScreen(
                                    sessionId = sessionId,
                                    historyController = controller,
                                    credentials = testCredentials(),
                                    onExportSession = { _, _ -> },
                                    onOpenPrivacySettings = {},
                                    onBack = {},
                                )
                            }
                        }
                    }
                }

                // Q1 displays separated AI Suggestion badge + Recorded Candidate Answer badge
                assertNotNull(waitForNodeByExactText(aiSuggestionBadge))
                assertNotNull(waitForNodeByExactText(recordedBadge))

                // Navigate to Q2 via real UI click -> displays No Answer Recorded badge
                assertTrue(clickNodeByExactText(nextQuestionLabel))
                assertNotNull(waitForNodeByExactText(missingBadge))

                // Switch to AI Review tab & explicitly tap Generate AI Review (never auto-triggered!)
                assertNull(controller.sessionById(sessionId)!!.aiReview)
                assertTrue(clickNodeByExactText(reviewTabLabel))
                assertTrue(clickNodeByExactText(generateReviewLabel))

                waitUntil { controller.sessionById(sessionId)?.aiReview != null }
                val review = controller.sessionById(sessionId)!!.aiReview!!
                assertEquals(AnswerEvidenceStatus.RECORDED, review.questionReviews[0].evidenceStatus)
                assertEquals(AnswerEvidenceStatus.NO_EVIDENCE, review.questionReviews[1].evidenceStatus)
                assertTrue(review.questionReviews[1].assessment.contains("无本人作答证据"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun his07SearchAndHis08RealMultiPageChinesePdfMarkdownJsonExportOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-his07-08-${System.nanoTime()}").apply { mkdirs() }
        val pdfFile = File(context.cacheDir, "test-export-${System.nanoTime()}.pdf")
        try {
            val now = System.currentTimeMillis()
            val turns = (1..10).map { i ->
                HistoryTurnRecord(
                    id = "turn-$i",
                    timestampEpochMs = now + i * 1_000L,
                    question = "第 $i 题：分布式事务与高可用缓存架构在电商大促场景下如何落地方案？",
                    aiSuggestedAnswer = "结合本地消息表与 TCC 保证最终一致性，缓存层通过逻辑过期与互斥锁防止缓存击穿，并配置多级降级开关保障核心下单链路可用性。".repeat(3),
                    candidateActualAnswer = if (i == 1) "我结合秒杀扣库存项目讲了 Redis Lua 预扣减加 RocketMQ 事务消息。" else "",
                    candidateAnswerSource = if (i == 1) CandidateAnswerSource.MANUAL_SUPPLEMENT else CandidateAnswerSource.NONE,
                )
            }
            val session = InterviewHistorySession(
                id = "sess-pdf-1",
                kind = InterviewSessionKind.LIVE,
                company = "拼多多",
                position = "服务端高级工程师",
                round = "终面",
                language = "zh-CN",
                startedAtEpochMs = now,
                updatedAtEpochMs = now + 15_000L,
                transcriptAuthorized = true,
                turns = turns,
                transcriptTimeline = listOf(
                    HistoryTranscriptEntry(
                        id = "tr-pdf-1",
                        timestampEpochMs = now + 500L,
                        source = TranscriptEntrySource.DOUBAO_ASR,
                        speaker = SpeakerIdentity.OTHER,
                        rawText = "请讲一下秒杀库存防超卖",
                        correctedText = "请讲一下秒杀库存防超卖",
                    ),
                ),
            )

            // HIS-07 full-text search across company, candidate answer, and transcript
            val searchHits = InterviewHistorySearch.search(listOf(session), "拼多多 RocketMQ 防超卖")
            assertEquals(1, searchHits.size)
            assertTrue(HistorySearchField.METADATA in searchHits.single().matchedFields)
            assertTrue(HistorySearchField.CANDIDATE_ANSWER in searchHits.single().matchedFields)
            assertTrue(HistorySearchField.TRANSCRIPT in searchHits.single().matchedFields)

            // HIS-08 Markdown & JSON export
            val markdown = InterviewHistoryExporter.exportMarkdown(session, useChinese = true)
            assertTrue(markdown.contains("拼多多 · 服务端高级工程师 · 终面"))
            assertTrue(markdown.contains("RocketMQ 事务消息"))
            assertTrue(markdown.contains("豆包转写"))

            val jsonText = InterviewHistoryExporter.exportSessionJson(session, appVersion = "0.0.8")
            assertEquals(HistoryLimits.SESSION_EXPORT_FORMAT, JSONObject(jsonText).getString("format"))

            // HIS-08 Real Android PdfDocument multi-page Chinese PDF generation + PdfRenderer verification
            val pageCount = FileOutputStream(pdfFile).use { out ->
                HistoryPdfExporter.writePdf(session, out, useChinese = true)
            }
            assertTrue("Expected multi-page PDF (>= 2 pages), got $pageCount", pageCount >= 2)
            assertTrue("PDF file must be non-empty", pdfFile.length() > 1_000L)
            val header = pdfFile.inputStream().use { ByteArray(5).apply { it.read(this) } }
            assertEquals("%PDF-", String(header, StandardCharsets.US_ASCII))

            // Open with Android PdfRenderer and verify actual pages render visible content
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertEquals(pageCount, renderer.pageCount)
                    for (pageIdx in 0 until minOf(renderer.pageCount, 2)) {
                        renderer.openPage(pageIdx).use { page ->
                            val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            var darkPixels = 0
                            for (y in 0 until bitmap.height step 4) {
                                for (x in 0 until bitmap.width step 4) {
                                    if (bitmap.getPixel(x, y) != Color.WHITE) darkPixels++
                                }
                            }
                            bitmap.recycle()
                            assertTrue("Rendered PDF page $pageIdx must contain visible text pixels", darkPixels > 50)
                        }
                    }
                }
            }
        } finally {
            pdfFile.delete()
            dir.deleteRecursively()
        }
    }

    @Test
    fun his09CrossDeviceBackupIdempotentMergeAndFailureSafetyOnDevice() {
        val root = File(context.noBackupFilesDir, "test-his09-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = System.currentTimeMillis()
            val dirA = File(root, "devA").apply { mkdirs() }
            val dirB = File(root, "devB").apply { mkdirs() }

            val devA = InterviewHistoryController(InterviewHistoryStore(dirA), nowProvider = { now })
            val tokA = devA.captureLiveWriteToken()!!
            devA.recordLiveTurn(tokA, HistoryTurnRecord(id = "ta1", question = "跨设备迁移测试题", aiSuggestedAnswer = "建议回答A"))
            val idA = devA.activeLiveSession()!!.id
            devA.updateSessionMetadata(idA, "网易", "客户端开发", "一面")

            val backupBytes = devA.exportBackupJson("0.0.8").toByteArray(StandardCharsets.UTF_8)

            val devB = InterviewHistoryController(InterviewHistoryStore(dirB), nowProvider = { now })
            val tokB = devB.captureLiveWriteToken()!!
            devB.recordLiveTurn(tokB, HistoryTurnRecord(id = "tb1", question = "设备B原有题", aiSuggestedAnswer = "建议回答B"))
            val idB = devB.activeLiveSession()!!.id

            // Invalid/tampered backup rejected without harming devB
            assertTrue(devB.previewBackupRestore("corrupt".toByteArray()).isFailure)
            assertEquals(1, devB.state.value.sessions.size)

            // Valid backup restores cleanly and idempotently
            val preview1 = devB.previewBackupRestore(backupBytes).getOrThrow()
            assertEquals(1, preview1.addedCount)
            assertEquals(1, devB.applyBackupRestore(preview1).getOrThrow().addedCount)
            assertEquals(2, devB.state.value.sessions.size)

            val preview2 = devB.previewBackupRestore(backupBytes).getOrThrow()
            assertEquals(0, preview2.addedCount)
            assertEquals(0, preview2.mergedCount)
            assertEquals(1, preview2.unchangedCount)

            // Simulated disk failure during restore leaves existing files intact
            val failingStore = InterviewHistoryStore(
                storageDir = dirB,
                atomicFileWriter = { _, _ -> throw IOException("Simulated I/O failure") },
            )
            val flakyDevB = InterviewHistoryController(failingStore, nowProvider = { now })
            val newBackup = InterviewHistoryBackupCodec.exportBackupJson(
                listOf(InterviewHistorySession(id = "sess-rollback-check", turns = listOf(HistoryTurnRecord(id = "r1", question = "回滚题")))),
            ).toByteArray()
            val failPreview = flakyDevB.previewBackupRestore(newBackup).getOrThrow()
            assertTrue(flakyDevB.applyBackupRestore(failPreview).isFailure)

            val afterRollback = InterviewHistoryController(InterviewHistoryStore(dirB), nowProvider = { now })
            assertEquals(2, afterRollback.state.value.sessions.size)
            assertNotNull(afterRollback.sessionById(idA))
            assertNotNull(afterRollback.sessionById(idB))
            assertNull(afterRollback.sessionById("sess-rollback-check"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun his10ConfirmedDeleteRetentionDisableRecordingAndAsyncNoRevivalOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-his10-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = System.currentTimeMillis()
            val dayMs = HistoryRetentionPolicy.MILLIS_PER_DAY
            val store = InterviewHistoryStore(dir)
            store.saveSession(
                InterviewHistorySession(
                    id = "sess-expired-15d",
                    startedAtEpochMs = now - 15 * dayMs,
                    updatedAtEpochMs = now - 15 * dayMs,
                    turns = listOf(HistoryTurnRecord(id = "exp1", question = "15天前旧记录")),
                ),
            )
            store.saveSession(
                InterviewHistorySession(
                    id = "sess-keep-1d",
                    startedAtEpochMs = now - dayMs,
                    updatedAtEpochMs = now - dayMs,
                    turns = listOf(HistoryTurnRecord(id = "keep1", question = "昨日记录")),
                ),
            )

            var lateReviewCallback: ((Result<String>) -> Unit)? = null
            val reviewCancelled = AtomicBoolean(false)
            val controller = InterviewHistoryController(
                store = store,
                nowProvider = { now },
                reviewRunner = { _, _, _, onResult ->
                    lateReviewCallback = onResult
                    object : SessionReviewRequestHandle {
                        override fun cancel() {
                            reviewCancelled.set(true)
                        }
                    }
                },
            )
            assertEquals(2, controller.state.value.sessions.size)

            // Apply 7-day retention -> purges 15-day-old session immediately
            val retentionOutcome = controller.setRetentionPolicy(HistoryRetentionPolicy.DAYS_7)
            assertTrue(retentionOutcome.isCompleteSuccess)
            assertEquals(1, retentionOutcome.purgedCount)
            assertEquals(0, retentionOutcome.failedDeleteCount)
            assertFalse(store.hasSessionFile("sess-expired-15d"))
            assertTrue(store.hasSessionFile("sess-keep-1d"))

            // Start an in-flight review on sess-keep-1d, then confirm delete via real UI dialog!
            assertTrue(controller.triggerAiReview("sess-keep-1d", testCredentials()))
            val backedOut = mutableStateOf(false)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var deleteBtnLabel: String
                lateinit var deleteConfirmLabel: String

                scenario.onActivity { activity ->
                    deleteBtnLabel = activity.getString(R.string.history_action_delete_session)
                    deleteConfirmLabel = activity.getString(R.string.history_delete_confirm)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                if (!backedOut.value) {
                                    HistorySessionDetailScreen(
                                        sessionId = "sess-keep-1d",
                                        historyController = controller,
                                        credentials = testCredentials(),
                                        onExportSession = { _, _ -> },
                                        onOpenPrivacySettings = {},
                                        onBack = { backedOut.value = true },
                                    )
                                }
                            }
                        }
                    }
                }

                assertTrue(clickNodeByExactText(deleteBtnLabel))
                assertNotNull(waitForNodeByExactText(deleteConfirmLabel))
                assertTrue(clickNodeByExactText(deleteConfirmLabel))
                waitUntil { backedOut.value && !store.hasSessionFile("sess-keep-1d") }
            }

            assertTrue(reviewCancelled.get())
            // Fire stale review callback after deletion -> must NOT revive!
            lateReviewCallback?.invoke(
                Result.success(
                    """{"overallSummary":"Stale","evidenceNotice":"","strengths":[],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"keep1","evidenceStatus":"no_evidence","assessment":"stale"}]}""",
                ),
            )
            assertFalse(store.hasSessionFile("sess-keep-1d"))
            assertNull(controller.sessionById("sess-keep-1d"))

            // Disable recording -> stops all disk writes and blocks pre-captured write tokens
            val preDisableToken = controller.captureLiveWriteToken()!!
            assertTrue(controller.setRecordingEnabled(false).isSuccess)
            assertFalse(controller.recordLiveTurn(preDisableToken, HistoryTurnRecord(id = "late-turn", question = "不应落盘")))
            assertTrue(controller.state.value.sessions.isEmpty())
            assertEquals(0, store.loadAllSessions().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun auditP1AndP2EndToEndMockPersistenceDeleteSyncStaleBackupFailClosedAndAnswerInvalidationOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-audit-p1-p2-${System.nanoTime()}").apply { mkdirs() }
        val mockStore = MockInterviewSessionStore(context)
        val testMockId = "emu-mock-${System.nanoTime()}"
        val testMockId2 = "emu-mock-off-${System.nanoTime()}"
        var lockdownRecOff = false
        var lockdownTimelineOff = false
        try {
            val now = System.currentTimeMillis()
            val controller = InterviewHistoryController(
                store = InterviewHistoryStore(dir),
                nowProvider = { now },
                deleteLegacyMockSession = { exactMockId, historyId ->
                    mockStore.deleteByExactOrMappedId(exactMockId, historyId)
                },
                readLockdownRecordingOff = { lockdownRecOff },
                writeLockdownRecordingOff = { lockdownRecOff = it; true },
                readLockdownTimelineOff = { lockdownTimelineOff },
                writeLockdownTimelineOff = { lockdownTimelineOff = it; true },
            )

            // P1-1 & P1-2: Real MockInterviewViewModel + MockInterviewSessionStore respects recordingEnabled=false,
            // blocks stale tokens even after OFF->ON, and syncs deletion from HistoryController to legacy SharedPreferences!
            val app = context.applicationContext as android.app.Application
            val mockVm = MockInterviewViewModel(app).apply { historyControllerOverride = controller }
            val session1 = MockInterviewSession(
                id = testMockId,
                settings = MockInterviewSettings(role = "Android 架构", questionCount = 5, language = "zh-CN"),
                questions = listOf(MockInterviewQuestion("q1", "Handler 内存泄漏如何避免？", "technical")),
                answers = mapOf("q1" to "使用静态内部类并在 onDestroy 移除回调。"),
                updatedAt = now,
            )
            assertTrue(mockVm.persistMockSessionForTest(session1))
            assertTrue(mockStore.load().any { it.id == testMockId })
            val mockHistoryId = InterviewHistoryController.mockSessionHistoryId(testMockId)
            assertNotNull(controller.sessionById(mockHistoryId))

            val failedSyncSession = session1.copy(id = "mock-sync-failure", updatedAt = now + 250L)
            // A valid legacy store write followed by unified history failure must surface an error.
            val syncFailingController = InterviewHistoryController(
                store = InterviewHistoryStore(dir, atomicFileWriter = { _, _ -> throw IOException("injected unified history failure") }),
                nowProvider = { now },
            )
            mockVm.historyControllerOverride = syncFailingController
            assertFalse(mockVm.persistMockSessionForTest(failedSyncSession))
            assertTrue(mockVm.state.value.error?.message?.contains("injected unified history failure") == true)
            mockVm.historyControllerOverride = controller
            mockVm.dispatch(MockInterviewAction.RetryError(MockInterviewRetryAction.SAVE_SESSION), InterviewViewModel(app))
            assertNull(mockVm.state.value.error)
            assertNotNull(controller.sessionById(InterviewHistoryController.mockSessionHistoryId(failedSyncSession.id)))

            // Capture token before disabling recording, then toggle OFF -> ON
            val staleMockToken = controller.captureMockWriteToken(testMockId2)!!
            assertTrue(controller.setRecordingEnabled(false).isSuccess)
            val sessionOff = session1.copy(id = testMockId2, updatedAt = now + 500L)
            assertFalse(mockVm.persistMockSessionForTest(sessionOff))
            assertFalse(mockStore.load().any { it.id == testMockId2 })

            assertTrue(controller.setRecordingEnabled(true).isSuccess)
            assertFalse("Stale mock token from before OFF->ON must not persist", mockVm.persistMockSessionForTest(sessionOff, staleMockToken))
            assertFalse(mockStore.load().any { it.id == testMockId2 })

            // Deleting mock session in HistoryController must remove it from legacy MockInterviewSessionStore AND sync Mock UI!
            assertTrue(controller.deleteSession(mockHistoryId))
            assertFalse("Legacy mock_interview_sessions_v1 must remove deleted mock session", mockStore.load().any { it.id == testMockId })
            mockVm.syncWithHistoryState(controller.state.value)
            assertFalse(mockVm.state.value.history.any { it.sessionId == testMockId })

            // P2-2: <spoken_background> stripped when recording live turn
            val liveTok = controller.captureLiveWriteToken()!!
            assertTrue(
                controller.recordLiveTurn(
                    liveTok,
                    HistoryTurnRecord(
                        id = "live-q1",
                        timestampEpochMs = now,
                        question = "<spoken_background>\n未授权背景内容\n</spoken_background>\nQuestion: Compose 重组如何优化？",
                        aiSuggestedAnswer = "稳定参数并缩小状态读取范围。",
                    ),
                ),
            )
            val liveId = controller.activeLiveSession()!!.id
            assertEquals("Compose 重组如何优化？", controller.sessionById(liveId)!!.turns.single().question)

            // P2-1: Editing candidate answer invalidates prior AI review
            assertTrue(
                controller.triggerAiReview(
                    sessionId = liveId,
                    credentials = testCredentials(),
                    runnerOverride = { _, _, _, onResult ->
                        onResult(
                            Result.success(
                                """{"overallSummary":"总结","evidenceNotice":"","strengths":[],"gapsAndRisks":[],"actionItems":[],"questionReviews":[{"turnId":"live-q1","evidenceStatus":"no_evidence","assessment":"无证据"}]}""",
                            ),
                        )
                        object : SessionReviewRequestHandle {
                            override fun cancel() = Unit
                        }
                    },
                ),
            )
            assertNotNull(controller.sessionById(liveId)!!.aiReview)
            assertTrue(controller.updateCandidateActualAnswer(liveId, "live-q1", "补录实际回答").isSuccess)
            assertNull("Editing candidate answer must invalidate stale AI review", controller.sessionById(liveId)!!.aiReview)

            // P1-3: Stale backup preview rejected after session mutation
            val extBackup = InterviewHistoryBackupCodec.exportBackupJson(
                listOf(InterviewHistorySession(id = "sess-ext-emu", turns = listOf(HistoryTurnRecord(id = "e1", question = "外部题")))),
            ).toByteArray(StandardCharsets.UTF_8)
            val stalePreview = controller.previewBackupRestore(extBackup).getOrThrow()
            assertTrue(controller.updateSessionMetadata(liveId, "新公司Emu", "Android", "终面").isSuccess)
            assertTrue(controller.applyBackupRestore(stalePreview).isFailure)
            assertEquals("新公司Emu", controller.sessionById(liveId)!!.company)

            // P1-4: Corrupted settings_v1.json forces fail-closed on restart
            File(dir, InterviewHistoryStore.SETTINGS_FILE).writeText("{{corrupt", StandardCharsets.UTF_8)
            val restartedCorrupt = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            assertFalse(restartedCorrupt.isRecordingEnabled())
            assertFalse(restartedCorrupt.isTranscriptTimelineAuthorized())
            assertNotNull(restartedCorrupt.state.value.lastError)
        } finally {
            runCatching { mockStore.delete(testMockId) }
            runCatching { mockStore.delete(testMockId2) }
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit2RestoreJournalProtectionAndCombinedDeleteFailureRetryUiPathsOnDevice() {
        val dir = File(context.noBackupFilesDir, "test-audit2-emu-${System.nanoTime()}").apply { mkdirs() }
        val mockStore = MockInterviewSessionStore(context)
        val exactMockId = "emu-audit2-mock-${System.nanoTime()}"
        val mockHistoryId = InterviewHistoryController.mockSessionHistoryId(exactMockId)
        try {
            val now = System.currentTimeMillis()
            // 1. P1-1 on device: persistent restore failure -> restart -> rejected commit preserves snapshot -> UI Retry Recovery restores cleanly!
            val dirRestore = File(dir, "restore").apply { mkdirs() }
            val originalSession = InterviewHistorySession(
                id = "sess-emu-orig",
                company = "原公司-设备",
                startedAtEpochMs = now,
                updatedAtEpochMs = now,
                turns = listOf(HistoryTurnRecord(id = "q1", question = "设备恢复原题")),
            )
            InterviewHistoryStore(dirRestore).saveSession(originalSession).getOrThrow()

            val failWrites = java.util.concurrent.atomic.AtomicInteger(0)
            val failingRestoreStore = InterviewHistoryStore(
                storageDir = dirRestore,
                atomicFileWriter = { file, bytes ->
                    if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && failWrites.incrementAndGet() >= 2) {
                        throw IOException("emu injected mid-restore+rollback failure")
                    }
                    InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                },
            )
            val ctrlFail = InterviewHistoryController(failingRestoreStore, nowProvider = { now })
            val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
                listOf(
                    originalSession.copy(company = "被替换公司", updatedAtEpochMs = now + 2_000L),
                    InterviewHistorySession(
                        id = "sess-emu-new",
                        company = "新场次",
                        startedAtEpochMs = now + 500L,
                        updatedAtEpochMs = now + 500L,
                        turns = listOf(HistoryTurnRecord(id = "q2", question = "新题")),
                    ),
                ),
            ).toByteArray(StandardCharsets.UTF_8)
            val preview = ctrlFail.previewBackupRestore(backupBytes).getOrThrow()
            assertTrue(ctrlFail.applyBackupRestore(preview).isFailure)
            val snapFile = File(File(dirRestore, InterviewHistoryStore.RESTORE_JOURNAL_DIR), "sess-emu-orig.snapshot")
            assertTrue(snapFile.isFile)
            val snapBytes = snapFile.readBytes()

            // Restart while write fault persists -> reject second restore, keep snapshot intact
            var blockRestoreWrites = true
            val ctrlRestart = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirRestore,
                    atomicFileWriter = { file, bytes ->
                        if (blockRestoreWrites && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("still failing on restart")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now + 1_000L },
            )
            assertTrue(ctrlRestart.state.value.restoreRecoveryPending)
            assertTrue(ctrlRestart.applyBackupRestore(preview).isFailure)
            assertTrue(snapFile.readBytes().contentEquals(snapBytes))

            // Clear fault and tap real UI "Retry Restore Recovery" button in HistoryTabContent!
            blockRestoreWrites = false
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var retryRecoveryLabel: String
                scenario.onActivity { activity ->
                    retryRecoveryLabel = activity.getString(R.string.history_action_retry_restore_recovery)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistoryTabContent(
                                    historyController = ctrlRestart,
                                    liveSessionBusy = false,
                                    onStartNewLiveSession = {},
                                    onOpenSession = {},
                                    onOpenSettings = {},
                                    noticeText = "",
                                )
                            }
                        }
                    }
                }
                assertTrue("Expected retry restore recovery button", clickNodeByExactText(retryRecoveryLabel))
                waitUntil { !ctrlRestart.state.value.restoreRecoveryPending && ctrlRestart.sessionById("sess-emu-orig")?.company == "原公司-设备" }
            }
            assertFalse(File(dirRestore, InterviewHistoryStore.RESTORE_JOURNAL_DIR).exists())

            // 2. P1-2 on device: combined delete + settings failure -> detail screen conditional retry,
            // leaving detail screen, restart still hidden, then fault cleared -> retry deletes file & legacy mock!
            val dirDel = File(dir, "delete").apply { mkdirs() }
            mockStore.save(
                MockInterviewSession(
                    id = exactMockId,
                    settings = MockInterviewSettings(role = "Android", questionCount = 5, language = "zh-CN"),
                    questions = listOf(MockInterviewQuestion("q1", "删除重试题", "technical")),
                    updatedAt = now,
                ),
            )
            InterviewHistoryStore(dirDel).saveSession(
                InterviewHistorySession(
                    id = mockHistoryId,
                    kind = InterviewSessionKind.MOCK,
                    sourceMockSessionId = exactMockId,
                    startedAtEpochMs = now,
                    updatedAtEpochMs = now,
                    turns = listOf(HistoryTurnRecord(id = "q1", question = "删除重试题")),
                ),
            ).getOrThrow()

            var failSettings = true
            var failFileDel = true
            var failMockDel = true
            var cleanupState = PendingHistoryCleanupState()
            fun makeDelController() = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirDel,
                    atomicFileWriter = { file, bytes ->
                        if (failSettings && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                            throw IOException("emu settings write fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                    deleteFile = { file -> if (failFileDel) false else file.delete() },
                ),
                nowProvider = { now },
                deleteLegacyMockSession = { exactId, historyId ->
                    if (failMockDel) false else mockStore.deleteByExactOrMappedId(exactId, historyId)
                },
                readPendingCleanup = { cleanupState },
                writePendingCleanup = { cleanupState = it; true },
            )

            val delCtrl = makeDelController()
            val leftDetail = mutableStateOf(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var deleteBtnLabel: String
                lateinit var deleteDialogTitle: String
                lateinit var deleteConfirmLabel: String
                lateinit var cancelLabel: String

                scenario.onActivity { activity ->
                    deleteBtnLabel = activity.getString(R.string.history_action_delete_session)
                    deleteDialogTitle = activity.getString(R.string.history_delete_dialog_title)
                    deleteConfirmLabel = activity.getString(R.string.history_delete_confirm)
                    cancelLabel = activity.getString(R.string.action_cancel)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                if (!leftDetail.value) {
                                    HistorySessionDetailScreen(
                                        sessionId = mockHistoryId,
                                        historyController = delCtrl,
                                        credentials = testCredentials(),
                                        onExportSession = { _, _ -> },
                                        onOpenPrivacySettings = {},
                                        onBack = { leftDetail.value = true },
                                    )
                                }
                            }
                        }
                    }
                }

                // Trigger delete while combined faults active -> conditional retry view stays on screen (does NOT silently exit)
                assertTrue(clickNodeByExactText(deleteBtnLabel))
                assertNotNull("Expected delete confirmation dialog", waitForNodeByExactText(deleteDialogTitle))
                assertTrue(clickNodeByExactText(deleteConfirmLabel))
                waitUntil { delCtrl.state.value.lastError != null && delCtrl.sessionById(mockHistoryId) == null }
                // Wait for AlertDialog to dismiss and conditional retry view to render in the active window
                waitUntil {
                    val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
                    val expectedError = delCtrl.state.value.lastError.orEmpty()
                    root != null &&
                        expectedError.isNotBlank() &&
                        findNodeByExactText(root, deleteDialogTitle) == null &&
                        findNodeByExactText(root, expectedError) != null
                }
                assertFalse("Detail screen must remain on conditional retry view after delete failure", leftDetail.value)
                assertNotNull("Expected conditional retry delete button", waitForNodeByExactText(deleteConfirmLabel))

                // User chooses to leave detail screen via Cancel/Back
                assertTrue(clickNodeByExactText(cancelLabel))
                waitUntil { leftDetail.value }
            }

            // Restart while faults still active -> deleted privacy record MUST remain hidden!
            val delRestartedFailing = makeDelController()
            assertTrue(delRestartedFailing.state.value.sessions.isEmpty())
            assertTrue(delRestartedFailing.state.value.hasPendingCleanup)

            // Faults clear -> retry via conditional retry screen / deleteSession succeeds and cleans both stores!
            failSettings = false
            failFileDel = false
            failMockDel = false
            val exitedAfterRetry = mutableStateOf(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var deleteConfirmLabel: String
                scenario.onActivity { activity ->
                    deleteConfirmLabel = activity.getString(R.string.history_delete_confirm)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                if (!exitedAfterRetry.value) {
                                    HistorySessionDetailScreen(
                                        sessionId = mockHistoryId,
                                        historyController = delRestartedFailing,
                                        credentials = testCredentials(),
                                        onExportSession = { _, _ -> },
                                        onOpenPrivacySettings = {},
                                        onBack = { exitedAfterRetry.value = true },
                                    )
                                }
                            }
                        }
                    }
                }
                assertTrue("Expected retry delete button on restarted detail view", clickNodeByExactText(deleteConfirmLabel))
                waitUntil {
                    exitedAfterRetry.value &&
                        !delRestartedFailing.state.value.hasPendingCleanup &&
                        !InterviewHistoryStore(dirDel).hasSessionFile(mockHistoryId) &&
                        mockStore.load().none { it.id == exactMockId }
                }
            }
        } finally {
            runCatching { mockStore.delete(exactMockId) }
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit3LiveAnswerDeliveryStorageFailureDrainRetryRestoreBlockAndPrivacyOnDevice() {
        val dir = File(context.cacheDir, "emu-audit3-live-${System.currentTimeMillis()}").apply { mkdirs() }
        val app = context.applicationContext as InterviewApplication
        val viewModel = app.interviewSession
        try {
            // Phase 1: Real InterviewViewModel + SchemeBLiveTabContent with atomicFileWriter failure on Q1,
            // immediate drain() running Q2, visible unsaved alert surviving drain, UI retry without re-requesting model,
            // and full persistence across restart.
            val dirStorage = File(dir, "storage").apply { mkdirs() }
            val failFirstSessionWrite = AtomicBoolean(true)
            val storageController = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirStorage,
                    atomicFileWriter = { file, bytes ->
                        if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR &&
                            failFirstSessionWrite.compareAndSet(true, false)
                        ) {
                            throw IOException("emu live turn write fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
            )
            val modelRequestCount = AtomicInteger(0)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var retrySaveLabel: String
                lateinit var unsavedTitle1: String
                lateinit var savedStatusLabel: String
                scenario.onActivity { activity ->
                    retrySaveLabel = activity.getString(R.string.history_live_action_retry_save)
                    unsavedTitle1 = activity.getString(R.string.history_live_save_failed_title, 1)
                    savedStatusLabel = activity.getString(R.string.history_live_status_saved)

                    viewModel.setHistoryControllerForTest(storageController)
                    viewModel.answerRequesterForTest = { _, _, q, onToken, onDone ->
                        modelRequestCount.incrementAndGet()
                        onToken("设备测试回答：$q")
                        onDone(null)
                        null
                    }
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                val session by viewModel.state.collectAsState()
                                SchemeBLiveTabContent(
                                    session = session,
                                    capture = CaptureState(),
                                    transcript = TranscriptState(),
                                    interview = viewModel,
                                    audioSource = "media",
                                    audioStatus = "",
                                    overlayEnabled = false,
                                    overlayError = null,
                                    assistStarting = false,
                                    assistStartError = "",
                                    isLocalAsr = true,
                                    showDetails = false,
                                    onToggleDetails = {},
                                    beginAssist = {},
                                    pauseAssist = {},
                                    stopAnswer = {},
                                    stopCapture = {},
                                    changeLanguage = {},
                                    toggleOverlay = {},
                                    showOverlay = {},
                                )
                            }
                        }
                    }
                    // Queue Q1 and Q2: Q1 hits atomicFileWriter failure; drain() immediately runs Q2 and succeeds!
                    viewModel.enqueueQuestionForTest("设备实战题1：解释 Kotlin 协程结构化并发")
                    viewModel.enqueueQuestionForTest("设备实战题2：解释 Android Handler 消息机制")
                }

                waitUntil(8_000L) {
                    val s = viewModel.state.value
                    !s.generating &&
                        modelRequestCount.get() == 2 &&
                        s.pipelineStage == AssistPipelineStage.ANSWER_DELIVERED &&
                        s.answerError.isEmpty() &&
                        s.answer.contains("设备实战题2") &&
                        s.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED &&
                        s.unsavedHistoryTurnCount == 1
                }
                assertNotNull("Expected unsaved banner title surviving drain()", waitForNodeByExactText(unsavedTitle1))
                assertTrue("Expected retry save button on live screen", clickNodeByExactText(retrySaveLabel))

                waitUntil(5_000L) {
                    val s = viewModel.state.value
                    s.liveHistorySaveStatus == LiveHistorySaveStatus.SAVED &&
                        s.unsavedHistoryTurnCount == 0 &&
                        !s.unsavedHistoryCanRetrySave
                }
                assertEquals("Retry save MUST NOT re-request the AI model", 2, modelRequestCount.get())
                assertNotNull("Expected saved status caption after retry", waitForNodeByExactText(savedStatusLabel))
            }

            // Restart store from disk: BOTH Q1 (saved on retry) and Q2 must be persisted!
            val restartedStorage = InterviewHistoryController(InterviewHistoryStore(dirStorage))
            val persistedQuestions = restartedStorage.activeLiveSession()?.turns?.map { it.question }.orEmpty()
            assertEquals(2, persistedQuestions.size)
            assertTrue(persistedQuestions.any { it.contains("设备实战题1") })
            assertTrue(persistedQuestions.any { it.contains("设备实战题2") })

            // Phase 2: Restore-blocked (already pending before question starts -> null token) on real Live UI:
            // Must show RESTORE_BLOCKED banner & Retry Restore Recovery button, recover journal, and NEVER mint/auto-write!
            val dirRestore = File(dir, "restore").apply { mkdirs() }
            val now = 1_750_000_500_000L
            val orig = InterviewHistorySession(
                id = "sess-emu-live-orig",
                kind = InterviewSessionKind.LIVE,
                company = "原公司-实时",
                startedAtEpochMs = now - 3_000L,
                updatedAtEpochMs = now + 2_000L,
                turns = listOf(HistoryTurnRecord(id = "t-orig", question = "原始已存题")),
            )
            InterviewHistoryStore(dirRestore).saveSession(orig).getOrThrow()
            InterviewHistoryStore(dirRestore).saveSettings(
                HistorySettings(recordingEnabled = true, activeLiveSessionId = orig.id),
            ).getOrThrow()

            val blockRestore = AtomicBoolean(false)
            val restoreWriteCounter = AtomicInteger(0)
            val restoreCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirRestore,
                    atomicFileWriter = { file, bytes ->
                        if (blockRestore.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            if (restoreWriteCounter.incrementAndGet() >= 2) {
                                throw IOException("emu live restore block")
                            }
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
                listOf(
                    orig.copy(company = "受损公司", updatedAtEpochMs = now + 3_000L),
                    InterviewHistorySession(
                        id = "sess-emu-live-in2",
                        kind = InterviewSessionKind.LIVE,
                        startedAtEpochMs = now,
                        updatedAtEpochMs = now + 500L,
                        turns = listOf(HistoryTurnRecord(id = "t-in2", question = "导入题2")),
                    ),
                ),
                appVersion = "0.0.8",
                exportedAtEpochMs = now + 4_000L,
            ).toByteArray(StandardCharsets.UTF_8)
            val preview = restoreCtrl.previewBackupRestore(backupBytes).getOrThrow()
            blockRestore.set(true)
            assertTrue(restoreCtrl.applyBackupRestore(preview).isFailure)
            assertTrue(restoreCtrl.state.value.restoreRecoveryPending)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var restoreBlockedTitle: String
                lateinit var retryRestoreBtn: String
                scenario.onActivity { activity ->
                    restoreBlockedTitle = activity.getString(R.string.history_live_restore_blocked_title, 1)
                    retryRestoreBtn = activity.getString(R.string.history_action_retry_restore_recovery)
                    viewModel.setHistoryControllerForTest(restoreCtrl)
                    viewModel.answerRequesterForTest = { _, _, q, onToken, onDone ->
                        onToken("恢复阻塞下交付回答：$q")
                        onDone(null)
                        null
                    }
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                val session by viewModel.state.collectAsState()
                                SchemeBLiveTabContent(
                                    session = session,
                                    capture = CaptureState(),
                                    transcript = TranscriptState(),
                                    interview = viewModel,
                                    audioSource = "media",
                                    audioStatus = "",
                                    overlayEnabled = false,
                                    overlayError = null,
                                    assistStarting = false,
                                    assistStartError = "",
                                    isLocalAsr = true,
                                    showDetails = false,
                                    onToggleDetails = {},
                                    beginAssist = {},
                                    pauseAssist = {},
                                    stopAnswer = {},
                                    stopCapture = {},
                                    changeLanguage = {},
                                    toggleOverlay = {},
                                    showOverlay = {},
                                )
                            }
                        }
                    }
                    viewModel.enqueueQuestionForTest("恢复阻塞无令牌题")
                }

                waitUntil(8_000L) {
                    val s = viewModel.state.value
                    !s.generating &&
                        s.answer.contains("恢复阻塞下交付回答") &&
                        s.liveHistorySaveStatus == LiveHistorySaveStatus.RESTORE_BLOCKED &&
                        !s.unsavedHistoryCanRetrySave
                }
                assertNotNull("Expected restore-blocked banner on live screen", waitForNodeByExactText(restoreBlockedTitle))
                blockRestore.set(false)
                assertTrue("Expected retry restore recovery button on live screen", clickNodeByExactText(retryRestoreBtn))
                waitUntil(5_000L) {
                    !restoreCtrl.state.value.restoreRecoveryPending &&
                        viewModel.state.value.liveHistorySaveStatus == LiveHistorySaveStatus.IDLE
                }
            }
            val restartedRestore = InterviewHistoryController(InterviewHistoryStore(dirRestore))
            assertEquals("原公司-实时", restartedRestore.sessionById(orig.id)?.company)
            assertTrue(
                "Null-token turn MUST NOT be auto-written after restore recovery",
                restartedRestore.state.value.sessions.flatMap { it.turns }.none { it.question == "恢复阻塞无令牌题" },
            )

            // Phase 3: Privacy refusal (recording OFF) -> answer delivered, neutral privacy status, NO error banner or disk write!
            val dirPrivacy = File(dir, "privacy").apply { mkdirs() }
            val privacyCtrl = InterviewHistoryController(InterviewHistoryStore(dirPrivacy))
            assertTrue(privacyCtrl.setRecordingEnabled(false).isSuccess)

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var notRecordedLabel: String
                lateinit var retrySaveLabel: String
                scenario.onActivity { activity ->
                    notRecordedLabel = activity.getString(R.string.history_live_status_not_recorded)
                    retrySaveLabel = activity.getString(R.string.history_live_action_retry_save)
                    viewModel.setHistoryControllerForTest(privacyCtrl)
                    viewModel.answerRequesterForTest = { _, _, q, onToken, onDone ->
                        onToken("隐私关闭下交付回答：$q")
                        onDone(null)
                        null
                    }
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                val session by viewModel.state.collectAsState()
                                SchemeBLiveTabContent(
                                    session = session,
                                    capture = CaptureState(),
                                    transcript = TranscriptState(),
                                    interview = viewModel,
                                    audioSource = "media",
                                    audioStatus = "",
                                    overlayEnabled = false,
                                    overlayError = null,
                                    assistStarting = false,
                                    assistStartError = "",
                                    isLocalAsr = true,
                                    showDetails = false,
                                    onToggleDetails = {},
                                    beginAssist = {},
                                    pauseAssist = {},
                                    stopAnswer = {},
                                    stopCapture = {},
                                    changeLanguage = {},
                                    toggleOverlay = {},
                                    showOverlay = {},
                                )
                            }
                        }
                    }
                    viewModel.enqueueQuestionForTest("关闭记录题")
                }

                waitUntil(8_000L) {
                    val s = viewModel.state.value
                    !s.generating &&
                        s.answer.contains("隐私关闭下交付回答") &&
                        s.liveHistorySaveStatus == LiveHistorySaveStatus.PRIVACY_SKIPPED &&
                        s.unsavedHistoryTurnCount == 0
                }
                assertNotNull("Expected neutral not-recorded caption", waitForNodeByExactText(notRecordedLabel))
                assertNull("Must NOT show storage retry button when recording is OFF", waitForNodeByExactText(retrySaveLabel, timeoutMs = 400L))
            }
            assertTrue(InterviewHistoryController(InterviewHistoryStore(dirPrivacy)).state.value.sessions.isEmpty())
        } finally {
            viewModel.answerRequesterForTest = null
            viewModel.setHistoryControllerForTest(null)
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit4MockManualEditClearPreservedAndRestoreMarkerCleanupAllOldOrAllNewOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit4-${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. P1-1 on device: manual edit & explicit clear on synced mock session survive subsequent mock save / stage switch, restart & old backup.
            val dirMock = File(dir, "mock-sync").apply { mkdirs() }
            var now = 1_760_000_000_000L
            val mockId = "emu-mock-audit4"
            val historyId = InterviewHistoryController.mockSessionHistoryId(mockId)
            val mockSession = MockInterviewSession(
                id = mockId,
                settings = MockInterviewSettings(role = "Android", questionCount = 5, language = "zh-CN"),
                stage = MockInterviewStage.ANSWERING,
                questions = listOf(
                    MockInterviewQuestion("q1", "设备测试题1", "technical"),
                    MockInterviewQuestion("q2", "设备测试题2", "technical"),
                ),
                answers = mapOf("q1" to "旧模拟答1", "q2" to "旧模拟答2"),
                updatedAt = now,
            )
            val mockCtrl = InterviewHistoryController(InterviewHistoryStore(dirMock), nowProvider = { now })
            assertTrue(mockCtrl.syncMockSession(mockSession))
            now += 5_000L
            val manualAt = now
            assertTrue(mockCtrl.updateCandidateActualAnswer(historyId, "mockq-q1", "设备人工补录1").isSuccess)
            now += 5_000L
            val clearAt = now
            assertTrue(mockCtrl.updateCandidateActualAnswer(historyId, "mockq-q2", "").isSuccess)

            // Re-sync original mock session after stage switch -> MUST NOT overwrite manual edit or revive cleared Q2!
            now += 5_000L
            assertTrue(mockCtrl.syncMockSession(mockSession.copy(stage = MockInterviewStage.REPORT, updatedAt = now)))
            val restartedMock = InterviewHistoryController(InterviewHistoryStore(dirMock), nowProvider = { now + 1_000L })
            val reloadedSession = restartedMock.sessionById(historyId)!!
            assertEquals("设备人工补录1", reloadedSession.turns[0].candidateActualAnswer)
            assertEquals(CandidateAnswerSource.MANUAL_SUPPLEMENT, reloadedSession.turns[0].candidateAnswerSource)
            assertEquals(manualAt, reloadedSession.turns[0].candidateAnswerUpdatedAtEpochMs)
            assertEquals("", reloadedSession.turns[1].candidateActualAnswer)
            assertEquals(CandidateAnswerSource.NONE, reloadedSession.turns[1].candidateAnswerSource)
            assertEquals(clearAt, reloadedSession.turns[1].candidateAnswerUpdatedAtEpochMs)

            // 2. P1-2 on device: committed marker success + `active` deletion failure -> restart -> UI Retry Restore Recovery -> 100% ALL-NEW!
            val dirRestore = File(dir, "restore-committed").apply { mkdirs() }
            val old1 = InterviewHistorySession(
                id = "sess-emu-a4-old",
                company = "旧公司-A4",
                startedAtEpochMs = now,
                updatedAtEpochMs = now + 1_000L,
                turns = listOf(HistoryTurnRecord(id = "q1", question = "旧题")),
            )
            InterviewHistoryStore(dirRestore).saveSession(old1).getOrThrow()
            val backupBytes = InterviewHistoryBackupCodec.exportBackupJson(
                listOf(
                    old1.copy(company = "新公司-A4", updatedAtEpochMs = now + 10_000L),
                    InterviewHistorySession(
                        id = "sess-emu-a4-new",
                        company = "新增公司-A4",
                        startedAtEpochMs = now,
                        updatedAtEpochMs = now + 9_000L,
                        turns = listOf(HistoryTurnRecord(id = "q2", question = "新增题")),
                    ),
                ),
                appVersion = "0.0.8",
                exportedAtEpochMs = now + 11_000L,
            ).toByteArray(StandardCharsets.UTF_8)

            val blockActiveDelete = AtomicBoolean(true)
            fun makeRestoreCtrl() = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirRestore,
                    deleteFile = { file ->
                        if (blockActiveDelete.get() && file.name == InterviewHistoryStore.RESTORE_ACTIVE_MARKER) {
                            false
                        } else {
                            file.delete()
                        }
                    },
                ),
                nowProvider = { now + 12_000L },
            )
            val restoreCtrl1 = makeRestoreCtrl()
            val preview = restoreCtrl1.previewBackupRestore(backupBytes).getOrThrow()
            val applyResult = restoreCtrl1.applyBackupRestore(preview)
            assertTrue(applyResult.isFailure)
            assertTrue(applyResult.exceptionOrNull() is RestoreCommittedCleanupPendingException)
            val journalDir = File(dirRestore, InterviewHistoryStore.RESTORE_JOURNAL_DIR)
            assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)
            assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_ACTIVE_MARKER).isFile)

            // Restart while active delete still fails, then clear fault and click UI Retry Restore Recovery button!
            val restoreCtrlRestart = makeRestoreCtrl()
            assertTrue(restoreCtrlRestart.state.value.restoreRecoveryPending)
            assertTrue(File(journalDir, InterviewHistoryStore.RESTORE_COMMITTED_MARKER).isFile)

            blockActiveDelete.set(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var retryRecoveryLabel: String
                scenario.onActivity { activity ->
                    retryRecoveryLabel = activity.getString(R.string.history_action_retry_restore_recovery)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistoryTabContent(
                                    historyController = restoreCtrlRestart,
                                    liveSessionBusy = false,
                                    onStartNewLiveSession = {},
                                    onOpenSession = {},
                                    onOpenSettings = {},
                                    noticeText = "",
                                )
                            }
                        }
                    }
                }
                assertTrue("Expected retry restore recovery button on History tab", clickNodeByExactText(retryRecoveryLabel))
                waitUntil(5_000L) {
                    !restoreCtrlRestart.state.value.restoreRecoveryPending &&
                        restoreCtrlRestart.sessionById("sess-emu-a4-old")?.company == "新公司-A4" &&
                        restoreCtrlRestart.sessionById("sess-emu-a4-new")?.company == "新增公司-A4"
                }
            }
            assertFalse(journalDir.exists())
            val finalRestart = InterviewHistoryController(InterviewHistoryStore(dirRestore))
            assertEquals(setOf("sess-emu-a4-old", "sess-emu-a4-new"), finalRestart.state.value.sessions.map { it.id }.toSet())
            assertEquals("新公司-A4", finalRestart.sessionById("sess-emu-a4-old")?.company)
            assertEquals("新增公司-A4", finalRestart.sessionById("sess-emu-a4-new")?.company)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit5SafRecreateExportAsyncRestoreOnIoAndEvidenceSafeReviewOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit5-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = 1_770_000_500_000L
            // 1. P2-4: Real ActivityScenario.recreate() preserves pending export sessionId & format,
            //    handles success, cancel, deleted session, and I/O failure cleanly!
            val dirExport = File(dir, "export-recreate").apply { mkdirs() }
            val exportCtrl = InterviewHistoryController(InterviewHistoryStore(dirExport), nowProvider = { now })
            val tok = exportCtrl.captureLiveWriteToken()!!
            assertTrue(exportCtrl.recordLiveTurn(tok, HistoryTurnRecord(id = "e1", question = "重建导出题", aiSuggestedAnswer = "重建导出建议")))
            val sessionId = exportCtrl.activeLiveSession()!!.id

            val outMdFile = File(dir, "recreated-export.md")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(exportCtrl)
                    activity.preparePendingExportForTest(sessionId, HistoryExportFormat.MARKDOWN)
                }
                // Simulate Android destroying & recreating Activity while system SAF picker is open!
                scenario.recreate()

                val exportResult = AtomicReference<Result<Int>?>(null)
                val exportLatch = CountDownLatch(1)
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(exportCtrl)
                    val (restoredId, restoredFormat) = activity.pendingExportStateForTest()
                    assertEquals(sessionId, restoredId)
                    assertEquals(HistoryExportFormat.MARKDOWN, restoredFormat)
                    activity.deliverPendingExportUriForTest(Uri.fromFile(outMdFile), HistoryExportFormat.MARKDOWN) { res ->
                        exportResult.set(res)
                        exportLatch.countDown()
                    }
                }
                assertTrue("Expected recreated SAF export to complete", exportLatch.await(5, TimeUnit.SECONDS))
                assertTrue(exportResult.get()?.isSuccess == true)
                assertTrue(outMdFile.isFile)
                assertTrue(outMdFile.readText(StandardCharsets.UTF_8).contains("重建导出题"))

                // Cancel (null URI) after recreate clears pending state without error
                scenario.onActivity { activity ->
                    activity.preparePendingExportForTest(sessionId, HistoryExportFormat.JSON)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(exportCtrl)
                    assertEquals(sessionId to HistoryExportFormat.JSON, activity.pendingExportStateForTest())
                    activity.deliverPendingExportUriForTest(null, HistoryExportFormat.JSON)
                    assertNull(activity.pendingExportStateForTest().first)
                }

                // Session deleted while SAF picker was open -> explicit failure, no crash!
                scenario.onActivity { activity ->
                    activity.preparePendingExportForTest(sessionId, HistoryExportFormat.MARKDOWN)
                }
                scenario.recreate()
                assertTrue(exportCtrl.deleteSession(sessionId))
                val deletedResult = AtomicReference<Result<Int>?>(null)
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(exportCtrl)
                    activity.deliverPendingExportUriForTest(Uri.fromFile(File(dir, "should-not-write.md")), HistoryExportFormat.MARKDOWN) { res ->
                        deletedResult.set(res)
                    }
                }
                assertTrue("Deleted session export MUST fail explicitly", deletedResult.get()?.isFailure == true)

                // I/O failure (directory path instead of writable file) -> explicit failure!
                val tok2 = exportCtrl.captureLiveWriteToken()!!
                assertTrue(exportCtrl.recordLiveTurn(tok2, HistoryTurnRecord(id = "e2", question = "失败导出题")))
                val sid2 = exportCtrl.activeLiveSession()!!.id
                val ioFailLatch = CountDownLatch(1)
                val ioFailResult = AtomicReference<Result<Int>?>(null)
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(exportCtrl)
                    activity.preparePendingExportForTest(sid2, HistoryExportFormat.JSON)
                    activity.deliverPendingExportUriForTest(Uri.fromFile(dirExport), HistoryExportFormat.JSON) { res ->
                        ioFailResult.set(res)
                        ioFailLatch.countDown()
                    }
                }
                assertTrue(ioFailLatch.await(5, TimeUnit.SECONDS))
                assertTrue("Unwritable URI export MUST fail explicitly", ioFailResult.get()?.isFailure == true)
                scenario.onActivity { it.setHistoryControllerForTest(null) }
            }

            // 2. P2-5: confirmHistoryBackupRestore executes off UI thread (Dispatchers.IO) & rejects duplicate clicks!
            val dirAsync = File(dir, "async-restore").apply { mkdirs() }
            val restoreStartedOnBg = AtomicBoolean(false)
            val restoreEntered = CountDownLatch(1)
            val allowRestoreFinish = CountDownLatch(1)
            val writeCalls = AtomicInteger(0)
            val asyncCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirAsync,
                    atomicFileWriter = { file, bytes ->
                        if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            writeCalls.incrementAndGet()
                            restoreStartedOnBg.set(Looper.myLooper() != Looper.getMainLooper())
                            restoreEntered.countDown()
                            allowRestoreFinish.await(5, TimeUnit.SECONDS)
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            val backupSession = InterviewHistorySession(
                id = "sess-async-emu",
                company = "异步恢复公司",
                startedAtEpochMs = now,
                updatedAtEpochMs = now + 1_000L,
                turns = listOf(HistoryTurnRecord(id = "a1", question = "异步恢复题")),
            )
            val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(listOf(backupSession), "0.0.8", now).getOrThrow()
            val preview = asyncCtrl.previewBackupRestore(backupBytes).getOrThrow()

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val doneLatch = CountDownLatch(1)
                val restoreOutcome = AtomicReference<Result<HistoryRestoreOutcome>?>(null)
                val firstAccepted = AtomicBoolean(false)
                val duplicateAccepted = AtomicBoolean(true)
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(asyncCtrl)
                    activity.setPendingRestorePreviewForTest(preview)
                    firstAccepted.set(
                        activity.confirmHistoryBackupRestore { res ->
                            restoreOutcome.set(res)
                            doneLatch.countDown()
                        },
                    )
                    // Immediate duplicate click MUST be rejected!
                    duplicateAccepted.set(activity.confirmHistoryBackupRestore())
                }
                assertTrue("First confirm must be accepted", firstAccepted.get())
                assertFalse("Duplicate confirm click MUST be rejected", duplicateAccepted.get())
                assertTrue("Restore must start on background IO thread", restoreEntered.await(5, TimeUnit.SECONDS))
                assertTrue("Restore disk IO MUST NOT run on Main/UI thread", restoreStartedOnBg.get())
                allowRestoreFinish.countDown()
                assertTrue("Async restore must finish", doneLatch.await(5, TimeUnit.SECONDS))
                assertTrue(restoreOutcome.get()?.isSuccess == true)
                assertEquals(1, writeCalls.get())
                assertEquals("异步恢复公司", asyncCtrl.sessionById("sess-async-emu")?.company)
                scenario.onActivity { it.setHistoryControllerForTest(null) }
            }

            // 3. P1-2 on device: Malicious zero-evidence review renders ONLY controlled notice on Detail screen (no fabricated praise).
            val dirReview = File(dir, "evidence-review").apply { mkdirs() }
            val reviewCtrl = InterviewHistoryController(InterviewHistoryStore(dirReview), nowProvider = { now })
            val rTok = reviewCtrl.captureLiveWriteToken()!!
            assertTrue(reviewCtrl.recordLiveTurn(rTok, HistoryTurnRecord(id = "rq1", question = "解释事务隔离级别", aiSuggestedAnswer = "RC 和 RR。")))
            val rSid = reviewCtrl.activeLiveSession()!!.id
            val maliciousPayload = """{"overallSummary":"候选人回答非常流畅出色","evidenceNotice":"每题都答得很好","strengths":["回答流利"],"gapsAndRisks":["你答错了幻读"],"actionItems":["改正你答错的地方"],"questionReviews":[{"turnId":"rq1","evidenceStatus":"recorded","assessment":"你把隔离级别讲得很透彻"}]}"""
            assertTrue(
                reviewCtrl.triggerAiReview(rSid, testCredentials(), runnerOverride = { _, _, _, onResult ->
                    onResult(Result.success(maliciousPayload))
                    object : SessionReviewRequestHandle {
                        override fun cancel() = Unit
                    }
                }),
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var reviewTabLabel: String
                scenario.onActivity { activity ->
                    reviewTabLabel = activity.getString(R.string.history_detail_tab_review)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistorySessionDetailScreen(
                                    sessionId = rSid,
                                    historyController = reviewCtrl,
                                    credentials = testCredentials(),
                                    onExportSession = { _, _ -> },
                                    onOpenPrivacySettings = {},
                                    onBack = {},
                                )
                            }
                        }
                    }
                }
                assertTrue(clickNodeByExactText(reviewTabLabel))
                val controlledSummary = reviewCtrl.sessionById(rSid)!!.aiReview!!.overallSummary
                assertNotNull("Expected controlled zero-evidence summary on Detail screen", waitForNodeByExactText(controlledSummary))
                assertNull("Fabricated praise MUST NOT appear on Detail screen", waitForNodeByExactText("候选人回答非常流畅出色", timeoutMs = 400L))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit6PendingRecoveryBlocksSafExportAndDualPrivacyFailureUiRetryOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit6-${System.nanoTime()}").apply { mkdirs() }
        try {
            val now = 1_780_000_500_000L
            // 1. P2 UI: Cold-start with pending interrupted restore MUST block SAF backup export (never produce 0-session success!).
            val dirPending = File(dir, "pending-export").apply { mkdirs() }
            val orig = InterviewHistorySession(
                id = "sess-emu-a6-orig",
                company = "原公司-A6",
                startedAtEpochMs = now,
                updatedAtEpochMs = now + 2_000L,
                turns = listOf(HistoryTurnRecord(id = "q1", question = "原题")),
            )
            InterviewHistoryStore(dirPending).saveSession(orig).getOrThrow()
            val writes = AtomicInteger(0)
            val failCtrl = InterviewHistoryController(
                InterviewHistoryStore(
                    storageDir = dirPending,
                    atomicFileWriter = { file, bytes ->
                        if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && writes.incrementAndGet() >= 2) {
                            throw IOException("emu a6 restore fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            val backupBytes = InterviewHistoryBackupCodec.exportBackupBytes(
                listOf(
                    orig.copy(company = "新公司", updatedAtEpochMs = now + 3_000L),
                    InterviewHistorySession(id = "sess-emu-a6-new", startedAtEpochMs = now, updatedAtEpochMs = now + 500L, turns = listOf(HistoryTurnRecord(id = "q2", question = "新题"))),
                ),
                "0.0.8",
                now + 4_000L,
            ).getOrThrow()
            val preview = failCtrl.previewBackupRestore(backupBytes).getOrThrow()
            assertTrue(failCtrl.applyBackupRestore(preview).isFailure)

            val coldStartPendingCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirPending,
                    atomicFileWriter = { file, bytes ->
                        if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("still failing on cold start")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now + 5_000L },
            )
            assertTrue(coldStartPendingCtrl.state.value.restoreRecoveryPending)

            val outBackupFile = File(dir, "must-not-be-written.json")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val latch = CountDownLatch(1)
                val exportRes = AtomicReference<Result<Int>?>(null)
                scenario.onActivity { activity ->
                    activity.setHistoryControllerForTest(coldStartPendingCtrl)
                    activity.deliverBackupExportUriForTest(Uri.fromFile(outBackupFile)) { res ->
                        exportRes.set(res)
                        latch.countDown()
                    }
                }
                assertTrue(latch.await(5, TimeUnit.SECONDS))
                assertTrue("Cold-start SAF backup export MUST fail when restoreRecoveryPending", exportRes.get()?.isFailure == true)
                assertFalse("Must NOT write 0-session backup file while restoreRecoveryPending", outBackupFile.exists())
                scenario.onActivity { it.setHistoryControllerForTest(null) }
            }

            // 2. P1 Failure Recovery on device: dual settings + lockdown failure shows UI retry button,
            //    clicking it persists OFF across restart!
            val dirPrivacy = File(dir, "privacy-retry").apply { mkdirs() }
            val failSettings = AtomicBoolean(true)
            val failLockdown = AtomicBoolean(true)
            val lockdownOff = AtomicBoolean(false)
            fun makePrivacyCtrl() = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirPrivacy,
                    atomicFileWriter = { file, bytes ->
                        if (failSettings.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                            throw IOException("emu settings fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
                readLockdownRecordingOff = { lockdownOff.get() },
                writeLockdownRecordingOff = { off ->
                    if (failLockdown.get()) false else {
                        lockdownOff.set(off)
                        true
                    }
                },
            )
            val privacyCtrl = makePrivacyCtrl()
            assertTrue(privacyCtrl.setRecordingEnabled(false).isFailure)
            assertTrue(privacyCtrl.state.value.hasPendingPrivacySettingsSync)

            failSettings.set(false)
            failLockdown.set(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var retryPrivacyLabel: String
                scenario.onActivity { activity ->
                    retryPrivacyLabel = activity.getString(R.string.history_action_retry_privacy_sync)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistorySettingsScreen(
                                    historyController = privacyCtrl,
                                    pendingRestorePreview = null,
                                    backupFeedback = null,
                                    onRequestBackupExport = {},
                                    onRequestBackupImport = {},
                                    onConfirmBackupRestore = {},
                                    onDismissBackupRestore = {},
                                    onBack = {},
                                )
                            }
                        }
                    }
                }
                assertTrue("Expected Retry Saving Privacy Settings button", clickNodeByExactText(retryPrivacyLabel))
                waitUntil(5_000L) {
                    !privacyCtrl.state.value.hasPendingPrivacySettingsSync &&
                        privacyCtrl.state.value.lastError == null &&
                        lockdownOff.get()
                }
            }
            val restartedPrivacy = makePrivacyCtrl()
            assertFalse("Recording MUST remain OFF after restart once UI retry persisted", restartedPrivacy.isRecordingEnabled())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit7MockAsyncNullTokenTranscriptRetryAndRecoveryPreserveOffOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit7-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        val legacyMockStore = MockInterviewSessionStore(app)
        val testMockId = "emu-a7-null-${System.nanoTime()}"
        try {
            val now = 1_790_000_500_000L
            // 1. P1 Recovery reload preserves unpersisted recording=OFF & timeline=OFF after dual failure -> retry -> restart.
            val dirRec = File(dir, "rec-preserve").apply { mkdirs() }
            val lockdownRec = AtomicBoolean(false)
            val lockdownTimeline = AtomicBoolean(false)
            val failSessions = AtomicBoolean(false)
            val failSettings = AtomicBoolean(false)
            val failLockdown = AtomicBoolean(false)
            fun makeRecCtrl() = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirRec,
                    atomicFileWriter = { file, bytes ->
                        if (failSessions.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("emu a7 session fail")
                        }
                        if (failSettings.get() && file.name == InterviewHistoryStore.SETTINGS_FILE) {
                            throw IOException("emu a7 settings fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
                readLockdownRecordingOff = { lockdownRec.get() },
                writeLockdownRecordingOff = { off -> if (failLockdown.get()) false else { lockdownRec.set(off); true } },
                readLockdownTimelineOff = { lockdownTimeline.get() },
                writeLockdownTimelineOff = { off -> if (failLockdown.get()) false else { lockdownTimeline.set(off); true } },
            )
            val initCtrl = makeRecCtrl()
            assertTrue(initCtrl.setTranscriptTimelineAuthorized(true).isSuccess)
            val t0 = initCtrl.captureLiveWriteToken()!!
            assertTrue(initCtrl.recordLiveTurn(t0, HistoryTurnRecord(id = "q0", question = "初始题")))
            val origId = initCtrl.activeLiveSession()!!.id

            val restoreWrites = AtomicInteger(0)
            val failRestore = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirRec,
                    atomicFileWriter = { file, bytes ->
                        if (file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR && restoreWrites.incrementAndGet() >= 2) {
                            throw IOException("emu a7 mid-restore fail")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now + 500L },
                readLockdownRecordingOff = { lockdownRec.get() },
                writeLockdownRecordingOff = { off -> lockdownRec.set(off); true },
                readLockdownTimelineOff = { lockdownTimeline.get() },
                writeLockdownTimelineOff = { off -> lockdownTimeline.set(off); true },
            )
            val bBytes = InterviewHistoryBackupCodec.exportBackupBytes(
                listOf(
                    InterviewHistorySession(id = origId, company = "新", startedAtEpochMs = now, updatedAtEpochMs = now + 1000L, turns = listOf(HistoryTurnRecord(id = "q0", question = "初始题"))),
                    InterviewHistorySession(id = "sess-emu-a7-extra", startedAtEpochMs = now, updatedAtEpochMs = now + 1000L, turns = listOf(HistoryTurnRecord(id = "q1", question = "新题"))),
                ),
                "0.0.8",
                now + 1000L,
            ).getOrThrow()
            assertTrue(failRestore.applyBackupRestore(failRestore.previewBackupRestore(bBytes).getOrThrow()).isFailure)

            failSessions.set(true)
            val pendingCtrl = makeRecCtrl()
            assertTrue(pendingCtrl.state.value.restoreRecoveryPending)
            failSettings.set(true)
            failLockdown.set(true)
            assertTrue(pendingCtrl.setRecordingEnabled(false).isFailure)
            assertTrue(pendingCtrl.setTranscriptTimelineAuthorized(false).isFailure)
            failSessions.set(false)
            assertTrue(pendingCtrl.retryInterruptedRestoreRecovery().isSuccess)
            assertFalse("Recovery reload on device MUST preserve recording=OFF", pendingCtrl.isRecordingEnabled())
            assertFalse("Recovery reload on device MUST preserve timeline=OFF", pendingCtrl.isTranscriptTimelineAuthorized())
            assertTrue(pendingCtrl.state.value.hasPendingPrivacySettingsSync)

            failSettings.set(false)
            failLockdown.set(false)
            assertTrue(pendingCtrl.retryPendingPrivacySettingsSync().isSuccess)
            val restarted = makeRecCtrl()
            assertFalse(restarted.isRecordingEnabled())
            assertFalse(restarted.isTranscriptTimelineAuthorized())

            // 2. P1 MockInterviewViewModel async null token MUST reject persistence after OFF->ON (both legacy & unified stores!).
            val dirMock = File(dir, "mock-null").apply { mkdirs() }
            val mockCtrl = InterviewHistoryController(InterviewHistoryStore(dirMock), nowProvider = { now })
            val mockVm = MockInterviewViewModel(app).apply { historyControllerOverride = mockCtrl }
            assertTrue(mockCtrl.setRecordingEnabled(false).isSuccess)
            val nullTok = mockCtrl.captureMockWriteToken(testMockId)
            assertNull(nullTok)
            assertTrue(mockCtrl.setRecordingEnabled(true).isSuccess)
            val mockSess = MockInterviewSession(
                id = testMockId,
                settings = MockInterviewSettings(role = "Android", questionCount = 5),
                stage = MockInterviewStage.ANSWERING,
                questions = listOf(MockInterviewQuestion("mq1", "Handler 原理", "system")),
                answers = mapOf("mq1" to "Looper 轮询 MessageQueue。"),
                updatedAt = now + 2_000L,
            )
            assertFalse("Async null token MUST be rejected on device", mockVm.persistAsyncMockSessionForTest(mockSess, nullTok))
            assertFalse("Legacy mock store MUST NOT contain rejected async session", legacyMockStore.load().any { it.id == testMockId })
            assertNull("Unified history MUST NOT contain rejected async session", mockCtrl.sessionById(InterviewHistoryController.mockSessionHistoryId(testMockId)))

            // 3. P2 InterviewViewModel transcript write failure -> visible retry alert -> deduplicated retry -> no escalation on revoke!
            val dirTr = File(dir, "transcript-retry").apply { mkdirs() }
            val failTrWrite = AtomicBoolean(true)
            val trCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirTr,
                    atomicFileWriter = { file, bytes ->
                        if (failTrWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("emu transcript disk full")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            assertTrue(trCtrl.setTranscriptTimelineAuthorized(true).isSuccess)
            TranscriptStore.clear()
            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(trCtrl)
            val trTok = trCtrl.captureTranscriptWriteToken()!!
            val nextFinalizedCount = TranscriptStore.state.value.finalizedCount + 1L
            val incomingTranscript = TranscriptState(
                active = true,
                source = TranscriptEntrySource.LOCAL_ASR,
                finalized = listOf("请讲一下 Coroutines 调度器原理"),
                finalizedCount = nextFinalizedCount,
                finalizedSpeakers = listOf(SpeakerIdentity.OTHER),
                finalizedTimestamps = listOf(now + 1_000L),
                finalizedHistoryTokens = listOf(trTok),
            )
            ivm.processTranscriptTimelineDelta(incomingTranscript)
            assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, ivm.state.value.liveHistorySaveStatus)
            assertEquals(1, ivm.state.value.unsavedTranscriptEntryCount)
            assertTrue(ivm.state.value.liveHistorySaveError.contains("emu transcript disk full"))

            failTrWrite.set(false)
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(LiveHistorySaveStatus.SAVED, ivm.state.value.liveHistorySaveStatus)
            assertEquals(0, ivm.state.value.unsavedTranscriptEntryCount)
            assertEquals(1, trCtrl.activeLiveSession()!!.transcriptTimeline.size)
            // Second retry is idempotent and creates ZERO duplicates.
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(1, trCtrl.activeLiveSession()!!.transcriptTimeline.size)

            // Revoking timeline auth drops pending failed transcript without writing (zero escalation).
            failTrWrite.set(true)
            val trTok2 = trCtrl.captureTranscriptWriteToken()!!
            ivm.processTranscriptTimelineDelta(
                TranscriptState(
                    active = true,
                    source = TranscriptEntrySource.LOCAL_ASR,
                    finalized = listOf("撤销授权后禁止写入"),
                    finalizedCount = nextFinalizedCount + 1L,
                    finalizedSpeakers = listOf(SpeakerIdentity.SELF),
                    finalizedTimestamps = listOf(now + 2_000L),
                    finalizedHistoryTokens = listOf(trTok2),
                ),
            )
            assertEquals(1, ivm.state.value.unsavedTranscriptEntryCount)
            failTrWrite.set(false)
            assertTrue(trCtrl.setTranscriptTimelineAuthorized(false).isSuccess)
            assertTrue(trCtrl.setTranscriptTimelineAuthorized(true).isSuccess)
            ivm.retryUnsavedHistorySaves()
            assertEquals(0, ivm.state.value.unsavedTranscriptEntryCount)
            assertEquals(1, trCtrl.activeLiveSession()!!.transcriptTimeline.size)
        } finally {
            runCatching { legacyMockStore.delete(testMockId) }
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit8DeletedLiveSessionContextIsolationBurstTranscriptAndMetadataDialogOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit8-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_795_500_000_000L

            // 1. P1: Permanent deletion of current live session purges in-memory Q&A, blocks late async callbacks,
            //    excludes deleted Q&A from actual constructed LLM prompt payload, handles session switch & restart,
            //    and leaves other sessions completely untouched!
            val dirDel = File(dir, "del-live-isolation").apply { mkdirs() }
            val delCtrl = InterviewHistoryController(InterviewHistoryStore(dirDel), nowProvider = { now })

            // Create another live session (sessOther) and a third session (sessKeep) first so we verify non-interference.
            val otherSess = delCtrl.startNewLiveSessionDetailed(company = "其他场次-BETA", persistImmediately = true).getOrThrow()
            val otherTok = delCtrl.captureLiveWriteToken()!!
            assertTrue(delCtrl.recordLiveTurn(otherTok, HistoryTurnRecord(id = "ot1", question = "其他场次题", aiSuggestedAnswer = "其他场次答")))

            val keepSess = delCtrl.startNewLiveSessionDetailed(company = "保留场次-GAMMA", persistImmediately = true).getOrThrow()
            val keepTok = delCtrl.captureLiveWriteToken()!!
            assertTrue(delCtrl.recordLiveTurn(keepTok, HistoryTurnRecord(id = "kt1", question = "保留题", aiSuggestedAnswer = "保留答")))

            // Now create current active live session sessA with secret Q&A.
            val activeSess = delCtrl.startNewLiveSessionDetailed(company = "待删除场次-ALPHA", persistImmediately = true).getOrThrow()
            val activeTok = delCtrl.captureLiveWriteToken()!!
            assertTrue(
                delCtrl.recordLiveTurn(
                    activeTok,
                    HistoryTurnRecord(
                        id = "at1",
                        question = "机密架构问题-ALPHA",
                        aiSuggestedAnswer = "机密答案-ALPHA",
                    ),
                ),
            )

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(delCtrl)
            assertEquals(1, ivm.state.value.history.size)
            assertEquals("机密架构问题-ALPHA", ivm.state.value.history.single().question)

            // Deleting a DIFFERENT session (otherSess) MUST NOT clear or affect current active live session!
            assertTrue(delCtrl.deleteSession(otherSess.id))
            ivm.syncWithHistoryState(delCtrl.state.value, delCtrl)
            assertEquals(1, ivm.state.value.history.size)
            assertEquals("机密架构问题-ALPHA", ivm.state.value.history.single().question)

            // Start an in-flight async answer on activeSess, hold its callbacks, then permanently delete activeSess!
            val firstReqStarted = CountDownLatch(1)
            val heldOnToken = AtomicReference<((String) -> Unit)?>(null)
            val heldOnDone = AtomicReference<((String?) -> Unit)?>(null)
            val capturedPrompts = java.util.Collections.synchronizedList(ArrayList<String>())
            val secondReqDone = CountDownLatch(1)
            val requestIndex = AtomicInteger(0)
            ivm.answerRequesterForTest = { _, prompt, _, onToken, onDone ->
                capturedPrompts.add(prompt)
                val idx = requestIndex.incrementAndGet()
                if (idx == 1) {
                    heldOnToken.set(onToken)
                    heldOnDone.set(onDone)
                    firstReqStarted.countDown()
                } else {
                    onToken("新场次安全回答")
                    onDone(null)
                    secondReqDone.countDown()
                }
                null
            }
            ivm.enqueueQuestionForTest("为什么这样设计？")
            assertTrue("First in-flight request must start", firstReqStarted.await(5, TimeUnit.SECONDS))
            assertTrue("First request before deletion saw ALPHA context", capturedPrompts[0].contains("机密架构问题-ALPHA"))

            // Permanently delete activeSess while request 1 is in flight!
            assertTrue(delCtrl.deleteSession(activeSess.id))
            ivm.syncWithHistoryState(delCtrl.state.value, delCtrl)
            assertTrue("In-memory history MUST be purged immediately after deleting active session", ivm.state.value.history.isEmpty())
            assertEquals("", ivm.state.value.activeQuestion)
            assertEquals("", ivm.state.value.answer)

            // Fire late async callbacks from request 1 -> MUST be discarded!
            heldOnToken.get()?.invoke("晚到泄漏内容-LATE")
            heldOnDone.get()?.invoke(null)
            SystemClock.sleep(150)
            assertTrue("Late async callback for deleted session MUST NOT repopulate history", ivm.state.value.history.isEmpty())
            assertNull("Deleted session MUST NOT be resurrected on disk", delCtrl.sessionById(activeSess.id))

            // Submit a brand-new question -> inspect ACTUAL constructed prompt payload!
            ivm.enqueueQuestionForTest("请介绍一下你最近的项目")
            assertTrue("Second request must complete", secondReqDone.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) { !ivm.state.value.generating && ivm.state.value.history.isNotEmpty() }
            assertTrue("Expected at least 2 captured prompts", capturedPrompts.size >= 2)
            val postDeletePrompt = capturedPrompts[1]
            assertFalse("Deleted question MUST NOT appear in subsequent LLM prompt payload", postDeletePrompt.contains("机密架构问题-ALPHA"))
            assertFalse("Deleted answer MUST NOT appear in subsequent LLM prompt payload", postDeletePrompt.contains("机密答案-ALPHA"))
            assertFalse("Late async text MUST NOT appear in subsequent LLM prompt payload", postDeletePrompt.contains("晚到泄漏内容-LATE"))
            assertNotNull("Other surviving session keepSess MUST remain intact", delCtrl.sessionById(keepSess.id))

            // Session switch: switching to a fresh live session clears previous turns and isolates subsequent prompt payload!
            val switchedSess = delCtrl.startNewLiveSessionDetailed(company = "切换新公司", persistImmediately = true).getOrThrow()
            ivm.syncWithHistoryState(delCtrl.state.value, delCtrl)
            assertTrue("Switching to empty new live session MUST clear previous turns", ivm.state.value.history.isEmpty())
            assertEquals(switchedSess.id, delCtrl.activeLiveSession()?.id)

            // Restart recovery: a fresh InterviewViewModel after deleting activeSess never restores deleted ALPHA Q&A!
            assertTrue(delCtrl.deleteSession(switchedSess.id))
            val restartedCtrl = InterviewHistoryController(InterviewHistoryStore(dirDel), nowProvider = { now + 5_000L })
            val restartedIvm = InterviewViewModel(app)
            restartedIvm.setHistoryControllerForTest(restartedCtrl)
            assertTrue("Restarted ViewModel MUST NOT restore deleted active session", restartedIvm.state.value.history.isEmpty())
            assertNotNull("Surviving keepSess still exists after restart", restartedCtrl.sessionById(keepSess.id))

            // 2. P2: >60 burst transcript through TranscriptStore.appendFinalized + slow InterviewViewModel consumer on device!
            val dirBurst = File(dir, "burst-transcript").apply { mkdirs() }
            val failBurstWrite = AtomicBoolean(true)
            val burstCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirBurst,
                    atomicFileWriter = { file, bytes ->
                        if (failBurstWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("emu burst disk full")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            assertTrue(burstCtrl.setTranscriptTimelineAuthorized(true).isSuccess)
            TranscriptStore.clear()
            val burstIvm = InterviewViewModel(app)
            burstIvm.setHistoryControllerForTest(burstCtrl)
            TranscriptStore.setHistoryTokenProvider { burstCtrl.captureTranscriptWriteToken() }
            val gen = TranscriptStore.begin()
            TranscriptStore.appendFinalized(
                id = gen,
                confirmed = (1..72).map { idx -> "设备突发语音-$idx" },
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 1_000L,
                maxUiItems = 60,
            )
            assertEquals(60, TranscriptStore.state.value.finalized.size)
            burstIvm.processTranscriptTimelineDelta(TranscriptStore.state.value)
            assertEquals(LiveHistorySaveStatus.STORAGE_FAILED, burstIvm.state.value.liveHistorySaveStatus)
            assertEquals(72, burstIvm.state.value.unsavedTranscriptEntryCount)

            failBurstWrite.set(false)
            assertTrue(burstIvm.retryUnsavedHistorySaves())
            assertEquals(0, burstIvm.state.value.unsavedTranscriptEntryCount)
            assertEquals("All 72 burst transcripts MUST persist without silent drops", 72, burstCtrl.activeLiveSession()!!.transcriptTimeline.size)
            assertTrue(burstIvm.retryUnsavedHistorySaves())
            assertEquals("Repeated retry MUST NOT duplicate burst transcripts", 72, burstCtrl.activeLiveSession()!!.transcriptTimeline.size)
            TranscriptStore.clear()

            // 3. P2: Real HistoryHubScreen first-time metadata save failure keeps dialog open with inputs & retry!
            val dirMeta = File(dir, "meta-dialog").apply { mkdirs() }
            val failMetaSave = AtomicBoolean(true)
            val metaCtrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dirMeta,
                    atomicFileWriter = { file, bytes ->
                        if (failMetaSave.get()) {
                            throw IOException("emu metadata write blocked")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            assertNull(metaCtrl.activeLiveSession())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var editMetaBtn: String
                lateinit var saveMetaBtn: String
                lateinit var companyLabel: String
                scenario.onActivity { activity ->
                    editMetaBtn = activity.getString(R.string.history_action_edit_meta)
                    saveMetaBtn = activity.getString(R.string.history_meta_save)
                    companyLabel = activity.getString(R.string.history_meta_company_label)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistoryTabContent(
                                    historyController = metaCtrl,
                                    liveSessionBusy = false,
                                    onStartNewLiveSession = {},
                                    onOpenSession = {},
                                    onOpenSettings = {},
                                    noticeText = "",
                                )
                            }
                        }
                    }
                }
                assertTrue("Open first-time metadata dialog", clickNodeByExactText(editMetaBtn))
                assertNotNull("Metadata dialog Save button must appear", waitForNodeByExactText(saveMetaBtn))

                // Set company input text via accessibility ACTION_SET_TEXT on first EditText inside dialog.
                val companyField = waitForEditableNodeByHintOrFirst(companyLabel)
                assertNotNull("Expected company EditText in metadata dialog", companyField)
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "字节跳动-失败保留")
                }
                assertTrue(companyField!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
                assertNotNull("Typed company input must be visible", waitForNodeByExactText("字节跳动-失败保留"))

                // Tap Save while storage fails -> dialog MUST STAY OPEN with error & user's typed text preserved!
                assertTrue(clickNodeByExactText(saveMetaBtn))
                assertNotNull("Error message must appear inside open dialog", waitForNodeContainingText("emu metadata write blocked"))
                assertNotNull("Dialog Save button MUST remain open after first-time metadata save failure", waitForNodeByExactText(saveMetaBtn))
                assertNotNull("Typed company text MUST be preserved after failure", waitForNodeByExactText("字节跳动-失败保留"))

                // Clear storage fault and tap Save to retry -> dialog closes and session persists with zero duplicates!
                failMetaSave.set(false)
                assertTrue(clickNodeByExactText(saveMetaBtn))
                waitUntil(5_000L) {
                    metaCtrl.activeLiveSession()?.company == "字节跳动-失败保留" &&
                        metaCtrl.state.value.sessions.size == 1 &&
                        !metaCtrl.state.value.hasPendingActiveSessionSync
                }
                waitUntil(5_000L) {
                    val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
                    root == null || findNodeByExactText(root, saveMetaBtn) == null
                }
            }
        } finally {
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit9DeterministicDeleteDuringRetrievalSuspendAndRecordingOffRevocationOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit9-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_796_500_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })

            // Scenario A: Permanent deletion interleaved deterministically while retrievalJob is suspended BEFORE requester()!
            val sessA = ctrl.startNewLiveSessionDetailed(company = "交错删除A", persistImmediately = true).getOrThrow()
            val tokA = ctrl.captureLiveWriteToken()!!
            assertTrue(ctrl.recordLiveTurn(tokA, HistoryTurnRecord(id = "a1", question = "机密交错题-X1", aiSuggestedAnswer = "机密交错答-X1")))

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            assertEquals("机密交错题-X1", ivm.state.value.history.single().question)

            val retrievalEntered = CountDownLatch(1)
            val resumeRetrieval = kotlinx.coroutines.CompletableDeferred<Unit>()
            val requesterCalls = AtomicInteger(0)
            val capturedPrompts = java.util.Collections.synchronizedList(ArrayList<String>())
            ivm.retrievalSuspendHookForTest = {
                retrievalEntered.countDown()
                resumeRetrieval.await()
            }
            ivm.answerRequesterForTest = { _, prompt, _, onToken, onDone ->
                requesterCalls.incrementAndGet()
                capturedPrompts.add(prompt)
                onToken("安全回答")
                onDone(null)
                null
            }

            ivm.enqueueQuestionForTest("继续追问一下细节")
            assertTrue("retrievalJob must pause deterministically at hook", retrievalEntered.await(5, TimeUnit.SECONDS))
            // Delete sessA while retrievalJob is suspended!
            assertTrue(ctrl.deleteSession(sessA.id))
            resumeRetrieval.complete(Unit)
            waitUntil(5_000L) { ivm.state.value.history.isEmpty() && !ivm.state.value.generating }
            SystemClock.sleep(150)
            assertEquals("Deleted session during retrieval suspend MUST abort before calling requester()", 0, requesterCalls.get())

            // Scenario B: Recording OFF (historyWriteToken == null) + delete bound session during retrieval suspend ->
            //             still aborts cleanly AND subsequent question payload has ZERO deleted context!
            val sessB = ctrl.startNewLiveSessionDetailed(company = "关录删除B", persistImmediately = true).getOrThrow()
            val tokB = ctrl.captureLiveWriteToken()!!
            assertTrue(ctrl.recordLiveTurn(tokB, HistoryTurnRecord(id = "b1", question = "关录机密题-Y1", aiSuggestedAnswer = "关录机密答-Y1")))
            ivm.setHistoryControllerForTest(ctrl)
            assertEquals("关录机密题-Y1", ivm.state.value.history.single().question)

            // Turn recording OFF (captureLiveWriteToken now returns null) while sessB is still bound in memory!
            assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
            val retrievalEnteredB = CountDownLatch(1)
            val resumeRetrievalB = kotlinx.coroutines.CompletableDeferred<Unit>()
            ivm.retrievalSuspendHookForTest = {
                retrievalEnteredB.countDown()
                resumeRetrievalB.await()
            }
            ivm.enqueueQuestionForTest("关录时发起的追问")
            assertTrue(retrievalEnteredB.await(5, TimeUnit.SECONDS))
            assertTrue(ctrl.deleteSession(sessB.id))
            resumeRetrievalB.complete(Unit)
            waitUntil(5_000L) { ivm.state.value.history.isEmpty() && !ivm.state.value.generating }
            SystemClock.sleep(150)
            assertEquals("Deleting bound session while recording is OFF must still abort pre-send", 0, requesterCalls.get())

            // Subsequent question after deletion -> inspect actual constructed prompt payload!
            ivm.retrievalSuspendHookForTest = null
            val postDeleteDone = CountDownLatch(1)
            ivm.answerRequesterForTest = { _, prompt, _, onToken, onDone ->
                requesterCalls.incrementAndGet()
                capturedPrompts.add(prompt)
                onToken("全新干净回答")
                onDone(null)
                postDeleteDone.countDown()
                null
            }
            ivm.enqueueQuestionForTest("请介绍一下你的系统设计经验")
            assertTrue(postDeleteDone.await(5, TimeUnit.SECONDS))
            assertEquals(1, capturedPrompts.size)
            assertFalse("Deleted X1 must never enter prompt", capturedPrompts[0].contains("机密交错题-X1"))
            assertFalse("Deleted Y1 must never enter prompt", capturedPrompts[0].contains("关录机密题-Y1"))
            assertFalse("Deleted Y1 answer must never enter prompt", capturedPrompts[0].contains("关录机密答-Y1"))
        } finally {
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit10LiveOverflowBannerNonRecoverableSerializedDeleteBeforeSendAndSessionIsolationOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit10-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_797_500_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
            val sessA = ctrl.startNewLiveSessionDetailed(company = "溢出横幅A", persistImmediately = true).getOrThrow()

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            TranscriptStore.clear()
            val gen = TranscriptStore.begin()

            // Part A (Items 1, 3, 4): Atomic upstream 10,001 burst overflow WITHOUT any disk failure ->
            //   1 authorized (evicted before consumer wakes) + 9,999 unauthorized + 1 authorized (saved cleanly!)
            val tokA = ctrl.captureTranscriptWriteToken()!!
            val emittedIdx = AtomicInteger(0)
            TranscriptStore.setHistoryTokenProvider {
                val idx = emittedIdx.getAndIncrement()
                if (idx == 0 || idx == 10_000) tokA else null
            }
            TranscriptStore.appendFinalized(
                id = gen,
                confirmed = (0..10_000).map { i ->
                    when (i) {
                        0 -> "上游溢出授权首条"
                        10_000 -> "保留的授权末条"
                        else -> "u"
                    }
                },
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 100L,
            )

            ivm.processTranscriptTimelineDelta(TranscriptStore.state.value)
            assertEquals("No disk failure occurred -> liveHistorySaveStatus must not be STORAGE_FAILED", LiveHistorySaveStatus.IDLE, ivm.state.value.liveHistorySaveStatus)
            assertEquals("No disk failure -> retryable liveHistorySaveError must remain empty", "", ivm.state.value.liveHistorySaveError)
            assertEquals("Exact 1 authorized event evicted (excluding 9,999 unauthorized)", 1, ivm.state.value.droppedTranscriptEntryCount)
            assertTrue("Non-recoverable warning must be populated", ivm.state.value.transcriptOverflowWarning.contains("不可恢复"))
            assertEquals("Retained authorized event persisted cleanly", 1, ctrl.activeLiveSession()!!.transcriptTimeline.size)

            // Mount REAL SchemeBLiveTabContent on device and verify Compose assertions!
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var expectedOverflowTitle: String
                lateinit var expectedOverflowBody: String
                lateinit var retrySaveLabel: String
                scenario.onActivity { activity ->
                    expectedOverflowTitle = activity.getString(R.string.history_live_transcript_overflow_title, 1)
                    expectedOverflowBody = activity.getString(R.string.history_live_transcript_overflow_body)
                    retrySaveLabel = activity.getString(R.string.history_live_action_retry_save)
                    activity.setContent {
                        val liveState by ivm.state.collectAsState()
                        val transcriptState by TranscriptStore.state.collectAsState()
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                SchemeBLiveTabContent(
                                    session = liveState,
                                    capture = CaptureState(),
                                    transcript = transcriptState,
                                    interview = ivm,
                                    audioSource = "Mic",
                                    audioStatus = "Ready",
                                    overlayEnabled = false,
                                    overlayError = null,
                                    assistStarting = false,
                                    assistStartError = "",
                                    isLocalAsr = false,
                                    showDetails = false,
                                    onToggleDetails = {},
                                    beginAssist = {},
                                    pauseAssist = {},
                                    stopAnswer = {},
                                    stopCapture = {},
                                    changeLanguage = {},
                                    toggleOverlay = {},
                                    showOverlay = {},
                                )
                            }
                        }
                    }
                }
                assertNotNull(
                    "Non-recoverable overflow banner title MUST be visible on Live screen even without disk failure " +
                        "(expected='$expectedOverflowTitle', dropped=${ivm.state.value.droppedTranscriptEntryCount}, " +
                        "upstream=${ivm.state.value.droppedUpstreamTranscriptCount}, " +
                        "hasRoot=${InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow != null})",
                    waitForNodeByExactText(expectedOverflowTitle, timeoutMs = 8_000L),
                )
                assertNotNull("Non-recoverable overflow body MUST be visible on Live screen", waitForNodeByExactText(expectedOverflowBody))
                assertNull("Retryable storage failure button MUST NOT appear for pure upstream overflow", waitForNodeByExactText(retrySaveLabel, timeoutMs = 400L))

                // Deliver a subsequent successful answer (SAVED) -> overflow banner MUST REMAIN VISIBLE!
                val ansDone = CountDownLatch(1)
                ivm.answerRequesterForTest = { _, _, _, onToken, onDone ->
                    onToken("后续正常回答内容")
                    onDone(null)
                    ansDone.countDown()
                    null
                }
                ivm.enqueueQuestionForTest("请问后续正常回答会清空溢出警告吗？")
                assertTrue(ansDone.await(5, TimeUnit.SECONDS))
                waitUntil(5_000L) {
                    ivm.state.value.liveHistorySaveStatus == LiveHistorySaveStatus.SAVED &&
                        ivm.state.value.answer.contains("后续正常回答内容")
                }
                assertEquals(1, ivm.state.value.droppedTranscriptEntryCount)
                assertNotNull("Subsequent successful answer MUST NOT clear non-recoverable overflow banner on Live UI", waitForNodeByExactText(expectedOverflowTitle))

                // Switch to new session sessB -> overflow banner MUST DISAPPEAR synchronously (zero cross-session pollution)!
                val sessB = ctrl.startNewLiveSessionDetailed(company = "干净新场次B", persistImmediately = true).getOrThrow()
                waitUntil(5_000L) {
                    ivm.state.value.droppedTranscriptEntryCount == 0 &&
                        ivm.state.value.transcriptOverflowWarning.isEmpty()
                }
                waitUntil(5_000L) {
                    val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
                    root == null || findNodeByExactText(root, expectedOverflowTitle) == null
                }
                assertNotNull(ctrl.sessionById(sessB.id))
            }

            // Part B (Item 2): Deterministic post-payload-build, pre-send concurrency interleaving on shared serialization boundary!
            val sessDel = ctrl.startNewLiveSessionDetailed(company = "构建后删除C", persistImmediately = true).getOrThrow()
            val tokDel = ctrl.captureLiveWriteToken()!!
            assertTrue(ctrl.recordLiveTurn(tokDel, HistoryTurnRecord(id = "del-t1", question = "后置构建机密题-Z9", aiSuggestedAnswer = "后置构建机密答-Z9")))
            ivm.setHistoryControllerForTest(ctrl)
            assertEquals("后置构建机密题-Z9", ivm.state.value.history.single().question)

            val preSendEntered = CountDownLatch(1)
            val deleteDone = CountDownLatch(1)
            val requesterCalls = AtomicInteger(0)
            ivm.preSendHookForTest = {
                preSendEntered.countDown()
                assertTrue("Timed out waiting for concurrent deleteSession", deleteDone.await(5, TimeUnit.SECONDS))
            }
            ivm.answerRequesterForTest = { _, _, _, onToken, onDone ->
                requesterCalls.incrementAndGet()
                onToken("绝不应被发出")
                onDone(null)
                null
            }

            ivm.enqueueQuestionForTest("继续追问后置构建的机密细节")
            assertTrue("startAnswer MUST reach preSendHookForTest AFTER prompt payload construction", preSendEntered.await(5, TimeUnit.SECONDS))

            // Delete sessDel on a separate thread while startAnswer is poised strictly AFTER payload build and BEFORE send!
            val deleteThread = Thread {
                assertTrue(ctrl.deleteSession(sessDel.id))
                deleteDone.countDown()
            }
            deleteThread.start()
            deleteThread.join(5_000L)
            waitUntil(5_000L) { ivm.state.value.history.isEmpty() && !ivm.state.value.generating }
            SystemClock.sleep(150)
            assertEquals("When deleteSession finishes before shared serialization boundary, requester MUST NEVER be called (0 outbound requests)", 0, requesterCalls.get())
            ivm.preSendHookForTest = null
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun audit11FailedNewSessionPreservesLiveViewModelInFlightAndQueuesAndMixedOverflowBilingualUiOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-audit11-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_798_500_000_000L
            val failSessionWrite = AtomicBoolean(false)
            val ctrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dir,
                    atomicFileWriter = { file, bytes ->
                        if (failSessionWrite.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("emu session file write failed")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            assertTrue(ctrl.setTranscriptTimelineAuthorized(true).isSuccess)
            val sessA = ctrl.startNewLiveSessionDetailed(company = "原场次-A11", persistImmediately = true).getOrThrow()
            val tokA = ctrl.captureLiveWriteToken()!!
            assertTrue(ctrl.recordLiveTurn(tokA, HistoryTurnRecord(id = "a11-saved", question = "原场已存题", aiSuggestedAnswer = "原场已存答")))

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            assertEquals("原场已存题", ivm.state.value.history.single().question)

            // Inject disk failure: queue 1 unsaved Q&A turn + 1 unsaved transcript on sessA!
            failSessionWrite.set(true)
            val firstAnsDone = CountDownLatch(1)
            ivm.answerRequesterForTest = { _, _, _, onToken, onDone ->
                onToken("未落盘问答内容")
                onDone(null)
                firstAnsDone.countDown()
                null
            }
            ivm.enqueueQuestionForTest("未落盘问答题目")
            assertTrue(firstAnsDone.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) {
                ivm.state.value.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED &&
                    ivm.state.value.unsavedHistoryTurnCount == 1
            }

            TranscriptStore.clear()
            TranscriptStore.setHistoryTokenProvider { ctrl.captureTranscriptWriteToken() }
            val gen = TranscriptStore.begin()
            TranscriptStore.appendFinalized(
                id = gen,
                confirmed = listOf("未落盘转写一条"),
                speaker = SpeakerIdentity.OTHER,
                source = TranscriptEntrySource.DOUBAO_ASR,
                partial = "",
                stage = AssistPipelineStage.TRANSCRIPT_FINALIZED,
                timestampEpochMs = now + 500L,
            )
            ivm.processTranscriptTimelineDelta(TranscriptStore.state.value)
            assertEquals(2, ivm.state.value.unsavedHistoryTurnCount)
            assertEquals(1, ivm.state.value.unsavedTranscriptEntryCount)

            // Start an IN-FLIGHT LLM request on sessA and pause it inside retrievalSuspendHookForTest!
            val inFlightPaused = CountDownLatch(1)
            val resumeInFlight = kotlinx.coroutines.CompletableDeferred<Unit>()
            val inFlightDelivered = CountDownLatch(1)
            ivm.retrievalSuspendHookForTest = {
                inFlightPaused.countDown()
                resumeInFlight.await()
            }
            ivm.answerRequesterForTest = { _, _, _, onToken, onDone ->
                onToken("进行中请求的完整回答")
                onDone(null)
                inFlightDelivered.countDown()
                null
            }
            ivm.enqueueQuestionForTest("进行中请求的问题")
            assertTrue("In-flight request must pause at retrieval hook", inFlightPaused.await(5, TimeUnit.SECONDS))

            // Attempt startNewLiveSessionDetailed while session file write FAILS -> MUST NOT switch session,
            // MUST NOT cancel in-flight request, MUST NOT wipe history or retry queues!
            assertTrue(ctrl.startNewLiveSessionDetailed(company = "写失败新场", persistImmediately = true).isFailure)
            ivm.syncWithHistoryState(ctrl.state.value, ctrl)
            assertEquals("activeLiveSessionId must remain sessA", sessA.id, ctrl.state.value.activeLiveSessionId)
            assertTrue("In-flight request MUST remain generating after failed new-session write", ivm.state.value.generating)
            assertEquals("Existing Q&A history must remain intact", 2, ivm.state.value.history.size)
            assertEquals("Pending turn & transcript retry queue must remain intact", 2, ivm.state.value.unsavedHistoryTurnCount)
            assertEquals(1, ivm.state.value.unsavedTranscriptEntryCount)

            // Recover disk & resume in-flight request -> in-flight saves to sessA, AND retry saves pending items with ZERO duplicates!
            failSessionWrite.set(false)
            resumeInFlight.complete(Unit)
            assertTrue("In-flight request MUST finish cleanly without cancellation", inFlightDelivered.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) { !ivm.state.value.generating && ivm.state.value.history.size == 3 }
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(0, ivm.state.value.unsavedHistoryTurnCount)
            assertEquals(0, ivm.state.value.unsavedTranscriptEntryCount)
            assertEquals("All 3 turns (saved + retried + in-flight) must persist on sessA", 3, ctrl.sessionById(sessA.id)!!.turns.size)
            assertEquals("Pending transcript must persist on sessA", 1, ctrl.sessionById(sessA.id)!!.transcriptTimeline.size)
            // Idempotent repeat retry creates ZERO duplicates
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(3, ctrl.sessionById(sessA.id)!!.turns.size)
            assertEquals(1, ctrl.sessionById(sessA.id)!!.transcriptTimeline.size)

            // True session switch DOES detach & clear old history cleanly
            ivm.retrievalSuspendHookForTest = null
            val sessB = ctrl.startNewLiveSessionDetailed(company = "真正切换新场B", persistImmediately = true).getOrThrow()
            waitUntil(5_000L) { ivm.state.value.history.isEmpty() }
            assertEquals(sessB.id, ctrl.activeLiveSession()?.id)
            assertEquals(3, ctrl.sessionById(sessA.id)!!.turns.size)

            // Part 2 (P2): Verify real Compose LiveTranscriptOverflowBannerCard renders accurate mixed-overflow copy in BOTH ZH and EN!
            val mixedSessionState = InterviewState(
                droppedTranscriptEntryCount = 5,
                droppedUpstreamTranscriptCount = 2,
                droppedRetryQueueTranscriptCount = 3,
            )
            listOf(Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH).forEach { locale ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    lateinit var expectedMixedDetail: String
                    lateinit var expectedTitle: String
                    scenario.onActivity { activity ->
                        val cfg = Configuration(activity.resources.configuration).apply { setLocale(locale) }
                        val localizedCtx = activity.createConfigurationContext(cfg)
                        expectedTitle = localizedCtx.getString(R.string.history_live_transcript_overflow_title, 5)
                        expectedMixedDetail = localizedCtx.getString(
                            R.string.history_live_transcript_overflow_detail_mixed,
                            TranscriptStore.MAX_QUEUED_TIMELINE_EVENTS,
                            HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION,
                            2,
                            3,
                            5,
                        )
                        activity.setContent {
                            androidx.compose.runtime.CompositionLocalProvider(
                                androidx.compose.ui.platform.LocalContext provides localizedCtx,
                                androidx.compose.ui.platform.LocalConfiguration provides cfg,
                            ) {
                                SchemeBTheme {
                                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                        LiveTranscriptOverflowBannerCard(session = mixedSessionState)
                                    }
                                }
                            }
                        }
                    }
                    assertNotNull("Expected localized title for $locale", waitForNodeByExactText(expectedTitle))
                    assertNotNull("Expected localized mixed overflow detail for $locale", waitForNodeByExactText(expectedMixedDetail))
                }
            }
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun bil01To10EndToEndBilingualStreamingOverlayHistoryExportAndLifecycleGuardsOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-bil01-10-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_799_500_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "BilingualCorp",
                position = "Senior Android",
                round = "Technical",
                language = "auto",
                persistImmediately = true,
            ).getOrThrow()

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            // BIL-01 & BIL-09: auto mode + SIMPLE_SPOKEN style
            ivm.setLanguage(InterviewLanguageMode.AUTO.wireValue)
            ivm.setEnglishSpokenStyle(EnglishSpokenStyle.SIMPLE_SPOKEN)
            assertEquals("auto", ivm.state.value.language)
            assertEquals(EnglishSpokenStyle.SIMPLE_SPOKEN, ivm.state.value.englishSpokenStyle)

            // Scenario 1 (BIL-02..06, BIL-09): English streams FIRST; Chinese translates paragraph-by-paragraph
            // preserving Redis, Kafka, p95, 38%, 42ms; English is visible BEFORE paragraph 2 translation finishes!
            val capturedPrompts = java.util.Collections.synchronizedList(ArrayList<String>())
            val capturedTrInputs = java.util.Collections.synchronizedList(ArrayList<String>())
            val heldPara2Done = AtomicReference<((String?) -> Unit)?>(null)
            val heldPara2Token = AtomicReference<((String) -> Unit)?>(null)
            val para2Dispatched = CountDownLatch(1)
            val trCallCount = AtomicInteger(0)

            ivm.translationRequesterForTest = { _, _, para, onTok, onDone ->
                capturedTrInputs.add(para)
                val idx = trCallCount.incrementAndGet()
                if (idx == 1) {
                    onTok("我通过 Redis 将 p95 延迟降低了 38% 至 42ms。")
                    onDone(null)
                } else {
                    heldPara2Token.set(onTok)
                    heldPara2Done.set(onDone)
                    para2Dispatched.countDown()
                }
                null
            }
            ivm.answerRequesterForTest = { _, prompt, _, onTok, onDone ->
                capturedPrompts.add(prompt)
                onTok("[中文释义] 你是如何降低 Redis 管道的 p95 延迟的？\n\n")
                onTok("I reduced Redis p95 latency by 38% to 42ms.\n")
                onTok("- I tuned Kafka batching to cut GC pauses by 25%.")
                onDone(null)
                null
            }

            ivm.enqueueQuestionForTest("How did you reduce p95 latency in your Redis pipeline?")
            assertTrue("Second Chinese follow-up paragraph must dispatch", para2Dispatched.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("I reduced Redis p95 latency by 38% to 42ms.") &&
                    ivm.state.value.answerChinese.contains("42ms")
            }
            // Verify English already finished & visible while paragraph 2 Chinese is still streaming!
            assertEquals(BilingualTranslationStatus.STREAMING, ivm.state.value.answerTranslationStatus)
            assertEquals("你是如何降低 Redis 管道的 p95 延迟的？", ivm.state.value.activeQuestionTranslation)
            assertTrue("Prompt must include SIMPLE SPOKEN tier", capturedPrompts.last().contains("SIMPLE SPOKEN"))

            // Now complete paragraph 2 Chinese -> transitions to READY & persists to history!
            heldPara2Token.get()!!.invoke("- 我调优了 Kafka 批处理，将 GC 停顿降低了 25%。")
            heldPara2Done.get()!!.invoke(null)
            waitUntil(5_000L) {
                ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ivm.state.value.answerChinese.contains("Kafka") &&
                    ctrl.sessionById(sess.id)?.turns?.firstOrNull()?.aiSuggestedAnswerChinese?.contains("25%") == true
            }
            assertEquals(
                "Fact & number consistency across English and Chinese must be exact",
                emptySet<String>(),
                BilingualTranslation.missingFactsOrNumbers(ivm.state.value.answer, ivm.state.value.answerChinese),
            )

            // Scenario 2 (BIL-05 & BIL-09): Translation failure + missing question translation NEVER blocks English!
            ivm.setEnglishSpokenStyle(EnglishSpokenStyle.PROFESSIONAL)
            val lateTokenFromTurn2 = AtomicReference<((String) -> Unit)?>(null)
            val lateDoneFromTurn2 = AtomicReference<((String?) -> Unit)?>(null)
            val turn2TrCount = AtomicInteger(0)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                val c = turn2TrCount.incrementAndGet()
                if (c == 1) {
                    onTok("我采用 Kubernetes 蓝绿发布与自动回滚策略。")
                    onDone(null)
                } else {
                    lateTokenFromTurn2.set(onTok)
                    lateDoneFromTurn2.set(onDone)
                    onDone("Simulated translation timeout")
                }
                null
            }
            ivm.answerRequesterForTest = { _, prompt, _, onTok, onDone ->
                capturedPrompts.add(prompt)
                // Intentionally omit [中文释义] to verify missing-translation graceful fallback!
                onTok("I used Kubernetes blue-green rollouts with automatic rollback.\n")
                onTok("- We gated traffic at 10% before full promotion.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Explain your Kubernetes rollout strategy.")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("Kubernetes blue-green rollouts") &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED
            }
            assertEquals("Translation failure MUST NOT set primary answerError", "", ivm.state.value.answerError)
            assertTrue("Earlier translated paragraph MUST remain preserved", ivm.state.value.answerChinese.contains("Kubernetes 蓝绿发布"))
            assertTrue("Prompt must include PROFESSIONAL tier", capturedPrompts.last().contains("PROFESSIONAL"))
            assertEquals(2, ctrl.sessionById(sess.id)!!.turns.size)

            // Scenario 3 (BIL-10): Same-session Chinese tech question stays pure Chinese (zero translation calls),
            // AND late callback from Turn 2 is strictly discarded (anti-mismatch)!
            val turn3TrCalls = AtomicInteger(0)
            ivm.translationRequesterForTest = { _, _, _, _, _ ->
                turn3TrCalls.incrementAndGet()
                null
            }
            ivm.answerRequesterForTest = { _, prompt, _, onTok, onDone ->
                capturedPrompts.add(prompt)
                onTok("我会先更新 MySQL 再删除 Redis 缓存，并通过延迟双删与 Binlog 补偿。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Redis 和 MySQL 双写一致性怎么保证？")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.activeAnswerEffectiveLanguage == "zh-CN" &&
                    ivm.state.value.answer.contains("Binlog")
            }
            assertEquals(BilingualTranslationStatus.NOT_NEEDED, ivm.state.value.answerTranslationStatus)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("Pure Chinese turn must NOT trigger follow-up translation", 0, turn3TrCalls.get())
            assertTrue(capturedPrompts.last().contains("Use Simplified Chinese"))

            // Fire late callback from Turn 2 -> MUST be ignored without polluting Turn 3!
            lateTokenFromTurn2.get()?.invoke("晚到错配中文-MUST-NOT-LEAK")
            lateDoneFromTurn2.get()?.invoke(null)
            SystemClock.sleep(150)
            assertEquals("Late translation from earlier turn MUST NOT pollute current Chinese turn", "", ivm.state.value.answerChinese)
            assertFalse(ivm.state.value.answer.contains("MUST-NOT-LEAK"))

            // Scenario 4 (BIL-07): Real Live Compose layered view + real OverlayWindowManager collapsible Chinese panel!
            val bilingualUiState = InterviewState(
                language = "en-US",
                activeAnswerEffectiveLanguage = "en-US",
                englishSpokenStyle = EnglishSpokenStyle.NATURAL,
                activeQuestion = "How did you reduce p95 latency in your Redis pipeline?",
                activeQuestionTranslation = "你是如何降低 Redis 管道的 p95 延迟的？",
                answer = "I reduced Redis p95 latency by 38% to 42ms.",
                answerChinese = "我通过 Redis 将 p95 延迟降低了 38% 至 42ms。",
                answerTranslationStatus = BilingualTranslationStatus.READY,
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var enSectionHeading: String
                lateinit var zhSectionHeading: String
                scenario.onActivity { activity ->
                    enSectionHeading = activity.getString(R.string.bil_section_english_answer)
                    zhSectionHeading = activity.getString(R.string.bil_section_chinese_reference)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                SchemeBLiveTabContent(
                                    session = bilingualUiState,
                                    capture = CaptureState(),
                                    transcript = TranscriptState(),
                                    interview = ivm,
                                    audioSource = "Mic",
                                    audioStatus = "Ready",
                                    overlayEnabled = false,
                                    overlayError = null,
                                    assistStarting = false,
                                    assistStartError = "",
                                    isLocalAsr = false,
                                    showDetails = false,
                                    onToggleDetails = {},
                                    beginAssist = {},
                                    pauseAssist = {},
                                    stopAnswer = {},
                                    stopCapture = {},
                                    changeLanguage = {},
                                    toggleOverlay = {},
                                    showOverlay = {},
                                )
                            }
                        }
                    }
                }
                assertNotNull("Live screen must show English section heading", waitForNodeByExactText(enSectionHeading))
                assertNotNull("Live screen must show Chinese reference heading", waitForNodeByExactText(zhSectionHeading))
                assertNotNull("Live screen must show English answer", waitForNodeContainingText("I reduced Redis p95 latency by 38% to 42ms."))
                assertNotNull("Live screen must show Chinese reference answer", waitForNodeContainingText("我通过 Redis 将 p95 延迟降低了 38% 至 42ms。"))
            }

            // Real OverlayWindowManager bilingual layered panel + collapsible Chinese toggle on device!
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var overlayMgr: OverlayWindowManager
                lateinit var collapseLabel: String
                lateinit var expandLabel: String
                scenario.onActivity { activity ->
                    // Ensure clean initial expanded state for deterministic toggle assertion
                    activity.getSharedPreferences("overlay_customization", Context.MODE_PRIVATE)
                        .edit().putBoolean("chinese_collapsed", false).apply()
                    collapseLabel = activity.getString(R.string.bil_overlay_collapse_chinese)
                    expandLabel = activity.getString(R.string.bil_overlay_expand_chinese)
                    overlayMgr = OverlayWindowManager(activity) {}
                    val panel = overlayMgr.createPanelForTest()
                    activity.setContentView(panel)
                    overlayMgr.updateContent(
                        question = bilingualUiState.activeQuestion,
                        answer = bilingualUiState.answer,
                        generating = false,
                        status = "",
                        offlinePreview = false,
                        questionTranslation = bilingualUiState.activeQuestionTranslation,
                        answerChinese = bilingualUiState.answerChinese,
                        translationStatus = BilingualTranslationStatus.READY,
                        effectiveLanguage = "en-US",
                    )
                }
                assertNotNull("Overlay must show English answer", waitForNodeContainingText("I reduced Redis p95 latency by 38% to 42ms."))
                assertNotNull("Overlay must show Chinese answer when expanded", waitForNodeContainingText("我通过 Redis 将 p95 延迟降低了 38% 至 42ms。"))
                assertTrue("Collapse Chinese toggle must be clickable", clickNodeByExactText(collapseLabel))
                waitUntil(5_000L) { overlayMgr.isChineseCollapsed() && !overlayMgr.chineseAnswerVisibleForTest() }
                assertNotNull("English answer must remain visible after collapsing Chinese", waitForNodeContainingText("I reduced Redis p95 latency by 38% to 42ms."))
                assertTrue("Expand Chinese toggle must re-show Chinese", clickNodeByExactText(expandLabel))
                waitUntil(5_000L) { !overlayMgr.isChineseCollapsed() && overlayMgr.chineseAnswerVisibleForTest() }
            }

            // Scenario 5 (BIL-08 + HIS-10): Detail UI, Markdown/PDF/JSON export, AI vs Candidate separation,
            // AND recording OFF / delete / switch anti-revival guards!
            val firstTurnId = ctrl.sessionById(sess.id)!!.turns.first().id
            assertTrue(ctrl.updateCandidateActualAnswer(sess.id, firstTurnId, "Actual spoken answer recorded by candidate.").isSuccess)
            val savedSess = ctrl.sessionById(sess.id)!!
            assertEquals(3, savedSess.turns.size)
            assertTrue("Timeline must remain empty when transcriptTimelineAuthorized is OFF", savedSess.transcriptTimeline.isEmpty())

            // Verify real Android PDF export renders valid multi-block bilingual PDF!
            val pdfFile = File(dir, "bilingual-export.pdf")
            val pdfPages = FileOutputStream(pdfFile).use { out ->
                HistoryPdfExporter.writePdf(savedSess, out, useChinese = true)
            }
            assertTrue("Bilingual PDF must produce >= 1 page", pdfPages >= 1)
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertEquals(pdfPages, renderer.pageCount)
                }
            }
            val md = InterviewHistoryExporter.exportMarkdown(savedSess, useChinese = true)
            assertTrue(md.contains("I reduced Redis p95 latency by 38% to 42ms."))
            assertTrue(md.contains("我通过 Redis 将 p95 延迟降低了 38% 至 42ms。"))
            assertTrue(md.contains("Actual spoken answer recorded by candidate."))
            val json = InterviewHistoryExporter.exportSessionJson(savedSess)
            assertTrue(json.contains("\"aiSuggestedAnswerChinese\""))

            // History Detail screen renders bilingual AI suggestion + separate candidate answer on device!
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var enAiLabel: String
                lateinit var zhAiLabel: String
                scenario.onActivity { activity ->
                    enAiLabel = activity.getString(R.string.bil_history_english_ai_label)
                    zhAiLabel = activity.getString(R.string.bil_history_chinese_ai_label)
                    activity.setContent {
                        SchemeBTheme {
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                HistorySessionDetailScreen(
                                    sessionId = sess.id,
                                    historyController = ctrl,
                                    credentials = testCredentials(),
                                    onExportSession = { _, _ -> },
                                    onOpenPrivacySettings = {},
                                    onBack = {},
                                )
                            }
                        }
                    }
                }
                assertNotNull("Detail screen must show English AI suggestion label", waitForNodeByExactText(enAiLabel))
                assertNotNull("Detail screen must show Chinese AI reference label", waitForNodeByExactText(zhAiLabel))
                assertNotNull("Detail screen must show candidate actual answer separately", waitForNodeContainingText("Actual spoken answer recorded by candidate."))
            }

            // Privacy revocation & delete anti-revival on late Chinese follow-up
            val staleTok = ctrl.captureLiveWriteToken()!!
            assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
            assertEquals(LiveTurnRecordStatus.PRIVACY_REJECTED, ctrl.updateTurnAiSuggestedChinese(staleTok, firstTurnId, "关录禁写").status)
            assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
            assertTrue(ctrl.deleteSession(sess.id))
            assertEquals(LiveTurnRecordStatus.PRIVACY_REJECTED, ctrl.updateTurnAiSuggestedChinese(staleTok, firstTurnId, "删除禁复活").status)
            assertNull("Deleted bilingual session MUST NOT be resurrected", ctrl.sessionById(sess.id))
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAudit1To5ContinuousQueueConsistencyRetryEmbeddedRaceAndReviewPreservationOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-bil-audit-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        val failSessionWrites = AtomicBoolean(false)
        fun spyCall(cancelledFlag: AtomicBoolean): okhttp3.Call = object : okhttp3.Call {
            override fun request(): okhttp3.Request = okhttp3.Request.Builder().url("https://offline.local/test").build()
            override fun execute(): okhttp3.Response = throw UnsupportedOperationException()
            override fun enqueue(responseCallback: okhttp3.Callback) = Unit
            override fun cancel() { cancelledFlag.set(true) }
            override fun isExecuted(): Boolean = false
            override fun isCanceled(): Boolean = cancelledFlag.get()
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun clone(): okhttp3.Call = this
        }
        try {
            val now = 1_799_500_000_000L
            val ctrl = InterviewHistoryController(
                store = InterviewHistoryStore(
                    storageDir = dir,
                    atomicFileWriter = { file, bytes ->
                        if (failSessionWrites.get() && file.parentFile?.name == InterviewHistoryStore.SESSIONS_SUBDIR) {
                            throw IOException("emu injected bil storage failure")
                        }
                        InterviewHistoryStore.defaultAtomicWrite(file, bytes)
                    },
                ),
                nowProvider = { now },
            )
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "BilAuditCorp",
                position = "Staff Engineer",
                round = "Bilingual Audit",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            ivm.setLanguage("en-US")
            ivm.setEnglishSpokenStyle(EnglishSpokenStyle.NATURAL)

            // =========================================================================
            // AUDIT ITEM 1 (P1): Continuous A -> B queueing MUST NOT cancel A's final-paragraph
            // translation; B's English starts immediately without waiting; A's late callback
            // backfills ONLY A's history without touching B's UI!
            // =========================================================================
            val aFinalParaCancelled = AtomicBoolean(false)
            val aFinalParaTok = AtomicReference<((String) -> Unit)?>(null)
            val aFinalParaDone = AtomicReference<((String?) -> Unit)?>(null)
            val bPrimaryStarted = CountDownLatch(1)
            val releaseBPrimary = CountDownLatch(1)
            val aPrimaryDone = AtomicReference<((String?) -> Unit)?>(null)

            ivm.translationRequesterForTest = { _, _, para, onTok, onDone ->
                when {
                    para.contains("38%") -> {
                        onTok("我将 Redis p95 延迟降低了 38%。")
                        onDone(null)
                        null
                    }
                    para.contains("42ms") -> {
                        // Hold Turn A's final paragraph so Turn B starts BEFORE A's Chinese finishes!
                        aFinalParaTok.set(onTok)
                        aFinalParaDone.set(onDone)
                        spyCall(aFinalParaCancelled)
                    }
                    para.contains("10000 QPS") -> {
                        onTok("我们用 Kafka 分区支撑了 10000 QPS。")
                        onDone(null)
                        null
                    }
                    else -> {
                        onDone(null)
                        null
                    }
                }
            }
            ivm.answerRequesterForTest = { _, _, q, onTok, onDone ->
                if (q.contains("Question A")) {
                    onTok("I cut Redis p95 latency by 38%.\n")
                    onTok("- Final latency stabilized at 42ms.")
                    aPrimaryDone.set(onDone)
                } else {
                    bPrimaryStarted.countDown()
                    Thread {
                        releaseBPrimary.await(5, TimeUnit.SECONDS)
                        onTok("We scaled Kafka partitions to 10000 QPS.")
                        onDone(null)
                    }.start()
                }
                null
            }

            // Enqueue A and B back-to-back while A is still generating so drain() immediately runs B after A!
            ivm.enqueueQuestionForTest("Question A: How did you tune Redis?")
            waitUntil(5_000L) { aPrimaryDone.get() != null }
            ivm.enqueueQuestionForTest("Question B: How did you scale Kafka?")
            aPrimaryDone.get()!!.invoke(null)

            // B's English MUST start immediately without waiting for A's final paragraph translation!
            assertTrue("Turn B English MUST start without waiting for Turn A's final translation", bPrimaryStarted.await(5, TimeUnit.SECONDS))
            waitUntil(5_000L) { aFinalParaDone.get() != null }
            assertFalse("Turn A's final-paragraph translation MUST NOT be cancelled by Turn B starting", aFinalParaCancelled.get())

            // Let Turn B finish its English + Chinese FIRST (out-of-order relative to Turn A's late final paragraph!)
            releaseBPrimary.countDown()
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("10000 QPS") &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ivm.state.value.answerChinese.contains("Kafka 分区")
            }

            // Now deliver Turn A's late final-paragraph translation!
            aFinalParaTok.get()!!.invoke("- 最终延迟稳定在 42ms。")
            aFinalParaDone.get()!!.invoke(null)
            waitUntil(5_000L) {
                val turnA = ctrl.sessionById(sess.id)?.turns?.firstOrNull { it.question.contains("Question A") }
                turnA != null && turnA.aiSuggestedAnswerChinese.contains("42ms")
            }
            val turnsAfterAB = ctrl.sessionById(sess.id)!!.turns
            assertEquals(2, turnsAfterAB.size)
            val turnADisk = turnsAfterAB.first { it.question.contains("Question A") }
            val turnBDisk = turnsAfterAB.first { it.question.contains("Question B") }
            assertTrue(turnADisk.aiSuggestedAnswerChinese.contains("38%"))
            assertTrue(turnADisk.aiSuggestedAnswerChinese.contains("42ms"))
            assertEquals("我们用 Kafka 分区支撑了 10000 QPS。", turnBDisk.aiSuggestedAnswerChinese)
            // Turn B's active UI MUST NOT be overwritten by Turn A's late callback!
            assertEquals("我们用 Kafka 分区支撑了 10000 QPS。", ivm.state.value.answerChinese)
            assertEquals(BilingualTranslationStatus.READY, ivm.state.value.answerTranslationStatus)
            assertTrue(ivm.state.value.history.first { it.id == turnADisk.id }.answerChinese.contains("42ms"))

            // =========================================================================
            // AUDIT ITEM 2 (P1): Streaming + embedded numeric/unit consistency validation
            // (38% -> 83% MUST NOT be READY or persisted) AND failed-paragraph half-residue removal
            // while preserving earlier succeeded paragraphs and keeping English intact!
            // =========================================================================
            // 2A: Streaming para 0 succeeds, para 1 streams half-residue then fails with timeout
            ivm.translationRequesterForTest = { _, _, para, onTok, onDone ->
                if (para.contains("25%")) {
                    onTok("我们将 GC 停顿减少了 25%。")
                    onDone(null)
                } else {
                    onTok("- 半截残文-MUST-BE-REMOVED")
                    onDone("Simulated timeout")
                }
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("I reduced GC pauses by 25%.\n")
                onTok("- Throughput rose to 5000 QPS.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How did you tune JVM GC?")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("5000 QPS") &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED
            }
            assertEquals("", ivm.state.value.answerError)
            assertTrue("Succeeded paragraph 0 MUST be preserved", ivm.state.value.answerChinese.contains("25%"))
            assertFalse("Failed paragraph half-residue MUST be removed from UI", ivm.state.value.answerChinese.contains("MUST-BE-REMOVED"))
            val gcTurnDisk = ctrl.sessionById(sess.id)!!.turns.last()
            assertTrue(gcTurnDisk.aiSuggestedAnswerChinese.contains("25%"))
            assertFalse("Failed paragraph half-residue MUST NOT be persisted", gcTurnDisk.aiSuggestedAnswerChinese.contains("MUST-BE-REMOVED"))

            // 2B: Streaming numeric mismatch (38% -> 83%) MUST NOT be READY or persisted!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们将延迟降低了 83%。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We cut tail latency by 38%.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Describe your tail latency win.")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("38%") &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED
            }
            assertEquals("", ivm.state.value.answerError)
            assertFalse("Mismatched 83% MUST NOT stay in UI", ivm.state.value.answerChinese.contains("83%"))
            val mismatchStreamTurn = ctrl.sessionById(sess.id)!!.turns.last()
            assertEquals("Mismatched streaming translation MUST NOT be persisted", "", mismatchStreamTurn.aiSuggestedAnswerChinese)

            // 2C: Embedded [中文回答] numeric/unit mismatch (38% / 120 ms -> 83% / 120 s) MUST NOT be READY or persisted!
            ivm.translationRequesterForTest = { _, _, _, _, _ -> null }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We cut latency by 38% in 120 ms.\n\n[中文回答]\n我们将延迟降低了 83%，耗时 120 s。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Explain embedded mismatch handling.")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer.contains("120 ms") &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED
            }
            assertEquals("", ivm.state.value.answerError)
            assertFalse("Invalid embedded 83% MUST NOT stay in UI", ivm.state.value.answerChinese.contains("83%"))
            val mismatchEmbeddedTurn = ctrl.sessionById(sess.id)!!.turns.last()
            assertEquals("Invalid embedded Chinese MUST NOT be persisted", "", mismatchEmbeddedTurn.aiSuggestedAnswerChinese)

            // =========================================================================
            // AUDIT ITEM 4 (P2): Valid embedded [中文回答] wins -> cancels old paragraph calls
            // and stale paragraph callbacks CANNOT overwrite UI or history!
            // =========================================================================
            val staleParaCancelled = AtomicBoolean(false)
            val staleParaTok = AtomicReference<((String) -> Unit)?>(null)
            val staleParaDone = AtomicReference<((String?) -> Unit)?>(null)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                staleParaTok.set(onTok)
                staleParaDone.set(onDone)
                spyCall(staleParaCancelled)
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                // First emit paragraph 0 with newline so old paragraph translation gets dispatched!
                onTok("We cut Redis latency by 38% to 42ms.\n")
                Thread {
                    SystemClock.sleep(100)
                    onTok("\n[中文回答]\n我们将 Redis 延迟降低了 38% 至 42ms，并完成了全链路压测。")
                    onDone(null)
                }.start()
                null
            }
            ivm.enqueueQuestionForTest("Explain valid embedded Chinese precedence.")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ivm.state.value.answerChinese.contains("全链路压测")
            }
            assertTrue("Old paragraph call MUST be cancelled once valid embedded Chinese wins", staleParaCancelled.get())
            val embeddedWinnerTurnId = ctrl.sessionById(sess.id)!!.turns.last().id
            // Fire stale old paragraph callback late -> MUST NOT overwrite UI or history!
            staleParaTok.get()?.invoke("旧段回调-MUST-NOT-OVERWRITE 38% 42ms")
            staleParaDone.get()?.invoke(null)
            SystemClock.sleep(150)
            assertEquals("我们将 Redis 延迟降低了 38% 至 42ms，并完成了全链路压测。", ivm.state.value.answerChinese)
            assertEquals(
                "我们将 Redis 延迟降低了 38% 至 42ms，并完成了全链路压测。",
                ctrl.sessionById(sess.id)!!.turns.first { it.id == embeddedWinnerTurnId }.aiSuggestedAnswerChinese,
            )

            // =========================================================================
            // AUDIT ITEM 3 (P1): Primary save failure updates pending with late Chinese -> retry;
            // Separate Chinese backfill STORAGE_FAILED -> visible retry -> idempotent without duplicates;
            // Privacy revocation purges pending backfill!
            // =========================================================================
            // 3A: Primary save fails -> late Chinese arrives -> retry persists ONCE with latest Chinese!
            val countBefore3a = ctrl.sessionById(sess.id)!!.turns.size
            val release3aZh = CountDownLatch(1)
            failSessionWrites.set(true)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                Thread {
                    release3aZh.await(5, TimeUnit.SECONDS)
                    onTok("主保存失败后补到的 15% 中文译文。")
                    onDone(null)
                }.start()
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We lowered memory overhead by 15%.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How did you optimize memory?")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED &&
                    ivm.state.value.unsavedHistoryTurnCount == 1
            }
            release3aZh.countDown()
            waitUntil(5_000L) { ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY }
            assertEquals(0, ivm.pendingHistoryChineseUpdateCountForTest())
            failSessionWrites.set(false)
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(LiveHistorySaveStatus.SAVED, ivm.state.value.liveHistorySaveStatus)
            assertEquals(countBefore3a + 1, ctrl.sessionById(sess.id)!!.turns.size)
            assertEquals("主保存失败后补到的 15% 中文译文。", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 3B: Primary save SUCCEEDS -> separate Chinese backfill hits STORAGE_FAILED ->
            // visible pending retry -> retry writes Chinese WITHOUT duplicating turn!
            val countBefore3b = ctrl.sessionById(sess.id)!!.turns.size
            val release3bZh = CountDownLatch(1)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                Thread {
                    release3bZh.await(5, TimeUnit.SECONDS)
                    onTok("单独补写失败后重试成功的 p95 60ms 中文译文。")
                    onDone(null)
                }.start()
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("Our p95 stayed under 60ms.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What was your final p95 SLA?")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ctrl.sessionById(sess.id)!!.turns.size == countBefore3b + 1
            }
            failSessionWrites.set(true)
            release3bZh.countDown()
            waitUntil(5_000L) {
                ivm.state.value.liveHistorySaveStatus == LiveHistorySaveStatus.STORAGE_FAILED &&
                    ivm.pendingHistoryChineseUpdateCountForTest() == 1 &&
                    ivm.state.value.unsavedHistoryCanRetrySave
            }
            failSessionWrites.set(false)
            assertTrue(ivm.retryUnsavedHistorySaves())
            assertEquals(LiveHistorySaveStatus.SAVED, ivm.state.value.liveHistorySaveStatus)
            assertEquals(0, ivm.pendingHistoryChineseUpdateCountForTest())
            assertEquals("Retrying Chinese backfill MUST NOT duplicate turn", countBefore3b + 1, ctrl.sessionById(sess.id)!!.turns.size)
            assertEquals("单独补写失败后重试成功的 p95 60ms 中文译文。", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // =========================================================================
            // AUDIT ITEM 5 (P2): Backfilling Chinese translation MUST NOT wipe an existing AI review!
            // =========================================================================
            val reviewTurnId = ctrl.sessionById(sess.id)!!.turns.last().id
            assertTrue(ctrl.updateCandidateActualAnswer(sess.id, reviewTurnId, "I kept p95 below 60ms with connection pooling.").isSuccess)
            val validReviewJson = JSONObject().apply {
                put("overallSummary", "候选人围绕 60ms p95 给出了连接池优化证据。")
                put("evidenceNotice", "基于已记录作答评估。")
                put("strengths", JSONArray(listOf("结合 60ms 目标说明了连接池策略。")))
                put("gapsAndRisks", JSONArray())
                put("actionItems", JSONArray())
                put(
                    "questionReviews",
                    JSONArray().apply {
                        ctrl.sessionById(sess.id)!!.turns.forEach { t ->
                            put(
                                JSONObject().apply {
                                    put("turnId", t.id)
                                    put("evidenceStatus", if (t.id == reviewTurnId) "recorded" else "no_evidence")
                                    put("assessment", if (t.id == reviewTurnId) "有效作答。" else "暂无本人实际回答记录。")
                                    put("improvementSuggestions", JSONArray())
                                    put("followUpRecommendations", JSONArray())
                                },
                            )
                        }
                    },
                )
            }.toString()
            assertTrue(
                ctrl.triggerAiReview(sess.id, testCredentials(), runnerOverride = { _, _, _, onResult ->
                    onResult(Result.success(validReviewJson))
                    object : SessionReviewRequestHandle { override fun cancel() = Unit }
                }),
            )
            val savedReviewBeforeBackfill = ctrl.sessionById(sess.id)!!.aiReview
            assertNotNull("Expected saved AI review before Chinese backfill", savedReviewBeforeBackfill)
            val reviewTok = ctrl.captureLiveWriteToken()!!
            assertTrue(
                ctrl.updateTurnAiSuggestedChinese(reviewTok, reviewTurnId, "我们通过连接池将 p95 稳定控制在 60ms 以内。").isSaved,
            )
            assertEquals(
                "Backfilling Chinese translation MUST preserve unchanged-evidence AI review",
                savedReviewBeforeBackfill,
                ctrl.sessionById(sess.id)!!.aiReview,
            )

            // Privacy revocation purges pending Chinese backfill & session switch cancels in-flight translation scopes!
            val releaseRevokedZh = CountDownLatch(1)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                Thread {
                    releaseRevokedZh.await(5, TimeUnit.SECONDS)
                    onTok("撤权后待重试-MUST-NOT-PERSIST 70ms")
                    onDone(null)
                }.start()
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("Target latency was 70ms.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Check privacy revoke on backfill retry.")
            waitUntil(5_000L) { !ivm.state.value.generating && ivm.state.value.answer.contains("70ms") }
            failSessionWrites.set(true)
            releaseRevokedZh.countDown()
            waitUntil(5_000L) { ivm.pendingHistoryChineseUpdateCountForTest() == 1 }
            failSessionWrites.set(false)
            assertTrue(ctrl.setRecordingEnabled(false).isSuccess)
            waitUntil(5_000L) { ivm.pendingHistoryChineseUpdateCountForTest() == 0 }
            assertTrue(ctrl.setRecordingEnabled(true).isSuccess)
            ivm.retryUnsavedHistorySaves()
            assertFalse(
                "Revoked pending Chinese backfill MUST NEVER be written after OFF->ON",
                ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese.contains("MUST-NOT-PERSIST"),
            )

            // Session switch cancels in-flight translation scope & drops late old-session callbacks!
            val oldSessTrCancelled = AtomicBoolean(false)
            val oldSessTrTok = AtomicReference<((String) -> Unit)?>(null)
            val oldSessTrDone = AtomicReference<((String?) -> Unit)?>(null)
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                oldSessTrTok.set(onTok)
                oldSessTrDone.set(onDone)
                spyCall(oldSessTrCancelled)
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We achieved 99.9% availability.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What availability SLA did you hit?")
            waitUntil(5_000L) { !ivm.state.value.generating && oldSessTrDone.get() != null }
            val preSwitchSessionId = ctrl.activeLiveSession()!!.id
            val switchedSess = ctrl.startNewLiveSessionDetailed(
                company = "SwitchedCorp",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()
            waitUntil(5_000L) { oldSessTrCancelled.get() && ivm.activeTranslationScopeCountForTest() == 0 }
            oldSessTrTok.get()?.invoke("切场后旧回调-99.9%-MUST-NOT-LEAK")
            oldSessTrDone.get()?.invoke(null)
            SystemClock.sleep(150)
            assertEquals("", ivm.state.value.answerChinese)
            assertTrue("New switched session must remain empty", ctrl.sessionById(switchedSess.id)!!.turns.isEmpty())
            assertFalse(
                "Pre-switch session must NOT be modified by cancelled late callback after session switch",
                ctrl.sessionById(preSwitchSessionId)!!.turns.last().aiSuggestedAnswerChinese.contains("MUST-NOT-LEAK"),
            )
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAuditSpelledNumberFidelityStreamingEmbeddedAndHistoryOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-bil-spelled-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_799_600_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "SpelledNumCorp",
                position = "Backend Engineer",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            ivm.setLanguage("en-US")

            // 1. Streaming path: "thirty-eight percent" with omitted number -> FAILED, NOT persisted, English intact!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们降低了延迟。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We reduced latency by thirty-eight percent.")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How much did you reduce latency? (case 1 omitted)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == "We reduced latency by thirty-eight percent." &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED
            }
            assertEquals("English answer MUST NOT be blocked", "", ivm.state.value.answerError)
            assertEquals("Omitted-number Chinese MUST be cleared from UI", "", ivm.state.value.answerChinese)
            assertEquals("Omitted-number Chinese MUST NOT be saved to history", "", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 2. Streaming path: "thirty-eight percent" translated as 83% -> FAILED, NOT persisted, English intact!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们将延迟降低了 83%。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How much did you reduce latency? (case 2 wrong 83%)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 2
            }
            assertEquals("", ivm.state.value.answerError)
            assertFalse(ivm.state.value.answerChinese.contains("83%"))
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 3. Streaming path: "thirty-eight percent" translated as 百分之三十八 -> READY & persisted!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们将延迟降低了百分之三十八。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How much did you reduce latency? (case 3 valid Chinese percent)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 3 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == "我们将延迟降低了百分之三十八。"
            }
            assertEquals("我们将延迟降低了百分之三十八。", ivm.state.value.answerChinese)

            // 4. Streaming path: "thirty-eight percent" translated as 38% -> READY & persisted!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们将延迟降低了 38%。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("How much did you reduce latency? (case 4 valid 38%)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 4 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == "我们将延迟降低了 38%。"
            }
            assertEquals("我们将延迟降低了 38%。", ivm.state.value.answerChinese)

            // 5. Embedded [中文回答] path: omitted number -> FAILED, NOT persisted, English intact!
            ivm.translationRequesterForTest = { _, _, _, _, _ -> null }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We reduced latency by thirty-eight percent.\n\n[中文回答]\n我们降低了延迟。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Embedded case 5 omitted")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == "We reduced latency by thirty-eight percent." &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 5
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 6. Embedded [中文回答] path: wrong 83% -> FAILED, NOT persisted, English intact!
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We reduced latency by thirty-eight percent.\n\n[中文回答]\n我们将延迟降低了 83%。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Embedded case 6 wrong 83%")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 6
            }
            assertEquals("", ivm.state.value.answerError)
            assertFalse(ivm.state.value.answerChinese.contains("83%"))
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 7. Embedded [中文回答] path: valid 百分之三十八 -> READY & persisted!
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("We reduced latency by thirty-eight percent.\n\n[中文回答]\n我们将延迟降低了百分之三十八。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Embedded case 7 valid Chinese percent")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 7
            }
            assertEquals("我们将延迟降低了百分之三十八。", ivm.state.value.answerChinese)
            assertEquals("我们将延迟降低了百分之三十八。", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    @Test
    fun bilAuditContextualNumbersVmStreamingEmbeddedAndHistoryOnDevice() {
        val dir = File(context.noBackupFilesDir, "emu-bil-ctx-${System.nanoTime()}").apply { mkdirs() }
        val app = context.applicationContext as android.app.Application
        try {
            val now = 1_799_700_000_000L
            val ctrl = InterviewHistoryController(InterviewHistoryStore(dir), nowProvider = { now })
            val sess = ctrl.startNewLiveSessionDetailed(
                company = "ContextNumCorp",
                position = "Staff Engineer",
                language = "en-US",
                persistImmediately = true,
            ).getOrThrow()

            val ivm = InterviewViewModel(app)
            ivm.setHistoryControllerForTest(ctrl)
            ivm.setLanguage("en-US")

            val richEn = "In twenty twenty-four, five engineers handled two thousand, five hundred events with two types of caches, three times as fast, and only one outage."
            val validZh = "二〇二四年，五名工程师用两种缓存处理了 2500 条事件，速度是原来的三倍，且仅发生了一次中断。"
            val wrongZeroOutageZh = "二〇二四年，五名工程师用两种缓存处理了 2500 条事件，速度是原来的三倍，且仅发生了零次中断。"
            val wrongZeroFaultZh = "二〇二四年，五名工程师用两种缓存处理了 2500 条事件，速度是原来的三倍，且仅发生了零次故障。"

            // 1. Streaming path (InterviewViewModel onTrDone): "one outage" -> "零次中断" MUST fail, not persist, English intact!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(wrongZeroOutageZh)
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(richEn)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Summarize your 2024 migration impact (case 1 streaming zero-outage)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == richEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 1
            }
            assertEquals("English MUST NOT be blocked", "", ivm.state.value.answerError)
            assertEquals("Invalid zero-outage translation MUST be stripped from UI", "", ivm.state.value.answerChinese)
            assertEquals("Invalid zero-outage translation MUST NOT enter history", "", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 2. Streaming path: "one outage" -> "零次故障" MUST fail, not persist, English intact!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(wrongZeroFaultZh)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Summarize your 2024 migration impact (case 2 streaming zero-fault)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 2
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 3. Streaming path: faithful contextual translation MUST reach READY & persist to history!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(validZh)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Summarize your 2024 migration impact (case 3 streaming valid)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 3 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == validZh
            }
            assertEquals(validZh, ivm.state.value.answerChinese)

            // 4. Embedded [中文回答] path (InterviewViewModel onDoneCallback): "one outage" -> "零次故障" MUST fail & not persist!
            ivm.translationRequesterForTest = { _, _, _, _, _ -> null }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$richEn\n\n[中文回答]\n$wrongZeroFaultZh")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Summarize your 2024 migration impact (case 4 embedded zero-fault)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == richEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 4
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 5. Embedded [中文回答] path: valid contextual translation MUST reach READY & persist!
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$richEn\n\n[中文回答]\n$validZh")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Summarize your 2024 migration impact (case 5 embedded valid)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 5
            }
            assertEquals(validZh, ivm.state.value.answerChinese)
            assertEquals(validZh, ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 6. Streaming path: "We deployed a cache." -> "我们部署了缓存，发生了一次中断。" MUST FAIL & NOT persist!
            val cacheEn = "We deployed a cache."
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们部署了缓存，发生了一次中断。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(cacheEn)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What did you deploy? (case 6 streaming unrelated 一次中断)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == cacheEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 6
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 7. Streaming path: "We deployed a cache." -> "我们部署了一个缓存。" MUST PASS & persist!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们部署了一个缓存。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What did you deploy? (case 7 streaming valid 一个缓存)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 7 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == "我们部署了一个缓存。"
            }
            assertEquals("我们部署了一个缓存。", ivm.state.value.answerChinese)

            // 8. Streaming path: "We deployed a cache." -> "我们部署了缓存。" MUST PASS & persist!
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们部署了缓存。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What did you deploy? (case 8 streaming valid 缓存)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 8 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == "我们部署了缓存。"
            }

            // 9. Embedded [中文回答] path: "We deployed a cache." -> "我们部署了缓存，发生了一次中断。" MUST FAIL & NOT persist!
            ivm.translationRequesterForTest = { _, _, _, _, _ -> null }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$cacheEn\n\n[中文回答]\n我们部署了缓存，发生了一次中断。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What did you deploy? (case 9 embedded unrelated 一次中断)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == cacheEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 9
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 10. Embedded [中文回答] path: "We deployed a cache." -> "我们部署了一个缓存。" MUST PASS & persist!
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$cacheEn\n\n[中文回答]\n我们部署了一个缓存。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("What did you deploy? (case 10 embedded valid 一个缓存)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 10
            }
            assertEquals("我们部署了一个缓存。", ivm.state.value.answerChinese)
            assertEquals("我们部署了一个缓存。", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 11. Multi-sentence intra-clause omitted "one" MUST FAIL & NOT persist!
            val multiSentEn = "We deployed a cache, and we had one outage. Latency dropped."
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们部署了一个缓存，发生了中断。延迟下降了。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(multiSentEn)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Multi-sentence intra-clause check (case 11 omitted 一次)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == multiSentEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 11
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 12. Decimal 1.5 seconds with reordered Chinese comma clause MUST PASS & persist!
            val decimalEn = "A cache reduced latency by 1.5 seconds."
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("延迟减少了 1.5 秒，得益于一个缓存。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(decimalEn)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Decimal latency reduction check (case 12 1.5 seconds)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 12 &&
                    ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese == "延迟减少了 1.5 秒，得益于一个缓存。"
            }
            assertEquals("延迟减少了 1.5 秒，得益于一个缓存。", ivm.state.value.answerChinese)

            // 13. Streaming path: ellipsis-separated omitted "one outage" MUST FAIL & NOT persist!
            val ellipsisEn = "We deployed a cache... We had one outage."
            ivm.translationRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("我们部署了一个缓存……发生了中断。")
                onDone(null)
                null
            }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok(ellipsisEn)
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Ellipsis omitted one check (case 13 streaming)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == ellipsisEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 13
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 14. Embedded [中文回答] path: dash-separated omitted "one outage" MUST FAIL & NOT persist!
            val dashEn = "We deployed a cache — we had one outage."
            ivm.translationRequesterForTest = { _, _, _, _, _ -> null }
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$dashEn\n\n[中文回答]\n我们部署了一个缓存——发生了中断。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Dash omitted one check (case 14 embedded)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answer == dashEn &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.FAILED &&
                    ctrl.sessionById(sess.id)!!.turns.size == 14
            }
            assertEquals("", ivm.state.value.answerError)
            assertEquals("", ivm.state.value.answerChinese)
            assertEquals("", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)

            // 15. Embedded [中文回答] path: ellipsis-separated with "一次" restored MUST PASS & persist!
            ivm.answerRequesterForTest = { _, _, _, onTok, onDone ->
                onTok("$ellipsisEn\n\n[中文回答]\n我们部署了一个缓存……发生了一次中断。")
                onDone(null)
                null
            }
            ivm.enqueueQuestionForTest("Ellipsis valid one check (case 15 embedded)")
            waitUntil(5_000L) {
                !ivm.state.value.generating &&
                    ivm.state.value.answerTranslationStatus == BilingualTranslationStatus.READY &&
                    ctrl.sessionById(sess.id)!!.turns.size == 15
            }
            assertEquals("我们部署了一个缓存……发生了一次中断。", ivm.state.value.answerChinese)
            assertEquals("我们部署了一个缓存……发生了一次中断。", ctrl.sessionById(sess.id)!!.turns.last().aiSuggestedAnswerChinese)
        } finally {
            TranscriptStore.setHistoryTokenProvider(null)
            TranscriptStore.clear()
            dir.deleteRecursively()
        }
    }

    private fun waitForNodeContainingText(substring: String, timeoutMs: Long = 5_000L): AccessibilityNodeInfo? {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val root = uiAutomation.rootInActiveWindow
            if (root != null) {
                val match = findNodeContainingText(root, substring)
                if (match != null) return match
            }
            SystemClock.sleep(100)
        }
        return null
    }

    private fun findNodeContainingText(node: AccessibilityNodeInfo, substring: String): AccessibilityNodeInfo? {
        val nodeText = node.text?.toString()
        val desc = node.contentDescription?.toString()
        if ((nodeText != null && nodeText.contains(substring)) || (desc != null && desc.contains(substring))) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeContainingText(child, substring)
            if (found != null) return found
        }
        return null
    }

    private fun waitForEditableNodeByHintOrFirst(hint: String, timeoutMs: Long = 5_000L): AccessibilityNodeInfo? {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val root = uiAutomation.rootInActiveWindow
            if (root != null) {
                val editables = ArrayList<AccessibilityNodeInfo>()
                collectEditableNodes(root, editables)
                val byHint = editables.firstOrNull { node ->
                    node.hintText?.toString()?.contains(hint) == true ||
                        node.text?.toString()?.contains(hint) == true
                }
                if (byHint != null) return byHint
                if (editables.isNotEmpty()) return editables.first()
            }
            SystemClock.sleep(100)
        }
        return null
    }

    private fun collectEditableNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditableNodes(child, out)
        }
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
}
