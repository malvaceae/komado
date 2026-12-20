package me.mallows.komado.protocol

import com.google.gson.JsonParser
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue

class SignalMessageTest {
    @Test fun sharedValidAndInvalidMessages() {
        val fixture = readFixture("signal-messages.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val input = valid[i].asString
            val message = SignalMessageCodec.decode(input.toByteArray(Charsets.UTF_8))
            val encoded = SignalMessageCodec.encode(message).toString(Charsets.UTF_8)
            assertEquals(JsonParser.parseString(input), JsonParser.parseString(encoded))
        }
        for (i in 0 until invalid.size()) {
            assertThrows("Invalid fixture $i", SignalMessageCodec.MessageException::class.java) {
                SignalMessageCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
            }
        }
        val unsupported = fixture.getAsJsonArray("unsupported")
        assertTrue(unsupported.size() > 0)
        for (i in 0 until unsupported.size()) {
            assertThrows("Unsupported fixture $i", SignalMessageCodec.UnsupportedMessageException::class.java) {
                SignalMessageCodec.decode(unsupported[i].asString.toByteArray(Charsets.UTF_8))
            }
        }
    }

    @Test fun rejectsInvalidValuesAtEncodingAndMalformedBytes() {
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.Challenge(ByteArray(31))) }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.Proof(byteArrayOf())) }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.decode(byteArrayOf(-1)) }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.decode(ByteArray(16_385) { 32 }) }
    }

    @Test fun displayListBoundariesAndDuplicateIds() {
        val values = (1..64).map { DisplayInfo(it.toLong(), 1920, 1080, "\"".repeat(96)) }
        val message = SignalMessage.Displays(values)
        assertEquals(message, SignalMessageCodec.decode(SignalMessageCodec.encode(message)))
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Displays(values + DisplayInfo(65, 1, 1, "画面")))
        }
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Displays(listOf(values[0], values[0])))
        }
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Displays(listOf(DisplayInfo(1, 65_536, 1, "画面"))))
        }
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Displays(listOf(DisplayInfo(1, 1, 1, ""))))
        }
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Displays(listOf(DisplayInfo(1, 1, 1, "あ".repeat(33)))))
        }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.StartDisplay(0)) }
    }

    @Test fun windowPageBoundariesAndLabels() {
        val windows = (1..32).map { WindowInfo(it.toLong(), 800, 600, "ア".repeat(32), "ウインドウ", it % 2 == 0, 123) }
        val page = SignalMessage.Windows(32, windows)
        assertEquals(page, SignalMessageCodec.decode(SignalMessageCodec.encode(page)))
        assertEquals(SignalMessage.Windows(0, emptyList()), SignalMessageCodec.decode(SignalMessageCodec.encode(SignalMessage.Windows(0, emptyList()))))
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.Windows(1, emptyList())) }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.Windows(0, windows + windows[0])) }
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.Windows(0, listOf(windows[0], windows[0]))) }
        assertThrows(SignalMessageCodec.MessageException::class.java) {
            SignalMessageCodec.encode(SignalMessage.Windows(0, listOf(WindowInfo(1, 1, 1, "a", "あ".repeat(33), true, 123))))
        }
        assertEquals(SignalMessage.ListWindows(65_535), SignalMessageCodec.decode(SignalMessageCodec.encode(SignalMessage.ListWindows(65_535))))
        assertThrows(SignalMessageCodec.MessageException::class.java) { SignalMessageCodec.encode(SignalMessage.ListWindows(65_536)) }
    }
}
