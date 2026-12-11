package com.example.data.firebase

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.domain.model.CvProfile
import com.example.domain.model.JobDomain
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FirestoreHandlerAndRepositoryTest {

    private lateinit var context: Context
    private lateinit var auth: FirebaseAuth
    private lateinit var firestore: FirebaseFirestore
    private lateinit var repository: FirestoreUserRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setProjectId("test-jobpulse-project")
                    .setApplicationId("1:1234567890:android:abcdef123456")
                    .setApiKey("AIzaSyTestDummyFirebaseKeyForUnitTests")
                    .build()
            )
        }
        auth = FirebaseAuth.getInstance()
        auth.signOut()
        firestore = FirebaseFirestore.getInstance()
        repository = FirestoreUserRepository(firestore, auth)
    }

    // =========================================================================
    // 1. FirestoreErrorHandler
    // =========================================================================

    @Test
    fun handleFirestoreError_formatsStructuredJsonForAllOperationTypesAndNullPath() {
        for (op in OperationType.entries) {
            val payloadStr = handleFirestoreError(
                error = IllegalStateException("PERMISSION_DENIED: missing auth"),
                operationType = op,
                path = "users/u123/jobs/j1",
                auth = auth
            )
            val json = JSONObject(payloadStr)
            assertEquals("PERMISSION_DENIED: missing auth", json.getString("error"))
            assertEquals(op.value, json.getString("operationType"))
            assertEquals("users/u123/jobs/j1", json.getString("path"))

            val authInfo = json.getJSONObject("authInfo")
            assertTrue(authInfo.isNull("userId"))
            assertTrue(authInfo.isNull("email"))
            assertFalse(authInfo.getBoolean("emailVerified"))
            assertFalse(authInfo.getBoolean("isAnonymous"))
            assertEquals(0, authInfo.getJSONArray("providerInfo").length())
        }

        // Null path and Throwable without message fall back cleanly
        val nullPathPayload = handleFirestoreError(
            error = RuntimeException(),
            operationType = OperationType.GET,
            path = null,
            auth = auth
        )
        val parsed = JSONObject(nullPathPayload)
        assertTrue(parsed.isNull("path"))
        assertTrue(parsed.getString("error").contains("RuntimeException"))
    }

    // =========================================================================
    // 2. FirestoreModels Mapping, Clamping & Sanitization
    // =========================================================================

    @Test
    fun firestoreSavedJob_buildCreateAndUpdateMapsClampValuesAndOmitBlankOptionals() {
        val job = JobDomain(
            dedupKey = "   ",
            title = "   ",
            company = "  Acme Corp  ",
            location = "  Pune  ",
            sources = listOf("LinkedIn", "", "LinkedIn", "Glassdoor"),
            matchScore = 15, // clamped to 10
            atsScore = -5,   // clamped to 0
            tailoredDirPath = "   ", // omitted because blank
            inputTokens = -10,
            outputTokens = -20,
            costUsd = -0.5,
            isRecommended = true
        )

        val updateMap = FirestoreSavedJob.buildUpdateMap(job)
        assertEquals("Untitled Role", updateMap["title"])
        assertEquals("Acme Corp", updateMap["company"])
        assertEquals("Pune", updateMap["location"])
        assertEquals(listOf("LinkedIn", "Glassdoor"), updateMap["sources"])
        assertEquals(10, updateMap["matchScore"])
        assertEquals(0, updateMap["atsScore"])
        assertFalse(updateMap.containsKey("tailoredDirPath"))
        assertEquals(0, updateMap["inputTokens"])
        assertEquals(0, updateMap["outputTokens"])
        assertEquals(0.0, updateMap["costUsd"] as Double, 0.0001)
        assertEquals(true, updateMap["recommended"])
        assertNotNull(updateMap["updatedAt"])

        val createMap = FirestoreSavedJob.buildCreateMap("uid_42", job)
        assertEquals("uid_42", createMap["userId"])
        assertTrue((createMap["dedupKey"] as String).startsWith("job_"))
        assertEquals(FieldValue.serverTimestamp(), createMap["createdAt"])

        // Domain conversion uses doc id when dedupKey is blank
        val saved = FirestoreSavedJob(
            id = "doc_fallback_id",
            title = "QA Lead",
            recommended = true,
            createdAt = Timestamp(Date(10_000L)),
            updatedAt = Timestamp(Date(20_000L))
        )
        val domain = saved.toDomain()
        assertEquals("doc_fallback_id", domain.dedupKey)
        assertTrue(domain.isRecommended)
        assertEquals(10_000L, domain.createdAt)
        assertEquals(20_000L, domain.updatedAt)
    }

    @Test
    fun firestoreCvProfile_buildCreateAndUpdateMapsAndToDomain() {
        val profile = CvProfile(
            label = "  ",
            rawText = "Kotlin QA Engineer",
            fullName = "Priya Rao",
            isActive = true,
            cvHash = "abc123"
        )
        val createMap = FirestoreCvProfile.buildCreateMap("uid_9", profile)
        assertEquals("uid_9", createMap["userId"])
        assertEquals("Master CV", createMap["label"])
        assertEquals(true, createMap["active"])
        assertNotNull(createMap["createdAt"])
        assertNotNull(createMap["updatedAt"])

        val domain = FirestoreCvProfile(
            label = "Android CV",
            fullName = "Priya Rao",
            active = true,
            cvHash = "abc123",
            updatedAt = Timestamp(Date(50_000L))
        ).toDomain()
        assertEquals("Android CV", domain.label)
        assertTrue(domain.isActive)
        assertEquals(50_000L, domain.updatedAt)
    }

    // =========================================================================
    // 3. FirestoreUserRepository Doc ID Sanitization & Unauthenticated Guards
    // =========================================================================

    @Test
    fun repository_docIdSanitizationHandlesSpecialCharsBlankAndLongInputs() {
        assertEquals("qa_lead_acme_pune", repository.jobDocId("qa/lead@acme.pune"))
        assertTrue(repository.jobDocId("   ").startsWith("job_"))
        assertEquals(120, repository.jobDocId("a".repeat(200)).length)

        val hashedCv = CvProfile(label = "CV", rawText = "Text", cvHash = "abcdef1234567890")
        assertEquals("cv_abcdef1234567890", repository.cvDocId(hashedCv))
        assertEquals("cv_abcdef1234567890", repository.cvDocIdFromHash("abcdef1234567890"))

        val unhashedCv = CvProfile(label = "Master", rawText = "Sample content", cvHash = "")
        val generatedId = repository.cvDocId(unhashedCv)
        assertTrue(generatedId.startsWith("cv_"))
        assertTrue(generatedId.length > 10)
    }

    @Test
    fun repository_allAuthenticatedMutationsFailCleanlyWhenSignedOut() = runTest {
        assertNull(repository.currentUserIdOrNull())

        val sampleJob = JobDomain(dedupKey = "k1", title = "QA", company = "Acme", location = "Pune")
        val sampleCv = CvProfile(label = "CV", rawText = "Resume", cvHash = "h1", isActive = true)

        val results = listOf(
            repository.updateUserPreferences(darkThemePreference = "DARK"),
            repository.upsertJob(sampleJob),
            repository.updateJobDescription("k1", "New JD"),
            repository.updateJobTailoredInfo("k1", "/tmp/dir", 90, 100, 50, 0.01),
            repository.deleteJob("k1"),
            repository.upsertCvProfile(sampleCv),
            repository.setActiveCvProfileByHash("h1"),
            repository.deleteCvProfileByHash("h1")
        )

        results.forEach { res ->
            assertTrue("Expected failure when unauthenticated", res.isFailure)
            assertTrue(res.exceptionOrNull() is IllegalStateException)
            assertTrue(res.exceptionOrNull()?.message.orEmpty().contains("Authentication required"))
        }
    }
}
