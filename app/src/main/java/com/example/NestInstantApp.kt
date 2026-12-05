package com.example

import android.app.Application
import com.example.data.auth.NestOAuthManager
import com.example.data.local.CameraSnapshotStore
import com.example.diagnostics.DiagnosticLog
import com.example.data.local.NestInstantDatabase
import com.example.data.local.TokenAndPrefsStore
import com.example.data.remote.NetworkModule
import com.example.data.repository.NestCameraRepository
import com.example.data.repository.PushRegistrationRepository
import com.example.streaming.RtspPlayerManager
import com.example.streaming.WebRtcEngine
import com.google.firebase.FirebaseApp

class NestInstantApp : Application() {

    lateinit var prefsStore: TokenAndPrefsStore
        private set
    lateinit var oAuthManager: NestOAuthManager
        private set
    lateinit var cameraRepository: NestCameraRepository
        private set
    lateinit var pushRegistrationRepository: PushRegistrationRepository
        private set
    lateinit var webRtcEngine: WebRtcEngine
        private set
    lateinit var rtspPlayerManager: RtspPlayerManager
        private set
    lateinit var snapshotStore: CameraSnapshotStore
        private set

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.initialize(this)
        DiagnosticLog.log("App", "Process started")
        com.example.notifications.DoorbellAlertDeduplicator.initialize(this)
        if (FirebaseApp.getApps(this).isEmpty()) {
            runCatching { FirebaseApp.initializeApp(this) }
        }
        com.example.notifications.DoorbellNotificationHelper.ensureNotificationChannels(this)
        prefsStore = TokenAndPrefsStore(this)
        oAuthManager = NestOAuthManager(prefsStore, NetworkModule.oAuthApi)
        val db = NestInstantDatabase.getInstance(this)
        cameraRepository = NestCameraRepository(
            sdmApi = NetworkModule.sdmApi,
            oAuthManager = oAuthManager,
            cameraDao = db.cachedCameraDao(),
            prefsStore = prefsStore,
        )
        pushRegistrationRepository = PushRegistrationRepository(
            context = this,
            prefsStore = prefsStore,
        )
        webRtcEngine = WebRtcEngine(this).apply {
            // Pre-warm PeerConnectionFactory & EGL context immediately on app launch
            prewarm()
        }
        rtspPlayerManager = RtspPlayerManager(this)
        snapshotStore = CameraSnapshotStore(java.io.File(noBackupFilesDir, "camera_snapshots"))
    }
}
