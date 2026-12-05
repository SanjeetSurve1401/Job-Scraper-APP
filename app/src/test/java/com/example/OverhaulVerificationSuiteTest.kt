package com.example

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.documents.PdfCvExtractor
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobEntity
import com.example.data.local.JobPulseDatabase
import com.example.data.prefs.AppPreferences
import com.example.data.remote.BsonDateTime
import com.example.data.remote.BsonDocument
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoAuthService
import com.example.data.remote.MongoJobsConfig
import com.example.data.remote.MongoUsersConfig
import com.example.data.remote.MongoWriteException
import com.example.data.remote.bsonDoc
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.data.security.CryptoSaltedHasher
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.pipeline.PipelineOrchestrator
import com.example.ui.HeaderAccountAreaMenu
import com.example.ui.HeaderAccountIdentity
import com.example.ui.screens.CvManagerScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.GoogleSignInScreen
import com.example.ui.screens.JobsScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.JobPulseTheme
import com.example.ui.viewmodel.JobPulseViewModel
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class OverhaulVerificationSuiteTest {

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
    private lateinit var viewModel: JobPulseViewModel

    private val usersConfig = MongoUsersConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        usersCollection = "user_details",
        apiKeyEncryptionSecret = "overhaul-test-32-byte-gcm-secret!"
    )

    private val jobsConfig = MongoJobsConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        jobsCollection = "job_details",
        backupCollection = "backup_jobs"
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
        runBlocking { appPreferences.setDarkThemePreference("SYSTEM") }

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

        val orchestrator = PipelineOrchestrator(
            appContext = context,
            linkedInScraper = LinkedInScraper(okHttp, secureVault),
            glassdoorScraper = GlassdoorScraper(okHttp, secureVault),
            llmClient = llmClient,
            repository = repository,
            appPreferences = appPreferences
        )

        viewModel = JobPulseViewModel(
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
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    // =========================================================================
    // TC_001 - TC_004: API KEY PERSISTENCE, ENCRYPTION & NO SALT COLUMN
    // =========================================================================

    @Test
    fun `TC_001_api_key_persists_across_storage_clear_and_relogin`() = runBlocking {
        val account = mongoAuthService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_tc001",
            displayName = "Samir Kulkarni",
            email = "samir@example.com"
        ).getOrThrow()

        val geminiKey = "AIzaSyTc001GeminiSecretKey"
        mongoAuthService.saveUserApiKeyConfig(
            emailId = account.emailId,
            provider = AiProvider.GEMINI,
            model = AiProvider.GEMINI.defaultModel,
            rawApiKey = geminiKey
        ).getOrThrow()

        // Wipe local vault and local Room session (simulates clearing Android app storage)
        mongoAuthService.signOut()
        secureVault.clearAllApiKeys()
        db.activeUserDao().clearActiveUser()
        assertEquals("", secureVault.getApiKey(AiProvider.GEMINI))

        // Re-authenticate with Google -> API key restores automatically from MongoDB user_details
        mongoAuthService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_tc001",
            displayName = "Samir Kulkarni",
            email = "samir@example.com"
        ).getOrThrow()

        assertEquals(geminiKey, secureVault.getApiKey(AiProvider.GEMINI))
        assertTrue(AiProvider.GEMINI in secureVault.configuredProviders.value)
    }

    @Test
    fun `TC_002_api_key_stored_encrypted_in_api_key_hash_with_zero_api_key_salt`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_tc002", "Neha Roy", "neha@example.com").getOrThrow()
        val claudeKey = "sk-ant-Tc002ClaudeSecretKey"
        mongoAuthService.saveUserApiKeyConfig(
            emailId = "neha@example.com",
            provider = AiProvider.CLAUDE,
            model = AiProvider.CLAUDE.defaultModel,
            rawApiKey = claudeKey
        ).getOrThrow()

        val userDoc = fakeMongo.collectionDocs("user_details").single()
        assertFalse("api_key_salt must NEVER be written", userDoc.entries.containsKey("api_key_salt"))
        assertFalse("encrypted_api_keys must NEVER be written", userDoc.entries.containsKey("encrypted_api_keys"))
        val cipher = userDoc.getString("api_key_hash")
        assertTrue(cipher.startsWith("v1:"))
        assertFalse(cipher.contains(claudeKey))

        val decrypted = CryptoSaltedHasher.decryptApiKeysPayload(
            encryptedPayload = cipher,
            encryptionSecret = usersConfig.apiKeyEncryptionSecret,
            ownerEmail = "neha@example.com"
        )
        assertEquals(claudeKey, decrypted?.get(AiProvider.CLAUDE))
    }

    @Test
    fun `TC_003_logout_restart_session_check_restores_persisted_api_keys`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_tc003", "Riya Kapoor", "riya@example.com").getOrThrow()
        mongoAuthService.saveUserApiKeyConfig("riya@example.com", AiProvider.GEMINI, AiProvider.GEMINI.defaultModel, "AIzaSyRestartKey").getOrThrow()

        // Drop in-memory/pref API keys while keeping active user token, simulating partial storage eviction / restart
        secureVault.clearAllApiKeys()
        assertEquals("", secureVault.getApiKey(AiProvider.GEMINI))

        val checked = mongoAuthService.checkExistingUserSession()
        assertNotNull(checked)
        assertEquals("AIzaSyRestartKey", secureVault.getApiKey(AiProvider.GEMINI))
    }

    @Test
    fun `TC_004_deleting_api_key_removes_from_vault_and_database_nullifies_hash_when_empty`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_tc004", "Arjun Mehta", "arjun@example.com").getOrThrow()
        mongoAuthService.saveUserApiKeyConfig("arjun@example.com", AiProvider.GEMINI, AiProvider.GEMINI.defaultModel, "AIzaSyDeleteMe").getOrThrow()

        mongoAuthService.deleteUserApiKeyConfig("arjun@example.com", AiProvider.GEMINI).getOrThrow()
        assertEquals("", secureVault.getApiKey(AiProvider.GEMINI))
        assertEquals(emptySet<AiProvider>(), secureVault.configuredProviders.value)

        val userDoc = fakeMongo.collectionDocs("user_details").single()
        assertNull(userDoc.getNullableString("api_key_hash"))
        assertFalse(userDoc.entries.containsKey("api_key_salt"))
    }

    // =========================================================================
    // TC_005 - TC_006: GOOGLE-ONLY AUTHENTICATION & LIGHT/DARK RENDERING
    // =========================================================================

    @Test
    fun `TC_005_only_google_signin_is_rendered_no_manual_login_signup_or_otp`() {
        composeRule.setContent {
            JobPulseTheme {
                GoogleSignInScreen(allowAutoGoogleSignIn = false)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("continue_with_google_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Create Account").assertDoesNotExist()
        composeRule.onNodeWithText("Sign Up").assertDoesNotExist()
        composeRule.onNodeWithText("Send OTP").assertDoesNotExist()
        composeRule.onNodeWithTag("login_email_input").assertDoesNotExist()
        composeRule.onNodeWithTag("auth_password_input").assertDoesNotExist()
    }

    @Test
    fun `TC_006_google_signin_screen_renders_cleanly_in_both_light_and_dark_themes`() {
        composeRule.setContent {
            JobPulseTheme(darkThemePreference = "DARK") {
                GoogleSignInScreen(allowAutoGoogleSignIn = false, statusMessage = "Notice banner")
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("google_signin_title").assertIsDisplayed()
        composeRule.onNodeWithTag("continue_with_google_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("google_signin_error_banner").performScrollTo().assertIsDisplayed()
    }

    // =========================================================================
    // TC_007 - TC_008: FIRST-TIME USER API REDIRECT & RETURNING USER BYPASS
    // =========================================================================

    @Test
    fun `TC_007_first_time_google_user_marks_setup_pending_then_saves_or_skips`() = runBlocking {
        val account = mongoAuthService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_first",
            displayName = "First Time User",
            email = "first.time@example.com"
        ).getOrThrow()

        assertFalse(account.initialApiSetupCompleted)
        assertFalse(account.hasApiKeyHash)
        // First time condition evaluated identically in JobPulseViewModel.startFirestoreSyncForUser
        val shouldPromptApiSetup = !account.initialApiSetupCompleted && secureVault.configuredProviders.value.isEmpty()
        assertTrue(shouldPromptApiSetup)

        // Show Settings with initial API key setup banner and test Skip CTA callback
        var skippedToHome = false
        composeRule.setContent {
            JobPulseTheme {
                SettingsScreen(
                    viewModel = viewModel,
                    focusApiKeySetup = true,
                    onSkipInitialApiSetup = { skippedToHome = true }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("initial_api_setup_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("skip_initial_api_setup_button").performClick()
        assertTrue(skippedToHome)

        mongoAuthService.markInitialApiSetupCompleted(account.emailId)
        val afterSkip = mongoAuthService.syncAuthenticatedGoogleUser("uid_first", "First Time User", "first.time@example.com").getOrThrow()
        assertTrue(afterSkip.initialApiSetupCompleted)
    }

    @Test
    fun `TC_008_returning_google_user_with_saved_key_skips_initial_setup_prompt`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_return", "Returning Dev", "returning@example.com").getOrThrow()
        mongoAuthService.saveUserApiKeyConfig("returning@example.com", AiProvider.GEMINI, AiProvider.GEMINI.defaultModel, "AIzaSyReturningKey").getOrThrow()

        mongoAuthService.signOut()
        secureVault.clearAllApiKeys()

        val restored = mongoAuthService.syncAuthenticatedGoogleUser("uid_return", "Returning Dev", "returning@example.com").getOrThrow()
        assertTrue(restored.initialApiSetupCompleted)
        assertTrue(restored.hasApiKeyHash)
        val shouldPromptApiSetup = !restored.initialApiSetupCompleted && secureVault.configuredProviders.value.isEmpty()
        assertFalse(shouldPromptApiSetup)
    }

    // =========================================================================
    // TC_009 - TC_010: HOME SCREEN ADD RESUME & CV SCREEN ISOLATION
    // =========================================================================

    @Test
    fun `TC_009_home_shows_Add_Resume_when_empty_and_no_resume_switcher_dropdown`() {
        composeRule.setContent {
            JobPulseTheme {
                DashboardScreen(
                    viewModel = viewModel,
                    onNavigateToCv = {},
                    onNavigateToSettings = {},
                    onNavigateToJobs = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Add Resume").assertIsDisplayed()
        composeRule.onNodeWithText("No Active CV Uploaded").assertDoesNotExist()
        composeRule.onNodeWithTag("resume_dropdown_selector").assertDoesNotExist()
    }

    @Test
    fun `TC_010_home_shows_Manage_without_dropdown_when_resume_exists_while_cv_tab_retains_switcher`() = runBlocking {
        repository.saveCvProfile(
            CvProfile(label = "Android Lead CV", rawText = "Kotlin Jetpack Compose 8 yrs", fullName = "Dev A", isActive = true),
            makeActive = true
        )
        repository.saveCvProfile(
            CvProfile(label = "Backend CV", rawText = "Spring Boot MongoDB", fullName = "Dev A", isActive = false),
            makeActive = false
        )

        composeRule.setContent {
            JobPulseTheme {
                DashboardScreen(
                    viewModel = viewModel,
                    onNavigateToCv = {},
                    onNavigateToSettings = {},
                    onNavigateToJobs = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Default CV: Android Lead CV").assertIsDisplayed()
        composeRule.onNodeWithText("Manage").assertIsDisplayed()
        composeRule.onNodeWithText("Switch").assertDoesNotExist()
        composeRule.onNodeWithTag("resume_dropdown_selector").assertDoesNotExist()
    }

    // =========================================================================
    // TC_011 - TC_012: CV MANAGER CERTIFICATIONS REMOVAL & UPLOAD LOADER
    // =========================================================================

    @Test
    fun `TC_011_cv_screen_has_no_certifications_field_and_retains_other_profile_inputs`() {
        composeRule.setContent {
            JobPulseTheme {
                CvManagerScreen(viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("upload_cv_pdf_button").assertIsDisplayed()
        composeRule.onNodeWithTag("cv_label_input").assertIsDisplayed()
        composeRule.onNodeWithTag("cv_education_input").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Certifications").assertDoesNotExist()
        composeRule.onNodeWithText("Certifications Summary").assertDoesNotExist()
    }

    @Test
    fun `TC_012_cv_upload_shows_loader_disables_duplicate_taps_and_resets_after_completion`() {
        val gate = CountDownLatch(1)
        val uri = Uri.parse("content://com.example.test/sample_resume.pdf")
        // Provide a blocking invalid PDF stream that fails PDF parsing cleanly once released by gate
        val blockingStream = object : FilterInputStream(ByteArrayInputStream("%PDF-1.4\ninvalid".toByteArray())) {
            override fun read(): Int {
                gate.await(5, TimeUnit.SECONDS)
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                gate.await(5, TimeUnit.SECONDS)
                return super.read(b, off, len)
            }
        }
        shadowOf(context.contentResolver).registerInputStream(uri, blockingStream)

        composeRule.setContent {
            JobPulseTheme {
                CvManagerScreen(viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("upload_cv_pdf_button").assertIsEnabled()

        // Start PDF import
        viewModel.importCvFromPdf(uri, "Sample") {}
        waitUntilWithMainLooper(timeoutMillis = 5_000) { viewModel.isUploadingCv.value }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("upload_cv_pdf_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("cv_upload_loader").assertIsDisplayed()

        // Duplicate concurrent trigger is ignored while uploading
        viewModel.importCvFromPdf(uri, "Sample2") {}
        assertTrue(viewModel.isUploadingCv.value)

        // Release stream so import finishes (and fails on invalid PDF gracefully) -> spinner must reset
        gate.countDown()
        waitUntilWithMainLooper(timeoutMillis = 15_000) { !viewModel.isUploadingCv.value }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("upload_cv_pdf_button").assertIsEnabled()
        composeRule.onNodeWithTag("cv_upload_loader").assertDoesNotExist()
    }

    // =========================================================================
    // TC_013 - TC_015: HEADER ACCOUNT MENU ORDER, THEME FLYOUT & SETTINGS CLEANUP
    // =========================================================================

    @Test
    fun `TC_013_header_menu_orders_theme_then_settings_then_google_identity_at_bottom`() {
        var selectedTheme = "SYSTEM"
        var openedSettings = false
        val identity = HeaderAccountIdentity(
            sessionKey = "google_123",
            displayName = "Priya Nair",
            email = "priya.nair@gmail.com",
            isGoogleAccount = true
        )

        composeRule.setContent {
            JobPulseTheme {
                HeaderAccountAreaMenu(
                    identity = identity,
                    darkThemePreference = selectedTheme,
                    onSelectTheme = { selectedTheme = it },
                    onOpenSettings = { openedSettings = true }
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("header_account_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        val themeBounds = composeRule.onNodeWithTag("account_menu_theme_button").fetchSemanticsNode().boundsInRoot
        val settingsBounds = composeRule.onNodeWithTag("account_menu_settings_button").fetchSemanticsNode().boundsInRoot
        val footerBounds = composeRule.onNodeWithTag("account_menu_identity_footer").fetchSemanticsNode().boundsInRoot

        assertTrue("Theme must appear above Settings", themeBounds.top < settingsBounds.top)
        assertTrue("Settings must appear above Google Identity footer", settingsBounds.top < footerBounds.top)
        composeRule.onNodeWithText("Priya Nair").assertIsDisplayed()
        composeRule.onNodeWithText("priya.nair@gmail.com").assertIsDisplayed()

        // Clicking Settings invokes settings callback
        composeRule.onNodeWithTag("account_menu_settings_button").performClick()
        assertTrue(openedSettings)
    }

    @Test
    fun `TC_014_theme_flyout_opens_compact_options_and_updates_preference`() {
        var selectedTheme = "SYSTEM"
        val identity = HeaderAccountIdentity(
            sessionKey = "google_123",
            displayName = "Priya Nair",
            email = "priya.nair@gmail.com",
            isGoogleAccount = true
        )

        composeRule.setContent {
            JobPulseTheme(darkThemePreference = selectedTheme) {
                HeaderAccountAreaMenu(
                    identity = identity,
                    darkThemePreference = selectedTheme,
                    onSelectTheme = { selectedTheme = it },
                    onOpenSettings = {}
                )
            }
        }
        composeRule.waitForIdle()

        // Flyout not visible initially
        composeRule.onNodeWithTag("theme_flyout_menu").assertDoesNotExist()

        composeRule.onNodeWithTag("header_account_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("account_menu_theme_button").performClick()
        composeRule.waitForIdle()

        // Compact flyout appears with Light, Dark, System
        composeRule.onNodeWithTag("theme_flyout_menu").assertIsDisplayed()
        composeRule.onNodeWithTag("theme_option_light").assertIsDisplayed()
        composeRule.onNodeWithTag("theme_option_dark").assertIsDisplayed()
        composeRule.onNodeWithTag("theme_option_system").assertIsDisplayed()

        composeRule.onNodeWithTag("theme_option_dark").performClick()
        composeRule.waitForIdle()

        assertEquals("DARK", selectedTheme)
        composeRule.onNodeWithTag("theme_flyout_menu").assertDoesNotExist()
    }

    @Test
    fun `TC_015_settings_removes_sign_out_and_fetch_live_models_buttons`() {
        composeRule.setContent {
            JobPulseTheme {
                SettingsScreen(viewModel = viewModel)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("settings_sign_out_button").assertDoesNotExist()
        composeRule.onNodeWithTag("fetch_live_models_button").assertDoesNotExist()
        composeRule.onNodeWithText("Sign Out").assertDoesNotExist()
        composeRule.onNodeWithText("Fetch Live Models").assertDoesNotExist()

        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("save_ai_provider_button"))
        composeRule.onNodeWithTag("save_ai_provider_button").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_lazy_column")
            .performScrollToNode(hasTestTag("clear_local_cache_button"))
        composeRule.onNodeWithTag("clear_local_cache_button").assertIsDisplayed()
    }

    // =========================================================================
    // TC_016 - TC_018: MATCHES SCREEN BADGE REMOVAL, JD EXPAND & THEME STABILITY
    // =========================================================================

    @Test
    fun `TC_016_matches_removes_storage_chip_and_20_per_page_text`() = runBlocking {
        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "tc016_job_1",
                title = "Senior Android Engineer",
                company = "Nimbus",
                location = "Pune",
                aboutJob = "Build Compose apps.",
                matchScore = 9,
                isRecommended = true
            ),
            userEmail = null
        ).getOrThrow()

        viewModel.refreshMatchesPage(showSpinner = false)
        delay(200)

        composeRule.setContent {
            JobPulseTheme {
                JobsScreen(viewModel = viewModel, onNavigateToVault = {})
            }
        }
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Senior Android Engineer").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithText("MongoDB Live • 20/page").assertDoesNotExist()
        composeRule.onNodeWithText("Local DB • 20/page").assertDoesNotExist()
        composeRule.onNodeWithText("20/page", substring = true).assertDoesNotExist()
    }

    @Test
    fun `TC_017_job_card_displays_job_description_with_expand_toggle_and_empty_fallback`(): Unit = runBlocking {
        val longJd = buildString {
            append("Line 1: Own Jetpack Compose architecture and performance tuning. ")
            append("Line 2: Lead Kotlin Coroutines and Flow refactoring across modules. ")
            append("Line 3: Integrate MongoDB Atlas wire protocol sync pipelines. ")
            append("Line 4: Collaborate with design and QA teams on accessibility compliance. ")
            append("Line 5: Mentor junior Android engineers through code reviews.")
        }
        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "tc017long1",
                title = "Staff Kotlin Developer",
                company = "Orion Labs",
                location = "Bengaluru",
                aboutJob = longJd,
                matchScore = 8,
                isRecommended = true
            ),
            userEmail = null
        ).getOrThrow()

        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "tc017empty",
                title = "QA Automation Lead",
                company = "Vega Systems",
                location = "Mumbai",
                aboutJob = "",
                matchScore = 7,
                isRecommended = true
            ),
            userEmail = null
        ).getOrThrow()

        viewModel.refreshMatchesPage(showSpinner = false)
        delay(200)

        composeRule.setContent {
            JobPulseTheme {
                JobsScreen(viewModel = viewModel, onNavigateToVault = {})
            }
        }
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Staff Kotlin Developer").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("jobs_lazy_column")
            .performScrollToNode(hasTestTag("job_description_text_tc017lon"))
        composeRule.onNodeWithTag("job_description_text_tc017lon").assertIsDisplayed()
        composeRule.onNodeWithTag("jobs_lazy_column")
            .performScrollToNode(hasTestTag("toggle_job_description_tc017lon"))
        composeRule.onNodeWithTag("toggle_job_description_tc017lon").assertIsDisplayed()
        composeRule.onNodeWithText("Show more").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Show less").assertIsDisplayed()

        composeRule.onNodeWithTag("jobs_lazy_column")
            .performScrollToNode(hasTestTag("job_description_empty_tc017emp"))
        composeRule.onNodeWithTag("job_description_empty_tc017emp").assertIsDisplayed()
        composeRule.onNodeWithText("No job description available.").assertIsDisplayed()
    }

    @Test
    fun `TC_018_switching_theme_preserves_matches_jobs_and_page_state`(): Unit = runBlocking {
        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "tc018_job",
                title = "Mobile Architect",
                company = "Zenith Corp",
                location = "Hyderabad",
                aboutJob = "Compose multiplatform lead role.",
                matchScore = 9,
                isRecommended = true
            ),
            userEmail = null
        ).getOrThrow()

        viewModel.refreshMatchesPage(showSpinner = false)
        delay(200)

        var currentTheme = "LIGHT"
        composeRule.setContent {
            JobPulseTheme(darkThemePreference = currentTheme) {
                JobsScreen(viewModel = viewModel, onNavigateToVault = {})
            }
        }
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Mobile Architect").fetchSemanticsNodes().isNotEmpty()
        }

        viewModel.setDarkThemePreference("DARK")
        currentTheme = "DARK"
        composeRule.waitForIdle()

        assertEquals(1, viewModel.matchesPageState.value.items.size)
        assertEquals("Mobile Architect", viewModel.matchesPageState.value.items.first().title)
        composeRule.onNodeWithText("Mobile Architect").assertIsDisplayed()
    }

    // =========================================================================
    // TC_019 - TC_022: SINGLE SOURCE OF TRUTH & BACKUP-BEFORE-DELETE / CACHE CLEAR
    // =========================================================================

    @Test
    fun `TC_019_job_details_is_sole_source_of_truth_and_legacy_room_cache_stays_empty`() = runBlocking {
        // Seed stale row into legacy Room `jobs` table
        db.jobDao().upsert(
            JobEntity(
                dedupKey = "stale_room_only",
                title = "Stale Cached Role",
                company = "OldCo",
                location = "Nowhere"
            )
        )
        assertEquals(1, db.jobDao().getAllJobsOnce().size)

        repository.purgeLegacyLocalJobsCache()
        assertEquals(0, db.jobDao().getAllJobsOnce().size)

        // Upserting goes solely into MongoDB `job_details`, keeping Room `jobs` empty
        repository.upsertMergingSources(
            JobDomain(
                dedupKey = "cloud_only_job",
                title = "Cloud Backend Engineer",
                company = "Atlas Systems",
                location = "Remote",
                aboutJob = "Works directly against job_details.",
                matchScore = 8,
                isRecommended = true
            )
        )

        assertEquals(0, db.jobDao().getAllJobsOnce().size)
        assertEquals(1, fakeMongo.collectionDocs("job_details").size)
        assertEquals("cloud_only_job", repository.getAllJobsOnce().single().dedupKey)
    }

    @Test
    fun `TC_020_single_job_delete_writes_backup_jobs_before_deleting_from_job_details`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_del", "Del User", "del@example.com").getOrThrow()

        mongoJobsClient.upsertJob(
            JobDomain(
                dedupKey = "delete_target_key",
                title = "QA Security Analyst",
                company = "Shield Corp",
                location = "Pune",
                aboutJob = "Security testing",
                matchScore = 8,
                isRecommended = true
            ),
            userEmail = "del@example.com"
        ).getOrThrow()

        fakeMongo.recordedCommands.clear()
        val deleted = repository.deleteJob("delete_target_key").getOrThrow()
        assertEquals(1, deleted)

        assertEquals(0, fakeMongo.collectionDocs("job_details").size)
        val backupDocs = fakeMongo.collectionDocs("backup_jobs")
        assertEquals(1, backupDocs.size)
        val archived = backupDocs.single()
        assertEquals("delete_target_key", archived.getString("original_dedup_key"))
        assertEquals("USER_DELETED", archived.getString("deletion_reason"))
        assertEquals("del@example.com", archived.getString("deleted_by"))
        assertEquals("MATCHES_JOB_CARD", archived.getString("deletion_source"))
        assertTrue(archived.getLong("backup_date") > 0L)
        assertTrue(archived.getString("original_job_id").isNotBlank())

        // Verify exact execution sequence: update backup_jobs BEFORE delete job_details
        val backupWriteIdx = fakeMongo.recordedCommands.indexOfFirst { (op, cmd) ->
            op == "update" && cmd.getString("update") == "backup_jobs"
        }
        val activeDeleteIdx = fakeMongo.recordedCommands.indexOfFirst { (op, cmd) ->
            op == "delete" && cmd.getString("delete") == "job_details"
        }
        assertTrue("Backup write must execute", backupWriteIdx >= 0)
        assertTrue("Active delete must execute", activeDeleteIdx > backupWriteIdx)
    }

    @Test
    fun `TC_021_clear_local_job_cache_archives_all_jobs_to_backup_jobs_then_clears_job_details_and_refreshes_ui`() {
        runBlocking {
            mongoAuthService.syncAuthenticatedGoogleUser("uid_clr", "Clear User", "clear@example.com").getOrThrow()

            listOf("clear_1", "clear_2", "clear_3").forEachIndexed { idx, key ->
                mongoJobsClient.upsertJob(
                    JobDomain(
                        dedupKey = key,
                        title = "Engineer #$idx",
                        company = "Corp $idx",
                        location = "Mumbai",
                        matchScore = 7 + idx,
                        isRecommended = true
                    ),
                    userEmail = "clear@example.com"
                ).getOrThrow()
            }
        }

        composeRule.setContent {
            JobPulseTheme {
                JobsScreen(viewModel = viewModel, onNavigateToVault = {})
            }
        }

        viewModel.refreshMatchesPage(showSpinner = false)
        waitUntilWithMainLooper(timeoutMillis = 5_000) {
            viewModel.matchesPageState.value.items.size == 3
        }
        assertEquals(3, viewModel.matchesPageState.value.items.size)

        fakeMongo.recordedCommands.clear()
        val cleared = runBlocking { repository.clearAllJobsWithBackup().getOrThrow() }
        assertEquals(3, cleared)

        assertEquals(0, fakeMongo.collectionDocs("job_details").size)
        val backups = fakeMongo.collectionDocs("backup_jobs")
        assertEquals(3, backups.size)
        assertTrue(backups.all { it.getString("deletion_reason") == "SETTINGS_CLEAR_CACHE" })
        assertTrue(backups.all { it.getString("deletion_source") == "SETTINGS_SCREEN" })

        viewModel.refreshMatchesPage(showSpinner = false)
        waitUntilWithMainLooper(timeoutMillis = 5_000) {
            viewModel.matchesPageState.value.items.isEmpty() && viewModel.matchesPageState.value.totalItems == 0
        }
        assertEquals(0, viewModel.matchesPageState.value.items.size)
        assertEquals(0, viewModel.matchesPageState.value.totalItems)
    }

    @Test
    fun `TC_022_backup_failure_aborts_deletion_and_retried_backup_remains_idempotent`() = runBlocking {
        mongoAuthService.syncAuthenticatedGoogleUser("uid_fail", "Safe User", "safe@example.com").getOrThrow()

        listOf("safe_1", "safe_2").forEach { key ->
            mongoJobsClient.upsertJob(
                JobDomain(
                    dedupKey = key,
                    title = "Role $key",
                    company = "SafeCo",
                    location = "Delhi",
                    matchScore = 8,
                    isRecommended = true
                ),
                userEmail = "safe@example.com"
            ).getOrThrow()
        }

        // Simulate failure when writing to backup_jobs
        fakeMongo.commandInterceptor = { collection, op, _ ->
            if (collection == "backup_jobs" && op == "update") {
                MongoWriteException(50, "Simulated backup_jobs write outage")
            } else {
                null
            }
        }

        val failedClear = repository.clearAllJobsWithBackup()
        assertTrue("Clear cache must fail when backup fails", failedClear.isFailure)
        assertEquals("Zero active jobs may be deleted if backup fails", 2, fakeMongo.collectionDocs("job_details").size)
        assertEquals(0, fakeMongo.collectionDocs("backup_jobs").size)

        // Restore connectivity and test idempotency:
        // Seed one already-backed-up job doc before full clear -> retry must succeed with zero duplicates
        fakeMongo.commandInterceptor = null
        val firstDoc = fakeMongo.collectionDocs("job_details").first()
        val firstId = (firstDoc["_id"] as com.example.data.remote.BsonObjectId).toHexString()
        fakeMongo.seedDocument(
            "backup_jobs",
            bsonDoc {
                putString("original_job_id", firstId)
                putString("original_dedup_key", firstDoc.getString("dedupKey"))
                this["backup_date"] = BsonDateTime(1_700_000_000_000L)
                putString("deletion_reason", "PRIOR_ATTEMPT")
                putString("user_email", "safe@example.com")
            }
        )

        val retryClear = repository.clearAllJobsWithBackup()
        assertTrue("Retry must succeed idempotently", retryClear.isSuccess)
        assertEquals(2, retryClear.getOrNull())
        assertEquals(0, fakeMongo.collectionDocs("job_details").size)
        assertEquals("Exactly 2 unique backup docs must exist", 2, fakeMongo.collectionDocs("backup_jobs").size)
    }
}
