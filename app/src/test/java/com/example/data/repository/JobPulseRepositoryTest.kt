package com.example.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.FakeMongoCommandExecutor
import com.example.R
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobPulseDatabase
import com.example.data.local.TokenLedgerEntity
import com.example.data.prefs.AppPreferences
import com.example.data.remote.JobCategoryFilter
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoJobsConfig
import com.example.data.remote.MongoWriteException
import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class JobPulseRepositoryTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var appPreferences: AppPreferences
    private lateinit var fakeMongo: FakeMongoCommandExecutor
    private lateinit var firestoreUserRepo: FirestoreUserRepository

    private val enabledMongoConfig = MongoJobsConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        jobsCollection = "job_details",
        backupCollection = "backup_jobs"
    )

    private val disabledMongoConfig = MongoJobsConfig(
        mongoUri = "",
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
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        secureVault = SecureVault(context)
        secureVault.clearAllApiKeys()
        secureVault.clearUserSession()
        appPreferences = AppPreferences(context)
        fakeMongo = FakeMongoCommandExecutor()
        val firebaseAuth = FirebaseAuth.getInstance()
        val dbId = context.getString(R.string.firestore_database_id)
        val firestore = FirebaseFirestore.getInstance(dbId)
        firestoreUserRepo = FirestoreUserRepository(firestore, firebaseAuth)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun buildRepository(
        mongoConfig: MongoJobsConfig,
        okHttpClient: OkHttpClient = OkHttpClient()
    ): JobPulseRepository {
        val mongoClient = MongoAtlasSyncClient(
            commandExecutor = fakeMongo,
            configProvider = { mongoConfig }
        )
        val llmClient = UnifiedLlmClient(okHttpClient, secureVault, appPreferences, db.tokenLedgerDao())
        return JobPulseRepository(
            jobDao = db.jobDao(),
            cvProfileDao = db.cvProfileDao(),
            tokenLedgerDao = db.tokenLedgerDao(),
            llmClient = llmClient,
            documentGenerator = DocumentGenerator(context),
            mongoAtlasSyncClient = mongoClient,
            firestoreUserRepository = firestoreUserRepo,
            appPreferences = appPreferences,
            secureVault = secureVault,
            okHttpClient = okHttpClient
        )
    }

    @Test
    fun `local transient mode coordinates upsert merging, description update, pagination filters, delete, and allJobs Flow`() = runBlocking {
        val repo = buildRepository(disabledMongoConfig)
        assertFalse(repo.isMongoCloudPrimary())

        val initial = JobDomain(
            dedupKey = "local_job_1",
            title = "Senior Android Engineer",
            company = "PulseApps",
            location = "Pune",
            salary = "20L",
            aboutJob = "Short JD",
            sources = listOf("LinkedIn"),
            matchScore = 8,
            isRecommended = true,
            inputTokens = 100,
            outputTokens = 50,
            costUsd = 0.01
        )
        repo.upsertMergingSources(initial)

        // Merge same dedupKey with second source, longer JD, and additional tokens
        val merged = repo.upsertMergingSources(
            JobDomain(
                dedupKey = "local_job_1",
                title = "Senior Android Engineer",
                company = "PulseApps",
                location = "Pune",
                aboutJob = "Much longer Android Jetpack Compose and Kotlin Coroutines JD.",
                sources = listOf("Glassdoor", "LinkedIn"),
                atsScore = 89,
                tailoredDirPath = "/tmp/kit1",
                inputTokens = 200,
                outputTokens = 80,
                costUsd = 0.02
            )
        )

        assertEquals(listOf("LinkedIn", "Glassdoor"), merged.sources)
        assertEquals("20L", merged.salary)
        assertTrue(merged.aboutJob.contains("Jetpack Compose"))
        assertEquals(8, merged.matchScore)
        assertTrue(merged.isRecommended)
        assertEquals(89, merged.atsScore)
        assertEquals(300, merged.inputTokens)
        assertEquals(130, merged.outputTokens)
        assertEquals(0.03, merged.costUsd, 0.0001)

        // Insert a non-aligned job
        repo.upsertMergingSources(
            JobDomain(
                dedupKey = "local_job_2",
                title = "Sales Associate",
                company = "RetailCo",
                location = "Mumbai",
                matchScore = 3,
                isRecommended = false
            )
        )

        // Verify allJobs Flow emits both items
        assertEquals(2, repo.allJobs.first().size)

        // Verify description patch ignores blank and updates valid text
        repo.updateJobDescription("local_job_1", "   ")
        assertTrue(repo.getJobByDedupKey("local_job_1")!!.aboutJob.contains("Jetpack Compose"))
        repo.updateJobDescription("local_job_1", "Updated detailed JD for Android platform role.")
        assertEquals("Updated detailed JD for Android platform role.", repo.getJobByDedupKey("local_job_1")!!.aboutJob)

        // Verify category filters & search pagination
        val allPage = repo.queryPaginatedJobs(JobCategoryFilter.ALL, "", page = 1, pageSize = 1).getOrThrow()
        assertFalse(allPage.isMongoSource)
        assertEquals(2, allPage.totalItems)
        assertEquals(2, allPage.totalPages)
        assertEquals(1, allPage.items.size)
        assertEquals("local_job_1", allPage.items.single().dedupKey) // Higher matchScore sorted first
        assertEquals(2, allPage.counts.all)
        assertEquals(1, allPage.counts.recommended)
        assertEquals(1, allPage.counts.tailored)
        assertEquals(1, allPage.counts.nonAligned)

        val nonAlignedPage = repo.queryPaginatedJobs(JobCategoryFilter.NON_ALIGNED, "RetailCo", page = 99, pageSize = 10).getOrThrow()
        assertEquals(1, nonAlignedPage.page) // Page clamped to valid totalPages
        assertEquals("local_job_2", nonAlignedPage.items.single().dedupKey)

        // Delete existing vs non-existent key
        assertEquals(1, repo.deleteJob("local_job_2").getOrThrow())
        assertEquals(0, repo.deleteJob("does_not_exist").getOrThrow())
        assertEquals(1, repo.allJobs.first().size)

        assertEquals(1, repo.clearAllJobsWithBackup().getOrThrow())
        assertTrue(repo.allJobs.first().isEmpty())
    }

    @Test
    fun `mongo cloud primary propagates write and query failures and preserves data when backup fails`() = runBlocking {
        val repo = buildRepository(enabledMongoConfig)
        assertTrue(repo.isMongoCloudPrimary())

        val seeded = repo.upsertMergingSources(
            JobDomain(
                dedupKey = "cloud_job_1",
                title = "Kotlin Engineer",
                company = "AtlasCorp",
                location = "Bengaluru",
                aboutJob = "Original cloud JD",
                matchScore = 9,
                isRecommended = true
            )
        )
        assertEquals("cloud_job_1", seeded.dedupKey)

        // Simulate remote Mongo outage on update/find/backup
        fakeMongo.commandInterceptor = { collection, op, _ ->
            when {
                collection == "job_details" && op == "update" -> MongoWriteException(91, "Primary stepped down")
                collection == "job_details" && op == "find" -> IOException("Atlas socket timeout")
                collection == "backup_jobs" && op == "update" -> MongoWriteException(50, "Backup unavailable")
                else -> null
            }
        }

        // Write failure propagates exception
        val writeFailure = runCatching {
            repo.upsertMergingSources(
                JobDomain(dedupKey = "cloud_job_2", title = "Fail", company = "Co", location = "Pune")
            )
        }
        assertTrue(writeFailure.isFailure)

        // Paginated query failure propagates Result.failure
        val pageFailure = repo.queryPaginatedJobs(JobCategoryFilter.ALL, "", page = 1)
        assertTrue(pageFailure.isFailure)

        // Read helpers fall back cleanly to local transient buffer without throwing
        assertTrue(repo.getAllJobsOnce().isEmpty())
        assertNull(repo.getJobByDedupKey("cloud_job_1"))
        assertTrue(repo.getCachedDedupKeysForCv(listOf("hash1")).isEmpty())

        // Restore job_details read while keeping backup_jobs failing -> deleteJob must fail and preserve job_details!
        fakeMongo.commandInterceptor = { collection, op, _ ->
            if (collection == "backup_jobs" && op == "update") MongoWriteException(50, "Backup unavailable") else null
        }
        val deleteResult = repo.deleteJob("cloud_job_1")
        assertTrue(deleteResult.isFailure)
        assertEquals("Active cloud job must not be deleted if backup fails", 1, fakeMongo.collectionDocs("job_details").size)
    }

    @Test
    fun `Room CV profile CRUD manages active flags, auto-promotes on delete, and syncCvProfilesFromCloud prunes stale profiles`() = runBlocking {
        val repo = buildRepository(disabledMongoConfig)

        val cv1 = repo.saveCvProfile(
            CvProfile(label = "CV One", rawText = "Kotlin Android Compose"),
            makeActive = true
        )
        val cv2 = repo.saveCvProfile(
            CvProfile(label = "CV Two", rawText = "Java Selenium QA"),
            makeActive = false
        )

        assertEquals(2, repo.allCvProfiles.first().size)
        assertEquals(cv1.id, repo.activeCvProfile.first()?.id)
        assertEquals(DedupHasher.computeContentHash(cv1.buildAugmentedCvText()), cv1.cvHash)

        // Switch active profile to cv2
        repo.setActiveCvProfile(cv2.id)
        assertEquals(cv2.id, repo.getActiveCvOnce()?.id)

        // Deleting active profile cv2 automatically promotes cv1 to active
        repo.deleteCvProfile(cv2.id)
        val remaining = repo.allCvProfiles.first()
        assertEquals(1, remaining.size)
        assertEquals(cv1.id, repo.getActiveCvOnce()?.id)

        // Cloud sync upserts new cloud profile and prunes stale local cv1 not present in cloud snapshot
        val cloudCv = CvProfile(
            label = "Cloud Synced CV",
            rawText = "Staff Platform Engineer Kotlin Go",
            isActive = true
        )
        repo.syncCvProfilesFromCloud(listOf(cloudCv))
        val synced = repo.allCvProfiles.first()
        assertEquals(1, synced.size)
        assertEquals("Cloud Synced CV", synced.single().label)
        assertTrue(synced.single().cvHash.isNotBlank())

        // Sign-out local cache wipe clears CV profiles and transient jobs
        repo.clearUserSessionLocalCache()
        assertTrue(repo.allCvProfiles.first().isEmpty())
    }

    @Test
    fun `sessionTokenUsage Flow aggregates Room token ledger entries and resets on resetSessionSpend`() = runBlocking {
        val repo = buildRepository(disabledMongoConfig)
        val now = System.currentTimeMillis()
        appPreferences.markSessionBudgetReset(now - 5_000L)

        db.tokenLedgerDao().insert(
            TokenLedgerEntity(
                jobDedupKey = "j1",
                provider = "GEMINI",
                model = "gemini-3.8-flash",
                operation = "match_score",
                inputTokens = 400,
                outputTokens = 100,
                costUsd = 0.0025,
                timestamp = now - 1_000L
            )
        )
        db.tokenLedgerDao().insert(
            TokenLedgerEntity(
                jobDedupKey = "j2",
                provider = "GEMINI",
                model = "gemini-3.8-flash",
                operation = "tailor_cv",
                inputTokens = 600,
                outputTokens = 250,
                costUsd = 0.0050,
                timestamp = now - 500L
            )
        )

        val beforeReset = repo.sessionTokenUsage.first { it.totalTokens > 0 }
        assertEquals(1000, beforeReset.inputTokens)
        assertEquals(350, beforeReset.outputTokens)
        assertEquals(0.0075, beforeReset.costUsd, 0.00001)

        // Advance reset timestamp past existing entries
        appPreferences.markSessionBudgetReset(now + 10_000L)
        val afterReset = repo.sessionTokenUsage.first { it.totalTokens == 0 }
        assertEquals(0, afterReset.inputTokens)
        assertEquals(0, afterReset.outputTokens)
        assertEquals(0.0, afterReset.costUsd, 0.00001)
    }

    @Test
    fun `fetchJsonFromUrl validates protocol scheme, returns payload on 200, and throws on HTTP error`() = runBlocking {
        val interceptor = Interceptor { chain ->
            val url = chain.request().url.toString()
            if (url.contains("/ok")) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"jobs":[]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body("Internal error".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
        }
        val repo = buildRepository(disabledMongoConfig, OkHttpClient.Builder().addInterceptor(interceptor).build())

        assertEquals("""{"jobs":[]}""", repo.fetchJsonFromUrl("https://example.com/ok"))

        val badScheme = runCatching { repo.fetchJsonFromUrl("ftp://example.com/jobs.json") }
        assertTrue(badScheme.isFailure)
        assertTrue(badScheme.exceptionOrNull() is IllegalArgumentException)

        val httpError = runCatching { repo.fetchJsonFromUrl("https://example.com/fail") }
        assertTrue(httpError.isFailure)
        assertTrue(httpError.exceptionOrNull() is IllegalStateException)
    }
}
