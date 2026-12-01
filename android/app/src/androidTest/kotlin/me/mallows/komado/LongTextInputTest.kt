package me.mallows.komado

import android.content.Intent
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.KeyboardKeyCodec
import me.mallows.komado.protocol.KeyboardTextCodec
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.KeyboardTextResultCodec
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LongTextInputTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun longCompositionKeepsTheFollowingKeyInOrder() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val store = HostStore(context)
        val executor = Executors.newSingleThreadExecutor()
        val completed = CountDownLatch(1)
        val value = "日本語👩‍💻e\u0301\r\n".repeat(2_048)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            assertTrue(store.add(host))
            try {
                val messages = LinkedBlockingQueue<ByteArray>()
                val stream = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { channel ->
                            channel.registerObserver(object : DataChannel.Observer {
                                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                                override fun onStateChange() = Unit
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    messages.add(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
                                }
                            })
                            val sequences = mutableListOf<Long>()
                            val received = StringBuilder()
                            var lastChunk = false
                            while (true) {
                                val frame = requireNotNull(messages.poll(5, TimeUnit.SECONDS))
                                val text = runCatching { KeyboardTextCodec.decode(frame) }.getOrNull()
                                if (text == null) {
                                    val following = KeyboardKeyCodec.decode(frame)
                                    assertEquals(SpecialKey.BACKSPACE, following.key)
                                    assertEquals(sequences.last() + 1, following.sequence)
                                    assertTrue(lastChunk)
                                    break
                                }
                                assertTrue(!lastChunk)
                                lastChunk = text.isLastChunk
                                sequences.add(text.sequence)
                                received.append(text.text)
                            }
                            assertTrue(sequences.size > 64)
                            assertEquals((1L..sequences.size.toLong()).toList(), sequences)
                            assertTrue(received.toString() == value.replace("\r\n", "\n"))
                            for (sequence in sequences) {
                                val ack = KeyboardTextResultCodec.encode(KeyboardTextResult(sequence, posted = true))
                                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(ack), false)))
                            }
                            completed.countDown()
                            assertEquals(-1, socket.inputStream.read())
                        }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(keyboard).performClick()
                    compose.waitUntil(5_000) {
                        var focused = false
                        scenario.onActivity { focused = it.window.decorView.findFocus() is RemoteKeyboardView }
                        focused
                    }
                    scenario.onActivity { activity ->
                        val view = activity.window.decorView.findFocus() as RemoteKeyboardView
                        val input = requireNotNull(view.onCreateInputConnection(EditorInfo()))
                        assertTrue(input.commitText(value, 1))
                        assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
                    }
                    assertTrue(completed.await(15, TimeUnit.SECONDS))
                }
                stream.get(10, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }
}
