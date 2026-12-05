package com.example

import com.example.data.scraper.GlassdoorRscParser
import com.example.domain.engine.JobJsonNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NormalizerAndGlassdoorRscTest {

    @Test
    fun `normalizeJsonPayload unwraps wrapper keys, normalizes aliases, flattens salary and merges lists`() {
        val payload = """
            {
              "postings": [
                {
                  "job_title": "SDET - Mobile Automation",
                  "employer": "FinPulse Labs",
                  "city": "Pune, India",
                  "req_exp": "2-4 years",
                  "apply_url": "https://example.com/jobs/99",
                  "compensation": {
                    "pay": {
                      "formatted": "INR 12L - 18L"
                    }
                  },
                  "jobSummary": "Own end-to-end Android and API test automation.",
                  "responsibilities": ["Build Espresso & Robolectric suites", "Maintain CI gates"],
                  "must_have_skills": ["Kotlin", "Appium", "RestAssured"]
                }
              ]
            }
        """.trimIndent()

        val normalized = JobJsonNormalizer.normalizeJsonPayload(payload)
        assertEquals(1, normalized.size)
        val job = normalized.first()
        assertEquals("SDET - Mobile Automation", job.title)
        assertEquals("FinPulse Labs", job.company)
        assertEquals("Pune, India", job.location)
        assertEquals("2-4 years", job.experienceRequired)
        assertEquals("https://example.com/jobs/99", job.url)
        assertEquals("INR 12L - 18L", job.salary)
        assertTrue(job.aboutJob.contains("Own end-to-end Android"))
        assertTrue(job.aboutJob.contains("Responsibilities:"))
        assertTrue(job.aboutJob.contains("Kotlin"))
        assertEquals(64, job.dedupKey.length)
    }

    @Test
    fun `glassdoor RSC parser resolves nested dollar references and handles cycles safely`() {
        val flightPayload = listOf(
            """1a:{"p10":900000,"p90":1500000,"payCurrency":"INR"}""",
            """1b:["Automate API regression tests","Collaborate with QA leads"]""",
            """1c:{"selfCycle":"${'$'}1c","name":"PulseCloud Systems"}""",
            """1d:{"pageProps":{"jobListings":[{"jobview":{"header":{"jobTitleText":"QA Automation Engineer","employer":"${'$'}1c","locationName":"Pune","seoJobLink":"/job-listing/qa-pune-123.htm","payPeriodAdjustedPay":"${'$'}1a"},"job":{"listingId":"100998877","descriptionFragmentsText":"${'$'}1b"}}}]}}"""
        ).joinToString("\n")

        val escaped = flightPayload
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")

        val fakeHtml = """
            <html>
              <head><title>Glassdoor Jobs</title></head>
              <body>
                <script>self.__next_f.push([1,"$escaped"])</script>
              </body>
            </html>
        """.trimIndent()

        val jobs = GlassdoorRscParser.parseHtml(fakeHtml)
        assertEquals(1, jobs.size)
        val job = jobs.first()
        assertEquals("QA Automation Engineer", job.title)
        assertEquals("PulseCloud Systems", job.company)
        assertEquals("Pune", job.location)
        assertEquals("100998877", job.externalId)
        assertEquals("https://www.glassdoor.com/job-listing/qa-pune-123.htm", job.url)
        assertEquals("INR 900000 - 1500000", job.salary)
        assertTrue(job.aboutJob.contains("Automate API regression tests"))
    }
}
