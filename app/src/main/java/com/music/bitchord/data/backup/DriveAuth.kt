package com.music.bitchord.data.backup

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.Firebase
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import com.music.bitchord.R
import com.music.bitchord.auth.FirebaseGoogleAccountInfo
import com.music.bitchord.auth.FirebaseGoogleSignInBridge
import com.music.bitchord.auth.FirebaseGoogleSignInDelegate
import com.music.bitchord.auth.FirebaseGoogleSignInResult
import com.music.bitchord.data.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Firebase Google Sign-In (Jetpack Credential Manager) plus OAuth authorization
 * to keep one hidden folder (`drive.appdata`) in the listener's Google Drive.
 *
 * Authentication happens in two complementary steps:
 * 1. [signInWithGoogle] / [attemptAutoSignIn] authenticates the Google account
 *    via Credential Manager and Firebase Authentication using the project's
 *    `R.string.default_web_client_id` from `google-services.json`.
 * 2. [authorize] requests the scoped `https://www.googleapis.com/auth/drive.appdata`
 *    OAuth access token through Google Play services' authorization client for
 *    that exact account, so scheduled background backups can mint fresh tokens
 *    without UI once granted.
 */
object DriveAuth {

    const val SCOPE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
    const val SCOPE_YOUTUBE = "https://www.googleapis.com/auth/youtube"
    const val SCOPE_YOUTUBE_READONLY = "https://www.googleapis.com/auth/youtube.readonly"
    private const val ACCOUNT_TYPE = "com.google"
    private const val TAG = "Auth"

    data class FirebaseGoogleAccount(
        val uid: String,
        val email: String,
        val displayName: String?,
    )

    sealed interface SignInResult {
        data class Success(val account: FirebaseGoogleAccount) : SignInResult
        data object Cancelled : SignInResult
        data class Error(val message: String, val cause: Throwable? = null) : SignInResult
    }

    sealed interface Outcome {
        data class Granted(val accessToken: String) : Outcome

        /** The sheet has to be shown: only an activity can start [intent]. */
        data class NeedsConsent(val intent: PendingIntent) : Outcome
    }

    /** Whether this device has Google Play services to sign in with at all. */
    fun available(context: Context): Boolean =
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    /**
     * Registers this Firebase + Credential Manager implementation with
     * [FirebaseGoogleSignInBridge] so shared auth screens (`YtMusicLoginScreen`)
     * can invoke Firebase Google Sign-In on phone builds without breaking `:tv`
     * compilation.
     */
    fun registerFirebaseBridge() {
        FirebaseGoogleSignInBridge.delegate = object : FirebaseGoogleSignInDelegate {
            override fun currentAccount(): FirebaseGoogleAccountInfo? =
                currentFirebaseAccount()?.toBridgeInfo()

            override suspend fun attemptAutoSignIn(context: Context): FirebaseGoogleAccountInfo? =
                this@DriveAuth.attemptAutoSignIn(context)?.toBridgeInfo()

            override suspend fun signInWithGoogle(context: Context): FirebaseGoogleSignInResult =
                when (val result = this@DriveAuth.signInWithGoogle(context)) {
                    is SignInResult.Success -> FirebaseGoogleSignInResult.Success(result.account.toBridgeInfo())
                    SignInResult.Cancelled -> FirebaseGoogleSignInResult.Cancelled
                    is SignInResult.Error -> FirebaseGoogleSignInResult.Error(result.message)
                }

            override suspend fun authorizeYouTube(
                context: Context,
                email: String?,
            ): com.music.bitchord.auth.YouTubeOAuthOutcome = runCatching {
                when (val out = this@DriveAuth.authorizeYouTube(context, email)) {
                    is Outcome.Granted -> com.music.bitchord.auth.YouTubeOAuthOutcome.Granted(out.accessToken)
                    is Outcome.NeedsConsent -> com.music.bitchord.auth.YouTubeOAuthOutcome.NeedsConsent(out.intent.intentSender)
                }
            }.getOrElse { e ->
                com.music.bitchord.auth.YouTubeOAuthOutcome.Error(e.localizedMessage ?: "Gagal otorisasi YouTube")
            }

            override fun extractYouTubeTokenFromIntent(context: Context, data: Intent?): String? =
                runCatching { (fromIntent(context, data) as? Outcome.Granted)?.accessToken }.getOrNull()
        }
    }

    private fun FirebaseGoogleAccount.toBridgeInfo(): FirebaseGoogleAccountInfo =
        FirebaseGoogleAccountInfo(uid = uid, email = email, displayName = displayName)

    /** Currently signed-in Firebase Google account, or null if not authenticated. */
    fun currentFirebaseAccount(): FirebaseGoogleAccount? = runCatching {
        val user = Firebase.auth.currentUser ?: return@runCatching null
        val email = user.email?.takeIf { it.isNotBlank() } ?: return@runCatching null
        FirebaseGoogleAccount(
            uid = user.uid,
            email = email,
            displayName = user.displayName?.takeIf { it.isNotBlank() },
        )
    }.getOrNull()

    /**
     * Silent auto-sign-in using [GetGoogleIdOption] for accounts already authorized
     * on this device. Returns null silently if no authorized credential is present
     * so callers can fall back to interactive [signInWithGoogle].
     */
    suspend fun attemptAutoSignIn(context: Context): FirebaseGoogleAccount? {
        currentFirebaseAccount()?.let { return it }
        val activity = context.findActivity() ?: return null
        val clientId = resolveWebClientId(context) ?: return null
        val googleIdOption = GetGoogleIdOption.Builder()
            .setFilterByAuthorizedAccounts(true)
            .setServerClientId(clientId)
            .setAutoSelectEnabled(true)
            .build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(googleIdOption)
            .build()
        return try {
            val cred = CredentialManager.create(context).getCredential(activity, request).credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val idToken = GoogleIdTokenCredential.createFrom(cred.data).idToken
                signInFirebaseWithIdToken(idToken)
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Interactive Google Sign-In via Jetpack Credential Manager's
     * [GetSignInWithGoogleOption] and Firebase Authentication.
     */
    suspend fun signInWithGoogle(context: Context): SignInResult {
        val activity = context.findActivity()
            ?: return SignInResult.Error("Unable to launch Google Sign-In without an Activity context")
        val clientId = resolveWebClientId(context)
            ?: return SignInResult.Error(
                "Google Sign-In configuration missing: default_web_client_id not found (check app/google-services.json)"
            )
        val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(signInOption)
            .build()
        return try {
            val cred = CredentialManager.create(context).getCredential(activity, request).credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val idToken = GoogleIdTokenCredential.createFrom(cred.data).idToken
                val account = signInFirebaseWithIdToken(idToken)
                    ?: return SignInResult.Error("Firebase Authentication did not return a Google account email")
                SignInResult.Success(account)
            } else {
                SignInResult.Error("Unexpected credential type returned by Credential Manager")
            }
        } catch (e: GetCredentialCancellationException) {
            Log.w(TAG, "Google Sign-In flow cancelled or dismissed: ${e.message}", e)
            SignInResult.Cancelled
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Google Sign-In failed", e)
            SignInResult.Error(e.localizedMessage ?: "Google Sign-In failed", e)
        }
    }

    /**
     * Clears Jetpack Credential Manager state and signs out of Firebase Auth
     * inside [NonCancellable] so UI unmounts cannot interrupt teardown.
     */
    suspend fun signOutFirebase(context: Context) {
        withContext(NonCancellable) {
            try {
                CredentialManager.create(context.applicationContext)
                    .clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear credential state: ${e.message}")
            } finally {
                runCatching { Firebase.auth.signOut() }
            }
        }
    }

    /**
     * A `drive.appdata` OAuth token for [account], or the consent sheet that
     * will obtain one.
     *
     * With [account] null the sheet lets the listener pick from every account
     * on the phone; with it set (such as the email authenticated by Firebase),
     * the grant is scoped to that account only so a phone with multiple Google
     * accounts never backs up into the wrong Drive.
     */
    suspend fun authorize(context: Context, account: String?): Outcome {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_APPDATA)))
            .apply { if (account != null) setAccount(Account(account, ACCOUNT_TYPE)) }
            .build()
        val result = Identity.getAuthorizationClient(context).authorize(request).await()
        return result.toOutcome()
    }

    /**
     * Native Google Play Services OAuth for `youtube` (read + subscribe/unsubscribe sync
     * across YouTube and YouTube Music) + `drive.appdata` without opening any WebView
     * or external browser.
     */
    suspend fun authorizeYouTube(context: Context, account: String?): Outcome {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_YOUTUBE), Scope(SCOPE_APPDATA)))
            .apply { if (account != null) setAccount(Account(account, ACCOUNT_TYPE)) }
            .build()
        val result = Identity.getAuthorizationClient(context).authorize(request).await()
        return result.toOutcome()
    }

    /** What the sheet returned, once the listener has been through it. */
    fun fromIntent(context: Context, data: Intent?): Outcome {
        val result = Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        return result.toOutcome()
    }

    /**
     * Drops a token Drive has refused, so the next [authorize] mints another
     * rather than handing the same expired one back from its cache.
     */
    suspend fun clearToken(context: Context, token: String) = withContext(Dispatchers.IO) {
        runCatching { GoogleAuthUtil.clearToken(context, token) }
        Unit
    }

    /**
     * Withdraws the Drive OAuth grant and signs out of Firebase Authentication
     * & Credential Manager. Best effort — with no grant left, still clears
     * Firebase session cleanly.
     */
    suspend fun revoke(context: Context, account: String) = withContext(Dispatchers.IO) {
        runCatching {
            val token = (authorize(context, account) as? Outcome.Granted)?.accessToken
            if (token != null) {
                val request = Request.Builder()
                    .url("https://oauth2.googleapis.com/revoke")
                    .post(FormBody.Builder().add("token", token).build())
                    .build()
                Http.client.newCall(request).execute().close()
                GoogleAuthUtil.clearToken(context, token)
            }
        }
        signOutFirebase(context)
    }

    private suspend fun signInFirebaseWithIdToken(idToken: String): FirebaseGoogleAccount? {
        val credential = GoogleAuthProvider.getCredential(idToken, null)
        val result = Firebase.auth.signInWithCredential(credential).await()
        val user = result.user ?: Firebase.auth.currentUser ?: return null
        val email = user.email?.takeIf { it.isNotBlank() } ?: return null
        return FirebaseGoogleAccount(
            uid = user.uid,
            email = email,
            displayName = user.displayName?.takeIf { it.isNotBlank() },
        )
    }

    private fun resolveWebClientId(context: Context): String? =
        runCatching {
            val id = context.resources.getIdentifier("default_web_client_id", "string", context.packageName)
            if (id != 0) context.getString(id) else null
        }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }

    private tailrec fun Context?.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun AuthorizationResult.toOutcome(): Outcome {
        val pending = pendingIntent
        if (hasResolution() && pending != null) return Outcome.NeedsConsent(pending)
        val token = accessToken ?: error("Google didn't return an access token")
        return Outcome.Granted(token)
    }
}

/** A Play services / Firebase task as a suspend call. */
internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it) }
    addOnCanceledListener { cont.cancel() }
}
