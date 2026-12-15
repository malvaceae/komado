package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

data class PointerScroll(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int,
                         val horizontal: Int, val vertical: Int)

object PointerScrollCodec {
    class MessageException : Exception("Invalid scroll message")

    fun decode(data: ByteArray): PointerScroll {
        val fields = ControlFields.decode(data, "pointer.scroll", 8..8, 1024) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        val x = ControlFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = ControlFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val horizontal = ControlFields.integer(fields[6], -120L..120L)?.toInt() ?: throw MessageException()
        val vertical = ControlFields.integer(fields[7], -120L..120L)?.toInt() ?: throw MessageException()
        if (horizontal == 0 && vertical == 0) throw MessageException()
        return PointerScroll(sequence, revision, x, y, horizontal, vertical)
    }

    fun encode(scroll: PointerScroll): ByteArray {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("pointer.scroll").value(scroll.sequence.toString()).value(scroll.captureRevision.toString())
                .value(scroll.x.toString()).value(scroll.y.toString()).value(scroll.horizontal.toString()).value(scroll.vertical.toString()).endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8).also { if (decode(it) != scroll) throw MessageException() }
    }
}
