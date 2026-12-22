import Foundation
import KomadoProtocol
import Network
import Security
import dnssd

public struct ListenerBinding: Sendable {
    public let scope: ListenerAccess.Scope
    public let interface: NWInterface
    public let address: NWEndpoint.Host
    public let port: NWEndpoint.Port?

    public init(scope: ListenerAccess.Scope, interface: NWInterface, address: NWEndpoint.Host, port: NWEndpoint.Port? = nil) {
        self.scope = scope
        self.interface = interface
        self.address = address
        self.port = port
    }
}

public actor SignalingServer {
    // 複数のリスナーから共有するSecIdentityは作成後に変更されない。
    private struct Identity: @unchecked Sendable { let value: SecIdentity }
    public enum ServerError: Error, Equatable { case invalidBindings, alreadyStarted, removalBusy, noConnection }
    public struct Endpoint: Sendable {
        public let interfaceName: String
        public let address: String
        public let port: UInt16
    }
    public enum Event: Sendable {
        case listenersChanged(revision: UInt64, endpoints: [Endpoint], failed: Bool)
        case authenticated(UUID, PairedDevice, sharingID: UUID?)
        case resumeAllowed(UUID)
        case mediaRequested(UUID, PairedDevice, MediaTarget, resuming: Bool)
        case mediaStopRequested(UUID, PairedDevice)
        case windowActionRequested(UUID, PairedDevice, WindowSelection, WindowAction)
        case applicationLaunchRequested(UUID, PairedDevice, UInt32, URL)
        case answer(UUID, PairedDevice, String)
        case disconnected(UUID)
        case stopped
    }

    private struct Slot: Sendable {
        let key: String
        let interfaceName: String
        let discoveryInterface: UInt32?
        let address: String
        let port: UInt16
        let listener: NWListener
        var ready = false
    }

    private final class Advertisement {
        let port: UInt16
        private let service: DNSServiceRef

        init?(name: String, interface: UInt32, port: UInt16) {
            var reference: DNSServiceRef?
            guard DNSServiceRegister(&reference, 0, `interface`, name, "_komado._tcp", "local.", nil,
                                     port.bigEndian, 0, nil, nil, nil) == kDNSServiceErr_NoError,
                  let reference else { return nil }
            self.port = port
            self.service = reference
        }

        deinit { DNSServiceRefDeallocate(service) }
    }

    private var listeners: [UUID: Slot]
    private var advertisements: [UInt32: Advertisement] = [:]
    private let identity: Identity
    private let discoveryName: String
    private let port: NWEndpoint.Port
    private var listenerRevision: UInt64 = 0
    private let pairing: PairingCoordinator
    private let authentication: DeviceAuthenticationCoordinator
    private let sessionActive: @MainActor @Sendable () -> Bool
    private let onEvent: @Sendable (Event) -> Void
    private let queue = DispatchQueue(label: "me.mallows.komado.signaling")
    private let clock = ContinuousClock()
    private let startedAt: ContinuousClock.Instant
    private var limiter = ConnectionRateLimit()
    private struct Entry {
        let session: SignalingSession
        let source: String
        var deviceID: UUID?
    }
    // 認証前の接続を複数受け付け、第三者の接続が残っていても登録済みの端末が認証できるようにする。
    private static let pendingCapacity = 8
    private static let pendingPerSource = 2
    private var sessions: [UUID: Entry] = [:]
    private var authenticatedID: UUID?
    private var resumeDeviceID: UUID?
    private var started = false
    private var stopped = false
    private var removing = false

    public nonisolated static func create(identity: HostTLSIdentity, bindings: [ListenerBinding], port: NWEndpoint.Port,
                                         pairing: PairingCoordinator, authentication: DeviceAuthenticationCoordinator,
                                         resumeDeviceID: UUID? = nil,
                                         sessionActive: @escaping @MainActor @Sendable () -> Bool,
                                         onEvent: @escaping @Sendable (Event) -> Void) throws -> SignalingServer {
        guard !bindings.isEmpty,
              Set(bindings.map { "\($0.interface.index)|\($0.address)" }).count == bindings.count else {
            throw ServerError.invalidBindings
        }
        let listeners = try Dictionary(uniqueKeysWithValues: bindings.map { (UUID(), try makeSlot(identity: identity.identity, binding: $0, port: port)) })
        let discoveryName = "Komado-" + identity.fingerprintSHA256.prefix(20).map { String(format: "%02x", $0) }.joined()
        return SignalingServer(identity: Identity(value: identity.identity), discoveryName: discoveryName,
                               port: port, listeners: listeners, pairing: pairing, authentication: authentication,
                               resumeDeviceID: resumeDeviceID, sessionActive: sessionActive, onEvent: onEvent)
    }

    private nonisolated static func makeSlot(identity: SecIdentity, binding: ListenerBinding, port: NWEndpoint.Port) throws -> Slot {
        let parameters = try ListenerAccess.parameters(identity: identity, scope: binding.scope,
                                                        interface: binding.interface, address: binding.address, port: binding.port ?? port)
        let listener = try NWListener(using: parameters)
        listener.newConnectionLimit = NWListener.InfiniteConnectionLimit
        let displayedAddress: String
        if case let .ipv6(address) = binding.address, let unscoped = IPv6Address(address.rawValue) {
            displayedAddress = "\(unscoped)"
        } else { displayedAddress = "\(binding.address)" }
        let discoveryInterface = binding.scope == .localLink && binding.interface.type != .loopback
            ? UInt32(exactly: binding.interface.index) : nil
        return Slot(key: "\(binding.interface.index)|\(binding.address)", interfaceName: binding.interface.name,
                    discoveryInterface: discoveryInterface, address: displayedAddress,
                    port: (binding.port ?? port).rawValue, listener: listener)
    }

    private init(identity: Identity, discoveryName: String, port: NWEndpoint.Port, listeners: [UUID: Slot],
                 pairing: PairingCoordinator, authentication: DeviceAuthenticationCoordinator,
                 resumeDeviceID: UUID?, sessionActive: @escaping @MainActor @Sendable () -> Bool,
                 onEvent: @escaping @Sendable (Event) -> Void) {
        self.identity = identity
        self.discoveryName = discoveryName
        self.port = port
        self.listeners = listeners
        self.pairing = pairing
        self.authentication = authentication
        self.resumeDeviceID = resumeDeviceID
        self.sessionActive = sessionActive
        self.onEvent = onEvent
        self.startedAt = clock.now
    }

    public func start() throws {
        guard !started && !stopped else { throw ServerError.alreadyStarted }
        started = true
        for (id, slot) in listeners { startListener(id: id, slot: slot) }
    }

    public func stop(notifying notice: SignalMessage? = nil) async {
        guard !stopped else { return }
        stopped = true
        advertisements.removeAll()
        for slot in listeners.values { slot.listener.cancel() }
        listeners.removeAll()
        let current = sessions.values.map(\.session)
        sessions.removeAll()
        authenticatedID = nil
        await withTaskGroup(of: Void.self) { group in
            for session in current { group.addTask { await session.close(notifying: notice) } }
        }
        onEvent(.stopped)
    }

    public func disconnect(sessionID: UUID, notifying notice: SignalMessage? = nil) async {
        guard let current = sessions[sessionID] else { return }
        await current.session.close(notifying: notice)
    }

    public func isActive(sessionID: UUID) -> Bool {
        !stopped && sessions[sessionID] != nil
    }

    public func setResumeDeviceID(_ id: UUID?) { resumeDeviceID = id }

    public func updateListeners(_ bindings: [ListenerBinding]) {
        guard started && !stopped else { return }
        let keys = Set(bindings.map { "\($0.interface.index)|\($0.address)" })
        for (id, slot) in listeners where !keys.contains(slot.key) {
            slot.listener.cancel()
            listeners.removeValue(forKey: id)
        }
        let existing = Set(listeners.values.map(\.key))
        var failed = false
        for binding in bindings where !existing.contains("\(binding.interface.index)|\(binding.address)") {
            guard let slot = try? Self.makeSlot(identity: identity.value, binding: binding, port: port) else { failed = true; continue }
            let id = UUID()
            slot.listener.newConnectionLimit = connectionLimit
            listeners[id] = slot
            startListener(id: id, slot: slot)
        }
        publishListeners(failed: failed && listeners.isEmpty)
    }

    public func sendOffer(_ sdp: String, sessionID: UUID) async throws {
        guard let current = sessions[sessionID], !stopped, authenticatedID == sessionID else { throw ServerError.noConnection }
        try await current.session.sendOffer(sdp)
    }

    public func sendCaptureNotice(_ message: SignalMessage, sessionID: UUID) async throws {
        guard let current = sessions[sessionID], !stopped, authenticatedID == sessionID else { throw ServerError.noConnection }
        try await current.session.sendCaptureNotice(message)
    }

    public func sendMediaStopped(sessionID: UUID) async throws {
        guard let current = sessions[sessionID], !stopped, authenticatedID == sessionID else { throw ServerError.noConnection }
        try await current.session.sendMediaStopped()
    }

    public func sendWindowActionResult(id: UInt32, success: Bool, sessionID: UUID) async throws {
        guard let current = sessions[sessionID], !stopped, authenticatedID == sessionID else { throw ServerError.noConnection }
        try await current.session.sendWindowActionResult(id: id, success: success)
    }

    public func sendLaunchApplicationResult(id: UInt32, success: Bool, sessionID: UUID) async throws {
        guard let current = sessions[sessionID], !stopped, authenticatedID == sessionID else { throw ServerError.noConnection }
        try await current.session.sendLaunchApplicationResult(id: id, success: success)
    }

    @discardableResult
    public func removeDevice(id: UUID) async throws -> Bool {
        guard !removing else { throw ServerError.removalBusy }
        removing = true
        updateAcceptance()
        defer {
            removing = false
            updateAcceptance()
        }
        // 認証途中の接続は削除する端末として認証され得るため、すべて閉じる。
        for (sessionID, entry) in sessions where entry.deviceID == nil || entry.deviceID == id {
            sessionClosed(id: sessionID)
            await entry.session.close()
        }
        return try await authentication.removeDevice(id: id)
    }

    private var connectionLimit: Int {
        started && !stopped && !removing && authenticatedID == nil ? NWListener.InfiniteConnectionLimit : 0
    }

    private func updateAcceptance() {
        let limit = connectionLimit
        for slot in listeners.values { slot.listener.newConnectionLimit = limit }
    }

    private func startListener(id: UUID, slot: Slot) {
        slot.listener.stateUpdateHandler = { [weak self] _ in
            Task { await self?.listenerState(id: id) }
        }
        slot.listener.newConnectionHandler = { [weak self] connection in
            Task { await self?.accept(connection, listenerID: id) }
        }
        slot.listener.start(queue: queue)
    }

    private func listenerState(id: UUID) {
        guard !stopped, let slot = listeners[id] else { return }
        switch slot.listener.state {
        case .ready:
            Diagnostics.signaling.notice("待ち受けを開始: \(slot.interfaceName, privacy: .public)")
            listeners[id]?.ready = true
            publishListeners()
        case let .failed(error):
            Diagnostics.signaling.error("待ち受けが失敗: \(slot.interfaceName, privacy: .public) \(Diagnostics.describe(error), privacy: .public)")
            slot.listener.cancel()
            listeners.removeValue(forKey: id)
            publishListeners(failed: listeners.isEmpty)
        case let .waiting(error):
            Diagnostics.signaling.notice("待ち受けが待機中: \(slot.interfaceName, privacy: .public) \(Diagnostics.describe(error), privacy: .public)")
            if slot.ready {
                listeners[id]?.ready = false
                publishListeners()
            }
        default: break
        }
    }

    private func publishListeners(failed: Bool = false) {
        updateDiscovery()
        listenerRevision += 1
        let endpoints = listeners.values.filter(\.ready).map {
            Endpoint(interfaceName: $0.interfaceName, address: $0.address, port: $0.listener.port?.rawValue ?? $0.port)
        }.sorted { ($0.interfaceName, $0.address, $0.port) < ($1.interfaceName, $1.address, $1.port) }
        onEvent(.listenersChanged(revision: listenerRevision, endpoints: endpoints, failed: failed))
    }

    private func updateDiscovery() {
        var ports: [UInt32: Set<UInt16>] = [:]
        for slot in listeners.values where slot.ready {
            guard let index = slot.discoveryInterface, let port = slot.listener.port?.rawValue else { continue }
            ports[index, default: []].insert(port)
        }
        advertisements = advertisements.filter { ports[$0.key]?.contains($0.value.port) == true }
        for (index, available) in ports where advertisements[index] == nil {
            guard let port = available.min() else { continue }
            advertisements[index] = Advertisement(name: discoveryName, interface: index, port: port)
        }
    }

    private func accept(_ connection: NWConnection, listenerID: UUID) async {
        guard started && !stopped && listeners[listenerID] != nil && !removing && authenticatedID == nil,
              sessions.count < Self.pendingCapacity else {
            Diagnostics.signaling.notice("接続を拒否: 受付不可")
            connection.cancel()
            return
        }
        let source = ConnectionRateLimit.source(of: connection.endpoint)
        guard sessions.values.filter({ $0.source == source }).count < Self.pendingPerSource,
              limiter.admit(source, at: startedAt.duration(to: clock.now)) else {
            Diagnostics.signaling.notice("接続を拒否: 試行制限")
            connection.cancel()
            return
        }
        let id = UUID()
        let handshake = ServerHandshake(sessionID: id, source: source, pairing: pairing, authentication: authentication)
        let session = SignalingSession(connection: connection, handshake: handshake, queue: queue,
                                       sessionActive: sessionActive,
                                       claimAuthentication: { [weak self] in await self?.claimAuthentication(id: id) ?? false },
                                       onAuthenticated: { [weak self] device, sharingID in
                                           await self?.authenticated(id: id, device: device, sharingID: sharingID)
                                       },
                                       onMediaRequested: { [weak self] device, target, resuming in await self?.mediaRequested(id: id, device: device, target: target, resuming: resuming) },
                                       canResume: { [weak self] device in await self?.canResume(id: id, device: device) ?? false },
                                       onMediaStopRequested: { [weak self] device in await self?.mediaStopRequested(id: id, device: device) },
                                       onWindowAction: { [weak self] device, window, action in
                                           await self?.windowActionRequested(id: id, device: device, window: window, action: action)
                                       },
                                       onLaunchApplication: { [weak self] device, applicationID, url in
                                           await self?.applicationLaunchRequested(id: id, device: device, applicationID: applicationID, url: url)
                                       },
                                       onAnswer: { [weak self] device, sdp in await self?.answer(id: id, device: device, sdp: sdp) },
                                       onClosed: { [weak self] in await self?.sessionClosed(id: id) })
        sessions[id] = Entry(session: session, source: source)
        await session.start()
    }

    private func claimAuthentication(id: UUID) async -> Bool {
        guard !stopped, !removing, sessions[id] != nil, authenticatedID == nil else { return false }
        authenticatedID = id
        updateAcceptance()
        let others = sessions.filter { $0.key != id }
        for (sessionID, entry) in others {
            sessionClosed(id: sessionID)
            await entry.session.close()
        }
        return authenticatedID == id
    }

    private func authenticated(id: UUID, device: PairedDevice, sharingID: UUID?) {
        guard !stopped, authenticatedID == id, let entry = sessions[id], entry.deviceID == nil else { return }
        limiter.confirmAuthentication(entry.source)
        sessions[id]?.deviceID = device.id
        onEvent(.authenticated(id, device, sharingID: sharingID))
    }

    private func answer(id: UUID, device: PairedDevice, sdp: String) {
        guard !stopped, authenticatedID == id else { return }
        onEvent(.answer(id, device, sdp))
    }

    private func mediaRequested(id: UUID, device: PairedDevice, target: MediaTarget, resuming: Bool) {
        guard !stopped, authenticatedID == id else { return }
        onEvent(.mediaRequested(id, device, target, resuming: resuming))
    }

    private func canResume(id: UUID, device: PairedDevice) -> Bool {
        guard !stopped, authenticatedID == id, resumeDeviceID == device.id else { return false }
        onEvent(.resumeAllowed(id))
        return true
    }

    private func mediaStopRequested(id: UUID, device: PairedDevice) {
        guard !stopped, authenticatedID == id else { return }
        onEvent(.mediaStopRequested(id, device))
    }

    private func windowActionRequested(id: UUID, device: PairedDevice, window: WindowSelection, action: WindowAction) {
        guard !stopped, authenticatedID == id else { return }
        onEvent(.windowActionRequested(id, device, window, action))
    }

    private func applicationLaunchRequested(id: UUID, device: PairedDevice, applicationID: UInt32, url: URL) {
        guard !stopped, authenticatedID == id else { return }
        onEvent(.applicationLaunchRequested(id, device, applicationID, url))
    }

    private func sessionClosed(id: UUID) {
        guard sessions.removeValue(forKey: id) != nil else { return }
        if authenticatedID == id { authenticatedID = nil }
        guard !stopped else { return }
        onEvent(.disconnected(id))
        updateAcceptance()
    }
}
