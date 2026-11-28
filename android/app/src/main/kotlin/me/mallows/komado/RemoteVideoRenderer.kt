package me.mallows.komado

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

/** Owns the shared EGL context and the track displayed by the Compose renderer. */
internal class RemoteVideoRenderer(
    private val events: RendererCommon.RendererEvents? = null,
) : AutoCloseable {
    private val egl: EglBase
    val eglContext: EglBase.Context get() = egl.eglBaseContext
    var track by mutableStateOf<VideoTrack?>(null)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private var view: VideoTextureViewRenderer? = null
    private val views = mutableSetOf<VideoTextureViewRenderer>()
    @Volatile private var closed = false
    @Volatile private var epoch = 0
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
            if (!closed && epoch == expectedGeneration) events?.onFirstFrameRendered()
        }
        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
            if (!closed && epoch == expectedGeneration) {
                val rotated = rotation == 90 || rotation == 270
                events?.onFrameResolutionChanged(if (rotated) height else width, if (rotated) width else height, rotation)
            }
        }
    }

    fun reset() {
        requireMainThread()
        show(null)
        view = null
        generation++
        epoch = generation
    }

    override fun close() {
        requireMainThread()
        if (closed) return
        show(null)
        closed = true
        generation++
        epoch = generation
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
