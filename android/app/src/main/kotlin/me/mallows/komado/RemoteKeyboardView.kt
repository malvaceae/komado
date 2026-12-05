package me.mallows.komado

import android.content.Context
import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.KeyboardInputType

internal class RemoteKeyboardView(context: Context, private val sendKey: (SpecialKey, Int) -> Boolean,
                                  private val sendText: (String) -> Boolean, private val onTextTooLarge: () -> Unit = {},
                                  private val onCompositionDiscarded: () -> Unit = {}) : View(context) {
    private var current: CommittedTextConnection? = null
    private var closed = false
    private var inputType = KeyboardInputType.UNKNOWN
    var composingText by mutableStateOf("")
        private set
    private val handledKeys = mutableSetOf<Int>()
    private val rawText = RawTextKeyHandler(sendText)

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
    }

    override fun onCheckIsTextEditor() = !closed

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) {
            handledKeys.clear()
            rawText.reset()
            current?.closeConnection()
            current = null
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (closed) return null
        rawText.reset()
        current?.closeConnection()
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or if (inputType == KeyboardInputType.TEXT) {
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        } else {
            InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return CommittedTextConnection(this, sendKey, onTextTooLarge,
            onCompositionChanged = { composingText = if (inputType == KeyboardInputType.TEXT) it else "" },
            send = sendText).also { current = it }
    }

    fun showKeyboard() {
        if (closed || !requestFocus()) return
        val input = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.showSoftInput(this, 0)
    }

    fun isKeyboardVisible() = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    fun setInputType(value: KeyboardInputType) {
        if (closed || inputType == value) return
        val changed = (inputType == KeyboardInputType.TEXT) != (value == KeyboardInputType.TEXT)
        inputType = value
        if (changed && hasFocus()) {
            val composing = current?.hasComposition() == true
            current?.closeConnection()
            current = null
            rawText.reset()
            if (composing) onCompositionDiscarded()
            val input = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            input.restartInput(this)
        }
    }

    fun hideKeyboard() {
        val input = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (closed || current?.hasComposition() == true) { rawText.reset(); return super.onKeyDown(keyCode, event) }
        val chord = HardwareKeyMapper.map(event)
        if (chord == null) return rawText.down(event) || super.onKeyDown(keyCode, event)
        rawText.reset()
        if (!sendKey(chord.key, chord.modifiers)) return false
        handledKeys.add(keyCode)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (handledKeys.remove(keyCode)) return true
        if (rawText.up(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (!closed && current?.hasComposition() != true) {
            val characters = event.committedCharacters()
            if (characters != null) {
                rawText.reset()
                return current?.commitText(characters, 1) ?: sendText(characters)
            }
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    fun close() {
        if (closed) return
        closed = true
        handledKeys.clear()
        rawText.reset()
        current?.closeConnection()
        current = null
        hideKeyboard()
        clearFocus()
    }
}
