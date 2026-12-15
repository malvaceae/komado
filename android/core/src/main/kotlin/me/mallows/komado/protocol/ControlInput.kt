package me.mallows.komado.protocol

sealed interface ControlInput {
    val sequence: Long
    val captureRevision: Long
    fun encode(): ByteArray
}

internal fun ControlInput.message(command: String, vararg values: String): ByteArray {
    require(sequence in 1..MAX_CONTROL_SEQUENCE && captureRevision in 1..MAX_CONTROL_SEQUENCE)
    return MessageFields.encode(listOf("1", command, sequence.toString(), captureRevision.toString(), *values))
}
