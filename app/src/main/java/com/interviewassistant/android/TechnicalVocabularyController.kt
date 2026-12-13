package com.interviewassistant.android

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal data class TechnicalVocabularyUiState(
    val entries: List<TechnicalVocabularyEntry> = emptyList(),
    val pendingCandidates: List<TechnicalVocabularyCandidate> = emptyList(),
    val matchedMaterialTermIds: Set<String> = emptySet(),
    val seedVerificationNote: String = "",
    val seedPurpose: String = "",
    val seedReferenceUrls: List<String> = emptyList(),
    val loadWarning: String? = null,
    val lastMessage: String? = null,
    val lastError: String? = null,
) {
    val activeBuiltInCount: Int get() = entries.count { it.isBuiltIn && it.isActive }
    val disabledCount: Int get() = entries.count { it.isDisabled }
    val customCount: Int get() = entries.count { !it.isBuiltIn }
    val pendingCandidateCount: Int get() = pendingCandidates.size
}

/**
 * Self-contained local controller for technical vocabulary CRUD, material candidate review,
 * bounded import/export preview confirmation, and conservative correction testing.
 *
 * Integration contract for OpenCode:
 * - Construct once (e.g. from Application or Activity Context) via TechnicalVocabularyController.create(context).
 * - Pass `state` + `controller` into `TechnicalVocabularyScreen(...)`.
 * - Read `controller.activeEntries()` when calling `TechnicalVocabularyIntegration.normalizeTranscript(...)`.
 */
internal class TechnicalVocabularyController(
    private val seed: TechnicalVocabularySeedDocument,
    private val store: TechnicalVocabularyStore,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private var currentOverlay: TechnicalVocabularyLocalOverlay
    private val _state: MutableStateFlow<TechnicalVocabularyUiState>
    val state: StateFlow<TechnicalVocabularyUiState> get() = _state.asStateFlow()
    private val dismissedCandidateKeys = HashSet<String>()
    private var lastSyncedMaterialHash: Int? = null

    init {
        val loaded = store.loadOverlay()
        currentOverlay = loaded.overlay
        _state = MutableStateFlow(
            TechnicalVocabularyUiState(
                entries = store.mergeEntries(seed, currentOverlay),
                seedVerificationNote = seed.verificationNote,
                seedPurpose = seed.purpose,
                seedReferenceUrls = seed.referenceUrls,
                loadWarning = loaded.warningMessage,
            ),
        )
    }

    fun activeEntries(): List<TechnicalVocabularyEntry> =
        _state.value.entries.filter { it.isActive }

    fun suggestCorrection(
        text: String,
        contextHints: String = "",
    ): TechnicalVocabularyCorrectionResult =
        TechnicalVocabularyIntegration.normalizeTranscript(
            text = text,
            entries = activeEntries(),
            contextHints = contextHints,
        )

    fun addUserTerm(
        rawTerm: String,
        category: TechnicalVocabularyCategory,
        ambiguous: Boolean = TechnicalVocabularyValidator.isLikelyAmbiguousTerm(rawTerm),
        aliases: List<TechnicalVocabularyAlias> = emptyList(),
        note: String = "",
    ): Result<TechnicalVocabularyEntry> {
        val validatedTerm = TechnicalVocabularyValidator.validateTerm(rawTerm)
            .getOrElse { return failAndNotify(it) }
        val key = TechnicalVocabularyValidator.canonicalKey(validatedTerm)

        if (_state.value.entries.any { TechnicalVocabularyValidator.canonicalKey(it.term) == key }) {
            return failAndNotify(IllegalArgumentException("Term '$validatedTerm' already exists"))
        }
        if (currentOverlay.userEntries.size >= TechnicalVocabularyLimits.MAX_USER_ENTRIES) {
            return failAndNotify(
                IllegalStateException("Reached maximum custom terms limit (${TechnicalVocabularyLimits.MAX_USER_ENTRIES})"),
            )
        }

        val sanitizedAliases = TechnicalVocabularyValidator.sanitizeAliases(aliases, validatedTerm)
        val entry = TechnicalVocabularyEntry(
            id = "user:${TechnicalVocabularyValidator.slugify(validatedTerm)}-${UUID.randomUUID().toString().take(8)}",
            term = validatedTerm,
            category = category,
            source = TechnicalVocabularySource.USER,
            status = TechnicalVocabularyStatus.ACTIVE,
            ambiguous = ambiguous,
            aliases = sanitizedAliases,
            note = TechnicalVocabularyValidator.sanitizeSingleLine(note, TechnicalVocabularyLimits.MAX_NOTE_LENGTH),
            updatedAtEpochMs = nowProvider(),
        )
        val updatedOverlay = currentOverlay.copy(
            userEntries = currentOverlay.userEntries + entry,
            updatedAtEpochMs = nowProvider(),
        )
        return persistOverlay(updatedOverlay, message = "Added '$validatedTerm'").map { entry }
    }

    fun updateEntry(
        entryId: String,
        newTerm: String? = null,
        newCategory: TechnicalVocabularyCategory? = null,
        newAmbiguous: Boolean? = null,
        newAliases: List<TechnicalVocabularyAlias>,
        newNote: String,
    ): Result<Unit> {
        val existing = _state.value.entries.firstOrNull { it.id == entryId }
            ?: return failAndNotify(IllegalArgumentException("Vocabulary entry not found"))

        if (existing.isBuiltIn) {
            val sanitizedAliases = TechnicalVocabularyValidator.sanitizeAliases(newAliases, existing.term)
            val sanitizedNote = TechnicalVocabularyValidator.sanitizeSingleLine(
                newNote,
                TechnicalVocabularyLimits.MAX_NOTE_LENGTH,
            )
            val override = TechnicalVocabularyBuiltInOverride(
                builtInId = existing.id,
                enabled = existing.isActive,
                aliases = sanitizedAliases,
                note = sanitizedNote,
                updatedAtEpochMs = nowProvider(),
            )
            val updatedOverrides = currentOverlay.builtInOverrides
                .filterNot { it.builtInId == existing.id } + override
            val updatedOverlay = currentOverlay.copy(
                builtInOverrides = updatedOverrides,
                updatedAtEpochMs = nowProvider(),
            )
            return persistOverlay(updatedOverlay, message = "Updated '${existing.term}'")
        }

        val targetTerm = if (newTerm != null) {
            TechnicalVocabularyValidator.validateTerm(newTerm).getOrElse { return failAndNotify(it) }
        } else {
            existing.term
        }
        val targetKey = TechnicalVocabularyValidator.canonicalKey(targetTerm)
        val collision = _state.value.entries.any {
            it.id != existing.id && TechnicalVocabularyValidator.canonicalKey(it.term) == targetKey
        }
        if (collision) {
            return failAndNotify(IllegalArgumentException("Term '$targetTerm' already exists"))
        }

        val updatedEntry = existing.copy(
            term = targetTerm,
            category = newCategory ?: existing.category,
            ambiguous = newAmbiguous ?: existing.ambiguous,
            aliases = TechnicalVocabularyValidator.sanitizeAliases(newAliases, targetTerm),
            note = TechnicalVocabularyValidator.sanitizeSingleLine(newNote, TechnicalVocabularyLimits.MAX_NOTE_LENGTH),
            updatedAtEpochMs = nowProvider(),
        )
        val updatedUserEntries = currentOverlay.userEntries.map {
            if (it.id == existing.id) updatedEntry else it
        }
        val updatedOverlay = currentOverlay.copy(
            userEntries = updatedUserEntries,
            updatedAtEpochMs = nowProvider(),
        )
        return persistOverlay(updatedOverlay, message = "Updated '$targetTerm'")
    }

    fun setEntryEnabled(entryId: String, enabled: Boolean): Result<Unit> {
        val existing = _state.value.entries.firstOrNull { it.id == entryId }
            ?: return failAndNotify(IllegalArgumentException("Vocabulary entry not found"))

        if (existing.isBuiltIn) {
            val previous = currentOverlay.builtInOverrides.firstOrNull { it.builtInId == existing.id }
            val updatedOverride = TechnicalVocabularyBuiltInOverride(
                builtInId = existing.id,
                enabled = enabled,
                aliases = previous?.aliases ?: existing.aliases,
                note = previous?.note,
                updatedAtEpochMs = nowProvider(),
            )
            val updatedOverrides = currentOverlay.builtInOverrides
                .filterNot { it.builtInId == existing.id } + updatedOverride
            val updatedOverlay = currentOverlay.copy(
                builtInOverrides = updatedOverrides,
                updatedAtEpochMs = nowProvider(),
            )
            return persistOverlay(
                updatedOverlay,
                message = if (enabled) "Enabled '${existing.term}'" else "Disabled '${existing.term}'",
            )
        }

        val updatedUserEntries = currentOverlay.userEntries.map { entry ->
            if (entry.id == existing.id) {
                entry.copy(
                    status = if (enabled) TechnicalVocabularyStatus.ACTIVE else TechnicalVocabularyStatus.DISABLED,
                    updatedAtEpochMs = nowProvider(),
                )
            } else {
                entry
            }
        }
        val updatedOverlay = currentOverlay.copy(
            userEntries = updatedUserEntries,
            updatedAtEpochMs = nowProvider(),
        )
        return persistOverlay(
            updatedOverlay,
            message = if (enabled) "Enabled '${existing.term}'" else "Disabled '${existing.term}'",
        )
    }

    /**
     * Deletes a user-defined term. Built-in terms cannot be deleted (only disabled).
     */
    fun deleteUserTerm(entryId: String): Result<Unit> {
        val existing = _state.value.entries.firstOrNull { it.id == entryId }
            ?: return failAndNotify(IllegalArgumentException("Vocabulary entry not found"))
        if (!existing.isDeletable) {
            return failAndNotify(
                UnsupportedOperationException("Built-in terms cannot be deleted; disable them instead."),
            )
        }
        val updatedOverlay = currentOverlay.copy(
            userEntries = currentOverlay.userEntries.filterNot { it.id == existing.id },
            updatedAtEpochMs = nowProvider(),
        )
        return persistOverlay(updatedOverlay, message = "Deleted '${existing.term}'")
    }

    /**
     * Extracts candidates strictly in memory from passed-in session material text (Resume / JD / Project).
     * Candidates stay PENDING_CONFIRMATION and are NEVER enabled automatically.
     */
    fun extractCandidatesFromMaterial(materialText: String): TechnicalVocabularyExtractionReport {
        val report = TechnicalVocabularyExtractor.extractCandidates(
            materialText = materialText,
            existingEntries = _state.value.entries,
        )
        val mergedPending = (_state.value.pendingCandidates + report.candidates)
            .distinctBy { TechnicalVocabularyValidator.canonicalKey(it.term) }
            .filterNot { candidate ->
                val key = TechnicalVocabularyValidator.canonicalKey(candidate.term)
                _state.value.entries.any { TechnicalVocabularyValidator.canonicalKey(it.term) == key }
            }
            .take(TechnicalVocabularyLimits.MAX_PENDING_CANDIDATES)

        _state.value = _state.value.copy(
            pendingCandidates = mergedPending,
            matchedMaterialTermIds = report.matchedExistingTerms.map { it.id }.toSet(),
            lastMessage = null,
            lastError = null,
        )
        return report
    }

    fun confirmCandidate(
        candidateId: String,
        overrideCategory: TechnicalVocabularyCategory? = null,
    ): Result<TechnicalVocabularyEntry> {
        val candidate = _state.value.pendingCandidates.firstOrNull { it.id == candidateId }
            ?: return failAndNotify(IllegalArgumentException("Candidate not found"))
        val addResult = addUserTerm(
            rawTerm = candidate.term,
            category = overrideCategory ?: candidate.suggestedCategory,
            ambiguous = candidate.ambiguous,
            aliases = emptyList(),
            note = "Confirmed from session material",
        )
        if (addResult.isSuccess) {
            _state.value = _state.value.copy(
                pendingCandidates = _state.value.pendingCandidates.filterNot { it.id == candidateId },
            )
        }
        return addResult
    }

    /**
     * Automatically extracts dynamic hotword candidates from session materials (Resume / JD / Projects)
     * whenever the combined material changes (ASR-02). Respects previously dismissed candidates and
     * keeps every candidate PENDING_CONFIRMATION until explicitly confirmed by the user.
     */
    fun syncDynamicCandidatesFromMaterials(materialText: String): TechnicalVocabularyExtractionReport? {
        val trimmed = materialText.trim()
        val hash = trimmed.hashCode()
        if (lastSyncedMaterialHash == hash) return null
        lastSyncedMaterialHash = hash
        if (trimmed.isEmpty()) {
            _state.value = _state.value.copy(matchedMaterialTermIds = emptySet())
            return null
        }
        val report = TechnicalVocabularyExtractor.extractCandidates(
            materialText = trimmed,
            existingEntries = _state.value.entries,
        )
        val filteredNew = report.candidates.filterNot { candidate ->
            TechnicalVocabularyValidator.canonicalKey(candidate.term) in dismissedCandidateKeys
        }
        val mergedPending = (_state.value.pendingCandidates + filteredNew)
            .distinctBy { TechnicalVocabularyValidator.canonicalKey(it.term) }
            .filterNot { candidate ->
                val key = TechnicalVocabularyValidator.canonicalKey(candidate.term)
                _state.value.entries.any { TechnicalVocabularyValidator.canonicalKey(it.term) == key }
            }
            .take(TechnicalVocabularyLimits.MAX_PENDING_CANDIDATES)
        _state.value = _state.value.copy(
            pendingCandidates = mergedPending,
            matchedMaterialTermIds = report.matchedExistingTerms.map { it.id }.toSet(),
        )
        return report
    }

    fun confirmAllPendingCandidates(): Int {
        val pending = _state.value.pendingCandidates.toList()
        if (pending.isEmpty()) return 0
        var confirmedCount = 0
        for (candidate in pending) {
            if (confirmCandidate(candidate.id).isSuccess) {
                confirmedCount++
            }
        }
        return confirmedCount
    }

    fun dismissCandidate(candidateId: String) {
        _state.value.pendingCandidates.firstOrNull { it.id == candidateId }?.let { candidate ->
            dismissedCandidateKeys.add(TechnicalVocabularyValidator.canonicalKey(candidate.term))
        }
        _state.value = _state.value.copy(
            pendingCandidates = _state.value.pendingCandidates.filterNot { it.id == candidateId },
        )
    }

    /**
     * Persists a single user-confirmed personal read-aloud calibration mapping (ASR-10) into the
     * existing local technical vocabulary as a context-gated phonetic alias.
     * - If the canonical term already exists (built-in or user), appends the confirmed alias and keeps it editable/removable.
     * - Otherwise adds a new editable/deletable user term carrying the confirmed alias.
     */
    fun confirmCalibrationAlias(
        canonicalTerm: String,
        observedAlias: String,
        category: TechnicalVocabularyCategory,
        ambiguous: Boolean = TechnicalVocabularyValidator.isLikelyAmbiguousTerm(canonicalTerm),
    ): Result<TechnicalVocabularyEntry> {
        val validatedTerm = TechnicalVocabularyValidator.validateTerm(canonicalTerm)
            .getOrElse { return failAndNotify(it) }
        val validatedAlias = TechnicalVocabularyValidator.validateAlias(observedAlias, validatedTerm)
            .getOrElse { return failAndNotify(it) }

        val newAlias = TechnicalVocabularyAlias(
            text = validatedAlias,
            matchKind = AliasMatchKind.PHONETIC_OR_FUZZY,
            confirmedByUser = true,
            requiresTechnicalContext = true,
        )
        val termKey = TechnicalVocabularyValidator.canonicalKey(validatedTerm)
        val existing = _state.value.entries.firstOrNull {
            TechnicalVocabularyValidator.canonicalKey(it.term) == termKey
        }
        if (existing != null) {
            val mergedAliases = TechnicalVocabularyValidator.sanitizeAliases(
                existing.aliases + newAlias,
                existing.term,
            )
            if (existing.isDisabled) {
                setEntryEnabled(existing.id, enabled = true).onFailure { return Result.failure(it) }
            }
            val note = existing.note.ifBlank { "Confirmed via local read-aloud calibration" }
            return updateEntry(
                entryId = existing.id,
                newTerm = null,
                newCategory = null,
                newAmbiguous = null,
                newAliases = mergedAliases,
                newNote = note,
            ).map {
                _state.value.entries.first { it.id == existing.id }
            }
        }
        return addUserTerm(
            rawTerm = validatedTerm,
            category = category,
            ambiguous = ambiguous,
            aliases = listOf(newAlias),
            note = "Confirmed via local read-aloud calibration",
        )
    }

    fun clearPendingCandidates() {
        _state.value.pendingCandidates.forEach { candidate ->
            dismissedCandidateKeys.add(TechnicalVocabularyValidator.canonicalKey(candidate.term))
        }
        _state.value = _state.value.copy(pendingCandidates = emptyList())
    }

    fun exportUserVocabularyJson(): String =
        TechnicalVocabularyTransferCodec.exportToJson(
            overlay = currentOverlay,
            exportedAtEpochMs = nowProvider(),
        )

    fun previewImportJson(rawJson: String): Result<TechnicalVocabularyImportPreview> =
        TechnicalVocabularyTransferCodec.previewImport(
            rawJson = rawJson,
            seed = seed,
            currentOverlay = currentOverlay,
            nowEpochMs = nowProvider(),
        )

    fun applyImportPreview(preview: TechnicalVocabularyImportPreview): Result<Unit> =
        persistOverlay(
            updatedOverlay = preview.resultingOverlay,
            message = "Imported ${preview.totalApplicableChanges} vocabulary change(s)",
        )

    fun clearNotice() {
        _state.value = _state.value.copy(lastMessage = null, lastError = null)
    }

    private fun persistOverlay(
        updatedOverlay: TechnicalVocabularyLocalOverlay,
        message: String,
    ): Result<Unit> {
        val saveResult = store.saveOverlay(updatedOverlay)
        if (saveResult.isFailure) {
            val error = saveResult.exceptionOrNull() ?: IllegalStateException("Save failed")
            _state.value = _state.value.copy(lastError = error.message ?: "Save failed", lastMessage = null)
            return Result.failure(error)
        }
        currentOverlay = updatedOverlay
        _state.value = _state.value.copy(
            entries = store.mergeEntries(seed, currentOverlay),
            lastMessage = message,
            lastError = null,
            loadWarning = null,
        )
        return Result.success(Unit)
    }

    private fun <T> failAndNotify(error: Throwable): Result<T> {
        _state.value = _state.value.copy(lastError = error.message ?: "Operation failed", lastMessage = null)
        return Result.failure(error)
    }

    companion object {
        fun create(context: Context): TechnicalVocabularyController {
            val seed = TechnicalVocabularySeedLoader.loadFromAssets(context)
            val store = TechnicalVocabularyStore(context)
            return TechnicalVocabularyController(seed = seed, store = store)
        }
    }
}
