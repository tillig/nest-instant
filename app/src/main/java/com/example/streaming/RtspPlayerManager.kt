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
import java.util.concurrent.ConcurrentHashMap

open class RtspPlayerManager(private val appContext: Context) {

    private class RtspSession(
        val player: ExoPlayer,
        val listener: Player.Listener,
    )

    private val sessions = ConcurrentHashMap<String, RtspSession>()

    /**
     * Starts low-latency real-time Media3 [ExoPlayer] playback for a Nest SDM stream URL (`rtsps://...`)
     * keyed by [cameraId] so multiple RTSP cameras can play concurrently.
     */
    @OptIn(UnstableApi::class)
    open fun playStreamUrl(
        cameraId: String = DEFAULT_CAMERA_KEY,
        streamUrl: String,
        bufferMs: Int = 150,
        muteAudioOnStart: Boolean = true,
        onFirstFrameRendered: () -> Unit = {},
        onStreamError: (String) -> Unit = {},
    ): ExoPlayer {
        releaseCamera(cameraId)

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

        // Nest serves RTSP over TLS, which carries media interleaved on the TCP connection. Trying
        // UDP first only adds the UDP timeout before Media3 falls back to TCP.
        val rtspMediaSource = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true)
            .setTimeoutMs(8_000L)
            .createMediaSource(MediaItem.fromUri(streamUrl))

        var reportedFirstFrame = false
        val reportFirstFrame = {
            if (!reportedFirstFrame) {
                reportedFirstFrame = true
                onFirstFrameRendered()
            }
        }
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() = reportFirstFrame()

            // A player with no surface, such as a grid tile scrolled out of view, never renders a
            // frame, but reaching READY means media is flowing.
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) reportFirstFrame()
            }

            override fun onPlayerError(error: PlaybackException) {
                onStreamError(error.localizedMessage ?: "RTSP stream playback error")
            }
        }

        exoPlayer.addListener(listener)
        exoPlayer.volume = if (muteAudioOnStart) 0f else 1f
        exoPlayer.playWhenReady = true
        exoPlayer.setMediaSource(rtspMediaSource)
        exoPlayer.prepare()
        sessions[cameraId] = RtspSession(exoPlayer, listener)
        return exoPlayer
    }

    fun getPlayer(cameraId: String = DEFAULT_CAMERA_KEY): ExoPlayer? = sessions[cameraId]?.player

    open fun setMuted(cameraId: String, muted: Boolean) {
        sessions[cameraId]?.player?.volume = if (muted) 0f else 1f
    }

    open fun releaseCamera(cameraId: String) {
        val existing = sessions.remove(cameraId) ?: return
        runCatching { existing.player.removeListener(existing.listener) }
        runCatching { existing.player.release() }
    }

    open fun release() {
        val keys = sessions.keys.toList()
        keys.forEach { releaseCamera(it) }
    }

    companion object {
        const val DEFAULT_CAMERA_KEY = "__default__"
    }
}
