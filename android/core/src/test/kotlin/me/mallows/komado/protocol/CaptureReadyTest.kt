package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureReadyTest {
    @Test fun keyboardFields() {
        val fixture = readFixture("keyboard-field.json")
        val fields = fixture.getAsJsonArray("valid").map { ControlResponse.decode(it.asString.encodeToByteArray()) }
        assertEquals(listOf(KeyboardField.TEXT, KeyboardField.PASSWORD), fields)
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }

    @Test fun keyboardFocus() {
        val fixture = readFixture("keyboard-focus.json")
        val replies = fixture.getAsJsonArray("valid").map { ControlResponse.decode(it.asString.encodeToByteArray()) }
        assertEquals(listOf(KeyboardFocus(1, KeyboardField.TEXT), KeyboardFocus(7, KeyboardField.PASSWORD),
            KeyboardFocus(MAX_CONTROL_SEQUENCE, null)), replies)
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }

    @Test fun dragAcknowledgements() {
        val fixture = readFixture("pointer-drag-ack.json")
        val replies = fixture.getAsJsonArray("valid").map { ControlResponse.decode(it.asString.encodeToByteArray()) }
        assertEquals(listOf(PointerDragAck(2), PointerDragAck(9_007_199_254_740_991)), replies)
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }

    @Test fun pointerLayouts() {
        val fixture = readFixture("pointer-layout.json")
        val layouts = fixture.getAsJsonArray("valid").map { ControlResponse.decode(it.asString.encodeToByteArray()) }
        assertEquals(listOf(PointerLayout(2, 1820, 1120), PointerLayout(9_007_199_254_740_991, 65_535, 1)), layouts)
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }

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
