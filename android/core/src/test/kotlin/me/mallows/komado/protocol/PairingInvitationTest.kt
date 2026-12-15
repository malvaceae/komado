package me.mallows.komado.protocol

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingInvitationTest {
    @Test fun sharedMessagesAndLimits() {
        val fixture = readFixture("pairing-invitations.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertTrue(valid.size() > 0 && invalid.size() > 0)
        for (i in 0 until valid.size()) {
            val invitation = PairingInvitationCodec.decode(valid[i].asString.toByteArray(Charsets.UTF_8))
            val fields = JsonParser.parseString(valid[i].asString).asJsonArray
            assertEquals(PairingInvitation(fields[2].asString, fields[3].asString, fields[4].asInt,
                fields[5].asString, fields[6].asString), invitation)
        }
        for (i in 0 until invalid.size()) assertThrows(PairingInvitationCodec.MessageException::class.java) {
            PairingInvitationCodec.decode(invalid[i].asString.toByteArray(Charsets.UTF_8))
        }
        assertThrows(PairingInvitationCodec.MessageException::class.java) { PairingInvitationCodec.decode(ByteArray(1025)) }
    }
}
