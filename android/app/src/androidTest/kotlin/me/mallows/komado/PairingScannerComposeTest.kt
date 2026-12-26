package me.mallows.komado

import android.Manifest
import android.content.res.Configuration
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import androidx.camera.view.PreviewView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PairingScannerComposeTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun cameraPreviewAndCancel() = checkPreviewAndCancel(landscape = false)

    @Test fun reopensCameraInPortraitAfterClosingInLandscape() {
        checkPreviewAndCancel(landscape = true)
        checkPreviewAndCancel(landscape = false)
    }

    private fun checkPreviewAndCancel(landscape: Boolean) = compose.withRestoredOrientation {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val permission = instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} ${Manifest.permission.CAMERA}")
        ParcelFileDescriptor.AutoCloseInputStream(permission).use { it.readBytes() }
        ActivityScenario.launch(PairingScannerActivity::class.java).use { scenario ->
            val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            compose.rotateTo(scenario, orientation)
            val cameraLocation = IntArray(2)
            var cameraWidth = 0
            compose.waitUntil(20_000) {
                var streaming = false
                scenario.onActivity { activity ->
                    val preview = findPreview(activity.window.decorView) ?: return@onActivity
                    streaming = activity.resources.configuration.orientation == orientation &&
                        preview.previewStreamState.value == PreviewView.StreamState.STREAMING
                    if (streaming) {
                        preview.getLocationInWindow(cameraLocation)
                        cameraWidth = preview.width
                    }
                }
                streaming
            }
            val instruction = compose.onNodeWithText(context.getString(R.string.scan_pairing_instruction)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.scan_from_photo)).assertIsDisplayed()
            val cancel = compose.onNodeWithText(context.getString(R.string.cancel)).assertIsDisplayed()
            if (landscape) {
                val layouts = mutableListOf<TextLayoutResult>()
                instruction.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val visible = instruction.fetchSemanticsNode().boundsInWindow.height
                val textHeight = layouts.single().size.height
                assertTrue("Expected ${textHeight}px of instructions, found ${visible}px visible", visible >= textHeight - 1)
                val bounds = cancel.fetchSemanticsNode().boundsInWindow
                assertTrue(cameraLocation[0] + cameraWidth <= bounds.left || bounds.right <= cameraLocation[0])
            }
            cancel.performClick()
            compose.waitUntil(10_000) { scenario.state == Lifecycle.State.DESTROYED }
        }
    }

    private fun findPreview(view: View): PreviewView? {
        if (view is PreviewView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPreview(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
