package me.mallows.komado.protocol

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureReadyTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("capture-ready.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (sample in valid) {
            val ready = ControlResponse.decode(sample.asString.encodeToByteArray()) as CaptureReady
            assertTrue(ready.revision > 0)
        }
        for (sample in invalid) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }
}
