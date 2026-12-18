package com.interviewassistant.android

/**
 * Provenance that contributed to one concrete answer prompt: the local-knowledge sources actually
 * rendered into the prompt plus the direct/derived provenance of the history turns actually
 * rendered in the bounded `previous_turns` window. Nothing is truncated: every source and library
 * that influenced the prompt must remain verifiable after persistence and restart.
 */
internal data class AnswerPromptProvenance(
    val localKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
    val derivedKnowledgeSources: List<KnowledgeSourceRef> = emptyList(),
    val derivedKnowledgeLibraryIds: Set<String> = emptySet(),
) {
    val hasKnowledgeProvenance: Boolean
        get() = localKnowledgeSources.isNotEmpty() ||
            derivedKnowledgeSources.isNotEmpty() ||
            derivedKnowledgeLibraryIds.isNotEmpty()

    companion object {
        val EMPTY = AnswerPromptProvenance()
    }
}

internal data class RenderedAnswerPrompt(
    val prompt: String,
    val provenance: AnswerPromptProvenance = AnswerPromptProvenance.EMPTY,
)

/**
 * Enforces the post-revocation history boundary: any turn whose answer/question was produced with
 * material from a local-knowledge library (directly or through a follow-up chain) may only be
 * re-sent while every provenance source/library is still authorized. Turns without local-knowledge
 * provenance remain unrelated history and stay eligible only when their completeness is proven:
 * modern records carry the completeness marker and all three collections; legacy records with no
 * provenance fields at all are trusted old unrelated history. Records flagged incomplete, with
 * missing/null/corrupt provenance fields or with unproven legacy provenance fail closed.
 */
internal object LocalKnowledgeHistoryGuard {
    data class DerivedProvenance(
        val sources: List<KnowledgeSourceRef> = emptyList(),
        val libraryIds: Set<String> = emptySet(),
    )

    fun isTurnAuthorized(turn: InterviewTurn, controller: LocalKnowledgeController?): Boolean {
        // Completeness is checked before the empty-provenance shortcut: a turn marked incomplete
        // must never be re-sent even if its provenance lists are empty because fields were lost.
        if (!turn.knowledgeProvenanceComplete) return false
        val hasProvenance = turn.localKnowledgeSources.isNotEmpty() ||
            turn.derivedKnowledgeSources.isNotEmpty() ||
            turn.derivedKnowledgeLibraryIds.isNotEmpty()
        if (!hasProvenance) return true
        if (controller == null) return false
        if (turn.localKnowledgeSources.any { source -> !controller.isSourceStillAuthorized(source) }) return false
        if (turn.derivedKnowledgeSources.any { source -> !controller.isSourceStillAuthorized(source) }) return false
        return turn.derivedKnowledgeLibraryIds.all { libraryId ->
            controller.isLibraryAuthorizedForHistory(libraryId)
        }
    }

    fun isProvenanceAuthorized(
        provenance: AnswerPromptProvenance,
        controller: LocalKnowledgeController?,
    ): Boolean {
        if (!provenance.hasKnowledgeProvenance) return true
        if (controller == null) return false
        if (provenance.localKnowledgeSources.any { source -> !controller.isSourceStillAuthorized(source) }) return false
        if (provenance.derivedKnowledgeSources.any { source -> !controller.isSourceStillAuthorized(source) }) return false
        return provenance.derivedKnowledgeLibraryIds.all { libraryId ->
            controller.isLibraryAuthorizedForHistory(libraryId)
        }
    }

    fun authorizedHistory(history: List<InterviewTurn>, controller: LocalKnowledgeController?): List<InterviewTurn> =
        history.filter { turn -> isTurnAuthorized(turn, controller) }

    /**
     * Only the actual immediately preceding turn may seed follow-up context. If that turn is
     * withheld, never fall back to an older unrelated turn as if it were the follow-up target.
     */
    fun followUpSourceTurn(history: List<InterviewTurn>, controller: LocalKnowledgeController?): InterviewTurn? =
        history.lastOrNull()?.takeIf { turn -> isTurnAuthorized(turn, controller) }

    /**
     * Every turn produced while authorized, provenance-bearing history was rendered into the prompt
     * inherits that provenance (including plain retellings and follow-up chains, not only short
     * follow-ups). Only the last [INTERVIEW_PROMPT_RENDERED_TURNS] authorized turns are actually
     * rendered by [interviewPrompt], so provenance is aggregated from that exact window and is
     * never truncated by a hard cap.
     */
    fun derivedProvenanceFor(
        history: List<InterviewTurn>,
        controller: LocalKnowledgeController?,
    ): DerivedProvenance {
        val renderedTurns = authorizedHistory(history, controller).takeLast(INTERVIEW_PROMPT_RENDERED_TURNS)
        val sources = LinkedHashSet<KnowledgeSourceRef>()
        val libraryIds = LinkedHashSet<String>()
        for (turn in renderedTurns) {
            turn.localKnowledgeSources.forEach { source -> sources.add(source) }
            turn.derivedKnowledgeSources.forEach { source -> sources.add(source) }
            libraryIds.addAll(turn.knowledgeLibraryIds)
        }
        if (sources.isEmpty() && libraryIds.isEmpty()) return DerivedProvenance()
        return DerivedProvenance(
            sources = sources.toList(),
            libraryIds = libraryIds.toSet(),
        )
    }
}

/**
 * ASR-06: Detects short follow-up questions ("为什么", "具体怎么实现", "Why?", "Elaborate")
 * and builds structured inheritance context from the previous interview turn.
 */
internal object FollowUpContextResolver {
    private val normalizedEndPunctuation = charArrayOf('.', '!', '?', '。', '！', '？', ',', '，', ' ')

    private val standaloneChineseFollowUp = Regex(
        "^(?:那|那么|所以|还有|另外|继续|再问一下|追问一下)?[，,\\s]*(?:" +
            "为什么(?:呢|呀|啊)?|为何(?:呢)?|凭什么|" +
            "(?:具体)?(?:怎么|如何)(?:实现|做|处理|解决|排查|优化|保证|落地|设计)(?:的)?(?:呢|吗)?|" +
            "(?:具体|详细|展开)(?:说说|讲讲|谈谈|聊一聊|聊聊|介绍一下|说一下|讲一下)(?:呢|吗)?|" +
            "(?:能|可以|能否|能不能)(?:具体|详细|展开)?(?:说说|讲讲|解释一下|说一下|讲一下|举个例子)(?:吗)?|" +
            "(?:举个|给个)(?:具体)?例子(?:吧|呢|吗)?|" +
            "(?:底层)?原理(?:是什么|呢)?|" +
            "(?:有|还有)(?:什么|啥|哪些)(?:缺点|优点|问题|坑|风险|限制|局限|瓶颈|替代方案|其他方案)(?:吗|呢)?|" +
            "(?:优缺点|缺点|优点|局限性|性能|复杂度|时间复杂度|空间复杂度)(?:怎么样|如何|是多少|呢|是什么)?|" +
            "(?:如果|要是|万一)?(?:失败|挂|超时|宕机|并发高|数据量大|冲突|重复)(?:了)?(?:怎么办|怎么处理|怎么解决|呢)?|" +
            "边界情况(?:怎么处理|呢)?|" +
            "那(?:并发|高并发|分布式|集群|扩容|降级|限流|回滚|监控|测试)(?:场景)?(?:呢|怎么办|怎么处理)?|" +
            "怎么(?:测试|验证|压测|监控|回滚)(?:的)?(?:呢|吗)?" +
            ")$",
    )

    private val contextRequiredChineseFollowUp = Regex(
        "^(?:还有吗|还有呢|然后呢|接下来呢|除此之外呢|别的呢|其他的呢|还有其他的吗|有什么问题吗|会有问题吗|能优化吗|还能优化吗|怎么优化呢|缺点呢|优点呢|复杂度呢|性能呢|细节呢|为什么这么选|为什么不用别的|为什么不用其他的)$",
    )

    private val standaloneEnglishFollowUp = Regex(
        "^(?:and|so|but|then|also)?[,\\s]*(?:" +
            "why(?:\\s+is\\s+that|\\s+so|\\s+not|\\s+did\\s+you\\s+choose\\s+that)?|" +
            "how\\s+so|" +
            "how\\s+(?:does|did|would)\\s+(?:that|it|you)\\s+(?:work|implement\\s+(?:that|it)|scale|handle\\s+(?:that|it|failures?|edge\\s+cases?)|test\\s+(?:that|it))|" +
            "(?:can|could)\\s+you\\s+(?:elaborate|explain\\s+more|give\\s+an\\s+example|go\\s+deeper|walk\\s+through\\s+that)|" +
            "elaborate(?:\\s+on\\s+that)?|" +
            "tell\\s+me\\s+more|" +
            "go\\s+on|continue|" +
            "any\\s+(?:alternatives|trade[- ]?offs|downsides|limitations|edge\\s+cases)|" +
            "what\\s+(?:are\\s+the\\s+(?:trade[- ]?offs|downsides|pros\\s+and\\s+cons|limitations)|about\\s+(?:edge\\s+cases|failures?|concurrency|scale|complexity|performance)|if\\s+it\\s+fails)|" +
            "what'?s\\s+the\\s+(?:time\\s+|space\\s+)?complexity|" +
            "for\\s+example|an\\s+example|more\\s+details" +
            ")$",
        RegexOption.IGNORE_CASE,
    )

    private val contextRequiredEnglishFollowUp = Regex(
        "^(?:and\\s+then|anything\\s+else|what\\s+else|how\\s+about\\s+that|what\\s+about\\s+that|why\\s+that|details\\s+please)$",
        RegexOption.IGNORE_CASE,
    )

    fun isContextRequiredFollowUp(text: String): Boolean {
        val clean = text.substringAfterLast("\nQuestion: ").trim().trimEnd(*normalizedEndPunctuation)
        if (clean.isEmpty() || clean.length > 48) return false
        return contextRequiredChineseFollowUp.matches(clean) || contextRequiredEnglishFollowUp.matches(clean)
    }

    /** True when the question is a short follow-up that relies on previous turn context to be answered accurately. */
    fun isShortFollowUp(text: String, hasConversationContext: Boolean = true): Boolean {
        val clean = text.substringAfterLast("\nQuestion: ").trim().trimEnd(*normalizedEndPunctuation)
        if (clean.isEmpty() || clean.length > 48) return false
        if (standaloneChineseFollowUp.matches(clean) || standaloneEnglishFollowUp.matches(clean)) {
            return true
        }
        return hasConversationContext && isContextRequiredFollowUp(clean)
    }

    /**
     * Builds an augmented search query for local project retrieval / remote question lookup so short
     * follow-ups ("为什么", "具体怎么实现") inherit the topic of the previous answered question.
     */
    fun buildRetrievalQuery(question: String, lastTurn: InterviewTurn?): String {
        val clean = stripLocalKnowledgeReferenceBlocks(question.substringAfterLast("\nQuestion: ").trim())
        if (lastTurn == null || !isShortFollowUp(clean, hasConversationContext = true)) return clean
        val previousTopic = stripLocalKnowledgeReferenceBlocks(
            lastTurn.question.substringAfterLast("\nQuestion: ").trim(),
        ).take(200)
        return if (previousTopic.isBlank()) clean else "$previousTopic $clean"
    }

    /**
     * Builds explicit prompt context telling the LLM which previous turn a short follow-up drills into.
     */
    fun buildPromptFollowUpNote(question: String, lastTurn: InterviewTurn?): String {
        val clean = question.substringAfterLast("\nQuestion: ").trim()
        if (lastTurn == null || !isShortFollowUp(clean, hasConversationContext = true)) return ""
        val previousQuestion = stripLocalKnowledgeReferenceBlocks(
            lastTurn.question.substringAfterLast("\nQuestion: ").trim(),
        ).take(300)
        val previousAnswerLead = stripLocalKnowledgeReferenceBlocks(lastTurn.answer).lineSequence()
            .map(String::trim)
            .filter(String::isNotBlank)
            .take(2)
            .joinToString(" ")
            .take(360)
        return buildString {
            append("The current interviewer input is a short follow-up question referring directly to the immediately preceding turn.\n")
            append("Previous question: ").append(previousQuestion).append('\n')
            if (previousAnswerLead.isNotBlank()) {
                append("Candidate's previous answer summary: ").append(previousAnswerLead).append('\n')
            }
            append("Answer this follow-up specifically in continuation of that topic.")
        }
    }
}
