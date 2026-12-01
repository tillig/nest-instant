package com.example

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.example.data.auth.NestOAuthManager
import com.example.ui.screens.CameraDashboardScreen
import com.example.ui.screens.ConnectScreen
import com.example.ui.screens.LiveFocusScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.NestInstantTheme
import com.example.ui.viewmodel.AuthStatus
import com.example.ui.viewmodel.NestInstantViewModel
import kotlinx.serialization.Serializable

@Serializable
object RouteConnect

@Serializable
object RouteDashboard

@Serializable
data class RouteFocus(val cameraId: String)

@Serializable
object RouteSettings

class MainActivity : ComponentActivity() {

    private val viewModel: NestInstantViewModel by viewModels {
        NestInstantViewModel.Factory(application as NestInstantApp)
    }

    private var inPipMode by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            NestInstantTheme {
                NestInstantRoot(
                    viewModel = viewModel,
                    isInPictureInPictureMode = inPipMode,
                    onConnectClick = { viewModel.launchNestConnect(this) },
                    onBrowserDirectClick = { viewModel.launchBrowserDirectConnect(this) },
                    onAttemptSilentCheck = { viewModel.attemptSilentCredentialCheck(this) },
                    onSignOut = { viewModel.signOut(this) },
                    onEnterPip = { enterVideoPipMode() },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.warmupBrowser(this)
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        viewModel.unbindBrowser(this)
        viewModel.onAppBackgrounded(
            isChangingConfigurations = isChangingConfigurations,
            isInPipMode = inPipMode,
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode = isInPictureInPictureMode
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data = intent?.data
        if (data != null && data.toString().startsWith(NestOAuthManager.REDIRECT_URI)) {
            viewModel.handleOAuthRedirect(data)
            return
        }
        if (intent?.action == com.example.notifications.DoorbellNotificationHelper.ACTION_INSTANT_DOORBELL) {
            val targetCameraId = intent.getStringExtra(
                com.example.notifications.DoorbellNotificationHelper.EXTRA_CAMERA_ID
            )
            viewModel.triggerInstantDoorbellLaunch(targetCameraId)
        }
    }

    private fun enterVideoPipMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            enterPictureInPictureMode(params)
        }
    }
}

@Composable
private fun NestInstantRoot(
    viewModel: NestInstantViewModel,
    isInPictureInPictureMode: Boolean,
    onConnectClick: () -> Unit,
    onBrowserDirectClick: () -> Unit,
    onAttemptSilentCheck: () -> Unit,
    onSignOut: () -> Unit,
    onEnterPip: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val exoPlayers by viewModel.activeExoPlayers.collectAsStateWithLifecycle()
    val navController = rememberNavController()

    when (uiState.authStatus) {
        AuthStatus.CHECKING -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }

        AuthStatus.SIGNED_OUT, AuthStatus.EXCHANGING_CODE -> {
            LaunchedEffect(uiState.authStatus, uiState.configStatus.isReadyForOAuth) {
                if (uiState.authStatus == AuthStatus.SIGNED_OUT && uiState.configStatus.isReadyForOAuth) {
                    onAttemptSilentCheck()
                }
            }
            ConnectScreen(
                configStatus = uiState.configStatus,
                authStatus = uiState.authStatus,
                isCheckingCredential = uiState.isCheckingCredential,
                verifiedAccountEmail = uiState.verifiedAccountEmail,
                authError = uiState.authError,
                onConnectClick = onConnectClick,
                onBrowserDirectClick = onBrowserDirectClick,
            )
        }

        AuthStatus.SIGNED_IN -> {
            LaunchedEffect(uiState.instantDoorbellPendingCameraId) {
                val targetId = uiState.instantDoorbellPendingCameraId
                if (targetId != null) {
                    viewModel.consumeInstantDoorbellNavigation()
                    navController.navigate(RouteFocus(targetId)) {
                        launchSingleTop = true
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = RouteDashboard,
            ) {
                composable<RouteDashboard> {
                    CameraDashboardScreen(
                        uiState = uiState,
                        exoPlayers = exoPlayers,
                        webRtcEngine = viewModel.webRtcEngine,
                        onRefreshCameras = { viewModel.refreshCameras(silent = false) },
                        onStartStream = { viewModel.startStream(it) },
                        onToggleMute = { viewModel.toggleAudioMute(it) },
                        onSetTwoWayMic = { camId, enabled -> viewModel.setTwoWayMicEnabled(camId, enabled) },
                        onFirstWebRtcFrame = { viewModel.onFirstVideoFrameRendered(it) },
                        onPinCamera = { viewModel.pinDoorbellCamera(it) },
                        onOpenFocus = { camId ->
                            navController.navigate(RouteFocus(camId)) {
                                launchSingleTop = true
                            }
                        },
                        onEnterPip = onEnterPip,
                        onOpenSettings = {
                            navController.navigate(RouteSettings) {
                                launchSingleTop = true
                            }
                        },
                        onNotificationPromptShown = viewModel::markNotificationPromptShown,
                    )
                }

                composable<RouteFocus> { backStackEntry ->
                    val route: RouteFocus = backStackEntry.toRoute()
                    LiveFocusScreen(
                        cameraId = route.cameraId,
                        uiState = uiState,
                        exoPlayers = exoPlayers,
                        webRtcEngine = viewModel.webRtcEngine,
                        isInPictureInPictureMode = isInPictureInPictureMode,
                        onEnsureStream = { viewModel.ensureCameraStreaming(it) },
                        onReconnectCamera = { viewModel.startStream(it, forceRestart = true) },
                        onToggleMute = { viewModel.toggleAudioMute(it) },
                        onSetTwoWayMic = { camId, enabled -> viewModel.setTwoWayMicEnabled(camId, enabled) },
                        onFirstWebRtcFrame = { viewModel.onFirstVideoFrameRendered(it) },
                        onEnterPip = onEnterPip,
                        onBack = { navController.popBackStack() },
                    )
                }

                composable<RouteSettings> {
                    SettingsScreen(
                        uiState = uiState,
                        onPreferWebRtcChanged = viewModel::updatePreferWebRtc,
                        onMuteOnStartChanged = viewModel::updateMuteOnStart,
                        onRtspBufferChanged = viewModel::updateRtspBufferMs,
                        onShowStreamingDiagnosticsChanged = viewModel::updateShowStreamingDiagnostics,
                        onPubSubSubscriptionChanged = viewModel::updatePubSubSubscription,
                        onPubSubMonitorEnabledChanged = viewModel::updatePubSubMonitorEnabled,
                        onTestPubSubConnection = viewModel::testPubSubConnection,
                        onSignOut = onSignOut,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }
    }
}
