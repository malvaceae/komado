package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PointerScrollTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("pointer-scroll.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        for (i in 0 until valid.size()) {
            val scroll = PointerScrollCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(scroll, PointerScrollCodec.decode(PointerScrollCodec.encode(scroll)))
        }
        for (i in 0 until invalid.size()) assertThrows(PointerScrollCodec.MessageException::class.java) {
            PointerScrollCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        assertThrows(PointerScrollCodec.MessageException::class.java) { PointerScrollCodec.decode(ByteArray(1025)) }
    }
}
