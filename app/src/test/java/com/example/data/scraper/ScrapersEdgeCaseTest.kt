package com.example.data.scraper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.security.SecureVault
import com.example.domain.model.AuthStatus
import com.example.domain.model.JobSource
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScrapersEdgeCaseTest {

    private lateinit var context: Context
    private lateinit var secureVault: SecureVault

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        secureVault = SecureVault(context)
        secureVault.clearLinkedInSession()
        secureVault.clearGlassdoorSession()
    }

    // =========================================================================
    // 1. GlassdoorRscParser Edge Cases
    // =========================================================================

    @Test
    fun glassdoorRscParser_blankOrPlainHtml_returnsEmptyList() {
        assertTrue(GlassdoorRscParser.parseHtml("").isEmpty())
        assertTrue(GlassdoorRscParser.parseHtml("   \n\t  ").isEmpty())
        assertTrue(GlassdoorRscParser.parseHtml("<html><body><h1>No jobs here</h1></body></html>").isEmpty())
    }

    @Test
    fun glassdoorRscParser_nextDataFallback_parsesNestedItemsMissingOptionalsAndEntities() {
        val html = """
            <html>
              <head>
                <script id="__NEXT_DATA__" type="application/json">
                  {
                    "props": {
                      "pageProps": {
                        "jobListings": {
                          "items": [
                            {
                              "jobview": {
                                "header": {
                                  "jobTitleText": "QA Automation Engineer",
                                  "listingId": 99887766,
                                  "payPeriodAdjustedPay": { "p10": 1200000, "p90": 1800000 }
                                },
                                "job": {
                                  "descriptionFragmentsText": [
                                    "<p>Build &amp; maintain Selenium suites</p>",
                                    "<div>API testing with REST &gt; GraphQL</div>"
                                  ]
                                }
                              }
                            },
                            {
                              "jobview": {
                                "header": {
                                  "jobTitleText": "SDET Lead",
                                  "employer": { "shortName": "Acme Labs" },
                                  "locationName": "Bengaluru",
                                  "seoJobLink": "/job-listing/sdet-lead-123.htm",
                                  "payCurrency": "USD",
                                  "payPeriodAdjustedPay": { "p50": 145000 }
                                },
                                "job": {
                                  "description": "<b>Own CI/CD &amp; QA pipelines</b>"
                                }
                              }
                            },
                            {
                              "jobview": {
                                "header": {
                                  "jobTitleText": "   "
                                }
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                </script>
              </head>
            </html>
        """.trimIndent()

        val jobs = GlassdoorRscParser.parseHtml(html)
        assertEquals(2, jobs.size)

        val first = jobs[0]
        assertEquals("QA Automation Engineer", first.title)
        assertEquals("Unknown Employer", first.company)
        assertEquals("Not specified", first.location)
        assertEquals("INR 1200000 - 1800000", first.salary)
        assertEquals("https://www.glassdoor.com/job-listing/j?jl=99887766", first.url)
        assertTrue(first.aboutJob.contains("Build & maintain Selenium suites"))
        assertTrue(first.aboutJob.contains("REST > GraphQL"))
        assertEquals(listOf(JobSource.GLASSDOOR.displayName), first.sources)

        val second = jobs[1]
        assertEquals("SDET Lead", second.title)
        assertEquals("Acme Labs", second.company)
        assertEquals("Bengaluru", second.location)
        assertEquals("USD 145000", second.salary)
        assertEquals("https://www.glassdoor.com/job-listing/sdet-lead-123.htm", second.url)
        assertEquals("Own CI/CD & QA pipelines", second.aboutJob)
    }

    @Test
    fun glassdoorRscParser_buildChunkMap_stripsNextFlightTextPrefixAndIgnoresMalformedLines() {
        val payload = """
            1a:T1b,{"jobTitleText":"Backend Engineer"}
            2b:{"nested":"value"}
            not-a-valid-chunk-line
            
            3c:Tdeadbeef,plain text
        """.trimIndent()

        val map = GlassdoorRscParser.buildChunkMap(payload)
        assertEquals(3, map.size)
        assertEquals("""{"jobTitleText":"Backend Engineer"}""", map["1a"])
        assertEquals("""{"nested":"value"}""", map["2b"])
        assertEquals("plain text", map["3c"])
    }

    @Test
    fun glassdoorRscParser_malformedAndTruncatedFlightPayload_doesNotThrow() {
        val truncatedHtml = """
            <html><body>
            <script>self.__next_f.push([1,"1a:{\"pageProps\":{\"jobListings\":[{\"jobTitleText\":\"Broken"])</script>
            <script id="__NEXT_DATA__">{invalid json!!!</script>
            </body></html>
        """.trimIndent()

        val jobs = GlassdoorRscParser.parseHtml(truncatedHtml)
        assertTrue(jobs.isEmpty())
    }

    @Test
    fun glassdoorRscParser_deduplicatesIdenticalListingsAndSupportsP10OnlyAndBareSeoLink() {
        val html = """
            <html><head><script id="__NEXT_DATA__">
            {
              "jobListings": [
                {
                  "jobTitleText": "Platform QA",
                  "employerNameFromSearch": "Orbit Systems",
                  "locationName": "Pune",
                  "seoJobLink": "job-listing/platform-qa.htm",
                  "payPeriodAdjustedPay": { "p10": 900000, "payCurrency": "INR" }
                },
                {
                  "jobTitleText": "Platform QA",
                  "employerNameFromSearch": "Orbit Systems",
                  "locationName": "Pune",
                  "seoJobLink": "https://www.glassdoor.com/job-listing/platform-qa-dup.htm"
                }
              ]
            }
            </script></head></html>
        """.trimIndent()

        val jobs = GlassdoorRscParser.parseHtml(html)
        assertEquals(1, jobs.size)
        assertEquals("INR 900000+", jobs[0].salary)
        assertEquals("https://www.glassdoor.com/job-listing/platform-qa.htm", jobs[0].url)
    }

    // =========================================================================
    // 2. GlassdoorScraper HTTP, Fallback, Session Expiry & Error Cases
    // =========================================================================

    @Test
    fun glassdoorScraper_hostOrderDependsOnIndiaLocationAndFallsBackOnPrimaryFailure() = runTest {
        val requestedHosts = mutableListOf<String>()
        val client = mockOkHttpClient { req ->
            requestedHosts.add(req.url.host)
            if (req.url.host == "www.glassdoor.co.in") {
                htmlResponse(req, 500, "Internal Server Error")
            } else {
                htmlResponse(
                    req,
                    200,
                    """
                    <html><body>
                      <li data-test="jobListing">
                        <a data-test="job-title" href="/job-listing/qa-1.htm">QA Engineer &amp; SDET</a>
                        <span data-test="employer-name">Nimbus Tech</span>
                        <div data-test="emp-location">Pune, India</div>
                        <span data-test="detailSalary">₹14L - ₹20L</span>
                        <div data-test="descSnippet">Playwright and Kotlin automation</div>
                      </li>
                    </body></html>
                    """.trimIndent()
                )
            }
        }

        val scraper = GlassdoorScraper(client, secureVault)
        val result = scraper.scrapeJobs(keywords = "QA", location = "Pune, India", pageNum = 1, limit = 10)

        assertEquals(listOf("www.glassdoor.co.in", "www.glassdoor.com"), requestedHosts)
        assertEquals(1, result.jobs.size)
        assertEquals("QA Engineer & SDET", result.jobs[0].title)
        assertEquals("Nimbus Tech", result.jobs[0].company)
        assertEquals("https://www.glassdoor.com/job-listing/qa-1.htm", result.jobs[0].url)
        assertEquals("₹14L - ₹20L", result.jobs[0].salary)
        assertFalse(result.sessionExpired)
    }

    @Test
    fun glassdoorScraper_nonIndiaLocation_prefersDotComFirst() = runTest {
        val requestedHosts = mutableListOf<String>()
        val client = mockOkHttpClient { req ->
            requestedHosts.add(req.url.host)
            htmlResponse(
                req,
                200,
                """<article><a data-test="job-link" href="https://www.glassdoor.com/job/1">Automation Lead</a></article>"""
            )
        }

        val scraper = GlassdoorScraper(client, secureVault)
        val result = scraper.scrapeJobs(keywords = "Automation", location = "Berlin, Germany", limit = 5)

        assertEquals(listOf("www.glassdoor.com"), requestedHosts)
        assertEquals(1, result.jobs.size)
        assertEquals("Unknown Company", result.jobs[0].company)
        assertEquals("Not specified", result.jobs[0].location)
    }

    @Test
    fun glassdoorScraper_http401MarksSessionExpired() = runTest {
        secureVault.saveGlassdoorSession("gd_session=abc", "CustomUA/1.0", AuthStatus.CONNECTED)
        val client = mockOkHttpClient { req ->
            htmlResponse(req, 401, "Unauthorized")
        }

        val scraper = GlassdoorScraper(client, secureVault)
        val result = scraper.scrapeJobs("QA", "Remote", limit = 5)

        assertTrue(result.jobs.isEmpty())
        assertTrue(result.sessionExpired)
        assertEquals(AuthStatus.EXPIRED, secureVault.glassdoorSession.value.status)
    }

    @Test
    fun glassdoorScraper_http403And429AndCloudflareChallenge_handledWithoutCrash() = runTest {
        for (code in listOf(403, 429)) {
            val client = mockOkHttpClient { req -> htmlResponse(req, code, "Blocked") }
            val result = GlassdoorScraper(client, secureVault).scrapeJobs("QA", "London", limit = 5)
            assertTrue(result.jobs.isEmpty())
            assertFalse(result.sessionExpired)
            assertTrue(result.note.contains("HTTP $code"))
        }

        val cfClient = mockOkHttpClient { req ->
            htmlResponse(req, 200, "<html><title>Just a moment...</title><body>Checking Cloudflare browser</body></html>")
        }
        val cfResult = GlassdoorScraper(cfClient, secureVault).scrapeJobs("QA", "London", limit = 5)
        assertTrue(cfResult.jobs.isEmpty())
        assertTrue(cfResult.sessionExpired)
        assertTrue(cfResult.note.contains("Cloudflare", ignoreCase = true))
    }

    @Test
    fun glassdoorScraper_networkTimeout_returnsEmptyResultWithErrorNote() = runTest {
        val client = mockOkHttpClient { throw SocketTimeoutException("read timed out") }
        val result = GlassdoorScraper(client, secureVault).scrapeJobs("QA", "Austin", limit = 5)

        assertTrue(result.jobs.isEmpty())
        assertTrue(result.note.contains("read timed out"))
    }

    @Test
    fun glassdoorScraper_parseLocalHtmlSnapshot_usesFallbackWhenNoRscPayload() {
        val html = """
            <div class="JobCard_jobCardContainer__arQlW">
              <h2>Staff QA Engineer</h2>
            </div>
        """.trimIndent()
        val scraper = GlassdoorScraper(OkHttpClient(), secureVault)
        val parsed = scraper.parseLocalHtmlSnapshot(html)

        assertEquals(1, parsed.size)
        assertEquals("Staff QA Engineer", parsed[0].title)
        assertEquals("Unknown Company", parsed[0].company)
    }

    // =========================================================================
    // 3. LinkedInScraper HTML Parsing, Auth Fallback, Dedup Skip & Network Errors
    // =========================================================================

    @Test
    fun linkedInScraper_parseCardsFromHtml_handlesEntitiesMissingOptionalsSignInSkipAndUrlVariants() {
        val html = """
            <ul>
              <li>
                <div class="base-card" data-entity-urn="urn:li:jobPosting:3912345678">
                  <h3 class="base-search-card__title">Senior QA &amp; Automation</h3>
                  <h4 class="base-search-card__subtitle">Alpha Corp</h4>
                  <span class="job-search-card__location">Pune, India</span>
                  <span class="job-search-card__salary-info">₹18L/yr</span>
                  <a class="base-card__full-link" href="/jobs/view/3912345678?trk=public">View</a>
                </div>
              </li>
              <li>
                <div class="base-card">
                  <h3 class="base-search-card__title">Sign in to view more jobs</h3>
                </div>
              </li>
              <li>
                <div class="job-search-card">
                  <h3>SDET Contract</h3>
                  <a href="https://www.linkedin.com/jobs/view/sdet-contract-4098765432?refId=xyz">Link</a>
                </div>
              </li>
            </ul>
        """.trimIndent()

        val scraper = LinkedInScraper(OkHttpClient(), secureVault)
        val parsed = scraper.parseCardsFromHtml(html)

        // Note: doc.select("li, div.base-card, div.job-search-card") matches both outer <li> and inner <div>;
        // deduplication happens in scrapeJobs(), while parseCardsFromHtml extracts valid fields cleanly.
        assertTrue(parsed.none { it.title.contains("Sign in", ignoreCase = true) })

        val first = parsed.first { it.externalId == "3912345678" }
        assertEquals("Senior QA & Automation", first.title)
        assertEquals("Alpha Corp", first.company)
        assertEquals("Pune, India", first.location)
        assertEquals("₹18L/yr", first.salary)
        assertEquals("https://www.linkedin.com/jobs/view/3912345678", first.url)

        val second = parsed.first { it.externalId == "4098765432" }
        assertEquals("SDET Contract", second.title)
        assertEquals("Unknown Company", second.company)
        assertEquals("Not specified", second.location)
        assertEquals("https://www.linkedin.com/jobs/view/sdet-contract-4098765432", second.url)
    }

    @Test
    fun linkedInScraper_parseCardsFromHtml_blankOrMalformedHtml_returnsEmpty() {
        val scraper = LinkedInScraper(OkHttpClient(), secureVault)
        assertTrue(scraper.parseCardsFromHtml("").isEmpty())
        assertTrue(scraper.parseCardsFromHtml("<div><span>broken html<<<").isEmpty())
    }

    @Test
    fun linkedInScraper_guestApi_fetchesSecondaryDescriptionAndSkipsKnownDedupKeys() = runTest {
        val jobPostingRequests = mutableListOf<String>()
        val listHtml = """
            <ul>
              <li>
                <div class="base-card" data-entity-urn="urn:li:jobPosting:5000001">
                  <h3 class="base-search-card__title">QA Engineer</h3>
                  <h4 class="base-search-card__subtitle">Beta Inc</h4>
                  <span class="job-search-card__location">Pune</span>
                  <a class="base-card__full-link" href="https://www.linkedin.com/jobs/view/5000001">View</a>
                </div>
              </li>
              <li>
                <div class="base-card" data-entity-urn="urn:li:jobPosting:5000002">
                  <h3 class="base-search-card__title">SDET</h3>
                  <h4 class="base-search-card__subtitle">Gamma Inc</h4>
                  <span class="job-search-card__location">Mumbai</span>
                  <a class="base-card__full-link" href="https://www.linkedin.com/jobs/view/5000002">View</a>
                </div>
              </li>
            </ul>
        """.trimIndent()

        val client = mockOkHttpClient { req ->
            val url = req.url.toString()
            when {
                url.contains("seeMoreJobPostings") -> htmlResponse(req, 200, listHtml)
                url.contains("jobPosting/") -> {
                    jobPostingRequests.add(url)
                    htmlResponse(
                        req,
                        200,
                        """<div class="show-more-less-html__markup">Automated testing with Kotlin, Appium, and CI pipelines.</div>"""
                    )
                }
                else -> htmlResponse(req, 404, "")
            }
        }

        val scraper = LinkedInScraper(client, secureVault)
        val knownKey = com.example.domain.engine.DedupHasher.computeDedupKey("SDET", "Gamma Inc", "Mumbai")
        val result = scraper.scrapeJobs(
            keywords = "QA",
            location = "India",
            limit = 10,
            pageIndex = 1,
            knownDedupKeys = setOf(knownKey)
        )

        assertEquals(2, result.jobs.size)
        assertFalse(result.sessionExpired)
        // Only job 5000001 should trigger secondary description fetch; 5000002 is in knownDedupKeys
        assertEquals(1, jobPostingRequests.size)
        assertTrue(jobPostingRequests[0].endsWith("/5000001"))
        val fetched = result.jobs.first { it.externalId == "5000001" }
        assertTrue(fetched.aboutJob.contains("Kotlin, Appium"))
        val skipped = result.jobs.first { it.externalId == "5000002" }
        assertEquals("", skipped.aboutJob)
    }

    @Test
    fun linkedInScraper_auth401MarksSessionExpiredAndFallsBackToGuestApi() = runTest {
        secureVault.saveLinkedInSession("li_at=expired_token; JSESSIONID=123", "Mozilla/5.0 Desktop", AuthStatus.CONNECTED)
        val seenUrls = mutableListOf<String>()

        val client = mockOkHttpClient { req ->
            val url = req.url.toString()
            seenUrls.add(url)
            when {
                url.contains("/jobs/search/") -> htmlResponse(req, 401, "Login required")
                url.contains("seeMoreJobPostings") -> htmlResponse(
                    req,
                    200,
                    """
                    <div class="base-card" data-entity-urn="urn:li:jobPosting:6100001">
                      <h3 class="base-search-card__title">Mobile QA Engineer</h3>
                      <h4 class="base-search-card__subtitle">Delta Labs</h4>
                      <span class="job-search-card__location">Hyderabad</span>
                    </div>
                    """.trimIndent()
                )
                url.contains("jobPosting/6100001") -> htmlResponse(req, 500, "Server error")
                else -> htmlResponse(req, 404, "")
            }
        }

        val scraper = LinkedInScraper(client, secureVault)
        val result = scraper.scrapeJobs("Mobile QA", "Hyderabad", limit = 10, pageIndex = 1)

        assertTrue(result.sessionExpired)
        assertEquals(AuthStatus.EXPIRED, secureVault.linkedInSession.value.status)
        assertEquals(1, result.jobs.size)
        assertEquals("Mobile QA Engineer", result.jobs[0].title)
        assertTrue(seenUrls.any { it.contains("/jobs/search/") })
        assertTrue(seenUrls.any { it.contains("seeMoreJobPostings") })
    }

    @Test
    fun linkedInScraper_httpErrorsAndNetworkExceptions_returnEmptyWithoutCrashing() = runTest {
        for (code in listOf(403, 429, 500)) {
            val client = mockOkHttpClient { req -> htmlResponse(req, code, "") }
            val result = LinkedInScraper(client, secureVault).scrapeJobs("QA", "Remote", limit = 5, pageIndex = 1)
            assertTrue(result.jobs.isEmpty())
            assertTrue(result.note.contains("HTTP $code"))
        }

        val ioClient = mockOkHttpClient { throw IOException("Connection reset by peer") }
        val ioResult = LinkedInScraper(ioClient, secureVault).scrapeJobs("QA", "Remote", limit = 5, pageIndex = 1)
        assertTrue(ioResult.jobs.isEmpty())
        assertTrue(ioResult.note.contains("Connection reset by peer"))
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun mockOkHttpClient(handler: (okhttp3.Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

    private fun htmlResponse(request: okhttp3.Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build()
    }
}
