package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CvProfileEntity
import com.example.data.local.JobPulseDatabase
import com.example.data.remote.BsonDateTime
import com.example.data.remote.MongoAuthService
import com.example.data.remote.MongoUsersConfig
import com.example.data.remote.bsonDoc
import com.example.data.security.CryptoSaltedHasher
import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.ui.screens.GoogleSignInScreen
import com.example.ui.theme.JobPulseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApiKeyAndCvFlowRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var fakeMongo: FakeMongoCommandExecutor
    private lateinit var mongoAuthService: MongoAuthService

    private val testConfig = MongoUsersConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        usersCollection = "user_details",
        apiKeyEncryptionSecret = "test-suite-32byte-aes-gcm-secret!"
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        secureVault = SecureVault(context)
        secureVault.clearAllApiKeys()
        secureVault.clearUserSession()
        fakeMongo = FakeMongoCommandExecutor()

        mongoAuthService = MongoAuthService(
            commandExecutor = fakeMongo,
            secureVault = secureVault,
            activeUserDao = db.activeUserDao(),
            configProvider = { testConfig }
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `api keys persist in user_details api_key_hash without salt across storage clear and google login`() = runBlocking {
        val signedIn = mongoAuthService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_avery_1",
            displayName = "Avery Quinn",
            email = "avery.quinn@example.com"
        ).getOrThrow()
        assertFalse(signedIn.initialApiSetupCompleted)

        val geminiKey = "AIzaSyTestGeminiSecret12345"
        val claudeKey = "sk-ant-TestClaudeSecret67890"

        mongoAuthService.saveUserApiKeyConfig(
            emailId = signedIn.emailId,
            provider = AiProvider.GEMINI,
            model = AiProvider.GEMINI.defaultModel,
            rawApiKey = geminiKey
        ).getOrThrow()
        val afterClaude = mongoAuthService.saveUserApiKeyConfig(
            emailId = signedIn.emailId,
            provider = AiProvider.CLAUDE,
            model = AiProvider.CLAUDE.defaultModel,
            rawApiKey = claudeKey
        ).getOrThrow()

        assertTrue(afterClaude.initialApiSetupCompleted)
        assertEquals(setOf(AiProvider.GEMINI, AiProvider.CLAUDE), secureVault.configuredProviders.value)

        // Verify user_details schema has encrypted api_key_hash and NO api_key_salt
        val storedDoc = fakeMongo.collectionDocs("user_details").single()
        assertFalse("user_details must not store api_key_salt", storedDoc.entries.containsKey("api_key_salt"))
        val rawHash = storedDoc.getString("api_key_hash")
        assertTrue(rawHash.startsWith("v1:"))
        assertFalse(rawHash.contains(geminiKey))
        assertFalse(rawHash.contains(claudeKey))

        // Simulate clearing local app storage (signOut + fresh vault & Room DB)
        mongoAuthService.signOut()
        secureVault.clearAllApiKeys()
        db.activeUserDao().clearActiveUser()
        assertEquals(emptySet<AiProvider>(), secureVault.configuredProviders.value)

        val freshVault = SecureVault(context)
        val freshService = MongoAuthService(
            commandExecutor = fakeMongo,
            secureVault = freshVault,
            activeUserDao = db.activeUserDao(),
            configProvider = { testConfig }
        )

        // Log back in with Google -> API keys MUST be hydrated from MongoDB api_key_hash
        val restored = freshService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_avery_1",
            displayName = "Avery Quinn",
            email = "avery.quinn@example.com"
        ).getOrThrow()
        assertTrue(restored.initialApiSetupCompleted)
        assertEquals(geminiKey, freshVault.getApiKey(AiProvider.GEMINI))
        assertEquals(claudeKey, freshVault.getApiKey(AiProvider.CLAUDE))
        assertEquals(setOf(AiProvider.GEMINI, AiProvider.CLAUDE), freshVault.configuredProviders.value)

        // Delete Gemini key -> only Claude remains in vault and DB
        freshService.deleteUserApiKeyConfig(restored.emailId, AiProvider.GEMINI).getOrThrow()
        assertEquals("", freshVault.getApiKey(AiProvider.GEMINI))
        assertEquals(claudeKey, freshVault.getApiKey(AiProvider.CLAUDE))
        assertEquals(setOf(AiProvider.CLAUDE), freshVault.configuredProviders.value)
    }

    @Test
    fun `legacy encrypted_api_keys and api_key_salt document migrates transparently to api_key_hash only`() = runBlocking {
        val email = "legacy.user@example.com"
        val legacyGeminiKey = "AIzaSyLegacyGeminiKey_777"
        val legacyMaterial = "jobpulse_ak_v1::${BuildConfig.APPLICATION_ID}::${testConfig.databaseName}::$email"
        val legacyCipher = CryptoSaltedHasher.encryptForSession(legacyGeminiKey, legacyMaterial)

        fakeMongo.seedDocument(
            "user_details",
            bsonDoc {
                putString("first_name", "Legacy")
                putString("last_name", "User")
                putString("user_name", "Legacy User")
                putString("email_id", email)
                putString("api_key_hash", "legacy-pbkdf2-hash")
                putString("api_key_salt", "legacy-salt-hex")
                putDocument("encrypted_api_keys", bsonDoc { putString("GEMINI", legacyCipher) })
                putBoolean("is_verified", true)
                this["created_at"] = BsonDateTime(1_700_000_000_000L)
                this["updated_at"] = BsonDateTime(1_700_000_000_000L)
            }
        )

        val migrated = mongoAuthService.syncAuthenticatedGoogleUser(
            firebaseUid = "uid_legacy",
            displayName = "Legacy User",
            email = email
        ).getOrThrow()

        assertTrue(migrated.initialApiSetupCompleted)
        assertEquals(legacyGeminiKey, secureVault.getApiKey(AiProvider.GEMINI))

        val upgradedDoc = fakeMongo.collectionDocs("user_details").single()
        assertFalse("api_key_salt must be unset after migration", upgradedDoc.entries.containsKey("api_key_salt"))
        assertFalse("encrypted_api_keys must be unset after migration", upgradedDoc.entries.containsKey("encrypted_api_keys"))
        assertTrue(upgradedDoc.getString("api_key_hash").startsWith("v1:"))
    }

    @Test
    fun `multiple resumes save independently, preserve Default resume, and Clear affects only target resume`() = runBlocking {
        val cvDao = db.cvProfileDao()

        val firstProfile = CvProfile(
            label = "QA Lead Resume",
            rawText = "QA Lead CV content",
            fullName = "Rohan K",
            isActive = true
        )
        val firstId = cvDao.upsert(
            CvProfileEntity.fromDomain(
                firstProfile.copy(cvHash = DedupHasher.computeContentHash(firstProfile.buildAugmentedCvText()))
            )
        )

        val secondProfile = CvProfile(
            label = "Backend Resume",
            rawText = "Backend CV content",
            fullName = "Rohan K",
            isActive = false
        )
        val secondId = cvDao.upsert(
            CvProfileEntity.fromDomain(
                secondProfile.copy(cvHash = DedupHasher.computeContentHash(secondProfile.buildAugmentedCvText()))
            )
        )

        val allAfterTwo = cvDao.getAllProfilesOnce()
        assertEquals(2, allAfterTwo.size)
        assertEquals(firstId, cvDao.getActiveProfileOnce()?.id)

        cvDao.upsert(
            CvProfileEntity.fromDomain(
                secondProfile.copy(
                    id = secondId,
                    headline = "Senior Backend Engineer",
                    cvHash = DedupHasher.computeContentHash(secondProfile.buildAugmentedCvText()),
                    isActive = false
                )
            )
        )
        assertEquals(firstId, cvDao.getActiveProfileOnce()?.id)

        cvDao.deleteById(secondId)
        val remaining = cvDao.getAllProfilesOnce()
        assertEquals(1, remaining.size)
        assertEquals(firstId, remaining.first().id)
        assertTrue(remaining.first().isActive)
    }

    @Test
    fun `google only auth screen renders Continue with Google and removes manual login, signup, and OTP`() {
        composeRule.setContent {
            JobPulseTheme {
                GoogleSignInScreen(allowAutoGoogleSignIn = false)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("continue_with_google_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("google_signin_title").assertIsDisplayed()
        composeRule.onNodeWithText("Create Account").assertDoesNotExist()
        composeRule.onNodeWithText("Send OTP").assertDoesNotExist()
        composeRule.onNodeWithText("Password").assertDoesNotExist()
    }
}
