package me.mallows.komado

import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun VideoSurface(renderer: RemoteVideoRenderer?, viewport: VideoViewportState, modifier: Modifier = Modifier,
                          inputVisible: Boolean = false) {
    val view = LocalView.current
    val windowSize = LocalWindowInfo.current.containerSize
    var fitSize by remember(windowSize) { mutableStateOf(windowSize) }
    Box(modifier.clipToBounds().background(Color.Black)
        .onSizeChanged {
            // Android 8ではキーボードの表示がComposeに反映される前に領域が縮む。
            val visibleNow = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (!inputVisible && !visibleNow) fitSize = it
            viewport.setSize(it.width, it.height, fitSize)
        }
        .semantics { contentDescription = viewport.contentDescription }
        .onPreviewKeyEvent { event -> event.type == KeyEventType.KeyDown && viewport.panKey(event.nativeKeyEvent.keyCode) }
        .focusable()
        .pointerInput(viewport) {
            try {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val motion = event.motionEvent
                        if (event.changes.any { it.isConsumed } ||
                            (motion?.actionMasked == MotionEvent.ACTION_POINTER_UP && motion.flags and MotionEvent.FLAG_CANCELED != 0)) {
                            viewport.cancelGesture()
                        } else viewport.handle(event)
                        event.changes.forEach { it.consume() }
                    }
                }
            } finally { viewport.cancelGesture() }
        }) {
        val video = renderer?.track
        val width = viewport.videoWidth
        val height = viewport.videoHeight
        if (renderer != null && video != null && width > 0 && height > 0) {
            val generation = renderer.generation
            val density = LocalDensity.current
            // 表示サイズに合わせてテクスチャを縮小すると、後から拡大しても細部を表示できない。
            val size = with(density) { Modifier.requiredSize(width.toDp(), height.toDp()) }
            key(generation, video) {
                AndroidView(factory = { renderer.createView(it, video, generation) },
                    modifier = size.align(Alignment.Center).graphicsLayer {
                        val fit = minOf(viewport.width.toFloat() / width, viewport.height.toFloat() / height)
                        scaleX = fit * viewport.videoScale
                        scaleY = fit * viewport.videoScale
                        translationX = viewport.videoPanX
                        translationY = viewport.videoPanY
                    })
            }
        }
        viewport.cursor?.let { position ->
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Color.Black, radius = 7.dp.toPx(), center = position, style = Stroke(4.dp.toPx()))
                drawCircle(Color.White, radius = 7.dp.toPx(), center = position, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
