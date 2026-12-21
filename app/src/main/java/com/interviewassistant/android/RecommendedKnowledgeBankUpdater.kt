package com.interviewassistant.android

import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

private const val MAX_INFO_REFS_BYTES = 256 * 1024
private const val MAX_ARCHIVE_BYTES = 16 * 1024 * 1024
private const val MAX_ARCHIVE_ENTRIES = 20_000

/**
 * Parses the Git smart HTTP v1 `info/refs?service=git-upload-pack` pkt-line advertisement and
 * returns the exact 40-character lowercase SHA of `refs/heads/main`. The parser is intentionally
 * strict: malformed lengths, truncated packets, missing/wrong service headers, duplicate main
 * refs, uppercase/invalid SHAs and trailing data are all rejected.
 */
internal object GitInfoRefsParser {
    private const val SERVICE_HEADER = "# service=git-upload-pack\n"
    private const val MAX_PKT_LINE_LENGTH = 65_520
    private val headerPattern = Regex("[0-9a-f]{4}")
    private val commitPattern = Regex("[0-9a-f]{40}")

    fun parseMainSha(body: ByteArray): String {
        val serviceHeader = SERVICE_HEADER.toByteArray(Charsets.US_ASCII)
        var offset = 0
        var state = State.SERVICE
        var mainSha: String? = null
        while (offset < body.size) {
            if (offset + 4 > body.size) {
                invalid("推荐题库最新提交响应 pkt-line 长度不完整。")
            }
            val header = String(body, offset, 4, Charsets.US_ASCII)
            if (!headerPattern.matches(header)) {
                invalid("推荐题库最新提交响应 pkt-line 长度无效。")
            }
            val length = header.toInt(16)
            offset += 4
            when (length) {
                0 -> {
                    when (state) {
                        State.SERVICE -> invalid("推荐题库最新提交响应缺少服务声明。")
                        State.SERVICE_FLUSH -> state = State.REFS
                        State.REFS -> state = State.DONE
                        State.DONE -> invalid("推荐题库最新提交响应在结束标记后包含多余数据。")
                    }
                    continue
                }
                1, 2 -> invalid("推荐题库最新提交响应包含不支持的 pkt-line 控制包。")
            }
            if (length < 4 || length > MAX_PKT_LINE_LENGTH) {
                invalid("推荐题库最新提交响应 pkt-line 长度无效。")
            }
            val payloadLength = length - 4
            if (offset + payloadLength > body.size) {
                invalid("推荐题库最新提交响应 pkt-line 数据不完整。")
            }
            val payload = body.copyOfRange(offset, offset + payloadLength)
            offset += payloadLength
            when (state) {
                State.SERVICE -> {
                    if (!payload.contentEquals(serviceHeader)) {
                        invalid("推荐题库最新提交响应服务声明无效。")
                    }
                    state = State.SERVICE_FLUSH
                }
                State.SERVICE_FLUSH -> invalid("推荐题库最新提交响应缺少服务声明结束标记。")
                State.REFS -> {
                    val ref = parseRefLine(payload)
                    if (ref.name == "refs/heads/main") {
                        if (mainSha != null) {
                            invalid("推荐题库最新提交响应包含重复的 main 引用。")
                        }
                        if (!commitPattern.matches(ref.sha)) {
                            invalid("推荐题库最新提交 SHA 无效。")
                        }
                        mainSha = ref.sha
                    }
                }
                State.DONE -> invalid("推荐题库最新提交响应在结束标记后包含多余数据。")
            }
        }
        if (state != State.DONE) {
            invalid("推荐题库最新提交响应不完整（缺少结束标记）。")
        }
        return mainSha ?: invalid("推荐题库最新提交响应缺少 refs/heads/main。")
    }

    private data class RefLine(val sha: String, val name: String)

    private fun parseRefLine(payload: ByteArray): RefLine {
        if (payload.isEmpty() || payload.last() != '\n'.code.toByte()) {
            invalid("推荐题库最新提交响应引用行格式无效。")
        }
        val lineBytes = payload.copyOfRange(0, payload.size - 1)
        if (lineBytes.any { byte ->
                val value = byte.toInt() and 0xff
                value != 0 && (value < 0x20 || value > 0x7e)
            }
        ) {
            invalid("推荐题库最新提交响应引用行包含无效字符。")
        }
        val line = String(lineBytes, Charsets.US_ASCII)
        val nul = line.indexOf('\u0000')
        val refPart = if (nul >= 0) line.substring(0, nul) else line
        if (nul >= 0 && line.indexOf('\u0000', nul + 1) >= 0) {
            invalid("推荐题库最新提交响应引用行格式无效。")
        }
        val space = refPart.indexOf(' ')
        if (space != 40) {
            invalid("推荐题库最新提交响应引用行格式无效。")
        }
        val sha = refPart.substring(0, space)
        val name = refPart.substring(space + 1)
        if (!commitPattern.matches(sha)) {
            invalid("推荐题库最新提交响应包含无效 SHA。")
        }
        if (name.isEmpty() || name.any { it == ' ' || it == '\t' || it == '\r' }) {
            invalid("推荐题库最新提交响应引用名无效。")
        }
        return RefLine(sha, name)
    }

    private enum class State {
        SERVICE,
        SERVICE_FLUSH,
        REFS,
        DONE,
    }

    private fun invalid(message: String): Nothing =
        throw IllegalArgumentException(message)
}

/**
 * Fetches the latest fixed commit and its verified snapshot for the built-in recommended question
 * bank. Production passes the dedicated [OfficialRecommendedKnowledgeHttpClient], which hard-gates
 * every request URL to the exact fixed official HTTPS endpoints before any network activity and then
 * uses the standard system network stack (system proxy/DNS, redirects disabled). The generic
 * importer's public-only DNS/proxy client remains fail-closed and separate.
 *
 * The update path deliberately avoids `api.github.com`: it resolves the latest `main` commit from
 * the official smart Git HTTP `info/refs` advertisement and downloads one fixed-commit archive from
 * `codeload.github.com`, then safely extracts only regular formal files under the fixed commit root
 * with Zip Slip and Zip Bomb protections before running [RecommendedKnowledgeSnapshotParser].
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
    private val maxArchiveBytes: Int = MAX_ARCHIVE_BYTES,
    private val maxArchiveEntries: Int = MAX_ARCHIVE_ENTRIES,
) : RecommendedKnowledgeRemoteFetcher {
    override suspend fun fetchLatestCommitSha(): String {
        coroutineContext.ensureActive()
        val result = when (
            val fetched = http.getBytes(
                url = RecommendedKnowledgeBank.INFO_REFS_URL,
                maxBytes = MAX_INFO_REFS_BYTES,
                accept = "application/x-git-upload-pack-advertisement",
            )
        ) {
            is KnowledgeHttpBytesResult.Failure ->
                throwHttpFailure(fetched.reason, fetched.httpStatus, "推荐题库最新提交")
            is KnowledgeHttpBytesResult.Success -> fetched
        }
        if (result.statusCode !in 200..299) {
            throw httpStatusFailure(result.statusCode, "推荐题库最新提交")
        }
        return try {
            GitInfoRefsParser.parseMainSha(result.bytes)
        } catch (error: IllegalArgumentException) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                error.message ?: "推荐题库最新提交响应格式无效。",
            )
        }
    }

    override suspend fun fetchSnapshot(commitSha: String): RecommendedKnowledgeSnapshot {
        val commit = commitSha.trim().lowercase(Locale.ROOT)
        if (!COMMIT_PATTERN.matches(commit)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库固定提交无效。")
        }
        coroutineContext.ensureActive()
        val archiveUrl = "${RecommendedKnowledgeBank.CODELOAD_ZIP_BASE_URL}/$commit"
        val result = when (
            val fetched = http.getBytes(
                url = archiveUrl,
                maxBytes = maxArchiveBytes,
                accept = "application/zip",
            )
        ) {
            is KnowledgeHttpBytesResult.Failure ->
                throwHttpFailure(fetched.reason, fetched.httpStatus, "推荐题库归档")
            is KnowledgeHttpBytesResult.Success -> fetched
        }
        if (result.statusCode !in 200..299) {
            throw httpStatusFailure(result.statusCode, "推荐题库归档")
        }
        val archive = result.bytes
        if (archive.isEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库归档为空。")
        }
        if (archive.size > maxArchiveBytes) {
            throw KnowledgeImportException(KnowledgeImportFailure.TOO_LARGE, "推荐题库归档超过大小限制，已中止更新。")
        }
        val files = try {
            extractArchive(commit, archive)
        } catch (error: KnowledgeImportException) {
            throw error
        } catch (_: IOException) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库归档格式无效。")
        } catch (_: IllegalArgumentException) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库归档格式无效。")
        }
        val dataCount = files.count { RecommendedKnowledgeSnapshotParser.isFormalDataPath(it.path) }
        if (dataCount > maxFiles) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.TOO_LARGE,
                "推荐题库文件数量超出限制（允许 1..$maxFiles 个正式题目文件）。",
            )
        }
        if (dataCount < 1) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "推荐题库归档缺少 data/ 正式题目文件。",
            )
        }
        return try {
            RecommendedKnowledgeSnapshotParser.parseRemoteArchive(
                commitSha = commit,
                files = files,
                maxFiles = maxFiles,
            )
        } catch (error: IllegalArgumentException) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                error.message ?: "推荐题库内容校验失败。",
            )
        }
    }

    private fun extractArchive(commit: String, archive: ByteArray): List<RecommendedArchiveFile> {
        val rootDir = "${RecommendedKnowledgeBank.REPOSITORY_NAME}-$commit"
        val rootPrefix = "$rootDir/"
        val accepted = ArrayList<RecommendedArchiveFile>()
        val seenPaths = HashSet<String>()
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(ByteArrayInputStream(archive)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                entryCount++
                if (entryCount > maxArchiveEntries) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.TOO_LARGE,
                        "推荐题库归档条目数量超过限制，已中止更新。",
                    )
                }
                val validated = validateArchivePath(entry.name, rootDir, rootPrefix)
                if (!seenPaths.add(validated.trimmedName)) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.INVALID_INPUT,
                        "推荐题库归档包含重复路径：${entry.name.take(120)}",
                    )
                }
                val isDirectory = entry.name.endsWith("/")
                if (!isDirectory && entry.method != ZipEntry.STORED && entry.method != ZipEntry.DEFLATED) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.INVALID_INPUT,
                        "推荐题库归档条目类型无效：${entry.name.take(120)}",
                    )
                }
                val declaredSize = entry.size
                if (declaredSize > maxFileBytes) {
                    throw KnowledgeImportException(
                        KnowledgeImportFailure.TOO_LARGE,
                        "推荐题库归档条目超过单文件大小限制：${validated.relativePath ?: entry.name.take(120)}",
                    )
                }
                val relative = validated.relativePath
                val acceptedPath = relative != null && (
                    relative == "LICENSE" ||
                        relative == "docs/data-format.md" ||
                        RecommendedKnowledgeSnapshotParser.isFormalDataPath(relative)
                    )
                val output = if (!isDirectory && acceptedPath) ByteArrayOutputStream() else null
                var entryBytes = 0L
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    entryBytes += count
                    if (entryBytes > maxFileBytes) {
                        throw KnowledgeImportException(
                            KnowledgeImportFailure.TOO_LARGE,
                            "推荐题库归档条目超过单文件大小限制：${relative ?: entry.name.take(120)}",
                        )
                    }
                    totalBytes += count
                    if (totalBytes > maxTotalBytes) {
                        throw KnowledgeImportException(
                            KnowledgeImportFailure.TOO_LARGE,
                            "推荐题库内容超过总大小限制，已中止更新。",
                        )
                    }
                    output?.write(buffer, 0, count)
                }
                input.closeEntry()
                if (output != null && relative != null) {
                    if (entryBytes <= 0L) {
                        throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "推荐题库文件为空：$relative")
                    }
                    accepted.add(RecommendedArchiveFile(relative, output.toByteArray()))
                }
            }
        }
        return accepted
    }

    private data class ValidatedArchivePath(
        val trimmedName: String,
        val relativePath: String?,
    )

    private fun validateArchivePath(name: String, rootDir: String, rootPrefix: String): ValidatedArchivePath {
        if (name.isEmpty() || name.length > 500) invalidArchivePath(name)
        if (name.startsWith("/") || name.contains('\\') || name.contains('\u0000')) invalidArchivePath(name)
        if (name.any { char ->
                val code = char.code
                code < 0x20 || code == 0x7f || char == ':'
            }
        ) {
            invalidArchivePath(name)
        }
        val isDirectory = name.endsWith("/")
        val trimmed = if (isDirectory) name.dropLast(1) else name
        if (trimmed.isEmpty()) invalidArchivePath(name)
        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." || it != it.trim() }) {
            invalidArchivePath(name)
        }
        if (trimmed == rootDir) {
            if (!isDirectory) invalidArchivePath(name)
            return ValidatedArchivePath(trimmed, null)
        }
        if (!trimmed.startsWith(rootPrefix)) invalidArchivePath(name)
        val relative = trimmed.removePrefix(rootPrefix)
        if (relative.isEmpty()) invalidArchivePath(name)
        return ValidatedArchivePath(trimmed, relative)
    }

    private fun invalidArchivePath(name: String): Nothing =
        throw KnowledgeImportException(
            KnowledgeImportFailure.INVALID_INPUT,
            "推荐题库归档包含无效路径：${name.take(120)}",
        )

    private fun httpStatusFailure(statusCode: Int, context: String): KnowledgeImportException {
        val friendly = when (statusCode) {
            404 -> "${context}不存在或非公开（HTTP 404）。"
            403, 429 -> "GitHub 访问受限或触发限流（HTTP $statusCode），请稍后重试。"
            else -> "${context}返回 HTTP $statusCode。"
        }
        return KnowledgeImportException(KnowledgeImportFailure.NETWORK, friendly, statusCode)
    }

    private fun throwHttpFailure(reason: KnowledgeImportFailure, httpStatus: Int?, context: String): Nothing {
        val message = when (reason) {
            KnowledgeImportFailure.TIMEOUT -> "${context}请求超时，请检查网络后重试。"
            KnowledgeImportFailure.TOO_LARGE -> "${context}内容超过大小限制。"
            KnowledgeImportFailure.INVALID_INPUT -> "${context}地址无效。"
            KnowledgeImportFailure.PROXY_UNVERIFIABLE ->
                "${context}检测到系统代理配置，无法验证实际连接目标是否为公网地址；已拒绝请求，请关闭系统代理后重试。"
            else -> "${context}网络请求失败，请检查网络连接。"
        }
        throw KnowledgeImportException(reason, message, httpStatus)
    }

    private companion object {
        val COMMIT_PATTERN = Regex("[0-9a-f]{40}")
    }
}
