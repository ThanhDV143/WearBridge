package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.model.AncsNotification
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedeliveryFilterTest {

    private fun notification(
        uid: Long,
        title: String = "Missed Call",
        message: String = "Someone",
        date: String? = "20261203T145000"
    ) = AncsNotification(
        uid = uid,
        appIdentifier = "com.apple.mobilephone",
        appDisplayName = "Phone",
        title = title,
        subtitle = null,
        message = message,
        date = date,
        categoryId = 2,
        eventFlags = 0x18,
        positiveActionLabel = "Dial",
        negativeActionLabel = "Clear"
    )

    @Test
    fun `same notification under a new uid is a redelivery`() {
        val filter = RedeliveryFilter()

        assertFalse(filter.isRedelivery(notification(uid = 24)))
        assertTrue(filter.isRedelivery(notification(uid = 28)))
        assertTrue(filter.isRedelivery(notification(uid = 30)))
    }

    @Test
    fun `identical chat messages from the same second are independent`() {
        val filter = RedeliveryFilter()
        val first = notification(uid = 1).copy(appIdentifier = "com.example.chat", categoryId = 4)

        assertFalse(filter.isRedelivery(first))
        assertFalse(filter.isRedelivery(first.copy(uid = 2)))
    }

    @Test
    fun `forgetting a peer discards its missed call fingerprints`() {
        val filter = RedeliveryFilter()
        assertFalse(filter.isRedelivery(notification(uid = 1)))
        filter.clear()
        assertFalse(filter.isRedelivery(notification(uid = 2)))
    }

    @Test
    fun `missed-call fingerprints expire after one day`() {
        var now = 0L
        val filter = RedeliveryFilter(now = { now })
        assertFalse(filter.isRedelivery(notification(uid = 1)))
        now = 86_400_000L
        assertFalse(filter.isRedelivery(notification(uid = 2)))
    }

    @Test
    fun `a later notification with the same text is not a redelivery`() {
        val filter = RedeliveryFilter()
        filter.isRedelivery(notification(uid = 1, date = "20261203T145000"))

        assertFalse(filter.isRedelivery(notification(uid = 2, date = "20261203T201013")))
    }

    @Test
    fun `different content at the same second is not a redelivery`() {
        val filter = RedeliveryFilter()
        filter.isRedelivery(notification(uid = 1, message = "Someone"))

        assertFalse(filter.isRedelivery(notification(uid = 2, message = "Someone else")))
    }

    @Test
    fun `separator characters do not merge distinct title and subtitle`() {
        val filter = RedeliveryFilter()
        val first = notification(uid = 1, title = "Sender\u001FGroup").copy(subtitle = "Topic")
        val second = notification(uid = 2, title = "Sender").copy(subtitle = "Group\u001FTopic")

        assertFalse(filter.isRedelivery(first))
        assertFalse(filter.isRedelivery(second))
        assertTrue(filter.isRedelivery(first.copy(uid = 3)))
    }

    @Test
    fun `a notification without a timestamp is never a redelivery`() {
        val filter = RedeliveryFilter()

        assertFalse(filter.isRedelivery(notification(uid = 1, date = null)))
        assertFalse(filter.isRedelivery(notification(uid = 2, date = null)))
    }

    @Test
    fun `the oldest entry is forgotten once capacity is exceeded`() {
        val filter = RedeliveryFilter(capacity = 2)
        filter.isRedelivery(notification(uid = 1, message = "a"))
        filter.isRedelivery(notification(uid = 2, message = "b"))
        filter.isRedelivery(notification(uid = 3, message = "c"))

        assertFalse(filter.isRedelivery(notification(uid = 4, message = "a")))
        assertTrue(filter.isRedelivery(notification(uid = 5, message = "c")))
    }
}
