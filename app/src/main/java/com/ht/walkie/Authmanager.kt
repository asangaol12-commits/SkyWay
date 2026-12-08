package com.ht.walkie

import android.content.Context
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

class AuthManager(private val context: Context) {

    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
    private val credentialManager = CredentialManager.create(context)

    val currentUser: FirebaseUser?
        get() = auth.currentUser

    val photoUrl: String
        get() = currentUser?.photoUrl?.toString().orEmpty()

    suspend fun signInWithGoogle(activityContext: Context): Result<FirebaseUser> {
        return try {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(BuildConfig.WEB_CLIENT_ID)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val result = credentialManager.getCredential(activityContext, request)
            handleSignInResult(result.credential)
        } catch (e: GetCredentialException) {
            Log.e(TAG, "GetCredentialException: ${e.type} - ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            Result.failure(e)
        } catch (e: GoogleIdTokenParsingException) {
            Log.e(TAG, "GoogleIdTokenParsingException: ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            Result.failure(e)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Unexpected sign-in error: ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            Result.failure(e)
        }
    }

    private suspend fun handleSignInResult(
        credential: androidx.credentials.Credential
    ): Result<FirebaseUser> {
        if (credential !is CustomCredential ||
            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) {
            return Result.failure(IllegalStateException(AppStrings.ERROR_CREDENTIAL_TYPE_UNKNOWN))
        }

        val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
        val firebaseCredential = GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)

        val authResult = auth.signInWithCredential(firebaseCredential).await()
        val user = authResult.user
            ?: return Result.failure(IllegalStateException(AppStrings.ERROR_FIREBASE_USER_NULL))

        return Result.success(user)
    }

    fun signOut() {
        auth.signOut()
    }

    suspend fun getIdToken(forceRefresh: Boolean = false): String? {
        return try {
            auth.currentUser?.getIdToken(forceRefresh)?.await()?.token
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getIdToken failed (offline or network error): ${e.message}")
            null
        }
    }

    suspend fun signInAnonymously(): Result<FirebaseUser> {
        return try {
            val authResult = auth.signInAnonymously().await()
            val user = authResult.user
                ?: return Result.failure(IllegalStateException(AppStrings.ERROR_FIREBASE_USER_NULL))
            Result.success(user)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Anonymous sign-in error: ${e.message}", e)
            FirebaseCrashlytics.getInstance().recordException(e)
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "AuthManager"
    }
}
