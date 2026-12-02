package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.local.TokenAndPrefsStore
import com.example.data.model.PushRegistration
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await

interface PushRegistrar {
    fun observeIsPushSignedIn(): Flow<Boolean>
    fun isPushSignedIn(): Boolean
    suspend fun syncRegistration(
        cameraIds: List<String>,
        alertsEnabled: Boolean,
        explicitToken: String? = null,
    ): Result<Unit>
    suspend fun unregisterCurrentDevice(): Result<Unit>
}

class PushRegistrationRepository(
    private val dbProvider: () -> FirebaseFirestore?,
    private val prefsStore: TokenAndPrefsStore,
    private val authProvider: () -> FirebaseAuth?,
    private val fcmTokenProvider: suspend () -> String? = {
        runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()
    },
) : PushRegistrar {

    constructor(context: Context, prefsStore: TokenAndPrefsStore) : this(
        dbProvider = {
            val appCtx = context.applicationContext
            if (FirebaseApp.getApps(appCtx).isEmpty()) {
                runCatching { FirebaseApp.initializeApp(appCtx) }
            }
            runCatching {
                FirebaseFirestore.getInstance(
                    appCtx.getString(R.string.firestore_database_id)
                )
            }.getOrNull()
        },
        prefsStore = prefsStore,
        authProvider = {
            val appCtx = context.applicationContext
            if (FirebaseApp.getApps(appCtx).isEmpty()) {
                runCatching { FirebaseApp.initializeApp(appCtx) }
            }
            runCatching { Firebase.auth }.getOrNull()
        },
    )

    private val db: FirebaseFirestore?
        get() = dbProvider()

    private val auth: FirebaseAuth?
        get() = authProvider()

    override fun observeIsPushSignedIn(): Flow<Boolean> {
        val firebaseAuth = auth ?: return flowOf(false)
        return callbackFlow {
            val listener = FirebaseAuth.AuthStateListener { stateAuth ->
                trySend(stateAuth.currentUser != null)
            }
            firebaseAuth.addAuthStateListener(listener)
            trySend(firebaseAuth.currentUser != null)
            awaitClose { firebaseAuth.removeAuthStateListener(listener) }
        }
    }

    override fun isPushSignedIn(): Boolean = auth?.currentUser != null

    override suspend fun syncRegistration(
        cameraIds: List<String>,
        alertsEnabled: Boolean,
        explicitToken: String?,
    ): Result<Unit> {
        val firestore = db
            ?: return Result.failure(IllegalStateException("Firestore is not configured in this build."))
        val uid = auth?.currentUser?.uid
        if (uid.isNullOrBlank()) {
            return Result.failure(IllegalStateException("Google Sign-In required before syncing push alerts."))
        }

        val resolvedToken = explicitToken?.trim()?.takeIf { it.isNotBlank() }
            ?: fcmTokenProvider()?.trim()?.takeIf { it.isNotBlank() }
            ?: prefsStore.getSavedFcmToken()
        if (resolvedToken.isNullOrBlank()) {
            return Result.failure(IllegalStateException("FCM registration token unavailable."))
        }
        prefsStore.saveFcmToken(resolvedToken)

        val installId = prefsStore.getOrCreateDeviceInstallId()
        val regId = registrationDocId(uid, installId)
        val docPath = "$COLLECTION_PUSH_REGISTRATIONS/$regId"
        val boundedCameraIds = cameraIds.distinct().take(PushRegistration.MAX_CAMERA_IDS)

        return try {
            val docRef = firestore.collection(COLLECTION_PUSH_REGISTRATIONS).document(regId)
            val existing = docRef.get().await()
            if (existing.exists()) {
                val parsed = existing.toObject(
                    PushRegistration::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE,
                )
                if (parsed?.userId == uid) {
                    docRef.update(
                        mapOf(
                            "fcmToken" to resolvedToken,
                            "cameraIds" to boundedCameraIds,
                            "alertsEnabled" to alertsEnabled,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        )
                    ).await()
                } else {
                    // Replace only if owned by uid per rules; should never occur with uid-prefixed regId
                    val createPayload = PushRegistration(
                        userId = uid,
                        fcmToken = resolvedToken,
                        cameraIds = boundedCameraIds,
                        alertsEnabled = alertsEnabled,
                    ).toCreateMap()
                    docRef.set(createPayload).await()
                }
            } else {
                val createPayload = PushRegistration(
                    userId = uid,
                    fcmToken = resolvedToken,
                    cameraIds = boundedCameraIds,
                    alertsEnabled = alertsEnabled,
                ).toCreateMap()
                docRef.set(createPayload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    override suspend fun unregisterCurrentDevice(): Result<Unit> {
        val firestore = db ?: return Result.success(Unit)
        val uid = auth?.currentUser?.uid
        if (uid.isNullOrBlank()) {
            return Result.success(Unit)
        }
        val installId = prefsStore.getOrCreateDeviceInstallId()
        val regId = registrationDocId(uid, installId)
        val docPath = "$COLLECTION_PUSH_REGISTRATIONS/$regId"
        return try {
            firestore.collection(COLLECTION_PUSH_REGISTRATIONS).document(regId).delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    internal fun registrationDocId(uid: String, installId: String): String {
        val safeUid = uid.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(64).ifBlank { "user" }
        val safeInstall = installId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(48).ifBlank { "dev" }
        return "${safeUid}_$safeInstall"
    }

    companion object {
        const val COLLECTION_PUSH_REGISTRATIONS = "pushRegistrations"
    }
}
