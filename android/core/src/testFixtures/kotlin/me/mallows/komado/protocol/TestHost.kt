package me.mallows.komado.protocol

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken

object TestHost {
    inline fun <reified T : ControlInput> read(data: ByteArray): T = input(data) as T

    fun input(data: ByteArray): ControlInput {
        val fields = JsonReader(data.decodeToString(throwOnInvalidSequence = true).reader()).use { reader ->
            reader.strictness = Strictness.STRICT
            val array = JsonParser.parseReader(reader).asJsonArray
            require(reader.peek() == JsonToken.END_DOCUMENT && array.all { it.asJsonPrimitive.isString })
            array
        }
        require(fields[0].asString == "1")
        val sequence = fields[2].asLong
        val revision = fields[3].asLong
        fun clipboard(operation: ClipboardOperation) = ClipboardRequest(sequence, revision, operation)
        return when (fields[1].asString) {
            "keyboard.key" -> KeyboardKey(sequence, revision, SpecialKey.valueOf(fields[4].asString.uppercase()), fields[5].asInt)
            "keyboard.text" -> KeyboardText(sequence, revision, fields[4].asString, fields[5].asString == "last",
                fields[6].asLong.takeIf { it != 0L }, fields[7].asLong.takeIf { it != 0L })
            "keyboard.preview" -> KeyboardPreview(sequence, revision, fields[4].asLong, fields[5].asLong.takeIf { it != 0L })
            "pointer.click" -> PointerClick(sequence, revision, fields[4].asInt, fields[5].asInt,
                PointerClick.Button.valueOf(fields[6].asString.uppercase()), if (fields.size() >= 8) fields[7].asInt else 1,
                if (fields.size() == 9) fields[8].asInt else 0)
            "pointer.drag" -> PointerDrag(sequence, revision, fields[4].asInt, fields[5].asInt,
                PointerDrag.Phase.valueOf(fields[6].asString.uppercase()), if (fields.size() == 8) fields[7].asInt else 0)
            "pointer.move" -> PointerMove(sequence, revision, fields[4].asInt, fields[5].asInt)
            "pointer.scroll" -> PointerScroll(sequence, revision, fields[4].asInt, fields[5].asInt, fields[6].asInt, fields[7].asInt)
            "clipboard.get" -> clipboard(ClipboardOperation.Get)
            "clipboard.prepare" -> clipboard(ClipboardOperation.Prepare)
            "clipboard.set" -> clipboard(ClipboardOperation.Set(fields[4].asString))
            "clipboard.auto.start" -> clipboard(ClipboardOperation.AutoStart)
            "clipboard.auto.poll" -> clipboard(ClipboardOperation.AutoPoll)
            "clipboard.auto.prepare" -> clipboard(ClipboardOperation.AutoPrepare)
            "clipboard.auto.set" -> clipboard(ClipboardOperation.AutoSet(fields[4].asString))
            else -> error("Unexpected control message")
        }
    }

    fun reply(result: KeyboardTextResult) = frame("keyboard.text.result", result.sequence,
        if (result.posted) "posted" else "rejected")

    fun reply(response: ClipboardResponse): ByteArray {
        val status = when (response.result) {
            ClipboardResult.Ok -> "ok"
            ClipboardResult.Ready -> "ready"
            ClipboardResult.Started -> "started"
            ClipboardResult.Unchanged -> "unchanged"
            ClipboardResult.Unavailable -> "unavailable"
            ClipboardResult.Busy -> "busy"
            ClipboardResult.Changed -> "changed"
            ClipboardResult.Concealed -> "concealed"
            is ClipboardResult.Text -> "text"
        }
        return frame("clipboard.result", response.sequence, status, (response.result as? ClipboardResult.Text)?.value)
    }

    private fun frame(command: String, sequence: Long, status: String, text: String? = null): ByteArray =
        JsonArray().apply {
            add("1")
            add(command)
            add(sequence.toString())
            add(status)
            if (text != null) add(text)
        }.toString().encodeToByteArray()
}
