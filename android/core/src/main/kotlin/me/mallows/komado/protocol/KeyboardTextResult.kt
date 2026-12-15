package me.mallows.komado.protocol

data class KeyboardTextResult(val sequence: Long, val posted: Boolean) : ControlResponse

object KeyboardTextResultCodec {
    class MessageException : Exception("Invalid text posting result")

    fun encode(result: KeyboardTextResult): ByteArray {
        if (result.sequence !in 1..MAX_CONTROL_SEQUENCE) throw MessageException()
        val status = if (result.posted) "posted" else "rejected"
        return MessageFields.encode(listOf("1", "keyboard.text.result", result.sequence.toString(), status))
    }
}
