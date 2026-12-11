package com.example.data.remote

import com.example.BuildConfig
import com.example.data.security.CryptoSaltedHasher
import com.example.domain.model.JobDomain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

enum class JobCategoryFilter(val apiValue: String, val label: String) {
    ALL("ALL", "All"),
    RECOMMENDED("RECOMMENDED", "Recommended"),
    TAILORED("TAILORED", "Tailored Resume"),
    NON_ALIGNED("NON_ALIGNED", "Non-Aligned")
}

data class CategoryCounts(
    val all: Int = 0,
    val recommended: Int = 0,
    val tailored: Int = 0,
    val nonAligned: Int = 0
)

data class PaginatedJobsResponse(
    val items: List<JobDomain> = emptyList(),
    val category: JobCategoryFilter = JobCategoryFilter.ALL,
    val searchQuery: String = "",
    val page: Int = 1,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val totalItems: Int = 0,
    val totalPages: Int = 1,
    val counts: CategoryCounts = CategoryCounts(),
    val isMongoSource: Boolean = false
) {
    companion object {
        const val DEFAULT_PAGE_SIZE = 20
    }
}

data class MongoJobsConfig(
    val mongoUri: String,
    val databaseName: String,
    val jobsCollection: String,
    val backupCollection: String
) {
    companion object {
        fun fromBuildConfig(): MongoJobsConfig = MongoJobsConfig(
            mongoUri = BuildConfig.MONGODB_URI.trim().removeSurrounding("\"").removeSurrounding("'").trim(),
            databaseName = BuildConfig.MONGODB_DB.trim().ifBlank { MongoAtlasSyncClient.DEFAULT_DATABASE },
            jobsCollection = BuildConfig.MONGODB_COLLECTION.trim().ifBlank { MongoAtlasSyncClient.DEFAULT_COLLECTION },
            backupCollection = BuildConfig.MONGODB_BACKUP_COLLECTION.trim().ifBlank { MongoAtlasSyncClient.DEFAULT_BACKUP_COLLECTION }
        )
    }
}

/**
 * Direct MongoDB Atlas client for `job_details` (sole permanent job store) and `backup_jobs`
 * (verified archive written strictly BEFORE any deletion or cache clear).
 */
@Singleton
class MongoAtlasSyncClient internal constructor(
    private val commandExecutor: MongoCommandExecutor,
    private val configProvider: () -> MongoJobsConfig
) {
    @Inject
    constructor(commandExecutor: MongoCommandExecutor) : this(
        commandExecutor = commandExecutor,
        configProvider = MongoJobsConfig::fromBuildConfig
    )

    private val indexesEnsured = AtomicBoolean(false)
    private val backupIndexesEnsured = AtomicBoolean(false)

    private val config: MongoJobsConfig
        get() = configProvider()

    private val mongoUri: String
        get() = config.mongoUri

    private val databaseName: String
        get() = config.databaseName.ifBlank { DEFAULT_DATABASE }

    private val collectionName: String
        get() = config.jobsCollection.ifBlank { DEFAULT_COLLECTION }

    private val backupCollectionName: String
        get() = config.backupCollection.ifBlank { DEFAULT_BACKUP_COLLECTION }

    fun isCloudPrimaryEnabled(): Boolean {
        val uri = mongoUri
        return uri.startsWith("mongodb+srv://", ignoreCase = true) ||
            uri.startsWith("mongodb://", ignoreCase = true)
    }

    private suspend fun ensureIndexesIfNeeded() {
        if (indexesEnsured.get()) return
        runCatching {
            commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("createIndexes", collectionName)
                    putArray(
                        "indexes",
                        listOf(
                            bsonDoc {
                                putDocument("key", bsonDoc { putInt("dedupKey", 1) })
                                putString("name", "idx_dedupKey_unique")
                                putBoolean("unique", true)
                            },
                            bsonDoc {
                                putDocument(
                                    "key",
                                    bsonDoc {
                                        putString("user_email", "")
                                    }.let {
                                        bsonDoc {
                                            putInt("user_email", 1)
                                            putInt("updatedAt", -1)
                                        }
                                    }
                                )
                                putString("name", "idx_user_email_updated")
                            },
                            bsonDoc {
                                putDocument(
                                    "key",
                                    bsonDoc {
                                        putInt("isRecommended", 1)
                                        putInt("matchScore", -1)
                                        putInt("updatedAt", -1)
                                    }
                                )
                                putString("name", "idx_rec_score_updated")
                            },
                            bsonDoc {
                                putDocument(
                                    "key",
                                    bsonDoc {
                                        putInt("atsScore", 1)
                                        putInt("updatedAt", -1)
                                    }
                                )
                                putString("name", "idx_ats_updated")
                            },
                            bsonDoc {
                                putDocument("key", bsonDoc { putInt("updatedAt", -1) })
                                putString("name", "idx_updatedAt_desc")
                            }
                        )
                    )
                }
            )
            indexesEnsured.set(true)
        }
    }

    private suspend fun ensureBackupIndexesIfNeeded() {
        if (backupIndexesEnsured.get()) return
        runCatching {
            commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("createIndexes", backupCollectionName)
                    putArray(
                        "indexes",
                        listOf(
                            bsonDoc {
                                putDocument("key", bsonDoc { putInt("original_job_id", 1) })
                                putString("name", "idx_backup_original_job_id_unique")
                                putBoolean("unique", true)
                            },
                            bsonDoc {
                                putDocument(
                                    "key",
                                    bsonDoc {
                                        putInt("user_email", 1)
                                        putInt("backup_date", -1)
                                    }
                                )
                                putString("name", "idx_backup_user_date")
                            }
                        )
                    )
                }
            )
            backupIndexesEnsured.set(true)
        }
    }

    suspend fun queryJobsPage(
        category: JobCategoryFilter,
        searchQuery: String,
        page: Int,
        pageSize: Int = PaginatedJobsResponse.DEFAULT_PAGE_SIZE,
        userEmail: String? = null
    ): Result<PaginatedJobsResponse> = withContext(Dispatchers.IO) {
        if (!isCloudPrimaryEnabled()) {
            return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured in .env / Secrets."))
        }

        runCatching {
            ensureIndexesIfNeeded()
            val safePage = page.coerceAtLeast(1)
            val safeSize = pageSize.coerceIn(1, 50)
            val trimmedQ = searchQuery.trim().take(120)

            val scopeFilter = buildUserScopeFilter(userEmail)
            val searchFilter = buildSearchFilter(trimmedQ)
            val activeFilter = combineFilters(scopeFilter, buildCategoryFilter(category), searchFilter)

            val allCount = countMatching(combineFilters(scopeFilter, buildCategoryFilter(JobCategoryFilter.ALL), searchFilter))
            val recCount = countMatching(combineFilters(scopeFilter, buildCategoryFilter(JobCategoryFilter.RECOMMENDED), searchFilter))
            val tailoredCount = countMatching(combineFilters(scopeFilter, buildCategoryFilter(JobCategoryFilter.TAILORED), searchFilter))
            val nonAlignedCount = countMatching(combineFilters(scopeFilter, buildCategoryFilter(JobCategoryFilter.NON_ALIGNED), searchFilter))

            val totalForCategory = when (category) {
                JobCategoryFilter.ALL -> allCount
                JobCategoryFilter.RECOMMENDED -> recCount
                JobCategoryFilter.TAILORED -> tailoredCount
                JobCategoryFilter.NON_ALIGNED -> nonAlignedCount
            }
            val totalPages = ((totalForCategory + safeSize - 1) / safeSize).coerceAtLeast(1)
            val clampedPage = safePage.coerceIn(1, totalPages)

            val findResp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("find", collectionName)
                    putDocument("filter", activeFilter)
                    putDocument(
                        "sort",
                        bsonDoc {
                            putInt("matchScore", -1)
                            putInt("updatedAt", -1)
                        }
                    )
                    putInt("skip", (clampedPage - 1) * safeSize)
                    putInt("limit", safeSize)
                    putInt("batchSize", safeSize)
                    putBoolean("singleBatch", true)
                    putDocument("projection", bsonDoc { putInt("_id", 0) })
                }
            )

            val batch = findResp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
            val jobs = batch.mapNotNull { (it as? BsonDocument)?.let(::bsonToJob) }

            PaginatedJobsResponse(
                items = jobs,
                category = category,
                searchQuery = trimmedQ,
                page = clampedPage,
                pageSize = safeSize,
                totalItems = totalForCategory,
                totalPages = totalPages,
                counts = CategoryCounts(
                    all = allCount,
                    recommended = recCount,
                    tailored = tailoredCount,
                    nonAligned = nonAlignedCount
                ),
                isMongoSource = true
            )
        }
    }

    private suspend fun countMatching(filter: BsonDocument): Int {
        val resp = commandExecutor.runCommand(
            uri = mongoUri,
            database = databaseName,
            command = bsonDoc {
                putString("count", collectionName)
                putDocument("query", filter)
            }
        )
        return resp.getInt("n", 0)
    }

    suspend fun getJobByDedupKey(dedupKey: String, userEmail: String? = null): Result<JobDomain?> =
        withContext(Dispatchers.IO) {
            if (!isCloudPrimaryEnabled()) {
                return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
            }
            runCatching {
                val filter = combineFilters(
                    bsonDoc { putString("dedupKey", dedupKey) },
                    buildUserScopeFilter(userEmail)
                )
                val resp = commandExecutor.runCommand(
                    uri = mongoUri,
                    database = databaseName,
                    command = bsonDoc {
                        putString("find", collectionName)
                        putDocument("filter", filter)
                        putInt("limit", 1)
                        putBoolean("singleBatch", true)
                        putDocument("projection", bsonDoc { putInt("_id", 0) })
                    }
                )
                val first = resp.getDocument("cursor")?.getArray("firstBatch")?.firstOrNull() as? BsonDocument
                first?.let(::bsonToJob)
            }
        }

    suspend fun getAllJobs(userEmail: String? = null, limit: Int = 500): Result<List<JobDomain>> =
        withContext(Dispatchers.IO) {
            if (!isCloudPrimaryEnabled()) {
                return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
            }
            runCatching {
                ensureIndexesIfNeeded()
                val resp = commandExecutor.runCommand(
                    uri = mongoUri,
                    database = databaseName,
                    command = bsonDoc {
                        putString("find", collectionName)
                        putDocument("filter", buildUserScopeFilter(userEmail) ?: bsonDoc {})
                        putDocument("sort", bsonDoc { putInt("updatedAt", -1) })
                        putInt("limit", limit.coerceIn(1, 5000))
                        putBoolean("singleBatch", true)
                        putDocument("projection", bsonDoc { putInt("_id", 0) })
                    }
                )
                resp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
                    .mapNotNull { (it as? BsonDocument)?.let(::bsonToJob) }
            }
        }

    suspend fun getCachedDedupKeys(
        cvHashes: List<String>,
        userEmail: String? = null
    ): Result<Set<String>> = withContext(Dispatchers.IO) {
        if (!isCloudPrimaryEnabled()) {
            return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
        }
        runCatching {
            val validHashes = cvHashes.filter { it.isNotBlank() }.distinct()
            val baseFilter = bsonDoc {
                putDocument("matchScore", bsonDoc { putNull("\$ne") })
                if (validHashes.isNotEmpty()) {
                    putDocument(
                        "cvHashAtEval",
                        bsonDoc {
                            putArray("\$in", validHashes.map { BsonString(it) })
                        }
                    )
                }
            }
            val filter = combineFilters(buildUserScopeFilter(userEmail), baseFilter)
            val resp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("find", collectionName)
                    putDocument("filter", filter)
                    putDocument("sort", bsonDoc { putInt("updatedAt", -1) })
                    putInt("limit", 5000)
                    putBoolean("singleBatch", true)
                    putDocument(
                        "projection",
                        bsonDoc {
                            putInt("_id", 0)
                            putInt("dedupKey", 1)
                        }
                    )
                }
            )
            val batch = resp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
            buildSet {
                batch.forEach { item ->
                    val key = (item as? BsonDocument)?.getString("dedupKey").orEmpty().trim()
                    if (key.isNotBlank()) add(key)
                }
            }
        }
    }

    suspend fun upsertJob(job: JobDomain, userEmail: String? = null): Result<JobDomain> =
        withContext(Dispatchers.IO) {
            if (!isCloudPrimaryEnabled()) {
                return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
            }
            runCatching {
                ensureIndexesIfNeeded()
                val existing = getJobByDedupKey(job.dedupKey).getOrNull()
                val merged = if (existing != null) {
                    val mergedSources = (existing.sources + job.sources).filter { it.isNotBlank() }.distinct()
                    job.copy(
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

                val setBson = jobToBson(merged).apply {
                    val normEmail = userEmail?.trim()?.takeIf { it.isNotBlank() }?.let(CryptoSaltedHasher::normalizeEmail)
                    if (!normEmail.isNullOrBlank()) {
                        putString("user_email", normEmail)
                    }
                }

                commandExecutor.runCommand(
                    uri = mongoUri,
                    database = databaseName,
                    command = bsonDoc {
                        putString("update", collectionName)
                        putArray(
                            "updates",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("dedupKey", merged.dedupKey) })
                                    putDocument("u", bsonDoc { putDocument("\$set", setBson) })
                                    putBoolean("upsert", true)
                                }
                            )
                        )
                    }
                )
                merged
            }
        }

    suspend fun patchJobDescription(dedupKey: String, newDescription: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!isCloudPrimaryEnabled()) {
                return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
            }
            runCatching {
                commandExecutor.runCommand(
                    uri = mongoUri,
                    database = databaseName,
                    command = bsonDoc {
                        putString("update", collectionName)
                        putArray(
                            "updates",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("dedupKey", dedupKey) })
                                    putDocument(
                                        "u",
                                        bsonDoc {
                                            putDocument(
                                                "\$set",
                                                bsonDoc {
                                                    putString("aboutJob", newDescription.trim())
                                                    putLong("updatedAt", System.currentTimeMillis())
                                                }
                                            )
                                        }
                                    )
                                    putBoolean("upsert", false)
                                }
                            )
                        )
                    }
                )
                Unit
            }
        }

    suspend fun patchTailoredInfo(
        dedupKey: String,
        dirPath: String,
        atsScore: Int,
        addIn: Int,
        addOut: Int,
        addCost: Double
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!isCloudPrimaryEnabled()) {
            return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
        }
        runCatching {
            val resp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("update", collectionName)
                    putArray(
                        "updates",
                        listOf(
                            bsonDoc {
                                putDocument("q", bsonDoc { putString("dedupKey", dedupKey) })
                                putDocument(
                                    "u",
                                    bsonDoc {
                                        putDocument(
                                            "\$set",
                                            bsonDoc {
                                                putString("tailoredDirPath", dirPath)
                                                putInt("atsScore", atsScore)
                                                putLong("updatedAt", System.currentTimeMillis())
                                            }
                                        )
                                        putDocument(
                                            "\$inc",
                                            bsonDoc {
                                                putInt("inputTokens", addIn.coerceAtLeast(0))
                                                putInt("outputTokens", addOut.coerceAtLeast(0))
                                                putDouble("costUsd", addCost.coerceAtLeast(0.0))
                                            }
                                        )
                                    }
                                )
                                putBoolean("upsert", false)
                            }
                        )
                    )
                }
            )
            resp.getInt("n", 0)
        }
    }

    /**
     * Verified backup-before-delete for a single job card:
     * 1. Reads full document(s) from `job_details`
     * 2. Archives & verifies inside `backup_jobs` (`original_job_id` unique)
     * 3. Deletes from `job_details` ONLY AFTER `backup_jobs` confirmation succeeds
     */
    suspend fun backupAndDeleteJob(
        dedupKey: String,
        userEmail: String? = null,
        deletionReason: String = "USER_DELETED",
        deletionSource: String = "MATCHES_JOB_CARD"
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!isCloudPrimaryEnabled()) {
            return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
        }
        runCatching {
            val filter = combineFilters(
                bsonDoc { putString("dedupKey", dedupKey) },
                buildUserScopeFilter(userEmail)
            )
            val docsToDelete = findRawJobDocs(filter, limit = 1)
            if (docsToDelete.isEmpty()) {
                return@runCatching 0
            }

            archiveDocsToBackupVerified(
                sourceDocs = docsToDelete,
                actorEmail = userEmail,
                deletionReason = deletionReason,
                deletionSource = deletionSource
            )

            val deleteResp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("delete", collectionName)
                    putArray(
                        "deletes",
                        listOf(
                            bsonDoc {
                                putDocument("q", filter)
                                putInt("limit", 1)
                            }
                        )
                    )
                }
            )
            deleteResp.getInt("n", 0)
        }
    }

    /**
     * Verified backup-before-delete for Settings "Clear Local Job Cache":
     * 1. Queries all matching documents from `job_details`
     * 2. Archives every document idempotently into `backup_jobs` & confirms read-back count
     * 3. Deletes from `job_details` ONLY AFTER 100% backup verification succeeds
     */
    suspend fun backupAndClearAllJobs(
        userEmail: String? = null,
        deletionReason: String = "SETTINGS_CLEAR_CACHE",
        deletionSource: String = "SETTINGS_SCREEN"
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!isCloudPrimaryEnabled()) {
            return@withContext Result.failure(IllegalStateException("MONGODB_URI is not configured."))
        }
        runCatching {
            val filter = buildUserScopeFilter(userEmail) ?: bsonDoc {}
            val docsToArchive = findRawJobDocs(filter, limit = 5000)
            if (docsToArchive.isEmpty()) {
                return@runCatching 0
            }

            archiveDocsToBackupVerified(
                sourceDocs = docsToArchive,
                actorEmail = userEmail,
                deletionReason = deletionReason,
                deletionSource = deletionSource
            )

            val deleteResp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("delete", collectionName)
                    putArray(
                        "deletes",
                        listOf(
                            bsonDoc {
                                putDocument("q", filter)
                                putInt("limit", 0)
                            }
                        )
                    )
                }
            )
            deleteResp.getInt("n", docsToArchive.size)
        }
    }

    private suspend fun findRawJobDocs(filter: BsonDocument, limit: Int): List<BsonDocument> {
        val resp = commandExecutor.runCommand(
            uri = mongoUri,
            database = databaseName,
            command = bsonDoc {
                putString("find", collectionName)
                putDocument("filter", filter)
                putInt("limit", limit.coerceAtLeast(1))
                putBoolean("singleBatch", true)
            }
        )
        return resp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
            .mapNotNull { it as? BsonDocument }
    }

    private suspend fun archiveDocsToBackupVerified(
        sourceDocs: List<BsonDocument>,
        actorEmail: String?,
        deletionReason: String,
        deletionSource: String
    ) {
        if (sourceDocs.isEmpty()) return
        ensureBackupIndexesIfNeeded()
        val nowMs = System.currentTimeMillis()
        val normalizedActor = actorEmail?.trim()?.takeIf { it.isNotBlank() }?.let(CryptoSaltedHasher::normalizeEmail)
            ?: "system"

        val backupKeys = mutableListOf<String>()
        val updates = sourceDocs.map { src ->
            val rawIdValue = src["_id"]
            val originalJobId = when (rawIdValue) {
                is BsonObjectId -> rawIdValue.toHexString()
                is BsonString -> rawIdValue.value
                else -> src.getString("dedupKey").ifBlank { "job_${nowMs}_${backupKeys.size}" }
            }
            val originalDedupKey = src.getString("dedupKey")
            val docOwner = src.getString("user_email").ifBlank { normalizedActor }
            val originalCreatedAt = when (val c = src["createdAt"]) {
                is BsonDateTime -> BsonDateTime(c.millis)
                is BsonInt64 -> BsonDateTime(c.value)
                is BsonInt32 -> BsonDateTime(c.value.toLong())
                else -> BsonDateTime(nowMs)
            }

            val payload = BsonDocument(LinkedHashMap(src.entries).apply { remove("_id") }).apply {
                putString("original_job_id", originalJobId)
                putString("original_dedup_key", originalDedupKey)
                this["backup_date"] = BsonDateTime(nowMs)
                putString("deletion_reason", deletionReason)
                putString("deleted_by", normalizedActor)
                putString("deletion_source", deletionSource)
                this["original_created_at"] = originalCreatedAt
                putString("user_email", docOwner)
            }
            backupKeys.add(originalJobId)

            bsonDoc {
                putDocument("q", bsonDoc { putString("original_job_id", originalJobId) })
                putDocument("u", bsonDoc { putDocument("\$setOnInsert", payload) })
                putBoolean("upsert", true)
            }
        }

        // Write in chunks of 100 updates and verify zero writeErrors & read-back count
        updates.chunked(100).forEach { chunk ->
            val resp = commandExecutor.runCommand(
                uri = mongoUri,
                database = databaseName,
                command = bsonDoc {
                    putString("update", backupCollectionName)
                    putArray("updates", chunk)
                }
            )
            if (resp.getInt("n", 0) < chunk.size) {
                throw IllegalStateException(
                    "Backup write to '$backupCollectionName' wrote ${resp.getInt("n", 0)} of ${chunk.size} documents; deletion aborted."
                )
            }
        }

        val verifyResp = commandExecutor.runCommand(
            uri = mongoUri,
            database = databaseName,
            command = bsonDoc {
                putString("find", backupCollectionName)
                putDocument(
                    "filter",
                    bsonDoc {
                        putDocument(
                            "original_job_id",
                            bsonDoc { putArray("\$in", backupKeys.map { BsonString(it) }) }
                        )
                    }
                )
                putInt("limit", backupKeys.size + 5)
                putBoolean("singleBatch", true)
                putDocument(
                    "projection",
                    bsonDoc {
                        putInt("_id", 0)
                        putInt("original_job_id", 1)
                    }
                )
            }
        )
        val verifiedIds = verifyResp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
            .mapNotNull { (it as? BsonDocument)?.getString("original_job_id") }
            .toSet()

        if (!verifiedIds.containsAll(backupKeys)) {
            throw IllegalStateException(
                "Backup verification failed for '${backupKeys.size - verifiedIds.size}' job(s) in '$backupCollectionName'; deletion aborted."
            )
        }
    }

    companion object {
        const val DEFAULT_DATABASE = "Scraper"
        const val DEFAULT_COLLECTION = "job_details"
        const val DEFAULT_BACKUP_COLLECTION = "backup_jobs"

        private val REGEX_META_CHARS = Regex("[.*+?^\${}()|\\[\\]\\\\]")

        fun escapeRegex(input: String): String = REGEX_META_CHARS.replace(input) { "\\${it.value}" }

        fun buildUserScopeFilter(userEmail: String?): BsonDocument? {
            val normalized = userEmail?.trim()?.takeIf { it.isNotBlank() }?.let(CryptoSaltedHasher::normalizeEmail)
                ?: return null
            return bsonDoc {
                putArray(
                    "\$or",
                    listOf(
                        bsonDoc { putString("user_email", normalized) },
                        bsonDoc { putDocument("user_email", bsonDoc { putBoolean("\$exists", false) }) },
                        bsonDoc { putNull("user_email") },
                        bsonDoc { putString("user_email", "") }
                    )
                )
            }
        }

        fun buildCategoryFilter(category: JobCategoryFilter): BsonDocument = when (category) {
            JobCategoryFilter.ALL -> bsonDoc {}
            JobCategoryFilter.RECOMMENDED -> bsonDoc { putBoolean("isRecommended", true) }
            JobCategoryFilter.TAILORED -> bsonDoc {
                putArray(
                    "\$or",
                    listOf(
                        bsonDoc { putDocument("atsScore", bsonDoc { putNull("\$ne") }) },
                        bsonDoc {
                            putDocument(
                                "tailoredDirPath",
                                bsonDoc {
                                    putString("\$type", "string")
                                    putString("\$ne", "")
                                }
                            )
                        }
                    )
                )
            }
            JobCategoryFilter.NON_ALIGNED -> bsonDoc {
                putDocument("matchScore", bsonDoc { putNull("\$ne") })
                putDocument("isRecommended", bsonDoc { putBoolean("\$ne", true) })
            }
        }

        fun buildSearchFilter(queryText: String): BsonDocument? {
            val trimmed = queryText.trim().take(120)
            if (trimmed.isEmpty()) return null
            val escaped = escapeRegex(trimmed)
            return bsonDoc {
                putArray(
                    "\$or",
                    listOf("title", "company", "location", "aboutJob", "matchExplanation", "salary").map { field ->
                        bsonDoc { putRegex(field, escaped, "i") }
                    }
                )
            }
        }

        fun combineFilters(vararg filters: BsonDocument?): BsonDocument {
            val active = filters.filterNotNull().filter { it.entries.isNotEmpty() }
            return when (active.size) {
                0 -> bsonDoc {}
                1 -> active.first()
                else -> bsonDoc { putArray("\$and", active) }
            }
        }

        fun jobToBson(job: JobDomain): BsonDocument = bsonDoc {
            putString("dedupKey", job.dedupKey)
            putString("title", job.title)
            putString("company", job.company)
            putString("location", job.location)
            putString("experienceRequired", job.experienceRequired)
            putString("salary", job.salary)
            putString("aboutJob", job.aboutJob)
            putString("url", job.url)
            putArray("sources", job.sources.map { BsonString(it) })
            putBoolean("verifiedPassed", job.verifiedPassed)
            putString("verificationNote", job.verificationNote)
            putNullableInt("matchScore", job.matchScore)
            putString("matchExplanation", job.matchExplanation)
            putBoolean("isRecommended", job.isRecommended)
            putNullableInt("atsScore", job.atsScore)
            putNullableString("tailoredDirPath", job.tailoredDirPath)
            putString("cvHashAtEval", job.cvHashAtEval)
            putInt("inputTokens", job.inputTokens)
            putInt("outputTokens", job.outputTokens)
            putDouble("costUsd", job.costUsd)
            putLong("createdAt", job.createdAt)
            putLong("updatedAt", job.updatedAt)
        }

        fun bsonToJob(doc: BsonDocument): JobDomain {
            val sources = doc.getArray("sources")
                .mapNotNull { (it as? BsonString)?.value?.trim() }
                .filter { it.isNotBlank() }
            val now = System.currentTimeMillis()
            return JobDomain(
                id = 0L,
                dedupKey = doc.getString("dedupKey"),
                title = doc.getString("title"),
                company = doc.getString("company"),
                location = doc.getString("location"),
                experienceRequired = doc.getString("experienceRequired"),
                salary = doc.getString("salary"),
                aboutJob = doc.getString("aboutJob"),
                url = doc.getString("url"),
                sources = sources,
                verifiedPassed = doc.getBoolean("verifiedPassed", true),
                verificationNote = doc.getString("verificationNote"),
                matchScore = doc.getIntOrNull("matchScore"),
                matchExplanation = doc.getString("matchExplanation"),
                isRecommended = doc.getBoolean("isRecommended", false),
                atsScore = doc.getIntOrNull("atsScore"),
                tailoredDirPath = doc.getNullableString("tailoredDirPath")?.takeIf { it.isNotBlank() },
                cvHashAtEval = doc.getString("cvHashAtEval"),
                inputTokens = doc.getInt("inputTokens", 0),
                outputTokens = doc.getInt("outputTokens", 0),
                costUsd = doc.getDouble("costUsd", 0.0),
                createdAt = doc.getLong("createdAt", now),
                updatedAt = doc.getLong("updatedAt", now)
            )
        }
    }
}
