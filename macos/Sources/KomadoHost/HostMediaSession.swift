import Foundation
import KomadoCore
@preconcurrency import LiveKitWebRTC

@MainActor
final class HostMediaSession {
    enum SessionError: Error { case creationFailed, unexpectedState, gatheringFailed }
    enum Failure: Equatable, Sendable { case connection, media }
    private enum State { case idle, makingOffer, awaitingAnswer, applyingAnswer, answerApplied, closed }

    private let factory: LKRTCPeerConnectionFactory
    private let delegate: HostPeerDelegate
    private let peer: LKRTCPeerConnection
    let videoSource: LKRTCVideoSource
    let audioCapture: AudioCapture
    private let videoTrack: LKRTCVideoTrack
    private let videoSender: LKRTCRtpSender
    private let audioTrack: LKRTCAudioTrack
    private let dataChannel: LKRTCDataChannel
    private let onFailure: @Sendable (Failure) -> Void
    private var state: State = .idle
    private var pendingRevision: UInt64?
    private var announced = false
    private var keyboardField = KeyboardField.text
    private(set) var pointerLayout: PointerLayout?
    private var announceTimeout: Task<Void, Never>?
    private var nextBlockedNotice: [InputBlocked: ContinuousClock.Instant] = [:]

    let requestedLimits: CaptureLimits
    var captureLimits: CaptureLimits { requestedLimits.negotiated(codec: videoSender.parameters.codecs.first?.name) }

    init(route: MediaSessionGate, limits: CaptureLimits = CaptureLimits(), onControl: (@Sendable (ControlInput) -> Bool)? = nil,
         onFailure: @escaping @Sendable (Failure) -> Void) throws {
        requestedLimits = limits
        let factory = MediaFactory.create()
        let audioCapture = AudioCapture()
        guard factory.audioDeviceModule.setManualRenderingMode(true) == 0 else { throw SessionError.creationFailed }
        factory.audioDeviceModule.observer = audioCapture
        let delegate = HostPeerDelegate(route: route, onControl: onControl, onFailure: onFailure)
        let configuration = LKRTCConfiguration()
        configuration.iceServers = []
        configuration.sdpSemantics = .unifiedPlan
        // 中継サーバーを使わずUDPで直接つなぐため、TCPの候補は使わない。
        configuration.tcpCandidatePolicy = .disabled
        let constraints = LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let peer = factory.peerConnection(with: configuration, constraints: constraints, delegate: delegate) else {
            throw SessionError.creationFailed
        }
        let source = factory.videoSource(forScreenCast: true)
        let track = factory.videoTrack(with: source, trackId: "screen")
        let audio = factory.audioTrack(withTrackId: "audio")
        guard audio.setAudioProcessingOptions(.raw()).isSuccess else {
            peer.close()
            throw SessionError.creationFailed
        }
        // 同じストリームに入れると、音声との同期のために操作中の映像まで遅れる。
        guard let videoSender = peer.add(track, streamIds: ["komado"]),
              peer.add(audio, streamIds: ["komado-audio"]) != nil,
              let channel = peer.dataChannel(forLabel: "control", configuration: LKRTCDataChannelConfiguration()) else {
            peer.close()
            throw SessionError.creationFailed
        }
        self.factory = factory
        self.delegate = delegate
        self.peer = peer
        self.videoSource = source
        self.videoTrack = track
        self.videoSender = videoSender
        self.audioCapture = audioCapture
        self.audioTrack = audio
        self.dataChannel = channel
        self.onFailure = onFailure
        delegate.setOnChannelOpen { [weak self] in
            Task { @MainActor [weak self] in self?.channelOpened() }
        }
        channel.delegate = delegate
    }

    func announceCapture(revision: UInt64) throws {
        guard state == .answerApplied, pendingRevision == nil, !announced,
              (1...ControlInput.maximumSequence).contains(revision) else { throw SessionError.unexpectedState }
        pendingRevision = revision
        try sendCaptureIfReady()
        if pendingRevision != nil {
            announceTimeout = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(20)) } catch { return }
                guard let self, self.pendingRevision != nil else { return }
                self.close()
                Diagnostics.media.error("映像の開始を端末が確認しない")
                self.onFailure(.connection)
            }
        }
    }

    private func channelOpened() {
        do { try sendCaptureIfReady() } catch {
            Diagnostics.media.error("収録の開始を通知できない")
            close()
            onFailure(.media)
        }
    }

    private func sendCaptureIfReady() throws {
        guard state != .closed, let revision = pendingRevision, dataChannel.readyState == .open else { return }
        let data = try CaptureReady(revision: revision).encode()
        guard delegate.enableControl(revision: revision) else { throw SessionError.unexpectedState }
        guard dataChannel.sendData(LKRTCDataBuffer(data: data, isBinary: false)) else { throw SessionError.creationFailed }
        pendingRevision = nil
        announced = true
        announceTimeout?.cancel()
        announceTimeout = nil
        if let pointerLayout { try sendPointerLayout(pointerLayout) }
        if keyboardField == .password, !sendControl(keyboardField.message) { throw SessionError.creationFailed }
    }

    func updateKeyboardField(_ field: KeyboardField, focusChanged: Bool) throws {
        guard focusChanged || field != keyboardField else { return }
        if announced, !sendControl(field.message) { throw SessionError.creationFailed }
        keyboardField = field
    }

    func updatePointerLayout(_ layout: PointerLayout) throws {
        guard state == .answerApplied, layout.revision > (pointerLayout?.revision ?? 0) else {
            throw SessionError.unexpectedState
        }
        pointerLayout = layout
        if announced { try sendPointerLayout(layout) }
    }

    private func sendPointerLayout(_ layout: PointerLayout) throws {
        let data = try layout.encode()
        guard delegate.advancePointer(to: layout.revision), sendControl(data) else { throw SessionError.creationFailed }
    }

    func sendClipboardResponse(_ response: ClipboardResponse) -> Bool { sendControl(try? response.encode()) }

    func sendTextResult(_ result: KeyboardTextResult) -> Bool { sendControl(try? result.encode()) }

    func sendKeyboardFocus(_ result: KeyboardFocus) -> Bool {
        guard sendControl(try? result.encode()) else { return false }
        if let field = result.field { keyboardField = field }
        return true
    }

    func acknowledgeDrag(_ pointer: PointerInput) -> Bool {
        guard let message = pointer.dragAcknowledgement else { return true }
        return sendControl(message)
    }

    func confirmKeyboardPreview(_ preview: KeyboardPreview) { _ = sendControl(try? preview.encode()) }

    private func sendControl(_ data: Data?) -> Bool {
        guard state == .answerApplied, announced, dataChannel.readyState == .open, let data else { return false }
        return dataChannel.sendData(LKRTCDataBuffer(data: data, isBinary: false))
    }

    func notifyInputBlocked(_ input: InputBlocked) {
        let now = ContinuousClock.now
        guard nextBlockedNotice[input].map({ now >= $0 }) ?? true, sendControl(input.message) else { return }
        nextBlockedNotice[input] = now + .seconds(3)
    }

    func makeOffer() async throws -> String {
        guard state == .idle else { throw SessionError.unexpectedState }
        state = .makingOffer
        do {
            if requestedLimits.exceedsH264Level31, let video = peer.transceivers.first(where: { $0.mediaType == .video }) {
                let codecs = factory.rtpSenderCapabilities(forKind: "video").codecs
                func priority(_ codec: LKRTCRtpCodecCapability) -> Int {
                    CaptureLimits.highResolutionCodecs.firstIndex(of: codec.name) ?? Int.max
                }
                try video.setCodecPreferences(codecs.sorted { priority($0) < priority($1) }, error: ())
            }
            let offer: LKRTCSessionDescription = try await Self.awaitCompletion { complete in
                peer.offer(for: LKRTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { description, error in
                    if let description, error == nil { complete(.success(description)) }
                    else { complete(.failure(SessionError.creationFailed)) }
                }
            }
            guard state == .makingOffer else { throw SessionError.unexpectedState }
            let _: Void = try await Self.awaitCompletion { complete in
                peer.setLocalDescription(offer) { error in
                    if error == nil { complete(.success(())) }
                    else { complete(.failure(SessionError.creationFailed)) }
                }
            }
            try await delegate.waitForGathering()
            guard state == .makingOffer, let description = peer.localDescription?.sdp else { throw SessionError.unexpectedState }
            guard let sdp = SessionDescriptionLimit.fit(description) else { throw SessionError.creationFailed }
            state = .awaitingAnswer
            return sdp
        } catch {
            close()
            throw error
        }
    }

    func applyAnswer(_ sdp: String) async throws {
        guard state == .awaitingAnswer else { throw SessionError.unexpectedState }
        state = .applyingAnswer
        do {
            let _: Void = try await Self.awaitCompletion { complete in
                peer.setRemoteDescription(LKRTCSessionDescription(type: .answer, sdp: sdp)) { error in
                    if let error { complete(.failure(error)) }
                    else { complete(.success(())) }
                }
            }
            guard state == .applyingAnswer else { throw SessionError.unexpectedState }
            state = .answerApplied
        } catch {
            close()
            throw error
        }
    }

    static func awaitCompletion<Value: Sendable>(
        _ request: (@escaping @Sendable (Result<Value, Error>) -> Void) -> Void
    ) async throws -> Value {
        try Task.checkCancellation()
        // WebRTCが完了通知を返さなくても、共有を取り消したら終了処理を続ける。
        let completion = AsyncThrowingStream<Value, Error>(bufferingPolicy: .bufferingOldest(1)) { reply in
            request { result in
                reply.yield(with: result)
                reply.finish()
            }
        }
        var iterator = completion.makeAsyncIterator()
        guard let value = try await iterator.next() else { throw CancellationError() }
        try Task.checkCancellation()
        return value
    }

    func close() {
        guard state != .closed else { return }
        state = .closed
        pendingRevision = nil
        announceTimeout?.cancel()
        announceTimeout = nil
        delegate.close()
        audioCapture.setEnabled(false)
        dataChannel.close()
        peer.close()
    }
}

final class HostPeerDelegate: NSObject, LKRTCPeerConnectionDelegate, LKRTCDataChannelDelegate, @unchecked Sendable {
    private let route: MediaSessionGate
    private let onFailure: @Sendable (HostMediaSession.Failure) -> Void
    private let onControl: (@Sendable (ControlInput) -> Bool)?
    private let gathering: AsyncStream<Void>
    private let continuation: AsyncStream<Void>.Continuation
    private let lock = NSLock()
    private let controlDeliveryLock = NSLock()
    private var closed = false
    private let control = ControlInputGate()
    private var onChannelOpen: (@Sendable () -> Void)?
    private var disconnectTimeout: DispatchWorkItem?
    // 回線の切り替えや電波の弱まりで一時的に途切れても、この時間内に戻れば共有を続ける。
    static let reconnectGrace: DispatchTimeInterval = .seconds(5)

    init(route: MediaSessionGate, onControl: (@Sendable (ControlInput) -> Bool)?,
         onFailure: @escaping @Sendable (HostMediaSession.Failure) -> Void) {
        self.route = route
        self.onControl = onControl
        self.onFailure = onFailure
        (gathering, continuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(1))
    }

    func waitForGathering() async throws {
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask { [gathering] in
                var iterator = gathering.makeAsyncIterator()
                guard await iterator.next() != nil else { throw HostMediaSession.SessionError.gatheringFailed }
            }
            group.addTask {
                try await Task.sleep(for: .seconds(20))
                throw HostMediaSession.SessionError.gatheringFailed
            }
            _ = try await group.next()
            group.cancelAll()
        }
    }

    func close() {
        let first = lock.withLock {
            if closed { return false }
            closed = true
            disconnectTimeout?.cancel()
            disconnectTimeout = nil
            return true
        }
        if first { control.close(); route.close(); continuation.finish() }
    }

    func setOnChannelOpen(_ callback: @escaping @Sendable () -> Void) {
        lock.withLock { onChannelOpen = callback }
    }

    func enableControl(revision: UInt64) -> Bool { control.enable(revision: revision) }
    func advancePointer(to revision: UInt64) -> Bool { control.advancePointer(to: revision) }

    private func fail(_ reason: HostMediaSession.Failure, cause: StaticString) {
        guard route.failIfActive() else { return }
        Diagnostics.media.error("共有が失敗: \(String(describing: reason), privacy: .public) \(cause.description, privacy: .public)")
        control.close()
        continuation.finish()
        onFailure(reason)
    }

    func dataChannelDidChangeState(_ dataChannel: LKRTCDataChannel) {
        if dataChannel.readyState == .open {
            let callback = lock.withLock { closed ? nil : onChannelOpen }
            callback?()
        } else if dataChannel.readyState == .closing || dataChannel.readyState == .closed {
            fail(.connection, cause: "制御チャンネルが閉じた")
        }
    }

    func dataChannel(_ dataChannel: LKRTCDataChannel, didReceiveMessageWith buffer: LKRTCDataBuffer) {
        controlDeliveryLock.withLock {
            guard route.isAllowed else { fail(.media, cause: "操作が許可されていない"); return }
            guard let input = control.accept(buffer.data, binary: buffer.isBinary) else { fail(.media, cause: "不正な操作データ"); return }
            let callback = lock.withLock { closed ? nil : onControl }
            guard let callback, callback(input) else { fail(.media, cause: "操作の待ち行列があふれた"); return }
        }
    }

    func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange stateChanged: LKRTCSignalingState) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didAdd stream: LKRTCMediaStream) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didRemove stream: LKRTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: LKRTCPeerConnection) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didGenerate candidate: LKRTCIceCandidate) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didRemove candidates: [LKRTCIceCandidate]) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didOpen dataChannel: LKRTCDataChannel) {}
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange newState: LKRTCIceGatheringState) {
        if newState == .complete { continuation.yield(()) }
    }
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange newState: LKRTCIceConnectionState) {
        Diagnostics.media.notice("ICEの状態: \(newState.rawValue, privacy: .public)")
        if newState == .failed { fail(.connection, cause: "ICEが失敗") }
    }
    @objc(peerConnection:didChangeConnectionState:)
    func peerConnection(_ peerConnection: LKRTCPeerConnection, didChange newState: LKRTCPeerConnectionState) {
        switch newState {
        case .connected:
            lock.withLock {
                disconnectTimeout?.cancel()
                disconnectTimeout = nil
            }
            route.connected()
        case .disconnected:
            let timeout = DispatchWorkItem { [weak self] in self?.fail(.connection, cause: "切断から復帰しない") }
            let scheduled = lock.withLock {
                guard !closed, disconnectTimeout == nil else { return false }
                disconnectTimeout = timeout
                return true
            }
            if scheduled { DispatchQueue.global().asyncAfter(deadline: .now() + Self.reconnectGrace, execute: timeout) }
        case .failed, .closed: fail(.connection, cause: "ピア接続が終了")
        default: break
        }
    }
}
