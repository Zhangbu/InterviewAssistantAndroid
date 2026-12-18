package com.interviewassistant.android

/**
 * Single display projection for persisted local-knowledge sources, shared by the live answer screen
 * and the interview-history detail screen so both consume the exact same source records.
 */
internal fun localKnowledgeSourceDisplayEntries(sources: List<KnowledgeSourceRef>): List<String> =
    sources.distinctBy { source ->
        "${source.libraryId}|${source.documentId}|${source.locator}"
    }.map { source ->
        buildString {
            append(source.documentTitle.ifBlank { source.documentId }.take(80))
            append(" · ").append(source.libraryName.take(40))
            if (source.locator.isNotBlank()) append(" · ").append(source.locator.take(80))
        }
    }
