package com.interviewassistant.android

/** LIVE-19 trigger modes. AUTO keeps the existing automatic interview-question path only. */
internal enum class SpokenTriggerMode(val wire: String) {
    AUTO("auto"),
    SPOKEN_TRIGGER("spoken_trigger"),
    HYBRID("hybrid");

    val usesSpokenTrigger: Boolean get() = this != AUTO
    val usesAutomaticQuestions: Boolean get() = this != SPOKEN_TRIGGER

    companion object {
        fun parse(value: String?): SpokenTriggerMode = entries.firstOrNull {
            it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true)
        } ?: HYBRID
    }
}

internal object SpokenTriggerWords {
    val defaults: List<String> = listOf(
        "OK", "Okay", "Sure", "Well", "Let me think",
        "好的", "好", "嗯", "行", "我想一下", "让我想一下",
    )
    private const val MAX_WORDS = 24
    private const val MAX_LENGTH = 40

    fun parse(raw: String?): List<String> {
        if (raw == null) return defaults
        val parsed = raw.split(',', '\n', ';', '；', '、', '|')
            .map { it.trim().trimEnd('。', '.', '!', '！', '?', '？') }
            .filter { it.isNotEmpty() && it.length <= MAX_LENGTH }
            .distinctBy { it.lowercase() }
            .take(MAX_WORDS)
        return parsed.ifEmpty { defaults }
    }

    fun format(words: List<String>): String = parse(words.joinToString(",")).joinToString(", ")
}

internal data class SpokenTriggerParseResult(
    val triggered: Boolean,
    val remainder: String = "",
    val matchedTrigger: String = "",
    val falseTriggerReason: String = "",
)

/**
 * Pure spoken-trigger parser. Trigger words are user-editable; matching is prefix/whole-utterance
 * based, case-insensitive for Latin text, and strips every leading trigger from the remaining question.
 */
internal object SpokenTriggerParser {
    private val acknowledgementTriggers = setOf(
        "ok", "okay", "sure", "right", "yes", "yeah", "好的", "好", "行", "嗯", "对", "明白",
    )
    private val nextAcknowledgement = Regex(
        "^(?:next(?:\\s+(?:question|one|topic|part))?|let'?s\\s+move\\s+on|moving\\s+on|go\\s+on|continue|下一个|下一题|下个问题|继续|我们继续|继续下一个)(?:\\s+(?:please|pls|thanks|thank\\s+you|then))?[\\s,，.。!！?？]*$",
        RegexOption.IGNORE_CASE,
    )
    private val fillerOnly = Regex(
        "^(?:um+|uh+|er+|ah+|嗯+|啊+|呃+|额+|oh+|ok(?:ay)?|sure|well|right|thanks?|thank\\s+you|好的?|行|谢谢)[\\s,，.。!！?？~～]*$",
        RegexOption.IGNORE_CASE,
    )
    private val leadingSeparators = Regex("^[\\s,，.。、;；:：!！?？~～-]+")
    private val trailingSeparators = Regex("[\\s,，、;；:：~～-]+$")

    private fun normalizeForMatch(value: String): String = value.trim().trimEnd('.', '!', '。', '！', ',', '，').trim()

    private fun escape(value: String): String = Regex.escape(value)

    private fun matchesAt(text: String, trigger: String): Boolean {
        if (text.isEmpty() || trigger.isEmpty()) return false
        val asciiTrigger = trigger.any { it in 'a'..'z' || it in 'A'..'Z' }
        if (!asciiTrigger) {
            return text.startsWith(trigger, ignoreCase = true)
        }
        val regex = Regex("^${escape(trigger)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        return regex.containsMatchIn(text)
    }

    fun parse(text: String, triggerWords: List<String>): SpokenTriggerParseResult {
        var working = text.trim()
        if (working.isEmpty()) return SpokenTriggerParseResult(false)
        val words = triggerWords.map { normalizeForMatch(it) }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
        if (words.isEmpty()) return SpokenTriggerParseResult(false)
        var matched = ""
        var strippedAny = false
        while (true) {
            working = working.replaceFirst(leadingSeparators, "")
            val hit = words.firstOrNull { matchesAt(working, it) } ?: break
            matched = if (matched.isEmpty()) hit else matched
            working = working.substring(hit.length).replaceFirst(leadingSeparators, "")
            strippedAny = true
        }
        if (!strippedAny) return SpokenTriggerParseResult(false)
        val remainder = working.replace(trailingSeparators, "").trim()
        val normalizedMatched = matched.lowercase()
        val falseReason = when {
            remainder.isNotEmpty() && nextAcknowledgement.matches(remainder.trim()) -> "next_acknowledgement"
            remainder.isNotEmpty() && Regex("^(?:next|下一个|下一题)", RegexOption.IGNORE_CASE).containsMatchIn(remainder) &&
                acknowledgementTriggers.contains(normalizedMatched) -> "next_acknowledgement"
            else -> ""
        }
        return SpokenTriggerParseResult(true, remainder, matched, falseReason)
    }

    fun isAcknowledgementTrigger(trigger: String): Boolean =
        trigger.trim().lowercase() in acknowledgementTriggers

    fun isMeaningfulRemainder(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (fillerOnly.matches(trimmed)) return false
        return trimmed.any { it.isLetterOrDigit() || it.code > 127 }
    }
}

internal enum class TriggerRejectReason {
    NONE, MODE_AUTO, NOT_TRIGGER, NOT_USER, FALSE_TRIGGER, NO_PENDING_FRAGMENT,
    EMPTY_REQUEST, DUPLICATE, CONCURRENT, STALE, MANUAL_DISABLED,
}

internal data class TriggerDecision(
    val submitted: Boolean,
    val question: String = "",
    val triggerText: String = "",
    val matchedTrigger: String = "",
    val reason: TriggerRejectReason = TriggerRejectReason.NONE,
    val usedPendingFragment: Boolean = false,
    val sourceFinalIndex: Long? = null,
    val source: String = "",
)

private data class PendingTriggerFragment(
    val finalIndex: Long?,
    val text: String,
    val topicKey: String,
    val receivedAtMs: Long,
)

/**
 * LIVE-19 production coordinator:
 * - Keeps only bounded in-memory complete interviewer fragments (never persisted/uploaded by itself).
 * - Accepts a spoken trigger only from a verified user (voiceprint SELF / local mic) or a conservative
 *   non-acknowledgement thinking phrase for an uncertain speaker; interviewer OK/OK next never triggers.
 * - Consumes the latest complete unanswered fragment, rejects stale/cross-topic/empty/duplicate/concurrent
 *   requests, and strips trigger words from the submitted question.
 */
internal class SpokenTriggerCoordinator(
    private val fragmentTtlMs: Long = 120_000L,
    private val duplicateWindowMs: Long = 8_000L,
) {
    private val lock = Any()
    private val pending = ArrayDeque<PendingTriggerFragment>()
    private var topicKey: String = ""
    private var lastTriggerFingerprint: String = ""
    private var lastTriggerAtMs: Long = 0L
    private var lastConsumedFinalIndex: Long? = null
    private val recentQuestions = ArrayDeque<Pair<String, Long>>()
    private var lastSubmittedQuestion: String? = null
    private var lastManual: ManualRequest? = null

    private data class ManualRequest(
        val question: String,
        val finalIndex: Long?,
        val previousConsumed: Long?,
        val topicKey: String,
        val receivedAtMs: Long,
        val restorePending: Boolean,
    )

    fun reset() = synchronized(lock) {
        pending.clear()
        topicKey = ""
        lastTriggerFingerprint = ""
        lastTriggerAtMs = 0L
        lastConsumedFinalIndex = null
        recentQuestions.clear()
        lastSubmittedQuestion = null
        lastManual = null
    }

    fun lastConsumedFinalIndex(): Long? = synchronized(lock) { lastConsumedFinalIndex }

    /**
     * Pauses collection without forgetting answered transcript positions: pending fragments, topic
     * and trigger bookkeeping are cleared so an old question is never re-answered after resume,
     * while [lastConsumedFinalIndex] (and an in-flight manual request for failure restore) stays.
     */
    fun pause() = synchronized(lock) {
        pending.clear()
        lastTriggerFingerprint = ""
        lastTriggerAtMs = 0L
    }

    fun markConsumed(finalIndex: Long?) = synchronized(lock) {
        if (finalIndex == null) return@synchronized
        lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, finalIndex)
        pending.removeAll { it.finalIndex != null && it.finalIndex <= finalIndex }
    }

    /** Allows an immediate manual retry after the same manual answer failed or was stopped. */
    fun onManualAnswerFailed() = onAnswerFailed(restoreManual = true)

    /** Clears retry bookkeeping once an answer completed successfully; duplicate suppression stays. */
    fun onAnswerCompleted() = synchronized(lock) {
        lastManual = null
        lastSubmittedQuestion = null
    }

    /**
     * Called when an answer request fails or is stopped. A failed manual request releases its
     * duplicate-window entry and restores the pending fragment (and consumed index) so the user can
     * retry it explicitly; automatic failures only release the last submitted trigger duplicate.
     */
    fun onAnswerFailed(restoreManual: Boolean = false) = synchronized(lock) {
        val manual = lastManual
        if (restoreManual && manual != null) {
            recentQuestions.removeAll { it.first == normalizeQuestionKey(manual.question) }
            if (manual.finalIndex != null) {
                lastConsumedFinalIndex = manual.previousConsumed
                pending.removeAll { it.finalIndex != null && it.finalIndex == manual.finalIndex }
                if (manual.restorePending) {
                    pending.addFirst(
                        PendingTriggerFragment(
                            manual.finalIndex,
                            manual.question,
                            manual.topicKey,
                            manual.receivedAtMs,
                        ),
                    )
                    while (pending.size > MAX_PENDING_FRAGMENTS) pending.removeLast()
                }
            }
        }
        lastSubmittedQuestion?.let { recentQuestions.removeAll { entry -> entry.first == normalizeQuestionKey(it) } }
        lastSubmittedQuestion = null
        lastTriggerFingerprint = ""
        lastTriggerAtMs = 0L
        lastManual = null
    }

    fun onTopicChanged(newTopicKey: String, cutoffFinalIndex: Long? = null) = synchronized(lock) {
        if (newTopicKey != topicKey) {
            topicKey = newTopicKey
            pending.clear()
            // Transcript entries that existed before the topic change belong to the old topic and
            // are never eligible for manual fallback after switching topics.
            if (cutoffFinalIndex != null) {
                lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, cutoffFinalIndex)
            }
        }
    }

    fun latestPendingText(nowMs: Long): String? = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        pending.lastOrNull()?.text
    }

    fun latestPendingFinalIndex(nowMs: Long): Long? = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        pending.lastOrNull()?.finalIndex
    }

    /** Manual transcript fallback accepts only complete, non-filler interviewer fragments. */
    fun isCompleteFragmentForManual(text: String): Boolean {
        val cleaned = cleanFragment(text)
        return cleaned.isNotEmpty() && !isFillerOnly(cleaned) && isCompleteFragment(cleaned)
    }

    fun pendingCount(nowMs: Long): Int = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        pending.size
    }

    /**
     * Stores a complete interviewer fragment that has not been answered. Automatic-mode ignored
     * statements/topics are intentionally kept so a later spoken trigger can answer them.
     */
    fun observeInterviewerFragment(
        text: String,
        finalIndex: Long?,
        speaker: SpeakerIdentity,
        topicKey: String,
        nowMs: Long,
        isSelfSpeaker: Boolean = speaker == SpeakerIdentity.SELF,
    ): Boolean = synchronized(lock) {
        if (isSelfSpeaker || speaker == SpeakerIdentity.SELF) return@synchronized false
        if (this.topicKey.isNotBlank() && this.topicKey != topicKey) {
            pending.clear()
        }
        this.topicKey = topicKey
        pruneExpiredLocked(nowMs)
        val cleaned = cleanFragment(text)
        if (cleaned.isEmpty() || isFillerOnly(cleaned) || !isCompleteFragment(cleaned)) return@synchronized false
        val consumed = lastConsumedFinalIndex
        if (finalIndex != null && consumed != null && finalIndex <= consumed) return@synchronized false
        pending.removeAll { it.finalIndex != null && finalIndex != null && it.finalIndex == finalIndex }
        pending.addLast(PendingTriggerFragment(finalIndex, cleaned, topicKey, nowMs))
        while (pending.size > MAX_PENDING_FRAGMENTS) pending.removeFirst()
        true
    }

    /** Called when any answer (automatic or manual) is dispatched for [finalIndex]. */
    fun onAnswerStarted(finalIndex: Long?) = synchronized(lock) {
        if (finalIndex == null) return@synchronized
        lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, finalIndex)
        pending.removeAll { it.finalIndex != null && it.finalIndex <= finalIndex }
    }

    /**
     * Handles one finalized playback transcript entry. Trigger words spoken by the interviewer are
     * rejected; non-trigger interviewer entries become pending fragments (including topics auto mode
     * would ignore). [verifiedUser] is true only for the explicit local-mic channel/known user speech.
     */
    fun onFinalizedUtterance(
        text: String,
        finalIndex: Long?,
        speaker: SpeakerIdentity,
        mode: SpokenTriggerMode,
        triggerWords: List<String>,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long,
        verifiedUser: Boolean = false,
    ): TriggerDecision {
        if (mode == SpokenTriggerMode.AUTO) {
            if (speaker != SpeakerIdentity.SELF && !verifiedUser) {
                observeInterviewerFragment(text, finalIndex, speaker, topicKey, nowMs)
            }
            return TriggerDecision(false, reason = TriggerRejectReason.MODE_AUTO)
        }
        val userIsKnown = verifiedUser || speaker == SpeakerIdentity.SELF
        val parsed = SpokenTriggerParser.parse(text, triggerWords)
        if (parsed.triggered && parsed.falseTriggerReason.isNotBlank()) {
            // Interviewer acknowledgement like "OK, next question" must never become a pending fragment.
            return TriggerDecision(false, triggerText = text, matchedTrigger = parsed.matchedTrigger,
                reason = TriggerRejectReason.FALSE_TRIGGER, sourceFinalIndex = finalIndex,
                source = if (verifiedUser) "local_mic" else "playback")
        }
        if (!userIsKnown) {
            if (speaker == SpeakerIdentity.OTHER) {
                // The interviewer's playback stream never triggers, even for thinking-style trigger words.
                // Their complete questions/statements stay eligible as pending fragments for a later user trigger.
                observeInterviewerFragment(text, finalIndex, speaker, topicKey, nowMs)
                return TriggerDecision(
                    false,
                    reason = if (parsed.triggered) TriggerRejectReason.NOT_USER else TriggerRejectReason.NOT_TRIGGER,
                    sourceFinalIndex = finalIndex,
                )
            }
            // UNCERTAIN speaker: acknowledge-style words never trigger; a meaningful remainder may still
            // act as a user trigger when voiceprint attribution is unavailable.
            if (!parsed.triggered || SpokenTriggerParser.isAcknowledgementTrigger(parsed.matchedTrigger)) {
                // Interviewer / uncertain speakers never trigger with acknowledgement words, but their
                // complete questions remain eligible as the pending fragment for a later user trigger.
                observeInterviewerFragment(text, finalIndex, speaker, topicKey, nowMs)
            }
            if (!parsed.triggered) {
                return TriggerDecision(false, reason = TriggerRejectReason.NOT_TRIGGER,
                    sourceFinalIndex = finalIndex)
            }
            if (SpokenTriggerParser.isAcknowledgementTrigger(parsed.matchedTrigger) ||
                (parsed.remainder.isNotEmpty() && !SpokenTriggerParser.isMeaningfulRemainder(parsed.remainder))) {
                // Do not mark triggerText as consumed for non-user speech: Hybrid's automatic pipeline
                // must still see a misattributed interviewer question such as "OK, how does X work?".
                return TriggerDecision(false, reason = TriggerRejectReason.NOT_USER,
                    sourceFinalIndex = finalIndex)
            }
        } else if (!parsed.triggered) {
            return TriggerDecision(false, reason = TriggerRejectReason.NOT_TRIGGER,
                sourceFinalIndex = finalIndex)
        }
        return triggerLocked(
            parsed = parsed,
            rawText = text,
            source = if (verifiedUser) "local_mic" else "playback",
            finalIndex = finalIndex,
            mode = mode,
            inFlight = inFlight,
            topicKey = topicKey,
            nowMs = nowMs,
        )
    }

    /** Explicit local microphone trigger channel (user audio is processed locally and never stored). */
    fun onVerifiedUserTrigger(
        text: String,
        mode: SpokenTriggerMode,
        triggerWords: List<String>,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long,
        source: String = "local_mic",
    ): TriggerDecision {
        if (mode == SpokenTriggerMode.AUTO) return TriggerDecision(false, reason = TriggerRejectReason.MODE_AUTO)
        val parsed = SpokenTriggerParser.parse(text, triggerWords)
        if (!parsed.triggered) return TriggerDecision(false, reason = TriggerRejectReason.NOT_TRIGGER)
        if (parsed.falseTriggerReason.isNotBlank()) {
            return TriggerDecision(false, triggerText = text, matchedTrigger = parsed.matchedTrigger,
                reason = TriggerRejectReason.FALSE_TRIGGER, source = source)
        }
        return triggerLocked(
            parsed = parsed, rawText = text, source = source, finalIndex = null,
            mode = mode, inFlight = inFlight, topicKey = topicKey, nowMs = nowMs,
        )
    }

    /**
     * Standalone immediate-answer fallback button: no trigger word required. Works in every mode
     * (including AUTO) because it is an explicit user action; it consumes the latest complete
     * unanswered fragment, including topics the automatic pipeline ignored.
     */
    fun onManualImmediateAnswer(
        mode: SpokenTriggerMode,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long,
    ): TriggerDecision = synchronized(lock) {
        if (inFlight) return@synchronized TriggerDecision(false, reason = TriggerRejectReason.CONCURRENT,
            source = "manual")
        if (this.topicKey.isNotBlank() && this.topicKey != topicKey) pending.clear()
        this.topicKey = topicKey
        pruneExpiredLocked(nowMs)
        val fragment = pending.lastOrNull()
            ?: return@synchronized TriggerDecision(false, reason = TriggerRejectReason.NO_PENDING_FRAGMENT,
                source = "manual")
        val consumed = lastConsumedFinalIndex
        if (fragment.finalIndex != null && consumed != null && fragment.finalIndex <= consumed) {
            pending.removeAll { it === fragment }
            return@synchronized TriggerDecision(false, reason = TriggerRejectReason.STALE,
                source = "manual")
        }
        pending.removeAll { it === fragment }
        val question = cleanFragment(fragment.text)
        if (question.isEmpty()) return@synchronized TriggerDecision(false, reason = TriggerRejectReason.EMPTY_REQUEST)
        if (isRecentDuplicateLocked(question, nowMs)) {
            return@synchronized TriggerDecision(false, question = question,
                reason = TriggerRejectReason.DUPLICATE, source = "manual")
        }
        rememberQuestionLocked(question, nowMs)
        lastManual = ManualRequest(
            question = question,
            finalIndex = fragment.finalIndex,
            previousConsumed = consumed,
            topicKey = topicKey,
            receivedAtMs = fragment.receivedAtMs,
            restorePending = true,
        )
        fragment.finalIndex?.let { lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, it) }
        TriggerDecision(true, question = question, reason = TriggerRejectReason.NONE,
            usedPendingFragment = true, sourceFinalIndex = fragment.finalIndex, source = "manual")
    }

    /**
     * Explicit manual question (typed on the main screen or the latest unanswered transcript):
     * bypasses automatic classification, semantic skipping and trigger-mode gating, while still
     * rejecting busy/duplicate/stale/empty requests.
     */
    fun onManualQuestion(
        question: String,
        finalIndex: Long?,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long,
    ): TriggerDecision = synchronized(lock) {
        if (inFlight) return@synchronized TriggerDecision(false, question = question,
            reason = TriggerRejectReason.CONCURRENT, source = "manual", sourceFinalIndex = finalIndex)
        if (this.topicKey.isNotBlank() && this.topicKey != topicKey) pending.clear()
        this.topicKey = topicKey
        pruneExpiredLocked(nowMs)
        val cleaned = cleanFragment(question)
        if (cleaned.isEmpty()) return@synchronized TriggerDecision(false, reason = TriggerRejectReason.EMPTY_REQUEST,
            source = "manual")
        val consumed = lastConsumedFinalIndex
        if (finalIndex != null && consumed != null && finalIndex <= consumed) {
            return@synchronized TriggerDecision(false, question = cleaned, reason = TriggerRejectReason.STALE,
                source = "manual", sourceFinalIndex = finalIndex)
        }
        if (isRecentDuplicateLocked(cleaned, nowMs)) {
            return@synchronized TriggerDecision(false, question = cleaned, reason = TriggerRejectReason.DUPLICATE,
                source = "manual", sourceFinalIndex = finalIndex)
        }
        rememberQuestionLocked(cleaned, nowMs)
        lastManual = ManualRequest(
            question = cleaned,
            finalIndex = finalIndex,
            previousConsumed = consumed,
            topicKey = topicKey,
            receivedAtMs = nowMs,
            restorePending = finalIndex != null,
        )
        if (finalIndex != null) {
            lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, finalIndex)
            pending.removeAll { it.finalIndex != null && it.finalIndex <= finalIndex }
        }
        TriggerDecision(true, question = cleaned, reason = TriggerRejectReason.NONE,
            usedPendingFragment = false, sourceFinalIndex = finalIndex, source = "manual")
    }

    private fun triggerLocked(
        parsed: SpokenTriggerParseResult,
        rawText: String,
        source: String,
        finalIndex: Long?,
        mode: SpokenTriggerMode,
        inFlight: Boolean,
        topicKey: String,
        nowMs: Long,
    ): TriggerDecision = synchronized(lock) {
        if (mode == SpokenTriggerMode.AUTO) {
            return@synchronized TriggerDecision(false, reason = TriggerRejectReason.MODE_AUTO)
        }
        if (inFlight) return@synchronized TriggerDecision(false, triggerText = rawText,
            matchedTrigger = parsed.matchedTrigger, reason = TriggerRejectReason.CONCURRENT,
            source = source, sourceFinalIndex = finalIndex)
        if (this.topicKey.isNotBlank() && this.topicKey != topicKey) pending.clear()
        this.topicKey = topicKey
        pruneExpiredLocked(nowMs)
        val fragment = pending.lastOrNull()
        val consumed = lastConsumedFinalIndex
        if (fragment != null && fragment.finalIndex != null && consumed != null && fragment.finalIndex <= consumed) {
            pending.removeAll { it === fragment }
            return@synchronized TriggerDecision(false, triggerText = rawText,
                matchedTrigger = parsed.matchedTrigger, reason = TriggerRejectReason.STALE,
                source = source, sourceFinalIndex = finalIndex)
        }
        val remainder = parsed.remainder.trim()
        val meaningfulRemainder = SpokenTriggerParser.isMeaningfulRemainder(remainder)
        val inherit = fragment != null && meaningfulRemainder && shouldInheritFragment(remainder)
        val question = when {
            !meaningfulRemainder && fragment == null -> return@synchronized TriggerDecision(false,
                triggerText = rawText, matchedTrigger = parsed.matchedTrigger,
                reason = TriggerRejectReason.NO_PENDING_FRAGMENT, source = source, sourceFinalIndex = finalIndex)
            !meaningfulRemainder -> cleanFragment(fragment!!.text)
            fragment == null -> cleanFragment(remainder)
            inherit -> cleanFragment("${fragment.text} $remainder")
            else -> cleanFragment(remainder)
        }
        if (question.isEmpty()) return@synchronized TriggerDecision(false, triggerText = rawText,
            matchedTrigger = parsed.matchedTrigger, reason = TriggerRejectReason.EMPTY_REQUEST,
            source = source, sourceFinalIndex = finalIndex)
        val rawNormalized = cleanFragment(rawText).lowercase()
        val matchedLower = parsed.matchedTrigger.lowercase()
        val fingerprint = "$matchedLower|$rawNormalized|$question|$finalIndex"
        if (nowMs - lastTriggerAtMs in 0..duplicateWindowMs) {
            val sameUtteranceAndQuestion = lastTriggerFingerprint.startsWith("$matchedLower|$rawNormalized|$question|")
            if (sameUtteranceAndQuestion || isRecentDuplicateLocked(question, nowMs)) {
                return@synchronized TriggerDecision(false, question = question, triggerText = rawText,
                    matchedTrigger = parsed.matchedTrigger, reason = TriggerRejectReason.DUPLICATE,
                    source = source, sourceFinalIndex = finalIndex)
            }
        }
        if (fragment != null && (!meaningfulRemainder || inherit)) {
            pending.removeAll { it === fragment }
            fragment.finalIndex?.let { lastConsumedFinalIndex = maxOf(lastConsumedFinalIndex ?: Long.MIN_VALUE, it) }
        }
        lastTriggerFingerprint = fingerprint
        lastTriggerAtMs = nowMs
        lastSubmittedQuestion = question
        rememberQuestionLocked(question, nowMs)
        TriggerDecision(true, question = question, triggerText = rawText,
            matchedTrigger = parsed.matchedTrigger, reason = TriggerRejectReason.NONE,
            usedPendingFragment = fragment != null && (!meaningfulRemainder || inherit),
            sourceFinalIndex = finalIndex, source = source)
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        pending.removeAll { nowMs - it.receivedAtMs > fragmentTtlMs }
        while (recentQuestions.isNotEmpty() && nowMs - recentQuestions.first().second > duplicateWindowMs * 4) {
            recentQuestions.removeFirst()
        }
    }

    private fun normalizeQuestionKey(question: String): String =
        question.lowercase().replace(Regex("\\s+"), " ").trim()

    private fun isRecentDuplicateLocked(question: String, nowMs: Long): Boolean {
        val normalized = normalizeQuestionKey(question)
        return recentQuestions.any { (old, at) -> nowMs - at <= duplicateWindowMs && old == normalized }
    }

    private fun rememberQuestionLocked(question: String, nowMs: Long) {
        val normalized = normalizeQuestionKey(question)
        recentQuestions.addLast(normalized to nowMs)
        while (recentQuestions.size > 8) recentQuestions.removeFirst()
    }

    private fun shouldInheritFragment(remainder: String): Boolean {
        val trimmed = remainder.trim()
        if (trimmed.isEmpty()) return false
        if (FollowUpContextResolver.isShortFollowUp(trimmed, hasConversationContext = true)) return true
        if (FollowUpContextResolver.isContextRequiredFollowUp(trimmed)) return true
        return Regex("^(?:and|but|so|what\\s+about|how\\s+about)\\b|^(?:那|那么|还有|为什么|怎么|如何|具体)", RegexOption.IGNORE_CASE)
            .containsMatchIn(trimmed) && trimmed.length <= 48
    }

    private fun cleanFragment(text: String): String = text.trim()
        .replace(Regex("^[\\s,，.。、;；:：!！?？~～-]+"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun isFillerOnly(text: String): Boolean = text.lowercase().let { normalized ->
        normalized in setOf(
            "嗯", "啊", "哦", "好", "好的", "对", "是", "明白", "收到", "了解", "谢谢", "ok", "okay",
            "yes", "yeah", "uh", "um", "sure", "right", "got it", "thanks", "thank you",
        ) || Regex("^(?:ok|okay|yes|yeah|sure|right|well|uh+|um+|好的|好|行|嗯|啊)[\\s,.，。!！?？]*$",
            RegexOption.IGNORE_CASE).matches(normalized)
    }

    private fun isCompleteFragment(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (isTruncatedQuestionStem(trimmed)) return false
        if (trimmed.endsWith(',') || trimmed.endsWith('，') || trimmed.endsWith('、') || trimmed.endsWith(':')) return false
        if (isIncompleteQuestionLeadIn(trimmed)) return false
        if (trimmed.last() in charArrayOf('?', '？', '.', '。', '!', '！')) return true
        val words = trimmed.split(Regex("\\s+")).filter(String::isNotBlank)
        val cjkChars = trimmed.count { it in '\u4E00'..'\u9FFF' }
        return words.size >= 3 || cjkChars >= 8 || trimmed.length >= 12
    }

    companion object {
        private const val MAX_PENDING_FRAGMENTS = 6
    }
}

/** Standalone pure helper so production tests can assert mode gating without Android runtime. */
internal object SpokenTriggerModePolicy {
    fun shouldUseAutomaticQuestions(mode: SpokenTriggerMode): Boolean = mode.usesAutomaticQuestions
    fun shouldUseSpokenTriggers(mode: SpokenTriggerMode): Boolean = mode.usesSpokenTrigger
    fun shouldStartLocalMicTrigger(mode: SpokenTriggerMode, consent: Boolean): Boolean =
        mode.usesSpokenTrigger && consent
}
