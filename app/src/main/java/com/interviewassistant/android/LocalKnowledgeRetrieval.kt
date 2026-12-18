package com.interviewassistant.android

import kotlin.math.ln

internal object LocalKnowledgeRetriever {
    const val DEFAULT_TOP_K = 8
    const val SEMANTIC_ONLY_THRESHOLD = 0.10

    fun search(
        query: String,
        libraries: List<KnowledgeLibrary>,
        selectedLibraryIds: Set<String>,
        semanticEnabled: Boolean,
        encoder: KnowledgeSemanticEncoder,
        semanticCache: MutableMap<String, FloatArray>? = null,
        topK: Int = DEFAULT_TOP_K,
    ): KnowledgeRetrievalOutcome {
        val trimmedQuery = query.trim()
        val semanticRequested = semanticEnabled
        val activeLibraries = libraries.filter { library ->
            library.enabled && selectedLibraryIds.contains(library.id)
        }
        val searchedLibraryIds = activeLibraries.map { it.id }.toSet()
        if (trimmedQuery.isBlank() || activeLibraries.isEmpty()) {
            return KnowledgeRetrievalOutcome(
                query = trimmedQuery,
                strategy = if (semanticEnabled && encoder.available) KnowledgeRetrievalStrategy.HYBRID
                else KnowledgeRetrievalStrategy.FULL_TEXT,
                semanticRequested = semanticRequested,
                semanticUsed = semanticEnabled && encoder.available && trimmedQuery.isNotBlank(),
                downgradedFromSemantic = semanticEnabled && !encoder.available && trimmedQuery.isNotBlank(),
                downgradeReason = if (semanticEnabled && !encoder.available) {
                    encoder.unavailableReason.ifBlank { "本地语义编码器不可用" }
                } else "",
                searchedLibraryIds = searchedLibraryIds,
                candidateChunkCount = 0,
            )
        }

        data class Candidate(
            val library: KnowledgeLibrary,
            val document: KnowledgeDocument,
            val chunk: KnowledgeChunk,
            val searchText: String,
        )

        val candidates = ArrayList<Candidate>()
        activeLibraries.forEach { library ->
            library.documents.forEach { document ->
                document.chunks.forEach { chunk ->
                    candidates.add(
                        Candidate(
                            library = library,
                            document = document,
                            chunk = chunk,
                            searchText = "${document.title}\n${chunk.heading}\n${chunk.text}",
                        ),
                    )
                }
            }
        }
        if (candidates.isEmpty()) {
            return KnowledgeRetrievalOutcome(
                query = trimmedQuery,
                strategy = if (semanticEnabled && encoder.available) KnowledgeRetrievalStrategy.HYBRID
                else KnowledgeRetrievalStrategy.FULL_TEXT,
                semanticRequested = semanticRequested,
                semanticUsed = semanticEnabled && encoder.available,
                downgradedFromSemantic = false,
                searchedLibraryIds = searchedLibraryIds,
                candidateChunkCount = 0,
            )
        }

        val queryTerms = KnowledgeTokenizer.queryTerms(trimmedQuery)
        val candidateCount = candidates.size.toDouble()
        val termCounts = ArrayList<Map<String, Int>>(candidates.size)
        val documentFrequency = HashMap<String, Int>()
        val queryTermSet = queryTerms.toSet()
        candidates.forEach { candidate ->
            val terms = KnowledgeTokenizer.terms(candidate.searchText)
            val counts = HashMap<String, Int>()
            terms.forEach { term -> counts[term] = (counts[term] ?: 0) + 1 }
            termCounts.add(counts)
            queryTermSet.forEach { term ->
                if (counts.containsKey(term)) documentFrequency[term] = (documentFrequency[term] ?: 0) + 1
            }
        }

        val compactQuery = trimmedQuery.lowercase().replace(Regex("\\s+"), "")
        val ftsRaw = DoubleArray(candidates.size)
        val semanticRaw = DoubleArray(candidates.size)
        val titleTerms = candidates.map { candidate ->
            KnowledgeTokenizer.terms("${candidate.document.title}\n${candidate.chunk.heading}").toSet()
        }
        candidates.forEachIndexed { index, candidate ->
            val counts = termCounts[index]
            var score = 0.0
            queryTerms.forEach { term ->
                val count = counts[term] ?: 0
                if (count > 0) {
                    val df = documentFrequency[term] ?: 0
                    val idf = ln(1.0 + (candidateCount + 1.0) / (df + 1.0))
                    val tfPart = 1.0 + ln(1.0 + count.toDouble())
                    val titleBoost = if (titleTerms[index].contains(term)) 1.3 else 1.0
                    score += idf * tfPart * titleBoost
                }
            }
            if (score > 0.0 && compactQuery.length >= 2 &&
                candidate.searchText.lowercase().replace(Regex("\\s+"), "").contains(compactQuery)
            ) {
                score *= 1.15
            }
            ftsRaw[index] = score
        }

        var semanticActuallyUsed = false
        var effectiveStrategy = KnowledgeRetrievalStrategy.FULL_TEXT
        var downgradeReason = ""
        if (semanticRequested) {
            if (!encoder.available) {
                downgradeReason = encoder.unavailableReason.ifBlank { "本地语义编码器不可用" }
            } else {
                val queryVector = encoder.encode(trimmedQuery)
                if (queryVector == null) {
                    downgradeReason = "本地语义编码器无法编码当前查询"
                } else {
                    semanticActuallyUsed = true
                    effectiveStrategy = KnowledgeRetrievalStrategy.HYBRID
                    candidates.forEachIndexed { index, candidate ->
                        val cacheKey = "${candidate.chunk.id}:${candidate.chunk.text.hashCode()}:${candidate.document.title.hashCode()}"
                        val vector = semanticCache?.get(cacheKey) ?: encoder.encode(candidate.searchText)?.also { encoded ->
                            semanticCache?.put(cacheKey, encoded)
                        }
                        if (vector != null) {
                            semanticRaw[index] = HashedKnowledgeSemanticEncoder.cosine(queryVector, vector)
                        }
                    }
                }
            }
        }

        val ftsOrder = candidates.indices.filter { ftsRaw[it] > 0.0 }
            .sortedWith(compareByDescending<Int> { ftsRaw[it] }.thenBy { it })
        val ftsRankByIndex = HashMap<Int, Int>()
        ftsOrder.forEachIndexed { position, candidateIndex -> ftsRankByIndex[candidateIndex] = position + 1 }
        val semanticOrder = if (semanticActuallyUsed) {
            candidates.indices.filter { semanticRaw[it] > 0.0 }
                .sortedWith(compareByDescending<Int> { semanticRaw[it] }.thenBy { it })
        } else emptyList()
        val semanticRankByIndex = HashMap<Int, Int>()
        semanticOrder.forEachIndexed { position, candidateIndex -> semanticRankByIndex[candidateIndex] = position + 1 }

        val maxFts = ftsRaw.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
        val maxSemantic = semanticRaw.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
        data class Scored(
            val candidate: Candidate,
            val score: Double,
            val ftsScore: Double,
            val semanticScore: Double,
            val ftsRaw: Double,
            val semanticRaw: Double,
            val ftsRank: Int?,
            val semanticRank: Int?,
            val matchMode: KnowledgeMatchMode,
        )

        val scored = ArrayList<Scored>()
        candidates.forEachIndexed { index, candidate ->
            val rawFts = ftsRaw[index]
            val rawSemantic = semanticRaw[index]
            val hasFts = rawFts > 0.0
            val hasSemantic = semanticActuallyUsed && rawSemantic >= SEMANTIC_ONLY_THRESHOLD
            if (!hasFts && !hasSemantic) return@forEachIndexed
            val normalizedFts = if (hasFts) rawFts / maxFts else 0.0
            val normalizedSemantic = if (semanticActuallyUsed && rawSemantic > 0.0) rawSemantic / maxSemantic else 0.0
            val finalScore = if (semanticActuallyUsed) {
                0.65 * normalizedFts + 0.35 * normalizedSemantic
            } else {
                normalizedFts
            }
            val matchMode = when {
                hasFts && semanticActuallyUsed && rawSemantic >= SEMANTIC_ONLY_THRESHOLD -> KnowledgeMatchMode.HYBRID
                semanticActuallyUsed && !hasFts -> KnowledgeMatchMode.SEMANTIC
                else -> KnowledgeMatchMode.FULL_TEXT
            }
            scored.add(
                Scored(
                    candidate = candidate,
                    score = finalScore,
                    ftsScore = normalizedFts,
                    semanticScore = normalizedSemantic,
                    ftsRaw = rawFts,
                    semanticRaw = rawSemantic,
                    ftsRank = ftsRankByIndex[index],
                    semanticRank = semanticRankByIndex[index],
                    matchMode = matchMode,
                ),
            )
        }

        val deduped = ArrayList<Scored>()
        val seenText = HashSet<String>()
        scored.sortedWith(
            compareByDescending<Scored> { it.score }
                .thenByDescending { it.ftsScore }
                .thenByDescending { it.semanticScore }
                .thenBy { it.candidate.library.id }
                .thenBy { it.candidate.document.id }
                .thenBy { it.candidate.chunk.chunkIndex },
        ).forEach { item ->
            val textKey = KnowledgeHashing.normalizeForHash(item.candidate.chunk.text)
            if (textKey.isNotBlank() && !seenText.add(textKey)) return@forEach
            deduped.add(item)
        }

        val hits = deduped.take(topK.coerceIn(1, 50)).map { item ->
            val candidate = item.candidate
            val source = KnowledgeSourceRef(
                libraryId = candidate.library.id,
                libraryName = candidate.library.name,
                documentId = candidate.document.id,
                documentTitle = candidate.document.title,
                sourceType = candidate.document.sourceType,
                sourceUri = candidate.document.sourceUri,
                sourcePath = candidate.document.sourcePath,
                locator = candidate.chunk.locator,
                page = candidate.chunk.page,
                license = candidate.document.license,
                attribution = candidate.chunk.attribution,
                metadata = candidate.document.metadata,
            )
            KnowledgeSearchHit(
                chunk = candidate.chunk,
                source = source,
                score = item.score,
                ftsScore = item.ftsScore,
                semanticScore = item.semanticScore,
                ftsRank = item.ftsRank,
                semanticRank = item.semanticRank,
                matchMode = item.matchMode,
            )
        }
        return KnowledgeRetrievalOutcome(
            query = trimmedQuery,
            hits = hits,
            strategy = effectiveStrategy,
            semanticRequested = semanticRequested,
            semanticUsed = semanticActuallyUsed,
            downgradedFromSemantic = semanticRequested && !semanticActuallyUsed,
            downgradeReason = downgradeReason,
            searchedLibraryIds = searchedLibraryIds,
            candidateChunkCount = candidates.size,
        )
    }
}

internal fun KnowledgeRetrievalOutcome.interviewStatusText(): String {
    if (authorizationRevoked && hits.isEmpty()) {
        return "本地知识库授权、启停或文档已变更，旧命中已废弃"
    }
    if (searchedLibraryIds.isEmpty()) return "本场未选择启用的本地知识库"
    val mode = when (strategy) {
        KnowledgeRetrievalStrategy.HYBRID -> "混合检索"
        KnowledgeRetrievalStrategy.FULL_TEXT -> "全文检索"
    }
    val base = if (hits.isEmpty()) {
        "本地知识库($mode)无匹配，继续使用其他资料"
    } else {
        "本地知识库引用 ${hits.size} 个来源（$mode）"
    }
    return if (downgradedFromSemantic) "$base · 语义检索不可用，已降级为全文检索" else base
}

/**
 * Production bridge used by the live answer pipeline between local retrieval, the remote-question
 * suspension point and the final send boundary. Hits are always revalidated against the controller's
 * current authorization revision, and the rendered prompt context plus exposed sources come from the
 * exact same bounded [KnowledgeRetrievalOutcome.renderedContext] result.
 */
internal data class KnowledgeAnswerInjection(
    val outcome: KnowledgeRetrievalOutcome?,
    val context: String,
    val sources: List<KnowledgeSourceRef>,
    val status: String,
) {
    companion object {
        val EMPTY = KnowledgeAnswerInjection(null, "", emptyList(), "")
    }
}

internal object KnowledgeAnswerInjectionResolver {
    const val PROMPT_MAX_CHARS = 6_000

    fun retrieve(
        controller: LocalKnowledgeController,
        query: String,
        topK: Int = 5,
    ): KnowledgeAnswerInjection {
        val outcome = runCatching { controller.retrieveForInterview(query, topK) }.getOrNull()
        return resolve(controller, outcome)
    }

    /** Re-validates after any suspension (for example the remote question retrieval) before use. */
    fun afterRemoteSuspension(
        controller: LocalKnowledgeController,
        pending: KnowledgeAnswerInjection,
    ): KnowledgeAnswerInjection {
        val outcome = pending.outcome ?: return pending
        return resolve(controller, controller.revalidateForSend(outcome))
    }

    /** Final authorization check immediately before the request payload is handed to the requester. */
    fun beforeSend(
        controller: LocalKnowledgeController,
        pending: KnowledgeAnswerInjection,
    ): KnowledgeAnswerInjection {
        val outcome = pending.outcome ?: return pending
        return resolve(controller, controller.revalidateForSend(outcome))
    }

    private fun resolve(
        controller: LocalKnowledgeController,
        outcome: KnowledgeRetrievalOutcome?,
    ): KnowledgeAnswerInjection {
        if (outcome == null) {
            return KnowledgeAnswerInjection(
                outcome = null,
                context = "",
                sources = emptyList(),
                status = "本地知识库暂不可用，继续使用其他资料",
            )
        }
        val latest = controller.revalidateForSend(outcome)
        val (finalContext, finalHits) = latest.renderedContext(PROMPT_MAX_CHARS)
        return KnowledgeAnswerInjection(
            outcome = latest,
            context = finalContext,
            sources = finalHits.map { it.source },
            status = latest.interviewStatusText(),
        )
    }
}
