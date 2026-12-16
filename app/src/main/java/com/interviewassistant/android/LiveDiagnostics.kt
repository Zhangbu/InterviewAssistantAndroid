package com.interviewassistant.android

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
 * - On construction, prior unfinished local sessions are repaired safely: WAV headers are backfilled
 *   from actual data length, manifest.json/events.jsonl are rewritten as valid JSON marked
 *   incomplete, and no new recording is started and nothing is uploaded. deleteAll() still removes all
 *   local diagnostic files, including recovered ones.
 */
internal enum class LiveDiagnosticEventKind {
    RECORDING_STARTED, RECORDING_STOPPED, RECORDING_RECOVERED, LIMIT_REACHED,
    SOURCE_CHANGED, PROVIDER_CHANGED, AUDIO_SEGMENT,
    TRANSCRIPTION_FINALIZED, CORRECTION_APPLIED, QUESTION_JUDGED, SUBMIT_BLOCKED,
    ANSWER_REQUESTED, ANSWER_COMPLETED, ANSWER_FAILED, ANSWER_CANCELLED, ANSWER_LATE_DROPPED, ANSWER_SKIPPED,
    ASR_FAILED, ASR_TIMEOUT, ASR_RATE_LIMITED, SPEECH_ROUTE_SELECTED,
    REVIEW_REQUESTED, REVIEW_COMPLETED, REVIEW_FAILED, REVIEW_CANCELLED, REVIEW_LATE_DROPPED,
    EXPORTED, DELETED, ERROR,
}

internal fun classifyLiveFailure(error: String): String = when {
    error.isBlank() -> "EMPTY"
    error.contains("429") -> "RATE_LIMITED"
    error.contains("timeout", true) || error.contains("超时") -> "TIMEOUT"
    error.contains("HTTP 5") -> "HTTP_SERVER"
    error.contains("HTTP") -> "HTTP"
    error.contains("网络", true) || error.contains("connect", true) || error.contains("socket", true) -> "NETWORK"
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
)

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
    )

    private data class ParsedEvents(
        val rawLines: List<String>,
        val events: List<LiveDiagnosticEvent>,
        val invalidCount: Int,
    )

    private val gateLock = Any()
    private val bufferLock = java.lang.Object()
    private val queue = ArrayDeque<PendingFrame>()
    private val recording = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0)
    private val events = ArrayDeque<LiveDiagnosticEvent>()
    private val pendingEvents = ArrayDeque<LiveDiagnosticEvent>()

    @Volatile private var sessionStartedAt: Long = 0L
    @Volatile private var sessionDirectory: File? = null
    @Volatile private var limitReason: String = ""
    @Volatile private var segmentCount: Int = 0
    @Volatile private var pcmBytes: Long = 0
    @Volatile private var savedSource: String = ""
    @Volatile private var stopRequested = false
    @Volatile private var stopReason = ""
    @Volatile private var writer: Thread? = null
    @Volatile private var writerCompleted = false
    @Volatile private var writerFlushed = false
    @Volatile private var incompleteSession = false
    @Volatile private var recoveredSession = false

    init {
        recoverExistingSessions()
    }

    fun isRecording(): Boolean = recording.get()

    /** Must only be called after an explicit user confirmation. Returns true only when capturing. */
    fun start(source: String = "MEDIA"): Boolean {
        synchronized(gateLock) {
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
                recording.set(true)
                recordInternal(LiveDiagnosticEventKind.RECORDING_STARTED, source = source)
                newWriter = Thread({ writerLoop(dir, started) }, "LiveDiagnosticsWriter")
                writer = newWriter
            }
            newWriter.start()
            return true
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
        val accepted = synchronized(bufferLock) {
            if (!recording.get() || stopRequested) {
                false
            } else if (queue.size >= maxQueuedFrames) {
                droppedFrames.incrementAndGet()
                false
            } else {
                queue.addLast(PendingFrame(copy, source))
                true
            }
        }
        if (!accepted && !recording.get()) return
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
        requestStop(reason)
        val thread = synchronized(gateLock) { writer }
        if (thread != null && thread !== Thread.currentThread() && thread.isAlive) {
            // Wait until the writer has closed WAV headers, synced, and written manifest.json/events.jsonl.
            // Callers on the Android main thread must invoke this on a background dispatcher (or use requestStop).
            val deadline = System.currentTimeMillis() + 10_000L
            while (thread.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { thread.join(100L) }
            }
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
        val exportReady = !running && dir != null && writerCompleted && writerFlushed &&
            thread?.isAlive != true &&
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
        )
    }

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
        writeTextFileAtomically(eventsFile, eventsSnapshot.joinToString("\n") { it.toFileLine() })
        writeTextFileAtomically(manifestFile, manifest)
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

    /**
     * Export the completed session (on disk manifest, events and WAV segments) to a zip stream.
     * Only allowed after recording has stopped and the writer has closed every WAV header and flushed
     * manifest.json/events.jsonl; concurrent start/export/delete are serialized by gateLock.
     * Callers on the Android main thread must invoke this on a background dispatcher.
     */
    fun exportZip(output: OutputStream) {
        synchronized(gateLock) {
            check(!recording.get()) { "诊断仍在录制，请先停止录制并等待落盘完成后再导出" }
            val dir = sessionDirectory ?: error("暂无可导出的诊断记录")
            val thread = writer
            check(writerCompleted && thread?.isAlive != true) { "诊断记录尚未完成落盘，请稍后重试导出" }
            check(writerFlushed) { "诊断清单或事件写入失败，无法导出" }
            val manifestFile = File(dir, "manifest.json")
            val eventsFile = File(dir, "events.jsonl")
            check(manifestFile.isFile && eventsFile.isFile) { "诊断清单或事件文件不存在，无法导出" }
            val segments = wavFiles(dir)
            // Verify all WAV headers were backfilled before creating the archive.
            for (segment in segments) {
                val length = segment.length()
                check(length >= 44L) { "诊断 WAV 片段头未写入完成" }
                val header = ByteArray(44)
                segment.inputStream().use { input ->
                    var read = 0
                    while (read < 44) {
                        val n = input.read(header, read, 44 - read)
                        if (n < 0) break
                        read += n
                    }
                    check(read == 44) { "诊断 WAV 片段头未写入完成" }
                }
                val dataBytes = littleEndianInt(header, 40).toLong() and 0xffffffffL
                check(44L + dataBytes == length) { "诊断 WAV 片段头与实际数据长度不一致" }
            }
            val zip = ZipOutputStream(BufferedOutputStream(output))
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestFile.readBytes())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("events.jsonl"))
            zip.write(eventsFile.readBytes())
            zip.closeEntry()
            segments.forEach { file ->
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.finish()
            zip.flush()
        }
    }

    fun exportZipBytes(): ByteArray = ByteArrayOutputStream().also { exportZip(it) }.toByteArray()

    /**
     * Permanently remove all locally saved diagnostics (audio, events, manifest), including any
     * previous/crash-recovered sessions under rootDirectory. Returns false and keeps every visible
     * record/state untouched when deletion fails, so callers can offer retry.
     * Callers on the Android main thread must invoke this on a background dispatcher.
     */
    fun deleteAll(): Boolean {
        synchronized(gateLock) {
            if (recording.get() || stopRequested) stop("delete")
            val thread = synchronized(bufferLock) { writer }
            if (thread != null && thread.isAlive) return false
            if (sessionStartedAt != 0L && !writerCompleted) return false
            val dir = rootDirectory ?: sessionDirectory
            if (dir != null && dir.exists()) {
                val deleted = runCatching { deleteTree(dir) }.getOrDefault(false)
                if (!deleted || dir.exists()) return false
            }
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
                writerCompleted = false
                writerFlushed = false
                writer = null
                incompleteSession = false
                recoveredSession = false
            }
            return true
        }
    }

    private fun recoverExistingSessions() {
        val root = rootDirectory ?: return
        if (!root.isDirectory) return
        val dirs = root.listFiles { file -> file.isDirectory && file.name.startsWith("session-") } ?: return
        if (dirs.isEmpty()) return
        val summaries = dirs.sortedWith(compareBy<File>({ sessionTimestamp(it) }, { it.name }))
            .mapNotNull { dir -> runCatching { recoverSessionDirectory(dir) }.getOrNull() }
        val latest = summaries.lastOrNull() ?: return
        synchronized(bufferLock) {
            events.clear()
            pendingEvents.clear()
            latest.events.forEach { events.addLast(it) }
            droppedFrames.set(latest.droppedFrames)
            sessionStartedAt = latest.startedAt
            sessionDirectory = latest.dir
            limitReason = ""
            stopReason = latest.stopReason
            segmentCount = latest.segmentCount
            pcmBytes = latest.pcmBytes
            savedSource = ""
            recording.set(false)
            stopRequested = false
            writer = null
            writerCompleted = true
            writerFlushed = true
            incompleteSession = latest.incomplete
            recoveredSession = latest.recovered
        }
    }

    private fun recoverSessionDirectory(dir: File): SessionSummary? {
        val manifestFile = File(dir, "manifest.json")
        val eventsFile = File(dir, "events.jsonl")
        val existingManifest = readJsonObject(manifestFile)
        val wavs = wavFiles(dir)
        val eventLines = if (eventsFile.isFile) {
            runCatching { eventsFile.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val parsedEvents = parseEventLines(eventLines)
        val manifestHealthy = existingManifest != null &&
            existingManifest.optString("schema") == "live-diagnostics-v1" &&
            existingManifest.has("startedAtEpochMs") &&
            existingManifest.has("incomplete") &&
            existingManifest.has("segments") &&
            existingManifest.has("events")
        val manifestIncomplete = existingManifest?.optBoolean("incomplete", false) == true
        val manifestRecovered = existingManifest?.optBoolean("recovered", false) == true
        val eventsHealthy = eventsFile.isFile && parsedEvents.rawLines.isNotEmpty() &&
            parsedEvents.invalidCount == 0
        val wavsHealthy = wavs.all { isWavFinalized(it) }
        if (manifestHealthy && !manifestIncomplete && wavsHealthy && eventsHealthy) {
            val pcm = existingManifest!!.optLong("pcmBytes", -1L).takeIf { it >= 0 }
                ?: wavs.sumOf { wavDataBytes(it) }
            val eventCount = if (parsedEvents.rawLines.isNotEmpty()) {
                parsedEvents.rawLines.size
            } else {
                existingManifest.optInt("events", 0)
            }
            return SessionSummary(
                dir = dir,
                startedAt = existingManifest.optLong("startedAtEpochMs", 0L).takeIf { it > 0 }
                    ?: sessionTimestamp(dir),
                stopReason = existingManifest.optString("stopReason", ""),
                incomplete = false,
                recovered = false,
                pcmBytes = pcm,
                segmentCount = wavs.size,
                eventCount = eventCount,
                droppedFrames = existingManifest.optLong("droppedFrames", 0L),
                events = parsedEvents.events,
            )
        }
        if (manifestHealthy && manifestIncomplete && manifestRecovered && wavsHealthy && eventsHealthy) {
            val pcm = existingManifest!!.optLong("pcmBytes", -1L).takeIf { it >= 0 }
                ?: wavs.sumOf { wavDataBytes(it) }
            val eventCount = if (parsedEvents.rawLines.isNotEmpty()) {
                parsedEvents.rawLines.size
            } else {
                existingManifest.optInt("events", 0)
            }
            return SessionSummary(
                dir = dir,
                startedAt = existingManifest.optLong("startedAtEpochMs", 0L).takeIf { it > 0 }
                    ?: sessionTimestamp(dir),
                stopReason = existingManifest.optString("stopReason", "recovered_after_abnormal_exit"),
                incomplete = true,
                recovered = true,
                pcmBytes = pcm,
                segmentCount = wavs.size,
                eventCount = eventCount,
                droppedFrames = existingManifest.optLong("droppedFrames", 0L),
                events = parsedEvents.events,
            )
        }

        // Unfinished/partial session after process termination (or interrupted recovery): repair
        // WAV headers from actual file length, keep only valid JSON event lines, append a bounded
        // recovery marker once, and write a valid manifest clearly marked incomplete.
        for (wav in wavs) {
            repairWav(wav)
        }
        val repairedWavs = wavFiles(dir)
        val repairedPcmBytes = repairedWavs.sumOf { wavDataBytes(it) }
        val recordedDurationMs = repairedPcmBytes * 1_000L / 32_000L
        val lastEventOffsetMs = parsedEvents.events.maxOfOrNull { it.offsetMs } ?: 0L
        // Re-serialize only recognized event fields so crash repair drops any unknown/truncated data.
        val validEvents = ArrayList<LiveDiagnosticEvent>(parsedEvents.events)
        val droppedEventLines = parsedEvents.invalidCount
        val alreadyMarkedRecovered = validEvents.any { it.kind == LiveDiagnosticEventKind.RECORDING_RECOVERED }
        val startedAt = existingManifest?.optLong("startedAtEpochMs", 0L)?.takeIf { it > 0 }
            ?: sessionTimestamp(dir)
        val droppedFrames = existingManifest?.optLong("droppedFrames", 0L) ?: 0L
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
        val recoveredAt = clock()
        val manifestText = buildManifest(
            startedAt = startedAt,
            stoppedAt = recoveredAt.coerceAtLeast(startedAt),
            stopReason = "recovered_after_abnormal_exit",
            droppedFrames = droppedFrames,
            pcmBytes = repairedPcmBytes,
            segments = repairedWavs,
            eventCount = validLines.size,
            incomplete = true,
            recovered = true,
            recoveredAt = recoveredAt,
            droppedEventLines = droppedEventLines,
        )
        writeTextFileAtomically(File(dir, "events.jsonl"), validLines.joinToString("\n"))
        writeTextFileAtomically(manifestFile, manifestText)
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

    private fun readJsonObject(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun parseEventLines(lines: List<String>): ParsedEvents {
        val rawLines = ArrayList<String>()
        val parsed = ArrayList<LiveDiagnosticEvent>()
        var invalidCount = 0
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
            if (json == null) {
                invalidCount++
                continue
            }
            val event = eventFromJson(json)
            if (event == null) {
                invalidCount++
                continue
            }
            rawLines.add(trimmed)
            parsed.add(event)
        }
        return ParsedEvents(rawLines, parsed, invalidCount)
    }

    private fun eventFromJson(json: JSONObject): LiveDiagnosticEvent? {
        val kind = LiveDiagnosticEventKind.values().firstOrNull { it.name == json.optString("event") } ?: return null
        return LiveDiagnosticEvent(
            offsetMs = json.optLong("offsetMs", 0L).coerceAtLeast(0L),
            kind = kind,
            source = json.optString("source", "").take(64),
            questionId = json.optionalLong("questionId"),
            requestId = json.optionalLong("requestId"),
            segmentId = json.optionalLong("segmentId"),
            revision = json.optionalInt("revision"),
            elapsedMs = json.optionalLong("elapsedMs"),
            outcome = json.optString("outcome", "").take(128),
            errorClass = json.optString("errorClass", "").take(64),
            chars = json.optionalInt("chars"),
            count = json.optionalInt("count"),
            droppedFrames = json.optionalLong("droppedFrames"),
            rawText = json.optString("rawText", "").take(240),
            correctedText = json.optString("correctedText", "").take(240),
        )
    }

    private fun JSONObject.optionalLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    private fun JSONObject.optionalInt(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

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

    private fun writeTextFileAtomically(target: File, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val temp = File(target.parentFile, target.name + ".tmp")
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
        if (temp.renameTo(target)) return
        if (target.exists() && !target.delete()) {
            runCatching { temp.delete() }
            throw java.io.IOException("无法替换诊断文件 ${target.name}")
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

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
