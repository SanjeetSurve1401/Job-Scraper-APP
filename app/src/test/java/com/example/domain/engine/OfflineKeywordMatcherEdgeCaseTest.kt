package com.example.domain.engine

import com.example.domain.model.JobDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineKeywordMatcherEdgeCaseTest {

    @Test
    fun `extractKeywordBreakdown matches exact, case-insensitive, symbol-rich, and multi-word skills`() {
        val cv = """
            Languages: KOTLIN, C++, C#, Go, TypeScript.
            Frameworks: Jetpack Compose, Spring Boot, Next.js, Node.js, REST Assured.
            Practices: CI/CD, Machine Learning, Manual Testing, GitHub Actions, Power BI.
        """.trimIndent()
        val jd = """
            Looking for kotlin, c++, c#, jetpack compose, spring boot, next.js, ci/cd,
            machine learning, github actions, kubernetes, and terraform.
        """.trimIndent()

        val (matched, missing) = OfflineKeywordMatcher.extractKeywordBreakdown(cv, jd)

        assertTrue(matched.containsAll(listOf("kotlin", "c++", "c#", "jetpack compose", "spring boot", "next.js", "ci/cd", "machine learning", "github actions")))
        assertEquals(listOf("kubernetes", "terraform"), missing)
        assertEquals("Matched skills should be sorted alphabetically", matched.sorted(), matched)
    }

    @Test
    fun `extractKeywordBreakdown enforces word boundaries and rejects partial substring false positives`() {
        val cv = "Skilled in Java, Go, AI, QA, React, SQL, and C++."
        val jd = """
            We use JavaScript, Google Cloud, MongoDB, Django, Email campaigns,
            Reactive streams, NoSQL, MySQL, Square payments, and C++20 compilers.
        """.trimIndent()

        val (matched, _) = OfflineKeywordMatcher.extractKeywordBreakdown(cv, jd)

        assertFalse("'java' must not partially match 'javascript'", "java" in matched)
        assertFalse("'go' must not partially match 'google', 'mongodb', or 'django'", "go" in matched)
        assertFalse("'ai' must not partially match 'email' or 'campaigns'", "ai" in matched)
        assertFalse("'qa' must not partially match 'square'", "qa" in matched)
        assertFalse("'react' must not partially match 'reactive'", "react" in matched)
        assertFalse("'sql' must not partially match 'nosql' or 'mysql'", "sql" in matched)
        assertFalse("'c++' must not partially match 'c++20'", "c++" in matched)
    }

    @Test
    fun `extractKeywordBreakdown handles empty CV and empty job description gracefully`() {
        val (matchedEmptyCv, missingEmptyCv) = OfflineKeywordMatcher.extractKeywordBreakdown(
            cvText = "",
            jobText = "Kotlin, Docker, PostgreSQL"
        )
        assertTrue(matchedEmptyCv.isEmpty())
        assertEquals(listOf("docker", "kotlin", "postgresql"), missingEmptyCv)

        val (matchedEmptyJd, missingEmptyJd) = OfflineKeywordMatcher.extractKeywordBreakdown(
            cvText = "Kotlin, Docker, PostgreSQL",
            jobText = ""
        )
        assertTrue(matchedEmptyJd.isEmpty())
        assertTrue(missingEmptyJd.isEmpty())

        val (matchedBothEmpty, missingBothEmpty) = OfflineKeywordMatcher.extractKeywordBreakdown("   ", "   ")
        assertTrue(matchedBothEmpty.isEmpty())
        assertTrue(missingBothEmpty.isEmpty())
    }

    @Test
    fun `scoreJob handles empty job description and completely empty inputs without throwing and stays within 1 to 10`() {
        val emptyJdMatchingTitle = JobDomain(
            dedupKey = "empty_jd_1",
            title = "Android Kotlin Developer",
            company = "MobileCo",
            location = "Pune",
            aboutJob = ""
        )
        val completelyEmptyJob = JobDomain(
            dedupKey = "empty_all",
            title = "",
            company = "",
            location = "",
            aboutJob = ""
        )

        val withEmptyJd = OfflineKeywordMatcher.scoreJob(
            cvText = "Android Kotlin Developer with Jetpack Compose experience",
            job = emptyJdMatchingTitle,
            targetRole = "Android Kotlin Developer"
        )
        assertTrue("Expected score in 1..10, got ${withEmptyJd.score}", withEmptyJd.score in 1..10)
        assertTrue("Title alignment should still yield high score >= 7, got ${withEmptyJd.score}", withEmptyJd.score >= 7)

        val bothEmpty = OfflineKeywordMatcher.scoreJob(
            cvText = "",
            job = completelyEmptyJob,
            targetRole = ""
        )
        assertTrue("Expected score in 1..10, got ${bothEmpty.score}", bothEmpty.score in 1..10)
        assertTrue(bothEmpty.explanation.contains("Offline Match"))
    }

    @Test
    fun `scoreJob falls back to general meaningful token overlap when JD contains no lexicon skills`() {
        val nonTechJob = JobDomain(
            dedupKey = "nontech_1",
            title = "Clinical Pharmacist",
            company = "HealthPlus",
            location = "Pune",
            aboutJob = "Dispense prescriptions, verify dosages, counsel patients on pharmacology and drug interactions."
        )

        val alignedCv = OfflineKeywordMatcher.scoreJob(
            cvText = "Licensed Clinical Pharmacist experienced in prescriptions, dosages, pharmacology, and patient drug interactions.",
            job = nonTechJob,
            targetRole = "Clinical Pharmacist"
        )
        val unrelatedCv = OfflineKeywordMatcher.scoreJob(
            cvText = "Structural Civil Architect specializing in bridges, concrete foundations, and urban zoning.",
            job = nonTechJob,
            targetRole = "Civil Architect"
        )

        assertTrue("Aligned non-lexicon CV (${alignedCv.score}) should outscore unrelated CV (${unrelatedCv.score})", alignedCv.score > unrelatedCv.score)
        assertTrue(alignedCv.score in 1..10)
        assertTrue(unrelatedCv.score in 1..10)
    }

    @Test
    fun `scoreJob uses CV top line for role alignment when targetRole is omitted`() {
        val cv = """
            DevOps Platform Specialist
            Skills: Docker, Kubernetes, Terraform, AWS, Linux, Jenkins, Git, CI/CD.
        """.trimIndent()
        val job = JobDomain(
            dedupKey = "no_target_role",
            title = "DevOps Platform Engineer",
            company = "CloudInfra",
            location = "Remote",
            aboutJob = "Manage Docker, Kubernetes, Terraform, AWS, Linux, Git, and Jenkins CI/CD infrastructure pipelines for scalable cloud workloads."
        )
        val unrelatedJob = JobDomain(
            dedupKey = "no_target_role_unrelated",
            title = "Corporate Tax Accountant",
            company = "FinAudit",
            location = "Remote",
            aboutJob = "Prepare annual corporate tax filings, statutory ledgers, balance sheets, and compliance audits using Excel."
        )

        val result = OfflineKeywordMatcher.scoreJob(cvText = cv, job = job, targetRole = "")
        val unrelatedResult = OfflineKeywordMatcher.scoreJob(cvText = cv, job = unrelatedJob, targetRole = "")
        assertTrue("Expected high score >= 8, got ${result.score} (${result.explanation})", result.score >= 8)
        assertTrue("Expected aligned DevOps job (${result.score}) to outscore unrelated job (${unrelatedResult.score})", result.score > unrelatedResult.score)
    }
}
