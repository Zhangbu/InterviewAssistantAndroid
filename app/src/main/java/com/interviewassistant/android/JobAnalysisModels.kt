package com.interviewassistant.android

internal const val JOB_ANALYSIS_MAX_JOBS = 20
internal const val JOB_ANALYSIS_MAX_JD_CHARS = 20_000
internal const val JOB_ANALYSIS_PROMPT_JD_CHARS = 12_000
internal const val JOB_ANALYSIS_PROMPT_RESUME_CHARS = 20_000
internal const val JOB_ANALYSIS_PROMPT_PROJECT_CHARS = 16_000
internal const val JOB_ANALYSIS_MAX_OUTPUT_CHARS = 12_000
internal const val JOB_ANALYSIS_MAX_COMPANY_CHARS = 1_000
internal const val JOB_ANALYSIS_MAX_NOTES_CHARS = 2_000

internal enum class JobStage(val progressPercent: Int) {
    SAVED(5),
    APPLIED(15),
    SCREENING(30),
    INTERVIEW_1(50),
    INTERVIEW_2(65),
    FINAL(80),
    HR(90),
    OFFER(100),
    CLOSED(100),
}

internal enum class JobAnalysisSection {
    MATCH,
    QUESTIONS,
    INTRO,
    ASK,
    STAR,
}

internal enum class JobAnalysisTab(val section: JobAnalysisSection?) {
    PROFILE(null),
    MATCH(JobAnalysisSection.MATCH),
    QUESTIONS(JobAnalysisSection.QUESTIONS),
    INTRO(JobAnalysisSection.INTRO),
    ASK(JobAnalysisSection.ASK),
    STAR(JobAnalysisSection.STAR),
}

/**
 * Company information is manual, offline reference data. [sourceNote] may contain user-typed
 * source names, links or notes, but the app never fetches or validates those links automatically.
 */
internal data class CompanyProfile(
    val name: String = "",
    val industry: String = "",
    val location: String = "",
    val size: String = "",
    val sourceNote: String = "",
    val notes: String = "",
)

internal data class JobTarget(
    val id: String,
    val title: String = "",
    val company: CompanyProfile = CompanyProfile(),
    val jdText: String = "",
    val stage: JobStage = JobStage.SAVED,
    val notes: String = "",
    val updatedAt: Long = 0L,
    val matchScore: Int = -1,
    val matchSummary: String = "",
    val matchedSkills: List<String> = emptyList(),
    val gapSkills: List<String> = emptyList(),
    val skillGapReport: String = "",
    val predictedQuestions: String = "",
    val introShort: String = "",
    val introMedium: String = "",
    val introLong: String = "",
    val askQuestions: String = "",
    val starStories: String = "",
) {
    val hasAnalysis: Boolean
        get() = matchScore >= 0 || matchSummary.isNotBlank() || predictedQuestions.isNotBlank() ||
            introShort.isNotBlank() || introMedium.isNotBlank() || introLong.isNotBlank() ||
            askQuestions.isNotBlank() || starStories.isNotBlank()
}

internal data class JobAnalysisUiState(
    val jobs: List<JobTarget> = emptyList(),
    val selectedJobId: String? = null,
    val tab: JobAnalysisTab = JobAnalysisTab.PROFILE,
    val resumeName: String = "",
    val projectNames: List<String> = emptyList(),
    val textProviderLabel: String = "",
    val runningSection: JobAnalysisSection? = null,
    val streamingOutput: String = "",
    val storageCorrupted: Boolean = false,
    val error: String = "",
    val notice: String = "",
    val autoFill: JobAutoFillUiState? = null,
    val autoFillApplied: List<JobAutoFillField> = emptyList(),
) {
    val selectedJob: JobTarget? get() = jobs.firstOrNull { it.id == selectedJobId }
    val isBusy: Boolean get() = runningSection != null || autoFill != null
    val isAutoFilling: Boolean get() = autoFill != null
    val canUseAi: Boolean get() = textProviderLabel.isNotBlank()
}

internal fun sanitizeCompanyProfile(profile: CompanyProfile): CompanyProfile = profile.copy(
    name = profile.name.take(200),
    industry = profile.industry.take(200),
    location = profile.location.take(200),
    size = profile.size.take(100),
    sourceNote = profile.sourceNote.take(JOB_ANALYSIS_MAX_COMPANY_CHARS),
    notes = profile.notes.take(JOB_ANALYSIS_MAX_COMPANY_CHARS),
)

internal fun sanitizeJobTarget(job: JobTarget): JobTarget = job.copy(
    title = job.title.take(200),
    company = sanitizeCompanyProfile(job.company),
    jdText = job.jdText.take(JOB_ANALYSIS_MAX_JD_CHARS),
    notes = job.notes.take(JOB_ANALYSIS_MAX_NOTES_CHARS),
    matchScore = job.matchScore.coerceIn(-1, 100),
    matchSummary = job.matchSummary.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    matchedSkills = job.matchedSkills.map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }.take(50),
    gapSkills = job.gapSkills.map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }.take(50),
    skillGapReport = job.skillGapReport.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    predictedQuestions = job.predictedQuestions.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    introShort = job.introShort.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    introMedium = job.introMedium.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    introLong = job.introLong.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    askQuestions = job.askQuestions.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
    starStories = job.starStories.take(JOB_ANALYSIS_MAX_OUTPUT_CHARS),
)

internal fun jobAnalysisUsesChinese(vararg texts: String): Boolean =
    texts.any { text -> text.any { ch -> ch.code in 0x4E00..0x9FFF } }
