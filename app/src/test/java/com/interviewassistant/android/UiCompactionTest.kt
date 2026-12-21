package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiCompactionTest {
    @Test
    fun sharedCollapsibleCardExposesAccessibleToggleAndConditionalContent() {
        val source = source("SchemeBComponents.kt")
        assertTrue(source.contains("fun SchemeBCollapsibleCard("))
        assertTrue(source.contains("semantics { stateDescription = stateLabel }"))
        assertTrue(source.contains("if (expanded) R.string.ui_section_state_expanded else R.string.ui_section_state_collapsed"))
        assertTrue(source.contains("SchemeBChevronDownIcon("))
        assertTrue(source.contains("if (expanded) {"))
    }

    @Test
    fun localKnowledgeHomeCollapsesSecondarySectionsByDefault() {
        val source = source("LocalKnowledgeScreen.kt")
        listOf(
            "var privacyExpanded by rememberSaveable { mutableStateOf(false) }",
            "var expandedLibraryId by rememberSaveable { mutableStateOf(\"\") }",
            "var importExpanded by rememberSaveable { mutableStateOf(false) }",
            "var searchExpanded by rememberSaveable { mutableStateOf(false) }",
            "var remoteSyncExpanded by rememberSaveable { mutableStateOf(false) }",
        ).forEach { marker -> assertTrue("Missing $marker", source.contains(marker)) }
        assertTrue(source.contains("BackHandler(enabled = anySectionExpanded)"))
        assertTrue(source.contains("BackHandler(onBack = onBack)"))
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(source).count() >= 4)
        listOf(
            "local_kb_library_expand_action",
            "local_kb_library_collapse_action",
            "local_kb_import_collapsed_hint",
            "local_kb_search_collapsed_hint",
            "local_kb_remote_sync_collapsed_hint",
            "local_kb_local_only_banner_title",
        ).forEach { key -> assertTrue("Missing $key", source.contains("R.string.$key")) }
        assertTrue(source.contains("val expanded = expandedLibraryId == library.id"))
        assertTrue(source.contains("expandedLibraryId = if (expanded) \"\" else library.id"))
    }

    @Test
    fun studyBookCollapsesSectionsAndQuestionAnswersByDefault() {
        val source = source("StudyBookScreen.kt")
        listOf(
            "var privacyExpanded by rememberSaveable { mutableStateOf(false) }",
            "var recommendationsExpanded by rememberSaveable { mutableStateOf(false) }",
            "var manualExpanded by rememberSaveable { mutableStateOf(false) }",
            "var filterExpanded by rememberSaveable { mutableStateOf(false) }",
            "var expandedQuestionId by rememberSaveable { mutableStateOf(\"\") }",
        ).forEach { marker -> assertTrue("Missing $marker", source.contains(marker)) }
        assertTrue(source.contains("BackHandler(enabled = anySectionExpanded)"))
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(source).count() >= 4)
        listOf(
            "study_book_privacy_collapsed_hint",
            "study_book_manual_collapsed_hint",
            "study_book_filter_summary",
            "study_book_question_expand_action",
            "study_book_question_collapse_action",
        ).forEach { key -> assertTrue("Missing $key", source.contains("R.string.$key")) }
        assertTrue(source.contains("expandedQuestionId = if (questionExpanded) \"\" else question.id"))
    }

    @Test
    fun historyAndMockInterviewCollapseSecondarySections() {
        val history = source("InterviewHistoryScreen.kt")
        listOf(
            "history_search_section_title",
            "history_search_section_summary",
            "history_retention_current",
            "history_backup_collapsed_hint",
            "history_settings_privacy_section_title",
        ).forEach { key -> assertTrue("Missing $key", history.contains("R.string.$key")) }
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(history).count() >= 4)
        assertTrue(history.contains("BackHandler(enabled = "))

        val mock = source("MockInterviewScreen.kt")
        listOf(
            "mock_interview_setup_materials_collapsed_hint",
            "mock_interview_setup_style_collapsed_hint",
        ).forEach { key -> assertTrue("Missing $key", mock.contains("R.string.$key")) }
        assertTrue(mock.contains("private fun MockCollapsibleSectionCard("))
        assertTrue(Regex("MockCollapsibleSectionCard\\(").findAll(mock).count() >= 4)
    }

    @Test
    fun secondaryPagesCollapseSummaryCardsAndKeepBackHandling() {
        val secondary = source("SchemeBSecondaryPages.kt")
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(secondary).count() >= 8)
        assertTrue(secondary.contains("resumeExpanded"))
        assertTrue(secondary.contains("jdExpanded"))
        assertTrue(secondary.contains("projectsExpanded"))
        assertTrue(secondary.contains("permissionsExpanded"))
        assertTrue(secondary.contains("adbExpanded"))
        assertTrue(secondary.contains("modelExpanded"))
        assertTrue(secondary.contains("mediaExpanded"))
        assertTrue(secondary.contains("diagRecExpanded"))

        val model = source("SchemeBModelConfigScreen.kt")
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(model).count() >= 3)
        listOf(
            "ui_b_model_vision_declare_summary_on",
            "ui_b_model_vision_declare_summary_off",
            "ui_b_settings_general_summary",
            "ui_b_settings_remote_on",
            "ui_b_settings_remote_off",
        ).forEach { key -> assertTrue("Missing $key", model.contains("R.string.$key")) }

        val screenshot = source("ScreenshotQaScreen.kt")
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(screenshot).count() >= 3)
        assertTrue(screenshot.contains("screenshot_qa_privacy_summary"))

        val vocabulary = source("TechnicalVocabularyScreen.kt")
        assertTrue(Regex("SchemeBCollapsibleCard\\(").findAll(vocabulary).count() >= 3)
        listOf(
            "tech_vocab_more_tools_title",
            "tech_vocab_more_tools_hint",
            "tech_vocab_pending_summary",
            "tech_vocab_provenance_collapsed_hint",
        ).forEach { key -> assertTrue("Missing $key", vocabulary.contains("R.string.$key")) }

        assertTrue(source("VoiceprintSettingsCard.kt").contains("SchemeBCollapsibleCard("))
        assertTrue(source("ConfigMigrationCard.kt").contains("SchemeBCollapsibleCard("))
    }

    @Test
    fun compactionStringsArePairedAndAllReferencedKeysExist() {
        val en = stringKeys("values")
        val zh = stringKeys("values-zh-rCN")
        assertEquals(en, zh)
        assertTrue(en.containsAll(setOf(
            "ui_section_state_expanded",
            "ui_section_state_collapsed",
            "local_kb_local_only_banner_title",
            "local_kb_library_expand_action",
            "local_kb_library_collapse_action",
            "study_book_filter_summary",
            "study_book_question_expand_action",
            "study_book_question_collapse_action",
            "history_search_section_title",
            "history_retention_current",
            "mock_interview_setup_materials_collapsed_hint",
            "ui_b_model_vision_declare_summary_on",
            "ui_b_settings_general_summary",
            "config_migration_collapsed_hint",
            "screenshot_qa_privacy_summary",
            "tech_vocab_more_tools_title",
        )))
        val changedSources = listOf(
            "LocalKnowledgeScreen.kt",
            "StudyBookScreen.kt",
            "InterviewHistoryScreen.kt",
            "MockInterviewScreen.kt",
            "SchemeBModelConfigScreen.kt",
            "SchemeBSecondaryPages.kt",
            "ScreenshotQaScreen.kt",
            "TechnicalVocabularyScreen.kt",
            "VoiceprintSettingsCard.kt",
            "ConfigMigrationCard.kt",
        )
        val referenced = changedSources.flatMap { name ->
            Regex("R\\.string\\.([a-z0-9_]+)").findAll(source(name)).map { it.groupValues[1] }.toList()
        }.toSet()
        val missing = referenced - en
        assertTrue("Missing strings: $missing", missing.isEmpty())
    }

    @Test
    fun readmesAndPreviewNotesDocumentFallbackAndCompaction() {
        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        assertTrue(zhReadme.contains("releases.atom"))
        assertTrue(zhReadme.contains("官方 `github.com` 降级通道"))
        assertTrue(zhReadme.contains("默认仅显示紧凑摘要卡"))
        assertTrue(enReadme.contains("releases.atom"))
        assertTrue(enReadme.contains("Official `github.com` fallback channel"))
        assertTrue(enReadme.contains("defaults to a compact summary card"))
        assertTrue(readme("docs/USAGE.zh-CN.md").contains("releases.atom"))
        assertTrue(readme("docs/USAGE.en.md").contains("releases.atom"))
        val notes = readme("docs/design/ui-b/question-bank-cards/NOTES.md")
        assertTrue(notes.contains("not a real Compose"))
        assertTrue(notes.contains("UI compaction"))
        val preview = readme("docs/design/ui-b/question-bank-cards/preview.html")
        assertTrue(preview.contains("不是真实 Compose 截图"))
        assertTrue(preview.contains("UI 收敛改造"))
    }

    private fun source(path: String): String = listOf(
        File("src/main/java/com/interviewassistant/android/$path"),
        File("app/src/main/java/com/interviewassistant/android/$path"),
    ).firstOrNull { it.isFile }?.readText() ?: error("$path not found")

    private fun readme(name: String): String = listOf(File("../$name"), File(name))
        .firstOrNull { it.isFile }?.readText() ?: error("$name not found")

    private fun stringKeys(dir: String): Set<String> {
        val root = listOf(File("src/main/res/$dir"), File("app/src/main/res/$dir"))
            .firstOrNull { it.isDirectory } ?: error("$dir not found")
        return root.listFiles { file -> file.extension == "xml" }
            ?.flatMap { file ->
                Regex("<string name=\"([^\"]+)\"").findAll(file.readText()).map { it.groupValues[1] }.toList()
            }
            ?.toSet()
            ?: error("$dir has no xml strings")
    }
}
