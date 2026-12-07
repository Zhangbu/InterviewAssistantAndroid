package com.interviewassistant.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.util.concurrent.CancellationException

class UpdatePolicyTest {
    @Test fun comparesNumericVersionSegmentsAndPrereleases() {
        assertTrue(UpdatePolicy.isNewer("0.0.10", "0.0.9"))
        assertTrue(UpdatePolicy.isNewer("0.0.10-beta.12", "0.0.10-beta.2"))
        assertTrue(UpdatePolicy.isNewer("0.0.10", "0.0.10-beta.12"))
        assertFalse(UpdatePolicy.isNewer("0.0.9", "0.0.10"))
        assertFalse(UpdatePolicy.isNewer("0.0.10", "0.0.10"))
        assertFalse(UpdatePolicy.isNewer("0.0.10-beta.01", "0.0.9"))
    }

    @Test fun stableChannelExcludesDraftsAndPrereleases() {
        val releases = JSONArray().put(release("0.0.9")).put(release("0.0.10"))
            .put(release("0.0.11-beta.1", prerelease = true)).put(release("0.0.12").put("draft", true))
            .put(release("0.0.13-beta.1"))
        assertEquals(listOf("0.0.10", "0.0.9"), UpdatePolicy.releases(releases.toString(), false).map { it.version })
        assertEquals(listOf("0.0.11-beta.1", "0.0.10", "0.0.9"), UpdatePolicy.releases(releases.toString(), true).map { it.version })
    }

    @Test fun assetsRequireExactRepositoryPathNameStateAndSize() {
        val version = "0.0.5"
        val name = "InterviewAssistantAndroid-$version.apk"
        val valid = asset(version, name, 4096, "a".repeat(64))
        val fake = JSONObject(valid.toString()).put("browser_download_url", "https://example.com/$name")
        val oversized = JSONObject(valid.toString()).put("size", UpdatePolicy.MAX_APK_BYTES + 1)
        val wrongState = JSONObject(valid.toString()).put("state", "open")
        val checks = listOf(valid, fake, oversized, wrongState).map {
            UpdatePolicy.releases(JSONArray().put(release(version, assets = listOf(it))).toString(), false).single().assets.size
        }
        assertEquals(listOf(1, 0, 0, 0), checks)
        assertFalse(UpdatePolicy.assetRedirect("https://release-assets.githubusercontent.com.evil.invalid/path".toHttpUrl()))
        assertFalse(UpdatePolicy.assetRedirect("https://release-assets.githubusercontent.com/another/path".toHttpUrl()))
        assertFalse(UpdatePolicy.assetRedirect("http://release-assets.githubusercontent.com/github-production-release-asset/1483237835/3d77a1c1-20a3-4a1e-801a-9491f7badc5b".toHttpUrl()))
    }

    @Test fun fetchesVerifiedMetadataAndFullPackageChecksumWithoutFetchingApks() {
        val version = "0.0.2"
        val standard = "InterviewAssistantAndroid-$version.apk"
        val full = "InterviewAssistantAndroid-$version-offline.apk"
        val apkHash = "a".repeat(64)
        val fullHash = "b".repeat(64)
        val info = "repository: ${UpdatePolicy.REPOSITORY}\ntag: v$version\nversion_name: $version\nversion_code: 25\nprerelease: false\napk: $standard\n"
        val checksum = "$apkHash  $standard\r\n$fullHash *$full\r\n"
        val release = release(version, assets = listOf(
            asset(version, standard, 400, apkHash), asset(version, full, 500, null),
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
            asset(version, "SHA256SUMS.txt", checksum.length, null),
        ))
        val visited = mutableListOf<String>()
        val client = github { request ->
            assertNull(request.header("Authorization"))
            val path = request.url.pathSegments.last()
            visited += path
            response(request, 200, when (path) {
                "releases" -> JSONArray().put(release).toString()
                "build-info.txt" -> info
                "SHA256SUMS.txt" -> checksum
                else -> error("Unexpected request $path")
            })
        }
        val candidate = installed.copy(versionName = "0.0.5", versionCode = 24)
        val offer = client.check(candidate, false, UpdateRequest())!!
        assertEquals(25L, offer.versionCode)
        assertEquals(listOf(standard, full), offer.packages.map { it.name })
        assertEquals(listOf(apkHash, fullHash), offer.packages.map { it.sha256 })
        assertEquals(listOf("releases", "build-info.txt", "SHA256SUMS.txt"), visited)
        assertNull(client.check(candidate.copy(versionCode = 25), false, UpdateRequest()))
        assertNull(client.check(candidate.copy(versionCode = 26), false, UpdateRequest()))
    }

    @Test fun missingVersionCodeStaysUnknownAndMissingChecksumLeavesOnlyReleasePage() {
        val version = "0.0.10"
        val apk = "InterviewAssistantAndroid-$version.apk"
        val client = github { request -> response(request, 200,
            JSONArray().put(release(version, assets = listOf(asset(version, apk, 400, null)))).toString()) }
        val offer = client.check(installed, false, UpdateRequest())!!
        assertNull(offer.versionCode)
        assertTrue(offer.packages.isEmpty())
        assertEquals("https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/v$version", offer.release.page)
        val checksum = "c".repeat(64)
        assertNull(UpdatePolicy.checksum("$checksum  wrong-$apk\n", apk))
        assertNull(UpdatePolicy.checksum("$checksum  $apk\n$checksum  $apk\n", apk))
    }

    @Test fun distinguishesRateLimitAndNetworkFailure() {
        val limited = github { request -> response(request, 403, "", "X-RateLimit-Remaining" to "0") }
        assertTrue(assertThrows(UpdateFailure::class.java) { limited.check(installed, false, UpdateRequest()) }
            .message!!.contains("限流"))
        val interrupted = github { throw EOFException("connection interrupted") }
        assertThrows(EOFException::class.java) { interrupted.check(installed, false, UpdateRequest()) }
    }

    @Test fun followsOnlyOfficialAssetRedirectAndRejectsUnverifiedBytes() {
        val downloaded = "synthetic APK bytes"
        val version = "0.0.5"
        val fileName = "InterviewAssistantAndroid-$version.apk"
        val asset = UpdatePolicy.releases(JSONArray().put(release(version, assets = listOf(
            asset(version, fileName, downloaded.length, sha256(downloaded.toByteArray())),
        ))).toString(), false).single().assets.single()
        val official = "https://release-assets.githubusercontent.com/github-production-release-asset/1483237835/3d77a1c1-20a3-4a1e-801a-9491f7badc5b?fixture=123"
        var location = official
        val visited = mutableListOf<String>()
        val client = github { request ->
            visited += request.url.host
            if (request.url.host == "github.com") response(request, 302, "", "Location" to location)
            else response(request, 200, downloaded)
        }
        val temporary = kotlin.io.path.createTempFile().toFile()
        try {
            client.download(asset, temporary, UpdateRequest()) {}
            assertEquals(downloaded, temporary.readText())
            assertEquals(listOf("github.com", "release-assets.githubusercontent.com"), visited)
            assertThrows(IllegalStateException::class.java) { client.download(asset.copy(sha256 = "0".repeat(64)), temporary, UpdateRequest()) {} }
            location = "https://release-assets.githubusercontent.com.example.invalid/file"
            visited.clear()
            assertThrows(UpdateFailure::class.java) { client.download(asset, temporary, UpdateRequest()) {} }
            assertEquals(listOf("github.com"), visited)
        } finally {
            temporary.delete()
        }
    }

    @Test fun interruptedOrCancelledTransferCannotBecomeVerified() {
        val content = ByteArray(2 * 1024 * 1024)
        val asset = UpdateAsset(1, "fixture.apk", content.size.toLong(), sha256(content), "https://github.com/".toHttpUrl())
        val cancel = UpdateRequest()
        assertThrows(CancellationException::class.java) {
            copyAndVerifyUpdate(content.inputStream(), ByteArrayOutputStream(), asset, cancel) { cancel.cancel() }
        }
        assertThrows(IllegalStateException::class.java) {
            copyAndVerifyUpdate(byteArrayOf(1).inputStream(), null, asset, UpdateRequest())
        }
        assertThrows(IllegalStateException::class.java) {
            copyAndVerifyUpdate(content.inputStream(), null, asset.copy(bytes = 10), UpdateRequest())
        }
    }

    @Test fun actualPackageVersionAndSignatureGateTheInstaller() {
        val version = "0.0.5"
        val release = UpdatePolicy.releases(JSONArray().put(release(version)).toString(), false).single()
        val unknown = UpdateOffer(release, null, emptyList())
        val candidate = installed.copy(versionCode = 24, versionName = version)
        UpdatePolicy.validateApk(installed, candidate, unknown)
        UpdatePolicy.validateApk(installed, candidate.copy(signers = setOf("rotated"), history = listOf("installed", "rotated")), unknown)
        listOf(candidate.copy(packageName = "com.example.other"), candidate.copy(versionCode = 23), candidate.copy(versionCode = 22),
            candidate.copy(signers = setOf("other")), candidate.copy(signers = emptySet()),
            candidate.copy(signers = setOf("installed", "other")), candidate.copy(versionName = "0.0.6")).forEach {
            assertThrows(IllegalStateException::class.java) { UpdatePolicy.validateApk(installed, it, unknown) }
        }
        assertThrows(IllegalStateException::class.java) {
            UpdatePolicy.validateApk(installed.copy(signers = setOf("rotated"), history = listOf("installed", "rotated")), candidate, unknown)
        }
        assertThrows(IllegalStateException::class.java) { UpdatePolicy.validateApk(installed, candidate, unknown.copy(versionCode = 25)) }
    }

    private val installed = UpdateApkIdentity(UpdatePolicy.PACKAGE_NAME, 23, "0.0.4", setOf("installed"))

    private fun release(version: String, prerelease: Boolean = false, assets: List<JSONObject> = emptyList()) =
        JSONObject().put("id", 1234).put("tag_name", "v$version").put("draft", false).put("prerelease", prerelease)
            .put("body", "Plain update notes").put("assets", JSONArray(assets))

    private fun asset(version: String, name: String, size: Int, sha: String?) = JSONObject()
        .put("id", name.hashCode().toLong() and 0xffffffffL).put("name", name).put("size", size).put("state", "uploaded")
        .put("browser_download_url", "https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v$version/$name")
        .put("digest", sha?.let { "sha256:$it" } ?: JSONObject.NULL)

    private fun github(response: (Request) -> Response) = GitHubUpdates(OkHttpClient.Builder()
        .followRedirects(false).addInterceptor { response(it.request()) }.build())

    private fun response(request: Request, status: Int, body: String, vararg headers: Pair<String, String>) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
            .body(body.toResponseBody()).apply { headers.forEach { (key, value) -> header(key, value) } }.build()
}
