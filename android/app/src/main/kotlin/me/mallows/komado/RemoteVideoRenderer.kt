package me.mallows.komado

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack

internal class RemoteVideoRenderer(
    private val events: RendererCommon.RendererEvents? = null,
) : AutoCloseable {
    private val egl: EglBase
    private val main = Handler(Looper.getMainLooper())
    val eglContext: EglBase.Context get() = egl.eglBaseContext
    var track by mutableStateOf<VideoTrack?>(null)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private var view: VideoTextureViewRenderer? = null
    private val views = mutableSetOf<VideoTextureViewRenderer>()
    private var closed = false
    private var eglReleased = false

    init {
        requireMainThread()
        egl = EglBase.create()
    }

    fun show(next: VideoTrack?) {
        requireMainThread()
        check(!closed) { "Renderer is closed" }
        if (track === next) return
        val previous = track
        view?.let { renderer -> previous?.removeSink(renderer) }
        track = next
    }

    fun onViewCreated(renderer: VideoTextureViewRenderer, expectedTrack: VideoTrack, expectedGeneration: Int) {
        views.add(renderer)
        renderer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                views.remove(renderer)
                if (view === renderer) view = null
                if (closed && views.isEmpty()) releaseEgl()
            }
        })
        if (closed || track !== expectedTrack || generation != expectedGeneration) expectedTrack.removeSink(renderer)
        else view = renderer
    }

    fun eventsFor(expectedGeneration: Int) = object : RendererCommon.RendererEvents {
        override fun onFirstFrameRendered() {
            deliver(expectedGeneration) { it.onFirstFrameRendered() }
        }
        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
            deliver(expectedGeneration) {
                val rotated = rotation == 90 || rotation == 270
                it.onFrameResolutionChanged(if (rotated) height else width, if (rotated) width else height, rotation)
            }
        }
    }

    private fun deliver(expectedGeneration: Int, event: (RendererCommon.RendererEvents) -> Unit) {
        // 通知を待っている間に共有先が変わるため、画面に反映する直前に確認する。
        main.post {
            if (!closed && generation == expectedGeneration) events?.let(event)
        }
    }

    fun reset() {
        requireMainThread()
        show(null)
        view = null
        generation++
    }

    override fun close() {
        requireMainThread()
        if (closed) return
        show(null)
        closed = true
        generation++
        view = null
        if (views.isEmpty()) releaseEgl()
    }

    private fun releaseEgl() {
        if (eglReleased) return
        eglReleased = true
        egl.release()
    }

    private fun requireMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Renderer must be managed on the main thread" }
    }
}
