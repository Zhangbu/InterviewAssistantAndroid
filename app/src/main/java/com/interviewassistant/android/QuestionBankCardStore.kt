package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * App-private storage for question-bank card mastery. It is deliberately separate from both the
 * Wrong-Question Book store and formal mock-interview history: browsing cards never auto-favorites
 * questions and never writes practice state into interview records.
 */
internal class QuestionBankCardStore(
    private val directory: File,
    private val fileWriter: (File, ByteArray) -> Unit = ::writeBytesDurably,
) : QuestionBankCardRepository {
    constructor(context: Context) : this(File(context.filesDir, DIRECTORY_NAME))

    private val primaryFile: File get() = File(directory, FILE_NAME)
    private val backupFile: File get() = File(directory, "$FILE_NAME.bak")
    private val tempFile: File get() = File(directory, "$FILE_NAME.tmp")

    override fun load(): QuestionBankCardLoadResult {
        if (!primaryFile.exists()) {
            if (!backupFile.exists()) return QuestionBankCardLoadResult.Loaded(QuestionBankCardSnapshot())
            return decodeFile(backupFile)
        }
        val primary = decodeFile(primaryFile)
        if (primary is QuestionBankCardLoadResult.Loaded) return primary
        if (backupFile.exists()) {
            val backup = decodeFile(backupFile)
            if (backup is QuestionBankCardLoadResult.Loaded) return backup
        }
        return primary
    }

    override fun save(snapshot: QuestionBankCardSnapshot) {
        directory.mkdirs()
        if (!directory.isDirectory) error("Cannot create question-bank card directory")
        val bytes = QuestionBankCardCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
        val temp = tempFile
        try {
            fileWriter(temp, bytes)
            // Only rotate a readable primary into the backup slot so a corrupted primary can never
            // overwrite the last known-good backup before the atomic move succeeds.
            if (primaryFile.exists() && decodeFile(primaryFile) is QuestionBankCardLoadResult.Loaded) {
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

    private fun decodeFile(file: File): QuestionBankCardLoadResult {
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrElse {
            return QuestionBankCardLoadResult.Corrupted("read failed: ${it.message ?: "I/O error"}")
        }
        return QuestionBankCardCodec.decode(raw)
    }

    private companion object {
        const val DIRECTORY_NAME = "question_bank_cards"
        const val FILE_NAME = "question_bank_cards.json"

        fun writeBytesDurably(file: File, bytes: ByteArray) {
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
    }
}

internal object QuestionBankCardCodec {
    private const val SCHEMA_VERSION = 1

    fun encode(snapshot: QuestionBankCardSnapshot): String = JSONObject()
        .put("schemaVersion", SCHEMA_VERSION)
        .put(
            "records",
            JSONArray().apply {
                snapshot.records.values
                    .sortedWith(compareBy({ it.libraryId }, { it.documentId }, { it.questionId }))
                    .forEach { put(encodeRecord(it)) }
            },
        )
        .toString()

    fun decode(raw: String): QuestionBankCardLoadResult {
        val root = runCatching { JSONObject(raw) }.getOrNull()
            ?: return QuestionBankCardLoadResult.Corrupted("invalid JSON object")
        val recordsArray = root.optJSONArray("records")
            ?: return QuestionBankCardLoadResult.Corrupted("missing records array")
        val records = LinkedHashMap<String, QuestionBankCardMasteryRecord>()
        for (index in 0 until recordsArray.length()) {
            val item = recordsArray.optJSONObject(index)
                ?: return QuestionBankCardLoadResult.Corrupted("invalid record at index $index")
            val record = runCatching { decodeRecord(item) }.getOrNull()
                ?: return QuestionBankCardLoadResult.Corrupted("invalid record at index $index")
            val key = questionBankCardRecordKey(record.libraryId, record.documentId, record.questionId)
            if (records.containsKey(key)) {
                return QuestionBankCardLoadResult.Corrupted("duplicate record at index $index")
            }
            records[key] = record
        }
        return QuestionBankCardLoadResult.Loaded(QuestionBankCardSnapshot(records = records))
    }

    private fun encodeRecord(record: QuestionBankCardMasteryRecord): JSONObject = JSONObject()
        .put("libraryId", record.libraryId)
        .put("documentId", record.documentId)
        .put("questionId", record.questionId)
        .put("mastery", record.mastery.wire)
        .put("updatedAt", record.updatedAt)

    private fun decodeRecord(item: JSONObject): QuestionBankCardMasteryRecord {
        val libraryId = item.getString("libraryId").trim()
        val documentId = item.getString("documentId").trim()
        val questionId = item.getString("questionId").trim()
        require(libraryId.isNotEmpty()) { "Missing library id" }
        require(documentId.isNotEmpty()) { "Missing document id" }
        require(questionId.isNotEmpty()) { "Missing question id" }
        return QuestionBankCardMasteryRecord(
            libraryId = libraryId,
            documentId = documentId,
            questionId = questionId,
            mastery = StudyMastery.fromWire(item.optString("mastery")),
            updatedAt = item.optLong("updatedAt", 0L).coerceAtLeast(0L),
        )
    }
}
