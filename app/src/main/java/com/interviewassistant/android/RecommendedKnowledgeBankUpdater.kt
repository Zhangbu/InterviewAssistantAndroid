package com.interviewassistant.android

import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Fetches the latest fixed commit and its verified snapshot for the built-in recommended question
 * bank. Production passes the dedicated [OfficialRecommendedKnowledgeHttpClient], which hard-gates
 * every request URL to the exact fixed official HTTPS endpoints before any network activity and then
 * uses the standard system network stack (system proxy/DNS, redirects disabled). The generic
 * importer's public-only DNS/proxy client remains fail-closed and separate.
 */
internal interface RecommendedKnowledgeRemoteFetcher {
    suspend fun fetchLatestCommitSha(): String
    suspend fun fetchSnapshot(commitSha: String): RecommendedKnowledgeSnapshot
}

internal class GitHubRecommendedKnowledgeRemoteFetcher(
    private val http: KnowledgeHttpClient,
    private val maxFiles: Int = KnowledgeTextLimits.MAX_IMPORT_FILES_GITHUB,
    private val maxFileBytes: Int = KnowledgeTextLimits.MAX_GITHUB_FILE_BYTES,
    private val maxTotalBytes: Int = KnowledgeTextLimits.MAX_GITHUB_TOTAL_BYTES,
) : RecommendedKnowledgeRemoteFetcher {
    private val repo = RecommendedKnowledgeBank.REPOSITORY_FULL_NAME
    private val apiBase = "https://api.github.com/repos/$repo"
    private val rawBase = "https://raw.githubusercontent.com/$repo"

    override suspend fun fetchLatestCommitSha(): String {
        coroutineContext.ensureActive()
        val commitJson = fetchJson("$apiBase/commits/main", "推荐题库最新提交")
        val sha = commitJson.optString("sha").trim().lowercase(Locale.ROOT)
        if (!COMMIT_PATTERN.matches(sha)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库最新提交 SHA 无效。")
        }
        return sha
    }

    override suspend fun fetchSnapshot(commitSha: String): RecommendedKnowledgeSnapshot {
        val commit = commitSha.trim().lowercase(Locale.ROOT)
        if (!COMMIT_PATTERN.matches(commit)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库固定提交无效。")
        }
        coroutineContext.ensureActive()
        // Bind the requested commit to its exact tree first; a commit response for any other SHA
        // (or a mutable branch) is rejected instead of being trusted by name.
        val commitJson = fetchJson("$apiBase/commits/$commit", "推荐题库固定提交")
        val resolvedCommit = commitJson.optString("sha").trim().lowercase(Locale.ROOT)
        if (resolvedCommit != commit) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库提交 SHA 与固定版本不一致。")
        }
        val expectedTreeSha = commitJson.optJSONObject("commit")
            ?.optJSONObject("tree")
            ?.optString("sha")
            ?.trim()
            ?.lowercase(Locale.ROOT)
            .orEmpty()
        if (!COMMIT_PATTERN.matches(expectedTreeSha)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库提交缺少有效文件树 SHA。")
        }
        coroutineContext.ensureActive()
        val treeJson = fetchJson("$apiBase/git/trees/$expectedTreeSha?recursive=1", "推荐题库文件树")
        val resolvedTreeSha = treeJson.optString("sha").trim().lowercase(Locale.ROOT)
        if (resolvedTreeSha != expectedTreeSha) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树 SHA 与固定提交不一致。")
        }
        if (treeJson.optBoolean("truncated", false)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树不完整，已中止更新。")
        }
        val tree = treeJson.optJSONArray("tree")
            ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树响应格式无效。")
        if (tree.length() > MAX_TREE_ENTRIES) {
            throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件树超过限制，已中止更新。")
        }
        data class TreeEntry(
            val path: String,
            val mode: String,
            val type: String,
            val sha: String,
            val size: Long?,
        )
        val entriesByPath = HashMap<String, TreeEntry>()
        for (index in 0 until tree.length()) {
            val item = tree.optJSONObject(index) ?: continue
            val path = item.optString("path").trim()
            if (path.isBlank()) continue
            if (path != item.optString("path") || path.startsWith("/") || path.contains('\\') || path.contains("..")) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树包含无效路径。")
            }
            if (entriesByPath.containsKey(path)) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树包含重复路径：$path")
            }
            val type = item.optString("type").trim()
            val mode = item.optString("mode").trim()
            val blobSha = item.optString("sha").trim().lowercase(Locale.ROOT)
            val size = if (item.has("size") && !item.isNull("size")) {
                val raw = item.opt("size")
                if (raw !is Number) {
                    throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树大小字段无效：$path")
                }
                raw.toLong().also { if (it < 0L) throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树大小字段无效：$path") }
            } else {
                null
            }
            entriesByPath[path] = TreeEntry(path, mode, type, blobSha, size)
        }
        val requiredPaths = listOf("LICENSE", "docs/data-format.md")
        for (requiredPath in requiredPaths) {
            val entry = entriesByPath[requiredPath]
                ?: throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "推荐题库固定提交缺少 $requiredPath，已中止更新。",
                )
            if (entry.type != "blob" || entry.mode != "100644" || !COMMIT_PATTERN.matches(entry.sha)) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "推荐题库固定提交的 $requiredPath 类型或哈希无效。",
                )
            }
            if (entry.size != null && entry.size > maxFileBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件超过大小限制：$requiredPath")
            }
        }
        // Formal question banks are discovered strictly from regular data/*.json blobs in the
        // verified tree; inbox/docs/example/other paths can never be imported.
        val dataPaths = entriesByPath.values
            .filter { RecommendedKnowledgeSnapshotParser.isFormalDataPath(it.path) }
            .sortedBy { it.path }
        if (dataPaths.isEmpty() || dataPaths.size > maxFiles) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.TOO_LARGE,
                "推荐题库文件数量无效（允许 1..$maxFiles 个正式题目文件）。",
            )
        }
        var declaredTotal = 0L
        for (entry in dataPaths) {
            if (entry.type != "blob" || entry.mode != "100644" || !COMMIT_PATTERN.matches(entry.sha)) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "推荐题库文件类型或哈希无效：${entry.path}",
                )
            }
            if (entry.size == null || entry.size <= 0L) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.INVALID_INPUT,
                    "推荐题库文件缺少有效大小：${entry.path}",
                )
            }
            if (entry.size > maxFileBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件超过大小限制：${entry.path}")
            }
            declaredTotal += entry.size
            if (declaredTotal > maxTotalBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库内容超过总大小限制，已中止更新。")
            }
        }
        val blobs = ArrayList<RecommendedGitBlob>(dataPaths.size + 2)
        var fetchedTotal = 0L
        for (entry in (requiredPaths.map { entriesByPath.getValue(it) }) + dataPaths) {
            coroutineContext.ensureActive()
            val raw = fetchRawText(entry.path, commit, maxFileBytes)
            val actualBytes = raw.toByteArray(Charsets.UTF_8).size.toLong()
            if (actualBytes > maxFileBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件超过大小限制：${entry.path}")
            }
            if (entry.size != null && actualBytes != entry.size) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件大小与文件树不一致：${entry.path}")
            }
            fetchedTotal += actualBytes
            if (fetchedTotal > maxTotalBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库内容超过总大小限制，已中止更新。")
            }
            blobs.add(
                RecommendedGitBlob(
                    path = entry.path,
                    mode = entry.mode,
                    type = entry.type,
                    blobSha = entry.sha,
                    size = entry.size,
                    raw = raw,
                ),
            )
        }
        return try {
            RecommendedKnowledgeSnapshotParser.parseRemoteGitTree(
                commitSha = commit,
                treeSha = expectedTreeSha,
                blobs = blobs,
            )
        } catch (error: IllegalArgumentException) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                error.message ?: "推荐题库内容校验失败。",
            )
        }
    }

    private suspend fun fetchRawText(path: String, commit: String, maxBytes: Int): String {
        val encoded = path.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
        val url = "$rawBase/$commit/$encoded"
        val result = http.get(url, maxBytes = maxBytes)
        when (result) {
            is KnowledgeHttpResult.Failure -> throwHttpFailure(result, "推荐题库原始文件")
            is KnowledgeHttpResult.Success -> {
                if (result.statusCode !in 200..299) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.NETWORK,
                        "推荐题库原始文件返回 HTTP ${result.statusCode}（${path.take(120)}）。",
                        result.statusCode,
                    )
                }
                return result.body
            }
        }
    }

    private suspend fun fetchJson(url: String, context: String): JSONObject {
        val result = when (val fetched = http.get(url, maxBytes = 4 * 1024 * 1024, accept = "application/vnd.github+json")) {
            is KnowledgeHttpResult.Failure -> throwHttpFailure(fetched, context)
            is KnowledgeHttpResult.Success -> fetched
        }
        if (result.statusCode !in 200..299) {
            val friendly = when (result.statusCode) {
                404 -> "${context}不存在或非公开（HTTP 404）。"
                403, 429 -> "GitHub 公共接口访问受限或触发限流（HTTP ${result.statusCode}），请稍后重试。"
                else -> "${context}返回 HTTP ${result.statusCode}。"
            }
            throw KnowledgeImportException(KnowledgeImportFailure.NETWORK, friendly, result.statusCode)
        }
        return try {
            JSONObject(result.body)
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "${context}响应格式无效。")
        }
    }

    private fun throwHttpFailure(result: KnowledgeHttpResult.Failure, context: String): Nothing {
        val message = when (result.reason) {
            KnowledgeImportFailure.TIMEOUT -> "${context}请求超时，请检查网络后重试。"
            KnowledgeImportFailure.TOO_LARGE -> "${context}内容超过大小限制。"
            KnowledgeImportFailure.INVALID_INPUT -> "${context}地址无效。"
            KnowledgeImportFailure.PROXY_UNVERIFIABLE ->
                "${context}检测到系统代理配置，无法验证实际连接目标是否为公网地址；已拒绝请求，请关闭系统代理后重试。"
            else -> "${context}网络请求失败，请检查网络连接。"
        }
        throw KnowledgeImportException(result.reason, message, result.httpStatus)
    }

    private companion object {
        const val MAX_TREE_ENTRIES = 20_000
        val COMMIT_PATTERN = Regex("[0-9a-f]{40}")
    }
}
