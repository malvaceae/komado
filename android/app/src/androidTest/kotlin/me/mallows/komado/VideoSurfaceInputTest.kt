package me.mallows.komado

import android.content.res.Configuration
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.ScrollWheel
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerDrag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.JavaI420Buffer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class VideoSurfaceInputTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val label = "映像操作テスト"

    private fun withSurface(block: (VideoViewportState) -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewport: VideoViewportState
            scenario.onActivity { activity ->
                viewport = VideoViewportState(activity).apply { contentDescription = label }
                activity.setContent { VideoSurface(null, viewport, Modifier.size(300.dp)) }
            }
            compose.waitUntil(10_000) { viewport.width > 0 && viewport.height > 0 }
            compose.runOnIdle { assertTrue(viewport.setFrameSize(800, 400, 0)) }
            block(viewport)
        }
    }

    @Test fun changingDensityKeepsTheZoomAndUpdatesThePanDistance() = withSurface { viewport ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.runOnIdle {
            viewport.zoomBy(2.0)
            for (dpi in listOf(160, 320)) {
                viewport.updateDensity(context.createConfigurationContext(Configuration().apply { densityDpi = dpi }))
                assertTrue(viewport.panKey(KeyEvent.KEYCODE_DPAD_RIGHT))
                assertEquals(-48f * dpi / 160f, viewport.videoPanX, 0.01f)
                assertTrue(viewport.panKey(KeyEvent.KEYCODE_DPAD_LEFT))
                assertEquals(0f, viewport.videoPanX, 0.01f)
                assertEquals(2f, viewport.videoScale, 0f)
            }
        }
    }

    @Test fun resizedCaptureKeepsZoomAndRequiresNewFrameCoordinates() = withSurface { viewport ->
        compose.runOnIdle {
            val mapper = TapClickMapper()
            val x = viewport.width / 2f
            val y = viewport.height / 2f
            viewport.zoomBy(2.0)
            viewport.clearFrame()
            assertNull(viewport.mapTap(x, y, 1, mapper))
            assertTrue(viewport.setFrameSize(400, 800, 0))
            assertEquals(2f, viewport.videoScale, 0f)
            assertNotNull(viewport.mapTap(x, y, 1, mapper))
        }
    }

    @Test fun tapsLongPressDragAndCancellation() = withSurface { viewport ->
        val calls = mutableListOf<String>()
        val phases = mutableListOf<PointerDrag.Phase>()
        compose.runOnIdle {
            viewport.onVideoTap = { _, _ -> calls.add("single") }
            viewport.onVideoDoubleTap = { _, _ -> calls.add("double") }
            viewport.onVideoLongPress = { _, _ -> calls.add("long") }
            viewport.onVideoDrag = { phase, _, _ -> phases.add(phase); true }
        }
        compose.onNodeWithContentDescription(label).performTouchInput { doubleClick(center) }
        compose.runOnIdle { assertEquals(listOf("single", "double"), calls) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            up()
        }
        compose.runOnIdle { assertEquals(listOf("single", "double", "long"), calls) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(80f, 0f))
            up()
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(80f, 0f))
            cancel()
        }
        compose.runOnIdle {
            assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END,
                PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), phases)
            assertEquals(3, calls.size)
        }
    }

    @Test fun cancelledTouchDoesNotClick() = withSurface { viewport ->
        val calls = mutableListOf<String>()
        compose.runOnIdle {
            viewport.onVideoTap = { _, _ -> calls.add("single") }
            viewport.onVideoLongPress = { _, _ -> calls.add("long") }
        }
        compose.onNodeWithContentDescription(label).performTouchInput { down(center); cancel() }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            cancel()
        }
        compose.runOnIdle { assertTrue("Cancelled touches must not produce clicks", calls.isEmpty()) }
        compose.onNodeWithContentDescription(label).performTouchInput { down(center); up() }
        compose.runOnIdle { assertEquals(listOf("single"), calls) }
    }

    @Test fun draggingAcrossVideoPaddingKeepsTheButtonPressed() = withSurface { viewport ->
        val mapper = TapClickMapper()
        val events = mutableListOf<Pair<PointerDrag.Phase, PointerClick>>()
        compose.runOnIdle {
            viewport.onVideoDrag = { phase, x, y ->
                val click = viewport.mapTap(x, y, 1, mapper)
                if (click != null) events.add(phase to click)
                click != null
            }
        }
        val video = compose.onNodeWithContentDescription(label)
        video.performTouchInput {
            val padding = Offset(center.x, center.y * 1.9f)
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(60f, 0f))
            moveTo(padding)
            moveTo(center)
            moveTo(padding)
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.MOVE,
                PointerDrag.Phase.MOVE, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), events.map { it.first })
            assertEquals(listOf(500_000, 500_000, 999_999, 500_000, 999_999, 999_999), events.map { it.second.y })
        }
    }

    @Test fun quickTapsOnDifferentVideoTargetsAreSeparateClicks() = withSurface { viewport ->
        val clicks = mutableListOf<Int>()
        compose.runOnIdle {
            viewport.onVideoTap = { _, _ -> clicks.add(1) }
            viewport.onVideoDoubleTap = { _, _ -> clicks.add(2) }
        }
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            up()
            advanceEventTime(60)
            down(center + Offset(40 * density, 0f))
            up()
            advanceEventTime(60)
            down(center + Offset(43 * density, 0f))
            up()
        }
        compose.runOnIdle { assertEquals(listOf(1, 1, 2), clicks) }
    }

    @Test fun trackpadDoubleClickUsesTheCursorPosition() = withSurface { viewport ->
        val clicks = mutableListOf<Pair<Int, Offset>>()
        compose.runOnIdle {
            viewport.onVideoTap = { x, y -> clicks.add(1 to Offset(x, y)) }
            viewport.onVideoDoubleTap = { x, y -> clicks.add(2 to Offset(x, y)) }
            viewport.setTrackpadMode(true)
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center - Offset(width / 4f, 0f))
            up()
            advanceEventTime(60)
            down(center + Offset(width / 4f, 0f))
            up()
        }
        compose.runOnIdle {
            val cursor = requireNotNull(viewport.cursor)
            assertEquals(listOf(1 to cursor, 2 to cursor), clicks)
        }
    }

    @Test fun resizingTheViewportCancelsInputStartedInItsPreviousSize() {
        val height = mutableStateOf(300.dp)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewport: VideoViewportState
            val clicks = mutableListOf<Offset>()
            val drag = mutableListOf<Pair<PointerDrag.Phase, Int>>()
            scenario.onActivity { activity ->
                viewport = VideoViewportState(activity).apply {
                    contentDescription = label
                    onVideoTap = { x, y -> clicks.add(Offset(x, y)) }
                    onVideoDrag = { phase, _, _ -> drag.add(phase to this.height); true }
                }
                activity.setContent { VideoSurface(null, viewport, Modifier.size(300.dp, height.value)) }
            }
            compose.waitUntil(10_000) { viewport.height > 0 }
            compose.runOnIdle { assertTrue(viewport.setFrameSize(800, 400, 0)) }
            val video = compose.onNodeWithContentDescription(label)
            video.performTouchInput { down(center) }
            val originalHeight = viewport.height
            compose.runOnIdle { height.value = 220.dp }
            compose.waitUntil(5_000) { viewport.height < originalHeight }
            video.performTouchInput { up() }
            compose.runOnIdle { assertTrue(clicks.isEmpty()) }

            val dragHeight = viewport.height
            video.performTouchInput {
                down(center)
                advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
                moveTo(center + Offset(80f, 0f))
            }
            compose.runOnIdle { height.value = 260.dp }
            compose.waitUntil(5_000) { viewport.height > dragHeight }
            video.performTouchInput { up() }
            compose.runOnIdle {
                assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), drag.map { it.first })
                assertEquals(dragHeight, drag.last().second)
            }
            video.performTouchInput { down(center); up() }
            compose.runOnIdle { assertEquals(1, clicks.size) }
        }
    }

    @Test fun keyboardKeepsTheTappedFieldAndItsInputCoordinatesVisible() = withSurface { viewport ->
        val mapper = TapClickMapper()
        var taps = 0
        compose.runOnIdle { viewport.onVideoTap = { _, _ -> taps++ } }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(Offset(center.x, height * 0.7f))
            up()
        }
        compose.runOnIdle {
            val size = viewport.fitSize
            val x = size.width / 2f
            val y = size.height * 0.7f
            val before = requireNotNull(viewport.mapTap(x, y, 1, mapper))
            viewport.setSize(size.width, size.height / 3, size)
            val shownY = viewport.height / 2f + y - size.height / 2f + viewport.videoPanY
            assertTrue(shownY in 0f..viewport.height.toFloat())
            val after = requireNotNull(viewport.mapTap(x, shownY, 1, mapper))
            assertEquals(before.y.toDouble(), after.y.toDouble(), 1.0)
            assertEquals(1, taps)
            assertTrue(viewport.panKey(KeyEvent.KEYCODE_DPAD_UP))
            viewport.setSize(size.width, size.height)
            assertEquals(1f, viewport.videoScale)
            assertEquals(0f, viewport.videoPanY)
        }
    }

    @Test fun movingZoomedVideoWithTheKeyboardCancelsInputAtTheOriginalPosition() = withSurface { viewport ->
        var taps = 0
        val drag = mutableListOf<Pair<PointerDrag.Phase, PointerClick>>()
        val mapper = TapClickMapper()
        compose.runOnIdle {
            viewport.zoomBy(2.0)
            viewport.onVideoTap = { _, _ -> taps++ }
            viewport.onVideoDrag = { phase, x, y ->
                drag.add(phase to requireNotNull(viewport.mapTap(x, y, 1, mapper)))
                true
            }
        }
        val video = compose.onNodeWithContentDescription(label)
        video.performSemanticsAction(SemanticsActions.RequestFocus)
        video.performTouchInput { down(center) }
        video.performKeyInput { pressKey(Key.DirectionRight) }
        compose.runOnIdle { assertTrue(viewport.videoPanX < 0) }
        video.performTouchInput { up() }

        video.performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(80f, 0f))
        }
        video.performKeyInput { pressKey(Key.DirectionLeft) }
        val dragAfterPan = compose.runOnIdle { drag.toList() }
        video.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(0, taps)
            assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), dragAfterPan.map { it.first })
            assertEquals(dragAfterPan[1].second.x, dragAfterPan[2].second.x)
            assertEquals(dragAfterPan[1].second.y, dragAfterPan[2].second.y)
            assertEquals(dragAfterPan, drag)
        }
    }

    @Test @SdkSuppress(minSdkVersion = 33) fun cancelledPointerDoesNotContinuePanning() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var viewport: VideoViewportState
            scenario.onActivity { activity ->
                viewport = VideoViewportState(activity).apply { contentDescription = label }
                activity.setContent { VideoSurface(null, viewport, Modifier.size(300.dp)) }
            }
            compose.waitUntil(10_000) { viewport.width > 0 && viewport.height > 0 }
            val bounds = compose.onNodeWithContentDescription(label).getUnclippedBoundsInRoot()
            scenario.onActivity { activity ->
                viewport.setFrameSize(800, 400, 0)
                viewport.zoomBy(2.0)
                val density = activity.resources.displayMetrics.density
                val origin = IntArray(2)
                activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(origin)
                val x = origin[0] + bounds.left.value * density + viewport.width / 2f
                val y = origin[1] + bounds.top.value * density + viewport.height / 2f
                val properties = Array(2) { index -> MotionEvent.PointerProperties().apply {
                    id = index
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                } }
                val coordinates = Array(2) { index -> MotionEvent.PointerCoords().apply {
                    this.x = x + index * 60f
                    this.y = y
                    pressure = 1f
                    size = 1f
                } }
                val downTime = SystemClock.uptimeMillis()
                fun dispatch(action: Int, count: Int, flags: Int = 0) {
                    val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, count, properties,
                        coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                dispatch(MotionEvent.ACTION_DOWN, 1)
                dispatch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
                dispatch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, MotionEvent.FLAG_CANCELED)
                coordinates[0].x += 80f
                dispatch(MotionEvent.ACTION_MOVE, 1)
                dispatch(MotionEvent.ACTION_UP, 1)
                assertEquals(0f, viewport.videoPanX, 0.01f)
            }
        }
    }

    @Test fun trackpadMovesCursorAndTwoFingerScrolls() = withSurface { viewport ->
        val positions = mutableListOf<Offset>()
        val clicks = mutableListOf<Offset>()
        val scrolls = mutableListOf<Offset>()
        val drag = mutableListOf<PointerDrag.Phase>()
        compose.runOnIdle {
            viewport.onVideoHover = { x, y -> positions.add(Offset(x, y)) }
            viewport.onVideoTap = { x, y -> clicks.add(Offset(x, y)) }
            viewport.onVideoScroll = { _, _, dx, dy -> scrolls.add(Offset(dx, dy)) }
            viewport.onVideoDrag = { phase, _, _ -> drag.add(phase); true }
            viewport.setTrackpadSensitivity(150, 50)
            viewport.setTrackpadMode(true)
        }
        compose.waitUntil(5_000) { positions.isNotEmpty() }
        val initial = positions.last()
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            moveTo(center + Offset(80f, 40f))
            up()
        }
        compose.waitUntil(5_000) { positions.last() != initial }
        val moved = positions.last()
        assertEquals(initial.x + 120f, moved.x, 2f)
        assertEquals(initial.y + 60f, moved.y, 2f)
        compose.onNodeWithContentDescription(label).performTouchInput { down(center); up() }
        compose.runOnIdle { assertEquals(moved, clicks.single()) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(40f, 20f))
            up()
        }
        compose.runOnIdle { assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), drag) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-100f, 0f))
            down(1, center + Offset(100f, 0f))
            updatePointerBy(0, Offset(0f, -50f))
            updatePointerBy(1, Offset(0f, -50f))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(1, scrolls.size)
            assertEquals(-25f, scrolls.single().y, 2f)
            assertEquals(1, clicks.size)
        }
    }

    @Test fun trackpadTwoFingerTapRightClicksAtTheCursor() = withSurface { viewport ->
        val positions = mutableListOf<Offset>()
        val secondary = mutableListOf<Offset>()
        var scrolled = false
        compose.runOnIdle {
            viewport.onVideoHover = { x, y -> positions.add(Offset(x, y)) }
            viewport.onVideoTap = { _, _ -> throw AssertionError("Two fingers became a click") }
            viewport.onVideoScroll = { _, _, _, _ -> scrolled = true }
            viewport.onTwoFingerTap = { x, y -> secondary.add(Offset(x, y)) }
            viewport.setTrackpadMode(true)
        }
        compose.waitUntil(5_000) { positions.isNotEmpty() }
        val cursor = positions.last()
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-60f, 0f))
            down(1, center + Offset(60f, 0f))
            advanceEventTime(50)
            up(1)
            up(0)
        }
        compose.runOnIdle { assertEquals(listOf(cursor), secondary) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-60f, 0f))
            down(1, center + Offset(60f, 0f))
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            up(1)
            up(0)
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-60f, 0f))
            down(1, center + Offset(60f, 0f))
            updatePointerBy(0, Offset(0f, -80f))
            updatePointerBy(1, Offset(0f, -80f))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertTrue(scrolled)
            assertEquals(1, secondary.size)
        }
        compose.runOnIdle { viewport.setTrackpadMode(false) }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-60f, 0f))
            down(1, center + Offset(60f, 0f))
            up(1)
            up(0)
        }
        compose.runOnIdle { assertEquals(1, secondary.size) }
    }

    @Test fun holdingStillAnnouncesTheLongPressBeforeRelease() = withSurface { viewport ->
        var ready = 0
        val calls = mutableListOf<String>()
        compose.runOnIdle {
            viewport.onLongPressReady = { ready++ }
            viewport.onVideoTap = { _, _ -> calls.add("tap") }
            viewport.onVideoLongPress = { _, _ -> calls.add("long") }
        }
        val video = compose.onNodeWithContentDescription(label)
        video.performTouchInput { down(center); up() }
        Thread.sleep(ViewConfiguration.getLongPressTimeout() + 300L)
        compose.runOnIdle { assertEquals(0, ready) }
        video.performTouchInput { down(center) }
        Thread.sleep(ViewConfiguration.getLongPressTimeout() + 300L)
        compose.runOnIdle { assertEquals(1, ready) }
        video.performTouchInput {
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 300)
            up()
        }
        video.performTouchInput { down(center); moveBy(Offset(120f, 0f)) }
        Thread.sleep(ViewConfiguration.getLongPressTimeout() + 300L)
        video.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(1, ready)
            assertEquals(listOf("tap", "long"), calls)
        }
    }

    @Test fun trackpadPansAtEdgesAndReachesAllCornersWithoutScrolling() = withSurface { viewport ->
        val taps = mutableListOf<PointerClick>()
        var scrolled = false
        compose.runOnIdle {
            viewport.setFrameSize(800, 800, 0)
            viewport.zoomBy(2.0)
            viewport.setTrackpadMode(true)
            viewport.onVideoTap = { x, y -> taps += requireNotNull(viewport.mapTap(x, y, 1, TapClickMapper())) }
            viewport.onVideoScroll = { _, _, _, _ -> scrolled = true }
        }
        val surface = compose.onNodeWithContentDescription(label)
        for ((x, y) in listOf(1 to 1, -1 to 1, -1 to -1, 1 to -1)) {
            repeat(3) {
                surface.performTouchInput {
                    val move = Offset(center.x * x, center.y * y) * 0.85f
                    down(center - move)
                    moveTo(center + move)
                    up()
                }
            }
            surface.performTouchInput { down(center); up() }
            compose.runOnIdle {
                val click = taps.single()
                assertEquals(if (x > 0) 999_999 else 0, click.x)
                assertEquals(if (y > 0) 999_999 else 0, click.y)
                assertTrue(viewport.videoPanX * x < 0 && viewport.videoPanY * y < 0)
                assertTrue(!scrolled)
                taps.clear()
            }
        }
    }

    @Test fun continuingToMoveBothFingersAfterPinchingPansWithoutScrolling() = withSurface { viewport ->
        var scrolled = false
        compose.runOnIdle {
            viewport.setTrackpadMode(true)
            viewport.onVideoScroll = { _, _, _, _ -> scrolled = true }
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center - Offset(50f, 0f))
            down(1, center + Offset(50f, 0f))
            updatePointerBy(0, Offset(-50f, 0f))
            updatePointerBy(1, Offset(50f, 0f))
            move()
            updatePointerBy(0, Offset(40f, 0f))
            updatePointerBy(1, Offset(40f, 0f))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(2f, viewport.videoScale, 0.01f)
            assertEquals(40f, viewport.videoPanX, 0.1f)
            assertTrue(!scrolled)
        }
    }

    @Test fun trackpadKeepsThePointOnTheVideoWhenTheViewChanges() = withSurface { viewport ->
        val mapper = TapClickMapper()
        val moves = AtomicInteger()
        var click: PointerClick? = null
        compose.runOnIdle {
            viewport.onVideoHover = { _, _ -> moves.incrementAndGet() }
            viewport.onVideoTap = { x, y -> click = viewport.mapTap(x, y, 1, mapper) }
            viewport.setTrackpadMode(true)
        }
        compose.waitUntil(5_000) { moves.get() == 1 }
        val surface = compose.onNodeWithContentDescription(label)
        surface.performTouchInput {
            down(center)
            moveTo(center + Offset(60f, -35f))
            up()
        }
        compose.waitUntil(5_000) { moves.get() == 2 }
        fun position(): PointerClick {
            val cursor = requireNotNull(viewport.cursor)
            return requireNotNull(viewport.mapTap(cursor.x, cursor.y, 1, mapper))
        }
        fun assertPosition(expected: PointerClick, actual: PointerClick) {
            assertEquals(expected.x.toDouble(), actual.x.toDouble(), 1.0)
            assertEquals(expected.y.toDouble(), actual.y.toDouble(), 1.0)
        }
        val drawn = CountDownLatch(1)
        val expected = compose.runOnIdle {
            val before = position()
            val width = viewport.width
            val height = viewport.height
            viewport.setSize(width * 2, height / 2)
            assertPosition(before, position())
            viewport.zoomBy(2.0)
            assertPosition(before, position())
            viewport.setSize(0, 0)
            assertNull(viewport.cursor)
            viewport.setSize(width, height)
            assertPosition(before, position())
            Choreographer.getInstance().postFrameCallback { drawn.countDown() }
            before
        }
        assertTrue(drawn.await(5, TimeUnit.SECONDS))
        assertEquals(2, moves.get())
        surface.performTouchInput { down(center); up() }
        compose.runOnIdle { assertPosition(expected, requireNotNull(click)) }
    }

    @Test fun smallScrollMovementsArePreserved() = withSurface { viewport ->
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        var delivered = 0
        compose.runOnIdle {
            viewport.onVideoScroll = { _, _, _, dy -> delivered += (dy / density).roundToInt() }
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-100f, 0f))
            down(1, center + Offset(100f, 0f))
            updatePointerBy(0, Offset(0f, 50f))
            updatePointerBy(1, Offset(0f, 50f))
            move()
            repeat(20) {
                updatePointerBy(0, Offset(0f, 1f))
                updatePointerBy(1, Offset(0f, 1f))
                move()
            }
            up(1)
            up(0)
        }
        compose.runOnIdle { assertEquals(70f / density, delivered.toFloat(), 1f) }
        compose.runOnIdle {
            delivered = 0
            viewport.setTrackpadSensitivity(100, 50)
            viewport.setTrackpadMode(true)
        }
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-100f, 0f))
            down(1, center + Offset(100f, 0f))
            updatePointerBy(0, Offset(0f, -50f))
            updatePointerBy(1, Offset(0f, -50f))
            move()
            repeat(20) {
                updatePointerBy(0, Offset(0f, -1f))
                updatePointerBy(1, Offset(0f, -1f))
                move()
            }
            up(1)
            up(0)
        }
        compose.runOnIdle { assertEquals(-35f / density, delivered.toFloat(), 1f) }
    }

    @Test fun pinchZoomAndMappingUseDisplayedFrame() = withSurface { viewport ->
        compose.onNodeWithContentDescription(label).performTouchInput {
            down(0, center + Offset(-80f, 0f))
            down(1, center + Offset(80f, 0f))
            updatePointerBy(0, Offset(-50f, 0f))
            updatePointerBy(1, Offset(50f, 0f))
            move()
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertTrue(viewport.videoScale > 1f)
            val click = viewport.mapTap(viewport.width / 2f, viewport.height / 2f, 1, TapClickMapper())
            assertNotNull(click)
            assertEquals(500_000, click!!.x)
            assertEquals(500_000, click.y)
            viewport.resetZoom()
            assertEquals(1f, viewport.videoScale)
        }
    }

    @Test fun switchingBetweenMouseAndTouchReleasesThePreviousDragOnce() = withSurface { viewport ->
        val phases = mutableListOf<PointerDrag.Phase>()
        compose.runOnIdle {
            viewport.onVideoDrag = { phase, _, _ -> phases.add(phase); true }
        }
        val video = compose.onNodeWithContentDescription(label)
        video.performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(80f, 0f))
        }
        video.performMouseInput {
            moveTo(center)
            press(MouseButton.Primary)
            moveTo(center + Offset(80f, 0f))
        }
        // Composeの入力テストは機器の切り替え時に前のジェスチャーを取り消すため、遅れて届く解放は別に送る。
        fun release(type: PointerType) = compose.runOnIdle {
            val now = SystemClock.uptimeMillis()
            val point = Offset(viewport.width / 2f, viewport.height / 2f)
            viewport.handle(PointerEvent(listOf(PointerInputChange(
                id = PointerId(0), uptimeMillis = now, position = point, pressed = false, pressure = 0f,
                previousUptimeMillis = now - 1, previousPosition = point, previousPressed = true, isInitiallyConsumed = false, type = type
            ))))
        }
        fun assertPhases(vararg expected: PointerDrag.Phase) = compose.runOnIdle {
            assertEquals(expected.toList(), phases.filter { it != PointerDrag.Phase.MOVE })
        }
        val begin = PointerDrag.Phase.BEGIN
        val end = PointerDrag.Phase.END
        release(PointerType.Touch)
        assertPhases(begin, end, begin)
        video.performTouchInput {
            down(center)
            advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 20)
            moveTo(center + Offset(80f, 0f))
        }
        release(PointerType.Mouse)
        assertPhases(begin, end, begin, end, begin)
        video.performTouchInput { up() }
        assertPhases(begin, end, begin, end, begin, end)
    }

    @Test fun mouseButtonsDragHoverAndWheel() = withSurface { viewport ->
        val clicks = mutableListOf<PointerClick.Button>()
        val phases = mutableListOf<PointerDrag.Phase>()
        val hovers = mutableListOf<Offset>()
        val scrolls = mutableListOf<Offset>()
        compose.runOnIdle {
            viewport.onVideoTap = { _, _ -> clicks.add(PointerClick.Button.LEFT) }
            viewport.onMouseClick = { _, _, button -> clicks.add(button) }
            viewport.onVideoLongPress = { _, _ -> throw AssertionError("Mouse became a long press") }
            viewport.onVideoDrag = { phase, _, _ -> phases.add(phase); true }
            viewport.onVideoHover = { x, y -> hovers.add(Offset(x, y)) }
            viewport.onVideoScroll = { _, _, dx, dy -> scrolls.add(Offset(dx, dy)) }
        }
        compose.onNodeWithContentDescription(label).performMouseInput {
            enter(center)
            moveTo(center + Offset(20f, 20f))
        }
        compose.waitUntil(5_000) { hovers.isNotEmpty() }
        compose.onNodeWithContentDescription(label).performMouseInput {
            rightClick()
            press(MouseButton.Tertiary)
            release(MouseButton.Tertiary)
            press(MouseButton.Primary)
            release(MouseButton.Primary)
            press(MouseButton.Primary)
            moveTo(center + Offset(120f, 20f))
            release(MouseButton.Primary)
            press(MouseButton.Primary)
            press(MouseButton.Secondary)
            release(MouseButton.Secondary)
            release(MouseButton.Primary)
            scroll(1f, ScrollWheel.Vertical)
        }
        compose.runOnIdle {
            assertEquals(listOf(PointerClick.Button.RIGHT, PointerClick.Button.MIDDLE, PointerClick.Button.LEFT), clicks)
            assertEquals(listOf(PointerDrag.Phase.BEGIN, PointerDrag.Phase.MOVE, PointerDrag.Phase.END), phases)
            val config = ViewConfiguration.get(InstrumentationRegistry.getInstrumentation().targetContext)
            assertEquals(-config.scaledVerticalScrollFactor, scrolls.single().y, 1f)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun heldKeyboardModifiersAccompanyMouseClicksAndDrags() = withSurface { viewport ->
        val modifiers = mutableListOf<Int>()
        compose.runOnIdle {
            viewport.onMouseClick = { _, _, _ -> modifiers.add(viewport.heldModifiers) }
            viewport.onVideoTap = { _, _ -> modifiers.add(viewport.heldModifiers) }
            viewport.onVideoDrag = { _, _, _ -> modifiers.add(viewport.heldModifiers); true }
        }
        compose.onNodeWithContentDescription(label).performMultiModalInput {
            key { keyDown(Key.MetaLeft); keyDown(Key.ShiftLeft) }
            mouse { moveTo(center); press(MouseButton.Primary); release(MouseButton.Primary) }
            key { keyUp(Key.ShiftLeft) }
            mouse {
                press(MouseButton.Primary)
                moveTo(center + Offset(120f, 20f))
                release(MouseButton.Primary)
            }
            key { keyUp(Key.MetaLeft) }
            mouse { rightClick(center) }
        }
        compose.runOnIdle { assertEquals(listOf(9, 1, 1, 1, 0), modifiers) }
    }

    @Test fun trackpadCursorFollowsAnExternalMouseDragAndItsEndpoint() = withSurface { viewport ->
        val clicks = mutableListOf<PointerClick>()
        val mapper = TapClickMapper()
        var dragMove: Offset? = null
        var dragEnd: Offset? = null
        compose.runOnIdle {
            viewport.setTrackpadMode(true)
            viewport.zoomBy(2.0)
            viewport.onVideoDrag = { phase, x, y ->
                if (phase == PointerDrag.Phase.MOVE) dragMove = Offset(x, y)
                if (phase == PointerDrag.Phase.END) dragEnd = Offset(x, y)
                true
            }
            viewport.onVideoTap = { x, y -> clicks.add(requireNotNull(viewport.mapTap(x, y, 1, mapper))) }
        }
        val video = compose.onNodeWithContentDescription(label)
        video.performMouseInput {
            moveTo(center)
            press(MouseButton.Primary)
            moveTo(center + Offset(width / 4f, height / 4f))
        }
        compose.runOnIdle { assertEquals(requireNotNull(dragMove), viewport.cursor) }
        video.performMouseInput { release(MouseButton.Primary) }
        video.performTouchInput { down(center); up() }
        compose.runOnIdle {
            val end = requireNotNull(dragEnd)
            val expected = requireNotNull(viewport.mapTap(end.x, end.y, 1, mapper))
            assertEquals(expected.x, clicks.single().x)
            assertEquals(expected.y, clicks.single().y)
        }
    }

    @Test fun endingADragOnlyReleasesItOnceIfTheCallbackCancelsTheGesture() = withSurface { viewport ->
        var releases = 0
        compose.runOnIdle {
            viewport.onVideoDrag = { phase, _, _ ->
                if (phase == PointerDrag.Phase.END && ++releases == 1) viewport.cancelGesture()
                true
            }
        }
        compose.onNodeWithContentDescription(label).performMouseInput {
            moveTo(center)
            press()
            moveTo(center + Offset(width / 4f, 0f))
            release()
        }
        compose.runOnIdle { assertEquals(1, releases) }
    }

    @Test fun touchReachesViewportWhenVideoIsAttached() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val factory = MediaFactory.create(context)
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("input-video", source)
        var renderer: RemoteVideoRenderer? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val clicks = mutableListOf<Offset>()
                scenario.onActivity { activity ->
                    val viewport = VideoViewportState(activity).apply {
                        contentDescription = label
                        onVideoTap = { x, y -> clicks.add(Offset(x, y)) }
                    }
                    renderer = RemoteVideoRenderer(object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() = Unit
                        override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                            viewport.setFrameSize(width, height, rotation)
                        }
                    })
                    activity.setContent { VideoSurface(renderer, viewport, Modifier.size(300.dp)) }
                    renderer!!.show(track)
                }
                source.capturerObserver.onCapturerStarted(true)
                val frame = VideoFrame(JavaI420Buffer.allocate(320, 240), 0, System.nanoTime())
                try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                compose.waitUntil(TimeUnit.SECONDS.toMillis(10)) {
                    var attached = false
                    scenario.onActivity {
                        val field = RemoteVideoRenderer::class.java.getDeclaredField("view").apply { isAccessible = true }
                        attached = field.get(renderer) != null
                    }
                    attached
                }
                compose.onNodeWithContentDescription(label).performTouchInput { down(center); up() }
                compose.runOnIdle { assertEquals(1, clicks.size) }
                scenario.onActivity { renderer!!.close(); renderer = null }
            }
        } finally {
            renderer?.let { InstrumentationRegistry.getInstrumentation().runOnMainSync { it.close() } }
            source.capturerObserver.onCapturerStopped()
            track.dispose(); source.dispose(); factory.dispose()
        }
    }
}
