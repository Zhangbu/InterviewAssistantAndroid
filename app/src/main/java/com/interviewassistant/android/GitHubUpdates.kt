package com.interviewassistant.android

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.buffer
import okio.source
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException

internal class UpdateRequest {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null

    val isCancelled get() = cancelled

    fun cancel() {
        cancelled = true
        active?.cancel()
    }

    fun checkpoint() {
        if (cancelled) throw CancellationException("更新已取消")
    }

    fun <T> run(call: Call, read: (okhttp3.Response) -> T): T {
        active = call
        try {
            checkpoint()
            return call.execute().use(read)
        } finally {
            active = null
        }
    }
}

internal class UpdateFailure(message: String) : Exception(message)

internal class GitHubUpdates(
    private val calls: Call.Factory = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build(),
) {
    private val releasesUrl = "https://api.github.com/repos/${UpdatePolicy.REPOSITORY}/releases?per_page=30".toHttpUrl()

    fun check(installed: UpdateApkIdentity, includeTests: Boolean, request: UpdateRequest): UpdateOffer? {
        val started = System.nanoTime()
        val json = read(releasesUrl, request, githubApi = true) { body -> bytes(body, 1024L * 1024).toString(Charsets.UTF_8) }
        val releases = UpdatePolicy.releases(json, includeTests)
        var fallback: UpdateOffer? = null
        for (release in releases) {
            request.checkpoint()
            if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(60)) throw UpdateFailure("GitHub 更新检查超时")
            val code = release.asset("build-info.txt")?.let { UpdatePolicy.versionCode(metadata(it, request), release) }
            if (code != null && code <= installed.versionCode) continue
            if (code == null && !UpdatePolicy.isNewer(release.version, installed.versionName.orEmpty())) continue
            if (code == null && fallback?.packages?.isNotEmpty() == true) continue
            val offer = UpdateOffer(release, code, packages(release, request))
            if (code != null && offer.packages.isNotEmpty()) return offer
            if (fallback == null || (fallback.packages.isEmpty() && offer.packages.isNotEmpty())) fallback = offer
        }
        return fallback
    }

    private fun packages(release: UpdateRelease, request: UpdateRequest): List<UpdateAsset> {
        val assets = listOfNotNull(release.asset(release.standardName), release.asset(release.fullName))
        val sums = if (assets.any { it.sha256 == null }) release.asset("SHA256SUMS.txt")?.let { metadata(it, request) } else null
        return assets.mapNotNull { apk ->
            val sha = apk.sha256 ?: sums?.let { UpdatePolicy.checksum(it, apk.name) }
            sha?.let { apk.copy(sha256 = it) }
        }
    }

    fun download(asset: UpdateAsset, file: File, request: UpdateRequest, progress: (Long) -> Unit) {
        require(asset.bytes in 1..UpdatePolicy.MAX_APK_BYTES && asset.sha256 != null)
        read(asset.url, request, large = true) { body ->
            check(body.contentLength() in listOf(-1L, asset.bytes)) { "下载大小与发布附件不符" }
            file.outputStream().buffered().use { output ->
                copyAndVerifyUpdate(body.byteStream(), output, asset, request, progress)
            }
        }
    }

    private fun metadata(asset: UpdateAsset, request: UpdateRequest): String = read(asset.url, request) { body ->
        val value = bytes(body, asset.bytes, exact = true)
        check(asset.sha256 == null || sha256(value) == asset.sha256) { "GitHub 发布元数据摘要不符" }
        value.toString(Charsets.UTF_8)
    }

    private fun bytes(body: ResponseBody, limit: Long, exact: Boolean = false): ByteArray {
        check(body.contentLength() <= limit) { "GitHub 发布元数据过大" }
        val source = body.byteStream().source().buffer()
        check(!source.request(limit + 1)) { "GitHub 发布元数据过大" }
        val bytes = source.readByteArray()
        check(!exact || bytes.size.toLong() == limit) { "GitHub 发布元数据大小不符" }
        return bytes
    }

    private fun <T> read(
        url: HttpUrl, request: UpdateRequest, githubApi: Boolean = false, large: Boolean = false,
        consume: (ResponseBody) -> T,
    ): T {
        var target = url
        repeat(4) {
            val builder = Request.Builder().url(target).header("User-Agent", "InterviewAssistantAndroid-Updates")
                .header("Accept-Encoding", "identity")
            if (githubApi) builder.header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            val call = calls.newCall(builder.build())
            call.timeout().timeout(if (large) 15 else 25, if (large) TimeUnit.MINUTES else TimeUnit.SECONDS)
            target = request.run(call) { response ->
                when {
                    response.code == 200 -> return@run DownloadResponse(consume(checkNotNull(response.body)), null)
                    response.code in listOf(301, 302, 303, 307, 308) -> {
                        val next = response.header("Location")?.let(target::resolve)
                        if (githubApi || next == null || !UpdatePolicy.assetRedirect(next)) throw UpdateFailure("GitHub 附件跳转地址不受信任")
                        DownloadResponse(null, next)
                    }
                    response.code == 429 || (response.code == 403 &&
                        (response.header("X-RateLimit-Remaining") == "0" || response.header("Retry-After") != null)) ->
                        throw UpdateFailure("GitHub API 请求已限流，请稍后重试")
                    else -> throw UpdateFailure("GitHub 返回 HTTP ${response.code}，请检查发布页或稍后重试")
                }
            }.let { result -> result.next ?: return result.value ?: error("空的更新响应") }
        }
        throw UpdateFailure("GitHub 附件跳转次数过多")
    }

    private data class DownloadResponse<T>(val value: T?, val next: HttpUrl?)
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun copyAndVerifyUpdate(
    input: InputStream, output: OutputStream?, asset: UpdateAsset, request: UpdateRequest, progress: (Long) -> Unit = {},
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var total = 0L
    var reported = 0L
    while (true) {
        request.checkpoint()
        val count = input.read(buffer)
        if (count == -1) break
        total += count
        check(total <= asset.bytes) { "下载大小超过发布附件大小" }
        digest.update(buffer, 0, count)
        output?.write(buffer, 0, count)
        if (total - reported >= 1024 * 1024 || total == asset.bytes) {
            reported = total
            progress(total)
        }
    }
    request.checkpoint()
    check(total == asset.bytes) { "APK 文件不完整" }
    check(digest.digest().toHex() == asset.sha256) { "APK SHA-256 校验失败" }
}
