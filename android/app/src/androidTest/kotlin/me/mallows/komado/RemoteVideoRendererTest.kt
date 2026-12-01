package me.mallows.komado

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class RemoteVideoRendererTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun queuedEventsFromPreviousVideoAreDiscarded() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val main = Handler(Looper.getMainLooper())
        val received = mutableListOf<String>()
        lateinit var renderer: RemoteVideoRenderer
        fun record(event: String) {
            if (Looper.myLooper() == main.looper) received.add(event)
            else main.post { received.add(event) }
        }
        instrumentation.runOnMainSync {
            renderer = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() = record("first frame")
                override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) =
                    record("$width×$height at $rotation")
            })
        }
        val videoThread = Executors.newSingleThreadExecutor()
        try {
            instrumentation.runOnMainSync {
                val previous = renderer.eventsFor(renderer.generation)
                videoThread.submit {
                    previous.onFirstFrameRendered()
                    previous.onFrameResolutionChanged(320, 240, 0)
                }.get(5, TimeUnit.SECONDS)
                renderer.reset()
                val current = renderer.eventsFor(renderer.generation)
                videoThread.submit {
                    current.onFirstFrameRendered()
                    current.onFrameResolutionChanged(480, 640, 90)
                }.get(5, TimeUnit.SECONDS)
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertEquals(listOf("first frame", "640×480 at 90"), received)
            }
        } finally {
            videoThread.shutdownNow()
            instrumentation.runOnMainSync { renderer.close() }
        }
    }

    @Test
    fun rendersGeneratedFrameAndReleasesResources() {
        val firstFrame = CountDownLatch(1)
        val nextFrame = CountDownLatch(1)
        val rotatedFrame = CountDownLatch(1)
        val rendered = AtomicInteger()
        val factory = MediaFactory.create(InstrumentationRegistry.getInstrumentation().targetContext)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("test", source)
        var renderer: RemoteVideoRenderer? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    renderer = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() {
                            if (rendered.getAndIncrement() == 0) firstFrame.countDown() else nextFrame.countDown()
                        }
                        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                            if (rotation == 90 && width == 320 && height == 240) rotatedFrame.countDown()
                        }
                    })
                    val viewport = VideoViewportState(activity)
                    viewport.setFrameSize(320, 240, 0)
                    activity.setContent { VideoSurface(renderer, viewport, Modifier.fillMaxSize()) }
                    renderer!!.show(track)
                }
                compose.waitUntil(10_000) {
                    var created = false
                    scenario.onActivity {
                        val field = RemoteVideoRenderer::class.java.getDeclaredField("view").apply { isAccessible = true }
                        created = field.get(renderer) != null
                    }
                    created
                }
                try {
                    source.capturerObserver.onCapturerStarted(true)
                    fun sendFrame(u: Int, v: Int, rotation: Int = 0) {
                        val buffer = JavaI420Buffer.allocate(320, 240)
                        for (index in 0 until buffer.dataY.capacity()) buffer.dataY.put(index, 70.toByte())
                        for (index in 0 until buffer.dataU.capacity()) buffer.dataU.put(index, u.toByte())
                        for (index in 0 until buffer.dataV.capacity()) buffer.dataV.put(index, v.toByte())
                        val frame = VideoFrame(buffer, rotation, System.nanoTime())
                        try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                    }
                    for (i in 0 until 30) {
                        sendFrame(220, 110)
                        if (firstFrame.await(100, TimeUnit.MILLISECONDS)) break
                    }
                    assertTrue("No frame was rendered", firstFrame.await(5, TimeUnit.SECONDS))
                    var previousView: Any? = null
                    scenario.onActivity {
                        val field = RemoteVideoRenderer::class.java.getDeclaredField("view").apply { isAccessible = true }
                        previousView = field.get(renderer)
                        renderer!!.reset()
                        renderer!!.show(track)
                    }
                    compose.waitUntil(10_000) {
                        var changed = false
                        scenario.onActivity {
                            val field = RemoteVideoRenderer::class.java.getDeclaredField("view").apply { isAccessible = true }
                            val current = field.get(renderer)
                            changed = current != null && current !== previousView
                        }
                        changed
                    }
                    for (i in 0 until 30) {
                        sendFrame(90, 220)
                        if (nextFrame.await(100, TimeUnit.MILLISECONDS)) break
                    }
                    assertTrue("No frame was rendered after switching", nextFrame.await(5, TimeUnit.SECONDS))
                    var redVisible = false
                    repeat(30) {
                        if (!redVisible) {
                            sendFrame(90, 220)
                            Thread.sleep(100)
                            val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                            if (screenshot != null) {
                                val pixel = screenshot.getPixel(screenshot.width / 2, screenshot.height / 2)
                                redVisible = Color.red(pixel) > 100 && Color.red(pixel) > Color.blue(pixel) + 40
                                screenshot.recycle()
                            }
                        }
                    }
                    assertTrue("New video was not visible after switching", redVisible)
                    for (i in 0 until 30) {
                        sendFrame(90, 220, 90)
                        if (rotatedFrame.await(100, TimeUnit.MILLISECONDS)) break
                    }
                    assertTrue("Rotated video dimensions were not reported correctly", rotatedFrame.await(5, TimeUnit.SECONDS))
                } finally {
                    source.capturerObserver.onCapturerStopped()
                    scenario.onActivity {
                        renderer!!.show(null)
                        renderer!!.close()
                        renderer!!.close()
                    }
                    compose.waitUntil(10_000) {
                        var released = false
                        scenario.onActivity {
                            val field = RemoteVideoRenderer::class.java.getDeclaredField("eglReleased").apply { isAccessible = true }
                            released = field.getBoolean(renderer)
                        }
                        released
                    }
                    scenario.onActivity { renderer = null }
                }
            }
        } finally {
            track.dispose()
            source.dispose()
            factory.dispose()
        }
    }
}
