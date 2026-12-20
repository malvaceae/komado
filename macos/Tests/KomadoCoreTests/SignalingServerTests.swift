import AppKit
import CryptoKit
import Foundation
import Network
import Security
import XCTest
@testable import KomadoCore

private final class ServerTestBox: @unchecked Sendable {
    private let lock = NSLock()
    private var interface: NWInterface?
    private var pathObserved = false
    private var port: UInt16?
    private var endpoints: [SignalingServer.Endpoint] = []
    private var serviceFound = false
    @MainActor var sessionActive = true
    private var authenticationCount = 0
    private var lastAuthenticated: UUID?
    private var answer: String?
    private var mediaSession: UUID?
    private var mediaCount = 0
    private var requestedDisplay: UInt32?
    private var refreshedID: UInt32?
    private var requestedControl = false
    private var requestedResume = false
    private var launchRequest: (UUID, UInt32)?
    func setInterface(_ value: NWInterface?) -> Bool {
        lock.withLock {
            guard !pathObserved else { return false }
            pathObserved = true
            interface = value
            return true
        }
    }
    func getInterface() -> NWInterface? { lock.withLock { interface } }
    func setPort(_ value: UInt16) { lock.withLock { port = value } }
    func getPort() -> UInt16? { lock.withLock { port } }
    func setEndpoints(_ value: [SignalingServer.Endpoint]) { lock.withLock { endpoints = value } }
    func getEndpoints() -> [SignalingServer.Endpoint] { lock.withLock { endpoints } }
    func setServiceFound(_ value: Bool) { lock.withLock { serviceFound = value } }
    func hasService() -> Bool { lock.withLock { serviceFound } }
    func nextAuthentication() -> Int { lock.withLock { authenticationCount += 1; return authenticationCount } }
    func setLastAuthenticated(_ value: UUID) { lock.withLock { lastAuthenticated = value } }
    func getLastAuthenticated() -> UUID? { lock.withLock { lastAuthenticated } }
    func setAnswer(_ value: String) { lock.withLock { answer = value } }
    func getAnswer() -> String? { lock.withLock { answer } }
    func setMediaSession(_ value: UUID) { lock.withLock { mediaSession = value } }
    func getMediaSession() -> UUID? { lock.withLock { mediaSession } }
    func noteMedia(_ display: UInt32?, control: Bool) -> Int { lock.withLock { mediaCount += 1; requestedDisplay = display; requestedControl = control; return mediaCount } }
    func setRefreshedID(_ id: UInt32) { lock.withLock { refreshedID = id } }
    func getRefreshedID() -> UInt32? { lock.withLock { refreshedID } }
    func getRequestedDisplay() -> UInt32? { lock.withLock { requestedDisplay } }
    func getRequestedControl() -> Bool { lock.withLock { requestedControl } }
    func setRequestedResume(_ value: Bool) { lock.withLock { requestedResume = value } }
    func getRequestedResume() -> Bool { lock.withLock { requestedResume } }
    func setLaunchRequest(_ session: UUID, _ id: UInt32) { lock.withLock { launchRequest = (session, id) } }
    func getLaunchRequest() -> (UUID, UInt32)? { lock.withLock { launchRequest } }
}

private final class ServerTestPeer: @unchecked Sendable {
    enum PeerError: Error { case closed, badFrame, timedOut }
    let connection: NWConnection
    let queue = DispatchQueue(label: "me.mallows.komado.test.peer")
    private let lock = NSLock()
    private var started = false

    init(host: NWEndpoint.Host, port: NWEndpoint.Port, fingerprint: Data) {
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_verify_block(tls.securityProtocolOptions, { _, trust, complete in
            let ref = sec_trust_copy_ref(trust).takeRetainedValue()
            let chain = SecTrustCopyCertificateChain(ref) as? [SecCertificate]
            if let cert = chain?.first {
                complete(Data(SHA256.hash(data: SecCertificateCopyData(cert) as Data)) == fingerprint)
            } else { complete(false) }
        }, queue)
        connection = NWConnection(to: .hostPort(host: host, port: port), using: NWParameters(tls: tls, tcp: .init()))
    }

    func start() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.stateUpdateHandler = { [self] state in
                switch state {
                case .ready:
                    let first = lock.withLock { if started { return false }; started = true; return true }
                    if first { continuation.resume() }
                case let .failed(error):
                    let first = lock.withLock { if started { return false }; started = true; return true }
                    if first { continuation.resume(throwing: error) }
                case .cancelled:
                    let first = lock.withLock { if started { return false }; started = true; return true }
                    if first { continuation.resume(throwing: PeerError.closed) }
                default: break
                }
            }
            connection.start(queue: queue)
            Task {
                try? await Task.sleep(for: .seconds(10))
                let first = lock.withLock { if started { return false }; started = true; return true }
                if first { connection.cancel(); continuation.resume(throwing: PeerError.timedOut) }
            }
        }
    }

    func send(_ message: SignalMessage) async throws {
        let data = try SignalFrame.encode(message.encode())
        try await sendRaw(data)
    }

    func sendRaw(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    func receive() async throws -> SignalMessage {
        let header = try await read(4)
        let size = header.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        guard size > 0 && size <= SignalFrame.maximumPayload else { throw PeerError.badFrame }
        return try SignalMessage.decode(try await read(Int(size)))
    }

    private(set) var windowIconIDs: [UInt32] = []

    func receiveWatchMessage() async throws -> SignalMessage {
        while true {
            let message = try await receive()
            switch message {
            case .applicationIconResult(let id, _): windowIconIDs.append(id)
            case .windowPing: try await send(.windowPong)
            default: return message
            }
        }
    }

    func awaitWindowChange(matching: @Sendable ([WindowInfo]) -> Bool) async throws -> Bool {
        for _ in 0..<10 {
            guard try await receiveWatchMessage() == .windowsChanged else { return false }
            var offset: UInt16 = 0
            var windows: [WindowInfo] = []
            repeat {
                try await send(.listWindows(offset))
                var response = try await receiveWatchMessage()
                while response == .windowsChanged { response = try await receiveWatchMessage() }
                guard case let .windows(next, values) = response else { return false }
                windows.append(contentsOf: values)
                offset = next
            } while offset != 0
            if matching(windows) { return true }
        }
        return false
    }

    private func read(_ count: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Data, Error>) in
            connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
                if let error { continuation.resume(throwing: error) }
                else if let data, data.count == count { continuation.resume(returning: data) }
                else { continuation.resume(throwing: PeerError.closed) }
            }
        }
    }
}

final class SignalingServerTests: XCTestCase {
    func testSuccessfulAuthenticationDoesNotUseConnectionAttemptLimit() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let invitation = try await pairing.issueInvitation()
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: pairing, authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                switch event {
                case let .listenersChanged(_, endpoints, _): box.setEndpoints(endpoints)
                case let .authenticated(id, _, _): box.setLastAuthenticated(id)
                default: break
                }
            }
        try await server.start()
        do {
            try await waitForEndpoints(box, count: 1)
            let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
            let key = P256.Signing.PrivateKey()
            func authenticate(_ request: SignalMessage, inactive: Bool = false) async throws -> UUID {
                let peer = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                defer { peer.connection.cancel() }
                try await peer.start()
                try await peer.send(request)
                let challenge: Data
                switch (request, try await peer.receive()) {
                case let (.pair, .pairingChallenge(_, data)), let (.authenticate, .challenge(data)): challenge = data
                default: throw ServerTestPeer.PeerError.badFrame
                }
                let signed = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
                try await peer.send(.proof(signed))
                guard case let .accepted(deviceID) = try await peer.receive() else { throw ServerTestPeer.PeerError.badFrame }
                if inactive {
                    await MainActor.run { box.sessionActive = false }
                    try await peer.send(.listWindows(0))
                    let response = try await peer.receive()
                    XCTAssertEqual(response, .sessionInactive)
                    return deviceID
                }
                try await peer.send(.resumeCheck)
                let response = try await peer.receive()
                XCTAssertEqual(response, .resumeDenied)
                let active = try XCTUnwrap(box.getLastAuthenticated())
                await server.disconnect(sessionID: active)
                return deviceID
            }
            let device = try await authenticate(.pair(name: "Android", invitation: invitation, publicKeyDER: key.publicKey.derRepresentation))
            for _ in 0..<11 {
                let reconnected = try await authenticate(.authenticate(deviceID: device, sharingID: UUID()))
                XCTAssertEqual(reconnected, device)
            }
            _ = try await authenticate(.authenticate(deviceID: device, sharingID: UUID()), inactive: true)
        } catch {
            await server.stop()
            throw error
        }
        await server.stop()
    }

    func testIdleUnauthenticatedConnectionsDoNotBlockPairing() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let invitation = try await pairing.issueInvitation()
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: pairing, authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                if case let .listenersChanged(_, endpoints, _) = event { box.setEndpoints(endpoints) }
            }
        try await server.start()
        do {
            try await waitForEndpoints(box, count: 1)
            let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
            let idle = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            defer { idle.connection.cancel() }
            try await idle.start()
            let key = P256.Signing.PrivateKey()
            for value in UInt8(1)...2 {
                let wrong = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                defer { wrong.connection.cancel() }
                try await wrong.start()
                try await wrong.send(.pair(name: "Other", invitation: Data(repeating: value, count: 32),
                                           publicKeyDER: key.publicKey.derRepresentation))
                let response = try await wrong.receive()
                XCTAssertEqual(response, .rejected)
            }
            // 同じ接続元の認証前の接続は2件までなので、待機中の1件と並べて登録できる。
            let device = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            defer { device.connection.cancel() }
            try await device.start()
            try await device.send(.pair(name: "Android", invitation: invitation, publicKeyDER: key.publicKey.derRepresentation))
            guard case let .pairingChallenge(_, challenge) = try await device.receive() else { throw ServerTestPeer.PeerError.badFrame }
            let signed = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
            try await device.send(.proof(signed))
            guard case .accepted = try await device.receive() else { throw ServerTestPeer.PeerError.badFrame }
            do {
                _ = try await idle.receive()
                XCTFail("The idle connection stayed open after another device authenticated")
            } catch {}
        } catch {
            await server.stop()
            throw error
        }
        await server.stop()
    }

    func testOtherProtocolVersionReceivesUpdateNotice() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: PairingCoordinator(registry: registry, now: { .zero }),
            authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                if case let .listenersChanged(_, endpoints, _) = event { box.setEndpoints(endpoints) }
            }
        try await server.start()
        do {
            try await waitForEndpoints(box, count: 1)
            let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
            for payload in [#"["2","hello",{"client":2}]"#, #"["1","future.message"]"#] {
                let peer = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                defer { peer.connection.cancel() }
                try await peer.start()
                try await peer.sendRaw(try SignalFrame.encode(Data(payload.utf8)))
                let reply = try await peer.receive()
                XCTAssertEqual(reply, .protocolUnsupported(SignalMessage.protocolVersion))
                do {
                    _ = try await peer.receive()
                    XCTFail("The connection stayed open after the update notice")
                } catch {}
            }
        } catch {
            await server.stop()
            throw error
        }
        await server.stop()
    }

    func testThirdUnauthenticatedConnectionFromTheSameSourceIsRefused() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: PairingCoordinator(registry: registry, now: { .zero }),
            authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                if case let .listenersChanged(_, endpoints, _) = event { box.setEndpoints(endpoints) }
            }
        try await server.start()
        do {
            try await waitForEndpoints(box, count: 1)
            let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
            var peers: [ServerTestPeer] = []
            defer { for peer in peers { peer.connection.cancel() } }
            for _ in 0..<2 {
                let peer = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                peers.append(peer)
                try await peer.start()
            }
            let third = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            peers.append(third)
            do {
                try await third.start()
                try await third.send(.listWindows(0))
                _ = try await third.receive()
                XCTFail("A third unauthenticated connection from the same source was accepted")
            } catch {}
            peers[0].connection.cancel()
            try await Task.sleep(for: .milliseconds(300))
            let replacement = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            peers.append(replacement)
            try await replacement.start()
        } catch {
            await server.stop()
            throw error
        }
        await server.stop()
    }

    func testLaunchRejectsCandidatesNotSentToThePeer() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) { pathReady.fulfill() }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let invitation = try await pairing.issueInvitation()
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let listening = expectation(description: "listening")
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: pairing, authentication: auth,
            sessionActive: { box.sessionActive }) { event in
                switch event {
                case let .listenersChanged(_, endpoints, _):
                    if let port = endpoints.first?.port, box.getPort() == nil { box.setPort(port); listening.fulfill() }
                case let .authenticated(id, _, _): box.setLastAuthenticated(id)
                case let .applicationLaunchRequested(session, _, id, _): box.setLaunchRequest(session, id)
                default: break
                }
            }
        try await server.start()
        await fulfillment(of: [listening], timeout: 10)
        let peer = ServerTestPeer(host: address, port: try XCTUnwrap(box.getPort()).asPort(), fingerprint: identity.fingerprintSHA256)
        let key = P256.Signing.PrivateKey()
        try await peer.start()
        try await peer.send(.pair(name: "Android", invitation: invitation, publicKeyDER: key.publicKey.derRepresentation))
        guard case let .pairingChallenge(_, challenge) = try await peer.receive() else { return XCTFail("Expected challenge") }
        let signature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
        try await peer.send(.proof(signature))
        guard case .accepted = try await peer.receive() else { return XCTFail("Expected acceptance") }
        for _ in 0..<100 {
            if box.getLastAuthenticated() != nil { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        let session = try XCTUnwrap(box.getLastAuthenticated())
        try await peer.send(.listLaunchableApplications(0))
        guard case let .launchableApplications(_, firstPage) = try await peer.receive() else { return XCTFail("Expected application page") }
        let absent = UInt32(Int32.max)
        XCTAssertFalse(firstPage.contains { $0.id == absent })
        try await peer.send(.launchApplication(absent))
        for _ in 0..<100 {
            if !(await server.isActive(sessionID: session)) { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        let active = await server.isActive(sessionID: session)
        XCTAssertFalse(active)
        XCTAssertNil(box.getLaunchRequest())
        peer.connection.cancel()
        await server.stop()
    }
    func testRemovingOneListenerKeepsOtherAvailable() async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        let interface = try XCTUnwrap(box.getInterface())
        let addresses = try ListenerAccess.addresses(on: interface)
        guard let ipv4 = addresses.first(where: { if case .ipv4 = $0 { return true }; return false }),
              let ipv6 = addresses.first(where: { if case .ipv6 = $0 { return true }; return false }) else {
            throw XCTSkip("Requires IPv4 and IPv6")
        }
        let registry = try makePairingStore()
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let initial = ListenerBinding(scope: .localLink, interface: interface, address: ipv6)
        let discoveryName = "Komado-" + identity.fingerprintSHA256.prefix(20).map { String(format: "%02x", $0) }.joined()
        let parameters = NWParameters.tcp
        parameters.requiredInterface = interface
        let browser = NWBrowser(for: .bonjour(type: "_komado._tcp", domain: "local."), using: parameters)
        browser.browseResultsChangedHandler = { results, _ in
            box.setServiceFound(results.contains {
                if case let .service(name, _, _, _) = $0.endpoint { return name == discoveryName }
                return false
            })
        }
        browser.start(queue: DispatchQueue.global())
        defer { browser.cancel() }
        let server = try SignalingServer.create(identity: identity,
            bindings: [initial], port: .any,
            pairing: PairingCoordinator(registry: registry, now: { .zero }),
            authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                if case let .listenersChanged(_, endpoints, _) = event { box.setEndpoints(endpoints) }
            }
        try await server.start()
        try await waitForEndpoints(box, count: 1)
        let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
        try await waitForService(box, found: true)
        // 製品と同じく、IPv4とIPv6は1つの公開ポートを共有する。
        let first = ListenerBinding(scope: .localLink, interface: interface, address: ipv4, port: port)
        let second = ListenerBinding(scope: .localLink, interface: interface, address: ipv6, port: port)
        await server.updateListeners([first, second])
        try await waitForEndpoints(box, count: 2)
        XCTAssertEqual(Set(box.getEndpoints().map(\.port)), [port.rawValue])
        try await waitForService(box, found: true)
        let peer = ServerTestPeer(host: ipv4, port: port, fingerprint: identity.fingerprintSHA256)
        try await peer.start()
        await server.updateListeners([first])
        try await waitForEndpoints(box, count: 1)
        XCTAssertEqual(box.getEndpoints().first?.address, "\(ipv4)")
        try await waitForService(box, found: true)
        try await peer.send(.startMedia)
        let response = try await peer.receive()
        XCTAssertEqual(response, .rejected)
        peer.connection.cancel()
        await server.updateListeners([])
        try await waitForEndpoints(box, count: 0)
        try await waitForService(box, found: false)
        await server.updateListeners([first, second])
        try await waitForEndpoints(box, count: 2)
        XCTAssertEqual(Set(box.getEndpoints().map(\.port)), [port.rawValue])
        try await waitForService(box, found: true)
        let restored = ServerTestPeer(host: ipv4, port: port, fingerprint: identity.fingerprintSHA256)
        try await restored.start()
        try await restored.send(.startMedia)
        let restoredResponse = try await restored.receive()
        XCTAssertEqual(restoredResponse, .rejected)
        restored.connection.cancel()
        await server.stop()
    }

    func testUnauthenticatedPeersThatStopSendingAreClosedAfterTheDeadline() async throws {
        try await withLocalServer { address, port, identity, _ in
            let silent = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            let partial = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            defer { silent.connection.cancel(); partial.connection.cancel() }
            try await silent.start()
            try await partial.start()
            try await partial.sendRaw(Data([0, 0, 0, 40]) + Data(#"["1","#.utf8))
            let started = ContinuousClock.now
            let limit = Task {
                try? await Task.sleep(for: .seconds(20))
                silent.connection.cancel()
                partial.connection.cancel()
            }
            defer { limit.cancel() }
            for peer in [silent, partial] {
                do {
                    _ = try await peer.receive()
                    XCTFail("An unauthenticated peer received a message without completing a request")
                } catch {}
            }
            let elapsed = started.duration(to: .now)
            XCTAssertGreaterThan(elapsed, .seconds(8))
            XCTAssertLessThan(elapsed, .seconds(14))
        }
    }

    func testInvalidFrameLengthsCloseTheConnection() async throws {
        try await withLocalServer { address, port, identity, _ in
            let oversized = UInt32(SignalFrame.maximumPayload + 1)
            let headers = [Data([0, 0, 0, 0]), withUnsafeBytes(of: oversized.bigEndian) { Data($0) }]
            for header in headers {
                let peer = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                defer { peer.connection.cancel() }
                try await peer.start()
                let started = ContinuousClock.now
                try await peer.sendRaw(header + Data(repeating: 0x20, count: 16))
                do {
                    _ = try await peer.receive()
                    XCTFail("The connection stayed open after an invalid frame length")
                } catch {}
                XCTAssertLessThan(started.duration(to: .now), .seconds(5))
            }
        }
    }

    func testTLS12PeersMustUseAEADCipherSuites() async throws {
        let openssl = URL(fileURLWithPath: "/usr/bin/openssl")
        guard FileManager.default.isExecutableFile(atPath: openssl.path) else { throw XCTSkip("openssl is unavailable") }
        try await withLocalServer { address, port, _, _ in
            // Network.frameworkのクライアントは提示する暗号スイートを絞れないため、opensslで1つだけ提示する。
            func handshake(_ cipher: String) throws -> Bool {
                let process = Process()
                process.executableURL = openssl
                process.arguments = ["s_client", "-connect", "\(address):\(port.rawValue)", "-tls1_2", "-cipher", cipher]
                process.standardInput = FileHandle.nullDevice
                let output = Pipe()
                process.standardOutput = output
                process.standardError = output
                try process.run()
                let deadline = Date().addingTimeInterval(10)
                while process.isRunning && Date() < deadline { Thread.sleep(forTimeInterval: 0.1) }
                if process.isRunning { process.terminate() }
                let text = String(decoding: output.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
                return text.contains("Cipher is \(cipher)") || text.contains("Cipher    : \(cipher)")
            }
            XCTAssertFalse(try handshake("ECDHE-ECDSA-AES128-SHA256"))
            XCTAssertFalse(try handshake("ECDHE-ECDSA-AES256-SHA"))
            XCTAssertTrue(try handshake("ECDHE-ECDSA-AES128-GCM-SHA256"))
        }
    }

    func testRepeatedFailedAttemptsFromOneSourceAreRefused() async throws {
        try await withLocalServer { address, port, identity, _ in
            let key = P256.Signing.PrivateKey()
            for value in UInt8(1)...10 {
                let peer = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
                defer { peer.connection.cancel() }
                try await peer.start()
                try await peer.send(.pair(name: "Other", invitation: Data(repeating: value, count: 32),
                                          publicKeyDER: key.publicKey.derRepresentation))
                let response = try await peer.receive()
                XCTAssertEqual(response, .rejected)
                do {
                    _ = try await peer.receive()
                    XCTFail("The connection stayed open after the rejection")
                } catch {}
            }
            let refused = ServerTestPeer(host: address, port: port, fingerprint: identity.fingerprintSHA256)
            defer { refused.connection.cancel() }
            do {
                try await refused.start()
                try await refused.send(.pair(name: "Other", invitation: Data(repeating: 11, count: 32),
                                             publicKeyDER: key.publicKey.derRepresentation))
                _ = try await refused.receive()
                XCTFail("A connection was accepted after the attempt limit")
            } catch {}
        }
    }

    private func withLocalServer(
        _ body: (NWEndpoint.Host, NWEndpoint.Port, HostTLSIdentity, PairingCoordinator) async throws -> Void
    ) async throws {
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: pairing, authentication: DeviceAuthenticationCoordinator(registry: registry, now: { .zero }),
            sessionActive: { box.sessionActive }) { event in
                if case let .listenersChanged(_, endpoints, _) = event { box.setEndpoints(endpoints) }
            }
        try await server.start()
        do {
            try await waitForEndpoints(box, count: 1)
            let port = try XCTUnwrap(box.getEndpoints().first?.port).asPort()
            try await body(address, port, identity, pairing)
        } catch {
            await server.stop()
            throw error
        }
        await server.stop()
    }

    private func waitForEndpoints(_ box: ServerTestBox, count: Int) async throws {
        let deadline = ContinuousClock.now.advanced(by: .seconds(10))
        while box.getEndpoints().count != count && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(50))
        }
        XCTAssertEqual(box.getEndpoints().count, count)
    }

    private func waitForService(_ box: ServerTestBox, found: Bool) async throws {
        let deadline = ContinuousClock.now.advanced(by: .seconds(10))
        while box.hasService() != found && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTAssertEqual(box.hasService(), found)
    }

    @MainActor private func checkWindowChanges(_ first: ServerTestPeer) async throws {
        try await first.send(.watchWindows)
        let watchStarted = try await first.receive()
        XCTAssertEqual(watchStarted, .windowsWatching)
        let testTitle = "komado-window-watch-\(UUID().uuidString)"
        let app = NSApplication.shared
        let previousPolicy = app.activationPolicy()
        app.setActivationPolicy(.accessory)
        defer { app.setActivationPolicy(previousPolicy) }
        var testWindow: NSWindow? = NSWindow(contentRect: NSRect(x: 100, y: 100, width: 320, height: 240),
                                             styleMask: [.titled, .closable], backing: .buffered, defer: false)
        testWindow?.isReleasedWhenClosed = false
        testWindow?.title = testTitle
        testWindow?.orderBack(nil)
        defer { testWindow?.close() }
        let testWindowID = CGWindowID(try XCTUnwrap(testWindow?.windowNumber))
        let watchTimeout = Task {
            try? await Task.sleep(for: .seconds(20))
            if !Task.isCancelled { first.connection.cancel() }
        }
        defer { watchTimeout.cancel() }
        let created = try await first.awaitWindowChange { $0.contains { $0.id == testWindowID && $0.title == testTitle } }
        XCTAssertTrue(created)
        testWindow?.title = "\(testTitle)-updated"
        let renamed = try await first.awaitWindowChange { $0.contains { $0.id == testWindowID && $0.title == "\(testTitle)-updated" } }
        XCTAssertTrue(renamed)
        var frame = try XCTUnwrap(testWindow?.frame)
        frame.size.width += 80
        testWindow?.setFrame(frame, display: true)
        let resized = try await first.awaitWindowChange { $0.contains { $0.id == testWindowID && $0.width >= 400 } }
        XCTAssertTrue(resized)
        testWindow?.close()
        testWindow = nil
        let removedWindow = try await first.awaitWindowChange { !$0.contains { $0.id == testWindowID } }
        XCTAssertTrue(removedWindow)
        try await first.send(.stopWatchingWindows)
        var watchResponse = try await first.receiveWatchMessage()
        while watchResponse == .windowsChanged { watchResponse = try await first.receiveWatchMessage() }
        XCTAssertEqual(watchResponse, .windowsWatchStopped)
        XCTAssertEqual(first.windowIconIDs.filter { $0 == UInt32(ProcessInfo.processInfo.processIdentifier) }.count, 1)
        watchTimeout.cancel()
        var closingWindow: NSWindow? = NSWindow(contentRect: NSRect(x: 120, y: 120, width: 300, height: 200),
                                     styleMask: [.titled], backing: .buffered, defer: false)
        closingWindow?.isReleasedWhenClosed = false
        closingWindow?.title = testTitle
        closingWindow?.orderBack(nil)
        defer { closingWindow?.close() }
        let closingID = CGWindowID(try XCTUnwrap(closingWindow?.windowNumber))
        var offset: UInt16 = 0
        var listed = false
        repeat {
            try await first.send(.listWindows(offset))
            guard case let .windows(next, values) = try await first.receive() else { return XCTFail("Expected window list") }
            listed = listed || values.contains { $0.id == closingID }
            offset = next
        } while offset != 0
        XCTAssertTrue(listed)
        closingWindow?.close()
        closingWindow = nil
        for _ in 0..<30 {
            if try await !WindowCatalog.all().contains(where: { $0.info.id == closingID }) { break }
            try await Task.sleep(for: .milliseconds(100))
        }
        try await first.send(.startWindow(closingID))
        let missing = try await first.receive()
        XCTAssertEqual(missing, .targetUnavailable)
        try await first.send(.windowAction(closingID, .close))
        let failedAction = try await first.receive()
        XCTAssertEqual(failedAction, .windowActionResult(closingID, false))
        try await first.send(.listWindows(0))
        guard case .windows = try await first.receive() else { return XCTFail("Expected a refreshed window list") }
    }

    @MainActor func testLocalServerPairsAndAuthenticatesAgain() async throws {
        guard CGDisplayIsActive(CGMainDisplayID()) != 0 else { throw XCTSkip("Display selection requires an active display") }
        let box = ServerTestBox(), pathReady = expectation(description: "network path")
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { path in
            if box.setInterface(path.availableInterfaces.first { $0.type == .wifi || $0.type == .wiredEthernet }) {
                pathReady.fulfill()
            }
        }
        monitor.start(queue: DispatchQueue.global())
        defer { monitor.cancel() }
        await fulfillment(of: [pathReady], timeout: 10)
        guard let interface = box.getInterface(),
              let address = try ListenerAccess.addresses(on: interface).first(where: { if case .ipv4 = $0 { return true }; return false }) else {
            throw XCTSkip("No active local IPv4 interface")
        }
        let registry = try makePairingStore()
        let pairing = PairingCoordinator(registry: registry, now: { .zero })
        let auth = DeviceAuthenticationCoordinator(registry: registry, now: { .zero })
        let invitation = try await pairing.issueInvitation()
        let identity = try XCTUnwrap(registry.open(createIfMissing: false))
        let fingerprint = identity.fingerprintSHA256
        let listening = expectation(description: "listening")
        let authenticated = expectation(description: "two authenticated connections")
        authenticated.expectedFulfillmentCount = 2
        let firstAuthenticated = expectation(description: "first connection authenticated")
        let mediaRequested = expectation(description: "media requested")
        let mediaStopRequested = expectation(description: "media stop requested")
        let switchMediaRequested = expectation(description: "next media requested")
        let selectedMediaRequested = expectation(description: "selected display requested")
        let controlRequested = expectation(description: "control requested")
        let answerReceived = expectation(description: "SDP answer")
        let windowAnswer = XCTestExpectation(description: "Controlled window answer")
        let refreshedWindow = XCTestExpectation(description: "Same window without a new resize")
        let disconnected = expectation(description: "ten disconnections")
        disconnected.expectedFulfillmentCount = 10
        let server = try SignalingServer.create(identity: identity,
            bindings: [ListenerBinding(scope: .localLink, interface: interface, address: address)],
            port: .any, pairing: pairing, authentication: auth,
            sessionActive: { box.sessionActive }) { event in
                switch event {
                case let .listenersChanged(_, endpoints, _):
                    if let port = endpoints.first?.port, box.getPort() == nil { box.setPort(port); listening.fulfill() }
                case let .authenticated(id, _, _):
                    box.setLastAuthenticated(id)
                    let count = box.nextAuthentication()
                    if count == 1 { firstAuthenticated.fulfill() }
                    if count <= 2 { authenticated.fulfill() }
                case let .mediaRequested(id, _, target, resuming):
                    box.setMediaSession(id)
                    box.setRequestedResume(resuming)
                    let display: UInt32?
                    switch target {
                    case let .display(id), let .displayControl(id): display = id
                    default: display = nil
                    }
                    if case let .windowControl(selection, nil) = target {
                        box.setRefreshedID(selection.info.id)
                        refreshedWindow.fulfill()
                    } else if target == .mainDisplayControl {
                        controlRequested.fulfill()
                    } else {
                        switch box.noteMedia(display, control: target.isControl) {
                        case 1: mediaRequested.fulfill()
                        case 2: switchMediaRequested.fulfill()
                        default: selectedMediaRequested.fulfill()
                        }
                    }
                case .mediaStopRequested: mediaStopRequested.fulfill()
                case let .applicationLaunchRequested(session, _, id, _): box.setLaunchRequest(session, id)
                case let .answer(_, _, sdp):
                    if box.getAnswer() != nil { windowAnswer.fulfill() }
                    else { box.setAnswer(sdp); answerReceived.fulfill() }
                case .disconnected: disconnected.fulfill()
                default: break
                }
            }
        try await server.start()
        await fulfillment(of: [listening], timeout: 10)
        let port = try XCTUnwrap(box.getPort()).asPort()
        do {
            try await server.sendOffer("v=0\r\n", sessionID: UUID())
            XCTFail("Offer must not be sent without an authenticated connection")
        } catch { }
        let key = P256.Signing.PrivateKey()
        let first = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await first.start()
        try await first.send(.pair(name: "Android", invitation: invitation, publicKeyDER: key.publicKey.derRepresentation))
        guard case let .pairingChallenge(_, challenge) = try await first.receive() else { return XCTFail("Expected challenge") }
        let signature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + challenge).derRepresentation
        try await first.send(.proof(signature))
        guard case let .accepted(deviceID) = try await first.receive() else { return XCTFail("Expected acceptance") }
        await fulfillment(of: [firstAuthenticated], timeout: 10)
        var applicationOffset: UInt16 = 0
        var applicationIDs = Set<UInt32>()
        repeat {
            try await first.send(.listApplications(applicationOffset))
            guard case let .applications(next, values) = try await first.receive() else { return XCTFail("Expected application page") }
            for application in values { XCTAssertTrue(applicationIDs.insert(application.id).inserted) }
            if next != 0 {
                XCTAssertEqual(values.count, 32)
                XCTAssertEqual(Int(next), applicationIDs.count)
            }
            applicationOffset = next
        } while applicationOffset != 0
        if let applicationID = applicationIDs.first {
            try await first.send(.applicationIcon(applicationID))
            guard case let .applicationIconResult(id, icon) = try await first.receive() else { return XCTFail("Expected application icon") }
            XCTAssertEqual(id, applicationID)
            XCTAssertLessThanOrEqual(icon.count, 8192)
        }
        var launchOffset: UInt16 = 0
        var launchIDs = Set<UInt32>()
        repeat {
            try await first.send(.listLaunchableApplications(launchOffset))
            guard case let .launchableApplications(next, values) = try await first.receive() else { return XCTFail("Expected launchable application page") }
            for application in values { XCTAssertTrue(launchIDs.insert(application.id).inserted) }
            if next != 0 { XCTAssertEqual(Int(next), launchIDs.count) }
            launchOffset = next
        } while launchOffset != 0
        if let launchID = launchIDs.first {
            try await first.send(.launchableApplicationIcon(launchID))
            guard case let .launchableApplicationIconResult(id, icon) = try await first.receive() else { return XCTFail("Expected launchable application icon") }
            XCTAssertEqual(id, launchID)
            XCTAssertLessThanOrEqual(icon.count, 8192)
            try await first.send(.launchApplication(launchID))
            for _ in 0..<100 {
                if box.getLaunchRequest() != nil { break }
                try await Task.sleep(for: .milliseconds(100))
            }
            let request = try XCTUnwrap(box.getLaunchRequest())
            XCTAssertEqual(request.1, launchID)
            try await server.sendLaunchApplicationResult(id: launchID, success: false, sessionID: request.0)
            let launchResult = try await first.receive()
            XCTAssertEqual(launchResult, .launchApplicationResult(launchID, false))
        }
        applicationOffset = 0
        applicationIDs.removeAll()
        repeat {
            try await first.send(.listApplications(applicationOffset))
            guard case let .applications(next, values) = try await first.receive() else { return XCTFail("Expected refreshed application page") }
            for application in values { XCTAssertTrue(applicationIDs.insert(application.id).inserted) }
            if next != 0 { XCTAssertEqual(Int(next), applicationIDs.count) }
            applicationOffset = next
        } while applicationOffset != 0
        try await first.send(.listDisplays)
        guard case let .displays(displays) = try await first.receive(), let display = displays.first else {
            return XCTFail("Expected a nonempty display list")
        }
        var offset: UInt16 = 0
        var windowIDs = Set<UInt32>()
        repeat {
            try await first.send(.listWindows(offset))
            guard case let .windows(next, values) = try await first.receive() else { return XCTFail("Expected window page") }
            for window in values { XCTAssertTrue(windowIDs.insert(window.id).inserted) }
            if next != 0 {
                XCTAssertEqual(values.count, 32)
                XCTAssertEqual(Int(next), windowIDs.count)
            }
            offset = next
        } while offset != 0
        if ProcessInfo.processInfo.environment["KOMADO_GUI_TESTS"] == "1" {
            try await checkWindowChanges(first)
        }
        let localCandidate = "a=candidate:1 1 udp 1 \(address) 54321 typ host\r\n"
        let otherCandidate = "a=candidate:2 1 udp 1 192.0.2.5 54322 typ host\r\n"
        let offer = "v=0\r\ns=offer\r\nc=IN IP4 192.0.2.5\r\n" + localCandidate + otherCandidate
        let answer = "v=0\r\ns=answer\r\n"
        do {
            try await server.sendOffer(offer, sessionID: try XCTUnwrap(box.getLastAuthenticated()))
            XCTFail("Offer must wait for an explicit media request")
        } catch { }
        try await first.send(.startMedia)
        await fulfillment(of: [mediaRequested], timeout: 10)
        let staleConnection = UUID()
        let currentConnection = try XCTUnwrap(box.getMediaSession())
        let currentIsActive = await server.isActive(sessionID: currentConnection)
        let staleIsActive = await server.isActive(sessionID: staleConnection)
        XCTAssertTrue(currentIsActive)
        XCTAssertFalse(staleIsActive)
        await server.disconnect(sessionID: staleConnection)
        do {
            try await server.sendOffer(offer, sessionID: staleConnection)
            XCTFail("An old connection must not affect the active session")
        } catch { }
        do {
            try await server.sendOffer("invalid SDP", sessionID: currentConnection)
            XCTFail("Invalid SDP must be rejected")
        } catch { }
        try await server.sendOffer(offer, sessionID: currentConnection)
        let receivedOffer = try await first.receive()
        XCTAssertEqual(receivedOffer, .offer(offer))
        try await first.send(.answer(answer))
        await fulfillment(of: [answerReceived], timeout: 10)
        XCTAssertEqual(box.getAnswer(), answer)
        do {
            try await server.sendOffer(offer, sessionID: currentConnection)
            XCTFail("A second offer must not be accepted")
        } catch { }
        try await server.sendCaptureNotice(.captureChanged, sessionID: currentConnection)
        let resize = try await first.receive()
        XCTAssertEqual(resize, .captureChanged)
        for _ in 0..<2 {
            try await first.send(.listDisplays)
            guard case let .displays(current) = try await first.receive() else { return XCTFail("Expected displays while streaming") }
            XCTAssertTrue(current.contains { $0.id == display.id })
        }
        try await server.sendCaptureNotice(.targetUnavailable, sessionID: currentConnection)
        let unavailable = try await first.receive()
        XCTAssertEqual(unavailable, .targetUnavailable)
        try await server.sendCaptureNotice(.captureFailed, sessionID: currentConnection)
        let captureFailure = try await first.receive()
        XCTAssertEqual(captureFailure, .captureFailed)
        try await first.send(.stopMedia)
        await fulfillment(of: [mediaStopRequested], timeout: 10)
        try await server.sendMediaStopped(sessionID: currentConnection)
        let stoppedResponse = try await first.receive()
        XCTAssertEqual(stoppedResponse, .mediaStopped)
        try await first.send(.listApplications(0))
        guard case .applications = try await first.receive() else { return XCTFail("Expected a fresh application list") }
        try await first.send(.listDisplays)
        guard case .displays = try await first.receive() else { return XCTFail("Expected a fresh display list") }
        try await first.send(.listWindows(0))
        guard case let .windows(_, windows) = try await first.receive() else { return XCTFail("Expected a fresh window list") }
        if let window = windows.first {
            try await first.send(.startWindowControl(window.id, size: WindowSize(width: 640, height: 480)))
        } else {
            try await first.send(.startMedia)
        }
        await fulfillment(of: [switchMediaRequested], timeout: 10)
        try await server.sendOffer(offer, sessionID: currentConnection)
        let nextOffer = try await first.receive()
        XCTAssertEqual(nextOffer, .offer(offer))
        if let window = windows.first {
            try await first.send(.answer(answer))
            await fulfillment(of: [windowAnswer], timeout: 10)
            try await server.sendCaptureNotice(.captureChanged, sessionID: currentConnection)
            let changed = try await first.receive()
            XCTAssertEqual(changed, .captureChanged)
            try await first.send(.refreshWindow)
            await fulfillment(of: [refreshedWindow], timeout: 10)
            XCTAssertEqual(box.getRefreshedID(), window.id)
            try await server.sendOffer(offer, sessionID: currentConnection)
            let stopped = try await first.receive()
            let refreshed = try await first.receive()
            XCTAssertEqual(stopped, .mediaStopped)
            XCTAssertEqual(refreshed, .offer(offer))
        }
        first.connection.cancel()
        await server.disconnect(sessionID: currentConnection)
        let second = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await second.start()
        try await second.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(secondChallenge) = try await second.receive() else { return XCTFail("Expected challenge") }
        let secondSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + secondChallenge).derRepresentation
        try await second.send(.proof(secondSignature))
        let accepted = try await second.receive()
        XCTAssertEqual(accepted, .accepted(deviceID: deviceID))
        await fulfillment(of: [authenticated], timeout: 10)
        await server.setResumeDeviceID(deviceID)
        try await second.send(.resumeCheck)
        let allowed = try await second.receive()
        XCTAssertEqual(allowed, .resumeAllowed)
        try await second.send(.listDisplays)
        guard case let .displays(secondDisplays) = try await second.receive(),
              secondDisplays.contains(where: { $0.id == display.id }) else { return XCTFail("Expected display") }
        try await second.send(.startDisplayControl(display.id))
        await fulfillment(of: [selectedMediaRequested], timeout: 10)
        XCTAssertEqual(box.getRequestedDisplay(), display.id)
        XCTAssertTrue(box.getRequestedControl())
        XCTAssertTrue(box.getRequestedResume())
        await server.setResumeDeviceID(nil)
        let secondID = try XCTUnwrap(box.getLastAuthenticated())
        second.connection.cancel()
        await server.disconnect(sessionID: secondID)
        let deniedPeer = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await deniedPeer.start()
        try await deniedPeer.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(deniedChallenge) = try await deniedPeer.receive() else { return XCTFail("Expected challenge") }
        let deniedSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + deniedChallenge).derRepresentation
        try await deniedPeer.send(.proof(deniedSignature))
        let deniedAccepted = try await deniedPeer.receive()
        XCTAssertEqual(deniedAccepted, .accepted(deviceID: deviceID))
        await server.setResumeDeviceID(deviceID)
        try await deniedPeer.send(.resumeCheck)
        let allowedBeforeRevocation = try await deniedPeer.receive()
        XCTAssertEqual(allowedBeforeRevocation, .resumeAllowed)
        await server.setResumeDeviceID(nil)
        try await deniedPeer.send(.startControl)
        do {
            _ = try await deniedPeer.receive()
            XCTFail("A revoked resume must not start media")
        } catch { }
        deniedPeer.connection.cancel()
        let deniedID = try XCTUnwrap(box.getLastAuthenticated())
        await server.disconnect(sessionID: deniedID)
        let unlisted = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await unlisted.start()
        try await unlisted.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(thirdChallenge) = try await unlisted.receive() else { return XCTFail("Expected challenge") }
        let thirdSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + thirdChallenge).derRepresentation
        try await unlisted.send(.proof(thirdSignature))
        let unlistedAccepted = try await unlisted.receive()
        XCTAssertEqual(unlistedAccepted, .accepted(deviceID: deviceID))
        let thirdDeadline = Date().addingTimeInterval(5)
        while box.getLastAuthenticated() == deniedID && Date() < thirdDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let unlistedID = try XCTUnwrap(box.getLastAuthenticated())
        XCTAssertNotEqual(unlistedID, deniedID)
        try await unlisted.send(.startDisplay(display.id))
        let closeDeadline = Date().addingTimeInterval(5)
        while await server.isActive(sessionID: unlistedID) && Date() < closeDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let stillActive = await server.isActive(sessionID: unlistedID)
        XCTAssertFalse(stillActive, "A display cannot be selected before listing")
        unlisted.connection.cancel()
        let unknown = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await unknown.start()
        try await unknown.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(fourthChallenge) = try await unknown.receive() else { return XCTFail("Expected challenge") }
        let fourthSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + fourthChallenge).derRepresentation
        try await unknown.send(.proof(fourthSignature))
        let unknownAccepted = try await unknown.receive()
        XCTAssertEqual(unknownAccepted, .accepted(deviceID: deviceID))
        let fourthDeadline = Date().addingTimeInterval(5)
        while box.getLastAuthenticated() == unlistedID && Date() < fourthDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let unknownID = try XCTUnwrap(box.getLastAuthenticated())
        XCTAssertNotEqual(unknownID, unlistedID)
        try await unknown.send(.listDisplays)
        guard case let .displays(currentDisplays) = try await unknown.receive() else { return XCTFail("Expected display list") }
        let absent = try XCTUnwrap((UInt32(1)...65).first { candidate in !currentDisplays.contains { $0.id == candidate } })
        try await unknown.send(.startDisplayControl(absent))
        let unknownCloseDeadline = Date().addingTimeInterval(5)
        while await server.isActive(sessionID: unknownID) && Date() < unknownCloseDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let unknownStillActive = await server.isActive(sessionID: unknownID)
        XCTAssertFalse(unknownStillActive, "A display not present in the list must be rejected")
        unknown.connection.cancel()
        let unknownWindow = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await unknownWindow.start()
        try await unknownWindow.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(windowChallenge) = try await unknownWindow.receive() else { return XCTFail("Expected challenge") }
        let windowSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + windowChallenge).derRepresentation
        try await unknownWindow.send(.proof(windowSignature))
        let windowAccepted = try await unknownWindow.receive()
        XCTAssertEqual(windowAccepted, .accepted(deviceID: deviceID))
        let windowAuthDeadline = Date().addingTimeInterval(5)
        while box.getLastAuthenticated() == unknownID && Date() < windowAuthDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let unknownWindowID = try XCTUnwrap(box.getLastAuthenticated())
        XCTAssertNotEqual(unknownWindowID, unknownID)
        try await unknownWindow.send(.listWindows(0))
        guard case let .windows(_, firstPage) = try await unknownWindow.receive() else { return XCTFail("Expected window page") }
        let absentWindow = try XCTUnwrap((UInt32(1)...33).first { candidate in !firstPage.contains { $0.id == candidate } })
        try await unknownWindow.send(.windowAction(absentWindow, .close))
        let windowCloseDeadline = Date().addingTimeInterval(5)
        while await server.isActive(sessionID: unknownWindowID) && Date() < windowCloseDeadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let unknownWindowStillActive = await server.isActive(sessionID: unknownWindowID)
        XCTAssertFalse(unknownWindowStillActive, "An action for a window not delivered to the peer must be rejected")
        unknownWindow.connection.cancel()
        await server.disconnect(sessionID: unknownWindowID)
        let control = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await control.start()
        try await control.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        guard case let .challenge(controlChallenge) = try await control.receive() else { return XCTFail("Expected challenge") }
        let controlSignature = try key.signature(for: Data("komado.device-auth.v1\0".utf8) + controlChallenge).derRepresentation
        try await control.send(.proof(controlSignature))
        let controlAccepted = try await control.receive()
        XCTAssertEqual(controlAccepted, .accepted(deviceID: deviceID))
        try await control.send(.startControl)
        await fulfillment(of: [controlRequested], timeout: 10)
        control.connection.cancel()
        await server.disconnect(sessionID: try XCTUnwrap(box.getMediaSession()))
        let removed = try await server.removeDevice(id: deviceID)
        XCTAssertTrue(removed)
        let third = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await third.start()
        try await third.send(.authenticate(deviceID: deviceID, sharingID: UUID()))
        let rejected = try await third.receive()
        XCTAssertEqual(rejected, .rejected)
        third.connection.cancel()
        let fourth = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await fourth.start()
        try await fourth.sendRaw(Data([0, 0, 0, 0]))
        do {
            _ = try await fourth.receive()
            XCTFail("Invalid frame must close the connection")
        } catch { }
        fourth.connection.cancel()
        let unauthenticated = ServerTestPeer(host: address, port: port, fingerprint: fingerprint)
        try await unauthenticated.start()
        try await unauthenticated.send(.startControl)
        let unauthenticatedResponse = try await unauthenticated.receive()
        XCTAssertEqual(unauthenticatedResponse, .rejected)
        unauthenticated.connection.cancel()
        await fulfillment(of: [disconnected], timeout: 10)
        XCTAssertEqual(registry.devices.count, 0)
        await server.stop()
    }
}

private extension UInt16 {
    func asPort() -> NWEndpoint.Port { NWEndpoint.Port(rawValue: self)! }
}
