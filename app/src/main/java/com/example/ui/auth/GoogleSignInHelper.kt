package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

sealed interface GoogleSignInResult {
    data class Success(val user: FirebaseUser) : GoogleSignInResult
    data object Cancelled : GoogleSignInResult
    data class Error(val message: String) : GoogleSignInResult
}

fun FirebaseAuth.authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
    val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
        trySend(firebaseAuth.currentUser)
    }
    addAuthStateListener(listener)
    trySend(currentUser)
    awaitClose { removeAuthStateListener(listener) }
}

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Silent auto sign-in for returning Google users via GetGoogleIdOption.
 * Kept in its own single-option GetCredentialRequest (never combined with GetSignInWithGoogleOption).
 */
suspend fun attemptSilentGoogleSignIn(
    context: Context,
    credentialManager: CredentialManager
): GoogleSignInResult {
    val activity = context.findActivity() ?: return GoogleSignInResult.Cancelled
    return try {
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(true)
            .setServerClientId(context.getString(R.string.default_web_client_id))
            .setAutoSelectEnabled(true)
            .build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()

        val result = credentialManager.getCredential(activity, request)
        val credential = result.credential
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val idToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
            val authResult = Firebase.auth.signInWithCredential(
                GoogleAuthProvider.getCredential(idToken, null)
            ).await()
            val user = authResult.user
            if (user != null) {
                GoogleSignInResult.Success(user)
            } else {
                GoogleSignInResult.Cancelled
            }
        } else {
            GoogleSignInResult.Cancelled
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: NoCredentialException) {
        Log.d("Auth", "No returning Google credential available for auto sign-in", e)
        GoogleSignInResult.Cancelled
    } catch (e: GetCredentialCancellationException) {
        Log.w("Auth", "Silent Google sign-in cancelled", e)
        GoogleSignInResult.Cancelled
    } catch (e: GetCredentialException) {
        Log.w("Auth", "Silent Google sign-in skipped: ${e.message}", e)
        GoogleSignInResult.Cancelled
    } catch (e: Exception) {
        Log.w("Auth", "Silent Google sign-in failed: ${e.message}", e)
        GoogleSignInResult.Cancelled
    }
}

/**
 * Interactive "Sign in with Google" button flow using GetSignInWithGoogleOption.
 * Kept in its own single-option GetCredentialRequest.
 */
suspend fun signInWithGoogleInteractive(
    context: Context,
    credentialManager: CredentialManager
): GoogleSignInResult {
    val activity = context.findActivity()
        ?: return GoogleSignInResult.Error("Unable to open Google Sign-In dialog from current context.")
    return try {
        val signInWithGoogleOption = GetSignInWithGoogleOption.Builder(
            serverClientId = context.getString(R.string.default_web_client_id)
        ).build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInWithGoogleOption)
            .build()

        val result = credentialManager.getCredential(activity, request)
        val credential = result.credential
        if (credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            val idToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
            val authResult = Firebase.auth.signInWithCredential(
                GoogleAuthProvider.getCredential(idToken, null)
            ).await()
            val user = authResult.user
            if (user != null) {
                GoogleSignInResult.Success(user)
            } else {
                GoogleSignInResult.Error("Firebase Authentication did not return a user session.")
            }
        } else {
            GoogleSignInResult.Error("Unexpected credential type returned by Google Sign-In.")
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: GetCredentialCancellationException) {
        Log.w("Auth", "Google Sign-In cancelled by user", e)
        GoogleSignInResult.Cancelled
    } catch (e: NoCredentialException) {
        Log.w("Auth", "No Google account found on device", e)
        GoogleSignInResult.Error("No Google account found on this device. Add a Google account in device settings and try again.")
    } catch (e: GetCredentialException) {
        Log.e("Auth", "Google Sign-In credential error: ${e.message}", e)
        GoogleSignInResult.Error(e.errorMessage?.toString() ?: e.message ?: "Google Sign-In failed. Please try again.")
    } catch (e: Exception) {
        Log.e("Auth", "Firebase Google Sign-In failed: ${e.message}", e)
        GoogleSignInResult.Error(e.message ?: "Sign-in failed. Check your connection and try again.")
    }
}

/**
 * Signs out of Firebase Auth and clears Credential Manager state inside NonCancellable
 * so auth transitions tearing down the composable tree never abort sign-out mid-flight.
 */
fun signOutFromGoogle(
    context: Context,
    scope: CoroutineScope,
    onBeforeSignOut: suspend () -> Unit = {}
) {
    val appContext = context.applicationContext
    val credentialManager = CredentialManager.create(appContext)
    scope.launch {
        withContext(NonCancellable) {
            runCatching { onBeforeSignOut() }
            runCatching {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            }.onFailure { err ->
                Log.w("Auth", "Failed to clear credential manager state on sign-out", err)
            }
            Firebase.auth.signOut()
        }
    }
}
