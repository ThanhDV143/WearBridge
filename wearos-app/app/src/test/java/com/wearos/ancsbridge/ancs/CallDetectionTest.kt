package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.ble.AncsConstants
import org.junit.Assert.*
import org.junit.Test

class CallDetectionTest {

    private fun detect(
        title: String,
        message: String,
        category: Int = AncsConstants.CATEGORY_SOCIAL,
        positive: String? = null
    ) = CallDetection.isIncomingCall(category, title, message, positive)

    @Test
    fun `the incoming call category always counts`() {
        assertTrue(detect("Marie", "", category = AncsConstants.CATEGORY_INCOMING_CALL))
    }

    @Test
    fun `VoIP call wording requires an explicit answer action`() {
        assertTrue(detect("Marie", "☎ Incoming voice call", positive = "Answer"))
        assertTrue(detect("Paul is calling", "", positive = "Answer"))
        assertTrue(detect("An", "Cuộc gọi video đến", positive = "Nghe máy"))
        assertFalse(detect("Marie", "Incoming video call"))
    }

    @Test
    fun `chat messages about calls don't`() {
        assertFalse(detect("Marie", "Missed voice call"))
        assertFalse(detect("Marie", "video call at 8?"))
        assertFalse(detect("Marie", "I'm bringing food"))
        assertFalse(detect("Marie", "Appel vocal manqué ☎"))
        assertFalse(detect("Marie", "Incoming call", positive = "Mark as read"))
        assertFalse(detect("An", "Mình đang gọi cho Lan", positive = "Trả lời"))
        assertFalse(detect("An", "Cuộc gọi video nhỡ"))
        assertFalse(detect("An", "Cuộc gọi đến", category = AncsConstants.CATEGORY_MISSED_CALL))
        assertFalse(detect("An", "☎ Số điện thoại mới đây"))
    }
}
