package me.mallows.komado

import android.content.Intent
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.ApplicationInfo
import me.mallows.komado.protocol.DisplayInfo
import me.mallows.komado.protocol.PointerClickCodec
import me.mallows.komado.protocol.SignalMessage
import me.mallows.komado.protocol.WindowInfo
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

    private enum class Removal { BEFORE_LIST, BEFORE_OFFER, AFTER_ANSWER }

    @Test fun cancelKeepsSharingAndRemovedDisplayReturnsToPicker() = selectAndReconnect(displayTarget = true)
    @Test fun displayDisappearingAfterListingReturnsToPicker() = selectAndReconnect(displayTarget = true, removal = Removal.BEFORE_OFFER)
    @Test fun displayDisappearingAfterAnswerReturnsToPicker() = selectAndReconnect(displayTarget = true, removal = Removal.AFTER_ANSWER)
    @Test fun terminatedApplicationReturnsToPicker() = selectAndReconnect(displayTarget = false)

    private fun selectAndReconnect(displayTarget: Boolean, removal: Removal = Removal.BEFORE_LIST) {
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
                    accept(server, device).use { socket ->
                        assertEquals(SignalMessage.StartControl, receiveSignal(socket))
                        stream(socket) {
                            if (displayTarget) repeat(2) { attempt ->
                                assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                                sendSignal(socket, SignalMessage.Displays(if (attempt == 0) emptyList() else listOf(display)))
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
                    accept(server, device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        if (displayTarget) {
                            assertEquals(SignalMessage.ListDisplays, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Displays(if (removal == Removal.BEFORE_LIST) emptyList() else listOf(display)))
                            if (removal != Removal.BEFORE_LIST) {
                                assertEquals(SignalMessage.StartDisplayControl(display.id), receiveSignal(socket))
                                if (removal == Removal.BEFORE_OFFER) sendSignal(socket, SignalMessage.TargetUnavailable)
                                else stream(socket, startCapture = false) {
                                    sendSignal(socket, SignalMessage.TargetUnavailable)
                                    assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                                    sendSignal(socket, SignalMessage.MediaStopped)
                                }
                            }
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
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, emptyList()))
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                    }
                }
                val intent = Intent(context, VideoActivity::class.java)
                    .putExtra(VideoActivity.HOST_ID, host.id).putExtra(VideoActivity.CONTROL_MODE, true)
                ActivityScenario.launch<VideoActivity>(intent).use { scenario ->
                    fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
                    fun choices() {
                        click(R.string.more)
                        click(R.string.change_target)
                        click(if (displayTarget) R.string.select_screen else R.string.select_whole_application)
                    }
                    waitForControls()
                    choices()
                    if (displayTarget) {
                        val name = context.getString(R.string.screen_option, 1, display.name, display.width, display.height)
                        fun waitForDisplay() = compose.waitUntil(10_000) {
                            compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.waitUntil(10_000) {
                            compose.onAllNodes(hasText(context.getString(R.string.no_available_screens))).fetchSemanticsNodes().isNotEmpty()
                        }
                        click(R.string.cancel)
                        waitForControls()
                        choices()
                        waitForDisplay()
                        compose.onNodeWithText(name).performClick()
                    } else {
                        compose.waitUntil(10_000) { compose.onAllNodes(hasText(app.name)).fetchSemanticsNodes().isNotEmpty() }
                        compose.onNodeWithText(app.name).performClick()
                    }
                    waitForControls()
                    drop.countDown()
                    val desktop = context.getString(R.string.open_desktop)
                    compose.waitUntil(30_000) { compose.onAllNodes(hasText(context.getString(R.string.application_search))).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(desktop).assertIsDisplayed().performClick()
                    waitForControls()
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

    @Test fun resizedWindowAcceptsInputOnTheSameConnection() {
        val device = UUID.randomUUID()
        val alias = "me.mallows.komado.pair.${UUID.randomUUID()}"
        val key = DeviceSigningKey(alias)
        val executor = Executors.newSingleThreadExecutor()
        val automaticSizeApplied = CountDownLatch(1)
        val readyToResize = CountDownLatch(1)
        val resizedStream = CountDownLatch(1)
        val window = WindowInfo(7, 320, 240, app.name, "Document", true, app.id)
        TestTlsServer().use { server ->
            val host = Host(UUID.randomUUID().toString(), "Test Mac", "127.0.0.1", server.listener.localPort,
                Pairing(device.toString(), server.fingerprint.joinToString("") { "%02X".format(it) }, alias))
            key.getOrCreatePublicKeyDER()
            val store = HostStore(context)
            assertTrue(store.add(host))
            try {
                val task = executor.submit {
                    accept(server, device).use { socket ->
                        fun sendWindow(info: WindowInfo) {
                            assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                            sendSignal(socket, SignalMessage.Windows(0, listOf(info)))
                        }
                        sendWindow(window)
                        assertEquals(SignalMessage.WatchWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatching)
                        assertEquals(SignalMessage.StopWatchingWindows, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.WindowsWatchStopped)
                        sendWindow(window)
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        stream(socket) {
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        sendWindow(window)
                        val automatic = receiveSignal(socket) as SignalMessage.StartWindowControl
                        assertEquals(window.id, automatic.id)
                        assertTrue(automatic.size != null)
                        stream(socket) {
                            automaticSizeApplied.countDown()
                            assertTrue(readyToResize.await(20, TimeUnit.SECONDS))
                            sendSignal(socket, SignalMessage.WindowResized)
                            assertEquals(SignalMessage.StopMedia, receiveSignal(socket))
                            sendSignal(socket, SignalMessage.MediaStopped)
                        }
                        sendWindow(window.copy(width = 240, height = 320))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                        stream(socket, width = 240, height = 320) { channel ->
                            val click = CompletableFuture<ByteArray>()
                            channel.registerObserver(object : DataChannel.Observer {
                                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                                override fun onStateChange() = Unit
                                override fun onMessage(buffer: DataChannel.Buffer) {
                                    click.complete(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
                                }
                            })
                            resizedStream.countDown()
                            val point = PointerClickCodec.decode(click.get(20, TimeUnit.SECONDS))
                            assertTrue(point.x in 240_000..260_000 && point.y in 740_000..760_000)
                            socket.close()
                        }
                    }
                    accept(server, device).use { socket ->
                        assertEquals(SignalMessage.ResumeCheck, receiveSignal(socket))
                        sendSignal(socket, SignalMessage.ResumeAllowed)
                        assertEquals(SignalMessage.ListWindows(0), receiveSignal(socket))
                        sendSignal(socket, SignalMessage.Windows(0, listOf(window.copy(width = 240, height = 320))))
                        assertEquals(SignalMessage.StartWindowControl(window.id), receiveSignal(socket))
                    }
                }
                val intent = Intent(context, VideoActivity::class.java).putExtra(VideoActivity.HOST_ID, host.id)
                    .putExtra(VideoActivity.CONTROL_MODE, true).putExtra(VideoActivity.CHOOSE_APPLICATION, true)
                ActivityScenario.launch<VideoActivity>(intent).use {
                    compose.waitUntil(15_000) { compose.onAllNodes(hasText(window.title)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNodeWithText(window.title).performClick()
                    waitForControls()
                    compose.onNodeWithText(context.getString(R.string.more)).performClick()
                    val label = hasText(context.getString(R.string.resize_window_automatically))
                    val settings = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
                    val clipboard = hasText(context.getString(R.string.clipboard_automatic))
                    settings.performScrollToNode(clipboard)
                    compose.onNode(isToggleable() and clipboard).assertExists()
                    settings.performScrollToNode(label)
                    compose.onNode(isToggleable() and label).performClick()
                    assertTrue(automaticSizeApplied.await(30, TimeUnit.SECONDS))
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    waitForControls()
                    readyToResize.countDown()
                    assertTrue(resizedStream.await(30, TimeUnit.SECONDS))
                    waitForControls()
                    compose.onNode(hasContentDescription(context.getString(R.string.control_tap), substring = true))
                        .performTouchInput {
                            val fit = minOf(width / 240f, height / 320f)
                            click(center + Offset(-60f * fit, 80f * fit))
                        }
                    task.get(25, TimeUnit.SECONDS)
                }
            } finally {
                readyToResize.countDown()
                executor.shutdownNow()
                store.remove(host)
                key.delete()
            }
        }
    }

    private fun waitForControls() {
        val keyboard = hasText(context.getString(R.string.keyboard)) and isEnabled()
        compose.waitUntil(30_000) { compose.onAllNodes(keyboard).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun accept(server: TestTlsServer, device: UUID): SSLSocket = (server.listener.accept() as SSLSocket).apply {
        soTimeout = 35_000
        assertEquals(SignalMessage.Authenticate(device), receiveSignal(this))
        sendSignal(this, SignalMessage.Challenge(ByteArray(32)))
        receiveSignal(this) as SignalMessage.Proof
        sendSignal(this, SignalMessage.Accepted(device))
    }

    private fun stream(socket: SSLSocket, width: Int = 320, height: Int = 240, startCapture: Boolean = true, whileSharing: (DataChannel) -> Unit) {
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
            if (startCapture) {
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
                source.capturerObserver.onCapturerStarted(true)
                frames.scheduleWithFixedDelay({
                    val frame = VideoFrame(JavaI420Buffer.allocate(width, height), 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                }, 0, 100, TimeUnit.MILLISECONDS)
            }
            whileSharing(channel)
        } finally {
            frames.shutdownNow()
            frames.awaitTermination(5, TimeUnit.SECONDS)
            if (startCapture) source.capturerObserver.onCapturerStopped()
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
