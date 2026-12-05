package me.mallows.komado

import android.os.Build
import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.TextAttribute
import androidx.annotation.RequiresApi
import me.mallows.komado.protocol.SpecialKey

internal class CommittedTextConnection(view: View, private val sendKey: (SpecialKey, Int) -> Boolean = { _, _ -> false },
                                       private val onTextTooLarge: () -> Unit = {},
                                       private val onCompositionChanged: (String) -> Unit = {},
                                       private val send: (String) -> Boolean) : BaseInputConnection(view, true) {
    private val content = SpannableStringBuilder().apply { Selection.setSelection(this, 0) }
    private var closed = false
    private val rawText = RawTextKeyHandler(send)

    override fun getEditable(): Editable = content

    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (closed || text == null || validateText(text) == null) return false
        rawText.reset()
        return super.setComposingText(text, newCursorPosition).also { updateComposition() }
    }

    override fun setComposingRegion(start: Int, end: Int): Boolean {
        if (closed) return false
        return super.setComposingRegion(start, end).also { updateComposition() }
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        if (closed || text == null) return false
        rawText.reset()
        val value = validateText(text) ?: return false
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
        if (getComposingSpanStart(content) >= 0) return super.deleteSurroundingText(beforeLength, afterLength).also { updateComposition() }
        return when {
            beforeLength == 1 && afterLength == 0 -> sendKey(SpecialKey.BACKSPACE, 0)
            beforeLength == 0 && afterLength == 1 -> sendKey(SpecialKey.DELETE, 0)
            else -> false
        }
    }
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        if (closed || beforeLength < 0 || afterLength < 0) return false
        if (getComposingSpanStart(content) >= 0) return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength).also { updateComposition() }
        return deleteSurroundingText(beforeLength, afterLength)
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        if (closed) return false
        if (getComposingSpanStart(content) >= 0) return false
        event.committedCharacters()?.let { return commitText(it, 1) }
        val chord = HardwareKeyMapper.map(event)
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

    fun hasComposition(): Boolean = getComposingSpanStart(content) >= 0

    override fun closeConnection() {
        closed = true
        rawText.reset()
        clearLocalText()
        super.closeConnection()
    }

    private fun clearLocalText() {
        removeComposingSpans(content)
        content.clear()
        Selection.setSelection(content, 0)
        onCompositionChanged("")
    }

    private fun updateComposition() {
        val start = getComposingSpanStart(content)
        val end = getComposingSpanEnd(content)
        onCompositionChanged(if (start >= 0 && end > start) content.subSequence(start, end).toString() else "")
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
