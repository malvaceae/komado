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
import androidx.compose.ui.unit.IntSize
import io.getstream.webrtc.android.ui.VideoTextureViewRenderer
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

internal class RemoteVideoRenderer(
    private val events: RendererCommon.RendererEvents? = null,
    private val onSizePresented: () -> Unit = {},
) : AutoCloseable {
    private val egl: EglBase
    private val main = Handler(Looper.getMainLooper())
    val eglContext: EglBase.Context get() = egl.eglBaseContext
    var track by mutableStateOf<VideoTrack?>(null)
        private set
    var generation by mutableIntStateOf(0)
        private set
    private var sink: SizedFrames? = null
    private var presentedSize = IntSize.Zero
    private var pointerSize = IntSize.Zero
    private var view: VideoTextureViewRenderer? = null
        set(value) {
            if (field === value) return
            sink?.detach()
            presentedSize = IntSize.Zero
            field = value
        }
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
        sink?.let {
            previous?.removeSink(it)
            it.close()
        }
        sink = null
        view = null
        pointerSize = IntSize.Zero
        track = next
        if (next != null) {
            val reader = SizedFrames(eventsFor(generation))
            sink = reader
            next.addSink(reader)
        }
    }

    fun expectPointerLayout(width: Int, height: Int) {
        requireMainThread()
        val size = IntSize(width, height)
        // 同じ画素数でも収録範囲が変わるため、前の映像を新しい座標で操作しない。
        if (size == pointerSize) presentedSize = IntSize.Zero
        pointerSize = size
    }

    fun isDisplaying(width: Int, height: Int): Boolean {
        val current = view ?: return false
        return current.isAvailable && current.width == width && current.height == height &&
            presentedSize == IntSize(width, height)
    }

    fun createView(context: Context, expectedTrack: VideoTrack, expectedGeneration: Int): VideoTextureViewRenderer {
        requireMainThread()
        val renderer = object : VideoTextureViewRenderer(context) {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                super.onSurfaceTextureAvailable(surfaceTexture, width, height)
                startDrawing(this, expectedTrack, expectedGeneration)
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                super.onSurfaceTextureUpdated(surfaceTexture)
                if (view !== this || isDisplaying(width, height)) return
                presentedSize = IntSize(width, height)
                if (pointerSize == IntSize.Zero) pointerSize = presentedSize
                onSizePresented()
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                startDrawing(this, expectedTrack, expectedGeneration)
            }
        }
        renderer.init(eglContext, sink ?: eventsFor(expectedGeneration))
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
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
        if (!closed && track === expectedTrack && generation == expectedGeneration) view = renderer
        return renderer
    }

    private fun startDrawing(renderer: VideoTextureViewRenderer, expectedTrack: VideoTrack, expectedGeneration: Int) {
        if (closed || track !== expectedTrack || generation != expectedGeneration || view !== renderer || !renderer.isAvailable) return
        sink?.attach(renderer)
    }

    fun eventsFor(expectedGeneration: Int): RendererCommon.RendererEvents {
        val expectedTrack = track
        return object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                deliver(expectedGeneration, expectedTrack) { events?.onFirstFrameRendered() }
            }
            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                deliver(expectedGeneration, expectedTrack) {
                    val rotated = rotation == 90 || rotation == 270
                    events?.onFrameResolutionChanged(if (rotated) height else width, if (rotated) width else height, rotation)
                    if (expectedTrack != null) view?.let { renderer -> startDrawing(renderer, expectedTrack, expectedGeneration) }
                }
            }
        }
    }

    private fun deliver(expectedGeneration: Int, expectedTrack: VideoTrack?, event: () -> Unit) {
        // 通知を待っている間に共有先が変わるため、画面に反映する直前に確認する。
        main.post {
            if (!closed && generation == expectedGeneration && track === expectedTrack) event()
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

    // テクスチャと映像の縦横比が違うとEGLが端を切り取るため、レイアウトが追いつくまで最新の1枚を保持する。
    private class SizedFrames(private val events: RendererCommon.RendererEvents) : VideoSink, RendererCommon.RendererEvents by events {
        private var pending: VideoFrame? = null
        private var renderer: VideoTextureViewRenderer? = null
        private var width = 0
        private var height = 0
        private var rotation = 0
        private var closed = false

        // 描画後に届く同じ通知で、後続フレームのレイアウトを巻き戻さない。
        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) = Unit

        @Synchronized override fun onFrame(frame: VideoFrame) {
            if (closed) return
            if (width != frame.buffer.width || height != frame.buffer.height || rotation != frame.rotation) {
                width = frame.buffer.width
                height = frame.buffer.height
                rotation = frame.rotation
                renderer = null
                events.onFrameResolutionChanged(frame.rotatedWidth, frame.rotatedHeight, rotation)
            }
            renderer?.let {
                it.onFrame(frame)
                return
            }
            frame.retain()
            pending?.release()
            pending = frame
        }

        @Synchronized fun attach(view: VideoTextureViewRenderer) {
            val rotated = rotation == 90 || rotation == 270
            if (view.width != (if (rotated) height else width) || view.height != (if (rotated) width else height)) return
            renderer = view
            val frame = pending ?: return
            pending = null
            try { view.onFrame(frame) } finally { frame.release() }
        }

        @Synchronized fun detach() { renderer = null }

        @Synchronized fun close() {
            closed = true
            renderer = null
            pending?.release()
            pending = null
        }
    }
}
