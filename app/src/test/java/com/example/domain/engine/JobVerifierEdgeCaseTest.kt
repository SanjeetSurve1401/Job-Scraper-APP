package com.example.domain.engine

import com.example.domain.model.JobDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobVerifierEdgeCaseTest {

    private val verifier = JobVerifier(strictQaIsolation = true)

    @Test
    fun `verify passes valid active posting and populates All 3 gates passed reason`() {
        val job = JobDomain(
            dedupKey = "valid_active_1",
            title = "Senior Android Kotlin Engineer",
            company = "Acme Mobile",
            location = "Bengaluru, Karnataka",
            experienceRequired = "3-5 years",
            url = "https://careers.acme.example.com/jobs/123",
            aboutJob = "Build Jetpack Compose UI and offline-first Room sync pipelines."
        )

        val result = verifier.verify(
            job = job,
            targetRole = "Android Developer",
            targetLocation = "Bangalore",
            targetExperience = "2-4 years"
        )

        assertTrue(result.passed)
        assertTrue(result.titlePassed)
        assertTrue(result.locationPassed)
        assertTrue(result.experiencePassed)
        assertEquals("All 3 gates passed", result.reason)
    }

    @Test
    fun `verify fails when title is blank or contains spam placeholder text`() {
        val blankTitleJob = JobDomain(
            dedupKey = "blank_title",
            title = "   ",
            company = "Acme",
            location = "Pune",
            experienceRequired = "1-3 years"
        )
        val placeholderJob = JobDomain(
            dedupKey = "spam_title",
            title = "TBD — Earn $$$ Fast Click Here!!!",
            company = "Unknown",
            location = "Pune",
            experienceRequired = "1-3 years"
        )

        val blankResult = verifier.verify(blankTitleJob, "Android Engineer", "Pune", "1-3 years")
        assertFalse(blankResult.passed)
        assertFalse(blankResult.titlePassed)
        assertTrue(blankResult.locationPassed)
        assertTrue(blankResult.experiencePassed)
        assertTrue(blankResult.reason.contains("Role mismatch"))

        val spamResult = verifier.verify(placeholderJob, "Android Engineer", "Pune", "1-3 years")
        assertFalse(spamResult.passed)
        assertFalse(spamResult.titlePassed)
        assertTrue(spamResult.reason.contains("Role mismatch"))
    }

    @Test
    fun `verify aggregates failure reasons when all three gates fail simultaneously`() {
        val badJob = JobDomain(
            dedupKey = "all_fail",
            title = "Regional Sales Executive",
            company = "SalesCorp",
            location = "Chennai, TN",
            experienceRequired = "10-15 years"
        )

        val result = verifier.verify(badJob, "Software QA Engineer", "Pune", "1-3 years")

        assertFalse(result.passed)
        assertFalse(result.titlePassed)
        assertFalse(result.locationPassed)
        assertFalse(result.experiencePassed)
        assertTrue(result.reason.contains("Role mismatch"))
        assertTrue(result.reason.contains("Location mismatch"))
        assertTrue(result.reason.contains("Experience out of range"))
    }

    @Test
    fun `verify tolerates missing optional location and missing experience fields while checking title`() {
        val sparseJob = JobDomain(
            dedupKey = "sparse_fields",
            title = "Backend Microservices Engineer",
            company = "CloudCo",
            location = "",
            experienceRequired = "",
            aboutJob = "Work on distributed APIs."
        )

        val result = verifier.verify(sparseJob, "Backend Engineer", "Pune", "2-4 years")

        assertTrue(result.passed)
        assertTrue(result.titlePassed)
        assertTrue(result.locationPassed)
        assertTrue(result.experiencePassed)
    }

    @Test
    fun `verifyRoleTitle expands domain synonyms and handles blank or stop-word-only target roles`() {
        assertTrue(verifier.verifyRoleTitle("Anything", "   "))
        assertTrue(verifier.verifyRoleTitle("Anything", "in the for"))
        assertFalse(verifier.verifyRoleTitle("in the for", "Android Engineer"))

        assertTrue(verifier.verifyRoleTitle("Site Reliability Platform Engineer", "DevOps Engineer"))
        assertTrue(verifier.verifyRoleTitle("Front-End React UI Developer", "Frontend Engineer"))
        assertTrue(verifier.verifyRoleTitle("Machine Learning AI Scientist", "ML Engineer"))
        assertTrue(verifier.verifyRoleTitle("Quality Assurance Lead", "QA Engineer"))
    }

    @Test
    fun `verifyLocation rejects onsite jobs when user specifically targets remote and blocks cross-city same-state fallback`() {
        assertFalse("Target 'Remote' must reject onsite-only job", verifier.verifyLocation("Pune, Maharashtra", "Remote"))
        assertTrue("WFH job satisfies Remote target", verifier.verifyLocation("Work From Home (India)", "Remote"))
        assertTrue("Distributed job satisfies any city target", verifier.verifyLocation("Distributed / Anywhere", "Mumbai"))

        // Conflicting known cities in the same state (Mumbai vs Pune) must NOT match via "Maharashtra"
        assertFalse(verifier.verifyLocation("Mumbai, Maharashtra", "Pune"))
        assertFalse(verifier.verifyLocation("Thane, MH", "Pune"))

        // State/country-only job without conflicting city IS allowed for Pune
        assertTrue(verifier.verifyLocation("Maharashtra, India", "Pune"))
        assertTrue(verifier.verifyLocation("Any Location", ""))
    }

    @Test
    fun `verifyLocation supports extending built-in city aliases via customCityAliases`() {
        val customVerifier = JobVerifier(
            customCityAliases = mapOf("pune" to listOf("magarpatta", "wakad"))
        )
        assertTrue(customVerifier.verifyLocation("Magarpatta Cybercity", "Pune"))
        assertTrue(customVerifier.verifyLocation("Wakad", "Pune"))
        assertTrue(customVerifier.verifyLocation("Hinjewadi", "Pune"))
    }

    @Test
    fun `parseExperienceRange covers dashes, plus, single numbers, seniority hierarchy, and invalid ranges`() {
        assertEquals(2..5, verifier.parseExperienceRange("2 – 5 yrs"))
        assertEquals(1..3, verifier.parseExperienceRange("1 to 3 years"))
        assertEquals(4..14, verifier.parseExperienceRange("4+ years"))
        assertEquals(0..2, verifier.parseExperienceRange("0 years"))
        assertEquals(2..5, verifier.parseExperienceRange("3"))
        assertEquals(0..2, verifier.parseExperienceRange("Graduate Trainee"))
        assertEquals(2..5, verifier.parseExperienceRange("Associate Level"))
        assertEquals(5..15, verifier.parseExperienceRange("Staff / Principal"))
        assertEquals(8..25, verifier.parseExperienceRange("Senior Director"))

        assertNull(verifier.parseExperienceRange(""))
        assertNull(verifier.parseExperienceRange("   "))
        assertNull(verifier.parseExperienceRange("Not mentioned"))
        // Out-of-bounds single number (> 35) yields null
        assertNull(verifier.parseExperienceRange("99 years"))
    }

    @Test
    fun `extractExperienceRangeFromDescription parses all four JD patterns and returns null when absent`() {
        assertEquals(
            3..6,
            verifier.extractExperienceRangeFromDescription("Requires 3-6 years of backend experience in Kotlin.")
        )
        assertEquals(
            5..15,
            verifier.extractExperienceRangeFromDescription("Minimum 5 years of production backend experience.")
        )
        assertEquals(
            2..4,
            verifier.extractExperienceRangeFromDescription("Experience: 2-4 years in mobile development.")
        )
        assertEquals(
            2..5,
            verifier.extractExperienceRangeFromDescription("We are hiring a mid-level contributor for our core platform.")
        )
        assertNull(verifier.extractExperienceRangeFromDescription("Build great products with a collaborative team."))
        assertNull(verifier.extractExperienceRangeFromDescription(""))
    }

    @Test
    fun `verify operates strictly on role, location, and experience gates independent of URL or timestamps`() {
        val jobWithMalformedUrlAndOldTimestamp = JobDomain(
            dedupKey = "url_ts_check",
            title = "Android Developer",
            company = "LegacyCo",
            location = "Pune",
            experienceRequired = "1-3 years",
            url = "not-a-valid-url",
            createdAt = 1_000_000L,
            updatedAt = 1_000_000L
        )

        val result = verifier.verify(jobWithMalformedUrlAndOldTimestamp, "Android Developer", "Pune", "1-3 years")
        assertTrue("3-gate JobVerifier does not validate URL syntax or timestamps", result.passed)
    }
}
