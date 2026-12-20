package me.mallows.komado

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SignalMessageCodec
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.protocol.WindowSize

internal sealed interface ShareTarget

internal sealed interface Picker : ShareTarget {
    data class Windows(val notice: Int? = null, val failedWindow: WindowInfo? = null) : Picker
    class Applications(val returnTo: ShareTarget, val returnSize: WindowSize? = null) : Picker {
        var query by mutableStateOf("")
        // 共有画面へ移ると一覧の画面を作り直すため、スクロール位置を選択先と一緒に持つ。
        val grid = LazyGridState()
    }
}

internal sealed interface Selection : ShareTarget {
    data object Main : Selection
    data class Display(val info: DisplayInfo) : Selection
    data class Application(val info: ApplicationInfo) : Selection
    data class Window(val info: WindowInfo, val viewOnly: Boolean = false) : Selection
}

internal enum class TargetPhase { STOPPING, OPENING, WAITING_FOR_FRAME, PICKING, RECONNECTING, SHARING }

internal data class TargetState(val target: ShareTarget, val size: WindowSize?, val phase: TargetPhase,
                               val returnToApps: Boolean = false, val refreshingWindow: Boolean = false) {
    val resumableSelection: Selection?
        get() {
            if (returnToApps) return null
            var source = target
            while (source is Picker.Applications) source = source.returnTo
            return source as? Selection
        }

    fun afterDisconnect(applications: Picker.Applications?, pendingCapture: ShareTarget?, unconfirmedText: Boolean): TargetState? {
        val next = applications ?: pendingCapture ?: if (returnToApps) Picker.Windows() else target
        if (unconfirmedText && (next is Selection || applications != null)) return null
        val nextSize = if (next is Selection && next == target) size else null
        return TargetState(next, nextSize, TargetPhase.RECONNECTING)
    }
}

internal fun Selection.encodeRecoveryTarget(): ByteArray = SignalMessageCodec.encode(when (this) {
    Selection.Main -> SignalMessage.StartMedia
    is Selection.Display -> SignalMessage.Displays(listOf(info))
    is Selection.Application -> SignalMessage.Applications(0, listOf(info))
    is Selection.Window -> SignalMessage.Windows(0, listOf(info))
})

internal fun decodeRecoveryTarget(data: ByteArray?, viewOnly: Boolean): Selection? {
    val message = data?.let { runCatching { SignalMessageCodec.decode(it) }.getOrNull() }
    return when (message) {
        SignalMessage.StartMedia -> Selection.Main
        is SignalMessage.Displays -> message.values.singleOrNull()?.let { Selection.Display(it) }
        is SignalMessage.Applications -> message.values.singleOrNull()?.let { Selection.Application(it) }
        is SignalMessage.Windows -> message.values.singleOrNull()?.let { Selection.Window(it, viewOnly) }
        else -> null
    }
}
