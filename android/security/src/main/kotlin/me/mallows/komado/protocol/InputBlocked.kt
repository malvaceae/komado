package me.mallows.komado.protocol

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

enum class InputBlocked(private val command: String) {
    POINTER_CLICK("pointer.click.blocked"),
    KEYBOARD_KEY("keyboard.key.blocked");

    companion object {
        fun decode(data: ByteArray): InputBlocked? {
            if (data.size !in 1..128) return null
            return try {
                JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                    reader.beginArray()
                    if (reader.peek() != JsonToken.STRING || reader.nextString() != "1" ||
                        reader.peek() != JsonToken.STRING) return null
                    val command = reader.nextString()
                    if (reader.hasNext()) return null
                    reader.endArray()
                    if (reader.peek() == JsonToken.END_DOCUMENT) entries.firstOrNull { it.command == command } else null
                }
            } catch (_: Exception) { null }
        }
    }
}
