package com.example

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.documents.PdfCvExtractor
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobPulseDatabase
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoAuthService
import com.example.data.remote.MongoJobsConfig
import com.example.data.remote.MongoUsersConfig
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineStage
import com.example.domain.model.SearchConfig
import com.example.domain.pipeline.PipelineOrchestrator
import com.example.ui.screens.ManualImportScreen
import com.example.ui.theme.JobPulseTheme
import com.example.ui.viewmodel.JobPulseViewModel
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class JdAnalyzerAndTailoringFixTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun waitUntilWithMainLooper(timeoutMillis: Long = 10_000L, condition: () -> Boolean) {
        composeRule.waitUntil(timeoutMillis = timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var appPreferences: AppPreferences
    private lateinit var fakeMongo: FakeMongoCommandExecutor
    private lateinit var mongoAuthService: MongoAuthService
    private lateinit var mongoJobsClient: MongoAtlasSyncClient
    private lateinit var repository: JobPulseRepository
    private lateinit var orchestrator: PipelineOrchestrator
    private lateinit var viewModelStore: ViewModelStore
    private lateinit var createViewModel: () -> JobPulseViewModel

    private val usersConfig = MongoUsersConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        usersCollection = "user_details",
        apiKeyEncryptionSecret = "jd-analyzer-32-byte-gcm-secret!!"
    )

    private val jobsConfig = MongoJobsConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        jobsCollection = "job_details",
        backupCollection = "backup_jobs"
    )

    private val sampleCv = CvProfile(
        label = "Senior Android CV",
        fullName = "Rohan Kulkarni",
        email = "rohan@example.com",
        phone = "+91 9876543210",
        location = "Bengaluru, India",
        headline = "Senior Android & Kotlin Engineer",
        educationSummary = "B.Tech Computer Science",
        rawText = """
            Rohan Kulkarni — Senior Android Engineer
            Skills: Kotlin, Jetpack Compose, Coroutines, Room, Hilt, Retrofit, WorkManager, OkHttp, Git, Gradle.
            Experience:
            PayScale App | Senior Android Engineer (2022 - Present)
            - Reduced crash rate by 38% across 900K users by refactoring coroutine error boundaries and WorkManager sync.
            - Built Jetpack Compose checkout modules integrated with REST APIs via Retrofit and OkHttp.
        """.trimIndent(),
        isActive = true
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        runCatching {
            WorkManager.initialize(context, Configuration.Builder().build())
        }

        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        secureVault = SecureVault(context)
        secureVault.clearAllApiKeys()
        secureVault.clearUserSession()
        appPreferences = AppPreferences(context)

        fakeMongo = FakeMongoCommandExecutor()
        mongoAuthService = MongoAuthService(
            commandExecutor = fakeMongo,
            secureVault = secureVault,
            activeUserDao = db.activeUserDao(),
            configProvider = { usersConfig }
        )
        mongoJobsClient = MongoAtlasSyncClient(
            commandExecutor = fakeMongo,
            configProvider = { jobsConfig }
        )

        val okHttp = OkHttpClient()
        val firebaseAuth = FirebaseAuth.getInstance()
        val dbId = context.getString(R.string.firestore_database_id)
        val firestore = FirebaseFirestore.getInstance(dbId)
        val firestoreUserRepo = FirestoreUserRepository(firestore, firebaseAuth)
        val pdfExtractor = PdfCvExtractor(context)
        val docGenerator = DocumentGenerator(context)
        val llmClient = UnifiedLlmClient(okHttp, secureVault, appPreferences, db.tokenLedgerDao())

        repository = JobPulseRepository(
            jobDao = db.jobDao(),
            cvProfileDao = db.cvProfileDao(),
            tokenLedgerDao = db.tokenLedgerDao(),
            llmClient = llmClient,
            documentGenerator = docGenerator,
            mongoAtlasSyncClient = mongoJobsClient,
            firestoreUserRepository = firestoreUserRepo,
            appPreferences = appPreferences,
            secureVault = secureVault,
            okHttpClient = okHttp
        )

        orchestrator = PipelineOrchestrator(
            appContext = context,
            linkedInScraper = LinkedInScraper(okHttp, secureVault),
            glassdoorScraper = GlassdoorScraper(okHttp, secureVault),
            llmClient = llmClient,
            repository = repository,
            appPreferences = appPreferences
        )

        viewModelStore = ViewModelStore()
        createViewModel = {
            JobPulseViewModel(
                repository = repository,
                orchestrator = orchestrator,
                llmClient = llmClient,
                pdfCvExtractor = pdfExtractor,
                glassdoorScraper = GlassdoorScraper(okHttp, secureVault),
                appPreferences = appPreferences,
                secureVault = secureVault,
                mongoAuthService = mongoAuthService,
                firestoreUserRepository = firestoreUserRepo,
                firebaseAuth = firebaseAuth,
                workManager = WorkManager.getInstance(context)
            ).also { vm -> viewModelStore.put("vm", vm) }
        }
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
    }

    // =========================================================================
    // 1. UNIFIED LLM CLIENT FIXES (THINKING PARTS, MODEL FAILOVER, STRICT JSON)
    // =========================================================================

    @Test
    fun `extractGeminiResponseText_skips_thought_parts_and_extracts_json_payload`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val geminiEnvelope = JSONObject().apply {
            put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("thought", true).put("text", "Let me analyze the candidate CV step by step..."))
                                .put(JSONObject().put("text", """{"professional_summary":"Delivered 38% fewer crashes."}"""))
                        )
                    )
                )
            )
        }

        val extracted = llmClient.extractGeminiResponseText(geminiEnvelope)
        assertTrue(extracted.startsWith("{"))
        assertFalse(extracted.contains("Let me analyze"))
        assertTrue(extracted.contains("Delivered 38% fewer crashes."))
    }

    @Test
    fun `extractClaudeResponseText_skips_thinking_blocks_and_extracts_json_payload`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val claudeEnvelope = JSONObject().apply {
            put(
                "content",
                JSONArray()
                    .put(JSONObject().put("type", "thinking").put("thinking", "Internal chain of thought"))
                    .put(JSONObject().put("type", "redacted_thinking").put("data", "opaque"))
                    .put(JSONObject().put("type", "text").put("text", """{"atsScore":88}"""))
            )
        }

        val extracted = llmClient.extractClaudeResponseText(claudeEnvelope)
        assertEquals("""{"atsScore":88}""", extracted)
    }

    @Test
    fun `parseTailoredCv_and_parseCoverLetter_throw_explicit_error_on_empty_or_invalid_json`() {
        val llmClient = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val dummyJob = JobDomain(dedupKey = "j1", title = "Android Engineer", company = "Acme", location = "Remote")

        val cvFailure = runCatching { llmClient.parseTailoredCv("not valid json", sampleCv) }
        assertTrue(cvFailure.isFailure)
        assertTrue(cvFailure.exceptionOrNull() is IllegalStateException)

        val emptyCvFailure = runCatching { llmClient.parseTailoredCv("{}", sampleCv) }
        assertTrue(emptyCvFailure.isFailure)

        val clFailure = runCatching { llmClient.parseCoverLetter("{}", sampleCv, dummyJob, "December 10, 2026") }
        assertTrue(clFailure.isFailure)
        assertTrue(clFailure.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `completeJson_fails_over_on_HTTP_404_model_not_found_to_available_fallback_model`() = runBlocking {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyTestFailoverKey")
        appPreferences.setProviderAndModel(AiProvider.GEMINI, "gemini-3.8-flash")

        val requestedUrls = mutableListOf<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            requestedUrls.add(req.url.toString())
            if (req.url.toString().contains("gemini-3.8-flash")) {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("""{"error":{"code":404,"message":"Model not found"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                val okEnvelope = JSONObject().apply {
                    put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", """{"score":8,"explanation":"Great Kotlin match."}""")))
                            )
                        )
                    )
                }.toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(okEnvelope.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val llmClient = UnifiedLlmClient(okHttp, secureVault, appPreferences, db.tokenLedgerDao())

        val result = llmClient.getMatchScore(
            sampleCv.rawText,
            JobDomain(dedupKey = "k1", title = "Android Engineer", company = "Acme", location = "Remote", aboutJob = "Kotlin Compose")
        )

        assertEquals(8, result.score)
        assertTrue("Expected at least 2 HTTP attempts across models", requestedUrls.size >= 2)
        assertTrue(requestedUrls.first().contains("gemini-3.8-flash"))
        assertFalse(requestedUrls.last().contains("gemini-3.8-flash"))
    }

    // =========================================================================
    // 2. PIPELINE ORCHESTRATOR CACHED/EXISTING RECOMMENDED BACKFILL FIX
    // =========================================================================

    @Test
    fun `runTailorRecommendedOnly_surfaces_missing_api_key_when_existing_recommended_jobs_lack_bundle`() = runBlocking {
        repository.saveCvProfile(sampleCv, makeActive = true)
        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "rec_untailored_1",
                title = "Senior Android Developer",
                company = "Nova Tech",
                location = "Bengaluru",
                aboutJob = "Kotlin Jetpack Compose Room WorkManager.",
                matchScore = 8,
                isRecommended = true
            ),
            userEmail = null
        ).getOrThrow()

        // No API key saved -> must attempt tailoring and emit ACTION_MISSING_API_KEY
        val progress = orchestrator.runTailorRecommendedOnly(limit = 5)
        assertEquals(PipelineStage.FAILED, progress.stage)
        assertEquals(PipelineOrchestrator.ACTION_MISSING_API_KEY, progress.actionHint)
    }

    @Test
    fun `runFullScrapePipeline_with_autoTailorRecommended_triggers_backfill_on_existing_untailored_recommended_jobs`() = runBlocking {
        repository.saveCvProfile(sampleCv, makeActive = true)
        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "cached_rec_no_bundle",
                title = "Android Platform Engineer",
                company = "Orbit Labs",
                location = "Remote",
                aboutJob = "Kotlin Coroutines Jetpack Compose WorkManager.",
                matchScore = 9,
                isRecommended = true,
                tailoredDirPath = ""
            ),
            userEmail = null
        ).getOrThrow()

        // Run pipeline with no sources (0 newly scraped jobs) and autoTailorRecommended = true, no API key:
        // Previously, 0 new scraped jobs skipped tailoring entirely; now backfill catches the untailored >6 job
        // and reaches tailoring (which accurately asks for API key via ACTION_MISSING_API_KEY).
        val progress = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Android Engineer",
                location = "Remote",
                experience = "3-5 years",
                limit = 5,
                sources = emptySet(),
                useAiScoring = false,
                autoTailorRecommended = true
            )
        )

        assertEquals(PipelineStage.FAILED, progress.stage)
        assertEquals(PipelineOrchestrator.ACTION_MISSING_API_KEY, progress.actionHint)
    }

    @Test
    fun `patchTailoredInfo_returns_matched_count_and_repository_identifies_incomplete_bundles`() = runBlocking {
        val missingPatch = mongoJobsClient.patchTailoredInfo(
            dedupKey = "non_existent_job",
            dirPath = "/tmp/fake",
            atsScore = 88,
            addIn = 10,
            addOut = 20,
            addCost = 0.01
        ).getOrThrow()
        assertEquals(0, missingPatch)

        val jobWithoutDir = JobDomain(dedupKey = "j_no_dir", title = "A", company = "B", location = "C", tailoredDirPath = "")
        assertFalse(repository.hasCompleteBundle(jobWithoutDir))

        val jobWithMissingDir = JobDomain(dedupKey = "j_missing", title = "A", company = "B", location = "C", tailoredDirPath = "/non/existent/bundle/path")
        assertFalse(repository.hasCompleteBundle(jobWithMissingDir))
    }

    // =========================================================================
    // 3. IMPORT TAB REDESIGN: JD TEXT ANALYZER -> SCORE -> ASK USER TO GENERATE
    // =========================================================================

    @Test
    fun `import_tab_removes_json_url_html_options_analyzes_jd_score_and_prompts_user_before_generating`() {
        runBlocking {
            repository.saveCvProfile(sampleCv, makeActive = true)
        }

        val viewModel = createViewModel()
        composeRule.setContent {
            JobPulseTheme {
                ManualImportScreen(viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        // Old JSON / JSON URL / Glassdoor HTML tabs must be completely gone
        composeRule.onNodeWithText("JSON / File").assertDoesNotExist()
        composeRule.onNodeWithText("JSON URL").assertDoesNotExist()
        composeRule.onNodeWithText("Glassdoor HTML").assertDoesNotExist()
        composeRule.onNodeWithText("Fetch & Normalize JSON").assertDoesNotExist()
        composeRule.onNodeWithText("Parse & Normalize HTML").assertDoesNotExist()

        // Active CV banner and plain-text JD inputs are present
        composeRule.onNodeWithTag("jd_active_cv_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("jd_text_input").assertIsDisplayed()
        composeRule.onNodeWithTag("analyze_jd_button").assertIsDisplayed()

        // Enter role, company & JD text
        composeRule.onNodeWithTag("jd_role_input").performTextInput("Senior Android Engineer")
        composeRule.onNodeWithTag("jd_company_input").performTextInput("Vertex Labs")
        composeRule.onNodeWithTag("jd_text_input").performTextInput(
            "We are hiring a Senior Android Engineer skilled in Kotlin, Jetpack Compose, Coroutines, Room, Hilt, Retrofit, WorkManager, and OkHttp."
        )
        composeRule.waitForIdle()

        // Click Analyze Resume Score
        composeRule.onNodeWithTag("analyze_jd_button").performClick()

        waitUntilWithMainLooper(timeoutMillis = 8_000) {
            composeRule.onAllNodesWithTag("jd_analysis_result_card").fetchSemanticsNodes().isNotEmpty()
        }

        // Scroll to verify Score card & explicit Yes/No Resume Generation Prompt
        composeRule.onNodeWithTag("jd_import_lazy_column")
            .performScrollToNode(hasTestTag("jd_analysis_result_card"))
        composeRule.onNodeWithTag("jd_analysis_result_card").assertIsDisplayed()
        composeRule.onNodeWithTag("jd_score_value").assertIsDisplayed()
        assertNotNull(viewModel.manualImportState.value.matchScore)
        assertTrue(viewModel.manualImportState.value.matchedKeywords.any { it.equals("kotlin", ignoreCase = true) })

        composeRule.onNodeWithTag("jd_import_lazy_column")
            .performScrollToNode(hasTestTag("jd_generate_prompt_card"))
        composeRule.onNodeWithTag("jd_generate_prompt_card").assertIsDisplayed()
        composeRule.onNodeWithText("Do you want to generate a tailored resume for this job?").assertIsDisplayed()
        composeRule.onNodeWithTag("jd_confirm_generate_yes_button").assertIsDisplayed()
        composeRule.onNodeWithTag("jd_confirm_generate_no_button").assertIsDisplayed()

        // Clicking Yes without API key prompts Settings CTA cleanly instead of silently failing
        composeRule.onNodeWithTag("jd_confirm_generate_yes_button").performClick()
        waitUntilWithMainLooper(timeoutMillis = 5_000) {
            viewModel.manualImportState.value.missingApiKeyForGeneration
        }
        composeRule.onNodeWithTag("jd_import_lazy_column")
            .performScrollToNode(hasTestTag("jd_open_settings_button"))
        composeRule.onNodeWithTag("jd_open_settings_button").assertIsDisplayed()

        // Clicking No skips generation while keeping the analyzed resume score visible
        composeRule.onNodeWithTag("jd_confirm_generate_no_button").performClick()
        composeRule.waitForIdle()
        assertFalse(viewModel.manualImportState.value.awaitGenerateConfirmation)
        composeRule.onNodeWithTag("jd_generate_prompt_card").assertDoesNotExist()
        composeRule.onNodeWithTag("jd_analysis_result_card").assertIsDisplayed()
    }
}
