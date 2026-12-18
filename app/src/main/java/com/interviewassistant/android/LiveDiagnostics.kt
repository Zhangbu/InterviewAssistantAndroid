package com.interviewassistant.android

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * LIVE-11: local-only, explicit, bounded diagnostics for spoken recording.
 *
 * Privacy contract:
 * - Never stores keys, résumé/profile/JD text, prompts or raw error bodies.
 * - Local session events carry enums/counters/timings and stable numeric ids; the only optional text
 *   fields are the current spoken segment's raw transcript and conservative correction so the
 *   timeline can be compared side by side. They are written only to the local opt-in session files
 *   (never to normal logcat, never uploaded) and are removed by deleteAll().
 * - events.jsonl is strict JSON Lines (one escaped JSON object per line); normal/debug logs use
 *   toLogLine() which never contains transcript content.
 * - Audio comes only from PlaybackCaptureService's existing PCM entry (never opens a second microphone)
 *   and is dropped when the bounded queue is full; the audio thread never blocks on disk or network.
 * - Default OFF. Starting requires an explicit user action and stops at duration/size/segment limits
 *   or on stop/capture release/exception/service destroy. Nothing is written after stop().
 * - Prior local sessions are scanned/repaired asynchronously off the main thread. Legacy
 *   t=... event=... event files are migrated losslessly to JSONL before use; if migration cannot
 *   complete, original files are left untouched and the residual directory stays visible/deletable.
 *   Unfinished sessions have WAV headers repaired from actual data length, manifest/events rewritten
 *   atomically and marked incomplete. No recording starts and nothing is uploaded automatically.
 * - Export validates strict JSON types/trailing data and emits canonical records with known fields only.
 */
internal enum class LiveDiagnosticEventKind {
    RECORDING_STARTED, RECORDING_STOPPED, RECORDING_RECOVERED, LIMIT_REACHED,
    SOURCE_CHANGED, PROVIDER_CHANGED, AUDIO_SEGMENT,
    TRANSCRIPTION_FINALIZED, CORRECTION_APPLIED, QUESTION_JUDGED, SUBMIT_BLOCKED,
    ANSWER_REQUESTED, ANSWER_COMPLETED, ANSWER_FAILED, ANSWER_CANCELLED, ANSWER_LATE_DROPPED, ANSWER_SKIPPED, ANSWER_RETRY,
    LOCAL_MIC_STATUS,
    ASR_FAILED, ASR_TIMEOUT, ASR_RATE_LIMITED, SPEECH_ROUTE_SELECTED,
    REVIEW_REQUESTED, REVIEW_COMPLETED, REVIEW_FAILED, REVIEW_CANCELLED, REVIEW_LATE_DROPPED,
    EXPORTED, DELETED, ERROR,
}

internal fun classifyLiveFailure(error: String): String = when {
    error.isBlank() -> "EMPTY"
    error.contains("429") -> "RATE_LIMITED"
    error.contains("timeout", true) || error.contains("超时") -> "TIMEOUT"
    error.contains("HTTP 5") -> "HTTP_SERVER"
    error.contains("返回了服务错误") -> "HTTP_SERVER"
    error.contains("HTTP") -> "HTTP"
    error.contains("响应在完成前中断") || error.contains("响应处理中断") -> "NETWORK"
    error.contains("网络", true) || error.contains("connect", true) || error.contains("socket", true) ||
        error.contains("无法连接", true) -> "NETWORK"
    error.contains("内容未通过服务端筛选") -> "CONTENT_FILTER"
    error.contains("长度上限") -> "LENGTH_LIMIT"
    error.contains("工具调用") -> "TOOL_CALLS"
    error.contains("只返回了思考过程") || error.contains("没有生成可显示的正文") ||
        error.contains("未返回响应内容") -> "EMPTY_RESPONSE"
    error.contains("响应格式") || error.contains("无法处理的结束状态") -> "FORMAT"
    error.contains("格式", true) || error.contains("解析", true) || error.contains("JSON", true) -> "FORMAT"
    error.contains("配置", true) || error.contains("凭证", true) || error.contains("模型", true) -> "CONFIG"
    error.contains("取消", true) -> "CANCELLED"
    else -> "UNKNOWN"
}

internal data class LiveDiagnosticEvent(
    val offsetMs: Long,
    val kind: LiveDiagnosticEventKind,
    val source: String = "",
    val questionId: Long? = null,
    val requestId: Long? = null,
    val segmentId: Long? = null,
    val revision: Int? = null,
    val elapsedMs: Long? = null,
    val outcome: String = "",
    val errorClass: String = "",
    val chars: Int? = null,
    val count: Int? = null,
    val droppedFrames: Long? = null,
    val rawText: String = "",
    val correctedText: String = "",
) {
    /** Content-free single-line representation for normal/debug logs: enums/counters/timings only. */
    fun toLogLine(): String = buildString {
        append("t=").append(offsetMs).append(" event=").append(kind.name)
        if (source.isNotBlank()) append(" source=").append(logSafe(source, 32))
        questionId?.let { append(" qid=").append(it) }
        requestId?.let { append(" rid=").append(it) }
        segmentId?.let { append(" seg=").append(it) }
        revision?.let { append(" rev=").append(it) }
        elapsedMs?.let { append(" ms=").append(it) }
        if (outcome.isNotBlank()) append(" outcome=").append(logSafe(outcome, 64))
        if (errorClass.isNotBlank()) append(" error=").append(logSafe(errorClass, 32))
        chars?.let { append(" chars=").append(it) }
        count?.let { append(" count=").append(it) }
        droppedFrames?.let { append(" dropped=").append(it) }
    }

    /**
     * Local diagnostic-file representation (events.jsonl / export only). Strict single-line JSON.
     * Includes optional raw and corrected transcript excerpts for the same segment so they can be
     * compared side by side. Never used for logcat or network transport.
     */
    fun toFileLine(): String = buildString {
        append("{\"offsetMs\":").append(offsetMs)
        append(",\"event\":").append(jsonString(kind.name))
        if (source.isNotBlank()) append(",\"source\":").append(jsonString(source.take(64)))
        questionId?.let { append(",\"questionId\":").append(it) }
        requestId?.let { append(",\"requestId\":").append(it) }
        segmentId?.let { append(",\"segmentId\":").append(it) }
        revision?.let { append(",\"revision\":").append(it) }
        elapsedMs?.let { append(",\"elapsedMs\":").append(it) }
        if (outcome.isNotBlank()) append(",\"outcome\":").append(jsonString(outcome.take(128)))
        if (errorClass.isNotBlank()) append(",\"errorClass\":").append(jsonString(errorClass.take(64)))
        chars?.let { append(",\"chars\":").append(it) }
        count?.let { append(",\"count\":").append(it) }
        droppedFrames?.let { append(",\"droppedFrames\":").append(it) }
        if (rawText.isNotBlank()) append(",\"rawText\":").append(jsonString(rawText.take(240)))
        if (correctedText.isNotBlank()) append(",\"correctedText\":").append(jsonString(correctedText.take(240)))
        append('}')
    }
}

private fun logSafe(value: String, maxLength: Int): String = buildString {
    var count = 0
    for (ch in value) {
        if (count >= maxLength) break
        append(if (ch.code < 0x20 || ch.code == 0x7f || ch == '\u2028' || ch == '\u2029') ' ' else ch)
        count++
    }
}

private fun jsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch == '\b' -> append("\\b")
            ch == '\u000C' -> append("\\f")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch == '\u2028' -> append("\\u2028")
            ch == '\u2029' -> append("\\u2029")
            ch.code < 0x20 -> {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            }
            Character.isHighSurrogate(ch) -> {
                if (index + 1 < value.length && Character.isLowSurrogate(value[index + 1])) {
                    append(ch)
                    append(value[index + 1])
                    index++
                } else {
                    append("\\ufffd")
                }
            }
            Character.isLowSurrogate(ch) -> append("\\ufffd")
            else -> append(ch)
        }
        index++
    }
    append('"')
}

private fun failStrictJson(): Nothing = throw IllegalArgumentException("strict json validation failed")

private class StrictJsonSyntaxValidator(private val text: String) {
    private var index = 0

    fun validate(): Boolean {
        skipWhitespace()
        if (!parseValue(0)) return false
        skipWhitespace()
        return index == text.length
    }

    private fun skipWhitespace() {
        while (index < text.length) {
            val ch = text[index]
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') index++ else break
        }
    }

    private fun peek(expected: Char): Boolean = index < text.length && text[index] == expected

    private fun isDigit(ch: Char): Boolean = ch in '0'..'9'

    private fun isHex(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun parseLiteral(word: String): Boolean {
        if (!text.startsWith(word, index)) return false
        index += word.length
        return true
    }

    private fun parseString(): Boolean {
        if (!peek('"')) return false
        index++
        while (index < text.length) {
            val ch = text[index++]
            when {
                ch == '"' -> return true
                ch == '\\' -> {
                    if (index >= text.length) return false
                    when (text[index++]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        'u' -> repeat(4) {
                            if (index >= text.length || !isHex(text[index++])) return false
                        }
                        else -> return false
                    }
                }
                ch.code < 0x20 -> return false
                else -> Unit
            }
        }
        return false
    }

    private fun parseNumber(): Boolean {
        if (peek('-')) index++
        if (index >= text.length) return false
        when {
            text[index] == '0' -> index++
            text[index] in '1'..'9' -> {
                index++
                while (index < text.length && isDigit(text[index])) index++
            }
            else -> return false
        }
        if (peek('.')) {
            index++
            if (index >= text.length || !isDigit(text[index])) return false
            while (index < text.length && isDigit(text[index])) index++
        }
        if (peek('e') || peek('E')) {
            index++
            if (peek('+') || peek('-')) index++
            if (index >= text.length || !isDigit(text[index])) return false
            while (index < text.length && isDigit(text[index])) index++
        }
        return true
    }

    private fun parseObject(depth: Int): Boolean {
        if (depth > 64) return false
        index++ // '{'
        skipWhitespace()
        if (peek('}')) {
            index++
            return true
        }
        val keys = HashSet<String>()
        while (true) {
            skipWhitespace()
            if (!peek('"')) return false
            val keyStart = index
            if (!parseString()) return false
            val rawKey = text.substring(keyStart, index)
            val key = runCatching { JSONTokener(rawKey).nextValue() as? String }.getOrNull() ?: return false
            if (!keys.add(key)) return false
            skipWhitespace()
            if (!peek(':')) return false
            index++
            if (!parseValue(depth + 1)) return false
            skipWhitespace()
            when {
                peek(',') -> {
                    index++
                    continue
                }
                peek('}') -> {
                    index++
                    return true
                }
                else -> return false
            }
        }
    }

    private fun parseArray(depth: Int): Boolean {
        if (depth > 64) return false
        index++ // '['
        skipWhitespace()
        if (peek(']')) {
            index++
            return true
        }
        while (true) {
            if (!parseValue(depth + 1)) return false
            skipWhitespace()
            when {
                peek(',') -> {
                    index++
                    continue
                }
                peek(']') -> {
                    index++
                    return true
                }
                else -> return false
            }
        }
    }

    private fun parseValue(depth: Int): Boolean {
        if (depth > 64) return false
        skipWhitespace()
        if (index >= text.length) return false
        return when (text[index]) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> parseString()
            't' -> parseLiteral("true")
            'f' -> parseLiteral("false")
            'n' -> parseLiteral("null")
            else -> parseNumber()
        }
    }
}

private fun parseStrictJsonObject(text: String): JSONObject? {
    val trimmed = text.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
    if (!StrictJsonSyntaxValidator(trimmed).validate()) return null
    return runCatching {
        val tokener = JSONTokener(trimmed)
        val value = tokener.nextValue()
        if (value !is JSONObject) failStrictJson()
        if (tokener.nextClean() != '\u0000') failStrictJson()
        value
    }.getOrNull()
}

private fun JSONObject.strictString(key: String): String {
    if (!has(key)) failStrictJson()
    val value = get(key)
    return value as? String ?: failStrictJson()
}

private fun JSONObject.optionalStrictString(key: String): String? =
    if (has(key)) strictString(key) else null

private fun JSONObject.strictLong(key: String): Long {
    if (!has(key)) failStrictJson()
    val value = get(key)
    // Only true JSON integers (org.json Integer/Long) are accepted; decimal/exponent/string/bool/null
    // values are rejected instead of being coerced.
    return when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> failStrictJson()
    }
}

private fun JSONObject.optionalStrictLong(key: String): Long? =
    if (has(key)) strictLong(key) else null

private fun JSONObject.strictInt(key: String): Int {
    val value = strictLong(key)
    if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) failStrictJson()
    return value.toInt()
}

private fun JSONObject.optionalStrictInt(key: String): Int? =
    if (has(key)) strictInt(key) else null

private fun JSONObject.strictBoolean(key: String): Boolean {
    if (!has(key)) failStrictJson()
    val value = get(key)
    return value as? Boolean ?: failStrictJson()
}

private fun JSONObject.optionalStrictBoolean(key: String): Boolean? =
    if (has(key)) strictBoolean(key) else null

private data class ManifestSegment(val name: String, val bytes: Long)

private data class ParsedManifest(
    val startedAtEpochMs: Long,
    val stoppedAtEpochMs: Long,
    val incomplete: Boolean,
    val recovered: Boolean,
    val recoveredAtEpochMs: Long?,
    val droppedEventLines: Int?,
    val stopReason: String,
    val droppedFrames: Long,
    val pcmBytes: Long,
    val segments: List<ManifestSegment>,
    val events: Int,
    val privacy: String,
)

private fun parseManifestStrict(text: String): ParsedManifest? = runCatching {
    val json = parseStrictJsonObject(text) ?: failStrictJson()
    if (json.strictString("schema") != "live-diagnostics-v1") failStrictJson()
    val startedAt = json.strictLong("startedAtEpochMs")
    if (startedAt <= 0L) failStrictJson()
    val stoppedAt = json.strictLong("stoppedAtEpochMs")
    if (json.strictInt("sampleRate") != 16_000) failStrictJson()
    if (json.strictInt("channels") != 1) failStrictJson()
    if (json.strictInt("bitsPerSample") != 16) failStrictJson()
    // Legacy complete manifests did not carry incomplete/recovered; their absence means a normal session.
    val incomplete = json.optionalStrictBoolean("incomplete") ?: false
    val recovered = json.optionalStrictBoolean("recovered") ?: false
    if (recovered && !incomplete) failStrictJson()
    val recoveredAt = json.optionalStrictLong("recoveredAtEpochMs")
    if (recoveredAt != null && recoveredAt <= 0L) failStrictJson()
    val droppedEventLines = json.optionalStrictInt("droppedEventLines")
    if (droppedEventLines != null && droppedEventLines < 0) failStrictJson()
    val stopReason = json.strictString("stopReason")
    val droppedFrames = json.strictLong("droppedFrames")
    if (droppedFrames < 0L) failStrictJson()
    val pcmBytes = json.strictLong("pcmBytes")
    if (pcmBytes < 0L) failStrictJson()
    val segmentsValue = json.get("segments")
    val segmentsArray = segmentsValue as? JSONArray ?: failStrictJson()
    val segments = ArrayList<ManifestSegment>(segmentsArray.length())
    val seenNames = HashSet<String>()
    for (index in 0 until segmentsArray.length()) {
        val item = segmentsArray.get(index) as? JSONObject ?: failStrictJson()
        val name = item.strictString("name")
        if (!name.startsWith("segment-") || !name.endsWith(".wav") || name.contains('/') || name.contains('\\')) {
            failStrictJson()
        }
        if (!seenNames.add(name)) failStrictJson()
        val bytes = item.strictLong("bytes")
        if (bytes < 0L) failStrictJson()
        segments.add(ManifestSegment(name, bytes))
    }
    val eventCount = json.strictInt("events")
    if (eventCount < 0) failStrictJson()
    // Privacy text is optional for compatibility with minimal fixtures; if present it must be a string.
    val privacy = json.optionalStrictString("privacy") ?: ""
    ParsedManifest(
        startedAtEpochMs = startedAt,
        stoppedAtEpochMs = stoppedAt,
        incomplete = incomplete,
        recovered = recovered,
        recoveredAtEpochMs = recoveredAt,
        droppedEventLines = droppedEventLines,
        stopReason = stopReason,
        droppedFrames = droppedFrames,
        pcmBytes = pcmBytes,
        segments = segments,
        events = eventCount,
        privacy = privacy,
    )
}.getOrNull()

private fun parseEventJsonStrict(json: JSONObject): LiveDiagnosticEvent {
    val offsetMs = json.strictLong("offsetMs")
    if (offsetMs < 0L) failStrictJson()
    val kindName = json.strictString("event")
    val kind = LiveDiagnosticEventKind.values().firstOrNull { it.name == kindName } ?: failStrictJson()
    val source = json.optionalStrictString("source")?.take(64) ?: ""
    val questionId = json.optionalStrictLong("questionId")
    val requestId = json.optionalStrictLong("requestId")
    val segmentId = json.optionalStrictLong("segmentId")
    if ((questionId ?: 0L) < 0L || (requestId ?: 0L) < 0L || (segmentId ?: 0L) < 0L) failStrictJson()
    val revision = json.optionalStrictInt("revision")
    if (revision != null && revision < 0) failStrictJson()
    val elapsedMs = json.optionalStrictLong("elapsedMs")
    if (elapsedMs != null && elapsedMs < 0L) failStrictJson()
    val outcome = json.optionalStrictString("outcome")?.take(128) ?: ""
    val errorClass = json.optionalStrictString("errorClass")?.take(64) ?: ""
    val chars = json.optionalStrictInt("chars")
    if (chars != null && chars < 0) failStrictJson()
    val count = json.optionalStrictInt("count")
    if (count != null && count < 0) failStrictJson()
    val droppedFrames = json.optionalStrictLong("droppedFrames")
    if (droppedFrames != null && droppedFrames < 0L) failStrictJson()
    val rawText = json.optionalStrictString("rawText")?.take(240) ?: ""
    val correctedText = json.optionalStrictString("correctedText")?.take(240) ?: ""
    return LiveDiagnosticEvent(
        offsetMs = offsetMs,
        kind = kind,
        source = source,
        questionId = questionId,
        requestId = requestId,
        segmentId = segmentId,
        revision = revision,
        elapsedMs = elapsedMs,
        outcome = outcome,
        errorClass = errorClass,
        chars = chars,
        count = count,
        droppedFrames = droppedFrames,
        rawText = rawText,
        correctedText = correctedText,
    )
}

private data class ParsedEvents(
    val events: List<LiveDiagnosticEvent>,
    val legacyCount: Int,
    val invalidCount: Int,
)

private val LEGACY_START = Regex("^t=(\\d+) event=([A-Z_]+)(?=\\s|$)")
private val LEGACY_TOKENS = setOf(
    "source", "qid", "rid", "seg", "rev", "ms", "outcome", "error",
    "chars", "count", "dropped", "raw", "corrected",
)

/**
 * Parses the legacy LIVE-11 single-line representation:
 * `t=... event=...[ source=...][ qid=...]... [raw="..."][ corrected="..."]`.
 * Values that the legacy writer escaped are unescaped exactly; free-text fields keep spaces.
 */
private fun parseLegacyEventLine(line: String): LiveDiagnosticEvent? {
    val match = LEGACY_START.find(line) ?: return null
    if (match.range.first != 0) return null
    val offsetMs = match.groupValues[1].toLongOrNull() ?: return null
    val kind = LiveDiagnosticEventKind.values().firstOrNull { it.name == match.groupValues[2] } ?: return null
    var index = match.range.last + 1
    var source = ""
    var outcome = ""
    var errorClass = ""
    var rawText = ""
    var correctedText = ""
    var questionId: Long? = null
    var requestId: Long? = null
    var segmentId: Long? = null
    var revisionRaw: Long? = null
    var elapsedMs: Long? = null
    var charsRaw: Long? = null
    var countRaw: Long? = null
    var droppedFrames: Long? = null
    val seen = HashSet<String>()

    while (index < line.length) {
        if (line[index] != ' ') return null
        index++
        val eq = line.indexOf('=', index)
        if (eq <= index) return null
        val token = line.substring(index, eq)
        if (token !in LEGACY_TOKENS || !seen.add(token)) return null
        index = eq + 1

        when (token) {
            "raw", "corrected" -> {
                if (index >= line.length || line[index] != '"') return null
                index++
                val builder = StringBuilder()
                var closed = false
                while (index < line.length) {
                    val ch = line[index++]
                    if (ch == '"') {
                        closed = true
                        break
                    }
                    if (ch == '\\') {
                        if (index >= line.length) return null
                        val escaped = line[index++]
                        when (escaped) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            else -> {
                                builder.append('\\')
                                builder.append(escaped)
                            }
                        }
                    } else {
                        builder.append(ch)
                    }
                }
                if (!closed) return null
                if (index < line.length && line[index] != ' ') return null
                // The canonical format stores at most 240 UTF-16 chars for each excerpt; longer
                // legacy values cannot be migrated losslessly, so treat the line as unparseable.
                if (builder.length > 240) return null
                if (token == "raw") rawText = builder.toString() else correctedText = builder.toString()
            }
            "source", "outcome", "error" -> {
                var end = line.length
                var pos = index
                while (pos < line.length) {
                    if (line[pos] == ' ') {
                        val nextEq = line.indexOf('=', pos + 1)
                        if (nextEq > pos + 1) {
                            val candidate = line.substring(pos + 1, nextEq)
                            if (candidate in LEGACY_TOKENS && candidate !in seen) {
                                end = pos
                                break
                            }
                        }
                    }
                    pos++
                }
                val value = line.substring(index, end)
                if (value.isEmpty()) return null
                val maxLength = when (token) {
                    "source" -> 64
                    "outcome" -> 128
                    else -> 64
                }
                if (value.length > maxLength) return null
                index = end
                when (token) {
                    "source" -> source = value
                    "outcome" -> outcome = value
                    else -> errorClass = value
                }
            }
            else -> {
                val end = line.indexOf(' ', index).let { if (it < 0) line.length else it }
                val value = line.substring(index, end).toLongOrNull() ?: return null
                index = end
                when (token) {
                    "qid" -> questionId = value
                    "rid" -> requestId = value
                    "seg" -> segmentId = value
                    "rev" -> revisionRaw = value
                    "ms" -> elapsedMs = value
                    "chars" -> charsRaw = value
                    "count" -> countRaw = value
                    "dropped" -> droppedFrames = value
                }
            }
        }
    }
    if ((questionId ?: 0L) < 0L || (requestId ?: 0L) < 0L || (segmentId ?: 0L) < 0L) return null
    if (revisionRaw != null && revisionRaw < 0L) return null
    if (elapsedMs != null && elapsedMs < 0L) return null
    if (charsRaw != null && charsRaw < 0L) return null
    if (countRaw != null && countRaw < 0L) return null
    if (droppedFrames != null && droppedFrames < 0L) return null
    val revision = revisionRaw?.let { if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else return null }
    val chars = charsRaw?.let { if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else return null }
    val count = countRaw?.let { if (it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) it.toInt() else return null }
    return LiveDiagnosticEvent(
        offsetMs = offsetMs,
        kind = kind,
        source = source,
        questionId = questionId,
        requestId = requestId,
        segmentId = segmentId,
        revision = revision,
        elapsedMs = elapsedMs,
        outcome = outcome,
        errorClass = errorClass,
        chars = chars,
        count = count,
        droppedFrames = droppedFrames,
        rawText = rawText,
        correctedText = correctedText,
    )
}

private fun parseEventLines(lines: List<String>): ParsedEvents {
    val parsed = ArrayList<LiveDiagnosticEvent>()
    var legacyCount = 0
    var invalidCount = 0
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) continue
        val json = parseStrictJsonObject(trimmed)
        if (json != null) {
            val event = runCatching { parseEventJsonStrict(json) }.getOrNull()
            if (event != null) parsed.add(event) else invalidCount++
        } else {
            val event = parseLegacyEventLine(trimmed)
            if (event != null) {
                parsed.add(event)
                legacyCount++
            } else {
                invalidCount++
            }
        }
    }
    return ParsedEvents(parsed, legacyCount, invalidCount)
}

internal data class LiveDiagnosticsSnapshot(
    val recording: Boolean = false,
    val startedAtEpochMs: Long? = null,
    val elapsedMs: Long = 0,
    val segmentCount: Int = 0,
    val pcmBytes: Long = 0,
    val droppedFrames: Long = 0,
    val eventCount: Int = 0,
    val limitReason: String = "",
    val sessionDirectory: File? = null,
    val exportReady: Boolean = false,
    val incomplete: Boolean = false,
    val recovered: Boolean = false,
    val recovering: Boolean = false,
    val busy: Boolean = false,
    val finalizing: Boolean = false,
    val recoveryFailed: Boolean = false,
    val partiallyDeleted: Boolean = false,
    val providerUsageDurationMs: Map<String, Long> = emptyMap(),
)

/**
 * Atomic replacement: write a synced temp file and move it over the target. If any step fails, the
 * original target is left intact (used for manifest/events and legacy migration).
 */
internal fun atomicWriteTextFile(target: File, content: String) {
    val bytes = content.toByteArray(Charsets.UTF_8)
    val temp = File(target.parentFile, target.name + ".tmp")
    try {
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        runCatching {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.onSuccess { return }
        runCatching { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            .onSuccess { return }
        if (!target.exists() && temp.renameTo(target)) return
        throw IOException("无法原子替换诊断文件 ${target.name}")
    } catch (error: Throwable) {
        runCatching { if (temp.exists()) temp.delete() }
        throw error
    }
}

internal class LiveDiagnosticsRecorder(
    private val rootDirectory: File?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxDurationMs: Long = 30L * 60_000L,
    private val maxBytes: Long = 192L * 1024L * 1024L,
    private val maxSegments: Int = 360,
    private val maxSegmentBytes: Long = 4L * 1024L * 1024L,
    private val maxQueuedFrames: Int = 400,
    private val maxEvents: Int = 2000,
    private val deleteTree: (File) -> Boolean = { it.deleteRecursively() },
    private val writeAtomic: (File, String) -> Unit = { target, content -> atomicWriteTextFile(target, content) },
    private val metricsTracker: AsrProviderMetricsTracker? = null,
) {
    private class PendingFrame(val samples: ShortArray, val source: String)

    private data class SessionSummary(
        val dir: File,
        val startedAt: Long,
        val stopReason: String,
        val incomplete: Boolean,
        val recovered: Boolean,
        val pcmBytes: Long,
        val segmentCount: Int,
        val eventCount: Int,
        val droppedFrames: Long,
        val events: List<LiveDiagnosticEvent>,
        val recoveryFailed: Boolean = false,
    )

    private data class RecoveryOutcome(
        val dir: File,
        val summary: SessionSummary,
        val failed: Boolean,
    )

    private val gateLock = ReentrantLock()
    private val bufferLock = java.lang.Object()
    private val queue = ArrayDeque<PendingFrame>()
    private val recording = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0)
    private val activeOperations = AtomicInteger(0)
    private val events = ArrayDeque<LiveDiagnosticEvent>()
    private val pendingEvents = ArrayDeque<LiveDiagnosticEvent>()

    @Volatile private var sessionStartedAt: Long = 0L
    @Volatile private var sessionDirectory: File? = null
    @Volatile private var limitReason: String = ""
    @Volatile private var segmentCount: Int = 0
    @Volatile private var pcmBytes: Long = 0
    @Volatile private var savedSource: String = ""
    @Volatile private var stopRequested = false
    @Volatile private var stopReason: String = ""
    @Volatile private var writer: Thread? = null
    @Volatile private var writerCompleted = false
    @Volatile private var writerFlushed = false
    @Volatile private var incompleteSession = false
    @Volatile private var recoveredSession = false
    @Volatile private var recovering = true
    @Volatile private var recoveryFailed = false
    @Volatile private var partiallyDeleted = false

    init {
        // Disk scanning/repair is always asynchronous: construction must never block the caller/main
        // thread, even when a large legacy/crash-recovered directory tree needs migration.
        val recoveryThread = Thread({ runInitialRecovery() }, "LiveDiagnosticsRecovery")
        recoveryThread.isDaemon = true
        recoveryThread.start()
    }

    private fun beginOperation() {
        activeOperations.incrementAndGet()
    }

    private fun endOperation() {
        activeOperations.decrementAndGet()
    }

    private fun runInitialRecovery() {
        gateLock.lock()
        try {
            loadSessionsFromDiskLocked()
        } catch (_: Throwable) {
            synchronized(bufferLock) {
                recoveryFailed = true
                incompleteSession = true
                if (sessionDirectory == null) {
                    val root = rootDirectory
                    if (root != null && root.exists()) sessionDirectory = root
                }
            }
        } finally {
            gateLock.unlock()
            recovering = false
        }
    }

    private fun resetSessionStateLocked() {
        synchronized(bufferLock) {
            events.clear()
            pendingEvents.clear()
            droppedFrames.set(0)
            segmentCount = 0
            pcmBytes = 0
            sessionStartedAt = 0
            sessionDirectory = null
            limitReason = ""
            stopReason = ""
            savedSource = ""
            stopRequested = false
            recording.set(false)
            writer = null
            writerCompleted = false
            writerFlushed = false
            incompleteSession = false
            recoveredSession = false
            recoveryFailed = false
            partiallyDeleted = false
        }
    }

    private fun applySummaryLocked(summary: SessionSummary, failed: Boolean) {
        synchronized(bufferLock) {
            events.clear()
            pendingEvents.clear()
            summary.events.forEach { events.addLast(it) }
            droppedFrames.set(summary.droppedFrames)
            sessionStartedAt = summary.startedAt
            sessionDirectory = summary.dir
            limitReason = ""
            stopReason = summary.stopReason
            segmentCount = summary.segmentCount
            pcmBytes = summary.pcmBytes
            savedSource = ""
            recording.set(false)
            stopRequested = false
            writer = null
            writerCompleted = true
            writerFlushed = !failed && summary.events.isNotEmpty()
            incompleteSession = summary.incomplete
            recoveredSession = summary.recovered
            recoveryFailed = failed || summary.recoveryFailed
            partiallyDeleted = false
        }
    }

    private fun loadSessionsFromDiskLocked() {
        val root = rootDirectory
        if (root == null || !root.isDirectory) {
            resetSessionStateLocked()
            return
        }
        val dirs = root.listFiles { file -> file.isDirectory && file.name.startsWith("session-") }
            ?.sortedWith(compareBy<File>({ sessionTimestamp(it) }, { it.name }))
            .orEmpty()
        if (dirs.isEmpty()) {
            resetSessionStateLocked()
            return
        }
        val outcomes = dirs.map { dir ->
            try {
                val summary = recoverSessionDirectory(dir)
                RecoveryOutcome(dir, summary, failed = false)
            } catch (_: Throwable) {
                RecoveryOutcome(dir, failedRecoverySummary(dir), failed = true)
            }
        }
        val latest = outcomes.last()
        applySummaryLocked(latest.summary, latest.failed)
    }

    private fun failedRecoverySummary(dir: File): SessionSummary {
        val wavs = wavFiles(dir)
        val lines = runCatching {
            File(dir, "events.jsonl").readLines(Charsets.UTF_8)
        }.getOrDefault(emptyList())
        val parsed = runCatching { parseEventLines(lines).events }.getOrDefault(emptyList())
        return SessionSummary(
            dir = dir,
            startedAt = sessionTimestamp(dir),
            stopReason = "recovery_failed",
            incomplete = true,
            recovered = false,
            pcmBytes = wavs.sumOf { wavDataBytes(it) },
            segmentCount = wavs.size,
            eventCount = parsed.size,
            droppedFrames = 0L,
            events = parsed,
            recoveryFailed = true,
        )
    }

    fun isRecording(): Boolean = recording.get()

    /** Must only be called after an explicit user confirmation. Returns true only when capturing. */
    fun start(source: String = "MEDIA"): Boolean {
        // Never block the main thread on initialization or on a slow export/delete holding the gate.
        // A failed/partially deleted residual must be explicitly deleted before a new session starts.
        if (recovering || recoveryFailed || partiallyDeleted) return false
        beginOperation()
        var locked = false
        try {
            if (!gateLock.tryLock()) return false
            locked = true
            if (recording.get()) return true
            if (rootDirectory == null) return false
            val previousWriter = synchronized(bufferLock) { writer }
            if (previousWriter != null && previousWriter.isAlive && !writerCompleted) return false
            val started = clock()
            var dir = File(rootDirectory, "session-$started")
            var suffix = 1
            while (dir.exists()) {
                dir = File(rootDirectory, "session-$started-${suffix++}")
            }
            if (dir.exists() || !dir.mkdirs()) return false
            if (!dir.isDirectory) return false
            val newWriter: Thread
            synchronized(bufferLock) {
                queue.clear()
                droppedFrames.set(0)
                events.clear()
                pendingEvents.clear()
                sessionStartedAt = started
                sessionDirectory = dir
                limitReason = ""
                stopReason = ""
                segmentCount = 0
                pcmBytes = 0
                savedSource = source
                stopRequested = false
                writerCompleted = false
                writerFlushed = false
                incompleteSession = false
                recoveredSession = false
                recoveryFailed = false
                partiallyDeleted = false
                recording.set(true)
                recordInternal(LiveDiagnosticEventKind.RECORDING_STARTED, source = source)
                newWriter = Thread({ writerLoop(dir, started) }, "LiveDiagnosticsWriter")
                writer = newWriter
            }
            newWriter.start()
            return true
        } finally {
            if (locked) gateLock.unlock()
            endOperation()
        }
    }

    /**
     * Called on the real-time audio thread. Copies only when recording and queue capacity allows;
     * never blocks on disk or the network and never throws into the caller.
     */
    fun offerPcm(samples: ShortArray, count: Int, source: String = "MEDIA") {
        if (!recording.get() || count <= 0) return
        val safeCount = count.coerceAtMost(samples.size)
        if (safeCount <= 0) return
        val copy = samples.copyOf(safeCount)
        synchronized(bufferLock) {
            if (!recording.get() || stopRequested) {
                return
            } else if (queue.size >= maxQueuedFrames) {
                droppedFrames.incrementAndGet()
            } else {
                queue.addLast(PendingFrame(copy, source))
            }
        }
    }

    /** Records a diagnostic event. Only the current spoken segment's raw/corrected text may be passed. */
    fun record(
        kind: LiveDiagnosticEventKind,
        source: String = "",
        questionId: Long? = null,
        requestId: Long? = null,
        segmentId: Long? = null,
        revision: Int? = null,
        elapsedMs: Long? = null,
        outcome: String = "",
        errorClass: String = "",
        chars: Int? = null,
        count: Int? = null,
        rawText: String = "",
        correctedText: String = "",
    ) {
        synchronized(bufferLock) {
            if (!recording.get()) return
            recordInternal(kind, source, questionId, requestId, segmentId, revision, elapsedMs, outcome, errorClass,
                chars, count, rawText, correctedText)
        }
    }

    private fun recordInternal(
        kind: LiveDiagnosticEventKind, source: String = "", questionId: Long? = null,
        requestId: Long? = null, segmentId: Long? = null, revision: Int? = null,
        elapsedMs: Long? = null, outcome: String = "", errorClass: String = "",
        chars: Int? = null, count: Int? = null, rawText: String = "", correctedText: String = "",
    ) {
        val started = sessionStartedAt
        val event = LiveDiagnosticEvent(
            offsetMs = if (started == 0L) 0 else (clock() - started).coerceAtLeast(0),
            kind = kind, source = source, questionId = questionId, requestId = requestId,
            segmentId = segmentId, revision = revision, elapsedMs = elapsedMs,
            outcome = outcome, errorClass = errorClass, chars = chars, count = count,
            droppedFrames = droppedFrames.get().takeIf { it > 0 },
            rawText = rawText.take(240), correctedText = correctedText.take(240),
        )
        events.addLast(event)
        pendingEvents.addLast(event)
        while (events.size > maxEvents) events.removeFirst()
        while (pendingEvents.size > maxEvents) pendingEvents.removeFirst()
    }

    /**
     * Request stop without waiting for the writer thread. Safe for Android main-thread service
     * callbacks: the writer thread asynchronously closes WAV headers and flushes manifest/events.
     */
    fun requestStop(reason: String = "user_stop"): Boolean {
        synchronized(bufferLock) {
            if (!recording.get() && !stopRequested) return false
            if (recording.get()) {
                recordInternal(LiveDiagnosticEventKind.RECORDING_STOPPED, outcome = reason)
                stopReason = reason
            }
            recording.set(false)
            stopRequested = true
            bufferLock.notifyAll()
        }
        return true
    }

    /** Stop and flush on explicit user stop, capture stop, error or service destroy. */
    fun stop(reason: String = "user_stop") {
        beginOperation()
        try {
            requestStop(reason)
            val thread = writer
            if (thread != null && thread !== Thread.currentThread() && thread.isAlive) {
                // Wait until the writer has closed WAV headers, synced, and written manifest.json/events.jsonl.
                // Callers on the Android main thread must invoke this on a background dispatcher (or use requestStop).
                val deadline = System.currentTimeMillis() + 10_000L
                while (thread.isAlive && System.currentTimeMillis() < deadline) {
                    runCatching { thread.join(100L) }
                }
            }
        } finally {
            endOperation()
        }
    }

    private fun flushPendingEvents(dir: File) {
        val batch = synchronized(bufferLock) {
            if (pendingEvents.isEmpty()) return
            ArrayList(pendingEvents).also { pendingEvents.clear() }
        }
        runCatching {
            val text = batch.joinToString("\n", postfix = "\n") { it.toFileLine() }
            FileOutputStream(File(dir, "events.jsonl"), true).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
        }
    }

    fun recentEvents(): List<LiveDiagnosticEvent> = synchronized(bufferLock) { events.toList() }

    fun snapshot(): LiveDiagnosticsSnapshot {
        val started = sessionStartedAt
        val running = recording.get()
        val dir = sessionDirectory
        val thread = writer
        val finalizing = !running && started > 0L && !writerCompleted
        val exportReady = !running && !recovering && !finalizing && !recoveryFailed && !partiallyDeleted &&
            dir != null && writerCompleted && writerFlushed && thread?.isAlive != true &&
            File(dir, "manifest.json").isFile && File(dir, "events.jsonl").isFile
        return LiveDiagnosticsSnapshot(
            recording = running,
            startedAtEpochMs = started.takeIf { it > 0 },
            elapsedMs = if (started > 0) (if (running) clock() - started else lastElapsed()).coerceAtLeast(0) else 0,
            segmentCount = segmentCount,
            pcmBytes = pcmBytes,
            droppedFrames = droppedFrames.get(),
            eventCount = events.size,
            limitReason = limitReason,
            sessionDirectory = sessionDirectory,
            exportReady = exportReady,
            incomplete = incompleteSession,
            recovered = recoveredSession,
            recovering = recovering,
            busy = recovering || finalizing || activeOperations.get() > 0,
            finalizing = finalizing,
            recoveryFailed = recoveryFailed,
            partiallyDeleted = partiallyDeleted,
            providerUsageDurationMs = runCatching { metricsTracker?.usageDurationsMs() }.getOrNull().orEmpty(),
        )
    }

    /** AI-17: local per-provider metrics snapshots; never included in the v1 export manifest. */
    fun providerMetricsSnapshots(): List<AsrProviderMetricsSnapshot> =
        runCatching { metricsTracker?.snapshots() }.getOrNull().orEmpty()

    private fun lastElapsed(): Long = synchronized(bufferLock) { events.lastOrNull()?.offsetMs ?: 0L }

    private fun writerLoop(dir: File, started: Long) {
        var segment: SegmentWriter? = null
        fun closeSegment(reason: String) {
            val current = segment ?: return
            current.close(reason)
            segment = null
        }
        fun rotateIfNeeded(source: String) {
            val current = segment
            if (current != null && current.source == source && current.bytes < maxSegmentBytes) return
            closeSegment(if (current == null) "start" else "rotate")
            if (segmentCount >= maxSegments) {
                limitReason = "max_segments"
                stopInternal(LiveDiagnosticEventKind.LIMIT_REACHED, limitReason)
                return
            }
            val index = segmentCount
            segmentCount = index + 1
            val file = File(dir, "segment-%04d.wav".format(index))
            segment = SegmentWriter(file, index, source)
            synchronized(bufferLock) {
                recordInternal(LiveDiagnosticEventKind.AUDIO_SEGMENT, source = source, segmentId = index.toLong())
            }
        }
        try {
            while (true) {
                flushPendingEvents(dir)
                val frame: PendingFrame? = synchronized(bufferLock) {
                    while (queue.isEmpty() && recording.get() && !stopRequested) {
                        bufferLock.wait(20)
                    }
                    if (queue.isEmpty()) null else queue.removeFirst()
                }
                if (frame != null) {
                    if (frame.source != savedSource) {
                        savedSource = frame.source
                        synchronized(bufferLock) {
                            recordInternal(LiveDiagnosticEventKind.SOURCE_CHANGED, source = frame.source)
                        }
                    }
                    rotateIfNeeded(frame.source)
                    val active = segment ?: break
                    val byteCount = frame.samples.size.toLong() * 2L
                    if (pcmBytes + byteCount > maxBytes) {
                        limitReason = "max_bytes"
                        stopInternal(LiveDiagnosticEventKind.LIMIT_REACHED, limitReason)
                        continue
                    }
                    active.write(frame.samples)
                    pcmBytes += byteCount
                    if (active.bytes >= maxSegmentBytes) rotateIfNeeded(frame.source)
                    if (clock() - started >= maxDurationMs) {
                        limitReason = "max_duration"
                        stopInternal(LiveDiagnosticEventKind.LIMIT_REACHED, limitReason)
                    }
                } else if (!recording.get() || stopRequested) {
                    break
                }
            }
            closeSegment("stop")
        } catch (error: Exception) {
            limitReason = "io_error"
            synchronized(bufferLock) {
                if (events.lastOrNull()?.kind != LiveDiagnosticEventKind.ERROR) {
                    recordInternal(LiveDiagnosticEventKind.ERROR, outcome = "writer_failed",
                        errorClass = error.javaClass.simpleName)
                }
            }
            runCatching { segment?.close("error") }
            synchronized(bufferLock) {
                recording.set(false)
                stopRequested = true
                queue.clear()
            }
        } finally {
            writerFlushed = writeManifest(dir, "writer_exit", started)
            writerCompleted = true
        }
    }

    private fun stopInternal(kind: LiveDiagnosticEventKind, reason: String) {
        synchronized(bufferLock) {
            if (!recording.get() && stopRequested) return
            stopReason = reason
            recordInternal(kind, outcome = reason)
            recording.set(false)
            stopRequested = true
            queue.clear()
        }
    }

    private fun writeManifest(dir: File, reason: String, started: Long): Boolean = runCatching {
        val eventsSnapshot = recentEvents()
        val stopReasonText = limitReason.ifBlank { stopReason.ifBlank { reason } }
        val segments = wavFiles(dir)
        val manifest = buildManifest(
            startedAt = started,
            stoppedAt = clock(),
            stopReason = stopReasonText,
            droppedFrames = droppedFrames.get(),
            pcmBytes = pcmBytes,
            segments = segments,
            eventCount = eventsSnapshot.size,
            incomplete = false,
            recovered = false,
            recoveredAt = null,
            droppedEventLines = 0,
        )
        val manifestFile = File(dir, "manifest.json")
        val eventsFile = File(dir, "events.jsonl")
        // Write events before the manifest that references them, so a crash during finalization leaves
        // a repairable session rather than a manifest that claims completion before events exist.
        writeAtomic(eventsFile, eventsSnapshot.joinToString("\n") { it.toFileLine() })
        writeAtomic(manifestFile, manifest)
        manifestFile.isFile && eventsFile.isFile
    }.getOrDefault(false)

    private fun buildManifest(
        startedAt: Long,
        stoppedAt: Long,
        stopReason: String,
        droppedFrames: Long,
        pcmBytes: Long,
        segments: List<File>,
        eventCount: Int,
        incomplete: Boolean,
        recovered: Boolean,
        recoveredAt: Long?,
        droppedEventLines: Int,
    ): String = buildString {
        append("{\n")
        append("  \"schema\": \"live-diagnostics-v1\",\n")
        append("  \"startedAtEpochMs\": ").append(startedAt).append(",\n")
        append("  \"stoppedAtEpochMs\": ").append(stoppedAt).append(",\n")
        append("  \"sampleRate\": 16000,\n  \"channels\": 1,\n  \"bitsPerSample\": 16,\n")
        append("  \"incomplete\": ").append(incomplete).append(",\n")
        append("  \"recovered\": ").append(recovered).append(",\n")
        if (recoveredAt != null) {
            append("  \"recoveredAtEpochMs\": ").append(recoveredAt).append(",\n")
        }
        if (droppedEventLines > 0) {
            append("  \"droppedEventLines\": ").append(droppedEventLines).append(",\n")
        }
        append("  \"stopReason\": ").append(jsonString(stopReason)).append(",\n")
        append("  \"droppedFrames\": ").append(droppedFrames).append(",\n")
        append("  \"pcmBytes\": ").append(pcmBytes).append(",\n")
        append("  \"segments\": [")
        segments.forEachIndexed { index, file ->
            if (index > 0) append(",")
            append("{\"name\":").append(jsonString(file.name))
                .append(",\"bytes\":").append(file.length()).append("}")
        }
        append("],\n")
        append("  \"events\": ").append(eventCount).append(",\n")
        append("  \"privacy\": ").append(jsonString(
            "No keys, résumé profile text, prompts or raw error bodies are stored. " +
                "Optional raw/corrected transcript excerpts for the current spoken segment are kept only " +
                "in this local opt-in session and are never written to normal logs or uploaded."
        )).append("\n")
        append("}\n")
    }

    private fun canonicalManifestFrom(manifest: ParsedManifest, segments: List<File>): String =
        buildManifest(
            startedAt = manifest.startedAtEpochMs,
            stoppedAt = manifest.stoppedAtEpochMs,
            stopReason = manifest.stopReason,
            droppedFrames = manifest.droppedFrames,
            pcmBytes = manifest.pcmBytes,
            segments = segments,
            eventCount = manifest.events,
            incomplete = manifest.incomplete,
            recovered = manifest.recovered,
            recoveredAt = manifest.recoveredAtEpochMs,
            droppedEventLines = manifest.droppedEventLines ?: 0,
        )

    /**
     * Export the completed session to a zip stream. Disk manifest/events are strictly validated and
     * re-serialized from allowed known fields only; raw on-disk bytes are never copied into the archive.
     * Only allowed after recording has stopped and the writer has flushed disk artifacts.
     */
    fun exportZip(output: OutputStream) {
        beginOperation()
        try {
            gateLock.lock()
            try {
                check(!recording.get()) { "诊断仍在录制，请先停止录制并等待落盘完成后再导出" }
                val dir = sessionDirectory ?: error("暂无可导出的诊断记录")
                check(!recoveryFailed && !partiallyDeleted) { "恢复或删除未完成，无法导出" }
                val thread = writer
                check(writerCompleted && thread?.isAlive != true) { "诊断记录尚未完成落盘，请稍后重试导出" }
                check(writerFlushed) { "诊断清单或事件写入失败，无法导出" }
                val manifestFile = File(dir, "manifest.json")
                val eventsFile = File(dir, "events.jsonl")
                check(manifestFile.isFile && eventsFile.isFile) { "诊断清单或事件文件不存在，无法导出" }
                val manifestText = manifestFile.readText(Charsets.UTF_8)
                val eventsText = eventsFile.readText(Charsets.UTF_8)
                val manifest = parseManifestStrict(manifestText) ?: error("诊断清单 JSON 格式或字段类型无效")
                val parsedEvents = parseEventLines(eventsText.lines())
                check(parsedEvents.invalidCount == 0) { "诊断事件 JSON 格式、字段类型或尾随内容无效" }
                check(parsedEvents.legacyCount == 0) { "旧版诊断事件尚未迁移，无法导出" }
                check(parsedEvents.events.isNotEmpty()) { "诊断事件文件为空，无法导出" }
                val segments = wavFiles(dir)
                check(segments.all { isWavFinalized(it) }) { "诊断 WAV 片段头未写入完成或与实际数据长度不一致" }
                check(manifestMatchesFiles(manifest, segments, parsedEvents.events.size)) {
                    "诊断清单与 WAV 或事件不一致"
                }
                val canonicalManifest = canonicalManifestFrom(manifest, segments).toByteArray(Charsets.UTF_8)
                val canonicalEvents = parsedEvents.events.joinToString("\n") { it.toFileLine() }.toByteArray(Charsets.UTF_8)
                val zip = ZipOutputStream(BufferedOutputStream(output))
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(canonicalManifest)
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events.jsonl"))
                zip.write(canonicalEvents)
                zip.closeEntry()
                segments.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.finish()
                zip.flush()
            } finally {
                gateLock.unlock()
            }
        } finally {
            endOperation()
        }
    }

    fun exportZipBytes(): ByteArray = ByteArrayOutputStream().also { exportZip(it) }.toByteArray()

    /**
     * Permanently remove all locally saved diagnostics (audio, events, manifest), including any
     * previous/crash-recovered/failed residual sessions under rootDirectory. When deletion fails,
     * remaining files are re-inspected from disk so the UI shows real remaining state and can retry.
     */
    fun deleteAll(): Boolean {
        beginOperation()
        try {
            gateLock.lock()
            try {
                if (recording.get() || stopRequested) stop("delete")
                val thread = synchronized(bufferLock) { writer }
                if (thread != null && thread.isAlive) return false
                if (sessionStartedAt != 0L && !writerCompleted) return false
                val dir = rootDirectory ?: sessionDirectory
                if (dir != null && dir.exists()) {
                    val deleted = runCatching { deleteTree(dir) }.getOrDefault(false)
                    if (dir.exists()) {
                        refreshAfterFailedDeleteLocked()
                        return false
                    }
                    resetSessionStateLocked()
                    return true
                }
                resetSessionStateLocked()
                return true
            } finally {
                gateLock.unlock()
            }
        } finally {
            endOperation()
        }
    }

    private fun refreshAfterFailedDeleteLocked() {
        val wasRecoveryFailed = recoveryFailed
        val root = rootDirectory ?: sessionDirectory
        if (root == null || !root.exists()) {
            resetSessionStateLocked()
            return
        }
        val dirs = root.listFiles { file -> file.isDirectory && file.name.startsWith("session-") }
            ?.sortedWith(compareBy<File>({ sessionTimestamp(it) }, { it.name }))
            .orEmpty()
        val dir = dirs.lastOrNull()
        if (dir == null) {
            val rootWavs = wavFiles(root)
            synchronized(bufferLock) {
                events.clear()
                pendingEvents.clear()
                droppedFrames.set(0)
                sessionStartedAt = 0L
                sessionDirectory = root
                limitReason = ""
                stopReason = ""
                savedSource = ""
                recording.set(false)
                stopRequested = false
                writer = null
                writerCompleted = true
                writerFlushed = false
                segmentCount = rootWavs.size
                pcmBytes = rootWavs.sumOf { wavDataBytes(it) }
                incompleteSession = true
                recoveredSession = false
                recoveryFailed = wasRecoveryFailed
                partiallyDeleted = true
                segmentCount = rootWavs.size
            }
            return
        }
        val wavs = wavFiles(dir)
        val manifest = runCatching {
            parseManifestStrict(File(dir, "manifest.json").readText(Charsets.UTF_8))
        }.getOrNull()
        val eventLines = runCatching {
            File(dir, "events.jsonl").readLines(Charsets.UTF_8)
        }.getOrDefault(emptyList())
        val parsed = parseEventLines(eventLines)
        val allHealthy = manifest != null &&
            wavs.all { isWavFinalized(it) } &&
            parsed.invalidCount == 0 &&
            parsed.legacyCount == 0 &&
            parsed.events.isNotEmpty() &&
            manifestMatchesFiles(manifest, wavs, parsed.events.size)
        synchronized(bufferLock) {
            events.clear()
            parsed.events.forEach { events.addLast(it) }
            droppedFrames.set(manifest?.droppedFrames ?: 0L)
            sessionStartedAt = manifest?.startedAtEpochMs ?: sessionTimestamp(dir)
            sessionDirectory = dir
            limitReason = ""
            stopReason = manifest?.stopReason ?: ""
            savedSource = ""
            recording.set(false)
            stopRequested = false
            writer = null
            writerCompleted = true
            writerFlushed = allHealthy
            segmentCount = wavs.size
            pcmBytes = wavs.sumOf { wavDataBytes(it) }
            incompleteSession = if (allHealthy) manifest!!.incomplete else true
            recoveredSession = if (allHealthy) manifest!!.recovered else false
            recoveryFailed = !allHealthy && wasRecoveryFailed
            partiallyDeleted = !allHealthy
        }
    }

    private fun recoverSessionDirectory(dir: File): SessionSummary {
        val manifestFile = File(dir, "manifest.json")
        val eventsFile = File(dir, "events.jsonl")
        val manifestExists = manifestFile.isFile
        val manifestText = if (manifestExists) {
            runCatching { manifestFile.readText(Charsets.UTF_8) }.getOrNull()
        } else {
            null
        }
        val existingManifest = manifestText?.let(::parseManifestStrict)
        if (manifestExists && existingManifest == null) {
            // Atomic writers never leave a half-written manifest behind; a present-but-invalid
            // manifest is corruption/tampering. Keep the original files and surface the directory.
            throw IOException("诊断清单 JSON 格式、字段类型或尾随内容无效，保留原件")
        }
        val wavs = wavFiles(dir)
        val eventsExists = eventsFile.isFile
        val eventLines = if (eventsExists) {
            runCatching { eventsFile.readLines(Charsets.UTF_8) }.getOrNull()
                ?: throw IOException("无法读取诊断事件文件，保留原件")
        } else {
            emptyList()
        }
        val parsedEvents = parseEventLines(eventLines)
        val wavsHealthy = wavs.all { isWavFinalized(it) }
        val eventsParsedHealthy = eventsExists && parsedEvents.events.isNotEmpty() && parsedEvents.invalidCount == 0
        val matches = existingManifest != null && manifestMatchesFiles(existingManifest, wavs, parsedEvents.events.size)

        // A normal session (including legacy LIVE-11 t=... event=... files): validate strictly and
        // migrate legacy lines losslessly/atomically. Any migration/validation failure preserves the
        // original files and surfaces the residual directory as recoveryFailed (visible/deletable).
        if (existingManifest != null && !existingManifest.incomplete && !existingManifest.recovered) {
            if (!wavsHealthy || !eventsParsedHealthy || !matches) {
                throw IOException("完整诊断会话校验失败，保留原件")
            }
            if (parsedEvents.legacyCount > 0) {
                val canonical = parsedEvents.events.joinToString("\n") { it.toFileLine() }
                writeAtomic(eventsFile, canonical)
            }
            return SessionSummary(
                dir = dir,
                startedAt = existingManifest.startedAtEpochMs,
                stopReason = existingManifest.stopReason,
                incomplete = false,
                recovered = false,
                pcmBytes = existingManifest.pcmBytes,
                segmentCount = wavs.size,
                eventCount = parsedEvents.events.size,
                droppedFrames = existingManifest.droppedFrames,
                events = parsedEvents.events,
            )
        }

        // An already recovered session must stay strict JSON and keep its recovery marker; invalid
        // types/trailing text/legacy lines are never accepted as healthy.
        if (existingManifest != null && existingManifest.incomplete && existingManifest.recovered) {
            if (!wavsHealthy || !eventsParsedHealthy || parsedEvents.legacyCount > 0 || !matches ||
                parsedEvents.events.none { it.kind == LiveDiagnosticEventKind.RECORDING_RECOVERED }) {
                throw IOException("已恢复诊断会话校验失败，保留原件")
            }
            return SessionSummary(
                dir = dir,
                startedAt = existingManifest.startedAtEpochMs,
                stopReason = existingManifest.stopReason,
                incomplete = true,
                recovered = true,
                pcmBytes = existingManifest.pcmBytes,
                segmentCount = wavs.size,
                eventCount = parsedEvents.events.size,
                droppedFrames = existingManifest.droppedFrames,
                events = parsedEvents.events,
            )
        }

        // Unfinished/partial session after process termination (or interrupted recovery): repair
        // WAV headers from actual file length, keep valid JSON/legacy events, append a bounded
        // recovery marker once, and write a valid manifest clearly marked incomplete.
        for (wav in wavs) {
            repairWav(wav)
        }
        val repairedWavs = wavFiles(dir)
        val repairedPcmBytes = repairedWavs.sumOf { wavDataBytes(it) }
        val recordedDurationMs = repairedPcmBytes * 1_000L / 32_000L
        val lastEventOffsetMs = parsedEvents.events.maxOfOrNull { it.offsetMs } ?: 0L
        // Re-serialize only recognized event fields so crash repair drops unknown/truncated data.
        val validEvents = ArrayList<LiveDiagnosticEvent>(parsedEvents.events)
        val droppedEventLines = parsedEvents.invalidCount
        val alreadyMarkedRecovered = validEvents.any { it.kind == LiveDiagnosticEventKind.RECORDING_RECOVERED }
        val startedAt = existingManifest?.startedAtEpochMs?.takeIf { it > 0 } ?: sessionTimestamp(dir)
        val droppedFrames = existingManifest?.droppedFrames ?: 0L
        if (!alreadyMarkedRecovered) {
            val recoveryEvent = LiveDiagnosticEvent(
                offsetMs = maxOf(recordedDurationMs, lastEventOffsetMs),
                kind = LiveDiagnosticEventKind.RECORDING_RECOVERED,
                source = "RECOVERY",
                outcome = "incomplete_recovered",
                errorClass = "abnormal_exit",
                count = droppedEventLines.takeIf { it > 0 },
            )
            validEvents.add(recoveryEvent)
        }
        val validLines = validEvents.map { it.toFileLine() }
        val stoppedAt = maxOf(clock().let { if (it > 0) it else startedAt }, startedAt)
        val manifestTextOut = buildManifest(
            startedAt = startedAt,
            stoppedAt = stoppedAt,
            stopReason = "recovered_after_abnormal_exit",
            droppedFrames = droppedFrames,
            pcmBytes = repairedPcmBytes,
            segments = repairedWavs,
            eventCount = validLines.size,
            incomplete = true,
            recovered = true,
            recoveredAt = stoppedAt,
            droppedEventLines = droppedEventLines,
        )
        writeAtomic(eventsFile, validLines.joinToString("\n"))
        writeAtomic(manifestFile, manifestTextOut)
        return SessionSummary(
            dir = dir,
            startedAt = startedAt,
            stopReason = "recovered_after_abnormal_exit",
            incomplete = true,
            recovered = true,
            pcmBytes = repairedPcmBytes,
            segmentCount = repairedWavs.size,
            eventCount = validLines.size,
            droppedFrames = droppedFrames,
            events = validEvents,
        )
    }

    private fun manifestMatchesFiles(manifest: ParsedManifest, wavs: List<File>, eventCount: Int): Boolean {
        val expectedSegments = wavs.map { ManifestSegment(it.name, it.length()) }
        if (manifest.segments != expectedSegments) return false
        if (manifest.pcmBytes != wavs.sumOf { wavDataBytes(it) }) return false
        if (manifest.events != eventCount) return false
        return true
    }

    private fun wavFiles(dir: File): List<File> =
        dir.listFiles { file -> file.isFile && file.name.startsWith("segment-") && file.extension == "wav" }
            ?.sortedBy { it.name }.orEmpty()

    private fun sessionTimestamp(dir: File): Long =
        dir.name.removePrefix("session-").substringBefore('-').toLongOrNull()
            ?: dir.lastModified().takeIf { it > 0 } ?: clock()

    private fun readHeader(file: File): ByteArray? {
        if (!file.isFile || file.length() < 44L) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(44)
                raf.readFully(header)
                header
            }
        }.getOrNull()
    }

    private fun isWavFinalized(file: File): Boolean {
        val length = file.length()
        if (length < 44L) return false
        val header = readHeader(file) ?: return false
        if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF") return false
        if (String(header, 8, 4, Charsets.US_ASCII) != "WAVE") return false
        if (String(header, 36, 4, Charsets.US_ASCII) != "data") return false
        val riffSize = littleEndianInt(header, 4).toLong() and 0xffffffffL
        val dataSize = littleEndianInt(header, 40).toLong() and 0xffffffffL
        return dataSize == length - 44L && riffSize == 36L + dataSize
    }

    private fun wavDataBytes(file: File): Long {
        val length = file.length()
        return if (length >= 44L) (length - 44L).coerceAtLeast(0L) else 0L
    }

    private fun repairWav(file: File) {
        val length = file.length()
        val dataBytes = if (length > 44L) {
            (length - 44L).coerceAtMost(Int.MAX_VALUE.toLong() - 36L).toInt()
        } else {
            0
        }
        RandomAccessFile(file, "rw").use { raf ->
            if (length in 1L..43L) raf.setLength(0L)
            if (length > 44L && length - 44L > dataBytes.toLong()) {
                raf.setLength(44L + dataBytes.toLong())
            }
            raf.seek(0L)
            raf.write(buildWavHeader(dataBytes))
            raf.fd.sync()
        }
    }

    private fun buildWavHeader(dataBytes: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
        header.putShort(2).putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
        return header.array()
    }

    private fun littleEndianInt(header: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(header, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private class SegmentWriter(val file: File, val index: Int, val source: String) {
        private val raf = RandomAccessFile(file, "rw")
        private var samplesWritten = 0L
        val bytes: Long get() = samplesWritten * 2L
        private var closed = false

        init {
            writeHeader(0)
        }

        private fun writeHeader(dataBytes: Int) {
            raf.seek(0)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray())
            header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            header.putShort(2).putShort(16).put("data".toByteArray()).putInt(dataBytes)
            raf.write(header.array())
        }

        fun write(samples: ShortArray) {
            val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in samples) buffer.putShort(sample)
            raf.seek(44 + samplesWritten * 2L)
            raf.write(buffer.array())
            samplesWritten += samples.size
        }

        fun close(reason: String) {
            if (closed) return
            closed = true
            runCatching {
                val dataBytes = bytes.coerceAtMost(Int.MAX_VALUE.toLong() - 36).toInt()
                writeHeader(dataBytes)
                raf.fd.sync()
            }
            runCatching { raf.close() }
        }
    }
}
