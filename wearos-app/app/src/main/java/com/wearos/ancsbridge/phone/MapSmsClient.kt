package com.wearos.ancsbridge.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import java.io.IOException
import java.io.StringReader
import java.util.UUID
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class MapSms(val handle: String, val name: String?, val number: String, val type: String, val date: String?)

@SuppressLint("MissingPermission")
internal class MapSmsClient(private val device: BluetoothDevice) {
    suspend fun inbox(): List<MapSms> = connect { parseSmsListing(it.listInbox()) }

    suspend fun reply(message: MapSms, text: String) = connect { it.pushSms(buildSmsReply(message, text)) }

    private suspend fun <T> connect(operation: (MapObex) -> T): T = withTimeout(15_000L) {
        suspendCancellableCoroutine { continuation ->
            val socket = device.createRfcommSocketToServiceRecord(MAS_UUID)
            continuation.invokeOnCancellation { runCatching { socket.close() } }
            Dispatchers.IO.dispatch(continuation.context, Runnable {
                try {
                    val result = socket.use {
                        it.connect()
                        val obex = MapObex(it.inputStream, it.outputStream)
                        obex.connect()
                        obex.setPath("telecom")
                        obex.setPath("msg")
                        operation(obex)
                    }
                    continuation.resume(result)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            })
        }
    }

    private companion object {
        val MAS_UUID: UUID = UUID.fromString("00001132-0000-1000-8000-00805f9b34fb")
    }
}

internal fun parseSmsListing(xml: ByteArray): List<MapSms> {
    val document = xml.toString(Charsets.UTF_8)
    if (document.isBlank()) return emptyList()
    if (document.contains("<!DOCTYPE", ignoreCase = true) || document.contains("<!ENTITY", ignoreCase = true)) {
        throw IOException("Invalid MAP listing")
    }
    val messages = mutableListOf<MapSms>()
    val handler = object : DefaultHandler() {
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity")

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            if (qName != "msg" || messages.size >= 24) return
            val type = attributes.getValue("type") ?: return
            if (type != "SMS_GSM" && type != "SMS_CDMA") return
            val handle = attributes.getValue("handle")?.takeIf { it.matches(Regex("[0-9a-fA-F]{1,32}")) } ?: return
            val number = attributes.getValue("sender_addressing")?.filterNot { it in " -()." } ?: return
            if (!number.matches(Regex("\\+?[0-9]{3,20}"))) return
            messages.add(MapSms(handle, attributes.getValue("sender_name"), number, type, attributes.getValue("datetime")))
        }
    }
    SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(document)), handler)
    return messages
}

internal fun buildSmsReply(message: MapSms, text: String): ByteArray {
    require(message.type in setOf("SMS_GSM", "SMS_CDMA") && message.number.matches(Regex("\\+?[0-9]{3,20}")))
    require(text.isNotBlank() && text.length <= 1000)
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
