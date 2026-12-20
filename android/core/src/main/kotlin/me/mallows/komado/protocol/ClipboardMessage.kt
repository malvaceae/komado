package me.mallows.komado.protocol

sealed interface ClipboardOperation {
    data object Get : ClipboardOperation
    data object Prepare : ClipboardOperation
    data class Set(val text: String) : ClipboardOperation
    data object AutoStart : ClipboardOperation
    data object AutoPoll : ClipboardOperation
    data object AutoPrepare : ClipboardOperation
    data class AutoSet(val text: String) : ClipboardOperation
}

data class ClipboardRequest(override val sequence: Long, override val captureRevision: Long,
                            val operation: ClipboardOperation) : ControlInput {
    override fun encode(): ByteArray = when (operation) {
        ClipboardOperation.Get -> message("clipboard.get")
        ClipboardOperation.Prepare -> message("clipboard.prepare")
        is ClipboardOperation.Set -> set("clipboard.set", operation.text)
        ClipboardOperation.AutoStart -> message("clipboard.auto.start")
        ClipboardOperation.AutoPoll -> message("clipboard.auto.poll")
        ClipboardOperation.AutoPrepare -> message("clipboard.auto.prepare")
        is ClipboardOperation.AutoSet -> set("clipboard.auto.set", operation.text)
    }

    private fun set(command: String, text: String): ByteArray {
        require(ClipboardCodec.validText(text))
        return message(command, text).also { require(it.size <= ClipboardCodec.MAX_MESSAGE_BYTES) }
    }
}

sealed interface ClipboardResult {
    data object Ok : ClipboardResult
    data object Ready : ClipboardResult
    data object Started : ClipboardResult
    data object Unchanged : ClipboardResult
    data object Unavailable : ClipboardResult
    data object Busy : ClipboardResult
    data object Changed : ClipboardResult
    data object Concealed : ClipboardResult
    data class Text(val value: String) : ClipboardResult
}

data class ClipboardResponse(val sequence: Long, val result: ClipboardResult) : ControlResponse

object ClipboardCodec {
    const val MAX_TEXT_BYTES = 16_384
    const val MAX_MESSAGE_BYTES = 65_536

    fun validText(value: String): Boolean {
        if (value.length !in 1..MAX_TEXT_BYTES) return false
        val bytes = value.toByteArray(Charsets.UTF_8)
        return bytes.size in 1..MAX_TEXT_BYTES && String(bytes, Charsets.UTF_8) == value &&
            value.none { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }
    }

    internal fun response(sequence: Long, f: List<String>): ClipboardResponse? {
        if (f.size !in 4..5) return null
        val result = when {
            f[3] == "ok" && f.size == 4 -> ClipboardResult.Ok
            f[3] == "ready" && f.size == 4 -> ClipboardResult.Ready
            f[3] == "started" && f.size == 4 -> ClipboardResult.Started
            f[3] == "unchanged" && f.size == 4 -> ClipboardResult.Unchanged
            f[3] == "unavailable" && f.size == 4 -> ClipboardResult.Unavailable
            f[3] == "busy" && f.size == 4 -> ClipboardResult.Busy
            f[3] == "changed" && f.size == 4 -> ClipboardResult.Changed
            f[3] == "concealed" && f.size == 4 -> ClipboardResult.Concealed
            f[3] == "text" && f.size == 5 && validText(f[4]) -> ClipboardResult.Text(f[4])
            else -> return null
        }
        return ClipboardResponse(sequence, result)
    }
}
