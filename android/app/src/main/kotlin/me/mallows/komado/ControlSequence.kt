package me.mallows.komado

import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.KeyboardTextCodec
import me.mallows.komado.protocol.PointerClickCodec
import java.text.BreakIterator
import java.util.Locale

internal const val MAX_COMMITTED_TEXT_BYTES = 8192

internal class ControlSequence(initial: Long = 0) {
    private var last = initial
    init { require(initial in 0..PointerClickCodec.MAX_SEQUENCE) }

    @Synchronized fun reserve(count: Int): LongRange? {
        if (count <= 0 || count.toLong() > PointerClickCodec.MAX_SEQUENCE - last) return null
        val start = last + 1
        last += count
        return start..last
    }

    fun next(): Long? = reserve(1)?.first
}

internal class CommittedTextMapper(private val sequence: ControlSequence) {
    fun send(text: String, captureRevision: Long?, sendMessage: (KeyboardText) -> Boolean, onFailure: () -> Unit): Boolean {
        val batch = messages(text, captureRevision) ?: return false
        for (message in batch) {
            val delivered = try { sendMessage(message) } catch (_: RuntimeException) { false }
            if (!delivered) {
                onFailure()
                return false
            }
        }
        return true
    }

    fun messages(text: String, captureRevision: Long?): List<KeyboardText>? {
        val revision = captureRevision ?: return null
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val bytes = normalized.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..MAX_COMMITTED_TEXT_BYTES || String(bytes, Charsets.UTF_8) != normalized) return null
        val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(normalized) }
        val chunks = mutableListOf<String>()
        var start = boundaries.first()
        var end = start
        var size = 0
        while (true) {
            val next = boundaries.next()
            if (next == BreakIterator.DONE) break
            val length = normalized.substring(end, next).toByteArray(Charsets.UTF_8).size
            if (length > KeyboardTextCodec.MAX_TEXT_BYTES) return null
            if (size + length > KeyboardTextCodec.MAX_TEXT_BYTES) {
                chunks.add(normalized.substring(start, end))
                start = end
                size = 0
            }
            size += length
            end = next
        }
        if (end > start) chunks.add(normalized.substring(start, end))
        if (chunks.isEmpty() || chunks.any { runCatching { KeyboardTextCodec.encode(KeyboardText(1, revision, it)) }.isFailure }) return null
        val numbers = sequence.reserve(chunks.size) ?: return null
        return chunks.mapIndexed { index, chunk -> KeyboardText(numbers.first + index, revision, chunk) }
    }
}
