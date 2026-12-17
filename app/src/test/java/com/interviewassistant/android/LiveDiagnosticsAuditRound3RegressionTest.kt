package com.interviewassistant.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Independent-audit round-2 regressions for LIVE-11:
 * 1. Lossless legacy event migration (failure preserves originals; normal sessions are not mislabeled).
 * 2. Async initialization/recovery, shared busy state, and non-blocking start during slow export/delete.
 * 3. Strict JSON type/trailing-text validation for complete/recovered sessions and whitelist-only export.
 * 4. Recovery-failed residuals stay visible/deletable; partial delete refreshes real disk state and retries.
 * 5. Service requestStop stays observable until disk flush completes; oral text remains exported.
 */
class LiveDiagnosticsAuditRound3RegressionTest {
    private fun tempDir(): File = Files.createTempDirectory("live-diag-audit3").toFile()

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

    private fun finalizedWav(pcm: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000)
        header.putShort(2).putShort(16).put("data".toByteArray(Charsets.US_ASCII)).putInt(pcm.size)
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

    /** Old LIVE-11 manifest (no incomplete/recovered fields). */
    private fun legacyManifestText(
        startedAt: Long,
        stoppedAt: Long,
        wav: File,
        events: Int,
    ): String = buildString {
        append("{\n")
        append("  \"schema\": \"live-diagnostics-v1\",\n")
        append("  \"startedAtEpochMs\": ").append(startedAt).append(",\n")
        append("  \"stoppedAtEpochMs\": ").append(stoppedAt).append(",\n")
        append("  \"sampleRate\": 16000,\n  \"channels\": 1,\n  \"bitsPerSample\": 16,\n")
        append("  \"stopReason\": \"user_stop\",\n")
        append("  \"droppedFrames\": 0,\n")
        append("  \"pcmBytes\": ").append(wav.length() - 44L).append(",\n")
        append("  \"segments\": [{\"name\":\"").append(wav.name)
            .append("\",\"bytes\":").append(wav.length()).append("}],\n")
        append("  \"events\": ").append(events).append(",\n")
        append("  \"privacy\": \"legacy\"\n")
        append("}\n")
    }

    private fun assertKeysAllowed(json: JSONObject, allowed: Set<String>) {
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            assertTrue("unexpected exported key: $key", key in allowed)
        }
    }

    private fun mutateJsonObject(file: File, transform: (JSONObject) -> Unit) {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        transform(obj)
        file.writeText(obj.toString(), Charsets.UTF_8)
    }

    private fun createCompletedSession(root: File): Pair<LiveDiagnosticsRecorder, File> {
        val recorder = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
        awaitRecovery(recorder)
        assertTrue(recorder.start("MEDIA"))
        recorder.offerPcm(ShortArray(800) { 3 }, 800, "MEDIA")
        recorder.record(
            LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED,
            source = "ORAL_TRANSCRIPT",
            questionId = 5,
            segmentId = 1,
            outcome = "finalized",
            rawText = "原句",
            correctedText = "纠错",
        )
        assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
        recorder.stop("user_stop")
        val snap = recorder.snapshot()
        assertTrue(snap.exportReady)
        return recorder to snap.sessionDirectory!!
    }

    private fun assertStrictFailurePreservesAndDeletes(templateDir: File, mutate: (File) -> Unit) {
        val root = tempDir()
        try {
            val dir = File(root, "session-1700000009999")
            templateDir.copyRecursively(dir, overwrite = true)
            mutate(dir)
            val manifestBefore = File(dir, "manifest.json").readBytes()
            val eventsBefore = File(dir, "events.jsonl").readBytes()
            val recorder = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            val snap = recorder.snapshot()
            assertTrue("strict validation failure must surface as recoveryFailed", snap.recoveryFailed)
            assertTrue(snap.incomplete)
            assertEquals(dir, snap.sessionDirectory)
            assertFalse(snap.exportReady)
            assertFalse(snap.recording)
            assertTrue(runCatching { recorder.exportZipBytes() }.isFailure)
            assertTrue("manifest originals must be preserved", manifestBefore.contentEquals(File(dir, "manifest.json").readBytes()))
            assertTrue("event originals must be preserved", eventsBefore.contentEquals(File(dir, "events.jsonl").readBytes()))
            assertTrue("residual directory must stay deletable", recorder.deleteAll())
            assertFalse(root.exists())
            assertNull(recorder.snapshot().sessionDirectory)
        } finally {
            root.deleteRecursively()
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
                release.await(5, TimeUnit.SECONDS)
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

    // 1. Legacy lossless migration

    @Test
    fun legacyEventsMigrateLosslesslyWithoutMarkingNormalSessionRecoveredOrIncomplete() {
        val root = tempDir()
        try {
            val dir = File(root, "session-1700000000300").apply { mkdirs() }
            val pcm = ByteArray(200) { index -> (index % 251).toByte() }
            val wav = File(dir, "segment-0000.wav")
            wav.writeBytes(finalizedWav(pcm))
            val raw = "他说：\"带引号\"\\路径\n第二行\t制表😀"
            val corrected = "纠正 \"x\" \\ y\r\nline2"
            val legacyLines = listOf(
                "t=0 event=RECORDING_STARTED source=MEDIA",
                "t=120 event=TRANSCRIPTION_FINALIZED source=ORAL_TRANSCRIPT qid=7 rid=3 seg=2 rev=1 ms=350 outcome=finalized chars=11 count=1 dropped=2 raw=\"他说：\\\"带引号\\\"\\\\路径\\n第二行\\t制表😀\" corrected=\"纠正 \\\"x\\\" \\\\ y\\r\\nline2\"",
                "t=500 event=ANSWER_FAILED source=ANSWER outcome=network error=NETWORK chars=0 count=0 dropped=0",
            )
            File(dir, "events.jsonl").writeText(legacyLines.joinToString("\n"), Charsets.UTF_8)
            val manifestBefore = legacyManifestText(1_700_000_000_300L, 1_700_000_005_300L, wav, legacyLines.size)
            File(dir, "manifest.json").writeText(manifestBefore, Charsets.UTF_8)

            val recorder = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            val snap = recorder.snapshot()
            assertFalse("legacy migration failure must not occur for valid legacy rows", snap.recoveryFailed)
            assertFalse("normal legacy sessions must not be mislabeled incomplete", snap.incomplete)
            assertFalse("normal legacy sessions must not be mislabeled recovered", snap.recovered)
            assertTrue(snap.exportReady)
            assertEquals(3, snap.eventCount)
            assertEquals(1, snap.segmentCount)
            assertEquals(pcm.size.toLong(), snap.pcmBytes)
            assertFalse(snap.recording)

            val migratedLines = File(dir, "events.jsonl").readText(Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }
            assertEquals(3, migratedLines.size)
            migratedLines.forEach { line ->
                assertTrue("migrated line must be strict JSONL: $line", line.trim().startsWith("{"))
            }
            val events = migratedLines.map { JSONObject(it) }
            assertTrue(events.none { it.getString("event") == "RECORDING_RECOVERED" })
            val finalized = events.single { it.getString("event") == "TRANSCRIPTION_FINALIZED" }
            assertEquals(120L, finalized.getLong("offsetMs"))
            assertEquals("ORAL_TRANSCRIPT", finalized.getString("source"))
            assertEquals(7L, finalized.getLong("questionId"))
            assertEquals(3L, finalized.getLong("requestId"))
            assertEquals(2L, finalized.getLong("segmentId"))
            assertEquals(1, finalized.getInt("revision"))
            assertEquals(350L, finalized.getLong("elapsedMs"))
            assertEquals("finalized", finalized.getString("outcome"))
            assertEquals(11, finalized.getInt("chars"))
            assertEquals(1, finalized.getInt("count"))
            assertEquals(2L, finalized.getLong("droppedFrames"))
            assertEquals(raw, finalized.getString("rawText"))
            assertEquals(corrected, finalized.getString("correctedText"))
            val failed = events.single { it.getString("event") == "ANSWER_FAILED" }
            assertEquals("network", failed.getString("outcome"))
            assertEquals("NETWORK", failed.getString("errorClass"))
            // Manifest itself is untouched for normal migration (not marked recovered/incomplete).
            assertEquals(manifestBefore, File(dir, "manifest.json").readText(Charsets.UTF_8))

            val entries = zipEntries(recorder.exportZipBytes())
            val exportedManifest = JSONObject(String(entries["manifest.json"]!!, Charsets.UTF_8))
            assertFalse(exportedManifest.getBoolean("incomplete"))
            assertFalse(exportedManifest.getBoolean("recovered"))
            val exportedEvents = String(entries["events.jsonl"]!!, Charsets.UTF_8)
                .lines().filter { it.isNotBlank() }.map { JSONObject(it) }
            assertEquals(3, exportedEvents.size)
            val exportedFinalized = exportedEvents.single { it.getString("event") == "TRANSCRIPTION_FINALIZED" }
            assertEquals(raw, exportedFinalized.getString("rawText"))
            assertEquals(corrected, exportedFinalized.getString("correctedText"))
            assertTrue(recorder.deleteAll())
            assertFalse(root.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyMigrationFailurePreservesOriginalFilesAndLeavesDeletableResidual() {
        // Corrupt/unparseable legacy row: migration must fail without touching the original file.
        val corruptRoot = tempDir()
        try {
            val dir = File(corruptRoot, "session-1700000000400").apply { mkdirs() }
            val wav = File(dir, "segment-0000.wav")
            wav.writeBytes(finalizedWav(ByteArray(120) { 1 }))
            val originalEvents = "t=0 event=RECORDING_STARTED source=MEDIA\nt=10 event=NOT_A_REAL_KIND\n"
            File(dir, "events.jsonl").writeText(originalEvents, Charsets.UTF_8)
            File(dir, "manifest.json").writeText(
                legacyManifestText(1_700_000_000_400L, 1_700_000_005_400L, wav, 2),
                Charsets.UTF_8,
            )
            val recorder = LiveDiagnosticsRecorder(corruptRoot, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(recorder)
            val snap = recorder.snapshot()
            assertTrue(snap.recoveryFailed)
            assertTrue(snap.incomplete)
            assertFalse(snap.exportReady)
            assertEquals(dir, snap.sessionDirectory)
            assertEquals(1, snap.segmentCount)
            assertFalse(snap.recording)
            assertEquals("original event file must stay byte-identical", originalEvents, File(dir, "events.jsonl").readText(Charsets.UTF_8))
            assertTrue(runCatching { recorder.exportZipBytes() }.isFailure)
            assertTrue("failed residual must stay deletable", recorder.deleteAll())
            assertFalse(corruptRoot.exists())
            assertNull(recorder.snapshot().sessionDirectory)
        } finally {
            corruptRoot.deleteRecursively()
        }

        // Atomic migration write failure: original target remains intact, residual visible/deletable.
        val writeRoot = tempDir()
        try {
            val dir = File(writeRoot, "session-1700000000450").apply { mkdirs() }
            val wav = File(dir, "segment-0000.wav")
            wav.writeBytes(finalizedWav(ByteArray(80) { 2 }))
            val originalEvents = "t=0 event=RECORDING_STARTED source=MEDIA"
            File(dir, "events.jsonl").writeText(originalEvents, Charsets.UTF_8)
            File(dir, "manifest.json").writeText(
                legacyManifestText(1_700_000_000_450L, 1_700_000_005_450L, wav, 1),
                Charsets.UTF_8,
            )
            val recorder = LiveDiagnosticsRecorder(
                writeRoot,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                writeAtomic = { target, content ->
                    if (target.name == "events.jsonl") throw IOException("simulated migration write failure")
                    atomicWriteTextFile(target, content)
                },
            )
            awaitRecovery(recorder)
            val snap = recorder.snapshot()
            assertTrue(snap.recoveryFailed)
            assertTrue(snap.incomplete)
            assertFalse(snap.exportReady)
            assertEquals(dir, snap.sessionDirectory)
            assertEquals(originalEvents, File(dir, "events.jsonl").readText(Charsets.UTF_8))
            assertTrue(File(dir, "manifest.json").isFile)
            assertTrue(recorder.deleteAll())
            assertFalse(writeRoot.exists())
        } finally {
            writeRoot.deleteRecursively()
        }
    }

    // 2. Async init + shared busy + non-blocking start

    @Test
    fun initializationIsAsyncAndStartNeverBlocksOnRecoverySlowExportOrDelete() {
        val root = tempDir()
        val migrationEntered = CountDownLatch(1)
        val migrationRelease = CountDownLatch(1)
        val deleteEntered = CountDownLatch(1)
        val deleteRelease = CountDownLatch(1)
        var deleteMode = "ok"
        try {
            val dir = File(root, "session-1700000000500").apply { mkdirs() }
            val wav = File(dir, "segment-0000.wav")
            wav.writeBytes(finalizedWav(ByteArray(100) { 3 }))
            File(dir, "events.jsonl").writeText("t=0 event=RECORDING_STARTED source=MEDIA", Charsets.UTF_8)
            File(dir, "manifest.json").writeText(
                legacyManifestText(1_700_000_000_500L, 1_700_000_005_500L, wav, 1),
                Charsets.UTF_8,
            )
            val blockFirstMigrationWrite = AtomicBoolean(true)
            val constructStartedNs = System.nanoTime()
            val recorder = LiveDiagnosticsRecorder(
                root,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                deleteTree = { file ->
                    when (deleteMode) {
                        "slow_fail" -> {
                            deleteEntered.countDown()
                            deleteRelease.await(5, TimeUnit.SECONDS)
                            false
                        }
                        else -> file.deleteRecursively()
                    }
                },
                writeAtomic = { target, content ->
                    if (target.name == "events.jsonl" && blockFirstMigrationWrite.compareAndSet(true, false)) {
                        migrationEntered.countDown()
                        migrationRelease.await(5, TimeUnit.SECONDS)
                    }
                    atomicWriteTextFile(target, content)
                },
            )
            val constructMs = (System.nanoTime() - constructStartedNs) / 1_000_000L
            assertTrue("constructor must not wait for disk scan/migration (took ${constructMs}ms)", constructMs < 800L)
            assertTrue("recovery should reach the blocked migration write", migrationEntered.await(3, TimeUnit.SECONDS))

            val duringRecovery = recorder.snapshot()
            assertTrue(duringRecovery.recovering)
            assertTrue(duringRecovery.busy)
            assertFalse(duringRecovery.exportReady)
            val recoveryStartNs = System.nanoTime()
            assertFalse(recorder.start("MEDIA"))
            val recoveryStartMs = (System.nanoTime() - recoveryStartNs) / 1_000_000L
            assertTrue("start during recovery must fail fast (took ${recoveryStartMs}ms)", recoveryStartMs < 500L)
            migrationRelease.countDown()
            awaitRecovery(recorder)
            assertFalse(recorder.snapshot().recovering)
            assertFalse(recorder.snapshot().busy)
            assertTrue(recorder.snapshot().exportReady)

            // Slow export holds the gate: shared busy is visible and start returns quickly (no main-thread block).
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(800) { 4 }, 800, "MEDIA")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
            recorder.stop("user_stop")
            assertTrue(recorder.snapshot().exportReady)
            val slow = BlockingOutputStream()
            var exportError: Throwable? = null
            val exportThread = Thread({
                runCatching { recorder.exportZip(slow) }.onFailure { exportError = it }
            }, "audit3-export")
            exportThread.start()
            assertTrue(slow.entered.await(3, TimeUnit.SECONDS))
            assertTrue("export must expose shared busy state", recorder.snapshot().busy)
            val exportStartNs = System.nanoTime()
            assertFalse(recorder.start("MEDIA"))
            val exportStartMs = (System.nanoTime() - exportStartNs) / 1_000_000L
            assertTrue("start during slow export must not block (took ${exportStartMs}ms)", exportStartMs < 500L)
            assertTrue(exportThread.isAlive)
            slow.release.countDown()
            exportThread.join(3_000L)
            assertFalse(exportThread.isAlive)
            assertNull(exportError)
            assertTrue(zipEntries(slow.toByteArray()).containsKey("manifest.json"))
            assertTrue(awaitCondition { !recorder.snapshot().busy })

            // Start succeeds once the gate is free, then test slow delete.
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(800) { 5 }, 800, "MEDIA")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
            recorder.stop("user_stop")
            assertTrue(recorder.snapshot().exportReady)
            deleteMode = "slow_fail"
            var deleteResult: Boolean? = null
            val deleteThread = Thread({ deleteResult = recorder.deleteAll() }, "audit3-delete")
            deleteThread.start()
            assertTrue(deleteEntered.await(3, TimeUnit.SECONDS))
            assertTrue("delete must expose shared busy state", recorder.snapshot().busy)
            val deleteStartNs = System.nanoTime()
            assertFalse(recorder.start("MEDIA"))
            val deleteStartMs = (System.nanoTime() - deleteStartNs) / 1_000_000L
            assertTrue("start during slow delete must not block (took ${deleteStartMs}ms)", deleteStartMs < 500L)
            assertTrue(deleteThread.isAlive)
            deleteRelease.countDown()
            deleteThread.join(3_000L)
            assertFalse(deleteThread.isAlive)
            assertEquals(false, deleteResult)
            assertTrue(awaitCondition { !recorder.snapshot().busy })
            deleteMode = "ok"
            assertTrue(recorder.deleteAll())
            assertFalse(root.exists())
        } finally {
            migrationRelease.countDown()
            deleteRelease.countDown()
            root.deleteRecursively()
        }
    }

    // 3. Strict JSON + export whitelist

    @Test
    fun completedSessionStrictlyValidatesJsonAndExportsOnlyKnownFields() {
        val root = tempDir()
        try {
            val (recorder, dir) = createCompletedSession(root)
            val manifestFile = File(dir, "manifest.json")
            val eventsFile = File(dir, "events.jsonl")
            val manifestText = manifestFile.readText(Charsets.UTF_8)
            val eventsText = eventsFile.readText(Charsets.UTF_8)
            val eventLines = eventsText.lines().filter { it.isNotBlank() }
            assertTrue(eventLines.isNotEmpty())

            // Export must reject wrong types instead of coercing them.
            val wrongType = (listOf(JSONObject(eventLines[0]).put("offsetMs", "0").toString()) + eventLines.drop(1))
                .joinToString("\n")
            eventsFile.writeText(wrongType, Charsets.UTF_8)
            assertTrue("string offsetMs must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)

            // Trailing text after a JSON event line is rejected.
            eventsFile.writeText(eventLines[0] + " trailing\n" + eventLines.drop(1).joinToString("\n"), Charsets.UTF_8)
            assertTrue("trailing event text must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)

            // Non-strict JSON syntax (single quotes) is rejected.
            eventsFile.writeText(
                (listOf(eventLines[0].replace("\"offsetMs\"", "'offsetMs'")) + eventLines.drop(1)).joinToString("\n"),
                Charsets.UTF_8,
            )
            assertTrue("non-strict event syntax must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)
            eventsFile.writeText(eventsText, Charsets.UTF_8)

            mutateJsonObject(manifestFile) { json ->
                json.put("pcmBytes", json.getLong("pcmBytes").toString())
            }
            assertTrue("string pcmBytes must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)
            manifestFile.writeText(manifestText.trimEnd() + " trailing\n", Charsets.UTF_8)
            assertTrue("trailing manifest text must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)
            manifestFile.writeText(manifestText.replace("\"schema\"", "'schema'"), Charsets.UTF_8)
            assertTrue("non-strict manifest syntax must be rejected on export", runCatching { recorder.exportZipBytes() }.isFailure)
            manifestFile.writeText(manifestText, Charsets.UTF_8)
            eventsFile.writeText(eventsText, Charsets.UTF_8)
            assertTrue(recorder.exportZipBytes().isNotEmpty())

            // Unknown fields (and any custom privacy text) on disk are accepted as strict JSON but never copied raw.
            val tamperedManifest = JSONObject(manifestText)
                .put("apiKey", "sk-manifest-secret")
                .put("privacy", "SECRET_PRIVACY_TEXT")
                .put("unknownNested", JSONObject().put("deep", "secret"))
            manifestFile.writeText(tamperedManifest.toString(2), Charsets.UTF_8)
            val tamperedLines = eventLines.mapIndexed { index, line ->
                val obj = JSONObject(line)
                if (index == 0) obj.put("apiKey", "sk-event-secret").put("unknownEventField", true)
                obj.toString()
            }
            eventsFile.writeText(tamperedLines.joinToString("\n"), Charsets.UTF_8)

            val entries = zipEntries(recorder.exportZipBytes())
            val exportedManifestText = String(entries["manifest.json"]!!, Charsets.UTF_8)
            assertFalse(exportedManifestText.contains("apiKey"))
            assertFalse(exportedManifestText.contains("sk-manifest-secret"))
            assertFalse(exportedManifestText.contains("SECRET_PRIVACY_TEXT"))
            assertFalse(exportedManifestText.contains("unknownNested"))
            val exportedManifest = JSONObject(exportedManifestText)
            assertKeysAllowed(
                exportedManifest,
                setOf(
                    "schema", "startedAtEpochMs", "stoppedAtEpochMs", "sampleRate", "channels",
                    "bitsPerSample", "incomplete", "recovered", "recoveredAtEpochMs", "droppedEventLines",
                    "stopReason", "droppedFrames", "pcmBytes", "segments", "events", "privacy",
                ),
            )
            val exportedEventsText = String(entries["events.jsonl"]!!, Charsets.UTF_8)
            assertFalse(exportedEventsText.contains("sk-event-secret"))
            assertFalse(exportedEventsText.contains("apiKey"))
            assertFalse(exportedEventsText.contains("unknownEventField"))
            assertFalse(exportedEventsText.contains("unknownField"))
            val allowedEventKeys = setOf(
                "offsetMs", "event", "source", "questionId", "requestId", "segmentId", "revision",
                "elapsedMs", "outcome", "errorClass", "chars", "count", "droppedFrames", "rawText",
                "correctedText",
            )
            exportedEventsText.lines().filter { it.isNotBlank() }.forEach { line ->
                assertKeysAllowed(JSONObject(line), allowedEventKeys)
            }

            // Restart accepts a completed session with unknown extra fields (known fields are valid),
            // does not relabel it, and still exports only whitelisted fields.
            val restarted = LiveDiagnosticsRecorder(root, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(restarted)
            val snap = restarted.snapshot()
            assertFalse(snap.recoveryFailed)
            assertFalse(snap.incomplete)
            assertFalse(snap.recovered)
            assertTrue(snap.exportReady)
            val exportedAgain = zipEntries(restarted.exportZipBytes())
            val manifestAgain = String(exportedAgain["manifest.json"]!!, Charsets.UTF_8)
            val eventsAgain = String(exportedAgain["events.jsonl"]!!, Charsets.UTF_8)
            assertFalse(manifestAgain.contains("sk-manifest-secret"))
            assertFalse(manifestAgain.contains("SECRET_PRIVACY_TEXT"))
            assertFalse(eventsAgain.contains("sk-event-secret"))
            assertFalse(eventsAgain.contains("unknownEventField"))
            assertTrue(restarted.deleteAll())
            assertFalse(root.exists())
        } finally {
            root.deleteRecursively()
        }

        // Strict validation failures on completed-session recovery preserve originals and stay deletable.
        val templateRoot = tempDir()
        try {
            val (templateRecorder, templateDir) = createCompletedSession(templateRoot)
            val manifestText = File(templateDir, "manifest.json").readText(Charsets.UTF_8)
            val eventsText = File(templateDir, "events.jsonl").readText(Charsets.UTF_8)
            val eventLines = eventsText.lines().filter { it.isNotBlank() }

            val cases: List<Pair<String, (File) -> Unit>> = listOf(
                "manifest wrong type" to { dir ->
                    mutateJsonObject(File(dir, "manifest.json")) { json ->
                        json.put("pcmBytes", json.getLong("pcmBytes").toString())
                    }
                },
                "manifest wrong boolean type" to { dir ->
                    mutateJsonObject(File(dir, "manifest.json")) { json -> json.put("incomplete", "false") }
                },
                "manifest trailing text" to { dir ->
                    File(dir, "manifest.json").writeText(manifestText.trimEnd() + " trailing\n", Charsets.UTF_8)
                },
                "manifest trailing comma" to { dir ->
                    File(dir, "manifest.json").writeText(manifestText.trimEnd().dropLast(1) + ",}\n", Charsets.UTF_8)
                },
                "manifest single-quoted key" to { dir ->
                    File(dir, "manifest.json").writeText(manifestText.replace("\"schema\"", "'schema'"), Charsets.UTF_8)
                },
                "events wrong type" to { dir ->
                    val mutated = (listOf(JSONObject(eventLines[0]).put("offsetMs", "0").toString()) + eventLines.drop(1))
                        .joinToString("\n")
                    File(dir, "events.jsonl").writeText(mutated, Charsets.UTF_8)
                },
                "events trailing text" to { dir ->
                    val mutated = listOf(eventLines[0] + " trailing") + eventLines.drop(1)
                    File(dir, "events.jsonl").writeText(mutated.joinToString("\n"), Charsets.UTF_8)
                },
                "events non-strict syntax" to { dir ->
                    val mutated = listOf(eventLines[0].replace("\"offsetMs\"", "'offsetMs'")) + eventLines.drop(1)
                    File(dir, "events.jsonl").writeText(mutated.joinToString("\n"), Charsets.UTF_8)
                },
            )
            assertTrue(manifestText.isNotBlank() && eventsText.isNotBlank())
            for ((_, mutate) in cases) {
                assertStrictFailurePreservesAndDeletes(templateDir, mutate)
            }
            assertTrue(templateRecorder.deleteAll())
            assertFalse(templateRoot.exists())
        } finally {
            templateRoot.deleteRecursively()
        }
    }

    @Test
    fun recoveredSessionStrictlyValidatesTypesTrailingTextAndLegacyRows() {
        val templateRoot = tempDir()
        try {
            val dir = File(templateRoot, "session-1700000001000").apply { mkdirs() }
            File(dir, "segment-0000.wav").writeBytes(finalizedWav(ByteArray(120) { 4 }))
            File(dir, "events.jsonl").writeText(
                "{\"offsetMs\":0,\"event\":\"RECORDING_STARTED\",\"source\":\"MEDIA\"}",
                Charsets.UTF_8,
            )
            val build = LiveDiagnosticsRecorder(templateRoot, maxDurationMs = 60_000, maxBytes = 1_000_000)
            awaitRecovery(build)
            val built = build.snapshot()
            assertTrue(built.incomplete)
            assertTrue(built.recovered)
            assertFalse(built.recoveryFailed)
            assertTrue(built.exportReady)

            val manifestText = File(dir, "manifest.json").readText(Charsets.UTF_8)
            val eventsText = File(dir, "events.jsonl").readText(Charsets.UTF_8)
            val eventLines = eventsText.lines().filter { it.isNotBlank() }

            // Unknown fields in an already-recovered session are dropped from export too.
            File(dir, "manifest.json").writeText(
                JSONObject(manifestText).put("apiKey", "sk-recovered-secret").toString(),
                Charsets.UTF_8,
            )
            File(dir, "events.jsonl").writeText(
                eventLines.map { JSONObject(it).put("unknownField", "secret").toString() }.joinToString("\n"),
                Charsets.UTF_8,
            )
            val entries = zipEntries(build.exportZipBytes())
            val exportedManifest = String(entries["manifest.json"]!!, Charsets.UTF_8)
            val exportedEvents = String(entries["events.jsonl"]!!, Charsets.UTF_8)
            assertFalse(exportedManifest.contains("sk-recovered-secret"))
            assertFalse(exportedManifest.contains("apiKey"))
            assertFalse(exportedEvents.contains("unknownField"))
            File(dir, "manifest.json").writeText(manifestText, Charsets.UTF_8)
            File(dir, "events.jsonl").writeText(eventsText, Charsets.UTF_8)

            val cases: List<Pair<String, (File) -> Unit>> = listOf(
                "recovered manifest wrong type" to { d ->
                    mutateJsonObject(File(d, "manifest.json")) { json -> json.put("incomplete", "true") }
                },
                "recovered manifest trailing text" to { d ->
                    File(d, "manifest.json").writeText(manifestText.trimEnd() + " trailing\n", Charsets.UTF_8)
                },
                "recovered manifest trailing comma" to { d ->
                    File(d, "manifest.json").writeText(manifestText.trimEnd().dropLast(1) + ",}\n", Charsets.UTF_8)
                },
                "recovered events wrong type" to { d ->
                    val mutated = listOf(JSONObject(eventLines[0]).put("offsetMs", "0").toString()) + eventLines.drop(1)
                    File(d, "events.jsonl").writeText(mutated.joinToString("\n"), Charsets.UTF_8)
                },
                "recovered events trailing text" to { d ->
                    val mutated = listOf(eventLines[0] + " trailing") + eventLines.drop(1)
                    File(d, "events.jsonl").writeText(mutated.joinToString("\n"), Charsets.UTF_8)
                },
                "legacy row in recovered session" to { d ->
                    val mutated = listOf("t=0 event=RECORDING_STARTED source=MEDIA") + eventLines.drop(1)
                    File(d, "events.jsonl").writeText(mutated.joinToString("\n"), Charsets.UTF_8)
                },
            )
            for ((_, mutate) in cases) {
                assertStrictFailurePreservesAndDeletes(dir, mutate)
            }
            assertTrue(build.deleteAll())
            assertFalse(templateRoot.exists())
        } finally {
            templateRoot.deleteRecursively()
        }
    }

    // 4. Recovery-failed residual visibility/deletability + partial delete refresh

    @Test
    fun recoveryFailureResidualIsVisibleDeletableAndPartialDeleteRefreshesDiskState() {
        val corruptRoot = tempDir()
        var corruptDeleteMode = "fail"
        try {
            val dir = File(corruptRoot, "session-1700000000600").apply { mkdirs() }
            val pcm = ByteArray(300) { index -> (index % 200).toByte() }
            File(dir, "segment-0000.wav").writeBytes(finalizedWav(pcm))
            val eventsText = "{\"offsetMs\":0,\"event\":\"RECORDING_STARTED\",\"source\":\"MEDIA\"}\n" +
                "{\"offsetMs\":10,\"event\":\"RECORDING_STOPPED\",\"outcome\":\"user_stop\"}"
            File(dir, "events.jsonl").writeText(eventsText, Charsets.UTF_8)
            File(dir, "manifest.json").writeText("{\"schema\":\"live-diagnostics-v1\"} trailing", Charsets.UTF_8)
            val broken = LiveDiagnosticsRecorder(
                corruptRoot,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                deleteTree = { file ->
                    if (corruptDeleteMode == "fail") false else file.deleteRecursively()
                },
            )
            awaitRecovery(broken)
            val failed = broken.snapshot()
            assertTrue(failed.recoveryFailed)
            assertTrue(failed.incomplete)
            assertEquals(dir, failed.sessionDirectory)
            assertEquals(1, failed.segmentCount)
            assertEquals(pcm.size.toLong(), failed.pcmBytes)
            assertEquals(2, failed.eventCount)
            assertFalse(failed.exportReady)
            assertTrue(runCatching { broken.exportZipBytes() }.isFailure)
            assertFalse("start must wait until failed residual is deleted", broken.start("MEDIA"))

            // A failed delete of the residual must keep it visible with real state for retry.
            assertFalse(broken.deleteAll())
            val afterFailedDelete = broken.snapshot()
            assertTrue(afterFailedDelete.recoveryFailed)
            assertTrue(afterFailedDelete.partiallyDeleted)
            assertEquals(dir, afterFailedDelete.sessionDirectory)
            assertEquals(1, afterFailedDelete.segmentCount)
            assertEquals(pcm.size.toLong(), afterFailedDelete.pcmBytes)
            assertFalse(afterFailedDelete.exportReady)
            assertTrue(File(dir, "manifest.json").isFile)
            assertTrue(File(dir, "events.jsonl").isFile)

            corruptDeleteMode = "ok"
            assertTrue("failed residual directory must be visible and deletable", broken.deleteAll())
            assertFalse(corruptRoot.exists())
            assertTrue(broken.recentEvents().isEmpty())
            assertNull(broken.snapshot().sessionDirectory)
        } finally {
            corruptRoot.deleteRecursively()
        }

        val root = tempDir()
        var deleteMode = "ok"
        try {
            val recorder = LiveDiagnosticsRecorder(
                root,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                deleteTree = { file ->
                    when (deleteMode) {
                        "partial_manifest_and_events" -> {
                            val sessions = file.listFiles { child ->
                                child.isDirectory && child.name.startsWith("session-")
                            }.orEmpty()
                            val latest = sessions.maxByOrNull { it.name }
                            latest?.let { session ->
                                File(session, "manifest.json").delete()
                                File(session, "events.jsonl").delete()
                            }
                            false
                        }
                        else -> file.deleteRecursively()
                    }
                },
            )
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(800) { 6 }, 800, "MEDIA")
            recorder.record(LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED, source = "ORAL", rawText = "原句")
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes > 0 })
            recorder.stop("user_stop")
            val ready = recorder.snapshot()
            assertTrue(ready.exportReady)
            val sessionDir = ready.sessionDirectory!!
            val originalSegments = ready.segmentCount
            val originalPcm = ready.pcmBytes
            assertTrue(ready.eventCount > 0)

            deleteMode = "partial_manifest_and_events"
            assertFalse(recorder.deleteAll())
            assertTrue(root.exists())
            assertTrue(sessionDir.isDirectory)
            assertFalse(File(sessionDir, "manifest.json").exists())
            assertFalse(File(sessionDir, "events.jsonl").exists())
            val refreshed = recorder.snapshot()
            assertEquals("residual directory must stay visible", sessionDir, refreshed.sessionDirectory)
            assertTrue("partial deletion must be reflected", refreshed.partiallyDeleted)
            assertTrue(refreshed.incomplete)
            assertFalse(refreshed.recoveryFailed)
            assertFalse("missing manifest/events must not allow export", refreshed.exportReady)
            assertTrue(runCatching { recorder.exportZipBytes() }.isFailure)
            assertEquals("remaining WAV segments must be reflected from disk", originalSegments, refreshed.segmentCount)
            assertEquals("remaining PCM bytes must be reflected from disk", originalPcm, refreshed.pcmBytes)
            assertEquals("deleted events must disappear from refreshed state", 0, refreshed.eventCount)
            assertTrue(recorder.recentEvents().isEmpty())
            assertTrue(refreshed.sessionDirectory != null)

            deleteMode = "ok"
            assertTrue("retry delete must succeed after refresh", recorder.deleteAll())
            assertFalse(root.exists())
            val cleared = recorder.snapshot()
            assertNull(cleared.sessionDirectory)
            assertEquals(0, cleared.segmentCount)
            assertEquals(0L, cleared.pcmBytes)
            assertEquals(0, cleared.eventCount)
            assertFalse(cleared.partiallyDeleted)
            assertFalse(cleared.incomplete)
            assertFalse(cleared.exportReady)
        } finally {
            root.deleteRecursively()
        }
    }

    // 5. Service async stop remains observable until disk flush; oral text retained

    @Test
    fun requestStopStaysObservableUntilWriterFlushesAndKeepsOralTextInExport() {
        val root = tempDir()
        val manifestEntered = CountDownLatch(1)
        val manifestRelease = CountDownLatch(1)
        val blockManifest = AtomicBoolean(true)
        try {
            val recorder = LiveDiagnosticsRecorder(
                root,
                maxDurationMs = 60_000,
                maxBytes = 1_000_000,
                writeAtomic = { target, content ->
                    if (target.name == "manifest.json" && blockManifest.compareAndSet(true, false)) {
                        manifestEntered.countDown()
                        manifestRelease.await(5, TimeUnit.SECONDS)
                    }
                    atomicWriteTextFile(target, content)
                },
            )
            awaitRecovery(recorder)
            assertTrue(recorder.start("MEDIA"))
            recorder.offerPcm(ShortArray(800) { 7 }, 800, "MEDIA")
            recorder.record(
                LiveDiagnosticEventKind.TRANSCRIPTION_FINALIZED,
                source = "ORAL_TRANSCRIPT",
                rawText = "口语原文",
                correctedText = "口语纠错",
            )
            assertTrue(awaitCondition { recorder.snapshot().pcmBytes == 1_600L })
            val stopStartedNs = System.nanoTime()
            assertTrue(recorder.requestStop("capture_released"))
            val stopMs = (System.nanoTime() - stopStartedNs) / 1_000_000L
            assertTrue("requestStop must not join the writer (took ${stopMs}ms)", stopMs < 500L)
            assertTrue("writer should reach blocked final manifest write", manifestEntered.await(3, TimeUnit.SECONDS))

            val finalizing = recorder.snapshot()
            assertFalse(finalizing.recording)
            assertTrue("async stop must expose finalizing until flush completes", finalizing.finalizing)
            assertTrue("finalizing must keep shared busy state", finalizing.busy)
            assertFalse("export must stay disabled while finalizing", finalizing.exportReady)
            val startNs = System.nanoTime()
            assertFalse(recorder.start("MEDIA"))
            val startMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("start during finalizing writer must return fast (took ${startMs}ms)", startMs < 500L)

            manifestRelease.countDown()
            assertTrue("polling must eventually observe export readiness", awaitCondition { recorder.snapshot().exportReady })
            val ready = recorder.snapshot()
            assertFalse(ready.recording)
            assertFalse(ready.finalizing)
            assertFalse(ready.busy)
            assertTrue(ready.exportReady)

            val entries = zipEntries(recorder.exportZipBytes())
            val eventsText = String(entries["events.jsonl"]!!, Charsets.UTF_8)
            assertTrue(eventsText.contains("TRANSCRIPTION_FINALIZED"))
            assertTrue("oral raw text must remain in export", eventsText.contains("口语原文"))
            assertTrue("oral corrected text must remain in export", eventsText.contains("口语纠错"))
            val manifest = JSONObject(String(entries["manifest.json"]!!, Charsets.UTF_8))
            assertEquals("capture_released", manifest.getString("stopReason"))
            assertFalse(manifest.getBoolean("incomplete"))
            assertTrue(recorder.deleteAll())
            assertFalse(root.exists())
        } finally {
            manifestRelease.countDown()
            root.deleteRecursively()
        }
    }
}
