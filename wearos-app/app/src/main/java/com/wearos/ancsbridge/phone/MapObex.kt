package com.wearos.ancsbridge.phone

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer

internal class MapObex(input: InputStream, output: OutputStream, checkPeer: () -> Unit = {}) {
    private val session = ObexSession(input, output, checkPeer)

    fun connect() = session.connect(MAP_TARGET)
    fun setPath(folder: String) = session.setPath(folder)
    fun listInbox(): ByteArray = session.get("inbox", "x-bt/MAP-msg-listing", byteArrayOf(1, 2, 0, 24, 3, 1, 0x1c))
    fun getMessage(handle: String): ByteArray = session.get(handle, "x-bt/message", byteArrayOf(0x0a, 1, 0, 0x14, 1, 1))
    fun pushSms(message: ByteArray, onPut: () -> Unit = {}) = session.put(
        "outbox", "x-bt/message", byteArrayOf(0x0b, 1, 0, 0x0c, 1, 0, 0x14, 1, 1), message, onPut
    )

    private companion object {
        val MAP_TARGET = byteArrayOf(0xbb.toByte(), 0x58, 0x2b, 0x40, 0x42, 0x0c, 0x11, 0xdb.toByte(),
            0xb0.toByte(), 0xde.toByte(), 0x08, 0x00, 0x20, 0x0c, 0x9a.toByte(), 0x66)
    }
}

/** Target-oriented OBEX session shared by MAP and PBAP, on a single secure socket. */
internal class ObexSession(input: InputStream, output: OutputStream, private val checkPeer: () -> Unit) {
    private val input = DataInputStream(input)
    private val output = DataOutputStream(output)
    private var connectionId = byteArrayOf()
    private var peerPacketSize = 255

    fun connect(target: ByteArray) {
        val result = exchange(0x80, byteArrayOf(0x10, 0, 0x20, 0) + header(0x46, target))
        requireSuccess(result)
        if (result.body.size < 4) throw IOException("Invalid OBEX connection response")
        peerPacketSize = uint16(result.body, 2)
        if (peerPacketSize < 255) throw IOException("Invalid OBEX packet size")
        val id = result.headers(4).filter { it.first == 0xcb }.singleOrNull()?.second
            ?: throw IOException("Missing or duplicate OBEX Connection ID")
        connectionId = byteArrayOf(0xcb.toByte()) + id
    }

    fun setPath(folder: String) {
        requireSuccess(exchange(0x85, byteArrayOf(2, 0) + connectionId + name(folder)))
    }

    fun get(name: String, mediaType: String, parameters: ByteArray): ByteArray {
        val request = connectionId + name(name) + type(mediaType) + header(0x4c, parameters)
        val result = ByteArrayOutputStream()
        var response = exchange(0x83, request)
        repeat(128) {
            if (response.code != 0x90) requireSuccess(response)
            for ((id, bytes) in response.headers()) {
                if (id == 0x48 || id == 0x49) {
                    if (result.size() + bytes.size > 128 * 1024) throw IOException("OBEX response too large")
                    result.write(bytes)
                }
            }
            if (response.code == 0xa0) return result.toByteArray()
            response = exchange(0x83, connectionId)
        }
        throw IOException("OBEX GET did not finish")
    }

    fun put(name: String, mediaType: String, parameters: ByteArray, message: ByteArray, onPut: () -> Unit) {
        val metadata = name(name) + type(mediaType) + header(0x4c, parameters)
        var offset = 0
        var requestHeaders = metadata
        do {
            val count = minOf(message.size - offset, peerPacketSize - 6 - connectionId.size - requestHeaders.size)
            if (count <= 0) throw IOException("OBEX peer packet is too small")
            val final = offset + count == message.size
            val packet = connectionId + requestHeaders + header(if (final) 0x49 else 0x48,
                message.copyOfRange(offset, offset + count))
            val response = exchange(if (final) 0x82 else 0x02, packet, onPut)
            if (final) requireSuccess(response) else if (response.code != 0x90) throw Rejected(response.code)
            response.headers()
            offset += count
            requestHeaders = byteArrayOf()
        } while (offset < message.size)
    }

    private fun exchange(opcode: Int, body: ByteArray, onWrite: () -> Unit = {}): Packet {
        checkPeer()
        if (body.size + 3 > peerPacketSize) throw IOException("OBEX request exceeds negotiated packet size")
        onWrite()
        output.writeByte(opcode)
        output.writeShort(body.size + 3)
        output.write(body)
        output.flush()
        val code = input.readUnsignedByte()
        val size = input.readUnsignedShort()
        if (size !in 3..8192) throw IOException("Invalid OBEX packet length")
        return Packet(code, ByteArray(size - 3).also(input::readFully))
    }

    private data class Packet(val code: Int, val body: ByteArray) {
        fun headers(start: Int = 0): List<Pair<Int, ByteArray>> {
            val headers = mutableListOf<Pair<Int, ByteArray>>()
            var offset = start
            while (offset < body.size) {
                val id = body[offset++].toInt() and 0xff
                val size = when (id and 0xc0) {
                    0x80 -> 1
                    0xc0 -> 4
                    else -> {
                        if (offset + 2 > body.size) throw IOException("Incomplete OBEX header")
                        (uint16(body, offset) - 3).also { offset += 2 }
                    }
                }
                if (size < 0 || offset + size > body.size) throw IOException("Invalid OBEX header length")
                headers.add(id to body.copyOfRange(offset, offset + size))
                offset += size
            }
            return headers
        }
    }

    internal class Rejected(val code: Int) : IOException("OBEX request rejected (0x${code.toString(16)})")

    companion object {
        private fun requireSuccess(response: Packet) {
            if (response.code != 0xa0) throw Rejected(response.code)
        }

        private fun uint16(bytes: ByteArray, index: Int) =
            ((bytes[index].toInt() and 0xff) shl 8) or (bytes[index + 1].toInt() and 0xff)

        private fun name(value: String) = header(0x01, (value + '\u0000').toByteArray(Charsets.UTF_16BE))
        private fun type(value: String) = header(0x42, (value + '\u0000').toByteArray(Charsets.US_ASCII))
        private fun header(id: Int, data: ByteArray): ByteArray = ByteBuffer.allocate(data.size + 3)
            .put(id.toByte()).putShort((data.size + 3).toShort()).put(data).array()
    }
}
