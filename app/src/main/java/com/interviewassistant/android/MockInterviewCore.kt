package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal enum class MockInterviewStage { SETUP, GENERATING, ANSWERING, EVALUATING, REPORT }

internal data class MockInterviewSettings(
    val role: String = "",
    val questionCount: Int = 10,
    val language: String = "zh-CN",
    val jobDescription: String = "",
    val resumeId: String? = null,
    val projectIds: List<String> = emptyList(),
) {
    init {
        require(questionCount in setOf(5, 10, 20)) { "题目数量只能是 5、10 或 20" }
        require(language in setOf("zh-CN", "en")) { "面试语言只能是中文或英语" }
    }
}

internal data class MockInterviewQuestion(val id: String, val text: String, val category: String)
internal data class MockInterviewAnswer(val questionId: String, val draft: String, val transcript: String = "")
internal data class MockInterviewAnswerReport(
    val questionId: String,
    val score: Int,
    val feedback: String,
    val suggestedAnswer: String,
)
internal data class MockInterviewRagReference(
    val bindingKey: String,
    val context: String,
    val sources: List<RemoteQuestionSource>,
)
internal data class MockInterviewReport(
    val overallScore: Int,
    val summary: String,
    val strengths: List<String>,
    val improvements: List<String>,
    val answers: List<MockInterviewAnswerReport>,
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
) {
    fun withAnswerDraft(questionId: String, draft: String) = copy(
        answers = answers + (questionId to draft), report = null, updatedAt = System.currentTimeMillis(),
    )

    fun retryAt(nextStage: MockInterviewStage) = copy(stage = nextStage, updatedAt = System.currentTimeMillis())
}

internal fun mockInterviewSessionForGeneration(session: MockInterviewSession): MockInterviewSession =
    if (session.questions.isEmpty() && session.answers.isEmpty() && session.report == null) {
        session.copy(stage = MockInterviewStage.GENERATING)
    } else {
        MockInterviewSession(settings = session.settings, stage = MockInterviewStage.GENERATING)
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
        require(item.keys().asSequence().toSet() == setOf("id", "text", "category")) { "题目字段无效" }
        MockInterviewQuestion(item.requiredString("id").trim(), item.requiredString("text").trim(), item.requiredString("category").trim())
    }
    require(questions.all {
        it.id.matches(Regex("[A-Za-z0-9_-]{1,40}")) && it.text.isNotBlank() &&
            it.category in setOf("behavioral", "technical", "situational", "general")
    }) { "题目内容或分类无效" }
    require(questions.map { it.id }.distinct().size == questions.size) { "题目 ID 重复" }
    return questions
}

internal fun parseMockInterviewReport(body: String, questions: List<MockInterviewQuestion>): MockInterviewReport {
    val root = JSONObject(extractJsonObjectPayload(body))
    require(root.keys().asSequence().toSet() == setOf("overallScore", "summary", "strengths", "improvements", "answers")) {
        "评分报告字段无效"
    }
    val overall = root.requiredInt("overallScore").also { require(it in 0..100) { "总评分超出范围" } }
    val summary = root.requiredString("summary").trim().also { require(it.isNotBlank()) { "总评不能为空" } }
    fun strings(key: String) = root.getJSONArray(key).toStringListStrict().also {
        require(it.isNotEmpty() && it.all(String::isNotBlank)) { "$key 内容无效" }
    }
    val reports = root.getJSONArray("answers").let { array ->
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            require(item.keys().asSequence().toSet() == setOf("questionId", "score", "feedback", "suggestedAnswer")) {
                "逐题评分字段无效"
            }
            MockInterviewAnswerReport(item.requiredString("questionId"), item.requiredInt("score"),
                item.requiredString("feedback").trim(), item.requiredString("suggestedAnswer").trim())
        }
    }
    require(reports.size == questions.size && reports.map { it.questionId }.toSet() == questions.map { it.id }.toSet()) {
        "逐题评分必须与题目一一对应"
    }
    require(reports.all { it.score in 0..100 && it.feedback.isNotBlank() && it.suggestedAnswer.isNotBlank() }) {
        "逐题评分内容无效"
    }
    return MockInterviewReport(overall, summary, strings("strengths"), strings("improvements"), reports)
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

    internal fun cleanRagReference(reference: MockInterviewRagReference): MockInterviewRagReference =
        reference.copy(
            bindingKey = reference.bindingKey.take(MAX_RAG_BINDING_KEY_LENGTH),
            context = reference.context.take(MAX_RAG_REFERENCE_CHARS),
            sources = reference.sources.take(5).mapNotNull { source ->
                val title = source.title.trim().take(160)
                val path = source.path.trim().take(240)
                if (title.isBlank() || path.isBlank()) null else RemoteQuestionSource(title, path)
            },
        )

    fun encode(session: MockInterviewSession): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("id", session.id)
        .put("settings", JSONObject().put("role", session.settings.role)
            .put("questionCount", session.settings.questionCount).put("language", session.settings.language)
            .put("jobDescription", session.settings.jobDescription).put("resumeId", session.settings.resumeId)
            .put("projectIds", JSONArray(session.settings.projectIds)))
        .put("stage", session.stage.name)
        .put("questions", JSONArray().also { array -> session.questions.forEach { question ->
            array.put(JSONObject().put("id", question.id).put("text", question.text).put("category", question.category))
        } })
        .put("answers", JSONObject().also { objectValue -> session.answers.forEach(objectValue::put) })
        .put("report", session.report?.let(::encodeReport))
        .put("ragReference", session.ragReference?.let(::cleanRagReference)?.let(::encodeRagReference))
        .put("updatedAt", session.updatedAt)
        .toString()

    fun decode(value: String): MockInterviewSession {
        val root = JSONObject(value)
        require(root.getInt("schemaVersion") == SCHEMA_VERSION) { "不支持的模拟面试历史版本" }
        val settings = root.getJSONObject("settings")
        val questionArray = root.getJSONArray("questions")
        val answers = root.getJSONObject("answers")
        return MockInterviewSession(
            root.getString("id"),
            MockInterviewSettings(settings.optString("role"), settings.getInt("questionCount"),
                settings.getString("language"), settings.optString("jobDescription"),
                settings.optString("resumeId").takeIf(String::isNotBlank), settings.getJSONArray("projectIds").toStringList()),
            MockInterviewStage.valueOf(root.getString("stage")),
            (0 until questionArray.length()).map { index -> questionArray.getJSONObject(index).let {
                MockInterviewQuestion(it.requiredString("id"), it.requiredString("text"), it.requiredString("category"))
            } },
            answers.keys().asSequence().associateWith(answers::getString),
            root.optJSONObject("report")?.let { decodeReport(it, (0 until questionArray.length()).map { index ->
                questionArray.getJSONObject(index).requiredString("id")
            }.let { ids -> ids.map { MockInterviewQuestion(it, "", "") } }) },
            root.getLong("updatedAt"),
            root.optJSONObject("ragReference")?.let(::decodeRagReference),
        )
    }

    fun encodeAll(sessions: List<MockInterviewSession>): String = JSONArray().also { array ->
        sessions.take(100).forEach { array.put(JSONObject(encode(it))) }
    }.toString()

    fun decodeAll(value: String): List<MockInterviewSession> {
        val array = JSONArray(value)
        return (0 until minOf(array.length(), 100)).map { decode(array.getJSONObject(it).toString()) }
    }

    private fun encodeReport(report: MockInterviewReport) = JSONObject().put("overallScore", report.overallScore)
        .put("summary", report.summary).put("strengths", JSONArray(report.strengths))
        .put("improvements", JSONArray(report.improvements)).put("answers", JSONArray().also { array ->
            report.answers.forEach { item -> array.put(JSONObject().put("questionId", item.questionId)
                .put("score", item.score).put("feedback", item.feedback).put("suggestedAnswer", item.suggestedAnswer)) }
        })

    private fun encodeRagReference(reference: MockInterviewRagReference) = JSONObject()
        .put("bindingKey", reference.bindingKey)
        .put("context", reference.context)
        .put("sources", JSONArray().also { array -> reference.sources.forEach { source ->
            array.put(JSONObject().put("title", source.title).put("path", source.path))
        } })

    private fun decodeRagReference(value: JSONObject) = cleanRagReference(MockInterviewRagReference(
        value.optString("bindingKey"), value.optString("context"),
        value.optJSONArray("sources")?.let { sources -> (0 until sources.length()).mapNotNull { index ->
            val source = sources.optJSONObject(index) ?: return@mapNotNull null
            val title = source.optString("title").take(160)
            val path = source.optString("path").take(240)
            if (title.isBlank() || path.isBlank()) null else RemoteQuestionSource(title, path)
        } }.orEmpty(),
    ))

    private fun decodeReport(value: JSONObject, questions: List<MockInterviewQuestion>) =
        parseMockInterviewReport(value.toString(), questions)
}

internal class MockInterviewSessionStore(context: Context) {
    private val preferences = context.getSharedPreferences("mock_interview_sessions_v1", Context.MODE_PRIVATE)

    fun load(): List<MockInterviewSession> = MockInterviewSessionCodec.decodeAll(preferences.getString("sessions", "[]") ?: "[]")

    @android.annotation.SuppressLint("UseKtx") // Confirm the draft is durable before reporting a successful save.
    fun save(session: MockInterviewSession) {
        val updated = (load().filterNot { it.id == session.id } + session).sortedByDescending { it.updatedAt }.take(100)
        check(preferences.edit().putString("sessions", MockInterviewSessionCodec.encodeAll(updated)).commit()) {
            "模拟面试历史保存失败"
        }
    }

    @android.annotation.SuppressLint("UseKtx")
    fun delete(sessionId: String) {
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
    fun deleteByExactOrMappedId(exactMockId: String?, historyId: String): Boolean = runCatching {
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
