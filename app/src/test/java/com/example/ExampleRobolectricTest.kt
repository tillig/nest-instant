package com.example

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.auth.NestOAuthManager
import com.example.data.local.CachedCameraEntity
import com.example.data.local.NestInstantDatabase
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.AuthSession
import com.example.data.model.CameraDeviceType
import com.example.data.model.NestCamera
import com.example.data.model.SdmConfigStatus
import com.example.data.model.StreamProtocol
import com.example.data.model.StreamState
import com.example.data.remote.ExecuteCommandRequest
import com.example.data.remote.ExecuteCommandResponse
import com.example.data.remote.NetworkModule
import com.example.data.remote.SdmApiService
import com.example.data.remote.SdmDeviceDto
import com.example.data.remote.SdmDevicesResponse
import com.example.data.remote.SdmParentRelationDto
import com.example.data.repository.NestCameraRepository
import com.example.streaming.RtspPlayerManager
import com.example.streaming.WebRtcEngine
import com.example.ui.components.CameraGrid
import com.example.ui.components.Media3LivePlayerView
import com.example.ui.theme.NestInstantTheme
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:org.junit.Rule
    val composeRule = createComposeRule()

    @Test
    fun `app name matches NestInstant`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("NestInstant", appName)
    }

    @Test
    fun `camera selects preferred streaming protocol`() {
        val cam = NestCamera(
            id = "cam-1",
            resourceName = "enterprises/p/devices/cam-1",
            displayName = "Front Door",
            roomName = "Porch",
            type = CameraDeviceType.DOORBELL,
            supportedProtocols = listOf(StreamProtocol.RTSP, StreamProtocol.WEB_RTC),
            supportsTwoWayAudio = true,
        )
        assertEquals(StreamProtocol.WEB_RTC, cam.preferredProtocol(preferWebRtc = true))
        assertEquals(StreamProtocol.RTSP, cam.preferredProtocol(preferWebRtc = false))
    }

    @Test
    fun `sdm config status rejects placeholder values`() {
        val placeholder = SdmConfigStatus(
            projectId = "YOUR_DEVICE_ACCESS_PROJECT_ID",
            clientId = "YOUR_GOOGLE_OAUTH_CLIENT_ID",
            hasClientSecret = false,
        )
        assertFalse(placeholder.isReadyForOAuth)

        val configured = SdmConfigStatus(
            projectId = "project-123",
            clientId = "client-abc.apps.googleusercontent.com",
            hasClientSecret = false,
        )
        assertTrue(configured.isReadyForOAuth)
    }

    @Test
    fun `auth session enforces sixty second refresh buffer`() {
        val now = 1_000_000L
        val fresh = AuthSession("tok", "ref", now + 120_000L, "user@example.com")
        val expiringSoon = AuthSession("tok", "ref", now + 30_000L, "user@example.com")

        assertTrue(fresh.isAccessTokenFresh(now))
        assertFalse(expiringSoon.isAccessTokenFresh(now))
    }

    @Test
    fun `cached camera entity round-trips domain model`() {
        val original = NestCamera(
            id = "doorbell-9",
            resourceName = "enterprises/p/devices/doorbell-9",
            displayName = "Front Porch",
            roomName = "Entry",
            type = CameraDeviceType.DOORBELL,
            supportedProtocols = listOf(StreamProtocol.WEB_RTC),
            supportsTwoWayAudio = true,
            isPinnedDoorbell = true,
            lastLatencyMs = 340L,
            batteryPercent = 82,
            isBatteryCharging = true,
            isOffline = true,
        )
        val entity = CachedCameraEntity.fromDomain(original, nowMs = 1234L)
        val restored = entity.toDomain(pinnedCameraId = "doorbell-9")

        assertEquals(original, restored)
    }

    @Test
    fun `partner connection uri includes pkce parameters and omits login_hint`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = NestOAuthManager(TokenAndPrefsStore(context), NetworkModule.oAuthApi)

        val uri = manager.buildPartnerConnectionUri(
            projectId = "proj-999",
            clientId = "env-client-id",
            codeChallenge = "challenge-xyz",
            state = "state-123",
        )

        assertEquals("https", uri.scheme)
        assertEquals("nestservices.google.com", uri.host)
        assertEquals("/partnerconnections/proj-999/auth", uri.path)
        assertEquals("env-client-id", uri.getQueryParameter("client_id"))
        assertEquals("challenge-xyz", uri.getQueryParameter("code_challenge"))
        assertEquals("S256", uri.getQueryParameter("code_challenge_method"))
        assertEquals("state-123", uri.getQueryParameter("state"))
        assertEquals(
            "https://www.googleapis.com/auth/sdm.service openid email",
            uri.getQueryParameter("scope"),
        )
        assertEquals("com.aistudio.nestinstant.xrtkqz:/oauth2redirect", uri.getQueryParameter("redirect_uri"))
        assertNull(uri.getQueryParameter("login_hint"))
    }

    @Test
    fun `parseCameraDto filters thermostats and parses doorbell camera and display traits`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = NestOAuthManager(prefsStore, NetworkModule.oAuthApi)
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val doorbellDto = SdmDeviceDto(
                name = "enterprises/proj/devices/door-1",
                type = "sdm.devices.types.DOORBELL",
                traits = mapOf(
                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Door"),
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                    "sdm.devices.traits.CameraAudio" to emptyMap(),
                ),
                parentRelations = listOf(SdmParentRelationDto(displayName = "Porch")),
            )
            val displayCamDto = SdmDeviceDto(
                name = "enterprises/proj/devices/hub-1",
                type = "sdm.devices.types.DISPLAY",
                traits = mapOf(
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                ),
                parentRelations = listOf(SdmParentRelationDto(displayName = "Kitchen")),
            )
            val thermostatDto = SdmDeviceDto(
                name = "enterprises/proj/devices/therm-1",
                type = "sdm.devices.types.THERMOSTAT",
                traits = mapOf("sdm.devices.traits.ThermostatTemperatureSetpoint" to emptyMap()),
            )

            val parsedDoorbell = repo.parseCameraDto(doorbellDto, pinnedCameraId = "door-1")
            assertEquals("door-1", parsedDoorbell?.id)
            assertEquals(CameraDeviceType.DOORBELL, parsedDoorbell?.type)
            assertEquals("Front Door", parsedDoorbell?.displayName)
            assertTrue(parsedDoorbell?.isPinnedDoorbell == true)
            assertEquals(listOf(StreamProtocol.WEB_RTC), parsedDoorbell?.supportedProtocols)

            val parsedDisplay = repo.parseCameraDto(displayCamDto)
            assertEquals("hub-1", parsedDisplay?.id)
            assertEquals(CameraDeviceType.CAMERA, parsedDisplay?.type)
            assertEquals("Kitchen Camera", parsedDisplay?.displayName)
            assertEquals(listOf(StreamProtocol.RTSP), parsedDisplay?.supportedProtocols)

            assertNull(repo.parseCameraDto(thermostatDto))
        } finally {
            db.close()
        }
    }

    @Test
    fun `fetchNestCameraDevices maps HTTP 401 to friendly reconnect error`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )
            }
            val unauthorizedApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse {
                    assertEquals("Bearer oauth-token-123", bearerToken)
                    assertEquals("test-project-id", projectId)
                    throw HttpException(
                        Response.error<SdmDevicesResponse>(
                            401,
                            "Unauthorized".toResponseBody("text/plain".toMediaType()),
                        )
                    )
                }

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse = ExecuteCommandResponse()
            }

            val repo = NestCameraRepository(
                sdmApi = unauthorizedApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val result = repo.fetchNestCameraDevices(accessToken = "oauth-token-123")
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message?.contains("expired or revoked") == true)
        } finally {
            db.close()
        }
    }

    @Test
    fun `cameraGrid renders all fetched devices in Material 3 cards`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val devices = listOf(
            NestCamera(
                id = "door-1",
                resourceName = "enterprises/p/devices/door-1",
                displayName = "Front Doorbell",
                roomName = "Porch",
                type = CameraDeviceType.DOORBELL,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                isPinnedDoorbell = true,
            ),
            NestCamera(
                id = "cam-2",
                resourceName = "enterprises/p/devices/cam-2",
                displayName = "Backyard Floodlight",
                roomName = "Patio",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
            ),
        )

        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = devices,
                    streamStates = emptyMap(),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }

        composeRule.onNodeWithTag("camera_grid").assertIsDisplayed()
        composeRule.onNodeWithTag("camera_card_door-1").assertIsDisplayed()
        composeRule.onNodeWithTag("camera_card_cam-2").assertIsDisplayed()
        composeRule.onNodeWithText("Front Doorbell").assertIsDisplayed()
        composeRule.onNodeWithText("Backyard Floodlight").assertIsDisplayed()
    }

    @Test
    fun `requestRtspStreamUrl fetches playable stream URL from SDM for deviceId`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> =
                    Result.success("valid-oauth-token")
            }

            var capturedDeviceId: String? = null
            var capturedCommand: String? = null
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse()

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    assertEquals("Bearer valid-oauth-token", bearerToken)
                    assertEquals("test-project-id", projectId)
                    capturedDeviceId = deviceId
                    capturedCommand = body.command
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.nest.example/live/abc?auth=1"),
                            "streamExtensionToken" to "ext-token-99",
                            "expiresAt" to "2026-11-29T18:00:00.000Z",
                        )
                    )
                }
            }

            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val result = repo.requestRtspStreamUrl(deviceId = "front-doorbell-42")
            assertTrue(result.isSuccess)
            val negotiated = result.getOrThrow()
            assertEquals("front-doorbell-42", capturedDeviceId)
            assertEquals("sdm.devices.commands.CameraLiveStream.GenerateRtspStream", capturedCommand)
            assertEquals(StreamProtocol.RTSP, negotiated.protocol)
            assertEquals("rtsps://stream.nest.example/live/abc?auth=1", negotiated.rtspUrl)
            assertEquals("ext-token-99", negotiated.streamExtensionToken)
        } finally {
            db.close()
        }
    }

    @Test
    fun `requestWebRtcStream sends offerSdp and parses answerSdp for deviceId`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> =
                    Result.success("valid-oauth-token")
            }

            var capturedOffer: Any? = null
            var capturedCommand: String? = null
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse()

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    assertEquals("cam-webrtc-7", deviceId)
                    capturedCommand = body.command
                    capturedOffer = body.params["offerSdp"]
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "answerSdp" to "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n",
                            "mediaSessionId" to "media-session-77",
                            "expiresAt" to "2026-11-29T18:05:00.000Z",
                        )
                    )
                }
            }

            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val result = repo.requestLiveStreamForDevice(
                deviceId = "cam-webrtc-7",
                offerSdp = "v=0\r\nlocal-offer",
                preferWebRtc = true,
            )
            assertTrue(result.isSuccess)
            val negotiated = result.getOrThrow()
            assertEquals("sdm.devices.commands.CameraLiveStream.GenerateWebRtcStream", capturedCommand)
            assertEquals("v=0\r\nlocal-offer", capturedOffer)
            assertEquals(StreamProtocol.WEB_RTC, negotiated.protocol)
            assertEquals("media-session-77", negotiated.mediaSessionId)
            assertTrue(negotiated.answerSdp?.startsWith("v=0") == true)
        } finally {
            db.close()
        }
    }

    @Test
    fun `rtspPlayerManager integrates stream URL into Media3LivePlayerView`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = RtspPlayerManager(context)
        val player = manager.playStreamUrl(
            streamUrl = "rtsps://stream.nest.example/live/demo",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        try {
            assertEquals(0f, player.volume)
            assertTrue(player.playWhenReady)

            composeRule.setContent {
                NestInstantTheme {
                    Media3LivePlayerView(exoPlayer = player)
                }
            }

            composeRule.onNodeWithTag("rtsp_surface").assertIsDisplayed()
        } finally {
            manager.release()
        }
    }

    @Test
    fun `cameraGrid triggers onRefresh when pulled down`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val devices = listOf(
            NestCamera(
                id = "door-1",
                resourceName = "enterprises/p/devices/door-1",
                displayName = "Front Doorbell",
                roomName = "Porch",
                type = CameraDeviceType.DOORBELL,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                isPinnedDoorbell = true,
            ),
        )
        var refreshCount = 0

        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = devices,
                    streamStates = emptyMap(),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    isRefreshing = false,
                    onRefresh = { refreshCount++ },
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }

        composeRule.onNodeWithTag("camera_grid_pull_to_refresh").assertIsDisplayed()
        composeRule.onNodeWithTag("camera_grid").performTouchInput {
            swipeDown(startY = 100f, endY = 900f)
        }
        composeRule.waitForIdle()
        assertEquals(1, refreshCount)
    }

    @Test
    fun `parseCameraDto parses optional battery percentage and charging state from SDM traits`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = NestOAuthManager(prefsStore, NetworkModule.oAuthApi)
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val batteryDoorbellDto = SdmDeviceDto(
                name = "enterprises/proj/devices/door-bat",
                type = "sdm.devices.types.DOORBELL",
                traits = mapOf(
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                    "sdm.devices.traits.Battery" to mapOf(
                        "percentRemaining" to 76,
                        "isCharging" to true,
                    ),
                ),
            )
            val wiredCameraDto = SdmDeviceDto(
                name = "enterprises/proj/devices/cam-wired",
                type = "sdm.devices.types.CAMERA",
                traits = mapOf(
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                ),
            )

            val parsedBattery = repo.parseCameraDto(batteryDoorbellDto)
            assertEquals(76, parsedBattery?.batteryPercent)
            assertTrue(parsedBattery?.isBatteryCharging == true)

            val parsedWired = repo.parseCameraDto(wiredCameraDto)
            assertNull(parsedWired?.batteryPercent)
            assertFalse(parsedWired?.isBatteryCharging == true)
        } finally {
            db.close()
        }
    }

    @Test
    fun `cameraGrid renders battery badge and percentage for cameras reporting battery telemetry`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val devices = listOf(
            NestCamera(
                id = "door-1",
                resourceName = "enterprises/p/devices/door-1",
                displayName = "Front Doorbell",
                roomName = "Porch",
                type = CameraDeviceType.DOORBELL,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                isPinnedDoorbell = true,
                batteryPercent = 82,
                isBatteryCharging = false,
            ),
            NestCamera(
                id = "cam-2",
                resourceName = "enterprises/p/devices/cam-2",
                displayName = "Garden Cam",
                roomName = "Yard",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                batteryPercent = 12,
                isBatteryCharging = false,
            ),
            NestCamera(
                id = "cam-wired",
                resourceName = "enterprises/p/devices/cam-wired",
                displayName = "Garage Cam",
                roomName = "Garage",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                batteryPercent = null,
            ),
        )

        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = devices,
                    streamStates = emptyMap(),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }

        composeRule.onNodeWithTag("battery_badge_door-1", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("82%").assertIsDisplayed()

        composeRule.onNodeWithTag("camera_grid").performScrollToNode(hasTestTag("camera_card_cam-2"))
        composeRule.onNodeWithTag("battery_badge_cam-2", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("12%").assertIsDisplayed()

        composeRule.onNodeWithTag("camera_grid").performScrollToNode(hasTestTag("camera_card_cam-wired"))
        composeRule.onNodeWithTag("battery_badge_cam-wired", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `parseCameraDto parses Connectivity OFFLINE and ONLINE traits`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = NestOAuthManager(prefsStore, NetworkModule.oAuthApi)
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val offlineDto = SdmDeviceDto(
                name = "enterprises/proj/devices/cam-offline",
                type = "sdm.devices.types.CAMERA",
                traits = mapOf(
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                    "sdm.devices.traits.Connectivity" to mapOf("status" to "OFFLINE"),
                ),
            )
            val onlineDto = SdmDeviceDto(
                name = "enterprises/proj/devices/cam-online",
                type = "sdm.devices.types.CAMERA",
                traits = mapOf(
                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                ),
            )

            assertTrue(repo.parseCameraDto(offlineDto)?.isOffline == true)
            assertFalse(repo.parseCameraDto(onlineDto)?.isOffline == true)
        } finally {
            db.close()
        }
    }

    @Test
    fun `cameraGrid renders offline overlay and status chip only when camera is offline`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val devices = listOf(
            NestCamera(
                id = "door-offline",
                resourceName = "enterprises/p/devices/door-offline",
                displayName = "Side Gate",
                roomName = "Side Yard",
                type = CameraDeviceType.DOORBELL,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                isPinnedDoorbell = true,
                isOffline = true,
            ),
            NestCamera(
                id = "cam-online",
                resourceName = "enterprises/p/devices/cam-online",
                displayName = "Driveway Cam",
                roomName = "Driveway",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                supportsTwoWayAudio = true,
                isOffline = false,
            ),
        )

        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = devices,
                    streamStates = emptyMap(),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }

        composeRule.onNodeWithTag("offline_badge_door-offline", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("offline_overlay_door-offline", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("Offline", useUnmergedTree = true).assertCountEquals(2)

        composeRule.onNodeWithTag("camera_grid").performScrollToNode(hasTestTag("camera_card_cam-online"))
        composeRule.onNodeWithTag("offline_badge_cam-online", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("offline_overlay_cam-online", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun `cameraGrid hides technical latency and protocol labels unless showStreamingDiagnostics is enabled`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rtspManager = RtspPlayerManager(context)
        val player = rtspManager.playStreamUrl(
            cameraId = "door-1",
            streamUrl = "rtsps://stream.nest.example/live/door-1",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        try {
            val devices = listOf(
                NestCamera(
                    id = "door-1",
                    resourceName = "enterprises/p/devices/door-1",
                    displayName = "Front Doorbell",
                    roomName = "Porch",
                    type = CameraDeviceType.DOORBELL,
                    supportedProtocols = listOf(StreamProtocol.RTSP),
                    supportsTwoWayAudio = false,
                    isPinnedDoorbell = true,
                    lastLatencyMs = 887L,
                ),
                NestCamera(
                    id = "cam-2",
                    resourceName = "enterprises/p/devices/cam-2",
                    displayName = "Backyard Cam",
                    roomName = "Yard",
                    type = CameraDeviceType.CAMERA,
                    supportedProtocols = listOf(StreamProtocol.RTSP),
                    supportsTwoWayAudio = false,
                    lastLatencyMs = 923L,
                ),
            )
            val liveStates = mapOf(
                "door-1" to StreamState.Live(
                    cameraId = "door-1",
                    protocol = StreamProtocol.RTSP,
                    mediaSessionId = null,
                    rtspUrl = "rtsps://stream.nest.example/live/door-1",
                    streamExtensionToken = "ext-1",
                    expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
                    signalingMs = 450L,
                    firstFrameMs = 887L,
                    isAudioMuted = true,
                    isTwoWayMicActive = false,
                )
            )

            var showDiagnostics by mutableStateOf(false)
            composeRule.setContent {
                NestInstantTheme {
                    CameraGrid(
                        cameras = devices,
                        streamStates = liveStates,
                        exoPlayers = mapOf("door-1" to player),
                        webRtcEngine = WebRtcEngine(context),
                        deviceSyncError = null,
                        showStreamingDiagnostics = showDiagnostics,
                        onStartStream = {},
                        onToggleMute = {},
                        onToggleTwoWayMic = { _, _ -> },
                        onFirstWebRtcFrame = {},
                        onPinCamera = {},
                        onEnterPip = {},
                        onExpandFocus = {},
                    )
                }
            }

            // Default: friendly LIVE badge, no ms/protocol jargon
            composeRule.onNodeWithText("Live").assertIsDisplayed()
            composeRule.onNodeWithText("RTSP · 887ms").assertDoesNotExist()
            composeRule.onNodeWithText("Last 923ms").assertDoesNotExist()
            composeRule.onNodeWithText("Yard · 923ms").assertDoesNotExist()

            // Advanced diagnostics enabled: protocol and latency appear
            showDiagnostics = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("RTSP · 887ms").assertIsDisplayed()
            composeRule.onNodeWithText("Last 923ms").assertIsDisplayed()
            composeRule.onNodeWithText("Yard · 923ms").assertIsDisplayed()
        } finally {
            rtspManager.release()
        }
    }

    @Test
    fun `viewModel streams multiple online cameras simultaneously and auto-recovers on foreground`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-multi",
                refreshToken = "ref-multi",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val emailFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("resident@example.com")
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override val verifiedAccountEmailFlow: kotlinx.coroutines.flow.Flow<String?> = emailFlow
        }
        val createdPlayers = mutableListOf<androidx.media3.exoplayer.ExoPlayer>()
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer {
                return androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also {
                    it.volume = if (muteAudioOnStart) 0f else 1f
                    createdPlayers.add(it)
                }
            }

            override fun release() {
                createdPlayers.forEach { runCatching { it.release() } }
                createdPlayers.clear()
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            prefsStore.updatePreferWebRtc(false)

            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> =
                    Result.success("tok-multi")
            }

            var generateCalls = 0
            val multiApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse {
                    return SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-1",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Door"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                                ),
                            ),
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/cam-2",
                                type = "sdm.devices.types.CAMERA",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Backyard"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                                ),
                            ),
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/cam-off",
                                type = "sdm.devices.types.CAMERA",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Offline Shed"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "OFFLINE"),
                                ),
                            ),
                        )
                    )
                }

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    if (body.command.endsWith("GenerateRtspStream")) {
                        generateCalls++
                        return ExecuteCommandResponse(
                            results = mapOf(
                                "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.nest.example/live/$deviceId"),
                                "streamExtensionToken" to "ext-$deviceId",
                                "expiresAt" to "2026-11-30T23:59:00.000Z",
                            )
                        )
                    }
                    return ExecuteCommandResponse()
                }
            }

            val repo = NestCameraRepository(
                sdmApi = multiApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                )
            }

            // Wait until both online cameras reach StreamState.Live simultaneously
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(30))
                val states = vm.uiState.value.streamStates
                if (states["door-1"] is StreamState.Live && states["cam-2"] is StreamState.Live) {
                    break
                }
                Thread.sleep(10)
            }

            val statesBeforeSleep = vm.uiState.value.streamStates
            assertTrue(
                "Expected door-1 Live, got streamStates=$statesBeforeSleep auth=${vm.uiState.value.authStatus} syncError=${vm.uiState.value.deviceSyncError} cameras=${vm.uiState.value.cameras.map { it.id }}",
                statesBeforeSleep["door-1"] is StreamState.Live,
            )
            assertTrue(statesBeforeSleep["cam-2"] is StreamState.Live)
            assertFalse(statesBeforeSleep.containsKey("cam-off"))

            // Rapidly switching/stopping one camera must never produce a "Coroutine" cancellation error
            val cam2 = vm.uiState.value.cameras.first { it.id == "cam-2" }
            vm.startStream(cam2, forceRestart = true)
            vm.startStream(cam2, forceRestart = true)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val afterRapidSwitch = vm.uiState.value.streamStateFor("cam-2")
            assertFalse(afterRapidSwitch is StreamState.Error && afterRapidSwitch.message.contains("Coroutine", ignoreCase = true))

            // Simulate phone going to sleep -> streams pause cleanly -> wake restores both streams
            val callsBeforeSleep = generateCalls
            vm.onAppBackgrounded(isChangingConfigurations = false, isInPipMode = false)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(vm.uiState.value.streamStates.isEmpty())

            vm.onAppForegrounded()
            val wakeDeadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < wakeDeadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(30))
                val states = vm.uiState.value.streamStates
                if (states["door-1"] is StreamState.Live && states["cam-2"] is StreamState.Live) {
                    break
                }
                Thread.sleep(10)
            }

            val statesAfterWake = vm.uiState.value.streamStates
            assertTrue(statesAfterWake["door-1"] is StreamState.Live)
            assertTrue(statesAfterWake["cam-2"] is StreamState.Live)
            assertTrue(generateCalls > callsBeforeSleep)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `cameraGrid shows accurate pinned camera badge and opens fullscreen when live video is tapped`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rtspManager = RtspPlayerManager(context)
        val player1 = rtspManager.playStreamUrl(
            cameraId = "cam-yard",
            streamUrl = "rtsps://stream.nest.example/live/cam-yard",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        val player2 = rtspManager.playStreamUrl(
            cameraId = "door-1",
            streamUrl = "rtsps://stream.nest.example/live/door-1",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        try {
            val devices = listOf(
                NestCamera(
                    id = "cam-yard",
                    resourceName = "enterprises/p/devices/cam-yard",
                    displayName = "Backyard Cam",
                    roomName = "Yard",
                    type = CameraDeviceType.CAMERA,
                    supportedProtocols = listOf(StreamProtocol.RTSP),
                    supportsTwoWayAudio = false,
                    isPinnedDoorbell = true,
                ),
                NestCamera(
                    id = "door-1",
                    resourceName = "enterprises/p/devices/door-1",
                    displayName = "Front Doorbell",
                    roomName = "Porch",
                    type = CameraDeviceType.DOORBELL,
                    supportedProtocols = listOf(StreamProtocol.RTSP),
                    supportsTwoWayAudio = false,
                    isPinnedDoorbell = false,
                ),
            )
            val liveStates = mapOf(
                "cam-yard" to StreamState.Live(
                    cameraId = "cam-yard",
                    protocol = StreamProtocol.RTSP,
                    mediaSessionId = null,
                    rtspUrl = "rtsps://stream.nest.example/live/cam-yard",
                    streamExtensionToken = "ext-1",
                    expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
                    signalingMs = 200L,
                    firstFrameMs = 300L,
                    isAudioMuted = true,
                    isTwoWayMicActive = false,
                ),
                "door-1" to StreamState.Live(
                    cameraId = "door-1",
                    protocol = StreamProtocol.RTSP,
                    mediaSessionId = null,
                    rtspUrl = "rtsps://stream.nest.example/live/door-1",
                    streamExtensionToken = "ext-2",
                    expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
                    signalingMs = 200L,
                    firstFrameMs = 300L,
                    isAudioMuted = true,
                    isTwoWayMicActive = false,
                ),
            )
            val expandedIds = mutableListOf<String>()

            composeRule.setContent {
                NestInstantTheme {
                    CameraGrid(
                        cameras = devices,
                        streamStates = liveStates,
                        exoPlayers = mapOf("cam-yard" to player1, "door-1" to player2),
                        webRtcEngine = WebRtcEngine(context),
                        deviceSyncError = null,
                        onStartStream = {},
                        onToggleMute = {},
                        onToggleTwoWayMic = { _, _ -> },
                        onFirstWebRtcFrame = {},
                        onPinCamera = {},
                        onEnterPip = {},
                        onExpandFocus = { expandedIds.add(it.id) },
                    )
                }
            }

            composeRule.onNodeWithText("Pinned · Camera").assertIsDisplayed()
            composeRule.onNodeWithText("Doorbell").assertIsDisplayed()
            composeRule.onNodeWithText("DOORBELL PRIORITY").assertDoesNotExist()
            composeRule.onNodeWithText("Instant Focus").assertDoesNotExist()
            composeRule.onNodeWithTag("pin_camera_cam-yard", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("expand_camera_cam-yard", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("stop_stream_button_cam-yard", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("camera_grid").performScrollToNode(hasTestTag("camera_card_door-1"))
            composeRule.onNodeWithTag("pin_camera_door-1", useUnmergedTree = true).assertIsDisplayed()
            composeRule.onNodeWithTag("expand_camera_door-1", useUnmergedTree = true).assertDoesNotExist()
            composeRule.onNodeWithTag("stop_stream_button_door-1", useUnmergedTree = true).assertDoesNotExist()

            composeRule.onNodeWithTag("video_tap_door-1", useUnmergedTree = true).performClick()
            composeRule.onNodeWithTag("camera_grid").performScrollToNode(hasTestTag("camera_card_cam-yard"))
            composeRule.onNodeWithTag("video_tap_cam-yard", useUnmergedTree = true).performClick()
            assertEquals(listOf("door-1", "cam-yard"), expandedIds)
        } finally {
            rtspManager.release()
        }
    }

    @Test
    fun `liveFocusScreen defaults to fit mode and toggles fillScreen zoom button state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rtspManager = RtspPlayerManager(context)
        val player = rtspManager.playStreamUrl(
            cameraId = "cam-1",
            streamUrl = "rtsps://stream.nest.example/live/cam-1",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        try {
            val cam = NestCamera(
                id = "cam-1",
                resourceName = "enterprises/p/devices/cam-1",
                displayName = "Driveway",
                roomName = "Outside",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.RTSP),
                supportsTwoWayAudio = false,
            )
            val uiState = com.example.ui.viewmodel.NestInstantUiState(
                configStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                ),
                cameras = listOf(cam),
                streamStates = mapOf(
                    "cam-1" to StreamState.Live(
                        cameraId = "cam-1",
                        protocol = StreamProtocol.RTSP,
                        mediaSessionId = null,
                        rtspUrl = "rtsps://stream.nest.example/live/cam-1",
                        streamExtensionToken = "ext-1",
                        expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
                        signalingMs = 200L,
                        firstFrameMs = 300L,
                        isAudioMuted = true,
                        isTwoWayMicActive = false,
                    )
                ),
            )

            composeRule.setContent {
                NestInstantTheme {
                    com.example.ui.screens.LiveFocusScreen(
                        cameraId = "cam-1",
                        uiState = uiState,
                        exoPlayers = mapOf("cam-1" to player),
                        webRtcEngine = WebRtcEngine(context),
                        isInPictureInPictureMode = false,
                        onEnsureStream = {},
                        onReconnectCamera = {},
                        onToggleMute = {},
                        onSetTwoWayMic = { _, _ -> },
                        onFirstWebRtcFrame = {},
                        onEnterPip = {},
                        onBack = {},
                    )
                }
            }

            composeRule.onNodeWithTag("rtsp_surface").assertIsDisplayed()
            composeRule.onNodeWithTag("focus_zoom_toggle_button").assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("focus_zoom_toggle_button").assertIsDisplayed()
        } finally {
            rtspManager.release()
        }
    }

    @Test
    fun `settingsScreen omits auto-connect option and uses radio buttons for rtsp buffer`() {
        val selectedBuffers = mutableListOf<Int>()
        val uiState = com.example.ui.viewmodel.NestInstantUiState(
            configStatus = SdmConfigStatus(
                projectId = "test-project-id",
                clientId = "test-client-id",
                hasClientSecret = false,
            ),
        )

        composeRule.setContent {
            NestInstantTheme {
                com.example.ui.screens.SettingsScreen(
                    uiState = uiState,
                    onPreferWebRtcChanged = {},
                    onMuteOnStartChanged = {},
                    onRtspBufferChanged = { selectedBuffers.add(it) },
                    onShowStreamingDiagnosticsChanged = {},
                    onSignOut = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithText("Auto-connect on launch").assertDoesNotExist()
        composeRule.onNodeWithTag("switch_auto_connect").assertDoesNotExist()
        composeRule.onNodeWithTag("rtsp_buffer_100").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("rtsp_buffer_150").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("rtsp_buffer_400").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf(400), selectedBuffers)
        composeRule.onNodeWithTag("open_system_notification_settings_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Notification Settings").assertIsDisplayed()
        composeRule.onNodeWithTag("test_doorbell_notification_button").assertDoesNotExist()
        composeRule.onNodeWithTag("test_pubsub_button").assertDoesNotExist()
        composeRule.onNodeWithText("Device Access Project").assertDoesNotExist()
        composeRule.onNodeWithText("Token Auto-Refresh Window").assertDoesNotExist()
        composeRule.onNodeWithTag("sign_out_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Log out").assertIsDisplayed()
        composeRule.onNodeWithText("Disconnect Nest Account").assertDoesNotExist()
    }

    @Test
    fun `doorbellNotificationHelper registers high importance doorbell channel`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.notifications.DoorbellNotificationHelper.ensureNotificationChannels(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = manager.getNotificationChannel(
            com.example.notifications.DoorbellNotificationHelper.CHANNEL_DOORBELL_RING
        )
        assertTrue(channel != null)
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, channel?.importance)
        val settingsIntent = com.example.notifications.DoorbellNotificationHelper
            .createOpenNotificationSettingsIntent(context)
        assertEquals(
            com.example.notifications.DoorbellNotificationHelper.CHANNEL_DOORBELL_RING,
            settingsIntent.getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID),
        )
    }

    @Test
    fun `viewModel auto-retries stalled stream after timeout and surfaces error if still frozen`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-watchdog",
                refreshToken = "ref-watchdog",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val emailFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("resident@example.com")
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override val verifiedAccountEmailFlow: kotlinx.coroutines.flow.Flow<String?> = emailFlow
        }
        val createdPlayers = mutableListOf<androidx.media3.exoplayer.ExoPlayer>()
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer {
                // Intentionally never invoke onFirstFrameRendered to simulate a frozen camera stream
                return androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also {
                    createdPlayers.add(it)
                }
            }

            override fun release() {
                createdPlayers.forEach { runCatching { it.release() } }
                createdPlayers.clear()
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            prefsStore.updatePreferWebRtc(false)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-watchdog")
            }

            var generateCalls = 0
            val stalledApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-1",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Door"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    if (body.command.endsWith("GenerateRtspStream")) {
                        generateCalls++
                        return ExecuteCommandResponse(
                            results = mapOf(
                                "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.nest.example/live/$deviceId"),
                                "streamExtensionToken" to "ext-$deviceId",
                                "expiresAt" to "2026-11-30T23:59:00.000Z",
                            )
                        )
                    }
                    return ExecuteCommandResponse()
                }
            }

            val repo = NestCameraRepository(
                sdmApi = stalledApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 120L,
                )
            }

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(30))
                if (vm.uiState.value.streamStateFor("door-1") is StreamState.Error) {
                    break
                }
                Thread.sleep(10)
            }

            val finalState = vm.uiState.value.streamStateFor("door-1")
            assertTrue("Expected StreamState.Error after watchdog retries, got $finalState", finalState is StreamState.Error)
            assertTrue((finalState as StreamState.Error).message.contains("did not start"))
            assertEquals(5, generateCalls)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `viewModel auto-recovers from HTTP 429 rate limit with backoff`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-429",
                refreshToken = "ref-429",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val emailFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("resident@example.com")
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override val verifiedAccountEmailFlow: kotlinx.coroutines.flow.Flow<String?> = emailFlow
        }
        val createdPlayers = mutableListOf<androidx.media3.exoplayer.ExoPlayer>()
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer {
                return androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also {
                    createdPlayers.add(it)
                }
            }

            override fun release() {
                createdPlayers.forEach { runCatching { it.release() } }
                createdPlayers.clear()
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            prefsStore.updatePreferWebRtc(false)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-429")
            }

            var generateCalls = 0
            val rateLimitedThenSuccessApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-1",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Door"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    if (body.command.endsWith("GenerateRtspStream")) {
                        generateCalls++
                        if (generateCalls == 1) {
                            throw HttpException(
                                Response.error<ExecuteCommandResponse>(
                                    429,
                                    "Too Many Requests".toResponseBody("text/plain".toMediaType()),
                                )
                            )
                        }
                        return ExecuteCommandResponse(
                            results = mapOf(
                                "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.nest.example/live/$deviceId"),
                                "streamExtensionToken" to "ext-$deviceId",
                                "expiresAt" to "2026-11-30T23:59:00.000Z",
                            )
                        )
                    }
                    return ExecuteCommandResponse()
                }
            }

            val repo = NestCameraRepository(
                sdmApi = rateLimitedThenSuccessApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 5_000L,
                    streamStaggerMs = 0L,
                    rateLimitBaseDelayMs = 60L,
                )
            }

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(25))
                if (vm.uiState.value.streamStateFor("door-1") is StreamState.Live) {
                    break
                }
                Thread.sleep(10)
            }

            val finalState = vm.uiState.value.streamStateFor("door-1")
            assertTrue("Expected StreamState.Live after 429 retry, got $finalState", finalState is StreamState.Live)
            assertEquals(2, generateCalls)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `viewModel surfaces actionable HTTP 429 error after exhausting auto-retries`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-429-fail",
                refreshToken = "ref-429-fail",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val emailFlow = kotlinx.coroutines.flow.MutableStateFlow<String?>("resident@example.com")
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override val verifiedAccountEmailFlow: kotlinx.coroutines.flow.Flow<String?> = emailFlow
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            prefsStore.updatePreferWebRtc(false)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-429-fail")
            }

            var generateCalls = 0
            val alwaysRateLimitedApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-1",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Door"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "ONLINE"),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    if (body.command.endsWith("GenerateRtspStream")) {
                        generateCalls++
                        throw HttpException(
                            Response.error<ExecuteCommandResponse>(
                                429,
                                "Too Many Requests".toResponseBody("text/plain".toMediaType()),
                            )
                        )
                    }
                    return ExecuteCommandResponse()
                }
            }

            val repo = NestCameraRepository(
                sdmApi = alwaysRateLimitedApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 5_000L,
                    streamStaggerMs = 0L,
                    rateLimitBaseDelayMs = 40L,
                )
            }

            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(25))
                if (vm.uiState.value.streamStateFor("door-1") is StreamState.Error) {
                    break
                }
                Thread.sleep(10)
            }

            val finalState = vm.uiState.value.streamStateFor("door-1")
            assertTrue("Expected StreamState.Error after exhausting 429 retries, got $finalState", finalState is StreamState.Error)
            assertTrue((finalState as StreamState.Error).message.contains("429"))
            assertEquals(4, generateCalls)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `mainActivity routes hardware volume controls to STREAM_MUSIC`() {
        val controller = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            assertEquals(android.media.AudioManager.STREAM_MUSIC, controller.get().volumeControlStream)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `doorbellPushParser parses DoorbellChime FCM payload, checks freshness, and deduplicates`() {
        com.example.notifications.DoorbellAlertDeduplicator.clearForTest()
        val nowMs = 1_750_000_000_000L

        assertNull(
            com.example.notifications.DoorbellPushParser.parseFcmData(
                data = mapOf("type" to "motion", "deviceId" to "door-99"),
                nowEpochMs = nowMs,
            )
        )

        val parsed = com.example.notifications.DoorbellPushParser.parseFcmData(
            data = mapOf(
                "type" to "doorbell_chime",
                "deviceId" to "door-99",
                "eventId" to "evt-chime-99",
                "timestampMs" to nowMs.toString(),
                "dedupKey" to "msg-1",
            ),
            fallbackMessageId = "fcm-fallback",
            nowEpochMs = nowMs,
        )
        assertEquals("door-99", parsed?.deviceId)
        assertEquals("evt-chime-99", parsed?.eventId)
        assertEquals("msg-1", parsed?.dedupKey)
        assertTrue(parsed?.isFreshEvent(nowEpochMs = nowMs + 30_000L) == true)
        assertFalse(parsed?.isFreshEvent(nowEpochMs = nowMs + 180_000L) == true)

        assertTrue(com.example.notifications.DoorbellAlertDeduplicator.markIfNew("msg-1"))
        assertFalse(com.example.notifications.DoorbellAlertDeduplicator.markIfNew("msg-1"))
    }

    @Test
    fun `doorbellAlertDeduplicator remembers a ring across process restarts and forgets it later`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dedup = com.example.notifications.DoorbellAlertDeduplicator
        dedup.initialize(context)
        dedup.clearForTest()
        val nowMs = 1_750_000_000_000L

        assertTrue(dedup.markIfNew("door-1:thread-7", nowMs))

        // Each push usually runs in a new process, which starts with an empty memory.
        val field = dedup.javaClass.getDeclaredField("seenKeys").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(dedup) as MutableMap<String, Long>).clear()
        dedup.initialize(context)

        assertFalse("A later update to the same ring must not alert again", dedup.markIfNew("door-1:thread-7", nowMs + 60_000L))
        assertTrue("A ring long after is a new alert", dedup.markIfNew("door-1:thread-7", nowMs + 20 * 60_000L))
    }

    @Test
    fun `fetchDoorbellEventSnapshot calls GenerateImage and decodes snapshot bitmap`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val prefsStore = TokenAndPrefsStore(context)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-img")
            }
            val tinyBitmap = android.graphics.Bitmap.createBitmap(16, 12, android.graphics.Bitmap.Config.ARGB_8888)
            val pngBytes = java.io.ByteArrayOutputStream().use { baos ->
                tinyBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos)
                baos.toByteArray()
            }
            var downloadedUrl: String? = null
            var downloadedToken: String? = null
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse()

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    assertEquals("door-snap", deviceId)
                    assertEquals("sdm.devices.commands.CameraEventImage.GenerateImage", body.command)
                    assertEquals("evt-img-1", body.params["eventId"])
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "url" to "https://nexusapi.dropcam.example/sdm_event_snapshot/abc",
                            "token" to "basic-snap-token",
                        )
                    )
                }
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
                snapshotFetcher = { url, token ->
                    downloadedUrl = url
                    downloadedToken = token
                    pngBytes
                },
            )

            val bitmapResult = repo.fetchDoorbellEventSnapshot("door-snap", "evt-img-1")
            assertTrue(bitmapResult.isSuccess)
            val decoded = bitmapResult.getOrThrow()
            assertTrue(decoded != null)
            assertEquals("https://nexusapi.dropcam.example/sdm_event_snapshot/abc", downloadedUrl)
            assertEquals("basic-snap-token", downloadedToken)
            assertEquals(16, decoded?.width)
        } finally {
            db.close()
        }
    }

    @Test
    fun `doorbellNotificationHelper builds notification with doorbell name, cameraId, and snapshot`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val snapshot = android.graphics.Bitmap.createBitmap(24, 18, android.graphics.Bitmap.Config.ARGB_8888)

        val helper = com.example.notifications.DoorbellNotificationHelper
        // A snapshot alone is dropped: it only enriches an alert that is still on screen.
        assertFalse(helper.showDoorbellRingNotification(context, "Porch Bell", "door-porch-1", snapshot))

        assertTrue(helper.showDoorbellRingNotification(context, "Porch Bell", "door-porch-1", snapshotBitmap = null))
        assertTrue(helper.showDoorbellRingNotification(context, "Porch Bell", "door-porch-1", snapshot))

        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val shadowManager = org.robolectric.Shadows.shadowOf(manager)
        val postedNotif = shadowManager.allNotifications.last()
        assertEquals("Porch Bell · Doorbell Ring", postedNotif.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertTrue(postedNotif.extras.containsKey(android.app.Notification.EXTRA_PICTURE))
    }

    @Test
    fun `fcmPushService posts notification with snapshot when doorbell belongs to signed-in user`() = runTest {
        com.example.notifications.DoorbellAlertDeduplicator.clearForTest()
        val app = ApplicationProvider.getApplicationContext<NestInstantApp>()
        val db = Room.inMemoryDatabaseBuilder(app, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-fcm",
                refreshToken = "ref-fcm",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val prefsStore = object : TokenAndPrefsStore(app) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override suspend fun getAuthSession(): AuthSession? = sessionFlow.value
        }
        try {
            prefsStore.updateDoorbellAlertsEnabled(true)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-fcm")
            }

            val tinyBitmap = android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
            val pngBytes = java.io.ByteArrayOutputStream().use { baos ->
                tinyBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, baos)
                baos.toByteArray()
            }
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-front",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Doorbell"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.CameraEventImage" to emptyMap(),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    return if (body.command.endsWith("CameraEventImage.GenerateImage")) {
                        ExecuteCommandResponse(
                            results = mapOf(
                                "url" to "https://snap.example/img",
                                "token" to "snap-tok",
                            )
                        )
                    } else {
                        ExecuteCommandResponse()
                    }
                }
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
                snapshotFetcher = { _, _ -> pngBytes },
            )
            assertTrue(repo.fetchNestCameraDevices("tok-fcm").isSuccess)

            var alertedName: String? = null
            var alertedId: String? = null
            var alertedBitmap: android.graphics.Bitmap? = null
            val snapshotsByCall = mutableListOf<Boolean>()
            val nowMs = System.currentTimeMillis()

            val handled = com.example.notifications.NestFirebaseMessagingService.processIncomingPushData(
                app = app,
                data = mapOf(
                    "type" to "doorbell_chime",
                    "deviceId" to "door-front",
                    "eventId" to "evt-chime-55",
                    "timestampMs" to nowMs.toString(),
                    "dedupKey" to "dedup-owned-55",
                ),
                nowEpochMs = nowMs,
                prefsStore = prefsStore,
                cameraRepository = repo,
                notifyFn = { name, id, bmp ->
                    alertedName = name
                    alertedId = id
                    alertedBitmap = bmp
                    snapshotsByCall.add(bmp != null)
                },
            )

            assertTrue(handled)
            assertEquals("Alert without waiting for the snapshot, then add it", listOf(false, true), snapshotsByCall)
            assertEquals("Front Doorbell", alertedName)
            assertEquals("door-front", alertedId)
            assertTrue(alertedBitmap != null)
        } finally {
            db.close()
        }
    }

    @Test
    fun `fcmPushService posts the notification before onMessageReceived returns`() {
        // Firebase stops the service when onMessageReceived returns, so work left running
        // afterward is canceled and the alert is lost.
        com.example.notifications.DoorbellAlertDeduplicator.clearForTest()
        val app = ApplicationProvider.getApplicationContext<NestInstantApp>()
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val dao = NestInstantDatabase.getInstance(app).cachedCameraDao()
        val storeField = NestInstantApp::class.java.getDeclaredField("prefsStore").apply { isAccessible = true }
        val originalStore = app.prefsStore
        val sessionStore = InMemorySessionStore(app)
        storeField.set(app, sessionStore)
        kotlinx.coroutines.runBlocking {
            sessionStore.updateDoorbellAlertsEnabled(true)
            sessionStore.saveAuthSession(
                AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L, "resident@example.com")
            )
            dao.replaceAll(
                listOf(
                    CachedCameraEntity.fromDomain(
                        NestCamera(
                            id = "door-sync",
                            resourceName = "enterprises/p/devices/door-sync",
                            displayName = "Porch Doorbell",
                            roomName = "Porch",
                            type = CameraDeviceType.DOORBELL,
                            supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                            supportsTwoWayAudio = true,
                        )
                    )
                )
            )
        }
        try {
            val service = org.robolectric.Robolectric
                .buildService(com.example.notifications.NestFirebaseMessagingService::class.java)
                .create()
                .get()
            val message = com.google.firebase.messaging.RemoteMessage.Builder("relay@fcm.googleapis.com")
                .setMessageId("msg-sync-1")
                .setData(
                    mapOf(
                        "type" to "doorbell_chime",
                        "deviceId" to "door-sync",
                        "eventId" to "evt-sync",
                        "timestampMs" to System.currentTimeMillis().toString(),
                        "dedupKey" to "dedup-sync-1",
                    )
                )
                .build()

            service.onMessageReceived(message)

            val manager = app.getSystemService(android.app.NotificationManager::class.java)
            val posted = org.robolectric.Shadows.shadowOf(manager).allNotifications
            assertEquals(1, posted.size)
            assertTrue(
                posted.single().extras.getString(android.app.Notification.EXTRA_TITLE)!!.contains("Porch Doorbell")
            )
        } finally {
            storeField.set(app, originalStore)
            kotlinx.coroutines.runBlocking { dao.clearAll() }
        }
    }

    @Test
    fun `fcmPushService drops alert for unowned camera, signed-out user, disabled alerts, or stale payload`() = runTest {
        com.example.notifications.DoorbellAlertDeduplicator.clearForTest()
        val app = ApplicationProvider.getApplicationContext<NestInstantApp>()
        val db = Room.inMemoryDatabaseBuilder(app, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-other",
                refreshToken = "ref-other",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "userA@example.com",
            )
        )
        val prefsStore = object : TokenAndPrefsStore(app) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override suspend fun getAuthSession(): AuthSession? = sessionFlow.value
        }
        try {
            prefsStore.updateDoorbellAlertsEnabled(true)
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-other")
            }

            var generateImageCalled = false
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/userA-doorbell",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "User A Door"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.CameraEventImage" to emptyMap(),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse {
                    if (body.command.endsWith("GenerateImage")) {
                        generateImageCalled = true
                    }
                    return ExecuteCommandResponse()
                }
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            assertTrue(repo.fetchNestCameraDevices("tok-other").isSuccess)

            var notifiedCount = 0
            val nowMs = System.currentTimeMillis()

            // 1. Unowned camera ID -> dropped without fetching snapshot
            val foreignResult = com.example.notifications.NestFirebaseMessagingService.processIncomingPushData(
                app = app,
                data = mapOf(
                    "type" to "doorbell_chime",
                    "deviceId" to "userB-doorbell",
                    "eventId" to "evt-foreign",
                    "timestampMs" to nowMs.toString(),
                    "dedupKey" to "dedup-foreign",
                ),
                nowEpochMs = nowMs,
                prefsStore = prefsStore,
                cameraRepository = repo,
                notifyFn = { _, _, _ -> notifiedCount++ },
            )
            assertFalse(foreignResult)
            assertFalse(generateImageCalled)

            // 2. Stale event -> dropped
            val staleResult = com.example.notifications.NestFirebaseMessagingService.processIncomingPushData(
                app = app,
                data = mapOf(
                    "type" to "doorbell_chime",
                    "deviceId" to "userA-doorbell",
                    "eventId" to "evt-stale",
                    "timestampMs" to (nowMs - 300_000L).toString(),
                    "dedupKey" to "dedup-stale",
                ),
                nowEpochMs = nowMs,
                prefsStore = prefsStore,
                cameraRepository = repo,
                notifyFn = { _, _, _ -> notifiedCount++ },
            )
            assertFalse(staleResult)

            // 3. Alerts disabled -> dropped
            prefsStore.updateDoorbellAlertsEnabled(false)
            val disabledResult = com.example.notifications.NestFirebaseMessagingService.processIncomingPushData(
                app = app,
                data = mapOf(
                    "type" to "doorbell_chime",
                    "deviceId" to "userA-doorbell",
                    "eventId" to "evt-disabled",
                    "timestampMs" to nowMs.toString(),
                    "dedupKey" to "dedup-disabled",
                ),
                nowEpochMs = nowMs,
                prefsStore = prefsStore,
                cameraRepository = repo,
                notifyFn = { _, _, _ -> notifiedCount++ },
            )
            assertFalse(disabledResult)

            // 4. Signed out -> dropped
            prefsStore.updateDoorbellAlertsEnabled(true)
            sessionFlow.value = null
            val signedOutResult = com.example.notifications.NestFirebaseMessagingService.processIncomingPushData(
                app = app,
                data = mapOf(
                    "type" to "doorbell_chime",
                    "deviceId" to "userA-doorbell",
                    "eventId" to "evt-signedout",
                    "timestampMs" to nowMs.toString(),
                    "dedupKey" to "dedup-signedout",
                ),
                nowEpochMs = nowMs,
                prefsStore = prefsStore,
                cameraRepository = repo,
                notifyFn = { _, _, _ -> notifiedCount++ },
            )
            assertFalse(signedOutResult)
            assertEquals(0, notifiedCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun `liveFocusScreen allows dragging zoomed fillScreen video horizontally in portrait viewport`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rtspManager = RtspPlayerManager(context)
        val player = rtspManager.playStreamUrl(
            cameraId = "cam-pan",
            streamUrl = "rtsps://stream.nest.example/live/cam-pan",
            bufferMs = 150,
            muteAudioOnStart = true,
        )
        try {
            val cam = NestCamera(
                id = "cam-pan",
                resourceName = "enterprises/p/devices/cam-pan",
                displayName = "Driveway",
                roomName = "Outside",
                type = CameraDeviceType.CAMERA,
                supportedProtocols = listOf(StreamProtocol.RTSP),
                supportsTwoWayAudio = false,
            )
            val uiState = com.example.ui.viewmodel.NestInstantUiState(
                configStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                ),
                cameras = listOf(cam),
                streamStates = mapOf(
                    "cam-pan" to StreamState.Live(
                        cameraId = "cam-pan",
                        protocol = StreamProtocol.RTSP,
                        mediaSessionId = null,
                        rtspUrl = "rtsps://stream.nest.example/live/cam-pan",
                        streamExtensionToken = "ext-1",
                        expiresAtEpochMs = System.currentTimeMillis() + 60_000L,
                        signalingMs = 200L,
                        firstFrameMs = 300L,
                        isAudioMuted = true,
                        isTwoWayMicActive = false,
                    )
                ),
            )

            composeRule.setContent {
                NestInstantTheme {
                    androidx.compose.foundation.layout.Box(
                        modifier = androidx.compose.ui.Modifier.size(
                            width = 360.dp,
                            height = 720.dp,
                        )
                    ) {
                        com.example.ui.screens.LiveFocusScreen(
                            cameraId = "cam-pan",
                            uiState = uiState,
                            exoPlayers = mapOf("cam-pan" to player),
                            webRtcEngine = WebRtcEngine(context),
                            isInPictureInPictureMode = false,
                            onEnsureStream = {},
                            onReconnectCamera = {},
                            onToggleMute = {},
                            onSetTwoWayMic = { _, _ -> },
                            onFirstWebRtcFrame = {},
                            onEnterPip = {},
                            onBack = {},
                        )
                    }
                }
            }

            // Default Fit mode: pan hint hidden
            composeRule.onNodeWithTag("focus_pan_hint").assertDoesNotExist()

            // Toggle to Fill mode: pan hint appears and horizontal drag pans the wide video
            composeRule.onNodeWithTag("focus_zoom_toggle_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("focus_pan_hint", useUnmergedTree = true).assertIsDisplayed()

            val initialLeftX = composeRule.onNodeWithTag("rtsp_surface", useUnmergedTree = true)
                .fetchSemanticsNode().positionInRoot.x
            composeRule.onNodeWithTag("rtsp_surface", useUnmergedTree = true).performTouchInput {
                swipeLeft(startX = centerX + 120f, endX = centerX - 120f, durationMillis = 150)
            }
            composeRule.waitForIdle()
            val pannedLeftX = composeRule.onNodeWithTag("rtsp_surface", useUnmergedTree = true)
                .fetchSemanticsNode().positionInRoot.x
            assertTrue("Expected surface to pan left (< $initialLeftX), got $pannedLeftX", pannedLeftX < initialLeftX)
        } finally {
            rtspManager.release()
        }
    }

    @Test
    fun `settingsScreen shows push registration status without separate push sign-in button`() {
        var linkedState by mutableStateOf(false)
        var syncedState by mutableStateOf(false)
        var toggledAlerts: Boolean? = null

        composeRule.setContent {
            NestInstantTheme {
                com.example.ui.screens.SettingsScreen(
                    uiState = com.example.ui.viewmodel.NestInstantUiState(
                        configStatus = SdmConfigStatus(
                            projectId = "test-project-id",
                            clientId = "test-client-id",
                            hasClientSecret = false,
                        ),
                        isPushAccountLinked = linkedState,
                        isPushSynced = syncedState,
                        syncedPushCameraCount = 2,
                    ),
                    onPreferWebRtcChanged = {},
                    onMuteOnStartChanged = {},
                    onRtspBufferChanged = {},
                    onShowStreamingDiagnosticsChanged = {},
                    onDoorbellAlertsEnabledChanged = { toggledAlerts = it },
                    onSignOut = {},
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag("pubsub_subscription_input").assertDoesNotExist()
        composeRule.onNodeWithTag("test_pubsub_button").assertDoesNotExist()
        composeRule.onNodeWithTag("test_doorbell_notification_button").assertDoesNotExist()
        composeRule.onNodeWithTag("link_push_account_button").assertDoesNotExist()
        // Registration is plumbing; Settings shows it only when it needs the user's attention.
        composeRule.onNodeWithTag("push_registration_status").assertDoesNotExist()
        composeRule.onNodeWithText("Pending sign-in").assertDoesNotExist()

        linkedState = true
        syncedState = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Synced (2 cameras)").assertDoesNotExist()
        composeRule.onNodeWithTag("switch_doorbell_alerts").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(false, toggledAlerts)
    }

    @Test
    fun `pushRegistration toCreateMap matches firestore rules keys and caps cameraIds at 50`() {
        val oversizedIds = (1..65).map { "cam-$it" }
        val payload = com.example.data.model.PushRegistration(
            id = "doc-ignored-on-create",
            userId = "firebase-uid-1",
            fcmToken = "fcm-tok-1",
            cameraIds = oversizedIds,
            alertsEnabled = true,
            platform = "android",
        ).toCreateMap()

        assertEquals(
            setOf("userId", "fcmToken", "cameraIds", "alertsEnabled", "platform", "createdAt", "updatedAt"),
            payload.keys,
        )
        assertFalse(payload.containsKey("id"))
        assertEquals("android", payload["platform"])
        assertEquals(50, (payload["cameraIds"] as List<*>).size)
    }

    @Test
    fun `viewModel syncs push registration on sign-in and unregisters device before clearing credentials on signOut`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(
            AuthSession(
                accessToken = "tok-push",
                refreshToken = "ref-push",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
                accountEmail = "resident@example.com",
            )
        )
        val events = mutableListOf<String>()
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
        }
        val pushSignedInFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
        var syncedCameraIds: List<String>? = null
        val fakeRegistrar = object : com.example.data.repository.PushRegistrar {
            override fun observeIsPushSignedIn(): kotlinx.coroutines.flow.Flow<Boolean> = pushSignedInFlow
            override fun isPushSignedIn(): Boolean = pushSignedInFlow.value
            override suspend fun syncRegistration(
                cameraIds: List<String>,
                alertsEnabled: Boolean,
                explicitToken: String?,
            ): Result<Unit> {
                syncedCameraIds = cameraIds
                events.add("syncRegistration")
                return Result.success(Unit)
            }

            override suspend fun unregisterCurrentDevice(): Result<Unit> {
                events.add("unregisterCurrentDevice")
                return Result.success(Unit)
            }
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )

                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok-push")

                override suspend fun signOutFirebase() {
                    events.add("signOutFirebase")
                    sessionFlow.value = null
                }
            }
            val sdmApi = object : SdmApiService {
                override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
                    SdmDevicesResponse(
                        devices = listOf(
                            SdmDeviceDto(
                                name = "enterprises/test-project-id/devices/door-1",
                                type = "sdm.devices.types.DOORBELL",
                                traits = mapOf(
                                    "sdm.devices.traits.Info" to mapOf("customName" to "Front Doorbell"),
                                    "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                                    "sdm.devices.traits.Connectivity" to mapOf("status" to "OFFLINE"),
                                ),
                            )
                        )
                    )

                override suspend fun executeCommand(
                    bearerToken: String,
                    projectId: String,
                    deviceId: String,
                    body: ExecuteCommandRequest,
                ): ExecuteCommandResponse = ExecuteCommandResponse()
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )

            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    pushRegistrar = fakeRegistrar,
                )
            }

            val syncDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < syncDeadline &&
                (syncedCameraIds?.contains("door-1") != true || !vm.uiState.value.isPushSynced)
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertEquals(listOf("door-1"), syncedCameraIds)
            assertTrue(vm.uiState.value.isPushSynced)
            assertEquals(1, vm.uiState.value.syncedPushCameraCount)

            vm.signOut()
            assertTrue(vm.uiState.value.isSigningOut)

            // isSigningOut clears in signOut's final state update. Auth status and the camera list
            // change earlier, through their observers, so waiting on them races that update.
            val signOutDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < signOutDeadline && vm.uiState.value.isSigningOut) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }

            val unregisterIdx = events.indexOf("unregisterCurrentDevice")
            val firebaseSignOutIdx = events.indexOf("signOutFirebase")
            assertTrue("Expected unregisterCurrentDevice before signOutFirebase: $events", unregisterIdx in 0 until firebaseSignOutIdx)
            assertEquals(com.example.ui.viewmodel.AuthStatus.SIGNED_OUT, vm.uiState.value.authStatus)
            assertTrue(vm.uiState.value.cameras.isEmpty())
            assertFalse(vm.uiState.value.isPushSynced)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `launchNestConnect opens Partner Connections directly without a separate Google sign-in`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val sessionFlow = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(null)
        var savedPkce: Pair<String, String>? = null
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = sessionFlow
            override suspend fun savePendingPkce(verifier: String, state: String) {
                savedPkce = verifier to state
            }
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus(): SdmConfigStatus = SdmConfigStatus(
                    projectId = "test-project-id",
                    clientId = "test-client-id",
                    hasClientSecret = false,
                )
            }
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                )
            }

            vm.launchNestConnect()
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && vm.uiState.value.pendingPartnerAuthUri == null) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            val launchedUri = vm.uiState.value.pendingPartnerAuthUri
            assertEquals("nestservices.google.com", launchedUri?.host)
            assertTrue(launchedUri?.getQueryParameter("scope")?.split(" ")?.contains("openid") == true)
            assertTrue(savedPkce != null)
            assertNull(vm.uiState.value.authError)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `handleOAuthCallback signs into Firebase with the ID token from the Nest code exchange`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsStore = object : InMemorySessionStore(context) {
            override suspend fun consumePendingPkce(): Pair<String, String> = "verifier-1" to "state-1"
        }
        var firebaseIdToken: String? = null
        val oauthApi = object : com.example.data.remote.GoogleOAuthApiService {
            override suspend fun exchangeAuthorizationCode(
                clientId: String,
                clientSecret: String?,
                code: String,
                codeVerifier: String,
                grantType: String,
                redirectUri: String,
            ) = com.example.data.remote.OAuthTokenResponse(
                accessToken = "access-1",
                expiresInSeconds = 3600,
                refreshToken = "refresh-1",
                idToken = "id-token-1",
            )

            override suspend fun refreshAccessToken(
                clientId: String,
                clientSecret: String?,
                refreshToken: String,
                grantType: String,
            ) = throw AssertionError("No refresh expected")
        }
        val manager = object : NestOAuthManager(prefsStore, oauthApi) {
            override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
            override suspend fun signInFirebaseWithIdToken(idToken: String): String {
                firebaseIdToken = idToken
                return "resident@example.com"
            }
        }

        val result = manager.handleOAuthCallback(
            android.net.Uri.parse("${NestOAuthManager.REDIRECT_URI}?code=auth-code&state=state-1")
        )

        assertTrue(result.isSuccess)
        assertEquals("id-token-1", firebaseIdToken)
        assertEquals("resident@example.com", result.getOrThrow().accountEmail)
        assertEquals("refresh-1", prefsStore.getAuthSession()?.refreshToken)
    }

    @Test
    fun `ensureFirebaseSignedIn restores push sign-in from the refresh token without user interaction`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(
            AuthSession(
                accessToken = "access-old",
                refreshToken = "refresh-1",
                expiresAtEpochMs = System.currentTimeMillis() + 3_600_000L,
            )
        )
        var refreshes = 0
        val oauthApi = object : com.example.data.remote.GoogleOAuthApiService {
            override suspend fun exchangeAuthorizationCode(
                clientId: String,
                clientSecret: String?,
                code: String,
                codeVerifier: String,
                grantType: String,
                redirectUri: String,
            ) = throw AssertionError("No exchange expected")

            override suspend fun refreshAccessToken(
                clientId: String,
                clientSecret: String?,
                refreshToken: String,
                grantType: String,
            ): com.example.data.remote.OAuthTokenResponse {
                refreshes++
                assertEquals("refresh-1", refreshToken)
                return com.example.data.remote.OAuthTokenResponse(
                    accessToken = "access-new",
                    expiresInSeconds = 3600,
                    idToken = "id-token-refreshed",
                )
            }
        }
        var signedIn = false
        var firebaseIdToken: String? = null
        val manager = object : NestOAuthManager(prefsStore, oauthApi) {
            override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
            override fun isFirebaseSignedIn() = signedIn
            override suspend fun signInFirebaseWithIdToken(idToken: String): String {
                firebaseIdToken = idToken
                signedIn = true
                return "resident@example.com"
            }
        }

        assertTrue(manager.ensureFirebaseSignedIn())
        assertEquals("id-token-refreshed", firebaseIdToken)
        assertEquals("access-new", prefsStore.getAuthSession()?.accessToken)

        assertTrue(manager.ensureFirebaseSignedIn())
        assertEquals("Already signed in; no second refresh", 1, refreshes)
    }

    @Test
    fun `getValidAccessToken clears the session when Google says the refresh token is dead`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(expiredSession())
        val oauthApi = RefreshFailingOAuthApi(
            400,
            """{ "error": "invalid_grant", "error_description": "Token has been expired or revoked." }""",
        )
        val manager = object : NestOAuthManager(prefsStore, oauthApi) {
            override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
        }

        val error = manager.getValidAccessToken().exceptionOrNull()

        assertTrue("Expected reauth, got $error", error is com.example.data.auth.NestReauthRequiredException)
        assertNull(prefsStore.getAuthSession())
    }

    @Test
    fun `getValidAccessToken keeps the session when a refresh fails for another reason`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(expiredSession())
        val oauthApi = RefreshFailingOAuthApi(400, """{ "error": "invalid_request" }""")
        val manager = object : NestOAuthManager(prefsStore, oauthApi) {
            override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
        }

        val error = manager.getValidAccessToken().exceptionOrNull()

        assertTrue("Expected the HTTP error, got $error", error is HttpException)
        assertEquals("refresh-dead", prefsStore.getAuthSession()?.refreshToken)
    }

    @Test
    fun `viewModel returns to the connect screen with a reconnect message when the refresh token is dead`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.cachedCameraDao().replaceAll(
            listOf(
                CachedCameraEntity.fromDomain(
                    NestCamera(
                        id = "door-1",
                        resourceName = "enterprises/p/devices/door-1",
                        displayName = "Front Door",
                        roomName = "Entry",
                        type = CameraDeviceType.DOORBELL,
                        supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                        supportsTwoWayAudio = false,
                    )
                )
            )
        )
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(expiredSession())
        val oauthApi = RefreshFailingOAuthApi(400, """{ "error": "invalid_grant" }""")
        var streamCommands = 0
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String) =
                throw AssertionError("No device list expected without a token")

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                streamCommands++
                return ExecuteCommandResponse()
            }
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, oauthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamStaggerMs = 0L,
                )
            }
            vm.onAppForegrounded()

            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && vm.uiState.value.authError == null) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }

            val state = vm.uiState.value
            assertEquals(com.example.ui.viewmodel.AuthStatus.SIGNED_OUT, state.authStatus)
            assertTrue("Got ${state.authError}", state.authError?.contains("Reconnect") == true)
            assertEquals(0, streamCommands)
            assertEquals("A dead refresh token is not retried", 1, oauthApi.refreshes)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `connectScreen shows only single Sign in with Google button without second Authorize step`() {
        var clicked = 0
        composeRule.setContent {
            NestInstantTheme {
                com.example.ui.screens.ConnectScreen(
                    configStatus = SdmConfigStatus(
                        projectId = "test-project-id",
                        clientId = "test-client-id",
                        hasClientSecret = false,
                    ),
                    authStatus = com.example.ui.viewmodel.AuthStatus.SIGNED_OUT,
                    isCheckingCredential = false,
                    authError = null,
                    onConnectClick = { clicked++ },
                )
            }
        }

        composeRule.onNodeWithTag("connect_nest_button").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, clicked)
        composeRule.onNodeWithText("Sign in with Google").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Authorize Nest Cameras").assertDoesNotExist()
    }

    @Test
    fun `settingsScreen invokes onSignOut immediately on single click without confirmation dialog`() {
        var signOutClicks = 0
        composeRule.setContent {
            NestInstantTheme {
                com.example.ui.screens.SettingsScreen(
                    uiState = com.example.ui.viewmodel.NestInstantUiState(
                        configStatus = SdmConfigStatus(
                            projectId = "test-project-id",
                            clientId = "test-client-id",
                            hasClientSecret = false,
                        ),
                    ),
                    onPreferWebRtcChanged = {},
                    onMuteOnStartChanged = {},
                    onRtspBufferChanged = {},
                    onShowStreamingDiagnosticsChanged = {},
                    onSignOut = { signOutClicks++ },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag("sign_out_button").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, signOutClicks)
        composeRule.onNodeWithTag("confirm_sign_out_button").assertDoesNotExist()
    }

    @Test
    fun `doorbell launch from a notification waits for the camera list instead of being dropped`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = object : TokenAndPrefsStore(context) {
            override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> =
                kotlinx.coroutines.flow.MutableStateFlow(null)
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                )
            }

            // A cold start from the notification runs before Room has emitted any cameras.
            vm.triggerInstantDoorbellLaunch("door-late")
            assertNull(vm.uiState.value.instantDoorbellPendingCameraId)

            db.cachedCameraDao().replaceAll(
                listOf(
                    CachedCameraEntity.fromDomain(
                        NestCamera(
                            id = "door-late",
                            resourceName = "enterprises/p/devices/door-late",
                            displayName = "Front Door",
                            roomName = "Porch",
                            type = CameraDeviceType.DOORBELL,
                            supportedProtocols = listOf(StreamProtocol.RTSP),
                            supportsTwoWayAudio = false,
                        )
                    )
                )
            )
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline && vm.uiState.value.instantDoorbellPendingCameraId == null) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertEquals("door-late", vm.uiState.value.instantDoorbellPendingCameraId)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `launch refresh stays quiet and a user refresh joins it with the indicator`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var listCalls = 0
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse {
                listCalls++
                release.await()
                return SdmDevicesResponse()
            }

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse = ExecuteCommandResponse()
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                )
            }
            fun idleUntil(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < deadline && !condition()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20))
                    Thread.sleep(10)
                }
            }

            idleUntil { listCalls == 1 }
            assertTrue(vm.uiState.value.isRefreshingDevices)
            assertFalse("Launch refresh must not show the pull-to-refresh indicator", vm.uiState.value.isUserRefreshing)

            vm.refreshCameras(userInitiated = true)
            assertTrue(vm.uiState.value.isUserRefreshing)

            release.complete(Unit)
            idleUntil { !vm.uiState.value.isRefreshingDevices }
            assertFalse(vm.uiState.value.isUserRefreshing)
            assertEquals("The user refresh joins the running fetch", 1, listCalls)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `cameraSnapshotStore keeps the latest frame per camera and clears on sign-out`() {
        val dir = java.nio.file.Files.createTempDirectory("snapshots").toFile()
        val store = com.example.data.local.CameraSnapshotStore(dir)

        assertNull(store.load("cam/1"))
        store.save("cam/1", byteArrayOf(1, 2))
        store.save("cam/1", byteArrayOf(3))
        assertTrue(store.load("cam/1")!!.contentEquals(byteArrayOf(3)))

        store.clear()
        assertNull(store.load("cam/1"))
    }

    @Test
    fun `frameSnapshot repacks padded I420 planes into NV21`() {
        // 2x2 frame with row padding: strideY 4, chroma stride 2.
        val y = java.nio.ByteBuffer.wrap(byteArrayOf(1, 2, 0, 0, 3, 4, 0, 0))
        val u = java.nio.ByteBuffer.wrap(byteArrayOf(5, 0))
        val v = java.nio.ByteBuffer.wrap(byteArrayOf(6, 0))

        val nv21 = com.example.streaming.FrameSnapshot.toNv21(2, 2, y, 4, u, 2, v, 2)

        assertTrue(nv21.contentEquals(byteArrayOf(1, 2, 3, 4, 6, 5)))
        assertEquals(640 to 360, com.example.streaming.FrameSnapshot.scaledSize(1920, 1080, 640))
        assertEquals(318 to 238, com.example.streaming.FrameSnapshot.scaledSize(319, 239, 640))
    }

    @Test
    fun `cameraGrid shows the last frame behind the spinner while connecting`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        fun camera(id: String) = NestCamera(
            id = id,
            resourceName = "enterprises/p/devices/$id",
            displayName = id,
            roomName = "Porch",
            type = CameraDeviceType.CAMERA,
            supportedProtocols = listOf(StreamProtocol.WEB_RTC),
            supportsTwoWayAudio = false,
        )
        val snapshot = android.graphics.Bitmap.createBitmap(16, 9, android.graphics.Bitmap.Config.ARGB_8888)
            .asImageBitmap()

        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = listOf(camera("seen-before")),
                    streamStates = mapOf(
                        "seen-before" to StreamState.Negotiating("seen-before", StreamProtocol.WEB_RTC, 0L),
                    ),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    snapshots = mapOf("seen-before" to snapshot),
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }
        composeRule.onNodeWithTag("camera_snapshot", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun `cameraGrid drops the last frame once live video is playing`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(context).build()
        val snapshot = android.graphics.Bitmap.createBitmap(16, 9, android.graphics.Bitmap.Config.ARGB_8888)
            .asImageBitmap()
        fun live(firstFrameMs: Long?) = StreamState.Live(
            cameraId = "door",
            protocol = StreamProtocol.RTSP,
            mediaSessionId = null,
            rtspUrl = "rtsps://stream.example/door",
            streamExtensionToken = null,
            expiresAtEpochMs = Long.MAX_VALUE,
            signalingMs = 500L,
            firstFrameMs = firstFrameMs,
            isAudioMuted = true,
            isTwoWayMicActive = false,
        )
        var state by mutableStateOf(live(firstFrameMs = null))
        try {
            composeRule.setContent {
                NestInstantTheme {
                    CameraGrid(
                        cameras = listOf(
                            NestCamera(
                                id = "door",
                                resourceName = "enterprises/p/devices/door",
                                displayName = "Door",
                                roomName = "Porch",
                                type = CameraDeviceType.DOORBELL,
                                supportedProtocols = listOf(StreamProtocol.RTSP),
                                supportsTwoWayAudio = false,
                            )
                        ),
                        streamStates = mapOf("door" to state),
                        exoPlayers = mapOf("door" to player),
                        webRtcEngine = WebRtcEngine(context),
                        deviceSyncError = null,
                        snapshots = mapOf("door" to snapshot),
                        onStartStream = {},
                        onToggleMute = {},
                        onToggleTwoWayMic = { _, _ -> },
                        onFirstWebRtcFrame = {},
                        onPinCamera = {},
                        onEnterPip = {},
                        onExpandFocus = {},
                    )
                }
            }
            // Negotiated but no frame yet: the last frame still covers the tile.
            composeRule.onNodeWithTag("camera_snapshot", useUnmergedTree = true).assertIsDisplayed()

            state = live(firstFrameMs = 1_200L)
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("camera_snapshot", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            player.release()
        }
    }

    @Test
    fun `cameraGrid falls back to a plain surface for a camera never seen before`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            NestInstantTheme {
                CameraGrid(
                    cameras = listOf(
                        NestCamera(
                            id = "brand-new",
                            resourceName = "enterprises/p/devices/brand-new",
                            displayName = "Brand New",
                            roomName = "Porch",
                            type = CameraDeviceType.CAMERA,
                            supportedProtocols = listOf(StreamProtocol.WEB_RTC),
                            supportsTwoWayAudio = false,
                        )
                    ),
                    streamStates = mapOf(
                        "brand-new" to StreamState.Negotiating("brand-new", StreamProtocol.WEB_RTC, 0L),
                    ),
                    exoPlayers = emptyMap(),
                    webRtcEngine = WebRtcEngine(context),
                    deviceSyncError = null,
                    onStartStream = {},
                    onToggleMute = {},
                    onToggleTwoWayMic = { _, _ -> },
                    onFirstWebRtcFrame = {},
                    onPinCamera = {},
                    onEnterPip = {},
                    onExpandFocus = {},
                )
            }
        }
        composeRule.onNodeWithTag("camera_snapshot", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun `viewModel loads saved snapshots for cached cameras and saves new ones`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        val jpeg = java.io.ByteArrayOutputStream().use { out ->
            android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
            out.toByteArray()
        }
        val saved = java.util.concurrent.ConcurrentHashMap<String, ByteArray>(mapOf("cam-saved" to jpeg))
        val store = object : com.example.data.local.CameraSnapshotStore(context.cacheDir) {
            override fun load(cameraId: String): ByteArray? = saved[cameraId]
            override fun save(cameraId: String, jpeg: ByteArray) {
                saved[cameraId] = jpeg
            }
        }
        val rtspManager = RtspPlayerManager(context)
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
            }
            val repo = NestCameraRepository(
                sdmApi = FakeSdmApiService(),
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            db.cachedCameraDao().replaceAll(
                listOf(
                    CachedCameraEntity.fromDomain(
                        NestCamera(
                            id = "cam-saved",
                            resourceName = "enterprises/p/devices/cam-saved",
                            displayName = "Saved",
                            roomName = "Porch",
                            type = CameraDeviceType.CAMERA,
                            supportedProtocols = listOf(StreamProtocol.RTSP),
                            supportsTwoWayAudio = false,
                        )
                    )
                )
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    snapshotStore = store,
                )
            }
            fun idleUntil(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < deadline && !condition()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20))
                    Thread.sleep(10)
                }
            }

            idleUntil { "cam-saved" in vm.uiState.value.snapshots }
            assertTrue("Saved snapshot should load for a cached camera", "cam-saved" in vm.uiState.value.snapshots)

            vm.onSnapshotCaptured("cam-new", jpeg)
            assertTrue("cam-new" in vm.uiState.value.snapshots)
            idleUntil { saved.containsKey("cam-new") }
            assertTrue("New snapshot should be saved", saved.containsKey("cam-new"))
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `doorbell launch tapped while backgrounded starts once foregrounded, ahead of other cameras`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        prefsStore.updatePreferWebRtc(false)
        val rtspCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sdmApi = object : SdmApiService {
            // The launch refresh replaces the cache, so it must return the same cameras.
            override suspend fun listDevices(bearerToken: String, projectId: String) = SdmDevicesResponse(
                devices = listOf("door" to "DOORBELL", "yard" to "CAMERA").map { (id, type) ->
                    SdmDeviceDto(
                        name = "enterprises/p/devices/$id",
                        type = "sdm.devices.types.$type",
                        traits = mapOf(
                            "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                        ),
                    )
                }
            )

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                if (body.command.endsWith("GenerateRtspStream")) {
                    rtspCalls.add(deviceId)
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.example/$deviceId"),
                            "streamExtensionToken" to "ext-$deviceId",
                            "expiresAt" to "2099-01-01T00:00:00.000Z",
                        )
                    )
                }
                return ExecuteCommandResponse()
            }
        }
        // Players outliving the test fail a later runTest with UncaughtExceptionsBeforeTest.
        val createdPlayers = java.util.Collections.synchronizedList(mutableListOf<androidx.media3.exoplayer.ExoPlayer>())
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer =
                androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also { createdPlayers.add(it) }

            override fun release() {
                synchronized(createdPlayers) {
                    createdPlayers.forEach { runCatching { it.release() } }
                    createdPlayers.clear()
                }
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 0L,
                )
            }
            fun idleUntil(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline && !condition()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20))
                    Thread.sleep(10)
                }
            }

            idleUntil { rtspCalls.containsAll(listOf("door", "yard")) }
            vm.onAppBackgrounded(isChangingConfigurations = false, isInPipMode = false)
            rtspCalls.clear()

            // Android delivers the notification tap before onStart.
            vm.triggerInstantDoorbellLaunch("door")
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(300))
            assertTrue("Nothing should start while backgrounded: $rtspCalls", rtspCalls.isEmpty())

            vm.onAppForegrounded()
            idleUntil { rtspCalls.isNotEmpty() }
            assertEquals("The doorbell starts first, alone", listOf("door"), rtspCalls.toList())
            assertEquals("door", vm.uiState.value.instantDoorbellPendingCameraId)
            idleUntil { vm.uiState.value.streamStateFor("door") is StreamState.Live }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(300))
            assertEquals("Other cameras wait for the doorbell's video", listOf("door"), rtspCalls.toList())

            vm.onFirstVideoFrameRendered("door")
            idleUntil { "yard" in rtspCalls }
            assertEquals("Other cameras follow once the doorbell has video", listOf("door", "yard"), rtspCalls.toList())
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `doorbell launch delivered after the app resumes still starts ahead of other cameras`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        prefsStore.updatePreferWebRtc(false)
        val rtspCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String) = SdmDevicesResponse(
                devices = listOf("door" to "DOORBELL", "yard" to "CAMERA").map { (id, type) ->
                    SdmDeviceDto(
                        name = "enterprises/p/devices/$id",
                        type = "sdm.devices.types.$type",
                        traits = mapOf(
                            "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                        ),
                    )
                }
            )

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                if (body.command.endsWith("GenerateRtspStream")) {
                    rtspCalls.add(deviceId)
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.example/$deviceId"),
                            "streamExtensionToken" to "ext-$deviceId",
                            "expiresAt" to "2099-01-01T00:00:00.000Z",
                        )
                    )
                }
                return ExecuteCommandResponse()
            }
        }
        val createdPlayers = java.util.Collections.synchronizedList(mutableListOf<androidx.media3.exoplayer.ExoPlayer>())
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer =
                androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also { createdPlayers.add(it) }

            override fun release() {
                synchronized(createdPlayers) {
                    createdPlayers.forEach { runCatching { it.release() } }
                    createdPlayers.clear()
                }
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 0L,
                )
            }
            fun idleUntil(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline && !condition()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20))
                    Thread.sleep(10)
                }
            }

            idleUntil { rtspCalls.containsAll(listOf("door", "yard")) }
            vm.onAppBackgrounded(isChangingConfigurations = false, isInPipMode = false)
            rtspCalls.clear()

            // Resuming a stopped activity, Android calls onStart before onNewIntent.
            vm.onAppForegrounded()
            vm.triggerInstantDoorbellLaunch("door")
            idleUntil { vm.uiState.value.streamStateFor("door") is StreamState.Live }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(500))
            assertEquals("Other cameras wait for the doorbell's video", listOf("door"), rtspCalls.toList())

            vm.onFirstVideoFrameRendered("door")
            idleUntil { "yard" in rtspCalls }
            assertEquals("Other cameras follow once the doorbell has video", listOf("door", "yard"), rtspCalls.toList())
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `a 429 on one camera holds back stream commands for every camera`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        prefsStore.updatePreferWebRtc(false)
        val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String) = SdmDevicesResponse(
                devices = listOf("cam-a", "cam-b").map { id ->
                    SdmDeviceDto(
                        name = "enterprises/p/devices/$id",
                        type = "sdm.devices.types.CAMERA",
                        traits = mapOf(
                            "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                        ),
                    )
                }
            )

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                if (!body.command.endsWith("GenerateRtspStream")) return ExecuteCommandResponse()
                calls.add(deviceId to System.currentTimeMillis())
                // The first command of all is refused, as SDM does once the user's quota is spent.
                if (calls.size == 1) {
                    throw HttpException(
                        Response.error<ExecuteCommandResponse>(429, "Rate limited".toResponseBody("text/plain".toMediaType()))
                    )
                }
                return ExecuteCommandResponse(
                    results = mapOf(
                        "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.example/$deviceId"),
                        "streamExtensionToken" to "ext-$deviceId",
                        "expiresAt" to "2099-01-01T00:00:00.000Z",
                    )
                )
            }
        }
        val createdPlayers = java.util.Collections.synchronizedList(mutableListOf<androidx.media3.exoplayer.ExoPlayer>())
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer =
                androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also { createdPlayers.add(it) }

            override fun release() {
                synchronized(createdPlayers) {
                    createdPlayers.forEach { runCatching { it.release() } }
                    createdPlayers.clear()
                }
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 0L,
                    // Long enough that the second camera starts during the cooldown.
                    streamStaggerMs = 50L,
                    rateLimitBaseDelayMs = 600L,
                )
            }
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline &&
                listOf("cam-a", "cam-b").any { vm.uiState.value.streamStateFor(it) !is StreamState.Live }
            ) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }

            assertTrue("Both cameras recover: $calls", listOf("cam-a", "cam-b").all { vm.uiState.value.streamStateFor(it) is StreamState.Live })
            val (refusedCamera, refusedAt) = calls.first()
            val other = calls.first { it.first != refusedCamera }
            assertTrue(
                "The other camera must wait out the cooldown, not hit the quota again (${other.second - refusedAt} ms)",
                other.second - refusedAt >= 500L,
            )
            assertEquals("No camera is refused twice", 3, calls.size)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `restarting a live stream stops the old session on the camera`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        prefsStore.updatePreferWebRtc(false)
        val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
        var generated = 0
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String) = SdmDevicesResponse(
                devices = listOf(
                    SdmDeviceDto(
                        name = "enterprises/p/devices/door",
                        type = "sdm.devices.types.DOORBELL",
                        traits = mapOf(
                            "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("RTSP")),
                        ),
                    )
                )
            )

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                val name = body.command.substringAfterLast('.')
                if (name == "GenerateRtspStream") {
                    generated++
                    commands.add("Generate")
                    return ExecuteCommandResponse(
                        results = mapOf(
                            "streamUrls" to mapOf("rtspUrl" to "rtsps://stream.example/$generated"),
                            "streamExtensionToken" to "ext-$generated",
                            "expiresAt" to "2099-01-01T00:00:00.000Z",
                        )
                    )
                }
                commands.add("$name ${body.params["streamExtensionToken"]}")
                return ExecuteCommandResponse()
            }
        }
        val createdPlayers = java.util.Collections.synchronizedList(mutableListOf<androidx.media3.exoplayer.ExoPlayer>())
        val rtspManager = object : RtspPlayerManager(context) {
            override fun playStreamUrl(
                cameraId: String,
                streamUrl: String,
                bufferMs: Int,
                muteAudioOnStart: Boolean,
                onFirstFrameRendered: () -> Unit,
                onStreamError: (String) -> Unit,
            ): androidx.media3.exoplayer.ExoPlayer =
                androidx.media3.exoplayer.ExoPlayer.Builder(context).build().also { createdPlayers.add(it) }

            override fun release() {
                synchronized(createdPlayers) {
                    createdPlayers.forEach { runCatching { it.release() } }
                    createdPlayers.clear()
                }
                super.release()
            }
        }
        val webRtcEngine = WebRtcEngine(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    streamFirstFrameTimeoutMs = 0L,
                )
            }
            fun idleUntil(condition: () -> Boolean) {
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline && !condition()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                        .idleFor(java.time.Duration.ofMillis(20))
                    Thread.sleep(10)
                }
            }

            idleUntil { vm.uiState.value.streamStateFor("door") is StreamState.Live }
            val camera = vm.uiState.value.cameras.single()
            vm.startStream(camera, forceRestart = true)
            idleUntil { "StopRtspStream ext-1" in commands && generated == 2 }

            assertTrue("The first session must be stopped before it is replaced: $commands", "StopRtspStream ext-1" in commands)
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            webRtcEngine.closeAllSessions()
            db.close()
        }
    }

    @Test
    fun `a camera that connects but sends no video is retried soon, a bounded number of times`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, NestInstantDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val prefsStore = InMemorySessionStore(context)
        prefsStore.saveAuthSession(AuthSession("tok", "ref", System.currentTimeMillis() + 3_600_000L))
        val generated = java.util.concurrent.atomic.AtomicInteger()
        val sdmApi = object : SdmApiService {
            override suspend fun listDevices(bearerToken: String, projectId: String) = SdmDevicesResponse(
                devices = listOf(
                    SdmDeviceDto(
                        name = "enterprises/p/devices/door",
                        type = "sdm.devices.types.DOORBELL",
                        traits = mapOf(
                            "sdm.devices.traits.CameraLiveStream" to mapOf("supportedProtocols" to listOf("WEB_RTC")),
                        ),
                    )
                )
            )

            override suspend fun executeCommand(
                bearerToken: String,
                projectId: String,
                deviceId: String,
                body: ExecuteCommandRequest,
            ): ExecuteCommandResponse {
                if (!body.command.endsWith("GenerateWebRtcStream")) return ExecuteCommandResponse()
                val n = generated.incrementAndGet()
                return ExecuteCommandResponse(
                    results = mapOf(
                        "answerSdp" to "v=0\r\n",
                        "mediaSessionId" to "media-$n",
                        "expiresAt" to "2099-01-01T00:00:00.000Z",
                    )
                )
            }
        }
        // Every session connects and never sends a frame, as the doorbell did after a ring.
        val webRtcEngine = object : WebRtcEngine(context) {
            private val tokens = java.util.concurrent.atomic.AtomicLong()
            private val onConnected = java.util.concurrent.ConcurrentHashMap<Long, (Long) -> Unit>()

            override suspend fun createOfferSdp(
                cameraId: String,
                muteAudioOnStart: Boolean,
                includeLocalMic: Boolean,
                onIceConnected: (sessionToken: Long) -> Unit,
                onConnectionFailed: (sessionToken: Long, reason: String) -> Unit,
                onFirstFrameDecoded: (sessionToken: Long) -> Unit,
            ): com.example.streaming.WebRtcOfferSession {
                val token = tokens.incrementAndGet()
                onConnected[token] = onIceConnected
                return com.example.streaming.WebRtcOfferSession(token, "v=0\r\n")
            }

            override suspend fun applyAnswerSdp(cameraId: String, sessionToken: Long, answerSdp: String) {
                onConnected.remove(sessionToken)?.invoke(sessionToken)
            }
        }
        val rtspManager = RtspPlayerManager(context)
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val oauthManager = object : NestOAuthManager(prefsStore, NetworkModule.oAuthApi) {
                override fun getConfigStatus() = SdmConfigStatus("p", "c", false)
                override suspend fun getValidAccessToken(): Result<String> = Result.success("tok")
            }
            val repo = NestCameraRepository(
                sdmApi = sdmApi,
                oAuthManager = oauthManager,
                cameraDao = db.cachedCameraDao(),
                prefsStore = prefsStore,
            )
            val vm = createVmForTest(vmStore) {
                com.example.ui.viewmodel.NestInstantViewModel(
                    oAuthManager = oauthManager,
                    cameraRepository = repo,
                    prefsStore = prefsStore,
                    webRtcEngine = webRtcEngine,
                    rtspPlayerManager = rtspManager,
                    // Long enough that only the connected-without-video timeout can act.
                    streamFirstFrameTimeoutMs = 60_000L,
                    connectedNoVideoTimeoutMs = 100L,
                )
            }
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline && vm.uiState.value.streamStateFor("door") !is StreamState.Error) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }

            val state = vm.uiState.value.streamStateFor("door")
            assertTrue("A silent camera should be retried, then give up: $state", state is StreamState.Error)
            assertTrue((state as StreamState.Error).message.contains("sent no video"))
            assertEquals("Connecting must not reset the retry budget", 5, generated.get())
        } finally {
            vmStore.clear()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(25))
            rtspManager.release()
            db.close()
        }
    }

    private fun createVmForTest(
        store: androidx.lifecycle.ViewModelStore,
        factory: () -> com.example.ui.viewmodel.NestInstantViewModel,
    ): com.example.ui.viewmodel.NestInstantViewModel {
        return androidx.lifecycle.ViewModelProvider(
            store,
            object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = factory() as T
            },
        )[com.example.ui.viewmodel.NestInstantViewModel::class.java]
    }

    // The real store encrypts with the Android Keystore, which Robolectric does not provide.
    private open class InMemorySessionStore(context: Context) : TokenAndPrefsStore(context) {
        private val session = kotlinx.coroutines.flow.MutableStateFlow<AuthSession?>(null)
        override val authSessionFlow: kotlinx.coroutines.flow.Flow<AuthSession?> = session
        override suspend fun getAuthSession(): AuthSession? = session.value
        override suspend fun saveAuthSession(session: AuthSession) {
            this.session.value = session
        }

        override suspend fun clearAuthSession() {
            session.value = null
        }
    }

    private class RefreshFailingOAuthApi(
        private val code: Int,
        private val body: String,
    ) : com.example.data.remote.GoogleOAuthApiService {
        var refreshes = 0

        override suspend fun exchangeAuthorizationCode(
            clientId: String,
            clientSecret: String?,
            code: String,
            codeVerifier: String,
            grantType: String,
            redirectUri: String,
        ) = throw AssertionError("No exchange expected")

        override suspend fun refreshAccessToken(
            clientId: String,
            clientSecret: String?,
            refreshToken: String,
            grantType: String,
        ): com.example.data.remote.OAuthTokenResponse {
            refreshes++
            throw HttpException(
                Response.error<com.example.data.remote.OAuthTokenResponse>(
                    code,
                    body.toResponseBody("application/json".toMediaType()),
                )
            )
        }
    }

    private fun expiredSession() = AuthSession(
        accessToken = "access-old",
        refreshToken = "refresh-dead",
        expiresAtEpochMs = System.currentTimeMillis() - 1_000L,
        accountEmail = "resident@example.com",
    )

    private class FakeSdmApiService : SdmApiService {
        override suspend fun listDevices(bearerToken: String, projectId: String): SdmDevicesResponse =
            SdmDevicesResponse()

        override suspend fun executeCommand(
            bearerToken: String,
            projectId: String,
            deviceId: String,
            body: ExecuteCommandRequest,
        ): ExecuteCommandResponse = ExecuteCommandResponse()
    }
}

