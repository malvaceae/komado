package me.mallows.komado

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.mallows.komado.protocol.SpecialKey
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpecialKeyBarTest {
    @get:Rule val compose = createComposeRule()

    @Test fun modifiersApplyToKeysAndResetOnDisconnect() {
        var available by mutableStateOf(false)
        val sent = mutableListOf<Pair<SpecialKey, Int>>()
        compose.setContent { KomadoTheme { RemoteKeyBar(available) { key, mask -> sent.add(key to mask); true } } }
        compose.onNodeWithText("Esc").assertIsNotEnabled()
        compose.runOnIdle { available = true }
        compose.onNodeWithContentDescription("Command").performClick()
        compose.onNodeWithContentDescription("Control").performClick()
        compose.onNodeWithText("Esc").performScrollTo().performClick()
        compose.onNodeWithText("Enter").performScrollTo().performClick()
        compose.onNodeWithText("F12").performScrollTo().performClick()
        compose.onNodeWithText("Home").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(SpecialKey.ESCAPE to 5, SpecialKey.ENTER to 5, SpecialKey.F12 to 5, SpecialKey.HOME to 5), sent)
            available = false
        }
        compose.onNodeWithText("Esc").assertIsNotEnabled()
        compose.runOnIdle { available = true }
        compose.onNodeWithText("Esc").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SpecialKey.ESCAPE to 0, sent.last()) }
    }

    @Test fun shortcutPickerSendsTheSelectedKeyAndClosesOnDisconnect() {
        var available by mutableStateOf(true)
        val sent = mutableListOf<Pair<SpecialKey, Int>>()
        compose.setContent { KomadoTheme { RemoteKeyBar(available) { key, mask -> sent.add(key to mask); true } } }
        compose.onNodeWithContentDescription("Control").performClick()
        compose.onNodeWithText("英数字キー").performScrollTo().performClick()
        compose.onNodeWithText("C").performClick()
        compose.runOnIdle { assertEquals(listOf(SpecialKey.C to 4), sent) }
        compose.onNodeWithText("英数字キー").performScrollTo().performClick()
        compose.runOnIdle { available = false }
        compose.onNodeWithText("C").assertDoesNotExist()
    }
}
