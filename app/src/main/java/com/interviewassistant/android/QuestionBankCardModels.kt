package com.interviewassistant.android

/**
 * Read-only flashcard projection of an existing question-bank document stored in the local
 * knowledge base. Nothing here creates a second copy of the question bank; the card screen always
 * parses the current [KnowledgeLibrary] documents.
 */
internal data class QuestionBankCardQuestion(
    val id: String,
    val question: String,
    val answer: String = "",
    val difficulty: String = "",
    val tags: List<String> = emptyList(),
    val locator: String = "",
    val attribution: String = "",
)

internal data class QuestionBankCard(
    val libraryId: String,
    val libraryName: String,
    val documentId: String,
    val title: String,
    val language: String = "",
    val questions: List<QuestionBankCardQuestion> = emptyList(),
) {
    val key: String get() = questionBankCardBankKey(libraryId, documentId)
}

/**
 * One mastery entry for a single question in one question bank. The key intentionally includes
 * libraryId and documentId so different libraries never merge mastery even when they contain the
 * same question text or source question id.
 */
internal data class QuestionBankCardMasteryRecord(
    val libraryId: String,
    val documentId: String,
    val questionId: String,
    val mastery: StudyMastery = StudyMastery.NEW,
    val updatedAt: Long = 0L,
)

internal data class QuestionBankCardSnapshot(
    val records: Map<String, QuestionBankCardMasteryRecord> = emptyMap(),
)

internal data class QuestionBankCardUiState(
    val records: Map<String, QuestionBankCardMasteryRecord> = emptyMap(),
    val lastError: String? = null,
    val storageCorrupted: Boolean = false,
)

internal data class QuestionBankCardMasteryCounts(
    val total: Int = 0,
    val newCount: Int = 0,
    val learningCount: Int = 0,
    val masteredCount: Int = 0,
)

internal sealed interface QuestionBankCardLoadResult {
    data class Loaded(val snapshot: QuestionBankCardSnapshot) : QuestionBankCardLoadResult
    data class Corrupted(val reason: String) : QuestionBankCardLoadResult
}

internal interface QuestionBankCardRepository {
    fun load(): QuestionBankCardLoadResult
    fun save(snapshot: QuestionBankCardSnapshot)
    fun resetStorage()
}

internal fun questionBankCardBankKey(libraryId: String, documentId: String): String =
    "$libraryId\u0000$documentId"

internal fun questionBankCardRecordKey(
    libraryId: String,
    documentId: String,
    questionId: String,
): String = "$libraryId\u0000$documentId\u0000$questionId"

internal fun QuestionBankCardUiState.masteryOf(
    libraryId: String,
    documentId: String,
    questionId: String,
): StudyMastery = records[questionBankCardRecordKey(libraryId, documentId, questionId)]?.mastery
    ?: StudyMastery.NEW

internal fun QuestionBankCardUiState.countsFor(bank: QuestionBankCard): QuestionBankCardMasteryCounts {
    var newCount = 0
    var learningCount = 0
    var masteredCount = 0
    bank.questions.forEach { question ->
        when (masteryOf(bank.libraryId, bank.documentId, question.id)) {
            StudyMastery.NEW -> newCount += 1
            StudyMastery.LEARNING -> learningCount += 1
            StudyMastery.MASTERED -> masteredCount += 1
        }
    }
    return QuestionBankCardMasteryCounts(
        total = bank.questions.size,
        newCount = newCount,
        learningCount = learningCount,
        masteredCount = masteredCount,
    )
}

internal fun QuestionBankCardUiState.toSnapshot(): QuestionBankCardSnapshot =
    QuestionBankCardSnapshot(records = records)

internal fun QuestionBankCardSnapshot.toUiState(
    lastError: String? = null,
    storageCorrupted: Boolean = false,
): QuestionBankCardUiState = QuestionBankCardUiState(
    records = records,
    lastError = lastError,
    storageCorrupted = storageCorrupted,
)

/**
 * Parses existing question-bank documents into card questions. Long questions may be split into
 * several knowledge chunks; chunks sharing the same base locator and heading are merged back into
 * one question, removing the repeated heading prefix and chunk overlap introduced by the chunker.
 */
internal object QuestionBankCardParser {
    private val questionMarker = Regex("(?:^|\\n)[ \\t]*问题[：:][ \\t]*")
    private val answerMarker = Regex("(?:^|\\n)[ \\t]*答案[：:][ \\t]*")
    private val questionSectionEnd = Regex("(?:^|\\n)[ \\t]*(?:同义问法|答案)[：:]")
    private val locatorPrefix = Regex("""^题目\s*#(\d+)\s*(?:\(([^)]+)\))?""")
    private val knownDifficulties = setOf("easy", "medium", "hard")

    fun collectBanks(libraries: List<KnowledgeLibrary>): List<QuestionBankCard> {
        val result = ArrayList<QuestionBankCard>()
        libraries.forEach { library ->
            library.documents.forEach { document ->
                if (!isQuestionBankDocument(document)) return@forEach
                val card = parseDocument(library, document)
                if (card != null && card.questions.isNotEmpty()) result += card
            }
        }
        return result
    }

    fun isQuestionBankDocument(document: KnowledgeDocument): Boolean {
        if (document.metadata["format"].orEmpty().trim().equals("question-bank-json", ignoreCase = true)) {
            return true
        }
        return document.chunks.any { chunk ->
            val text = chunk.text
            chunk.locator.trimStart().startsWith("题目 #") &&
                (text.contains("问题：") || text.contains("问题:"))
        }
    }

    private data class MutableGroup(
        var heading: String,
        var locator: String,
        var attribution: String,
        val text: StringBuilder = StringBuilder(),
        var firstChunkIndex: Int = Int.MAX_VALUE,
    )

    private fun parseDocument(library: KnowledgeLibrary, document: KnowledgeDocument): QuestionBankCard? {
        val chunks = document.chunks.sortedBy { it.chunkIndex }
        if (chunks.isEmpty()) return null
        val groups = LinkedHashMap<String, MutableGroup>()
        chunks.forEachIndexed { index, chunk ->
            val hasFragmentLocator = chunk.locator.contains("片段")
            val locatorBase = if (hasFragmentLocator) {
                chunk.locator.substringBefore("片段").trim().trimEnd('·', ' ').trim()
            } else {
                chunk.locator.trim()
            }
            val groupKey = if (locatorBase.isNotBlank()) {
                "$locatorBase\u0000${chunk.heading}"
            } else {
                "chunk\u0000${chunk.id}\u0000$index"
            }
            val existing = groups[groupKey]
            if (existing == null) {
                val group = MutableGroup(
                    heading = chunk.heading.trim(),
                    locator = locatorBase,
                    attribution = chunk.attribution.trim(),
                    firstChunkIndex = chunk.chunkIndex,
                )
                appendChunkText(group, chunk.text, chunk.heading)
                groups[groupKey] = group
            } else {
                if (existing.heading.isBlank() && chunk.heading.isNotBlank()) {
                    existing.heading = chunk.heading.trim()
                }
                if (existing.locator.isBlank() && locatorBase.isNotBlank()) {
                    existing.locator = locatorBase
                }
                if (existing.attribution.isBlank() && chunk.attribution.isNotBlank()) {
                    existing.attribution = chunk.attribution.trim()
                }
                appendChunkText(existing, chunk.text, chunk.heading)
            }
        }
        val seenIds = HashSet<String>()
        val questions = ArrayList<QuestionBankCardQuestion>()
        groups.values
            .sortedBy { it.firstChunkIndex }
            .forEach { group ->
                val content = group.text.toString().trim()
                if (content.isBlank()) return@forEach
                val parsed = parseQuestionAndAnswer(content, group.heading, group.attribution) ?: return@forEach
                val stableId = stableQuestionId(group.locator, parsed.question, seenIds)
                val metadata = parseLocatorMetadata(group.locator)
                questions += QuestionBankCardQuestion(
                    id = stableId,
                    question = parsed.question,
                    answer = parsed.answer,
                    difficulty = metadata.difficulty,
                    tags = metadata.tags,
                    locator = group.locator,
                    attribution = group.attribution,
                )
            }
        if (questions.isEmpty()) return null
        return QuestionBankCard(
            libraryId = library.id,
            libraryName = library.name,
            documentId = document.id,
            title = document.title.ifBlank { library.name },
            language = document.metadata["language"].orEmpty(),
            questions = questions,
        )
    }

    private fun appendChunkText(group: MutableGroup, rawText: String, heading: String) {
        var next = rawText.trim()
        val cleanHeading = heading.trim()
        if (cleanHeading.isNotEmpty() && next.startsWith(cleanHeading)) {
            val remainder = next.substring(cleanHeading.length)
            // The chunker prepends the heading followed by a newline; a chunk whose whole body is
            // the heading itself must not be erased.
            if (remainder.startsWith("\n") || remainder.startsWith("\r\n")) {
                next = remainder.trimStart('\n', '\r', ' ', '\t')
            }
        }
        if (next.isBlank()) return
        val existing = group.text.toString()
        if (existing.isBlank()) {
            group.text.append(next)
            return
        }
        val expectedOverlap = expectedChunkOverlap(existing)
        val overlap = when {
            expectedOverlap.isNotEmpty() && next.startsWith(expectedOverlap) -> expectedOverlap.length
            else -> longestSuffixPrefixOverlap(existing, next)
        }
        val remainder = if (overlap > 0) next.substring(overlap).trimStart('\n', '\r') else next
        if (remainder.isBlank()) return
        if (group.text.isNotEmpty() && !group.text.endsWith("\n")) group.text.append('\n')
        group.text.append(remainder)
    }

    /**
     * Mirrors the knowledge chunker's overlap-tail rule (last 80 chars, split at a sentence or
     * line boundary when one is far enough from the end). Older chunks that do not follow this
     * exact rule fall back to a conservative longest suffix/prefix match.
     */
    private fun expectedChunkOverlap(existing: String): String {
        val trimmed = existing.trim()
        val max = KnowledgeTextLimits.CHUNK_OVERLAP_CHARS
        if (trimmed.length <= max) return ""
        val candidate = trimmed.takeLast(max)
        val boundary = candidate.indexOfFirst { it == '\n' || it == '。' || it == '.' }.let { index ->
            if (index >= 0 && index < candidate.length - 12) index + 1 else 0
        }
        return candidate.substring(boundary).trim()
    }

    private fun longestSuffixPrefixOverlap(existing: String, next: String): Int {
        val maxOverlap = minOf(
            KnowledgeTextLimits.CHUNK_OVERLAP_CHARS + 24,
            existing.length,
            next.length,
        )
        for (length in maxOverlap downTo 12) {
            if (existing.regionMatches(existing.length - length, next, 0, length)) return length
        }
        return 0
    }

    private data class ParsedQuestion(
        val question: String,
        val answer: String,
    )

    private fun parseQuestionAndAnswer(
        content: String,
        heading: String,
        attribution: String,
    ): ParsedQuestion? {
        val questionMatch = questionMarker.find(content)
        val answerMatch = answerMarker.find(content)
        val question: String
        val answer: String
        if (questionMatch != null) {
            val questionStart = questionMatch.range.last + 1
            val questionEnd = answerMatch?.range?.first ?: content.length
            var questionBlock = content.substring(questionStart, questionEnd)
            val aliasEnd = questionSectionEnd.find(questionBlock)
            if (aliasEnd != null) questionBlock = questionBlock.substring(0, aliasEnd.range.first)
            question = questionBlock.trim()
            answer = if (answerMatch != null) {
                extractAnswer(content.substring(answerMatch.range.last + 1), attribution)
            } else {
                ""
            }
        } else {
            // Tolerate question-bank documents that only carry a question heading or plain text.
            question = heading.ifBlank {
                content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
            }
            answer = ""
        }
        if (question.isBlank()) return null
        return ParsedQuestion(question = question, answer = answer)
    }

    /**
     * The question-bank parser appends optional sections after the raw answer in a fixed order:
     * key points, follow-ups, references and attribution, each introduced by a known marker.
     * Because raw answers may themselves contain lines such as "要点：" (and the chunker collapses
     * blank lines), the generated suffix is removed from the end in reverse order instead of
     * cutting at the first marker. That keeps the original answer intact for every bundled bank
     * while still hiding the parser-appended metadata sections.
     */
    private fun extractAnswer(rawBlock: String, attribution: String): String {
        var block = rawBlock.trim()
        val cleanAttribution = attribution.trim()
        if (cleanAttribution.isNotEmpty()) {
            val suffix = "\n$cleanAttribution"
            block = when {
                block.endsWith(suffix) -> block.removeSuffix(suffix).trimEnd()
                block == cleanAttribution -> ""
                else -> {
                    val attributionStart = block.lastIndexOf("\n来源：")
                    if (attributionStart >= 0) block.substring(0, attributionStart).trimEnd() else block
                }
            }
        }
        var end = block.length
        val order = listOf("要点", "追问", "参考链接")
        var lastLabelIndex = -1
        var lastStart = -1
        order.forEachIndexed { index, label ->
            val start = lastSectionMarkerStart(block, end, label)
            if (start > lastStart) {
                lastStart = start
                lastLabelIndex = index
            }
        }
        if (lastStart >= 0) {
            end = lastStart
            for (index in lastLabelIndex - 1 downTo 0) {
                val start = lastSectionMarkerStart(block, end, order[index])
                if (start >= 0) end = start
            }
        }
        return block.substring(0, end).trimEnd()
    }

    private fun lastSectionMarkerStart(block: String, end: Int, label: String): Int {
        if (end <= 0) return -1
        val marker = "$label：\n- "
        val head = block.substring(0, end)
        if (head.startsWith(marker)) return 0
        val index = head.lastIndexOf("\n$marker")
        return if (index >= 0) index + 1 else -1
    }

    private data class LocatorMetadata(
        val difficulty: String = "",
        val tags: List<String> = emptyList(),
    )

    private fun parseLocatorMetadata(locator: String): LocatorMetadata {
        val prefix = locatorPrefix.find(locator.trim())
        val remainder = if (prefix != null) locator.trim().substring(prefix.range.last + 1) else locator.trim()
        val segments = remainder.split('·').map { it.trim() }.filter { it.isNotBlank() }
        val tags = ArrayList<String>()
        val nonTagSegments = ArrayList<String>()
        segments.forEach { segment ->
            if (segment.startsWith("标签：") || segment.startsWith("标签:")) {
                segment.substringAfter("标签").trimStart('：', ':', ' ')
                    .split(',', '，', '、')
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .forEach { if (it !in tags) tags += it }
            } else {
                nonTagSegments += segment
            }
        }
        val difficulty = when {
            nonTagSegments.size >= 2 -> nonTagSegments[1]
            nonTagSegments.size == 1 && nonTagSegments[0].lowercase() in knownDifficulties -> nonTagSegments[0]
            else -> ""
        }
        return LocatorMetadata(difficulty = difficulty, tags = tags)
    }

    private fun stableQuestionId(locator: String, question: String, seenIds: MutableSet<String>): String {
        val explicit = locatorPrefix.find(locator.trim())?.groupValues?.getOrNull(2)?.trim().orEmpty()
        val base = if (explicit.isNotBlank()) {
            explicit.take(120)
        } else {
            "q-${KnowledgeHashing.sha256(KnowledgeHashing.normalizeForHash(question)).take(24)}"
        }
        if (seenIds.add(base)) return base
        val hash = KnowledgeHashing.sha256(KnowledgeHashing.normalizeForHash(question)).take(8)
        var candidate = "$base-$hash"
        var suffix = 2
        while (!seenIds.add(candidate)) {
            candidate = "$base-$hash-$suffix"
            suffix += 1
        }
        return candidate
    }
}
