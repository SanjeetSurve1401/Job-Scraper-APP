package com.example.data.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Live state snapshot emitted while waiting on an HTTP 429 cooldown so the UI can display
 * a second-by-second countdown timer.
 */
data class RateLimitCountdownState(
    val isWaiting: Boolean = false,
    val remainingSeconds: Int = 0,
    val totalWaitSeconds: Int = 0,
    val attempt: Int = 0,
    val maxAttempts: Int = AdaptiveRateLimiter.MAX_RETRIES,
    val activeModelLabel: String = "",
    val statusMessage: String = ""
)

/**
 * Adaptive rate limiter with:
 * - Dynamic inter-request pacing that automatically slows down after any HTTP 429 and gradually
 *   recovers after consecutive successful requests.
 * - Doubling backoff on repeated 429s: 5s -> 10s -> 20s -> 40s -> 60s (capped at 60s, max 5 retries).
 * - Server retry-hint parsing for both HTTP `Retry-After` headers and Google Gemini JSON `retryDelay`
 *   / "Please retry in XX.Xs" messages.
 */
class AdaptiveRateLimiter(
    private val basePacingMs: Long = BASE_PACING_MS,
    private val maxPacingMs: Long = MAX_PACING_MS,
    private val timeProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private var lastRequestTimestampMs: Long = 0L
    private var currentPacingMs: Long = basePacingMs
    private var consecutiveSuccesses: Int = 0

    suspend fun acquireSlot() {
        var waitMs = 0L
        mutex.withLock {
            val now = timeProvider()
            if (lastRequestTimestampMs > 0L) {
                val elapsed = now - lastRequestTimestampMs
                if (elapsed < currentPacingMs) {
                    waitMs = currentPacingMs - elapsed
                }
            }
            lastRequestTimestampMs = now + waitMs
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
    }

    suspend fun recordRateLimitHit(): Long = mutex.withLock {
        consecutiveSuccesses = 0
        currentPacingMs = if (currentPacingMs < FIRST_PENALTY_PACING_MS) {
            FIRST_PENALTY_PACING_MS
        } else {
            min(maxPacingMs, currentPacingMs * 2L)
        }
        currentPacingMs
    }

    suspend fun recordSuccess(): Long = mutex.withLock {
        consecutiveSuccesses++
        if (consecutiveSuccesses >= SUCCESSES_BEFORE_RELAX && currentPacingMs > basePacingMs) {
            consecutiveSuccesses = 0
            currentPacingMs = max(basePacingMs, (currentPacingMs * 3L) / 4L)
        }
        currentPacingMs
    }

    suspend fun getCurrentPacingMs(): Long = mutex.withLock { currentPacingMs }

    companion object {
        const val INITIAL_BACKOFF_SEC = 5
        const val MAX_BACKOFF_SEC = 60
        const val MAX_RETRIES = 5
        const val BASE_PACING_MS = 2_500L
        const val FIRST_PENALTY_PACING_MS = 5_000L
        const val MAX_PACING_MS = 18_000L
        const val SUCCESSES_BEFORE_RELAX = 3

        private val JSON_RETRY_DELAY_REGEX = Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""")
        private val MESSAGE_RETRY_IN_REGEX = Regex("""(?:retry|try again)\s+in\s+(\d+(?:\.\d+)?)\s*(?:s|sec|seconds?)\b""", RegexOption.IGNORE_CASE)

        /**
         * Computes dynamic doubling wait time:
         * hit 1 -> 5s, hit 2 -> 10s, hit 3 -> 20s, hit 4 -> 40s, hit 5+ -> 60s.
         * When the server provides a longer retry hint, respects it up to the 60s cap.
         */
        fun computeDoublingBackoffSeconds(hitNumber: Int, serverRetrySec: Int? = null): Int {
            val safeHit = hitNumber.coerceAtLeast(1)
            val shift = (safeHit - 1).coerceAtMost(4)
            val doubled = INITIAL_BACKOFF_SEC * (1 shl shift)
            val candidate = if (serverRetrySec != null && serverRetrySec > 0) {
                max(doubled, serverRetrySec)
            } else {
                doubled
            }
            return candidate.coerceIn(INITIAL_BACKOFF_SEC, MAX_BACKOFF_SEC)
        }

        /**
         * Extracts retry delay in whole seconds from HTTP `Retry-After` header or Google Gemini
         * 429 JSON error payloads (e.g. `"retryDelay": "23s"` or `"Please retry in 18.42s"`).
         */
        fun parseServerRetryDelaySeconds(retryAfterHeader: String?, responseBody: String?): Int? {
            val headerSec = retryAfterHeader?.trim()?.toDoubleOrNull()?.let { ceil(it).toInt() }
            if (headerSec != null && headerSec > 0) return headerSec

            if (!responseBody.isNullOrBlank()) {
                val jsonSec = JSON_RETRY_DELAY_REGEX.find(responseBody)
                    ?.groupValues?.getOrNull(1)
                    ?.toDoubleOrNull()
                    ?.let { ceil(it).toInt() }
                if (jsonSec != null && jsonSec > 0) return jsonSec

                val msgSec = MESSAGE_RETRY_IN_REGEX.find(responseBody)
                    ?.groupValues?.getOrNull(1)
                    ?.toDoubleOrNull()
                    ?.let { ceil(it).toInt() }
                if (msgSec != null && msgSec > 0) return msgSec
            }
            return null
        }

        /**
         * Detects hard daily or zero-allowance quota messages where switching models/providers
         * immediately is more effective than retrying the same exhausted quota pool.
         */
        fun isLikelyHardQuotaExhaustion(responseBody: String?): Boolean {
            if (responseBody.isNullOrBlank()) return false
            val lower = responseBody.lowercase()
            return lower.contains("perday") ||
                lower.contains("per_day") ||
                lower.contains("daily") ||
                lower.contains("limit: 0") ||
                lower.contains("limit\": 0") ||
                lower.contains("quota exceeded for metric") && lower.contains("day")
        }
    }
}
