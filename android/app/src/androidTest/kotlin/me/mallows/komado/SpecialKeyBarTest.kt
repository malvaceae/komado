package me.mallows.komado

import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.KeyboardKeyCodec
import me.mallows.komado.protocol.KeyboardTextCodec
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.KeyboardTextResultCodec
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.WindowInfo
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SpecialKeyBarTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun shortcutsUseSelectedModifiersOnceAndRestoreTheKeyboard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val control = CompletableFuture<DataChannel>()
                val stream = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        val window = WindowInfo(1, 320, 240, "Editor", "Document", true, 123)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window)))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            control.complete(channel)
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CHOOSE_APPLICATION, true).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    val command = compose.onNodeWithContentDescription(context.getString(R.string.modifier_command))
                    val shift = compose.onNodeWithContentDescription(context.getString(R.string.modifier_shift))
                    val letter = hasText("T") and isEnabled()
                    fun waitForKeyboard(visible: Boolean) {
                        compose.waitUntil(10_000) {
                            var open = false
                            scenario.onActivity {
                                open = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                            }
                            open == visible
                        }
                    }
                    fun pressPhysicalKey(keyCode: Int, modifiers: Int = 0) {
                        val downTime = SystemClock.uptimeMillis()
                        instrumentation.sendKeySync(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0, modifiers))
                        instrumentation.sendKeySync(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0))
                    }
                    compose.waitUntil(15_000) { compose.onAllNodes(hasText("Document")).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText("Document").performClick()
                    compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    waitForKeyboard(false)
                    val channel = control.get(10, TimeUnit.SECONDS)
                    val physicalShortcut = channel.nextMessage()
                    pressPhysicalKey(KeyEvent.KEYCODE_T, KeyEvent.META_CTRL_ON)
                    val physicalKey = KeyboardKeyCodec.decode(physicalShortcut.get(5, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.T, physicalKey.key)
                    assertEquals(4, physicalKey.modifiers)
                    val physicalText = channel.nextMessage()
                    pressPhysicalKey(KeyEvent.KEYCODE_A)
                    val text = KeyboardTextCodec.decode(physicalText.get(5, TimeUnit.SECONDS))
                    assertEquals("a", text.text)
                    assertEquals(physicalKey.sequence + 1, text.sequence)
                    val ack = KeyboardTextResultCodec.encode(KeyboardTextResult(text.sequence, posted = true))
                    assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(ack), false)))
                    val fallbackMessage = channel.nextMessage()
                    scenario.onActivity { activity ->
                        val focused = activity.window.decorView.findFocus() as RemoteKeyboardView
                        assertTrue(BaseInputConnection(focused, false).commitText("日本語😀", 1))
                    }
                    val fallback = KeyboardTextCodec.decode(fallbackMessage.get(5, TimeUnit.SECONDS))
                    assertEquals("日本語😀", fallback.text)
                    assertEquals(text.sequence + 1, fallback.sequence)
                    val fallbackAck = KeyboardTextResultCodec.encode(KeyboardTextResult(fallback.sequence, posted = true))
                    assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(fallbackAck), false)))
                    val returnMessage = channel.nextMessage()
                    pressPhysicalKey(KeyEvent.KEYCODE_ENTER)
                    val returnKey = KeyboardKeyCodec.decode(returnMessage.get(5, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.ENTER, returnKey.key)
                    assertEquals(fallback.sequence + 1, returnKey.sequence)
                    val keypadMessage = channel.nextMessage()
                    pressPhysicalKey(KeyEvent.KEYCODE_NUMPAD_ENTER)
                    val keypadKey = KeyboardKeyCodec.decode(keypadMessage.get(5, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.KEYPADENTER, keypadKey.key)
                    assertEquals(returnKey.sequence + 1, keypadKey.sequence)
                    waitForKeyboard(false)
                    compose.onNode(keyboard).performClick()
                    waitForKeyboard(true)
                    command.performScrollTo().performClick().assertIsSelected()
                    waitForKeyboard(false)
                    compose.waitUntil(10_000) { compose.onAllNodes(letter).fetchSemanticsNodes().size == 1 }
                    shift.performScrollTo().performClick().assertIsSelected()
                    val message = channel.nextMessage()
                    compose.onNode(letter).performClick()
                    val shortcut = KeyboardKeyCodec.decode(message.get(10, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.T, shortcut.key)
                    assertEquals(9, shortcut.modifiers)
                    assertEquals(keypadKey.sequence + 1, shortcut.sequence)
                    command.assertIsNotSelected()
                    shift.assertIsNotSelected()
                    waitForKeyboard(true)
                    command.performClick()
                    waitForKeyboard(false)
                    command.performClick().assertIsNotSelected()
                    compose.onNode(letter).assertDoesNotExist()
                    waitForKeyboard(true)

                    val following = channel.nextMessage()
                    compose.onNodeWithText("Esc").performScrollTo().performClick()
                    val escape = KeyboardKeyCodec.decode(following.get(10, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.ESCAPE, escape.key)
                    assertEquals(0, escape.modifiers)
                }
                stream.get(15, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }
}
