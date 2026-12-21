package com.interviewassistant.android

import okhttp3.Headers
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
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
            assertThrows(IllegalStateException::class.java) {
                client.download(asset.copy(bytes = asset.bytes + 1), temporary, UpdateRequest()) {}
            }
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

    @Test fun alreadyUpToDateOnlyFetchesNewestMetadata() {
        val version = "0.0.12"
        val apk = "InterviewAssistantAndroid-$version.apk"
        val apkSha = "a".repeat(64)
        val info = makeBuildInfo(version, 40, apkSha)
        val newest = releaseWithId(3, version, assets = listOf(
            asset(version, apk, 400, apkSha),
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
        ))
        val older = listOf("0.0.11", "0.0.9").mapIndexed { index, old ->
            val oldInfo = makeBuildInfo(old, 39L - index, "b".repeat(64))
            val oldApk = "InterviewAssistantAndroid-$old.apk"
            releaseWithId(2L - index, old, assets = listOf(
                asset(old, oldApk, 400, "b".repeat(64)),
                asset(old, "build-info.txt", oldInfo.length, sha256(oldInfo.toByteArray())),
            ))
        }
        val visited = mutableListOf<String>()
        val client = github { request ->
            val path = request.url.pathSegments.last()
            visited += request.url.toString()
            response(request, 200, when (path) {
                "releases" -> JSONArray().put(newest).apply { older.forEach(::put) }.toString()
                "build-info.txt" -> info
                else -> error("Unexpected metadata amplification: ${request.url}")
            })
        }
        val installedNow = installed.copy(versionName = version, versionCode = 40)
        assertNull(client.check(installedNow, false, UpdateRequest()))
        assertEquals(2, visited.size)
        assertTrue(visited[0].contains("/releases"))
        assertTrue(visited[1].endsWith("/v$version/build-info.txt"))
    }

    @Test fun upgradesFrom39To40WithStandardAndOfflinePackages() {
        val version = "0.0.12"
        val standard = "InterviewAssistantAndroid-$version.apk"
        val full = "InterviewAssistantAndroid-$version-offline.apk"
        val apkHash = "a".repeat(64)
        val fullHash = "b".repeat(64)
        val info = makeBuildInfo(version, 40, apkHash)
        val checksum = "$apkHash  $standard\r\n$fullHash *$full\r\n"
        val candidateRelease = releaseWithId(50, version, assets = listOf(
            asset(version, standard, 400, apkHash), asset(version, full, 500, null),
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
            asset(version, "SHA256SUMS.txt", checksum.length, null),
        ))
        val visited = mutableListOf<String>()
        val client = github { request ->
            val path = request.url.pathSegments.last()
            visited += path
            response(request, 200, when (path) {
                "releases" -> JSONArray().put(candidateRelease).toString()
                "build-info.txt" -> info
                "SHA256SUMS.txt" -> checksum
                else -> error("Unexpected request $path")
            })
        }
        val candidate = installed.copy(versionName = "0.0.11", versionCode = 39)
        val offer = client.check(candidate, false, UpdateRequest())!!
        assertEquals(40L, offer.versionCode)
        assertEquals(version, offer.release.version)
        assertEquals(listOf(standard, full), offer.packages.map { it.name })
        assertEquals(listOf(apkHash, fullHash), offer.packages.map { it.sha256 })
        assertEquals(listOf(400L, 500L), offer.packages.map { it.bytes })
        assertEquals(listOf("releases", "build-info.txt", "SHA256SUMS.txt"), visited)
    }

    @Test fun parsesRetryAfterAndRateLimitResetHeaders() {
        val now = 1_700_000_000_000L
        assertEquals(now + 120_000, UpdatePolicy.retryAt(Headers.headersOf("Retry-After", "120"), now))
        val date = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now + 90_000), ZoneOffset.UTC)
        val formatted = DateTimeFormatter.RFC_1123_DATE_TIME.format(date)
        assertEquals(now + 90_000, UpdatePolicy.retryAt(Headers.headersOf("Retry-After", formatted), now))
        val resetSeconds = now / 1000 + 300
        assertEquals(resetSeconds * 1000, UpdatePolicy.retryAt(Headers.headersOf("X-RateLimit-Reset", resetSeconds.toString()), now))
        assertEquals(now + 300_000, UpdatePolicy.retryAt(
            Headers.headersOf("Retry-After", "60", "X-RateLimit-Reset", resetSeconds.toString()), now,
        ))
        assertEquals(now + UpdatePolicy.MAX_RATE_LIMIT_BACKOFF_MS,
            UpdatePolicy.retryAt(Headers.headersOf("Retry-After", "999999999"), now))
        assertEquals(now + UpdatePolicy.DEFAULT_RATE_LIMIT_BACKOFF_MS,
            UpdatePolicy.retryAt(Headers.headersOf("Retry-After", "0"), now))
        assertEquals(now + UpdatePolicy.DEFAULT_RATE_LIMIT_BACKOFF_MS,
            UpdatePolicy.retryAt(Headers.headersOf("Retry-After", "not-a-date"), now))
    }

    @Test fun apiRateLimitCooldownBlocksFurtherRequestsUntilRetryAt() {
        var clock = 1_700_000_000_000L
        val store = MemoryCooldownStore()
        var apiCalls = 0
        val server = FallbackServer(
            now = { clock },
            cooldowns = store,
            apiResponse = { request ->
                apiCalls++
                if (apiCalls == 1) response(request, 429, "", "Retry-After" to "120")
                else response(request, 200, "[]")
            },
        )
        val first = server.client.checkDetailed(server.installed, true, UpdateRequest())
        assertEquals(40L, first.offer!!.versionCode)
        assertTrue(first.usedAllChannelsFallback)
        assertEquals(clock + 120_000, store.apiRetryAt())
        assertEquals(0L, store.assetRetryAt())
        assertEquals(1, apiCalls)
        clock += 30_000
        val second = server.client.checkDetailed(server.installed, true, UpdateRequest())
        assertEquals(40L, second.offer!!.versionCode)
        assertTrue(second.usedAllChannelsFallback)
        assertEquals(1, apiCalls)
        clock += 91_000
        assertNull(server.client.checkDetailed(server.installed, true, UpdateRequest()).offer)
        assertEquals(2, apiCalls)
    }

    @Test fun api403RateLimitHeadersAndPlain403AreDistinguished() {
        val clock = 1_700_000_000_000L
        val resetSeconds = clock / 1000 + 180
        val store = MemoryCooldownStore()
        val limitedServer = FallbackServer(
            now = { clock }, cooldowns = store,
            apiResponse = { request ->
                response(request, 403, "", "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to resetSeconds.toString())
            },
        )
        val limited = limitedServer.client.checkDetailed(limitedServer.installed, false, UpdateRequest())
        assertEquals(40L, limited.offer!!.versionCode)
        assertTrue(limited.usedStableFallback)
        assertEquals(resetSeconds * 1000, store.apiRetryAt())
        assertEquals(0L, store.assetRetryAt())
        assertEquals(1, limitedServer.apiCalls)

        var plainCalls = 0
        val plainServer = FallbackServer(
            now = { clock }, cooldowns = MemoryCooldownStore(),
            apiResponse = { request ->
                plainCalls++
                response(request, 403, "Forbidden")
            },
        )
        val fallback = plainServer.client.checkDetailed(plainServer.installed, false, UpdateRequest())
        assertEquals(40L, fallback.offer!!.versionCode)
        assertTrue(fallback.usedStableFallback)
        assertEquals(1, plainCalls)
        plainCalls = 0
        val plainFailure = github { request ->
            plainCalls++
            response(request, 403, "Forbidden")
        }
        val forbidden = assertThrows(UpdateFailure::class.java) { plainFailure.checkDetailed(installed, true, UpdateRequest()) }
        assertEquals(UpdateFailureKind.FORBIDDEN, forbidden.kind)
        assertEquals(403, forbidden.status)
        assertEquals(2, plainCalls)
    }

    @Test fun attachmentRateLimitAndPlain403AreClassifiedSeparately() {
        var clock = 1_700_000_000_000L
        val store = MemoryCooldownStore()
        val version = "0.0.5"
        val apk = "InterviewAssistantAndroid-$version.apk"
        val apkSha = "a".repeat(64)
        val info = makeBuildInfo(version, 24, apkSha)
        val candidateRelease = releaseWithId(77, version, assets = listOf(
            asset(version, apk, 400, apkSha),
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
        ))
        var calls = 0
        val limited = githubWith(now = { clock }, cooldowns = store) { request ->
            calls++
            when {
                request.url.host == "api.github.com" -> response(request, 200, JSONArray().put(candidateRelease).toString())
                request.url.encodedPath.endsWith("build-info.txt") -> response(request, 429, "", "Retry-After" to "60")
                else -> error("Unexpected request ${request.url}")
            }
        }
        val candidate = installed.copy(versionName = "0.0.4", versionCode = 23)
        val failure = assertThrows(UpdateFailure::class.java) { limited.checkDetailed(candidate, false, UpdateRequest()) }
        assertEquals(UpdateFailureKind.ASSET_RATE_LIMIT, failure.kind)
        assertEquals(clock + 60_000, failure.retryAt)
        assertEquals(clock + 60_000, store.assetRetryAt())
        assertEquals(0L, store.apiRetryAt())
        assertEquals(2, calls)
        clock += 30_000
        val blocked = assertThrows(UpdateFailure::class.java) { limited.checkDetailed(candidate, false, UpdateRequest()) }
        assertEquals(UpdateFailureKind.ASSET_RATE_LIMIT, blocked.kind)
        assertEquals(2, calls)

        val store2 = MemoryCooldownStore()
        val forbiddenClient = githubWith(now = { clock }, cooldowns = store2) { request ->
            when {
                request.url.host == "api.github.com" -> response(request, 200, JSONArray().put(candidateRelease).toString())
                request.url.encodedPath.endsWith("build-info.txt") -> response(request, 403, "Forbidden")
                else -> error("Unexpected request ${request.url}")
            }
        }
        val forbidden = assertThrows(UpdateFailure::class.java) { forbiddenClient.checkDetailed(candidate, false, UpdateRequest()) }
        assertEquals(UpdateFailureKind.FORBIDDEN, forbidden.kind)
        assertEquals(403, forbidden.status)
        assertEquals(0L, store2.assetRetryAt())

        val store3 = MemoryCooldownStore()
        val resetSeconds = clock / 1000 + 75
        val forbiddenLimited = githubWith(now = { clock }, cooldowns = store3) { request ->
            when {
                request.url.host == "api.github.com" -> response(request, 200, JSONArray().put(candidateRelease).toString())
                request.url.encodedPath.endsWith("build-info.txt") ->
                    response(request, 403, "", "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to resetSeconds.toString())
                else -> error("Unexpected request ${request.url}")
            }
        }
        val secondary = assertThrows(UpdateFailure::class.java) { forbiddenLimited.checkDetailed(candidate, false, UpdateRequest()) }
        assertEquals(UpdateFailureKind.ASSET_RATE_LIMIT, secondary.kind)
        assertEquals(resetSeconds * 1000, store3.assetRetryAt())
        assertEquals(0L, store3.apiRetryAt())
    }

    @Test fun prereleaseRateLimitUsesOfficialAtomChannelAndSelectsNewestPrerelease() {
        val version = "0.0.13-beta.1"
        val betaInfo = makeBuildInfo(version, 41, sha256("synthetic standard APK".toByteArray()), prerelease = true)
        val server = FallbackServer(
            version = version,
            code = 41,
            buildInfoText = betaInfo,
            latestTag = "v0.0.12",
            atomText = makeAtom(
                AtomFixture("v$version", title = "Release $version", notesHtml = "<p>Beta &amp; fixes</p>"),
                AtomFixture("v0.0.12"),
            ),
        )
        val result = server.client.checkDetailed(server.installed, true, UpdateRequest())
        assertTrue(result.usedAllChannelsFallback)
        assertFalse(result.usedStableFallback)
        val offer = result.offer!!
        assertEquals(41L, offer.versionCode)
        assertEquals("v$version", offer.release.tag)
        assertTrue(offer.release.prerelease)
        assertEquals("Release $version", offer.release.title)
        assertEquals("2026-12-20T12:00:00Z", offer.release.publishedAt)
        assertEquals("Beta & fixes", offer.release.notes)
        assertEquals(listOf(server.standardName, server.offlineName), offer.packages.map { it.name })
        assertEquals(listOf(sha256(server.standardBytes), sha256(server.offlineBytes!!)), offer.packages.map { it.sha256 })
        assertEquals(1, server.apiCalls)
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases/latest") })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases.atom") })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases/download/v$version/SHA256SUMS.txt") })
        assertTrue(server.requests.none { it.url.encodedPath.contains("v0.0.12/build-info.txt") })
    }

    @Test fun prereleaseFallbackCanSelectStableLatestAndStableFallbackIgnoresPrereleaseEntries() {
        val beta = "0.0.13-beta.1"
        val stableServer = FallbackServer(
            latestTag = "v0.0.12",
            atomText = makeAtom(AtomFixture("v$beta"), AtomFixture("v0.0.12")),
        )
        val stable = stableServer.client.checkDetailed(stableServer.installed, false, UpdateRequest())
        assertTrue(stable.usedStableFallback)
        assertFalse(stable.usedAllChannelsFallback)
        assertEquals("v0.0.12", stable.offer!!.release.tag)
        assertFalse(stable.offer!!.release.prerelease)
        assertTrue(stableServer.requests.none { it.url.encodedPath.contains(beta) })

        val allServer = FallbackServer(atomText = makeAtom(AtomFixture("v0.0.12")))
        val all = allServer.client.checkDetailed(allServer.installed, true, UpdateRequest())
        assertTrue(all.usedAllChannelsFallback)
        assertFalse(all.usedStableFallback)
        assertEquals("v0.0.12", all.offer!!.release.tag)
        assertFalse(all.offer!!.release.prerelease)
    }

    @Test fun stableApiRateLimitUsesVerifiedOfficialLatestReleaseFallback() {
        val server = FallbackServer()
        val result = server.client.checkDetailed(server.installed, false, UpdateRequest())
        assertTrue(result.usedStableFallback)
        assertFalse(result.usedAllChannelsFallback)
        val offer = result.offer!!
        assertEquals(40L, offer.versionCode)
        assertEquals("v0.0.12", offer.release.tag)
        assertEquals(UpdatePolicy.FALLBACK_RELEASE_ID_BASE + 40, offer.release.id)
        assertFalse(offer.release.prerelease)
        assertEquals("v0.0.12", offer.release.title)
        assertEquals("2026-12-20T12:00:00Z", offer.release.publishedAt)
        assertEquals("Plain update notes", offer.release.notes)
        assertEquals(listOf(server.standardName, server.offlineName), offer.packages.map { it.name })
        assertEquals(listOf(server.standardBytes.size.toLong(), server.offlineBytes!!.size.toLong()), offer.packages.map { it.bytes })
        assertEquals(listOf(sha256(server.standardBytes), sha256(server.offlineBytes)), offer.packages.map { it.sha256 })
        assertTrue(offer.packages.all { it.url.toString().startsWith("https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v0.0.12/") })
        assertEquals(1, server.apiCalls)
        assertTrue(server.requests.none { it.header("Authorization") != null })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases/latest") })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases.atom") })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases/download/v0.0.12/build-info.txt") })
        assertTrue(server.requests.any { it.url.encodedPath.endsWith("/releases/download/v0.0.12/SHA256SUMS.txt") })
        val temporary = kotlin.io.path.createTempFile().toFile()
        try {
            server.client.download(offer.packages[0], temporary, UpdateRequest()) {}
            assertEquals(server.standardBytes.toList(), temporary.readBytes().toList())
            assertThrows(IllegalStateException::class.java) {
                server.client.download(offer.packages[0].copy(sha256 = "0".repeat(64)), temporary, UpdateRequest()) {}
            }
        } finally {
            temporary.delete()
        }
    }

    @Test fun api403And429FallBackToOfficialAtomAndVerifySha256Sums() {
        val apiResponses: List<Pair<String, (Request) -> Response>> = listOf(
            "429" to { request -> response(request, 429, "", "Retry-After" to "120") },
            "403" to { request -> response(request, 403, "Forbidden") },
        )
        apiResponses.forEach { (label, apiResponse) ->
            val server = FallbackServer(
                apiResponse = apiResponse,
                atomText = makeAtom(AtomFixture("v0.0.12", title = "Release 0.0.12", notesHtml = "<p>Fixes &amp; <strong>improvements</strong></p>")),
            )
            val result = server.client.checkDetailed(server.installed, false, UpdateRequest())
            assertTrue(label, result.usedStableFallback)
            val offer = result.offer!!
            assertEquals(label, 40L, offer.versionCode)
            assertEquals(label, "Release 0.0.12", offer.release.title)
            assertEquals(label, "Fixes & improvements", offer.release.notes)
            assertEquals(label, listOf(sha256(server.standardBytes), sha256(server.offlineBytes!!)), offer.packages.map { it.sha256 })
            val temporary = kotlin.io.path.createTempFile().toFile()
            try {
                server.client.download(offer.packages[0], temporary, UpdateRequest()) {}
                assertEquals(label, server.standardBytes.toList(), temporary.readBytes().toList())
                assertThrows(label, IllegalStateException::class.java) {
                    server.client.download(offer.packages[0].copy(sha256 = "f".repeat(64)), temporary, UpdateRequest()) {}
                }
            } finally {
                temporary.delete()
            }
        }
    }

    @Test fun stableFallbackDoesNotClaimUpdateWhenBuildInfoCodeIsNotNewer() {
        val server = FallbackServer(installed = UpdateApkIdentity(UpdatePolicy.PACKAGE_NAME, 40, "0.0.12", setOf("installed")))
        val result = server.client.checkDetailed(server.installed, false, UpdateRequest())
        assertTrue(result.usedStableFallback)
        assertNull(result.offer)
        assertTrue(server.requests.none { it.url.encodedPath.endsWith("SHA256SUMS.txt") || it.method == "HEAD" })
    }

    @Test fun stableFallbackOffersStandardWhenOfflineAssetIsAbsent() {
        val standardBytes = "synthetic standard APK".toByteArray()
        val server = FallbackServer(
            offlineBytes = null,
            sumsText = makeSums("0.0.12", sha256(standardBytes), null),
        )
        val result = server.client.checkDetailed(server.installed, false, UpdateRequest())
        assertEquals(listOf(server.standardName), result.offer!!.packages.map { it.name })
    }

    @Test fun stableFallbackRejectsTamperedOrUntrustedMetadata() {
        val version = "0.0.12"
        val standardBytes = "synthetic standard APK".toByteArray()
        val offlineBytes = "synthetic offline APK".toByteArray()
        val standardSha = sha256(standardBytes)
        val prereleaseServer = FallbackServer(buildInfoText = makeBuildInfo(version, 40, standardSha, prerelease = true))
        val prereleaseFailure = assertThrows(UpdateFailure::class.java) {
            prereleaseServer.client.checkDetailed(prereleaseServer.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, prereleaseFailure.kind)
        assertTrue(prereleaseFailure.message!!.contains("官方 Release"))

        val mismatchSums = "${"0".repeat(64)}  InterviewAssistantAndroid-$version.apk\n" +
            "${sha256(offlineBytes)}  InterviewAssistantAndroid-$version-offline.apk\n"
        val mismatchServer = FallbackServer(sumsText = mismatchSums)
        val mismatchFailure = assertThrows(UpdateFailure::class.java) {
            mismatchServer.client.checkDetailed(mismatchServer.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, mismatchFailure.kind)

        val missingSums = "${sha256(offlineBytes)}  InterviewAssistantAndroid-$version-offline.apk\n"
        val missingServer = FallbackServer(sumsText = missingSums)
        val missingFailure = assertThrows(UpdateFailure::class.java) {
            missingServer.client.checkDetailed(missingServer.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, missingFailure.kind)

        val untrustedServer = FallbackServer(override = { request ->
            if (request.url.encodedPath.endsWith("/releases/latest")) {
                response(request, 302, "", "Location" to "https://evil.example/${UpdatePolicy.REPOSITORY}/releases/tag/v$version")
            } else null
        })
        val untrustedFailure = assertThrows(UpdateFailure::class.java) {
            untrustedServer.client.checkDetailed(untrustedServer.installed, false, UpdateRequest())
        }
        assertTrue(untrustedFailure.message!!.contains("不受信任"))
        assertTrue(untrustedServer.requests.none { it.url.encodedPath.endsWith("/releases.atom") })
        assertTrue(untrustedServer.requests.none { it.url.host == "release-assets.githubusercontent.com" })

        val untrustedAssetServer = FallbackServer(override = { request ->
            if (request.url.encodedPath.endsWith("/releases/download/v$version/build-info.txt")) {
                response(request, 302, "", "Location" to "https://evil.example/build-info.txt")
            } else null
        })
        val untrustedAssetFailure = assertThrows(UpdateFailure::class.java) {
            untrustedAssetServer.client.checkDetailed(untrustedAssetServer.installed, false, UpdateRequest())
        }
        assertTrue(untrustedAssetFailure.message!!.contains("不受信任"))
        assertTrue(untrustedAssetServer.requests.none { it.url.host == "release-assets.githubusercontent.com" })

        val badSizeServer = FallbackServer(override = { request ->
            if (request.method == "HEAD" && request.url.host == "release-assets.githubusercontent.com") {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(ByteArray(0).toResponseBody()).build()
            } else null
        })
        val badSizeFailure = assertThrows(UpdateFailure::class.java) {
            badSizeServer.client.checkDetailed(badSizeServer.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, badSizeFailure.kind)
        assertTrue(badSizeFailure.message!!.contains("附件大小无效"))
    }

    @Test fun cancelledChecksDoNotWriteCacheAndChannelsStayIsolated() {
        val version = "0.0.12"
        val stableInfo = makeBuildInfo(version, 40, "a".repeat(64))
        val stableApk = "InterviewAssistantAndroid-$version.apk"
        val stableRelease = releaseWithId(201, version, assets = listOf(
            asset(version, stableApk, 400, "a".repeat(64)),
            asset(version, "build-info.txt", stableInfo.length, sha256(stableInfo.toByteArray())),
        ))
        val betaVersion = "0.0.13-beta.1"
        val betaInfo = makeBuildInfo(betaVersion, 41, "b".repeat(64), prerelease = true)
        val betaApk = "InterviewAssistantAndroid-$betaVersion.apk"
        val betaSums = makeSums(betaVersion, "b".repeat(64), null)
        val betaRelease = releaseWithId(202, betaVersion, prerelease = true, assets = listOf(
            asset(betaVersion, betaApk, 400, "b".repeat(64)),
            asset(betaVersion, "build-info.txt", betaInfo.length, sha256(betaInfo.toByteArray())),
        ))
        val listJson = JSONArray().put(stableRelease).put(betaRelease).toString()
        val visited = mutableListOf<String>()
        var clock = 1_700_000_000_000L
        var cancelOnNextReleases: UpdateRequest? = null
        var failApi = false
        val client = githubWith(now = { clock }) { request ->
            visited += request.url.toString()
            val path = request.url.encodedPath
            when {
                request.url.host == "api.github.com" -> {
                    if (failApi) response(request, 429, "", "Retry-After" to "60")
                    else {
                        cancelOnNextReleases?.let { pending ->
                            cancelOnNextReleases = null
                            pending.cancel()
                        }
                        response(request, 200, listJson)
                    }
                }
                path.endsWith("/releases/latest") ->
                    response(request, 302, "", "Location" to "https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/v$version")
                path.endsWith("/releases.atom") ->
                    response(request, 200, makeAtom(AtomFixture("v$betaVersion"), AtomFixture("v$version")))
                path.endsWith("v$version/build-info.txt") -> response(request, 200, stableInfo)
                path.endsWith("v$betaVersion/build-info.txt") -> response(request, 200, betaInfo)
                path.endsWith("v$betaVersion/SHA256SUMS.txt") -> response(request, 200, betaSums)
                path.endsWith("v$betaVersion/$betaApk") && request.method == "HEAD" ->
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                        .header("Content-Length", "400").body(ByteArray(0).toResponseBody()).build()
                else -> error("Unexpected request ${request.url}")
            }
        }
        val candidate = installed.copy(versionName = "0.0.11", versionCode = 39)
        val cancelled = UpdateRequest()
        cancelOnNextReleases = cancelled
        assertThrows(CancellationException::class.java) { client.checkDetailed(candidate, false, cancelled) }
        assertEquals(1, visited.count { it.startsWith("https://api.github.com/") })
        val stable = client.checkDetailed(candidate, false, UpdateRequest())
        assertEquals(40L, stable.offer!!.versionCode)
        assertEquals(version, stable.offer!!.release.version)
        assertEquals(2, visited.count { it.startsWith("https://api.github.com/") })

        failApi = true
        val betaFallback = client.checkDetailed(candidate, true, UpdateRequest())
        assertTrue(betaFallback.usedAllChannelsFallback)
        assertEquals(41L, betaFallback.offer!!.versionCode)
        assertEquals(betaVersion, betaFallback.offer!!.release.version)
        assertEquals(3, visited.count { it.startsWith("https://api.github.com/") })
        val stableAgain = client.checkDetailed(candidate, false, UpdateRequest())
        assertEquals(40L, stableAgain.offer!!.versionCode)
        assertEquals(3, visited.count { it.startsWith("https://api.github.com/") })

        clock += 61_000
        failApi = false
        val beta = client.checkDetailed(candidate, true, UpdateRequest())
        assertEquals(41L, beta.offer!!.versionCode)
        assertEquals(betaVersion, beta.offer!!.release.version)
        assertEquals(4, visited.count { it.startsWith("https://api.github.com/") })
    }

    @Test fun concurrentChecksShareSingleNetworkRequestPerChannel() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lock = Any()
        var apiCalls = 0
        val client = github { request ->
            if (request.url.host == "api.github.com") {
                synchronized(lock) { apiCalls++ }
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                response(request, 200, JSONArray().put(release(version = "0.0.12")).toString())
            } else error("Unexpected request ${request.url}")
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val candidate = installed.copy(versionName = "0.0.12", versionCode = 40)
            val first = pool.submit<UpdateOffer?> { client.check(candidate, false, UpdateRequest()) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = pool.submit<UpdateOffer?> { client.check(candidate, false, UpdateRequest()) }
            release.countDown()
            assertNull(first.get(10, TimeUnit.SECONDS))
            assertNull(second.get(10, TimeUnit.SECONDS))
            assertEquals(1, apiCalls)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun cancelledMetadataFetchDoesNotCommitAnyCache() {
        val version = "0.0.12"
        val apk = "InterviewAssistantAndroid-$version.apk"
        val apkSha = "a".repeat(64)
        val info = makeBuildInfo(version, 40, apkSha)
        val candidateRelease = releaseWithId(301, version, assets = listOf(
            asset(version, apk, 400, apkSha),
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
        ))
        val candidate = installed.copy(versionName = "0.0.11", versionCode = 39)
        var apiCalls = 0
        var metadataCalls = 0
        var cancelOnMetadata: UpdateRequest? = null
        val client = github { request ->
            when (request.url.pathSegments.last()) {
                "releases" -> {
                    apiCalls++
                    response(request, 200, JSONArray().put(candidateRelease).toString())
                }
                "build-info.txt" -> {
                    metadataCalls++
                    cancelOnMetadata?.cancel()
                    response(request, 200, info)
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val cancelled = UpdateRequest()
        cancelOnMetadata = cancelled
        assertThrows(CancellationException::class.java) { client.checkDetailed(candidate, false, cancelled) }
        assertEquals(1, apiCalls)
        assertEquals(1, metadataCalls)

        cancelOnMetadata = null
        val offer = client.checkDetailed(candidate, false, UpdateRequest()).offer!!
        assertEquals(40L, offer.versionCode)
        assertEquals(2, apiCalls)
        assertEquals(2, metadataCalls)

        val again = client.checkDetailed(candidate, false, UpdateRequest()).offer!!
        assertEquals(40L, again.versionCode)
        assertEquals(2, apiCalls)
        assertEquals(2, metadataCalls)
    }

    @Test fun cancelBeforeCommitWinsAtomicallyAndNormalCommitStillCaches() {
        val version = "0.0.12"
        val candidate = installed.copy(versionName = "0.0.11", versionCode = 39)
        var apiCalls = 0
        val client = github { request ->
            apiCalls++
            response(request, 200, JSONArray().put(release(version)).toString())
        }
        val cancelled = UpdateRequest()
        var outcome: UpdateCheckResult? = null
        var error: Throwable? = null
        val worker = Thread {
            try {
                outcome = client.checkDetailed(candidate, false, cancelled)
            } catch (failure: Throwable) {
                error = failure
            }
        }.apply { isDaemon = true }
        synchronized(cancelled) {
            worker.start()
            awaitBlockedOnCommit(worker)
            cancelled.cancel()
        }
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNull(outcome)
        assertTrue(error is CancellationException)
        assertEquals(1, apiCalls)

        val normal = client.checkDetailed(candidate, false, UpdateRequest())
        assertEquals(version, normal.offer!!.release.version)
        assertEquals(2, apiCalls)
        val cached = client.checkDetailed(candidate, false, UpdateRequest())
        assertEquals(version, cached.offer!!.release.version)
        assertEquals(2, apiCalls)
    }

    @Test fun cancelBeforeCommitReleasesWinsAtomicallyAndNormalErrorPathStillCachesReleases() {
        val version = "0.0.12"
        val info = makeBuildInfo(version, 40, "a".repeat(64))
        val candidateRelease = releaseWithId(402, version, assets = listOf(
            asset(version, "build-info.txt", info.length, sha256(info.toByteArray())),
        ))
        val candidate = installed.copy(versionName = "0.0.11", versionCode = 39)
        var apiCalls = 0
        var metadataCalls = 0
        val client = github { request ->
            when (request.url.pathSegments.last()) {
                "releases" -> {
                    apiCalls++
                    response(request, 200, JSONArray().put(candidateRelease).toString())
                }
                "build-info.txt" -> {
                    metadataCalls++
                    response(request, 500, "")
                }
                else -> error("Unexpected request ${request.url}")
            }
        }
        val cancelled = UpdateRequest()
        var outcome: UpdateCheckResult? = null
        var error: Throwable? = null
        val worker = Thread {
            try {
                outcome = client.checkDetailed(candidate, false, cancelled)
            } catch (failure: Throwable) {
                error = failure
            }
        }.apply { isDaemon = true }
        synchronized(cancelled) {
            worker.start()
            awaitBlockedOnCommit(worker)
            cancelled.cancel()
        }
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNull(outcome)
        assertTrue(error is CancellationException)
        assertEquals(1, apiCalls)
        assertEquals(1, metadataCalls)

        val failure = assertThrows(UpdateFailure::class.java) {
            client.checkDetailed(candidate, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.GENERIC, failure.kind)
        assertEquals(2, apiCalls)
        assertEquals(2, metadataCalls)

        val cachedFailure = assertThrows(UpdateFailure::class.java) {
            client.checkDetailed(candidate, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.GENERIC, cachedFailure.kind)
        assertEquals(2, apiCalls)
        assertEquals(3, metadataCalls)
    }

    @Test fun persistedCooldownAppliesToNewUpdaterInstance() {
        val clock = 1_700_000_000_000L
        val store = MemoryCooldownStore()
        var calls = 0
        val limited = githubWith(now = { clock }, cooldowns = store) { request ->
            calls++
            response(request, 429, "", "Retry-After" to "90")
        }
        assertThrows(UpdateFailure::class.java) { limited.checkDetailed(installed, true, UpdateRequest()) }
        assertEquals(2, calls)
        assertEquals(clock + 90_000, store.apiRetryAt())
        assertEquals(clock + 90_000, store.assetRetryAt())
        val next = githubWith(now = { clock + 10_000 }, cooldowns = store) { request ->
            calls++
            response(request, 200, "[]")
        }
        val failure = assertThrows(UpdateFailure::class.java) { next.checkDetailed(installed, true, UpdateRequest()) }
        assertTrue(failure.message!!.contains("限流"))
        assertEquals(clock + 90_000, failure.retryAt)
        assertEquals(2, calls)
    }

    @Test fun latestRedirectAndAtomParsingAreStrictlyOfficial() {
        val source = UpdatePolicy.latestReleaseUrl()
        val target = UpdatePolicy.releaseTagUrl("v0.0.12")
        assertEquals("v0.0.12", UpdatePolicy.latestReleaseTag(source, target))
        assertNull(UpdatePolicy.latestReleaseTag(source, "https://evil.example/${UpdatePolicy.REPOSITORY}/releases/tag/v0.0.12".toHttpUrl()))
        assertNull(UpdatePolicy.latestReleaseTag(source, "https://github.com/other/repo/releases/tag/v0.0.12".toHttpUrl()))
        assertNull(UpdatePolicy.latestReleaseTag(source, "https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v0.0.12/build-info.txt".toHttpUrl()))
        assertNull(UpdatePolicy.latestReleaseTag(source, "http://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/v0.0.12".toHttpUrl()))
        assertNull(UpdatePolicy.latestReleaseTag(source, "https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/v0.0.12?x=1".toHttpUrl()))
        assertNull(UpdatePolicy.latestReleaseTag("https://evil.example/${UpdatePolicy.REPOSITORY}/releases/latest".toHttpUrl(), target))
        assertNull(UpdatePolicy.officialReleaseTag(UpdatePolicy.releaseTagUrl("not-a-version")))
        assertEquals(false, UpdatePolicy.isPrereleaseTag("v0.0.12"))
        assertEquals(true, UpdatePolicy.isPrereleaseTag("v0.0.13-beta.1"))
        assertNull(UpdatePolicy.isPrereleaseTag("v0.0"))

        val xml = makeAtom(AtomFixture(
            "v0.0.12", title = "Custom title", published = "2026-12-20T12:00:00Z",
            notesHtml = "<p>Hello &amp; <strong>world</strong></p><p>Line &#x4E2D;</p>",
        ))
        val parsed = UpdatePolicy.releasesAtom(xml)!!.single()
        assertEquals("v0.0.12", parsed.tag)
        assertEquals("Custom title", parsed.title)
        assertEquals("2026-12-20T12:00:00Z", parsed.publishedAt)
        assertTrue(parsed.notes.contains("Hello & world"))
        assertTrue(parsed.notes.contains("Line 中"))
        assertFalse(parsed.notes.contains("<"))

        val xxe = "<?xml version=\"1.0\"?><!DOCTYPE feed [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" +
            "<feed xmlns=\"http://www.w3.org/2005/Atom\"><entry><title>&xxe;</title></entry></feed>"
        assertNull(UpdatePolicy.releasesAtom(xxe))
        assertNull(UpdatePolicy.releasesAtom("<!ENTITY xxe SYSTEM \"file:///etc/passwd\">"))
        assertNull(UpdatePolicy.releasesAtom("<feed xmlns=\"http://www.w3.org/2005/Atom\"><entry>"))
        assertNull(UpdatePolicy.releasesAtom("<notfeed xmlns=\"http://www.w3.org/2005/Atom\"/>"))
        assertNull(UpdatePolicy.releasesAtom(xml.replace("http://www.w3.org/2005/Atom", "http://example.com/atom")))
        assertNull(UpdatePolicy.releasesAtom(makeAtom(AtomFixture(
            "v0.0.12", link = "https://evil.example/${UpdatePolicy.REPOSITORY}/releases/tag/v0.0.12",
        ))))
        assertNull(UpdatePolicy.releasesAtom(xml.replace(
            "</entry>",
            "<link rel=\"alternate\" type=\"text/html\" href=\"https://evil.example/x\"/></entry>",
        )))
        assertNull(UpdatePolicy.releasesAtom(xml.replace(
            "<published>2026-12-20T12:00:00Z</published>", "<published>not-a-date</published>",
        )))
        assertNull(UpdatePolicy.releasesAtom(makeAtom(AtomFixture("v0.0.12"), AtomFixture("v0.0.12"))))
        assertNull(UpdatePolicy.releasesAtom(xml.replace(
            "<content type=\"html\">", "<content type=\"html\" src=\"https://evil.example/x\">",
        )))
    }

    @Test fun officialFallbackRejectsMaliciousAtomNon302LatestAndMissingEntries() {
        val malicious = FallbackServer(
            atomText = "<!DOCTYPE feed [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>" +
                "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>bad</title></feed>",
        )
        val maliciousFailure = assertThrows(UpdateFailure::class.java) {
            malicious.client.checkDetailed(malicious.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, maliciousFailure.kind)
        assertTrue(malicious.requests.none { it.url.encodedPath.endsWith("build-info.txt") })

        val non302 = FallbackServer(override = { request ->
            if (request.url.encodedPath.endsWith("/releases/latest")) response(request, 200, "") else null
        })
        val non302Failure = assertThrows(UpdateFailure::class.java) {
            non302.client.checkDetailed(non302.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, non302Failure.kind)
        assertTrue(non302.requests.none { it.url.encodedPath.endsWith("/releases.atom") })

        val missingEntry = FallbackServer(
            latestTag = "v0.0.12", atomText = makeAtom(AtomFixture("v0.0.11")),
        )
        val missingFailure = assertThrows(UpdateFailure::class.java) {
            missingEntry.client.checkDetailed(missingEntry.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, missingFailure.kind)
        assertTrue(missingEntry.requests.none { it.url.encodedPath.endsWith("build-info.txt") })

        val prereleaseLatest = FallbackServer(
            latestTag = "v0.0.13-beta.1",
            atomText = makeAtom(AtomFixture("v0.0.13-beta.1"), AtomFixture("v0.0.12")),
        )
        val prereleaseFailure = assertThrows(UpdateFailure::class.java) {
            prereleaseLatest.client.checkDetailed(prereleaseLatest.installed, false, UpdateRequest())
        }
        assertEquals(UpdateFailureKind.FALLBACK_INVALID, prereleaseFailure.kind)
        assertTrue(prereleaseLatest.requests.none { it.url.encodedPath.endsWith("/releases.atom") })
    }

    @Test fun parsesStableBuildInfoAndRestrictsRedirects() {
        val version = "0.0.12"
        val sha = "a".repeat(64)
        val info = makeBuildInfo(version, 40, sha)
        val parsed = UpdatePolicy.stableBuildInfo(info)!!
        assertEquals("v$version", parsed.tag)
        assertEquals(version, parsed.version)
        assertEquals(40L, parsed.versionCode)
        assertEquals("InterviewAssistantAndroid-$version.apk", parsed.apkName)
        assertEquals(sha, parsed.apkSha256)
        assertEquals(sha, UpdatePolicy.stableBuildInfo(makeBuildInfo(version, 40, sha.uppercase()))!!.apkSha256)
        assertNull(UpdatePolicy.stableBuildInfo(info.replace("prerelease: false", "prerelease: true")))
        assertNull(UpdatePolicy.stableBuildInfo(info.replace("repository: ${UpdatePolicy.REPOSITORY}", "repository: evil/repo")))
        assertNull(UpdatePolicy.stableBuildInfo(info.replace("tag: v$version", "tag: v0.0.13")))
        assertNull(UpdatePolicy.stableBuildInfo(info.replace("apk_sha256: $sha", "apk_sha256: not-a-hash")))
        assertNull(UpdatePolicy.stableBuildInfo(info + "version_code: 40\n"))
        val latest = UpdatePolicy.latestDownloadUrl("build-info.txt")
        val fixed = "https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v$version/build-info.txt".toHttpUrl()
        val assetUrl = "https://release-assets.githubusercontent.com/github-production-release-asset/1483237835/3d77a1c1-20a3-4a1e-801a-9491f7badc5b?file=x".toHttpUrl()
        assertTrue(UpdatePolicy.trustedDownloadRedirect(latest, fixed, "build-info.txt"))
        assertFalse(UpdatePolicy.trustedDownloadRedirect(latest, fixed, "SHA256SUMS.txt"))
        assertFalse(UpdatePolicy.trustedDownloadRedirect(
            latest, "https://github.com/other/repo/releases/download/v$version/build-info.txt".toHttpUrl(), "build-info.txt",
        ))
        assertTrue(UpdatePolicy.trustedDownloadRedirect(fixed, assetUrl, "build-info.txt"))
        assertFalse(UpdatePolicy.trustedDownloadRedirect(fixed, "https://evil.example/file".toHttpUrl(), "build-info.txt"))
    }

    @Test fun rejectsTamperedOrOversizedReleaseMetadata() {
        val version = "0.0.5"
        val apk = "InterviewAssistantAndroid-$version.apk"
        val apkSha = "a".repeat(64)
        val info = makeBuildInfo(version, 24, apkSha)
        val wrongDigestRelease = releaseWithId(90, version, assets = listOf(
            asset(version, apk, 400, apkSha),
            asset(version, "build-info.txt", info.length, "f".repeat(64)),
        ))
        val digestClient = github { request ->
            response(request, 200, when (request.url.pathSegments.last()) {
                "releases" -> JSONArray().put(wrongDigestRelease).toString()
                "build-info.txt" -> info
                else -> error("Unexpected request ${request.url}")
            })
        }
        val digestFailure = assertThrows(IllegalStateException::class.java) {
            digestClient.check(installed.copy(versionName = "0.0.4", versionCode = 23), false, UpdateRequest())
        }
        assertTrue(digestFailure.message!!.contains("摘要不符"))

        val wrongSizeRelease = releaseWithId(91, version, assets = listOf(
            asset(version, apk, 400, apkSha),
            asset(version, "build-info.txt", info.length + 1, sha256(info.toByteArray())),
        ))
        val sizeClient = github { request ->
            response(request, 200, when (request.url.pathSegments.last()) {
                "releases" -> JSONArray().put(wrongSizeRelease).toString()
                "build-info.txt" -> info
                else -> error("Unexpected request ${request.url}")
            })
        }
        val sizeFailure = assertThrows(IllegalStateException::class.java) {
            sizeClient.check(installed.copy(versionName = "0.0.4", versionCode = 23), false, UpdateRequest())
        }
        assertTrue(sizeFailure.message!!.contains("大小不符"))

        val oversizedServer = FallbackServer(override = { request ->
            if (request.url.queryParameter("file") == "build-info.txt") {
                response(request, 200, "x".repeat((UpdatePolicy.MAX_METADATA_BYTES + 1).toInt()))
            } else null
        })
        val oversizedFailure = assertThrows(IllegalStateException::class.java) {
            oversizedServer.client.checkDetailed(oversizedServer.installed, false, UpdateRequest())
        }
        assertTrue(oversizedFailure.message!!.contains("过大"))
    }

    private val installed = UpdateApkIdentity(UpdatePolicy.PACKAGE_NAME, 23, "0.0.4", setOf("installed"))

    private fun release(version: String, prerelease: Boolean = false, assets: List<JSONObject> = emptyList()) =
        releaseWithId(1234, version, prerelease, assets)

    private fun releaseWithId(
        id: Long, version: String, prerelease: Boolean = false, assets: List<JSONObject> = emptyList(),
    ) = JSONObject().put("id", id).put("tag_name", "v$version").put("draft", false).put("prerelease", prerelease)
        .put("body", "Plain update notes").put("assets", JSONArray(assets))

    private fun asset(version: String, name: String, size: Int, sha: String?) = JSONObject()
        .put("id", name.hashCode().toLong() and 0xffffffffL).put("name", name).put("size", size).put("state", "uploaded")
        .put("browser_download_url", "https://github.com/${UpdatePolicy.REPOSITORY}/releases/download/v$version/$name")
        .put("digest", sha?.let { "sha256:$it" } ?: JSONObject.NULL)

    private fun awaitBlockedOnCommit(worker: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (worker.state == Thread.State.BLOCKED) return
            if (!worker.isAlive) break
            Thread.sleep(2)
        }
        throw AssertionError("Check thread did not block on the request commit lock (state=${worker.state})")
    }

    private fun github(response: (Request) -> Response) = githubWith(response = response)

    private fun githubWith(
        now: () -> Long = System::currentTimeMillis,
        cooldowns: UpdateCooldownStore? = null,
        response: (Request) -> Response,
    ) = GitHubUpdates(
        calls = OkHttpClient.Builder().followRedirects(false).addInterceptor { response(it.request()) }.build(),
        now = now, cooldowns = cooldowns,
    )

    private fun response(request: Request, status: Int, body: String, vararg headers: Pair<String, String>) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
            .body(body.toResponseBody()).apply { headers.forEach { (key, value) -> header(key, value) } }.build()

    private class MemoryCooldownStore : UpdateCooldownStore {
        private var api = 0L
        private var asset = 0L
        override fun apiRetryAt() = api
        override fun assetRetryAt() = asset
        override fun saveApiRetryAt(at: Long) { api = at }
        override fun saveAssetRetryAt(at: Long) { asset = at }
    }

    private inner class FallbackServer(
        val version: String = "0.0.12",
        val code: Long = 40,
        val installed: UpdateApkIdentity = UpdateApkIdentity(UpdatePolicy.PACKAGE_NAME, 39, "0.0.11", setOf("installed")),
        val standardBytes: ByteArray = "synthetic standard APK".toByteArray(),
        val offlineBytes: ByteArray? = "synthetic offline APK".toByteArray(),
        val buildInfoText: String = makeBuildInfo(version, code, sha256(standardBytes)),
        val sumsText: String = makeSums(version, sha256(standardBytes), offlineBytes?.let { sha256(it) }),
        val latestTag: String? = "v$version",
        val atomText: String = makeAtom(AtomFixture("v$version")),
        val apiResponse: (Request) -> Response = { request ->
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(429).message("Fixture")
                .header("Retry-After", "120").body("".toResponseBody()).build()
        },
        val now: () -> Long = System::currentTimeMillis,
        val cooldowns: UpdateCooldownStore? = null,
        val override: (Request) -> Response? = { null },
    ) {
        val standardName = "InterviewAssistantAndroid-$version.apk"
        val offlineName = "InterviewAssistantAndroid-$version-offline.apk"
        val visited = mutableListOf<String>()
        val requests = mutableListOf<Request>()
        var apiCalls = 0
        val client = githubWith(now = now, cooldowns = cooldowns) { request ->
            requests += request
            visited += "${request.method} ${request.url}"
            override(request)?.let { return@githubWith it }
            when {
                request.url.host == "api.github.com" -> {
                    apiCalls++
                    apiResponse(request)
                }
                request.url.host == "github.com" -> {
                    val path = request.url.encodedPath
                    when {
                        path == "/${UpdatePolicy.REPOSITORY}/releases/latest" -> latestTag?.let { tag ->
                            response(request, 302, "", "Location" to "https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/$tag")
                        } ?: response(request, 404, "")
                        path == "/${UpdatePolicy.REPOSITORY}/releases.atom" -> response(request, 200, atomText)
                        path.endsWith("/releases/download/v$version/build-info.txt") ->
                            response(request, 302, "", "Location" to assetUrl("build-info.txt"))
                        path.endsWith("/releases/download/v$version/SHA256SUMS.txt") ->
                            response(request, 302, "", "Location" to assetUrl("SHA256SUMS.txt"))
                        path.endsWith("/releases/download/v$version/$standardName") ->
                            response(request, 302, "", "Location" to assetUrl(standardName))
                        offlineBytes != null && path.endsWith("/releases/download/v$version/$offlineName") ->
                            response(request, 302, "", "Location" to assetUrl(offlineName))
                        else -> response(request, 404, "")
                    }
                }
                request.url.host == "release-assets.githubusercontent.com" -> {
                    val file = request.url.queryParameter("file")
                    when {
                        file == "build-info.txt" -> response(request, 200, buildInfoText)
                        file == "SHA256SUMS.txt" -> response(request, 200, sumsText)
                        file == standardName && request.method == "HEAD" -> headResponse(request, standardBytes.size)
                        file == standardName -> bytesResponse(request, standardBytes)
                        file == offlineName && offlineBytes != null && request.method == "HEAD" -> headResponse(request, offlineBytes.size)
                        file == offlineName && offlineBytes != null -> bytesResponse(request, offlineBytes)
                        else -> response(request, 404, "")
                    }
                }
                else -> response(request, 404, "")
            }
        }

        private fun assetUrl(file: String) =
            "https://release-assets.githubusercontent.com/github-production-release-asset/1483237835/3d77a1c1-20a3-4a1e-801a-9491f7badc5b?file=$file"

        private fun headResponse(request: Request, size: Int) = Response.Builder().request(request)
            .protocol(Protocol.HTTP_1_1).code(200).message("Fixture").header("Content-Length", size.toString())
            .body(ByteArray(0).toResponseBody()).build()

        private fun bytesResponse(request: Request, bytes: ByteArray) = Response.Builder().request(request)
            .protocol(Protocol.HTTP_1_1).code(200).message("Fixture").body(bytes.toResponseBody()).build()
    }
}

private data class AtomFixture(
    val tag: String,
    val title: String = tag,
    val published: String = "2026-12-20T12:00:00Z",
    val notesHtml: String = "<p>Plain update notes</p>",
    val link: String = "https://github.com/${UpdatePolicy.REPOSITORY}/releases/tag/$tag",
)

private fun makeAtom(vararg entries: AtomFixture): String = buildString {
    append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    append("<feed xmlns=\"http://www.w3.org/2005/Atom\">\n")
    append("<title>Release notes from InterviewAssistantAndroid</title>\n")
    entries.forEach { entry ->
        append("<entry>\n")
        append("<id>tag:github.com,2008:Repository/1483237835/${escapeXml(entry.tag)}</id>\n")
        append("<updated>${escapeXml(entry.published)}</updated>\n")
        append("<link rel=\"alternate\" type=\"text/html\" href=\"${escapeXml(entry.link)}\"/>\n")
        append("<title>${escapeXml(entry.title)}</title>\n")
        append("<published>${escapeXml(entry.published)}</published>\n")
        append("<content type=\"html\">${escapeXml(entry.notesHtml)}</content>\n")
        append("</entry>\n")
    }
    append("</feed>\n")
}

private fun escapeXml(value: String): String = value
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&apos;")


private fun makeBuildInfo(
    version: String, code: Long, apkSha: String, prerelease: Boolean = false, repository: String = UpdatePolicy.REPOSITORY,
) = buildString {
    appendLine("repository: $repository")
    appendLine("tag: v$version")
    appendLine("commit: 5666302c69310e5244cffcff3516317a6fda33ed")
    appendLine("version_name: $version")
    appendLine("version_code: $code")
    appendLine("prerelease: $prerelease")
    appendLine("apk: InterviewAssistantAndroid-$version.apk")
    appendLine("apk_sha256: $apkSha")
}

private fun makeSums(version: String, standardSha: String, offlineSha: String?): String = buildString {
    append("$standardSha  InterviewAssistantAndroid-$version.apk\n")
    if (offlineSha != null) append("$offlineSha  InterviewAssistantAndroid-$version-offline.apk\n")
}
