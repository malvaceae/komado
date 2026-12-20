package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PointerSendQueueTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun onlyLatestMoveWaitsForTheQueueAndDiscreteInputKeepsItsOrder() = withChannel { scenario, session, channel ->
        val newest = PointerMove(3, 1, 600_000, 500_000)
        scenario.onActivity {
            assertTrue(session.sendPointer(PointerMove(1, 1, 400_000, 500_000)))
            assertTrue(session.sendPointer(PointerMove(2, 1, 500_000, 500_000)))
            assertTrue(session.sendPointer(newest))
            assertTrue(channel.sent.isEmpty())
            channel.drain()
        }
        val click = PointerClick(5, 1, newest.x, newest.y, PointerClick.Button.LEFT)
        val begin = PointerDrag(7, 1, 600_000, 500_000, PointerDrag.Phase.BEGIN)
        val move = PointerDrag(8, 1, 610_000, 500_000, PointerDrag.Phase.MOVE)
        val latest = move.copy(sequence = 9, x = 620_000)
        val last = move.copy(sequence = 11, x = 640_000)
        val end = PointerDrag(12, 1, 650_000, 500_000, PointerDrag.Phase.END)
        scenario.onActivity {
            assertEquals(newest, TestHost.read<PointerMove>(channel.sent.single()))
            channel.queue()
            assertTrue(session.sendPointer(PointerMove(4, 1, 590_000, 500_000)))
            assertTrue(session.sendPointer(click))
            assertTrue(session.sendPointer(PointerMove(6, 1, 600_000, 500_000)))
            assertTrue(session.sendPointer(begin))
            assertTrue(session.sendPointer(move))
            assertTrue(session.sendPointer(latest))
            assertEquals(3, channel.sent.size)
            channel.drain()
        }
        scenario.onActivity {
            assertEquals(latest, TestHost.read<PointerDrag>(channel.sent.last()))
            channel.queue()
            assertTrue(session.sendPointer(move.copy(sequence = 10, x = 630_000)))
            assertTrue(session.sendPointer(last))
            assertTrue(session.sendPointer(end))
            assertEquals(end, TestHost.read<PointerDrag>(channel.sent.last()))
            channel.drain()
        }
        scenario.onActivity {
            assertEquals(click, TestHost.read<PointerClick>(channel.sent[1]))
            assertEquals(listOf(begin, latest, last, end), channel.sent.drop(2).map(TestHost::input))
        }
    }

    @Test fun dragKeepsOnlyTheLatestWaitingPositionAndNeverDelaysReleaseForAnAck() = withChannel { scenario, session, channel ->
        val begin = PointerDrag(1, 1, 0, 0, PointerDrag.Phase.BEGIN)
        val moves = (2L..40L).map { begin.copy(sequence = it, x = it.toInt() * 100, phase = PointerDrag.Phase.MOVE) }
        val last = moves.last().copy(sequence = 41, x = 4100)
        val end = last.copy(sequence = 42, phase = PointerDrag.Phase.END)
        var sent = 0
        scenario.onActivity {
            channel.drain()
            assertTrue(session.sendPointer(begin))
            moves.forEach { assertTrue(session.sendPointer(it)) }
            sent = channel.sent.size
            assertTrue(sent in 3 until moves.size)
            assertEquals(listOf(begin) + moves.take(sent - 1), channel.sent.map(TestHost::input))
            channel.acknowledge(moves.first().sequence)
        }
        scenario.onActivity {
            assertEquals(sent + 1, channel.sent.size)
            assertEquals(moves.last(), TestHost.read<PointerDrag>(channel.sent.last()))
            assertTrue(session.sendPointer(last))
            channel.acknowledge(moves.first().sequence)
        }
        scenario.onActivity {
            assertEquals(sent + 1, channel.sent.size)
            assertTrue(session.sendPointer(end))
            assertEquals(listOf(last, end), channel.sent.drop(sent + 1).map(TestHost::input))
            channel.acknowledge(moves[1].sequence)
        }
        scenario.onActivity {
            assertEquals(sent + 3, channel.sent.size)
            assertTrue(session.sendPointer(begin.copy(sequence = 43)))
            val next = last.copy(sequence = 44)
            assertTrue(session.sendPointer(next))
            assertEquals(next, TestHost.read<PointerDrag>(channel.sent.last()))
        }
    }

    private fun withChannel(verify: (ActivityScenario<VideoActivity>, AndroidMediaSession, BufferedChannel) -> Unit) {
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
                    verify(scenario, session, channel)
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

        fun acknowledge(sequence: Long) {
            val message = """["1","pointer.drag.ack","$sequence"]""".encodeToByteArray()
            observer?.onMessage(Buffer(ByteBuffer.wrap(message), false))
        }

        fun queue() { buffered = 1_024 }
        fun drain() {
            val previous = buffered
            buffered = 0
            observer?.onBufferedAmountChange(previous)
        }
    }
}
