package me.mallows.komado

import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.MAX_CONTROL_SEQUENCE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlSequenceTest {
    @Test fun sharesOrderBetweenClicksAndCommittedText() {
        val sequence = ControlSequence()
        val tap = TapClickMapper(sequence)
        val text = CommittedTextMapper(sequence)
        assertNull(text.messages("", 1))
        assertNull(text.messages("日本語", null))
        assertEquals(1L, tap.click(5.0, 5.0, 10, 10, 10, 10, 0, 1)?.sequence)
        assertEquals(listOf(KeyboardText(2, 1, "日本語")), text.messages("日本語", 1))
        assertEquals(3L, tap.click(5.0, 5.0, 10, 10, 10, 10, 0, 1)?.sequence)
    }

    @Test fun splitsLongTextAtCharacterBoundariesAndKeepsSequenceOrder() {
        val sequence = ControlSequence()
        val mapper = CommittedTextMapper(sequence)
        val text = "あ".repeat(170) + "👩‍👩‍👧‍👦" + "e\u0301".repeat(200) + "日本語"
        val messages = requireNotNull(mapper.messages(text, 7))
        assertEquals(text, messages.joinToString("") { it.text })
        assertEquals((1L..messages.size.toLong()).toList(), messages.map { it.sequence })
        assertEquals(listOf(7L), messages.map { it.captureRevision }.distinct())
        assertEquals(1, messages.count { it.text.contains("👩‍👩‍👧‍👦") })
        assertTrue(messages.all { it.text.toByteArray(Charsets.UTF_8).size in 1..512 })
        assertEquals(messages.size.toLong() + 1, sequence.next())
    }

    @Test fun everyChunkReferencesTheSameFocusAndComposition() {
        val sequence = ControlSequence()
        val focus = sequence.next()
        val composition = sequence.next()
        val messages = requireNotNull(CommittedTextMapper(sequence).messages("あ".repeat(400), 1, composition, focus))
        assertEquals(3, messages.size)
        assertTrue(messages.all { it.focus == 1L && it.composition == 2L })
    }

    @Test fun rejectsWholeBatchBeforeUsingSequenceNumbers() {
        val sequence = ControlSequence()
        val mapper = CommittedTextMapper(sequence)
        assertNull(mapper.messages("a".repeat(512) + "\u0001", 1))
        assertNull(mapper.messages("a".repeat(MAX_COMMITTED_TEXT_BYTES + 1), 1))
        assertNull(mapper.messages("a" + "\u0301".repeat(300), 1))
        assertNull(mapper.messages("\ud800", 1))
        assertEquals(1L, sequence.next())

        val nearEnd = ControlSequence(MAX_CONTROL_SEQUENCE - 1)
        assertNull(CommittedTextMapper(nearEnd).messages("a".repeat(513), 1))
        assertEquals(MAX_CONTROL_SEQUENCE, nearEnd.next())
    }

    @Test fun acceptsMaximumLengthText() {
        val sequence = ControlSequence()
        val text = "x".repeat(MAX_COMMITTED_TEXT_BYTES)
        val messages = requireNotNull(CommittedTextMapper(sequence).messages(text, 1))
        assertEquals(MAX_COMMITTED_TEXT_BYTES / 512, messages.size)
        assertEquals(text, messages.joinToString("") { it.text })
        assertEquals(messages.size + 1L, sequence.next())
    }

    @Test fun keepsLineBreaksFromWindowsText() {
        val mapper = CommittedTextMapper(ControlSequence())
        val text = "見出し\r\n" + "あ".repeat(200) + "\r\n末尾😀\r"
        val messages = requireNotNull(mapper.messages(text, 1))
        assertEquals("見出し\n" + "あ".repeat(200) + "\n末尾😀\n", messages.joinToString("") { it.text })
        assertTrue(messages.size > 1)
    }

    @Test fun refusesSequenceOverflow() {
        val sequence = ControlSequence(MAX_CONTROL_SEQUENCE - 1)
        assertEquals(MAX_CONTROL_SEQUENCE, sequence.next())
        assertNull(sequence.next())
    }
}
