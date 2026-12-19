package me.mallows.komado

import android.view.KeyCharacterMap
import android.view.KeyEvent
import me.mallows.komado.protocol.SpecialKey

internal object HardwareKeyMapper {
    data class Chord(val key: SpecialKey, val modifiers: Int)

    fun shortcut(text: CharSequence, modifiers: Int): Chord? {
        val character = text.singleOrNull() ?: return null
        if (character !in ' '..'~' && character != '\n' && character != '\t') return null
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(character)) ?: return null
        val key = events.singleOrNull { it.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(it.keyCode) } ?: return null
        return map(key, modifiers)
    }

    fun map(event: KeyEvent, selectedModifiers: Int = 0): Chord? {
        val modifiers = selectedModifiers or (if (event.isMetaPressed) 1 else 0) or (if (event.isAltPressed) 2 else 0) or
            (if (event.isCtrlPressed) 4 else 0) or (if (event.isShiftPressed) 8 else 0)
        val shortcut = selectedModifiers != 0 || event.isMetaPressed || event.isAltPressed || event.isCtrlPressed
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> SpecialKey.BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> SpecialKey.DELETE
            KeyEvent.KEYCODE_ENTER -> SpecialKey.ENTER
            KeyEvent.KEYCODE_NUMPAD_ENTER -> SpecialKey.KEYPADENTER
            KeyEvent.KEYCODE_TAB -> SpecialKey.TAB
            KeyEvent.KEYCODE_ESCAPE -> SpecialKey.ESCAPE
            KeyEvent.KEYCODE_DPAD_LEFT -> SpecialKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> SpecialKey.RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> SpecialKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> SpecialKey.DOWN
            KeyEvent.KEYCODE_MOVE_HOME -> SpecialKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> SpecialKey.END
            KeyEvent.KEYCODE_PAGE_UP -> SpecialKey.PAGEUP
            KeyEvent.KEYCODE_PAGE_DOWN -> SpecialKey.PAGEDOWN
            KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH -> {
                if (!shortcut) return null
                when (event.keyCode) {
                    KeyEvent.KEYCODE_COMMA -> SpecialKey.COMMA
                    KeyEvent.KEYCODE_PERIOD -> SpecialKey.PERIOD
                    else -> SpecialKey.SLASH
                }
            }
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_LEFT_BRACKET,
            KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_BACKSLASH, KeyEvent.KEYCODE_SEMICOLON,
            KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_GRAVE -> {
                if (!shortcut) return null
                when (event.keyCode) {
                    KeyEvent.KEYCODE_SPACE -> SpecialKey.SPACE
                    KeyEvent.KEYCODE_MINUS -> SpecialKey.MINUS
                    KeyEvent.KEYCODE_EQUALS -> SpecialKey.EQUAL
                    KeyEvent.KEYCODE_LEFT_BRACKET -> SpecialKey.LEFTBRACKET
                    KeyEvent.KEYCODE_RIGHT_BRACKET -> SpecialKey.RIGHTBRACKET
                    KeyEvent.KEYCODE_BACKSLASH -> SpecialKey.BACKSLASH
                    KeyEvent.KEYCODE_SEMICOLON -> SpecialKey.SEMICOLON
                    KeyEvent.KEYCODE_APOSTROPHE -> SpecialKey.APOSTROPHE
                    else -> SpecialKey.GRAVE
                }
            }
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> SpecialKey.valueOf("F${event.keyCode - KeyEvent.KEYCODE_F1 + 1}")
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                if (!shortcut) return null
                SpecialKey.valueOf(('A' + event.keyCode - KeyEvent.KEYCODE_A).toString())
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (!shortcut) return null
                SpecialKey.valueOf("DIGIT${event.keyCode - KeyEvent.KEYCODE_0}")
            }
            else -> return null
        }
        return Chord(key, modifiers)
    }
}
