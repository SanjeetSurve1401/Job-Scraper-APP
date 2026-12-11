package com.example.worker

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.R
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineProgress
import com.example.domain.model.PipelineStage
import com.example.domain.model.SearchConfig
import com.example.domain.pipeline.PipelineOrchestrator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

class JobPulsePipelineWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WorkerEntryPoint {
        fun pipelineOrchestrator(): PipelineOrchestrator
    }

    private val orchestrator: PipelineOrchestrator by lazy {
        EntryPointAccessors.fromApplication(
            applicationContext,
            WorkerEntryPoint::class.java
        ).pipelineOrchestrator()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        return createForegroundInfo("Starting JobPulse AI pipeline...", 0)
    }

    override suspend fun doWork(): Result {
        val mode = inputData.getString(KEY_MODE) ?: MODE_FULL_SCRAPE
        runCatching { setForeground(createForegroundInfo("Starting JobPulse AI pipeline...", 0)) }

        val finalState = when (mode) {
            MODE_MATCH_ONLY -> {
                val force = inputData.getBoolean(KEY_FORCE_RESCORE, false)
                orchestrator.runMatchOnlyReEvaluation(forceRescoreAll = force) { progress ->
                    reportProgress(progress)
                }
            }
            else -> {
                val sourcesRaw = inputData.getStringArray(KEY_SOURCES)?.toList().orEmpty()
                val sources = sourcesRaw.mapNotNull { name ->
                    runCatching { JobSource.valueOf(name) }.getOrNull()
                }.toSet().ifEmpty { setOf(JobSource.LINKEDIN, JobSource.GLASSDOOR) }

                val config = SearchConfig(
                    targetRole = inputData.getString(KEY_ROLE) ?: "Software QA Engineer",
                    location = inputData.getString(KEY_LOCATION) ?: "Pune",
                    experience = inputData.getString(KEY_EXPERIENCE) ?: "1-3 years",
                    sources = sources,
                    limit = inputData.getInt(KEY_LIMIT, 15).coerceIn(1, 25),
                    autoTailorRecommended = inputData.getBoolean(KEY_AUTO_TAILOR, false),
                    forceRescore = inputData.getBoolean(KEY_FORCE_RESCORE, false)
                )
                orchestrator.runFullScrapePipeline(config) { progress ->
                    reportProgress(progress)
                }
            }
        }

        return when (finalState.stage) {
            PipelineStage.COMPLETED, PipelineStage.BUDGET_STOPPED, PipelineStage.CANCELLED -> Result.success()
            PipelineStage.RATE_LIMITED_PAUSED -> Result.retry()
            PipelineStage.FAILED -> {
                if (isTransientFailure(finalState)) {
                    Result.retry()
                } else {
                    Result.failure(Data.Builder().putString(KEY_ERROR, finalState.message).build())
                }
            }
            else -> Result.failure(Data.Builder().putString(KEY_ERROR, finalState.message).build())
        }
    }

    private fun isTransientFailure(state: PipelineProgress): Boolean {
        if (state.actionHint == PipelineOrchestrator.ACTION_MISSING_CV ||
            state.actionHint == PipelineOrchestrator.ACTION_MISSING_API_KEY
        ) {
            return false
        }
        if (state.actionHint == PipelineOrchestrator.ACTION_RATE_LIMITED) {
            return true
        }
        val msg = state.message.lowercase()
        val nonRecoverableHints = listOf(
            "api key", "missing cv", "active cv", "upload", "unauthorized", "401", "403", "invalid key"
        )
        if (nonRecoverableHints.any { msg.contains(it) }) return false

        val transientHints = listOf(
            "network", "timeout", "timed out", "dns", "unknown host", "connection",
            "socket", "ioexception", "unreachable", "outage", "rate limit", "429",
            "500", "502", "503", "504", "temporarily unavailable", "reset by peer"
        )
        return transientHints.any { msg.contains(it) }
    }

    private suspend fun reportProgress(progress: PipelineProgress) {
        val pct = (progress.progressFraction * 100).toInt().coerceIn(0, 100)
        runCatching {
            setForeground(createForegroundInfo("${progress.stage.title}: ${progress.message}", pct))
        }
        setProgress(
            Data.Builder()
                .putString("stage", progress.stage.name)
                .putString("message", progress.message)
                .putInt("percent", pct)
                .build()
        )
    }

    private fun createForegroundInfo(contentText: String, progressPercent: Int): ForegroundInfo {
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("JobPulse AI Engine")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPercent, progressPercent == 0)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val CHANNEL_ID = "jobpulse_pipeline_channel"
        const val NOTIFICATION_ID = 4201
        const val UNIQUE_WORK_NAME = "jobpulse_pipeline_work"

        const val KEY_MODE = "mode"
        const val MODE_FULL_SCRAPE = "full_scrape"
        const val MODE_MATCH_ONLY = "match_only"
        const val KEY_ROLE = "role"
        const val KEY_LOCATION = "location"
        const val KEY_EXPERIENCE = "experience"
        const val KEY_SOURCES = "sources"
        const val KEY_LIMIT = "limit"
        const val KEY_AUTO_TAILOR = "auto_tailor"
        const val KEY_FORCE_RESCORE = "force_rescore"
        const val KEY_ERROR = "error"
    }
}
