package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.model.AncsEvent

internal class AttributeRequest(
    val event: AncsEvent,
    val debugResponse: ByteArray?,
    val debugAppResponse: ByteArray?,
    val receivedAt: Long
)

/** The in-flight entry stays addressable until its response is consumed or superseded. */
internal class AttributeQueue(private val capacity: Int) {
    private val pending = LinkedHashMap<Long, AttributeRequest>()
    private var inFlight: AttributeRequest? = null
    private var callsInARow = 0

    /** Returns true if a request was dropped to enforce capacity. */
    fun offer(request: AttributeRequest): Boolean {
        val uid = request.event.notificationUid
        if (uid in pending || pending.size < capacity) {
            pending[uid] = request
            return false
        }
        val evictable = pending.values.filter { it !== inFlight && !it.event.isIncomingCall }
        val victim = evictable.firstOrNull { it.event.isModified }
            ?: evictable.firstOrNull().takeIf { request.event.isIncomingCall }
        if (victim != null) {
            pending.remove(victim.event.notificationUid)
            pending[uid] = request
        }
        return true
    }

    fun next(): AttributeRequest? {
        val call = pending.values.firstOrNull { it.event.isIncomingCall }
        val regular = pending.values.firstOrNull { !it.event.isIncomingCall }
        val next = if (callsInARow >= 4 && regular != null) regular else call ?: regular
        callsInARow = if (next?.event?.isIncomingCall == true) (callsInARow + 1).coerceAtMost(4) else 0
        return next.also { inFlight = it }
    }

    fun contains(request: AttributeRequest) = pending[request.event.notificationUid] === request

    fun remove(uid: Long) = pending.remove(uid)

    fun finish(request: AttributeRequest) {
        if (contains(request)) remove(request.event.notificationUid)
        if (inFlight === request) inFlight = null
    }

    fun clear() {
        pending.clear()
        inFlight = null
        callsInARow = 0
    }
}
