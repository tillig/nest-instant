package com.example.notifications

import android.graphics.Bitmap
import com.example.NestInstantApp
import com.example.data.model.StreamProtocol
import com.example.diagnostics.DiagnosticLog
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class NestFirebaseMessagingService : FirebaseMessagingService() {

    // Both callbacks run on a Firebase worker thread, and Firebase stops the service as soon as they
    // return. Work launched into a scope and left running gets canceled with the service, so block
    // until it finishes, within Firebase's processing window.

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val app = application as? NestInstantApp ?: return
        runBlocking {
            withTimeoutOrNull(TOKEN_SYNC_TIMEOUT_MS) {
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
            } ?: DiagnosticLog.log("Push", "Timed out syncing refreshed FCM token; it will sync on next app launch.")
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = application as? NestInstantApp ?: return
        runBlocking {
            withTimeoutOrNull(MESSAGE_TIMEOUT_MS) {
                processIncomingPushData(
                    app = app,
                    data = message.data,
                    messageId = message.messageId,
                )
            } ?: DiagnosticLog.log("Push", "Timed out handling push ${message.messageId}.")
        }
    }

    companion object {
        // Firebase allows roughly 10 seconds of work per high-priority message.
        private const val MESSAGE_TIMEOUT_MS = 9_000L
        private const val TOKEN_SYNC_TIMEOUT_MS = 9_000L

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
            ) ?: return dropped("not a doorbell chime payload")
            DiagnosticLog.log("Push", "Chime for ${event.deviceId} received ${nowEpochMs - event.timestampMs} ms after the ring")

            if (!event.isFreshEvent(nowEpochMs = nowEpochMs)) {
                return dropped("stale event (${nowEpochMs - event.timestampMs} ms old)")
            }

            val prefs = prefsStore.preferencesFlow.first()
            if (!prefs.doorbellAlertsEnabled) {
                return dropped("doorbell alerts are turned off")
            }

            // Only alert for a signed-in Nest session that owns this device.
            prefsStore.getAuthSession() ?: return dropped("not signed in to Nest")
            val ownedCamera = cameraRepository.getCachedCameras()
                .firstOrNull { it.id == event.deviceId }
                ?: return dropped("device ${event.deviceId} is not in the local camera cache")

            if (!DoorbellAlertDeduplicator.markIfNew(event.dedupKey)) {
                return dropped("duplicate ${event.dedupKey}")
            }

            // Alert first: the snapshot takes a round trip to SDM, and many doorbells never
            // provide one, so waiting for it only delays the alert.
            notifyFn(ownedCamera.displayName, ownedCamera.id, null)
            DiagnosticLog.log("Push", "Notification posted for ${ownedCamera.id}")

            val canCaptureSnapshot = ownedCamera.supportsEventImage ||
                ownedCamera.supportedProtocols.contains(StreamProtocol.RTSP)
            val eventId = event.eventId
            if (eventId != null && canCaptureSnapshot) {
                val snapshot = withTimeoutOrNull(snapshotTimeoutMs) {
                    cameraRepository.fetchDoorbellEventSnapshot(
                        deviceId = event.deviceId,
                        eventId = eventId,
                    ).getOrNull()
                }
                if (snapshot != null) {
                    notifyFn(ownedCamera.displayName, ownedCamera.id, snapshot)
                    DiagnosticLog.log("Push", "Snapshot added to the notification for ${ownedCamera.id}")
                }
            }
            return true
        }

        private fun dropped(reason: String): Boolean {
            DiagnosticLog.log("Push", "Doorbell push ignored: $reason")
            return false
        }
    }
}
