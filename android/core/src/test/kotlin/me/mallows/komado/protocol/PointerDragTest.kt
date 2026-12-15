package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PointerDragTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("pointer-drag.json")
        val valid = fixture.getAsJsonArray("valid"); val invalid = fixture.getAsJsonArray("invalid")
        for (i in 0 until valid.size()) {
            val drag = PointerDragCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            assertEquals(drag, PointerDragCodec.decode(PointerDragCodec.encode(drag)))
        }
        for (i in 0 until invalid.size()) assertThrows(PointerDragCodec.MessageException::class.java) {
            PointerDragCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        assertThrows(PointerDragCodec.MessageException::class.java) { PointerDragCodec.decode(ByteArray(1025)) }
    }
}
