package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ScreenMessageTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun blockedKeyShowsTheWholeGuidanceOnScreen() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val ready = CountDownLatch(1)
        val notify = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            ready.countDown()
                            assertTrue(notify.await(30, TimeUnit.SECONDS))
                            val blocked = "[\"1\",\"keyboard.key.blocked\"]".toByteArray()
                            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(blocked), false)))
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    assertTrue(ready.await(30, TimeUnit.SECONDS))
                    notify.countDown()
                    val message = context.getString(R.string.keyboard_key_blocked)
                    compose.waitUntil(10_000) { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(message).assertIsDisplayed()
                    scenario.onActivity { it.finish() }
                    task.get(15, TimeUnit.SECONDS)
                }
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }
}
