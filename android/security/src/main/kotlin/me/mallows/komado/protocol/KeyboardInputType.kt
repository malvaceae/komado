package me.mallows.komado.protocol

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

enum class KeyboardInputType(private val value: String) {
    UNKNOWN("unknown"), TEXT("text"), SECURE("secure");

    companion object {
        fun decode(data: ByteArray): KeyboardInputType? {
            if (data.size !in 1..128) return null
            return try {
                JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                    reader.beginArray()
                    if (reader.peek() != JsonToken.STRING || reader.nextString() != "1" ||
                        reader.peek() != JsonToken.STRING || reader.nextString() != "keyboard.inputType" ||
                        reader.peek() != JsonToken.STRING) return null
                    val value = reader.nextString()
                    if (reader.hasNext()) return null
                    reader.endArray()
                    if (reader.peek() == JsonToken.END_DOCUMENT) entries.firstOrNull { it.value == value } else null
                }
            } catch (_: Exception) { null }
        }
    }
}
