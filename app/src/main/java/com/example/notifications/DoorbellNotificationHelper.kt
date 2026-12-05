package com.example.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

object DoorbellNotificationHelper {

    const val CHANNEL_DOORBELL_RING = "doorbell_ring_alerts"
    const val ACTION_INSTANT_DOORBELL = "com.aistudio.nestinstant.ACTION_INSTANT_DOORBELL"
    const val EXTRA_CAMERA_ID = "com.aistudio.nestinstant.EXTRA_CAMERA_ID"
    private const val NOTIFICATION_ID_DOORBELL = 4101

    fun ensureNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_DOORBELL_RING) != null) return

        val ringtoneUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val channel = NotificationChannel(
            CHANNEL_DOORBELL_RING,
            context.getString(R.string.notif_channel_doorbell_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notif_channel_doorbell_desc)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 250L, 120L, 250L)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setSound(ringtoneUri, audioAttrs)
        }
        manager.createNotificationChannel(channel)
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        if (!hasNotificationPermission(context)) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ensureNotificationChannels(context)
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager?.getNotificationChannel(CHANNEL_DOORBELL_RING)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return false
            }
        }
        return true
    }

    fun createOpenNotificationSettingsIntent(context: Context): Intent {
        ensureNotificationChannels(context)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_DOORBELL_RING)
            }
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }
    }

    private fun isShowing(context: Context, notificationId: Int): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return manager.activeNotifications.any { it.id == notificationId }
    }

    fun showDoorbellRingNotification(
        context: Context,
        cameraName: String,
        cameraId: String? = null,
        snapshotBitmap: Bitmap? = null,
        isTest: Boolean = false,
    ): Boolean {
        ensureNotificationChannels(context)
        if (!areNotificationsEnabled(context)) return false

        val notificationId = NOTIFICATION_ID_DOORBELL + ((cameraId?.hashCode() ?: 0) and 0x0FFF)
        // A snapshot only enriches a notification still on screen; once the user has tapped or
        // dismissed it, reposting would bring it back.
        if (snapshotBitmap != null && !isShowing(context, notificationId)) return false
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_INSTANT_DOORBELL
            if (!cameraId.isNullOrBlank()) {
                putExtra(EXTRA_CAMERA_ID, cameraId)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = if (isTest) "Test: $cameraName" else "$cameraName · Doorbell Ring"
        val body = when {
            isTest -> "Test doorbell ring alert · Tap to open live feed"
            snapshotBitmap != null -> "Visitor at $cameraName · Tap for live video"
            else -> "Someone rang $cameraName · Tap for live video"
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_DOORBELL_RING)
            .setSmallIcon(R.drawable.ic_doorbell_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            // Adding the snapshot reposts the same notification; it must not ring a second time.
            // A fresh ring posts without a snapshot first, so it still alerts.
            .setOnlyAlertOnce(snapshotBitmap != null)
            .setContentIntent(pendingIntent)

        if (snapshotBitmap != null) {
            builder.setLargeIcon(snapshotBitmap)
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(snapshotBitmap)
                    .bigLargeIcon(null as Bitmap?)
                    .setBigContentTitle(title)
                    .setSummaryText(body)
            )
        }

        return runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            true
        }.getOrDefault(false)
    }
}

