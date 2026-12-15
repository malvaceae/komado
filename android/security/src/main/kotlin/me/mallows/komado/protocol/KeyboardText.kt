package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

data class KeyboardText(val sequence: Long, val captureRevision: Long, val text: String, val isLastChunk: Boolean = true)

object KeyboardTextCodec {
    const val MAX_TEXT_BYTES = 512
    class MessageException : Exception("Invalid keyboard message")
    fun decode(data: ByteArray): KeyboardText {
        val fields = ControlFields.decode(data, "keyboard.text", 6..6, 2048) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        if (!validText(fields[4]) || fields[5] != "last" && fields[5] != "more") throw MessageException()
        return KeyboardText(sequence, revision, fields[4], isLastChunk = fields[5] == "last")
    }

    fun encode(message: KeyboardText): ByteArray {
        if (message.sequence !in 1..PointerClickCodec.MAX_SEQUENCE || message.captureRevision !in 1..PointerClickCodec.MAX_SEQUENCE ||
            !validText(message.text)) throw MessageException()
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("keyboard.text").value(message.sequence.toString())
                .value(message.captureRevision.toString()).value(message.text).value(if (message.isLastChunk) "last" else "more").endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8).also { if (it.size > 2048) throw MessageException() }
    }

    private fun validText(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return bytes.size in 1..MAX_TEXT_BYTES && String(bytes, Charsets.UTF_8) == value && !hasUnsupportedCharacters(value)
    }

    fun hasUnsupportedCharacters(value: String): Boolean = value.any { it.isISOControl() && it != '\t' && it != '\n' }
}
