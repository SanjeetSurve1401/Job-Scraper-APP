package com.example.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.example.domain.model.CvProfile
import com.example.ui.theme.EmeraldSuccess
import com.example.ui.viewmodel.JobPulseViewModel

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CvManagerScreen(viewModel: JobPulseViewModel) {
    val context = LocalContext.current
    val profiles by viewModel.allCvProfiles.collectAsStateWithLifecycle()
    val activeProfile by viewModel.activeCvProfile.collectAsStateWithLifecycle()
    val isUploadingCv by viewModel.isUploadingCv.collectAsStateWithLifecycle()

    var editingId by rememberSaveable { mutableLongStateOf(0L) }
    var label by rememberSaveable { mutableStateOf("") }
    var fullName by rememberSaveable { mutableStateOf("") }
    var headline by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    var location by rememberSaveable { mutableStateOf("") }
    var linkedinUrl by rememberSaveable { mutableStateOf("") }
    var githubUrl by rememberSaveable { mutableStateOf("") }
    var educationSummary by rememberSaveable { mutableStateOf("") }
    var rawText by rememberSaveable { mutableStateOf("") }

    var resumeMenuExpanded by remember { mutableStateOf(false) }
    var showClearConfirmDialog by remember { mutableStateOf(false) }

    fun loadIntoForm(profile: CvProfile) {
        editingId = profile.id
        label = profile.label
        fullName = profile.fullName
        headline = profile.headline
        email = profile.email
        phone = profile.phone
        location = profile.location
        linkedinUrl = profile.linkedinUrl
        githubUrl = profile.githubUrl
        educationSummary = profile.educationSummary
        rawText = profile.rawText
    }

    fun clearFormToNewDraft() {
        editingId = 0L
        label = ""
        fullName = ""
        headline = ""
        email = ""
        phone = ""
        location = ""
        linkedinUrl = ""
        githubUrl = ""
        educationSummary = ""
        rawText = ""
    }

    val selectedProfile = remember(profiles, editingId) {
        profiles.firstOrNull { it.id == editingId }
    }

    // Keep form synchronized when initial profiles load or when a previously selected profile is removed
    LaunchedEffect(profiles, activeProfile?.id) {
        if (editingId == 0L && rawText.isBlank() && fullName.isBlank()) {
            val initial = activeProfile ?: profiles.firstOrNull()
            if (initial != null) {
                loadIntoForm(initial)
            }
        } else if (editingId != 0L && profiles.none { it.id == editingId }) {
            val fallback = activeProfile ?: profiles.firstOrNull()
            if (fallback != null) {
                loadIntoForm(fallback)
            } else {
                clearFormToNewDraft()
            }
        }
    }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val suggestedName = resolvePdfDisplayLabel(context, uri)
            viewModel.importCvFromPdf(uri, suggestedName) { extracted ->
                loadIntoForm(extracted)
            }
        }
    }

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
                    Column(modifier = Modifier.weight(1f)) {
                        Text("CV & Candidate Profile", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Upload a CV or manage multiple resumes. Tailored applications use your Default resume.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = ::clearFormToNewDraft,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("new_cv_profile_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("New")
                    }
                }
            }

            // Multiple Resume Dropdown Selector
            if (profiles.isNotEmpty()) {
                item {
                    ElevatedCard(
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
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
                                Text(
                                    text = "Saved Resumes (${profiles.size})",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                activeProfile?.let { defaultCv ->
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = EmeraldSuccess.copy(alpha = 0.16f)
                                    ) {
                                        Text(
                                            text = "Default: ${defaultCv.label}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = EmeraldSuccess,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }

                            ExposedDropdownMenuBox(
                                expanded = resumeMenuExpanded,
                                onExpandedChange = { resumeMenuExpanded = !resumeMenuExpanded }
                            ) {
                                val dropdownDisplayText = when {
                                    selectedProfile != null && selectedProfile.isActive ->
                                        "${selectedProfile.label} (Default)"
                                    selectedProfile != null ->
                                        selectedProfile.label
                                    else ->
                                        "New Unsaved Draft — select a resume"
                                }
                                OutlinedTextField(
                                    value = dropdownDisplayText,
                                    onValueChange = {},
                                    readOnly = true,
                                    singleLine = true,
                                    label = { Text("Selected Resume") },
                                    leadingIcon = {
                                        Icon(Icons.Default.Description, contentDescription = null)
                                    },
                                    trailingIcon = {
                                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = resumeMenuExpanded)
                                    },
                                    modifier = Modifier
                                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                        .fillMaxWidth()
                                        .testTag("resume_dropdown_selector")
                                )

                                ExposedDropdownMenu(
                                    expanded = resumeMenuExpanded,
                                    onDismissRequest = { resumeMenuExpanded = false }
                                ) {
                                    profiles.forEach { profile ->
                                        val isSelected = profile.id == editingId
                                        DropdownMenuItem(
                                            text = {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = profile.label,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        if (profile.fullName.isNotBlank()) {
                                                            Text(
                                                                text = profile.fullName,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        }
                                                    }
                                                    if (profile.isActive) {
                                                        Spacer(Modifier.width(8.dp))
                                                        Surface(
                                                            shape = RoundedCornerShape(50),
                                                            color = EmeraldSuccess.copy(alpha = 0.16f)
                                                        ) {
                                                            Text(
                                                                text = "Default",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = EmeraldSuccess,
                                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                            leadingIcon = {
                                                if (isSelected) {
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = "Selected",
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            },
                                            onClick = {
                                                loadIntoForm(profile)
                                                resumeMenuExpanded = false
                                            },
                                            modifier = Modifier.testTag("resume_dropdown_item_${profile.id}")
                                        )
                                    }
                                }
                            }

                            if (selectedProfile != null && !selectedProfile.isActive) {
                                OutlinedButton(
                                    onClick = { viewModel.setActiveCv(selectedProfile.id) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("set_default_resume_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Set '${selectedProfile.label}' as Default")
                                }
                            }
                        }
                    }
                }
            }

            // Upload CV + Editable Form
            item {
                ElevatedCard(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) },
                            enabled = !isUploadingCv,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("upload_cv_pdf_button")
                        ) {
                            if (isUploadingCv) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Uploading CV...")
                            } else {
                                Icon(Icons.Default.UploadFile, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Upload CV")
                            }
                        }

                        AnimatedVisibility(visible = isUploadingCv) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("cv_upload_loader")
                                )
                                Text(
                                    text = "Extracting text and profile details...",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        OutlinedTextField(
                            value = label,
                            onValueChange = { label = it },
                            label = { Text("Resume Name / Label") },
                            placeholder = { Text("e.g. QA Automation Resume") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("cv_label_input")
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = fullName,
                                onValueChange = { fullName = it },
                                label = { Text("Full Name") },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("cv_name_input")
                            )
                            OutlinedTextField(
                                value = location,
                                onValueChange = { location = it },
                                label = { Text("Current City / Location") },
                                placeholder = { Text("e.g. Ratnagiri, Maharashtra") },
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("cv_location_input")
                            )
                        }
                        Text(
                            text = "Current City / Location is printed in your tailored CV header (your target job search city is set on the Home tab).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        OutlinedTextField(
                            value = headline,
                            onValueChange = { headline = it },
                            label = { Text("Target Headline") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("cv_headline_input")
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = email,
                                onValueChange = { email = it },
                                label = { Text("Email") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = phone,
                                onValueChange = { phone = it },
                                label = { Text("Phone") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedTextField(
                                value = linkedinUrl,
                                onValueChange = { linkedinUrl = it },
                                label = { Text("LinkedIn URL") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = githubUrl,
                                onValueChange = { githubUrl = it },
                                label = { Text("GitHub URL") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        OutlinedTextField(
                            value = educationSummary,
                            onValueChange = { educationSummary = it },
                            label = { Text("Education Summary") },
                            singleLine = false,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth().testTag("cv_education_input")
                        )

                        OutlinedTextField(
                            value = rawText,
                            onValueChange = { rawText = it },
                            label = { Text("Resume Text (Experience, Skills & Projects)") },
                            placeholder = { Text("Paste or edit your full resume text for matching and AI tailoring...") },
                            minLines = 4,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth().testTag("cv_raw_text_input")
                        )

                        Spacer(Modifier.height(2.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { showClearConfirmDialog = true },
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 50.dp)
                                    .testTag("clear_cv_button")
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Clear")
                            }

                            Button(
                                onClick = {
                                    val synthesizedRaw = rawText.trim().ifBlank {
                                        listOf(
                                            fullName.trim(),
                                            headline.trim(),
                                            email.trim(),
                                            phone.trim(),
                                            location.trim(),
                                            linkedinUrl.trim(),
                                            githubUrl.trim(),
                                            educationSummary.trim()
                                        ).filter { it.isNotBlank() }.joinToString("\n")
                                    }
                                    if (synthesizedRaw.isBlank()) {
                                        viewModel.notifyUser("Upload a CV PDF or fill in your profile details first.")
                                        return@Button
                                    }
                                    val finalLabel = label.trim().ifBlank {
                                        fullName.trim().takeIf { it.isNotBlank() }?.let { "$it Resume" }
                                            ?: "Resume ${profiles.size + 1}"
                                    }
                                    val preserveDefault = selectedProfile?.isActive ?: profiles.isEmpty()
                                    val preservedCerts = selectedProfile?.certificationsSummary.orEmpty()
                                    viewModel.saveCvProfile(
                                        profile = CvProfile(
                                            id = editingId,
                                            label = finalLabel,
                                            rawText = synthesizedRaw,
                                            fullName = fullName.trim(),
                                            email = email.trim(),
                                            phone = phone.trim(),
                                            linkedinUrl = linkedinUrl.trim(),
                                            githubUrl = githubUrl.trim(),
                                            location = location.trim(),
                                            headline = headline.trim(),
                                            educationSummary = educationSummary.trim(),
                                            certificationsSummary = preservedCerts,
                                            isActive = preserveDefault
                                        ),
                                        makeActive = preserveDefault,
                                        onSaved = { saved ->
                                            editingId = saved.id
                                            label = saved.label
                                            rawText = saved.rawText
                                        }
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 50.dp)
                                    .testTag("save_cv_profile_button")
                            ) {
                                Icon(Icons.Default.Save, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Save")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirmDialog) {
        val targetName = selectedProfile?.label?.takeIf { it.isNotBlank() }
            ?: label.trim().takeIf { it.isNotBlank() }
            ?: fullName.trim().takeIf { it.isNotBlank() }
            ?: "this resume"

        AlertDialog(
            onDismissRequest = { showClearConfirmDialog = false },
            title = { Text("Clear '$targetName'?") },
            text = {
                Text(
                    if (editingId != 0L) {
                        "This removes '$targetName' and clears its details. All other saved resumes remain unaffected."
                    } else {
                        "Clear all form fields for '$targetName'? Saved resumes remain unaffected."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val idToDelete = editingId
                        showClearConfirmDialog = false
                        clearFormToNewDraft()
                        if (idToDelete != 0L) {
                            viewModel.deleteCv(idToDelete)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.testTag("confirm_clear_cv_button")
                ) {
                    Text("Clear")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirmDialog = false },
                    modifier = Modifier.testTag("cancel_clear_cv_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

private fun resolvePdfDisplayLabel(context: Context, uri: Uri): String {
    val fileName = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }.getOrNull()
    val rawName = fileName ?: uri.lastPathSegment?.substringAfterLast('/') ?: return ""
    return rawName.replace(Regex("""(?i)\.pdf$"""), "").trim()
}
