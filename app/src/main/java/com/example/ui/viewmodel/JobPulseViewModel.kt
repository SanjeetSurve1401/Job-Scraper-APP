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
import com.example.data.ai.MissingApiKeyException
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
import com.example.domain.engine.DedupHasher
import com.example.domain.engine.JobJsonNormalizer
import com.example.domain.engine.OfflineKeywordMatcher
import com.example.domain.model.AiProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import com.example.domain.model.MatchScoreResult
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
    val jdText: String = "",
    val roleTitle: String = "",
    val companyName: String = "",
    val analyzedJob: JobDomain? = null,
    val matchScore: Int? = null,
    val scoreExplanation: String = "",
    val isAiScored: Boolean = false,
    val matchedKeywords: List<String> = emptyList(),
    val missingKeywords: List<String> = emptyList(),
    val isAnalyzing: Boolean = false,
    val awaitGenerateConfirmation: Boolean = false,
    val isGeneratingResume: Boolean = false,
    val generatedBundleJob: JobDomain? = null,
    val missingApiKeyForGeneration: Boolean = false,
    val statusMessage: String = ""
)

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

    fun startTailorExistingRecommendedPipeline(limit: Int = 15) {
        if (_isStartingPipeline.value || orchestrator.progress.value.isRunning) return
        _isStartingPipeline.value = true
        viewModelScope.launch {
            try {
                val activeCv = repository.getActiveCvOnce()
                if (activeCv == null) {
                    val msg = "Upload or create an active CV in the CV tab to generate tailored resumes."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_CV)
                    notifyUser(msg)
                    return@launch
                }

                val settings = appPreferences.getSettingsOnce()
                if (!secureVault.hasApiKey(settings.provider)) {
                    val msg = "No ${settings.provider.displayName} API key saved. Open Settings to add a key for AI Tailored Resumes."
                    orchestrator.markImmediateError(msg, PipelineOrchestrator.ACTION_MISSING_API_KEY)
                    notifyUser(msg)
                    return@launch
                }

                notifyUser("Generating AI tailored resumes for recommended matches...")
                orchestrator.launchTailorRecommendedInBackground(limit = limit) {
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
            } catch (e: MissingApiKeyException) {
                notifyUser(e.message ?: "Add an AI API key in Settings first.")
            } catch (e: RateLimitExhaustedException) {
                notifyUser(e.message ?: "Rate limit reached — please try again in a moment.")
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
    // MODE 3: PLAIN-TEXT JOB DESCRIPTION RESUME ANALYZER & TAILOR CONFIRMATION
    // -------------------------------------------------------------------------
    fun updateJdText(text: String) {
        val prev = _manualImportState.value
        _manualImportState.value = if (prev.jdText != text && prev.matchScore != null) {
            prev.copy(
                jdText = text,
                analyzedJob = null,
                matchScore = null,
                scoreExplanation = "",
                isAiScored = false,
                matchedKeywords = emptyList(),
                missingKeywords = emptyList(),
                awaitGenerateConfirmation = false,
                generatedBundleJob = null,
                missingApiKeyForGeneration = false,
                statusMessage = ""
            )
        } else {
            prev.copy(jdText = text)
        }
    }

    fun updateJdRoleTitle(role: String) {
        val prev = _manualImportState.value
        _manualImportState.value = if (prev.roleTitle != role && prev.matchScore != null) {
            prev.copy(
                roleTitle = role,
                analyzedJob = null,
                matchScore = null,
                scoreExplanation = "",
                isAiScored = false,
                matchedKeywords = emptyList(),
                missingKeywords = emptyList(),
                awaitGenerateConfirmation = false,
                generatedBundleJob = null,
                missingApiKeyForGeneration = false,
                statusMessage = ""
            )
        } else {
            prev.copy(roleTitle = role)
        }
    }

    fun updateJdCompanyName(company: String) {
        val prev = _manualImportState.value
        _manualImportState.value = if (prev.companyName != company && prev.matchScore != null) {
            prev.copy(
                companyName = company,
                analyzedJob = null,
                matchScore = null,
                scoreExplanation = "",
                isAiScored = false,
                matchedKeywords = emptyList(),
                missingKeywords = emptyList(),
                awaitGenerateConfirmation = false,
                generatedBundleJob = null,
                missingApiKeyForGeneration = false,
                statusMessage = ""
            )
        } else {
            prev.copy(companyName = company)
        }
    }

    fun clearManualImport() {
        _manualImportState.value = ManualImportUiState()
    }

    fun analyzeJobDescription(
        jdTextOverride: String? = null,
        roleTitleOverride: String? = null,
        companyOverride: String? = null
    ) {
        val current = _manualImportState.value
        val jdText = (jdTextOverride ?: current.jdText).trim()
        val roleInput = (roleTitleOverride ?: current.roleTitle).trim()
        val companyInput = (companyOverride ?: current.companyName).trim()

        if (jdText.isBlank()) {
            _manualImportState.value = current.copy(
                statusMessage = "Paste a job description first to analyze your resume."
            )
            return
        }

        viewModelScope.launch {
            val activeCv = repository.getActiveCvOnce()
            if (activeCv == null) {
                val msg = "Please upload or create an active CV profile in the CV tab first."
                _manualImportState.value = _manualImportState.value.copy(
                    jdText = jdText,
                    roleTitle = roleInput,
                    companyName = companyInput,
                    isAnalyzing = false,
                    statusMessage = msg
                )
                notifyUser(msg)
                return@launch
            }

            _manualImportState.value = _manualImportState.value.copy(
                jdText = jdText,
                roleTitle = roleInput,
                companyName = companyInput,
                isAnalyzing = true,
                awaitGenerateConfirmation = false,
                generatedBundleJob = null,
                missingApiKeyForGeneration = false,
                statusMessage = "Analyzing your active CV '${activeCv.label}' against this job description..."
            )

            val (extractedTitle, extractedCompany) = extractRoleAndCompanyFromJd(jdText)
            val resolvedTitle = roleInput.ifBlank { extractedTitle }
            val resolvedCompany = companyInput.ifBlank { extractedCompany }

            val candidateJob = JobDomain(
                dedupKey = DedupHasher.computeDedupKey(
                    title = resolvedTitle,
                    company = resolvedCompany,
                    location = DedupHasher.computeContentHash(jdText).take(16)
                ),
                title = resolvedTitle,
                company = resolvedCompany,
                location = activeCv.location.ifBlank { "Specified in JD" },
                aboutJob = jdText,
                sources = listOf(JobSource.MANUAL_IMPORT.displayName)
            )

            val cvText = activeCv.buildAugmentedCvText()
            val (matchedKeywords, missingKeywords) = OfflineKeywordMatcher.extractKeywordBreakdown(
                cvText = cvText,
                jobText = "$resolvedTitle $jdText"
            )

            val settings = appPreferences.getSettingsOnce()
            val hasApiKey = secureVault.hasApiKey(settings.provider)
            var usedAi = false
            var fallbackNote = ""

            val scoreResult: MatchScoreResult = if (hasApiKey) {
                try {
                    usedAi = true
                    llmClient.getMatchScore(cvText, candidateJob)
                } catch (e: BudgetExceededException) {
                    usedAi = false
                    fallbackNote = " (${e.message ?: "Budget limit reached"}; scored offline)"
                    OfflineKeywordMatcher.scoreJob(cvText, candidateJob, resolvedTitle)
                } catch (t: Throwable) {
                    usedAi = false
                    fallbackNote = " (AI unavailable: ${t.message?.take(80) ?: "error"}; scored offline)"
                    OfflineKeywordMatcher.scoreJob(cvText, candidateJob, resolvedTitle)
                }
            } else {
                OfflineKeywordMatcher.scoreJob(cvText, candidateJob, resolvedTitle)
            }

            val finalExplanation = (scoreResult.explanation + fallbackNote).trim()
            val evalHash = if (usedAi) activeCv.cvHash else "offline:${activeCv.cvHash}"
            val scoredJob = candidateJob.copy(
                matchScore = scoreResult.score,
                matchExplanation = finalExplanation,
                isRecommended = scoreResult.score > 6,
                cvHashAtEval = evalHash,
                inputTokens = scoreResult.inputTokens,
                outputTokens = scoreResult.outputTokens,
                costUsd = scoreResult.costUsd
            )
            val savedJob = repository.upsertMergingSources(scoredJob)
            refreshMatchesPage(showSpinner = false)

            _manualImportState.value = _manualImportState.value.copy(
                analyzedJob = savedJob,
                matchScore = scoreResult.score,
                scoreExplanation = finalExplanation,
                isAiScored = usedAi,
                matchedKeywords = matchedKeywords,
                missingKeywords = missingKeywords,
                isAnalyzing = false,
                awaitGenerateConfirmation = true,
                generatedBundleJob = null,
                missingApiKeyForGeneration = false,
                statusMessage = "Resume score is ${scoreResult.score}/10. Do you want to generate a tailored resume for this job?"
            )
        }
    }

    fun confirmGenerateTailoredResume() {
        val state = _manualImportState.value
        val targetJob = state.analyzedJob ?: return
        if (state.isGeneratingResume) return

        viewModelScope.launch {
            val activeCv = repository.getActiveCvOnce()
            if (activeCv == null) {
                val msg = "Please upload or create an active CV profile first."
                _manualImportState.value = _manualImportState.value.copy(statusMessage = msg)
                notifyUser(msg)
                return@launch
            }

            val settings = appPreferences.getSettingsOnce()
            if (!secureVault.hasApiKey(settings.provider)) {
                val msg = "No ${settings.provider.displayName} API key saved. Add your API key in Settings, then tap Yes to generate."
                _manualImportState.value = _manualImportState.value.copy(
                    missingApiKeyForGeneration = true,
                    statusMessage = msg
                )
                notifyUser(msg)
                return@launch
            }

            _manualImportState.value = _manualImportState.value.copy(
                isGeneratingResume = true,
                missingApiKeyForGeneration = false,
                statusMessage = "Generating tailored CV (PDF, DOCX, LaTeX) & cover letter..."
            )

            try {
                val ensuredSaved = repository.upsertMergingSources(targetJob)
                val updated = repository.generateTailoredKitForJob(
                    job = ensuredSaved,
                    profile = activeCv,
                    forceRegenerate = true
                )
                refreshBundles()
                refreshMatchesPage(showSpinner = false)
                _manualImportState.value = _manualImportState.value.copy(
                    analyzedJob = updated,
                    isGeneratingResume = false,
                    awaitGenerateConfirmation = false,
                    generatedBundleJob = updated,
                    statusMessage = "Tailored resume generated (ATS ${updated.atsScore ?: "--"}%)! Open Vault to preview or export."
                )
                notifyUser("Tailored resume ready (ATS ${updated.atsScore ?: "--"}%)")
            } catch (e: MissingApiKeyException) {
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingResume = false,
                    missingApiKeyForGeneration = true,
                    statusMessage = e.message ?: "Add your API key in Settings first."
                )
                notifyUser(e.message ?: "API key missing")
            } catch (e: BudgetExceededException) {
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingResume = false,
                    statusMessage = e.message ?: "Session budget limit reached."
                )
                notifyUser(e.message ?: "Budget limit reached")
            } catch (t: Throwable) {
                val msg = "Failed to generate tailored resume: ${t.message}"
                _manualImportState.value = _manualImportState.value.copy(
                    isGeneratingResume = false,
                    statusMessage = msg
                )
                notifyUser(msg)
            }
        }
    }

    fun declineGenerateTailoredResume() {
        val score = _manualImportState.value.matchScore
        _manualImportState.value = _manualImportState.value.copy(
            awaitGenerateConfirmation = false,
            statusMessage = if (score != null) {
                "Skipped resume generation. Your score ($score/10) is saved."
            } else {
                ""
            }
        )
    }

    private fun extractRoleAndCompanyFromJd(jdText: String): Pair<String, String> {
        val lines = jdText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(8)
            .toList()

        var title = ""
        var company = ""

        for (line in lines) {
            val titleMatch = Regex("""(?i)^(?:job\s*title|role|position|title)\s*[:\-]\s*(.+)$""").find(line)
            if (titleMatch != null && title.isBlank()) {
                title = titleMatch.groupValues[1].trim().take(72)
            }
            val companyMatch = Regex("""(?i)^(?:company|organization|employer)\s*[:\-]\s*(.+)$""").find(line)
            if (companyMatch != null && company.isBlank()) {
                company = companyMatch.groupValues[1].trim().take(60)
            }
        }

        if (title.isBlank()) {
            val firstLine = lines.firstOrNull().orEmpty()
            val atSplit = Regex("""^(.{3,60}?)\s+(?:at|@)\s+(.{2,50})$""", RegexOption.IGNORE_CASE).find(firstLine)
            if (atSplit != null) {
                title = atSplit.groupValues[1].trim()
                if (company.isBlank()) company = atSplit.groupValues[2].trim()
            } else if (firstLine.length in 4..72 && !firstLine.endsWith(".")) {
                title = firstLine
            }
        }

        return title.ifBlank { "Target Role" } to company.ifBlank { "Custom JD" }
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

    fun deleteTailoredBundle(folderPath: String) {
        viewModelScope.launch {
            val deleted = repository.deleteTailoredBundle(folderPath)
            refreshBundles()
            if (deleted) {
                notifyUser("Removed tailored bundle from Vault")
            } else {
                notifyUser("Could not remove tailored bundle")
            }
        }
    }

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
                    certificationsSummary = draft.detectedCertifications,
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

    fun saveCvProfile(
        profile: CvProfile,
        makeActive: Boolean = false,
        onSaved: (CvProfile) -> Unit = {}
    ) {
        viewModelScope.launch {
            val saved = repository.saveCvProfile(profile, makeActive)
            onSaved(saved)
            notifyUser("Saved CV profile '${saved.label}'")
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
                if (jobs.isEmpty()) {
                    notifyUser("No valid jobs found in JSON file. Check the file format and try again.")
                    return@launch
                }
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
