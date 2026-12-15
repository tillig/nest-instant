package com.example.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.AppPreferences
import com.example.data.model.AuthSession
import com.example.data.security.KeystoreCrypto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.nestInstantDataStore by preferencesDataStore(name = "nestinstant_prefs")

open class TokenAndPrefsStore(
    private val context: Context,
) {

    private object Keys {
        val ENC_ACCESS_TOKEN = stringPreferencesKey("enc_access_token")
        val ENC_REFRESH_TOKEN = stringPreferencesKey("enc_refresh_token")
        val TOKEN_EXPIRES_AT = longPreferencesKey("token_expires_at")
        val ENC_ACCOUNT_EMAIL = stringPreferencesKey("enc_account_email")
        val ENC_ACCOUNT_NAME = stringPreferencesKey("enc_account_name")
        val PKCE_VERIFIER = stringPreferencesKey("pkce_verifier")
        val OAUTH_STATE = stringPreferencesKey("oauth_state")

        val PREFER_WEBRTC = booleanPreferencesKey("prefer_webrtc")
        val MUTE_ON_START = booleanPreferencesKey("mute_on_start")
        val RTSP_BUFFER_MS = intPreferencesKey("rtsp_buffer_ms")
        val PINNED_CAMERA_ID = stringPreferencesKey("pinned_camera_id")
        val SHOW_STREAMING_DIAGNOSTICS = booleanPreferencesKey("show_streaming_diagnostics")
        val NOTIFICATION_PROMPT_SHOWN = booleanPreferencesKey("notification_prompt_shown")
        val DOORBELL_ALERTS_ENABLED = booleanPreferencesKey("doorbell_alerts_enabled")
        val FCM_TOKEN = stringPreferencesKey("fcm_token")
        val DEVICE_INSTALL_ID = stringPreferencesKey("device_install_id")
    }

    open val preferencesFlow: Flow<AppPreferences> = context.nestInstantDataStore.data.map { prefs ->
        AppPreferences(
            preferWebRtc = prefs[Keys.PREFER_WEBRTC] ?: true,
            muteOnStart = prefs[Keys.MUTE_ON_START] ?: true,
            rtspBufferMs = prefs[Keys.RTSP_BUFFER_MS] ?: 150,
            pinnedCameraId = prefs[Keys.PINNED_CAMERA_ID]?.takeIf { it.isNotBlank() },
            showStreamingDiagnostics = prefs[Keys.SHOW_STREAMING_DIAGNOSTICS] ?: false,
            notificationPromptShown = prefs[Keys.NOTIFICATION_PROMPT_SHOWN] ?: false,
            doorbellAlertsEnabled = prefs[Keys.DOORBELL_ALERTS_ENABLED] ?: true,
        )
    }

    open val authSessionFlow: Flow<AuthSession?> = context.nestInstantDataStore.data.map { prefs ->
        val encAccess = prefs[Keys.ENC_ACCESS_TOKEN].orEmpty()
        val encRefresh = prefs[Keys.ENC_REFRESH_TOKEN].orEmpty()
        val expiresAt = prefs[Keys.TOKEN_EXPIRES_AT] ?: 0L
        val encEmail = prefs[Keys.ENC_ACCOUNT_EMAIL].orEmpty()
        if (encAccess.isBlank() && encRefresh.isBlank()) {
            null
        } else {
            val access = KeystoreCrypto.decrypt(encAccess)
            val refresh = KeystoreCrypto.decrypt(encRefresh)
            val email = KeystoreCrypto.decrypt(encEmail).takeIf { it.isNotBlank() }
            if (access.isBlank() && refresh.isBlank()) null
            else AuthSession(
                accessToken = access,
                refreshToken = refresh,
                expiresAtEpochMs = expiresAt,
                accountEmail = email,
            )
        }
    }

    open val verifiedAccountEmailFlow: Flow<String?> = context.nestInstantDataStore.data.map { prefs ->
        KeystoreCrypto.decrypt(prefs[Keys.ENC_ACCOUNT_EMAIL].orEmpty()).takeIf { it.isNotBlank() }
    }

    open suspend fun getAuthSession(): AuthSession? = authSessionFlow.first()

    suspend fun getVerifiedAccountEmail(): String? = verifiedAccountEmailFlow.first()

    suspend fun saveVerifiedAccount(email: String, displayName: String?) {
        context.nestInstantDataStore.edit { prefs ->
            prefs[Keys.ENC_ACCOUNT_EMAIL] = KeystoreCrypto.encrypt(email)
            if (!displayName.isNullOrBlank()) {
                prefs[Keys.ENC_ACCOUNT_NAME] = KeystoreCrypto.encrypt(displayName)
            }
        }
    }

    open suspend fun saveAuthSession(session: AuthSession) {
        context.nestInstantDataStore.edit { prefs ->
            prefs[Keys.ENC_ACCESS_TOKEN] = KeystoreCrypto.encrypt(session.accessToken)
            if (session.refreshToken.isNotBlank()) {
                prefs[Keys.ENC_REFRESH_TOKEN] = KeystoreCrypto.encrypt(session.refreshToken)
            }
            if (!session.accountEmail.isNullOrBlank()) {
                prefs[Keys.ENC_ACCOUNT_EMAIL] = KeystoreCrypto.encrypt(session.accountEmail)
            }
            prefs[Keys.TOKEN_EXPIRES_AT] = session.expiresAtEpochMs
        }
    }

    open suspend fun clearAuthSession() {
        context.nestInstantDataStore.edit { prefs ->
            prefs.remove(Keys.ENC_ACCESS_TOKEN)
            prefs.remove(Keys.ENC_REFRESH_TOKEN)
            prefs.remove(Keys.TOKEN_EXPIRES_AT)
            prefs.remove(Keys.ENC_ACCOUNT_EMAIL)
            prefs.remove(Keys.ENC_ACCOUNT_NAME)
            prefs.remove(Keys.PKCE_VERIFIER)
            prefs.remove(Keys.OAUTH_STATE)
        }
    }

    open suspend fun savePendingPkce(verifier: String, state: String) {
        context.nestInstantDataStore.edit { prefs ->
            prefs[Keys.PKCE_VERIFIER] = KeystoreCrypto.encrypt(verifier)
            prefs[Keys.OAUTH_STATE] = state
        }
    }

    open suspend fun consumePendingPkce(): Pair<String, String>? {
        val prefs = context.nestInstantDataStore.data.first()
        val verifier = KeystoreCrypto.decrypt(prefs[Keys.PKCE_VERIFIER].orEmpty())
        val state = prefs[Keys.OAUTH_STATE].orEmpty()
        context.nestInstantDataStore.edit {
            it.remove(Keys.PKCE_VERIFIER)
            it.remove(Keys.OAUTH_STATE)
        }
        return if (verifier.isNotBlank() && state.isNotBlank()) verifier to state else null
    }

    suspend fun updatePreferWebRtc(enabled: Boolean) {
        context.nestInstantDataStore.edit { it[Keys.PREFER_WEBRTC] = enabled }
    }

    suspend fun updateMuteOnStart(enabled: Boolean) {
        context.nestInstantDataStore.edit { it[Keys.MUTE_ON_START] = enabled }
    }

    suspend fun updateRtspBufferMs(bufferMs: Int) {
        context.nestInstantDataStore.edit { it[Keys.RTSP_BUFFER_MS] = bufferMs }
    }

    suspend fun setPinnedCameraId(cameraId: String?) {
        context.nestInstantDataStore.edit {
            if (cameraId == null) it.remove(Keys.PINNED_CAMERA_ID)
            else it[Keys.PINNED_CAMERA_ID] = cameraId
        }
    }

    suspend fun updateShowStreamingDiagnostics(enabled: Boolean) {
        context.nestInstantDataStore.edit { it[Keys.SHOW_STREAMING_DIAGNOSTICS] = enabled }
    }

    suspend fun markNotificationPromptShown() {
        context.nestInstantDataStore.edit { it[Keys.NOTIFICATION_PROMPT_SHOWN] = true }
    }

    suspend fun updateDoorbellAlertsEnabled(enabled: Boolean) {
        context.nestInstantDataStore.edit { it[Keys.DOORBELL_ALERTS_ENABLED] = enabled }
    }

    suspend fun saveFcmToken(token: String) {
        val cleaned = token.trim()
        if (cleaned.isNotBlank()) {
            context.nestInstantDataStore.edit { it[Keys.FCM_TOKEN] = cleaned }
        }
    }

    suspend fun getSavedFcmToken(): String? {
        return context.nestInstantDataStore.data.first()[Keys.FCM_TOKEN]?.takeIf { it.isNotBlank() }
    }

    suspend fun getOrCreateDeviceInstallId(): String {
        val existing = context.nestInstantDataStore.data.first()[Keys.DEVICE_INSTALL_ID]
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString().replace("-", "")
        context.nestInstantDataStore.edit { it[Keys.DEVICE_INSTALL_ID] = generated }
        return generated
    }
}
