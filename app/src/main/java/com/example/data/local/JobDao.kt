package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface JobDao {

    @Query("SELECT * FROM jobs ORDER BY COALESCE(matchScore, -1) DESC, updatedAt DESC")
    fun observeAllJobs(): Flow<List<JobEntity>>

    @Query("SELECT * FROM jobs ORDER BY updatedAt DESC")
    suspend fun getAllJobsOnce(): List<JobEntity>

    @Query("SELECT * FROM jobs WHERE dedupKey = :dedupKey LIMIT 1")
    suspend fun getByDedupKey(dedupKey: String): JobEntity?

    @Query("SELECT dedupKey FROM jobs")
    suspend fun getAllDedupKeys(): List<String>

    @Query("SELECT COUNT(*) FROM jobs")
    suspend fun getTotalJobCount(): Int

    @Query(
        "SELECT * FROM jobs WHERE " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%') " +
            "ORDER BY COALESCE(matchScore, -1) DESC, updatedAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun queryAllPaged(search: String, limit: Int, offset: Int): List<JobEntity>

    @Query(
        "SELECT * FROM jobs WHERE isRecommended = 1 AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%') " +
            "ORDER BY COALESCE(matchScore, -1) DESC, updatedAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun queryRecommendedPaged(search: String, limit: Int, offset: Int): List<JobEntity>

    @Query(
        "SELECT * FROM jobs WHERE (atsScore IS NOT NULL OR (tailoredDirPath IS NOT NULL AND tailoredDirPath != '')) AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%') " +
            "ORDER BY COALESCE(matchScore, -1) DESC, updatedAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun queryTailoredPaged(search: String, limit: Int, offset: Int): List<JobEntity>

    @Query(
        "SELECT * FROM jobs WHERE matchScore IS NOT NULL AND isRecommended = 0 AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%') " +
            "ORDER BY COALESCE(matchScore, -1) DESC, updatedAt DESC LIMIT :limit OFFSET :offset"
    )
    suspend fun queryNonAlignedPaged(search: String, limit: Int, offset: Int): List<JobEntity>

    @Query(
        "SELECT COUNT(*) FROM jobs WHERE " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%')"
    )
    suspend fun countAllMatching(search: String): Int

    @Query(
        "SELECT COUNT(*) FROM jobs WHERE isRecommended = 1 AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%')"
    )
    suspend fun countRecommendedMatching(search: String): Int

    @Query(
        "SELECT COUNT(*) FROM jobs WHERE (atsScore IS NOT NULL OR (tailoredDirPath IS NOT NULL AND tailoredDirPath != '')) AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%')"
    )
    suspend fun countTailoredMatching(search: String): Int

    @Query(
        "SELECT COUNT(*) FROM jobs WHERE matchScore IS NOT NULL AND isRecommended = 0 AND " +
            "(:search = '' OR LOWER(title) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(company) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(location) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(aboutJob) LIKE '%' || LOWER(:search) || '%' " +
            "OR LOWER(matchExplanation) LIKE '%' || LOWER(:search) || '%')"
    )
    suspend fun countNonAlignedMatching(search: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: JobEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(jobs: List<JobEntity>)

    @Update
    suspend fun update(job: JobEntity)

    @Query("UPDATE jobs SET aboutJob = :aboutJob, updatedAt = :updatedAt WHERE dedupKey = :dedupKey")
    suspend fun updateJobDescription(dedupKey: String, aboutJob: String, updatedAt: Long = System.currentTimeMillis())

    @Query(
        "UPDATE jobs SET tailoredDirPath = :dirPath, atsScore = :atsScore, " +
            "inputTokens = inputTokens + :addIn, outputTokens = outputTokens + :addOut, " +
            "costUsd = costUsd + :addCost, updatedAt = :updatedAt WHERE dedupKey = :dedupKey"
    )
    suspend fun updateTailoredInfo(
        dedupKey: String,
        dirPath: String,
        atsScore: Int,
        addIn: Int,
        addOut: Int,
        addCost: Double,
        updatedAt: Long = System.currentTimeMillis()
    )

    @Query("DELETE FROM jobs WHERE dedupKey = :dedupKey")
    suspend fun deleteByDedupKey(dedupKey: String)

    @Query("DELETE FROM jobs")
    suspend fun clearAll()
}

@Dao
interface CvProfileDao {

    @Query("SELECT * FROM cv_profiles ORDER BY isActive DESC, updatedAt DESC")
    fun observeProfiles(): Flow<List<CvProfileEntity>>

    @Query("SELECT * FROM cv_profiles WHERE isActive = 1 LIMIT 1")
    fun observeActiveProfile(): Flow<CvProfileEntity?>

    @Query("SELECT * FROM cv_profiles WHERE isActive = 1 LIMIT 1")
    suspend fun getActiveProfileOnce(): CvProfileEntity?

    @Query("SELECT * FROM cv_profiles ORDER BY updatedAt DESC")
    suspend fun getAllProfilesOnce(): List<CvProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: CvProfileEntity): Long

    @Query("UPDATE cv_profiles SET isActive = 0")
    suspend fun clearActiveFlags()

    @Query("UPDATE cv_profiles SET isActive = 1 WHERE id = :id")
    suspend fun markActive(id: Long)

    @Query("SELECT * FROM cv_profiles WHERE cvHash = :cvHash LIMIT 1")
    suspend fun getByCvHash(cvHash: String): CvProfileEntity?

    @Query("DELETE FROM cv_profiles WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM cv_profiles")
    suspend fun clearAll()
}

@Dao
interface TokenLedgerDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: TokenLedgerEntity)

    @Query("SELECT COALESCE(SUM(inputTokens), 0) FROM token_ledger WHERE timestamp >= :sinceMs")
    fun observeInputTokensSince(sinceMs: Long): Flow<Int>

    @Query("SELECT COALESCE(SUM(outputTokens), 0) FROM token_ledger WHERE timestamp >= :sinceMs")
    fun observeOutputTokensSince(sinceMs: Long): Flow<Int>

    @Query("SELECT COALESCE(SUM(costUsd), 0.0) FROM token_ledger WHERE timestamp >= :sinceMs")
    fun observeCostSince(sinceMs: Long): Flow<Double>

    @Query("SELECT COALESCE(SUM(costUsd), 0.0) FROM token_ledger WHERE timestamp >= :sinceMs")
    suspend fun getCostSinceOnce(sinceMs: Long): Double

    @Query("DELETE FROM token_ledger")
    suspend fun resetLedger()
}
