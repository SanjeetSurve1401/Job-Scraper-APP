package com.example.data.firebase

import androidx.annotation.Keep
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class FirestoreUserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val email: String = "",
    val photoUrl: String? = null,
    val preferredRole: String? = null,
    val preferredLocation: String? = null,
    val preferredExperience: String? = null,
    val preferredProvider: String? = null,
    val preferredModel: String? = null,
    val darkThemePreference: String? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class FirestoreSavedJob(
    @DocumentId val id: String = "",
    val userId: String = "",
    val dedupKey: String = "",
    val externalId: String = "",
    val title: String = "",
    val company: String = "",
    val location: String = "",
    val experienceRequired: String = "",
    val salary: String = "",
    val aboutJob: String = "",
    val url: String = "",
    val sources: List<String> = emptyList(),
    val matchScore: Int? = null,
    val matchExplanation: String = "",
    val recommended: Boolean = false,
    val atsScore: Int? = null,
    val tailoredDirPath: String? = null,
    val cvHashAtEval: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0,
    val verifiedPassed: Boolean = true,
    val verificationNote: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toDomain(): JobDomain {
        val createdMs = createdAt?.toDate()?.time ?: System.currentTimeMillis()
        val updatedMs = updatedAt?.toDate()?.time ?: createdMs
        return JobDomain(
            id = 0L,
            dedupKey = dedupKey.ifBlank { id },
            externalId = externalId,
            title = title,
            company = company,
            location = location,
            experienceRequired = experienceRequired,
            salary = salary,
            aboutJob = aboutJob,
            url = url,
            sources = sources,
            matchScore = matchScore,
            matchExplanation = matchExplanation,
            isRecommended = recommended,
            atsScore = atsScore,
            tailoredDirPath = tailoredDirPath,
            cvHashAtEval = cvHashAtEval,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            costUsd = costUsd,
            verifiedPassed = verifiedPassed,
            verificationNote = verificationNote,
            createdAt = createdMs,
            updatedAt = updatedMs
        )
    }

    companion object {
        fun buildCreateMap(userId: String, job: JobDomain): Map<String, Any> {
            val mutable = buildUpdateMap(job).toMutableMap()
            mutable["userId"] = userId
            mutable["dedupKey"] = job.dedupKey.trim().take(128).ifBlank { "job_${System.currentTimeMillis()}" }
            mutable["createdAt"] = FieldValue.serverTimestamp()
            return mutable
        }

        fun buildUpdateMap(job: JobDomain): Map<String, Any> {
            val raw: Map<String, Any?> = mapOf(
                "externalId" to job.externalId.take(128),
                "title" to job.title.trim().take(240).ifBlank { "Untitled Role" },
                "company" to job.company.trim().take(200),
                "location" to job.location.trim().take(200),
                "experienceRequired" to job.experienceRequired.take(120),
                "salary" to job.salary.take(120),
                "aboutJob" to job.aboutJob.take(20000),
                "url" to job.url.take(1000),
                "sources" to job.sources.filter { it.isNotBlank() }.distinct().take(10),
                "matchScore" to job.matchScore?.coerceIn(0, 10),
                "matchExplanation" to job.matchExplanation.take(4000),
                "recommended" to job.isRecommended,
                "atsScore" to job.atsScore?.coerceIn(0, 100),
                "tailoredDirPath" to job.tailoredDirPath?.takeIf { it.isNotBlank() }?.take(1000),
                "cvHashAtEval" to job.cvHashAtEval.take(128),
                "inputTokens" to job.inputTokens.coerceAtLeast(0),
                "outputTokens" to job.outputTokens.coerceAtLeast(0),
                "costUsd" to job.costUsd.coerceAtLeast(0.0),
                "verifiedPassed" to job.verifiedPassed,
                "verificationNote" to job.verificationNote.take(500),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            return raw.filterValues { it != null }.mapValues { it.value!! }
        }
    }
}

@Keep
@IgnoreExtraProperties
data class FirestoreCvProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val label: String = "",
    val rawText: String = "",
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val linkedinUrl: String = "",
    val githubUrl: String = "",
    val location: String = "",
    val headline: String = "",
    val educationSummary: String = "",
    val certificationsSummary: String = "",
    val active: Boolean = false,
    val cvHash: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun toDomain(): CvProfile {
        val updatedMs = updatedAt?.toDate()?.time ?: createdAt?.toDate()?.time ?: System.currentTimeMillis()
        return CvProfile(
            id = 0L,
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
            isActive = active,
            cvHash = cvHash,
            updatedAt = updatedMs
        )
    }

    companion object {
        fun buildCreateMap(userId: String, profile: CvProfile): Map<String, Any> {
            val mutable = buildUpdateMap(profile).toMutableMap()
            mutable["userId"] = userId
            mutable["createdAt"] = FieldValue.serverTimestamp()
            return mutable
        }

        fun buildUpdateMap(profile: CvProfile): Map<String, Any> {
            val raw: Map<String, Any?> = mapOf(
                "label" to profile.label.trim().take(120).ifBlank { "Master CV" },
                "rawText" to profile.rawText.take(60000),
                "fullName" to profile.fullName.take(150),
                "email" to profile.email.take(254),
                "phone" to profile.phone.take(40),
                "linkedinUrl" to profile.linkedinUrl.take(500),
                "githubUrl" to profile.githubUrl.take(500),
                "location" to profile.location.take(200),
                "headline" to profile.headline.take(240),
                "educationSummary" to profile.educationSummary.take(2000),
                "certificationsSummary" to profile.certificationsSummary.take(2000),
                "active" to profile.isActive,
                "cvHash" to profile.cvHash.take(128),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            return raw.filterValues { it != null }.mapValues { it.value!! }
        }
    }
}

data class FirestoreCloudStatus(
    val isConnected: Boolean = false,
    val isSyncing: Boolean = false,
    val cloudJobCount: Int = 0,
    val cloudCvCount: Int = 0,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null
)
