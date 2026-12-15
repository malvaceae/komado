package me.mallows.komado.protocol

data class KeyboardPreview(val sequence: Long, val captureRevision: Long) {
    fun encode(): ByteArray {
        require(sequence in 1..MAX_CONTROL_SEQUENCE && captureRevision in 1..MAX_CONTROL_SEQUENCE)
        return MessageFields.encode(listOf("1", "keyboard.preview", sequence.toString(), captureRevision.toString()))
    }

    companion object {
        fun decode(data: ByteArray): KeyboardPreview? {
            val fields = MessageFields.decode(data, "keyboard.preview", 4..4, 256) ?: return null
            val sequence = MessageFields.sequence(fields[2]) ?: return null
            val revision = MessageFields.sequence(fields[3]) ?: return null
            return KeyboardPreview(sequence, revision)
        }
    }
}
