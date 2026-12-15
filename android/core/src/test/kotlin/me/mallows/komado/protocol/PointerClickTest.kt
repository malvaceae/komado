package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerClickTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("pointer-click.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val click = PointerClickCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(click, PointerClickCodec.decode(PointerClickCodec.encode(click)))
        }
        for (i in 0 until invalid.size()) {
            assertThrows(PointerClickCodec.MessageException::class.java) {
                PointerClickCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
            }
        }
        assertThrows(PointerClickCodec.MessageException::class.java) { PointerClickCodec.decode(ByteArray(1025)) }
        assertThrows(PointerClickCodec.MessageException::class.java) {
            PointerClickCodec.encode(PointerClick(1, 1, -1, 0, PointerClick.Button.LEFT))
        }
    }
}
