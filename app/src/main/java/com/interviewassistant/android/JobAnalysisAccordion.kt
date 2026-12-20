package com.interviewassistant.android

/**
 * Pure accordion state helpers for the job list on [JobAnalysisScreen]. Keeping them free of
 * Compose/Android dependencies makes collapse, auto-expand and running-job protection testable.
 */
internal data class JobCardClickOutcome(
    val expandedJobId: String?,
    val selectJobId: String?,
)

internal fun activeRunningJobId(state: JobAnalysisUiState): String? {
    if (!state.isBusy) return null
    val preferred = state.autoFill?.targetJobId ?: state.selectedJobId
    return preferred?.takeIf { id -> state.jobs.any { it.id == id } }
        ?: state.selectedJobId?.takeIf { id -> state.jobs.any { it.id == id } }
}

internal fun resolveExpandedJobId(expandedJobId: String?, state: JobAnalysisUiState): String? {
    activeRunningJobId(state)?.let { return it }
    val candidate = expandedJobId ?: return null
    return candidate.takeIf { id -> state.jobs.any { it.id == id } }
}

internal fun jobCardHeaderClick(
    expandedJobId: String?,
    jobId: String,
    state: JobAnalysisUiState,
): JobCardClickOutcome? {
    if (state.jobs.none { it.id == jobId }) return null
    if (state.isBusy) return null
    val currentlyExpanded = resolveExpandedJobId(expandedJobId, state)
    return if (currentlyExpanded == jobId) {
        JobCardClickOutcome(expandedJobId = null, selectJobId = null)
    } else {
        JobCardClickOutcome(expandedJobId = jobId, selectJobId = jobId)
    }
}

internal fun nextExpandedJobAfterCreate(currentExpandedJobId: String?, createdJobId: String?): String? =
    createdJobId?.takeIf { it.isNotBlank() } ?: currentExpandedJobId

internal fun nextExpandedJobAfterDelete(currentExpandedJobId: String?, deletedJobId: String): String? =
    currentExpandedJobId?.takeIf { it != deletedJobId }
