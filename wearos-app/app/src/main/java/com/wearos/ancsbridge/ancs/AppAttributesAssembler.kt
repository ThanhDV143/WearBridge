package com.wearos.ancsbridge.ancs

/** A single Get App Attributes response for DisplayName. Fragments can split at any byte. */
internal class AppAttributesAssembler(appIdentifier: String) {
    private val header = ControlPointWriter.buildGetAppAttributes(appIdentifier)
    private val response = ByteArray(header.size + 2 + MAX_NAME_BYTES)
    private var size = 0

    fun accept(fragment: ByteArray): String? {
        if (fragment.size > response.size - size) return null
        fragment.copyInto(response, size)
        size += fragment.size
        for (index in 0 until minOf(size, header.size)) {
            if (response[index] != header[index]) {
                size = 0
                return null
            }
        }
        val start = header.size + 2
        if (size < start) return null
        val length = (response[header.size].toInt() and 0xff) or ((response[header.size + 1].toInt() and 0xff) shl 8)
        if (length > MAX_NAME_BYTES || size != start + length) return null
        return response.decodeToString(start, start + length).filterNot(Char::isISOControl).trim()
    }

    companion object {
        private const val MAX_NAME_BYTES = 512
        fun validIdentifier(value: String) = value.length in 1..255 &&
            value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' }
    }
}
