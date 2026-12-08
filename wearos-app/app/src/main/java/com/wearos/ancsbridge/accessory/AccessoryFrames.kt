package com.wearos.ancsbridge.accessory

import java.io.ByteArrayOutputStream

/** A one-byte start/end marker lets the same frame cross different negotiated ATT sizes. */
internal class AccessoryFrames {
    private var receiving: ByteArrayOutputStream? = null

    fun consume(chunk: ByteArray): ByteArray? {
        require(chunk.size > 1 && chunk[0].toInt() in 0..3)
        val flags = chunk[0].toInt()
        if (flags and 1 != 0) receiving = ByteArrayOutputStream()
        val frame = requireNotNull(receiving)
        require(frame.size() + chunk.size - 1 <= MAX_FRAME)
        frame.write(chunk, 1, chunk.size - 1)
        if (flags and 2 == 0) return null
        receiving = null
        return frame.toByteArray()
    }

    fun reset() { receiving = null }

    companion object {
        const val MAX_FRAME = 8192

        fun split(frame: ByteArray, mtuPayload: Int): List<ByteArray> {
            require(frame.size in 1..MAX_FRAME && mtuPayload > 1)
            val step = mtuPayload - 1
            return frame.indices.step(step).map { offset ->
                val end = minOf(frame.size, offset + step)
                val flags = (if (offset == 0) 1 else 0) or (if (end == frame.size) 2 else 0)
                byteArrayOf(flags.toByte()) + frame.copyOfRange(offset, end)
            }
        }
    }
}
