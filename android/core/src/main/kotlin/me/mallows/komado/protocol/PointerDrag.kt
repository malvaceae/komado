package me.mallows.komado.protocol

data class PointerDrag(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int, val phase: Phase) {
    enum class Phase { BEGIN, MOVE, END }
}

object PointerDragCodec {
    class MessageException : Exception("Invalid drag message")
    fun decode(data: ByteArray): PointerDrag {
        val fields = MessageFields.decode(data, "pointer.drag", 7..7, 1024) ?: throw MessageException()
        val sequence = MessageFields.sequence(fields[2]) ?: throw MessageException()
        val revision = MessageFields.sequence(fields[3]) ?: throw MessageException()
        val x = MessageFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = MessageFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val phase = PointerDrag.Phase.entries.firstOrNull { it.name.lowercase() == fields[6] } ?: throw MessageException()
        return PointerDrag(sequence, revision, x, y, phase)
    }

    fun encode(drag: PointerDrag): ByteArray {
        if (drag.sequence !in 1..MAX_CONTROL_SEQUENCE || drag.captureRevision !in 1..MAX_CONTROL_SEQUENCE ||
            drag.x !in 0..1_000_000 || drag.y !in 0..1_000_000) throw MessageException()
        return MessageFields.encode(listOf(
            "1", "pointer.drag", drag.sequence.toString(), drag.captureRevision.toString(),
            drag.x.toString(), drag.y.toString(), drag.phase.name.lowercase()
        ))
    }
}
