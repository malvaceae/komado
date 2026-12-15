package me.mallows.komado.protocol

import org.junit.Test
import java.io.EOFException
import java.io.File
import java.io.SequenceInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SignalFrameTest {
    private fun decodeHex(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun sharedFramesDecodeAtEverySplit() {
        val vectors = File(System.getProperty("komado.fixtures"), "signal-framing.txt")
            .readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(vectors.isNotEmpty())
        for (row in vectors) {
            val (frameHex, payloadHex) = row.split(" ")
            val frame = decodeHex(frameHex)
            val payload = decodeHex(payloadHex)
            assertContentEquals(frame, SignalFrame.encode(payload))
            for (split in 0..frame.size) {
                val input = SequenceInputStream(frame.inputStream(0, split), frame.inputStream(split, frame.size - split))
                assertContentEquals(payload, SignalFrame.read(input))
                assertEquals(-1, input.read())
            }
        }
    }

    @Test fun multipleFramesAndLengthBoundaries() {
        val first = byteArrayOf(1, 2)
        val second = ByteArray(SignalFrame.MAXIMUM_PAYLOAD) { 9 }
        val framed = SignalFrame.encode(first) + SignalFrame.encode(second)
        val input = framed.inputStream()
        assertContentEquals(first, SignalFrame.read(input, input.read()))
        assertContentEquals(second, SignalFrame.read(input))
        assertEquals(-1, input.read())
        assertFailsWith<SignalFrame.FrameException> { SignalFrame.encode(byteArrayOf()) }
        assertFailsWith<SignalFrame.FrameException> { SignalFrame.encode(ByteArray(SignalFrame.MAXIMUM_PAYLOAD + 1)) }
    }

    @Test fun invalidLengthsAndTruncationAtEveryByteAreRejected() {
        for (header in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(0, 0, 0x40, 1), ByteArray(4) { -1 })) {
            assertFailsWith<SignalFrame.FrameException> { SignalFrame.read(header.inputStream()) }
        }
        val frame = SignalFrame.encode(byteArrayOf(42, 43, 44))
        for (end in frame.indices) {
            assertFailsWith<EOFException> { SignalFrame.read(frame.inputStream(0, end)) }
        }
    }
}
