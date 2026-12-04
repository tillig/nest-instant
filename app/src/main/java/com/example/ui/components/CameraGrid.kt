package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Battery1Bar
import androidx.compose.material.icons.rounded.Battery2Bar
import androidx.compose.material.icons.rounded.Battery3Bar
import androidx.compose.material.icons.rounded.Battery4Bar
import androidx.compose.material.icons.rounded.Battery5Bar
import androidx.compose.material.icons.rounded.Battery6Bar
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Doorbell
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Card
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import com.example.R
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.streaming.WebRtcEngine

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraGrid(
    cameras: List<NestCamera>,
    streamStates: Map<String, StreamState>,
    exoPlayers: Map<String, ExoPlayer>,
    webRtcEngine: WebRtcEngine,
    deviceSyncError: String?,
    onStartStream: (NestCamera) -> Unit,
    onToggleMute: (String) -> Unit,
    onToggleTwoWayMic: (String, Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onPinCamera: (String) -> Unit,
    onEnterPip: () -> Unit,
    onExpandFocus: (NestCamera) -> Unit,
    modifier: Modifier = Modifier,
    showStreamingDiagnostics: Boolean = false,
    isRefreshing: Boolean = false,
    onRefresh: () -> Unit = {},
    snapshots: Map<String, ImageBitmap> = emptyMap(),
    onSnapshotCaptured: (String, ByteArray) -> Unit = { _, _ -> },
) {
    val primaryCamera = cameras.firstOrNull()
    val gridCameras = if (cameras.size > 1) cameras.drop(1) else emptyList()
    val pullToRefreshState = rememberPullToRefreshState()

    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        state = pullToRefreshState,
        contentAlignment = Alignment.TopCenter,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = pullToRefreshState,
                isRefreshing = isRefreshing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .testTag("camera_grid_refresh_indicator"),
            )
        },
        modifier = modifier
            .fillMaxSize()
            .testTag("camera_grid_pull_to_refresh"),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .widthIn(max = 1200.dp)
                .fillMaxSize(),
        ) {
            val columns = when {
                maxWidth >= 1020.dp -> 3
                maxWidth >= 640.dp -> 2
                else -> 1
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("camera_grid"),
            ) {
                if (!deviceSyncError.isNullOrBlank()) {
                    item(span = { GridItemSpan(columns) }) {
                        SyncErrorBanner(message = deviceSyncError)
                    }
                }

                if (primaryCamera != null) {
                    item(
                        key = "priority_${primaryCamera.id}",
                        span = { GridItemSpan(columns) },
                    ) {
                        PriorityCameraCard(
                            camera = primaryCamera,
                            streamState = streamStates[primaryCamera.id] ?: StreamState.Idle,
                            exoPlayer = exoPlayers[primaryCamera.id],
                            webRtcEngine = webRtcEngine,
                            showStreamingDiagnostics = showStreamingDiagnostics,
                            snapshot = snapshots[primaryCamera.id],
                            onSnapshotCaptured = { onSnapshotCaptured(primaryCamera.id, it) },
                            onStartStream = { onStartStream(primaryCamera) },
                            onToggleMute = { onToggleMute(primaryCamera.id) },
                            onToggleTwoWayMic = { active -> onToggleTwoWayMic(primaryCamera.id, active) },
                            onFirstWebRtcFrame = onFirstWebRtcFrame,
                            onPinCamera = { onPinCamera(primaryCamera.id) },
                            onEnterPip = onEnterPip,
                            onExpandFocus = { onExpandFocus(primaryCamera) },
                        )
                    }
                }

                if (gridCameras.isNotEmpty()) {
                    item(span = { GridItemSpan(columns) }) {
                        Text(
                            text = "All cameras",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }

                    items(
                        items = gridCameras,
                        key = { it.id },
                    ) { camera ->
                        CameraGridItemCard(
                            camera = camera,
                            streamState = streamStates[camera.id] ?: StreamState.Idle,
                            exoPlayer = exoPlayers[camera.id],
                            webRtcEngine = webRtcEngine,
                            showStreamingDiagnostics = showStreamingDiagnostics,
                            snapshot = snapshots[camera.id],
                            onSnapshotCaptured = { onSnapshotCaptured(camera.id, it) },
                            onStartStream = { onStartStream(camera) },
                            onToggleMute = { onToggleMute(camera.id) },
                            onToggleTwoWayMic = { active -> onToggleTwoWayMic(camera.id, active) },
                            onFirstWebRtcFrame = onFirstWebRtcFrame,
                            onPinCamera = { onPinCamera(camera.id) },
                            onEnterPip = onEnterPip,
                            onExpandFocus = { onExpandFocus(camera) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PriorityCameraCard(
    camera: NestCamera,
    streamState: StreamState,
    exoPlayer: ExoPlayer?,
    webRtcEngine: WebRtcEngine,
    showStreamingDiagnostics: Boolean,
    snapshot: ImageBitmap?,
    onSnapshotCaptured: (ByteArray) -> Unit,
    onStartStream: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleTwoWayMic: (Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onPinCamera: () -> Unit,
    onEnterPip: () -> Unit,
    onExpandFocus: () -> Unit,
) {
    val isLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val activeLive = streamState as? StreamState.Live

    ElevatedCard(
        onClick = {
            if (isLive || isNegotiating) onExpandFocus() else onStartStream()
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("camera_card_${camera.id}"),
    ) {
        Column {
            CameraVideoViewport(
                camera = camera,
                streamState = streamState,
                exoPlayer = exoPlayer,
                webRtcEngine = webRtcEngine,
                isLive = isLive,
                isNegotiating = isNegotiating,
                activeLive = activeLive,
                showStreamingDiagnostics = showStreamingDiagnostics,
                snapshot = snapshot,
                onSnapshotCaptured = onSnapshotCaptured,
                badgePadding = 12.dp,
                onFirstWebRtcFrame = onFirstWebRtcFrame,
                onStartStream = onStartStream,
                onExpandFocus = onExpandFocus,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CameraCardHeaderRow(
                    camera = camera,
                    titleStyle = MaterialTheme.typography.titleLarge,
                    subtitle = camera.roomName,
                )

                if (isLive && activeLive != null) {
                    CameraLiveControlBar(
                        camera = camera,
                        activeLive = activeLive,
                        showPinButton = false,
                        onToggleMute = onToggleMute,
                        onToggleTwoWayMic = onToggleTwoWayMic,
                        onEnterPip = onEnterPip,
                        onPinCamera = onPinCamera,
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraGridItemCard(
    camera: NestCamera,
    streamState: StreamState,
    exoPlayer: ExoPlayer?,
    webRtcEngine: WebRtcEngine,
    showStreamingDiagnostics: Boolean,
    snapshot: ImageBitmap?,
    onSnapshotCaptured: (ByteArray) -> Unit,
    onStartStream: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleTwoWayMic: (Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onPinCamera: () -> Unit,
    onEnterPip: () -> Unit,
    onExpandFocus: () -> Unit,
) {
    val isLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val activeLive = streamState as? StreamState.Live

    Card(
        onClick = {
            if (isLive || isNegotiating) onExpandFocus() else onStartStream()
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("camera_card_${camera.id}"),
    ) {
        Column {
            CameraVideoViewport(
                camera = camera,
                streamState = streamState,
                exoPlayer = exoPlayer,
                webRtcEngine = webRtcEngine,
                isLive = isLive,
                isNegotiating = isNegotiating,
                activeLive = activeLive,
                showStreamingDiagnostics = showStreamingDiagnostics,
                snapshot = snapshot,
                onSnapshotCaptured = onSnapshotCaptured,
                badgePadding = 10.dp,
                onFirstWebRtcFrame = onFirstWebRtcFrame,
                onStartStream = onStartStream,
                onExpandFocus = onExpandFocus,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val subtitle = if (showStreamingDiagnostics && camera.lastLatencyMs != null) {
                    "${camera.roomName} · ${camera.lastLatencyMs}ms"
                } else {
                    camera.roomName
                }

                CameraCardHeaderRow(
                    camera = camera,
                    titleStyle = MaterialTheme.typography.titleMedium,
                    subtitle = subtitle,
                )

                if (isLive && activeLive != null) {
                    CameraLiveControlBar(
                        camera = camera,
                        activeLive = activeLive,
                        showPinButton = true,
                        onToggleMute = onToggleMute,
                        onToggleTwoWayMic = onToggleTwoWayMic,
                        onEnterPip = onEnterPip,
                        onPinCamera = onPinCamera,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PinCameraButton(
                            cameraId = camera.id,
                            onPinCamera = onPinCamera,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraVideoViewport(
    camera: NestCamera,
    streamState: StreamState,
    exoPlayer: ExoPlayer?,
    webRtcEngine: WebRtcEngine,
    isLive: Boolean,
    isNegotiating: Boolean,
    activeLive: StreamState.Live?,
    showStreamingDiagnostics: Boolean,
    snapshot: ImageBitmap?,
    onSnapshotCaptured: (ByteArray) -> Unit,
    badgePadding: androidx.compose.ui.unit.Dp,
    onFirstWebRtcFrame: (String) -> Unit,
    onStartStream: () -> Unit,
    onExpandFocus: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(MaterialTheme.shapes.medium.copy(bottomStart = CornerSize(0.dp), bottomEnd = CornerSize(0.dp))),
    ) {
        LiveVideoSurface(
            camera = camera,
            streamState = streamState,
            webRtcEngine = webRtcEngine,
            exoPlayer = exoPlayer,
            onFirstWebRtcFrame = onFirstWebRtcFrame,
            onRetryStream = onStartStream,
            snapshot = snapshot,
            onSnapshotCaptured = onSnapshotCaptured,
            modifier = Modifier.fillMaxSize(),
        )

        // Overlay tap target above native SurfaceView/PlayerView so clicking live video opens Full Screen
        if (isLive || isNegotiating) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = stringResource(R.string.cd_fullscreen),
                        onClick = onExpandFocus,
                    )
                    .testTag("video_tap_${camera.id}"),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(badgePadding)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val isActualDoorbell = camera.type == CameraDeviceType.DOORBELL
            val deviceLabel = when {
                isActualDoorbell && camera.isPinnedDoorbell -> "Pinned · Doorbell"
                camera.isPinnedDoorbell -> "Pinned · Camera"
                isActualDoorbell -> "Doorbell"
                else -> "Camera"
            }
            DeviceBadgePill(
                isDoorbell = isActualDoorbell,
                label = deviceLabel,
                cameraId = camera.id,
            )
            if (camera.isOffline && !isLive) {
                OfflineBadgePill(cameraId = camera.id)
            } else {
                ProtocolLatencyBadge(
                    camera = camera,
                    isLive = isLive,
                    isNegotiating = isNegotiating,
                    activeLive = activeLive,
                    showStreamingDiagnostics = showStreamingDiagnostics,
                )
            }
        }
    }
}

@Composable
private fun CameraCardHeaderRow(
    camera: NestCamera,
    titleStyle: androidx.compose.ui.text.TextStyle,
    subtitle: String,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = camera.displayName,
            style = titleStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            camera.batteryPercent?.let { percent ->
                BatteryBadgePill(
                    cameraId = camera.id,
                    batteryPercent = percent,
                    isCharging = camera.isBatteryCharging,
                )
            }
        }
    }
}

@Composable
private fun CameraLiveControlBar(
    camera: NestCamera,
    activeLive: StreamState.Live,
    showPinButton: Boolean,
    onToggleMute: () -> Unit,
    onToggleTwoWayMic: (Boolean) -> Unit,
    onEnterPip: () -> Unit,
    onPinCamera: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconButton(
            onClick = onToggleMute,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("mute_toggle_button_${camera.id}"),
        ) {
            Icon(
                imageVector = if (activeLive.isAudioMuted) {
                    Icons.AutoMirrored.Rounded.VolumeOff
                } else {
                    Icons.AutoMirrored.Rounded.VolumeUp
                },
                contentDescription = stringResource(R.string.cd_mute_audio),
            )
        }

        if (camera.supportsTwoWayAudio && activeLive.protocol == StreamProtocol.WEB_RTC) {
            val micOn = activeLive.isTwoWayMicActive
            FilledTonalIconToggleButton(
                checked = micOn,
                onCheckedChange = { onToggleTwoWayMic(micOn) },
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("two_way_mic_button_${camera.id}"),
            ) {
                Icon(
                    imageVector = if (micOn) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    contentDescription = stringResource(R.string.cd_two_way_talk),
                )
            }
        }

        FilledTonalIconButton(
            onClick = onEnterPip,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag("pip_button_${camera.id}"),
        ) {
            Icon(
                imageVector = Icons.Rounded.PictureInPictureAlt,
                contentDescription = stringResource(R.string.cd_pip),
            )
        }

        if (showPinButton) {
            Spacer(modifier = Modifier.weight(1f))
            PinCameraButton(
                cameraId = camera.id,
                onPinCamera = onPinCamera,
            )
        }
    }
}

@Composable
private fun PinCameraButton(
    cameraId: String,
    onPinCamera: () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onPinCamera,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag("pin_camera_$cameraId"),
    ) {
        Icon(
            imageVector = Icons.Rounded.PushPin,
            contentDescription = stringResource(R.string.cd_pin_doorbell),
        )
    }
}

// Badges sit on video, so they use a fixed scrim like the system's own video overlays rather
// than theme colors that can vanish against the picture.
@Composable
private fun VideoBadge(
    label: String,
    testTag: String,
    leading: @Composable () -> Unit = {},
) {
    Surface(
        color = Color.Black.copy(alpha = 0.6f),
        contentColor = Color.White,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            leading()
            Text(text = label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun DeviceBadgePill(
    isDoorbell: Boolean,
    label: String,
    cameraId: String,
) {
    VideoBadge(label = label, testTag = "device_badge_$cameraId") {
        Icon(
            imageVector = if (isDoorbell) Icons.Rounded.Doorbell else Icons.Rounded.Videocam,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun ProtocolLatencyBadge(
    camera: NestCamera,
    isLive: Boolean,
    isNegotiating: Boolean,
    activeLive: StreamState.Live?,
    showStreamingDiagnostics: Boolean,
) {
    val badgeText: String? = if (showStreamingDiagnostics) {
        when {
            isLive && activeLive != null -> {
                val proto = if (activeLive.protocol == StreamProtocol.WEB_RTC) "WebRTC" else "RTSP"
                val ms = activeLive.firstFrameMs?.let { " · ${it}ms" } ?: ""
                "$proto$ms"
            }
            isNegotiating -> "Connecting"
            camera.lastLatencyMs != null -> "Last ${camera.lastLatencyMs}ms"
            else -> null
        }
    } else {
        when {
            isLive -> "Live"
            isNegotiating -> "Connecting"
            else -> null
        }
    }

    if (badgeText == null) return

    VideoBadge(label = badgeText, testTag = "status_badge_${camera.id}") {
        if (isLive) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(LiveIndicatorGreen, CircleShape),
            )
        }
    }
}

// Green means the stream is working. It is a status signal, not decoration, so it does not
// follow the theme; red is reserved for stopped or failed.
internal val LiveIndicatorGreen = Color(0xFF34A853)

@Composable
private fun OfflineBadgePill(cameraId: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.testTag("offline_badge_$cameraId"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudOff,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(text = "Offline", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun BatteryBadgePill(
    cameraId: String,
    batteryPercent: Int,
    isCharging: Boolean,
) {
    val clampedPercent = batteryPercent.coerceIn(0, 100)
    val icon = when {
        isCharging -> Icons.Rounded.BatteryChargingFull
        clampedPercent >= 95 -> Icons.Rounded.BatteryFull
        clampedPercent >= 80 -> Icons.Rounded.Battery6Bar
        clampedPercent >= 65 -> Icons.Rounded.Battery5Bar
        clampedPercent >= 50 -> Icons.Rounded.Battery4Bar
        clampedPercent >= 35 -> Icons.Rounded.Battery3Bar
        clampedPercent >= 20 -> Icons.Rounded.Battery2Bar
        clampedPercent > 15 -> Icons.Rounded.Battery1Bar
        else -> Icons.Rounded.BatteryAlert
    }
    val tint = when {
        clampedPercent <= 15 && !isCharging -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val accessibilityLabel = if (isCharging) {
        "Battery charging, $clampedPercent percent"
    } else {
        "Battery level $clampedPercent percent"
    }

    Row(
        modifier = Modifier.testTag("battery_badge_$cameraId"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = accessibilityLabel,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = "$clampedPercent%",
            style = MaterialTheme.typography.labelMedium,
            color = tint,
        )
    }
}

@Composable
private fun SyncErrorBanner(message: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(16.dp),
        )
    }
}
