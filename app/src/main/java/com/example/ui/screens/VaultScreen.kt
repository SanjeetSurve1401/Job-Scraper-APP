package com.example.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.TailoredBundleInfo
import com.example.ui.components.CodeTextPreviewDialog
import com.example.ui.components.PdfPreviewDialog
import com.example.ui.components.ShareUtils
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.viewmodel.JobPulseViewModel
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun VaultScreen(viewModel: JobPulseViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bundles by viewModel.bundles.collectAsStateWithLifecycle()

    var previewPdfFile by remember { mutableStateOf<File?>(null) }
    var previewCodeFile by remember { mutableStateOf<Pair<String, File>?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refreshBundles()
    }

    if (bundles.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.widthIn(max = 360.dp)
            ) {
                Image(
                    painter = painterResource(id = R.drawable.img_empty_vault_1796232757799),
                    contentDescription = stringResource(R.string.content_desc_empty_vault),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.height(180.dp).fillMaxWidth()
                )
                Text("Tailored Vault Is Empty", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Generate a tailored ATS kit from any job match to inspect A4 PDFs, Word DOCX, Rezume LaTeX, and exportable ZIP bundles here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().widthIn(max = 680.dp),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Tailored Document Vault", style = MaterialTheme.typography.headlineSmall)
                            Text(
                                "${bundles.size} generated application kit(s)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = viewModel::refreshBundles) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh vault")
                        }
                    }
                }

                items(bundles, key = { it.folderPath }) { bundle ->
                    BundleVaultCard(
                        bundle = bundle,
                        onOpenPdf = { path -> previewPdfFile = File(path) },
                        onOpenText = { title, path -> previewCodeFile = title to File(path) },
                        onShareFile = { path, mime -> ShareUtils.shareFile(context, File(path), mime) },
                        onShareZip = {
                            scope.launch {
                                runCatching {
                                    val zip = viewModel.createZipForBundle(bundle.folderPath)
                                    ShareUtils.shareFile(context, zip, "application/zip")
                                }.onFailure {
                                    viewModel.notifyUser("ZIP export failed: ${it.message}")
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    previewPdfFile?.let { file ->
        PdfPreviewDialog(
            file = file,
            onDownloaded = { savedPath -> viewModel.notifyUser("PDF saved to $savedPath") },
            onDismiss = { previewPdfFile = null }
        )
    }

    previewCodeFile?.let { (title, file) ->
        val text = remember(file) { runCatching { file.readText() }.getOrDefault("") }
        CodeTextPreviewDialog(
            title = title,
            content = text,
            file = file,
            mimeType = "text/plain",
            onCopied = { viewModel.notifyUser("Copied $title to clipboard") },
            onDismiss = { previewCodeFile = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BundleVaultCard(
    bundle: TailoredBundleInfo,
    onOpenPdf: (String) -> Unit,
    onOpenText: (String, String) -> Unit,
    onShareFile: (String, String) -> Unit,
    onShareZip: () -> Unit
) {
    ElevatedCard(
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().testTag("vault_bundle_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(bundle.jobTitle, style = MaterialTheme.typography.titleMedium)
                    if (bundle.company.isNotBlank()) {
                        Text(
                            bundle.company,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    bundle.matchScore?.let { ms ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Text(
                                text = "$ms/10",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    bundle.atsScore?.let { ats ->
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
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    text = "ATS $ats%",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EmeraldSuccess
                                )
                            }
                        }
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                bundle.cvPdfPath?.let { path ->
                    AssistChip(
                        onClick = { onOpenPdf(path) },
                        label = { Text("CV PDF") },
                        leadingIcon = { Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                bundle.coverLetterPdfPath?.let { path ->
                    AssistChip(
                        onClick = { onOpenPdf(path) },
                        label = { Text("Cover PDF") },
                        leadingIcon = { Icon(Icons.Default.PictureAsPdf, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                bundle.cvDocxPath?.let { path ->
                    AssistChip(
                        onClick = {
                            onShareFile(
                                path,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                            )
                        },
                        label = { Text("CV DOCX") },
                        leadingIcon = { Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                bundle.coverLetterDocxPath?.let { path ->
                    AssistChip(
                        onClick = {
                            onShareFile(
                                path,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                            )
                        },
                        label = { Text("Cover DOCX") },
                        leadingIcon = { Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                bundle.resumeTexPath?.let { path ->
                    AssistChip(
                        onClick = { onOpenText("tailored_resume.tex", path) },
                        label = { Text("LaTeX .tex") },
                        leadingIcon = { Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                bundle.jobDetailsJsonPath?.let { path ->
                    AssistChip(
                        onClick = { onOpenText("job_details.json", path) },
                        label = { Text("Metadata JSON") },
                        leadingIcon = { Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
            }

            FilledTonalButton(
                onClick = onShareZip,
                modifier = Modifier.fillMaxWidth().testTag("share_zip_bundle_button")
            ) {
                Icon(Icons.Default.FolderZip, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Export & Share Full Bundle (.ZIP)")
            }
        }
    }
}
