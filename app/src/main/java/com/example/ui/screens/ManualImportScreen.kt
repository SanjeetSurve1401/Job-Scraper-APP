package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.AmberTertiary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.JobPulseViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManualImportScreen(
    viewModel: JobPulseViewModel
) {
    val context = LocalContext.current
    val uiState by viewModel.manualImportState.collectAsStateWithLifecycle()

    var inputMode by rememberSaveable { mutableIntStateOf(0) } // 0=File/JSON, 1=URL, 2=Glassdoor HTML
    var rawText by rememberSaveable { mutableStateOf("") }
    var jsonUrl by rememberSaveable { mutableStateOf("") }

    val jsonFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                val content = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                rawText = content
                if (inputMode == 2) {
                    viewModel.importGlassdoorHtmlSnapshot(content)
                } else {
                    viewModel.parseManualJsonText(content)
                }
            }.onFailure {
                viewModel.notifyUser("Failed to read file: ${it.message}")
            }
        }
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().widthIn(max = 680.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text(
                    text = "Manual JSON / URL / HTML Import",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = "Smart key normalization for diverse job feeds, ATS batch scoring, and selective document generation.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            item {
                val labels = listOf("JSON / File", "JSON URL", "Glassdoor HTML")
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    labels.forEachIndexed { idx, label ->
                        SegmentedButton(
                            selected = inputMode == idx,
                            onClick = { inputMode = idx },
                            shape = SegmentedButtonDefaults.itemShape(idx, labels.size)
                        ) {
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        when (inputMode) {
                            1 -> {
                                OutlinedTextField(
                                    value = jsonUrl,
                                    onValueChange = { jsonUrl = it },
                                    label = { Text("JSON Endpoint URL (http:// or https://)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth().testTag("manual_json_url_input")
                                )
                                Button(
                                    onClick = { viewModel.fetchManualJsonUrl(jsonUrl) },
                                    enabled = !uiState.isFetching && jsonUrl.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth().testTag("fetch_json_url_button")
                                ) {
                                    if (uiState.isFetching) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                    } else {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text("Fetch & Normalize JSON URL")
                                }
                            }
                            else -> {
                                OutlinedButton(
                                    onClick = {
                                        val mimeTypes = if (inputMode == 2) {
                                            arrayOf("text/html", "text/plain", "*/*")
                                        } else {
                                            arrayOf("application/json", "text/plain", "*/*")
                                        }
                                        jsonFilePicker.launch(mimeTypes)
                                    },
                                    modifier = Modifier.fillMaxWidth().testTag("pick_import_file_button")
                                ) {
                                    Icon(Icons.Default.FileOpen, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (inputMode == 2) "Pick Saved Glassdoor .html File" else "Pick .json File via SAF")
                                }

                                OutlinedTextField(
                                    value = rawText,
                                    onValueChange = { rawText = it },
                                    label = {
                                        Text(
                                            if (inputMode == 2) "Or paste Glassdoor HTML source"
                                            else "Or paste raw JSON (array, object, or wrapped)"
                                        )
                                    },
                                    minLines = 5,
                                    maxLines = 10,
                                    modifier = Modifier.fillMaxWidth().testTag("manual_raw_json_input")
                                )

                                Button(
                                    onClick = {
                                        if (inputMode == 2) {
                                            viewModel.importGlassdoorHtmlSnapshot(rawText)
                                        } else {
                                            viewModel.parseManualJsonText(rawText)
                                        }
                                    },
                                    enabled = rawText.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth().testTag("normalize_json_button")
                                ) {
                                    Icon(Icons.Default.Code, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (inputMode == 2) "Parse Glassdoor RSC Snapshot" else "Normalize & Preview Jobs")
                                }
                            }
                        }

                        if (uiState.statusMessage.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = uiState.statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Preview / Evaluate CTA
            if (uiState.previewJobs.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { viewModel.evaluateImportedBatch() },
                            enabled = !uiState.isEvaluating && !uiState.isGeneratingBatch,
                            modifier = Modifier.weight(1f).height(50.dp).testTag("run_batch_eval_button")
                        ) {
                            if (uiState.isEvaluating || uiState.isGeneratingBatch) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(if (uiState.isEvaluating) "Evaluating..." else "Generating...")
                            } else {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Run ATS Batch Eval (${uiState.previewJobs.size})")
                            }
                        }
                    }
                }
            }

            // Categorized Evaluation Results: Aligned (>6) vs Non-Aligned (<=6)
            if (uiState.evaluatedJobs.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Aligned Jobs (Score > 6): ${uiState.alignedJobs.size}",
                            style = MaterialTheme.typography.titleMedium,
                            color = EmeraldSuccess
                        )
                        FilledTonalButton(
                            onClick = { viewModel.generateDocsForImportedBatch(alignedOnly = true) },
                            enabled = !uiState.isGeneratingBatch && uiState.alignedJobs.isNotEmpty()
                        ) {
                            Text("Generate Aligned")
                        }
                    }
                }

                items(uiState.alignedJobs, key = { "aligned_${it.dedupKey}" }) { job ->
                    ImportJobPreviewRow(
                        title = job.title,
                        company = job.company,
                        location = job.location,
                        salary = job.salary,
                        score = job.matchScore,
                        explanation = job.matchExplanation
                    )
                }

                if (uiState.nonAlignedJobs.isNotEmpty()) {
                    item {
                        Text(
                            text = "Non-Aligned Jobs (Score <= 6): ${uiState.nonAlignedJobs.size}",
                            style = MaterialTheme.typography.titleMedium,
                            color = AmberTertiary,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    items(uiState.nonAlignedJobs, key = { "non_${it.dedupKey}" }) { job ->
                        ImportJobPreviewRow(
                            title = job.title,
                            company = job.company,
                            location = job.location,
                            salary = job.salary,
                            score = job.matchScore,
                            explanation = job.matchExplanation
                        )
                    }
                }
            } else if (uiState.previewJobs.isNotEmpty()) {
                item {
                    Text(
                        text = "Normalized Preview (${uiState.previewJobs.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                items(uiState.previewJobs, key = { "prev_${it.dedupKey}" }) { job ->
                    ImportJobPreviewRow(
                        title = job.title,
                        company = job.company,
                        location = job.location,
                        salary = job.salary,
                        score = null,
                        explanation = job.aboutJob.take(140)
                    )
                }
            }
        }
    }

    // Interactive Scope Action Sheet
    if (uiState.showScopeActionSheet) {
        ModalBottomSheet(onDismissRequest = viewModel::dismissImportScopeSheet) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Select Document Generation Scope",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "${uiState.alignedJobs.size} Aligned (>6)  •  ${uiState.nonAlignedJobs.size} Non-Aligned (<=6)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Button(
                    onClick = { viewModel.generateDocsForImportedBatch(alignedOnly = true) },
                    enabled = uiState.alignedJobs.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().height(50.dp).testTag("gen_docs_aligned_only_button")
                ) {
                    Text("Generate Docs for Aligned Jobs Only (Recommended)")
                }

                FilledTonalButton(
                    onClick = { viewModel.generateDocsForImportedBatch(alignedOnly = false) },
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("gen_docs_all_jobs_button")
                ) {
                    Text("Generate Docs for All Jobs (${uiState.evaluatedJobs.size})")
                }

                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ImportJobPreviewRow(
    title: String,
    company: String,
    location: String,
    salary: String,
    score: Int?,
    explanation: String
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (score != null) {
                    Text(
                        text = "$score/10",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        color = if (score > 6) EmeraldSuccess else AmberTertiary
                    )
                }
            }
            Text(
                text = listOf(company, location, salary).filter { it.isNotBlank() }.joinToString(" • "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (explanation.isNotBlank()) {
                Text(
                    text = explanation,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
