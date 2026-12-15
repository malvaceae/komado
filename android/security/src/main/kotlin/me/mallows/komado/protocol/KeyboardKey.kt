package me.mallows.komado.protocol

import android.util.JsonWriter
import java.io.StringWriter

enum class SpecialKey {
    BACKSPACE, DELETE, ENTER, KEYPADENTER, TAB, ESCAPE, LEFT, RIGHT, UP, DOWN, HOME, END, PAGEUP, PAGEDOWN, COMMA, PERIOD, SLASH,
    SPACE, MINUS, EQUAL, LEFTBRACKET, RIGHTBRACKET, BACKSLASH, SEMICOLON, APOSTROPHE, GRAVE,
    A, B, C, D, E, F, G, H, I, J, K, L, M, N, O, P, Q, R, S, T, U, V, W, X, Y, Z,
    DIGIT0, DIGIT1, DIGIT2, DIGIT3, DIGIT4, DIGIT5, DIGIT6, DIGIT7, DIGIT8, DIGIT9,
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12
}

// 修飾キーのビットは両端でCommand、Option、Control、Shiftの順に割り当てる。
data class KeyboardKey(val sequence: Long, val captureRevision: Long, val key: SpecialKey, val modifiers: Int)

object KeyboardKeyCodec {
    class MessageException : Exception("Invalid special key message")

    fun decode(data: ByteArray): KeyboardKey {
        val fields = ControlFields.decode(data, "keyboard.key", 6..6, 1024) ?: throw MessageException()
        val sequence = ControlFields.sequence(fields[2]) ?: throw MessageException()
        val revision = ControlFields.sequence(fields[3]) ?: throw MessageException()
        val key = SpecialKey.entries.firstOrNull { it.name.lowercase() == fields[4] } ?: throw MessageException()
        val modifiers = ControlFields.integer(fields[5], 0L..15L) ?: throw MessageException()
        return KeyboardKey(sequence, revision, key, modifiers.toInt())
    }

    fun encode(message: KeyboardKey): ByteArray {
        if (message.sequence !in 1..PointerClickCodec.MAX_SEQUENCE || message.captureRevision !in 1..PointerClickCodec.MAX_SEQUENCE ||
            message.modifiers !in 0..15) throw MessageException()
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginArray().value("1").value("keyboard.key").value(message.sequence.toString())
                .value(message.captureRevision.toString()).value(message.key.name.lowercase()).value(message.modifiers.toString()).endArray()
        }
        return output.toString().toByteArray(Charsets.UTF_8).also { if (it.size > 1024) throw MessageException() }
    }
}
