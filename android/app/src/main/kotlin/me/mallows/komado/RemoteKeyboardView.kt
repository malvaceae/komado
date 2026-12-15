package me.mallows.komado

import android.content.Context
import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.mallows.komado.protocol.SpecialKey

internal class RemoteKeyboardView(
    context: Context,
    private val sendKey: (SpecialKey, Int) -> Boolean,
    private val sendText: (String) -> Boolean,
    private val onTextTooLarge: () -> Unit = {},
    requestPreview: () -> Long? = { null },
) : View(context) {
    private val preview = CompositionPreview(requestPreview)
    private var composing: CommittedTextConnection? = null
    val previewText get() = preview.text

    private val connections = mutableListOf<CommittedTextConnection>()
    private var closed = false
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
            closeConnections()
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (closed) return null
        rawText.reset()
        connections.removeAll { it.isClosed }
        // LatinIMEは複数行指定でも自動修正する。変換中の文字を失わないよう、Macのフォーカス移動でIMEを再起動しない。
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        return CommittedTextConnection(this, sendKey, onTextTooLarge, ::compositionChanged, sendText)
            .also { connections.add(it) }
    }

    private fun compositionChanged(connection: CommittedTextConnection) {
        if (connection.hasComposition()) {
            if (composing !== connection) preview.clear()
            composing = connection
            preview.changed()
        } else if (composing === connection) {
            composing = null
            preview.clear()
        }
    }

    fun confirmPreview(sequence: Long) {
        preview.confirm(sequence) { composing?.composingText() }
    }

    fun hidePreview() {
        preview.hideUntilFinished()
    }

    fun showKeyboard() {
        if (closed || !requestFocus()) return
        val input = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.showSoftInput(this, 0)
    }

    fun isKeyboardVisible() = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    fun hideKeyboard() {
        hidePreview()
        val input = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        input.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (closed || connections.any { !it.isClosed && it.hasComposition() }) { rawText.reset(); return super.onKeyDown(keyCode, event) }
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
        if (!closed && connections.none { !it.isClosed && it.hasComposition() }) {
            val characters = event.committedCharacters()
            if (characters != null) {
                rawText.reset()
                return connections.lastOrNull { !it.isClosed }?.commitText(characters, 1) ?: sendText(characters)
            }
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    fun close() {
        if (closed) return
        closed = true
        handledKeys.clear()
        rawText.reset()
        closeConnections()
        hideKeyboard()
        clearFocus()
    }

    private fun closeConnections() {
        connections.forEach { it.closeConnection() }
        connections.clear()
    }
}
