package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PointerMoveTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("pointer-move.json")
        val valid = fixture.getAsJsonArray("valid"); val invalid = fixture.getAsJsonArray("invalid")
        for (i in 0 until valid.size()) {
            val move = PointerMoveCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(move, PointerMoveCodec.decode(PointerMoveCodec.encode(move)))
        }
        for (i in 0 until invalid.size()) assertThrows(PointerMoveCodec.MessageException::class.java) {
            PointerMoveCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        assertThrows(PointerMoveCodec.MessageException::class.java) { PointerMoveCodec.decode(ByteArray(1025)) }
    }
}
