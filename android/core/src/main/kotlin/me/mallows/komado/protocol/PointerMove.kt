package me.mallows.komado.protocol

data class PointerMove(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int)

object PointerMoveCodec {
    class MessageException : Exception("Invalid pointer move")
    fun decode(data: ByteArray): PointerMove {
        val fields = MessageFields.decode(data, "pointer.move", 6..6, 1024) ?: throw MessageException()
        val sequence = MessageFields.sequence(fields[2]) ?: throw MessageException()
        val revision = MessageFields.sequence(fields[3]) ?: throw MessageException()
        val x = MessageFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = MessageFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        return PointerMove(sequence, revision, x, y)
    }

    fun encode(move: PointerMove): ByteArray {
        if (move.sequence !in 1..MAX_CONTROL_SEQUENCE || move.captureRevision !in 1..MAX_CONTROL_SEQUENCE ||
            move.x !in 0..1_000_000 || move.y !in 0..1_000_000) throw MessageException()
        return MessageFields.encode(listOf(
            "1", "pointer.move", move.sequence.toString(), move.captureRevision.toString(),
            move.x.toString(), move.y.toString()
        ))
    }
}
