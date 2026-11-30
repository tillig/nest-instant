package com.example.streaming

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource

class RtspPlayerManager(private val appContext: Context) {

    private var player: ExoPlayer? = null
    private var currentListener: Player.Listener? = null

    /**
     * Starts low-latency real-time Media3 [ExoPlayer] playback for a Nest SDM stream URL (`rtsps://...`).
     */
    @OptIn(UnstableApi::class)
    fun playStreamUrl(
        streamUrl: String,
        bufferMs: Int = 150,
        muteAudioOnStart: Boolean = true,
        onFirstFrameRendered: () -> Unit = {},
        onStreamError: (String) -> Unit = {},
    ): ExoPlayer {
        release()

        val clampedMin = bufferMs.coerceIn(100, 1000)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                clampedMin,
                (clampedMin * 4).coerceAtLeast(1200),
                100,
                150,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val exoPlayer = ExoPlayer.Builder(appContext)
            .setLoadControl(loadControl)
            .build()

        val rtspMediaSource = RtspMediaSource.Factory()
            .setForceUseRtpTcp(false)
            .setTimeoutMs(5_000L)
            .createMediaSource(MediaItem.fromUri(streamUrl))

        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                onFirstFrameRendered()
            }

            override fun onPlayerError(error: PlaybackException) {
                onStreamError(error.localizedMessage ?: "RTSP stream playback error")
            }
        }

        currentListener = listener
        exoPlayer.addListener(listener)
        exoPlayer.volume = if (muteAudioOnStart) 0f else 1f
        exoPlayer.playWhenReady = true
        exoPlayer.setMediaSource(rtspMediaSource)
        exoPlayer.prepare()
        player = exoPlayer
        return exoPlayer
    }

    fun startStream(
        rtspUrl: String,
        bufferMs: Int,
        muteAudioOnStart: Boolean,
        onFirstFrameRendered: () -> Unit,
        onStreamError: (String) -> Unit,
    ): ExoPlayer = playStreamUrl(
        streamUrl = rtspUrl,
        bufferMs = bufferMs,
        muteAudioOnStart = muteAudioOnStart,
        onFirstFrameRendered = onFirstFrameRendered,
        onStreamError = onStreamError,
    )

    fun attachToPlayerView(playerView: androidx.media3.ui.PlayerView) {
        val activePlayer = player
        if (playerView.player !== activePlayer) {
            playerView.player = activePlayer
        }
    }

    fun getPlayer(): ExoPlayer? = player

    fun setMuted(muted: Boolean) {
        player?.volume = if (muted) 0f else 1f
    }

    fun release() {
        currentListener?.let { listener ->
            player?.removeListener(listener)
        }
        currentListener = null
        player?.release()
        player = null
    }
}
