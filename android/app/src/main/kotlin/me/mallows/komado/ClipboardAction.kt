package me.mallows.komado

import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.protocol.ClipboardResult

internal enum class ClipboardAction(val automatic: Boolean) {
    GET(false), PREPARE_SEND(false), SEND(false),
    AUTO_START(true), AUTO_POLL(true), AUTO_PREPARE(true), AUTO_SEND(true);

    fun accepts(result: ClipboardResult): Boolean = when (result) {
        ClipboardResult.Unavailable, ClipboardResult.Busy -> true
        ClipboardResult.Changed -> this == SEND || this == AUTO_PREPARE || this == AUTO_SEND
        ClipboardResult.Ok -> this == SEND || this == AUTO_SEND
        ClipboardResult.Ready -> this == PREPARE_SEND || this == AUTO_PREPARE
        ClipboardResult.Started -> this == AUTO_START
        ClipboardResult.Unchanged -> this == AUTO_POLL
        ClipboardResult.Concealed -> this == GET
        is ClipboardResult.Text -> this == GET || this == AUTO_POLL
    }

    companion object {
        fun of(operation: ClipboardOperation) = when (operation) {
            ClipboardOperation.Get -> GET
            ClipboardOperation.Prepare -> PREPARE_SEND
            is ClipboardOperation.Set -> SEND
            ClipboardOperation.AutoStart -> AUTO_START
            ClipboardOperation.AutoPoll -> AUTO_POLL
            ClipboardOperation.AutoPrepare -> AUTO_PREPARE
            is ClipboardOperation.AutoSet -> AUTO_SEND
        }
    }
}
