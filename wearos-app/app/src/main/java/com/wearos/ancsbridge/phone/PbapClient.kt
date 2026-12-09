package com.wearos.ancsbridge.phone

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

/** Reads only a small, consented sample from the selected peer. The probe does not save contacts. */
internal class PbapClient(private val context: Context, private val peer: ClassicPeer) {
    suspend fun sample(): List<PbapContact> = ClassicObexTransport.exchange(context, peer, PSE_UUID) { socket, checkPeer ->
        val session = ObexSession(socket.inputStream, socket.outputStream, checkPeer)
        session.connect(TARGET)
        // MaxListCount=24, PropertySelector=FN/N/TEL, Format=vCard 3.0.
        parsePhonebook(session.get("telecom/pb.vcf", "x-bt/phonebook",
            byteArrayOf(4, 2, 0, 24, 6, 8, 0, 0, 0, 0, 0, 0, 0, 0x86.toByte(), 7, 1, 1)))
    }

    companion object {
        val PSE_UUID: UUID = UUID.fromString("0000112f-0000-1000-8000-00805f9b34fb")
        private val TARGET = byteArrayOf(0x79, 0x61, 0x35, 0xf0.toByte(), 0xf0.toByte(), 0xc5.toByte(), 0x11, 0xd8.toByte(),
            0x09, 0x66, 0x08, 0x00, 0x20, 0x0c, 0x9a.toByte(), 0x66)
    }
}

internal data class PbapContact(val name: String, val numbers: Set<String>)

internal fun parsePhonebook(bytes: ByteArray): List<PbapContact> {
    if (bytes.size > 128 * 1024) throw IOException("PBAP sample too large")
    val lines = mutableListOf<String>()
    for (line in bytes.decodeToString().lineSequence()) {
        val previous = lines.lastOrNull()
        if (previous != null && previous.endsWith('=') && previous.contains("QUOTED-PRINTABLE", ignoreCase = true)) {
            lines[lines.lastIndex] = previous.dropLast(1) + line.trimStart()
        } else if (previous != null && (line.startsWith(' ') || line.startsWith('\t'))) {
            lines[lines.lastIndex] = previous + line.drop(1)
        } else lines.add(line)
    }
    val contacts = mutableListOf<PbapContact>()
    var inCard = false
    var name = ""
    var structuredName = ""
    val numbers = mutableSetOf<String>()
    for (line in lines) {
        val separator = line.indexOf(':')
        if (separator < 0) continue
        val key = line.substring(0, separator)
        val raw = line.substring(separator + 1)
        when (key.substringBefore(';').substringAfterLast('.').uppercase()) {
            "BEGIN" -> if (raw.equals("VCARD", true)) {
                inCard = true
                name = ""
                structuredName = ""
                numbers.clear()
            }
            "END" -> if (inCard && raw.equals("VCARD", true)) {
                val label = name.ifBlank { structuredName }
                if (label.isNotBlank() && numbers.isNotEmpty()) contacts.add(PbapContact(label, numbers.toSet()))
                if (contacts.size == 24) return contacts
                inCard = false
            }
            "FN" -> if (inCard) name = vcardText(key, raw)
            "N" -> if (inCard) structuredName = vcardText(key, raw).replace(';', ' ').trim()
            "TEL" -> if (inCard) {
                canonicalContactNumber(raw.removePrefix("tel:"), "")?.let(numbers::add)
            }
        }
    }
    return contacts
}

internal fun lookupContact(contacts: List<PbapContact>, number: String, region: String): String? {
    val expected = canonicalContactNumber(number, region) ?: return null
    return contacts.singleOrNull { contact -> contact.numbers.any { canonicalContactNumber(it, region) == expected } }?.name
}

private fun canonicalContactNumber(value: String, region: String): String? {
    val clean = value.filterNot { it in " -.()" }
    if (!clean.matches(Regex("\\+?[0-9]{7,15}"))) return null
    return if (region == "VN" && clean.length == 10 && clean.startsWith('0')) "+84" + clean.drop(1) else clean
}

private fun vcardText(key: String, value: String): String {
    val decoded = if (key.contains("ENCODING=QUOTED-PRINTABLE", true)) {
        val output = ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val byte = if (value[index] == '=' && index + 2 < value.length) value.substring(index + 1, index + 3).toIntOrNull(16) else null
            if (byte != null) {
                output.write(byte)
                index += 3
            } else {
                output.write(value[index].code)
                index++
            }
        }
        output.toString(if (key.contains("CHARSET=ISO-8859-1", true)) "ISO-8859-1" else "UTF-8")
    } else value
    return decoded.replace("\\n", " ", true).replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")
        .filterNot(Char::isISOControl).trim().take(256)
}
