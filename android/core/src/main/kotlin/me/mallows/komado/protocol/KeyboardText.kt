package me.mallows.komado.protocol

data class KeyboardText(val sequence: Long, val captureRevision: Long, val text: String, val isLastChunk: Boolean = true)

object KeyboardTextCodec {
    const val MAX_TEXT_BYTES = 512
    class MessageException : Exception("Invalid keyboard message")
    fun decode(data: ByteArray): KeyboardText {
        val fields = MessageFields.decode(data, "keyboard.text", 6..6, 2048) ?: throw MessageException()
        val sequence = MessageFields.sequence(fields[2]) ?: throw MessageException()
        val revision = MessageFields.sequence(fields[3]) ?: throw MessageException()
        if (!validText(fields[4]) || fields[5] != "last" && fields[5] != "more") throw MessageException()
        return KeyboardText(sequence, revision, fields[4], isLastChunk = fields[5] == "last")
    }

    fun encode(message: KeyboardText): ByteArray {
        if (message.sequence !in 1..MAX_CONTROL_SEQUENCE || message.captureRevision !in 1..MAX_CONTROL_SEQUENCE ||
            !validText(message.text)) throw MessageException()
        return MessageFields.encode(listOf(
            "1", "keyboard.text", message.sequence.toString(), message.captureRevision.toString(),
            message.text, if (message.isLastChunk) "last" else "more"
        )).also { if (it.size > 2048) throw MessageException() }
    }

    private fun validText(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return bytes.size in 1..MAX_TEXT_BYTES && String(bytes, Charsets.UTF_8) == value && !hasUnsupportedCharacters(value)
    }

    fun hasUnsupportedCharacters(value: String): Boolean = value.any { it.isISOControl() && it != '\t' && it != '\n' }
}
