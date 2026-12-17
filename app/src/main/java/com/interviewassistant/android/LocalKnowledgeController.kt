package com.interviewassistant.android

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class LocalKnowledgeUiState(
    val libraries: List<KnowledgeLibrary> = emptyList(),
    val selectedLibraryIds: Set<String> = emptySet(),
    val semanticSearchEnabled: Boolean = false,
    val semanticAvailable: Boolean = true,
    val semanticUnavailableReason: String = "",
    val importing: Boolean = false,
    val importStage: String = "",
    val lastNotice: String = "",
    val lastError: String = "",
    val lastImportOutcome: KnowledgeImportOutcome? = null,
    val loadWarning: String = "",
    val remoteSyncStatus: RemoteKnowledgeSyncResult = RemoteKnowledgeSyncResult(),
) {
    val selectedActiveLibraryCount: Int
        get() = libraries.count { it.enabled && selectedLibraryIds.contains(it.id) }
    val totalDocumentCount: Int get() = libraries.sumOf { it.documentCount }
    val totalChunkCount: Int get() = libraries.sumOf { it.chunkCount }
    val semanticStatusLabel: String
        get() = when {
            !semanticAvailable -> "不可用：${semanticUnavailableReason.ifBlank { "本地语义编码器不可用" }}"
            semanticSearchEnabled -> "已开启（本地轻量语义 + 全文混合排序）"
            else -> "已关闭（仅本地全文检索）"
        }
}

internal class LocalKnowledgeController(
    private val storage: LocalKnowledgeStorage,
    private val remoteImporter: KnowledgeRemoteImporter,
    private val pdfExtractor: KnowledgePdfExtractor? = null,
    private val semanticEncoder: KnowledgeSemanticEncoder = HashedKnowledgeSemanticEncoder(),
    private val now: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private var current: KnowledgePersistedState
    private val _state: MutableStateFlow<LocalKnowledgeUiState>
    private val semanticCache = ConcurrentHashMap<String, FloatArray>()
    private var activeImportToken = 0L

    internal val state: StateFlow<LocalKnowledgeUiState> get() = _state.asStateFlow()

    init {
        val loaded = storage.load()
        val persisted = loaded.getOrElse { KnowledgePersistedState() }
        val validIds = persisted.libraries.map { it.id }.toSet()
        current = persisted.copy(
            sessionSelectedLibraryIds = persisted.sessionSelectedLibraryIds
                .filterTo(LinkedHashSet()) { it in validIds },
        )
        _state = MutableStateFlow(
            LocalKnowledgeUiState(
                libraries = current.libraries,
                selectedLibraryIds = current.sessionSelectedLibraryIds,
                semanticSearchEnabled = current.semanticSearchEnabled,
                semanticAvailable = semanticEncoder.available,
                semanticUnavailableReason = semanticEncoder.unavailableReason,
                loadWarning = if (loaded.isFailure) {
                    "本地知识库数据读取失败，已使用空状态；原文件未被覆盖。"
                } else "",
            ),
        )
    }

    fun search(query: String, topK: Int = LocalKnowledgeRetriever.DEFAULT_TOP_K): KnowledgeRetrievalOutcome {
        val snapshot = synchronized(lock) { current }
        return LocalKnowledgeRetriever.search(
            query = query,
            libraries = snapshot.libraries,
            selectedLibraryIds = snapshot.sessionSelectedLibraryIds,
            semanticEnabled = snapshot.semanticSearchEnabled,
            encoder = semanticEncoder,
            semanticCache = semanticCache,
            topK = topK,
        )
    }

    fun retrieveForInterview(query: String, topK: Int = 5): KnowledgeRetrievalOutcome = search(query, topK)

    fun buildInterviewContext(query: String, maxChars: Int = 6_000): String =
        retrieveForInterview(query).context(maxChars)

    fun requestRemoteContentSync(): RemoteKnowledgeSyncResult {
        val result = RemoteKnowledgeSyncResult()
        synchronized(lock) {
            _state.value = _state.value.copy(lastNotice = result.message, lastError = "")
        }
        return result
    }

    fun createLibrary(name: String, description: String = ""): Result<KnowledgeLibrary> = synchronized(lock) {
        try {
            val cleanName = validateLibraryName(name)
            if (current.libraries.size >= KnowledgeTextLimits.MAX_LIBRARIES) {
                return failResult("最多保存 ${KnowledgeTextLimits.MAX_LIBRARIES} 个知识库，请先删除旧知识库。")
            }
            val timestamp = now()
            val library = KnowledgeLibrary(
                id = "kb-${UUID.randomUUID()}",
                name = cleanName,
                description = description.trim().take(KnowledgeTextLimits.MAX_LIBRARY_DESCRIPTION_CHARS),
                enabled = true,
                createdAtEpochMs = timestamp,
                updatedAtEpochMs = timestamp,
            )
            val updated = current.copy(
                libraries = current.libraries + library,
                sessionSelectedLibraryIds = current.sessionSelectedLibraryIds + library.id,
            )
            commit(updated, "已创建知识库「$cleanName」。").map { library }
        } catch (error: IllegalArgumentException) {
            failResult(error.message ?: "知识库名称无效。")
        }
    }

    fun updateLibrary(libraryId: String, name: String, description: String? = null): Result<Unit> = synchronized(lock) {
        try {
            val existing = current.libraries.firstOrNull { it.id == libraryId }
                ?: return failResult("目标知识库不存在。")
            val cleanName = validateLibraryName(name, excludeId = libraryId)
            val updatedLibrary = existing.copy(
                name = cleanName,
                description = (description ?: existing.description)
                    .trim().take(KnowledgeTextLimits.MAX_LIBRARY_DESCRIPTION_CHARS),
                updatedAtEpochMs = now(),
            )
            val updated = current.copy(
                libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
            )
            commit(updated, "已更新知识库「$cleanName」。")
        } catch (error: IllegalArgumentException) {
            failResult(error.message ?: "知识库更新失败。")
        }
    }

    fun deleteLibrary(libraryId: String): Result<Unit> = synchronized(lock) {
        val existing = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        val updated = current.copy(
            libraries = current.libraries.filterNot { it.id == libraryId },
            sessionSelectedLibraryIds = current.sessionSelectedLibraryIds - libraryId,
        )
        val result = commit(updated, "已删除知识库「${existing.name}」。")
        if (result.isSuccess) clearSemanticCacheForLibrary(libraryId)
        result
    }

    fun setLibraryEnabled(libraryId: String, enabled: Boolean): Result<Unit> = synchronized(lock) {
        val existing = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        val updatedLibrary = existing.copy(enabled = enabled, updatedAtEpochMs = now())
        val updated = current.copy(
            libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
        )
        commit(
            updated,
            if (enabled) "已启用知识库「${existing.name}」。" else "已停用知识库「${existing.name}」，检索不会召回其中内容。",
        )
    }

    fun setLibrarySelectedForSession(libraryId: String, selected: Boolean): Result<Unit> = synchronized(lock) {
        if (current.libraries.none { it.id == libraryId }) return failResult("目标知识库不存在。")
        val selection = current.sessionSelectedLibraryIds.toMutableSet()
        if (selected) selection.add(libraryId) else selection.remove(libraryId)
        val updated = current.copy(sessionSelectedLibraryIds = selection)
        commit(updated, if (selected) "已加入本场知识库范围。" else "已从本场知识库范围移除。")
    }

    fun setSemanticSearchEnabled(enabled: Boolean): Result<Unit> = synchronized(lock) {
        val updated = current.copy(semanticSearchEnabled = enabled)
        val notice = when {
            !enabled -> "已关闭本地语义检索，使用全文检索。"
            !semanticEncoder.available -> "本地语义检索不可用，当前会降级为全文检索。"
            else -> "已开启本地语义检索（本地轻量语义向量与全文混合排序，不上传文档）。"
        }
        commit(updated, notice)
    }

    fun removeDocument(libraryId: String, documentId: String): Result<Unit> = synchronized(lock) {
        val library = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        if (library.documents.none { it.id == documentId }) return failResult("目标文档不存在。")
        val updatedLibrary = library.copy(
            documents = library.documents.filterNot { it.id == documentId },
            updatedAtEpochMs = now(),
        )
        val updated = current.copy(
            libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
        )
        val result = commit(updated, "已删除文档，后续检索不再召回。")
        if (result.isSuccess) clearSemanticCacheForDocument(documentId)
        result
    }

    fun noteFilePickerCancelled() {
        synchronized(lock) {
            _state.value = _state.value.copy(
                importing = false,
                importStage = "",
                lastNotice = "已取消导入。",
                lastError = "",
                lastImportOutcome = KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。"),
            )
        }
    }

    suspend fun importLocalFile(libraryId: String, fileName: String, bytes: ByteArray): KnowledgeImportOutcome {
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在解析本地文件…") ?: return busyImportFailure()
        return runImport(token) {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val draft = buildLocalDraft(fileName, bytes)
                currentCoroutineContext().ensureActive()
                applyImport(token, libraryId, listOf(draft), emptyList())
            }
        }
    }

    suspend fun importLocalUri(context: Context, libraryId: String, uri: Uri): KnowledgeImportOutcome {
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在读取本地文件…") ?: return busyImportFailure()
        return runImport(token) {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val (fileName, bytes) = AndroidLocalFileReader.read(context, uri)
                currentCoroutineContext().ensureActive()
                val draft = buildLocalDraft(fileName, bytes)
                currentCoroutineContext().ensureActive()
                applyImport(token, libraryId, listOf(draft), emptyList())
            }
        }
    }

    suspend fun importGitHub(libraryId: String, url: String): KnowledgeImportOutcome {
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在获取公开 GitHub 仓库内容…") ?: return busyImportFailure()
        return runImport(token) {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val batch = remoteImporter.importGitHub(url)
                currentCoroutineContext().ensureActive()
                applyImport(token, libraryId, batch.documents, batch.skippedPaths)
            }
        }
    }

    suspend fun importWebPage(libraryId: String, url: String): KnowledgeImportOutcome {
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在获取公开网页正文…") ?: return busyImportFailure()
        return runImport(token) {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val draft = remoteImporter.importWebPage(url)
                currentCoroutineContext().ensureActive()
                applyImport(token, libraryId, listOf(draft), emptyList())
            }
        }
    }

    private suspend fun runImport(
        token: Long,
        block: suspend () -> KnowledgeImportOutcome,
    ): KnowledgeImportOutcome {
        return try {
            val outcome = block()
            finishImport(token, outcome)
            outcome
        } catch (cancelled: CancellationException) {
            finishImport(token, KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。"))
            throw cancelled
        } catch (error: KnowledgeImportException) {
            val outcome = KnowledgeImportOutcome.Failure(error.reason, error.message ?: "导入失败。", error.httpStatus)
            finishImport(token, outcome)
            outcome
        } catch (_: Exception) {
            val outcome = KnowledgeImportOutcome.Failure(
                KnowledgeImportFailure.INVALID_INPUT,
                "导入失败，请检查文件格式或网络状态后重试。",
            )
            finishImport(token, outcome)
            outcome
        }
    }

    private fun buildLocalDraft(fileName: String, bytes: ByteArray): KnowledgeDocumentDraft {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
            .trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
        if (safeName.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "文件名无效，未导入。")
        }
        val parsed = KnowledgeDocumentParser.parseLocalFile(safeName, bytes, pdfExtractor)
        val sections = parsed.content.sections
        return KnowledgeDocumentDraft(
            title = parsed.content.suggestedTitle.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sourceType = parsed.sourceType,
            sourceUri = "",
            sourcePath = safeName,
            sections = sections,
            metadata = parsed.content.metadata + mapOf("originalFileName" to safeName),
            license = parsed.content.license,
            contentHash = contentHashForSections(sections),
            originalChars = parsed.content.originalChars,
        )
    }

    private fun applyImport(
        token: Long,
        libraryId: String,
        drafts: List<KnowledgeDocumentDraft>,
        skippedPaths: List<String>,
    ): KnowledgeImportOutcome {
        synchronized(lock) {
            if (token != activeImportToken || !_state.value.importing) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "导入任务已取消。")
            }
            val library = current.libraries.firstOrNull { it.id == libraryId }
                ?: return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.INVALID_INPUT, "目标知识库不存在。")
            if (drafts.isEmpty()) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.EMPTY_CONTENT, "没有可导入的文档内容。")
            }
            if (library.documents.size + drafts.size > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
                return KnowledgeImportOutcome.Failure(
                    KnowledgeImportFailure.TOO_LARGE,
                    "知识库文档数量已达上限（${KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY}），请先删除旧文档。",
                )
            }
            val existingHashes = library.documents.mapNotNull { it.contentHash.takeIf(String::isNotBlank) }.toHashSet()
            val batchHashes = HashSet<String>()
            val importedDocs = ArrayList<KnowledgeDocument>(drafts.size)
            var addedChunks = 0
            for (draft in drafts) {
                val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
                if (hash in existingHashes || !batchHashes.add(hash)) {
                    return KnowledgeImportOutcome.Failure(
                        KnowledgeImportFailure.DUPLICATE,
                        "「${library.name}」中已存在相同内容的文档，未重复导入。",
                    )
                }
                val documentId = "doc-${UUID.randomUUID()}"
                val chunks = KnowledgeChunker.chunk(documentId, draft.sections)
                if (chunks.isEmpty()) {
                    return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.EMPTY_CONTENT, "文档没有可导入的正文内容。")
                }
                addedChunks += chunks.size
                importedDocs.add(
                    KnowledgeDocument(
                        id = documentId,
                        title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                        sourceType = draft.sourceType,
                        sourceUri = draft.sourceUri.take(1_000),
                        sourcePath = draft.sourcePath.take(500),
                        importedAtEpochMs = now(),
                        contentHash = hash,
                        chunks = chunks,
                        metadata = draft.metadata,
                        license = draft.license.take(200),
                        originalChars = draft.originalChars.coerceAtLeast(0),
                    ),
                )
            }
            val existingChunks = current.libraries.sumOf { it.chunkCount }
            if (existingChunks + addedChunks > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
                return KnowledgeImportOutcome.Failure(
                    KnowledgeImportFailure.TOO_LARGE,
                    "本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），请先删除旧文档。",
                )
            }
            val updatedLibrary = library.copy(
                documents = library.documents + importedDocs,
                updatedAtEpochMs = now(),
            )
            val updated = current.copy(
                libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
            )
            val saved = storage.save(updated)
            if (saved.isFailure) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.STORAGE_FAILURE, "本地知识库保存失败，新文档未写入。")
            }
            current = updated
            _state.value = _state.value.copy(
                libraries = updated.libraries,
                selectedLibraryIds = updated.sessionSelectedLibraryIds,
                semanticSearchEnabled = updated.semanticSearchEnabled,
            )
            return KnowledgeImportOutcome.Success(
                libraryId = libraryId,
                documents = importedDocs.map { document ->
                    KnowledgeImportedDocumentInfo(
                        id = document.id,
                        title = document.title,
                        sourceType = document.sourceType,
                        chunkCount = document.chunks.size,
                        sourcePath = document.sourcePath,
                    )
                },
                skippedPaths = skippedPaths.distinct(),
            )
        }
    }

    private fun beginImport(stage: String): Long? = synchronized(lock) {
        val snapshot = _state.value
        if (snapshot.importing) {
            _state.value = snapshot.copy(lastError = "已有导入任务正在进行，请等待完成或取消。", lastNotice = "")
            return null
        }
        val token = ++activeImportToken
        _state.value = snapshot.copy(
            importing = true,
            importStage = stage,
            lastNotice = "",
            lastError = "",
            lastImportOutcome = null,
        )
        token
    }

    private fun finishImport(token: Long, outcome: KnowledgeImportOutcome) {
        synchronized(lock) {
            if (token != activeImportToken) return
            val snapshot = _state.value
            val notice = when (outcome) {
                is KnowledgeImportOutcome.Success -> {
                    val libraryName = current.libraries.firstOrNull { it.id == outcome.libraryId }?.name.orEmpty()
                    val skippedNote = if (outcome.skippedPaths.isNotEmpty()) "，跳过 ${outcome.skippedPaths.size} 个文件" else ""
                    val chunkCount = outcome.documents.sumOf { it.chunkCount }
                    "已导入 ${outcome.documents.size} 份文档（$chunkCount 个片段）到「$libraryName」$skippedNote。"
                }
                is KnowledgeImportOutcome.Failure -> {
                    if (outcome.reason == KnowledgeImportFailure.CANCELLED) "已取消导入。" else ""
                }
            }
            _state.value = snapshot.copy(
                importing = false,
                importStage = "",
                lastImportOutcome = outcome,
                lastNotice = notice,
                lastError = if (outcome is KnowledgeImportOutcome.Failure &&
                    outcome.reason != KnowledgeImportFailure.CANCELLED
                ) outcome.message else "",
            )
        }
    }

    private fun hasLibrary(libraryId: String): Boolean = synchronized(lock) {
        current.libraries.any { it.id == libraryId }
    }

    private fun rejectImport(message: String): KnowledgeImportOutcome.Failure {
        synchronized(lock) { _state.value = _state.value.copy(lastError = message, lastNotice = "") }
        return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.INVALID_INPUT, message)
    }

    private fun busyImportFailure(): KnowledgeImportOutcome.Failure =
        KnowledgeImportOutcome.Failure(KnowledgeImportFailure.BUSY, "已有导入任务正在进行，请等待完成或取消。")

    private fun validateLibraryName(name: String, excludeId: String? = null): String {
        val clean = name.trim().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) throw IllegalArgumentException("知识库名称不能为空。")
        if (clean.length > KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS) {
            throw IllegalArgumentException("知识库名称不能超过 ${KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS} 个字符。")
        }
        if (current.libraries.any { it.id != excludeId && it.name.equals(clean, ignoreCase = true) }) {
            throw IllegalArgumentException("已存在同名知识库，请使用其他名称。")
        }
        return clean
    }

    private fun contentHashForSections(sections: List<KnowledgeSection>): String {
        val text = sections.joinToString("\n\n") { section ->
            listOf(section.heading, section.text).filter(String::isNotBlank).joinToString("\n")
        }
        return KnowledgeHashing.sha256(KnowledgeHashing.normalizeForHash(text))
    }

    private fun commit(updated: KnowledgePersistedState, notice: String): Result<Unit> {
        val saved = storage.save(updated)
        if (saved.isFailure) {
            val message = "本地知识库保存失败，变更未生效。"
            _state.value = _state.value.copy(lastError = message, lastNotice = "")
            return Result.failure(IllegalStateException(message))
        }
        current = updated
        _state.value = _state.value.copy(
            libraries = updated.libraries,
            selectedLibraryIds = updated.sessionSelectedLibraryIds,
            semanticSearchEnabled = updated.semanticSearchEnabled,
            lastNotice = notice,
            lastError = "",
        )
        return Result.success(Unit)
    }

    private fun <T> failResult(message: String): Result<T> {
        _state.value = _state.value.copy(lastError = message, lastNotice = "")
        return Result.failure(IllegalArgumentException(message))
    }

    private fun clearSemanticCacheForLibrary(libraryId: String) {
        // Cache keys contain document/chunk ids; clearing the bounded cache is cheap and safe.
        semanticCache.clear()
    }

    private fun clearSemanticCacheForDocument(documentId: String) {
        semanticCache.keys.removeIf { key -> key.startsWith("$documentId#") }
    }

    companion object {
        fun create(context: Context): LocalKnowledgeController = LocalKnowledgeController(
            storage = JsonKnowledgeStorage(File(defaultStorageDirectory(context), "knowledge.json")),
            remoteImporter = KnowledgeRemoteImporter(OkHttpKnowledgeHttpClient()),
            pdfExtractor = AndroidKnowledgePdfExtractor(context),
            semanticEncoder = HashedKnowledgeSemanticEncoder(),
        )

        internal fun defaultStorageDirectory(context: Context): File = File(context.filesDir, "local_knowledge")
    }
}
