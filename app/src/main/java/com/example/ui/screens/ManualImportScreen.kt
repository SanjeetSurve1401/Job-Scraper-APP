package com.example.ui.screens

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.AmberTertiary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.RoseDanger
import com.example.ui.viewmodel.JobPulseViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManualImportScreen(
    viewModel: JobPulseViewModel,
    onNavigateToCv: () -> Unit = {},
    onNavigateToVault: () -> Unit = {},
    onNavigateToSettings: () -> Unit = {}
) {
    val uiState by viewModel.manualImportState.collectAsStateWithLifecycle()
    val activeCv by viewModel.activeCvProfile.collectAsStateWithLifecycle()

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .testTag("jd_import_lazy_column"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text(
                    text = "Analyze Job Description",
                    style = MaterialTheme.typography.headlineSmall
                )
                Text(
                    text = "Paste a job description to score your active resume and choose whether to generate a tailored CV & cover letter.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Active CV Banner
            item {
                Surface(
                    onClick = onNavigateToCv,
                    shape = RoundedCornerShape(14.dp),
                    color = if (activeCv != null) {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("jd_active_cv_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Description,
                            contentDescription = null,
                            tint = if (activeCv != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = activeCv?.let { "Active Resume: ${it.label}" } ?: "No Active Resume Selected",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = activeCv?.let {
                                    "${it.fullName.ifBlank { "Candidate" }} • ${it.rawText.length} chars indexed"
                                } ?: "Tap to upload or select a CV profile in the CV tab.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Plain-text Job Description Input Card
            item {
                ElevatedCard(
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = uiState.roleTitle,
                                onValueChange = viewModel::updateJdRoleTitle,
                                label = { Text("Role (optional)") },
                                placeholder = { Text("e.g. Android Engineer") },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("jd_role_input")
                            )
                            OutlinedTextField(
                                value = uiState.companyName,
                                onValueChange = viewModel::updateJdCompanyName,
                                label = { Text("Company (optional)") },
                                placeholder = { Text("e.g. Acme Corp") },
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("jd_company_input")
                            )
                        }

                        OutlinedTextField(
                            value = uiState.jdText,
                            onValueChange = viewModel::updateJdText,
                            label = { Text("Job Description") },
                            placeholder = { Text("Paste the full job description, responsibilities, and required skills here...") },
                            minLines = 6,
                            maxLines = 12,
                            trailingIcon = {
                                if (uiState.jdText.isNotBlank()) {
                                    IconButton(
                                        onClick = viewModel::clearManualImport,
                                        modifier = Modifier.testTag("clear_jd_button")
                                    ) {
                                        Icon(Icons.Default.Clear, contentDescription = "Clear job description")
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("jd_text_input")
                        )

                        Button(
                            onClick = { viewModel.analyzeJobDescription() },
                            enabled = uiState.jdText.isNotBlank() && !uiState.isAnalyzing && !uiState.isGeneratingResume,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("analyze_jd_button")
                        ) {
                            if (uiState.isAnalyzing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Analyzing Resume Score...")
                            } else {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Analyze Resume Score")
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

            // Score & Feedback Card
            uiState.matchScore?.let { score ->
                item {
                    val isStrongFit = score > 6
                    val scoreColor = when {
                        score >= 7 -> EmeraldSuccess
                        score >= 4 -> AmberTertiary
                        else -> RoseDanger
                    }
                    val job = uiState.analyzedJob
                    ElevatedCard(
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("jd_analysis_result_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                JdScoreRing(score = score)
                                Spacer(Modifier.width(14.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (isStrongFit) "Strong Resume Match" else "Needs Tailoring",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = scoreColor,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (job != null) {
                                        Text(
                                            text = "${job.title} • ${job.company}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    Text(
                                        text = if (uiState.isAiScored) "Evaluated by AI" else "Evaluated via Keyword Matcher",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = scoreColor.copy(alpha = 0.14f)
                                ) {
                                    Text(
                                        text = "$score/10",
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = scoreColor,
                                        modifier = Modifier
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                            .testTag("jd_score_value")
                                    )
                                }
                            }

                            if (uiState.scoreExplanation.isNotBlank()) {
                                Text(
                                    text = uiState.scoreExplanation,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            if (uiState.matchedKeywords.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "Matched Skills (${uiState.matchedKeywords.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = EmeraldSuccess
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        uiState.matchedKeywords.take(12).forEach { skill ->
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = EmeraldSuccess.copy(alpha = 0.14f)
                                            ) {
                                                Text(
                                                    text = skill,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = EmeraldSuccess,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (uiState.missingKeywords.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = "Missing / Gap Keywords (${uiState.missingKeywords.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = AmberTertiary
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        uiState.missingKeywords.take(12).forEach { skill ->
                                            Surface(
                                                shape = RoundedCornerShape(8.dp),
                                                color = AmberTertiary.copy(alpha = 0.15f)
                                            ) {
                                                Text(
                                                    text = skill,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = AmberTertiary,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Explicit Prompt Asking User Whether to Generate the Tailored Resume
            if (uiState.awaitGenerateConfirmation && uiState.analyzedJob != null) {
                item {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("jd_generate_prompt_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Do you want to generate a tailored resume for this job?",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Generates a tailored ATS resume (PDF, DOCX, LaTeX), cover letter, and ATS match breakdown in your Vault.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = viewModel::confirmGenerateTailoredResume,
                                    enabled = !uiState.isGeneratingResume,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("jd_confirm_generate_yes_button")
                                ) {
                                    if (uiState.isGeneratingResume) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("Generating...")
                                    } else {
                                        Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Yes, Generate")
                                    }
                                }
                                OutlinedButton(
                                    onClick = viewModel::declineGenerateTailoredResume,
                                    enabled = !uiState.isGeneratingResume,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("jd_confirm_generate_no_button")
                                ) {
                                    Text("No, Skip")
                                }
                            }

                            if (uiState.missingApiKeyForGeneration) {
                                FilledTonalButton(
                                    onClick = onNavigateToSettings,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("jd_open_settings_button")
                                ) {
                                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open Settings to Add API Key")
                                }
                            }
                        }
                    }
                }
            }

            // Generated Bundle Confirmation Card
            uiState.generatedBundleJob?.let { readyJob ->
                item {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = EmeraldSuccess.copy(alpha = 0.14f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("jd_generated_success_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = EmeraldSuccess
                                )
                                Text(
                                    text = "Tailored Resume Ready • ATS ${readyJob.atsScore ?: "--"}%",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = EmeraldSuccess,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                text = "Your tailored CV, cover letter, and LaTeX source for ${readyJob.title} @ ${readyJob.company} are saved.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Button(
                                onClick = onNavigateToVault,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("jd_open_vault_button")
                            ) {
                                Icon(Icons.Default.FolderCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Open in Vault")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JdScoreRing(score: Int) {
    val normalized = (score / 10f).coerceIn(0f, 1f)
    val ringColor = when {
        score >= 7 -> EmeraldSuccess
        score >= 4 -> AmberTertiary
        else -> RoseDanger
    }
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Box(
        modifier = Modifier.size(56.dp),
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
            text = "$score/10",
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = ringColor
        )
    }
}
