package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * App-private study book storage. Wrong questions, answers, sources and review logs never leave
 * the device. Writes go to a temp file first and the previous file is kept as a backup so a
 * persistence failure never overwrites the last good data.
 */
internal class StudyBookStore(
    private val directory: File,
    private val fileWriter: (File, ByteArray) -> Unit = ::writeBytesDurably,
) : StudyBookRepository {
    constructor(context: Context) : this(File(context.filesDir, DIRECTORY_NAME))

    private val primaryFile: File get() = File(directory, FILE_NAME)
    private val backupFile: File get() = File(directory, "$FILE_NAME.bak")
    private val tempFile: File get() = File(directory, "$FILE_NAME.tmp")

    override fun load(): StudyBookLoadResult {
        if (!primaryFile.exists()) {
            if (!backupFile.exists()) return StudyBookLoadResult.Loaded(StudyBookSnapshot())
            return decodeFile(backupFile)
        }
        val primary = decodeFile(primaryFile)
        if (primary is StudyBookLoadResult.Loaded) return primary
        if (backupFile.exists()) {
            val backup = decodeFile(backupFile)
            if (backup is StudyBookLoadResult.Loaded) return backup
        }
        return primary
    }

    override fun save(snapshot: StudyBookSnapshot) {
        directory.mkdirs()
        if (!directory.isDirectory) error("Cannot create study book directory")
        val bytes = StudyBookCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
        val temp = tempFile
        try {
            fileWriter(temp, bytes)
            // Only rotate a readable primary into the backup slot so a corrupted primary can
            // never overwrite the last known-good backup before the atomic move succeeds.
            if (primaryFile.exists() && decodeFile(primaryFile) is StudyBookLoadResult.Loaded) {
                Files.copy(primaryFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            try {
                Files.move(
                    temp.toPath(),
                    primaryFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(temp.toPath(), primaryFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Exception) {
            runCatching { if (temp.exists()) temp.delete() }
            throw error
        }
    }

    override fun resetStorage() {
        runCatching { primaryFile.delete() }
        runCatching { backupFile.delete() }
        runCatching { tempFile.delete() }
    }

    private fun decodeFile(file: File): StudyBookLoadResult {
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
            return StudyBookLoadResult.Corrupted("read failed: ${it.message ?: "I/O error"}")
        }
        return StudyBookCodec.decode(raw)
    }

    private companion object {
        const val DIRECTORY_NAME = "study_book"
        const val FILE_NAME = "study_book.json"

        fun writeBytesDurably(file: File, bytes: ByteArray) {
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
    }
}

internal object StudyBookCodec {
    private const val SCHEMA_VERSION = 1

    fun encode(snapshot: StudyBookSnapshot): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put("questions", JSONArray().apply { snapshot.questions.forEach { put(encodeQuestion(it)) } })
        .put("reviewLogs", JSONArray().apply { snapshot.reviewLogs.forEach { put(encodeLog(it)) } })
        .toString()

    fun decode(raw: String): StudyBookLoadResult {
        val root = runCatching { JSONObject(raw) }.getOrNull()
            ?: return StudyBookLoadResult.Corrupted("invalid JSON object")
        val questionsArray = root.optJSONArray("questions")
            ?: return StudyBookLoadResult.Corrupted("missing questions array")
        val logsArray = root.optJSONArray("reviewLogs") ?: JSONArray()
        val questions = mutableListOf<StudyQuestion>()
        val seenIds = mutableSetOf<String>()
        for (index in 0 until questionsArray.length()) {
            val item = questionsArray.optJSONObject(index)
                ?: return StudyBookLoadResult.Corrupted("invalid question at index $index")
            val question = runCatching { decodeQuestion(item) }.getOrNull()
                ?: return StudyBookLoadResult.Corrupted("invalid question at index $index")
            if (!seenIds.add(question.id)) {
                return StudyBookLoadResult.Corrupted("duplicate question id at index $index")
            }
            questions += question
        }
        val logs = mutableListOf<StudyReviewLog>()
        for (index in 0 until logsArray.length()) {
            val item = logsArray.optJSONObject(index) ?: continue
            runCatching { decodeLog(item) }.getOrNull()?.let { logs += it }
        }
        return StudyBookLoadResult.Loaded(StudyBookSnapshot(questions = questions, reviewLogs = logs))
    }

    private fun encodeQuestion(question: StudyQuestion): JSONObject = JSONObject()
        .put("id", question.id)
        .put("question", question.question)
        .put("answer", question.answer)
        .put("category", question.category.wire)
        .put("categoryManual", question.categoryManual)
        .put("mastery", question.mastery.wire)
        .put("sources", JSONArray().apply { question.sources.forEach { put(encodeSource(it)) } })
        .put("createdAt", question.createdAt)
        .put("updatedAt", question.updatedAt)
        .put("lastReviewedAt", question.lastReviewedAt ?: JSONObject.NULL)
        .put("nextReviewAt", question.nextReviewAt)
        .put("reviewCount", question.reviewCount)
        .put("consecutiveGood", question.consecutiveGood)

    private fun encodeSource(source: StudyQuestionSource): JSONObject = JSONObject()
        .put("type", source.type.wire)
        .put("sourceId", source.sourceId)
        .put("title", source.title)
        .put("questionSnapshot", source.questionSnapshot)
        .put("answerSnapshot", source.answerSnapshot)
        .put("capturedAt", source.capturedAt)

    private fun encodeLog(log: StudyReviewLog): JSONObject = JSONObject()
        .put("id", log.id)
        .put("questionId", log.questionId)
        .put("reviewedAt", log.reviewedAt)
        .put("rating", log.rating.wire)
        .put("nextReviewAt", log.nextReviewAt)
        .put("masteryBefore", log.masteryBefore.wire)
        .put("masteryAfter", log.masteryAfter.wire)
        .apply {
            log.consecutiveGoodBefore?.let { put("consecutiveGoodBefore", it) }
            log.nextReviewAtBefore?.let { put("nextReviewAtBefore", it) }
            log.lastReviewedAtBefore?.let { put("lastReviewedAtBefore", it) }
            log.reviewCountBefore?.let { put("reviewCountBefore", it) }
        }

    private fun decodeQuestion(item: JSONObject): StudyQuestion {
        val id = item.getString("id").trim()
        val question = item.getString("question").trim()
        require(id.isNotEmpty()) { "Missing question id" }
        require(question.isNotEmpty()) { "Missing question text" }
        val sources = item.optJSONArray("sources")?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { source ->
                    runCatching {
                        StudyQuestionSource(
                            type = StudySourceType.fromWire(source.optString("type")),
                            sourceId = source.optString("sourceId"),
                            title = source.optString("title"),
                            questionSnapshot = source.optString("questionSnapshot"),
                            answerSnapshot = source.optString("answerSnapshot"),
                            capturedAt = source.optLong("capturedAt", 0L),
                        )
                    }.getOrNull()
                }
            }
        }.orEmpty()
        val lastReviewedAt = if (item.isNull("lastReviewedAt")) null else item.optLong("lastReviewedAt", 0L).takeIf { it > 0L }
        return StudyQuestion(
            id = id,
            question = question,
            answer = item.optString("answer"),
            category = StudyCategory.fromWire(item.optString("category")),
            categoryManual = item.optBoolean("categoryManual", false),
            mastery = StudyMastery.fromWire(item.optString("mastery")),
            sources = sources,
            createdAt = item.optLong("createdAt", 0L),
            updatedAt = item.optLong("updatedAt", 0L),
            lastReviewedAt = lastReviewedAt,
            nextReviewAt = item.optLong("nextReviewAt", 0L),
            reviewCount = item.optInt("reviewCount", 0).coerceAtLeast(0),
            consecutiveGood = item.optInt("consecutiveGood", 0).coerceAtLeast(0),
        )
    }

    private fun decodeLog(item: JSONObject): StudyReviewLog = StudyReviewLog(
        id = item.getString("id"),
        questionId = item.getString("questionId"),
        reviewedAt = item.optLong("reviewedAt", 0L),
        rating = StudyReviewRating.fromWire(item.optString("rating")),
        nextReviewAt = item.optLong("nextReviewAt", 0L),
        masteryBefore = StudyMastery.fromWire(item.optString("masteryBefore")),
        masteryAfter = StudyMastery.fromWire(item.optString("masteryAfter")),
        consecutiveGoodBefore = item.optNullableInt("consecutiveGoodBefore")?.coerceAtLeast(0),
        nextReviewAtBefore = item.optNullableLong("nextReviewAtBefore"),
        lastReviewedAtBefore = item.optNullableLong("lastReviewedAtBefore"),
        reviewCountBefore = item.optNullableInt("reviewCountBefore")?.coerceAtLeast(0),
    )

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key, 0)

    private fun JSONObject.optNullableLong(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key, 0L)
}
