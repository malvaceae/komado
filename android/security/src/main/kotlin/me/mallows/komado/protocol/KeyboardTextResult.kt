package me.mallows.komado.protocol

data class KeyboardTextResult(val sequence: Long, val posted: Boolean)

object KeyboardTextResultCodec {
    class MessageException : Exception("Invalid text posting result")

    fun decode(data: ByteArray): KeyboardTextResult {
        val fields = ControlFields.decode(data, "keyboard.text.result", 4..4, 256) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val posted = when (fields[3]) {
            "posted" -> true
            "rejected" -> false
            else -> throw MessageException()
        }
        return KeyboardTextResult(sequence, posted)
    }

    fun encode(result: KeyboardTextResult): ByteArray {
        if (result.sequence !in 1..PointerClickCodec.MAX_SEQUENCE) throw MessageException()
        val status = if (result.posted) "posted" else "rejected"
        return "[\"1\",\"keyboard.text.result\",\"${result.sequence}\",\"$status\"]".toByteArray(Charsets.UTF_8)
    }
}
