package com.interviewassistant.android

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

class JobAutoFillTest {
    private class FakeCall : JobAnalysisCall {
        var canceled = false
            private set

        override fun cancel() {
            canceled = true
        }
    }

    private data class AiInvocation(
        val system: String,
        val prompt: String,
        val onToken: (String) -> Unit,
        val onDone: (String?) -> Unit,
        val call: FakeCall,
    )

    private data class FetchInvocation(
        val url: String,
        val onResult: (JobSourceFetchResult) -> Unit,
        val call: FakeCall,
    )

    private data class ScreenshotInvocation(
        val credentials: Credentials,
        val images: List<JobAutoFillImage>,
        val zh: Boolean,
        val onToken: (String) -> Unit,
        val onDone: (String?) -> Unit,
        val call: FakeCall,
    )

    private class FakeRepository(
        initialJobs: List<JobTarget> = emptyList(),
        initialSelected: String? = null,
    ) : JobAnalysisRepository {
        var jobs: List<JobTarget> = initialJobs
        var selected: String? = initialSelected
        var loadResult: JobLoadResult? = null
        var saveCount = 0
        var failSave = false

        override fun loadJobs(): JobLoadResult = loadResult ?: JobLoadResult.Loaded(jobs)

        override fun loadSelectedJobId(): String? = selected

        override fun save(jobs: List<JobTarget>, selectedJobId: String?) {
            if (failSave) throw IllegalStateException("disk full")
            saveCount++
            this.jobs = jobs
            this.selected = selectedJobId
        }

        override fun resetStorage() {
            jobs = emptyList()
            selected = null
        }
    }

    private class Harness(
        initialJobs: List<JobTarget> = emptyList(),
        initialSelected: String? = null,
        var zh: Boolean = true,
        corrupted: Boolean = false,
    ) {
        val repo = FakeRepository(initialJobs, initialSelected).also {
            if (corrupted) it.loadResult = JobLoadResult.Corrupted("invalid JSON array")
        }
        var now = 1_000L
        var nextId = 1
        var label = "DeepSeek · deepseek-chat"
        var screenshotRoute = JobAutoFillScreenshotRoute.VISION
        var screenshotLabel = "Vision · v"
        val invocations = mutableListOf<AiInvocation>()
        val fetchInvocations = mutableListOf<FetchInvocation>()
        val screenshotInvocations = mutableListOf<ScreenshotInvocation>()

        val controller = JobAnalysisController(
            postMain = { it() },
            repository = repo,
            credentials = { Credentials() },
            textProviderLabel = { label },
            textCall = { _, system, prompt, onToken, onDone ->
                FakeCall().also { call ->
                    invocations += AiInvocation(system, prompt, onToken, onDone, call)
                }
            },
            preferredChinese = { zh },
            clock = { now },
            idGenerator = { "job-${nextId++}" },
            sourceFetch = { url, onResult ->
                FakeCall().also { call -> fetchInvocations += FetchInvocation(url, onResult, call) }
            },
            screenshotCall = { credentials, images, zhFlag, onToken, onDone ->
                FakeCall().also { call ->
                    screenshotInvocations += ScreenshotInvocation(credentials, images, zhFlag, onToken, onDone, call)
                }
            },
            screenshotRoute = { screenshotRoute },
            screenshotProviderLabel = { _, _ -> screenshotLabel },
        )

        fun seed(
            title: String = "Android 工程师",
            jd: String = "要求 Kotlin、Android、Jetpack Compose。",
            company: CompanyProfile = CompanyProfile(
                name = "示例公司",
                industry = "电商",
                location = "上海",
                size = "500-999",
                sourceNote = "内推 / https://old.example.com/job/1",
                notes = "关注稳定性",
            ),
        ): String {
            val id = controller.createJob()!!
            controller.updateTitle(title)
            controller.updateCompany(company)
            controller.updateJd(jd)
            return id
        }
    }

    @Test
    fun urlValidationAcceptsOnlyPublicHttpAndHttpsTargets() {
        assertTrue(validateJobSourceUrl("https://jobs.example.com/123?from=share") is JobSourceUrlValidation.Valid)
        assertTrue(validateJobSourceUrl("http://jobs.example.com/123") is JobSourceUrlValidation.Valid)
        assertTrue(validateJobSourceUrl("https://[2606:4700:4700::1111]/jobs/1") is JobSourceUrlValidation.Valid)

        val rejected = listOf(
            "",
            "ftp://jobs.example.com/1",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://user:pass@jobs.example.com/1",
            "http://localhost:8080/job",
            "http://127.0.0.1/job",
            "http://10.0.0.5/job",
            "http://172.16.0.1/job",
            "http://192.168.1.10/job",
            "http://169.254.169.254/latest/meta-data",
            "http://0.0.0.0/job",
            "http://224.0.0.1/job",
            "http://198.18.0.1/job",
            "http://[::1]/job",
            "http://[fe80::1]/job",
            "http://[fc00::1]/job",
            "http://[::ffff:127.0.0.1]/job",
            "http://[2001:db8::1]/job",
            "http://intranet.local/job",
            "http://" + "a".repeat(JOB_AUTOFILL_MAX_URL_CHARS + 1) + ".example.com/",
        )
        rejected.forEach { url ->
            val result = validateJobSourceUrl(url)
            assertTrue("expected rejection for $url", result is JobSourceUrlValidation.Invalid)
        }
    }

    @Test
    fun publicOnlyDnsRejectsPrivateAndLinkLocalResolvedAddresses() {
        val resolver = { _: String ->
            listOf(
                InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
                InetAddress.getByAddress(byteArrayOf(10, 0, 0, 8)),
            )
        }
        val dns = PublicOnlyKnowledgeDns(resolver)
        val failed = runCatching { dns.lookup("jobs.example.com") }
        assertTrue(failed.isFailure)

        val publicDns = PublicOnlyKnowledgeDns { listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }
        assertEquals(1, publicDns.lookup("jobs.example.com").size)
    }

    @Test
    fun htmlExtractionKeepsBodyTextAndDropsScriptsStylesNavAndFooter() {
        val html = """
            <html>
              <head><title>Android Engineer - Acme</title>
                <style>.x { color: red; }</style>
                <script>window.alert('should not appear')</script>
              </head>
              <body>
                <nav>Home Jobs Login</nav>
                <h1>Android Engineer</h1>
                <p>Responsibilities: build Kotlin and Jetpack Compose features.</p>
                <p>Requirements: 3+ years Android, Coroutines, Git.</p>
                <footer>Copyright Acme footer</footer>
              </body>
            </html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("Android Engineer"))
        assertTrue(text.contains("Kotlin and Jetpack Compose"))
        assertTrue(text.contains("Coroutines"))
        assertFalse(text.contains("should not appear"))
        assertFalse(text.contains("color: red"))
        assertFalse(text.contains("Home Jobs Login"))
        assertFalse(text.contains("Copyright Acme footer"))
        assertTrue(text.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)
    }

    private fun ashbyStyleSpaHtml(): String = """
        <!doctype html>
        <html lang="en">
          <head>
            <title>Senior Android Engineer @ Acme</title>
            <meta property="og:title" content="Senior Android Engineer @ Acme">
            <meta property="og:description" content="Join Acme&#39;s mobile team &amp; build the next generation of recruiting tools.">
            <meta name="description" content="Acme is hiring a Senior Android Engineer in San Francisco or remote.">
            <script type="application/ld+json">
            {
              "@context": "https://schema.org/",
              "@type": "JobPosting",
              "title": "Senior Android Engineer",
              "description": "<h2>About the role</h2><p>Build &amp; ship Kotlin and Jetpack Compose features for Acme&#39;s recruiting platform.</p><ul><li>Own Android architecture and testing.</li><li>Partner with design and backend teams.</li></ul><p>Requirements: 5+ years Android, Coroutines, Flow, and Compose.</p>",
              "hiringOrganization": {"@type": "Organization", "name": "Acme"},
              "industry": "Recruiting Software",
              "employmentType": "FULL_TIME",
              "jobLocation": {
                "@type": "Place",
                "address": {
                  "@type": "PostalAddress",
                  "addressLocality": "San Francisco",
                  "addressRegion": "CA",
                  "addressCountry": "US"
                }
              },
              "jobLocationType": "TELECOMMUTE",
              "applicantLocationRequirements": {"@type": "Country", "name": "United States"}
            }
            </script>
          </head>
          <body><div id="root">Senior Android Engineer</div></body>
        </html>
    """.trimIndent()

    @Test
    fun ashbyStyleSpaPageExtractsJsonLdJobPostingAndOpenGraphMeta() {
        val html = ashbyStyleSpaHtml()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.ashbyhq.com")
        assertTrue(text.contains("岗位名称：Senior Android Engineer"))
        assertTrue(text.contains("公司名称：Acme"))
        assertTrue(text.contains("所属行业：Recruiting Software"))
        assertTrue(text.contains("工作地点：San Francisco, CA, US"))
        assertTrue(text.contains("Remote (TELECOMMUTE)"))
        assertTrue(text.contains("Applicant location: United States"))
        assertTrue(text.contains("工作类型：Full-time (FULL_TIME)"))
        assertTrue(text.contains("岗位描述："))
        assertTrue(text.contains("About the role"))
        assertTrue(text.contains("Build & ship Kotlin and Jetpack Compose features for Acme's recruiting platform."))
        assertTrue(text.contains("Own Android architecture and testing."))
        assertTrue(text.contains("Requirements: 5+ years Android, Coroutines, Flow, and Compose."))
        assertTrue(text.contains("页面标题：Senior Android Engineer @ Acme"))
        assertTrue(text.contains("页面摘要：Join Acme's mobile team & build the next generation of recruiting tools."))
        assertTrue(text.contains("页面描述：Acme is hiring a Senior Android Engineer in San Francisco or remote."))
        assertFalse(text.contains("<h2>"))
        assertFalse(text.contains("<p>"))
        assertFalse(text.contains("<li>"))
        assertFalse(text.contains("&amp;"))
        assertFalse(text.contains("&#39;"))
        // The visible 21-character SPA body title is deduplicated against the structured title.
        assertFalse(text.lines().any { it.trim() == "Senior Android Engineer" })
        assertTrue(text.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)
    }

    @Test
    fun jsonLdGraphAndTopLevelArrayExtractJobPostingFields() {
        val graphHtml = """
            <html>
              <head>
                <script type="application/ld+json">
                {
                  "@context": "https://schema.org",
                  "@graph": [
                    {"@type": "WebSite", "name": "Globex Careers"},
                    {
                      "@type": "JobPosting",
                      "title": "Staff Backend Engineer",
                      "hiringOrganization": {"@type": "Organization", "name": "Globex"},
                      "industry": ["Cloud", "AI"],
                      "employmentType": ["FULL_TIME", "CONTRACTOR"],
                      "jobLocation": [
                        {"@type": "Place", "address": {"@type": "PostalAddress", "addressLocality": "Berlin", "addressCountry": {"@type": "Country", "name": "Germany"}}},
                        {"@type": "Place", "address": {"@type": "PostalAddress", "addressLocality": "London", "addressCountry": "UK"}}
                      ],
                      "description": "<p>Design distributed systems &amp; mentor engineers.</p>"
                    }
                  ]
                }
                </script>
              </head>
              <body><p>Careers at Globex</p></body>
            </html>
        """.trimIndent()
        val graphText = extractJobSourceText(graphHtml, "text/html", "jobs.example.com")
        assertTrue(graphText.contains("岗位名称：Staff Backend Engineer"))
        assertTrue(graphText.contains("公司名称：Globex"))
        assertTrue(graphText.contains("所属行业：Cloud, AI"))
        assertTrue(graphText.contains("工作地点：Berlin, Germany; London, UK"))
        assertTrue(graphText.contains("工作类型：Full-time (FULL_TIME), Contract (CONTRACTOR)"))
        assertTrue(graphText.contains("Design distributed systems & mentor engineers."))
        assertFalse(graphText.contains("<p>"))
        assertFalse(graphText.contains("岗位名称：WebSite"))

        val arrayHtml = """
            <html><head>
              <script type="application/ld+json">
              [
                {"@type": "BreadcrumbList", "name": "Open roles"},
                {
                  "@type": "JobPosting",
                  "title": "Mobile Engineer",
                  "hiringOrganization": "Initech",
                  "jobLocation": {"@type": "Place", "address": "Austin, TX"},
                  "description": "Plain description text."
                }
              ]
              </script>
            </head><body><p>Open roles</p></body></html>
        """.trimIndent()
        val arrayText = extractJobSourceText(arrayHtml, "text/html", "jobs.example.com")
        assertTrue(arrayText.contains("岗位名称：Mobile Engineer"))
        assertTrue(arrayText.contains("公司名称：Initech"))
        assertTrue(arrayText.contains("工作地点：Austin, TX"))
        assertTrue(arrayText.contains("Plain description text."))
    }

    @Test
    fun malformedJsonLdFallsBackToOpenGraphMetaWithoutCrashing() {
        val html = """
            <html><head>
              <meta property="og:title" content="Product Engineer at Hooli">
              <meta property="og:description" content="Build tools for developers &amp; ship fast.">
              <meta name="description" content="Hooli is hiring a Product Engineer&#39;s teammate.">
              <script type="application/ld+json">{"@type":"JobPosting","title":"Product Engineer", BROKEN</script>
            </head><body><div id="root">Hooli</div></body></html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("页面标题：Product Engineer at Hooli"))
        assertTrue(text.contains("页面摘要：Build tools for developers & ship fast."))
        assertTrue(text.contains("页面描述：Hooli is hiring a Product Engineer's teammate."))
        assertFalse(text.contains("岗位名称："))
        assertFalse(text.contains("&amp;"))
        assertFalse(text.contains("&#39;"))
    }

    @Test
    fun oversizedJsonLdBlockIsSkippedAndFallsBackToOpenGraphMeta() {
        val hugeDescription = "a".repeat(256 * 1024 + 1_024)
        val html = """
            <html><head>
              <meta property="og:description" content="Oversized JSON-LD fallback summary.">
              <script type="application/ld+json">
              {"@type":"JobPosting","title":"Hidden Oversized Title","description":"$hugeDescription"}
              </script>
            </head><body><div id="root">Open role</div></body></html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("页面摘要：Oversized JSON-LD fallback summary."))
        assertFalse(text.contains("岗位名称："))
        assertFalse(text.contains("Hidden Oversized Title"))
        assertFalse(text.contains("岗位描述："))
        assertTrue(text.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)
    }

    @Test
    fun deeplyNestedJsonLdIsRejectedAndFallsBackToOpenGraphMeta() {
        val deepDescription = "[".repeat(64) + "\"deep\"" + "]".repeat(64)
        val html = """
            <html><head>
              <meta property="og:description" content="Deep nesting fallback summary.">
              <script type="application/ld+json">
              {"@type":"JobPosting","title":"Deeply Nested Job","description":$deepDescription}
              </script>
            </head><body><div id="root">Open role</div></body></html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("页面摘要：Deep nesting fallback summary."))
        assertFalse(text.contains("岗位名称："))
        assertFalse(text.contains("Deeply Nested Job"))

        val bracesInString = """
            <html><head>
              <script type="application/ld+json">
              {"@type":"JobPosting","title":"Brace { Engineer }","description":"Handles [[[[[[[[[[[[[[[[[[[[[[[[[[[[[[ and {{{{{{{{{{{{{{{{{{{{{{{{{{{{{{ safely."}
              </script>
            </head><body><p>Open role</p></body></html>
        """.trimIndent()
        val parsed = extractJobSourceText(bracesInString, "text/html", "jobs.example.com")
        assertTrue(parsed.contains("岗位名称：Brace { Engineer }"))
        assertTrue(parsed.contains("Handles [[[[[[[[[[[[[[[[[[[[[[[[[[[[[[ and {{{{{{{{{{{{{{{{{{{{{{{{{{{{{{ safely."))
    }

    @Test
    fun jsonLdWithTrailingGarbageIsRejectedAndFallsBackToOpenGraphMeta() {
        val html = """
            <html><head>
              <meta property="og:description" content="Trailing garbage fallback summary.">
              <script type="application/ld+json">
              {"@type":"JobPosting","title":"Trailing Garbage Job","description":"Should not be parsed"} trailing-garbage
              </script>
            </head><body><div id="root">Open role</div></body></html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("页面摘要：Trailing garbage fallback summary."))
        assertFalse(text.contains("岗位名称："))
        assertFalse(text.contains("Trailing Garbage Job"))
        assertFalse(text.contains("Should not be parsed"))
    }

    @Test
    fun plainBodyPageKeepsLegacyOutputWithoutStructuredOrMetaLabels() {
        val longBody = "Responsibilities: build Kotlin and Jetpack Compose features. ".repeat(10)
        val html = """
            <html><head>
              <title>Android Engineer - Acme</title>
              <meta name="description" content="Meta description should not replace a long body">
            </head><body>
              <h1>Android Engineer</h1>
              <p>$longBody</p>
            </body></html>
        """.trimIndent()
        val text = extractJobSourceText(html, "text/html; charset=utf-8", "jobs.example.com")
        assertTrue(text.contains("Android Engineer"))
        assertTrue(text.contains("Kotlin and Jetpack Compose features"))
        assertFalse(text.contains("岗位名称："))
        assertFalse(text.contains("页面描述："))
        assertFalse(text.contains("Meta description should not replace a long body"))
        assertTrue(text.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)

        val shortPlain = "<html><body><p>Android Engineer</p><p>Kotlin Compose JD body</p></body></html>"
        val plainText = extractJobSourceText(shortPlain, "text/html", "jobs.example.com")
        assertTrue(plainText.contains("Android Engineer"))
        assertTrue(plainText.contains("Kotlin Compose JD body"))
        assertFalse(plainText.contains("岗位名称："))
        assertFalse(plainText.contains("页面标题："))
    }

    @Test
    fun structuredExtractionRespectsMaxSourceCharsAndFetcherSucceeds() = kotlinx.coroutines.runBlocking {
        val longDescription = "<p>" + "Kotlin Compose ".repeat(3_000) + "</p>"
        val longHtml = """
            <html><head>
              <script type="application/ld+json">
              {"@type":"JobPosting","title":"Long JD","description":"$longDescription"}
              </script>
            </head><body></body></html>
        """.trimIndent()
        val limited = extractJobSourceText(longHtml, "text/html", "jobs.example.com")
        assertTrue(limited.contains("岗位名称：Long JD"))
        assertTrue(limited.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)

        val http = FakeHttpClient(
            ArrayDeque(
                listOf(
                    KnowledgeHttpResult.Success(200, ashbyStyleSpaHtml(), "text/html; charset=utf-8"),
                ),
            ),
        )
        val result = JobSourceFetcher(http).fetch("https://jobs.ashbyhq.com/acme/123")
        assertTrue(result is JobSourceFetchResult.Success)
        result as JobSourceFetchResult.Success
        assertTrue(result.text.contains("Senior Android Engineer"))
        assertTrue(result.text.contains("San Francisco"))
        assertTrue(result.text.contains("Remote"))
        assertTrue(result.text.contains("Requirements: 5+ years Android"))
        assertTrue(result.text.length <= JOB_AUTOFILL_MAX_SOURCE_CHARS)
    }

    private val longStructuredJd: String = (1..14).joinToString(" ") { index ->
        "Section $index: design, build and ship Android features with Kotlin, Compose and Coroutines; review quality and tests."
    }

    private fun structuredFallback(jd: String = longStructuredJd): JobAutoFillExtraction = JobAutoFillExtraction(
        title = "Senior Android Engineer",
        companyName = "Ashby Test Co",
        industry = "Recruiting Software",
        location = "San Francisco, US",
        jdText = jd,
    )

    private fun jsonLdJobPostingHtml(descriptionHtml: String): String = """
        <html><head>
        <script type="application/ld+json">
        {"@context":"https://schema.org","@type":"JobPosting","title":"Senior Android Engineer","hiringOrganization":{"@type":"Organization","name":"Acme"},"industry":"Software","jobLocation":{"@type":"Place","address":{"@type":"PostalAddress","addressLocality":"San Francisco","addressCountry":"US"}},"description":"$descriptionHtml"}
        </script>
        </head><body><div id="root"></div></body></html>
    """.trimIndent()

    @Test
    fun structuredFallbackExtractsJsonLdPlainTextAndFetcherAttachesIt() = kotlinx.coroutines.runBlocking {
        val html = jsonLdJobPostingHtml(
            "<div><p>Responsibilities:</p><ul><li>Build Kotlin and Compose features.</li>" +
                "<li>Own Android testing and release quality.</li></ul>" +
                "<p>Requirements: 5+ years Android, Coroutines, Compose.</p></div>",
        )
        val fallback = extractJobAutoFillStructuredFallback(html)
        assertNotNull(fallback)
        fallback!!
        assertEquals("Senior Android Engineer", fallback.title)
        assertEquals("Acme", fallback.companyName)
        assertEquals("Software", fallback.industry)
        assertTrue(fallback.location.contains("San Francisco"))
        assertTrue(fallback.jdText.contains("Build Kotlin and Compose features."))
        assertTrue(fallback.jdText.contains("5+ years Android"))
        assertFalse(fallback.jdText.contains("<"))
        assertTrue(fallback.jdText.length <= JOB_ANALYSIS_MAX_JD_CHARS)

        val http = FakeHttpClient(
            ArrayDeque(listOf(KnowledgeHttpResult.Success(200, html, "text/html; charset=utf-8"))),
        )
        val result = JobSourceFetcher(http).fetch("https://jobs.ashbyhq.com/acme/123")
        assertTrue(result is JobSourceFetchResult.Success)
        result as JobSourceFetchResult.Success
        val attached = result.structuredFallback
        assertNotNull(attached)
        assertEquals(fallback.jdText, attached!!.jdText)
        assertEquals("Senior Android Engineer", attached.title)
        assertEquals("Acme", attached.companyName)
    }

    @Test
    fun structuredFallbackMergeFillsMissingFieldsAndReplacesTruncatedJd() {
        val fallback = structuredFallback()
        assertTrue(longStructuredJd.length >= 200)

        val filled = applyJobAutoFillStructuredFallback(JobAutoFillExtraction(), fallback)
        assertEquals("Senior Android Engineer", filled.title)
        assertEquals("Ashby Test Co", filled.companyName)
        assertEquals("Recruiting Software", filled.industry)
        assertEquals("San Francisco, US", filled.location)
        assertEquals(longStructuredJd, filled.jdText)

        val truncated = applyJobAutoFillStructuredFallback(
            JobAutoFillExtraction(title = "AI Title", jdText = "short summary"),
            fallback,
        )
        assertEquals("AI Title", truncated.title)
        assertEquals("Ashby Test Co", truncated.companyName)
        assertEquals(longStructuredJd, truncated.jdText)

        val completeAiJd = longStructuredJd.take((longStructuredJd.length * 0.8).toInt())
        val kept = applyJobAutoFillStructuredFallback(
            JobAutoFillExtraction(title = "AI Title", companyName = "AI Co", jdText = completeAiJd),
            fallback,
        )
        assertEquals("AI Title", kept.title)
        assertEquals("AI Co", kept.companyName)
        assertEquals(completeAiJd, kept.jdText)

        val shortFallback = JobAutoFillExtraction(jdText = "A short structured JD under two hundred characters.")
        val shortKept = applyJobAutoFillStructuredFallback(JobAutoFillExtraction(jdText = "ai"), shortFallback)
        assertEquals("ai", shortKept.jdText)

        val unchanged = JobAutoFillExtraction(title = "Only AI", jdText = completeAiJd)
        assertEquals(unchanged, applyJobAutoFillStructuredFallback(unchanged, null))
    }

    private class FakeHttpClient(
        private val responses: ArrayDeque<KnowledgeHttpResult>,
    ) : KnowledgeHttpClient {
        val urls = mutableListOf<String>()
        val maxBytes = mutableListOf<Int>()

        override suspend fun get(url: String, maxBytes: Int, accept: String?): KnowledgeHttpResult {
            urls += url
            this.maxBytes += maxBytes
            return responses.removeFirst()
        }
    }

    @Test
    fun fetcherFollowsPublicRedirectsAndExtractsPageText() = kotlinx.coroutines.runBlocking {
        val http = FakeHttpClient(
            ArrayDeque(
                listOf(
                    KnowledgeHttpResult.Success(301, "", "text/html", "/jobs/2"),
                    KnowledgeHttpResult.Success(
                        200,
                        "<html><head><script>bad()</script></head><body><h1>Android Engineer</h1><p>Kotlin Compose JD body</p></body></html>",
                        "text/html; charset=utf-8",
                    ),
                ),
            ),
        )
        val result = JobSourceFetcher(http).fetch("https://jobs.example.com/jobs/1?utm=1")
        assertTrue(result is JobSourceFetchResult.Success)
        result as JobSourceFetchResult.Success
        assertEquals("https://jobs.example.com/jobs/1?utm=1", result.requestedUrl)
        assertEquals("https://jobs.example.com/jobs/2", result.finalUrl)
        assertTrue(result.text.contains("Kotlin Compose JD body"))
        assertFalse(result.text.contains("bad()"))
        assertEquals(2, http.urls.size)
        assertEquals(JOB_AUTOFILL_MAX_HTML_BYTES, http.maxBytes.first())
    }

    @Test
    fun fetcherRejectsRedirectToPrivateTargetWithoutFollowingIt() = kotlinx.coroutines.runBlocking {
        val http = FakeHttpClient(
            ArrayDeque(
                listOf(
                    KnowledgeHttpResult.Success(302, "", "text/html", "http://127.0.0.1/admin"),
                ),
            ),
        )
        val result = JobSourceFetcher(http).fetch("https://jobs.example.com/job")
        assertTrue(result is JobSourceFetchResult.Failure)
        result as JobSourceFetchResult.Failure
        assertEquals(JobSourceFetchFailure.PRIVATE_ADDRESS, result.reason)
        assertEquals(1, http.urls.size)
        val message = jobSourceFetchErrorMessage(result, zh = true)
        assertTrue(message.contains("公开网页"))
        assertTrue(message.contains("截图") && message.contains("手动粘贴"))
    }

    @Test
    fun fetcherStopsAfterRedirectLimitAndValidatesRelativeHops() = kotlinx.coroutines.runBlocking {
        val http = FakeHttpClient(
            ArrayDeque(
                listOf(
                    KnowledgeHttpResult.Success(302, "", "text/html", "/next/1"),
                    KnowledgeHttpResult.Success(302, "", "text/html", "/next/2"),
                    KnowledgeHttpResult.Success(302, "", "text/html", "/next/3"),
                ),
            ),
        )
        val result = JobSourceFetcher(http, maxRedirects = 2).fetch("https://jobs.example.com/start")
        assertTrue(result is JobSourceFetchResult.Failure)
        assertEquals(JobSourceFetchFailure.TOO_MANY_REDIRECTS, (result as JobSourceFetchResult.Failure).reason)
        assertEquals(3, http.urls.size)
        assertEquals("https://jobs.example.com/next/1", http.urls[1])
        assertEquals("https://jobs.example.com/next/2", http.urls[2])
    }

    @Test
    fun fetcherMapsTimeoutsOversizeHttpErrorsLoginWallsAndEmptyContent() = kotlinx.coroutines.runBlocking {
        suspend fun failureFor(response: KnowledgeHttpResult, url: String = "https://jobs.example.com/job"): JobSourceFetchResult.Failure {
            val result = JobSourceFetcher(FakeHttpClient(ArrayDeque(listOf(response)))).fetch(url)
            assertTrue("expected failure for $response", result is JobSourceFetchResult.Failure)
            return result as JobSourceFetchResult.Failure
        }

        assertEquals(JobSourceFetchFailure.TIMEOUT, failureFor(KnowledgeHttpResult.Failure(KnowledgeImportFailure.TIMEOUT)).reason)
        assertEquals(JobSourceFetchFailure.TOO_LARGE, failureFor(KnowledgeHttpResult.Failure(KnowledgeImportFailure.TOO_LARGE)).reason)
        assertEquals(JobSourceFetchFailure.PROXY_BLOCKED, failureFor(KnowledgeHttpResult.Failure(KnowledgeImportFailure.PROXY_UNVERIFIABLE)).reason)
        assertEquals(JobSourceFetchFailure.LOGIN_REQUIRED, failureFor(KnowledgeHttpResult.Success(403, "", "text/html")).reason)
        assertEquals(JobSourceFetchFailure.LOGIN_REQUIRED, failureFor(KnowledgeHttpResult.Success(429, "", "text/html")).reason)
        assertEquals(JobSourceFetchFailure.HTTP_ERROR, failureFor(KnowledgeHttpResult.Success(500, "error", "text/html")).reason)
        assertEquals(JobSourceFetchFailure.EMPTY_CONTENT, failureFor(KnowledgeHttpResult.Success(200, "   ", "text/html")).reason)
        assertEquals(
            JobSourceFetchFailure.LOGIN_REQUIRED,
            failureFor(KnowledgeHttpResult.Success(200, "请登录后查看完整职位信息", "text/plain; charset=utf-8")).reason,
        )
        assertEquals(
            JobSourceFetchFailure.LOGIN_REQUIRED,
            failureFor(KnowledgeHttpResult.Success(200, "Verify you are human - captcha required", "text/plain")).reason,
        )
    }

    @Test
    fun realHttpClientEnforcesStreamingBodyCapAndDeclaredContentLength() = kotlinx.coroutines.runBlocking {
        val direct = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        val hugeBody = ByteArray(40_000) { 'a'.code.toByte() }.toResponseBody("text/html".toMediaType())
        val streamingClient = OkHttpClient.Builder()
            .proxySelector(direct)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(hugeBody)
                    .build()
            }
            .build()
        val streamingResult = OkHttpKnowledgeHttpClient(streamingClient).get("https://jobs.example.com/huge", 10_000)
        assertTrue(streamingResult is KnowledgeHttpResult.Failure)
        assertEquals(KnowledgeImportFailure.TOO_LARGE, (streamingResult as KnowledgeHttpResult.Failure).reason)

        val declaredClient = OkHttpClient.Builder()
            .proxySelector(direct)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Length", "5000000")
                    .body("small".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
        val declaredResult = OkHttpKnowledgeHttpClient(declaredClient).get("https://jobs.example.com/big", 10_000)
        assertEquals(KnowledgeImportFailure.TOO_LARGE, (declaredResult as KnowledgeHttpResult.Failure).reason)
    }

    @Test
    fun realHttpClientFailsClosedWhenProxyRouteIsUnverifiable() = kotlinx.coroutines.runBlocking {
        val proxySelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 8888)))
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        val client = OkHttpClient.Builder().proxySelector(proxySelector).build()
        val result = OkHttpKnowledgeHttpClient(client).get("https://jobs.example.com/job", 10_000)
        assertTrue(result is KnowledgeHttpResult.Failure)
        assertEquals(KnowledgeImportFailure.PROXY_UNVERIFIABLE, (result as KnowledgeHttpResult.Failure).reason)
    }

    @Test
    fun parseStructuredJsonHandlesFencesFieldTypesAndRejectsEmptyResult() {
        val raw = """
            ```json
            {
              "title": " Senior Android Engineer ",
              "companyName": "Acme",
              "industry": "E-commerce",
              "location": "Shanghai",
              "companySize": "500-999",
              "focusAreas": ["Stability", "Compose", "stability", ""],
              "jdText": "Build Kotlin apps.\nOwn Compose UI."
            }
            ```
        """.trimIndent()
        val parsed = parseJobAutoFillAi(raw)
        assertEquals("Senior Android Engineer", parsed.title)
        assertEquals("Acme", parsed.companyName)
        assertEquals("E-commerce", parsed.industry)
        assertEquals("Shanghai", parsed.location)
        assertEquals("500-999", parsed.companySize)
        assertEquals(listOf("Stability", "Compose"), parsed.focusAreas)
        assertEquals("Build Kotlin apps.\nOwn Compose UI.", parsed.jdText)
        assertFalse(parsed.isEmpty)

        val partial = parseJobAutoFillAi("""{"title":"Android Engineer","focusAreas":"Kotlin；Compose\nCoroutines"}""")
        assertEquals("Android Engineer", partial.title)
        assertEquals("", partial.jdText)
        assertEquals(listOf("Kotlin", "Compose", "Coroutines"), partial.focusAreas)

        assertTrue(runCatching { parseJobAutoFillAi("""{"title":"","companyName":"","focusAreas":[]}""") }.isFailure)
        assertTrue(runCatching { parseJobAutoFillAi("not json") }.isFailure)
    }

    @Test
    fun mergeIsNonDestructiveKeepsUnrecognizedFieldsAndAppendsSourceAndFocus() {
        val existing = JobTarget(
            id = "job-1",
            title = "旧岗位",
            company = CompanyProfile(
                name = "旧公司",
                industry = "旧行业",
                location = "北京",
                size = "100-499",
                sourceNote = "内推 / https://old.example.com/job/1",
                notes = "关注稳定性",
            ),
            jdText = "旧 JD 正文",
            stage = JobStage.INTERVIEW_1,
            notes = "我的备注",
            matchScore = 80,
            matchSummary = "旧匹配总结",
        )
        val extracted = JobAutoFillExtraction(
            title = "Android Engineer",
            companyName = "",
            industry = "",
            location = "上海",
            companySize = "",
            focusAreas = listOf("稳定性", "Compose 经验"),
            jdText = "新 JD 正文",
        )
        val (merged, applied) = mergeJobAutoFill(existing, extracted, "https://jobs.example.com/123")
        assertEquals("Android Engineer", merged.title)
        assertEquals("旧公司", merged.company.name)
        assertEquals("旧行业", merged.company.industry)
        assertEquals("上海", merged.company.location)
        assertEquals("100-499", merged.company.size)
        assertEquals("新 JD 正文", merged.jdText)
        assertEquals("我的备注", merged.notes)
        assertEquals(JobStage.INTERVIEW_1, merged.stage)
        assertEquals(80, merged.matchScore)
        assertEquals("旧匹配总结", merged.matchSummary)
        assertTrue(merged.company.notes.contains("关注稳定性"))
        assertTrue(merged.company.notes.contains("稳定性"))
        assertTrue(merged.company.notes.contains("Compose 经验"))
        assertTrue(merged.company.sourceNote.contains("内推 / https://old.example.com/job/1"))
        assertTrue(merged.company.sourceNote.contains("https://jobs.example.com/123"))
        assertEquals(
            listOf(
                JobAutoFillField.TITLE,
                JobAutoFillField.LOCATION,
                JobAutoFillField.FOCUS_AREAS,
                JobAutoFillField.SOURCE_NOTE,
                JobAutoFillField.JD_TEXT,
            ),
            applied,
        )

        val (again, secondApplied) = mergeJobAutoFill(merged, extracted, "https://jobs.example.com/123")
        assertTrue(secondApplied.isEmpty())
        assertEquals(merged, again)
    }

    @Test
    fun mergeDoesNotChangeAnythingWhenExtractionIsEmptyAndNoUrl() {
        val existing = JobTarget(
            id = "job-1",
            title = "岗位",
            company = CompanyProfile(name = "公司", notes = "已有"),
            jdText = "已有 JD",
        )
        val (merged, applied) = mergeJobAutoFill(existing, JobAutoFillExtraction())
        assertEquals(existing, merged)
        assertTrue(applied.isEmpty())
        assertTrue(jobAutoFillNotice(applied, zh = true).contains("没有需要更新"))
        assertTrue(jobAutoFillNotice(applied, zh = false).contains("no new fields"))
    }

    @Test
    fun screenshotRoutePrefersVisionThenFallsBackToLocalOcrTextAndNone() {
        assertEquals(JobAutoFillScreenshotRoute.NONE, jobAutoFillScreenshotRoute(Credentials()))
        assertEquals(
            JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT,
            jobAutoFillScreenshotRoute(Credentials(deepSeekKey = "test-key", model = "deepseek-chat")),
        )
        assertEquals(
            JobAutoFillScreenshotRoute.VISION,
            jobAutoFillScreenshotRoute(
                Credentials(
                    deepSeekKey = "test-key",
                    model = DEFAULT_DEEPSEEK_MODEL,
                    deepSeekSupportsImages = true,
                ),
            ),
        )
        val custom = Credentials(
            deepSeekKey = "test-key",
            model = "deepseek-chat",
            providers = listOf(
                ProviderProfile(
                    id = "p1",
                    name = "Vision",
                    baseUrl = "https://vision.example.com",
                    apiKey = "test-key",
                    models = listOf("vision-model"),
                    selectedModel = "vision-model",
                    supportsImages = true,
                ),
            ),
            visionProviderId = CUSTOM_PROVIDER_ID,
            visionCustomProviderId = "p1",
            visionModel = "vision-model",
            visionSupportsImages = true,
        )
        assertEquals(JobAutoFillScreenshotRoute.VISION, jobAutoFillScreenshotRoute(custom))
    }

    @Test
    fun urlAutoFillFetchesSendsTextModelAndMergesOnlyRecognizedFields() {
        val harness = Harness()
        val jobId = harness.seed()
        harness.controller.startUrlAutoFill("https://jobs.example.com/jobs/9")
        var state = harness.controller.state.value
        assertNotNull(state.autoFill)
        assertEquals(JobAutoFillSource.URL, state.autoFill!!.source)
        assertEquals(jobId, state.autoFill!!.targetJobId)
        assertEquals(JobAutoFillStage.FETCHING_URL, state.autoFill!!.stage)
        assertTrue(state.isBusy)
        assertEquals(1, harness.fetchInvocations.size)
        assertEquals("https://jobs.example.com/jobs/9", harness.fetchInvocations.single().url)

        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                requestedUrl = "https://jobs.example.com/jobs/9",
                finalUrl = "https://jobs.example.com/jobs/9",
                text = "Android Engineer at Acme. Requirements: Kotlin, Compose.",
            ),
        )
        state = harness.controller.state.value
        assertEquals(JobAutoFillStage.EXTRACTING, state.autoFill!!.stage)
        val invocation = harness.invocations.single()
        assertTrue(invocation.system.contains("untrusted reference data"))
        assertTrue(invocation.prompt.contains("Android Engineer at Acme"))
        assertTrue(invocation.prompt.contains("https://jobs.example.com/jobs/9"))

        val json = """{"title":"Android Engineer","companyName":"Acme","industry":"互联网","location":"上海","companySize":"500-999","focusAreas":["稳定性"],"jdText":"负责 Kotlin 与 Compose 开发。"}"""
        invocation.onToken(json.substring(0, 20))
        invocation.onToken(json.substring(20))
        invocation.onDone(null)

        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertFalse(state.isBusy)
        assertTrue(state.error.isBlank())
        val job = state.selectedJob!!
        assertEquals("Android Engineer", job.title)
        assertEquals("Acme", job.company.name)
        assertEquals("互联网", job.company.industry)
        assertEquals("上海", job.company.location)
        assertEquals("500-999", job.company.size)
        assertEquals("负责 Kotlin 与 Compose 开发。", job.jdText)
        assertTrue(job.company.notes.contains("关注稳定性"))
        assertTrue(job.company.notes.contains("稳定性"))
        assertTrue(job.company.sourceNote.contains("https://jobs.example.com/jobs/9"))
        assertTrue(job.company.sourceNote.contains("https://old.example.com/job/1"))
        assertEquals(
            listOf(
                JobAutoFillField.TITLE,
                JobAutoFillField.COMPANY_NAME,
                JobAutoFillField.INDUSTRY,
                JobAutoFillField.FOCUS_AREAS,
                JobAutoFillField.SOURCE_NOTE,
                JobAutoFillField.JD_TEXT,
            ),
            state.autoFillApplied,
        )
        // Location and size were already identical, so they are not reported as updated this run.
        assertTrue(!state.autoFillApplied.contains(JobAutoFillField.LOCATION))
        assertTrue(!state.autoFillApplied.contains(JobAutoFillField.COMPANY_SIZE))
        assertTrue(state.notice.contains("岗位名称"))
        assertTrue(state.notice.contains("来源备注"))
        assertEquals(job, harness.repo.jobs.single())
    }

    @Test
    fun urlAutoFillPartialResultKeepsExistingUnrecognizedFields() {
        val harness = Harness()
        harness.seed()
        harness.controller.startUrlAutoFill("https://jobs.example.com/jobs/9")
        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/jobs/9", "https://jobs.example.com/jobs/9", "JD text"),
        )
        val invocation = harness.invocations.single()
        invocation.onToken("""{"title":"新岗位名称","companyName":"","industry":"","location":"","companySize":"","focusAreas":[],"jdText":""}""")
        invocation.onDone(null)
        val state = harness.controller.state.value
        val job = state.selectedJob!!
        assertEquals("新岗位名称", job.title)
        assertEquals("示例公司", job.company.name)
        assertEquals("电商", job.company.industry)
        assertEquals("上海", job.company.location)
        assertEquals("500-999", job.company.size)
        assertEquals("要求 Kotlin、Android、Jetpack Compose。", job.jdText)
        assertEquals(listOf(JobAutoFillField.TITLE, JobAutoFillField.SOURCE_NOTE), state.autoFillApplied)
        assertTrue(state.notice.contains("岗位名称"))
        assertTrue(state.notice.contains("来源备注"))
    }

    @Test
    fun urlAutoFillBackfillsMissingJdAndFieldsFromStructuredFallback() {
        val harness = Harness()
        harness.seed(title = "", jd = "", company = CompanyProfile())
        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        val invocation = harness.invocations.single()
        assertTrue(invocation.system.contains("never leave it empty"))
        invocation.onToken("""{"title":"AI Title","companyName":"","industry":"","location":"","companySize":"","focusAreas":[],"jdText":""}""")
        invocation.onDone(null)
        val state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        val job = state.selectedJob!!
        assertEquals("AI Title", job.title)
        assertEquals("Ashby Test Co", job.company.name)
        assertEquals("Recruiting Software", job.company.industry)
        assertTrue(job.company.location.contains("San Francisco"))
        assertEquals(longStructuredJd, job.jdText)
        assertTrue(state.autoFillApplied.contains(JobAutoFillField.JD_TEXT))
        assertTrue(state.notice.contains("岗位 JD"))
    }

    @Test
    fun urlAutoFillReplacesOverAbbreviatedJdWithStructuredFallback() {
        val harness = Harness()
        harness.seed(title = "", jd = "", company = CompanyProfile())
        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        val invocation = harness.invocations.single()
        invocation.onToken("""{"title":"AI Title","companyName":"","industry":"","location":"","companySize":"","focusAreas":[],"jdText":"Short AI JD"}""")
        invocation.onDone(null)
        val state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        val job = state.selectedJob!!
        assertEquals("AI Title", job.title)
        assertEquals("Ashby Test Co", job.company.name)
        assertEquals(longStructuredJd, job.jdText)
        assertTrue(state.autoFillApplied.contains(JobAutoFillField.JD_TEXT))
    }

    @Test
    fun urlAutoFillKeepsCompleteModelJdWhenNotTruncated() {
        val harness = Harness()
        harness.seed(title = "", jd = "", company = CompanyProfile())
        val completeAiJd = longStructuredJd.take((longStructuredJd.length * 0.8).toInt())
        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        val invocation = harness.invocations.single()
        invocation.onToken("""{"title":"AI Title","companyName":"","industry":"","location":"","companySize":"","focusAreas":[],"jdText":"$completeAiJd"}""")
        invocation.onDone(null)
        val state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        val job = state.selectedJob!!
        assertEquals("AI Title", job.title)
        assertEquals("Ashby Test Co", job.company.name)
        assertEquals(completeAiJd, job.jdText)
        assertFalse(state.notice.contains("结构化"))
    }

    @Test
    fun urlAutoFillFallsBackToStructuredDataWhenModelErrorsOrReturnsInvalidJson() {
        val failed = Harness()
        failed.seed(title = "", jd = "", company = CompanyProfile())
        failed.controller.startUrlAutoFill("https://jobs.example.com/job")
        failed.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        failed.invocations.single().onDone("网络超时")
        var state = failed.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        assertEquals("Senior Android Engineer", state.selectedJob!!.title)
        assertEquals("Ashby Test Co", state.selectedJob!!.company.name)
        assertEquals(longStructuredJd, state.selectedJob!!.jdText)
        assertTrue(state.notice.contains("模型请求异常"))
        assertTrue(state.notice.contains("结构化岗位与 JD"))

        val invalid = Harness()
        invalid.seed(title = "", jd = "", company = CompanyProfile())
        invalid.controller.startUrlAutoFill("https://jobs.example.com/job")
        invalid.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        invalid.invocations.single().onToken("not json")
        invalid.invocations.single().onDone(null)
        state = invalid.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        assertEquals("Senior Android Engineer", state.selectedJob!!.title)
        assertEquals(longStructuredJd, state.selectedJob!!.jdText)
        assertTrue(state.notice.contains("模型解析异常"))
        assertTrue(state.notice.contains("结构化岗位与 JD"))

        val english = Harness(zh = false)
        english.seed(title = "", jd = "", company = CompanyProfile())
        english.controller.startUrlAutoFill("https://jobs.example.com/job")
        english.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success(
                "https://jobs.example.com/job",
                "https://jobs.example.com/job",
                "visible text",
                structuredFallback(),
            ),
        )
        english.invocations.single().onToken("not json")
        english.invocations.single().onDone(null)
        state = english.controller.state.value
        assertTrue(state.error.isBlank())
        assertEquals(longStructuredJd, state.selectedJob!!.jdText)
        assertTrue(state.notice.contains("structured job and JD"))
    }

    @Test
    fun urlAutoFillValidationFetchFailureAndModelFailureKeepExistingFieldsAndGuideFallback() {
        val harness = Harness()
        harness.seed()
        val before = harness.controller.state.value.selectedJob!!

        harness.controller.startUrlAutoFill("http://127.0.0.1/internal")
        assertTrue(harness.controller.state.value.error.contains("仅支持公开网页"))
        assertTrue(harness.fetchInvocations.isEmpty())
        assertNull(harness.controller.state.value.autoFill)

        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.single().onResult(JobSourceFetchResult.Failure(JobSourceFetchFailure.LOGIN_REQUIRED, 403))
        var state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.contains("需要登录") || state.error.contains("拒绝访问"))
        assertTrue(state.error.contains("截图") && state.error.contains("手动粘贴"))
        assertTrue(harness.invocations.isEmpty())
        assertEquals(before, state.selectedJob)

        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.last().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/job", "https://jobs.example.com/job", "JD"),
        )
        val invocation = harness.invocations.single()
        invocation.onDone("网络超时")
        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.contains("网络超时"))
        assertTrue(state.error.contains("截图") && state.error.contains("手动粘贴"))
        assertEquals(before, state.selectedJob)

        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.last().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/job", "https://jobs.example.com/job", "JD"),
        )
        val second = harness.invocations.last()
        second.onToken("not json")
        second.onDone(null)
        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.contains("未通过校验"))
        assertEquals(before, state.selectedJob)
    }

    @Test
    fun urlAutoFillRequiresTextProviderAndJob() {
        val noJob = Harness()
        noJob.controller.startUrlAutoFill("https://jobs.example.com/job")
        assertTrue(noJob.controller.state.value.error.contains("请先新建岗位"))
        assertTrue(noJob.fetchInvocations.isEmpty())

        val noProvider = Harness()
        noProvider.label = ""
        noProvider.seed()
        noProvider.controller.startUrlAutoFill("https://jobs.example.com/job")
        assertTrue(noProvider.controller.state.value.error.contains("请先配置并选择文本 AI 服务商和模型"))
        assertTrue(noProvider.fetchInvocations.isEmpty())
    }

    @Test
    fun screenshotAutoFillUsesVisionRouteAndListsAppliedFields() {
        val harness = Harness()
        harness.seed()
        harness.screenshotRoute = JobAutoFillScreenshotRoute.VISION
        harness.screenshotLabel = "Vision · v"
        harness.controller.startScreenshotAutoFill(
            listOf(JobAutoFillImage("content://img/1", "Screenshot 1"), JobAutoFillImage("content://img/2", "Screenshot 2")),
        )
        var state = harness.controller.state.value
        assertNotNull(state.autoFill)
        assertEquals(JobAutoFillSource.SCREENSHOT, state.autoFill!!.source)
        assertEquals(JobAutoFillStage.RECOGNIZING_SCREENSHOT, state.autoFill!!.stage)
        assertEquals(JobAutoFillScreenshotRoute.VISION, state.autoFill!!.screenshotRoute)
        assertEquals(2, state.autoFill!!.imageCount)
        assertEquals("Vision · v", state.autoFill!!.providerLabel)
        val call = harness.screenshotInvocations.single()
        assertEquals(2, call.images.size)
        assertTrue(call.zh)

        val json = """{"title":"截图岗位","companyName":"截图公司","industry":"","location":"杭州","companySize":"","focusAreas":["关注点A"],"jdText":"截图 JD"}"""
        call.onToken(json)
        call.onDone(null)
        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.isBlank())
        val job = state.selectedJob!!
        assertEquals("截图岗位", job.title)
        assertEquals("截图公司", job.company.name)
        assertEquals("杭州", job.company.location)
        assertEquals("截图 JD", job.jdText)
        assertEquals("电商", job.company.industry)
        assertEquals("内推 / https://old.example.com/job/1", job.company.sourceNote)
        assertEquals(
            listOf(
                JobAutoFillField.TITLE,
                JobAutoFillField.COMPANY_NAME,
                JobAutoFillField.LOCATION,
                JobAutoFillField.FOCUS_AREAS,
                JobAutoFillField.JD_TEXT,
            ),
            state.autoFillApplied,
        )
        assertTrue(state.notice.contains("截图岗位".let { "岗位名称" }))
    }

    @Test
    fun screenshotAutoFillSupportsLocalOcrTextRouteAndRejectsInvalidInputs() {
        val harness = Harness()
        harness.seed()
        harness.screenshotRoute = JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT
        harness.screenshotLabel = "DeepSeek · deepseek-chat"
        harness.controller.startScreenshotAutoFill(listOf(JobAutoFillImage("content://img/1", "Screenshot 1")))
        assertEquals(JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT, harness.controller.state.value.autoFill!!.screenshotRoute)
        val call = harness.screenshotInvocations.single()
        call.onToken("""{"title":"OCR 岗位","companyName":"","industry":"","location":"","companySize":"","focusAreas":[],"jdText":"OCR JD"}""")
        call.onDone(null)
        var state = harness.controller.state.value
        assertEquals("OCR 岗位", state.selectedJob!!.title)
        assertEquals("OCR JD", state.selectedJob!!.jdText)
        assertEquals("示例公司", state.selectedJob!!.company.name)
        assertTrue(state.notice.contains("岗位名称") && state.notice.contains("岗位 JD"))

        val invalid = Harness()
        invalid.seed()
        invalid.controller.startScreenshotAutoFill(emptyList())
        assertTrue(invalid.controller.state.value.error.contains("1～3"))
        invalid.controller.startScreenshotAutoFill((1..4).map { JobAutoFillImage("content://img/$it", "S$it") })
        assertTrue(invalid.controller.state.value.error.contains("1～3"))
        assertTrue(invalid.screenshotInvocations.isEmpty())

        val noRoute = Harness()
        noRoute.seed()
        noRoute.screenshotRoute = JobAutoFillScreenshotRoute.NONE
        noRoute.controller.startScreenshotAutoFill(listOf(JobAutoFillImage("content://img/1", "S1")))
        assertTrue(noRoute.controller.state.value.error.contains("视觉模型"))
        assertTrue(noRoute.screenshotInvocations.isEmpty())
    }

    @Test
    fun switchingJobCancelsAutoFillAndDropsLateCallbacks() {
        val harness = Harness()
        val firstId = harness.seed(title = "岗位 A")
        val secondId = harness.seed(title = "岗位 B")
        harness.controller.selectJob(firstId)
        harness.controller.startUrlAutoFill("https://jobs.example.com/a")
        harness.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/a", "https://jobs.example.com/a", "A JD"),
        )
        val invocation = harness.invocations.single()
        assertTrue(harness.controller.state.value.isBusy)

        harness.controller.selectJob(secondId)
        assertTrue(invocation.call.canceled)
        var state = harness.controller.state.value
        assertNull(state.autoFill)
        assertEquals(secondId, state.selectedJobId)
        assertFalse(state.isBusy)

        invocation.onToken("""{"title":"迟到岗位 A","jdText":"迟到 JD"}""")
        invocation.onDone(null)
        state = harness.controller.state.value
        assertEquals(secondId, state.selectedJobId)
        assertEquals("岗位 A", state.jobs.first { it.id == firstId }.title)
        assertEquals("要求 Kotlin、Android、Jetpack Compose。", state.jobs.first { it.id == firstId }.jdText)
        assertEquals("岗位 B", state.jobs.first { it.id == secondId }.title)
        assertEquals("", state.notice)

        harness.controller.startScreenshotAutoFill(listOf(JobAutoFillImage("content://img/1", "S1")))
        val screenshotCall = harness.screenshotInvocations.single()
        harness.controller.deleteJob(secondId)
        assertTrue(screenshotCall.call.canceled)
        assertNull(harness.controller.state.value.autoFill)
        assertTrue(harness.controller.state.value.jobs.none { it.id == secondId })
        screenshotCall.onToken("""{"title":"迟到截图"}""")
        screenshotCall.onDone(null)
        state = harness.controller.state.value
        assertEquals(firstId, state.selectedJobId)
        assertEquals("岗位 A", state.selectedJob!!.title)
    }

    @Test
    fun cancelAndHostStopDiscardLateFetchTextAndScreenshotCallbacks() {
        val harness = Harness()
        val jobId = harness.seed()
        val before = harness.controller.state.value.selectedJob!!

        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        val fetchCall = harness.fetchInvocations.single()
        harness.controller.cancelActive()
        assertTrue(fetchCall.call.canceled)
        var state = harness.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.notice.contains("已取消自动填写"))
        assertTrue(state.error.isBlank())
        fetchCall.onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/job", "https://jobs.example.com/job", "late text"),
        )
        assertTrue(harness.invocations.isEmpty())
        assertEquals(before, harness.controller.state.value.selectedJob)

        harness.controller.startUrlAutoFill("https://jobs.example.com/job")
        harness.fetchInvocations.last().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/job", "https://jobs.example.com/job", "text"),
        )
        val textCall = harness.invocations.single()
        harness.controller.onHostStopped()
        assertTrue(textCall.call.canceled)
        assertNull(harness.controller.state.value.autoFill)
        textCall.onToken("""{"title":"迟到文本"}""")
        textCall.onDone(null)
        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertEquals(before, state.selectedJob)

        harness.controller.startScreenshotAutoFill(listOf(JobAutoFillImage("content://img/1", "S1")))
        val screenshotCall = harness.screenshotInvocations.single()
        harness.controller.onPageLeft()
        assertTrue(screenshotCall.call.canceled)
        assertNull(harness.controller.state.value.autoFill)
        screenshotCall.onToken("""{"title":"迟到截图"}""")
        screenshotCall.onDone(null)
        state = harness.controller.state.value
        assertNull(state.autoFill)
        assertEquals(before, state.selectedJob)
        assertEquals(jobId, state.selectedJobId)
    }

    @Test
    fun corruptedStorageBlocksAutoFillWritesAndLateCallbacksCannotPersist() {
        val corrupted = Harness(corrupted = true)
        corrupted.controller.startUrlAutoFill("https://jobs.example.com/job")
        assertTrue(corrupted.controller.state.value.storageCorrupted)
        assertTrue(corrupted.controller.state.value.error.contains("岗位数据读取失败"))
        assertTrue(corrupted.fetchInvocations.isEmpty())
        corrupted.controller.startScreenshotAutoFill(listOf(JobAutoFillImage("content://img/1", "S1")))
        assertTrue(corrupted.screenshotInvocations.isEmpty())
        assertEquals(0, corrupted.repo.saveCount)

        val failingSave = Harness()
        failingSave.seed()
        val before = failingSave.controller.state.value.selectedJob!!
        failingSave.repo.failSave = true
        failingSave.controller.startUrlAutoFill("https://jobs.example.com/job")
        failingSave.fetchInvocations.single().onResult(
            JobSourceFetchResult.Success("https://jobs.example.com/job", "https://jobs.example.com/job", "JD"),
        )
        val invocation = failingSave.invocations.single()
        invocation.onToken("""{"title":"不应保存","jdText":"新 JD"}""")
        invocation.onDone(null)
        val state = failingSave.controller.state.value
        assertNull(state.autoFill)
        assertTrue(state.error.contains("保存失败"))
        assertEquals(before, state.selectedJob)
    }

    @Test
    fun noticeAndFieldLabelsAreLocalizedAndStringsStayPaired() {
        val zhNotice = jobAutoFillNotice(listOf(JobAutoFillField.TITLE, JobAutoFillField.JD_TEXT), zh = true)
        assertTrue(zhNotice.contains("岗位名称") && zhNotice.contains("岗位 JD"))
        val enNotice = jobAutoFillNotice(listOf(JobAutoFillField.TITLE, JobAutoFillField.JD_TEXT), zh = false)
        assertTrue(enNotice.contains("Job title") && enNotice.contains("Job description"))

        fun resourceFile(path: String): File = listOf(File("src/main/res/$path"), File("app/src/main/res/$path"))
            .firstOrNull { it.isFile } ?: error("$path not found")
        fun keys(path: String): Set<String> =
            Regex("<string name=\"([^\"]+)\">").findAll(resourceFile(path).readText()).map { it.groupValues[1] }.toSet()

        val enKeys = keys("values/strings_job_analysis.xml")
        val zhKeys = keys("values-zh-rCN/strings_job_analysis.xml")
        assertEquals(enKeys, zhKeys)
        val required = setOf(
            "job_analysis_autofill_title",
            "job_analysis_autofill_url_action",
            "job_analysis_autofill_screenshot_action",
            "job_analysis_autofill_url_action_short",
            "job_analysis_autofill_screenshot_action_short",
            "job_analysis_autofill_cancel",
            "job_analysis_autofill_field_title",
            "job_analysis_autofill_field_source_note",
            "job_analysis_status_summary",
            "job_analysis_status_expand",
            "job_analysis_status_collapse",
            "job_analysis_unified_profile_title",
            "job_analysis_sync_session_jd",
            "job_analysis_sync_session_jd_done",
        )
        assertTrue(enKeys.containsAll(required))
    }

    @Test
    fun screenUsesCompactStageDropdownAndAutofillEntryAndReadmeStaysBilingual() {
        fun source(path: String): String = listOf(File("src/main/java/com/interviewassistant/android/$path"),
            File("app/src/main/java/com/interviewassistant/android/$path"))
            .firstOrNull { it.isFile }?.readText() ?: error("$path not found")
        val screen = source("JobAnalysisScreen.kt")
        assertTrue(screen.contains("DropdownMenu("))
        assertTrue(screen.contains("JobStage.entries.forEach"))
        assertTrue(screen.contains("R.string.job_analysis_autofill_title"))
        assertTrue(screen.contains("R.string.job_analysis_unified_profile_title"))
        assertTrue(screen.contains("R.string.job_analysis_status_summary"))
        assertTrue(screen.contains("HorizontalDivider("))
        assertTrue(screen.contains("R.string.job_analysis_sync_session_jd"))
        assertTrue(screen.contains("onSyncToSessionJd"))
        assertTrue(screen.contains("onPickScreenshot"))
        assertTrue(screen.contains("onUrlAutoFill"))
        val mainActivity = source("MainActivity.kt")
        assertTrue(mainActivity.contains("onSyncToSessionJd ="))
        assertTrue(mainActivity.contains("interview.setJd(jd)"))
        assertTrue(mainActivity.contains("R.string.job_analysis_sync_session_jd_done"))
        val viewModel = source("JobAnalysisViewModel.kt")
        assertTrue(viewModel.contains("JobSourceFetcher"))
        assertTrue(viewModel.contains("JobAutoFillScreenshotRoute.LOCAL_OCR_TEXT"))
        assertTrue(viewModel.contains("JdVisionImageEncoder"))

        fun readme(name: String): String = listOf(File("../$name"), File(name))
            .firstOrNull { it.isFile }?.readText() ?: error("$name not found")
        val zhReadme = readme("README.md")
        val enReadme = readme("README.en.md")
        listOf(
            "http/https", "onStop", "1～3", "视觉模型", "文字模型", "自动填写", "反爬", "紧凑",
        ).forEach { marker -> assertTrue("README.md missing $marker", zhReadme.contains(marker)) }
        listOf(
            "http/https", "onStop", "1–3", "vision model", "text model", "auto-fill", "anti-bot", "compact",
        ).forEach { marker -> assertTrue("README.en.md missing $marker", enReadme.contains(marker)) }
    }

    @Test
    fun jobAnalysisScreenRendersSingleNewJobButtonInJobsCard() {
        fun source(path: String): String = listOf(File("src/main/java/com/interviewassistant/android/$path"),
            File("app/src/main/java/com/interviewassistant/android/$path"))
            .firstOrNull { it.isFile }?.readText() ?: error("$path not found")
        val screen = source("JobAnalysisScreen.kt")
        val jobsCard = screen.substringAfter("SchemeBCard(title = jobsTitle)")
            .substringBefore("if (state.error.isNotBlank())")
        assertEquals(1, Regex("R\\.string\\.job_analysis_jobs_empty").findAll(screen).count())
        assertTrue(jobsCard.contains("R.string.job_analysis_jobs_empty"))
        assertTrue(jobsCard.contains("SchemeBPrimaryButton("))
        assertTrue(jobsCard.contains("SchemeBSecondaryButton("))
        assertEquals(2, Regex("R\\.string\\.job_analysis_new_job").findAll(jobsCard).count())
        assertTrue(jobsCard.contains("val canCreateJob = !state.isBusy && state.jobs.size < JOB_ANALYSIS_MAX_JOBS"))
        assertFalse(screen.contains("if (job == null)"))
    }
}
