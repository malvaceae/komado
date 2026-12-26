import AVFoundation
import Foundation
import KomadoProtocol
@preconcurrency import LiveKitWebRTC

// ローカル記述の設定とICE候補収集の完了は、どちらの通知が先に届くこともある。
enum MediaAnswerState {
    case preparing, waitingForCandidates, sent

    mutating func shouldSend(localDescriptionSet: Bool, gatheringComplete: Bool) -> Bool {
        guard self != .sent else { return false }
        if localDescriptionSet { self = .waitingForCandidates }
        guard self == .waitingForCandidates, gatheringComplete else { return false }
        self = .sent
        return true
    }
}

@MainActor
final class MediaSession: NSObject, ObservableObject {
    @Published private(set) var videoTrack: LKRTCVideoTrack?
    @Published private(set) var captureRevision: UInt64?
    @Published private(set) var pointerLayout: PointerLayout?
    @Published private(set) var interrupted = false
    @Published var status = "画面を接続中…"

    var onAnswer: ((String) -> Void)?
    var onFailure: ((_ transport: Bool) -> Void)?
    var onClipboard: ((ClipboardResponse) -> Void)?
    var onTextRejected: ((Bool) -> Void)?
    var onTextUnconfirmed: (() -> Void)?
    var onInputBlocked: ((InputBlocked) -> Void)?
    var onKeyboardField: ((KeyboardField) -> Void)?
    var onKeyboardFocus: ((UInt64, KeyboardField?) -> Void)?
    var onPreviewConfirmed: ((UInt64) -> Void)?
    var onCaptureReady: (() -> Void)?
    var onCaptureStartTimeout: (() -> Void)?
    var onSetupFailed: (() -> Void)?

    private let factory: LKRTCPeerConnectionFactory
    private var peer: LKRTCPeerConnection?
    private var channel: LKRTCDataChannel?
    private var audioTrack: LKRTCAudioTrack?
    private var sequence: UInt64 = 0
    private var closed = false
    private var connected = false
    private var captureEnded = false
    private var answerState = MediaAnswerState.preparing
    private var playbackTask: Task<Void, Never>?
    private var iceGrace: Task<Void, Never>?
    private var startTimeout: Task<Void, Never>?
    private var textTimeout: Task<Void, Never>?
    private var clipboardTimeout: Task<Void, Never>?
    private var pendingText: [(sequence: UInt64, bytes: Int, last: Bool)] = []
    private var pendingTextBytes = 0
    private var textBatchPosted = false
    private var textBatchRejected = false
    private var pendingClipboard: UInt64?
    private var pendingClipboardOperation: ClipboardRequest.Operation?
    private var pendingMove: (sequence: UInt64, data: Data, dragging: Bool)?
    private var inFlightDragMoves = Set<UInt64>()
    private let maxPendingTextBytes = 4 * 1024 * 1024
    private let maxInFlightDragMoves = 8

    override init() {
        LKRTCPeerConnectionFactory.initialize()
        factory = LKRTCPeerConnectionFactory(encoderFactory: LKRTCDefaultVideoEncoderFactory(),
                                             decoderFactory: LKRTCDefaultVideoDecoderFactory())
        peer = Self.makePeer(factory: factory)
        super.init()
        peer?.delegate = self
    }

    func reset() {
        cancelPendingTasks()
        channel?.close()
        peer?.close()
        channel = nil
        audioTrack = nil
        videoTrack = nil
        captureRevision = nil
        pointerLayout = nil
        interrupted = false
        connected = false
        captureEnded = false
        answerState = .preparing
        status = "画面を接続中…"
        sequence = 0
        closed = false
        pendingText.removeAll()
        pendingTextBytes = 0
        pendingClipboard = nil
        pendingMove = nil
        inFlightDragMoves.removeAll()
        peer = Self.makePeer(factory: factory)
        peer?.delegate = self
    }

    private static func makePeer(factory: LKRTCPeerConnectionFactory) -> LKRTCPeerConnection? {
        let configuration = LKRTCConfiguration()
        configuration.iceServers = []
        configuration.sdpSemantics = .unifiedPlan
        configuration.tcpCandidatePolicy = .disabled
        let constraints = LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        return factory.peerConnection(with: configuration, constraints: constraints, delegate: nil)
    }

    private nonisolated static func preparePlayback() async {
        guard !Task.isCancelled else { return }
        let audio = AVAudioSession.sharedInstance()
        try? audio.setCategory(.playback, mode: .moviePlayback)
        guard !Task.isCancelled else { return }
        try? audio.setActive(true)
    }

    func acceptOffer(_ sdp: String) {
        guard let peer else {
            onSetupFailed?()
            return
        }
        startTimeout?.cancel()
        startTimeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(20))
            guard !Task.isCancelled else { return }
            self?.fail()
        }
        // 音声出力の切り替えに時間がかかっても、映像の接続応答を待たせない。
        playbackTask = Task { await Self.preparePlayback() }
        let offer = LKRTCSessionDescription(type: .offer, sdp: sdp)
        Task { [weak self] in
            guard let self, !self.closed, self.peer === peer else { return }
            do {
                try await peer.setRemoteDescription(offer)
                guard !self.closed, self.peer === peer else { return }
                let constraints = LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
                let answer = try await peer.answer(for: constraints)
                guard !self.closed, self.peer === peer else { return }
                try await peer.setLocalDescription(answer)
                guard !self.closed, self.peer === peer else { return }
                self.sendAnswerIfReady(localDescriptionSet: true)
            } catch {
                guard self.peer === peer else { return }
                self.fail()
            }
        }
    }

    func nextSequence() -> UInt64 {
        sequence += 1
        return sequence
    }

    var hasUnconfirmedText: Bool { !pendingText.isEmpty }
    var pendingClipboardSequence: UInt64? { pendingClipboard }

    func send(_ input: ControlInput) -> Bool {
        guard let channel = inputChannel(for: input), let data = try? input.encode() else { return false }
        if case let .pointer(pointer) = input, case .drag(.move) = pointer.action {
            if pointer.sequence <= (pendingMove?.sequence ?? 0) { return false }
            pendingMove = (pointer.sequence, data, true)
            return flushMove(channel)
        }
        if case let .pointer(pointer) = input, pointer.action == .move {
            if pointer.sequence <= (pendingMove?.sequence ?? 0) { return false }
            pendingMove = (pointer.sequence, data, false)
            return flushMove(channel)
        }
        if case let .pointer(pointer) = input, case .drag = pointer.action {
            inFlightDragMoves.removeAll()
        }
        let sent = sendAfterDragMove(channel, sequence: input.sequence, data: data)
        if sent { sequence = max(sequence, input.sequence) }
        return sent
    }

    enum TextSubmission { case accepted, invalid, busy, unavailable }

    func sendText(_ batch: [KeyboardText]) -> TextSubmission {
        guard let first = batch.first, let channel = inputChannel(for: .text(first)) else { return .unavailable }
        var previous = sequence
        var frames: [Data] = []
        var bytes = 0
        for text in batch {
            guard text.captureRevision == first.captureRevision, text.composition == first.composition,
                  text.focus == first.focus, text.sequence > previous,
                  let frame = try? text.encode(), frame.count <= maxPendingTextBytes - bytes else { return .invalid }
            bytes += frame.count
            frames.append(frame)
            previous = text.sequence
        }
        if bytes + max(pendingTextBytes, Int(channel.bufferedAmount)) > maxPendingTextBytes { return .busy }
        let alreadyPending = !pendingText.isEmpty
        for (index, frame) in frames.enumerated() {
            guard sendAfterDragMove(channel, sequence: batch[index].sequence, data: frame) else {
                if !pendingText.isEmpty { fail(transport: isTransportClosing) }
                return .unavailable
            }
            pendingText.append((batch[index].sequence, frame.count, index == batch.count - 1))
            pendingTextBytes += frame.count
            sequence = max(sequence, batch[index].sequence)
        }
        if !alreadyPending { startTextTimeout() }
        return .accepted
    }

    func sendClipboard(_ request: ClipboardRequest) -> Bool {
        guard pendingClipboard == nil, send(.clipboard(request)) else { return false }
        pendingClipboard = request.sequence
        pendingClipboardOperation = request.operation
        clipboardTimeout?.cancel()
        clipboardTimeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self, let sequence = self.pendingClipboard else { return }
            self.pendingClipboard = nil
            self.onClipboard?(ClipboardResponse(sequence: sequence, result: .unavailable))
        }
        return true
    }

    func endCapture() -> Bool {
        captureEnded = true
        pendingMove = nil
        inFlightDragMoves.removeAll()
        let unconfirmed = !pendingText.isEmpty
        clearPendingText()
        clearPendingClipboard()
        return unconfirmed
    }

    func close() {
        closed = true
        cancelPendingTasks()
        channel?.close()
        peer?.close()
        videoTrack = nil
        audioTrack = nil
    }

    func statistics() async -> MediaStatistics? {
        guard !closed, connected, let peer else { return nil }
        return await withCheckedContinuation { continuation in
            let once = StatisticsResult(continuation)
            peer.statistics { report in once.resume(MediaStatistics(report: report)) }
            DispatchQueue.main.asyncAfter(deadline: .now() + 5) { once.resume(nil) }
        }
    }

    private func sendAnswerIfReady(localDescriptionSet: Bool = false) {
        guard !closed, let peer,
              answerState.shouldSend(localDescriptionSet: localDescriptionSet,
                                     gatheringComplete: peer.iceGatheringState == .complete) else { return }
        guard let sdp = peer.localDescription?.sdp, let fitted = SessionDescriptionLimit.fit(sdp) else {
            fail()
            return
        }
        startTimeout?.cancel()
        startTimeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(20))
            guard !Task.isCancelled else { return }
            // 一覧へ戻る処理がMacに共有の停止を伝えてから、制御チャンネルを閉じる。
            self?.onCaptureStartTimeout?()
        }
        onAnswer?(fitted)
    }

    var isTransportClosing: Bool {
        closed || interrupted || channel.map { $0.readyState == .closing || $0.readyState == .closed } == true
    }

    private func fail(transport: Bool = false) {
        guard !closed else { return }
        if !pendingText.isEmpty { onTextUnconfirmed?() }
        close()
        onFailure?(transport)
    }

    private func handleControl(_ data: Data) {
        if captureEnded { return }
        guard let response = ControlResponse.decode(data) else { fail(); return }
        if captureRevision == nil, case .captureReady = response {} else if captureRevision == nil { fail(); return }
        switch response {
        case let .captureReady(ready):
            if captureRevision != nil { fail(); return }
            captureRevision = ready.revision
            startTimeout?.cancel()
            startTimeout = nil
            onCaptureReady?()
        case let .pointerLayout(layout):
            let previous = pointerLayout?.revision ?? captureRevision ?? 0
            if layout.revision <= previous { fail(); return }
            pendingMove = nil
            inFlightDragMoves.removeAll()
            pointerLayout = layout
        case let .dragAck(sequence):
            guard inFlightDragMoves.remove(sequence) != nil, let channel else { return }
            if !flushMove(channel) { fail(transport: isTransportClosing) }
        case let .inputBlocked(blocked):
            onInputBlocked?(blocked)
        case let .keyboardField(field):
            onKeyboardField?(field)
        case let .keyboardFocus(sequence, field):
            onKeyboardFocus?(sequence, field)
        case let .keyboardPreview(preview):
            if preview.captureRevision == captureRevision { onPreviewConfirmed?(preview.sequence) }
        case let .textResult(result):
            receiveTextResult(result)
        case let .clipboard(response):
            receiveClipboard(response)
        }
    }

    private func receiveTextResult(_ result: KeyboardTextResult) {
        guard pendingText.first?.sequence == result.sequence else { fail(); return }
        let pending = pendingText.removeFirst()
        pendingTextBytes -= pending.bytes
        if result.status == .posted { textBatchPosted = true } else { textBatchRejected = true }
        textTimeout?.cancel()
        if !pendingText.isEmpty { startTextTimeout() }
        if pending.last {
            let posted = textBatchPosted
            let rejected = textBatchRejected
            textBatchPosted = false
            textBatchRejected = false
            if rejected { onTextRejected?(posted) }
        }
    }

    private func receiveClipboard(_ response: ClipboardResponse) {
        guard let pending = pendingClipboard else { return }
        if response.sequence != pending { return }
        guard let operation = pendingClipboardOperation, Self.accepts(operation, response.result) else {
            fail()
            return
        }
        clearPendingClipboard()
        onClipboard?(response)
    }

    private static func accepts(_ operation: ClipboardRequest.Operation, _ result: ClipboardResponse.Result) -> Bool {
        switch (operation, result) {
        case (_, .unavailable), (_, .busy): true
        case (.set, .changed), (.autoPrepare, .changed), (.autoSet, .changed): true
        case (.set, .ok), (.autoSet, .ok): true
        case (.prepare, .ready), (.autoPrepare, .ready): true
        case (.autoStart, .started): true
        case (.autoPoll, .unchanged): true
        case (.get, .concealed): true
        case (.get, .text), (.autoPoll, .text): true
        default: false
        }
    }

    private func inputChannel(for input: ControlInput) -> LKRTCDataChannel? {
        let revision = { if case .pointer = input { return pointerLayout?.revision ?? captureRevision } else { return captureRevision } }()
        guard !closed, !captureEnded, connected, !interrupted, revision == input.captureRevision,
              let channel, channel.readyState == .open else { return nil }
        return channel
    }

    private func sendAfterDragMove(_ channel: LKRTCDataChannel, sequence: UInt64, data: Data) -> Bool {
        if let move = pendingMove, move.dragging, move.sequence < sequence,
           !channel.sendData(LKRTCDataBuffer(data: move.data, isBinary: false)) { return false }
        if pendingMove?.sequence ?? 0 < sequence { pendingMove = nil }
        return channel.sendData(LKRTCDataBuffer(data: data, isBinary: false))
    }

    private func flushMove(_ channel: LKRTCDataChannel) -> Bool {
        guard let move = pendingMove else { return true }
        if channel.bufferedAmount > 0 || move.dragging && inFlightDragMoves.count >= maxInFlightDragMoves { return true }
        guard channel.sendData(LKRTCDataBuffer(data: move.data, isBinary: false)) else { return false }
        if move.dragging { inFlightDragMoves.insert(move.sequence) }
        pendingMove = nil
        sequence = max(sequence, move.sequence)
        return true
    }

    private func startTextTimeout() {
        textTimeout?.cancel()
        textTimeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self else { return }
            self.fail(transport: self.isTransportClosing)
        }
    }

    private func clearPendingText() {
        textTimeout?.cancel()
        textTimeout = nil
        pendingText.removeAll()
        pendingTextBytes = 0
        textBatchPosted = false
        textBatchRejected = false
    }

    private func clearPendingClipboard() {
        pendingClipboard = nil
        pendingClipboardOperation = nil
        clipboardTimeout?.cancel()
        clipboardTimeout = nil
    }

    private func cancelPendingTasks() {
        playbackTask?.cancel()
        playbackTask = nil
        iceGrace?.cancel()
        iceGrace = nil
        startTimeout?.cancel()
        startTimeout = nil
        clearPendingText()
        clearPendingClipboard()
    }
}

extension MediaSession: LKRTCPeerConnectionDelegate {
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange stateChanged: LKRTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didAdd stream: LKRTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didRemove stream: LKRTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didRemove rtpReceiver: LKRTCRtpReceiver) {
        Task { @MainActor in
            guard self.peer === peerConnection else { return }
            self.fail()
        }
    }
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: LKRTCPeerConnection) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange newState: LKRTCIceConnectionState) {
        Task { @MainActor in
            guard !self.closed, self.peer === peerConnection else { return }
            switch newState {
            case .connected, .completed:
                self.connected = true
                self.interrupted = false
                self.iceGrace?.cancel()
                self.iceGrace = nil
            case .disconnected:
                // 回線の切り替えなどで一時的に途切れても、数秒で戻れば同じ共有を続ける。
                self.interrupted = true
                guard self.iceGrace == nil else { return }
                self.iceGrace = Task { @MainActor in
                    try? await Task.sleep(for: .seconds(5))
                    guard !Task.isCancelled else { return }
                    self.fail(transport: true)
                }
            case .failed:
                self.fail(transport: true)
            default:
                break
            }
        }
    }
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange newState: LKRTCIceGatheringState) {
        Task { @MainActor in
            guard self.peer === peerConnection else { return }
            self.sendAnswerIfReady()
        }
    }
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didGenerate candidate: LKRTCIceCandidate) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didRemove candidates: [LKRTCIceCandidate]) {}
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didOpen dataChannel: LKRTCDataChannel) {
        // Macは開通直後に共有開始を通知する。受信処理の登録はメインスレッドを待たずに済ませ、
        // チャンネルの設定とその後の通知は同じキューで順番に処理する。
        DispatchQueue.main.async {
            guard !self.closed, self.peer === peerConnection else { return }
            if self.channel != nil && self.channel !== dataChannel || dataChannel.label != "control" {
                dataChannel.close()
                self.fail()
                return
            }
            self.channel = dataChannel
        }
        dataChannel.delegate = self
    }
    nonisolated func peerConnection(_ peerConnection: LKRTCPeerConnection, didAdd rtpReceiver: LKRTCRtpReceiver, streams: [LKRTCMediaStream]) {
        Task { @MainActor in
            guard !self.closed, self.peer === peerConnection else { return }
            if let track = rtpReceiver.track as? LKRTCVideoTrack { self.videoTrack = track }
            if let track = rtpReceiver.track as? LKRTCAudioTrack {
                track.isEnabled = true
                if self.audioTrack == nil {
                    self.audioTrack = track
                } else if self.audioTrack !== track {
                    self.fail()
                }
            }
        }
    }
}

extension MediaSession: LKRTCDataChannelDelegate {
    nonisolated func dataChannelDidChangeState(_ dataChannel: LKRTCDataChannel) {
        DispatchQueue.main.async {
            guard self.channel === dataChannel else { return }
            if dataChannel.readyState == .closed || dataChannel.readyState == .closing { self.fail(transport: true) }
        }
    }
    nonisolated func dataChannel(_ dataChannel: LKRTCDataChannel, didReceiveMessageWith buffer: LKRTCDataBuffer) {
        let binary = buffer.isBinary
        let data = buffer.data
        DispatchQueue.main.async {
            guard !self.closed, self.channel === dataChannel else { return }
            guard !binary, (1...ClipboardCodec.maximumMessageBytes).contains(data.count) else {
                self.fail()
                return
            }
            self.handleControl(data)
        }
    }
    nonisolated func dataChannel(_ dataChannel: LKRTCDataChannel, didChangeBufferedAmount amount: UInt64) {
        DispatchQueue.main.async {
            guard !self.closed, self.channel === dataChannel else { return }
            if !self.flushMove(dataChannel) { self.fail(transport: self.isTransportClosing) }
        }
    }
}

private final class StatisticsResult: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<MediaStatistics?, Never>?

    init(_ continuation: CheckedContinuation<MediaStatistics?, Never>) {
        self.continuation = continuation
    }

    func resume(_ value: MediaStatistics?) {
        lock.lock()
        let pending = continuation
        continuation = nil
        lock.unlock()
        pending?.resume(returning: value)
    }
}
