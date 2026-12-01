package com.example.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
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
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.SdmConfigStatus
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.data.repository.NestCameraRepository
import com.example.data.repository.SdmRateLimitException
import com.example.notifications.DoorbellNotificationHelper
import com.example.notifications.NestPubSubEventParser
import com.example.streaming.RtspPlayerManager
import com.example.streaming.WebRtcEngine
import retrofit2.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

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
    val streamStates: Map<String, StreamState> = emptyMap(),
    val preferences: AppPreferences = AppPreferences(),
    val authError: String? = null,
    val isCheckingCredential: Boolean = false,
    val verifiedAccountEmail: String? = null,
    val tokenExpiresAtEpochMs: Long? = null,
    val instantDoorbellPendingCameraId: String? = null,
    val pubSubStatusMessage: String? = null,
    val isTestingPubSub: Boolean = false,
) {
    val effectivePubSubSubscription: String
        get() = preferences.pubSubSubscription
            .ifBlank { configStatus.configuredPubSubSubscription }
            .let { NestPubSubEventParser.normalizeSubscriptionPath(it) }

    fun streamStateFor(cameraId: String): StreamState = streamStates[cameraId] ?: StreamState.Idle
}

class NestInstantViewModel(
    private val oAuthManager: NestOAuthManager,
    private val cameraRepository: NestCameraRepository,
    private val prefsStore: TokenAndPrefsStore,
    val webRtcEngine: WebRtcEngine,
    val rtspPlayerManager: RtspPlayerManager,
    private val streamFirstFrameTimeoutMs: Long = DEFAULT_STREAM_FIRST_FRAME_TIMEOUT_MS,
    private val streamStaggerMs: Long = DEFAULT_STREAM_STAGGER_MS,
    private val rateLimitBaseDelayMs: Long = DEFAULT_RATE_LIMIT_BASE_DELAY_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onDoorbellChimeAlert: (cameraName: String, cameraId: String, snapshot: Bitmap?) -> Unit = { _, _, _ -> },
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        NestInstantUiState(configStatus = oAuthManager.getConfigStatus())
    )
    val uiState: StateFlow<NestInstantUiState> = _uiState.asStateFlow()

    private val _activeExoPlayers = MutableStateFlow<Map<String, ExoPlayer>>(emptyMap())
    val activeExoPlayers: StateFlow<Map<String, ExoPlayer>> = _activeExoPlayers.asStateFlow()

    private val streamJobs = ConcurrentHashMap<String, Job>()
    private val startupTimeoutJobs = ConcurrentHashMap<String, Job>()
    private val rateLimitRetryJobs = ConcurrentHashMap<String, Job>()
    private val extendJobs = ConcurrentHashMap<String, Job>()
    private val cameraMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeSessionTokens = ConcurrentHashMap<String, Long>()
    private val retryCounts = ConcurrentHashMap<String, Int>()
    private val rateLimitRetryCounts = ConcurrentHashMap<String, Int>()
    private val startTimestamps = ConcurrentHashMap<String, Long>()
    private val seenPubSubEventKeys = LinkedHashSet<String>()

    private var pubSubMonitorJob: Job? = null
    private var activePubSubSubscriptionKey: String? = null
    private var autoConnectAttempted = false

    @Volatile
    private var isAppInForeground = true

    @Volatile
    private var pausedCameraIdsForSleep: Set<String> = emptySet()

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
                    pausedCameraIdsForSleep = emptySet()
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
                    maybeSyncPubSubMonitor()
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
                maybeSyncPubSubMonitor()
            }
        }
    }

    private fun observeCachedCameras() {
        viewModelScope.launch {
            cameraRepository.observeCameras().collect { cameras ->
                _uiState.update { it.copy(cameras = cameras) }
                val state = _uiState.value
                if (isAppInForeground &&
                    state.authStatus == AuthStatus.SIGNED_IN &&
                    cameras.isNotEmpty() &&
                    !autoConnectAttempted &&
                    state.streamStates.isEmpty()
                ) {
                    val onlineCameras = cameras.filter { !it.isOffline }
                    if (onlineCameras.isNotEmpty()) {
                        autoConnectAttempted = true
                        startAllOnlineStreams(onlineCameras)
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

    fun onAppForegrounded() {
        isAppInForeground = true
        retryCounts.clear()
        rateLimitRetryCounts.clear()

        val state = _uiState.value
        if (state.authStatus != AuthStatus.SIGNED_IN) return

        maybeSyncPubSubMonitor()

        val toRestore = pausedCameraIdsForSleep
        pausedCameraIdsForSleep = emptySet()

        if (toRestore.isNotEmpty()) {
            val camerasToRestore = state.cameras.filter { !it.isOffline && it.id in toRestore }
            startAllOnlineStreams(camerasToRestore, forceRestart = true)
            return
        }

        // Also automatically recover any online cameras stuck in Error after wake, or auto-connect idle dashboard
        val errorCameras = state.cameras.filter { cam ->
            !cam.isOffline && state.streamStateFor(cam.id) is StreamState.Error
        }
        if (errorCameras.isNotEmpty()) {
            startAllOnlineStreams(errorCameras, forceRestart = true)
        } else if (state.cameras.isNotEmpty() &&
            state.streamStates.values.none { it is StreamState.Live || it is StreamState.Negotiating }
        ) {
            val onlineCameras = state.cameras.filter { !it.isOffline }
            if (onlineCameras.isNotEmpty()) {
                autoConnectAttempted = true
                startAllOnlineStreams(onlineCameras)
            }
        }
    }

    fun onAppBackgrounded(
        isChangingConfigurations: Boolean,
        isInPipMode: Boolean,
    ) {
        if (isChangingConfigurations || isInPipMode) return
        isAppInForeground = false
        stopPubSubMonitor()

        val activeOrErrorIds = _uiState.value.streamStates.entries
            .filter { (_, st) ->
                st is StreamState.Live || st is StreamState.Negotiating || st is StreamState.Error
            }
            .map { it.key }
            .toSet()

        if (activeOrErrorIds.isNotEmpty()) {
            pausedCameraIdsForSleep = pausedCameraIdsForSleep + activeOrErrorIds
        }

        teardownAllStreamsForSleep()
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
                oAuthManager.launchNestPartnerAuth(activityContext, loginHint = result.account.email)
                    .onFailure { err ->
                        _uiState.update {
                            it.copy(authError = err.localizedMessage ?: "Failed to open Google Nest sign-in.")
                        }
                    }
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

    fun triggerInstantDoorbellLaunch(cameraId: String? = null) {
        val state = _uiState.value
        val doorbell = cameraId?.let { target -> state.cameras.firstOrNull { it.id == target } }
            ?: state.cameras.firstOrNull { it.isPinnedDoorbell }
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
                    _uiState.update {
                        it.copy(
                            cameras = list,
                            isRefreshingDevices = false,
                            deviceSyncError = null,
                        )
                    }
                    val state = _uiState.value
                    if (isAppInForeground && list.isNotEmpty()) {
                        if (!autoConnectAttempted && state.streamStates.isEmpty()) {
                            val onlineCameras = list.filter { !it.isOffline }
                            if (onlineCameras.isNotEmpty()) {
                                autoConnectAttempted = true
                                startAllOnlineStreams(onlineCameras)
                            }
                        } else if (!silent) {
                            // User manually pulled to refresh: recover any stalled, errored, or unstarted online feeds
                            val stuckCameras = list.filter { cam ->
                                if (cam.isOffline) return@filter false
                                when (val st = state.streamStateFor(cam.id)) {
                                    is StreamState.Idle,
                                    is StreamState.Error,
                                    is StreamState.Negotiating -> true
                                    is StreamState.Live -> st.firstFrameMs == null
                                }
                            }
                            if (stuckCameras.isNotEmpty()) {
                                startAllOnlineStreams(stuckCameras, forceRestart = true)
                            }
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
            type = CameraDeviceType.CAMERA,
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

    fun ensureCameraStreaming(camera: NestCamera) {
        if (camera.isOffline) return
        val current = _uiState.value.streamStateFor(camera.id)
        if (current is StreamState.Idle || current is StreamState.Error) {
            startStream(camera)
        }
    }

    private fun startAllOnlineStreams(
        cameras: List<NestCamera>,
        forceRestart: Boolean = false,
    ) {
        val prefs = _uiState.value.preferences
        var onlineIndex = 0
        cameras.forEach { camera ->
            if (!camera.isOffline) {
                val muteThisCamera = prefs.muteOnStart || onlineIndex > 0
                val staggerDelayMs = onlineIndex * streamStaggerMs
                onlineIndex++
                startStream(
                    camera = camera,
                    forceRestart = forceRestart,
                    muteOverride = muteThisCamera,
                    initialDelayMs = staggerDelayMs,
                )
            }
        }
    }

    fun startStream(
        camera: NestCamera,
        includeLocalMic: Boolean = false,
        forceRestart: Boolean = false,
        silentRetry: Boolean = false,
        muteOverride: Boolean? = null,
        initialDelayMs: Long = 0L,
    ) {
        val prefs = _uiState.value.preferences
        val protocol = camera.preferredProtocol(prefs.preferWebRtc)
        if (protocol == StreamProtocol.UNKNOWN) {
            updateCameraStreamState(
                camera.id,
                StreamState.Error(
                    cameraId = camera.id,
                    message = "This Nest device does not expose a live video stream.",
                ),
            )
            return
        }

        val current = _uiState.value.streamStateFor(camera.id)
        if (!forceRestart && (current is StreamState.Live || current is StreamState.Negotiating)) {
            return
        }

        rateLimitRetryJobs.remove(camera.id)?.cancel()
        val muteOnStart = muteOverride ?: prefs.muteOnStart
        val previousJob = streamJobs[camera.id]
        previousJob?.cancel()

        val initialElapsed = SystemClock.elapsedRealtime()
        startTimestamps[camera.id] = initialElapsed
        updateCameraStreamState(
            camera.id,
            StreamState.Negotiating(
                cameraId = camera.id,
                protocol = protocol,
                startedAtElapsedMs = initialElapsed,
            ),
        )

        val job = viewModelScope.launch {
            if (previousJob != null && previousJob !== coroutineContext[Job]) {
                previousJob.join()
            }
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            if (!isAppInForeground) return@launch

            val mutex = cameraMutexes.getOrPut(camera.id) { Mutex() }
            mutex.withLock {
                if (!silentRetry) {
                    retryCounts[camera.id] = 0
                    rateLimitRetryCounts[camera.id] = 0
                }
                teardownCameraInternal(camera.id)

                val startElapsed = SystemClock.elapsedRealtime()
                startTimestamps[camera.id] = startElapsed
                updateCameraStreamState(
                    camera.id,
                    StreamState.Negotiating(
                        cameraId = camera.id,
                        protocol = protocol,
                        startedAtElapsedMs = startElapsed,
                    ),
                )
                scheduleStartupWatchdog(
                    camera = camera,
                    attemptStartElapsed = startElapsed,
                    includeLocalMic = includeLocalMic,
                    muteOverride = muteOnStart,
                )

                if (protocol == StreamProtocol.WEB_RTC) {
                    startWebRtcStreamInternal(
                        camera = camera,
                        startElapsed = startElapsed,
                        muteOnStart = muteOnStart,
                        includeLocalMic = includeLocalMic,
                    )
                } else {
                    startRtspStreamInternal(
                        camera = camera,
                        startElapsed = startElapsed,
                        muteOnStart = muteOnStart,
                        bufferMs = prefs.rtspBufferMs,
                    )
                }
            }
        }
        streamJobs[camera.id] = job
    }

    private fun scheduleStartupWatchdog(
        camera: NestCamera,
        attemptStartElapsed: Long,
        includeLocalMic: Boolean,
        muteOverride: Boolean,
    ) {
        startupTimeoutJobs.remove(camera.id)?.cancel()
        if (streamFirstFrameTimeoutMs <= 0L) return

        val watchdogJob = viewModelScope.launch {
            delay(streamFirstFrameTimeoutMs)
            if (!isAppInForeground) return@launch

            val currentState = _uiState.value.streamStateFor(camera.id)
            val stillWaitingForVideo =
                (currentState is StreamState.Negotiating && currentState.startedAtElapsedMs == attemptStartElapsed) ||
                    (currentState is StreamState.Live &&
                        currentState.firstFrameMs == null &&
                        startTimestamps[camera.id] == attemptStartElapsed)
            if (!stillWaitingForVideo) return@launch

            val currentRetry = retryCounts.getOrDefault(camera.id, 0)
            if (currentRetry < MAX_STREAM_AUTO_RETRIES) {
                retryCounts[camera.id] = currentRetry + 1
                startStream(
                    camera = camera,
                    includeLocalMic = includeLocalMic,
                    forceRestart = true,
                    silentRetry = true,
                    muteOverride = muteOverride,
                )
            } else {
                startupTimeoutJobs.remove(camera.id, coroutineContext[Job])
                val stalledJob = streamJobs.remove(camera.id)
                stalledJob?.cancel()
                stalledJob?.join()
                val mutex = cameraMutexes.getOrPut(camera.id) { Mutex() }
                mutex.withLock {
                    teardownCameraInternal(camera.id)
                    updateCameraStreamState(
                        camera.id,
                        StreamState.Error(
                            cameraId = camera.id,
                            message = "Video took longer than 5s to load. Tap Reconnect or pull to refresh.",
                        ),
                    )
                }
            }
        }
        startupTimeoutJobs[camera.id] = watchdogJob
    }

    private suspend fun startWebRtcStreamInternal(
        camera: NestCamera,
        startElapsed: Long,
        muteOnStart: Boolean,
        includeLocalMic: Boolean,
    ) {
        try {
            val offerSession = webRtcEngine.createOfferSdp(
                cameraId = camera.id,
                muteAudioOnStart = muteOnStart,
                includeLocalMic = includeLocalMic,
                onIceConnected = { token ->
                    if (activeSessionTokens[camera.id] == token) {
                        retryCounts[camera.id] = 0
                        rateLimitRetryCounts[camera.id] = 0
                    }
                },
                onConnectionFailed = { token, reason ->
                    handleWebRtcDrop(camera, token, reason)
                },
            )
            activeSessionTokens[camera.id] = offerSession.sessionToken

            val negotiated = cameraRepository.requestWebRtcStream(camera.id, offerSession.offerSdp)
                .getOrThrow()
            val answerSdp = negotiated.answerSdp
                ?: throw IllegalStateException("Missing answerSdp from Nest SDM.")

            webRtcEngine.applyAnswerSdp(
                cameraId = camera.id,
                sessionToken = offerSession.sessionToken,
                answerSdp = answerSdp,
            )

            val micActiveNow = if (includeLocalMic) {
                webRtcEngine.setTwoWayMicEnabled(camera.id, true)
            } else {
                false
            }

            if (micActiveNow) {
                disableOtherTwoWayMics(exceptCameraId = camera.id)
            }

            updateCameraStreamState(
                camera.id,
                StreamState.Live(
                    cameraId = camera.id,
                    protocol = StreamProtocol.WEB_RTC,
                    mediaSessionId = negotiated.mediaSessionId,
                    rtspUrl = null,
                    streamExtensionToken = null,
                    expiresAtEpochMs = negotiated.expiresAtEpochMs,
                    signalingMs = negotiated.signalingMs,
                    firstFrameMs = null,
                    isAudioMuted = muteOnStart,
                    isTwoWayMicActive = micActiveNow,
                ),
            )

            scheduleStreamExtension(
                cameraId = camera.id,
                protocol = StreamProtocol.WEB_RTC,
                sessionOrToken = negotiated.mediaSessionId,
                expiresAtEpochMs = negotiated.expiresAtEpochMs,
            )
        } catch (e: CancellationException) {
            webRtcEngine.closeSession(camera.id)
            throw e
        } catch (e: Throwable) {
            webRtcEngine.closeSession(camera.id)
            handleStreamStartFailure(
                camera = camera,
                protocol = StreamProtocol.WEB_RTC,
                includeLocalMic = includeLocalMic,
                muteOnStart = muteOnStart,
                error = e,
                fallbackMessage = "Unable to connect live stream.",
            )
        }
    }

    private fun handleWebRtcDrop(
        camera: NestCamera,
        sessionToken: Long,
        reason: String,
    ) {
        if (activeSessionTokens[camera.id] != sessionToken) return

        if (!isAppInForeground) {
            pausedCameraIdsForSleep = pausedCameraIdsForSleep + camera.id
            webRtcEngine.closeSessionIfMatch(camera.id, sessionToken)
            updateCameraStreamState(camera.id, StreamState.Idle)
            return
        }

        val currentRetry = retryCounts.getOrDefault(camera.id, 0)
        if (currentRetry < MAX_STREAM_AUTO_RETRIES) {
            val nextRetry = currentRetry + 1
            retryCounts[camera.id] = nextRetry
            val previousState = _uiState.value.streamStateFor(camera.id)
            val preserveMute = (previousState as? StreamState.Live)?.isAudioMuted
                ?: _uiState.value.preferences.muteOnStart
            val preserveMic = (previousState as? StreamState.Live)?.isTwoWayMicActive ?: false

            updateCameraStreamState(
                camera.id,
                StreamState.Negotiating(
                    cameraId = camera.id,
                    protocol = StreamProtocol.WEB_RTC,
                    startedAtElapsedMs = SystemClock.elapsedRealtime(),
                ),
            )

            val previousJob = streamJobs[camera.id]
            streamJobs[camera.id] = viewModelScope.launch {
                previousJob?.cancelAndJoin()
                delay(if (nextRetry == 1) 300L else 800L)
                if (isAppInForeground) {
                    startStream(
                        camera = camera,
                        includeLocalMic = preserveMic,
                        forceRestart = true,
                        silentRetry = true,
                        muteOverride = preserveMute,
                    )
                }
            }
        } else {
            startupTimeoutJobs.remove(camera.id)?.cancel()
            webRtcEngine.closeSessionIfMatch(camera.id, sessionToken)
            updateCameraStreamState(
                camera.id,
                StreamState.Error(
                    cameraId = camera.id,
                    message = reason,
                ),
            )
        }
    }

    private suspend fun startRtspStreamInternal(
        camera: NestCamera,
        startElapsed: Long,
        muteOnStart: Boolean,
        bufferMs: Int,
    ) {
        try {
            val negotiated = cameraRepository.requestRtspStreamUrl(camera.id).getOrThrow()
            val rtspUrl = negotiated.rtspUrl
                ?: throw IllegalStateException("Missing RTSP stream URL from Nest SDM.")

            val player = rtspPlayerManager.playStreamUrl(
                cameraId = camera.id,
                streamUrl = rtspUrl,
                bufferMs = bufferMs,
                muteAudioOnStart = muteOnStart,
                onFirstFrameRendered = {
                    onFirstVideoFrameRendered(camera.id, startElapsed)
                },
                onStreamError = { msg ->
                    if (!isAppInForeground) {
                        pausedCameraIdsForSleep = pausedCameraIdsForSleep + camera.id
                        updateCameraStreamState(camera.id, StreamState.Idle)
                    } else {
                        updateCameraStreamState(camera.id, StreamState.Error(camera.id, msg))
                    }
                },
            )
            _activeExoPlayers.update { it + (camera.id to player) }

            updateCameraStreamState(
                camera.id,
                StreamState.Live(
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
                ),
            )

            scheduleStreamExtension(
                cameraId = camera.id,
                protocol = StreamProtocol.RTSP,
                sessionOrToken = negotiated.streamExtensionToken,
                expiresAtEpochMs = negotiated.expiresAtEpochMs,
            )
        } catch (e: CancellationException) {
            rtspPlayerManager.releaseCamera(camera.id)
            _activeExoPlayers.update { it - camera.id }
            throw e
        } catch (e: Throwable) {
            rtspPlayerManager.releaseCamera(camera.id)
            _activeExoPlayers.update { it - camera.id }
            handleStreamStartFailure(
                camera = camera,
                protocol = StreamProtocol.RTSP,
                includeLocalMic = false,
                muteOnStart = muteOnStart,
                error = e,
                fallbackMessage = "Failed to connect RTSP feed.",
            )
        }
    }

    private fun handleStreamStartFailure(
        camera: NestCamera,
        protocol: StreamProtocol,
        includeLocalMic: Boolean,
        muteOnStart: Boolean,
        error: Throwable,
        fallbackMessage: String,
    ) {
        if (!isAppInForeground) {
            pausedCameraIdsForSleep = pausedCameraIdsForSleep + camera.id
            updateCameraStreamState(camera.id, StreamState.Idle)
            return
        }

        val httpException = error as? HttpException ?: error.cause as? HttpException
        val httpCode = httpException?.code()
        val isRateLimited = error is SdmRateLimitException || httpCode == 429
        val isTransientServerError = httpCode in listOf(500, 502, 503, 504) ||
            error is java.net.SocketTimeoutException ||
            error is java.io.InterruptedIOException

        if (isRateLimited || isTransientServerError) {
            val attempt = rateLimitRetryCounts.getOrDefault(camera.id, 0)
            if (attempt < MAX_RATE_LIMIT_RETRIES) {
                rateLimitRetryCounts[camera.id] = attempt + 1
                startupTimeoutJobs.remove(camera.id)?.cancel()

                val baseBackoffMs = rateLimitBaseDelayMs * (1L shl attempt)
                val headerRetryMs = (error as? SdmRateLimitException)?.retryAfterMs
                val jitterMs = if (rateLimitBaseDelayMs >= 500L) {
                    (kotlin.math.abs(camera.id.hashCode()) % 4) * 150L
                } else {
                    0L
                }
                val delayMs = maxOf(baseBackoffMs, headerRetryMs ?: 0L) + jitterMs

                val startedAt = SystemClock.elapsedRealtime()
                startTimestamps[camera.id] = startedAt
                updateCameraStreamState(
                    camera.id,
                    StreamState.Negotiating(
                        cameraId = camera.id,
                        protocol = protocol,
                        startedAtElapsedMs = startedAt,
                    ),
                )

                rateLimitRetryJobs.remove(camera.id)?.cancel()
                val retryJob = viewModelScope.launch {
                    delay(delayMs)
                    rateLimitRetryJobs.remove(camera.id, coroutineContext[Job])
                    if (isAppInForeground) {
                        startStream(
                            camera = camera,
                            includeLocalMic = includeLocalMic,
                            forceRestart = true,
                            silentRetry = true,
                            muteOverride = muteOnStart,
                        )
                    }
                }
                rateLimitRetryJobs[camera.id] = retryJob
                return
            }
        }

        val finalMessage = if (isRateLimited) {
            "Nest API rate limit reached (HTTP 429). Tap Reconnect in a few seconds."
        } else {
            error.localizedMessage ?: fallbackMessage
        }
        updateCameraStreamState(
            camera.id,
            StreamState.Error(
                cameraId = camera.id,
                message = finalMessage,
            ),
        )
    }

    fun onFirstVideoFrameRendered(cameraId: String, explicitStartElapsed: Long? = null) {
        startupTimeoutJobs.remove(cameraId)?.cancel()
        retryCounts[cameraId] = 0
        rateLimitRetryCounts[cameraId] = 0
        val now = SystemClock.elapsedRealtime()
        val current = _uiState.value.streamStateFor(cameraId)
        if (current is StreamState.Live && current.firstFrameMs == null) {
            val recordedStart = explicitStartElapsed ?: startTimestamps[cameraId]
            val start = recordedStart ?: (now - current.signalingMs)
            val totalTtff = (now - start).coerceAtLeast(current.signalingMs)
            updateCameraStreamState(cameraId, current.copy(firstFrameMs = totalTtff))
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
        extendJobs.remove(cameraId)?.cancel()
        if (sessionOrToken.isNullOrBlank()) return
        val job = viewModelScope.launch(Dispatchers.IO) {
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
                    val live = state.streamStates[cameraId]
                    if (live is StreamState.Live) {
                        state.copy(
                            streamStates = state.streamStates + (cameraId to live.copy(expiresAtEpochMs = nextExpiry))
                        )
                    } else {
                        state
                    }
                }
            }
        }
        extendJobs[cameraId] = job
    }

    fun toggleAudioMute(cameraId: String) {
        val current = _uiState.value.streamStateFor(cameraId)
        if (current !is StreamState.Live) return
        val newMuted = !current.isAudioMuted

        // Keep audio playback clean: unmuting one camera mutes any other unmuted cameras
        if (!newMuted) {
            _uiState.value.streamStates.forEach { (otherId, otherState) ->
                if (otherId != cameraId && otherState is StreamState.Live && !otherState.isAudioMuted) {
                    when (otherState.protocol) {
                        StreamProtocol.WEB_RTC -> webRtcEngine.setRemoteAudioMuted(otherId, true)
                        StreamProtocol.RTSP -> rtspPlayerManager.setMuted(otherId, true)
                        StreamProtocol.UNKNOWN -> Unit
                    }
                    updateCameraStreamState(otherId, otherState.copy(isAudioMuted = true))
                }
            }
        }

        when (current.protocol) {
            StreamProtocol.WEB_RTC -> webRtcEngine.setRemoteAudioMuted(cameraId, newMuted)
            StreamProtocol.RTSP -> rtspPlayerManager.setMuted(cameraId, newMuted)
            StreamProtocol.UNKNOWN -> Unit
        }
        updateCameraStreamState(cameraId, current.copy(isAudioMuted = newMuted))
    }

    fun setTwoWayMicEnabled(cameraId: String, enabled: Boolean) {
        val current = _uiState.value.streamStateFor(cameraId)
        if (current !is StreamState.Live || current.protocol != StreamProtocol.WEB_RTC) return

        if (enabled) {
            disableOtherTwoWayMics(exceptCameraId = cameraId)
        }

        val applied = webRtcEngine.setTwoWayMicEnabled(cameraId, enabled)
        if (!applied && enabled) {
            // Stream was negotiated RECV_ONLY to allow multi-camera concurrency; upgrade this camera only
            val camera = _uiState.value.cameras.firstOrNull { it.id == cameraId } ?: return
            startStream(
                camera = camera,
                includeLocalMic = true,
                forceRestart = true,
                muteOverride = current.isAudioMuted,
            )
            return
        }
        updateCameraStreamState(cameraId, current.copy(isTwoWayMicActive = enabled))
    }

    private fun disableOtherTwoWayMics(exceptCameraId: String) {
        _uiState.value.streamStates.forEach { (otherId, otherState) ->
            if (otherId != exceptCameraId &&
                otherState is StreamState.Live &&
                otherState.isTwoWayMicActive
            ) {
                webRtcEngine.setTwoWayMicEnabled(otherId, false)
                updateCameraStreamState(otherId, otherState.copy(isTwoWayMicActive = false))
            }
        }
    }

    fun stopStream(cameraId: String) {
        rateLimitRetryJobs.remove(cameraId)?.cancel()
        val previousJob = streamJobs.remove(cameraId)
        previousJob?.cancel()
        viewModelScope.launch {
            previousJob?.join()
            val mutex = cameraMutexes.getOrPut(cameraId) { Mutex() }
            mutex.withLock {
                teardownCameraInternal(cameraId)
                updateCameraStreamState(cameraId, StreamState.Idle)
            }
        }
    }

    fun stopAllStreams() {
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        val jobEntries = streamJobs.entries.toList()
        streamJobs.clear()
        viewModelScope.launch {
            jobEntries.forEach { (_, job) -> job.cancelAndJoin() }
            teardownAllCamerasInternal()
            _uiState.update { it.copy(streamStates = emptyMap()) }
        }
    }

    private fun teardownAllStreamsForSleep() {
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        startupTimeoutJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.clear()
        streamJobs.values.forEach { it.cancel() }
        streamJobs.clear()
        extendJobs.values.forEach { it.cancel() }
        extendJobs.clear()
        activeSessionTokens.clear()

        val previousStates = _uiState.value.streamStates
        webRtcEngine.closeAllSessions()
        rtspPlayerManager.release()
        _activeExoPlayers.value = emptyMap()
        _uiState.update { it.copy(streamStates = emptyMap()) }

        previousStates.values.forEach { state ->
            if (state is StreamState.Live) {
                sendRemoteStopAsync(state)
            }
        }
    }

    private fun teardownAllCamerasInternal() {
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        startupTimeoutJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.clear()
        extendJobs.values.forEach { it.cancel() }
        extendJobs.clear()
        activeSessionTokens.clear()
        val previousStates = _uiState.value.streamStates
        webRtcEngine.closeAllSessions()
        rtspPlayerManager.release()
        _activeExoPlayers.value = emptyMap()
        previousStates.values.forEach { state ->
            if (state is StreamState.Live) {
                sendRemoteStopAsync(state)
            }
        }
    }

    private fun teardownCameraInternal(cameraId: String) {
        rateLimitRetryJobs.remove(cameraId)?.cancel()
        startupTimeoutJobs.remove(cameraId)?.cancel()
        extendJobs.remove(cameraId)?.cancel()
        activeSessionTokens.remove(cameraId)
        val previous = _uiState.value.streamStates[cameraId]
        webRtcEngine.closeSession(cameraId)
        rtspPlayerManager.releaseCamera(cameraId)
        _activeExoPlayers.update { it - cameraId }

        if (previous is StreamState.Live) {
            sendRemoteStopAsync(previous)
        }
    }

    private fun sendRemoteStopAsync(live: StreamState.Live) {
        viewModelScope.launch(Dispatchers.IO) {
            when (live.protocol) {
                StreamProtocol.WEB_RTC -> live.mediaSessionId?.let {
                    cameraRepository.stopWebRtcStream(live.cameraId, it)
                }
                StreamProtocol.RTSP -> live.streamExtensionToken?.let {
                    cameraRepository.stopRtspStream(live.cameraId, it)
                }
                StreamProtocol.UNKNOWN -> Unit
            }
        }
    }

    private fun updateCameraStreamState(cameraId: String, newState: StreamState) {
        _uiState.update { state ->
            val updated = if (newState is StreamState.Idle) {
                state.streamStates - cameraId
            } else {
                state.streamStates + (cameraId to newState)
            }
            state.copy(streamStates = updated)
        }
    }

    fun pinDoorbellCamera(cameraId: String) {
        viewModelScope.launch {
            val currentPinned = _uiState.value.preferences.pinnedCameraId
            prefsStore.setPinnedCameraId(if (currentPinned == cameraId) null else cameraId)
        }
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

    fun updateShowStreamingDiagnostics(enabled: Boolean) {
        viewModelScope.launch { prefsStore.updateShowStreamingDiagnostics(enabled) }
    }

    fun markNotificationPromptShown() {
        viewModelScope.launch { prefsStore.markNotificationPromptShown() }
    }

    fun updatePubSubSubscription(subscription: String) {
        val normalized = NestPubSubEventParser.normalizeSubscriptionPath(subscription)
        viewModelScope.launch {
            prefsStore.updatePubSubSubscription(normalized)
            _uiState.update { it.copy(pubSubStatusMessage = null) }
        }
    }

    fun updatePubSubMonitorEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefsStore.updatePubSubMonitorEnabled(enabled)
            if (!enabled) {
                stopPubSubMonitor()
                _uiState.update { it.copy(pubSubStatusMessage = "Live Pub/Sub alerts paused.") }
            }
        }
    }

    fun testPubSubConnection() {
        val sub = _uiState.value.effectivePubSubSubscription
        if (!NestPubSubEventParser.isValidSubscriptionPath(sub)) {
            _uiState.update {
                it.copy(
                    pubSubStatusMessage = "Configure NEST_PUBSUB_SUBSCRIPTION or enter a subscription like projects/<project-id>/subscriptions/<sub-name>."
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isTestingPubSub = true,
                    pubSubStatusMessage = "Testing Google Cloud Pub/Sub connection…",
                )
            }
            val result = withContext(ioDispatcher) {
                cameraRepository.pullPubSubMessages(subscriptionPath = sub, returnImmediately = true)
            }
            result.onSuccess { messages ->
                if (messages.isNotEmpty()) {
                    val ackIds = messages.mapNotNull { it.ackId?.takeIf(String::isNotBlank) }
                    withContext(ioDispatcher) {
                        cameraRepository.acknowledgePubSubMessages(sub, ackIds)
                    }
                    messages.forEach { processPubSubMessage(it) }
                }
                _uiState.update {
                    it.copy(
                        isTestingPubSub = false,
                        pubSubStatusMessage = "Connected to Pub/Sub · Pulled ${messages.size} pending message(s).",
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isTestingPubSub = false,
                        pubSubStatusMessage = mapPubSubErrorMessage(err),
                    )
                }
            }
        }
    }

    private fun maybeSyncPubSubMonitor() {
        val state = _uiState.value
        val normalizedSub = state.effectivePubSubSubscription
        val shouldRun = isAppInForeground &&
            state.authStatus == AuthStatus.SIGNED_IN &&
            state.preferences.pubSubMonitorEnabled &&
            NestPubSubEventParser.isValidSubscriptionPath(normalizedSub)

        if (!shouldRun) {
            stopPubSubMonitor()
            if (state.authStatus == AuthStatus.SIGNED_IN &&
                state.preferences.pubSubMonitorEnabled &&
                normalizedSub.isBlank()
            ) {
                _uiState.update {
                    it.copy(
                        pubSubStatusMessage = "Configure NEST_PUBSUB_SUBSCRIPTION or enter a Pub/Sub subscription path to start listening."
                    )
                }
            }
            return
        }

        if (pubSubMonitorJob?.isActive == true && activePubSubSubscriptionKey == normalizedSub) {
            return
        }

        stopPubSubMonitor()
        activePubSubSubscriptionKey = normalizedSub
        pubSubMonitorJob = viewModelScope.launch(ioDispatcher) {
            _uiState.update { it.copy(pubSubStatusMessage = "Listening for live Pub/Sub doorbell events") }
            while (isActive && isAppInForeground &&
                _uiState.value.authStatus == AuthStatus.SIGNED_IN &&
                _uiState.value.preferences.pubSubMonitorEnabled
            ) {
                val pullResult = cameraRepository.pullPubSubMessages(
                    subscriptionPath = normalizedSub,
                    returnImmediately = false,
                )
                if (!isActive || !isAppInForeground) break

                pullResult.onSuccess { messages ->
                    val currentState = _uiState.value
                    val msg = currentState.pubSubStatusMessage
                    if (!currentState.isTestingPubSub &&
                        (msg == null || (!msg.startsWith("Listening") && !msg.startsWith("Connected")))
                    ) {
                        _uiState.update { it.copy(pubSubStatusMessage = "Listening for live Pub/Sub doorbell events") }
                    }
                    if (messages.isNotEmpty()) {
                        val ackIds = messages.mapNotNull { it.ackId?.takeIf(String::isNotBlank) }
                        cameraRepository.acknowledgePubSubMessages(normalizedSub, ackIds)
                        messages.forEach { processPubSubMessage(it) }
                    }
                }.onFailure { err ->
                    _uiState.update { it.copy(pubSubStatusMessage = mapPubSubErrorMessage(err)) }
                    val code = (err as? HttpException ?: err.cause as? HttpException)?.code()
                    delay(if (code == 401 || code == 403 || code == 404) 10_000L else 4_000L)
                }
            }
        }
    }

    private suspend fun processPubSubMessage(msg: com.example.data.remote.PubSubReceivedMessageDto) {
        val chime = NestPubSubEventParser.parseDoorbellChime(msg) ?: return
        if (!chime.isFreshEvent()) return
        val isNew = synchronized(seenPubSubEventKeys) {
            if (!seenPubSubEventKeys.add(chime.dedupKey)) {
                false
            } else {
                while (seenPubSubEventKeys.size > 100) {
                    val first = seenPubSubEventKeys.iterator().next()
                    seenPubSubEventKeys.remove(first)
                }
                true
            }
        }
        if (!isNew) return

        val camera = _uiState.value.cameras.firstOrNull { it.id == chime.deviceId }
        val cameraName = camera?.displayName ?: "Doorbell"
        val eventId = chime.eventId
        val canCaptureSnapshot = camera == null ||
            camera.supportsEventImage ||
            camera.supportedProtocols.contains(StreamProtocol.RTSP)
        val snapshot: Bitmap? = if (eventId != null && canCaptureSnapshot) {
            withTimeoutOrNull(4_000L) {
                cameraRepository.fetchDoorbellEventSnapshot(
                    deviceId = chime.deviceId,
                    eventId = eventId,
                ).getOrNull()
            }
        } else {
            null
        }

        withContext(Dispatchers.Main.immediate) {
            onDoorbellChimeAlert(cameraName, chime.deviceId, snapshot)
        }
    }

    private fun mapPubSubErrorMessage(error: Throwable): String {
        val httpCode = (error as? HttpException ?: error.cause as? HttpException)?.code()
        return when (httpCode) {
            401, 403 -> "Pub/Sub permission missing or denied (HTTP $httpCode). Disconnect and reconnect your Nest account once to grant Pub/Sub access, and ensure your Google account has Pub/Sub Subscriber role."
            404 -> "Pub/Sub subscription not found (HTTP 404). Check projects/<project>/subscriptions/<name>."
            else -> error.localizedMessage ?: "Failed to pull Pub/Sub alerts."
        }
    }

    private fun stopPubSubMonitor() {
        pubSubMonitorJob?.cancel()
        pubSubMonitorJob = null
        activePubSubSubscriptionKey = null
    }

    fun signOut(context: Context) {
        stopPubSubMonitor()
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        rateLimitRetryCounts.clear()
        val jobEntries = streamJobs.entries.toList()
        streamJobs.clear()
        startupTimeoutJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.clear()
        pausedCameraIdsForSleep = emptySet()
        viewModelScope.launch {
            jobEntries.forEach { (_, job) -> job.cancelAndJoin() }
            teardownAllCamerasInternal()
            oAuthManager.clearCredentialState(context)
            cameraRepository.clearAllLocalData()
            autoConnectAttempted = false
            _uiState.update {
                it.copy(
                    authStatus = AuthStatus.SIGNED_OUT,
                    cameras = emptyList(),
                    streamStates = emptyMap(),
                    verifiedAccountEmail = null,
                    tokenExpiresAtEpochMs = null,
                    authError = null,
                    pubSubStatusMessage = null,
                )
            }
        }
    }

    override fun onCleared() {
        stopPubSubMonitor()
        rateLimitRetryJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.values.forEach { it.cancel() }
        extendJobs.values.forEach { it.cancel() }
        streamJobs.values.forEach { it.cancel() }
        webRtcEngine.closeAllSessions()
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
                onDoorbellChimeAlert = { cameraName, cameraId, snapshot ->
                    DoorbellNotificationHelper.showDoorbellRingNotification(
                        context = app,
                        cameraName = cameraName,
                        cameraId = cameraId,
                        snapshotBitmap = snapshot,
                    )
                },
            ) as T
        }
    }

    companion object {
        private const val DEFAULT_STREAM_FIRST_FRAME_TIMEOUT_MS = 5_000L
        private const val DEFAULT_STREAM_STAGGER_MS = 250L
        private const val DEFAULT_RATE_LIMIT_BASE_DELAY_MS = 1_500L
        private const val MAX_STREAM_AUTO_RETRIES = 2
        private const val MAX_RATE_LIMIT_RETRIES = 3
    }
}

