package com.interviewassistant.android

internal data class MockInterviewLocalKnowledge(
    val context: String = "",
    val sources: List<MockInterviewSourceReference> = emptyList(),
) {
    val hasContent: Boolean get() = context.isNotBlank() && sources.isNotEmpty()
}

internal fun retrieveMockInterviewLocalKnowledge(
    controller: LocalKnowledgeController?,
    settings: MockInterviewSettings,
    maxChars: Int = MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS,
): MockInterviewLocalKnowledge {
    if (controller == null) return MockInterviewLocalKnowledge()
    val query = mockInterviewRagQuery(settings)
    if (query.isBlank() || maxChars <= 0) return MockInterviewLocalKnowledge()
    val outcome = runCatching {
        controller.revalidateForSend(controller.retrieveForInterview(query, topK = 5))
    }.getOrNull() ?: return MockInterviewLocalKnowledge()
    return mockInterviewLocalKnowledgeFromOutcome(outcome, maxChars)
}

internal fun mockInterviewLocalKnowledgeFromOutcome(
    outcome: KnowledgeRetrievalOutcome,
    maxChars: Int = MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS,
): MockInterviewLocalKnowledge {
    if (outcome.authorizationRevoked || outcome.hits.isEmpty()) return MockInterviewLocalKnowledge()
    val (renderedContext, included) = outcome.renderedContext(maxChars, includeSourceLocation = false)
    val context = sanitizeMockInterviewLocalContext(renderedContext)
    if (context.isBlank() || included.isEmpty()) return MockInterviewLocalKnowledge()
    val sources = included.mapNotNull { hit ->
        val title = hit.source.documentTitle.trim().take(160)
            .ifBlank { hit.source.libraryName.trim().take(160) }
        val origin = hit.source.libraryName.trim().take(80)
            .ifBlank { hit.source.sourceType.wire }
        if (title.isBlank() || origin.isBlank()) null else MockInterviewSourceReference(
            title = title,
            origin = origin,
        )
    }
        .distinctBy { it.title to it.origin }
        .take(5)
    if (sources.isEmpty()) return MockInterviewLocalKnowledge()
    return MockInterviewLocalKnowledge(context, sources)
}

private val MOCK_INTERVIEW_SAFE_SOURCE_TYPES: Set<String> =
    KnowledgeSourceType.entries.mapTo(mutableSetOf()) { it.wire }

/**
 * Keeps only non-locating labels and chunk text from a rendered local-knowledge context.
 * New prompts are rendered without source locations; this also strips legacy cached headers
 * (`source=type:uri`, `locator=...`, `attribution=...`, `path=...`) so historical sessions can
 * never leak local file paths or URIs to a text provider.
 */
internal fun sanitizeMockInterviewLocalContext(raw: String): String {
    if (raw.isBlank()) return ""
    return raw.lineSequence().joinToString("\n") { line ->
        if (!line.startsWith("[LocalKB ")) return@joinToString line
        val parts = line.split(" | ")
        val rebuilt = ArrayList<String>(parts.size)
        rebuilt += parts.first().take(240)
        parts.drop(1).forEach { segment ->
            when {
                segment.startsWith("library=") -> rebuilt += segment.take(160)
                segment.startsWith("source=") -> {
                    val value = segment.removePrefix("source=").trim()
                    val wire = value.substringBefore(':').trim()
                    if (wire in MOCK_INTERVIEW_SAFE_SOURCE_TYPES) rebuilt += "source=$wire"
                }
                else -> Unit
            }
        }
        rebuilt.joinToString(" | ")
    }.trim().take(MAX_LOCAL_KNOWLEDGE_REFERENCE_CHARS)
}

internal fun sanitizeMockInterviewLocalSources(
    sources: List<MockInterviewSourceReference>,
): List<MockInterviewSourceReference> = sources.mapNotNull { source ->
    val title = source.title.trim().take(160)
    val origin = source.origin.trim().take(80)
    if (title.isBlank() || origin.isBlank()) null else MockInterviewSourceReference(title, origin)
}.distinctBy { it.title to it.origin }.take(5)

internal fun MockInterviewLocalKnowledge.notice(): String =
    if (hasContent) "已采用本地知识库参考（${sources.size} 条来源）。" else ""

internal fun mockInterviewQuestionSourceLabel(source: String): String = when (source) {
    MOCK_INTERVIEW_SOURCE_RESUME -> "简历深挖"
    MOCK_INTERVIEW_SOURCE_PROJECT -> "项目深挖"
    MOCK_INTERVIEW_SOURCE_JD -> "JD 匹配"
    MOCK_INTERVIEW_SOURCE_KNOWLEDGE -> "本地知识库"
    MOCK_INTERVIEW_SOURCE_QUESTION_BANK -> "题库参考"
    MOCK_INTERVIEW_SOURCE_FOLLOW_UP -> "动态追问"
    MOCK_INTERVIEW_SOURCE_STUDY_BOOK -> "错题本"
    else -> "AI 出题"
}
