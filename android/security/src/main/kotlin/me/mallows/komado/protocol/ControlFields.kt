package me.mallows.komado.protocol

import android.util.JsonReader
import android.util.JsonToken
import java.io.StringReader

internal object ControlFields {
    fun decode(data: ByteArray, type: String?, count: IntRange, limit: Int): List<String>? {
        if (data.size !in 1..limit) return null
        return try {
            JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                reader.isLenient = false
                reader.beginArray()
                val fields = ArrayList<String>(count.last)
                while (reader.hasNext()) {
                    if (fields.size == count.last || reader.peek() != JsonToken.STRING) return null
                    fields.add(reader.nextString())
                }
                if (fields.size !in count || fields[0] != "1" || type != null && fields[1] != type) return null
                reader.endArray()
                fields.takeIf { reader.peek() == JsonToken.END_DOCUMENT }
            }
        } catch (_: Exception) { null }
    }

    fun sequence(value: String): Long? = integer(value, 1..PointerClickCodec.MAX_SEQUENCE)

    fun integer(value: String, range: LongRange): Long? {
        if (value.length > 16) return null
        return value.toLongOrNull()?.takeIf { it in range && it.toString() == value }
    }
}
