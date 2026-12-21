package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class MockInterviewStage { SETUP, GENERATING, ANSWERING, EVALUATING, REPORT }

internal enum class MockInterviewInterviewerRole(val wire: String) {
    TECHNICAL("technical"),
    HR("hr"),
    HIRING_MANAGER("hiring_manager"),
    PEER("peer");

    companion object {
        fun fromWire(value: String?): MockInterviewInterviewerRole =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: TECHNICAL
    }
}

internal enum class MockInterviewDifficulty(val wire: String) {
    JUNIOR("junior"),
    INTERMEDIATE("intermediate"),
    SENIOR("senior");

    companion object {
        fun fromWire(value: String?): MockInterviewDifficulty =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: INTERMEDIATE
    }
}

internal enum class MockInterviewPressureMode(val wire: String) {
    NORMAL("normal"),
    PRESSURE("pressure");

    companion object {
        fun fromWire(value: String?): MockInterviewPressureMode =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() } ?: NORMAL
    }
}

internal data class MockInterviewSettings(
    val role: String = "",
    val questionCount: Int = 10,
    val language: String = "zh-CN",
    val jobDescription: String = "",
    val resumeId: String? = null,
    val projectIds: List<String> = emptyList(),
    val interviewerRole: MockInterviewInterviewerRole = MockInterviewInterviewerRole.TECHNICAL,
    val difficulty: MockInterviewDifficulty = MockInterviewDifficulty.INTERMEDIATE,
    val pressureMode: MockInterviewPressureMode = MockInterviewPressureMode.NORMAL,
    val fullVoiceMode: Boolean = false,
    val ttsEnabled: Boolean = true,
) {
    init {
        require(questionCount in setOf(5, 10, 20)) { "题目数量只能是 5、10 或 20" }
        require(language in setOf("zh-CN", "en")) { "面试语言只能是中文或英语" }
    }
}

internal const val MOCK_INTERVIEW_SOURCE_AI = "ai"
internal const val MOCK_INTERVIEW_SOURCE_RESUME = "resume"
internal const val MOCK_INTERVIEW_SOURCE_PROJECT = "project"
internal const val MOCK_INTERVIEW_SOURCE_JD = "jd"
internal const val MOCK_INTERVIEW_SOURCE_KNOWLEDGE = "knowledge"
internal const val MOCK_INTERVIEW_SOURCE_QUESTION_BANK = "question_bank"
internal const val MOCK_INTERVIEW_SOURCE_FOLLOW_UP = "follow_up"
internal const val MOCK_INTERVIEW_SOURCE_STUDY_BOOK = "study_book"
internal val MOCK_INTERVIEW_SOURCES = setOf(
    MOCK_INTERVIEW_SOURCE_AI, MOCK_INTERVIEW_SOURCE_RESUME, MOCK_INTERVIEW_SOURCE_PROJECT,
    MOCK_INTERVIEW_SOURCE_JD, MOCK_INTERVIEW_SOURCE_KNOWLEDGE, MOCK_INTERVIEW_SOURCE_QUESTION_BANK,
    MOCK_INTERVIEW_SOURCE_FOLLOW_UP, MOCK_INTERVIEW_SOURCE_STUDY_BOOK,
)

internal data class MockInterviewQuestion(
    val id: String,
    val text: String,
    val category: String,
    val parentQuestionId: String? = null,
    val source: String = MOCK_INTERVIEW_SOURCE_AI,
) {
    val isFollowUp: Boolean get() = !parentQuestionId.isNullOrBlank()
}

internal data class MockInterviewScoreDimensions(
    val technical: Int,
    val logic: Int,
    val communication: Int,
    val jobFit: Int,
) {
    init {
        require(technical in 0..100 && logic in 0..100 && communication in 0..100 && jobFit in 0..100) {
            "评分维度必须在 0 到 100 之间"
        }
    }
}

internal val MOCK_INTERVIEW_WEAKNESS_DIMENSIONS = setOf("technical", "logic", "communication", "jobFit", "general")

internal data class MockInterviewWeakness(
    val id: String,
    val dimension: String,
    val label: String,
    val evidence: String,
)

internal data class MockInterviewSourceReference(
    val title: String,
    val origin: String,
)

internal data class MockInterviewAnswer(val questionId: String, val draft: String, val transcript: String = "")
internal data class MockInterviewAnswerReport(
    val questionId: String,
    val score: Int,
    val feedback: String,
    val suggestedAnswer: String,
    val dimensions: MockInterviewScoreDimensions? = null,
    val expressionFeedback: String = "",
)
internal data class MockInterviewRagReference(
    val bindingKey: String,
    val context: String,
    val sources: List<RemoteQuestionSource>,
    val localSources: List<MockInterviewSourceReference> = emptyList(),
    val localContext: String = "",
)
internal data class MockInterviewReport(
    val overallScore: Int,
    val summary: String,
    val strengths: List<String>,
    val improvements: List<String>,
    val answers: List<MockInterviewAnswerReport>,
    val dimensions: MockInterviewScoreDimensions? = null,
    val weaknesses: List<MockInterviewWeakness> = emptyList(),
)
internal data class MockInterviewSession(
    val id: String = UUID.randomUUID().toString(),
    val settings: MockInterviewSettings = MockInterviewSettings(),
    val stage: MockInterviewStage = MockInterviewStage.SETUP,
    val questions: List<MockInterviewQuestion> = emptyList(),
    val answers: Map<String, String> = emptyMap(),
    val report: MockInterviewReport? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val ragReference: MockInterviewRagReference? = null,
    val trainingFocus: MockInterviewWeakness? = null,
) {
    fun withAnswerDraft(questionId: String, draft: String) = copy(
        answers = answers + (questionId to draft), report = null, updatedAt = System.currentTimeMillis(),
    )

    fun retryAt(nextStage: MockInterviewStage) = copy(stage = nextStage, updatedAt = System.currentTimeMillis())
}

internal fun mockInterviewMaxFollowUps(settings: MockInterviewSettings): Int =
    if (settings.pressureMode == MockInterviewPressureMode.PRESSURE) 2 else 1

internal fun mockInterviewFollowUpRootId(question: MockInterviewQuestion): String =
    question.parentQuestionId?.takeIf(String::isNotBlank) ?: question.id

internal fun mockInterviewExistingFollowUps(
    questions: List<MockInterviewQuestion>,
    question: MockInterviewQuestion,
): Int {
    val root = mockInterviewFollowUpRootId(question)
    return questions.count { item ->
        item.id != root && mockInterviewFollowUpRootId(item) == root
    }
}

internal fun mockInterviewFollowUpEligible(
    session: MockInterviewSession,
    questionId: String,
): Boolean {
    val question = session.questions.firstOrNull { it.id == questionId } ?: return false
    if (session.answers[questionId].isNullOrBlank()) return false
    if (session.questions.size >= 60) return false
    return mockInterviewExistingFollowUps(session.questions, question) < mockInterviewMaxFollowUps(session.settings)
}

internal fun mockInterviewNewFollowUpId(session: MockInterviewSession, parent: MockInterviewQuestion): String {
    val root = mockInterviewFollowUpRootId(parent)
    val base = "${root.take(28)}_f${mockInterviewExistingFollowUps(session.questions, parent) + 1}"
    var candidate = base
    var suffix = 2
    while (session.questions.any { it.id == candidate }) {
        candidate = "${base}_$suffix"
        suffix++
    }
    return candidate.take(40)
}

internal fun mockInterviewSessionForWeaknessTraining(
    session: MockInterviewSession,
    weakness: MockInterviewWeakness,
): MockInterviewSession = MockInterviewSession(
    settings = session.settings,
    stage = MockInterviewStage.GENERATING,
    trainingFocus = weakness,
)

internal fun mockInterviewSessionForGeneration(session: MockInterviewSession): MockInterviewSession =
    if (session.questions.isEmpty() && session.answers.isEmpty() && session.report == null) {
        session.copy(stage = MockInterviewStage.GENERATING)
    } else {
        MockInterviewSession(
            settings = session.settings,
            stage = MockInterviewStage.GENERATING,
            trainingFocus = session.trainingFocus,
        )
    }

internal fun mockInterviewFollowUpInsertionIndex(
    questions: List<MockInterviewQuestion>,
    parent: MockInterviewQuestion,
): Int {
    val root = mockInterviewFollowUpRootId(parent)
    val rootIndex = questions.indexOfFirst { mockInterviewFollowUpRootId(it) == root }
    if (rootIndex < 0) return questions.size
    var index = rootIndex
    while (index + 1 < questions.size && mockInterviewFollowUpRootId(questions[index + 1]) == root) index++
    return index + 1
}

internal fun mockInterviewInsertFollowUp(
    session: MockInterviewSession,
    parent: MockInterviewQuestion,
    followUp: MockInterviewQuestion,
): MockInterviewSession {
    val index = mockInterviewFollowUpInsertionIndex(session.questions, parent)
    val updated = session.questions.toMutableList().apply { add(index, followUp) }
    return session.copy(questions = updated, updatedAt = System.currentTimeMillis())
}

internal data class MockInterviewFollowUpApplyResult(
    val session: MockInterviewSession,
    val followUpId: String,
    val followUpIndex: Int,
    val resultingQuestionIndex: Int,
    val focusFollowUp: Boolean,
)

internal enum class MockInterviewFollowUpRejection(val notice: String) {
    SESSION_FULL("本场题目已达 60 题上限，未添加本次追问。"),
    ROOT_LIMIT("这道题的追问次数已达上限，未添加本次追问。"),
}

internal sealed interface MockInterviewFollowUpApplyOutcome {
    data class Applied(val result: MockInterviewFollowUpApplyResult) : MockInterviewFollowUpApplyOutcome
    data class Rejected(val reason: MockInterviewFollowUpRejection) : MockInterviewFollowUpApplyOutcome
    data object Ignored : MockInterviewFollowUpApplyOutcome
}

/**
 * Applies a completed follow-up callback to [session] using the root attribution carried by
 * [request], re-validating the latest session state at delivery time so concurrent or
 * out-of-order callbacks can never exceed the 60-question session cap or the per-root follow-up
 * limit. Returns null when the callback belongs to another session or the session is no longer
 * answering, so late callbacks are isolated. The current question is tracked by ID because an
 * out-of-order follow-up for an earlier root can shift the indices of later questions.
 */
internal fun mockInterviewApplyFollowUp(
    session: MockInterviewSession,
    request: MockInterviewFollowUpRequest,
    raw: MockInterviewQuestion,
    currentQuestionId: String?,
    currentQuestionIndex: Int,
): MockInterviewFollowUpApplyResult? =
    (mockInterviewApplyFollowUpOutcome(session, request, raw, currentQuestionId, currentQuestionIndex)
        as? MockInterviewFollowUpApplyOutcome.Applied)?.result

internal fun mockInterviewApplyFollowUpOutcome(
    session: MockInterviewSession,
    request: MockInterviewFollowUpRequest,
    raw: MockInterviewQuestion,
    currentQuestionId: String?,
    currentQuestionIndex: Int,
): MockInterviewFollowUpApplyOutcome {
    if (session.id != request.sessionId || session.stage != MockInterviewStage.ANSWERING) {
        return MockInterviewFollowUpApplyOutcome.Ignored
    }
    val parent = session.questions.firstOrNull { it.id == request.parentQuestionId }
        ?: return MockInterviewFollowUpApplyOutcome.Ignored
    val root = session.questions.firstOrNull { it.id == request.rootId }
        ?: return MockInterviewFollowUpApplyOutcome.Ignored
    if (mockInterviewFollowUpRootId(parent) != request.rootId || mockInterviewFollowUpRootId(root) != request.rootId) {
        return MockInterviewFollowUpApplyOutcome.Ignored
    }
    // The answer that produced this request must still be the current answer for its parent.
    // Stale responses are ignored rather than applied, rejected with a cap notice, or allowed
    // to affect another root.
    if (request.answerSnapshot != null &&
        session.answers[request.parentQuestionId].orEmpty() != request.answerSnapshot) {
        return MockInterviewFollowUpApplyOutcome.Ignored
    }
    if (session.questions.size >= 60) {
        return MockInterviewFollowUpApplyOutcome.Rejected(MockInterviewFollowUpRejection.SESSION_FULL)
    }
    if (mockInterviewExistingFollowUps(session.questions, parent) >= mockInterviewMaxFollowUps(session.settings)) {
        return MockInterviewFollowUpApplyOutcome.Rejected(MockInterviewFollowUpRejection.ROOT_LIMIT)
    }
    val followUpId = mockInterviewNewFollowUpId(session, parent)
    val followUp = raw.copy(
        id = followUpId,
        parentQuestionId = request.rootId,
        source = MOCK_INTERVIEW_SOURCE_FOLLOW_UP,
    )
    val updated = mockInterviewInsertFollowUp(session, parent, followUp)
    val followUpIndex = updated.questions.indexOfFirst { it.id == followUpId }
    if (followUpIndex < 0) return MockInterviewFollowUpApplyOutcome.Ignored
    val focusFollowUp = currentQuestionId == parent.id
    val resultingQuestionIndex = if (focusFollowUp) {
        followUpIndex
    } else {
        updated.questions.indexOfFirst { it.id == currentQuestionId }.takeIf { it >= 0 } ?: currentQuestionIndex
    }
    return MockInterviewFollowUpApplyOutcome.Applied(
        MockInterviewFollowUpApplyResult(
            session = updated,
            followUpId = followUpId,
            followUpIndex = followUpIndex,
            resultingQuestionIndex = resultingQuestionIndex,
            focusFollowUp = focusFollowUp,
        ),
    )
}

internal fun mockInterviewNextQuestionIndex(
    questions: List<MockInterviewQuestion>,
    fromIndex: Int,
): Int? = if (fromIndex + 1 in questions.indices) fromIndex + 1 else null

internal fun mockInterviewNextUnansweredIndex(
    session: MockInterviewSession,
    fromIndex: Int,
): Int? {
    val after = (fromIndex + 1 until session.questions.size).toList()
    val before = (0..fromIndex.coerceAtMost(session.questions.lastIndex)).toList()
    return (after + before).firstOrNull { index ->
        session.answers[session.questions[index].id].isNullOrBlank()
    }
}

internal fun MockInterviewSession.matchingRagReference(bindingKey: String): MockInterviewRagReference? =
    ragReference?.takeIf { bindingKey.isNotBlank() && it.bindingKey == bindingKey }

internal fun sessionAfterGenerateCancelled(session: MockInterviewSession): MockInterviewSession =
    if (session.stage == MockInterviewStage.GENERATING) session.retryAt(MockInterviewStage.SETUP)
    else session

private data class JsonValueCandidate(val raw: String, val isArray: Boolean)

/** Strict RFC 8259 validation so lenient org.json never treats prose like {not: valid json} as JSON. */
private object StrictJsonValidator {
    fun isValid(raw: String): Boolean {
        val parser = Parser(raw)
        return parser.parseValue() && parser.atEnd()
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean {
            skipWhitespace()
            return index == text.length
        }

        fun parseValue(): Boolean {
            skipWhitespace()
            if (index >= text.length) return false
            return when (val ch = text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> consumeLiteral("true")
                'f' -> consumeLiteral("false")
                'n' -> consumeLiteral("null")
                else -> (ch == '-' || ch in '0'..'9') && parseNumber()
            }
        }

        private fun parseObject(): Boolean {
            if (text[index] != '{') return false
            index++
            skipWhitespace()
            if (index < text.length && text[index] == '}') {
                index++
                return true
            }
            while (true) {
                skipWhitespace()
                if (index >= text.length || text[index] != '"' || !parseString()) return false
                skipWhitespace()
                if (index >= text.length || text[index] != ':') return false
                index++
                if (!parseValue()) return false
                skipWhitespace()
                if (index >= text.length) return false
                if (text[index] == '}') {
                    index++
                    return true
                }
                if (text[index] != ',') return false
                index++
            }
        }

        private fun parseArray(): Boolean {
            if (text[index] != '[') return false
            index++
            skipWhitespace()
            if (index < text.length && text[index] == ']') {
                index++
                return true
            }
            while (true) {
                if (!parseValue()) return false
                skipWhitespace()
                if (index >= text.length) return false
                if (text[index] == ']') {
                    index++
                    return true
                }
                if (text[index] != ',') return false
                index++
            }
        }

        private fun parseString(): Boolean {
            if (index >= text.length || text[index] != '"') return false
            index++
            while (index < text.length) {
                val ch = text[index++]
                when {
                    ch == '"' -> return true
                    ch == '\\' -> {
                        if (index >= text.length) return false
                        when (val escaped = text[index++]) {
                            '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                            'u' -> {
                                if (index + 4 > text.length) return false
                                repeat(4) {
                                    val hex = text[index++]
                                    if (hex !in '0'..'9' && hex !in 'a'..'f' && hex !in 'A'..'F') return false
                                }
                            }
                            else -> return false
                        }
                    }
                    ch.code < 0x20 -> return false
                }
            }
            return false
        }

        private fun parseNumber(): Boolean {
            if (index < text.length && text[index] == '-') index++
            if (index >= text.length) return false
            when (val first = text[index]) {
                '0' -> index++
                in '1'..'9' -> {
                    index++
                    while (index < text.length && text[index] in '0'..'9') index++
                }
                else -> return false
            }
            if (index < text.length && text[index] == '.') {
                index++
                val fracStart = index
                while (index < text.length && text[index] in '0'..'9') index++
                if (index == fracStart) return false
            }
            if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
                index++
                if (index < text.length && (text[index] == '+' || text[index] == '-')) index++
                val expStart = index
                while (index < text.length && text[index] in '0'..'9') index++
                if (index == expStart) return false
            }
            return true
        }

        private fun consumeLiteral(literal: String): Boolean {
            if (!text.startsWith(literal, index)) return false
            index += literal.length
            return true
        }

        private fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\r\n") index++
        }
    }
}

private fun findBalancedJsonEnd(text: String, start: Int): Int {
    val stack = mutableListOf<Char>()
    var inString = false
    var escaped = false
    var index = start
    while (index < text.length) {
        val ch = text[index]
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            index++
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{' -> stack.add('}')
            '[' -> stack.add(']')
            '}', ']' -> {
                if (stack.isEmpty() || stack.removeAt(stack.lastIndex) != ch) return -1
                if (stack.isEmpty()) return index
            }
        }
        index++
    }
    return -1
}

/** Finds balanced top-level JSON values and keeps only those that parse as real JSON. */
private fun scanJsonValues(text: String): List<JsonValueCandidate> {
    val candidates = mutableListOf<JsonValueCandidate>()
    var index = 0
    while (index < text.length) {
        val ch = text[index]
        if (ch != '{' && ch != '[') {
            index++
            continue
        }
        val end = findBalancedJsonEnd(text, index)
        if (end < 0) {
            index++
            continue
        }
        val raw = text.substring(index, end + 1)
        val valid = StrictJsonValidator.isValid(raw) && runCatching {
            if (ch == '{') JSONObject(raw) else JSONArray(raw)
        }.isSuccess
        if (valid) {
            candidates += JsonValueCandidate(raw, isArray = ch == '[')
            index = end + 1
        } else {
            index++
        }
    }
    return candidates
}

internal fun extractJsonObjectPayload(raw: String): String {
    val trimmed = raw.trim().removePrefix("\uFEFF").trim()
    if (trimmed.isEmpty()) return trimmed
    if (trimmed.startsWith('[')) {
        throw IllegalArgumentException("JSON 顶层不能是数组")
    }
    val fenceRegex = Regex("```[^\\r\\n]*\\r?\\n([\\s\\S]*?)```")
    val fences = fenceRegex.findAll(trimmed).toList()
    val segments = mutableListOf<String>()
    if (fences.isEmpty()) {
        segments += trimmed
    } else {
        val outside = StringBuilder()
        var cursor = 0
        for (fence in fences) {
            if (fence.range.first > cursor) outside.append(trimmed.substring(cursor, fence.range.first))
            outside.append('\n')
            cursor = fence.range.last + 1
            segments += fence.groupValues[1].trim()
        }
        if (cursor < trimmed.length) outside.append(trimmed.substring(cursor))
        segments += outside.toString()
    }
    val objects = mutableListOf<String>()
    var hasArray = false
    for (segment in segments) {
        val segmentTrimmed = segment.trim()
        if (segmentTrimmed.startsWith('[')) {
            val parsedArray = StrictJsonValidator.isValid(segmentTrimmed)
            if (parsedArray || segmentTrimmed.startsWith("[{")) {
                // A fence/segment that is itself an array response must never donate a nested object.
                hasArray = true
                continue
            }
        }
        for (candidate in scanJsonValues(segment)) {
            if (candidate.isArray) hasArray = true else objects += candidate.raw
        }
    }
    if (objects.size > 1) throw IllegalArgumentException("响应中存在多个 JSON 对象，无法确定唯一有效内容")
    if (objects.size == 1) return objects.single()
    if (hasArray) throw IllegalArgumentException("JSON 顶层不能是数组")
    // Preserve the legacy parse-error path for malformed objects instead of silently accepting a nested fragment.
    val fenced = fences.firstOrNull()?.groupValues?.get(1)?.trim()
    val candidate = if (!fenced.isNullOrEmpty()) fenced else trimmed
    if (candidate.startsWith('{') && candidate.endsWith('}')) return candidate
    val start = candidate.indexOf('{')
    val end = candidate.lastIndexOf('}')
    return if (start in 0 until end) candidate.substring(start, end + 1).trim() else candidate
}

internal fun parseMockInterviewQuestions(body: String, expectedCount: Int): List<MockInterviewQuestion> {
    val root = JSONObject(extractJsonObjectPayload(body))
    require(root.length() == 1 && root.has("questions")) { "题目响应结构无效" }
    val array = root.getJSONArray("questions")
    require(array.length() == expectedCount) { "生成题目数量不符合设置" }
    val questions = (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        val keys = item.keys().asSequence().toSet()
        require(keys.containsAll(setOf("id", "text", "category")) && keys.all { it in setOf("id", "text", "category", "source") }) {
            "题目字段无效"
        }
        val source = if (item.has("source")) item.requiredString("source").trim() else MOCK_INTERVIEW_SOURCE_AI
        MockInterviewQuestion(
            item.requiredString("id").trim(),
            item.requiredString("text").trim(),
            item.requiredString("category").trim(),
            parentQuestionId = null,
            source = source,
        )
    }
    require(questions.all {
        it.id.matches(Regex("[A-Za-z0-9_-]{1,40}")) && it.text.isNotBlank() &&
            it.category in setOf("behavioral", "technical", "situational", "general") &&
            it.source in MOCK_INTERVIEW_SOURCES
    }) { "题目内容或分类无效" }
    require(questions.map { it.id }.distinct().size == questions.size) { "题目 ID 重复" }
    return questions
}

internal fun parseMockInterviewFollowUp(body: String, parent: MockInterviewQuestion, id: String): MockInterviewQuestion {
    val parsed = parseMockInterviewQuestions(body, 1).single()
    return parsed.copy(
        id = id,
        parentQuestionId = mockInterviewFollowUpRootId(parent),
        source = MOCK_INTERVIEW_SOURCE_FOLLOW_UP,
    )
}

private fun parseScoreDimensions(value: JSONObject): MockInterviewScoreDimensions {
    require(value.keys().asSequence().toSet() == setOf("technical", "logic", "communication", "jobFit")) {
        "评分维度字段无效"
    }
    return MockInterviewScoreDimensions(
        technical = value.requiredInt("technical"),
        logic = value.requiredInt("logic"),
        communication = value.requiredInt("communication"),
        jobFit = value.requiredInt("jobFit"),
    )
}

private fun parseWeaknesses(array: JSONArray): List<MockInterviewWeakness> {
    require(array.length() <= 5) { "弱项数量超出上限" }
    val items = (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        require(item.keys().asSequence().toSet() == setOf("id", "dimension", "label", "evidence")) {
            "弱项字段无效"
        }
        val weakness = MockInterviewWeakness(
            item.requiredString("id").trim(),
            item.requiredString("dimension").trim(),
            item.requiredString("label").trim(),
            item.requiredString("evidence").trim(),
        )
        require(weakness.id.matches(Regex("[A-Za-z0-9_-]{1,40}")) &&
            weakness.dimension in MOCK_INTERVIEW_WEAKNESS_DIMENSIONS &&
            weakness.label.isNotBlank() && weakness.evidence.isNotBlank()) { "弱项内容无效" }
        weakness
    }
    require(items.map { it.id }.distinct().size == items.size) { "弱项 ID 重复" }
    return items
}

private fun deriveWeaknesses(
    dimensions: MockInterviewScoreDimensions?,
    improvements: List<String>,
): List<MockInterviewWeakness> {
    if (dimensions == null) {
        return improvements.take(3).mapIndexed { index, evidence ->
            MockInterviewWeakness("w${index + 1}", "general", "表达与复盘改进", evidence)
        }
    }
    val scored = listOf(
        "technical" to "专业知识与准确性" to dimensions.technical,
        "logic" to "逻辑与结构" to dimensions.logic,
        "communication" to "表达与沟通" to dimensions.communication,
        "jobFit" to "岗位匹配度" to dimensions.jobFit,
    ).map { (name, score) -> Triple(name.first, name.second, score) }
        .filter { it.third < 70 }
        .sortedBy { it.third }
        .take(3)
    if (scored.isEmpty()) return emptyList()
    return scored.mapIndexed { index, (dimension, label, score) ->
        MockInterviewWeakness(
            id = "w${index + 1}",
            dimension = dimension,
            label = label,
            evidence = improvements.getOrNull(index)?.takeIf(String::isNotBlank)
                ?: "该维度得分 $score 分，低于 70 分目标。",
        )
    }
}

internal fun parseMockInterviewReport(body: String, questions: List<MockInterviewQuestion>): MockInterviewReport {
    val root = JSONObject(extractJsonObjectPayload(body))
    val requiredKeys = setOf("overallScore", "summary", "strengths", "improvements", "answers")
    val keys = root.keys().asSequence().toSet()
    require(requiredKeys.all(keys::contains) && keys.all { it in requiredKeys + setOf("dimensions", "weaknesses") }) {
        "评分报告字段无效"
    }
    val overall = root.requiredInt("overallScore").also { require(it in 0..100) { "总评分超出范围" } }
    val summary = root.requiredString("summary").trim().also { require(it.isNotBlank()) { "总评不能为空" } }
    fun strings(key: String) = root.getJSONArray(key).toStringListStrict().also {
        require(it.isNotEmpty() && it.all(String::isNotBlank)) { "$key 内容无效" }
    }
    val dimensions = if (root.has("dimensions")) {
        parseScoreDimensions(root.optJSONObject("dimensions") ?: throw IllegalArgumentException("评分维度格式无效"))
    } else null
    val improvements = strings("improvements")
    val reports = root.getJSONArray("answers").let { array ->
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val itemKeys = item.keys().asSequence().toSet()
            val itemRequired = setOf("questionId", "score", "feedback", "suggestedAnswer")
            require(itemRequired.all(itemKeys::contains) &&
                itemKeys.all { it in itemRequired + setOf("dimensions", "expressionFeedback") }) {
                "逐题评分字段无效"
            }
            val itemDimensions = if (item.has("dimensions")) {
                parseScoreDimensions(item.optJSONObject("dimensions") ?: throw IllegalArgumentException("逐题评分维度格式无效"))
            } else null
            val expressionFeedback = if (item.has("expressionFeedback")) {
                item.requiredString("expressionFeedback").trim().also {
                    require(it.isNotBlank()) { "表达反馈不能为空" }
                }
            } else ""
            MockInterviewAnswerReport(
                item.requiredString("questionId"), item.requiredInt("score"),
                item.requiredString("feedback").trim(), item.requiredString("suggestedAnswer").trim(),
                dimensions = itemDimensions,
                expressionFeedback = expressionFeedback,
            )
        }
    }
    require(reports.size == questions.size && reports.map { it.questionId }.toSet() == questions.map { it.id }.toSet()) {
        "逐题评分必须与题目一一对应"
    }
    require(reports.all { it.score in 0..100 && it.feedback.isNotBlank() && it.suggestedAnswer.isNotBlank() }) {
        "逐题评分内容无效"
    }
    val aggregatedDimensions = dimensions ?: reports
        .takeIf { it.isNotEmpty() && it.all { item -> item.dimensions != null } }
        ?.mapNotNull { it.dimensions }
        ?.let { list ->
            MockInterviewScoreDimensions(
                technical = list.sumOf { it.technical } / list.size,
                logic = list.sumOf { it.logic } / list.size,
                communication = list.sumOf { it.communication } / list.size,
                jobFit = list.sumOf { it.jobFit } / list.size,
            )
        }
    val weaknesses = if (root.has("weaknesses")) {
        parseWeaknesses(root.optJSONArray("weaknesses") ?: throw IllegalArgumentException("弱项格式无效"))
    } else {
        deriveWeaknesses(aggregatedDimensions, improvements)
    }
    return MockInterviewReport(
        overall, summary, strings("strengths"), improvements, reports,
        dimensions = aggregatedDimensions,
        weaknesses = weaknesses,
    )
}

private fun JSONObject.requiredString(key: String): String = (opt(key) as? String)
    ?: throw IllegalArgumentException("$key 必须是字符串")

private fun JSONObject.requiredInt(key: String): Int {
    val number = opt(key) as? Number ?: throw IllegalArgumentException("$key 必须是整数")
    val value = number.toDouble()
    require(value.isFinite() && value % 1.0 == 0.0 && value in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
        "$key 必须是整数"
    }
    return value.toInt()
}

private fun JSONArray.toStringListStrict(): List<String> = (0 until length()).map { index ->
    (opt(index) as? String)?.trim() ?: throw IllegalArgumentException("列表元素必须是字符串")
}

private fun JSONArray.toStringList(): List<String> = (0 until length()).map { getString(it).trim() }

internal object MockInterviewSessionCodec {
    private const val SCHEMA_VERSION = 1
    private const val MAX_RAG_BINDING_KEY_LENGTH = 64
    private const val MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS = 2_000

    internal fun cleanRagReference(reference: MockInterviewRagReference): MockInterviewRagReference =
        reference.copy(
            bindingKey = reference.bindingKey.take(MAX_RAG_BINDING_KEY_LENGTH),
            context = reference.context.take(MAX_RAG_REFERENCE_CHARS),
            sources = reference.sources.take(5).mapNotNull { source ->
                val title = source.title.trim().take(160)
                val path = source.path.trim().take(240)
                if (title.isBlank() || path.isBlank()) null else RemoteQuestionSource(title, path)
            },
            localSources = reference.localSources.take(5).mapNotNull { source ->
                val title = source.title.trim().take(160)
                val origin = source.origin.trim().take(80)
                if (title.isBlank() || origin.isBlank()) null else MockInterviewSourceReference(
                    title = title,
                    origin = origin,
                )
            },
            localContext = sanitizeMockInterviewLocalContext(reference.localContext)
                .take(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS),
        )

    fun encode(session: MockInterviewSession): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("id", session.id)
        .put("settings", JSONObject().put("role", session.settings.role)
            .put("questionCount", session.settings.questionCount).put("language", session.settings.language)
            .put("jobDescription", session.settings.jobDescription).put("resumeId", session.settings.resumeId)
            .put("projectIds", JSONArray(session.settings.projectIds))
            .put("interviewerRole", session.settings.interviewerRole.wire)
            .put("difficulty", session.settings.difficulty.wire)
            .put("pressureMode", session.settings.pressureMode.wire)
            .put("fullVoiceMode", session.settings.fullVoiceMode)
            .put("ttsEnabled", session.settings.ttsEnabled))
        .put("stage", session.stage.name)
        .put("questions", JSONArray().also { array -> session.questions.forEach { question ->
            array.put(JSONObject().put("id", question.id).put("text", question.text).put("category", question.category)
                .put("source", question.source)
                .also { item -> question.parentQuestionId?.let { item.put("parentQuestionId", it) } })
        } })
        .put("answers", JSONObject().also { objectValue -> session.answers.forEach(objectValue::put) })
        .put("report", session.report?.let(::encodeReport))
        .put("ragReference", session.ragReference?.let(::cleanRagReference)?.let(::encodeRagReference))
        .put("trainingFocus", session.trainingFocus?.let(::encodeWeakness))
        .put("updatedAt", session.updatedAt)
        .toString()

    fun decode(value: String): MockInterviewSession {
        val root = JSONObject(value)
        require(root.getInt("schemaVersion") == SCHEMA_VERSION) { "不支持的模拟面试历史版本" }
        val settings = root.getJSONObject("settings")
        val questionArray = root.getJSONArray("questions")
        val answers = root.getJSONObject("answers")
        val questions = (0 until questionArray.length()).map { index -> questionArray.getJSONObject(index).let {
            val source = it.optString("source", MOCK_INTERVIEW_SOURCE_AI).trim()
            MockInterviewQuestion(
                id = it.requiredString("id"),
                text = it.requiredString("text"),
                category = it.requiredString("category"),
                parentQuestionId = it.optString("parentQuestionId").trim().takeIf(String::isNotBlank),
                source = source.takeIf { item -> item in MOCK_INTERVIEW_SOURCES } ?: MOCK_INTERVIEW_SOURCE_AI,
            )
        } }
        return MockInterviewSession(
            id = root.getString("id"),
            settings = MockInterviewSettings(
                role = settings.optString("role"),
                questionCount = settings.getInt("questionCount"),
                language = settings.getString("language"),
                jobDescription = settings.optString("jobDescription"),
                resumeId = settings.optString("resumeId").takeIf(String::isNotBlank),
                projectIds = settings.getJSONArray("projectIds").toStringList(),
                interviewerRole = MockInterviewInterviewerRole.fromWire(settings.optString("interviewerRole")),
                difficulty = MockInterviewDifficulty.fromWire(settings.optString("difficulty")),
                pressureMode = MockInterviewPressureMode.fromWire(settings.optString("pressureMode")),
                fullVoiceMode = settings.optBoolean("fullVoiceMode", false),
                ttsEnabled = settings.optBoolean("ttsEnabled", true),
            ),
            stage = MockInterviewStage.valueOf(root.getString("stage")),
            questions = questions,
            answers = answers.keys().asSequence().associateWith(answers::getString),
            report = root.optJSONObject("report")?.let { decodeReport(it, questions) },
            updatedAt = root.getLong("updatedAt"),
            ragReference = root.optJSONObject("ragReference")?.let(::decodeRagReference),
            trainingFocus = root.optJSONObject("trainingFocus")?.let(::decodeWeakness),
        )
    }

    fun encodeAll(sessions: List<MockInterviewSession>): String = JSONArray().also { array ->
        sessions.take(100).forEach { array.put(JSONObject(encode(it))) }
    }.toString()

    fun decodeAll(value: String): List<MockInterviewSession> {
        val array = JSONArray(value)
        return (0 until minOf(array.length(), 100)).map { decode(array.getJSONObject(it).toString()) }
    }

    private fun encodeDimensions(dimensions: MockInterviewScoreDimensions) = JSONObject()
        .put("technical", dimensions.technical)
        .put("logic", dimensions.logic)
        .put("communication", dimensions.communication)
        .put("jobFit", dimensions.jobFit)

    private fun encodeWeakness(weakness: MockInterviewWeakness) = JSONObject()
        .put("id", weakness.id)
        .put("dimension", weakness.dimension)
        .put("label", weakness.label)
        .put("evidence", weakness.evidence)

    private fun decodeWeakness(value: JSONObject) = MockInterviewWeakness(
        id = value.optString("id").trim(),
        dimension = value.optString("dimension").trim().takeIf { it in MOCK_INTERVIEW_WEAKNESS_DIMENSIONS } ?: "general",
        label = value.optString("label").trim(),
        evidence = value.optString("evidence").trim(),
    )

    private fun encodeReport(report: MockInterviewReport) = JSONObject().put("overallScore", report.overallScore)
        .put("summary", report.summary).put("strengths", JSONArray(report.strengths))
        .put("improvements", JSONArray(report.improvements))
        .put("dimensions", report.dimensions?.let(::encodeDimensions))
        .put("weaknesses", JSONArray().also { array -> report.weaknesses.forEach { array.put(encodeWeakness(it)) } })
        .put("answers", JSONArray().also { array ->
            report.answers.forEach { item -> array.put(JSONObject().put("questionId", item.questionId)
                .put("score", item.score).put("feedback", item.feedback).put("suggestedAnswer", item.suggestedAnswer)
                .also { entry ->
                    item.dimensions?.let { entry.put("dimensions", encodeDimensions(it)) }
                    if (item.expressionFeedback.isNotBlank()) entry.put("expressionFeedback", item.expressionFeedback)
                }) }
        })

    private fun encodeRagReference(reference: MockInterviewRagReference) = JSONObject()
        .put("bindingKey", reference.bindingKey)
        .put("context", reference.context)
        .put("sources", JSONArray().also { array -> reference.sources.forEach { source ->
            array.put(JSONObject().put("title", source.title).put("path", source.path))
        } })
        .put("localContext", reference.localContext)
        .put("localSources", JSONArray().also { array -> reference.localSources.forEach { source ->
            array.put(JSONObject().put("title", source.title).put("origin", source.origin))
        } })

    private fun decodeRagReference(value: JSONObject) = cleanRagReference(MockInterviewRagReference(
        bindingKey = value.optString("bindingKey"),
        context = value.optString("context"),
        sources = value.optJSONArray("sources")?.let { sources -> (0 until sources.length()).mapNotNull { index ->
            val source = sources.optJSONObject(index) ?: return@mapNotNull null
            val title = source.optString("title").take(160)
            val path = source.optString("path").take(240)
            if (title.isBlank() || path.isBlank()) null else RemoteQuestionSource(title, path)
        } }.orEmpty(),
        localSources = value.optJSONArray("localSources")?.let { sources -> (0 until sources.length()).mapNotNull { index ->
            val source = sources.optJSONObject(index) ?: return@mapNotNull null
            val title = source.optString("title").take(160)
            val origin = source.optString("origin").take(80)
            if (title.isBlank() || origin.isBlank()) null else MockInterviewSourceReference(
                title = title,
                origin = origin,
            )
        } }.orEmpty(),
        localContext = value.optString("localContext").take(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS),
    ))

    private fun decodeReport(value: JSONObject, questions: List<MockInterviewQuestion>) =
        parseMockInterviewReport(value.toString(), questions)
}

internal interface MockInterviewSessionRepository {
    fun load(): List<MockInterviewSession>
    fun save(session: MockInterviewSession)
    fun delete(sessionId: String)
    fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean
}

internal class MockInterviewSessionStore(context: Context) : MockInterviewSessionRepository {
    private val preferences = context.getSharedPreferences("mock_interview_sessions_v1", Context.MODE_PRIVATE)

    override fun load(): List<MockInterviewSession> =
        MockInterviewSessionCodec.decodeAll(preferences.getString("sessions", "[]") ?: "[]")

    @android.annotation.SuppressLint("UseKtx") // Confirm the draft is durable before reporting a successful save.
    override fun save(session: MockInterviewSession) {
        val updated = (load().filterNot { it.id == session.id } + session).sortedByDescending { it.updatedAt }.take(100)
        check(preferences.edit().putString("sessions", MockInterviewSessionCodec.encodeAll(updated)).commit()) {
            "模拟面试历史保存失败"
        }
    }

    @android.annotation.SuppressLint("UseKtx")
    override fun delete(sessionId: String) {
        val updated = load().filterNot { it.id == sessionId }
        check(preferences.edit().putString("sessions", MockInterviewSessionCodec.encodeAll(updated)).commit()) {
            "模拟面试历史删除失败"
        }
    }

    /**
     * Safe deletion synchronized from InterviewHistoryController (P1-2):
     * Uses exact [exactMockId] when available; otherwise deletes ONLY when [historyId] maps
     * uniquely to a single legacy mock session so collisions never accidentally delete other sessions.
     */
    @android.annotation.SuppressLint("UseKtx")
    override fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean = runCatching {
        val existing = load()
        val exact = exactMockId?.trim().orEmpty()
        val toRemoveIds: Set<String> = if (exact.isNotEmpty()) {
            existing.filter { it.id == exact }.map { it.id }.toSet()
        } else {
            val mapped = existing.filter { InterviewHistoryController.mockSessionHistoryId(it.id) == historyId }
            if (mapped.size == 1) setOf(mapped.single().id) else emptySet()
        }
        if (toRemoveIds.isEmpty()) return@runCatching true
        val remaining = existing.filterNot { it.id in toRemoveIds }
        preferences.edit().putString("sessions", MockInterviewSessionCodec.encodeAll(remaining)).commit()
    }.getOrDefault(false)
}
