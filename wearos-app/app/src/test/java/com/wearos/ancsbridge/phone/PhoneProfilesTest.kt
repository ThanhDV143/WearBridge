package com.wearos.ancsbridge.phone

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PhoneProfilesTest {
    @Test
    fun `only the selected HFP account matches`() {
        val address = "11:22:AA:BB:CC:DD"
        val hfp = "com.android.bluetooth.hfpclient.connserv.HfpClientConnectionService"
        assertTrue(matchesHfpAccount(hfp, address.lowercase(), address))
        assertFalse(matchesHfpAccount(hfp, "11:22:AA:BB:CC:EE", address))
        assertFalse(matchesHfpAccount("com.android.phone.TelephonyConnectionService", address, address))
        assertFalse(matchesHfpAccount("com.wearos.ancsbridge.ancs.AncsConnectionService", address, address))
    }

    @Test
    fun `MAP listing accepts only a replyable SMS with a phone number`() {
        val listing = """
            <MAP-msg-listing version="1.0">
              <msg handle="001" type="SMS_GSM" sender_name="An &amp; Lan" sender_addressing="+84 (123) 456"/>
              <msg handle="002" type="IM" sender_addressing="+84123456"/>
              <msg handle="003" type="SMS_GSM" sender_addressing="someone@example.com"/>
            </MAP-msg-listing>
        """.trimIndent()
        val result = parseSmsListing(listing.toByteArray()).single()
        assertEquals("001", result.handle)
        assertEquals("An & Lan", result.name)
        assertEquals("+84123456", result.number)
    }

    @Test(expected = IOException::class)
    fun `MAP inbox rejects document type declarations`() {
        parseSmsListing("<!DOCTYPE messages SYSTEM 'external'><MAP-msg-listing/>".toByteArray())
    }

    @Test
    fun `MAP reply uses the selected number and UTF-8 byte length`() {
        val sms = MapSms("1", "An", "+84123456", "SMS_GSM", null)
        val message = buildSmsReply(sms, "Đã nhận\nEND:MSG").toString(Charsets.UTF_8)
        val content = "BEGIN:MSG\r\nĐã nhận\r\n/END:MSG\r\nEND:MSG\r\n"
        assertTrue(message.contains("TEL:+84123456\r\n"))
        assertTrue(message.contains("LENGTH:${content.toByteArray().size}\r\n$content"))
    }

    @Test
    fun `OBEX receives a split inbox and writes a split SMS with the assigned connection ID`() {
        val incoming = packet(0xa0, byteArrayOf(0x10, 0, 0, 255.toByte(), 0xcb.toByte(), 0, 0, 0, 7)) +
            packet(0xa0) + packet(0xa0) +
            packet(0x90, packet(0x48, "part".toByteArray())) +
            packet(0xa0, packet(0x49, " two".toByteArray())) +
            packet(0x90) + packet(0xa0)
        val sent = ByteArrayOutputStream()
        val client = MapObex(ByteArrayInputStream(incoming), sent)
        client.connect()
        client.setPath("telecom")
        client.setPath("msg")
        assertEquals("part two", String(client.listInbox()))
        client.pushSms(ByteArray(300) { 'x'.code.toByte() })
        val bytes = ByteBuffer.wrap(sent.toByteArray())
        val opcodes = mutableListOf<Int>()
        while (bytes.hasRemaining()) {
            val offset = bytes.position()
            val opcode = bytes.get().toInt() and 0xff
            val length = bytes.short.toInt() and 0xffff
            opcodes.add(opcode)
            if (opcode in listOf(0x83, 0x02, 0x82)) {
                assertEquals(0xcb, bytes.get().toInt() and 0xff)
                assertEquals(7, bytes.int)
            }
            assertTrue(length <= 255)
            bytes.position(offset + length)
        }
        assertEquals(listOf(0x80, 0x85, 0x85, 0x83, 0x83, 0x02, 0x82), opcodes)
    }

    private fun packet(opcode: Int, payload: ByteArray = byteArrayOf()) =
        ByteBuffer.allocate(payload.size + 3).put(opcode.toByte()).putShort((payload.size + 3).toShort()).put(payload).array()
}
