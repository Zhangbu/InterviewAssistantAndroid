package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * JSON codec for individual [InterviewHistorySession] records and [HistorySettings].
 */
internal object InterviewHistoryCodec {
    fun encodeSession(session: InterviewHistorySession): JSONObject = JSONObject().apply {
        put("schemaVersion", HistoryLimits.SCHEMA_VERSION)
        put("id", session.id)
        put("kind", session.kind.wireValue)
        put("company", session.company)
        put("position", session.position)
        put("round", session.round)
        put("language", session.language)
        put("startedAtEpochMs", session.startedAtEpochMs)
        put("updatedAtEpochMs", session.updatedAtEpochMs)
        session.endedAtEpochMs?.let { put("endedAtEpochMs", it) }
        put("transcriptAuthorized", session.transcriptAuthorized)
        put("resumeName", session.resumeName)
        put("jdExcerpt", session.jdExcerpt)
        if (session.sourceMockSessionId.isNotBlank()) {
            put("sourceMockSessionId", session.sourceMockSessionId)
        }
        put("turns", JSONArray().apply {
            session.turns.take(HistoryLimits.MAX_TURNS_PER_SESSION).forEach { turn ->
                put(encodeTurn(turn))
            }
        })
        put("transcriptTimeline", JSONArray().apply {
            session.transcriptTimeline.take(HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION).forEach { entry ->
                put(encodeTranscript(entry))
            }
        })
        session.aiReview?.let { put("aiReview", encodeReview(it)) }
    }

    fun decodeSession(root: JSONObject): InterviewHistorySession {
        val version = root.optInt("schemaVersion", -1)
        require(version == HistoryLimits.SCHEMA_VERSION) {
            "Unsupported interview history schemaVersion: $version"
        }
        val id = root.optString("id", "").trim()
        require(HistoryLimits.isSafeId(id)) { "Invalid session id" }

        val startedAt = root.optLong("startedAtEpochMs", 0L).coerceAtLeast(0L)
        val endedAt = if (root.has("endedAtEpochMs") && !root.isNull("endedAtEpochMs")) {
            root.optLong("endedAtEpochMs", 0L).takeIf { it >= startedAt }
        } else {
            null
        }
        val updatedAt = maxOf(
            root.optLong("updatedAtEpochMs", startedAt).coerceAtLeast(startedAt),
            endedAt ?: startedAt,
        )

        val turnsArray = root.optJSONArray("turns") ?: JSONArray()
        require(turnsArray.length() <= HistoryLimits.MAX_TURNS_PER_SESSION) {
            "Session turns exceed maximum limit (${HistoryLimits.MAX_TURNS_PER_SESSION})"
        }
        val turns = ArrayList<HistoryTurnRecord>(turnsArray.length())
        val seenTurnIds = HashSet<String>()
        for (i in 0 until turnsArray.length()) {
            val item = turnsArray.optJSONObject(i)
                ?: throw IllegalArgumentException("Turn entry at index $i is not a JSON object")
            val turn = decodeTurn(item)
            if (seenTurnIds.add(turn.id)) {
                turns.add(turn)
            }
        }

        val timelineArray = root.optJSONArray("transcriptTimeline") ?: JSONArray()
        require(timelineArray.length() <= HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION) {
            "Transcript timeline exceeds maximum limit (${HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION})"
        }
        val timeline = ArrayList<HistoryTranscriptEntry>(timelineArray.length())
        val seenTimelineIds = HashSet<String>()
        for (i in 0 until timelineArray.length()) {
            val item = timelineArray.optJSONObject(i)
                ?: throw IllegalArgumentException("Transcript entry at index $i is not a JSON object")
            val entry = decodeTranscript(item)
            if (seenTimelineIds.add(entry.id)) {
                timeline.add(entry)
            }
        }

        val aiReview = root.optJSONObject("aiReview")?.let(::decodeReview)
        val rawLanguage = root.optString("language", "zh-CN").trim()
        val language = if (rawLanguage.isBlank()) "zh-CN" else rawLanguage.take(16)

        return InterviewHistorySession(
            id = id,
            kind = InterviewSessionKind.fromWire(root.optString("kind", "live")),
            company = HistoryLimits.sanitizeMeta(root.optString("company", "")),
            position = HistoryLimits.sanitizeMeta(root.optString("position", "")),
            round = HistoryLimits.sanitizeMeta(root.optString("round", "")),
            language = language,
            startedAtEpochMs = startedAt,
            updatedAtEpochMs = updatedAt,
            endedAtEpochMs = endedAt,
            transcriptAuthorized = root.optBoolean("transcriptAuthorized", false),
            resumeName = HistoryLimits.sanitizeMeta(root.optString("resumeName", "")),
            jdExcerpt = HistoryLimits.sanitizeBody(root.optString("jdExcerpt", ""), HistoryLimits.MAX_JD_EXCERPT_LENGTH),
            sourceMockSessionId = HistoryLimits.sanitizeMeta(root.optString("sourceMockSessionId", "")),
            turns = turns,
            transcriptTimeline = timeline.sortedBy { it.timestampEpochMs },
            aiReview = aiReview,
        )
    }

    private fun encodeTurn(turn: HistoryTurnRecord): JSONObject = JSONObject().apply {
        put("id", turn.id)
        put("timestampEpochMs", turn.timestampEpochMs)
        put("question", turn.question)
        put("rawQuestion", turn.rawQuestion)
        put("questionTranslation", turn.questionTranslation)
        put("aiSuggestedAnswer", turn.aiSuggestedAnswer)
        if (turn.aiSuggestedAnswerChinese.isNotBlank()) {
            put("aiSuggestedAnswerChinese", turn.aiSuggestedAnswerChinese)
        }
        if (turn.answerLanguage.isNotBlank()) {
            put("answerLanguage", turn.answerLanguage)
        }
        if (turn.englishSpokenStyle.isNotBlank()) {
            put("englishSpokenStyle", turn.englishSpokenStyle)
        }
        put("candidateActualAnswer", turn.candidateActualAnswer)
        put("candidateAnswerSource", turn.candidateAnswerSource.wireValue)
        turn.candidateAnswerUpdatedAtEpochMs?.let { put("candidateAnswerUpdatedAtEpochMs", it) }
        turn.mockAnswerDigest?.let { put("mockAnswerDigest", it) }
        // Always write all provenance collections, even when empty. Together with the explicit
        // completeness marker this distinguishes a trusted no-provenance turn from a modern record
        // whose provenance fields were lost or corrupted.
        put("localKnowledgeSources", encodeKnowledgeSources(turn.localKnowledgeSources))
        put("derivedKnowledgeSources", encodeKnowledgeSources(turn.derivedKnowledgeSources))
        put("derivedKnowledgeLibraryIds", JSONArray().apply {
            turn.derivedKnowledgeLibraryIds.forEach { libraryId ->
                put(libraryId.take(80))
            }
        })
        put("knowledgeProvenanceComplete", turn.knowledgeProvenanceComplete)
    }

    private fun encodeKnowledgeSources(sources: List<KnowledgeSourceRef>): JSONArray =
        JSONArray().apply {
            sources.forEach { source ->
                put(JSONObject().apply {
                    put("libraryId", source.libraryId.take(80))
                    put("libraryName", source.libraryName.take(80))
                    put("documentId", source.documentId.take(80))
                    put("documentTitle", source.documentTitle.take(160))
                    put("sourceType", source.sourceType.wire)
                    put("sourceUri", source.sourceUri.take(400))
                    put("sourcePath", source.sourcePath.take(240))
                    put("locator", source.locator.take(160))
                    source.page?.let { put("page", it) }
                    put("license", source.license.take(80))
                    put("attribution", source.attribution.take(240))
                    if (source.metadata.isNotEmpty()) {
                        put("metadata", JSONObject().apply {
                            source.metadata.entries.take(16).forEach { (key, value) ->
                                put(key.take(40), value.take(160))
                            }
                        })
                    }
                })
            }
        }

    private fun decodeTurn(obj: JSONObject): HistoryTurnRecord {
        val id = obj.optString("id", "").trim()
        require(HistoryLimits.isSafeId(id)) { "Invalid turn id" }
        val question = HistoryLimits.sanitizeBody(obj.optString("question", ""))
        require(question.isNotBlank()) { "Turn question cannot be blank" }
        val candidateAnswer = HistoryLimits.sanitizeBody(obj.optString("candidateActualAnswer", ""))
        val rawSource = CandidateAnswerSource.fromWire(obj.optString("candidateAnswerSource", "none"))
        val effectiveSource = if (candidateAnswer.isBlank()) {
            CandidateAnswerSource.NONE
        } else if (rawSource == CandidateAnswerSource.NONE) {
            CandidateAnswerSource.MANUAL_SUPPLEMENT
        } else {
            rawSource
        }
        val updatedAt = if (obj.has("candidateAnswerUpdatedAtEpochMs") && !obj.isNull("candidateAnswerUpdatedAtEpochMs")) {
            obj.optLong("candidateAnswerUpdatedAtEpochMs", 0L).takeIf { it > 0L }
        } else {
            null
        }
        val hasMarker = obj.has("knowledgeProvenanceComplete")
        val hasLocalKey = obj.has("localKnowledgeSources")
        val hasDerivedKey = obj.has("derivedKnowledgeSources")
        val hasLibraryKey = obj.has("derivedKnowledgeLibraryIds")
        val hasAnyProvenanceField = hasLocalKey || hasDerivedKey || hasLibraryKey
        val decodedLocalSources = decodeKnowledgeSourcesStrict(obj.optJSONArray("localKnowledgeSources"))
        val decodedDerivedSources = decodeKnowledgeSourcesStrict(obj.optJSONArray("derivedKnowledgeSources"))
        val decodedLibraryIds = decodeKnowledgeLibraryIdsStrict(obj.optJSONArray("derivedKnowledgeLibraryIds"))
        val declaredComplete = hasMarker &&
            (obj.opt("knowledgeProvenanceComplete") as? Boolean) == true
        // Modern records always encode the marker plus all three collections. Any missing/null,
        // wrong-typed or corrupted provenance field invalidates the completeness proof and the turn
        // is withheld fail-closed. Legacy records that never had provenance fields at all (no marker
        // and no provenance keys) remain trusted unrelated history. A legacy record carrying any
        // provenance key has no completeness proof and also fails closed.
        val provenanceComplete = if (hasMarker) {
            declaredComplete &&
                hasLocalKey && hasDerivedKey && hasLibraryKey &&
                decodedLocalSources.valid &&
                decodedDerivedSources.valid &&
                decodedLibraryIds.valid
        } else {
            !hasAnyProvenanceField
        }
        return HistoryTurnRecord(
            id = id,
            timestampEpochMs = obj.optLong("timestampEpochMs", 0L).coerceAtLeast(0L),
            question = question,
            rawQuestion = HistoryLimits.sanitizeBody(obj.optString("rawQuestion", "")),
            questionTranslation = HistoryLimits.sanitizeBody(obj.optString("questionTranslation", ""), 4_000),
            aiSuggestedAnswer = HistoryLimits.sanitizeBody(obj.optString("aiSuggestedAnswer", "")),
            aiSuggestedAnswerChinese = HistoryLimits.sanitizeBody(obj.optString("aiSuggestedAnswerChinese", "")),
            answerLanguage = HistoryLimits.sanitizeMeta(obj.optString("answerLanguage", "")).take(16),
            englishSpokenStyle = HistoryLimits.sanitizeMeta(obj.optString("englishSpokenStyle", "")).take(32),
            candidateActualAnswer = candidateAnswer,
            candidateAnswerSource = effectiveSource,
            candidateAnswerUpdatedAtEpochMs = updatedAt,
            mockAnswerDigest = obj.optString("mockAnswerDigest", "").takeIf(HistoryLimits::isValidMockAnswerDigest),
            localKnowledgeSources = decodedLocalSources.items,
            derivedKnowledgeSources = decodedDerivedSources.items,
            derivedKnowledgeLibraryIds = decodedLibraryIds.ids,
            knowledgeProvenanceComplete = provenanceComplete,
        )
    }

    private data class DecodedKnowledgeSources(
        val items: List<KnowledgeSourceRef>,
        val valid: Boolean,
    )

    private data class DecodedKnowledgeLibraryIds(
        val ids: Set<String>,
        val valid: Boolean,
    )

    private fun strictStringField(obj: JSONObject, key: String): String? {
        if (!obj.has(key)) return null
        return obj.opt(key) as? String
    }

    private fun decodeKnowledgeLibraryIdsStrict(array: JSONArray?): DecodedKnowledgeLibraryIds {
        if (array == null) return DecodedKnowledgeLibraryIds(emptySet(), valid = false)
        val result = LinkedHashSet<String>()
        var valid = true
        for (index in 0 until array.length()) {
            val raw = array.opt(index)
            if (raw !is String) {
                valid = false
                continue
            }
            val libraryId = HistoryLimits.sanitizeMeta(raw)
            if (libraryId.isBlank()) {
                valid = false
                continue
            }
            result.add(libraryId.take(80))
        }
        return DecodedKnowledgeLibraryIds(result, valid)
    }

    private fun decodeKnowledgeSourcesStrict(array: JSONArray?): DecodedKnowledgeSources {
        if (array == null) return DecodedKnowledgeSources(emptyList(), valid = false)
        val result = ArrayList<KnowledgeSourceRef>(array.length())
        var valid = true
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
            val decoded = item?.let(::decodeKnowledgeSourceStrict)
            if (decoded == null) {
                valid = false
            } else {
                result.add(decoded)
            }
        }
        return DecodedKnowledgeSources(result, valid)
    }

    private fun decodeKnowledgeSourceStrict(item: JSONObject): KnowledgeSourceRef? {
        val libraryId = HistoryLimits.sanitizeMeta(strictStringField(item, "libraryId") ?: return null)
        val libraryName = HistoryLimits.sanitizeMeta(strictStringField(item, "libraryName") ?: return null)
        val documentId = HistoryLimits.sanitizeMeta(strictStringField(item, "documentId") ?: return null)
        val documentTitle = HistoryLimits.sanitizeMeta(strictStringField(item, "documentTitle") ?: return null)
        if (libraryId.isBlank() || documentId.isBlank() || documentTitle.isBlank()) return null
        val sourceTypeWire = strictStringField(item, "sourceType") ?: return null
        val sourceType = KnowledgeSourceType.entries.firstOrNull { it.wire == sourceTypeWire } ?: return null
        val sourceUri = strictStringField(item, "sourceUri")?.trim()?.take(400) ?: return null
        val sourcePath = strictStringField(item, "sourcePath")?.trim()?.take(240) ?: return null
        val locator = HistoryLimits.sanitizeMeta(strictStringField(item, "locator") ?: return null)
        val page = if (!item.has("page")) {
            null
        } else {
            val raw = item.opt("page")
            if (raw !is Number) return null
            val value = raw.toInt()
            if (value <= 0 || raw.toDouble() != value.toDouble()) return null
            value
        }
        val license = HistoryLimits.sanitizeMeta(strictStringField(item, "license") ?: return null)
        val attribution = HistoryLimits.sanitizeMeta(strictStringField(item, "attribution") ?: return null)
        val metadata = LinkedHashMap<String, String>()
        if (item.has("metadata")) {
            val meta = item.optJSONObject("metadata") ?: return null
            if (meta.length() > 16) return null
            val keys = meta.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.isBlank()) continue
                val rawValue = meta.opt(key)
                if (rawValue !is String) return null
                if (rawValue.isNotBlank()) metadata[key.take(40)] = rawValue.take(160)
            }
        }
        return KnowledgeSourceRef(
            libraryId = libraryId,
            libraryName = libraryName,
            documentId = documentId,
            documentTitle = documentTitle,
            sourceType = sourceType,
            sourceUri = sourceUri,
            sourcePath = sourcePath,
            locator = locator,
            page = page,
            license = license,
            attribution = attribution,
            metadata = metadata,
        )
    }

    private fun encodeTranscript(entry: HistoryTranscriptEntry): JSONObject = JSONObject().apply {
        put("id", entry.id)
        put("timestampEpochMs", entry.timestampEpochMs)
        put("source", entry.source.wireValue)
        put("speaker", entry.speaker.key)
        put("rawText", entry.rawText)
        put("correctedText", entry.correctedText)
    }

    private fun decodeTranscript(obj: JSONObject): HistoryTranscriptEntry {
        val id = obj.optString("id", "").trim()
        require(HistoryLimits.isSafeId(id)) { "Invalid transcript entry id" }
        val rawText = HistoryLimits.sanitizeBody(obj.optString("rawText", ""), 4_000)
        require(rawText.isNotBlank()) { "Transcript rawText cannot be blank" }
        val corrected = HistoryLimits.sanitizeBody(obj.optString("correctedText", rawText), 4_000).ifBlank { rawText }
        val speakerKey = obj.optString("speaker", SpeakerIdentity.UNCERTAIN.key)
        val speaker = SpeakerIdentity.entries.firstOrNull { it.key.equals(speakerKey, ignoreCase = true) }
            ?: SpeakerIdentity.UNCERTAIN
        return HistoryTranscriptEntry(
            id = id,
            timestampEpochMs = obj.optLong("timestampEpochMs", 0L).coerceAtLeast(0L),
            source = TranscriptEntrySource.fromWire(obj.optString("source", "local_asr")),
            speaker = speaker,
            rawText = rawText,
            correctedText = corrected,
        )
    }

    private fun encodeReview(review: SessionAiReview): JSONObject = JSONObject().apply {
        put("generatedAtEpochMs", review.generatedAtEpochMs)
        put("providerLabel", review.providerLabel)
        put("overallSummary", review.overallSummary)
        put("evidenceNotice", review.evidenceNotice)
        put("strengths", JSONArray(review.strengths))
        put("gapsAndRisks", JSONArray(review.gapsAndRisks))
        put("actionItems", JSONArray(review.actionItems))
        put("questionReviews", JSONArray().apply {
            review.questionReviews.forEach { item ->
                put(JSONObject().apply {
                    put("turnId", item.turnId)
                    put("evidenceStatus", item.evidenceStatus.wireValue)
                    put("assessment", item.assessment)
                    put("improvementSuggestions", JSONArray(item.improvementSuggestions))
                    put("followUpRecommendations", JSONArray(item.followUpRecommendations))
                })
            }
        })
    }

    private fun decodeReview(obj: JSONObject): SessionAiReview {
        val questionReviewsArray = obj.optJSONArray("questionReviews") ?: JSONArray()
        val questionReviews = (0 until minOf(questionReviewsArray.length(), HistoryLimits.MAX_TURNS_PER_SESSION)).mapNotNull { idx ->
            val item = questionReviewsArray.optJSONObject(idx) ?: return@mapNotNull null
            val turnId = item.optString("turnId", "").trim()
            if (!HistoryLimits.isSafeId(turnId)) return@mapNotNull null
            QuestionReviewItem(
                turnId = turnId,
                evidenceStatus = AnswerEvidenceStatus.fromWire(item.optString("evidenceStatus", "no_evidence")),
                assessment = HistoryLimits.sanitizeBody(item.optString("assessment", ""), 4_000),
                improvementSuggestions = decodeStringList(item.optJSONArray("improvementSuggestions")),
                followUpRecommendations = decodeStringList(item.optJSONArray("followUpRecommendations")),
            )
        }
        return SessionAiReview(
            generatedAtEpochMs = obj.optLong("generatedAtEpochMs", 0L).coerceAtLeast(0L),
            providerLabel = HistoryLimits.sanitizeMeta(obj.optString("providerLabel", "")),
            overallSummary = HistoryLimits.sanitizeBody(obj.optString("overallSummary", ""), 6_000),
            evidenceNotice = HistoryLimits.sanitizeBody(obj.optString("evidenceNotice", ""), 2_000),
            strengths = decodeStringList(obj.optJSONArray("strengths")),
            gapsAndRisks = decodeStringList(obj.optJSONArray("gapsAndRisks")),
            actionItems = decodeStringList(obj.optJSONArray("actionItems")),
            questionReviews = questionReviews,
        )
    }

    private fun decodeStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until minOf(array.length(), 40)).mapNotNull { idx ->
            array.optString(idx, "").trim().take(1_000).takeIf(String::isNotBlank)
        }
    }

    fun encodeSettings(settings: HistorySettings): String = JSONObject().apply {
        put("schemaVersion", HistoryLimits.SCHEMA_VERSION)
        put("recordingEnabled", settings.recordingEnabled)
        put("transcriptTimelineAuthorized", settings.transcriptTimelineAuthorized)
        put("retentionPolicy", settings.retentionPolicy.wireValue)
        if (settings.activeLiveSessionId != null) {
            put("activeLiveSessionId", settings.activeLiveSessionId)
        }
        put("deletedSessionTombstones", JSONArray(settings.deletedSessionTombstones.take(HistoryLimits.MAX_TOMBSTONES)))
        put("pendingLegacyMockDeletes", JSONArray(settings.pendingLegacyMockDeletes.take(HistoryLimits.MAX_TOMBSTONES)))
    }.toString(2)

    fun decodeSettings(raw: String): HistorySettings {
        val root = JSONObject(raw)
        val version = root.optInt("schemaVersion", -1)
        require(version == HistoryLimits.SCHEMA_VERSION) { "Unsupported history settings schemaVersion: $version" }
        val activeId = root.optString("activeLiveSessionId", "").trim().takeIf { HistoryLimits.isSafeId(it) }
        val tombstonesArray = root.optJSONArray("deletedSessionTombstones")
        val tombstones = LinkedHashSet<String>()
        if (tombstonesArray != null) {
            for (i in 0 until minOf(tombstonesArray.length(), HistoryLimits.MAX_TOMBSTONES)) {
                val id = tombstonesArray.optString(i, "").trim()
                if (HistoryLimits.isSafeId(id)) tombstones.add(id)
            }
        }
        val pendingLegacyDeletes = LinkedHashSet<String>()
        root.optJSONArray("pendingLegacyMockDeletes")?.let { pending ->
            for (i in 0 until minOf(pending.length(), HistoryLimits.MAX_TOMBSTONES)) {
                pending.optString(i, "").trim().takeIf(HistoryLimits::isSafeId)?.let(pendingLegacyDeletes::add)
            }
        }
        return HistorySettings(
            recordingEnabled = root.optBoolean("recordingEnabled", true),
            transcriptTimelineAuthorized = root.optBoolean("transcriptTimelineAuthorized", false),
            retentionPolicy = HistoryRetentionPolicy.fromWire(root.optString("retentionPolicy", "forever")),
            activeLiveSessionId = activeId,
            deletedSessionTombstones = tombstones,
            pendingLegacyMockDeletes = pendingLegacyDeletes,
        )
    }

    fun encodePendingCleanup(state: PendingHistoryCleanupState): String = JSONObject().apply {
        put("pendingDeleteSessionIds", JSONArray(state.pendingDeleteSessionIds.take(HistoryLimits.MAX_TOMBSTONES)))
        val mockObj = JSONObject()
        state.pendingDeleteExactMockIds.entries.take(HistoryLimits.MAX_TOMBSTONES).forEach { (k, v) ->
            mockObj.put(k, v)
        }
        put("pendingDeleteExactMockIds", mockObj)
        state.pendingRetentionPolicy?.let { put("pendingRetentionPolicy", it.wireValue) }
        state.pendingRetentionAppliedAtEpochMs?.let { put("pendingRetentionAppliedAtEpochMs", it) }
    }.toString()

    fun decodePendingCleanup(raw: String): PendingHistoryCleanupState {
        val obj = JSONObject(raw)
        val ids = LinkedHashSet<String>()
        obj.optJSONArray("pendingDeleteSessionIds")?.let { arr ->
            for (i in 0 until minOf(arr.length(), HistoryLimits.MAX_TOMBSTONES)) {
                arr.optString(i, "").trim().takeIf(HistoryLimits::isSafeId)?.let(ids::add)
            }
        }
        val mockMap = LinkedHashMap<String, String>()
        obj.optJSONObject("pendingDeleteExactMockIds")?.let { mapObj ->
            val keys = mapObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = mapObj.optString(k, "").trim()
                if (HistoryLimits.isSafeId(k) && v.isNotBlank()) mockMap[k] = v
            }
        }
        val policyWire = obj.optString("pendingRetentionPolicy", "").trim()
        val policy = policyWire.takeIf(String::isNotBlank)?.let { wire ->
            HistoryRetentionPolicy.entries.firstOrNull { it.wireValue.equals(wire, ignoreCase = true) }
        }
        val appliedAt = if (obj.has("pendingRetentionAppliedAtEpochMs") && !obj.isNull("pendingRetentionAppliedAtEpochMs")) {
            obj.optLong("pendingRetentionAppliedAtEpochMs", 0L).takeIf { it > 0L }
        } else {
            null
        }
        return PendingHistoryCleanupState(
            pendingDeleteSessionIds = ids,
            pendingDeleteExactMockIds = mockMap,
            pendingRetentionPolicy = policy,
            pendingRetentionAppliedAtEpochMs = appliedAt,
        )
    }
}

/**
 * App-private per-session atomic local store under `context.noBackupFilesDir/interview_history/`.
 * Never touches Android cloud backup, credentials, ADB keys, or voiceprints.
 */
internal class InterviewHistoryStore(
    private val storageDir: File,
    private val atomicFileWriter: (File, ByteArray) -> Unit = ::defaultAtomicWrite,
    private val deleteFile: (File) -> Boolean = { it.delete() },
    private val listSessionFiles: (File) -> Array<File>? = { dir ->
        dir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
    },
    private val readSessionText: (File) -> String = { it.readText(StandardCharsets.UTF_8) },
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, STORAGE_DIR))

    private val sessionsDir: File get() = File(storageDir, SESSIONS_SUBDIR)
    private val settingsFile: File get() = File(storageDir, SETTINGS_FILE)

    fun sessionFileFor(sessionId: String): File {
        require(HistoryLimits.isSafeId(sessionId)) { "Unsafe session id: $sessionId" }
        return File(sessionsDir, "$sessionId.json")
    }

    fun hasSessionFile(sessionId: String): Boolean =
        HistoryLimits.isSafeId(sessionId) && sessionFileFor(sessionId).isFile

    fun loadSettings(): HistorySettings = loadSettingsResult().settings

    /**
     * Fail-closed settings loader (P1-4):
     * - Fresh install (file absent): recordingEnabled = true (unless lockdown flag forces OFF), timelineAuthorized = false.
     * - Corrupted / unreadable settings file: NEVER falls back to recordingEnabled = true or timelineAuthorized = true;
     *   forces BOTH to false and reports an explicit error so privacy is protected across restarts.
     */
    fun loadSettingsResult(
        lockdownRecordingOff: Boolean = false,
        lockdownTimelineOff: Boolean = false,
    ): HistorySettingsLoadResult {
        if (!settingsFile.exists()) {
            return HistorySettingsLoadResult(
                settings = HistorySettings(
                    recordingEnabled = !lockdownRecordingOff,
                    transcriptTimelineAuthorized = false,
                ),
            )
        }
        return runCatching {
            val decoded = InterviewHistoryCodec.decodeSettings(settingsFile.readText(StandardCharsets.UTF_8))
            HistorySettingsLoadResult(
                settings = decoded.copy(
                    recordingEnabled = if (lockdownRecordingOff) false else decoded.recordingEnabled,
                    transcriptTimelineAuthorized = if (lockdownRecordingOff || lockdownTimelineOff) false else decoded.transcriptTimelineAuthorized,
                ),
            )
        }.getOrElse { error ->
            HistorySettingsLoadResult(
                settings = HistorySettings(
                    recordingEnabled = false,
                    transcriptTimelineAuthorized = false,
                    retentionPolicy = HistoryRetentionPolicy.FOREVER,
                    activeLiveSessionId = null,
                ),
                corrupted = true,
                errorMessage = "历史隐私设置文件损坏或无法读取（${error.message ?: "格式错误"}）；为保护隐私已自动关闭记录与转写时间线授权，请重新确认设置。",
            )
        }
    }

    fun saveSettings(settings: HistorySettings): Result<Unit> = runCatching {
        ensureDirectories()
        val bytes = InterviewHistoryCodec.encodeSettings(settings).toByteArray(StandardCharsets.UTF_8)
        atomicFileWriter(settingsFile, bytes)
    }

    /**
     * Loads all sessions with explicit failure reporting (P1 initialization/recovery):
     * - An interrupted restore that cannot be verified is a failure (never an empty history).
     * - An unreadable sessions directory / file listing failure is a failure.
     * - Corrupted, empty, oversized, or unreadable session files are reported as failures while
     *   preserving every original file on disk and still returning valid readable sessions.
     */
    fun loadAllSessionsResult(): HistorySessionsLoadResult {
        // Only hide history while on-disk data is NOT verified consistent (uncommitted & not rolled back).
        // A committed restore (all-new) or verified rollback (all-old) whose journal cleanup is still pending
        // is consistent and may be read; writes stay blocked by [hasInterruptedRestore].
        val recovery = runCatching { recoverInterruptedRestoreResult() }
            .getOrElse { error ->
                return HistorySessionsLoadResult(
                    sessions = emptyList(),
                    failed = true,
                    errorMessage = "无法检查备份恢复日志（${error.message ?: "读取失败"}）；已保留原始历史数据，请重试加载。",
                )
            }
        if (!recovery.recovered) {
            return HistorySessionsLoadResult(
                sessions = emptyList(),
                failed = true,
                errorMessage = recovery.errorMessage ?: "备份恢复回滚尚未完成，历史暂不可读取，请重试恢复。",
            )
        }
        if (!sessionsDir.exists()) return HistorySessionsLoadResult()
        if (!sessionsDir.isDirectory) {
            return HistorySessionsLoadResult(
                sessions = emptyList(),
                failed = true,
                errorMessage = "历史会话目录不可读取；已保留原始文件，请检查存储后重试加载。",
            )
        }
        val files = runCatching { listSessionFiles(sessionsDir) }.getOrNull()
            ?: return HistorySessionsLoadResult(
                sessions = emptyList(),
                failed = true,
                errorMessage = "无法列出历史会话文件；已保留原始文件，请检查存储后重试加载。",
            )

        val loaded = ArrayList<InterviewHistorySession>(files.size)
        val failedFiles = ArrayList<String>()
        for (file in files) {
            val length = runCatching { file.length() }.getOrDefault(-1L)
            if (length <= 0L || length > HistoryLimits.MAX_SINGLE_SESSION_BYTES) {
                failedFiles.add(file.name)
                continue
            }
            runCatching {
                val json = JSONObject(readSessionText(file))
                InterviewHistoryCodec.decodeSession(json)
            }.onSuccess { session ->
                loaded.add(session)
            }.onFailure {
                failedFiles.add(file.name)
            }
        }
        val sorted = loaded.sortedByDescending { it.updatedAtEpochMs }
        if (failedFiles.isNotEmpty()) {
            return HistorySessionsLoadResult(
                sessions = sorted,
                failed = true,
                errorMessage = "有 ${failedFiles.size} 个历史会话文件读取失败（${failedFiles.take(3).joinToString("、")}${if (failedFiles.size > 3) " 等" else ""}）；已保留原文件且未当作空场，请检查存储后重试加载。",
                failedFileNames = failedFiles.toList(),
            )
        }
        return HistorySessionsLoadResult(sessions = sorted)
    }

    fun loadAllSessions(): List<InterviewHistorySession> = loadAllSessionsResult().sessions

    private val restoreDir: File get() = File(storageDir, RESTORE_JOURNAL_DIR)
    private val restoreActiveMarker: File get() = File(restoreDir, RESTORE_ACTIVE_MARKER)
    private val restoreCommittedMarker: File get() = File(restoreDir, RESTORE_COMMITTED_MARKER)

    fun hasInterruptedRestore(): Boolean =
        restoreActiveMarker.isFile || restoreCommittedMarker.isFile

    fun saveSession(session: InterviewHistorySession): Result<Unit> = runCatching {
        if (hasInterruptedRestore()) {
            throw IOException("存在未完成的备份恢复回滚，已禁止冲突写入，请先完成恢复重试")
        }
        require(HistoryLimits.isSafeId(session.id)) { "Unsafe session id" }
        ensureDirectories()
        val bytes = InterviewHistoryCodec.encodeSession(session).toString(2).toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= HistoryLimits.MAX_SINGLE_SESSION_BYTES) {
            "Session payload exceeds limit (${HistoryLimits.MAX_SINGLE_SESSION_BYTES} bytes)"
        }
        atomicFileWriter(sessionFileFor(session.id), bytes)
    }

    fun deleteSession(sessionId: String): Boolean {
        if (!HistoryLimits.isSafeId(sessionId)) return false
        val target = sessionFileFor(sessionId)
        val tmp = File(sessionsDir, "$sessionId.json.tmp")
        val tmpRemoved = !tmp.exists() || (runCatching { deleteFile(tmp) }.getOrDefault(false) && !tmp.exists())
        val mainRemoved = !target.exists() || (runCatching { deleteFile(target) }.getOrDefault(false) && !target.exists())
        return tmpRemoved && mainRemoved
    }

    /**
     * Failure-safe multi-session commit for backup restore (HIS-09, P1-1).
     * Atomically journals session files together with settings tombstones / pending legacy mock deletes
     * and independent [PendingHistoryCleanupState] so process crashes, write failures, or cleanup failures
     * converge strictly to ALL-OLD or ALL-NEW and NEVER re-delete restored records.
     */
    fun commitMergedSessionsSafely(
        sessionsToWrite: List<InterviewHistorySession>,
        metadataTransition: RestoreMetadataTransition? = null,
    ): Result<Unit> {
        if (hasInterruptedRestore()) {
            return Result.failure(
                IOException("存在未完成的备份恢复日志，已拒绝新的恢复提交以保护原始快照，请先完成恢复重试"),
            )
        }
        val encoded = LinkedHashMap<String, ByteArray>(sessionsToWrite.size)
        for (session in sessionsToWrite) {
            if (!HistoryLimits.isSafeId(session.id)) {
                return Result.failure(IllegalArgumentException("Invalid session id in backup: ${session.id}"))
            }
            val bytes = runCatching {
                InterviewHistoryCodec.encodeSession(session).toString(2).toByteArray(StandardCharsets.UTF_8)
            }.getOrElse { return Result.failure(it) }
            if (bytes.size > HistoryLimits.MAX_SINGLE_SESSION_BYTES) {
                return Result.failure(IllegalArgumentException("Session ${session.id} exceeds size limit"))
            }
            encoded[session.id] = bytes
        }

        val nextSettingsBytes = if (metadataTransition != null && metadataTransition.settingsChanged) {
            InterviewHistoryCodec.encodeSettings(metadataTransition.nextSettings).toByteArray(StandardCharsets.UTF_8)
        } else {
            null
        }
        val prevCleanupBytes = if (metadataTransition != null && metadataTransition.cleanupChanged) {
            InterviewHistoryCodec.encodePendingCleanup(metadataTransition.previousCleanup).toByteArray(StandardCharsets.UTF_8)
        } else {
            null
        }
        val nextCleanupBytes = if (metadataTransition != null && metadataTransition.cleanupChanged) {
            InterviewHistoryCodec.encodePendingCleanup(metadataTransition.nextCleanup).toByteArray(StandardCharsets.UTF_8)
        } else {
            null
        }

        var transactionMarkedActive = false
        val result = runCatching {
            ensureDirectories()
            // Only clean leftover non-active staging directory (active/committed already rejected above).
            if (restoreDir.exists()) {
                check(deleteJournalDirectory()) { "Unable to clear stale restore staging directory" }
            }
            check(restoreDir.mkdirs() || restoreDir.isDirectory) { "Unable to create restore recovery directory" }
            for (sessionId in encoded.keys) {
                val target = sessionFileFor(sessionId)
                val old = if (target.isFile) target.readBytes() else null
                if (old == null) {
                    atomicFileWriter(File(restoreDir, "$sessionId.absent"), ByteArray(0))
                } else {
                    atomicFileWriter(File(restoreDir, "$sessionId.snapshot"), old)
                }
            }
            if (nextSettingsBytes != null) {
                val oldSettingsBytes = if (settingsFile.isFile) settingsFile.readBytes() else null
                if (oldSettingsBytes == null) {
                    atomicFileWriter(File(restoreDir, JOURNAL_SETTINGS_ABSENT), ByteArray(0))
                } else {
                    atomicFileWriter(File(restoreDir, JOURNAL_SETTINGS_SNAPSHOT), oldSettingsBytes)
                }
                atomicFileWriter(File(restoreDir, JOURNAL_SETTINGS_NEXT), nextSettingsBytes)
            }
            if (prevCleanupBytes != null && nextCleanupBytes != null) {
                atomicFileWriter(File(restoreDir, JOURNAL_CLEANUP_SNAPSHOT), prevCleanupBytes)
                atomicFileWriter(File(restoreDir, JOURNAL_CLEANUP_NEXT), nextCleanupBytes)
            }

            // Activate journal ONLY after all snapshots & next states are durably staged.
            atomicFileWriter(restoreActiveMarker, "active".toByteArray(StandardCharsets.UTF_8))
            transactionMarkedActive = true

            // Apply all targets (sessions + settings + independent pending cleanup).
            for ((sessionId, bytes) in encoded) {
                val target = sessionFileFor(sessionId)
                atomicFileWriter(target, bytes)
            }
            if (nextSettingsBytes != null) {
                atomicFileWriter(settingsFile, nextSettingsBytes)
            }
            if (metadataTransition != null && metadataTransition.cleanupChanged) {
                val cleanupOk = runCatching { metadataTransition.writeCleanup(metadataTransition.nextCleanup) }.getOrDefault(false)
                check(cleanupOk) { "无法持久化恢复后的待清理意图，已中止恢复并回滚原有状态" }
            }
        }
        val rollbackCleanupWriter = metadataTransition?.writeCleanup
        if (result.isFailure) {
            if (!transactionMarkedActive) {
                // Failed before writing any live target; best-effort clean staging without harming live data.
                runCatching { deleteJournalDirectory() }
                return result
            }
            // Roll back every journaled target (sessions + settings + pendingCleanup) from the ON-DISK journal.
            return rollbackActiveJournalThenCleanup(
                cause = result.exceptionOrNull(),
                rollbackIncompleteMessage = "备份恢复失败且回滚未完成，原始快照已保留，请先完成恢复重试后再操作",
                cleanupFailedMessage = "备份恢复失败后已回滚原数据，但清理恢复日志失败，请重试恢复清理",
                successMessage = null,
                writeCleanup = rollbackCleanupWriter,
            )
        }

        // Apply succeeded: the restore is ONLY committed once the `committed` marker is durably present.
        val markerError = runCatching {
            atomicFileWriter(restoreCommittedMarker, "committed".toByteArray(StandardCharsets.UTF_8))
        }.exceptionOrNull()
        if (markerError != null && !restoreCommittedMarker.isFile) {
            // NOT committed: never clear snapshots first. Fully & verifiably roll back to the pre-restore state
            // (all-old); if rollback cannot be verified, keep the complete journal (active + every snapshot).
            return rollbackActiveJournalThenCleanup(
                cause = markerError,
                rollbackIncompleteMessage = "备份恢复提交标记写入失败且回滚未完成，原始快照与恢复日志已完整保留，请检查存储后重试恢复",
                cleanupFailedMessage = "备份恢复提交标记写入失败，已完整回滚至恢复前数据，但清理恢复日志失败，请重试恢复清理",
                successMessage = "备份恢复提交标记写入失败，已完整回滚至恢复前数据，原有记录未改变，请稍后重试恢复",
                writeCleanup = rollbackCleanupWriter,
            )
        }

        // Committed (all-new). Cleanup is fail-stop: the `committed` marker is removed LAST and only after
        // `active` and every snapshot are gone, so an interrupted cleanup never loses commit evidence.
        if (!deleteJournalDirectory()) {
            return Result.failure(
                RestoreCommittedCleanupPendingException(
                    "备份已完整写入并已提交，但清理恢复日志未完成（提交标记已保留，不会回滚），请点击重试恢复清理",
                ),
            )
        }
        return Result.success(Unit)
    }

    /**
     * Rolls back an ACTIVE (uncommitted) journal using the snapshots/absent markers persisted on disk,
     * verifies every target (sessions + settings + pendingCleanup), and only then cleans the journal
     * with fail-stop ordering.
     */
    private fun rollbackActiveJournalThenCleanup(
        cause: Throwable?,
        rollbackIncompleteMessage: String,
        cleanupFailedMessage: String,
        successMessage: String?,
        writeCleanup: ((PendingHistoryCleanupState) -> Boolean)?,
    ): Result<Unit> {
        val (verified, rollbackError) = rollbackActiveJournalAndVerify(writeCleanup)
        if (!verified) {
            val failure = IOException(rollbackIncompleteMessage, cause)
            rollbackError?.let(failure::addSuppressed)
            return Result.failure(failure)
        }
        if (!deleteJournalDirectory()) {
            return Result.failure(IOException(cleanupFailedMessage, cause))
        }
        return Result.failure(
            if (successMessage != null) IOException(successMessage, cause) else (cause ?: IOException(rollbackIncompleteMessage)),
        )
    }

    private fun journalEntries(): List<File> = restoreDir.listFiles().orEmpty().filter { file ->
        file.isFile &&
            file.name !in METADATA_JOURNAL_FILES &&
            (file.name.endsWith(JOURNAL_SNAPSHOT_SUFFIX) || file.name.endsWith(JOURNAL_ABSENT_SUFFIX)) &&
            HistoryLimits.isSafeId(file.name.substringBeforeLast('.'))
    }

    /** Restores every journaled target (sessions + settings + pendingCleanup) and verifies. Never deletes journal files. */
    private fun rollbackActiveJournalAndVerify(
        writeCleanup: ((PendingHistoryCleanupState) -> Boolean)?,
    ): Pair<Boolean, Throwable?> {
        val entries = journalEntries()
        var rollbackError: Throwable? = null
        for (entry in entries) {
            val sessionId = entry.name.substringBeforeLast('.')
            val target = sessionFileFor(sessionId)
            val step = runCatching {
                if (entry.name.endsWith(JOURNAL_ABSENT_SUFFIX)) {
                    if (target.exists()) {
                        check(deleteFile(target) && !target.exists()) { "无法移除未提交的新场次 ${target.name}" }
                    }
                } else {
                    atomicFileWriter(target, entry.readBytes())
                }
            }
            if (step.isFailure && rollbackError == null) rollbackError = step.exceptionOrNull()
        }

        val settingsSnap = File(restoreDir, JOURNAL_SETTINGS_SNAPSHOT)
        val settingsAbsent = File(restoreDir, JOURNAL_SETTINGS_ABSENT)
        if (settingsSnap.isFile) {
            val step = runCatching { atomicFileWriter(settingsFile, settingsSnap.readBytes()) }
            if (step.isFailure && rollbackError == null) rollbackError = step.exceptionOrNull()
        } else if (settingsAbsent.isFile) {
            val step = runCatching {
                if (settingsFile.exists()) {
                    check(deleteFile(settingsFile) && !settingsFile.exists()) { "无法移除未提交的设置文件" }
                }
            }
            if (step.isFailure && rollbackError == null) rollbackError = step.exceptionOrNull()
        }

        val cleanupSnap = File(restoreDir, JOURNAL_CLEANUP_SNAPSHOT)
        var cleanupVerified = true
        if (cleanupSnap.isFile) {
            val step = runCatching {
                val decoded = InterviewHistoryCodec.decodePendingCleanup(cleanupSnap.readText(StandardCharsets.UTF_8))
                val writer = writeCleanup ?: throw IOException("缺少待清理意图回滚写入器")
                check(writer(decoded)) { "回滚待清理意图失败" }
            }
            if (step.isFailure) {
                cleanupVerified = false
                if (rollbackError == null) rollbackError = step.exceptionOrNull()
            }
        }

        val sessionsVerified = entries.all { entry ->
            val target = sessionFileFor(entry.name.substringBeforeLast('.'))
            if (entry.name.endsWith(JOURNAL_ABSENT_SUFFIX)) {
                !target.exists()
            } else {
                runCatching { target.isFile && target.readBytes().contentEquals(entry.readBytes()) }.getOrDefault(false)
            }
        }
        val settingsVerified = when {
            settingsSnap.isFile -> runCatching {
                settingsFile.isFile && settingsFile.readBytes().contentEquals(settingsSnap.readBytes())
            }.getOrDefault(false)
            settingsAbsent.isFile -> !settingsFile.exists()
            else -> true
        }
        return (sessionsVerified && settingsVerified && cleanupVerified) to rollbackError
    }

    /**
     * Ensures committed metadata (`settings_v1.json` & independent `PendingHistoryCleanupState`)
     * matches the committed transaction before deleting journal files.
     */
    private fun finalizeCommittedMetadata(
        writeCleanup: ((PendingHistoryCleanupState) -> Boolean)?,
    ): Pair<Boolean, Throwable?> {
        var error: Throwable? = null
        val settingsNext = File(restoreDir, JOURNAL_SETTINGS_NEXT)
        var settingsOk = true
        if (settingsNext.isFile) {
            val step = runCatching {
                val expected = settingsNext.readBytes()
                if (!settingsFile.isFile || !settingsFile.readBytes().contentEquals(expected)) {
                    atomicFileWriter(settingsFile, expected)
                }
                check(settingsFile.isFile && settingsFile.readBytes().contentEquals(expected)) {
                    "已提交的恢复设置文件校验失败"
                }
            }
            if (step.isFailure) {
                settingsOk = false
                error = step.exceptionOrNull()
            }
        }

        val cleanupNext = File(restoreDir, JOURNAL_CLEANUP_NEXT)
        var cleanupOk = true
        if (cleanupNext.isFile) {
            val step = runCatching {
                val decoded = InterviewHistoryCodec.decodePendingCleanup(cleanupNext.readText(StandardCharsets.UTF_8))
                val writer = writeCleanup ?: throw IOException("缺少已提交待清理意图写入器")
                check(writer(decoded)) { "同步已提交的待清理意图失败" }
            }
            if (step.isFailure) {
                cleanupOk = false
                if (error == null) error = step.exceptionOrNull()
            }
        }
        return (settingsOk && cleanupOk) to error
    }

    /**
     * Recovers an interrupted backup restore journal without ever destroying snapshots before
     * verifying target restoration, and explicitly reports cleanup failures (P1-1).
     */
    fun recoverInterruptedRestoreResult(
        writeCleanup: ((PendingHistoryCleanupState) -> Boolean)? = null,
    ): RestoreRecoveryResult {
        if (!restoreDir.exists()) {
            return RestoreRecoveryResult(pending = false, recovered = true)
        }
        if (!restoreActiveMarker.isFile && !restoreCommittedMarker.isFile) {
            // Unactivated staging directory only; clean up safely.
            val cleaned = deleteJournalDirectory()
            return if (cleaned) {
                RestoreRecoveryResult(pending = false, recovered = true)
            } else {
                RestoreRecoveryResult(
                    pending = true,
                    recovered = true,
                    cleanupFailed = true,
                    errorMessage = "清理未激活的恢复临时目录失败，请重试清理",
                )
            }
        }

        // Committed restore whose cleanup was interrupted: NEVER roll back; ensure committed metadata
        // (settings + pendingCleanup) is durably synchronized, then finish FAIL-STOP journal cleanup.
        if (restoreCommittedMarker.isFile) {
            val (metaOk, metaError) = finalizeCommittedMetadata(writeCleanup)
            if (!metaOk) {
                return RestoreRecoveryResult(
                    pending = true,
                    recovered = false,
                    cleanupFailed = false,
                    errorMessage = "备份已提交，但同步恢复设置或待清理意图失败，请重试恢复：${metaError?.message ?: "存储错误"}",
                )
            }
            val cleaned = deleteJournalDirectory()
            return if (cleaned) {
                RestoreRecoveryResult(pending = false, recovered = true)
            } else {
                RestoreRecoveryResult(
                    pending = true,
                    recovered = true,
                    cleanupFailed = true,
                    errorMessage = "备份已提交，但清理恢复日志失败，请重试恢复清理",
                )
            }
        }

        // Active (uncommitted) restore journal: restore every target from its snapshot / absent marker.
        // Stray `.tmp` leftovers are ignored for verification and removed during cleanup.
        val (allVerified, rollbackError) = rollbackActiveJournalAndVerify(writeCleanup)

        if (!allVerified) {
            // Keep ALL snapshots & active marker completely untouched for future retry!
            return RestoreRecoveryResult(
                pending = true,
                recovered = false,
                cleanupFailed = false,
                errorMessage = "备份恢复回滚尚未完成，原始快照已保留，请检查存储后重试恢复：${rollbackError?.message ?: "文件校验未通过"}",
            )
        }

        // All targets verified back to original state; now remove journal directory using checked deletes.
        val cleaned = deleteJournalDirectory()
        return if (cleaned) {
            RestoreRecoveryResult(pending = false, recovered = true)
        } else {
            RestoreRecoveryResult(
                pending = true,
                recovered = true,
                cleanupFailed = true,
                errorMessage = "原始历史数据已回滚恢复，但清理恢复日志失败，请重试恢复清理",
            )
        }
    }

    /**
     * FAIL-STOP journal cleanup: stops at the first failed delete so a later (more authoritative) marker is
     * NEVER removed after an earlier step failed.
     * - Committed cleanup: `active` first (rollback can never trigger), then snapshots/leftovers, `committed` LAST.
     * - Rollback / staging cleanup (only after verified rollback): snapshots/leftovers first, `active` LAST, so a
     *   partially cleaned journal keeps `active` and stays fully re-verifiable.
     */
    private fun deleteJournalDirectory(): Boolean {
        if (!restoreDir.exists()) return true
        val children = restoreDir.listFiles().orEmpty().toList()
        val activeMarkers = children.filter { it.name == RESTORE_ACTIVE_MARKER }
        val committedMarkers = children.filter { it.name == RESTORE_COMMITTED_MARKER }
        val others = children.filter { it.name != RESTORE_ACTIVE_MARKER && it.name != RESTORE_COMMITTED_MARKER }
        val ordered = if (committedMarkers.isNotEmpty()) {
            activeMarkers + others + committedMarkers
        } else {
            others + activeMarkers
        }
        for (child in ordered) {
            if (!child.exists()) continue
            val removed = runCatching { deleteFile(child) }.getOrDefault(false) && !child.exists()
            if (!removed) return false
        }
        if (restoreDir.exists()) {
            val dirRemoved = runCatching { deleteFile(restoreDir) }.getOrDefault(false) && !restoreDir.exists()
            if (!dirRemoved) return false
        }
        return !restoreActiveMarker.isFile && !restoreCommittedMarker.isFile
    }

    private fun ensureDirectories() {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            throw IOException("Unable to create interview history storage directory")
        }
        if (!sessionsDir.exists() && !sessionsDir.mkdirs()) {
            throw IOException("Unable to create interview history sessions directory")
        }
    }

    companion object {
        const val STORAGE_DIR: String = "interview_history"
        const val SESSIONS_SUBDIR: String = "sessions"
        const val SETTINGS_FILE: String = "settings_v1.json"
        const val RESTORE_JOURNAL_DIR: String = "restore_in_progress"
        const val RESTORE_ACTIVE_MARKER: String = "active"
        const val RESTORE_COMMITTED_MARKER: String = "committed"
        const val JOURNAL_SNAPSHOT_SUFFIX: String = ".snapshot"
        const val JOURNAL_ABSENT_SUFFIX: String = ".absent"
        const val JOURNAL_SETTINGS_SNAPSHOT: String = "meta.settings.snapshot"
        const val JOURNAL_SETTINGS_ABSENT: String = "meta.settings.absent"
        const val JOURNAL_SETTINGS_NEXT: String = "meta.settings.next"
        const val JOURNAL_CLEANUP_SNAPSHOT: String = "meta.cleanup.snapshot"
        const val JOURNAL_CLEANUP_NEXT: String = "meta.cleanup.next"
        private val METADATA_JOURNAL_FILES: Set<String> = setOf(
            JOURNAL_SETTINGS_SNAPSHOT,
            JOURNAL_SETTINGS_ABSENT,
            JOURNAL_SETTINGS_NEXT,
            JOURNAL_CLEANUP_SNAPSHOT,
            JOURNAL_CLEANUP_NEXT,
        )

        fun defaultAtomicWrite(target: File, bytes: ByteArray) {
            val parent = target.parentFile ?: throw IOException("Target has no parent directory")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Unable to create directory ${parent.absolutePath}")
            }
            val temp = File(parent, "${target.name}.tmp")
            try {
                FileOutputStream(temp).use { output ->
                    output.write(bytes)
                    output.flush()
                    output.fd.sync()
                }
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } catch (error: Exception) {
                runCatching { if (temp.exists()) temp.delete() }
                throw error
            }
        }
    }
}

/**
 * Full-text search across interview history sessions (HIS-07).
 * Supports multi-term case-insensitive queries across metadata, questions, AI suggestions,
 * candidate actual answers, authorized transcript timeline, and AI reviews.
 */
internal object InterviewHistorySearch {
    fun search(
        sessions: List<InterviewHistorySession>,
        query: String,
        kindFilter: InterviewSessionKind? = null,
    ): List<HistorySearchMatch> {
        val filtered = if (kindFilter == null) sessions else sessions.filter { it.kind == kindFilter }
        val tokens = query.trim()
            .split(Regex("\\s+"))
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()

        if (tokens.isEmpty()) {
            return filtered.map { HistorySearchMatch(it, matchCount = 0, matchedFields = emptySet(), snippet = "") }
        }

        val matches = ArrayList<HistorySearchMatch>()
        for (session in filtered) {
            val fieldTexts = collectSearchableSegments(session)
            val combinedLower = fieldTexts.joinToString("\n") { it.second }.lowercase()
            if (!tokens.all { token -> combinedLower.contains(token.lowercase()) }) {
                continue
            }

            val matchedFields = LinkedHashSet<HistorySearchField>()
            var totalHits = 0
            var firstSnippet = ""

            for ((field, text) in fieldTexts) {
                if (text.isBlank()) continue
                val lower = text.lowercase()
                var fieldMatched = false
                for (token in tokens) {
                    val tokenLower = token.lowercase()
                    var idx = lower.indexOf(tokenLower)
                    while (idx >= 0) {
                        fieldMatched = true
                        totalHits++
                        if (firstSnippet.isEmpty()) {
                            firstSnippet = buildSnippet(text, idx, token.length)
                        }
                        idx = lower.indexOf(tokenLower, idx + tokenLower.length.coerceAtLeast(1))
                    }
                }
                if (fieldMatched) matchedFields.add(field)
            }

            matches.add(
                HistorySearchMatch(
                    session = session,
                    matchCount = totalHits.coerceAtLeast(1),
                    matchedFields = matchedFields,
                    snippet = firstSnippet,
                ),
            )
        }
        return matches.sortedWith(
            compareByDescending<HistorySearchMatch> { it.matchCount }
                .thenByDescending { it.session.updatedAtEpochMs },
        )
    }

    private fun collectSearchableSegments(session: InterviewHistorySession): List<Pair<HistorySearchField, String>> = buildList {
        listOf(session.company, session.position, session.round, session.resumeName, session.jdExcerpt)
            .filter(String::isNotBlank)
            .forEach { add(HistorySearchField.METADATA to it) }

        session.turns.forEach { turn ->
            if (turn.question.isNotBlank()) add(HistorySearchField.QUESTION to turn.question)
            if (turn.rawQuestion.isNotBlank()) add(HistorySearchField.QUESTION to turn.rawQuestion)
            if (turn.questionTranslation.isNotBlank()) add(HistorySearchField.QUESTION to turn.questionTranslation)
            if (turn.aiSuggestedAnswer.isNotBlank()) add(HistorySearchField.AI_SUGGESTION to turn.aiSuggestedAnswer)
            if (turn.aiSuggestedAnswerChinese.isNotBlank()) add(HistorySearchField.AI_SUGGESTION to turn.aiSuggestedAnswerChinese)
            if (turn.candidateActualAnswer.isNotBlank()) add(HistorySearchField.CANDIDATE_ANSWER to turn.candidateActualAnswer)
        }

        session.transcriptTimeline.forEach { entry ->
            if (entry.correctedText.isNotBlank()) add(HistorySearchField.TRANSCRIPT to entry.correctedText)
            if (entry.rawText.isNotBlank() && entry.rawText != entry.correctedText) {
                add(HistorySearchField.TRANSCRIPT to entry.rawText)
            }
        }

        session.aiReview?.let { review ->
            if (review.overallSummary.isNotBlank()) add(HistorySearchField.AI_REVIEW to review.overallSummary)
            if (review.evidenceNotice.isNotBlank()) add(HistorySearchField.AI_REVIEW to review.evidenceNotice)
            review.strengths.forEach { add(HistorySearchField.AI_REVIEW to it) }
            review.gapsAndRisks.forEach { add(HistorySearchField.AI_REVIEW to it) }
            review.actionItems.forEach { add(HistorySearchField.AI_REVIEW to it) }
            review.questionReviews.forEach { item ->
                if (item.assessment.isNotBlank()) add(HistorySearchField.AI_REVIEW to item.assessment)
                item.improvementSuggestions.forEach { add(HistorySearchField.AI_REVIEW to it) }
                item.followUpRecommendations.forEach { add(HistorySearchField.AI_REVIEW to it) }
            }
        }
    }

    private fun buildSnippet(text: String, matchIndex: Int, matchLength: Int): String {
        val clean = text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        if (clean.length <= 120) return clean
        val safeIdx = matchIndex.coerceIn(0, (clean.length - 1).coerceAtLeast(0))
        val start = (safeIdx - 32).coerceAtLeast(0)
        val end = (safeIdx + matchLength + 64).coerceAtMost(clean.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < clean.length) "…" else ""
        return "$prefix${clean.substring(start, end)}$suffix"
    }
}

/**
 * Cross-device restorable backup codec with bounded size checks, schema & SHA-256 verification,
 * explicit plaintext privacy disclosure, and deterministic idempotent merge (HIS-09).
 */
internal object InterviewHistoryBackupCodec {
    private const val PRIVACY_NOTICE_TEXT =
        "Plaintext interview history backup. Contains questions, AI suggestions, candidate answers, " +
            "AI reviews, and authorized transcripts. Does NOT include API keys, ADB keys, or voiceprints."

    fun readBoundedBytes(input: InputStream, maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES): Result<ByteArray> = runCatching {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= maxBytes) {
                "Backup file exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB)"
            }
            out.write(buffer, 0, read)
        }
        val bytes = out.toByteArray()
        require(bytes.isNotEmpty()) { "Backup file is empty" }
        bytes
    }

    /**
     * Serializes a restorable backup bundle and strictly enforces the exact same UTF-8 byte ceiling
     * ([maxBytes], default 16 MiB) and session cap ([HistoryLimits.MAX_SESSIONS]) as [readBoundedBytes]
     * and [previewRestore]. NEVER silently truncates sessions or emits an unrestorable oversized backup.
     */
    fun exportBackupBytes(
        sessions: List<InterviewHistorySession>,
        appVersion: String = BuildConfig.VERSION_NAME,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
    ): Result<ByteArray> = runCatching {
        require(sessions.size <= HistoryLimits.MAX_SESSIONS) {
            "Backup contains too many sessions (${sessions.size} > max ${HistoryLimits.MAX_SESSIONS})"
        }
        val sorted = sessions.sortedByDescending { it.updatedAtEpochMs }
        val sessionsArray = JSONArray().apply {
            sorted.forEach { put(InterviewHistoryCodec.encodeSession(it)) }
        }
        val checksum = sha256Hex(sessionsArray.toString())
        val bundle = JSONObject().apply {
            put("format", HistoryLimits.BACKUP_BUNDLE_FORMAT)
            put("schemaVersion", HistoryLimits.SCHEMA_VERSION)
            put("appVersion", appVersion)
            put("exportedAtEpochMs", exportedAtEpochMs)
            put("includesCredentials", false)
            put("privacyNotice", PRIVACY_NOTICE_TEXT)
            put("sessionCount", sorted.size)
            put("sha256", checksum)
            put("sessions", sessionsArray)
        }
        val prettyBytes = bundle.toString(2).toByteArray(StandardCharsets.UTF_8)
        val finalBytes = if (prettyBytes.size <= maxBytes) {
            prettyBytes
        } else {
            // Switch to compact JSON without losing any data before failing the hard UTF-8 byte cap.
            bundle.toString().toByteArray(StandardCharsets.UTF_8)
        }
        require(finalBytes.size <= maxBytes) {
            "Backup exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB / $maxBytes UTF-8 bytes; actual ${finalBytes.size} bytes)"
        }
        finalBytes
    }

    fun exportBackupJson(
        sessions: List<InterviewHistorySession>,
        appVersion: String = BuildConfig.VERSION_NAME,
        exportedAtEpochMs: Long = System.currentTimeMillis(),
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
    ): String = String(
        exportBackupBytes(sessions, appVersion, exportedAtEpochMs, maxBytes).getOrThrow(),
        StandardCharsets.UTF_8,
    )

    fun previewRestore(
        rawBytes: ByteArray,
        existingSessions: List<InterviewHistorySession>,
        maxBytes: Int = HistoryLimits.MAX_BACKUP_BYTES,
        retentionPolicy: HistoryRetentionPolicy = HistoryRetentionPolicy.FOREVER,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Result<HistoryBackupPreview> {
        if (rawBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Backup file is empty"))
        }
        if (rawBytes.size > maxBytes) {
            return Result.failure(
                IllegalArgumentException("Backup file exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB / $maxBytes UTF-8 bytes)"),
            )
        }

        val rawText = try {
            String(rawBytes, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Backup file is not valid UTF-8 text"))
        }

        val root = try {
            JSONObject(rawText)
        } catch (e: JSONException) {
            return Result.failure(IllegalArgumentException("Invalid backup JSON format"))
        }

        val format = root.optString("format", "")
        if (format != HistoryLimits.BACKUP_BUNDLE_FORMAT) {
            return Result.failure(IllegalArgumentException("Unsupported backup format: ${format.ifBlank { "missing" }}"))
        }

        val schemaVersion = root.optInt("schemaVersion", -1)
        if (schemaVersion != HistoryLimits.SCHEMA_VERSION) {
            return Result.failure(IllegalArgumentException("Unsupported backup schemaVersion: $schemaVersion"))
        }

        val sessionsArray = root.optJSONArray("sessions")
            ?: return Result.failure(IllegalArgumentException("Backup file is missing 'sessions' array"))
        if (sessionsArray.length() > HistoryLimits.MAX_SESSIONS) {
            return Result.failure(IllegalArgumentException("Backup contains too many sessions (max ${HistoryLimits.MAX_SESSIONS})"))
        }

        val expectedSha = root.optString("sha256", "").trim()
        if (!expectedSha.matches(Regex("[0-9a-fA-F]{64}"))) {
            return Result.failure(IllegalArgumentException("Backup is missing a valid sha256 checksum"))
        }
        val actualSha = sha256Hex(sessionsArray.toString())
        if (!expectedSha.equals(actualSha, ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Backup integrity check failed (checksum mismatch)"))
        }

        val incoming = ArrayList<InterviewHistorySession>(sessionsArray.length())
        val seenIds = HashSet<String>()
        val warnings = ArrayList<String>()
        for (i in 0 until sessionsArray.length()) {
            val item = sessionsArray.optJSONObject(i)
                ?: return Result.failure(IllegalArgumentException("Backup session at index $i is malformed"))
            val decoded = runCatching { InterviewHistoryCodec.decodeSession(item) }
                .getOrElse { error ->
                    return Result.failure(IllegalArgumentException("Invalid session at index $i: ${error.message}"))
                }
            if (!seenIds.add(decoded.id)) {
                warnings.add("Duplicate session id '${decoded.id}' in backup was deduplicated.")
                continue
            }
            incoming.add(decoded)
        }

        val existingById = existingSessions.associateBy { it.id }
        val resultById = existingById.toMutableMap()
        val restoredIds = LinkedHashSet<String>()
        val retentionCutoff = retentionPolicy.cutoffEpochMs(nowEpochMs)
        var addedCount = 0
        var mergedCount = 0
        var unchangedCount = 0
        var skippedExpiredCount = 0

        for (candidate in incoming) {
            val existing = existingById[candidate.id]
            if (existing == null) {
                if (retentionCutoff != null && candidate.updatedAtEpochMs < retentionCutoff) {
                    skippedExpiredCount++
                    warnings.add("Skipped expired session '${candidate.id}' under ${retentionPolicy.wireValue} retention policy.")
                    continue
                }
                if (resultById.size >= HistoryLimits.MAX_SESSIONS) {
                    warnings.add("Session limit (${HistoryLimits.MAX_SESSIONS}) reached; skipped '${candidate.id}'.")
                    continue
                }
                resultById[candidate.id] = candidate
                restoredIds.add(candidate.id)
                addedCount++
            } else {
                val merged = mergeSessionIdempotently(existing, candidate)
                if (retentionCutoff != null && merged.updatedAtEpochMs < retentionCutoff) {
                    skippedExpiredCount++
                    warnings.add("Skipped expired session '${candidate.id}' under ${retentionPolicy.wireValue} retention policy.")
                    continue
                }
                if (merged == existing) {
                    unchangedCount++
                } else {
                    resultById[candidate.id] = merged
                    restoredIds.add(candidate.id)
                    mergedCount++
                }
            }
        }

        return Result.success(
            HistoryBackupPreview(
                sourceAppVersion = root.optString("appVersion", "").trim().ifBlank { "unknown" },
                exportedAtEpochMs = root.optLong("exportedAtEpochMs", 0L).coerceAtLeast(0L),
                incomingCount = incoming.size,
                addedCount = addedCount,
                mergedCount = mergedCount,
                unchangedCount = unchangedCount,
                warnings = warnings,
                mergedSessions = resultById.values.sortedByDescending { it.updatedAtEpochMs },
                restoredSessionIds = restoredIds,
                skippedExpiredCount = skippedExpiredCount,
            ),
        )
    }

    /**
     * Deterministic, idempotent merge of two snapshots of the same session id.
     * Calling merge(merge(a, b), b) == merge(a, b).
     */
    internal fun mergeSessionIdempotently(
        existing: InterviewHistorySession,
        incoming: InterviewHistorySession,
    ): InterviewHistorySession {
        val preferIncomingMeta = incoming.updatedAtEpochMs > existing.updatedAtEpochMs
        val company = pickText(existing.company, incoming.company, preferIncomingMeta)
        val position = pickText(existing.position, incoming.position, preferIncomingMeta)
        val round = pickText(existing.round, incoming.round, preferIncomingMeta)
        val resumeName = pickText(existing.resumeName, incoming.resumeName, preferIncomingMeta)
        val jdExcerpt = pickText(existing.jdExcerpt, incoming.jdExcerpt, preferIncomingMeta)

        // Merge turns idempotently by turn.id preserving recorded candidate actual answers.
        val turnsById = LinkedHashMap<String, HistoryTurnRecord>()
        existing.turns.forEach { turnsById[it.id] = it }
        incoming.turns.forEach { inc ->
            val cur = turnsById[inc.id]
            turnsById[inc.id] = if (cur == null) inc else mergeTurn(cur, inc)
        }
        val mergedTurns = turnsById.values
            .sortedBy { it.timestampEpochMs }
            .take(HistoryLimits.MAX_TURNS_PER_SESSION)

        // Merge transcript timeline idempotently by entry.id.
        val timelineById = LinkedHashMap<String, HistoryTranscriptEntry>()
        existing.transcriptTimeline.forEach { timelineById[it.id] = it }
        incoming.transcriptTimeline.forEach { inc ->
            timelineById.putIfAbsent(inc.id, inc)
        }
        val mergedTimeline = timelineById.values
            .sortedBy { it.timestampEpochMs }
            .take(HistoryLimits.MAX_TIMELINE_ENTRIES_PER_SESSION)

        val mergedLanguage = if (preferIncomingMeta && incoming.language.isNotBlank()) incoming.language else existing.language
        val mergedTranscriptAuthorized = existing.transcriptAuthorized || incoming.transcriptAuthorized
        val mergedStartedAt = minOf(existing.startedAtEpochMs, incoming.startedAtEpochMs)
        val mergedEndedAt = listOfNotNull(existing.endedAtEpochMs, incoming.endedAtEpochMs)
            .maxOrNull()
            ?.coerceAtLeast(mergedStartedAt)
        val candidateMerged = existing.copy(
            company = company,
            position = position,
            round = round,
            language = mergedLanguage,
            startedAtEpochMs = mergedStartedAt,
            updatedAtEpochMs = maxOf(
                maxOf(existing.updatedAtEpochMs, incoming.updatedAtEpochMs),
                mergedEndedAt ?: 0L,
            ),
            endedAtEpochMs = mergedEndedAt,
            transcriptAuthorized = mergedTranscriptAuthorized,
            resumeName = resumeName,
            jdExcerpt = jdExcerpt,
            sourceMockSessionId = existing.sourceMockSessionId.ifBlank { incoming.sourceMockSessionId },
            turns = mergedTurns,
            transcriptTimeline = mergedTimeline,
            aiReview = null,
        )

        val newestAnswerEditAt = mergedTurns.mapNotNull { it.candidateAnswerUpdatedAtEpochMs }.maxOrNull() ?: 0L
        val reviewSource = when {
            existing.aiReview == null && incoming.aiReview == null -> null
            existing.aiReview == null -> incoming
            incoming.aiReview == null -> existing
            incoming.aiReview.generatedAtEpochMs > existing.aiReview.generatedAtEpochMs -> incoming
            else -> existing
        }
        val mergedReview = reviewSource?.aiReview?.takeIf { review ->
            reviewInputsMatchSource(reviewSource, candidateMerged) &&
                review.generatedAtEpochMs >= newestAnswerEditAt &&
                review.questionReviews.map { it.turnId }.toSet() == mergedTurns.map { it.id }.toSet() &&
                review.questionReviews.all { item ->
                    val turn = mergedTurns.firstOrNull { it.id == item.turnId }
                    turn != null && (item.evidenceStatus == AnswerEvidenceStatus.RECORDED) == turn.hasCandidateAnswerEvidence
                }
        }

        return candidateMerged.copy(aiReview = mergedReview)
    }

    /**
     * Verifies that EVERY field entering [buildSessionReviewPrompt] in [merged] exactly matches
     * [source] (kind, company, position, round, language, jdExcerpt, per-turn id/question/aiSuggestedAnswer/
     * candidateActualAnswer/candidateAnswerSource, and authorized transcript timeline prompt slice)
     * so content conflicts NEVER reuse a stale [SessionAiReview].
     */
    private fun reviewInputsMatchSource(
        source: InterviewHistorySession,
        merged: InterviewHistorySession,
    ): Boolean {
        if (source.kind != merged.kind) return false
        if (source.company != merged.company) return false
        if (source.position != merged.position) return false
        if (source.round != merged.round) return false
        if (source.language != merged.language) return false
        if (source.jdExcerpt != merged.jdExcerpt) return false
        if (source.turns.size != merged.turns.size) return false
        for (i in source.turns.indices) {
            val a = source.turns[i]
            val b = merged.turns[i]
            if (a.id != b.id ||
                a.question != b.question ||
                a.aiSuggestedAnswer != b.aiSuggestedAnswer ||
                a.candidateActualAnswer != b.candidateActualAnswer ||
                a.candidateAnswerSource != b.candidateAnswerSource
            ) {
                return false
            }
        }
        val sourceTimelineInput = if (source.transcriptAuthorized) {
            source.transcriptTimeline.takeLast(60).map { Triple(it.source, it.speaker, it.correctedText.take(300)) }
        } else {
            emptyList()
        }
        val mergedTimelineInput = if (merged.transcriptAuthorized) {
            merged.transcriptTimeline.takeLast(60).map { Triple(it.source, it.speaker, it.correctedText.take(300)) }
        } else {
            emptyList()
        }
        return sourceTimelineInput == mergedTimelineInput
    }

    private fun mergeTurn(existing: HistoryTurnRecord, incoming: HistoryTurnRecord): HistoryTurnRecord {
        val preferIncomingAnswer = when {
            !existing.hasCandidateAnswerEvidence && existing.candidateAnswerUpdatedAtEpochMs != null && incoming.hasCandidateAnswerEvidence -> false
            !incoming.hasCandidateAnswerEvidence && incoming.candidateAnswerUpdatedAtEpochMs != null && existing.hasCandidateAnswerEvidence -> true
            (incoming.candidateAnswerUpdatedAtEpochMs ?: 0L) > (existing.candidateAnswerUpdatedAtEpochMs ?: 0L) -> true
            (existing.candidateAnswerUpdatedAtEpochMs ?: 0L) > (incoming.candidateAnswerUpdatedAtEpochMs ?: 0L) -> false
            !existing.hasCandidateAnswerEvidence && incoming.hasCandidateAnswerEvidence -> true
            existing.hasCandidateAnswerEvidence && !incoming.hasCandidateAnswerEvidence -> false
            else -> false
        }
        val winner = if (preferIncomingAnswer) incoming else existing
        val fallback = if (preferIncomingAnswer) existing else incoming
        return existing.copy(
            rawQuestion = existing.rawQuestion.ifBlank { incoming.rawQuestion },
            questionTranslation = existing.questionTranslation.ifBlank { incoming.questionTranslation },
            aiSuggestedAnswer = existing.aiSuggestedAnswer.ifBlank { incoming.aiSuggestedAnswer },
            aiSuggestedAnswerChinese = existing.aiSuggestedAnswerChinese.ifBlank { incoming.aiSuggestedAnswerChinese },
            answerLanguage = existing.answerLanguage.ifBlank { incoming.answerLanguage },
            englishSpokenStyle = existing.englishSpokenStyle.ifBlank { incoming.englishSpokenStyle },
            candidateActualAnswer = winner.candidateActualAnswer,
            candidateAnswerSource = winner.candidateAnswerSource,
            candidateAnswerUpdatedAtEpochMs = winner.candidateAnswerUpdatedAtEpochMs,
            mockAnswerDigest = winner.mockAnswerDigest ?: fallback.mockAnswerDigest,
        )
    }

    private fun pickText(existing: String, incoming: String, preferIncoming: Boolean): String = when {
        existing.isBlank() -> incoming
        incoming.isBlank() -> existing
        preferIncoming -> incoming
        else -> existing
    }

    internal fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
