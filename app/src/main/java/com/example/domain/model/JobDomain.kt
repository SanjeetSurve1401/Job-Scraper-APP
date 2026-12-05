package com.example.domain.model

import kotlinx.serialization.Serializable

enum class JobSource(val displayName: String) {
    LINKEDIN("LinkedIn"),
    GLASSDOOR("Glassdoor"),
    MANUAL_IMPORT("Imported")
}

enum class AuthStatus(val label: String) {
    CONNECTED("Connected"),
    EXPIRED("Expired"),
    GUEST_ONLY("Guest Fallback Only")
}

enum class AiProvider(
    val displayName: String,
    val defaultModel: String,
    val availableModels: List<String>,
    val inputCostPerMillionUsd: Double,
    val outputCostPerMillionUsd: Double
) {
    GEMINI(
        displayName = "Google Gemini",
        defaultModel = "gemini-3.8-flash",
        availableModels = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3.1-pro-preview",
            "gemini-3-flash-preview"
        ),
        inputCostPerMillionUsd = 0.15,
        outputCostPerMillionUsd = 0.60
    ),
    CLAUDE(
        displayName = "Anthropic Claude",
        defaultModel = "claude-sonnet-4-5",
        availableModels = listOf(
            "claude-haiku-4-5",
            "claude-sonnet-4-5"
        ),
        inputCostPerMillionUsd = 0.80,
        outputCostPerMillionUsd = 4.00
    );

    fun estimateCostUsd(inputTokens: Int, outputTokens: Int): Double {
        return (inputTokens / 1_000_000.0) * inputCostPerMillionUsd +
            (outputTokens / 1_000_000.0) * outputCostPerMillionUsd
    }
}

data class TokenUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0
) {
    val totalTokens: Int get() = inputTokens + outputTokens

    operator fun plus(other: TokenUsage): TokenUsage = TokenUsage(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        costUsd = costUsd + other.costUsd
    )
}

@Serializable
data class JobDomain(
    val id: Long = 0L,
    val dedupKey: String,
    val externalId: String = "",
    val title: String,
    val company: String,
    val location: String,
    val experienceRequired: String = "",
    val salary: String = "",
    val aboutJob: String = "",
    val url: String = "",
    val sources: List<String> = emptyList(),
    val matchScore: Int? = null,
    val matchExplanation: String = "",
    val isRecommended: Boolean = false,
    val atsScore: Int? = null,
    val tailoredDirPath: String? = null,
    val cvHashAtEval: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0,
    val verifiedPassed: Boolean = true,
    val verificationNote: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val isEvaluated: Boolean get() = matchScore != null
    val hasTailoredKit: Boolean get() = !tailoredDirPath.isNullOrBlank() && atsScore != null
}

enum class PipelineStage(val title: String) {
    IDLE("Ready"),
    SCRAPING("Scraping Sources"),
    VERIFYING("3-Gate Verification"),
    SCORING("AI CV Matching"),
    SAVING("Saving & Syncing"),
    TAILORING("Generating ATS Kits"),
    RATE_LIMITED_PAUSED("Paused: Rate Limit"),
    COMPLETED("Pipeline Complete"),
    BUDGET_STOPPED("Halted: Budget Limit"),
    CANCELLED("Cancelled"),
    FAILED("Failed")
}

data class PipelineProgress(
    val stage: PipelineStage = PipelineStage.IDLE,
    val message: String = "Configure search criteria and start a pipeline run.",
    val progressFraction: Float = 0f,
    val scrapedCount: Int = 0,
    val verifiedCount: Int = 0,
    val scoredCount: Int = 0,
    val recommendedCount: Int = 0,
    val targetRecommended: Int = 0,
    val tailoredCount: Int = 0,
    val skippedCachedCount: Int = 0,
    val currentIteration: Int = 0,
    val maxIterations: Int = 6,
    val sessionTokens: TokenUsage = TokenUsage(),
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val recentLogs: List<String> = emptyList(),
    val actionHint: String = "",
    val rateLimitCountdownSec: Int = 0,
    val rateLimitTotalWaitSec: Int = 0,
    val rateLimitAttempt: Int = 0,
    val rateLimitMaxAttempts: Int = 5,
    val activeModelLabel: String = ""
)

data class SearchConfig(
    val targetRole: String = "Software QA Engineer",
    val location: String = "Pune",
    val experience: String = "1-3 years",
    val sources: Set<JobSource> = setOf(JobSource.LINKEDIN, JobSource.GLASSDOOR),
    val limit: Int = 15,
    val autoTailorRecommended: Boolean = false,
    val forceRescore: Boolean = false,
    val useAiScoring: Boolean = true
)

data class SessionSnapshot(
    val status: AuthStatus = AuthStatus.GUEST_ONLY,
    val cookies: String = "",
    val userAgent: String = "",
    val updatedAt: Long = 0L
)
