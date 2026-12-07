package com.interviewassistant.android

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.UUID

internal data class ModelFile(val name: String, val bytes: Long, val sha256: String)

internal class PinnedModelInstaller(
    private val root: File,
    private val files: List<ModelFile>,
    private val availableBytes: () -> Long,
    private val legacyFile: (String, File) -> Boolean = { _, _ -> false },
) {
    private val current = File(root, "current")
    private val previous = File(root, "previous")
    private val marker = files.take(2).joinToString("\n", postfix = "\n") { it.sha256 }

    @Synchronized fun recover() {
        if (!current.exists() && previous.exists()) Files.move(previous.toPath(), current.toPath(), ATOMIC_MOVE)
        root.listFiles()?.filter { it.name.startsWith("staging-") || it.name.startsWith("download-") }
            ?.forEach { it.deleteRecursively() }
    }

    @Synchronized fun isInstalled(): Boolean = files.all {
        val installed = File(current, it.name)
        installed.isFile && (installed.length() == it.bytes || legacyFile(it.name, installed))
    } &&
        runCatching { File(current, "verified.sha256").readText() == marker }.getOrDefault(false)

    fun install(open: (String) -> InputStream, checkpoint: () -> Unit, progress: (Long) -> Unit,
                publish: (() -> Unit) -> Unit = { it() }) {
        stage(checkpoint, progress, publish) { entries, copy ->
            entries.forEach { file -> open(file.name).use { copy(file, it) } }
        }
    }

    fun stage(checkpoint: () -> Unit, progress: (Long) -> Unit,
              publish: (() -> Unit) -> Unit,
              populate: (List<ModelFile>, (ModelFile, InputStream) -> Unit) -> Unit) {
        checkSpace(files.sumOf { it.bytes })
        val staging = File(root, "staging-${UUID.randomUUID()}")
        check(staging.mkdir()) { "无法创建模型暂存目录" }
        var copied = 0L
        try {
            val verified = mutableSetOf<ModelFile>()
            populate(files) { file, input ->
                checkpoint()
                check(file in files && verified.add(file)) { "模型清单包含重复或未知文件" }
                copyVerified(file, input, File(staging, file.name), checkpoint) { count ->
                    copied += count
                    progress(copied)
                }
            }
            check(verified.size == files.size) { "模型包缺少权重、词表或许可" }
            File(staging, "verified.sha256").writeText(marker)
            publish {
                checkpoint()
                activate(staging)
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    @Synchronized private fun activate(staging: File) {
        if (current.exists()) {
            check(previous.deleteRecursively()) { "无法清理模型暂存备份" }
            Files.move(current.toPath(), previous.toPath(), ATOMIC_MOVE)
        }
        try {
            Files.move(staging.toPath(), current.toPath(), ATOMIC_MOVE)
        } catch (failure: Exception) {
            if (previous.exists()) Files.move(previous.toPath(), current.toPath(), ATOMIC_MOVE)
            throw failure
        }
        previous.deleteRecursively()
    }

    fun checkSpace(payloadBytes: Long) {
        check(root.isDirectory || root.mkdirs()) { "无法创建离线模型目录" }
        check(availableBytes() >= payloadBytes + FREE_MARGIN) { "存储空间不足，请腾出空间后重试" }
    }

    companion object {
        const val FREE_MARGIN = 16 * 1024 * 1024L

        fun copyVerified(file: ModelFile, input: InputStream, output: File, checkpoint: () -> Unit, progress: (Int) -> Unit) {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            var bytes = 0L
            output.outputStream().use { stream ->
                while (true) {
                    checkpoint()
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    check(bytes <= file.bytes) { "${file.name} 大小超出官方清单" }
                    digest.update(buffer, 0, count)
                    stream.write(buffer, 0, count)
                    progress(count)
                }
            }
            check(bytes == file.bytes && digest.digest().joinToString("") { "%02x".format(it) } == file.sha256) {
                "${file.name} 大小或 SHA-256 校验失败，请重试或手动导入官方文件"
            }
        }
    }
}
