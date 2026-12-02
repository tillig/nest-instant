package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class PushRegistration(
    @DocumentId val id: String = "",
    val userId: String = "",
    val fcmToken: String = "",
    val cameraIds: List<String> = emptyList(),
    val alertsEnabled: Boolean = true,
    val platform: String = "android",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun toCreateMap(): Map<String, Any> {
        return mapOf(
            "userId" to userId,
            "fcmToken" to fcmToken,
            "cameraIds" to cameraIds.take(MAX_CAMERA_IDS),
            "alertsEnabled" to alertsEnabled,
            "platform" to platform,
            "createdAt" to FieldValue.serverTimestamp(),
            "updatedAt" to FieldValue.serverTimestamp(),
        )
    }

    companion object {
        const val MAX_CAMERA_IDS = 50
    }
}
