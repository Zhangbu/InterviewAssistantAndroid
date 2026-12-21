package com.interviewassistant.android

import android.app.Application
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class UpdatePhase { IDLE, CHECKING, DOWNLOADING, VERIFYING, INSTALLER }

internal data class AppUpdateState(
    val includeTests: Boolean,
    val installedVersion: String = BuildConfig.VERSION_NAME,
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val offer: UpdateOffer? = null,
    val notice: String = "",
    val error: String = "",
    val readyVersion: Long? = null,
    val downloaded: Long = 0,
    val total: Long = 0,
    val remind: Boolean = false,
)

internal class AppUpdateViewModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("app_updates", Application.MODE_PRIVATE)
    private val directory = File(app.cacheDir, "app-updates")
    private val cooldowns = object : UpdateCooldownStore {
        override fun apiRetryAt() = prefs.getLong("api_retry_at", 0L)
        override fun assetRetryAt() = prefs.getLong("asset_retry_at", 0L)
        override fun saveApiRetryAt(at: Long) { prefs.edit().putLong("api_retry_at", at).apply() }
        override fun saveAssetRetryAt(at: Long) { prefs.edit().putLong("asset_retry_at", at).apply() }
    }
    private val github = GitHubUpdates(cooldowns = cooldowns)
    private val mutable = MutableStateFlow(AppUpdateState(prefs.getBoolean("include_tests", false)))
    val state = mutable.asStateFlow()
    private var active: UpdateRequest? = null
    private var pending: Pending? = null
    private var installerUri: Uri? = null
    private var initialized = false
    private var cleanup: Job? = null
    private var lastManualCheck = 0L

    private data class Pending(val offer: UpdateOffer, val asset: UpdateAsset, val file: File, val versionCode: Long)

    fun initialize() {
        if (initialized) return
        initialized = true
        val installed = installedIdentity()
        val lastInstall = prefs.getLong("attempted_install", 0)
        val interrupted = prefs.getBoolean("download_started", false)
        prefs.edit().remove("attempted_install").remove("download_started").apply()
        mutable.value = mutable.value.copy(installedVersion = installed.versionName.orEmpty(), notice = when {
            lastInstall > 0 && installed.versionCode == lastInstall -> "已安装 ${installed.versionName}（版本代码 ${installed.versionCode}）"
            lastInstall > 0 -> "系统未确认目标版本已安装，可重新检查并下载"
            interrupted -> "之前的下载已中断，请重新检查并下载"
            else -> ""
        })
        // The cache contains only updater-owned files. Restarting deliberately discards pending bytes.
        cleanup = viewModelScope.launch(Dispatchers.IO) {
            directory.listFiles()?.filter { cacheName.matches(it.name) }?.forEach { it.delete() }
        }
    }

    fun isMetered() = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    fun setIncludeTests(enabled: Boolean) {
        val current = mutable.value
        if (active != null || current.phase != UpdatePhase.IDLE || current.includeTests == enabled) return
        discardPending()
        prefs.edit().putBoolean("include_tests", enabled).remove("last_check").remove("remind_after").apply()
        lastManualCheck = 0L
        mutable.value = current.copy(includeTests = enabled, offer = null, readyVersion = null,
            remind = false, notice = "更新渠道已更改，请重新检查", error = "")
    }

    fun check(manual: Boolean) {
        val current = mutable.value
        if (active != null || current.phase != UpdatePhase.IDLE || pending != null) return
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last_check", 0)
        if (!manual && (now - last in 0 until CHECK_INTERVAL || now < prefs.getLong("remind_after", 0))) return
        if (manual) {
            if (now - lastManualCheck in 0 until MANUAL_CHECK_INTERVAL) {
                mutable.value = current.copy(notice = "检查过于频繁，请稍后再试", error = "")
                return
            }
            lastManualCheck = now
        }
        prefs.edit().putLong("last_check", now).apply()
        val request = UpdateRequest()
        active = request
        mutable.value = current.copy(phase = UpdatePhase.CHECKING, error = "", remind = false,
            notice = if (manual) "" else current.notice)
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { github.checkDetailed(installedIdentity(), current.includeTests, request) }
                val offer = result.offer
                val skipped = prefs.getStringSet("skipped_releases", emptySet()).orEmpty()
                val visible = offer?.takeIf { manual || it.release.id.toString() !in skipped }
                mutable.value = current.copy(offer = visible, error = "", notice = when {
                    result.usedStableFallback && manual && visible == null ->
                        "GitHub API 已限流或拒绝访问，官方最新稳定版未发现高于当前版本的可更新版本"
                    result.usedStableFallback && visible != null ->
                        "GitHub API 已限流或拒绝访问，已改用官方最新稳定版通道检查"
                    result.usedAllChannelsFallback && manual && visible == null ->
                        "GitHub API 已限流或拒绝访问，官方发布通道未发现高于当前版本的可更新版本"
                    result.usedAllChannelsFallback && visible != null ->
                        "GitHub API 已限流或拒绝访问，已改用官方发布通道检查"
                    !manual -> current.notice
                    visible == null -> "当前渠道未发现可供检查的新版本"
                    else -> ""
                }, remind = !manual && visible?.versionCode != null && visible.packages.isNotEmpty())
            } catch (error: Exception) {
                mutable.value = current.copy(error = if (manual) errorMessage(error) else "",
                    notice = if (manual) "" else current.notice, remind = false)
            } finally {
                active = null
            }
        }
    }

    fun defer(skip: Boolean) {
        val current = mutable.value
        if (active != null || current.phase != UpdatePhase.IDLE) return
        val release = current.offer?.release ?: return
        prefs.edit().apply {
            if (skip) {
                val skipped = prefs.getStringSet("skipped_releases", emptySet()).orEmpty()
                putStringSet("skipped_releases", (skipped + release.id.toString()).toList().takeLast(30).toSet())
            }
            else putLong("remind_after", System.currentTimeMillis() + CHECK_INTERVAL)
        }.apply()
        discardPending()
        mutable.value = current.copy(remind = false, offer = null, readyVersion = null, error = "",
            notice = if (skip) "已跳过 ${release.version} 的自动提醒" else "已延后更新提醒，可随时手动检查")
    }

    fun hideReminder() {
        mutable.value = mutable.value.copy(remind = false)
    }

    fun download(asset: UpdateAsset, meteredApproved: Boolean) {
        val current = mutable.value
        val offer = current.offer ?: return
        if (active != null || current.phase != UpdatePhase.IDLE || asset !in offer.packages || asset.sha256 == null) return
        if (isMetered() && !meteredApproved) {
            mutable.value = current.copy(error = "当前为计费网络，请确认流量用量后再下载")
            return
        }
        discardPending()
        val request = UpdateRequest()
        active = request
        mutable.value = current.copy(phase = UpdatePhase.DOWNLOADING, readyVersion = null, error = "",
            notice = "", downloaded = 0, total = asset.bytes, remind = false)
        viewModelScope.launch {
            val stem = "${offer.release.id}-${asset.id}-${asset.sha256}"
            val partial = File(directory, "$stem.part")
            val apk = File(directory, "$stem.apk")
            try {
                pending = withContext(Dispatchers.IO) {
                    cleanup?.join()
                    prefs.edit().putBoolean("download_started", true).apply()
                    check(directory.isDirectory || directory.mkdirs()) { "无法创建更新缓存" }
                    directory.listFiles()?.filter { cacheName.matches(it.name) }?.forEach { it.delete() }
                    check(directory.usableSpace >= asset.bytes + FREE_MARGIN) { "可用空间不足，无法下载 APK" }
                    github.download(asset, partial, request) { count ->
                        if (!meteredApproved && isMetered()) throw UpdateFailure("网络已切换为计费连接，请重新确认后下载")
                        mutable.value = mutable.value.copy(downloaded = count)
                    }
                    request.checkpoint()
                    mutable.value = mutable.value.copy(phase = UpdatePhase.VERIFYING)
                    check(partial.renameTo(apk)) { "无法保存下载的 APK" }
                    val identity = archiveIdentity(apk)
                    UpdatePolicy.validateApk(signedInstalledIdentity(), identity, offer)
                    request.checkpoint()
                    Pending(offer, asset, apk, identity.versionCode)
                }
                mutable.value = mutable.value.copy(readyVersion = pending?.versionCode)
            } catch (error: Exception) {
                withContext(Dispatchers.IO) { apk.delete() }
                mutable.value = mutable.value.copy(error = if (request.isCancelled) "已取消下载，可重新开始" else errorMessage(error))
            } finally {
                if (pending == null) prefs.edit().remove("download_started").apply()
                partial.delete()
                mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE)
                active = null
            }
        }
    }

    fun cancelDownload() {
        if (mutable.value.phase == UpdatePhase.DOWNLOADING) active?.cancel()
    }

    @Suppress("DEPRECATION") // Android's user-confirmed package installer.
    fun install(blocker: () -> String?, openSettings: (Intent) -> Unit, openInstaller: (Intent) -> Unit) {
        val item = pending ?: return
        if (active != null || mutable.value.phase != UpdatePhase.IDLE) return
        fun canContinue(): Boolean {
            val error = blocker() ?: return true
            mutable.value = mutable.value.copy(error = error)
            return false
        }
        if (!canContinue()) return
        if (!app.packageManager.canRequestPackageInstalls()) {
            launchSystem(openSettings, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")))
            return
        }
        val request = UpdateRequest()
        active = request
        mutable.value = mutable.value.copy(phase = UpdatePhase.VERIFYING, error = "", notice = "")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    item.file.inputStream().use { copyAndVerifyUpdate(it, null, item.asset, request) }
                    UpdatePolicy.validateApk(signedInstalledIdentity(), archiveIdentity(item.file), item.offer)
                }
                if (!canContinue()) return@launch
                if (!app.packageManager.canRequestPackageInstalls()) {
                    mutable.value = mutable.value.copy(error = "安装权限已更改，请再次点击安装")
                    return@launch
                }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", item.file)
                val intent = Intent(Intent.ACTION_INSTALL_PACKAGE, uri).apply {
                    clipData = ClipData.newRawUri("APK", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_RETURN_RESULT, true)
                }
                if (!prefs.edit().putLong("attempted_install", item.versionCode).commit()) {
                    throw UpdateFailure("无法记录待安装版本，请重试")
                }
                installerUri = uri
                if (launchSystem(openInstaller, intent)) {
                    mutable.value = mutable.value.copy(phase = UpdatePhase.INSTALLER)
                } else {
                    app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    installerUri = null
                    prefs.edit().remove("attempted_install").apply()
                }
            } catch (error: Exception) {
                discardPending()
                mutable.value = mutable.value.copy(error = errorMessage(error), readyVersion = null)
            } finally {
                if (mutable.value.phase != UpdatePhase.INSTALLER) mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE)
                active = null
            }
        }
    }

    fun settingsReturned() {
        if (pending == null) return
        val allowed = app.packageManager.canRequestPackageInstalls()
        mutable.value = mutable.value.copy(notice = if (allowed) "已授权，请再次点击安装并由系统确认" else "",
            error = if (allowed) "" else "系统未授予安装权限，可以重试或保留当前版本")
    }

    fun installerReturned() {
        installerUri?.let { app.revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        installerUri = null
        val target = prefs.getLong("attempted_install", 0)
        if (target <= 0) return
        prefs.edit().remove("attempted_install").apply()
        val installed = installedIdentity()
        val success = installed.versionCode == target
        if (success) discardPending()
        mutable.value = mutable.value.copy(phase = UpdatePhase.IDLE, installedVersion = installed.versionName.orEmpty(),
            offer = if (success) null else mutable.value.offer, readyVersion = pending?.versionCode,
            notice = if (success) "已安装 ${installed.versionName}（版本代码 $target）" else "系统未安装目标版本，可以重试")
    }

    @Suppress("DEPRECATION")
    private fun launchSystem(launch: (Intent) -> Unit, intent: Intent): Boolean = try {
        val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
        val activity = checkNotNull(app.packageManager.resolveActivity(intent, flags)?.activityInfo)
        launch(intent.setComponent(ComponentName(activity.packageName, activity.name)))
        true
    } catch (_: RuntimeException) {
        mutable.value = mutable.value.copy(error = "无法打开 Android 系统安装界面，请检查系统设置")
        false
    }

    private fun discardPending() {
        pending?.let {
            it.file.delete()
            prefs.edit().remove("download_started").apply()
        }
        pending = null
    }

    @Suppress("DEPRECATION")
    private fun installedIdentity() = app.packageManager.getPackageInfo(app.packageName, 0).let { info ->
        UpdateApkIdentity(info.packageName, info.longVersionCode, info.versionName, emptySet())
    }

    @Suppress("DEPRECATION")
    private fun signedInstalledIdentity() = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES).identity()

    private fun archiveIdentity(file: File): UpdateApkIdentity {
        val manager = app.packageManager
        // Android 10 triggers full archive certificate collection only with GET_SIGNATURES.
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        val parsed = if (Build.VERSION.SDK_INT >= 33) {
            manager.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageArchiveInfo(file.path, flags)
        }
        return checkNotNull(parsed) { "无法读取或验证 APK 签名" }.identity()
    }

    private fun PackageInfo.identity(): UpdateApkIdentity {
        val signing = checkNotNull(signingInfo) { "无法读取 APK 签名" }
        return UpdateApkIdentity(packageName, longVersionCode, versionName,
            signing.apkContentsSigners.orEmpty().map { sha256(it.toByteArray()) }.toSet(),
            signing.signingCertificateHistory.orEmpty().map { sha256(it.toByteArray()) })
    }

    private fun errorMessage(error: Exception): String = when (error) {
        is UnknownHostException -> "无法解析 GitHub 地址，请检查网络后重试"
        is SocketTimeoutException -> "连接 GitHub 超时，请检查网络后重试"
        is SSLException -> "GitHub 的 HTTPS 连接验证失败"
        is IOException -> "连接或文件读写中断，请检查网络和可用空间后重试"
        is JSONException -> "GitHub 返回的发布数据格式无法读取"
        is UpdateFailure, is IllegalStateException -> error.message.orEmpty().ifBlank { "更新检查失败，请重试" }
        else -> "更新操作失败，请重试"
    }

    override fun onCleared() {
        active?.cancel()
    }

    private companion object {
        const val CHECK_INTERVAL = 24 * 60 * 60 * 1000L
        const val MANUAL_CHECK_INTERVAL = 5_000L
        const val FREE_MARGIN = 32 * 1024 * 1024L
        val cacheName = Regex("[0-9]+-[0-9]+-[0-9a-f]{64}\\.(part|apk)")
    }
}
