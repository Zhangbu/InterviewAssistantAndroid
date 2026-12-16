package com.interviewassistant.android

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipInputStream

/**
 * Independent-audit regressions for the five rejected LIVE-11/12/13 items.
 *
 * All network paths here are simulated with in-process fake transports (OkHttp interceptors or
 * injected fake WebSockets). No test reads real credentials, touches the network, or uses a device.
 */
class LiveAuditFixRegressionTest {
    private fun tempDir(): File = Files.createTempDirectory("live-audit-test").toFile()

    private fun awaitCondition(timeoutMs: Long = 4_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(20L)
        }
        return condition()
    }

    private fun awaitRecovery(recorder: LiveDiagnosticsRecorder, timeoutMs: Long = 4_000L) {
        assertTrue("initial recovery must finish asynchronously", awaitCondition(timeoutMs) { !recorder.snapshot().recovering })
    }

    private fun ByteBufferHeaderData(header: ByteArray): Long =
        (header[40].toLong() and 0xff) or ((header[41].toLong() and 0xff) shl 8) or
            ((header[42].toLong() and 0xff) shl 16) or ((header[43].toLong() and 0xff) shl 24)

    private fun finalizedWav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
        header.putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII)).putInt(pcm.size)
        return header.array() + pcm
    }

    private fun unfinalizedWav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
        header.putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII)).putInt(0)
        return header.array() + pcm
    }

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        return entries
    }

    // ---- LIVE-11: export only after stop + writer flush, delete result, concurrency ----

    @Test
    fun live11RecordingRefusesExportUntilWriterFlushesAndExportsValidatedDiskArtifacts() {
        val dir = tempDir()
        try {
            val recorder = LiveDiagnosticsRecorder(
                dir,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                maxSegments = 8,
                maxSegmentBytes = 64_000,
            )
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            val block = ShortArray(800) { index -> (index % 50).toShort() }
            recorder.offerPcm(block, block.size, "MEDIA")
            recorder.record(
                LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED,
                source = "ORAL",
                rawText = "本地原句",
                correctedText = "本地纠错",
            )
            assertTrue(awaitCondition {
                val snapshot = recorder.snapshot()
                snapshot.segmentCount >= 1 && snapshot.pcmBytes > 0
            })

            // While recording: export is refused by the recorder itself and UI state is not ready.
            assertTrue(recorder.isRecording())
            assertFalse(recorder.snapshot().exportReady)
            val blocked = runCatching { recorder.exportZipBytes() }.exceptionOrNull()
            assertNotNull("export must be refused while recording", blocked)
            assertTrue(blocked!!.message.orEmpty().contains("停止"))

            recorder.stop("user_stop")
            val stopped = recorder.snapshot()
            assertFalse(stopped.recording)
            assertTrue("writer must backfill WAV headers and flush manifest/events", stopped.exportReady)
            val sessionDir = stopped.sessionDirectory!!
            val diskWav = File(sessionDir, "segment-0000.wav")
            assertTrue(diskWav.isFile)
            val diskBytes = diskWav.readBytes()
            assertTrue(diskBytes.size > 44)
            assertEquals(44L + ByteBufferHeaderData(diskBytes), diskBytes.size.toLong())

            val entries = zipEntries(recorder.exportZipBytes())
            assertTrue(entries.containsKey("manifest.json"))
            assertTrue(entries.containsKey("events.jsonl"))
            assertEquals(diskBytes.toList(), entries["segment-0000.wav"]!!.toList())
            val manifest = String(entries["manifest.json"]!!, Charsets.UTF_8)
            assertTrue(manifest.contains("live-diagnostics-v1"))
            assertTrue(manifest.contains("\"segments\""))
            assertTrue(manifest.contains("segment-0000.wav"))
            val manifestJson = JSONObject(manifest)
            assertEquals("live-diagnostics-v1", manifestJson.getString("schema"))
            assertFalse(manifestJson.getBoolean("incomplete"))
            val events = String(entries["events.jsonl"]!!, Charsets.UTF_8)
            assertTrue(events.contains("RECORDING_STOPPED"))
            assertTrue(events.contains("user_stop"))
            assertTrue(events.contains("TRANSCRIPTION_FINALIZED"))
            val eventLines = events.lines().filter { it.isNotBlank() }
            assertTrue(eventLines.isNotEmpty())
            eventLines.forEach { JSONObject(it) }

            // On-disk verification: missing events or a mismatched WAV header are both refused.
            val eventsFile = File(sessionDir, "events.jsonl")
            val savedEvents = eventsFile.readBytes()
            assertTrue(eventsFile.delete())
            assertTrue(runCatching { recorder.exportZipBytes() }.isFailure)
            eventsFile.writeBytes(savedEvents)
            val tampered = diskBytes.copyOf().also { it[40] = (it[40] + 1).toByte() }
            diskWav.writeBytes(tampered)
            assertTrue(runCatching { recorder.exportZipBytes() }.isFailure)
            diskWav.writeBytes(diskBytes)
            assertTrue(recorder.exportZipBytes().isNotEmpty())
            assertTrue(recorder.deleteAll())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun live11ConcurrentExportAndDeleteAreSerializedAndNeverCorruptArchive() {
        val dir = tempDir()
        try {
            val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            val block = ShortArray(1_600) { 5 }
            recorder.offerPcm(block, block.size, "MEDIA")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
            recorder.stop("user_stop")
            assertTrue(recorder.snapshot().exportReady)

            val slow = BlockingOutputStream()
            var exportError: Throwable? = null
            val exportThread = Thread({
                runCatching { recorder.exportZip(slow) }.onFailure { exportError = it }
            }, "diag-export")
            exportThread.start()
            assertTrue(slow.entered.await(3, TimeUnit.SECONDS))

            var deleteResult: Boolean? = null
            val deleteDone = CountDownLatch(1)
            val deleteThread = Thread({
                deleteResult = recorder.deleteAll()
                deleteDone.countDown()
            }, "diag-delete")
            deleteThread.start()
            Thread.sleep(150L)
            assertFalse("delete must wait for the in-flight export to release the gate lock",
                deleteDone.await(50, TimeUnit.MILLISECONDS))

            slow.release.countDown()
            exportThread.join(3_000L)
            deleteThread.join(3_000L)
            assertFalse(exportThread.isAlive)
            assertFalse(deleteThread.isAlive)
            assertNull(exportError)
            assertTrue(deleteDone.await(1, TimeUnit.SECONDS))
            assertEquals(true, deleteResult)

            val entries = zipEntries(slow.toByteArray())
            assertTrue(entries.containsKey("manifest.json"))
            assertTrue(entries.containsKey("events.jsonl"))
            assertTrue(entries.keys.any { it.startsWith("segment-") && it.endsWith(".wav") })
            assertFalse(dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun live11DeleteFailureKeepsVisibleRecordExportableAndRetriesSuccessfully() {
        val dir = tempDir()
        try {
            var mode = "fail"
            val recorder = LiveDiagnosticsRecorder(
                dir,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                deleteTree = { file ->
                    when (mode) {
                        "fail" -> false
                        "lie" -> true
                        else -> file.deleteRecursively()
                    }
                },
            )
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            val block = ShortArray(800) { 2 }
            recorder.offerPcm(block, block.size, "MEDIA")
            recorder.record(LiveDiagnosticEventKind.ERROR, outcome = "synthetic_failure")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
            recorder.stop("user_stop")
            val ready = recorder.snapshot()
            assertTrue(ready.exportReady)
            val sessionDir = ready.sessionDirectory!!
            assertTrue(sessionDir.isDirectory)
            val beforeEvents = recorder.recentEvents().size
            assertTrue(beforeEvents >= 3)

            assertFalse(recorder.deleteAll())
            assertTrue("failed deletion must keep session files", sessionDir.isDirectory)
            val afterFailure = recorder.snapshot()
            assertEquals(ready.segmentCount, afterFailure.segmentCount)
            assertEquals(ready.pcmBytes, afterFailure.pcmBytes)
            assertEquals(sessionDir, afterFailure.sessionDirectory)
            assertEquals(beforeEvents, recorder.recentEvents().size)
            assertTrue(recorder.exportZipBytes().isNotEmpty())

            // deleteTree returning true while leaving files behind is still a failure and keeps state.
            mode = "lie"
            assertFalse(recorder.deleteAll())
            assertTrue(sessionDir.isDirectory)
            assertEquals(beforeEvents, recorder.recentEvents().size)
            assertEquals(sessionDir, recorder.snapshot().sessionDirectory)

            // Retry succeeds and only then clears the visible record.
            mode = "ok"
            assertTrue(recorder.deleteAll())
            assertFalse(dir.exists())
            val cleared = recorder.snapshot()
            assertNull(cleared.sessionDirectory)
            assertEquals(0, cleared.segmentCount)
            assertEquals(0L, cleared.pcmBytes)
            assertTrue(recorder.recentEvents().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun live11EventsJsonlIsStrictEscapedJsonAndNormalLogsStayedContentFree() {
        val dir = tempDir()
        try {
            val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            val trickyRaw = "他说：\"带引号\"\\路径\n第二行\t制表\u0001控制😀"
            val trickyCorrected = "Corrected: \"quoted\" \\ backslash\r\nline2"
            recorder.record(
                LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED,
                source = "ORAL\nINJECT",
                questionId = 9,
                outcome = "finalized\nnext",
                rawText = trickyRaw,
                correctedText = trickyCorrected,
            )
            recorder.record(LiveDiagnosticEventKind.ANSWER_SKIPPED, source = "ANSWER", questionId = 1,
                outcome = "model_non_question", chars = 5)
            val event = recorder.recentEvents().first { it.kind == LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED }
            val logLine = event.toLogLine()
            assertEquals("normal log line must be single-line and content-free", 1, logLine.lines().size)
            assertFalse(logLine.contains("他说"))
            assertFalse(logLine.contains("quoted"))
            assertFalse(logLine.contains("Corrected"))
            assertFalse(logLine.contains("spring", true))
            assertTrue(logLine.contains("TRANSCRIPTION_FINALIZED"))
            assertTrue(logLine.contains("source=ORAL INJECT"))
            assertFalse(logLine.contains("\n"))
            assertFalse(logLine.contains("\t"))
            assertTrue(logLine.contains("outcome=finalized next"))

            val direct = JSONObject(event.toFileLine())
            assertEquals("TRANSCRIPTION_FINALIZED", direct.getString("event"))
            assertEquals(trickyRaw, direct.getString("rawText"))
            assertEquals(trickyCorrected, direct.getString("correctedText"))
            assertEquals("finalized\nnext", direct.getString("outcome"))
            assertFalse("one event must serialize to one line", event.toFileLine().contains("\n"))

            recorder.stop("user_stop")
            val sessionDir = recorder.snapshot().sessionDirectory!!
            val eventsText = File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
            val lines = eventsText.lines().filter { it.isNotBlank() }
            assertEquals(recorder.recentEvents().size, lines.size)
            val objects = lines.map { JSONObject(it) }
            assertTrue(objects.any {
                it.optString("rawText") == trickyRaw &&
                    it.optString("correctedText") == trickyCorrected &&
                    it.optString("outcome") == "finalized\nnext"
            })
            assertTrue(objects.any { it.optString("event") == "ANSWER_SKIPPED" })
            assertFalse(eventsText.contains("Bearer"))
            val manifest = JSONObject(File(sessionDir, "manifest.json").readText(Charsets.UTF_8))
            assertEquals("live-diagnostics-v1", manifest.getString("schema"))
            assertFalse(manifest.getBoolean("incomplete"))

            val entries = zipEntries(recorder.exportZipBytes())
            val exportedLines = String(entries["events.jsonl"]!!, Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }
            assertEquals(lines.size, exportedLines.size)
            exportedLines.forEach { JSONObject(it) }
            assertTrue(recorder.deleteAll())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun live11CrashRecoveryRepairsWavManifestEventsAndRespectsDeleteAndAuthorization() {
        val root = tempDir()
        try {
            val sessionDir = File(root, "session-1700000000000").apply { mkdirs() }
            val pcm = ByteArray(3_200) { index -> (index % 251).toByte() }
            val wav = File(sessionDir, "segment-0000.wav")
            wav.writeBytes(unfinalizedWav(pcm))
            // Abnormal exit: events.jsonl is partially written / truncated and manifest.json is absent.
            val validLine = JSONObject()
                .put("offsetMs", 12)
                .put("event", "ANSWER_REQUESTED")
                .put("source", "ANSWER")
                .put("apiKey", "sk-should-not-survive-recovery")
                .toString()
            val truncatedLine = "{\"offsetMs\":13,\"event\":\"TRANSCRIPTION_FINALIZED\",\"rawText\":\"private partial"
            File(sessionDir, "events.jsonl").writeText(validLine + "\n" + truncatedLine, Charsets.UTF_8)

            val recorder = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            val snap = recorder.snapshot()
            assertFalse("recovery must never auto-start recording", snap.recording)
            assertTrue(snap.incomplete)
            assertTrue(snap.recovered)
            assertTrue(snap.exportReady)
            assertEquals(sessionDir, snap.sessionDirectory)
            assertEquals(3_200L, snap.pcmBytes)

            val repairedWav = wav.readBytes()
            assertEquals(44 + pcm.size, repairedWav.size)
            assertTrue(pcm.contentEquals(repairedWav.copyOfRange(44, repairedWav.size)))
            assertEquals(3_200L, ByteBufferHeaderData(repairedWav))
            assertEquals(36L + 3_200L, (repairedWav[4].toLong() and 0xff) or
                ((repairedWav[5].toLong() and 0xff) shl 8) or
                ((repairedWav[6].toLong() and 0xff) shl 16) or
                ((repairedWav[7].toLong() and 0xff) shl 24))

            val manifestFile = File(sessionDir, "manifest.json")
            val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
            assertEquals("live-diagnostics-v1", manifest.getString("schema"))
            assertTrue(manifest.getBoolean("incomplete"))
            assertTrue(manifest.getBoolean("recovered"))
            assertEquals("recovered_after_abnormal_exit", manifest.getString("stopReason"))
            assertEquals(1, manifest.getJSONArray("segments").length())
            assertEquals(3_200L, manifest.getLong("pcmBytes"))
            assertEquals(1, manifest.getInt("droppedEventLines"))
            val eventLines = File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }
            val eventObjects = eventLines.map { JSONObject(it) }
            assertEquals(manifest.getInt("events"), eventObjects.size)
            assertEquals(2, eventLines.size)
            assertTrue(eventObjects.any { it.optString("event") == "ANSWER_REQUESTED" })
            val recoveryEvent = eventObjects.single { it.optString("event") == "RECORDING_RECOVERED" }
            assertEquals("incomplete_recovered", recoveryEvent.getString("outcome"))
            assertEquals(1, recoveryEvent.getInt("count"))
            assertFalse(File(sessionDir, "events.jsonl").readText(Charsets.UTF_8).contains("private partial"))
            val recoveredEventsText = File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
            assertFalse(recoveredEventsText.contains("sk-should-not-survive-recovery"))
            assertFalse(recoveredEventsText.contains("apiKey"))

            val entries = zipEntries(recorder.exportZipBytes())
            val exportedEvents = String(entries["events.jsonl"]!!, Charsets.UTF_8)
            assertTrue(exportedEvents.lines().filter { it.isNotBlank() }.all {
                runCatching { JSONObject(it); true }.getOrDefault(false)
            })
            assertTrue(JSONObject(String(entries["manifest.json"]!!, Charsets.UTF_8)).getBoolean("incomplete"))
            assertTrue(repairedWav.contentEquals(entries["segment-0000.wav"]!!))

            // Second startup is idempotent: no duplicate recovery event and no file churn.
            val manifestBefore = manifestFile.readText(Charsets.UTF_8)
            val eventsBefore = File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
            val second = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(second)
            assertTrue(second.snapshot().incomplete)
            assertEquals(2, second.snapshot().eventCount)
            assertEquals(manifestBefore, manifestFile.readText(Charsets.UTF_8))
            assertEquals(eventsBefore, File(sessionDir, "events.jsonl").readText(Charsets.UTF_8))

            assertTrue(second.deleteAll())
            assertFalse(root.exists())
            // Deletion is respected across restart; construction never recreates deleted files or starts recording.
            val third = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(third)
            assertFalse(root.exists())
            assertFalse(third.isRecording())
            assertNull(third.snapshot().sessionDirectory)
            assertFalse(third.snapshot().incomplete)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun live11CrashRecoveryHandlesTruncatedSegmentAndCompletedSessionStaysComplete() {
        val root = tempDir()
        try {
            val truncatedDir = File(root, "session-1700000000100").apply { mkdirs() }
            File(truncatedDir, "segment-0000.wav").writeBytes(ByteArray(20) { 1 })
            val recovered = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recovered)
            assertTrue(recovered.snapshot().incomplete)
            val repaired = File(truncatedDir, "segment-0000.wav").readBytes()
            assertEquals(44, repaired.size)
            assertEquals(0L, ByteBufferHeaderData(repaired))
            assertEquals(44, JSONObject(File(truncatedDir, "manifest.json").readText(Charsets.UTF_8))
                .getJSONArray("segments").getJSONObject(0).getInt("bytes"))
            assertTrue(recovered.deleteAll())
            assertFalse(root.exists())

            val normal = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(normal)
            assertTrue(normal.start("MEDIA"))
            normal.offerPcm(ShortArray(800) { 3 }, 800, "MEDIA")
            assertTrue(awaitCondition { normal.snapshot().pcmBytes > 0 })
            normal.stop("user_stop")
            val sessionDir = normal.snapshot().sessionDirectory!!
            val manifestBefore = File(sessionDir, "manifest.json").readText(Charsets.UTF_8)
            val eventsBefore = File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
            assertFalse(JSONObject(manifestBefore).getBoolean("incomplete"))

            val second = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(second)
            assertFalse(second.isRecording())
            assertFalse(second.snapshot().incomplete)
            assertFalse(second.snapshot().recovered)
            assertTrue(second.snapshot().exportReady)
            assertEquals(sessionDir, second.snapshot().sessionDirectory)
            assertEquals(manifestBefore, File(sessionDir, "manifest.json").readText(Charsets.UTF_8))
            assertEquals(eventsBefore, File(sessionDir, "events.jsonl").readText(Charsets.UTF_8))
            assertTrue(second.exportZipBytes().isNotEmpty())
            assertTrue(second.deleteAll())
            assertFalse(root.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun live11IncrementalEventsAndUnfinalizedWavRecoverAfterAbnormalExit() {
        val liveRoot = tempDir()
        val recoveredRoot = tempDir()
        try {
            val recorder = LiveDiagnosticsRecorder(liveRoot, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(1_000) { index -> (index % 200).toShort() }, 1_000, "MEDIA")
            recorder.record(
                LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED,
                source = "ORAL_TRANSCRIPT",
                questionId = 3,
                outcome = "finalized",
                rawText = "增量事件原句",
                correctedText = "增量事件纠错",
            )
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes == 2_000L })
            val liveDir = recorder.snapshot().sessionDirectory!!
            val liveEvents = File(liveDir, "events.jsonl")
            assertTrue("events must be incrementally persisted before a crash",
                awaitCondition { liveEvents.isFile && liveEvents.readText(Charsets.UTF_8).contains("TRANSCRIPTION_FINALIZED") })
            liveEvents.readText(Charsets.UTF_8).lines().filter { it.isNotBlank() }.forEach { JSONObject(it) }
            assertFalse(File(liveDir, "manifest.json").exists())
            val wavCopy = File(liveDir, "segment-0000.wav").readBytes()
            assertEquals(44 + 2_000, wavCopy.size)
            assertEquals(0L, ByteBufferHeaderData(wavCopy))

            // Simulate process death: leave the original writer behind and recover a copied session dir.
            val crashedDir = File(recoveredRoot, "session-1700000000200").apply { mkdirs() }
            File(crashedDir, "segment-0000.wav").writeBytes(wavCopy)
            File(crashedDir, "events.jsonl").writeBytes(liveEvents.readBytes())

            val recovered = LiveDiagnosticsRecorder(recoveredRoot, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recovered)
            val snap = recovered.snapshot()
            assertTrue(snap.incomplete)
            assertTrue(snap.recovered)
            assertFalse(snap.recording)
            assertEquals(crashedDir, snap.sessionDirectory)
            assertEquals(2_000L, snap.pcmBytes)
            val repairedWav = File(crashedDir, "segment-0000.wav").readBytes()
            assertEquals(44 + 2_000, repairedWav.size)
            assertEquals(2_000L, ByteBufferHeaderData(repairedWav))
            assertTrue(wavCopy.copyOfRange(44, wavCopy.size)
                .contentEquals(repairedWav.copyOfRange(44, repairedWav.size)))
            val eventsAfter = File(crashedDir, "events.jsonl").readText(Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }.map { JSONObject(it) }
            assertTrue(eventsAfter.any {
                it.optString("event") == "TRANSCRIPTION_FINALIZED" &&
                    it.optString("rawText") == "增量事件原句" &&
                    it.optString("correctedText") == "增量事件纠错"
            })
            assertTrue(eventsAfter.any {
                it.optString("event") == "RECORDING_RECOVERED" &&
                    it.optString("outcome") == "incomplete_recovered"
            })
            val manifest = JSONObject(File(crashedDir, "manifest.json").readText(Charsets.UTF_8))
            assertTrue(manifest.getBoolean("incomplete"))
            assertTrue(manifest.getBoolean("recovered"))
            assertEquals(eventsAfter.size, manifest.getInt("events"))
            assertTrue(recovered.exportZipBytes().isNotEmpty())

            recorder.stop("user_stop")
            assertTrue(recorder.snapshot().exportReady)
            assertTrue(recorder.deleteAll())
            assertTrue(recovered.deleteAll())
            assertFalse(liveRoot.exists())
            assertFalse(recoveredRoot.exists())
        } finally {
            liveRoot.deleteRecursively()
            recoveredRoot.deleteRecursively()
        }
    }

    @Test
    fun live11RequestStopReturnsWithoutWaitingAndWriterFlushesAsynchronously() {
        val dir = tempDir()
        try {
            val recorder = LiveDiagnosticsRecorder(dir, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(800) { 7 }, 800, "MEDIA")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes == 1_600L })
            val startedNs = System.nanoTime()
            assertTrue(recorder.requestStop("capture_released"))
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            assertTrue("requestStop must not join the writer thread (took ${elapsedMs}ms)", elapsedMs < 500L)
            assertFalse(recorder.isRecording())
            assertFalse(recorder.snapshot().exportReady && recorder.snapshot().recording)
            assertTrue(awaitCondition { recorder.snapshot().exportReady })
            val snapshot = recorder.snapshot()
            assertFalse(snapshot.recording)
            assertFalse(snapshot.incomplete)
            val events = File(snapshot.sessionDirectory!!, "events.jsonl").readText(Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }.map { JSONObject(it) }
            val stopped = events.single { it.optString("event") == "RECORDING_STOPPED" }
            assertEquals("capture_released", stopped.getString("outcome"))
            val manifest = JSONObject(File(snapshot.sessionDirectory!!, "manifest.json").readText(Charsets.UTF_8))
            assertEquals("capture_released", manifest.getString("stopReason"))
            assertFalse(manifest.getBoolean("incomplete"))
            assertTrue(recorder.deleteAll())
            assertFalse(dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun live11ConcurrentStopCallsFlushOnceAndSlowDeleteKeepsStateForRetry() {
        val dir = tempDir()
        try {
            var mode = "fail"
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val recorder = LiveDiagnosticsRecorder(
                dir,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                deleteTree = { file ->
                    when (mode) {
                        "slow_fail" -> {
                            entered.countDown()
                            release.await(3, TimeUnit.SECONDS)
                            false
                        }
                        else -> file.deleteRecursively()
                    }
                },
            )
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(1_600) { 9 }, 1_600, "MEDIA")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })

            // Concurrent stop calls are safe and only record one RECORDING_STOPPED event.
            val ready = CountDownLatch(3)
            val stopThreads = (1..3).map { index ->
                Thread({
                    ready.countDown()
                    ready.await(2, TimeUnit.SECONDS)
                    recorder.stop(if (index == 1) "user_stop" else "concurrent_stop")
                }, "diag-stop-$index").also { it.start() }
            }
            stopThreads.forEach { it.join(5_000L) }
            assertTrue(stopThreads.none { it.isAlive })
            val stopped = recorder.snapshot()
            assertTrue(stopped.exportReady)
            assertFalse(stopped.recording)
            val stopEvents = recorder.recentEvents().count { it.kind == LiveDiagnosticEventKind.RECORDING_STOPPED }
            assertEquals(1, stopEvents)
            val sessionDir = stopped.sessionDirectory!!
            File(sessionDir, "events.jsonl").readText(Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }.forEach { JSONObject(it) }

            // Slow delete IO failure must keep visible records intact and still allow a later retry.
            mode = "slow_fail"
            var deleteResult: Boolean? = null
            val deleteThread = Thread({ deleteResult = recorder.deleteAll() }, "diag-slow-delete")
            deleteThread.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(sessionDir, recorder.snapshot().sessionDirectory)
            release.countDown()
            deleteThread.join(5_000L)
            assertFalse(deleteThread.isAlive)
            assertEquals(false, deleteResult)
            assertTrue(sessionDir.isDirectory)
            assertEquals(sessionDir, recorder.snapshot().sessionDirectory)
            assertTrue(recorder.exportZipBytes().isNotEmpty())

            mode = "ok"
            assertTrue(recorder.deleteAll())
            assertFalse(dir.exists())
            assertNull(recorder.snapshot().sessionDirectory)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class BlockingOutputStream : OutputStream() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val started = AtomicBoolean(false)
        private val delegate = ByteArrayOutputStream()

        private fun block() {
            if (started.compareAndSet(false, true)) {
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
            }
        }

        override fun write(b: Int) {
            block()
            delegate.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            block()
            delegate.write(b, off, len)
        }

        fun toByteArray(): ByteArray = synchronized(delegate) { delegate.toByteArray() }
    }

    // ---- LIVE-13 item 2: selected non-blank online correction enters transcript + judgment once ----

    @Test
    fun live13OnlineCorrectionPreservesRawInMainTranscriptAndJudgesInPlaceOnce() {
        TranscriptStore.clear()
        try {
            val generation = TranscriptStore.begin()
            val baseCount = TranscriptStore.state.value.finalizedCount
            TranscriptStore.appendFinalized(
                generation,
                listOf("什么是哈希表？"),
                SpeakerIdentity.OTHER,
                TranscriptEntrySource.LOCAL_ASR,
                "",
                AssistPipelineStage.TRANSCRIPT_FINALIZED,
            )
            val initial = TranscriptStore.state.value
            assertEquals(baseCount + 1, initial.finalizedCount)
            val initialTimeline = TranscriptStore.drainTimelineEvents()
            assertEquals("什么是哈希表？", initialTimeline.single().rawText)

            val now = 1_000L
            val queue = QuestionQueue(nowMs = { now })
            val session = SpokenQuestionSession()
            val actions = ArrayList<OralSessionAction>()
            val prompts = ArrayList<String>()
            var generating = false
            val dispatcher = TranscriptQuestionDispatcher(
                queue,
                nowMs = { now },
                oralSession = session,
                onOralAction = { actions += it },
            )
            dispatcher.baseline(baseCount)
            fun collect() {
                dispatcher.collect(
                    transcript = TranscriptStore.state.value,
                    autoAssist = true,
                    contextHints = "",
                    isGenerating = { generating },
                    canSubmit = { true },
                    vocabularyEntries = emptyList(),
                    submitAnswer = { prompt ->
                        prompts += prompt
                        generating = true
                    },
                )
            }

            collect()
            assertEquals(1, prompts.size)
            // Technical-term normalization may render 哈希表 as Hashtable, but the submitted question is the same.
            assertTrue("unexpected prompt: ${prompts.single()}", prompts.single().contains("Hashtable") || prompts.single().contains("哈希表"))
            val original = actions.filterIsInstance<OralSessionAction.Submit>().single().record
            assertEquals("什么是哈希表？", original.rawText)
            assertTrue(TranscriptStore.drainTimelineEvents().isEmpty())

            // Selected online correction replaces display text in place, keeps raw + count, no timeline event.
            assertTrue(TranscriptStore.applyOnlineCorrection(initial.finalizedCount, "什么是 HashMap？"))
            val correctedState = TranscriptStore.state.value
            assertEquals(baseCount + 1, correctedState.finalizedCount)
            assertEquals(listOf("什么是 HashMap？"), correctedState.finalized)
            assertEquals("什么是哈希表？", correctedState.rawFinalizedAt(0))
            assertEquals("什么是哈希表？", original.rawText)
            assertTrue(TranscriptStore.drainTimelineEvents().isEmpty())
            // Idempotent re-application reports success without changing anything.
            assertTrue(TranscriptStore.applyOnlineCorrection(initial.finalizedCount, "什么是 HashMap？"))
            assertEquals(correctedState, TranscriptStore.state.value)

            generating = false
            collect()
            assertEquals("selected correction must not cause a second submission", 1, prompts.size)
            val update = actions.filterIsInstance<OralSessionAction.Update>().single()
            assertEquals(original.id, update.record.id)
            assertEquals(original.revision, update.record.revision)
            assertEquals(original.revision, update.previousRevision)
            assertEquals(original.rawText, update.record.rawText)
            assertTrue(update.record.displayText.contains("HashMap"))
            val stored = session.recordFor(original.id)!!
            assertTrue(stored.displayText.contains("HashMap"))
            assertEquals("什么是哈希表？", stored.rawText)
            assertEquals(original.revision, stored.revision)
            assertEquals("什么是 HashMap？", TranscriptStore.state.value.finalized.single())
            assertEquals("什么是哈希表？", TranscriptStore.state.value.rawFinalizedAt(0))

            // Re-collecting the same corrected transcript does not re-emit actions or resubmit.
            val actionCount = actions.size
            generating = false
            collect()
            assertEquals(actionCount, actions.size)
            assertEquals(1, prompts.size)
        } finally {
            TranscriptStore.clear()
            TranscriptStore.status("test_done")
        }
    }

    @Test
    fun live13OnlineCorrectionCompletesPendingFragmentWithoutDuplicateSubmit() {
        TranscriptStore.clear()
        try {
            val generation = TranscriptStore.begin()
            val baseCount = TranscriptStore.state.value.finalizedCount
            val raw = "请比较 MySQL 数据库"
            TranscriptStore.appendFinalized(
                generation,
                listOf(raw),
                SpeakerIdentity.OTHER,
                TranscriptEntrySource.LOCAL_ASR,
                "",
                AssistPipelineStage.TRANSCRIPT_FINALIZED,
            )
            val now = 2_000L
            val queue = QuestionQueue(nowMs = { now })
            val session = SpokenQuestionSession()
            val actions = ArrayList<OralSessionAction>()
            val prompts = ArrayList<String>()
            var generating = false
            val dispatcher = TranscriptQuestionDispatcher(
                queue,
                nowMs = { now },
                oralSession = session,
                onOralAction = { actions += it },
            )
            dispatcher.baseline(baseCount)
            fun collect() {
                dispatcher.collect(
                    transcript = TranscriptStore.state.value,
                    autoAssist = true,
                    contextHints = "",
                    isGenerating = { generating },
                    canSubmit = { true },
                    submitAnswer = { prompt ->
                        prompts += prompt
                        generating = true
                    },
                )
            }

            collect()
            assertTrue("incomplete comparison must wait instead of submitting", prompts.isEmpty())
            assertTrue(actions.any { it is OralSessionAction.Wait })
            val pendingRecord = session.activeRecord!!
            assertTrue(pendingRecord.displayText.contains("MySQL"))

            val corrected = "请比较 MySQL 和 Redis 的区别？"
            assertTrue(TranscriptStore.applyOnlineCorrection(TranscriptStore.state.value.finalizedCount, corrected))
            val state = TranscriptStore.state.value
            assertEquals(1, state.finalized.size)
            assertEquals(corrected, state.finalized.single())
            assertEquals(raw, state.rawFinalizedAt(0))

            generating = false
            collect()
            assertEquals("completed correction must submit exactly once", 1, prompts.size)
            assertTrue(prompts.single().contains("MySQL"))
            assertTrue(prompts.single().contains("Redis"))
            val submit = actions.filterIsInstance<OralSessionAction.Submit>().last()
            assertEquals(pendingRecord.id, submit.record.id)
            assertEquals(raw, submit.record.rawText)
            assertTrue(submit.record.displayText.contains("Redis"))
            assertEquals(corrected, TranscriptStore.state.value.finalized.single())
            assertEquals(raw, TranscriptStore.state.value.rawFinalizedAt(0))

            generating = false
            collect()
            assertEquals(1, prompts.size)
        } finally {
            TranscriptStore.clear()
            TranscriptStore.status("test_done")
        }
    }

    // ---- LIVE-13 item 5: Doubao streaming review + DeepSeek ASR routing, authorization, timeout ----

    private fun doubaoCreds(): Credentials = Credentials(
        doubaoAppId = "fake-app",
        doubaoToken = "fake-token",
        doubaoResource = "fake-resource",
        deepSeekAsrKey = "fake-asr",
        speechProviderId = DOUBAO_ASR_ID,
        speechRouteMode = SpeechRouteMode.DUAL_COMPARE.wire,
    )

    private fun deepSeekCreds(): Credentials = Credentials(
        deepSeekKey = "fake-text-only",
        deepSeekAsrKey = "fake-asr",
        speechProviderId = DEEPSEEK_ASR_ID,
        speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
    )

    private fun syntheticJsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "ERR")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun gunzipBytes(raw: ByteArray): ByteArray =
        GZIPInputStream(raw.inputStream()).use { it.readBytes() }

    private fun doubaoFrame(
        payload: ByteArray,
        type: Int = 0x09,
        flags: Int = 0x03,
        sequence: Int = 1,
        gzip: Boolean = true,
    ): ByteString {
        val body = if (gzip) gzipBytes(payload) else payload
        return ByteBuffer.allocate(12 + body.size)
            .put(0x11)
            .put(((type shl 4) or (flags and 0x0f)).toByte())
            .put(0x11)
            .put(0)
            .putInt(sequence)
            .putInt(body.size)
            .put(body)
            .array()
            .toByteString()
    }

    private fun doubaoSuccessFrame(
        text: String,
        definite: Boolean,
        final: Boolean,
        flags: Int = if (final) 0x03 else 0x01,
    ): ByteString {
        val utterance = JSONObject().put("text", text).put("definite", definite)
        val result = JSONObject().put("utterances", JSONArray().put(utterance))
        val inner = JSONObject().put("result", result).apply {
            if (final) put("is_last_package", true)
        }
        val outer = JSONObject().put("payload_msg", inner.toString()).apply {
            if (final) put("is_last_package", true)
        }
        return doubaoFrame(outer.toString().toByteArray(Charsets.UTF_8), flags = flags)
    }

    private fun doubaoErrorFrame(code: Int): ByteString =
        ByteBuffer.allocate(12)
            .put(0x11)
            .put(0xf0.toByte())
            .put(0)
            .put(0)
            .putInt(code)
            .putInt(0)
            .array()
            .toByteString()

    private data class DecodedEngineFrame(
        val type: Int,
        val flags: Int,
        val sequence: Int,
        val compression: Int,
        val payload: ByteArray,
    )

    private fun decodeEngineFrame(frame: ByteString): DecodedEngineFrame {
        val bytes = frame.toByteArray()
        require(bytes.size >= 12)
        assertEquals(0x11, bytes[0].toInt() and 0xff)
        val type = (bytes[1].toInt() and 0xff) ushr 4
        val flags = bytes[1].toInt() and 0x0f
        val compression = bytes[2].toInt() and 0x0f
        val buffer = ByteBuffer.wrap(bytes)
        val sequence = buffer.getInt(4)
        val size = buffer.getInt(8)
        require(size >= 0 && 12 + size <= bytes.size)
        val raw = bytes.copyOfRange(12, 12 + size)
        val payload = if (compression == 1 && raw.isNotEmpty()) gunzipBytes(raw) else raw
        return DecodedEngineFrame(type, flags, sequence, compression, payload)
    }

    private class FakeWebSocket(
        private val request: Request,
        private val listener: WebSocketListener,
    ) : WebSocket {
        val sent = CopyOnWriteArrayList<ByteString>()
        @Volatile var canceled = 0
        @Volatile var closed = 0

        override fun request(): Request = request
        override fun queueSize(): Long = 0L
        override fun send(text: String): Boolean {
            sent += text.toByteArray(Charsets.UTF_8).toByteString()
            return true
        }

        override fun send(bytes: ByteString): Boolean {
            sent += bytes
            return true
        }

        override fun close(code: Int, reason: String?): Boolean {
            closed++
            return true
        }

        override fun cancel() {
            canceled++
        }

        fun open() {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()
            listener.onOpen(this, response)
        }

        fun message(bytes: ByteString) = listener.onMessage(this, bytes)
        fun failure(error: Throwable = IOException("simulated"), response: Response? = null) =
            listener.onFailure(this, error, response)
    }

    private class TestTimeoutScheduler : SpeechTimeoutScheduler {
        val blocks = ArrayList<() -> Unit>()
        var cancelCount = 0
        override fun schedule(delayMs: Long, block: () -> Unit): SpeechReviewCancellation {
            blocks += block
            return object : SpeechReviewCancellation {
                override fun cancel() { cancelCount++ }
            }
        }
    }

    @Test
    fun onlineReviewEngineEnforcesAuthorizationAndUsesRealProviderEndpointsOnly() {
        val requests = CopyOnWriteArrayList<Request>()
        val bodies = CopyOnWriteArrayList<ByteArray>()
        val callCounter = java.util.concurrent.atomic.AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            bodies += Buffer().also { buffer -> request.body?.writeTo(buffer) }.readByteArray()
            val index = callCounter.incrementAndGet()
            when {
                request.url.toString() == "https://api.deepseek.com/v1/tools/asr" && index == 1 ->
                    syntheticJsonResponse(request, 200, "{\"text\":\"在线 DeepSeek 复核\"}")
                request.url.toString() == "https://api.deepseek.com/v1/tools/asr" && index == 2 ->
                    syntheticJsonResponse(request, 429, "{\"error\":\"rate\"}")
                else -> syntheticJsonResponse(request, 404, "{}")
            }
        }.build()
        try {
            val wsRequests = CopyOnWriteArrayList<Request>()
            var socket: FakeWebSocket? = null
            val engine = OnlineAsrReviewEngine(
                client,
                openDoubaoWebSocket = { request, listener ->
                    wsRequests += request
                    FakeWebSocket(request, listener).also { socket = it }
                },
            )

            // Local-only route never opens HTTP or WebSocket connections.
            val localOutcomes = ArrayList<SpeechReviewOutcome>()
            engine.review(
                Credentials(
                    deepSeekAsrKey = "fake-asr",
                    speechProviderId = LOCAL_ASR_ID,
                    speechRouteMode = SpeechRouteMode.LOCAL_ONLY.wire,
                ),
                ByteArray(128) { 1 },
                "zh-CN",
            ) { localOutcomes += it }
            assertEquals("NOT_AUTHORIZED", localOutcomes.single().errorClass)

            // Missing configs (including a text-chat key without a dedicated ASR key) never connect.
            val missingDeepSeek = ArrayList<SpeechReviewOutcome>()
            engine.review(
                Credentials(
                    deepSeekKey = "fake-text-only",
                    deepSeekAsrKey = "",
                    speechProviderId = DEEPSEEK_ASR_ID,
                    speechRouteMode = SpeechRouteMode.ONLINE_ONLY.wire,
                ),
                ByteArray(128) { 1 },
                "zh-CN",
            ) { missingDeepSeek += it }
            assertEquals("NO_CONFIG", missingDeepSeek.single().errorClass)

            val missingDoubao = ArrayList<SpeechReviewOutcome>()
            engine.review(
                Credentials(
                    doubaoAppId = "",
                    doubaoToken = "fake-token",
                    doubaoResource = "fake-resource",
                    speechProviderId = DOUBAO_ASR_ID,
                    speechRouteMode = SpeechRouteMode.DUAL_COMPARE.wire,
                ),
                ByteArray(128) { 1 },
                "zh-CN",
            ) { missingDoubao += it }
            assertEquals("NO_CONFIG", missingDoubao.single().errorClass)

            val emptyPcm = ArrayList<SpeechReviewOutcome>()
            engine.review(deepSeekCreds(), ByteArray(0), "zh-CN") { emptyPcm += it }
            assertEquals("EMPTY", emptyPcm.single().errorClass)
            assertTrue(requests.isEmpty())
            assertTrue(wsRequests.isEmpty())

            // DeepSeek review: multipart WAV to the real ASR endpoint; never a text chat endpoint.
            val firstOutcomes = CopyOnWriteArrayList<SpeechReviewOutcome>()
            val firstLatch = CountDownLatch(1)
            engine.review(deepSeekCreds(), ByteArray(640) { 7 }, "zh-CN") {
                firstOutcomes += it
                firstLatch.countDown()
            }
            assertTrue(firstLatch.await(5, TimeUnit.SECONDS))
            assertEquals("在线 DeepSeek 复核", firstOutcomes.single().text)
            assertEquals("", firstOutcomes.single().errorClass)
            assertEquals(1, requests.size)
            assertEquals("https://api.deepseek.com/v1/tools/asr", requests.single().url.toString())
            assertFalse(requests.single().url.toString().contains("chat"))
            assertEquals("Bearer fake-asr", requests.single().header("Authorization"))
            val multipart = String(bodies.single(), Charsets.ISO_8859_1)
            assertTrue(multipart.contains("review.wav"))
            assertTrue(multipart.contains("audio/wav"))
            assertTrue(multipart.contains("RIFF"))
            assertTrue(multipart.contains("WAVE"))
            assertTrue(wsRequests.isEmpty())

            // 429 maps to a classified rate-limit fallback signal and delivers only once.
            val secondOutcomes = CopyOnWriteArrayList<SpeechReviewOutcome>()
            val secondLatch = CountDownLatch(1)
            engine.review(deepSeekCreds(), ByteArray(640) { 8 }, "zh-CN") {
                secondOutcomes += it
                secondLatch.countDown()
            }
            assertTrue(secondLatch.await(5, TimeUnit.SECONDS))
            assertEquals("HTTP_429", secondOutcomes.single().errorClass)
            assertEquals(429, secondOutcomes.single().httpCode)
            assertTrue(secondOutcomes.single().rateLimited)
            assertEquals(2, requests.size)

            // Doubao review opens only the injected WebSocket; no HTTP request is made at all.
            val doubaoOutcomes = CopyOnWriteArrayList<SpeechReviewOutcome>()
            val doubaoDone = CountDownLatch(1)
            engine.review(doubaoCreds(), ByteArray(640) { 9 }, "zh-CN") {
                doubaoOutcomes += it
                doubaoDone.countDown()
            }
            assertEquals(1, wsRequests.size)
            assertEquals(2, requests.size)
            val ws = socket!!
            // OkHttp normalizes the wss:// request scheme to https:// in HttpUrl; the path and host match the real protocol.
            assertEquals("https://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", wsRequests.single().url.toString())
            assertEquals("openspeech.bytedance.com", wsRequests.single().url.host)
            assertEquals("/api/v3/sauc/bigmodel_async", wsRequests.single().url.encodedPath)
            assertEquals("fake-app", wsRequests.single().header("X-Api-App-Key"))
            assertEquals("fake-token", wsRequests.single().header("X-Api-Access-Key"))
            assertEquals("fake-resource", wsRequests.single().header("X-Api-Resource-Id"))
            ws.open()
            ws.message(doubaoSuccessFrame("豆包在线复核", definite = false, final = false))
            assertTrue(doubaoOutcomes.isEmpty())
            ws.message(doubaoSuccessFrame("豆包在线复核", definite = true, final = true))
            assertTrue(doubaoDone.await(5, TimeUnit.SECONDS))
            assertEquals("豆包在线复核", doubaoOutcomes.single().text)
            assertEquals("", doubaoOutcomes.single().errorClass)
            assertEquals(2, requests.size)
            assertTrue(requests.none { it.url.encodedPath.contains("chat") })
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun doubaoReviewStreamsRealBigModelProtocolFramesAndDeliversExactlyOnce() {
        val httpRequests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            httpRequests += chain.request()
            syntheticJsonResponse(chain.request(), 500, "{}")
        }.build()
        try {
            var capturedRequest: Request? = null
            var socket: FakeWebSocket? = null
            val engine = OnlineAsrReviewEngine(
                client,
                openDoubaoWebSocket = { request, listener ->
                    capturedRequest = request
                    FakeWebSocket(request, listener).also { socket = it }
                },
                nowMs = { 5_000L },
            )
            val pcm = ByteArray(7_000) { index -> (index % 251).toByte() }
            val outcomes = ArrayList<SpeechReviewOutcome>()
            val cancellation = engine.review(doubaoCreds(), pcm, "zh-CN") { outcomes += it }

            val ws = socket!!
            val request = capturedRequest!!
            // OkHttp normalizes the wss:// request scheme to https:// in HttpUrl; the path and host match the real protocol.
            assertEquals("https://openspeech.bytedance.com/api/v3/sauc/bigmodel_async", request.url.toString())
            assertEquals("openspeech.bytedance.com", request.url.host)
            assertEquals("/api/v3/sauc/bigmodel_async", request.url.encodedPath)
            assertEquals("fake-app", request.header("X-Api-App-Key"))
            assertEquals("fake-token", request.header("X-Api-Access-Key"))
            assertEquals("fake-resource", request.header("X-Api-Resource-Id"))
            assertEquals("-1", request.header("X-Api-Sequence"))
            assertFalse(request.header("X-Api-Request-Id").isNullOrBlank())
            assertEquals(request.header("X-Api-Request-Id"), request.header("X-Api-Connect-Id"))

            ws.open()
            val frames = ws.sent.map(::decodeEngineFrame)
            // init + 3 audio chunks (3200/3200/600) + negative-sequence final audio packet.
            assertEquals(5, frames.size)
            val init = frames[0]
            assertEquals(1, init.type)
            assertEquals(1, init.flags)
            assertEquals(1, init.compression)
            assertEquals(1, init.sequence)
            val initJson = JSONObject(String(init.payload, Charsets.UTF_8))
            assertEquals("pcm", initJson.getJSONObject("audio").getString("format"))
            assertEquals("raw", initJson.getJSONObject("audio").getString("codec"))
            assertEquals(16000, initJson.getJSONObject("audio").getInt("rate"))
            assertEquals(16, initJson.getJSONObject("audio").getInt("bits"))
            assertEquals(1, initJson.getJSONObject("audio").getInt("channel"))
            assertEquals("zh-CN", initJson.getJSONObject("audio").getString("language"))
            assertEquals("bigmodel", initJson.getJSONObject("request").getString("model_name"))
            assertTrue(initJson.getJSONObject("request").getBoolean("show_utterances"))
            assertTrue(initJson.getJSONObject("request").getBoolean("enable_nonstream"))
            assertTrue(initJson.getJSONObject("audio").has("format"))

            val chunks = frames.subList(1, 4)
            assertEquals(listOf(2, 3, 4), chunks.map { it.sequence })
            chunks.forEach { frame ->
                assertEquals(2, frame.type)
                assertEquals(1, frame.flags)
                assertEquals(1, frame.compression)
            }
            assertEquals(pcm.copyOfRange(0, 3_200).toList(), chunks[0].payload.toList())
            assertEquals(pcm.copyOfRange(3_200, 6_400).toList(), chunks[1].payload.toList())
            assertEquals(pcm.copyOfRange(6_400, 7_000).toList(), chunks[2].payload.toList())

            val last = frames[4]
            assertEquals(2, last.type)
            assertEquals(3, last.flags)
            assertEquals(-4, last.sequence)
            assertTrue(last.payload.isEmpty())
            assertTrue(outcomes.isEmpty())

            // Non-final partial frame does not deliver early; final frame delivers exactly once.
            ws.message(doubaoSuccessFrame("请说明 HashMap 原理", definite = false, final = false))
            assertTrue(outcomes.isEmpty())
            ws.message(doubaoSuccessFrame("请说明 HashMap 原理", definite = true, final = true))
            assertEquals(1, outcomes.size)
            assertEquals("请说明 HashMap 原理", outcomes.single().text)
            assertEquals("", outcomes.single().errorClass)
            assertTrue(ws.closed > 0)

            // Late messages/failures/cancel after delivery cannot trigger a second callback.
            ws.message(doubaoSuccessFrame("另一结果", definite = true, final = true))
            ws.failure(IOException("late"))
            cancellation.cancel()
            assertEquals(1, outcomes.size)
            assertTrue(httpRequests.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun doubaoReviewMapsErrorFramesCancellationAndHandshakeFailures() {
        val httpRequests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            httpRequests += chain.request()
            syntheticJsonResponse(chain.request(), 500, "{}")
        }.build()
        try {
            fun engineWithSocket(holder: Array<FakeWebSocket?>): OnlineAsrReviewEngine =
                OnlineAsrReviewEngine(
                    client,
                    openDoubaoWebSocket = { request, listener ->
                        FakeWebSocket(request, listener).also { holder[0] = it }
                    },
                )

            // Protocol error frame type 0x0f -> stable classified error; later success is ignored.
            val errorHolder = arrayOfNulls<FakeWebSocket>(1)
            val errorOutcomes = ArrayList<SpeechReviewOutcome>()
            engineWithSocket(errorHolder).review(doubaoCreds(), ByteArray(320) { 1 }, "zh-CN") {
                errorOutcomes += it
            }
            val errorSocket = errorHolder[0]!!
            errorSocket.open()
            errorSocket.message(doubaoErrorFrame(4003))
            assertEquals(1, errorOutcomes.size)
            assertEquals("DOUBAO_4003", errorOutcomes.single().errorClass)
            assertEquals(4003, errorOutcomes.single().httpCode)
            errorSocket.message(doubaoSuccessFrame("迟到成功", definite = true, final = true))
            assertEquals(1, errorOutcomes.size)

            // Cancel after open closes the socket and suppresses any late result.
            val cancelHolder = arrayOfNulls<FakeWebSocket>(1)
            val cancelOutcomes = ArrayList<SpeechReviewOutcome>()
            val handle = engineWithSocket(cancelHolder).review(doubaoCreds(), ByteArray(320) { 2 }, "zh-CN") {
                cancelOutcomes += it
            }
            val cancelSocket = cancelHolder[0]!!
            cancelSocket.open()
            handle.cancel()
            assertTrue(cancelSocket.canceled >= 1)
            cancelSocket.message(doubaoSuccessFrame("取消后结果", definite = true, final = true))
            cancelSocket.failure(IOException("late"))
            assertTrue(cancelOutcomes.isEmpty())

            // Cancel before open must not send any protocol frames.
            val preCancelHolder = arrayOfNulls<FakeWebSocket>(1)
            val preCancelOutcomes = ArrayList<SpeechReviewOutcome>()
            val preCancelHandle = engineWithSocket(preCancelHolder).review(doubaoCreds(), ByteArray(320) { 3 }, "zh-CN") {
                preCancelOutcomes += it
            }
            val preCancelSocket = preCancelHolder[0]!!
            preCancelHandle.cancel()
            preCancelSocket.open()
            assertTrue(preCancelSocket.sent.isEmpty())
            assertTrue(preCancelOutcomes.isEmpty())

            // Handshake failure with HTTP 429 is classified as rate-limited fallback.
            val failHolder = arrayOfNulls<FakeWebSocket>(1)
            val failOutcomes = ArrayList<SpeechReviewOutcome>()
            engineWithSocket(failHolder).review(doubaoCreds(), ByteArray(320) { 4 }, "zh-CN") {
                failOutcomes += it
            }
            val failSocket = failHolder[0]!!
            val response = Response.Builder()
                .request(failSocket.request())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
            failSocket.failure(IOException("handshake"), response)
            assertEquals(1, failOutcomes.size)
            assertEquals("HTTP_429", failOutcomes.single().errorClass)
            assertEquals(429, failOutcomes.single().httpCode)
            assertTrue(failOutcomes.single().rateLimited)

            assertTrue(httpRequests.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun live13DoubaoCoordinatorTimeoutFallsBackLocalOnceAndDropsLateSocketResult() {
        val httpRequests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            httpRequests += chain.request()
            syntheticJsonResponse(chain.request(), 500, "{}")
        }.build()
        try {
            var socket: FakeWebSocket? = null
            val engine = OnlineAsrReviewEngine(
                client,
                openDoubaoWebSocket = { request, listener ->
                    FakeWebSocket(request, listener).also { socket = it }
                },
            )
            val scheduler = TestTimeoutScheduler()
            val decisions = ArrayList<SpeechComparisonView>()
            val coordinator = SpeechCollaborationCoordinator(
                mode = SpeechRouteMode.DUAL_COMPARE,
                engine = engine,
                scheduler = scheduler,
                timeoutMs = 1_000L,
                onState = {},
            )
            coordinator.beginQuestion(30, 1, "本地实时片段", segmentId = 1)
            assertTrue(coordinator.submitReview(
                SpeechBinding(30, 1, 1),
                ByteArray(640) { 3 },
                "本地实时片段",
                doubaoCreds(),
            ) { decisions += it })
            val ws = socket!!
            ws.open()
            assertTrue(ws.sent.isNotEmpty())
            assertTrue(httpRequests.isEmpty())

            scheduler.blocks.single().invoke()
            assertEquals(1, decisions.size)
            assertEquals(SpeechReviewSelection.LOCAL_FALLBACK, decisions.single().selection)
            assertEquals("TIMEOUT", decisions.single().errorClass)
            assertTrue(decisions.single().notice.contains("超时"))
            assertTrue(ws.canceled >= 1)

            // Late Doubao frame after timeout must not override local fallback or emit a second decision.
            ws.message(doubaoSuccessFrame("迟到的豆包结果", definite = true, final = true))
            assertEquals(1, decisions.size)
            assertEquals("本地实时片段", coordinator.currentState.comparisons.single().selectedText)
            assertEquals(SpeechRouteState.LOCAL_FALLBACK, coordinator.currentState.status)
            assertTrue(httpRequests.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }
}
