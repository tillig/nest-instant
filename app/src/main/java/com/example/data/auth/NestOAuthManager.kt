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
import com.example.BuildConfig
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.AuthSession
import com.example.data.model.SdmConfigStatus
import com.example.data.remote.GoogleOAuthApiService
import com.example.diagnostics.DiagnosticLog
import com.google.firebase.Firebase
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import retrofit2.HttpException
import java.security.MessageDigest
import java.security.SecureRandom

class NestReauthRequiredException(cause: Throwable) :
    IllegalStateException("Your Google Nest sign-in expired. Reconnect your Google Nest account.", cause)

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

        // openid and email make the token endpoint return a Google ID token, which signs the user
        // into Firebase for push registration without a second Google sign-in.
        const val OAUTH_SCOPES = "$SDM_SCOPE openid email"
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
     * Generates and persists PKCE state, returning the Nest Partner Connections URI
     * ready to be launched from a resumed Activity.
     */
    open suspend fun createPartnerAuthUri(): Result<Uri> = runCatching {
        val config = getConfigStatus()
        require(config.isReadyForOAuth) {
            "This build is missing NEST_SDM_PROJECT_ID or NEST_OAUTH_CLIENT_ID."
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
     * Builds the Partner Connections authorization URI. Partner Connections appends its own
     * `login_hint` when it redirects to `accounts.google.com`, so this must not pass one.
     */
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
            .appendQueryParameter("scope", OAUTH_SCOPES)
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

        val firebaseEmail = tokenResponse.idToken?.let { signInFirebaseWithIdToken(it) }
        val session = AuthSession(
            accessToken = tokenResponse.accessToken,
            refreshToken = tokenResponse.refreshToken.orEmpty(),
            expiresAtEpochMs = System.currentTimeMillis() + (tokenResponse.expiresInSeconds * 1000L),
            accountEmail = firebaseEmail ?: store.getVerifiedAccountEmail(),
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
            val refreshStarted = android.os.SystemClock.elapsedRealtime()
            val (updated, idToken) = refreshSession(current)
            DiagnosticLog.log("Auth", "Access token refreshed in ${android.os.SystemClock.elapsedRealtime() - refreshStarted} ms")
            if (idToken != null && !isFirebaseSignedIn()) {
                signInFirebaseWithIdToken(idToken)
            }
            updated.accessToken
        }
    }

    /**
     * Restores the Firebase session from the stored Nest refresh token. Google returns a fresh ID
     * token on refresh when `openid` was granted, so this needs no user interaction. Sessions
     * created before `openid` was requested get no ID token and need one reconnect.
     */
    open suspend fun ensureFirebaseSignedIn(): Boolean {
        if (isFirebaseSignedIn()) return true
        val idToken = refreshMutex.withLock {
            val current = store.getAuthSession() ?: return false
            try {
                refreshSession(current).second
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Token refresh for Firebase sign-in failed", e)
                null
            }
        } ?: return false
        return signInFirebaseWithIdToken(idToken) != null
    }

    open suspend fun signOutFirebase() {
        runCatching { Firebase.auth.signOut() }
    }

    /**
     * Signs into Firebase with a Google ID token so Firestore rules can authorize this device's
     * push registration. Returns the signed-in email, or null if Firebase rejected the token.
     */
    protected open suspend fun signInFirebaseWithIdToken(idToken: String): String? = try {
        val credential = GoogleAuthProvider.getCredential(idToken, null)
        Firebase.auth.signInWithCredential(credential).await().user?.email
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Firebase sign-in with Nest ID token failed", e)
        null
    }

    protected open fun isFirebaseSignedIn(): Boolean =
        runCatching { Firebase.auth.currentUser != null }.getOrDefault(false)

    /** Refreshes and stores the session. Callers must hold [refreshMutex]. */
    private suspend fun refreshSession(current: AuthSession): Pair<AuthSession, String?> {
        if (current.refreshToken.isBlank()) {
            throw IllegalStateException("Session expired and no refresh token available. Please reconnect.")
        }

        val config = getConfigStatus()
        val refreshed = try {
            oAuthApi.refreshAccessToken(
                clientId = config.clientId,
                clientSecret = null,
                refreshToken = current.refreshToken,
            )
        } catch (e: HttpException) {
            // invalid_grant means the refresh token is dead: revoked, or past the 7 days Google
            // allows apps in Testing. Retrying cannot help, so drop the session and ask for sign-in.
            val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull().orEmpty()
            if (e.code() != 400 || !body.contains("invalid_grant")) throw e
            DiagnosticLog.log("Auth", "Refresh token expired or revoked; reconnect required")
            store.clearAuthSession()
            throw NestReauthRequiredException(e)
        }

        val updated = AuthSession(
            accessToken = refreshed.accessToken,
            refreshToken = refreshed.refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
            expiresAtEpochMs = System.currentTimeMillis() + (refreshed.expiresInSeconds * 1000L),
            accountEmail = current.accountEmail,
        )
        store.saveAuthSession(updated)
        return updated to refreshed.idToken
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
