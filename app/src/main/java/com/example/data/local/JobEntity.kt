package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain

@Entity(
    tableName = "jobs",
    indices = [
        Index(value = ["dedupKey"], unique = true),
        Index(value = ["isRecommended"]),
        Index(value = ["updatedAt"])
    ]
)
data class JobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val dedupKey: String,
    val externalId: String = "",
    val title: String,
    val company: String,
    val location: String,
    val experienceRequired: String = "",
    val salary: String = "",
    val aboutJob: String = "",
    val url: String = "",
    val sourcesCsv: String = "",
    val matchScore: Int? = null,
    val matchExplanation: String = "",
    val isRecommended: Boolean = false,
    val atsScore: Int? = null,
    val tailoredDirPath: String? = null,
    val cvHashAtEval: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0,
    val verifiedPassed: Boolean = true,
    val verificationNote: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): JobDomain = JobDomain(
        id = id,
        dedupKey = dedupKey,
        externalId = externalId,
        title = title,
        company = company,
        location = location,
        experienceRequired = experienceRequired,
        salary = salary,
        aboutJob = aboutJob,
        url = url,
        sources = sourcesCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct(),
        matchScore = matchScore,
        matchExplanation = matchExplanation,
        isRecommended = isRecommended,
        atsScore = atsScore,
        tailoredDirPath = tailoredDirPath,
        cvHashAtEval = cvHashAtEval,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        costUsd = costUsd,
        verifiedPassed = verifiedPassed,
        verificationNote = verificationNote,
        createdAt = createdAt,
        updatedAt = updatedAt
    )

    companion object {
        fun fromDomain(job: JobDomain): JobEntity = JobEntity(
            id = job.id,
            dedupKey = job.dedupKey,
            externalId = job.externalId,
            title = job.title,
            company = job.company,
            location = job.location,
            experienceRequired = job.experienceRequired,
            salary = job.salary,
            aboutJob = job.aboutJob,
            url = job.url,
            sourcesCsv = job.sources.distinct().joinToString(","),
            matchScore = job.matchScore,
            matchExplanation = job.matchExplanation,
            isRecommended = job.isRecommended,
            atsScore = job.atsScore,
            tailoredDirPath = job.tailoredDirPath,
            cvHashAtEval = job.cvHashAtEval,
            inputTokens = job.inputTokens,
            outputTokens = job.outputTokens,
            costUsd = job.costUsd,
            verifiedPassed = job.verifiedPassed,
            verificationNote = job.verificationNote,
            createdAt = job.createdAt,
            updatedAt = job.updatedAt
        )
    }
}

@Entity(tableName = "cv_profiles")
data class CvProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val label: String,
    val rawText: String,
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val linkedinUrl: String = "",
    val githubUrl: String = "",
    val location: String = "",
    val headline: String = "",
    val educationSummary: String = "",
    val certificationsSummary: String = "",
    val isActive: Boolean = false,
    val cvHash: String = "",
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toDomain(): CvProfile = CvProfile(
        id = id,
        label = label,
        rawText = rawText,
        fullName = fullName,
        email = email,
        phone = phone,
        linkedinUrl = linkedinUrl,
        githubUrl = githubUrl,
        location = location,
        headline = headline,
        educationSummary = educationSummary,
        certificationsSummary = certificationsSummary,
        isActive = isActive,
        cvHash = cvHash,
        updatedAt = updatedAt
    )

    companion object {
        fun fromDomain(profile: CvProfile): CvProfileEntity = CvProfileEntity(
            id = profile.id,
            label = profile.label,
            rawText = profile.rawText,
            fullName = profile.fullName,
            email = profile.email,
            phone = profile.phone,
            linkedinUrl = profile.linkedinUrl,
            githubUrl = profile.githubUrl,
            location = profile.location,
            headline = profile.headline,
            educationSummary = profile.educationSummary,
            certificationsSummary = profile.certificationsSummary,
            isActive = profile.isActive,
            cvHash = profile.cvHash,
            updatedAt = profile.updatedAt
        )
    }
}

@Entity(tableName = "token_ledger")
data class TokenLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val jobDedupKey: String,
    val provider: String,
    val model: String,
    val operation: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val costUsd: Double,
    val timestamp: Long = System.currentTimeMillis()
)
