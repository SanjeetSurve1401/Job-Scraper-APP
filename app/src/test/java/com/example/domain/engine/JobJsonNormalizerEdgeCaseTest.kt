package com.example.domain.engine

import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobJsonNormalizerEdgeCaseTest {

    @Test
    fun `normalizeJsonPayload parses fully populated job with all fields and round-trips via exportJobsToJson`() {
        val fullJson = """
            {
              "dedupKey": "custom_key_123",
              "externalId": "ext-9001",
              "title": "Senior Kotlin Developer",
              "company": "Atlas Systems",
              "location": "Bengaluru, India",
              "experience_required": "4-6 years",
              "salary": "INR 24L - 32L",
              "about_job": "Build scalable Android Jetpack Compose apps.",
              "url": "https://atlas.example.com/jobs/9001",
              "sources": ["LinkedIn", "Glassdoor", "LinkedIn"],
              "matchScore": 8,
              "matchExplanation": "Strong Kotlin and Compose alignment.",
              "atsScore": 91,
              "extraUnknownKey": {"nested": [1, 2, 3]},
              "anotherUnknownFlag": true
            }
        """.trimIndent()

        val jobs = JobJsonNormalizer.normalizeJsonPayload(fullJson)
        assertEquals(1, jobs.size)
        val job = jobs.single()
        assertEquals("custom_key_123", job.dedupKey)
        assertEquals("ext-9001", job.externalId)
        assertEquals("Senior Kotlin Developer", job.title)
        assertEquals("Atlas Systems", job.company)
        assertEquals("Bengaluru, India", job.location)
        assertEquals("4-6 years", job.experienceRequired)
        assertEquals("INR 24L - 32L", job.salary)
        assertEquals("Build scalable Android Jetpack Compose apps.", job.aboutJob)
        assertEquals("https://atlas.example.com/jobs/9001", job.url)
        assertEquals(listOf("LinkedIn", "Glassdoor"), job.sources)
        assertEquals(8, job.matchScore)
        assertTrue(job.isRecommended)
        assertEquals("Strong Kotlin and Compose alignment.", job.matchExplanation)
        assertEquals(91, job.atsScore)

        val exported = JobJsonNormalizer.exportJobsToJson(listOf(job))
        val reimported = JobJsonNormalizer.normalizeJsonPayload(exported)
        assertEquals(1, reimported.size)
        assertEquals(job.dedupKey, reimported.single().dedupKey)
        assertEquals(job.title, reimported.single().title)
        assertEquals(job.atsScore, reimported.single().atsScore)
    }

    @Test
    fun `normalizeJsonPayload unwraps nested wrappers, top-level arrays, and single-string source`() {
        val nestedPayload = """
            {
              "data": {
                "items": [
                  {
                    "position": "Staff Android Engineer",
                    "org": {"name": "Nimbus Corp"},
                    "work_location": {"text": "Remote - India"},
                    "source": "Glassdoor",
                    "job_id": "gd-55",
                    "salary": {"currency": "USD", "min": 120000, "max": 150000},
                    "matchScore": 6
                  }
                ]
              }
            }
        """.trimIndent()

        val jobs = JobJsonNormalizer.normalizeJsonPayload(nestedPayload)
        assertEquals(1, jobs.size)
        val job = jobs.single()
        assertEquals("Staff Android Engineer", job.title)
        assertEquals("Nimbus Corp", job.company)
        assertEquals("Remote - India", job.location)
        assertEquals("gd-55", job.externalId)
        assertEquals("USD 120000 - 150000", job.salary)
        assertEquals(listOf("Glassdoor"), job.sources)
        assertEquals(6, job.matchScore)
        assertFalse("Score of 6 must not be marked recommended (requires > 6)", job.isRecommended)
    }

    @Test
    fun `normalizeSingleObject applies defaults for missing optional fields and rejects objects lacking both title and company`() {
        val titleOnly = JobJsonNormalizer.normalizeSingleObject(JSONObject("""{"title": "QA Lead"}"""))
        assertNotNull(titleOnly)
        assertEquals("QA Lead", titleOnly!!.title)
        assertEquals("Unknown Company", titleOnly.company)
        assertEquals("Not specified", titleOnly.location)
        assertEquals(listOf(JobSource.MANUAL_IMPORT.displayName), titleOnly.sources)
        assertNull(titleOnly.matchScore)
        assertNull(titleOnly.atsScore)

        val companyOnly = JobJsonNormalizer.normalizeSingleObject(JSONObject("""{"company": "SoloCo"}"""))
        assertNotNull(companyOnly)
        assertEquals("Untitled Role", companyOnly!!.title)
        assertEquals("SoloCo", companyOnly.company)

        val neither = JobJsonNormalizer.normalizeSingleObject(JSONObject("""{"location": "Pune", "salary": "10L"}"""))
        assertNull(neither)
    }

    @Test
    fun `normalizeJsonPayload handles explicit null fields and unexpected field types safely`() {
        val json = """
            [
              {
                "title": "Backend Engineer",
                "company": "NullSafe Inc",
                "location": null,
                "experience_required": 3,
                "salary": {"payCurrency": "INR", "p50": 1800000},
                "url": null,
                "about_job": null,
                "dedupKey": null,
                "externalId": null,
                "sources": 12345,
                "matchScore": "not-a-number",
                "atsScore": 999,
                "matchExplanation": null,
                "skills": ["Kotlin", {"name": "PostgreSQL"}, "  "],
                "requirements": "REST APIs; Microservices\nDocker"
              },
              "not-an-object",
              42,
              null
            ]
        """.trimIndent()

        val jobs = JobJsonNormalizer.normalizeJsonPayload(json)
        assertEquals(1, jobs.size)
        val job = jobs.single()
        assertEquals("Backend Engineer", job.title)
        assertEquals("NullSafe Inc", job.company)
        assertEquals("Not specified", job.location)
        assertEquals("3", job.experienceRequired)
        assertEquals("INR 1800000", job.salary)
        assertEquals("", job.url)
        assertEquals("", job.externalId)
        assertEquals(64, job.dedupKey.length)
        assertEquals(listOf(JobSource.MANUAL_IMPORT.displayName), job.sources)
        assertNull(job.matchScore)
        assertNull("Out-of-range atsScore 999 must be rejected as null", job.atsScore)
        assertTrue(job.aboutJob.contains("- Kotlin"))
        assertTrue(job.aboutJob.contains("- PostgreSQL"))
        assertTrue(job.aboutJob.contains("- REST APIs"))
        assertTrue(job.aboutJob.contains("- Docker"))
    }

    @Test
    fun `normalizeJsonPayload handles empty strings, whitespace, and empty arrays cleanly`() {
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("").isEmpty())
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("   \n\t  ").isEmpty())
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("[]").isEmpty())
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("""{"jobs": []}""").isEmpty())
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("""{"data": {"results": []}}""").isEmpty())
        assertTrue(JobJsonNormalizer.normalizeJsonPayload("{}").isEmpty())
    }

    @Test
    fun `normalizeSingleObject ignores explicit null elements inside skill and list arrays`() {
        val obj = JSONObject(
            """
            {
              "title": "Backend Engineer",
              "company": "NullSafe Inc",
              "skills": ["Kotlin", null, "PostgreSQL"]
            }
            """.trimIndent()
        )
        val job = JobJsonNormalizer.normalizeSingleObject(obj)
        assertNotNull(job)
        assertTrue(job!!.aboutJob.contains("- Kotlin"))
        assertTrue(job.aboutJob.contains("- PostgreSQL"))
        assertFalse(
            "Explicit null elements inside skill arrays must not be serialized as literal 'null'",
            job.aboutJob.contains("- null")
        )
    }

    @Test
    fun `normalizeJsonPayload does not throw unhandled exceptions on malformed or truncated JSON`() {
        val malformedInputs = listOf(
            """{"title": "Android Engineer"""",
            """[{"title": "QA""",
            """{invalid json}""",
            """not json at all"""
        )

        for (bad in malformedInputs) {
            val result = JobJsonNormalizer.normalizeJsonPayload(bad)
            assertTrue("Expected empty list for malformed input: $bad", result.isEmpty())
        }
    }
}
