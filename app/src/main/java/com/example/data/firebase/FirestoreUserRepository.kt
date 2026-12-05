package com.example.data.firebase

import com.example.data.prefs.UserSettings
import com.example.domain.engine.DedupHasher
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FirestoreUserRepository @Inject constructor(
    private val firestore: FirebaseFirestore,
    private val auth: FirebaseAuth
) {

    fun currentUserIdOrNull(): String? = auth.currentUser?.uid?.takeIf { it.isNotBlank() }

    private fun requireUserId(): String =
        currentUserIdOrNull() ?: throw IllegalStateException("Google Sign-In authentication required")

    private fun userDocRef(userId: String) = firestore.collection("users").document(userId)

    private fun jobsCollection(userId: String) = userDocRef(userId).collection("jobs")

    private fun cvProfilesCollection(userId: String) = userDocRef(userId).collection("cvProfiles")

    fun jobDocId(dedupKey: String): String = sanitizeDocId(dedupKey, prefix = "job")

    fun cvDocId(profile: CvProfile): String {
        val base = profile.cvHash.ifBlank {
            DedupHasher.computeContentHash("${profile.label}|${profile.rawText}")
        }
        return sanitizeDocId("cv_${base.take(40)}", prefix = "cv")
    }

    fun cvDocIdFromHash(cvHash: String): String = sanitizeDocId("cv_${cvHash.take(40)}", prefix = "cv")

    private fun sanitizeDocId(raw: String, prefix: String): String {
        val cleaned = raw.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").take(120)
        return cleaned.ifBlank { "${prefix}_${DedupHasher.computeContentHash(raw).take(32)}" }
    }

    // -------------------------------------------------------------------------
    // USER PROFILE (/users/{userId})
    // -------------------------------------------------------------------------

    fun observeUserProfile(userId: String): Flow<FirestoreUserProfile?> {
        val path = "users/$userId"
        return userDocRef(userId)
            .snapshots()
            .map { snapshot ->
                if (!snapshot.exists()) {
                    null
                } else {
                    snapshot.toObject(
                        FirestoreUserProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
            }
            .catch { error ->
                if (error is CancellationException) {
                    val cause = error.cause
                    if (cause == null || cause is CancellationException) throw error
                    handleFirestoreError(cause, OperationType.GET, path, auth)
                    throw cause
                }
                handleFirestoreError(error, OperationType.GET, path, auth)
                throw error
            }
    }

    suspend fun upsertUserProfile(user: FirebaseUser, settings: UserSettings? = null): Result<Unit> {
        val uid = user.uid
        val path = "users/$uid"
        return try {
            val docRef = userDocRef(uid)
            val snapshot = docRef.get().await()
            val cleanName = (user.displayName ?: user.email?.substringBefore("@") ?: "JobPulse User").take(120)
            val cleanEmail = (user.email ?: "").take(254)
            val cleanPhoto = user.photoUrl?.toString()?.take(500)
            val allowedTheme = settings?.darkThemePreference?.uppercase()?.takeIf {
                it in setOf("SYSTEM", "LIGHT", "DARK")
            }

            if (!snapshot.exists()) {
                val createMap = mutableMapOf<String, Any>(
                    "userId" to uid,
                    "displayName" to cleanName,
                    "email" to cleanEmail,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                cleanPhoto?.let { createMap["photoUrl"] = it }
                settings?.let {
                    if (it.defaultRole.isNotBlank()) createMap["preferredRole"] = it.defaultRole.take(120)
                    if (it.defaultLocation.isNotBlank()) createMap["preferredLocation"] = it.defaultLocation.take(120)
                    if (it.defaultExperience.isNotBlank()) createMap["preferredExperience"] = it.defaultExperience.take(60)
                    createMap["preferredProvider"] = it.provider.name.take(40)
                    if (it.selectedModel.isNotBlank()) createMap["preferredModel"] = it.selectedModel.take(120)
                    allowedTheme?.let { theme -> createMap["darkThemePreference"] = theme }
                }
                docRef.set(createMap).await()
            } else {
                val updateMap = mutableMapOf<String, Any>(
                    "displayName" to cleanName,
                    "email" to cleanEmail,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                cleanPhoto?.let { updateMap["photoUrl"] = it }
                docRef.update(updateMap).await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun updateUserPreferences(
        darkThemePreference: String? = null,
        preferredRole: String? = null,
        preferredLocation: String? = null,
        preferredExperience: String? = null,
        preferredProvider: String? = null,
        preferredModel: String? = null
    ): Result<Unit> {
        val user = auth.currentUser ?: return Result.failure(IllegalStateException("Authentication required"))
        val path = "users/${user.uid}"
        return try {
            val docRef = userDocRef(user.uid)
            val snapshot = docRef.get().await()
            if (!snapshot.exists()) {
                upsertUserProfile(user).getOrThrow()
            }
            val updates = mutableMapOf<String, Any>(
                "updatedAt" to FieldValue.serverTimestamp()
            )
            darkThemePreference?.uppercase()?.takeIf { it in setOf("SYSTEM", "LIGHT", "DARK") }?.let {
                updates["darkThemePreference"] = it
            }
            preferredRole?.trim()?.takeIf { it.isNotBlank() }?.let { updates["preferredRole"] = it.take(120) }
            preferredLocation?.trim()?.takeIf { it.isNotBlank() }?.let { updates["preferredLocation"] = it.take(120) }
            preferredExperience?.trim()?.takeIf { it.isNotBlank() }?.let { updates["preferredExperience"] = it.take(60) }
            preferredProvider?.trim()?.takeIf { it.isNotBlank() }?.let { updates["preferredProvider"] = it.take(40) }
            preferredModel?.trim()?.takeIf { it.isNotBlank() }?.let { updates["preferredModel"] = it.take(120) }

            docRef.update(updates).await()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path, auth)
            Result.failure(e)
        }
    }

    // -------------------------------------------------------------------------
    // SAVED JOBS (/users/{userId}/jobs/{jobId})
    // -------------------------------------------------------------------------

    fun observeSavedJobs(userId: String): Flow<List<JobDomain>> {
        val path = "users/$userId/jobs"
        return jobsCollection(userId)
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .snapshots()
            .map { snapshot ->
                snapshot.documents.mapNotNull { doc ->
                    doc.toObject(
                        FirestoreSavedJob::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )?.toDomain()
                }
            }
            .catch { error ->
                if (error is CancellationException) {
                    val cause = error.cause
                    if (cause == null || cause is CancellationException) throw error
                    handleFirestoreError(cause, OperationType.LIST, path, auth)
                    throw cause
                }
                handleFirestoreError(error, OperationType.LIST, path, auth)
                throw error
            }
    }

    suspend fun upsertJob(job: JobDomain): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = jobDocId(job.dedupKey)
        val path = "users/$uid/jobs/$docId"
        return try {
            val docRef = jobsCollection(uid).document(docId)
            val snapshot = docRef.get().await()
            if (!snapshot.exists()) {
                docRef.set(FirestoreSavedJob.buildCreateMap(uid, job)).await()
            } else {
                docRef.update(FirestoreSavedJob.buildUpdateMap(job)).await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun updateJobDescription(dedupKey: String, aboutJob: String): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = jobDocId(dedupKey)
        val path = "users/$uid/jobs/$docId"
        return try {
            val docRef = jobsCollection(uid).document(docId)
            val snapshot = docRef.get().await()
            if (snapshot.exists()) {
                docRef.update(
                    mapOf(
                        "aboutJob" to aboutJob.trim().take(20000),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun updateJobTailoredInfo(
        dedupKey: String,
        dirPath: String,
        atsScore: Int,
        inputTokens: Int,
        outputTokens: Int,
        costUsd: Double
    ): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = jobDocId(dedupKey)
        val path = "users/$uid/jobs/$docId"
        return try {
            val docRef = jobsCollection(uid).document(docId)
            val snapshot = docRef.get().await()
            if (snapshot.exists()) {
                docRef.update(
                    mapOf(
                        "tailoredDirPath" to dirPath.take(1000),
                        "atsScore" to atsScore.coerceIn(0, 100),
                        "inputTokens" to inputTokens.coerceAtLeast(0),
                        "outputTokens" to outputTokens.coerceAtLeast(0),
                        "costUsd" to costUsd.coerceAtLeast(0.0),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun deleteJob(dedupKey: String): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = jobDocId(dedupKey)
        val path = "users/$uid/jobs/$docId"
        return try {
            jobsCollection(uid).document(docId).delete().await()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path, auth)
            Result.failure(e)
        }
    }

    // -------------------------------------------------------------------------
    // CV PROFILES (/users/{userId}/cvProfiles/{cvId})
    // -------------------------------------------------------------------------

    fun observeCvProfiles(userId: String): Flow<List<CvProfile>> {
        val path = "users/$userId/cvProfiles"
        return cvProfilesCollection(userId)
            .orderBy("updatedAt", Query.Direction.DESCENDING)
            .snapshots()
            .map { snapshot ->
                snapshot.documents.mapNotNull { doc ->
                    doc.toObject(
                        FirestoreCvProfile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )?.toDomain()
                }
            }
            .catch { error ->
                if (error is CancellationException) {
                    val cause = error.cause
                    if (cause == null || cause is CancellationException) throw error
                    handleFirestoreError(cause, OperationType.LIST, path, auth)
                    throw cause
                }
                handleFirestoreError(error, OperationType.LIST, path, auth)
                throw error
            }
    }

    suspend fun upsertCvProfile(profile: CvProfile): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = cvDocId(profile)
        val path = "users/$uid/cvProfiles/$docId"
        return try {
            if (profile.isActive) {
                val existingDocs = cvProfilesCollection(uid).get().await()
                val batch = firestore.batch()
                var hasDeactivations = false
                existingDocs.documents.forEach { doc ->
                    if (doc.id != docId && doc.getBoolean("active") == true) {
                        batch.update(
                            doc.reference,
                            mapOf(
                                "active" to false,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        )
                        hasDeactivations = true
                    }
                }
                if (hasDeactivations) {
                    batch.commit().await()
                }
            }

            val docRef = cvProfilesCollection(uid).document(docId)
            val snapshot = docRef.get().await()
            if (!snapshot.exists()) {
                docRef.set(FirestoreCvProfile.buildCreateMap(uid, profile)).await()
            } else {
                docRef.update(FirestoreCvProfile.buildUpdateMap(profile)).await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun setActiveCvProfileByHash(activeCvHash: String): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val targetDocId = cvDocIdFromHash(activeCvHash)
        val path = "users/$uid/cvProfiles"
        return try {
            val docs = cvProfilesCollection(uid).get().await()
            val batch = firestore.batch()
            var hasChanges = false
            docs.documents.forEach { doc ->
                val shouldBeActive = doc.id == targetDocId
                if (doc.getBoolean("active") != shouldBeActive) {
                    batch.update(
                        doc.reference,
                        mapOf(
                            "active" to shouldBeActive,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    hasChanges = true
                }
            }
            if (hasChanges) {
                batch.commit().await()
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path, auth)
            Result.failure(e)
        }
    }

    suspend fun deleteCvProfileByHash(cvHash: String): Result<Unit> {
        val uid = currentUserIdOrNull() ?: return Result.failure(IllegalStateException("Authentication required"))
        val docId = cvDocIdFromHash(cvHash)
        val path = "users/$uid/cvProfiles/$docId"
        return try {
            cvProfilesCollection(uid).document(docId).delete().await()
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path, auth)
            Result.failure(e)
        }
    }
}
