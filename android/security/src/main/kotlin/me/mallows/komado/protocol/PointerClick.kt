package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

// 座標は収録画像の左上を原点とし、縦横の長さをそれぞれ100万として表す。
data class PointerClick(val sequence: Long, val captureRevision: Long, val x: Int, val y: Int, val button: Button, val count: Int = 1) {
    enum class Button(val wireValue: String) { LEFT("left"), RIGHT("right"), MIDDLE("middle") }
}

object PointerClickCodec {
    const val MAX_SEQUENCE = 9_007_199_254_740_991L
    class MessageException : Exception("Invalid pointer message")

    fun decode(data: ByteArray): PointerClick {
        val fields = ControlFields.decode(data, "pointer.click", 7..8, 1024) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        val x = ControlFields.integer(fields[4], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val y = ControlFields.integer(fields[5], 0L..1_000_000L)?.toInt() ?: throw MessageException()
        val button = PointerClick.Button.entries.firstOrNull { it.wireValue == fields[6] } ?: throw MessageException()
        if (fields.size == 8 && (fields[7] != "2" || button != PointerClick.Button.LEFT)) throw MessageException()
        return PointerClick(sequence, revision, x, y, button, if (fields.size == 8) 2 else 1)
    }

    fun encode(click: PointerClick): ByteArray {
        if (click.sequence !in 1..MAX_SEQUENCE || click.captureRevision !in 1..MAX_SEQUENCE ||
            click.x !in 0..1_000_000 || click.y !in 0..1_000_000 ||
            !(click.count == 1 || (click.count == 2 && click.button == PointerClick.Button.LEFT))) throw MessageException()
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("pointer.click").value(click.sequence.toString()).value(click.captureRevision.toString())
                .value(click.x.toString()).value(click.y.toString()).value(click.button.wireValue)
            if (click.count == 2) writer.value("2")
            writer.endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8)
    }
}
