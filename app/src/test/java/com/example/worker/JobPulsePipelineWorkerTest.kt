package com.example.worker

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.example.FakeMongoCommandExecutor
import com.example.R
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobPulseDatabase
import com.example.data.local.TokenLedgerEntity
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoJobsConfig
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.pipeline.PipelineOrchestrator
import com.google.common.util.concurrent.ListenableFuture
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dagger.hilt.internal.GeneratedComponent
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class JobPulseWorkerTestApplication : Application(), GeneratedComponent, JobPulsePipelineWorker.WorkerEntryPoint {
    override fun pipelineOrchestrator(): PipelineOrchestrator =
        checkNotNull(testOrchestrator) { "testOrchestrator was not initialized for JobPulsePipelineWorkerTest" }

    companion object {
        @Volatile
        var testOrchestrator: PipelineOrchestrator? = null
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = JobPulseWorkerTestApplication::class)
class JobPulsePipelineWorkerTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var appPreferences: AppPreferences
    private lateinit var fakeMongo: FakeMongoCommandExecutor
    private lateinit var mongoJobsClient: MongoAtlasSyncClient
    private lateinit var firestoreUserRepo: FirestoreUserRepository

    private val jobsConfig = MongoJobsConfig(
        mongoUri = "mongodb://localhost:27017/Scraper",
        databaseName = "Scraper",
        jobsCollection = "job_details",
        backupCollection = "backup_jobs"
    )

    private val sampleCv = CvProfile(
        label = "QA Worker CV",
        fullName = "Devika Rao",
        email = "devika@example.com",
        location = "Pune",
        headline = "Software QA Engineer",
        rawText = "Software QA Engineer skilled in Java, Selenium, Postman, TestNG, API Testing, JIRA, Git.",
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
        secureVault.clearLinkedInSession()
        secureVault.clearGlassdoorSession()
        appPreferences = AppPreferences(context)
        runBlocking {
            appPreferences.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
            appPreferences.setMaxBudgetUsd(1.0)
            appPreferences.markSessionBudgetReset(0L)
        }
        fakeMongo = FakeMongoCommandExecutor()
        mongoJobsClient = MongoAtlasSyncClient(
            commandExecutor = fakeMongo,
            configProvider = { jobsConfig }
        )
        val firebaseAuth = FirebaseAuth.getInstance()
        val dbId = context.getString(R.string.firestore_database_id)
        val firestore = FirebaseFirestore.getInstance(dbId)
        firestoreUserRepo = FirestoreUserRepository(firestore, firebaseAuth)
    }

    @After
    fun tearDown() {
        JobPulseWorkerTestApplication.testOrchestrator = null
        db.close()
    }

    private fun installOrchestrator(
        scraperInterceptor: Interceptor = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("<html><body></body></html>".toResponseBody("text/html".toMediaType()))
                .build()
        },
        llmInterceptor: Interceptor = Interceptor { chain ->
            val envelope = JSONObject().apply {
                put(
                    "candidates",
                    JSONArray().put(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", """{"score":8,"explanation":"Strong match."}"""))
                            )
                        )
                    )
                )
            }.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(envelope.toResponseBody("application/json".toMediaType()))
                .build()
        }
    ): JobPulseRepository {
        val scraperHttp = OkHttpClient.Builder().addInterceptor(scraperInterceptor).build()
        val llmHttp = OkHttpClient.Builder().addInterceptor(llmInterceptor).build()
        val llmClient = UnifiedLlmClient(llmHttp, secureVault, appPreferences, db.tokenLedgerDao())
        val repository = JobPulseRepository(
            jobDao = db.jobDao(),
            cvProfileDao = db.cvProfileDao(),
            tokenLedgerDao = db.tokenLedgerDao(),
            llmClient = llmClient,
            documentGenerator = DocumentGenerator(context),
            mongoAtlasSyncClient = mongoJobsClient,
            firestoreUserRepository = firestoreUserRepo,
            appPreferences = appPreferences,
            secureVault = secureVault,
            okHttpClient = llmHttp
        )
        JobPulseWorkerTestApplication.testOrchestrator = PipelineOrchestrator(
            appContext = context,
            linkedInScraper = LinkedInScraper(scraperHttp, secureVault),
            glassdoorScraper = GlassdoorScraper(scraperHttp, secureVault),
            llmClient = llmClient,
            repository = repository,
            appPreferences = appPreferences
        )
        return repository
    }

    private fun completedVoidFuture(): ListenableFuture<Void> = object : ListenableFuture<Void> {
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): Void? = null
        override fun get(timeout: Long, unit: TimeUnit): Void? = null
    }

    @SuppressLint("RestrictedApi")
    private fun createWorker(
        inputData: Data,
        recordedProgress: MutableList<Data> = mutableListOf()
    ): JobPulsePipelineWorker {
        val directExecutor = Executor { it.run() }
        val serialExecutor = object : SerialExecutor {
            override fun execute(command: Runnable) = command.run()
            override fun hasPendingTasks(): Boolean = false
        }
        val taskExecutor = object : TaskExecutor {
            override fun getMainThreadExecutor(): Executor = directExecutor
            override fun getSerialTaskExecutor(): SerialExecutor = serialExecutor
        }
        val progressUpdater = ProgressUpdater { _, _, data ->
            recordedProgress.add(data)
            completedVoidFuture()
        }
        val foregroundUpdater = ForegroundUpdater { _, _, _: ForegroundInfo ->
            completedVoidFuture()
        }
        val params = WorkerParameters(
            UUID.randomUUID(),
            inputData,
            emptyList(),
            WorkerParameters.RuntimeExtras(),
            0,
            0,
            directExecutor,
            kotlinx.coroutines.Dispatchers.Unconfined,
            taskExecutor,
            object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? = null
            },
            progressUpdater,
            foregroundUpdater
        )
        return JobPulsePipelineWorker(context, params)
    }

    @Test
    fun `doWork returns Result success and reports progress on successful FULL_SCRAPE run`() = runBlocking {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyWorkerSuccessKey")
        val linkedInHtml = """
            <html><body><ul>
              <li class="base-card" data-entity-urn="urn:li:jobPosting:8880001">
                <h3 class="base-search-card__title">Software QA Engineer</h3>
                <h4 class="base-search-card__subtitle">WorkerCo</h4>
                <span class="job-search-card__location">Pune, India</span>
                <a class="base-card__full-link" href="https://www.linkedin.com/jobs/view/8880001/">View</a>
              </li>
            </ul></body></html>
        """.trimIndent()

        val repo = installOrchestrator(
            scraperInterceptor = Interceptor { chain ->
                val body = if (chain.request().url.toString().contains("jobPosting/")) {
                    """<div class="show-more-less-html__markup">2 years QA experience in Java, Selenium, Postman, API Testing.</div>"""
                } else {
                    linkedInHtml
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("text/html".toMediaType()))
                    .build()
            }
        )
        repo.saveCvProfile(sampleCv, makeActive = true)

        val progressUpdates = mutableListOf<Data>()
        val worker = createWorker(
            inputData = Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_FULL_SCRAPE)
                .putString(JobPulsePipelineWorker.KEY_ROLE, "Software QA Engineer")
                .putString(JobPulsePipelineWorker.KEY_LOCATION, "Pune")
                .putString(JobPulsePipelineWorker.KEY_EXPERIENCE, "1-3 years")
                .putStringArray(JobPulsePipelineWorker.KEY_SOURCES, arrayOf(JobSource.LINKEDIN.name))
                .putInt(JobPulsePipelineWorker.KEY_LIMIT, 1)
                .build(),
            recordedProgress = progressUpdates
        )

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("Expected WorkManager progress updates", progressUpdates.isNotEmpty())
        assertEquals("COMPLETED", progressUpdates.last().getString("stage"))
        assertEquals(1, repo.getAllJobsOnce().size)
    }

    @Test
    fun `doWork returns Result success on MATCH_ONLY completion and on BUDGET_STOPPED halt`() = runBlocking {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyWorkerMatchKey")
        val repo = installOrchestrator()
        repo.saveCvProfile(sampleCv, makeActive = true)
        repo.upsertMergingSources(
            JobDomain(
                dedupKey = "match_only_1",
                title = "QA Automation Engineer",
                company = "CheckCo",
                location = "Pune",
                aboutJob = "Java Selenium API Testing"
            )
        )

        val successWorker = createWorker(
            Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_MATCH_ONLY)
                .putBoolean(JobPulsePipelineWorker.KEY_FORCE_RESCORE, false)
                .build()
        )
        assertEquals(ListenableWorker.Result.success(), successWorker.doWork())

        // Exhaust session budget -> orchestrator halts with BUDGET_STOPPED -> worker treats as Result.success()
        appPreferences.setMaxBudgetUsd(0.01)
        db.tokenLedgerDao().insert(
            TokenLedgerEntity(
                jobDedupKey = "budget_spent",
                provider = "GEMINI",
                model = "gemini-3.8-flash",
                operation = "match_score",
                inputTokens = 1000,
                outputTokens = 500,
                costUsd = 0.05
            )
        )
        val budgetWorker = createWorker(
            Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_MATCH_ONLY)
                .putBoolean(JobPulsePipelineWorker.KEY_FORCE_RESCORE, true)
                .build()
        )
        assertEquals(ListenableWorker.Result.success(), budgetWorker.doWork())
    }

    @Test
    fun `doWork returns Result failure with KEY_ERROR on non-recoverable missing CV or missing API key`() = runBlocking {
        val repo = installOrchestrator()

        // 1. Missing active CV -> non-recoverable failure
        val missingCvWorker = createWorker(
            Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_MATCH_ONLY)
                .build()
        )
        val missingCvResult = missingCvWorker.doWork()
        assertTrue(missingCvResult is ListenableWorker.Result.Failure)
        val cvError = (missingCvResult as ListenableWorker.Result.Failure).outputData.getString(JobPulsePipelineWorker.KEY_ERROR).orEmpty()
        assertTrue("Expected CV error message, got: $cvError", cvError.contains("CV", ignoreCase = true))

        // 2. Active CV exists, saved job exists, but API key is missing -> non-recoverable failure
        repo.saveCvProfile(sampleCv, makeActive = true)
        repo.upsertMergingSources(
            JobDomain(dedupKey = "needs_key_1", title = "QA Engineer", company = "NoKeyCo", location = "Pune")
        )
        val missingKeyWorker = createWorker(
            Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_MATCH_ONLY)
                .build()
        )
        val missingKeyResult = missingKeyWorker.doWork()
        assertTrue(missingKeyResult is ListenableWorker.Result.Failure)
        val keyError = (missingKeyResult as ListenableWorker.Result.Failure).outputData.getString(JobPulsePipelineWorker.KEY_ERROR).orEmpty()
        assertTrue("Expected API key error message, got: $keyError", keyError.contains("API key", ignoreCase = true))
    }

    @Test
    fun `doWork returns Result retry on transient network failure instead of terminal failure`() = runBlocking {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyWorkerTransientKey")
        val repo = installOrchestrator(
            llmInterceptor = Interceptor { _ ->
                throw IOException("Simulated transient DNS / network outage")
            }
        )
        repo.saveCvProfile(sampleCv, makeActive = true)
        repo.upsertMergingSources(
            JobDomain(
                dedupKey = "transient_job_1",
                title = "QA Engineer",
                company = "NetFlakyCo",
                location = "Pune",
                aboutJob = "Java Selenium"
            )
        )

        val worker = createWorker(
            Data.Builder()
                .putString(JobPulsePipelineWorker.KEY_MODE, JobPulsePipelineWorker.MODE_MATCH_ONLY)
                .build()
        )

        val result = worker.doWork()
        assertEquals(
            "Transient IOException should map to Result.retry() so WorkManager retries with backoff",
            ListenableWorker.Result.retry(),
            result
        )
    }
}
