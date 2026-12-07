package com.interviewassistant.android

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

internal data class UpdateAsset(val id: Long, val name: String, val bytes: Long, val sha256: String?, val url: HttpUrl)
internal data class UpdateRelease(
    val id: Long, val tag: String, val prerelease: Boolean, val notes: String, val assets: List<UpdateAsset>,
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

internal object UpdatePolicy {
    const val REPOSITORY = "tokayye/InterviewAssistantAndroid"
    private const val REPOSITORY_ID = "1483237835"
    const val PACKAGE_NAME = "com.interviewassistant.android"
    const val MAX_APK_BYTES = 1024L * 1024 * 1024
    const val MAX_METADATA_BYTES = 32L * 1024
    private val versionPattern = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?")
    private val hex = Regex("[0-9a-fA-F]{64}")
    private val sumLine = Regex("([0-9a-fA-F]{64}) [ *]([A-Za-z0-9._-]+)")
    private val assetUuid = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")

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
        val url = "https://github.com/$REPOSITORY/releases/download/$tag/$name".toHttpUrl()
        if (json.getString("state") != "uploaded" || id <= 0 || size !in 1..max ||
            json.getString("browser_download_url") != url.toString()) return null
        val digest = when {
            json.isNull("digest") -> null
            else -> json.getString("digest").takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")?.takeIf(hex::matches)?.lowercase() ?: return null
        }
        return UpdateAsset(id, name, size, digest, url)
    }

    fun assetRedirect(target: HttpUrl): Boolean = target.isHttps && target.port == 443 &&
        target.username.isEmpty() && target.password.isEmpty() && target.fragment == null &&
        target.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com") &&
        target.encodedPath.startsWith("/github-production-release-asset/") && target.pathSegments.size == 3 &&
        target.pathSegments[1] == REPOSITORY_ID &&
        assetUuid.matches(target.pathSegments[2])

    fun versionCode(text: String, release: UpdateRelease): Long? {
        fun value(key: String) = text.lineSequence().filter { it.startsWith("$key: ") }
            .map { it.removePrefix("$key: ") }.toList().singleOrNull()
        if (value("repository") != REPOSITORY || value("tag") != release.tag ||
            value("version_name") != release.version || value("apk") != release.standardName ||
            value("prerelease") != release.prerelease.toString()) return null
        return value("version_code")?.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) }?.toLongOrNull()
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
