import AppKit
@preconcurrency import ApplicationServices
import CoreGraphics
import KomadoCore
import Network
import ScreenCaptureKit
import SwiftUI

struct PairingEndpoint: Hashable, Identifiable {
    let interfaceName: String
    let address: String
    let port: UInt16
    var id: String { "\(interfaceName)|\(address)|\(port)" }
    var displayName: String {
        let host = address.contains(":") ? "[\(address)]" : address
        return "\(interfaceName): \(host):\(port)"
    }
}

enum HostError: String {
    case screenPermission = "画面収録の許可が必要です。システム設定で許可してから接続し直してください。"
    case accessibilityPermission = "Macを操作するには、システム設定でアクセシビリティを許可してください。"
    case pairingReset = "登録をリセットできませんでした。キーチェーンが使用できることを確認して、もう一度お試しください。"
    case invitation = "登録用のQRコードを作成できませんでした。"
    case deviceRemoval = "端末を削除できませんでした。"
    case sessionInactive = "共有するには、Komadoを起動したユーザーに戻り、必要ならMacのロックを解除してください。"
    case capture = "画面転送を開始または継続できませんでした。接続と画面収録の許可を確認してください。"
    case displaySleep = "Macのディスプレイがスリープしたため、共有を終了しました。"
}

@MainActor
final class HostModel: ObservableObject {
    struct SharingPreferences: Codable, Equatable {
        var audio = false
        var clipboard = false
        var clipboardAutomatic = false
    }

    @Published private(set) var fingerprint: String?
    @Published private(set) var devices: [PairedDevice] = []
    @Published private(set) var sharingPreferences: [UUID: SharingPreferences] {
        didSet {
            let stored = Dictionary(uniqueKeysWithValues: sharingPreferences.map { ($0.key.uuidString, $0.value) })
            settings.set(try? JSONEncoder().encode(stored), forKey: Self.sharingPreferencesKey)
        }
    }
    @Published private(set) var lastConnections: [UUID: Date] {
        didSet {
            settings.set(Dictionary(uniqueKeysWithValues: lastConnections.map { ($0.key.uuidString, $0.value) }),
                         forKey: Self.lastConnectionsKey)
        }
    }
    @Published private(set) var hasInvalidDevices = false
    enum ListenerState: Equatable {
        case stopped, starting, waitingForNetwork, keychainUnavailable, identityInvalid, failed, ready([PairingEndpoint])
        case accessRequired

        var needsUserAction: Bool {
            self == .accessRequired || self == .keychainUnavailable || self == .identityInvalid
        }

        var diagnosticName: String {
            switch self {
            case .stopped: "stopped"
            case .starting: "starting"
            case .waitingForNetwork: "waitingForNetwork"
            case .keychainUnavailable: "keychainUnavailable"
            case .identityInvalid: "identityInvalid"
            case .failed: "failed"
            case let .ready(endpoints): "ready(\(endpoints.count))"
            case .accessRequired: "accessRequired"
            }
        }

        mutating func update(endpoints: [PairingEndpoint], failed: Bool) {
            guard self != .waitingForNetwork, self != .stopped, !needsUserAction else { return }
            if !endpoints.isEmpty { self = .ready(endpoints) }
            else { self = failed ? .failed : .starting }
        }
    }

    @Published private(set) var listenerState: ListenerState = .stopped {
        didSet {
            if oldValue.diagnosticName != listenerState.diagnosticName {
                Diagnostics.host.notice("待ち受けの状態: \(self.listenerState.diagnosticName, privacy: .public)")
            }
            updateWaitingSleepActivity()
        }
    }
    @Published private(set) var restoreListening: Bool
    @Published private(set) var busy = false
    var running: Bool { server != nil }
    var waitingForNetwork: Bool { listenerState == .waitingForNetwork }
    var pairingEndpoints: [PairingEndpoint] {
        if case let .ready(endpoints) = listenerState { return endpoints }
        return []
    }
    var ready: Bool { !pairingEndpoints.isEmpty }
    var canRetryListening: Bool {
        restoreListening && listenerState == .failed
    }
    @Published private(set) var connectedDevice: PairedDevice? {
        didSet {
            if (oldValue == nil) != (connectedDevice == nil) {
                Diagnostics.host.notice("端末の接続: \(self.connectedDevice != nil, privacy: .public)")
            }
        }
    }
    @Published private(set) var sharingScreen = false
    @Published private(set) var sharingWindow = false
    @Published private(set) var sharingApplication = false
    @Published private(set) var controllingScreen = false
    @Published private(set) var sharingDisplayName: String?
    @Published private(set) var networkReady = false
    @Published private(set) var invitation: String?
    @Published private(set) var invitationExpiresAt: Date?
    @Published private(set) var pairingSession: UUID?
    @Published private(set) var error: HostError? {
        didSet {
            if let error, error != oldValue { Diagnostics.host.error("エラーを表示: \(String(describing: error), privacy: .public)") }
        }
    }
    @Published private(set) var screenPermission = CGPreflightScreenCaptureAccess()
    @Published private(set) var accessibilityPermission: Bool
    @Published var allowClipboardSharing = false {
        didSet {
            if !allowClipboardSharing { allowClipboardAutomatic = false; clipboardTransfer.reset() }
        }
    }
    @Published var allowClipboardAutomatic = false {
        didSet { if !allowClipboardAutomatic { clipboardTransfer.stopAutomatic() } }
    }
    @Published private(set) var audioSharingFailed = false
    @Published var allowAudioSharing = false {
        didSet {
            if allowAudioSharing != oldValue { audioSettingRevision &+= 1 }
            if allowAudioSharing { audioSharingFailed = false }
            else { mediaSession?.audioCapture.setEnabled(false) }
            updateAudioCapture()
        }
    }
    @Published var captureResolution: CaptureResolution {
        didSet { settings.set(captureResolution.rawValue, forKey: Self.captureResolutionKey) }
    }
    @Published var captureFrameRate: CaptureFrameRate {
        didSet { settings.set(captureFrameRate.rawValue, forKey: Self.captureFrameRateKey) }
    }
    @Published var keepAwakeWhileListening: Bool {
        didSet {
            settings.set(keepAwakeWhileListening, forKey: Self.keepAwakeKey)
            updateWaitingSleepActivity()
        }
    }

    private let settings: UserDefaults
    private var resumeDeviceID: UUID?
    private var sharingID: UUID?
    private struct PausedSharing {
        let deviceID: UUID
        let id: UUID
        let clipboard: Bool
        let automatic: Bool
        let audio: AudioSource?
    }
    private var pausedSharing: PausedSharing?
    private let accessibilityStatus: () -> Bool
    private let accessibilityPrompt: () -> Void
    private let consoleStatus: () -> Bool
    private let registry: PairingStore
    private let pairing: PairingCoordinator
    private let authentication: DeviceAuthenticationCoordinator
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "me.mallows.komado.path")
    private var interfaces: [NWInterface] = []
    @Published private var server: SignalingServer?
    private var generation = UUID()
    private var invitationGeneration = UUID()
    private var invitationExpiry: Task<Void, Never>?
    private var invitationCleanup: Task<Void, Never>?
    private var listenerRevision: UInt64 = 0
    private var mediaID = UUID()
    private var mediaPreparationID: UUID?
    private var connectedSession: UUID? {
        didSet {
            guard oldValue != connectedSession else { return }
            windowElements.removeAll()
            selectedAppWindow = nil
            observeScreenChanges()
        }
    }
    private var windowElements: [CGWindowID: AXUIElement] = [:]
    private var mediaConnection: UUID?
    private var mediaTarget: MediaTarget?
    private var windowResize: WindowResize?
    @Published private var pendingRestores: [CGWindowID: WindowResize] = [:]
    var hasPendingRestores: Bool { !pendingRestores.isEmpty }

    func retryWindowRestoration() {
        guard sessionActive, accessibilityStatus() else { return }
        for (id, resize) in pendingRestores where id != controlWindow?.target.id {
            if resize.restore() != .retry { pendingRestores.removeValue(forKey: id) }
        }
    }
    private var manuallyResizedWindow: ControlWindowSnapshot?
    private var mediaSession: HostMediaSession?
    private var mediaGate: MediaSessionGate? {
        didSet { observeScreenChanges() }
    }
    private var screenMonitor: ScreenEnvironmentMonitor?
    private var mediaTask: Task<Void, Never>?
    private var mediaCleanup: Task<Void, Never>?
    private enum AudioSource: Equatable {
        case system
        case application(processID: Int32, bundleIdentifier: String)
    }
    private var audioSource: AudioSource?
    private var audioUpdate: Task<Void, Never>?
    private var audioSettingRevision: UInt64 = 0
    private var capture: DisplayCapture?
    private var captureDisplay: CaptureDisplay?
    private var selectedAppWindow: ControlWindowSnapshot?
    private var captureInvalidated = false
    private var applicationWindowWatch: Task<Void, Never>?
    private var keyboardFieldWatch: Task<Void, Never>?
    private var keyboardFocus: ConfirmedKeyboardFocus?
    private var controlWindow: WindowControlSafety?
    private var refreshingWindow: ControlWindowSnapshot?
    private var windowRefreshNotice: Task<Void, Never>?
    private var controlApplication: (id: Int32, bundleIdentifier: String)?
    private var pointerDispatcher: PointerDispatcher?
    private var keyboardDispatcher: KeyboardDispatcher?
    private var lastHandledControlSequence: UInt64 = 0
    private var textBatch = KeyboardTextBatch.idle
    private var controlTask: Task<Void, Never>?
    // 移動のたびにウインドウ一覧とアクセシビリティを問い合わせないよう、直前に確かめた操作先を短い間だけ使う。
    private var recentControlSurface: (id: UUID, revision: UInt64, checkedAt: ContinuousClock.Instant,
                                       value: (ControlSurface, CaptureGeometry))?
    private static let controlSurfaceReuse: Duration = .milliseconds(100)
    private let clipboardTransfer: ClipboardTransfer
    private var sleepActivity: IdleSleepActivity?
    private var waitingSleepActivity: IdleSleepActivity?
    private let port: NWEndpoint.Port
    private static let keepAwakeKey = "keepAwakeWhileListening"
    private static let resumeDeviceKey = "resumeDeviceID"
    private static let lastConnectionsKey = "lastConnections"
    private static let sharingPreferencesKey = "sharingPreferences"
    private static let invitationLifetime: TimeInterval = 120
    private static let restoreListeningKey = "restoreListening"
    private static let captureResolutionKey = "captureResolution"
    private static let captureFrameRateKey = "captureFrameRate"

    convenience init() {
        let registry = PairingStore()
        self.init(port: 48365, registry: registry, pairing: PairingCoordinator(registry: registry),
                  authentication: DeviceAuthenticationCoordinator(registry: registry))
    }

    init(port: NWEndpoint.Port, registry: PairingStore,
         pairing: PairingCoordinator, authentication: DeviceAuthenticationCoordinator, settings: UserDefaults = .standard,
         clipboardTransfer: ClipboardTransfer = ClipboardTransfer(),
         accessibilityStatus: @escaping () -> Bool = { AXIsProcessTrusted() },
         accessibilityPrompt: @escaping () -> Void = {
             let options = [kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary
             _ = AXIsProcessTrustedWithOptions(options)
         }, consoleStatus: @escaping () -> Bool = { ConsoleSession.isOnConsole() }) {
        self.clipboardTransfer = clipboardTransfer
        self.accessibilityStatus = accessibilityStatus
        self.accessibilityPrompt = accessibilityPrompt
        self.consoleStatus = consoleStatus
        self.accessibilityPermission = accessibilityStatus()
        self.settings = settings
        self.resumeDeviceID = settings.string(forKey: Self.resumeDeviceKey).flatMap(UUID.init(uuidString:))
        self.restoreListening = settings.bool(forKey: Self.restoreListeningKey)
        self.captureResolution = settings.string(forKey: Self.captureResolutionKey).flatMap(CaptureResolution.init(rawValue:)) ?? .standard
        self.captureFrameRate = CaptureFrameRate(rawValue: settings.integer(forKey: Self.captureFrameRateKey)) ?? .standard
        self.keepAwakeWhileListening = settings.bool(forKey: Self.keepAwakeKey)
        let connections = settings.dictionary(forKey: Self.lastConnectionsKey) as? [String: Date] ?? [:]
        self.lastConnections = Dictionary(uniqueKeysWithValues: connections.compactMap { key, date in
            UUID(uuidString: key).map { ($0, date) }
        })
        let preferences = settings.data(forKey: Self.sharingPreferencesKey)
            .flatMap { try? JSONDecoder().decode([String: SharingPreferences].self, from: $0) } ?? [:]
        self.sharingPreferences = Dictionary(uniqueKeysWithValues: preferences.compactMap { key, value in
            UUID(uuidString: key).map { ($0, value) }
        })
        self.port = port
        self.registry = registry
        self.pairing = pairing
        self.authentication = authentication
        if !restoreListening { _ = loadPairing(createIfMissing: false) }
        monitor.pathUpdateHandler = { [weak self] path in
            let current = path.availableInterfaces
            Task { @MainActor [weak self] in await self?.networkChanged(current) }
        }
        monitor.start(queue: monitorQueue)
    }

    private func updateWaitingSleepActivity() {
        if ready && keepAwakeWhileListening {
            if waitingSleepActivity == nil { waitingSleepActivity = IdleSleepActivity(reason: "Komado waiting for connections") }
        } else {
            waitingSleepActivity?.end()
            waitingSleepActivity = nil
        }
    }

    private func refreshDevices() {
        devices = registry.devices
        hasInvalidDevices = registry.hasInvalidDevices
    }

    private func loadPairing(createIfMissing: Bool, requestAccess: Bool = false) -> HostTLSIdentity? {
        do {
            let identity = try registry.open(createIfMissing: createIfMissing, requestAccess: requestAccess)
            fingerprint = identity.map { Self.format($0.fingerprintSHA256, separator: ":") }
            refreshDevices()
            return identity
        } catch {
            fingerprint = nil
            switch error {
            case PairingStore.StoreError.accessRequired: listenerState = .accessRequired
            case PairingStore.StoreError.invalidIdentity: listenerState = .identityInvalid
            default: listenerState = .keychainUnavailable
            }
            return nil
        }
    }

    func retryPairingAccess() async {
        guard !busy, !running, listenerState.needsUserAction else { return }
        let requestAccess = listenerState == .accessRequired
        if restoreListening {
            await start(requestAccess: requestAccess)
        } else {
            listenerState = .stopped
            _ = loadPairing(createIfMissing: false, requestAccess: requestAccess)
        }
    }

    func sharingPreferences(for id: UUID) -> SharingPreferences {
        sharingPreferences[id] ?? SharingPreferences()
    }

    // 端末ごとの許可は接続していないときも変えられ、接続中ならすぐに反映する。
    func setSharingPreferences(_ preferences: SharingPreferences, for id: UUID) {
        var preferences = preferences
        if !preferences.clipboard { preferences.clipboardAutomatic = false }
        sharingPreferences[id] = preferences == SharingPreferences() ? nil : preferences
        guard connectedDevice?.id == id else { return }
        if !preferences.audio { allowAudioSharing = false }
        if !preferences.clipboard { allowClipboardSharing = false }
        if !preferences.clipboardAutomatic { allowClipboardAutomatic = false }
        applySharingPreferences(clipboard: mediaTarget?.isControl != false)
    }

    // 許可した項目だけをオンにする。表示だけの共有ではクリップボードを使わせず、ロック中は何もオンにしない。
    private func applySharingPreferences(clipboard: Bool) {
        guard let device = connectedDevice, sessionActive else { return }
        let preferences = sharingPreferences(for: device.id)
        if preferences.audio && !allowAudioSharing { allowAudioSharing = true }
        guard clipboard else { return }
        if preferences.clipboard && !allowClipboardSharing { allowClipboardSharing = true }
        if preferences.clipboardAutomatic && allowClipboardSharing && !allowClipboardAutomatic { allowClipboardAutomatic = true }
    }

    func dismissError() {
        error = nil
    }

    func refreshPermissions() {
        screenPermission = CGPreflightScreenCaptureAccess()
        accessibilityPermission = accessibilityStatus()
        if screenPermission && error == .screenPermission { error = nil }
        if accessibilityPermission && error == .accessibilityPermission { error = nil }
        if error == .sessionInactive && sessionActive { error = nil }
    }

    func requestAccessibilityPermission() {
        accessibilityPrompt()
        refreshPermissions()
    }

    func requestScreenPermission() {
        _ = CGRequestScreenCaptureAccess()
        refreshPermissions()
    }

    func resetPairing() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        await stop()
        do {
            let identity = try registry.reset()
            listenerState = .stopped
            fingerprint = Self.format(identity.fingerprintSHA256, separator: ":")
            refreshDevices()
            lastConnections = [:]
            sharingPreferences = [:]
            error = nil
        } catch {
            self.error = .pairingReset
        }
    }

    func start(requestAccess: Bool = false) async {
        guard !busy, !running || canRetryListening else { return }
        busy = true
        defer { busy = false }
        if let server {
            await updateListeners(on: server)
            return
        }
        error = nil
        restoreListening = true
        guard let identity = loadPairing(createIfMissing: true, requestAccess: requestAccess) else { return }
        settings.set(true, forKey: Self.restoreListeningKey)
        listenerState = .starting
        do {
            let selected = try selectBindings()
            guard !selected.isEmpty else {
                listenerState = .waitingForNetwork
                return
            }
            let run = UUID()
            let newServer = try SignalingServer.create(identity: identity, bindings: selected, port: port,
                                                pairing: pairing, authentication: authentication,
                                                resumeDeviceID: resumeDeviceID, sessionActive: { [weak self] in
                self?.sessionActive == true
            }) { [weak self] event in
                DispatchQueue.main.async { [weak self] in self?.handle(event, generation: run) }
            }
            generation = run
            listenerRevision = 0
            connectedDevice = nil
            connectedSession = nil
            server = newServer
            try await newServer.start()
        } catch {
            Diagnostics.host.error("待ち受けを開始できない: \(Diagnostics.describe(error), privacy: .public)")
            server = nil
            if listenerState == .starting { listenerState = .failed }
        }
    }

    func stop() async {
        settings.removeObject(forKey: Self.restoreListeningKey)
        await stopListening()
    }

    func shutdown() async {
        monitor.cancel()
        await stopListening()
        retryWindowRestoration()
    }

    private func stopListening() async {
        restoreListening = false
        if !listenerState.needsUserAction { listenerState = .stopped }
        mediaPreparationID = nil
        clearResume()
        let peer = mediaSession
        peer?.audioCapture.setEnabled(false)
        mediaSession = nil
        let cleanup = stopMedia()
        allowClipboardSharing = false
        let current = server
        await current?.setResumeDeviceID(nil)
        generation = UUID()
        server = nil
        connectedDevice = nil
        connectedSession = nil
        invalidateInvitation()
        if let current { await current.stop(notifying: .sessionEnded(.hostStopped)) }
        peer?.close()
        await cleanup?.value
        if let invitationCleanup { await invitationCleanup.value }
    }

    func disconnectDevice(notifying notice: SignalMessage = .sessionEnded(.hostStopped)) async {
        guard let connection = connectedSession, let current = server else { return }
        await endDeviceConnection(connection, server: current, notifying: notice).value
    }

    private func clearResume() {
        pausedSharing = nil
        if connectedSession == nil { screenMonitor = nil }
        resumeDeviceID = nil
        settings.removeObject(forKey: Self.resumeDeviceKey)
    }

    @discardableResult
    private func endDeviceConnection(_ connection: UUID, server: SignalingServer, notifying notice: SignalMessage) -> Task<Void, Never> {
        clearResume()
        let peer = mediaSession
        peer?.audioCapture.setEnabled(false)
        mediaSession = nil
        let cleanup = stopMedia()
        allowClipboardSharing = false
        return Task {
            await server.setResumeDeviceID(nil)
            await server.disconnect(sessionID: connection, notifying: notice)
            peer?.close()
            await cleanup?.value
        }
    }

    var canIssueInvitation: Bool {
        running && ready && !busy && connectedDevice == nil && pairingSession == nil
    }

    func issueInvitation() async {
        guard canIssueInvitation else { return }
        busy = true
        defer { busy = false }
        let current = generation
        let invitationID = UUID()
        invitationGeneration = invitationID
        invitation = nil
        invitationExpiry?.cancel()
        invitationExpiry = nil
        if error == .invitation { error = nil }
        if let invitationCleanup { await invitationCleanup.value }
        guard generation == current, invitationGeneration == invitationID,
              running && ready && connectedDevice == nil else { return }
        do {
            let token = try await pairing.issueInvitation { @MainActor [weak self] session in
                guard let self, self.invitationGeneration == invitationID else { return }
                self.invitationExpiry?.cancel()
                self.invitation = nil
                self.invitationExpiresAt = nil
                self.pairingSession = session
            }
            guard generation == current, invitationGeneration == invitationID, running else {
                try? await pairing.cancelInvitation()
                return
            }
            invitation = Self.format(token, separator: "")
            invitationExpiresAt = Date().addingTimeInterval(Self.invitationLifetime)
            invitationExpiry = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(Self.invitationLifetime)) } catch { return }
                guard let self, self.generation == current, self.invitationGeneration == invitationID else { return }
                self.invalidateInvitation()
            }
        } catch {
            if invitationGeneration == invitationID { self.error = .invitation }
        }
    }

    func cancelInvitation() async {
        if invitation != nil || pairingSession != nil || busy { invalidateInvitation() }
        await invitationCleanup?.value
    }

    private func invalidateInvitation() {
        pairingSession = nil
        invitation = nil
        invitationExpiresAt = nil
        invitationGeneration = UUID()
        invitationExpiry?.cancel()
        invitationExpiry = nil
        let previous = invitationCleanup
        invitationCleanup = Task { [pairing] in
            await previous?.value
            try? await pairing.cancelInvitation()
        }
    }

    func displayName(for device: PairedDevice) -> String {
        guard devices.contains(where: { $0.name == device.name && $0.id != device.id }) else { return device.name }
        return "\(device.name) (\(device.id.uuidString.prefix(8)))"
    }

    func removeInvalidDevices() {
        guard !busy, hasInvalidDevices else { return }
        do {
            try registry.removeInvalidDevices()
            if error == .deviceRemoval { error = nil }
        } catch {
            self.error = .deviceRemoval
        }
        refreshDevices()
    }

    func remove(_ device: PairedDevice) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        if connectedDevice?.id == device.id { stopMedia() }
        if resumeDeviceID == device.id {
            clearResume()
            await server?.setResumeDeviceID(nil)
        }
        do {
            if let server { _ = try await server.removeDevice(id: device.id) }
            else { _ = try await authentication.removeDevice(id: device.id) }
            if error == .deviceRemoval { error = nil }
            devices.removeAll { $0.id == device.id }
            lastConnections[device.id] = nil
            sharingPreferences[device.id] = nil
        } catch {
            self.error = .deviceRemoval
        }
    }

    private func networkChanged(_ current: [NWInterface]) async {
        interfaces = current
        networkReady = true
        if !running && restoreListening && !busy && !listenerState.needsUserAction {
            await start()
            return
        }
        if let server { await updateListeners(on: server) }
    }

    private func updateListeners(on server: SignalingServer) async {
        guard let available = try? selectBindings() else {
            if !ready { listenerState = .failed }
            return
        }
        if available.isEmpty { listenerState = .waitingForNetwork }
        else if !ready { listenerState = .starting }
        await server.updateListeners(available)
    }

    private func selectBindings() throws -> [ListenerBinding] {
        var result: [ListenerBinding] = []
        var seen = Set<String>()
        for interface in interfaces where interface.type != .loopback {
            let isTunnel = interface.type == .other && interface.name.hasPrefix("utun")
            let available: [NWEndpoint.Host]
            do { available = try ListenerAccess.addresses(on: interface) }
            catch ListenerAccess.AccessError.interfaceUnavailable { continue }
            for address in available {
                if isTunnel, case let .ipv6(ip) = address, ip.rawValue.count == 16,
                   ip.rawValue[0] == 0xfe, ip.rawValue[1] & 0xc0 == 0x80 { continue }
                let key = "\(interface.index)|\(address)"
                if seen.insert(key).inserted {
                    result.append(ListenerBinding(scope: isTunnel ? .vpnTunnel : .localLink,
                                                  interface: interface, address: address))
                }
            }
        }
        return result.sorted { left, right in
            if left.interface.index != right.interface.index { return left.interface.index < right.interface.index }
            let leftV4: Bool = { if case .ipv4 = left.address { return true }; return false }()
            let rightV4: Bool = { if case .ipv4 = right.address { return true }; return false }()
            if leftV4 != rightV4 { return leftV4 }
            return "\(left.address)" < "\(right.address)"
        }
    }

    private func handle(_ event: SignalingServer.Event, generation eventGeneration: UUID) {
        guard generation == eventGeneration else { return }
        switch event {
        case let .listenersChanged(revision, endpoints, failed):
            guard revision > listenerRevision else { return }
            listenerRevision = revision
            listenerState.update(endpoints: endpoints.map {
                PairingEndpoint(interfaceName: $0.interfaceName, address: $0.address, port: $0.port)
            }, failed: failed)
        case let .authenticated(id, device, sharingID):
            connectedSession = id
            connectedDevice = device
            lastConnections[device.id] = Date()
            self.sharingID = sharingID
            if pausedSharing?.id != sharingID || pausedSharing?.deviceID != device.id { pausedSharing = nil }
            applySharingPreferences(clipboard: true)
            if pairingSession == id { refreshDevices() }
            invalidateInvitation()
        case let .resumeAllowed(id):
            guard connectedSession == id, let pausedSharing else { return }
            self.pausedSharing = nil
            guard pausedSharing.deviceID == resumeDeviceID, sessionActive else { return }
            allowClipboardSharing = pausedSharing.clipboard
            allowClipboardAutomatic = pausedSharing.automatic
            audioSource = pausedSharing.audio
            allowAudioSharing = audioSource != nil
        case let .mediaRequested(id, device, target, resuming):
            Diagnostics.media.notice("共有を要求: \(target.diagnosticKind, privacy: .public) 再開=\(resuming, privacy: .public)")
            pausedSharing = nil
            let preparation = UUID()
            mediaPreparationID = preparation
            Task { [weak self] in
                await self?.startMedia(id: preparation, connection: id, device: device, target: target, resuming: resuming)
            }
        case let .mediaStopRequested(id, _):
            if connectedSession == id { mediaPreparationID = nil }
            Task { [weak self] in await self?.stopMediaForSwitch(connection: id) }
        case let .windowActionRequested(id, _, selection, action):
            Task { [weak self] in await self?.performWindowAction(connection: id, selection: selection, action: action) }
        case let .applicationLaunchRequested(id, _, applicationID, url):
            Task { [weak self] in await self?.launchApplication(connection: id, applicationID: applicationID, url: url) }
        case let .answer(id, _, sdp):
            if mediaConnection == id { applyAnswer(sdp) }
        case let .disconnected(id):
            if pairingSession == id {
                invalidateInvitation()
                refreshDevices()
            }
            if mediaConnection == id { stopMedia(.connectionLost) }
            if connectedSession == id {
                mediaPreparationID = nil
                refreshingWindow = nil
                if let sharingID, let device = connectedDevice, device.id == resumeDeviceID,
                   sessionActive, allowClipboardSharing || allowAudioSharing {
                    pausedSharing = PausedSharing(deviceID: device.id, id: sharingID, clipboard: allowClipboardSharing,
                                                  automatic: allowClipboardAutomatic, audio: allowAudioSharing ? audioSource : nil)
                }
                sharingID = nil
                allowClipboardSharing = false
                resetAudioSharing()
                connectedSession = nil
                connectedDevice = nil
            }
        case .stopped:
            mediaPreparationID = nil
            server = nil
            listenerState = .stopped
        }
    }

    private func performWindowAction(connection: UUID, selection: WindowSelection, action: WindowAction) async {
        guard let server, await server.isActive(sessionID: connection), self.server === server,
              connectedSession == connection, running else { return }
        var success = false
        if accessibilityStatus() && sessionActive,
           let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false),
           await server.isActive(sessionID: connection), self.server === server,
           connectedSession == connection, running, accessibilityStatus(), sessionActive,
           let target = content.windows.first(where: selection.matches) {
            success = WindowActions.perform(action, window: target, windows: content.windows, reference: selection.accessibility)
        }
        do { try await server.sendWindowActionResult(id: selection.info.id, success: success, sessionID: connection) }
        catch { await server.disconnect(sessionID: connection) }
    }

    private func launchApplication(connection: UUID, applicationID: UInt32, url: URL) async {
        guard let server, await server.isActive(sessionID: connection), self.server === server,
              connectedSession == connection, running else { return }
        var success = false
        if sessionActive,
           url.isFileURL, FileManager.default.fileExists(atPath: url.path),
           await server.isActive(sessionID: connection), self.server === server,
           connectedSession == connection, running, sessionActive,
           let application = try? await NSWorkspace.shared.openApplication(at: url, configuration: NSWorkspace.OpenConfiguration()) {
            success = true
            await waitForLaunchedWindow(processID: application.processIdentifier)
        }
        do { try await server.sendLaunchApplicationResult(id: applicationID, success: success, sessionID: connection) }
        catch { await server.disconnect(sessionID: connection) }
    }

    private func waitForLaunchedWindow(processID: pid_t) async {
        guard CGPreflightScreenCaptureAccess() else { return }
        let ready = WindowChangeMonitor.watch(processID: processID) { [weak self] in
            guard self?.sessionActive == true,
                  NSRunningApplication(processIdentifier: processID)?.isTerminated == false else { return true }
            guard let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false),
                  let windows = try? await WindowCatalog.shareableWindows(for: processID, among: content.windows) else { return false }
            return !windows.isEmpty
        }
        let deadline = Task {
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            ready.cancel()
        }
        defer { deadline.cancel() }
        await withTaskCancellationHandler {
            await ready.value
        } onCancel: {
            ready.cancel()
        }
    }

    private func startMedia(id: UUID, connection: UUID, device: PairedDevice, target: MediaTarget, resuming: Bool) async {
        guard let server, await server.isActive(sessionID: connection), self.server === server,
              running, mediaPreparationID == id else { return }
        if let cleanup = mediaCleanup {
            await cleanup.value
            guard await server.isActive(sessionID: connection), self.server === server,
                  running, mediaPreparationID == id else { return }
            mediaCleanup = nil
        }
        var limits = CaptureLimits(resolution: captureResolution, frameRate: captureFrameRate)
        if let currentConnection = mediaConnection {
            let reason: MediaStop
            if currentConnection == connection {
                guard let window = controlWindow,
                      case let .windowControl(selection, nil) = target,
                      selection.info.id == window.target.id, selection.processID == window.target.processID else {
                    await server.disconnect(sessionID: connection)
                    return
                }
                if let mediaSession { limits = mediaSession.requestedLimits }
                refreshingWindow = window.target
                reason = .refreshWindow
            } else {
                reason = resuming ? .connectionLost : .finish
            }
            let cleanup = stopMedia(reason)
            await cleanup?.value
            guard await server.isActive(sessionID: connection), self.server === server,
                  running, mediaPreparationID == id else { return }
            mediaCleanup = nil
        }
        guard mediaSession == nil else { return }
        if resuming && resumeDeviceID != device.id {
            await server.disconnect(sessionID: connection)
            return
        }
        if target.isControl { applySharingPreferences(clipboard: true) }
        else {
            allowClipboardSharing = false
            applySharingPreferences(clipboard: false)
        }
        refreshPermissions()
        guard screenPermission else {
            error = .screenPermission
            await server.disconnect(sessionID: connection, notifying: .permissionRequired(.screenRecording))
            return
        }
        if target.isControl && !accessibilityPermission {
            error = .accessibilityPermission
            await server.disconnect(sessionID: connection, notifying: .permissionRequired(.accessibility))
            return
        }
        mediaID = id
        mediaConnection = connection
        if resuming, let resized = manuallyResizedWindow,
           case let .windowControl(selection, _) = target,
           resized.id == selection.info.id, resized.processID == selection.processID {
            // サイズ変更の通知が届く前に切断すると、端末は以前の調整サイズを再送する。
            mediaTarget = .windowControl(selection)
        } else {
            manuallyResizedWindow = nil
            mediaTarget = target
        }
        let route = MediaSessionGate()
        let failed: @Sendable (HostMediaSession.Failure) -> Void = { [weak self] reason in
            Task { @MainActor [weak self] in self?.mediaFailed(id: id, reason: reason) }
        }
        mediaGate = route
        // 通知では購読前から続くロックやユーザー切り替えを検知できない。
        guard sessionActive else {
            stopInactiveSession(id: id)
            return
        }
        do {
            let onControl: (@Sendable (ControlInput) -> Bool)?
            if target.isControl {
                let inputs = ControlInputQueue()
                onControl = { input in inputs.push(input) }
                controlTask = Task { [weak self] in
                    while let input = await inputs.next() {
                        guard let self, self.mediaID == id, !Task.isCancelled else { break }
                        await self.receiveControl(input, id: id)
                    }
                    inputs.finish()
                }
            } else {
                onControl = nil
            }
            let session = try HostMediaSession(route: route, limits: limits,
                                               onControl: onControl, onFailure: failed)
            mediaSession = session
            resumeDeviceID = device.id
            settings.set(device.id.uuidString, forKey: Self.resumeDeviceKey)
            await server.setResumeDeviceID(device.id)
            guard await server.isActive(sessionID: connection), mediaID == id, self.server === server, running,
                  mediaPreparationID == id, resumeDeviceID == device.id else { return }
            mediaTask = Task { [weak self] in
                do {
                    let offer = try await session.makeOffer()
                    guard let self, self.mediaID == id, !Task.isCancelled else { return }
                    try await server.sendOffer(offer, sessionID: connection)
                } catch HostMediaSession.SessionError.creationFailed {
                    self?.mediaFailed(id: id)
                } catch { self?.mediaFailed(id: id, reason: .connection) }
            }
        } catch { mediaFailed(id: id) }
    }

    private func applyAnswer(_ sdp: String) {
        guard let session = mediaSession, let route = mediaGate else { return }
        let id = mediaID
        let onStopped: @Sendable (DisplayCapture.StopReason) -> Void = { [weak self] reason in
            Task { @MainActor [weak self] in await self?.screenConfigurationChanged(id: id, stopped: reason) }
        }
        mediaTask = Task { [weak self] in
            do {
                try await session.applyAnswer(sdp)
                // 接続待ちの間に閉じたウインドウを収録しないよう、接続後に対象を取り直す。
                try await route.waitUntilConnected()
                guard let self, self.mediaID == id, !Task.isCancelled else { return }
                guard let target = self.mediaTarget else { throw HostMediaSession.SessionError.creationFailed }
                let previousWindow = self.refreshingWindow
                self.refreshingWindow = nil
                let limits = session.captureLimits
                let capturesDisplay: Bool
                switch target {
                case .window, .windowControl, .application, .applicationControl: capturesDisplay = false
                default: capturesDisplay = true
                }
                let content = try await ShareableContentQuery.content(excludingDesktopWindows: !capturesDisplay, onScreenWindowsOnly: capturesDisplay)
                guard self.mediaID == id, !Task.isCancelled else { return }
                let captured: DisplayCapture
                switch target {
                case .mainDisplay, .mainDisplayControl, .display, .displayControl:
                    let displayID: UInt32
                    switch target {
                    case let .display(value), let .displayControl(value): displayID = value
                    default: displayID = CGMainDisplayID()
                    }
                    guard let display = content.displays.first(where: { $0.displayID == displayID }),
                          let state = CaptureDisplay.current(displayID) else {
                        throw DisplayCapture.CaptureError.targetUnavailable
                    }
                    self.captureDisplay = state
                    self.selectedAppWindow = nil
                    let screen = NSScreen.screens.first {
                        ($0.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber)?.uint32Value == display.displayID
                    }
                    self.sharingDisplayName = screen?.localizedName ??
                        "\(CGDisplayPixelsWide(display.displayID)) × \(CGDisplayPixelsHigh(display.displayID)) px"
                    self.selectAudioSource(.system)
                    self.sharingWindow = false
                    self.sharingApplication = false
                    self.sharingScreen = true
                    captured = try await DisplayCapture.start(display: display, source: session.videoSource, route: route,
                                                              limits: limits, audio: session.audioCapture, onStopped: onStopped)
                case let .application(info, bundleIdentifier), let .applicationControl(info, bundleIdentifier):
                    guard let application = content.applications.first(where: {
                        $0.processID > 0 && UInt32($0.processID) == info.id && $0.bundleIdentifier == bundleIdentifier
                    }) else { throw DisplayCapture.CaptureError.targetUnavailable }
                    let pid = application.processID
                    var windows = try await WindowCatalog.shareableWindows(for: pid, among: content.windows)
                    guard self.mediaID == id, !Task.isCancelled else { return }
                    if target.isControl, !windows.contains(where: \.isOnScreen),
                       let candidate = windows.first(where: { $0.windowID == self.selectedAppWindow?.id }) ?? windows.first,
                       let visible = try await FocusedWindow.bringOnScreen(candidate, windows: content.windows,
                                                                          retained: self.windowElements[candidate.windowID]) {
                        windows = [visible]
                    }
                    guard self.mediaID == id, !Task.isCancelled else { return }
                    guard let state = self.applicationDisplay(for: pid, windows: windows, displays: content.displays),
                          let display = content.displays.first(where: { $0.displayID == state.id }) else {
                        throw DisplayCapture.CaptureError.targetUnavailable
                    }
                    self.captureDisplay = state
                    self.sharingDisplayName = info.name
                    self.selectAudioSource(.application(processID: application.processID, bundleIdentifier: bundleIdentifier))
                    self.sharingWindow = false
                    self.sharingApplication = true
                    self.sharingScreen = true
                    if target.isControl {
                        self.controlApplication = (application.processID, bundleIdentifier)
                        FocusedWindow.activate(application.processID)
                    }
                    captured = try await DisplayCapture.start(application: application, display: display, source: session.videoSource,
                                                              route: route, limits: limits,
                                                              audio: session.audioCapture, onStopped: onStopped)
                case let .window(selection), let .windowControl(selection, _):
                    let info = selection.info, processID = selection.processID
                    guard var window = content.windows.first(where: selection.matches),
                          let application = window.owningApplication else {
                        throw DisplayCapture.CaptureError.targetUnavailable
                    }
                    if target.isControl {
                        var shareableWindows = content.windows
                        let refreshing = previousWindow?.id == info.id && previousWindow?.processID == processID
                        if !refreshing {
                            // フルスクリーンのSpaceへ移ると、元のウインドウがAXWindowsから外れることがある。
                            let availableIDs = Set(content.windows.map(\.windowID))
                            self.windowElements = self.windowElements.filter { availableIDs.contains($0.key) }
                            self.windowElements.merge(WindowActions.visibleElements(processID: processID, among: content.windows),
                                                      uniquingKeysWith: { _, current in current })
                        }
                        let visibleWindow = refreshing ? window : try await FocusedWindow.bringOnScreen(
                            window, windows: content.windows, retained: self.windowElements[window.windowID])
                        guard let visible = visibleWindow, selection.matches(visible) else {
                            throw DisplayCapture.CaptureError.targetUnavailable
                        }
                        guard self.mediaID == id, !Task.isCancelled else { return }
                        window = visible
                        if case let .windowControl(_, size?) = target, self.pendingRestores[info.id] == nil,
                           let resize = WindowResize.start(target: ControlWindowSnapshot(id: info.id, processID: processID, bounds: visible.frame),
                                                          desired: size) {
                            self.windowResize = resize
                            let updated = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: true)
                            guard self.mediaID == id, !Task.isCancelled else { return }
                            guard let resized = updated.windows.first(where: selection.matches) else {
                                throw DisplayCapture.CaptureError.targetUnavailable
                            }
                            window = resized
                            shareableWindows = updated.windows
                        }
                        let snapshot = ControlWindowSnapshot(id: info.id, processID: processID, bounds: window.frame)
                        let safety = WindowControlSafety(target: snapshot, accessibilityElement: WindowActions.element(for: window, among: shareableWindows))
                        guard window.isOnScreen, let windows = ControlWindowSnapshot.onScreen(),
                              safety.currentTarget(in: windows) != nil,
                              CaptureGeometry(revision: 1, bounds: window.frame) != nil else {
                            throw DisplayCapture.CaptureError.targetUnavailable
                        }
                        self.controlWindow = safety
                    }
                    self.selectedAppWindow = ControlWindowSnapshot(id: info.id, processID: processID, bounds: window.frame)
                    self.sharingDisplayName = "\(info.application) — \(WindowCatalog.displayTitle(window.title))"
                    self.selectAudioSource(.application(processID: processID, bundleIdentifier: application.bundleIdentifier))
                    self.sharingWindow = true
                    self.sharingApplication = false
                    self.sharingScreen = true
                    let element = self.controlWindow?.accessibilityElement ??
                        (self.accessibilityPermission ? WindowActions.element(for: window, among: content.windows) : nil)
                    captured = try await DisplayCapture.start(window: window, displays: content.displays,
                                                              element: element,
                                                              source: session.videoSource, route: route,
                                                              limits: limits, audio: session.audioCapture, onLayoutChanged: { [weak self] in
                        Task { @MainActor in
                            guard let self, self.mediaID == id, !self.captureInvalidated else { return }
                            do { try self.updatePointerLayout() } catch { self.mediaFailed(id: id); return }
                            if let window = self.controlWindow,
                               let windows = ControlWindowSnapshot.onScreen(), let current = window.currentTarget(in: windows),
                               current.bounds.size != window.target.bounds.size || self.capture?.needsNewWindowMapping == true {
                                self.scheduleWindowRefresh(current, id: id)
                            } else if self.windowCaptureNeedsRefresh() {
                                await self.invalidateCapture(id: id, notifying: .captureChanged)
                            }
                        }
                    }, onTitleChanged: { [weak self] title in
                        guard let self, self.mediaID == id, !self.captureInvalidated, self.sessionActive,
                              let connection = self.mediaConnection, let server = self.server else { return }
                        self.sharingDisplayName = "\(info.application) — \(title)"
                        do { try await server.sendCaptureNotice(.windowTitle(info.id, title), sessionID: connection) }
                        catch { self.mediaFailed(id: id, reason: .connection) }
                    }, onStopped: onStopped)
                }
                guard self.mediaID == id, !Task.isCancelled, !self.captureInvalidated else { try? await captured.stop(); return }
                self.capture = captured
                if target.isControl {
                    let keyboardProcessID = self.controlWindow?.target.processID ?? self.controlApplication?.id
                    self.watchKeyboardField(processID: keyboardProcessID, id: id)
                    // プロセスを指定しても、送信後に同じアプリ内でキーウインドウが変わると入力先も変わり得る。
                    let postKey: (CGEvent) -> Void = { event in
                        if let keyboardProcessID { event.postToPid(keyboardProcessID) }
                        else { event.post(tap: .cghidEventTap) }
                    }
                    self.pointerDispatcher = PointerDispatcher()
                    self.keyboardDispatcher = KeyboardDispatcher(post: postKey)
                    self.controllingScreen = true
                }
                self.updateAudioCapture()
                self.error = nil
                // Macの前で誰も操作しなくても、Androidから見ている画面を消さない。
                self.sleepActivity = IdleSleepActivity(reason: "Komado screen sharing", keepsDisplayAwake: true)
                try session.announceCapture(revision: 1)
                try self.updatePointerLayout()
                if let window = self.controlWindow, captured.needsNewWindowMapping {
                    self.scheduleWindowRefresh(window.target, id: id)
                } else if self.windowCaptureNeedsRefresh() {
                    await self.invalidateCapture(id: id, notifying: .captureChanged)
                    return
                }
                switch target {
                case let .application(info, _), let .applicationControl(info, _):
                    self.watchSharedApplication(processID: Int32(info.id), id: id)
                default: break
                }
            } catch {
                let reason = DisplayCapture.StopReason(error: error)
                Diagnostics.media.error("収録が停止: \(String(describing: reason), privacy: .public) \(Diagnostics.describe(error), privacy: .public)")
                switch reason {
                case .sourceUnavailable:
                    await self?.invalidateCapture(id: id, notifying: .targetUnavailable)
                case .userStopped, .permissionRequired:
                    route.endCapture()
                    onStopped(reason)
                case .failed where error is SCStreamError || error is DisplayCapture.CaptureError || error is ShareableContentQuery.Failure:
                    await self?.screenConfigurationChanged(id: id, stopped: .failed)
                case .failed where error is MediaSessionGate.ConnectionError:
                    self?.mediaFailed(id: id, reason: .connection)
                case .audioUnavailable, .failed:
                    if self?.captureInvalidated == false { self?.mediaFailed(id: id) }
                }
            }
        }
    }

    private func applicationDisplay(for pid: Int32, windows: [SCWindow], displays: [SCDisplay]) -> CaptureDisplay? {
        let visible = windows.filter(\.isOnScreen).map { ControlWindowSnapshot(id: $0.windowID, processID: pid, bounds: $0.frame) }
        return ApplicationControlSafety(processID: pid).display(
            for: visible, among: displays.compactMap { CaptureDisplay.current($0.displayID) },
            preferring: selectedAppWindow, keeping: captureDisplay)
    }

    private func watchKeyboardField(processID: pid_t?, id: UUID) {
        keyboardFieldWatch?.cancel()
        guard let pid = processID ?? NSWorkspace.shared.frontmostApplication?.processIdentifier else { return }
        FocusedWindow.prepareForInput(processID: pid)
        keyboardFieldWatch = WindowChangeMonitor.watch(processID: pid, focusOnly: true) { [weak self] in
            guard let self, self.mediaID == id, !self.captureInvalidated,
                  let capture = self.capture, let route = self.mediaGate, route.isAllowed else { return true }
            guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid, self.sessionActive,
                  let (surface, geometry) = await self.controlSurface(id: id, route: route, capture: capture, mapping: nil, action: nil),
                  !Task.isCancelled, self.mediaID == id, route.isAllowed,
                  let field = surface.focusedField(bounds: geometry.bounds) else { return false }
            let changed = self.keyboardFocus.map { $0.field != field } ?? false
            if changed { self.keyboardFocus = nil }
            do { try self.mediaSession?.updateKeyboardField(field.kind, focusChanged: changed) }
            catch { self.mediaFailed(id: id) }
            return false
        }
    }

    private func watchSharedApplication(processID: Int32, id: UUID) {
        applicationWindowWatch = WindowChangeMonitor.watch(processID: processID) { [weak self] in
            guard let self, self.mediaID == id, !self.captureInvalidated else { return true }
            guard let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false),
                  let windows = try? await WindowCatalog.shareableWindows(for: processID, among: content.windows) else { return false }
            guard !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return true }
            let display = self.applicationDisplay(for: processID, windows: windows, displays: content.displays)
            guard display != self.captureDisplay else { return false }
            self.applicationWindowWatch = nil
            await self.invalidateCapture(id: id, notifying: display == nil ? .targetUnavailable : .captureChanged)
            return true
        }
    }

    private func screenConfigurationChanged(id: UUID, stopped: DisplayCapture.StopReason? = nil) async {
        guard mediaID == id else { return }
        switch stopped {
        case .userStopped:
            await disconnectDevice()
            return
        case .permissionRequired:
            screenPermission = false
            error = .screenPermission
            await disconnectDevice(notifying: .permissionRequired(.screenRecording))
            return
        case .failed:
            guard !captureInvalidated else { return }
            guard sessionActive else {
                stopInactiveSession(id: id)
                return
            }
            if let window = controlWindow, let windows = ControlWindowSnapshot.onScreen(),
               window.currentTarget(in: windows) == nil {
                await invalidateCapture(id: id, notifying: .targetUnavailable)
                return
            }
            // ウインドウを閉じたときに収録の失敗として通知されることがある。
            if let selection = mediaTarget?.selectedWindow,
               let windows = CGWindowListCopyWindowInfo([.optionAll, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]],
               !windows.contains(where: {
                   ($0[kCGWindowNumber as String] as? NSNumber)?.uint32Value == selection.info.id &&
                       ($0[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == selection.processID
               }) {
                await invalidateCapture(id: id, notifying: .targetUnavailable)
                return
            }
            error = .capture
            await invalidateCapture(id: id, notifying: .captureFailed)
            return
        case .sourceUnavailable, .audioUnavailable, nil: break
        }
        guard !captureInvalidated else { return }
        if stopped == .audioUnavailable {
            audioCaptureFailed()
            await invalidateCapture(id: id, notifying: .captureChanged)
            return
        }
        if let display = captureDisplay {
            let current = CaptureDisplay.current(display.id)
            if current != display {
                await invalidateCapture(id: id, notifying: current == nil && !sharingApplication ? .targetUnavailable : .captureChanged)
                return
            }
        }
        if stopped == .sourceUnavailable {
            await invalidateCapture(id: id, notifying: .targetUnavailable)
        } else if windowCaptureNeedsRefresh() {
            await invalidateCapture(id: id, notifying: .captureChanged)
        }
    }

    private func updatePointerLayout() throws {
        guard controlWindow != nil, let layout = capture?.pointerLayout, let mediaSession,
              layout != mediaSession.pointerLayout else { return }
        pointerDispatcher?.cancel()
        try mediaSession.updatePointerLayout(layout)
    }

    private func windowCaptureNeedsRefresh() -> Bool {
        guard let capture, let selection = mediaTarget?.selectedWindow,
              let window = ControlWindowSnapshot.window(withID: selection.info.id),
              window.processID == selection.processID else { return false }
        return capture.needsRefreshForWindowScale(at: window.bounds)
    }

    private func invalidateCapture(id: UUID, notifying message: SignalMessage) async {
        guard mediaID == id, !captureInvalidated, let connection = mediaConnection, let server else { return }
        guard sessionActive else {
            stopInactiveSession(id: id)
            return
        }
        captureInvalidated = true
        applicationWindowWatch?.cancel()
        applicationWindowWatch = nil
        mediaGate?.endCapture()
        windowRefreshNotice?.cancel()
        pointerDispatcher?.close()
        keyboardDispatcher?.close()
        mediaSession?.audioCapture.setEnabled(false)
        do { try await server.sendCaptureNotice(message, sessionID: connection) }
        catch { mediaFailed(id: id, reason: .connection) }
    }

    private func scheduleWindowRefresh(_ current: ControlWindowSnapshot, id: UUID) {
        guard refreshingWindow?.bounds.size != current.bounds.size, let connection = mediaConnection, let server else { return }
        pointerDispatcher?.cancel()
        refreshingWindow = current
        windowRefreshNotice?.cancel()
        windowRefreshNotice = Task {
            // Macでサイズを変えている間は最後の変更を待ち、映像の再交渉を繰り返さない。
            do { try await Task.sleep(for: .milliseconds(250)) } catch { return }
            guard mediaID == id else { return }
            do { try await server.sendCaptureNotice(.captureChanged, sessionID: connection) }
            catch { mediaFailed(id: id, reason: .connection) }
        }
    }

    private func selectAudioSource(_ source: AudioSource) {
        if let audioSource, audioSource != source {
            resetAudioSharing()
            applySharingPreferences(clipboard: false)
        }
        audioSource = source
    }

    private func resetAudioSharing() {
        audioSource = nil
        allowAudioSharing = false
        audioSharingFailed = false
    }

    private func updateAudioCapture() {
        guard !captureInvalidated, audioUpdate == nil, let captured = capture, let session = mediaSession else { return }
        let id = mediaID
        audioUpdate = Task { [weak self] in
            guard let self else { return }
            defer { if self.mediaID == id { self.audioUpdate = nil } }
            while !Task.isCancelled && self.mediaID == id && !self.captureInvalidated {
                let enabled = self.allowAudioSharing
                let revision = self.audioSettingRevision
                do { try await captured.setAudioEnabled(enabled) }
                catch {
                    guard !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return }
                    let superseded = revision != self.audioSettingRevision
                    // 設定の応答が途絶えると音声の収録状態が不明になるため、収録をやり直す。
                    let needsNewCapture = !enabled || (error as? DisplayCapture.CaptureError) == .audioUpdateTimedOut
                    if superseded && !needsNewCapture { continue }
                    if !superseded { self.audioCaptureFailed() }
                    if needsNewCapture { await self.invalidateCapture(id: id, notifying: .captureChanged) }
                    return
                }
                guard !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return }
                if enabled == self.allowAudioSharing {
                    session.audioCapture.setEnabled(enabled)
                    return
                }
            }
        }
    }

    private func audioCaptureFailed() {
        allowAudioSharing = false
        audioSharingFailed = true
    }

    private var sessionActive: Bool { consoleStatus() && NSApplication.shared.isProtectedDataAvailable }

    private func observeScreenChanges() {
        let connection = connectedSession
        guard connection != nil || pausedSharing != nil else { screenMonitor = nil; return }
        let id = mediaID, route = mediaGate
        screenMonitor = ScreenEnvironmentMonitor { [weak self] change in
            if change == .displaySleep || change == .inactiveSession { route?.close() }
            Task { @MainActor [weak self] in
                guard let self, self.connectedSession == connection else { return }
                guard connection != nil else {
                    if change == .inactiveSession || change == .displaySleep {
                        self.pausedSharing = nil
                        self.screenMonitor = nil
                    }
                    return
                }
                switch change {
                case .inactiveSession: self.stopInactiveSession(id: self.mediaID)
                case .displaySleep: if route != nil { self.stopForDisplaySleep(id: id) }
                case .configurationChanged: if route != nil { await self.screenConfigurationChanged(id: id) }
                case .applicationActivated:
                    if self.mediaID == id, route?.isAllowed == true, self.controllingScreen,
                       self.controlWindow == nil, self.controlApplication == nil {
                        self.watchKeyboardField(processID: nil, id: id)
                    }
                }
            }
        }
    }

    private func stopInactiveSession(id: UUID) {
        guard mediaID == id, let connection = connectedSession, let server else { return }
        mediaPreparationID = nil
        error = .sessionInactive
        endDeviceConnection(connection, server: server, notifying: .sessionInactive)
    }

    private func stopForDisplaySleep(id: UUID) {
        guard mediaID == id, let connection = connectedSession, let server else { return }
        guard sessionActive else {
            stopInactiveSession(id: id)
            return
        }
        mediaPreparationID = nil
        error = .displaySleep
        endDeviceConnection(connection, server: server, notifying: .sessionEnded(.displaySleep))
    }

    private func mediaFailed(id: UUID, reason: HostMediaSession.Failure = .media) {
        guard mediaID == id else { return }
        guard sessionActive else {
            stopInactiveSession(id: id)
            return
        }
        let connection = mediaConnection
        let current = server
        if reason == .media, let connection, let current, connectedSession == connection {
            error = .capture
            // 終了処理がmediaTaskの完了を待つため、別のタスクから切断する。
            endDeviceConnection(connection, server: current, notifying: .sessionEnded(.captureFailed))
            return
        }
        stopMedia(.connectionLost)
        if reason == .media { error = .capture }
        else if error == .capture { error = nil }
        if let connection { Task { await current?.disconnect(sessionID: connection) } }
    }

    private func visibleWindow(_ window: WindowControlSafety, action: PointerInput.Action?,
                               id: UUID, route: MediaSessionGate) async -> (ControlWindowSnapshot, [ControlWindowSnapshot])? {
        if let action, !window.canStart(action) {
            await invalidateCapture(id: id, notifying: .targetUnavailable)
            return nil
        }
        guard let windows = ControlWindowSnapshot.onScreen() else { return nil }
        if let current = window.currentTarget(in: windows) { return (current, windows) }
        // ポインターの移動や文字入力だけで別のデスクトップに切り替えない。
        guard case .click = action, let selection = mediaTarget?.selectedWindow,
              let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false),
              mediaID == id, route.isAllowed, sessionActive, accessibilityStatus() else { return nil }
        guard let target = content.windows.first(where: selection.matches) else {
            await invalidateCapture(id: id, notifying: .targetUnavailable)
            return nil
        }
        let raised = try? await FocusedWindow.bringOnScreen(target, windows: content.windows, retained: window.accessibilityElement)
        guard mediaID == id, route.isAllowed, sessionActive, accessibilityStatus() else { return nil }
        guard let raised, selection.matches(raised), let visible = ControlWindowSnapshot.onScreen(),
              let current = window.currentTarget(in: visible) else {
            mediaSession?.notifyInputBlocked(.pointerClick)
            return nil
        }
        return (current, visible)
    }

    private func controlSurface(id: UUID, route: MediaSessionGate, capture: DisplayCapture,
                                mapping: CaptureFrameMapping?, action: PointerInput.Action?) async -> (ControlSurface, CaptureGeometry)? {
        if let window = controlWindow {
            guard let (current, windows) = await visibleWindow(window, action: action, id: id, route: route) else { return nil }
            if current.bounds.size != window.target.bounds.size || capture.needsNewWindowMapping {
                scheduleWindowRefresh(current, id: id)
            }
            let bounds: CGRect?
            if let mapping {
                bounds = window.captureBounds(for: current, mapping: mapping, windows: windows, attachedPanel: capture.attachedPanel)
            } else { bounds = current.bounds }
            let revision = action == nil ? 1 : capture.pointerRevision
            guard let bounds, let geometry = CaptureGeometry(revision: revision, bounds: bounds) else { return nil }
            return (.window(window, current, windows, panel: capture.attachedPanel), geometry)
        }
        guard let display = captureDisplay, CGDisplayIsActive(display.id) != 0,
              CGDisplayBounds(display.id) == display.bounds, CGDisplayRotation(display.id) == display.rotation,
              let geometry = CaptureGeometry(revision: 1, bounds: display.bounds) else {
            Task { await screenConfigurationChanged(id: id) }
            return nil
        }
        guard let application = controlApplication else { return (.desktop, geometry) }
        guard let running = NSRunningApplication(processIdentifier: application.id), !running.isTerminated,
              (running.bundleIdentifier ?? "") == application.bundleIdentifier else {
            route.endCapture()
            Task { [weak self] in await self?.invalidateCapture(id: id, notifying: .targetUnavailable) }
            return nil
        }
        return (.application(ApplicationControlSafety(processID: application.id)), geometry)
    }

    private func receiveControl(_ input: ControlInput, id: UUID) async {
        guard mediaID == id, let route = mediaGate, !route.captureEnded else { return }
        let confirmedText: KeyboardText?
        if case let .text(value) = input { confirmedText = value } else { confirmedText = nil }
        guard mediaTarget?.isControl == true,
              sharingScreen, sessionActive,
              let capture,
              input.sequence > lastHandledControlSequence else {
            if mediaID == id, confirmedText != nil || pointerDispatcher?.isDragging == true { mediaFailed(id: id) }
            return
        }
        guard accessibilityStatus() else {
            route.endCapture()
            accessibilityPermission = false
            error = .accessibilityPermission
            Task { [weak self] in
                guard let self, self.mediaID == id else { return }
                await self.disconnectDevice(notifying: .permissionRequired(.accessibility))
            }
            return
        }
        lastHandledControlSequence = input.sequence
        var fieldAfterAction: ControlSurface.Field?
        defer {
            if input.requestsKeyboardFocus, mediaID == id, route.isAllowed {
                keyboardFocus = fieldAfterAction.map { ConfirmedKeyboardFocus(sequence: input.sequence, field: $0) }
                let result = KeyboardFocus(sequence: input.sequence, field: fieldAfterAction?.kind)
                if mediaSession?.sendKeyboardFocus(result) != true { mediaFailed(id: id) }
            }
        }
        if let pointer = input.pointer, mediaSession?.acknowledgeDrag(pointer) != true {
            mediaFailed(id: id)
            return
        }
        if case let .clipboard(request) = input {
            let result = route.whileConnected {
                clipboardTransfer.execute(request.operation, allowed: allowClipboardSharing,
                                          busy: pointerDispatcher?.isDragging == true, automaticAllowed: allowClipboardAutomatic)
            }
            if let result, route.isAllowed,
               mediaSession?.sendClipboardResponse(ClipboardResponse(sequence: request.sequence, result: result)) != true {
                mediaFailed(id: id)
            }
            return
        }
        guard capture.hasFrame else {
            pointerDispatcher?.cancel()
            rejectUnfocusedKeyboard(input, route: route, id: id)
            return
        }
        if case .preview = input, pointerDispatcher?.isDragging == true { return }
        if let confirmedText, case .discarding = textBatch {
            respondToText(confirmedText, posted: false, route: route, id: id)
            return
        }

        if let pointer = input.pointer, pointer.captureRevision != capture.pointerRevision { return }
        let mapping = input.pointer.flatMap { _ in capture.frameMapping }
        let targetSurface: (ControlSurface, CaptureGeometry)?
        if let action = input.pointer?.action, action.reusesRecentSurface, mapping != nil, let recent = recentControlSurface,
           recent.id == id, recent.revision == capture.pointerRevision,
           ContinuousClock.now - recent.checkedAt < Self.controlSurfaceReuse {
            targetSurface = recent.value
        } else {
            targetSurface = await controlSurface(id: id, route: route, capture: capture, mapping: mapping,
                                                 action: mapping == nil ? nil : input.pointer?.action)
            if mapping != nil, let targetSurface {
                recentControlSurface = (id, capture.pointerRevision, .now, targetSurface)
            } else if mapping != nil {
                recentControlSurface = nil
            }
        }
        guard mediaID == id, route.isAllowed else { return }
        guard let (surface, geometry) = targetSurface else {
            if confirmedText == nil { pointerDispatcher?.cancel() }
            rejectUnfocusedKeyboard(input, route: route, id: id)
            return
        }
        if case let .pointer(pointer) = input {
            guard refreshingWindow == nil, let mapping else { pointerDispatcher?.cancel(); return }
            if let point = dispatchPointer(pointer, on: surface, geometry: geometry, mapping: mapping, capture: capture, route: route, id: id),
               let field = await FocusedWindow.focusAfterClick(at: point) {
                fieldAfterAction = surface.focusedField(bounds: geometry.bounds, matching: field)
            }
            return
        }
        if case let .key(key) = input {
            let unrestricted = surface.allowsKeyWithoutWindow(displayCount: NSScreen.screens.count)
            let target = unrestricted && !input.requestsKeyboardFocus ? nil : surface.keyboardTarget(isKey: true, bounds: geometry.bounds)
            guard unrestricted || target != nil else {
                pointerDispatcher?.cancel()
                rejectUnfocusedKeyboard(input, route: route, id: id)
                return
            }
            let previous = input.requestsKeyboardFocus ? target.flatMap { FocusedWindow.focusedField(in: $0.element) } : nil
            if dispatchKey(key, sheet: unrestricted ? nil : target?.sheetOwner, geometry: geometry, route: route),
               let previous, let field = await FocusedWindow.focusAfterTab(from: previous) {
                fieldAfterAction = surface.focusedField(bounds: geometry.bounds, matching: field)
            }
            return
        }
        guard let target = surface.keyboardTarget(isKey: false, bounds: geometry.bounds) else {
            rejectUnfocusedKeyboard(input, route: route, id: id)
            return
        }
        switch input {
        case let .preview(preview):
            if let field = FocusedWindow.focusedField(in: target.element),
               acceptsFocus(preview.focus, window: target.element, field: field),
               textBatch.track(preview, window: target.element, field: field),
               FocusedWindow.keyboardField(field, in: target.element) == .text, route.isAllowed {
                mediaSession?.confirmKeyboardPreview(preview)
            }
        case let .text(text):
            let posted = route.whileConnected {
                let field = FocusedWindow.focusedField(in: target.element)
                guard acceptsFocus(text.focus, window: target.element, field: field),
                      textBatch.accepts(text, window: target.element, field: field) else { return false }
                return FocusedWindow.sendText(text.text, in: target.element, field: field, sheet: target.resolvedSheet) {
                    keyboardDispatcher?.send(text, captureRevision: geometry.revision) == true
                }
            }
            if let posted { respondToText(text, posted: posted, route: route, id: id) }
        case .pointer, .clipboard, .key: break
        }
    }

    private func acceptsFocus(_ reference: UInt64?, window: AXUIElement, field: AXUIElement?) -> Bool {
        guard let reference else { return true }
        return keyboardFocus?.matches(reference, window: window, element: field) == true
    }

    private func dispatchKey(_ key: KeyboardKey, sheet: AXUIElement?, geometry: CaptureGeometry, route: MediaSessionGate) -> Bool {
        let posted = route.whileConnected {
            let post: ((CGEvent) -> Void)?
            if let sheet {
                let displayBounds = controlApplication == nil ? nil : geometry.bounds
                guard FocusedWindow.hasFocusedSheet(of: sheet, displayBounds: displayBounds) else { return false }
                // 保存パネルは別プロセスで動くため、macOSにキーの配送を任せる。
                post = { $0.post(tap: .cghidEventTap) }
            } else {
                post = nil
            }
            return keyboardDispatcher?.send(key, captureRevision: geometry.revision, post: post) == true
        }
        if posted == false, route.isAllowed { mediaSession?.notifyInputBlocked(.keyboardKey) }
        return posted == true
    }

    private func dispatchPointer(_ pointer: PointerInput, on surface: ControlSurface, geometry: CaptureGeometry,
                                 mapping: CaptureFrameMapping, capture: DisplayCapture, route: MediaSessionGate, id: UUID) -> CGPoint? {
        guard let dispatcher = pointerDispatcher else { return nil }
        guard let event = dispatcher.resolve(pointer, geometry: geometry, mapping: mapping) else {
            switch pointer.action {
            case .drag(.move), .drag(.end): dispatcher.cancel()
            default: break
            }
            return nil
        }
        let access = surface.access(at: event.point, for: pointer.action, mapping: mapping)
        guard access == .allowed, pointer.captureRevision == capture.pointerRevision,
              capture.frameMapping?.hasSameCoordinates(as: mapping) == true else {
            dispatcher.cancel()
            if access == .covered, route.isAllowed { mediaSession?.notifyInputBlocked(.pointerClick) }
            return nil
        }
        let posted = route.whileConnected { dispatcher.send(event) }
        if posted == true, case .click(.left, _) = pointer.action {
            return event.point
        }
        if case .drag = pointer.action, posted != true {
            dispatcher.cancel()
            if !route.captureEnded { mediaFailed(id: id) }
        }
        return nil
    }

    private func rejectUnfocusedKeyboard(_ input: ControlInput, route: MediaSessionGate, id: UUID) {
        if case let .text(text) = input {
            respondToText(text, posted: false, route: route, id: id)
        } else if case .key = input, route.isAllowed {
            mediaSession?.notifyInputBlocked(.keyboardKey)
        }
    }

    private func respondToText(_ text: KeyboardText, posted: Bool, route: MediaSessionGate, id: UUID) {
        guard route.isAllowed else { return }
        // フォーカスが戻っても、途中で拒否した入力の残りは送らない。
        if !posted { textBatch.reject(text) }
        let result = KeyboardTextResult(sequence: text.sequence, status: posted ? .posted : .rejected)
        if mediaSession?.sendTextResult(result) != true, !route.captureEnded { mediaFailed(id: id) }
    }

    private func stopMediaForSwitch(connection: UUID) async {
        guard let server, connectedSession == connection else {
            await server?.disconnect(sessionID: connection)
            return
        }
        if mediaConnection == connection { await stopMedia(.switchTarget)?.value }
        else { await mediaCleanup?.value }
        guard self.server === server, connectedSession == connection, await server.isActive(sessionID: connection) else { return }
        do { try await server.sendMediaStopped(sessionID: connection) }
        catch { await server.disconnect(sessionID: connection) }
    }

    private enum MediaStop { case finish, connectionLost, switchTarget, refreshWindow }

    @discardableResult
    private func stopMedia(_ reason: MediaStop = .finish) -> Task<Void, Never>? {
        let refreshing = reason == .refreshWindow
        let preserveControl = reason != .finish
        let wasControl = mediaTarget?.isControl == true
        let stoppedID = UUID()
        mediaID = stoppedID
        if !refreshing { mediaConnection = nil }
        mediaTarget = nil
        if reason != .connectionLost { manuallyResizedWindow = nil }
        if wasControl && !preserveControl { allowClipboardSharing = false }
        pointerDispatcher?.close()
        keyboardDispatcher?.close()
        pointerDispatcher = nil
        keyboardDispatcher = nil
        lastHandledControlSequence = 0
        controlTask?.cancel()
        controlTask = nil
        keyboardFieldWatch?.cancel()
        keyboardFieldWatch = nil
        keyboardFocus = nil
        textBatch = .idle
        clipboardTransfer.reset()
        captureDisplay = nil
        captureInvalidated = false
        applicationWindowWatch?.cancel()
        applicationWindowWatch = nil
        controlWindow = nil
        windowRefreshNotice?.cancel()
        windowRefreshNotice = nil
        if !refreshing { refreshingWindow = nil }
        controlApplication = nil
        let resize = refreshing ? nil : windowResize
        if !refreshing { windowResize = nil }
        let previousTask = mediaTask
        previousTask?.cancel()
        mediaTask = nil
        let previousAudioUpdate = audioUpdate
        previousAudioUpdate?.cancel()
        audioUpdate = nil
        mediaGate?.close()
        mediaGate = nil
        sharingScreen = false
        controllingScreen = false
        sharingWindow = false
        sharingApplication = false
        sharingDisplayName = nil
        mediaSession?.close()
        mediaSession = nil
        sleepActivity?.end()
        sleepActivity = nil
        let current = capture
        capture = nil
        if !preserveControl { resetAudioSharing() }
        let priorCleanup = mediaCleanup
        if previousTask != nil || current != nil || resize != nil {
            let cleanup = Task {
                await priorCleanup?.value
                await previousTask?.value
                await previousAudioUpdate?.value
                // 映像と入力は停止済みなので、収録の終了エラーが出ても接続を続けられる。
                try? await current?.stop()
                if let resize {
                    switch resize.restore() {
                    case .finished: break
                    case let .changed(window):
                        if reason == .connectionLost && mediaID == stoppedID { manuallyResizedWindow = window }
                    case .retry:
                        pendingRestores[resize.target.id] = resize
                    }
                }
            }
            mediaCleanup = cleanup
            return cleanup
        }
        return priorCleanup
    }

    private static func format(_ data: Data, separator: String) -> String {
        data.map { String(format: "%02X", $0) }.joined(separator: separator)
    }

}

private extension PointerInput.Action {
    // クリックやドラッグの開始は重なりを毎回確かめる。移動とドラッグ中の位置は開始時の座標系で送る。
    var reusesRecentSurface: Bool {
        switch self {
        case .move, .drag(.move), .drag(.end): true
        case .click, .scroll, .drag(.begin): false
        }
    }
}

private extension MediaTarget {
    // 名前やバンドルIDを含めず、対象の種類だけを記録する。
    var diagnosticKind: String {
        switch self {
        case .mainDisplay: "mainDisplay"
        case .mainDisplayControl: "mainDisplayControl"
        case .display: "display"
        case .displayControl: "displayControl"
        case .application: "application"
        case .applicationControl: "applicationControl"
        case .window: "window"
        case .windowControl: "windowControl"
        }
    }
}
