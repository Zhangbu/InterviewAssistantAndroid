package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

internal data class ParsedPdfPage(val pageNumber: Int, val text: String)

internal interface KnowledgePdfExtractor {
    fun extractPages(bytes: ByteArray): List<ParsedPdfPage>
}

internal data class LocalKnowledgeParsed(
    val sourceType: KnowledgeSourceType,
    val content: ParsedKnowledgeContent,
)

internal object KnowledgeChunker {
    fun chunk(documentId: String, sections: List<KnowledgeSection>): List<KnowledgeChunk> {
        val chunks = ArrayList<KnowledgeChunk>()
        var globalIndex = 0
        for (section in sections) {
            val normalizedText = normalizeSectionText(section.text)
            if (normalizedText.isBlank()) continue
            val heading = section.heading.trim().replace(Regex("\\s+"), " ").take(160)
            val pieces = splitSectionIntoPieces(normalizedText, KnowledgeTextLimits.TARGET_CHUNK_CHARS)
            if (pieces.isEmpty()) continue
            val bodyChunks = ArrayList<Pair<String, IntRange>>()
            var current = StringBuilder()
            var currentStart = pieces.first().second.first
            var currentEnd = currentStart
            fun flush() {
                val text = current.toString().trim()
                if (text.isNotBlank()) bodyChunks.add(text to (currentStart..currentEnd))
                current = StringBuilder()
            }
            for ((piece, range) in pieces) {
                if (current.isNotEmpty() && current.length + 1 + piece.length > KnowledgeTextLimits.TARGET_CHUNK_CHARS) {
                    val overlap = overlapTail(current.toString())
                    flush()
                    if (overlap.isNotBlank()) {
                        current.append(overlap)
                    }
                    currentStart = range.first
                    currentEnd = range.last
                }
                if (current.isNotEmpty() && !current.endsWith("\n")) current.append('\n')
                if (current.isEmpty()) currentStart = range.first
                current.append(piece)
                currentEnd = range.last
            }
            flush()
            val baseLocator = section.locator.trim().ifBlank {
                when {
                    section.page != null -> "第${section.page}页"
                    heading.isNotBlank() -> "章节：$heading"
                    else -> "正文"
                }
            }
            for ((body, range) in bodyChunks) {
                if (chunks.size >= KnowledgeTextLimits.MAX_CHUNKS_PER_DOCUMENT) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.TOO_LARGE,
                        "文档切片数量超过 ${KnowledgeTextLimits.MAX_CHUNKS_PER_DOCUMENT} 个上限，请拆分文档后导入。",
                    )
                }
                val prefix = if (heading.isNotBlank() && !body.startsWith(heading)) "$heading\n" else ""
                val chunkText = (prefix + body).trim().take(KnowledgeTextLimits.MAX_CHUNK_CHARS + 160)
                if (chunkText.isBlank()) continue
                val locator = "$baseLocator · 片段 ${globalIndex + 1}"
                val chunkId = "$documentId#${globalIndex}"
                chunks.add(
                    KnowledgeChunk(
                        id = chunkId,
                        chunkIndex = globalIndex,
                        heading = heading,
                        locator = locator,
                        text = chunkText,
                        page = section.page,
                        charStart = range.first,
                        charEnd = range.last,
                        attribution = section.attribution.trim().take(400),
                    ),
                )
                globalIndex += 1
            }
        }
        return chunks
    }

    private fun normalizeSectionText(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("\\u0000+"), "")
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

    private fun splitSectionIntoPieces(text: String, maxPieceChars: Int): List<Pair<String, IntRange>> {
        val safeMax = maxPieceChars.coerceAtLeast(120)
        val paragraphs = ArrayList<Pair<String, IntRange>>()
        val paragraphRegex = Regex("\\n{2,}")
        var cursor = 0
        var lastEnd = 0
        val matches = paragraphRegex.findAll(text).toList()
        val boundaries = ArrayList<Pair<Int, Int>>()
        matches.forEach { match ->
            boundaries.add(lastEnd to match.range.first)
            lastEnd = match.range.last + 1
        }
        boundaries.add(lastEnd to text.length)
        for ((start, end) in boundaries) {
            if (start >= end) continue
            var sliceStart = start
            while (sliceStart < end) {
                var sliceEnd = minOf(sliceStart + safeMax, end)
                if (sliceEnd < end) {
                    val candidate = text.substring(sliceStart, sliceEnd)
                    val breakAt = lastSentenceBoundary(candidate)
                    if (breakAt > safeMax / 3) sliceEnd = sliceStart + breakAt
                }
                val piece = text.substring(sliceStart, sliceEnd).trim()
                if (piece.isNotBlank()) paragraphs.add(piece to (sliceStart..sliceEnd))
                sliceStart = sliceEnd
                while (sliceStart < end && text[sliceStart] == '\n') sliceStart += 1
            }
        }
        return paragraphs
    }

    private fun lastSentenceBoundary(text: String): Int {
        val delimiters = charArrayOf('。', '！', '？', '.', '!', '?', '；', ';', '\n')
        for (index in text.indices.reversed()) {
            if (text[index] in delimiters) return index + 1
        }
        return -1
    }

    private fun overlapTail(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val max = KnowledgeTextLimits.CHUNK_OVERLAP_CHARS
        if (trimmed.length <= max) return ""
        val candidate = trimmed.takeLast(max)
        val boundary = candidate.indexOfFirst { it == '\n' || it == '。' || it == '.' }.let { index ->
            if (index >= 0 && index < candidate.length - 12) index + 1 else 0
        }
        return candidate.substring(boundary).trim()
    }
}

internal object KnowledgeDocumentParser {
    private const val MAX_JSON_FLATTEN_DEPTH = 64

    fun sourceTypeForFileName(fileName: String): KnowledgeSourceType {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (extension) {
            "pdf" -> KnowledgeSourceType.PDF
            "docx" -> KnowledgeSourceType.WORD
            "doc" -> throw KnowledgeImportException(
                KnowledgeImportFailure.UNSUPPORTED_FORMAT,
                "暂不支持旧版 .doc Word 文件，请另存为 .docx 后导入。",
            )
            "txt" -> KnowledgeSourceType.TEXT
            "md", "markdown" -> KnowledgeSourceType.MARKDOWN
            "json" -> KnowledgeSourceType.JSON
            else -> throw KnowledgeImportException(
                KnowledgeImportFailure.UNSUPPORTED_FORMAT,
                "仅支持 PDF、DOCX、TXT、Markdown 和 JSON 文档。",
            )
        }
    }

    fun parseLocalFile(
        fileName: String,
        bytes: ByteArray,
        pdfExtractor: KnowledgePdfExtractor? = null,
    ): LocalKnowledgeParsed {
        val sourceType = sourceTypeForFileName(fileName)
        if (bytes.isEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "文件为空，未导入。")
        }
        if (bytes.size > KnowledgeTextLimits.MAX_LOCAL_FILE_BYTES) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.TOO_LARGE,
                "文件超过 ${KnowledgeTextLimits.MAX_LOCAL_FILE_BYTES / (1024 * 1024)} MB 限制。",
            )
        }
        val baseTitle = fileName.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.').ifBlank { fileName }.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
        val content = when (sourceType) {
            KnowledgeSourceType.PDF -> parsePdf(baseTitle, bytes, pdfExtractor)
            KnowledgeSourceType.WORD -> parseDocx(baseTitle, bytes)
            KnowledgeSourceType.TEXT -> parsePlainText(baseTitle, decodeTextBytes(bytes), "text")
            KnowledgeSourceType.MARKDOWN -> parseMarkdown(baseTitle, decodeTextBytes(bytes), "markdown")
            KnowledgeSourceType.JSON -> parseJson(baseTitle, decodeTextBytes(bytes))
            else -> throw KnowledgeImportException(KnowledgeImportFailure.UNSUPPORTED_FORMAT, "不支持的文档格式。")
        }
        validateParsedContent(content)
        return LocalKnowledgeParsed(sourceType, content)
    }

    fun parsePlainText(title: String, text: String, format: String): ParsedKnowledgeContent {
        val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "没有提取到正文内容。")
        }
        return ParsedKnowledgeContent(
            suggestedTitle = title.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "文本资料" },
            sections = listOf(KnowledgeSection(text = normalized)),
            metadata = mapOf("format" to format),
            originalChars = normalized.length,
        )
    }

    fun parseMarkdown(title: String, markdown: String, format: String = "markdown"): ParsedKnowledgeContent {
        val normalized = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "没有提取到 Markdown 正文内容。")
        }
        val lines = normalized.lines()
        val sections = ArrayList<KnowledgeSection>()
        val currentBody = StringBuilder()
        var currentHeading = ""
        var currentHeadingLine = -1
        var inCodeBlock = false
        fun flush(endLine: Int) {
            val text = currentBody.toString().trim()
            if (text.isNotBlank()) {
                sections.add(
                    KnowledgeSection(
                        heading = currentHeading,
                        text = text,
                        locator = if (currentHeading.isNotBlank()) {
                            "章节：$currentHeading"
                        } else if (currentHeadingLine >= 0) "第 ${currentHeadingLine + 1} 行" else "正文",
                    ),
                )
            }
            currentBody.clear()
            currentHeading = ""
            currentHeadingLine = -1
        }
        lines.forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) inCodeBlock = !inCodeBlock
            val headingMatch = if (!inCodeBlock) Regex("^(#{1,6})\\s+(.+?)\\s*#*$").find(trimmed) else null
            if (headingMatch != null) {
                flush(index)
                currentHeading = headingMatch.groupValues[2].trim().take(160)
                currentHeadingLine = index
            } else {
                if (currentBody.isNotEmpty()) currentBody.append('\n')
                currentBody.append(line)
            }
        }
        flush(lines.size)
        if (sections.isEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "没有提取到 Markdown 正文内容。")
        }
        val firstHeading = sections.firstOrNull { it.heading.isNotBlank() }?.heading
        val resolvedTitle = if (title.isBlank() || title == "README") firstHeading ?: title else title
        return ParsedKnowledgeContent(
            suggestedTitle = resolvedTitle.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sections = sections,
            metadata = mapOf("format" to format, "headingCount" to sections.count { it.heading.isNotBlank() }.toString()),
            originalChars = normalized.length,
        )
    }

    fun parseJson(title: String, rawJson: String): ParsedKnowledgeContent {
        val cleaned = rawJson.removePrefix("\uFEFF").trim()
        if (cleaned.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "JSON 文件为空，未导入。")
        }
        val root: Any = try {
            if (cleaned.startsWith("[")) JSONArray(cleaned) else JSONObject(cleaned)
        } catch (error: JSONException) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "JSON 解析失败：文件不是有效 JSON。")
        }
        if (root is JSONObject && isExampleQuestionBank(root)) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "格式示例文件 docs/example.json 不计入正式题库，未导入。",
            )
        }
        if (root is JSONObject && root.opt("questions") is JSONArray) {
            return parseQuestionBank(title, root)
        }
        val flattened = ArrayList<String>()
        flattenJson(root, "root", 0, flattened)
        val text = flattened.joinToString("\n").trim()
        if (text.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "JSON 中没有可检索的文本内容。")
        }
        return ParsedKnowledgeContent(
            suggestedTitle = title.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS).ifBlank { "JSON 数据" },
            sections = listOf(KnowledgeSection(heading = "", text = text, locator = "JSON 正文")),
            metadata = mapOf("format" to "generic-json"),
            originalChars = text.length,
        )
    }

    private fun isExampleQuestionBank(root: JSONObject): Boolean {
        val bankId = root.optString("bankId").trim().lowercase(Locale.ROOT)
        val title = root.optString("title").trim()
        return bankId == "example-zh-cn" || bankId == "example" ||
            title.contains("格式示例") || title.contains("不计入正式题量", ignoreCase = true)
    }

    private fun parseQuestionBank(fileTitle: String, root: JSONObject): ParsedKnowledgeContent {
        val questions = root.getJSONArray("questions")
        if (questions.length() == 0) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "JSON 题库不包含任何题目。")
        }
        val bankId = root.optString("bankId").trim()
        val bankTitle = root.optString("title").trim()
        val language = root.optString("language").trim()
        val schemaVersion = root.optInt("schemaVersion", -1)
        val version = root.optInt("version", -1)
        val licenses = LinkedHashSet<String>()
        root.optString("license").trim().takeIf(String::isNotBlank)?.let(licenses::add)
        val sections = ArrayList<KnowledgeSection>()
        for (index in 0 until questions.length()) {
            val item = questions.optJSONObject(index)
                ?: throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "JSON 题库第 ${index + 1} 题格式无效。",
                )
            val question = item.optString("question").trim()
            val answer = item.optString("answer").trim()
            if (question.isBlank() || answer.isBlank()) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "JSON 题库第 ${index + 1} 题缺少 question 或 answer。",
                )
            }
            val id = item.optString("id").trim()
            val type = item.optString("type").trim()
            val difficulty = item.optString("difficulty").trim()
            val tags = readStringArray(item.optJSONArray("tags"))
            val aliases = readStringArray(item.optJSONArray("aliases"))
            val keyPoints = readStringArray(item.optJSONArray("keyPoints"))
            val followUps = readStringArray(item.optJSONArray("followUps"))
            val references = readStringArray(item.optJSONArray("references"))
            val source = item.optJSONObject("source")
            val sourceKind = source?.optString("kind")?.trim().orEmpty()
            val sourceLicense = source?.optString("license")?.trim().orEmpty()
            if (sourceKind.isNotBlank() && sourceKind != "original" && sourceLicense.isNotBlank()) {
                licenses.add(sourceLicense)
            }
            val attribution = buildString {
                if (sourceKind.isNotBlank() && sourceKind != "original") {
                    val sourceTitle = source?.optString("title")?.trim().orEmpty()
                    val sourceUrl = source?.optString("url")?.trim().orEmpty()
                    val sourceLicense = source?.optString("license")?.trim().orEmpty()
                    val sourceAttribution = source?.optString("attribution")?.trim().orEmpty()
                    append("来源：")
                    append(sourceTitle.ifBlank { sourceKind }.take(160))
                    if (sourceLicense.isNotBlank()) append(" · 许可：").append(sourceLicense.take(80))
                    if (sourceUrl.isNotBlank()) append(" · ").append(sourceUrl.take(240))
                    if (sourceAttribution.isNotBlank()) append(" · ").append(sourceAttribution.take(160))
                }
            }
            val text = buildString {
                append("问题：").append(question)
                if (aliases.isNotEmpty()) append("\n同义问法：").append(aliases.joinToString("；"))
                append("\n答案：").append(answer)
                if (keyPoints.isNotEmpty()) append("\n要点：\n- ").append(keyPoints.joinToString("\n- "))
                if (followUps.isNotEmpty()) append("\n追问：\n- ").append(followUps.joinToString("\n- "))
                if (references.isNotEmpty()) append("\n参考链接：\n- ").append(references.joinToString("\n- "))
                if (attribution.isNotBlank()) append("\n").append(attribution)
            }
            val locator = buildString {
                append("题目 #").append(index + 1)
                if (id.isNotBlank()) append(" (").append(id.take(80)).append(")")
                if (type.isNotBlank()) append(" · ").append(type.take(40))
                if (difficulty.isNotBlank()) append(" · ").append(difficulty.take(20))
                if (tags.isNotEmpty()) append(" · 标签：").append(tags.joinToString(","))
            }
            sections.add(
                KnowledgeSection(
                    heading = question.take(180),
                    text = text,
                    locator = locator,
                    attribution = attribution,
                ),
            )
        }
        val resolvedTitle = bankTitle.ifBlank { bankId }.ifBlank { fileTitle }
            .take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
        return ParsedKnowledgeContent(
            suggestedTitle = resolvedTitle,
            sections = sections,
            metadata = mapOf(
                "format" to "question-bank-json",
                "schemaVersion" to schemaVersion.toString(),
                "bankId" to bankId,
                "language" to language,
                "version" to version.toString(),
                "questionCount" to questions.length().toString(),
            ),
            license = licenses.joinToString(", ").take(200),
            originalChars = sections.sumOf { it.text.length },
        )
    }

    private fun readStringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).trim().takeIf(String::isNotBlank)
        }
    }

    private fun flattenJson(value: Any?, path: String, depth: Int, output: MutableList<String>) {
        if (depth > MAX_JSON_FLATTEN_DEPTH) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "JSON 嵌套层级超过 $MAX_JSON_FLATTEN_DEPTH 层，无法完整解析。",
            )
        }
        when (value) {
            null, JSONObject.NULL -> Unit
            is JSONObject -> {
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "schemaVersion" || key == "bankId" || key == "language") continue
                    flattenJson(value.opt(key), "$path.$key", depth + 1, output)
                }
            }
            is JSONArray -> {
                for (index in 0 until value.length()) {
                    flattenJson(value.opt(index), "$path[$index]", depth + 1, output)
                }
            }
            is String -> {
                val trimmed = value.trim()
                if (trimmed.isNotBlank()) output.add("${path.removePrefix("root.")}: $trimmed")
            }
            is Number, is Boolean -> output.add("${path.removePrefix("root.")}: $value")
        }
    }

    private fun parsePdf(
        title: String,
        bytes: ByteArray,
        extractor: KnowledgePdfExtractor?,
    ): ParsedKnowledgeContent {
        if (extractor == null) {
            throw KnowledgeImportException(KnowledgeImportFailure.UNSUPPORTED_FORMAT, "当前环境未配置 PDF 解析器。")
        }
        val pages = try {
            extractor.extractPages(bytes)
        } catch (error: KnowledgeImportException) {
            throw error
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "PDF 文件损坏或无法解析。")
        }
        val sections = pages.mapNotNull { page ->
            val text = page.text.replace("\r\n", "\n").replace('\r', '\n').trim()
            if (text.isBlank()) null else KnowledgeSection(
                heading = "第 ${page.pageNumber} 页",
                text = text,
                page = page.pageNumber,
                locator = "第${page.pageNumber}页",
            )
        }
        if (sections.isEmpty()) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.EMPTY_CONTENT,
                "未从 PDF 提取到可复制文字（扫描版 PDF 暂不支持 OCR）。",
            )
        }
        return ParsedKnowledgeContent(
            suggestedTitle = title.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sections = sections,
            metadata = mapOf("format" to "pdf", "pageCount" to pages.size.toString()),
            originalChars = sections.sumOf { it.text.length },
        )
    }

    private fun parseDocx(title: String, bytes: ByteArray): ParsedKnowledgeContent {
        val documentXml = try {
            readZipEntry(bytes, "word/document.xml", 12 * 1024 * 1024)
        } catch (error: KnowledgeImportException) {
            throw error
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "DOCX 文件损坏或格式不受支持。")
        } ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "DOCX 文件缺少 word/document.xml。")
        val paragraphs: List<Pair<String, Boolean>> = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(documentXml))
            val result = ArrayList<Pair<String, Boolean>>()
            collectDocxParagraphs(document.documentElement, result)
            result
        } catch (error: KnowledgeImportException) {
            throw error
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "DOCX 正文解析失败。")
        }
        val sections = ArrayList<KnowledgeSection>()
        val currentBody = StringBuilder()
        var currentHeading = ""
        val hasHeadingStyles = paragraphs.any { it.second }
        if (hasHeadingStyles) {
            paragraphs.forEach { (text, isHeading) ->
                if (isHeading) {
                    if (currentBody.isNotBlank()) {
                        sections.add(
                            KnowledgeSection(
                                heading = currentHeading,
                                text = currentBody.toString().trim(),
                                locator = if (currentHeading.isNotBlank()) "章节：$currentHeading" else "正文",
                            ),
                        )
                        currentBody.clear()
                    }
                    currentHeading = text.take(160)
                } else {
                    if (currentBody.isNotEmpty()) currentBody.append('\n')
                    currentBody.append(text)
                }
            }
            if (currentBody.isNotBlank()) {
                sections.add(
                    KnowledgeSection(
                        heading = currentHeading,
                        text = currentBody.toString().trim(),
                        locator = if (currentHeading.isNotBlank()) "章节：$currentHeading" else "正文",
                    ),
                )
            }
        } else {
            val text = paragraphs.joinToString("\n") { it.first }.trim()
            if (text.isNotBlank()) sections.add(KnowledgeSection(heading = "", text = text, locator = "Word 正文"))
        }
        if (sections.isEmpty() || sections.all { it.text.isBlank() }) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "DOCX 未提取到正文内容。")
        }
        return ParsedKnowledgeContent(
            suggestedTitle = title.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sections = sections,
            metadata = mapOf("format" to "docx", "paragraphCount" to paragraphs.size.toString()),
            originalChars = sections.sumOf { it.text.length },
        )
    }

    private fun collectDocxParagraphs(node: Node, output: MutableList<Pair<String, Boolean>>) {
        if (node is Element && node.localName == "p") {
            val text = extractDocxParagraphText(node).replace(Regex("[ \\t]+"), " ").trim()
            if (text.isNotBlank()) {
                val style = findDescendantAttribute(node, "pStyle", "val").orEmpty()
                val outline = findDescendantAttribute(node, "outlineLvl", "val").orEmpty()
                val isHeading = style.contains("Heading", ignoreCase = true) ||
                    style.contains("Title", ignoreCase = true) ||
                    style.contains("标题") || outline.isNotBlank()
                output.add(text to isHeading)
            }
            return
        }
        val children = node.childNodes
        for (index in 0 until children.length) {
            collectDocxParagraphs(children.item(index), output)
        }
    }

    private fun extractDocxParagraphText(node: Node): String {
        val builder = StringBuilder()
        fun visit(current: Node) {
            if (current is Element) {
                when (current.localName) {
                    "t" -> builder.append(current.textContent ?: "")
                    "tab" -> builder.append('\t')
                    "br", "cr" -> builder.append('\n')
                }
            }
            val children = current.childNodes
            for (index in 0 until children.length) visit(children.item(index))
        }
        visit(node)
        return builder.toString()
    }

    private fun findDescendantAttribute(node: Node, localName: String, attributeLocalName: String): String? {
        if (node is Element && node.localName == localName) {
            val attributes = node.attributes
            for (index in 0 until attributes.length) {
                val attribute = attributes.item(index)
                if (attribute.localName == attributeLocalName || attribute.nodeName.endsWith(":$attributeLocalName")) {
                    return attribute.nodeValue
                }
            }
        }
        val children = node.childNodes
        for (index in 0 until children.length) {
            val found = findDescendantAttribute(children.item(index), localName, attributeLocalName)
            if (found != null) return found
        }
        return null
    }

    private fun readZipEntry(bytes: ByteArray, entryName: String, limit: Int): ByteArray? =
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == entryName) return@use readLimited(zip, limit)
            }
            null
        }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > limit) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "文档内部正文超过大小限制。")
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun decodeTextBytes(bytes: ByteArray): String {
        val text = when {
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            else -> String(bytes, Charsets.UTF_8)
        }
        return text.removePrefix("\uFEFF").replace("\u0000", "")
    }

    private fun validateParsedContent(content: ParsedKnowledgeContent) {
        if (content.sections.none { it.text.isNotBlank() }) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "没有提取到正文内容。")
        }
    }
}

internal object KnowledgeHtmlExtractor {
    private val titleRegex = Regex("(?is)<title[^>]*>(.*?)</title>")
    private val headingRegex = Regex("(?is)<h([1-6])[^>]*>(.*?)</h\\1>")
    private val sourceSectionPatterns = listOf(
        Regex("(?is)<!--.*?-->"),
        Regex("(?is)<script\\b[^>]*>.*?</script\\s*>"),
        Regex("(?is)<style\\b[^>]*>.*?</style\\s*>"),
        Regex("(?is)<noscript\\b[^>]*>.*?</noscript\\s*>"),
        Regex("(?is)<svg\\b[^>]*>.*?</svg\\s*>"),
        Regex("(?is)<nav\\b[^>]*>.*?</nav\\s*>"),
        Regex("(?is)<header\\b[^>]*>.*?</header\\s*>"),
        Regex("(?is)<footer\\b[^>]*>.*?</footer\\s*>"),
        Regex("(?is)<aside\\b[^>]*>.*?</aside\\s*>"),
        Regex("(?is)<form\\b[^>]*>.*?</form\\s*>"),
    )
    private val scriptBlockPattern = Regex("(?is)<(script|style|noscript|svg)[^>]*>.*?</\\1\\s*>")
    private val blockBreakPattern = Regex(
        "(?i)<(?:/p|/div|/li|/tr|/section|/article|/main|/blockquote|/pre|br\\s*/?|hr\\s*/?)>",
    )
    private val tagPattern = Regex("(?is)<[^>]+>")

    fun extract(html: String, fallbackTitle: String): ParsedKnowledgeContent {
        val normalizedHtml = html.replace("\r\n", "\n").replace('\r', '\n')
        val titleMatch = titleRegex.find(normalizedHtml)?.groupValues?.getOrNull(1)
        val title = decodeEntities(stripTags(titleMatch.orEmpty())).trim()
            .replace(Regex("\\s+"), " ")
            .take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
            .ifBlank { fallbackTitle.trim().take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS) }
            .ifBlank { "网页资料" }
        var cleaned = normalizedHtml
        sourceSectionPatterns.forEach { pattern -> cleaned = pattern.replace(cleaned, " ") }
        cleaned = cleaned.replace(Regex("(?is)<title[^>]*>.*?</title\\s*>"), " ")
        cleaned = headingRegex.replace(cleaned) { match ->
            val headingText = decodeEntities(stripTags(match.groupValues[2])).trim().replace(Regex("\\s+"), " ")
            if (headingText.isBlank()) " " else "\n\n## $headingText\n\n"
        }
        cleaned = blockBreakPattern.replace(cleaned, "\n")
        cleaned = tagPattern.replace(cleaned, " ")
        cleaned = decodeEntities(cleaned)
        cleaned = cleaned.replace('\u00A0', ' ')
        val lines = cleaned.lines().map { line ->
            line.replace(Regex("[ \\t\\f\\u000B]+"), " ").trim()
        }
        val text = buildString {
            var blankRun = 0
            lines.forEach { line ->
                if (line.isBlank()) {
                    blankRun += 1
                } else {
                    if (isNotEmpty() && blankRun > 0) append('\n')
                    append(line).append('\n')
                    blankRun = 0
                }
            }
        }.trim()
        if (text.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "网页未提取到正文内容。")
        }
        return if (Regex("(?m)^##\\s+").containsMatchIn(text)) {
            val parsed = try {
                KnowledgeDocumentParser.parseMarkdown(title, text, "webpage-html")
            } catch (_: Exception) {
                KnowledgeDocumentParser.parsePlainText(title, text, "webpage-html")
            }
            parsed.copy(
                suggestedTitle = title,
                sections = parsed.sections.map { section ->
                    section.copy(attribution = section.attribution.ifBlank { title.take(160) })
                },
            )
        } else {
            ParsedKnowledgeContent(
                suggestedTitle = title,
                sections = listOf(KnowledgeSection(text = text, locator = "网页正文")),
                metadata = mapOf("format" to "webpage-html"),
                originalChars = text.length,
            )
        }
    }

    fun decodeEntities(input: String): String {
        if (!input.contains('&')) return input
        var result = input
        val numericHex = Regex("(?i)&#x([0-9a-f]+);")
        result = numericHex.replace(result) { match ->
            val code = match.groupValues[1].toIntOrNull(16)
            code?.let { safeCodePointToChar(it) } ?: match.value
        }
        val numericDec = Regex("&#([0-9]+);")
        result = numericDec.replace(result) { match ->
            val code = match.groupValues[1].toIntOrNull()
            code?.let { safeCodePointToChar(it) } ?: match.value
        }
        val named = mapOf(
            "nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"",
            "apos" to "'", "mdash" to "—", "ndash" to "–", "hellip" to "…",
            "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘", "rsquo" to "’",
            "middot" to "·", "copy" to "©", "reg" to "®", "trade" to "™",
            "times" to "×", "divide" to "÷", "laquo" to "«", "raquo" to "»",
        )
        val entity = Regex("&([A-Za-z][A-Za-z0-9]{1,15});")
        result = entity.replace(result) { match ->
            named[match.groupValues[1].lowercase(Locale.ROOT)] ?: match.value
        }
        return result
    }

    private fun safeCodePointToChar(code: Int): String? =
        if (Character.isValidCodePoint(code) && code !in 0xD800..0xDFFF && code > 0) {
            String(Character.toChars(code))
        } else null

    private fun stripTags(input: String): String = tagPattern.replace(input, " ")
}
