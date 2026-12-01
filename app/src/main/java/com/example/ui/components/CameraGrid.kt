package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    onStopStream: (String) -> Unit,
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
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                color = MaterialTheme.colorScheme.primary,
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
                            onStartStream = { onStartStream(primaryCamera) },
                            onStopStream = { onStopStream(primaryCamera.id) },
                            onToggleMute = { onToggleMute(primaryCamera.id) },
                            onToggleTwoWayMic = { active -> onToggleTwoWayMic(primaryCamera.id, active) },
                            onFirstWebRtcFrame = onFirstWebRtcFrame,
                            onEnterPip = onEnterPip,
                            onExpandFocus = { onExpandFocus(primaryCamera) },
                        )
                    }
                }

                if (gridCameras.isNotEmpty()) {
                    item(span = { GridItemSpan(columns) }) {
                        Text(
                            text = "ALL CAMERAS (${gridCameras.size})",
                            style = MaterialTheme.typography.labelMedium,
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
                            onStartStream = { onStartStream(camera) },
                            onStopStream = { onStopStream(camera.id) },
                            onToggleMute = { onToggleMute(camera.id) },
                            onToggleTwoWayMic = { active -> onToggleTwoWayMic(camera.id, active) },
                            onFirstWebRtcFrame = onFirstWebRtcFrame,
                            onPinAsDoorbell = { onPinCamera(camera.id) },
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
    onStartStream: () -> Unit,
    onStopStream: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleTwoWayMic: (Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onEnterPip: () -> Unit,
    onExpandFocus: () -> Unit,
) {
    val isLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val activeLive = streamState as? StreamState.Live

    ElevatedCard(
        onClick = { if (!isLive && !isNegotiating) onStartStream() },
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        elevation = CardDefaults.elevatedCardElevation(
            defaultElevation = if (isLive) 6.dp else 2.dp,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("camera_card_${camera.id}"),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)),
            ) {
                LiveVideoSurface(
                    camera = camera,
                    streamState = streamState,
                    webRtcEngine = webRtcEngine,
                    exoPlayer = exoPlayer,
                    onFirstWebRtcFrame = onFirstWebRtcFrame,
                    onRetryStream = onStartStream,
                    modifier = Modifier.fillMaxSize(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .align(Alignment.TopCenter),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeviceBadgePill(
                        isDoorbell = camera.type == CameraDeviceType.DOORBELL || camera.isPinnedDoorbell,
                        label = if (camera.type == CameraDeviceType.DOORBELL || camera.isPinnedDoorbell) {
                            "DOORBELL PRIORITY"
                        } else {
                            "PRIMARY FEED"
                        },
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

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = camera.displayName,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = camera.roomName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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

                    if (isLive) {
                        FilledTonalIconButton(
                            onClick = onStopStream,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("stop_stream_button_${camera.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = "Stop stream",
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalIconButton(
                        onClick = onToggleMute,
                        enabled = isLive,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("mute_toggle_button_${camera.id}"),
                    ) {
                        Icon(
                            imageVector = if (activeLive?.isAudioMuted != false) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = stringResource(R.string.cd_mute_audio),
                        )
                    }

                    if (camera.supportsTwoWayAudio && activeLive?.protocol == StreamProtocol.WEB_RTC) {
                        val micOn = activeLive.isTwoWayMicActive
                        FilledTonalIconButton(
                            onClick = { onToggleTwoWayMic(micOn) },
                            colors = if (micOn) {
                                IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.secondary,
                                    contentColor = MaterialTheme.colorScheme.onSecondary,
                                )
                            } else {
                                IconButtonDefaults.filledTonalIconButtonColors()
                            },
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

                    if (isLive) {
                        FilledTonalIconButton(
                            onClick = onEnterPip,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("pip_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PictureInPictureAlt,
                                contentDescription = stringResource(R.string.cd_pip),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    Button(
                        onClick = {
                            if (!isLive && !isNegotiating) onStartStream()
                            onExpandFocus()
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("instant_focus_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Fullscreen,
                            contentDescription = stringResource(R.string.cd_fullscreen),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = "Instant Focus")
                    }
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
    onStartStream: () -> Unit,
    onStopStream: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleTwoWayMic: (Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onPinAsDoorbell: () -> Unit,
    onExpandFocus: () -> Unit,
) {
    val isLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val activeLive = streamState as? StreamState.Live

    Card(
        onClick = { if (!isLive && !isNegotiating) onStartStream() },
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(
            width = if (isLive) 1.5.dp else 1.dp,
            color = when {
                isLive -> MaterialTheme.colorScheme.primary
                camera.isOffline -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("camera_card_${camera.id}"),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)),
            ) {
                LiveVideoSurface(
                    camera = camera,
                    streamState = streamState,
                    webRtcEngine = webRtcEngine,
                    exoPlayer = exoPlayer,
                    onFirstWebRtcFrame = onFirstWebRtcFrame,
                    onRetryStream = onStartStream,
                    modifier = Modifier.fillMaxSize(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp)
                        .align(Alignment.TopCenter),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeviceBadgePill(
                        isDoorbell = camera.type == CameraDeviceType.DOORBELL,
                        label = if (camera.type == CameraDeviceType.DOORBELL) "DOORBELL" else "CAMERA",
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

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = camera.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = if (showStreamingDiagnostics && camera.lastLatencyMs != null) {
                            "${camera.roomName} · ${camera.lastLatencyMs}ms"
                        } else {
                            camera.roomName
                        }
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

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onPinAsDoorbell,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("pin_camera_${camera.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PushPin,
                                contentDescription = stringResource(R.string.cd_pin_doorbell),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = onExpandFocus,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("expand_camera_${camera.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Fullscreen,
                                contentDescription = stringResource(R.string.cd_fullscreen),
                            )
                        }
                    }
                }

                if (isLive && activeLive != null) {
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
                            FilledTonalIconButton(
                                onClick = { onToggleTwoWayMic(micOn) },
                                colors = if (micOn) {
                                    IconButtonDefaults.filledTonalIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.secondary,
                                        contentColor = MaterialTheme.colorScheme.onSecondary,
                                    )
                                } else {
                                    IconButtonDefaults.filledTonalIconButtonColors()
                                },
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

                        Spacer(modifier = Modifier.weight(1f))

                        FilledTonalIconButton(
                            onClick = onStopStream,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("stop_stream_button_${camera.id}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = "Stop stream",
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceBadgePill(
    isDoorbell: Boolean,
    label: String,
) {
    Surface(
        color = Color.Black.copy(alpha = 0.68f),
        shape = RoundedCornerShape(999.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (isDoorbell) Icons.Rounded.Doorbell else Icons.Rounded.Videocam,
                contentDescription = null,
                tint = if (isDoorbell) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
            )
        }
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
                val proto = if (activeLive.protocol == StreamProtocol.WEB_RTC) "WEBRTC" else "RTSP"
                val ms = activeLive.firstFrameMs?.let { " · ${it}ms" } ?: ""
                "$proto$ms"
            }
            isNegotiating -> "CONNECTING"
            camera.lastLatencyMs != null -> "LAST ${camera.lastLatencyMs}ms"
            else -> camera.supportedProtocols.firstOrNull()?.name?.replace("_", "") ?: "LIVE"
        }
    } else {
        when {
            isLive -> "LIVE"
            isNegotiating -> "CONNECTING"
            else -> null
        }
    }

    if (badgeText == null) return

    Surface(
        color = Color.Black.copy(alpha = 0.68f),
        shape = RoundedCornerShape(999.dp),
        modifier = Modifier.testTag("status_badge_${camera.id}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (isLive) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(MaterialTheme.colorScheme.tertiary, CircleShape),
                )
            }
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelSmall,
                color = if (isLive) Color.White else MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun OfflineBadgePill(cameraId: String) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(999.dp),
        modifier = Modifier.testTag("offline_badge_$cameraId"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CloudOff,
                contentDescription = "Offline",
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = "OFFLINE",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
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
    val (bgColor, tint) = when {
        isCharging -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f) to MaterialTheme.colorScheme.tertiary
        clampedPercent <= 15 -> MaterialTheme.colorScheme.error.copy(alpha = 0.16f) to MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    val accessibilityLabel = if (isCharging) {
        "Battery charging, $clampedPercent percent"
    } else {
        "Battery level $clampedPercent percent"
    }

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(999.dp),
        modifier = Modifier.testTag("battery_badge_$cameraId"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = accessibilityLabel,
                tint = tint,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "$clampedPercent%",
                style = MaterialTheme.typography.labelSmall,
                color = tint,
            )
        }
    }
}

@Composable
private fun SyncErrorBanner(message: String) {
    Surface(
        color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(12.dp),
        )
    }
}
