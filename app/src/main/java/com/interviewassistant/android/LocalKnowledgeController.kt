package com.interviewassistant.android

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Non-blocking start-assist notice naming the libraries that will actually participate in this
 * session (or explicitly "未选"/"None selected"), plus the model-snippet reminder.
 */
internal fun formatStartAssistKnowledgeNotice(names: List<String>, useEnglish: Boolean): String {
    val cleaned = names.map(String::trim).filter(String::isNotBlank)
    return if (useEnglish) {
        if (cleaned.isEmpty()) {
            "Knowledge bases for this session: none selected (local knowledge retrieval is off). Matching snippets may be sent to the selected model."
        } else {
            "Knowledge bases for this session: ${cleaned.joinToString("、")}. Matching snippets may be sent to the selected model."
        }
    } else {
        if (cleaned.isEmpty()) {
            "本场检索知识库：未选（本场不检索本地知识库）。命中片段可能发送给所选模型。"
        } else {
            "本场检索知识库：${cleaned.joinToString("、")}。命中片段可能发送给所选模型。"
        }
    }
}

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
    val remoteSyncInProgress: Boolean = false,
    val accessRevision: Long = 0L,
    val recoveryBlocked: Boolean = false,
    val recommendedBankDecision: RecommendedBankDecision? = null,
    val recommendedBankAvailable: Boolean = false,
    val defaultLibraryIds: Set<String> = emptySet(),
    val recommendedBankLastCheckedAtEpochMs: Long = 0L,
    val recommendedBankLastSuccessAtEpochMs: Long = 0L,
    val recommendedBankUpdateError: String = "",
    val recommendedBankUpdating: Boolean = false,
    val recommendedBankSnapshotCommit: String = "",
    val recommendedBankSnapshotVersion: String = "",
) {
    val selectedActiveLibraryCount: Int
        get() = libraries.count { it.enabled && selectedLibraryIds.contains(it.id) }
    val totalDocumentCount: Int get() = libraries.sumOf { it.documentCount }
    val totalChunkCount: Int get() = libraries.sumOf { it.chunkCount }
    /** Promotional repository card is never shown again after the user deletes the bank. */
    val recommendedBankPromotionVisible: Boolean
        get() = recommendedBankAvailable && recommendedBankDecision != RecommendedBankDecision.DELETED
    /** Keeps an explicit, neutral re-import action available after deletion. */
    val recommendedBankManualReimportVisible: Boolean
        get() = recommendedBankAvailable && recommendedBankDecision == RecommendedBankDecision.DELETED
    val semanticStatusLabel: String
        get() = when {
            !semanticAvailable -> "不可用：${semanticUnavailableReason.ifBlank { "本地语义编码器不可用" }}"
            semanticSearchEnabled -> "已开启（本地轻量语义 + 全文混合排序）"
            else -> "已关闭（仅本地全文检索）"
        }
}

internal enum class RecommendedBankUpdateStatus { UPDATED, UP_TO_DATE, SKIPPED, BUSY, FAILED }

internal data class RecommendedBankUpdateResult(
    val status: RecommendedBankUpdateStatus,
    val message: String = "",
    val addedCount: Int = 0,
    val updatedCount: Int = 0,
)

internal class LocalKnowledgeController(
    private val storage: LocalKnowledgeStorage,
    private val remoteImporter: KnowledgeRemoteImporter,
    private val pdfExtractor: KnowledgePdfExtractor? = null,
    private val semanticEncoder: KnowledgeSemanticEncoder = HashedKnowledgeSemanticEncoder(),
    private val now: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val recommendedBankProvider: RecommendedKnowledgeSeedProvider? = null,
    private val recommendedBankFetcher: RecommendedKnowledgeRemoteFetcher? = null,
    private val timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() },
    private val remoteSyncTransport: RemoteExportTransport = OkHttpRemoteExportTransport(),
) {
    private data class ImportBatch(
        val libraryId: String,
        val drafts: List<KnowledgeDocumentDraft>,
        val skippedPaths: List<String>,
        val incremental: Boolean,
    )

    private data class InitialSeedResult(
        val state: KnowledgePersistedState,
        val notice: String = "",
        val error: String = "",
    )

    private data class MergedRecommendedLibrary(
        val library: KnowledgeLibrary,
        val addedCount: Int,
        val addedChunks: Int,
    )

    private data class UpdatedRecommendedLibrary(
        val library: KnowledgeLibrary,
        val addedCount: Int,
        val updatedCount: Int,
        val unchangedCount: Int,
    )

    private sealed class RecommendedUpdateFetchOutcome {
        data class UpToDate(val commitSha: String) : RecommendedUpdateFetchOutcome()
        data class Changed(val snapshot: RecommendedKnowledgeSnapshot) : RecommendedUpdateFetchOutcome()
    }

    private val lock = Any()

    /** Shared authorization lock for the history guard and answer-send boundary. */
    internal val authorizationLock: Any get() = lock
    private var current: KnowledgePersistedState
    private val _state: MutableStateFlow<LocalKnowledgeUiState>
    private val semanticCache = ConcurrentHashMap<String, FloatArray>()
    private var activeImportToken = 0L
    private var sessionSelectedLibraryIds: Set<String> = emptySet()
    private var accessRevision = 0L
    private var recoveryBlocked = false
    private var recoveryMessage = ""
    private var recommendedUpdateInProgress = false
    private var activeRecommendedUpdateToken = 0L
    private var remoteSyncInProgress = false
    private val recoveryWarning =
        "本地知识库数据读取失败或版本不受支持，已进入只读保护状态；原文件已保留，空状态不会覆盖原文件。请修复或清除原数据文件后重试。"

    // Deterministic test hooks around the storage save boundary; they run inside the controller lock
    // in production code paths only and default to no-op.
    internal var preSaveHookForTest: (() -> Unit)? = null
    internal var postSaveHookForTest: (() -> Unit)? = null

    internal val state: StateFlow<LocalKnowledgeUiState> get() = _state.asStateFlow()

    init {
        val loaded = storage.load()
        recoveryBlocked = loaded.isFailure
        recoveryMessage = if (loaded.isFailure) recoveryWarning else ""
        val loadedState = loaded.getOrElse { KnowledgePersistedState() }
        // First install and first upgrade of an existing user both seed the bundled recommended
        // bank exactly once. Corrupt/unreadable storage stays in read-only recovery and is never
        // overwritten or seeded over. Seeding uses only bundled assets (zero network access) and
        // never adds the library to the session authorization scope.
        val seeded = if (!recoveryBlocked && recommendedBankProvider != null) {
            initializeRecommendedBank(loadedState)
        } else {
            InitialSeedResult(loadedState)
        }
        current = seeded.state
        val validDefaults = current.defaultSelectedLibraryIds
            .filterTo(LinkedHashSet()) { id -> current.libraries.any { it.id == id } }
        sessionSelectedLibraryIds = defaultSelectionForNewSessionLocked()
        val initialRecord = current.recommendedBanks[RecommendedKnowledgeBank.REPOSITORY_ID]
        _state = MutableStateFlow(
            LocalKnowledgeUiState(
                libraries = current.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = current.semanticSearchEnabled,
                semanticAvailable = semanticEncoder.available,
                semanticUnavailableReason = semanticEncoder.unavailableReason,
                lastNotice = seeded.notice,
                lastError = seeded.error,
                loadWarning = if (loaded.isFailure) recoveryWarning else "",
                recoveryBlocked = recoveryBlocked,
                recommendedBankDecision = initialRecord?.decision,
                recommendedBankAvailable = recommendedBankProvider != null && !recoveryBlocked,
                defaultLibraryIds = validDefaults,
                recommendedBankLastCheckedAtEpochMs = initialRecord?.lastCheckedAtEpochMs ?: 0L,
                recommendedBankLastSuccessAtEpochMs = initialRecord?.lastSuccessAtEpochMs ?: 0L,
                recommendedBankUpdateError = initialRecord?.lastError.orEmpty(),
                recommendedBankSnapshotCommit = initialRecord?.snapshotCommit.orEmpty(),
                recommendedBankSnapshotVersion = initialRecord?.snapshotVersion.orEmpty(),
            ),
        )
    }

    private fun defaultSelectionForNewSessionLocked(): Set<String> {
        val defaults = current.defaultSelectedLibraryIds
        if (defaults.isEmpty()) return emptySet()
        return current.libraries
            .filter { it.enabled && defaults.contains(it.id) }
            .mapTo(LinkedHashSet()) { it.id }
    }

    private fun applyPersistedFields(ui: LocalKnowledgeUiState): LocalKnowledgeUiState {
        val record = current.recommendedBanks[RecommendedKnowledgeBank.REPOSITORY_ID]
        val existingIds = current.libraries.mapTo(HashSet()) { it.id }
        return ui.copy(
            defaultLibraryIds = current.defaultSelectedLibraryIds.filterTo(LinkedHashSet()) { it in existingIds },
            recommendedBankDecision = record?.decision,
            recommendedBankLastCheckedAtEpochMs = record?.lastCheckedAtEpochMs ?: 0L,
            recommendedBankLastSuccessAtEpochMs = record?.lastSuccessAtEpochMs ?: 0L,
            recommendedBankUpdateError = record?.lastError.orEmpty(),
            recommendedBankSnapshotCommit = record?.snapshotCommit.orEmpty(),
            recommendedBankSnapshotVersion = record?.snapshotVersion.orEmpty(),
        )
    }

    private fun initializeRecommendedBank(state: KnowledgePersistedState): InitialSeedResult {
        val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
        if (state.recommendedBanks.containsKey(repositoryId)) {
            // A recorded decision (seeded, already present or deleted) is permanent until an
            // explicit user re-import. Never auto-restore or re-promote on later launches.
            return InitialSeedResult(state)
        }
        val existingLibrary = state.libraries.firstOrNull { it.id == RecommendedKnowledgeBank.LIBRARY_ID }
            ?: state.libraries.firstOrNull { RecommendedKnowledgeBank.containsRecommendedRepository(it) }
        if (existingLibrary != null) {
            val decision = if (existingLibrary.id == RecommendedKnowledgeBank.LIBRARY_ID) {
                RecommendedBankDecision.SEEDED
            } else {
                RecommendedBankDecision.ALREADY_PRESENT
            }
            val record = RecommendedBankRecord(
                repositoryId = repositoryId,
                decision = decision,
                libraryId = existingLibrary.id,
                snapshotCommit = RecommendedKnowledgeBank.SNAPSHOT_COMMIT,
                snapshotVersion = RecommendedKnowledgeBank.SNAPSHOT_VERSION,
                decidedAtEpochMs = now(),
            )
            val updated = state.copy(recommendedBanks = state.recommendedBanks + (repositoryId to record))
            if (storage.save(updated).isFailure) {
                return InitialSeedResult(state, error = "内置推荐题库状态保存失败，下次启动将重试。")
            }
            val notice = if (decision == RecommendedBankDecision.ALREADY_PRESENT) {
                "检测到已有相同来源的题库「${existingLibrary.name}」，未重复内置推荐题库。"
            } else {
                ""
            }
            return InitialSeedResult(updated, notice = notice)
        }
        val snapshot = loadRecommendedSnapshot()
            ?: return InitialSeedResult(state, error = "内置推荐题库快照读取失败，本次未导入。")
        if (state.libraries.size >= KnowledgeTextLimits.MAX_LIBRARIES) {
            return InitialSeedResult(
                state,
                error = "知识库数量已达上限（${KnowledgeTextLimits.MAX_LIBRARIES}），内置推荐题库未自动添加；删除一个知识库后可手动导入。",
            )
        }
        val library = try {
            buildRecommendedLibrary(snapshot, state.libraries)
        } catch (_: Exception) {
            return InitialSeedResult(state, error = "内置推荐题库解析失败，本次未导入。")
        }
        if (state.libraries.sumOf { it.chunkCount } + library.chunkCount > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
            return InitialSeedResult(
                state,
                error = "本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），内置推荐题库未自动添加。",
            )
        }
        val record = RecommendedBankRecord(
            repositoryId = repositoryId,
            decision = RecommendedBankDecision.SEEDED,
            libraryId = library.id,
            snapshotCommit = snapshot.commitSha,
            snapshotVersion = snapshot.snapshotVersion,
            decidedAtEpochMs = now(),
        )
        val updated = state.copy(
            libraries = state.libraries + library,
            recommendedBanks = state.recommendedBanks + (repositoryId to record),
        )
        if (storage.save(updated).isFailure) {
            return InitialSeedResult(state, error = "内置推荐题库保存失败，本次未导入。")
        }
        return InitialSeedResult(
            state = updated,
            notice = "已内置推荐题库「${library.name}」（${library.documentCount} 个分类 · ${snapshot.questionCount} 道题，MIT 许可），默认不加入本场检索；请按需勾选“加入本场检索范围”。",
        )
    }

    private fun loadRecommendedSnapshot(): RecommendedKnowledgeSnapshot? {
        val provider = recommendedBankProvider ?: return null
        val snapshot = try {
            provider.load().getOrNull()
        } catch (_: Exception) {
            null
        } ?: return null
        if (snapshot.documents.isEmpty()) return null
        return snapshot
    }

    private fun buildRecommendedLibrary(
        snapshot: RecommendedKnowledgeSnapshot,
        existingLibraries: List<KnowledgeLibrary>,
    ): KnowledgeLibrary {
        val timestamp = now()
        val usedIds = HashSet<String>()
        val documents = snapshot.documents.mapIndexed { index, draft ->
            val documentId = uniqueRecommendedDocumentId(recommendedDocumentId(draft, index), usedIds)
            val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
            val chunks = KnowledgeChunker.chunk(documentId, draft.sections)
            KnowledgeDocument(
                id = documentId,
                title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                sourceType = draft.sourceType,
                sourceUri = draft.sourceUri.take(1_000),
                sourcePath = draft.sourcePath.take(500),
                importedAtEpochMs = timestamp,
                contentHash = hash,
                chunks = chunks,
                metadata = draft.metadata,
                license = draft.license.take(200),
                originalChars = draft.originalChars.coerceAtLeast(0),
            )
        }
        return KnowledgeLibrary(
            id = RecommendedKnowledgeBank.LIBRARY_ID,
            name = uniqueRecommendedLibraryName(existingLibraries),
            description = RecommendedKnowledgeBank.LIBRARY_DESCRIPTION
                .take(KnowledgeTextLimits.MAX_LIBRARY_DESCRIPTION_CHARS),
            enabled = true,
            createdAtEpochMs = timestamp,
            updatedAtEpochMs = timestamp,
            documents = documents,
        )
    }

    private fun recommendedDocumentId(draft: KnowledgeDocumentDraft, index: Int): String {
        val bankId = draft.metadata["bankId"].orEmpty().trim()
            .ifBlank { draft.sourcePath.substringAfterLast('/').substringBeforeLast('.') }
            .ifBlank { "bank-${index + 1}" }
        return "doc-recommended-${bankId.take(80)}".take(120)
    }

    private fun uniqueRecommendedDocumentId(base: String, usedIds: MutableSet<String>): String {
        if (usedIds.add(base)) return base
        var suffix = 2
        while (true) {
            val candidate = "${base.take(110)}-$suffix"
            if (usedIds.add(candidate)) return candidate
            suffix += 1
        }
    }

    private fun uniqueRecommendedLibraryName(existingLibraries: List<KnowledgeLibrary>): String {
        val base = RecommendedKnowledgeBank.LIBRARY_NAME
            .take(KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS)
        if (existingLibraries.none { it.name.equals(base, ignoreCase = true) }) return base
        var suffix = 2
        while (true) {
            val suffixText = " $suffix"
            val candidate = base.take(KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS - suffixText.length) + suffixText
            if (existingLibraries.none { it.name.equals(candidate, ignoreCase = true) }) return candidate
            suffix += 1
        }
    }

    fun search(query: String, topK: Int = LocalKnowledgeRetriever.DEFAULT_TOP_K): KnowledgeRetrievalOutcome {
        val snapshotLibraries: List<KnowledgeLibrary>
        val selected: Set<String>
        val semanticEnabled: Boolean
        val revision: Long
        synchronized(lock) {
            snapshotLibraries = current.libraries
            selected = sessionSelectedLibraryIds
            semanticEnabled = current.semanticSearchEnabled
            revision = accessRevision
        }
        return LocalKnowledgeRetriever.search(
            query = query,
            libraries = snapshotLibraries,
            selectedLibraryIds = selected,
            semanticEnabled = semanticEnabled,
            encoder = semanticEncoder,
            semanticCache = semanticCache,
            topK = topK,
        ).copy(authorizationRevision = revision)
    }

    fun retrieveForInterview(query: String, topK: Int = 5): KnowledgeRetrievalOutcome = search(query, topK)

    fun buildInterviewContext(query: String, maxChars: Int = 6_000): String =
        retrieveForInterview(query).context(maxChars)

    /**
     * Re-validates a previously produced retrieval outcome immediately before rendering/sending.
     * Any authorization revision change or per-hit library/document invalidation discards old hits.
     */
    fun revalidateForSend(outcome: KnowledgeRetrievalOutcome): KnowledgeRetrievalOutcome = synchronized(lock) {
        val allowedLibraries = activeSelectedLibraryIdsLocked()
        if (outcome.authorizationRevision != accessRevision) {
            val revoked = outcome.authorizationRevoked || outcome.hits.isNotEmpty()
            return@synchronized outcome.copy(
                hits = emptyList(),
                searchedLibraryIds = allowedLibraries,
                authorizationRevoked = revoked,
            )
        }
        val allowedHits = outcome.hits.filter { hit ->
            val source = hit.source
            source.libraryId in allowedLibraries && isDocumentChunkAuthorizedLocked(source, hit.chunk.id)
        }
        val dropped = allowedHits.size != outcome.hits.size
        if (!dropped) {
            outcome.copy(searchedLibraryIds = allowedLibraries)
        } else {
            outcome.copy(
                hits = allowedHits,
                searchedLibraryIds = allowedLibraries,
                authorizationRevoked = outcome.authorizationRevoked ||
                    (allowedHits.isEmpty() && outcome.hits.isNotEmpty()),
            )
        }
    }

    fun isOutcomeCurrent(outcome: KnowledgeRetrievalOutcome): Boolean = synchronized(lock) {
        if (outcome.authorizationRevision != accessRevision) return@synchronized false
        val allowedLibraries = activeSelectedLibraryIdsLocked()
        outcome.hits.all { hit ->
            hit.source.libraryId in allowedLibraries && isDocumentChunkAuthorizedLocked(hit.source, hit.chunk.id)
        }
    }

    fun isLibraryAuthorizedForHistory(libraryId: String): Boolean = synchronized(lock) {
        activeSelectedLibraryIdsLocked().contains(libraryId)
    }

    fun isSourceStillAuthorized(source: KnowledgeSourceRef): Boolean = synchronized(lock) {
        val allowedLibraries = activeSelectedLibraryIdsLocked()
        if (source.libraryId !in allowedLibraries) return@synchronized false
        val library = current.libraries.firstOrNull { it.id == source.libraryId } ?: return@synchronized false
        library.enabled && sessionSelectedLibraryIds.contains(library.id) &&
            library.documents.any { it.id == source.documentId }
    }

    private fun isDocumentChunkAuthorizedLocked(source: KnowledgeSourceRef, chunkId: String): Boolean {
        val library = current.libraries.firstOrNull { it.id == source.libraryId } ?: return false
        if (!library.enabled || !sessionSelectedLibraryIds.contains(library.id)) return false
        val document = library.documents.firstOrNull { it.id == source.documentId } ?: return false
        return document.chunks.any { it.id == chunkId }
    }

    private fun activeSelectedLibraryIdsLocked(): Set<String> =
        current.libraries.filter { it.enabled && sessionSelectedLibraryIds.contains(it.id) }
            .map { it.id }
            .toSet()

    /**
     * Legacy availability check kept for backwards compatibility: without a configured remote base
     * URL this reports the missing export interface and never touches the network or uploads data.
     */
    fun requestRemoteContentSync(): RemoteKnowledgeSyncResult {
        val result = RemoteKnowledgeSyncResult()
        synchronized(lock) {
            _state.value = _state.value.copy(
                lastNotice = result.message,
                lastError = "",
                remoteSyncStatus = result,
            )
        }
        return result
    }

    /**
     * Explicit user-initiated remote content sync from `GET <baseUrl>/api/export` into a dedicated
     * remote-sync library. Never uploads local documents and never touches other libraries or the
     * recommended bank. Any failure leaves previously synced local content untouched.
     */
    suspend fun syncRemoteContent(baseUrl: String?): RemoteKnowledgeSyncResult {
        synchronized(lock) {
            if (recoveryBlocked) {
                return remoteSyncFailure(RemoteExportFailure.STORAGE_FAILURE, null)
            }
            if (remoteSyncInProgress) {
                val busy = remoteSyncFailureResult(RemoteExportFailure.BUSY, null)
                _state.value = _state.value.copy(lastError = busy.message, lastNotice = "")
                return busy
            }
            remoteSyncInProgress = true
            _state.value = _state.value.copy(
                remoteSyncInProgress = true,
                lastNotice = "",
                lastError = "",
            )
        }
        val startedAt = System.nanoTime()
        try {
            val normalized = RemoteQuestionLibrary.normalizeBaseUrl(baseUrl.orEmpty())
                ?: return remoteSyncFailure(RemoteExportFailure.INVALID_URL, null)
            val endpoints = requireNotNull(RemoteQuestionLibrary.endpoints(normalized))
            val fetched = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                remoteSyncTransport.fetch(endpoints.export, RemoteKnowledgeSync.MAX_RESPONSE_BYTES)
            }
            val elapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            val parsed = when (fetched) {
                is RemoteExportHttpResult.Failure -> RemoteExportResult(
                    failure = fetched.failure,
                    httpStatus = fetched.httpStatus,
                    message = RemoteKnowledgeSync.userMessage(fetched.failure, fetched.httpStatus),
                    elapsedMillis = elapsedMillis,
                )
                is RemoteExportHttpResult.Success -> RemoteKnowledgeSync.parseExport(
                    fetched.statusCode,
                    fetched.body,
                ).copy(elapsedMillis = elapsedMillis)
            }
            val payload = parsed.payload
            if (parsed.failure != null || payload == null) {
                val failure = parsed.failure ?: RemoteExportFailure.MALFORMED_RESPONSE
                return remoteSyncFailure(failure, parsed.httpStatus, elapsedMillis)
            }
            return applyRemoteSync(normalized, endpoints.export.toString(), payload, elapsedMillis)
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                remoteSyncInProgress = false
                _state.value = _state.value.copy(remoteSyncInProgress = false)
            }
            throw cancelled
        } catch (error: IOException) {
            val failure = when (RemoteQuestionLibrary.classifyTransportFailure(error)) {
                RemoteQuestionFailure.TIMEOUT -> RemoteExportFailure.TIMEOUT
                else -> RemoteExportFailure.CONNECTIVITY
            }
            return remoteSyncFailure(failure, null)
        } catch (_: Exception) {
            return remoteSyncFailure(RemoteExportFailure.CONNECTIVITY, null)
        }
    }

    private fun remoteSyncFailureResult(
        failure: RemoteExportFailure,
        httpStatus: Int?,
        elapsedMillis: Long = 0L,
    ): RemoteKnowledgeSyncResult = RemoteKnowledgeSyncResult(
        successful = false,
        statusCode = failure.name,
        dependency = "/${RemoteKnowledgeSync.EXPORT_PATH}",
        uploadedDocumentCount = 0,
        lastError = RemoteKnowledgeSync.userMessage(failure, httpStatus),
        httpStatus = httpStatus,
        messageOverride = RemoteKnowledgeSync.userMessage(failure, httpStatus),
    )

    private fun remoteSyncFailure(
        failure: RemoteExportFailure,
        httpStatus: Int?,
        elapsedMillis: Long = 0L,
    ): RemoteKnowledgeSyncResult {
        val result = remoteSyncFailureResult(failure, httpStatus, elapsedMillis)
        return synchronized(lock) {
            remoteSyncInProgress = false
            val previous = _state.value.remoteSyncStatus
            val updatedStatus = RemoteKnowledgeSyncResult(
                successful = false,
                statusCode = result.statusCode,
                dependency = result.dependency,
                uploadedDocumentCount = 0,
                addedCount = previous.addedCount,
                updatedCount = previous.updatedCount,
                unchangedCount = previous.unchangedCount,
                removedCount = previous.removedCount,
                documentCount = previous.documentCount,
                lastSyncedAtEpochMs = previous.lastSyncedAtEpochMs,
                lastError = result.lastError,
                httpStatus = httpStatus,
                libraryId = previous.libraryId,
                messageOverride = result.message,
            )
            _state.value = _state.value.copy(
                remoteSyncInProgress = false,
                remoteSyncStatus = updatedStatus,
                lastError = result.message,
                lastNotice = "",
            )
            updatedStatus
        }
    }

    private fun applyRemoteSync(
        baseUrl: String,
        exportEndpoint: String,
        payload: RemoteExportPayload,
        elapsedMillis: Long,
    ): RemoteKnowledgeSyncResult = synchronized(lock) {
        if (recoveryBlocked) return remoteSyncFailure(RemoteExportFailure.STORAGE_FAILURE, null)
        val timestamp = now()
        val existingLibrary = current.libraries.firstOrNull { it.id == REMOTE_SYNC_LIBRARY_ID }
        val existingDocuments = existingLibrary?.documents.orEmpty()
        val existingByKey = existingDocuments.associateBy { remoteDocumentKey(it) }
        val usedIds = existingDocuments.mapTo(HashSet()) { it.id }
        val incomingKeys = HashSet<String>()
        val newDocuments = ArrayList<KnowledgeDocument>(payload.documents.size)
        var addedCount = 0
        var updatedCount = 0
        var unchangedCount = 0
        for (remote in payload.documents) {
            incomingKeys.add(remote.key)
            val sourceType: KnowledgeSourceType
            val sections: List<KnowledgeSection>
            try {
                val lowerPath = remote.path.lowercase(Locale.ROOT)
                val parsed = if (lowerPath.endsWith(".md") || lowerPath.endsWith(".markdown")) {
                    sourceType = KnowledgeSourceType.MARKDOWN
                    KnowledgeDocumentParser.parseMarkdown(remote.title, remote.content, "remote-markdown")
                } else {
                    sourceType = KnowledgeSourceType.TEXT
                    KnowledgeDocumentParser.parsePlainText(remote.title, remote.content, "remote-text")
                }
                val attribution = buildString {
                    append("远程同步 · ").append(baseUrl)
                    if (remote.path.isNotBlank()) append(" · ").append(remote.path.take(200))
                }.take(400)
                sections = parsed.sections.map { section ->
                    section.copy(attribution = attribution)
                }
            } catch (_: Exception) {
                return remoteSyncFailure(RemoteExportFailure.MALFORMED_RESPONSE, null)
            }
            val hash = contentHashForSections(sections)
            val title = remote.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
                .ifBlank { "远程文档" }
            val sourcePath = remote.path.take(500)
            val existing = existingByKey[remote.key]
            if (existing != null && existing.contentHash == hash &&
                existing.title == title && existing.sourcePath == sourcePath
            ) {
                unchangedCount += 1
                newDocuments.add(existing)
                continue
            }
            val documentId = existing?.id ?: stableRemoteDocumentId(remote.key, usedIds)
            val chunks = KnowledgeChunker.chunk(documentId, sections)
            if (chunks.isEmpty()) {
                return remoteSyncFailure(RemoteExportFailure.MALFORMED_RESPONSE, null)
            }
            val metadata = buildMap {
                put("remoteSyncBaseUrl", baseUrl.take(500))
                put("remoteDocumentKey", remote.key.take(300))
                if (remote.id.isNotBlank()) put("remoteDocumentId", remote.id.take(200))
                if (remote.path.isNotBlank()) put("remotePath", remote.path.take(500))
                if (remote.updatedAt.isNotBlank()) put("remoteUpdatedAt", remote.updatedAt.take(120))
                if (remote.sha256.isNotBlank()) put("remoteSha256", remote.sha256.take(128))
                put("format", "remote-export")
            }
            val document = KnowledgeDocument(
                id = documentId,
                title = title,
                sourceType = sourceType,
                sourceUri = exportEndpoint.take(1_000),
                sourcePath = sourcePath,
                importedAtEpochMs = existing?.importedAtEpochMs ?: timestamp,
                contentHash = hash,
                chunks = chunks,
                metadata = metadata,
                license = "",
                originalChars = sections.sumOf { it.text.length },
            )
            if (existing != null) updatedCount += 1 else addedCount += 1
            newDocuments.add(document)
        }
        val removedCount = existingDocuments.count { remoteDocumentKey(it) !in incomingKeys }
        if (newDocuments.size > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
            return remoteSyncFailure(RemoteExportFailure.TOO_LARGE, null)
        }
        val newChunkCount = newDocuments.sumOf { it.chunkCount }
        val otherChunks = current.libraries.sumOf { it.chunkCount } - (existingLibrary?.chunkCount ?: 0)
        if (otherChunks + newChunkCount > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
            return remoteSyncFailure(RemoteExportFailure.TOO_LARGE, null)
        }
        val description = "远程正文同步 · $baseUrl"
            .take(KnowledgeTextLimits.MAX_LIBRARY_DESCRIPTION_CHARS)
        val library = existingLibrary?.copy(
            description = description,
            documents = newDocuments,
            updatedAtEpochMs = timestamp,
        ) ?: KnowledgeLibrary(
            id = REMOTE_SYNC_LIBRARY_ID,
            name = uniqueRemoteSyncLibraryName(current.libraries),
            description = description,
            enabled = true,
            createdAtEpochMs = timestamp,
            updatedAtEpochMs = timestamp,
            documents = newDocuments,
        )
        val changed = addedCount > 0 || updatedCount > 0 || removedCount > 0
        val libraryChanged = existingLibrary == null || changed ||
            existingLibrary.description != description
        val updated = if (libraryChanged) {
            val libraries = if (existingLibrary == null) {
                current.libraries + library
            } else {
                current.libraries.map { if (it.id == library.id) library else it }
            }
            current.copy(libraries = libraries)
        } else {
            current
        }
        if (libraryChanged) {
            preSaveHookForTest?.invoke()
            if (storage.save(updated).isFailure) {
                return remoteSyncFailure(RemoteExportFailure.STORAGE_FAILURE, null)
            }
            postSaveHookForTest?.invoke()
            current = updated
            accessRevision += 1
            semanticCache.clear()
        }
        val message = buildString {
            append("已同步远程正文：新增 ").append(addedCount)
            append("，更新 ").append(updatedCount)
            append("，未变化 ").append(unchangedCount)
            append("，移除 ").append(removedCount)
            append("（共 ").append(newDocuments.size).append(" 份文档）。")
        }
        val result = RemoteKnowledgeSyncResult(
            successful = true,
            statusCode = "SYNCED",
            dependency = "/${RemoteKnowledgeSync.EXPORT_PATH}",
            uploadedDocumentCount = 0,
            addedCount = addedCount,
            updatedCount = updatedCount,
            unchangedCount = unchangedCount,
            removedCount = removedCount,
            documentCount = newDocuments.size,
            lastSyncedAtEpochMs = timestamp,
            lastError = "",
            libraryId = REMOTE_SYNC_LIBRARY_ID,
            messageOverride = message,
        )
        remoteSyncInProgress = false
        _state.value = applyPersistedFields(
            _state.value.copy(
                libraries = current.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = current.semanticSearchEnabled,
                accessRevision = accessRevision,
                remoteSyncStatus = result,
                remoteSyncInProgress = false,
                lastNotice = message,
                lastError = "",
            ),
        )
        result
    }

    private fun remoteDocumentKey(document: KnowledgeDocument): String =
        document.metadata["remoteDocumentKey"].orEmpty().trim()
            .ifBlank { document.sourcePath.trim() }
            .ifBlank { document.id }

    private fun stableRemoteDocumentId(key: String, usedIds: MutableSet<String>): String {
        val base = "doc-remote-${KnowledgeHashing.sha256(key).take(24)}"
        if (usedIds.add(base)) return base
        var suffix = 2
        while (true) {
            val candidate = "${base.take(110)}-$suffix"
            if (usedIds.add(candidate)) return candidate
            suffix += 1
        }
    }

    private fun uniqueRemoteSyncLibraryName(existingLibraries: List<KnowledgeLibrary>): String {
        val base = REMOTE_SYNC_LIBRARY_NAME.take(KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS)
        if (existingLibraries.none { it.name.equals(base, ignoreCase = true) }) return base
        var suffix = 2
        while (true) {
            val suffixText = " $suffix"
            val candidate = base.take(KnowledgeTextLimits.MAX_LIBRARY_NAME_CHARS - suffixText.length) + suffixText
            if (existingLibraries.none { it.name.equals(candidate, ignoreCase = true) }) return candidate
            suffix += 1
        }
    }

    fun createLibrary(name: String, description: String = ""): Result<KnowledgeLibrary> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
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
            // Creating a library must NOT select/authorize it for the current session.
            val updated = current.copy(libraries = current.libraries + library)
            commit(updated, "已创建知识库「$cleanName」。请按需勾选“加入本场检索范围”。").map { library }
        } catch (error: IllegalArgumentException) {
            failResult(error.message ?: "知识库名称无效。")
        }
    }

    fun updateLibrary(libraryId: String, name: String, description: String? = null): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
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
        if (recoveryBlocked) return failResult(recoveryMessage)
        val existing = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        val updatedLibraries = current.libraries.filterNot { it.id == libraryId }
        val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
        val existingRecord = current.recommendedBanks[repositoryId]
        val deletingRecommended = existing.id == RecommendedKnowledgeBank.LIBRARY_ID ||
            existingRecord?.libraryId == existing.id
        val updatedRecords = if (deletingRecommended) {
            current.recommendedBanks + (
                repositoryId to RecommendedBankRecord(
                    repositoryId = repositoryId,
                    decision = RecommendedBankDecision.DELETED,
                    libraryId = "",
                    snapshotCommit = existingRecord?.snapshotCommit ?: RecommendedKnowledgeBank.SNAPSHOT_COMMIT,
                    snapshotVersion = existingRecord?.snapshotVersion ?: RecommendedKnowledgeBank.SNAPSHOT_VERSION,
                    decidedAtEpochMs = now(),
                )
                )
        } else {
            current.recommendedBanks
        }
        val updatedDefaults = current.defaultSelectedLibraryIds - libraryId
        val updated = current.copy(
            libraries = updatedLibraries,
            recommendedBanks = updatedRecords,
            defaultSelectedLibraryIds = updatedDefaults,
        )
        val nextSelection = sessionSelectedLibraryIds - libraryId
        if (deletingRecommended) {
            // Invalidate any in-flight update/download so it can never resurrect the deleted bank.
            activeRecommendedUpdateToken += 1
            recommendedUpdateInProgress = false
            _state.value = _state.value.copy(recommendedBankUpdating = false)
        }
        val result = commit(
            updated,
            if (deletingRecommended) {
                "已删除推荐题库「${existing.name}」，已停止每日检查；不会自动恢复，可按需手动重新导入。"
            } else {
                "已删除知识库「${existing.name}」。"
            },
            nextSelection,
        )
        if (result.isSuccess) clearSemanticCacheForLibrary(libraryId)
        result
    }

    fun setLibraryEnabled(libraryId: String, enabled: Boolean): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        val existing = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        val updatedLibrary = existing.copy(enabled = enabled, updatedAtEpochMs = now())
        val updated = current.copy(
            libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
        )
        // Disabling immediately revokes the current-session retrieval because search and validation
        // require both selection and enabled=true. Keep the session selection so re-enabling in the
        // same session restores it; new sessions only apply durable defaults for enabled libraries.
        commit(
            updated,
            if (enabled) "已启用知识库「${existing.name}」。" else "已停用知识库「${existing.name}」，本场检索即时停止，新场不会自动选择停用库。",
        )
    }

    fun setLibraryDefaultSelected(libraryId: String, selected: Boolean): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        val library = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        val defaults = current.defaultSelectedLibraryIds.toMutableSet()
        if (selected) defaults.add(libraryId) else defaults.remove(libraryId)
        if (defaults == current.defaultSelectedLibraryIds) return Result.success(Unit)
        val updated = current.copy(defaultSelectedLibraryIds = defaults)
        if (storage.save(updated).isFailure) {
            return failResult("本地知识库保存失败，默认检索设置未生效。")
        }
        current = updated
        val notice = if (selected) {
            if (library.enabled) {
                "已将「${library.name}」设为默认参加每场检索（新场自动套用，本场现有选择不变）。"
            } else {
                "已将「${library.name}」设为默认参加每场检索，但该库当前已停用，启用后新场才会自动套用。"
            }
        } else {
            "已取消「${library.name}」的默认检索（本场现有选择不变）。"
        }
        _state.value = applyPersistedFields(
            _state.value.copy(
                libraries = current.libraries,
                lastNotice = notice,
                lastError = "",
            ),
        )
        Result.success(Unit)
    }

    /** Active (enabled + selected) library names in stable library order for start-assist notices. */
    fun activeSelectedLibraryNames(): List<String> = synchronized(lock) {
        val active = activeSelectedLibraryIdsLocked()
        current.libraries.filter { it.id in active }.map { it.name }
    }

    fun setLibrarySelectedForSession(libraryId: String, selected: Boolean): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        if (current.libraries.none { it.id == libraryId }) return failResult("目标知识库不存在。")
        val selection = sessionSelectedLibraryIds.toMutableSet()
        if (selected) selection.add(libraryId) else selection.remove(libraryId)
        sessionSelectedLibraryIds = selection
        accessRevision += 1
        _state.value = _state.value.copy(
            selectedLibraryIds = sessionSelectedLibraryIds,
            accessRevision = accessRevision,
            lastNotice = if (selected) "已加入本场知识库检索范围（仅本场有效，不持久化）。" else "已从本场知识库检索范围移除，旧命中不再可用。",
            lastError = "",
            lastImportOutcome = _state.value.lastImportOutcome,
        )
        Result.success(Unit)
    }

    /**
     * Starts a fresh interview session: session-scoped authorization is cleared and the access
     * revision is bumped so any in-flight retrieval from the previous session is invalidated.
     */
    fun resetForNewSession(): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        val applied = defaultSelectionForNewSessionLocked()
        sessionSelectedLibraryIds = applied
        accessRevision += 1
        val notice = when {
            applied.isNotEmpty() -> "已开始新会话：已自动套用 ${applied.size} 个默认检索知识库。"
            current.defaultSelectedLibraryIds.isNotEmpty() ->
                "已开始新会话：默认检索知识库当前均已停用或不可用，本场未自动选择任何知识库。"
            else -> "已开始新会话：本场知识库授权已重置，请按需重新选择知识库。"
        }
        _state.value = _state.value.copy(
            selectedLibraryIds = applied,
            accessRevision = accessRevision,
            lastNotice = notice,
            lastError = "",
        )
        Result.success(Unit)
    }

    fun setSemanticSearchEnabled(enabled: Boolean): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        val updated = current.copy(semanticSearchEnabled = enabled)
        val notice = when {
            !enabled -> "已关闭本地语义检索，使用全文检索。"
            !semanticEncoder.available -> "本地语义检索不可用，当前会降级为全文检索。"
            else -> "已开启本地语义检索（本地轻量语义向量与全文混合排序，不上传文档）。"
        }
        commit(updated, notice)
    }

    fun removeDocument(libraryId: String, documentId: String): Result<Unit> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        val library = current.libraries.firstOrNull { it.id == libraryId }
            ?: return failResult("目标知识库不存在。")
        if (library.documents.none { it.id == documentId }) return failResult("目标文档不存在。")
        val targetDocument = library.documents.first { it.id == documentId }
        val recommendedLibraryId = current.recommendedBanks[RecommendedKnowledgeBank.REPOSITORY_ID]?.libraryId
        val isRecommendedLibrary = library.id == RecommendedKnowledgeBank.LIBRARY_ID ||
            recommendedLibraryId == library.id ||
            RecommendedKnowledgeBank.isRecommendedLibrary(library)
        val deletedKeys = if (
            isRecommendedLibrary &&
            (targetDocument.metadata["recommendedRepositoryId"] == RecommendedKnowledgeBank.REPOSITORY_ID ||
                RecommendedKnowledgeBank.isRecommendedRepositoryDocument(targetDocument))
        ) {
            current.deletedRecommendedSourceKeys + documentSourceIdentityKey(targetDocument)
        } else {
            current.deletedRecommendedSourceKeys
        }
        val updatedLibrary = library.copy(
            documents = library.documents.filterNot { it.id == documentId },
            updatedAtEpochMs = now(),
        )
        val updated = current.copy(
            libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
            deletedRecommendedSourceKeys = deletedKeys,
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

    /**
     * The system picker returned a URI but no target library exists (for example, the target was
     * deleted while the picker was open). Never swallow the selection silently: surface a clear
     * error so the user knows to create/select a library and pick again.
     */
    fun noteImportTargetUnavailable() {
        synchronized(lock) {
            val message = "未找到可用的目标知识库，所选文件未导入。请先新建或选择知识库后重新选择文件。"
            _state.value = _state.value.copy(
                importing = false,
                importStage = "",
                lastNotice = "",
                lastError = message,
                lastImportOutcome = KnowledgeImportOutcome.Failure(KnowledgeImportFailure.INVALID_INPUT, message),
            )
        }
    }

    suspend fun importLocalFile(libraryId: String, fileName: String, bytes: ByteArray): KnowledgeImportOutcome {
        if (recoveryBlocked) return rejectImport(recoveryMessage, KnowledgeImportFailure.STORAGE_FAILURE)
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在解析本地文件…") ?: return busyImportFailure()
        return runImport(token) {
            val draft = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val parsed = buildLocalDraft(fileName, bytes)
                currentCoroutineContext().ensureActive()
                parsed
            }
            ImportBatch(libraryId, listOf(draft), emptyList(), incremental = false)
        }
    }

    suspend fun importLocalUri(context: Context, libraryId: String, uri: Uri): KnowledgeImportOutcome {
        if (recoveryBlocked) return rejectImport(recoveryMessage, KnowledgeImportFailure.STORAGE_FAILURE)
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在读取本地文件…") ?: return busyImportFailure()
        return runImport(token) {
            val draft = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val (fileName, bytes) = AndroidLocalFileReader.read(context, uri)
                currentCoroutineContext().ensureActive()
                val parsed = buildLocalDraft(fileName, bytes)
                currentCoroutineContext().ensureActive()
                parsed
            }
            ImportBatch(libraryId, listOf(draft), emptyList(), incremental = false)
        }
    }

    suspend fun importGitHub(libraryId: String, url: String): KnowledgeImportOutcome {
        if (recoveryBlocked) return rejectImport(recoveryMessage, KnowledgeImportFailure.STORAGE_FAILURE)
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在获取公开 GitHub 仓库内容…") ?: return busyImportFailure()
        return runImport(token) {
            val batch = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val imported = remoteImporter.importGitHub(url)
                currentCoroutineContext().ensureActive()
                imported
            }
            ImportBatch(libraryId, batch.documents, batch.skippedPaths, incremental = true)
        }
    }

    suspend fun importWebPage(libraryId: String, url: String): KnowledgeImportOutcome {
        if (recoveryBlocked) return rejectImport(recoveryMessage, KnowledgeImportFailure.STORAGE_FAILURE)
        if (!hasLibrary(libraryId)) return rejectImport("目标知识库不存在。")
        val token = beginImport("正在获取公开网页正文…") ?: return busyImportFailure()
        return runImport(token) {
            val draft = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val imported = remoteImporter.importWebPage(url)
                currentCoroutineContext().ensureActive()
                imported
            }
            ImportBatch(libraryId, listOf(draft), emptyList(), incremental = false)
        }
    }

    /**
     * Daily background check for the built-in recommended bank. Only the first app foreground of
     * each local calendar day performs network I/O; unchanged commits skip downloading content.
     */
    suspend fun checkRecommendedBankIfDue(): RecommendedBankUpdateResult = updateRecommendedBank(force = false)

    /** Explicit user refresh. Always checks the public repository regardless of the daily marker. */
    suspend fun refreshRecommendedBank(): RecommendedBankUpdateResult = updateRecommendedBank(force = true)

    private suspend fun updateRecommendedBank(force: Boolean): RecommendedBankUpdateResult {
        val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
        var fetcher: RecommendedKnowledgeRemoteFetcher? = null
        var token = 0L
        var previousCommit = ""
        var startedAt = 0L
        synchronized(lock) {
            if (recoveryBlocked) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, recoveryMessage)
            }
            val record = current.recommendedBanks[repositoryId]
            if (record == null || record.decision != RecommendedBankDecision.SEEDED) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "当前未启用推荐题库自动更新。")
            }
            if (current.libraries.none { it.id == record.libraryId }) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库不存在，已跳过检查。")
            }
            startedAt = now()
            if (!force && record.lastCheckedAtEpochMs > 0L &&
                sameLocalDay(record.lastCheckedAtEpochMs, startedAt)
            ) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "今日已检查过推荐题库。")
            }
            if (recommendedUpdateInProgress) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.BUSY, "推荐题库正在检查或更新，请稍候。")
            }
            val configuredFetcher = recommendedBankFetcher
            if (configuredFetcher == null) {
                return if (force) {
                    RecommendedBankUpdateResult(RecommendedBankUpdateStatus.FAILED, "当前版本未配置推荐题库在线更新。")
                } else {
                    RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "当前版本未配置推荐题库在线更新。")
                }
            }
            fetcher = configuredFetcher
            previousCommit = record.snapshotCommit
            token = ++activeRecommendedUpdateToken
            recommendedUpdateInProgress = true
            _state.value = _state.value.copy(
                recommendedBankUpdating = true,
                lastNotice = if (force) "正在检查推荐题库更新…" else _state.value.lastNotice,
                lastError = "",
            )
        }
        val activeFetcher = fetcher ?: return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED)
        return try {
            val outcome = withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val latestCommit = activeFetcher.fetchLatestCommitSha()
                if (latestCommit == previousCommit) {
                    RecommendedUpdateFetchOutcome.UpToDate(latestCommit)
                } else {
                    currentCoroutineContext().ensureActive()
                    val snapshot = activeFetcher.fetchSnapshot(latestCommit)
                    RecommendedUpdateFetchOutcome.Changed(snapshot)
                }
            }
            when (outcome) {
                is RecommendedUpdateFetchOutcome.UpToDate -> applyRecommendedUpToDate(token, outcome.commitSha)
                is RecommendedUpdateFetchOutcome.Changed -> applyRecommendedSnapshotUpdate(token, outcome.snapshot)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = when (error) {
                is KnowledgeImportException -> error.message ?: "推荐题库更新失败，请检查网络后重试。"
                else -> "推荐题库更新失败：${error.message?.takeIf(String::isNotBlank) ?: "请检查网络后重试。"}"
            }
            recordRecommendedUpdateFailure(token, message)
        } finally {
            synchronized(lock) {
                if (token == activeRecommendedUpdateToken) {
                    recommendedUpdateInProgress = false
                    _state.value = _state.value.copy(recommendedBankUpdating = false)
                }
            }
        }
    }

    private fun sameLocalDay(firstMs: Long, secondMs: Long): Boolean {
        if (firstMs <= 0L || secondMs <= 0L) return false
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        format.timeZone = timeZoneProvider()
        return format.format(Date(firstMs)) == format.format(Date(secondMs))
    }

    private fun applyRecommendedUpToDate(token: Long, commitSha: String): RecommendedBankUpdateResult =
        synchronized(lock) {
            val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
            if (token != activeRecommendedUpdateToken) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库更新任务已取消。")
            }
            val record = current.recommendedBanks[repositoryId]
                ?: return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "当前未启用推荐题库自动更新。")
            if (record.decision != RecommendedBankDecision.SEEDED ||
                current.libraries.none { it.id == record.libraryId }
            ) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库已删除，已跳过检查。")
            }
            val checkedAt = now()
            val updatedRecord = record.copy(
                lastCheckedAtEpochMs = checkedAt,
                lastSuccessAtEpochMs = checkedAt,
                lastError = "",
            )
            val updated = current.copy(recommendedBanks = current.recommendedBanks + (repositoryId to updatedRecord))
            if (storage.save(updated).isFailure) {
                val message = "本地知识库保存失败，推荐题库检查结果未写入。"
                _state.value = _state.value.copy(lastError = message, lastNotice = "")
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.FAILED, message)
            }
            current = updated
            val notice = "推荐题库已是最新（${commitSha.take(12)}）。"
            _state.value = applyPersistedFields(
                _state.value.copy(lastNotice = notice, lastError = ""),
            )
            RecommendedBankUpdateResult(RecommendedBankUpdateStatus.UP_TO_DATE, notice)
        }

    private fun applyRecommendedSnapshotUpdate(
        token: Long,
        snapshot: RecommendedKnowledgeSnapshot,
    ): RecommendedBankUpdateResult = synchronized(lock) {
        val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
        if (token != activeRecommendedUpdateToken) {
            return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库更新任务已取消。")
        }
        val record = current.recommendedBanks[repositoryId]
            ?: return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "当前未启用推荐题库自动更新。")
        if (record.decision != RecommendedBankDecision.SEEDED) {
            return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库已删除，已跳过更新。")
        }
        val library = current.libraries.firstOrNull { it.id == record.libraryId }
            ?: return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库不存在，已跳过更新。")
        if (!snapshot.commitSha.matches(Regex("[0-9a-f]{40}"))) {
            return recordRecommendedUpdateFailure(token, "推荐题库来源提交无效，已保留原题库。")
        }
        val merged = try {
            mergeRecommendedUpdate(library, snapshot, current.deletedRecommendedSourceKeys)
        } catch (_: Exception) {
            return recordRecommendedUpdateFailure(token, "推荐题库更新内容解析失败，已保留原题库。")
        }
        if (merged.library.documents.size > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
            return recordRecommendedUpdateFailure(
                token,
                "知识库文档数量已达上限（${KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY}），推荐题库更新未生效，已保留原题库。",
            )
        }
        val newTotalChunks = current.libraries.sumOf { it.chunkCount } - library.chunkCount + merged.library.chunkCount
        if (newTotalChunks > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
            return recordRecommendedUpdateFailure(
                token,
                "本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），推荐题库更新未生效，已保留原题库。",
            )
        }
        val timestamp = now()
        val updatedRecord = record.copy(
            lastCheckedAtEpochMs = timestamp,
            lastSuccessAtEpochMs = timestamp,
            lastError = "",
            snapshotCommit = snapshot.commitSha,
            snapshotVersion = snapshot.snapshotVersion,
        )
        val updated = current.copy(
            libraries = current.libraries.map { if (it.id == library.id) merged.library else it },
            recommendedBanks = current.recommendedBanks + (repositoryId to updatedRecord),
        )
        preSaveHookForTest?.invoke()
        if (storage.save(updated).isFailure) {
            val message = "本地知识库保存失败，推荐题库更新未生效，已保留原内容。"
            _state.value = _state.value.copy(lastError = message, lastNotice = "")
            return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.FAILED, message)
        }
        postSaveHookForTest?.invoke()
        current = updated
        val changed = merged.addedCount > 0 || merged.updatedCount > 0
        if (changed) {
            accessRevision += 1
            semanticCache.clear()
        }
        val notice = if (changed) {
            val parts = buildList {
                if (merged.addedCount > 0) add("新增 ${merged.addedCount} 个分类")
                if (merged.updatedCount > 0) add("更新 ${merged.updatedCount} 个分类")
            }.joinToString("、")
            "推荐题库已更新：$parts（来源提交 ${snapshot.commitSha.take(12)}）。"
        } else {
            "推荐题库来源提交已更新为 ${snapshot.commitSha.take(12)}，题目内容无变化。"
        }
        _state.value = applyPersistedFields(
            _state.value.copy(
                libraries = updated.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = updated.semanticSearchEnabled,
                accessRevision = accessRevision,
                lastNotice = notice,
                lastError = "",
            ),
        )
        RecommendedBankUpdateResult(
            status = RecommendedBankUpdateStatus.UPDATED,
            message = notice,
            addedCount = merged.addedCount,
            updatedCount = merged.updatedCount,
        )
    }

    private fun recordRecommendedUpdateFailure(token: Long, message: String): RecommendedBankUpdateResult =
        synchronized(lock) {
            val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
            if (token != activeRecommendedUpdateToken) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库更新任务已取消。")
            }
            val record = current.recommendedBanks[repositoryId]
            if (record == null || record.decision != RecommendedBankDecision.SEEDED) {
                return RecommendedBankUpdateResult(RecommendedBankUpdateStatus.SKIPPED, "推荐题库已删除，已跳过更新。")
            }
            val checkedAt = now()
            val failedRecord = record.copy(
                lastCheckedAtEpochMs = checkedAt,
                lastError = message.take(300),
            )
            val updated = current.copy(recommendedBanks = current.recommendedBanks + (repositoryId to failedRecord))
            if (storage.save(updated).isSuccess) {
                current = updated
            }
            _state.value = applyPersistedFields(
                _state.value.copy(lastError = message, lastNotice = ""),
            ).copy(
                recommendedBankUpdateError = message.take(300),
            )
            RecommendedBankUpdateResult(RecommendedBankUpdateStatus.FAILED, message)
        }

    /**
     * Explicit user-initiated re-import of the bundled recommended question bank. Automatic
     * migration never restores a deleted recommended library; only this explicit action may
     * recreate or complete it. Existing user edits, custom documents and same-source libraries
     * are preserved, and duplicate content/source documents are skipped.
     */
    fun reimportRecommendedBank(): Result<KnowledgeLibrary> = synchronized(lock) {
        if (recoveryBlocked) return failResult(recoveryMessage)
        if (recommendedBankProvider == null) return failResult("当前版本未内置推荐题库。")
        val snapshot = loadRecommendedSnapshot() ?: return failResult("内置推荐题库快照读取失败，未导入。")
        val repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID
        val existingRecommended = current.libraries.firstOrNull { it.id == RecommendedKnowledgeBank.LIBRARY_ID }
        if (existingRecommended != null) {
            val merged = try {
                // Explicit re-import is the only action that clears deletion tokens and restores
                // previously removed categories.
                mergeRecommendedDocuments(existingRecommended, snapshot, emptySet())
            } catch (_: Exception) {
                return failResult("内置推荐题库解析失败，未导入。")
            }
            val existingRecord = current.recommendedBanks[repositoryId]
            val needsSave = merged.addedCount > 0 ||
                existingRecord == null ||
                existingRecord.decision != RecommendedBankDecision.SEEDED ||
                existingRecord.libraryId != existingRecommended.id ||
                existingRecord.snapshotCommit != snapshot.commitSha ||
                existingRecord.snapshotVersion != snapshot.snapshotVersion ||
                current.deletedRecommendedSourceKeys.isNotEmpty()
            if (!needsSave) {
                _state.value = applyPersistedFields(
                    _state.value.copy(
                        lastNotice = "推荐题库已在知识库中，未重复导入。",
                        lastError = "",
                        lastImportOutcome = null,
                    ),
                )
                return Result.success(existingRecommended)
            }
            if (merged.library.documents.size > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
                return failResult("知识库文档数量已达上限（${KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY}），未导入。")
            }
            val currentChunks = current.libraries.sumOf { it.chunkCount }
            if (currentChunks + merged.addedChunks > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
                return failResult("本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），未导入。")
            }
            val record = RecommendedBankRecord(
                repositoryId = repositoryId,
                decision = RecommendedBankDecision.SEEDED,
                libraryId = existingRecommended.id,
                snapshotCommit = snapshot.commitSha,
                snapshotVersion = snapshot.snapshotVersion,
                decidedAtEpochMs = now(),
            )
            val updated = current.copy(
                libraries = current.libraries.map {
                    if (it.id == existingRecommended.id) merged.library else it
                },
                recommendedBanks = current.recommendedBanks + (repositoryId to record),
                deletedRecommendedSourceKeys = emptySet(),
            )
            if (storage.save(updated).isFailure) {
                return failResult("本地知识库保存失败，推荐题库未写入。")
            }
            current = updated
            accessRevision += 1
            _state.value = applyPersistedFields(
                _state.value.copy(
                    libraries = updated.libraries,
                    selectedLibraryIds = sessionSelectedLibraryIds,
                    semanticSearchEnabled = updated.semanticSearchEnabled,
                    accessRevision = accessRevision,
                    lastNotice = if (merged.addedCount > 0) {
                        "已重新导入推荐题库，补充 ${merged.addedCount} 个分类；已有内容与编辑保持不变。"
                    } else {
                        "推荐题库已在知识库中，未重复导入。"
                    },
                    lastError = "",
                    lastImportOutcome = null,
                ),
            )
            return Result.success(merged.library)
        }
        val sameSource = current.libraries.firstOrNull { RecommendedKnowledgeBank.containsRecommendedRepository(it) }
        if (sameSource != null) {
            val existingRecord = current.recommendedBanks[repositoryId]
            val record = RecommendedBankRecord(
                repositoryId = repositoryId,
                decision = RecommendedBankDecision.ALREADY_PRESENT,
                libraryId = sameSource.id,
                snapshotCommit = snapshot.commitSha,
                snapshotVersion = snapshot.snapshotVersion,
                decidedAtEpochMs = now(),
            )
            val needsSave = existingRecord == null ||
                existingRecord.decision != RecommendedBankDecision.ALREADY_PRESENT ||
                existingRecord.libraryId != sameSource.id ||
                existingRecord.snapshotCommit != snapshot.commitSha ||
                existingRecord.snapshotVersion != snapshot.snapshotVersion
            if (needsSave) {
                val updated = current.copy(recommendedBanks = current.recommendedBanks + (repositoryId to record))
                if (storage.save(updated).isFailure) {
                    return failResult("本地知识库保存失败，未重复导入。")
                }
                current = updated
            }
            _state.value = applyPersistedFields(
                _state.value.copy(
                    lastNotice = "已存在相同来源的题库「${sameSource.name}」，未重复导入。",
                    lastError = "",
                    lastImportOutcome = null,
                ),
            )
            return Result.success(sameSource)
        }
        val library = try {
            buildRecommendedLibrary(snapshot, current.libraries)
        } catch (_: Exception) {
            return failResult("内置推荐题库解析失败，未导入。")
        }
        if (current.libraries.size >= KnowledgeTextLimits.MAX_LIBRARIES) {
            return failResult("知识库数量已达上限（${KnowledgeTextLimits.MAX_LIBRARIES}），未导入。")
        }
        if (library.documents.size > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
            return failResult("知识库文档数量已达上限（${KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY}），未导入。")
        }
        if (current.libraries.sumOf { it.chunkCount } + library.chunkCount > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
            return failResult("本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），未导入。")
        }
        val record = RecommendedBankRecord(
            repositoryId = repositoryId,
            decision = RecommendedBankDecision.SEEDED,
            libraryId = library.id,
            snapshotCommit = snapshot.commitSha,
            snapshotVersion = snapshot.snapshotVersion,
            decidedAtEpochMs = now(),
        )
        val updated = current.copy(
            libraries = current.libraries + library,
            recommendedBanks = current.recommendedBanks + (repositoryId to record),
            deletedRecommendedSourceKeys = emptySet(),
        )
        if (storage.save(updated).isFailure) {
            return failResult("本地知识库保存失败，推荐题库未写入。")
        }
        current = updated
        accessRevision += 1
        _state.value = applyPersistedFields(
            _state.value.copy(
                libraries = updated.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = updated.semanticSearchEnabled,
                accessRevision = accessRevision,
                lastNotice = "已重新导入内置推荐题库「${library.name}」（${library.documentCount} 个分类 · ${snapshot.questionCount} 道题），默认不加入本场检索。",
                lastError = "",
                lastImportOutcome = null,
            ),
        )
        Result.success(library)
    }

    private fun mergeRecommendedDocuments(
        existing: KnowledgeLibrary,
        snapshot: RecommendedKnowledgeSnapshot,
        deletedSourceKeys: Set<String>,
    ): MergedRecommendedLibrary {
        val existingBySourceKey = existing.documents.associateBy { documentSourceIdentityKey(it) }
        val existingHashes = HashSet<String>()
        existing.documents.forEach { document ->
            document.contentHash.takeIf(String::isNotBlank)?.let(existingHashes::add)
        }
        val usedIds = existing.documents.mapTo(HashSet()) { it.id }
        val added = ArrayList<KnowledgeDocument>()
        var addedChunks = 0
        val timestamp = now()
        snapshot.documents.forEachIndexed { index, draft ->
            val sourceKey = draftSourceIdentityKey(draft)
            if (sourceKey in deletedSourceKeys) return@forEachIndexed
            val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
            if (existingBySourceKey.containsKey(sourceKey) || hash in existingHashes) return@forEachIndexed
            val documentId = uniqueRecommendedDocumentId(recommendedDocumentId(draft, index), usedIds)
            val chunks = KnowledgeChunker.chunk(documentId, draft.sections)
            if (chunks.isEmpty()) return@forEachIndexed
            added.add(
                KnowledgeDocument(
                    id = documentId,
                    title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                    sourceType = draft.sourceType,
                    sourceUri = draft.sourceUri.take(1_000),
                    sourcePath = draft.sourcePath.take(500),
                    importedAtEpochMs = timestamp,
                    contentHash = hash,
                    chunks = chunks,
                    metadata = draft.metadata,
                    license = draft.license.take(200),
                    originalChars = draft.originalChars.coerceAtLeast(0),
                ),
            )
            addedChunks += chunks.size
            existingHashes.add(hash)
        }
        val library = if (added.isEmpty()) {
            existing
        } else {
            existing.copy(
                documents = existing.documents + added,
                updatedAtEpochMs = timestamp,
            )
        }
        return MergedRecommendedLibrary(library, added.size, addedChunks)
    }

    private fun mergeRecommendedUpdate(
        existing: KnowledgeLibrary,
        snapshot: RecommendedKnowledgeSnapshot,
        deletedSourceKeys: Set<String>,
    ): UpdatedRecommendedLibrary {
        val existingBySourceKey = existing.documents.associateBy { documentSourceIdentityKey(it) }
        val existingHashes = HashSet<String>()
        existing.documents.forEach { document ->
            document.contentHash.takeIf(String::isNotBlank)?.let(existingHashes::add)
        }
        val usedIds = existing.documents.mapTo(HashSet()) { it.id }
        val replacedById = HashMap<String, KnowledgeDocument>()
        val added = ArrayList<KnowledgeDocument>()
        var addedCount = 0
        var updatedCount = 0
        var unchangedCount = 0
        val timestamp = now()
        snapshot.documents.forEachIndexed { index, draft ->
            val sourceKey = draftSourceIdentityKey(draft)
            if (sourceKey in deletedSourceKeys) return@forEachIndexed
            val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
            val existingDocument = existingBySourceKey[sourceKey]
            if (existingDocument != null) {
                if (existingDocument.contentHash == hash) {
                    unchangedCount += 1
                    return@forEachIndexed
                }
                if (hash in existingHashes && hash != existingDocument.contentHash) {
                    unchangedCount += 1
                    return@forEachIndexed
                }
                val chunks = KnowledgeChunker.chunk(existingDocument.id, draft.sections)
                if (chunks.isEmpty()) {
                    unchangedCount += 1
                    return@forEachIndexed
                }
                existingHashes.remove(existingDocument.contentHash)
                existingHashes.add(hash)
                replacedById[existingDocument.id] = KnowledgeDocument(
                    id = existingDocument.id,
                    title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                    sourceType = draft.sourceType,
                    sourceUri = draft.sourceUri.take(1_000),
                    sourcePath = draft.sourcePath.take(500),
                    importedAtEpochMs = existingDocument.importedAtEpochMs,
                    contentHash = hash,
                    chunks = chunks,
                    metadata = draft.metadata,
                    license = draft.license.take(200),
                    originalChars = draft.originalChars.coerceAtLeast(0),
                )
                updatedCount += 1
                return@forEachIndexed
            }
            if (hash in existingHashes) {
                unchangedCount += 1
                return@forEachIndexed
            }
            val documentId = uniqueRecommendedDocumentId(recommendedDocumentId(draft, index), usedIds)
            val chunks = KnowledgeChunker.chunk(documentId, draft.sections)
            if (chunks.isEmpty()) {
                unchangedCount += 1
                return@forEachIndexed
            }
            usedIds.add(documentId)
            existingHashes.add(hash)
            added.add(
                KnowledgeDocument(
                    id = documentId,
                    title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                    sourceType = draft.sourceType,
                    sourceUri = draft.sourceUri.take(1_000),
                    sourcePath = draft.sourcePath.take(500),
                    importedAtEpochMs = timestamp,
                    contentHash = hash,
                    chunks = chunks,
                    metadata = draft.metadata,
                    license = draft.license.take(200),
                    originalChars = draft.originalChars.coerceAtLeast(0),
                ),
            )
            addedCount += 1
        }
        val documents = existing.documents.map { document -> replacedById[document.id] ?: document } + added
        val library = if (replacedById.isEmpty() && added.isEmpty()) {
            existing
        } else {
            existing.copy(documents = documents, updatedAtEpochMs = timestamp)
        }
        return UpdatedRecommendedLibrary(library, addedCount, updatedCount, unchangedCount)
    }

    private suspend fun runImport(
        token: Long,
        prepare: suspend () -> ImportBatch,
    ): KnowledgeImportOutcome {
        val batch = try {
            prepare()
        } catch (cancelled: CancellationException) {
            finishImport(token, KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。"))
            throw cancelled
        } catch (error: KnowledgeImportException) {
            val outcome = KnowledgeImportOutcome.Failure(error.reason, error.message ?: "导入失败。", error.httpStatus)
            finishImport(token, outcome)
            return outcome
        } catch (_: Exception) {
            val outcome = KnowledgeImportOutcome.Failure(
                KnowledgeImportFailure.INVALID_INPUT,
                "导入失败，请检查文件格式或网络状态后重试。",
            )
            finishImport(token, outcome)
            return outcome
        }
        val callerContext = currentCoroutineContext()
        if (!callerContext.isActive) {
            finishImport(token, KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。"))
            throw CancellationException("已取消导入。")
        }
        val callerJob = callerContext[Job]
        // The commit runs under NonCancellable so a cancellation arriving after the durable save can
        // never abort the state publish. The applied outcome is captured independently so an exit
        // CancellationException from withContext cannot turn an already-saved import into "cancelled"
        // (which would tempt a retry and duplicate the document).
        val appliedRef = AtomicReference<KnowledgeImportOutcome?>(null)
        var exitCancellation: CancellationException? = null
        try {
            withContext(NonCancellable + ioDispatcher) {
                appliedRef.set(
                    applyImport(
                        token = token,
                        libraryId = batch.libraryId,
                        drafts = batch.drafts,
                        skippedPaths = batch.skippedPaths,
                        incremental = batch.incremental,
                        isCancelled = { callerJob?.isActive == false },
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            exitCancellation = cancelled
        } catch (error: KnowledgeImportException) {
            val outcome = KnowledgeImportOutcome.Failure(error.reason, error.message ?: "导入失败。", error.httpStatus)
            finishImport(token, outcome)
            return outcome
        } catch (_: Exception) {
            val outcome = KnowledgeImportOutcome.Failure(
                KnowledgeImportFailure.INVALID_INPUT,
                "导入失败，请检查文件格式或网络状态后重试。",
            )
            finishImport(token, outcome)
            return outcome
        }
        val outcome = appliedRef.get()
        if (outcome == null) {
            finishImport(token, KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。"))
            throw exitCancellation ?: CancellationException("已取消导入。")
        }
        finishImport(token, outcome)
        if (outcome is KnowledgeImportOutcome.Failure && outcome.reason == KnowledgeImportFailure.CANCELLED) {
            // Cancellation before the save boundary: no write happened, surface cancellation.
            throw exitCancellation ?: CancellationException("已取消导入。")
        }
        // Success after durable save (or a terminal non-cancelled failure) is returned as-is even
        // if the caller's job was cancelled while committing.
        return outcome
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
        incremental: Boolean,
        isCancelled: () -> Boolean,
    ): KnowledgeImportOutcome {
        synchronized(lock) {
            if (token != activeImportToken || !_state.value.importing) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "导入任务已取消。")
            }
            if (recoveryBlocked) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.STORAGE_FAILURE, recoveryMessage)
            }
            val library = current.libraries.firstOrNull { it.id == libraryId }
                ?: return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.INVALID_INPUT, "目标知识库不存在。")
            if (drafts.isEmpty()) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.EMPTY_CONTENT, "没有可导入的文档内容。")
            }
            val importedDocs = ArrayList<KnowledgeDocument>(drafts.size)
            val replacedOldIds = HashSet<String>()
            val skippedUnchanged = ArrayList<String>()
            val updatedPaths = ArrayList<String>()
            val extraSkipped = ArrayList<String>()
            var addedChunks = 0
            var removedChunks = 0
            if (incremental) {
                data class Candidate(
                    val draft: KnowledgeDocumentDraft,
                    val hash: String,
                    val sourcePathKey: String,
                    val oldDocument: KnowledgeDocument?,
                    val documentId: String,
                    val chunks: List<KnowledgeChunk>,
                )

                val existingBySourceKey = library.documents.associateBy { documentSourceIdentityKey(it) }
                val candidates = ArrayList<Candidate>(drafts.size)
                for (draft in drafts) {
                    val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
                    val sourcePathKey = draft.sourcePath.ifBlank { draft.title }
                    val oldDocument = existingBySourceKey[draftSourceIdentityKey(draft)]
                    if (oldDocument != null && oldDocument.contentHash == hash) {
                        skippedUnchanged.add(sourcePathKey)
                        continue
                    }
                    val documentId = "doc-${UUID.randomUUID()}"
                    val chunks = KnowledgeChunker.chunk(documentId, draft.sections)
                    if (chunks.isEmpty()) {
                        extraSkipped.add(sourcePathKey)
                        continue
                    }
                    if (oldDocument != null) replacedOldIds.add(oldDocument.id)
                    candidates.add(
                        Candidate(
                            draft = draft,
                            hash = hash,
                            sourcePathKey = sourcePathKey,
                            oldDocument = oldDocument,
                            documentId = documentId,
                            chunks = chunks,
                        ),
                    )
                }
                // Compute the final state from the pre-batch library snapshot so same-batch swaps and
                // chained renames cannot lose documents or retain stale bodies. Old documents being
                // replaced are removed before occupancy is computed; only surviving documents and
                // already-created batch documents reserve content hashes.
                val remainingDocumentsForHashes = library.documents.filterNot { it.id in replacedOldIds }
                removedChunks = library.documents
                    .filter { it.id in replacedOldIds }
                    .sumOf { it.chunkCount }
                val occupiedHashes = HashSet<String>()
                remainingDocumentsForHashes.forEach { document ->
                    document.contentHash.takeIf(String::isNotBlank)?.let(occupiedHashes::add)
                }
                for (candidate in candidates) {
                    if (candidate.hash in occupiedHashes) {
                        if (candidate.oldDocument != null) {
                            updatedPaths.add(candidate.sourcePathKey)
                        } else {
                            skippedUnchanged.add(candidate.sourcePathKey)
                        }
                        continue
                    }
                    val draft = candidate.draft
                    val chunks = candidate.chunks
                    if (candidate.oldDocument != null) {
                        updatedPaths.add(candidate.sourcePathKey)
                    }
                    occupiedHashes.add(candidate.hash)
                    addedChunks += chunks.size
                    importedDocs.add(
                        KnowledgeDocument(
                            id = candidate.documentId,
                            title = draft.title.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "未命名文档" },
                            sourceType = draft.sourceType,
                            sourceUri = draft.sourceUri.take(1_000),
                            sourcePath = draft.sourcePath.take(500),
                            importedAtEpochMs = now(),
                            contentHash = candidate.hash,
                            chunks = chunks,
                            metadata = draft.metadata,
                            license = draft.license.take(200),
                            originalChars = draft.originalChars.coerceAtLeast(0),
                        ),
                    )
                }
            } else {
                val existingHashes = HashSet<String>()
                library.documents.forEach { document ->
                    document.contentHash.takeIf(String::isNotBlank)?.let(existingHashes::add)
                }
                for (draft in drafts) {
                    val hash = draft.contentHash.ifBlank { contentHashForSections(draft.sections) }
                    if (hash in existingHashes) {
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
                    existingHashes.add(hash)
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
            }
            if (incremental && importedDocs.isEmpty() && replacedOldIds.isEmpty()) {
                if (isCancelled()) return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。")
                return KnowledgeImportOutcome.Success(
                    libraryId = libraryId,
                    documents = emptyList(),
                    skippedPaths = (skippedPaths + extraSkipped).distinct(),
                    skippedUnchangedPaths = skippedUnchanged.distinct(),
                    updatedPaths = emptyList(),
                )
            }
            val finalDocumentCount = library.documents.size - replacedOldIds.size + importedDocs.size
            if (finalDocumentCount > KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
                return KnowledgeImportOutcome.Failure(
                    KnowledgeImportFailure.TOO_LARGE,
                    "知识库文档数量已达上限（${KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY}），请先删除旧文档。",
                )
            }
            val existingChunks = current.libraries.sumOf { it.chunkCount } - removedChunks
            if (existingChunks + addedChunks > KnowledgeTextLimits.MAX_TOTAL_CHUNKS) {
                return KnowledgeImportOutcome.Failure(
                    KnowledgeImportFailure.TOO_LARGE,
                    "本地知识库片段数量已达上限（${KnowledgeTextLimits.MAX_TOTAL_CHUNKS}），请先删除旧文档。",
                )
            }
            val remainingDocuments = library.documents.filterNot { it.id in replacedOldIds }
            val updatedLibrary = library.copy(
                documents = remainingDocuments + importedDocs,
                updatedAtEpochMs = now(),
            )
            val updated = current.copy(
                libraries = current.libraries.map { if (it.id == libraryId) updatedLibrary else it },
            )
            if (isCancelled()) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。")
            }
            preSaveHookForTest?.invoke()
            if (isCancelled()) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.CANCELLED, "已取消导入。")
            }
            val saved = storage.save(updated)
            if (saved.isFailure) {
                return KnowledgeImportOutcome.Failure(KnowledgeImportFailure.STORAGE_FAILURE, "本地知识库保存失败，新文档未写入。")
            }
            // File is durably saved. A cancellation arriving after this point must NOT be misreported
            // as cancelled and must NOT allow a retry to duplicate the already-saved document.
            postSaveHookForTest?.invoke()
            current = updated
            accessRevision += 1
            _state.value = _state.value.copy(
                libraries = updated.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = updated.semanticSearchEnabled,
                accessRevision = accessRevision,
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
                skippedPaths = (skippedPaths + extraSkipped).distinct(),
                skippedUnchangedPaths = skippedUnchanged.distinct(),
                updatedPaths = updatedPaths.distinct(),
            )
        }
    }

    private fun documentSourceIdentityKey(document: KnowledgeDocument): String =
        knowledgeDocumentSourceIdentityKey(
            sourceType = document.sourceType,
            sourcePath = document.sourcePath,
            sourceUri = document.sourceUri,
            metadata = document.metadata,
        )

    private fun draftSourceIdentityKey(draft: KnowledgeDocumentDraft): String =
        knowledgeDocumentSourceIdentityKey(
            sourceType = draft.sourceType,
            sourcePath = draft.sourcePath,
            sourceUri = draft.sourceUri,
            metadata = draft.metadata,
        )

    private fun knowledgeDocumentSourceIdentityKey(
        sourceType: KnowledgeSourceType,
        sourcePath: String,
        sourceUri: String,
        metadata: Map<String, String>,
    ): String = when (sourceType) {
        KnowledgeSourceType.GITHUB -> {
            val repo = metadata["repo"].orEmpty().trim().trim('/').lowercase()
                .ifBlank { githubRepoFromUri(sourceUri) }
            val branch = metadata["branch"].orEmpty().trim()
            "GITHUB|$repo|$branch|${sourcePath.trim()}"
        }
        KnowledgeSourceType.WEBPAGE -> "WEBPAGE|${sourceUri.trim().ifBlank { sourcePath.trim() }}"
        else -> "${sourceType.wire}|${sourcePath.trim().ifBlank { sourceUri.trim() }}"
    }

    private fun githubRepoFromUri(sourceUri: String): String {
        val marker = "github.com/"
        val index = sourceUri.indexOf(marker, ignoreCase = true)
        if (index < 0) return sourceUri.trim().lowercase()
        val parts = sourceUri.substring(index + marker.length).split('/')
        if (parts.size < 2) return sourceUri.trim().lowercase()
        return "${parts[0]}/${parts[1]}".lowercase()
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
                    when {
                        outcome.documents.isEmpty() && outcome.updatedPaths.isNotEmpty() ->
                            "「$libraryName」已合并 ${outcome.updatedPaths.size} 份内容重复文档（旧正文已移除）$skippedNote。"
                        outcome.documents.isEmpty() && outcome.skippedUnchangedPaths.isNotEmpty() ->
                            "「$libraryName」没有新增或变更文档（${outcome.skippedUnchangedPaths.size} 个文件内容未变化，已跳过）$skippedNote。"
                        else -> buildString {
                            append("已导入 ").append(outcome.documents.size).append(" 份文档（")
                            append(chunkCount).append(" 个片段）到「").append(libraryName).append("」")
                            if (outcome.updatedPaths.isNotEmpty()) {
                                append("，更新 ").append(outcome.updatedPaths.size).append(" 份")
                            }
                            if (outcome.skippedUnchangedPaths.isNotEmpty()) {
                                append("，跳过 ").append(outcome.skippedUnchangedPaths.size).append(" 份未变化文档")
                            }
                            append(skippedNote).append("。")
                        }
                    }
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

    private fun rejectImport(
        message: String,
        reason: KnowledgeImportFailure = KnowledgeImportFailure.INVALID_INPUT,
    ): KnowledgeImportOutcome.Failure {
        synchronized(lock) { _state.value = _state.value.copy(lastError = message, lastNotice = "") }
        return KnowledgeImportOutcome.Failure(reason, message)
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

    private fun commit(
        updated: KnowledgePersistedState,
        notice: String,
        nextSelection: Set<String> = sessionSelectedLibraryIds,
    ): Result<Unit> {
        if (recoveryBlocked) {
            _state.value = _state.value.copy(lastError = recoveryMessage, lastNotice = "")
            return Result.failure(IllegalStateException(recoveryMessage))
        }
        val saved = storage.save(updated)
        if (saved.isFailure) {
            val message = "本地知识库保存失败，变更未生效。"
            _state.value = _state.value.copy(lastError = message, lastNotice = "")
            return Result.failure(IllegalStateException(message))
        }
        current = updated
        sessionSelectedLibraryIds = nextSelection
        accessRevision += 1
        _state.value = applyPersistedFields(
            _state.value.copy(
                libraries = updated.libraries,
                selectedLibraryIds = sessionSelectedLibraryIds,
                semanticSearchEnabled = updated.semanticSearchEnabled,
                accessRevision = accessRevision,
                lastNotice = notice,
                lastError = "",
            ),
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
        internal const val REMOTE_SYNC_LIBRARY_ID = "kb-remote-sync"
        internal const val REMOTE_SYNC_LIBRARY_NAME = "远程同步正文"

        fun create(context: Context): LocalKnowledgeController {
            val http = OkHttpKnowledgeHttpClient()
            val officialRecommendedHttp = OfficialRecommendedKnowledgeHttpClient()
            return LocalKnowledgeController(
                storage = JsonKnowledgeStorage(File(defaultStorageDirectory(context), "knowledge.json")),
                remoteImporter = KnowledgeRemoteImporter(http),
                pdfExtractor = AndroidKnowledgePdfExtractor(context),
                semanticEncoder = HashedKnowledgeSemanticEncoder(),
                recommendedBankProvider = AssetRecommendedKnowledgeSeedProvider.fromContext(context),
                recommendedBankFetcher = GitHubRecommendedKnowledgeRemoteFetcher(officialRecommendedHttp),
            )
        }

        internal fun defaultStorageDirectory(context: Context): File = File(context.filesDir, "local_knowledge")
    }
}
