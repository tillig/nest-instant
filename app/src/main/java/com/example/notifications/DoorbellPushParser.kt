package com.example.notifications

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

object DoorbellAlertDeduplicator {
    private const val MAX_SEEN_KEYS = 100
    private val seenKeys = LinkedHashSet<String>()

    fun markIfNew(dedupKey: String): Boolean {
        if (dedupKey.isBlank()) return false
        return synchronized(seenKeys) {
            if (!seenKeys.add(dedupKey)) {
                false
            } else {
                while (seenKeys.size > MAX_SEEN_KEYS) {
                    val oldest = seenKeys.iterator().next()
                    seenKeys.remove(oldest)
                }
                true
            }
        }
    }

    fun clearForTest() {
        synchronized(seenKeys) {
            seenKeys.clear()
        }
    }
}
