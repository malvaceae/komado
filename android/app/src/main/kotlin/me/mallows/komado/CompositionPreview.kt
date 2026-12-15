package me.mallows.komado

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class CompositionPreview(private val request: () -> Long?) {
    var text by mutableStateOf<String?>(null)
        private set
    private var pending: Long? = null
    private var changedWhileWaiting = false
    private var hidden = false

    fun changed() {
        text = MASK
        if (hidden) return
        if (pending != null) {
            changedWhileWaiting = true
        } else {
            pending = request()
            if (pending == null) hidden = true
        }
    }

    fun confirm(sequence: Long, read: () -> String?) {
        if (sequence != pending) return
        pending = null
        if (changedWhileWaiting) {
            changedWhileWaiting = false
            changed()
        } else {
            text = read()?.takeIf { it.isNotEmpty() } ?: MASK
        }
    }

    fun hideUntilFinished() {
        if (text == null) return
        pending = null
        hidden = true
        text = MASK
    }

    fun clear() {
        pending = null
        hidden = false
        changedWhileWaiting = false
        text = null
    }

    private companion object {
        const val MASK = "••••"
    }
}
