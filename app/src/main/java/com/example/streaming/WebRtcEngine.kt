package com.example.streaming

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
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
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class WebRtcEngine(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val initialized = AtomicBoolean(false)
    private val factoryReady = CompletableDeferred<PeerConnectionFactory>()

    val eglBase: EglBase by lazy { EglBase.create() }

    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var remoteAudioTrack: AudioTrack? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var activeRenderer: SurfaceViewRenderer? = null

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
                val audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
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

    suspend fun createOfferSdp(
        muteAudioOnStart: Boolean,
        onIceConnected: () -> Unit,
        onConnectionFailed: (String) -> Unit,
    ): String {
        prewarm()
        val factory = factoryReady.await()
        closeActiveSession()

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
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> onIceConnected()
                        PeerConnection.IceConnectionState.FAILED ->
                            onConnectionFailed("WebRTC ICE connection failed.")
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
                    val track = transceiver?.receiver?.track()
                    when (track) {
                        is VideoTrack -> {
                            track.setEnabled(true)
                            remoteVideoTrack = track
                            activeRenderer?.let { renderer ->
                                track.addSink(renderer)
                            }
                        }
                        is AudioTrack -> {
                            track.setEnabled(!muteAudioOnStart)
                            remoteAudioTrack = track
                        }
                    }
                }

                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
            },
        ) ?: throw IllegalStateException("Unable to initialize WebRTC PeerConnection.")

        peerConnection = pc

        val hasMicPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (hasMicPermission) {
            val audioConstraints = MediaConstraints()
            val audioSource = factory.createAudioSource(audioConstraints)
            val audioTrack = factory.createAudioTrack("nestinstant_local_audio", audioSource).apply {
                setEnabled(false)
            }
            localAudioSource = audioSource
            localAudioTrack = audioTrack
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
        dataChannel = pc.createDataChannel("dataChannel", DataChannel.Init())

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
        withTimeoutOrNull(650L) {
            iceGatheringComplete.await()
        }

        return pc.localDescription?.description ?: offer.description
    }

    suspend fun applyAnswerSdp(answerSdp: String) {
        val pc = peerConnection ?: throw IllegalStateException("No active WebRTC PeerConnection.")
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
        renderer: SurfaceViewRenderer,
        onFirstFrameRendered: () -> Unit,
    ) {
        if (activeRenderer === renderer) return
        activeRenderer?.let { previous ->
            remoteVideoTrack?.removeSink(previous)
        }
        activeRenderer = renderer
        renderer.init(
            eglBase.eglBaseContext,
            object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {
                    onFirstFrameRendered()
                }

                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {}
            },
        )
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)
        renderer.setZOrderMediaOverlay(false)
        remoteVideoTrack?.addSink(renderer)
    }

    fun detachSurfaceRenderer(renderer: SurfaceViewRenderer) {
        remoteVideoTrack?.removeSink(renderer)
        if (activeRenderer === renderer) {
            activeRenderer = null
        }
        runCatching { renderer.release() }
    }

    fun setRemoteAudioMuted(muted: Boolean) {
        remoteAudioTrack?.setEnabled(!muted)
    }

    fun setTwoWayMicEnabled(enabled: Boolean): Boolean {
        val track = localAudioTrack ?: return false
        track.setEnabled(enabled)
        return true
    }

    fun closeActiveSession() {
        activeRenderer?.let { renderer ->
            remoteVideoTrack?.removeSink(renderer)
        }
        remoteVideoTrack = null
        remoteAudioTrack = null
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { localAudioSource?.dispose() }
        localAudioSource = null
        runCatching { dataChannel?.close() }
        runCatching { dataChannel?.dispose() }
        dataChannel = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }
}
