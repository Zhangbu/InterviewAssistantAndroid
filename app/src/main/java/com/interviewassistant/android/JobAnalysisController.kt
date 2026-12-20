package com.interviewassistant.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

internal fun interface JobAnalysisCall {
    fun cancel()
}

/**
 * State machine for 岗位分析 (JOB-01..08). It has no Android UI dependencies so persistence,
 * local analysis, AI request ordering, cancellation and late callbacks can be unit tested.
 *
 * Local analysis never touches the network. AI analysis is only started by an explicit user action
 * and sends the selected job's JD, company notes, the selected resume and project materials to the
 * configured text model.
 */
internal class JobAnalysisController(
    private val postMain: (() -> Unit) -> Unit,
    private val repository: JobAnalysisRepository,
    private val credentials: () -> Credentials,
    private val textProviderLabel: (Credentials) -> String,
    private val textCall: (
        credentials: Credentials,
        system: String,
        prompt: String,
        onToken: (String) -> Unit,
        onDone: (String?) -> Unit,
    ) -> JobAnalysisCall,
    private val preferredChinese: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val sourceFetch: (
        url: String,
        onResult: (JobSourceFetchResult) -> Unit,
    ) -> JobAnalysisCall = { _, onResult ->
        onResult(JobSourceFetchResult.Failure(JobSourceFetchFailure.NETWORK))
        JobAnalysisCall {}
    },
    private val screenshotCall: (
        credentials: Credentials,
        images: List<JobAutoFillImage>,
        zh: Boolean,
        onToken: (String) -> Unit,
        onDone: (String?) -> Unit,
    ) -> JobAnalysisCall = { _, _, _, _, onDone ->
        onDone("Screenshot recognition is not available.")
        JobAnalysisCall {}
    },
    private val screenshotRoute: (Credentials) -> JobAutoFillScreenshotRoute = { JobAutoFillScreenshotRoute.NONE },
    private val screenshotProviderLabel: (Credentials, JobAutoFillScreenshotRoute) -> String = { _, _ -> "" },
) {
    private val mutable = MutableStateFlow(JobAnalysisUiState())
    val state: StateFlow<JobAnalysisUiState> = mutable.asStateFlow()

    private var resumeName: String = ""
    private var resumeText: String = ""
    private var projects: List<ProjectDocument> = emptyList()
    private var activeCall: JobAnalysisCall? = null
    private var requestId = 0L
    private var autoFillRequestId = 0L
    private var autoFillCall: JobAnalysisCall? = null

    init {
        val loaded = runCatching { repository.loadJobs() }
        val zh = runCatching { preferredChinese() }.getOrDefault(false)
        val result = loaded.getOrNull()
        when {
            loaded.isFailure || result is JobLoadResult.Corrupted -> {
                mutable.value = mutable.value.copy(
                    storageCorrupted = true,
                    error = corruptedStorageMessage(zh),
                )
            }
            result is JobLoadResult.Loaded -> {
                val jobs = result.jobs.map(::sanitizeJobTarget).take(JOB_ANALYSIS_MAX_JOBS)
                val selected = runCatching { repository.loadSelectedJobId() }.getOrNull()
                    ?.takeIf { id -> jobs.any { it.id == id } }
                    ?: jobs.firstOrNull()?.id
                mutable.value = mutable.value.copy(jobs = jobs, selectedJobId = selected)
            }
        }
        refreshProviders()
    }

    private fun corruptedStorageMessage(zh: Boolean): String = if (zh) {
        "岗位数据读取失败：本机保存的岗位数据已损坏或无法读取。为避免覆盖原有数据，已暂停保存；请点击「重置本机岗位数据」明确清除损坏数据后重新开始。"
    } else {
        "Could not load saved jobs: the locally stored job data is corrupted or unreadable. Saving is paused to avoid overwriting existing data; tap Reset local job data to explicitly clear the corrupted data and start fresh."
    }

    fun refreshProviders() {
        val label = runCatching { textProviderLabel(credentials()) }.getOrDefault("")
        mutable.value = mutable.value.copy(textProviderLabel = label)
    }

    fun syncSources(resumeName: String, resumeText: String, projects: List<ProjectDocument>) {
        this.resumeName = resumeName.take(120)
        this.resumeText = resumeText.take(JOB_ANALYSIS_PROMPT_RESUME_CHARS)
        this.projects = projects.filter { it.text.isNotBlank() }.take(30)
        mutable.value = mutable.value.copy(
            resumeName = this.resumeName,
            projectNames = this.projects.map { it.name.ifBlank { "Project" } },
        )
    }

    fun selectJob(id: String) {
        val current = mutable.value
        if (current.runningSection != null) return
        if (current.jobs.none { it.id == id }) return
        if (current.selectedJobId == id) return
        if (current.autoFill != null) {
            invalidateAutoFill()
            mutable.value = current.copy(autoFill = null, autoFillApplied = emptyList())
        }
        val latest = mutable.value
        if (!persist(latest.jobs, id)) return
        mutable.value = latest.copy(selectedJobId = id, tab = JobAnalysisTab.PROFILE, error = "", notice = "", streamingOutput = "")
    }

    fun setTab(tab: JobAnalysisTab) {
        mutable.value = mutable.value.copy(tab = tab, error = "", notice = "")
    }

    fun createJob(): String? {
        val current = mutable.value
        val zh = preferredChinese()
        if (current.isBusy) return null
        if (current.storageCorrupted) {
            mutable.value = current.copy(error = corruptedStorageMessage(zh), notice = "")
            return null
        }
        if (current.jobs.size >= JOB_ANALYSIS_MAX_JOBS) {
            mutable.value = current.copy(
                error = if (zh) "最多保存 $JOB_ANALYSIS_MAX_JOBS 个岗位，请先删除不再需要的岗位。"
                else "You can save up to $JOB_ANALYSIS_MAX_JOBS jobs. Remove an old one first.",
                notice = "",
            )
            return null
        }
        var id = idGenerator().ifBlank { "job-${clock()}" }.take(80)
        if (current.jobs.any { it.id == id }) id = "$id-${clock()}".take(80)
        if (current.jobs.any { it.id == id }) id = "job-${UUID.randomUUID()}".take(80)
        val created = JobTarget(id = id, updatedAt = clock())
        val next = current.jobs + created
        if (!persist(next, id)) return null
        mutable.value = current.copy(
            jobs = next,
            selectedJobId = id,
            tab = JobAnalysisTab.PROFILE,
            error = "",
            notice = if (zh) "已新建岗位，请填写岗位名称、公司资料与 JD。" else "New job created. Fill in the title, company details and job description.",
            streamingOutput = "",
        )
        return id
    }

    fun deleteJob(id: String) {
        val current = mutable.value
        if (current.runningSection != null) return
        if (current.jobs.none { it.id == id }) return
        if (current.autoFill != null) {
            invalidateAutoFill()
            mutable.value = current.copy(autoFill = null, autoFillApplied = emptyList())
        }
        val latest = mutable.value
        val zh = preferredChinese()
        val next = latest.jobs.filterNot { it.id == id }
        val nextSelected = latest.selectedJobId.takeIf { selected -> next.any { it.id == selected } }
            ?: next.firstOrNull()?.id
        if (!persist(next, nextSelected)) return
        mutable.value = latest.copy(
            jobs = next,
            selectedJobId = nextSelected,
            tab = if (nextSelected == null) JobAnalysisTab.PROFILE else latest.tab,
            error = "",
            notice = if (zh) "岗位已删除。" else "Job deleted.",
            streamingOutput = "",
        )
    }

    fun updateTitle(title: String) = updateSelected { it.copy(title = title) }

    fun updateCompany(profile: CompanyProfile) = updateSelected { it.copy(company = sanitizeCompanyProfile(profile)) }

    fun updateJd(text: String) = updateSelected { it.copy(jdText = text.take(JOB_ANALYSIS_MAX_JD_CHARS)) }

    fun updateStage(stage: JobStage) = updateSelected { it.copy(stage = stage) }

    fun updateNotes(text: String) = updateSelected { it.copy(notes = text.take(JOB_ANALYSIS_MAX_NOTES_CHARS)) }

    private fun updateSelected(transform: (JobTarget) -> JobTarget) {
        val current = mutable.value
        if (current.isBusy) return
        val selectedId = current.selectedJobId ?: return
        val index = current.jobs.indexOfFirst { it.id == selectedId }
        if (index < 0) return
        val updated = sanitizeJobTarget(transform(current.jobs[index]).copy(updatedAt = clock()))
        val next = current.jobs.toMutableList().apply { set(index, updated) }
        if (!persist(next, selectedId)) return
        mutable.value = current.copy(jobs = next, error = "", notice = "")
    }

    fun clearSection(section: JobAnalysisSection) {
        val current = mutable.value
        if (current.isBusy) return
        val zh = preferredChinese()
        updateSelected { job ->
            when (section) {
                JobAnalysisSection.MATCH -> job.copy(matchScore = -1, matchSummary = "", matchedSkills = emptyList(), gapSkills = emptyList(), skillGapReport = "")
                JobAnalysisSection.QUESTIONS -> job.copy(predictedQuestions = "")
                JobAnalysisSection.INTRO -> job.copy(introShort = "", introMedium = "", introLong = "")
                JobAnalysisSection.ASK -> job.copy(askQuestions = "")
                JobAnalysisSection.STAR -> job.copy(starStories = "")
            }
        }
        if (mutable.value.error.isBlank()) {
            mutable.value = mutable.value.copy(
                notice = if (zh) "已清除本节结果。" else "This section's result was cleared.",
            )
        }
    }

    fun analyzeLocal(section: JobAnalysisSection) {
        val current = mutable.value
        if (current.isBusy) return
        val zh = resolveChinese(current.selectedJob)
        if (current.storageCorrupted) {
            mutable.value = current.copy(error = corruptedStorageMessage(zh), notice = "", streamingOutput = "")
            return
        }
        val job = current.selectedJob
        if (job == null) {
            mutable.value = current.copy(
                error = if (zh) "请先新建岗位。" else "Create a job first.",
                notice = "",
            )
            return
        }
        val inputError = jobAnalysisInputError(section, job, resumeText, projects, zh)
        if (inputError != null) {
            mutable.value = current.copy(error = inputError, notice = "", streamingOutput = "")
            return
        }
        val updated = sanitizeJobTarget(applyLocalResult(section, job).copy(updatedAt = clock()))
        val next = current.jobs.map { if (it.id == job.id) updated else it }
        if (!persist(next, current.selectedJobId)) return
        mutable.value = current.copy(
            jobs = next,
            error = "",
            notice = if (zh) "本地分析完成并已保存（未发送任何数据）。" else "Local analysis saved (nothing was sent).",
            streamingOutput = "",
        )
    }

    fun analyzeWithAi(section: JobAnalysisSection) {
        val current = mutable.value
        if (current.isBusy) return
        val zh = resolveChinese(current.selectedJob)
        if (current.storageCorrupted) {
            mutable.value = current.copy(error = corruptedStorageMessage(zh), notice = "", streamingOutput = "")
            return
        }
        val job = current.selectedJob
        if (job == null) {
            mutable.value = current.copy(
                error = if (zh) "请先新建岗位。" else "Create a job first.",
                notice = "",
            )
            return
        }
        val inputError = jobAnalysisInputError(section, job, resumeText, projects, zh)
        if (inputError != null) {
            mutable.value = current.copy(error = inputError, notice = "", streamingOutput = "")
            return
        }
        val secrets = credentials()
        val label = runCatching { textProviderLabel(secrets) }.getOrDefault("")
        if (label.isBlank()) {
            mutable.value = current.copy(
                textProviderLabel = "",
                error = if (zh) "请先配置并选择文本 AI 服务商和模型，或使用本地离线分析。"
                else "Configure and select a text AI provider/model first, or use local analysis.",
                notice = "",
            )
            return
        }
        val token = ++requestId
        val jobId = job.id
        val system = jobAnalysisSystemPrompt(section, zh)
        val prompt = jobAnalysisUserPrompt(section, job, resumeName, resumeText, projects, zh)
        mutable.value = current.copy(
            textProviderLabel = label,
            runningSection = section,
            streamingOutput = "",
            error = "",
            notice = "",
        )
        val call = try {
            textCall(
                secrets,
                system,
                prompt,
                { chunk ->
                    postMain {
                        val latest = mutable.value
                        if (token == requestId && latest.runningSection == section) {
                            val remaining = JOB_ANALYSIS_MAX_OUTPUT_CHARS - latest.streamingOutput.length
                            if (remaining > 0) {
                                mutable.value = latest.copy(streamingOutput = latest.streamingOutput + chunk.take(remaining))
                            }
                        }
                    }
                },
                { error ->
                    postMain {
                        if (token != requestId) return@postMain
                        activeCall = null
                        if (error != null) {
                            mutable.value = mutable.value.copy(
                                runningSection = null,
                                error = if (error.isBlank()) {
                                    if (zh) "AI 请求失败，请检查网络与服务配置后重试。" else "AI request failed. Check the network and provider settings and try again."
                                } else error,
                            )
                            return@postMain
                        }
                        finishAiSuccess(section, jobId, zh)
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (token == requestId) {
                mutable.value = mutable.value.copy(
                    runningSection = null,
                    streamingOutput = "",
                    error = if (zh) "AI 请求无法启动：${e.message ?: "请检查服务配置"}" else "Could not start the AI request: ${e.message ?: "check provider settings"}",
                )
            }
            return
        }
        if (token == requestId && mutable.value.runningSection == section) {
            activeCall = call
        }
    }

    private fun finishAiSuccess(section: JobAnalysisSection, jobId: String, zh: Boolean) {
        val current = mutable.value
        val raw = current.streamingOutput
        val job = current.jobs.firstOrNull { it.id == jobId }
        if (job == null) {
            mutable.value = current.copy(
                runningSection = null,
                streamingOutput = "",
                error = if (zh) "岗位已不存在，AI 结果未保存。" else "The job no longer exists; the AI result was not saved.",
            )
            return
        }
        val parsed = runCatching {
            applyAiRaw(section, job, raw, zh)
        }
        if (parsed.isFailure) {
            val detail = parsed.exceptionOrNull()?.message?.take(120).orEmpty()
            mutable.value = current.copy(
                runningSection = null,
                error = if (zh) {
                    "AI 返回内容未通过校验${if (detail.isBlank()) "" else "：$detail"}。原始输出已保留供查看，可重试或改用本地分析。"
                } else {
                    "The AI response failed validation${if (detail.isBlank()) "" else ": $detail"}. The raw output is kept for review; retry or use local analysis."
                },
            )
            return
        }
        val updated = sanitizeJobTarget(parsed.getOrThrow().copy(updatedAt = clock()))
        val next = current.jobs.map { if (it.id == jobId) updated else it }
        if (!persist(next, current.selectedJobId)) {
            mutable.value = mutable.value.copy(runningSection = null)
            return
        }
        mutable.value = current.copy(
            jobs = next,
            runningSection = null,
            streamingOutput = "",
            error = "",
            notice = if (zh) "AI 分析完成并已保存。" else "AI analysis completed and saved.",
        )
    }

    /**
     * URL auto-fill: explicit user action only. The URL is validated as a public http/https target
     * before any request is sent, fetched through the public-only client, and the extracted page
     * text is sent to the configured text model. Existing fields are never cleared on failure,
     * cancellation or a late callback, and the completed field list is reported in the notice.
     */
    fun startUrlAutoFill(rawUrl: String) {
        val current = mutable.value
        if (current.isBusy) return
        val zh = preferredChinese()
        if (current.storageCorrupted) {
            mutable.value = current.copy(error = corruptedStorageMessage(zh), notice = "")
            return
        }
        val job = current.selectedJob
        if (job == null) {
            mutable.value = current.copy(
                error = if (zh) "请先新建岗位。" else "Create a job first.",
                notice = "",
            )
            return
        }
        val validation = validateJobSourceUrl(rawUrl)
        if (validation is JobSourceUrlValidation.Invalid) {
            mutable.value = current.copy(
                error = jobSourceFetchErrorMessage(
                    JobSourceFetchResult.Failure(validation.reason, detail = validation.detail),
                    zh,
                ),
                notice = "",
                autoFillApplied = emptyList(),
            )
            return
        }
        val normalizedUrl = (validation as JobSourceUrlValidation.Valid).url.toString()
        val secrets = credentials()
        val label = runCatching { textProviderLabel(secrets) }.getOrDefault("")
        if (label.isBlank()) {
            mutable.value = current.copy(
                textProviderLabel = "",
                error = if (zh) "请先配置并选择文本 AI 服务商和模型后再使用 URL 自动填写。"
                else "Configure and select a text AI provider/model before using URL auto-fill.",
                notice = "",
            )
            return
        }
        val token = ++autoFillRequestId
        val jobId = job.id
        mutable.value = current.copy(
            textProviderLabel = label,
            autoFill = JobAutoFillUiState(
                source = JobAutoFillSource.URL,
                targetJobId = jobId,
                stage = JobAutoFillStage.FETCHING_URL,
                providerLabel = label,
                sourceUrl = normalizedUrl,
            ),
            autoFillApplied = emptyList(),
            streamingOutput = "",
            error = "",
            notice = "",
        )
        val call = try {
            sourceFetch(normalizedUrl) { result ->
                postMain {
                    if (token == autoFillRequestId) {
                        handleUrlFetchResult(token, jobId, normalizedUrl, secrets, zh, result)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (token == autoFillRequestId) {
                mutable.value = mutable.value.copy(
                    autoFill = null,
                    error = if (zh) "URL 自动填写无法启动：${e.message ?: "请检查网络后重试"}"
                    else "Could not start URL auto-fill: ${e.message ?: "check the network and try again"}",
                )
            }
            return
        }
        if (token == autoFillRequestId && mutable.value.autoFill?.stage == JobAutoFillStage.FETCHING_URL) {
            autoFillCall = call
        }
    }

    private fun handleUrlFetchResult(
        token: Long,
        jobId: String,
        requestedUrl: String,
        secrets: Credentials,
        zh: Boolean,
        result: JobSourceFetchResult,
    ) {
        if (token != autoFillRequestId) return
        val current = mutable.value
        val active = current.autoFill
        if (active == null || active.targetJobId != jobId) return
        when (result) {
            is JobSourceFetchResult.Failure -> {
                autoFillCall = null
                mutable.value = current.copy(
                    autoFill = null,
                    autoFillApplied = emptyList(),
                    error = jobSourceFetchErrorMessage(result, zh),
                    notice = "",
                )
            }
            is JobSourceFetchResult.Success -> {
                mutable.value = current.copy(
                    autoFill = active.copy(
                        stage = JobAutoFillStage.EXTRACTING,
                        sourceUrl = requestedUrl,
                    ),
                )
                val output = StringBuilder()
                val system = jobAutoFillSystemPrompt(zh, JobAutoFillSource.URL)
                val prompt = jobAutoFillTextUserPrompt(result.text, result.finalUrl, zh)
                val call = try {
                    textCall(
                        secrets,
                        system,
                        prompt,
                        { chunk -> synchronized(output) { output.append(chunk) } },
                        { error ->
                            val raw = synchronized(output) { output.toString() }
                            postMain {
                                if (token == autoFillRequestId) {
                                    finishAutoFillSuccess(
                                        token = token,
                                        jobId = jobId,
                                        sourceUrl = requestedUrl,
                                        raw = raw,
                                        error = error,
                                        zh = zh,
                                        structuredFallback = result.structuredFallback,
                                    )
                                }
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (token == autoFillRequestId) {
                        autoFillCall = null
                        mutable.value = mutable.value.copy(
                            autoFill = null,
                            autoFillApplied = emptyList(),
                            error = if (zh) "自动填写请求无法启动：${e.message ?: "请检查服务配置"}"
                            else "Could not start auto-fill: ${e.message ?: "check provider settings"}",
                            notice = "",
                        )
                    }
                    return
                }
                if (token == autoFillRequestId && mutable.value.autoFill?.stage == JobAutoFillStage.EXTRACTING) {
                    autoFillCall = call
                }
            }
        }
    }

    /**
     * Screenshot auto-fill: uses the configured vision model when available, otherwise local
     * offline OCR followed by the configured text model (route decided by the host gateway).
     * Only 1..3 images are accepted and late callbacks are ignored once cancelled, switched or
     * deleted.
     */
    fun startScreenshotAutoFill(images: List<JobAutoFillImage>) {
        val current = mutable.value
        if (current.isBusy) return
        val zh = preferredChinese()
        if (current.storageCorrupted) {
            mutable.value = current.copy(error = corruptedStorageMessage(zh), notice = "")
            return
        }
        val job = current.selectedJob
        if (job == null) {
            mutable.value = current.copy(
                error = if (zh) "请先新建岗位。" else "Create a job first.",
                notice = "",
            )
            return
        }
        if (images.isEmpty() || images.size > JOB_AUTOFILL_MAX_IMAGES || images.any { it.ref.isBlank() }) {
            mutable.value = current.copy(
                error = if (zh) "请选择 1～3 张清晰的岗位截图后再自动填写。"
                else "Choose 1–3 clear job screenshots before using auto-fill.",
                notice = "",
            )
            return
        }
        val secrets = credentials()
        val route = runCatching { screenshotRoute(secrets) }.getOrDefault(JobAutoFillScreenshotRoute.NONE)
        if (route == JobAutoFillScreenshotRoute.NONE) {
            mutable.value = current.copy(
                error = if (zh) "请先配置视觉模型，或配置文本模型以便在本机离线 OCR 后提取岗位信息。"
                else "Configure a vision model, or configure a text model so local offline OCR can extract the job details.",
                notice = "",
            )
            return
        }
        val label = runCatching { screenshotProviderLabel(secrets, route) }.getOrDefault("")
        val token = ++autoFillRequestId
        val jobId = job.id
        mutable.value = current.copy(
            autoFill = JobAutoFillUiState(
                source = JobAutoFillSource.SCREENSHOT,
                targetJobId = jobId,
                stage = JobAutoFillStage.RECOGNIZING_SCREENSHOT,
                providerLabel = label,
                imageCount = images.size,
                screenshotRoute = route,
            ),
            autoFillApplied = emptyList(),
            streamingOutput = "",
            error = "",
            notice = "",
        )
        val output = StringBuilder()
        val call = try {
            screenshotCall(
                secrets,
                images,
                zh,
                { chunk -> synchronized(output) { output.append(chunk) } },
                { error ->
                    val raw = synchronized(output) { output.toString() }
                    postMain {
                        if (token == autoFillRequestId) {
                            finishAutoFillSuccess(
                                token = token,
                                jobId = jobId,
                                sourceUrl = "",
                                raw = raw,
                                error = error,
                                zh = zh,
                            )
                        }
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (token == autoFillRequestId) {
                autoFillCall = null
                mutable.value = mutable.value.copy(
                    autoFill = null,
                    autoFillApplied = emptyList(),
                    error = if (zh) "截图识别无法启动：${e.message ?: "请检查图片或服务配置"}"
                    else "Could not start screenshot recognition: ${e.message ?: "check the images or provider settings"}",
                    notice = "",
                )
            }
            return
        }
        if (token == autoFillRequestId && mutable.value.autoFill?.stage == JobAutoFillStage.RECOGNIZING_SCREENSHOT) {
            autoFillCall = call
        }
    }

    private fun finishAutoFillSuccess(
        token: Long,
        jobId: String,
        sourceUrl: String,
        raw: String,
        error: String?,
        zh: Boolean,
        structuredFallback: JobAutoFillExtraction? = null,
    ) {
        if (token != autoFillRequestId) return
        val current = mutable.value
        val active = current.autoFill
        if (active == null || active.targetJobId != jobId) return
        autoFillCall = null
        if (current.storageCorrupted) {
            mutable.value = current.copy(
                autoFill = null,
                autoFillApplied = emptyList(),
                error = corruptedStorageMessage(zh),
                notice = "",
            )
            return
        }
        val job = current.jobs.firstOrNull { it.id == jobId }
        if (job == null) {
            mutable.value = current.copy(
                autoFill = null,
                autoFillApplied = emptyList(),
                error = if (zh) "岗位已不存在，自动填写结果未保存。" else "The job no longer exists; auto-fill results were not saved.",
                notice = "",
            )
            return
        }
        if (current.selectedJobId != jobId) {
            mutable.value = current.copy(autoFill = null, autoFillApplied = emptyList())
            return
        }
        val fallback = structuredFallback?.takeIf { !it.isEmpty }
        val extraction: JobAutoFillExtraction
        var fallbackNotice = ""
        if (error != null) {
            if (fallback != null) {
                extraction = fallback
                fallbackNotice = if (zh) {
                    "模型请求异常，已直接填入网页结构化岗位与 JD 信息。"
                } else {
                    "The model request failed, so the page's structured job and JD details were filled in directly."
                }
            } else {
                val detail = error.trim()
                mutable.value = current.copy(
                    autoFill = null,
                    autoFillApplied = emptyList(),
                    error = if (zh) {
                        "自动识别失败：${detail.ifBlank { "请检查网络与模型配置后重试" }}。请改用截图识别或手动粘贴岗位信息。"
                    } else {
                        "Auto-fill failed: ${detail.ifBlank { "check the network and model settings and try again" }}. Use screenshot recognition or paste the job details manually instead."
                    },
                    notice = "",
                )
                return
            }
        } else {
            val parsed = runCatching { parseJobAutoFillAi(raw) }
            if (parsed.isFailure) {
                if (fallback != null) {
                    extraction = fallback
                    fallbackNotice = if (zh) {
                        "模型解析异常，已直接填入网页结构化岗位与 JD 信息。"
                    } else {
                        "The model response could not be parsed, so the page's structured job and JD details were filled in directly."
                    }
                } else {
                    val detail = parsed.exceptionOrNull()?.message?.take(120).orEmpty()
                    mutable.value = current.copy(
                        autoFill = null,
                        autoFillApplied = emptyList(),
                        error = if (zh) {
                            "自动识别返回内容未通过校验${if (detail.isBlank()) "" else "：$detail"}。原有内容已保留，请重试或改用截图/手动粘贴。"
                        } else {
                            "The auto-fill response failed validation${if (detail.isBlank()) "" else ": $detail"}. Existing content was kept; retry or use a screenshot/manual paste."
                        },
                        notice = "",
                    )
                    return
                }
            } else {
                extraction = applyJobAutoFillStructuredFallback(parsed.getOrThrow(), fallback)
            }
        }
        val (merged, applied) = mergeJobAutoFill(job, extraction, sourceUrl)
        if (applied.isEmpty()) {
            mutable.value = current.copy(
                autoFill = null,
                autoFillApplied = emptyList(),
                error = "",
                notice = fallbackNotice.ifBlank { jobAutoFillNotice(emptyList(), zh) },
            )
            return
        }
        val updated = sanitizeJobTarget(merged.copy(updatedAt = clock()))
        val next = current.jobs.map { if (it.id == jobId) updated else it }
        if (!persist(next, current.selectedJobId)) {
            mutable.value = mutable.value.copy(autoFill = null, autoFillApplied = emptyList())
            return
        }
        mutable.value = mutable.value.copy(
            jobs = next,
            autoFill = null,
            autoFillApplied = applied,
            error = "",
            notice = fallbackNotice.ifBlank { jobAutoFillNotice(applied, zh) },
        )
    }

    fun cancelActive() {
        val current = mutable.value
        if (!current.isBusy) return
        val zh = preferredChinese()
        val hadAnalysis = current.runningSection != null
        val hadAutoFill = current.autoFill != null
        invalidateActive()
        mutable.value = current.copy(
            runningSection = null,
            streamingOutput = "",
            autoFill = null,
            autoFillApplied = emptyList(),
            error = "",
            notice = when {
                hadAnalysis -> if (zh) "已取消当前请求，已保留原有结果。" else "Request cancelled; previous results were kept."
                hadAutoFill -> if (zh) "已取消自动填写，原有内容已保留。" else "Auto-fill cancelled; existing content was kept."
                else -> current.notice
            },
        )
    }

    /** Leaving the page cancels in-flight AI work and ignores late callbacks; saved jobs stay. */
    fun onPageLeft() {
        val current = mutable.value
        if (!current.isBusy) return
        val zh = preferredChinese()
        val hadAnalysis = current.runningSection != null
        invalidateActive()
        mutable.value = current.copy(
            runningSection = null,
            streamingOutput = "",
            autoFill = null,
            autoFillApplied = emptyList(),
            notice = if (hadAnalysis) {
                if (zh) "已取消当前请求，已保留原有结果。" else "Request cancelled; previous results were kept."
            } else if (zh) "已取消自动填写，原有内容已保留。" else "Auto-fill cancelled; existing content was kept.",
        )
    }

    /** Host background/stop cancels in-flight AI work; saved jobs stay intact. */
    fun onHostStopped() {
        onPageLeft()
    }

    fun dispose() {
        invalidateActive()
        mutable.value = mutable.value.copy(
            runningSection = null,
            streamingOutput = "",
            autoFill = null,
            autoFillApplied = emptyList(),
        )
    }

    /**
     * Explicit user-triggered recovery for corrupted local job storage. All other write paths stay
     * blocked until this succeeds so damaged data is never silently overwritten.
     */
    fun resetStorage() {
        val current = mutable.value
        if (!current.storageCorrupted || current.isBusy) return
        val zh = preferredChinese()
        val reset = runCatching { repository.resetStorage() }
        if (reset.isFailure) {
            mutable.value = current.copy(
                error = if (zh) "重置失败：无法清除本机岗位数据，请检查存储权限后重试。"
                else "Reset failed: could not clear local job data. Check storage access and try again.",
                notice = "",
            )
            return
        }
        mutable.value = current.copy(
            jobs = emptyList(),
            selectedJobId = null,
            tab = JobAnalysisTab.PROFILE,
            storageCorrupted = false,
            error = "",
            notice = if (zh) "已清除损坏的本机岗位数据，可重新新建岗位。" else "Corrupted local job data was cleared. You can create jobs again.",
            streamingOutput = "",
        )
    }

    private fun invalidateActive() {
        requestId += 1
        activeCall?.cancel()
        activeCall = null
        invalidateAutoFill()
    }

    private fun invalidateAutoFill() {
        autoFillRequestId += 1
        autoFillCall?.cancel()
        autoFillCall = null
    }

    private fun resolveChinese(job: JobTarget?): Boolean =
        preferredChinese() || (job != null && jobAnalysisUsesChinese(
            job.title, job.jdText, job.company.name, job.company.industry,
            job.company.notes, job.notes, resumeText,
        ))

    private fun applyLocalResult(section: JobAnalysisSection, job: JobTarget): JobTarget = when (section) {
        JobAnalysisSection.MATCH -> {
            val result = analyzeJobMatchLocally(resumeText, job.jdText)
            job.copy(
                matchScore = result.score,
                matchSummary = result.summary,
                matchedSkills = result.matchedSkills,
                gapSkills = result.gapSkills,
                skillGapReport = result.gapReport,
            )
        }
        JobAnalysisSection.QUESTIONS -> job.copy(predictedQuestions = buildPredictedQuestionsLocally(resumeText, job.jdText))
        JobAnalysisSection.INTRO -> {
            val result = buildSelfIntroductionsLocally(resumeText)
            job.copy(introShort = result.short, introMedium = result.medium, introLong = result.long)
        }
        JobAnalysisSection.ASK -> job.copy(askQuestions = buildAskQuestionsLocally(job))
        JobAnalysisSection.STAR -> job.copy(starStories = buildStarStoriesLocally(resumeName, resumeText, projects))
    }

    private fun applyAiRaw(section: JobAnalysisSection, job: JobTarget, raw: String, zh: Boolean): JobTarget = when (section) {
        JobAnalysisSection.MATCH -> {
            val result = parseJobMatchAi(raw, resumeText, job.jdText, zh)
            job.copy(
                matchScore = result.score,
                matchSummary = result.summary,
                matchedSkills = result.matchedSkills,
                gapSkills = result.gapSkills,
                skillGapReport = result.gapReport,
            )
        }
        JobAnalysisSection.QUESTIONS -> job.copy(predictedQuestions = parsePredictedQuestionsAi(raw, zh))
        JobAnalysisSection.INTRO -> {
            val result = parseIntroductionsAi(raw)
            job.copy(introShort = result.short, introMedium = result.medium, introLong = result.long)
        }
        JobAnalysisSection.ASK -> job.copy(askQuestions = parseAskQuestionsAi(raw, zh))
        JobAnalysisSection.STAR -> job.copy(starStories = parseStarStoriesAi(raw, buildStarSources(resumeName, resumeText, projects), zh))
    }

    private fun persist(jobs: List<JobTarget>, selectedJobId: String?): Boolean {
        if (mutable.value.storageCorrupted) {
            mutable.value = mutable.value.copy(
                error = corruptedStorageMessage(preferredChinese()),
                notice = "",
            )
            return false
        }
        val sanitized = jobs.map(::sanitizeJobTarget)
        val saved = runCatching { repository.save(sanitized, selectedJobId) }
        if (saved.isFailure) {
            val zh = preferredChinese()
            mutable.value = mutable.value.copy(
                error = if (zh) "岗位数据保存失败，请检查本机存储空间后重试。" else "Could not save job data. Check local storage and try again.",
                notice = "",
            )
            return false
        }
        return true
    }
}
