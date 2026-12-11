package com.example.data.ai

import com.example.data.documents.PdfCvExtractor
import com.example.data.local.TokenLedgerDao
import com.example.data.local.TokenLedgerEntity
import com.example.data.prefs.AppPreferences
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.AtsScoreResult
import com.example.domain.model.ContactInfo
import com.example.domain.model.CvProfile
import com.example.domain.model.EducationItem
import com.example.domain.model.JobDomain
import com.example.domain.model.MatchScoreResult
import com.example.domain.model.ProjectItem
import com.example.domain.model.TailoredCoverLetterData
import com.example.domain.model.TailoredCvData
import com.example.domain.model.TokenUsage
import com.example.domain.model.WorkExperienceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow

class BudgetExceededException(val spentUsd: Double, val maxBudgetUsd: Double) :
    Exception("Session budget limit reached ($${String.format(Locale.US, "%.4f", spentUsd)} / $${String.format(Locale.US, "%.2f", maxBudgetUsd)})")

class MissingApiKeyException(val provider: AiProvider) :
    Exception("No API key configured for ${provider.displayName}. Open Settings to add your key.")

class RateLimitExhaustedException(
    val provider: AiProvider,
    val model: String,
    val suggestedWaitSec: Int,
    message: String
) : Exception(message)

data class RawLlmResponse(
    val text: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val costUsd: Double,
    val providerUsed: AiProvider = AiProvider.GEMINI,
    val modelUsed: String = ""
)

interface LlmProvider {
    suspend fun completeJson(
        systemPrompt: String,
        userPrompt: String,
        temperature: Double,
        operation: String,
        jobDedupKey: String
    ): RawLlmResponse
}

@Singleton
class UnifiedLlmClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val secureVault: SecureVault,
    private val appPreferences: AppPreferences,
    private val tokenLedgerDao: TokenLedgerDao
) : LlmProvider {

    private val rateLimiter = AdaptiveRateLimiter()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val kotlinJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val _rateLimitState = MutableStateFlow(RateLimitCountdownState())
    val rateLimitState: StateFlow<RateLimitCountdownState> = _rateLimitState.asStateFlow()

    private val _llmEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val llmEvents: SharedFlow<String> = _llmEvents.asSharedFlow()

    private data class LlmTarget(
        val provider: AiProvider,
        val model: String,
        val apiKey: String
    ) {
        val label: String get() = "${provider.displayName} • $model"
    }

    override suspend fun completeJson(
        systemPrompt: String,
        userPrompt: String,
        temperature: Double,
        operation: String,
        jobDedupKey: String
    ): RawLlmResponse = withContext(Dispatchers.IO) {
        val settings = appPreferences.getSettingsOnce()
        val provider = settings.provider
        val apiKey = secureVault.getApiKey(provider)
        if (apiKey.isBlank()) throw MissingApiKeyException(provider)

        // Live Budget Guard
        val spent = tokenLedgerDao.getCostSinceOnce(settings.sessionResetTimestamp)
        if (spent >= settings.maxBudgetUsd) {
            throw BudgetExceededException(spent, settings.maxBudgetUsd)
        }

        val targets = buildFailoverTargets(provider, settings.selectedModel, apiKey)
        val response = executeAcrossTargets(
            initialTargets = targets,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            temperature = temperature
        )

        tokenLedgerDao.insert(
            TokenLedgerEntity(
                jobDedupKey = jobDedupKey,
                provider = response.providerUsed.name,
                model = response.modelUsed.ifBlank { settings.selectedModel },
                operation = operation,
                inputTokens = response.inputTokens,
                outputTokens = response.outputTokens,
                costUsd = response.costUsd
            )
        )
        response
    }

    private fun buildFailoverTargets(
        primaryProvider: AiProvider,
        primaryModel: String,
        primaryKey: String
    ): MutableList<LlmTarget> {
        val result = mutableListOf<LlmTarget>()
        val seen = mutableSetOf<Pair<AiProvider, String>>()

        fun addTarget(p: AiProvider, m: String, key: String) {
            val clean = m.trim().removePrefix("models/")
            if (clean.isNotBlank() && key.isNotBlank() && seen.add(p to clean)) {
                result.add(LlmTarget(p, clean, key))
            }
        }

        addTarget(primaryProvider, primaryModel, primaryKey)

        // 1. Secondary Gemini models with separate quota pools (including 2.5 fallback if 3.x unavailable on key)
        if (primaryProvider == AiProvider.GEMINI) {
            listOf(
                "gemini-3.5-flash-lite",
                "gemini-3.8-flash",
                "gemini-3-flash-preview",
                "gemini-3.1-pro-preview",
                "gemini-2.5-flash"
            ).forEach { addTarget(AiProvider.GEMINI, it, primaryKey) }
        }

        // 2. Backup provider configured in SecureVault (Claude or Gemini)
        val backupOrder = listOf(AiProvider.CLAUDE, AiProvider.GEMINI)
        for (backup in backupOrder) {
            if (backup == primaryProvider) continue
            val backupKey = secureVault.getApiKey(backup)
            if (backupKey.isNotBlank()) {
                addTarget(backup, backup.defaultModel, backupKey)
            }
        }

        return result
    }

    // ------------------------------------------------------------------
    // 1A. Batch Match Score Prompt (4-5 jobs in a single API request!)
    // ------------------------------------------------------------------
    suspend fun getBatchMatchScores(cvText: String, jobs: List<JobDomain>): Map<String, MatchScoreResult> {
        if (jobs.isEmpty()) return emptyMap()
        if (jobs.size == 1) {
            val single = jobs.first()
            return mapOf(single.dedupKey to getMatchScore(cvText, single))
        }

        val systemPrompt = """
            You are a strict ATS and Technical Recruiter scoring engine.
            Evaluate how well the candidate's CV matches EACH of the numbered job postings below.
            Scoring scale (integer 0 to 10):
            - 0-3: Poor match (major skill/domain mismatch)
            - 4-6: Fair match (partial overlap, notable gaps)
            - 7-8: Good match (strong alignment on core skills and experience)
            - 9-10: Perfect match (exceptional fit across role, stack, and seniority)
            Return ONLY valid JSON with one entry for every job id:
            {"results": [{"id": 0, "score": <int 0..10>, "explanation": "<1-2 concise factual sentences>"}]}
        """.trimIndent()

        val jobsBlock = buildString {
            jobs.forEachIndexed { idx, job ->
                appendLine("=== JOB ID $idx ===")
                appendLine("Title: ${job.title}")
                appendLine("Company: ${job.company}")
                appendLine("Location: ${job.location}")
                if (job.experienceRequired.isNotBlank()) appendLine("Experience: ${job.experienceRequired}")
                if (job.salary.isNotBlank()) appendLine("Salary: ${job.salary}")
                appendLine("Description: ${job.aboutJob.take(2200)}")
                appendLine()
            }
        }

        val userPrompt = """
            CANDIDATE CV:
            ${cvText.take(6500)}

            JOB POSTINGS TO EVALUATE (${jobs.size} total):
            $jobsBlock
        """.trimIndent()

        val raw = completeJson(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            temperature = 0.2,
            operation = "batch_match_score_${jobs.size}",
            jobDedupKey = jobs.first().dedupKey
        )

        val parsed = parseBatchMatchScores(raw.text, jobs).toMutableMap()
        val matchedCount = parsed.size.coerceAtLeast(1)
        val perInTok = (raw.inputTokens / matchedCount).coerceAtLeast(1)
        val perOutTok = (raw.outputTokens / matchedCount).coerceAtLeast(1)
        val perCost = raw.costUsd / matchedCount

        parsed.keys.forEach { key ->
            val prev = parsed[key] ?: return@forEach
            parsed[key] = prev.copy(
                inputTokens = perInTok,
                outputTokens = perOutTok,
                costUsd = perCost
            )
        }

        // Seamless single-job fallback if any job was omitted from batch JSON
        val missing = jobs.filter { it.dedupKey !in parsed }
        for (missedJob in missing) {
            parsed[missedJob.dedupKey] = getMatchScore(cvText, missedJob)
        }

        return parsed
    }

    // ------------------------------------------------------------------
    // 1B. Single Match Score Prompt (temp 0.2)
    // ------------------------------------------------------------------
    suspend fun getMatchScore(cvText: String, job: JobDomain): MatchScoreResult {
        val systemPrompt = """
            You are a strict ATS and Technical Recruiter scoring engine.
            Evaluate how well the candidate's CV matches the target job posting.
            Scoring scale (integer 0 to 10):
            - 0-3: Poor match (major skill/domain mismatch)
            - 4-6: Fair match (partial overlap, notable gaps)
            - 7-8: Good match (strong alignment on core skills and experience)
            - 9-10: Perfect match (exceptional fit across role, stack, and seniority)
            Return ONLY valid JSON: {"score": <int 0..10>, "explanation": "<1-2 concise factual sentences>"}
        """.trimIndent()

        val userPrompt = """
            CANDIDATE CV:
            ${cvText.take(8000)}

            JOB POSTING:
            Title: ${job.title}
            Company: ${job.company}
            Location: ${job.location}
            Experience: ${job.experienceRequired}
            Salary: ${job.salary}
            Description:
            ${job.aboutJob.take(6000)}
        """.trimIndent()

        val raw = completeJson(systemPrompt, userPrompt, 0.2, "match_score", job.dedupKey)
        val parsed = parseMatchScore(raw.text)
        return parsed.copy(
            inputTokens = raw.inputTokens,
            outputTokens = raw.outputTokens,
            costUsd = raw.costUsd
        )
    }

    // ------------------------------------------------------------------
    // 2. Tailored CV Data Prompt (Laszlo Bock XYZ, strict anti-fabrication)
    // ------------------------------------------------------------------
    internal fun buildTailoredCvPrompts(profile: CvProfile, job: JobDomain): Pair<String, String> {
        val systemPrompt = """
            You are an expert ATS Resume Writer using Laszlo Bock's XYZ impact formula ("Accomplished [X] as measured by [Y], by doing [Z]") under STRICT ANTI-FABRICATION RULES:
            - NEVER invent jobs, companies, degrees, certifications, projects, dates, numeric metrics, or skills not present in the candidate's CV.
            - NEVER overwrite contact_info.location with the TARGET JOB's location. Always preserve the candidate's real current location from CANDIDATE PROFILE / MASTER CV.
            - PROFESSIONAL SUMMARY ("professional_summary"):
              * Write a concise, high-impact 2 to 3 sentence pitch (~45-75 words) tailored directly to the target role.
              * Weave together the candidate's strongest 1 to 2 verified XYZ wins (outcome [X], real metric or concrete scope [Y], and core technical/domain execution [Z]) aligned to the job description.
            - WORK EXPERIENCE ("work_experience") & PROJECTS ("projects") BULLETS:
              * Structure EVERY bullet around Laszlo Bock's XYZ formula: Outcome/Impact [X] + Evidence/Measurement [Y] + Method/Action/Stack [Z].
              * Use strong, varied action verbs (e.g., Architected, Reduced, Accelerated, Automated, Engineered, Delivered, Streamlined) so [X], [Y], and [Z] read naturally without repeating literal "Accomplished ..." boilerplate on every line.
              * Handling [Y] metrics strictly without fabrication: preserve exact numbers, percentages, latency/cost savings, or user/throughput counts whenever stated in the Master CV. When an item lacks exact numbers in the source CV, NEVER invent numbers—express [Y] using concrete qualitative scope or operational outcome grounded in the CV (e.g., "across end-to-end production releases", "eliminating manual regression bottlenecks", "supporting multi-module team workflows").
              * Prioritize and reorder facts, keywords, and achievements to match the target job's ATS requirements without adding leading bullet symbols ("•" or "-").
            - Return ONLY valid JSON matching this exact schema:
            {
              "contact_info": {"name":"","email":"","phone":"","location":"","linkedin":"","github":"","headline":""},
              "professional_summary": "",
              "skills": {"Category": ["Skill1", "Skill2"]},
              "work_experience": [{"company":"","role":"","location":"","dates":"","bullets":["..."]}],
              "projects": [{"name":"","techStack":"","dates":"","bullets":["..."]}],
              "education": [{"institution":"","degree":"","location":"","dates":"","details":""}],
              "certifications": ["..."]
            }
        """.trimIndent()

        val userPrompt = """
            MASTER CV:
            ${profile.buildAugmentedCvText().take(10000)}

            TARGET JOB:
            Title: ${job.title}
            Company: ${job.company}
            Location: ${job.location}
            Description:
            ${job.aboutJob.take(6000)}
        """.trimIndent()

        return systemPrompt to userPrompt
    }

    suspend fun getTailoredCvData(profile: CvProfile, job: JobDomain): Pair<TailoredCvData, TokenUsage> {
        val (systemPrompt, userPrompt) = buildTailoredCvPrompts(profile, job)
        val raw = completeJson(systemPrompt, userPrompt, 0.3, "tailor_cv", job.dedupKey)
        val cvData = parseTailoredCv(raw.text, profile)
        return cvData to TokenUsage(raw.inputTokens, raw.outputTokens, raw.costUsd)
    }

    // ------------------------------------------------------------------
    // 3. Tailored Cover Letter Prompt (XYZ highlights, strictly factual)
    // ------------------------------------------------------------------
    internal fun buildTailoredCoverLetterPrompts(
        profile: CvProfile,
        job: JobDomain,
        today: String,
        tailoredCv: TailoredCvData? = null
    ): Pair<String, String> {
        val systemPrompt = """
            You are a professional career writer drafting a concise, strictly factual cover letter aligned with Laszlo Bock's XYZ impact formula.
            - NEVER fabricate experience, numbers, metrics, or skills not found in the candidate's CV or tailored resume highlights.
            - Keep it crisp, specific to the company and role, and under 320 words total.
            - In opening_paragraph and body_paragraphs, highlight the candidate's strongest relevant XYZ achievements (outcome [X], verified metric or concrete operational scope [Y], and technical execution [Z]) using natural, persuasive prose—avoid passive duty summaries.
            - Ensure every claim, role, project, and metric matches the TAILORED RESUME HIGHLIGHTS (when provided) and the MASTER CV.
            - Return ONLY valid JSON matching:
            {
              "recipient_name": "Hiring Manager",
              "company_name": "",
              "date": "$today",
              "subject": "",
              "salutation": "Dear Hiring Manager,",
              "opening_paragraph": "",
              "body_paragraphs": ["...", "..."],
              "closing_paragraph": "",
              "sign_off": "Sincerely,",
              "sender_name": ""
            }
        """.trimIndent()

        val highlightsBlock = tailoredCv?.let { cv ->
            buildString {
                if (cv.professionalSummary.isNotBlank()) {
                    appendLine("Summary: ${cv.professionalSummary}")
                }
                cv.workExperience.take(3).forEach { exp ->
                    val heading = listOf(exp.role, exp.company).filter { it.isNotBlank() }.joinToString(" @ ")
                    if (exp.bullets.isNotEmpty()) {
                        appendLine("Work ($heading):")
                        exp.bullets.take(3).forEach { appendLine("- $it") }
                    }
                }
                cv.projects.take(3).forEach { proj ->
                    if (proj.bullets.isNotEmpty()) {
                        appendLine("Project (${proj.name}):")
                        proj.bullets.take(2).forEach { appendLine("- $it") }
                    }
                }
            }.trim()
        }.orEmpty()

        val userPrompt = buildString {
            appendLine("MASTER CV:")
            appendLine(profile.buildAugmentedCvText().take(8000))
            if (highlightsBlock.isNotBlank()) {
                appendLine()
                appendLine("TAILORED RESUME HIGHLIGHTS (ALIGN COVER LETTER WITH THESE XYZ WINS):")
                appendLine(highlightsBlock.take(3000))
            }
            appendLine()
            appendLine("TARGET JOB:")
            appendLine("Title: ${job.title}")
            appendLine("Company: ${job.company}")
            appendLine("Location: ${job.location}")
            appendLine("Description:")
            append(job.aboutJob.take(5000))
        }

        return systemPrompt to userPrompt
    }

    suspend fun getTailoredCoverLetterData(
        profile: CvProfile,
        job: JobDomain,
        tailoredCv: TailoredCvData? = null
    ): Pair<TailoredCoverLetterData, TokenUsage> {
        val today = SimpleDateFormat("MMMM d, yyyy", Locale.US).format(Date())
        val (systemPrompt, userPrompt) = buildTailoredCoverLetterPrompts(profile, job, today, tailoredCv)
        val raw = completeJson(systemPrompt, userPrompt, 0.3, "tailor_cover_letter", job.dedupKey)
        val cl = parseCoverLetter(raw.text, profile, job, today)
        return cl to TokenUsage(raw.inputTokens, raw.outputTokens, raw.costUsd)
    }

    // ------------------------------------------------------------------
    // 4. Tailored ATS Score Prompt (temp 0.1)
    // ------------------------------------------------------------------
    suspend fun getTailoredAtsScore(tailoredCv: TailoredCvData, job: JobDomain): AtsScoreResult {
        val serializedCv = kotlinJson.encodeToString(TailoredCvData.serializer(), tailoredCv)
        val systemPrompt = """
            You are an objective Applicant Tracking System (ATS) parser.
            Compute the realistic ATS keyword and requirement match percentage (0 to 100 integer)
            of the tailored CV JSON against the job description.
            Return ONLY valid JSON:
            {"atsScore": <int 0..100>, "matchedKeywords": ["..."], "missingKeywords": ["..."]}
        """.trimIndent()

        val userPrompt = """
            TAILORED CV JSON:
            ${serializedCv.take(8000)}

            JOB POSTING:
            Title: ${job.title}
            Company: ${job.company}
            Description:
            ${job.aboutJob.take(5000)}
        """.trimIndent()

        val raw = completeJson(systemPrompt, userPrompt, 0.1, "ats_score", job.dedupKey)
        val parsed = parseAtsScore(raw.text)
        return parsed.copy(
            inputTokens = raw.inputTokens,
            outputTokens = raw.outputTokens,
            costUsd = raw.costUsd
        )
    }

    // ==================================================================
    // ADAPTIVE 429 BACKOFF + QUOTA FAILOVER ENGINE
    // ==================================================================

    private suspend fun executeAcrossTargets(
        initialTargets: MutableList<LlmTarget>,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): RawLlmResponse {
        val targets = initialTargets.toMutableList()
        var targetIdx = 0
        var rateLimitHits = 0
        var sameTarget429Hits = 0
        var transientErrors = 0
        var lastError: Exception? = null

        while (targetIdx < targets.size) {
            val target = targets[targetIdx]
            rateLimiter.acquireSlot()

            try {
                val response = invokeSingleTarget(target, systemPrompt, userPrompt, temperature)
                rateLimiter.recordSuccess()
                _rateLimitState.value = RateLimitCountdownState(activeModelLabel = target.label)
                return response.copy(providerUsed = target.provider, modelUsed = target.model)
            } catch (e: HttpStatusException) {
                lastError = e
                when {
                    e.code == 429 -> {
                        val newPacingMs = rateLimiter.recordRateLimitHit()
                        rateLimitHits++
                        sameTarget429Hits++

                        val serverRetrySec = AdaptiveRateLimiter.parseServerRetryDelaySeconds(
                            retryAfterHeader = e.retryAfterHeader,
                            responseBody = e.rawBody
                        )

                        if (rateLimitHits > AdaptiveRateLimiter.MAX_RETRIES) {
                            _rateLimitState.value = RateLimitCountdownState()
                            throw RateLimitExhaustedException(
                                provider = target.provider,
                                model = target.model,
                                suggestedWaitSec = serverRetrySec ?: AdaptiveRateLimiter.MAX_BACKOFF_SEC,
                                message = "Rate limit persisted after ${AdaptiveRateLimiter.MAX_RETRIES} retries on ${target.label}."
                            )
                        }

                        // Auto-failover to flash-lite or saved backup provider on hard quota or 2 consecutive 429s
                        val shouldFailover = targetIdx + 1 < targets.size && (
                            AdaptiveRateLimiter.isLikelyHardQuotaExhaustion(e.rawBody) ||
                                sameTarget429Hits >= 2
                            )

                        var nextTarget = target
                        if (shouldFailover) {
                            targetIdx++
                            sameTarget429Hits = 0
                            nextTarget = targets[targetIdx]
                            _llmEvents.tryEmit(
                                "Quota hit on ${target.model} — failing over to ${nextTarget.label}"
                            )
                        }

                        val waitSec = AdaptiveRateLimiter.computeDoublingBackoffSeconds(
                            hitNumber = rateLimitHits,
                            serverRetrySec = serverRetrySec
                        )
                        _llmEvents.tryEmit(
                            "HTTP 429 (${target.model}) — waiting ${waitSec}s (retry $rateLimitHits/${AdaptiveRateLimiter.MAX_RETRIES}, pacing ${newPacingMs / 1000}s)"
                        )
                        waitWithCountdown(
                            waitSec = waitSec,
                            attempt = rateLimitHits,
                            activeLabel = nextTarget.label
                        )
                    }

                    e.code == 401 || e.code == 403 -> {
                        val altProviderIdx = (targetIdx + 1 until targets.size).firstOrNull {
                            targets[it].provider != target.provider
                        }
                        if (altProviderIdx != null) {
                            val next = targets[altProviderIdx]
                            _llmEvents.tryEmit("Auth error HTTP ${e.code} on ${target.label} — switching to ${next.label}")
                            targetIdx = altProviderIdx
                            sameTarget429Hits = 0
                        } else {
                            throw IOException(
                                "Authentication failed for ${target.provider.displayName} (HTTP ${e.code}). Check your API key in Settings.",
                                e
                            )
                        }
                    }

                    e.code == 400 || e.code == 404 || e.code == 503 -> {
                        if (targetIdx + 1 < targets.size) {
                            val next = targets[targetIdx + 1]
                            _llmEvents.tryEmit("HTTP ${e.code} on ${target.model} — switching to ${next.label}")
                            targetIdx++
                            sameTarget429Hits = 0
                        } else {
                            throw e
                        }
                    }

                    e.code in 500..599 -> {
                        transientErrors++
                        if (transientErrors <= 3) {
                            val backoffMs = (2000.0 * 2.0.pow(transientErrors - 1)).toLong().coerceAtMost(16_000L)
                            delay(backoffMs)
                        } else if (targetIdx + 1 < targets.size) {
                            targetIdx++
                            transientErrors = 0
                        } else {
                            throw e
                        }
                    }

                    else -> throw e
                }
            } catch (e: IOException) {
                lastError = e
                transientErrors++
                if (transientErrors <= 3) {
                    delay((1500L * transientErrors).coerceAtMost(8_000L))
                } else {
                    throw e
                }
            }
        }

        throw lastError ?: IOException("All configured AI models failed.")
    }

    private suspend fun waitWithCountdown(waitSec: Int, attempt: Int, activeLabel: String) {
        try {
            for (sec in waitSec downTo 1) {
                _rateLimitState.value = RateLimitCountdownState(
                    isWaiting = true,
                    remainingSeconds = sec,
                    totalWaitSeconds = waitSec,
                    attempt = attempt,
                    maxAttempts = AdaptiveRateLimiter.MAX_RETRIES,
                    activeModelLabel = activeLabel,
                    statusMessage = "Rate limit cooldown — retrying in ${sec}s (attempt $attempt/${AdaptiveRateLimiter.MAX_RETRIES})"
                )
                delay(1_000L)
            }
        } finally {
            _rateLimitState.value = RateLimitCountdownState(activeModelLabel = activeLabel)
        }
    }

    private fun invokeSingleTarget(
        target: LlmTarget,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): RawLlmResponse {
        return when (target.provider) {
            AiProvider.GEMINI -> callGeminiSingle(target.apiKey, target.model, systemPrompt, userPrompt, temperature)
            AiProvider.CLAUDE -> callClaudeSingle(target.apiKey, target.model, systemPrompt, userPrompt, temperature)
        }
    }

    private fun executeHttpSingle(request: Request): String {
        okHttpClient.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (resp.isSuccessful) return bodyStr
            throw HttpStatusException(
                code = resp.code,
                retryAfterHeader = resp.header("Retry-After"),
                rawBody = bodyStr,
                message = "HTTP ${resp.code}: ${bodyStr.take(260)}"
            )
        }
    }

    private fun callGeminiSingle(
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): RawLlmResponse {
        val cleanModel = model.trim().removePrefix("models/")
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey"
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", temperature)
                    .put("maxOutputTokens", 8192)
                    .put("responseMimeType", "application/json")
            )
        }

        val respBody = executeHttpSingle(
            Request.Builder()
                .url(url)
                .post(body.toString().toRequestBody(jsonMediaType))
                .build()
        )

        val root = JSONObject(respBody)
        val text = extractGeminiResponseText(root)
        if (text.isBlank()) {
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            val finishReason = root.optJSONArray("candidates")?.optJSONObject(0)?.optString("finishReason").orEmpty()
            val detail = listOf(blockReason, finishReason).filter { it.isNotBlank() }.joinToString(", ")
            throw IOException(
                "Gemini ($cleanModel) returned an empty response" +
                    if (detail.isNotBlank()) " ($detail)." else "."
            )
        }

        val usage = root.optJSONObject("usageMetadata")
        val inTok = usage?.optInt("promptTokenCount", estimateTokens(systemPrompt + userPrompt))
            ?: estimateTokens(systemPrompt + userPrompt)
        val outTok = usage?.optInt("candidatesTokenCount", estimateTokens(text))
            ?: estimateTokens(text)
        val cost = AiProvider.GEMINI.estimateCostUsd(inTok, outTok)
        return RawLlmResponse(text, inTok, outTok, cost, AiProvider.GEMINI, cleanModel)
    }

    private fun callClaudeSingle(
        apiKey: String,
        model: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double
    ): RawLlmResponse {
        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 4096)
            put("temperature", temperature)
            put("system", systemPrompt)
            put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", userPrompt)
                )
            )
        }

        val respBody = executeHttpSingle(
            Request.Builder()
                .url("https://api.anthropic.com/v1/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .header("content-type", "application/json")
                .post(body.toString().toRequestBody(jsonMediaType))
                .build()
        )

        val root = JSONObject(respBody)
        val text = extractClaudeResponseText(root)
        if (text.isBlank()) {
            throw IOException("Claude ($model) returned an empty response.")
        }
        val usage = root.optJSONObject("usage")
        val inTok = usage?.optInt("input_tokens", estimateTokens(systemPrompt + userPrompt))
            ?: estimateTokens(systemPrompt + userPrompt)
        val outTok = usage?.optInt("output_tokens", estimateTokens(text))
            ?: estimateTokens(text)
        val cost = AiProvider.CLAUDE.estimateCostUsd(inTok, outTok)
        return RawLlmResponse(text, inTok, outTok, cost, AiProvider.CLAUDE, model)
    }

    internal fun extractGeminiResponseText(root: JSONObject): String {
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: return ""

        val nonThoughtParts = mutableListOf<String>()
        val fallbackParts = mutableListOf<String>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val partText = part.optString("text")
            if (partText.isBlank()) continue
            fallbackParts.add(partText)
            if (!part.optBoolean("thought", false)) {
                nonThoughtParts.add(partText)
            }
        }
        return (if (nonThoughtParts.isNotEmpty()) nonThoughtParts else fallbackParts)
            .joinToString("\n")
            .trim()
    }

    internal fun extractClaudeResponseText(root: JSONObject): String {
        val contentArr = root.optJSONArray("content") ?: return ""
        val textBlocks = mutableListOf<String>()
        for (i in 0 until contentArr.length()) {
            val block = contentArr.optJSONObject(i) ?: continue
            val blockType = block.optString("type")
            if (blockType == "thinking" || blockType == "redacted_thinking") continue
            val blockText = block.optString("text")
            if (blockText.isNotBlank()) textBlocks.add(blockText)
        }
        return textBlocks.joinToString("\n").trim()
    }

    // ==================================================================
    // STRICT JSON PARSERS + REGEX FALLBACKS
    // ==================================================================

    internal fun parseBatchMatchScores(rawText: String, jobs: List<JobDomain>): Map<String, MatchScoreResult> {
        val results = LinkedHashMap<String, MatchScoreResult>()
        val stripped = rawText
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()

        val jsonArray: JSONArray? = runCatching {
            when {
                stripped.startsWith("[") -> JSONArray(stripped)
                else -> {
                    val obj = JSONObject(extractJsonObject(stripped))
                    obj.optJSONArray("results")
                        ?: obj.optJSONArray("scores")
                        ?: obj.optJSONArray("evaluations")
                        ?: obj.optJSONArray("jobs")
                }
            }
        }.getOrNull()

        if (jsonArray != null) {
            for (i in 0 until jsonArray.length()) {
                val item = jsonArray.optJSONObject(i) ?: continue
                val score = item.optInt("score", -1)
                if (score !in 0..10) continue
                val explanation = item.optString("explanation").ifBlank { "Evaluated in batch against active CV." }

                val rawId = item.opt("id")?.toString()?.trim()
                val idxFromId = rawId?.toIntOrNull()
                val matchedJob = when {
                    idxFromId != null && idxFromId in jobs.indices -> jobs[idxFromId]
                    rawId != null -> jobs.firstOrNull { it.dedupKey == rawId }
                    else -> null
                } ?: jobs.getOrNull(i)

                if (matchedJob != null && matchedJob.dedupKey !in results) {
                    results[matchedJob.dedupKey] = MatchScoreResult(
                        score = score.coerceIn(0, 10),
                        explanation = explanation
                    )
                }
            }
        }
        return results
    }

    internal fun parseMatchScore(rawText: String): MatchScoreResult {
        val cleaned = extractJsonObject(rawText)
        runCatching {
            val obj = JSONObject(cleaned)
            val score = obj.optInt("score", -1)
            if (score in 0..10) {
                val explanation = obj.optString("explanation").ifBlank { "Evaluated against active CV." }
                return MatchScoreResult(score = score, explanation = explanation)
            }
        }
        val regexScore = Regex(""""score"\s*:\s*(\d{1,2})""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""\b(\d{1,2})\s*/\s*10\b""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?: 5
        val regexExplanation = Regex(""""explanation"\s*:\s*"([^"]+)"""").find(rawText)?.groupValues?.get(1)
            ?: rawText.take(200).trim().ifBlank { "Score extracted via fallback parser." }
        return MatchScoreResult(score = regexScore.coerceIn(0, 10), explanation = regexExplanation)
    }

    internal fun parseAtsScore(rawText: String): AtsScoreResult {
        val cleaned = extractJsonObject(rawText)
        runCatching {
            val obj = JSONObject(cleaned)
            val score = obj.optInt("atsScore", obj.optInt("ats_score", obj.optInt("score", -1)))
            if (score in 0..100) {
                return AtsScoreResult(
                    atsScore = score,
                    matchedKeywords = obj.optJSONArray("matchedKeywords").toStringList(),
                    missingKeywords = obj.optJSONArray("missingKeywords").toStringList()
                )
            }
        }
        val fallbackScore = Regex("""(\d{1,3})\s*%""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex(""""(?:atsScore|ats_score|score)"\s*:\s*(\d{1,3})""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?: 75
        return AtsScoreResult(atsScore = fallbackScore.coerceIn(0, 100))
    }

    internal fun parseTailoredCv(rawText: String, profile: CvProfile): TailoredCvData {
        val cleaned = extractJsonObject(rawText)
        val offlineFallback = PdfCvExtractor.parseMetadata(profile.rawText)
        val authoritativeName = profile.fullName.trim().ifBlank { offlineFallback.detectedName }
        val authoritativeEmail = profile.email.trim().ifBlank { offlineFallback.detectedEmail }
        val authoritativePhone = profile.phone.trim().ifBlank { offlineFallback.detectedPhone }
        val authoritativeLocation = profile.location.trim().ifBlank { offlineFallback.detectedLocation }
        val authoritativeLinkedin = profile.linkedinUrl.trim().ifBlank { offlineFallback.detectedLinkedin }
        val authoritativeGithub = profile.githubUrl.trim().ifBlank { offlineFallback.detectedGithub }
        val authoritativeHeadline = profile.headline.trim().ifBlank { offlineFallback.detectedHeadline }

        val parsed = runCatching {
            val obj = JSONObject(cleaned)
            val contactObj = obj.optJSONObject("contact_info")
            val contact = ContactInfo(
                name = authoritativeName.ifBlank { contactObj?.optString("name").orEmpty() },
                email = authoritativeEmail.ifBlank { contactObj?.optString("email").orEmpty() },
                phone = authoritativePhone.ifBlank { contactObj?.optString("phone").orEmpty() },
                location = authoritativeLocation.ifBlank { contactObj?.optString("location").orEmpty() },
                linkedin = authoritativeLinkedin.ifBlank { contactObj?.optString("linkedin").orEmpty() },
                github = authoritativeGithub.ifBlank { contactObj?.optString("github").orEmpty() },
                headline = contactObj?.optString("headline").orEmpty().ifBlank { authoritativeHeadline }
            )

            val skillsMap = LinkedHashMap<String, List<String>>()
            when (val skillsVal = obj.opt("skills")) {
                is JSONObject -> {
                    val keys = skillsVal.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val list = skillsVal.optJSONArray(k).toStringList()
                        if (list.isNotEmpty()) skillsMap[k] = list
                    }
                }
                is JSONArray -> {
                    val flat = skillsVal.toStringList()
                    if (flat.isNotEmpty()) skillsMap["Core Skills"] = flat
                }
            }

            val workList = mutableListOf<WorkExperienceItem>()
            obj.optJSONArray("work_experience")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i) ?: continue
                    workList.add(
                        WorkExperienceItem(
                            company = w.optString("company"),
                            role = w.optString("role"),
                            location = w.optString("location"),
                            dates = w.optString("dates"),
                            bullets = w.optJSONArray("bullets").toCleanBulletList()
                        )
                    )
                }
            }

            val projList = mutableListOf<ProjectItem>()
            obj.optJSONArray("projects")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    projList.add(
                        ProjectItem(
                            name = p.optString("name"),
                            techStack = p.optString("techStack").ifBlank { p.optString("tech_stack") },
                            dates = p.optString("dates"),
                            bullets = p.optJSONArray("bullets").toCleanBulletList()
                        )
                    )
                }
            }

            val eduList = mutableListOf<EducationItem>()
            obj.optJSONArray("education")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    eduList.add(
                        EducationItem(
                            institution = e.optString("institution"),
                            degree = e.optString("degree"),
                            location = e.optString("location"),
                            dates = e.optString("dates"),
                            details = e.optString("details")
                        )
                    )
                }
            }
            if (eduList.isEmpty() && profile.educationSummary.isNotBlank()) {
                eduList.add(EducationItem(institution = profile.educationSummary, degree = ""))
            }

            val certs = obj.optJSONArray("certifications").toStringList().ifEmpty {
                profile.certificationsSummary.split("\n", ",").map { it.trim() }.filter { it.isNotBlank() }
            }

            val parsedCv = TailoredCvData(
                contactInfo = contact,
                professionalSummary = obj.optString("professional_summary"),
                skills = skillsMap,
                workExperience = workList,
                projects = projList,
                education = eduList,
                certifications = certs
            )
            if (parsedCv.professionalSummary.isBlank() &&
                parsedCv.workExperience.isEmpty() &&
                parsedCv.projects.isEmpty() &&
                parsedCv.skills.isEmpty()
            ) {
                throw IllegalStateException("AI returned an empty tailored resume structure.")
            }
            parsedCv
        }.getOrElse { err ->
            throw IllegalStateException(
                "Could not parse tailored resume JSON from AI response: ${err.message ?: "invalid JSON"}.",
                err
            )
        }
        return parsed
    }

    internal fun parseCoverLetter(
        rawText: String,
        profile: CvProfile,
        job: JobDomain,
        today: String
    ): TailoredCoverLetterData {
        val cleaned = extractJsonObject(rawText)
        return runCatching {
            val obj = JSONObject(cleaned)
            val result = TailoredCoverLetterData(
                recipientName = obj.optString("recipient_name").ifBlank { "Hiring Manager" },
                companyName = obj.optString("company_name").ifBlank { job.company },
                date = obj.optString("date").ifBlank { today },
                subject = obj.optString("subject").ifBlank { "Application for ${job.title}" },
                salutation = obj.optString("salutation").ifBlank { "Dear Hiring Manager," },
                openingParagraph = obj.optString("opening_paragraph"),
                bodyParagraphs = obj.optJSONArray("body_paragraphs").toStringList(),
                closingParagraph = obj.optString("closing_paragraph"),
                signOff = obj.optString("sign_off").ifBlank { "Sincerely," },
                senderName = obj.optString("sender_name").ifBlank { profile.fullName }
            )
            if (result.openingParagraph.isBlank() && result.bodyParagraphs.isEmpty()) {
                throw IllegalStateException("AI returned empty cover letter paragraphs.")
            }
            result
        }.getOrElse { err ->
            throw IllegalStateException(
                "Could not parse cover letter JSON from AI response: ${err.message ?: "invalid JSON"}.",
                err
            )
        }
    }

    private fun extractJsonObject(raw: String): String {
        val stripped = raw
            .replace(Regex("```(?:json)?", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val start = stripped.indexOf('{')
        if (start < 0) return stripped

        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until stripped.length) {
            val ch = stripped[i]
            when {
                escaped -> escaped = false
                ch == '\\' && inString -> escaped = true
                ch == '"' -> inString = !inString
                !inString && ch == '{' -> depth++
                !inString && ch == '}' -> {
                    depth--
                    if (depth == 0) {
                        return stripped.substring(start, i + 1)
                    }
                }
            }
        }
        val end = stripped.lastIndexOf('}')
        return if (end > start) stripped.substring(start, end + 1) else stripped
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { idx ->
            optString(idx)?.trim()?.takeIf { it.isNotBlank() }
        }
    }

    private fun JSONArray?.toCleanBulletList(): List<String> {
        return toStringList().mapNotNull { raw ->
            raw.replace(Regex("""^(?:[•·▪◦●►▸\-*]+|\d+[.)])\s*"""), "")
                .trim()
                .takeIf { it.isNotBlank() }
        }
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private class HttpStatusException(
        val code: Int,
        val retryAfterHeader: String?,
        val rawBody: String,
        message: String
    ) : IOException(message)
}
