package me.mallows.komado

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.KeyboardInputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteKeyboardInputTypeTest {
    @Test fun unknownAndSecureFieldsDisableTextSuggestions() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true }, { true })
            fun attributes() = EditorInfo().also { keyboard.onCreateInputConnection(it) }
            fun variation() = attributes().inputType and InputType.TYPE_MASK_VARIATION

            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, variation())
            keyboard.setInputType(KeyboardInputType.TEXT)
            assertEquals(InputType.TYPE_TEXT_VARIATION_NORMAL, variation())
            assertTrue(attributes().inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
            keyboard.setInputType(KeyboardInputType.SECURE)
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, variation())
            keyboard.setInputType(KeyboardInputType.UNKNOWN)
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD, variation())
            keyboard.close()
        }
    }

    @Test fun changingFieldTypeDiscardsTheOldComposition() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val sent = mutableListOf<String>()
                var discarded = 0
                val keyboard = RemoteKeyboardView(activity, sendKey = { _, _ -> true },
                    sendText = { sent.add(it); true }, onCompositionDiscarded = { discarded++ })
                activity.setContentView(keyboard)
                assertTrue(keyboard.requestFocus())
                keyboard.setInputType(KeyboardInputType.TEXT)
                val old = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                assertTrue(old.setComposingText("変換中", 1))
                assertEquals("変換中", keyboard.composingText)
                keyboard.setInputType(KeyboardInputType.SECURE)
                assertEquals(1, discarded)
                assertEquals("", keyboard.composingText)
                assertFalse(old.finishComposingText())
                assertFalse(old.commitText("変換中", 1))
                assertTrue(sent.isEmpty())
                val next = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                assertTrue(next.setComposingText("秘密", 1))
                assertEquals("", keyboard.composingText)
                assertTrue(next.commitText("新しい入力", 1))
                assertEquals(listOf("新しい入力"), sent)
                keyboard.close()
            }
        }
    }
}
