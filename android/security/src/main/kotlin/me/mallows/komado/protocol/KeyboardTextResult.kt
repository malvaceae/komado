package me.mallows.komado.protocol

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

data class KeyboardTextResult(val sequence: Long, val posted: Boolean)

object KeyboardTextResultCodec {
    class MessageException : Exception("Invalid text posting result")

    fun decode(data: ByteArray): KeyboardTextResult {
        if (data.size !in 1..256) throw MessageException()
        try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
            JsonReader(StringReader(text)).use { reader ->
                reader.isLenient = false
                reader.beginArray()
                if (reader.peek() != JsonToken.STRING || reader.nextString() != "1" ||
                    reader.peek() != JsonToken.STRING || reader.nextString() != "keyboard.text.result" ||
                    reader.peek() != JsonToken.STRING) throw MessageException()
                val raw = reader.nextString()
                if (raw.isEmpty() || raw.length > 16 || raw.startsWith('0') || raw.any { it !in '0'..'9' }) throw MessageException()
                val sequence = raw.toLongOrNull()?.takeIf { it in 1..PointerClickCodec.MAX_SEQUENCE } ?: throw MessageException()
                if (reader.peek() != JsonToken.STRING) throw MessageException()
                val posted = when (reader.nextString()) {
                    "posted" -> true
                    "rejected" -> false
                    else -> throw MessageException()
                }
                if (reader.hasNext()) throw MessageException()
                reader.endArray()
                if (reader.peek() != JsonToken.END_DOCUMENT) throw MessageException()
                return KeyboardTextResult(sequence, posted)
            }
        } catch (_: Exception) { throw MessageException() }
    }

    fun encode(result: KeyboardTextResult): ByteArray {
        if (result.sequence !in 1..PointerClickCodec.MAX_SEQUENCE) throw MessageException()
        val status = if (result.posted) "posted" else "rejected"
        return "[\"1\",\"keyboard.text.result\",\"${result.sequence}\",\"$status\"]".toByteArray(Charsets.UTF_8)
    }
}
