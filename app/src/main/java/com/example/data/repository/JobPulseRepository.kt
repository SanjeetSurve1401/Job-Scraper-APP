package com.example.data.repository

import com.example.data.ai.UnifiedLlmClient
import com.example.data.documents.DocumentGenerator
import com.example.data.firebase.FirestoreUserRepository
import com.example.data.local.CvProfileDao
import com.example.data.local.CvProfileEntity
import com.example.data.local.JobDao
import com.example.data.local.TokenLedgerDao
import com.example.data.prefs.AppPreferences
import com.example.data.remote.CategoryCounts
import com.example.data.remote.JobCategoryFilter
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.PaginatedJobsResponse
import com.example.data.security.SecureVault
import com.example.domain.engine.DedupHasher
import com.example.domain.engine.JobJsonNormalizer
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.example.domain.model.TailoredBundleInfo
import com.example.domain.model.TokenUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single Source of Truth repository:
 * - Active jobs & matches are persisted exclusively in MongoDB `job_details` (never duplicated permanently
 *   into Room `jobs` or Firestore `users/{uid}/jobs`), with verified archival to `backup_jobs` prior
 *   to every deletion or Settings cache clear.
 * - An ephemeral in-memory session map is used ONLY as a transient buffer if `MONGODB_URI` is unset.
 */
@Singleton
class JobPulseRepository @Inject constructor(
    private val jobDao: JobDao,
    private val cvProfileDao: CvProfileDao,
    private val tokenLedgerDao: TokenLedgerDao,
    private val llmClient: UnifiedLlmClient,
    private val documentGenerator: DocumentGenerator,
    private val mongoAtlasSyncClient: MongoAtlasSyncClient,
    private val firestoreUserRepository: FirestoreUserRepository,
    private val appPreferences: AppPreferences,
    private val secureVault: SecureVault,
    private val okHttpClient: OkHttpClient
) {
    private val transientJobs = MutableStateFlow<LinkedHashMap<String, JobDomain>>(LinkedHashMap())

    val allJobs: Flow<List<JobDomain>> = transientJobs.map { map ->
        map.values.sortedByDescending { it.updatedAt }
    }

    val allCvProfiles: Flow<List<CvProfile>> = cvProfileDao.observeProfiles().map { list ->
        list.map { it.toDomain() }
    }

    val activeCvProfile: Flow<CvProfile?> = cvProfileDao.observeActiveProfile().map { it?.toDomain() }

    @OptIn(ExperimentalCoroutinesApi::class)
    val sessionTokenUsage: Flow<TokenUsage> = appPreferences.settingsFlow
        .map { it.sessionResetTimestamp }
        .flatMapLatest { sinceMs ->
            combine(
                tokenLedgerDao.observeInputTokensSince(sinceMs),
                tokenLedgerDao.observeOutputTokensSince(sinceMs),
                tokenLedgerDao.observeCostSince(sinceMs)
            ) { inTok, outTok, cost ->
                TokenUsage(inputTokens = inTok, outputTokens = outTok, costUsd = cost)
            }
        }

    fun isMongoCloudPrimary(): Boolean = mongoAtlasSyncClient.isCloudPrimaryEnabled()

    fun isFirestoreSignedIn(): Boolean = firestoreUserRepository.currentUserIdOrNull() != null

    private fun currentUserEmail(): String? =
        secureVault.userSession.value?.emailId?.trim()?.takeIf { it.isNotBlank() }

    suspend fun getAllJobsOnce(): List<JobDomain> {
        if (isMongoCloudPrimary()) {
            val remote = mongoAtlasSyncClient.getAllJobs(userEmail = currentUserEmail())
            if (remote.isSuccess) return remote.getOrThrow()
        }
        return transientJobs.value.values.sortedByDescending { it.updatedAt }
    }

    suspend fun getLocalJobCount(): Int = getAllJobsOnce().size

    /**
     * Clears any legacy device Room `jobs` cache so Room never diverges from MongoDB `job_details`.
     */
    suspend fun purgeLegacyLocalJobsCache() {
        jobDao.clearAll()
    }

    /**
     * Merges a real-time Firestore snapshot of the signed-in user's CV profiles into the local Room cache.
     */
    suspend fun syncCvProfilesFromCloud(cloudProfiles: List<CvProfile>) {
        val localProfiles = cvProfileDao.getAllProfilesOnce()
        val localByHash = localProfiles.associateBy { it.cvHash }
        val cloudHashes = mutableSetOf<String>()

        cloudProfiles.forEach { remote ->
            val hash = remote.cvHash.ifBlank { DedupHasher.computeContentHash(remote.buildAugmentedCvText()) }
            cloudHashes.add(hash)
            val existing = localByHash[hash]
            val prepared = remote.copy(
                id = existing?.id ?: 0L,
                cvHash = hash
            )
            cvProfileDao.upsert(CvProfileEntity.fromDomain(prepared))
        }

        localProfiles
            .filter { it.cvHash.isNotBlank() && it.cvHash !in cloudHashes }
            .forEach { stale -> cvProfileDao.deleteById(stale.id) }
    }

    /**
     * Clears user-scoped caches on sign-out so switching Google accounts never leaks data.
     */
    suspend fun clearUserSessionLocalCache() {
        jobDao.clearAll()
        cvProfileDao.clearAll()
        transientJobs.value = LinkedHashMap()
    }

    suspend fun getJobByDedupKey(dedupKey: String): JobDomain? {
        if (isMongoCloudPrimary()) {
            val remote = mongoAtlasSyncClient.getJobByDedupKey(dedupKey, userEmail = currentUserEmail())
            if (remote.isSuccess) return remote.getOrNull()
        }
        return transientJobs.value[dedupKey]
    }

    suspend fun getCachedDedupKeysForCv(cvHashes: List<String>): Set<String> {
        val validHashes = cvHashes.filter { it.isNotBlank() }.toSet()
        if (isMongoCloudPrimary()) {
            val remote = mongoAtlasSyncClient.getCachedDedupKeys(
                cvHashes = validHashes.toList(),
                userEmail = currentUserEmail()
            )
            if (remote.isSuccess) return remote.getOrThrow()
        }
        return transientJobs.value.values
            .filter { cached ->
                cached.matchScore != null && (validHashes.isEmpty() || cached.cvHashAtEval in validHashes)
            }
            .map { it.dedupKey }
            .toSet()
    }

    suspend fun queryPaginatedJobs(
        category: JobCategoryFilter,
        searchQuery: String,
        page: Int,
        pageSize: Int = PaginatedJobsResponse.DEFAULT_PAGE_SIZE
    ): Result<PaginatedJobsResponse> {
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, 50)
        val trimmedQuery = searchQuery.trim()

        if (isMongoCloudPrimary()) {
            return mongoAtlasSyncClient.queryJobsPage(
                category = category,
                searchQuery = trimmedQuery,
                page = safePage,
                pageSize = safeSize,
                userEmail = currentUserEmail()
            )
        }

        // Transient in-memory pagination when MONGODB_URI is not configured
        return runCatching {
            val allInMemory = transientJobs.value.values.sortedWith(
                compareByDescending<JobDomain> { it.matchScore ?: -1 }.thenByDescending { it.updatedAt }
            )
            val searchMatched = if (trimmedQuery.isBlank()) {
                allInMemory
            } else {
                val q = trimmedQuery.lowercase()
                allInMemory.filter { j ->
                    j.title.lowercase().contains(q) ||
                        j.company.lowercase().contains(q) ||
                        j.location.lowercase().contains(q) ||
                        j.aboutJob.lowercase().contains(q) ||
                        j.matchExplanation.lowercase().contains(q) ||
                        j.salary.lowercase().contains(q)
                }
            }
            val recList = searchMatched.filter { it.isRecommended }
            val tailoredList = searchMatched.filter { it.atsScore != null || !it.tailoredDirPath.isNullOrBlank() }
            val nonAlignedList = searchMatched.filter { it.matchScore != null && !it.isRecommended }

            val activeList = when (category) {
                JobCategoryFilter.ALL -> searchMatched
                JobCategoryFilter.RECOMMENDED -> recList
                JobCategoryFilter.TAILORED -> tailoredList
                JobCategoryFilter.NON_ALIGNED -> nonAlignedList
            }
            val totalForCategory = activeList.size
            val totalPages = ((totalForCategory + safeSize - 1) / safeSize).coerceAtLeast(1)
            val clampedPage = safePage.coerceIn(1, totalPages)
            val fromIdx = (clampedPage - 1) * safeSize
            val pageItems = if (fromIdx < activeList.size) {
                activeList.subList(fromIdx, (fromIdx + safeSize).coerceAtMost(activeList.size))
            } else {
                emptyList()
            }

            PaginatedJobsResponse(
                items = pageItems,
                category = category,
                searchQuery = trimmedQuery,
                page = clampedPage,
                pageSize = safeSize,
                totalItems = totalForCategory,
                totalPages = totalPages,
                counts = CategoryCounts(
                    all = searchMatched.size,
                    recommended = recList.size,
                    tailored = tailoredList.size,
                    nonAligned = nonAlignedList.size
                ),
                isMongoSource = false
            )
        }
    }

    suspend fun getActiveCvOnce(): CvProfile? = cvProfileDao.getActiveProfileOnce()?.toDomain()

    suspend fun upsertMergingSources(job: JobDomain): JobDomain {
        if (isMongoCloudPrimary()) {
            return mongoAtlasSyncClient.upsertJob(
                job = job.copy(updatedAt = System.currentTimeMillis()),
                userEmail = currentUserEmail()
            ).getOrThrow()
        }

        val existing = transientJobs.value[job.dedupKey]
        val merged = if (existing != null) {
            val mergedSources = (existing.sources + job.sources).filter { it.isNotBlank() }.distinct()
            job.copy(
                id = existing.id,
                sources = mergedSources,
                aboutJob = if (job.aboutJob.length > existing.aboutJob.length) job.aboutJob else existing.aboutJob,
                salary = job.salary.ifBlank { existing.salary },
                experienceRequired = job.experienceRequired.ifBlank { existing.experienceRequired },
                url = job.url.ifBlank { existing.url },
                matchScore = job.matchScore ?: existing.matchScore,
                matchExplanation = job.matchExplanation.ifBlank { existing.matchExplanation },
                isRecommended = if (job.matchScore != null) job.isRecommended else existing.isRecommended,
                atsScore = job.atsScore ?: existing.atsScore,
                tailoredDirPath = job.tailoredDirPath ?: existing.tailoredDirPath,
                cvHashAtEval = job.cvHashAtEval.ifBlank { existing.cvHashAtEval },
                inputTokens = existing.inputTokens + job.inputTokens,
                outputTokens = existing.outputTokens + job.outputTokens,
                costUsd = existing.costUsd + job.costUsd,
                createdAt = existing.createdAt,
                updatedAt = System.currentTimeMillis()
            )
        } else {
            job.copy(updatedAt = System.currentTimeMillis())
        }
        transientJobs.update { current ->
            LinkedHashMap(current).apply { put(merged.dedupKey, merged) }
        }
        return merged
    }

    suspend fun updateJobDescription(dedupKey: String, newDescription: String) {
        if (newDescription.isBlank()) return
        val trimmed = newDescription.trim()
        if (isMongoCloudPrimary()) {
            mongoAtlasSyncClient.patchJobDescription(dedupKey, trimmed)
            return
        }
        transientJobs.update { current ->
            val existing = current[dedupKey] ?: return@update current
            LinkedHashMap(current).apply {
                put(dedupKey, existing.copy(aboutJob = trimmed, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    /**
     * Deletes a single job after verifying archival into `backup_jobs`.
     */
    suspend fun deleteJob(dedupKey: String): Result<Int> {
        if (isMongoCloudPrimary()) {
            return mongoAtlasSyncClient.backupAndDeleteJob(
                dedupKey = dedupKey,
                userEmail = currentUserEmail(),
                deletionReason = "USER_DELETED",
                deletionSource = "MATCHES_JOB_CARD"
            )
        }
        val existed = transientJobs.value.containsKey(dedupKey)
        transientJobs.update { current ->
            LinkedHashMap(current).apply { remove(dedupKey) }
        }
        return Result.success(if (existed) 1 else 0)
    }

    /**
     * Archives every active job into `backup_jobs` and deletes them from `job_details` ONLY AFTER
     * backup verification succeeds. Also wipes any residual local cache.
     */
    suspend fun clearAllJobsWithBackup(): Result<Int> {
        jobDao.clearAll()
        if (isMongoCloudPrimary()) {
            return mongoAtlasSyncClient.backupAndClearAllJobs(
                userEmail = currentUserEmail(),
                deletionReason = "SETTINGS_CLEAR_CACHE",
                deletionSource = "SETTINGS_SCREEN"
            )
        }
        val count = transientJobs.value.size
        transientJobs.value = LinkedHashMap()
        return Result.success(count)
    }

    suspend fun saveCvProfile(profile: CvProfile, makeActive: Boolean = true): CvProfile {
        val hash = DedupHasher.computeContentHash(profile.buildAugmentedCvText())
        val prepared = profile.copy(
            cvHash = hash,
            isActive = makeActive || profile.isActive,
            updatedAt = System.currentTimeMillis()
        )
        if (prepared.isActive) {
            cvProfileDao.clearActiveFlags()
        }
        val id = cvProfileDao.upsert(CvProfileEntity.fromDomain(prepared))
        val saved = prepared.copy(id = if (prepared.id == 0L) id else prepared.id)
        if (isFirestoreSignedIn()) {
            firestoreUserRepository.upsertCvProfile(saved)
        }
        return saved
    }

    suspend fun setActiveCvProfile(id: Long) {
        cvProfileDao.clearActiveFlags()
        cvProfileDao.markActive(id)
        if (isFirestoreSignedIn()) {
            val active = cvProfileDao.getActiveProfileOnce()
            if (active != null && active.cvHash.isNotBlank()) {
                firestoreUserRepository.setActiveCvProfileByHash(active.cvHash)
            }
        }
    }

    suspend fun deleteCvProfile(id: Long) {
        val existing = cvProfileDao.getAllProfilesOnce().firstOrNull { it.id == id }
        cvProfileDao.deleteById(id)
        val remaining = cvProfileDao.getAllProfilesOnce()
        var newlyActivatedHash: String? = null
        if (remaining.isNotEmpty() && remaining.none { it.isActive }) {
            cvProfileDao.markActive(remaining.first().id)
            newlyActivatedHash = remaining.first().cvHash
        }
        if (isFirestoreSignedIn()) {
            existing?.cvHash?.takeIf { it.isNotBlank() }?.let { hash ->
                firestoreUserRepository.deleteCvProfileByHash(hash)
            }
            newlyActivatedHash?.takeIf { it.isNotBlank() }?.let { hash ->
                firestoreUserRepository.setActiveCvProfileByHash(hash)
            }
        }
    }

    fun hasCompleteBundle(job: JobDomain): Boolean =
        documentGenerator.hasCompleteBundle(job.tailoredDirPath, job.atsScore)

    suspend fun getUntailoredRecommendedJobs(limit: Int): List<JobDomain> {
        return getAllJobsOnce()
            .filter { it.isRecommended && !hasCompleteBundle(it) }
            .sortedWith(
                compareByDescending<JobDomain> { it.matchScore ?: 0 }
                    .thenByDescending { it.updatedAt }
            )
            .take(limit.coerceAtLeast(1))
    }

    suspend fun generateTailoredKitForJob(
        job: JobDomain,
        profile: CvProfile,
        forceRegenerate: Boolean = false
    ): JobDomain {
        if (!forceRegenerate && documentGenerator.hasCompleteBundle(job.tailoredDirPath, job.atsScore)) {
            return job
        }

        val (cvData, cvTokens) = llmClient.getTailoredCvData(profile, job)
        val (coverLetterData, clTokens) = llmClient.getTailoredCoverLetterData(profile, job, cvData)
        val atsResult = llmClient.getTailoredAtsScore(cvData, job)
        val atsTokens = TokenUsage(atsResult.inputTokens, atsResult.outputTokens, atsResult.costUsd)
        val totalUsage = cvTokens + clTokens + atsTokens

        val bundleDir = documentGenerator.generateBundle(
            job = job,
            cvData = cvData,
            coverLetterData = coverLetterData,
            atsScore = atsResult.atsScore,
            matchedKeywords = atsResult.matchedKeywords,
            missingKeywords = atsResult.missingKeywords,
            tokenUsage = totalUsage
        )

        val updatedJob = job.copy(
            tailoredDirPath = bundleDir.absolutePath,
            atsScore = atsResult.atsScore,
            inputTokens = job.inputTokens + totalUsage.inputTokens,
            outputTokens = job.outputTokens + totalUsage.outputTokens,
            costUsd = job.costUsd + totalUsage.costUsd,
            updatedAt = System.currentTimeMillis()
        )

        if (isMongoCloudPrimary()) {
            val patched = mongoAtlasSyncClient.patchTailoredInfo(
                dedupKey = job.dedupKey,
                dirPath = bundleDir.absolutePath,
                atsScore = atsResult.atsScore,
                addIn = totalUsage.inputTokens,
                addOut = totalUsage.outputTokens,
                addCost = totalUsage.costUsd
            )
            if (patched.isFailure || patched.getOrDefault(0) == 0) {
                mongoAtlasSyncClient.upsertJob(updatedJob, userEmail = currentUserEmail())
            }
        } else {
            transientJobs.update { current ->
                LinkedHashMap(current).apply { put(updatedJob.dedupKey, updatedJob) }
            }
        }

        return updatedJob
    }

    suspend fun listTailoredBundles(): List<TailoredBundleInfo> = documentGenerator.listAllBundles()

    suspend fun createBundleZip(folderPath: String) = documentGenerator.createBundleZip(folderPath)

    suspend fun deleteTailoredBundle(folderPath: String): Boolean = documentGenerator.deleteBundle(folderPath)

    suspend fun exportAllJobsJson(): String {
        val jobs = getAllJobsOnce()
        return JobJsonNormalizer.exportJobsToJson(jobs)
    }

    suspend fun fetchJsonFromUrl(url: String): String = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        require(trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            "URL must start with http:// or https://"
        }
        val req = Request.Builder()
            .url(trimmed)
            .header("Accept", "application/json, text/plain, */*")
            .build()
        okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} fetching JSON URL")
            resp.body?.string().orEmpty()
        }
    }

    suspend fun resetSessionSpend() {
        appPreferences.markSessionBudgetReset(System.currentTimeMillis())
    }
}
