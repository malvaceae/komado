package me.mallows.komado.protocol

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ControlResponseTest {
    @Test fun textResults() {
        val fixture = readFixture("keyboard-text-result.json")
        for (sample in fixture.getAsJsonArray("valid")) {
            val result = ControlResponse.decode(sample.asString.encodeToByteArray()) as KeyboardTextResult
            assertEquals(sample.asString, TestHost.reply(result).decodeToString())
        }
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
        assertNull(ControlResponse.decode(ByteArray(257)))
    }

    @Test fun previewsOnlyEchoSequenceAndCaptureRevision() {
        val fixture = readFixture("keyboard-preview.json")
        for (sample in fixture.getAsJsonArray("valid")) {
            val message = ControlResponse.decode(sample.asString.encodeToByteArray()) as KeyboardPreview
            assertEquals(sample.asString, message.encode().decodeToString())
        }
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
    }

    @Test fun clipboardResponses() {
        val fixture = readFixture("clipboard-messages.json").getAsJsonObject("responses")
        for (sample in fixture.getAsJsonArray("valid")) {
            val response = ControlResponse.decode(sample.asString.encodeToByteArray()) as ClipboardResponse
            assertEquals(JsonParser.parseString(sample.asString), JsonParser.parseString(TestHost.reply(response).decodeToString()))
        }
        for (sample in fixture.getAsJsonArray("invalid")) assertNull(ControlResponse.decode(sample.asString.encodeToByteArray()))
        val oversized = ClipboardResponse(1, ClipboardResult.Text("a".repeat(16_385)))
        assertNull(ControlResponse.decode(TestHost.reply(oversized)))
        assertNull(ControlResponse.decode(ByteArray(65_537)))
    }
}
