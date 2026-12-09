package com.wearos.ancsbridge.ancs

import com.wearos.ancsbridge.model.AncsEvent
import org.junit.Assert.*
import org.junit.Test

class NotificationPipelineTest {
    @Test
    fun `display name assembles at every byte boundary and preserves Vietnamese`() {
        val app = "com.example.chat"
        val name = "Tin nhắn Việt 📱"
        val value = name.encodeToByteArray()
        val packet = ControlPointWriter.buildGetAppAttributes(app) + byteArrayOf(value.size.toByte(), 0) + value
        for (boundary in 1 until packet.size) {
            val assembler = AppAttributesAssembler(app)
            assertNull(assembler.accept(packet.copyOfRange(0, boundary)))
            assertEquals(name, assembler.accept(packet.copyOfRange(boundary, packet.size)))
        }
        assertNull(AppAttributesAssembler("com.example.other").accept(packet))
        assertFalse(AppAttributesAssembler.validIdentifier("com.example\u0000other"))
    }

    @Test
    fun `calls evict ordinary modified requests without evicting the in-flight request`() {
        val queue = AttributeQueue(3)
        val first = request(1)
        val modified = request(2, modified = true)
        val call = request(4, call = true)
        assertFalse(queue.offer(first))
        assertSame(first, queue.next())
        queue.offer(modified)
        queue.offer(request(3))
        assertTrue(queue.offer(call))
        assertFalse(queue.contains(modified))
        assertTrue(queue.contains(first))
        queue.finish(first)
        assertSame(call, queue.next())
    }

    @Test
    fun `queued updates replace older versions and calls cannot starve a message`() {
        val queue = AttributeQueue(8)
        val first = request(1)
        val update = request(1, modified = true)
        queue.offer(first)
        queue.offer(update)
        assertFalse(queue.contains(first))
        for (uid in 2L..6L) queue.offer(request(uid, call = true))
        repeat(4) { queue.finish(queue.next()!!) }
        assertSame(update, queue.next())
        queue.remove(1)
        assertFalse(queue.contains(update))
    }

    private fun request(uid: Long, modified: Boolean = false, call: Boolean = false) = AttributeRequest(
        AncsEvent(if (modified) 1 else 0, 0, if (call) 1 else 4, 1, uid), null, null, 0
    )
}
