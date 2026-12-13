package com.interviewassistant.android

import java.util.Locale

internal data class TechnicalVocabularyExtractionReport(
    val candidates: List<TechnicalVocabularyCandidate>,
    val matchedExistingTerms: List<TechnicalVocabularyEntry>,
    val truncatedInput: Boolean,
)

/**
 * Local on-device candidate extractor for session materials (Resume / JD / Project text).
 *
 * Security & privacy boundaries:
 * - Accepts only caller-provided in-memory text; never reads arbitrary files, never calls LLMs/network,
 *   and never writes raw material text to logs or storage.
 * - Redacts URLs, emails, and phone-like sequences before token extraction.
 * - Extracted candidates are ALWAYS marked PENDING_CONFIRMATION and never participate in matching
 *   until explicitly confirmed by the user.
 */
internal object TechnicalVocabularyExtractor {
    private val urlRegex = Regex("(?i)https?://\\S+|www\\.\\S+")
    private val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val longDigitsRegex = Regex("\\b\\d{5,}\\b")

    // Multi-word technical phrases like "Spring AI", "Apache Flink", "React Native", "Jetpack DataStore", "Kotlin Coroutines"
    private val multiWordTechRegex = Regex(
        "(?<![A-Za-z0-9_])(?:Apache|Spring|Jetpack|Android|React|Google|AWS|Azure|Redis|MySQL|Kotlin|TensorRT|OpenTelemetry|Vector|Graph)\\s+[A-Z][A-Za-z0-9+#-]{1,24}(?:\\.[A-Za-z0-9]+)*(?![A-Za-z0-9_])",
    )

    // Mixed Chinese-English / specialized technical identifiers like "B+树", "LSM-Tree", "MVCC", "InnoDB"
    private val mixedCjkTechRegex = Regex(
        "(?<![A-Za-z0-9_])(?:B\\+树|B树|LSM[- ]?Tree|InnoDB|Binlog|Redo\\s*Log|Undo\\s*Log)(?![A-Za-z0-9_])",
        RegexOption.IGNORE_CASE,
    )

    // Dotted / hyphenated / slashed / symbol tech identifiers like "Vue.js", "C++", "C#", "ASP.NET", "HTTP/3", "gRPC-Web", "llama.cpp"
    private val structuredTechRegex = Regex(
        "(?<![A-Za-z0-9_])(?:[A-Za-z][A-Za-z0-9]{0,18}(?:\\.js|\\.ts|\\.cpp|\\.net|\\.io)|[A-Za-z]{1,4}[+#]{1,2}|HTTP/[23]|gRPC-[A-Za-z]+|k[38]s|[A-Za-z][A-Za-z0-9]{1,16}-[A-Z][A-Za-z0-9]{1,16})(?![A-Za-z0-9_])",
        RegexOption.IGNORE_CASE,
    )

    // CamelCase / mixed-case technical identifiers like "ClickHouse", "GraphRAG", "MyBatisPlus", "DataStore", "vLLM", "DuckDB"
    private val camelOrMixedCaseRegex = Regex(
        "(?<![A-Za-z0-9_])(?:[a-z]{1,4}[A-Z][A-Za-z0-9]{1,24}|[A-Z][a-z]+[A-Z][A-Za-z0-9]{1,24}|[A-Z]{2,}[a-z]+[A-Za-z0-9]*)(?![A-Za-z0-9_])",
    )

    // Uppercase acronyms 2-6 chars like "HNSW", "BM25", "CQRS", "OIDC", "RBAC", "CUDA", "WASM", "QUIC", "ANR", "OOM"
    private val acronymRegex = Regex(
        "(?<![A-Za-z0-9_])[A-Z][A-Z0-9]{1,5}(?![A-Za-z0-9_])",
    )

    private val nonTechnicalAcronyms = setOf(
        "AM", "PM", "ID", "OK", "HR", "JD", "CV", "PR", "QA", "RD", "FE", "BE", "OP", "UI", "UX",
        "CEO", "CTO", "CFO", "COO", "VP", "GM", "BD", "KPI", "OKR", "ROI", "B2B", "B2C", "O2O",
        "PDF", "DOC", "PPT", "XLS", "TXT", "CSV", "ZIP", "PNG", "JPG", "MP4", "APP", "URL", "URI",
        "FAQ", "TBD", "ETA", "VIP", "BTW", "FYI", "ASAP", "TODO", "NOTE", "INFO", "WARN", "ERR",
        "USA", "PRC", "RMB", "USD", "CNY", "EUR", "GBP", "HKD", "UTC", "GMT", "CST", "PST", "EST",
        "MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN",
        "JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC",
        "II", "III", "IV", "VI", "VII", "VIII", "IX", "XI", "XII",
        "NO", "YES", "ALL", "ANY", "NEW", "OLD", "TOP", "END", "MAX", "MIN", "AVG", "SUM",
    )

    private val ignoredLowercaseTokens = setOf(
        "http", "https", "www", "com", "org", "net", "edu", "gov", "html", "mailto",
        "resume", "project", "experience", "education", "skills", "summary", "company", "university",
        "engineer", "developer", "architect", "manager", "senior", "junior", "intern", "lead",
        "january", "february", "march", "april", "june", "july", "august", "september", "october", "november", "december",
    )

    fun extractCandidates(
        materialText: String,
        existingEntries: List<TechnicalVocabularyEntry>,
        maxCandidates: Int = TechnicalVocabularyLimits.MAX_EXTRACTION_CANDIDATES,
    ): TechnicalVocabularyExtractionReport {
        if (materialText.isBlank() || maxCandidates <= 0) {
            return TechnicalVocabularyExtractionReport(
                candidates = emptyList(),
                matchedExistingTerms = emptyList(),
                truncatedInput = false,
            )
        }

        val truncated = materialText.length > TechnicalVocabularyLimits.MAX_EXTRACTION_INPUT_CHARS
        val boundedText = if (truncated) {
            materialText.substring(0, TechnicalVocabularyLimits.MAX_EXTRACTION_INPUT_CHARS)
        } else {
            materialText
        }

        // Redact PII-like patterns before scanning so emails/URLs/phones never leak into candidates.
        val scrubbed = longDigitsRegex.replace(
            emailRegex.replace(urlRegex.replace(boundedText, " "), " "),
            " ",
        )

        val existingByKey = existingEntries.associateBy { TechnicalVocabularyValidator.canonicalKey(it.term) }
        val existingAliasKeys = existingEntries
            .flatMap { it.aliases }
            .map { TechnicalVocabularyValidator.canonicalKey(it.text) }
            .toHashSet()

        // Find existing built-in/user entries referenced in the material (non-ambiguous or explicit case match).
        val matchedExisting = ArrayList<TechnicalVocabularyEntry>()
        for (entry in existingEntries) {
            val regex = TechnicalVocabularyMatcher.compileBoundaryRegex(entry.term)
            val match = regex.find(scrubbed) ?: continue
            if (!entry.ambiguous || match.value == entry.term) {
                matchedExisting.add(entry)
            }
        }

        val effectiveMax = maxCandidates.coerceAtMost(TechnicalVocabularyLimits.MAX_EXTRACTION_CANDIDATES)
        val seenCandidateKeys = HashSet<String>()
        val candidates = ArrayList<TechnicalVocabularyCandidate>()

        fun consider(rawToken: String, sourceTag: String) {
            if (candidates.size >= effectiveMax) return
            val validated = TechnicalVocabularyValidator.validateTerm(rawToken).getOrNull() ?: return
            val key = TechnicalVocabularyValidator.canonicalKey(validated)
            if (key in existingByKey || key in existingAliasKeys || key in ignoredLowercaseTokens) return
            if (validated.all { it.isDigit() }) return
            if (validated.uppercase(Locale.ROOT) in nonTechnicalAcronyms) return
            if (!seenCandidateKeys.add(key)) return

            val category = inferCategory(validated)
            candidates.add(
                TechnicalVocabularyCandidate(
                    id = "candidate:${TechnicalVocabularyValidator.slugify(validated)}",
                    term = validated,
                    suggestedCategory = category,
                    evidenceSnippet = sourceTag,
                    ambiguous = TechnicalVocabularyValidator.isLikelyAmbiguousTerm(validated),
                    status = TechnicalVocabularyStatus.PENDING_CONFIRMATION,
                ),
            )
        }

        multiWordTechRegex.findAll(scrubbed).forEach { match ->
            consider(match.value, "compound_phrase")
        }
        mixedCjkTechRegex.findAll(scrubbed).forEach { match ->
            consider(match.value, "mixed_technical_term")
        }
        structuredTechRegex.findAll(scrubbed).forEach { match ->
            consider(match.value, "structured_identifier")
        }
        camelOrMixedCaseRegex.findAll(scrubbed).forEach { match ->
            consider(match.value, "camel_case_identifier")
        }
        acronymRegex.findAll(scrubbed).forEach { match ->
            val token = match.value
            // Require at least one letter (avoid pure numbers) and exclude single-letter tokens
            if (token.any { it in 'A'..'Z' } && token.length >= 2) {
                consider(token, "technical_acronym")
            }
        }

        return TechnicalVocabularyExtractionReport(
            candidates = candidates,
            matchedExistingTerms = matchedExisting.distinctBy { it.id },
            truncatedInput = truncated,
        )
    }

    private fun inferCategory(term: String): TechnicalVocabularyCategory {
        val lower = term.lowercase(Locale.ROOT)
        return when {
            lower.contains("rag") || lower.contains("llm") || lower.contains("cuda") ||
                lower.contains("tensor") || lower.contains("llama") || lower.contains("hnsw") ||
                lower.contains("bm25") || lower.contains("agent") || lower.contains("onnx") ->
                TechnicalVocabularyCategory.AI

            lower.contains("db") || lower.contains("sql") || lower.contains("clickhouse") ||
                lower.contains("redis") || lower.contains("tidb") || lower.contains("duck") ||
                lower.contains("lsm") || lower.contains("b+树") || lower.contains("binlog") ||
                lower.contains("innodb") || lower.contains("redo") || lower.contains("undo") ->
                TechnicalVocabularyCategory.DATABASE

            lower.contains("k8s") || lower.contains("k3s") || lower.contains("aws") ||
                lower.contains("azure") || lower.contains("flink") || lower.contains("istio") ||
                lower.contains("envoy") || lower.contains("raft") || lower.contains("quic") ->
                TechnicalVocabularyCategory.CLOUD

            lower.contains("android") || lower.contains("jetpack") || lower.contains("compose") ||
                lower.contains("datastore") || lower.contains("livedata") || lower.contains("jni") ||
                lower.contains("ndk") || lower.contains("anr") ->
                TechnicalVocabularyCategory.MOBILE

            lower.endsWith(".js") || lower.endsWith(".ts") || lower.contains("react") ||
                lower.contains("vue") || lower.contains("wasm") || lower.contains("css") ->
                TechnicalVocabularyCategory.FRONTEND

            lower.contains("spring") || lower.contains("grpc") || lower.contains("http/") ||
                lower.contains("cqrs") || lower.contains("oidc") || lower.contains("rbac") ||
                lower.contains("netty") || lower.contains("mybatis") || lower.contains("c++") ||
                lower.contains("c#") || lower.contains(".net") ->
                TechnicalVocabularyCategory.BACKEND

            else -> TechnicalVocabularyCategory.CUSTOM
        }
    }
}
