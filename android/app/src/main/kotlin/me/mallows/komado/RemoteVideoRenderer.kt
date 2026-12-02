package me.mallows.komado

import android.content.Context
import android.graphics.SurfaceTexture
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
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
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
    private var sinkAttached = false
    private var startup: StartupFrames? = null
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
        if (sinkAttached) view?.let { previous?.removeSink(it) }
        startup?.let {
            previous?.removeSink(it)
            it.close()
        }
        sinkAttached = false
        startup = null
        view = null
        track = next
        if (next != null) {
            val currentGeneration = generation
            val reader = StartupFrames { frames, width, height, rotation ->
                main.post {
                    if (startup === frames) {
                        events?.onFrameResolutionChanged(width, height, rotation)
                        view?.let { startDrawing(it, next, currentGeneration) }
                    }
                }
            }
            startup = reader
            next.addSink(reader)
        }
    }

    fun createView(context: Context, expectedTrack: VideoTrack, expectedGeneration: Int): VideoTextureViewRenderer {
        requireMainThread()
        val renderer = object : VideoTextureViewRenderer(context) {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                super.onSurfaceTextureAvailable(surfaceTexture, width, height)
                startDrawing(this, expectedTrack, expectedGeneration)
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                startDrawing(this, expectedTrack, expectedGeneration)
            }
        }
        renderer.init(eglContext, eventsFor(expectedGeneration))
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        views.add(renderer)
        renderer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                views.remove(renderer)
                if (view === renderer) {
                    if (sinkAttached) track?.removeSink(renderer)
                    sinkAttached = false
                    view = null
                }
                if (closed && views.isEmpty()) releaseEgl()
            }
        })
        if (!closed && track === expectedTrack && generation == expectedGeneration) {
            if (sinkAttached) view?.let(expectedTrack::removeSink)
            sinkAttached = false
            view = renderer
        }
        return renderer
    }

    private fun startDrawing(renderer: VideoTextureViewRenderer, expectedTrack: VideoTrack, expectedGeneration: Int) {
        if (closed || track !== expectedTrack || generation != expectedGeneration || view !== renderer ||
            sinkAttached || !renderer.isAvailable) return
        // テクスチャと映像の縦横比が違うと、EGLが最初のフレームの端を切り取る。
        startup?.let { reader ->
            val frame = reader.take(renderer.width, renderer.height) ?: return
            startup = null
            expectedTrack.removeSink(reader)
            try { renderer.onFrame(frame) } finally { frame.release() }
        }
        sinkAttached = true
        expectedTrack.addSink(renderer)
    }

    fun eventsFor(expectedGeneration: Int): RendererCommon.RendererEvents {
        val expectedTrack = track
        return object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                deliver(expectedGeneration, expectedTrack) { it.onFirstFrameRendered() }
            }
            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                deliver(expectedGeneration, expectedTrack) {
                    val rotated = rotation == 90 || rotation == 270
                    it.onFrameResolutionChanged(if (rotated) height else width, if (rotated) width else height, rotation)
                }
            }
        }
    }

    private fun deliver(expectedGeneration: Int, expectedTrack: VideoTrack?, event: (RendererCommon.RendererEvents) -> Unit) {
        // 通知を待っている間に共有先が変わるため、画面に反映する直前に確認する。
        main.post {
            if (!closed && generation == expectedGeneration && track === expectedTrack) events?.let(event)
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

    private class StartupFrames(private val onFormat: (StartupFrames, Int, Int, Int) -> Unit) : VideoSink {
        private var pending: VideoFrame? = null
        private var closed = false

        override fun onFrame(frame: VideoFrame) {
            val width = frame.buffer.width
            val height = frame.buffer.height
            val rotation = frame.rotation
            val changed = synchronized(this) {
                if (closed) return
                val previous = pending
                val changed = previous == null ||
                    previous.buffer.width != width || previous.buffer.height != height || previous.rotation != rotation
                frame.retain()
                pending = frame
                previous?.release()
                changed
            }
            if (changed) onFormat(this, width, height, rotation)
        }

        @Synchronized fun take(width: Int, height: Int): VideoFrame? {
            val frame = pending ?: return null
            if (frame.rotatedWidth != width || frame.rotatedHeight != height) return null
            pending = null
            closed = true
            return frame
        }

        @Synchronized fun close() {
            closed = true
            pending?.release()
            pending = null
        }
    }
}
