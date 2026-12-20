package me.mallows.komado.protocol

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter

const val MAX_CONTROL_SEQUENCE = 9_007_199_254_740_991L

internal object MessageFields {
    fun encode(fields: List<String>): ByteArray {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray()
            fields.forEach(writer::value)
            writer.endArray()
        }
        return output.toString().encodeToByteArray()
    }

    fun decode(data: ByteArray, type: String?, count: IntRange, limit: Int): List<String>? {
        if (data.size !in 1..limit) return null
        return try {
            JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                reader.strictness = Strictness.STRICT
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

    // 版の異なる相手のメッセージは形式が違っても、先頭の版だけは読めるようにする。
    fun version(data: ByteArray, limit: Int): String? {
        if (data.size !in 1..limit) return null
        return try {
            JsonReader(StringReader(data.decodeToString(throwOnInvalidSequence = true))).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginArray()
                if (reader.hasNext() && reader.peek() == JsonToken.STRING) reader.nextString() else null
            }
        } catch (_: Exception) { null }
    }

    fun sequence(value: String): Long? = integer(value, 1..MAX_CONTROL_SEQUENCE)

    fun integer(value: String, range: LongRange): Long? {
        if (value.length > 16) return null
        return value.toLongOrNull()?.takeIf { it in range && it.toString() == value }
    }
}
