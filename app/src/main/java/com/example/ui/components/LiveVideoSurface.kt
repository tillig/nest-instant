package com.example.ui.components

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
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
import kotlin.math.abs
import kotlin.math.roundToInt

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
    onCanPanChanged: (Boolean) -> Unit = {},
) {
    val isThisCameraNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val isThisCameraLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isThisCameraError = streamState is StreamState.Error && streamState.cameraId == camera.id

    LaunchedEffect(isThisCameraLive, fillScreen) {
        if (!isThisCameraLive || !fillScreen) {
            onCanPanChanged(false)
        }
    }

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
                            onCanPanChanged = onCanPanChanged,
                            onFirstFrame = { onFirstWebRtcFrame(camera.id) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (streamState.protocol == StreamProtocol.RTSP && exoPlayer != null) {
                        Media3LivePlayerView(
                            exoPlayer = exoPlayer,
                            cameraId = camera.id,
                            fillScreen = fillScreen,
                            onCanPanChanged = onCanPanChanged,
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
private fun PannableVideoViewport(
    cameraId: String,
    videoAspectRatio: Float,
    fillScreen: Boolean,
    onCanPanChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (surfaceModifier: Modifier) -> Unit,
) {
    val density = LocalDensity.current
    val safeAspect = videoAspectRatio.takeIf { it.isFinite() && it > 0.1f } ?: (16f / 9f)
    var panX by remember(cameraId) { mutableFloatStateOf(0f) }
    var panY by remember(cameraId) { mutableFloatStateOf(0f) }

    LaunchedEffect(fillScreen, cameraId) {
        if (!fillScreen) {
            panX = 0f
            panY = 0f
        }
    }

    BoxWithConstraints(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val containerW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val containerH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val containerAspect = containerW / containerH

        val (targetW, targetH) = if (fillScreen) {
            if (safeAspect > containerAspect) {
                (containerH * safeAspect) to containerH
            } else {
                containerW to (containerW / safeAspect)
            }
        } else {
            if (safeAspect >= containerAspect) {
                containerW to (containerW / safeAspect)
            } else {
                (containerH * safeAspect) to containerH
            }
        }

        val maxPanX = if (fillScreen) ((targetW - containerW) / 2f).coerceAtLeast(0f) else 0f
        val maxPanY = if (fillScreen) ((targetH - containerH) / 2f).coerceAtLeast(0f) else 0f
        val canPan = fillScreen && (maxPanX > 1f || maxPanY > 1f)

        LaunchedEffect(canPan) {
            onCanPanChanged(canPan)
        }
        LaunchedEffect(maxPanX, maxPanY) {
            panX = panX.coerceIn(-maxPanX, maxPanX)
            panY = panY.coerceIn(-maxPanY, maxPanY)
        }

        val widthDp = with(density) { targetW.toDp() }
        val heightDp = with(density) { targetH.toDp() }
        val dragModifier = if (canPan) {
            Modifier.pointerInput(cameraId, maxPanX, maxPanY) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    panX = (panX + dragAmount.x).coerceIn(-maxPanX, maxPanX)
                    panY = (panY + dragAmount.y).coerceIn(-maxPanY, maxPanY)
                }
            }
        } else {
            Modifier
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(dragModifier),
            contentAlignment = Alignment.Center,
        ) {
            content(
                Modifier
                    .requiredSize(width = widthDp, height = heightDp)
                    .offset { IntOffset(panX.roundToInt(), panY.roundToInt()) }
            )
        }
    }
}

@Composable
private fun WebRtcSurfaceView(
    cameraId: String,
    webRtcEngine: WebRtcEngine,
    fillScreen: Boolean,
    onCanPanChanged: (Boolean) -> Unit,
    onFirstFrame: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnFirstFrame by rememberUpdatedState(onFirstFrame)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var videoAspectRatio by remember(cameraId) { mutableStateOf<Float?>(null) }
    val rendererHolder = remember(cameraId) {
        arrayOfNulls<SurfaceViewRenderer>(1)
    }

    val onResolutionChanged: (Int, Int, Int) -> Unit = { width, height, rotation ->
        val rotated = rotation % 180 != 0
        val effectiveWidth = if (rotated) height else width
        val effectiveHeight = if (rotated) width else height
        if (effectiveWidth > 0 && effectiveHeight > 0) {
            val newAspect = effectiveWidth.toFloat() / effectiveHeight.toFloat()
            val applyAspect = {
                val current = videoAspectRatio
                if (current == null || abs(current - newAspect) > 0.02f) {
                    videoAspectRatio = newAspect
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applyAspect()
            } else {
                mainHandler.post(applyAspect)
            }
        }
    }

    PannableVideoViewport(
        cameraId = cameraId,
        videoAspectRatio = videoAspectRatio ?: (16f / 9f),
        fillScreen = fillScreen,
        onCanPanChanged = onCanPanChanged,
        modifier = modifier,
    ) { surfaceModifier ->
        AndroidView(
            factory = { ctx ->
                SurfaceViewRenderer(ctx).also { renderer ->
                    rendererHolder[0] = renderer
                    webRtcEngine.attachSurfaceRenderer(
                        cameraId = cameraId,
                        renderer = renderer,
                        fillScreen = false,
                        onFrameResolutionChanged = onResolutionChanged,
                        onFirstFrameRendered = { latestOnFirstFrame() },
                    )
                }
            },
            update = { renderer ->
                rendererHolder[0] = renderer
                webRtcEngine.attachSurfaceRenderer(
                    cameraId = cameraId,
                    renderer = renderer,
                    fillScreen = false,
                    onFrameResolutionChanged = onResolutionChanged,
                    onFirstFrameRendered = { latestOnFirstFrame() },
                )
            },
            modifier = surfaceModifier.testTag("webrtc_surface_$cameraId"),
        )
    }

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
    cameraId: String = "rtsp",
    onCanPanChanged: (Boolean) -> Unit = {},
) {
    val playerViewHolder = remember {
        arrayOfNulls<PlayerView>(1)
    }
    var videoAspectRatio by remember(exoPlayer) {
        val sz = exoPlayer.videoSize
        val initial = if (sz.width > 0 && sz.height > 0) {
            val ratio = if (sz.pixelWidthHeightRatio > 0f) sz.pixelWidthHeightRatio else 1f
            (sz.width.toFloat() * ratio) / sz.height.toFloat()
        } else {
            null
        }
        mutableStateOf(initial)
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val ratio = if (videoSize.pixelWidthHeightRatio > 0f) videoSize.pixelWidthHeightRatio else 1f
                    val newAspect = (videoSize.width.toFloat() * ratio) / videoSize.height.toFloat()
                    val current = videoAspectRatio
                    if (current == null || abs(current - newAspect) > 0.02f) {
                        videoAspectRatio = newAspect
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            playerViewHolder[0]?.player = null
            playerViewHolder[0] = null
        }
    }

    PannableVideoViewport(
        cameraId = cameraId,
        videoAspectRatio = videoAspectRatio ?: (16f / 9f),
        fillScreen = fillScreen,
        onCanPanChanged = onCanPanChanged,
        modifier = modifier,
    ) { surfaceModifier ->
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    player = exoPlayer
                }.also { playerViewHolder[0] = it }
            },
            update = { playerView ->
                playerViewHolder[0] = playerView
                if (playerView.resizeMode != AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                    playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    playerView.requestLayout()
                }
                if (playerView.player !== exoPlayer) {
                    playerView.player = exoPlayer
                }
            },
            modifier = surfaceModifier.testTag("rtsp_surface"),
        )
    }
}

