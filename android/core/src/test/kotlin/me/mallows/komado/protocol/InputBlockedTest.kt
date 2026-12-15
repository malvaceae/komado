package me.mallows.komado.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputBlockedTest {
    @Test fun sharedMessages() {
        val fixture = readFixture("input-blocked.json")
        val valid = fixture.getAsJsonArray("valid")
        val invalid = fixture.getAsJsonArray("invalid")
        assertEquals(InputBlocked.entries.toList(), (0 until valid.size()).map {
            InputBlocked.decode(valid[it].asString.toByteArray())
        })
        assertTrue(invalid.size() > 0)
        for (i in 0 until invalid.size()) assertNull(InputBlocked.decode(invalid[i].asString.toByteArray()))
    }
}
