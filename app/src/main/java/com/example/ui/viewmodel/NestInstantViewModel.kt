package com.example.ui.viewmodel

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import com.example.NestInstantApp
import com.example.data.auth.CredentialCheckResult
import com.example.data.auth.NestOAuthManager
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.AppPreferences
import com.example.data.model.NestCamera
import com.example.data.model.SdmConfigStatus
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.data.repository.NestCameraRepository
import com.example.streaming.RtspPlayerManager
import com.example.streaming.WebRtcEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AuthStatus {
    CHECKING,
    SIGNED_OUT,
    EXCHANGING_CODE,
    SIGNED_IN,
}

data class NestInstantUiState(
    val authStatus: AuthStatus = AuthStatus.CHECKING,
    val configStatus: SdmConfigStatus,
    val cameras: List<NestCamera> = emptyList(),
    val isRefreshingDevices: Boolean = false,
    val deviceSyncError: String? = null,
    val streamState: StreamState = StreamState.Idle,
    val preferences: AppPreferences = AppPreferences(),
    val authError: String? = null,
    val isCheckingCredential: Boolean = false,
    val verifiedAccountEmail: String? = null,
    val tokenExpiresAtEpochMs: Long? = null,
    val instantDoorbellPendingCameraId: String? = null,
)

class NestInstantViewModel(
    private val oAuthManager: NestOAuthManager,
    private val cameraRepository: NestCameraRepository,
    private val prefsStore: TokenAndPrefsStore,
    val webRtcEngine: WebRtcEngine,
    val rtspPlayerManager: RtspPlayerManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        NestInstantUiState(configStatus = oAuthManager.getConfigStatus())
    )
    val uiState: StateFlow<NestInstantUiState> = _uiState.asStateFlow()

    private val _activeExoPlayer = MutableStateFlow<ExoPlayer?>(null)
    val activeExoPlayer: StateFlow<ExoPlayer?> = _activeExoPlayer.asStateFlow()

    private var streamJob: Job? = null
    private var extendJob: Job? = null
    private var autoConnectAttempted = false

    init {
        observeAuthAndPreferences()
        observeCachedCameras()
    }

    private fun observeAuthAndPreferences() {
        viewModelScope.launch {
            prefsStore.authSessionFlow.collect { session ->
                val wasSignedIn = _uiState.value.authStatus == AuthStatus.SIGNED_IN
                if (session == null) {
                    autoConnectAttempted = false
                    _uiState.update {
                        it.copy(
                            authStatus = if (it.authStatus == AuthStatus.EXCHANGING_CODE) {
                                AuthStatus.EXCHANGING_CODE
                            } else {
                                AuthStatus.SIGNED_OUT
                            },
                            tokenExpiresAtEpochMs = null,
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            authStatus = AuthStatus.SIGNED_IN,
                            authError = null,
                            verifiedAccountEmail = session.accountEmail ?: it.verifiedAccountEmail,
                            tokenExpiresAtEpochMs = session.expiresAtEpochMs,
                        )
                    }
                    if (!wasSignedIn) {
                        refreshCameras(silent = false)
                    }
                }
            }
        }

        viewModelScope.launch {
            prefsStore.verifiedAccountEmailFlow.collect { email ->
                _uiState.update { it.copy(verifiedAccountEmail = email) }
            }
        }

        viewModelScope.launch {
            prefsStore.preferencesFlow.collect { prefs ->
                _uiState.update { it.copy(preferences = prefs) }
            }
        }
    }

    private fun observeCachedCameras() {
        viewModelScope.launch {
            cameraRepository.observeCameras().collect { cameras ->
                _uiState.update { it.copy(cameras = cameras) }
                val state = _uiState.value
                if (state.authStatus == AuthStatus.SIGNED_IN &&
                    cameras.isNotEmpty() &&
                    !autoConnectAttempted &&
                    state.preferences.autoConnectPrimary &&
                    state.streamState is StreamState.Idle
                ) {
                    val primaryOnline = cameras.firstOrNull { !it.isOffline }
                    if (primaryOnline != null) {
                        autoConnectAttempted = true
                        startStream(primaryOnline)
                    }
                }
            }
        }
    }

    fun warmupBrowser(context: Context) {
        oAuthManager.warmupBrowser(context)
    }

    fun unbindBrowser(context: Context) {
        oAuthManager.unbindBrowser(context)
    }

    fun attemptSilentCredentialCheck(activityContext: Context) {
        val state = _uiState.value
        if (state.authStatus != AuthStatus.SIGNED_OUT ||
            !state.configStatus.isReadyForOAuth ||
            state.verifiedAccountEmail != null
        ) {
            return
        }
        viewModelScope.launch {
            val result = oAuthManager.identifyGoogleAccount(activityContext, silentOnly = true)
            if (result is CredentialCheckResult.Verified) {
                _uiState.update { it.copy(verifiedAccountEmail = result.account.email) }
            }
        }
    }

    fun launchNestConnect(activityContext: Context) {
        viewModelScope.launch {
            _uiState.update { it.copy(authError = null, isCheckingCredential = true) }
            val existingEmail = _uiState.value.verifiedAccountEmail
            val loginHint = if (!existingEmail.isNullOrBlank()) {
                existingEmail
            } else {
                when (val cred = oAuthManager.identifyGoogleAccount(activityContext, silentOnly = false)) {
                    is CredentialCheckResult.Verified -> {
                        _uiState.update { it.copy(verifiedAccountEmail = cred.account.email) }
                        cred.account.email
                    }
                    CredentialCheckResult.Cancelled -> {
                        _uiState.update { it.copy(isCheckingCredential = false) }
                        return@launch
                    }
                    is CredentialCheckResult.Unavailable -> {
                        // Gracefully fall back to direct Chrome Custom Tabs OAuth2 PKCE
                        null
                    }
                }
            }

            _uiState.update { it.copy(isCheckingCredential = false) }
            oAuthManager.launchNestPartnerAuth(activityContext, loginHint = loginHint).onFailure { err ->
                _uiState.update {
                    it.copy(authError = err.localizedMessage ?: "Failed to open Google Nest sign-in.")
                }
            }
        }
    }

    fun launchBrowserDirectConnect(context: Context) {
        viewModelScope.launch {
            _uiState.update { it.copy(authError = null) }
            oAuthManager.launchNestPartnerAuth(context, loginHint = null).onFailure { err ->
                _uiState.update {
                    it.copy(authError = err.localizedMessage ?: "Failed to open browser authorization.")
                }
            }
        }
    }

    fun handleOAuthRedirect(uri: Uri) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    authStatus = AuthStatus.EXCHANGING_CODE,
                    isCheckingCredential = false,
                    authError = null,
                )
            }
            oAuthManager.handleOAuthCallback(uri)
                .onSuccess { session ->
                    _uiState.update {
                        it.copy(
                            authStatus = AuthStatus.SIGNED_IN,
                            verifiedAccountEmail = session.accountEmail ?: it.verifiedAccountEmail,
                            tokenExpiresAtEpochMs = session.expiresAtEpochMs,
                        )
                    }
                    refreshCameras(silent = false, accessToken = session.accessToken)
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            authStatus = AuthStatus.SIGNED_OUT,
                            authError = err.localizedMessage ?: "Google Nest authorization failed.",
                        )
                    }
                }
        }
    }

    fun triggerInstantDoorbellLaunch() {
        val state = _uiState.value
        val doorbell = state.cameras.firstOrNull { it.isPinnedDoorbell }
            ?: state.cameras.firstOrNull()
        if (doorbell != null) {
            _uiState.update { it.copy(instantDoorbellPendingCameraId = doorbell.id) }
            startStream(doorbell)
        }
    }

    fun consumeInstantDoorbellNavigation() {
        _uiState.update { it.copy(instantDoorbellPendingCameraId = null) }
    }

    fun refreshCameras(silent: Boolean = false, accessToken: String? = null) {
        if (_uiState.value.isRefreshingDevices) return
        viewModelScope.launch {
            if (!silent) {
                _uiState.update { it.copy(isRefreshingDevices = true, deviceSyncError = null) }
            }
            cameraRepository.fetchNestCameraDevices(accessToken = accessToken)
                .onSuccess { list ->
                    _uiState.update { it.copy(isRefreshingDevices = false, deviceSyncError = null) }
                    val state = _uiState.value
                    if (list.isNotEmpty() &&
                        !autoConnectAttempted &&
                        state.preferences.autoConnectPrimary &&
                        state.streamState is StreamState.Idle
                    ) {
                        val primaryOnline = list.firstOrNull { !it.isOffline }
                        if (primaryOnline != null) {
                            autoConnectAttempted = true
                            startStream(primaryOnline)
                        }
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isRefreshingDevices = false,
                            deviceSyncError = err.localizedMessage ?: "Failed to sync Nest devices.",
                        )
                    }
                }
        }
    }

    fun startStreamByDeviceId(
        deviceId: String,
        forceRtspForMedia3: Boolean = false,
    ) {
        val existingCamera = _uiState.value.cameras.firstOrNull { it.id == deviceId }
        val targetCamera = existingCamera ?: NestCamera(
            id = deviceId,
            resourceName = "enterprises/${_uiState.value.configStatus.projectId}/devices/$deviceId",
            displayName = "Nest Camera",
            roomName = "Live",
            type = com.example.data.model.CameraDeviceType.CAMERA,
            supportedProtocols = if (forceRtspForMedia3) {
                listOf(StreamProtocol.RTSP)
            } else {
                listOf(StreamProtocol.WEB_RTC, StreamProtocol.RTSP)
            },
            supportsTwoWayAudio = !forceRtspForMedia3,
        )
        val resolvedCamera = if (forceRtspForMedia3) {
            targetCamera.copy(supportedProtocols = listOf(StreamProtocol.RTSP))
        } else {
            targetCamera
        }
        startStream(resolvedCamera)
    }

    fun startStream(camera: NestCamera) {
        val prefs = _uiState.value.preferences
        val protocol = camera.preferredProtocol(prefs.preferWebRtc)
        if (protocol == StreamProtocol.UNKNOWN) {
            _uiState.update {
                it.copy(
                    streamState = StreamState.Error(
                        cameraId = camera.id,
                        message = "This Nest device does not expose a live video stream.",
                    )
                )
            }
            return
        }

        val current = _uiState.value.streamState
        if (current is StreamState.Live && current.cameraId == camera.id) {
            return
        }

        streamJob?.cancel()
        streamJob = viewModelScope.launch {
            teardownExistingStreamInternal()
            val startElapsed = SystemClock.elapsedRealtime()
            _uiState.update {
                it.copy(
                    streamState = StreamState.Negotiating(
                        cameraId = camera.id,
                        protocol = protocol,
                        startedAtElapsedMs = startElapsed,
                    )
                )
            }

            if (protocol == StreamProtocol.WEB_RTC) {
                startWebRtcStreamInternal(camera, startElapsed, prefs.muteOnStart)
            } else {
                startRtspStreamInternal(camera, startElapsed, prefs.muteOnStart, prefs.rtspBufferMs)
            }
        }
    }

    private suspend fun startWebRtcStreamInternal(
        camera: NestCamera,
        startElapsed: Long,
        muteOnStart: Boolean,
    ) {
        runCatching {
            val offerSdp = webRtcEngine.createOfferSdp(
                muteAudioOnStart = muteOnStart,
                onIceConnected = {},
                onConnectionFailed = { reason ->
                    _uiState.update { state ->
                        if (state.streamState is StreamState.Live &&
                            state.streamState.cameraId == camera.id
                        ) {
                            state.copy(streamState = StreamState.Error(camera.id, reason))
                        } else {
                            state
                        }
                    }
                },
            )

            val negotiated = cameraRepository.requestWebRtcStream(camera.id, offerSdp).getOrThrow()
            val answerSdp = negotiated.answerSdp
                ?: throw IllegalStateException("Missing answerSdp from Nest SDM.")

            webRtcEngine.applyAnswerSdp(answerSdp)

            _uiState.update {
                it.copy(
                    streamState = StreamState.Live(
                        cameraId = camera.id,
                        protocol = StreamProtocol.WEB_RTC,
                        mediaSessionId = negotiated.mediaSessionId,
                        rtspUrl = null,
                        streamExtensionToken = null,
                        expiresAtEpochMs = negotiated.expiresAtEpochMs,
                        signalingMs = negotiated.signalingMs,
                        firstFrameMs = null,
                        isAudioMuted = muteOnStart,
                        isTwoWayMicActive = false,
                    )
                )
            }

            scheduleStreamExtension(
                cameraId = camera.id,
                protocol = StreamProtocol.WEB_RTC,
                sessionOrToken = negotiated.mediaSessionId,
                expiresAtEpochMs = negotiated.expiresAtEpochMs,
            )
        }.onFailure { err ->
            webRtcEngine.closeActiveSession()
            _uiState.update {
                it.copy(
                    streamState = StreamState.Error(
                        cameraId = camera.id,
                        message = err.localizedMessage ?: "Failed to connect WebRTC feed.",
                    )
                )
            }
        }
    }

    private suspend fun startRtspStreamInternal(
        camera: NestCamera,
        startElapsed: Long,
        muteOnStart: Boolean,
        bufferMs: Int,
    ) {
        runCatching {
            val negotiated = cameraRepository.requestRtspStreamUrl(camera.id).getOrThrow()
            val rtspUrl = negotiated.rtspUrl
                ?: throw IllegalStateException("Missing RTSP stream URL from Nest SDM.")

            val player = rtspPlayerManager.playStreamUrl(
                streamUrl = rtspUrl,
                bufferMs = bufferMs,
                muteAudioOnStart = muteOnStart,
                onFirstFrameRendered = {
                    onFirstVideoFrameRendered(camera.id, startElapsed)
                },
                onStreamError = { msg ->
                    _uiState.update {
                        it.copy(streamState = StreamState.Error(camera.id, msg))
                    }
                },
            )
            _activeExoPlayer.value = player

            _uiState.update {
                it.copy(
                    streamState = StreamState.Live(
                        cameraId = camera.id,
                        protocol = StreamProtocol.RTSP,
                        mediaSessionId = null,
                        rtspUrl = rtspUrl,
                        streamExtensionToken = negotiated.streamExtensionToken,
                        expiresAtEpochMs = negotiated.expiresAtEpochMs,
                        signalingMs = negotiated.signalingMs,
                        firstFrameMs = null,
                        isAudioMuted = muteOnStart,
                        isTwoWayMicActive = false,
                    )
                )
            }

            scheduleStreamExtension(
                cameraId = camera.id,
                protocol = StreamProtocol.RTSP,
                sessionOrToken = negotiated.streamExtensionToken,
                expiresAtEpochMs = negotiated.expiresAtEpochMs,
            )
        }.onFailure { err ->
            rtspPlayerManager.release()
            _activeExoPlayer.value = null
            _uiState.update {
                it.copy(
                    streamState = StreamState.Error(
                        cameraId = camera.id,
                        message = err.localizedMessage ?: "Failed to connect RTSP feed.",
                    )
                )
            }
        }
    }

    fun onFirstVideoFrameRendered(cameraId: String, explicitStartElapsed: Long? = null) {
        val now = SystemClock.elapsedRealtime()
        val current = _uiState.value.streamState
        if (current is StreamState.Live && current.cameraId == cameraId && current.firstFrameMs == null) {
            val start = explicitStartElapsed ?: (now - current.signalingMs)
            val totalTtff = (now - start).coerceAtLeast(current.signalingMs)
            _uiState.update {
                it.copy(streamState = current.copy(firstFrameMs = totalTtff))
            }
            viewModelScope.launch(Dispatchers.IO) {
                cameraRepository.recordMeasuredLatency(cameraId, totalTtff)
            }
        }
    }

    private fun scheduleStreamExtension(
        cameraId: String,
        protocol: StreamProtocol,
        sessionOrToken: String?,
        expiresAtEpochMs: Long,
    ) {
        extendJob?.cancel()
        if (sessionOrToken.isNullOrBlank()) return
        extendJob = viewModelScope.launch(Dispatchers.IO) {
            var nextExpiry = expiresAtEpochMs
            while (true) {
                val delayMs = (nextExpiry - System.currentTimeMillis() - 45_000L).coerceAtLeast(30_000L)
                delay(delayMs)
                val result = when (protocol) {
                    StreamProtocol.WEB_RTC -> cameraRepository.extendWebRtcStream(cameraId, sessionOrToken)
                    StreamProtocol.RTSP -> cameraRepository.extendRtspStream(cameraId, sessionOrToken)
                    StreamProtocol.UNKNOWN -> break
                }
                nextExpiry = result.getOrNull() ?: break
                _uiState.update { state ->
                    val live = state.streamState
                    if (live is StreamState.Live && live.cameraId == cameraId) {
                        state.copy(streamState = live.copy(expiresAtEpochMs = nextExpiry))
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun toggleAudioMute() {
        val current = _uiState.value.streamState
        if (current !is StreamState.Live) return
        val newMuted = !current.isAudioMuted
        when (current.protocol) {
            StreamProtocol.WEB_RTC -> webRtcEngine.setRemoteAudioMuted(newMuted)
            StreamProtocol.RTSP -> rtspPlayerManager.setMuted(newMuted)
            StreamProtocol.UNKNOWN -> Unit
        }
        _uiState.update { it.copy(streamState = current.copy(isAudioMuted = newMuted)) }
    }

    fun setTwoWayMicEnabled(enabled: Boolean) {
        val current = _uiState.value.streamState
        if (current !is StreamState.Live || current.protocol != StreamProtocol.WEB_RTC) return
        val applied = webRtcEngine.setTwoWayMicEnabled(enabled)
        if (!applied && enabled) {
            // Stream was negotiated before RECORD_AUDIO permission was granted; renegotiate with SEND_RECV
            val camera = _uiState.value.cameras.firstOrNull { it.id == current.cameraId } ?: return
            startStream(camera)
            return
        }
        _uiState.update { it.copy(streamState = current.copy(isTwoWayMicActive = enabled)) }
    }

    fun stopActiveStream() {
        streamJob?.cancel()
        viewModelScope.launch {
            teardownExistingStreamInternal()
            _uiState.update { it.copy(streamState = StreamState.Idle) }
        }
    }

    private suspend fun teardownExistingStreamInternal() {
        extendJob?.cancel()
        extendJob = null
        val previous = _uiState.value.streamState
        webRtcEngine.closeActiveSession()
        rtspPlayerManager.release()
        _activeExoPlayer.value = null

        if (previous is StreamState.Live) {
            viewModelScope.launch(Dispatchers.IO) {
                when (previous.protocol) {
                    StreamProtocol.WEB_RTC -> previous.mediaSessionId?.let {
                        cameraRepository.stopWebRtcStream(previous.cameraId, it)
                    }
                    StreamProtocol.RTSP -> previous.streamExtensionToken?.let {
                        cameraRepository.stopRtspStream(previous.cameraId, it)
                    }
                    StreamProtocol.UNKNOWN -> Unit
                }
            }
        }
    }

    fun pinDoorbellCamera(cameraId: String) {
        viewModelScope.launch {
            prefsStore.setPinnedCameraId(cameraId)
        }
    }

    fun updateAutoConnect(enabled: Boolean) {
        viewModelScope.launch { prefsStore.updateAutoConnect(enabled) }
    }

    fun updatePreferWebRtc(enabled: Boolean) {
        viewModelScope.launch { prefsStore.updatePreferWebRtc(enabled) }
    }

    fun updateMuteOnStart(enabled: Boolean) {
        viewModelScope.launch { prefsStore.updateMuteOnStart(enabled) }
    }

    fun updateRtspBufferMs(bufferMs: Int) {
        viewModelScope.launch { prefsStore.updateRtspBufferMs(bufferMs) }
    }

    fun signOut(context: Context) {
        streamJob?.cancel()
        viewModelScope.launch {
            teardownExistingStreamInternal()
            oAuthManager.clearCredentialState(context)
            cameraRepository.clearAllLocalData()
            autoConnectAttempted = false
            _uiState.update {
                it.copy(
                    authStatus = AuthStatus.SIGNED_OUT,
                    cameras = emptyList(),
                    streamState = StreamState.Idle,
                    verifiedAccountEmail = null,
                    tokenExpiresAtEpochMs = null,
                    authError = null,
                )
            }
        }
    }

    override fun onCleared() {
        extendJob?.cancel()
        streamJob?.cancel()
        webRtcEngine.closeActiveSession()
        rtspPlayerManager.release()
        super.onCleared()
    }

    class Factory(private val app: NestInstantApp) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return NestInstantViewModel(
                oAuthManager = app.oAuthManager,
                cameraRepository = app.cameraRepository,
                prefsStore = app.prefsStore,
                webRtcEngine = app.webRtcEngine,
                rtspPlayerManager = app.rtspPlayerManager,
            ) as T
        }
    }
}
