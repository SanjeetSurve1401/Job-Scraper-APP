package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.domain.model.AiProvider
import com.example.domain.model.AuthStatus
import com.example.domain.model.SessionSnapshot
import com.example.domain.model.UserAccount
import com.example.ui.components.AuthSessionWebViewDialog
import com.example.ui.components.AuthWebViewPlatform
import com.example.ui.components.ShareUtils
import com.example.ui.theme.AmberTertiary
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.RoseDanger
import com.example.ui.viewmodel.JobPulseViewModel
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: JobPulseViewModel,
    firebaseUser: FirebaseUser? = null,
    focusApiKeySetup: Boolean = false,
    onSkipInitialApiSetup: () -> Unit = {},
    onApiKeySaved: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val cloudStatus by viewModel.firestoreCloudStatus.collectAsStateWithLifecycle()
    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val configuredProviders by viewModel.configuredApiProviders.collectAsStateWithLifecycle()
    val sessionTokens by viewModel.sessionTokens.collectAsStateWithLifecycle()
    val linkedInSession by viewModel.linkedInSession.collectAsStateWithLifecycle()
    val glassdoorSession by viewModel.glassdoorSession.collectAsStateWithLifecycle()
    val isClearingCache by viewModel.isClearingCache.collectAsStateWithLifecycle()

    var activeAuthPlatform by remember { mutableStateOf<AuthWebViewPlatform?>(null) }

    var selectedProvider by remember(settings.provider) { mutableStateOf(settings.provider) }
    var selectedModel by remember(settings.selectedModel) { mutableStateOf(settings.selectedModel) }
    var apiKeyInput by remember(selectedProvider) { mutableStateOf("") }
    var revealKeyBeforeSave by remember(selectedProvider) { mutableStateOf(false) }
    var budgetDraft by remember(settings.maxBudgetUsd) { mutableDoubleStateOf(settings.maxBudgetUsd) }

    val hasSavedKeyForProvider = selectedProvider in configuredProviders

    LaunchedEffect(selectedProvider) {
        apiKeyInput = ""
        revealKeyBeforeSave = false
        if (selectedProvider == settings.provider && settings.selectedModel.isNotBlank()) {
            selectedModel = settings.selectedModel
        } else {
            val providerModels = selectedProvider.availableModels
            if (selectedModel !in providerModels) {
                selectedModel = providerModels.firstOrNull() ?: selectedProvider.defaultModel
            }
        }
    }

    LaunchedEffect(hasSavedKeyForProvider) {
        if (hasSavedKeyForProvider) {
            revealKeyBeforeSave = false
        }
    }

    val hasAccountCard = firebaseUser != null
    LaunchedEffect(focusApiKeySetup) {
        if (focusApiKeySetup) {
            val bannerOrAiIndex = if (hasAccountCard) 3 else 2
            listState.animateScrollToItem(bannerOrAiIndex)
        }
    }

    val importJobsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                viewModel.importScrapedJobsJson(raw)
            }.onFailure {
                viewModel.notifyUser("Failed reading JSON: ${it.message}")
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .testTag("settings_lazy_column"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.testTag("settings_header_title")
                )
            }

            // Google Account & Cloud Status Card (no Sign Out button inside Settings)
            if (firebaseUser != null) {
                item {
                    ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            val displayName = firebaseUser.displayName?.takeIf { it.isNotBlank() }
                                ?: firebaseUser.email?.substringBefore("@")
                                ?: "Google Account"
                            val accountEmail = firebaseUser.email.orEmpty()

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(50),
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
                                            modifier = Modifier.height(14.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = stringResource(R.string.settings_google_account_verified),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = EmeraldSuccess
                                        )
                                    }
                                }
                            }
                            if (accountEmail.isNotBlank()) {
                                Text(
                                    text = accountEmail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            val syncStatusText = when {
                                cloudStatus.lastError != null -> "Firestore sync warning: ${cloudStatus.lastError}"
                                cloudStatus.isSyncing -> stringResource(R.string.settings_cloud_sync_in_progress)
                                cloudStatus.isConnected ->
                                    "${stringResource(R.string.settings_cloud_sync_active)} • ${cloudStatus.cloudCvCount} CVs"
                                else -> "Connected to Cloud Firestore"
                            }
                            Text(
                                text = syncStatusText,
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    cloudStatus.lastError != null -> RoseDanger
                                    cloudStatus.isConnected -> EmeraldSuccess
                                    else -> AmberTertiary
                                }
                            )
                        }
                    }
                }
            }

            // Credentials Section (LinkedIn & Glassdoor)
            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Credentials",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.testTag("settings_credentials_title")
                            )
                        }

                        SessionVaultRow(
                            title = "LinkedIn",
                            session = linkedInSession,
                            onLogin = { activeAuthPlatform = AuthWebViewPlatform.LINKEDIN },
                            onClear = viewModel::clearLinkedInSession,
                            testTag = "linkedin_login_button"
                        )

                        SessionVaultRow(
                            title = "Glassdoor",
                            session = glassdoorSession,
                            onLogin = { activeAuthPlatform = AuthWebViewPlatform.GLASSDOOR },
                            onClear = viewModel::clearGlassdoorSession,
                            testTag = "glassdoor_login_button"
                        )
                    }
                }
            }

            if (focusApiKeySetup) {
                item {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("initial_api_setup_banner")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Complete AI API Key Setup",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Add your Google Gemini or Anthropic Claude API key below to enable AI tailoring, or skip and configure it later in Settings.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            TextButton(
                                onClick = onSkipInitialApiSetup,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .testTag("skip_initial_api_setup_button")
                            ) {
                                Text("Skip & Continue to Home")
                            }
                        }
                    }
                }
            }

            // AI API Key Configuration (Google Gemini & Anthropic Claude only) & Budget Guard
            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "AI API Key Configuration",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.testTag("settings_ai_config_title")
                            )
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AiProvider.entries.forEach { provider ->
                                val isConfigured = provider in configuredProviders
                                FilterChip(
                                    selected = selectedProvider == provider,
                                    onClick = { selectedProvider = provider },
                                    label = {
                                        Text(
                                            if (isConfigured) "${provider.displayName} ✓" else provider.displayName
                                        )
                                    },
                                    modifier = Modifier.testTag("provider_chip_${provider.name.lowercase()}")
                                )
                            }
                        }

                        Text("Model", style = MaterialTheme.typography.labelLarge)

                        val displayedModels = remember(selectedProvider) {
                            selectedProvider.availableModels.distinct().take(10)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            displayedModels.forEach { model ->
                                FilterChip(
                                    selected = selectedModel == model,
                                    onClick = { selectedModel = model },
                                    label = { Text(model, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }

                        OutlinedTextField(
                            value = selectedModel,
                            onValueChange = { selectedModel = it },
                            label = { Text("Active Model ID (or enter custom)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("custom_model_id_input")
                        )

                        if (hasSavedKeyForProvider) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = EmeraldSuccess.copy(alpha = 0.14f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("saved_api_key_badge")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CheckCircle,
                                            contentDescription = null,
                                            tint = EmeraldSuccess,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = "${selectedProvider.displayName} key saved (••••••••)",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = EmeraldSuccess,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                    TextButton(
                                        onClick = { viewModel.deleteProviderApiKey(selectedProvider) },
                                        modifier = Modifier.testTag("delete_api_key_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = "Delete saved API key",
                                            tint = RoseDanger,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("Delete", color = RoseDanger)
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it },
                            label = {
                                Text(
                                    if (hasSavedKeyForProvider) {
                                        "Replace Saved ${selectedProvider.displayName} API Key (Optional)"
                                    } else {
                                        "${selectedProvider.displayName} API Key (Encrypted)"
                                    }
                                )
                            },
                            placeholder = {
                                Text(
                                    if (hasSavedKeyForProvider) {
                                        "Enter a new key only to replace the saved key"
                                    } else {
                                        "Paste your ${selectedProvider.displayName} API key"
                                    }
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (!hasSavedKeyForProvider && revealKeyBeforeSave) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = if (!hasSavedKeyForProvider) {
                                {
                                    IconButton(
                                        onClick = { revealKeyBeforeSave = !revealKeyBeforeSave },
                                        modifier = Modifier.testTag("toggle_api_key_visibility_button")
                                    ) {
                                        Icon(
                                            if (revealKeyBeforeSave) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = "Toggle key visibility"
                                        )
                                    }
                                }
                            } else {
                                null
                            },
                            modifier = Modifier.fillMaxWidth().testTag("ai_api_key_input")
                        )

                        Button(
                            onClick = {
                                val enteredKey = apiKeyInput.trim()
                                viewModel.saveProviderConfig(selectedProvider, selectedModel, enteredKey)
                                apiKeyInput = ""
                                revealKeyBeforeSave = false
                                if (enteredKey.isNotBlank() || hasSavedKeyForProvider) {
                                    onApiKeySaved()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("save_ai_provider_button")
                        ) {
                            Text("Save")
                        }

                        // Live Session Spend & Budget Guard
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Session Spend & Budget Guard", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "$%.4f / $%.2f",
                                            sessionTokens.costUsd,
                                            budgetDraft
                                        ),
                                        fontFamily = JetBrainsMonoFontFamily,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (sessionTokens.costUsd >= budgetDraft) RoseDanger else EmeraldSuccess
                                    )
                                }
                                val ratio = (sessionTokens.costUsd / budgetDraft.coerceAtLeast(0.01)).toFloat().coerceIn(0f, 1f)
                                LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
                                Text(
                                    text = "Input: ${sessionTokens.inputTokens} tok  •  Output: ${sessionTokens.outputTokens} tok  •  Total: ${sessionTokens.totalTokens}",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Cap: $${String.format(Locale.US, "%.2f", budgetDraft)}", style = MaterialTheme.typography.labelMedium)
                                    Slider(
                                        value = budgetDraft.toFloat(),
                                        onValueChange = { budgetDraft = it.toDouble() },
                                        onValueChangeFinished = { viewModel.setMaxBudget(budgetDraft) },
                                        valueRange = 0.25f..10.0f,
                                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("budget_cap_slider")
                                    )
                                    IconButton(onClick = viewModel::resetSessionSpend) {
                                        Icon(Icons.Default.RestartAlt, contentDescription = "Reset session spend")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Matching Preferences
            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text("Matching Preferences", style = MaterialTheme.typography.titleMedium)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("Strict QA Role Isolation", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "Filter out unrelated dev/sales roles when searching QA/SDET jobs",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.strictQaIsolation,
                                onCheckedChange = viewModel::setStrictQaIsolation,
                                modifier = Modifier.testTag("strict_qa_isolation_switch")
                            )
                        }
                    }
                }
            }

            // Data Export/Import & Local Cache
            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text("Data Export & Storage", style = MaterialTheme.typography.titleMedium)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            FilledTonalButton(
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            val json = viewModel.exportScrapedJobsJson()
                                            val file = withContext(Dispatchers.IO) {
                                                val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
                                                File(exportDir, "scraped_jobs.json").also { it.writeText(json) }
                                            }
                                            if (!ShareUtils.shareFile(context, file, "application/json")) {
                                                viewModel.notifyUser("Exported JSON, but no share app was found.")
                                            }
                                        }.onFailure { err ->
                                            viewModel.notifyUser("Export failed: ${err.message}")
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f).testTag("export_scraped_jobs_button")
                            ) {
                                Icon(Icons.Default.Download, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Export JSON")
                            }

                            OutlinedButton(
                                onClick = { importJobsLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                modifier = Modifier.weight(1f).testTag("import_scraped_jobs_button")
                            ) {
                                Icon(Icons.Default.Upload, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Import JSON")
                            }
                        }

                        OutlinedButton(
                            onClick = viewModel::clearLocalJobCache,
                            enabled = !isClearingCache,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("clear_local_cache_button")
                        ) {
                            if (isClearingCache) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Backing up & clearing...")
                            } else {
                                Icon(Icons.Default.DeleteSweep, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Clear Local Job Cache")
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    activeAuthPlatform?.let { platform ->
        AuthSessionWebViewDialog(
            platform = platform,
            onAuthenticated = { cookies, ua ->
                when (platform) {
                    AuthWebViewPlatform.LINKEDIN -> viewModel.saveLinkedInSession(cookies, ua)
                    AuthWebViewPlatform.GLASSDOOR -> viewModel.saveGlassdoorSession(cookies, ua)
                }
                activeAuthPlatform = null
            },
            onDismiss = { activeAuthPlatform = null }
        )
    }
}

@Composable
private fun SessionVaultRow(
    title: String,
    session: SessionSnapshot,
    onLogin: () -> Unit,
    onClear: () -> Unit,
    testTag: String
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))

                if (session.status == AuthStatus.CONNECTED || session.status == AuthStatus.EXPIRED) {
                    val badgeColor = if (session.status == AuthStatus.CONNECTED) EmeraldSuccess else RoseDanger
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = badgeColor.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = session.status.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onLogin,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag(testTag)
                ) {
                    Icon(Icons.AutoMirrored.Filled.Login, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (session.status == AuthStatus.CONNECTED) "Re-Login" else "Login")
                }
                if (session.cookies.isNotBlank()) {
                    OutlinedButton(
                        onClick = onClear,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Clear")
                    }
                }
            }
        }
    }
}
