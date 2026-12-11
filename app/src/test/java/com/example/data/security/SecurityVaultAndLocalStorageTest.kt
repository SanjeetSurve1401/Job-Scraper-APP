package com.example.data.security

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.ActiveUserEntity
import com.example.data.local.JobEntity
import com.example.data.local.JobPulseDatabase
import com.example.data.local.TokenLedgerEntity
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoWireConnection
import com.example.domain.model.AiProvider
import com.example.domain.model.AuthStatus
import com.example.domain.model.JobDomain
import com.example.domain.model.UserAccount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecurityVaultAndLocalStorageTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var vault: SecureVault
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = SecureVault(context)
        vault.clearAllApiKeys()
        vault.clearUserSession()
        vault.clearLinkedInSession()
        vault.clearGlassdoorSession()
        prefs = AppPreferences(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // =========================================================================
    // 1. CryptoSaltedHasher
    // =========================================================================

    @Test
    fun cryptoSaltedHasher_saltedHashUniquenessAndVerification() {
        val h1 = CryptoSaltedHasher.hashWithNewSalt("SuperSecret#2026")
        val h2 = CryptoSaltedHasher.hashWithNewSalt("SuperSecret#2026")

        assertNotEquals(h1.salt, h2.salt)
        assertNotEquals(h1.hash, h2.hash)
        assertEquals(32, h1.salt.length)
        assertEquals(64, h1.hash.length)

        assertTrue(CryptoSaltedHasher.verifySecret("SuperSecret#2026", h1.salt, h1.hash))
        assertTrue(CryptoSaltedHasher.verifySecret("SuperSecret#2026", h2.salt, h2.hash))
        assertFalse(CryptoSaltedHasher.verifySecret("WrongPassword", h1.salt, h1.hash))
        assertFalse(CryptoSaltedHasher.verifySecret("SuperSecret#2026", "", h1.hash))
        assertFalse(CryptoSaltedHasher.verifySecret("SuperSecret#2026", h1.salt, ""))
    }

    @Test
    fun cryptoSaltedHasher_otpRangeAndEncryptionSecretResolution() {
        repeat(20) {
            val otp = CryptoSaltedHasher.generateSixDigitOtp()
            assertEquals(6, otp.length)
            assertTrue(otp.toInt() in 100_000..999_999)
        }

        val fallback1 = CryptoSaltedHasher.resolveApiKeyEncryptionSecret(
            configuredSecret = "replace-with-32-byte-encryption-secret",
            applicationId = "com.example.app",
            mongoUri = "mongodb://localhost:27017"
        )
        assertTrue(fallback1.startsWith("jobpulse_env_cipher_v1::com.example.app::"))

        val custom = CryptoSaltedHasher.resolveApiKeyEncryptionSecret(
            configuredSecret = " \"my-production-secret-key\" ",
            applicationId = "com.example.app",
            mongoUri = "mongodb://localhost:27017"
        )
        assertEquals("my-production-secret-key", custom)
    }

    @Test
    fun cryptoSaltedHasher_apiKeysEncryptionRoundTripAndTamperDetection() {
        val secret = "unit-test-32-byte-encryption-key"
        val owner = "User@Example.COM"

        // Empty / blank keys return null
        assertNull(CryptoSaltedHasher.encryptApiKeysPayload(emptyMap(), secret, owner))
        assertNull(CryptoSaltedHasher.encryptApiKeysPayload(mapOf(AiProvider.GEMINI to "   "), secret, owner))

        // Blank encrypted string decodes to emptyMap
        assertEquals(emptyMap<AiProvider, String>(), CryptoSaltedHasher.decryptApiKeysPayload("  ", secret, owner))

        val payload = CryptoSaltedHasher.encryptApiKeysPayload(
            keys = mapOf(AiProvider.GEMINI to "AIzaSy-key-1", AiProvider.CLAUDE to "sk-ant-key-2"),
            encryptionSecret = secret,
            ownerEmail = owner
        )
        assertNotNull(payload)
        assertTrue(payload!!.startsWith("v1:"))

        // Case-insensitive owner email succeeds
        val decrypted = CryptoSaltedHasher.decryptApiKeysPayload(payload, secret, "user@example.com")
        assertEquals(mapOf(AiProvider.GEMINI to "AIzaSy-key-1", AiProvider.CLAUDE to "sk-ant-key-2"), decrypted)

        // Wrong secret, wrong owner, missing prefix, short buffer, tampered bit all return null
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(payload, "wrong-secret", owner))
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(payload, secret, "other@example.com"))
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(payload.removePrefix("v1:"), secret, owner))
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload("v1:" + MongoWireConnection.base64Encode(ByteArray(10)), secret, owner))

        val rawBytes = MongoWireConnection.base64Decode(payload.removePrefix("v1:"))
        rawBytes[rawBytes.lastIndex] = (rawBytes[rawBytes.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = "v1:" + MongoWireConnection.base64Encode(rawBytes)
        assertNull(CryptoSaltedHasher.decryptApiKeysPayload(tampered, secret, owner))
    }

    @Test
    fun cryptoSaltedHasher_sessionEncryptionAndInputValidators() {
        val encrypted = CryptoSaltedHasher.encryptForSession("session-payload-value", "key-mat-1")
        assertEquals("session-payload-value", CryptoSaltedHasher.decryptFromSession(encrypted, "key-mat-1"))
        assertNull(CryptoSaltedHasher.decryptFromSession(encrypted, "wrong-key"))
        assertNull(CryptoSaltedHasher.decryptFromSession(MongoWireConnection.base64Encode(ByteArray(5)), "key-mat-1"))

        assertTrue(CryptoSaltedHasher.isValidEmail("qa.lead+1@company.co.in"))
        assertFalse(CryptoSaltedHasher.isValidEmail("missing-domain@"))
        assertEquals("qa@company.com", CryptoSaltedHasher.normalizeEmail("  QA@Company.COM "))
        assertEquals("+919876543210", CryptoSaltedHasher.normalizePhone("91", "98765-43210"))
        assertEquals("+15551234567", CryptoSaltedHasher.normalizePhone("+1", "(555) 123-4567"))
        assertTrue(CryptoSaltedHasher.isValidPhoneDigits("98765-43210"))
        assertFalse(CryptoSaltedHasher.isValidPhoneDigits("12345"))

        assertEquals(PasswordStrengthLevel.WEAK, CryptoSaltedHasher.evaluatePasswordStrength("Ab1!"))
        assertEquals(PasswordStrengthLevel.FAIR, CryptoSaltedHasher.evaluatePasswordStrength("Abcdefg1"))
        assertEquals(PasswordStrengthLevel.STRONG, CryptoSaltedHasher.evaluatePasswordStrength("Abcdefg1!"))
        assertEquals(PasswordStrengthLevel.VERY_STRONG, CryptoSaltedHasher.evaluatePasswordStrength("Abcdefghijk1!"))

        assertNotNull(CryptoSaltedHasher.validatePasswordRules("Short1"))
        assertNotNull(CryptoSaltedHasher.validatePasswordRules("lowercase1"))
        assertNotNull(CryptoSaltedHasher.validatePasswordRules("UPPERCASE1"))
        assertNotNull(CryptoSaltedHasher.validatePasswordRules("NoDigitsHere"))
        assertNull(CryptoSaltedHasher.validatePasswordRules("ValidPass1"))
    }

    // =========================================================================
    // 2. SecureVault
    // =========================================================================

    @Test
    fun secureVault_apiKeyLifecycleAndConfiguredProvidersFlow() {
        assertEquals("", vault.getApiKey(AiProvider.GEMINI))
        assertFalse(vault.hasApiKey(AiProvider.GEMINI))
        assertTrue(vault.configuredProviders.value.isEmpty())

        vault.setApiKey(AiProvider.GEMINI, "  AIza-first  ")
        assertEquals("AIza-first", vault.getApiKey(AiProvider.GEMINI))
        assertTrue(vault.hasApiKey(AiProvider.GEMINI))
        assertEquals(setOf(AiProvider.GEMINI), vault.configuredProviders.value)

        // Overwrite & blank removal
        vault.setApiKey(AiProvider.GEMINI, "AIza-second")
        assertEquals("AIza-second", vault.getApiKey(AiProvider.GEMINI))
        vault.setApiKey(AiProvider.CLAUDE, "sk-ant-1")
        assertEquals(setOf(AiProvider.GEMINI, AiProvider.CLAUDE), vault.configuredProviders.value)

        vault.removeApiKey(AiProvider.GEMINI)
        assertEquals("", vault.getApiKey(AiProvider.GEMINI))
        assertEquals(setOf(AiProvider.CLAUDE), vault.configuredProviders.value)

        vault.replaceAllApiKeys(mapOf(AiProvider.GEMINI to "AIza-replaced", AiProvider.CLAUDE to "   "))
        assertEquals(setOf(AiProvider.GEMINI), vault.configuredProviders.value)
        assertEquals("AIza-replaced", vault.getApiKey(AiProvider.GEMINI))
        assertEquals("", vault.getApiKey(AiProvider.CLAUDE))

        vault.clearAllApiKeys()
        assertTrue(vault.configuredProviders.value.isEmpty())
    }

    @Test
    fun secureVault_userSessionJobBoardSessionsAndLocalFallbackUsers() {
        val account = UserAccount(
            id = "u-101",
            firstName = "Meera",
            lastName = "Nair",
            userName = "Meera Nair",
            emailId = "meera@example.com",
            isVerified = true,
            hasApiKeyHash = true,
            initialApiSetupCompleted = true,
            preferredProvider = "CLAUDE",
            preferredModel = "claude-sonnet-4-20250514",
            isMongoBacked = true
        )
        vault.saveUserSession(account)
        assertEquals(account, vault.userSession.value)

        // New instance reads persisted session
        val reloaded = SecureVault(context)
        assertEquals("meera@example.com", reloaded.userSession.value?.emailId)
        assertEquals("CLAUDE", reloaded.userSession.value?.preferredProvider)

        vault.clearUserSession()
        assertNull(vault.userSession.value)

        // Job board sessions
        vault.saveLinkedInSession("", "DesktopUA", AuthStatus.CONNECTED)
        assertEquals(AuthStatus.GUEST_ONLY, vault.linkedInSession.value.status)

        vault.saveLinkedInSession("li_at=valid", "DesktopUA", AuthStatus.CONNECTED)
        assertEquals(AuthStatus.CONNECTED, vault.linkedInSession.value.status)
        vault.markLinkedInExpired()
        assertEquals(AuthStatus.EXPIRED, vault.linkedInSession.value.status)
        vault.clearLinkedInSession()
        assertEquals(AuthStatus.GUEST_ONLY, vault.linkedInSession.value.status)
        assertEquals("", vault.linkedInSession.value.cookies)

        vault.saveGlassdoorSession("gd=1", "DesktopUA", AuthStatus.CONNECTED)
        vault.markGlassdoorExpired()
        assertEquals(AuthStatus.EXPIRED, vault.glassdoorSession.value.status)
        vault.clearGlassdoorSession()
        assertEquals(AuthStatus.GUEST_ONLY, vault.glassdoorSession.value.status)

        // Local fallback user store (case-insensitive upsert + update)
        vault.saveLocalFallbackUser(account, apiKeyHash = "v1:abc", preferredProvider = "GEMINI", preferredModel = "gemini-3-flash-preview")
        val found = vault.findLocalFallbackUser("MEERA@EXAMPLE.COM")
        assertNotNull(found)
        assertEquals("v1:abc", found?.apiKeyHash)

        vault.updateLocalFallbackApiKeys("meera@example.com", "v1:updated", preferredProvider = "CLAUDE", initialApiSetupCompleted = true)
        val updated = vault.findLocalFallbackUser("meera@example.com")
        assertEquals("v1:updated", updated?.apiKeyHash)
        assertEquals("CLAUDE", updated?.preferredProvider)

        // Updating non-existent user creates record
        vault.updateLocalFallbackApiKeys("newuser@example.com", "v1:new", initialApiSetupCompleted = true)
        assertEquals("v1:new", vault.findLocalFallbackUser("newuser@example.com")?.apiKeyHash)
    }

    // =========================================================================
    // 3. AppPreferences
    // =========================================================================

    @Test
    fun appPreferences_defaultsPersistenceClampingAndRetiredModelMigration() = runTest {
        prefs.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
        prefs.setMaxBudgetUsd(2.00)
        prefs.setStrictQaIsolation(true)
        prefs.setDarkThemePreference("SYSTEM")
        prefs.setCustomCityAliases(emptyMap())
        prefs.saveSearchDefaults("Software QA Engineer", "Pune", "", 15)

        val initial = prefs.getSettingsOnce()
        assertEquals(AiProvider.GEMINI, initial.provider)
        assertEquals(2.00, initial.maxBudgetUsd, 0.001)
        assertTrue(initial.strictQaIsolation)
        assertEquals(15, initial.defaultLimit)

        // Clamping checks
        prefs.setMaxBudgetUsd(0.01)
        assertEquals(0.10, prefs.getSettingsOnce().maxBudgetUsd, 0.001)
        prefs.setMaxBudgetUsd(999.0)
        assertEquals(50.0, prefs.getSettingsOnce().maxBudgetUsd, 0.001)

        prefs.saveSearchDefaults("SDET", "Bengaluru", "4 years", 100)
        val clampedHigh = prefs.getSettingsOnce()
        assertEquals(25, clampedHigh.defaultLimit)
        assertEquals("SDET", clampedHigh.defaultRole)
        assertEquals("4 years", clampedHigh.defaultExperience)

        prefs.saveSearchDefaults("SDET", "Bengaluru", "", 0)
        assertEquals(1, prefs.getSettingsOnce().defaultLimit)

        // Custom city aliases normalized to lowercase
        prefs.setCustomCityAliases(mapOf(" Pune " to listOf("PCMC", " Hinjawadi ")))
        assertEquals(listOf("pcmc", "hinjawadi"), prefs.getSettingsOnce().customCityAliases["pune"])

        // Dark theme & session budget reset
        prefs.setDarkThemePreference("DARK")
        prefs.setStrictQaIsolation(false)
        prefs.markSessionBudgetReset(123456789L)
        val afterUpdates = prefs.getSettingsOnce()
        assertEquals("DARK", afterUpdates.darkThemePreference)
        assertFalse(afterUpdates.strictQaIsolation)
        assertEquals(123456789L, afterUpdates.sessionResetTimestamp)

        // Retired Gemini models migrate automatically to AiProvider.GEMINI.defaultModel
        for (retired in listOf("gemini-2.0-flash", "gemini-2.5-flash", "models/gemini-1.5-pro")) {
            prefs.setProviderAndModel(AiProvider.GEMINI, retired)
            assertEquals(AiProvider.GEMINI.defaultModel, prefs.getSettingsOnce().selectedModel)
        }

        // Modern Gemini model with models/ prefix strips prefix cleanly
        prefs.setProviderAndModel(AiProvider.GEMINI, "models/gemini-3.5-flash-lite")
        assertEquals("gemini-3.5-flash-lite", prefs.getSettingsOnce().selectedModel)
    }

    // =========================================================================
    // 4. Room: ActiveUserDao, JobEntity, JobDao, TokenLedgerDao
    // =========================================================================

    @Test
    fun activeUserDao_singletonSlotEnforcementAndVerifiedFilter() = runTest {
        val dao = db.activeUserDao()
        assertNull(dao.getActiveUser())
        assertNull(dao.observeActiveUser().first())

        // Unverified user must be hidden by getActiveUser / observeActiveUser
        val unverified = ActiveUserEntity.fromDomain(
            UserAccount(id = "u1", userName = "Pending", emailId = "p@test.com", isVerified = false)
        )
        dao.upsertActiveUser(unverified)
        assertNull(dao.getActiveUser())
        assertNull(dao.observeActiveUser().first())

        // Verified user overwrites singleton slot
        val verified = ActiveUserEntity.fromDomain(
            UserAccount(id = "u2", userName = "Verified User", emailId = "v@test.com", isVerified = true, hasApiKeyHash = true)
        )
        dao.upsertActiveUser(verified)
        val loaded = dao.getActiveUser()?.toDomain()
        assertNotNull(loaded)
        assertEquals("v@test.com", loaded?.emailId)
        assertTrue(loaded?.hasApiKeyHash == true)

        dao.clearActiveUser()
        assertNull(dao.getActiveUser())
    }

    @Test
    fun jobEntityAndJobDao_roundTripCategoriesSearchPaginationAndUpdates() = runTest {
        val domain = JobDomain(
            dedupKey = "k_rec_1",
            title = "Senior Kotlin SDET",
            company = "Acme",
            location = "Pune",
            aboutJob = "Playwright and Kotlin automation",
            sources = listOf("LinkedIn", "LinkedIn", "Glassdoor"),
            matchScore = 9,
            matchExplanation = "Excellent Kotlin fit",
            isRecommended = true,
            atsScore = 92,
            tailoredDirPath = "/tmp/bundle_1",
            inputTokens = 100,
            outputTokens = 50,
            costUsd = 0.01,
            updatedAt = 3000L
        )
        val roundTripped = JobEntity.fromDomain(domain).toDomain()
        assertEquals(listOf("LinkedIn", "Glassdoor"), roundTripped.sources)
        assertEquals(92, roundTripped.atsScore)

        val jobDao = db.jobDao()
        jobDao.upsertAll(
            listOf(
                JobEntity.fromDomain(domain),
                JobEntity(
                    dedupKey = "k_non_1",
                    title = "Frontend Designer",
                    company = "Pixel Co",
                    location = "Mumbai",
                    aboutJob = "Figma and CSS",
                    matchScore = 3,
                    matchExplanation = "Design heavy",
                    isRecommended = false,
                    updatedAt = 2000L
                ),
                JobEntity(
                    dedupKey = "k_unscored",
                    title = "Backend QA",
                    company = "Orbit",
                    location = "Pune",
                    aboutJob = "API testing with Postman",
                    matchScore = null,
                    isRecommended = false,
                    updatedAt = 4000L
                )
            )
        )

        assertEquals(3, jobDao.getTotalJobCount())
        assertEquals(3, jobDao.countAllMatching(""))
        assertEquals(1, jobDao.countRecommendedMatching(""))
        assertEquals(1, jobDao.countTailoredMatching(""))
        assertEquals(1, jobDao.countNonAlignedMatching(""))

        // Ordering: matchScore DESC (9, 3, null->-1)
        val page1 = jobDao.queryAllPaged("", limit = 2, offset = 0)
        assertEquals(listOf("k_rec_1", "k_non_1"), page1.map { it.dedupKey })
        val page2 = jobDao.queryAllPaged("", limit = 2, offset = 2)
        assertEquals(listOf("k_unscored"), page2.map { it.dedupKey })

        // Search across description & explanation
        assertEquals(listOf("k_unscored"), jobDao.queryAllPaged("postman", 10, 0).map { it.dedupKey })
        assertEquals(listOf("k_non_1"), jobDao.queryNonAlignedPaged("design", 10, 0).map { it.dedupKey })
        assertEquals(listOf("k_rec_1"), jobDao.queryTailoredPaged("kotlin", 10, 0).map { it.dedupKey })

        // Update description and tailored token accumulation
        jobDao.updateJobDescription("k_unscored", "Updated JD with GraphQL", updatedAt = 5000L)
        assertEquals("Updated JD with GraphQL", jobDao.getByDedupKey("k_unscored")?.aboutJob)

        jobDao.updateTailoredInfo("k_rec_1", "/tmp/bundle_2", 96, addIn = 200, addOut = 80, addCost = 0.02, updatedAt = 6000L)
        val updatedRec = jobDao.getByDedupKey("k_rec_1")!!
        assertEquals("/tmp/bundle_2", updatedRec.tailoredDirPath)
        assertEquals(96, updatedRec.atsScore)
        assertEquals(300, updatedRec.inputTokens)
        assertEquals(130, updatedRec.outputTokens)
        assertEquals(0.03, updatedRec.costUsd, 0.0001)

        // Delete single and clearAll
        jobDao.deleteByDedupKey("k_non_1")
        assertNull(jobDao.getByDedupKey("k_non_1"))
        assertEquals(2, jobDao.getTotalJobCount())

        jobDao.clearAll()
        assertEquals(0, jobDao.getTotalJobCount())
    }

    @Test
    fun tokenLedgerDao_timeWindowFilteringAndReset() = runTest {
        val ledger = db.tokenLedgerDao()
        ledger.insert(TokenLedgerEntity(jobDedupKey = "j1", provider = "GEMINI", model = "m1", operation = "op", inputTokens = 100, outputTokens = 20, costUsd = 0.05, timestamp = 1000L))
        ledger.insert(TokenLedgerEntity(jobDedupKey = "j2", provider = "CLAUDE", model = "m2", operation = "op", inputTokens = 400, outputTokens = 80, costUsd = 0.15, timestamp = 5000L))

        assertEquals(500, ledger.observeInputTokensSince(0L).first())
        assertEquals(100, ledger.observeOutputTokensSince(0L).first())
        assertEquals(0.20, ledger.observeCostSince(0L).first(), 0.0001)

        assertEquals(400, ledger.observeInputTokensSince(3000L).first())
        assertEquals(80, ledger.observeOutputTokensSince(3000L).first())
        assertEquals(0.15, ledger.getCostSinceOnce(3000L), 0.0001)

        ledger.resetLedger()
        assertEquals(0.0, ledger.getCostSinceOnce(0L), 0.0001)
    }
}
