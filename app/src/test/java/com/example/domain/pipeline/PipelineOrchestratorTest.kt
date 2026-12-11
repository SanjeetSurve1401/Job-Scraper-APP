package com.example.domain.pipeline

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.FakeMongoCommandExecutor
import com.example.R
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.JobPulseDatabase
import com.example.data.prefs.AppPreferences
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoJobsConfig
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineStage
import com.example.domain.model.SearchConfig
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PipelineOrchestratorTest {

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

    private val qaCv = CvProfile(
        label = "QA Master CV",
        fullName = "Asha Kulkarni",
        email = "asha@example.com",
        location = "Pune, India",
        headline = "Software QA Automation Engineer",
        rawText = """
            Asha Kulkarni — Software QA Engineer
            Skills: Java, Selenium, Playwright, REST Assured, Postman, TestNG, API Testing,
            Regression Testing, SQL, Git, Jenkins, JIRA, Agile, CI/CD.
            Experience: 2 years automating web and API test suites.
        """.trimIndent(),
        isActive = true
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
        secureVault.clearLinkedInSession()
        secureVault.clearGlassdoorSession()
        appPreferences = AppPreferences(context)
        runBlocking {
            appPreferences.setStrictQaIsolation(true)
            appPreferences.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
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
        db.close()
    }

    private fun buildHarness(
        linkedInInterceptor: Interceptor = emptyHtmlInterceptor(),
        glassdoorInterceptor: Interceptor = emptyHtmlInterceptor(),
        llmInterceptor: Interceptor = emptyHtmlInterceptor()
    ): Pair<PipelineOrchestrator, JobPulseRepository> {
        val linkedInHttp = OkHttpClient.Builder().addInterceptor(linkedInInterceptor).build()
        val glassdoorHttp = OkHttpClient.Builder().addInterceptor(glassdoorInterceptor).build()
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
        val orchestrator = PipelineOrchestrator(
            appContext = context,
            linkedInScraper = LinkedInScraper(linkedInHttp, secureVault),
            glassdoorScraper = GlassdoorScraper(glassdoorHttp, secureVault),
            llmClient = llmClient,
            repository = repository,
            appPreferences = appPreferences
        )
        return orchestrator to repository
    }

    private fun emptyHtmlInterceptor(): Interceptor = Interceptor { chain ->
        htmlResponse(chain.request(), 200, "<html><body></body></html>")
    }

    private fun htmlResponse(req: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build()

    private fun linkedInCardsHtml(vararg cards: Triple<String, String, String>, startJobId: Long = 1000001L): String {
        return buildString {
            append("<html><body><ul>")
            cards.forEachIndexed { idx, (title, company, location) ->
                val id = startJobId + idx
                append(
                    """
                    <li class="base-card" data-entity-urn="urn:li:jobPosting:$id">
                      <h3 class="base-search-card__title">$title</h3>
                      <h4 class="base-search-card__subtitle">$company</h4>
                      <span class="job-search-card__location">$location</span>
                      <a class="base-card__full-link" href="https://www.linkedin.com/jobs/view/$id/">View</a>
                    </li>
                    """.trimIndent()
                )
            }
            append("</ul></body></html>")
        }
    }

    private fun glassdoorRscHtml(title: String, company: String, location: String, listingId: String, description: String): String {
        val flight = """1a:{"pageProps":{"jobListings":[{"jobview":{"header":{"jobTitleText":"$title","employer":{"name":"$company"},"locationName":"$location","seoJobLink":"/job-listing/$listingId.htm"},"job":{"listingId":"$listingId","descriptionFragmentsText":["$description"]}}}]}}"""
        val escaped = flight.replace("\\", "\\\\").replace("\"", "\\\"")
        return """<html><body><script>self.__next_f.push([1,"$escaped"])</script></body></html>"""
    }

    @Test
    fun `runFullScrapePipeline executes scrape, cross-source dedup, verify, offline match, and persist in order`() = runBlocking {
        val qaJd = "Seeking Software QA Engineer (1-3 years experience) skilled in Java, Selenium, Postman, REST Assured, API Testing, TestNG, JIRA, Git, and CI/CD."
        val linkedInInterceptor = Interceptor { chain ->
            val url = chain.request().url.toString()
            when {
                url.contains("seeMoreJobPostings") -> htmlResponse(
                    chain.request(),
                    200,
                    linkedInCardsHtml(
                        Triple("Software QA Automation Engineer", "QualityLabs", "Pune, India"),
                        Triple("Backend Java Developer", "OtherCorp", "Pune, India"), // Rejected by strict QA gate
                        Triple("Software QA Engineer", "WrongCityCo", "Chennai, TN") // Rejected by location gate
                    )
                )
                url.contains("jobPosting/") -> htmlResponse(
                    chain.request(),
                    200,
                    """<html><body><div class="show-more-less-html__markup">$qaJd</div></body></html>"""
                )
                else -> htmlResponse(chain.request(), 200, "<html></html>")
            }
        }
        // Glassdoor returns the exact same job (title+company+location) with a longer description -> tests cross-source dedup merge!
        val glassdoorInterceptor = Interceptor { chain ->
            htmlResponse(
                chain.request(),
                200,
                glassdoorRscHtml(
                    title = "Software QA Automation Engineer",
                    company = "QualityLabs",
                    location = "Pune, India",
                    listingId = "99001122",
                    description = "$qaJd Own regression testing and Playwright suites."
                )
            )
        }

        val (orchestrator, repository) = buildHarness(
            linkedInInterceptor = linkedInInterceptor,
            glassdoorInterceptor = glassdoorInterceptor
        )
        repository.saveCvProfile(qaCv, makeActive = true)

        val observedStages = mutableListOf<PipelineStage>()
        val finalState = orchestrator.runFullScrapePipeline(
            config = SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN, JobSource.GLASSDOOR),
                limit = 1,
                useAiScoring = false,
                autoTailorRecommended = false
            ),
            onProgressNotify = { p -> observedStages.add(p.stage) }
        )

        assertEquals(PipelineStage.COMPLETED, finalState.stage)
        assertEquals(3, finalState.scrapedCount)
        assertEquals("Only 1 of 3 jobs should pass 3-gate JobVerifier", 1, finalState.verifiedCount)
        assertEquals(1, finalState.scoredCount)
        assertEquals(1, finalState.recommendedCount)

        // Verify strict execution stage progression
        val scrapeIdx = observedStages.indexOf(PipelineStage.SCRAPING)
        val verifyIdx = observedStages.indexOf(PipelineStage.VERIFYING)
        val scoreIdx = observedStages.indexOf(PipelineStage.SCORING)
        val saveIdx = observedStages.indexOf(PipelineStage.SAVING)
        val doneIdx = observedStages.indexOf(PipelineStage.COMPLETED)
        assertTrue("Expected SCRAPING -> VERIFYING -> SCORING -> SAVING -> COMPLETED, got $observedStages",
            scrapeIdx in 0 until verifyIdx &&
                verifyIdx < scoreIdx &&
                scoreIdx < saveIdx &&
                saveIdx < doneIdx
        )

        // Verify persisted job matches DedupHasher key, merged both sources, and scored via OfflineKeywordMatcher
        val expectedKey = DedupHasher.computeDedupKey("Software QA Automation Engineer", "QualityLabs", "Pune, India")
        val storedJobs = repository.getAllJobsOnce()
        assertEquals(1, storedJobs.size)
        val saved = storedJobs.single()
        assertEquals(expectedKey, saved.dedupKey)
        assertTrue(saved.sources.containsAll(listOf("LinkedIn", "Glassdoor")))
        assertTrue("Longer description from Glassdoor should win merge", saved.aboutJob.contains("Playwright"))
        assertNotNull(saved.matchScore)
        assertTrue(saved.matchScore!! > 6)
        assertTrue(saved.isRecommended)
        assertTrue(saved.matchExplanation.contains("Offline Match"))
    }

    @Test
    fun `runFullScrapePipeline processes healthy source cleanly when another scraper throws IOException`() = runBlocking {
        val failingGlassdoor = Interceptor { _ ->
            throw IOException("Simulated Glassdoor TLS reset")
        }
        val healthyLinkedIn = Interceptor { chain ->
            val url = chain.request().url.toString()
            if (url.contains("seeMoreJobPostings")) {
                htmlResponse(
                    chain.request(),
                    200,
                    linkedInCardsHtml(Triple("Software QA Engineer", "ResilientTech", "Pune, India"))
                )
            } else {
                htmlResponse(
                    chain.request(),
                    200,
                    """<div class="show-more-less-html__markup">2 years experience in Java, Selenium, Postman, REST Assured, API Testing, JIRA, Git, CI/CD.</div>"""
                )
            }
        }

        val (orchestrator, repository) = buildHarness(
            linkedInInterceptor = healthyLinkedIn,
            glassdoorInterceptor = failingGlassdoor
        )
        repository.saveCvProfile(qaCv, makeActive = true)

        val result = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN, JobSource.GLASSDOOR),
                limit = 1,
                useAiScoring = false
            )
        )

        assertEquals(PipelineStage.COMPLETED, result.stage)
        assertEquals(1, result.recommendedCount)
        val persisted = repository.getAllJobsOnce()
        assertEquals(1, persisted.size)
        assertEquals("ResilientTech", persisted.single().company)
    }

    @Test
    fun `runFullScrapePipeline processes Glassdoor cleanly when LinkedIn returns HTTP 503`() = runBlocking {
        val failingLinkedIn = Interceptor { chain ->
            htmlResponse(chain.request(), 503, "Service Unavailable")
        }
        val healthyGlassdoor = Interceptor { chain ->
            htmlResponse(
                chain.request(),
                200,
                glassdoorRscHtml(
                    title = "QA Automation Engineer",
                    company = "GlassCo",
                    location = "Pune, India",
                    listingId = "77889911",
                    description = "1-3 years QA experience with Java, Selenium, Postman, TestNG, API Testing, JIRA, Git, Regression Testing."
                )
            )
        }

        val (orchestrator, repository) = buildHarness(
            linkedInInterceptor = failingLinkedIn,
            glassdoorInterceptor = healthyGlassdoor
        )
        repository.saveCvProfile(qaCv, makeActive = true)

        val result = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN, JobSource.GLASSDOOR),
                limit = 1,
                useAiScoring = false
            )
        )

        assertEquals(PipelineStage.COMPLETED, result.stage)
        assertEquals(1, result.recommendedCount)
        assertEquals("GlassCo", repository.getAllJobsOnce().single().company)
    }

    @Test
    fun `runFullScrapePipeline with empty scrape or zero verified matches completes without corrupting existing jobs`() = runBlocking {
        val (orchestrator, repository) = buildHarness(
            linkedInInterceptor = emptyHtmlInterceptor(),
            glassdoorInterceptor = emptyHtmlInterceptor()
        )
        repository.saveCvProfile(qaCv, makeActive = true)

        val preExisting = JobDomain(
            dedupKey = DedupHasher.computeDedupKey("Existing QA Lead", "SteadyCorp", "Pune"),
            title = "Existing QA Lead",
            company = "SteadyCorp",
            location = "Pune",
            aboutJob = "Original preserved description",
            matchScore = 9,
            matchExplanation = "Preserved explanation",
            isRecommended = true
        )
        repository.upsertMergingSources(preExisting)

        val emptyRun = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN),
                limit = 5,
                useAiScoring = false
            )
        )

        assertEquals(PipelineStage.COMPLETED, emptyRun.stage)
        assertEquals(0, emptyRun.scrapedCount)
        assertEquals(0, emptyRun.recommendedCount)

        val storedAfter = repository.getAllJobsOnce()
        assertEquals(1, storedAfter.size)
        assertEquals(preExisting.dedupKey, storedAfter.single().dedupKey)
        assertEquals("Original preserved description", storedAfter.single().aboutJob)
        assertEquals(9, storedAfter.single().matchScore)
    }

    @Test
    fun `runFullScrapePipeline skips already-cached duplicate jobs and prevents duplicate downstream records`() = runBlocking {
        var jdFetchCountForCachedJob = 0
        val cachedJobId = 5550001L
        val newJobId = 5550002L

        val linkedInInterceptor = Interceptor { chain ->
            val url = chain.request().url.toString()
            when {
                url.contains("seeMoreJobPostings") -> htmlResponse(
                    chain.request(),
                    200,
                    linkedInCardsHtml(
                        Triple("Software QA Engineer", "CachedCorp", "Pune, India"),
                        Triple("Software QA Engineer", "CachedCorp", "Pune, India"), // duplicate card
                        Triple("QA Automation Engineer", "FreshCorp", "Pune, India"),
                        startJobId = cachedJobId
                    )
                )
                url.contains("jobPosting/$cachedJobId") -> {
                    jdFetchCountForCachedJob++
                    htmlResponse(chain.request(), 200, "<div class='show-more-less-html__markup'>Should be skipped</div>")
                }
                else -> htmlResponse(
                    chain.request(),
                    200,
                    """<div class="show-more-less-html__markup">2 years QA automation in Java, Selenium, Postman, REST Assured, API Testing, JIRA, Git, CI/CD.</div>"""
                )
            }
        }

        val (orchestrator, repository) = buildHarness(linkedInInterceptor = linkedInInterceptor)
        val savedCv = repository.saveCvProfile(qaCv, makeActive = true)

        val cachedKey = DedupHasher.computeDedupKey("Software QA Engineer", "CachedCorp", "Pune, India")
        repository.upsertMergingSources(
            JobDomain(
                dedupKey = cachedKey,
                title = "Software QA Engineer",
                company = "CachedCorp",
                location = "Pune, India",
                aboutJob = "Already saved JD with full details.",
                matchScore = 8,
                matchExplanation = "Previously evaluated",
                isRecommended = true,
                cvHashAtEval = "offline:${savedCv.cvHash}"
            )
        )

        val result = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN),
                limit = 1,
                useAiScoring = false,
                forceRescore = false
            )
        )

        assertEquals(PipelineStage.COMPLETED, result.stage)
        assertEquals("Cached job should be skipped without re-scoring", 1, result.skippedCachedCount)
        assertEquals("Only the unseen FreshCorp job should be scored", 1, result.scoredCount)
        assertEquals("Cached dedupKey must skip secondary JD HTTP fetch", 0, jdFetchCountForCachedJob)

        val allStored = repository.getAllJobsOnce()
        assertEquals("Zero duplicates allowed: 1 cached + 1 new = 2 total", 2, allStored.size)
        val cachedAfter = allStored.first { it.dedupKey == cachedKey }
        assertEquals(8, cachedAfter.matchScore)
        assertEquals("Previously evaluated", cachedAfter.matchExplanation)
    }

    @Test
    fun `runMatchOnlyReEvaluation scores uncached saved jobs via AI and skips jobs already scored for active CV`() = runBlocking {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSyMatchOnlyTestKey")
        var aiCalls = 0
        val llmInterceptor = Interceptor { chain ->
            aiCalls++
            val envelope = JSONObject().apply {
                put(
                    "candidates",
                    JSONArray().put(
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        """{"score":8,"explanation":"Strong Selenium and Java alignment."}"""
                                    )
                                )
                            )
                        )
                    )
                )
                put("usageMetadata", JSONObject().put("promptTokenCount", 120).put("candidatesTokenCount", 30))
            }.toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(envelope.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val (orchestrator, repository) = buildHarness(llmInterceptor = llmInterceptor)
        val savedCv = repository.saveCvProfile(qaCv, makeActive = true)

        repository.upsertMergingSources(
            JobDomain(
                dedupKey = "already_scored",
                title = "QA Lead",
                company = "Alpha",
                location = "Pune",
                matchScore = 9,
                isRecommended = true,
                cvHashAtEval = savedCv.cvHash
            )
        )
        repository.upsertMergingSources(
            JobDomain(
                dedupKey = "needs_scoring",
                title = "SDET Engineer",
                company = "Beta",
                location = "Pune",
                aboutJob = "Java Selenium Playwright automation."
            )
        )

        val result = orchestrator.runMatchOnlyReEvaluation(forceRescoreAll = false)
        assertEquals(PipelineStage.COMPLETED, result.stage)
        assertEquals(1, result.skippedCachedCount)
        assertEquals(1, result.scoredCount)
        assertEquals(2, result.recommendedCount)
        assertEquals(1, aiCalls)

        val rescored = repository.getJobByDedupKey("needs_scoring")
        assertNotNull(rescored)
        assertEquals(8, rescored!!.matchScore)
        assertTrue(rescored.isRecommended)
        assertEquals(savedCv.cvHash, rescored.cvHashAtEval)
    }

    @Test
    fun `runFullScrapePipeline fails with ACTION_MISSING_CV when AI mode is requested without an active CV`() = runBlocking {
        val (orchestrator, _) = buildHarness()

        val result = orchestrator.runFullScrapePipeline(
            SearchConfig(
                targetRole = "Software QA Engineer",
                location = "Pune",
                experience = "1-3 years",
                sources = setOf(JobSource.LINKEDIN),
                useAiScoring = true
            )
        )

        assertEquals(PipelineStage.FAILED, result.stage)
        assertEquals(PipelineOrchestrator.ACTION_MISSING_CV, result.actionHint)
        assertFalse(result.isRunning)
    }
}
