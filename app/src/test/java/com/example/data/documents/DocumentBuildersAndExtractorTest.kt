package com.example.data.documents

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.ContactInfo
import com.example.domain.model.EducationItem
import com.example.domain.model.JobDomain
import com.example.domain.model.ProjectItem
import com.example.domain.model.TailoredCoverLetterData
import com.example.domain.model.TailoredCvData
import com.example.domain.model.TokenUsage
import com.example.domain.model.WorkExperienceItem
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.example.testutil.ShadowTestPdfDocument
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowTestPdfDocument::class])
class DocumentBuildersAndExtractorTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        tempDir = File(context.cacheDir, "doc_builder_tests_${System.nanoTime()}").apply { mkdirs() }
        File(context.filesDir, "tailored_bundles").deleteRecursively()
        File(context.filesDir, "exports").deleteRecursively()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
        File(context.filesDir, "tailored_bundles").deleteRecursively()
        File(context.filesDir, "exports").deleteRecursively()
    }

    // =========================================================================
    // 1. PdfCvExtractor Edge Cases (empty, corrupted PDF, valid PDF URI, metadata)
    // =========================================================================

    @Test
    fun pdfCvExtractor_blankTextAndCorruptedPdfHandledCleanly() = runTest {
        val blankDraft = PdfCvExtractor.parseMetadata("   \n\t  ")
        assertEquals("", blankDraft.rawText)
        assertEquals("", blankDraft.detectedName)
        assertEquals("", blankDraft.detectedEmail)

        val extractor = PdfCvExtractor(context)
        val corruptedFile = File(tempDir, "corrupted.pdf").apply { writeText("NOT A VALID PDF BINARY") }
        val err = runCatching { extractor.extractFromPdfUri(Uri.fromFile(corruptedFile)) }.exceptionOrNull()
        assertNotNull("Corrupted PDF should fail with a descriptive exception", err)
    }

    @Test
    fun pdfCvExtractor_extractFromRealPdfUriAndInlineSections() = runTest {
        val pdfFile = File(tempDir, "valid_resume.pdf")
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 12f)
                stream.newLineAtOffset(50f, 750f)
                stream.showText("Ananya Deshmukh, Pune, Maharashtra")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("ananya.qa@example.com | +91 9822011223 | github.com/ananya-qa")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("SUMMARY")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("Results-driven Senior QA Automation Engineer with Kotlin expertise.")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("EDUCATION")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("B.E. Computer Engineering, SPPU Pune")
                stream.newLineAtOffset(0f, -18f)
                stream.showText("Certifications: ISTQB CTFL | AWS Cloud Practitioner")
                stream.endText()
            }
            doc.save(pdfFile)
        }

        val extractor = PdfCvExtractor(context)
        val draft = extractor.extractFromPdfUri(Uri.fromFile(pdfFile))
        assertEquals("Ananya Deshmukh", draft.detectedName)
        assertEquals("ananya.qa@example.com", draft.detectedEmail)
        assertTrue(draft.detectedPhone.contains("9822011223"))
        assertEquals("github.com/ananya-qa", draft.detectedGithub)
        assertTrue(draft.detectedLocation.contains("Pune", ignoreCase = true))
        assertTrue(draft.detectedHeadline.contains("QA Automation Engineer", ignoreCase = true))
        assertTrue(draft.detectedEducation.contains("SPPU"))
        assertTrue(draft.detectedCertifications.contains("ISTQB CTFL"))
        assertTrue(draft.detectedCertifications.contains("AWS Cloud Practitioner"))
    }

    // =========================================================================
    // 2. LatexResumeBuilder Escaping & Minimal/Full Output
    // =========================================================================

    @Test
    fun latexResumeBuilder_escapesAllTenSpecialCharactersAndHandlesMinimalAndFullProfiles() {
        assertEquals("", LatexResumeBuilder.escapeLatex(""))
        val allSpecials = """\&%$#_{}~^"""
        val escaped = LatexResumeBuilder.escapeLatex(allSpecials)
        assertEquals(
            """\textbackslash{}\&\%\$\#\_\{\}\textasciitilde{}\textasciicircum{}""",
            escaped
        )

        // Minimal profile: blank name defaults to Candidate Name; empty sections omitted
        val minimalTex = LatexResumeBuilder.buildTex(TailoredCvData(contactInfo = ContactInfo()))
        assertTrue(minimalTex.contains("Candidate Name"))
        assertFalse(minimalTex.contains("""\resumeSectionType{Professional Summary}"""))
        assertFalse(minimalTex.contains("""\resumeSectionType{Work Experience}"""))
        assertFalse(minimalTex.contains("""\resumeSectionType{Projects}"""))
        assertFalse(minimalTex.contains("""\resumeSectionType{Education}"""))
        assertFalse(minimalTex.contains("""\resumeSectionType{Certifications}"""))
        assertTrue(minimalTex.trimEnd().endsWith("""\end{document}"""))

        // Full profile: bare domain normalized with https://, http:// preserved, special chars escaped
        val fullTex = LatexResumeBuilder.buildTex(sampleTailoredCv())
        assertTrue(fullTex.contains("""\href{https://linkedin.com/in/rohan}{LinkedIn}"""))
        assertTrue(fullTex.contains("""\href{http://github.com/rohan}{GitHub}"""))
        assertTrue(fullTex.contains("""Cut P95 latency by 35\% using C\# \& SQL\_Lite"""))
        assertTrue(fullTex.contains("""\resumeSectionType{Certifications}"""))
    }

    // =========================================================================
    // 3. DocxBuilder OOXML Package Structure, XML Escaping & Margins
    // =========================================================================

    @Test
    fun docxBuilder_writesValidOoxmlZipEscapesXmlEntitiesAndAppliesMargins() {
        val cvFile = File(tempDir, "nested/cv.docx")
        DocxBuilder.writeCvDocx(sampleTailoredCv(), cvFile)
        assertTrue(cvFile.exists() && cvFile.length() > 0)

        ZipFile(cvFile).use { zip ->
            val names = zip.entries().toList().map { it.name }.toSet()
            assertEquals(
                setOf("[Content_Types].xml", "_rels/.rels", "word/_rels/document.xml.rels", "word/document.xml"),
                names
            )
            val docXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()
            assertTrue(docXml.contains("""w:top="720""""))
            assertTrue(docXml.contains("Rohan &amp; Co &lt;QA&gt;"))
            assertTrue(docXml.contains("&quot;fast&quot; &amp; &apos;safe&apos;"))
        }

        // Minimal CV omits empty sections and defaults candidate name
        val minimalCvFile = File(tempDir, "minimal.docx")
        DocxBuilder.writeCvDocx(TailoredCvData(contactInfo = ContactInfo()), minimalCvFile)
        ZipFile(minimalCvFile).use { zip ->
            val docXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()
            assertTrue(docXml.contains("Candidate Name"))
            assertFalse(docXml.contains("WORK EXPERIENCE"))
        }

        // Cover letter uses 0.75 inch (1080 twips) margins and escapes XML entities
        val clFile = File(tempDir, "cl.docx")
        DocxBuilder.writeCoverLetterDocx(sampleCoverLetter(), "Pune | rohan@example.com", clFile)
        ZipFile(clFile).use { zip ->
            val docXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()
            assertTrue(docXml.contains("""w:top="1080""""))
            assertTrue(docXml.contains("Subject: QA &amp; Automation &lt;Lead&gt;"))
            assertTrue(docXml.contains("Rohan Kulkarni"))
        }
    }

    // =========================================================================
    // 4. DocumentGenerator Bundle Generation, Completeness, Listing & ZIP Export
    // =========================================================================

    @Test
    fun documentGenerator_generatesAllSixFilesChecksCompletenessListsBundlesAndCreatesZip() = runTest {
        val generator = DocumentGenerator(context)
        val job = JobDomain(
            dedupKey = "abcdef1234567890",
            title = "Senior QA / SDET (Mobile)!",
            company = "Acme & Sons @ Pune",
            location = "Pune",
            matchScore = 9,
            matchExplanation = "Strong fit",
            sources = listOf("LinkedIn")
        )

        val folder = generator.generateBundle(
            job = job,
            cvData = sampleTailoredCv(),
            coverLetterData = sampleCoverLetter(),
            atsScore = 93,
            matchedKeywords = listOf("Kotlin", "Appium"),
            missingKeywords = listOf("Swift"),
            tokenUsage = TokenUsage(inputTokens = 1200, outputTokens = 600, costUsd = 0.012)
        )

        assertTrue(folder.exists() && folder.isDirectory)
        assertTrue(folder.name.contains("acme_sons_pune"))
        assertTrue(folder.name.endsWith("_abcdef12"))

        // Verify all 6 files created & non-empty
        val expectedFiles = listOf(
            DocumentGenerator.FILE_CV_PDF,
            DocumentGenerator.FILE_CV_DOCX,
            DocumentGenerator.FILE_RESUME_TEX,
            DocumentGenerator.FILE_CL_PDF,
            DocumentGenerator.FILE_CL_DOCX,
            DocumentGenerator.FILE_JOB_JSON
        )
        expectedFiles.forEach { fileName ->
            val f = File(folder, fileName)
            assertTrue("Missing $fileName", f.exists())
            assertTrue("Empty $fileName", f.length() > 0)
        }

        val jobJson = JSONObject(File(folder, DocumentGenerator.FILE_JOB_JSON).readText())
        assertEquals(93, jobJson.getInt("atsScore"))
        assertEquals(1800, jobJson.getJSONObject("tokenUsage").getInt("totalTokens"))

        // Completeness checks
        assertTrue(generator.hasCompleteBundle(folder.absolutePath, 93))
        assertFalse(generator.hasCompleteBundle(folder.absolutePath, null))
        assertFalse(generator.hasCompleteBundle("", 93))
        assertFalse(generator.hasCompleteBundle("/non/existent/path", 93))

        // ZIP export contains all 6 bundle files
        val zipFile = generator.createBundleZip(folder.absolutePath)
        assertTrue(zipFile.exists() && zipFile.length() > 0)
        ZipFile(zipFile).use { zip ->
            assertEquals(expectedFiles.toSet(), zip.entries().toList().map { it.name }.toSet())
        }

        // Corrupted job_details.json in a second bundle directory does not crash listAllBundles()
        val corruptDir = File(context.filesDir, "tailored_bundles/corrupt_bundle").apply { mkdirs() }
        File(corruptDir, DocumentGenerator.FILE_JOB_JSON).writeText("{broken json")

        val listed = generator.listAllBundles()
        assertEquals(2, listed.size)
        val validInfo = listed.first { it.dedupKey == "abcdef1234567890" }
        assertEquals(93, validInfo.atsScore)
        assertNotNull(validInfo.cvPdfPath)
        assertNotNull(validInfo.resumeTexPath)

        val fallbackInfo = listed.first { it.folderName == "corrupt_bundle" }
        assertEquals("corrupt bundle", fallbackInfo.jobTitle)

        // Removing a single required file marks bundle incomplete
        File(folder, DocumentGenerator.FILE_RESUME_TEX).delete()
        assertFalse(generator.hasCompleteBundle(folder.absolutePath, 93))

        // deleteBundle safely deletes bundles inside tailored_bundles and rejects external paths
        assertFalse(generator.deleteBundle(context.filesDir.absolutePath))
        assertFalse(generator.deleteBundle(tempDir.absolutePath))
        assertTrue(generator.deleteBundle(folder.absolutePath))
        assertFalse(folder.exists())
        assertEquals(1, generator.listAllBundles().size)
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun sampleTailoredCv() = TailoredCvData(
        contactInfo = ContactInfo(
            name = "Rohan Kulkarni",
            email = "rohan@example.com",
            phone = "+91 9876543210",
            location = "Pune, India",
            linkedin = "linkedin.com/in/rohan",
            github = "http://github.com/rohan",
            headline = "Lead QA & Automation Engineer"
        ),
        professionalSummary = "Built \"fast\" & 'safe' pipelines reducing release cycles by 40%.",
        skills = mapOf("Languages & Tools" to listOf("Kotlin", "C#", "SQL_Lite")),
        workExperience = listOf(
            WorkExperienceItem(
                company = "Rohan & Co <QA>",
                role = "Senior SDET",
                location = "Pune",
                dates = "2022 - Present",
                bullets = listOf("Cut P95 latency by 35% using C# & SQL_Lite")
            )
        ),
        projects = listOf(
            ProjectItem(
                name = "AutoSuite",
                techStack = "Kotlin, Appium",
                dates = "2024",
                bullets = listOf("Automated 150+ E2E scenarios across Android devices.")
            )
        ),
        education = listOf(
            EducationItem(
                institution = "COEP Pune",
                degree = "B.Tech CS",
                location = "Pune",
                dates = "2018 - 2022",
                details = "CGPA 9.1"
            )
        ),
        certifications = listOf("ISTQB CTFL", "AWS CCP")
    )

    private fun sampleCoverLetter() = TailoredCoverLetterData(
        recipientName = "Hiring Manager",
        companyName = "Acme & Sons",
        date = "May 1, 2026",
        subject = "QA & Automation <Lead>",
        salutation = "Dear Hiring Manager,",
        openingParagraph = "I am excited to apply for the QA Lead role.",
        bodyParagraphs = listOf("Reduced regression time by 45% across mobile releases."),
        closingParagraph = "Thank you for your consideration.",
        signOff = "Sincerely,",
        senderName = "Rohan Kulkarni"
    )
}
