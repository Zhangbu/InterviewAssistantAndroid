package com.interviewassistant.android

import android.content.Context
import android.os.StatFs
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal data class OfflineModelState(
    val installed: Boolean = false,
    val importing: Boolean = false,
    val copiedBytes: Long = 0,
    val totalBytes: Long = 0,
    val message: String = "尚未导入离线模型",
)

internal class OfflineAsrModelStore(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "offline-asr")
    private val active = File(root, "current")
    private val cancelled = AtomicBoolean(false)

    init {
        val backup = File(root, "previous")
        if (!active.exists() && backup.exists()) backup.renameTo(active)
    }

    private val installedOnOpen = isInstalled()
    @Volatile var state: OfflineModelState = OfflineModelState(
        installed = installedOnOpen,
        message = if (installedOnOpen) "SenseVoice 离线模型已就绪" else "尚未导入离线模型",
    )
        private set

    fun cancelImport() {
        cancelled.set(true)
    }

    @Synchronized fun import(contextUris: List<Uri>, update: (OfflineModelState) -> Unit): Boolean {
        require(contextUris.isNotEmpty()) { "请选择模型权重、tokens.txt 和 LICENSE" }
        cancelled.set(false)
        val files = contextUris.mapNotNull { uri ->
            val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            name?.let { it to uri }
        }.toMap()
        require(files.keys.containsAll(listOf(MODEL_FILE, TOKENS_FILE, LICENSE_FILE))) {
            "所选文件必须包含 model.int8.onnx、tokens.txt 和 LICENSE"
        }
        val total = files.values.sumOf { uri -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.coerceAtLeast(0) ?: 0 }
        require(total in MIN_TOTAL_BYTES..MAX_TOTAL_BYTES) { "模型文件大小不符合 SenseVoice int8 包范围" }

        root.mkdirs()
        val availableBytes = StatFs(root.absolutePath).availableBytes
        require(availableBytes >= total + MIN_FREE_BYTES) { "存储空间不足；导入需要约 230 MiB 可用空间" }
        val staging = File(root, "staging-${System.currentTimeMillis()}")
        val backup = File(root, "previous")
        deleteTree(staging)
        check(staging.mkdir()) { "无法创建模型暂存目录" }
        var copied = 0L
        state = OfflineModelState(importing = true, copiedBytes = 0, totalBytes = total, message = "正在导入模型文件")
        update(state)
        var lastProgressUpdate = 0L
        try {
            for ((name, uri) in files) {
                if (cancelled.get()) throw ImportCancelled()
                val output = File(staging, name)
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "无法读取 $name" }
                    output.outputStream().buffered().use { out ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            if (cancelled.get()) throw ImportCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            copied += count
                            if (copied - lastProgressUpdate >= PROGRESS_UPDATE_BYTES || copied == total) {
                                state = state.copy(copiedBytes = copied)
                                update(state)
                                lastProgressUpdate = copied
                            }
                        }
                    }
                }
            }
            check(sha256(File(staging, MODEL_FILE)) == MODEL_SHA256) { "模型权重校验失败；请从官方 SenseVoice 导出包重新选择" }
            check(sha256(File(staging, TOKENS_FILE)) == TOKENS_SHA256) { "tokens.txt 校验失败；请从官方 SenseVoice 导出包重新选择" }
            val licenseReference = File(staging, LICENSE_FILE).readText()
            require(licenseReference.contains("github.com/modelscope/FunASR", ignoreCase = true)) {
                "未找到 SenseVoice 模型许可来源"
            }
            check(File(staging, MODEL_FILE).length() == MODEL_BYTES) { "模型权重大小错误" }
            check(File(staging, TOKENS_FILE).length() == TOKENS_BYTES) { "tokens.txt 大小错误" }
            File(staging, VERIFIED_FILE).writeText("$MODEL_SHA256\n$TOKENS_SHA256\n")

            deleteTree(backup)
            if (active.exists()) check(active.renameTo(backup)) { "无法备份当前模型" }
            if (!staging.renameTo(active)) {
                if (backup.exists()) backup.renameTo(active)
                error("无法启用新模型")
            }
            deleteTree(backup)
            state = OfflineModelState(installed = true, message = "SenseVoice 离线模型已就绪")
            update(state)
            return true
        } catch (error: Throwable) {
            deleteTree(staging)
            state = OfflineModelState(installed = isInstalled(), message = when (error) {
                is ImportCancelled -> "模型导入已取消；现用模型已保留"
                else -> "模型导入失败：${error.message ?: "文件无效"}；现用模型已保留"
            })
            update(state)
            if (error !is ImportCancelled) throw error
            return false
        }
    }

    fun isInstalled(): Boolean {
        if (!active.isDirectory || File(active, MODEL_FILE).length() != MODEL_BYTES ||
            File(active, TOKENS_FILE).length() != TOKENS_BYTES) return false
        return runCatching { File(active, VERIFIED_FILE).readText() == "$MODEL_SHA256\n$TOKENS_SHA256\n" }
            .getOrDefault(false)
    }

    fun modelDirectory(): File {
        check(isInstalled()) { "请先导入并验证 SenseVoice 模型" }
        return active
    }

    private fun sha256(file: File): String {
        if (!file.isFile) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun deleteTree(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
        file.delete()
    }

    private class ImportCancelled : Exception()

    private companion object {
        const val MODEL_FILE = "model.int8.onnx"
        const val TOKENS_FILE = "tokens.txt"
        const val LICENSE_FILE = "LICENSE"
        const val VERIFIED_FILE = "verified.sha256"
        const val MODEL_BYTES = 239_233_841L
        const val TOKENS_BYTES = 315_894L
        const val MIN_TOTAL_BYTES = MODEL_BYTES + TOKENS_BYTES
        const val MAX_TOTAL_BYTES = MIN_TOTAL_BYTES + 1_000_000
        const val MIN_FREE_BYTES = 16 * 1024 * 1024L
        const val PROGRESS_UPDATE_BYTES = 4 * 1024 * 1024L
        const val MODEL_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
        const val TOKENS_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
    }
}
