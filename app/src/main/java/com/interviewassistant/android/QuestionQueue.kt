package com.interviewassistant.android

/** Privacy-safe classification outcome for one finalized transcript segment (no text is retained). */
internal enum class SpeechDecision { FILLER, QUESTION, JOINED_FRAGMENT_QUESTION, DUPLICATE_RECENT, BACKGROUND }

/** Which rule recognised the prompt. [NONE] means the segment was kept only as spoken background. */
internal enum class QuestionReason {
    NONE, QUESTION_MARK, DISCUSSION_PROMPT, DEFINITION, COMPARISON, RELATION_OR_DIFFERENCE,
    ENGLISH_INTERROGATIVE, ENGLISH_AUXILIARY, ENGLISH_IMPERATIVE, ENGLISH_FOLLOWUP,
    MANDARIN_PROMPT, MANDARIN_INTERROGATIVE, MANDARIN_REQUEST,
}

internal data class SpeechClassification(
    val finalIndex: Long,
    val decision: SpeechDecision,
    val reason: QuestionReason,
    val charCount: Int,
)

internal data class QueuedQuestion(val prompt: String, val finalIndex: Long?, val enqueuedAtMs: Long, val automatic: Boolean)

/** Tracks finalized transcript IDs and conservatively submits only interview prompts. */
internal class QuestionQueue(private val nowMs: () -> Long = System::currentTimeMillis) {
    private var consumed = 0L
    private val pending = ArrayDeque<QueuedQuestion>()
    private val background = ArrayDeque<String>()
    private var lastBackgroundFinalIndex = -1L
    /** Cores of recently auto-queued/dispatched questions, used only to suppress repeated paid requests. */
    private val recent = ArrayDeque<Pair<String, Long>>()
    private var lastDispatchedCore: String? = null
    val size get() = pending.size
    fun baseline(count: Long) { consumed = count; clear(); recent.clear(); lastDispatchedCore = null }
    fun collect(finals: List<String>, count: Long) = collectNew(finals, count) { it }

    fun collectCorrected(
        finals: List<String>,
        count: Long,
        contextHints: String,
        vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
        recentConversationContext: String = "",
    ) = collectNew(finals, count) {
        normalizeTechnicalTerms(it, contextHints, vocabularyEntries, recentConversationContext)
    }

    private inline fun collectNew(finals: List<String>, count: Long, correct: (String) -> String): List<SpeechClassification> {
        val added = (count - consumed).coerceIn(0, finals.size.toLong()).toInt()
        consumed = count
        val results = ArrayList<SpeechClassification>(added)
        for (index in finals.size - added until finals.size) {
            val finalIndex = count - (finals.size - index) + 1
            val text = correct(finals[index]).trim()
            val reason = if (isFiller(text)) QuestionReason.NONE else classifyQuestion(text)
            val joined = if (reason == QuestionReason.NONE && !isFiller(text)) joinRelationFragment(text, finalIndex) else null
            val decision = when {
                isFiller(text) -> SpeechDecision.FILLER
                reason != QuestionReason.NONE -> enqueueAutomatic(text, finalIndex, SpeechDecision.QUESTION)
                joined != null -> enqueueAutomatic(joined.first, finalIndex, SpeechDecision.JOINED_FRAGMENT_QUESTION)
                else -> {
                    background.addLast(text.takeLast(400))
                    while (background.size > 3) background.removeFirst()
                    lastBackgroundFinalIndex = finalIndex
                    SpeechDecision.BACKGROUND
                }
            }
            val reported = joined?.second ?: reason
            results += SpeechClassification(finalIndex, decision, reported, text.length)
        }
        return results
    }

    /** A question tail finalized separately ("有什么区别") is joined to the immediately preceding fragment. */
    private fun joinRelationFragment(text: String, finalIndex: Long): Pair<String, QuestionReason>? {
        if (background.isEmpty() || lastBackgroundFinalIndex != finalIndex - 1 || !isRelationTailFragment(text)) return null
        val combined = background.last().trimEnd('。', '.', '，', ',') + text
        val combinedReason = classifyQuestion(combined)
        if (combinedReason == QuestionReason.NONE) return null
        background.removeLast()
        return combined to combinedReason
    }

    private fun enqueueAutomatic(text: String, finalIndex: Long, decision: SpeechDecision): SpeechDecision {
        val now = nowMs()
        while (recent.isNotEmpty() && (now - recent.first().second > DUPLICATE_WINDOW_MS || recent.size > DUPLICATE_HISTORY)) {
            recent.removeFirst()
        }
        val core = questionCore(text)
        if (recent.any { isSameQuestion(core, it.first) }) return SpeechDecision.DUPLICATE_RECENT
        if (core.length >= MIN_DUPLICATE_CORE) recent.addLast(core to now)
        enqueue(text, finalIndex, automatic = true)
        return decision
    }

    /** Explicit manual submissions bypass the conservative speech classifier and duplicate suppression. */
    fun enqueue(text: String) = enqueue(text, null, automatic = false)

    private fun enqueue(text: String, finalIndex: Long?, automatic: Boolean) {
        val contextual = if (background.isEmpty()) text else
            "<spoken_background>\n${background.joinToString("\n")}\n</spoken_background>\nQuestion: $text"
        background.clear()
        pending.addLast(QueuedQuestion(contextual, finalIndex, nowMs(), automatic))
    }

    fun next(): String? = nextQueued()?.prompt

    internal fun nextQueued(): QueuedQuestion? = pending.removeFirstOrNull()?.also { item ->
        lastDispatchedCore = if (item.automatic) questionCore(item.prompt.substringAfterLast("\nQuestion: ")) else null
    }

    /** A failed or user-stopped answer must not suppress the interviewer repeating the same question. */
    fun forgetLastDispatched() {
        val core = lastDispatchedCore ?: return
        recent.removeAll { it.first == core }
        lastDispatchedCore = null
    }

    fun clear() { pending.clear(); background.clear(); lastBackgroundFinalIndex = -1L }

    private companion object {
        const val DUPLICATE_WINDOW_MS = 120_000L
        const val DUPLICATE_HISTORY = 4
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
) {
    val size get() = questions.size
    private val events = ArrayDeque<AutoQuestionEvent>()
    private var answerFailedAtMs: Long? = null
    private var lastBaselineCount = Long.MIN_VALUE
    private var lastHeld: Pair<AutoQuestionBlock, Int>? = null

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
        submitAnswer: (String) -> Unit,
    ): List<SpeechClassification> {
        if (!autoAssist || !transcript.active) {
            if (transcript.finalizedCount != lastBaselineCount) {
                lastBaselineCount = transcript.finalizedCount
                emit(AutoQuestionEvent(AutoQuestionEventKind.BASELINE, finalIndex = transcript.finalizedCount,
                    blockedBy = if (!autoAssist) AutoQuestionBlock.PAUSED else AutoQuestionBlock.INACTIVE))
            }
            questions.baseline(transcript.finalizedCount)
            return emptyList()
        }
        lastBaselineCount = Long.MIN_VALUE
        val results = questions.collectCorrected(
            transcript.finalized,
            transcript.finalizedCount,
            contextHints,
            vocabularyEntries,
            recentConversationContext,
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

    fun drain(
        isGenerating: () -> Boolean,
        canSubmit: () -> Boolean = { true },
        submitAnswer: (String) -> Unit,
    ) = dispatch(isGenerating, canSubmit, submitAnswer, allowAfterError = false)

    /** Called when the current answer failed, so its question may be asked again and retry latency can be measured. */
    fun onAnswerFailed() {
        answerFailedAtMs = nowMs()
        questions.forgetLastDispatched()
        lastHeld = null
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

    fun onAnswerStopped() {
        answerFailedAtMs = null
        lastHeld = null
        questions.forgetLastDispatched()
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
    "嗯", "啊", "哦", "好", "好的", "对", "是", "谢谢", "谢谢你", "ok", "okay", "yes", "yeah", "uh", "um", "thanks", "thank you",
) }

/** Deliberately lightweight: ambiguous statements wait for a prompt or manual correction. */
internal fun isUsefulQuestion(text: String): Boolean = !isFiller(text) && classifyQuestion(text) != QuestionReason.NONE

internal fun classifyQuestion(text: String): QuestionReason {
    if (isFiller(text)) return QuestionReason.NONE
    val value = normalizedSpeech(text)
    if (text.trimEnd().endsWith('?') || text.trimEnd().endsWith('？')) return QuestionReason.QUESTION_MARK
    if (chineseDiscussionPrompt.containsMatchIn(value)) return QuestionReason.DISCUSSION_PROMPT
    if (chineseDefinitionQuestion.matches(value) && !reportedSpeech.containsMatchIn(value)) return QuestionReason.DEFINITION
    if (containsChineseComparisonQuestion(value)) return QuestionReason.COMPARISON
    if (containsRelationOrDifferenceQuestion(value)) return QuestionReason.RELATION_OR_DIFFERENCE
    if (Regex("^(?:(?:and|but|so|then|also|okay|ok)[, ]+)*(?:what|why|how|when|where|which|who|whose|whom)\\b").containsMatchIn(value)) return QuestionReason.ENGLISH_INTERROGATIVE
    if (Regex("^(?:(?:and|but|so|then|also)[, ]+)*(?:can|could|would|will|do|does|did|have|has|is|are|was|were|should)\\b").containsMatchIn(value)) return QuestionReason.ENGLISH_AUXILIARY
    if (Regex("^(?:please[, ]+)?(?:explain|describe|compare|discuss|design|implement|write|solve|show|tell|walk|give|elaborate|expand|clarify|justify|demonstrate|introduce)\\b").containsMatchIn(value)) return QuestionReason.ENGLISH_IMPERATIVE
    if (Regex("^(?:go on|continue|any alternatives|any trade.?offs|for example|an example|more details)\\b").containsMatchIn(value)) return QuestionReason.ENGLISH_FOLLOWUP
    if (Regex("^(?:我们想了解一下|想了解一下|请结合|结合一个实际案例|如果让你|假设让你|你能不能|能不能请你|能否请你)").containsMatchIn(value)) return QuestionReason.MANDARIN_PROMPT
    if (Regex("^(?:那|那么|所以|再|你|您|请|能否|能不能|可以|可否|有没有|是否|为什么|为何|怎么|如何|什么|哪|谁|多少|几)").containsMatchIn(value) &&
        Regex("为什么|为何|怎么|如何|什么|哪[个些里种]|谁|多少|是否|能否|能不能|可否|有没有|[吗呢么]$|请.*(?:说|讲|谈|介绍|解释|比较|设计|实现|写|分析|举例|继续|展开)|^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)").containsMatchIn(value)) return QuestionReason.MANDARIN_INTERROGATIVE
    if (Regex("^(?:说说|讲讲|谈谈|介绍|解释|比较|设计|实现|写出|分析|举例|继续|展开)|[吗呢]$").containsMatchIn(value)) return QuestionReason.MANDARIN_REQUEST
    return QuestionReason.NONE
}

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
