package com.interviewassistant.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal interface JobAnalysisRepository {
    fun loadJobs(): List<JobTarget>
    fun loadSelectedJobId(): String?
    fun save(jobs: List<JobTarget>, selectedJobId: String?)
}

/** App-private local storage. Company sources, resume text and results never leave the device here. */
internal class JobAnalysisStore(context: Context) : JobAnalysisRepository {
    private val preferences = context.getSharedPreferences("job_analysis", Context.MODE_PRIVATE)

    override fun loadJobs(): List<JobTarget> =
        JobAnalysisCodec.decodeJobs(preferences.getString(KEY_JOBS, "[]") ?: "[]")

    override fun loadSelectedJobId(): String? = preferences.getString(KEY_SELECTED, null)

    override fun save(jobs: List<JobTarget>, selectedJobId: String?) {
        preferences.edit()
            .putString(KEY_JOBS, JobAnalysisCodec.encodeJobs(jobs))
            .putString(KEY_SELECTED, selectedJobId)
            .apply()
    }

    private companion object {
        const val KEY_JOBS = "jobs"
        const val KEY_SELECTED = "selected_job"
    }
}

internal object JobAnalysisCodec {
    fun encodeJobs(jobs: List<JobTarget>): String = JSONArray().apply {
        jobs.take(JOB_ANALYSIS_MAX_JOBS).forEach { job -> put(encodeJob(sanitizeJobTarget(job))) }
    }.toString()

    fun decodeJobs(raw: String): List<JobTarget> {
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val result = mutableListOf<JobTarget>()
        for (index in 0 until minOf(array.length(), JOB_ANALYSIS_MAX_JOBS)) {
            val item = array.optJSONObject(index) ?: continue
            runCatching { decodeJob(item) }.getOrNull()?.let(result::add)
        }
        return result.distinctBy { it.id }
    }

    fun encodeJob(job: JobTarget): JSONObject = JSONObject()
        .put("id", job.id)
        .put("title", job.title)
        .put("company", JSONObject()
            .put("name", job.company.name)
            .put("industry", job.company.industry)
            .put("location", job.company.location)
            .put("size", job.company.size)
            .put("sourceNote", job.company.sourceNote)
            .put("notes", job.company.notes))
        .put("jdText", job.jdText)
        .put("stage", job.stage.name)
        .put("notes", job.notes)
        .put("updatedAt", job.updatedAt)
        .put("matchScore", job.matchScore)
        .put("matchSummary", job.matchSummary)
        .put("matchedSkills", JSONArray(job.matchedSkills))
        .put("gapSkills", JSONArray(job.gapSkills))
        .put("skillGapReport", job.skillGapReport)
        .put("predictedQuestions", job.predictedQuestions)
        .put("introShort", job.introShort)
        .put("introMedium", job.introMedium)
        .put("introLong", job.introLong)
        .put("askQuestions", job.askQuestions)
        .put("starStories", job.starStories)

    fun decodeJob(item: JSONObject): JobTarget {
        val id = item.getString("id").trim()
        require(id.isNotEmpty()) { "Missing job id" }
        val company = item.optJSONObject("company")?.let { data ->
            CompanyProfile(
                name = data.optString("name"),
                industry = data.optString("industry"),
                location = data.optString("location"),
                size = data.optString("size"),
                sourceNote = data.optString("sourceNote"),
                notes = data.optString("notes"),
            )
        } ?: CompanyProfile()
        return sanitizeJobTarget(JobTarget(
            id = id.take(80),
            title = item.optString("title"),
            company = company,
            jdText = item.optString("jdText"),
            stage = runCatching { JobStage.valueOf(item.optString("stage")) }.getOrDefault(JobStage.SAVED),
            notes = item.optString("notes"),
            updatedAt = item.optLong("updatedAt", 0L),
            matchScore = item.optInt("matchScore", -1),
            matchSummary = item.optString("matchSummary"),
            matchedSkills = item.optJSONArray("matchedSkills").stringList(),
            gapSkills = item.optJSONArray("gapSkills").stringList(),
            skillGapReport = item.optString("skillGapReport"),
            predictedQuestions = item.optString("predictedQuestions"),
            introShort = item.optString("introShort"),
            introMedium = item.optString("introMedium"),
            introLong = item.optString("introLong"),
            askQuestions = item.optString("askQuestions"),
            starStories = item.optString("starStories"),
        ))
    }

    private fun JSONArray?.stringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until minOf(length(), 100)).mapNotNull { index ->
            (opt(index) as? String)?.trim()?.takeIf(String::isNotEmpty)
        }
    }
}
