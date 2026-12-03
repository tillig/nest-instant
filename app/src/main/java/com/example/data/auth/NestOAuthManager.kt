package com.example.data.auth

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsCallback
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.BuildConfig
import com.example.R
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.AuthSession
import com.example.data.model.SdmConfigStatus
import com.example.data.model.VerifiedGoogleAccount
import com.example.data.remote.GoogleOAuthApiService
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.Firebase
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.OAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom

sealed interface CredentialCheckResult {
    data class Verified(
        val account: VerifiedGoogleAccount,
        val firebaseAuthError: String? = null,
    ) : CredentialCheckResult
    data object Cancelled : CredentialCheckResult
    data class Unavailable(val reason: String) : CredentialCheckResult
}

open class NestOAuthManager(
    private val store: TokenAndPrefsStore,
    private val oAuthApi: GoogleOAuthApiService,
) {
    private val refreshMutex = Mutex()
    private var customTabsClient: CustomTabsClient? = null
    private var customTabsSession: CustomTabsSession? = null
    private var serviceConnection: CustomTabsServiceConnection? = null

    companion object {
        private const val TAG = "NestOAuthManager"
        const val REDIRECT_URI = "com.aistudio.nestinstant.xrtkqz:/oauth2redirect"
        const val SDM_SCOPE = "https://www.googleapis.com/auth/sdm.service"
    }

    open fun getConfigStatus(): SdmConfigStatus {
        return SdmConfigStatus(
            projectId = BuildConfig.NEST_SDM_PROJECT_ID.trim(),
            clientId = BuildConfig.NEST_OAUTH_CLIENT_ID.trim(),
            hasClientSecret = false,
        )
    }

    fun warmupBrowser(context: Context) {
        if (customTabsClient != null || serviceConnection != null) return
        val packageName = CustomTabsClient.getPackageName(context, null) ?: return
        val connection = object : CustomTabsServiceConnection() {
            override fun onCustomTabsServiceConnected(name: ComponentName, client: CustomTabsClient) {
                customTabsClient = client
                runCatching {
                    client.warmup(0L)
                    customTabsSession = client.newSession(CustomTabsCallback())
                    val config = getConfigStatus()
                    if (config.isReadyForOAuth) {
                        val hintUri = Uri.parse("https://nestservices.google.com/partnerconnections/${config.projectId}/auth")
                        customTabsSession?.mayLaunchUrl(hintUri, null, null)
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                customTabsClient = null
                customTabsSession = null
            }
        }
        serviceConnection = connection
        runCatching {
            CustomTabsClient.bindCustomTabsService(context.applicationContext, packageName, connection)
        }.onFailure {
            serviceConnection = null
        }
    }

    fun unbindBrowser(context: Context) {
        serviceConnection?.let { conn ->
            runCatching { context.applicationContext.unbindService(conn) }
        }
        serviceConnection = null
        customTabsClient = null
        customTabsSession = null
    }

    /**
     * Identifies the user's Google account via Jetpack Credential Manager using Firebase's
     * auto-generated Web Client ID (`R.string.default_web_client_id`) and signs into
     * Firebase Authentication with that Google ID token so Firestore security rules
     * authenticate push token registration cleanly.
     */
    open suspend fun identifyAndSignInGoogleAccount(
        activityContext: Context,
        silentOnly: Boolean,
    ): CredentialCheckResult {
        val webClientId = runCatching {
            activityContext.getString(R.string.default_web_client_id).trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return CredentialCheckResult.Unavailable(
                "Firebase default_web_client_id is missing from google-services.json. " +
                    "Enable Google Sign-In in Firebase Console, re-run setup-gcp.ps1, and rebuild."
            )

        val nestClientId = getConfigStatus().clientId
        val mismatchReason = checkProjectMismatch(webClientId = webClientId, nestClientId = nestClientId)
        if (mismatchReason != null) {
            return CredentialCheckResult.Unavailable(mismatchReason)
        }

        val credentialManager = CredentialManager.create(activityContext)
        val nonce = generateRandomState()

        val request = if (silentOnly) {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(webClientId)
                .setAutoSelectEnabled(true)
                .setNonce(nonce)
                .build()
            GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()
        } else {
            val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = webClientId)
                .setNonce(nonce)
                .build()
            GetCredentialRequest.Builder()
                .addCredentialOption(signInOption)
                .build()
        }

        return try {
            val result = credentialManager.getCredential(
                context = activityContext,
                request = request,
            )
            val credential = result.credential
            if (credential is CustomCredential && credential.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val googleIdCred = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCred = GoogleAuthProvider.getCredential(googleIdCred.idToken, null)
                var firebaseAuthError: String? = null
                runCatching {
                    Firebase.auth.signInWithCredential(firebaseCred).await()
                }.onFailure { err ->
                    Log.w(TAG, "Firebase signInWithCredential failed", err)
                    firebaseAuthError = err.localizedMessage
                        ?: err.message
                        ?: "Firebase Authentication sign-in failed."
                }

                val verified = VerifiedGoogleAccount(
                    email = googleIdCred.id,
                    displayName = googleIdCred.displayName,
                    idToken = googleIdCred.idToken,
                )
                store.saveVerifiedAccount(email = verified.email, displayName = verified.displayName)
                CredentialCheckResult.Verified(
                    account = verified,
                    firebaseAuthError = firebaseAuthError,
                )
            } else {
                CredentialCheckResult.Unavailable("Unexpected credential type returned.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GoogleIdTokenParsingException) {
            Log.w(TAG, "Invalid Google ID token response", e)
            CredentialCheckResult.Unavailable(e.localizedMessage ?: "Invalid Google ID token response.")
        } catch (e: GetCredentialCancellationException) {
            Log.w(TAG, "Credential Manager sign-in cancelled or dismissed: ${e.message}", e)
            CredentialCheckResult.Cancelled
        } catch (e: NoCredentialException) {
            Log.i(TAG, "No saved Google credentials found for silent/interactive check: ${e.message}")
            if (!silentOnly && activityContext is Activity) {
                signInWithFirebaseGoogleWebProvider(activityContext)
            } else {
                CredentialCheckResult.Unavailable(e.localizedMessage ?: "No Google account available in Credential Manager.")
            }
        } catch (e: GetCredentialException) {
            Log.w(TAG, "Credential Manager unavailable: ${e.message}", e)
            val rawMessage = e.localizedMessage ?: e.message ?: "Credential Manager unavailable."
            if (!silentOnly && activityContext is Activity) {
                signInWithFirebaseGoogleWebProvider(
                    activity = activityContext,
                    priorError = formatDeveloperErrorHint(rawMessage, webClientId),
                )
            } else {
                CredentialCheckResult.Unavailable(formatDeveloperErrorHint(rawMessage, webClientId))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected error during Credential Manager lookup", e)
            CredentialCheckResult.Unavailable(e.localizedMessage ?: "Credential lookup failed.")
        }
    }

    internal fun checkProjectMismatch(webClientId: String, nestClientId: String): String? {
        val webProjectNum = webClientId.substringBefore('-', "").trim()
        val nestProjectNum = nestClientId.substringBefore('-', "").trim()
        val bothNumeric = webProjectNum.all { it.isDigit() } && webProjectNum.isNotEmpty() &&
            nestProjectNum.all { it.isDigit() } && nestProjectNum.isNotEmpty()
        if (bothNumeric && webProjectNum != nestProjectNum) {
            return "Build config mismatch: APK google-services.json is from GCP project #$webProjectNum, " +
                "but NEST_OAUTH_CLIENT_ID is from #$nestProjectNum. Run setup-gcp.ps1 & setup-github-secrets.ps1 and rebuild."
        }
        return null
    }

    private fun formatDeveloperErrorHint(rawMessage: String, webClientId: String): String {
        val isDevError = rawMessage.contains("28444") ||
            rawMessage.contains("Developer console", ignoreCase = true)
        if (!isDevError) return rawMessage
        val projNum = webClientId.substringBefore('-', "unknown")
        return "$rawMessage (APK default_web_client_id project=#$projNum, pkg=${BuildConfig.APPLICATION_ID}). " +
            "Verify google-services.json matches your signing keystore SHA-1 and Firebase GCP project."
    }

    private suspend fun signInWithFirebaseGoogleWebProvider(
        activity: Activity,
        priorError: String? = null,
    ): CredentialCheckResult {
        return try {
            val provider = OAuthProvider.newBuilder("google.com").build()
            val pending = Firebase.auth.pendingAuthResult
            val authResult = if (pending != null) {
                pending.await()
            } else {
                Firebase.auth.startActivityForSignInWithProvider(activity, provider).await()
            }
            val email = authResult.user?.email
                ?: authResult.additionalUserInfo?.profile?.get("email") as? String
                ?: ""
            val displayName = authResult.user?.displayName
            if (email.isBlank()) {
                CredentialCheckResult.Unavailable(
                    priorError ?: "Google Sign-In completed without an email address."
                )
            } else {
                store.saveVerifiedAccount(email = email, displayName = displayName)
                CredentialCheckResult.Verified(
                    account = VerifiedGoogleAccount(
                        email = email,
                        displayName = displayName,
                        idToken = "",
                    ),
                    firebaseAuthError = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Firebase Google Web OAuth fallback failed", e)
            val fallbackMsg = e.localizedMessage ?: e.message ?: "Google Sign-In failed."
            if (fallbackMsg.contains("canceled", ignoreCase = true) ||
                fallbackMsg.contains("cancelled", ignoreCase = true)
            ) {
                CredentialCheckResult.Cancelled
            } else {
                val combined = if (priorError != null) "$priorError | Web fallback: $fallbackMsg" else fallbackMsg
                CredentialCheckResult.Unavailable(combined)
            }
        }
    }

    open suspend fun resumePendingFirebaseGoogleSignIn(): CredentialCheckResult? {
        val pending = Firebase.auth.pendingAuthResult ?: return null
        return try {
            val authResult = pending.await()
            val email = authResult.user?.email
                ?: authResult.additionalUserInfo?.profile?.get("email") as? String
                ?: ""
            val displayName = authResult.user?.displayName
            if (email.isBlank()) {
                null
            } else {
                store.saveVerifiedAccount(email = email, displayName = displayName)
                CredentialCheckResult.Verified(
                    account = VerifiedGoogleAccount(
                        email = email,
                        displayName = displayName,
                        idToken = "",
                    ),
                    firebaseAuthError = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed recovering pending Firebase Google sign-in", e)
            null
        }
    }

    /**
     * Generates and persists PKCE state, returning the Nest Partner Connections URI
     * ready to be launched from a resumed Activity.
     */
    open suspend fun createPartnerAuthUri(): Result<Uri> = runCatching {
        val config = getConfigStatus()
        require(config.isReadyForOAuth) {
            "Configure NEST_SDM_PROJECT_ID and NEST_OAUTH_CLIENT_ID in AI Studio Secrets first."
        }

        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        val state = generateRandomState()
        store.savePendingPkce(verifier = verifier, state = state)

        buildPartnerConnectionUri(
            projectId = config.projectId,
            clientId = config.clientId,
            codeChallenge = challenge,
            state = state,
        )
    }

    /**
     * Opens the Partner Connections URI in Chrome Custom Tabs from a live, resumed Activity.
     */
    fun openPartnerAuthBrowser(context: Context, authUri: Uri): Result<Unit> = runCatching {
        val customTabsIntent = CustomTabsIntent.Builder(customTabsSession)
            .setDefaultColorSchemeParams(
                CustomTabColorSchemeParams.Builder()
                    .setToolbarColor(0xFF0B0E14.toInt())
                    .build()
            )
            .setShowTitle(true)
            .setUrlBarHidingEnabled(true)
            .build()

        try {
            customTabsIntent.launchUrl(context, authUri)
        } catch (_: Exception) {
            val fallbackIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(fallbackIntent)
        }
    }

    /**
     * Launches Nest Partner Connections OAuth2 Authorization Code + PKCE flow in
     * Chrome Custom Tabs. Note: Partner Connections Manager appends its own `login_hint`
     * when redirecting to `accounts.google.com`, so we must not pass `login_hint` here.
     */
    suspend fun launchNestPartnerAuth(
        context: Context,
    ): Result<Unit> {
        val uri = createPartnerAuthUri().getOrElse { return Result.failure(it) }
        return openPartnerAuthBrowser(context, uri)
    }

    internal fun buildPartnerConnectionUri(
        projectId: String,
        clientId: String,
        codeChallenge: String,
        state: String,
    ): Uri {
        return Uri.Builder()
            .scheme("https")
            .authority("nestservices.google.com")
            .path("partnerconnections/$projectId/auth")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SDM_SCOPE)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()
    }

    suspend fun handleOAuthCallback(uri: Uri): Result<AuthSession> = runCatching {
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            val desc = uri.getQueryParameter("error_description") ?: error
            throw IllegalStateException("Google Nest authorization declined: $desc")
        }

        val code = uri.getQueryParameter("code")
            ?: throw IllegalStateException("Authorization code missing from redirect.")
        val returnedState = uri.getQueryParameter("state")
            ?: throw IllegalStateException("OAuth state missing from redirect.")

        val pending = store.consumePendingPkce()
            ?: throw IllegalStateException("No active authorization request found. Please retry.")
        val (verifier, expectedState) = pending
        require(returnedState == expectedState) {
            "OAuth state mismatch. Please retry sign-in."
        }

        val config = getConfigStatus()
        val tokenResponse = oAuthApi.exchangeAuthorizationCode(
            clientId = config.clientId,
            clientSecret = null,
            code = code,
            codeVerifier = verifier,
            redirectUri = REDIRECT_URI,
        )

        val verifiedEmail = store.getVerifiedAccountEmail()
        val session = AuthSession(
            accessToken = tokenResponse.accessToken,
            refreshToken = tokenResponse.refreshToken.orEmpty(),
            expiresAtEpochMs = System.currentTimeMillis() + (tokenResponse.expiresInSeconds * 1000L),
            accountEmail = verifiedEmail,
        )
        store.saveAuthSession(session)
        session
    }

    open suspend fun getValidAccessToken(): Result<String> = refreshMutex.withLock {
        runCatching {
            val current = store.getAuthSession()
                ?: throw IllegalStateException("Not signed in to Google Nest.")

            if (current.isAccessTokenFresh()) {
                return@runCatching current.accessToken
            }

            if (current.refreshToken.isBlank()) {
                throw IllegalStateException("Session expired and no refresh token available. Please reconnect.")
            }

            val config = getConfigStatus()
            val refreshed = oAuthApi.refreshAccessToken(
                clientId = config.clientId,
                clientSecret = null,
                refreshToken = current.refreshToken,
            )

            val updated = AuthSession(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
                expiresAtEpochMs = System.currentTimeMillis() + (refreshed.expiresInSeconds * 1000L),
                accountEmail = current.accountEmail,
            )
            store.saveAuthSession(updated)
            updated.accessToken
        }
    }

    open suspend fun clearCredentialState(context: Context) {
        withContext(NonCancellable) {
            try {
                kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                    CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear Credential Manager state: ${e.message}")
            } finally {
                runCatching { Firebase.auth.signOut() }
            }
        }
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(48)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateRandomState(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
