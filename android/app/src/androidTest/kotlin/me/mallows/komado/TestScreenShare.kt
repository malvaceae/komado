package me.mallows.komado

import androidx.test.platform.app.InstrumentationRegistry
import me.mallows.komado.protocol.SignalMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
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

internal fun TestTlsServer.acceptAuthenticated(device: UUID, onSharingID: (UUID) -> Unit = {}): SSLSocket =
    (listener.accept() as SSLSocket).apply {
        soTimeout = 35_000
        val request = receiveSignal(this) as SignalMessage.Authenticate
        assertEquals(device, request.deviceID)
        onSharingID(request.sharingID)
        sendSignal(this, SignalMessage.Challenge(ByteArray(32)))
        receiveSignal(this) as SignalMessage.Proof
        sendSignal(this, SignalMessage.Accepted(device))
    }

internal fun streamTestVideo(socket: SSLSocket, width: Int = 320, height: Int = 240, startCapture: Boolean = true,
                    createFrame: (Int, Int) -> JavaI420Buffer = JavaI420Buffer::allocate,
                    codec: String? = null, sendFrames: () -> Boolean = { true }, announceCapture: Boolean = true,
                    whileSharing: (DataChannel) -> Unit) {
    val egl = EglBase.create()
    val factory = MediaFactory.create(InstrumentationRegistry.getInstrumentation().targetContext, egl.eglBaseContext)
    val frames = Executors.newSingleThreadScheduledExecutor()
    val gathered = CountDownLatch(1)
    val sender = requireNotNull(factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered)))
    val source = factory.createVideoSource(true)
    val track = factory.createVideoTrack("selection-test", source)
    val channel = requireNotNull(sender.createDataChannel("control", DataChannel.Init()))
    val buffer = if (startCapture) createFrame(width, height) else null
    try {
        checkNotNull(sender.addTrack(track, listOf("screen")))
        if (codec != null) {
            val capabilities = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            val formats = capabilities.codecs.filter { it.name.equals(codec, ignoreCase = true) }
            check(formats.isNotEmpty())
            sender.transceivers.single().setCodecPreferences(formats)
        }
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
        if (buffer != null) {
            if (announceCapture) {
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
            }
            source.capturerObserver.onCapturerStarted(true)
            frames.scheduleWithFixedDelay({
                if (!sendFrames()) return@scheduleWithFixedDelay
                buffer.retain()
                val frame = VideoFrame(buffer, 0, System.nanoTime())
                try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
            }, 0, 100, TimeUnit.MILLISECONDS)
        }
        whileSharing(channel)
    } finally {
        frames.shutdownNow()
        frames.awaitTermination(5, TimeUnit.SECONDS)
        if (buffer != null) {
            source.capturerObserver.onCapturerStopped()
            buffer.release()
        }
        channel.dispose()
        sender.close()
        track.dispose()
        source.dispose()
        sender.dispose()
        factory.dispose()
        egl.release()
    }
}

internal fun DataChannel.nextMessage(): CompletableFuture<ByteArray> {
    val message = CompletableFuture<ByteArray>()
    registerObserver(object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit
        override fun onStateChange() = Unit
        override fun onMessage(buffer: DataChannel.Buffer) {
            message.complete(ByteArray(buffer.data.remaining()).also { buffer.data.get(it) })
        }
    })
    return message
}
