package com.example.data.scraper

import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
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

@Singleton
class GlassdoorScraper @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val secureVault: SecureVault
) {

    suspend fun scrapeJobs(
        keywords: String,
        location: String,
        pageNum: Int = 1,
        limit: Int = 15,
        onStatus: (String) -> Unit = {}
    ): ScrapeBatchResult = withContext(Dispatchers.IO) {
        val session = secureVault.glassdoorSession.value
        val ua = session.userAgent
            .takeIf { it.isNotBlank() && !it.contains("; wv") }
            ?: LinkedInScraper.DEFAULT_DESKTOP_UA

        val hosts = buildList {
            if (isLikelyIndiaLocation(location)) {
                add("https://www.glassdoor.co.in")
                add("https://www.glassdoor.com")
            } else {
                add("https://www.glassdoor.com")
                add("https://www.glassdoor.co.in")
            }
        }

        var lastResult = ScrapeBatchResult(emptyList(), "Glassdoor returned 0 jobs")

        for (host in hosts) {
            val url = "$host/Job/jobs.htm?sc.keyword=${encode(keywords)}&locN=${encode(location)}&p=$pageNum"
            onStatus("Glassdoor (${host.substringAfter("www.")}, page $pageNum)...")

            val res = fetchFromHost(host, url, ua, session.cookies, limit, pageNum)
            lastResult = res
            onStatus(res.note)
            if (res.jobs.isNotEmpty()) {
                return@withContext res
            }
        }

        lastResult
    }

    private fun fetchFromHost(
        host: String,
        url: String,
        ua: String,
        cookies: String,
        limit: Int,
        pageNum: Int
    ): ScrapeBatchResult {
        return runCatching {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "$host/Job/index.htm")
                .header("Upgrade-Insecure-Requests", "1")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "same-origin")

            if (cookies.isNotBlank()) {
                reqBuilder.header("Cookie", cookies)
            }

            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString().lowercase()
                if (finalUrl.contains("member/profile") || finalUrl.contains("/login") || resp.code == 401) {
                    secureVault.markGlassdoorExpired()
                    return ScrapeBatchResult(
                        jobs = emptyList(),
                        note = "Glassdoor redirected to login (HTTP ${resp.code}) — re-authenticate in Settings",
                        sessionExpired = true
                    )
                }
                if (resp.code == 403 || resp.code == 429) {
                    return ScrapeBatchResult(
                        jobs = emptyList(),
                        note = "Glassdoor Cloudflare/rate-limit (HTTP ${resp.code}); enable LinkedIn or use HTML snapshot import",
                        sessionExpired = false
                    )
                }

                val html = resp.body?.string().orEmpty()
                if (html.contains("Just a moment", ignoreCase = true) && html.contains("cloudflare", ignoreCase = true)) {
                    return ScrapeBatchResult(
                        jobs = emptyList(),
                        note = "Glassdoor Cloudflare challenge — refresh session in Settings or enable LinkedIn",
                        sessionExpired = true
                    )
                }

                val rscJobs = GlassdoorRscParser.parseHtml(html)
                val parsed = (if (rscJobs.isNotEmpty()) rscJobs else parseHtmlCardsFallback(html, host)).take(limit)
                ScrapeBatchResult(
                    jobs = parsed,
                    note = "Glassdoor HTTP ${resp.code}: parsed ${parsed.size} jobs (page $pageNum)"
                )
            }
        }.getOrElse { err ->
            ScrapeBatchResult(
                jobs = emptyList(),
                note = "Glassdoor error: ${err.message ?: "network failure"}"
            )
        }
    }

    private fun parseHtmlCardsFallback(html: String, host: String): List<JobDomain> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html)
        val cards = doc.select("li[data-test=jobListing], div.JobCard_jobCardContainer__arQlW, article")
        val results = mutableListOf<JobDomain>()
        for (card in cards) {
            val titleEl = card.selectFirst("a[data-test=job-title], a[data-test=job-link], h2, h3") ?: continue
            val title = titleEl.text().trim()
            if (title.isBlank()) continue
            val company = card.selectFirst("[data-test=employer-name], span[class*=EmployerProfile]")?.text()?.trim()
                .orEmpty().ifBlank { "Unknown Company" }
            val location = card.selectFirst("[data-test=emp-location], div[class*=location]")?.text()?.trim()
                .orEmpty().ifBlank { "Not specified" }
            val salary = card.selectFirst("[data-test=detailSalary]")?.text()?.trim().orEmpty()
            val href = titleEl.attr("href").trim()
            val fullUrl = when {
                href.startsWith("http") -> href
                href.startsWith("/") -> "$host$href"
                else -> ""
            }
            val snippet = card.selectFirst("[data-test=descSnippet]")?.text()?.trim().orEmpty()
            results.add(
                JobDomain(
                    dedupKey = DedupHasher.computeDedupKey(title, company, location),
                    title = title,
                    company = company,
                    location = location,
                    salary = salary,
                    aboutJob = snippet,
                    url = fullUrl,
                    sources = listOf(JobSource.GLASSDOOR.displayName)
                )
            )
        }
        return results
    }

    fun parseLocalHtmlSnapshot(html: String): List<JobDomain> {
        val rsc = GlassdoorRscParser.parseHtml(html)
        return if (rsc.isNotEmpty()) rsc else parseHtmlCardsFallback(html, "https://www.glassdoor.com")
    }

    private fun isLikelyIndiaLocation(location: String): Boolean {
        val l = location.lowercase()
        return listOf("india", "pune", "bengaluru", "bangalore", "mumbai", "hyderabad", "chennai", "delhi", "noida", "gurgaon", "gurugram")
            .any { l.contains(it) }
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")
}
