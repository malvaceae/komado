package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

data class PointerMove(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int)

object PointerMoveCodec {
    class MessageException : Exception("Invalid pointer move")
    fun decode(data: ByteArray): PointerMove {
        val fields = ControlFields.decode(data, "pointer.move", 6..6, 1024) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        val x = ControlFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = ControlFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        return PointerMove(sequence, revision, x, y)
    }

    fun encode(move: PointerMove): ByteArray {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("pointer.move").value(move.sequence.toString()).value(move.captureRevision.toString())
                .value(move.x.toString()).value(move.y.toString()).endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8).also { if (decode(it) != move) throw MessageException() }
    }
}
