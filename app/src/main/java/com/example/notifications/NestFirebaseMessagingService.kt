package com.example.notifications

import android.graphics.Bitmap
import com.example.NestInstantApp
import com.example.data.model.StreamProtocol
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class NestFirebaseMessagingService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val app = application as? NestInstantApp ?: return
        serviceScope.launch {
            app.prefsStore.saveFcmToken(token)
            if (app.pushRegistrationRepository.isPushSignedIn()) {
                val cameras = app.cameraRepository.getCachedCameras()
                val alertsEnabled = app.prefsStore.preferencesFlow.first().doorbellAlertsEnabled
                app.pushRegistrationRepository.syncRegistration(
                    cameraIds = cameras.map { it.id },
                    alertsEnabled = alertsEnabled,
                    explicitToken = token,
                )
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = application as? NestInstantApp ?: return
        serviceScope.launch {
            processIncomingPushData(
                app = app,
                data = message.data,
                messageId = message.messageId,
            )
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        internal suspend fun processIncomingPushData(
            app: NestInstantApp,
            data: Map<String, String>,
            messageId: String? = null,
            nowEpochMs: Long = System.currentTimeMillis(),
            snapshotTimeoutMs: Long = 4_000L,
            prefsStore: com.example.data.local.TokenAndPrefsStore = app.prefsStore,
            cameraRepository: com.example.data.repository.NestCameraRepository = app.cameraRepository,
            notifyFn: (cameraName: String, cameraId: String, snapshot: Bitmap?) -> Unit = { name, id, bmp ->
                DoorbellNotificationHelper.showDoorbellRingNotification(
                    context = app,
                    cameraName = name,
                    cameraId = id,
                    snapshotBitmap = bmp,
                )
            },
        ): Boolean {
            val event = DoorbellPushParser.parseFcmData(
                data = data,
                fallbackMessageId = messageId,
                nowEpochMs = nowEpochMs,
            ) ?: return false

            if (!event.isFreshEvent(nowEpochMs = nowEpochMs)) {
                return false
            }

            val prefs = prefsStore.preferencesFlow.first()
            if (!prefs.doorbellAlertsEnabled) {
                return false
            }

            // Ownership & session verification: only alert if signed into Nest and deviceId belongs to this user
            prefsStore.getAuthSession() ?: return false
            val ownedCamera = cameraRepository.getCachedCameras()
                .firstOrNull { it.id == event.deviceId }
                ?: return false

            if (!DoorbellAlertDeduplicator.markIfNew(event.dedupKey)) {
                return false
            }

            val canCaptureSnapshot = ownedCamera.supportsEventImage ||
                ownedCamera.supportedProtocols.contains(StreamProtocol.RTSP)
            val eventId = event.eventId
            val snapshot = if (eventId != null && canCaptureSnapshot) {
                withTimeoutOrNull(snapshotTimeoutMs) {
                    cameraRepository.fetchDoorbellEventSnapshot(
                        deviceId = event.deviceId,
                        eventId = eventId,
                    ).getOrNull()
                }
            } else {
                null
            }

            notifyFn(ownedCamera.displayName, ownedCamera.id, snapshot)
            return true
        }
    }
}
