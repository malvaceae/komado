package me.mallows.komado

import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ZoomRenderingTest {
    @get:Rule val compose = createEmptyComposeRule()
    @Test fun fitsWideVideoAndMapsTouchesToVisibleEdges() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("aspect-test", source)
        val firstFrame = CountDownLatch(1)
        var renderer: RemoteVideoRenderer? = null
        var viewport: VideoViewportState? = null
        var started = false
        val origin = IntArray(2)
        var side = 0
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    renderer = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() { firstFrame.countDown() }
                        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) = Unit
                    })
                    viewport = VideoViewportState(activity)
                    val metrics = activity.resources.displayMetrics
                    side = minOf(600, metrics.widthPixels - 80, metrics.heightPixels - 80)
                    activity.setContent {
                        val density = LocalDensity.current
                        val size = with(density) { side.toDp() }
                        val margin = with(density) { 40.toDp() }
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Red)) {
                            VideoSurface(renderer, viewport!!, Modifier.offset(margin, margin).size(size))
                        }
                    }
                    renderer!!.show(track)
                }
                compose.waitUntil(10_000) { (viewport?.width ?: 0) > 0 && (viewport?.height ?: 0) > 0 }
                scenario.onActivity {
                    val view = requireNotNull(viewport)
                    assertTrue(view.setFrameSize(320, 180, 0))
                    it.findViewById<android.view.View>(android.R.id.content).getLocationOnScreen(origin)
                    origin[0] += 40; origin[1] += 40
                }
                compose.waitForIdle()
                source.capturerObserver.onCapturerStarted(true)
                started = true
                var correct = false
                for (i in 0 until 50) {
                    val buffer = JavaI420Buffer.allocate(320, 180)
                    for (y in 0 until 180) for (x in 0 until 320) {
                        buffer.dataY.put(y * buffer.strideY + x, (if (x < 80) 32 else if (x >= 240) 220 else 110).toByte())
                    }
                    for (y in 0 until 90) for (x in 0 until 160) {
                        buffer.dataU.put(y * buffer.strideU + x, 128.toByte())
                        buffer.dataV.put(y * buffer.strideV + x, 128.toByte())
                    }
                    val frame = VideoFrame(buffer, 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                    if (!firstFrame.await(100, TimeUnit.MILLISECONDS)) continue
                    val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: continue
                    val left = screenshot.getPixel(origin[0] + side / 10, origin[1] + side / 2)
                    val right = screenshot.getPixel(origin[0] + side * 9 / 10, origin[1] + side / 2)
                    val margin = screenshot.getPixel(origin[0] + side / 2, origin[1] + side / 10)
                    screenshot.recycle()
                    correct = Color.red(left) < 80 && Color.red(right) > 180 && Color.red(margin) < 50 && Color.green(margin) < 50
                    if (correct) break
                }
                assertTrue("The fitted frame or its margins were not displayed", correct)
                scenario.onActivity {
                    val mapper = TapClickMapper(ControlSequence())
                    val view = requireNotNull(viewport)
                    val left = requireNotNull(view.mapTap(side / 10f, side / 2f, 1, mapper))
                    val right = requireNotNull(view.mapTap(side * 9 / 10f, side / 2f, 1, mapper))
                    assertEquals(100_000.0, left.x.toDouble(), 2_000.0)
                    assertEquals(900_000.0, right.x.toDouble(), 2_000.0)
                    renderer!!.close(); renderer = null
                }
            }
        } finally {
            if (started) source.capturerObserver.onCapturerStopped()
            renderer?.let { instrumentation.runOnMainSync { it.close() } }
            track.dispose(); source.dispose(); factory.dispose()
        }
    }

    @Test fun scaledSurfaceIsClippedAndChangesDisplayedContent() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("synthetic", source)
        val firstFrame = CountDownLatch(1)
        var renderer: RemoteVideoRenderer? = null
        var viewport: VideoViewportState? = null
        var capturerStarted = false
        val origin = IntArray(2)
        var side = 0
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    renderer = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() { firstFrame.countDown() }
                        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) = Unit
                    })
                    viewport = VideoViewportState(activity)
                    val metrics = activity.resources.displayMetrics
                    side = minOf(320, metrics.widthPixels - 80, metrics.heightPixels - 80)
                    assertTrue("Screen too small for rendering test", side >= 80)
                    activity.setContent {
                        val density = LocalDensity.current
                        val size = with(density) { side.toDp() }
                        val margin = with(density) { 40.toDp() }
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Red)) {
                            VideoSurface(renderer, viewport!!, Modifier.offset(margin, margin).size(size))
                        }
                    }
                    renderer!!.show(track)
                }
                compose.waitUntil(10_000) { (viewport?.width ?: 0) > 0 && (viewport?.height ?: 0) > 0 }
                scenario.onActivity {
                    val view = requireNotNull(viewport)
                    assertTrue(view.setFrameSize(side * 2, side * 2, 0))
                    it.findViewById<android.view.View>(android.R.id.content).getLocationOnScreen(origin)
                    origin[0] += 40; origin[1] += 40
                }
                compose.waitForIdle()
                source.capturerObserver.onCapturerStarted(true)
                capturerStarted = true
                val width = side * 2
                val lumaRow = ByteArray(width) { x ->
                    val bright = x in width * 5 / 16..width * 9 / 20 || (x >= width / 2 && x % 2 == 0)
                    if (bright) 220.toByte() else 32.toByte()
                }
                val neutral = ByteArray(side) { 128.toByte() }
                for (i in 0 until 30) {
                    val buffer = JavaI420Buffer.allocate(width, width)
                    for (y in 0 until width) buffer.dataY.apply { position(y * buffer.strideY); put(lumaRow) }
                    for (y in 0 until side) {
                        buffer.dataU.apply { position(y * buffer.strideU); put(neutral) }
                        buffer.dataV.apply { position(y * buffer.strideV); put(neutral) }
                    }
                    val frame = VideoFrame(buffer, 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                    if (firstFrame.await(100, TimeUnit.MILLISECONDS) && i >= 5) break
                    Thread.sleep(60)
                }
                assertTrue("No synthetic frame rendered", firstFrame.await(5, TimeUnit.SECONDS))
                // Inspect only the generated test view; never save the screenshot.
                fun sample(x: Int, y: Int): Int {
                    val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("Screenshot unavailable")
                    return try { bitmap.getPixel(x, y) } finally { bitmap.recycle() }
                }
                instrumentation.waitForIdleSync()
                var before = sample(origin[0] + side / 4, origin[1] + side / 2)
                var stripe = sample(origin[0] + side * 2 / 5, origin[1] + side / 2)
                for (i in 0 until 20) {
                    if (Color.red(before) < 80 && Color.red(stripe) > 180) break
                    Thread.sleep(50)
                    before = sample(origin[0] + side / 4, origin[1] + side / 2)
                    stripe = sample(origin[0] + side * 2 / 5, origin[1] + side / 2)
                }
                scenario.onActivity { viewport!!.zoomBy(2.0) }
                instrumentation.waitForIdleSync()
                var after = before
                for (i in 0 until 20) {
                    after = sample(origin[0] + side / 4, origin[1] + side / 2)
                    if (Color.red(after) > 180) break
                    Thread.sleep(50)
                }
                val outside = sample(origin[0] - 20, origin[1] + side / 2)
                assertTrue("Original stripes were not visible", Color.red(before) < 80 && Color.red(stripe) > 180)
                assertTrue("Zoom did not expose the bright stripe", Color.red(after) > 180)
                assertTrue("Video escaped the viewport", Color.red(outside) > 180 && Color.green(outside) < 50)
                val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val contrast = try {
                    // At 2× each source pixel covers one screen pixel. A half-size intermediate texture erases these lines.
                    val start = origin[0] + side / 2 + 4
                    (start until start + 32).map { x ->
                        val y = origin[1] + side / 2
                        kotlin.math.abs(Color.red(screenshot.getPixel(x, y)) - Color.red(screenshot.getPixel(x + 1, y)))
                    }.average()
                } finally { screenshot.recycle() }
                assertTrue("Zoom lost single-pixel detail (average contrast $contrast)", contrast > 100)
                scenario.onActivity { renderer!!.close(); renderer = null }
            }
        } finally {
            if (capturerStarted) source.capturerObserver.onCapturerStopped()
            renderer?.let { instrumentation.runOnMainSync { it.close() } }
            track.dispose()
            source.dispose()
            factory.dispose()
        }
    }
}
