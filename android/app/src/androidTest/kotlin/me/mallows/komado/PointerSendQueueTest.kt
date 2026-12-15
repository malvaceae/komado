package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerClickCodec
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerDragCodec
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.PointerMoveCodec
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.DataChannel
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PointerSendQueueTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun onlyLatestMoveWaitsForTheQueueAndDiscreteInputKeepsItsOrder() {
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
                val task = executor.submit {
                    server.acceptAuthenticated(device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        streamTestVideo(socket, codec = "VP8") { assertEquals(-1, socket.inputStream.read()) }
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                    compose.waitUntil(25_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    lateinit var session: AndroidMediaSession
                    lateinit var channel: BufferedChannel
                    scenario.onActivity { activity ->
                        session = VideoActivity::class.java.getDeclaredField("media").apply { isAccessible = true }
                            .get(activity) as AndroidMediaSession
                        val field = AndroidMediaSession::class.java.getDeclaredField("channel").apply { isAccessible = true }
                        channel = BufferedChannel(field.get(session) as DataChannel)
                        field.set(session, null)
                        session.onDataChannel(channel)
                    }
                    val newest = PointerMove(3, 1, 600_000, 500_000)
                    scenario.onActivity {
                        assertTrue(session.sendMove(PointerMove(1, 1, 400_000, 500_000)))
                        assertTrue(session.sendMove(PointerMove(2, 1, 500_000, 500_000)))
                        assertTrue(session.sendMove(newest))
                        assertTrue(channel.sent.isEmpty())
                        channel.drain()
                    }
                    val click = PointerClick(5, 1, newest.x, newest.y, PointerClick.Button.LEFT)
                    val drag = listOf(
                        PointerDrag(7, 1, 600_000, 500_000, PointerDrag.Phase.BEGIN),
                        PointerDrag(8, 1, 610_000, 500_000, PointerDrag.Phase.MOVE),
                        PointerDrag(9, 1, 620_000, 500_000, PointerDrag.Phase.END),
                    )
                    scenario.onActivity {
                        assertEquals(newest, PointerMoveCodec.decode(channel.sent.single()))
                        channel.queue()
                        assertTrue(session.sendMove(PointerMove(4, 1, 590_000, 500_000)))
                        assertTrue(session.sendClick(click))
                        assertTrue(session.sendMove(PointerMove(6, 1, 600_000, 500_000)))
                        drag.forEach { assertTrue(session.sendDrag(it)) }
                        channel.drain()
                    }
                    scenario.onActivity {
                        assertEquals(5, channel.sent.size)
                        assertEquals(click, PointerClickCodec.decode(channel.sent[1]))
                        assertEquals(drag, channel.sent.drop(2).map(PointerDragCodec::decode))
                    }
                }
                task.get(15, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private class BufferedChannel(private val original: DataChannel) : DataChannel(0) {
        val sent = mutableListOf<ByteArray>()
        private var observer: Observer? = null
        private var buffered = 1_024L

        override fun label(): String = original.label()
        override fun state(): State = original.state()
        override fun bufferedAmount(): Long = buffered
        override fun registerObserver(observer: Observer) { this.observer = observer }
        override fun unregisterObserver() { observer = null; original.unregisterObserver() }
        override fun dispose() = original.dispose()
        override fun send(buffer: Buffer): Boolean {
            sent.add(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
            return true
        }

        fun queue() { buffered = 1_024 }
        fun drain() {
            val previous = buffered
            buffered = 0
            observer?.onBufferedAmountChange(previous)
        }
    }
}
