package me.mallows.komado

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.PointF
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer

@RunWith(AndroidJUnit4::class)
class VideoActivityRotationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun keyboardKeepsVideoVisibleAndLandscapeTapsAligned() = tapAfterRotation(zoomed = false)

    @Test fun pannedZoomKeepsTheSameVideoAreaVisibleAfterRotation() = tapAfterRotation(zoomed = true)

    private fun tapAfterRotation(zoomed: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, createFrame = ::markedFrame) { channel ->
                            val received = TestHost.read<PointerClick>(channel.nextMessage().get(45, TimeUnit.SECONDS))
                            assertEquals(240.0, received.x * 320.0 / 1_000_000, 2.0)
                            assertEquals(60.0, received.y * 240.0 / 1_000_000, 2.0)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    compose.withRestoredOrientation(scenario) {
                        val desktop = hasText(context.getString(R.string.open_desktop))
                        compose.waitUntil(10_000) { compose.onAllNodes(desktop).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(desktop).performClick()
                        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                        compose.waitUntil(30_000) {
                            if (task.isDone) task.get()
                            compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty()
                        }
                        val video = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        if (zoomed) tapMarkAfterRotatingZoomedVideo(scenario, video)
                        else {
                            checkPortraitKeyboard(scenario, video)
                            tapMarkWithLandscapeKeyboard(scenario, video)
                        }
                        task.get(10, TimeUnit.SECONDS)
                    }
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun rotateToPortrait(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction) {
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        compose.waitUntil(10_000) {
            var portrait = false
            scenario.onActivity { portrait = it.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            portrait && video.fetchSemanticsNode().boundsInWindow.height > 0
        }
    }

    private fun checkPortraitKeyboard(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction) {
        rotateToPortrait(scenario, video)
        val originalBounds = video.fetchSemanticsNode().boundsInWindow
        val before = findVisibleMark(scenario, video)
        openKeyboard(scenario, video)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val apps = compose.onNodeWithText(context.getString(R.string.applications)).fetchSemanticsNode().boundsInWindow
        assertTrue(apps.top >= video.fetchSemanticsNode().boundsInWindow.bottom)
        assertEquals(before.width, findVisibleMark(scenario, video).width, 3f)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10_000) { video.fetchSemanticsNode().boundsInWindow == originalBounds }
    }

    private fun tapMarkWithLandscapeKeyboard(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        compose.waitUntil(10_000) {
            var minimumHeight = 0
            scenario.onActivity { activity ->
                if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                    minimumHeight = (activity.resources.displayMetrics.heightPixels * 0.65).toInt()
                }
            }
            minimumHeight > 0 && video.fetchSemanticsNode().boundsInWindow.run { width > height && height >= minimumHeight }
        }
        compose.onNodeWithText(context.getString(R.string.more)).assertIsDisplayed().performClick()
        val changeTarget = context.getString(R.string.change_target)
        compose.onNodeWithText(changeTarget).assertIsDisplayed()
        compose.waitUntil(10_000) {
            var opened = false
            scenario.onActivity { opened = !it.hasWindowFocus() }
            opened
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(changeTarget)).fetchSemanticsNodes().isEmpty() }
        val before = findVisibleMark(scenario, video)
        val original = video.fetchSemanticsNode().boundsInWindow
        openKeyboard(scenario, video)
        // システムバーの切り替えで映像の高さが変わると、開始済みのスワイプが中断される。
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        compose.onNodeWithText("Esc").assertIsDisplayed()
        val minimumSize = 48f * context.resources.displayMetrics.density
        for (label in listOf(R.string.back, R.string.applications, R.string.keyboard, R.string.trackpad, R.string.more)) {
            val description = context.getString(label)
            val button = compose.onNode((hasText(description) or hasContentDescription(description)) and hasClickAction())
            button.assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().boundsInWindow
            assertTrue(
                "「$description」の操作領域が小さすぎます ($bounds)",
                bounds.width >= minimumSize && bounds.height >= minimumSize,
            )
        }
        val visible = video.fetchSemanticsNode().boundsInWindow
        assertTrue(visible.width >= original.width)
        val offset = original.center.y - before.center.y
        val steps = kotlin.math.ceil(offset / (visible.height * 0.65f)).toInt().coerceAtLeast(1)
        repeat(steps) {
            video.performTouchInput {
                val delta = Offset(0f, offset / steps / 2)
                swipe(center - delta, center + delta, durationMillis = 200)
            }
        }
        val mark = findVisibleMark(scenario, video)
        assertEquals(before.width, mark.width, 3f)
        tap(mark.center)
    }

    private fun tapMarkAfterRotatingZoomedVideo(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        rotateToPortrait(scenario, video)
        compose.onNodeWithText(context.getString(R.string.more)).performClick()
        val zoom = compose.onNodeWithText(context.getString(R.string.zoom_in))
        repeat(3) { zoom.performClick() }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(context.getString(R.string.zoom_in))).fetchSemanticsNodes().isEmpty() }
        video.performTouchInput {
            swipe(Offset(width * 0.91f, height * 0.13f), Offset(width * 0.11f, height * 0.87f), durationMillis = 230)
        }
        fun centeredSourcePoint(point: PointF, bounds: Rect): PointF {
            val scale = minOf(bounds.width / 320, bounds.height / 240) * 3.375f
            return PointF(240 + (bounds.center.x - point.x) / scale, 60 + (bounds.center.y - point.y) / scale)
        }
        val portraitMark = findVisibleMark(scenario, video).center
        val portraitBounds = video.fetchSemanticsNode().boundsInWindow
        val portrait = centeredSourcePoint(portraitMark, portraitBounds)
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        var landscape: PointF? = null
        var center: PointF? = null
        var previousBounds: Rect? = null
        var stableSince = 0L
        try {
            compose.waitUntil(10_000) {
                var rotated = false
                scenario.onActivity { rotated = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                if (!rotated) return@waitUntil false
                val bounds = video.fetchSemanticsNode().boundsInWindow
                val mark = if (bounds != portraitBounds) findMark(scenario, bounds)?.center else null
                val previousMark = landscape
                val boundsChanged = bounds != previousBounds
                previousBounds = bounds
                landscape = mark
                if (mark == null) return@waitUntil false
                val now = SystemClock.uptimeMillis()
                if (boundsChanged || previousMark == null || kotlin.math.abs(previousMark.x - mark.x) > 0.5f ||
                    kotlin.math.abs(previousMark.y - mark.y) > 0.5f) {
                    stableSince = now
                }
                val current = centeredSourcePoint(mark, bounds)
                center = current
                // 回転アニメーション中の画像では、目印と入力先の位置が一致しない。
                now - stableSince >= 150 && kotlin.math.abs(current.x - portrait.x) <= 3f &&
                    kotlin.math.abs(current.y - portrait.y) <= 3f
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Expected the same source center $portrait after rotation, found $center", failure)
        }
        tap(requireNotNull(landscape))
    }

    private data class VideoMark(val center: PointF, val width: Float)

    private fun findVisibleMark(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction): VideoMark {
        var mark: VideoMark? = null
        compose.waitUntil(10_000) {
            mark = findMark(scenario, video.fetchSemanticsNode().boundsInWindow)
            mark != null
        }
        return requireNotNull(mark)
    }

    private fun tap(point: PointF) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
    }

    private fun openKeyboard(scenario: ActivityScenario<VideoActivity>, video: SemanticsNodeInteraction) {
        val initialHeight = video.fetchSemanticsNode().boundsInWindow.height
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.keyboard)).performClick()
        compose.waitUntil(10_000) {
            var keyboardFocused = false
            scenario.onActivity {
                keyboardFocused = isImeVisible(it) && it.window.decorView.findFocus() is RemoteKeyboardView
            }
            val height = video.fetchSemanticsNode().boundsInWindow.height
            keyboardFocused && height > 0 && height < initialHeight
        }
    }

    private fun isImeVisible(activity: VideoActivity): Boolean {
        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)
        return (insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0) > 0
    }

    private fun markedFrame(width: Int, height: Int): JavaI420Buffer {
        val frame = JavaI420Buffer.allocate(width, height)
        val left = width * 3 / 4 - 16
        val top = height / 4 - 16
        val markX = left until left + 32
        val markY = top until top + 32
        val luma = frame.dataY
        for (y in 0 until height) for (x in 0 until width) {
            luma.put(y * frame.strideY + x, if (x in markX && y in markY) 110 else 16)
        }
        val u = frame.dataU
        val v = frame.dataV
        for (y in 0 until height / 2) for (x in 0 until width / 2) {
            val mark = x * 2 in markX && y * 2 in markY
            u.put(y * frame.strideU + x, (if (mark) 212 else 128).toByte())
            v.put(y * frame.strideV + x, (if (mark) 235 else 128).toByte())
        }
        return frame
    }

    private fun findMark(scenario: ActivityScenario<VideoActivity>, bounds: Rect): VideoMark? {
        val displaySize = Point()
        scenario.onActivity {
            @Suppress("DEPRECATION")
            it.windowManager.defaultDisplay.getRealSize(displaySize)
        }
        if (displaySize.x <= 0 || displaySize.y <= 0) return null
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // API 26では `takeScreenshot()` の切り出し位置が横向きの表示とずれる。
        val image = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("screencap -p"))
            .use { BitmapFactory.decodeStream(it) } ?: return null
        try {
            val scaleX = image.width.toFloat() / displaySize.x
            val scaleY = image.height.toFloat() / displaySize.y
            val left = (bounds.left * scaleX).toInt().coerceAtLeast(0)
            val top = (bounds.top * scaleY).toInt().coerceAtLeast(0)
            val width = minOf(image.width, (bounds.right * scaleX).toInt()) - left
            val height = minOf(image.height, (bounds.bottom * scaleY).toInt()) - top
            if (width <= 0 || height <= 0) return null
            val pixels = IntArray(width * height)
            image.getPixels(pixels, 0, width, left, top, width, height)
            var count = 0
            var minX = width
            var maxX = 0
            var sumX = 0L
            var sumY = 0L
            for (i in pixels.indices) {
                val rgb = pixels[i]
                if (Color.red(rgb) < 180 || Color.blue(rgb) < 180 || Color.green(rgb) > 80) continue
                val x = i % width
                val y = i / width
                // 端で切れた目印の重心は、映像内の中心と一致しない。
                if (x == 0 || x == width - 1 || y == 0 || y == height - 1) return null
                count++
                minX = minOf(minX, x)
                maxX = maxOf(maxX, x)
                sumX += x
                sumY += y
            }
            if (count == 0) return null
            val center = PointF((left + sumX.toFloat() / count) / scaleX, (top + sumY.toFloat() / count) / scaleY)
            return VideoMark(center, (maxX - minX + 1) / scaleX)
        } finally { image.recycle() }
    }

    @Test fun rotationKeepsActivityAndDoesNotStopIt() {
        var original: Activity? = null
        val stops = AtomicInteger()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(activity: Activity) { if (activity === original) stops.incrementAndGet() }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
            try {
                compose.withRestoredOrientation(scenario) {
                    scenario.onActivity { activity ->
                        original = activity
                        activity.application.registerActivityLifecycleCallbacks(callbacks)
                        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    var landscape = false
                    while (!landscape && System.nanoTime() < deadline) {
                        scenario.onActivity { activity ->
                            assertSame(original, activity)
                            landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                        }
                        if (!landscape) Thread.sleep(50)
                    }
                    assertTrue("Landscape configuration was not applied", landscape)
                    assertEquals(0, stops.get())
                }
            } finally {
                scenario.onActivity { activity ->
                    activity.application.unregisterActivityLifecycleCallbacks(callbacks)
                }
            }
        }
    }
}
