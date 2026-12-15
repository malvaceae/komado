package me.mallows.komado.protocol

data class KeyboardPreview(val sequence: Long, val captureRevision: Long) : ControlResponse {
    fun encode(): ByteArray {
        require(sequence in 1..MAX_CONTROL_SEQUENCE && captureRevision in 1..MAX_CONTROL_SEQUENCE)
        return MessageFields.encode(listOf("1", "keyboard.preview", sequence.toString(), captureRevision.toString()))
    }
}
