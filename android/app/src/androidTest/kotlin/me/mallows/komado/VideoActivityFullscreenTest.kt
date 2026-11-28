package me.mallows.komado

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class VideoActivityFullscreenTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lastFrameRemainsVisibleWhenFullscreenChangesWithoutNewFrames() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("still-frame", source)
        val rendered = CountDownLatch(1)
        var started = false
        try {
            ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
                waitFor { var ready = false; scenario.onActivity { ready = find(it.window.decorView, ZoomableVideoView::class.java) != null }; ready }
                scenario.onActivity { activity ->
                    val viewport = requireNotNull(find(activity.window.decorView, ZoomableVideoView::class.java))
                    val renderer = RemoteVideoRenderer(activity)
                    viewport.removeAllViews()
                    viewport.addView(renderer.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                    field(activity, "renderer").set(activity, renderer)
                    field(activity, "active").setBoolean(activity, true)
                    field(activity, "firstFrameShown").setBoolean(activity, true)
                    activity.javaClass.getDeclaredMethod("updateControlAvailability").apply { isAccessible = true }.invoke(activity)
                    viewport.setFrameSize(320, 240, 0)
                    renderer.view.addFrameListener({ rendered.countDown() }, 0f)
                    renderer.show(track)
                }
                source.capturerObserver.onCapturerStarted(true)
                started = true
                fun visible(): Boolean {
                    val origin = IntArray(2)
                    var x = 0; var y = 0
                    scenario.onActivity { activity ->
                        val view = requireNotNull(find(activity.window.decorView, ZoomableVideoView::class.java))
                        view.getLocationOnScreen(origin)
                        x = origin[0] + view.width / 2; y = origin[1] + view.height / 2
                    }
                    val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return false
                    return try {
                        if (x !in 0 until screenshot.width || y !in 0 until screenshot.height) false else {
                            val pixel = screenshot.getPixel(x, y)
                            Color.red(pixel) > 150 && Color.red(pixel) > Color.blue(pixel) + 40
                        }
                    } finally { screenshot.recycle() }
                }
                var firstFrameVisible = false
                for (i in 0 until 50) {
                    val buffer = JavaI420Buffer.allocate(320, 240)
                    for (index in 0 until buffer.dataY.capacity()) buffer.dataY.put(index, 100.toByte())
                    for (index in 0 until buffer.dataU.capacity()) buffer.dataU.put(index, 90.toByte())
                    for (index in 0 until buffer.dataV.capacity()) buffer.dataV.put(index, 220.toByte())
                    val frame = VideoFrame(buffer, 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                    Thread.sleep(100)
                    if (rendered.await(100, TimeUnit.MILLISECONDS) && visible()) { firstFrameVisible = true; break }
                }
                assertTrue("The test frame was not displayed", firstFrameVisible)
                var originalHeight = 0
                scenario.onActivity { originalHeight = requireNotNull(find(it.window.decorView, ZoomableVideoView::class.java)).height }
                enterFullscreen()
                waitFor { var expanded = false; scenario.onActivity { expanded = requireNotNull(find(it.window.decorView, ZoomableVideoView::class.java)).height > originalHeight }; expanded }
                waitFor { visible() }
                compose.onNodeWithText("全画面を終了").assertIsDisplayed().performClick()
                compose.waitForIdle()
                waitFor { var restored = false; scenario.onActivity { restored = requireNotNull(find(it.window.decorView, ZoomableVideoView::class.java)).height == originalHeight }; restored }
                waitFor { visible() }
                scenario.onActivity { (field(it, "renderer").get(it) as RemoteVideoRenderer).show(null) }
            }
        } finally {
            if (started) source.capturerObserver.onCapturerStopped()
            track.dispose(); source.dispose(); factory.dispose()
        }
    }

    @Test fun fullscreenExpandsVideoAndCanBeExitedAfterRotation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.CONTROL_MODE, true)
        ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    field(activity, "active").setBoolean(activity, true)
                    field(activity, "firstFrameShown").setBoolean(activity, true)
                    field(activity, "captureRevision").set(activity, 1L)
                    activity.javaClass.getDeclaredMethod("updateControlAvailability").apply { isAccessible = true }.invoke(activity)
                }
                var height = 0
                waitFor { var ready = false; scenario.onActivity { height = find(it.window.decorView, ZoomableVideoView::class.java)?.height ?: 0; ready = height > 0 }; ready }
                enterFullscreen()
                waitFor {
                    var expanded = false
                    scenario.onActivity { activity ->
                        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        expanded = (find(activity.window.decorView, ZoomableVideoView::class.java)?.height ?: 0) > height &&
                            insets != null && !insets.isVisible(WindowInsetsCompat.Type.statusBars()) && !insets.isVisible(WindowInsetsCompat.Type.navigationBars())
                    }
                    expanded
                }
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                waitFor { var landscape = false; scenario.onActivity { landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }; landscape }
                compose.onNodeWithText("全画面を終了").assertIsDisplayed()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
                compose.onNodeWithText("その他").assertIsDisplayed()
            } finally {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            }
        }
    }

    @Test fun failedConnectionLeavesFullscreenAndShowsError() {
        ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                field(activity, "active").setBoolean(activity, true)
                field(activity, "firstFrameShown").setBoolean(activity, true)
                activity.javaClass.getDeclaredMethod("updateControlAvailability").apply { isAccessible = true }.invoke(activity)
            }
            enterFullscreen()
            scenario.onActivity { activity ->
                activity.javaClass.getDeclaredMethod("stopSession", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, true)
            }
            compose.onNodeWithText("全画面を終了").assertDoesNotExist()
            compose.onNodeWithText("画面への接続が終了しました。再接続するには接続先から画面を開いてください。").assertIsDisplayed()
        }
    }

    private fun enterFullscreen() {
        compose.onNodeWithText("その他").performClick()
        compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).performScrollToNode(hasText("全画面表示"))
        compose.onNodeWithText("全画面表示").performClick()
        compose.waitForIdle()
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(50)
        assertTrue("Expected layout did not appear", condition())
    }
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun <T : View> find(view: View, type: Class<T>): T? {
        if (type.isInstance(view)) return type.cast(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i), type)?.let { return it }
        return null
    }
}
