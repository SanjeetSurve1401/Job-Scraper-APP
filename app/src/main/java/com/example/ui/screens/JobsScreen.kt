package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.remote.JobCategoryFilter
import com.example.domain.model.JobDomain
import com.example.ui.components.FetchFullJdWebViewDialog
import com.example.ui.theme.AmberTertiary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.RoseDanger
import com.example.ui.viewmodel.JobPulseViewModel

@Composable
fun JobsScreen(
    viewModel: JobPulseViewModel,
    onNavigateToVault: () -> Unit
) {
    val pageState by viewModel.matchesPageState.collectAsStateWithLifecycle()
    val tailoringKeys by viewModel.tailoringJobKeys.collectAsStateWithLifecycle()
    var webViewJobTarget by remember { mutableStateOf<JobDomain?>(null) }
    var pendingDeleteJob by remember { mutableStateOf<JobDomain?>(null) }
    val listState = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current

    // Scroll back to top smoothly whenever page or category changes
    LaunchedEffect(pageState.page, pageState.category) {
        if (listState.firstVisibleItemIndex > 0) {
            listState.scrollToItem(0)
        }
    }

    val categories = remember {
        listOf(
            JobCategoryFilter.ALL,
            JobCategoryFilter.RECOMMENDED,
            JobCategoryFilter.TAILORED,
            JobCategoryFilter.NON_ALIGNED
        )
    }

    val selectedTabIndex = categories.indexOf(pageState.category).coerceAtLeast(0)

    fun tabLabel(cat: JobCategoryFilter): String = when (cat) {
        JobCategoryFilter.ALL -> "All (${pageState.counts.all})"
        JobCategoryFilter.RECOMMENDED -> "Recommended (${pageState.counts.recommended})"
        JobCategoryFilter.TAILORED -> "Tailored Resume (${pageState.counts.tailored})"
        JobCategoryFilter.NON_ALIGNED -> "Non-Aligned (${pageState.counts.nonAligned})"
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 4 Categorized Backend Tabs: All, Recommended, Tailored Resume, Non-Aligned
        ScrollableTabRow(
            selectedTabIndex = selectedTabIndex,
            edgePadding = 12.dp
        ) {
            categories.forEachIndexed { idx, category ->
                Tab(
                    selected = selectedTabIndex == idx,
                    onClick = { viewModel.selectMatchesCategory(category) },
                    text = { Text(tabLabel(category), style = MaterialTheme.typography.labelLarge) },
                    modifier = Modifier.testTag("jobs_tab_$idx")
                )
            }
        }

        // Direct DB Search Bar + Live MongoDB / SQLite Backend Status Strip
        Surface(
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = pageState.searchQuery,
                    onValueChange = viewModel::updateMatchesSearchQuery,
                    placeholder = {
                        Text(
                            if (pageState.isMongoSource) {
                                "Search MongoDB jobs by title, company, city..."
                            } else {
                                "Search jobs by title, company, city..."
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Search jobs"
                        )
                    },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (pageState.searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { viewModel.updateMatchesSearchQuery("") },
                                    modifier = Modifier.testTag("matches_search_clear")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Clear search"
                                    )
                                }
                            }
                            IconButton(
                                onClick = { viewModel.refreshMatchesPage(showSpinner = true) },
                                modifier = Modifier.testTag("matches_refresh_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Refresh current page"
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            keyboardController?.hide()
                            viewModel.submitMatchesSearchNow()
                        }
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("matches_search_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val startItem = if (pageState.totalItems == 0) 0 else ((pageState.page - 1) * pageState.pageSize) + 1
                    val endItem = ((pageState.page - 1) * pageState.pageSize + pageState.items.size)
                        .coerceAtMost(pageState.totalItems)
                    Text(
                        text = if (pageState.totalItems == 0) {
                            "0 results"
                        } else {
                            "Showing $startItem–$endItem of ${pageState.totalItems}"
                        },
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (pageState.isLoading && pageState.items.isNotEmpty()) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("matches_linear_loader")
            )
        }

        // Error Banner (e.g., MongoDB unreachable or invalid API key)
        pageState.errorMessage?.let { errorMsg ->
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = { viewModel.refreshMatchesPage(showSpinner = true) },
                        modifier = Modifier.testTag("matches_retry_button")
                    ) {
                        Text("Retry")
                    }
                }
            }
        }

        // Job Cards Body
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter
        ) {
            when {
                pageState.isLoading && pageState.items.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = if (pageState.isMongoSource) "Querying MongoDB..." else "Loading jobs...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                pageState.items.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.widthIn(max = 340.dp)
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.img_empty_vault_1796232757799),
                                contentDescription = stringResource(R.string.content_desc_empty_vault),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .height(150.dp)
                                    .fillMaxWidth()
                            )
                            Text(
                                text = if (pageState.searchQuery.isNotBlank()) {
                                    "No Matching Jobs Found"
                                } else {
                                    "No Jobs in This Category"
                                },
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = if (pageState.searchQuery.isNotBlank()) {
                                    "Try a different keyword or clear the search bar to browse all ${pageState.category.label} jobs."
                                } else {
                                    "Run a live scrape from the Home tab or analyze a job description in Import to see scored matches here."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 680.dp)
                            .testTag("jobs_lazy_column"),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        items(pageState.items, key = { it.dedupKey }) { job ->
                            JobMatchCard(
                                job = job,
                                isTailoring = job.dedupKey in tailoringKeys,
                                onTailor = { force -> viewModel.generateTailoredKit(job, force) },
                                onFetchJd = { webViewJobTarget = job },
                                onOpenVault = onNavigateToVault,
                                onDelete = { pendingDeleteJob = job },
                                onOpenLinkFailed = { viewModel.notifyUser("Could not open application link.") }
                            )
                        }
                    }
                }
            }
        }

        // Backend Pagination Controls Bar (Strictly 20 jobs per page)
        if (pageState.totalItems > 0 || pageState.page > 1) {
            HorizontalDivider()
            Surface(
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { viewModel.goToMatchesPage(pageState.page - 1) },
                        enabled = pageState.page > 1 && !pageState.isLoading,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("matches_prev_page")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                            contentDescription = "Previous page",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(2.dp))
                        Text("Prev")
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "Page ${pageState.page} of ${pageState.totalPages}",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("matches_page_indicator")
                        )
                        Text(
                            text = "${pageState.totalItems} total",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    OutlinedButton(
                        onClick = { viewModel.goToMatchesPage(pageState.page + 1) },
                        enabled = pageState.page < pageState.totalPages && !pageState.isLoading,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("matches_next_page")
                    ) {
                        Text("Next")
                        Spacer(Modifier.width(2.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "Next page",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }

    webViewJobTarget?.let { target ->
        if (target.url.isNotBlank()) {
            FetchFullJdWebViewDialog(
                jobTitle = "${target.title} @ ${target.company}",
                jobUrl = target.url,
                onExtracted = { text ->
                    viewModel.updateJobDescriptionFromWebView(target.dedupKey, text)
                },
                onDismiss = { webViewJobTarget = null }
            )
        }
    }
    pendingDeleteJob?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteJob = null },
            title = { Text("Remove Job Match?") },
            text = {
                Text("Archive and remove '${target.title}' at ${target.company} from your active Matches?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteJob = null
                        viewModel.deleteJob(target.dedupKey)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_delete_job_button")
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteJob = null },
                    modifier = Modifier.testTag("cancel_delete_job_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JobMatchCard(
    job: JobDomain,
    isTailoring: Boolean,
    onTailor: (forceRegenerate: Boolean) -> Unit,
    onFetchJd: () -> Unit,
    onOpenVault: () -> Unit,
    onDelete: () -> Unit,
    onOpenLinkFailed: () -> Unit
) {
    val context = LocalContext.current

    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("job_card_${job.dedupKey.take(8)}")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MatchScoreRing(score = job.matchScore)
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = job.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = job.company,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = job.location,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "Delete job",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Merged source badges, salary pill, ATS badge
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                job.sources.forEach { src ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = src,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                if (job.salary.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            text = job.salary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                if (job.atsScore != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = EmeraldSuccess.copy(alpha = 0.16f)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Verified,
                                contentDescription = null,
                                tint = EmeraldSuccess,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "ATS ${job.atsScore}%",
                                style = MaterialTheme.typography.labelSmall,
                                color = EmeraldSuccess
                            )
                        }
                    }
                }
            }

            // Restored Job Description section with expand/collapse & empty fallback
            val cleanDescription = job.aboutJob.trim()
            if (cleanDescription.isNotBlank()) {
                var isDescriptionExpanded by remember(job.dedupKey) { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Job Description",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = cleanDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (isDescriptionExpanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("job_description_text_${job.dedupKey.take(8)}")
                    )
                    if (cleanDescription.length > 180 || cleanDescription.lines().size > 4) {
                        androidx.compose.material3.TextButton(
                            onClick = { isDescriptionExpanded = !isDescriptionExpanded },
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("toggle_job_description_${job.dedupKey.take(8)}")
                        ) {
                            Text(
                                text = if (isDescriptionExpanded) "Show less" else "Show more",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = "No job description available.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                    modifier = Modifier.testTag("job_description_empty_${job.dedupKey.take(8)}")
                )
            }

            // Sparse JD WebView Fetcher CTA
            if (job.aboutJob.length < 200 && job.url.isNotBlank()) {
                AssistChip(
                    onClick = onFetchJd,
                    label = { Text("Fetch Full JD in WebView (sparse JD)") },
                    leadingIcon = { Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    modifier = Modifier.testTag("fetch_jd_webview_chip")
                )
            }

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (job.hasTailoredKit) {
                    FilledTonalButton(
                        onClick = onOpenVault,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Open Kit")
                    }
                    OutlinedButton(
                        onClick = { onTailor(true) },
                        enabled = !isTailoring
                    ) {
                        if (isTailoring) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Refresh, contentDescription = "Regenerate kit", modifier = Modifier.size(18.dp))
                        }
                    }
                } else {
                    Button(
                        onClick = { onTailor(false) },
                        enabled = !isTailoring,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("generate_kit_button")
                    ) {
                        if (isTailoring) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Tailoring...")
                        } else {
                            Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Generate Tailored Kit")
                        }
                    }
                }

                if (job.url.isNotBlank()) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(job.url)))
                            }.onFailure {
                                onOpenLinkFailed()
                            }
                        },
                        modifier = Modifier.testTag("apply_link_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = stringResource(R.string.content_desc_open_link),
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Apply")
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchScoreRing(score: Int?) {
    val normalized = ((score ?: 0) / 10f).coerceIn(0f, 1f)
    val ringColor = when {
        score == null -> MaterialTheme.colorScheme.outline
        score >= 7 -> EmeraldSuccess
        score >= 4 -> AmberTertiary
        else -> RoseDanger
    }
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Box(
        modifier = Modifier.size(54.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                style = stroke
            )
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = 360f * normalized,
                useCenter = false,
                style = stroke
            )
        }
        Text(
            text = score?.let { "$it/10" } ?: "--",
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = if (score != null) ringColor else Color.Gray
        )
    }
}
