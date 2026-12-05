package com.example.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.example.data.ai.BudgetExceededException
import com.example.data.ai.RateLimitExhaustedException
import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.PdfCvExtractor
import com.example.data.firebase.FirestoreCloudStatus
import com.example.data.firebase.FirestoreUserProfile
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.prefs.AppPreferences
import com.example.data.prefs.UserSettings
import com.example.data.remote.CategoryCounts
import com.example.data.remote.JobCategoryFilter
import com.example.data.remote.MongoAuthService
import com.example.data.remote.PaginatedJobsResponse
import com.example.data.repository.JobPulseRepository
import com.example.data.scraper.GlassdoorScraper
import com.example.data.security.SecureVault
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.example.domain.engine.JobJsonNormalizer
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.model.PipelineProgress
import com.example.domain.model.SearchConfig
import com.example.domain.model.SessionSnapshot
import com.example.domain.model.TailoredBundleInfo
import com.example.domain.model.TokenUsage
import com.example.domain.model.UserAccount
import com.example.domain.pipeline.PipelineOrchestrator
import com.example.worker.JobPulsePipelineWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class MatchesPageUiState(
    val category: JobCategoryFilter = JobCategoryFilter.ALL,
    val searchQuery: String = "",
    val page: Int = 1,
    val pageSize: Int = PaginatedJobsResponse.DEFAULT_PAGE_SIZE,
    val totalItems: Int = 0,
    val totalPages: Int = 1,
    val items: List<JobDomain> = emptyList(),
    val counts: CategoryCounts = CategoryCounts(),
    val isLoading: Boolean = false,
    val isMongoSource: Boolean = false,
    val errorMessage: String? = null
)

data class ManualImportUiState(
    val previewJobs: List<JobDomain> = emptyList(),
    val evaluatedJobs: List<JobDomain> = emptyList(),
    val isFetching: Boolean = false,
    val isEvaluating: Boolean = false,
    val isGeneratingBatch: Boolean = false,
    val statusMessage: String = "",
    val showScopeActionSheet: Boolean = false
) {
    val alignedJobs: List<JobDomain> get() = evaluatedJobs.filter { (it.matchScore ?: 0) > 6 }
    val nonAlignedJobs: List<JobDomain> get() = evaluatedJobs.filter { (it.matchScore ?: 0) <= 6 }
}

@HiltViewModel
class JobPulseViewModel @Inject constructor(
    private val repository: JobPulseRepository,
    private val orchestrator: PipelineOrchestrator,
    private val llmClient: UnifiedLlmClient,
    private val pdfCvExtractor: PdfCvExtractor,
    private val glassdoorScraper: GlassdoorScraper,
    private val appPreferences: AppPreferences,
    private val secureVault: SecureVault,
    private val mongoAuthService: MongoAuthService,
    private val firestoreUserRepository: FirestoreUserRepository,
    private val firebaseAuth: FirebaseAuth,
    private val workManager: WorkManager
) : ViewModel() {

    val allJobs: StateFlow<List<JobDomain>> = repository.allJobs.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val allCvProfiles: StateFlow<List<CvProfile>> = repository.allCvProfiles.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val activeCvProfile: StateFlow<CvProfile?> = repository.activeCvProfile.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    val userSettings: StateFlow<UserSettings> = appPreferences.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UserSettings()
    )

    val sessionTokens: StateFlow<TokenUsage> = repository.sessionTokenUsage.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = TokenUsage()
    )

    val pipelineProgress: StateFlow<PipelineProgress> = orchestrator.progress

    private val _isStartingPipeline = MutableStateFlow(false)
    val isPipelineBusy: StateFlow<Boolean> = combine(
        _isStartingPipeline,
        orchestrator.progress
    ) { starting, progress ->
        starting || progress.isRunning
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = false
    )

    val currentUser: StateFlow<UserAccount?> = secureVault.userSession
    val configuredApiProviders: StateFlow<Set<AiProvider>> = secureVault.configuredProviders
    val linkedInSession: StateFlow<SessionSnapshot> = secureVault.linkedInSession
    val glassdoorSession: StateFlow<SessionSnapshot> = secureVault.glassdoorSession

    private val _bundles = MutableStateFlow<List<TailoredBundleInfo>>(emptyList())
    val bundles: StateFlow<List<TailoredBundleInfo>> = _bundles.asStateFlow()

    private val _tailoringJobKeys = MutableStateFlow<Set<String>>(emptySet())
    val tailoringJobKeys: StateFlow<Set<String>> = _tailoringJobKeys.asStateFlow()

    private val _manualImportState = MutableStateFlow(ManualImportUiState())
    val manualImportState: StateFlow<ManualImportUiState> = _manualImportState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _pendingInitialApiSetup = MutableStateFlow(false)
    val pendingInitialApiSetup: StateFlow<Boolean> = _pendingInitialApiSetup.asStateFlow()

    private val _isUploadingCv = MutableStateFlow(false)
    val isUploadingCv: StateFlow<Boolean> = _isUploadingCv.asStateFlow()

    private val _isClearingCache = MutableStateFlow(false)
    val isClearingCache: StateFlow<Boolean> = _isClearingCache.asStateFlow()

    private val _matchesPageState = MutableStateFlow(MatchesPageUiState())
    val matchesPageState: StateFlow<MatchesPageUiState> = _matchesPageState.asStateFlow()

    private val _firestoreCloudStatus = MutableStateFlow(FirestoreCloudStatus())
    val firestoreCloudStatus: StateFlow<FirestoreCloudStatus> = _firestoreCloudStatus.asStateFlow()

    private val _firestoreUserProfile = MutableStateFlow<FirestoreUserProfile?>(null)
    val firestoreUserProfile: StateFlow<FirestoreUserProfile?> = _firestoreUserProfile.asStateFlow()

    private var matchesQueryJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var firestoreSyncJobs: List<Job> = emptyList()
    private var activeFirestoreUid: String? = null

    init {
        viewModelScope.launch { repository.purgeLegacyLocalJobsCache() }
        refreshBundles()
        refreshMatchesPage()
        // Auto-refresh ephemeral in-memory pagination when Room/MongoDB is not primary
        viewModelScope.launch {
            repository.allJobs.collect {
                if (!repository.isMongoCloudPrimary()) {
                    loadMatchesPageInternal(
                        category = _matchesPageState.value.category,
                        searchQuery = _matchesPageState.value.searchQuery,
                        page = _matchesPageState.value.page,
                        showLoadingSpinner = false
                    )
                }
            }
        }
    }

    /**
     * Starts real-time Firestore snapshot sync strictly for the authenticated Google user.
     * Never called while signed out.
     */
    fun startFirestoreSyncForUser(user: FirebaseUser) {
        val uid = user.uid
        if (uid.isBlank() || activeFirestoreUid == uid) return
        stopFirestoreSync()
        activeFirestoreUid = uid
        _firestoreCloudStatus.value = FirestoreCloudStatus(isConnected = false, isSyncing = true)

        val bootstrapJob = viewModelScope.launch {
            val settings = appPreferences.getSettingsOnce()
            val result = firestoreUserRepository.upsertUserProfile(user, settings)
            if (result.isFailure) {
                _firestoreCloudStatus.value = _firestoreCloudStatus.value.copy(
                    isSyncing = false,
                    lastError = result.exceptionOrNull()?.message
                )
            }
        }

        val profileJob = viewModelScope.launch {
            try {
                firestoreUserRepository.observeUserProfile(uid).collect { profile ->
                    _firestoreUserProfile.value = profile
                    if (profile != null) {
                        val remoteTheme = profile.darkThemePreference
                        if (!remoteTheme.isNullOrBlank() && remoteTheme != userSettings.value.darkThemePreference) {
                            appPreferences.setDarkThemePreference(remoteTheme)
                        }
                        _firestoreCloudStatus.value = _firestoreCloudStatus.value.copy(
                            isConnected = true,
                            isSyncing = false,
                            lastSyncedAtMs = System.currentTimeMillis(),
                            lastError = null
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _firestoreCloudStatus.value = _firestoreCloudStatus.value.copy(
                    isSyncing = false,
                    lastError = e.message ?: "Profile sync error"
                )
            }
        }

        val cvJob = viewModelScope.launch {
            try {
                firestoreUserRepository.observeCvProfiles(uid).collect { cloudProfiles ->
                    repository.syncCvProfilesFromCloud(cloudProfiles)
                    _firestoreCloudStatus.value = _firestoreCloudStatus.value.copy(
                        isConnected = true,
                        isSyncing = false,
                        cloudCvCount = cloudProfiles.size,
                        lastSyncedAtMs = System.currentTimeMillis(),
                        lastError = null
                    )
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _firestoreCloudStatus.value = _firestoreCloudStatus.value.copy(
                    isSyncing = false,
                    lastError = e.message ?: "CV sync error"
                )
            }
        }

        val mongoUserSyncJob = viewModelScope.launch {
            val syncResult = mongoAuthService.syncAuthenticatedGoogleUser(
                firebaseUid = uid,
                displayName = user.displayName,
                email = user.email
            )
            syncResult.onSuccess { account ->
                val provName = account.preferredProvider
                val prov = provName?.let { runCatching { AiProvider.valueOf(it) }.getOrNull() }
                if (prov != null) {
                    val model = account.preferredModel?.takeIf { it.isNotBlank() } ?: prov.defaultModel
                    appPreferences.setProviderAndModel(prov, model)
                }
                _pendingInitialApiSetup.value =
                    !account.initialApiSetupCompleted && secureVault.configuredProviders.value.isEmpty()
                refreshMatchesPage(showSpinner = false)
            }
        }

        firestoreSyncJobs = listOf(bootstrapJob, profileJob, cvJob, mongoUserSyncJob)
    }

    fun completeInitialApiSetup() {
        _pendingInitialApiSetup.value = false
        val email = resolveActiveUserEmail() ?: return
        viewModelScope.launch {
            mongoAuthService.markInitialApiSetupCompleted(email)
        }
    }

    fun stopFirestoreSync() {
        firestoreSyncJobs.forEach { it.cancel() }
        firestoreSyncJobs = emptyList()
        activeFirestoreUid = null
        _pendingInitialApiSetup.value = false
        _firestoreUserProfile.value = null
        _firestoreCloudStatus.value = FirestoreCloudStatus()
    }

    suspend fun prepareForGoogleSignOut() {
        stopFirestoreSync()
        mongoAuthService.signOut()
        secureVault.clearAllApiKeys()
        repository.clearUserSessionLocalCache()
    }

    fun selectMatchesCategory(category: JobCategoryFilter) {
        if (_matchesPageState.value.category == category && _matchesPageState.value.page == 1 && _matchesPageState.value.errorMessage == null) {
            return
        }
        searchDebounceJob?.cancel()
        loadMatchesPageInternal(
            category = category,
            searchQuery = _matchesPageState.value.searchQuery,
            page = 1,
            showLoadingSpinner = true
        )
    }

    fun updateMatchesSearchQuery(query: String) {
        _matchesPageState.value = _matchesPageState.value.copy(searchQuery = query)
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch {
            delay(350)
            loadMatchesPageInternal(
                category = _matchesPageState.value.category,
                searchQuery = query,
                page = 1,
                showLoadingSpinner = true
            )
        }
    }

    fun submitMatchesSearchNow() {
        searchDebounceJob?.cancel()
        loadMatchesPageInternal(
            category = _matchesPageState.value.category,
            searchQuery = _matchesPageState.value.searchQuery,
            page = 1,
            showLoadingSpinner = true
        )
    }

    fun goToMatchesPage(page: Int) {
        val current = _matchesPageState.value
        val target = page.coerceIn(1, current.totalPages.coerceAtLeast(1))
        if (target == current.page && !current.isLoading && current.errorMessage == null) return
        loadMatchesPageInternal(
            category = current.category,
            searchQuery = current.searchQuery,
            page = target,
            showLoadingSpinner = true
        )
    }

    fun refreshMatchesPage(showSpinner: Boolean = true) {
        val current = _matchesPageState.value
        loadMatchesPageInternal(
            category = current.category,
            searchQuery = current.searchQuery,
            page = current.page,
            showLoadingSpinner = showSpinner
        )
    }

    private fun loadMatchesPageInternal(
        category: JobCategoryFilter,
        searchQuery: String,
        page: Int,
        showLoadingSpinner: Boolean
    ) {
        matchesQueryJob?.cancel()
        matchesQueryJob = viewModelScope.launch {
            val cloudPrimary = repository.isMongoCloudPrimary()
            _matchesPageState.value = _matchesPageState.value.copy(
                category = category,
                searchQuery = searchQuery,
                page = page.coerceAtLeast(1),
                isLoading = showLoadingSpinner,
                isMongoSource = cloudPrimary,
                errorMessage = null
            )

            val result = repository.queryPaginatedJobs(
                category = category,
                searchQuery = searchQuery,
                page = page.coerceAtLeast(1),
                pageSize = PaginatedJobsResponse.DEFAULT_PAGE_SIZE
            )

            result.onSuccess { response ->
                _matchesPageState.value = MatchesPageUiState(
                    category = response.category,
                    searchQuery = searchQuery,
                    page = response.page,
                    pageSize = response.pageSize,
                    totalItems = response.totalItems,
                    totalPages = response.totalPages,
                    items = response.items,
                    counts = response.counts,
                    isLoading = false,
                    isMongoSource = response.isMongoSource,
                    errorMessage = null
                )
            }.onFailure { err ->
                _matchesPageState.value = _matchesPageState.value.copy(
                    isLoading = false,
                    isMongoSource = cloudPrimary,
                    errorMessage = err.message ?: "Failed to load jobs from MongoDB"
                )
            }
        }
    }

    fun consumeSnackbar() {
        _snackbarMessage.value = null
    }

    fun notifyUser(message: String) {
        _snackbarMessage.value = message
    }

    // -------------------------------------------------------------------------
    // MODE 1 & MODE 2: DIRECT PIPELINE EXECUTION
    // -------------------------------------------------------------------------
    fun startFullScrapePipeline(config: SearchConfig) {
        if (_isStartingPipeline.value || orchestrator.progress.value.isRunning) return
        _isStartingPipeline.value = true
        viewModelScope.launch {
            try {
                val activeCv = repository.getActiveCvOnce()
                if (activeCv == null) {
                    val msg = "Upload or create an active CV in the CV tab first."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_CV)
                    notifyUser(msg)
                    return@launch
                }

                val settings = appPreferences.getSettingsOnce()
                if (!secureVault.hasApiKey(settings.provider)) {
                    val msg = "No ${settings.provider.displayName} API key saved. Open Settings to add your key."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_API_KEY)
                    notifyUser(msg)
                    return@launch
                }

                appPreferences.saveSearchDefaults(
                    role = config.targetRole,
                    location = config.location,
                    experience = config.experience,
                    limit = config.limit
                )

                val sourceNames = config.sources.joinToString(" & ") { it.displayName }
                notifyUser("Running pipeline ($sourceNames)...")
                orchestrator.launchFullScrapeInBackground(config.copy(useAiScoring = true)) {
                    refreshBundles()
                    refreshMatchesPage(showSpinner = false)
                }
            } finally {
                _isStartingPipeline.value = false
            }
        }
    }

    /**
     * Unified Home "Scrape Jobs" launch entry point:
     * - Auto-Tailor OFF -> Free Offline Keyword Match (0 AI calls, no API key required)
     * - Auto-Tailor ON  -> Free Offline Keyword Match + AI Tailored CV & Cover Letter generation for >6 matches
     */
    fun startScrapeJobsPipeline(config: SearchConfig) {
        if (_isStartingPipeline.value || orchestrator.progress.value.isRunning) return
        _isStartingPipeline.value = true
        viewModelScope.launch {
            try {
                if (config.autoTailorRecommended) {
                    val activeCv = repository.getActiveCvOnce()
                    if (activeCv == null) {
                        val msg = "Upload or create an active CV in the CV tab to auto-tailor resumes."
                        orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_CV)
                        notifyUser(msg)
                        return@launch
                    }

                    val settings = appPreferences.getSettingsOnce()
                    if (!secureVault.hasApiKey(settings.provider)) {
                        val msg = "No ${settings.provider.displayName} API key saved. Open Settings to add a key for Auto-Tailor."
                        orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_API_KEY)
                        notifyUser(msg)
                        return@launch
                    }
                }

                appPreferences.saveSearchDefaults(
                    role = config.targetRole,
                    location = config.location,
                    experience = config.experience,
                    limit = config.limit
                )

                val sourceNames = config.sources.joinToString(" & ") { it.displayName }
                val modeNote = if (config.autoTailorRecommended) {
                    "Scraping $sourceNames + Auto-Tailoring (>6)..."
                } else {
                    "Scraping $sourceNames (Offline Match • 0 AI calls)..."
                }
                notifyUser(modeNote)
                orchestrator.launchFullScrapeInBackground(
                    config.copy(
                        useAiScoring = false,
                        forceRescore = false
                    )
                ) {
                    refreshBundles()
                    refreshMatchesPage(showSpinner = false)
                }
            } finally {
                _isStartingPipeline.value = false
            }
        }
    }

    fun startScrapeOnlyPipeline(config: SearchConfig) {
        if (_isStartingPipeline.value || orchestrator.progress.value.isRunning) return
        _isStartingPipeline.value = true
        viewModelScope.launch {
            try {
                appPreferences.saveSearchDefaults(
                    role = config.targetRole,
                    location = config.location,
                    experience = config.experience,
                    limit = config.limit
                )

                val sourceNames = config.sources.joinToString(" & ") { it.displayName }
                notifyUser("Scraping $sourceNames (Offline Match • 0 AI calls)...")
                orchestrator.launchFullScrapeInBackground(
                    config.copy(
                        useAiScoring = false,
                        autoTailorRecommended = false
                    )
                ) {
                    refreshMatchesPage(showSpinner = false)
                }
            } finally {
                _isStartingPipeline.value = false
            }
        }
    }

    fun startMatchOnlyPipeline(forceRescore: Boolean = false) {
        if (_isStartingPipeline.value || orchestrator.progress.value.isRunning) return
        _isStartingPipeline.value = true
        viewModelScope.launch {
            try {
                val activeCv = repository.getActiveCvOnce()
                if (activeCv == null) {
                    val msg = "Upload or create an active CV in the CV tab first."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_CV)
                    notifyUser(msg)
                    return@launch
                }

                val settings = appPreferences.getSettingsOnce()
                if (!secureVault.hasApiKey(settings.provider)) {
                    val msg = "No ${settings.provider.displayName} API key saved. Open Settings to add your key."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_API_KEY)
                    notifyUser(msg)
                    return@launch
                }

                notifyUser("Running Match-Only evaluation...")
                orchestrator.launchMatchOnlyInBackground(forceRescoreAll = forceRescore) {
                    refreshBundles()
                    refreshMatchesPage(showSpinner = false)
                }
            } finally {
                _isStartingPipeline.value = false
            }
        }
    }

    fun pausePipeline() = orchestrator.pause()
    fun resumePipeline() = orchestrator.resume()
    fun cancelPipeline() {
        _isStartingPipeline.value = false
        orchestrator.requestCancel()
        workManager.cancelUniqueWork(JobPulsePipelineWorker.UNIQUE_WORK_NAME)
    }
    fun isPipelinePaused(): Boolean = orchestrator.isPaused()

    // -------------------------------------------------------------------------
    // JOB MATCH ACTIONS & SINGLE-JOB TAILORING
    // -------------------------------------------------------------------------
    fun generateTailoredKit(job: JobDomain, forceRegenerate: Boolean = false) {
        viewModelScope.launch {
            val activeCv = repository.getActiveCvOnce()
            if (activeCv == null) {
                notifyUser("Please upload or create an active CV profile first.")
                return@launch
            }
            _tailoringJobKeys.value = _tailoringJobKeys.value + job.dedupKey
            try {
                val updated = repository.generateTailoredKitForJob(job, activeCv, forceRegenerate)
                refreshBundles()
                refreshMatchesPage(showSpinner = false)
                notifyUser("Tailored kit ready for ${updated.company} (ATS ${updated.atsScore ?: "--"}%)")
            } catch (e: BudgetExceededException) {
                notifyUser(e.message ?: "Budget limit reached")
            } catch (t: Throwable) {
                notifyUser("Tailoring failed: ${t.message}")
            } finally {
                _tailoringJobKeys.value = _tailoringJobKeys.value - job.dedupKey
            }
        }
    }

    fun updateJobDescriptionFromWebView(dedupKey: String, extractedDescription: String) {
        viewModelScope.launch {
            if (extractedDescription.isBlank()) {
                notifyUser("No description text found on page.")
                return@launch
            }
            repository.updateJobDescription(dedupKey, extractedDescription)
            refreshMatchesPage(showSpinner = false)
            notifyUser("Full JD captured (${extractedDescription.length} chars)!")
        }
    }

    fun deleteJob(dedupKey: String) {
        viewModelScope.launch {
            repository.deleteJob(dedupKey)
                .onSuccess { deleted ->
                    refreshMatchesPage(showSpinner = false)
                    if (deleted > 0) {
                        notifyUser("Backed up to archive & removed from Matches")
                    }
                }
                .onFailure { err ->
                    notifyUser("Could not delete job safely (backup failed): ${err.message}")
                }
        }
    }

    // -------------------------------------------------------------------------
    // MODE 3: MANUAL JSON / URL / GLASSDOOR HTML IMPORT
    // -------------------------------------------------------------------------
    fun parseManualJsonText(rawJson: String) {
        viewModelScope.launch {
            runCatching {
                val normalized = JobJsonNormalizer.normalizeJsonPayload(rawJson)
                if (normalized.isEmpty()) {
                    _manualImportState.value = _manualImportState.value.copy(
                        statusMessage = "No job records detected in JSON payload."
                    )
                } else {
                    _manualImportState.value = ManualImportUiState(
                        previewJobs = normalized,
                        statusMessage = "Normalized ${normalized.size} job(s). Ready for ATS batch evaluation."
                    )
                }
            }.onFailure { err ->
                _manualImportState.value = _manualImportState.value.copy(
                    statusMessage = "JSON parse error: ${err.message}"
                )
            }
        }
    }

    fun fetchManualJsonUrl(url: String) {
        viewModelScope.launch {
            _manualImportState.value = _manualImportState.value.copy(
                isFetching = true,
                statusMessage = "Fetching JSON from URL..."
            )
            runCatching {
                val body = repository.fetchJsonFromUrl(url)
                val normalized = JobJsonNormalizer.normalizeJsonPayload(body)
                _manualImportState.value = ManualImportUiState(
                    previewJobs = normalized,
                    statusMessage = "Fetched & normalized ${normalized.size} job(s) from URL."
                )
            }.onFailure { err ->
                _manualImportState.value = _manualImportState.value.copy(
                    isFetching = false,
                    statusMessage = "URL fetch failed: ${err.message}"
                )
            }
        }
    }

    fun importGlassdoorHtmlSnapshot(html: String) {
        viewModelScope.launch {
            val parsed = glassdoorScraper.parseLocalHtmlSnapshot(html)
            if (parsed.isEmpty()) {
                _manualImportState.value = _manualImportState.value.copy(
                    statusMessage = "No Glassdoor RSC jobListings found in HTML snapshot."
                )
            } else {
                _manualImportState.value = ManualImportUiState(
                    previewJobs = parsed,
                    statusMessage = "Parsed ${parsed.size} Glassdoor job(s) from HTML snapshot."
                )
            }
        }
    }

    fun evaluateImportedBatch() {
        viewModelScope.launch {
            val activeCv = repository.getActiveCvOnce()
            if (activeCv == null) {
                notifyUser("Please add an active CV profile before running batch evaluation.")
                return@launch
            }
            val jobs = _manualImportState.value.previewJobs
            if (jobs.isEmpty()) return@launch

            _manualImportState.value = _manualImportState.value.copy(
                isEvaluating = true,
                statusMessage = "Evaluating ${jobs.size} imported jobs against '${activeCv.label}'..."
            )

            val cvText = activeCv.buildAugmentedCvText()
            val evaluated = mutableListOf<JobDomain>()
            val chunks = jobs.chunked(PipelineOrchestrator.SCORE_BATCH_SIZE)
            try {
                for ((chunkIdx, chunk) in chunks.withIndex()) {
                    _manualImportState.value = _manualImportState.value.copy(
                        statusMessage = "Batch scoring ${chunk.size} imported job(s) (${chunkIdx + 1}/${chunks.size})..."
                    )
                    val batchScores = llmClient.getBatchMatchScores(cvText, chunk)
                    for (job in chunk) {
                        val scoreRes = batchScores[job.dedupKey] ?: continue
                        val scored = job.copy(
                            matchScore = scoreRes.score,
                            matchExplanation = scoreRes.explanation,
                            isRecommended = scoreRes.score > 6,
                            cvHashAtEval = activeCv.cvHash,
                            inputTokens = scoreRes.inputTokens,
                            outputTokens = scoreRes.outputTokens,
                            costUsd = scoreRes.costUsd
                        )
                        val saved = repository.upsertMergingSources(scored)
                        evaluated.add(saved)
                    }
                }
                refreshMatchesPage(showSpinner = false)
                _manualImportState.value = _manualImportState.value.copy(
                    evaluatedJobs = evaluated,
                    isEvaluating = false,
                    showScopeActionSheet = true,
                    statusMessage = "Evaluated ${evaluated.size} jobs: ${evaluated.count { it.isRecommended }} aligned (>6), ${evaluated.count { !it.isRecommended }} non-aligned (<=6)."
                )
            } catch (e: RateLimitExhaustedException) {
                // Save remaining un-evaluated imported jobs so nothing is lost
                val evaluatedKeys = evaluated.map { it.dedupKey }.toSet()
                jobs.filter { it.dedupKey !in evaluatedKeys }.forEach { repository.upsertMergingSources(it) }
                _manualImportState.value = _manualImportState.value.copy(
                    evaluatedJobs = evaluated,
                    isEvaluating = false,
                    showScopeActionSheet = evaluated.isNotEmpty(),
                    statusMessage = "Rate limit reached after 5 retries. Saved ${evaluated.size} scored + ${jobs.size - evaluated.size} pending jobs to DB."
                )
                notifyUser("Rate limit reached — progress saved. Run Match-Only or switch provider to finish.")
            } catch (e: BudgetExceededException) {
                _manualImportState.value = _manualImportState.value.copy(
                    evaluatedJobs = evaluated,
                    isEvaluating = false,
                    showScopeActionSheet = evaluated.isNotEmpty(),
                    statusMessage = e.message ?: "Budget cap reached during batch evaluation."
                )
            } catch (t: Throwable) {
                _manualImportState.value = _manualImportState.value.copy(
                    evaluatedJobs = evaluated,
                    isEvaluating = false,
                    statusMessage = "Evaluation stopped: ${t.message}"
                )
            }
        }
    }

    fun dismissImportScopeSheet() {
        _manualImportState.value = _manualImportState.value.copy(showScopeActionSheet = false)
    }

    fun generateDocsForImportedBatch(alignedOnly: Boolean) {
        viewModelScope.launch {
            _manualImportState.value = _manualImportState.value.copy(
                showScopeActionSheet = false,
                isGeneratingBatch = true
            )
            val activeCv = repository.getActiveCvOnce()
            if (activeCv == null) {
                _manualImportState.value = _manualImportState.value.copy(isGeneratingBatch = false)
                notifyUser("Active CV profile required.")
                return@launch
            }
            val targets = if (alignedOnly) {
                _manualImportState.value.alignedJobs
            } else {
                _manualImportState.value.evaluatedJobs
            }

            if (targets.isEmpty()) {
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingBatch = false,
                    statusMessage = "No matching jobs in selected scope."
                )
                return@launch
            }

            var generated = 0
            try {
                for ((idx, job) in targets.withIndex()) {
                    _manualImportState.value = _manualImportState.value.copy(
                        statusMessage = "Generating ATS kit ${idx + 1}/${targets.size}: ${job.company}..."
                    )
                    repository.generateTailoredKitForJob(job, activeCv)
                    generated++
                }
                refreshBundles()
                refreshMatchesPage(showSpinner = false)
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingBatch = false,
                    statusMessage = "Generated $generated tailored kit(s)! Open the Vault tab to view & share."
                )
                notifyUser("Generated $generated tailored document bundle(s)")
            } catch (e: BudgetExceededException) {
                refreshBundles()
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingBatch = false,
                    statusMessage = "Halted after $generated kits: ${e.message}"
                )
            } catch (t: Throwable) {
                refreshBundles()
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingBatch = false,
                    statusMessage = "Batch generation stopped after $generated kits: ${t.message}"
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // VAULT / BUNDLES
    // -------------------------------------------------------------------------
    fun refreshBundles() {
        viewModelScope.launch {
            _bundles.value = repository.listTailoredBundles()
        }
    }

    suspend fun createZipForBundle(folderPath: String): File = repository.createBundleZip(folderPath)

    // -------------------------------------------------------------------------
    // CV & PROFILE MANAGER
    // -------------------------------------------------------------------------
    fun importCvFromPdf(uri: Uri, suggestedLabel: String = "", onExtracted: (CvProfile) -> Unit) {
        if (_isUploadingCv.value) return
        viewModelScope.launch {
            _isUploadingCv.value = true
            try {
                val draft = pdfCvExtractor.extractFromPdfUri(uri)
                if (draft.rawText.isBlank()) {
                    notifyUser("Could not extract text from PDF. Is it a scanned image?")
                    return@launch
                }
                val existingProfiles = repository.allCvProfiles.first()
                val baseLabel = suggestedLabel.trim()
                    .ifBlank { draft.detectedName.takeIf { it.isNotBlank() }?.let { "$it Resume" } ?: "Resume ${existingProfiles.size + 1}" }
                val existingLabels = existingProfiles.map { it.label.lowercase() }.toSet()
                var uniqueLabel = baseLabel
                var suffix = 2
                while (uniqueLabel.lowercase() in existingLabels) {
                    uniqueLabel = "$baseLabel ($suffix)"
                    suffix++
                }
                val isFirstResume = existingProfiles.isEmpty()
                val profile = CvProfile(
                    id = 0L,
                    label = uniqueLabel,
                    rawText = draft.rawText,
                    fullName = draft.detectedName,
                    email = draft.detectedEmail,
                    phone = draft.detectedPhone,
                    linkedinUrl = draft.detectedLinkedin,
                    githubUrl = draft.detectedGithub,
                    location = draft.detectedLocation,
                    headline = draft.detectedHeadline,
                    educationSummary = draft.detectedEducation,
                    certificationsSummary = "",
                    isActive = isFirstResume
                )
                val saved = repository.saveCvProfile(profile, makeActive = isFirstResume)
                onExtracted(saved)
                val filledCount = listOf(
                    draft.detectedName,
                    draft.detectedLocation,
                    draft.detectedHeadline,
                    draft.detectedEmail,
                    draft.detectedPhone,
                    draft.detectedEducation
                ).count { it.isNotBlank() }
                notifyUser("Uploaded '$uniqueLabel' (${draft.rawText.length} chars • $filledCount fields auto-filled)")
            } catch (t: Throwable) {
                notifyUser("PDF import failed: ${t.message}")
            } finally {
                _isUploadingCv.value = false
            }
        }
    }

    fun saveCvProfile(profile: CvProfile, makeActive: Boolean = false) {
        viewModelScope.launch {
            repository.saveCvProfile(profile, makeActive)
            notifyUser("Saved CV profile '${profile.label}'")
        }
    }

    fun setActiveCv(id: Long) {
        viewModelScope.launch { repository.setActiveCvProfile(id) }
    }

    fun deleteCv(id: Long) {
        viewModelScope.launch { repository.deleteCvProfile(id) }
    }

    // -------------------------------------------------------------------------
    // AUTH VAULT, AI PROVIDER & SETTINGS
    // -------------------------------------------------------------------------
    fun hasProviderApiKey(provider: AiProvider): Boolean = secureVault.hasApiKey(provider)

    private fun resolveActiveUserEmail(): String? {
        val vaultEmail = secureVault.userSession.value?.emailId?.trim()?.takeIf { it.isNotBlank() }
        val firebaseEmail = firebaseAuth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }
        return vaultEmail ?: firebaseEmail
    }

    fun saveProviderConfig(provider: AiProvider, model: String, apiKeyInput: String) {
        viewModelScope.launch {
            val cleanModel = model.trim().removePrefix("models/").ifBlank { provider.defaultModel }
            val trimmedKey = apiKeyInput.trim()
            if (trimmedKey.isNotBlank()) {
                secureVault.setApiKey(provider, trimmedKey)
            }
            appPreferences.setProviderAndModel(provider, cleanModel)
            if (repository.isFirestoreSignedIn()) {
                firestoreUserRepository.updateUserPreferences(
                    preferredProvider = provider.name,
                    preferredModel = cleanModel
                )
            }

            val activeEmail = resolveActiveUserEmail()
            if (!activeEmail.isNullOrBlank()) {
                val fbUser = firebaseAuth.currentUser
                val syncResult = mongoAuthService.saveUserApiKeyConfig(
                    emailId = activeEmail,
                    provider = provider,
                    model = cleanModel,
                    rawApiKey = trimmedKey.takeIf { it.isNotBlank() },
                    displayNameHint = fbUser?.displayName ?: secureVault.userSession.value?.userName,
                    firebaseUidHint = fbUser?.uid
                )
                syncResult.onSuccess {
                    _pendingInitialApiSetup.value = false
                    val syncTarget = if (mongoAuthService.isMongoConfigured()) "user_details" else "encrypted profile"
                    val actionLabel = if (trimmedKey.isNotBlank()) "encrypted & saved to $syncTarget" else "preferences synced to $syncTarget"
                    notifyUser("Saved ${provider.displayName} ($cleanModel) — $actionLabel")
                }.onFailure { err ->
                    notifyUser("Saved locally, but database sync failed: ${err.message}")
                }
            } else {
                notifyUser("Saved ${provider.displayName} ($cleanModel)")
            }
        }
    }

    fun deleteProviderApiKey(provider: AiProvider) {
        viewModelScope.launch {
            secureVault.removeApiKey(provider)
            val activeEmail = resolveActiveUserEmail()
            if (!activeEmail.isNullOrBlank()) {
                mongoAuthService.deleteUserApiKeyConfig(activeEmail, provider)
                    .onSuccess {
                        notifyUser("Deleted ${provider.displayName} API key")
                    }
                    .onFailure { err ->
                        notifyUser("Removed locally; database key delete failed: ${err.message}")
                    }
            } else {
                notifyUser("Deleted ${provider.displayName} API key")
            }
        }
    }

    fun setMaxBudget(budgetUsd: Double) {
        viewModelScope.launch { appPreferences.setMaxBudgetUsd(budgetUsd) }
    }

    fun resetSessionSpend() {
        viewModelScope.launch {
            repository.resetSessionSpend()
            notifyUser("Session spend counter reset to $0.00")
        }
    }

    fun setStrictQaIsolation(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setStrictQaIsolation(enabled) }
    }

    fun saveCustomCityAliases(aliases: Map<String, List<String>>) {
        viewModelScope.launch {
            appPreferences.setCustomCityAliases(aliases)
            notifyUser("Updated custom location aliases")
        }
    }

    fun setDarkThemePreference(mode: String) {
        viewModelScope.launch {
            appPreferences.setDarkThemePreference(mode)
            if (repository.isFirestoreSignedIn()) {
                firestoreUserRepository.updateUserPreferences(darkThemePreference = mode)
            }
        }
    }

    fun saveLinkedInSession(cookies: String, userAgent: String) {
        secureVault.saveLinkedInSession(cookies, userAgent)
        notifyUser("LinkedIn session encrypted & saved!")
    }

    fun clearLinkedInSession() {
        secureVault.clearLinkedInSession()
        notifyUser("LinkedIn session cleared")
    }

    fun saveGlassdoorSession(cookies: String, userAgent: String) {
        secureVault.saveGlassdoorSession(cookies, userAgent)
        notifyUser("Glassdoor session encrypted & saved!")
    }

    fun clearGlassdoorSession() {
        secureVault.clearGlassdoorSession()
        notifyUser("Glassdoor session cleared")
    }

    fun clearLocalJobCache() {
        if (_isClearingCache.value) return
        viewModelScope.launch {
            _isClearingCache.value = true
            try {
                repository.clearAllJobsWithBackup()
                    .onSuccess { clearedCount ->
                        refreshMatchesPage(showSpinner = true)
                        notifyUser(
                            if (clearedCount > 0) {
                                "Backed up $clearedCount job(s) to archive & cleared active matches"
                            } else {
                                "No active jobs found to clear"
                            }
                        )
                    }
                    .onFailure { err ->
                        notifyUser("Clear cache aborted (backup failed): ${err.message}")
                    }
            } finally {
                _isClearingCache.value = false
            }
        }
    }

    suspend fun exportScrapedJobsJson(): String = repository.exportAllJobsJson()

    fun importScrapedJobsJson(rawJson: String) {
        viewModelScope.launch {
            runCatching {
                val jobs = JobJsonNormalizer.normalizeJsonPayload(rawJson)
                jobs.forEach { repository.upsertMergingSources(it) }
                refreshMatchesPage(showSpinner = false)
                val dest = if (repository.isMongoCloudPrimary()) "MongoDB (job_details)" else "session memory"
                notifyUser("Imported ${jobs.size} job(s) directly into $dest")
            }.onFailure {
                notifyUser("Import failed: ${it.message}")
            }
        }
    }
}
