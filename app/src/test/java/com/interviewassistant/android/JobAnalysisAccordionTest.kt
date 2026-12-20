package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class JobAnalysisAccordionTest {
    private fun job(
        id: String,
        title: String = "Job $id",
        company: String = "",
        jd: String = "",
        stage: JobStage = JobStage.SAVED,
    ) = JobTarget(
        id = id,
        title = title,
        company = CompanyProfile(name = company),
        jdText = jd,
        stage = stage,
    )

    private fun state(
        jobs: List<JobTarget>,
        selectedJobId: String? = jobs.firstOrNull()?.id,
        runningSection: JobAnalysisSection? = null,
        autoFill: JobAutoFillUiState? = null,
    ) = JobAnalysisUiState(
        jobs = jobs,
        selectedJobId = selectedJobId,
        runningSection = runningSection,
        autoFill = autoFill,
    )

    @Test
    fun allJobCardsStartCollapsedEvenWhenAJobIsSelected() {
        val jobs = listOf(job("a"), job("b"))
        val ui = state(jobs, selectedJobId = "a")
        assertNull(resolveExpandedJobId(null, ui))
        assertEquals("a", resolveExpandedJobId("a", ui))
        assertNull(resolveExpandedJobId("missing", ui))
        assertNull(activeRunningJobId(ui))
    }

    @Test
    fun clickingCollapsedHeaderSelectsAndExpandsThatJob() {
        val jobs = listOf(job("a"), job("b"))
        val ui = state(jobs, selectedJobId = "a")
        val outcome = jobCardHeaderClick(null, "b", ui)
        assertEquals(JobCardClickOutcome(expandedJobId = "b", selectJobId = "b"), outcome)
        assertNull(jobCardHeaderClick(null, "missing", ui))
    }

    @Test
    fun clickingExpandedHeaderCollapsesWithoutReselecting() {
        val ui = state(listOf(job("a"), job("b")), selectedJobId = "a")
        val outcome = jobCardHeaderClick("a", "a", ui)
        assertEquals(JobCardClickOutcome(expandedJobId = null, selectJobId = null), outcome)
    }

    @Test
    fun switchingToAnotherCollapsedJobKeepsOnlyOneCardExpanded() {
        val ui = state(listOf(job("a"), job("b")), selectedJobId = "a")
        val outcome = jobCardHeaderClick("a", "b", ui)
        assertEquals(JobCardClickOutcome(expandedJobId = "b", selectJobId = "b"), outcome)
    }

    @Test
    fun runningAiKeepsRunningJobExpandedAndBlocksSwitchingOrCollapsing() {
        val jobs = listOf(job("a"), job("b"))
        val ui = state(jobs, selectedJobId = "a", runningSection = JobAnalysisSection.MATCH)
        assertEquals("a", activeRunningJobId(ui))
        assertEquals("a", resolveExpandedJobId(null, ui))
        assertEquals("a", resolveExpandedJobId("b", ui))
        assertNull(jobCardHeaderClick("a", "a", ui))
        assertNull(jobCardHeaderClick("a", "b", ui))
    }

    @Test
    fun runningAutoFillKeepsTargetJobExpandedAndBlocksSwitchingOrCollapsing() {
        val jobs = listOf(job("a"), job("b"))
        val autoFill = JobAutoFillUiState(
            source = JobAutoFillSource.URL,
            targetJobId = "b",
            stage = JobAutoFillStage.FETCHING_URL,
        )
        val ui = state(jobs, selectedJobId = "a", autoFill = autoFill)
        assertEquals("b", activeRunningJobId(ui))
        assertEquals("b", resolveExpandedJobId(null, ui))
        assertEquals("b", resolveExpandedJobId("a", ui))
        assertNull(jobCardHeaderClick("a", "a", ui))
        assertNull(jobCardHeaderClick("a", "b", ui))
    }

    @Test
    fun createAutoExpandsNewJobAndDeleteClearsOnlyDeletedExpansion() {
        assertEquals("new", nextExpandedJobAfterCreate(null, "new"))
        assertEquals("new", nextExpandedJobAfterCreate("old", "new"))
        assertEquals("old", nextExpandedJobAfterCreate("old", null))
        assertEquals("old", nextExpandedJobAfterCreate("old", " "))
        assertNull(nextExpandedJobAfterDelete("new", "new"))
        assertEquals("a", nextExpandedJobAfterDelete("a", "b"))
        assertNull(nextExpandedJobAfterDelete(null, "a"))
    }

    @Test
    fun screenUsesIndependentAccordionCardsAndAccessibleHeaders() {
        val screen = source("JobAnalysisScreen.kt")
        assertTrue(screen.contains("JobAccordionCard("))
        assertTrue(screen.contains("rememberSaveable { mutableStateOf<String?>(null) }"))
        assertTrue(screen.contains("val effectiveExpandedJobId = resolveExpandedJobId(expandedJobId, state)"))
        assertTrue(screen.contains("jobCardHeaderClick(expandedJobId, job.id, state)"))
        assertTrue(screen.contains("nextExpandedJobAfterCreate(expandedJobId, createdId)"))
        assertTrue(screen.contains("nextExpandedJobAfterDelete(expandedJobId, selectedJob.id)"))
        assertTrue(screen.contains("contentDescription = expandAction"))
        assertTrue(screen.contains("stateDescription = expandState"))
        assertTrue(screen.contains("\"▾\""))
        assertTrue(screen.contains("\"▴\""))
        assertTrue(screen.contains("R.string.job_analysis_job_jd_summary"))
        assertTrue(screen.contains("R.string.job_analysis_job_expand_action"))
        assertTrue(screen.contains("R.string.job_analysis_job_collapse_action"))
        assertTrue(screen.contains("R.string.job_analysis_job_expanded_state"))
        assertTrue(screen.contains("R.string.job_analysis_job_collapsed_state"))
        assertFalse(screen.contains("job_analysis_job_chip"))
        assertFalse(screen.contains("if (job == null)"))

        val profileTab = screen.substringAfter("private fun JobProfileTab(")
            .substringBefore("@Composable\nprivate fun JobSectionTab(")
        assertFalse(profileTab.contains("SchemeBCard("))
        val sectionTab = screen.substringAfter("private fun JobSectionTab(")
            .substringBefore("@Composable\nprivate fun jobSectionCopyText(")
        assertFalse(sectionTab.contains("SchemeBCard("))
        val expandedContent = screen.substringAfter("private fun JobExpandedContent(")
            .substringBefore("@Composable\nprivate fun jobAutoFillFieldLabelRes(")
        assertFalse(expandedContent.contains("SchemeBCard("))
    }

    @Test
    fun emptyStateKeepsSingleNewJobButtonAndStorageRecovery() {
        val screen = source("JobAnalysisScreen.kt")
        val jobsSection = screen.substringAfter("SchemeBCard(title = jobsTitle)")
            .substringBefore("if (state.error.isNotBlank())")
        assertEquals(1, Regex("R\\.string\\.job_analysis_jobs_empty").findAll(screen).count())
        assertTrue(jobsSection.contains("R.string.job_analysis_jobs_empty"))
        assertTrue(jobsSection.contains("SchemeBPrimaryButton("))
        assertTrue(jobsSection.contains("SchemeBSecondaryButton("))
        assertEquals(2, Regex("R\\.string\\.job_analysis_new_job").findAll(jobsSection).count())
        assertTrue(jobsSection.contains("val canCreateJob = !state.isBusy && state.jobs.size < JOB_ANALYSIS_MAX_JOBS"))
        assertTrue(screen.contains("R.string.job_analysis_storage_corrupted_body"))
        assertTrue(screen.contains("R.string.job_analysis_storage_reset_action"))
        assertTrue(screen.contains("R.string.job_analysis_status_summary"))
    }

    @Test
    fun jobAnalysisStringsArePairedAndScreenHasNoHardcodedChinese() {
        val enKeys = stringKeys("values/strings_job_analysis.xml")
        val zhKeys = stringKeys("values-zh-rCN/strings_job_analysis.xml")
        assertEquals(enKeys, zhKeys)
        assertTrue(
            enKeys.containsAll(
                setOf(
                    "job_analysis_job_jd_summary",
                    "job_analysis_job_expand_action",
                    "job_analysis_job_collapse_action",
                    "job_analysis_job_expanded_state",
                    "job_analysis_job_collapsed_state",
                ),
            ),
        )
        assertFalse(enKeys.contains("job_analysis_job_chip"))
        val screen = source("JobAnalysisScreen.kt")
        val referencedKeys = Regex("R\\.string\\.([a-z0-9_]+)").findAll(screen)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("Missing strings: ${referencedKeys - enKeys}", enKeys.containsAll(referencedKeys))
        assertFalse(Regex("[\\u4e00-\\u9fff]").containsMatchIn(screen))
    }

    @Test
    fun readmesDocumentCollapsibleJobCardsAndVersionStaysUnchanged() {
        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf("折叠", "手风琴").forEach { marker ->
            assertTrue("README.md missing $marker", zhReadme.contains(marker))
        }
        listOf("collapsible", "accordion").forEach { marker ->
            assertTrue("README.en.md missing $marker", enReadme.contains(marker))
        }
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .firstOrNull { it.isFile }?.readText() ?: error("build.gradle.kts not found")
        assertTrue(gradle.contains("versionCode = 40"))
        assertTrue(gradle.contains("versionName = \"0.0.12\""))
    }

    private fun source(path: String): String = listOf(
        File("src/main/java/com/interviewassistant/android/$path"),
        File("app/src/main/java/com/interviewassistant/android/$path"),
    ).firstOrNull { it.isFile }?.readText() ?: error("$path not found")

    private fun readme(name: String): String = listOf(File("../$name"), File(name))
        .firstOrNull { it.isFile }?.readText() ?: error("$name not found")

    private fun stringKeys(path: String): Set<String> {
        val file = listOf(File("src/main/res/$path"), File("app/src/main/res/$path"))
            .firstOrNull { it.isFile } ?: error("$path not found")
        return Regex("<string name=\"([^\"]+)\">").findAll(file.readText())
            .map { it.groupValues[1] }
            .toSet()
    }
}
