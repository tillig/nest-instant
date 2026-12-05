package com.example.streaming

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import com.example.diagnostics.DiagnosticLog
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WebRtcOfferSession(
    val sessionToken: Long,
    val offerSdp: String,
)

/**
 * Watches every decoded frame, on screen or not: reports the first one, and hands the next one to
 * a pending snapshot request. Stays attached until the session is disposed.
 */
private class SessionFrameSink(
    private val scope: CoroutineScope,
    private val onFirstFrame: () -> Unit,
) : VideoSink {
    private val fired = AtomicBoolean(false)
    val hasFirstFrame: Boolean get() = fired.get()
    private val pendingSnapshot = AtomicReference<CompletableDeferred<ByteArray?>?>(null)

    override fun onFrame(frame: VideoFrame) {
        if (fired.compareAndSet(false, true)) onFirstFrame()
        val request = pendingSnapshot.getAndSet(null) ?: return
        // This runs on the decoder thread, so keep the frame alive and encode elsewhere.
        frame.retain()
        scope.launch {
            try {
                request.complete(runCatching { FrameSnapshot.encodeJpeg(frame) }.getOrNull())
            } finally {
                frame.release()
            }
        }
    }

    fun requestSnapshot(): CompletableDeferred<ByteArray?> {
        val request = CompletableDeferred<ByteArray?>()
        pendingSnapshot.getAndSet(request)?.complete(null)
        return request
    }

    fun cancel() {
        pendingSnapshot.getAndSet(null)?.complete(null)
    }
}

open class WebRtcEngine(private val appContext: Context) {

    private class CameraWebRtcSession(
        val cameraId: String,
        val token: Long,
        @Volatile var isAudioMuted: Boolean,
    ) {
        val lock = Any()

        @Volatile
        var closed: Boolean = false

        var peerConnection: PeerConnection? = null
        var dataChannel: DataChannel? = null
        var remoteVideoTrack: VideoTrack? = null
        var frameSink: SessionFrameSink? = null
        var remoteAudioTrack: AudioTrack? = null
        var localAudioSource: AudioSource? = null
        var localAudioTrack: AudioTrack? = null
        val attachedRenderers: MutableSet<SurfaceViewRenderer> =
            Collections.newSetFromMap(IdentityHashMap())
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initialized = AtomicBoolean(false)
    private val factoryReady = CompletableDeferred<PeerConnectionFactory>()
    private val sessionTokenCounter = AtomicLong(0L)

    val eglBase: EglBase by lazy { EglBase.create() }

    private val sessions = ConcurrentHashMap<String, CameraWebRtcSession>()
    private val rendererLock = Any()
    private val initializedRenderers: MutableSet<SurfaceViewRenderer> =
        Collections.newSetFromMap(IdentityHashMap())
    private val rendererCallbacks = IdentityHashMap<SurfaceViewRenderer, () -> Unit>()
    private val rendererResolutionCallbacks =
        IdentityHashMap<SurfaceViewRenderer, (width: Int, height: Int, rotation: Int) -> Unit>()
    private val rendererFillModes = IdentityHashMap<SurfaceViewRenderer, Boolean>()
    private val rendererCameras = IdentityHashMap<SurfaceViewRenderer, String>()

    fun prewarm() {
        if (!initialized.compareAndSet(false, true)) return
        scope.launch {
            runCatching {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                val useHardwareAec = JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
                val useHardwareNs = JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
                val mediaAudioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
                    .setAudioAttributes(mediaAudioAttributes)
                    .setUseHardwareAcousticEchoCanceler(useHardwareAec)
                    .setUseHardwareNoiseSuppressor(useHardwareNs)
                    .createAudioDeviceModule()

                val factory = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(audioDeviceModule)
                    .setVideoEncoderFactory(
                        DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
                    )
                    .setVideoDecoderFactory(
                        DefaultVideoDecoderFactory(eglBase.eglBaseContext)
                    )
                    .createPeerConnectionFactory()

                audioDeviceModule.release()
                factoryReady.complete(factory)
            }.onFailure { err ->
                factoryReady.completeExceptionally(err)
            }
        }
    }

    open suspend fun createOfferSdp(
        cameraId: String,
        muteAudioOnStart: Boolean,
        includeLocalMic: Boolean = false,
        onIceConnected: (sessionToken: Long) -> Unit,
        onConnectionFailed: (sessionToken: Long, reason: String) -> Unit,
        onFirstFrameDecoded: (sessionToken: Long) -> Unit = {},
    ): WebRtcOfferSession {
        prewarm()
        val factory = factoryReady.await()
        closeSession(cameraId)

        val token = sessionTokenCounter.incrementAndGet()
        val session = CameraWebRtcSession(
            cameraId = cameraId,
            token = token,
            isAudioMuted = muteAudioOnStart,
        )
        sessions[cameraId] = session

        try {
            val iceGatheringComplete = CompletableDeferred<Unit>()
            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            )

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                iceCandidatePoolSize = 2
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }

            val pc = factory.createPeerConnection(
                rtcConfig,
                object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                        if (session.closed || sessions[cameraId] !== session) return
                        DiagnosticLog.log("WebRTC", "$cameraId ICE $state")
                        when (state) {
                            PeerConnection.IceConnectionState.CONNECTED,
                            PeerConnection.IceConnectionState.COMPLETED -> onIceConnected(token)
                            PeerConnection.IceConnectionState.FAILED ->
                                onConnectionFailed(token, "Live video connection dropped.")
                            // Before the first frame, a drop means the camera never sent video;
                            // waiting for the startup timeout only adds seconds. After it, ICE often
                            // recovers on its own, so leave it to FAILED.
                            PeerConnection.IceConnectionState.DISCONNECTED ->
                                if (session.frameSink?.hasFirstFrame != true) {
                                    onConnectionFailed(token, "Camera connected but sent no video.")
                                }
                            else -> Unit
                        }
                    }

                    override fun onIceConnectionReceivingChange(receiving: Boolean) {}

                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                        if (state == PeerConnection.IceGatheringState.COMPLETE && !iceGatheringComplete.isCompleted) {
                            iceGatheringComplete.complete(Unit)
                        }
                    }

                    override fun onIceCandidate(candidate: IceCandidate?) {}
                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                    override fun onAddStream(stream: MediaStream?) {}
                    override fun onRemoveStream(stream: MediaStream?) {}
                    override fun onDataChannel(dc: DataChannel?) {}
                    override fun onRenegotiationNeeded() {}

                    override fun onTrack(transceiver: RtpTransceiver?) {
                        synchronized(session.lock) {
                            if (session.closed || sessions[cameraId] !== session) return
                            val track = transceiver?.receiver?.track()
                            when (track) {
                                is VideoTrack -> {
                                    track.setEnabled(true)
                                    session.remoteVideoTrack = track
                                    session.attachedRenderers.forEach { renderer ->
                                        runCatching { track.addSink(renderer) }
                                    }
                                    // Report the first decoded frame even when no renderer is on
                                    // screen, such as a grid tile scrolled out of view.
                                    val sink = SessionFrameSink(scope) { onFirstFrameDecoded(token) }
                                    session.frameSink = sink
                                    runCatching { track.addSink(sink) }
                                }
                                is AudioTrack -> {
                                    track.setEnabled(!session.isAudioMuted)
                                    session.remoteAudioTrack = track
                                }
                            }
                        }
                    }

                    override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
                },
            ) ?: throw IllegalStateException("Unable to initialize WebRTC PeerConnection.")

            synchronized(session.lock) {
                if (session.closed || sessions[cameraId] !== session) {
                    runCatching { pc.close() }
                    runCatching { pc.dispose() }
                    throw CancellationException("WebRTC session superseded before initialization.")
                }
                session.peerConnection = pc
            }

            val hasMicPermission = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

            if (includeLocalMic && hasMicPermission) {
                // Ensure no other session is holding a local audio track simultaneously
                sessions.values.forEach { other ->
                    if (other !== session) {
                        synchronized(other.lock) {
                            other.localAudioTrack?.setEnabled(false)
                        }
                    }
                }
                val audioConstraints = MediaConstraints()
                val audioSource = factory.createAudioSource(audioConstraints)
                val audioTrack = factory.createAudioTrack("nestinstant_local_audio_$token", audioSource).apply {
                    setEnabled(false)
                }
                synchronized(session.lock) {
                    session.localAudioSource = audioSource
                    session.localAudioTrack = audioTrack
                }
                pc.addTransceiver(
                    audioTrack,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
                )
            } else {
                pc.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )
            }

            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )

            // Required by Google Nest SDM WebRTC specification
            val dc = pc.createDataChannel("dataChannel", DataChannel.Init())
            synchronized(session.lock) {
                session.dataChannel = dc
            }

            val offerConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            }

            val offer = suspendCancellableCoroutine { cont ->
                pc.createOffer(object : SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription?) {
                        if (sdp != null) cont.resume(sdp)
                        else cont.resumeWithException(IllegalStateException("Null SDP offer created."))
                    }

                    override fun onCreateFailure(error: String?) {
                        cont.resumeWithException(IllegalStateException("SDP createOffer failed: $error"))
                    }

                    override fun onSetSuccess() {}
                    override fun onSetFailure(error: String?) {}
                }, offerConstraints)
            }

            if (session.closed || sessions[cameraId] !== session) {
                throw CancellationException("WebRTC session closed during offer creation.")
            }

            suspendCancellableCoroutine { cont ->
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        cont.resume(Unit)
                    }

                    override fun onSetFailure(error: String?) {
                        cont.resumeWithException(IllegalStateException("SDP setLocalDescription failed: $error"))
                    }

                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, offer)
            }

            // Fast-path ICE gathering cap (650ms) so Nest SDM starts immediately without waiting for slow STUN timeouts
            val gathered = withTimeoutOrNull(650L) {
                iceGatheringComplete.await()
            } != null
            val candidates = pc.localDescription?.description?.lineSequence()?.count { it.startsWith("a=candidate") } ?: 0
            DiagnosticLog.log(
                "WebRTC",
                "$cameraId offer has $candidates candidate(s)${if (gathered) "" else "; gathering cut off at 650 ms"}",
            )

            val finalOfferSdp = pc.localDescription?.description ?: offer.description
            return WebRtcOfferSession(sessionToken = token, offerSdp = finalOfferSdp)
        } catch (t: Throwable) {
            closeSessionIfMatch(cameraId, token)
            throw t
        }
    }

    open suspend fun applyAnswerSdp(
        cameraId: String,
        sessionToken: Long,
        answerSdp: String,
    ) {
        val session = sessions[cameraId]
        if (session == null || session.token != sessionToken || session.closed) {
            throw CancellationException("WebRTC session no longer active.")
        }
        val pc = synchronized(session.lock) {
            if (session.closed) null else session.peerConnection
        } ?: throw IllegalStateException("No active WebRTC PeerConnection.")

        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, answerSdp)
        suspendCancellableCoroutine { cont ->
            pc.setRemoteDescription(object : SdpObserver {
                override fun onSetSuccess() {
                    cont.resume(Unit)
                }

                override fun onSetFailure(error: String?) {
                    cont.resumeWithException(IllegalStateException("SDP setRemoteDescription failed: $error"))
                }

                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            }, remoteDesc)
        }
    }

    fun attachSurfaceRenderer(
        cameraId: String,
        renderer: SurfaceViewRenderer,
        fillScreen: Boolean = false,
        onFrameResolutionChanged: (width: Int, height: Int, rotation: Int) -> Unit = { _, _, _ -> },
        onFirstFrameRendered: () -> Unit,
    ) {
        val needsInit: Boolean
        val scalingChanged: Boolean
        synchronized(rendererLock) {
            rendererCallbacks[renderer] = onFirstFrameRendered
            rendererResolutionCallbacks[renderer] = onFrameResolutionChanged
            rendererCameras[renderer] = cameraId
            needsInit = initializedRenderers.add(renderer)
            val previousFill = rendererFillModes.put(renderer, fillScreen)
            scalingChanged = needsInit || previousFill != fillScreen
        }

        if (needsInit) {
            renderer.init(
                eglBase.eglBaseContext,
                object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() {
                        val callback = synchronized(rendererLock) { rendererCallbacks[renderer] }
                        callback?.invoke()
                    }

                    override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                        val callback = synchronized(rendererLock) { rendererResolutionCallbacks[renderer] }
                        callback?.invoke(width, height, rotation)
                    }
                },
            )
            // Keep Surface buffer locked to View layout size so adaptive bitrate resolution changes never shrink/snap
            renderer.setEnableHardwareScaler(false)
            renderer.setZOrderMediaOverlay(false)
        }

        if (scalingChanged) {
            renderer.setScalingType(
                if (fillScreen) RendererCommon.ScalingType.SCALE_ASPECT_FILL
                else RendererCommon.ScalingType.SCALE_ASPECT_FIT
            )
            renderer.requestLayout()
        }

        val session = sessions[cameraId] ?: return
        synchronized(session.lock) {
            if (!session.closed && session.attachedRenderers.add(renderer)) {
                session.remoteVideoTrack?.let { track ->
                    runCatching { track.addSink(renderer) }
                }
            }
        }
    }

    fun detachSurfaceRenderer(cameraId: String, renderer: SurfaceViewRenderer) {
        val session = sessions[cameraId]
        if (session != null) {
            synchronized(session.lock) {
                if (!session.closed && session.attachedRenderers.remove(renderer)) {
                    runCatching { session.remoteVideoTrack?.removeSink(renderer) }
                }
            }
        }
        val shouldRelease: Boolean
        synchronized(rendererLock) {
            rendererCallbacks.remove(renderer)
            rendererResolutionCallbacks.remove(renderer)
            rendererFillModes.remove(renderer)
            rendererCameras.remove(renderer)
            shouldRelease = initializedRenderers.remove(renderer)
        }
        if (shouldRelease) {
            runCatching { renderer.release() }
        }
    }

    /**
     * Returns the camera's next decoded frame as a small JPEG, or null if the session has no video
     * yet or ends first.
     */
    suspend fun captureSnapshot(cameraId: String, timeoutMs: Long = 2_000L): ByteArray? {
        val session = sessions[cameraId] ?: return null
        val sink = synchronized(session.lock) { if (session.closed) null else session.frameSink } ?: return null
        val request = sink.requestSnapshot()
        return withTimeoutOrNull(timeoutMs) { request.await() }
    }

    fun setRemoteAudioMuted(cameraId: String, muted: Boolean) {
        val session = sessions[cameraId] ?: return
        synchronized(session.lock) {
            if (session.closed) return
            session.isAudioMuted = muted
            runCatching { session.remoteAudioTrack?.setEnabled(!muted) }
        }
    }

    fun setTwoWayMicEnabled(cameraId: String, enabled: Boolean): Boolean {
        val session = sessions[cameraId] ?: return false
        synchronized(session.lock) {
            if (session.closed) return false
            val track = session.localAudioTrack ?: return false
            if (enabled) {
                sessions.values.forEach { other ->
                    if (other !== session) {
                        synchronized(other.lock) {
                            runCatching { other.localAudioTrack?.setEnabled(false) }
                        }
                    }
                }
            }
            track.setEnabled(enabled)
            return true
        }
    }

    fun closeSession(cameraId: String) {
        val session = sessions.remove(cameraId) ?: return
        disposeSession(session)
    }

    fun closeSessionIfMatch(cameraId: String, sessionToken: Long) {
        val existing = sessions[cameraId] ?: return
        if (existing.token == sessionToken && sessions.remove(cameraId, existing)) {
            disposeSession(existing)
        }
    }

    fun closeAllSessions() {
        val allKeys = sessions.keys.toList()
        allKeys.forEach { closeSession(it) }
    }

    private fun disposeSession(session: CameraWebRtcSession) {
        synchronized(session.lock) {
            if (session.closed) return
            session.closed = true

            val videoTrack = session.remoteVideoTrack
            if (videoTrack != null) {
                session.attachedRenderers.forEach { renderer ->
                    runCatching { videoTrack.removeSink(renderer) }
                }
                session.frameSink?.let { sink -> runCatching { videoTrack.removeSink(sink) } }
            }
            session.frameSink?.cancel()
            session.frameSink = null
            session.attachedRenderers.clear()
            session.remoteVideoTrack = null
            session.remoteAudioTrack = null

            runCatching { session.localAudioTrack?.setEnabled(false) }
            runCatching { session.localAudioTrack?.dispose() }
            session.localAudioTrack = null

            runCatching { session.localAudioSource?.dispose() }
            session.localAudioSource = null

            runCatching { session.dataChannel?.close() }
            runCatching { session.dataChannel?.dispose() }
            session.dataChannel = null

            runCatching { session.peerConnection?.close() }
            runCatching { session.peerConnection?.dispose() }
            session.peerConnection = null
        }
    }
}
