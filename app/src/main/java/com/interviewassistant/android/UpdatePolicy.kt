package com.interviewassistant.android

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.ByteArrayInputStream
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

internal data class UpdateAsset(val id: Long, val name: String, val bytes: Long, val sha256: String?, val url: HttpUrl)
internal data class UpdateRelease(
    val id: Long, val tag: String, val prerelease: Boolean, val notes: String, val assets: List<UpdateAsset>,
    val title: String = "", val publishedAt: String = "",
) {
    val version get() = tag.removePrefix("v")
    val page get() = "https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/$tag"
    val standardName get() = "InterviewAssistantAndroid-$version.apk"
    val fullName get() = "InterviewAssistantAndroid-$version-offline.apk"
    fun asset(name: String) = assets.singleOrNull { it.name == name }
}

internal data class UpdateOffer(val release: UpdateRelease, val versionCode: Long?, val packages: List<UpdateAsset>)

internal data class UpdateApkIdentity(
    val packageName: String, val versionCode: Long, val versionName: String?,
    val signers: Set<String>, val history: List<String> = emptyList(),
)

internal data class StableBuildInfo(
    val tag: String, val version: String, val versionCode: Long,
    val apkName: String, val apkSha256: String,
)

internal data class OfficialBuildInfo(
    val tag: String, val version: String, val versionCode: Long, val prerelease: Boolean,
    val apkName: String, val apkSha256: String,
)

internal data class AtomReleaseEntry(
    val tag: String, val title: String, val publishedAt: String, val notes: String,
)

internal object UpdatePolicy {
    const val REPOSITORY = "tokayye/InterviewAssistantAndroid"
    private const val REPOSITORY_ID = "1483237835"
    const val PACKAGE_NAME = "com.interviewassistant.android"
    const val RELEASES_PAGE = "https://github.com/$REPOSITORY/releases"
    const val MAX_APK_BYTES = 1024L * 1024 * 1024
    const val MAX_METADATA_BYTES = 32L * 1024
    const val MAX_ATOM_BYTES = 512L * 1024
    const val DEFAULT_RATE_LIMIT_BACKOFF_MS = 60_000L
    const val MAX_RATE_LIMIT_BACKOFF_MS = 24L * 60 * 60 * 1000
    const val FALLBACK_RELEASE_ID_BASE = 8_000_000_000_000L
    private val versionPattern = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?")
    private val positiveCode = Regex("[1-9][0-9]{0,18}")
    private val hex = Regex("[0-9a-fA-F]{64}")
    private val sumLine = Regex("([0-9a-fA-F]{64}) [ *]([A-Za-z0-9._-]+)")
    private val assetUuid = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
    private const val ATOM_NAMESPACE = "http://www.w3.org/2005/Atom"
    private const val MAX_ATOM_ENTRIES = 100
    private const val MAX_ATOM_NOTES_CHARS = 4_000

    private data class Version(val numbers: List<Int>, val prerelease: List<String>) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            numbers.zip(other.numbers).forEach { (a, b) -> if (a != b) return a.compareTo(b) }
            if (prerelease.isEmpty() != other.prerelease.isEmpty()) return prerelease.isEmpty().compareTo(other.prerelease.isEmpty())
            prerelease.zip(other.prerelease).forEach { (a, b) ->
                if (a != b) {
                    val aNumeric = a.all { it in '0'..'9' }
                    val bNumeric = b.all { it in '0'..'9' }
                    return when {
                        aNumeric && bNumeric -> a.length.compareTo(b.length).takeIf { it != 0 } ?: a.compareTo(b)
                        aNumeric != bNumeric -> bNumeric.compareTo(aNumeric)
                        else -> a.compareTo(b)
                    }
                }
            }
            return prerelease.size.compareTo(other.prerelease.size)
        }
    }

    private fun version(value: String): Version? {
        if (value.length > 80) return null
        val match = versionPattern.matchEntire(value) ?: return null
        val ids = match.groupValues[4].takeIf { it.isNotEmpty() }?.split('.').orEmpty()
        if (ids.any { it.length > 1 && it.startsWith('0') && it.all(Char::isDigit) }) return null
        return Version((1..3).map { match.groupValues[it].toInt() }, ids)
    }

    fun isNewer(candidate: String, installed: String): Boolean {
        val current = version(installed) ?: return false
        return version(candidate)?.let { it > current } == true
    }

    fun releases(json: String, includeTests: Boolean): List<UpdateRelease> {
        val list = JSONArray(json)
        return (0 until list.length()).mapNotNull { index ->
            val entry = list.getJSONObject(index)
            val tag = entry.getString("tag_name")
            val id = entry.getLong("id")
            val prerelease = entry.getBoolean("prerelease")
            val parsed = version(tag.removePrefix("v"))
            if (entry.getBoolean("draft") || (!includeTests && prerelease) || id <= 0 || !tag.startsWith('v') ||
                parsed == null || (parsed.prerelease.isNotEmpty() && !prerelease)) return@mapNotNull null
            val assets = entry.getJSONArray("assets")
            UpdateRelease(id, tag, prerelease, entry.optString("body", "").take(16_000),
                (0 until assets.length()).mapNotNull { asset(tag, assets.getJSONObject(it)) })
        }.sortedByDescending { version(it.version) }
    }

    private fun asset(tag: String, json: JSONObject): UpdateAsset? {
        val base = "InterviewAssistantAndroid-${tag.removePrefix("v")}"
        val name = json.getString("name")
        val max = when (name) {
            "$base.apk", "$base-offline.apk" -> MAX_APK_BYTES
            "SHA256SUMS.txt", "build-info.txt" -> MAX_METADATA_BYTES
            else -> return null
        }
        val id = json.getLong("id")
        val size = json.getLong("size")
        val url = releaseDownloadUrl(tag, name)
        if (json.getString("state") != "uploaded" || id <= 0 || size !in 1..max ||
            json.getString("browser_download_url") != url.toString()) return null
        val digest = when {
            json.isNull("digest") -> null
            else -> json.getString("digest").takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")?.takeIf(hex::matches)?.lowercase() ?: return null
        }
        return UpdateAsset(id, name, size, digest, url)
    }

    fun releaseDownloadUrl(tag: String, name: String): HttpUrl =
        "https://github.com/$REPOSITORY/releases/download/$tag/$name".toHttpUrl()

    fun latestDownloadUrl(name: String): HttpUrl =
        "https://github.com/$REPOSITORY/releases/latest/download/$name".toHttpUrl()

    fun latestReleaseUrl(): HttpUrl =
        "https://github.com/$REPOSITORY/releases/latest".toHttpUrl()

    fun releasesAtomUrl(): HttpUrl =
        "https://github.com/$REPOSITORY/releases.atom".toHttpUrl()

    fun releaseTagUrl(tag: String): HttpUrl =
        "https://github.com/$REPOSITORY/releases/tag/$tag".toHttpUrl()

    private fun releaseVersion(tag: String): Version? =
        if (tag.length <= 82 && tag.startsWith('v')) version(tag.removePrefix("v")) else null

    fun isPrereleaseTag(tag: String): Boolean? = releaseVersion(tag)?.let { it.prerelease.isNotEmpty() }

    private fun officialRepositoryUrl(url: HttpUrl, path: List<String>): Boolean {
        val owner = REPOSITORY.substringBefore('/')
        val repo = REPOSITORY.substringAfter('/')
        return url.isHttps && url.port == 443 && url.host == "github.com" &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null && url.query == null &&
            url.pathSegments == listOf(owner, repo) + path
    }

    /** Accepts only the canonical github.com release-tag URL of this repository. */
    fun officialReleaseTag(url: HttpUrl): String? {
        val segments = url.pathSegments
        if (segments.size != 5) return null
        val tag = segments[4]
        if (!officialRepositoryUrl(url, listOf("releases", "tag", tag))) return null
        if (releaseVersion(tag) == null) return null
        if (url.toString() != releaseTagUrl(tag).toString()) return null
        return tag
    }

    /** Strictly validates GitHub's latest -> releases/tag/{tag} redirect. */
    fun latestReleaseTag(source: HttpUrl, target: HttpUrl): String? {
        if (!officialRepositoryUrl(source, listOf("releases", "latest"))) return null
        return officialReleaseTag(target)
    }

    /**
     * Parses the official GitHub releases Atom feed defensively. DOCTYPE/ENTITY input is rejected
     * before DOM parsing, external entities are disabled, and every entry must point at the exact
     * official release-tag URL of this repository.
     */
    fun releasesAtom(xml: String): List<AtomReleaseEntry>? {
        if (xml.isBlank() || xml.length > MAX_ATOM_BYTES * 2) return null
        if (xml.contains("<!DOCTYPE", ignoreCase = true) || xml.contains("<!ENTITY", ignoreCase = true)) return null
        val document = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                isXIncludeAware = false
            }
            runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
            runCatching { factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "") }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> throw SAXException("外部实体被拒绝") }
            builder.setErrorHandler(object : ErrorHandler {
                override fun warning(exception: SAXParseException) = Unit
                override fun error(exception: SAXParseException) = throw exception
                override fun fatalError(exception: SAXParseException) = throw exception
            })
            builder.parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
            return null
        }
        val root = document.documentElement ?: return null
        if (root.namespaceURI != ATOM_NAMESPACE || root.localName != "feed") return null
        val entries = root.childElements().filter { it.namespaceURI == ATOM_NAMESPACE && it.localName == "entry" }
        if (entries.size > MAX_ATOM_ENTRIES) return null
        val seenTags = HashSet<String>()
        val parsed = ArrayList<AtomReleaseEntry>(entries.size)
        entries.forEach { entry ->
            val children = entry.childElements().filter { it.namespaceURI == ATOM_NAMESPACE }
            val title = children.singleOrNull { it.localName == "title" }?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 500 } ?: return null
            val links = children.filter { it.localName == "link" }
            val link = links.singleOrNull() ?: return null
            val rel = link.getAttribute("rel").ifBlank { "alternate" }
            val type = link.getAttribute("type").ifBlank { "text/html" }
            if (rel != "alternate" || type != "text/html") return null
            val href = link.getAttribute("href").trim()
            val tag = href.toHttpUrlOrNull()?.let(::officialReleaseTag) ?: return null
            if (!seenTags.add(tag)) return null
            val published = children.singleOrNull { it.localName == "published" }?.textContent?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
            if (runCatching { OffsetDateTime.parse(published) }.isFailure) return null
            val contents = children.filter { it.localName == "content" }
            if (contents.size > 1) return null
            val content = contents.singleOrNull()
            if (content != null && content.getAttribute("src").isNotBlank()) return null
            val contentType = content?.getAttribute("type").orEmpty()
            if (contentType.isNotBlank() && contentType !in setOf("html", "text", "xhtml")) return null
            val notes = atomSummary(content?.textContent.orEmpty())
            parsed += AtomReleaseEntry(tag, title, published, notes)
        }
        return parsed
    }

    private fun Element.childElements(): List<Element> {
        val nodes = childNodes
        val result = ArrayList<Element>(nodes.length)
        for (index in 0 until nodes.length) {
            (nodes.item(index) as? Element)?.let(result::add)
        }
        return result
    }

    private fun atomSummary(value: String): String {
        val withBreaks = value
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|li|h[1-6]|tr)>"), "\n")
        val stripped = withBreaks.replace(Regex("<[^>]*>"), "")
        val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")
        val decoded = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);").replace(stripped) { match ->
            val token = match.groupValues[1]
            when {
                token.startsWith("#x", ignoreCase = true) ->
                    token.substring(2).toIntOrNull(16)?.let(::codePointText) ?: match.value
                token.startsWith("#") -> token.substring(1).toIntOrNull()?.let(::codePointText) ?: match.value
                else -> named[token.lowercase()] ?: match.value
            }
        }
        return decoded.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_ATOM_NOTES_CHARS)
    }

    private fun codePointText(value: Int): String? =
        if (value in 0..0x10FFFF && value !in 0xD800..0xDFFF) String(Character.toChars(value)) else null

    fun assetRedirect(target: HttpUrl): Boolean = target.isHttps && target.port == 443 &&
        target.username.isEmpty() && target.password.isEmpty() && target.fragment == null &&
        target.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com") &&
        target.encodedPath.startsWith("/github-production-release-asset/") && target.pathSegments.size == 3 &&
        target.pathSegments[1] == REPOSITORY_ID &&
        assetUuid.matches(target.pathSegments[2])

    private fun latestDownload(source: HttpUrl, expectedName: String): Boolean {
        val owner = REPOSITORY.substringBefore('/')
        val repo = REPOSITORY.substringAfter('/')
        return source.isHttps && source.port == 443 && source.host == "github.com" &&
            source.username.isEmpty() && source.password.isEmpty() && source.fragment == null && source.query == null &&
            source.pathSegments == listOf(owner, repo, "releases", "latest", "download", expectedName)
    }

    private fun fixedReleaseDownload(target: HttpUrl, expectedName: String): Boolean {
        if (!target.isHttps || target.port != 443 || target.host != "github.com" ||
            target.username.isNotEmpty() || target.password.isNotEmpty() || target.fragment != null || target.query != null) return false
        val owner = REPOSITORY.substringBefore('/')
        val repo = REPOSITORY.substringAfter('/')
        val segments = target.pathSegments
        if (segments.size != 6 || segments[0] != owner || segments[1] != repo ||
            segments[2] != "releases" || segments[3] != "download") return false
        val tag = segments[4]
        if (!tag.startsWith('v') || version(tag.removePrefix("v")) == null) return false
        return segments[5] == expectedName
    }

    /** Follows GitHub's own latest -> fixed tag hop or its official release asset redirect, nothing else. */
    fun trustedDownloadRedirect(source: HttpUrl, target: HttpUrl, expectedName: String?): Boolean {
        if (assetRedirect(target)) return true
        val name = expectedName ?: return false
        return latestDownload(source, name) && fixedReleaseDownload(target, name)
    }

    fun retryAt(headers: Headers, now: Long): Long {
        val candidates = mutableListOf<Long>()
        val max = now + MAX_RATE_LIMIT_BACKOFF_MS
        headers["Retry-After"]?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
            val seconds = value.toLongOrNull()
            if (seconds != null) {
                if (seconds > 0) candidates += (now + seconds.coerceAtMost(MAX_RATE_LIMIT_BACKOFF_MS / 1000) * 1000)
            } else {
                val date = runCatching {
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                }.getOrNull()
                if (date != null && date > now) candidates += date
            }
        }
        headers["X-RateLimit-Reset"]?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { seconds ->
            val millis = runCatching { Math.multiplyExact(seconds, 1000L) }.getOrNull()
            if (millis != null && millis > now) candidates += millis
        }
        return candidates.maxOrNull()?.coerceAtMost(max) ?: (now + DEFAULT_RATE_LIMIT_BACKOFF_MS)
    }

    fun stableBuildInfo(text: String): StableBuildInfo? {
        fun value(key: String) = text.lineSequence().filter { it.startsWith("$key: ") }
            .map { it.removePrefix("$key: ") }.toList().singleOrNull()
        val versionName = value("version_name") ?: return null
        val parsed = version(versionName) ?: return null
        if (parsed.prerelease.isNotEmpty()) return null
        val tag = value("tag") ?: return null
        if (tag != "v$versionName") return null
        if (value("repository") != REPOSITORY || value("prerelease") != "false") return null
        val apkName = "InterviewAssistantAndroid-$versionName.apk"
        if (value("apk") != apkName) return null
        val versionCode = value("version_code")?.takeIf { positiveCode.matches(it) }?.toLongOrNull() ?: return null
        if (versionCode > Long.MAX_VALUE - FALLBACK_RELEASE_ID_BASE) return null
        val apkSha256 = value("apk_sha256")?.takeIf { hex.matches(it) }?.lowercase() ?: return null
        return StableBuildInfo(tag, versionName, versionCode, apkName, apkSha256)
    }

    fun buildInfo(text: String, release: UpdateRelease): OfficialBuildInfo? {
        fun value(key: String) = text.lineSequence().filter { it.startsWith("$key: ") }
            .map { it.removePrefix("$key: ") }.toList().singleOrNull()
        val versionName = value("version_name") ?: return null
        val parsed = releaseVersion(release.tag) ?: return null
        if (!release.prerelease && parsed.prerelease.isNotEmpty()) return null
        if (versionName != release.version) return null
        if (value("repository") != REPOSITORY || value("tag") != release.tag ||
            value("prerelease") != release.prerelease.toString()) return null
        val apkName = release.standardName
        if (value("apk") != apkName) return null
        val versionCode = value("version_code")?.takeIf { positiveCode.matches(it) }?.toLongOrNull() ?: return null
        if (versionCode > Long.MAX_VALUE - FALLBACK_RELEASE_ID_BASE) return null
        val apkSha256 = value("apk_sha256")?.takeIf { hex.matches(it) }?.lowercase() ?: return null
        return OfficialBuildInfo(release.tag, versionName, versionCode, release.prerelease, apkName, apkSha256)
    }

    fun versionCode(text: String, release: UpdateRelease): Long? {
        fun value(key: String) = text.lineSequence().filter { it.startsWith("$key: ") }
            .map { it.removePrefix("$key: ") }.toList().singleOrNull()
        if (value("repository") != REPOSITORY || value("tag") != release.tag ||
            value("version_name") != release.version || value("apk") != release.standardName ||
            value("prerelease") != release.prerelease.toString()) return null
        return value("version_code")?.takeIf { positiveCode.matches(it) }?.toLongOrNull()
    }

    fun checksum(text: String, name: String): String? {
        val lines = text.lineSequence().filter { it.isNotBlank() }.map { sumLine.matchEntire(it) }.toList()
        if (lines.any { it == null }) return null
        return lines.filter { it?.groupValues?.get(2) == name }.singleOrNull()?.groupValues?.get(1)?.lowercase()
    }

    fun validateApk(installed: UpdateApkIdentity, candidate: UpdateApkIdentity, offer: UpdateOffer) {
        check(installed.packageName == PACKAGE_NAME && candidate.packageName == PACKAGE_NAME) { "APK 包名不符" }
        check(candidate.versionCode > installed.versionCode) { "APK 版本代码没有增加" }
        check(candidate.versionName == offer.release.version &&
            (offer.versionCode == null || offer.versionCode == candidate.versionCode)) { "APK 版本与发布信息不符" }
        val same = installed.signers.isNotEmpty() && installed.signers == candidate.signers
        val rotated = installed.signers.size == 1 && candidate.signers.size == 1 &&
            candidate.history.lastOrNull() == candidate.signers.single() &&
            installed.signers.single() in candidate.history.dropLast(1)
        check(same || rotated) { "APK 签名与本机应用不相容" }
    }
}
