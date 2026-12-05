package com.example

import com.example.data.documents.PdfCvExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfCvExtractorTest {

    @Test
    fun `separates Name and Address when both appear on the same first line`() {
        val sampleCv = """
            Sanjeet Surve   Ratnagiri, Maharashtra 415612
            Software QA Engineer | Automation & API Testing
            sanjeet.surve@gmail.com | +91 98765 43210 | linkedin.com/in/sanjeetsurve | github.com/sanjeetsurve

            SUMMARY
            Detail-oriented Software QA Engineer with 1.5 years of experience in Selenium, Java, and Postman.

            EDUCATION
            B.E. in Computer Engineering, Mumbai University (2020 - 2024)
            CGPA: 8.4 / 10

            CERTIFICATIONS
            • ISTQB Certified Tester Foundation Level (CTFL)
            • Postman API Fundamentals Student Expert
            • Selenium WebDriver with Java - Udemy
        """.trimIndent()

        val draft = PdfCvExtractor.parseMetadata(sampleCv)

        assertEquals("Sanjeet Surve", draft.detectedName)
        assertFalse("Name must not contain city/address", draft.detectedName.contains("Ratnagiri", ignoreCase = true))
        assertTrue("Expected Ratnagiri location, got '${draft.detectedLocation}'", draft.detectedLocation.contains("Ratnagiri"))
        assertTrue("Expected headline to contain QA Engineer, got '${draft.detectedHeadline}'", draft.detectedHeadline.contains("QA Engineer"))
        assertEquals("sanjeet.surve@gmail.com", draft.detectedEmail)
        assertTrue("Expected phone with digits, got '${draft.detectedPhone}'", draft.detectedPhone.contains("98765"))
        assertTrue("Expected Education summary populated, got '${draft.detectedEducation}'", draft.detectedEducation.contains("Mumbai University"))
        assertTrue("Expected Certifications populated, got '${draft.detectedCertifications}'", draft.detectedCertifications.contains("ISTQB"))
        assertTrue(draft.detectedCertifications.contains("Postman"))
    }

    @Test
    fun `handles single-space Name plus city merge and ALL CAPS names`() {
        val sampleCv = """
            SANJEET SURVE Mumbai, Maharashtra
            +91-9820012345 • sanjeet@example.com
            QA Automation Engineer

            ACADEMIC QUALIFICATIONS
            Bachelor of Science in Information Technology - University of Mumbai (2023)

            CERTIFICATES
            - Agile Testing Foundations
            - API Testing with REST Assured
        """.trimIndent()

        val draft = PdfCvExtractor.parseMetadata(sampleCv)

        assertEquals("Sanjeet Surve", draft.detectedName)
        assertTrue("Expected Mumbai location, got '${draft.detectedLocation}'", draft.detectedLocation.contains("Mumbai"))
        assertTrue("Expected QA Automation Engineer headline, got '${draft.detectedHeadline}'", draft.detectedHeadline.contains("QA Automation Engineer"))
        assertTrue(draft.detectedEducation.contains("Information Technology"))
        assertTrue(draft.detectedCertifications.contains("REST Assured"))
    }

    @Test
    fun `extracts labeled current location and ignores 6-digit pincode as phone`() {
        val sampleCv = """
            Priya Deshmukh
            Senior Manual & Automation Tester
            Current Location: Kolhapur, Maharashtra - 416001
            Email: priya.d@example.com

            EDUCATION
            MCA, Shivaji University Kolhapur, 2022

            LICENSES & CERTIFICATIONS
            1. AWS Certified Cloud Practitioner
            2. Cypress End-to-End Testing
        """.trimIndent()

        val draft = PdfCvExtractor.parseMetadata(sampleCv)

        assertEquals("Priya Deshmukh", draft.detectedName)
        assertTrue("Expected Kolhapur location, got '${draft.detectedLocation}'", draft.detectedLocation.contains("Kolhapur"))
        assertEquals("", draft.detectedPhone) // 416001 pincode must NOT be captured as a phone number
        assertTrue(draft.detectedHeadline.contains("Tester"))
        assertTrue(draft.detectedEducation.contains("Shivaji University"))
        assertTrue(draft.detectedCertifications.contains("AWS Certified Cloud Practitioner"))
    }

    @Test
    fun `extracts varied certification headers, inline pipes and semicolons without education bleed or duplicates`() {
        val sampleCv = """
            Rohan Kulkarni
            SDET & QA Lead | Bangalore, Karnataka
            rohan.k@example.com

            ONLINE COURSES & CERTIFICATIONS:
            ISTQB Foundation Level | Postman API Expert; Playwright Automation (2024)
            ISTQB Foundation Level
            CGPA: 8.7 / 10
            B.Tech in Computer Science, VTU

            AWARDS & HONORS
            Star Performer Q4 2024

            EXPERIENCE
            QA Lead at TechCorp (2021 - Present)
        """.trimIndent()

        val draft = PdfCvExtractor.parseMetadata(sampleCv)

        assertTrue(draft.detectedCertifications.contains("ISTQB Foundation Level"))
        assertTrue(draft.detectedCertifications.contains("Postman API Expert"))
        assertTrue(draft.detectedCertifications.contains("Playwright Automation"))
        // Deduplicated
        val occurrences = Regex("ISTQB Foundation Level", RegexOption.IGNORE_CASE)
            .findAll(draft.detectedCertifications)
            .count()
        assertEquals(1, occurrences)
        // Must not capture CGPA/B.Tech or Work Experience
        assertFalse(draft.detectedCertifications.contains("CGPA", ignoreCase = true))
        assertFalse(draft.detectedCertifications.contains("TechCorp", ignoreCase = true))
        assertFalse(draft.detectedCertifications.contains("Star Performer", ignoreCase = true))
    }

    @Test
    fun `extracts certifications from multi-column section header layout`() {
        val sampleCv = """
            Neha Sharma
            Senior QA Engineer
            neha.s@example.com

            SKILLS   CERTIFICATIONS
            Selenium, Kotlin   Google Cloud Digital Leader
            - Apache JMeter Certified Performance Tester

            PROJECTS
            Automated E-Commerce Suite
        """.trimIndent()

        val draft = PdfCvExtractor.parseMetadata(sampleCv)

        assertTrue("Expected Apache JMeter cert, got '${draft.detectedCertifications}'", draft.detectedCertifications.contains("Apache JMeter"))
        assertFalse(draft.detectedCertifications.contains("E-Commerce", ignoreCase = true))
    }
}
