package me.mallows.komado

import android.content.Context
import android.os.Handler
import android.os.Looper
import me.mallows.komado.protocol.CaptureReady
import me.mallows.komado.protocol.ControlResponse
import me.mallows.komado.protocol.ControlInput
import me.mallows.komado.protocol.PointerDrag
import me.mallows.komado.protocol.PointerDragAck
import me.mallows.komado.protocol.PointerInput
import me.mallows.komado.protocol.PointerLayout
import me.mallows.komado.protocol.InputBlocked
import me.mallows.komado.protocol.PointerMove
import me.mallows.komado.protocol.SessionDescriptionLimit
import me.mallows.komado.protocol.KeyboardField
import me.mallows.komado.protocol.KeyboardFocus
import me.mallows.komado.protocol.KeyboardPreview
import me.mallows.komado.protocol.KeyboardText
import me.mallows.komado.protocol.KeyboardTextResult
import me.mallows.komado.protocol.KeyboardKey
import me.mallows.komado.protocol.ClipboardCodec
import me.mallows.komado.protocol.ClipboardRequest
import me.mallows.komado.protocol.ClipboardResponse
import me.mallows.komado.protocol.ClipboardResult
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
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
// WebRTCのバッファが空でも回線上には未着の移動が残る。60Hzで約130ミリ秒分まで先に送る。
private const val MAX_IN_FLIGHT_DRAG_MOVES = 8
internal const val RECONNECT_GRACE_MILLIS = 5_000L

internal class AndroidMediaSession(
    context: Context,
    private val listener: Listener,
    sharedEglContext: EglBase.Context,
) : PeerConnection.Observer, AutoCloseable {
    interface Listener {
        fun onAnswer(sdp: String)
        fun onCaptureReady(revision: Long)
        fun onPointerLayoutChanged() = Unit
        // 破棄したトラックへの描画を防ぐため、ピアを閉じる前に同期的に切り離す。
        fun onVideo(track: VideoTrack?)
        fun onFailure()
        fun onCaptureStartTimeout(): Boolean = false
        fun onTransportFailure() = onFailure()
        fun onTransportInterrupted(interrupted: Boolean) = Unit
        fun onTextDeliveryUnconfirmed() = Unit
        fun onTextRejected(partial: Boolean) = Unit
        fun onPreviewConfirmed(sequence: Long) = Unit
        fun onKeyboardFieldChanged(field: KeyboardField) = Unit
        fun onKeyboardFocus(result: KeyboardFocus) = Unit
        fun onInputBlocked(input: InputBlocked) = Unit
        fun onClipboardResponse(action: ClipboardAction, response: ClipboardResponse) = Unit
    }

    private enum class State { IDLE, NEGOTIATING, ANSWER_READY, CLOSED }
    private val handler = Handler(Looper.getMainLooper())
    private val egl: EglBase
    private val factory: PeerConnectionFactory
    private val peer: PeerConnection
    private var state = State.IDLE
    private var localSet = false
    private var connected = false
    private var interrupted = false
    private val reconnectTimeout = Runnable { fail(transport = true) }
    private var remoteTrack: VideoTrack? = null
    private var remoteAudio: AudioTrack? = null
    private var trackShown = false
    private var captureRevision: Long? = null
    var pointerLayout: PointerLayout? = null
        private set
    private var captureEnded = false
    private var lastSentSequence = 0L
    private var channel: DataChannel? = null
    private val timeout = Runnable {
        if (state != State.ANSWER_READY || !listener.onCaptureStartTimeout()) fail()
    }
    private data class PendingMove(val sequence: Long, val frame: ByteArray, val dragging: Boolean)
    @Volatile private var pendingMove: PendingMove? = null
    private val inFlightDragMoves = mutableSetOf<Long>()
    private data class PendingClipboard(val sequence: Long, val action: ClipboardAction)
    private var pendingClipboard: PendingClipboard? = null
    val pendingClipboardAction get() = pendingClipboard?.action
    private val clipboardTimeout = Runnable {
        val pending = pendingClipboard
        pendingClipboard = null
        if (pending != null) listener.onClipboardResponse(pending.action, ClipboardResponse(pending.sequence, ClipboardResult.Unavailable))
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
            // 中継サーバーを使わずUDPで直接つなぐためTCPの候補は省き、Wi-Fiがあればモバイル回線の候補も省く。
            // VPNでしか届かないMacもあるため、VPNの候補は残す。
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.LOW_COST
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
        val answer = peer.localDescription?.description?.let(SessionDescriptionLimit::fit) ?: return fail()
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

    suspend fun videoStatistics(): VideoStatistics? {
        checkMainThread()
        if (state != State.ANSWER_READY || !connected || captureEnded) return null
        return withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { reply ->
                try {
                    peer.getStats { report ->
                        if (reply.isActive) reply.resume(VideoStatistics.from(report.statsMap))
                    }
                } catch (_: RuntimeException) {
                    if (reply.isActive) reply.resume(null)
                }
            }
        }
    }

    fun sendText(batch: List<KeyboardText>): TextSubmission {
        checkMainThread()
        val first = batch.firstOrNull() ?: return TextSubmission.INVALID
        val current = inputChannel(first) ?: return TextSubmission.UNAVAILABLE
        var previous = lastSentSequence
        val frames = ArrayList<ByteArray>(batch.size)
        var bytes = 0
        for ((index, text) in batch.withIndex()) {
            if (text.captureRevision != first.captureRevision || text.composition != first.composition || text.focus != first.focus ||
                text.sequence <= previous) return TextSubmission.INVALID
            val frame = try {
                text.copy(isLastChunk = index == batch.lastIndex).encode()
            } catch (_: IllegalArgumentException) {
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
            val accepted = try { sendAfterDragMove(current, sequence, frame) } catch (_: RuntimeException) { false }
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
        return state == State.CLOSED || interrupted || channel?.isClosingOrClosed() == true
    }

    private fun DataChannel.isClosingOrClosed(): Boolean = when (state()) {
        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> true
        else -> false
    }

    fun endCapture(): Boolean {
        checkMainThread()
        captureEnded = true
        clearPendingMoves()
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

    private fun receiveControl(data: ByteArray) {
        // 映像の終了通知より遅れて、同じ共有の応答が届くことがある。
        if (captureEnded) return
        val response = ControlResponse.decode(data) ?: return fail()
        if (captureRevision == null && response !is CaptureReady) return fail()
        when (response) {
            is CaptureReady -> {
                if (captureRevision != null) return fail()
                captureRevision = response.revision
                handler.removeCallbacks(timeout)
                listener.onCaptureReady(response.revision)
            }
            is PointerLayout -> {
                val previous = pointerLayout?.revision ?: captureRevision ?: return fail()
                if (response.revision <= previous) return fail()
                clearPendingMoves()
                pointerLayout = response
                listener.onPointerLayoutChanged()
            }
            is PointerDragAck -> {
                if (!inFlightDragMoves.remove(response.sequence)) return
                val current = channel ?: return
                if (!flushMove(current)) fail(transport = isTransportClosing())
            }
            is InputBlocked -> listener.onInputBlocked(response)
            is KeyboardField -> listener.onKeyboardFieldChanged(response)
            is KeyboardFocus -> listener.onKeyboardFocus(response)
            is KeyboardPreview -> if (response.captureRevision == captureRevision) listener.onPreviewConfirmed(response.sequence)
            is KeyboardTextResult -> receiveTextResult(response)
            is ClipboardResponse -> receiveClipboard(response)
        }
    }

    private fun receiveTextResult(result: KeyboardTextResult) {
        if (pendingText.peekFirst()?.sequence != result.sequence) return fail()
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
    }

    fun requestPreview(preview: KeyboardPreview) = sendInput(preview)

    fun sendKey(key: KeyboardKey) = sendInput(key)

    fun sendPointer(input: PointerInput) = sendInput(input)

    fun sendClipboard(request: ClipboardRequest): Boolean {
        checkMainThread()
        if (pendingClipboard != null) return false
        if (!sendInput(request)) return false
        pendingClipboard = PendingClipboard(request.sequence, ClipboardAction.of(request.operation))
        handler.postDelayed(clipboardTimeout, 10_000)
        return true
    }

    private fun receiveClipboard(response: ClipboardResponse) {
        val pending = pendingClipboard ?: return
        if (response.sequence != pending.sequence) return
        if (!pending.action.accepts(response.result)) { fail(); return }
        clearPendingClipboard()
        listener.onClipboardResponse(pending.action, response)
    }

    private fun clearPendingClipboard() {
        pendingClipboard = null
        handler.removeCallbacks(clipboardTimeout)
    }

    private fun clearPendingMoves() {
        pendingMove = null
        inFlightDragMoves.clear()
    }

    private fun flushMove(current: DataChannel): Boolean {
        val move = pendingMove ?: return true
        if (current.bufferedAmount() > 0 || move.dragging && inFlightDragMoves.size >= MAX_IN_FLIGHT_DRAG_MOVES) return true
        if (!sendFrame(current, move.sequence, move.frame)) return false
        if (move.dragging) inFlightDragMoves.add(move.sequence)
        return true
    }

    private fun inputChannel(input: ControlInput): DataChannel? {
        val revision = if (input is PointerInput) pointerLayout?.revision ?: captureRevision else captureRevision
        if (state != State.ANSWER_READY || captureEnded || revision != input.captureRevision ||
            input.sequence <= lastSentSequence || !connected || interrupted) return null
        return channel?.takeIf { it.state() == DataChannel.State.OPEN }
    }

    private fun sendInput(input: ControlInput): Boolean {
        checkMainThread()
        val current = inputChannel(input) ?: return false
        val data = try { input.encode() } catch (_: IllegalArgumentException) { return false }
        val dragging = input is PointerDrag && input.phase == PointerDrag.Phase.MOVE
        if (input is PointerDrag && !dragging) inFlightDragMoves.clear()
        if (input !is PointerMove && !dragging) return sendAfterDragMove(current, input.sequence, data)
        if (input.sequence <= (pendingMove?.sequence ?: 0L)) return false
        // バッファの減少通知を取り逃がさないよう、残量を読む前に移動を保留する。
        pendingMove = PendingMove(input.sequence, data, dragging)
        return flushMove(current)
    }

    private fun sendAfterDragMove(current: DataChannel, sequence: Long, data: ByteArray): Boolean {
        // 押下と解除だけが届くとクリックになるため、最後のドラッグ位置は先に送る。
        val move = pendingMove
        if (move != null && move.dragging && move.sequence < sequence &&
            !sendFrame(current, move.sequence, move.frame)) return false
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
        Diagnostics.failure(if (transport) "映像の通信が失敗" else "映像の共有が失敗")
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
        handler.removeCallbacks(reconnectTimeout)
        clearPendingMoves()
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
            // ピアの破棄後に、それまでに届いたチャネルを画面のスレッドで解放してからWebRTCのスレッドを終了する。
            BackgroundRelease.releaseMedia {
                peer.dispose()
                handler.post {
                    BackgroundRelease.releaseMedia {
                        factory.dispose()
                        egl.release()
                    }
                }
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
        Diagnostics.event("ICEの状態: $state")
        if (state == PeerConnection.IceConnectionState.FAILED) postIfOpen { fail(transport = true) }
    }
    override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
        Diagnostics.event("映像の接続状態: $state")
        when (state) {
            PeerConnection.PeerConnectionState.CONNECTED -> postIfOpen {
                connected = true
                if (interrupted) {
                    interrupted = false
                    handler.removeCallbacks(reconnectTimeout)
                    listener.onTransportInterrupted(false)
                }
                showTrackIfReady()
            }
            // 回線の切り替えなどで一時的に途切れても、数秒で戻れば同じ共有を続ける。
            // 戻るまでの操作は遅れて届くと意図と違う位置に作用するため送らない。
            PeerConnection.PeerConnectionState.DISCONNECTED -> postIfOpen {
                if (interrupted) return@postIfOpen
                interrupted = true
                clearPendingMoves()
                handler.postDelayed(reconnectTimeout, RECONNECT_GRACE_MILLIS)
                listener.onTransportInterrupted(true)
            }
            PeerConnection.PeerConnectionState.FAILED -> postIfOpen { fail(transport = true) }
            else -> Unit
        }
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
                        postIfOpen { receiveControl(data) }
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
