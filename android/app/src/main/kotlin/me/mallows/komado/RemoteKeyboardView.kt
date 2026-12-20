package me.mallows.komado

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.mallows.komado.protocol.KeyboardField
import me.mallows.komado.protocol.KeyboardFocus
import me.mallows.komado.protocol.SpecialKey

internal class RemoteKeyboardView(
    context: Context,
    private val sendKey: (SpecialKey, Int) -> Boolean,
    private val sendText: (String, Long?) -> Boolean,
    private val onTextTooLarge: () -> Unit = {},
    private val onTextRejected: () -> Unit = {},
    private val requestPreview: (Long?) -> Long?,
) : View(context) {
    var modifiers by mutableIntStateOf(0)
        private set
    private var preview by mutableStateOf<CompositionPreview?>(null)
    private var orientation = resources.configuration.orientation
    private var composing: CommittedTextConnection? = null
    private var keyboardField = KeyboardField.TEXT
    private var awaitingIme = false
    private var waitingForTab = false
    private var focusSequence: Long? = null
    private var confirmedFocus: Long? = null
    val inputFocus get() = focusSequence ?: confirmedFocus
    private var waitingForIme = false
    private val pendingKeys = ArrayDeque<KeyEvent>()
    private val focusTimeout = Runnable { cancelPendingKeys() }
    private val imeReady = Runnable {
        waitingForIme = false
        deliverPendingKeys()
    }
    val previewText get() = preview?.text

    private val connections = mutableListOf<CommittedTextConnection>()
    private var closed = false
    private val handledKeys = mutableSetOf<Int>()
    private val rawText = RawTextKeyHandler { sendText(it, null) }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
    }

    override fun onCheckIsTextEditor() = !closed

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != orientation) {
            orientation = newConfig.orientation
            // 画面の回転でIMEだけが変換を終えると、次の入力で変換中の文字が上書きされる。
            finishComposition()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) {
            discardKeys()
            modifiers = 0
            handledKeys.clear()
            rawText.reset()
            closeConnections()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) discardKeys()
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (closed) return null
        rawText.reset()
        connections.removeAll { it.isClosed }
        outAttrs.inputType = when {
            modifiers != 0 -> InputType.TYPE_NULL
            keyboardField == KeyboardField.PASSWORD -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else -> InputType.TYPE_CLASS_TEXT
        }
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        if (modifiers != 0) outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_FORCE_ASCII
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        // IMEが接続を作り直した直後は、前の接続からも確定が届く。
        val draft = CompositionPreview(requestPreview)
        return CommittedTextConnection(this, sendKey, onTextTooLarge, { connection ->
            awaitingIme = false
            if (connection.hasComposition()) {
                if (preview !== draft) preview?.hideUntilFinished()
                composing = connection
                preview = draft
                draft.changed()
            } else {
                draft.clear()
                if (composing === connection) {
                    composing = null
                    preview = null
                }
            }
        }, modifiers = { modifiers }, onImeQuery = ::imeQueried) { text ->
            awaitingIme = false
            if (draft.text != null && draft.composition == null) {
                // 入力先を確認できなかった変換は、復帰後の別の欄へ持ち越さない。
                onTextRejected()
                true
            } else sendText(text, draft.composition)
        }.also {
            connections.add(it)
            if (waitingForIme) {
                // カーソル位置も周辺の文字も問い合わせないIMEでは、新しい接続の作成後に待機を打ち切る。
                removeCallbacks(imeReady)
                postDelayed(imeReady, 500)
            }
        }
    }

    fun selectModifiers(selected: Int) {
        if (closed || modifiers == selected) return
        val modeChanged = (modifiers == 0) != (selected == 0)
        if (modeChanged && !finishComposition()) return
        cancelPendingKeys()
        modifiers = selected
        if (modeChanged) restartInput()
    }

    fun setField(field: KeyboardField) {
        if (closed || keyboardField == field && confirmedFocus == null) return
        confirmedFocus = null
        if (focusSequence == null && !waitingForTab) cancelPendingKeys()
        keyboardField = field
        // すでにMacの入力先が変わったので、前の欄の未確定文字を新しい欄に送らない。
        if (modifiers != 0) return
        if (awaitingIme || composing?.hasComposition() == true) onTextRejected()
        removeCallbacks(imeReady)
        waitingForIme = hasFocus() && hasWindowFocus()
        if (waitingForIme) startFocusTimeout()
        restartInput()
    }

    fun expectFocus(sequence: Long, fromTab: Boolean = false) {
        if (closed) return
        if (fromTab && waitingForTab) waitingForTab = false else cancelPendingKeys()
        confirmedFocus = null
        focusSequence = sequence
        startFocusTimeout()
    }

    private fun startFocusTimeout() {
        removeCallbacks(focusTimeout)
        postDelayed(focusTimeout, 10_000)
    }

    fun confirmFocus(result: KeyboardFocus) {
        if (focusSequence != result.sequence) return
        val field = result.field ?: return cancelPendingKeys()
        setField(field)
        confirmedFocus = result.sequence
        focusSequence = null
        deliverPendingKeys()
    }

    fun cancelPendingKeys() {
        removeCallbacks(focusTimeout)
        focusSequence = null
        discardKeys()
    }

    private fun discardKeys() {
        removeCallbacks(imeReady)
        waitingForTab = false
        waitingForIme = false
        if (pendingKeys.isNotEmpty()) {
            pendingKeys.clear()
            if (!closed) onTextRejected()
        }
    }

    private fun imeQueried(connection: CommittedTextConnection) {
        if (!waitingForIme || connection.isClosed || connections.lastOrNull() !== connection) return
        // restartInput直後はIMEが前の欄を使うことがある。新しい接続への問い合わせを返してからキーを渡す。
        removeCallbacks(imeReady)
        post(imeReady)
    }

    private fun deliverPendingKeys() {
        if (waitingForTab || focusSequence != null || waitingForIme) return
        removeCallbacks(focusTimeout)
        if (pendingKeys.isEmpty()) return
        val window = (context as? Activity)?.window
        if (window == null || !hasWindowFocus() || !hasFocus() || !isAttachedToWindow ||
            connections.lastOrNull()?.isClosed != false) return cancelPendingKeys()
        // View.dispatchKeyEventではIMEを経由しないので、元のウインドウの入力経路へ戻す。
        while (pendingKeys.isNotEmpty()) window.injectInputEvent(pendingKeys.removeFirst())
    }

    private fun restartInput() {
        rawText.reset()
        closeConnections()
        if (hasFocus()) context.getSystemService(InputMethodManager::class.java).restartInput(this)
    }

    fun press(key: SpecialKey) {
        if (!closed) sendKey(key, modifiers)
    }

    fun confirmPreview(sequence: Long) {
        if (keyboardField == KeyboardField.TEXT) preview?.confirm(sequence) { composing?.composingText() }
    }

    fun finishComposition(): Boolean = composing?.finishComposingText() ?: true

    fun hidePreview() {
        preview?.hideUntilFinished()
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

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (closed) return super.onKeyPreIme(keyCode, event)
        if (modifiers == 0 && !event.isSystem) {
            val plainDown = event.action == KeyEvent.ACTION_DOWN && !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed
            val tab = plainDown && keyCode == KeyEvent.KEYCODE_TAB
            val startsText = plainDown && (event.isPrintingKey || keyCode == KeyEvent.KEYCODE_SPACE)
            if (pendingKeys.isNotEmpty() || (waitingForTab || focusSequence != null || waitingForIme) && (startsText || tab)) {
                pendingKeys.addLast(KeyEvent(event))
                return true
            }
            // Tab自体はIMEに通して直前の文字を追い越さないようにし、後続のキーだけを保留する。
            if (tab && composing?.hasComposition() != true) {
                waitingForTab = true
                startFocusTimeout()
            }
        }
        // IMEが外付けキーを受け取ってから変換を始めるまでの間にも入力欄が変わり得る。
        if (event.action == KeyEvent.ACTION_DOWN) {
            awaitingIme = modifiers == 0 && event.isPrintingKey && !event.isCtrlPressed && !event.isMetaPressed
        }
        // GboardがテンキーのEnterを改行に変える前に、変換中でなければキーのまま送る。
        if (keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> return onKeyDown(keyCode, event)
                KeyEvent.ACTION_UP -> return onKeyUp(keyCode, event)
            }
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        awaitingIme = false
        if (closed || connections.any { !it.isClosed && it.hasComposition() }) { rawText.reset(); return super.onKeyDown(keyCode, event) }
        val chord = HardwareKeyMapper.map(event, modifiers)
        if (chord == null) return (modifiers == 0 && rawText.down(event)) || super.onKeyDown(keyCode, event)
        rawText.reset()
        if (!sendKey(chord.key, chord.modifiers)) return false
        handledKeys.add(keyCode)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_TAB && waitingForTab) {
            waitingForTab = false
            deliverPendingKeys()
        }
        if (handledKeys.remove(keyCode)) return true
        if (rawText.up(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        if (!closed && connections.none { !it.isClosed && it.hasComposition() }) {
            val characters = event.committedCharacters()
            if (characters != null) {
                rawText.reset()
                connections.lastOrNull { !it.isClosed }?.let { return it.commitText(characters, 1) }
                if (modifiers == 0) return sendText(characters, null)
                val chord = HardwareKeyMapper.shortcut(characters, modifiers) ?: return false
                return sendKey(chord.key, chord.modifiers)
            }
        }
        return super.onKeyMultiple(keyCode, repeatCount, event)
    }

    fun close() {
        if (closed) return
        closed = true
        cancelPendingKeys()
        modifiers = 0
        handledKeys.clear()
        rawText.reset()
        closeConnections()
        hideKeyboard()
        clearFocus()
    }

    private fun closeConnections() {
        awaitingIme = false
        connections.forEach { it.closeConnection() }
        connections.clear()
    }
}
