package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ClipboardMessageTest {
    @Test fun sharedRequestsAndResponses() {
        val fixture = readFixture("clipboard-messages.json")
        val requests = fixture.getAsJsonObject("requests")
        val responses = fixture.getAsJsonObject("responses")
        val validRequests = requests.getAsJsonArray("valid")
        for (i in 0 until validRequests.size()) {
            val value = ClipboardCodec.decodeRequest(validRequests[i].asString.toByteArray())
            assertEquals(value, ClipboardCodec.decodeRequest(ClipboardCodec.encodeRequest(value)))
        }
        val invalidRequests = requests.getAsJsonArray("invalid")
        for (i in 0 until invalidRequests.size()) assertThrows(ClipboardCodec.MessageException::class.java) {
            ClipboardCodec.decodeRequest(invalidRequests[i].asString.toByteArray())
        }
        val validResponses = responses.getAsJsonArray("valid")
        for (i in 0 until validResponses.size()) {
            val value = ClipboardCodec.decodeResponse(validResponses[i].asString.toByteArray())
            assertEquals(value, ClipboardCodec.decodeResponse(ClipboardCodec.encodeResponse(value)))
        }
        val invalidResponses = responses.getAsJsonArray("invalid")
        for (i in 0 until invalidResponses.size()) assertThrows(ClipboardCodec.MessageException::class.java) {
            ClipboardCodec.decodeResponse(invalidResponses[i].asString.toByteArray())
        }
        ClipboardCodec.encodeRequest(ClipboardRequest(1, 1, ClipboardOperation.Set("a".repeat(16_384))))
        assertThrows(ClipboardCodec.MessageException::class.java) { ClipboardCodec.encodeRequest(ClipboardRequest(1, 1, ClipboardOperation.Set("a".repeat(16_385)))) }
        assertThrows(ClipboardCodec.MessageException::class.java) { ClipboardCodec.encodeResponse(ClipboardResponse(1, ClipboardResult.Text("a".repeat(16_385)))) }
        assertThrows(ClipboardCodec.MessageException::class.java) { ClipboardCodec.decodeResponse(ByteArray(65_537)) }
    }
}
