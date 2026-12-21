package com.interviewassistant.android

import android.content.Context
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Built-in recommended question bank metadata. The repository identity is the stable key used to
 * remember a user's decision (seeded / already present / deleted) across restarts, upgrades and
 * snapshot version changes.
 */
internal object RecommendedKnowledgeBank {
    const val REPOSITORY_ID = "github:tokayye/interview-assistant-question-bank"
    const val REPOSITORY_NAME = "interview-assistant-question-bank"
    const val REPOSITORY_FULL_NAME = "tokayye/$REPOSITORY_NAME"
    const val REPOSITORY_URL = "https://github.com/tokayye/interview-assistant-question-bank"
    const val INFO_REFS_URL =
        "https://github.com/" + REPOSITORY_FULL_NAME + ".git/info/refs?service=git-upload-pack"
    const val CODELOAD_ZIP_BASE_URL =
        "https://codeload.github.com/" + REPOSITORY_FULL_NAME + "/zip"
    const val SNAPSHOT_COMMIT = "3fc21e533e7ce3c1e810d9f94998438e37554c00"
    const val SNAPSHOT_VERSION = "2026-12-16-544"
    const val LICENSE_NAME = "MIT"
    const val LIBRARY_ID = "kb-recommended-github-tokayye-interview-assistant-question-bank"
    const val LIBRARY_NAME = "面试题库（内置推荐）"
    const val LIBRARY_DESCRIPTION =
        "内置推荐题库（MIT 许可），来源：https://github.com/tokayye/interview-assistant-question-bank 。默认不加入本场检索。"
    const val ASSET_ROOT = "recommended_question_bank"

    fun isRecommendedRepositorySource(
        sourceType: KnowledgeSourceType,
        sourceUri: String,
        metadata: Map<String, String>,
    ): Boolean {
        val repo = metadata["repo"].orEmpty().trim().trim('/').lowercase(Locale.ROOT)
        if (repo == REPOSITORY_FULL_NAME) return true
        if (sourceType != KnowledgeSourceType.GITHUB) return false
        val uri = sourceUri.trim().lowercase(Locale.ROOT)
        return uri == REPOSITORY_URL ||
            uri.startsWith("$REPOSITORY_URL/") ||
            uri.startsWith("https://github.com/$REPOSITORY_FULL_NAME/")
    }

    fun isRecommendedRepositoryDocument(document: KnowledgeDocument): Boolean =
        isRecommendedRepositorySource(document.sourceType, document.sourceUri, document.metadata)

    fun containsRecommendedRepository(library: KnowledgeLibrary): Boolean =
        library.documents.any(::isRecommendedRepositoryDocument)

    /** True for the seeded library itself or a user library that already contains the same source. */
    fun isRecommendedLibrary(library: KnowledgeLibrary): Boolean =
        library.id == LIBRARY_ID || containsRecommendedRepository(library)
}

internal enum class RecommendedBankDecision(val wire: String) {
    SEEDED("seeded"),
    ALREADY_PRESENT("already_present"),
    DELETED("deleted");

    companion object {
        fun fromWire(value: String?): RecommendedBankDecision? =
            entries.firstOrNull { it.wire == value }
    }
}

internal data class RecommendedBankRecord(
    val repositoryId: String,
    val decision: RecommendedBankDecision,
    val libraryId: String = "",
    val snapshotCommit: String = "",
    val snapshotVersion: String = "",
    val decidedAtEpochMs: Long = 0L,
    val lastCheckedAtEpochMs: Long = 0L,
    val lastSuccessAtEpochMs: Long = 0L,
    val lastError: String = "",
)

internal data class RecommendedKnowledgeSnapshot(
    val repositoryId: String,
    val commitSha: String,
    val snapshotVersion: String,
    val licenseName: String,
    val questionCount: Int,
    val documents: List<KnowledgeDocumentDraft>,
)

/**
 * One regular file extracted from the fixed-commit official codeload ZIP archive. Unlike Git tree
 * entries the archive does not carry Git blob SHA metadata, so integrity is anchored by TLS to the
 * fixed official HTTPS endpoint, the fixed commit root directory and the strict archive extraction
 * limits before [RecommendedKnowledgeSnapshotParser.parseRemoteArchive] validates the content
 * contract and UTF-8.
 */
internal class RecommendedArchiveFile(
    val path: String,
    val bytes: ByteArray,
)

internal fun interface RecommendedKnowledgeSeedProvider {
    fun load(): Result<RecommendedKnowledgeSnapshot>
}

/**
 * Reads the bundled snapshot from Android assets (or an injected reader in tests). The parsed
 * snapshot is cached in memory; loading never performs any network access.
 */
internal class AssetRecommendedKnowledgeSeedProvider(
    private val readAsset: (String) -> String,
) : RecommendedKnowledgeSeedProvider {
    private val cache = AtomicReference<Result<RecommendedKnowledgeSnapshot>?>(null)

    override fun load(): Result<RecommendedKnowledgeSnapshot> {
        cache.get()?.let { return it }
        val loaded = runCatching { RecommendedKnowledgeSnapshotParser.parse(readAsset) }
        cache.compareAndSet(null, loaded)
        return cache.get() ?: loaded
    }

    companion object {
        fun fromContext(context: Context): AssetRecommendedKnowledgeSeedProvider =
            AssetRecommendedKnowledgeSeedProvider { path ->
                context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
    }
}

internal object RecommendedKnowledgeSnapshotParser {
    private val sha256Pattern = Regex("[0-9a-f]{64}")
    private val commitPattern = Regex("[0-9a-f]{40}")
    private val bankIdPattern = Regex("[a-z0-9][a-z0-9-]{0,63}")

    fun parse(
        readAsset: (String) -> String,
        expectedCommitSha: String? = null,
        bundled: Boolean = true,
    ): RecommendedKnowledgeSnapshot {
        val root = RecommendedKnowledgeBank.ASSET_ROOT
        val manifestRaw = readAsset("$root/SOURCE.json").removePrefix("\uFEFF").trim()
        require(manifestRaw.isNotBlank()) { "推荐题库清单为空" }
        val manifest = JSONObject(manifestRaw)
        require(manifest.optInt("schemaVersion", -1) == 1) { "推荐题库清单版本不受支持" }
        require(manifest.optString("repositoryId").trim() == RecommendedKnowledgeBank.REPOSITORY_ID) {
            "推荐题库仓库标识不匹配"
        }
        require(manifest.optString("repository").trim().equals(RecommendedKnowledgeBank.REPOSITORY_FULL_NAME, ignoreCase = true)) {
            "推荐题库仓库名称不匹配"
        }
        require(manifest.optString("repositoryUrl").trim() == RecommendedKnowledgeBank.REPOSITORY_URL) {
            "推荐题库仓库地址不匹配"
        }
        val commitSha = manifest.optString("commitSha").trim().lowercase(Locale.ROOT)
        require(commitPattern.matches(commitSha)) { "推荐题库来源提交无效" }
        val expectedCommit = (expectedCommitSha ?: RecommendedKnowledgeBank.SNAPSHOT_COMMIT)
            .trim().lowercase(Locale.ROOT)
        require(commitPattern.matches(expectedCommit)) { "推荐题库来源提交无效" }
        require(commitSha == expectedCommit) { "推荐题库来源提交与版本不一致" }
        require(manifest.optString("license").trim().equals(RecommendedKnowledgeBank.LICENSE_NAME, ignoreCase = true)) {
            "推荐题库必须为 MIT 许可"
        }
        require(manifest.optString("licenseFile").trim() == "LICENSE") { "推荐题库许可文件无效" }
        val licenseText = readAsset("$root/LICENSE").removePrefix("\uFEFF")
        require(
            licenseText.contains("MIT License") &&
                licenseText.contains("Permission is hereby granted, free of charge") &&
                licenseText.contains("THE SOFTWARE IS PROVIDED \"AS IS\""),
        ) { "推荐题库 MIT 许可文件不完整" }
        val snapshotVersion = manifest.optString("snapshotVersion").trim()
        require(snapshotVersion.isNotBlank() && snapshotVersion.length <= 80) { "推荐题库快照版本无效" }
        val expectedTotal = manifest.optInt("questionCount", -1)
        require(expectedTotal > 0) { "推荐题库总题量无效" }
        val dataFiles = manifest.optJSONArray("dataFiles")
            ?: throw IllegalArgumentException("推荐题库清单缺少 dataFiles")
        require(dataFiles.length() in 1..KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
            "推荐题库文件数量超出限制"
        }
        val seenPaths = HashSet<String>()
        val seenBankIds = HashSet<String>()
        val drafts = ArrayList<KnowledgeDocumentDraft>(dataFiles.length())
        var totalQuestions = 0
        for (index in 0 until dataFiles.length()) {
            val item = dataFiles.optJSONObject(index)
                ?: throw IllegalArgumentException("推荐题库清单第 ${index + 1} 项格式无效")
            val path = item.optString("path").trim()
            require(isFormalDataPath(path)) { "推荐题库仅允许 data/ 正式题目文件：$path" }
            require(seenPaths.add(path)) { "推荐题库存在重复文件：$path" }
            val bankId = item.optString("bankId").trim()
            require(bankIdPattern.matches(bankId)) { "推荐题库 bankId 无效：$bankId" }
            require(bankId != "example-zh-cn" && bankId != "example") { "推荐题库不得包含格式示例" }
            require(path == "data/$bankId.json") { "推荐题库文件名与 bankId 不一致：$path" }
            require(seenBankIds.add(bankId)) { "推荐题库存在重复 bankId：$bankId" }
            val version = item.optInt("version", -1)
            require(version > 0) { "推荐题库版本号无效：$path" }
            val questionCount = item.optInt("questionCount", -1)
            require(questionCount > 0) { "推荐题库题量无效：$path" }
            val expectedSha = item.optString("sha256").trim().lowercase(Locale.ROOT)
            require(sha256Pattern.matches(expectedSha)) { "推荐题库文件哈希无效：$path" }
            val rawAsset = readAsset("$root/$path")
            // Hash over LF-normalized UTF-8 text without BOM so verification is independent of
            // git core.autocrlf / checkout line endings on Windows, Linux and CI.
            val raw = rawAsset.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            val actualSha = sha256Hex(raw.toByteArray(Charsets.UTF_8))
            require(actualSha == expectedSha) { "推荐题库文件校验失败：$path" }
            val parsed = try {
                KnowledgeDocumentParser.parseJson("$bankId.json", raw)
            } catch (error: KnowledgeImportException) {
                throw IllegalArgumentException("推荐题库文件解析失败：$path（${error.message}）")
            }
            require(parsed.metadata["format"] == "question-bank-json") { "推荐题库格式无效：$path" }
            require(parsed.metadata["bankId"] == bankId) { "推荐题库 bankId 不匹配：$path" }
            require(parsed.metadata["version"] == version.toString()) { "推荐题库版本不匹配：$path" }
            require(parsed.metadata["questionCount"] == questionCount.toString()) { "推荐题库题量不匹配：$path" }
            val repoAttribution =
                "GitHub ${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}@${commitSha.take(12)} · $path · 许可：${RecommendedKnowledgeBank.LICENSE_NAME}"
            val sections = parsed.sections.map { section ->
                section.copy(
                    attribution = if (section.attribution.isBlank()) {
                        repoAttribution
                    } else {
                        "${section.attribution.take(260)} · $repoAttribution"
                    }.take(400),
                )
            }
            val metadata = LinkedHashMap<String, String>().apply {
                putAll(parsed.metadata)
                put("repo", RecommendedKnowledgeBank.REPOSITORY_FULL_NAME)
                put("branch", "main")
                put("commitSha", commitSha)
                put("path", path)
                put("license", RecommendedKnowledgeBank.LICENSE_NAME)
                put("licenseUrl", "https://github.com/${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}/blob/$commitSha/LICENSE")
                put("recommendedRepositoryId", RecommendedKnowledgeBank.REPOSITORY_ID)
                put("snapshotVersion", snapshotVersion)
                put("bundled", if (bundled) "true" else "false")
            }
            drafts.add(
                KnowledgeDocumentDraft(
                    title = parsed.suggestedTitle.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
                    sourceType = KnowledgeSourceType.GITHUB,
                    sourceUri = "https://github.com/${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}/blob/$commitSha/$path",
                    sourcePath = path,
                    sections = sections,
                    metadata = metadata,
                    license = RecommendedKnowledgeBank.LICENSE_NAME,
                    contentHash = contentHashForSections(sections),
                    originalChars = parsed.originalChars,
                ),
            )
            totalQuestions += questionCount
        }
        require(totalQuestions == expectedTotal) {
            "推荐题库总题量不匹配：清单 $expectedTotal，实际 $totalQuestions"
        }
        return RecommendedKnowledgeSnapshot(
            repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID,
            commitSha = commitSha,
            snapshotVersion = snapshotVersion,
            licenseName = RecommendedKnowledgeBank.LICENSE_NAME,
            questionCount = totalQuestions,
            documents = drafts,
        )
    }

    fun isFormalDataPath(path: String): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        if (!lower.startsWith("data/") || !lower.endsWith(".json")) return false
        val fileName = lower.removePrefix("data/")
        if (fileName.contains('/') || fileName.contains("..")) return false
        if (fileName == "example.json" || fileName == "example-zh-cn.json") return false
        return Regex("[a-z0-9][a-z0-9-]{0,63}\\.json").matches(fileName)
    }

    /**
     * Parses a snapshot extracted from the fixed-commit official codeload ZIP archive. Archive
     * path safety and decompression limits are enforced by the fetcher; this parser enforces the
     * formal-file allowlist, required files, strict UTF-8 decoding, MIT license, data format and
     * dedup contract, producing the snapshot shape and metadata (commit SHA, document IDs,
     * attribution and source metadata) expected by the recommended-bank controller.
     */
    fun parseRemoteArchive(
        commitSha: String,
        files: List<RecommendedArchiveFile>,
        maxFiles: Int = KnowledgeTextLimits.MAX_IMPORT_FILES_GITHUB,
    ): RecommendedKnowledgeSnapshot {
        val commit = commitSha.trim().lowercase(Locale.ROOT)
        require(commitPattern.matches(commit)) { "推荐题库来源提交无效" }
        require(maxFiles in 1..KnowledgeTextLimits.MAX_DOCUMENTS_PER_LIBRARY) {
            "推荐题库文件数量限制无效"
        }
        val byPath = HashMap<String, RecommendedArchiveFile>()
        for (file in files) {
            val path = file.path
            require(path.isNotBlank() && path.length <= 500) { "推荐题库文件路径无效" }
            require(path == path.trim() && !path.contains('\\') && !path.contains("..")) {
                "推荐题库文件路径无效：$path"
            }
            require(path == "LICENSE" || path == "docs/data-format.md" || isFormalDataPath(path)) {
                "推荐题库包含不允许的文件：$path"
            }
            require(path !in byPath) { "推荐题库文件树存在重复路径：$path" }
            byPath[path] = file
        }
        val licenseFile = byPath["LICENSE"]
            ?: throw IllegalArgumentException("推荐题库固定提交缺少 MIT LICENSE")
        val formatDocFile = byPath["docs/data-format.md"]
            ?: throw IllegalArgumentException("推荐题库固定提交缺少 docs/data-format.md")
        val dataFiles = byPath.values.filter { isFormalDataPath(it.path) }.sortedBy { it.path }
        require(dataFiles.isNotEmpty()) { "推荐题库固定提交缺少 data/ 正式题目文件" }
        require(dataFiles.size <= maxFiles) {
            "推荐题库文件数量超出限制（允许 1..$maxFiles 个正式题目文件）"
        }
        val remoteTexts = LinkedHashMap<String, String>()
        for (file in listOf(licenseFile, formatDocFile) + dataFiles) {
            require(file.bytes.isNotEmpty()) { "推荐题库文件为空：${file.path}" }
            require(file.bytes.size <= KnowledgeTextLimits.MAX_GITHUB_FILE_BYTES) {
                "推荐题库文件超过大小限制：${file.path}"
            }
            remoteTexts[file.path] = decodeUtf8Strict(file.bytes, file.path)
        }
        return buildRemoteSnapshot(commit, remoteTexts)
    }

    private fun buildRemoteSnapshot(
        commit: String,
        texts: Map<String, String>,
    ): RecommendedKnowledgeSnapshot {
        val licenseText = texts.getValue("LICENSE").removePrefix("\uFEFF")
        require(
            licenseText.contains("MIT License") &&
                licenseText.contains("Permission is hereby granted, free of charge") &&
                licenseText.contains("THE SOFTWARE IS PROVIDED \"AS IS\""),
        ) { "推荐题库 MIT 许可文件不完整" }
        val formatDoc = texts.getValue("docs/data-format.md").removePrefix("\uFEFF")
        require(formatDoc.isNotBlank() && formatDoc.contains("schemaVersion") && formatDoc.contains("bankId")) {
            "推荐题库数据格式文档无效"
        }
        val snapshotVersion = "git-${commit.take(12)}"
        val dataPaths = texts.keys.filter { isFormalDataPath(it) }.sorted()
        val seenBankIds = HashSet<String>()
        val drafts = ArrayList<KnowledgeDocumentDraft>(dataPaths.size)
        var totalQuestions = 0
        for (path in dataPaths) {
            val fileName = path.removePrefix("data/")
            val bankId = fileName.removeSuffix(".json")
            require(bankIdPattern.matches(bankId)) { "推荐题库 bankId 无效：$bankId" }
            require(bankId != "example-zh-cn" && bankId != "example") { "推荐题库不得包含格式示例" }
            require(seenBankIds.add(bankId)) { "推荐题库存在重复 bankId：$bankId" }
            val raw = texts.getValue(path).removePrefix("\uFEFF")
            val root = try {
                JSONObject(raw)
            } catch (error: Exception) {
                throw IllegalArgumentException("推荐题库文件解析失败：$path（JSON 格式无效）")
            }
            val schemaVersion = root.opt("schemaVersion")
            require(schemaVersion is Int && schemaVersion == 1) {
                "推荐题库文件 schemaVersion 无效：$path"
            }
            val declaredBankId = root.optString("bankId").trim()
            require(declaredBankId == bankId) { "推荐题库 bankId 不匹配：$path" }
            val version = root.opt("version")
            require(version is Int && version > 0) { "推荐题库版本号无效：$path" }
            val language = root.optString("language").trim()
            require(language == "zh-CN" || language == "en") { "推荐题库语言无效：$path" }
            val rawQuestions = root.optJSONArray("questions")
                ?: throw IllegalArgumentException("推荐题库文件缺少题目数组：$path")
            require(rawQuestions.length() > 0) { "推荐题库题量无效：$path" }
            val questionCount = rawQuestions.length()
            if (root.has("questionCount")) {
                val declaredCount = root.opt("questionCount")
                require(declaredCount is Int && declaredCount == questionCount) {
                    "推荐题库题量与声明不一致：$path"
                }
            }
            val parsed = try {
                KnowledgeDocumentParser.parseJson("$bankId.json", raw)
            } catch (error: KnowledgeImportException) {
                throw IllegalArgumentException("推荐题库文件解析失败：$path（${error.message}）")
            }
            require(parsed.metadata["format"] == "question-bank-json") { "推荐题库格式无效：$path" }
            require(parsed.metadata["schemaVersion"] == "1") { "推荐题库 schemaVersion 不匹配：$path" }
            require(parsed.metadata["bankId"] == bankId) { "推荐题库 bankId 不匹配：$path" }
            require(parsed.metadata["language"] == language) { "推荐题库语言不匹配：$path" }
            require(parsed.metadata["version"] == version.toString()) { "推荐题库版本不匹配：$path" }
            require(parsed.metadata["questionCount"] == questionCount.toString()) { "推荐题库题量不匹配：$path" }
            val repoAttribution =
                "GitHub ${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}@${commit.take(12)} · $path · 许可：${RecommendedKnowledgeBank.LICENSE_NAME}"
            val sections = parsed.sections.map { section ->
                section.copy(
                    attribution = if (section.attribution.isBlank()) {
                        repoAttribution
                    } else {
                        "${section.attribution.take(260)} · $repoAttribution"
                    }.take(400),
                )
            }
            val metadata = LinkedHashMap<String, String>().apply {
                putAll(parsed.metadata)
                put("repo", RecommendedKnowledgeBank.REPOSITORY_FULL_NAME)
                put("branch", "main")
                put("commitSha", commit)
                put("path", path)
                put("license", RecommendedKnowledgeBank.LICENSE_NAME)
                put("licenseUrl", "https://github.com/${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}/blob/$commit/LICENSE")
                put("recommendedRepositoryId", RecommendedKnowledgeBank.REPOSITORY_ID)
                put("snapshotVersion", snapshotVersion)
                put("bundled", "false")
            }
            drafts.add(
                KnowledgeDocumentDraft(
                    title = parsed.suggestedTitle.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
                    sourceType = KnowledgeSourceType.GITHUB,
                    sourceUri = "https://github.com/${RecommendedKnowledgeBank.REPOSITORY_FULL_NAME}/blob/$commit/$path",
                    sourcePath = path,
                    sections = sections,
                    metadata = metadata,
                    license = RecommendedKnowledgeBank.LICENSE_NAME,
                    contentHash = contentHashForSections(sections),
                    originalChars = parsed.originalChars,
                ),
            )
            totalQuestions += questionCount
        }
        return RecommendedKnowledgeSnapshot(
            repositoryId = RecommendedKnowledgeBank.REPOSITORY_ID,
            commitSha = commit,
            snapshotVersion = snapshotVersion,
            licenseName = RecommendedKnowledgeBank.LICENSE_NAME,
            questionCount = totalQuestions,
            documents = drafts,
        )
    }

    private fun decodeUtf8Strict(bytes: ByteArray, path: String): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("推荐题库文件不是有效 UTF-8：$path")
        }
    }

    private fun contentHashForSections(sections: List<KnowledgeSection>): String {
        val text = sections.joinToString("\n\n") { section ->
            listOf(section.heading, section.text).filter(String::isNotBlank).joinToString("\n")
        }
        return KnowledgeHashing.sha256(KnowledgeHashing.normalizeForHash(text))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }
}
