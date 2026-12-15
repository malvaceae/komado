package me.mallows.komado.protocol

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

object SignalFrame {
    const val MAXIMUM_PAYLOAD = 16_384

    class FrameException(message: String) : IOException(message)

    fun encode(payload: ByteArray): ByteArray {
        if (payload.size !in 1..MAXIMUM_PAYLOAD) throw FrameException("Invalid frame length")
        val size = payload.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()) + payload
    }

    fun read(input: InputStream, first: Int = input.read()): ByteArray {
        if (first == -1) throw EOFException("Signaling connection closed")
        val source = DataInputStream(input)
        var length = first
        repeat(3) { length = (length shl 8) or source.readUnsignedByte() }
        if (length !in 1..MAXIMUM_PAYLOAD) throw FrameException("Invalid frame length")
        return ByteArray(length).also { source.readFully(it) }
    }
}
