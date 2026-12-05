package com.example.data.scraper

import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
import com.example.domain.model.AuthStatus
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

data class ScrapeBatchResult(
    val jobs: List<JobDomain>,
    val note: String,
    val sessionExpired: Boolean = false
)

@Singleton
class LinkedInScraper @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val secureVault: SecureVault
) {

    private val freshnessWindows = listOf(
        "r7200" to "2h",
        "r21600" to "6h",
        "r43200" to "12h",
        "r64800" to "18h",
        "r86400" to "24h",
        "" to "All-Time"
    )

    suspend fun scrapeJobs(
        keywords: String,
        location: String,
        limit: Int,
        startOffset: Int = 0,
        pageIndex: Int = 0,
        knownDedupKeys: Set<String> = emptySet(),
        onStatus: (String) -> Unit = {}
    ): ScrapeBatchResult = withContext(Dispatchers.IO) {
        val collected = LinkedHashMap<String, JobDomain>()
        val seenIds = mutableSetOf<String>()
        val session = secureVault.linkedInSession.value
        val hasAuthCookies = session.status == AuthStatus.CONNECTED && session.cookies.contains("li_at=")
        val userAgent = session.userAgent
            .takeIf { it.isNotBlank() && !it.contains("; wv") }
            ?: DEFAULT_DESKTOP_UA
        var authExpired = false
        var lastHttpNote = ""

        // Page 0 prioritizes freshest 24h/7d listings; Page 1+ deep-paginates All-Time in clean 25-card steps
        val pageQueries: List<Triple<String, String, Int>> = when (pageIndex) {
            0 -> listOf(
                Triple("r86400", "24h", 0),
                Triple("r604800", "7d", 0)
            )
            1 -> listOf(Triple("", "All-Time", 0))
            else -> listOf(Triple("", "All-Time", maxOf(startOffset, (pageIndex - 1) * 25)))
        }

        val pageCap = maxOf(limit, 25)
        for ((tprCode, windowLabel, queryOffset) in pageQueries) {
            if (collected.size >= pageCap) break
            onStatus("LinkedIn ($windowLabel, offset $queryOffset)...")

            var batch = emptyList<JobDomain>()
            if (hasAuthCookies && !authExpired) {
                val authResult = fetchAuthenticatedSearch(
                    keywords = keywords,
                    location = location,
                    tpr = tprCode,
                    startOffset = queryOffset,
                    cookies = session.cookies,
                    userAgent = userAgent
                )
                lastHttpNote = authResult.note
                if (authResult.sessionExpired) {
                    authExpired = true
                    secureVault.markLinkedInExpired()
                    onStatus("LinkedIn session expired — switching to Guest API")
                } else {
                    batch = authResult.jobs
                }
            }

            // Seamless Guest API fallback whenever authenticated DOM yields 0 cards or no session
            if (batch.isEmpty()) {
                val guestRes = fetchGuestApiSearch(
                    keywords = keywords,
                    location = location,
                    tpr = tprCode,
                    startOffset = queryOffset,
                    userAgent = userAgent
                )
                batch = guestRes.jobs
                lastHttpNote = guestRes.note
                onStatus("LinkedIn Guest ($windowLabel, offset $queryOffset): ${guestRes.note}")
            }

            for (rawJob in batch) {
                if (collected.size >= pageCap) break
                val idKey = rawJob.externalId.takeIf { it.isNotBlank() }
                val titleCompanyKey = "${rawJob.title.lowercase()}|${rawJob.company.lowercase()}"
                if (idKey != null && !seenIds.add(idKey)) continue
                if (collected.containsKey(titleCompanyKey)) continue

                // Skip expensive secondary JD fetch for jobs already seen this run or cached in DB
                val shouldFetchDesc = rawJob.dedupKey !in knownDedupKeys &&
                    rawJob.aboutJob.length < 80 &&
                    rawJob.externalId.isNotBlank()

                val fullJob = if (shouldFetchDesc) {
                    val fetchedDesc = fetchJobDescription(
                        jobId = rawJob.externalId,
                        cookies = if (hasAuthCookies && !authExpired) session.cookies else "",
                        userAgent = userAgent
                    )
                    if (fetchedDesc.isNotBlank()) rawJob.copy(aboutJob = fetchedDesc) else rawJob
                } else {
                    rawJob
                }
                collected[titleCompanyKey] = fullJob
            }
        }

        val modeLabel = when {
            authExpired -> "LinkedIn session expired; Guest API"
            hasAuthCookies -> "LinkedIn authenticated + Guest fallback"
            else -> "LinkedIn Guest API"
        }

        val detailSuffix = if (collected.isEmpty() && lastHttpNote.isNotBlank()) " — $lastHttpNote" else ""
        ScrapeBatchResult(
            jobs = collected.values.toList(),
            note = "$modeLabel (${collected.size} jobs$detailSuffix)",
            sessionExpired = authExpired
        )
    }

    private fun fetchAuthenticatedSearch(
        keywords: String,
        location: String,
        tpr: String,
        startOffset: Int,
        cookies: String,
        userAgent: String
    ): ScrapeBatchResult {
        val url = buildString {
            append("https://www.linkedin.com/jobs/search/?keywords=")
            append(encode(keywords))
            append("&location=").append(encode(location))
            if (tpr.isNotBlank()) append("&f_TPR=").append(tpr)
            if (startOffset > 0) append("&start=").append(startOffset)
        }

        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Cookie", cookies)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (finalUrl.contains("/login") || finalUrl.contains("/checkpoint") || resp.code == 401) {
                    return ScrapeBatchResult(emptyList(), "HTTP ${resp.code} auth redirect", sessionExpired = true)
                }
                val html = resp.body?.string().orEmpty()
                val jobs = parseCardsFromHtml(html)
                ScrapeBatchResult(jobs, "HTTP ${resp.code}, ${jobs.size} auth cards")
            }
        }.getOrElse {
            ScrapeBatchResult(emptyList(), "Auth fetch error: ${it.message}")
        }
    }

    private fun fetchGuestApiSearch(
        keywords: String,
        location: String,
        tpr: String,
        startOffset: Int,
        userAgent: String
    ): ScrapeBatchResult {
        val url = buildString {
            append("https://www.linkedin.com/jobs-guest/jobs/api/seeMoreJobPostings/search?keywords=")
            append(encode(keywords))
            append("&location=").append(encode(location))
            if (tpr.isNotBlank()) append("&f_TPR=").append(tpr)
            append("&start=").append(startOffset)
        }

        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.linkedin.com/jobs/search/")
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return ScrapeBatchResult(emptyList(), "HTTP ${resp.code}")
                }
                val html = resp.body?.string().orEmpty()
                val jobs = parseCardsFromHtml(html)
                ScrapeBatchResult(jobs, "HTTP ${resp.code}, ${jobs.size} cards")
            }
        }.getOrElse { err ->
            ScrapeBatchResult(emptyList(), "Network error: ${err.message ?: "failed"}")
        }
    }

    private fun fetchJobDescription(jobId: String, cookies: String, userAgent: String): String {
        val guestUrl = "https://www.linkedin.com/jobs-guest/jobs/api/jobPosting/$jobId"
        return runCatching {
            val reqBuilder = Request.Builder()
                .url(guestUrl)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html")
            if (cookies.isNotBlank()) reqBuilder.header("Cookie", cookies)

            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                val html = resp.body?.string().orEmpty()
                val doc = Jsoup.parse(html)
                val content = doc.selectFirst(".show-more-less-html__markup")
                    ?: doc.selectFirst(".jobs-description__content")
                    ?: doc.selectFirst("#job-details")
                    ?: doc.selectFirst(".description__text")
                content?.text()?.trim().orEmpty()
            }
        }.getOrDefault("")
    }

    internal fun parseCardsFromHtml(html: String): List<JobDomain> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html)
        val cards = doc.select("li, div.base-card, div.job-search-card")
        val results = mutableListOf<JobDomain>()

        for (card in cards) {
            val titleEl = card.selectFirst("h3.base-search-card__title, a.job-card-list__title, h3") ?: continue
            val companyEl = card.selectFirst("h4.base-search-card__subtitle, span.job-card-container__primary-description, h4")
            val locationEl = card.selectFirst("span.job-search-card__location, li.job-card-container__metadata-item")
            val linkEl = card.selectFirst("a.base-card__full-link, a.job-card-list__title, a[href*=/jobs/view/]")

            val title = titleEl.text().trim()
            val company = companyEl?.text()?.trim().orEmpty().ifBlank { "Unknown Company" }
            val location = locationEl?.text()?.trim().orEmpty().ifBlank { "Not specified" }
            val rawHref = linkEl?.attr("href").orEmpty().substringBefore("?")
            val entityUrn = card.selectFirst("[data-entity-urn]")?.attr("data-entity-urn").orEmpty()
            val jobId = extractJobId(entityUrn, rawHref)

            if (title.isBlank() || title.contains("Sign in", ignoreCase = true)) continue

            val fullUrl = when {
                rawHref.startsWith("http") -> rawHref
                rawHref.startsWith("/") -> "https://www.linkedin.com$rawHref"
                jobId.isNotBlank() -> "https://www.linkedin.com/jobs/view/$jobId/"
                else -> ""
            }

            val salary = card.selectFirst("span.job-search-card__salary-info")?.text()?.trim().orEmpty()

            results.add(
                JobDomain(
                    dedupKey = DedupHasher.computeDedupKey(title, company, location),
                    externalId = jobId,
                    title = title,
                    company = company,
                    location = location,
                    salary = salary,
                    url = fullUrl,
                    sources = listOf(JobSource.LINKEDIN.displayName)
                )
            )
        }
        return results
    }

    private fun extractJobId(urn: String, href: String): String {
        val urnId = urn.substringAfterLast(":").takeIf { it.all(Char::isDigit) && it.length >= 6 }
        if (urnId != null) return urnId
        val match = JOB_ID_REGEX.find(href)
        return match?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    companion object {
        private val JOB_ID_REGEX = Regex("""(?:/view/|currentJobId=|-)(\d{7,12})(?:[/?]|$)""")
        const val DEFAULT_DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
