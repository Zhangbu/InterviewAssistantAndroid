package com.interviewassistant.android

internal sealed interface ScreenshotQaAnswerSegment {
    data class Prose(val text: String) : ScreenshotQaAnswerSegment
    data class Code(val language: String, val code: String) : ScreenshotQaAnswerSegment
}

/**
 * Splits a model answer into prose and fenced code blocks while preserving the complete code
 * payload (including very long lines) so the copy action never truncates user code.
 */
internal fun parseScreenshotQaAnswer(raw: String): List<ScreenshotQaAnswerSegment> {
    if (raw.isBlank()) return emptyList()
    val result = mutableListOf<ScreenshotQaAnswerSegment>()
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val prose = StringBuilder()
    val code = StringBuilder()
    var inCode = false
    var language = ""

    fun flushProse() {
        val text = normalizeScreenshotQaProse(prose.toString())
        prose.clear()
        if (text.isNotEmpty()) result += ScreenshotQaAnswerSegment.Prose(text)
    }

    fun flushCode() {
        val text = code.toString().trimEnd('\n')
        code.clear()
        result += ScreenshotQaAnswerSegment.Code(language.trim(), text)
        language = ""
    }

    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.startsWith("```")) {
            if (!inCode) {
                flushProse()
                inCode = true
                language = trimmed.removePrefix("```").trim().substringBefore(' ')
            } else {
                flushCode()
                inCode = false
            }
        } else if (inCode) {
            if (code.isNotEmpty()) code.append('\n')
            code.append(line)
        } else {
            if (prose.isNotEmpty()) prose.append('\n')
            prose.append(line)
        }
    }
    if (inCode) {
        flushCode()
    } else {
        flushProse()
    }
    return result
}

private val SCREENSHOT_QA_MARKDOWN_HEADING = Regex("^#{1,6}\\s+")
private val SCREENSHOT_QA_MARKDOWN_BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
private val SCREENSHOT_QA_MARKDOWN_RULE = Regex("^([-*_])(\\s*\\1){2,}$")
private val SCREENSHOT_QA_MARKDOWN_QUOTE = Regex("^>[ \\t]+(.*)$")
private val SCREENSHOT_QA_BLANK_RUN = Regex("\\n{3,}")

/**
 * Strips a leading Markdown blockquote marker only when it is unambiguous: a single `>` plus
 * whitespace followed by text that starts with a letter (after heading/bold cleanup). Comparison
 * and shift expressions such as `>= 10`, `> 0`, `>x`, or `>>` are preserved verbatim.
 */
private fun stripScreenshotQaMarkdownQuote(line: String): String {
    val match = SCREENSHOT_QA_MARKDOWN_QUOTE.matchEntire(line) ?: return line
    val content = match.groupValues[1].trimStart()
        .replace(SCREENSHOT_QA_MARKDOWN_HEADING, "")
        .replace(SCREENSHOT_QA_MARKDOWN_BOLD, "$1")
        .trimStart()
    if (content.isEmpty() || !content.first().isLetter()) return line
    return content
}

/**
 * Cleans lightweight Markdown decorations (headings, bold, unambiguous blockquotes, horizontal
 * rules) from prose so the interview answer reads as plain speakable text. It never truncates
 * wording, preserves ambiguous `>` expressions, and is never applied to fenced code blocks, which
 * stay byte-for-byte intact.
 */
internal fun normalizeScreenshotQaProse(raw: String): String {
    if (raw.isBlank()) return ""
    return raw.replace("\r\n", "\n").replace('\r', '\n')
        .split('\n')
        .map { line ->
            val trimmedStart = line.trimStart()
            when {
                SCREENSHOT_QA_MARKDOWN_RULE.matches(trimmedStart.trimEnd()) -> ""
                else -> {
                    val withoutQuote = stripScreenshotQaMarkdownQuote(trimmedStart)
                    withoutQuote
                        .replace(SCREENSHOT_QA_MARKDOWN_HEADING, "")
                        .replace(SCREENSHOT_QA_MARKDOWN_BOLD, "$1")
                        .trimEnd()
                }
            }
        }
        .joinToString("\n")
        .replace(SCREENSHOT_QA_BLANK_RUN, "\n\n")
        .trim()
}

internal fun splitScreenshotQaCodeLines(code: String): List<String> {
    if (code.isEmpty()) return emptyList()
    return code.replace("\r\n", "\n").replace('\r', '\n').split('\n')
}

internal enum class ScreenshotQaTokenKind {
    PLAIN,
    KEYWORD,
    STRING,
    COMMENT,
    NUMBER,
    ANNOTATION,
}

internal data class ScreenshotQaToken(val text: String, val kind: ScreenshotQaTokenKind)

private val COMMON_KEYWORDS = setOf(
    "abstract", "and", "as", "async", "await", "break", "by", "case", "catch", "class", "companion",
    "const", "constructor", "continue", "data", "def", "default", "do", "else", "enum", "export",
    "extends", "false", "final", "finally", "for", "from", "fun", "function", "if", "implements",
    "import", "in", "init", "instanceof", "interface", "internal", "is", "lambda", "let", "new",
    "null", "object", "open", "or", "override", "package", "pass", "private", "protected", "public",
    "raise", "return", "sealed", "static", "super", "suspend", "switch", "this", "throw", "throws",
    "true", "try", "typealias", "val", "var", "void", "when", "while", "with", "yield", "int", "long",
    "double", "float", "boolean", "char", "string", "bool", "byte", "short", "auto", "include",
    "struct", "typedef", "namespace", "using", "std", "go", "defer", "func", "range", "select",
)

private val SQL_KEYWORDS = setOf(
    "select", "from", "where", "join", "left", "right", "inner", "outer", "full", "cross", "on",
    "group", "by", "order", "having", "limit", "offset", "insert", "into", "values", "update", "set",
    "delete", "create", "table", "index", "view", "explain", "analyze", "as", "and", "or", "not",
    "null", "is", "in", "exists", "between", "like", "distinct", "union", "all", "case", "when",
    "then", "else", "end", "with", "desc", "asc", "count", "sum", "avg", "min", "max", "over",
    "partition", "window", "row_number", "rank", "dense_rank", "coalesce", "cast", "primary", "key",
    "foreign", "references", "unique", "default", "constraint", "drop", "alter", "truncate",
)

private fun keywordsFor(language: String): Set<String> {
    val normalized = language.trim().lowercase()
    return when {
        normalized.contains("sql") -> SQL_KEYWORDS
        else -> COMMON_KEYWORDS
    }
}

private fun isIdentifierStart(ch: Char): Boolean = ch.isLetter() || ch == '_' || ch == '$'
private fun isIdentifierPart(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '$'

/**
 * Lightweight, dependency-free syntax highlighter. It guarantees that concatenating all token
 * texts reproduces the original line exactly (including whitespace and long lines).
 */
internal fun highlightScreenshotQaLine(line: String, language: String): List<ScreenshotQaToken> {
    if (line.isEmpty()) return emptyList()
    val keywords = keywordsFor(language)
    val sql = language.trim().lowercase().contains("sql")
    val tokens = mutableListOf<ScreenshotQaToken>()
    val plain = StringBuilder()

    fun flushPlain() {
        if (plain.isNotEmpty()) {
            tokens += ScreenshotQaToken(plain.toString(), ScreenshotQaTokenKind.PLAIN)
            plain.clear()
        }
    }

    fun emit(text: String, kind: ScreenshotQaTokenKind) {
        flushPlain()
        if (text.isNotEmpty()) tokens += ScreenshotQaToken(text, kind)
    }

    var i = 0
    while (i < line.length) {
        val ch = line[i]
        // Comments: //, -- (SQL), # (Python/shell), or /* ... */
        val isLineComment = when {
            ch == '/' && i + 1 < line.length && line[i + 1] == '/' -> true
            ch == '-' && i + 1 < line.length && line[i + 1] == '-' -> true
            ch == '#' -> true
            ch == '/' && i + 1 < line.length && line[i + 1] == '*' -> true
            else -> false
        }
        if (isLineComment) {
            emit(line.substring(i), ScreenshotQaTokenKind.COMMENT)
            i = line.length
            continue
        }
        if (ch == '"' || ch == '\'' || ch == '`') {
            val quote = ch
            var j = i + 1
            while (j < line.length) {
                if (line[j] == '\\' && j + 1 < line.length) {
                    j += 2
                    continue
                }
                if (line[j] == quote) {
                    j += 1
                    break
                }
                j += 1
            }
            emit(line.substring(i, j), ScreenshotQaTokenKind.STRING)
            i = j
            continue
        }
        if (ch == '@' && i + 1 < line.length && isIdentifierStart(line[i + 1])) {
            var j = i + 2
            while (j < line.length && isIdentifierPart(line[j])) j += 1
            emit(line.substring(i, j), ScreenshotQaTokenKind.ANNOTATION)
            i = j
            continue
        }
        if (ch.isDigit() && (i == 0 || (!isIdentifierPart(line[i - 1])))) {
            var j = i + 1
            while (j < line.length && (line[j].isDigit() || line[j] == '.' || line[j] == '_')) j += 1
            emit(line.substring(i, j), ScreenshotQaTokenKind.NUMBER)
            i = j
            continue
        }
        if (isIdentifierStart(ch)) {
            var j = i + 1
            while (j < line.length && isIdentifierPart(line[j])) j += 1
            val word = line.substring(i, j)
            val lookup = if (sql) word.lowercase() else word
            val keyword = if (sql) lookup in keywords else word in keywords
            if (keyword) emit(word, ScreenshotQaTokenKind.KEYWORD) else plain.append(word)
            i = j
            continue
        }
        plain.append(ch)
        i += 1
    }
    flushPlain()
    return tokens
}

/** Copy payload for one code block: the complete code text, never truncated. */
internal fun screenshotQaCopyCode(segment: ScreenshotQaAnswerSegment.Code): String = segment.code
