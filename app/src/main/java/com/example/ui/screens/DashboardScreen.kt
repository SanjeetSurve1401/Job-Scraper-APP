package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineProgress
import com.example.domain.model.PipelineStage
import com.example.domain.model.SearchConfig
import com.example.domain.pipeline.PipelineOrchestrator
import com.example.ui.theme.AmberTertiary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.JobPulseViewModel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    viewModel: JobPulseViewModel,
    onNavigateToCv: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToJobs: () -> Unit
) {
    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val activeCv by viewModel.activeCvProfile.collectAsStateWithLifecycle()
    val progress by viewModel.pipelineProgress.collectAsStateWithLifecycle()
    val isPipelineBusy by viewModel.isPipelineBusy.collectAsStateWithLifecycle()
    val sessionTokens by viewModel.sessionTokens.collectAsStateWithLifecycle()
    val matchesPage by viewModel.matchesPageState.collectAsStateWithLifecycle()

    var targetRole by rememberSaveable { mutableStateOf(settings.defaultRole) }
    var location by rememberSaveable { mutableStateOf(settings.defaultLocation) }
    var experience by rememberSaveable { mutableStateOf(stripYearsUnit(settings.defaultExperience)) }
    var scrapeLimit by rememberSaveable { mutableFloatStateOf(settings.defaultLimit.toFloat()) }
    var hasUserEditedLimit by rememberSaveable { mutableStateOf(false) }
    var includeLinkedIn by rememberSaveable { mutableStateOf(true) }
    var includeGlassdoor by rememberSaveable { mutableStateOf(true) }
    var autoTailor by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(
        settings.defaultRole,
        settings.defaultLocation,
        settings.defaultExperience,
        settings.defaultLimit
    ) {
        if (targetRole.isBlank()) targetRole = settings.defaultRole
        if (location.isBlank()) location = settings.defaultLocation
        if (experience.isBlank()) experience = stripYearsUnit(settings.defaultExperience)
        if (!hasUserEditedLimit) scrapeLimit = settings.defaultLimit.coerceIn(1, 25).toFloat()
    }

    val context = LocalContext.current
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    var askedNotifOnce by rememberSaveable { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { /* non-blocking; pipeline is already running */ }

    fun triggerPipelineImmediately(action: () -> Unit) {
        if (isPipelineBusy) return
        // Always start the pipeline immediately on tap — never gate execution behind permission callbacks
        action()
        coroutineScope.launch { listState.animateScrollToItem(2) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedNotifOnce) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                askedNotifOnce = true
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Hero Command Banner
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(168.dp)) {
                        Image(
                            painter = painterResource(id = R.drawable.img_dashboard_hero_1796232755802),
                            contentDescription = stringResource(R.string.content_desc_hero_banner),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        colors = listOf(
                                            Color(0xE60B1120),
                                            Color(0xB30F172A),
                                            Color(0x4D0F172A)
                                        )
                                    )
                                )
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color(0xFF3B82F6).copy(alpha = 0.25f)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.Bolt,
                                            contentDescription = null,
                                            tint = Color(0xFF93C5FD),
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = "${settings.provider.displayName} • ${settings.selectedModel}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color.White
                                        )
                                    }
                                }
                                Surface(
                                    onClick = onNavigateToSettings,
                                    shape = RoundedCornerShape(50),
                                    color = Color.White.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "$%.3f / $%.2f",
                                            sessionTokens.costUsd,
                                            settings.maxBudgetUsd
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF5EEAD4),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }

                            Column {
                                Text(
                                    text = "JobPulse AI Engine",
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = Color.White
                                )
                                Spacer(Modifier.height(4.dp))
                                val storageTag = if (matchesPage.isMongoSource) "MongoDB" else "cached"
                                Text(
                                    text = "${matchesPage.counts.recommended} recommended  •  ${matchesPage.counts.tailored} kits ready  •  ${matchesPage.counts.all} $storageTag",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFCBD5E1)
                                )
                            }
                        }
                    }
                }
            }

            // Default CV Profile Badge
            item {
                Surface(
                    onClick = onNavigateToCv,
                    shape = RoundedCornerShape(16.dp),
                    color = if (activeCv != null) {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("active_cv_badge_card")
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Description,
                            contentDescription = null,
                            tint = if (activeCv != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeCv?.let { "Default CV: ${it.label}" } ?: "Add Resume",
                                style = MaterialTheme.typography.titleSmall
                            )
                            activeCv?.let {
                                Text(
                                    text = "${it.fullName.ifBlank { "Profile incomplete" }} • ${it.rawText.length} chars indexed",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Text(
                            text = if (activeCv != null) "Manage" else "Setup",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Budget Warning Banner
            if (progress.stage == PipelineStage.BUDGET_STOPPED) {
                item {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = progress.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }

            // Live Pipeline Stepper Card
            item {
                PipelineStepperCard(
                    progress = progress,
                    isPaused = progress.isPaused,
                    onPause = viewModel::pausePipeline,
                    onResume = viewModel::resumePipeline,
                    onCancel = viewModel::cancelPipeline,
                    onViewMatches = onNavigateToJobs,
                    onNavigateToSettings = onNavigateToSettings,
                    onNavigateToCv = onNavigateToCv
                )
            }

            // Quick Search Form Card
            item {
                ElevatedCard(
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Scrape & Verification Criteria",
                            style = MaterialTheme.typography.titleLarge
                        )

                        OutlinedTextField(
                            value = targetRole,
                            onValueChange = { targetRole = it },
                            label = { Text("Target Role") },
                            placeholder = { Text("Software QA Engineer") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("search_role_input")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = location,
                                onValueChange = { location = it },
                                label = { Text("Location") },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("search_location_input")
                            )
                            OutlinedTextField(
                                value = experience,
                                onValueChange = { raw ->
                                    experience = raw.filter { it.isDigit() || it == '-' || it == '+' || it == '.' || it == ' ' }
                                },
                                label = { Text("Experience") },
                                suffix = { Text("yrs") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("search_experience_input")
                            )
                        }

                        Text(
                            text = "Job Sources (Concurrent Coroutines)",
                            style = MaterialTheme.typography.labelLarge
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = includeLinkedIn,
                                onClick = { includeLinkedIn = !includeLinkedIn },
                                label = { Text("LinkedIn") },
                                modifier = Modifier.testTag("source_chip_linkedin")
                            )
                            FilterChip(
                                selected = includeGlassdoor,
                                onClick = { includeGlassdoor = !includeGlassdoor },
                                label = { Text("Glassdoor") },
                                modifier = Modifier.testTag("source_chip_glassdoor")
                            )
                        }

                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Target Recommended Limit",
                                    style = MaterialTheme.typography.labelLarge
                                )
                                Text(
                                    text = "${scrapeLimit.roundToInt()} jobs",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Slider(
                                value = scrapeLimit,
                                onValueChange = {
                                    hasUserEditedLimit = true
                                    scrapeLimit = it
                                },
                                valueRange = 1f..25f,
                                steps = 23,
                                modifier = Modifier.testTag("scrape_limit_slider")
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("AI Tailored Resume", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "Auto-generates ATS CV & Cover Letter for >6 matches",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = autoTailor,
                                onCheckedChange = { autoTailor = it },
                                modifier = Modifier.testTag("auto_tailor_switch")
                            )
                        }

                        Spacer(Modifier.height(4.dp))

                        Button(
                            onClick = {
                                val selectedSources = buildSet {
                                    if (includeLinkedIn) add(JobSource.LINKEDIN)
                                    if (includeGlassdoor) add(JobSource.GLASSDOOR)
                                }
                                if (selectedSources.isEmpty()) {
                                    viewModel.notifyUser("Select at least one job source.")
                                    return@Button
                                }
                                triggerPipelineImmediately {
                                    viewModel.startScrapeJobsPipeline(
                                        SearchConfig(
                                            targetRole = targetRole.trim().ifBlank { "Software QA Engineer" },
                                            location = location.trim().ifBlank { "Pune" },
                                            experience = formatExperienceYears(experience),
                                            sources = selectedSources,
                                            limit = scrapeLimit.roundToInt(),
                                            autoTailorRecommended = autoTailor,
                                            forceRescore = false,
                                            useAiScoring = false
                                        )
                                    )
                                }
                            },
                            enabled = !isPipelineBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("start_scrape_button")
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (isPipelineBusy) "Scraping in Progress..." else "Scrape Jobs")
                        }

                        if (autoTailor && matchesPage.counts.recommended > 0) {
                            FilledTonalButton(
                                onClick = {
                                    triggerPipelineImmediately {
                                        viewModel.startTailorExistingRecommendedPipeline(
                                            limit = scrapeLimit.roundToInt()
                                        )
                                    }
                                },
                                enabled = !isPipelineBusy,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("tailor_existing_recommended_button")
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Generate AI Tailored Resumes Now")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PipelineStepperCard(
    progress: PipelineProgress,
    isPaused: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onViewMatches: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToCv: () -> Unit
) {
    val steps = listOf(
        PipelineStage.SCRAPING to "Scrape",
        PipelineStage.VERIFYING to "Verify",
        PipelineStage.SCORING to "Score",
        PipelineStage.SAVING to "Save"
    )
    val activeIdx = when (progress.stage) {
        PipelineStage.SCRAPING -> 0
        PipelineStage.VERIFYING -> 1
        PipelineStage.SCORING -> 2
        PipelineStage.SAVING, PipelineStage.TAILORING -> 3
        PipelineStage.COMPLETED -> 4
        else -> -1
    }

    val isErrorState = progress.stage == PipelineStage.FAILED || progress.stage == PipelineStage.BUDGET_STOPPED
    val isRateLimitedPaused = progress.stage == PipelineStage.RATE_LIMITED_PAUSED
    val isCooldownWaiting = progress.rateLimitCountdownSec > 0
    val cardContainerColor = when {
        isErrorState -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f)
        isRateLimitedPaused -> AmberTertiary.copy(alpha = 0.16f)
        progress.isRunning -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = cardContainerColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pipeline_stepper_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isErrorState) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    } else if (isRateLimitedPaused || isCooldownWaiting) {
                        Icon(
                            Icons.Default.HourglassTop,
                            contentDescription = null,
                            tint = AmberTertiary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Text(
                        text = progress.stage.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (isErrorState) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
                    )
                }
                if (progress.targetRecommended > 0) {
                    Text(
                        text = "Rec ${progress.recommendedCount}/${progress.targetRecommended} • P${progress.currentIteration.coerceAtLeast(1)}",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else if (progress.currentIteration > 0) {
                    Text(
                        text = "Batch ${progress.currentIteration}/${progress.maxIterations}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            // 4-step horizontal indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                steps.forEachIndexed { idx, (_, label) ->
                    val completed = activeIdx > idx
                    val active = activeIdx == idx
                    val dotColor = when {
                        completed -> EmeraldSuccess
                        active -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.outline
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                            contentAlignment = Alignment.Center
                        ) {
                            if (completed) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp)
                                )
                            } else {
                                Text(
                                    text = "${idx + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White
                                )
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (active || completed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Live 1-second HTTP 429 Cooldown Countdown Banner
            AnimatedVisibility(visible = isCooldownWaiting) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AmberTertiary.copy(alpha = 0.18f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("rate_limit_countdown_banner")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Default.HourglassTop,
                                    contentDescription = null,
                                    tint = AmberTertiary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Retrying in ${progress.rateLimitCountdownSec}s",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Text(
                                text = "Attempt ${progress.rateLimitAttempt}/${progress.rateLimitMaxAttempts}",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = AmberTertiary
                            )
                        }
                        val totalSec = progress.rateLimitTotalWaitSec.coerceAtLeast(1)
                        val remainingFraction = (progress.rateLimitCountdownSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { remainingFraction },
                            color = AmberTertiary,
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))
                        )
                        if (progress.activeModelLabel.isNotBlank()) {
                            Text(
                                text = "Next target: ${progress.activeModelLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            val isTerminalStage = progress.stage == PipelineStage.COMPLETED ||
                progress.stage == PipelineStage.FAILED ||
                progress.stage == PipelineStage.CANCELLED ||
                progress.stage == PipelineStage.BUDGET_STOPPED

            if (progress.isRunning && !isTerminalStage && !isCooldownWaiting && !isRateLimitedPaused) {
                val animatedProgress by animateFloatAsState(
                    targetValue = progress.progressFraction.coerceIn(0.04f, 1f),
                    animationSpec = tween(durationMillis = 260),
                    label = "pipeline_progress"
                )
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .testTag("pipeline_linear_loader")
                )
            }

            Text(
                text = progress.message,
                style = MaterialTheme.typography.bodySmall,
                color = if (isErrorState) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (progress.scrapedCount > 0 || progress.scoredCount > 0 || progress.skippedCachedCount > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MetricPill("Scraped", progress.scrapedCount.toString())
                    MetricPill("Verified", progress.verifiedCount.toString())
                    MetricPill("Scored", progress.scoredCount.toString())
                    MetricPill("Rec (>6)", progress.recommendedCount.toString())
                    MetricPill("Cached", progress.skippedCachedCount.toString())
                }
            }

            if (progress.actionHint == PipelineOrchestrator.ACTION_MISSING_API_KEY) {
                Button(
                    onClick = onNavigateToSettings,
                    modifier = Modifier.fillMaxWidth().testTag("go_to_settings_for_key_button")
                ) {
                    Text("Open Settings to Add API Key")
                }
            } else if (progress.actionHint == PipelineOrchestrator.ACTION_MISSING_CV) {
                Button(
                    onClick = onNavigateToCv,
                    modifier = Modifier.fillMaxWidth().testTag("go_to_cv_setup_button")
                ) {
                    Text("Open CV Tab to Upload CV")
                }
            } else if (isRateLimitedPaused || progress.actionHint == PipelineOrchestrator.ACTION_RATE_LIMITED) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("resume_after_rate_limit_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Resume Pipeline")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onNavigateToSettings,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("switch_provider_after_429_button")
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Switch Model")
                        }
                        OutlinedButton(
                            onClick = onCancel,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("cancel_paused_pipeline_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop & Keep")
                        }
                    }
                }
            }

            AnimatedVisibility(visible = progress.isRunning && !isRateLimitedPaused) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = if (isPaused) onResume else onPause,
                        modifier = Modifier.weight(1f).testTag("pause_resume_pipeline_button")
                    ) {
                        Icon(if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (isPaused) "Resume" else "Pause")
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f).testTag("cancel_pipeline_button")
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Cancel")
                    }
                }
            }

            if (progress.stage == PipelineStage.COMPLETED && progress.recommendedCount > 0) {
                FilledTonalButton(
                    onClick = onViewMatches,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Inspect Recommended Matches")
                }
            }
        }
    }
}

@Composable
private fun MetricPill(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private fun stripYearsUnit(raw: String): String {
    return raw.replace(Regex("""(?i)\s*(?:years?|yrs?)\b"""), "").trim()
}

private fun formatExperienceYears(numericInput: String): String {
    val clean = stripYearsUnit(numericInput)
    if (clean.isBlank()) return ""
    return if (clean == "1") "1 year" else "$clean years"
}
