package com.wearos.ancsbridge.ancs

import android.os.SystemClock
import com.wearos.ancsbridge.ble.AncsConstants
import com.wearos.ancsbridge.model.AncsNotification

/**
 * Recognises a notification the iPhone delivers again under a new uid.
 *
 * iOS can re-add the Phone app's missed-call notification without the PreExisting flag
 * after another call ends. Match that case using its timestamp and contents.
 */
class RedeliveryFilter(private val capacity: Int = 200, private val now: () -> Long = SystemClock::elapsedRealtime) {

    private val seen = LinkedHashMap<NotificationKey, Long>()

    fun clear() = seen.clear()

    private data class NotificationKey(
        val title: String,
        val subtitle: String,
        val message: String,
        val date: String
    )

    /**
     * Records the notification.
     * @return true if an identical one was already recorded, i.e. this is a redelivery.
     */
    fun isRedelivery(notification: AncsNotification): Boolean {
        if (notification.categoryId != AncsConstants.CATEGORY_MISSED_CALL ||
            notification.appIdentifier != "com.apple.mobilephone"
        ) return false
        val date = notification.date
        if (date.isNullOrEmpty()) return false

        val key = NotificationKey(
            notification.title,
            notification.subtitle.orEmpty(),
            notification.message,
            date
        )

        val observedAt = now()
        val elapsed = seen[key]?.let { observedAt - it }
        if (elapsed != null && elapsed < 86_400_000L) return true
        seen.remove(key)
        seen[key] = observedAt

        if (seen.size > capacity) {
            val oldest = seen.iterator()
            oldest.next()
            oldest.remove()
        }
        return false
    }
}
