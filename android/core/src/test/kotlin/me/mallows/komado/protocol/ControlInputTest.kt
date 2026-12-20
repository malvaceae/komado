package me.mallows.komado.protocol

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlInputTest {
    @Test fun clicks() = checkMessages<PointerClick>(readFixture("pointer-click.json"))
    @Test fun drags() = checkMessages<PointerDrag>(readFixture("pointer-drag.json"))
    @Test fun moves() = checkMessages<PointerMove>(readFixture("pointer-move.json"))
    @Test fun scrolls() = checkMessages<PointerScroll>(readFixture("pointer-scroll.json"))
    @Test fun keys() = checkMessages<KeyboardKey>(readFixture("keyboard-key.json"))
    @Test fun text() = checkMessages<KeyboardText>(readFixture("keyboard-text.json"))
    @Test fun previews() = checkMessages<KeyboardPreview>(readFixture("keyboard-preview.json"))
    @Test fun clipboard() = checkMessages<ClipboardRequest>(readFixture("clipboard-messages.json").getAsJsonObject("requests"))

    private inline fun <reified T : ControlInput> checkMessages(fixture: JsonObject) {
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (sample in valid) {
            val message = TestHost.read<T>(sample.asString.encodeToByteArray())
            assertEquals(JsonParser.parseString(sample.asString), JsonParser.parseString(message.encode().decodeToString()))
        }
        for (sample in invalid) {
            val encoded = runCatching { TestHost.read<T>(sample.asString.encodeToByteArray()).encode() }.getOrNull()
            if (encoded != null) assertNotEquals(JsonParser.parseString(sample.asString), JsonParser.parseString(encoded.decodeToString()))
        }
    }

    @Test fun sequenceAndRevisionMustBePositiveSafeIntegers() {
        for (invalid in listOf(-1, 0, MAX_CONTROL_SEQUENCE + 1)) {
            reject(KeyboardPreview(invalid, 1))
            reject(KeyboardKey(1, invalid, SpecialKey.TAB, 0))
            reject(PointerMove(invalid, 1, 0, 0))
            reject(ClipboardRequest(1, invalid, ClipboardOperation.Get))
        }
    }

    @Test fun aCompositionStartsWithAPreviewBeforeTheCommit() {
        for (id in listOf(-1L, 0L, 3L, Long.MAX_VALUE)) {
            reject(KeyboardPreview(2, 1, id))
            reject(KeyboardText(2, 1, "日", composition = id))
        }
        reject(KeyboardText(2, 1, "日", composition = 2))
    }

    @Test fun focusPrecedesBothCompositionAndDirectInput() {
        for (id in listOf(-1L, 0L, 2L, 3L, Long.MAX_VALUE)) {
            reject(KeyboardPreview(4, 1, composition = 2, focus = id))
            reject(KeyboardText(4, 1, "日", composition = 2, focus = id))
            reject(KeyboardText(2, 1, "a", focus = id))
        }
    }

    @Test fun pointerLimits() {
        reject(PointerClick(1, 1, -1, 0, PointerClick.Button.LEFT))
        reject(PointerClick(1, 1, 50, 0, PointerClick.Button.RIGHT, 2))
        reject(PointerClick(1, 1, 50, 0, PointerClick.Button.LEFT, 3))
        reject(PointerClick(1, 1, 50, 0, PointerClick.Button.LEFT, modifiers = 16))
        reject(PointerClick(1, 1, 50, 0, PointerClick.Button.LEFT, modifiers = -1))
        reject(PointerDrag(1, 1, 50, 0, PointerDrag.Phase.BEGIN, modifiers = 16))
        reject(PointerDrag(1, 1, 50, 1_000_001, PointerDrag.Phase.MOVE))
        reject(PointerMove(1, 1, 1_000_001, 0))
        reject(PointerScroll(1, 1, 0, 0, 121, 0))
        reject(PointerScroll(1, 1, 0, 0, 0, -121))
        reject(PointerScroll(1, 1, 0, 0, 0, 0))
    }

    @Test fun allKeysAndModifiers() {
        for (key in SpecialKey.entries) {
            val input = KeyboardKey(1, 2, key, 15)
            assertEquals(input, TestHost.read<KeyboardKey>(input.encode()))
        }
        reject(KeyboardKey(1, 1, SpecialKey.TAB, 16))
        reject(KeyboardKey(1, 1, SpecialKey.TAB, -1))
    }

    @Test fun textLimitsAndControlCharacters() {
        KeyboardText(1, 1, "あ".repeat(170) + "ab").encode()
        reject(KeyboardText(1, 1, "あ".repeat(171)))
        reject(KeyboardText(1, 1, "\r"))
        ClipboardRequest(1, 1, ClipboardOperation.Set("a".repeat(16_384))).encode()
        for (value in listOf("", "\uD800", "a\u0000", "a".repeat(16_385))) {
            reject(KeyboardText(1, 1, value))
            reject(ClipboardRequest(1, 1, ClipboardOperation.Set(value)))
            reject(ClipboardRequest(1, 1, ClipboardOperation.AutoSet(value)))
        }
    }

    private fun reject(input: ControlInput) {
        assertThrows(IllegalArgumentException::class.java) { input.encode() }
    }
}
