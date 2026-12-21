package com.interviewassistant.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.coroutineContext

internal sealed interface KnowledgeHttpResult {
    data class Success(
        val statusCode: Int,
        val body: String,
        val contentType: String = "",
        val location: String = "",
    ) : KnowledgeHttpResult

    data class Failure(
        val reason: KnowledgeImportFailure,
        val httpStatus: Int? = null,
    ) : KnowledgeHttpResult
}

internal sealed interface KnowledgeHttpBytesResult {
    data class Success(
        val statusCode: Int,
        val bytes: ByteArray,
        val contentType: String = "",
        val location: String = "",
    ) : KnowledgeHttpBytesResult

    data class Failure(
        val reason: KnowledgeImportFailure,
        val httpStatus: Int? = null,
    ) : KnowledgeHttpBytesResult
}

internal interface KnowledgeHttpClient {
    suspend fun get(url: String, maxBytes: Int, accept: String? = null): KnowledgeHttpResult

    /**
     * Fetches a bounded binary response body. Clients that support binary downloads (notably
     * [OfficialRecommendedKnowledgeHttpClient]) override this to stream raw bytes without any
     * UTF-8 decoding. The default keeps lightweight text-only test doubles source-compatible.
     */
    suspend fun getBytes(url: String, maxBytes: Int, accept: String? = null): KnowledgeHttpBytesResult =
        when (val result = get(url, maxBytes, accept)) {
            is KnowledgeHttpResult.Failure -> KnowledgeHttpBytesResult.Failure(result.reason, result.httpStatus)
            is KnowledgeHttpResult.Success -> KnowledgeHttpBytesResult.Success(
                statusCode = result.statusCode,
                bytes = if (result.statusCode in 200..299) result.body.toByteArray(Charsets.UTF_8) else ByteArray(0),
                contentType = result.contentType,
                location = result.location,
            )
        }
}

internal class PublicOnlyKnowledgeDns(
    private val resolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = try {
            resolver(hostname)
        } catch (error: UnknownHostException) {
            throw error
        } catch (_: Exception) {
            throw UnknownHostException("无法解析主机：$hostname")
        }
        if (addresses.isEmpty()) throw UnknownHostException("主机没有可用地址：$hostname")
        if (addresses.any { !isPublicAddress(it) }) {
            throw UnknownHostException("拒绝连接非公网地址：$hostname")
        }
        return addresses
    }

    companion object {
        fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) return false
            val bytes = address.address
            return when (bytes.size) {
                4 -> isPublicIpv4(bytes)
                16 -> isPublicIpv6(bytes)
                else -> false
            }
        }

        private fun u8(byte: Byte): Int = byte.toInt() and 0xff

        private fun u16(high: Byte, low: Byte): Int = (u8(high) shl 8) or u8(low)

        // IPv4 global public unicast allowlist. Reject every IANA IPv4 Special-Purpose Address
        // Registry range (including the entries marked Globally Reachable=True: PCP/TURN/DNS-SD
        // anycast inside 192.0.0.0/24, AS112-v4 192.31.196.0/24, AMT 192.52.193.0/24 and Direct
        // Delegation AS112 Service 192.175.48.0/24), plus multicast, reserved, broadcast and 0/8;
        // only ordinary unicast outside those blocks passes.
        private fun isPublicIpv4(bytes: ByteArray): Boolean {
            val a = u8(bytes[0])
            val b = u8(bytes[1])
            val c = u8(bytes[2])
            if (a == 0 || a >= 224) return false // 0/8 "this network", multicast 224/4, reserved 240/4, broadcast
            if (a == 10 || a == 127) return false // private-use, loopback
            if (a == 100 && b in 64..127) return false // CGNAT 100.64.0.0/10
            if (a == 169 && b == 254) return false // link-local 169.254.0.0/16
            if (a == 172 && b in 16..31) return false // private-use 172.16.0.0/12
            if (a == 192 && b == 0 && c == 0) return false // IETF protocol assignments 192.0.0.0/24
            if (a == 192 && b == 0 && c == 2) return false // TEST-NET-1 192.0.2.0/24
            if (a == 192 && b == 31 && c == 196) return false // special-purpose AS112-v4 192.31.196.0/24
            if (a == 192 && b == 52 && c == 193) return false // special-purpose AMT 192.52.193.0/24
            if (a == 192 && b == 88 && c == 99) return false // deprecated 6to4 relay anycast 192.88.99.0/24
            if (a == 192 && b == 168) return false // private-use 192.168.0.0/16
            if (a == 192 && b == 175 && c == 48) return false // special-purpose Direct Delegation AS112 192.175.48.0/24
            if (a == 198 && (b == 18 || b == 19)) return false // benchmarking 198.18.0.0/15
            if (a == 198 && b == 51 && c == 100) return false // TEST-NET-2 198.51.100.0/24
            if (a == 203 && b == 0 && c == 113) return false // TEST-NET-3 203.0.113.0/24
            return true
        }

        fun isPublicTargetHost(host: String): Boolean {
            val lowered = host.lowercase(Locale.ROOT).trim().trim('[', ']')
            if (lowered.isBlank() || lowered.contains('%') ||
                lowered == "localhost" || lowered.endsWith(".localhost") ||
                lowered.endsWith(".local") || lowered == "localhost."
            ) return false
            if (lowered.contains(':')) {
                return try {
                    // Literal IPv6 (including compressed forms such as ::1 or ::ffff:127.0.0.1)
                    // parses locally without any DNS lookup.
                    isPublicAddress(InetAddress.getByName(lowered))
                } catch (_: Exception) {
                    false
                }
            }
            val ipv4 = parseIpv4(lowered) ?: return true
            val bytes = byteArrayOf(
                ipv4.first.toByte(),
                ipv4.second.toByte(),
                ipv4.third.toByte(),
                ipv4.fourth.toByte(),
            )
            return isPublicAddress(InetAddress.getByAddress(bytes))
        }

        private data class Ipv4Octets(val first: Int, val second: Int, val third: Int, val fourth: Int)

        private fun parseIpv4(host: String): Ipv4Octets? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val numbers = parts.map { part ->
                if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
                part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            }
            return Ipv4Octets(numbers[0], numbers[1], numbers[2], numbers[3])
        }

        private data class Ipv6GlobalUnicastPrefix(val networkTop32: Int, val prefixLength: Int) {
            fun contains(top32: Int): Boolean {
                val mask = if (prefixLength == 0) 0 else -1 shl (32 - prefixLength)
                return (top32 and mask) == (networkTop32 and mask)
            }
        }

        // Fail-closed allowlist snapshot of IANA "IPv6 Global Unicast Address Space" (updated
        // 2025-10-10): only explicitly ALLOCATED RIR/IANA global-unicast prefixes are accepted.
        // Anything else is rejected, including unallocated/reserved space inside 2000::/3
        // (2d00::/8, 2e00::/7, 3000::/5, 3800::/6, ...), IETF protocol assignments 2001::/23
        // (Teredo, benchmarking, ORCHIDv2, DETs and protocol anycasts), 6to4 2002::/16,
        // documentation 2001:db8::/32 and 3fff::/20, former 6bone 3ffe::/16, SRv6 5f00::/16,
        // and all transition, translation, private, link-local and multicast ranges.
        // Future IANA allocations require updating this table; unknown space fails closed.
        private val IPV6_GLOBAL_UNICAST_PREFIXES = listOf(
            Ipv6GlobalUnicastPrefix(0x20010200, 23), // 2001:200::/23 APNIC
            Ipv6GlobalUnicastPrefix(0x20010400, 23), // 2001:400::/23 ARIN
            Ipv6GlobalUnicastPrefix(0x20010600, 23), // 2001:600::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20010800, 22), // 2001:800::/22 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20010c00, 23), // 2001:c00::/23 APNIC
            Ipv6GlobalUnicastPrefix(0x20010e00, 23), // 2001:e00::/23 APNIC
            Ipv6GlobalUnicastPrefix(0x20011200, 23), // 2001:1200::/23 LACNIC
            Ipv6GlobalUnicastPrefix(0x20011400, 22), // 2001:1400::/22 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20011800, 23), // 2001:1800::/23 ARIN
            Ipv6GlobalUnicastPrefix(0x20011a00, 23), // 2001:1a00::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20011c00, 22), // 2001:1c00::/22 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20012000, 19), // 2001:2000::/19 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20014000, 23), // 2001:4000::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20014200, 23), // 2001:4200::/23 AFRINIC
            Ipv6GlobalUnicastPrefix(0x20014400, 23), // 2001:4400::/23 APNIC
            Ipv6GlobalUnicastPrefix(0x20014600, 23), // 2001:4600::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20014800, 23), // 2001:4800::/23 ARIN
            Ipv6GlobalUnicastPrefix(0x20014a00, 23), // 2001:4a00::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20014c00, 23), // 2001:4c00::/23 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20015000, 20), // 2001:5000::/20 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x20018000, 19), // 2001:8000::/19 APNIC
            Ipv6GlobalUnicastPrefix(0x2001a000, 20), // 2001:a000::/20 APNIC
            Ipv6GlobalUnicastPrefix(0x2001b000, 20), // 2001:b000::/20 APNIC
            Ipv6GlobalUnicastPrefix(0x20030000, 18), // 2003::/18 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x24000000, 12), // 2400::/12 APNIC
            Ipv6GlobalUnicastPrefix(0x24100000, 12), // 2410::/12 APNIC
            Ipv6GlobalUnicastPrefix(0x26000000, 12), // 2600::/12 ARIN
            Ipv6GlobalUnicastPrefix(0x26100000, 23), // 2610::/23 ARIN
            Ipv6GlobalUnicastPrefix(0x26200000, 23), // 2620::/23 ARIN
            Ipv6GlobalUnicastPrefix(0x26300000, 12), // 2630::/12 ARIN
            Ipv6GlobalUnicastPrefix(0x28000000, 12), // 2800::/12 LACNIC
            Ipv6GlobalUnicastPrefix(0x2a000000, 12), // 2a00::/12 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x2a100000, 12), // 2a10::/12 RIPE NCC
            Ipv6GlobalUnicastPrefix(0x2c000000, 12), // 2c00::/12 AFRINIC
        )

        private fun isPublicIpv6(bytes: ByteArray): Boolean {
            require(bytes.size == 16)
            // IPv4-mapped ::ffff:a.b.c.d: validate the embedded IPv4 destination. Byte.toInt()
            // sign-extends 0xff to -1, so use unsigned byte comparisons here and in the IPv4
            // checks (the prior 0x0f/0xff signed comparison produced false positives).
            if ((0 until 10).all { bytes[it].toInt() == 0 } &&
                u8(bytes[10]) == 0xff && u8(bytes[11]) == 0xff
            ) {
                return isPublicIpv4(bytes.copyOfRange(12, 16))
            }
            val first = u16(bytes[0], bytes[1])
            // Only the 2000::/3 global-unicast address space is eligible, and within it only
            // prefixes explicitly present in the IANA allocation allowlist above.
            if ((first and 0xe000) != 0x2000) return false
            val top32 = (first shl 16) or u16(bytes[2], bytes[3])
            if (IPV6_GLOBAL_UNICAST_PREFIXES.none { it.contains(top32) }) return false
            // 2001:db8::/32 documentation lies inside 2001:c00::/23 but is never a public target.
            if (first == 0x2001 && u16(bytes[2], bytes[3]) == 0x0db8) return false
            return true
        }
    }
}

// InterruptedIOException (but not SocketTimeoutException) is a non-retryable IOException in
// OkHttp's RetryAndFollowUpInterceptor, so an unsafe proxy selection fails immediately instead of
// spinning until callTimeout.
internal class KnowledgeProxyBlockedException(message: String) : InterruptedIOException(message)

/**
 * Wraps the ambient/system proxy policy without overriding it. Direct selections remain direct;
 * any configured proxy fails closed before connecting because a proxy resolves and reaches the
 * target itself and the client cannot verify its actual IP is public. The single exception is the
 * fixed official recommended question-bank repository over HTTPS (see
 * [KnowledgeProxyPolicy.isOfficialRecommendedUpdateUrl]): its host and repository path are
 * compile-time constants, TLS still authenticates the official host, and no user-controlled host
 * or non-official repository path can reach the proxy. Generic imports and redirect hops remain
 * fail-closed.
 */
internal class DirectOnlyKnowledgeProxySelector(
    private val delegate: ProxySelector,
) : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) throw KnowledgeProxyBlockedException(PROXY_UNVERIFIABLE_MESSAGE)
        val selected = try {
            delegate.select(uri)
        } catch (error: KnowledgeProxyBlockedException) {
            throw error
        } catch (_: Exception) {
            throw KnowledgeProxyBlockedException(PROXY_UNVERIFIABLE_MESSAGE)
        }
        if (selected.isNullOrEmpty()) {
            throw KnowledgeProxyBlockedException(PROXY_UNVERIFIABLE_MESSAGE)
        }
        if (selected.all { it.type() == Proxy.Type.DIRECT }) {
            return listOf(Proxy.NO_PROXY)
        }
        val officialRecommendedHttps = uri.toHttpUrlOrNull()
            ?.let(KnowledgeProxyPolicy::isOfficialRecommendedUpdateUrl) == true
        if (officialRecommendedHttps && selected.all { it.type() == Proxy.Type.HTTP }) {
            return selected
        }
        throw KnowledgeProxyBlockedException(PROXY_UNVERIFIABLE_MESSAGE)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        try {
            delegate.connectFailed(uri, sa, ioe)
        } catch (_: Exception) {
            // Preserve the original connection failure; never mask it with selector bookkeeping.
        }
    }
}

internal object KnowledgeProxyPolicy {
    private val officialCommitPattern = Regex("[0-9a-f]{40}")

    /**
     * Fixed compile-time allowlist for the built-in recommended question bank. Only the exact
     * HTTPS endpoints used by [GitHubRecommendedKnowledgeRemoteFetcher] (the official smart Git
     * HTTP `info/refs` advertisement for `main` and the fixed-commit `codeload` ZIP archive) may
     * use the ambient system HTTP proxy. No user-controlled host, repository path or query can
     * reach the proxy, and TLS certificate validation still authenticates the official GitHub
     * hostname.
     */
    fun isOfficialRecommendedUpdateUrl(url: HttpUrl): Boolean {
        if (url.scheme != "https" || url.port != 443) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
        val repo = RecommendedKnowledgeBank.REPOSITORY_FULL_NAME
        return when (url.host) {
            "github.com" ->
                url.encodedPath == "/$repo.git/info/refs" &&
                    url.encodedQuery == "service=git-upload-pack"
            "codeload.github.com" -> {
                val prefix = "/$repo/zip/"
                url.encodedQuery == null &&
                    url.encodedPath.startsWith(prefix) &&
                    officialCommitPattern.matches(url.encodedPath.removePrefix(prefix))
            }
            else -> false
        }
    }

    /** Returns an explicit refusal reason when the ambient proxy route cannot be verified. */
    fun blockMessage(client: OkHttpClient, url: HttpUrl): String? {
        val explicitProxy = client.proxy
        if (explicitProxy != null) {
            return if (explicitProxy.type() == Proxy.Type.DIRECT) null else PROXY_UNVERIFIABLE_MESSAGE
        }
        val uri = try {
            URI(url.toString())
        } catch (_: Exception) {
            return PROXY_UNVERIFIABLE_MESSAGE
        }
        val selected = try {
            client.proxySelector.select(uri)
        } catch (_: KnowledgeProxyBlockedException) {
            return PROXY_UNVERIFIABLE_MESSAGE
        } catch (_: Exception) {
            return PROXY_UNVERIFIABLE_MESSAGE
        }
        if (selected.isNullOrEmpty()) {
            return PROXY_UNVERIFIABLE_MESSAGE
        }
        if (selected.all { it.type() == Proxy.Type.DIRECT }) {
            return null
        }
        if (isOfficialRecommendedUpdateUrl(url) && selected.all { it.type() == Proxy.Type.HTTP }) {
            return null
        }
        return PROXY_UNVERIFIABLE_MESSAGE
    }

    private fun Throwable?.isKnowledgeProxyBlocked(): Boolean {
        var current = this
        while (current != null) {
            if (current is KnowledgeProxyBlockedException) return true
            current = current.cause
        }
        return false
    }

    internal fun isProxyBlocked(error: Throwable): Boolean = (error as Throwable?).isKnowledgeProxyBlocked()
}

internal const val PROXY_UNVERIFIABLE_MESSAGE =
    "检测到系统代理配置；经代理访问时客户端无法验证实际连接目标是否为公网地址，已拒绝导入且未发送请求。请关闭系统代理后重试。"

internal class OkHttpKnowledgeHttpClient(
    private val client: OkHttpClient = defaultClient,
) : KnowledgeHttpClient {
    override suspend fun get(url: String, maxBytes: Int, accept: String?): KnowledgeHttpResult {
        val request = buildGetRequest(url, accept) ?: return KnowledgeHttpResult.Failure(KnowledgeImportFailure.INVALID_INPUT)
        // Preflight the ambient proxy policy for every URL, including each explicit redirect hop.
        if (KnowledgeProxyPolicy.blockMessage(client, request.url) != null) {
            return KnowledgeHttpResult.Failure(KnowledgeImportFailure.PROXY_UNVERIFIABLE)
        }
        return executeKnowledgeGet(client, request, maxBytes)
    }

    companion object {
        internal fun publicOnlyClientBuilder(
            base: OkHttpClient = InterviewNetwork.client,
        ): OkHttpClient.Builder = base.newBuilder()
            // Respect the ambient/system proxy policy instead of overriding it with Proxy.NO_PROXY.
            // Generic targets fail closed when a proxy is configured; only the fixed official
            // recommended-bank HTTPS endpoints are allowed through the system HTTP proxy.
            .proxySelector(DirectOnlyKnowledgeProxySelector(base.proxySelector))
            // Redirects are resolved explicitly so every hop is validated as a public URL and
            // re-checks the ambient proxy policy.
            .followRedirects(false)
            .followSslRedirects(false)
            // Every direct DNS lookup (including explicitly handled redirect hops) must resolve only
            // to globally routable public addresses, blocking loopback/intranet/link-local rebinding.
            .dns(PublicOnlyKnowledgeDns())
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)

        internal val defaultClient: OkHttpClient = publicOnlyClientBuilder().build()

        internal fun buildGetRequest(url: String, accept: String? = null): Request? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            if (parsed.scheme !in setOf("http", "https") || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                return null
            }
            // OkHttp bypasses Dns for IP-literal hosts, so reject loopback/private/local literals here
            // as well as inside PublicOnlyKnowledgeDns for hostname resolution.
            if (!PublicOnlyKnowledgeDns.isPublicTargetHost(parsed.host)) return null
            val builder = Request.Builder()
                .url(parsed)
                .header("User-Agent", "InterviewAssistantAndroid-LocalKnowledge")
            if (!accept.isNullOrBlank()) builder.header("Accept", accept)
            // Public sources only: never attach Authorization, cookies or user credentials.
            return builder.get().build()
        }
    }
}

/**
 * Dedicated HTTP client for the built-in official recommended question bank only.
 *
 * OkHttp's real [okhttp3.RouteSelector] calls `ProxySelector.select(Address.url.toUri())`, which
 * contains only the root path (for example `https://github.com/`), so the generic importer's
 * path-exact [DirectOnlyKnowledgeProxySelector] and [PublicOnlyKnowledgeDns] cannot be used for the
 * fixed official repository. This client hard-validates the full [Request.url] against the
 * compile-time exact official endpoint allowlist before any network activity (any non-official
 * target returns [KnowledgeImportFailure.INVALID_INPUT] with zero selector/DNS/socket activity),
 * and then uses the standard system network stack from [InterviewNetwork.client] (system default
 * [ProxySelector] and system default [Dns], compatible with HTTP proxies, SOCKS, Clash TUN/Fake-IP
 * and direct connections). Redirects remain disabled, and timeouts/byte limits/archive validation
 * are preserved by [GitHubRecommendedKnowledgeRemoteFetcher]. [getBytes] streams raw binary
 * responses (the codeload ZIP archive) without any text decoding.
 */
internal class OfficialRecommendedKnowledgeHttpClient(
    private val client: OkHttpClient = defaultClient,
) : KnowledgeHttpClient {
    override suspend fun get(url: String, maxBytes: Int, accept: String?): KnowledgeHttpResult {
        val request = buildRequest(url, accept)
            ?: return KnowledgeHttpResult.Failure(KnowledgeImportFailure.INVALID_INPUT)
        // Hard gate before any selector, DNS lookup or socket activity: only exact official
        // recommended-bank endpoints may pass through this dedicated client.
        if (!KnowledgeProxyPolicy.isOfficialRecommendedUpdateUrl(request.url)) {
            return KnowledgeHttpResult.Failure(KnowledgeImportFailure.INVALID_INPUT)
        }
        return executeKnowledgeGet(client, request, maxBytes)
    }

    override suspend fun getBytes(url: String, maxBytes: Int, accept: String?): KnowledgeHttpBytesResult {
        val request = buildRequest(url, accept)
            ?: return KnowledgeHttpBytesResult.Failure(KnowledgeImportFailure.INVALID_INPUT)
        // Same hard gate as get(): reject non-official targets before any network activity.
        if (!KnowledgeProxyPolicy.isOfficialRecommendedUpdateUrl(request.url)) {
            return KnowledgeHttpBytesResult.Failure(KnowledgeImportFailure.INVALID_INPUT)
        }
        return executeKnowledgeGetBytes(client, request, maxBytes)
    }

    companion object {
        internal fun clientBuilder(
            base: OkHttpClient = InterviewNetwork.client,
        ): OkHttpClient.Builder = base.newBuilder()
            // Keep the standard system ProxySelector and system Dns from InterviewNetwork.client.
            // Do NOT install DirectOnlyKnowledgeProxySelector or PublicOnlyKnowledgeDns here.
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)

        internal val defaultClient: OkHttpClient = clientBuilder().build()

        internal fun buildRequest(url: String, accept: String? = null): Request? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https" ||
                parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty()
            ) {
                return null
            }
            val builder = Request.Builder()
                .url(parsed)
                .header("User-Agent", "InterviewAssistantAndroid-LocalKnowledge")
            if (!accept.isNullOrBlank()) builder.header("Accept", accept)
            // Public sources only: never attach Authorization, cookies or user credentials.
            return builder.get().build()
        }
    }
}

private sealed interface RawKnowledgeHttpResult {
    data class Success(
        val statusCode: Int,
        val bytes: ByteArray,
        val contentType: String,
        val location: String,
    ) : RawKnowledgeHttpResult

    data class Failure(
        val reason: KnowledgeImportFailure,
        val httpStatus: Int? = null,
    ) : RawKnowledgeHttpResult
}

private suspend fun executeKnowledgeRequest(
    client: OkHttpClient,
    request: Request,
    maxBytes: Int,
): RawKnowledgeHttpResult = suspendCancellableCoroutine { continuation ->
    val call = client.newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!continuation.isActive) return
            val reason = when {
                KnowledgeProxyPolicy.isProxyBlocked(e) -> KnowledgeImportFailure.PROXY_UNVERIFIABLE
                e is SocketTimeoutException ||
                    (e is InterruptedIOException && e.message?.contains("timeout", ignoreCase = true) == true) ->
                    KnowledgeImportFailure.TIMEOUT
                else -> KnowledgeImportFailure.NETWORK
            }
            continuation.resume(RawKnowledgeHttpResult.Failure(reason))
        }

        override fun onResponse(call: Call, response: Response) {
            response.use { res ->
                if (!continuation.isActive) return
                val contentType = res.header("Content-Type").orEmpty()
                val status = res.code
                val location = res.header("Location").orEmpty()
                if (status !in 200..299) {
                    continuation.resume(
                        RawKnowledgeHttpResult.Success(
                            statusCode = status,
                            bytes = ByteArray(0),
                            contentType = contentType,
                            location = location,
                        ),
                    )
                    return
                }
                val declaredLength = res.header("Content-Length")?.toLongOrNull()
                if (declaredLength != null && declaredLength > maxBytes) {
                    continuation.resume(RawKnowledgeHttpResult.Failure(KnowledgeImportFailure.TOO_LARGE, status))
                    return
                }
                try {
                    val body = res.body
                    if (body == null) {
                        continuation.resume(
                            RawKnowledgeHttpResult.Success(status, ByteArray(0), contentType, location),
                        )
                        return
                    }
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8_192)
                    val input = body.byteStream()
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > maxBytes) {
                            call.cancel()
                            if (continuation.isActive) {
                                continuation.resume(RawKnowledgeHttpResult.Failure(KnowledgeImportFailure.TOO_LARGE, status))
                            }
                            return
                        }
                        output.write(buffer, 0, count)
                    }
                    if (continuation.isActive) {
                        continuation.resume(
                            RawKnowledgeHttpResult.Success(status, output.toByteArray(), contentType, location),
                        )
                    }
                } catch (error: IOException) {
                    if (!continuation.isActive) return
                    val reason = if (error is SocketTimeoutException) KnowledgeImportFailure.TIMEOUT
                    else KnowledgeImportFailure.NETWORK
                    continuation.resume(RawKnowledgeHttpResult.Failure(reason, status))
                } catch (error: Exception) {
                    if (continuation.isActive) {
                        continuation.resume(RawKnowledgeHttpResult.Failure(KnowledgeImportFailure.NETWORK, status))
                    }
                }
            }
        }
    })
}

private suspend fun executeKnowledgeGet(
    client: OkHttpClient,
    request: Request,
    maxBytes: Int,
): KnowledgeHttpResult = when (val raw = executeKnowledgeRequest(client, request, maxBytes)) {
    is RawKnowledgeHttpResult.Failure -> KnowledgeHttpResult.Failure(raw.reason, raw.httpStatus)
    is RawKnowledgeHttpResult.Success -> KnowledgeHttpResult.Success(
        statusCode = raw.statusCode,
        body = if (raw.statusCode in 200..299) raw.bytes.toString(Charsets.UTF_8) else "",
        contentType = raw.contentType,
        location = raw.location,
    )
}

private suspend fun executeKnowledgeGetBytes(
    client: OkHttpClient,
    request: Request,
    maxBytes: Int,
): KnowledgeHttpBytesResult = when (val raw = executeKnowledgeRequest(client, request, maxBytes)) {
    is RawKnowledgeHttpResult.Failure -> KnowledgeHttpBytesResult.Failure(raw.reason, raw.httpStatus)
    is RawKnowledgeHttpResult.Success -> KnowledgeHttpBytesResult.Success(
        statusCode = raw.statusCode,
        bytes = if (raw.statusCode in 200..299) raw.bytes else ByteArray(0),
        contentType = raw.contentType,
        location = raw.location,
    )
}

internal data class GitHubRepoRef(
    val owner: String,
    val repo: String,
    val branch: String? = null,
)

internal data class KnowledgeRemoteImportBatch(
    val documents: List<KnowledgeDocumentDraft>,
    val skippedPaths: List<String> = emptyList(),
)

internal class KnowledgeRemoteImporter(
    private val http: KnowledgeHttpClient,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxFiles: Int = KnowledgeTextLimits.MAX_IMPORT_FILES_GITHUB,
    private val maxFileBytes: Int = KnowledgeTextLimits.MAX_GITHUB_FILE_BYTES,
    private val maxTotalBytes: Int = KnowledgeTextLimits.MAX_GITHUB_TOTAL_BYTES,
) {
    suspend fun importGitHub(rawUrl: String): KnowledgeRemoteImportBatch {
        val ref = parseGitHubUrl(rawUrl)
        coroutineContext.ensureActive()
        val apiBase = "https://api.github.com/repos/${ref.owner}/${ref.repo}"
        val repoJson = fetchGitHubApiJson(apiBase, "GitHub 仓库信息")
        if (repoJson.optBoolean("private", false)) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "仅支持公开 GitHub 仓库，私有仓库不会导入。",
            )
        }
        val repoFullName = repoJson.optString("full_name").ifBlank { "${ref.owner}/${ref.repo}" }
        val defaultBranch = repoJson.optString("default_branch").trim()
        val branch = ref.branch?.takeIf(String::isNotBlank) ?: defaultBranch
        if (branch.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub 仓库响应缺少默认分支。")
        }
        val licenseJson = repoJson.optJSONObject("license")
        val license = licenseJson?.optString("spdx_id").orEmpty().trim()
            .takeUnless { it.isBlank() || it.equals("NOASSERTION", ignoreCase = true) }
            ?: licenseJson?.optString("name").orEmpty().trim()
        val licenseUrl = licenseJson?.optString("url").orEmpty().trim()

        val commitJson = fetchGitHubApiJson(
            "$apiBase/commits/${encodeSegment(branch)}",
            "GitHub 提交信息",
        )
        val commitSha = commitJson.optString("sha").trim().lowercase(Locale.ROOT)
        if (!Regex("[0-9a-f]{40}").matches(commitSha)) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub 提交 SHA 无效，已中止导入。")
        }
        val treeSha = commitJson.optJSONObject("commit")?.optJSONObject("tree")?.optString("sha")
            ?.trim()?.takeIf { Regex("[0-9a-fA-F]{40}").matches(it) } ?: commitSha
        val treeJson = fetchGitHubApiJson(
            "$apiBase/git/trees/$treeSha?recursive=1",
            "GitHub 仓库文件树",
        )
        val tree = treeJson.optJSONArray("tree")
            ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub 文件树响应格式无效。")
        if (tree.length() > 20_000) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.TOO_LARGE,
                "GitHub 文件树超过 20000 条限制，无法完整、安全地筛选 data/ 正式题库。",
            )
        }
        val entries = ArrayList<Pair<String, Long?>>()
        val excludedPaths = ArrayList<String>()
        for (index in 0 until tree.length()) {
            val item = tree.optJSONObject(index) ?: continue
            if (item.optString("type") != "blob") continue
            val path = item.optString("path").trim()
            if (path.isBlank()) continue
            if (isExcludedGitHubPath(path)) {
                excludedPaths.add(path)
                continue
            }
            val size = if (item.has("size")) item.optLong("size").takeIf { it > 0 } else null
            if (size != null && size > maxFileBytes) {
                excludedPaths.add(path)
                continue
            }
            entries.add(path to size)
        }
        val selected = entries
            .sortedWith(compareBy<Pair<String, Long?>> { githubPathPriority(it.first) }
                .thenBy { it.first.length }
                .thenBy { it.first })
            .take(maxFiles)
        if (selected.isEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "仓库中没有找到可导入的公开文本文件。")
        }
        val skippedPaths = ArrayList<String>()
        skippedPaths.addAll(excludedPaths)
        entries.filter { entry -> selected.none { it.first == entry.first } }.forEach { skippedPaths.add(it.first) }
        if (treeContainsPath(tree, "docs/example.json")) skippedPaths.add("docs/example.json")

        val drafts = ArrayList<KnowledgeDocumentDraft>()
        var totalBytes = 0
        for ((index, entry) in selected.withIndex()) {
            val path = entry.first
            coroutineContext.ensureActive()
            val encodedPath = encodePath(path)
            val rawUrl = "https://raw.githubusercontent.com/${ref.owner}/${ref.repo}/$commitSha/$encodedPath"
            val bisect = maxFileBytes
            when (val result = http.get(rawUrl, bisect)) {
                is KnowledgeHttpResult.Failure -> {
                    if (result.reason == KnowledgeImportFailure.TOO_LARGE) {
                        skippedPaths.add(path)
                        continue
                    }
                    throwHttpFailure(result, "GitHub 原始文件")
                }
                is KnowledgeHttpResult.Success -> {
                    if (result.statusCode == 404) {
                        skippedPaths.add(path)
                        continue
                    }
                    if (result.statusCode !in 200..299) {
                        throw KnowledgeImportException(
                            KnowledgeImportFailure.NETWORK,
                            "GitHub 原始文件返回 HTTP ${result.statusCode}（${path.take(120)}）。",
                            result.statusCode,
                        )
                    }
                    val bytes = result.body.toByteArray(Charsets.UTF_8)
                    if (totalBytes + bytes.size > maxTotalBytes) {
                        skippedPaths.addAll(selected.drop(index).map { it.first })
                        break
                    }
                    totalBytes += bytes.size
                    try {
                        val parsed = parseRepositoryFile(path, result.body)
                        val htmlUrl = "https://github.com/${ref.owner}/${ref.repo}/blob/$commitSha/$encodedPath"
                        val mergedMetadata = LinkedHashMap<String, String>()
                        mergedMetadata.putAll(parsed.metadata)
                        mergedMetadata["repo"] = repoFullName
                        mergedMetadata["branch"] = branch
                        mergedMetadata["commitSha"] = commitSha
                        mergedMetadata["path"] = path
                        if (license.isNotBlank()) mergedMetadata["license"] = license
                        if (licenseUrl.isNotBlank()) mergedMetadata["licenseUrl"] = licenseUrl.take(400)
                        val sections = parsed.sections.map { section ->
                            val repoAttribution = run {
                                val suffix = if (license.isNotBlank()) " · 许可：$license" else ""
                                "GitHub ${repoFullName}@${commitSha.take(12)} · $path$suffix"
                            }
                            section.copy(
                                attribution = if (section.attribution.isBlank()) {
                                    repoAttribution
                                } else {
                                    "${section.attribution.take(260)} · $repoAttribution"
                                }.take(400),
                            )
                        }
                        drafts.add(
                            KnowledgeDocumentDraft(
                                title = documentTitleForRepositoryPath(path, parsed.suggestedTitle, repoFullName),
                                sourceType = KnowledgeSourceType.GITHUB,
                                sourceUri = htmlUrl,
                                sourcePath = path,
                                sections = sections,
                                metadata = mergedMetadata,
                                license = license,
                                contentHash = contentHashForSections(sections),
                                originalChars = parsed.originalChars,
                            ),
                        )
                    } catch (_: KnowledgeImportException) {
                        // One empty, unsupported or oversized file must not fail the whole repository import.
                        skippedPaths.add(path)
                    } catch (_: Exception) {
                        skippedPaths.add(path)
                    }
                }
            }
        }
        if (drafts.isEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "仓库中没有成功导入的文本文件。")
        }
        return KnowledgeRemoteImportBatch(drafts, skippedPaths.distinct())
    }

    suspend fun importWebPage(rawUrl: String): KnowledgeDocumentDraft {
        var parsedUrl = validatePublicWebUrl(rawUrl)
        val requestedUrl = parsedUrl.toString()
        var redirectCount = 0
        val success: KnowledgeHttpResult.Success
        while (true) {
            coroutineContext.ensureActive()
            val result = http.get(
                url = parsedUrl.toString(),
                maxBytes = KnowledgeTextLimits.MAX_WEBPAGE_BYTES,
                accept = "text/html, application/xhtml+xml, text/plain;q=0.9, */*;q=0.1",
            )
            val current = when (result) {
                is KnowledgeHttpResult.Failure -> throwHttpFailure(result, "网页")
                is KnowledgeHttpResult.Success -> result
            }
            if (current.statusCode in 300..399 && current.location.isNotBlank()) {
                if (redirectCount >= MAX_WEBPAGE_REDIRECTS) {
                    throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "网页重定向次数过多，已中止导入。")
                }
                val resolved = parsedUrl.resolve(current.location.trim())
                    ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "网页重定向地址无效，已中止导入。")
                // Every redirect hop must still be a public, credential-free http/https URL.
                parsedUrl = validatePublicWebUrl(resolved.toString())
                redirectCount += 1
                continue
            }
            if (current.statusCode !in 200..299) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.NETWORK,
                    "网页返回 HTTP ${current.statusCode}，无法导入正文。",
                    current.statusCode,
                )
            }
            success = current
            break
        }
        val url = parsedUrl.toString()
        if (success.body.isBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.EMPTY_CONTENT, "网页没有返回可提取的正文。")
        }
        val contentType = success.contentType.lowercase(Locale.ROOT)
        val looksLikeHtml = contentType.contains("html") || contentType.contains("xml") ||
            success.body.trimStart().let { it.startsWith("<") && (it.contains("<html", true) || it.contains("<body", true) || it.contains("<p", true) || it.contains("<div", true)) }
        val fallbackTitle = parsedUrl.host
        val parsed = if (looksLikeHtml) {
            try {
                KnowledgeHtmlExtractor.extract(success.body, fallbackTitle)
            } catch (error: KnowledgeImportException) {
                throw error
            } catch (_: Exception) {
                throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "网页正文解析失败。")
            }
        } else {
            KnowledgeDocumentParser.parsePlainText(fallbackTitle, success.body, "webpage-text")
        }
        val sections = parsed.sections.map { section ->
            section.copy(
                attribution = "网页正文 · $url",
            )
        }
        return KnowledgeDocumentDraft(
            title = parsed.suggestedTitle.ifBlank { fallbackTitle }
                .take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS),
            sourceType = KnowledgeSourceType.WEBPAGE,
            sourceUri = url,
            sourcePath = parsedUrl.host,
            sections = sections,
            metadata = parsed.metadata + mapOf(
                "fetchedAtEpochMs" to now().toString(),
                "contentType" to success.contentType.take(120),
                "sourceUrl" to url,
                "requestedUrl" to requestedUrl,
            ),
            license = "",
            contentHash = contentHashForSections(sections),
            originalChars = parsed.originalChars,
        )
    }

    private fun parseRepositoryFile(path: String, content: String): ParsedKnowledgeContent {
        val lower = path.lowercase(Locale.ROOT)
        val fileName = path.substringAfterLast('/')
        return when {
            lower.endsWith(".md") || lower.endsWith(".markdown") -> {
                KnowledgeDocumentParser.parseMarkdown(fileName.substringBeforeLast('.'), content, "repository-markdown")
            }
            lower.endsWith(".json") -> KnowledgeDocumentParser.parseJson(fileName.substringBeforeLast('.'), content)
            lower.endsWith(".html") || lower.endsWith(".htm") -> {
                KnowledgeHtmlExtractor.extract(content, path)
            }
            else -> {
                val title = if (lower == "readme" || lower == "readme.md") "README" else fileName.substringBeforeLast('.').ifBlank { fileName }
                KnowledgeDocumentParser.parsePlainText(title, content, lower.substringAfterLast('.', "text"))
            }
        }
    }

    private fun documentTitleForRepositoryPath(path: String, suggested: String, repoFullName: String): String {
        val lower = path.lowercase(Locale.ROOT)
        val repoName = repoFullName.substringAfterLast('/')
        return when {
            lower == "readme.md" || lower == "readme" -> "$repoName README"
            suggested.isNotBlank() -> suggested
            else -> path.substringAfterLast('/')
        }.take(KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
    }

    private suspend fun fetchGitHubApiJson(url: String, context: String): JSONObject {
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
            KnowledgeImportFailure.PROXY_UNVERIFIABLE -> "${context}检测到系统代理配置，无法验证实际连接目标是否为公网地址；已拒绝导入且未发送请求，请关闭系统代理后重试。"
            else -> "${context}网络请求失败，请检查网络连接。"
        }
        throw KnowledgeImportException(result.reason, message, result.httpStatus)
    }

    private fun parseGitHubUrl(rawUrl: String): GitHubRepoRef {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "请输入公开 GitHub 仓库地址，例如 https://github.com/owner/repo。",
            )
        if (parsed.scheme != "https" || parsed.host.lowercase(Locale.ROOT) !in setOf("github.com", "www.github.com") ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.query != null || parsed.fragment != null
        ) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "仅支持公开的 https://github.com/owner/repo 仓库地址。",
            )
        }
        val segments = parsed.pathSegments.filter { it.isNotBlank() }
        if (segments.size < 2) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub 地址缺少 owner 或 repo。")
        }
        val owner = segments[0].trim().removeSuffix(".git")
        val repo = segments[1].trim().removeSuffix(".git")
        if (!Regex("[A-Za-z0-9_.-]{1,100}").matches(owner) || owner == "." || owner == ".." ||
            !Regex("[A-Za-z0-9_.-]{1,100}").matches(repo) || repo == "." || repo == ".."
        ) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub owner 或 repo 名称无效。")
        }
        val branch = when {
            segments.size == 2 -> null
            segments.size >= 4 && segments[2] == "tree" -> segments.drop(3).joinToString("/").trim()
            else -> throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "请输入仓库地址或分支地址（https://github.com/owner/repo/tree/branch）。",
            )
        }
        if (segments.size >= 4 && segments[2] == "tree" && branch.isNullOrBlank()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "GitHub 分支地址缺少分支名称。")
        }
        return GitHubRepoRef(owner, repo, branch)
    }

    internal fun validatePublicWebUrl(rawUrl: String): HttpUrl {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "请输入有效的网页地址（http/https）。")
        if (parsed.scheme !in setOf("http", "https") || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "网页地址仅支持不含账号信息的 http/https 地址。")
        }
        val host = parsed.host.lowercase(Locale.ROOT)
        if (host.isBlank() || !PublicOnlyKnowledgeDns.isPublicTargetHost(host)) {
            throw KnowledgeImportException(
                KnowledgeImportFailure.INVALID_INPUT,
                "不支持导入本机或内网地址，仅可导入公开网页。",
            )
        }
        return parsed.newBuilder().fragment(null).build()
    }

    private fun isExcludedGitHubPath(path: String): Boolean {
        val lower = path.replace('\\', '/').lowercase(Locale.ROOT)
        val segments = lower.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." || it.startsWith(".") }) return true
        // Question-bank repository scope: only formal data/ files are eligible. Examples,
        // inbox/weekly drafts and unrelated documentation/code are never imported.
        if (segments.firstOrNull() != "data") return true
        if (segments.any { it == "inbox" }) return true
        val fileName = segments.last()
        if (lower == "docs/example.json" || lower == "example.json" || fileName == "example.json") return true
        val excludedDirs = setOf("inbox", "node_modules", "build", "dist", "target", "vendor", "__pycache__", ".gradle")
        if (segments.any { excludedDirs.contains(it) }) return true
        if (fileName == "id_rsa" || fileName == "id_dsa" || fileName == "id_ed25519" ||
            fileName == ".env" || fileName == "google-services.json" ||
            fileName.startsWith("secrets") || fileName.startsWith("credentials") ||
            fileName.contains("private_key") || fileName.contains("private-key") ||
            fileName.endsWith(".keystore") || fileName.endsWith(".jks") || fileName.endsWith(".pem") ||
            fileName.endsWith(".key") || fileName.endsWith(".p12") || fileName.endsWith(".pfx")
        ) return true
        return fileName.substringAfterLast('.', "") != "json"
    }

    private fun githubPathPriority(path: String): Int {
        val lower = path.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("data/") -> 0
            else -> 1
        }
    }

    private fun treeContainsPath(tree: JSONArray, path: String): Boolean {
        for (index in 0 until tree.length()) {
            if (tree.optJSONObject(index)?.optString("path")?.equals(path, ignoreCase = true) == true) return true
        }
        return false
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun encodePath(path: String): String = path.split('/').joinToString("/") { encodeSegment(it) }

    private fun contentHashForSections(sections: List<KnowledgeSection>): String {
        val text = sections.joinToString("\n\n") { section ->
            listOf(section.heading, section.text).filter(String::isNotBlank).joinToString("\n")
        }
        return KnowledgeHashing.sha256(KnowledgeHashing.normalizeForHash(text))
    }

    private companion object {
        const val MAX_WEBPAGE_REDIRECTS = 3
    }
}
