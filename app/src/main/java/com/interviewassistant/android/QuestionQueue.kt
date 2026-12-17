package com.interviewassistant.android

/** Privacy-safe classification outcome for one finalized transcript segment (no text is retained). */
internal enum class SpeechDecision {
    FILLER, QUESTION, JOINED_FRAGMENT_QUESTION, BUFFERED_FRAGMENT, DUPLICATE_RECENT, BACKGROUND, SELF_SPEAKER_SKIPPED,
}

/** Which rule recognised the prompt. [NONE] means the segment was kept only as spoken background. */
internal enum class QuestionReason {
    NONE, QUESTION_MARK, DISCUSSION_PROMPT, DEFINITION, COMPARISON, RELATION_OR_DIFFERENCE,
    ENGLISH_INTERROGATIVE, ENGLISH_AUXILIARY, ENGLISH_IMPERATIVE, ENGLISH_FOLLOWUP, ENGLISH_SEMANTIC_QUESTION,
    MANDARIN_PROMPT, MANDARIN_INTERROGATIVE, MANDARIN_REQUEST, MANDARIN_SEMANTIC_QUESTION, MANDARIN_FOLLOWUP,
    ENGLISH_TOPIC_PROMPT, MANDARIN_TOPIC_PROMPT,
}

internal data class SpeechClassification(
    val finalIndex: Long,
    val decision: SpeechDecision,
    val reason: QuestionReason,
    val charCount: Int,
)

internal data class QueuedQuestion(
    val prompt: String,
    val finalIndex: Long?,
    val enqueuedAtMs: Long,
    val automatic: Boolean,
    val isFollowUp: Boolean = false,
    val dedupKey: String? = null,
    val questionId: Long? = null,
    val revision: Int = 1,
    val rawText: String = "",
    val inheritedContext: String = "",
)

/**
 * Memory-only local recovery record for a question-like utterance skipped by opt-in SELF voiceprint filter.
 * Never logged, never persisted to disk, and never uploaded unless the user explicitly confirms.
 */
internal data class SkippedSelfCandidate(
    val finalIndex: Long,
    val rawText: String,
    val correctedText: String,
    val reason: QuestionReason,
)

private data class PendingUtteranceFragment(
    val text: String,
    val firstFinalIndex: Long,
    val lastFinalIndex: Long,
    val bufferedAtMs: Long,
    val partsCount: Int = 1,
)

/** Tracks finalized transcript IDs and conservatively submits only interview prompts. */
internal class QuestionQueue(
    maxSkippedSelfCandidates: Int = MAX_SKIPPED_SELF_RECOVERY,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val skippedSelfCapacity = maxSkippedSelfCandidates.coerceIn(1, MAX_SKIPPED_SELF_RECOVERY)
    private var consumed = 0L
    private val pending = ArrayDeque<QueuedQuestion>()
    private val background = ArrayDeque<String>()
    private val skippedSelf = ArrayDeque<SkippedSelfCandidate>()
    private var skippedSelfOverflowCount = 0
    private var lastBackgroundFinalIndex = -1L
    private var pendingFragment: PendingUtteranceFragment? = null
    /** Exact dedup keys (including follow-up topic scope) of recently auto-queued/dispatched questions. */
    private val recent = ArrayDeque<Pair<String, Long>>()
    private var lastDispatchedDedupKey: String? = null
    private var activeTopicGeneration = 0L
    val size get() = synchronized(lock) { pending.size }
    fun hasPendingFragment(): Boolean = synchronized(lock) { pendingFragment != null }
    fun latestSkippedSelfCandidate(): SkippedSelfCandidate? = synchronized(lock) { skippedSelf.lastOrNull() }
    fun skippedSelfCandidates(): List<SkippedSelfCandidate> = synchronized(lock) { skippedSelf.toList() }
    fun skippedSelfOverflowCount(): Int = synchronized(lock) { skippedSelfOverflowCount }

    fun baseline(count: Long) = synchronized(lock) {
        consumed = count
        clearLocked()
        recent.clear()
        lastDispatchedDedupKey = null
    }

    fun collect(finals: List<String>, count: Long) = collectNew(
        finals,
        count,
        hasConversationContext = false,
        topicContextKey = "",
        speakers = emptyList(),
        skipSelfSpeaker = false,
    ) { it }

    fun collectCorrected(
        finals: List<String>,
        count: Long,
        contextHints: String,
        vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
        recentConversationContext: String = "",
        hasConversationContext: Boolean = recentConversationContext.isNotBlank(),
        topicContextKey: String = "",
        speakers: List<SpeakerIdentity> = emptyList(),
        skipSelfSpeaker: Boolean = false,
    ) = collectNew(finals, count, hasConversationContext, topicContextKey, speakers, skipSelfSpeaker) {
        normalizeTechnicalTerms(it, contextHints, vocabularyEntries, recentConversationContext)
    }

    /**
     * Flushes a buffered incomplete fragment when the silence timeout expires (ASR-04).
     * If the buffered text itself is a recognizable question, it is enqueued so no question is lost;
     * otherwise it degrades cleanly into spoken background without false-triggering an answer.
     */
    fun flushExpiredFragments(
        hasConversationContext: Boolean = false,
        topicContextKey: String = "",
    ): SpeechClassification? = synchronized(lock) {
        val fragment = pendingFragment ?: return null
        val now = nowMs()
        if (now - fragment.bufferedAtMs < FRAGMENT_TIMEOUT_MS) return null
        commitBufferedFragment(fragment, hasConversationContext, topicContextKey)
    }

    private fun commitBufferedFragment(
        fragment: PendingUtteranceFragment,
        hasConversationContext: Boolean,
        topicContextKey: String,
    ): SpeechClassification {
        pendingFragment = null
        val text = fragment.text.trim()
        val effectiveContext = hasConversationContext || background.isNotEmpty() || pending.isNotEmpty() || activeTopicGeneration > 0L
        val reason = if (isFiller(text)) QuestionReason.NONE else classifyQuestion(text, effectiveContext)
        val decision = if (reason != QuestionReason.NONE && !isTruncatedQuestionStem(text)) {
            enqueueAutomatic(text, fragment.lastFinalIndex, SpeechDecision.QUESTION, reason, topicContextKey)
        } else {
            addBackground(text, fragment.lastFinalIndex)
            SpeechDecision.BACKGROUND
        }
        return SpeechClassification(fragment.lastFinalIndex, decision, if (decision == SpeechDecision.BACKGROUND) QuestionReason.NONE else reason, text.length)
    }

    private fun addBackground(text: String, finalIndex: Long) {
        if (text.isBlank()) return
        background.addLast(text.takeLast(400))
        while (background.size > 3) background.removeFirst()
        lastBackgroundFinalIndex = finalIndex
    }

    private inline fun collectNew(
        finals: List<String>,
        count: Long,
        hasConversationContext: Boolean,
        topicContextKey: String,
        speakers: List<SpeakerIdentity>,
        skipSelfSpeaker: Boolean,
        correct: (String) -> String,
    ): List<SpeechClassification> = synchronized(lock) {
        val added = (count - consumed).coerceIn(0, finals.size.toLong()).toInt()
        consumed = count
        val results = ArrayList<SpeechClassification>(added + 1)

        // Flush any stale buffered fragment if the merge window has already elapsed.
        pendingFragment?.let { existing ->
            if (nowMs() - existing.bufferedAtMs > FRAGMENT_MERGE_WINDOW_MS) {
                results += commitBufferedFragment(existing, hasConversationContext, topicContextKey)
            }
        }

        for (index in finals.size - added until finals.size) {
            val finalIndex = count - (finals.size - index) + 1
            val rawText = finals[index].trim()
            val text = correct(finals[index]).trim()
            val speaker = speakers.getOrNull(index) ?: SpeakerIdentity.UNCERTAIN
            val effectiveContext = hasConversationContext || background.isNotEmpty() || pending.isNotEmpty() || activeTopicGeneration > 0L

            // ASR-07: Respect opt-in SELF skip (never auto-submit), while retaining all unconfirmed
            // question-like candidates in bounded session memory without silently evicting older items.
            if (skipSelfSpeaker && speaker == SpeakerIdentity.SELF) {
                val candidateReason = if (isFiller(text)) QuestionReason.NONE else classifyQuestion(text, effectiveContext)
                if (candidateReason != QuestionReason.NONE && text.isNotBlank()) {
                    val candidate = SkippedSelfCandidate(
                        finalIndex = finalIndex,
                        rawText = rawText.take(400),
                        correctedText = text.take(400),
                        reason = candidateReason,
                    )
                    val existingIdx = skippedSelf.indexOfFirst { it.finalIndex == finalIndex }
                    when {
                        existingIdx >= 0 -> skippedSelf[existingIdx] = candidate
                        skippedSelf.size < skippedSelfCapacity -> skippedSelf.addLast(candidate)
                        else -> skippedSelfOverflowCount++ // Never silently drop an earlier unconfirmed item.
                    }
                }
                results += SpeechClassification(finalIndex, SpeechDecision.SELF_SPEAKER_SKIPPED, candidateReason, text.length)
                continue
            }

            // Step 1: Filler skips cleanly without discarding a fresh buffered lead-in fragment.
            if (isFiller(text)) {
                results += SpeechClassification(finalIndex, SpeechDecision.FILLER, QuestionReason.NONE, text.length)
                continue
            }

            // Step 2: If an incomplete lead-in fragment is buffered within the merge window, try merging (ASR-04).
            val buffered = pendingFragment
            if (buffered != null) {
                val now = nowMs()
                if (now - buffered.bufferedAtMs <= FRAGMENT_MERGE_WINDOW_MS && buffered.partsCount < MAX_FRAGMENT_PARTS) {
                    val merged = smartJoinFragments(buffered.text, text)
                    val mergedReason = classifyQuestion(merged, effectiveContext)
                    if (mergedReason != QuestionReason.NONE && !isTruncatedQuestionStem(merged)) {
                        pendingFragment = null
                        val decision = enqueueAutomatic(
                            merged,
                            finalIndex,
                            SpeechDecision.JOINED_FRAGMENT_QUESTION,
                            mergedReason,
                            topicContextKey,
                        )
                        results += SpeechClassification(finalIndex, decision, mergedReason, merged.length)
                        continue
                    }
                    if (isIncompleteQuestionLeadIn(merged) || isTruncatedQuestionStem(merged)) {
                        pendingFragment = buffered.copy(
                            text = merged,
                            lastFinalIndex = finalIndex,
                            bufferedAtMs = now,
                            partsCount = buffered.partsCount + 1,
                        )
                        results += SpeechClassification(finalIndex, SpeechDecision.BUFFERED_FRAGMENT, QuestionReason.NONE, merged.length)
                        continue
                    }
                }
                // Buffered fragment did not form a question with the new segment; retire it to background first.
                commitBufferedFragment(buffered, effectiveContext, topicContextKey)
            }

            // Step 3: Classify current segment or buffer if it is clearly an incomplete lead-in.
            val truncatedStem = isTruncatedQuestionStem(text)
            val reason = if (truncatedStem) QuestionReason.NONE else classifyQuestion(text, effectiveContext)
            val joined = if (reason == QuestionReason.NONE && !truncatedStem) joinRelationFragment(text, finalIndex, effectiveContext) else null
            val decision = when {
                truncatedStem || (reason == QuestionReason.NONE && joined == null && isIncompleteQuestionLeadIn(text)) -> {
                    pendingFragment = PendingUtteranceFragment(
                        text = text,
                        firstFinalIndex = finalIndex,
                        lastFinalIndex = finalIndex,
                        bufferedAtMs = nowMs(),
                        partsCount = 1,
                    )
                    SpeechDecision.BUFFERED_FRAGMENT
                }
                reason != QuestionReason.NONE -> enqueueAutomatic(text, finalIndex, SpeechDecision.QUESTION, reason, topicContextKey)
                joined != null -> enqueueAutomatic(joined.first, finalIndex, SpeechDecision.JOINED_FRAGMENT_QUESTION, joined.second, topicContextKey)
                else -> {
                    addBackground(text, finalIndex)
                    SpeechDecision.BACKGROUND
                }
            }
            val reported = joined?.second ?: reason
            results += SpeechClassification(finalIndex, decision, reported, text.length)
        }
        results
    }

    /** Manually recovers a skipped SELF-tagged question after explicit user confirmation. */
    fun confirmSkippedSelfCandidate(finalIndex: Long): SkippedSelfCandidate? = synchronized(lock) {
        val candidate = skippedSelf.firstOrNull { it.finalIndex == finalIndex } ?: return null
        skippedSelf.remove(candidate)
        if (skippedSelf.isEmpty()) skippedSelfOverflowCount = 0
        enqueueLocked(
            text = candidate.correctedText,
            finalIndex = candidate.finalIndex,
            automatic = false,
            isFollowUp = FollowUpContextResolver.isShortFollowUp(candidate.correctedText, hasConversationContext = true),
            dedupKey = null,
        )
        candidate
    }

    /** Dismisses a locally held skipped SELF candidate without submitting anything. */
    fun dismissSkippedSelfCandidate(finalIndex: Long) = synchronized(lock) {
        skippedSelf.removeAll { it.finalIndex == finalIndex }
        if (skippedSelf.isEmpty()) skippedSelfOverflowCount = 0
    }

    /** Clears all locally held skipped SELF candidates without submitting anything. */
    fun dismissAllSkippedSelfCandidates() = synchronized(lock) {
        skippedSelf.clear()
        skippedSelfOverflowCount = 0
    }

    /** A question tail finalized separately ("有什么区别") is joined to the immediately preceding fragment. */
    private fun joinRelationFragment(text: String, finalIndex: Long, hasConversationContext: Boolean): Pair<String, QuestionReason>? {
        if (background.isEmpty() || lastBackgroundFinalIndex != finalIndex - 1 || !isRelationTailFragment(text)) return null
        val combined = smartJoinFragments(background.last(), text)
        val combinedReason = classifyQuestion(combined, hasConversationContext)
        if (combinedReason == QuestionReason.NONE) return null
        background.removeLast()
        return combined to combinedReason
    }

    private fun enqueueAutomatic(
        text: String,
        finalIndex: Long,
        decision: SpeechDecision,
        reason: QuestionReason,
        topicContextKey: String,
    ): SpeechDecision {
        val now = nowMs()
        while (recent.isNotEmpty() && (now - recent.first().second > DUPLICATE_WINDOW_MS || recent.size > DUPLICATE_HISTORY)) {
            recent.removeFirst()
        }
        val isFollowUp = reason == QuestionReason.MANDARIN_FOLLOWUP ||
            reason == QuestionReason.ENGLISH_FOLLOWUP ||
            FollowUpContextResolver.isShortFollowUp(text, hasConversationContext = true)
        if (!isFollowUp) {
            activeTopicGeneration++
        }
        val rawCore = questionCore(text)
        val dedupKey = if (rawCore.length < MIN_DUPLICATE_CORE) {
            null
        } else if (isFollowUp) {
            val scope = topicContextKey.ifBlank { "topic:$activeTopicGeneration" }
            "$scope|$rawCore"
        } else {
            rawCore
        }
        val isDuplicate = dedupKey != null && recent.any { (prevKey, _) ->
            isMatchingDedupKey(dedupKey, prevKey)
        }
        if (isDuplicate) return SpeechDecision.DUPLICATE_RECENT
        if (dedupKey != null) recent.addLast(dedupKey to now)
        enqueueLocked(text, finalIndex, automatic = true, isFollowUp = isFollowUp, dedupKey = dedupKey)
        return decision
    }

    private fun isMatchingDedupKey(candidateKey: String, existingKey: String): Boolean {
        val candidateScoped = candidateKey.contains('|')
        val existingScoped = existingKey.contains('|')
        if (candidateScoped != existingScoped) return false
        return if (candidateScoped) {
            candidateKey.substringBefore('|') == existingKey.substringBefore('|') &&
                isSameQuestion(candidateKey.substringAfter('|'), existingKey.substringAfter('|'))
        } else {
            isSameQuestion(candidateKey, existingKey)
        }
    }

    /** Drops all still-queued automatic questions (used when an explicit new question supersedes them). */
    fun clearQueued() = synchronized(lock) {
        pending.clear()
    }

    /** Explicit manual submissions bypass the conservative speech classifier and duplicate suppression. */
    fun enqueue(text: String) = synchronized(lock) {
        enqueueLocked(text, null, automatic = false, isFollowUp = false, dedupKey = null)
    }

    /**
     * Enqueues a question accepted by the spoken question session with stable id/revision metadata.
     * A newer revision replaces any still-queued older revision of the same question id.
     */
    fun enqueueOral(question: OralQuestionRecord, finalIndex: Long? = null) = synchronized(lock) {
        pending.removeAll { it.questionId == question.id && it.revision != question.revision }
        val text = question.displayText.ifBlank { question.rawText }
        pending.addLast(
            QueuedQuestion(
                prompt = text,
                finalIndex = finalIndex,
                enqueuedAtMs = nowMs(),
                automatic = true,
                isFollowUp = question.isFollowUp,
                dedupKey = "oral:${question.id}:${question.revision}",
                questionId = question.id,
                revision = question.revision,
                rawText = question.rawText,
                inheritedContext = question.inheritedContext,
            ),
        )
    }

    private fun enqueueLocked(
        text: String,
        finalIndex: Long?,
        automatic: Boolean,
        isFollowUp: Boolean,
        dedupKey: String?,
    ) {
        val contextual = if (background.isEmpty()) text else
            "<spoken_background>\n${background.joinToString("\n")}\n</spoken_background>\nQuestion: $text"
        background.clear()
        pending.addLast(QueuedQuestion(contextual, finalIndex, nowMs(), automatic, isFollowUp, dedupKey))
    }

    fun next(): String? = nextQueued()?.prompt

    internal fun nextQueued(): QueuedQuestion? = synchronized(lock) {
        pending.removeFirstOrNull()?.also { item ->
            lastDispatchedDedupKey = if (item.automatic) item.dedupKey else null
        }
    }

    /**
     * Removes ONLY the exact deduplication key (including follow-up topic scope) of a specific
     * failed or stopped dispatch so concurrent or other-topic entries are never deleted.
     */
    fun forgetDispatched(dedupKey: String?) = synchronized(lock) {
        if (dedupKey == null) return
        val index = recent.indexOfLast { it.first == dedupKey }
        if (index >= 0) {
            recent.removeAt(index)
        }
        if (lastDispatchedDedupKey == dedupKey) {
            lastDispatchedDedupKey = null
        }
    }

    /** A failed or user-stopped answer must not suppress the interviewer repeating the same question. */
    fun forgetLastDispatched() = synchronized(lock) {
        forgetDispatched(lastDispatchedDedupKey)
    }

    fun clear() = synchronized(lock) { clearLocked() }

    private fun clearLocked() {
        pending.clear()
        background.clear()
        skippedSelf.clear()
        skippedSelfOverflowCount = 0
        pendingFragment = null
        lastBackgroundFinalIndex = -1L
    }

    internal companion object {
        const val DUPLICATE_WINDOW_MS = 120_000L
        const val DUPLICATE_HISTORY = 4
        const val FRAGMENT_TIMEOUT_MS = 3_200L
        const val FRAGMENT_MERGE_WINDOW_MS = 6_000L
        const val MAX_FRAGMENT_PARTS = 3
        const val MAX_SKIPPED_SELF_RECOVERY = 32
    }
}

internal enum class AutoQuestionBlock { NONE, GENERATING, ANSWER_ERROR, PAUSED, INACTIVE }
internal enum class AutoQuestionEventKind {
    CLASSIFIED, DISPATCHED, RECOVERED_AFTER_ERROR, RETRY_DISPATCHED, ANSWER_FAILED, HELD, BASELINE,
}

/** Debug diagnostics. Only enums, counters and timings: never transcript, résumé, question, key or audio. */
internal data class AutoQuestionEvent(
    val kind: AutoQuestionEventKind,
    val finalIndex: Long? = null,
    val decision: SpeechDecision? = null,
    val reason: QuestionReason? = null,
    val charCount: Int? = null,
    val queueSize: Int = 0,
    val blockedBy: AutoQuestionBlock = AutoQuestionBlock.NONE,
    val waitMs: Long? = null,
    val sinceErrorMs: Long? = null,
) {
    fun toLogLine(): String = buildString {
        append("event=").append(kind.name)
        finalIndex?.let { append(" final=").append(it) }
        decision?.let { append(" decision=").append(it.name) }
        reason?.let { append(" reason=").append(it.name) }
        charCount?.let { append(" chars=").append(it) }
        append(" queue=").append(queueSize)
        append(" blockedBy=").append(blockedBy.name)
        waitMs?.let { append(" waitMs=").append(it) }
        sinceErrorMs?.let { append(" sinceErrorMs=").append(it) }
    }
}

/** Shared transcript-to-answer seam used by the live collector and offline fake-answer tests. */
internal class TranscriptQuestionDispatcher(
    private val questions: QuestionQueue,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val diagnostics: (AutoQuestionEvent) -> Unit = {},
    private val oralSession: SpokenQuestionSession? = null,
    private val onOralAction: (OralSessionAction) -> Unit = {},
    private val triggerCoordinator: SpokenTriggerCoordinator = SpokenTriggerCoordinator(),
    private val liveDiagnostics: (
        kind: LiveDiagnosticEventKind,
        finalIndex: Long?,
        chars: Int,
        outcome: String,
        rawText: String,
        correctedText: String,
    ) -> Unit = { _, _, _, _, _, _ -> },
) {
    val size get() = questions.size
    private val events = ArrayDeque<AutoQuestionEvent>()
    private var answerFailedAtMs: Long? = null
    private var lastBaselineCount = Long.MIN_VALUE
    private var lastHeld: Pair<AutoQuestionBlock, Int>? = null
    @Volatile
    private var lastDispatchedDedupKey: String? = null

    fun currentDispatchedDedupKey(): String? = lastDispatchedDedupKey
    @Volatile
    private var lastDispatchedQuestion: QueuedQuestion? = null
    private var oralConsumed = 0L
    private val processedFinalTexts = LinkedHashMap<Long, String>()
    private val recordByFinalIndex = LinkedHashMap<Long, Long>()

    fun currentDispatchedQuestion(): QueuedQuestion? = lastDispatchedQuestion
    fun hasOralSession(): Boolean = oralSession != null
    fun oralSession(): SpokenQuestionSession? = oralSession

    fun baseline(count: Long) {
        questions.baseline(count)
        oralConsumed = count
        processedFinalTexts.clear()
        recordByFinalIndex.clear()
        triggerCoordinator.reset()
        // Transcript entries that existed before this baseline are never eligible for manual fallback.
        triggerCoordinator.markConsumed(count)
    }

    fun resetOralSession(preserveConsumed: Boolean = false) {
        oralSession?.reset()
        lastDispatchedDedupKey = null
        lastDispatchedQuestion = null
        processedFinalTexts.clear()
        recordByFinalIndex.clear()
        if (preserveConsumed) triggerCoordinator.pause() else triggerCoordinator.reset()
    }

    /** Standalone immediate-answer fallback (LIVE-19): answers the latest complete fragment. */
    fun triggerImmediateAnswer(
        mode: SpokenTriggerMode,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long = nowMs(),
    ): TriggerDecision = triggerCoordinator.onManualImmediateAnswer(mode, inFlight, topicKey, nowMs)

    /**
     * Unified explicit manual answer path shared by the main-screen submit and the overlay
     * immediate-answer button:
     * - a non-blank [typedQuestion] wins and bypasses automatic classification/semantic skipping;
     * - otherwise the latest complete unanswered interviewer fragment is consumed, including topics
     *   the automatic pipeline ignored;
     * - when automatic collection is paused and no pending fragment exists, falls back to the latest
     *   finalized interviewer transcript newer than the last answered index, never an old answered one.
     */
    fun submitManual(
        typedQuestion: String?,
        transcript: TranscriptState?,
        mode: SpokenTriggerMode,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long = nowMs(),
        correctedFinalized: List<String>? = null,
    ): TriggerDecision {
        val typed = typedQuestion?.trim().orEmpty()
        val topicCutoff = transcript?.let { minOf(oralConsumed, it.finalizedCount) }
        triggerCoordinator.onTopicChanged(topicKey, cutoffFinalIndex = topicCutoff)
        if (typed.isNotEmpty()) {
            return triggerCoordinator.onManualQuestion(typed, null, inFlight, topicKey, nowMs)
        }
        val pendingDecision = triggerCoordinator.onManualImmediateAnswer(mode, inFlight, topicKey, nowMs)
        if (pendingDecision.submitted ||
            (pendingDecision.reason != TriggerRejectReason.NO_PENDING_FRAGMENT &&
                pendingDecision.reason != TriggerRejectReason.STALE) ||
            inFlight ||
            transcript == null
        ) {
            return pendingDecision
        }
        val consumed = triggerCoordinator.lastConsumedFinalIndex()
        val texts = correctedFinalized?.takeIf { it.size == transcript.finalized.size } ?: transcript.finalized
        for (index in texts.indices.reversed()) {
            val text = texts[index].trim()
            if (text.isEmpty()) continue
            val finalIndex = transcript.finalizedCount - (transcript.finalized.size - index) + 1
            if (finalIndex <= 0L) continue
            if (consumed != null && finalIndex <= consumed) break
            val speaker = transcript.finalizedSpeakers.getOrNull(index) ?: SpeakerIdentity.UNCERTAIN
            if (speaker == SpeakerIdentity.SELF) continue
            if (!triggerCoordinator.isCompleteFragmentForManual(text)) continue
            return triggerCoordinator.onManualQuestion(text, finalIndex, inFlight, topicKey, nowMs)
        }
        return pendingDecision
    }

    /** Called when the active manual/automatic answer completed successfully. */
    fun onAnswerCompleted() = triggerCoordinator.onAnswerCompleted()

    /** Releases manual duplicate/consumption bookkeeping when a manual answer failed or stopped. */
    fun onManualAnswerFailed() = triggerCoordinator.onManualAnswerFailed()

    /** Local microphone trigger channel entry (audio already transcribed locally, never uploaded/stored). */
    fun onVerifiedUserTrigger(
        text: String,
        mode: SpokenTriggerMode,
        triggerWords: List<String>,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long = nowMs(),
    ): TriggerDecision = triggerCoordinator.onVerifiedUserTrigger(
        text = text, mode = mode, triggerWords = triggerWords, inFlight = inFlight,
        topicKey = topicKey, nowMs = nowMs,
    )

    fun pendingTriggerText(nowMs: Long = nowMs()): String? = triggerCoordinator.latestPendingText(nowMs)
    fun pendingTriggerCount(nowMs: Long = nowMs()): Int = triggerCoordinator.pendingCount(nowMs)

    /** Most recent privacy-safe events (bounded) for offline tests and Debug export. */
    fun recentEvents(): List<AutoQuestionEvent> = events.toList()

    /** Privacy-safe multi-line diagnostic export (enums, counters and timings only). */
    fun exportDiagnostics(): String = events.joinToString("\n") { it.toLogLine() }

    /**
     * Collects new finals and submits at most one answer. When [canSubmit] is false because the previous
     * answer failed, queued backlog is held, but a question finalized in this call is still submitted so a new
     * round recovers automatically instead of staying locked behind the old error.
     */
    fun collect(
        transcript: TranscriptState,
        autoAssist: Boolean,
        contextHints: String,
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean = { true },
        vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
        recentConversationContext: String = "",
        hasConversationContext: Boolean = recentConversationContext.isNotBlank(),
        topicContextKey: String = "",
        skipSelfSpeaker: Boolean = false,
        triggerMode: SpokenTriggerMode = SpokenTriggerMode.AUTO,
        triggerWords: List<String> = SpokenTriggerWords.defaults,
        onTriggerDecision: (TriggerDecision) -> Unit = {},
        submitAnswer: (String) -> Unit,
    ): List<SpeechClassification> {
        if (!autoAssist || !transcript.active) {
            val previousConsumed = oralConsumed
            if (transcript.finalizedCount != lastBaselineCount) {
                lastBaselineCount = transcript.finalizedCount
                emit(AutoQuestionEvent(AutoQuestionEventKind.BASELINE, finalIndex = transcript.finalizedCount,
                    blockedBy = if (!autoAssist) AutoQuestionBlock.PAUSED else AutoQuestionBlock.INACTIVE))
            }
            questions.baseline(transcript.finalizedCount)
            oralConsumed = transcript.finalizedCount
            // Keep the answered-position index so pausing/resuming cannot re-answer an old question,
            // and keep manual failure bookkeeping; only clear pending fragments/topic/trigger state.
            triggerCoordinator.pause()
            triggerCoordinator.onTopicChanged(topicContextKey, cutoffFinalIndex = previousConsumed)
            return emptyList()
        }
        lastBaselineCount = Long.MIN_VALUE
        if (oralSession != null) {
            return collectOral(
                transcript,
                contextHints,
                vocabularyEntries,
                recentConversationContext,
                hasConversationContext,
                skipSelfSpeaker,
                isGenerating,
                canSubmit,
                topicContextKey,
                triggerMode,
                triggerWords,
                onTriggerDecision,
                submitAnswer,
            )
        }
        val results = questions.collectCorrected(
            transcript.finalized,
            transcript.finalizedCount,
            contextHints,
            vocabularyEntries,
            recentConversationContext,
            hasConversationContext,
            topicContextKey,
            transcript.finalizedSpeakers,
            skipSelfSpeaker,
        )
        results.forEach {
            emit(AutoQuestionEvent(AutoQuestionEventKind.CLASSIFIED, it.finalIndex, it.decision, it.reason, it.charCount,
                queueSize = questions.size))
        }
        val freshQuestion = results.any {
            it.decision == SpeechDecision.QUESTION || it.decision == SpeechDecision.JOINED_FRAGMENT_QUESTION
        }
        dispatch(isGenerating, canSubmit, submitAnswer, allowAfterError = freshQuestion)
        return results
    }

    private fun collectOral(
        transcript: TranscriptState,
        contextHints: String,
        vocabularyEntries: List<TechnicalVocabularyEntry>,
        recentConversationContext: String,
        hasConversationContext: Boolean,
        skipSelfSpeaker: Boolean,
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean,
        topicContextKey: String,
        triggerMode: SpokenTriggerMode,
        triggerWords: List<String>,
        onTriggerDecision: (TriggerDecision) -> Unit,
        submitAnswer: (String) -> Unit,
    ): List<SpeechClassification> {
        val session = oralSession ?: return emptyList()
        val results = ArrayList<SpeechClassification>()
        var triggerSubmitted = false
        val previousConsumed = oralConsumed
        triggerCoordinator.onTopicChanged(topicContextKey, cutoffFinalIndex = previousConsumed)
        val added = (transcript.finalizedCount - oralConsumed)
            .coerceIn(0, transcript.finalized.size.toLong()).toInt()
        oralConsumed = transcript.finalizedCount
        val newFinalIndices = HashSet<Long>()
        for (index in transcript.finalized.size - added until transcript.finalized.size) {
            val finalIndex = transcript.finalizedCount - (transcript.finalized.size - index) + 1
            val rawText = transcript.rawFinalizedAt(index).trim().ifBlank { transcript.finalized[index].trim() }
            val displayText = transcript.finalized[index].trim()
            if (rawText.isEmpty() && displayText.isEmpty()) continue
            val onlineSelected = displayText.isNotBlank() && displayText != rawText
            val corrected = if (onlineSelected) displayText else runCatching {
                normalizeTechnicalTerms(displayText.ifBlank { rawText }, contextHints, vocabularyEntries, recentConversationContext)
            }.getOrDefault(displayText.ifBlank { rawText }).trim()
            liveDiagnostics(LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED, finalIndex, rawText.length, "finalized",
                rawText, corrected)
            if (displayText.isNotEmpty() && displayText != rawText) {
                liveDiagnostics(LiveDiagnosticEventKind.CORRECTION_APPLIED, finalIndex,
                    kotlin.math.abs(displayText.length - rawText.length), "online_selected", rawText, displayText)
            } else if (corrected != rawText) {
                liveDiagnostics(LiveDiagnosticEventKind.CORRECTION_APPLIED, finalIndex,
                    kotlin.math.abs(corrected.length - rawText.length), "local_conservative", rawText, corrected)
            }
            val speaker = transcript.finalizedSpeakers.getOrNull(index) ?: SpeakerIdentity.UNCERTAIN
            val selfSpeaker = skipSelfSpeaker && speaker == SpeakerIdentity.SELF
            val triggerDecision = triggerCoordinator.onFinalizedUtterance(
                text = corrected,
                finalIndex = finalIndex,
                speaker = speaker,
                mode = triggerMode,
                triggerWords = triggerWords,
                inFlight = isGenerating() || triggerSubmitted,
                topicKey = topicContextKey,
                nowMs = nowMs(),
                verifiedUser = false,
            )
            if (!triggerDecision.submitted &&
                triggerDecision.reason != TriggerRejectReason.NONE &&
                triggerDecision.reason != TriggerRejectReason.MODE_AUTO &&
                triggerDecision.reason != TriggerRejectReason.NOT_TRIGGER) {
                onTriggerDecision(triggerDecision)
            }
            if (triggerDecision.submitted) {
                onTriggerDecision(triggerDecision)
                triggerSubmitted = true
                triggerCoordinator.onAnswerStarted(finalIndex)
                results += SpeechClassification(finalIndex, SpeechDecision.QUESTION,
                    QuestionReason.MANDARIN_SEMANTIC_QUESTION, triggerDecision.question.length)
                submitAnswer(triggerDecision.question)
                continue
            }
            // Trigger utterances (e.g. "OK", "OK next") must never enter the automatic question pipeline.
            if (triggerDecision.triggerText.isNotEmpty()) continue
            if (!triggerMode.usesAutomaticQuestions) continue
            val actions = session.ingest(
                text = corrected,
                nowMs = nowMs(),
                contextHints = contextHints,
                isSelfSpeaker = selfSpeaker,
                hasConversationContext = hasConversationContext,
                rawText = rawText,
            )
            newFinalIndices += finalIndex
            processedFinalTexts[finalIndex] = corrected
            rememberRecordForFinal(finalIndex, actions)
            val decision = when {
                selfSpeaker -> SpeechDecision.SELF_SPEAKER_SKIPPED
                actions.any { it is OralSessionAction.Submit || it is OralSessionAction.Update || it is OralSessionAction.Reanswer } ->
                    SpeechDecision.QUESTION
                actions.any { it is OralSessionAction.Wait } -> SpeechDecision.BUFFERED_FRAGMENT
                actions.any { it is OralSessionAction.Duplicate } -> SpeechDecision.DUPLICATE_RECENT
                actions.any { it is OralSessionAction.Ignore && it.reason == "filler" } -> SpeechDecision.FILLER
                else -> SpeechDecision.BACKGROUND
            }
            val reason = if (decision == SpeechDecision.QUESTION) QuestionReason.MANDARIN_SEMANTIC_QUESTION else QuestionReason.NONE
            results += SpeechClassification(finalIndex, decision, reason, corrected.length)
            handleOralActions(actions, finalIndex)
        }
        // In-place online corrections for already-collected finals: re-judge once without raising finalizedCount.
        if (triggerMode.usesAutomaticQuestions) for (index in transcript.finalized.indices.reversed()) {
            val finalIndex = transcript.finalizedCount - (transcript.finalized.size - index) + 1
            if (finalIndex in newFinalIndices) continue
            val previousProcessed = processedFinalTexts[finalIndex] ?: continue
            val rawText = transcript.rawFinalizedAt(index).trim().ifBlank { transcript.finalized[index].trim() }
            val displayText = transcript.finalized[index].trim()
            if (displayText.isEmpty()) continue
            val onlineSelected = displayText != rawText
            val corrected = if (onlineSelected) displayText else runCatching {
                normalizeTechnicalTerms(displayText, contextHints, vocabularyEntries, recentConversationContext)
            }.getOrDefault(displayText).trim()
            if (corrected.isEmpty() || corrected == previousProcessed) continue
            processedFinalTexts[finalIndex] = corrected
            liveDiagnostics(LiveDiagnosticEventKind.CORRECTION_APPLIED, finalIndex,
                kotlin.math.abs(corrected.length - rawText.length), "online_selected", rawText, corrected)
            val speaker = transcript.finalizedSpeakers.getOrNull(index) ?: SpeakerIdentity.UNCERTAIN
            val selfSpeaker = skipSelfSpeaker && speaker == SpeakerIdentity.SELF
            val actions = session.correctFromTranscript(
                recordId = recordByFinalIndex[finalIndex],
                correctedText = corrected,
                rawText = rawText,
                nowMs = nowMs(),
                contextHints = contextHints,
                isSelfSpeaker = selfSpeaker,
            )
            rememberRecordForFinal(finalIndex, actions)
            val decision = when {
                selfSpeaker -> SpeechDecision.SELF_SPEAKER_SKIPPED
                actions.any { it is OralSessionAction.Submit || it is OralSessionAction.Update || it is OralSessionAction.Reanswer } ->
                    SpeechDecision.QUESTION
                actions.any { it is OralSessionAction.Wait } -> SpeechDecision.BUFFERED_FRAGMENT
                actions.any { it is OralSessionAction.Duplicate } -> SpeechDecision.DUPLICATE_RECENT
                actions.any { it is OralSessionAction.Ignore && it.reason == "filler" } -> SpeechDecision.FILLER
                else -> SpeechDecision.BACKGROUND
            }
            val reason = if (decision == SpeechDecision.QUESTION) QuestionReason.MANDARIN_SEMANTIC_QUESTION else QuestionReason.NONE
            results += SpeechClassification(finalIndex, decision, reason, corrected.length)
            handleOralActions(actions, finalIndex)
        }
        if (triggerMode.usesAutomaticQuestions && !triggerSubmitted) {
            dispatchOral(isGenerating, canSubmit, submitAnswer)
        }
        return results
    }

    private fun rememberRecordForFinal(finalIndex: Long, actions: List<OralSessionAction>) {
        val id = actions.asSequence().mapNotNull { action ->
            when (action) {
                is OralSessionAction.Submit -> action.record.id
                is OralSessionAction.Update -> action.record.id
                is OralSessionAction.Reanswer -> action.record.id
                is OralSessionAction.Wait -> action.record.id
                is OralSessionAction.NeedsDetail -> action.record.id
                else -> null
            }
        }.firstOrNull()
        if (id != null) recordByFinalIndex[finalIndex] = id
    }

    private fun handleOralActions(actions: List<OralSessionAction>, finalIndex: Long?) {
        for (action in actions) {
            onOralAction(action)
            when (action) {
                is OralSessionAction.Submit -> questions.enqueueOral(action.record, finalIndex)
                is OralSessionAction.Update ->
                    if (action.previousRevision != action.record.revision) questions.enqueueOral(action.record, finalIndex)
                is OralSessionAction.Reanswer -> questions.enqueueOral(action.record, finalIndex)
                else -> Unit
            }
        }
    }

    /** Expires bounded waits / processes pending segment state for the oral session. */
    fun tickOral(
        nowMsOverride: Long? = null,
        isGenerating: () -> Boolean = { false },
        canSubmit: () -> Boolean = { true },
        submitAnswer: (String) -> Unit = {},
    ): List<OralSessionAction> {
        val session = oralSession ?: return emptyList()
        val actions = session.tick(nowMsOverride ?: nowMs())
        if (actions.isNotEmpty()) handleOralActions(actions, null)
        dispatchOral(isGenerating, canSubmit, submitAnswer)
        return actions
    }

    private fun dispatchOral(
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean,
        submitAnswer: (String) -> Unit,
    ) {
        if (questions.size == 0) return
        if (isGenerating()) {
            emitHeld(AutoQuestionBlock.GENERATING)
            return
        }
        lastHeld = null
        val item = questions.nextQueued() ?: return
        lastDispatchedDedupKey = item.dedupKey
        lastDispatchedQuestion = item
        triggerCoordinator.onAnswerStarted(item.finalIndex)
        val now = nowMs()
        val failedAt = answerFailedAtMs
        emit(AutoQuestionEvent(
            AutoQuestionEventKind.DISPATCHED,
            finalIndex = item.finalIndex,
            queueSize = questions.size,
            waitMs = (now - item.enqueuedAtMs).coerceAtLeast(0),
            sinceErrorMs = if (!canSubmit() && failedAt != null) (now - failedAt).coerceAtLeast(0) else null,
        ))
        answerFailedAtMs = null
        submitAnswer(item.prompt)
    }

    fun flushExpiredFragments(
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean = { true },
        hasConversationContext: Boolean = false,
        topicContextKey: String = "",
        submitAnswer: (String) -> Unit,
    ): SpeechClassification? {
        if (oralSession != null) {
            val actions = oralSession.tick(nowMs())
            if (actions.isNotEmpty()) handleOralActions(actions, null)
            dispatchOral(isGenerating, canSubmit, submitAnswer)
            val waitOrDetail = actions.lastOrNull()
            return when (waitOrDetail) {
                is OralSessionAction.Submit -> SpeechClassification(0, SpeechDecision.QUESTION, QuestionReason.MANDARIN_SEMANTIC_QUESTION, waitOrDetail.record.displayText.length)
                is OralSessionAction.NeedsDetail -> SpeechClassification(0, SpeechDecision.BACKGROUND, QuestionReason.NONE, waitOrDetail.record.displayText.length)
                else -> null
            }
        }
        val flushed = questions.flushExpiredFragments(hasConversationContext, topicContextKey) ?: return null
        emit(AutoQuestionEvent(AutoQuestionEventKind.CLASSIFIED, flushed.finalIndex, flushed.decision, flushed.reason,
            flushed.charCount, queueSize = questions.size))
        val freshQuestion = flushed.decision == SpeechDecision.QUESTION || flushed.decision == SpeechDecision.JOINED_FRAGMENT_QUESTION
        dispatch(isGenerating, canSubmit, submitAnswer, allowAfterError = freshQuestion)
        return flushed
    }

    fun drain(
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean = { true },
        submitAnswer: (String) -> Unit,
    ) {
        if (oralSession != null) {
            dispatchOral(isGenerating, canSubmit, submitAnswer)
        } else {
            dispatch(isGenerating, canSubmit, submitAnswer, allowAfterError = false)
        }
    }

    /** Called when the current answer failed, so its exact question key may be asked again without affecting other keys. */
    fun onAnswerFailed(dedupKey: String? = lastDispatchedDedupKey) {
        answerFailedAtMs = nowMs()
        questions.forgetDispatched(dedupKey)
        if (dedupKey == null || lastDispatchedDedupKey == dedupKey) {
            lastDispatchedDedupKey = null
        }
        lastHeld = null
        // A failed manual request restores its pending fragment and duplicate window so the user can
        // retry explicitly; automatic failures only release the last submitted trigger duplicate.
        triggerCoordinator.onAnswerFailed(restoreManual = true)
        emit(AutoQuestionEvent(AutoQuestionEventKind.ANSWER_FAILED, queueSize = questions.size,
            blockedBy = AutoQuestionBlock.ANSWER_ERROR))
    }

    /** Called when the user explicitly retries a failed answer. */
    fun onAnswerRetry() {
        val now = nowMs()
        val sinceError = answerFailedAtMs?.let { (now - it).coerceAtLeast(0) }
        answerFailedAtMs = null
        lastHeld = null
        emit(AutoQuestionEvent(AutoQuestionEventKind.RETRY_DISPATCHED, queueSize = questions.size, sinceErrorMs = sinceError))
    }

    fun onAnswerStopped(dedupKey: String? = lastDispatchedDedupKey) {
        answerFailedAtMs = null
        lastHeld = null
        questions.forgetDispatched(dedupKey)
        if (dedupKey == null || lastDispatchedDedupKey == dedupKey) {
            lastDispatchedDedupKey = null
        }
        triggerCoordinator.onAnswerFailed(restoreManual = true)
    }

    private fun dispatch(
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean,
        submitAnswer: (String) -> Unit,
        allowAfterError: Boolean,
    ) {
        if (questions.size == 0) return
        if (isGenerating()) {
            emitHeld(AutoQuestionBlock.GENERATING)
            return
        }
        val errorBlocked = !canSubmit()
        if (errorBlocked && !allowAfterError) {
            emitHeld(AutoQuestionBlock.ANSWER_ERROR)
            return
        }
        lastHeld = null
        val item = questions.nextQueued() ?: return
        lastDispatchedDedupKey = if (item.automatic) item.dedupKey else null
        triggerCoordinator.onAnswerStarted(item.finalIndex)
        val now = nowMs()
        val failedAt = answerFailedAtMs
        emit(AutoQuestionEvent(
            if (errorBlocked) AutoQuestionEventKind.RECOVERED_AFTER_ERROR else AutoQuestionEventKind.DISPATCHED,
            finalIndex = item.finalIndex,
            queueSize = questions.size,
            waitMs = (now - item.enqueuedAtMs).coerceAtLeast(0),
            sinceErrorMs = if (errorBlocked && failedAt != null) (now - failedAt).coerceAtLeast(0) else null,
        ))
        answerFailedAtMs = null
        submitAnswer(item.prompt)
    }

    /** Live collectors run on every partial update; log a hold only when its reason or queue length changes. */
    private fun emitHeld(block: AutoQuestionBlock) {
        val key = block to questions.size
        if (lastHeld == key) return
        lastHeld = key
        emit(AutoQuestionEvent(AutoQuestionEventKind.HELD, queueSize = questions.size, blockedBy = block))
    }

    private fun emit(event: AutoQuestionEvent) {
        events.addLast(event)
        while (events.size > 64) events.removeFirst()
        runCatching { diagnostics(event) }
    }
}

/** Resolves UI pipeline stage after auto-assist dispatch without masking an active request or error as NOT_QUESTION. */
internal fun resolveAutoAssistPipelineStage(
    currentStage: AssistPipelineStage,
    transcriptStage: AssistPipelineStage,
    newFinalizedSpeech: Boolean,
    generating: Boolean,
    hasAnswerError: Boolean,
    queuedQuestions: Int,
    lastDecision: SpeechDecision?,
    hasActiveQuestion: Boolean,
): AssistPipelineStage = when {
    generating -> AssistPipelineStage.ANSWER_IN_FLIGHT
    hasAnswerError -> AssistPipelineStage.ANSWER_ERROR
    newFinalizedSpeech -> when {
        queuedQuestions > 0 -> AssistPipelineStage.ANSWER_PENDING
        lastDecision == SpeechDecision.BUFFERED_FRAGMENT -> AssistPipelineStage.SPEECH_SEGMENT_READY
        lastDecision == SpeechDecision.SELF_SPEAKER_SKIPPED -> AssistPipelineStage.WAITING_FOR_SPEECH
        lastDecision == SpeechDecision.DUPLICATE_RECENT && hasActiveQuestion -> currentStage
        else -> AssistPipelineStage.NOT_QUESTION
    }
    queuedQuestions == 0 -> transcriptStage
    else -> currentStage
}

private fun normalizedSpeech(text: String) = text.lowercase().trim().trimEnd('.', '!', '?', '。', '！', '？', ',', '，')
private val chineseDiscussionPrompt = Regex("^(?:(?:那|那么|接下来|再|请|你|您)[，,\\s]*)*(?:聊一聊|聊聊|说一说|讲一讲|谈一谈|介绍一下)\\s*[^，,。！？!?\\s]")
private val chineseDefinitionQuestion = Regex("^[\\p{IsHan}a-z0-9+#._-][\\p{IsHan}a-z0-9+#._ -]{0,39}\\s*(?:是什么|有什么区别|是什么意思)$")
private val reportedSpeech = Regex(
    "知道|了解|说明|讨论|解释|介绍|弄清|理解|明白|想问|提到|提过|说过|说了|讲过|觉得|看看|听说|认为|以为|发现|总结|看过|写过|聊过|" +
        "问过|问了|问我|被问|[他她它]们?(?:说|问|讲|提)|有人(?:说|问)|别人|面试官(?:说|问)|文档.*写|书上说|不是|没|毫无|并无|无关",
)
private fun isFiller(text: String): Boolean = normalizedSpeech(text).let { it.isBlank() || it in setOf(
    "嗯", "啊", "哦", "好", "好的", "对", "是", "明白", "收到", "了解", "谢谢", "谢谢你",
    "ok", "okay", "yes", "yeah", "uh", "um", "sure", "right", "got it", "thanks", "thank you",
) }

private val candidateFirstPersonNarration = Regex(
    "^(?:我(?:当时|之前|后来|之前负责|负责|做过|用过|主要|在项目里|在公司|平时主要|大学|先自我介绍)|我们(?:团队|当时|后来|系统|主要|采用了|使用了|通过))",
)

private val mandarinSemanticInterrogative = Regex(
    "(?:怎么(?:办|处理|解决|排查|定位|优化|设计|实现|保证|防止|避免|区分|选择|理解|看待|做|扩容|降级|限流|测试|回滚|监控)|" +
        "如何(?:处理|解决|排查|定位|优化|设计|实现|保证|防止|避免|区分|选择|理解|看待|做|扩容|降级|限流|测试|回滚|监控)|" +
        "有哪些|有哪几种|哪几种|有什么(?:区别|问题|缺点|优点|坑|风险|方案|方式|机制|影响|作用|好处|坏处)|" +
        "(?:原理|底层|底层实现|核心参数|机制|流程|区别|作用|区别在)(?:是什么|有哪些|在哪)|" +
        "为什么(?:会|要|不|选|用|设计|这样))",
)

private val mandarinTopicImperative = Regex(
    "(?<!刚才)(?<!之前)(?<!已经)(?<!我先)(?:讲一下|说一下|聊一下|谈一下|介绍一下|解释一下|分析一下|总结一下|举例说明|画一下|写一下)",
)

private val mandarinHypotheticalPrompt = Regex(
    "(?:如果|假如|假设|要是|万一).{2,45}(?:怎么办|怎么处理|怎么解决|怎么保证|怎么应对|会发生什么|会怎么样|你会怎么做|如何处理|如何解决|呢)$",
)

private val englishSemanticQuestion = Regex(
    "(?:^(?:in|when|if|suppose|given|for)\\b.{2,65}\\b(?:how|what|why|which|would you|do you|can you|could you)\\b|" +
        "\\b(?:tell me about|walk me through|talk me through|what's the difference|what is the difference|how does .{1,40} work|any idea how)\\b)",
)
private val englishTopicPrompt = Regex(
    "^(?:the\\s+)?(?:principles|fundamentals|internals|architecture|working|concept|purpose|" +
        "internal\\s+(?:structure|implementation|mechanism)|underlying\\s+(?:principles?|structure|implementation|mechanism)|" +
        "implementation|mechanism|data\\s+structure)\\s+of\\s+.{2,}$",
    RegexOption.IGNORE_CASE,
)

/** "HashMap principles" / "HashMap internal structure": a short technical subject followed by a topic noun. */
private val englishTrailingTopicPrompt = Regex(
    "^(?:the\\s+)?(?:[a-z0-9][a-z0-9+#._-]*\\s+){1,4}?" +
        "(?:principles?|fundamentals|internals|internal\\s+(?:structure|implementation|mechanism|workings?)|" +
        "underlying\\s+(?:principles?|structure|implementation|mechanism)|implementation(?:\\s+details)?|" +
        "mechanism|architecture|data\\s+structure|working\\s+principles?)$",
)

/** Pronouns, possessives, courtesy and function words that make a short noun phrase a statement, not a topic prompt. */
private val englishTopicSubjectBlocker = Regex(
    "\\b(?:i|we|you|he|she|they|it|my|our|your|his|her|their|its|this|that|these|those|thanks?|please|" +
        "for|with|about|from|to|by|and|or|but|so|very|really|just|good|great|nice|bad|not|no|" +
        "discussed|explained|mentioned|covered|learned|studied|read|said|talked|know|knew)\\b",
)

private val repeatedLatinLetters = Regex("([a-z])\\1+")

/**
 * Collapses ASR letter stutter ("princiipples" -> "principles") for cue matching ONLY. Callers always try the
 * original text first, so legitimate double letters ("tell", "commit") never lose a match; the transcript itself
 * is never rewritten.
 */
private fun squeezeRepeatedLetters(value: String): String = value.replace(repeatedLatinLetters, "$1")

private fun isEnglishTopicPrompt(value: String): Boolean {
    if (englishTopicSubjectBlocker.containsMatchIn(value)) return false
    if (englishDeclarativePredicate.containsMatchIn(value)) return false
    if (englishTopicPrompt.matches(value)) return true
    if (value.split(Regex("\\s+")).size > 6) return false
    return englishTrailingTopicPrompt.matches(value)
}

/** "HashMap 的底层原理" / "Redis 持久化的实现原理": a short (mixed) technical subject followed by a topic noun. */
private val chineseTopicNounPrompt = Regex(
    "^(?:那么|那|再|请|然后)?\\s*([\\p{IsHan}a-z0-9+#._-][\\p{IsHan}a-z0-9+#._ -]{0,29}?)\\s*的?\\s*" +
        "(?:底层实现原理|底层原理|实现原理|工作原理|核心原理|设计原理|底层实现|底层数据结构|底层结构|内部结构|数据结构|" +
        "实现机制|底层机制|工作机制|原理|机制)$",
)

/** Statement markers only (function words), so technical terms containing 用/会/在 (应用层, 会话, ...) are not rejected. */
private val chineseTopicSubjectBlocker = Regex(
    "^(?:这|它|他|她)|是|了|我|咱们|你们|已经|刚才|之前|其实|所以|因为|总之",
)

private fun isChineseTopicNounPrompt(value: String): Boolean {
    if (value.none { it in '\u4E00'..'\u9FFF' }) return false
    val match = chineseTopicNounPrompt.matchEntire(value) ?: return false
    val subject = match.groupValues[1].trim()
    return subject.isNotEmpty() && !chineseTopicSubjectBlocker.containsMatchIn(subject)
}
private val englishDeclarativePredicate = Regex(
    "\\b(?:is|are|was|were|has|have|had|works?|uses?|provides?|means?|includes?|supports?|contains?|allows?|requires?)\\b",
    RegexOption.IGNORE_CASE,
)

private val incompleteLeadInPrefix = Regex(
    "^(?:如果|假如|假设|要是|万一|关于|对于|针对|比如|比如说|那如果|那关于|还有就是|在你(?:刚才提到|简历里?|这个项目|上个项目))",
)

private val incompleteLeadInSuffix = Regex(
    "(?:的话|的时候|场景下|情况下|里面|当中|中|里|以及|还有|或者|但是|然后|因为|所以|关于|对于|针对)$",
)

private val truncatedQuestionStemRegex = Regex(
    "^(?:(?:那|那么|再|请|我想|我再|先)?(?:问一下|请问一下|请教一下|问一个问题|想问一下|想了解一下|问你一下)|" +
        "(?:如果|假如|假设|要是).{0,24}(?:怎么|如何|为什么|什么|是否|能否|能不能)|" +
        "(?:what|how|why)\\s+(?:if|about|when))$",
    RegexOption.IGNORE_CASE,
)

private val englishIncompleteLeadIn = Regex(
    "^(?:if you|when you|suppose|given that|regarding|in your project|so in your|what if)\\b.*",
    RegexOption.IGNORE_CASE,
)

internal fun isTruncatedQuestionStem(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.endsWith('?') || trimmed.endsWith('？')) return false
    val norm = normalizedSpeech(trimmed)
    return norm.length <= 28 && truncatedQuestionStemRegex.matches(norm)
}

internal fun isIncompleteQuestionLeadIn(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.length > 52) return false
    if (trimmed.endsWith('?') || trimmed.endsWith('？') || trimmed.endsWith('!') || trimmed.endsWith('！')) return false
    if (candidateFirstPersonNarration.containsMatchIn(trimmed)) return false
    if (trimmed.endsWith('，') || trimmed.endsWith(',') || trimmed.endsWith('、') || trimmed.endsWith('：') || trimmed.endsWith(':')) {
        return true
    }
    val norm = normalizedSpeech(trimmed)
    if (incompleteLeadInPrefix.containsMatchIn(norm) || incompleteLeadInSuffix.containsMatchIn(norm)) return true
    if (englishIncompleteLeadIn.matches(norm) && !englishSemanticQuestion.containsMatchIn(norm)) return true
    return false
}

internal fun smartJoinFragments(first: String, second: String): String {
    val left = first.trimEnd('。', '.')
    val right = second.trim()
    if (left.isEmpty()) return right
    if (right.isEmpty()) return left
    val leftEndsAscii = left.last().let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ',' }
    val rightStartsAscii = right.first().let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    val separator = if (leftEndsAscii && rightStartsAscii) " " else ""
    return left + separator + right
}

/** Deliberately lightweight: ambiguous statements wait for a prompt or manual correction. */
internal fun isUsefulQuestion(text: String, hasConversationContext: Boolean = false): Boolean =
    !isFiller(text) && classifyQuestion(text, hasConversationContext) != QuestionReason.NONE

internal fun classifyQuestion(text: String, hasConversationContext: Boolean = false): QuestionReason {
    if (isFiller(text)) return QuestionReason.NONE
    val value = normalizedSpeech(text)
    if (text.trimEnd().endsWith('?') || text.trimEnd().endsWith('？')) return QuestionReason.QUESTION_MARK
    if (FollowUpContextResolver.isShortFollowUp(text, hasConversationContext)) {
        val isEnglish = value.any { it in 'a'..'z' } && value.none { it in '\u4E00'..'\u9FFF' }
        return if (isEnglish) QuestionReason.ENGLISH_FOLLOWUP else QuestionReason.MANDARIN_FOLLOWUP
    }
    if (!hasConversationContext && FollowUpContextResolver.isContextRequiredFollowUp(text)) {
        return QuestionReason.NONE
    }
    if (chineseDiscussionPrompt.containsMatchIn(value)) return QuestionReason.DISCUSSION_PROMPT
    if (chineseDefinitionQuestion.matches(value) && !reportedSpeech.containsMatchIn(value)) return QuestionReason.DEFINITION
    if (containsChineseComparisonQuestion(value)) return QuestionReason.COMPARISON
    if (containsRelationOrDifferenceQuestion(value)) return QuestionReason.RELATION_OR_DIFFERENCE
    val squeezed = squeezeRepeatedLetters(value)
    fun cue(regex: Regex) = regex.containsMatchIn(value) || (squeezed != value && regex.containsMatchIn(squeezed))
    if (cue(englishInterrogativeCue)) return QuestionReason.ENGLISH_INTERROGATIVE
    if (cue(englishAuxiliaryCue)) return QuestionReason.ENGLISH_AUXILIARY
    if (cue(englishImperativeCue)) return QuestionReason.ENGLISH_IMPERATIVE
    if (OralQuestionAnalyzer.isEnglishInterviewPrompt(value)) return QuestionReason.ENGLISH_SEMANTIC_QUESTION
    if (Regex("^(?:go on|continue|any alternatives|any trade.?offs|for example|an example|more details)\\b").containsMatchIn(value)) return QuestionReason.ENGLISH_FOLLOWUP
    val blockedEnglishTopic = englishTopicSubjectBlocker.containsMatchIn(value)
    if (!blockedEnglishTopic && englishTopicPrompt.matches(value) && !englishDeclarativePredicate.containsMatchIn(value)) {
        return QuestionReason.ENGLISH_SEMANTIC_QUESTION
    }
    if (!blockedEnglishTopic && (isEnglishTopicPrompt(value) || (squeezed != value && isEnglishTopicPrompt(squeezed)))) {
        return QuestionReason.ENGLISH_TOPIC_PROMPT
    }
    if (englishSemanticQuestion.containsMatchIn(value)) return QuestionReason.ENGLISH_SEMANTIC_QUESTION
    if (Regex("^(?:我们想了解一下|想了解一下|请结合|结合一个实际案例|如果让你|假设让你|你能不能|能不能请你|能否请你)").containsMatchIn(value)) return QuestionReason.MANDARIN_PROMPT
    if (Regex("^(?:那|那么|所以|再|你|您|请|能否|能不能|可以|可否|有没有|是否|为什么|为何|怎么|如何|什么|哪|谁|多少|几)").containsMatchIn(value) &&
        Regex("为什么|为何|怎么|如何|什么|哪[个些里种]|谁|多少|是否|能否|能不能|可否|有没有|[吗呢么]$|请.*(?:说|讲|谈|介绍|解释|比较|设计|实现|写|分析|举例|继续|展开)|^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)").containsMatchIn(value)) return QuestionReason.MANDARIN_INTERROGATIVE
    if (Regex("^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)|[吗呢]$").containsMatchIn(value)) return QuestionReason.MANDARIN_REQUEST
    if (!reportedSpeech.containsMatchIn(value) && !candidateFirstPersonNarration.containsMatchIn(value)) {
        if (mandarinHypotheticalPrompt.containsMatchIn(value) ||
            mandarinSemanticInterrogative.containsMatchIn(value) ||
            mandarinTopicImperative.containsMatchIn(value)
        ) {
            return QuestionReason.MANDARIN_SEMANTIC_QUESTION
        }
        if (isChineseTopicNounPrompt(value)) return QuestionReason.MANDARIN_TOPIC_PROMPT
    }
    return QuestionReason.NONE
}

private val englishInterrogativeCue = Regex("^(?:(?:and|but|so|then|also|okay|ok)[, ]+)*(?:what|why|how|when|where|which|who|whose|whom)\\b")
private val englishAuxiliaryCue = Regex("^(?:(?:and|but|so|then|also)[, ]+)*(?:can|could|would|will|do|does|did|have|has|is|are|was|were|should)\\b")
private val englishImperativeCue = Regex("^(?:please[, ]+)?(?:explain|describe|compare|discuss|design|implement|write|solve|show|tell|walk|give|elaborate|expand|clarify|justify|demonstrate|introduce)\\b")

private val comparisonEntity = "[\\p{IsHan}A-Za-z0-9+#._-]+(?:\\s+[A-Za-z0-9+#._-]+){0,3}"
private val comparisonReportedSpeech = Regex(
    "^(?:我(?:知道|了解|明白|清楚)|刚才(?:已经)?(?:讨论|提到|说过|讲过|介绍|解释)|之前(?:已经)?(?:讨论|提到|说过|讲过)|我们刚才(?:讨论|提到)).*",
)
private val chineseComparisonQuestion = Regex(
    "^($comparisonEntity)\\s*(?:和|与|跟|同|vs\\.?)\\s*($comparisonEntity)\\s*" +
        "(?:(?:之间)?(?:有什么|有啥|有何)\\s*(?:区别|差别|差异|不同|不一样)|" +
        "(?:之间)?的\\s*(?:区别|差别|差异)|" +
        "(?:之间)?\\s*(?:差在哪|怎么区分))$",
)
private val chineseComparisonRequest = Regex(
    "^(?:请)?(?:比较|对比)(?:一下|一下子)?\\s*($comparisonEntity)\\s*(?:和|与|跟|同)\\s*($comparisonEntity)$",
)

private fun containsChineseComparisonQuestion(value: String): Boolean {
    val clauses = value.split(Regex("[。.!！?？;；\\n]+"))
    return clauses.any { clause ->
        val candidate = clause.trim()
        candidate.isNotEmpty() && !comparisonReportedSpeech.containsMatchIn(candidate) &&
            !relationReported.containsMatchIn(candidate) &&
            !declarativeDifferencePredicate.containsMatchIn(candidate) &&
            (chineseComparisonQuestion.matches(candidate) || chineseComparisonRequest.matches(candidate) ||
                Regex("^这(?:两|几)种.{1,12}(?:有什么|有啥|有何).*(?:区别|差别|差异|不同)$").matches(candidate))
    }
}

private val declarativeDifferencePredicate = Regex(
    "(?:有|存在)(?:很|非常|较|挺|特别|一定|明显|显著|本质|根本|不少|一些|很多|巨大|较大|细微|诸多|一点|些)[\\p{IsHan}]{0,2}(?:的)?(?:关系|联系|区别|差别|差异|不同|不一样)",
)

// Spoken "relationship / difference" questions such as "A B 有什么关系以及不同点" where ASR may drop the
// connector or garble the technical names. Technical names are never required to be spelled correctly.
private const val relationNoun = "(?:关系|联系|区别|差别|差异|不同点|不同之处|不同|不一样|异同|优缺点|优劣|区分)"
private const val relationAsk = "(?:有什么|有啥|有何|有哪些|存在什么|存在哪些|是什么|是啥)"
private val explicitComparisonNoun = setOf("区别", "差别", "差异", "不同点", "不同之处", "异同", "优缺点", "优劣")
private val relationQuestion = Regex(
    "^(.*?)\\s*(?:之间)?\\s*(?:到底|究竟|主要|具体)?\\s*($relationAsk|的)?\\s*(?:样的)?\\s*($relationNoun)" +
        "(?:\\s*(?:以及|和|及|与|跟|还有|、|，|,|或者|或)\\s*(?:$relationAsk|的)?\\s*($relationNoun))?" +
        "\\s*(是什么|是啥|有哪些|在哪里|在哪儿|在哪|在什么地方|呢|吗|啊)?$",
)
private val relationRequestPrefix = Regex(
    "^(?:(?:那么|那|所以|再|请|你|您|麻烦|简单|可以|能不能|能否)\\s*)*" +
        "(?:解释一下|解释|说一下|说说|讲一下|讲讲|谈一下|谈谈|聊一聊|聊聊|介绍一下|介绍|分析一下|比较一下|对比一下|说明一下)?\\s*",
)
private val relationReported = Regex(
    "知道|了解|明白|清楚|讨论|提到|提过|说过|说了|讲过|听说|觉得|认为|以为|发现|总结|看过|写过|聊过|问过|问了|问我|被问|" +
        "解释过|介绍过|说明过|文档.*写|书上说|" +
        "[他她它]们?(?:说|问|讲|提)|有人(?:说|问)|别人|面试官(?:说|问)|不是|没|毫无|并无|无关",
)
private val relationStatementEnding = Regex(
    "(?:也|完全|很|非常|有点|有些|并|就|又|是|各有|有|不|无|" +
        "(?:有|存在)(?:很|非常|较|挺|特别|一定|明显|显著|本质|根本|不少|一些|很多|巨大|较大|细微|诸多|一点|些)[\\p{IsHan}]{0,2})$",
)
private val relationConnector = Regex("\\S\\s*(?:和|与|跟|同|及|以及|还有|、|vs\\.?|versus|/)\\s*\\S")
private val relationDemonstrative = Regex("^(?:这两|这几|这三|两者|二者|三者|它们|它俩|这俩|这些|前者|后者)")
private val relationClauseBlocker = Regex("虽然|但是|因为|所以|如果|可是|不过|而且|并且|需要|使用|采用|用于|已经|刚才|之前|我们|你好")
private val asciiTechToken = Regex("[a-z][a-z0-9+#._-]*")

private fun containsRelationOrDifferenceQuestion(value: String): Boolean =
    value.split(Regex("[。.!！?？;；\\n]+")).any { clause ->
        val trimmed = clause.trim()
        trimmed.isNotEmpty() && !relationReported.containsMatchIn(trimmed) &&
            (isRelationClause(trimmed) || trimmed.substringAfterLast('，').substringAfterLast(',').trim().let {
                it != trimmed && it.isNotEmpty() && isRelationClause(it)
            })
    }

private fun isCompactTopicList(subject: String): Boolean {
    val commaParts = subject.split('，', ',').map { it.trim() }
    if (commaParts.size in 2..4 && commaParts.all { it.length in 1..20 && !relationClauseBlocker.containsMatchIn(it) }) {
        return true
    }
    if (subject.contains('，') || subject.contains(',')) return false
    val spaceParts = subject.split(Regex("\\s+")).filter { it.isNotEmpty() }
    return spaceParts.size in 2..5 && spaceParts.all { it.length in 1..16 && !relationClauseBlocker.containsMatchIn(it) }
}

private fun isRelationClause(candidate: String): Boolean {
    val match = relationQuestion.matchEntire(candidate) ?: return false
    val subject = match.groupValues[1].replace(relationRequestPrefix, "").trim()
    if (subject.isEmpty() || subject.length > 60 || relationStatementEnding.containsMatchIn(subject)) return false
    val compactList = isCompactTopicList(subject)
    if ((subject.contains('，') || subject.contains(',')) && !compactList) return false
    val interrogative = match.groupValues[2].let { it.isNotEmpty() && it != "的" } || match.groupValues[5].isNotEmpty()
    val tokens = asciiTechToken.findAll(subject).count()
    val twoEntities = relationConnector.containsMatchIn(subject) || compactList
    val demonstrative = relationDemonstrative.containsMatchIn(subject)
    return if (interrogative) {
        twoEntities || demonstrative || tokens >= 2
    } else {
        // Nominal form ("A 和 B 的异同 / 关系和区别"): reject bare adjectival 不同/不一样 or vague X和Y的关系.
        val noun1 = match.groupValues[3]
        val noun2 = match.groupValues[4]
        val hasExplicitComparisonNoun = noun1 in explicitComparisonNoun || noun2 in explicitComparisonNoun
        hasExplicitComparisonNoun && (twoEntities || demonstrative || tokens >= 2)
    }
}

private val relationTailFragment = Regex(
    "^(?:之间|两者之间|二者之间)?\\s*(?:到底|究竟|主要|具体)?\\s*(?:$relationAsk|的)\\s*(?:样的)?\\s*$relationNoun" +
        "(?:\\s*(?:以及|和|及|与|跟|还有|、|，|,|或者|或)\\s*(?:$relationAsk|的)?\\s*$relationNoun)?" +
        "\\s*(?:是什么|是啥|有哪些|在哪里|在哪儿|在哪|在什么地方|呢|吗|啊)?$",
)

internal fun isRelationTailFragment(text: String): Boolean = relationTailFragment.matches(normalizedSpeech(text))

private val corePunctuation = Regex("[\\s,.!?;:'\"()\\[\\]{}<>，。！？；：、“”‘’（）《》【】…·~`-]+")
private val coreRequestPrefix = Regex(
    "^(?:那么|那|所以|再|请|你|您|麻烦|简单)*" +
        "(?:解释一下|解释|说一下|说说|讲一下|讲讲|谈一下|谈谈|聊一聊|聊聊|介绍一下|介绍|分析一下|比较一下|对比一下|说明一下)?",
)
private val coreFunctionWords = Regex("之间|两者|二者|以及|及|和|与|跟|的|一下")
private val coreTrailingParticles = Regex("[呢吗啊呀]+$")
private val coreNumerals = Regex("[0-9一二三四五六七八九十]")
private val hanChar = Regex("\\p{IsHan}")
private val latinChar = Regex("[a-z0-9]")
private const val MIN_DUPLICATE_CORE = 6

/** Text-free comparable core used only in memory to detect the interviewer repeating the same question. */
internal fun questionCore(text: String): String = text.lowercase()
    .replace(corePunctuation, "")
    .replaceFirst(coreRequestPrefix, "")
    .replace(coreFunctionWords, "")
    .replace(coreTrailingParticles, "")

internal fun isSameQuestion(a: String, b: String): Boolean {
    if (a.length < MIN_DUPLICATE_CORE || b.length < MIN_DUPLICATE_CORE) return false
    if (a == b) return true
    // Distinct versions/ordinals (e.g. HTTP 1.1 vs 2, 第一个项目 vs 第二个项目) are never the same question.
    if (extractMatches(a, coreNumerals) != extractMatches(b, coreNumerals)) return false
    if (similarity(a, b) < 0.82) return false
    val hanA = extractMatches(a, hanChar)
    val hanB = extractMatches(b, hanChar)
    if ((hanA.isNotEmpty() || hanB.isNotEmpty()) && similarity(hanA, hanB) < 0.87) return false
    val latinA = extractMatches(a, latinChar)
    val latinB = extractMatches(b, latinChar)
    if ((latinA.isNotEmpty() || latinB.isNotEmpty()) && similarity(latinA, latinB) < 0.80) return false
    return true
}

private fun extractMatches(text: String, regex: Regex): String =
    regex.findAll(text).joinToString("") { it.value }

private fun similarity(a: String, b: String): Double {
    if (a == b) return 1.0
    val longest = maxOf(a.length, b.length)
    if (longest == 0) return 1.0
    return 1.0 - levenshtein(a, b).toDouble() / longest
}

private fun levenshtein(a: String, b: String): Int {
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
        }
        val swap = previous; previous = current; current = swap
    }
    return previous[b.length]
}
