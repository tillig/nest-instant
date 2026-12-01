package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.text.font.FontWeight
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
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "NestInstant",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        LiveStatusPill(
                            streamStates = uiState.streamStates,
                            showDiagnostics = uiState.preferences.showStreamingDiagnostics,
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRefreshCameras,
                        enabled = !uiState.isRefreshingDevices,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("refresh_cameras_button"),
                    ) {
                        if (uiState.isRefreshingDevices) {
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
                    isRefreshing = uiState.isRefreshingDevices,
                    onRefresh = onRefreshCameras,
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
private fun LiveStatusPill(
    streamStates: Map<String, StreamState>,
    showDiagnostics: Boolean,
) {
    val liveStreams = streamStates.values.filterIsInstance<StreamState.Live>()
    val negotiatingCount = streamStates.values.count { it is StreamState.Negotiating }
    val errorCount = streamStates.values.count { it is StreamState.Error }

    val (label, dotColor, bgColor) = when {
        liveStreams.isNotEmpty() -> {
            val base = if (liveStreams.size > 1) "${liveStreams.size} LIVE" else "LIVE"
            val text = if (showDiagnostics) {
                val fastestMs = liveStreams.mapNotNull { it.firstFrameMs }.minOrNull()
                if (fastestMs != null) "$base · ${fastestMs}ms" else base
            } else {
                base
            }
            Triple(
                text,
                MaterialTheme.colorScheme.tertiary,
                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f),
            )
        }
        negotiatingCount > 0 -> Triple(
            "CONNECTING",
            MaterialTheme.colorScheme.secondary,
            MaterialTheme.colorScheme.secondary.copy(alpha = 0.16f),
        )
        errorCount > 0 -> Triple(
            "RETRY",
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
        )
        else -> Triple(
            "STANDBY",
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.surfaceVariant,
        )
    }

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(999.dp),
        modifier = Modifier.testTag("dashboard_status_pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(dotColor, CircleShape),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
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
        Box(
            modifier = Modifier
                .size(72.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.VideocamOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(34.dp),
            )
        }
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = if (isRefreshing) "Discovering Nest cameras…" else "No Nest cameras found",
            style = MaterialTheme.typography.headlineSmall,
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
            modifier = Modifier
                .height(48.dp)
                .testTag("empty_refresh_cameras_button"),
        ) {
            Icon(imageVector = Icons.Rounded.Refresh, contentDescription = null)
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = "Sync Cameras")
        }
    }
}
