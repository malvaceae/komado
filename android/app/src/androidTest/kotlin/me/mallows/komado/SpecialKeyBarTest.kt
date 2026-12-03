package me.mallows.komado

import android.content.Intent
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
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SpecialKeyBarTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun shortcutsUseSelectedModifiersOnceAndRestoreTheKeyboard() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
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
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            control.complete(channel)
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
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
                    compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(keyboard).performClick()
                    waitForKeyboard(true)
                    command.performScrollTo().performClick().assertIsSelected()
                    waitForKeyboard(false)
                    compose.waitUntil(10_000) { compose.onAllNodes(letter).fetchSemanticsNodes().size == 1 }
                    shift.performScrollTo().performClick().assertIsSelected()
                    val message = control.get(10, TimeUnit.SECONDS).nextMessage()
                    compose.onNode(letter).performClick()
                    val shortcut = KeyboardKeyCodec.decode(message.get(10, TimeUnit.SECONDS))
                    assertEquals(SpecialKey.T, shortcut.key)
                    assertEquals(9, shortcut.modifiers)
                    command.assertIsNotSelected()
                    shift.assertIsNotSelected()
                    waitForKeyboard(true)
                    command.performClick()
                    waitForKeyboard(false)
                    command.performClick().assertIsNotSelected()
                    compose.onNode(letter).assertDoesNotExist()
                    waitForKeyboard(true)

                    val following = control.get(10, TimeUnit.SECONDS).nextMessage()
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
