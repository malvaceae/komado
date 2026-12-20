package me.mallows.komado.input

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoZoomTest {
    @Test fun keyboardCropsTheVideoWithoutChangingItsMagnification() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(1600, 900, 1600, 900, 0))
        assertTrue(zoom.layout(1800, 300, 1600, 900, 0, fitWidth = 1600, fitHeight = 900))
        assertEquals(1.0, zoom.scale)
        assertEquals(3.0, zoom.displayScale)
        assertTrue(zoom.canPan)
        zoom.keepVisible(NormalizedPoint(0.5, 0.95, 1), margin = 30.0)
        assertEquals(-285.0, zoom.panY, 0.001)
        zoom.pan(100.0, 1000.0)
        assertEquals(0.0, zoom.panX)
        assertEquals(300.0, zoom.panY)
        assertTrue(zoom.layout(1600, 900, 1600, 900, 0))
        assertEquals(1.0, zoom.displayScale)
        assertEquals(0.0, zoom.panY)
        assertFalse(zoom.canPan)
    }

    @Test fun portraitKeyboardKeepsPinchZoomAndTheSelectedFieldInView() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(400, 800, 400, 600, 0))
        zoom.zoom(2.0, 200.0, 400.0)
        assertTrue(zoom.layout(400, 300, 400, 600, 0, fitWidth = 400, fitHeight = 800))
        assertEquals(4.0, zoom.displayScale)
        zoom.keepVisible(NormalizedPoint(0.5, 0.6, 1), margin = 50.0)
        assertEquals(-20.0, zoom.panY, 0.001)
        assertTrue(zoom.layout(400, 800, 400, 600, 0))
        assertEquals(2.0, zoom.displayScale)
        assertEquals(-20.0, zoom.panY, 0.001)
    }

    @Test fun zoomKeepsFocusAndPanWithinVideoBounds() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(400, 800, 400, 200, 0))
        zoom.zoom(2.0, 100.0, 400.0)
        assertEquals(2.0, zoom.scale)
        assertEquals(100.0, zoom.panX)
        assertEquals(0.0, zoom.panY)
        zoom.pan(1000.0, 1000.0)
        assertEquals(200.0, zoom.panX)
        assertEquals(0.0, zoom.panY)
        zoom.zoom(100.0, 200.0, 400.0)
        assertEquals(4.0, zoom.scale)
        zoom.reset()
        assertEquals(1.0, zoom.scale)
        assertEquals(0.0, zoom.panX)
        assertEquals(0.0, zoom.panY)
    }

    @Test fun handlesRotationResizeAndInvalidInputs() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(400, 800, 400, 200, 90))
        zoom.zoom(2.0, 200.0, 400.0)
        zoom.pan(1000.0, -1000.0)
        assertEquals(200.0, zoom.panX)
        assertEquals(-400.0, zoom.panY)
        zoom.pan(Double.NaN, 1.0)
        zoom.zoom(Double.POSITIVE_INFINITY, 0.0, 0.0)
        assertEquals(200.0, zoom.panX)
        assertTrue(zoom.layout(800, 400, 400, 200, 90))
        assertEquals(0.0, zoom.panX)
        assertEquals(-200.0, zoom.panY)
        assertFalse(zoom.layout(0, 400, 400, 200, 0))
    }

    @Test fun changingViewportBeforeTheNextFrameKeepsZoomAndClampsPan() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(400, 800, 400, 800, 0))
        zoom.zoom(2.0, 200.0, 400.0)
        zoom.pan(170.0, 90.0)

        assertFalse(zoom.layout(800, 400, 0, 0, 0))
        zoom.zoom(2.0, 400.0, 200.0)
        zoom.pan(40.0, 40.0)

        assertTrue(zoom.layout(800, 400, 240, 320, 0))
        assertEquals(2.0, zoom.scale)
        assertEquals(0.0, zoom.panX)
        assertEquals(45.0, zoom.panY)
    }

    @Test fun changingFitScaleKeepsTheSamePartOfTheVideoCentered() {
        val zoom = VideoZoom()
        fun center(width: Int, height: Int): NormalizedPoint {
            val viewport = requireNotNull(VideoViewport.create(width.toDouble(), height.toDouble(), 560.0, 420.0,
                zoom.scale, zoom.panX, zoom.panY, 1))
            return requireNotNull(viewport.normalize(width / 2.0, height / 2.0))
        }
        assertTrue(zoom.layout(420, 780, 560, 420, 0))
        zoom.zoom(3.0, 210.0, 390.0)
        zoom.pan(90.0, -54.0)
        val portrait = center(420, 780)
        assertTrue(zoom.layout(760, 350, 560, 420, 0))
        val landscape = center(760, 350)
        assertEquals(portrait.x, landscape.x, 1e-9)
        assertEquals(portrait.y, landscape.y, 1e-9)

        assertTrue(zoom.layout(2600, 310, 560, 420, 0))
        assertEquals(0.0, zoom.panX)
        assertTrue(zoom.layout(420, 780, 560, 420, 0))
        assertEquals(portrait, center(420, 780))
    }

    @Test fun rotatingPannedZoomToWideLandscapeClampsEdgeAndKeepsTapMappingAligned() {
        val zoom = VideoZoom()
        assertTrue(zoom.layout(1080, 1791, 320, 240, 0))
        repeat(3) { zoom.zoom(1.5, 540.0, 895.5) }
        zoom.pan(-864.0, 500.0)

        fun viewport(width: Int, height: Int) = requireNotNull(
            VideoViewport.create(width.toDouble(), height.toDouble(), 320.0, 240.0, zoom.displayScale, zoom.panX, zoom.panY, 1)
        )
        val portraitCenter = requireNotNull(viewport(1080, 1791).normalize(540.0, 895.5))

        assertTrue(zoom.layout(2158, 828, 320, 240, 0))
        val landscape = viewport(2158, 828)
        val landscapeCenter = requireNotNull(landscape.normalize(1079.0, 414.0))
        val halfVisibleX = 2158.0 / (2.0 * (828.0 / 240.0) * zoom.displayScale) / 320.0
        assertEquals(1.0 - halfVisibleX, landscapeCenter.x, 1e-9)
        assertEquals(portraitCenter.y, landscapeCenter.y, 1e-9)

        val mark = NormalizedPoint(240.0 / 320.0, 60.0 / 240.0, 1)
        val projected = requireNotNull(landscape.projectCursor(mark))
        val roundTrip = requireNotNull(landscape.normalize(projected.first, projected.second))
        assertEquals(mark.x, roundTrip.x, 1e-6)
        assertEquals(mark.y, roundTrip.y, 1e-6)

        assertTrue(zoom.layout(1080, 1791, 320, 240, 0))
        val restored = requireNotNull(viewport(1080, 1791).normalize(540.0, 895.5))
        assertEquals(portraitCenter.x, restored.x, 1e-9)
        assertEquals(portraitCenter.y, restored.y, 1e-9)
    }
}
