package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Properties

class OfflineAsrVariantManagerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun setupBaseDir(root: File): File {
        val current = File(root, "current").apply { mkdirs() }
        File(current, "model.int8.onnx").writeBytes("int8-weights".toByteArray())
        File(current, "tokens.txt").writeText("0 <blank>\n1 hello\n")
        File(current, "LICENSE").writeText("Apache-2.0")
        return current
    }

    @Test
    fun senseVoicePropertiesPinsExactUpstreamFp32BytesAndSha256() {
        val candidates = listOf(
            File("src/main/assets/sensevoice.properties"),
            File("app/src/main/assets/sensevoice.properties"),
        )
        val manifestFile = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate sensevoice.properties")
        val props = Properties().apply { manifestFile.inputStream().use(::load) }

        assertEquals(
            "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/model.onnx",
            props.getProperty("model.onnx.source"),
        )
        assertEquals(937617178L, props.getProperty("model.onnx.bytes").toLong())
        assertEquals(
            "977016bd9c79f9eb343430b5cc305e07ab64d5212dff41b0dcfa1694bee9a8cb",
            props.getProperty("model.onnx.sha256"),
        )
    }

    @Test
    fun importsVerifiedFp32ReusesTokensSwitchesCleanlyAndRecoversOnCorruptionOrRemoval() {
        val root = folder.newFolder("offline-asr")
        val baseDir = setupBaseDir(root)
        val fp32Bytes = "pinned-fp32-sensevoice-weights".toByteArray()
        val fp32Spec = ModelFile("model.onnx", fp32Bytes.size.toLong(), sha256Hex(fp32Bytes))
        var selectedId = LocalAsrModelVariant.SENSEVOICE_INT8.id
        var runtimeVerifiedFile: File? = null

        val manager = OfflineAsrVariantManager(
            root = root,
            baseModelDir = { baseDir },
            isBaseInstalled = { true },
            fp32Spec = fp32Spec,
            availableBytes = { Long.MAX_VALUE },
            readSelectedId = { selectedId },
            writeSelectedId = { selectedId = it },
            verifyRuntimeLoad = { modelFile, tokensFile ->
                assertTrue(tokensFile.isFile)
                runtimeVerifiedFile = modelFile
            },
        )

        // Default is INT8
        val initial = manager.resolveActiveModel()
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, initial.variant)
        assertEquals("model.int8.onnx", initial.modelFile.name)
        assertFalse(manager.isFp32Installed())

        // Cannot switch to FP32 before import
        assertTrue(manager.selectVariant(LocalAsrModelVariant.SENSEVOICE_FP32).isFailure)

        // Corrupt bytes rejected without touching active model
        assertThrows(IllegalStateException::class.java) {
            manager.importFp32({ ByteArrayInputStream("tampered".toByteArray()) }, {}, {})
        }
        assertFalse(manager.isFp32Installed())
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.selectedVariant())

        // Verified import succeeds, verifies runtime load with base tokens.txt, and activates FP32
        manager.importFp32({ ByteArrayInputStream(fp32Bytes) }, {}, {})
        assertNotNull(runtimeVerifiedFile)
        assertTrue(manager.isFp32Installed())
        assertEquals(LocalAsrModelVariant.SENSEVOICE_FP32, manager.selectedVariant())

        val resolvedFp32 = manager.resolveActiveModel()
        assertEquals(LocalAsrModelVariant.SENSEVOICE_FP32, resolvedFp32.variant)
        assertEquals("model.onnx", resolvedFp32.modelFile.name)
        assertEquals(File(baseDir, "tokens.txt").absolutePath, resolvedFp32.tokensFile.absolutePath)
        assertFalse(resolvedFp32.recoveredFromFallback)

        // Switch back to INT8 and then back to FP32
        assertTrue(manager.selectVariant(LocalAsrModelVariant.SENSEVOICE_INT8).isSuccess)
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.resolveActiveModel().variant)
        assertTrue(manager.selectVariant(LocalAsrModelVariant.SENSEVOICE_FP32).isSuccess)
        assertEquals(LocalAsrModelVariant.SENSEVOICE_FP32, manager.resolveActiveModel().variant)

        // Simulate runtime failure on FP32 -> automatic recovery to INT8
        val fallback = manager.fallbackToInt8OnRuntimeError()
        assertNotNull(fallback)
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, fallback!!.variant)
        assertTrue(fallback.recoveredFromFallback)
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.selectedVariant())

        // Switch to FP32 again, then corrupt FP32 on disk -> resolveActiveModel auto-recovers to INT8
        assertTrue(manager.selectVariant(LocalAsrModelVariant.SENSEVOICE_FP32).isSuccess)
        resolvedFp32.modelFile.writeBytes("corrupted".toByteArray())
        val recovered = manager.resolveActiveModel()
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, recovered.variant)
        assertTrue(recovered.recoveredFromFallback)
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.selectedVariant())

        // Remove FP32 completely
        manager.removeFp32()
        assertFalse(manager.isFp32Installed())
    }

    @Test
    fun failedRuntimeLoadVerificationRejectsFp32ImportAndKeepsExistingInt8() {
        val root = folder.newFolder("offline-asr-fail")
        val baseDir = setupBaseDir(root)
        val fp32Bytes = "valid-sha-but-bad-runtime-graph".toByteArray()
        val fp32Spec = ModelFile("model.onnx", fp32Bytes.size.toLong(), sha256Hex(fp32Bytes))
        var selectedId = LocalAsrModelVariant.SENSEVOICE_INT8.id

        val manager = OfflineAsrVariantManager(
            root = root,
            baseModelDir = { baseDir },
            isBaseInstalled = { true },
            fp32Spec = fp32Spec,
            availableBytes = { Long.MAX_VALUE },
            readSelectedId = { selectedId },
            writeSelectedId = { selectedId = it },
            verifyRuntimeLoad = { _, _ -> throw RuntimeException("Simulated Sherpa-ONNX load error") },
        )

        val err = assertThrows(IllegalStateException::class.java) {
            manager.importFp32({ ByteArrayInputStream(fp32Bytes) }, {}, {})
        }
        assertTrue(err.message.orEmpty().contains("本地加载验证失败"))
        assertFalse(manager.isFp32Installed())
        assertEquals(LocalAsrModelVariant.SENSEVOICE_INT8, manager.resolveActiveModel().variant)
    }
}
