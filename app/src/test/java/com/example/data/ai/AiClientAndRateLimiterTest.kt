package com.example.data.ai

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.JobPulseDatabase
import com.example.data.local.TokenLedgerEntity
import com.example.data.prefs.AppPreferences
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiClientAndRateLimiterTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var secureVault: SecureVault
    private lateinit var appPreferences: AppPreferences

    @Before
    fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        secureVault = SecureVault(context)
        secureVault.clearAllApiKeys()
        appPreferences = AppPreferences(context)
        appPreferences.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)
        appPreferences.setMaxBudgetUsd(2.00)
        appPreferences.markSessionBudgetReset(0L)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // =========================================================================
    // 1. AdaptiveRateLimiter Edge Cases (pacing, boundaries, relaxation)
    // =========================================================================

    @Test
    fun rateLimiter_acquireSlot_delaysOnlyWhenWithinPacingWindow() = runTest {
        var virtualClock = 10_000L
        val limiter = AdaptiveRateLimiter(
            basePacingMs = 2_000L,
            maxPacingMs = 10_000L,
            timeProvider = { virtualClock }
        )

        val t0 = currentTime
        limiter.acquireSlot()
        assertEquals("First slot should be immediate", 0L, currentTime - t0)

        // 500ms elapsed -> must delay remaining 1500ms
        virtualClock += 500L
        val t1 = currentTime
        limiter.acquireSlot()
        assertEquals(1_500L, currentTime - t1)

        // Advance clock past previous reservation + pacing window -> no delay
        virtualClock += 5_000L
        val t2 = currentTime
        limiter.acquireSlot()
        assertEquals(0L, currentTime - t2)
    }

    @Test
    fun rateLimiter_backoffBoundariesAndServerHintParsingEdgeCases() {
        assertEquals(5, AdaptiveRateLimiter.computeDoublingBackoffSeconds(hitNumber = 0))
        assertEquals(5, AdaptiveRateLimiter.computeDoublingBackoffSeconds(hitNumber = -3, serverRetrySec = -10))
        assertEquals(5, AdaptiveRateLimiter.computeDoublingBackoffSeconds(hitNumber = 1, serverRetrySec = 0))
        assertEquals(60, AdaptiveRateLimiter.computeDoublingBackoffSeconds(hitNumber = 2, serverRetrySec = 180))

        assertEquals(13, AdaptiveRateLimiter.parseServerRetryDelaySeconds(" 12.2 ", null))
        assertNull(AdaptiveRateLimiter.parseServerRetryDelaySeconds("0", null))
        assertNull(AdaptiveRateLimiter.parseServerRetryDelaySeconds("-5", "no hint"))
        assertNull(AdaptiveRateLimiter.parseServerRetryDelaySeconds("not-a-number", """{"retryDelay":"0s"}"""))
        assertEquals(10, AdaptiveRateLimiter.parseServerRetryDelaySeconds(null, "Please try again in 9.1 seconds"))
    }

    @Test
    fun rateLimiter_relaxNeverDropsBelowBaseAnd429ResetsSuccessStreak() = runTest {
        val limiter = AdaptiveRateLimiter(basePacingMs = 2_500L, maxPacingMs = 18_000L)

        // Repeated successes at base pacing never drop below base
        repeat(6) { assertEquals(2_500L, limiter.recordSuccess()) }

        // Hit 429 -> 5000ms; 2 successes then another 429 resets streak and doubles to 10000ms
        assertEquals(5_000L, limiter.recordRateLimitHit())
        assertEquals(5_000L, limiter.recordSuccess())
        assertEquals(5_000L, limiter.recordSuccess())
        assertEquals(10_000L, limiter.recordRateLimitHit())

        // Needs 3 fresh successes to relax from 10_000 -> 7_500
        assertEquals(10_000L, limiter.recordSuccess())
        assertEquals(10_000L, limiter.recordSuccess())
        assertEquals(7_500L, limiter.recordSuccess())
        assertEquals(7_500L, limiter.getCurrentPacingMs())
    }

    @Test
    fun rateLimiter_hardQuotaDetectionEdgeCases() {
        assertFalse(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion(null))
        assertFalse(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("   "))
        assertFalse(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("Rate limit exceeded: requests per minute"))
        assertTrue(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("Quota exceeded for metric requests_per_day"))
        assertTrue(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("""{"limit": 0}"""))
        assertTrue(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("Quota exceeded for metric xyz per day"))
    }

    // =========================================================================
    // 2. UnifiedLlmClient Guards, Request Formatting & Token Ledger
    // =========================================================================

    @Test
    fun unifiedLlmClient_missingApiKey_throwsMissingApiKeyException() = runTest {
        val client = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val ex = runCatching {
            client.completeJson("sys", "usr", 0.1, "test_op", "job_1")
        }.exceptionOrNull()

        assertTrue(ex is MissingApiKeyException)
        assertEquals(AiProvider.GEMINI, (ex as MissingApiKeyException).provider)
    }

    @Test
    fun unifiedLlmClient_budgetExceeded_throwsBudgetExceededExceptionBeforeNetworkCall() = runTest {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSy-test-key")
        appPreferences.setMaxBudgetUsd(0.50)
        db.tokenLedgerDao().insert(
            TokenLedgerEntity(
                jobDedupKey = "k1",
                provider = "GEMINI",
                model = "gemini-3-flash-preview",
                operation = "prior",
                inputTokens = 5000,
                outputTokens = 1000,
                costUsd = 0.55
            )
        )

        var networkCalled = false
        val http = mockClient {
            networkCalled = true
            error("Should not call network when budget exceeded")
        }
        val client = UnifiedLlmClient(http, secureVault, appPreferences, db.tokenLedgerDao())

        val ex = runCatching {
            client.completeJson("sys", "usr", 0.2, "match_score", "job_2")
        }.exceptionOrNull()

        assertFalse(networkCalled)
        assertTrue(ex is BudgetExceededException)
        assertEquals(0.50, (ex as BudgetExceededException).maxBudgetUsd, 0.001)
    }

    @Test
    fun unifiedLlmClient_claudeRequestFormattingResponseParsingAndLedgerWrite() = runTest {
        secureVault.setApiKey(AiProvider.CLAUDE, "sk-ant-test-123")
        appPreferences.setProviderAndModel(AiProvider.CLAUDE, AiProvider.CLAUDE.defaultModel)

        var capturedReq: Request? = null
        var capturedBody = ""
        val http = mockClient { req ->
            capturedReq = req
            capturedBody = readRequestBody(req)
            jsonResponse(
                req,
                200,
                """
                {
                  "content": [
                    {"type": "thinking", "text": "internal thought"},
                    {"type": "text", "text": "{\"score\": 9, \"explanation\": \"Strong Kotlin & QA fit.\"}"}
                  ],
                  "usage": {"input_tokens": 320, "output_tokens": 45}
                }
                """.trimIndent()
            )
        }

        val client = UnifiedLlmClient(http, secureVault, appPreferences, db.tokenLedgerDao())
        val job = sampleJob("job_claude_1")
        val match = client.getMatchScore("Experienced QA Automation Engineer in Kotlin", job)

        assertEquals(9, match.score)
        assertEquals("Strong Kotlin & QA fit.", match.explanation)
        assertEquals(320, match.inputTokens)
        assertEquals(45, match.outputTokens)

        assertEquals("https://api.anthropic.com/v1/messages", capturedReq?.url.toString())
        assertEquals("sk-ant-test-123", capturedReq?.header("x-api-key"))
        assertEquals("2023-06-01", capturedReq?.header("anthropic-version"))
        val sentJson = JSONObject(capturedBody)
        assertEquals(AiProvider.CLAUDE.defaultModel, sentJson.getString("model"))
        assertTrue(sentJson.getString("system").contains("ATS"))
        assertEquals("user", sentJson.getJSONArray("messages").getJSONObject(0).getString("role"))

        // Verify token ledger recorded the spend
        val loggedCost = db.tokenLedgerDao().getCostSinceOnce(0L)
        assertTrue(loggedCost > 0.0)
    }

    @Test
    fun unifiedLlmClient_geminiRequestFormattingAndFallbackTokenEstimation() = runTest {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSy-test-key")
        appPreferences.setProviderAndModel(AiProvider.GEMINI, "models/gemini-3-flash-preview")

        var capturedUrl = ""
        var capturedBody = ""
        val http = mockClient { req ->
            capturedUrl = req.url.toString()
            capturedBody = readRequestBody(req)
            // Omit usageMetadata to verify token estimation fallback
            jsonResponse(
                req,
                200,
                """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{"text": "{\"atsScore\": 91, \"matchedKeywords\": [\"Kotlin\", \"CI/CD\"], \"missingKeywords\": [\"Rust\"]}"}]
                    }
                  }]
                }
                """.trimIndent()
            )
        }

        val client = UnifiedLlmClient(http, secureVault, appPreferences, db.tokenLedgerDao())
        val raw = client.completeJson("System rule", "User prompt payload", 0.1, "ats_score", "job_g1")

        assertTrue(capturedUrl.contains("/v1beta/models/gemini-3-flash-preview:generateContent?key=AIzaSy-test-key"))
        assertFalse(capturedUrl.contains("models/models/"))
        val sentJson = JSONObject(capturedBody)
        assertEquals("application/json", sentJson.getJSONObject("generationConfig").getString("responseMimeType"))
        assertEquals("System rule", sentJson.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertTrue(raw.inputTokens > 0)
        assertTrue(raw.outputTokens > 0)
        assertEquals(AiProvider.GEMINI, raw.providerUsed)
    }

    @Test
    fun unifiedLlmClient_http401SwitchesToBackupProviderOrThrowsWhenNoneConfigured() = runTest {
        secureVault.setApiKey(AiProvider.GEMINI, "bad-gemini-key")
        appPreferences.setProviderAndModel(AiProvider.GEMINI, AiProvider.GEMINI.defaultModel)

        // 1. No backup provider -> throws IOException immediately without retrying Gemini siblings
        val callsNoBackup = mutableListOf<String>()
        val httpNoBackup = mockClient { req ->
            callsNoBackup.add(req.url.toString())
            jsonResponse(req, 401, """{"error":"invalid api key"}""")
        }
        val clientNoBackup = UnifiedLlmClient(httpNoBackup, secureVault, appPreferences, db.tokenLedgerDao())
        val ex = runCatching {
            clientNoBackup.completeJson("sys", "usr", 0.2, "match", "j1")
        }.exceptionOrNull()

        assertTrue(ex is IOException)
        assertTrue(ex!!.message.orEmpty().contains("HTTP 401"))
        assertEquals(1, callsNoBackup.size)

        // 2. With Claude configured as backup -> switches directly from Gemini 403 to Claude
        secureVault.setApiKey(AiProvider.CLAUDE, "valid-claude-key")
        val callsWithBackup = mutableListOf<String>()
        val httpWithBackup = mockClient { req ->
            callsWithBackup.add(req.url.host)
            if (req.url.host == "generativelanguage.googleapis.com") {
                jsonResponse(req, 403, """{"error":"permission denied"}""")
            } else {
                jsonResponse(
                    req,
                    200,
                    """{"content":[{"type":"text","text":"{\"score\":7,\"explanation\":\"Good\"}"}]}"""
                )
            }
        }
        val clientWithBackup = UnifiedLlmClient(httpWithBackup, secureVault, appPreferences, db.tokenLedgerDao())
        val response = clientWithBackup.completeJson("sys", "usr", 0.2, "match", "j2")

        assertEquals(listOf("generativelanguage.googleapis.com", "api.anthropic.com"), callsWithBackup)
        assertEquals(AiProvider.CLAUDE, response.providerUsed)
    }

    @Test
    fun unifiedLlmClient_http503FailsOverToNextGeminiModelAndMalformedJsonThrows() = runTest {
        secureVault.setApiKey(AiProvider.GEMINI, "AIzaSy-test-key")
        appPreferences.setProviderAndModel(AiProvider.GEMINI, "gemini-3-flash-preview")

        var attempt = 0
        val http = mockClient { req ->
            attempt++
            if (attempt == 1) {
                jsonResponse(req, 503, """{"error":"model overloaded"}""")
            } else {
                jsonResponse(
                    req,
                    200,
                    """{"candidates":[{"content":{"parts":[{"text":"{\"score\":8,\"explanation\":\"Recovered\"}"}]}}]}"""
                )
            }
        }
        val client = UnifiedLlmClient(http, secureVault, appPreferences, db.tokenLedgerDao())
        val res = client.completeJson("sys", "usr", 0.2, "match", "j3")
        assertEquals(2, attempt)
        assertTrue(res.text.contains("Recovered"))

        // Malformed non-JSON HTTP 200 payload throws JSONException cleanly
        val badClient = UnifiedLlmClient(
            mockClient { req -> jsonResponse(req, 200, "<html>502 Bad Gateway</html>") },
            secureVault,
            appPreferences,
            db.tokenLedgerDao()
        )
        val err = runCatching {
            badClient.completeJson("sys", "usr", 0.2, "match", "j4")
        }.exceptionOrNull()
        assertTrue(err is JSONException)
    }

    // =========================================================================
    // 3. Batch Match, Single Match, ATS & Tailored CV Parsers
    // =========================================================================

    @Test
    fun unifiedLlmClient_batchMatchScores_emptyAndMissingJobFallback() = runTest {
        secureVault.setApiKey(AiProvider.CLAUDE, "sk-ant-key")
        appPreferences.setProviderAndModel(AiProvider.CLAUDE, AiProvider.CLAUDE.defaultModel)

        val jobs = listOf(sampleJob("j_0"), sampleJob("j_1"))
        var callCount = 0
        val http = mockClient { req ->
            callCount++
            val text = if (callCount == 1) {
                // Only returns job 0; job 1 omitted -> should trigger single fallback call
                """{"results":[{"id":0,"score":8,"explanation":"Strong match on job 0"}]}"""
            } else {
                """{"score":6,"explanation":"Fallback match for job 1"}"""
            }
            jsonResponse(
                req,
                200,
                """{"content":[{"type":"text","text":${JSONObject.quote(text)}}],"usage":{"input_tokens":200,"output_tokens":40}}"""
            )
        }

        val client = UnifiedLlmClient(http, secureVault, appPreferences, db.tokenLedgerDao())
        assertTrue(client.getBatchMatchScores("CV", emptyList()).isEmpty())

        val scores = client.getBatchMatchScores("CV text", jobs)
        assertEquals(2, callCount)
        assertEquals(8, scores["j_0"]?.score)
        assertEquals(6, scores["j_1"]?.score)
        assertEquals("Fallback match for job 1", scores["j_1"]?.explanation)
    }

    @Test
    fun unifiedLlmClient_parseBatchMatchScores_supportsArrayWrapperFencesAndIgnoresInvalidScores() {
        val client = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val jobs = listOf(sampleJob("key_a"), sampleJob("key_b"), sampleJob("key_c"))

        val arrayPayload = """
            ```json
            [
              {"id": 0, "score": 9, "explanation": "Great"},
              {"id": "key_b", "score": 15, "explanation": "Invalid > 10 ignored"},
              {"id": "key_c", "score": 4, "explanation": "Partial"}
            ]
            ```
        """.trimIndent()

        val parsedArr = client.parseBatchMatchScores(arrayPayload, jobs)
        assertEquals(2, parsedArr.size)
        assertEquals(9, parsedArr["key_a"]?.score)
        assertNull(parsedArr["key_b"])
        assertEquals(4, parsedArr["key_c"]?.score)

        val scoresWrapper = """{"scores":[{"id":1,"score":7,"explanation":"Via scores key"}]}"""
        val parsedScores = client.parseBatchMatchScores(scoresWrapper, jobs)
        assertEquals(7, parsedScores["key_b"]?.score)
    }

    @Test
    fun unifiedLlmClient_parseMatchScoreAndAtsScore_regexFallbacksAndDefaults() {
        val client = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())

        val regexMatch = client.parseMatchScore("Based on review, candidate scores 8/10 overall.")
        assertEquals(8, regexMatch.score)

        val defaultMatch = client.parseMatchScore("completely unparseable response")
        assertEquals(5, defaultMatch.score)

        val snakeAts = client.parseAtsScore("""{"ats_score": 84, "matchedKeywords": ["Kotlin"], "missingKeywords": ["Go"]}""")
        assertEquals(84, snakeAts.atsScore)
        assertEquals(listOf("Kotlin"), snakeAts.matchedKeywords)
        assertEquals(listOf("Go"), snakeAts.missingKeywords)

        val percentAts = client.parseAtsScore("Estimated ATS alignment is 89% against the JD.")
        assertEquals(89, percentAts.atsScore)

        val defaultAts = client.parseAtsScore("no numbers here")
        assertEquals(75, defaultAts.atsScore)
    }

    @Test
    fun unifiedLlmClient_parseTailoredCv_handlesFlatSkillsArrayAndProfileFallbacks() {
        val client = UnifiedLlmClient(OkHttpClient(), secureVault, appPreferences, db.tokenLedgerDao())
        val profile = CvProfile(
            label = "Master",
            rawText = "Aarav Patel\nPune, India\naarav@example.com",
            fullName = "Aarav Patel",
            email = "aarav@example.com",
            phone = "+91 9876543210",
            location = "Pune, India",
            educationSummary = "B.Tech Computer Science, COEP",
            certificationsSummary = "ISTQB CTFL, AWS Cloud Practitioner"
        )

        val rawJson = """
            {
              "contact_info": {
                "name": "Hallucinated Name",
                "location": "San Francisco, CA"
              },
              "professional_summary": "QA engineer reducing regression time by 45% using Kotlin automation.",
              "skills": ["Kotlin", "Playwright", "CI/CD"]
            }
        """.trimIndent()

        val tailored = client.parseTailoredCv(rawJson, profile)
        assertEquals("Aarav Patel", tailored.contactInfo.name)
        assertEquals("Pune, India", tailored.contactInfo.location)
        assertEquals(listOf("Kotlin", "Playwright", "CI/CD"), tailored.skills["Core Skills"])
        assertEquals(1, tailored.education.size)
        assertEquals("B.Tech Computer Science, COEP", tailored.education[0].institution)
        assertEquals(listOf("ISTQB CTFL", "AWS Cloud Practitioner"), tailored.certifications)
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun sampleJob(dedupKey: String) = JobDomain(
        dedupKey = dedupKey,
        title = "QA Automation Engineer",
        company = "Acme Corp",
        location = "Pune",
        aboutJob = "Kotlin, Appium, CI/CD, API Testing"
    )

    private fun mockClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(Interceptor { chain -> handler(chain.request()) }).build()

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
            .build()

    private fun readRequestBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }
}
