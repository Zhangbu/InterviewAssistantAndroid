package com.interviewassistant.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

internal data class OfflineModelState(
    val installed: Boolean,
    val importing: Boolean = false,
    val copiedBytes: Long = 0,
    val totalBytes: Long = 0,
    val message: String = if (installed) "SenseVoice 离线模型已就绪" else "尚未安装离线模型",
)

internal enum class ModelNetwork { OFFLINE, METERED, UNMETERED }

internal class OfflineAsrModelStore private constructor(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "offline-asr")
    private val manifest = Properties().apply { context.assets.open("sensevoice.properties").use(::load) }
    private fun spec(name: String) = ModelFile(name, manifest.getProperty("$name.bytes").toLong(),
        manifest.getProperty("$name.sha256"))
    private val files = listOf("model.int8.onnx", "tokens.txt", "LICENSE").map(::spec)
    private val archive = spec("archive")
    private val installer = PinnedModelInstaller(root, files, ::availableBytes) { name, file ->
        // Older imports accepted a license reference rather than pinning its exact bytes.
        name == "LICENSE" && file.length() in 1..1_000_000 && runCatching {
            file.readText().contains("github.com/modelscope/FunASR", ignoreCase = true)
        }.getOrDefault(false)
    }
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().followSslRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(30, TimeUnit.SECONDS).callTimeout(20, TimeUnit.MINUTES).build()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var operation: Operation? = null

    init { installer.recover() }

    private val mutableState = MutableStateFlow(OfflineModelState(installer.isInstalled()))
    val state = mutableState.asStateFlow()
    val bundled = context.assets.list(BUNDLE)?.contains("model.int8.onnx") == true
    val downloadBytes get() = archive.bytes
    private val installedBytes = files.sumOf { it.bytes }
    val requiredDownloadBytes get() = archive.bytes + installedBytes + PinnedModelInstaller.FREE_MARGIN

    fun availableBytes(): Long = StatFs(context.noBackupFilesDir.absolutePath).availableBytes

    fun network(): ModelNetwork {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return when {
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true -> ModelNetwork.OFFLINE
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> ModelNetwork.UNMETERED
            else -> ModelNetwork.METERED
        }
    }

    @Synchronized fun cancelImport() {
        operation?.let {
            if (it.cancel()) mutableState.value = mutableState.value.copy(message = "正在取消…")
        }
    }

    fun download(allowMetered: Boolean, enabled: () -> Unit) = start(
        "正在下载官方 SenseVoice 模型", downloadBytes, skipInstalled = true, enabled = enabled,
    ) { task ->
        installer.checkSpace(archive.bytes + installedBytes)
        val temporary = File(root, "download-${UUID.randomUUID()}")
        val checkpoint = {
            task.checkpoint()
            when (network()) {
                ModelNetwork.OFFLINE -> error("网络不可用，恢复网络后可重新下载")
                ModelNetwork.METERED -> check(allowMetered) { "已切换到按流量计费的网络，请确认后重新下载" }
                ModelNetwork.UNMETERED -> Unit
            }
        }
        try {
            checkpoint()
            val call = http.newCall(Request.Builder().url(manifest.getProperty("archive.url")).build())
            task.call = call
            checkpoint()
            downloadModelArchive(call, archive, temporary, checkpoint, task::progress)
            task.call = null
            task.phase("正在校验并安装模型", installedBytes)
            installer.stage(task::checkpoint, task::progress, task::publish) { entries, copy ->
                val prefix = manifest.getProperty("archive.directory")
                val byPath = entries.associateBy { "$prefix/${it.name}" }
                TarArchiveInputStream(BZip2CompressorInputStream(temporary.inputStream().buffered())).use { tar ->
                    while (true) {
                        task.checkpoint()
                        val member = tar.nextEntry ?: break
                        val file = byPath[member.name] ?: continue
                        check(member.isFile && !member.isSymbolicLink && !member.isLink && member.size == file.bytes) {
                            "官方包内的 ${file.name} 类型或大小错误"
                        }
                        copy(file, tar)
                    }
                }
            }
        } finally {
            task.call = null
            temporary.delete()
        }
    }

    fun installBundled() {
        if (!bundled) return
        start("正在从安装包校验并安装模型", installedBytes, skipInstalled = true) { task ->
            installer.install({ context.assets.open("$BUNDLE/$it") }, task::checkpoint, task::progress, task::publish)
        }
    }

    fun import(uris: List<Uri>) = start("正在校验并导入模型", installedBytes) { task ->
        val resolver = context.contentResolver
        val selected = uris.mapNotNull { uri ->
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
            if (files.any { it.name == name }) name!! to uri else null
        }
        val byName = selected.toMap()
        check(selected.size == files.size && byName.size == files.size) {
            "请同时选择官方包的 model.int8.onnx、tokens.txt 和 LICENSE"
        }
        installer.install({ checkNotNull(resolver.openInputStream(byName.getValue(it))) { "无法读取 $it" } },
            task::checkpoint, task::progress, task::publish)
    }

    @Synchronized private fun start(
        label: String, total: Long, skipInstalled: Boolean = false, enabled: () -> Unit = {},
        work: (Operation) -> Unit,
    ) {
        if (operation != null) return
        if (skipInstalled && installer.isInstalled()) return
        val task = Operation()
        operation = task
        task.phase(label, total)
        worker.launch {
            val error = runCatching { task.checkpoint(); work(task) }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                synchronized(this@OfflineAsrModelStore) {
                    operation = null
                    val installed = installer.isInstalled()
                    mutableState.value = when {
                        error == null -> OfflineModelState(installed)
                        task.cancelled || error is CancellationException -> OfflineModelState(installed, message = "已取消模型安装，可重新开始")
                        error is IOException -> OfflineModelState(installed, message = "模型读取或下载中断，请检查网络、文件权限和可用空间后重试")
                        else -> OfflineModelState(installed, message = error.message ?: "模型安装失败，请重试或手动导入")
                    }
                }
                if (error == null) enabled()
            }
        }
    }

    fun modelDirectory(): File {
        check(installer.isInstalled()) { "请先安装并验证 SenseVoice 模型" }
        return File(root, "current")
    }

    private inner class Operation {
        @Volatile var cancelled = false
            private set
        @Volatile var call: Call? = null
        private var reported = 0L
        private var publishing = false

        fun checkpoint() { if (cancelled) throw CancellationException() }

        @Synchronized fun cancel(): Boolean {
            if (publishing) return false
            cancelled = true
            call?.cancel()
            return true
        }

        fun publish(activate: () -> Unit) {
            synchronized(this) {
                checkpoint()
                publishing = true
            }
            activate()
        }

        fun phase(label: String, total: Long) {
            reported = 0
            mutableState.value = OfflineModelState(mutableState.value.installed, true, totalBytes = total, message = label)
        }

        fun progress(bytes: Long) {
            if (bytes - reported < 512 * 1024 && bytes != mutableState.value.totalBytes) return
            reported = bytes
            mutableState.value = mutableState.value.copy(copiedBytes = bytes)
        }
    }

    companion object {
        private const val BUNDLE = "offline-sensevoice"
        @Volatile private var instance: OfflineAsrModelStore? = null

        fun get(context: Context): OfflineAsrModelStore = instance ?: synchronized(this) {
            instance ?: OfflineAsrModelStore(context.applicationContext).also { instance = it }
        }
    }
}

internal fun downloadModelArchive(call: Call, archive: ModelFile, output: File, checkpoint: () -> Unit,
                                  progress: (Long) -> Unit) {
    call.execute().use { response ->
        check(response.isSuccessful) { "官方模型下载失败（HTTP ${response.code}），请重试或手动导入" }
        val body = checkNotNull(response.body) { "官方模型下载响应为空" }
        val size = body.contentLength()
        check(size < 0 || size == archive.bytes) { "下载大小与官方清单不符" }
        var copied = 0L
        PinnedModelInstaller.copyVerified(archive, body.byteStream(), output, checkpoint) {
            copied += it
            progress(copied)
        }
    }
}
