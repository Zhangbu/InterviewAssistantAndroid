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
    val activeVariant: LocalAsrModelVariant = LocalAsrModelVariant.SENSEVOICE_INT8,
    val fp32Installed: Boolean = false,
    val fp32Bytes: Long = 0L,
    val fp32Source: String = "",
)

internal enum class ModelNetwork { OFFLINE, METERED, UNMETERED }

internal class OfflineAsrModelStore private constructor(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "offline-asr")
    private val prefs = context.getSharedPreferences("offline_asr_models", Context.MODE_PRIVATE)
    private val manifest = Properties().apply { context.assets.open("sensevoice.properties").use(::load) }
    private fun spec(name: String) = ModelFile(name, manifest.getProperty("$name.bytes").toLong(),
        manifest.getProperty("$name.sha256"))
    private val files = listOf("model.int8.onnx", "tokens.txt", "LICENSE").map(::spec)
    private val fp32Spec = spec("model.onnx")
    private val fp32Source = manifest.getProperty("model.onnx.source", "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/model.onnx")
    private val archive = spec("archive")
    private val installer = PinnedModelInstaller(root, files, ::availableBytes) { name, file ->
        // Older imports accepted a license reference rather than pinning its exact bytes.
        name == "LICENSE" && file.length() in 1..1_000_000 && runCatching {
            file.readText().contains("github.com/modelscope/FunASR", ignoreCase = true)
        }.getOrDefault(false)
    }
    private val variantManager = OfflineAsrVariantManager(
        root = root,
        baseModelDir = { File(root, "current") },
        isBaseInstalled = installer::isInstalled,
        fp32Spec = fp32Spec,
        availableBytes = ::availableBytes,
        readSelectedId = { prefs.getString(PREF_ACTIVE_VARIANT, LocalAsrModelVariant.SENSEVOICE_INT8.id) ?: LocalAsrModelVariant.SENSEVOICE_INT8.id },
        writeSelectedId = { id -> prefs.edit().putString(PREF_ACTIVE_VARIANT, id).apply() },
        verifyRuntimeLoad = { modelFile, tokensFile ->
            SenseVoiceDecoder(modelFile, tokensFile, "auto").use { }
        },
    )
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().followSslRedirects(false).retryOnConnectionFailure(false)
        .readTimeout(30, TimeUnit.SECONDS).callTimeout(20, TimeUnit.MINUTES).build()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var operation: Operation? = null

    init {
        installer.recover()
        variantManager.recover()
    }

    private fun buildState(
        importing: Boolean = false,
        copiedBytes: Long = 0,
        totalBytes: Long = 0,
        message: String? = null,
    ): OfflineModelState {
        val installed = installer.isInstalled()
        val fp32Installed = variantManager.isFp32Installed()
        val activeVariant = if (fp32Installed) variantManager.selectedVariant() else LocalAsrModelVariant.SENSEVOICE_INT8
        val defaultMessage = when {
            !installed -> "尚未安装离线模型"
            activeVariant == LocalAsrModelVariant.SENSEVOICE_FP32 -> "SenseVoice FP32 高精度离线模型已就绪"
            else -> "SenseVoice 离线模型已就绪"
        }
        return OfflineModelState(
            installed = installed,
            importing = importing,
            copiedBytes = copiedBytes,
            totalBytes = totalBytes,
            message = message ?: defaultMessage,
            activeVariant = activeVariant,
            fp32Installed = fp32Installed,
            fp32Bytes = fp32Spec.bytes,
            fp32Source = fp32Source,
        )
    }

    private val mutableState = MutableStateFlow(buildState())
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

    fun importFp32(uri: Uri) = start("正在校验并导入 FP32 model.onnx", fp32Spec.bytes) { task ->
        val resolver = context.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        check(displayName == null || displayName.endsWith(".onnx", ignoreCase = true)) {
            "请选择 SenseVoice 同架构 FP32 权重文件 model.onnx"
        }
        variantManager.importFp32(
            openStream = { checkNotNull(resolver.openInputStream(uri)) { "无法读取所选的 FP32 模型文件" } },
            checkpoint = task::checkpoint,
            progress = task::progress,
            publish = task::publish,
        )
    }

    @Synchronized fun selectModelVariant(variant: LocalAsrModelVariant): Result<LocalAsrModelVariant> {
        if (operation != null) return Result.failure(IllegalStateException("正在安装或导入模型，请稍候切换"))
        val result = variantManager.selectVariant(variant)
        if (result.isSuccess) {
            mutableState.value = buildState()
        } else {
            mutableState.value = buildState(message = result.exceptionOrNull()?.message ?: "模型切换失败")
        }
        return result
    }

    @Synchronized fun removeFp32Model() {
        if (operation != null) return
        variantManager.removeFp32()
        mutableState.value = buildState(message = "已移除 FP32 模型并恢复默认 INT8 模型")
    }

    fun resolveActiveModel(): ResolvedOfflineAsrModel {
        val resolved = variantManager.resolveActiveModel()
        if (resolved.recoveredFromFallback) {
            mutableState.value = buildState(message = resolved.recoveryMessage)
        }
        return resolved
    }

    fun fallbackToInt8AfterFailure(): ResolvedOfflineAsrModel? {
        val fallback = variantManager.fallbackToInt8OnRuntimeError()
        if (fallback != null) {
            mutableState.value = buildState(message = fallback.recoveryMessage)
        }
        return fallback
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
                    mutableState.value = when {
                        error == null -> buildState()
                        task.cancelled || error is CancellationException -> buildState(message = "已取消模型安装，可重新开始")
                        error is IOException -> buildState(message = "模型读取或下载中断，请检查网络、文件权限和可用空间后重试")
                        else -> buildState(message = error.message ?: "模型安装失败，请重试或手动导入")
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
            mutableState.value = buildState(importing = true, totalBytes = total, message = label)
        }

        fun progress(bytes: Long) {
            if (bytes - reported < 512 * 1024 && bytes != mutableState.value.totalBytes) return
            reported = bytes
            mutableState.value = mutableState.value.copy(copiedBytes = bytes)
        }
    }

    companion object {
        private const val BUNDLE = "offline-sensevoice"
        private const val PREF_ACTIVE_VARIANT = "active_variant"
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
