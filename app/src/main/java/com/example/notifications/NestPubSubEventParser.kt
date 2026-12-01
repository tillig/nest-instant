package com.example.notifications

import android.util.Base64
import com.example.data.remote.PubSubReceivedMessageDto
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class DoorbellChimeEvent(
    val deviceId: String,
    val resourceName: String,
    val eventId: String?,
    val eventSessionId: String?,
    val eventThreadId: String?,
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

object NestPubSubEventParser {

    private const val CHIME_EVENT_KEY = "sdm.devices.events.DoorbellChime.Chime"
    private val SUBSCRIPTION_REGEX = Regex("^projects/[^/]+/subscriptions/[^/]+$")

    fun normalizeSubscriptionPath(raw: String): String {
        return raw.trim()
            .removePrefix("https://pubsub.googleapis.com/v1/")
            .removePrefix("/")
    }

    fun isValidSubscriptionPath(raw: String): Boolean {
        val normalized = normalizeSubscriptionPath(raw)
        return SUBSCRIPTION_REGEX.matches(normalized)
    }

    fun parseDoorbellChime(received: PubSubReceivedMessageDto): DoorbellChimeEvent? {
        val message = received.message ?: return null
        val encoded = message.data?.takeIf { it.isNotBlank() } ?: return null
        val jsonText = decodeBase64Utf8(encoded) ?: return null

        return runCatching {
            val root = JSONObject(jsonText)
            val resourceUpdate = root.optJSONObject("resourceUpdate") ?: return null
            val resourceName = resourceUpdate.optString("name").takeIf { it.isNotBlank() } ?: return null
            val deviceId = resourceName.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return null
            val events = resourceUpdate.optJSONObject("events") ?: return null
            val chimeObj = events.optJSONObject(CHIME_EVENT_KEY) ?: return null

            val eventId = chimeObj.optString("eventId").takeIf { it.isNotBlank() }
                ?: root.optString("eventId").takeIf { it.isNotBlank() }
            val eventSessionId = chimeObj.optString("eventSessionId").takeIf { it.isNotBlank() }
            val eventThreadId = root.optString("eventThreadId").takeIf { it.isNotBlank() }

            val rawTimestamp = root.optString("timestamp").takeIf { it.isNotBlank() }
                ?: message.publishTime
            val timestampMs = parseIsoTimestampMs(rawTimestamp) ?: System.currentTimeMillis()
            val dedupKey = message.messageId?.takeIf { it.isNotBlank() }
                ?: eventId
                ?: eventThreadId
                ?: "$deviceId-$timestampMs"

            DoorbellChimeEvent(
                deviceId = deviceId,
                resourceName = resourceName,
                eventId = eventId,
                eventSessionId = eventSessionId,
                eventThreadId = eventThreadId,
                timestampMs = timestampMs,
                dedupKey = dedupKey,
            )
        }.getOrNull()
    }

    private fun decodeBase64Utf8(encoded: String): String? {
        val standard = runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
        if (!standard.isNullOrBlank() && standard.trimStart().startsWith("{")) {
            return standard
        }
        return runCatching {
            String(Base64.decode(encoded, Base64.URL_SAFE), Charsets.UTF_8)
        }.getOrNull()
    }

    internal fun parseIsoTimestampMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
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
        // Fallback for microsecond/nanosecond timestamps like 2026-12-01T12:00:00.123456Z
        val trimmedMicros = raw.replace(Regex("(\\.\\d{3})\\d+Z$"), "$1Z")
        if (trimmedMicros != raw) {
            return runCatching {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(trimmedMicros)?.time
            }.getOrNull()
        }
        return null
    }
}
