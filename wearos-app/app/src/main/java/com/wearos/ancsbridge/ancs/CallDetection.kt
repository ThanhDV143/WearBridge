package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.ble.AncsConstants

/**
 * Treats the incoming-call category as authoritative. A VoIP alert in another category
 * requires both call wording and an explicit Answer action.
 */
object CallDetection {

    private val ringing = Regex(
        """\bincoming\s+(voice\s+|video\s+|audio\s+)?call\b|\bis\s+calling\b|\bringing\b|cuộc gọi (thoại |video )?đến|đang gọi""",
        RegexOption.IGNORE_CASE
    )
    private val missed = Regex("""\bmissed\b|\bmanqu|cuộc gọi (thoại |video )?nhỡ""", RegexOption.IGNORE_CASE)
    private val answerLabels = setOf("answer", "answer on iphone", "nghe máy")

    fun isIncomingCall(
        categoryId: Int,
        title: String,
        message: String,
        positiveActionLabel: String?
    ): Boolean {
        if (categoryId == AncsConstants.CATEGORY_INCOMING_CALL) return true
        if (categoryId == AncsConstants.CATEGORY_MISSED_CALL) return false
        val text = "$title $message"
        if (missed.containsMatchIn(text) || !ringing.containsMatchIn(text)) return false
        return positiveActionLabel?.trim()?.lowercase() in answerLabels
    }
}
