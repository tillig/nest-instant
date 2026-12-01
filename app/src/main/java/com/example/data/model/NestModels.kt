package com.example.data.model

enum class StreamProtocol {
    WEB_RTC,
    RTSP,
    UNKNOWN,
}

enum class CameraDeviceType {
    DOORBELL,
    CAMERA,
}

data class NestCamera(
    val id: String,
    val resourceName: String,
    val displayName: String,
    val roomName: String,
    val type: CameraDeviceType,
    val supportedProtocols: List<StreamProtocol>,
    val supportsTwoWayAudio: Boolean,
    val isPinnedDoorbell: Boolean = false,
    val lastLatencyMs: Long? = null,
    val batteryPercent: Int? = null,
    val isBatteryCharging: Boolean = false,
    val isOffline: Boolean = false,
    val supportsEventImage: Boolean = false,
) {
    fun preferredProtocol(preferWebRtc: Boolean): StreamProtocol {
        return when {
            preferWebRtc && supportedProtocols.contains(StreamProtocol.WEB_RTC) -> StreamProtocol.WEB_RTC
            supportedProtocols.contains(StreamProtocol.RTSP) -> StreamProtocol.RTSP
            supportedProtocols.contains(StreamProtocol.WEB_RTC) -> StreamProtocol.WEB_RTC
            else -> StreamProtocol.UNKNOWN
        }
    }
}

sealed interface StreamState {
    data object Idle : StreamState
    data class Negotiating(
        val cameraId: String,
        val protocol: StreamProtocol,
        val startedAtElapsedMs: Long,
    ) : StreamState

    data class Live(
        val cameraId: String,
        val protocol: StreamProtocol,
        val mediaSessionId: String?,
        val rtspUrl: String?,
        val streamExtensionToken: String?,
        val expiresAtEpochMs: Long,
        val signalingMs: Long,
        val firstFrameMs: Long?,
        val isAudioMuted: Boolean,
        val isTwoWayMicActive: Boolean,
    ) : StreamState

    data class Error(
        val cameraId: String,
        val message: String,
    ) : StreamState
}

data class VerifiedGoogleAccount(
    val email: String,
    val displayName: String?,
    val idToken: String,
)

data class AuthSession(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochMs: Long,
    val accountEmail: String? = null,
) {
    fun isAccessTokenFresh(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        return accessToken.isNotBlank() && nowEpochMs < (expiresAtEpochMs - 60_000L)
    }
}

data class AppPreferences(
    val preferWebRtc: Boolean = true,
    val muteOnStart: Boolean = true,
    val rtspBufferMs: Int = 150,
    val pinnedCameraId: String? = null,
    val showStreamingDiagnostics: Boolean = false,
    val notificationPromptShown: Boolean = false,
    val pubSubSubscription: String = "",
    val pubSubMonitorEnabled: Boolean = false,
)

data class SdmConfigStatus(
    val projectId: String,
    val clientId: String,
    val hasClientSecret: Boolean,
    val pubSubSubscription: String = "",
) {
    val isProjectIdConfigured: Boolean
        get() = projectId.isNotBlank() && projectId != "YOUR_DEVICE_ACCESS_PROJECT_ID"

    val isClientIdConfigured: Boolean
        get() = clientId.isNotBlank() && clientId != "YOUR_GOOGLE_OAUTH_CLIENT_ID"

    val configuredPubSubSubscription: String
        get() = pubSubSubscription.trim()
            .takeIf { it.isNotBlank() && it != "YOUR_PUBSUB_SUBSCRIPTION" }
            .orEmpty()

    val isPubSubConfigured: Boolean
        get() = configuredPubSubSubscription.isNotBlank()

    val isReadyForOAuth: Boolean
        get() = isProjectIdConfigured && isClientIdConfigured
}

