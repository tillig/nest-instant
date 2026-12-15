package com.example.ui.viewmodel

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.media3.exoplayer.ExoPlayer
import com.example.NestInstantApp
import com.example.data.auth.NestOAuthManager
import com.example.data.auth.NestReauthRequiredException
import com.example.data.local.CameraSnapshotStore
import com.example.diagnostics.DiagnosticLog
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.AppPreferences
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.SdmConfigStatus
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.data.repository.NestCameraRepository
import com.example.data.repository.PushRegistrar
import com.example.data.repository.SdmRateLimitException
import com.example.streaming.RtspPlayerManager
import com.example.streaming.WebRtcEngine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
import kotlinx.coroutines.flow.first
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
    // Only a refresh the user started shows the pull-to-refresh indicator. The launch refresh runs
    // while the camera tiles already show their own connecting spinners.
    val isUserRefreshing: Boolean = false,
    val deviceSyncError: String? = null,
    val streamStates: Map<String, StreamState> = emptyMap(),
    val preferences: AppPreferences = AppPreferences(),
    val authError: String? = null,
    val isCheckingCredential: Boolean = false,
    val verifiedAccountEmail: String? = null,
    val tokenExpiresAtEpochMs: Long? = null,
    val pendingPartnerAuthUri: Uri? = null,
    val isSigningOut: Boolean = false,
    val instantDoorbellPendingCameraId: String? = null,
    val isPushAccountLinked: Boolean = false,
    val isPushSynced: Boolean = false,
    val syncedPushCameraCount: Int = 0,
    val pushSyncError: String? = null,
    // The last frame seen from each camera, shown in its tile until live video arrives.
    val snapshots: Map<String, ImageBitmap> = emptyMap(),
) {
    fun streamStateFor(cameraId: String): StreamState = streamStates[cameraId] ?: StreamState.Idle
}

private object NoOpPushRegistrar : PushRegistrar {
    override fun observeIsPushSignedIn(): Flow<Boolean> = flowOf(false)
    override fun isPushSignedIn(): Boolean = false
    override suspend fun syncRegistration(
        cameraIds: List<String>,
        alertsEnabled: Boolean,
        explicitToken: String?,
    ): Result<Unit> = Result.success(Unit)
    override suspend fun unregisterCurrentDevice(): Result<Unit> = Result.success(Unit)
}

class NestInstantViewModel(
    private val oAuthManager: NestOAuthManager,
    private val cameraRepository: NestCameraRepository,
    private val prefsStore: TokenAndPrefsStore,
    val webRtcEngine: WebRtcEngine,
    val rtspPlayerManager: RtspPlayerManager,
    private val pushRegistrar: PushRegistrar = NoOpPushRegistrar,
    private val snapshotStore: CameraSnapshotStore? = null,
    private val streamFirstFrameTimeoutMs: Long = DEFAULT_STREAM_FIRST_FRAME_TIMEOUT_MS,
    private val connectedNoVideoTimeoutMs: Long = DEFAULT_CONNECTED_NO_VIDEO_TIMEOUT_MS,
    private val streamStaggerMs: Long = DEFAULT_STREAM_STAGGER_MS,
    private val rateLimitBaseDelayMs: Long = DEFAULT_RATE_LIMIT_BASE_DELAY_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        NestInstantUiState(
            configStatus = oAuthManager.getConfigStatus(),
            isPushAccountLinked = pushRegistrar.isPushSignedIn(),
        )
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
    private val earlyFirstFrames = ConcurrentHashMap<String, Long>()

    // Stream sessions SDM has opened on each camera. Kept apart from the UI state, which a
    // restart overwrites with Negotiating before teardown runs; teardown must still stop the old
    // session, or it keeps occupying the camera until it expires.
    private data class RemoteSession(val cameraId: String, val protocol: StreamProtocol, val id: String)

    private val remoteSessions = ConcurrentHashMap<String, RemoteSession>()

    // SDM rate-limits stream commands per user across every camera, so a 429 on one camera means
    // the others will be refused too. Until this time, no camera sends a stream command.
    @Volatile
    private var rateLimitedUntilElapsedMs = 0L
    private val snapshotJobs = ConcurrentHashMap<String, Job>()
    private val requestedSnapshots = ConcurrentHashMap.newKeySet<String>()

    private var pushSyncJob: Job? = null
    private var refreshJob: Job? = null
    private var recoverAfterRefresh = false
    private var pushLinkJob: Job? = null
    private var lastSyncedPush: Pair<List<String>, Boolean>? = null
    private var autoConnectAttempted = false

    // A doorbell launch can arrive before the camera list loads, for example when a notification
    // cold-starts the app. Hold it until there is a camera to open.
    private var pendingDoorbellLaunch: DoorbellLaunchRequest? = null

    private data class DoorbellLaunchRequest(val cameraId: String?, val requestedAtElapsedMs: Long)

    // While a doorbell launch is connecting, other cameras wait, so they do not compete with it
    // for SDM calls and bandwidth. Cleared when its video starts, it fails, or the head start ends.
    private var priorityCameraId: String? = null
    private var priorityWaitJob: Job? = null
    private val deferredStarts = linkedMapOf<String, DeferredStart>()

    private data class DeferredStart(val camera: NestCamera, val forceRestart: Boolean)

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
                        refreshCameras()
                        autoConnectIfReady()
                    }
                    ensurePushAccountLinked()
                    syncPushRegistrationIfReady()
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
                syncPushRegistrationIfReady()
            }
        }

        viewModelScope.launch {
            pushRegistrar.observeIsPushSignedIn().collect { linked ->
                _uiState.update { state ->
                    state.copy(
                        isPushAccountLinked = linked,
                        isPushSynced = if (linked) state.isPushSynced else false,
                        syncedPushCameraCount = if (linked) state.syncedPushCameraCount else 0,
                        pushSyncError = if (linked) null else state.pushSyncError,
                    )
                }
                if (linked) {
                    syncPushRegistrationIfReady()
                } else {
                    lastSyncedPush = null
                }
            }
        }
    }

    private fun observeCachedCameras() {
        viewModelScope.launch {
            cameraRepository.observeCameras().collect { cameras ->
                _uiState.update { it.copy(cameras = cameras) }
                loadSnapshots(cameras.map { it.id })
                syncPushRegistrationIfReady()
                resolvePendingDoorbellLaunch()
                autoConnectIfReady()
            }
        }
    }

    /**
     * Starts every online camera once per sign-in, as soon as both the session and a camera list
     * (cached or fresh) are available, whichever arrives last.
     */
    private fun autoConnectIfReady() {
        val state = _uiState.value
        if (!isAppInForeground || autoConnectAttempted || state.authStatus != AuthStatus.SIGNED_IN) {
            return
        }
        val onlineCameras = state.cameras.filter { !it.isOffline }
        if (onlineCameras.isEmpty()) return
        autoConnectAttempted = true
        startAllOnlineStreams(onlineCameras)
    }

    fun warmupBrowser(context: Context) {
        oAuthManager.warmupBrowser(context)
    }

    fun unbindBrowser(context: Context) {
        oAuthManager.unbindBrowser(context)
    }

    fun onAppForegrounded() {
        DiagnosticLog.log("App", "Foregrounded")
        isAppInForeground = true
        retryCounts.clear()
        rateLimitRetryCounts.clear()

        val state = _uiState.value
        if (state.authStatus != AuthStatus.SIGNED_IN) return

        ensurePushAccountLinked()
        syncPushRegistrationIfReady()
        resolvePendingDoorbellLaunch()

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
        DiagnosticLog.log("App", "Backgrounded")
        isAppInForeground = false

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

    /**
     * Links this device for doorbell pushes using the Nest session's own Google identity, so the
     * user never signs in a second time. Retried on every foreground until it succeeds.
     */
    private fun ensurePushAccountLinked() {
        if (_uiState.value.authStatus != AuthStatus.SIGNED_IN || pushRegistrar.isPushSignedIn()) return
        if (pushLinkJob?.isActive == true) return
        pushLinkJob = viewModelScope.launch(ioDispatcher) {
            if (!oAuthManager.ensureFirebaseSignedIn()) {
                _uiState.update {
                    it.copy(pushSyncError = "Doorbell alerts need you to sign out and connect Google Nest again.")
                }
            }
        }
    }

    fun launchNestConnect() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    authError = null,
                    pushSyncError = null,
                    pendingPartnerAuthUri = null,
                    isCheckingCredential = true,
                )
            }
            oAuthManager.createPartnerAuthUri()
                .onSuccess { uri ->
                    _uiState.update {
                        it.copy(
                            isCheckingCredential = false,
                            pendingPartnerAuthUri = uri,
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isCheckingCredential = false,
                            authError = err.localizedMessage ?: "Failed to open Google Nest sign-in.",
                        )
                    }
                }
        }
    }

    fun consumePendingPartnerAuthUri() {
        _uiState.update { it.copy(pendingPartnerAuthUri = null) }
    }

    fun reportAuthError(message: String) {
        _uiState.update { it.copy(authError = message) }
    }

    /** The OAuth manager has already cleared the session, which shows the connect screen. */
    private fun reportIfReauthRequired(error: Throwable): Boolean {
        if (error !is NestReauthRequiredException) return false
        reportAuthError(error.message.orEmpty())
        return true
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
                    refreshCameras(accessToken = session.accessToken)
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
        DiagnosticLog.log("Launch", "Doorbell launch requested for ${cameraId ?: "pinned doorbell"}")
        pendingDoorbellLaunch = DoorbellLaunchRequest(cameraId, SystemClock.elapsedRealtime())
        resolvePendingDoorbellLaunch()
    }

    private fun resolvePendingDoorbellLaunch() {
        val request = pendingDoorbellLaunch ?: return
        // A notification tap reaches the activity before it is foregrounded, and a stream started
        // then would stop at once. onAppForegrounded resolves the launch instead.
        if (!isAppInForeground) return
        val cameras = _uiState.value.cameras
        if (cameras.isEmpty()) return
        pendingDoorbellLaunch = null
        val doorbell = request.cameraId?.let { target -> cameras.firstOrNull { it.id == target } }
            ?: cameras.firstOrNull { it.isPinnedDoorbell }
            ?: cameras.firstOrNull { it.type == CameraDeviceType.DOORBELL }
            ?: cameras.first()
        DiagnosticLog.log(
            "Launch",
            "Opening ${doorbell.id} ${SystemClock.elapsedRealtime() - request.requestedAtElapsedMs} ms after the tap",
        )
        _uiState.update { it.copy(instantDoorbellPendingCameraId = doorbell.id) }
        prioritize(doorbell.id)
        startStream(doorbell)
    }

    private fun prioritize(cameraId: String) {
        priorityCameraId = cameraId
        priorityWaitJob?.cancel()
        priorityWaitJob = viewModelScope.launch {
            withTimeoutOrNull(PRIORITY_HEAD_START_MS) {
                uiState.first { state ->
                    when (val stream = state.streamStateFor(cameraId)) {
                        is StreamState.Live -> stream.firstFrameMs != null
                        is StreamState.Error -> true
                        else -> false
                    }
                }
            }
            priorityCameraId = null
            val waiting = deferredStarts.values.toList()
            deferredStarts.clear()
            if (waiting.isNotEmpty() && isAppInForeground) {
                DiagnosticLog.log("Launch", "Starting ${waiting.size} other camera(s) after $cameraId")
                startAllOnlineStreams(waiting.filterNot { it.forceRestart }.map { it.camera })
                startAllOnlineStreams(waiting.filter { it.forceRestart }.map { it.camera }, forceRestart = true)
            }
        }
    }

    fun consumeInstantDoorbellNavigation() {
        _uiState.update { it.copy(instantDoorbellPendingCameraId = null) }
    }

    /**
     * Fetches the device list. A [userInitiated] refresh shows the refresh indicator and afterward
     * restarts every stream without video. Background refreshes must not restart streams, because
     * at launch the cached cameras are already negotiating and a restart throws that progress away.
     * A user refresh that arrives while a background one is running joins it.
     */
    fun refreshCameras(
        userInitiated: Boolean = false,
        accessToken: String? = null,
    ) {
        if (userInitiated) {
            recoverAfterRefresh = true
            _uiState.update { it.copy(isUserRefreshing = true) }
        }
        if (refreshJob?.isActive == true) return
        _uiState.update { it.copy(isRefreshingDevices = true, deviceSyncError = null) }
        refreshJob = viewModelScope.launch {
            val result = cameraRepository.fetchNestCameraDevices(accessToken = accessToken)
            val recoverStalledStreams = recoverAfterRefresh
            recoverAfterRefresh = false
            result
                .onSuccess { list ->
                    _uiState.update {
                        it.copy(
                            cameras = list,
                            isRefreshingDevices = false,
                            isUserRefreshing = false,
                            deviceSyncError = null,
                        )
                    }
                    val state = _uiState.value
                    if (isAppInForeground && list.isNotEmpty()) {
                        if (!autoConnectAttempted) {
                            autoConnectIfReady()
                        } else if (!recoverStalledStreams) {
                            // Start cameras the cache did not know about; startStream skips running ones.
                            val newCameras = list.filter { cam ->
                                !cam.isOffline && state.streamStateFor(cam.id) is StreamState.Idle
                            }
                            startAllOnlineStreams(newCameras)
                        } else {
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
                            isUserRefreshing = false,
                            deviceSyncError = err.localizedMessage ?: "Failed to sync Nest devices.",
                        )
                    }
                    reportIfReauthRequired(err)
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
        val priority = priorityCameraId
        if (priority != null) {
            cameras.filter { it.id == priority && !it.isOffline }.forEach { startStream(it) }
            cameras.filter { it.id != priority && !it.isOffline }.forEach { camera ->
                val earlier = deferredStarts[camera.id]?.forceRestart ?: false
                deferredStarts[camera.id] = DeferredStart(camera, forceRestart || earlier)
            }
            return
        }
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
            if (!isAppInForeground) {
                // Left as Negotiating, nothing would ever restart it; onAppForegrounded will.
                pausedCameraIdsForSleep = pausedCameraIdsForSleep + camera.id
                updateCameraStreamState(camera.id, StreamState.Idle)
                return@launch
            }
            // When the app resumes from the background, Android calls onStart, which queues every
            // camera, before it delivers the notification tap. Cameras still queued then wait.
            val priority = priorityCameraId
            if (priority != null && priority != camera.id) {
                DiagnosticLog.log("Launch", "${camera.id} waits for $priority")
                deferredStarts[camera.id] = DeferredStart(camera, forceRestart = true)
                return@launch
            }
            val cooldownMs = rateLimitedUntilElapsedMs - SystemClock.elapsedRealtime()
            if (cooldownMs > 0L) {
                DiagnosticLog.log("Stream", "${camera.id} waiting $cooldownMs ms for the SDM rate limit")
                delay(cooldownMs)
                if (!isAppInForeground) return@launch
            }
            DiagnosticLog.log(
                "Stream",
                "${camera.id} starting ${protocol.name}${if (silentRetry) " (retry)" else ""}",
            )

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
            DiagnosticLog.log(
                "Stream",
                "${camera.id} no video after ${streamFirstFrameTimeoutMs} ms in state ${currentState.javaClass.simpleName}" +
                    if (currentRetry < MAX_STREAM_AUTO_RETRIES) "; retrying" else "; giving up",
            )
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
                            message = "Video did not start. Tap Reconnect or pull to refresh.",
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
                    DiagnosticLog.log("Stream", "${camera.id} connected at ${SystemClock.elapsedRealtime() - startElapsed} ms")
                    // Only video resets retryCounts. A camera that connects and stays silent
                    // would otherwise retry forever, past SDM's per-device command limit.
                    if (activeSessionTokens[camera.id] == token) {
                        rateLimitRetryCounts[camera.id] = 0
                        scheduleNoVideoWatchdog(camera, token)
                    }
                },
                onConnectionFailed = { token, reason ->
                    handleWebRtcDrop(camera, token, reason)
                },
                onFirstFrameDecoded = { token ->
                    if (activeSessionTokens[camera.id] == token) {
                        onFirstVideoFrameRendered(camera.id, startElapsed)
                    }
                },
            )
            activeSessionTokens[camera.id] = offerSession.sessionToken
            DiagnosticLog.log("Stream", "${camera.id} offer ready at ${SystemClock.elapsedRealtime() - startElapsed} ms")

            val negotiated = cameraRepository.requestWebRtcStream(camera.id, offerSession.offerSdp)
                .getOrThrow()
            DiagnosticLog.log(
                "Stream",
                "${camera.id} SDM answered in ${negotiated.signalingMs} ms, at ${SystemClock.elapsedRealtime() - startElapsed} ms",
            )
            negotiated.mediaSessionId?.let { remoteSessions[camera.id] = RemoteSession(camera.id, StreamProtocol.WEB_RTC, it) }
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
                    firstFrameMs = earlyFirstFrames.remove(camera.id),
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
            stopRemoteSession(camera.id)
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

    // Replaces the startup watchdog, so everything that cancels that cancels this too.
    private fun scheduleNoVideoWatchdog(camera: NestCamera, sessionToken: Long) {
        if (connectedNoVideoTimeoutMs <= 0L) return
        val job = viewModelScope.launch {
            delay(connectedNoVideoTimeoutMs)
            startupTimeoutJobs.remove(camera.id, coroutineContext[Job])
            if (activeSessionTokens[camera.id] != sessionToken) return@launch
            val state = _uiState.value.streamStateFor(camera.id)
            if ((state as? StreamState.Live)?.firstFrameMs != null || earlyFirstFrames.containsKey(camera.id)) return@launch
            webRtcEngine.closeSessionIfMatch(camera.id, sessionToken)
            handleWebRtcDrop(camera, sessionToken, "Camera connected but sent no video.")
        }
        startupTimeoutJobs.put(camera.id, job)?.cancel()
    }

    private fun handleWebRtcDrop(
        camera: NestCamera,
        sessionToken: Long,
        reason: String,
    ) {
        if (activeSessionTokens[camera.id] != sessionToken) return
        DiagnosticLog.log("Stream", "${camera.id} WebRTC dropped: $reason")

        if (!isAppInForeground) {
            pausedCameraIdsForSleep = pausedCameraIdsForSleep + camera.id
            webRtcEngine.closeSessionIfMatch(camera.id, sessionToken)
            stopRemoteSession(camera.id)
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
            stopRemoteSession(camera.id)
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
            DiagnosticLog.log("Stream", "${camera.id} SDM returned RTSP URL in ${negotiated.signalingMs} ms")
            negotiated.streamExtensionToken?.let { remoteSessions[camera.id] = RemoteSession(camera.id, StreamProtocol.RTSP, it) }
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
                    firstFrameMs = earlyFirstFrames.remove(camera.id),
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
            stopRemoteSession(camera.id)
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
        DiagnosticLog.log(
            "Stream",
            "${camera.id} ${protocol.name} start failed: ${httpCode?.let { "HTTP $it " } ?: ""}${error.javaClass.simpleName}: ${error.message}",
        )
        if (reportIfReauthRequired(error)) {
            updateCameraStreamState(camera.id, StreamState.Idle)
            return
        }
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
                if (isRateLimited) {
                    val until = SystemClock.elapsedRealtime() + delayMs
                    if (until > rateLimitedUntilElapsedMs) rateLimitedUntilElapsedMs = until
                }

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
        if (current is StreamState.Negotiating) {
            // Video can decode before the state moves to Live; the Live transition picks this up.
            val start = explicitStartElapsed ?: startTimestamps[cameraId] ?: now
            earlyFirstFrames[cameraId] = now - start
            return
        }
        if (current is StreamState.Live && current.firstFrameMs == null) {
            val recordedStart = explicitStartElapsed ?: startTimestamps[cameraId]
            val start = recordedStart ?: (now - current.signalingMs)
            val totalTtff = (now - start).coerceAtLeast(current.signalingMs)
            updateCameraStreamState(cameraId, current.copy(firstFrameMs = totalTtff))
            DiagnosticLog.log("Stream", "$cameraId first frame at $totalTtff ms (${current.protocol.name})")
            viewModelScope.launch(ioDispatcher) {
                // A diagnostic figure; sign-out can clear the cache mid-write, and that must not
                // crash the app.
                try {
                    cameraRepository.recordMeasuredLatency(cameraId, totalTtff)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DiagnosticLog.log("Stream", "$cameraId latency not saved: ${e.javaClass.simpleName}")
                }
            }
            if (current.protocol == StreamProtocol.WEB_RTC) {
                scheduleWebRtcSnapshots(cameraId)
            }
        }
    }

    private fun loadSnapshots(cameraIds: List<String>) {
        val store = snapshotStore ?: return
        val toLoad = cameraIds.filter { requestedSnapshots.add(it) }
        if (toLoad.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            val loaded = toLoad.mapNotNull { id ->
                store.load(id)?.let { bytes -> decodeSnapshot(bytes)?.let { id to it } }
            }
            if (loaded.isNotEmpty()) {
                // A frame captured while loading is newer than the one on disk, so keep it.
                _uiState.update { state -> state.copy(snapshots = loaded.toMap() + state.snapshots) }
            }
        }
    }

    /**
     * Saves a frame from a live camera as its placeholder. WebRTC frames come from the engine;
     * RTSP frames come from the on-screen player, because ExoPlayer has no frames without a surface.
     */
    fun onSnapshotCaptured(cameraId: String, jpeg: ByteArray) {
        val image = decodeSnapshot(jpeg) ?: return
        _uiState.update { it.copy(snapshots = it.snapshots + (cameraId to image)) }
        val store = snapshotStore ?: return
        viewModelScope.launch(ioDispatcher) {
            runCatching { store.save(cameraId, jpeg) }
        }
    }

    // A few seconds in, the picture has settled; after that, refresh occasionally so the
    // placeholder stays close to what the camera sees now.
    private fun scheduleWebRtcSnapshots(cameraId: String) {
        snapshotJobs.remove(cameraId)?.cancel()
        snapshotJobs[cameraId] = viewModelScope.launch {
            delay(SNAPSHOT_FIRST_DELAY_MS)
            while (isActive) {
                val live = _uiState.value.streamStateFor(cameraId) as? StreamState.Live ?: break
                if (live.protocol != StreamProtocol.WEB_RTC) break
                webRtcEngine.captureSnapshot(cameraId)?.let { onSnapshotCaptured(cameraId, it) }
                delay(SNAPSHOT_INTERVAL_MS)
            }
        }
    }

    private fun decodeSnapshot(jpeg: ByteArray): ImageBitmap? =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap()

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
        snapshotJobs.values.forEach { it.cancel() }
        snapshotJobs.clear()
        activeSessionTokens.clear()

        webRtcEngine.closeAllSessions()
        rtspPlayerManager.release()
        _activeExoPlayers.value = emptyMap()
        _uiState.update { it.copy(streamStates = emptyMap()) }

        stopAllRemoteSessions()
    }

    private fun teardownAllCamerasInternal() {
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        startupTimeoutJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.clear()
        extendJobs.values.forEach { it.cancel() }
        extendJobs.clear()
        snapshotJobs.values.forEach { it.cancel() }
        snapshotJobs.clear()
        activeSessionTokens.clear()
        webRtcEngine.closeAllSessions()
        rtspPlayerManager.release()
        _activeExoPlayers.value = emptyMap()
        stopAllRemoteSessions()
    }

    private fun teardownCameraInternal(cameraId: String) {
        rateLimitRetryJobs.remove(cameraId)?.cancel()
        startupTimeoutJobs.remove(cameraId)?.cancel()
        extendJobs.remove(cameraId)?.cancel()
        snapshotJobs.remove(cameraId)?.cancel()
        activeSessionTokens.remove(cameraId)
        earlyFirstFrames.remove(cameraId)
        webRtcEngine.closeSession(cameraId)
        rtspPlayerManager.releaseCamera(cameraId)
        _activeExoPlayers.update { it - cameraId }
        stopRemoteSession(cameraId)
    }

    private fun stopRemoteSession(cameraId: String) {
        remoteSessions.remove(cameraId)?.let(::sendRemoteStopAsync)
    }

    private fun stopAllRemoteSessions() {
        val sessions = remoteSessions.values.toList()
        remoteSessions.clear()
        sessions.forEach(::sendRemoteStopAsync)
    }

    private fun sendRemoteStopAsync(session: RemoteSession) {
        DiagnosticLog.log("Stream", "${session.cameraId} stopping ${session.protocol.name} session")
        viewModelScope.launch(ioDispatcher) {
            when (session.protocol) {
                StreamProtocol.WEB_RTC -> cameraRepository.stopWebRtcStream(session.cameraId, session.id)
                StreamProtocol.RTSP -> cameraRepository.stopRtspStream(session.cameraId, session.id)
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

    fun updateDoorbellAlertsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefsStore.updateDoorbellAlertsEnabled(enabled)
        }
    }

    private fun syncPushRegistrationIfReady() {
        val state = _uiState.value
        if (state.authStatus != AuthStatus.SIGNED_IN || !pushRegistrar.isPushSignedIn()) {
            return
        }
        val cameraIds = state.cameras.map { it.id }.sorted()
        val alertsEnabled = state.preferences.doorbellAlertsEnabled
        // The camera list re-emits on every latency update; skip writes that change nothing.
        val desired = cameraIds to alertsEnabled
        if (desired == lastSyncedPush) return

        pushSyncJob?.cancel()
        pushSyncJob = viewModelScope.launch(ioDispatcher) {
            pushRegistrar.syncRegistration(
                cameraIds = cameraIds,
                alertsEnabled = alertsEnabled,
            ).onSuccess {
                DiagnosticLog.log("Push", "Registered ${cameraIds.size} camera(s), alerts ${if (alertsEnabled) "on" else "off"}")
                lastSyncedPush = desired
                _uiState.update {
                    it.copy(
                        isPushSynced = true,
                        syncedPushCameraCount = cameraIds.size,
                        pushSyncError = null,
                    )
                }
            }.onFailure { err ->
                DiagnosticLog.log("Push", "Registration failed: ${err.javaClass.simpleName}: ${err.message}")
                _uiState.update {
                    it.copy(
                        isPushSynced = false,
                        pushSyncError = err.localizedMessage ?: err.message ?: "Push registration failed.",
                    )
                }
            }
        }
    }

    fun signOut() {
        if (_uiState.value.isSigningOut) return
        _uiState.update { it.copy(isSigningOut = true) }
        pushSyncJob?.cancel()
        pushSyncJob = null
        pushLinkJob?.cancel()
        pushLinkJob = null
        lastSyncedPush = null
        pendingDoorbellLaunch = null
        priorityWaitJob?.cancel()
        priorityCameraId = null
        deferredStarts.clear()
        rateLimitRetryJobs.values.forEach { it.cancel() }
        rateLimitRetryJobs.clear()
        rateLimitRetryCounts.clear()
        val jobEntries = streamJobs.entries.toList()
        streamJobs.clear()
        startupTimeoutJobs.values.forEach { it.cancel() }
        startupTimeoutJobs.clear()
        pausedCameraIdsForSleep = emptySet()
        viewModelScope.launch {
            withContext(NonCancellable) {
                jobEntries.forEach { (_, job) -> job.cancelAndJoin() }
                teardownAllCamerasInternal()
                withTimeoutOrNull(2_500L) {
                    pushRegistrar.unregisterCurrentDevice()
                }
                oAuthManager.signOutFirebase()
                cameraRepository.clearAllLocalData()
                snapshotStore?.let { store -> withContext(ioDispatcher) { store.clear() } }
            }
            autoConnectAttempted = false
            requestedSnapshots.clear()
            _uiState.update {
                it.copy(
                    authStatus = AuthStatus.SIGNED_OUT,
                    isSigningOut = false,
                    pendingPartnerAuthUri = null,
                    isCheckingCredential = false,
                    cameras = emptyList(),
                    streamStates = emptyMap(),
                    snapshots = emptyMap(),
                    verifiedAccountEmail = null,
                    tokenExpiresAtEpochMs = null,
                    authError = null,
                    isPushSynced = false,
                    syncedPushCameraCount = 0,
                    pushSyncError = null,
                )
            }
        }
    }

    override fun onCleared() {
        pushSyncJob?.cancel()
        priorityWaitJob?.cancel()
        snapshotJobs.values.forEach { it.cancel() }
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
                pushRegistrar = app.pushRegistrationRepository,
                snapshotStore = app.snapshotStore,
            ) as T
        }
    }

    companion object {
        // A retry tears down a stream that may be seconds from its first frame and spends another
        // SDM command against the per-device rate limit, so this must exceed the slowest camera's
        // normal startup. The diagnostics overlay shows each camera's measured time to first frame.
        private const val DEFAULT_STREAM_FIRST_FRAME_TIMEOUT_MS = 15_000L
        private const val DEFAULT_STREAM_STAGGER_MS = 250L
        // SDM documents per-minute command quotas, so seconds-long backoff only spends more of
        // the quota; wait long enough for it to recover.
        private const val DEFAULT_RATE_LIMIT_BASE_DELAY_MS = 5_000L

        // A working camera sends video within about 1 s of connecting; the slowest of 63 starts
        // in a day's diagnostic log took 4.2 s. A silent camera took 6 to 10 s to hang up.
        private const val DEFAULT_CONNECTED_NO_VIDEO_TIMEOUT_MS = 5_000L

        // Five tries fill SDM's limit of 5 commands a minute per device:
        // https://developers.google.com/nest/device-access/project/limits
        private const val MAX_STREAM_AUTO_RETRIES = 4
        private const val MAX_RATE_LIMIT_RETRIES = 3
        private const val SNAPSHOT_FIRST_DELAY_MS = 2_000L

        // Long enough for a doorbell to connect alone, short enough that other cameras are not
        // noticeably late if it is slow.
        private const val PRIORITY_HEAD_START_MS = 8_000L
        private const val SNAPSHOT_INTERVAL_MS = 30_000L
    }
}

