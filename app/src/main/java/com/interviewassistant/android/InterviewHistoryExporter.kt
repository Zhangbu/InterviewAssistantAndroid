package com.interviewassistant.android

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONObject
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal enum class HistoryExportFormat(val extension: String, val mimeType: String) {
    MARKDOWN("md", "text/markdown"),
    PDF("pdf", "application/pdf"),
    JSON("json", "application/json"),
}

internal enum class PdfBlockStyle {
    TITLE,
    HEADING,
    SUBHEADING,
    BODY,
    META,
    CALLOUT,
}

internal data class PdfDocumentBlock(
    val style: PdfBlockStyle,
    val text: String,
)

internal data class PlannedPdfPage(
    val pageNumber: Int,
    val totalPages: Int,
    val blocks: List<PdfDocumentBlock>,
)

/**
 * Pure Kotlin document builder and pagination planner for HIS-08 exports.
 * Keeps Markdown, JSON, and PDF block layout fully verifiable in JVM unit tests
 * while [HistoryPdfExporter] renders crisp paginated CJK/Latin PDFs on Android.
 */
internal object InterviewHistoryExporter {
    private val safeFileChars = Regex("[^A-Za-z0-9\\u4E00-\\u9FFF_-]+")

    fun suggestFileName(
        session: InterviewHistorySession,
        format: HistoryExportFormat,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val dateStamp = formatTimestamp(session.startedAtEpochMs, "yyyyMMdd-HHmm", timeZone)
        val rawTitle = listOf(session.company, session.position, session.round)
            .map(String::trim)
            .filter(String::isNotBlank)
            .joinToString("-")
            .ifBlank { if (session.kind == InterviewSessionKind.MOCK) "mock-interview" else "interview" }
        val cleanTitle = safeFileChars.replace(rawTitle, "_").trim('_').take(40).ifBlank { "interview" }
        return "${cleanTitle}_$dateStamp.${format.extension}"
    }

    fun suggestBackupFileName(nowEpochMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): String {
        val stamp = formatTimestamp(nowEpochMs, "yyyyMMdd-HHmmss", timeZone)
        return "interview-history-backup-$stamp.json"
    }

    fun exportSessionJson(
        session: InterviewHistorySession,
        appVersion: String = BuildConfig.VERSION_NAME,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
    ): String = JSONObject().apply {
        put("format", HistoryLimits.SESSION_EXPORT_FORMAT)
        put("schemaVersion", HistoryLimits.SCHEMA_VERSION)
        put("appVersion", appVersion)
        put("exportedAtEpochMs", exportedAtEpochMs)
        put("includesCredentials", false)
        put("session", InterviewHistoryCodec.encodeSession(session))
    }.toString(2)

    fun exportMarkdown(
        session: InterviewHistorySession,
        useChinese: Boolean = true,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = buildString {
        val title = session.displayTitle(
            defaultLiveTitle = if (useChinese) "实时面试记录" else "Live Interview Session",
            defaultMockTitle = if (useChinese) "模拟面试记录" else "Mock Interview Session",
        )
        appendLine("# $title")
        appendLine()
        appendLine(if (useChinese) "## 场次信息" else "## Session Metadata")
        appendLine()
        appendLine("- **${if (useChinese) "类型" else "Type"}**: ${kindLabel(session.kind, useChinese)}")
        appendLine("- **${if (useChinese) "公司" else "Company"}**: ${session.company.ifBlank { if (useChinese) "未填写" else "Not set" }}")
        appendLine("- **${if (useChinese) "岗位" else "Position"}**: ${session.position.ifBlank { if (useChinese) "未填写" else "Not set" }}")
        appendLine("- **${if (useChinese) "轮次" else "Round"}**: ${session.round.ifBlank { if (useChinese) "未填写" else "Not set" }}")
        appendLine("- **${if (useChinese) "开始时间" else "Started"}**: ${formatTimestamp(session.startedAtEpochMs, "yyyy-MM-dd HH:mm:ss", timeZone)}")
        appendLine("- **${if (useChinese) "更新时间" else "Updated"}**: ${formatTimestamp(session.updatedAtEpochMs, "yyyy-MM-dd HH:mm:ss", timeZone)}")
        session.endedAtEpochMs?.let { endedAt ->
            appendLine("- **${if (useChinese) "结束时间" else "Ended"}**: ${formatTimestamp(endedAt, "yyyy-MM-dd HH:mm:ss", timeZone)}")
        }
        session.durationMs?.let { duration ->
            appendLine("- **${if (useChinese) "时长" else "Duration"}**: ${formatDuration(duration)}")
        }
        appendLine("- **${if (useChinese) "题目数量" else "Questions"}**: ${session.turns.size}")
        appendLine("- **${if (useChinese) "已记录本人回答" else "Recorded Candidate Answers"}**: ${session.recordedCandidateAnswerCount}/${session.turns.size}")
        if (session.resumeName.isNotBlank()) {
            appendLine("- **${if (useChinese) "关联简历" else "Resume"}**: ${session.resumeName}")
        }
        appendLine()

        // Whole-session AI review section (HIS-04 & HIS-06)
        appendLine(if (useChinese) "## 整场 AI 复盘" else "## Whole-Session AI Review")
        appendLine()
        val review = session.aiReview
        if (review == null) {
            appendLine(if (useChinese) "_尚未触发整场 AI 复盘。_" else "_No whole-session AI review has been generated yet._")
            appendLine()
        } else {
            appendLine("- **${if (useChinese) "生成时间" else "Generated"}**: ${formatTimestamp(review.generatedAtEpochMs, "yyyy-MM-dd HH:mm:ss", timeZone)}")
            if (review.providerLabel.isNotBlank()) {
                appendLine("- **${if (useChinese) "使用模型" else "Model"}**: ${review.providerLabel}")
            }
            appendLine()
            appendLine("> **${if (useChinese) "证据说明" else "Evidence Notice"}**: ${review.evidenceNotice}")
            appendLine()
            appendLine(if (useChinese) "### 总评" else "### Overall Summary")
            appendLine(review.overallSummary)
            appendLine()
            if (review.strengths.isNotEmpty()) {
                appendLine(if (useChinese) "### 亮点（基于已记录本人回答）" else "### Strengths (Evidence-Backed)")
                review.strengths.forEach { appendLine("- $it") }
                appendLine()
            }
            if (review.gapsAndRisks.isNotEmpty()) {
                appendLine(if (useChinese) "### 薄弱点与风险" else "### Gaps & Risks")
                review.gapsAndRisks.forEach { appendLine("- $it") }
                appendLine()
            }
            if (review.actionItems.isNotEmpty()) {
                appendLine(if (useChinese) "### 后续改进计划" else "### Action Items")
                review.actionItems.forEach { appendLine("- $it") }
                appendLine()
            }
        }

        // Question-by-question review section (HIS-05 & HIS-06)
        appendLine(if (useChinese) "## 逐题回顾" else "## Question-by-Question Review")
        appendLine()
        val reviewByTurn = review?.questionReviews?.associateBy { it.turnId }.orEmpty()
        if (session.turns.isEmpty()) {
            appendLine(if (useChinese) "_本场暂无问答记录。_" else "_No Q&A turns recorded in this session._")
            appendLine()
        } else {
            session.turns.forEachIndexed { index, turn ->
                appendLine("### ${index + 1}. ${turn.question}")
                appendLine()
                appendLine("- **${if (useChinese) "记录时间" else "Time"}**: ${formatTimestamp(turn.timestampEpochMs, "HH:mm:ss", timeZone)}")
                if (turn.questionTranslation.isNotBlank()) {
                    appendLine("- **${if (useChinese) "中文释义" else "Chinese Meaning"}**: ${turn.questionTranslation}")
                }
                if (turn.rawQuestion.isNotBlank() && turn.rawQuestion != turn.question) {
                    appendLine("- **${if (useChinese) "原始转写" else "Raw Transcript"}**: ${turn.rawQuestion}")
                }
                appendLine()
                appendLine(if (useChinese) "#### AI 建议回答（非本人实际作答）" else "#### AI Suggested Answer (Not Candidate Actual Answer)")
                if (turn.aiSuggestedAnswerChinese.isNotBlank()) {
                    val styleNote = spokenStyleLabel(turn.englishSpokenStyle, useChinese)
                    val enHeading = if (useChinese) {
                        if (styleNote.isNotBlank()) "##### 英文口述建议（$styleNote）" else "##### 英文口述建议"
                    } else {
                        if (styleNote.isNotBlank()) "##### English Spoken Suggestion ($styleNote)" else "##### English Spoken Suggestion"
                    }
                    appendLine(enHeading)
                    appendLine(turn.aiSuggestedAnswer.ifBlank { if (useChinese) "_无英文 AI 建议记录_" else "_No English AI suggestion recorded_" })
                    appendLine()
                    appendLine(if (useChinese) "##### 中文对照回答（AI 建议）" else "##### Chinese Reference Answer (AI Suggestion)")
                    appendLine(turn.aiSuggestedAnswerChinese)
                } else {
                    appendLine(turn.aiSuggestedAnswer.ifBlank { if (useChinese) "_无 AI 建议记录_" else "_No AI suggestion recorded_" })
                }
                appendLine()
                appendLine(if (useChinese) "#### 本人实际回答" else "#### Candidate Actual Answer")
                if (turn.hasCandidateAnswerEvidence) {
                    appendLine("- **${if (useChinese) "来源" else "Source"}**: ${candidateSourceLabel(turn.candidateAnswerSource, useChinese)}")
                    appendLine()
                    appendLine(turn.candidateActualAnswer)
                } else {
                    appendLine(
                        if (useChinese) "_未记录本人实际回答（无作答证据，复盘禁止据此推断临场表现）。_"
                        else "_No candidate actual answer recorded (no delivery evidence; performance not inferred)._",
                    )
                }
                appendLine()
                reviewByTurn[turn.id]?.let { qReview ->
                    appendLine(if (useChinese) "#### 逐题复盘反馈" else "#### Per-Question Review")
                    appendLine("- **${if (useChinese) "证据状态" else "Evidence Status"}**: ${evidenceLabel(qReview.evidenceStatus, useChinese)}")
                    appendLine("- **${if (useChinese) "评估说明" else "Assessment"}**: ${qReview.assessment}")
                    if (qReview.improvementSuggestions.isNotEmpty()) {
                        appendLine("- **${if (useChinese) "改进建议" else "Improvements"}**:")
                        qReview.improvementSuggestions.forEach { appendLine("  - $it") }
                    }
                    if (qReview.followUpRecommendations.isNotEmpty()) {
                        appendLine("- **${if (useChinese) "可能追问" else "Potential Follow-ups"}**:")
                        qReview.followUpRecommendations.forEach { appendLine("  - $it") }
                    }
                    appendLine()
                }
            }
        }

        // Transcript timeline section (HIS-03)
        appendLine(if (useChinese) "## 转写时间线" else "## Transcript Timeline")
        appendLine()
        if (session.transcriptTimeline.isEmpty()) {
            appendLine(
                if (useChinese) "_未保存转写时间线（仅在明确授权保存转写时间线后落盘）。_"
                else "_No transcript timeline saved (saved only after explicit user authorization)._",
            )
        } else {
            session.transcriptTimeline.forEach { entry ->
                val ts = formatTimestamp(entry.timestampEpochMs, "HH:mm:ss", timeZone)
                val src = transcriptSourceLabel(entry.source, useChinese)
                val spk = speakerLabel(entry.speaker, useChinese)
                appendLine("- `[$ts]` **$src** ($spk): ${entry.correctedText}")
                if (entry.rawText.isNotBlank() && entry.rawText != entry.correctedText) {
                    appendLine("  - ${if (useChinese) "原转写" else "Raw"}: ${entry.rawText}")
                }
            }
        }
        appendLine()
        appendLine("---")
        appendLine(
            if (useChinese) "_隐私提示：本导出文件为明文文本，不包含 API Key 或本地密钥，请妥善保管。_"
            else "_Privacy notice: This exported file is plaintext and contains no API keys or device secrets. Store safely._",
        )
    }

    /**
     * Builds ordered styled blocks for paginated PDF rendering (HIS-08).
     */
    fun buildPdfBlocks(
        session: InterviewHistorySession,
        useChinese: Boolean = true,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<PdfDocumentBlock> = buildList {
        val title = session.displayTitle(
            defaultLiveTitle = if (useChinese) "实时面试复盘报告" else "Live Interview Review Report",
            defaultMockTitle = if (useChinese) "模拟面试复盘报告" else "Mock Interview Review Report",
        )
        add(PdfDocumentBlock(PdfBlockStyle.TITLE, title))
        add(
            PdfDocumentBlock(
                PdfBlockStyle.META,
                buildString {
                    append("${if (useChinese) "类型" else "Type"}: ${kindLabel(session.kind, useChinese)}  |  ")
                    append("${if (useChinese) "时间" else "Date"}: ${formatTimestamp(session.startedAtEpochMs, "yyyy-MM-dd HH:mm", timeZone)}  |  ")
                    session.durationMs?.let { duration ->
                        append("${if (useChinese) "时长" else "Duration"}: ${formatDuration(duration)}  |  ")
                    }
                    append("${if (useChinese) "题目" else "Questions"}: ${session.turns.size}  |  ")
                    append("${if (useChinese) "本人回答" else "Candidate Answers"}: ${session.recordedCandidateAnswerCount}/${session.turns.size}")
                    if (session.company.isNotBlank() || session.position.isNotBlank() || session.round.isNotBlank()) {
                        append("\n")
                        append(
                            listOfNotNull(
                                session.company.takeIf(String::isNotBlank)?.let { "${if (useChinese) "公司" else "Company"}: $it" },
                                session.position.takeIf(String::isNotBlank)?.let { "${if (useChinese) "岗位" else "Position"}: $it" },
                                session.round.takeIf(String::isNotBlank)?.let { "${if (useChinese) "轮次" else "Round"}: $it" },
                            ).joinToString("  |  "),
                        )
                    }
                },
            ),
        )

        session.aiReview?.let { review ->
            add(PdfDocumentBlock(PdfBlockStyle.HEADING, if (useChinese) "一、整场 AI 复盘" else "1. Whole-Session AI Review"))
            add(PdfDocumentBlock(PdfBlockStyle.CALLOUT, "${if (useChinese) "证据边界：" else "Evidence Notice: "}${review.evidenceNotice}"))
            add(PdfDocumentBlock(PdfBlockStyle.BODY, review.overallSummary))
            if (review.strengths.isNotEmpty()) {
                add(PdfDocumentBlock(PdfBlockStyle.SUBHEADING, if (useChinese) "亮点（基于本人实际回答）" else "Strengths (Evidence-Backed)"))
                review.strengths.forEach { add(PdfDocumentBlock(PdfBlockStyle.BODY, "• $it")) }
            }
            if (review.gapsAndRisks.isNotEmpty()) {
                add(PdfDocumentBlock(PdfBlockStyle.SUBHEADING, if (useChinese) "待改进点与风险" else "Gaps & Risks"))
                review.gapsAndRisks.forEach { add(PdfDocumentBlock(PdfBlockStyle.BODY, "• $it")) }
            }
            if (review.actionItems.isNotEmpty()) {
                add(PdfDocumentBlock(PdfBlockStyle.SUBHEADING, if (useChinese) "行动建议" else "Action Items"))
                review.actionItems.forEach { add(PdfDocumentBlock(PdfBlockStyle.BODY, "• $it")) }
            }
        }

        add(PdfDocumentBlock(PdfBlockStyle.HEADING, if (useChinese) "二、逐题回顾（严格区分 AI 建议与本人回答）" else "2. Question-by-Question Review"))
        val reviewByTurn = session.aiReview?.questionReviews?.associateBy { it.turnId }.orEmpty()
        if (session.turns.isEmpty()) {
            add(PdfDocumentBlock(PdfBlockStyle.BODY, if (useChinese) "本场暂无问答记录。" else "No Q&A turns recorded."))
        } else {
            session.turns.forEachIndexed { idx, turn ->
                add(PdfDocumentBlock(PdfBlockStyle.SUBHEADING, "${idx + 1}. ${turn.question}"))
                if (turn.questionTranslation.isNotBlank()) {
                    add(PdfDocumentBlock(PdfBlockStyle.META, "${if (useChinese) "中文释义：" else "Chinese Meaning: "}${turn.questionTranslation}"))
                }
                if (turn.rawQuestion.isNotBlank() && turn.rawQuestion != turn.question) {
                    add(PdfDocumentBlock(PdfBlockStyle.META, "${if (useChinese) "原始转写：" else "Raw Transcript: "}${turn.rawQuestion}"))
                }
                val aiBody = if (turn.aiSuggestedAnswerChinese.isNotBlank()) {
                    val styleNote = spokenStyleLabel(turn.englishSpokenStyle, useChinese)
                    val enLabel = if (useChinese) {
                        if (styleNote.isNotBlank()) "【AI 英文口述建议 · $styleNote（非本人实际作答）】" else "【AI 英文口述建议（非本人实际作答）】"
                    } else {
                        if (styleNote.isNotBlank()) "[AI English Spoken Suggestion · $styleNote (Not Candidate Actual Answer)]" else "[AI English Spoken Suggestion (Not Candidate Actual Answer)]"
                    }
                    val zhLabel = if (useChinese) "【AI 中文对照回答（非本人实际作答）】" else "[AI Chinese Reference Answer (Not Candidate Actual Answer)]"
                    "$enLabel\n${turn.aiSuggestedAnswer.ifBlank { if (useChinese) "无英文 AI 建议记录" else "No English AI suggestion recorded" }}\n\n$zhLabel\n${turn.aiSuggestedAnswerChinese}"
                } else {
                    "${if (useChinese) "【AI 建议回答（非本人实际作答）】\n" else "[AI Suggested Answer (Not Candidate Actual Answer)]\n"}" +
                        turn.aiSuggestedAnswer.ifBlank { if (useChinese) "无 AI 建议记录" else "No AI suggestion recorded" }
                }
                add(PdfDocumentBlock(PdfBlockStyle.BODY, aiBody))
                val actualBody = if (turn.hasCandidateAnswerEvidence) {
                    "${if (useChinese) "【本人实际回答 · ${candidateSourceLabel(turn.candidateAnswerSource, true)}】\n" else "[Candidate Actual Answer · ${candidateSourceLabel(turn.candidateAnswerSource, false)}]\n"}${turn.candidateActualAnswer}"
                } else {
                    if (useChinese) "【本人实际回答】未记录本人实际回答（无证据，复盘不推断临场表现）。"
                    else "[Candidate Actual Answer] Not recorded (no evidence; delivery not inferred)."
                }
                add(PdfDocumentBlock(PdfBlockStyle.CALLOUT, actualBody))
                reviewByTurn[turn.id]?.let { qReview ->
                    val reviewText = buildString {
                        append("${if (useChinese) "【逐题复盘 · ${evidenceLabel(qReview.evidenceStatus, true)}】" else "[Question Review · ${evidenceLabel(qReview.evidenceStatus, false)}]"} ")
                        append(qReview.assessment)
                        if (qReview.improvementSuggestions.isNotEmpty()) {
                            append("\n${if (useChinese) "建议：" else "Suggestions: "}${qReview.improvementSuggestions.joinToString("；")}")
                        }
                        if (qReview.followUpRecommendations.isNotEmpty()) {
                            append("\n${if (useChinese) "可能追问：" else "Follow-ups: "}${qReview.followUpRecommendations.joinToString("；")}")
                        }
                    }
                    add(PdfDocumentBlock(PdfBlockStyle.BODY, reviewText))
                }
            }
        }

        if (session.transcriptTimeline.isNotEmpty()) {
            add(PdfDocumentBlock(PdfBlockStyle.HEADING, if (useChinese) "三、已授权转写时间线" else "3. Authorized Transcript Timeline"))
            session.transcriptTimeline.forEach { entry ->
                val ts = formatTimestamp(entry.timestampEpochMs, "HH:mm:ss", timeZone)
                val line = "[$ts] ${transcriptSourceLabel(entry.source, useChinese)} (${speakerLabel(entry.speaker, useChinese)}): ${entry.correctedText}"
                add(PdfDocumentBlock(PdfBlockStyle.BODY, line))
            }
        }

        add(
            PdfDocumentBlock(
                PdfBlockStyle.META,
                if (useChinese) "隐私提示：本 PDF 为明文导出，不含 API Key 或本地密钥，请妥善保存。"
                else "Privacy notice: Plaintext PDF export without API keys or local secrets. Store safely.",
            ),
        )
    }

    /**
     * Pure deterministic pagination helper for JVM unit testing and splitting overly tall paragraphs.
     */
    fun planPages(
        blocks: List<PdfDocumentBlock>,
        maxHeightPerPage: Int,
        measureBlockHeight: (PdfDocumentBlock) -> Int,
        blockSpacing: Int = 10,
    ): List<PlannedPdfPage> {
        require(maxHeightPerPage > 0) { "maxHeightPerPage must be positive" }
        val expanded = blocks.flatMap { splitLongBlockIfNeeded(it, maxHeightPerPage, measureBlockHeight) }
        val rawPages = ArrayList<MutableList<PdfDocumentBlock>>()
        var current = ArrayList<PdfDocumentBlock>()
        var usedHeight = 0

        for (block in expanded) {
            val h = measureBlockHeight(block).coerceAtLeast(1)
            val needed = if (current.isEmpty()) h else blockSpacing + h
            if (current.isNotEmpty() && usedHeight + needed > maxHeightPerPage) {
                rawPages.add(current)
                current = ArrayList()
                usedHeight = 0
            }
            current.add(block)
            usedHeight += if (current.size == 1) h else blockSpacing + h
        }
        if (current.isNotEmpty()) {
            rawPages.add(current)
        }
        if (rawPages.isEmpty()) {
            rawPages.add(mutableListOf(PdfDocumentBlock(PdfBlockStyle.BODY, "")))
        }
        val total = rawPages.size
        return rawPages.mapIndexed { idx, list -> PlannedPdfPage(idx + 1, total, list) }
    }

    private fun splitLongBlockIfNeeded(
        block: PdfDocumentBlock,
        maxHeightPerPage: Int,
        measureBlockHeight: (PdfDocumentBlock) -> Int,
    ): List<PdfDocumentBlock> {
        if (measureBlockHeight(block) <= maxHeightPerPage || block.text.length <= 80) {
            return listOf(block)
        }
        // Split cleanly by lines or character chunks so a single long answer paginates without clipping.
        val paragraphs = block.text.split("\n")
        val chunks = ArrayList<PdfDocumentBlock>()
        var buffer = StringBuilder()

        fun flush() {
            if (buffer.isNotEmpty()) {
                chunks.add(block.copy(text = buffer.toString()))
                buffer = StringBuilder()
            }
        }

        for (para in paragraphs) {
            var remaining = para
            while (remaining.isNotEmpty()) {
                val candidate = if (buffer.isEmpty()) remaining else "${buffer}\n$remaining"
                if (measureBlockHeight(block.copy(text = candidate)) <= maxHeightPerPage) {
                    buffer = StringBuilder(candidate)
                    remaining = ""
                } else if (buffer.isNotEmpty()) {
                    flush()
                } else {
                    // Single paragraph exceeds a full page: binary search the largest fitting prefix.
                    var low = 1
                    var high = remaining.length
                    var best = 1
                    while (low <= high) {
                        val mid = (low + high) / 2
                        val probe = block.copy(text = remaining.substring(0, mid))
                        if (measureBlockHeight(probe) <= maxHeightPerPage) {
                            best = mid
                            low = mid + 1
                        } else {
                            high = mid - 1
                        }
                    }
                    chunks.add(block.copy(text = remaining.substring(0, best)))
                    remaining = remaining.substring(best)
                }
            }
        }
        flush()
        return chunks.ifEmpty { listOf(block) }
    }

    internal fun formatTimestamp(epochMs: Long, pattern: String, timeZone: TimeZone = TimeZone.getDefault()): String {
        val formatter = SimpleDateFormat(pattern, Locale.US).apply { this.timeZone = timeZone }
        return formatter.format(Date(epochMs.coerceAtLeast(0L)))
    }

    /** Neutral clock-style duration (mm:ss or h:mm:ss) shared by history list/detail/export. */
    internal fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(Locale.US, hours, minutes, seconds)
        } else {
            "%02d:%02d".format(Locale.US, minutes, seconds)
        }
    }

    internal fun kindLabel(kind: InterviewSessionKind, useChinese: Boolean): String = when (kind) {
        InterviewSessionKind.LIVE -> if (useChinese) "实战面试" else "Live Interview"
        InterviewSessionKind.MOCK -> if (useChinese) "模拟面试" else "Mock Interview"
    }

    internal fun candidateSourceLabel(source: CandidateAnswerSource, useChinese: Boolean): String = when (source) {
        CandidateAnswerSource.NONE -> if (useChinese) "未记录" else "None"
        CandidateAnswerSource.MANUAL_SUPPLEMENT -> if (useChinese) "手动补录" else "Manual supplement"
        CandidateAnswerSource.MOCK_USER_ANSWER -> if (useChinese) "模拟作答" else "Mock interview answer"
        CandidateAnswerSource.VERIFIED_SELF_TRANSCRIPT -> if (useChinese) "已确认本人转写" else "Confirmed self transcript"
    }

    internal fun evidenceLabel(status: AnswerEvidenceStatus, useChinese: Boolean): String = when (status) {
        AnswerEvidenceStatus.RECORDED -> if (useChinese) "有本人回答证据" else "Candidate answer recorded"
        AnswerEvidenceStatus.NO_EVIDENCE -> if (useChinese) "无本人作答证据" else "No candidate answer evidence"
    }

    internal fun spokenStyleLabel(styleWire: String, useChinese: Boolean): String = when (styleWire.trim().lowercase(Locale.ROOT)) {
        EnglishSpokenStyle.SIMPLE_SPOKEN.wireValue -> if (useChinese) "简单口语" else "Simple Spoken"
        EnglishSpokenStyle.NATURAL.wireValue -> if (useChinese) "自然口语" else "Natural"
        EnglishSpokenStyle.PROFESSIONAL.wireValue -> if (useChinese) "专业表达" else "Professional"
        else -> ""
    }

    internal fun transcriptSourceLabel(source: TranscriptEntrySource, useChinese: Boolean): String = when (source) {
        TranscriptEntrySource.LOCAL_ASR -> if (useChinese) "本地 SenseVoice" else "Local SenseVoice"
        TranscriptEntrySource.DOUBAO_ASR -> if (useChinese) "豆包转写" else "Doubao ASR"
        TranscriptEntrySource.DEEPSEEK_ASR -> if (useChinese) "DeepSeek 转写" else "DeepSeek ASR"
        TranscriptEntrySource.QWEN_ASR -> if (useChinese) "千问转写" else "Qwen ASR"
        TranscriptEntrySource.FUN_ASR -> if (useChinese) "Fun-ASR 转写" else "Fun-ASR ASR"
        TranscriptEntrySource.TENCENT_ASR -> if (useChinese) "腾讯云转写" else "Tencent ASR"
        TranscriptEntrySource.MANUAL_INPUT -> if (useChinese) "手动输入" else "Manual Input"
        TranscriptEntrySource.MOCK_MIC -> if (useChinese) "模拟面试麦克风" else "Mock Mic"
    }

    internal fun speakerLabel(speaker: SpeakerIdentity, useChinese: Boolean): String = when (speaker) {
        SpeakerIdentity.SELF -> if (useChinese) "本人" else "Self"
        SpeakerIdentity.OTHER -> if (useChinese) "对方" else "Interviewer"
        SpeakerIdentity.UNCERTAIN -> if (useChinese) "未区分" else "Uncertain"
    }
}

/**
 * Renders paginated A4 Chinese/English PDFs using Android's native [PdfDocument] and [StaticLayout]
 * with system CJK-capable fonts (no external font download, zero storage permissions needed via SAF).
 */
internal object HistoryPdfExporter {
    private const val PAGE_WIDTH = 595 // A4 width in PostScript points (72 dpi)
    private const val PAGE_HEIGHT = 842 // A4 height in PostScript points
    private const val MARGIN_X = 40
    private const val MARGIN_TOP = 42
    private const val MARGIN_BOTTOM = 46
    private const val CONTENT_WIDTH = PAGE_WIDTH - MARGIN_X * 2
    private const val CONTENT_HEIGHT = PAGE_HEIGHT - MARGIN_TOP - MARGIN_BOTTOM
    private const val BLOCK_SPACING = 10

    fun writePdf(
        session: InterviewHistorySession,
        output: OutputStream,
        useChinese: Boolean = true,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Int {
        val blocks = InterviewHistoryExporter.buildPdfBlocks(session, useChinese, timeZone)
        val paints = createPaints()

        fun buildLayout(block: PdfDocumentBlock): StaticLayout {
            val paint = paints.getValue(block.style)
            val width = if (block.style == PdfBlockStyle.CALLOUT) CONTENT_WIDTH - 16 else CONTENT_WIDTH
            return StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2.5f, 1.15f)
                .setIncludePad(false)
                .build()
        }

        val pages = InterviewHistoryExporter.planPages(
            blocks = blocks,
            maxHeightPerPage = CONTENT_HEIGHT,
            measureBlockHeight = { block ->
                val extraPadding = if (block.style == PdfBlockStyle.CALLOUT) 14 else 0
                buildLayout(block).height + extraPadding
            },
            blockSpacing = BLOCK_SPACING,
        )

        val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(113, 110, 120)
            textSize = 9.5f
            typeface = Typeface.DEFAULT
        }
        val calloutBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(245, 242, 250)
            style = Paint.Style.FILL
        }
        val calloutBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(215, 206, 232)
            style = Paint.Style.STROKE
            strokeWidth = 1f
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(227, 222, 212)
            strokeWidth = 0.8f
        }

        val document = PdfDocument()
        try {
            pages.forEach { planned ->
                val pageInfo = PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, planned.pageNumber).create()
                val page = document.startPage(pageInfo)
                val canvas = page.canvas
                var y = MARGIN_TOP.toFloat()

                planned.blocks.forEach { block ->
                    val layout = buildLayout(block)
                    if (block.style == PdfBlockStyle.CALLOUT) {
                        val boxHeight = layout.height + 14f
                        canvas.drawRoundRect(
                            MARGIN_X.toFloat(),
                            y,
                            (PAGE_WIDTH - MARGIN_X).toFloat(),
                            y + boxHeight,
                            6f,
                            6f,
                            calloutBgPaint,
                        )
                        canvas.drawRoundRect(
                            MARGIN_X.toFloat(),
                            y,
                            (PAGE_WIDTH - MARGIN_X).toFloat(),
                            y + boxHeight,
                            6f,
                            6f,
                            calloutBorderPaint,
                        )
                        canvas.save()
                        canvas.translate(MARGIN_X + 8f, y + 7f)
                        layout.draw(canvas)
                        canvas.restore()
                        y += boxHeight + BLOCK_SPACING
                    } else {
                        if (block.style == PdfBlockStyle.HEADING && y > MARGIN_TOP + 12f) {
                            canvas.drawLine(MARGIN_X.toFloat(), y - 4f, (PAGE_WIDTH - MARGIN_X).toFloat(), y - 4f, dividerPaint)
                        }
                        canvas.save()
                        canvas.translate(MARGIN_X.toFloat(), y)
                        layout.draw(canvas)
                        canvas.restore()
                        y += layout.height + BLOCK_SPACING
                    }
                }

                // Page footer with page counter
                val footerText = if (useChinese) {
                    "第 ${planned.pageNumber} / ${planned.totalPages} 页 · InterviewAssistant"
                } else {
                    "Page ${planned.pageNumber} / ${planned.totalPages} · InterviewAssistant"
                }
                val footerWidth = footerPaint.measureText(footerText)
                canvas.drawText(
                    footerText,
                    (PAGE_WIDTH - MARGIN_X - footerWidth).coerceAtLeast(MARGIN_X.toFloat()),
                    (PAGE_HEIGHT - 20).toFloat(),
                    footerPaint,
                )
                document.finishPage(page)
            }
            document.writeTo(output)
            output.flush()
            return pages.size
        } finally {
            document.close()
        }
    }

    private fun createPaints(): Map<PdfBlockStyle, TextPaint> = mapOf(
        PdfBlockStyle.TITLE to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(28, 29, 34)
            textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        },
        PdfBlockStyle.HEADING to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(98, 84, 146)
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        },
        PdfBlockStyle.SUBHEADING to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(28, 29, 34)
            textSize = 11.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        },
        PdfBlockStyle.BODY to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(40, 42, 48)
            textSize = 10.5f
            typeface = Typeface.DEFAULT
        },
        PdfBlockStyle.META to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(100, 98, 108)
            textSize = 9.5f
            typeface = Typeface.DEFAULT
        },
        PdfBlockStyle.CALLOUT to TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(42, 38, 56)
            textSize = 10f
            typeface = Typeface.DEFAULT
        },
    )
}
