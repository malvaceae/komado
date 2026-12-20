package me.mallows.komado

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.DisplayInfo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteScreenMenuTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val state = RemoteScreenState().apply {
        hostName = "Mac"
        videoReady = true
        available = true
        controlMode = true
        zoomAvailable = true
        trackpadAvailable = true
        trackpadEnabled = true
    }
    private val events = mutableListOf<String>()
    private val display = DisplayInfo(1, 1920, 1080, "Built-in")

    private fun show() {
        val actions = RemoteScreenActions(
            back = {}, close = {}, recover = {}, keyboard = {}, trackpad = {},
            target = { state.choosingTarget = true },
            chooseTarget = { option ->
                events.add("target:$option")
                state.choosingTarget = false
                if (option == TargetOption.DISPLAY) state.displayPicker = DisplayPicker.Ready(listOf(display))
            },
            dismissTarget = { events.add("dismissTarget"); state.choosingTarget = false },
            chooseDisplay = { events.add("display:${it.id}"); state.displayPicker = null },
            reloadDisplays = {},
            dismissDisplays = { events.add("dismissDisplays"); state.displayPicker = null },
            sendClipboard = {}, receiveClipboard = {}, automaticClipboard = {}, resizeWindow = {},
            zoom = { events.add("zoom:$it") },
            fullscreen = {}, statistics = {}, dismissStatistics = {},
            editTrackpadSettings = { state.trackpadSettings = TrackpadSettings.Values(150, 60) },
            saveTrackpadSettings = { events.add("save:${it.cursor},${it.scroll}"); state.trackpadSettings = null },
            dismissTrackpadSettings = { state.trackpadSettings = null },
        )
        compose.setContent { KomadoTheme { RemoteScreen(state, null, null, null, actions) } }
    }

    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test fun zoomControlsStayOverTheVideoAfterTheMenuCloses() {
        show()
        text(R.string.more).performClick()
        text(R.string.zoom).performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(context.getString(R.string.zoom))).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithContentDescription(context.getString(R.string.zoom_in)).assertIsDisplayed().performClick()
        text(R.string.zoom_reset).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.zoom_out)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.close_zoom_controls)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.zoom_in)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("zoom:1", "zoom:0", "zoom:-1"), events) }
    }

    @Test fun choosingAScreenContinuesInTheSameDialog() {
        show()
        text(R.string.target).performClick()
        text(R.string.change_target).assertIsDisplayed()
        text(R.string.select_screen).performClick()
        val option = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
        compose.onNodeWithText(option).assertIsDisplayed()
        text(R.string.select_screen).assertIsDisplayed()
        text(R.string.cancel).performClick()
        text(R.string.select_screen).assertDoesNotExist()
        text(R.string.target).performClick()
        text(R.string.select_screen).performClick()
        compose.onNodeWithText(option).performClick()
        compose.runOnIdle {
            assertEquals(listOf("target:DISPLAY", "dismissDisplays", "target:DISPLAY", "display:1"), events)
        }
    }

    @Test fun trackpadSensitivityCanReturnToTheStandardValues() {
        show()
        text(R.string.more).performClick()
        text(R.string.trackpad_sensitivity).performClick()
        text(R.string.restore_standard).assertIsEnabled().performClick()
        text(R.string.restore_standard).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.trackpad_cursor_speed, 100)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.trackpad_scroll_speed, 100)).assertIsDisplayed()
        text(R.string.save).performClick()
        compose.runOnIdle { assertEquals(listOf("save:100,100"), events) }
    }
}
