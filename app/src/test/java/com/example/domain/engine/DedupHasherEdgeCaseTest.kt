package com.example.domain.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DedupHasherEdgeCaseTest {

    private val hex64Regex = Regex("^[0-9a-f]{64}$")

    @Test
    fun `computeDedupKey returns identical 64-char lowercase hex for canonically equivalent entries with tabs and newlines`() {
        val k1 = DedupHasher.computeDedupKey("Android Engineer", "Vertex Labs", "Bengaluru, India")
        val k2 = DedupHasher.computeDedupKey("\tANDROID ENGINEER\n", "  vertex labs  ", "\r\n bengaluru, india \t")

        assertTrue("Expected 64-char lowercase hex, got $k1", hex64Regex.matches(k1))
        assertEquals(k1, k2)
    }

    @Test
    fun `computeDedupKey is deterministic across repeated calls with Unicode characters`() {
        val k1 = DedupHasher.computeDedupKey("Développeur Mobile", "Café Systems™", "München")
        val k2 = DedupHasher.computeDedupKey("  développeur mobile ", "CAFÉ SYSTEMS™", "münchen")

        assertTrue(hex64Regex.matches(k1))
        assertEquals(k1, k2)
    }

    @Test
    fun `computeDedupKey differs when only title, only company, or only location changes`() {
        val base = DedupHasher.computeDedupKey("Android Engineer", "Acme Corp", "Pune")
        val diffTitle = DedupHasher.computeDedupKey("Senior Android Engineer", "Acme Corp", "Pune")
        val diffCompany = DedupHasher.computeDedupKey("Android Engineer", "Beta Corp", "Pune")
        val diffLocation = DedupHasher.computeDedupKey("Android Engineer", "Acme Corp", "Mumbai")
        val swapped = DedupHasher.computeDedupKey("Acme Corp", "Android Engineer", "Pune")

        assertNotEquals(base, diffTitle)
        assertNotEquals(base, diffCompany)
        assertNotEquals(base, diffLocation)
        assertNotEquals(base, swapped)
    }

    @Test
    fun `computeDedupKey preserves internal spacing differences`() {
        val singleSpace = DedupHasher.computeDedupKey("QA Engineer", "Acme", "Pune")
        val doubleSpace = DedupHasher.computeDedupKey("QA  Engineer", "Acme", "Pune")

        assertNotEquals(singleSpace, doubleSpace)
    }

    @Test
    fun `computeDedupKey handles empty and whitespace-only fields deterministically`() {
        val allEmpty = DedupHasher.computeDedupKey("", "", "")
        val allBlank = DedupHasher.computeDedupKey("   ", "\t", "\n  ")
        val expected = DedupHasher.sha256Hex("||")

        assertTrue(hex64Regex.matches(allEmpty))
        assertEquals(expected, allEmpty)
        assertEquals(allEmpty, allBlank)

        val partialTitleOnly = DedupHasher.computeDedupKey("QA", "", "")
        val partialCompanyOnly = DedupHasher.computeDedupKey("", "QA", "")
        val partialLocationOnly = DedupHasher.computeDedupKey("", "", "QA")

        assertNotEquals(allEmpty, partialTitleOnly)
        assertNotEquals(partialTitleOnly, partialCompanyOnly)
        assertNotEquals(partialCompanyOnly, partialLocationOnly)
    }

    @Test
    fun `computeContentHash produces distinct hashes when URL or content differs and trims boundary whitespace`() {
        val url1 = DedupHasher.computeContentHash("https://jobs.example.com/posting/101")
        val url1Padded = DedupHasher.computeContentHash("  \nhttps://jobs.example.com/posting/101\t ")
        val url2 = DedupHasher.computeContentHash("https://jobs.example.com/posting/102")
        val urlUpper = DedupHasher.computeContentHash("HTTPS://JOBS.EXAMPLE.COM/POSTING/101")

        assertEquals(url1, url1Padded)
        assertNotEquals(url1, url2)
        assertNotEquals("computeContentHash trims but preserves case sensitivity", url1, urlUpper)
    }

    @Test
    fun `sha256Hex matches standard empty-string digest and blank content hashes identically`() {
        val expectedEmptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        assertEquals(expectedEmptySha256, DedupHasher.sha256Hex(""))
        assertEquals(expectedEmptySha256, DedupHasher.computeContentHash(""))
        assertEquals(expectedEmptySha256, DedupHasher.computeContentHash("   \t\n "))
    }
}
