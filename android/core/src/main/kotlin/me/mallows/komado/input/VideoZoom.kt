package me.mallows.komado.input

import kotlin.math.max
import kotlin.math.min

class VideoZoom {
    var scale = 1.0
        private set
    private var offsetX = 0.0
    private var offsetY = 0.0
    private var viewWidth = 0.0
    private var viewHeight = 0.0
    private var fittedWidth = 0.0
    private var fittedHeight = 0.0
    private var fitRatio = 1.0
    val displayScale get() = scale * fitRatio
    val canPan get() = displayScale > 1.0
    val panX get() = clampPan(offsetX * fittedWidth * scale, fittedWidth * scale, viewWidth)
    val panY get() = clampPan(offsetY * fittedHeight * scale, fittedHeight * scale, viewHeight)

    fun layout(width: Int, height: Int, videoWidth: Int, videoHeight: Int, rotation: Int,
               fitWidth: Int = width, fitHeight: Int = height): Boolean {
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0 ||
            fitWidth <= 0 || fitHeight <= 0 || rotation !in listOf(0, 90, 180, 270)) {
            viewWidth = 0.0
            viewHeight = 0.0
            fittedWidth = 0.0
            fittedHeight = 0.0
            fitRatio = 1.0
            return false
        }
        val rotated = rotation == 90 || rotation == 270
        val w = (if (rotated) videoHeight else videoWidth).toDouble()
        val h = (if (rotated) videoWidth else videoHeight).toDouble()
        viewWidth = width.toDouble()
        viewHeight = height.toDouble()
        val fit = min(fitWidth / w, fitHeight / h)
        fitRatio = fit / min(viewWidth / w, viewHeight / h)
        fittedWidth = w * fit
        fittedHeight = h * fit
        return true
    }

    fun zoom(factor: Double, focusX: Double, focusY: Double) {
        if (viewWidth <= 0 || !factor.isFinite() || factor <= 0 || !focusX.isFinite() || !focusY.isFinite()) return
        val next = (scale * factor).coerceIn(1.0, 4.0)
        val ratio = next / scale
        val x = focusX - viewWidth / 2 - (focusX - viewWidth / 2 - panX) * ratio
        val y = focusY - viewHeight / 2 - (focusY - viewHeight / 2 - panY) * ratio
        scale = next
        setPan(x, y)
    }

    fun pan(dx: Double, dy: Double) {
        if (viewWidth <= 0 || !dx.isFinite() || !dy.isFinite()) return
        setPan(panX + dx, panY + dy)
    }

    fun keepVisible(point: NormalizedPoint, margin: Double) {
        fun shift(value: Double, length: Double): Double {
            val edge = (length / 2 - margin).coerceAtLeast(0.0)
            return value.coerceIn(-edge, edge) - value
        }
        pan(shift((point.x - 0.5) * fittedWidth * scale + panX, viewWidth),
            shift((point.y - 0.5) * fittedHeight * scale + panY, viewHeight))
    }

    fun reset() {
        scale = 1.0
        offsetX = 0.0
        offsetY = 0.0
    }

    private fun setPan(x: Double, y: Double) {
        val imageWidth = fittedWidth * scale
        val imageHeight = fittedHeight * scale
        offsetX = clampPan(x, imageWidth, viewWidth) / imageWidth
        offsetY = clampPan(y, imageHeight, viewHeight) / imageHeight
    }

    private fun clampPan(value: Double, imageSize: Double, viewSize: Double): Double {
        val limit = max(0.0, (imageSize - viewSize) / 2)
        return value.coerceIn(-limit, limit)
    }
}
