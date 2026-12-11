package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.documents.LatexResumeBuilder
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobPulseDatabase
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoJobsConfig
import com.example.data.repository.JobPulseRepository
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.ProjectItem
import com.example.domain.model.TailoredCvData
import com.example.domain.model.WorkExperienceItem
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TailoredXyzGenerationTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var appPreferences: AppPreferences
    private lateinit var fakeMongo: FakeMongoCommandExecutor

    private val sampleProfile = CvProfile(
        id = 1L,
        label = "Android Senior CV",
        fullName = "Aarav Deshmukh",
        email = "aarav@example.com",
        phone = "+91 9876543210",
        location = "Pune, India",
        headline = "Senior Android Engineer",
        educationSummary = "B.E. Computer Engineering, Pune University",
        rawText = """
            Aarav Deshmukh — Senior Android Engineer (Pune, India)
            Work Experience:
            Nimbus Pay | Senior Android Engineer (2022 - Present)
            - Reduced checkout crash rate by 42% across 1.2M monthly active users by re-architecting coroutine error boundaries and offline retry queues.
            - Improved cold app startup reliability across low-end Android devices by refactoring DI graph initialization.
            Projects:
            OfflineSyncVault | Kotlin, Room, WorkManager
            - Eliminated manual data reconciliation workflows across field agent tablets by building deterministic WorkManager sync queues.
        """.trimIndent(),
        isActive = true
    )

    private val sampleJob = JobDomain(
        dedupKey = "xyz_job_001",
        title = "Staff Android Platform Engineer",
        company = "Vertex Mobility",
        location = "Bengaluru, India",
        aboutJob = "Own Jetpack Compose performance, offline-first WorkManager sync reliability, coroutine stability, and Android release quality.",
        matchScore = 9,
        isRecommended = true
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        secureVault = SecureVault(context)
        secureVault.clearAllApiKeys()
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyTestGeminiXyzKey")
        appPreferences = AppPreferences(context)
        runBlocking {
            appPreferences.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
        }
        fakeMongo = FakeMongoCommandExecutor()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `tailored CV prompt specifies Laszlo Bock XYZ formula, natural action verbs, qualitative metric fallback, and 2-3 sentence summary`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val (systemPrompt, userPrompt) = llmClient.buildTailoredCvPrompts(sampleProfile, sampleJob)

        assertTrue(systemPrompt.contains("Laszlo Bock"))
        assertTrue(systemPrompt.contains("Accomplished [X] as measured by [Y], by doing [Z]"))
        assertTrue(systemPrompt.contains("2 to 3 sentence"))
        assertTrue(systemPrompt.contains("action verbs"))
        assertTrue(systemPrompt.contains("WITHOUT repeating", ignoreCase = true))
        assertTrue(systemPrompt.contains("qualitative scope"))
        assertTrue(systemPrompt.contains("NEVER invent jobs, companies, degrees, certifications, projects, dates, numeric metrics, or skills"))
        assertTrue(systemPrompt.contains("NEVER overwrite contact_info.location"))
        assertTrue(userPrompt.contains("Pune, India"))
        assertTrue(userPrompt.contains("Staff Android Platform Engineer"))
    }

    @Test
    fun `cover letter prompt injects tailored XYZ resume highlights when provided`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val tailoredCv = TailoredCvData(
            professionalSummary = "Cut mobile crash rates by 42% for 1.2M users by building resilient coroutine and offline sync pipelines.",
            workExperience = listOf(
                WorkExperienceItem(
                    company = "Nimbus Pay",
                    role = "Senior Android Engineer",
                    bullets = listOf(
                        "Reduced checkout crash rate by 42% across 1.2M monthly active users by re-architecting coroutine retry queues."
                    )
                )
            ),
            projects = listOf(
                ProjectItem(
                    name = "OfflineSyncVault",
                    techStack = "Kotlin, WorkManager",
                    bullets = listOf(
                        "Eliminated manual data reconciliation across field tablets by engineering deterministic WorkManager sync queues."
                    )
                )
            )
        )

        val (systemPrompt, userPrompt) = llmClient.buildTailoredCoverLetterPrompts(
            profile = sampleProfile,
            job = sampleJob,
            today = "December 10, 2026",
            tailoredCv = tailoredCv
        )

        assertTrue(systemPrompt.contains("Laszlo Bock's XYZ"))
        assertTrue(systemPrompt.contains("TAILORED RESUME HIGHLIGHTS"))
        assertTrue(userPrompt.contains("TAILORED RESUME HIGHLIGHTS"))
        assertTrue(userPrompt.contains("Cut mobile crash rates by 42%"))
        assertTrue(userPrompt.contains("Reduced checkout crash rate by 42%"))
        assertTrue(userPrompt.contains("Eliminated manual data reconciliation"))
    }

    @Test
    fun `parseTailoredCv strips accidental bullet symbols from work and project XYZ bullets`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val jsonPayload = """
            {
              "contact_info": {"name":"Ignored","location":"Bengaluru, India","headline":"Staff Android Platform Engineer"},
              "professional_summary": "Delivered 42% fewer production crashes across 1.2M users by hardening coroutine error handling. Streamlined offline reliability across low-memory devices through modular startup refactoring.",
              "skills": {"Mobile": ["Kotlin", "Jetpack Compose", "WorkManager"]},
              "work_experience": [
                {
                  "company": "Nimbus Pay",
                  "role": "Senior Android Engineer",
                  "location": "Pune, India",
                  "dates": "2022 - Present",
                  "bullets": [
                    "• Reduced checkout crash rate by 42% across 1.2M users by re-architecting coroutine error boundaries.",
                    "- Accelerated cold startup reliability across low-end Android hardware by refactoring DI graph initialization."
                  ]
                }
              ],
              "projects": [
                {
                  "name": "OfflineSyncVault",
                  "techStack": "Kotlin, Room, WorkManager",
                  "dates": "2024",
                  "bullets": [
                    "1. Eliminated manual field reconciliation workflows across agent tablets by implementing WorkManager sync queues."
                  ]
                }
              ],
              "education": [{"institution": "Pune University", "degree": "B.E. Computer Engineering"}],
              "certifications": []
            }
        """.trimIndent()

        val parsed = llmClient.parseTailoredCv(jsonPayload, sampleProfile)
        assertEquals("Aarav Deshmukh", parsed.contactInfo.name)
        assertEquals("Pune, India", parsed.contactInfo.location)
        assertTrue(parsed.professionalSummary.contains("42% fewer production crashes"))
        assertEquals(
            "Reduced checkout crash rate by 42% across 1.2M users by re-architecting coroutine error boundaries.",
            parsed.workExperience.single().bullets[0]
        )
        assertEquals(
            "Accelerated cold startup reliability across low-end Android hardware by refactoring DI graph initialization.",
            parsed.workExperience.single().bullets[1]
        )
        assertEquals(
            "Eliminated manual field reconciliation workflows across agent tablets by implementing WorkManager sync queues.",
            parsed.projects.single().bullets.single()
        )
        assertFalse(parsed.workExperience.single().bullets.any { it.startsWith("•") || it.startsWith("-") })
    }

    @Test
    fun `end-to-end XYZ pipeline chains CV into Cover Letter, scores ATS, and builds DOCX and LaTeX outputs`() = runBlocking {
        val capturedPrompts = mutableListOf<Pair<String, String>>()

        val cvResponseJson = JSONObject().apply {
            put(
                "contact_info",
                JSONObject().apply {
                    put("name", "Aarav Deshmukh")
                    put("email", "aarav@example.com")
                    put("phone", "+91 9876543210")
                    put("location", "Pune, India")
                    put("headline", "Staff Android Platform Engineer")
                }
            )
            put(
                "professional_summary",
                "Reduced checkout crash rate by 42% for 1.2M monthly users by re-architecting coroutine error handling. Boosted field sync reliability across offline workflows using Jetpack Compose, Room, and WorkManager."
            )
            put("skills", JSONObject().put("Android", JSONArray(listOf("Kotlin", "Jetpack Compose", "WorkManager"))))
            put(
                "work_experience",
                JSONArray().put(
                    JSONObject().apply {
                        put("company", "Nimbus Pay")
                        put("role", "Senior Android Engineer")
                        put("location", "Pune, India")
                        put("dates", "2022 - Present")
                        put(
                            "bullets",
                            JSONArray(
                                listOf(
                                    "Reduced checkout crash rate by 42% across 1.2M MAU by re-architecting coroutine error boundaries and retry queues.",
                                    "Stabilized cold app startup across constrained Android hardware by refactoring Hilt module initialization."
                                )
                            )
                        )
                    }
                )
            )
            put(
                "projects",
                JSONArray().put(
                    JSONObject().apply {
                        put("name", "OfflineSyncVault")
                        put("techStack", "Kotlin, Room, WorkManager")
                        put("dates", "2024")
                        put(
                            "bullets",
                            JSONArray(
                                listOf(
                                    "Eliminated manual reconciliation delays across field agent tablets by shipping deterministic WorkManager sync queues."
                                )
                            )
                        )
                    }
                )
            )
            put("education", JSONArray().put(JSONObject().put("institution", "Pune University").put("degree", "B.E.")))
            put("certifications", JSONArray())
        }.toString()

        val coverLetterResponseJson = JSONObject().apply {
            put("recipient_name", "Hiring Manager")
            put("company_name", "Vertex Mobility")
            put("date", "December 10, 2026")
            put("subject", "Application for Staff Android Platform Engineer")
            put("salutation", "Dear Hiring Manager,")
            put(
                "opening_paragraph",
                "At Nimbus Pay, I reduced checkout crashes by 42% across 1.2M monthly active users by re-architecting coroutine error boundaries, and I would bring that same platform discipline to Vertex Mobility."
            )
            put(
                "body_paragraphs",
                JSONArray(
                    listOf(
                        "Through OfflineSyncVault, I eliminated manual data reconciliation across field tablets by engineering deterministic WorkManager and Room sync queues.",
                        "I also stabilized cold startup performance across constrained Android hardware by refactoring dependency initialization pipelines."
                    )
                )
            )
            put("closing_paragraph", "I welcome the chance to discuss how these reliability wins translate to your Android platform team.")
            put("sign_off", "Sincerely,")
            put("sender_name", "Aarav Deshmukh")
        }.toString()

        val atsResponseJson = JSONObject().apply {
            put("atsScore", 92)
            put("matchedKeywords", JSONArray(listOf("Jetpack Compose", "WorkManager", "Kotlin")))
            put("missingKeywords", JSONArray())
        }.toString()

        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            val reqJson = JSONObject(buffer.readUtf8())
            val sysText = reqJson.getJSONObject("systemInstruction")
                .getJSONArray("parts").getJSONObject(0).getString("text")
            val userText = reqJson.getJSONArray("contents")
                .getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
            capturedPrompts.add(sysText to userText)

            val replyPayload = when (capturedPrompts.size) {
                1 -> cvResponseJson
                2 -> coverLetterResponseJson
                else -> atsResponseJson
            }
            val geminiEnvelope = JSONObject().apply {
                put(
                    "candidates",
                    JSONArray().put(
                        JSONObject().put(
                            "content",
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", replyPayload)))
                        )
                    )
                )
                put("usageMetadata", JSONObject().put("promptTokenCount", 250).put("candidatesTokenCount", 120))
            }.toString()

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(geminiEnvelope.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val llmClient = UnifiedLlmClient(okHttp, secureVault, appPreferences, db.tokenLedgerDao())

        val (cvData, _) = llmClient.getTailoredCvData(sampleProfile, sampleJob)
        val (clData, _) = llmClient.getTailoredCoverLetterData(sampleProfile, sampleJob, cvData)
        val atsResult = llmClient.getTailoredAtsScore(cvData, sampleJob)

        assertEquals(3, capturedPrompts.size)
        // Call 1 (tailor_cv) instructs XYZ + qualitative metric fallback
        assertTrue(capturedPrompts[0].first.contains("Laszlo Bock's XYZ"))
        // Call 2 (tailor_cover_letter) receives tailored XYZ highlights from Call 1
        assertTrue(capturedPrompts[1].second.contains("TAILORED RESUME HIGHLIGHTS"))
        assertTrue(capturedPrompts[1].second.contains("Reduced checkout crash rate by 42%"))
        assertTrue(capturedPrompts[1].second.contains("Eliminated manual reconciliation delays"))

        assertEquals(92, atsResult.atsScore)

        val outDir = File(context.cacheDir, "xyz_test_out").apply { mkdirs() }
        val cvDocx = File(outDir, DocumentGenerator.FILE_CV_DOCX)
        val clDocx = File(outDir, DocumentGenerator.FILE_CL_DOCX)
        val contactLine = "${cvData.contactInfo.location} | ${cvData.contactInfo.email}"

        com.example.data.documents.DocxBuilder.writeCvDocx(cvData, cvDocx)
        com.example.data.documents.DocxBuilder.writeCoverLetterDocx(clData, contactLine, clDocx)
        val texContent = LatexResumeBuilder.buildTex(cvData)

        assertTrue(texContent.contains("Reduced checkout crash rate by 42\\%"))
        assertTrue(texContent.contains("Eliminated manual reconciliation delays"))
        assertFalse(texContent.contains("""\resumeItem{•"""))
        assertFalse(texContent.contains("""\resumeItem{-"""))

        ZipFile(cvDocx).use { zip ->
            val docXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()
            assertTrue(docXml.contains("Reduced checkout crash rate by 42%"))
            assertTrue(docXml.contains("Eliminated manual reconciliation delays"))
        }

        ZipFile(clDocx).use { zip ->
            val clXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()
            assertTrue(clXml.contains("reduced checkout crashes by 42%"))
            assertTrue(clXml.contains("OfflineSyncVault"))
        }
    }
}
