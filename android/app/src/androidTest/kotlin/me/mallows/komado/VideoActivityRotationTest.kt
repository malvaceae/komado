package me.mallows.komado

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.PointF
import android.os.Build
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
import kotlin.math.abs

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
                            val received = TestHost.read<PointerClick>(channel.nextMessage().get(90, TimeUnit.SECONDS))
                            assertEquals(240.0, received.x * 320.0 / 1_000_000, 2.0)
                            assertEquals(60.0, received.y * 240.0 / 1_000_000, 2.0)
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    compose.withRestoredOrientation {
                        val desktop = hasText(context.getString(R.string.whole_screen))
                        compose.waitUntil(10_000) { compose.onAllNodes(desktop).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNode(desktop).performClick()
                        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                        compose.waitUntil(30_000) {
                            if (task.isDone) task.get()
                            compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty()
                        }
                        val video = compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        if (zoomed) tapMarkAfterRotatingZoomedVideo(scenario, video) { if (task.isDone) task.get() }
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
        compose.rotateTo(scenario, Configuration.ORIENTATION_PORTRAIT)
        compose.waitUntil(10_000) { video.fetchSemanticsNode().boundsInWindow.height > 0 }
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
        compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
        var minimumHeight = 0
        scenario.onActivity { minimumHeight = (it.resources.displayMetrics.heightPixels * 0.65).toInt() }
        compose.waitUntil(10_000) {
            video.fetchSemanticsNode().boundsInWindow.run { width > height && height >= minimumHeight }
        }
        compose.onNodeWithText(context.getString(R.string.more)).assertIsDisplayed().performClick()
        val menuItem = context.getString(R.string.zoom)
        compose.onNodeWithText(menuItem).assertIsDisplayed()
        compose.waitUntil(10_000) {
            var opened = false
            scenario.onActivity { opened = !it.hasWindowFocus() }
            opened
        }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(menuItem)).fetchSemanticsNodes().isEmpty() }
        val before = findVisibleMark(scenario, video)
        val original = video.fetchSemanticsNode().boundsInWindow
        openKeyboard(scenario, video)
        // システムバーの切り替えで映像の高さが変わると、開始済みのスワイプが中断される。
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        compose.onNodeWithText("Esc").assertIsDisplayed()
        val minimumSize = 48f * context.resources.displayMetrics.density
        compose.onNode(hasContentDescription(context.getString(R.string.back)) and hasClickAction()).assertDoesNotExist()
        for (label in listOf(R.string.applications, R.string.keyboard, R.string.trackpad, R.string.more)) {
            val description = context.getString(label)
            val button = compose.onNode((hasText(description) or hasContentDescription(description)) and hasClickAction())
            button.assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().touchBoundsInRoot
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

    private fun tapMarkAfterRotatingZoomedVideo(
        scenario: ActivityScenario<VideoActivity>,
        video: SemanticsNodeInteraction,
        checkServer: () -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        rotateToPortrait(scenario, video)
        compose.onNodeWithText(context.getString(R.string.more)).performClick()
        compose.onNodeWithText(context.getString(R.string.zoom)).performClick()
        val zoomIn = hasContentDescription(context.getString(R.string.zoom_in))
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(context.getString(R.string.zoom))).fetchSemanticsNodes().isEmpty() }
        repeat(3) { compose.onNode(zoomIn).assertIsDisplayed().performClick() }
        compose.onNode(hasContentDescription(context.getString(R.string.close_zoom_controls))).performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(zoomIn).fetchSemanticsNodes().isEmpty() }
        video.performTouchInput {
            swipe(Offset(width * 0.91f, height * 0.13f), Offset(width * 0.11f, height * 0.87f), durationMillis = 230)
        }
        fun centeredSourcePoint(point: PointF, bounds: Rect): PointF {
            val scale = minOf(bounds.width / 320, bounds.height / 240) * 3.375f
            return PointF(240 + (bounds.center.x - point.x) / scale, 60 + (bounds.center.y - point.y) / scale)
        }
        fun expectedSourceCenter(source: PointF, bounds: Rect): PointF {
            val scale = minOf(bounds.width / 320, bounds.height / 240) * 3.375f
            fun clampAxis(value: Float, videoSize: Float, viewSize: Float): Float {
                val halfVisible = viewSize / (2f * scale)
                return if (halfVisible >= videoSize / 2f) videoSize / 2f
                else value.coerceIn(halfVisible, videoSize - halfVisible)
            }
            return PointF(clampAxis(source.x, 320f, bounds.width), clampAxis(source.y, 240f, bounds.height))
        }
        val portraitMark = findVisibleMark(scenario, video).center
        val portraitBounds = video.fetchSemanticsNode().boundsInWindow
        val portrait = centeredSourcePoint(portraitMark, portraitBounds)
        assertTrue("Expected portrait pan before rotation, found $portrait", abs(portrait.x - 160f) > 40f && abs(portrait.y - 120f) > 20f)
        compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        var expected = portrait
        var center: PointF? = null
        val landscape = try {
            findVisibleMark(scenario, video) { mark, bounds ->
                val current = centeredSourcePoint(mark.center, bounds)
                expected = expectedSourceCenter(portrait, bounds)
                center = current
                bounds != portraitBounds && abs(current.x - expected.x) <= 3f && abs(current.y - expected.y) <= 3f
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Expected source center $expected (from portrait $portrait) after rotation, found $center", failure)
        }
        compose.waitUntil(5_000) {
            var focused = false
            scenario.onActivity { focused = it.hasWindowFocus() }
            focused
        }
        checkServer()
        tap(landscape.center)
    }

    private data class VideoMark(val center: PointF, val width: Float)

    private fun findVisibleMark(
        scenario: ActivityScenario<VideoActivity>,
        video: SemanticsNodeInteraction,
        matches: (VideoMark, Rect) -> Boolean = { _, _ -> true },
    ): VideoMark {
        var mark: VideoMark? = null
        var previousBounds: Rect? = null
        var stableSince = 0L
        compose.waitUntil(10_000) {
            val bounds = video.fetchSemanticsNode().boundsInWindow
            val current = findMark(scenario, bounds)
            val previous = mark
            mark = current
            val now = SystemClock.uptimeMillis()
            // 回転中はレイアウトが確定した後も映像の倍率と位置が変わる。
            if (bounds != previousBounds || previous == null || current == null ||
                abs(previous.center.x - current.center.x) > 0.5f || abs(previous.center.y - current.center.y) > 0.5f ||
                abs(previous.width - current.width) > 1f) {
                stableSince = now
            }
            previousBounds = bounds
            current != null && matches(current, bounds) && now - stableSince >= 150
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
        val image = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            automation.takeScreenshot()
        } else {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("screencap -p"))
                .use { BitmapFactory.decodeStream(it) }
        } ?: return null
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
            val side = maxX - minX + 1
            // 画面の切り替え中は同じ色の点が混じるため、正方形の目印が描画されるまで待つ。
            if (abs(count - side * side) > side * side / 10) return null
            val center = PointF((left + sumX.toFloat() / count) / scaleX, (top + sumY.toFloat() / count) / scaleY)
            return VideoMark(center, side / scaleX)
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
                compose.withRestoredOrientation {
                    scenario.onActivity { activity ->
                        original = activity
                        activity.application.registerActivityLifecycleCallbacks(callbacks)
                    }
                    compose.rotateTo(scenario, Configuration.ORIENTATION_LANDSCAPE)
                    scenario.onActivity { assertSame(original, it) }
                    assertEquals(0, stops.get())
                }
            } finally {
                scenario.onActivity { activity ->
                    activity.application.unregisterActivityLifecycleCallbacks(callbacks)
                }
            }
        }
    }

    @Test fun keyboardAndNightModeChangesKeepActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val info = context.packageManager.getActivityInfo(ComponentName(context, VideoActivity::class.java), 0)
        for (change in listOf(ActivityInfo.CONFIG_KEYBOARD, ActivityInfo.CONFIG_KEYBOARD_HIDDEN, ActivityInfo.CONFIG_NAVIGATION,
            ActivityInfo.CONFIG_TOUCHSCREEN, ActivityInfo.CONFIG_UI_MODE)) {
            assertTrue("configChanges lacks $change", info.configChanges and change == change)
        }
        // Android 9以前の夜間モードは車載・卓上モードでしか反映されない。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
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
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
        val initial = shell("cmd uimode night").substringAfter(":").trim()
        ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
            fun night(): Boolean {
                var value = false
                scenario.onActivity {
                    value = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
                }
                return value
            }
            val wasNight = night()
            try {
                scenario.onActivity { activity ->
                    original = activity
                    activity.application.registerActivityLifecycleCallbacks(callbacks)
                }
                shell("cmd uimode night ${if (wasNight) "no" else "yes"}")
                compose.waitUntil(10_000) { night() != wasNight }
                scenario.onActivity { assertSame(original, it) }
                assertEquals(0, stops.get())
            } finally {
                shell("cmd uimode night ${initial.ifEmpty { if (wasNight) "yes" else "no" }}")
                scenario.onActivity { activity ->
                    activity.application.unregisterActivityLifecycleCallbacks(callbacks)
                }
            }
        }
    }
}
