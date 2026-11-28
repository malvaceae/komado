package me.mallows.komado

import android.content.Intent
import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SpecialKey
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoActivityKeyFailureTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun keyboardSendFailureEndsSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.CONTROL_MODE, true)
        ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val send = activity.javaClass.getDeclaredMethod("sendRemoteKey", SpecialKey::class.java, Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                val keyboard = RemoteKeyboardView(activity, sendKey = { key, modifiers -> send.invoke(activity, key, modifiers) as Boolean },
                    sendText = { false })
                readyWithoutChannel(activity)
                assertFalse(keyboard.onKeyDown(KeyEvent.KEYCODE_MOVE_HOME, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_HOME)))
                assertFalse(field(activity, "active").getBoolean(activity))
            }
            compose.onNodeWithText(context.getString(R.string.screen_disconnected)).assertIsDisplayed()
        }
    }

    @Test fun specialKeySendFailureEndsSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.CONTROL_MODE, true)
        ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
            scenario.onActivity { readyWithoutChannel(it) }
            compose.onNodeWithText("Esc").performScrollTo().performClick()
            scenario.onActivity { assertFalse(field(it, "active").getBoolean(it)) }
            compose.onNodeWithText(context.getString(R.string.screen_disconnected)).assertIsDisplayed()
        }
    }

    private fun readyWithoutChannel(activity: VideoActivity) {
        field(activity, "active").setBoolean(activity, true)
        field(activity, "firstFrameShown").setBoolean(activity, true)
        field(activity, "captureRevision").set(activity, 1L)
        activity.javaClass.getDeclaredMethod("updateControlAvailability").apply { isAccessible = true }.invoke(activity)
    }
    private fun field(target: Any, name: String) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
}
