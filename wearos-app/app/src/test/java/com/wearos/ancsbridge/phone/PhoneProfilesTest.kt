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
              <msg handle="004" type="SMS_GSM" sender_addressing="1234"/>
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
    fun `read SMS preserves Unicode, lines and escaped markers`() {
        val sms = MapSms("1", "An", "+84123456", "SMS_GSM", null)
        assertEquals("Đã nhận 🙂\nEND:MSG", parseSmsBody(buildSmsReply(sms, "Đã nhận 🙂\nEND:MSG"), "SMS_GSM"))
    }

    @Test
    fun `PBAP parses folded unicode and never chooses an ambiguous number`() {
        val sample = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Nguyễn\r\n  An\r\nTEL;TYPE=CELL:0912 345 678\r\n" +
            "TEL;TYPE=WORK:+84 28 1234 5678\r\nEND:VCARD\r\n"
        val first = parsePhonebook(sample.toByteArray()).single()
        assertEquals("Nguyễn An", first.name)
        assertEquals("Nguyễn An", lookupContact(listOf(first), "+84912345678", "VN"))
        assertNull(lookupContact(listOf(first), "345678", "VN"))
        assertNull(lookupContact(listOf(first, first.copy(name = "Other")), "+84912345678", "VN"))
        val quoted = "BEGIN:VCARD\nVERSION:2.1\nFN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:Lan =C3=\n =B4\nTEL:0912345678\nEND:VCARD\n"
        assertEquals("Lan ô", parsePhonebook(quoted.toByteArray()).single().name)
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

    @Test(expected = IOException::class)
    fun `targeted OBEX connect requires the assigned connection ID`() {
        val connect = packet(0xa0, byteArrayOf(0x10, 0, 0, 255.toByte()))
        MapObex(ByteArrayInputStream(connect), ByteArrayOutputStream()).connect()
    }

    @Test
    fun `switching the selected peer before a PUT writes no message bytes`() {
        val connect = packet(0xa0, byteArrayOf(0x10, 0, 0, 255.toByte(), 0xcb.toByte(), 0, 0, 0, 7))
        val sent = ByteArrayOutputStream()
        var peerCurrent = true
        val map = MapObex(ByteArrayInputStream(connect), sent) { if (!peerCurrent) throw ClassicPeerChanged() }
        map.connect()
        val size = sent.size()
        peerCurrent = false
        assertThrows(ClassicPeerChanged::class.java) { map.pushSms("sample".toByteArray()) { fail("PUT must not start") } }
        assertEquals(size, sent.size())
    }

    @Test
    fun `lost response after a PUT never retransmits the message`() {
        val connect = packet(0xa0, byteArrayOf(0x10, 0, 0, 255.toByte(), 0xcb.toByte(), 0, 0, 0, 7))
        val map = MapObex(ByteArrayInputStream(connect), ByteArrayOutputStream())
        map.connect()
        var writes = 0
        assertThrows(IOException::class.java) { map.pushSms("sample".toByteArray()) { writes++ } }
        assertEquals(1, writes)
    }

    @Test(expected = IOException::class)
    fun `malformed OBEX success headers cannot confirm an SMS`() {
        val connect = packet(0xa0, byteArrayOf(0x10, 0, 0, 255.toByte(), 0xcb.toByte(), 0, 0, 0, 7))
        val malformed = packet(0xa0, byteArrayOf(0x01, 0, 5, 0))
        val map = MapObex(ByteArrayInputStream(connect + malformed), ByteArrayOutputStream())
        map.connect()
        map.pushSms("sample".toByteArray())
    }

    private fun packet(opcode: Int, payload: ByteArray = byteArrayOf()) =
        ByteBuffer.allocate(payload.size + 3).put(opcode.toByte()).putShort((payload.size + 3).toShort()).put(payload).array()
}
