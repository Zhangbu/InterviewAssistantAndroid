package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal interface LocalKnowledgeStorage {
    fun load(): Result<KnowledgePersistedState>
    fun save(state: KnowledgePersistedState): Result<Unit>
}

internal object KnowledgeJsonCodec {
    private const val SCHEMA_VERSION = 1

    fun encode(state: KnowledgePersistedState): String {
        val root = JSONObject()
        root.put("schemaVersion", SCHEMA_VERSION)
        root.put("semanticSearchEnabled", state.semanticSearchEnabled)
        // Session-scoped library authorization is intentionally NOT persisted: it resets on every
        // new session/controller creation and must never become a durable default authorization.
        root.put("libraries", JSONArray().apply {
            state.libraries.forEach { put(encodeLibrary(it)) }
        })
        root.put("recommendedBanks", JSONObject().apply {
            state.recommendedBanks.forEach { (repositoryId, record) ->
                put(repositoryId, encodeRecommendedBank(record))
            }
        })
        root.put("defaultLibraryIds", JSONArray().apply {
            state.defaultSelectedLibraryIds.forEach { put(it) }
        })
        root.put("deletedRecommendedSourceKeys", JSONArray().apply {
            state.deletedRecommendedSourceKeys.forEach { put(it) }
        })
        return root.toString()
    }

    fun decode(raw: String): KnowledgePersistedState {
        val root = JSONObject(raw)
        val rawVersion = root.opt("schemaVersion")
        require((rawVersion is Int || rawVersion is Long) && (rawVersion as Number).toLong() == SCHEMA_VERSION.toLong()) {
            "Unsupported local knowledge schema version: ${rawVersion ?: -1}"
        }
        if (root.has("semanticSearchEnabled")) {
            require(root.get("semanticSearchEnabled") is Boolean) {
                "Invalid local knowledge semanticSearchEnabled field"
            }
        }
        // Mandatory v1 collections: a missing array must fail decoding (read-only recovery)
        // instead of being mistaken for an empty library/document/chunk list that could overwrite
        // the original file.
        val libraries = requiredArray(root, "libraries").let { array ->
            (0 until array.length()).map { index -> decodeLibrary(arrayObject(array, index, "libraries")) }
        }
        val recommendedBanks = optionalObject(root, "recommendedBanks")?.let(::decodeRecommendedBanks) ?: emptyMap()
        val defaultLibraryIds = optionalArray(root, "defaultLibraryIds")?.let { array ->
            val result = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val value = array.opt(index)
                require(value is String && value.isNotBlank() && value.length <= 120) {
                    "Invalid local knowledge defaultLibraryIds[$index]"
                }
                result.add(value)
            }
            result
        } ?: emptySet()
        val deletedRecommendedKeys = optionalArray(root, "deletedRecommendedSourceKeys")?.let { array ->
            val result = LinkedHashSet<String>()
            for (index in 0 until array.length()) {
                val value = array.opt(index)
                require(value is String && value.isNotBlank() && value.length <= 500) {
                    "Invalid local knowledge deletedRecommendedSourceKeys[$index]"
                }
                result.add(value)
            }
            result
        } ?: emptySet()
        return KnowledgePersistedState(
            libraries = libraries,
            semanticSearchEnabled = root.optBoolean("semanticSearchEnabled", false),
            recommendedBanks = recommendedBanks,
            defaultSelectedLibraryIds = defaultLibraryIds,
            deletedRecommendedSourceKeys = deletedRecommendedKeys,
        )
    }

    private fun encodeRecommendedBank(record: RecommendedBankRecord): JSONObject = JSONObject().apply {
        put("repositoryId", record.repositoryId)
        put("decision", record.decision.wire)
        put("libraryId", record.libraryId)
        put("snapshotCommit", record.snapshotCommit)
        put("snapshotVersion", record.snapshotVersion)
        put("decidedAtEpochMs", record.decidedAtEpochMs)
        if (record.lastCheckedAtEpochMs > 0L) put("lastCheckedAtEpochMs", record.lastCheckedAtEpochMs)
        if (record.lastSuccessAtEpochMs > 0L) put("lastSuccessAtEpochMs", record.lastSuccessAtEpochMs)
        if (record.lastError.isNotBlank()) put("lastError", record.lastError.take(300))
    }

    private fun decodeRecommendedBanks(json: JSONObject): Map<String, RecommendedBankRecord> {
        val result = LinkedHashMap<String, RecommendedBankRecord>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            require(key.isNotBlank() && key.length <= 200) { "Invalid local knowledge recommendedBanks key" }
            val value = json.opt(key)
            require(value is JSONObject) { "Invalid local knowledge recommendedBanks[$key]: expected JSON object" }
            val rawDecision = value.opt("decision")
            require(rawDecision is String) { "Invalid local knowledge recommendedBanks[$key].decision" }
            val decision = RecommendedBankDecision.fromWire(rawDecision)
                ?: throw IllegalArgumentException("Invalid local knowledge recommendedBanks[$key].decision: $rawDecision")
            val repositoryId = optionalString(value, "repositoryId")
            require(repositoryId == key) { "Invalid local knowledge recommendedBanks[$key].repositoryId" }
            val decidedAt = if (value.has("decidedAtEpochMs") && !value.isNull("decidedAtEpochMs")) {
                val raw = value.opt("decidedAtEpochMs")
                require(raw is Number) { "Invalid local knowledge recommendedBanks[$key].decidedAtEpochMs" }
                raw.toLong()
            } else {
                0L
            }
            val lastCheckedAt = optionalEpochMs(value, "lastCheckedAtEpochMs", key)
            val lastSuccessAt = optionalEpochMs(value, "lastSuccessAtEpochMs", key)
            result[key] = RecommendedBankRecord(
                repositoryId = repositoryId,
                decision = decision,
                libraryId = optionalString(value, "libraryId").take(120),
                snapshotCommit = optionalString(value, "snapshotCommit").take(64),
                snapshotVersion = optionalString(value, "snapshotVersion").take(80),
                decidedAtEpochMs = decidedAt,
                lastCheckedAtEpochMs = lastCheckedAt,
                lastSuccessAtEpochMs = lastSuccessAt,
                lastError = optionalString(value, "lastError").take(300),
            )
        }
        return result
    }

    private fun optionalEpochMs(json: JSONObject, key: String, parentKey: String): Long {
        if (!json.has(key) || json.isNull(key)) return 0L
        val raw = json.opt(key)
        require(raw is Number) { "Invalid local knowledge recommendedBanks[$parentKey].$key" }
        return raw.toLong().coerceAtLeast(0L)
    }

    private fun optionalString(json: JSONObject, key: String): String {
        if (!json.has(key) || json.isNull(key)) return ""
        val value = json.opt(key)
        require(value is String) { "Invalid local knowledge $key field: expected string" }
        return value
    }

    private fun optionalArray(json: JSONObject, key: String): JSONArray? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key)
        require(value is JSONArray) { "Invalid local knowledge $key field: expected JSON array" }
        return value
    }

    private fun requiredArray(json: JSONObject, key: String): JSONArray {
        require(json.has(key)) { "Missing local knowledge $key field" }
        val value = json.opt(key)
        require(value is JSONArray) { "Invalid local knowledge $key field: expected JSON array" }
        return value
    }

    private fun optionalObject(json: JSONObject, key: String): JSONObject? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.opt(key)
        require(value is JSONObject) { "Invalid local knowledge $key field: expected JSON object" }
        return value
    }

    private fun arrayObject(array: JSONArray, index: Int, key: String): JSONObject {
        val value = array.opt(index)
        require(value is JSONObject) { "Invalid local knowledge $key[$index]: expected JSON object" }
        return value
    }

    private fun encodeLibrary(library: KnowledgeLibrary): JSONObject = JSONObject().apply {
        put("id", library.id)
        put("name", library.name)
        put("description", library.description)
        put("enabled", library.enabled)
        put("createdAtEpochMs", library.createdAtEpochMs)
        put("updatedAtEpochMs", library.updatedAtEpochMs)
        put("documents", JSONArray().apply {
            library.documents.forEach { put(encodeDocument(it)) }
        })
    }

    private fun decodeLibrary(json: JSONObject): KnowledgeLibrary {
        val id = json.getString("id").take(120)
        return KnowledgeLibrary(
            id = id,
            name = json.optString("name").take(KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS),
            description = json.optString("description").take(KnowledgeTextLimits.MAX_LIBRARY_DESCRIPTION_CHARS),
            enabled = json.optBoolean("enabled", true),
            createdAtEpochMs = json.optLong("createdAtEpochMs", 0L),
            updatedAtEpochMs = json.optLong("updatedAtEpochMs", 0L),
            documents = requiredArray(json, "documents").let { array ->
                (0 until minOf(array.length(), KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY)).map { index ->
                    decodeDocument(id, arrayObject(array, index, "documents"))
                }
            },
        )
    }

    private fun encodeDocument(document: KnowledgeDocument): JSONObject = JSONObject().apply {
        put("id", document.id)
        put("title", document.title)
        put("sourceType", document.sourceType.wire)
        put("sourceUri", document.sourceUri)
        put("sourcePath", document.sourcePath)
        put("importedAtEpochMs", document.importedAtEpochMs)
        put("contentHash", document.contentHash)
        put("metadata", JSONObject().apply { document.metadata.forEach { (key, value) -> put(key, value) } })
        put("license", document.license)
        put("originalChars", document.originalChars)
        put("chunks", JSONArray().apply {
            document.chunks.forEach { put(encodeChunk(it)) }
        })
    }

    private fun decodeDocument(libraryId: String, json: JSONObject): KnowledgeDocument {
        val id = json.getString("id").take(120)
        val metadataJson = optionalObject(json, "metadata")
        val metadata = buildMap {
            if (metadataJson != null) {
                val keys = metadataJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = metadataJson.optString(key).take(500)
                    if (key.isNotBlank() && value.isNotBlank()) put(key.take(80), value)
                }
            }
        }
        val chunks = requiredArray(json, "chunks").let { array ->
            (0 until minOf(array.length(), KnowledgeTextLimits.MAX_CHUNKS_PER_DOCUMENT)).map { index ->
                decodeChunk(id, arrayObject(array, index, "chunks"))
            }
        }
        return KnowledgeDocument(
            id = id,
            title = json.optString("title").take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sourceType = KnowledgeSourceType.fromWire(json.optString("sourceType")),
            sourceUri = json.optString("sourceUri").take(1_000),
            sourcePath = json.optString("sourcePath").take(500),
            importedAtEpochMs = json.optLong("importedAtEpochMs", 0L),
            contentHash = json.optString("contentHash").take(128),
            chunks = chunks,
            metadata = metadata,
            license = json.optString("license").take(200),
            originalChars = json.optInt("originalChars", 0).coerceAtLeast(0),
        )
    }

    private fun encodeChunk(chunk: KnowledgeChunk): JSONObject = JSONObject().apply {
        put("id", chunk.id)
        put("chunkIndex", chunk.chunkIndex)
        put("heading", chunk.heading)
        put("locator", chunk.locator)
        put("text", chunk.text)
        if (chunk.page != null) put("page", chunk.page)
        put("charStart", chunk.charStart)
        put("charEnd", chunk.charEnd)
        put("attribution", chunk.attribution)
    }

    private fun decodeChunk(documentId: String, json: JSONObject): KnowledgeChunk {
        val chunkIndex = json.optInt("chunkIndex", 0).coerceAtLeast(0)
        return KnowledgeChunk(
            id = json.optString("id", "$documentId#$chunkIndex").take(160),
            chunkIndex = chunkIndex,
            heading = json.optString("heading").take(200),
            locator = json.optString("locator").take(300),
            text = json.optString("text").take(KnowledgeTextLimits.MAX_CHUNK_CHARS + 300),
            page = if (json.has("page") && !json.isNull("page")) json.optInt("page", 0).takeIf { it > 0 } else null,
            charStart = json.optInt("charStart", 0).coerceAtLeast(0),
            charEnd = json.optInt("charEnd", 0).coerceAtLeast(0),
            attribution = json.optString("attribution").take(400),
        )
    }
}

internal class JsonKnowledgeStorage(
    private val file: File,
) : LocalKnowledgeStorage {
    override fun load(): Result<KnowledgePersistedState> = runCatching {
        if (!file.exists()) return@runCatching KnowledgePersistedState()
        if (file.length() > 40L * 1024 * 1024) error("本地知识库数据文件超过大小限制")
        KnowledgeJsonCodec.decode(file.readText(StandardCharsets.UTF_8))
    }

    override fun save(state: KnowledgePersistedState): Result<Unit> = runCatching {
        val directory = file.parentFile ?: error("本地知识库目录无效")
        if (!directory.exists()) check(directory.mkdirs() || directory.exists()) { "无法创建本地知识库目录" }
        val temp = File(directory, "${file.name}.tmp")
        val bytes = KnowledgeJsonCodec.encode(state).toByteArray(StandardCharsets.UTF_8)
        temp.writeBytes(bytes)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
