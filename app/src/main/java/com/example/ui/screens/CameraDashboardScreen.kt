package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.ExoPlayer
import com.example.R
import com.example.data.model.NestCamera
import com.example.data.model.StreamState
import com.example.streaming.WebRtcEngine
import com.example.ui.components.CameraGrid
import com.example.ui.viewmodel.NestInstantUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraDashboardScreen(
    uiState: NestInstantUiState,
    exoPlayers: Map<String, ExoPlayer>,
    webRtcEngine: WebRtcEngine,
    onRefreshCameras: () -> Unit,
    onStartStream: (NestCamera) -> Unit,
    onToggleMute: (String) -> Unit,
    onSetTwoWayMic: (String, Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onPinCamera: (String) -> Unit,
    onOpenFocus: (String) -> Unit,
    onEnterPip: () -> Unit,
    onOpenSettings: () -> Unit,
    onNotificationPromptShown: () -> Unit = {},
    onSnapshotCaptured: (String, ByteArray) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var pendingMicCameraId by remember { mutableStateOf<String?>(null) }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val camId = pendingMicCameraId
        pendingMicCameraId = null
        if (granted && camId != null) {
            onSetTwoWayMic(camId, true)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onNotificationPromptShown()
    }

    LaunchedEffect(uiState.preferences.notificationPromptShown) {
        if (!uiState.preferences.notificationPromptShown &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                onNotificationPromptShown()
            } else {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(text = "NestInstant") },
                actions = {
                    IconButton(
                        onClick = onRefreshCameras,
                        enabled = !uiState.isUserRefreshing,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("refresh_cameras_button"),
                    ) {
                        if (uiState.isUserRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_refresh_devices),
                            )
                        }
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("open_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = stringResource(R.string.cd_settings),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (uiState.cameras.isEmpty()) {
                EmptyCamerasView(
                    isRefreshing = uiState.isRefreshingDevices,
                    syncError = uiState.deviceSyncError,
                    onRefresh = onRefreshCameras,
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxSize()
                        .padding(24.dp),
                )
            } else {
                CameraGrid(
                    cameras = uiState.cameras,
                    streamStates = uiState.streamStates,
                    exoPlayers = exoPlayers,
                    webRtcEngine = webRtcEngine,
                    deviceSyncError = uiState.deviceSyncError,
                    showStreamingDiagnostics = uiState.preferences.showStreamingDiagnostics,
                    isRefreshing = uiState.isUserRefreshing,
                    onRefresh = onRefreshCameras,
                    snapshots = uiState.snapshots,
                    onSnapshotCaptured = onSnapshotCaptured,
                    onStartStream = onStartStream,
                    onToggleMute = onToggleMute,
                    onToggleTwoWayMic = { cameraId, currentlyActive ->
                        if (currentlyActive) {
                            onSetTwoWayMic(cameraId, false)
                        } else {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                onSetTwoWayMic(cameraId, true)
                            } else {
                                pendingMicCameraId = cameraId
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    },
                    onFirstWebRtcFrame = onFirstWebRtcFrame,
                    onPinCamera = onPinCamera,
                    onEnterPip = onEnterPip,
                    onExpandFocus = { camera ->
                        val camState = uiState.streamStateFor(camera.id)
                        if (camState !is StreamState.Live && camState !is StreamState.Negotiating) {
                            onStartStream(camera)
                        }
                        onOpenFocus(camera.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun EmptyCamerasView(
    isRefreshing: Boolean,
    syncError: String?,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.VideocamOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = if (isRefreshing) "Discovering Nest cameras…" else "No Nest cameras found",
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = syncError ?: "Verify that camera and doorbell permissions are enabled in Google Nest Partner Connections.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(
            onClick = onRefresh,
            enabled = !isRefreshing,
            modifier = Modifier.testTag("empty_refresh_cameras_button"),
        ) {
            Text(text = "Refresh")
        }
    }
}
