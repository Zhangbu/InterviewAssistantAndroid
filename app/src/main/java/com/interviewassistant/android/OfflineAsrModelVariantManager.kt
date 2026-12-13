package com.interviewassistant.android

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal enum class LocalAsrModelVariant(
    val id: String,
    val fileName: String,
) {
    SENSEVOICE_INT8("sensevoice_int8", "model.int8.onnx"),
    SENSEVOICE_FP32("sensevoice_fp32", "model.onnx"),
    ;

    companion object {
        fun fromId(raw: String?): LocalAsrModelVariant =
            entries.firstOrNull { it.id == raw?.trim() } ?: SENSEVOICE_INT8
    }
}

internal data class ResolvedOfflineAsrModel(
    val variant: LocalAsrModelVariant,
    val modelFile: File,
    val tokensFile: File,
    val recoveredFromFallback: Boolean = false,
    val recoveryMessage: String? = null,
)

/**
 * ASR-09: Manages switching between two real local SenseVoice weight variants:
 * - Default: SenseVoice Small INT8 (`model.int8.onnx`)
 * - Optional High-Precision: SenseVoice Small FP32 (`model.onnx`), imported strictly via user SAF,
 *   reusing the verified base `tokens.txt` and `LICENSE`, verified locally with pinned byte length,
 *   exact SHA-256 digest, and runtime Sherpa-ONNX load verification, with automatic fallback to INT8
 *   on missing/corrupted/failed FP32 loads. Never performs untrusted automatic downloads.
 */
internal class OfflineAsrVariantManager(
    private val root: File,
    private val baseModelDir: () -> File,
    private val isBaseInstalled: () -> Boolean,
    private val fp32Spec: ModelFile,
    private val availableBytes: () -> Long,
    private val readSelectedId: () -> String,
    private val writeSelectedId: (String) -> Unit,
    private val verifyRuntimeLoad: (modelFile: File, tokensFile: File) -> Unit = { _, _ -> },
) {
    private val variantsRoot = File(root, "variants")
    private val fp32Dir = File(variantsRoot, "fp32")
    private val fp32PreviousDir = File(variantsRoot, "fp32-previous")
    private val fp32Marker = "${fp32Spec.sha256}\n"

    @Synchronized
    fun recover() {
        if (!fp32Dir.exists() && fp32PreviousDir.exists()) {
            moveAtomicOrFallback(fp32PreviousDir, fp32Dir)
        }
        variantsRoot.listFiles()
            ?.filter { it.name.startsWith("staging-fp32-") }
            ?.forEach { it.deleteRecursively() }
        if (selectedVariant() == LocalAsrModelVariant.SENSEVOICE_FP32 && !isFp32Installed()) {
            writeSelectedId(LocalAsrModelVariant.SENSEVOICE_INT8.id)
        }
    }

    @Synchronized
    fun isFp32Installed(): Boolean {
        if (!isBaseInstalled()) return false
        val modelFile = File(fp32Dir, fp32Spec.name)
        val markerFile = File(fp32Dir, VERIFIED_MARKER)
        return modelFile.isFile &&
            modelFile.length() == fp32Spec.bytes &&
            runCatching { markerFile.readText() == fp32Marker }.getOrDefault(false)
    }

    @Synchronized
    fun selectedVariant(): LocalAsrModelVariant = LocalAsrModelVariant.fromId(readSelectedId())

    @Synchronized
    fun selectVariant(variant: LocalAsrModelVariant): Result<LocalAsrModelVariant> {
        if (!isBaseInstalled()) {
            return Result.failure(IllegalStateException("请先安装默认 SenseVoice INT8 模型（提供词表 tokens.txt）"))
        }
        if (variant == LocalAsrModelVariant.SENSEVOICE_FP32 && !isFp32Installed()) {
            return Result.failure(IllegalStateException("尚未导入并校验 FP32 model.onnx，请先通过系统文件选择器导入"))
        }
        writeSelectedId(variant.id)
        return Result.success(variant)
    }

    fun importFp32(
        openStream: () -> InputStream,
        checkpoint: () -> Unit,
        progress: (Long) -> Unit,
        publish: (() -> Unit) -> Unit = { it() },
    ) {
        check(isBaseInstalled()) { "请先安装默认 SenseVoice INT8 模型，以复用已校验的 tokens.txt 词表" }
        val tokensFile = File(baseModelDir(), "tokens.txt")
        check(tokensFile.isFile) { "缺少已校验的 tokens.txt 词表，请先修复默认模型" }
        check(variantsRoot.isDirectory || variantsRoot.mkdirs()) { "无法创建本地模型变体目录" }
        check(availableBytes() >= fp32Spec.bytes + PinnedModelInstaller.FREE_MARGIN) {
            "存储空间不足，导入 FP32 模型需要更多可用空间"
        }

        val staging = File(variantsRoot, "staging-fp32-${UUID.randomUUID()}")
        check(staging.mkdirs()) { "无法创建 FP32 模型暂存目录" }
        var copied = 0L
        try {
            val stagedModel = File(staging, fp32Spec.name)
            openStream().use { input ->
                PinnedModelInstaller.copyVerified(fp32Spec, input, stagedModel, checkpoint) { count ->
                    copied += count
                    progress(copied)
                }
            }
            checkpoint()
            try {
                verifyRuntimeLoad(stagedModel, tokensFile)
            } catch (error: Throwable) {
                throw IllegalStateException("FP32 模型本地加载验证失败，已保留原可用模型", error)
            }
            File(staging, VERIFIED_MARKER).writeText(fp32Marker)
            publish {
                checkpoint()
                activateFp32(staging)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    @Synchronized
    fun removeFp32() {
        fp32Dir.deleteRecursively()
        fp32PreviousDir.deleteRecursively()
        if (selectedVariant() == LocalAsrModelVariant.SENSEVOICE_FP32) {
            writeSelectedId(LocalAsrModelVariant.SENSEVOICE_INT8.id)
        }
    }

    @Synchronized
    fun resolveActiveModel(): ResolvedOfflineAsrModel {
        check(isBaseInstalled()) { "请先安装并验证 SenseVoice 模型" }
        val baseDir = baseModelDir()
        val tokensFile = File(baseDir, "tokens.txt")
        val int8File = File(baseDir, LocalAsrModelVariant.SENSEVOICE_INT8.fileName)
        check(int8File.isFile && tokensFile.isFile) { "默认 INT8 SenseVoice 模型文件不完整，请重新安装" }

        val desired = selectedVariant()
        if (desired == LocalAsrModelVariant.SENSEVOICE_FP32) {
            val fp32File = File(fp32Dir, fp32Spec.name)
            if (isFp32Installed() && fp32File.isFile) {
                return ResolvedOfflineAsrModel(
                    variant = LocalAsrModelVariant.SENSEVOICE_FP32,
                    modelFile = fp32File,
                    tokensFile = tokensFile,
                )
            }
            // Error recovery: automatically fall back to verified INT8 weights.
            writeSelectedId(LocalAsrModelVariant.SENSEVOICE_INT8.id)
            return ResolvedOfflineAsrModel(
                variant = LocalAsrModelVariant.SENSEVOICE_INT8,
                modelFile = int8File,
                tokensFile = tokensFile,
                recoveredFromFallback = true,
                recoveryMessage = "FP32 权重不可用或校验未通过，已自动回退到默认 INT8 SenseVoice 模型",
            )
        }
        return ResolvedOfflineAsrModel(
            variant = LocalAsrModelVariant.SENSEVOICE_INT8,
            modelFile = int8File,
            tokensFile = tokensFile,
        )
    }

    @Synchronized
    fun fallbackToInt8OnRuntimeError(): ResolvedOfflineAsrModel? {
        if (!isBaseInstalled()) return null
        writeSelectedId(LocalAsrModelVariant.SENSEVOICE_INT8.id)
        val baseDir = baseModelDir()
        val int8File = File(baseDir, LocalAsrModelVariant.SENSEVOICE_INT8.fileName)
        val tokensFile = File(baseDir, "tokens.txt")
        if (!int8File.isFile || !tokensFile.isFile) return null
        return ResolvedOfflineAsrModel(
            variant = LocalAsrModelVariant.SENSEVOICE_INT8,
            modelFile = int8File,
            tokensFile = tokensFile,
            recoveredFromFallback = true,
            recoveryMessage = "FP32 模型运行初始化失败，已自动回退到默认 INT8 SenseVoice 模型",
        )
    }

    @Synchronized
    private fun activateFp32(staging: File) {
        if (fp32Dir.exists()) {
            check(fp32PreviousDir.deleteRecursively()) { "无法清理 FP32 旧模型备份" }
            moveAtomicOrFallback(fp32Dir, fp32PreviousDir)
        }
        try {
            moveAtomicOrFallback(staging, fp32Dir)
        } catch (failure: Exception) {
            if (fp32PreviousDir.exists()) moveAtomicOrFallback(fp32PreviousDir, fp32Dir)
            throw failure
        }
        fp32PreviousDir.deleteRecursively()
        writeSelectedId(LocalAsrModelVariant.SENSEVOICE_FP32.id)
    }

    private fun moveAtomicOrFallback(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(source.toPath(), target.toPath())
        }
    }

    private companion object {
        const val VERIFIED_MARKER = "verified.sha256"
    }
}
