package com.interviewassistant.android

import java.util.Locale

internal enum class TechnicalVocabularyMatchBasis(val key: String) {
    CANONICAL_CASE_NORMALIZATION("canonical_case_normalization"),
    CONFIRMED_EXACT_ALIAS("confirmed_exact_alias"),
    CONFIRMED_PHONETIC_ALIAS_WITH_CONTEXT("confirmed_phonetic_alias_with_context"),
}

internal data class TechnicalVocabularyMatch(
    val originalSpan: String,
    val replacement: String,
    val startIndex: Int,
    val endIndex: Int,
    val termId: String,
    val canonicalTerm: String,
    val basis: TechnicalVocabularyMatchBasis,
    val matchedRule: String,
    val contextEvidence: List<String> = emptyList(),
)

internal data class TechnicalVocabularyCorrectionResult(
    val originalText: String,
    val suggestedText: String,
    val matches: List<TechnicalVocabularyMatch> = emptyList(),
) {
    val hasChanges: Boolean get() = matches.isNotEmpty() && suggestedText != originalText
}

/**
 * Conservative, offline, deterministic post-ASR matcher.
 *
 * Guarantees:
 * - Always preserves originalText verbatim alongside suggestedText and match evidence.
 * - Never calls LLMs or paid APIs, and never mutates ASR model state.
 * - Only ACTIVE entries and user-confirmed aliases participate; unconfirmed candidates and disabled terms are ignored.
 * - Longest-match-first prevents shorter terms (e.g. SQL, Spring, Redis, Flow) from corrupting longer terms
 *   (e.g. MySQL, Spring Boot, Redis Streams, StateFlow).
 * - Strict English word boundaries prevent partial matches (e.g. redistribution -> Redis, springtime -> Spring).
 * - Ambiguous terms (Go, Rust, Room, Spring, SQL, REST, etc.) and phonetic/fuzzy aliases never blindly rewrite
 *   ordinary prose; phonetic/fuzzy aliases always require user confirmation AND same-sentence technical context.
 */
internal object TechnicalVocabularyMatcher {
    private val sentenceDelimiters = charArrayOf('。', '.', '!', '?', '！', '？', ';', '；', '\n')
    private val cjkCharRegex = Regex("[\\p{IsHan}]")
    private val asciiWordRegex = Regex("[A-Za-z]+")

    private val technicalCueRegex = Regex(
        "(?i)(?<![A-Za-z0-9_])(" +
            "数据库|数据表|表结构|分区|分表|分库|建表|表空间|存储过程|触发器|视图|执行计划|联合索引|聚集索引|回表|死锁|读写分离|主备|" +
            "索引|慢查询|查询|事务|隔离级别|锁机制|主从|分库分表|持久层|缓存|穿透|击穿|雪崩|淘汰策略|" +
            "微服务|分布式|高并发|并发|多线程|线程池|协程|异步|回调|消息队列|注册中心|配置中心|网关|熔断|限流|负载均衡|" +
            "容器|集群|镜像|调度|编排|部署|节点|接口|协议|握手|序列化|反序列化|鉴权|令牌|源码|注解|依赖注入|编译器|" +
            "内存安全|所有权|垃圾回收|虚拟机|架构|框架|组件|后端|前端|移动端|客户端|服务端|排查|报错|性能|优化|延迟|吞吐|" +
            "向量|大模型|微调|推理|分词|召回|重排|智能体|语音识别|转写|热词|词库|" +
            "database|partition|sharding|replica|table|schema|query|index|transaction|cache|concurrency|coroutine|goroutine|microservice|cluster|container|" +
            "framework|compiler|memory|orm|dao|crud|api|sdk|jvm|k8s|sql|http|https|grpc|json|protobuf|backend|frontend|android|kotlin|oracle|postgresql|postgres" +
            ")(?![A-Za-z0-9_])",
    )

    private val englishProseNeighborStopwords = setOf(
        "a", "an", "the", "to", "in", "on", "at", "of", "for", "from", "into", "onto", "by", "with", "about",
        "before", "after", "under", "over", "this", "that", "these", "those", "my", "your", "our", "their", "his", "her",
        "we", "you", "they", "he", "she", "it", "i", "me", "us", "them",
        "can", "could", "will", "would", "shall", "should", "may", "might", "must", "let", "lets",
        "do", "does", "did", "dont", "is", "are", "was", "were", "be", "been", "being", "get", "gets", "got",
        "have", "has", "had", "take", "takes", "need", "needs", "please", "next", "last", "new", "old", "big", "small",
        "meeting", "conference", "living", "bed", "bath", "water", "iron", "flower", "weather", "customer", "top",
        "carefully", "document", "sentence", "home", "work", "here", "there", "now", "then",
    )

    private data class MatchRule(
        val entry: TechnicalVocabularyEntry,
        val patternText: String,
        val regex: Regex,
        val isCanonical: Boolean,
        val alias: TechnicalVocabularyAlias? = null,
    )

    private data class CandidateSpan(
        val rule: MatchRule,
        val startIndex: Int,
        val endIndex: Int,
        val originalSpan: String,
        val replacement: String,
        val basis: TechnicalVocabularyMatchBasis?,
        val contextEvidence: List<String>,
        val reserveOnly: Boolean,
    )

    fun suggestCorrection(
        text: String,
        entries: List<TechnicalVocabularyEntry>,
        contextHints: String = "",
    ): TechnicalVocabularyCorrectionResult {
        if (text.isEmpty() || entries.isEmpty()) {
            return TechnicalVocabularyCorrectionResult(originalText = text, suggestedText = text)
        }

        val activeEntries = entries.filter { it.isActive }
        if (activeEntries.isEmpty()) {
            return TechnicalVocabularyCorrectionResult(originalText = text, suggestedText = text)
        }

        val rules = buildRules(activeEntries)
        if (rules.isEmpty()) {
            return TechnicalVocabularyCorrectionResult(originalText = text, suggestedText = text)
        }

        val unambiguousCanonicalMatchers = activeEntries
            .filter { !it.ambiguous }
            .map { it.term to compileBoundaryRegex(it.term) }

        val candidates = ArrayList<CandidateSpan>()
        for (rule in rules) {
            for (match in rule.regex.findAll(text)) {
                val start = match.range.first
                val end = match.range.last + 1
                val matchedText = match.value
                val canonical = rule.entry.term

                if (rule.isCanonical && matchedText == canonical) {
                    // Already canonical casing: reserve span so shorter terms cannot overlap/mangle it.
                    candidates.add(
                        CandidateSpan(
                            rule = rule,
                            startIndex = start,
                            endIndex = end,
                            originalSpan = matchedText,
                            replacement = canonical,
                            basis = null,
                            contextEvidence = emptyList(),
                            reserveOnly = true,
                        ),
                    )
                    continue
                }

                if (isInsideCodeOrIdentifier(text, start, end)) {
                    continue
                }

                val sentenceBounds = findSentenceBounds(text, start, end)
                val sentence = text.substring(sentenceBounds.first, sentenceBounds.second)
                val localStart = start - sentenceBounds.first
                val localEnd = end - sentenceBounds.first

                val evaluation = evaluateCandidate(
                    rule = rule,
                    sentence = sentence,
                    localStart = localStart,
                    localEnd = localEnd,
                    contextHints = contextHints,
                    unambiguousMatchers = unambiguousCanonicalMatchers,
                )
                if (evaluation != null) {
                    candidates.add(
                        CandidateSpan(
                            rule = rule,
                            startIndex = start,
                            endIndex = end,
                            originalSpan = matchedText,
                            replacement = canonical,
                            basis = evaluation.first,
                            contextEvidence = evaluation.second,
                            reserveOnly = false,
                        ),
                    )
                }
            }
        }

        if (candidates.isEmpty()) {
            return TechnicalVocabularyCorrectionResult(originalText = text, suggestedText = text)
        }

        // Longest-match-first, canonical before alias, left-to-right.
        candidates.sortWith(
            compareByDescending<CandidateSpan> { it.endIndex - it.startIndex }
                .thenByDescending { it.rule.isCanonical }
                .thenBy { it.startIndex },
        )

        val occupied = BooleanArray(text.length)
        val accepted = ArrayList<CandidateSpan>()
        for (candidate in candidates) {
            var overlaps = false
            for (i in candidate.startIndex until candidate.endIndex) {
                if (occupied[i]) {
                    overlaps = true
                    break
                }
            }
            if (overlaps) continue
            for (i in candidate.startIndex until candidate.endIndex) {
                occupied[i] = true
            }
            if (!candidate.reserveOnly && candidate.basis != null && candidate.originalSpan != candidate.replacement) {
                accepted.add(candidate)
            }
        }

        if (accepted.isEmpty()) {
            return TechnicalVocabularyCorrectionResult(originalText = text, suggestedText = text)
        }

        accepted.sortBy { it.startIndex }
        val builder = StringBuilder(text.length + 16)
        var cursor = 0
        val matches = ArrayList<TechnicalVocabularyMatch>(accepted.size)
        for (span in accepted) {
            builder.append(text, cursor, span.startIndex)
            builder.append(span.replacement)
            cursor = span.endIndex
            matches.add(
                TechnicalVocabularyMatch(
                    originalSpan = span.originalSpan,
                    replacement = span.replacement,
                    startIndex = span.startIndex,
                    endIndex = span.endIndex,
                    termId = span.rule.entry.id,
                    canonicalTerm = span.rule.entry.term,
                    basis = span.basis!!,
                    matchedRule = span.rule.patternText,
                    contextEvidence = span.contextEvidence,
                ),
            )
        }
        builder.append(text, cursor, text.length)

        return TechnicalVocabularyCorrectionResult(
            originalText = text,
            suggestedText = builder.toString(),
            matches = matches,
        )
    }

    private fun evaluateCandidate(
        rule: MatchRule,
        sentence: String,
        localStart: Int,
        localEnd: Int,
        contextHints: String,
        unambiguousMatchers: List<Pair<String, Regex>>,
    ): Pair<TechnicalVocabularyMatchBasis, List<String>>? {
        val sentenceWithoutTarget = sentence.substring(0, localStart) + " " + sentence.substring(localEnd)

        if (rule.isCanonical) {
            if (!rule.entry.ambiguous) {
                return TechnicalVocabularyMatchBasis.CANONICAL_CASE_NORMALIZATION to emptyList()
            }
            // Ambiguous canonical term (e.g. Go, Rust, Room, Spring, SQL, REST, Flow):
            // Block ordinary English prose; require same-sentence technical context + (CJK sentence or explicit hint).
            if (hasOrdinaryEnglishProseNeighbors(sentence, localStart, localEnd)) {
                return null
            }
            val evidence = collectTechnicalEvidence(
                sentenceWithoutTarget = sentenceWithoutTarget,
                ownTerm = rule.entry.term,
                unambiguousMatchers = unambiguousMatchers,
            )
            if (evidence.isEmpty()) return null

            val hasCjkInSentence = cjkCharRegex.containsMatchIn(sentence)
            val hintedInContext = contextHints.isNotBlank() &&
                compileBoundaryRegex(rule.entry.term).containsMatchIn(contextHints)
            if (!hasCjkInSentence && !hintedInContext) return null

            val finalEvidence = if (hintedInContext) {
                (evidence + "hint:${rule.entry.term}").distinct()
            } else {
                evidence
            }
            return TechnicalVocabularyMatchBasis.CANONICAL_CASE_NORMALIZATION to finalEvidence
        }

        val alias = rule.alias ?: return null
        if (!alias.isEligibleForMatching()) return null

        return when (alias.matchKind) {
            AliasMatchKind.PHONETIC_OR_FUZZY -> {
                // Phonetic/fuzzy aliases ALWAYS require same-sentence technical context.
                val evidence = collectTechnicalEvidence(
                    sentenceWithoutTarget = sentenceWithoutTarget,
                    ownTerm = rule.entry.term,
                    unambiguousMatchers = unambiguousMatchers,
                )
                if (evidence.isEmpty()) return null
                // If an English-only phonetic alias (e.g. "read this") appears in pure-English prose
                // without explicit hint or CJK technical context, stay conservative unless hinted + tech cue.
                val aliasIsAsciiLettersAndSpaces = alias.text.all { it in 'a'..'z' || it in 'A'..'Z' || it == ' ' }
                if (aliasIsAsciiLettersAndSpaces && !cjkCharRegex.containsMatchIn(sentence)) {
                    val hinted = contextHints.isNotBlank() &&
                        compileBoundaryRegex(rule.entry.term).containsMatchIn(contextHints)
                    if (!hinted) return null
                }
                TechnicalVocabularyMatchBasis.CONFIRMED_PHONETIC_ALIAS_WITH_CONTEXT to evidence
            }

            AliasMatchKind.EXACT_SPELLING -> {
                val needsContext = alias.requiresTechnicalContext || rule.entry.ambiguous
                if (!needsContext) {
                    TechnicalVocabularyMatchBasis.CONFIRMED_EXACT_ALIAS to emptyList()
                } else {
                    if (hasOrdinaryEnglishProseNeighbors(sentence, localStart, localEnd)) {
                        return null
                    }
                    val evidence = collectTechnicalEvidence(
                        sentenceWithoutTarget = sentenceWithoutTarget,
                        ownTerm = rule.entry.term,
                        unambiguousMatchers = unambiguousMatchers,
                    )
                    if (evidence.isEmpty()) return null
                    TechnicalVocabularyMatchBasis.CONFIRMED_EXACT_ALIAS to evidence
                }
            }
        }
    }

    private fun collectTechnicalEvidence(
        sentenceWithoutTarget: String,
        ownTerm: String,
        unambiguousMatchers: List<Pair<String, Regex>>,
    ): List<String> {
        val evidence = LinkedHashSet<String>()
        for (cueMatch in technicalCueRegex.findAll(sentenceWithoutTarget)) {
            val value = cueMatch.value.trim()
            if (value.isNotEmpty() && !value.equals(ownTerm, ignoreCase = true)) {
                evidence.add(value)
                if (evidence.size >= 4) return evidence.toList()
            }
        }
        for ((term, regex) in unambiguousMatchers) {
            if (term.equals(ownTerm, ignoreCase = true)) continue
            if (regex.containsMatchIn(sentenceWithoutTarget)) {
                evidence.add(term)
                if (evidence.size >= 4) return evidence.toList()
            }
        }
        return evidence.toList()
    }

    internal fun isInsideCodeOrIdentifier(
        sentence: String,
        localStart: Int,
        localEnd: Int,
    ): Boolean {
        // Inside inline backtick code span (`...`)
        var backticksBefore = 0
        for (i in 0 until localStart) {
            if (sentence[i] == '`') backticksBefore++
        }
        if (backticksBefore % 2 == 1) return true

        val prev = if (localStart > 0) sentence[localStart - 1] else null
        val next = if (localEnd < sentence.length) sentence[localEnd] else null

        // Adjacent to code/path/member-access/identifier separators: obj.term, term.foo, /term, term/bar, term(), foo-term, term_bar, @term
        if (prev != null && prev in charArrayOf('.', '/', '\\', '_', '-', '$', '@', ':', '#')) return true
        if (next != null && next in charArrayOf('/', '\\', '_', '-', '(', '$', '@', ':')) return true
        // Trailing '.' only blocks member access / file extension (e.g. "PGCl.init" or "oracle.sql"), NOT sentence-final period.
        if (next == '.' && localEnd + 1 < sentence.length && sentence[localEnd + 1].isAsciiWordChar()) return true
        return false
    }

    private fun hasOrdinaryEnglishProseNeighbors(
        sentence: String,
        localStart: Int,
        localEnd: Int,
    ): Boolean {
        val before = sentence.substring(0, localStart).trimEnd()
        val after = sentence.substring(localEnd).trimStart()

        val prevWord = asciiWordRegex.findAll(before).lastOrNull()?.let { m ->
            if (m.range.last == before.length - 1) m.value.lowercase(Locale.ROOT) else null
        }
        val nextWord = asciiWordRegex.find(after)?.let { m ->
            if (m.range.first == 0) m.value.lowercase(Locale.ROOT) else null
        }
        return (prevWord != null && prevWord in englishProseNeighborStopwords) ||
            (nextWord != null && nextWord in englishProseNeighborStopwords)
    }

    private fun buildRules(activeEntries: List<TechnicalVocabularyEntry>): List<MatchRule> {
        val rules = ArrayList<MatchRule>(activeEntries.size * 2)
        for (entry in activeEntries) {
            val term = entry.term.trim()
            if (term.length >= TechnicalVocabularyLimits.MIN_ALIAS_LENGTH) {
                rules.add(
                    MatchRule(
                        entry = entry,
                        patternText = term,
                        regex = compileBoundaryRegex(term),
                        isCanonical = true,
                    ),
                )
            }
            for (alias in entry.confirmedAliases) {
                rules.add(
                    MatchRule(
                        entry = entry,
                        patternText = alias.text,
                        regex = compileBoundaryRegex(alias.text),
                        isCanonical = false,
                        alias = alias,
                    ),
                )
            }
        }
        return rules
    }

    private fun findSentenceBounds(text: String, start: Int, end: Int): Pair<Int, Int> {
        val sentenceStart = if (start <= 0) {
            0
        } else {
            text.lastIndexOfAny(sentenceDelimiters, start - 1) + 1
        }
        val sentenceEnd = if (end >= text.length) {
            text.length
        } else {
            text.indexOfAny(sentenceDelimiters, end).let { if (it < 0) text.length else it }
        }
        return sentenceStart to sentenceEnd
    }

    internal fun compileBoundaryRegex(pattern: String): Regex {
        val trimmed = pattern.trim()
        val escaped = Regex.escape(trimmed)
        val leftBoundary = if (trimmed.first().isAsciiWordChar()) "(?<![A-Za-z0-9_])" else ""
        val rightBoundary = if (trimmed.last().isAsciiWordChar() || trimmed.last() == '+' || trimmed.last() == '#') {
            "(?![A-Za-z0-9_])"
        } else {
            ""
        }
        return Regex("$leftBoundary$escaped$rightBoundary", RegexOption.IGNORE_CASE)
    }

    private fun Char.isAsciiWordChar(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'
}

/**
 * Explicit integration facade for future wiring into TechnicalTermNormalizer / InterviewViewModel.
 * Keeps original transcript text intact while surfacing conservative local vocabulary suggestions.
 */
internal object TechnicalVocabularyIntegration {
    fun normalizeTranscript(
        text: String,
        entries: List<TechnicalVocabularyEntry>,
        contextHints: String = "",
    ): TechnicalVocabularyCorrectionResult =
        TechnicalVocabularyMatcher.suggestCorrection(
            text = text,
            entries = entries,
            contextHints = contextHints,
        )

    /**
     * Composes local technical vocabulary matching with an optional legacy normalizer callback
     * (such as TechnicalTermNormalizer.normalizeTechnicalTerms) while preserving originalText.
     */
    fun normalizeWithOptionalLegacy(
        text: String,
        entries: List<TechnicalVocabularyEntry>,
        contextHints: String = "",
        legacyNormalizer: ((String, String) -> String)? = null,
    ): TechnicalVocabularyCorrectionResult {
        val localResult = TechnicalVocabularyMatcher.suggestCorrection(
            text = text,
            entries = entries,
            contextHints = contextHints,
        )
        if (legacyNormalizer == null) return localResult
        val combined = legacyNormalizer(localResult.suggestedText, contextHints)
        return localResult.copy(suggestedText = combined)
    }
}
