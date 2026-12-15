package me.mallows.komado

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompactSelectionTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun recoveryShowsTheReasonWarningAndBothActionsWithLittleHeight() {
        val state = RemoteScreenState().apply {
            ended = true
            status = R.string.mac_accessibility_required
            textDeliveryUnconfirmed = true
            recoveryAction = RecoveryAction.VIEW_ONLY
        }
        val actions = mutableListOf<RecoveryAction>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                KomadoTheme {
                    Box(Modifier.fillMaxWidth().height(144.dp)) {
                        ConnectionStatus(state, { actions.add(it) })
                    }
                }
            }
        }
        fun show(label: Int) = compose.onNodeWithText(context.getString(label)).performScrollTo().assertIsDisplayed()
        show(R.string.mac_accessibility_required)
        show(R.string.text_delivery_unconfirmed)
        show(R.string.retry_view_only).performClick()
        show(R.string.retry_control).performClick()
        compose.runOnIdle {
            state.status = R.string.local_network_connection_failed
            state.recoveryAction = RecoveryAction.NETWORK_SETTINGS
        }
        show(R.string.local_network_connection_failed)
        show(R.string.open_app_settings).performClick()
        show(R.string.retry_connection).performClick()
        compose.runOnIdle {
            assertEquals(listOf(RecoveryAction.VIEW_ONLY, RecoveryAction.RETRY_CONTROL,
                RecoveryAction.NETWORK_SETTINGS, RecoveryAction.RECONNECT), actions)
        }
    }

    @Test fun bothListsKeepTheirActionsWithALargeFontAndLittleHeight() {
        val applications = mutableStateOf(false)
        val selected = mutableListOf<Int>()
        val launch: () -> Unit = { selected.add(R.string.launch_application) }
        val desktop: () -> Unit = { selected.add(R.string.open_desktop) }
        compose.setContent {
            val windowInfo = LocalWindowInfo.current
            val compact = object : WindowInfo by windowInfo {
                override val containerDpSize = DpSize(640.dp, 144.dp)
            }
            CompositionLocalProvider(LocalWindowInfo provides compact,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                KomadoTheme {
                    Box(Modifier.fillMaxWidth().height(144.dp)) {
                        if (applications.value) {
                            ApplicationSelectionScreen("Mac", emptyList(), emptyMap(), loading = false, launchable = false,
                                canLaunch = true, query = "", onQueryChange = {}, onBack = {},
                                onRefresh = { selected.add(R.string.refresh) }, onLaunch = launch, onDesktop = desktop,
                                onApplication = {}, onIcon = {})
                        } else {
                            WindowSelectionScreen("Mac", emptyList(), emptyMap(), loading = false, canControl = true,
                                notice = null, onViewWindow = null, onRetry = null, query = "", onQueryChange = {},
                                onBack = {}, onLaunch = launch, onDesktop = desktop, onWindow = {}, onWindowAction = { _, _ -> })
                        }
                    }
                }
            }
        }
        fun choose(action: Int) {
            compose.onNodeWithContentDescription(context.getString(R.string.connection_menu))
                .performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText(context.getString(action)).performScrollTo().assertIsDisplayed().performClick()
        }
        choose(R.string.launch_application)
        choose(R.string.open_desktop)
        compose.runOnIdle { applications.value = true }
        choose(R.string.refresh)
        choose(R.string.launch_application)
        choose(R.string.open_desktop)
        compose.runOnIdle {
            assertEquals(listOf(R.string.launch_application, R.string.open_desktop, R.string.refresh,
                R.string.launch_application, R.string.open_desktop), selected)
        }
    }
}
