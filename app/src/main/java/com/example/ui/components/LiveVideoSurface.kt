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
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Button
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
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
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
import com.example.streaming.FrameSnapshot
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
    snapshot: ImageBitmap? = null,
    onSnapshotCaptured: (ByteArray) -> Unit = {},
    darkBackdrop: Boolean = false,
) {
    // Full screen shows video on plain black, so text there is white rather than a theme color.
    val primaryText = if (darkBackdrop) Color.White else MaterialTheme.colorScheme.onSurface
    val secondaryText = if (darkBackdrop) Color.White.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant
    val isThisCameraNegotiating = streamState is StreamState.Negotiating && streamState.cameraId == camera.id
    val isThisCameraLive = streamState is StreamState.Live && streamState.cameraId == camera.id
    val isThisCameraError = streamState is StreamState.Error && streamState.cameraId == camera.id
    // Once video is playing, letterbox bars must be black; the last frame would look like more video.
    val isShowingVideo = isThisCameraLive && (streamState as StreamState.Live).firstFrameMs != null
    val blackBackground = darkBackdrop || isShowingVideo

    LaunchedEffect(isThisCameraLive, fillScreen) {
        if (!isThisCameraLive || !fillScreen) {
            onCanPanChanged(false)
        }
    }

    Box(
        modifier = modifier.background(
            if (blackBackground) Color.Black else MaterialTheme.colorScheme.surfaceContainerHighest,
        ),
        contentAlignment = Alignment.Center,
    ) {
        // Shown only while the stream starts; live video replaces it.
        if (!blackBackground) {
            StandbyBackdrop(snapshot = snapshot)
        }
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
                            onSnapshotCaptured = onSnapshotCaptured,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // Connecting shimmer until first video frame lands
                if (streamState.firstFrameMs == null) {
                    ConnectingOverlay(label = "Starting video…", onDark = darkBackdrop || snapshot != null)
                }
            }

            isThisCameraNegotiating -> {
                ConnectingOverlay(label = "Connecting…", onDark = darkBackdrop || snapshot != null)
            }

            isThisCameraError -> {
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
                        color = primaryText,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onRetryStream,
                        modifier = Modifier.testTag("retry_stream_button_${camera.id}"),
                    ) {
                        Text(text = "Reconnect")
                    }
                }
            }

            camera.isOffline -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            if (darkBackdrop) {
                                Color.Black
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
                            },
                        )
                        .padding(16.dp)
                        .testTag("offline_overlay_${camera.id}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Offline",
                        style = MaterialTheme.typography.titleSmall,
                        color = primaryText,
                    )
                    Text(
                        text = "Camera unreachable. Pull to refresh.",
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            else -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = secondaryText,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = "Tap to stream live",
                        style = MaterialTheme.typography.labelLarge,
                        color = secondaryText,
                    )
                }
            }
        }
    }
}

/**
 * The camera's last frame, dimmed so it reads as a still, or a camera icon on the plain surface
 * the first time a camera is ever shown.
 */
@Composable
private fun StandbyBackdrop(snapshot: ImageBitmap?) {
    if (snapshot != null) {
        Image(
            bitmap = snapshot,
            contentDescription = stringResource(R.string.cd_last_frame),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .testTag("camera_snapshot"),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.35f)),
        )
    } else {
        Icon(
            imageVector = Icons.Rounded.Videocam,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            modifier = Modifier.size(48.dp),
        )
    }
}

@Composable
private fun ConnectingOverlay(label: String, onDark: Boolean) {
    // Over a photo or black, theme colors can vanish, so use white like the system's video overlays.
    val contentColor = if (onDark) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(32.dp),
            color = if (onDark) Color.White else MaterialTheme.colorScheme.primary,
            strokeWidth = 3.dp,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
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
    onSnapshotCaptured: (ByteArray) -> Unit = {},
) {
    val latestOnSnapshot by rememberUpdatedState(onSnapshotCaptured)
    val playerViewHolder = remember {
        arrayOfNulls<PlayerView>(1)
    }
    var firstFrameShown by remember(exoPlayer) { mutableStateOf(exoPlayer.playbackState == Player.STATE_READY) }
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
            override fun onRenderedFirstFrame() {
                firstFrameShown = true
            }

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
            playerViewHolder[0]?.let { view -> capturePlayerFrame(view, latestOnSnapshot) }
            exoPlayer.removeListener(listener)
            playerViewHolder[0]?.player = null
            playerViewHolder[0] = null
        }
    }

    // ExoPlayer has no frames to hand out without a surface, so copy what this view shows.
    LaunchedEffect(exoPlayer) {
        snapshotFlow { firstFrameShown }.first { it }
        delay(RTSP_SNAPSHOT_FIRST_DELAY_MS)
        while (isActive) {
            playerViewHolder[0]?.let { view -> capturePlayerFrame(view, latestOnSnapshot) }
            delay(RTSP_SNAPSHOT_INTERVAL_MS)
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

private const val RTSP_SNAPSHOT_FIRST_DELAY_MS = 2_000L
private const val RTSP_SNAPSHOT_INTERVAL_MS = 30_000L

/** Copies the frame a [PlayerView]'s SurfaceView is showing and hands it back as a JPEG. */
private fun capturePlayerFrame(view: PlayerView, onCaptured: (ByteArray) -> Unit) {
    val surfaceView = view.videoSurfaceView as? android.view.SurfaceView ?: return
    val width = surfaceView.width
    val height = surfaceView.height
    // The holder or surface can be gone while the view is being torn down.
    if (width <= 0 || height <= 0 || surfaceView.holder?.surface?.isValid != true) return
    val bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
    runCatching {
        android.view.PixelCopy.request(
            surfaceView,
            bitmap,
            { result ->
                if (result == android.view.PixelCopy.SUCCESS) {
                    Thread { runCatching { onCaptured(FrameSnapshot.encodeJpeg(bitmap)) } }.start()
                }
            },
            Handler(Looper.getMainLooper()),
        )
    }
}
