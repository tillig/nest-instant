package com.example.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.annotation.OptIn
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.data.model.NestCamera
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.streaming.WebRtcEngine
import org.webrtc.SurfaceViewRenderer

@Composable
fun LiveVideoSurface(
    camera: NestCamera,
    streamState: StreamState,
    webRtcEngine: WebRtcEngine,
    exoPlayer: ExoPlayer?,
    onFirstWebRtcFrame: (String) -> Unit,
    onRetryStream: () -> Unit,
    modifier: Modifier = Modifier,
    fillScreen: Boolean = false,
) {
    val isThisCameraNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val isThisCameraLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isThisCameraError = streamState is StreamState.Error && streamState.cameraId == camera.id

    Box(
        modifier = modifier.background(Color(0xFF06080D)),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isThisCameraLive -> {
                key(camera.id) {
                    if (streamState.protocol == StreamProtocol.WEB_RTC) {
                        WebRtcSurfaceView(
                            cameraId = camera.id,
                            webRtcEngine = webRtcEngine,
                            fillScreen = fillScreen,
                            onFirstFrame = { onFirstWebRtcFrame(camera.id) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (streamState.protocol == StreamProtocol.RTSP && exoPlayer != null) {
                        Media3LivePlayerView(
                            exoPlayer = exoPlayer,
                            fillScreen = fillScreen,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // Connecting shimmer until first video frame lands
                if (streamState.firstFrameMs == null) {
                    ConnectingOverlay(label = "Starting video…")
                }
            }

            isThisCameraNegotiating -> {
                StandbyBackdrop()
                ConnectingOverlay(label = "Connecting…")
            }

            isThisCameraError -> {
                StandbyBackdrop()
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = streamState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White.copy(alpha = 0.9f),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onRetryStream,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.testTag("retry_stream_button_${camera.id}"),
                    ) {
                        Text(text = "Reconnect")
                    }
                }
            }

            camera.isOffline -> {
                StandbyBackdrop()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .testTag("offline_overlay_${camera.id}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .background(
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.22f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudOff,
                                contentDescription = "Camera offline",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Offline",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Camera unreachable · Pull to refresh",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.72f),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            else -> {
                StandbyBackdrop()
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .background(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Videocam,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Tap to stream live",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.78f),
                    )
                }
            }
        }
    }
}

@Composable
private fun StandbyBackdrop() {
    Image(
        painter = painterResource(id = R.drawable.img_camera_standby),
        contentDescription = stringResource(R.string.cd_standby_viewfinder),
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxSize()
            .alpha(0.45f),
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.Black.copy(alpha = 0.25f),
                        Color.Black.copy(alpha = 0.65f),
                    )
                )
            )
    )
}

@Composable
private fun ConnectingOverlay(label: String) {
    val pulse by rememberInfiniteTransition(label = "connect_pulse").animateFloat(
        initialValue = 0.6f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(550),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_alpha",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.alpha(pulse),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(32.dp),
            color = MaterialTheme.colorScheme.primary,
            strokeWidth = 3.dp,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
        )
    }
}

@Composable
private fun WebRtcSurfaceView(
    cameraId: String,
    webRtcEngine: WebRtcEngine,
    fillScreen: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrame)
    val rendererHolder = androidx.compose.runtime.remember(cameraId) {
        arrayOfNulls<SurfaceViewRenderer>(1)
    }
    AndroidView(
        factory = { ctx ->
            SurfaceViewRenderer(ctx).also { renderer ->
                rendererHolder[0] = renderer
                webRtcEngine.attachSurfaceRenderer(
                    cameraId = cameraId,
                    renderer = renderer,
                    fillScreen = fillScreen,
                ) {
                    latestOnFirstFrame()
                }
            }
        },
        update = { renderer ->
            rendererHolder[0] = renderer
            webRtcEngine.attachSurfaceRenderer(
                cameraId = cameraId,
                renderer = renderer,
                fillScreen = fillScreen,
            ) {
                latestOnFirstFrame()
            }
        },
        modifier = modifier.testTag("webrtc_surface_$cameraId"),
    )
    DisposableEffect(cameraId) {
        onDispose {
            rendererHolder[0]?.let { webRtcEngine.detachSurfaceRenderer(cameraId, it) }
            rendererHolder[0] = null
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun Media3LivePlayerView(
    exoPlayer: ExoPlayer,
    modifier: Modifier = Modifier,
    fillScreen: Boolean = false,
) {
    val playerViewHolder = androidx.compose.runtime.remember {
        arrayOfNulls<PlayerView>(1)
    }

    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = false
                keepScreenOn = true
                resizeMode = if (fillScreen) {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                player = exoPlayer
            }.also { playerViewHolder[0] = it }
        },
        update = { playerView ->
            playerViewHolder[0] = playerView
            val targetMode = if (fillScreen) {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            if (playerView.resizeMode != targetMode) {
                playerView.resizeMode = targetMode
            }
            if (playerView.player !== exoPlayer) {
                playerView.player = exoPlayer
            }
        },
        modifier = modifier.testTag("rtsp_surface"),
    )

    DisposableEffect(exoPlayer) {
        onDispose {
            playerViewHolder[0]?.player = null
            playerViewHolder[0] = null
        }
    }
}
