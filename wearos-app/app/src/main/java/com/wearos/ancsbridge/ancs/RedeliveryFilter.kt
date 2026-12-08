package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.model.AncsNotification

/**
 * Recognises a notification the iPhone delivers again under a new uid.
 *
 * iOS re-adds some notifications without the PreExisting flag. The clearest case is the
 * Phone app's missed-call notification: every time a call ends it is removed and added
 * again, so the watch announced the same hours-old missed call after each call.
 *
 * Two notifications are the same one when app, title, subtitle, message and the iPhone's
 * own timestamp (to the second) all match. Only that timestamp makes the match safe, so a
 * notification without one is never treated as a redelivery.
 */
class RedeliveryFilter(private val capacity: Int = 200) {

    private val seen = LinkedHashSet<NotificationKey>()

    private data class NotificationKey(
        val appIdentifier: String,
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
        val date = notification.date
        if (date.isNullOrEmpty()) return false

        val key = NotificationKey(
            notification.appIdentifier,
            notification.title,
            notification.subtitle.orEmpty(),
            notification.message,
            date
        )

        if (!seen.add(key)) return true

        if (seen.size > capacity) {
            val oldest = seen.iterator()
            oldest.next()
            oldest.remove()
        }
        return false
    }
}
