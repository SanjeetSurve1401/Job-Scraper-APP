package com.example

import com.example.data.documents.LatexResumeBuilder
import com.example.domain.engine.DedupHasher
import com.example.domain.engine.JobVerifier
import com.example.domain.model.JobDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JobVerifierAndDedupTest {

    @Test
    fun `dedupKey is deterministic and normalizes case and whitespace`() {
        val k1 = DedupHasher.computeDedupKey("  Software QA Engineer ", "Acme Corp", "Pune, MH")
        val k2 = DedupHasher.computeDedupKey("software qa engineer", "  acme corp  ", "pune, mh ")
        val k3 = DedupHasher.computeDedupKey("Software QA Engineer", "Acme Corp", "Mumbai, MH")

        assertEquals(64, k1.length)
        assertEquals(k1, k2)
        assertNotEquals(k1, k3)
    }

    @Test
    fun `strict QA isolation rejects pure developer role for QA search and vice versa`() {
        val strictVerifier = JobVerifier(strictQaIsolation = true)
        val devJob = JobDomain(
            dedupKey = "1",
            title = "Backend Software Developer",
            company = "TechCo",
            location = "Pune",
            experienceRequired = "1-3 years"
        )
        val qaJob = JobDomain(
            dedupKey = "2",
            title = "Quality Assurance Automation Tester (SDET)",
            company = "TechCo",
            location = "Pune",
            experienceRequired = "2-4 years"
        )

        assertFalse(strictVerifier.verify(devJob, "Software QA Engineer", "Pune", "1-3 years").passed)
        assertTrue(strictVerifier.verify(qaJob, "Software QA Engineer", "Pune", "1-3 years").passed)
        assertFalse(strictVerifier.verify(qaJob, "Backend Software Engineer", "Pune", "1-3 years").passed)
        assertTrue(strictVerifier.verify(devJob, "Backend Software Engineer", "Pune", "1-3 years").passed)
    }

    @Test
    fun `disabling strict QA isolation allows broader title synonym matching`() {
        val relaxedVerifier = JobVerifier(strictQaIsolation = false)
        assertTrue(relaxedVerifier.verifyRoleTitle("Software Developer", "Software QA Engineer"))
    }

    @Test
    fun `location gate matches remote, Indian regional aliases, and custom aliases`() {
        val verifier = JobVerifier(
            strictQaIsolation = true,
            customCityAliases = mapOf("indore" to listOf("vijay nagar", "mp"))
        )

        assertTrue(verifier.verifyLocation("Remote - India", "Pune"))
        assertTrue(verifier.verifyLocation("Hinjewadi, MH", "Pune"))
        assertTrue(verifier.verifyLocation("Bengaluru, KA", "Bangalore"))
        assertTrue(verifier.verifyLocation("Gurugram, Haryana", "Gurgaon"))
        assertTrue(verifier.verifyLocation("Vijay Nagar, MP", "Indore"))
        assertFalse(verifier.verifyLocation("Chennai, TN", "Pune"))
    }

    @Test
    fun `experience gate parses explicit ranges, seniority labels, and JD fallback patterns`() {
        val verifier = JobVerifier()

        assertTrue(verifier.verifyExperience("2-4 years", "", "1-3 years"))
        assertFalse(verifier.verifyExperience("6-9 years", "", "1-3 years"))
        assertTrue(verifier.verifyExperience("Fresher / Entry-level", "", "0-2 years"))
        assertTrue(
            verifier.verifyExperience(
                experienceRequired = "",
                aboutJob = "We require at least 2+ years of automation testing experience with Kotlin and Selenium.",
                targetExperience = "1-3 years"
            )
        )
        assertFalse(
            verifier.verifyExperience(
                experienceRequired = "",
                aboutJob = "Candidates must have 8 to 12 years of enterprise architecture experience.",
                targetExperience = "1-3 years"
            )
        )
    }

    @Test
    fun `latex escaper escapes all reserved characters safely`() {
        val raw = """C# & 100% $50_k {test} ~ ^ \path"""
        val escaped = LatexResumeBuilder.escapeLatex(raw)
        assertTrue(escaped.contains("""\#"""))
        assertTrue(escaped.contains("""\&"""))
        assertTrue(escaped.contains("""\%"""))
        assertTrue(escaped.contains("""\$"""))
        assertTrue(escaped.contains("""\_"""))
        assertTrue(escaped.contains("""\{test\}"""))
        assertTrue(escaped.contains("""\textasciitilde{}"""))
        assertTrue(escaped.contains("""\textasciicircum{}"""))
        assertTrue(escaped.contains("""\textbackslash{}"""))
    }
}
