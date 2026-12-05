package me.mallows.komado.protocol

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardInputTypeTest {
    @Test fun sharedMessages() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val fixture = JSONObject(assets.open("keyboard-input-type.json").bufferedReader().use { it.readText() })
        val valid = fixture.getJSONArray("valid")
        val invalid = fixture.getJSONArray("invalid")
        assertEquals(KeyboardInputType.entries.toList(), (0 until valid.length()).map {
            KeyboardInputType.decode(valid.getString(it).toByteArray())
        })
        assertTrue(invalid.length() > 0)
        for (i in 0 until invalid.length()) assertNull(KeyboardInputType.decode(invalid.getString(i).toByteArray()))
    }
}
