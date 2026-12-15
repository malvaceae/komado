package me.mallows.komado

import android.content.Context
import android.os.Handler
import android.os.Looper
import me.mallows.komado.protocol.CaptureReadyCodec
import me.mallows.komado.protocol.PointerClick
import me.mallows.komado.protocol.InputBlocked
import me.mallows.komado.protocol.PointerClickCodec
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.PointerMoveCodec
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.KeyboardTextCodec
import me.mallows.komado.protocol.KeyboardTextResultCodec
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.KeyboardKeyCodec
import me.mallows.komado.protocol.ClipboardCodec
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import me.mallows.komado.protocol.ClipboardOperation
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.ArrayDeque

// JSONのエスケープ分を含めて制限し、WebRTCの送信キューに操作用の余裕を残す。
private const val MAX_PENDING_TEXT_BYTES = 4 * MAX_COMMITTED_TEXT_BYTES

internal class AndroidMediaSession(
    context: Context,
    private val listener: Listener,
    sharedEglContext: EglBase.Context,
) : PeerConnection.Observer, AutoCloseable {
    interface Listener {
        fun onAnswer(sdp: String)
        fun onCaptureReady(revision: Long)
        // 破棄したトラックへの描画を防ぐため、ピアを閉じる前に同期的に切り離す。
        fun onVideo(track: VideoTrack?)
        fun onFailure()
        fun onCaptureStartTimeout(): Boolean = false
        fun onTransportFailure() = onFailure()
        fun onTextDeliveryUnconfirmed() = Unit
        fun onTextRejected(partial: Boolean) = Unit
        fun onPreviewConfirmed(sequence: Long) = Unit
        fun onInputBlocked(input: InputBlocked) = Unit
        fun onClipboardResponse(response: ClipboardResponse) = Unit
    }

    private enum class State { IDLE, NEGOTIATING, ANSWER_READY, CLOSED }
    private val handler = Handler(Looper.getMainLooper())
    private val egl: EglBase
    private val factory: PeerConnectionFactory
    private val peer: PeerConnection
    private var state = State.IDLE
    private var localSet = false
    private var connected = false
    private var remoteTrack: VideoTrack? = null
    private var remoteAudio: AudioTrack? = null
    private var trackShown = false
    private var captureRevision: Long? = null
    private var captureEnded = false
    private var lastSentSequence = 0L
    private var channel: DataChannel? = null
    private val timeout = Runnable {
        if (state != State.ANSWER_READY || !listener.onCaptureStartTimeout()) fail()
    }
    private data class PendingMove(val sequence: Long, val frame: ByteArray)
    @Volatile private var pendingMove: PendingMove? = null
    private enum class ClipboardExpected { GET, PREPARE, SET, AUTO_START, AUTO_POLL, AUTO_PREPARE, AUTO_SET }
    private data class PendingClipboard(val sequence: Long, val expected: ClipboardExpected)
    private var pendingClipboard: PendingClipboard? = null
    private val clipboardTimeout = Runnable {
        val pending = pendingClipboard
        pendingClipboard = null
        if (pending != null) listener.onClipboardResponse(ClipboardResponse(pending.sequence, ClipboardResult.Unavailable))
    }
    enum class TextSubmission { ACCEPTED, INVALID, BUSY, UNAVAILABLE }
    private data class PendingText(val sequence: Long, val bytes: Int, val isLastChunk: Boolean)
    private val pendingText = ArrayDeque<PendingText>()
    private var pendingTextBytes = 0
    private var textBatchPosted = false
    private var textBatchRejected = false
    private val textTimeout = Runnable { fail(transport = isTransportClosing()) }

    init {
        checkMainThread()
        egl = EglBase.create(sharedEglContext)
        factory = try { MediaFactory.create(context, egl.eglBaseContext) } catch (error: Throwable) {
            egl.release()
            throw error
        }
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        peer = try { factory.createPeerConnection(config, this) ?: throw IllegalStateException("Could not create media session") }
        catch (error: Throwable) {
            factory.dispose()
            egl.release()
            throw error
        }
        try {
            peer.setAudioRecording(false)
        } catch (error: Throwable) {
            peer.close()
            peer.dispose()
            factory.dispose()
            egl.release()
            throw error
        }
    }

    fun acceptOffer(sdp: String) {
        checkMainThread()
        check(state == State.IDLE)
        state = State.NEGOTIATING
        handler.postDelayed(timeout, 20_000)
        try {
            peer.setRemoteDescription(observer(onSet = {
                peer.createAnswer(observer(onCreate = { answer ->
                    peer.setLocalDescription(observer(onSet = {
                        localSet = true
                        answerIfReady()
                    }), answer)
                }), MediaConstraints())
            }), SessionDescription(SessionDescription.Type.OFFER, sdp))
        } catch (_: RuntimeException) { fail() }
    }

    private fun answerIfReady() {
        if (state != State.NEGOTIATING || !localSet || peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) return
        val answer = peer.localDescription?.description ?: return fail()
        state = State.ANSWER_READY
        handler.removeCallbacks(timeout)
        // ICE候補の収集後もDTLSや画面取得が完了しない場合があるため、別の制限時間を設ける。
        handler.postDelayed(timeout, 20_000)
        listener.onAnswer(answer)
    }

    private fun observer(onCreate: (SessionDescription) -> Unit = {}, onSet: () -> Unit = {}) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = postIfOpen { onCreate(description) }
        override fun onSetSuccess() = postIfOpen { onSet() }
        override fun onCreateFailure(error: String) = postIfOpen { fail() }
        override fun onSetFailure(error: String) = postIfOpen { fail() }
    }

    private fun postIfOpen(action: () -> Unit) {
        handler.post {
            if (state != State.CLOSED) {
                try { action() } catch (_: RuntimeException) { fail() }
            }
        }
    }

    private fun showTrackIfReady() {
        val track = remoteTrack ?: return
        if (connected && !trackShown) {
            trackShown = true
            listener.onVideo(track)
        }
    }

    fun requestVideoStatistics(callback: (VideoStatistics) -> Unit): Boolean {
        checkMainThread()
        if (state != State.ANSWER_READY || !connected) return false
        return try {
            peer.getStats { report ->
                val snapshot = VideoStatistics.from(report.statsMap)
                postIfOpen { callback(snapshot) }
            }
            true
        } catch (_: RuntimeException) { false }
    }

    fun sendClick(click: PointerClick): Boolean {
        return sendInput(click.sequence, click.captureRevision) { PointerClickCodec.encode(click) }
    }

    fun sendText(batch: List<KeyboardText>): TextSubmission {
        checkMainThread()
        val first = batch.firstOrNull() ?: return TextSubmission.INVALID
        val current = inputChannel(first.sequence, first.captureRevision) ?: return TextSubmission.UNAVAILABLE
        var previous = lastSentSequence
        val frames = ArrayList<ByteArray>(batch.size)
        var bytes = 0
        for ((index, text) in batch.withIndex()) {
            if (text.captureRevision != first.captureRevision || text.sequence <= previous) return TextSubmission.INVALID
            val frame = try {
                KeyboardTextCodec.encode(text.copy(isLastChunk = index == batch.lastIndex))
            } catch (_: KeyboardTextCodec.MessageException) {
                return TextSubmission.INVALID
            }
            if (frame.size > MAX_PENDING_TEXT_BYTES - bytes) return TextSubmission.INVALID
            bytes += frame.size
            frames.add(frame)
            previous = text.sequence
        }
        if (bytes + maxOf(pendingTextBytes.toLong(), current.bufferedAmount()) > MAX_PENDING_TEXT_BYTES) return TextSubmission.BUSY
        val alreadyPending = pendingText.isNotEmpty()
        for ((index, frame) in frames.withIndex()) {
            val sequence = batch[index].sequence
            val accepted = try { sendFrame(current, sequence, frame) } catch (_: RuntimeException) { false }
            if (!accepted) {
                if (pendingText.isNotEmpty()) fail(transport = isTransportClosing())
                return TextSubmission.UNAVAILABLE
            }
            pendingText.addLast(PendingText(sequence, frame.size, index == batch.lastIndex))
            pendingTextBytes += frame.size
        }
        if (!alreadyPending) handler.postDelayed(textTimeout, 10_000)
        return TextSubmission.ACCEPTED
    }

    fun hasUnconfirmedText(): Boolean {
        checkMainThread()
        return pendingText.isNotEmpty()
    }

    fun isTransportClosing(): Boolean {
        checkMainThread()
        return state == State.CLOSED || channel?.isClosingOrClosed() == true
    }

    private fun DataChannel.isClosingOrClosed(): Boolean = when (state()) {
        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> true
        else -> false
    }

    fun endCapture(): Boolean {
        checkMainThread()
        captureEnded = true
        pendingMove = null
        val textUnconfirmed = pendingText.isNotEmpty()
        clearPendingText()
        clearPendingClipboard()
        return textUnconfirmed
    }

    private fun clearPendingText() {
        handler.removeCallbacks(textTimeout)
        pendingText.clear()
        pendingTextBytes = 0
        textBatchPosted = false
        textBatchRejected = false
    }

    private fun receiveTextResult(data: ByteArray): Boolean {
        val result = try { KeyboardTextResultCodec.decode(data) } catch (_: KeyboardTextResultCodec.MessageException) { return false }
        // 映像の終了通知より遅れて、同じ共有の文字入力結果が届くことがある。
        if (captureEnded) return true
        if (pendingText.peekFirst()?.sequence != result.sequence) { fail(); return true }
        val pending = pendingText.removeFirst()
        pendingTextBytes -= pending.bytes
        if (result.posted) textBatchPosted = true else textBatchRejected = true
        handler.removeCallbacks(textTimeout)
        if (pendingText.isNotEmpty()) handler.postDelayed(textTimeout, 10_000)
        if (pending.isLastChunk) {
            val posted = textBatchPosted
            val rejected = textBatchRejected
            textBatchPosted = false
            textBatchRejected = false
            if (rejected) listener.onTextRejected(partial = posted)
        }
        return true
    }

    fun requestPreview(preview: KeyboardPreview): Boolean =
        sendInput(preview.sequence, preview.captureRevision, preview::encode)

    fun sendKey(key: KeyboardKey): Boolean {
        return sendInput(key.sequence, key.captureRevision) { KeyboardKeyCodec.encode(key) }
    }

    fun sendScroll(scroll: me.mallows.komado.protocol.PointerScroll): Boolean {
        return sendInput(scroll.sequence, scroll.captureRevision) { me.mallows.komado.protocol.PointerScrollCodec.encode(scroll) }
    }

    fun sendDrag(drag: me.mallows.komado.protocol.PointerDrag): Boolean {
        return sendInput(drag.sequence, drag.captureRevision) { me.mallows.komado.protocol.PointerDragCodec.encode(drag) }
    }

    fun sendClipboard(request: ClipboardRequest): Boolean {
        checkMainThread()
        if (pendingClipboard != null) return false
        if (!sendInput(request.sequence, request.captureRevision) { ClipboardCodec.encodeRequest(request) }) return false
        val expected = when (request.operation) {
            ClipboardOperation.Get -> ClipboardExpected.GET
            ClipboardOperation.Prepare -> ClipboardExpected.PREPARE
            is ClipboardOperation.Set -> ClipboardExpected.SET
            ClipboardOperation.AutoStart -> ClipboardExpected.AUTO_START
            ClipboardOperation.AutoPoll -> ClipboardExpected.AUTO_POLL
            ClipboardOperation.AutoPrepare -> ClipboardExpected.AUTO_PREPARE
            is ClipboardOperation.AutoSet -> ClipboardExpected.AUTO_SET
        }
        pendingClipboard = PendingClipboard(request.sequence, expected)
        handler.postDelayed(clipboardTimeout, 10_000)
        return true
    }

    private fun receiveClipboard(data: ByteArray) {
        val response = try { ClipboardCodec.decodeResponse(data) } catch (_: Exception) { fail(); return }
        val pending = pendingClipboard ?: return
        if (response.sequence != pending.sequence) return
        val valid = when (response.result) {
            ClipboardResult.Unavailable, ClipboardResult.Busy -> true
            ClipboardResult.Changed -> pending.expected == ClipboardExpected.SET ||
                pending.expected == ClipboardExpected.AUTO_PREPARE || pending.expected == ClipboardExpected.AUTO_SET
            ClipboardResult.Ok -> pending.expected == ClipboardExpected.SET || pending.expected == ClipboardExpected.AUTO_SET
            ClipboardResult.Ready -> pending.expected == ClipboardExpected.PREPARE || pending.expected == ClipboardExpected.AUTO_PREPARE
            ClipboardResult.Started -> pending.expected == ClipboardExpected.AUTO_START
            ClipboardResult.Unchanged -> pending.expected == ClipboardExpected.AUTO_POLL
            is ClipboardResult.Text -> pending.expected == ClipboardExpected.GET || pending.expected == ClipboardExpected.AUTO_POLL
        }
        if (!valid) { fail(); return }
        clearPendingClipboard()
        listener.onClipboardResponse(response)
    }

    private fun clearPendingClipboard() {
        pendingClipboard = null
        handler.removeCallbacks(clipboardTimeout)
    }

    fun sendMove(move: PointerMove): Boolean {
        checkMainThread()
        val current = inputChannel(move.sequence, move.captureRevision) ?: return false
        if (move.sequence <= (pendingMove?.sequence ?: 0L)) return false
        val frame = try { PointerMoveCodec.encode(move) } catch (_: PointerMoveCodec.MessageException) { return false }
        // バッファの減少通知を取り逃がさないよう、残量を読む前に移動を保留する。
        pendingMove = PendingMove(move.sequence, frame)
        return flushMove(current)
    }

    private fun flushMove(current: DataChannel): Boolean {
        val move = pendingMove ?: return true
        return current.bufferedAmount() > 0 || sendFrame(current, move.sequence, move.frame)
    }

    private fun inputChannel(sequence: Long, revision: Long): DataChannel? {
        if (state != State.ANSWER_READY || captureEnded || captureRevision != revision ||
            sequence <= lastSentSequence || !connected) return null
        return channel?.takeIf { it.state() == DataChannel.State.OPEN }
    }

    private fun sendInput(sequence: Long, revision: Long, encode: () -> ByteArray): Boolean {
        checkMainThread()
        val current = inputChannel(sequence, revision) ?: return false
        val data = try { encode() } catch (_: Exception) { return false }
        return sendFrame(current, sequence, data)
    }

    private fun sendFrame(current: DataChannel, sequence: Long, data: ByteArray): Boolean {
        if (!current.send(DataChannel.Buffer(ByteBuffer.wrap(data), false))) return false
        lastSentSequence = sequence
        if (pendingMove?.let { it.sequence <= sequence } == true) pendingMove = null
        return true
    }

    private fun fail(transport: Boolean = false) {
        if (state == State.CLOSED) return
        val textUnconfirmed = pendingText.isNotEmpty()
        close()
        if (textUnconfirmed) listener.onTextDeliveryUnconfirmed()
        if (transport) listener.onTransportFailure() else listener.onFailure()
    }

    override fun close() {
        checkMainThread()
        if (state == State.CLOSED) return
        state = State.CLOSED
        handler.removeCallbacks(timeout)
        pendingMove = null
        clearPendingClipboard()
        clearPendingText()
        try {
            if (trackShown) listener.onVideo(null)
        } finally {
            trackShown = false
            remoteTrack = null
            remoteAudio = null
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
            peer.dispose()
            // すでに届いたチャネルを解放してからWebRTCのスレッドを終了する。
            handler.post {
                factory.dispose()
                egl.release()
            }
        }
    }

    override fun onTrack(transceiver: RtpTransceiver) {
        val received = transceiver.receiver.track()
        if (received is AudioTrack) {
            postIfOpen {
                if (remoteAudio == null) remoteAudio = received
                else if (remoteAudio !== received) fail()
            }
            return
        }
        val track = received as? VideoTrack ?: return
        postIfOpen {
            if (remoteTrack == null) {
                remoteTrack = track
                showTrackIfReady()
            } else if (remoteTrack !== track) fail()
        }
    }
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = postIfOpen { answerIfReady() }
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
        if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.DISCONNECTED) postIfOpen { fail(transport = true) }
    }
    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        if (state == PeerConnection.PeerConnectionState.CONNECTED) postIfOpen {
            connected = true
            showTrackIfReady()
        } else if (state == PeerConnection.PeerConnectionState.FAILED || state == PeerConnection.PeerConnectionState.DISCONNECTED) postIfOpen { fail(transport = true) }
    }
    override fun onDataChannel(dataChannel: DataChannel) {
        handler.post {
            if (state == State.CLOSED) dataChannel.dispose()
            else if (channel != null || dataChannel.label() != "control") {
                dataChannel.dispose()
                fail()
            } else {
                channel = dataChannel
                fun checkChannelState() {
                    postIfOpen {
                        if (channel !== dataChannel) return@postIfOpen
                        if (dataChannel.isClosingOrClosed()) fail(transport = true)
                    }
                }
                dataChannel.registerObserver(object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previousAmount: Long) {
                        if (pendingMove != null) postIfOpen {
                            if (channel === dataChannel && dataChannel.state() == DataChannel.State.OPEN && !flushMove(dataChannel)) {
                                fail(transport = isTransportClosing())
                            }
                        }
                    }
                    override fun onStateChange() = checkChannelState()
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        if (buffer.binary || buffer.data.remaining() !in 1..ClipboardCodec.MAX_MESSAGE_BYTES) {
                            postIfOpen { fail() }
                            return
                        }
                        val data = ByteArray(buffer.data.remaining())
                        buffer.data.get(data)
                        postIfOpen {
                            if (captureRevision == null) {
                                val revision = try { CaptureReadyCodec.decode(data) } catch (_: Exception) { fail(); return@postIfOpen }
                                captureRevision = revision
                                handler.removeCallbacks(timeout)
                                listener.onCaptureReady(revision)
                            } else {
                                val blocked = InputBlocked.decode(data)
                                if (blocked != null) {
                                    if (!captureEnded) listener.onInputBlocked(blocked)
                                } else {
                                    val preview = KeyboardPreview.decode(data)
                                    if (preview != null) {
                                        if (!captureEnded && preview.captureRevision == captureRevision) {
                                            listener.onPreviewConfirmed(preview.sequence)
                                        }
                                    } else if (!receiveTextResult(data)) receiveClipboard(data)
                                }
                            }
                        }
                    }
                })
                checkChannelState()
            }
        }
    }
    override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceCandidate(candidate: IceCandidate) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
    override fun onAddStream(stream: MediaStream) = Unit
    override fun onRemoveStream(stream: MediaStream) = Unit
    override fun onRenegotiationNeeded() = Unit
    override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
    override fun onRemoveTrack(receiver: RtpReceiver) = postIfOpen { fail() }

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Media session must be managed on the main thread" }
    }
}
