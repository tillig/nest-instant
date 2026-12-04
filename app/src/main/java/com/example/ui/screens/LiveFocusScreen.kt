package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.ExoPlayer
import com.example.R
import com.example.data.model.NestCamera
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.streaming.WebRtcEngine
import com.example.ui.components.LiveIndicatorGreen
import com.example.ui.components.LiveVideoSurface
import com.example.ui.viewmodel.NestInstantUiState

@Composable
fun LiveFocusScreen(
    cameraId: String,
    uiState: NestInstantUiState,
    exoPlayers: Map<String, ExoPlayer>,
    webRtcEngine: WebRtcEngine,
    isInPictureInPictureMode: Boolean,
    onEnsureStream: (NestCamera) -> Unit,
    onReconnectCamera: (NestCamera) -> Unit,
    onToggleMute: (String) -> Unit,
    onSetTwoWayMic: (String, Boolean) -> Unit,
    onFirstWebRtcFrame: (String) -> Unit,
    onEnterPip: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onSnapshotCaptured: (String, ByteArray) -> Unit = { _, _ -> },
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    var selectedCameraId by remember(cameraId) { mutableStateOf(cameraId) }
    var hudVisible by remember { mutableStateOf(true) }
    var fillScreen by remember { mutableStateOf(false) }
    var canPanVideo by remember { mutableStateOf(false) }

    val activeCamera = uiState.cameras.firstOrNull { it.id == selectedCameraId }
        ?: uiState.cameras.firstOrNull()

    val cameraStreamState = activeCamera?.let { uiState.streamStateFor(it.id) } ?: StreamState.Idle
    val cameraExoPlayer = activeCamera?.let { exoPlayers[it.id] }

    LaunchedEffect(activeCamera?.id) {
        if (activeCamera != null) {
            onEnsureStream(activeCamera)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val cam = activeCamera
        if (granted && cam != null) {
            onSetTwoWayMic(cam.id, true)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                hudVisible = !hudVisible
            },
    ) {
        if (activeCamera != null) {
            LiveVideoSurface(
                camera = activeCamera,
                streamState = cameraStreamState,
                webRtcEngine = webRtcEngine,
                exoPlayer = cameraExoPlayer,
                fillScreen = fillScreen,
                onCanPanChanged = { canPanVideo = it },
                onFirstWebRtcFrame = onFirstWebRtcFrame,
                onRetryStream = { onReconnectCamera(activeCamera) },
                // Full screen stays black: a portrait phone letterboxes the video, and a photo
                // behind it reads as more video above and below the real picture.
                darkBackdrop = true,
                onSnapshotCaptured = { onSnapshotCaptured(activeCamera.id, it) },
                modifier = Modifier.fillMaxSize(),
            )
        }

        AnimatedVisibility(
            visible = hudVisible && !isInPictureInPictureMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Top gradient & navigation + camera switcher
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.78f),
                                    Color.Transparent,
                                )
                            )
                        )
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FilledIconButton(
                                onClick = onBack,
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = Color.Black.copy(alpha = 0.55f),
                                    contentColor = Color.White,
                                ),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("focus_back_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = stringResource(R.string.cd_back),
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = activeCamera?.displayName ?: "Live Feed",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = Color.White,
                                )
                                Text(
                                    text = activeCamera?.roomName ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.72f),
                                )
                            }
                        }

                        val live = cameraStreamState as? StreamState.Live
                        if (live != null && live.cameraId == activeCamera?.id) {
                            Surface(
                                color = Color.Black.copy(alpha = 0.65f),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.testTag("focus_live_pill"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .background(LiveIndicatorGreen, CircleShape),
                                    )
                                    val pillText = if (uiState.preferences.showStreamingDiagnostics) {
                                        val ttff = live.firstFrameMs?.let { "${it}ms" } ?: "${live.signalingMs}ms"
                                        val proto = if (live.protocol == StreamProtocol.WEB_RTC) "WebRTC" else "RTSP"
                                        "$proto · $ttff"
                                    } else {
                                        "Live"
                                    }
                                    Text(
                                        text = pillText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                    )
                                }
                            }
                        }
                    }

                    if (uiState.cameras.size > 1) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(uiState.cameras, key = { it.id }) { cam ->
                                val selected = cam.id == activeCamera?.id
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        selectedCameraId = cam.id
                                    },
                                    label = { Text(cam.displayName) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        containerColor = Color.Black.copy(alpha = 0.55f),
                                        labelColor = Color.White,
                                        selectedContainerColor = Color.White,
                                        selectedLabelColor = Color.Black,
                                    ),
                                    modifier = Modifier.testTag("focus_switch_${cam.id}"),
                                )
                            }
                        }
                    }
                    if (fillScreen && canPanVideo) {
                        Surface(
                            color = Color.Black.copy(alpha = 0.6f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.testTag("focus_pan_hint"),
                        ) {
                            Text(
                                text = "Drag video to pan",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.9f),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                // Bottom HUD action dock
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.82f),
                                )
                            )
                        )
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val live = cameraStreamState as? StreamState.Live
                    val isThisLive = live != null && live.cameraId == activeCamera?.id

                    FilledIconButton(
                        onClick = { activeCamera?.let { onToggleMute(it.id) } },
                        enabled = isThisLive,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = Color.White.copy(alpha = 0.16f),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .size(50.dp)
                            .testTag("focus_mute_button"),
                    ) {
                        Icon(
                            imageVector = if (live?.isAudioMuted != false) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = stringResource(R.string.cd_mute_audio),
                        )
                    }

                    if (activeCamera?.supportsTwoWayAudio == true && live?.protocol == StreamProtocol.WEB_RTC) {
                        val micActive = live.isTwoWayMicActive
                        FilledIconButton(
                            onClick = {
                                if (micActive) {
                                    onSetTwoWayMic(activeCamera.id, false)
                                } else {
                                    val granted = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO,
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (granted) onSetTwoWayMic(activeCamera.id, true)
                                    else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = if (micActive) Color.White else Color.White.copy(alpha = 0.16f),
                                contentColor = if (micActive) Color.Black else Color.White,
                            ),
                            modifier = Modifier
                                .size(56.dp)
                                .testTag("focus_talk_button"),
                        ) {
                            Icon(
                                imageVector = if (micActive) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                                contentDescription = stringResource(R.string.cd_two_way_talk),
                            )
                        }
                    }

                    FilledIconButton(
                        onClick = { fillScreen = !fillScreen },
                        enabled = isThisLive,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = if (fillScreen) Color.White else Color.White.copy(alpha = 0.16f),
                            contentColor = if (fillScreen) Color.Black else Color.White,
                        ),
                        modifier = Modifier
                            .size(50.dp)
                            .testTag("focus_zoom_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (fillScreen) Icons.Rounded.FitScreen else Icons.Rounded.ZoomOutMap,
                            contentDescription = stringResource(R.string.cd_zoom_fill),
                        )
                    }

                    FilledIconButton(
                        onClick = { activeCamera?.let(onReconnectCamera) },
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = Color.White.copy(alpha = 0.16f),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .size(50.dp)
                            .testTag("focus_reconnect_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cd_reconnect),
                        )
                    }

                    FilledIconButton(
                        onClick = onEnterPip,
                        enabled = isThisLive,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = Color.White.copy(alpha = 0.16f),
                            contentColor = Color.White,
                        ),
                        modifier = Modifier
                            .size(50.dp)
                            .testTag("focus_pip_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PictureInPictureAlt,
                            contentDescription = stringResource(R.string.cd_pip),
                        )
                    }
                }
            }
        }
    }
}
