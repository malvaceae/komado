package me.mallows.komado

import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import io.getstream.webrtc.android.compose.VideoRenderer
import io.getstream.webrtc.android.compose.VideoScalingType

@RunWith(AndroidJUnit4::class)
class ComposeVideoRenderingTest {
    @Test fun scalesAndClipsWebRtcSurface() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("compose-surface-test", source)
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val frames = AtomicInteger()
        val scale = mutableFloatStateOf(1f)
        val generation = mutableIntStateOf(0)
        val egl = EglBase.create()
        var started = false
        var side = 0
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val events = object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() {
                            if (frames.getAndIncrement() == 0) first.countDown() else second.countDown()
                        }
                        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) = Unit
                    }
                    val metrics = activity.resources.displayMetrics
                    side = minOf(600, metrics.widthPixels - 80, metrics.heightPixels - 80)
                    activity.setContent {
                        val density = LocalDensity.current
                        val sideDp = with(density) { side.toDp() }
                        val marginDp = with(density) { 40.toDp() }
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Red)) {
                            Box(Modifier.offset(marginDp, marginDp).size(sideDp).clipToBounds().background(androidx.compose.ui.graphics.Color.Black)) {
                                key(generation.intValue) {
                                    VideoRenderer(videoTrack = track, eglBaseContext = egl.eglBaseContext,
                                        videoScalingType = VideoScalingType.SCALE_ASPECT_FIT, rendererEvents = events,
                                        modifier = Modifier.fillMaxSize().graphicsLayer {
                                            scaleX = scale.floatValue
                                            scaleY = scale.floatValue
                                        })
                                }
                            }
                        }
                    }
                }
                instrumentation.waitForIdleSync()
                source.capturerObserver.onCapturerStarted(true)
                started = true
                fun sendFrame() {
                    val buffer = JavaI420Buffer.allocate(320, 320)
                    for (y in 0 until 320) for (x in 0 until 320) buffer.dataY.put(y * buffer.strideY + x, if (x in 100..144) 220.toByte() else 32.toByte())
                    for (y in 0 until 160) for (x in 0 until 160) {
                        buffer.dataU.put(y * buffer.strideU + x, 128.toByte())
                        buffer.dataV.put(y * buffer.strideV + x, 128.toByte())
                    }
                    val frame = VideoFrame(buffer, 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                }
                for (i in 0 until 30) {
                    sendFrame()
                    if (first.await(100, TimeUnit.MILLISECONDS)) break
                }
                assertTrue("No frame rendered", first.await(5, TimeUnit.SECONDS))
                fun sample(x: Int, y: Int): Int {
                    val image = instrumentation.uiAutomation.takeScreenshot() ?: throw AssertionError("No screenshot")
                    return try { image.getPixel(x, y) } finally { image.recycle() }
                }
                instrumentation.waitForIdleSync()
                val decor = IntArray(2)
                scenario.onActivity { it.findViewById<android.view.View>(android.R.id.content).getLocationOnScreen(decor) }
                val originX = decor[0] + 40
                val originY = decor[1] + 40
                var originalStripe = sample(originX + side * 2 / 5, originY + side / 2)
                var before = sample(originX + side / 4, originY + side / 2)
                for (i in 0 until 20) {
                    if (Color.red(before) < 80 && Color.red(originalStripe) > 180) break
                    sendFrame()
                    Thread.sleep(50)
                    before = sample(originX + side / 4, originY + side / 2)
                    originalStripe = sample(originX + side * 2 / 5, originY + side / 2)
                }
                scenario.onActivity { scale.floatValue = 2f }
                instrumentation.waitForIdleSync()
                var after = before
                for (i in 0 until 20) {
                    after = sample(originX + side / 4, originY + side / 2)
                    if (Color.red(after) > 180) break
                    Thread.sleep(50)
                }
                val outside = sample(originX - 20, originY + side / 2)
                assertTrue("Initial generated frame mismatch: dark=${Color.red(before)}, stripe=${Color.red(originalStripe)}", Color.red(before) < 80 && Color.red(originalStripe) > 180)
                assertTrue("Compose transform did not scale the surface: red=${Color.red(after)}", Color.red(after) > 180)
                assertTrue("Surface was not clipped: red=${Color.red(outside)}, green=${Color.green(outside)}", Color.red(outside) > 180 && Color.green(outside) < 50)
                scenario.onActivity { generation.intValue++; scale.floatValue = 1f }
                instrumentation.waitForIdleSync()
                var afterReset = 0
                for (i in 0 until 30) {
                    sendFrame()
                    second.await(100, TimeUnit.MILLISECONDS)
                    afterReset = sample(originX + side * 2 / 5, originY + side / 2)
                    if (second.count == 0L && Color.red(afterReset) > 180) break
                }
                assertTrue("Video did not return after replacing the renderer", second.count == 0L && Color.red(afterReset) > 180)
            }
        } finally {
            if (started) source.capturerObserver.onCapturerStopped()
            egl.release()
            track.dispose(); source.dispose(); factory.dispose()
        }
    }
}
