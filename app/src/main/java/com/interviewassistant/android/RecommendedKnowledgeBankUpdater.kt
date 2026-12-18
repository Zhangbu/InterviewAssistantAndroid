package com.interviewassistant.android

import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Fetches the latest fixed commit and its verified snapshot for the built-in recommended question
 * bank. All network access goes through the same public-only [KnowledgeHttpClient] used by the
 * regular importer (public DNS/IP allowlist, direct-only proxy policy, bounded size/timeouts).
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
        val treeJson = fetchJson("$apiBase/git/trees/$commit?recursive=1", "推荐题库文件树")
        if (treeJson.optBoolean("truncated", false)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树不完整，已中止更新。")
        }
        val tree = treeJson.optJSONArray("tree")
            ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件树响应格式无效。")
        if (tree.length() > MAX_TREE_ENTRIES) {
            throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件树超过限制，已中止更新。")
        }
        val blobSizes = HashMap<String, Long?>()
        for (index in 0 until tree.length()) {
            val item = tree.optJSONObject(index) ?: continue
            if (item.optString("type") != "blob") continue
            val path = item.optString("path").trim()
            if (path.isBlank()) continue
            blobSizes[path] = if (item.has("size")) item.optLong("size").takeIf { it > 0 } else null
        }
        if (!blobSizes.containsKey("SOURCE.json") || !blobSizes.containsKey("LICENSE")) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "推荐题库固定提交缺少 SOURCE.json 或 MIT LICENSE，已中止更新。",
            )
        }
        val sourceRaw = fetchRawText("SOURCE.json", commit, maxFileBytes)
        val licenseRaw = fetchRawText("LICENSE", commit, maxFileBytes)
        val manifest = try {
            JSONObject(sourceRaw.removePrefix("\uFEFF").trim())
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库清单格式无效。")
        }
        val dataFiles: JSONArray = manifest.optJSONArray("dataFiles")
            ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库清单缺少 dataFiles。")
        if (dataFiles.length() !in 1..maxFiles) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.TOO_LARGE,
                "推荐题库文件数量超出限制（最多 $maxFiles 个）。",
            )
        }
        val paths = ArrayList<String>(dataFiles.length())
        val seen = HashSet<String>()
        for (index in 0 until dataFiles.length()) {
            val item = dataFiles.optJSONObject(index)
                ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库清单第 ${index + 1} 项格式无效。")
            val path = item.optString("path").trim()
            if (!RecommendedKnowledgeSnapshotParser.isFormalDataPath(path)) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库仅允许 data/ 正式题目文件：$path")
            }
            if (!seen.add(path)) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库清单存在重复文件：$path")
            }
            if (!blobSizes.containsKey(path)) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库固定提交缺少清单文件：$path")
            }
            val declaredSize = blobSizes[path]
            if (declaredSize != null && declaredSize > maxFileBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库文件超过大小限制：$path")
            }
            paths.add(path)
        }
        val assets = HashMap<String, String>()
        val root = RecommendedKnowledgeBank.ASSET_ROOT
        assets["$root/SOURCE.json"] = sourceRaw
        assets["$root/LICENSE"] = licenseRaw
        var totalBytes = sourceRaw.toByteArray(Charsets.UTF_8).size +
            licenseRaw.toByteArray(Charsets.UTF_8).size
        for (path in paths) {
            coroutineContext.ensureActive()
            val raw = fetchRawText(path, commit, maxFileBytes)
            val size = raw.toByteArray(Charsets.UTF_8).size
            if (totalBytes + size > maxTotalBytes) {
                throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库内容超过总大小限制，已中止更新。")
            }
            totalBytes += size
            assets["$root/$path"] = raw
        }
        return try {
            RecommendedKnowledgeSnapshotParser.parse(
                readAsset = { path ->
                    assets[path] ?: throw IllegalArgumentException("缺少推荐题库文件：$path")
                },
                expectedCommitSha = commit,
                bundled = false,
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
