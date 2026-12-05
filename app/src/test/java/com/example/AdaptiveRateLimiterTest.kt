package com.example

import com.example.data.ai.AdaptiveRateLimiter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRateLimiterTest {

    @Test
    fun doublingBackoffFollows5_10_20_40_60Schedule() {
        assertEquals(5, AdaptiveRateLimiter.computeDoublingBackoffSeconds(1))
        assertEquals(10, AdaptiveRateLimiter.computeDoublingBackoffSeconds(2))
        assertEquals(20, AdaptiveRateLimiter.computeDoublingBackoffSeconds(3))
        assertEquals(40, AdaptiveRateLimiter.computeDoublingBackoffSeconds(4))
        assertEquals(60, AdaptiveRateLimiter.computeDoublingBackoffSeconds(5))
        assertEquals(60, AdaptiveRateLimiter.computeDoublingBackoffSeconds(6))
    }

    @Test
    fun respectsLongerServerRetryDelayUpTo60sCap() {
        assertEquals(23, AdaptiveRateLimiter.computeDoublingBackoffSeconds(1, serverRetrySec = 23))
        assertEquals(20, AdaptiveRateLimiter.computeDoublingBackoffSeconds(3, serverRetrySec = 8))
        assertEquals(60, AdaptiveRateLimiter.computeDoublingBackoffSeconds(2, serverRetrySec = 95))
    }

    @Test
    fun parsesRetryAfterHeaderAndGoogleJsonRetryDelay() {
        assertEquals(15, AdaptiveRateLimiter.parseServerRetryDelaySeconds("15", null))

        val googleJson = """
            {"error":{"code":429,"details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"23.4s"}]}}
        """.trimIndent()
        assertEquals(24, AdaptiveRateLimiter.parseServerRetryDelaySeconds(null, googleJson))

        val googleMsg = """
            {"error":{"code":429,"message":"You exceeded your current quota. Please retry in 18.2s."}}
        """.trimIndent()
        assertEquals(19, AdaptiveRateLimiter.parseServerRetryDelaySeconds(null, googleMsg))

        assertNull(AdaptiveRateLimiter.parseServerRetryDelaySeconds(null, """{"error":{"code":429}}"""))
    }

    @Test
    fun detectsHardDailyOrZeroQuotaExhaustion() {
        assertTrue(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("Quota exceeded for metric GenerateRequestsPerDay"))
        assertTrue(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("limit: 0 for model gemini-3.8-flash"))
        assertFalse(AdaptiveRateLimiter.isLikelyHardQuotaExhaustion("Resource exhausted: too many requests per minute"))
    }

    @Test
    fun adaptivePacingRampsUpOn429AndRelaxesAfterSuccesses() = runBlocking {
        val limiter = AdaptiveRateLimiter(basePacingMs = 2_500L, maxPacingMs = 18_000L)
        assertEquals(2_500L, limiter.getCurrentPacingMs())

        assertEquals(5_000L, limiter.recordRateLimitHit())
        assertEquals(10_000L, limiter.recordRateLimitHit())
        assertEquals(18_000L, limiter.recordRateLimitHit())
        assertEquals(18_000L, limiter.recordRateLimitHit()) // capped at 18s

        // 2 successes do not relax yet
        assertEquals(18_000L, limiter.recordSuccess())
        assertEquals(18_000L, limiter.recordSuccess())
        // 3rd consecutive success relaxes by 25%
        assertEquals(13_500L, limiter.recordSuccess())
    }
}
