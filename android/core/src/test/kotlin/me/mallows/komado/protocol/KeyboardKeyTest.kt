package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardKeyTest {
    @Test fun sharedMessagesAndLimits() {
        val fixture = readFixture("keyboard-key.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val message = KeyboardKeyCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(message, KeyboardKeyCodec.decode(KeyboardKeyCodec.encode(message)))
        }
        for (i in 0 until invalid.size()) assertThrows(KeyboardKeyCodec.MessageException::class.java) {
            KeyboardKeyCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        for (key in SpecialKey.entries) {
            val message = KeyboardKey(1, 2, key, 15)
            assertEquals(message, KeyboardKeyCodec.decode(KeyboardKeyCodec.encode(message)))
        }
        assertThrows(KeyboardKeyCodec.MessageException::class.java) { KeyboardKeyCodec.encode(KeyboardKey(1, 1, SpecialKey.TAB, 16)) }
        assertThrows(KeyboardKeyCodec.MessageException::class.java) { KeyboardKeyCodec.decode(ByteArray(1025)) }
    }
}
