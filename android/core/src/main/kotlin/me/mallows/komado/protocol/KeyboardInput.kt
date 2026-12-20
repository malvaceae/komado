package me.mallows.komado.protocol

enum class SpecialKey {
    BACKSPACE, DELETE, ENTER, KEYPADENTER, TAB, ESCAPE, LEFT, RIGHT, UP, DOWN, HOME, END, PAGEUP, PAGEDOWN, COMMA, PERIOD, SLASH,
    SPACE, MINUS, EQUAL, LEFTBRACKET, RIGHTBRACKET, BACKSLASH, SEMICOLON, APOSTROPHE, GRAVE,
    A, B, C, D, E, F, G, H, I, J, K, L, M, N, O, P, Q, R, S, T, U, V, W, X, Y, Z,
    DIGIT0, DIGIT1, DIGIT2, DIGIT3, DIGIT4, DIGIT5, DIGIT6, DIGIT7, DIGIT8, DIGIT9,
    F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12
}

// 修飾キーのビットは両端でCommand、Option、Control、Shiftの順に割り当てる。
data class KeyboardKey(override val sequence: Long, override val captureRevision: Long,
                       val key: SpecialKey, val modifiers: Int) : ControlInput {
    override fun encode(): ByteArray {
        require(modifiers in 0..15)
        return message("keyboard.key", key.name.lowercase(), modifiers.toString())
    }
}

data class KeyboardText(override val sequence: Long, override val captureRevision: Long,
                        val text: String, val isLastChunk: Boolean = true, val composition: Long? = null,
                        val focus: Long? = null) : ControlInput {
    override fun encode(): ByteArray {
        require(text.length in 1..MAX_TEXT_BYTES && !hasUnsupportedCharacters(text))
        val bytes = text.encodeToByteArray()
        require(bytes.size <= MAX_TEXT_BYTES && bytes.decodeToString() == text)
        val part = if (isLastChunk) "last" else "more"
        require(composition == null || composition in 1 until sequence)
        require(focus == null || focus in 1 until (composition ?: sequence))
        return message("keyboard.text", text, part, (composition ?: 0).toString(), (focus ?: 0).toString())
    }

    companion object {
        const val MAX_TEXT_BYTES = 512
        fun hasUnsupportedCharacters(value: String): Boolean = value.any { it.isISOControl() && it != '\t' && it != '\n' }
    }
}

data class KeyboardPreview(override val sequence: Long, override val captureRevision: Long,
                           val composition: Long = sequence, val focus: Long? = null) : ControlInput, ControlResponse {
    override fun encode(): ByteArray {
        require(composition in 1..sequence)
        require(focus == null || focus in 1 until composition)
        return message("keyboard.preview", composition.toString(), (focus ?: 0).toString())
    }
}
