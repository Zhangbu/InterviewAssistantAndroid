package com.interviewassistant.android

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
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
 * - Audio comes only from PlaybackCaptureService's existing PCM entry (never opens a second microphone)
 *   and is dropped when the bounded queue is full; the audio thread never blocks on disk or network.
 * - Default OFF. Starting requires an explicit user action and stops at duration/size/segment limits
 *   or on stop/capture release/exception/service destroy. Nothing is written after stop().
 */
internal enum class LiveDiagnosticEventKind {
    RECORDING_STARTED, RECORDING_STOPPED, LIMIT_REACHED,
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
        if (source.isNotBlank()) append(" source=").append(source.take(32))
        questionId?.let { append(" qid=").append(it) }
        requestId?.let { append(" rid=").append(it) }
        segmentId?.let { append(" seg=").append(it) }
        revision?.let { append(" rev=").append(it) }
        elapsedMs?.let { append(" ms=").append(it) }
        if (outcome.isNotBlank()) append(" outcome=").append(outcome.take(64))
        if (errorClass.isNotBlank()) append(" error=").append(errorClass.take(32))
        chars?.let { append(" chars=").append(it) }
        count?.let { append(" count=").append(it) }
        droppedFrames?.let { append(" dropped=").append(it) }
    }

    /**
     * Local diagnostic-file representation (events.jsonl / export only). Includes optional raw and
     * corrected transcript excerpts for the same segment so they can be compared side by side.
     * Never used for logcat or network transport.
     */
    fun toFileLine(): String = buildString {
        append(toLogLine())
        if (rawText.isNotBlank()) append(" raw=").append(quoteField(rawText.take(240)))
        if (correctedText.isNotBlank()) append(" corrected=").append(quoteField(correctedText.take(240)))
    }

    private fun quoteField(value: String): String = buildString {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("?") else append(ch)
            }
        }
        append('"')
    }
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

    private val gateLock = Any()
    private val bufferLock = java.lang.Object()
    private val queue = ArrayDeque<PendingFrame>()
    private val recording = AtomicBoolean(false)
    private val droppedFrames = AtomicLong(0)
    private val events = ArrayDeque<LiveDiagnosticEvent>()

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

    fun isRecording(): Boolean = recording.get()

    /** Must only be called after an explicit user confirmation. Returns true only when capturing. */
    fun start(source: String = "MEDIA"): Boolean {
        synchronized(gateLock) {
            if (recording.get()) return true
            if (rootDirectory == null) return false
            val previousWriter = synchronized(bufferLock) { writer }
            if (previousWriter != null && previousWriter.isAlive && !writerCompleted) return false
            val started = clock()
            val dir = File(rootDirectory, "session-$started").apply { mkdirs() }
            if (!dir.isDirectory) return false
            val newWriter: Thread
            synchronized(bufferLock) {
                queue.clear()
                droppedFrames.set(0)
                events.clear()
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
        while (events.size > maxEvents) events.removeFirst()
    }

    /** Stop and flush on explicit user stop, capture stop, error or service destroy. */
    fun stop(reason: String = "user_stop") {
        synchronized(bufferLock) {
            if (!recording.get() && !stopRequested) return
            if (recording.get()) {
                recordInternal(LiveDiagnosticEventKind.RECORDING_STOPPED, outcome = reason)
                stopReason = reason
            }
            recording.set(false)
            stopRequested = true
            bufferLock.notifyAll()
        }
        val thread = synchronized(gateLock) { writer }
        if (thread != null && thread !== Thread.currentThread()) {
            // Wait until the writer has closed WAV headers, synced, and written manifest.json/events.jsonl.
            val deadline = System.currentTimeMillis() + 10_000L
            while (thread.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { thread.join(100L) }
            }
        }
        savedSource = ""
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
            recording.set(false)
            stopRequested = true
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
        val manifest = buildManifest(reason, started)
        val manifestFile = File(dir, "manifest.json")
        val eventsFile = File(dir, "events.jsonl")
        manifestFile.writeText(manifest, Charsets.UTF_8)
        eventsFile.writeText(recentEvents().joinToString("\n") { it.toFileLine() }, Charsets.UTF_8)
        manifestFile.isFile && eventsFile.isFile
    }.getOrDefault(false)

    private fun buildManifest(reason: String, started: Long): String = buildString {
        val dir = sessionDirectory
        val segments = dir?.listFiles { file -> file.name.startsWith("segment-") && file.extension == "wav" }
            ?.sortedBy { it.name }.orEmpty()
        append("{\n")
        append("  \"schema\": \"live-diagnostics-v1\",\n")
        append("  \"startedAtEpochMs\": ").append(started).append(",\n")
        append("  \"stoppedAtEpochMs\": ").append(clock()).append(",\n")
        append("  \"sampleRate\": 16000,\n  \"channels\": 1,\n  \"bitsPerSample\": 16,\n")
        append("  \"stopReason\": \"").append(jsonEscape(limitReason.ifBlank { stopReason.ifBlank { reason } })).append("\",\n")
        append("  \"droppedFrames\": ").append(droppedFrames.get()).append(",\n")
        append("  \"pcmBytes\": ").append(pcmBytes).append(",\n")
        append("  \"segments\": [")
        segments.forEachIndexed { index, file ->
            if (index > 0) append(",")
            append("{\"name\":\"").append(file.name).append("\",\"bytes\":").append(file.length()).append("}")
        }
        append("],\n")
        append("  \"events\": ").append(events.size).append(",\n")
        append("  \"privacy\": \"No keys, résumé profile text, prompts or raw error bodies are stored. Optional raw/corrected transcript excerpts for the current spoken segment are kept only in this local opt-in session and are never written to normal logs or uploaded.\"\n")
        append("}\n")
    }

    /**
     * Export the completed session (on-disk manifest, events and WAV segments) to a zip stream.
     * Only allowed after recording has stopped and the writer has closed every WAV header and flushed
     * manifest.json/events.jsonl; concurrent start/export/delete are serialized by gateLock.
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
            val segments = dir.listFiles { file -> file.name.startsWith("segment-") && file.extension == "wav" }
                ?.sortedBy { it.name }.orEmpty()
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
                val dataBytes = (header[40].toLong() and 0xff) or
                    ((header[41].toLong() and 0xff) shl 8) or
                    ((header[42].toLong() and 0xff) shl 16) or
                    ((header[43].toLong() and 0xff) shl 24)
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
     * Permanently remove all locally saved diagnostics (audio, events, manifest). Returns false and
     * keeps every visible record/state untouched when deletion fails, so callers can offer retry.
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
            }
            return true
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
            val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray())
            header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
            header.putShort(2).putShort(16).put("data".toByteArray()).putInt(dataBytes)
            raf.write(header.array())
        }

        fun write(samples: ShortArray) {
            val buffer = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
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

    private fun jsonEscape(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("?") else append(ch)
            }
        }
    }
}
