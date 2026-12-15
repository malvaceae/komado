package me.mallows.komado.protocol

data class PointerScroll(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int,
                         val horizontal: Int, val vertical: Int)

object PointerScrollCodec {
    class MessageException : Exception("Invalid scroll message")

    fun decode(data: ByteArray): PointerScroll {
        val fields = MessageFields.decode(data, "pointer.scroll", 8..8, 1024) ?: throw MessageException()
        val sequence = MessageFields.sequence(fields[2]) ?: throw MessageException()
        val revision = MessageFields.sequence(fields[3]) ?: throw MessageException()
        val x = MessageFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = MessageFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val horizontal = MessageFields.integer(fields[6], -120L..120L)?.toInt() ?: throw MessageException()
        val vertical = MessageFields.integer(fields[7], -120L..120L)?.toInt() ?: throw MessageException()
        if (horizontal == 0 && vertical == 0) throw MessageException()
        return PointerScroll(sequence, revision, x, y, horizontal, vertical)
    }

    fun encode(scroll: PointerScroll): ByteArray {
        if (scroll.sequence !in 1..MAX_CONTROL_SEQUENCE || scroll.captureRevision !in 1..MAX_CONTROL_SEQUENCE ||
            scroll.x !in 0..1_000_000 || scroll.y !in 0..1_000_000 ||
            scroll.horizontal !in -120..120 || scroll.vertical !in -120..120 ||
            scroll.horizontal == 0 && scroll.vertical == 0) throw MessageException()
        return MessageFields.encode(listOf(
            "1", "pointer.scroll", scroll.sequence.toString(), scroll.captureRevision.toString(),
            scroll.x.toString(), scroll.y.toString(), scroll.horizontal.toString(), scroll.vertical.toString()
        ))
    }
}
