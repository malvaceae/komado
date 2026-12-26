package me.mallows.komado

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import android.graphics.Color
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import me.mallows.komado.protocol.TestHost
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.KeyboardText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.InputBlocked
import me.mallows.komado.protocol.SpecialKey
import me.mallows.komado.protocol.PointerScroll
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.ClipboardOperation
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue

@RunWith(AndroidJUnit4::class)
class AndroidMediaSessionTest {
    @Test fun rendersDecodedVideoWithSharedEglContext() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext, egl.eglBaseContext)
        val gathered = CountDownLatch(1)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered))!!
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("render-test", source)
        val channel = sender.createDataChannel("control", DataChannel.Init())!!
        var receiver: AndroidMediaSession? = null
        var renderer: RemoteVideoRenderer? = null
        val videoHeight = mutableFloatStateOf(1f)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    renderer = RemoteVideoRenderer()
                    val viewport = VideoViewportState(activity)
                    viewport.setFrameSize(320, 240, 0)
                    activity.setContent { VideoSurface(renderer, viewport, Modifier.fillMaxWidth().fillMaxHeight(videoHeight.floatValue)) }
                }
                check(sender.addTrack(track, listOf("test")) != null)
                val created = CompletableFuture<SessionDescription>()
                sender.createOffer(DescriptionObserver(created = created), MediaConstraints())
                val localSet = CompletableFuture<Unit>()
                sender.setLocalDescription(DescriptionObserver(set = localSet), created.get(10, TimeUnit.SECONDS))
                localSet.get(10, TimeUnit.SECONDS)
                assertTrue("Sender ICE gathering timed out", gathered.await(10, TimeUnit.SECONDS))
                val answer = CompletableFuture<String>()
                val video = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    receiver = AndroidMediaSession(instrumentation.targetContext, object : AndroidMediaSession.Listener {
                        override fun onAnswer(sdp: String) { answer.complete(sdp) }
                        override fun onCaptureReady(revision: Long) = Unit
                        override fun onVideo(track: VideoTrack?) {
                            requireNotNull(renderer).show(track)
                            if (track != null) video.countDown()
                        }
                        override fun onFailure() { answer.completeExceptionally(IllegalStateException("Media session failed")) }
                    }, requireNotNull(renderer).eglContext)
                    requireNotNull(receiver).acceptOffer(sender.localDescription.description)
                }
                val remoteSet = CompletableFuture<Unit>()
                sender.setRemoteDescription(DescriptionObserver(set = remoteSet),
                    SessionDescription(SessionDescription.Type.ANSWER, answer.get(20, TimeUnit.SECONDS)))
                remoteSet.get(10, TimeUnit.SECONDS)
                assertTrue("Video track was not attached", video.await(20, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (channel.state() != DataChannel.State.OPEN && System.nanoTime() < deadline) Thread.sleep(50)
                assertTrue("Control channel did not open", channel.state() == DataChannel.State.OPEN)
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
                source.capturerObserver.onCapturerStarted(true)
                var visible = false
                for (i in 0 until 50) {
                    val buffer = JavaI420Buffer.allocate(320, 240)
                    for (index in 0 until buffer.dataY.capacity()) buffer.dataY.put(index, 70.toByte())
                    for (index in 0 until buffer.dataU.capacity()) buffer.dataU.put(index, 220.toByte())
                    for (index in 0 until buffer.dataV.capacity()) buffer.dataV.put(index, 110.toByte())
                    val frame = VideoFrame(buffer, 0, System.nanoTime())
                    try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                    Thread.sleep(100)
                    val screenshot = instrumentation.uiAutomation.takeScreenshot()
                    if (screenshot != null) {
                        val pixel = screenshot.getPixel(screenshot.width / 2, screenshot.height / 2)
                        visible = Color.blue(pixel) > 100 && Color.blue(pixel) > Color.red(pixel) + 40
                        screenshot.recycle()
                    }
                    if (visible) break
                }
                assertTrue("Decoded video was not displayed", visible)
                scenario.onActivity {
                    videoHeight.floatValue = 0.5f
                }
                Thread.sleep(500)
                scenario.onActivity {
                    videoHeight.floatValue = 1f
                }
                Thread.sleep(1000)
                val resized = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val resizedPixel = resized.getPixel(resized.width / 2, resized.height / 2)
                resized.recycle()
                assertTrue("Static video disappeared after resizing", Color.blue(resizedPixel) > 100 && Color.blue(resizedPixel) > Color.red(resizedPixel) + 40)
                source.capturerObserver.onCapturerStopped()
                instrumentation.runOnMainSync { receiver?.close(); renderer?.close() }
                receiver = null
                renderer = null
            }
        } finally {
            instrumentation.runOnMainSync { receiver?.close(); renderer?.close() }
            channel.dispose()
            sender.close()
            sender.dispose()
            track.dispose()
            source.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun acceptsAudioOffer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(CountDownLatch(1)))!!
        val failed = CountDownLatch(1)
        val answer = CompletableFuture<String>()
        var receiver: AndroidMediaSession? = null
        try {
            assertTrue(sender.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO) != null)
            val offer = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offer), MediaConstraints())
            val sdp = offer.get(10, TimeUnit.SECONDS).description
            assertTrue(sdp.contains("m=audio "))
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext,
                    object : AndroidMediaSession.Listener {
                        override fun onAnswer(sdp: String) { answer.complete(sdp) }
                        override fun onCaptureReady(revision: Long) = Unit
                        override fun onVideo(track: VideoTrack?) = Unit
                        override fun onFailure() { failed.countDown() }
                    }, egl.eglBaseContext)
                receiver.acceptOffer(sdp)
            }
            assertTrue("Audio offer was not answered", answer.get(10, TimeUnit.SECONDS).contains("m=audio "))
            assertTrue("Audio offer must not fail", failed.count == 1L)
        } finally {
            instrumentation.runOnMainSync { receiver?.close() }
            sender.close()
            sender.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun receivesCaptureReadyWhileMainThreadIsBusyOpeningChannel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext)
        val gathered = CountDownLatch(1)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered))!!
        val channel = sender.createDataChannel("control", DataChannel.Init())!!
        val answer = CompletableFuture<String>()
        val sent = CountDownLatch(1)
        val sentBeforeResume = CompletableFuture<Boolean>()
        val revisions = LinkedBlockingQueue<Long>()
        var receiver: AndroidMediaSession? = null
        try {
            val offer = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offer), MediaConstraints())
            val local = CompletableFuture<Unit>()
            sender.setLocalDescription(DescriptionObserver(set = local), offer.get(10, TimeUnit.SECONDS))
            local.get(10, TimeUnit.SECONDS)
            assertTrue(gathered.await(10, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext, object : AndroidMediaSession.Listener {
                    override fun onAnswer(sdp: String) {
                        answer.complete(sdp)
                        // 受信側が画面の処理に戻る前に、Macから最初の通知が届く順序を再現する。
                        sentBeforeResume.complete(sent.await(3, TimeUnit.SECONDS))
                    }
                    override fun onCaptureReady(revision: Long) { revisions.add(revision) }
                    override fun onPointerLayoutChanged() { revisions.add(requireNotNull(receiver?.pointerLayout).revision) }
                    override fun onVideo(track: VideoTrack?) = Unit
                    override fun onFailure() { revisions.add(-1L) }
                }, egl.eglBaseContext)
                receiver.acceptOffer(sender.localDescription.description)
            }
            val remote = CompletableFuture<Unit>()
            sender.setRemoteDescription(DescriptionObserver(set = remote),
                SessionDescription(SessionDescription.Type.ANSWER, answer.get(10, TimeUnit.SECONDS)))
            remote.get(10, TimeUnit.SECONDS)
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (channel.state() != DataChannel.State.OPEN && SystemClock.elapsedRealtime() < deadline) Thread.sleep(5)
            assertEquals(DataChannel.State.OPEN, channel.state())
            for (message in listOf("""["1","capture.ready","1"]""", """["1","pointer.layout","2","320","240"]""")) {
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(message.toByteArray()), false)))
            }
            sent.countDown()
            assertTrue(sentBeforeResume.get(5, TimeUnit.SECONDS))
            assertEquals(1L, revisions.poll(5, TimeUnit.SECONDS))
            assertEquals(2L, revisions.poll(5, TimeUnit.SECONDS))
        } finally {
            sent.countDown()
            instrumentation.runOnMainSync { receiver?.close() }
            channel.dispose()
            sender.close()
            sender.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun exchangesDescriptionsAndReceivesGeneratedVideo() {
        exchangeDescriptionsAndGeneratedVideo(duplicateCapture = true)
    }

    @Test fun rejectsIncorrectTextConfirmation() {
        exchangeDescriptionsAndGeneratedVideo()
    }

    @Test fun unconfirmedTextTimesOut() {
        exchangeDescriptionsAndGeneratedVideo(sendWrongConfirmation = false)
    }

    @Test fun remoteControlChannelClosureReportsUnconfirmedText() {
        exchangeDescriptionsAndGeneratedVideo(closeControlChannel = true)
    }

    @Test fun remoteControlChannelClosureAllowsReconnectWhenNoTextIsPending() {
        exchangeDescriptionsAndGeneratedVideo(closeBeforeText = true)
    }

    @Test fun localCloseWhileRemoteChannelClosesIsSafe() {
        exchangeDescriptionsAndGeneratedVideo(closeLocally = true)
    }

    @Test fun temporaryDisconnectionStopsInputUntilRecovery() {
        exchangeDescriptionsAndGeneratedVideo(interruptTransport = true)
    }

    private fun exchangeDescriptionsAndGeneratedVideo(sendWrongConfirmation: Boolean = true, duplicateCapture: Boolean = false,
                                                       closeControlChannel: Boolean = false, closeLocally: Boolean = false,
                                                       closeBeforeText: Boolean = false, interruptTransport: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext, egl.eglBaseContext)
        val gathered = CountDownLatch(1)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered))!!
        val source = factory.createVideoSource(true)
        val track = factory.createVideoTrack("test-screen", source)
        val channel = sender.createDataChannel("control", DataChannel.Init())!!
        val clickReceived = CompletableFuture<PointerClick>()
        val textReceived = CompletableFuture<KeyboardText>()
        val laterTextReceived = LinkedBlockingQueue<KeyboardText>()
        val keyReceived = CompletableFuture<KeyboardKey>()
        val navigationReceived = CompletableFuture<KeyboardKey>()
        val punctuationReceived = CompletableFuture<KeyboardKey>()
        val extendedReceived = ConcurrentLinkedQueue<KeyboardKey>()
        val extendedCount = CountDownLatch(2)
        val scrollReceived = CompletableFuture<PointerScroll>()
        val dragsReceived = ConcurrentLinkedQueue<PointerDrag>()
        val dragCount = CountDownLatch(3)
        val moveReceived = CompletableFuture<PointerMove>()
        val clipboardRequests = ConcurrentLinkedQueue<ClipboardRequest>()
        val clipboardGetReceived = CompletableFuture<ClipboardRequest>()
        val clipboardLargeGetReceived = CompletableFuture<ClipboardRequest>()
        val clipboardPrepareReceived = CompletableFuture<ClipboardRequest>()
        val clipboardSetReceived = CompletableFuture<ClipboardRequest>()
        val clipboardGetReply = CompletableFuture<ClipboardResponse>()
        val clipboardPrepareReply = CompletableFuture<ClipboardResponse>()
        val clipboardSetReply = CompletableFuture<ClipboardResponse>()
        val clipboardLargeReply = CompletableFuture<ClipboardResponse>()
        val automaticRequests = LinkedBlockingQueue<ClipboardRequest>()
        val automaticReplies = LinkedBlockingQueue<ClipboardResponse>()
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = Unit
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                when (val input = TestHost.input(bytes)) {
                    is PointerClick -> clickReceived.complete(input)
                    is PointerMove -> moveReceived.complete(input)
                    is PointerScroll -> scrollReceived.complete(input)
                    is PointerDrag -> { dragsReceived.add(input); dragCount.countDown() }
                    is KeyboardText -> if (input.sequence >= 21L) laterTextReceived.add(input) else textReceived.complete(input)
                    is KeyboardKey -> when (input.sequence) {
                        17L -> navigationReceived.complete(input)
                        18L -> punctuationReceived.complete(input)
                        19L, 20L -> { extendedReceived.add(input); extendedCount.countDown() }
                        else -> keyReceived.complete(input)
                    }
                    is KeyboardPreview -> error("Unexpected composition preview")
                    is ClipboardRequest -> {
                        clipboardRequests.add(input)
                        when (input.operation) {
                            ClipboardOperation.Get -> if (input.sequence == 12L) clipboardLargeGetReceived.complete(input) else clipboardGetReceived.complete(input)
                            ClipboardOperation.Prepare -> clipboardPrepareReceived.complete(input)
                            is ClipboardOperation.Set -> clipboardSetReceived.complete(input)
                            else -> automaticRequests.add(input)
                        }
                    }
                }
            }
        })
        val answer = CompletableFuture<String>()
        val remoteVideo = CompletableFuture<VideoTrack>()
        val frames = CountDownLatch(1)
        val captureReady = CountDownLatch(1)
        val pointerLayouts = LinkedBlockingQueue<Long>()
        val inputBlocked = LinkedBlockingQueue<InputBlocked>()
        val failed = CountDownLatch(1)
        val transportFailed = CountDownLatch(1)
        val textUnconfirmed = CountDownLatch(1)
        val textRejected = LinkedBlockingQueue<Boolean>()
        val interruptions = LinkedBlockingQueue<Boolean>()
        val sink = VideoSink { frames.countDown() }
        var attached: VideoTrack? = null
        var receiver: AndroidMediaSession? = null
        try {
            check(sender.addTrack(track, listOf("test")) != null)
            val offerFuture = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offerFuture), MediaConstraints())
            val offer = offerFuture.get(10, TimeUnit.SECONDS)
            val setLocal = CompletableFuture<Unit>()
            sender.setLocalDescription(DescriptionObserver(set = setLocal), offer)
            setLocal.get(10, TimeUnit.SECONDS)
            assertTrue("Sender ICE gathering timed out", gathered.await(10, TimeUnit.SECONDS))
            val offerSdp = sender.localDescription.description
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext, object : AndroidMediaSession.Listener {
                    override fun onAnswer(sdp: String) { answer.complete(sdp) }
                    override fun onCaptureReady(revision: Long) { if (revision == 1L) captureReady.countDown() }
                    override fun onPointerLayoutChanged() { pointerLayouts.add(requireNotNull(receiver?.pointerLayout).revision) }
                    override fun onTextRejected(partial: Boolean) { textRejected.add(partial) }
                    override fun onInputBlocked(input: InputBlocked) { inputBlocked.add(input) }
                    override fun onClipboardResponse(action: ClipboardAction, response: ClipboardResponse) {
                        if (response.sequence == 9L) clipboardGetReply.complete(response)
                        if (response.sequence == 10L) clipboardPrepareReply.complete(response)
                        if (response.sequence == 11L) clipboardSetReply.complete(response)
                        if (response.sequence == 12L) clipboardLargeReply.complete(response)
                        if (response.sequence in 13L..16L) automaticReplies.add(response)
                    }
                    override fun onVideo(track: VideoTrack?) {
                        attached?.removeSink(sink)
                        attached = track
                        track?.addSink(sink)
                        if (track != null) remoteVideo.complete(track)
                    }
                    override fun onFailure() {
                        failed.countDown()
                        answer.completeExceptionally(IllegalStateException("Media session failed"))
                        remoteVideo.completeExceptionally(IllegalStateException("Media session failed"))
                    }
                    override fun onTransportFailure() { transportFailed.countDown() }
                    override fun onTransportInterrupted(interrupted: Boolean) { interruptions.add(interrupted) }
                    override fun onTextDeliveryUnconfirmed() { textUnconfirmed.countDown() }
                }, egl.eglBaseContext)
                assertTrue(!receiver.sendPointer(PointerClick(1, 1, 500_000, 500_000, PointerClick.Button.LEFT)))
                receiver.acceptOffer(offerSdp)
            }
            val answerSdp = answer.get(20, TimeUnit.SECONDS)
            val setRemote = CompletableFuture<Unit>()
            sender.setRemoteDescription(DescriptionObserver(set = setRemote), SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            setRemote.get(10, TimeUnit.SECONDS)
            remoteVideo.get(20, TimeUnit.SECONDS)
            val channelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (channel.state() != DataChannel.State.OPEN && System.nanoTime() < channelDeadline) Thread.sleep(50)
            assertTrue("Control channel did not open", channel.state() == DataChannel.State.OPEN)
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
            assertTrue("Capture revision was not received", captureReady.await(5, TimeUnit.SECONDS))
            val click = PointerClick(1, 1, 500_000, 500_000, PointerClick.Button.LEFT)
            val text = KeyboardText(2, 1, "日本語")
            val key = KeyboardKey(3, 1, SpecialKey.ESCAPE, 1)
            val scroll = PointerScroll(4, 2, 500_000, 500_000, 3, -12)
            val drags = listOf(PointerDrag(5, 2, 500_000, 500_000, PointerDrag.Phase.BEGIN),
                PointerDrag(6, 2, 600_000, 500_000, PointerDrag.Phase.MOVE),
                PointerDrag(7, 2, 600_000, 500_000, PointerDrag.Phase.END))
            val move = PointerMove(8, 3, 400_000, 300_000)
            instrumentation.runOnMainSync {
                val current = requireNotNull(receiver)
                assertTrue(!current.sendPointer(click.copy(captureRevision = 2)))
                assertTrue(current.sendPointer(click))
                assertTrue(!current.sendPointer(click))
                assertEquals(AndroidMediaSession.TextSubmission.UNAVAILABLE, current.sendText(listOf(text.copy(captureRevision = 2))))
                assertEquals(AndroidMediaSession.TextSubmission.INVALID, current.sendText(listOf(text, text.copy(sequence = 3, text = "不正\u0001"))))
                assertEquals(AndroidMediaSession.TextSubmission.ACCEPTED, current.sendText(listOf(text)))
                assertEquals(AndroidMediaSession.TextSubmission.UNAVAILABLE, current.sendText(listOf(text)))
            }
            fun changeLayout(revision: Long, height: Int) {
                val layout = """["1","pointer.layout","$revision","320","$height"]"""
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(layout.toByteArray()), false)))
                assertEquals(revision, pointerLayouts.poll(5, TimeUnit.SECONDS))
            }
            changeLayout(2, 300)
            instrumentation.runOnMainSync {
                val current = requireNotNull(receiver)
                assertTrue(!current.sendKey(key.copy(captureRevision = 2)))
                assertTrue(current.sendKey(key))
                assertTrue(!current.sendKey(key))
                assertTrue(!current.sendPointer(scroll.copy(captureRevision = 1)))
                assertTrue(current.sendPointer(scroll))
                assertTrue(!current.sendPointer(scroll))
                drags.forEach { assertTrue(current.sendPointer(it)) }
                assertTrue(!current.sendPointer(drags.last()))
            }
            changeLayout(3, 240)
            instrumentation.runOnMainSync {
                val current = requireNotNull(receiver)
                assertTrue(!current.sendPointer(move.copy(captureRevision = 1)))
                assertTrue(!current.sendPointer(move.copy(captureRevision = 2)))
                assertTrue(current.sendPointer(move))
                assertTrue(!current.sendPointer(move))
            }
            assertTrue(clickReceived.get(5, TimeUnit.SECONDS) == click)
            val blockedNotice = "[\"1\",\"pointer.click.blocked\"]".toByteArray()
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(blockedNotice), false)))
            assertEquals(InputBlocked.POINTER_CLICK, inputBlocked.poll(5, TimeUnit.SECONDS))
            assertEquals(text, textReceived.get(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).hasUnconfirmedText()) }
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(KeyboardTextResult(text.sequence, posted = true))), false)))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var acknowledged = false
            while (!acknowledged && System.nanoTime() < deadline) {
                instrumentation.runOnMainSync { acknowledged = !requireNotNull(receiver).hasUnconfirmedText() }
                if (!acknowledged) Thread.sleep(25)
            }
            assertTrue("Text posting confirmation was not accepted", acknowledged)

            assertTrue(keyReceived.get(5, TimeUnit.SECONDS) == key)
            val blockedKeyNotice = "[\"1\",\"keyboard.key.blocked\"]".toByteArray()
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(blockedKeyNotice), false)))
            assertEquals(InputBlocked.KEYBOARD_KEY, inputBlocked.poll(5, TimeUnit.SECONDS))
            assertTrue(scrollReceived.get(5, TimeUnit.SECONDS) == scroll)
            assertTrue(dragCount.await(5, TimeUnit.SECONDS))
            assertTrue(dragsReceived.toList() == drags)
            assertTrue(moveReceived.get(5, TimeUnit.SECONDS) == move)
            val get = ClipboardRequest(9, 1, ClipboardOperation.Get)
            instrumentation.runOnMainSync {
                assertTrue(requireNotNull(receiver).sendClipboard(get))
                assertTrue(!requireNotNull(receiver).sendClipboard(ClipboardRequest(10, 1, ClipboardOperation.Prepare)))
            }
            assertEquals(get, clipboardGetReceived.get(5, TimeUnit.SECONDS))
            val ignored = ClipboardResponse(99, ClipboardResult.Text("ignored"))
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(ignored)), false)))
            val answerClipboard = ClipboardResponse(9, ClipboardResult.Text("日本語😀"))
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(answerClipboard)), false)))
            assertEquals(answerClipboard, clipboardGetReply.get(5, TimeUnit.SECONDS))
            val prepare = ClipboardRequest(10, 1, ClipboardOperation.Prepare)
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendClipboard(prepare)) }
            assertEquals(prepare, clipboardPrepareReceived.get(5, TimeUnit.SECONDS))
            val ready = ClipboardResponse(10, ClipboardResult.Ready)
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(ready)), false)))
            assertEquals(ready, clipboardPrepareReply.get(5, TimeUnit.SECONDS))
            val set = ClipboardRequest(11, 1, ClipboardOperation.Set("sample"))
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendClipboard(set)) }
            assertEquals(set, clipboardSetReceived.get(5, TimeUnit.SECONDS))
            val accepted = ClipboardResponse(11, ClipboardResult.Ok)
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(accepted)), false)))
            assertEquals(accepted, clipboardSetReply.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(get, prepare, set), clipboardRequests.toList())
            val largeGet = ClipboardRequest(12, 1, ClipboardOperation.Get)
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendClipboard(largeGet)) }
            assertEquals(largeGet, clipboardLargeGetReceived.get(5, TimeUnit.SECONDS))
            val largeReply = ClipboardResponse(12, ClipboardResult.Text("あ".repeat(5_461)))
            assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(largeReply)), false)))
            assertEquals(largeReply, clipboardLargeReply.get(5, TimeUnit.SECONDS))
            val automaticCases = listOf(
                ClipboardOperation.AutoStart to ClipboardResult.Started,
                ClipboardOperation.AutoPoll to ClipboardResult.Unchanged,
                ClipboardOperation.AutoPrepare to ClipboardResult.Ready,
                ClipboardOperation.AutoSet("automatic test") to ClipboardResult.Ok,
            )
            automaticCases.forEachIndexed { index, (operation, result) ->
                val request = ClipboardRequest(13L + index, 1, operation)
                instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendClipboard(request)) }
                assertEquals(request, automaticRequests.poll(5, TimeUnit.SECONDS))
                val response = ClipboardResponse(request.sequence, result)
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(response)), false)))
                assertEquals(response, automaticReplies.poll(5, TimeUnit.SECONDS))
            }
            val home = KeyboardKey(17, 1, SpecialKey.HOME, 8)
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendKey(home)) }
            assertEquals(home, navigationReceived.get(5, TimeUnit.SECONDS))
            val comma = KeyboardKey(18, 1, SpecialKey.COMMA, 1)
            instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendKey(comma)) }
            assertEquals(comma, punctuationReceived.get(5, TimeUnit.SECONDS))
            val extended = listOf(KeyboardKey(19, 1, SpecialKey.SPACE, 4), KeyboardKey(20, 1, SpecialKey.MINUS, 1))
            instrumentation.runOnMainSync { extended.forEach { assertTrue(requireNotNull(receiver).sendKey(it)) } }
            assertTrue(extendedCount.await(5, TimeUnit.SECONDS))
            assertEquals(extended, extendedReceived.toList())
            source.capturerObserver.onCapturerStarted(true)
            for (i in 0 until 50) {
                val frame = VideoFrame(JavaI420Buffer.allocate(320, 240), 0, System.nanoTime())
                try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                if (frames.await(100, TimeUnit.MILLISECONDS)) break
            }
            assertTrue("No frame received", frames.await(5, TimeUnit.SECONDS))
            if (!closeControlChannel && !closeLocally) {
                fun awaitStatistics(ready: (VideoStatistics) -> Boolean): VideoStatistics {
                    val deadline = SystemClock.elapsedRealtime() + 10_000
                    do {
                        val session = requireNotNull(receiver)
                        val snapshot = runBlocking(Dispatchers.Main) { requireNotNull(session.videoStatistics()) }
                        if (ready(snapshot)) return snapshot
                        Thread.sleep(100)
                    } while (SystemClock.elapsedRealtime() < deadline)
                    throw AssertionError("Video statistics did not update")
                }
                val snapshot = awaitStatistics {
                    it.width != null && it.height != null && it.codec != null && it.framesDropped != null
                }
                assertEquals(320, snapshot.width)
                assertEquals(240, snapshot.height)
                assertTrue("ICE should be connected for the received video", snapshot.iceState in setOf("connected", "completed"))
                assertTrue("Video codec should be reported", snapshot.codec != null)
                assertTrue("Dropped video frames should be reported", snapshot.framesDropped != null)
                val moreFrames = CountDownLatch(3)
                val additionalSink = VideoSink { moreFrames.countDown() }
                instrumentation.runOnMainSync { requireNotNull(attached).addSink(additionalSink) }
                try {
                    for (i in 0 until 50) {
                        val frame = VideoFrame(JavaI420Buffer.allocate(320, 240), 0, System.nanoTime())
                        try { source.capturerObserver.onFrameCaptured(frame) } finally { frame.release() }
                        if (moreFrames.await(100, TimeUnit.MILLISECONDS)) break
                    }
                    assertTrue("More frames should arrive", moreFrames.await(5, TimeUnit.SECONDS))
                    val laterStatistics = awaitStatistics { (it.since(snapshot)?.bitsPerSecond ?: 0.0) > 0 }
                    val bitrate = laterStatistics.since(snapshot)?.bitsPerSecond
                    assertTrue("Video bitrate should be positive", bitrate != null && bitrate > 0)
                    assertEquals("The local video stream should report no recent packet loss",
                        0.0, laterStatistics.since(snapshot)?.packetLossPercent)
                } finally {
                    instrumentation.runOnMainSync { attached?.removeSink(additionalSink) }
                }
                if (duplicateCapture) {
                    ActivityScenario.launch(VideoActivity::class.java).use { scenario ->
                        val activeField = VideoActivity::class.java.getDeclaredField("active").apply { isAccessible = true }
                        val mediaField = VideoActivity::class.java.getDeclaredField("media").apply { isAccessible = true }
                        val stateField = VideoActivity::class.java.getDeclaredField("remote").apply { isAccessible = true }
                        try {
                            scenario.onActivity { activity ->
                                activeField.setBoolean(activity, true)
                                mediaField.set(activity, receiver)
                                VideoActivity::class.java.getDeclaredMethod("showVideoStatistics").apply { isAccessible = true }.invoke(activity)
                            }
                            var rendered = false
                            for (i in 0 until 50) {
                                scenario.onActivity { activity ->
                                    val message = (stateField.get(activity) as RemoteScreenState).statisticsMessage.orEmpty()
                                    rendered = message.lineSequence().any { it.startsWith("映像受信ビットレート：") && it.contains("Mbps") }
                                }
                                if (rendered) break
                                SystemClock.sleep(100)
                            }
                            assertTrue("Statistics dialog should update the bitrate", rendered)
                        } finally {
                            scenario.onActivity { activity ->
                                VideoActivity::class.java.getDeclaredMethod("dismissVideoStatistics").apply { isAccessible = true }.invoke(activity)
                                mediaField.set(activity, null)
                                activeField.setBoolean(activity, false)
                            }
                        }
                    }
                }
            }
            source.capturerObserver.onCapturerStopped()
            if (interruptTransport) {
                val first = KeyboardKey(21, 1, SpecialKey.ESCAPE, 0)
                instrumentation.runOnMainSync {
                    val session = requireNotNull(receiver)
                    session.onConnectionChange(PeerConnection.PeerConnectionState.DISCONNECTED)
                }
                assertEquals(true, interruptions.poll(5, TimeUnit.SECONDS))
                instrumentation.runOnMainSync {
                    val session = requireNotNull(receiver)
                    assertTrue("Input must wait for the connection to recover", !session.sendKey(first))
                    assertTrue(session.isTransportClosing())
                    session.onConnectionChange(PeerConnection.PeerConnectionState.CONNECTED)
                }
                assertEquals(false, interruptions.poll(5, TimeUnit.SECONDS))
                instrumentation.runOnMainSync { assertTrue(requireNotNull(receiver).sendKey(first)) }
                assertTrue("A recovered connection must not fail", !transportFailed.await(RECONNECT_GRACE_MILLIS + 500, TimeUnit.MILLISECONDS))
                val started = SystemClock.elapsedRealtime()
                instrumentation.runOnMainSync {
                    requireNotNull(receiver).onConnectionChange(PeerConnection.PeerConnectionState.DISCONNECTED)
                }
                assertTrue("A lasting disconnection must fail", transportFailed.await(RECONNECT_GRACE_MILLIS + 5_000, TimeUnit.MILLISECONDS))
                assertTrue(SystemClock.elapsedRealtime() - started >= RECONNECT_GRACE_MILLIS - 100)
                assertTrue("Transport failure should be distinct", !failed.await(500, TimeUnit.MILLISECONDS))
                return
            }
            if (closeBeforeText) {
                channel.close()
                assertTrue("Channel closure should request reconnect", transportFailed.await(5, TimeUnit.SECONDS))
                assertTrue("No text was pending", !textUnconfirmed.await(500, TimeUnit.MILLISECONDS))
                assertTrue("Transport failure should be distinct", !failed.await(500, TimeUnit.MILLISECONDS))
                return
            }
            if (!duplicateCapture) {
                val laterText = KeyboardText(21, 1, "sample")
                instrumentation.runOnMainSync {
                    assertEquals(AndroidMediaSession.TextSubmission.ACCEPTED, requireNotNull(receiver).sendText(listOf(laterText)))
                }
                assertEquals(laterText, laterTextReceived.poll(5, TimeUnit.SECONDS))
                if (closeLocally) {
                    instrumentation.runOnMainSync {
                        channel.close()
                        requireNotNull(receiver).close()
                    }
                    assertTrue("Local close must not report a later failure", !failed.await(500, TimeUnit.MILLISECONDS))
                    assertTrue("Local close must not emit a later confirmation warning", !textUnconfirmed.await(500, TimeUnit.MILLISECONDS))
                    return
                }
                if (closeControlChannel) {
                    channel.close()
                } else if (sendWrongConfirmation) {
                    assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(TestHost.reply(KeyboardTextResult(22, posted = true))), false)))
                }
                val closure = if (closeControlChannel) transportFailed else failed
                assertTrue("Unconfirmed text did not close the session", closure.await(if (sendWrongConfirmation || closeControlChannel) 5 else 15, TimeUnit.SECONDS))
                assertTrue("Unconfirmed text was not reported", textUnconfirmed.await(5, TimeUnit.SECONDS))
                val unexpectedClosure = if (closeControlChannel) failed else transportFailed
                assertTrue("Transport failure should be distinct", !unexpectedClosure.await(500, TimeUnit.MILLISECONDS))
            } else {
                val first = KeyboardText(21, 1, "reject")
                val prefix = KeyboardText(22, 1, "prefix")
                val suffix = KeyboardText(23, 1, "reject")
                val next = KeyboardText(24, 1, "next")
                instrumentation.runOnMainSync {
                    val session = requireNotNull(receiver)
                    for (batch in listOf(listOf(first), listOf(prefix, suffix), listOf(next))) {
                        assertEquals(AndroidMediaSession.TextSubmission.ACCEPTED, session.sendText(batch))
                    }
                }
                for (text in listOf(first, prefix.copy(isLastChunk = false), suffix, next)) {
                    assertEquals(text, laterTextReceived.poll(5, TimeUnit.SECONDS))
                }
                val results = listOf(
                    KeyboardTextResult(21, posted = false),
                    KeyboardTextResult(22, posted = true),
                    KeyboardTextResult(23, posted = false),
                    KeyboardTextResult(24, posted = true),
                )
                for (result in results) {
                    val data = TestHost.reply(result)
                    assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap(data), false)))
                }
                assertEquals(false, textRejected.poll(5, TimeUnit.SECONDS))
                assertEquals(true, textRejected.poll(5, TimeUnit.SECONDS))
                assertTrue(textRejected.isEmpty())
                assertEquals(1L, failed.count)
                assertTrue(channel.send(DataChannel.Buffer(ByteBuffer.wrap("[\"1\",\"capture.ready\",\"1\"]".toByteArray()), false)))
                assertTrue("Duplicate capture notification was not rejected", failed.await(5, TimeUnit.SECONDS))
                assertEquals(1L, textUnconfirmed.count)
            }
        } finally {
            instrumentation.runOnMainSync { receiver?.close() }
            channel.unregisterObserver()
            channel.dispose()
            sender.close()
            sender.dispose()
            track.dispose()
            source.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun malformedOfferFailsAndClosesSession() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val failed = CountDownLatch(1)
        var receiver: AndroidMediaSession? = null
        try {
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext,
                    object : AndroidMediaSession.Listener {
                        override fun onAnswer(sdp: String) = throw AssertionError("Unexpected answer")
                        override fun onCaptureReady(revision: Long) = throw AssertionError("Unexpected capture")
                        override fun onVideo(track: VideoTrack?) = throw AssertionError("Unexpected video")
                        override fun onFailure() { failed.countDown() }
                    }, egl.eglBaseContext)
                receiver.acceptOffer("invalid")
            }
            assertTrue("Invalid offer was not rejected", failed.await(10, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { receiver?.close() }
            egl.release()
        }
    }

    @Test fun alteredDtlsFingerprintCannotOpenControlChannel() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext, egl.eglBaseContext)
        val gathered = CountDownLatch(1)
        val connectionFailed = CountDownLatch(1)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()),
            SenderObserver(gathered, connectionFailed))!!
        val channel = sender.createDataChannel("control", DataChannel.Init())!!
        val answer = CompletableFuture<String>()
        val receiverFailed = CountDownLatch(1)
        var receiver: AndroidMediaSession? = null
        try {
            val offerFuture = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offerFuture), MediaConstraints())
            val setLocal = CompletableFuture<Unit>()
            sender.setLocalDescription(DescriptionObserver(set = setLocal), offerFuture.get(10, TimeUnit.SECONDS))
            setLocal.get(10, TimeUnit.SECONDS)
            assertTrue(gathered.await(10, TimeUnit.SECONDS))
            val offer = sender.localDescription.description
            val fingerprint = Regex("(?m)^a=fingerprint:sha-256 ([0-9A-F]{2})")
            assertTrue("No DTLS fingerprint in generated offer", fingerprint.containsMatchIn(offer))
            val alteredOffer = fingerprint.replace(offer) { match ->
                val firstByte = match.groupValues[1]
                match.value.dropLast(2) + if (firstByte == "00") "01" else "00"
            }
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext, object : AndroidMediaSession.Listener {
                    override fun onAnswer(sdp: String) { answer.complete(sdp) }
                    override fun onCaptureReady(revision: Long) = Unit
                    override fun onVideo(track: VideoTrack?) = Unit
                    override fun onFailure() {
                        receiverFailed.countDown()
                        answer.completeExceptionally(IllegalStateException("Media session failed"))
                    }
                }, egl.eglBaseContext)
                receiver.acceptOffer(alteredOffer)
            }
            val answerSdp = answer.get(20, TimeUnit.SECONDS)
            val setRemote = CompletableFuture<Unit>()
            sender.setRemoteDescription(DescriptionObserver(set = setRemote), SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            setRemote.get(10, TimeUnit.SECONDS)
            assertTrue("DTLS mismatch did not fail connection", connectionFailed.await(20, TimeUnit.SECONDS))
            assertTrue("Control channel opened with altered fingerprint", channel.state() != DataChannel.State.OPEN)
            assertTrue("Receiver did not report failed connection", receiverFailed.await(10, TimeUnit.SECONDS))
        } finally {
            instrumentation.runOnMainSync { receiver?.close() }
            channel.dispose()
            sender.close()
            sender.dispose()
            factory.dispose()
            egl.release()
        }
    }

    @Test fun unansweredMediaConnectionTimesOut() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val egl = EglBase.create()
        val factory = MediaFactory.create(instrumentation.targetContext, egl.eglBaseContext)
        val gathered = CountDownLatch(1)
        val sender = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), SenderObserver(gathered))!!
        val channel = sender.createDataChannel("control", DataChannel.Init())!!
        val answer = CountDownLatch(1)
        val failed = CountDownLatch(1)
        var receiver: AndroidMediaSession? = null
        try {
            val offerFuture = CompletableFuture<SessionDescription>()
            sender.createOffer(DescriptionObserver(created = offerFuture), MediaConstraints())
            val setLocal = CompletableFuture<Unit>()
            sender.setLocalDescription(DescriptionObserver(set = setLocal), offerFuture.get(10, TimeUnit.SECONDS))
            setLocal.get(10, TimeUnit.SECONDS)
            assertTrue(gathered.await(10, TimeUnit.SECONDS))
            val offer = sender.localDescription.description
            instrumentation.runOnMainSync {
                receiver = AndroidMediaSession(instrumentation.targetContext, object : AndroidMediaSession.Listener {
                    override fun onAnswer(sdp: String) { answer.countDown() }
                    override fun onCaptureReady(revision: Long) = Unit
                    override fun onVideo(track: VideoTrack?) = Unit
                    override fun onFailure() { failed.countDown() }
                }, egl.eglBaseContext)
                receiver.acceptOffer(offer)
            }
            assertTrue("Answer was not generated", answer.await(10, TimeUnit.SECONDS))
            assertTrue("Stalled media connection was not closed", failed.await(25, TimeUnit.SECONDS))
            assertTrue(channel.state() != DataChannel.State.OPEN)
        } finally {
            instrumentation.runOnMainSync { receiver?.close() }
            channel.dispose()
            sender.close()
            sender.dispose()
            factory.dispose()
            egl.release()
        }
    }
}

internal class DescriptionObserver(
    private val created: CompletableFuture<SessionDescription>? = null,
    private val set: CompletableFuture<Unit>? = null,
) : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) { created?.complete(description) }
    override fun onSetSuccess() { set?.complete(Unit) }
    override fun onCreateFailure(error: String) { created?.completeExceptionally(IllegalStateException("Offer failed")) }
    override fun onSetFailure(error: String) { set?.completeExceptionally(IllegalStateException("Description failed")) }
}

internal class SenderObserver(private val gathered: CountDownLatch, private val failed: CountDownLatch? = null) : PeerConnection.Observer {
    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        if (state == PeerConnection.PeerConnectionState.FAILED) failed?.countDown()
    }
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
    }
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onDataChannel(channel: DataChannel) = Unit
    override fun onRenegotiationNeeded() = Unit
    override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
}
