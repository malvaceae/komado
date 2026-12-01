package me.mallows.komado

import android.os.Handler

internal class FirstFrameDeadline(
    private val handler: Handler,
    private val delayMillis: Long = 20_000,
    private val onTimeout: () -> Unit,
) {
    private var started = false
    private var finished = false
    private val timeout = Runnable {
        if (!finished) {
            finished = true
            onTimeout()
        }
    }

    fun start() {
        if (!started && !finished) {
            started = true
            handler.postDelayed(timeout, delayMillis)
        }
    }

    fun finish() {
        finished = true
        handler.removeCallbacks(timeout)
    }
}
