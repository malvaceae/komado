import CryptoKit
import Foundation
import KomadoProtocol
import Network
import Security

enum HostConnectionError: Error {
    case invalidEndpoint
    case certificateRejected
    case authenticationRejected
    case protocolMismatch(macNeedsUpdate: Bool)
    case permissionRequired(HostPermission)
    case sessionInactive
    case sessionEnded(HostSessionEndReason)
    case catalogUnavailable
    case unexpectedMessage
    case watchStopped
    case offerCancelled
    case localNetworkDenied
    case registrationUnavailable
    case pairingConnectionUnavailable(Error)
    case closed

    // 別のアドレスで接続し直せば解決する可能性がある失敗。
    var isConnectionFailure: Bool {
        switch self {
        case .closed, .localNetworkDenied, .pairingConnectionUnavailable: true
        default: false
        }
    }

    static func isConnectionFailure(_ error: Error) -> Bool {
        if let error = error as? HostConnectionError { return error.isConnectionFailure }
        return error is NWError || error is POSIXError
    }
}

actor HostConnection {
    enum MediaState {
        case idle, expectingOffer, cancellingOffer, offerReceived, answerSent, stopping, refreshing

        mutating func receiveOffer(_ message: SignalMessage) throws -> String? {
            switch message {
            case let .offer(sdp):
                if self == .cancellingOffer { return nil }
                self = .offerReceived
                return sdp
            case .windowTitle, .captureChanged:
                return nil
            case .targetUnavailable, .catalogUnavailable, .captureFailed:
                // 取り消しと行き違った通知の後にも、Macは停止の応答を送る。
                if self == .cancellingOffer { return nil }
                self = .idle
                throw HostConnectionError.catalogUnavailable
            case .mediaStopped where self == .cancellingOffer:
                self = .idle
                throw HostConnectionError.offerCancelled
            default:
                throw HostConnectionError.unexpectedMessage
            }
        }

        mutating func stopRequest(refresh: Bool) throws -> SignalMessage {
            switch (self, refresh) {
            case (.offerReceived, false), (.answerSent, false):
                self = .stopping
                return .stopMedia
            case (.answerSent, true):
                self = .refreshing
                return .refreshWindow
            default:
                throw HostConnectionError.unexpectedMessage
            }
        }
    }

    private let connection: NWConnection
    private var decoder = SignalFrame.Decoder()
    private var pending: [Data] = []
    private var closed = false
    private var mediaState: MediaState = .idle
    private var resumeChecked = false
    private var watchingWindows = false
    private var watchStarting = false
    private var watchStartWaiters: [CheckedContinuation<Void, Never>] = []
    private var operationBusy = false
    private var operationWaiters: [CheckedContinuation<Void, Never>] = []
    private var inbox: [SignalMessage] = []
    private var waiters: [CheckedContinuation<SignalMessage, Error>] = []
    private var watchInbox: [SignalMessage] = []
    private var watchWaiters: [CheckedContinuation<SignalMessage, Error>] = []
    private var readerError: Error?
    private var readerStarted = false
    let deviceID: UUID

    private init(connection: NWConnection, deviceID: UUID, decoder: SignalFrame.Decoder, pending: [Data]) {
        self.connection = connection
        self.deviceID = deviceID
        self.decoder = decoder
        self.pending = pending
    }

    static func pair(endpoint: HostEndpoint, fingerprint: Data, name: String, invitation: Data,
                     key: DeviceSigningKey, saveRegistration: @Sendable (UUID) async throws -> Void) async throws -> HostConnection {
        let sending = SendingFlag()
        do {
            return try await pairSession(endpoint: endpoint, fingerprint: fingerprint, name: name, invitation: invitation,
                                         key: key, sending: sending, saveRegistration: saveRegistration)
        } catch {
            // 送信を始めた招待は、応答を受け取れなくてもMacで消費済みの場合がある。
            if !sending.value, HostConnectionError.isConnectionFailure(error) {
                throw HostConnectionError.pairingConnectionUnavailable(error)
            }
            throw error
        }
    }

    private static func pairSession(endpoint: HostEndpoint, fingerprint: Data, name: String, invitation: Data,
                                    key: DeviceSigningKey, sending: SendingFlag,
                                    saveRegistration: @Sendable (UUID) async throws -> Void) async throws -> HostConnection {
        try await connect(endpoint: endpoint, fingerprint: fingerprint) { connection, decoder, pending in
            let publicKey = try key.publicKeyDER()
            sending.set()
            try await send(.pair(name: name, invitation: invitation, publicKeyDER: publicKey), on: connection)
            let challenge = try await receiveAuthentication(on: connection, decoder: &decoder, pending: &pending)
            guard case let .pairingChallenge(deviceID, value) = challenge else { throw HostConnectionError.unexpectedMessage }
            try await saveRegistration(deviceID)
            try await sendProof(key: key, challenge: value, expectedID: deviceID, on: connection, decoder: &decoder, pending: &pending)
            return deviceID
        }
    }

    static func reconnect(endpoint: HostEndpoint, fingerprint: Data, deviceID: UUID, key: DeviceSigningKey,
                          sharingID: UUID) async throws -> HostConnection {
        try await connect(endpoint: endpoint, fingerprint: fingerprint) { connection, decoder, pending in
            try await send(.authenticate(deviceID: deviceID, sharingID: sharingID), on: connection)
            let challenge = try await receiveAuthentication(on: connection, decoder: &decoder, pending: &pending)
            guard case let .challenge(value) = challenge else { throw HostConnectionError.unexpectedMessage }
            try await sendProof(key: key, challenge: value, expectedID: deviceID, on: connection, decoder: &decoder, pending: &pending)
            return deviceID
        }
    }

    func start() {
        guard !readerStarted else { return }
        readerStarted = true
        Task { await readLoop() }
    }

    func canResume() async throws -> Bool {
        try await withOperation {
            guard mediaState == .idle, !resumeChecked else { throw HostConnectionError.unexpectedMessage }
            resumeChecked = true
            try await send(.resumeCheck)
            switch try await receive(timeout: .seconds(30)) {
            case .resumeAllowed: return true
            case .resumeDenied: return false
            default: throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func listDisplays() async throws -> [DisplayInfo] {
        try await withOperation {
            try requireIdle()
            try await send(.listDisplays)
            switch try await receiveCatalog() {
            case let .displays(values): return values
            default: throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func listWindows() async throws -> [WindowInfo] {
        try await withOperation {
            try requireIdle()
            return try await readWindows()
        }
    }

    func listApplications() async throws -> [ApplicationInfo] {
        try await withOperation {
            try requireIdle()
            var values: [ApplicationInfo] = []
            var ids = Set<UInt32>()
            var offset: UInt16 = 0
            repeat {
                try await send(.listApplications(offset))
                switch try await receiveCatalog() {
                case let .applications(next, page):
                    if page.contains(where: { !ids.insert($0.id).inserted }) { throw HostConnectionError.unexpectedMessage }
                    values.append(contentsOf: page)
                    if next != 0 && (page.count != 32 || next != values.count) { throw HostConnectionError.unexpectedMessage }
                    offset = next
                default:
                    throw HostConnectionError.unexpectedMessage
                }
            } while offset != 0
            return values
        }
    }

    func listLaunchableApplications() async throws -> [ApplicationInfo] {
        try await withOperation {
            try requireIdle()
            var values: [ApplicationInfo] = []
            var ids = Set<UInt32>()
            var offset: UInt16 = 0
            repeat {
                try await send(.listLaunchableApplications(offset))
                switch try await receiveCatalog() {
                case let .launchableApplications(next, page):
                    if page.contains(where: { !ids.insert($0.id).inserted }) { throw HostConnectionError.unexpectedMessage }
                    values.append(contentsOf: page)
                    if next != 0 && (page.count != 32 || next != values.count) { throw HostConnectionError.unexpectedMessage }
                    offset = next
                default:
                    throw HostConnectionError.unexpectedMessage
                }
            } while offset != 0
            return values
        }
    }

    func launchableApplicationIcon(_ id: UInt32) async throws -> Data {
        try await withOperation {
            try requireIdle()
            try await send(.launchableApplicationIcon(id))
            switch try await receive(timeout: .seconds(30)) {
            case let .launchableApplicationIconResult(resultID, data) where resultID == id: return data
            default: throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func launchApplication(_ id: UInt32) async throws -> Bool {
        try await withOperation {
            try requireIdle()
            try await send(.launchApplication(id))
            switch try await receive(timeout: .seconds(30)) {
            case let .launchApplicationResult(resultID, success) where resultID == id: return success
            default: throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func watchWindows() async throws {
        try await withOperation {
            try requireIdle()
            guard !watchingWindows, !watchStarting else { throw HostConnectionError.unexpectedMessage }
            watchStarting = true
            defer { finishWatchStart() }
            try await send(.watchWindows)
            switch try await receive(timeout: .seconds(30)) {
            case .windowsWatching:
                watchingWindows = true
            default:
                throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func stopWatchingWindows() async throws {
        if watchStarting {
            await withCheckedContinuation { continuation in
                if watchStarting {
                    watchStartWaiters.append(continuation)
                } else {
                    continuation.resume()
                }
            }
        }
        try await withOperation {
            guard watchingWindows else { return }
            failWatchWaiters(HostConnectionError.watchStopped)
            try await send(.stopWatchingWindows)
            while true {
                switch try await receive(timeout: .seconds(10)) {
                case .windowsWatchStopped:
                    watchingWindows = false
                    watchInbox.removeAll()
                    return
                case .applicationIconResult, .windowsChanged:
                    continue
                default:
                    throw HostConnectionError.unexpectedMessage
                }
            }
        }
    }

    func nextWatchEvent() async throws -> SignalMessage {
        guard watchingWindows else { throw HostConnectionError.watchStopped }
        try throwIfUnavailable()
        if !watchInbox.isEmpty { return watchInbox.removeFirst() }
        return try await withCheckedThrowingContinuation { continuation in
            if !watchingWindows {
                continuation.resume(throwing: HostConnectionError.watchStopped)
            } else if let readerError {
                continuation.resume(throwing: readerError)
            } else if closed {
                continuation.resume(throwing: HostConnectionError.closed)
            } else {
                watchWaiters.append(continuation)
            }
        }
    }

    func windowAction(_ id: UInt32, _ action: WindowAction) async throws -> Bool {
        try await stopWatchingWindows()
        return try await withOperation {
            try requireIdle()
            try await send(.windowAction(id, action))
            switch try await receive(timeout: .seconds(30)) {
            case let .windowActionResult(resultID, success) where resultID == id: return success
            default: throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func requestMedia(_ target: ShareTarget, control: Bool, windowSize: WindowSize? = nil) async throws {
        try await stopWatchingWindows()
        try await withOperation {
            try requireIdle()
            let message: SignalMessage
            switch target {
            case .desktop:
                message = control ? .startControl : .startMedia
            case let .display(info):
                message = control ? .startDisplayControl(info.id) : .startDisplay(info.id)
            case let .application(info):
                message = control ? .startApplicationControl(info.id) : .startApplication(info.id)
            case let .window(info):
                message = control ? .startWindowControl(info.id, size: windowSize) : .startWindow(info.id)
            }
            try await send(message)
            mediaState = .expectingOffer
        }
    }

    func receiveOffer() async throws -> String {
        guard mediaState == .expectingOffer || mediaState == .cancellingOffer else {
            throw HostConnectionError.unexpectedMessage
        }
        while true {
            let message = try await receiveMedia(timeout: .seconds(30))
            if let sdp = try mediaState.receiveOffer(message) { return sdp }
        }
    }

    func cancelPendingOffer() async throws {
        guard mediaState == .expectingOffer else { return }
        // 送信の完了を待つ間に受信側が応答を処理することがある。
        mediaState = .cancellingOffer
        try await send(.stopMedia)
    }

    func sendAnswer(_ sdp: String) async throws {
        try await withOperation {
            guard mediaState == .offerReceived else { throw HostConnectionError.unexpectedMessage }
            try await send(.answer(sdp))
            mediaState = .answerSent
        }
    }

    func nextSharingEvent(timeout: Duration? = nil) async throws -> SignalMessage {
        guard mediaState == .answerSent || mediaState == .stopping || mediaState == .refreshing else {
            throw HostConnectionError.unexpectedMessage
        }
        while true {
            let message = try await receive(timeout: timeout)
            switch message {
            case .windowTitle, .captureChanged:
                if mediaState == .answerSent { return message }
            case .targetUnavailable, .captureFailed:
                // Macは通知の後も共有中のままなので、共有の停止を送れる状態を保つ。停止を送った後なら停止の応答を待つ。
                switch mediaState {
                case .answerSent: return message
                case .stopping: continue
                default:
                    mediaState = .idle
                    return message
                }
            case .mediaStopped:
                guard mediaState == .stopping || mediaState == .refreshing else {
                    throw HostConnectionError.unexpectedMessage
                }
                mediaState = mediaState == .refreshing ? .expectingOffer : .idle
                return message
            default:
                throw HostConnectionError.unexpectedMessage
            }
        }
    }

    func requestMediaStop(refresh: Bool = false) async throws {
        try await withOperation {
            let request = try mediaState.stopRequest(refresh: refresh)
            try await send(request)
        }
    }

    func stopMedia(refresh: Bool = false) async throws {
        if mediaState == .idle { return }
        try await requestMediaStop(refresh: refresh)
        while true {
            switch try await nextSharingEvent(timeout: .seconds(20)) {
            case .mediaStopped, .targetUnavailable, .captureFailed:
                return
            default:
                continue
            }
        }
    }

    func abandonMedia() {
        mediaState = .idle
    }

    func close() {
        closed = true
        watchingWindows = false
        finishWatchStart()
        connection.cancel()
        fail(HostConnectionError.closed)
    }

    private func finishWatchStart() {
        watchStarting = false
        let waiters = watchStartWaiters
        watchStartWaiters.removeAll()
        for waiter in waiters { waiter.resume() }
    }

    private func withOperation<T>(_ body: () async throws -> T) async throws -> T {
        while operationBusy {
            await withCheckedContinuation { continuation in
                if operationBusy {
                    operationWaiters.append(continuation)
                } else {
                    continuation.resume()
                }
            }
        }
        operationBusy = true
        defer { finishOperation() }
        return try await body()
    }

    private func finishOperation() {
        operationBusy = false
        guard !operationWaiters.isEmpty else { return }
        operationWaiters.removeFirst().resume()
    }

    private func requireIdle() throws {
        guard !closed else { throw HostConnectionError.closed }
        guard mediaState == .idle else { throw HostConnectionError.unexpectedMessage }
    }

    private func readWindows() async throws -> [WindowInfo] {
        var values: [WindowInfo] = []
        var ids = Set<UInt32>()
        var offset: UInt16 = 0
        repeat {
            try await send(.listWindows(offset))
            switch try await receiveCatalog() {
            case let .windows(next, page):
                if page.contains(where: { !ids.insert($0.id).inserted }) { throw HostConnectionError.unexpectedMessage }
                values.append(contentsOf: page)
                if next != 0 && (page.count != 32 || next != values.count) { throw HostConnectionError.unexpectedMessage }
                offset = next
            default:
                throw HostConnectionError.unexpectedMessage
            }
        } while offset != 0
        return values
    }

    private func send(_ message: SignalMessage) async throws {
        try await Self.send(message, on: connection)
    }

    private func readLoop() async {
        while !closed {
            do {
                try await route(try await readFrame())
            } catch {
                fail(error)
                return
            }
        }
        fail(HostConnectionError.closed)
    }

    private func readFrame() async throws -> SignalMessage {
        while pending.isEmpty {
            if closed { throw HostConnectionError.closed }
            let chunk = try await Self.read(connection, maximum: decoder.bytesToNextFrame)
            pending.append(contentsOf: try decoder.append(chunk))
        }
        return try Self.decodeFrame(pending.removeFirst())
    }

    private func route(_ message: SignalMessage) async throws {
        if watchingWindows {
            if message == .windowPing {
                try await send(.windowPong)
                return
            }
            switch message {
            case .windowsChanged, .applicationIconResult:
                deliverWatch(message)
                return
            default:
                break
            }
        }
        deliver(message)
    }

    private func deliver(_ message: SignalMessage) {
        if let waiter = waiters.first {
            waiters.removeFirst()
            waiter.resume(returning: message)
        } else {
            inbox.append(message)
        }
    }

    private func deliverWatch(_ message: SignalMessage) {
        if let waiter = watchWaiters.first {
            watchWaiters.removeFirst()
            waiter.resume(returning: message)
        } else {
            watchInbox.append(message)
        }
    }

    private func receive(timeout: Duration? = nil) async throws -> SignalMessage {
        try throwIfUnavailable()
        if !inbox.isEmpty { return inbox.removeFirst() }
        guard let timeout else { return try await waitForMessage() }
        // 呼び出し元の取り消しで接続を閉じると以後の操作がすべて失敗するため、時間切れだけを独立したタスクで見る。
        let timer = Task { [weak self] in
            try? await Task.sleep(for: timeout)
            guard !Task.isCancelled else { return }
            await self?.close()
        }
        defer { timer.cancel() }
        return try await waitForMessage()
    }

    private func waitForMessage() async throws -> SignalMessage {
        try await withCheckedThrowingContinuation { continuation in
            if let readerError {
                continuation.resume(throwing: readerError)
            } else if closed {
                continuation.resume(throwing: HostConnectionError.closed)
            } else {
                waiters.append(continuation)
            }
        }
    }

    private func throwIfUnavailable() throws {
        if let readerError { throw readerError }
        if closed { throw HostConnectionError.closed }
    }

    private func fail(_ error: Error) {
        if readerError == nil { readerError = error }
        closed = true
        watchingWindows = false
        finishWatchStart()
        let pendingOperations = operationWaiters
        operationWaiters.removeAll()
        for waiter in pendingOperations { waiter.resume() }
        let current = waiters
        waiters.removeAll()
        for waiter in current { waiter.resume(throwing: error) }
        failWatchWaiters(error)
    }

    private func failWatchWaiters(_ error: Error) {
        let current = watchWaiters
        watchWaiters.removeAll()
        for waiter in current { waiter.resume(throwing: error) }
    }

    private func receiveCatalog() async throws -> SignalMessage {
        let message = try await receive(timeout: .seconds(30))
        if message == .catalogUnavailable { throw HostConnectionError.catalogUnavailable }
        return message
    }

    private func receiveMedia(timeout: Duration? = nil) async throws -> SignalMessage {
        try await receive(timeout: timeout)
    }

    private static func connect(endpoint: HostEndpoint, fingerprint: Data,
                                handshake: (NWConnection, inout SignalFrame.Decoder, inout [Data]) async throws -> UUID) async throws -> HostConnection {
        guard (1...253).contains(endpoint.address.utf8.count), endpoint.port != 0, fingerprint.count == 32 else {
            throw HostConnectionError.invalidEndpoint
        }
        let tls = NWProtocolTLS.Options()
        let certificate = CertificateCheck()
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv12)
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
            let matches = Self.certificateMatches(trust, fingerprint: fingerprint)
            if !matches { certificate.reject() }
            complete(matches)
        }, DispatchQueue(label: "me.mallows.komado.tls"))
        let tcp = NWProtocolTCP.Options()
        tcp.enableKeepalive = true
        let parameters = NWParameters(tls: tls, tcp: tcp)
        let connection = NWConnection(host: NWEndpoint.Host(endpoint.address),
                                      port: NWEndpoint.Port(rawValue: endpoint.port)!, using: parameters)
        let localNetwork = LocalNetworkFlag()
        do {
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                    let gate = ConnectGate(continuation)
                    connection.stateUpdateHandler = { state in
                        switch state {
                        case .ready:
                            connection.stateUpdateHandler = nil
                            gate.resume(.success(()))
                        case let .waiting(error):
                            // 許可の確認中は待機が続くため、拒否のままなら期限で知らせる。
                            if connection.currentPath?.unsatisfiedReason == .localNetworkDenied {
                                localNetwork.set()
                            } else {
                                connection.stateUpdateHandler = nil
                                gate.resume(.failure(error))
                            }
                        case let .failed(error):
                            connection.stateUpdateHandler = nil
                            gate.resume(.failure(error))
                        case .cancelled:
                            connection.stateUpdateHandler = nil
                            gate.resume(.failure(HostConnectionError.closed))
                        default:
                            break
                        }
                    }
                    connection.start(queue: DispatchQueue(label: "me.mallows.komado.signaling"))
                    DispatchQueue.global().asyncAfter(deadline: .now() + 10) {
                        if gate.resume(.failure(localNetwork.value ? HostConnectionError.localNetworkDenied : HostConnectionError.closed)) {
                            connection.cancel()
                        }
                    }
                }
            } onCancel: {
                connection.cancel()
            }
        } catch {
            connection.cancel()
            if Task.isCancelled { throw CancellationError() }
            throw certificate.rejected ? HostConnectionError.certificateRejected : error
        }
        let handshakeTimeout = Task {
            try await Task.sleep(for: .seconds(30))
            connection.cancel()
        }
        defer { handshakeTimeout.cancel() }
        do {
            let session = try await withTaskCancellationHandler {
                var decoder = SignalFrame.Decoder()
                var pending: [Data] = []
                let deviceID = try await handshake(connection, &decoder, &pending)
                return HostConnection(connection: connection, deviceID: deviceID, decoder: decoder, pending: pending)
            } onCancel: {
                connection.cancel()
            }
            if Task.isCancelled {
                connection.cancel()
                throw CancellationError()
            }
            await session.start()
            return session
        } catch {
            connection.cancel()
            if Task.isCancelled { throw CancellationError() }
            throw error
        }
    }

    private static func certificateMatches(_ trust: sec_trust_t, fingerprint: Data) -> Bool {
        let secTrust = sec_trust_copy_ref(trust).takeRetainedValue()
        guard let chain = SecTrustCopyCertificateChain(secTrust) as? [SecCertificate], chain.count == 1 else { return false }
        let certificate = chain[0]
        let data = SecCertificateCopyData(certificate) as Data
        let digest = Data(SHA256.hash(data: data))
        return digest == fingerprint && isSelfSigned(certificate)
    }

    private static func isSelfSigned(_ certificate: SecCertificate) -> Bool {
        guard let subject = SecCertificateCopyNormalizedSubjectSequence(certificate),
              let issuer = SecCertificateCopyNormalizedIssuerSequence(certificate) else { return false }
        return subject == issuer
    }

    private static func send(_ message: SignalMessage, on connection: NWConnection) async throws {
        let frame = try SignalFrame.encode(message.encode())
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(content: frame, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume() }
            })
        }
    }

    private static func receiveAuthentication(on connection: NWConnection, decoder: inout SignalFrame.Decoder,
                                              pending: inout [Data]) async throws -> SignalMessage {
        let message = try await receive(on: connection, decoder: &decoder, pending: &pending)
        if message == .rejected { throw HostConnectionError.authenticationRejected }
        return message
    }

    private static func sendProof(key: DeviceSigningKey, challenge: Data, expectedID: UUID, on connection: NWConnection,
                                  decoder: inout SignalFrame.Decoder, pending: inout [Data]) async throws {
        try await send(.proof(key.sign(challenge: challenge)), on: connection)
        switch try await receive(on: connection, decoder: &decoder, pending: &pending) {
        case let .accepted(deviceID) where deviceID == expectedID:
            return
        case .rejected:
            throw HostConnectionError.authenticationRejected
        default:
            throw HostConnectionError.unexpectedMessage
        }
    }

    private static func receive(on connection: NWConnection, decoder: inout SignalFrame.Decoder, pending: inout [Data]) async throws -> SignalMessage {
        while pending.isEmpty {
            let chunk = try await read(connection, maximum: decoder.bytesToNextFrame)
            pending.append(contentsOf: try decoder.append(chunk))
        }
        return try decodeFrame(pending.removeFirst())
    }

    private static func decodeFrame(_ frame: Data) throws -> SignalMessage {
        let message: SignalMessage
        do {
            message = try SignalMessage.decode(frame)
        } catch SignalMessage.MessageError.unsupported {
            throw HostConnectionError.protocolMismatch(macNeedsUpdate: false)
        }
        if case let .protocolUnsupported(version) = message {
            throw HostConnectionError.protocolMismatch(macNeedsUpdate: version <= SignalMessage.protocolVersion)
        }
        if case let .permissionRequired(permission) = message { throw HostConnectionError.permissionRequired(permission) }
        if message == .sessionInactive { throw HostConnectionError.sessionInactive }
        if case let .sessionEnded(reason) = message { throw HostConnectionError.sessionEnded(reason) }
        return message
    }

    private static func read(_ connection: NWConnection, maximum: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            connection.receive(minimumIncompleteLength: 1, maximumLength: max(1, maximum)) { data, _, complete, error in
                if let error { continuation.resume(throwing: error) }
                else if let data, !data.isEmpty { continuation.resume(returning: data) }
                else if complete { continuation.resume(throwing: HostConnectionError.closed) }
                else { continuation.resume(throwing: HostConnectionError.closed) }
            }
        }
    }
}

private final class CertificateCheck: @unchecked Sendable {
    private let lock = NSLock()
    private var failed = false
    var rejected: Bool {
        lock.lock()
        defer { lock.unlock() }
        return failed
    }
    func reject() {
        lock.lock()
        failed = true
        lock.unlock()
    }
}

private final class SendingFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var sent = false
    var value: Bool {
        lock.lock()
        defer { lock.unlock() }
        return sent
    }
    func set() {
        lock.lock()
        sent = true
        lock.unlock()
    }
}

private typealias LocalNetworkFlag = SendingFlag

private final class ConnectGate: @unchecked Sendable {
    private let lock = NSLock()
    private var resumed = false
    private var continuation: CheckedContinuation<Void, Error>?

    init(_ continuation: CheckedContinuation<Void, Error>) {
        self.continuation = continuation
    }

    @discardableResult
    func resume(_ result: Result<Void, Error>) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !resumed, let continuation else { return false }
        resumed = true
        self.continuation = nil
        continuation.resume(with: result)
        return true
    }
}

enum ShareTarget: Equatable, Sendable {
    case desktop
    case display(DisplayInfo)
    case application(ApplicationInfo)
    case window(WindowInfo)
}
