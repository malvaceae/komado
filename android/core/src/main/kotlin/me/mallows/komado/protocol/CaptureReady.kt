package me.mallows.komado.protocol

object CaptureReadyCodec {
    class MessageException : Exception("Invalid capture message")

    fun decode(data: ByteArray): Long {
        val fields = MessageFields.decode(data, "capture.ready", 3..3, 256) ?: throw MessageException()
        return MessageFields.sequence(fields[2]) ?: throw MessageException()
    }
}
