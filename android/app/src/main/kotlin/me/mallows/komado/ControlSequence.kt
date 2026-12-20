package me.mallows.komado

import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.MAX_CONTROL_SEQUENCE
import java.text.BreakIterator
import java.util.Locale

internal const val MAX_COMMITTED_TEXT_BYTES = 1024 * 1024

internal class ControlSequence(initial: Long = 0) {
    private var last = initial
    init { require(initial in 0..MAX_CONTROL_SEQUENCE) }

    @Synchronized fun reserve(count: Int): LongRange? {
        if (count <= 0 || count.toLong() > MAX_CONTROL_SEQUENCE - last) return null
        val start = last + 1
        last += count
        return start..last
    }

    fun next(): Long? = reserve(1)?.first
}

internal class CommittedTextMapper(private val sequence: ControlSequence) {
    fun messages(text: String, captureRevision: Long?, composition: Long? = null, focus: Long? = null): List<KeyboardText>? {
        val revision = captureRevision?.takeIf { it in 1..MAX_CONTROL_SEQUENCE } ?: return null
        if (text.length !in 1..MAX_COMMITTED_TEXT_BYTES) return null
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val bytes = normalized.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..MAX_COMMITTED_TEXT_BYTES || String(bytes, Charsets.UTF_8) != normalized ||
            KeyboardText.hasUnsupportedCharacters(normalized)) return null
        val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(normalized) }
        val chunks = mutableListOf<String>()
        var start = boundaries.first()
        var end = start
        var size = 0
        while (true) {
            val next = boundaries.next()
            if (next == BreakIterator.DONE) break
            val length = utf8Length(normalized, end, next)
            if (length > KeyboardText.MAX_TEXT_BYTES) return null
            if (size + length > KeyboardText.MAX_TEXT_BYTES) {
                chunks.add(normalized.substring(start, end))
                start = end
                size = 0
            }
            size += length
            end = next
        }
        if (end > start) chunks.add(normalized.substring(start, end))
        if (chunks.isEmpty()) return null
        val numbers = sequence.reserve(chunks.size) ?: return null
        return chunks.mapIndexed { index, chunk ->
            KeyboardText(numbers.first + index, revision, chunk, composition = composition, focus = focus)
        }
    }

    private fun utf8Length(text: String, start: Int, end: Int): Int {
        var length = 0
        var offset = start
        while (offset < end) {
            val codePoint = text.codePointAt(offset)
            length += when {
                codePoint <= 0x7f -> 1
                codePoint <= 0x7ff -> 2
                codePoint <= 0xffff -> 3
                else -> 4
            }
            offset += Character.charCount(codePoint)
        }
        return length
    }
}
