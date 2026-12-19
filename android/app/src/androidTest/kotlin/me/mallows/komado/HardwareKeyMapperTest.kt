package me.mallows.komado

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SpecialKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class HardwareKeyMapperTest {
    @Test fun androidFallbackEditorDeliversCharactersBeforeTheFollowingShortcut() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val sent = LinkedBlockingQueue<String>()
        val characters = "日本語😀"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var keyboard: RemoteKeyboardView
            scenario.onActivity { activity ->
                keyboard = RemoteKeyboardView(activity, sendKey = { key, modifiers -> sent.add("$key-$modifiers") },
                    sendText = { value, _ -> sent.add(value) }, requestPreview = { 1L })
                activity.setContentView(keyboard)
                assertTrue(keyboard.requestFocus())
            }
            instrument.waitForIdleSync()
            scenario.onActivity {
                val fallback = BaseInputConnection(keyboard, false)
                assertTrue(fallback.commitText(characters, 1))
            }
            instrument.sendKeySync(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_T, 0, KeyEvent.META_CTRL_ON))
            instrument.sendKeySync(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_T))
            assertEquals(characters, sent.poll(5, TimeUnit.SECONDS))
            assertEquals("T-4", sent.poll(5, TimeUnit.SECONDS))
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun staleInputConnectionCannotSendAfterFocusMoves() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val sent = mutableListOf<String>()
                val keyboard = RemoteKeyboardView(activity, sendKey = { _, _ -> true }, sendText = { value, _ -> sent.add(value) }, requestPreview = { 1L })
                val other = View(activity).apply { isFocusable = true; isFocusableInTouchMode = true }
                activity.setContentView(LinearLayout(activity).apply { addView(keyboard); addView(other) })
                assertTrue(keyboard.requestFocus())
                val editor = EditorInfo()
                val oldInput = requireNotNull(keyboard.onCreateInputConnection(editor))
                assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_NO_FULLSCREEN != 0)
                assertTrue(oldInput.setComposingText("変換中", 1))
                assertTrue(other.requestFocus())
                assertFalse(oldInput.commitText("古い入力", 1))
                assertFalse(oldInput.finishComposingText())
                assertTrue(sent.isEmpty())
                assertTrue(keyboard.requestFocus())
                val newInput = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                assertTrue(newInput.commitText("新しい入力", 1))
                assertEquals(listOf("新しい入力"), sent)
                keyboard.selectModifiers(1)
                val shortcut = requireNotNull(keyboard.onCreateInputConnection(editor))
                assertTrue(other.requestFocus())
                assertEquals(0, keyboard.modifiers)
                assertFalse(shortcut.commitText("t", 1))
                keyboard.close()
            }
        }
    }

    @Test fun mapsShortcutsSeparatelyFromText() {
        fun event(code: Int, meta: Int = 0) = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)
        assertNull(HardwareKeyMapper.map(event(KeyEvent.KEYCODE_A)))
        assertNull(HardwareKeyMapper.map(event(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.T, 9), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_T, KeyEvent.META_SHIFT_ON), 1))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.T, 4), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_T, KeyEvent.META_CTRL_ON), 4))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.C, 5), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_C, KeyEvent.META_META_ON or KeyEvent.META_CTRL_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.DIGIT9, 10), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_9, KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.F12, 4), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_F12, KeyEvent.META_CTRL_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.TAB, 8), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.HOME, 0), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_MOVE_HOME)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.END, 4), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_CTRL_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.PAGEUP, 0), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_PAGE_UP)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.PAGEDOWN, 0), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_PAGE_DOWN)))
        assertNull(HardwareKeyMapper.map(event(KeyEvent.KEYCODE_COMMA)))
        assertNull(HardwareKeyMapper.map(event(KeyEvent.KEYCODE_PERIOD, KeyEvent.META_SHIFT_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.COMMA, 1), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_COMMA, KeyEvent.META_META_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.PERIOD, 4), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_PERIOD, KeyEvent.META_CTRL_ON)))
        assertEquals(HardwareKeyMapper.Chord(SpecialKey.SLASH, 4), HardwareKeyMapper.map(event(KeyEvent.KEYCODE_SLASH, KeyEvent.META_CTRL_ON)))
        val extended = listOf(KeyEvent.KEYCODE_SPACE to SpecialKey.SPACE, KeyEvent.KEYCODE_MINUS to SpecialKey.MINUS,
            KeyEvent.KEYCODE_EQUALS to SpecialKey.EQUAL, KeyEvent.KEYCODE_LEFT_BRACKET to SpecialKey.LEFTBRACKET,
            KeyEvent.KEYCODE_RIGHT_BRACKET to SpecialKey.RIGHTBRACKET, KeyEvent.KEYCODE_BACKSLASH to SpecialKey.BACKSLASH,
            KeyEvent.KEYCODE_SEMICOLON to SpecialKey.SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE to SpecialKey.APOSTROPHE,
            KeyEvent.KEYCODE_GRAVE to SpecialKey.GRAVE)
        extended.forEach { (code, key) ->
            assertNull(HardwareKeyMapper.map(event(code)))
            assertEquals(HardwareKeyMapper.Chord(key, 4), HardwareKeyMapper.map(event(code, KeyEvent.META_CTRL_ON)))
        }
    }

    @Test fun physicalKeysAreSentOnceAndCompositionStaysLocal() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        instrument.runOnMainSync {
            val sent = mutableListOf<Pair<SpecialKey, Int>>()
            val text = mutableListOf<String>()
            val view = RemoteKeyboardView(instrument.targetContext, sendKey = { key, mask -> sent.add(key to mask); true }, sendText = { value, _ -> text.add(value) }, requestPreview = { 1L })
            val input = view.onCreateInputConnection(EditorInfo())!!
            val down = KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON)
            val up = KeyEvent(0, 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, 0, 0)
            assertTrue(view.onKeyDown(KeyEvent.KEYCODE_C, down))
            assertTrue(view.onKeyUp(KeyEvent.KEYCODE_C, up))
            assertEquals(listOf(SpecialKey.C to 4), sent)
            assertTrue(view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
            assertTrue(view.onKeyUp(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
            assertEquals(listOf("a"), text)
            val keypad = KeyEvent.KEYCODE_NUMPAD_ENTER
            assertTrue(view.onKeyPreIme(keypad, KeyEvent(KeyEvent.ACTION_DOWN, keypad)))
            assertTrue(view.onKeyPreIme(keypad, KeyEvent(KeyEvent.ACTION_UP, keypad)))
            assertEquals(listOf(SpecialKey.C to 4, SpecialKey.KEYPADENTER to 0), sent)
            assertTrue(input.setComposingText("変換中", 1))
            assertFalse(view.onKeyPreIme(keypad, KeyEvent(KeyEvent.ACTION_DOWN, keypad)))
            assertFalse(view.onKeyPreIme(keypad, KeyEvent(KeyEvent.ACTION_UP, keypad)))
            assertFalse(view.onKeyDown(KeyEvent.KEYCODE_C, down))
            assertFalse(view.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
            assertFalse(input.sendKeyEvent(down))
            assertEquals(listOf("a"), text)
            assertEquals(2, sent.size)
            view.close()
            assertFalse(input.sendKeyEvent(down))
        }
    }
}
