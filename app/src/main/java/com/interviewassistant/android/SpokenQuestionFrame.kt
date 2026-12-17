package com.interviewassistant.android

import kotlin.math.max

/**
 * LIVE-02..06/08: deterministic, local-only spoken-question understanding.
 *
 * The analyzer never calls a network service and never rewrites the original transcript:
 * [SpokenQuestionFrame.rawText] stays verbatim while [canonicalText] and [corrections] are used
 * only for intent/object/relation understanding and duplicate/version comparison.
 */
internal enum class OralIntent {
    TOPIC, DEFINITION, MECHANISM, DIFFERENCE, PERFORMANCE, REASON, EXAMPLE,
    TRADEOFF, EXPERIENCE, PROJECT, CLARIFY, REANSWER, STATEMENT, EVALUATION, UNKNOWN,
}

internal enum class OralMissing { COMPARISON_TARGET, CONDITION, LIST_ITEM, QUESTION_FOCUS, OBJECT }

internal data class SpokenTermCorrection(
    val original: String,
    val replacement: String,
    val startIndex: Int,
    val endIndex: Int,
)

internal data class SpokenCorrection(
    val marker: String,
    val replaced: String,
    val replacement: String,
    val replacementTopic: String,
)

internal data class SpokenQuestionFrame(
    val rawText: String,
    val canonicalText: String,
    val compactText: String,
    val intent: OralIntent,
    val topics: List<String>,
    val primaryTopic: String,
    val actions: List<String>,
    val relation: String,
    val negated: Boolean,
    val isQuestion: Boolean,
    val isStatement: Boolean,
    val isEvaluation: Boolean,
    val isSelfAnswer: Boolean,
    val isReported: Boolean,
    val isIncomplete: Boolean,
    val missing: Set<OralMissing>,
    val needsContext: Boolean,
    val isShortObjectFollowUp: Boolean,
    val isExplicitReanswer: Boolean,
    val correction: SpokenCorrection?,
    val compareTopics: List<String>,
    val asksAboutComparisonOfCaches: Boolean,
    val fingerprint: String,
    val corrections: List<SpokenTermCorrection>,
    val isConversationNoise: Boolean = false,
    val requiresSemanticCheck: Boolean = false,
) {
    val hasConcreteQuestion: Boolean
        get() = isQuestion && missing.isEmpty() && !isIncomplete && !isStatement && !isEvaluation && !isSelfAnswer && !isReported
}

/**
 * Applies conservative spoken technical-term normalization (LIVE-02).
 * Unknown near-sound tokens are left untouched; raw text is always supplied separately by callers.
 */
internal object SpokenTermNormalizer {
    private val aliases: List<Pair<Regex, String>> = listOf(
        "hash[ -]?map|哈希\\s*map|哈西\\s*map" to "HashMap",
        "concurrent\\s*hash[ -]?map|并发\\s*hash\\s*map" to "ConcurrentHashMap",
        "hash[ -]?table|哈希表" to "Hashtable",
        "string\\s*builder|stringbuilder" to "StringBuilder",
        "string\\s*buffer|stringbuffer" to "StringBuffer",
        "java\\s+virtual\\s+machine|java\\s*虚拟机|j\\s*v\\s*m" to "JVM",
        "garbage\\s+collection|垃圾回收(?:机制)?|g\\s*c" to "GC",
        "卡夫卡|kaf+ka|kafak" to "Kafka",
        "瑞迪斯|雷迪斯|瑞第斯|redsi|radis" to "Redis",
        "my\\s*sequel|my\\s*sql|麦斯扣|迈思扣|买思扣|mysql" to "MySQL",
        "rabbit\\s*mq|兔子\\s*mq" to "RabbitMQ",
        "spring\\s*boot|springboot" to "Spring Boot",
        "spring\\s*cloud|springcloud" to "Spring Cloud",
        "spring\\s*mvc" to "Spring MVC",
        "concurrent\\s*hash\\s*map" to "ConcurrentHashMap",
        "thread\\s*local|threadlocal" to "ThreadLocal",
        "thread\\s*pool|threadpool(?:executor)?" to "ThreadPoolExecutor",
        "array\\s*list" to "ArrayList",
        "linked\\s*list" to "LinkedList",
        "kubernetes|k\\s*8\\s*s" to "Kubernetes",
        "docker|刀客" to "Docker",
        "nginx|恩金克斯|安金克斯" to "Nginx",
        "mybatis|麦巴提斯" to "MyBatis",
        "tcp(?:\\s*/\\s*ip)?" to "TCP",
        "udp" to "UDP",
        "http(?:\\s*/\\s*2)?" to "HTTP",
        "sql" to "SQL",
        "innodb|inno\\s*db" to "InnoDB",
        "juc|j[.\\s_-]*u[.\\s_-]*c" to "JUC",
        "oom|o\\s*o\\s*m" to "OOM",
        "aqs|a\\s*q\\s*s" to "AQS",
        "mvcc|m\\s*v\\s*c\\s*c" to "MVCC",
        "qps|q\\s*p\\s*s" to "QPS",
    ).map { (pattern, canonical) ->
        Regex("(?i)(?<![A-Za-z0-9_])(?:$pattern)(?![A-Za-z0-9_])") to canonical
    }

    // Very common spoken/ASR variants of words that are not in the seed vocabulary.
    private val nearSoundLexicon = listOf(
        "HashMap", "Hashtable", "ConcurrentHashMap", "String", "StringBuilder", "StringBuffer",
        "ArrayList", "LinkedList", "JVM", "GC", "Kafka", "Redis", "MySQL", "RabbitMQ",
        "Spring Boot", "Kubernetes", "Docker", "Nginx", "MyBatis", "ThreadLocal", "InnoDB",
    )

    // Protect components of recognized multi-word terms from a second fuzzy correction.
    private val compoundWords = aliases.map { it.second }.filter { ' ' in it }
        .flatMap { it.lowercase().split(' ') }.toSet()

    fun normalize(text: String, contextHints: String = ""): Pair<String, List<SpokenTermCorrection>> {
        if (text.isBlank()) return text to emptyList()
        var working = text
        val corrections = ArrayList<SpokenTermCorrection>()
        for ((regex, canonical) in aliases) {
            working = replacePreservingOffsets(working, regex, canonical, corrections)
        }
        // Near-sound Latin tokens: only accept edit distance 1 for >=5 chars (2 for >=10) and only
        // when the candidate is grounded by context hints or starts with the same first letter.
        val latinToken = Regex("[A-Za-z][A-Za-z0-9]{3,}")
        val hintsLower = contextHints.lowercase()
        val matches = latinToken.findAll(working).toList()
        val replaced = StringBuilder()
        var cursor = 0
        for (match in matches) {
            val original = match.value
            val lower = original.lowercase()
            val exact = nearSoundLexicon.firstOrNull { it.equals(original, ignoreCase = true) }
            val target = if (lower in compoundWords) original else if (exact != null) {
                exact
            } else {
                val best = nearSoundLexicon
                    .filter { it.length >= 5 && it.any(Char::isUpperCase) && !it.contains(' ') }
                    .map { it to editDistance(lower, it.lowercase()) }
                    .filter { (term, distance) ->
                        val allowed = if (term.length >= 10) 2 else 1
                        distance in 1..allowed && lower.first() == term.first().lowercaseChar() &&
                            (hintsLower.contains(term.lowercase()) || term.length >= 6)
                    }
                    .minByOrNull { it.second }
                best?.first
            }
            if (target != null && target != original) {
                replaced.append(working, cursor, match.range.first)
                replaced.append(target)
                corrections += SpokenTermCorrection(original, target, match.range.first, match.range.last + 1)
                cursor = match.range.last + 1
            }
        }
        if (corrections.isNotEmpty()) {
            replaced.append(working, cursor, working.length)
            working = replaced.toString()
        }
        return working to corrections.sortedBy { it.startIndex }
    }

    private fun replacePreservingOffsets(
        source: String,
        regex: Regex,
        replacement: String,
        out: MutableList<SpokenTermCorrection>,
    ): String {
        val matches = regex.findAll(source).toList()
        if (matches.isEmpty()) return source
        val builder = StringBuilder(source.length)
        var cursor = 0
        for (match in matches) {
            if (match.value == replacement) continue
            builder.append(source, cursor, match.range.first)
            builder.append(replacement)
            out += SpokenTermCorrection(match.value, replacement, match.range.first, match.range.last + 1)
            cursor = match.range.last + 1
        }
        if (cursor == 0) return source
        builder.append(source, cursor, source.length)
        return builder.toString()
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                current[j] = minOf(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1,
                )
            }
            val swap = previous; previous = current; current = swap
        }
        return previous[b.length]
    }
}

internal object OralQuestionAnalyzer {
    // ASR often omits punctuation. Match whole technical noun phrases, never mentions in prose.
    private const val standaloneTopicCore =
        """(?:object (?:creation|allocation|initialization|lifecycle)|class (?:loading|loaders?|initialization)|memory (?:allocation|management)|thread (?:creation|synchronization)|garbage collection|parent delegation model)"""
    private val standaloneTopic = Regex(
        """(?:the\s+)?(?:(?:java|jvm)\s+)?(?:$standaloneTopicCore)""" +
            """(?:\s+(?:in|on|for|with|under|using|inside)\s+(?:the\s+)?[A-Za-z0-9+#._-]+(?:\s+[A-Za-z0-9+#._-]+){0,2})?""" +
            """[.。?!？！]?""",
        RegexOption.IGNORE_CASE,
    )
    private val modifiedRequest = Regex(
        """^(?:please\s+)?(?:briefly|quickly|concisely|in short|in detail)[,，]?\s+(?:explain|describe|discuss|outline|summarize|compare|introduce|tell me|walk me through)\s+\S""",
        RegexOption.IGNORE_CASE,
    )
    // Spoken interview requests such as "Self-introduction" or
    // "The first question, please do a self-introduction in English." must be answered rather
    // than ignored as statements; they are generic to any interview language/role.
    private val selfIntroductionPrompt = Regex(
        "^(?:(?:the\\s+)?(?:first|next|second|last|opening|following)\\s+(?:question|one)\\s*[,，:：-]?\\s*)?" +
            "(?:(?:ok(?:ay)?|so|and|well|alright|now|next|then|please)\\b[\\s,，:：-]*)*" +
            "(?:(?:can|could|would|will)\\s+(?:you|we)\\s+|let(?:'s|\\s+us)\\s+)?" +
            "(?:please\\s+)?" +
            "(?:(?:do|make|give(?:\\s+(?:me|us))?|tell\\s+(?:me|us)\\s+about|say)\\s+)?" +
            "(?:(?:a|an|your|the|some)\\s+)?" +
            "(?:(?:brief|short|simple|quick|nice|good)\\s+)?" +
            "(?:self[\\s-]?introduction|introduce\\s+yourself)\\b" +
            "(?:\\s+(?:in|using)\\s+english\\b)?" +
            "\\s*[.!?。！？]?$",
        RegexOption.IGNORE_CASE,
    )
    private fun isSelfIntroductionPrompt(text: String): Boolean =
        selfIntroductionPrompt.matches(text.trim())

    private val unfinishedRequest = Regex("""(?i)\b(?:about|of|between|with|the|a|an)$""")
    private val classLoading = Regex("""(?i)\bclass\s*load(?:ers?|ing)\b""")
    private val delegation = Regex("""(?i)\bparent[- ]delegation\b""")

    fun continuesClassLoading(first: String, next: String): Boolean =
        classLoading.containsMatchIn(first) && !delegation.containsMatchIn(first) &&
            delegation.containsMatchIn(next) && !classLoading.containsMatchIn(next)

    // An aspect and its subject form a complete interview prompt in either order.
    // Subjects need not be in the vocabulary (e.g. a project or an unfamiliar library).
    private const val aspect = """(?:advantages?|disadvantages?|benefits?|drawbacks?|limitations?|strengths?|weaknesses|pros and cons|trade[ -]?offs?|use cases?|purposes?|features?|applications?|roles?|functions?|architecture|principles?|mechanisms?)"""
    private const val subject = """[a-z0-9][a-z0-9+#._-]*(?: [a-z0-9][a-z0-9+#._-]*){0,6}"""
    private val aspectPrompt = Regex(
        """(?:the )?(?:(?:main |key |underlying )?$aspect (?:of|for|in) ($subject)|($subject) $aspect)""",
        RegexOption.IGNORE_CASE,
    )
    private val nonSubject = Regex(
        """(?i)\b(?:i|we|he|she|they|it|you|am|can|could|would|will|should|must|do|does|did|include[sd]?|provide[sd]?|contain[sd]?|depend[sd]?|seem[sd]?|make[sd]?|discuss|explain|mention)\b|(?:^| )(?:a|an|the|of|for|in|and|or|to)$""",
    )

    private fun isAspectPrompt(text: String): Boolean {
        val core = text.trimEnd('.', '。', '?', '？', '!', '！')
        val match = aspectPrompt.matchEntire(core) ?: return false
        val topic = match.groupValues[1].ifEmpty { match.groupValues[2] }
        return !topicPromptBlocker.containsMatchIn(topic) && !nonSubject.containsMatchIn(topic)
    }

    fun isStandaloneComparisonPromptText(text: String): Boolean =
        isStandaloneComparisonPrompt(text.trim().trimEnd('.', '!', '。', '！', '?', '？'))

    fun isEnglishInterviewPrompt(text: String): Boolean =
        isStandaloneTopicText(text) || modifiedRequest.containsMatchIn(text) || isAspectPrompt(text) ||
            isStandaloneComparisonPromptText(text) || isSelfIntroductionPrompt(text)

    private fun isStandaloneTopicText(text: String): Boolean {
        val core = text.trim().trimEnd('.', '!', '。', '！', '?', '？')
        // Do not treat a personal/statement mention ("Object creation in my project.") as a bare topic.
        return standaloneTopic.matches(core) &&
            !personalOrStopWord.containsMatchIn(core) &&
            !finitePredicate.containsMatchIn(core)
    }

    private fun isStandaloneComparisonPrompt(core: String): Boolean {
        // Casual statements with a leading determiner ("The system and the service.") are never
        // guessed as technical comparison prompts.
        if (leadingNonTopicWord.containsMatchIn(core)) return false
        val match = standaloneComparison.matchEntire(core) ?: return isCoordinatedTechnicalTopicPrompt(core)
        val left = match.groupValues[1].trim()
        val right = match.groupValues[2].trim()
        if (left.length < 2 || right.length < 2) return false
        if (leadingNonTopicWord.containsMatchIn(left) || leadingNonTopicWord.containsMatchIn(right)) return false
        if (personalOrStopWord.containsMatchIn(left) || personalOrStopWord.containsMatchIn(right)) return false
        if (finitePredicate.containsMatchIn(core)) return false
        val techLeft = topicLooksTechnical(left)
        val techRight = topicLooksTechnical(right)
        // Both sides must look technical; a single generic word ("stream") must not turn a
        // near-sound statement fragment into a comparison question.
        return techLeft && techRight
    }

    /**
     * Generic coordinated technical topic list ("Abstract classes and interfaces",
     * "classes, interfaces and inheritance"): every item must look technical, with no personal,
     * statement or predicate markers, so casual chat is never guessed as a question.
     */
    private fun isCoordinatedTechnicalTopicPrompt(core: String): Boolean {
        val cleaned = core.trim().trimEnd('.', '。', '?', '？', '!', '！').trim()
        if (cleaned.isEmpty()) return false
        if (leadingNonTopicWord.containsMatchIn(cleaned)) return false
        if (personalOrStopWord.containsMatchIn(cleaned) || finitePredicate.containsMatchIn(cleaned)) return false
        if (topicPromptBlocker.containsMatchIn(cleaned)) return false
        val withoutPrefix = Regex("^compare\\s+", RegexOption.IGNORE_CASE).replace(cleaned, "")
        val parts = withoutPrefix.split(
            Regex("\\s*(?:,|，|、|&|\\b(?:and|or|vs\\.?|versus|with)\\b)\\s*", RegexOption.IGNORE_CASE),
        ).map { it.trim().trimEnd('.', '。', '?', '？', '!', '！').trim() }
            .filter { it.isNotEmpty() }
        if (parts.size !in 2..6) return false
        if (parts.any { it.length < 2 || it.split(Regex("\\s+")).size > 4 }) return false
        if (parts.any { leadingNonTopicWord.containsMatchIn(it) }) return false
        if (parts.any { personalOrStopWord.containsMatchIn(it) || finitePredicate.containsMatchIn(it) }) return false
        return parts.all(::topicLooksTechnical)
    }

    private fun topicLooksTechnical(part: String): Boolean {
        if (technicalConcept.containsMatchIn(part)) return true
        if (technicalTopics.any { Regex("(?i)(?<![A-Za-z0-9_])${Regex.escape(it)}(?![A-Za-z0-9_])").containsMatchIn(part) }) return true
        if (genericTopics.any { part.contains(it) }) return true
        val tokens = part.split(Regex("\\s+")).filter(String::isNotBlank)
        return tokens.any(::tokenLooksTechnical)
    }

    /** Recognizes unfamiliar technical names by shape: camelCase, acronyms, versioned names or symbols. */
    private fun tokenLooksTechnical(rawToken: String): Boolean {
        val token = rawToken.trim('.', '?', '？', '!', '！', ',', '，', ';', '；', ':', '：')
        if (token.length < 2) return false
        if (token.any { it in "+#._" } || token.any(Char::isDigit)) return true
        if (token.length in 2..6 && token.all { it.isUpperCase() || it.isDigit() }) return true
        val hasCamelCase = token.length >= 3 && token.first().isLetter() &&
            token.drop(1).any(Char::isUpperCase) && token.any(Char::isLowerCase)
        if (hasCamelCase) return true
        // All-caps acronym at the start (RTOS, HTTP, gRPC-like mixed tokens).
        if (token.length >= 3 && token.take(2).all { it.isUpperCase() } && token.any { it.isLetter() }) return true
        return false
    }

    private fun isConversationNoiseText(text: String, stripped: String): Boolean =
        conversationNoise.matches(text.trim()) || conversationNoise.matches(stripped.trim()) ||
            Regex("^(?:good\\s+(?:morning|afternoon|evening)|nice\\s+to\\s+meet\\s+you|thank(?:s|\\s+you)|hello|hi\\b|hey\\b)",
                RegexOption.IGNORE_CASE).containsMatchIn(text.trim())

    private fun detectGeneralTopicCandidate(
        analysis: String,
        analysisCore: String,
        topics: List<String>,
        reported: Boolean,
        self: Boolean,
        eval: Boolean,
        declarative: Boolean,
        noise: Boolean,
        hasQuestionMark: Boolean,
    ): Boolean {
        if (reported || self || eval || declarative || noise || hasQuestionMark) return false
        val core = analysisCore.trim().trimEnd('?', '？', '.', '。', '!', '！').trim()
        if (core.isBlank()) return false
        if (Regex("[,;:，；：]").containsMatchIn(core)) return false
        // Comparison-shaped utterances must pass the strict technical comparison rule above;
        // otherwise "X and Y" statements/near-sound fragments are never guessed as topics.
        if (Regex("\\b(?:and|or|vs\\.?|versus|with)\\b|和|与|跟|同", RegexOption.IGNORE_CASE).containsMatchIn(core)) return false
        if (leadingNonTopicWord.containsMatchIn(core)) return false
        if (personalOrStopWord.containsMatchIn(core)) return false
        if (topicPromptBlocker.containsMatchIn(core) || finitePredicate.containsMatchIn(core)) return false
        val words = core.split(Regex("\\s+")).filter(String::isNotBlank)
        if (words.size !in 2..7) return false
        if (!words.first().first().isLetter()) return false
        val knownTopic = topics.any { topic ->
            technicalTopics.any { term -> topic.equals(term, true) || topic.contains(term, true) } ||
                genericTopics.any { topic.contains(it) }
        }
        val concept = technicalConcept.containsMatchIn(core)
        val internalCapitalized = words.drop(1).any { rawWord ->
            val word = rawWord.trim('.', '?', '？', '!', '！', ',')
            word.length >= 2 && word.first().isUpperCase() &&
                word.lowercase() !in commonNonTechnicalWords && word.lowercase() !in setOf(
                "the", "and", "or", "what", "how", "why", "this", "that", "these", "those", "in", "on", "for", "with",
            )
        }
        // Unknown technical topics often arrive as a capitalized noun phrase ("Quantum computing.")
        // without any interrogative or vocabulary term; let the authorized answer model confirm/answer it.
        val leadingCapitalized = words.size >= 2 &&
            words.first().trim('.', '?', '？', '!', '！').let { it.length >= 2 && it.first().isUpperCase() } &&
            words.first().lowercase() !in commonNonTechnicalWords
        val technicalShape = words.any(::tokenLooksTechnical)
        if (!knownTopic && !concept && !internalCapitalized && !leadingCapitalized && !technicalShape) return false
        return true
    }

    private val fillerLead = Regex(
        "^(?:(?:嗯+|啊+|呃+|额+|哦+|那个|就是|然后|好吧|这样吧|well|um+|uh+|you know|okay|ok|so)[,，\\s]*)+",
        RegexOption.IGNORE_CASE,
    )
    private val fillerAny = Regex(
        "(?i)(?:^|[\\s,，。.!?！？])(?:嗯+|啊+|呃+|额+|那个|就是说|you\\s+know|um+|uh+|like)(?=[\\s,，。.!?！？]|$)"
    )
    private val reportedSpeech = Regex(
        "(?:面试官|他|她|他们|有人|别人|文档|书上|我们)(?:刚才|之前|昨天|刚才也)?(?:说|问|讲|提到|提过|讨论|写了|聊过|解释过)|" +
            "\\b(?:we\\s+discussed|we\\s+talked|we\\s+mentioned|i\\s+explained|he\\s+asked|she\\s+asked|they\\s+asked|the\\s+interviewer\\s+(?:said|asked)|documentation\\s+says)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val selfAnswer = Regex(
        "^(?:我(?:当时|之前|后来|之前负责|负责|做过|用过|主要|在项目里|在公司|平时|通常|一般|觉得|认为|会|先|一般会|们(?:团队|当时|后来|系统|主要|采用了|使用了|通过))|" +
            "\\b(?:i\\s+(?:would|usually|have|had|worked|led|built|used|think|believe|am|was|did|can|will|once|mainly|actually)|we\\s+(?:used|built|worked|adopted|implemented))\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val evaluation = Regex(
        "^(?:good|great|nice|excellent|awesome|perfect|fine|okay|ok|sounds good|makes sense|不错|很好|挺好的|可以|没问题|明白了|好的|对的|行)(?:\\s+\\w+)?[.!。！]?$",
        RegexOption.IGNORE_CASE,
    )
    private val explicitReanswer = Regex(
        "(?:再说|重说|重讲|再讲|重新回答|重新说|换个说法|换一种说法|再答|再回答|(?:answer|explain|tell me)\\s+(?:that\\s+|it\\s+)?again|repeat\\s+(?:that|the\\s+answer)|another\\s+answer|say\\s+that\\s+again)",
        RegexOption.IGNORE_CASE,
    )
    private val correctionMarker = Regex(
        "(?:sorry|i\\s+mean|i\\s+meant|rather|no\\s*,?\\s*i\\s+mean|更正一下|纠正一下|说错了|我意思是|我是说|应该是|(?<!对)不对|(?<!是)不是)",
        RegexOption.IGNORE_CASE,
    )
    private val notButPattern = Regex(
        "(?:不是|not)\\s*([^,，。.!?！？]{1,30}?)\\s*[,，]?\\s*(?:是|而是|but|rather)\\s*([^,，。.!?！？]{1,30})",
        RegexOption.IGNORE_CASE,
    )
    private val questionCueEn = Regex(
        "^(?:(?:and|but|so|then|also|okay|ok|well)[, ]+)*(?:what|why|how|when|where|which|who|whose|whom|can|could|would|will|do|does|did|have|has|is|are|was|were|should|please|explain|describe|compare|discuss|design|implement|tell|walk|talk|give|introduce|elaborate|expand|clarify|justify|demonstrate)\\b" +
            "|\\b(?:difference\\s+between|what'?s\\s+the\\s+difference|how\\s+does\\s+.{1,40}\\s+work|walk\\s+me\\s+through|tell\\s+me\\s+about|principles?\\s+of|internals?\\s+of|implementation\\s+of)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val questionCueZh = Regex(
        "什么|为什么|为何|怎么|如何|哪些|哪种|哪个|哪几种|哪几个|区别|差别|差异|不同|关系|原理|机制|底层|实现|扩容|性能|作用|优缺点|是否|能不能|可不可以|有没有|吗|呢|介绍一下|解释|比较|说说|讲讲|聊聊|谈一谈|讲一下|说一下|举例|类型|参数|流程|过程|结构|场景|方案|设计|排查|优化|保证|处理|解决|怎么保证|为什么"
    )
    // Strong interrogative/request cues; unlike topic nouns (底层/原理/性能), these turn a sentence into a question.
    private val interrogativeCueZh = Regex(
        "什么|为什么|为何|怎么|如何|哪些|哪种|哪个|哪几种|哪几个|是否|能不能|可不可以|有没有|吗|呢|介绍一下|解释|比较|说说|讲讲|聊聊|谈一谈|讲一下|说一下|举例"
    )
    private val topicPromptZh = Regex(
        "(?:的)?(?:底层原理|底层实现|底层结构|底层数据结构|数据结构|实现原理|工作原理|核心原理|设计原理|内部结构|实现机制|工作机制|机制|原理|流程|过程|作用|优缺点|性能|扩容|重试|持久化)(?:是什么|呢|吗)?$"
    )
    private val topicPromptEn = Regex(
        "(?:principles?|fundamentals|internals?|internal\\s+(?:structure|implementation|mechanism)|underlying\\s+(?:principles?|structure|implementation)|implementation|mechanism|data\\s+structure|working\\s+principles?)\\s+of\\s+.+" +
            "|^(?:the\\s+)?[A-Za-z0-9+#._-]+(?:\\s+[A-Za-z0-9+#._-]+){0,5}\\s+(?:principles?|fundamentals|internals?|internal\\s+structure|internal\\s+implementation|underlying\\s+(?:implementation|structure|principles?)|implementation|mechanism|data\\s+structure|working\\s+principles?)$",
        RegexOption.IGNORE_CASE,
    )
    // Spoken interview prompts that omit an explicit interrogative word, e.g.
    // "HashMap, how it works" or "Your experience with Kafka".
    private val implicitQuestionEn = Regex(
        "(?:^[A-Za-z0-9+#._ -]{2,30}[,，]?\\s*how\\s+(?:it|that|this)\\s+works?\\s*[.!?。！？]?$)" +
            "|(?:^your\\s+experience\\s+(?:with|in|on|of)\\s+[A-Za-z0-9+#._ -]{1,30}\\s*[.!?。！？]?$)",
        RegexOption.IGNORE_CASE,
    )
    private val topicPromptBlocker = Regex(
        "\\b(?:discussed|explained|mentioned|covered|learned|studied|read|said|talked|know|knew|is|are|was|were|has|have|had|uses?|used|provides?|good|great|nice|my|our|your|their|its|this|that|these|those|thanks?|please)\\b|这|那|我|我们|刚才|之前|已经|其实|就是|是",
        RegexOption.IGNORE_CASE,
    )
    // LIVE-14: conservative standalone-topic and topic-comparison candidates without interrogatives.
    private const val topicPhrase = """[A-Za-z0-9+#._-]+(?:\s+[A-Za-z0-9+#._-]+){0,2}"""
    private val standaloneComparison = Regex(
        """^\s*(?:compare\s+)?(?:the\s+)?($topicPhrase)\s+(?:and|vs\.?|versus|with)\s+($topicPhrase)\s*[.。?？!！]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val leadingNonTopicWord = Regex(
        "^(?:the|a|an|this|that|these|those|some|many|all|most|each|every|any|no|none|here|there|today|tomorrow|yesterday|now|then|just|very|really|so|too|also|and|but|or|well|yeah|yes|sure|alright|okay|ok)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val personalOrStopWord = Regex(
        "\\b(?:i|me|my|mine|we|us|our|you|your|yours|he|him|his|she|her|hers|it|its|they|them|their|theirs|this|that|these|those|who|whom|whose|what|which|where|when|why|how|thanks|thank|please|hello|hi|hey|good\\s+morning|good\\s+afternoon|good\\s+evening|nice\\s+to\\s+meet\\s+you|okay|ok|next|continue)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val conversationNoise = Regex(
        "^(?:ok(?:ay)?[\\s,]*(?:next|continue|go\\s+on|then)?|next|continue|go\\s+on|good\\s+(?:morning|afternoon|evening|night)(?:,\\s*nice\\s+to\\s+meet\\s+you)?|nice\\s+to\\s+meet\\s+you|(?:thanks|thank\\s+you)(?:\\s+very\\s+much)?|hello(?:\\s+there)?|hi(?:\\s+there)?|hey|yeah|yes|right|sure|alright|all\\s+right|嗯+|好的|下一个|继续|行|可以)[.!。！,，\\s]*$",
        RegexOption.IGNORE_CASE,
    )
    private val technicalConcept = Regex(
        "\\b(?:object|creation|allocation|initialization|lifecycle|class(?:es)?|abstract|interfaces?|inheritance|encapsulation|polymorphism|abstraction|loading|loaders?|memory|heap|stack|threads?|garbage|collection|gc|jvm|bytecode|compil(?:e|er|ation)|runtime|interpreter|pointer|reference|immutable|mutable|mutation|generics?|lambda|closure|coroutine|stream|buffer|channel|pool|scheduler|scheduling|concurrency|concurrent|parallel|lock|locks|deadlock|synchronization|atomic|transactions?|acid|isolation|mvcc|index(?:es)?|b-?tree|lsm|cache|caching|lru|ttl|eviction|sharding|shard|partition|replication|replica|consistency|consensus|quorum|raft|paxos|availability|scalability|throughput|latency|performance|protocol|network|tcp|udp|http|https|dns|load\\s+balanc(?:er|ing)|gateway|proxy|rate\\s+limit(?:ing)?|circuit\\s+breaker|retry|timeout|idempotency|saga|outbox|webhook|rest|graphql|grpc|rpc|orm|sql|nosql|database|schema|migration|normalization|dependency|injection|inversion\\s+of\\s+control|bean|component|annotation|reflection|serialization|deserialization|model|pattern|architecture|design|structure|algorithm|complexity|system|service|microservices?|mesh|observability|monitoring|tracing|logging|metrics|deployment|orchestration|container|kubernetes|docker|pipeline|queue|pub/?sub|events?|sourcing|streaming|batch|reactive|async|asynchronous|await|promise|future|callback|virtual\\s+machine|ownership|borrow|checker|copy|zero\\s+copy|hashing|bloom\\s+filter|map|set|list|array|tree|graph|sort|search|token|oauth|jwt|tls|ssl|certificate|authentication|authorization|encryption|firewall|cdn|storage|disk|file\\s+system|kernel|process|operating\\s+system|linux|java|kotlin|python|golang|rust|javascript|typescript|c\\+\\+|spring|react|vue|android|ios|computing|quantum|llms?|ai|distributed|feature\\s+flags?|resilien(?:ce|t)|method(?:s)?|function(?:s)?|variable(?:s)?|constant(?:s)?|constructor(?:s)?|destructor(?:s)?|overload(?:ing|s)?|override(?:s|ing)?|recursion|iteration|types?|api(?:s)?|sdk|framework|library|module(?:s)?|package(?:s)?|namespace(?:s)?|client(?:s)?|server(?:s)?|router|handler|middleware|adapter|decorator|factory|singleton|observer|builder|strategy|visitor|oop|solid)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val finitePredicate = Regex(
        "\\b(?:is|are|was|were|be|been|being|has|have|had|do|does|did|can|could|would|will|should|must|may|might|include[sd]?|provide[sd]?|contain[sd]?|depend[sd]?|make[sd]?|mean[sd]?|work[sd]?|use[sd]?|used|handle[sd]?|support[sd]?|allow[sd]?|require[sd]?|consist[sd]?|explain(?:ed|s)?|discuss(?:ed|es)?|mention(?:ed|s)?|cover(?:ed|s)?|learn(?:ed|s)?|stud(?:y|ied|ies)|read|said|talk(?:ed|s)?|think|believe|feel|know|want|need)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val commonNonTechnicalWords = setOf(
        "good", "great", "nice", "okay", "ok", "thank", "thanks", "hello", "morning", "afternoon", "evening",
        "meet", "please", "sorry", "well", "yeah", "yes", "sure", "right", "fine", "cool", "awesome",
        "the", "a", "an", "this", "that", "these", "those", "some", "many", "all", "most", "each", "every", "any",
        "today", "tomorrow", "yesterday", "here", "there", "people", "thing", "things", "weather", "time",
    )
    private val comparisonConnector = Regex("(?:\\bbetween\\b|\\bversus\\b|\\bvs\\.?\\b|\\band\\b|和|与|跟|同|对比|比较)", RegexOption.IGNORE_CASE)
    private val cacheTopicCue = Regex("redis|memcached|缓存|cache|guava|ehcache|caffeine", RegexOption.IGNORE_CASE)
    private val technicalTopics = listOf(
        "HashMap", "ConcurrentHashMap", "Hashtable", "StringBuilder", "StringBuffer", "String",
        "ArrayList", "LinkedList", "ThreadPoolExecutor", "ThreadLocal", "JVM", "GC", "Kafka", "RabbitMQ",
        "Redis", "MySQL", "PostgreSQL", "MongoDB", "InnoDB", "Spring Boot", "Spring Cloud", "Spring MVC",
        "Kubernetes", "Docker", "Nginx", "MyBatis", "JUC", "AQS", "MVCC", "OOM", "QPS", "SQL", "TCP", "UDP", "HTTP",
    )
    private val genericTopics = listOf(
        "项目", "订单系统", "订单查询", "简历", "索引", "数据库", "缓存", "消息队列", "线程池", "分布式锁",
        "微服务", "分布式事务", "高并发", "网络", "操作系统", "垃圾回收", "类加载", "并发", "事务", "锁",
    )
    private val repeatedLatinLetters = Regex("([a-z])\\1+")
    private fun squeezeRepeatedLetters(value: String): String = value.replace(repeatedLatinLetters, "$1")

    fun analyze(
        text: String,
        rawText: String = "",
        contextHints: String = "",
        activeTopic: String = "",
        comparisonContext: List<String> = emptyList(),
    ): SpokenQuestionFrame {
        val raw = rawText.ifBlank { text }
        val (normalized, termCorrections) = SpokenTermNormalizer.normalize(text.trim(), contextHints)
        val compact = compactSpeech(normalized)
        val lower = compact.lowercase()
        val stripped = stripFillers(compact)
        val lowerStripped = stripped.lowercase()
        val correction = parseCorrection(compact, lower)
        val correctedText = if (correction != null) {
            // Keep the full utterance for intent detection, but ensure the replacement object is visible.
            if (correction.replacement.isNotBlank() && !compact.contains(correction.replacement)) {
                "${correction.replacement} $compact"
            } else compact
        } else compact
        val analysis = stripFillers(correctedText)
        val analysisCore = analysis.trimEnd('.', '!', '。', '！').trim()
        val analysisLower = analysisCore.lowercase()
        val squeezedLower = squeezeRepeatedLetters(analysisLower)

        val reported = reportedSpeech.containsMatchIn(compact)
        val hasQuestionMark = Regex("\\?|？").containsMatchIn(compact)
        val self = !reported && selfAnswer.containsMatchIn(compact) && !hasQuestionMark
        val eval = evaluation.matches(stripped) || (Regex("^(?:good|great|nice|excellent|awesome|不错|很好|挺好的|可以|没问题)[.!。！]?$", RegexOption.IGNORE_CASE).matches(stripped))
        val declarative = isDeclarative(analysis)
        val reanswer = explicitReanswer.containsMatchIn(compact)
        val compareTopics = extractComparisonObjects(analysis)
        val rawTopics = extractTopics(correctedText, compareTopics)
        val correctionTopic = correction?.replacementTopic?.takeIf { it.isNotBlank() }
        val topics = if (correctionTopic != null) {
            (listOf(correctionTopic) + rawTopics.filter { it.equals(correctionTopic, ignoreCase = true) }).distinct()
        } else rawTopics
        val primaryTopic = correctionTopic ?: compareTopics.firstOrNull() ?: topics.firstOrNull().orEmpty()
        val implicitQuestion = implicitQuestionEn.matches(analysisCore) && topics.isNotEmpty() && !reported && !self && !eval
        val missing = detectMissing(analysisCore, if (correctionTopic != null) emptyList() else compareTopics, topics)
        val isShortObjectFollowUp = detectShortObjectFollowUp(analysis, topics)
        val aspectFollowUp = detectAspectFollowUp(analysis)
        val negated = Regex("(?i)(?:不是|没有|不会|不能|无法|并不|并非|从不|\\bnot\\b|\\bno\\b|\\bnever\\b|\\bwithout\\b|\\bcannot\\b)").containsMatchIn(analysis)
        val conversationNoise = isConversationNoiseText(analysis, stripped)
        val standaloneComparisonPrompt = isStandaloneComparisonPrompt(analysisCore) && !reported && !self && !eval && !declarative && !conversationNoise
        val generalTopicCandidate = detectGeneralTopicCandidate(
            analysis = analysis,
            analysisCore = analysisCore,
            topics = topics,
            reported = reported,
            self = self,
            eval = eval,
            declarative = declarative,
            noise = conversationNoise,
            hasQuestionMark = Regex("\\?|？").containsMatchIn(analysisCore),
        )
        val rawRelation = detectRelation(analysisLower)
        val relation = if (standaloneComparisonPrompt) "difference" else rawRelation
        val actions = extractActions(analysisLower)
        val rawIntent = detectIntent(analysisLower, reanswer, relation, actions)
        val intent = if (standaloneComparisonPrompt) OralIntent.DIFFERENCE else rawIntent
        val topicPrompt = (topicPromptZh.containsMatchIn(analysisLower) ||
            topicPromptEn.containsMatchIn(analysisLower) || topicPromptEn.containsMatchIn(squeezedLower)) &&
            topics.isNotEmpty() && !topicPromptBlocker.containsMatchIn(analysis) &&
            !isDeclarative(analysis) && !reported && !self && !eval
        val hasCue = isEnglishInterviewPrompt(analysisCore) || hasQuestionCue(analysisCore, squeezedLower) || topicPrompt
        val needsContext = ((isShortObjectFollowUp && topics.isEmpty()) || aspectFollowUp) &&
            missing.isEmpty() && !reanswer && !conversationNoise
        val isQuestion = reanswer || implicitQuestion || (hasCue && !declarative && !reported && !self && !eval && !conversationNoise) ||
            (correction != null && (hasCue || correction.replacement.isNotBlank())) ||
            (isShortObjectFollowUp && topics.isNotEmpty()) ||
            ((standaloneComparisonPrompt || generalTopicCandidate) && !declarative && !reported && !self && !eval && !conversationNoise) ||
            (needsContext && !declarative && !reported && !self && !eval && !conversationNoise)
        val isStatement = !isQuestion && (eval || self || reported || declarative || conversationNoise)
        val incomplete = missing.isNotEmpty() ||
            (detectIncomplete(analysis) && !declarative && !reported && !self && !eval && !conversationNoise)
        val requiresSemanticCheck = generalTopicCandidate && !standaloneComparisonPrompt &&
            !isEnglishInterviewPrompt(analysisCore) && !topicPrompt
        val asksCaches = (intent == OralIntent.DIFFERENCE || relation == "difference") &&
            cacheTopicCue.containsMatchIn(analysis) &&
            (comparisonContext + topics).count { cacheTopicCue.containsMatchIn(it) } >= 2
        val effectiveTopic = primaryTopic.ifBlank { topics.firstOrNull().orEmpty() }
        val fp = if (requiresSemanticCheck) {
            compact.lowercase().replace(Regex("[\\s,，。.!?！？、]"), "")
        } else {
            buildFingerprint(effectiveTopic, topics, intent, actions, relation, compact)
        }
        return SpokenQuestionFrame(
            rawText = raw,
            canonicalText = correctedText,
            compactText = compact,
            intent = intent,
            topics = topics,
            primaryTopic = effectiveTopic,
            actions = actions,
            relation = relation,
            negated = negated,
            isQuestion = isQuestion,
            isStatement = isStatement,
            isEvaluation = eval,
            isSelfAnswer = self,
            isReported = reported,
            isIncomplete = incomplete,
            missing = missing,
            needsContext = needsContext,
            isShortObjectFollowUp = isShortObjectFollowUp,
            isExplicitReanswer = reanswer,
            correction = correction,
            compareTopics = compareTopics,
            asksAboutComparisonOfCaches = asksCaches,
            fingerprint = fp,
            corrections = termCorrections,
            isConversationNoise = conversationNoise,
            requiresSemanticCheck = requiresSemanticCheck,
        )
    }

    fun compactSpeech(text: String): String = text
        .replace(Regex("[\\u2026]+|\\.{3,}"), "…")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun stripFillers(text: String): String {
        var result = text.trim()
        repeat(4) {
            val next = result.replace(fillerLead, "").trim()
            if (next == result) return@repeat
            result = next
        }
        return fillerAny.replace(result, " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun parseCorrection(compact: String, lower: String): SpokenCorrection? {
        notButPattern.find(compact)?.let { m ->
            val old = m.groupValues[1].trim()
            val replacement = m.groupValues[2].trim()
            val topic = extractTopics(replacement).firstOrNull() ?: replacement.take(30)
            return SpokenCorrection("不是…是", old, replacement, topic)
        }
        val marker = correctionMarker.find(compact) ?: return null
        // "不是" as a negated answer ("不是这样的") is not a correction unless followed by a replacement.
        val after = compact.substring(marker.range.last + 1).trimStart(' ', ',', '，', '.', '。', '…', '-', '—')
        if (after.isBlank()) return null
        val leading = after.takeWhile { it !in ".。!?！？,，;；" }.trim()
        val replacementTopic = extractTopics(leading).firstOrNull()
            ?: extractTopics(after).firstOrNull()
            ?: leading.take(30).takeIf { it.isNotBlank() && !hasQuestionCue(leading) }.orEmpty()
        val before = compact.substring(0, marker.range.first).trim().trimEnd('…', '.', '，', ',', '-', '—')
        return SpokenCorrection(marker.value, before.takeLast(40), after, replacementTopic.ifBlank { leading.take(30) })
    }

    private fun hasQuestionCue(text: String, squeezedLower: String = squeezeRepeatedLetters(text.lowercase())): Boolean {
        val lower = text.lowercase()
        if (Regex("\\?|？").containsMatchIn(text)) return true
        if (questionCueEn.containsMatchIn(lower) || questionCueEn.containsMatchIn(squeezedLower)) return true
        if (questionCueZh.containsMatchIn(lower)) return true
        return false
    }

    private fun hasInterrogativeCue(text: String, squeezedLower: String = squeezeRepeatedLetters(text.lowercase())): Boolean {
        val lower = text.lowercase()
        if (Regex("\\?|？").containsMatchIn(text)) return true
        if (questionCueEn.containsMatchIn(lower) || questionCueEn.containsMatchIn(squeezedLower)) return true
        if (interrogativeCueZh.containsMatchIn(lower)) return true
        return false
    }

    private fun detectAspectFollowUp(text: String): Boolean {
        val clean = text.trim().trimEnd('.', '!', '。', '！')
        if (clean.length > 48) return false
        return Regex(
            "^(?:and|so|what\\s+about|how\\s+about|那|那么|还有|另外)?\\s*" +
                "(?:for\\s+example|for\\s+instance|examples?|performance|latency|throughput|trade-?offs?|" +
                "advantages?|disadvantages?|benefits?|drawbacks?|limitations?|complexity|principles?|mechanism|" +
                "internals?|implementation|use\\s+cases?|性能|原理|底层|实现|细节|复杂度|优缺点|why|how|" +
                "what\\s+else|elaborate|continue|tell\\s+me\\s+more|more\\s+details)" +
                "\\s*(?:呢|吗|\\?|？)?$",
            RegexOption.IGNORE_CASE,
        ).matches(clean)
    }

    private fun detectShortObjectFollowUp(text: String, topics: List<String>): Boolean {
        val trimmed = text.trim()
        val clean = trimmed.trimEnd('.', '!', '?', '。', '！', '？', '…').trim()
        if (clean.isEmpty() || clean.length > 36) return false
        val startsFollowPrefix = Regex("^(?:and|so|what\\s+about|how\\s+about|那|那么|还有|另外)(?:\\s+|$)", RegexOption.IGNORE_CASE)
            .containsMatchIn(clean)
        val endsParticle = Regex("(?:呢|吗)\\s*$").containsMatchIn(trimmed)
        if (!startsFollowPrefix && !endsParticle) return false
        // Real interrogative sentences ("What is JVM?") are full questions, never bare-object follow-ups.
        if (Regex(
                "^(?:what|how|why|when|where|which|who|whom|whose|is|are|was|were|do|does|did|can|could|would|will|should|explain|describe|compare|tell|introduce|walk|please)" +
                    "|^(?:什么|为什么|为何|怎么|如何|哪些|哪种|哪个|解释|介绍|说说|讲讲|谈谈|请问)",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(clean)
        ) return false
        return Regex(
            "^(?:and|so|what\\s+about|how\\s+about|那|那么|还有|另外)?\\s*[\\p{IsHan}A-Za-z0-9+#._-]+(?:\\s+[A-Za-z0-9+#._-]+){0,2}\\s*(?:呢|吗|\\?|？)?$",
            RegexOption.IGNORE_CASE,
        ).matches(clean) &&
            (topics.isNotEmpty() || clean.matches(Regex("(?i)^(?:and|so|what about|how about|那|那么|还有|另外)?\\s*(?:呢|吗|\\?)?$")))
    }

    private fun detectMissing(text: String, compareTopics: List<String>, topics: List<String>): Set<OralMissing> {
        val result = LinkedHashSet<OralMissing>()
        if (modifiedRequest.containsMatchIn(text) && unfinishedRequest.containsMatchIn(text)) {
            result += OralMissing.OBJECT
        }
        val lower = text.lowercase()
        val diffCue = Regex("(?:difference|differences|compare|comparison|区别|差别|差异|不同|对比|比较|vs\\.?|versus)", RegexOption.IGNORE_CASE)
        if (diffCue.containsMatchIn(text)) {
            if (compareTopics.size < 2) {
                // "What is the difference between String…" / "String 和有什么区别" / "有什么区别" all miss the target.
                result += OralMissing.COMPARISON_TARGET
            }
            if (Regex("(?:和|与|跟|同|and|or)\\s*(?:什么|啥|哪|呢|\\?|？|$)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
                result += OralMissing.COMPARISON_TARGET
            }
        }
        if (Regex("^(?:what'?s|what\\s+is)?\\s*(?:the\\s+)?difference\\s+between\\s+.+?(?:and|versus|vs\\.?)\\s*$", RegexOption.IGNORE_CASE).matches(text.trim())) {
            result += OralMissing.COMPARISON_TARGET
        }
        if (Regex("^(?:如果|假如|假设|要是|万一|if\\b|when\\b)", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            val hasConsequence = Regex("(?:怎么办|怎么处理|怎么解决|如何解决|如何处理|会发生什么|会怎么样|你会怎么做|怎么保证|如何保证|what\\s+(?:would|will|do|should)|how\\s+(?:would|do|will|can)|then\\s+what|what\\s+happens)", RegexOption.IGNORE_CASE)
            if (!hasConsequence.containsMatchIn(text)) result += OralMissing.CONDITION
        }
        if (Regex("(?:比如|例如|包括|such\\s+as|for\\s+example|like)\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
            Regex("(?:、|,|，|\\band\\b|\\bor\\b|以及|还有)\\s*$", RegexOption.IGNORE_CASE).containsMatchIn(text) && !Regex("[?？]").containsMatchIn(text)
        ) {
            result += OralMissing.LIST_ITEM
        }
        // A question that only asks "有什么区别" with no entities also misses both comparison sides.
        if (Regex("^(?:有什么区别|有什么不同|有什么区别呢|怎么区分)[?？]?$").matches(text.trim())) {
            result += OralMissing.COMPARISON_TARGET
        }
        // "HashMap 的底层…" / "HashMap 的" stops before the topic noun: wait for "数据结构/原理".
        val trimmedCore = text.trim()
        if (topics.isNotEmpty() && !diffCue.containsMatchIn(trimmedCore) &&
            Regex("(?:的|的底层)$").containsMatchIn(trimmedCore) &&
            !topicPromptZh.containsMatchIn(trimmedCore.lowercase())
        ) {
            result += OralMissing.OBJECT
        }
        // Bare object question "Kafka?" without an action is ambiguous unless it is an explicit topic prompt.
        if (compareTopics.isEmpty() && topics.size == 1 && Regex("^[\\p{IsHan}A-Za-z0-9+#._ -]+[?？]?$").matches(text.trim()) &&
            !topicPromptZh.containsMatchIn(lower) && !topicPromptEn.containsMatchIn(lower) &&
            !Regex("(?:是什么|what\\s+is|how\\s+does|怎么|如何|原理|机制|区别|difference)", RegexOption.IGNORE_CASE).containsMatchIn(text)
        ) {
            // handled by short-object follow-up/context logic, not automatically a full question
        }
        return result
    }

    private fun detectIncomplete(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.endsWith('…') || trimmed.endsWith("...")) return true
        if (Regex("^(?:如果|假如|假设|要是|万一|if\\b|when\\b)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed) &&
            !Regex("(?:怎么办|怎么处理|怎么解决|如何解决|如何处理|会怎么样|what\\s+would|how\\s+would|what\\s+happens)", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
        ) return true
        if (trimmed.endsWith('，') || trimmed.endsWith(',') || trimmed.endsWith('、') || trimmed.endsWith('：') || trimmed.endsWith(':')) return true
        return false
    }

    private fun isDeclarative(text: String): Boolean {
        if (text.isBlank()) return true
        if (implicitQuestionEn.matches(text.trim().trimEnd('.', '!', '。', '！', '?', '？'))) return false
        if (isEnglishInterviewPrompt(text) || hasInterrogativeCue(text)) return false
        // Statements with a predicate and no strong question/request cue are background/topic statements.
        if (Regex("(?:是|为|用了|用于|应用于|用在|使用|采用|基于|通过|包括|分为|属于|就是|有|没有|叫做|称为|表示|意味着|依赖|保证|提供|支持|包含|会|能|可以|需要|应该|必须|总是|通常|由.+组成|由.+实现)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return true
        if (Regex("\\b(?:is|are|was|were|uses?|used|provides?|supports?|contains?|includes?|depends?|means?|works?|has|have|had|consists?|allows?|requires?|handles?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)) return true
        return false
    }

    private fun extractComparisonObjects(text: String): List<String> {
        val trimmed = text.trim()
        val between = Regex("(?:difference\\s+between|compare)\\s+(.+?)(?:[?？]|$)", RegexOption.IGNORE_CASE).find(trimmed)?.groupValues?.get(1)
        val chinese = Regex("([\\p{IsHan}A-Za-z0-9+#._ -]{1,24}?)\\s*(?:和|与|跟|同)\\s*([\\p{IsHan}A-Za-z0-9+#._ -]{1,24}?)\\s*(?:的)?\\s*(?:之间)?\\s*(?:有什么|有啥|有何|的)?\\s*(?:区别|差别|差异|不同|关系|异同|优缺点|优劣|怎么区分)", RegexOption.IGNORE_CASE).find(trimmed)
        val english = Regex("(?:compare\\s+)?([A-Za-z0-9+#._-]+(?:\\s+[A-Za-z0-9+#._-]+){0,2})\\s+(?:and|with|vs\\.?|versus)\\s+([A-Za-z0-9+#._-]+(?:\\s+[A-Za-z0-9+#._-]+){0,2})", RegexOption.IGNORE_CASE).find(trimmed)
        val source = between ?: chinese?.let { "${it.groupValues[1]}和${it.groupValues[2]}" } ?: english?.value
        if (source.isNullOrBlank()) return emptyList()
        val cleaned = source.replace(Regex("(?:the\\s+)?(?:difference\\s+between|compare)\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("(?:之间)?(?:的)?(?:区别|差别|差异|不同|关系|异同|优缺点|优劣|怎么区分|是什么|有哪些|有什么|有啥|有何).*$"), "")
            .trim()
        val parts = cleaned.split(Regex("\\s*(?:,|，|、|和|与|跟|同|\\band\\b|\\bwith\\b|\\bvs\\.?\\b|\\bversus\\b)\\s*", RegexOption.IGNORE_CASE))
            .map { it.trim().trimEnd('?', '？', '.', '。', '…').trim() }
            .filter { it.isNotEmpty() && it.length <= 40 && it.lowercase() !in setOf("what", "whats", "the", "difference", "between", "compare") }
            .map { part ->
                val topic = extractTopics(part).firstOrNull()
                topic ?: part
            }
        return parts.distinct()
    }

    private fun extractTopics(text: String, compareTopics: List<String> = emptyList()): List<String> {
        if (standaloneTopic.matches(text)) return listOf(text.trimEnd('.', '。', '?', '？', '!', '！'))
        if (isSelfIntroductionPrompt(text)) return listOf("Self-introduction")
        val found = LinkedHashSet<String>()
        for (t in compareTopics) if (t.isNotBlank()) found += t
        for (term in technicalTopics.sortedByDescending { it.length }) {
            if (Regex("(?i)(?<![A-Za-z0-9_])${Regex.escape(term)}(?![A-Za-z0-9_])").containsMatchIn(text)) found += term
        }
        // Also capture capitalized / technical Latin tokens not in the lexicon (e.g., "Spring", "Kubernetes").
        Regex("\\b[A-Z][A-Za-z0-9+#._-]{1,24}\\b").findAll(text).forEach { m ->
            val token = m.value
            val stopTokens = setOf(
                "briefly", "quickly", "concisely", "what", "how", "why", "the", "and", "or", "is", "are", "do", "does",
                "can", "you", "your", "please", "explain", "compare", "tell", "me", "about", "between", "difference",
                "sorry", "mean", "kafka", "redis", "for", "in", "on", "with", "at", "to", "of", "from", "by", "as",
                "if", "so", "but", "then", "when", "where", "which", "who", "whom", "whose", "there", "here", "this",
                "that", "these", "those", "it", "we", "they", "he", "she", "him", "her", "them", "his", "its", "our",
                "my", "have", "has", "had", "was", "were", "will", "would", "should", "could", "may", "might", "must",
                "not", "no", "yes", "ok", "okay", "well", "next", "example", "performance", "why", "how",
                "first", "second", "last", "question", "one", "self", "introduction", "english", "introduce",
                "yourself", "do", "make", "give",
            )
            if (token.lowercase() !in stopTokens &&
                token !in found && found.none { it.equals(token, ignoreCase = true) }
            ) found += token
        }
        for (g in genericTopics) {
            if (text.contains(g) && found.none { it == g || it.contains(g) || g.contains(it) }) found += g
        }
        // Normalize known lowercase technical terms that appeared in canonical text.
        return found.toList()
    }

    private fun extractActions(lower: String): List<String> {
        val actions = ArrayList<String>()
        val pairs = listOf(
            "扩容" to "scale", "缩容" to "shrink", "重试" to "retry", "持久化" to "persist", "性能" to "performance",
            "延迟" to "latency", "吞吐" to "throughput", "原理" to "principle", "底层" to "internals", "实现" to "implementation",
            "数据结构" to "data-structure", "区别" to "difference", "不同" to "difference", "差异" to "difference",
            "优化" to "optimize", "排查" to "debug", "保证" to "guarantee", "顺序" to "ordering", "丢失" to "loss",
            "处理" to "handle", "解决" to "solve", "设计" to "design", "回收" to "gc", "线程安全" to "thread-safety",
            "事务" to "transaction", "索引" to "index", "缓存" to "cache", "为什么" to "reason", "举例" to "example",
            "项目" to "project", "经历" to "experience", "区别" to "difference", "类型" to "type",
            "怎么" to "mechanism", "如何" to "mechanism",
        )
        for ((cue, tag) in pairs) if (lower.contains(cue) && tag !in actions) actions += tag
        val enPairs = listOf(
            "scale|resize|expand|expansion" to "scale", "retry|retries" to "retry", "persist|persistence" to "persist",
            "performance|latency|throughput|slow" to "performance", "principle|internals?|underlying|work" to "internals",
            "implement|implementation|mechanism|how" to "mechanism", "difference|compare|versus|vs" to "difference",
            "optimi[sz]e|troubleshoot|debug" to "optimize", "guarantee|ensure|reliability|order" to "guarantee",
            "handle|process|deal" to "handle", "design|architecture" to "design", "garbage|gc|collect" to "gc",
            "thread[- ]?safe|concurren" to "concurrency", "transaction" to "transaction", "index" to "index",
            "cache" to "cache", "why|reason" to "reason", "example" to "example", "project|experience" to "project",
        )
        for ((pattern, tag) in enPairs) {
            if (Regex("\\b(?:$pattern)\\b", RegexOption.IGNORE_CASE).containsMatchIn(lower) && tag !in actions) actions += tag
        }
        return actions
    }

    private fun detectRelation(lower: String): String = when {
        Regex("(?:区别|差别|差异|不同|对比|比较|difference|compare|versus|vs\\.?|异同|优缺点|优劣|trade.?off)").containsMatchIn(lower) -> "difference"
        Regex("(?:为什么|为何|\\bwhy\\b|reason|原因)").containsMatchIn(lower) -> "reason"
        Regex("(?:怎么|如何|\\bhow\\b|原理|机制|底层|实现|流程|过程|扩容|重试|持久化|处理|保证|设计)").containsMatchIn(lower) -> "mechanism"
        Regex("(?:是什么|什么是|定义|\\bwhat\\s+is\\b|\\bwhat\\s+are\\b)").containsMatchIn(lower) -> "definition"
        Regex("(?:性能|延迟|吞吐|\\bperformance\\b|\\blatency\\b)").containsMatchIn(lower) -> "performance"
        else -> ""
    }

    private fun detectIntent(lower: String, reanswer: Boolean, relation: String, actions: List<String>): OralIntent {
        if (reanswer) return OralIntent.REANSWER
        if (Regex("(?:区别|差别|差异|不同|对比|比较|difference|compare|versus|vs\\.?|异同)").containsMatchIn(lower)) return OralIntent.DIFFERENCE
        if (Regex("(?:优缺点|优劣|取舍|trade.?off|pros\\s+and\\s+cons)").containsMatchIn(lower)) return OralIntent.TRADEOFF
        if (Regex("(?:为什么|为何|\\bwhy\\b|reason)").containsMatchIn(lower)) return OralIntent.REASON
        if (Regex("(?:举例|例子|\\bexample\\b)").containsMatchIn(lower)) return OralIntent.EXAMPLE
        if (Regex("(?:项目|经历|自我介绍|\\bproject\\b|\\bexperience\\b|tell\\s+me\\s+about\\s+yourself|self[\\s-]?introduction|introduce\\s+yourself)").containsMatchIn(lower)) return OralIntent.PROJECT
        if (Regex("(?:性能|延迟|吞吐|\\bperformance\\b|\\blatency\\b|\\bthroughput\\b)").containsMatchIn(lower)) return OralIntent.PERFORMANCE
        if (Regex("(?:是什么|什么是|定义|\\bwhat\\s+is\\b|\\bwhat\\s+are\\b|\\bwhat'?s\\b)").containsMatchIn(lower) && !Regex("(?:how|怎么|如何|原理|机制)").containsMatchIn(lower)) return OralIntent.DEFINITION
        if (relation == "mechanism" || "internals" in actions || "mechanism" in actions || "data-structure" in actions) return OralIntent.MECHANISM
        if (relation == "definition") return OralIntent.DEFINITION
        if (topicPromptZh.containsMatchIn(lower) || topicPromptEn.containsMatchIn(lower)) return OralIntent.TOPIC
        if (actions.isNotEmpty()) return OralIntent.MECHANISM
        return OralIntent.UNKNOWN
    }

    private fun buildFingerprint(
        primaryTopic: String,
        topics: List<String>,
        intent: OralIntent,
        actions: List<String>,
        relation: String,
        compact: String,
    ): String {
        // ASR may repeat the complete prompt with different casing/punctuation after two finals.
        // Do not collapse its two parts just because both contain the same technical term.
        // Without a subject, a generic action such as "underlying" cannot identify a question.
        if (modifiedRequest.containsMatchIn(compact) || delegation.containsMatchIn(compact) ||
            isAspectPrompt(compact) || isSelfIntroductionPrompt(compact) ||
            (topics.isEmpty() && primaryTopic.isBlank() && compact.any { it in 'a'..'z' || it in 'A'..'Z' })
        ) {
            return compact.lowercase().replace(Regex("""[\s,，。.!?！？、]"""), "")
        }
        val topicPart = (if (primaryTopic.isNotBlank()) listOf(primaryTopic) else emptyList())
            .plus(topics)
            .map { it.lowercase().trim() }
            .filter(String::isNotBlank)
            .distinct()
            .sorted()
            .joinToString("+")
        val actionPart = actions.distinct().sorted().joinToString("+")
        val numbers = Regex("\\d+(?:\\.\\d+)?").findAll(compact).joinToString("+") { it.value }
        if (topicPart.isBlank() && actionPart.isBlank()) {
            return compact.lowercase().replace(Regex("[\\s,，。.!?！？、]"), "")
        }
        return listOf(topicPart, intent.name, actionPart, relation, numbers).joinToString("|")
    }
}
