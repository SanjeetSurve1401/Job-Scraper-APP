package com.example.domain.pipeline

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.ai.BudgetExceededException
import com.example.data.ai.MissingApiKeyException
import com.example.data.ai.RateLimitExhaustedException
import com.example.data.ai.UnifiedLlmClient
import com.example.data.prefs.AppPreferences
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.scraper.LinkedInScraper
import com.example.domain.engine.JobVerifier
import com.example.domain.engine.OfflineKeywordMatcher
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineProgress
import com.example.domain.model.PipelineStage
import com.example.domain.model.SearchConfig
import com.example.domain.model.TokenUsage
import com.example.worker.JobPulsePipelineWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext
import kotlin.math.max

@Singleton
class PipelineOrchestrator @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val linkedInScraper: LinkedInScraper,
    private val glassdoorScraper: GlassdoorScraper,
    private val llmClient: UnifiedLlmClient,
    private val repository: JobPulseRepository,
    private val appPreferences: AppPreferences
) {
    private val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _progress = MutableStateFlow(PipelineProgress())
    val progress: StateFlow<PipelineProgress> = _progress.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var paused: Boolean = false

    @Volatile
    private var cancelRequested: Boolean = false

    init {
        // Stream live 1-second HTTP 429 cooldown ticks into PipelineProgress
        pipelineScope.launch {
            llmClient.rateLimitState.collect { rl ->
                _progress.update { current ->
                    if (!current.isRunning && rl.remainingSeconds == 0) {
                        current
                    } else {
                        current.copy(
                            rateLimitCountdownSec = rl.remainingSeconds,
                            rateLimitTotalWaitSec = rl.totalWaitSeconds,
                            rateLimitAttempt = rl.attempt,
                            rateLimitMaxAttempts = rl.maxAttempts,
                            activeModelLabel = rl.activeModelLabel.ifBlank { current.activeModelLabel }
                        )
                    }
                }
            }
        }

        // Stream failover & pacing events directly into the monospace Live Execution Log
        pipelineScope.launch {
            llmClient.llmEvents.collect { event ->
                _progress.update { current ->
                    if (!current.isRunning) {
                        current
                    } else {
                        current.copy(recentLogs = appendLog(current.recentLogs, event))
                    }
                }
            }
        }
    }

    fun pause() {
        paused = true
        val msg = "Paused by user — tap Resume to continue"
        _progress.update {
            it.copy(
                isPaused = true,
                message = msg,
                recentLogs = appendLog(it.recentLogs, msg)
            )
        }
    }

    fun resume() {
        paused = false
        val msg = "Resumed pipeline execution..."
        _progress.update {
            it.copy(
                isPaused = false,
                actionHint = if (it.actionHint == ACTION_RATE_LIMITED) "" else it.actionHint,
                stage = if (it.stage == PipelineStage.RATE_LIMITED_PAUSED) PipelineStage.SCORING else it.stage,
                message = msg,
                recentLogs = appendLog(it.recentLogs, msg)
            )
        }
    }

    fun requestCancel() {
        cancelRequested = true
        paused = false
        activeJob?.cancel()
        activeJob = null
        val msg = "Pipeline cancelled by user. All previously scraped & scored jobs remain saved."
        _progress.update {
            if (it.isRunning) {
                it.copy(
                    stage = PipelineStage.CANCELLED,
                    isRunning = false,
                    isPaused = false,
                    rateLimitCountdownSec = 0,
                    actionHint = "",
                    message = msg,
                    recentLogs = appendLog(it.recentLogs, msg)
                )
            } else {
                it
            }
        }
        postProgressNotification(_progress.value)
    }

    fun isPaused(): Boolean = paused

    fun markImmediateError(message: String, actionHint: String = "") {
        _progress.value = PipelineProgress(
            stage = PipelineStage.FAILED,
            message = message,
            progressFraction = 0f,
            isRunning = false,
            isPaused = false,
            recentLogs = listOf(formatLog(message)),
            actionHint = actionHint
        )
    }

    /**
     * Launches Mode 1 (Full Scrape -> Verify -> Batch Score -> Save -> Optional Tailor) directly in the
     * singleton IO coroutine scope so it begins executing instantaneously on every Android OEM.
     */
    fun launchFullScrapeInBackground(
        config: SearchConfig,
        onFinished: () -> Unit = {}
    ) {
        if (_progress.value.isRunning || activeJob?.isActive == true) return
        cancelRequested = false
        paused = false

        val sourceNames = config.sources.joinToString(" & ") { it.displayName }
        val modeTag = when {
            config.useAiScoring -> "AI Match"
            config.autoTailorRecommended -> "Offline Match + Auto-Tailor (>6)"
            else -> "Offline Match (0 AI calls)"
        }
        val initMsg = "Starting $sourceNames scrape [$modeTag] for '${config.targetRole}' in '${config.location}'..."
        _progress.value = PipelineProgress(
            stage = PipelineStage.SCRAPING,
            message = initMsg,
            progressFraction = 0.08f,
            targetRecommended = config.limit,
            isRunning = true,
            isPaused = false,
            recentLogs = listOf(formatLog(initMsg))
        )
        postProgressNotification(_progress.value)

        activeJob = pipelineScope.launch {
            try {
                runFullScrapePipeline(config) { p ->
                    postProgressNotification(p)
                }
            } finally {
                if (_progress.value.isRunning) {
                    _progress.update {
                        it.copy(isRunning = false, isPaused = false, rateLimitCountdownSec = 0)
                    }
                }
                onFinished()
            }
        }
    }

    /**
     * Launches Mode 2 (Match-Only Re-Evaluation) directly in the singleton IO coroutine scope.
     */
    fun launchMatchOnlyInBackground(
        forceRescoreAll: Boolean = false,
        onFinished: () -> Unit = {}
    ) {
        if (_progress.value.isRunning || activeJob?.isActive == true) return
        cancelRequested = false
        paused = false

        val initMsg = "Starting batched Match-Only evaluation on saved jobs..."
        _progress.value = PipelineProgress(
            stage = PipelineStage.SCORING,
            message = initMsg,
            progressFraction = 0.04f,
            isRunning = true,
            isPaused = false,
            recentLogs = listOf(formatLog(initMsg))
        )
        postProgressNotification(_progress.value)

        activeJob = pipelineScope.launch {
            try {
                runMatchOnlyReEvaluation(forceRescoreAll) { p ->
                    postProgressNotification(p)
                }
            } finally {
                if (_progress.value.isRunning) {
                    _progress.update {
                        it.copy(isRunning = false, isPaused = false, rateLimitCountdownSec = 0)
                    }
                }
                onFinished()
            }
        }
    }

    /**
     * Tailors existing Recommended (>6) jobs that do not yet have complete bundles in the Vault.
     */
    fun launchTailorRecommendedInBackground(
        limit: Int = 15,
        onFinished: () -> Unit = {}
    ) {
        if (_progress.value.isRunning || activeJob?.isActive == true) return
        cancelRequested = false
        paused = false

        val initMsg = "Preparing AI Tailored Resumes for pending Recommended (>6) jobs..."
        _progress.value = PipelineProgress(
            stage = PipelineStage.TAILORING,
            message = initMsg,
            progressFraction = 0.08f,
            targetRecommended = limit,
            isRunning = true,
            isPaused = false,
            recentLogs = listOf(formatLog(initMsg))
        )
        postProgressNotification(_progress.value)

        activeJob = pipelineScope.launch {
            try {
                runTailorRecommendedOnly(limit) { p ->
                    postProgressNotification(p)
                }
            } finally {
                if (_progress.value.isRunning) {
                    _progress.update {
                        it.copy(isRunning = false, isPaused = false, rateLimitCountdownSec = 0)
                    }
                }
                onFinished()
            }
        }
    }

    /**
     * Mode 1: Full Scrape -> Verify -> Batch Score (4-5 jobs/call) -> Save -> (Optional) Tailor Pipeline
     * On persistent HTTP 429 after all retries & failovers, persists all pending jobs and pauses cleanly
     * at the exact current batch/job so the user can Resume without losing progress.
     */
    suspend fun runFullScrapePipeline(
        config: SearchConfig,
        onProgressNotify: suspend (PipelineProgress) -> Unit = {}
    ): PipelineProgress {
        cancelRequested = false
        paused = false

        val activeCv = repository.getActiveCvOnce()
        if ((config.useAiScoring || config.autoTailorRecommended) && activeCv == null) {
            return failAndPublish(
                "Upload or create an active CV profile first in the CV tab.",
                onProgressNotify,
                actionHint = ACTION_MISSING_CV
            )
        }

        val settings = appPreferences.getSettingsOnce()
        val verifier = JobVerifier(
            strictQaIsolation = settings.strictQaIsolation,
            customCityAliases = settings.customCityAliases
        )
        val cvText = activeCv?.buildAugmentedCvText().orEmpty()
        val currentEvalHash = if (config.useAiScoring) {
            activeCv!!.cvHash
        } else {
            "offline:${activeCv?.cvHash ?: "role"}"
        }

        var pageIndex = 0
        var pageNum = 1
        var totalScraped = 0
        var totalVerified = 0
        var totalScored = 0
        var recommendedCount = 0 // Strictly counts NEW >6 matches discovered in this run
        var tailoredCount = 0
        var skippedCached = 0
        var consecutiveEmptyPages = 0
        var sessionTokens = TokenUsage()
        val maxRawScrapedSafety = 500
        val maxConsecutiveEmptyPages = 3
        val maxPagesSafety = 30
        val seenThisRun = mutableSetOf<String>()
        var lastScraperNotes = ""
        val cachedRecommendedToTailor = LinkedHashMap<String, JobDomain>()
        val tailoredKeysThisRun = mutableSetOf<String>()
        val tailorErrors = mutableListOf<String>()

        // Preload already-evaluated dedupKeys directly from MongoDB (when enabled) or local Room
        // so LinkedIn skips redundant JD HTTP fetches without loading full documents into RAM
        val existingCachedKeys = if (config.forceRescore) {
            emptySet()
        } else {
            val hashesToCheck = buildList {
                if (activeCv != null) add(activeCv.cvHash)
                if (!config.useAiScoring) add(currentEvalHash)
            }
            repository.getCachedDedupKeysForCv(hashesToCheck)
        }

        fun computeGoalStageProgress(stageWeight: Float): Float {
            val goalRatio = recommendedCount.toFloat() / config.limit.coerceAtLeast(1)
            val scanRatio = (totalScraped.toFloat() / maxRawScrapedSafety.toFloat()) * 0.85f
            val overall = max(goalRatio, scanRatio).coerceIn(0f, 0.92f)
            return (overall * 0.72f + stageWeight * 0.28f).coerceIn(0.06f, 0.96f)
        }

        val modeLabel = when {
            config.useAiScoring -> "AI Match"
            config.autoTailorRecommended -> "Offline Match + AI Tailored Resume"
            else -> "Offline Match • 0 AI calls"
        }
        publish(
            _progress.value.copy(
                stage = PipelineStage.SCRAPING,
                message = "Hunting for ${config.limit} new >6 matches ($modeLabel)...",
                progressFraction = 0.08f,
                currentIteration = 1,
                maxIterations = maxPagesSafety,
                targetRecommended = config.limit,
                isRunning = true,
                isPaused = false,
                actionHint = ""
            ),
            onProgressNotify
        )

        try {
            while (
                recommendedCount < config.limit &&
                totalScraped < maxRawScrapedSafety &&
                consecutiveEmptyPages < maxConsecutiveEmptyPages &&
                pageIndex < maxPagesSafety
            ) {
                checkPauseAndCancel()
                val currentPageDisplay = pageIndex + 1
                val linkedInOffset = if (pageIndex <= 1) 0 else (pageIndex - 1) * 25
                val knownKeysSnapshot = HashSet<String>(seenThisRun.size + existingCachedKeys.size).apply {
                    addAll(seenThisRun)
                    addAll(existingCachedKeys)
                }

                // Stage 1: Scrape
                publish(
                    _progress.value.copy(
                        stage = PipelineStage.SCRAPING,
                        currentIteration = currentPageDisplay,
                        targetRecommended = config.limit,
                        scrapedCount = totalScraped,
                        verifiedCount = totalVerified,
                        scoredCount = totalScored,
                        recommendedCount = recommendedCount,
                        skippedCachedCount = skippedCached,
                        message = "Page $currentPageDisplay: scanning job boards (found $recommendedCount/${config.limit} new >6 matches, $totalScraped scanned)...",
                        progressFraction = computeGoalStageProgress(0.22f)
                    ),
                    onProgressNotify
                )

                val batchResults = coroutineScope {
                    val tasks = buildList {
                        if (JobSource.LINKEDIN in config.sources) {
                            add(
                                async {
                                    linkedInScraper.scrapeJobs(
                                        keywords = config.targetRole,
                                        location = config.location,
                                        limit = 25,
                                        startOffset = linkedInOffset,
                                        pageIndex = pageIndex,
                                        knownDedupKeys = knownKeysSnapshot,
                                        onStatus = { status -> appendLiveLog(status) }
                                    )
                                }
                            )
                        }
                        if (JobSource.GLASSDOOR in config.sources) {
                            add(
                                async {
                                    glassdoorScraper.scrapeJobs(
                                        keywords = config.targetRole,
                                        location = config.location,
                                        pageNum = pageNum,
                                        limit = 25,
                                        onStatus = { status -> appendLiveLog(status) }
                                    )
                                }
                            )
                        }
                    }
                    tasks.awaitAll()
                }

                val mergedMap = LinkedHashMap<String, JobDomain>()
                batchResults.forEach { res ->
                    res.jobs.forEach { job ->
                        val prev = mergedMap[job.dedupKey]
                        if (prev != null) {
                            mergedMap[job.dedupKey] = prev.copy(
                                sources = (prev.sources + job.sources).distinct(),
                                aboutJob = if (job.aboutJob.length > prev.aboutJob.length) job.aboutJob else prev.aboutJob,
                                salary = prev.salary.ifBlank { job.salary }
                            )
                        } else {
                            mergedMap[job.dedupKey] = job
                        }
                    }
                }

                val rawJobs = mergedMap.values.filter { seenThisRun.add(it.dedupKey) }
                val rawFetched = rawJobs.size
                totalScraped += rawFetched
                lastScraperNotes = batchResults.joinToString(" | ") { it.note }

                if (rawFetched == 0) {
                    consecutiveEmptyPages++
                    publish(
                        _progress.value.copy(
                            scrapedCount = totalScraped,
                            progressFraction = computeGoalStageProgress(0.28f),
                            message = "Page $currentPageDisplay returned 0 unseen jobs (empty $consecutiveEmptyPages/$maxConsecutiveEmptyPages) — advancing..."
                        ),
                        onProgressNotify
                    )
                    pageIndex++
                    pageNum++
                    continue
                }
                consecutiveEmptyPages = 0

                // Stage 2: 3-Gate Verification
                publish(
                    _progress.value.copy(
                        stage = PipelineStage.VERIFYING,
                        scrapedCount = totalScraped,
                        progressFraction = computeGoalStageProgress(0.45f),
                        message = "Verifying $rawFetched scraped jobs through 3-gate engine..."
                    ),
                    onProgressNotify
                )

                val verifiedJobs = rawJobs.mapNotNull { job ->
                    val vr = verifier.verify(job, config.targetRole, config.location, config.experience)
                    if (vr.passed) {
                        job.copy(verifiedPassed = true, verificationNote = vr.reason)
                    } else null
                }
                totalVerified += verifiedJobs.size

                publish(
                    _progress.value.copy(
                        stage = PipelineStage.VERIFYING,
                        scrapedCount = totalScraped,
                        verifiedCount = totalVerified,
                        progressFraction = computeGoalStageProgress(0.55f),
                        message = "3-Gate Verifier passed ${verifiedJobs.size}/$rawFetched jobs on page $currentPageDisplay."
                    ),
                    onProgressNotify
                )

                if (verifiedJobs.isEmpty()) {
                    pageIndex++
                    pageNum++
                    continue
                }

                // Separate already-evaluated cache hits from uncached jobs (cached hits do NOT count toward new >6 goal)
                val uncachedJobs = mutableListOf<JobDomain>()
                for (job in verifiedJobs) {
                    val cached = repository.getJobByDedupKey(job.dedupKey)
                    val alreadyHasValidAiScore = cached != null &&
                        cached.matchScore != null &&
                        activeCv != null &&
                        cached.cvHashAtEval == activeCv.cvHash
                    val alreadyHasOfflineScore = !config.useAiScoring &&
                        cached != null &&
                        cached.matchScore != null &&
                        cached.cvHashAtEval == currentEvalHash

                    if (!config.forceRescore && (alreadyHasValidAiScore || alreadyHasOfflineScore)) {
                        skippedCached++
                        val mergedCached = repository.upsertMergingSources(job)
                        if (config.autoTailorRecommended &&
                            activeCv != null &&
                            mergedCached.isRecommended &&
                            !repository.hasCompleteBundle(mergedCached) &&
                            mergedCached.dedupKey !in tailoredKeysThisRun
                        ) {
                            cachedRecommendedToTailor[mergedCached.dedupKey] = mergedCached
                        }
                        publish(
                            _progress.value.copy(
                                skippedCachedCount = skippedCached,
                                recommendedCount = recommendedCount,
                                verifiedCount = totalVerified,
                                progressFraction = computeGoalStageProgress(0.60f),
                                message = "Skipped previously saved job: ${job.title} (${cached.matchScore}/10)"
                            ),
                            onProgressNotify
                        )
                    } else {
                        uncachedJobs.add(job)
                    }
                }

                if (uncachedJobs.isEmpty()) {
                    pageIndex++
                    pageNum++
                    continue
                }

                if (!config.useAiScoring) {
                    // OFFLINE MATCH MODE: Free local keyword scoring (0 AI scoring calls), with optional AI Auto-Tailor (>6)
                    val totalToScore = uncachedJobs.size.coerceAtLeast(1)
                    val offlineRecommendedToTailor = mutableListOf<JobDomain>()
                    for ((idx, job) in uncachedJobs.withIndex()) {
                        checkPauseAndCancel()
                        if (recommendedCount >= config.limit) break

                        val scoreWeight = 0.62f + (0.18f * ((idx + 1).toFloat() / totalToScore))
                        publish(
                            _progress.value.copy(
                                stage = PipelineStage.SCORING,
                                scrapedCount = totalScraped,
                                verifiedCount = totalVerified,
                                scoredCount = totalScored,
                                recommendedCount = recommendedCount,
                                skippedCachedCount = skippedCached,
                                progressFraction = computeGoalStageProgress(scoreWeight),
                                message = "Offline keyword matching (${idx + 1}/$totalToScore): ${job.title} @ ${job.company}..."
                            ),
                            onProgressNotify
                        )

                        val scoreResult = OfflineKeywordMatcher.scoreJob(cvText, job, config.targetRole)
                        totalScored++
                        val isRec = scoreResult.score > 6
                        val evaluatedJob = job.copy(
                            matchScore = scoreResult.score,
                            matchExplanation = scoreResult.explanation,
                            isRecommended = isRec,
                            cvHashAtEval = currentEvalHash,
                            inputTokens = 0,
                            outputTokens = 0,
                            costUsd = 0.0
                        )

                        val saveWeight = 0.82f + (0.14f * ((idx + 1).toFloat() / totalToScore))
                        publish(
                            _progress.value.copy(
                                stage = PipelineStage.SAVING,
                                scoredCount = totalScored,
                                recommendedCount = if (isRec) recommendedCount + 1 else recommendedCount,
                                progressFraction = computeGoalStageProgress(saveWeight),
                                message = "Saved ${job.title} @ ${job.company} (${scoreResult.score}/10 offline)"
                            ),
                            onProgressNotify
                        )
                        val savedJob = repository.upsertMergingSources(evaluatedJob)
                        if (isRec) {
                            recommendedCount++
                            if (config.autoTailorRecommended && activeCv != null && recommendedCount <= config.limit) {
                                offlineRecommendedToTailor.add(savedJob)
                            }
                        }
                    }

                    // If Auto-Tailor Recommended (>6) is ON, generate Tailored CV & Cover Letter kits with 429 protection
                    if (config.autoTailorRecommended && activeCv != null && offlineRecommendedToTailor.isNotEmpty()) {
                        val batchOutcome = tailorRecommendedBatch(
                            jobs = offlineRecommendedToTailor,
                            activeCv = activeCv,
                            alreadyTailoredKeys = tailoredKeysThisRun,
                            onProgressNotify = onProgressNotify
                        )
                        tailoredCount += batchOutcome.tailoredCount
                        sessionTokens += batchOutcome.addedTokens
                        tailorErrors.addAll(batchOutcome.errors)
                    }
                } else {
                    // AI MODE: Batch AI Scoring (4-5 jobs per API call to cut rate limits by up to 5x!)
                    val chunks = uncachedJobs.chunked(SCORE_BATCH_SIZE)
                    val totalChunks = chunks.size.coerceAtLeast(1)
                    for ((chunkIdx, chunk) in chunks.withIndex()) {
                        if (recommendedCount >= config.limit) break

                        var batchScores: Map<String, com.example.domain.model.MatchScoreResult>
                        val chunkScoreProgress = 0.54f + (0.26f * ((chunkIdx + 0.5f) / totalChunks))
                        while (true) {
                            checkPauseAndCancel()
                            publish(
                                _progress.value.copy(
                                    stage = PipelineStage.SCORING,
                                    isPaused = false,
                                    actionHint = "",
                                    scrapedCount = totalScraped,
                                    verifiedCount = totalVerified,
                                    scoredCount = totalScored,
                                    recommendedCount = recommendedCount,
                                    skippedCachedCount = skippedCached,
                                    sessionTokens = sessionTokens,
                                    progressFraction = chunkScoreProgress.coerceIn(0.54f, 0.80f),
                                    message = "Batch scoring ${chunk.size} job(s) (${chunkIdx + 1}/$totalChunks) in 1 AI request..."
                                ),
                                onProgressNotify
                            )

                            try {
                                batchScores = llmClient.getBatchMatchScores(cvText, chunk)
                                break
                            } catch (e: RateLimitExhaustedException) {
                                val remainingUnsaved = chunks.drop(chunkIdx).flatten()
                                remainingUnsaved.forEach { repository.upsertMergingSources(it) }
                                pauseForRateLimit(
                                    reason = e.message ?: "Rate limit reached after 5 retries.",
                                    savedCount = remainingUnsaved.size,
                                    onProgressNotify = onProgressNotify
                                )
                                checkPauseAndCancel()
                            }
                        }

                        // Stage 4: Save (0.82 -> 0.94)
                        val chunkRecommendedToTailor = mutableListOf<JobDomain>()
                        for ((jobInChunkIdx, job) in chunk.withIndex()) {
                            val scoreResult = batchScores[job.dedupKey] ?: continue
                            sessionTokens += TokenUsage(scoreResult.inputTokens, scoreResult.outputTokens, scoreResult.costUsd)
                            totalScored++

                            val isRec = scoreResult.score > 6
                            val evaluatedJob = job.copy(
                                matchScore = scoreResult.score,
                                matchExplanation = scoreResult.explanation,
                                isRecommended = isRec,
                                cvHashAtEval = currentEvalHash,
                                inputTokens = scoreResult.inputTokens,
                                outputTokens = scoreResult.outputTokens,
                                costUsd = scoreResult.costUsd
                            )

                            val saveFraction = 0.82f + (0.10f * ((jobInChunkIdx + 1).toFloat() / chunk.size.coerceAtLeast(1)))
                            publish(
                                _progress.value.copy(
                                    stage = PipelineStage.SAVING,
                                    scoredCount = totalScored,
                                    recommendedCount = if (isRec) recommendedCount + 1 else recommendedCount,
                                    sessionTokens = sessionTokens,
                                    progressFraction = saveFraction.coerceIn(0.82f, 0.94f),
                                    message = "Saved ${job.title} @ ${job.company} (${scoreResult.score}/10)"
                                ),
                                onProgressNotify
                            )
                            val savedJob = repository.upsertMergingSources(evaluatedJob)
                            if (isRec) {
                                recommendedCount++
                                if (config.autoTailorRecommended && recommendedCount <= config.limit) {
                                    chunkRecommendedToTailor.add(savedJob)
                                }
                            }
                        }

                        // Tailor recommended jobs with graceful pause-and-resume protection on 429
                        if (config.autoTailorRecommended && activeCv != null && chunkRecommendedToTailor.isNotEmpty()) {
                            val remainingUnsaved = chunks.drop(chunkIdx + 1).flatten()
                            val batchOutcome = tailorRecommendedBatch(
                                jobs = chunkRecommendedToTailor,
                                activeCv = activeCv,
                                alreadyTailoredKeys = tailoredKeysThisRun,
                                pendingUnsavedJobsFor429 = remainingUnsaved,
                                onProgressNotify = onProgressNotify
                            )
                            tailoredCount += batchOutcome.tailoredCount
                            sessionTokens += batchOutcome.addedTokens
                            tailorErrors.addAll(batchOutcome.errors)
                        }
                    }
                }

                pageIndex++
                pageNum++
            }

            // If Auto-Tailor Recommended (>6) is ON and we still have quota (e.g. previously scraped cached jobs),
            // tailor cached/existing recommended matches that do not yet have complete Vault kits.
            if (config.autoTailorRecommended && activeCv != null && tailoredCount < config.limit) {
                val remainingQuota = (config.limit - tailoredCount).coerceAtLeast(0)
                val backfillMap = LinkedHashMap<String, JobDomain>()
                cachedRecommendedToTailor.values
                    .filter { it.dedupKey !in tailoredKeysThisRun && !repository.hasCompleteBundle(it) }
                    .forEach { backfillMap[it.dedupKey] = it }
                if (backfillMap.size < remainingQuota) {
                    repository.getUntailoredRecommendedJobs(remainingQuota)
                        .filter { it.dedupKey !in tailoredKeysThisRun }
                        .forEach { backfillMap.putIfAbsent(it.dedupKey, it) }
                }
                val backfillList = backfillMap.values.take(remainingQuota)
                if (backfillList.isNotEmpty()) {
                    val batchOutcome = tailorRecommendedBatch(
                        jobs = backfillList,
                        activeCv = activeCv,
                        alreadyTailoredKeys = tailoredKeysThisRun,
                        onProgressNotify = onProgressNotify
                    )
                    tailoredCount += batchOutcome.tailoredCount
                    sessionTokens += batchOutcome.addedTokens
                    tailorErrors.addAll(batchOutcome.errors)
                }
            }

            if (config.autoTailorRecommended && tailoredCount == 0 && tailorErrors.isNotEmpty()) {
                return failAndPublish(
                    "AI Tailored Resume failed: ${tailorErrors.first()}",
                    onProgressNotify
                )
            }

            val tailoredNote = if (config.autoTailorRecommended) {
                if (tailoredCount > 0) " Generated $tailoredCount tailored resume kit(s) — open Vault to view."
                else " No untailored >6 matches needed generation."
            } else {
                ""
            }

            val summaryMessage = when {
                totalScraped == 0 && tailoredCount == 0 && lastScraperNotes.isNotBlank() ->
                    "No jobs fetched ($lastScraperNotes)"
                tailoredCount > 0 && recommendedCount == 0 ->
                    "Completed:$tailoredNote ($skippedCached cached)."
                totalVerified == 0 && totalScraped > 0 && tailoredCount == 0 ->
                    "Scanned $totalScraped jobs, but 0 passed 3-gate verification for '${config.targetRole}' in '${config.location}' (${config.experience})."
                recommendedCount >= config.limit ->
                    "Completed: found $recommendedCount/${config.limit} new Recommended (>6) jobs (scanned $totalScraped listings, $totalVerified verified, $skippedCached cached).$tailoredNote"
                totalScraped >= maxRawScrapedSafety ->
                    "Reached 500-job scan cap: found $recommendedCount/${config.limit} new Recommended (>6) jobs ($totalVerified verified, $skippedCached cached).$tailoredNote"
                consecutiveEmptyPages >= maxConsecutiveEmptyPages ->
                    "Job boards reached end after $maxConsecutiveEmptyPages empty pages: found $recommendedCount/${config.limit} new Recommended (>6) jobs from $totalScraped scanned.$tailoredNote"
                else ->
                    "Completed: found $recommendedCount/${config.limit} new Recommended (>6) jobs ($totalScored scored, $skippedCached cached).$tailoredNote"
            }

            val doneState = _progress.value.copy(
                stage = PipelineStage.COMPLETED,
                progressFraction = 1f,
                scrapedCount = totalScraped,
                verifiedCount = totalVerified,
                scoredCount = totalScored,
                recommendedCount = recommendedCount,
                targetRecommended = config.limit,
                tailoredCount = tailoredCount,
                skippedCachedCount = skippedCached,
                sessionTokens = sessionTokens,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = summaryMessage
            )
            publish(doneState, onProgressNotify)
            return doneState
        } catch (e: MissingApiKeyException) {
            return failAndPublish(
                e.message ?: "No AI API key configured. Open Settings to add your key.",
                onProgressNotify,
                actionHint = ACTION_MISSING_API_KEY
            )
        } catch (e: BudgetExceededException) {
            val budgetState = _progress.value.copy(
                stage = PipelineStage.BUDGET_STOPPED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                message = e.message ?: "Budget limit reached — halted safely."
            )
            publish(budgetState, onProgressNotify)
            return budgetState
        } catch (_: CancellationException) {
            val cancelState = _progress.value.copy(
                stage = PipelineStage.CANCELLED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = "Pipeline cancelled by user. Saved progress is preserved."
            )
            publish(cancelState, onProgressNotify)
            return cancelState
        } catch (t: Throwable) {
            return failAndPublish(t.message ?: "Pipeline failed unexpectedly", onProgressNotify)
        }
    }

    suspend fun runTailorRecommendedOnly(
        limit: Int = 15,
        onProgressNotify: suspend (PipelineProgress) -> Unit = {}
    ): PipelineProgress {
        cancelRequested = false
        paused = false

        val activeCv = repository.getActiveCvOnce()
            ?: return failAndPublish(
                "Upload or create an active CV profile first in the CV tab.",
                onProgressNotify,
                actionHint = ACTION_MISSING_CV
            )

        val candidates = repository.getUntailoredRecommendedJobs(limit)
        if (candidates.isEmpty()) {
            val done = _progress.value.copy(
                stage = PipelineStage.COMPLETED,
                progressFraction = 1f,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = "All Recommended (>6) matches already have tailored resumes in the Vault."
            )
            publish(done, onProgressNotify)
            return done
        }

        val tailoredKeys = mutableSetOf<String>()
        return try {
            val outcome = tailorRecommendedBatch(
                jobs = candidates,
                activeCv = activeCv,
                alreadyTailoredKeys = tailoredKeys,
                onProgressNotify = onProgressNotify
            )
            if (outcome.tailoredCount == 0 && outcome.errors.isNotEmpty()) {
                failAndPublish("AI Tailored Resume failed: ${outcome.errors.first()}", onProgressNotify)
            } else {
                val warnNote = if (outcome.errors.isNotEmpty()) " (${outcome.errors.size} failed)" else ""
                val done = _progress.value.copy(
                    stage = PipelineStage.COMPLETED,
                    progressFraction = 1f,
                    recommendedCount = candidates.size,
                    targetRecommended = limit,
                    tailoredCount = outcome.tailoredCount,
                    sessionTokens = outcome.addedTokens,
                    isRunning = false,
                    isPaused = false,
                    rateLimitCountdownSec = 0,
                    actionHint = "",
                    message = "Generated ${outcome.tailoredCount} tailored CV & Cover Letter kit(s)$warnNote — open Vault to view."
                )
                publish(done, onProgressNotify)
                done
            }
        } catch (e: MissingApiKeyException) {
            failAndPublish(
                e.message ?: "No AI API key configured. Open Settings to add your key.",
                onProgressNotify,
                actionHint = ACTION_MISSING_API_KEY
            )
        } catch (e: BudgetExceededException) {
            val state = _progress.value.copy(
                stage = PipelineStage.BUDGET_STOPPED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                message = e.message ?: "Budget limit reached — halted safely."
            )
            publish(state, onProgressNotify)
            state
        } catch (_: CancellationException) {
            val state = _progress.value.copy(
                stage = PipelineStage.CANCELLED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = "Tailoring cancelled. Completed kits remain in Vault."
            )
            publish(state, onProgressNotify)
            state
        } catch (t: Throwable) {
            failAndPublish(t.message ?: "Tailoring failed unexpectedly", onProgressNotify)
        }
    }

    private data class TailorBatchOutcome(
        val tailoredCount: Int,
        val addedTokens: TokenUsage,
        val errors: List<String>
    )

    private suspend fun tailorRecommendedBatch(
        jobs: List<JobDomain>,
        activeCv: CvProfile,
        alreadyTailoredKeys: MutableSet<String>,
        pendingUnsavedJobsFor429: List<JobDomain> = emptyList(),
        onProgressNotify: suspend (PipelineProgress) -> Unit
    ): TailorBatchOutcome {
        var count = 0
        var addedTokens = TokenUsage()
        val errors = mutableListOf<String>()

        for ((idx, recJob) in jobs.withIndex()) {
            if (recJob.dedupKey in alreadyTailoredKeys) continue
            while (true) {
                checkPauseAndCancel()
                val baseFraction = if (jobs.size > 1) {
                    0.82f + (0.16f * ((idx + 1).toFloat() / jobs.size.toFloat()))
                } else {
                    0.94f
                }
                publish(
                    _progress.value.copy(
                        stage = PipelineStage.TAILORING,
                        isPaused = false,
                        actionHint = "",
                        tailoredCount = _progress.value.tailoredCount,
                        progressFraction = baseFraction.coerceIn(0.82f, 0.98f),
                        message = "Tailoring CV & Cover Letter (${idx + 1}/${jobs.size}): ${recJob.title} @ ${recJob.company}..."
                    ),
                    onProgressNotify
                )
                try {
                    val tailored = repository.generateTailoredKitForJob(recJob, activeCv)
                    alreadyTailoredKeys.add(recJob.dedupKey)
                    count++
                    val deltaTokens = TokenUsage(
                        inputTokens = (tailored.inputTokens - recJob.inputTokens).coerceAtLeast(0),
                        outputTokens = (tailored.outputTokens - recJob.outputTokens).coerceAtLeast(0),
                        costUsd = (tailored.costUsd - recJob.costUsd).coerceAtLeast(0.0)
                    )
                    addedTokens += deltaTokens
                    _progress.update {
                        it.copy(
                            tailoredCount = it.tailoredCount + 1,
                            sessionTokens = it.sessionTokens + deltaTokens
                        )
                    }
                    break
                } catch (e: RateLimitExhaustedException) {
                    pendingUnsavedJobsFor429.forEach { repository.upsertMergingSources(it) }
                    pauseForRateLimit(
                        reason = "Rate limited while tailoring ${recJob.title}. All scores saved.",
                        savedCount = pendingUnsavedJobsFor429.size + (jobs.size - idx),
                        onProgressNotify = onProgressNotify
                    )
                    checkPauseAndCancel()
                } catch (e: MissingApiKeyException) {
                    throw e
                } catch (e: BudgetExceededException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "Unknown error"
                    errors.add("${recJob.title}: $errMsg")
                    appendLiveLog("Tailor error (${recJob.title}): $errMsg")
                    break
                }
            }
        }
        return TailorBatchOutcome(tailoredCount = count, addedTokens = addedTokens, errors = errors)
    }

    /**
     * Mode 2: Match-Only Re-Evaluation Mode (Batched 5 jobs/call + Pause & Save on 429)
     */
    suspend fun runMatchOnlyReEvaluation(
        forceRescoreAll: Boolean = false,
        onProgressNotify: suspend (PipelineProgress) -> Unit = {}
    ): PipelineProgress {
        cancelRequested = false
        paused = false

        val activeCv = repository.getActiveCvOnce()
            ?: return failAndPublish(
                "Create or select an active CV profile first.",
                onProgressNotify,
                actionHint = ACTION_MISSING_CV
            )

        val jobs = repository.getAllJobsOnce()
        if (jobs.isEmpty()) {
            return failAndPublish("No saved jobs in database. Scrape or import jobs first.", onProgressNotify)
        }

        val cvText = activeCv.buildAugmentedCvText()
        var scored = 0
        var recommended = 0
        var skipped = 0
        var sessionTokens = TokenUsage()

        val toScore = mutableListOf<JobDomain>()
        for (job in jobs) {
            if (!forceRescoreAll && job.matchScore != null && job.cvHashAtEval == activeCv.cvHash) {
                skipped++
                if (job.isRecommended) recommended++
            } else {
                toScore.add(job)
            }
        }

        publish(
            _progress.value.copy(
                stage = PipelineStage.SCORING,
                message = "Re-evaluating ${toScore.size} saved job(s) in batches of $SCORE_BATCH_SIZE against '${activeCv.label}'...",
                progressFraction = 0.05f,
                skippedCachedCount = skipped,
                recommendedCount = recommended,
                isRunning = true,
                isPaused = false,
                actionHint = ""
            ),
            onProgressNotify
        )

        try {
            val chunks = toScore.chunked(SCORE_BATCH_SIZE)
            for ((chunkIdx, chunk) in chunks.withIndex()) {
                var batchScores: Map<String, com.example.domain.model.MatchScoreResult>
                while (true) {
                    checkPauseAndCancel()
                    publish(
                        _progress.value.copy(
                            stage = PipelineStage.SCORING,
                            isPaused = false,
                            actionHint = "",
                            progressFraction = ((chunkIdx + 1).toFloat() / chunks.size.coerceAtLeast(1)).coerceIn(0.08f, 0.95f),
                            scoredCount = scored,
                            recommendedCount = recommended,
                            skippedCachedCount = skipped,
                            sessionTokens = sessionTokens,
                            message = "Batch scoring ${chunk.size} saved job(s) (${chunkIdx + 1}/${chunks.size})..."
                        ),
                        onProgressNotify
                    )
                    try {
                        batchScores = llmClient.getBatchMatchScores(cvText, chunk)
                        break
                    } catch (e: RateLimitExhaustedException) {
                        pauseForRateLimit(
                            reason = e.message ?: "Rate limit reached after 5 retries.",
                            savedCount = chunks.drop(chunkIdx).flatten().size,
                            onProgressNotify = onProgressNotify
                        )
                        checkPauseAndCancel()
                    }
                }

                for (job in chunk) {
                    val res = batchScores[job.dedupKey] ?: continue
                    sessionTokens += TokenUsage(res.inputTokens, res.outputTokens, res.costUsd)
                    scored++
                    val isRec = res.score > 6
                    if (isRec) recommended++

                    repository.upsertMergingSources(
                        job.copy(
                            matchScore = res.score,
                            matchExplanation = res.explanation,
                            isRecommended = isRec,
                            cvHashAtEval = activeCv.cvHash,
                            inputTokens = res.inputTokens,
                            outputTokens = res.outputTokens,
                            costUsd = res.costUsd
                        )
                    )
                }
            }

            val done = _progress.value.copy(
                stage = PipelineStage.COMPLETED,
                progressFraction = 1f,
                scoredCount = scored,
                recommendedCount = recommended,
                skippedCachedCount = skipped,
                sessionTokens = sessionTokens,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = "Match-Only complete: $recommended recommended ($scored re-scored, $skipped cached)."
            )
            publish(done, onProgressNotify)
            return done
        } catch (e: BudgetExceededException) {
            val state = _progress.value.copy(
                stage = PipelineStage.BUDGET_STOPPED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                message = e.message ?: "Budget limit reached."
            )
            publish(state, onProgressNotify)
            return state
        } catch (_: CancellationException) {
            val state = _progress.value.copy(
                stage = PipelineStage.CANCELLED,
                isRunning = false,
                isPaused = false,
                rateLimitCountdownSec = 0,
                actionHint = "",
                message = "Re-evaluation cancelled. Scored jobs remain saved."
            )
            publish(state, onProgressNotify)
            return state
        } catch (t: Throwable) {
            return failAndPublish(t.message ?: "Match-Only evaluation failed", onProgressNotify)
        }
    }

    private suspend fun pauseForRateLimit(
        reason: String,
        savedCount: Int,
        onProgressNotify: suspend (PipelineProgress) -> Unit
    ) {
        paused = true
        val savedNote = if (savedCount > 0) " Saved $savedCount pending job(s) to local DB." else ""
        val msg = "$reason$savedNote Tap Resume to continue from this job or switch provider in Settings."
        publish(
            _progress.value.copy(
                stage = PipelineStage.RATE_LIMITED_PAUSED,
                isRunning = true,
                isPaused = true,
                rateLimitCountdownSec = 0,
                actionHint = ACTION_RATE_LIMITED,
                message = msg
            ),
            onProgressNotify
        )
    }

    private fun appendLiveLog(statusLine: String) {
        _progress.update {
            it.copy(
                message = statusLine,
                recentLogs = appendLog(it.recentLogs, statusLine)
            )
        }
    }

    private suspend fun checkPauseAndCancel() {
        if (cancelRequested || !coroutineContext.isActive) {
            throw CancellationException("Cancelled")
        }
        while (paused) {
            if (cancelRequested || !coroutineContext.isActive) {
                throw CancellationException("Cancelled while paused")
            }
            delay(350)
        }
    }

    private suspend fun publish(
        state: PipelineProgress,
        callback: suspend (PipelineProgress) -> Unit
    ) {
        val withLog = state.copy(
            recentLogs = appendLog(_progress.value.recentLogs, state.message)
        )
        _progress.value = withLog
        callback(withLog)
    }

    private suspend fun failAndPublish(
        reason: String,
        callback: suspend (PipelineProgress) -> Unit,
        actionHint: String = ""
    ): PipelineProgress {
        val state = _progress.value.copy(
            stage = PipelineStage.FAILED,
            isRunning = false,
            isPaused = false,
            rateLimitCountdownSec = 0,
            message = reason,
            actionHint = actionHint
        )
        publish(state, callback)
        return state
    }

    @SuppressLint("MissingPermission")
    private fun postProgressNotification(state: PipelineProgress) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        runCatching {
            val pct = (state.progressFraction * 100).toInt().coerceIn(0, 100)
            val builder = NotificationCompat.Builder(appContext, JobPulsePipelineWorker.CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("JobPulse AI • ${state.stage.title}")
                .setContentText(state.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(state.message))
                .setOnlyAlertOnce(true)
                .setOngoing(state.isRunning && !state.isPaused)

            if (state.isRunning && !state.isPaused) {
                builder.setProgress(100, pct, pct <= 5)
            } else {
                builder.setProgress(0, 0, false).setAutoCancel(true)
            }

            NotificationManagerCompat.from(appContext)
                .notify(JobPulsePipelineWorker.NOTIFICATION_ID, builder.build())
        }
    }

    private fun appendLog(existing: List<String>, message: String): List<String> {
        val clean = message.trim()
        if (clean.isEmpty()) return existing
        val lastRaw = existing.lastOrNull()?.substringAfter("] ")
        if (lastRaw == clean) return existing
        return (existing + formatLog(clean)).takeLast(MAX_LOG_LINES)
    }

    private fun formatLog(message: String): String {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        return "[$ts] $message"
    }

    companion object {
        const val SCORE_BATCH_SIZE = 5
        private const val MAX_LOG_LINES = 6
        const val ACTION_MISSING_API_KEY = "MISSING_API_KEY"
        const val ACTION_MISSING_CV = "MISSING_CV"
        const val ACTION_RATE_LIMITED = "RATE_LIMITED"
    }
}
