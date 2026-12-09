package com.wearos.ancsbridge.phone

import android.content.Context
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal data class MapSms(val handle: String, val name: String?, val number: String, val type: String, val date: String?)

internal data class MessageRef(val peer: ClassicPeer, val folder: String, val sms: MapSms)
internal enum class SmsSendResult { ACCEPTED_BY_PHONE, REJECTED, NOT_SENT, UNCONFIRMED }

internal class MapSmsClient(private val context: Context, private val peer: ClassicPeer) {
    suspend fun inbox(): List<MessageRef> = connect { parseSmsListing(it.listInbox()).map { sms -> MessageRef(peer, "inbox", sms) } }

    suspend fun read(message: MessageRef): String {
        if (message.peer != peer || message.folder != "inbox") throw ClassicPeerChanged()
        return connect { parseSmsBody(it.getMessage(message.sms.handle), message.sms.type) }
    }

    suspend fun reply(message: MessageRef, text: String): SmsSendResult {
        if (message.peer != peer || message.folder != "inbox") return SmsSendResult.NOT_SENT
        val putStarted = AtomicBoolean()
        return try {
            val payload = buildSmsReply(message.sms, text)
            connect { it.pushSms(payload) { putStarted.set(true) } }
            SmsSendResult.ACCEPTED_BY_PHONE
        } catch (error: CancellationException) {
            if (error !is TimeoutCancellationException) throw error
            if (putStarted.get()) SmsSendResult.UNCONFIRMED else SmsSendResult.NOT_SENT
        } catch (error: ObexSession.Rejected) {
            SmsSendResult.REJECTED
        } catch (_: Exception) {
            if (putStarted.get()) SmsSendResult.UNCONFIRMED else SmsSendResult.NOT_SENT
        }
    }

    private suspend fun <T> connect(operation: (MapObex) -> T): T =
        ClassicObexTransport.exchange(context, peer, MAP_MAS) { socket, checkPeer ->
            val obex = MapObex(socket.inputStream, socket.outputStream, checkPeer)
            obex.connect()
            obex.setPath("telecom")
            obex.setPath("msg")
            operation(obex)
        }

}

internal fun parseSmsBody(bytes: ByteArray, expectedType: String): String {
    val lines = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence().toList()
    if (lines.firstOrNull() != "BEGIN:BMSG" || lines.none { it == "TYPE:$expectedType" }) throw IOException("Unexpected SMS body")
    val first = lines.indexOf("BEGIN:MSG")
    val last = lines.lastIndexOf("END:MSG")
    if (first < 0 || last <= first) throw IOException("Missing SMS body")
    return lines.subList(first + 1, last).joinToString("\n") { line ->
        if (line.startsWith('/') && line.trimStart('/').startsWith("END:MSG", true)) line.drop(1) else line
    }.take(2000)
}

internal fun parseSmsListing(xml: ByteArray): List<MapSms> {
    if (xml.size > 128 * 1024) throw IOException("MAP listing too large")
    val document = try { xml.decodeToString(throwOnInvalidSequence = true) } catch (error: IllegalArgumentException) {
        throw IOException("Invalid MAP listing encoding", error)
    }
    if (document.isBlank()) return emptyList()
    if (document.contains("<!DOCTYPE", ignoreCase = true) || document.contains("<!ENTITY", ignoreCase = true)) {
        throw IOException("Invalid MAP listing")
    }
    val messages = mutableListOf<MapSms>()
    val handles = mutableSetOf<String>()
    val handler = object : DefaultHandler() {
        private var depth = 0
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity")

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            depth++
            if (depth == 1 && qName != "MAP-msg-listing") throw SAXException("Invalid MAP listing root")
            if (depth != 2 || qName != "msg" || messages.size >= 24) return
            val type = attributes.getValue("type") ?: return
            if (type != "SMS_GSM" && type != "SMS_CDMA") return
            val handle = attributes.getValue("handle")?.takeIf { it.matches(Regex("[0-9a-fA-F]{1,32}")) } ?: return
            val number = attributes.getValue("sender_addressing")?.filterNot { it in " -()." } ?: return
            if (!number.matches(Regex("\\+?[0-9]{7,15}")) || !handles.add(handle.lowercase())) return
            messages.add(MapSms(handle, attributes.getValue("sender_name"), number, type, attributes.getValue("datetime")))
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) { depth-- }
    }
    try {
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(document)), handler)
    } catch (error: SAXException) {
        throw IOException("Invalid MAP listing", error)
    }
    return messages
}

internal fun buildSmsReply(message: MapSms, text: String): ByteArray {
    require(message.type in setOf("SMS_GSM", "SMS_CDMA") && message.number.matches(Regex("\\+?[0-9]{7,15}")))
    require(text.isNotBlank() && text.length <= 1000 && '\u0000' !in text)
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n').split('\n').joinToString("\r\n") { line ->
        if (line.trimStart('/').startsWith("END:MSG", ignoreCase = true)) "/$line" else line
    }
    val content = "BEGIN:MSG\r\n$normalized\r\nEND:MSG\r\n"
    val length = content.toByteArray(Charsets.UTF_8).size
    return ("BEGIN:BMSG\r\nVERSION:1.0\r\nSTATUS:READ\r\nTYPE:${message.type}\r\nFOLDER:telecom/msg/outbox\r\n" +
        "BEGIN:BENV\r\nBEGIN:VCARD\r\nVERSION:2.1\r\nN:\r\nTEL:${message.number}\r\nEND:VCARD\r\n" +
        "BEGIN:BBODY\r\nCHARSET:UTF-8\r\nLENGTH:$length\r\n$content" +
        "END:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n").toByteArray(Charsets.UTF_8)
}
