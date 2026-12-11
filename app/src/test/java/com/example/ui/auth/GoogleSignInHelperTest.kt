package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CreateCredentialRequest
import androidx.credentials.CreateCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.PrepareGetCredentialResponse
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.NoCredentialException
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GoogleSignInHelperTest {

    private lateinit var appContext: Context
    private lateinit var activity: Activity
    private lateinit var firebaseAuth: FirebaseAuth

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(appContext).isEmpty()) {
            FirebaseApp.initializeApp(
                appContext,
                FirebaseOptions.Builder()
                    .setProjectId("test-jobpulse-auth")
                    .setApplicationId("1:1234567890:android:abcdef111222")
                    .setApiKey("AIzaSyTestDummyFirebaseAuthKey")
                    .build()
            )
        }
        firebaseAuth = FirebaseAuth.getInstance()
        firebaseAuth.signOut()
        activity = Robolectric.buildActivity(Activity::class.java).create().get()
    }

    // =========================================================================
    // 1. Context.findActivity()
    // =========================================================================

    @Test
    fun findActivity_resolvesDirectWrappedAndReturnsNullForApplicationContext() {
        assertSame(activity, activity.findActivity())

        val wrappedOnce = ContextWrapper(activity)
        val wrappedTwice = ContextWrapper(wrappedOnce)
        assertSame(activity, wrappedTwice.findActivity())

        assertNull(appContext.findActivity())
    }

    // =========================================================================
    // 2. attemptSilentGoogleSignIn
    // =========================================================================

    @Test
    fun attemptSilentGoogleSignIn_handlesNonActivityAndAllErrorBranches() = runTest {
        // Non-Activity context returns Cancelled immediately
        val noActivityResult = attemptSilentGoogleSignIn(appContext, FakeCredentialManager())
        assertEquals(GoogleSignInResult.Cancelled, noActivityResult)

        // NoCredentialException -> Cancelled
        val noCredResult = attemptSilentGoogleSignIn(
            activity,
            FakeCredentialManager(onGetError = NoCredentialException("none"))
        )
        assertEquals(GoogleSignInResult.Cancelled, noCredResult)

        // GetCredentialCancellationException -> Cancelled
        val cancelResult = attemptSilentGoogleSignIn(
            activity,
            FakeCredentialManager(onGetError = GetCredentialCancellationException("cancelled"))
        )
        assertEquals(GoogleSignInResult.Cancelled, cancelResult)

        // GetCredentialUnknownException -> Cancelled
        val unknownResult = attemptSilentGoogleSignIn(
            activity,
            FakeCredentialManager(onGetError = GetCredentialUnknownException("unknown"))
        )
        assertEquals(GoogleSignInResult.Cancelled, unknownResult)

        // Unexpected CustomCredential type -> Cancelled
        val unexpectedCred = CustomCredential("com.example.UNEXPECTED_TYPE", Bundle())
        val unexpectedResult = attemptSilentGoogleSignIn(
            activity,
            FakeCredentialManager(onGetResponse = GetCredentialResponse(unexpectedCred))
        )
        assertEquals(GoogleSignInResult.Cancelled, unexpectedResult)
    }

    @Test
    fun attemptSilentGoogleSignIn_rethrowsCoroutineCancellationException() = runTest {
        val cancellingManager = FakeCredentialManager(throwOnGet = CancellationException("scope cancelled"))
        val thrown = runCatching {
            attemptSilentGoogleSignIn(activity, cancellingManager)
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }

    // =========================================================================
    // 3. signInWithGoogleInteractive
    // =========================================================================

    @Test
    fun signInWithGoogleInteractive_mapsNonActivityCancellationsAndErrorsCorrectly() = runTest {
        // Non-Activity context -> Error
        val noActivity = signInWithGoogleInteractive(appContext, FakeCredentialManager())
        assertTrue(noActivity is GoogleSignInResult.Error)
        assertTrue((noActivity as GoogleSignInResult.Error).message.contains("Unable to open Google Sign-In"))

        // User cancelled -> Cancelled
        val cancelled = signInWithGoogleInteractive(
            activity,
            FakeCredentialManager(onGetError = GetCredentialCancellationException("user dismissed"))
        )
        assertEquals(GoogleSignInResult.Cancelled, cancelled)

        // No Google account -> descriptive Error
        val noAccount = signInWithGoogleInteractive(
            activity,
            FakeCredentialManager(onGetError = NoCredentialException("no google account"))
        )
        assertTrue(noAccount is GoogleSignInResult.Error)
        assertTrue((noAccount as GoogleSignInResult.Error).message.contains("No Google account"))

        // Generic GetCredentialException -> Error with server/SDK message
        val unknown = signInWithGoogleInteractive(
            activity,
            FakeCredentialManager(onGetError = GetCredentialUnknownException("Play services unavailable"))
        )
        assertTrue(unknown is GoogleSignInResult.Error)
        assertTrue((unknown as GoogleSignInResult.Error).message.contains("Play services unavailable"))

        // Unexpected credential type -> Error
        val unexpected = signInWithGoogleInteractive(
            activity,
            FakeCredentialManager(onGetResponse = GetCredentialResponse(CustomCredential("other.type", Bundle())))
        )
        assertTrue(unexpected is GoogleSignInResult.Error)
        assertTrue((unexpected as GoogleSignInResult.Error).message.contains("Unexpected credential type"))
    }

    @Test
    fun signInWithGoogleInteractive_rethrowsCoroutineCancellationException() = runTest {
        val cancellingManager = FakeCredentialManager(throwOnGet = CancellationException("aborted"))
        val thrown = runCatching {
            signInWithGoogleInteractive(activity, cancellingManager)
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }

    // =========================================================================
    // 4. authStateFlow & signOutFromGoogle
    // =========================================================================

    @Test
    fun authStateFlowAndSignOutFromGoogle_emitsInitialUserAndRunsBeforeSignOutHook() = runTest {
        assertNull(firebaseAuth.authStateFlow().first())

        val beforeHookRan = CompletableDeferred<Boolean>()
        val externalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            signOutFromGoogle(
                context = appContext,
                scope = externalScope,
                onBeforeSignOut = { beforeHookRan.complete(true) }
            )
            val ran = withContext(Dispatchers.Default) {
                withTimeout(3_000L) { beforeHookRan.await() }
            }
            assertTrue(ran)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(firebaseAuth.currentUser)
        } finally {
            externalScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    // =========================================================================
    // Test Double for androidx.credentials.CredentialManager
    // =========================================================================

    private class FakeCredentialManager(
        private val onGetResponse: GetCredentialResponse? = null,
        private val onGetError: GetCredentialException? = null,
        private val throwOnGet: Throwable? = null
    ) : CredentialManager {

        override fun getCredentialAsync(
            context: Context,
            request: GetCredentialRequest,
            cancellationSignal: android.os.CancellationSignal?,
            executor: Executor,
            callback: CredentialManagerCallback<GetCredentialResponse, GetCredentialException>
        ) {
            throwOnGet?.let { throw it }
            when {
                onGetError != null -> callback.onError(onGetError)
                onGetResponse != null -> callback.onResult(onGetResponse)
                else -> callback.onError(NoCredentialException("unconfigured fake"))
            }
        }

        override fun getCredentialAsync(
            context: Context,
            pendingGetCredentialHandle: PrepareGetCredentialResponse.PendingGetCredentialHandle,
            cancellationSignal: android.os.CancellationSignal?,
            executor: Executor,
            callback: CredentialManagerCallback<GetCredentialResponse, GetCredentialException>
        ) {
            callback.onError(NoCredentialException("unused"))
        }

        override fun prepareGetCredentialAsync(
            request: GetCredentialRequest,
            cancellationSignal: android.os.CancellationSignal?,
            executor: Executor,
            callback: CredentialManagerCallback<PrepareGetCredentialResponse, GetCredentialException>
        ) {
            callback.onError(NoCredentialException("unused"))
        }

        override fun createCredentialAsync(
            context: Context,
            request: CreateCredentialRequest,
            cancellationSignal: android.os.CancellationSignal?,
            executor: Executor,
            callback: CredentialManagerCallback<CreateCredentialResponse, CreateCredentialException>
        ) {
            error("Not used in tests")
        }

        override fun clearCredentialStateAsync(
            request: ClearCredentialStateRequest,
            cancellationSignal: android.os.CancellationSignal?,
            executor: Executor,
            callback: CredentialManagerCallback<Void?, ClearCredentialException>
        ) {
            callback.onResult(null)
        }

        override fun createSettingsPendingIntent(): android.app.PendingIntent {
            error("Not used in tests")
        }
    }
}
