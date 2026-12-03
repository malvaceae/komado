package me.mallows.komado.protocol

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

object PointerClickBlocked {
    fun matches(data: ByteArray): Boolean {
        if (data.size !in 1..128) return false
        return try {
            JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                reader.beginArray()
                if (reader.peek() != JsonToken.STRING || reader.nextString() != "1" ||
                    reader.peek() != JsonToken.STRING || reader.nextString() != "pointer.click.blocked" || reader.hasNext()) return false
                reader.endArray()
                reader.peek() == JsonToken.END_DOCUMENT
            }
        } catch (_: Exception) { false }
    }
}
