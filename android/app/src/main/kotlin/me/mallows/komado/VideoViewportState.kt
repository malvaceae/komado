package me.mallows.komado

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.ViewConfiguration
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.unit.IntSize
import me.mallows.komado.input.NormalizedPoint
import me.mallows.komado.input.VideoViewport
import me.mallows.komado.input.VideoZoom
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerDrag
import kotlin.math.abs

internal class VideoViewportState(context: Context) {
    private val zoom = VideoZoom()
    private var config = ViewConfiguration.get(context)
    private var density = context.resources.displayMetrics.density
    private val choreographer = Choreographer.getInstance()
    private val handler = Handler(Looper.getMainLooper())
    // 指を離す前に、右クリックやドラッグになる時点を知らせる。
    private val longPressReady = Runnable {
        if (primary != null && !moved && twoFingerMode == TwoFingerMode.NONE && mouseButton == null) onLongPressReady?.invoke()
    }
    private var twoFingerDownTime = 0L
    var width by mutableIntStateOf(0)
        private set
    var height by mutableIntStateOf(0)
        private set
    var fitSize = IntSize.Zero
        private set
    private var lastTap: NormalizedPoint? = null
    private var frameWidth = 0
    private var frameHeight = 0
    private var frameRotation = 0
    var videoWidth by mutableIntStateOf(0)
        private set
    var videoHeight by mutableIntStateOf(0)
        private set
    var videoScale by mutableFloatStateOf(1f)
        private set
    var videoPanX by mutableFloatStateOf(0f)
        private set
    var videoPanY by mutableFloatStateOf(0f)
        private set
    var contentDescription by mutableStateOf(context.getString(R.string.video_description))
    var cursor by mutableStateOf<Offset?>(null)
        private set
    private var cursorInVideo: NormalizedPoint? = null
    private var trackpadMode = false
    private var cursorFactor = 1f
    private var scrollFactor = 1f
    var onVideoTap: ((Float, Float) -> Unit)? = null
    var onVideoLongPress: ((Float, Float) -> Unit)? = null
    var onVideoDoubleTap: ((Float, Float) -> Unit)? = null
    var onVideoScroll: ((Float, Float, Float, Float) -> Unit)? = null
    var onVideoDrag: ((PointerDrag.Phase, Float, Float) -> Boolean)? = null
    var onVideoHover: ((Float, Float) -> Unit)? = null
    var onMouseClick: ((Float, Float, PointerClick.Button) -> Unit)? = null
    var onLongPressReady: (() -> Unit)? = null
    var onTwoFingerTap: ((Float, Float) -> Unit)? = null

    private var pendingHover: Offset? = null
    private var hoverScheduled = false
    private val hoverCallback = Choreographer.FrameCallback {
        hoverScheduled = false
        pendingHover?.let { onVideoHover?.invoke(it.x, it.y) }
        pendingHover = null
    }

    fun setSize(width: Int, height: Int, fitSize: IntSize = IntSize(width, height)) {
        if (this.width == width && this.height == height && this.fitSize == fitSize) return
        cancelGesture()
        this.width = width
        this.height = height
        this.fitSize = fitSize
        val focus = if (trackpadMode) cursorInVideo else lastTap
        updateGeometry(if (width < fitSize.width || height < fitSize.height) focus else null)
    }

    fun clearFrame() {
        cancelGesture()
        frameWidth = 0
        frameHeight = 0
        lastTap = null
        cursor = null
        updateGeometry()
    }

    fun setFrameSize(width: Int, height: Int, rotation: Int): Boolean {
        if (frameWidth != width || frameHeight != height || frameRotation != rotation) cancelGesture()
        frameWidth = width
        frameHeight = height
        frameRotation = rotation
        return updateGeometry()
    }

    private fun updateGeometry(focus: NormalizedPoint? = null): Boolean {
        val ready = zoom.layout(width, height, frameWidth, frameHeight, frameRotation, fitSize.width, fitSize.height)
        if (ready) {
            if (focus != null) zoom.keepVisible(focus, 32.0 * density)
            val rotated = frameRotation == 90 || frameRotation == 270
            videoWidth = if (rotated) frameHeight else frameWidth
            videoHeight = if (rotated) frameWidth else frameHeight
        } else {
            videoWidth = 0
            videoHeight = 0
        }
        applyTransform()
        return ready
    }

    fun setTrackpadSensitivity(cursorPercent: Int, scrollPercent: Int) {
        require(cursorPercent in 50..200 && scrollPercent in 50..200)
        cursorFactor = cursorPercent / 100f
        scrollFactor = scrollPercent / 100f
    }

    fun supportsTrackpad(): Boolean = frameWidth > 0 && frameHeight > 0 && frameRotation == 0

    fun setTrackpadMode(enabled: Boolean) {
        if (trackpadMode == enabled) return
        finishDrag(dragPosition)
        cancelHover()
        primary = null
        previousTapTime = 0
        trackpadMode = enabled
        lastTap = null
        cursorInVideo = null
        cursor = null
        if (enabled && moveCursor(Offset(width / 2f, height / 2f))) cursor?.let(::scheduleHover)
    }

    fun zoomBy(factor: Double) {
        cancelGesture()
        zoom.zoom(factor, width / 2.0, height / 2.0)
        applyTransform()
    }

    fun resetZoom() {
        cancelGesture()
        zoom.reset()
        applyTransform()
    }

    fun resetForTarget() {
        cursorInVideo = null
        resetZoom()
    }

    private fun panBy(dx: Double, dy: Double) {
        lastTap = null
        zoom.pan(dx, dy)
        applyTransform()
    }

    fun mapTap(x: Float, y: Float, revision: Long?, mapper: TapClickMapper,
               button: PointerClick.Button = PointerClick.Button.LEFT, count: Int = 1): PointerClick? =
        mapper.click(x.toDouble(), y.toDouble(), width, height, frameWidth, frameHeight,
            frameRotation, revision, zoom.displayScale, zoom.panX, zoom.panY, button, count)

    private fun applyTransform() {
        videoScale = zoom.displayScale.toFloat()
        videoPanX = zoom.panX.toFloat()
        videoPanY = zoom.panY.toFloat()
        if (!trackpadMode) return
        val saved = cursorInVideo
        if (saved == null) moveCursor(Offset(width / 2f, height / 2f))
        else cursor = videoViewport()?.projectCursor(saved)?.let { Offset(it.first.toFloat(), it.second.toFloat()) }
    }

    private fun videoViewport() = (if (frameRotation == 0) VideoViewport.create(width.toDouble(), height.toDouble(),
        frameWidth.toDouble(), frameHeight.toDouble(), zoom.displayScale, zoom.panX, zoom.panY, 1) else null)

    private fun moveCursor(position: Offset): Boolean {
        val viewport = videoViewport() ?: return false
        val point = viewport.clampCursor(position.x.toDouble(), position.y.toDouble()) ?: return false
        cursorInVideo = viewport.normalize(point.first, point.second) ?: return false
        cursor = Offset(point.first.toFloat(), point.second.toFloat())
        return true
    }

    private fun moveTrackpadCursor(delta: Offset): Boolean {
        val next = (cursor ?: return false) + delta * cursorFactor
        val edge = 10f * density
        fun shift(value: Float, size: Int): Float {
            val inset = minOf(edge, size / 2f)
            return value.coerceIn(inset, size - inset) - value
        }
        val dx = shift(next.x, width)
        val dy = shift(next.y, height)
        if (dx == 0f && dy == 0f) return moveCursor(next)
        val oldPan = Offset(videoPanX, videoPanY)
        panBy(dx.toDouble(), dy.toDouble())
        return moveCursor(next + (Offset(videoPanX, videoPanY) - oldPan))
    }

    private fun scheduleHover(position: Offset) {
        pendingHover = position
        if (!hoverScheduled) {
            hoverScheduled = true
            choreographer.postFrameCallback(hoverCallback)
        }
    }

    private fun cancelHover() {
        choreographer.removeFrameCallback(hoverCallback)
        hoverScheduled = false
        pendingHover = null
    }

    private var primary: PointerId? = null
    private var downTime = 0L
    private var last = Offset.Zero
    private var moved = false
    private var previousTapTime = 0L
    private var previousTap = Offset.Zero
    private var dragging = false
    private var dragAttempted = false
    private var dragPosition = Offset.Zero
    private enum class TwoFingerMode { NONE, PENDING, PINCH, SCROLL }
    private var twoFingerMode = TwoFingerMode.NONE
    private var initialFocus = Offset.Zero
    private var previousFocus = Offset.Zero
    private var initialSpan = 0f
    private var previousSpan = 0f
    private var scrollRemainder = Offset.Zero
    private var mouseButton: PointerClick.Button? = null

    // 外付けキーボードで押している修飾キー。⌘ 1、⌥ 2、Control 4、Shift 8 のビットで表す。
    var heldModifiers = 0
        private set

    fun handle(event: PointerEvent) {
        val first = event.changes.firstOrNull() ?: return
        val keys = event.keyboardModifiers
        heldModifiers = (if (keys.isMetaPressed) 1 else 0) or (if (keys.isAltPressed) 2 else 0) or
            (if (keys.isCtrlPressed) 4 else 0) or (if (keys.isShiftPressed) 8 else 0)
        if (first.type == PointerType.Mouse) {
            if (primary != null || twoFingerMode != TwoFingerMode.NONE) {
                if (event.type != PointerEventType.Press && event.type != PointerEventType.Scroll) return
                cancelGesture()
            }
            handleMouse(event)
        } else {
            if (mouseButton != null) {
                if (event.changes.none { it.pressed && !it.previousPressed }) return
                cancelGesture()
            }
            handleTouch(event)
        }
    }

    private fun handleTouch(event: PointerEvent) {
        val pressed = event.changes.filter { it.pressed }
        val newlyPressed = event.changes.filter { it.pressed && !it.previousPressed }
        if (newlyPressed.isNotEmpty() && pressed.size == 1) {
            finishDrag(dragPosition)
            cancelHover()
            val change = newlyPressed.first()
            primary = change.id
            downTime = change.uptimeMillis
            last = change.position
            moved = false
            dragAttempted = false
            handler.removeCallbacks(longPressReady)
            if (onLongPressReady != null && onVideoLongPress != null) {
                handler.postDelayed(longPressReady, ViewConfiguration.getLongPressTimeout().toLong())
            }
        }
        if (newlyPressed.isNotEmpty() && pressed.size >= 2) {
            handler.removeCallbacks(longPressReady)
            finishDrag(dragPosition)
            primary = null
            moved = true
            previousTapTime = 0
            if (pressed.size == 2) {
                scrollRemainder = Offset.Zero
                initialFocus = (pressed[0].position + pressed[1].position) / 2f
                previousFocus = initialFocus
                initialSpan = (pressed[0].position - pressed[1].position).getDistance()
                previousSpan = initialSpan
                twoFingerDownTime = newlyPressed.first().uptimeMillis
                twoFingerMode = TwoFingerMode.PENDING
            } else twoFingerMode = TwoFingerMode.NONE
        }
        if (event.type == PointerEventType.Move && pressed.size == 2 && twoFingerMode != TwoFingerMode.NONE) {
            val focus = (pressed[0].position + pressed[1].position) / 2f
            val span = (pressed[0].position - pressed[1].position).getDistance()
            if (twoFingerMode == TwoFingerMode.PENDING) {
                val sizeChange = abs(span - initialSpan) / 2f
                val movement = (focus - initialFocus).getDistance()
                if (sizeChange > config.scaledTouchSlop && sizeChange >= movement) twoFingerMode = TwoFingerMode.PINCH
                else if (movement > config.scaledTouchSlop) twoFingerMode = TwoFingerMode.SCROLL
            }
            if (twoFingerMode == TwoFingerMode.PINCH && previousSpan > 0f) {
                zoom.zoom((span / previousSpan).toDouble(), previousFocus.x.toDouble(), previousFocus.y.toDouble())
                val movement = focus - previousFocus
                panBy(movement.x.toDouble(), movement.y.toDouble())
            } else if (twoFingerMode == TwoFingerMode.SCROLL) {
                val target = if (trackpadMode) cursor else focus
                if (target != null) {
                    val factor = if (trackpadMode) scrollFactor else 1f
                    val delta = (focus - previousFocus) * (factor / density) + scrollRemainder
                    val horizontal = delta.x.toInt()
                    val vertical = delta.y.toInt()
                    scrollRemainder = delta - Offset(horizontal.toFloat(), vertical.toFloat())
                    if (horizontal != 0 || vertical != 0) {
                        onVideoScroll?.invoke(target.x, target.y, horizontal * density, vertical * density)
                    }
                }
            }
            previousSpan = span
            previousFocus = focus
        }
        val active = event.changes.firstOrNull { it.id == primary }
        if (event.type == PointerEventType.Move && active != null && active.pressed && pressed.size == 1) {
            val point = active.position
            val delta = point - last
            if (!moved && onVideoDrag != null && active.uptimeMillis - downTime >= ViewConfiguration.getLongPressTimeout() &&
                (abs(delta.x) > config.scaledTouchSlop || abs(delta.y) > config.scaledTouchSlop)) {
                moved = true
                dragAttempted = true
                previousTapTime = 0
                val start = if (trackpadMode) cursor else last
                dragging = start != null && onVideoDrag?.invoke(PointerDrag.Phase.BEGIN, start.x, start.y) == true
                if (start != null) dragPosition = start
            }
            if (trackpadMode) {
                if (moved || abs(delta.x) > config.scaledTouchSlop || abs(delta.y) > config.scaledTouchSlop) {
                    moved = true
                    previousTapTime = 0
                    if (moveTrackpadCursor(delta)) {
                        val next = cursor!!
                        if (dragging) moveDrag(next) else if (!dragAttempted) scheduleHover(next)
                    } else finishDrag(dragPosition)
                    last = point
                }
            } else if (dragging) moveDrag(point)
            else if (!dragAttempted && (moved || abs(delta.x) > config.scaledTouchSlop || abs(delta.y) > config.scaledTouchSlop)) {
                moved = true
                previousTapTime = 0
                panBy(delta.x.toDouble(), delta.y.toDouble())
                last = point
            }
        }
        val lifted = event.changes.filter { !it.pressed && it.previousPressed }
        // トラックパッドの2本指タップは、macOSのトラックパッドと同じく右クリックにする。
        if (lifted.isNotEmpty() && pressed.size < 2 && twoFingerMode == TwoFingerMode.PENDING) {
            val target = cursor
            if (trackpadMode && target != null && lifted.maxOf { it.uptimeMillis } - twoFingerDownTime < ViewConfiguration.getLongPressTimeout()) {
                onTwoFingerTap?.invoke(target.x, target.y)
            }
            if (pressed.isEmpty()) twoFingerMode = TwoFingerMode.NONE
        }
        if (lifted.isNotEmpty() && pressed.size == 1 && twoFingerMode != TwoFingerMode.NONE) {
            twoFingerMode = TwoFingerMode.NONE
            scrollRemainder = Offset.Zero
            if (!trackpadMode) { primary = pressed[0].id; last = pressed[0].position }
            moved = true
        }
        val released = event.changes.firstOrNull { it.id == primary && !it.pressed && it.previousPressed }
        if (released != null) handler.removeCallbacks(longPressReady)
        if (released != null && pressed.isEmpty()) {
            val point = if (trackpadMode) cursor else released.position
            if (dragging) finishDrag(point ?: dragPosition)
            if (point != null && !moved && (released.position - last).getDistance() <= config.scaledTouchSlop) {
                if (released.uptimeMillis - downTime >= ViewConfiguration.getLongPressTimeout()) {
                    previousTapTime = 0
                    onVideoLongPress?.invoke(point.x, point.y)
                } else tap(point, released.uptimeMillis)
            } else previousTapTime = 0
            primary = null
            twoFingerMode = TwoFingerMode.NONE
        }
    }

    private fun tap(target: Offset, time: Long) {
        lastTap = videoViewport()?.normalize(target.x.toDouble(), target.y.toDouble())
        val sinceLast = time - previousTapTime
        if (previousTapTime != 0L && sinceLast in 1..ViewConfiguration.getDoubleTapTimeout().toLong() &&
            (target - previousTap).getDistance() <= config.scaledTouchSlop) {
            previousTapTime = 0
            onVideoDoubleTap?.invoke(target.x, target.y)
        } else {
            previousTapTime = time
            previousTap = target
            onVideoTap?.invoke(target.x, target.y)
        }
    }

    private fun moveDrag(point: Offset) {
        val target = clampToVideo(point)
        if (target != null && onVideoDrag?.invoke(PointerDrag.Phase.MOVE, target.x, target.y) == true) dragPosition = target
        else finishDrag(dragPosition)
    }

    private fun finishDrag(point: Offset) {
        if (!dragging) return
        dragging = false
        val target = clampToVideo(point) ?: dragPosition
        if (onVideoDrag?.invoke(PointerDrag.Phase.END, target.x, target.y) != true && target != dragPosition) {
            onVideoDrag?.invoke(PointerDrag.Phase.END, dragPosition.x, dragPosition.y)
        }
    }

    private fun clampToVideo(point: Offset): Offset? =
        videoViewport()?.clampCursor(point.x.toDouble(), point.y.toDouble())?.let { Offset(it.first.toFloat(), it.second.toFloat()) }

    private fun handleMouse(event: PointerEvent) {
        val change = event.changes.first()
        val point = change.position
        if (event.type == PointerEventType.Exit) { cancelHover(); return }
        if (trackpadMode) moveCursor(point)
        if (event.type == PointerEventType.Scroll && mouseButton == null) {
            val delta = change.scrollDelta
            if (delta.x.isFinite() && delta.y.isFinite() && delta != Offset.Zero) {
                onVideoScroll?.invoke(point.x, point.y, -delta.x * config.scaledHorizontalScrollFactor,
                    -delta.y * config.scaledVerticalScrollFactor)
            }
            return
        }
        if (event.type == PointerEventType.Press) {
            if (mouseButton != null) {
                val same = when (mouseButton) {
                    PointerClick.Button.LEFT -> event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed && !event.buttons.isTertiaryPressed
                    PointerClick.Button.RIGHT -> event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isTertiaryPressed
                    PointerClick.Button.MIDDLE -> event.buttons.isTertiaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed
                    null -> false
                }
                if (!same) {
                    finishDrag(dragPosition)
                    mouseButton = null
                    moved = true
                    previousTapTime = 0
                }
                return
            }
            cancelHover()
            mouseButton = when {
                event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed && !event.buttons.isTertiaryPressed -> PointerClick.Button.LEFT
                event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isTertiaryPressed -> PointerClick.Button.RIGHT
                event.buttons.isTertiaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed -> PointerClick.Button.MIDDLE
                else -> null
            }
            last = point
            moved = false
            dragAttempted = false
            if (mouseButton != PointerClick.Button.LEFT) previousTapTime = 0
        } else if (event.type == PointerEventType.Move) {
            val button = mouseButton
            if (button == null) {
                if (!change.pressed) scheduleHover(point)
            } else {
                val sameButton = when (button) {
                    PointerClick.Button.LEFT -> event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed && !event.buttons.isTertiaryPressed
                    PointerClick.Button.RIGHT -> event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isTertiaryPressed
                    PointerClick.Button.MIDDLE -> event.buttons.isTertiaryPressed && !event.buttons.isPrimaryPressed && !event.buttons.isSecondaryPressed
                }
                if (!sameButton) {
                    finishDrag(dragPosition)
                    mouseButton = null
                    moved = true
                    previousTapTime = 0
                } else if (!moved && (point - last).getDistance() > config.scaledTouchSlop) {
                    moved = true
                    previousTapTime = 0
                    if (button == PointerClick.Button.LEFT) {
                        dragAttempted = true
                        dragging = onVideoDrag?.invoke(PointerDrag.Phase.BEGIN, last.x, last.y) == true
                        dragPosition = last
                    }
                }
                if (dragging) moveDrag(point)
            }
        } else if (event.type == PointerEventType.Release) {
            if (dragging) finishDrag(point)
            val button = mouseButton
            if (!moved && button != null && (point - last).getDistance() <= config.scaledTouchSlop) {
                if (button == PointerClick.Button.LEFT) tap(point, change.uptimeMillis)
                else onMouseClick?.invoke(point.x, point.y, button)
            } else previousTapTime = 0
            mouseButton = null
        }
    }

    fun updateDensity(context: Context) {
        val current = context.resources.displayMetrics.density
        if (density == current) return
        cancelGesture()
        density = current
        config = ViewConfiguration.get(context)
    }

    fun cancelGesture() {
        handler.removeCallbacks(longPressReady)
        finishDrag(dragPosition)
        primary = null
        mouseButton = null
        twoFingerMode = TwoFingerMode.NONE
        scrollRemainder = Offset.Zero
        previousTapTime = 0
        cancelHover()
    }

    fun panKey(keyCode: Int): Boolean {
        if (!zoom.canPan) return false
        val step = 48.0 * density
        val (dx, dy) = when (keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> step to 0.0
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> -step to 0.0
            android.view.KeyEvent.KEYCODE_DPAD_UP -> 0.0 to step
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 0.0 to -step
            else -> return false
        }
        cancelGesture()
        panBy(dx, dy)
        return true
    }
}
