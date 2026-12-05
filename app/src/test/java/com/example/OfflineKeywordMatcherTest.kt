package com.example

import com.example.domain.engine.OfflineKeywordMatcher
import com.example.domain.model.JobDomain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineKeywordMatcherTest {

    private val qaCv = """
        Sanjeet Surve
        Software QA Engineer - Automation & Manual Testing
        Skills: Java, Selenium, Playwright, REST Assured, Postman, TestNG, Cucumber, API Testing,
        Regression Testing, SQL, Git, Jenkins, JIRA, Agile, Scrum, CI/CD, Functional Testing.
        Experience: 1.5 years building UI and API automation suites.
    """.trimIndent()

    @Test
    fun `strong QA CV against matching QA job scores high with zero tokens and zero cost`() {
        val job = JobDomain(
            dedupKey = "qa_match_1",
            title = "Software QA Engineer",
            company = "Acme Tech",
            location = "Pune",
            aboutJob = """
                We are hiring a Software QA Engineer with strong experience in Java, Selenium,
                Postman, REST Assured, API Testing, TestNG, JIRA, Git, and Agile Scrum workflows.
                You will write test cases, automate regression testing, and collaborate with developers.
            """.trimIndent()
        )

        val result = OfflineKeywordMatcher.scoreJob(
            cvText = qaCv,
            job = job,
            targetRole = "Software QA Engineer"
        )

        assertTrue("Expected score >= 7, got ${result.score} (${result.explanation})", result.score >= 7)
        assertEquals(0, result.inputTokens)
        assertEquals(0, result.outputTokens)
        assertEquals(0.0, result.costUsd, 0.0001)
        assertTrue(result.explanation.contains("Offline Match"))
        assertTrue(result.explanation.contains("Matched:"))
        assertTrue(result.explanation.contains("api testing"))
        assertTrue(result.explanation.contains("java"))
    }

    @Test
    fun `unrelated finance sales job against QA CV scores low`() {
        val job = JobDomain(
            dedupKey = "sales_1",
            title = "Regional Enterprise Sales Manager",
            company = "FinCorp India",
            location = "Mumbai",
            aboutJob = """
                Drive B2B enterprise revenue targets, negotiate multi-year banking contracts,
                manage client acquisition pipelines, forecast quarterly quotas using Excel and Power BI,
                and lead regional account executives across western India.
            """.trimIndent()
        )

        val result = OfflineKeywordMatcher.scoreJob(
            cvText = qaCv,
            job = job,
            targetRole = "Software QA Engineer"
        )

        assertTrue("Expected low score <= 4, got ${result.score} (${result.explanation})", result.score <= 4)
        assertEquals(0, result.inputTokens)
        assertEquals(0.0, result.costUsd, 0.0001)
    }

    @Test
    fun `empty CV falls back cleanly to targetRole alignment`() {
        val matchingJob = JobDomain(
            dedupKey = "empty_cv_match",
            title = "Software QA Engineer - Automation",
            company = "QualityWorks",
            location = "Pune",
            aboutJob = "Seeking QA Engineer for automation and regression testing."
        )
        val unrelatedJob = JobDomain(
            dedupKey = "empty_cv_miss",
            title = "Chartered Accountant",
            company = "AuditCo",
            location = "Pune",
            aboutJob = "Prepare statutory tax audits and balance sheets."
        )

        val matchResult = OfflineKeywordMatcher.scoreJob(
            cvText = "",
            job = matchingJob,
            targetRole = "Software QA Engineer"
        )
        val missResult = OfflineKeywordMatcher.scoreJob(
            cvText = "",
            job = unrelatedJob,
            targetRole = "Software QA Engineer"
        )

        assertTrue("Expected matching role score >= 6, got ${matchResult.score}", matchResult.score >= 6)
        assertTrue("Expected unrelated role score <= 4, got ${missResult.score}", missResult.score <= 4)
    }

    @Test
    fun `sparse JD snippet with matching title still scores sensibly`() {
        val sparseJob = JobDomain(
            dedupKey = "sparse_1",
            title = "Software QA Engineer (Selenium / Java)",
            company = "RapidStartup",
            location = "Pune",
            aboutJob = "Immediate hiring in Pune for QA automation."
        )

        val result = OfflineKeywordMatcher.scoreJob(
            cvText = qaCv,
            job = sparseJob,
            targetRole = "Software QA Engineer"
        )

        assertTrue("Expected sparse matching JD score >= 7, got ${result.score} (${result.explanation})", result.score >= 7)
        assertTrue(result.explanation.contains("Offline Match"))
    }
}
