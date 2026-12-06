package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrJdProcessingTest {
    @Test
    fun longScreenshotSlicesStayInReadingOrderAndOverlap() {
        assertEquals(
            listOf(0 until 1000, 800 until 1800, 1600 until 2400),
            ocrSliceRanges(imageHeight = 2400, sliceHeight = 1000, overlap = 200),
        )
    }

    @Test
    fun uprightSlicesMapToRawBoundsForAllEightExifOrientations() {
        val first = 50..149
        val second = 250..349

        assertEquals(OcrSliceBounds(0, 50, 400, 150), rawBoundsForUprightSlice(1, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 50, 400, 150), rawBoundsForUprightSlice(2, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 850, 400, 950), rawBoundsForUprightSlice(3, 400, 1000, first))
        assertEquals(OcrSliceBounds(0, 850, 400, 950), rawBoundsForUprightSlice(4, 400, 1000, first))
        assertEquals(OcrSliceBounds(50, 0, 150, 1000), rawBoundsForUprightSlice(5, 400, 1000, first))
        assertEquals(OcrSliceBounds(50, 0, 150, 1000), rawBoundsForUprightSlice(6, 400, 1000, first))
        assertEquals(OcrSliceBounds(250, 0, 350, 1000), rawBoundsForUprightSlice(7, 400, 1000, first))
        assertEquals(OcrSliceBounds(250, 0, 350, 1000), rawBoundsForUprightSlice(8, 400, 1000, first))

        val firstMirrored270 = rawBoundsForUprightSlice(7, 400, 1000, first)
        val secondMirrored270 = rawBoundsForUprightSlice(7, 400, 1000, second)
        assertTrue(secondMirrored270.left < firstMirrored270.left)
    }

    @Test
    fun adjacentSlicesRemoveRepeatedBoundaryLines() {
        assertEquals(
            "岗位职责\n负责后端开发\n任职要求\n熟悉 Kotlin",
            mergeOcrSliceText("岗位职责\n负责后端开发\n任职要求", "任职要求\n熟悉 Kotlin"),
        )
    }

    @Test
    fun overlappingSlicesRemoveRepeatedLinesEvenWhenOcrAddsLinesBeforeThem() {
        assertEquals(
            "岗位职责\n负责后端开发\n任职要求\n新片段识别到的唯一内容",
            mergeOcrSliceText(
                "岗位职责\n负责后端开发\n任职要求",
                "任职要求\n负责后端开发\n新片段识别到的唯一内容",
            ),
        )
    }

    @Test
    fun overlappingSlicesRemoveSlightlyDifferentOcrRenderingOfTheSameLongLine() {
        assertEquals(
            "持续优化系统性能并参与生产问题分祈和技术改进。",
            mergeOcrSliceText(
                "持续优化系统性能并参与生产问题分祈和技术改进。",
                "|与生产问題分析和技术改进。",
            ),
        )
    }

    @Test
    fun isolatedSingleHanSliceFragmentIsDiscardedWithoutRemovingNormalEnglishTerms() {
        assertEquals("企业级 REST API\n下一段内容", cleanOcrText("企业级 REST API\n|线。\n下一段内容"))
    }

    @Test
    fun slightlyMisrecognizedJobDetailsHeadingStillSeparatesJobCardFromDescription() {
        assertEquals(
            "·负责后端系统设计并维护服务。\n任职要求\n·熟悉 Kotlin。",
            removeRecruitingScreenshotChrome(
                "全栈开发\n20-29K·13薪\n徐女士\n职位详婧\n招聘 HR\n更多相似职位>\n" +
                    "·负责后端系统设计并维护服务。\n任职要求\n·熟悉 Kotlin。",
            ),
        )
    }

    @Test
    fun emptyAndWhitespaceOnlyLinesAreDiscarded() {
        assertEquals("Java\n中文沟通", cleanOcrText("  \nJava  \n \t\n中文沟通\n"))
        assertTrue(cleanOcrText(" \n\t ").isEmpty())
    }

    @Test
    fun mixedChineseRecognitionRemainsPrimaryInsteadOfAppendingLatinNoise() {
        assertEquals(
            "职责\n• 使用 Kotlin 和 REST API",
            combineOcrScripts("职责\n• 使用 Kotlin 和 REST API", "10ÆE AA\nk409 155\nELRaRS REST APl.\nBackend Engineer"),
        )
    }

    @Test
    fun latinRecognizerRemainsAvailableForEnglishOnlyImages() {
        assertEquals(
            "Backend Engineer\n• Build REST APIs with Kotlin",
            combineOcrScripts("", "Backend Engineer\n• Build REST APIs with Kotlin"),
        )
    }

    @Test
    fun syntheticMixedRecruitingScreenshotKeepsExpectedSectionCountsAndOrder() {
        val chinese = listOf(
            "全栈开发",
            "20-29K·13薪",
            "徐女士",
            "职位详情",
            "徐女士",
            "招聘 HR",
            "更多相似职位>",
            "职责",
            "• 设计可扩展的后端系统",
            "• 评审方案和关键技术决策",
            "• 使用 Java、Spring Boot、Python、Django 和 REST API 开发服务",
            "• 建设微服务治理、认证和数据访问能力",
            "• 指导团队解决技术问题",
            "• 协作推进需求、开发和上线",
            "• 优化性能并分析生产问题",
            "要求",
            "• 具备扎实的软件工程基础",
            "• 熟悉 Java、Spring Boot、Python 和 Django",
            "• 熟悉 MySQL 和 SQL 优化",
            "• 熟悉 Redis 和 Elasticsearch",
            "• 了解 Kafka 消息队列",
            "• 熟悉 Docker、Kubernetes 和 CI/CD",
            "• 具备系统设计和故障排查能力",
            "• 重视代码质量、测试和 Code Review",
            "• 具备沟通协作和团队指导能力",
            "加分项",
            "• 有大型企业或金融行业经验",
        ).joinToString("\n")
        val latinNoise = "10ÆE AA\nk409 155\nELRaRS REST APl.\n持优化系统性能\nJava / Spring Boot at Python / Django"

        val result = combineOcrImageSlices(listOf(OcrScriptResult(chinese, latinNoise)))
        val lines = result.lines()
        val duties = sectionBulletCount(lines, "职责", "要求")
        val requirements = sectionBulletCount(lines, "要求", "加分项")
        val bonus = sectionBulletCount(lines, "加分项", null)

        assertEquals(7, duties)
        assertEquals(9, requirements)
        assertEquals(1, bonus)
        assertTrue(result.indexOf("职责") < result.indexOf("要求"))
        assertTrue(result.indexOf("要求") < result.indexOf("加分项"))
        assertTrue(result.indexOf("加分项") < result.indexOf("有大型企业"))
        assertFalse(result.contains("10ÆE AA"))
        assertFalse(result.contains("k409 155"))
        assertFalse(result.contains("ELRaRS"))
        assertFalse(result.contains("持优化系统性能"))
        assertEquals(1, result.lines().count { it.contains("优化性能并分析生产问题") })
        assertFalse(result.contains("20-29K"))
        assertFalse(result.contains("徐女士"))
        assertFalse(result.contains("更多相似职位"))
    }

    @Test
    fun latinRecognizerAlternateRenderingDoesNotRepeatTermsAlreadyReadInChineseLine() {
        assertEquals(
            "岗位要求：熟悉 Java、Kotlin 和 MySQL",
            combineOcrScripts(
                "岗位要求：熟悉 Java、Kotlin 和 MySQL",
                "R: Z Java, Kotlin žg MySQL",
            ),
        )
    }

    @Test
    fun cancelledOrSupersededRequestCannotApplyItsResult() {
        assertFalse(canApplyOcrResult(requestId = 4, currentRequestId = 5, cancelled = false))
        assertFalse(canApplyOcrResult(requestId = 5, currentRequestId = 5, cancelled = true))
        assertTrue(canApplyOcrResult(requestId = 5, currentRequestId = 5, cancelled = false))
    }

    @Test
    fun explicitAppendAndReplacePreserveExistingValueUntilChosen() {
        assertEquals("Existing JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.PREVIEW))
        assertEquals("Existing JD\n\nNew JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.APPEND))
        assertEquals("New JD", applyOcrJd("Existing JD", "New JD", JdImportChoice.REPLACE))
    }

    private fun sectionBulletCount(lines: List<String>, heading: String, nextHeading: String?): Int {
        val start = lines.indexOf(heading)
        val end = nextHeading?.let(lines::indexOf)?.takeIf { it > start } ?: lines.size
        return lines.subList(start + 1, end).count { it.startsWith("• ") }
    }
}
