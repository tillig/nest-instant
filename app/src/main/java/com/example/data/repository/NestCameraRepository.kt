package com.example.data.repository

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.example.data.auth.NestOAuthManager
import com.example.data.local.CachedCameraDao
import com.example.data.local.CachedCameraEntity
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.StreamProtocol
import com.example.data.remote.ExecuteCommandRequest
import com.example.data.remote.NetworkModule
import com.example.data.remote.PubSubAckRequest
import com.example.data.remote.PubSubApiService
import com.example.data.remote.PubSubPullRequest
import com.example.data.remote.PubSubReceivedMessageDto
import com.example.data.remote.SdmApiService
import com.example.data.remote.SdmDeviceDto
import com.example.notifications.NestPubSubEventParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import retrofit2.HttpException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class SdmRateLimitException(
    message: String,
    val retryAfterMs: Long? = null,
    cause: HttpException? = null,
) : IllegalStateException(message, cause)

data class NegotiatedStreamResult(
    val protocol: StreamProtocol,
    val mediaSessionId: String?,
    val answerSdp: String?,
    val rtspUrl: String?,
    val streamExtensionToken: String?,
    val expiresAtEpochMs: Long,
    val signalingMs: Long,
)

class NestCameraRepository(
    private val sdmApi: SdmApiService,
    private val oAuthManager: NestOAuthManager,
    private val cameraDao: CachedCameraDao,
    private val prefsStore: TokenAndPrefsStore,
    private val pubSubApi: PubSubApiService = NetworkModule.pubSubApi,
    private val snapshotFetcher: suspend (url: String, token: String) -> ByteArray? = { url, token ->
        NetworkModule.downloadEventSnapshotBytes(url, token)
    },
) {
    fun observeCameras(): Flow<List<NestCamera>> {
        return combine(
            cameraDao.observeCameras(),
            prefsStore.preferencesFlow,
        ) { cached, prefs ->
            val pinnedId = prefs.pinnedCameraId
            cached.map { it.toDomain(pinnedId) }
                .sortedWith(
                    compareByDescending<NestCamera> { it.isPinnedDoorbell }
                        .thenByDescending { it.type == CameraDeviceType.DOORBELL }
                        .thenBy { it.displayName.lowercase(Locale.ROOT) }
                )
        }
    }

    suspend fun getCachedCameras(): List<NestCamera> {
        val pinnedId = prefsStore.preferencesFlow.first().pinnedCameraId
        return cameraDao.getAllCameras().map { it.toDomain(pinnedId) }
    }

    /**
     * Fetches all live-stream-capable Nest camera and doorbell devices from the Google
     * Smart Device Management (SDM) API using the provided OAuth access token (or the
     * active OAuth session token via [NestOAuthManager.getValidAccessToken]), then updates
     * the local Room cache for instant cold-start streaming.
     */
    suspend fun fetchNestCameraDevices(
        accessToken: String? = null,
    ): Result<List<NestCamera>> {
        return try {
            val config = oAuthManager.getConfigStatus()
            require(config.isProjectIdConfigured) {
                "NEST_SDM_PROJECT_ID is not configured in the environment."
            }

            val resolvedToken = accessToken?.takeIf { it.isNotBlank() }
                ?: oAuthManager.getValidAccessToken().getOrThrow()

            val response = sdmApi.listDevices(
                bearerToken = "Bearer $resolvedToken",
                projectId = config.projectId,
            )

            val pinnedId = prefsStore.preferencesFlow.first().pinnedCameraId
            val existingLatencies = cameraDao.getAllCameras().associate { it.id to it.lastLatencyMs }

            val cameras = response.devices
                .orEmpty()
                .mapNotNull { dto -> parseCameraDto(dto, pinnedId) }
                .map { cam -> cam.copy(lastLatencyMs = existingLatencies[cam.id]) }
                .sortedWith(
                    compareByDescending<NestCamera> { it.isPinnedDoorbell }
                        .thenByDescending { it.type == CameraDeviceType.DOORBELL }
                        .thenBy { it.displayName.lowercase(Locale.ROOT) }
                )

            cameraDao.clearAll()
            if (cameras.isNotEmpty()) {
                cameraDao.upsertAll(cameras.map { CachedCameraEntity.fromDomain(it) })
            }

            Result.success(cameras)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            val friendlyMessage = when (e.code()) {
                401 -> "Nest OAuth token expired or revoked. Please reconnect your Google Nest account."
                403 -> "Access denied by Nest SDM API. Ensure camera permissions are enabled in Partner Connections."
                404 -> "Device Access project not found. Check NEST_SDM_PROJECT_ID."
                429 -> "Nest API rate limit reached. Wait a few seconds and pull to refresh."
                else -> "Failed to fetch Nest cameras (HTTP ${e.code()})."
            }
            Result.failure(IllegalStateException(friendlyMessage, e))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun refreshCamerasFromCloud(): Result<List<NestCamera>> = fetchNestCameraDevices()

    /**
     * Requests a WebRTC stream session from the Nest SDM API (`GenerateWebRtcStream`) for a specific
     * [deviceId] using the provided local [offerSdp], returning the remote `answerSdp` and `mediaSessionId`.
     * Note: Nest SDM WebRTC uses SDP offer/answer negotiation rather than a playable stream URL.
     */
    suspend fun requestWebRtcStream(
        deviceId: String,
        offerSdp: String,
    ): Result<NegotiatedStreamResult> {
        return try {
            val config = oAuthManager.getConfigStatus()
            require(config.isProjectIdConfigured) {
                "NEST_SDM_PROJECT_ID is not configured in the environment."
            }
            val token = oAuthManager.getValidAccessToken().getOrThrow()
            val t0 = SystemClock.elapsedRealtime()
            val response = sdmApi.executeCommand(
                bearerToken = "Bearer $token",
                projectId = config.projectId,
                deviceId = deviceId,
                body = ExecuteCommandRequest(
                    command = "sdm.devices.commands.CameraLiveStream.GenerateWebRtcStream",
                    params = mapOf("offerSdp" to offerSdp),
                ),
            )
            val signalingMs = SystemClock.elapsedRealtime() - t0
            val results = response.results
                ?: throw IllegalStateException("Empty WebRTC stream response from Nest SDM.")

            val answerSdp = results["answerSdp"] as? String
                ?: throw IllegalStateException("Missing answerSdp in Nest SDM response.")
            val mediaSessionId = results["mediaSessionId"] as? String
            val expiresAt = parseIsoTimestampMs(results["expiresAt"] as? String)

            Result.success(
                NegotiatedStreamResult(
                    protocol = StreamProtocol.WEB_RTC,
                    mediaSessionId = mediaSessionId,
                    answerSdp = answerSdp,
                    rtspUrl = null,
                    streamExtensionToken = null,
                    expiresAtEpochMs = expiresAt,
                    signalingMs = signalingMs,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            Result.failure(mapStreamHttpException(e, "WebRTC"))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /**
     * Requests a low-latency RTSP stream URL (`GenerateRtspStream`) from the Nest SDM API for a
     * specific [deviceId], returning a [NegotiatedStreamResult] with `rtspUrl` for Media3 playback.
     */
    suspend fun requestRtspStreamUrl(
        deviceId: String,
    ): Result<NegotiatedStreamResult> {
        return try {
            val config = oAuthManager.getConfigStatus()
            require(config.isProjectIdConfigured) {
                "NEST_SDM_PROJECT_ID is not configured in the environment."
            }
            val token = oAuthManager.getValidAccessToken().getOrThrow()
            val t0 = SystemClock.elapsedRealtime()
            val response = sdmApi.executeCommand(
                bearerToken = "Bearer $token",
                projectId = config.projectId,
                deviceId = deviceId,
                body = ExecuteCommandRequest(
                    command = "sdm.devices.commands.CameraLiveStream.GenerateRtspStream",
                    params = emptyMap(),
                ),
            )
            val signalingMs = SystemClock.elapsedRealtime() - t0
            val results = response.results
                ?: throw IllegalStateException("Empty RTSP stream response from Nest SDM.")

            val streamUrls = results["streamUrls"] as? Map<*, *>
            val rtspUrl = streamUrls?.get("rtspUrl") as? String
                ?: throw IllegalStateException("Missing rtspUrl in Nest SDM response.")
            val extensionToken = results["streamExtensionToken"] as? String
            val expiresAt = parseIsoTimestampMs(results["expiresAt"] as? String)

            Result.success(
                NegotiatedStreamResult(
                    protocol = StreamProtocol.RTSP,
                    mediaSessionId = null,
                    answerSdp = null,
                    rtspUrl = rtspUrl,
                    streamExtensionToken = extensionToken,
                    expiresAtEpochMs = expiresAt,
                    signalingMs = signalingMs,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            Result.failure(mapStreamHttpException(e, "RTSP"))
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    /**
     * Requests a live stream for [deviceId] from the Nest SDM API. Uses `GenerateWebRtcStream` when
     * [preferWebRtc] is true and [offerSdp] is provided, falling back to `GenerateRtspStream`
     * (Media3-playable `rtspUrl`) when RTSP is preferred, no WebRTC offer is provided, or the camera
     * only supports RTSP.
     */
    suspend fun requestLiveStreamForDevice(
        deviceId: String,
        offerSdp: String? = null,
        preferWebRtc: Boolean = true,
    ): Result<NegotiatedStreamResult> {
        val cachedCamera = getCachedCameras().firstOrNull { it.id == deviceId }
        val supportsWebRtc = cachedCamera?.supportedProtocols?.contains(StreamProtocol.WEB_RTC) ?: true
        val supportsRtsp = cachedCamera?.supportedProtocols?.contains(StreamProtocol.RTSP) ?: true

        if (preferWebRtc && !offerSdp.isNullOrBlank() && supportsWebRtc) {
            val webRtcResult = requestWebRtcStream(deviceId = deviceId, offerSdp = offerSdp)
            if (webRtcResult.isSuccess || !supportsRtsp) {
                return webRtcResult
            }
            val cause = webRtcResult.exceptionOrNull()
            if (cause is HttpException && cause.code() == 400) {
                return requestRtspStreamUrl(deviceId)
            }
            return webRtcResult
        }

        return requestRtspStreamUrl(deviceId)
    }

    suspend fun startWebRtcStream(
        camera: NestCamera,
        offerSdp: String,
    ): Result<NegotiatedStreamResult> = requestWebRtcStream(deviceId = camera.id, offerSdp = offerSdp)

    suspend fun extendWebRtcStream(cameraId: String, mediaSessionId: String): Result<Long> = try {
        val projectId = oAuthManager.getConfigStatus().projectId
        val token = oAuthManager.getValidAccessToken().getOrThrow()
        val response = sdmApi.executeCommand(
            bearerToken = "Bearer $token",
            projectId = projectId,
            deviceId = cameraId,
            body = ExecuteCommandRequest(
                command = "sdm.devices.commands.CameraLiveStream.ExtendWebRtcStream",
                params = mapOf("mediaSessionId" to mediaSessionId),
            ),
        )
        Result.success(parseIsoTimestampMs(response.results?.get("expiresAt") as? String))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun stopWebRtcStream(cameraId: String, mediaSessionId: String): Result<Unit> = try {
        val projectId = oAuthManager.getConfigStatus().projectId
        val token = oAuthManager.getValidAccessToken().getOrThrow()
        sdmApi.executeCommand(
            bearerToken = "Bearer $token",
            projectId = projectId,
            deviceId = cameraId,
            body = ExecuteCommandRequest(
                command = "sdm.devices.commands.CameraLiveStream.StopWebRtcStream",
                params = mapOf("mediaSessionId" to mediaSessionId),
            ),
        )
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun startRtspStream(camera: NestCamera): Result<NegotiatedStreamResult> =
        requestRtspStreamUrl(deviceId = camera.id)

    private fun mapStreamHttpException(e: HttpException, protocolLabel: String): IllegalStateException {
        if (e.code() == 429) {
            val retryAfterSeconds = e.response()?.headers()?.get("Retry-After")?.trim()?.toLongOrNull()
            val retryAfterMs = retryAfterSeconds?.let { (it * 1000L).coerceIn(1_500L, 15_000L) }
            return SdmRateLimitException(
                message = "Nest temporarily rate-limited $protocolLabel streaming (HTTP 429).",
                retryAfterMs = retryAfterMs,
                cause = e,
            )
        }
        val message = when (e.code()) {
            400 -> "$protocolLabel live stream command rejected for this Nest camera."
            401 -> "Nest OAuth token expired or revoked. Please reconnect your Google Nest account."
            403 -> "Access denied by Nest SDM API. Ensure camera stream permissions are granted."
            404 -> "Nest camera device not found in Device Access project."
            else -> "Failed to start $protocolLabel stream (HTTP ${e.code()})."
        }
        return IllegalStateException(message, e)
    }

    suspend fun extendRtspStream(cameraId: String, extensionToken: String): Result<Long> = try {
        val projectId = oAuthManager.getConfigStatus().projectId
        val token = oAuthManager.getValidAccessToken().getOrThrow()
        val response = sdmApi.executeCommand(
            bearerToken = "Bearer $token",
            projectId = projectId,
            deviceId = cameraId,
            body = ExecuteCommandRequest(
                command = "sdm.devices.commands.CameraLiveStream.ExtendRtspStream",
                params = mapOf("streamExtensionToken" to extensionToken),
            ),
        )
        Result.success(parseIsoTimestampMs(response.results?.get("expiresAt") as? String))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun stopRtspStream(cameraId: String, extensionToken: String): Result<Unit> = try {
        val projectId = oAuthManager.getConfigStatus().projectId
        val token = oAuthManager.getValidAccessToken().getOrThrow()
        sdmApi.executeCommand(
            bearerToken = "Bearer $token",
            projectId = projectId,
            deviceId = cameraId,
            body = ExecuteCommandRequest(
                command = "sdm.devices.commands.CameraLiveStream.StopRtspStream",
                params = mapOf("streamExtensionToken" to extensionToken),
            ),
        )
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    suspend fun fetchDoorbellEventSnapshot(
        deviceId: String,
        eventId: String,
    ): Result<Bitmap?> {
        return try {
            val config = oAuthManager.getConfigStatus()
            require(config.isProjectIdConfigured) {
                "NEST_SDM_PROJECT_ID is not configured in the environment."
            }
            val token = oAuthManager.getValidAccessToken().getOrThrow()
            val response = sdmApi.executeCommand(
                bearerToken = "Bearer $token",
                projectId = config.projectId,
                deviceId = deviceId,
                body = ExecuteCommandRequest(
                    command = "sdm.devices.commands.CameraEventImage.GenerateImage",
                    params = mapOf("eventId" to eventId),
                ),
            )
            val results = response.results
                ?: return Result.success(null)
            val imageUrl = results["url"] as? String
                ?: return Result.success(null)
            val basicToken = results["token"] as? String
                ?: return Result.success(null)
            val bytes = snapshotFetcher(imageUrl, basicToken)
            val bitmap = if (bytes != null && bytes.isNotEmpty()) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } else {
                null
            }
            Result.success(bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun pullPubSubMessages(
        subscriptionPath: String,
        returnImmediately: Boolean = false,
    ): Result<List<PubSubReceivedMessageDto>> {
        return try {
            val normalized = NestPubSubEventParser.normalizeSubscriptionPath(subscriptionPath)
            require(NestPubSubEventParser.isValidSubscriptionPath(normalized)) {
                "Invalid Pub/Sub subscription path. Use projects/<project>/subscriptions/<subscription>."
            }
            val token = oAuthManager.getValidAccessToken().getOrThrow()
            val response = pubSubApi.pull(
                bearerToken = "Bearer $token",
                subscriptionPath = normalized,
                body = PubSubPullRequest(
                    maxMessages = 10,
                    returnImmediately = returnImmediately,
                ),
            )
            Result.success(response.receivedMessages.orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun acknowledgePubSubMessages(
        subscriptionPath: String,
        ackIds: List<String>,
    ): Result<Unit> {
        if (ackIds.isEmpty()) return Result.success(Unit)
        return try {
            val normalized = NestPubSubEventParser.normalizeSubscriptionPath(subscriptionPath)
            val token = oAuthManager.getValidAccessToken().getOrThrow()
            pubSubApi.acknowledge(
                bearerToken = "Bearer $token",
                subscriptionPath = normalized,
                body = PubSubAckRequest(ackIds = ackIds),
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun recordMeasuredLatency(cameraId: String, latencyMs: Long) {
        cameraDao.updateLatency(cameraId, latencyMs)
    }

    suspend fun clearAllLocalData() {
        cameraDao.clearAll()
        prefsStore.clearAuthSession()
    }

    internal fun parseCameraDto(dto: SdmDeviceDto, pinnedCameraId: String? = null): NestCamera? {
        val traits = dto.traits.orEmpty()
        val liveStreamTrait = traits["sdm.devices.traits.CameraLiveStream"] ?: return null
        val isDoorbell = dto.type.contains("DOORBELL", ignoreCase = true) ||
            traits.containsKey("sdm.devices.traits.DoorbellChime")
        val isSupportedDevice = isDoorbell ||
            dto.type.contains("CAMERA", ignoreCase = true) ||
            dto.type.contains("DISPLAY", ignoreCase = true)
        if (!isSupportedDevice) return null

        val id = dto.name.substringAfterLast('/')
        val infoTrait = traits["sdm.devices.traits.Info"]
        val customName = (infoTrait?.get("customName") as? String)?.takeIf { it.isNotBlank() }
        val roomName = dto.parentRelations
            ?.firstOrNull()
            ?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: if (isDoorbell) "Entryway" else "Home"

        val displayName = customName ?: if (isDoorbell) "$roomName Doorbell" else "$roomName Camera"

        val rawProtocols = (liveStreamTrait["supportedProtocols"] as? List<*>)
            ?.mapNotNull { it as? String }
            .orEmpty()

        val protocols = rawProtocols.mapNotNull { raw ->
            when (raw.uppercase(Locale.ROOT)) {
                "WEB_RTC" -> StreamProtocol.WEB_RTC
                "RTSP" -> StreamProtocol.RTSP
                else -> null
            }
        }.ifEmpty { listOf(StreamProtocol.WEB_RTC) }

        val supportsTwoWay = traits.containsKey("sdm.devices.traits.CameraAudio") ||
            protocols.contains(StreamProtocol.WEB_RTC)
        val (batteryPercent, isBatteryCharging) = parseBatteryStatus(traits)
        val connectivityTrait = traits["sdm.devices.traits.Connectivity"]
        val connectivityStatus = connectivityTrait?.get("status") as? String
        val isOffline = connectivityStatus?.equals("OFFLINE", ignoreCase = true) == true ||
            (connectivityTrait?.get("online") as? Boolean) == false

        val supportsEventImage = traits.containsKey("sdm.devices.traits.CameraEventImage")

        return NestCamera(
            id = id,
            resourceName = dto.name,
            displayName = displayName,
            roomName = roomName,
            type = if (isDoorbell) CameraDeviceType.DOORBELL else CameraDeviceType.CAMERA,
            supportedProtocols = protocols,
            supportsTwoWayAudio = supportsTwoWay,
            isPinnedDoorbell = id == pinnedCameraId,
            batteryPercent = batteryPercent,
            isBatteryCharging = isBatteryCharging,
            isOffline = isOffline,
            supportsEventImage = supportsEventImage,
        )
    }

    private fun parseBatteryStatus(traits: Map<String, Map<String, Any>>): Pair<Int?, Boolean> {
        val candidateKeys = listOf(
            "sdm.devices.traits.Battery",
            "sdm.devices.traits.CameraBattery",
            "action.devices.traits.EnergyStorage",
        )
        val batteryTrait = candidateKeys.firstNotNullOfOrNull { traits[it] }
            ?: traits.entries.firstOrNull { (key, _) ->
                key.endsWith(".Battery", ignoreCase = true) ||
                    key.endsWith(".CameraBattery", ignoreCase = true) ||
                    key.endsWith(".EnergyStorage", ignoreCase = true)
            }?.value
            ?: return null to false

        val directPercent = listOf(
            batteryTrait["percentRemaining"],
            batteryTrait["batteryPercentage"],
            batteryTrait["batteryPercent"],
            batteryTrait["batteryLevel"],
        ).firstNotNullOfOrNull { raw -> parsePercentNumber(raw) }

        val capacityPercent = (batteryTrait["capacityRemaining"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.firstOrNull { entry ->
                (entry["unit"] as? String).equals("PERCENTAGE", ignoreCase = true)
            }
            ?.get("rawValue")
            ?.let { parsePercentNumber(it) }

        val percent = directPercent ?: capacityPercent
        val chargingFlag = (batteryTrait["isCharging"] as? Boolean)
            ?: (batteryTrait["charging"] as? Boolean)
            ?: (batteryTrait["chargingState"] as? String)?.let { state ->
                state.contains("CHARGING", ignoreCase = true) &&
                    !state.contains("NOT_CHARGING", ignoreCase = true) &&
                    !state.contains("DISCHARGING", ignoreCase = true)
            }
            ?: (batteryTrait["status"] as? String)?.let { status ->
                status.contains("CHARGING", ignoreCase = true) &&
                    !status.contains("NOT_CHARGING", ignoreCase = true) &&
                    !status.contains("DISCHARGING", ignoreCase = true)
            }
            ?: false

        return percent to chargingFlag
    }

    private fun parsePercentNumber(raw: Any?): Int? {
        val number = (raw as? Number)?.toDouble() ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        val normalized = if (number > 0.0 && number < 1.0) {
            kotlin.math.round(number * 100.0).toInt()
        } else {
            kotlin.math.round(number).toInt()
        }
        return normalized.coerceIn(0, 100)
    }

    private fun parseIsoTimestampMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return System.currentTimeMillis() + 270_000L
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(raw)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return System.currentTimeMillis() + 270_000L
    }
}
