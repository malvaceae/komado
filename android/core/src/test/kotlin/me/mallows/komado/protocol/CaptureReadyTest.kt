package me.mallows.komado.protocol

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureReadyTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("capture-ready.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) assertTrue(CaptureReadyCodec.decode(valid[i].asString.toByteArray()) > 0)
        for (i in 0 until invalid.size()) assertThrows(CaptureReadyCodec.MessageException::class.java) {
            CaptureReadyCodec.decode(invalid[i].asString.toByteArray())
        }
    }
}
