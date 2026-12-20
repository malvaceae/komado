package me.mallows.komado

import android.os.Build
import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import me.mallows.komado.protocol.SpecialKey

internal class CommittedTextConnection(private val view: View, private val sendKey: (SpecialKey, Int) -> Boolean = { _, _ -> false },
                                       private val onTextTooLarge: () -> Unit = {},
                                       private val onCompositionChanged: (CommittedTextConnection) -> Unit = {},
                                       private val modifiers: () -> Int = { 0 },
                                       private val onImeQuery: (CommittedTextConnection) -> Unit = {},
                                       private val send: (String) -> Boolean) : BaseInputConnection(view, true) {
    private val content = SpannableStringBuilder().apply { Selection.setSelection(this, 0) }
    private var closed = false
    val isClosed get() = closed
    private val rawText = RawTextKeyHandler(send)

    private var batchDepth = 0
    private var selectionChanged = false

    override fun getEditable(): Editable = content

    override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
        onImeQuery(this)
        return false
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun requestCursorUpdates(cursorUpdateMode: Int, cursorUpdateFilter: Int) = requestCursorUpdates(cursorUpdateMode)

    override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? {
        onImeQuery(this)
        return super.getTextBeforeCursor(length, flags)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
        onImeQuery(this)
        return super.getSurroundingText(beforeLength, afterLength, flags)
    }

    override fun beginBatchEdit(): Boolean {
        if (closed) return false
        batchDepth++
        return true
    }

    override fun endBatchEdit(): Boolean {
        if (batchDepth == 0) return false
        batchDepth--
        if (batchDepth == 0 && selectionChanged) updateSelection()
        return batchDepth > 0
    }

    private fun edited() {
        onCompositionChanged(this)
        if (batchDepth == 0) updateSelection() else selectionChanged = true
    }

    private fun updateSelection() {
        selectionChanged = false
        if (closed || !view.hasFocus()) return
        view.context.getSystemService(InputMethodManager::class.java).updateSelection(
            view, Selection.getSelectionStart(content), Selection.getSelectionEnd(content),
            getComposingSpanStart(content), getComposingSpanEnd(content),
        )
    }

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (closed || modifiers() != 0 || text == null || validateText(text) == null) return false
        rawText.reset()
        if (!super.setComposingText(text, newCursorPosition)) return false
        edited()
        return true
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (closed || text == null) return false
        rawText.reset()
        val selected = modifiers()
        if (selected != 0) {
            // 一括確定や貼り付けを複数のショートカットとして実行しない。
            val chord = HardwareKeyMapper.shortcut(text, selected) ?: return false
            return sendKey(chord.key, chord.modifiers)
        }
        val value = validateText(text) ?: return false
        // IMEによってはEnterキーを単独の改行として通知する。
        if (value == "\n" && !hasComposition()) return sendKey(SpecialKey.ENTER, 0)
        if (value.isNotEmpty() && !send(value)) return false
        if (!super.commitText(text, newCursorPosition)) return false
        clearLocalText()
        return true
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        if (closed || start !in 0..content.length || end !in 0..content.length) return false
        val from = minOf(start, end)
        val to = maxOf(start, end)
        if (text.length > MAX_COMMITTED_TEXT_BYTES - (content.length - (to - from))) {
            onTextTooLarge()
            return false
        }
        val replaced = content.toString().replaceRange(from, to, text)
        return commitText(replaced, newCursorPosition)
    }

    override fun finishComposingText(): Boolean {
        if (closed) return false
        val start = getComposingSpanStart(content)
        val end = getComposingSpanEnd(content)
        if (start >= 0 && end > start && !send(content.subSequence(start, end).toString())) return false
        if (!super.finishComposingText()) return false
        clearLocalText()
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        if (closed || beforeLength < 0 || afterLength < 0) return false
        if (hasComposition()) return super.deleteSurroundingText(beforeLength, afterLength).also {
            if (it) edited()
        }
        return when {
            beforeLength == 1 && afterLength == 0 -> sendKey(SpecialKey.BACKSPACE, modifiers())
            beforeLength == 0 && afterLength == 1 -> sendKey(SpecialKey.DELETE, modifiers())
            else -> false
        }
    }
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        if (closed || beforeLength < 0 || afterLength < 0) return false
        if (hasComposition()) return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength).also {
            if (it) edited()
        }
        return deleteSurroundingText(beforeLength, afterLength)
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (closed) return false
        if (getComposingSpanStart(content) >= 0) return false
        event.committedCharacters()?.let { return commitText(it, 1) }
        val selected = modifiers()
        val chord = HardwareKeyMapper.map(event, selected)
        if (chord == null && selected != 0) return false
        if (chord == null) return when (event.action) {
            KeyEvent.ACTION_DOWN -> rawText.down(event)
            KeyEvent.ACTION_UP -> rawText.up(event)
            else -> false
        }
        rawText.reset()
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> sendKey(chord.key, chord.modifiers)
            KeyEvent.ACTION_UP -> true
            else -> false
        }
    }

    fun hasComposition(): Boolean {
        val start = getComposingSpanStart(content)
        return start >= 0 && getComposingSpanEnd(content) > start
    }

    fun composingText(): String? {
        if (closed || !hasComposition()) return null
        return content.subSequence(getComposingSpanStart(content), getComposingSpanEnd(content)).toString()
    }

    override fun closeConnection() {
        if (closed) return
        closed = true
        rawText.reset()
        clearLocalText()
        super.closeConnection()
    }

    private fun clearLocalText() {
        removeComposingSpans(content)
        content.clear()
        Selection.setSelection(content, 0)
        edited()
    }

    private fun validateText(text: CharSequence): String? {
        if (text.length > MAX_COMMITTED_TEXT_BYTES) {
            onTextTooLarge()
            return null
        }
        val value = text.toString()
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_COMMITTED_TEXT_BYTES) {
            onTextTooLarge()
            return null
        }
        return value.takeIf { String(bytes, Charsets.UTF_8) == value }
    }
}
