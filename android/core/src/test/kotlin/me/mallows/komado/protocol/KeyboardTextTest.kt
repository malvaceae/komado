package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardTextTest {
    @Test fun sharedMessagesAndLimits() {
        val fixture = readFixture("keyboard-text.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val message = KeyboardTextCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(message, KeyboardTextCodec.decode(KeyboardTextCodec.encode(message)))
        }
        for (i in 0 until invalid.size()) assertThrows(KeyboardTextCodec.MessageException::class.java) {
            KeyboardTextCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        KeyboardTextCodec.encode(KeyboardText(1, 1, "あ".repeat(170)))
        assertThrows(KeyboardTextCodec.MessageException::class.java) { KeyboardTextCodec.encode(KeyboardText(1, 1, "あ".repeat(171))) }
        assertThrows(KeyboardTextCodec.MessageException::class.java) { KeyboardTextCodec.decode(ByteArray(2049)) }
    }

    @Test fun sharedPostingResults() {
        val fixture = readFixture("keyboard-text-result.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val result = KeyboardTextResultCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(result, KeyboardTextResultCodec.decode(KeyboardTextResultCodec.encode(result)))
        }
        for (i in 0 until invalid.size()) assertThrows(KeyboardTextResultCodec.MessageException::class.java) {
            KeyboardTextResultCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        assertThrows(KeyboardTextResultCodec.MessageException::class.java) { KeyboardTextResultCodec.encode(KeyboardTextResult(0, posted = true)) }
        assertThrows(KeyboardTextResultCodec.MessageException::class.java) { KeyboardTextResultCodec.decode(ByteArray(257)) }
    }
}
