package com.example.notifications

import android.content.Context
import android.content.SharedPreferences

data class DoorbellChimeEvent(
    val deviceId: String,
    val eventId: String?,
    val timestampMs: Long,
    val dedupKey: String,
) {
    fun isFreshEvent(
        nowEpochMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    ): Boolean {
        return (nowEpochMs - timestampMs) <= maxAgeMs
    }

    companion object {
        const val DEFAULT_MAX_AGE_MS = 120_000L
    }
}

object DoorbellPushParser {

    const val EVENT_TYPE_DOORBELL_CHIME = "doorbell_chime"

    fun parseFcmData(
        data: Map<String, String>,
        fallbackMessageId: String? = null,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): DoorbellChimeEvent? {
        val type = data["type"]?.trim()
        if (type != EVENT_TYPE_DOORBELL_CHIME) return null

        val deviceId = data["deviceId"]?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val eventId = data["eventId"]?.trim()?.takeIf { it.isNotBlank() }
        val timestampMs = data["timestampMs"]?.trim()?.toLongOrNull() ?: nowEpochMs
        val dedupKey = data["dedupKey"]?.trim()?.takeIf { it.isNotBlank() }
            ?: fallbackMessageId?.takeIf { it.isNotBlank() }
            ?: eventId
            ?: "$deviceId-$timestampMs"

        return DoorbellChimeEvent(
            deviceId = deviceId,
            eventId = eventId,
            timestampMs = timestampMs,
            dedupKey = dedupKey,
        )
    }
}

/**
 * Remembers recent rings so one ring alerts once. Each push usually starts a fresh process, so
 * the keys are kept on disk; memory alone forgets them between pushes.
 */
object DoorbellAlertDeduplicator {
    private const val MAX_SEEN_KEYS = 100
    private const val PREFS_NAME = "doorbell_alert_dedup"
    private const val PREFS_KEY = "recent"

    // A ring's thread can keep updating for a few minutes; longer than the freshness window.
    private const val RETENTION_MS = 15 * 60_000L

    private val seenKeys = LinkedHashMap<String, Long>()

    @Volatile
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        val store = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(seenKeys) {
            prefs = store
            store.getString(PREFS_KEY, null).orEmpty().lineSequence().forEach { line ->
                val key = line.substringBeforeLast('|', "")
                val seenAt = line.substringAfterLast('|').toLongOrNull()
                if (key.isNotEmpty() && seenAt != null) seenKeys[key] = seenAt
            }
        }
    }

    fun markIfNew(dedupKey: String, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (dedupKey.isBlank()) return false
        return synchronized(seenKeys) {
            seenKeys.entries.removeAll { nowEpochMs - it.value > RETENTION_MS }
            if (seenKeys.containsKey(dedupKey)) return@synchronized false
            seenKeys[dedupKey] = nowEpochMs
            while (seenKeys.size > MAX_SEEN_KEYS) {
                seenKeys.remove(seenKeys.keys.first())
            }
            // commit, not apply: the push service's process may end as soon as this returns.
            prefs?.edit()?.putString(PREFS_KEY, seenKeys.entries.joinToString("\n") { "${it.key}|${it.value}" })?.commit()
            true
        }
    }

    fun clearForTest() {
        synchronized(seenKeys) {
            seenKeys.clear()
            prefs?.edit()?.clear()?.commit()
        }
    }
}
