package me.mallows.komado

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import me.mallows.komado.protocol.ClipboardOperation
import me.mallows.komado.protocol.ClipboardResult

internal class ClipboardSharing(
    private val activity: Activity,
    private val screen: RemoteScreenState,
    private val send: (ClipboardOperation) -> Boolean,
    private val message: (Int) -> Unit,
) {
    private val manager by lazy { activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    private val handler = Handler(Looper.getMainLooper())
    private val tick = Runnable { automaticStep() }
    private var requestOnFocus: ClipboardOperation? = null
    private var guard: ClipboardChangeGuard? = null
    private var manualListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var automaticListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var automaticState: AutomaticClipboardState? = null
    private var started = false
    private var requestOwner: AutomaticClipboardState? = null
    private var requestTimestamp: Long? = null

    private val focused get() = screen.available && screen.controlMode && activity.hasWindowFocus()

    fun copyToMac() = request(ClipboardOperation.Prepare)
    fun copyFromMac() = request(ClipboardOperation.Get)

    fun setAutomatic(enabled: Boolean) {
        screen.automaticClipboard = enabled
        update()
    }

    fun update() {
        if (!screen.available || !screen.controlMode) {
            requestOnFocus = null
            removeManualListener()
        } else if (!activity.hasWindowFocus()) {
            removeManualListener()
        } else {
            val operation = requestOnFocus
            requestOnFocus = null
            if (operation != null) request(operation)
        }
        if (screen.automaticClipboard && focused) {
            if (automaticState == null) beginAutomatic()
        } else suspendAutomatic()
    }

    fun close() {
        screen.automaticClipboard = false
        requestOnFocus = null
        removeManualListener()
        suspendAutomatic()
    }

    private fun request(operation: ClipboardOperation) {
        if (!screen.clipboardAvailable) return
        if (!activity.hasWindowFocus()) {
            requestOnFocus = operation
            return
        }
        val initial = runCatching { manager.primaryClipDescription?.timestamp }.getOrElse {
            return message(R.string.clipboard_unavailable)
        }
        val change = ClipboardChangeGuard(initial)
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            change.onNotification(runCatching { manager.primaryClipDescription?.timestamp }.getOrNull())
        }
        if (runCatching { manager.addPrimaryClipChangedListener(listener) }.isFailure) {
            return message(R.string.clipboard_unavailable)
        }
        guard = change
        manualListener = listener
        val checked = runCatching { change.compareTimestamp(manager.primaryClipDescription?.timestamp) }.isSuccess
        if (!checked || change.changed || !send(operation)) {
            removeManualListener()
            message(if (change.changed) R.string.clipboard_changed else R.string.clipboard_unavailable)
        }
    }

    private fun removeManualListener() {
        val listener = manualListener ?: return
        manualListener = null
        guard = null
        runCatching { manager.removePrimaryClipChangedListener(listener) }
    }

    fun receive(action: ClipboardAction, result: ClipboardResult) {
        if (!screen.available || !screen.controlMode) return
        if (action.automatic) {
            receiveAutomatic(action, result)
            return
        }
        schedule()
        val change = guard
        val canAccess = focused && change != null &&
            runCatching { change.compareTimestamp(manager.primaryClipDescription?.timestamp) }.isSuccess
        if (action == ClipboardAction.PREPARE_SEND && result == ClipboardResult.Ready) {
            val clip = if (canAccess && !change.changed) runCatching { manager.primaryClip }.getOrNull() else null
            if (clip != null) change?.compareTimestamp(clip.description.timestamp)
            val text = if (change?.changed == false) ClipboardContent.text(clip) else null
            removeManualListener()
            if (text == null || !send(ClipboardOperation.Set(text))) {
                message(if (change?.changed == true) R.string.clipboard_changed else R.string.clipboard_unavailable)
            }
            return
        }
        removeManualListener()
        val notice = when (result) {
            ClipboardResult.Ok -> R.string.clipboard_sent
            ClipboardResult.Busy -> R.string.clipboard_busy
            ClipboardResult.Changed -> R.string.clipboard_mac_changed
            ClipboardResult.Concealed -> R.string.clipboard_concealed
            is ClipboardResult.Text -> {
                val clip = if (canAccess && !change.changed) remoteClip(result.value) else null
                if (change?.changed == true) R.string.clipboard_changed
                else if (clip != null && runCatching { manager.setPrimaryClip(clip) }.isSuccess) R.string.clipboard_received
                else R.string.clipboard_unavailable
            }
            else -> R.string.clipboard_unavailable
        }
        message(notice)
    }

    private fun beginAutomatic() {
        val state = AutomaticClipboardState(null)
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            if (automaticState !== state) return@OnPrimaryClipChangedListener
            val description = runCatching { manager.primaryClipDescription }.getOrElse {
                return@OnPrimaryClipChangedListener disable(R.string.clipboard_local_failure)
            }
            state.changed(description?.timestamp, ClipboardContent.automaticAllowed(description))
            schedule()
        }
        if (runCatching { manager.addPrimaryClipChangedListener(listener) }.isFailure) {
            return disable(R.string.clipboard_local_failure)
        }
        automaticState = state
        automaticListener = listener
        state.reset(runCatching { manager.primaryClipDescription?.timestamp }.getOrElse {
            return disable(R.string.clipboard_local_failure)
        })
        schedule(0)
    }

    private fun suspendAutomatic() {
        started = false
        automaticState = null
        requestOwner = null
        requestTimestamp = null
        handler.removeCallbacks(tick)
        automaticListener?.let { listener -> runCatching { manager.removePrimaryClipChangedListener(listener) } }
        automaticListener = null
    }

    private fun disable(reason: Int = R.string.clipboard_automatic_unavailable) {
        setAutomatic(false)
        message(reason)
    }

    private fun schedule(delay: Long = 1000) {
        handler.removeCallbacks(tick)
        if (automaticState != null && focused) handler.postDelayed(tick, delay)
    }

    private fun automaticStep() {
        val state = automaticState ?: return
        if (!focused) return
        if (!screen.clipboardAvailable) return schedule()
        requestOwner = state
        requestTimestamp = state.timestamp
        val operation = when {
            !started -> ClipboardOperation.AutoStart
            state.dirty -> ClipboardOperation.AutoPrepare
            else -> ClipboardOperation.AutoPoll
        }
        if (!send(operation)) disable()
    }

    private fun receiveAutomatic(action: ClipboardAction, result: ClipboardResult) {
        val state = automaticState ?: return
        if (!focused || requestOwner !== state) return schedule(0)
        val description = runCatching { manager.primaryClipDescription }.getOrElse {
            return disable(R.string.clipboard_local_failure)
        }
        val timestamp = description?.timestamp
        when (result) {
            ClipboardResult.Unavailable -> return disable()
            ClipboardResult.Busy, ClipboardResult.Unchanged, ClipboardResult.Concealed -> Unit
            ClipboardResult.Changed -> state.reset(timestamp)
            ClipboardResult.Started -> started = true
            ClipboardResult.Ready -> {
                if (state.dirty && state.matches(requestTimestamp) && state.matches(timestamp) &&
                    ClipboardContent.automaticAllowed(description)) {
                    val clip = runCatching { manager.primaryClip }.getOrElse {
                        return disable(R.string.clipboard_local_failure)
                    }
                    if (clip != null && ClipboardContent.automaticAllowed(clip.description) &&
                        clip.description.timestamp == requestTimestamp) {
                        ClipboardContent.text(clip)?.let { text ->
                            if (!send(ClipboardOperation.AutoSet(text))) disable()
                            return
                        }
                    }
                }
                state.delivered(requestTimestamp)
            }
            ClipboardResult.Ok -> state.delivered(requestTimestamp)
            is ClipboardResult.Text -> {
                if (action == ClipboardAction.AUTO_POLL && state.canReceive(requestTimestamp, timestamp)) {
                    val clip = remoteClip(result.value) ?: return disable(R.string.clipboard_local_failure)
                    val updated = runCatching {
                        manager.setPrimaryClip(clip)
                        manager.primaryClipDescription
                    }.getOrNull() ?: return disable(R.string.clipboard_local_failure)
                    state.reset(updated.timestamp)
                }
            }
        }
        schedule()
    }

    private fun remoteClip(text: String) = ClipboardContent.remote(text, activity.getString(R.string.clipboard_label))
}
