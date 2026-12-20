package me.mallows.komado

import android.content.res.Configuration
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.KeyboardField
import me.mallows.komado.protocol.KeyboardFocus
import me.mallows.komado.protocol.SpecialKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteKeyboardConnectionTest {
    @Test fun tabHoldsTheVeryNextCharacterBeforeTheImeCanUseTheOldField() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val keys = mutableListOf<SpecialKey>()
            lateinit var keyboard: RemoteKeyboardView
            keyboard = RemoteKeyboardView(instrumentation.targetContext, { key, _ ->
                keys.add(key)
                keyboard.expectFocus(3, fromTab = true)
                true
            }, { _, _ -> true }, requestPreview = { 2 })
            val editor = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            val tab = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
            assertTrue(editor.setComposingText("あ", 1))
            assertFalse(keyboard.onKeyPreIme(tab.keyCode, tab))
            assertTrue(keys.isEmpty())
            assertTrue(editor.finishComposingText())
            assertFalse(keyboard.onKeyPreIme(tab.keyCode, tab))
            val next = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
            assertTrue(keyboard.onKeyPreIme(next.keyCode, next))
            assertTrue(keys.isEmpty())
            assertTrue(keyboard.onKeyDown(tab.keyCode, tab))
            assertTrue(keyboard.onKeyUp(tab.keyCode, KeyEvent.changeAction(tab, KeyEvent.ACTION_UP)))
            assertEquals(listOf(SpecialKey.TAB), keys)
            keyboard.close()
        }
    }

    @Test fun aNewFieldOfTheSameTypeInvalidatesTheConfirmedFocusAndItsDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true }, { _, _ -> true },
                requestPreview = { 2 })
            keyboard.expectFocus(1)
            keyboard.confirmFocus(KeyboardFocus(1, KeyboardField.TEXT))
            assertEquals(1L, keyboard.inputFocus)
            val editor = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(editor.setComposingText("あ", 1))
            keyboard.setField(KeyboardField.TEXT)
            assertNull(keyboard.inputFocus)
            assertFalse(editor.commitText("あ", 1))
            keyboard.close()
        }
    }

    @Test fun onlyTheRequestedFocusCanReleaseHardwareKeysInOrder() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val received = mutableListOf<Pair<Int, Int>>()
            lateinit var keyboard: RemoteKeyboardView
            scenario.onActivity { activity ->
                val frame = object : FrameLayout(activity) {
                    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
                        received.add(event.action to event.keyCode)
                        return true
                    }
                }
                keyboard = RemoteKeyboardView(activity, { _, _ -> true }, { _, _ -> true }, requestPreview = { null })
                frame.addView(keyboard)
                activity.setContentView(frame)
                assertTrue(keyboard.requestFocus())
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val events = listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_ENTER).flatMap { code ->
                listOf(KeyEvent.ACTION_DOWN to code, KeyEvent.ACTION_UP to code)
            }
            scenario.onActivity {
                assertTrue(keyboard.hasWindowFocus())
                keyboard.expectFocus(4)
                for ((action, code) in events) assertTrue(keyboard.onKeyPreIme(code, KeyEvent(action, code)))
                keyboard.confirmFocus(KeyboardFocus(3, KeyboardField.PASSWORD))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertTrue(received.isEmpty())
                keyboard.confirmFocus(KeyboardFocus(4, KeyboardField.TEXT))
                keyboard.confirmFocus(KeyboardFocus(4, KeyboardField.TEXT))
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertEquals(events, received)
                keyboard.close()
            }
        }
    }

    @Test fun rejectedOrSupersededFocusNeverReusesPendingInput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var rejected = 0
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true }, { _, _ -> true },
                onTextRejected = { rejected++ }, requestPreview = { null })
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
            keyboard.expectFocus(1)
            assertTrue(keyboard.onKeyPreIme(down.keyCode, down))
            keyboard.expectFocus(2)
            assertEquals(1, rejected)
            keyboard.confirmFocus(KeyboardFocus(1, KeyboardField.PASSWORD))
            assertTrue(keyboard.onKeyPreIme(down.keyCode, down))
            keyboard.confirmFocus(KeyboardFocus(2, null))
            assertEquals(2, rejected)
            keyboard.expectFocus(3)
            assertTrue(keyboard.onKeyPreIme(down.keyCode, down))
            keyboard.cancelPendingKeys()
            keyboard.confirmFocus(KeyboardFocus(3, KeyboardField.PASSWORD))
            assertEquals(3, rejected)
            val editor = EditorInfo()
            requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_CLASS_TEXT, editor.inputType)
            keyboard.close()
        }
    }

    @Test fun passwordFieldsStartANewInputSessionWithoutCommittingThePreviousDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var sequence = 0L
            var rejected = 0
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { text, _ -> sent.add(text) }, onTextRejected = { rejected++ }, requestPreview = { ++sequence })
            val editor = EditorInfo()
            val previous = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertTrue(previous.setComposingText("まえ", 1))
            keyboard.setField(KeyboardField.PASSWORD)
            assertFalse(previous.commitText("前", 1))
            assertEquals(1, rejected)
            assertNull(keyboard.previewText)
            val secure = requireNotNull(keyboard.onCreateInputConnection(editor))
            val passwordType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            assertEquals(passwordType, editor.inputType)
            assertTrue(secure.setComposingText("あ", 1))
            keyboard.confirmPreview(sequence)
            assertEquals("••••", keyboard.previewText)
            keyboard.setField(KeyboardField.PASSWORD)
            assertTrue(secure.commitText("あ", 1))
            keyboard.selectModifiers(1)
            requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_NULL, editor.inputType)
            keyboard.selectModifiers(0)
            requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(passwordType, editor.inputType)
            keyboard.setField(KeyboardField.TEXT)
            val regular = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_CLASS_TEXT, editor.inputType)
            assertTrue(regular.setComposingText("あと", 1))
            keyboard.confirmPreview(sequence)
            assertEquals("あと", keyboard.previewText)
            assertEquals(listOf("あ"), sent)
            assertEquals(1, rejected)
            keyboard.close()
        }
    }

    @Test fun changingFieldWhileTheImeProcessesAKeyReportsOnlyInterruptedInput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var rejected = 0
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { _, _ -> true }, onTextRejected = { rejected++ }, requestPreview = { null })
            val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
            val editor = EditorInfo()
            val previous = requireNotNull(keyboard.onCreateInputConnection(editor))
            keyboard.onKeyPreIme(event.keyCode, event)
            keyboard.setField(KeyboardField.PASSWORD)
            assertEquals(1, rejected)
            assertFalse(previous.commitText("a", 1))
            val secure = requireNotNull(keyboard.onCreateInputConnection(editor))
            keyboard.onKeyPreIme(event.keyCode, event)
            assertTrue(secure.commitText("a", 1))
            keyboard.setField(KeyboardField.TEXT)
            assertEquals(1, rejected)
            keyboard.close()
        }
    }

    @Test fun modifierModeSendsSingleKeysAndDoesNotReinterpretPendingComposition() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext,
                { key, modifiers -> sent.add("$key-$modifiers") }, { text, _ -> sent.add(text) }, requestPreview = { 1L })
            val editor = EditorInfo()
            val composing = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertTrue(composing.setComposingText("あ", 1))
            keyboard.selectModifiers(4)
            assertEquals(listOf("あ"), sent)
            assertFalse(composing.commitText("t", 1))
            val input = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_NULL, editor.inputType)
            assertFalse(input.setComposingText("t", 1))
            assertFalse(input.commitText("abc", 1))
            assertFalse(input.commitText("あ", 1))
            assertTrue(input.commitText("t", 1))
            assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
            assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)))
            keyboard.selectModifiers(5)
            assertTrue(input.deleteSurroundingText(1, 0))
            keyboard.selectModifiers(8)
            assertTrue(input.commitText("b", 1))
            keyboard.selectModifiers(0)
            assertFalse(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C)))
            val normal = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_CLASS_TEXT, editor.inputType)
            assertTrue(normal.commitText("日本語", 1))
            assertEquals(listOf("あ", "T-4", "A-4", "BACKSPACE-5", "B-8", "日本語"), sent)
            keyboard.close()
        }
    }

    @Test fun keyboardAllowsConversionAndLineBreaksWithoutRequestingAutocorrection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true }, { text, _ -> sent.add(text) }, requestPreview = { 1L })
            val editor = EditorInfo()
            val input = requireNotNull(keyboard.onCreateInputConnection(editor))
            assertEquals(InputType.TYPE_CLASS_TEXT, editor.inputType)
            assertEquals(EditorInfo.IME_ACTION_NONE, editor.imeOptions and EditorInfo.IME_MASK_ACTION)
            assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            assertTrue(input.setComposingText("te", 1))
            assertTrue(input.commitText("teh ", 1))
            assertTrue(input.setComposingText("にほん", 1))
            assertTrue(input.commitText("日本\n語", 1))
            assertEquals(listOf("teh ", "日本\n語"), sent)
            keyboard.close()
        }
    }

    @Test fun showsOnlyConfirmedCompositionAndClearsItAfterCommitCancelAndClose() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var sequence = 0L
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { text, _ -> sent.add(text) }, requestPreview = { ++sequence })
            val input = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(input.setComposingText("にほん", 1))
            assertEquals("••••", keyboard.previewText)
            keyboard.confirmPreview(1)
            assertEquals("にほん", keyboard.previewText)
            assertTrue(sent.isEmpty())
            assertTrue(input.commitText("日本", 1))
            assertNull(keyboard.previewText)
            assertTrue(input.setComposingText("ご", 1))
            assertTrue(input.setComposingText("", 1))
            keyboard.confirmPreview(2)
            assertNull(keyboard.previewText)
            val next = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(next.setComposingText("もじ", 1))
            input.closeConnection()
            keyboard.confirmPreview(3)
            assertEquals("もじ", keyboard.previewText)
            assertTrue(next.finishComposingText())
            assertNull(keyboard.previewText)
            assertTrue(next.setComposingText("入力", 1))
            keyboard.hidePreview()
            keyboard.confirmPreview(4)
            assertEquals("••••", keyboard.previewText)
            keyboard.close()
            assertNull(keyboard.previewText)
            assertEquals(listOf("日本", "もじ"), sent)
        }
    }

    @Test fun rotationFinishesTheCurrentCompositionOnceBeforeTheNextEdit() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var sequence = 0L
            val sent = mutableListOf<Pair<String, Long?>>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { text, start -> sent.add(text to start) }, requestPreview = { ++sequence })
            val input = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            val config = Configuration(keyboard.resources.configuration)
            assertTrue(input.setComposingText("あ", 1))
            keyboard.dispatchConfigurationChanged(config)
            assertTrue(sent.isEmpty())
            config.orientation = if (config.orientation == Configuration.ORIENTATION_PORTRAIT)
                Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            keyboard.dispatchConfigurationChanged(config)
            assertNull(keyboard.previewText)
            assertTrue(input.finishComposingText())
            assertTrue(input.setComposingText("か", 1))
            assertTrue(input.commitText("か", 1))
            assertEquals(listOf("あ" to 1L, "か" to 2L), sent)
            keyboard.close()
        }
    }

    @Test fun commitsKeepTheirOriginalCompositionWhenInputConnectionsOverlap() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var sequence = 0L
            val sent = mutableListOf<Pair<String, Long?>>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { text, start -> sent.add(text to start) }, requestPreview = { ++sequence })
            val previous = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(previous.setComposingText("まえ", 1))
            val next = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(next.setComposingText("つぎ", 1))
            assertTrue(previous.commitText("前", 1))
            keyboard.confirmPreview(2)
            assertEquals("つぎ", keyboard.previewText)
            assertTrue(keyboard.finishComposition())
            assertTrue(next.finishComposingText())
            assertNull(keyboard.previewText)
            assertTrue(next.commitText("後", 1))
            assertEquals(listOf("前" to 1L, "つぎ" to 2L, "後" to null), sent)
            keyboard.close()
        }
    }

    @Test fun aCompositionWithoutATargetCannotLeakIntoTheNextField() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var rejected = 0
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true },
                { text, _ -> sent.add(text) }, onTextRejected = { rejected++ }, requestPreview = { null })
            val input = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(input.setComposingText("前", 1))
            assertTrue(keyboard.finishComposition())
            assertEquals(1, rejected)
            assertNull(keyboard.previewText)
            assertTrue(input.commitText("次", 1))
            assertEquals(listOf("次"), sent)
            keyboard.close()
        }
    }

    @Test fun previousConnectionRemainsUsableUntilTheSystemClosesIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val sent = mutableListOf<String>()
            val keyboard = RemoteKeyboardView(instrumentation.targetContext, { _, _ -> true }, { text, _ -> sent.add(text) }, requestPreview = { 1L })
            val previous = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            val next = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
            assertTrue(previous.setComposingText("にほん", 1))
            assertTrue(previous.commitText("日本", 1))
            assertEquals(listOf("日本"), sent)
            previous.closeConnection()
            assertFalse(previous.commitText("古い入力", 1))
            assertTrue(next.commitText("語", 1))
            keyboard.close()
            assertFalse(next.commitText("終了後", 1))
            assertEquals(listOf("日本", "語"), sent)
        }
    }

    @Test fun losingFocusClosesEveryConnection() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val sent = mutableListOf<String>()
                val keyboard = RemoteKeyboardView(activity, { _, _ -> true }, { text, _ -> sent.add(text) }, requestPreview = { 1L })
                val other = EditText(activity)
                activity.setContentView(LinearLayout(activity).apply { addView(keyboard); addView(other) })
                assertTrue(keyboard.requestFocus())
                val first = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                val second = requireNotNull(keyboard.onCreateInputConnection(EditorInfo()))
                assertTrue(other.requestFocus())
                assertFalse(first.commitText("古い入力", 1))
                assertFalse(second.commitText("古い入力", 1))
                assertTrue(sent.isEmpty())
                keyboard.close()
            }
        }
    }
}
