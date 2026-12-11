package com.example.ui.viewmodel

import android.content.Context
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.documents.PdfCvExtractor
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.ActiveUserEntity
import com.example.data.local.JobPulseDatabase
import com.example.data.prefs.AppPreferences
import com.example.FakeMongoCommandExecutor
import com.example.data.remote.BsonDocument
import com.example.data.remote.JobCategoryFilter
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoAuthService
import com.example.data.remote.MongoCommandExecutor
import com.example.data.remote.MongoJobsConfig
import com.example.data.remote.MongoUsersConfig
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.AuthFlowScreen
import com.example.domain.model.AuthStatus
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.SearchConfig
import com.example.domain.model.UserAccount
import com.example.domain.pipeline.PipelineOrchestrator
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import com.example.testutil.ShadowTestPdfDocument
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher()
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ShadowTestPdfDocument::class])
class AuthAndJobPulseViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var vault: SecureVault
    private lateinit var prefs: AppPreferences
    private lateinit var firebaseAuth: FirebaseAuth
    private lateinit var firestoreRepo: FirestoreUserRepository
    private lateinit var workManager: WorkManager
    private lateinit var viewModelStore: ViewModelStore

    @Before
    fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setProjectId("test-jobpulse-vm")
                    .setApplicationId("1:1234567890:android:abcdef987654")
                    .setApiKey("AIzaSyTestDummyKeyForVmTests")
                    .build()
            )
        }
        runCatching {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        workManager = WorkManager.getInstance(context)
        firebaseAuth = FirebaseAuth.getInstance()
        firebaseAuth.signOut()
        firestoreRepo = FirestoreUserRepository(FirebaseFirestore.getInstance(), firebaseAuth)

        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = SecureVault(context)
        vault.clearAllApiKeys()
        vault.clearUserSession()
        vault.clearLinkedInSession()
        vault.clearGlassdoorSession()

        prefs = AppPreferences(context)
        prefs.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
        prefs.setMaxBudgetUsd(2.00)
        prefs.setDarkThemePreference("SYSTEM")
        prefs.setStrictQaIsolation(true)
        prefs.markSessionBudgetReset(0L)

        File(context.filesDir, "tailored_bundles").deleteRecursively()
        viewModelStore = ViewModelStore()
    }

    @After
    fun tearDown() {
        viewModelStore.clear()
        shadowOf(Looper.getMainLooper()).idle()
        db.close()
        File(context.filesDir, "tailored_bundles").deleteRecursively()
    }

    // =========================================================================
    // 1. AuthViewModel Launch & Session Routing
    // =========================================================================

    @Test
    fun authViewModel_noSession_routesToGoogleSignIn() = runTest {
        val authService = createMongoAuthService(mongoUri = "")
        val vm = createInStore("auth_none") { AuthViewModel(authService, vault, prefs) }

        awaitCondition { vm.uiState.value.screen !is AuthFlowScreen.CheckingSession }
        assertTrue(vm.uiState.value.screen is AuthFlowScreen.GoogleSignIn)
        assertFalse(vm.uiState.value.isMongoConfigured)

        vm.clearMessages()
        assertNull(vm.uiState.value.errorMessage)
        assertNull(vm.uiState.value.infoMessage)
    }

    @Test
    fun authViewModel_verifiedUserWithoutApiKey_opensSettingsForApiKey() = runTest {
        val user = UserAccount(
            id = "u_no_key",
            userName = "Kiran Rao",
            emailId = "kiran@example.com",
            isVerified = true,
            hasApiKeyHash = false,
            initialApiSetupCompleted = false
        )
        db.activeUserDao().upsertActiveUser(ActiveUserEntity.fromDomain(user))
        vault.saveUserSession(user)

        val authService = createMongoAuthService(mongoUri = "")
        val vm = createInStore("auth_needs_key") { AuthViewModel(authService, vault, prefs) }

        awaitCondition { vm.uiState.value.screen is AuthFlowScreen.Authenticated }
        val screen = vm.uiState.value.screen as AuthFlowScreen.Authenticated
        assertEquals("kiran@example.com", screen.user.emailId)
        assertTrue(screen.openSettingsForApiKey)
    }

    @Test
    fun authViewModel_verifiedUserWithCompletedSetup_restoresProviderPreferences() = runTest {
        val user = UserAccount(
            id = "u_ready",
            userName = "Neha Verma",
            emailId = "neha@example.com",
            isVerified = true,
            hasApiKeyHash = true,
            initialApiSetupCompleted = true,
            preferredProvider = AiProvider.CLAUDE.name,
            preferredModel = AiProvider.CLAUDE.defaultModel
        )
        db.activeUserDao().upsertActiveUser(ActiveUserEntity.fromDomain(user))
        vault.saveUserSession(user)

        val authService = createMongoAuthService(mongoUri = "")
        val vm = createInStore("auth_ready") { AuthViewModel(authService, vault, prefs) }

        awaitCondition { vm.uiState.value.screen is AuthFlowScreen.Authenticated }
        val screen = vm.uiState.value.screen as AuthFlowScreen.Authenticated
        assertFalse(screen.openSettingsForApiKey)
        assertEquals(AiProvider.CLAUDE, prefs.getSettingsOnce().provider)
        assertEquals(AiProvider.CLAUDE.defaultModel, prefs.getSettingsOnce().selectedModel)
    }

    // =========================================================================
    // 2. JobPulseViewModel Matches Pagination, Filtering, Error & Cache Clear
    // =========================================================================

    @Test
    fun jobPulseViewModel_matchesCategorySearchPaginationAndDelete() = runTest {
        val fakeMongo = FakeMongoCommandExecutor()
        val harness = createJobPulseHarness(
            mongoUri = "mongodb+srv://u:p@cluster.test/Scraper",
            executor = fakeMongo
        )
        harness.repository.upsertMergingSources(
            JobDomain(
                dedupKey = "j_rec",
                title = "Senior Kotlin SDET",
                company = "Orbit Labs",
                location = "Pune",
                matchScore = 9,
                isRecommended = true
            )
        )
        harness.repository.upsertMergingSources(
            JobDomain(
                dedupKey = "j_low",
                title = "Graphic Designer",
                company = "Studio X",
                location = "Mumbai",
                matchScore = 2,
                isRecommended = false
            )
        )

        val vm = harness.viewModel
        vm.refreshMatchesPage()
        awaitCondition { !vm.matchesPageState.value.isLoading && vm.matchesPageState.value.totalItems == 2 }
        assertEquals(2, vm.matchesPageState.value.items.size)
        assertEquals(1, vm.matchesPageState.value.counts.recommended)
        assertEquals(1, vm.matchesPageState.value.counts.nonAligned)

        // Category switch
        vm.selectMatchesCategory(JobCategoryFilter.RECOMMENDED)
        awaitCondition {
            !vm.matchesPageState.value.isLoading &&
                vm.matchesPageState.value.category == JobCategoryFilter.RECOMMENDED &&
                vm.matchesPageState.value.items.size == 1
        }
        assertEquals("j_rec", vm.matchesPageState.value.items.first().dedupKey)

        // Search query + submit now
        vm.selectMatchesCategory(JobCategoryFilter.ALL)
        awaitCondition { !vm.matchesPageState.value.isLoading && vm.matchesPageState.value.items.size == 2 }
        vm.updateMatchesSearchQuery("Designer")
        vm.submitMatchesSearchNow()
        awaitCondition {
            !vm.matchesPageState.value.isLoading &&
                vm.matchesPageState.value.items.size == 1 &&
                vm.matchesPageState.value.items.first().dedupKey == "j_low"
        }

        // Delete job archives to backup_jobs and removes from active matches
        vm.deleteJob("j_low")
        awaitCondition { vm.snackbarMessage.value?.contains("Backed up") == true }
        vm.consumeSnackbar()
        assertNull(vm.snackbarMessage.value)

        // Clear all active matches with backup
        vm.clearLocalJobCache()
        awaitCondition { vm.snackbarMessage.value?.contains("Backed up 1 job(s)") == true }
    }

    @Test
    fun jobPulseViewModel_mongoFailureSetsErrorStateAndBackupFailureNotifiesUser() = runTest {
        val failingExecutor = object : MongoCommandExecutor {
            override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument {
                throw IllegalStateException("Atlas cluster unreachable")
            }
        }
        val harness = createJobPulseHarness(
            mongoUri = "mongodb://127.0.0.1:27017/Scraper",
            executor = failingExecutor
        )
        val vm = harness.viewModel
        vm.refreshMatchesPage()
        awaitCondition { !vm.matchesPageState.value.isLoading && vm.matchesPageState.value.errorMessage != null }
        assertTrue(vm.matchesPageState.value.errorMessage.orEmpty().contains("Atlas cluster unreachable"))

        vm.deleteJob("any_key")
        awaitCondition { vm.snackbarMessage.value?.contains("backup failed") == true }
    }

    // =========================================================================
    // 3. Pipeline Precondition Guards & Pause/Resume/Cancel
    // =========================================================================

    @Test
    fun jobPulseViewModel_pipelineGuardsCatchMissingCvAndMissingApiKey() = runTest {
        val harness = createJobPulseHarness(mongoUri = "")
        val vm = harness.viewModel

        // Missing active CV triggers ACTION_MISSING_CV
        vm.startFullScrapePipeline(SearchConfig(targetRole = "QA", location = "Pune", limit = 5))
        awaitCondition { vm.pipelineProgress.value.actionHint == PipelineOrchestrator.ACTION_MISSING_CV }
        assertTrue(vm.snackbarMessage.value.orEmpty().contains("active CV"))

        // Save an active CV, then missing API key triggers ACTION_MISSING_API_KEY
        vm.saveCvProfile(
            CvProfile(label = "Master CV", rawText = "Kotlin QA Automation Engineer", fullName = "Aarav"),
            makeActive = true
        )
        awaitCondition { harness.repository.getActiveCvOnce() != null }

        vm.startMatchOnlyPipeline()
        awaitCondition {
            vm.pipelineProgress.value.actionHint == PipelineOrchestrator.ACTION_MISSING_API_KEY &&
                !vm.isPipelineBusy.value
        }

        vm.consumeSnackbar()
        vm.startTailorExistingRecommendedPipeline()
        awaitCondition {
            vm.snackbarMessage.value.orEmpty().contains("AI Tailored Resumes") &&
                !vm.isPipelineBusy.value
        }

        // Pause / Resume / Cancel delegates to orchestrator cleanly
        vm.pausePipeline()
        assertTrue(vm.isPipelinePaused())
        vm.resumePipeline()
        assertFalse(vm.isPipelinePaused())
        vm.cancelPipeline()
        awaitCondition { !vm.isPipelineBusy.value }
        assertFalse(vm.isPipelineBusy.value)
    }

    // =========================================================================
    // 4. Plain-Text JD Analyzer, Confirmation Flow & AI Tailoring
    // =========================================================================

    @Test
    fun jobPulseViewModel_jdAnalyzerOfflineFallbackConfirmGenerateAndDecline() = runTest {
        val fakeHttp = mockLlmHttpClient()
        val harness = createJobPulseHarness(mongoUri = "", okHttpClient = fakeHttp)
        val vm = harness.viewModel

        // Blank JD prompts user
        vm.analyzeJobDescription(jdTextOverride = "   ")
        assertTrue(vm.manualImportState.value.statusMessage.contains("Paste a job description"))

        // Non-blank JD without active CV shows missing CV message
        vm.analyzeJobDescription(jdTextOverride = "Senior QA Engineer at Acme\nKotlin, Appium, CI/CD")
        awaitCondition { vm.manualImportState.value.statusMessage.contains("active CV") }

        // Add active CV -> score offline (no API key yet)
        vm.saveCvProfile(
            CvProfile(
                label = "QA Master",
                rawText = "Rohan Patel\nPune, India\nrohan@example.com\nSenior QA Engineer skilled in Kotlin, Appium, Selenium, CI/CD, API testing.",
                fullName = "Rohan Patel",
                email = "rohan@example.com",
                location = "Pune, India"
            ),
            makeActive = true
        )
        awaitCondition { harness.repository.getActiveCvOnce() != null }

        vm.updateJdText("Title: Senior QA Engineer\nCompany: Acme Tech\nSkills: Kotlin, Appium, CI/CD, REST API")
        vm.analyzeJobDescription()
        awaitCondition { !vm.manualImportState.value.isAnalyzing && vm.manualImportState.value.awaitGenerateConfirmation }

        val analyzed = vm.manualImportState.value
        assertNotNull(analyzed.matchScore)
        assertFalse(analyzed.isAiScored)
        assertEquals("Senior QA Engineer", analyzed.analyzedJob?.title)
        assertEquals("Acme Tech", analyzed.analyzedJob?.company)

        // Confirm without API key sets missingApiKeyForGeneration
        vm.confirmGenerateTailoredResume()
        awaitCondition { vm.manualImportState.value.missingApiKeyForGeneration }

        // Decline skips generation cleanly
        vm.declineGenerateTailoredResume()
        assertFalse(vm.manualImportState.value.awaitGenerateConfirmation)
        assertTrue(vm.manualImportState.value.statusMessage.contains("Skipped"))

        // Editing the JD clears stale score and confirmation prompt
        vm.updateJdText("Title: Staff QA Engineer\nCompany: Acme Tech\nSkills: Kotlin, Appium")
        assertNull(vm.manualImportState.value.matchScore)
        assertFalse(vm.manualImportState.value.awaitGenerateConfirmation)
        assertNull(vm.manualImportState.value.analyzedJob)

        // Configure Claude API key -> analyze with AI & generate tailored resume bundle!
        vm.saveProviderConfig(AiProvider.CLAUDE, AiProvider.CLAUDE.defaultModel, "sk-ant-test-key")
        awaitCondition { vault.hasApiKey(AiProvider.CLAUDE) && prefs.getSettingsOnce().provider == AiProvider.CLAUDE }

        vm.analyzeJobDescription(
            jdTextOverride = "Senior SDET at Nimbus\nKotlin, Appium, CI/CD, Playwright"
        )
        awaitCondition { !vm.manualImportState.value.isAnalyzing && vm.manualImportState.value.awaitGenerateConfirmation }
        assertTrue(vm.manualImportState.value.isAiScored)
        assertEquals(9, vm.manualImportState.value.matchScore)

        vm.confirmGenerateTailoredResume()
        awaitCondition(timeoutMs = 15_000L) {
            !vm.manualImportState.value.isGeneratingResume &&
                vm.manualImportState.value.generatedBundleJob != null
        }
        val generated = vm.manualImportState.value.generatedBundleJob!!
        assertEquals(94, generated.atsScore)
        assertNotNull(generated.tailoredDirPath)

        // Deleting the generated bundle removes it from disk and Vault state
        val generatedDir = requireNotNull(generated.tailoredDirPath)
        vm.deleteTailoredBundle(generatedDir)
        awaitCondition { !File(generatedDir).exists() && vm.bundles.value.none { it.folderPath == generatedDir } }

        vm.clearManualImport()
        assertEquals(ManualImportUiState(), vm.manualImportState.value)
    }

    // =========================================================================
    // 5. Settings, Sessions, CV Switching & Sign-Out Cleanup
    // =========================================================================

    @Test
    fun jobPulseViewModel_settingsSessionsCvCrudAndSignOutCleanup() = runTest {
        val harness = createJobPulseHarness(mongoUri = "")
        val vm = harness.viewModel

        vault.saveUserSession(UserAccount(id = "u1", userName = "Dev User", emailId = "dev@example.com", isVerified = true))
        db.activeUserDao().upsertActiveUser(ActiveUserEntity.fromDomain(vault.userSession.value!!))

        vm.saveProviderConfig(AiProvider.GEMINI, "models/gemini-3-flash-preview", "AIzaSy-key-saved")
        awaitCondition { vault.hasApiKey(AiProvider.GEMINI) && vm.snackbarMessage.value?.contains("Saved") == true }
        assertTrue(vm.hasProviderApiKey(AiProvider.GEMINI))

        vm.deleteProviderApiKey(AiProvider.GEMINI)
        awaitCondition { !vault.hasApiKey(AiProvider.GEMINI) }

        vm.setMaxBudget(4.50)
        vm.setDarkThemePreference("DARK")
        vm.setStrictQaIsolation(false)
        vm.saveCustomCityAliases(mapOf("Pune" to listOf("Hinjawadi")))
        awaitCondition {
            val s = prefs.getSettingsOnce()
            s.maxBudgetUsd == 4.50 && s.darkThemePreference == "DARK" && !s.strictQaIsolation && s.customCityAliases.containsKey("pune")
        }

        vm.saveLinkedInSession("li_at=abc", "DesktopUA")
        assertEquals(AuthStatus.CONNECTED, vm.linkedInSession.value.status)
        vm.clearLinkedInSession()
        assertEquals(AuthStatus.GUEST_ONLY, vm.linkedInSession.value.status)

        vm.saveGlassdoorSession("gd=xyz", "DesktopUA")
        assertEquals(AuthStatus.CONNECTED, vm.glassdoorSession.value.status)
        vm.clearGlassdoorSession()
        assertEquals(AuthStatus.GUEST_ONLY, vm.glassdoorSession.value.status)

        // Sign-out wipes vault, Room active user, and resets Firestore sync flags
        vault.setApiKey(AiProvider.GEMINI, "AIzaSy-temp")
        vm.prepareForGoogleSignOut()
        assertNull(vault.userSession.value)
        assertTrue(vault.configuredProviders.value.isEmpty())
        assertNull(db.activeUserDao().getActiveUser())
        assertFalse(vm.pendingInitialApiSetup.value)
        assertNull(vm.firestoreUserProfile.value)
        assertFalse(vm.firestoreCloudStatus.value.isConnected)
    }

    // =========================================================================
    // Harness & Helpers
    // =========================================================================

    private data class JobPulseHarness(
        val repository: JobPulseRepository,
        val viewModel: JobPulseViewModel
    )

    private fun createMongoAuthService(
        mongoUri: String,
        executor: MongoCommandExecutor = FakeMongoCommandExecutor()
    ): MongoAuthService {
        return MongoAuthService(
            commandExecutor = executor,
            secureVault = vault,
            activeUserDao = db.activeUserDao(),
            configProvider = { MongoUsersConfig(mongoUri, "Scraper", "user_details", "vm-test-secret-key-32-chars") }
        )
    }

    private fun createJobPulseHarness(
        mongoUri: String,
        executor: MongoCommandExecutor = FakeMongoCommandExecutor(),
        okHttpClient: OkHttpClient = OkHttpClient()
    ): JobPulseHarness {
        val mongoJobs = MongoAtlasSyncClient(
            commandExecutor = executor,
            configProvider = { MongoJobsConfig(mongoUri, "Scraper", "job_details", "backup_jobs") }
        )
        val mongoAuth = createMongoAuthService(mongoUri, executor)
        val llmClient = UnifiedLlmClient(okHttpClient, vault, prefs, db.tokenLedgerDao())
        val docGen = DocumentGenerator(context)
        val repository = JobPulseRepository(
            jobDao = db.jobDao(),
            cvProfileDao = db.cvProfileDao(),
            tokenLedgerDao = db.tokenLedgerDao(),
            llmClient = llmClient,
            documentGenerator = docGen,
            mongoAtlasSyncClient = mongoJobs,
            firestoreUserRepository = firestoreRepo,
            appPreferences = prefs,
            secureVault = vault,
            okHttpClient = okHttpClient
        )
        val linkedInScraper = LinkedInScraper(okHttpClient, vault)
        val glassdoorScraper = GlassdoorScraper(okHttpClient, vault)
        val orchestrator = PipelineOrchestrator(
            appContext = context,
            linkedInScraper = linkedInScraper,
            glassdoorScraper = glassdoorScraper,
            llmClient = llmClient,
            repository = repository,
            appPreferences = prefs
        )
        val vm = createInStore("jp_${System.nanoTime()}") {
            JobPulseViewModel(
                repository = repository,
                orchestrator = orchestrator,
                llmClient = llmClient,
                pdfCvExtractor = PdfCvExtractor(context),
                glassdoorScraper = glassdoorScraper,
                appPreferences = prefs,
                secureVault = vault,
                mongoAuthService = mongoAuth,
                firestoreUserRepository = firestoreRepo,
                firebaseAuth = firebaseAuth,
                workManager = workManager
            )
        }
        return JobPulseHarness(repository, vm)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : ViewModel> createInStore(key: String, factory: () -> T): T {
        val provider = ViewModelProvider(
            viewModelStore,
            object : ViewModelProvider.Factory {
                override fun <VM : ViewModel> create(modelClass: Class<VM>): VM = factory() as VM
            }
        )
        return provider.get(key, ViewModel::class.java) as T
    }

    private suspend fun awaitCondition(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            mainDispatcherRule.dispatcher.scheduler.runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(15)
        }
        mainDispatcherRule.dispatcher.scheduler.runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Condition was not met within ${timeoutMs}ms", predicate())
    }

    private fun mockLlmHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req: Request = chain.request()
                val bodyBuf = okio.Buffer()
                req.body?.writeTo(bodyBuf)
                val bodyStr = bodyBuf.readUtf8()
                val textPayload = when {
                    bodyStr.contains("atsScore") -> """{"atsScore":94,"matchedKeywords":["Kotlin","Appium"],"missingKeywords":["Swift"]}"""
                    bodyStr.contains("opening_paragraph") -> """{
                        "recipient_name":"Hiring Manager",
                        "company_name":"Nimbus",
                        "date":"May 1, 2026",
                        "subject":"Senior SDET Application",
                        "salutation":"Dear Hiring Manager,",
                        "opening_paragraph":"Reduced regression cycle time by 45% using Kotlin & Appium.",
                        "body_paragraphs":["Built CI/CD automation across mobile releases."],
                        "closing_paragraph":"Looking forward to discussing this role.",
                        "sign_off":"Sincerely,",
                        "sender_name":"Rohan Patel"
                    }"""
                    bodyStr.contains("professional_summary") -> """{
                        "contact_info":{"name":"Rohan Patel","email":"rohan@example.com","location":"Pune, India"},
                        "professional_summary":"QA automation engineer cutting release defects by 45% with Kotlin and Appium.",
                        "skills":{"Automation":["Kotlin","Appium","Playwright"]},
                        "work_experience":[{"company":"Orbit","role":"QA Engineer","location":"Pune","dates":"2022-2026","bullets":["Reduced regression time by 45% by building Kotlin UI suites."]}]
                    }"""
                    else -> """{"score":9,"explanation":"Excellent Kotlin and Appium QA alignment."}"""
                }
                val claudeEnvelope = JSONObject().apply {
                    put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", textPayload)))
                    put("usage", JSONObject().put("input_tokens", 120).put("output_tokens", 50))
                }.toString()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(claudeEnvelope.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()
    }
}
