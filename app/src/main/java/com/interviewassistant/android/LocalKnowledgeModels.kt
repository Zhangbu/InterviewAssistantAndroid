package com.interviewassistant.android

import java.security.MessageDigest
import java.util.Locale

internal enum class KnowledgeSourceType(val wire: String) {
    PDF("pdf"),
    WORD("word"),
    TEXT("text"),
    MARKDOWN("markdown"),
    JSON("json"),
    GITHUB("github"),
    WEBPAGE("webpage");

    companion object {
        fun fromWire(value: String?): KnowledgeSourceType =
            entries.firstOrNull { it.wire == value } ?: TEXT
    }
}

internal data class KnowledgeChunk(
    val id: String,
    val chunkIndex: Int,
    val heading: String = "",
    val locator: String = "",
    val text: String,
    val page: Int? = null,
    val charStart: Int = 0,
    val charEnd: Int = 0,
    val attribution: String = "",
)

internal data class KnowledgeDocument(
    val id: String,
    val title: String,
    val sourceType: KnowledgeSourceType,
    val sourceUri: String = "",
    val sourcePath: String = "",
    val importedAtEpochMs: Long = 0L,
    val contentHash: String = "",
    val chunks: List<KnowledgeChunk> = emptyList(),
    val metadata: Map<String, String> = emptyMap(),
    val license: String = "",
    val originalChars: Int = 0,
) {
    val chunkCount: Int get() = chunks.size
}

internal data class KnowledgeLibrary(
    val id: String,
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val documents: List<KnowledgeDocument> = emptyList(),
) {
    val documentCount: Int get() = documents.size
    val chunkCount: Int get() = documents.sumOf { it.chunks.size }
}

internal data class KnowledgePersistedState(
    val libraries: List<KnowledgeLibrary> = emptyList(),
    val semanticSearchEnabled: Boolean = false,
    /**
     * Persistent per-repository decisions for built-in recommended question banks, keyed by the
     * stable repository identifier (for example `github:owner/repo`). A recorded decision is never
     * silently reversed by restarts, upgrades, snapshot changes or an empty library list.
     */
    val recommendedBanks: Map<String, RecommendedBankRecord> = emptyMap(),
    /**
     * Durable per-library opt-in for automatic participation in every new interview session.
     * Session-scoped selection is still kept separately and is never persisted. Defaults only
     * apply to libraries that still exist and are enabled; deleting a library removes it here.
     */
    val defaultSelectedLibraryIds: Set<String> = emptySet(),
    /**
     * Source identity keys of recommended-bank categories the user explicitly removed. These
     * tokens survive restarts and snapshot refreshes so automatic/manual merges never resurrect a
     * deleted category; only explicit re-import of the recommended bank clears them.
     */
    val deletedRecommendedSourceKeys: Set<String> = emptySet(),
)

internal data class KnowledgeSection(
    val heading: String = "",
    val text: String,
    val page: Int? = null,
    val locator: String = "",
    val attribution: String = "",
)

internal data class ParsedKnowledgeContent(
    val suggestedTitle: String,
    val sections: List<KnowledgeSection>,
    val metadata: Map<String, String> = emptyMap(),
    val license: String = "",
    val originalChars: Int = 0,
)

internal data class KnowledgeDocumentDraft(
    val title: String,
    val sourceType: KnowledgeSourceType,
    val sourceUri: String = "",
    val sourcePath: String = "",
    val sections: List<KnowledgeSection>,
    val metadata: Map<String, String> = emptyMap(),
    val license: String = "",
    val contentHash: String = "",
    val originalChars: Int = 0,
)

internal data class KnowledgeSourceRef(
    val libraryId: String,
    val libraryName: String,
    val documentId: String,
    val documentTitle: String,
    val sourceType: KnowledgeSourceType,
    val sourceUri: String = "",
    val sourcePath: String = "",
    val locator: String = "",
    val page: Int? = null,
    val license: String = "",
    val attribution: String = "",
    val metadata: Map<String, String> = emptyMap(),
)

internal enum class KnowledgeMatchMode { FULL_TEXT, SEMANTIC, HYBRID }
internal enum class KnowledgeRetrievalStrategy { FULL_TEXT, HYBRID }

internal data class KnowledgeSearchHit(
    val chunk: KnowledgeChunk,
    val source: KnowledgeSourceRef,
    val score: Double,
    val ftsScore: Double = 0.0,
    val semanticScore: Double = 0.0,
    val ftsRank: Int? = null,
    val semanticRank: Int? = null,
    val matchMode: KnowledgeMatchMode = KnowledgeMatchMode.FULL_TEXT,
)

internal data class KnowledgeRetrievalOutcome(
    val query: String,
    val hits: List<KnowledgeSearchHit> = emptyList(),
    val strategy: KnowledgeRetrievalStrategy = KnowledgeRetrievalStrategy.FULL_TEXT,
    val semanticRequested: Boolean = false,
    val semanticUsed: Boolean = false,
    val downgradedFromSemantic: Boolean = false,
    val downgradeReason: String = "",
    val searchedLibraryIds: Set<String> = emptySet(),
    val candidateChunkCount: Int = 0,
    val authorizationRevision: Long = 0L,
    val authorizationRevoked: Boolean = false,
) {
    /**
     * Renders the bounded prompt context and returns exactly the hits actually present in that
     * rendered context. UI/history sources must be derived from this list so they can never list a
     * source that was dropped by the 6,000-character prompt budget.
     */
    fun renderedContext(
        maxChars: Int = 6_000,
        includeSourceLocation: Boolean = true,
    ): Pair<String, List<KnowledgeSearchHit>> {
        if (hits.isEmpty() || maxChars <= 0) return "" to emptyList()
        val builder = StringBuilder()
        val included = ArrayList<KnowledgeSearchHit>()
        hits.forEachIndexed { index, hit ->
            val block = buildString {
                append("[LocalKB ").append(index + 1).append("] ")
                append(hit.source.documentTitle.take(160)).append(" | ")
                append("library=").append(hit.source.libraryName.take(80)).append(" | ")
                append("source=").append(hit.source.sourceType.wire)
                if (includeSourceLocation) {
                    val uri = hit.source.sourceUri.ifBlank { hit.source.sourcePath }
                    if (uri.isNotBlank()) append(":").append(uri.take(240))
                    if (hit.source.locator.isNotBlank()) append(" | locator=").append(hit.source.locator.take(160))
                    if (hit.source.attribution.isNotBlank()) append(" | attribution=").append(hit.source.attribution.take(240))
                }
                append('\n')
                append(hit.chunk.text.trim())
            }
            val separator = if (builder.isEmpty()) "" else "\n\n"
            val remaining = maxChars - builder.length - separator.length
            if (remaining <= 80) return@forEachIndexed
            builder.append(separator)
            if (block.length <= remaining) builder.append(block)
            else builder.append(block.take(remaining))
            included.add(hit)
        }
        return builder.toString().trim().take(maxChars) to included
    }

    fun context(maxChars: Int = 6_000): String = renderedContext(maxChars).first

    fun includedHits(maxChars: Int = 6_000): List<KnowledgeSearchHit> = renderedContext(maxChars).second
}

internal enum class KnowledgeImportFailure {
    UNSUPPORTED_FORMAT,
    EMPTY_CONTENT,
    TOO_LARGE,
    DUPLICATE,
    INVALID_INPUT,
    NETWORK,
    TIMEOUT,
    PROXY_UNVERIFIABLE,
    CANCELLED,
    BUSY,
    STORAGE_FAILURE,
    EXPORT_INTERFACE_UNAVAILABLE,
}

internal data class KnowledgeImportedDocumentInfo(
    val id: String,
    val title: String,
    val sourceType: KnowledgeSourceType,
    val chunkCount: Int,
    val sourcePath: String = "",
)

internal sealed interface KnowledgeImportOutcome {
    data class Success(
        val libraryId: String,
        val documents: List<KnowledgeImportedDocumentInfo>,
        val skippedPaths: List<String> = emptyList(),
        val skippedUnchangedPaths: List<String> = emptyList(),
        val updatedPaths: List<String> = emptyList(),
    ) : KnowledgeImportOutcome

    data class Failure(
        val reason: KnowledgeImportFailure,
        val message: String,
        val httpStatus: Int? = null,
    ) : KnowledgeImportOutcome
}

internal class KnowledgeImportException(
    val reason: KnowledgeImportFailure,
    message: String,
    val httpStatus: Int? = null,
) : Exception(message)

internal object KnowledgeHashing {
    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }

    fun normalizeForHash(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n')
            .lineSequence()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter(String::isNotBlank)
            .joinToString("\n")
            .lowercase(Locale.ROOT)
}

internal object KnowledgeTextLimits {
    const val MAX_LOCAL_FILE_BYTES = 15 * 1024 * 1024
    const val MAX_LIBRARIES = 20
    const val MAX_DOCUMENTS_PER_LIBRARY = 150
    const val MAX_TOTAL_CHUNKS = 8_000
    const val MAX_LIBRARY_NAME_CHARS = 60
    const val MAX_LIBRARY_DESCRIPTION_CHARS = 240
    const val MAX_DOCUMENT_TITLE_CHARS = 200
    const val MAX_IMPORT_FILES_GITHUB = 40
    const val MAX_GITHUB_FILE_BYTES = 512 * 1024
    const val MAX_GITHUB_TOTAL_BYTES = 3 * 1024 * 1024
    const val MAX_WEBPAGE_BYTES = 1_500_000
    const val MAX_CHUNK_CHARS = 1_000
    const val TARGET_CHUNK_CHARS = 700
    const val CHUNK_OVERLAP_CHARS = 80
    const val MAX_CHUNKS_PER_DOCUMENT = 1_000
}

/**
 * Explicit remote-sync contract. The question-bank repository only publishes data files;
 * it does not expose an export/sync API. Remote document sync must therefore stay
 * unavailable until a real server export interface exists, and local documents are
 * never silently uploaded as a substitute.
 */
internal object RemoteKnowledgeSyncContract {
    const val REQUIRED_SERVER_CAPABILITY: String = "/api/knowledge/export (not provided by current question-bank repo or RAG server)"
    const val STATUS_CODE: String = "EXPORT_INTERFACE_UNAVAILABLE"
    const val USER_MESSAGE: String =
        "远程正文同步暂不可用：当前服务端/题库仓库尚未提供导出接口（/api/knowledge/export），本版本不会上传本地文档。"
}

internal class RemoteKnowledgeSyncResult(
    val successful: Boolean = false,
    val statusCode: String = RemoteKnowledgeSyncContract.STATUS_CODE,
    val dependency: String = RemoteKnowledgeSyncContract.REQUIRED_SERVER_CAPABILITY,
    val uploadedDocumentCount: Int = 0,
    val addedCount: Int = 0,
    val updatedCount: Int = 0,
    val unchangedCount: Int = 0,
    val removedCount: Int = 0,
    val documentCount: Int = 0,
    val lastSyncedAtEpochMs: Long = 0L,
    val lastError: String = "",
    val httpStatus: Int? = null,
    val libraryId: String = "",
    private val messageOverride: String? = null,
) {
    val message: String get() = messageOverride ?: RemoteKnowledgeSyncContract.USER_MESSAGE
}

internal enum class KnowledgeSemanticAvailability(val wire: String) {
    AVAILABLE("available"),
    UNAVAILABLE("unavailable"),
}

internal interface KnowledgeSemanticEncoder {
    val id: String
    val available: Boolean get() = true
    val unavailableReason: String get() = ""
    fun encode(text: String): FloatArray?
}

/**
 * Lightweight deterministic local semantic encoder based on feature hashing of terms,
 * Chinese bigrams and a small built-in bilingual concept expansion table. It is an
 * offline lexical-concept vector fallback, requires no model download and never calls
 * a network service. If a future local embedding model is injected through this
 * interface, retrieval degrades to full-text whenever [available] is false.
 */
internal class HashedKnowledgeSemanticEncoder(
    private val dimensions: Int = 384,
) : KnowledgeSemanticEncoder {
    override val id: String = "local-hash-concept-v1"

    override fun encode(text: String): FloatArray? {
        if (text.isBlank() || dimensions <= 0) return null
        val lower = text.lowercase(Locale.ROOT)
        val counts = LinkedHashMap<String, Int>()
        KnowledgeTokenizer.terms(text).forEach { term ->
            counts[term] = (counts[term] ?: 0) + 1
        }
        KnowledgeSemanticConcepts.expand(lower).forEach { concept ->
            counts[concept] = (counts[concept] ?: 0) + 1
        }
        if (counts.isEmpty()) return null
        val vector = FloatArray(dimensions)
        counts.forEach { (term, count) ->
            val hash = term.hashCode()
            val index = (hash and 0x7fffffff) % dimensions
            val sign = if ((hash ushr 15) and 1 == 0) 1f else -1f
            val weight = (1.0 + kotlin.math.ln(1.0 + count.toDouble())).toFloat() *
                if (term.startsWith("concept:")) 1.8f else 1f
            vector[index] += sign * weight
        }
        var normSquared = 0.0
        vector.forEach { normSquared += it.toDouble() * it.toDouble() }
        if (normSquared <= 1e-8) return null
        val norm = kotlin.math.sqrt(normSquared).toFloat()
        for (index in vector.indices) vector[index] /= norm
        return vector
    }

    companion object {
        fun cosine(left: FloatArray, right: FloatArray): Double {
            if (left.size != right.size) return 0.0
            var dot = 0.0
            var leftNorm = 0.0
            var rightNorm = 0.0
            for (index in left.indices) {
                val a = left[index].toDouble()
                val b = right[index].toDouble()
                dot += a * b
                leftNorm += a * a
                rightNorm += b * b
            }
            if (leftNorm <= 1e-12 || rightNorm <= 1e-12) return 0.0
            return dot / (kotlin.math.sqrt(leftNorm) * kotlin.math.sqrt(rightNorm))
        }
    }
}

internal object KnowledgeSemanticConcepts {
    private val conceptPatterns: List<Pair<String, List<String>>> = listOf(
        "concept:cache" to listOf("缓存", "cache", "caching", "redis", "memcached"),
        "concept:queue" to listOf("消息队列", "message queue", "kafka", "rabbitmq", "rocketmq"),
        "concept:database" to listOf("数据库", "database", "mysql", "postgres", "postgresql", "sqlite"),
        "concept:index" to listOf("索引", "index", "b+树", "btree", "lsm"),
        "concept:concurrency" to listOf("并发", "concurrency", "线程", "thread", "锁", "lock", "mutex"),
        "concept:distributed" to listOf("分布式", "distributed", "微服务", "microservice", "集群", "cluster"),
        "concept:network" to listOf("网络", "network", "tcp", "udp", "http", "https"),
        "concept:container" to listOf("容器", "container", "docker", "kubernetes", "k8s"),
        "concept:transaction" to listOf("事务", "transaction", "acid"),
        "concept:algorithm" to listOf("算法", "algorithm", "复杂度", "complexity"),
        "concept:performance" to listOf("性能", "performance", "latency", "延迟", "吞吐", "throughput", "qps"),
        "concept:security" to listOf("安全", "security", "oauth", "jwt", "加密", "encryption"),
    )

    fun expand(lowerText: String): List<String> {
        if (lowerText.isBlank()) return emptyList()
        return conceptPatterns.mapNotNull { (concept, keywords) ->
            if (keywords.any { keyword -> containsKeyword(lowerText, keyword) }) concept else null
        }
    }

    private fun containsKeyword(lowerText: String, keyword: String): Boolean {
        if (keyword.any { it.code in 0x3400..0x9fff }) return lowerText.contains(keyword)
        val pattern = Regex("(?<![a-z0-9_])${Regex.escape(keyword)}(?![a-z0-9_])")
        return pattern.containsMatchIn(lowerText)
    }
}

internal object KnowledgeTokenizer {
    private val latinPattern = Regex("[a-z0-9][a-z0-9_+#.-]*")
    private val hanPattern = Regex("[\\u3400-\\u9fff]+")

    fun terms(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val result = ArrayList<String>()
        val lower = text.lowercase(Locale.ROOT)
        latinPattern.findAll(lower).forEach { match ->
            val token = match.value.trim('.', '-')
            if (token.length >= 2) result.add(token)
        }
        hanPattern.findAll(text).forEach { match ->
            val sequence = match.value
            if (sequence.length == 1) {
                result.add(sequence)
            } else {
                for (index in 0 until sequence.length - 1) {
                    result.add(sequence.substring(index, index + 2))
                }
                if (sequence.length in 3..8) result.add(sequence)
            }
        }
        return result
    }

    fun queryTerms(text: String): List<String> = terms(text).distinct()
}

internal class InMemoryKnowledgeStorage(
    initial: KnowledgePersistedState = KnowledgePersistedState(),
    var failNextSave: Boolean = false,
) : LocalKnowledgeStorage {
    var persisted: KnowledgePersistedState = initial
    var saveCount: Int = 0

    override fun load(): Result<KnowledgePersistedState> = Result.success(persisted)

    override fun save(state: KnowledgePersistedState): Result<Unit> {
        saveCount += 1
        if (failNextSave) {
            failNextSave = false
            return Result.failure(IllegalStateException("模拟本地保存失败"))
        }
        persisted = state
        return Result.success(Unit)
    }
}
