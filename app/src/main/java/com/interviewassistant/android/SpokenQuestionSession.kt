package com.interviewassistant.android

/** LIVE-10 four visible phases, shared by the overlay, live screen and tests. */
internal enum class OralQuestionStatus { LISTENING, NEEDS_DETAIL, ANSWERING, COMPLETED, FAILED, SUPERSEDED, SKIPPED }
// LIVE-14: a SKIPPED record (model semantic fallback judged non-question) must never act as an
// inherited context for later follow-ups, while it stays available in session diagnostics/review.

internal data class OralTimingPolicy(
    val comparisonWaitMs: Long = 5_000L,
    val conditionWaitMs: Long = 4_500L,
    val listWaitMs: Long = 4_500L,
    val fragmentWaitMs: Long = 3_200L,
    val fragmentMergeWindowMs: Long = 6_000L,
    val duplicateWindowMs: Long = 120_000L,
) {
    fun waitFor(missing: Set<OralMissing>): Long = when {
        OralMissing.COMPARISON_TARGET in missing -> comparisonWaitMs
        OralMissing.CONDITION in missing -> conditionWaitMs
        OralMissing.LIST_ITEM in missing -> listWaitMs
        else -> fragmentWaitMs
    }
}

internal enum class OralRequestKind { ANSWER, QUESTION_TRANSLATION, ANSWER_TRANSLATION }
internal enum class OralRequestStatus { PENDING, COMPLETED, FAILED, STALE, CANCELLED, SKIPPED }

internal data class OralUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val totalTokens: Int = inputTokens + outputTokens,
)

internal data class OralRequestRecord(
    val id: Long,
    val questionId: Long,
    val revision: Int,
    val kind: OralRequestKind,
    val startedAtMs: Long,
    val promptChars: Int,
    var status: OralRequestStatus = OralRequestStatus.PENDING,
    var elapsedMs: Long = 0L,
    var completionChars: Int = 0,
    var usage: OralUsage? = null,
    var error: String = "",
)

internal data class OralRevisionSnapshot(
    val revision: Int,
    val rawText: String,
    val displayText: String,
    val answer: String,
    val answerChinese: String,
    val questionTranslation: String,
)

internal data class OralQuestionRecord(
    val id: Long,
    val revision: Int,
    val rawText: String,
    val displayText: String,
    var frame: SpokenQuestionFrame,
    var status: OralQuestionStatus,
    val parentId: Long? = null,
    val isFollowUp: Boolean = false,
    var inheritedContext: String = "",
    val createdAtMs: Long = 0L,
    var updatedAtMs: Long = 0L,
    var answer: String = "",
    var answerChinese: String = "",
    var questionTranslation: String = "",
    var answerError: String = "",
    var needsDetail: String = "",
    val revisions: MutableList<OralRevisionSnapshot> = mutableListOf(),
    val requests: MutableList<OralRequestRecord> = mutableListOf(),
) {
    val requestCount: Int get() = requests.count { it.kind == OralRequestKind.ANSWER }
    val totalElapsedMs: Long get() = requests.sumOf { it.elapsedMs }
    val totalTokens: Int get() = requests.sumOf { it.usage?.totalTokens ?: 0 }
}

internal sealed interface OralSessionAction {
    data class Submit(val record: OralQuestionRecord, val followUp: Boolean = false) : OralSessionAction
    data class Update(val record: OralQuestionRecord, val previousRevision: Int) : OralSessionAction
    data class Reanswer(val record: OralQuestionRecord) : OralSessionAction
    data class Duplicate(val record: OralQuestionRecord) : OralSessionAction
    data class NeedsDetail(
        val record: OralQuestionRecord,
        val missing: Set<OralMissing>,
        val detail: String,
    ) : OralSessionAction
    data class Wait(val record: OralQuestionRecord, val missing: Set<OralMissing>, val deadlineMs: Long) : OralSessionAction
    data class Ignore(val rawText: String, val reason: String) : OralSessionAction
}

/**
 * Per-interview question/revision state machine (LIVE-04..07).
 * Every accepted question has a stable id; corrections/supplements bump its revision, related
 * follow-ups get a new id with a parent reference, and delayed requests can only update the
 * exact active question revision that issued them.
 */
internal data class OralHistoryItem(
    val id: Long,
    val revision: Int,
    val question: String,
    val rawText: String,
    val questionTranslation: String,
    val answer: String,
    val answerChinese: String,
    val status: OralQuestionStatus,
    val needsDetail: String,
    val requestCount: Int,
    val elapsedMs: Long,
    val totalTokens: Int,
    val inheritedContext: String,
    val revisions: List<OralRevisionSnapshot> = emptyList(),
)

internal fun OralQuestionRecord.toHistoryItem(): OralHistoryItem = OralHistoryItem(
    id = id,
    revision = revision,
    question = displayText,
    rawText = rawText,
    questionTranslation = questionTranslation,
    answer = answer,
    answerChinese = answerChinese,
    status = status,
    needsDetail = needsDetail,
    requestCount = requestCount,
    elapsedMs = totalElapsedMs,
    totalTokens = totalTokens,
    inheritedContext = inheritedContext,
    revisions = revisions.toList(),
)

internal data class OralReviewState(
    val records: List<OralQuestionRecord>,
    val activeQuestionId: Long?,
    val viewedQuestionId: Long? = null,
) {
    val latest: OralQuestionRecord?
        get() = records.lastOrNull { it.id == activeQuestionId } ?: records.lastOrNull()
    val viewingLatest: Boolean get() = viewedQuestionId == null || viewedQuestionId == latest?.id
    val viewed: OralQuestionRecord?
        get() = viewedQuestionId?.let { id -> records.firstOrNull { it.id == id } } ?: latest
    val newerQuestionAvailable: Boolean
        get() = !viewingLatest && (latest?.id ?: 0L) > (viewedQuestionId ?: 0L)

    fun reviewing(questionId: Long): OralReviewState = copy(viewedQuestionId = questionId)
    fun returnToLatest(): OralReviewState = copy(viewedQuestionId = null)
    fun recordFor(questionId: Long): OralQuestionRecord? = records.firstOrNull { it.id == questionId }
}

internal class SpokenQuestionSession(
    private val policy: OralTimingPolicy = OralTimingPolicy(),
    private val analyzer: (String, String, String) -> SpokenQuestionFrame = { text, raw, hints ->
        OralQuestionAnalyzer.analyze(text, raw, hints)
    },
) {
    private data class PendingFragment(
        val recordId: Long,
        var rawText: String,
        var mergedText: String,
        var frame: SpokenQuestionFrame,
        var missing: Set<OralMissing>,
        var lastUpdateMs: Long,
        var deadlineMs: Long,
    )

    private val records = ArrayList<OralQuestionRecord>()
    private var activeId: Long? = null
    private var nextQuestionId = 1L
    private var nextRequestId = 1L
    private var pending: PendingFragment? = null
    private val recent = LinkedHashMap<String, Long>()
    private var lastCacheComparison = false
    private var inheritedTopic = ""

    val history: List<OralQuestionRecord> get() = records.toList()
    val activeRecord: OralQuestionRecord?
        get() = activeId?.let { id -> records.firstOrNull { it.id == id && it.status != OralQuestionStatus.SKIPPED } }
    val pendingDeadlineMs: Long? get() = pending?.deadlineMs
    val hasPending: Boolean get() = pending != null

    fun activeTopic(): String = activeRecord?.frame?.primaryTopic?.takeIf(String::isNotBlank)
        ?: activeRecord?.let { extractInheritedTopic(it) }.orEmpty()
        ?: inheritedTopic

    private fun stripFillerOnly(text: String): String = text.replace(
        Regex("^(?:(?:嗯+|啊+|呃+|额+|哦+|那个|就是|然后|好吧|这样吧|well|um+|uh+|you know|okay|ok|so)[,，\\s]*)+$", RegexOption.IGNORE_CASE),
        "",
    )

    /** Clears all in-memory session state for a new live interview session. */
    fun reset() {
        records.clear()
        activeId = null
        nextQuestionId = 1L
        nextRequestId = 1L
        pending = null
        recent.clear()
        lastCacheComparison = false
        inheritedTopic = ""
    }

    fun activeStatus(): OralQuestionStatus? = activeRecord?.status

    fun activeQuestionId(): Long? = activeRecord?.id

    fun ingest(
        text: String,
        nowMs: Long,
        contextHints: String = "",
        isSelfSpeaker: Boolean = false,
        hasConversationContext: Boolean = false,
        rawText: String = "",
    ): List<OralSessionAction> {
        val trimmed = text.trim()
        val raw = rawText.trim().ifBlank { trimmed }
        if (trimmed.isEmpty()) return listOf(OralSessionAction.Ignore(text, "empty"))
        if (isSelfSpeaker) return listOf(OralSessionAction.Ignore(raw, "self_speaker"))
        val actions = ArrayList<OralSessionAction>()
        if (analyzer(trimmed, raw, contextHints).compactText.let { stripFillerOnly(it).isBlank() }) {
            return listOf(OralSessionAction.Ignore(raw, "filler"))
        }
        // Expire an old incomplete fragment before processing new speech.
        pending?.let { p ->
            if (nowMs >= p.deadlineMs) {
                settlePending(nowMs)?.let { actions += it }
            } else if (nowMs - p.lastUpdateMs > policy.fragmentMergeWindowMs) {
                // Merge window elapsed without timeout: treat as incomplete and ask for details.
                settlePending(nowMs)?.let { actions += it }
            }
        }
        val hintWithContext = listOf(contextHints, inheritedTopic).filter(String::isNotBlank).joinToString(" ")
        var frame = analyzer(trimmed, raw, hintWithContext)

        // Continue an unfinished comparison/condition/list/fragment when the new segment belongs to it.
        val currentPending = pending
        if (currentPending != null && isContinuation(currentPending, frame, trimmed)) {
            val mergedText = mergeSpokenFragments(currentPending.mergedText, trimmed, currentPending.missing)
            val mergedRaw = mergeSpokenFragments(currentPending.rawText, raw, currentPending.missing)
            frame = analyzer(mergedText, mergedRaw, hintWithContext)
            val mergedMissing = frame.missing.ifEmpty {
                if (frame.isIncomplete || !frame.isQuestion) currentPending.missing else emptySet()
            }
            val awaitingMore = (currentPending.missing.contains(OralMissing.COMPARISON_TARGET) ||
                currentPending.missing.contains(OralMissing.LIST_ITEM)) &&
                frame.hasConcreteQuestion && !hasCompletionCue(trimmed)
            if (mergedMissing.isNotEmpty() || frame.isIncomplete ||
                (!frame.isQuestion && !frame.isStatement && frame.topics.isEmpty()) || awaitingMore
            ) {
                val wait = policy.waitFor(mergedMissing.ifEmpty { currentPending.missing })
                currentPending.rawText = mergedRaw
                currentPending.mergedText = mergedText
                currentPending.frame = frame
                currentPending.missing = mergedMissing.ifEmpty { currentPending.missing }
                currentPending.lastUpdateMs = nowMs
                currentPending.deadlineMs = nowMs + wait
                val record = findRecord(currentPending.recordId)
                if (record != null) {
                    record.updatedAtMs = nowMs
                    record.status = OralQuestionStatus.LISTENING
                    actions += OralSessionAction.Wait(record, currentPending.missing, currentPending.deadlineMs)
                }
                return actions
            }
            // The merged utterance is complete: reuse the listening record as the same question.
            pending = null
            val listening = findRecord(currentPending.recordId)
            val record = if (listening != null && listening.status == OralQuestionStatus.LISTENING) {
                val isUpdate = currentPending.recordId.let { id ->
                    activeRecord?.id == id && activeRecord?.revision?.let { it > 1 } == true
                }
                val updated = updateListeningRecord(listening, mergedRaw, questionTextFor(frame), frame, nowMs)
                if (isUpdate) {
                    actions += OralSessionAction.Update(updated, updated.revision - 1)
                } else {
                    actions += OralSessionAction.Submit(updated)
                }
                updated
            } else {
                createQuestion(mergedRaw, questionTextFor(frame), frame, nowMs, parentId = null, followUp = false)
            }
            registerRecent(record, nowMs)
            updateCacheContext(record)
            return actions
        } else if (currentPending != null && frame.hasConcreteQuestion) {
            // A clear new question interrupts an unfinished fragment; never replay the old fragment later.
            val old = findRecord(currentPending.recordId)
            if (old != null && old.status == OralQuestionStatus.LISTENING) {
                old.status = OralQuestionStatus.SUPERSEDED
                old.updatedAtMs = nowMs
            }
            pending = null
        }

        // Fresh incomplete utterance -> LISTENING record + bounded wait.
        if (frame.missing.isNotEmpty() || (frame.isIncomplete && !frame.isStatement && !frame.isSelfAnswer && !frame.isReported)) {
            val record = createQuestion(raw, questionTextFor(frame), frame, nowMs, parentId = null, followUp = false)
            record.status = OralQuestionStatus.LISTENING
            val wait = policy.waitFor(frame.missing)
            pending = PendingFragment(
                recordId = record.id,
                rawText = trimmed,
                mergedText = trimmed,
                frame = frame,
                missing = frame.missing,
                lastUpdateMs = nowMs,
                deadlineMs = nowMs + wait,
            )
            actions += OralSessionAction.Wait(record, frame.missing, nowMs + wait)
            return actions
        }

        if (!frame.isQuestion && frame.correction == null) {
            actions += OralSessionAction.Ignore(trimmed, when {
                frame.isConversationNoise -> "conversation_noise"
                frame.isEvaluation -> "evaluation"
                frame.isSelfAnswer -> "self_answer"
                frame.isReported -> "reported"
                else -> "statement"
            })
            return actions
        }

        val cleanQuestion = questionTextFor(frame)
        val correction = frame.correction
        val active = activeRecord

        // Explicit re-answer request: only an explicit request regenerates the current question.
        if (frame.isExplicitReanswer) {
            if (active == null) {
                actions += OralSessionAction.Ignore(trimmed, "reanswer_without_active")
            } else {
                val previous = active.revision
                active.revisions += OralRevisionSnapshot(previous, active.rawText, active.displayText, active.answer, active.answerChinese, active.questionTranslation)
                val updated = bumpRevision(active, active.rawText, active.displayText, active.frame, nowMs)
                updated.status = OralQuestionStatus.ANSWERING
                updated.answer = ""
                updated.answerChinese = ""
                updated.questionTranslation = ""
                updated.answerError = ""
                actions += OralSessionAction.Reanswer(updated)
                recent.remove(active.frame.fingerprint)
                registerRecent(updated, nowMs)
            }
            return actions
        }

        // Corrections ("不是 X 是 Y", "sorry, I mean Kafka") supersede the original object/question.
        if (correction != null) {
            val replacementTopic = correction.replacementTopic
            val carriesNewQuestion = correctionCarriesNewQuestion(correction)
            val sameObjectCorrection = active != null && replacementTopic.isNotBlank() &&
                active.frame.primaryTopic.equals(replacementTopic, ignoreCase = true) &&
                !carriesNewQuestion
            if (active != null && (sameObjectCorrection ||
                    (active.frame.fingerprint == frame.fingerprint && active.frame.primaryTopic.equals(frame.primaryTopic, true)))
            ) {
                actions += OralSessionAction.Duplicate(active)
                return actions
            }
            if (active != null && (replacementTopic.isNotBlank() || frame.isQuestion)) {
                val previous = active.revision
                active.revisions += OralRevisionSnapshot(previous, active.rawText, active.displayText, active.answer, active.answerChinese, active.questionTranslation)
                val mergedDisplay = if (carriesNewQuestion || active.displayText.isBlank()) {
                    cleanQuestion
                } else {
                    replaceTopicInQuestion(active.displayText, active.frame.primaryTopic, replacementTopic)
                }
                val mergedRaw = if (carriesNewQuestion) raw else mergeSpokenFragments(active.rawText, raw, emptySet())
                val mergedFrame = if (carriesNewQuestion) frame else analyzer(mergedDisplay, mergedRaw, hintWithContext)
                val updated = bumpRevision(active, mergedRaw, mergedDisplay, mergedFrame, nowMs)
                updated.status = OralQuestionStatus.ANSWERING
                updated.answer = ""
                updated.answerChinese = ""
                updated.questionTranslation = ""
                updated.answerError = ""
                activeId = updated.id
                pending = null
                recent.remove(active.frame.fingerprint)
                registerRecent(updated, nowMs)
                updateCacheContext(updated)
                actions += OralSessionAction.Update(updated, previous)
                return actions
            }
            if (frame.isQuestion) {
                val record = createQuestion(raw, cleanQuestion, frame, nowMs, parentId = null, followUp = false)
                registerRecent(record, nowMs)
                updateCacheContext(record)
                actions += OralSessionAction.Submit(record)
                return actions
            }
            actions += OralSessionAction.Ignore(raw, "correction_without_question")
            return actions
        }

        // Short follow-up with no explicit object ("那性能呢", "为什么", "具体怎么实现").
        if (frame.needsContext || isContextOnlyFollowUp(trimmed, frame)) {
            if (active == null) {
                val record = createQuestion(trimmed, cleanQuestion, frame, nowMs, parentId = null, followUp = false)
                record.status = OralQuestionStatus.NEEDS_DETAIL
                record.needsDetail = "缺少上文，请补充完整问题。"
                actions += OralSessionAction.NeedsDetail(record, setOf(OralMissing.QUESTION_FOCUS), record.needsDetail)
            } else {
                val record = createQuestion(trimmed, cleanQuestion, frame, nowMs, parentId = active.id, followUp = true)
                record.status = OralQuestionStatus.ANSWERING
                record.inheritedContext = inheritedContextFor(active)
                registerRecent(record, nowMs)
                actions += OralSessionAction.Submit(record, followUp = true)
            }
            return actions
        }

        // Short object follow-up ("And Redis?", "Kafka 呢？"): never guess when there is no context;
        // only inherit an explicit cache comparison; a different explicit object is an independent question.
        if (frame.isShortObjectFollowUp && frame.topics.isNotEmpty()) {
            if (active == null) {
                val record = createQuestion(trimmed, cleanQuestion, frame, nowMs, parentId = null, followUp = false)
                record.status = OralQuestionStatus.NEEDS_DETAIL
                record.needsDetail = "缺少上文，请说明想了解该对象的哪个方面。"
                actions += OralSessionAction.NeedsDetail(record, setOf(OralMissing.QUESTION_FOCUS), record.needsDetail)
                return actions
            }
            val activeTopic = active.frame.primaryTopic.ifBlank { extractInheritedTopic(active) }
            val topic = frame.primaryTopic
            val cacheFollow = (frame.asksAboutComparisonOfCaches || (lastCacheComparison && isCacheTopic(topic))) &&
                Regex("^(?:and|so|what\\s+about|how\\s+about|那|那么|还有|另外)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
            when {
                cacheFollow -> {
                    val record = createQuestion(raw, cleanQuestion, frame, nowMs, parentId = active.id, followUp = true)
                    record.status = OralQuestionStatus.ANSWERING
                    record.inheritedContext = inheritedContextFor(active)
                    registerRecent(record, nowMs)
                    actions += OralSessionAction.Submit(record, followUp = true)
                }
                else -> {
                    // Without an explicit cache-comparison context (or a concrete action in this utterance),
                    // never guess what the interviewer wants to know about the new object.
                    val record = createQuestion(raw, cleanQuestion, frame, nowMs, parentId = null, followUp = false)
                    record.status = OralQuestionStatus.NEEDS_DETAIL
                    record.needsDetail = "请补充想了解该对象的哪个方面。"
                    actions += OralSessionAction.NeedsDetail(record, setOf(OralMissing.QUESTION_FOCUS), record.needsDetail)
                }
            }
            return actions
        }

        // Duplicate/synonym repeat within window (unless explicitly requested to re-answer).
        val fingerprint = frame.fingerprint
        val recentAt = recent[fingerprint]
        if (recentAt != null && nowMs - recentAt <= policy.duplicateWindowMs) {
            val existing = records.lastOrNull { it.frame.fingerprint == fingerprint && it.status != OralQuestionStatus.SUPERSEDED }
            if (existing != null) {
                actions += OralSessionAction.Duplicate(existing)
                return actions
            }
        }

        // Explicit supplement of the active question bumps its revision only when substantively different.
        val isExplicitSupplement = Regex("^(?:补充一下|补充|准确说|准确地说|确切地说|更准确地说|更正一下|修正一下|actually|to\\s+clarify|more\\s+precisely)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        val relatedContinuation = active != null && active.status == OralQuestionStatus.ANSWERING &&
            nowMs - active.createdAtMs in 0..policy.fragmentMergeWindowMs &&
            OralQuestionAnalyzer.continuesClassLoading(active.displayText, cleanQuestion)
        if ((isExplicitSupplement || relatedContinuation) && active != null) {
            val previous = active.revision
            active.revisions += OralRevisionSnapshot(previous, active.rawText, active.displayText, active.answer, active.answerChinese, active.questionTranslation)
            val mergedRaw = if (relatedContinuation) "${active.rawText} $raw"
                else mergeSpokenFragments(active.rawText, raw, emptySet())
            val mergedDisplay = if (relatedContinuation) "${active.displayText} $cleanQuestion"
                else mergeSpokenFragments(active.displayText, cleanQuestion, emptySet())
            val mergedFrame = analyzer(mergedDisplay, mergedRaw, hintWithContext)
            val updated = bumpRevision(active, mergedRaw, mergedDisplay, mergedFrame, nowMs)
            updated.status = OralQuestionStatus.ANSWERING
            updated.answer = ""
            updated.answerChinese = ""
            updated.questionTranslation = ""
            updated.answerError = ""
            recent.remove(active.frame.fingerprint)
            registerRecent(updated, nowMs)
            updateCacheContext(updated)
            actions += OralSessionAction.Update(updated, previous)
            return actions
        }

        // A complete new question always becomes a new question id (switching context immediately).
        val record = createQuestion(raw, cleanQuestion, frame, nowMs, parentId = null, followUp = false)
        registerRecent(record, nowMs)
        updateCacheContext(record)
        actions += OralSessionAction.Submit(record)
        return actions
    }

    /**
     * LIVE-13: re-judge a finalized transcript entry after the user selects an online correction.
     * Existing questions keep their id/revision and original raw text, and emit an in-place Update
     * (previousRevision == revision) so no second answer request is issued. Entries that originally
     * produced no question are judged again once with the corrected text.
     */
    fun correctFromTranscript(
        recordId: Long?,
        correctedText: String,
        rawText: String,
        nowMs: Long,
        contextHints: String = "",
        isSelfSpeaker: Boolean = false,
    ): List<OralSessionAction> {
        val trimmed = correctedText.trim()
        if (trimmed.isEmpty()) return listOf(OralSessionAction.Ignore(rawText, "empty"))
        if (isSelfSpeaker) return listOf(OralSessionAction.Ignore(rawText, "self_speaker"))
        val record = recordId?.let(::findRecord)
        if (record == null) {
            return ingest(
                text = trimmed,
                nowMs = nowMs,
                contextHints = contextHints,
                isSelfSpeaker = false,
                hasConversationContext = activeRecord != null,
                rawText = rawText,
            )
        }
        val originalRaw = record.rawText.trim().ifBlank { rawText.trim() }
        val frame = analyzer(trimmed, originalRaw, contextHints)
        val display = questionTextFor(frame).ifBlank { trimmed }
        var updated = record.copy(
            rawText = originalRaw,
            displayText = display,
            frame = frame,
            updatedAtMs = nowMs,
        )
        val p = pending
        if (p != null && p.recordId == record.id) {
            p.mergedText = trimmed
            p.frame = frame
            p.missing = frame.missing
            p.lastUpdateMs = nowMs
            p.deadlineMs = nowMs + policy.waitFor(frame.missing)
            if (frame.missing.isEmpty() && frame.hasConcreteQuestion) {
                pending = null
                updated = updated.copy(
                    status = OralQuestionStatus.ANSWERING,
                    needsDetail = "",
                    answer = "",
                    answerChinese = "",
                    questionTranslation = "",
                    answerError = "",
                )
                replaceRecord(updated)
                registerRecent(updated, nowMs)
                updateCacheContext(updated)
                return listOf(OralSessionAction.Submit(updated))
            }
            replaceRecord(updated)
            updateCacheContext(updated)
            return listOf(OralSessionAction.Update(updated, updated.revision))
        }
        if (record.status == OralQuestionStatus.NEEDS_DETAIL &&
            frame.missing.isEmpty() && frame.hasConcreteQuestion
        ) {
            // Originally not a complete answerable question: the selected correction makes it one,
            // so submit this question for the first time (never a duplicate answer for an asked one).
            val ready = updated.copy(
                status = OralQuestionStatus.ANSWERING,
                needsDetail = "",
                answer = "",
                answerChinese = "",
                questionTranslation = "",
                answerError = "",
            )
            replaceRecord(ready)
            recent.remove(record.frame.fingerprint)
            registerRecent(ready, nowMs)
            updateCacheContext(ready)
            return listOf(OralSessionAction.Submit(ready))
        }
        replaceRecord(updated)
        updateCacheContext(updated)
        return listOf(OralSessionAction.Update(updated, updated.revision))
    }

    /** Expires the bounded wait for an incomplete utterance without guessing missing content. */
    fun tick(nowMs: Long): List<OralSessionAction> {
        val p = pending ?: return emptyList()
        if (nowMs < p.deadlineMs) return emptyList()
        return listOfNotNull(settlePending(nowMs))
    }

    private fun settlePending(nowMs: Long): OralSessionAction? {
        val p = pending ?: return null
        return if (p.frame.hasConcreteQuestion) finalizePending(nowMs) else expirePending(nowMs)
    }

    private fun finalizePending(nowMs: Long): OralSessionAction? {
        val p = pending ?: return null
        pending = null
        val record = findRecord(p.recordId) ?: return null
        if (record.status != OralQuestionStatus.LISTENING) return null
        val updated = updateListeningRecord(record, p.rawText, questionTextFor(p.frame), p.frame, nowMs)
        registerRecent(updated, nowMs)
        updateCacheContext(updated)
        return OralSessionAction.Submit(updated)
    }

    private fun expirePending(nowMs: Long): OralSessionAction? {
        val p = pending ?: return null
        pending = null
        val record = findRecord(p.recordId) ?: return null
        record.status = OralQuestionStatus.NEEDS_DETAIL
        record.updatedAtMs = nowMs
        record.frame = p.frame
        record.needsDetail = missingDetailText(p.missing, p.frame)
        return OralSessionAction.NeedsDetail(record, p.missing, record.needsDetail)
    }

    private fun missingDetailText(missing: Set<OralMissing>, frame: SpokenQuestionFrame): String = when {
        OralMissing.COMPARISON_TARGET in missing -> "还缺少比较对象，请补充要和哪个对象比较。"
        OralMissing.CONDITION in missing -> "条件还没说完，请补充条件成立后要问什么。"
        OralMissing.LIST_ITEM in missing -> "列举还没结束，请补充完整。"
        OralMissing.QUESTION_FOCUS in missing -> "请补充完整问题。"
        else -> "问题还没说完整，请补充。"
    }

    private fun isContinuation(p: PendingFragment, frame: SpokenQuestionFrame, raw: String): Boolean {
        if (frame.isExplicitReanswer || frame.isEvaluation || frame.isSelfAnswer || frame.isReported) return false
        val pendingTopic = p.frame.primaryTopic
        val startsConnector = Regex("^(?:and|or|but|和|与|跟|同|、|,|，|以及|还有)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(raw.trim())
        // A pending comparison/list fragment may be completed by another bare comparison segment
        // ("What's the difference between String," + "StringBuilder and StringBuffer?").
        val standaloneComparisonContinuation = OralQuestionAnalyzer.isStandaloneComparisonPromptText(raw) &&
            (p.missing.contains(OralMissing.COMPARISON_TARGET) || p.missing.contains(OralMissing.LIST_ITEM))
        if (!standaloneComparisonContinuation && OralQuestionAnalyzer.isEnglishInterviewPrompt(raw) &&
            frame.hasConcreteQuestion && OralMissing.OBJECT !in p.missing && !startsConnector
        ) return false
        val startsNewQuestion = startsExplicitNewQuestion(raw)
        if (p.missing.contains(OralMissing.COMPARISON_TARGET)) {
            // A new explicit question with its own interrogative and a different topic is not a continuation.
            if (!startsConnector && startsNewQuestion && frame.primaryTopic.isNotBlank() &&
                !frame.primaryTopic.equals(pendingTopic, true) && !p.mergedText.contains(frame.primaryTopic, ignoreCase = true)
            ) return false
            return true
        }
        if (p.missing.contains(OralMissing.CONDITION) || p.missing.contains(OralMissing.LIST_ITEM)) {
            if (!startsConnector && startsNewQuestion && frame.primaryTopic.isNotBlank() &&
                !frame.primaryTopic.equals(pendingTopic, true) && !p.mergedText.contains(frame.primaryTopic, ignoreCase = true)
            ) return false
            return true
        }
        if (p.missing.contains(OralMissing.OBJECT) || p.frame.isIncomplete) {
            if (!startsConnector && frame.primaryTopic.isNotBlank() && pendingTopic.isNotBlank() &&
                !frame.primaryTopic.equals(pendingTopic, true) && !p.mergedText.contains(frame.primaryTopic, ignoreCase = true)
            ) return false
            return true
        }
        return false
    }

    private fun startsExplicitNewQuestion(raw: String): Boolean = Regex(
        "^(?:what|why|how|when|where|which|who|whom|whose|can|could|would|will|do|does|did|is|are|was|were|should|please|explain|describe|compare|tell|walk|introduce)\\b|" +
            "^(?:什么|为什么|为何|怎么|如何|哪些|哪种|哪个|区别|比较|介绍一下|解释|说说|讲讲|谈谈|请问|那如果|如果)",
        RegexOption.IGNORE_CASE,
    ).containsMatchIn(raw.trim())

    private fun hasCompletionCue(raw: String): Boolean =
        Regex("[?？]\\s*$|(?:呢|吗|啊|吧)\\s*[。.!！]?\\s*$|\\b(?:respectively|and\\s+so\\s+on)\\b\\s*[.!?]?\\s*$", RegexOption.IGNORE_CASE)
            .containsMatchIn(raw.trim())

    private fun correctionCarriesNewQuestion(correction: SpokenCorrection): Boolean {
        val after = correction.replacement.trim().replace(
            Regex("^(?:i\\s+mean|i\\s+meant|sorry|no|更正一下|纠正一下|说错了|我意思是|我是说|应该是|不对)[,，\\s]*", RegexOption.IGNORE_CASE),
            "",
        ).trim()
        return Regex(
            "[?？]|\\b(?:how|what|why|does|do|is|are|can|could|would|explain|describe|tell)\\b|怎么|如何|为什么|什么|区别|原理|机制|吗|呢",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(after)
    }

    private fun replaceTopicInQuestion(display: String, oldTopic: String, newTopic: String): String {
        if (newTopic.isBlank()) return display
        if (oldTopic.isNotBlank() && display.contains(oldTopic, ignoreCase = true)) {
            return display.replace(Regex(Regex.escape(oldTopic), RegexOption.IGNORE_CASE), newTopic)
        }
        val replaced = display.replace(Regex("(?:Redis|Kafka|MySQL|HashMap|JVM|GC|RabbitMQ)", RegexOption.IGNORE_CASE), newTopic)
        return if (replaced != display) replaced else newTopic
    }

    private fun mergeSpokenFragments(first: String, second: String, missing: Set<OralMissing>): String {
        val left = first.trim().trimEnd('。', '.', '…').trimEnd().trimEnd('.', '…')
        val right = second.trim()
        if (left.isBlank()) return right
        if (right.isBlank()) return left
        val rightStartsConnector = Regex("^(?:and|or|but|和|与|跟|同|、|,|，|以及|还有|\\band\\b)", RegexOption.IGNORE_CASE).containsMatchIn(right)
        if (missing.contains(OralMissing.COMPARISON_TARGET) &&
            Regex("\\bbetween\\b", RegexOption.IGNORE_CASE).containsMatchIn(left) &&
            !Regex("(?:and|versus|vs\\.?|和|与|跟|同|、|,|，)\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(left) &&
            !rightStartsConnector
        ) {
            return "$left and $right"
        }
        val leftEndsConnector = Regex("(?:and|or|和|与|跟|同|、|,|，|以及|还有|比如|例如|包括|\\bsuch\\s+as\\b)\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(left)
        if (leftEndsConnector) return left + (if (left.last().isAsciiLetterOrDigit() && right.first().isAsciiLetterOrDigit()) " " else "") + right
        val leftEndsAscii = left.last().isAsciiLetterOrDigit()
        val rightStartsAscii = right.first().isAsciiLetterOrDigit()
        val separator = if (leftEndsAscii && rightStartsAscii) " " else ""
        return left + separator + right
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    private fun isContextOnlyFollowUp(raw: String, frame: SpokenQuestionFrame): Boolean {
        if (frame.topics.isNotEmpty()) return false
        val clean = raw.trim().trimEnd('.', '!', '?', '。', '！', '？')
        if (clean.length > 40) return false
        // A complete English question with its own explicit subject ("How does dependency
        // injection work?") is independent, even when the subject is outside the seed lexicon.
        // Only demonstrative/pronoun subjects ("How does it work?") depend on the previous turn.
        if (hasExplicitEnglishSubjectQuestion(clean)) return false
        if (Regex("^(?:and|so|what\\s+about|how\\s+about|那|那么|还有|另外|为什么|为何|怎么|如何|具体|详细|展开|继续|然后呢|还有吗|性能呢|原理呢|底层呢|实现呢|细节呢|缺点呢|优点呢|复杂度呢|what\\s+else|why|how|elaborate|continue|tell\\s+me\\s+more|for\\s+example)", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return true
        }
        return FollowUpContextResolver.isShortFollowUp(raw, hasConversationContext = true)
    }

    private fun hasExplicitEnglishSubjectQuestion(clean: String): Boolean {
        val words = clean.split(Regex("\\s+")).filter(String::isNotBlank)
        if (words.size < 3) return false
        val first = words[0].lowercase()
        val second = words[1].lowercase()
        val third = words[2].lowercase()
        val demonstrative = setOf("it", "this", "that", "they", "them", "these", "those")
        if (first == "how" && second == "to") return true
        if (first !in setOf("how", "why", "what", "when", "where", "which")) return false
        val hasAuxOrCopula = second in setOf(
            "is", "are", "was", "were", "does", "do", "did", "can", "could", "would", "should",
            "will", "has", "have", "had",
        )
        if (!hasAuxOrCopula) return false
        if (third in demonstrative) return false
        // "What?" / "Why?" / "How?" remain bare follow-ups (fewer than 3 words above).
        return third.any(Char::isLetter)
    }

    private fun questionTextFor(frame: SpokenQuestionFrame): String {
        val correction = frame.correction
        if (correction != null) {
            val replacement = correction.replacementTopic.ifBlank { correction.replacement }
            val canonical = frame.canonicalText
            val index = if (replacement.isNotBlank()) canonical.indexOf(replacement, ignoreCase = true) else -1
            if (index >= 0) return canonical.substring(index).trim().trimStart(',', '，', '.', '。', ' ', '…')
            val afterMarker = correction.replacement.trim().replace(
                Regex("^(?:i\\s+mean|i\\s+meant|sorry|no|更正一下|纠正一下|说错了|我意思是|我是说|应该是|不对)[,，\\s]*", RegexOption.IGNORE_CASE),
                "",
            ).trim()
            if (afterMarker.isNotBlank()) return afterMarker
        }
        return frame.canonicalText.ifBlank { frame.rawText }
    }

    private fun createQuestion(
        raw: String,
        display: String,
        frame: SpokenQuestionFrame,
        nowMs: Long,
        parentId: Long?,
        followUp: Boolean,
    ): OralQuestionRecord {
        val record = OralQuestionRecord(
            id = nextQuestionId++,
            revision = 1,
            rawText = raw,
            displayText = display,
            frame = frame,
            status = OralQuestionStatus.ANSWERING,
            parentId = parentId,
            isFollowUp = followUp,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
        )
        records += record
        activeId = record.id
        if (frame.primaryTopic.isNotBlank()) inheritedTopic = frame.primaryTopic
        return record
    }

    private fun updateListeningRecord(
        record: OralQuestionRecord,
        raw: String,
        display: String,
        frame: SpokenQuestionFrame,
        nowMs: Long,
    ): OralQuestionRecord {
        record.revisions += OralRevisionSnapshot(record.revision, record.rawText, record.displayText, record.answer, record.answerChinese, record.questionTranslation)
        val updated = OralQuestionRecord(
            id = record.id,
            revision = record.revision + 1,
            rawText = raw,
            displayText = display,
            frame = frame,
            status = OralQuestionStatus.ANSWERING,
            parentId = record.parentId,
            isFollowUp = record.isFollowUp,
            inheritedContext = record.inheritedContext,
            createdAtMs = record.createdAtMs,
            updatedAtMs = nowMs,
            revisions = record.revisions,
            requests = record.requests,
        )
        replaceRecord(updated)
        activeId = updated.id
        if (frame.primaryTopic.isNotBlank()) inheritedTopic = frame.primaryTopic
        return updated
    }

    private fun bumpRevision(
        record: OralQuestionRecord,
        raw: String,
        display: String,
        frame: SpokenQuestionFrame,
        nowMs: Long,
    ): OralQuestionRecord {
        // Any still-pending request for the old revision can no longer update this question.
        record.requests.forEach { req ->
            if (req.status == OralRequestStatus.PENDING) req.status = OralRequestStatus.STALE
        }
        val updated = OralQuestionRecord(
            id = record.id,
            revision = record.revision + 1,
            rawText = raw,
            displayText = display,
            frame = frame,
            status = OralQuestionStatus.ANSWERING,
            parentId = record.parentId,
            isFollowUp = record.isFollowUp,
            inheritedContext = record.inheritedContext,
            createdAtMs = record.createdAtMs,
            updatedAtMs = nowMs,
            revisions = record.revisions,
            requests = record.requests,
        )
        replaceRecord(updated)
        if (frame.primaryTopic.isNotBlank()) inheritedTopic = frame.primaryTopic
        return updated
    }

    private fun replaceRecord(updated: OralQuestionRecord) {
        val index = records.indexOfFirst { it.id == updated.id }
        if (index >= 0) records[index] = updated else records += updated
    }

    private fun findRecord(id: Long): OralQuestionRecord? = records.firstOrNull { it.id == id }

    private fun inheritedContextFor(parent: OralQuestionRecord): String {
        val pieces = ArrayList<String>()
        var cursor: OralQuestionRecord? = parent
        var guard = 0
        while (cursor != null && guard++ < 3) {
            pieces.add(0, cursor.displayText)
            cursor = cursor.parentId?.let(::findRecord)
        }
        return pieces.joinToString(" -> ")
    }

    private fun extractInheritedTopic(record: OralQuestionRecord): String {
        if (record.frame.primaryTopic.isNotBlank()) return record.frame.primaryTopic
        val parent = record.parentId?.let(::findRecord) ?: return ""
        return parent.frame.primaryTopic.ifBlank { extractInheritedTopic(parent) }
    }

    private fun updateCacheContext(record: OralQuestionRecord) {
        val topics = record.frame.topics + record.frame.compareTopics
        lastCacheComparison = record.frame.intent == OralIntent.DIFFERENCE &&
            topics.any { isCacheTopic(it) } && (topics.size >= 2 || record.frame.asksAboutComparisonOfCaches)
    }

    private fun isCacheTopic(topic: String): Boolean = Regex("redis|memcached|cache|缓存|caffeine|ehcache|guava", RegexOption.IGNORE_CASE).containsMatchIn(topic)

    private fun registerRecent(record: OralQuestionRecord, nowMs: Long) {
        recent[record.frame.fingerprint] = nowMs
        val iterator = recent.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value > policy.duplicateWindowMs) iterator.remove()
        }
    }

    // ---- Request/version tracking (LIVE-05/07/09/10) ----

    fun beginAnswerRequest(questionId: Long, revision: Int, nowMs: Long): OralRequestRecord? {
        val record = findRecord(questionId) ?: return null
        if (record.revision != revision) return null
        if (activeId != questionId) return null
        if (record.status == OralQuestionStatus.SKIPPED) return null
        record.requests.forEach { old ->
            if (old.kind == OralRequestKind.ANSWER && old.status == OralRequestStatus.PENDING) {
                old.status = OralRequestStatus.CANCELLED
            }
        }
        val req = OralRequestRecord(
            id = nextRequestId++,
            questionId = questionId,
            revision = revision,
            kind = OralRequestKind.ANSWER,
            startedAtMs = nowMs,
            promptChars = record.displayText.length,
        )
        record.requests += req
        record.status = OralQuestionStatus.ANSWERING
        record.answerError = ""
        return req
    }

    fun beginQuestionTranslationRequest(questionId: Long, revision: Int, nowMs: Long): OralRequestRecord? {
        val record = findRecord(questionId) ?: return null
        if (record.revision != revision) return null
        if (record.status == OralQuestionStatus.SKIPPED) return null
        val req = OralRequestRecord(
            id = nextRequestId++,
            questionId = questionId,
            revision = revision,
            kind = OralRequestKind.QUESTION_TRANSLATION,
            startedAtMs = nowMs,
            promptChars = record.displayText.length,
        )
        record.requests += req
        return req
    }

    /**
     * Accepts an answer only for the currently active question revision and the latest answer request.
     * Delayed/old-question answers are marked STALE and never overwrite the active question.
     */
    fun completeAnswerRequest(
        requestId: Long,
        answer: String,
        nowMs: Long,
        usage: OralUsage? = null,
        answerChinese: String = "",
    ): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.kind != OralRequestKind.ANSWER || req.status != OralRequestStatus.PENDING) return false
        val record = findRecord(req.questionId) ?: return false
        val latestAnswerReq = record.requests.lastOrNull { it.kind == OralRequestKind.ANSWER && it.revision == req.revision }
        val current = record.revision == req.revision && activeId == record.id && latestAnswerReq?.id == req.id
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.completionChars = answer.length
        req.usage = usage
        if (!current) {
            req.status = OralRequestStatus.STALE
            return false
        }
        req.status = OralRequestStatus.COMPLETED
        record.answer = answer
        if (answerChinese.isNotBlank()) record.answerChinese = answerChinese
        record.answerError = ""
        record.status = OralQuestionStatus.COMPLETED
        record.updatedAtMs = nowMs
        return true
    }

    /**
     * LIVE-14: the existing authorized answer model judged an uncertain candidate as non-question
     * (small talk/statement/transition) and returned the skip marker instead of an answer.
     * Only the current question revision/latest request may transition to SKIPPED; stale results
     * stay STALE and never touch a newer question.
     */
    fun skipAnswerRequest(requestId: Long, nowMs: Long, reason: String = "model_non_question"): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.kind != OralRequestKind.ANSWER || req.status != OralRequestStatus.PENDING) return false
        val record = findRecord(req.questionId) ?: return false
        val latestAnswerReq = record.requests.lastOrNull { it.kind == OralRequestKind.ANSWER && it.revision == req.revision }
        val current = record.revision == req.revision && activeId == record.id && latestAnswerReq?.id == req.id
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.completionChars = 0
        req.error = reason
        if (!current) {
            req.status = OralRequestStatus.STALE
            return false
        }
        req.status = OralRequestStatus.SKIPPED
        record.answer = ""
        record.answerChinese = ""
        record.questionTranslation = ""
        record.answerError = ""
        record.status = OralQuestionStatus.SKIPPED
        record.updatedAtMs = nowMs
        record.requests.forEach { other ->
            if (other.kind == OralRequestKind.QUESTION_TRANSLATION && other.status == OralRequestStatus.PENDING) {
                other.status = OralRequestStatus.CANCELLED
                other.elapsedMs = (nowMs - other.startedAtMs).coerceAtLeast(0)
            }
        }
        if (inheritedTopic.isNotBlank() && inheritedTopic.equals(record.frame.primaryTopic, ignoreCase = true)) {
            inheritedTopic = ""
        }
        return true
    }

    /** Marks the active question as skipped when no answer request id was bound. */
    fun skipActiveQuestion(questionId: Long, nowMs: Long, reason: String = "model_non_question"): Boolean {
        val record = findRecord(questionId) ?: return false
        val current = activeId == record.id && record.status != OralQuestionStatus.SKIPPED
        if (!current) return false
        record.answer = ""
        record.answerChinese = ""
        record.questionTranslation = ""
        record.answerError = ""
        record.status = OralQuestionStatus.SKIPPED
        record.updatedAtMs = nowMs
        record.requests.forEach { req ->
            if (req.kind == OralRequestKind.ANSWER && req.status == OralRequestStatus.PENDING) {
                req.status = OralRequestStatus.SKIPPED
                req.error = reason
            } else if (req.kind == OralRequestKind.QUESTION_TRANSLATION && req.status == OralRequestStatus.PENDING) {
                req.status = OralRequestStatus.CANCELLED
                req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
            }
        }
        if (inheritedTopic.isNotBlank() && inheritedTopic.equals(record.frame.primaryTopic, ignoreCase = true)) {
            inheritedTopic = ""
        }
        return true
    }

    fun failAnswerRequest(requestId: Long, error: String, nowMs: Long): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.kind != OralRequestKind.ANSWER || req.status != OralRequestStatus.PENDING) return false
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.error = error
        val record = findRecord(req.questionId) ?: return false
        val current = record.revision == req.revision && activeId == record.id
        if (!current) {
            req.status = OralRequestStatus.STALE
            return false
        }
        req.status = OralRequestStatus.FAILED
        record.status = OralQuestionStatus.FAILED
        record.answerError = error
        record.updatedAtMs = nowMs
        recent.remove(record.frame.fingerprint)
        return true
    }

    fun cancelAnswerRequest(requestId: Long, nowMs: Long): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.status != OralRequestStatus.PENDING) return false
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.status = OralRequestStatus.CANCELLED
        val record = findRecord(req.questionId) ?: return false
        // The session may already have switched activeId to a newer question before the UI cancels
        // the older in-flight request; the older record must not stay ANSWERING forever.
        if (record.revision == req.revision && record.status == OralQuestionStatus.ANSWERING) {
            record.status = OralQuestionStatus.SUPERSEDED
            record.updatedAtMs = nowMs
        }
        return true
    }

    /**
     * A delayed Chinese question translation is stored on its own question/revision, never on a newer
     * question. It only becomes active UI content when that exact question is still active.
     */
    fun completeQuestionTranslation(requestId: Long, translation: String, nowMs: Long): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.kind != OralRequestKind.QUESTION_TRANSLATION || req.status != OralRequestStatus.PENDING) return false
        val record = findRecord(req.questionId) ?: return false
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.completionChars = translation.length
        if (record.revision != req.revision || record.status == OralQuestionStatus.SKIPPED) {
            req.status = OralRequestStatus.STALE
            return false
        }
        req.status = OralRequestStatus.COMPLETED
        record.questionTranslation = translation
        record.updatedAtMs = nowMs
        return true
    }

    fun failQuestionTranslation(requestId: Long, error: String, nowMs: Long): Boolean {
        val req = findRequest(requestId) ?: return false
        if (req.kind != OralRequestKind.QUESTION_TRANSLATION || req.status != OralRequestStatus.PENDING) return false
        req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
        req.error = error
        val record = findRecord(req.questionId) ?: return false
        req.status = if (record.revision == req.revision && record.status != OralQuestionStatus.SKIPPED) {
            OralRequestStatus.FAILED
        } else {
            OralRequestStatus.STALE
        }
        return true
    }

    /** Explicit retry is only allowed for the still-active failed question; it can never resurrect A over B. */
    fun retryAnswerRequest(questionId: Long, nowMs: Long): OralRequestRecord? {
        val record = findRecord(questionId) ?: return null
        if (activeId != record.id || record.status != OralQuestionStatus.FAILED) return null
        return beginAnswerRequest(record.id, record.revision, nowMs)
    }

    /** Streams answer text into the record only for the active question revision. */
    fun appendAnswerChunk(questionId: Long, revision: Int, text: String): Boolean {
        val record = findRecord(questionId) ?: return false
        if (record.revision != revision || activeId != questionId || record.status == OralQuestionStatus.SKIPPED) return false
        record.answer = text
        record.status = OralQuestionStatus.ANSWERING
        return true
    }

    fun updateAnswerChinese(questionId: Long, revision: Int, text: String): Boolean {
        val record = findRecord(questionId) ?: return false
        if (record.revision != revision || activeId != questionId || record.status == OralQuestionStatus.SKIPPED) return false
        record.answerChinese = text
        return true
    }

    fun updateQuestionTranslation(questionId: Long, revision: Int, translation: String): Boolean {
        val record = findRecord(questionId) ?: return false
        if (record.revision != revision || activeId != questionId || record.status == OralQuestionStatus.SKIPPED) return false
        record.questionTranslation = translation
        return true
    }

    /** Marks pending requests of every other question stale when a new question becomes active. */
    fun supersedeOtherPending(activeQuestionId: Long, nowMs: Long) {
        for (record in records) {
            if (record.id == activeQuestionId) continue
            for (req in record.requests) {
                if (req.status == OralRequestStatus.PENDING) {
                    req.status = OralRequestStatus.STALE
                    req.elapsedMs = (nowMs - req.startedAtMs).coerceAtLeast(0)
                }
            }
        }
    }

    fun recordFor(questionId: Long): OralQuestionRecord? = findRecord(questionId)

    fun activeQuestionTranslation(): String = activeRecord?.questionTranslation.orEmpty()

    private fun findRequest(id: Long): OralRequestRecord? {
        for (record in records) record.requests.firstOrNull { it.id == id }?.let { return it }
        return null
    }
}
