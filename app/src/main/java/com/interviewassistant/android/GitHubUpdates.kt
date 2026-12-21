package com.interviewassistant.android

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

internal enum class UpdateFailureKind { API_RATE_LIMIT, ASSET_RATE_LIMIT, FORBIDDEN, FALLBACK_INVALID, GENERIC }

internal class UpdateFailure(
    message: String,
    val kind: UpdateFailureKind = UpdateFailureKind.GENERIC,
    val retryAt: Long? = null,
    val status: Int? = null,
) : Exception(message)

internal data class UpdateCheckResult(
    val offer: UpdateOffer?,
    val usedStableFallback: Boolean = false,
    val usedAllChannelsFallback: Boolean = false,
) {
    val usedOfficialFallback get() = usedStableFallback || usedAllChannelsFallback
}

internal interface UpdateCooldownStore {
    fun apiRetryAt(): Long
    fun assetRetryAt(): Long
    fun saveApiRetryAt(at: Long)
    fun saveAssetRetryAt(at: Long)
}

internal class UpdateRequest {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null
    private val createdAtNanos = System.nanoTime()

    val isCancelled get() = cancelled

    fun cancel() {
        val call: Call?
        synchronized(this) {
            cancelled = true
            call = active
        }
        call?.cancel()
    }

    /**
     * Serializes cache commits with [cancel]. Cancellation that acquires this lock first makes
     * the checkpoint throw before [block] runs; a commit that acquires it first finishes its
     * in-memory writes before cancel can return. [block] must never perform network I/O.
     */
    fun commitIfActive(block: () -> Unit) {
        synchronized(this) {
            checkpoint()
            block()
        }
    }

    fun checkpoint() {
        if (cancelled) throw CancellationException("更新已取消")
    }

    fun checkCheckDeadline() {
        checkpoint()
        if (System.nanoTime() - createdAtNanos > TimeUnit.SECONDS.toNanos(60)) {
            throw UpdateFailure("GitHub 更新检查超时")
        }
    }

    fun <T> run(call: Call, read: (Response) -> T): T {
        active = call
        try {
            checkpoint()
            return call.execute().use(read)
        } catch (error: IOException) {
            if (cancelled) throw CancellationException("更新已取消").apply { initCause(error) }
            throw error
        } finally {
            if (active === call) active = null
        }
    }
}

internal class GitHubUpdates(
    private val calls: Call.Factory = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build(),
    private val now: () -> Long = System::currentTimeMillis,
    private val cooldowns: UpdateCooldownStore? = null,
    private val releaseCacheTtlMs: Long = RELEASE_CACHE_TTL_MS,
    private val metadataCacheTtlMs: Long = METADATA_CACHE_TTL_MS,
) {
    private val releasesUrl = "https://api.github.com/repos/${UpdatePolicy.REPOSITORY}/releases?per_page=30".toHttpUrl()
    private val cacheLock = Any()
    private val cooldownLock = Any()
    private val channelLocks = Array(2) { Any() }
    private val releaseCache = HashMap<Boolean, CachedReleases>()
    private val metadataCache = HashMap<String, CachedText>()
    private val sizeCache = HashMap<String, Long>()
    @Volatile private var apiLimitedUntil = cooldowns?.apiRetryAt() ?: 0L
    @Volatile private var assetLimitedUntil = cooldowns?.assetRetryAt() ?: 0L

    private data class CachedReleases(val releases: List<UpdateRelease>, val at: Long)
    private data class CachedText(val text: String, val at: Long)

    /** A single check stages every cache entry and commits only after it finishes uncancelled. */
    private class CacheBatch {
        val releases = HashMap<Boolean, CachedReleases>()
        val metadata = HashMap<String, CachedText>()
        val sizes = HashMap<String, Long>()
    }

    /** Keeps the original single-value contract for existing callers. */
    fun check(installed: UpdateApkIdentity, includeTests: Boolean, request: UpdateRequest): UpdateOffer? =
        checkDetailed(installed, includeTests, request).offer

    fun checkDetailed(installed: UpdateApkIdentity, includeTests: Boolean, request: UpdateRequest): UpdateCheckResult {
        request.checkpoint()
        synchronized(channelLocks[if (includeTests) 1 else 0]) {
            request.checkpoint()
            val batch = CacheBatch()
            val cached = synchronized(cacheLock) {
                releaseCache[includeTests]?.takeIf { fresh(it.at, releaseCacheTtlMs) }?.releases
            }
            val result = if (cached != null) {
                UpdateCheckResult(evaluate(installed, cached, request, batch))
            } else {
                val releases = try {
                    fetchReleases(includeTests, request, batch)
                } catch (failure: UpdateFailure) {
                    if (failure.kind == UpdateFailureKind.API_RATE_LIMIT ||
                        (failure.kind == UpdateFailureKind.FORBIDDEN && failure.status == 403)) {
                        return fallbackOfficial(installed, includeTests, request, batch).also {
                            commit(batch, request)
                        }
                    }
                    throw failure
                }
                request.checkpoint()
                try {
                    UpdateCheckResult(evaluate(installed, releases, request, batch))
                } catch (error: Throwable) {
                    if (error is CancellationException || request.isCancelled) throw error
                    commitReleases(batch, request)
                    throw error
                }
            }
            commit(batch, request)
            return result
        }
    }

    private fun commitReleases(batch: CacheBatch, request: UpdateRequest) {
        if (batch.releases.isEmpty()) return
        synchronized(cacheLock) {
            request.commitIfActive {
                releaseCache.putAll(batch.releases)
            }
        }
    }

    private fun commit(batch: CacheBatch, request: UpdateRequest) {
        synchronized(cacheLock) {
            request.commitIfActive {
                releaseCache.putAll(batch.releases)
                metadataCache.putAll(batch.metadata)
                sizeCache.putAll(batch.sizes)
            }
        }
    }

    private fun fetchReleases(includeTests: Boolean, request: UpdateRequest, batch: CacheBatch): List<UpdateRelease> {
        val retryAt = apiLimitedUntil
        if (now() < retryAt) {
            throw UpdateFailure("GitHub API 请求已限流，请稍后重试", UpdateFailureKind.API_RATE_LIMIT, retryAt)
        }
        val json = read(releasesUrl, request, githubApi = true, expectedName = "releases") { response ->
            bytes(checkNotNull(response.body), 1024L * 1024).toString(Charsets.UTF_8)
        }
        request.checkpoint()
        val releases = UpdatePolicy.releases(json, includeTests)
        request.checkpoint()
        batch.releases[includeTests] = CachedReleases(releases, now())
        return releases
    }

    /**
     * Only the newest release in the selected channel is evaluated. Older releases must never
     * trigger one metadata request each when the user is already up to date.
     */
    private fun evaluate(
        installed: UpdateApkIdentity, releases: List<UpdateRelease>, request: UpdateRequest, batch: CacheBatch,
    ): UpdateOffer? {
        val release = releases.firstOrNull() ?: return null
        request.checkpoint()
        val buildInfo = release.asset("build-info.txt")
        val code = if (buildInfo != null) UpdatePolicy.versionCode(metadata(buildInfo, request, batch), release) else null
        if (code != null && code <= installed.versionCode) return null
        if (code == null && !UpdatePolicy.isNewer(release.version, installed.versionName.orEmpty())) return null
        return UpdateOffer(release, code, packages(release, request, batch))
    }

    private fun packages(release: UpdateRelease, request: UpdateRequest, batch: CacheBatch): List<UpdateAsset> {
        val assets = listOfNotNull(release.asset(release.standardName), release.asset(release.fullName))
        val sums = if (assets.any { it.sha256 == null }) release.asset("SHA256SUMS.txt")?.let { metadata(it, request, batch) } else null
        return assets.mapNotNull { apk ->
            val sha = apk.sha256 ?: sums?.let { UpdatePolicy.checksum(it, apk.name) }
            sha?.let { apk.copy(sha256 = it) }
        }
    }

    private fun fallbackOfficial(
        installed: UpdateApkIdentity, includeTests: Boolean, request: UpdateRequest, batch: CacheBatch,
    ): UpdateCheckResult {
        request.checkpoint()
        val latestStableTag = fetchLatestTag(request)
        if (!includeTests && latestStableTag == null) throw fallbackInvalid()
        if (latestStableTag != null && UpdatePolicy.isPrereleaseTag(latestStableTag) != false) throw fallbackInvalid()
        val atomXml = metadataText(
            UpdatePolicy.releasesAtomUrl(), request, UpdatePolicy.MAX_ATOM_BYTES,
            exactBytes = null, expectedSha = null, expectedName = "releases.atom", batch = batch,
        )
        val entries = UpdatePolicy.releasesAtom(atomXml) ?: throw fallbackInvalid()
        if (entries.isEmpty()) throw fallbackInvalid()
        val entry: AtomReleaseEntry
        val prerelease: Boolean
        if (!includeTests) {
            val stableTag = latestStableTag ?: throw fallbackInvalid()
            entry = entries.singleOrNull { it.tag == stableTag } ?: throw fallbackInvalid()
            prerelease = false
        } else {
            entry = entries.first()
            prerelease = if (latestStableTag == null) {
                if (UpdatePolicy.isPrereleaseTag(entry.tag) != true) throw fallbackInvalid()
                true
            } else if (entry.tag == latestStableTag) {
                if (UpdatePolicy.isPrereleaseTag(entry.tag) != false) throw fallbackInvalid()
                false
            } else true
        }
        val atomRelease = UpdateRelease(
            id = 0, tag = entry.tag, prerelease = prerelease, notes = entry.notes,
            assets = emptyList(), title = entry.title, publishedAt = entry.publishedAt,
        )
        val buildInfoText = metadataText(
            UpdatePolicy.releaseDownloadUrl(entry.tag, "build-info.txt"), request,
            UpdatePolicy.MAX_METADATA_BYTES, exactBytes = null, expectedSha = null, expectedName = "build-info.txt", batch = batch,
        )
        val info = UpdatePolicy.buildInfo(buildInfoText, atomRelease) ?: throw fallbackInvalid()
        val stableFlag = !includeTests
        val allFlag = includeTests
        if (info.versionCode <= installed.versionCode) {
            return UpdateCheckResult(null, usedStableFallback = stableFlag, usedAllChannelsFallback = allFlag)
        }
        val sumsText = metadataText(
            UpdatePolicy.releaseDownloadUrl(info.tag, "SHA256SUMS.txt"), request,
            UpdatePolicy.MAX_METADATA_BYTES, exactBytes = null, expectedSha = null, expectedName = "SHA256SUMS.txt", batch = batch,
        )
        val standardSha = UpdatePolicy.checksum(sumsText, info.apkName) ?: throw fallbackInvalid()
        if (!standardSha.equals(info.apkSha256, ignoreCase = true)) throw fallbackInvalid()
        val fullName = "InterviewAssistantAndroid-${info.version}-offline.apk"
        val fullSha = UpdatePolicy.checksum(sumsText, fullName)
        val standard = fallbackAsset(info.tag, info.apkName, standardSha, request, batch)
        val full = if (fullSha != null) {
            try {
                fallbackAsset(info.tag, fullName, fullSha, request, batch)
            } catch (failure: UpdateFailure) {
                if (failure.status == 404) null else throw failure
            }
        } else null
        val assets = listOfNotNull(standard, full)
        val release = atomRelease.copy(
            id = UpdatePolicy.FALLBACK_RELEASE_ID_BASE + info.versionCode,
            assets = assets,
        )
        return UpdateCheckResult(
            UpdateOffer(release, info.versionCode, assets),
            usedStableFallback = stableFlag, usedAllChannelsFallback = allFlag,
        )
    }

    private fun fetchLatestTag(request: UpdateRequest): String? {
        request.checkCheckDeadline()
        val retryAt = assetLimitedUntil
        if (now() < retryAt) {
            throw UpdateFailure("GitHub 附件请求已限流，请稍后重试", UpdateFailureKind.ASSET_RATE_LIMIT, retryAt)
        }
        val source = UpdatePolicy.latestReleaseUrl()
        val builder = Request.Builder().url(source).header("User-Agent", "InterviewAssistantAndroid-Updates")
            .header("Accept-Encoding", "identity").get()
        val call = calls.newCall(builder.build())
        call.timeout().timeout(25, TimeUnit.SECONDS)
        val tag = request.run(call) { response ->
            when (response.code) {
                302 -> {
                    val location = response.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw fallbackUntrusted()
                    val target = source.resolve(location) ?: throw fallbackUntrusted()
                    UpdatePolicy.latestReleaseTag(source, target) ?: throw fallbackUntrusted()
                }
                404 -> null
                429, 403 -> throw httpFailure(response, githubApi = false)
                else -> throw fallbackInvalid()
            }
        }
        request.checkpoint()
        return tag
    }

    private fun fallbackInvalid() =
        UpdateFailure("官方 Release 信息校验失败，请打开官方 Release 页面", UpdateFailureKind.FALLBACK_INVALID)

    private fun fallbackUntrusted() =
        UpdateFailure("官方 Release 跳转地址不受信任，请打开官方 Release 页面", UpdateFailureKind.FALLBACK_INVALID)

    private fun fallbackAsset(tag: String, name: String, sha: String, request: UpdateRequest, batch: CacheBatch): UpdateAsset {
        val url = UpdatePolicy.releaseDownloadUrl(tag, name)
        return UpdateAsset(assetId(sha), name, headSize(url, request, name, batch), sha, url)
    }

    private fun assetId(sha: String): Long = sha.take(15).toLong(16).coerceAtLeast(1L)

    private fun headSize(url: HttpUrl, request: UpdateRequest, name: String, batch: CacheBatch): Long {
        val key = url.toString()
        batch.sizes[key]?.let { request.checkpoint(); return it }
        synchronized(cacheLock) {
            sizeCache[key]?.let { request.checkpoint(); return it }
        }
        val size = read(url, request, method = "HEAD", expectedName = name) { response ->
            val raw = response.header("Content-Length")?.trim()?.toLongOrNull()
            if (raw == null || raw !in 1..UpdatePolicy.MAX_APK_BYTES) {
                throw UpdateFailure("官方发布附件大小无效，请打开官方 Release 页面", UpdateFailureKind.FALLBACK_INVALID)
            }
            raw
        }
        request.checkpoint()
        batch.sizes[key] = size
        return size
    }

    fun download(asset: UpdateAsset, file: File, request: UpdateRequest, progress: (Long) -> Unit) {
        require(asset.bytes in 1..UpdatePolicy.MAX_APK_BYTES && asset.sha256 != null)
        read(asset.url, request, large = true, expectedName = asset.name) { response ->
            val body = checkNotNull(response.body)
            check(body.contentLength() in listOf(-1L, asset.bytes)) { "下载大小与发布附件不符" }
            file.outputStream().buffered().use { output ->
                copyAndVerifyUpdate(body.byteStream(), output, asset, request, progress)
            }
        }
    }

    private fun metadata(asset: UpdateAsset, request: UpdateRequest, batch: CacheBatch): String = metadataText(
        asset.url, request, asset.bytes, exactBytes = asset.bytes, expectedSha = asset.sha256, expectedName = asset.name, batch = batch,
    )

    private fun metadataText(
        url: HttpUrl, request: UpdateRequest, maxBytes: Long, exactBytes: Long?, expectedSha: String?, expectedName: String,
        batch: CacheBatch,
    ): String {
        val key = "$url|$maxBytes|$exactBytes|${expectedSha.orEmpty()}"
        batch.metadata[key]?.let { request.checkpoint(); return it.text }
        val cached = synchronized(cacheLock) { metadataCache[key]?.takeIf { fresh(it.at, metadataCacheTtlMs) }?.text }
        if (cached != null) {
            request.checkpoint()
            return cached
        }
        val text = read(url, request, expectedName = expectedName) { response ->
            val value = bytes(checkNotNull(response.body), maxBytes, exactBytes)
            check(expectedSha == null || sha256(value) == expectedSha) { "GitHub 发布元数据摘要不符" }
            value.toString(Charsets.UTF_8)
        }
        request.checkpoint()
        batch.metadata[key] = CachedText(text, now())
        return text
    }

    private fun bytes(body: ResponseBody, limit: Long, exact: Long? = null): ByteArray {
        check(body.contentLength() <= limit) { "GitHub 发布元数据过大" }
        val source = body.byteStream().source().buffer()
        check(!source.request(limit + 1)) { "GitHub 发布元数据过大" }
        val bytes = source.readByteArray()
        check(exact == null || bytes.size.toLong() == exact) { "GitHub 发布元数据大小不符" }
        return bytes
    }

    private fun <T> read(
        url: HttpUrl, request: UpdateRequest, githubApi: Boolean = false, large: Boolean = false,
        method: String = "GET", expectedName: String? = null, consume: (Response) -> T,
    ): T {
        var target = url
        var redirects = 0
        while (true) {
            if (large) request.checkpoint() else request.checkCheckDeadline()
            if (githubApi) {
                val retryAt = apiLimitedUntil
                if (now() < retryAt) {
                    throw UpdateFailure("GitHub API 请求已限流，请稍后重试", UpdateFailureKind.API_RATE_LIMIT, retryAt)
                }
            } else {
                val retryAt = assetLimitedUntil
                if (now() < retryAt) {
                    throw UpdateFailure("GitHub 附件请求已限流，请稍后重试", UpdateFailureKind.ASSET_RATE_LIMIT, retryAt)
                }
            }
            val builder = Request.Builder().url(target).header("User-Agent", "InterviewAssistantAndroid-Updates")
                .header("Accept-Encoding", "identity")
            if (githubApi) builder.header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            if (method == "HEAD") builder.head() else builder.get()
            val call = calls.newCall(builder.build())
            call.timeout().timeout(if (large) 15 else 25, if (large) TimeUnit.MINUTES else TimeUnit.SECONDS)
            val result = request.run(call) { response ->
                when {
                    response.code == 200 -> return@run DownloadResponse(consume(response), null)
                    response.code in listOf(301, 302, 303, 307, 308) -> {
                        val next = response.header("Location")?.let(target::resolve)
                        if (next == null || githubApi || !UpdatePolicy.trustedDownloadRedirect(target, next, expectedName)) {
                            throw UpdateFailure("GitHub 附件跳转地址不受信任")
                        }
                        DownloadResponse<T>(null, next)
                    }
                    response.code == 429 || response.code == 403 -> throw httpFailure(response, githubApi)
                    else -> throw UpdateFailure("GitHub 返回 HTTP ${response.code}，请检查发布页或稍后重试", status = response.code)
                }
            }
            val next = result.next
            if (next != null) {
                redirects += 1
                if (redirects > MAX_REDIRECTS) throw UpdateFailure("GitHub 附件跳转次数过多")
                target = next
                continue
            }
            return result.value ?: error("空的更新响应")
        }
    }

    private fun httpFailure(response: Response, githubApi: Boolean): UpdateFailure {
        val code = response.code
        if (isRateLimited(response)) {
            val retryAt = UpdatePolicy.retryAt(response.headers, now())
            if (githubApi) {
                markApiLimited(retryAt)
                return UpdateFailure("GitHub API 请求已限流，请稍后重试", UpdateFailureKind.API_RATE_LIMIT, retryAt, code)
            }
            markAssetLimited(retryAt)
            return UpdateFailure("GitHub 附件请求已限流，请稍后重试", UpdateFailureKind.ASSET_RATE_LIMIT, retryAt, code)
        }
        if (code == 403) {
            return UpdateFailure("GitHub 返回 HTTP 403，请检查发布页或稍后重试", UpdateFailureKind.FORBIDDEN, status = code)
        }
        return UpdateFailure("GitHub 返回 HTTP $code，请检查发布页或稍后重试", status = code)
    }

    private fun markApiLimited(retryAt: Long) {
        synchronized(cooldownLock) {
            if (retryAt > apiLimitedUntil) {
                apiLimitedUntil = retryAt
                cooldowns?.saveApiRetryAt(retryAt)
            }
        }
    }

    private fun markAssetLimited(retryAt: Long) {
        synchronized(cooldownLock) {
            if (retryAt > assetLimitedUntil) {
                assetLimitedUntil = retryAt
                cooldowns?.saveAssetRetryAt(retryAt)
            }
        }
    }

    private fun isRateLimited(response: Response): Boolean {
        if (response.code == 429) return true
        if (response.header("Retry-After") != null) return true
        if (response.header("X-RateLimit-Remaining")?.trim() == "0") return true
        val body = runCatching { response.peekBody(4096).string() }.getOrDefault("")
        return body.contains("rate limit", ignoreCase = true)
    }

    private fun fresh(at: Long, ttl: Long): Boolean {
        val age = now() - at
        return age in 0..ttl
    }

    private data class DownloadResponse<T>(val value: T?, val next: HttpUrl?)

    private companion object {
        const val RELEASE_CACHE_TTL_MS = 60_000L
        const val METADATA_CACHE_TTL_MS = 5 * 60_000L
        const val MAX_REDIRECTS = 4
    }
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
