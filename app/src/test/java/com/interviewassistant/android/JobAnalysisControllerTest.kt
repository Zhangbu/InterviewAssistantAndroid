package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobAnalysisControllerTest {
    private class FakeCall : JobAnalysisCall {
        var canceled = false
            private set

        override fun cancel() {
            canceled = true
        }
    }

    private data class AiInvocation(
        val system: String,
        val prompt: String,
        val onToken: (String) -> Unit,
        val onDone: (String?) -> Unit,
        val call: FakeCall,
    )

    private class FakeRepository(
        initialJobs: List<JobTarget> = emptyList(),
        initialSelected: String? = null,
    ) : JobAnalysisRepository {
        var jobs: List<JobTarget> = initialJobs
        var selected: String? = initialSelected
        var loadResult: JobLoadResult? = null
        var saveCount = 0
        var resetCount = 0
        var failSave = false
        var failLoad = false
        var failReset = false

        override fun loadJobs(): JobLoadResult {
            if (failLoad) throw IllegalStateException("corrupt")
            return loadResult ?: JobLoadResult.Loaded(jobs)
        }

        override fun loadSelectedJobId(): String? {
            if (failLoad) throw IllegalStateException("corrupt")
            return selected
        }

        override fun save(jobs: List<JobTarget>, selectedJobId: String?) {
            if (failSave) throw IllegalStateException("disk full")
            saveCount++
            this.jobs = jobs
            this.selected = selectedJobId
        }

        override fun resetStorage() {
            if (failReset) throw IllegalStateException("reset failed")
            resetCount++
            jobs = emptyList()
            selected = null
        }
    }

    private class Harness(
        initialJobs: List<JobTarget> = emptyList(),
        initialSelected: String? = null,
        var zh: Boolean = true,
        corrupted: Boolean = false,
    ) {
        val repo = FakeRepository(initialJobs, initialSelected).also {
            if (corrupted) it.loadResult = JobLoadResult.Corrupted("invalid JSON array")
        }
        var now = 1_000L
        var nextId = 1
        var label = "DeepSeek · deepseek-chat"
        var throwOnCall: Exception? = null
        val invocations = mutableListOf<AiInvocation>()

        val controller = JobAnalysisController(
            postMain = { it() },
            repository = repo,
            credentials = { Credentials() },
            textProviderLabel = { label },
            textCall = { _, system, prompt, onToken, onDone ->
                throwOnCall?.let { throw it }
                FakeCall().also { call ->
                    invocations += AiInvocation(system, prompt, onToken, onDone, call)
                }
            },
            preferredChinese = { zh },
            clock = { now },
            idGenerator = { "job-${nextId++}" },
        )

        fun seed(
            title: String = "Android 工程师",
            jd: String = "岗位要求：Kotlin、Android、Jetpack Compose、Coroutines、Redis、Git。",
            resumeName: String = "我的简历",
            resume: String = "3 年 Android 开发经验，熟悉 Kotlin、Android、Coroutines、Git。",
            projects: List<ProjectDocument> = listOf(
                ProjectDocument("p1", "订单项目", "负责订单服务重构。主导缓存优化，将接口延迟降低 40%。"),
            ),
            stage: JobStage = JobStage.SAVED,
        ): JobTarget {
            val id = controller.createJob()!!
            controller.updateTitle(title)
            controller.updateJd(jd)
            controller.updateCompany(CompanyProfile(name = "示例公司", industry = "电商", notes = "关注稳定性"))
            controller.updateStage(stage)
            controller.syncSources(resumeName, resume, projects)
            return controller.state.value.jobs.first { it.id == id }
        }
    }

    @Test
    fun initLoadsSavedJobsAndRecoversMissingSelection() {
        val jobs = listOf(JobTarget(id = "a", title = "A"), JobTarget(id = "b", title = "B"))
        assertEquals("b", Harness(jobs, "b").controller.state.value.selectedJobId)
        assertEquals("a", Harness(jobs, "missing").controller.state.value.selectedJobId)
        assertEquals("a", Harness(jobs, null).controller.state.value.selectedJobId)

        val failing = Harness(jobs, "a")
        failing.repo.failLoad = true
        val failed = JobAnalysisController(
            postMain = { it() },
            repository = failing.repo,
            credentials = { Credentials() },
            textProviderLabel = { "DeepSeek · deepseek-chat" },
            textCall = { _, _, _, _, _ -> FakeCall() },
            preferredChinese = { true },
        )
        assertTrue(failed.state.value.jobs.isEmpty())
        assertTrue(failed.state.value.storageCorrupted)
        assertTrue(failed.state.value.error.contains("岗位数据读取失败"))
        assertTrue(failed.state.value.error.contains("已暂停保存"))

        val failedEn = JobAnalysisController(
            postMain = { it() },
            repository = failing.repo,
            credentials = { Credentials() },
            textProviderLabel = { "" },
            textCall = { _, _, _, _, _ -> FakeCall() },
            preferredChinese = { false },
        )
        assertTrue(failedEn.state.value.storageCorrupted)
        assertTrue(failedEn.state.value.error.contains("Could not load saved jobs"))
    }

    @Test
    fun corruptedStorageLoadBlocksAllWritesUntilExplicitReset() {
        val harness = Harness(corrupted = true)
        var state = harness.controller.state.value
        assertTrue(state.storageCorrupted)
        assertTrue(state.jobs.isEmpty())
        assertNull(state.selectedJobId)
        assertTrue(state.error.contains("岗位数据读取失败"))
        assertTrue(state.error.contains("重置本机岗位数据"))

        assertNull(harness.controller.createJob())
        harness.controller.selectJob("any")
        harness.controller.deleteJob("any")
        harness.controller.updateTitle("t")
        harness.controller.updateCompany(CompanyProfile(name = "x"))
        harness.controller.updateJd("jd")
        harness.controller.updateStage(JobStage.OFFER)
        harness.controller.updateNotes("n")
        harness.controller.clearSection(JobAnalysisSection.MATCH)
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        harness.controller.analyzeWithAi(JobAnalysisSection.MATCH)
        assertEquals(0, harness.repo.saveCount)
        assertEquals(0, harness.repo.resetCount)
        assertTrue(harness.repo.jobs.isEmpty())
        assertTrue(harness.controller.state.value.storageCorrupted)
        assertTrue(harness.controller.state.value.error.contains("重置本机岗位数据"))
        assertTrue(harness.invocations.isEmpty())

        harness.controller.resetStorage()
        state = harness.controller.state.value
        assertFalse(state.storageCorrupted)
        assertTrue(state.error.isBlank())
        assertTrue(state.notice.contains("已清除损坏的本机岗位数据"))
        assertEquals(1, harness.repo.resetCount)

        assertEquals("job-1", harness.controller.createJob())
        assertEquals(1, harness.repo.saveCount)
        assertEquals("job-1", harness.repo.jobs.single().id)
    }

    @Test
    fun corruptedStorageResetFailureKeepsWriteBlockAndEnglishMessages() {
        val harness = Harness(zh = false, corrupted = true)
        assertTrue(harness.controller.state.value.error.contains("Reset local job data"))
        assertNull(harness.controller.createJob())
        assertTrue(harness.controller.state.value.error.contains("Could not load saved jobs"))
        assertEquals(0, harness.repo.saveCount)

        harness.repo.failReset = true
        harness.controller.resetStorage()
        assertTrue(harness.controller.state.value.storageCorrupted)
        assertTrue(harness.controller.state.value.error.contains("Reset failed"))
        assertNull(harness.controller.createJob())
        assertEquals(0, harness.repo.saveCount)
        assertEquals(0, harness.repo.resetCount)
    }

    @Test
    fun createJobPersistsSelectsAndRespectsLimitAndCollision() {
        val harness = Harness()
        val id = harness.controller.createJob()
        assertEquals("job-1", id)
        assertEquals("job-1", harness.controller.state.value.selectedJobId)
        assertEquals(1, harness.repo.jobs.size)
        assertEquals("job-1", harness.repo.selected)
        assertEquals(1_000L, harness.controller.state.value.jobs.single().updatedAt)
        assertTrue(harness.controller.state.value.notice.contains("已新建岗位"))

        // Same generated id again collides and falls back to an id with the clock suffix.
        harness.nextId = 1
        harness.now = 5_000L
        val second = harness.controller.createJob()
        assertEquals("job-1-5000", second)
        assertEquals(2, harness.controller.state.value.jobs.size)

        val full = Harness((1..JOB_ANALYSIS_MAX_JOBS).map { JobTarget(id = "j$it", title = "T$it") })
        assertNull(full.controller.createJob())
        assertEquals(JOB_ANALYSIS_MAX_JOBS, full.controller.state.value.jobs.size)
        assertTrue(full.controller.state.value.error.contains("最多保存 $JOB_ANALYSIS_MAX_JOBS"))
        assertEquals(0, full.repo.saveCount)
    }

    @Test
    fun selectJobAndTabPersistSelection() {
        val harness = Harness()
        harness.controller.createJob()
        harness.controller.createJob()
        val first = harness.controller.state.value.jobs.first().id
        harness.controller.setTab(JobAnalysisTab.MATCH)
        val savesBefore = harness.repo.saveCount
        harness.controller.selectJob(first)
        assertEquals(first, harness.controller.state.value.selectedJobId)
        assertEquals(JobAnalysisTab.PROFILE, harness.controller.state.value.tab)
        assertEquals(first, harness.repo.selected)
        assertEquals(savesBefore + 1, harness.repo.saveCount)

        harness.controller.selectJob(first)
        harness.controller.selectJob("missing")
        assertEquals(savesBefore + 1, harness.repo.saveCount)
    }

    @Test
    fun deleteJobSelectsFallbackAndClearsSelection() {
        val harness = Harness()
        val first = harness.controller.createJob()!!
        val second = harness.controller.createJob()!!
        harness.controller.deleteJob(second)
        assertEquals(first, harness.controller.state.value.selectedJobId)
        assertEquals(1, harness.controller.state.value.jobs.size)
        assertTrue(harness.controller.state.value.notice.contains("已删除"))
        harness.controller.deleteJob(first)
        assertNull(harness.controller.state.value.selectedJobId)
        assertTrue(harness.controller.state.value.jobs.isEmpty())
        assertNull(harness.repo.selected)
        val saves = harness.repo.saveCount
        harness.controller.deleteJob("missing")
        assertEquals(saves, harness.repo.saveCount)
    }

    @Test
    fun updateFieldsTruncateAndPersist() {
        val harness = Harness()
        harness.controller.createJob()
        harness.now = 2_000L
        harness.controller.updateTitle("t".repeat(300))
        harness.controller.updateJd("j".repeat(JOB_ANALYSIS_MAX_JD_CHARS + 100))
        harness.controller.updateCompany(CompanyProfile(name = "C", sourceNote = "s".repeat(JOB_ANALYSIS_MAX_COMPANY_CHARS + 100)))
        harness.controller.updateStage(JobStage.OFFER)
        harness.controller.updateNotes("n".repeat(JOB_ANALYSIS_MAX_NOTES_CHARS + 100))
        val job = harness.controller.state.value.selectedJob!!
        assertEquals(200, job.title.length)
        assertEquals(JOB_ANALYSIS_MAX_JD_CHARS, job.jdText.length)
        assertEquals(JOB_ANALYSIS_MAX_COMPANY_CHARS, job.company.sourceNote.length)
        assertEquals("C", job.company.name)
        assertEquals(JobStage.OFFER, job.stage)
        assertEquals(JOB_ANALYSIS_MAX_NOTES_CHARS, job.notes.length)
        assertEquals(2_000L, job.updatedAt)
        assertEquals(job, harness.repo.jobs.single())
    }

    @Test
    fun refreshProvidersAndSyncSourcesUpdateVisibleState() {
        val harness = Harness()
        assertEquals("DeepSeek · deepseek-chat", harness.controller.state.value.textProviderLabel)
        harness.label = "Custom · model-x"
        harness.controller.refreshProviders()
        assertEquals("Custom · model-x", harness.controller.state.value.textProviderLabel)

        harness.controller.syncSources(
            resumeName = "r".repeat(150),
            resumeText = "resume text",
            projects = listOf(
                ProjectDocument("1", "P1", "text"),
                ProjectDocument("2", "P2", "  "),
                ProjectDocument("3", "", "more"),
            ),
        )
        val state = harness.controller.state.value
        assertEquals(120, state.resumeName.length)
        assertEquals(listOf("P1", "Project"), state.projectNames)
    }

    @Test
    fun localAnalyzeCoversAllSectionsAndPersistsResults() {
        val harness = Harness()
        harness.seed()

        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        var job = harness.controller.state.value.selectedJob!!
        assertEquals(67, job.matchScore)
        assertEquals(listOf("Kotlin", "Android", "Coroutines", "Git"), job.matchedSkills)
        assertEquals(listOf("Jetpack Compose", "Redis"), job.gapSkills)
        assertTrue(job.matchSummary.contains("JD 识别到 6 项技能"))
        assertTrue(job.skillGapReport.contains("Redis"))
        assertTrue(harness.controller.state.value.notice.contains("本地分析完成并已保存"))
        assertEquals(67, harness.repo.jobs.single().matchScore)

        harness.controller.analyzeLocal(JobAnalysisSection.QUESTIONS)
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.predictedQuestions.contains("Kotlin") && job.predictedQuestions.contains("真实经历"))
        assertTrue(job.predictedQuestions.contains("Redis") && job.predictedQuestions.contains("核心原理"))

        harness.controller.analyzeLocal(JobAnalysisSection.INTRO)
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.introShort.contains("3 年 Android 开发经验"))
        assertTrue(job.introMedium.isNotBlank())
        assertTrue(job.introLong.isNotBlank())

        harness.controller.analyzeLocal(JobAnalysisSection.ASK)
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.askQuestions.contains("前 3–6 个月"))
        assertTrue(job.askQuestions.contains("面试流程"))

        harness.controller.updateStage(JobStage.INTERVIEW_1)
        harness.controller.analyzeLocal(JobAnalysisSection.ASK)
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.askQuestions.contains("绩效"))
        assertFalse(job.askQuestions.contains("面试流程"))

        harness.controller.analyzeLocal(JobAnalysisSection.STAR)
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.starStories.contains("订单项目"))
        assertTrue(job.starStories.contains("证据（原文摘录）"))
        assertTrue(job.starStories.contains("原始材料未提及（请补充真实内容，不要编造）"))
        assertTrue(job.starStories.contains("我的简历"))
        assertTrue(harness.repo.jobs.single().starStories.isNotBlank())
        assertTrue(harness.invocations.isEmpty())
    }

    @Test
    fun localAnalyzeValidatesInputsBeforePersisting() {
        val harness = Harness()
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.contains("请先新建岗位"))
        assertEquals(0, harness.repo.saveCount)

        harness.controller.createJob()
        val savesAfterCreate = harness.repo.saveCount
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.contains("请先填写岗位 JD"))
        harness.controller.analyzeLocal(JobAnalysisSection.QUESTIONS)
        assertTrue(harness.controller.state.value.error.contains("请先填写岗位 JD"))
        harness.controller.analyzeLocal(JobAnalysisSection.INTRO)
        assertTrue(harness.controller.state.value.error.contains("尚未选择简历"))
        harness.controller.analyzeLocal(JobAnalysisSection.ASK)
        assertTrue(harness.controller.state.value.error.contains("请先填写岗位名称或岗位 JD"))
        harness.controller.analyzeLocal(JobAnalysisSection.STAR)
        assertTrue(harness.controller.state.value.error.contains("尚未选择简历或项目资料"))
        assertEquals(savesAfterCreate, harness.repo.saveCount)
        val untouched = harness.controller.state.value.selectedJob!!
        assertFalse(untouched.hasAnalysis)

        harness.controller.syncSources("简历", "熟悉 Kotlin。", emptyList())
        harness.controller.analyzeLocal(JobAnalysisSection.INTRO)
        assertTrue(harness.controller.state.value.selectedJob!!.introShort.contains("熟悉 Kotlin"))
        assertTrue(harness.controller.state.value.error.isBlank())

        harness.controller.updateTitle("Android 工程师")
        harness.controller.analyzeLocal(JobAnalysisSection.ASK)
        assertTrue(harness.controller.state.value.selectedJob!!.askQuestions.isNotBlank())

        harness.controller.analyzeLocal(JobAnalysisSection.STAR)
        assertTrue(harness.controller.state.value.selectedJob!!.starStories.contains("简历"))

        harness.controller.updateJd("要求 Redis")
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        val matched = harness.controller.state.value.selectedJob!!
        assertEquals(0, matched.matchScore)
        assertEquals(listOf("Redis"), matched.gapSkills)
    }

    @Test
    fun englishMessagesFollowPreferredLanguage() {
        val harness = Harness(zh = false)
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.contains("Create a job first"))
        harness.seed(
            title = "Android Engineer",
            jd = "Kotlin Android Redis",
            resumeName = "Resume",
            resume = "Kotlin Android",
            projects = emptyList(),
        )
        harness.controller.updateCompany(CompanyProfile(name = "Example", industry = "E-commerce", notes = "Stability"))
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        val job = harness.controller.state.value.selectedJob!!
        assertEquals(67, job.matchScore)
        assertTrue(job.matchSummary.contains("Local keyword match"))
        assertTrue(harness.controller.state.value.notice.contains("Local analysis saved"))
        harness.controller.clearSection(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.notice.contains("cleared"))
        assertTrue(harness.controller.state.value.error.isBlank())
    }

    @Test
    fun aiAnalyzeSendsSelectedMaterialsAndSavesParsedResult() {
        val harness = Harness()
        harness.seed()
        harness.controller.analyzeWithAi(JobAnalysisSection.MATCH)
        assertEquals(JobAnalysisSection.MATCH, harness.controller.state.value.runningSection)
        assertTrue(harness.controller.state.value.isBusy)
        val invocation = harness.invocations.single()
        assertTrue(invocation.system.contains("Output valid JSON only"))
        assertTrue(invocation.system.contains("\"matched\""))
        assertTrue(invocation.prompt.contains("<title>Android 工程师</title>"))
        assertTrue(invocation.prompt.contains("Jetpack Compose"))
        assertTrue(invocation.prompt.contains("<company_notes>关注稳定性</company_notes>"))
        assertTrue(invocation.prompt.contains("<resume name=\"我的简历\">"))
        assertTrue(invocation.prompt.contains("3 年 Android 开发经验"))
        assertTrue(invocation.prompt.contains("<project name=\"订单项目\">"))
        assertTrue(invocation.prompt.contains("负责订单服务重构"))
        assertTrue(invocation.prompt.contains("<stage>SAVED</stage>"))

        val json = """{"score":88,"summary":"Strong match","matched":[{"skill":"Kotlin","evidence":"熟悉 Kotlin"},{"skill":"Android"}],"gaps":[{"skill":"Redis","priority":"高","reason":"未体现","suggestion":"补充缓存案例"}]}"""
        val mid = json.length / 2
        invocation.onToken(json.substring(0, mid))
        assertEquals(json.substring(0, mid), harness.controller.state.value.streamingOutput)
        invocation.onToken(json.substring(mid))
        invocation.onDone(null)

        val state = harness.controller.state.value
        assertNull(state.runningSection)
        assertEquals("", state.streamingOutput)
        assertTrue(state.notice.contains("AI 分析完成并已保存"))
        val job = state.selectedJob!!
        assertEquals(88, job.matchScore)
        assertEquals(listOf("Kotlin", "Android"), job.matchedSkills)
        assertEquals(listOf("Redis"), job.gapSkills)
        assertTrue(job.matchSummary.contains("Strong match"))
        assertTrue(job.matchSummary.contains("匹配依据（已在简历中核对）"))
        assertTrue(job.skillGapReport.contains("Redis（高）"))
        assertEquals(job, harness.repo.jobs.single())
    }

    @Test
    fun aiAnalyzeRequiresProviderAndInputsBeforeCalling() {
        val harness = Harness()
        harness.seed(jd = "")
        harness.controller.analyzeWithAi(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.contains("请先填写岗位 JD"))
        assertTrue(harness.invocations.isEmpty())

        val noProvider = Harness()
        noProvider.label = ""
        noProvider.seed()
        noProvider.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        assertTrue(noProvider.controller.state.value.error.contains("请先配置并选择文本 AI 服务商和模型"))
        assertTrue(noProvider.invocations.isEmpty())
        assertNull(noProvider.controller.state.value.runningSection)
        assertFalse(noProvider.controller.state.value.canUseAi)
    }

    @Test
    fun aiAnalyzeHandlesStartFailureInvalidJsonAndTruncatesTokens() {
        val harness = Harness()
        harness.seed()
        harness.throwOnCall = IllegalStateException("boom")
        harness.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        assertTrue(harness.controller.state.value.error.contains("AI 请求无法启动：boom"))
        assertNull(harness.controller.state.value.runningSection)
        assertTrue(harness.invocations.isEmpty())

        harness.throwOnCall = null
        harness.controller.analyzeWithAi(JobAnalysisSection.INTRO)
        val invocation = harness.invocations.single()
        invocation.onToken("not json")
        invocation.onDone(null)
        var state = harness.controller.state.value
        assertNull(state.runningSection)
        assertTrue(state.error.contains("未通过校验"))
        assertEquals("not json", state.streamingOutput)
        val job = state.selectedJob!!
        assertTrue(job.introShort.isBlank())
        assertTrue(job.introMedium.isBlank())
        assertTrue(job.introLong.isBlank())
        assertTrue(harness.repo.jobs.single().introShort.isBlank())

        harness.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        val second = harness.invocations.last()
        second.onToken("x".repeat(JOB_ANALYSIS_MAX_OUTPUT_CHARS + 500))
        assertEquals(JOB_ANALYSIS_MAX_OUTPUT_CHARS, harness.controller.state.value.streamingOutput.length)
        second.onDone("网络中断")
        state = harness.controller.state.value
        assertNull(state.runningSection)
        assertEquals("网络中断", state.error)
    }

    @Test
    fun cancelIgnoresLateCallbacksAndAllowsNewRequest() {
        val harness = Harness()
        harness.seed()
        harness.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        val first = harness.invocations.single()
        first.onToken("{\"questions\":[")
        assertTrue(harness.controller.state.value.streamingOutput.contains("questions"))
        harness.controller.cancelActive()
        assertTrue(first.call.canceled)
        var state = harness.controller.state.value
        assertNull(state.runningSection)
        assertEquals("", state.streamingOutput)
        assertTrue(state.notice.contains("已取消当前请求"))
        assertTrue(state.error.isBlank())

        first.onToken("{\"questions\":[{\"question\":\"Late\"}]}")
        first.onDone(null)
        state = harness.controller.state.value
        assertTrue(state.selectedJob!!.predictedQuestions.isBlank())
        assertEquals("", state.streamingOutput)
        assertNull(state.runningSection)

        harness.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        assertEquals(2, harness.invocations.size)
        val second = harness.invocations.last()
        first.onDone(null)
        second.onToken("""{"questions":[{"question":"Q2"}]}""")
        second.onDone(null)
        state = harness.controller.state.value
        assertNull(state.runningSection)
        assertTrue(state.selectedJob!!.predictedQuestions.contains("Q2"))
        assertEquals("", state.error)
    }

    @Test
    fun busyLocksEditingSelectionCreationAndDeletion() {
        val harness = Harness()
        val first = harness.controller.createJob()!!
        val second = harness.controller.createJob()!!
        harness.controller.syncSources("简历", "熟悉 Kotlin。", emptyList())
        harness.controller.updateJd("要求 Kotlin")
        harness.controller.analyzeWithAi(JobAnalysisSection.MATCH)
        val invocation = harness.invocations.single()

        harness.controller.updateTitle("changed")
        harness.controller.selectJob(first)
        assertNull(harness.controller.createJob())
        harness.controller.deleteJob(second)
        harness.controller.analyzeLocal(JobAnalysisSection.QUESTIONS)
        val state = harness.controller.state.value
        assertEquals(second, state.selectedJobId)
        assertTrue(state.selectedJob!!.title.isBlank())
        assertEquals(2, state.jobs.size)
        assertTrue(state.selectedJob!!.predictedQuestions.isBlank())
        assertTrue(harness.controller.state.value.isBusy)

        harness.controller.cancelActive()
        assertTrue(invocation.call.canceled)
        harness.controller.updateTitle("changed")
        assertEquals("changed", harness.controller.state.value.selectedJob!!.title)
    }

    @Test
    fun hostStopPageLeftAndDisposeCancelActiveWork() {
        val harness = Harness()
        harness.seed()

        harness.controller.analyzeWithAi(JobAnalysisSection.ASK)
        val first = harness.invocations.single()
        harness.controller.onHostStopped()
        assertTrue(first.call.canceled)
        assertNull(harness.controller.state.value.runningSection)
        assertTrue(harness.controller.state.value.notice.contains("已取消当前请求"))

        harness.controller.analyzeWithAi(JobAnalysisSection.ASK)
        val second = harness.invocations.last()
        harness.controller.onPageLeft()
        assertTrue(second.call.canceled)
        assertNull(harness.controller.state.value.runningSection)

        harness.controller.analyzeWithAi(JobAnalysisSection.ASK)
        val third = harness.invocations.last()
        third.onToken("partial")
        harness.controller.dispose()
        assertTrue(third.call.canceled)
        assertNull(harness.controller.state.value.runningSection)
        assertEquals("", harness.controller.state.value.streamingOutput)
        third.onDone(null)
        assertTrue(harness.controller.state.value.selectedJob!!.askQuestions.isBlank())
    }

    @Test
    fun persistenceFailureDoesNotMutateState() {
        val harness = Harness()
        harness.seed()
        val before = harness.controller.state.value.jobs
        val savesBefore = harness.repo.saveCount
        harness.repo.failSave = true

        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.contains("保存失败"))
        assertEquals(before, harness.controller.state.value.jobs)
        assertEquals(-1, harness.controller.state.value.selectedJob!!.matchScore)
        assertEquals(savesBefore, harness.repo.saveCount)

        harness.controller.updateTitle("new title")
        assertTrue(harness.controller.state.value.error.contains("保存失败"))
        assertEquals(before, harness.controller.state.value.jobs)
        assertNull(harness.controller.createJob())
        assertEquals(before, harness.controller.state.value.jobs)

        harness.repo.failSave = false
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        assertTrue(harness.controller.state.value.error.isBlank())
        assertEquals(67, harness.controller.state.value.selectedJob!!.matchScore)
        assertTrue(harness.controller.state.value.notice.contains("本地分析完成"))

        harness.controller.analyzeWithAi(JobAnalysisSection.INTRO)
        val invocation = harness.invocations.single()
        invocation.onToken("""{"short":"S","medium":"M","long":"L"}""")
        harness.repo.failSave = true
        invocation.onDone(null)
        assertNull(harness.controller.state.value.runningSection)
        assertTrue(harness.controller.state.value.error.contains("保存失败"))
        assertTrue(harness.controller.state.value.selectedJob!!.introShort.isBlank())
    }

    @Test
    fun clearSectionOnlyClearsTheRequestedSection() {
        val harness = Harness()
        harness.seed()
        harness.controller.analyzeLocal(JobAnalysisSection.MATCH)
        harness.controller.analyzeLocal(JobAnalysisSection.QUESTIONS)
        harness.controller.analyzeLocal(JobAnalysisSection.INTRO)

        harness.controller.clearSection(JobAnalysisSection.MATCH)
        var job = harness.controller.state.value.selectedJob!!
        assertEquals(-1, job.matchScore)
        assertEquals("", job.matchSummary)
        assertTrue(job.matchedSkills.isEmpty())
        assertTrue(job.gapSkills.isEmpty())
        assertEquals("", job.skillGapReport)
        assertTrue(job.predictedQuestions.isNotBlank())
        assertTrue(job.introShort.isNotBlank())
        assertTrue(harness.controller.state.value.notice.contains("已清除本节结果"))
        assertEquals(job, harness.repo.jobs.single())

        harness.controller.clearSection(JobAnalysisSection.INTRO)
        job = harness.controller.state.value.selectedJob!!
        assertEquals("", job.introShort)
        assertEquals("", job.introMedium)
        assertEquals("", job.introLong)
        assertTrue(job.predictedQuestions.isNotBlank())
        assertTrue(job.matchSummary.isBlank())
    }

    @Test
    fun aiAnalyzeSavesAllSectionsAndStarValidatesEvidence() {
        val harness = Harness()
        harness.seed()
        harness.controller.analyzeWithAi(JobAnalysisSection.QUESTIONS)
        harness.invocations.last().apply {
            onToken("""{"questions":[{"question":"Explain Redis","skill":"Redis","answerPoints":["cache","expiry"]}]}""")
            onDone(null)
        }
        var job = harness.controller.state.value.selectedJob!!
        assertTrue(job.predictedQuestions.contains("Explain Redis"))
        assertTrue(job.predictedQuestions.contains("要点：cache；expiry"))

        harness.controller.analyzeWithAi(JobAnalysisSection.INTRO)
        harness.invocations.last().apply {
            onToken("""{"short":"短","medium":"中","long":"长"}""")
            onDone(null)
        }
        job = harness.controller.state.value.selectedJob!!
        assertEquals("短", job.introShort)
        assertEquals("中", job.introMedium)
        assertEquals("长", job.introLong)

        harness.controller.analyzeWithAi(JobAnalysisSection.ASK)
        harness.invocations.last().apply {
            onToken("""{"questions":[{"question":"团队目标？","purpose":"了解目标","stage":"一面"}]}""")
            onDone(null)
        }
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.askQuestions.contains("团队目标？"))
        assertTrue(job.askQuestions.contains("一面；了解目标"))

        harness.controller.analyzeWithAi(JobAnalysisSection.STAR)
        harness.invocations.last().apply {
            onToken("""{"stories":[{"project":"订单项目","action":"负责订单服务重构","result":"将接口延迟降低 40%","evidence":"负责订单服务重构。","source":"订单项目"},{"project":"虚构项目","action":"主导缓存优化","evidence":"主导缓存优化","source":"虚构来源"},{"project":"虚构","evidence":"不存在的证据"}]}""")
            onDone(null)
        }
        job = harness.controller.state.value.selectedJob!!
        assertTrue(job.starStories.contains("项目/来源：订单项目"))
        assertTrue(job.starStories.contains("来源：订单项目"))
        assertTrue(job.starStories.contains("A 行动：负责订单服务重构"))
        assertTrue(job.starStories.contains("R 结果：将接口延迟降低 40%"))
        assertTrue(job.starStories.contains("证据（原文摘录）：负责订单服务重构。"))
        assertTrue(job.starStories.contains("A 行动：主导缓存优化"))
        assertFalse(job.starStories.contains("虚构项目"))
        assertFalse(job.starStories.contains("虚构来源"))
        assertFalse(job.starStories.contains("不存在的证据"))
        assertTrue(harness.controller.state.value.error.isBlank())
        assertNotNull(harness.controller.state.value.selectedJob)
    }
}
