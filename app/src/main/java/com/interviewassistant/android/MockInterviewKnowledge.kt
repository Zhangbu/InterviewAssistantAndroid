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
    if (outcome.authorizationRevoked || outcome.hits.isEmpty()) return MockInterviewLocalKnowledge()
    val (context, included) = outcome.renderedContext(maxChars)
    if (context.isBlank() || included.isEmpty()) return MockInterviewLocalKnowledge()
    val sources = included.map { hit ->
        val locator = hit.source.locator.ifBlank {
            hit.source.sourceUri.ifBlank { hit.source.sourcePath }
        }
        MockInterviewSourceReference(
            title = hit.source.documentTitle.trim().take(160).ifBlank { hit.source.libraryName.trim().take(160) },
            origin = hit.source.libraryName.trim().take(80).ifBlank { hit.source.sourceType.wire },
            path = locator.trim().take(240),
        )
    }.filter { it.title.isNotBlank() && it.origin.isNotBlank() }
        .distinctBy { Triple(it.title, it.origin, it.path) }
        .take(5)
    if (sources.isEmpty()) return MockInterviewLocalKnowledge()
    return MockInterviewLocalKnowledge(context, sources)
}

internal fun MockInterviewLocalKnowledge.notice(): String =
    if (hasContent) "已采用本地知识库参考（${sources.size} 条来源）。" else ""

internal fun mockInterviewQuestionSourceLabel(source: String): String = when (source) {
    MOCK_INTERVIEW_SOURCE_RESUME -> "简历深挖"
    MOCK_INTERVIEW_SOURCE_PROJECT -> "项目深挖"
    MOCK_INTERVIEW_SOURCE_JD -> "JD 匹配"
    MOCK_INTERVIEW_SOURCE_KNOWLEDGE -> "本地知识库"
    MOCK_INTERVIEW_SOURCE_QUESTION_BANK -> "题库参考"
    MOCK_INTERVIEW_SOURCE_FOLLOW_UP -> "动态追问"
    else -> "AI 出题"
}
