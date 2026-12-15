package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

data class PointerDrag(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int, val phase: Phase) {
    enum class Phase { BEGIN, MOVE, END }
}

object PointerDragCodec {
    class MessageException : Exception("Invalid drag message")
    fun decode(data: ByteArray): PointerDrag {
        val fields = ControlFields.decode(data, "pointer.drag", 7..7, 1024) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        val x = ControlFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = ControlFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val phase = PointerDrag.Phase.entries.firstOrNull { it.name.lowercase() == fields[6] } ?: throw MessageException()
        return PointerDrag(sequence, revision, x, y, phase)
    }

    fun encode(drag: PointerDrag): ByteArray {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("pointer.drag").value(drag.sequence.toString()).value(drag.captureRevision.toString())
                .value(drag.x.toString()).value(drag.y.toString()).value(drag.phase.name.lowercase()).endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8).also { if (decode(it) != drag) throw MessageException() }
    }
}
