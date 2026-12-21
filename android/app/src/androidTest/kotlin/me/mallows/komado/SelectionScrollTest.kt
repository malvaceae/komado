package me.mallows.komado

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.mallows.komado.protocol.WindowInfo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SelectionScrollTest {
    @get:Rule val compose = createComposeRule()

    @Test fun windowListKeepsItsPositionAfterTheSharedScreenReplacesIt() {
        val windows = (1L..40L).map { WindowInfo(it, 800, 600, "App", "Window $it", onScreen = true, applicationId = 1) }
        val grid = LazyGridState()
        val showingList = mutableStateOf(true)
        compose.setContent {
            KomadoTheme {
                if (showingList.value) {
                    WindowSelectionScreen("Mac", windows, null, emptyMap(), loading = false, canControl = true, notice = null,
                        onViewWindow = null, onRetry = null, query = "", onQueryChange = {}, onBack = {}, onLaunch = {},
                        onDesktop = {}, onDisplay = {}, onWindow = {}, onApplication = {}, onWindowAction = { _, _ -> }, gridState = grid)
                } else Text("Shared screen")
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Window 35"))
        compose.onNodeWithText("Window 35").assertIsDisplayed()
        val index = compose.runOnIdle { grid.firstVisibleItemIndex }
        assertTrue(index > 0)
        compose.runOnIdle { showingList.value = false }
        compose.onNodeWithText("Shared screen").assertIsDisplayed()
        compose.runOnIdle { showingList.value = true }
        compose.onNodeWithText("Window 35").assertIsDisplayed()
        compose.runOnIdle { assertTrue(grid.firstVisibleItemIndex == index) }
    }
}
