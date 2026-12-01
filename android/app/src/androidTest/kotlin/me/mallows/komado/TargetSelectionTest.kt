package me.mallows.komado

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.security.DeviceSigningKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class TargetSelectionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val display = DisplayInfo(9, 1920, 1080, "Studio Display")
    private val app = ApplicationInfo(42, "Editor")

    @Test fun cancelKeepsSharingAndRemovedDisplayReturnsToPicker() = selectAndReconnect(displayTarget = true)
    @Test fun terminatedApplicationReturnsToPicker() = selectAndReconnect(displayTarget = false)

    private fun selectAndReconnect(displayTarget: Boolean) {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val drop = CountDownLatch(1)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            val store = HostStore(context)
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    fun accept(): SSLSocket = (server.listener.accept() as SSLSocket).apply {
                        soTimeout = 35_000
                        assertEquals(SignalMessage.Authenticate(device), receiveSignal(this))
                        sendSignal(this, SignalMessage.Challenge(ByteArray(32)))
                        receiveSignal(this) as SignalMessage.Proof
                        sendSignal(this, SignalMessage.Accepted(device))
                    }
                    accept().use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        stream(socket) {
                            if (displayTarget) repeat(2) {
                                assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            }
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        if (displayTarget) {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display)))
                            assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
                        } else {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, listOf(app)))
                            var message = receiveSignal(socket)
                            if (message == SignalMessage.ApplicationIcon(app.id)) {
                                sendSignal(socket, SignalMessage.ApplicationIconResult(app.id, ByteArray(0)))
                                message = receiveSignal(socket)
                            }
                            assertEquals(SignalMessage.StartApplicationControl(app.id), message)
                        }
                        stream(socket) {
                            assertTrue(drop.await(30, TimeUnit.SECONDS))
                            socket.close()
                        }
                    }
                    accept().use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        if (displayTarget) {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(listOf(display.copy(id = 8))))
                        } else {
                            assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                        }
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        stream(socket) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        assertEquals(SignalMessage.ListApplications(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Applications(0, emptyList()))
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    fun ready() {
                        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
                        compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
                    }
                    fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun choices() {
                        click(R.string.more)
                        click(R.string.change_target)
                        click(if (displayTarget) R.string.select_screen else R.string.select_whole_application)
                    }
                    ready()
                    choices()
                    if (displayTarget) {
                        val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                        fun waitForDisplay() = compose.waitUntil(10_000) {
                            compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty()
                        }
                        waitForDisplay()
                        click(R.string.cancel)
                        ready()
                        choices()
                        waitForDisplay()
                        compose.onNodeWithText(name).performClick()
                    } else {
                        compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.name)).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(app.name).performClick()
                    }
                    ready()
                    drop.countDown()
                    val desktop = context.getString(R.string.open_desktop)
                    compose.waitUntil(30_000) { compose.onAllNodes(hasText(context.getString(R.string.application_search))).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(desktop).assertIsDisplayed().performClick()
                    ready()
                    scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                    task.get(30, TimeUnit.SECONDS)
                }
            } finally {
                drop.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun stream(socket: SSLSocket, whileSharing: () -> Unit) {
        val egl = EglBase.create()
        val factory = MediaFactory.create(context, egl.eglBaseContext)
        val frames = Executors.newSingleThreadScheduledExecutor()
        val gathered = CountDownLatch(1)
        val sender = requireNotNull(factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered)))
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("selection-test", source)
        val channel = requireNotNull(sender.createDataChannel("control", DataChannel.Init()))
        try {
            checkNotNull(sender.addTrack(track, listOf("screen")))
            val offer = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offer), MediaConstraints())
            val local = CompletableFuture<Unit>()
            sender.setLocalDescription(DescriptionObserver(set = local), offer.get(10, TimeUnit.SECONDS))
            local.get(10, TimeUnit.SECONDS)
            assertTrue(gathered.await(10, TimeUnit.SECONDS))
            sendSignal(socket, SignalMessage.Offer(sender.localDescription.description))
            val answer = receiveSignal(socket) as SignalMessage.Answer
            val remote = CompletableFuture<Unit>()
            sender.setRemoteDescription(DescriptionObserver(set = remote), SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
            remote.get(10, TimeUnit.SECONDS)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (channel.state() != DataChannel.State.OPEN && System.nanoTime() < deadline) Thread.sleep(50)
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
            source.capturerObserver.onCapturerStarted(true)
            frames.scheduleWithFixedDelay({
                val frame = VideoFrame(JavaI420Buffer.allocate(320, 240), 0, System.nanoTime())
                try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
            }, 0, 100, TimeUnit.MILLISECONDS)
            whileSharing()
        } finally {
            frames.shutdownNow()
            frames.awaitTermination(5, TimeUnit.SECONDS)
            source.capturerObserver.onCapturerStopped()
            channel.dispose()
            sender.close()
            track.dispose()
            source.dispose()
            sender.dispose()
            factory.dispose()
            egl.release()
        }
    }
}
