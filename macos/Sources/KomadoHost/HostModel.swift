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
    case identityMissing = "先にこのMacの確認情報を作成してください。"
    case pairingReset = "ペアリングをリセットできませんでした。キーチェーンが使用できることを確認して、もう一度お試しください。"
    case identityReset = "端末の登録は解除されましたが、このMacの確認情報を更新できませんでした。キーチェーンを確認し、設定からペアリングをもう一度リセットしてください。"
    case invitation = "ペアリング情報を作成できませんでした。"
    case deviceRemoval = "端末を削除できませんでした。"
    case sessionInactive = "共有するには、Komadoを起動したユーザーに戻り、必要ならMacのロックを解除してください。"
    case capture = "画面転送を開始または継続できませんでした。接続と画面収録の許可を確認してください。"
}

@MainActor
final class HostModel: ObservableObject {
    @Published private(set) var fingerprint: String?
    @Published private(set) var devices: [PairedDevice] = []
    @Published private(set) var identityError = false
    @Published private(set) var devicesError = false
    @Published private(set) var hasInvalidDevices = false
    enum ListenerState: Equatable {
        case stopped, starting, waitingForNetwork, failed, ready([PairingEndpoint])

        mutating func update(endpoints: [PairingEndpoint], failed: Bool) {
            guard self != .waitingForNetwork, self != .stopped else { return }
            if !endpoints.isEmpty { self = .ready(endpoints) }
            else { self = failed ? .failed : .starting }
        }
    }

    @Published private(set) var listenerState: ListenerState = .stopped {
        didSet { updateWaitingSleepActivity() }
    }
    @Published private(set) var restoreListening: Bool
    @Published private(set) var connectionsThrottled = false
    @Published private(set) var busy = false
    var running: Bool { server != nil }
    var waitingForNetwork: Bool { listenerState == .waitingForNetwork }
    var pairingEndpoints: [PairingEndpoint] {
        if case let .ready(endpoints) = listenerState { return endpoints }
        return []
    }
    var ready: Bool { !pairingEndpoints.isEmpty }
    var canRetryListening: Bool { restoreListening && listenerState == .failed }
    @Published private(set) var connectedDevice: PairedDevice?
    @Published private(set) var sharingScreen = false
    @Published private(set) var sharingWindow = false
    @Published private(set) var sharingApplication = false
    @Published private(set) var controllingScreen = false
    @Published private(set) var sharingDisplayName: String?
    @Published private(set) var networkReady = false
    @Published private(set) var invitation: String?
    @Published private(set) var pairingSession: UUID?
    @Published private(set) var error: HostError?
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
    private let accessibilityStatus: () -> Bool
    private let accessibilityPrompt: () -> Void
    private let consoleStatus: () -> Bool
    private let identityStore: HostTLSIdentityStore
    private let registry: PairedDeviceRegistry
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
    private var controlWindow: WindowControlSafety?
    private var refreshingWindow: ControlWindowSnapshot?
    private var windowRefreshNotice: Task<Void, Never>?
    private var controlApplication: (id: Int32, bundleIdentifier: String)?
    private var pointerDispatcher: PointerClickDispatcher?
    private var textDispatcher: KeyboardTextDispatcher?
    private var keyDispatcher: KeyboardKeyDispatcher?
    private var scrollDispatcher: PointerScrollDispatcher?
    private var dragDispatcher: PointerDragDispatcher?
    private var moveDispatcher: PointerMoveDispatcher?
    private var lastHandledControlSequence: UInt64 = 0
    private var textBatch = KeyboardTextBatch.idle
    private let clipboardTransfer: ClipboardTransfer
    private var sleepActivity: IdleSleepActivity?
    private var waitingSleepActivity: IdleSleepActivity?
    private static let port: NWEndpoint.Port = 48365
    private static let keepAwakeKey = "keepAwakeWhileListening"
    private static let resumeDeviceKey = "resumeDeviceID"
    private static let restoreListeningKey = "restoreListening"
    private static let captureResolutionKey = "captureResolution"
    private static let captureFrameRateKey = "captureFrameRate"

    convenience init() {
        self.init(identityStore: HostTLSIdentityStore(), registry: PairedDeviceRegistry(),
                  pairing: PairingCoordinator(), authentication: DeviceAuthenticationCoordinator())
    }

    init(identityStore: HostTLSIdentityStore, registry: PairedDeviceRegistry,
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
        self.identityStore = identityStore
        self.registry = registry
        self.pairing = pairing
        self.authentication = authentication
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

    func refresh() {
        refreshPermissions()
        do {
            fingerprint = try identityStore.load().map { Self.format($0.fingerprintSHA256, separator: ":") }
            identityError = false
        } catch {
            fingerprint = nil
            identityError = true
        }
        do {
            let snapshot = try registry.load()
            devices = snapshot.devices
            hasInvalidDevices = snapshot.hasInvalidDevices
            devicesError = false
        } catch {
            devices = []
            hasInvalidDevices = false
            devicesError = true
        }
        if fingerprint == nil && (!devices.isEmpty || devicesError || hasInvalidDevices) { identityError = true }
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

    func createIdentity() {
        guard !busy else { return }
        do {
            guard try registry.load().isEmpty else { identityError = true; return }
            let identity = try identityStore.create()
            fingerprint = Self.format(identity.fingerprintSHA256, separator: ":")
            identityError = false
        } catch {
            identityError = true
        }
    }

    func resetPairing() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        await stop()
        defer { refresh() }
        do { try registry.removeAll() }
        catch { self.error = .pairingReset; return }
        do {
            _ = try identityStore.replace()
            error = nil
        } catch {
            self.error = .identityReset
        }
    }

    func start() async {
        guard !busy, !running || canRetryListening else { return }
        busy = true
        defer { busy = false }
        if let server {
            await updateListeners(on: server)
            return
        }
        error = nil
        do {
            guard let identity = try identityStore.load() else {
                error = .identityMissing
                return
            }
            restoreListening = true
            settings.set(true, forKey: Self.restoreListeningKey)
            listenerState = .starting
            let selected = try selectBindings()
            guard !selected.isEmpty else {
                listenerState = .waitingForNetwork
                return
            }
            let run = UUID()
            let newServer = try SignalingServer.create(identity: identity, bindings: selected, port: Self.port,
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
            server = nil
            if listenerState == .starting { listenerState = .failed }
            else { identityError = true }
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
        listenerState = .stopped
        mediaPreparationID = nil
        resumeDeviceID = nil
        settings.removeObject(forKey: Self.resumeDeviceKey)
        let peer = mediaSession
        peer?.audioCapture.setEnabled(false)
        mediaSession = nil
        let cleanup = stopMedia()
        allowClipboardSharing = false
        let current = server
        await current?.setResumeDeviceID(nil)
        generation = UUID()
        server = nil
        connectionsThrottled = false
        connectedDevice = nil
        connectedSession = nil
        invalidateInvitation()
        if let current { await current.stop(notifying: .sessionEnded(.hostStopped)) }
        peer?.close()
        await cleanup?.value
        if let invitationCleanup { await invitationCleanup.value }
        refresh()
    }

    func disconnectDevice(notifying notice: SignalMessage = .sessionEnded(.hostStopped)) async {
        guard let connection = connectedSession, let current = server else { return }
        await endDeviceConnection(connection, server: current, notifying: notice).value
    }

    @discardableResult
    private func endDeviceConnection(_ connection: UUID, server: SignalingServer, notifying notice: SignalMessage) -> Task<Void, Never> {
        resumeDeviceID = nil
        settings.removeObject(forKey: Self.resumeDeviceKey)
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
        running && ready && !connectionsThrottled && !busy && connectedDevice == nil && pairingSession == nil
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
              running && ready && !connectionsThrottled && connectedDevice == nil else { return }
        do {
            let token = try await pairing.issueInvitation { @MainActor [weak self] session in
                guard let self, self.invitationGeneration == invitationID else { return }
                self.invitationExpiry?.cancel()
                self.invitation = nil
                self.pairingSession = session
            }
            guard generation == current, invitationGeneration == invitationID, running else {
                try? await pairing.cancelInvitation()
                return
            }
            invitation = Self.format(token, separator: "")
            invitationExpiry = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(120)) } catch { return }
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
        refresh()
    }

    func remove(_ device: PairedDevice) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        if connectedDevice?.id == device.id { stopMedia() }
        if resumeDeviceID == device.id {
            resumeDeviceID = nil
            settings.removeObject(forKey: Self.resumeDeviceKey)
            await server?.setResumeDeviceID(nil)
        }
        do {
            if let server { _ = try await server.removeDevice(id: device.id) }
            else { _ = try await authentication.removeDevice(id: device.id) }
            if error == .deviceRemoval { error = nil }
            refresh()
        } catch {
            self.error = .deviceRemoval
        }
    }

    private func networkChanged(_ current: [NWInterface]) async {
        interfaces = current
        networkReady = true
        if !running && restoreListening && !busy {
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
        case let .authenticated(id, device):
            connectedSession = id
            connectedDevice = device
            invalidateInvitation()
            refresh()
        case let .mediaRequested(id, device, target, resuming):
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
                refresh()
            }
            if mediaConnection == id { stopMedia(.connectionLost) }
            if connectedSession == id {
                mediaPreparationID = nil
                refreshingWindow = nil
                allowClipboardSharing = false
                resetAudioSharing()
                connectedSession = nil
                connectedDevice = nil
            }
        case let .connectionThrottlingChanged(active): connectionsThrottled = active
        case .stopped:
            mediaPreparationID = nil
            server = nil
            listenerState = .stopped
            connectionsThrottled = false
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
           let target = content.windows.first(where: { WindowCatalog.matches(window: $0, info: selection.info, processID: selection.processID) }) {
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
        let (updates, changes) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let monitor = WindowChangeMonitor(processID: processID) { changes.yield() }
        monitor.start()
        changes.yield()
        let ready = Task {
            for await _ in updates {
                guard !Task.isCancelled, sessionActive,
                      NSRunningApplication(processIdentifier: processID)?.isTerminated == false,
                      let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false)
                else { return }
                if (try? await WindowCatalog.shareableWindows(for: processID, among: content.windows).isEmpty) == false { return }
            }
        }
        let deadline = Task {
            do { try await Task.sleep(for: .seconds(3)) } catch { return }
            ready.cancel()
        }
        defer {
            deadline.cancel()
            monitor.stop()
            changes.finish()
        }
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
                      case let .windowControl(info, pid, nil) = target,
                      info.id == window.target.id, pid == window.target.processID else {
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
        if !target.isControl { allowClipboardSharing = false }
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
           case let .windowControl(info, processID, _) = target,
           resized.id == info.id, resized.processID == processID {
            // サイズ変更の通知が届く前に切断すると、端末は以前の調整サイズを再送する。
            mediaTarget = .windowControl(info: info, processID: processID, size: nil)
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
            let onControl: (@Sendable (ControlInput) -> Void)?
            if target.isControl {
                onControl = { @Sendable [weak self] input in
                    DispatchQueue.main.async { [weak self] in self?.receiveControl(input, id: id) }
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
                        _ = NSRunningApplication(processIdentifier: application.processID)?.activate(options: [])
                    }
                    captured = try await DisplayCapture.start(application: application, display: display, source: session.videoSource,
                                                              route: route, limits: limits,
                                                              audio: session.audioCapture, onStopped: onStopped)
                case let .window(info, processID), let .windowControl(info, processID, _):
                    guard var window = content.windows.first(where: {
                        WindowCatalog.matches(window: $0, info: info, processID: processID)
                    }), let application = window.owningApplication else {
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
                        guard let visible = visibleWindow else {
                            throw DisplayCapture.CaptureError.targetUnavailable
                        }
                        guard self.mediaID == id, !Task.isCancelled else { return }
                        window = visible
                        if case let .windowControl(_, _, size?) = target, self.pendingRestores[info.id] == nil,
                           let resize = WindowResize.start(target: ControlWindowSnapshot(id: info.id, processID: processID, bounds: visible.frame),
                                                          desired: size) {
                            self.windowResize = resize
                            let updated = try await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: true)
                            guard self.mediaID == id, !Task.isCancelled else { return }
                            guard let resized = updated.windows.first(where: { WindowCatalog.matches(window: $0, info: info, processID: processID) }) else {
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
                    self.sharingDisplayName = "\(info.application) — \(info.title)"
                    self.selectAudioSource(.application(processID: processID, bundleIdentifier: application.bundleIdentifier))
                    self.sharingWindow = true
                    self.sharingApplication = false
                    self.sharingScreen = true
                    captured = try await DisplayCapture.start(window: window, displays: content.displays, source: session.videoSource, route: route,
                                                              limits: limits, audio: session.audioCapture, onLayoutChanged: { [weak self] in
                        Task { @MainActor in
                            guard let self, self.mediaID == id, !self.captureInvalidated else { return }
                            if let window = self.controlWindow,
                               let windows = ControlWindowSnapshot.onScreen(), let current = window.currentTarget(in: windows),
                               current.bounds.size != window.target.bounds.size || self.capture?.needsNewWindowMapping == true {
                                self.scheduleWindowRefresh(current, id: id)
                            } else if self.windowCaptureNeedsRefresh() {
                                await self.invalidateCapture(id: id, notifying: .captureChanged)
                            }
                        }
                    }, onStopped: onStopped)
                }
                guard self.mediaID == id, !Task.isCancelled, !self.captureInvalidated else { try? await captured.stop(); return }
                self.capture = captured
                if target.isControl {
                    let keyboardProcessID = self.controlWindow?.target.processID ?? self.controlApplication?.id
                    // プロセスを指定しても、送信後に同じアプリ内でキーウインドウが変わると入力先も変わり得る。
                    let postKey: (CGEvent) -> Void = { event in
                        if let keyboardProcessID { event.postToPid(keyboardProcessID) }
                        else { event.post(tap: .cghidEventTap) }
                    }
                    self.pointerDispatcher = PointerClickDispatcher()
                    self.textDispatcher = KeyboardTextDispatcher(post: postKey)
                    self.keyDispatcher = KeyboardKeyDispatcher(post: postKey)
                    self.scrollDispatcher = PointerScrollDispatcher()
                    self.dragDispatcher = PointerDragDispatcher()
                    self.moveDispatcher = PointerMoveDispatcher()
                    self.controllingScreen = true
                }
                self.updateAudioCapture()
                self.error = nil
                self.sleepActivity = IdleSleepActivity()
                try session.announceCapture(revision: 1)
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

    private func watchSharedApplication(processID: Int32, id: UUID) {
        let (updates, changes) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let observer = WindowChangeMonitor(processID: processID) { changes.yield() }
        observer.start()
        changes.yield()
        applicationWindowWatch = Task { [weak self] in
            // アクセシビリティ権限がない場合や、アプリが通知を送らない場合もウインドウを確認する。
            let reconciliation = Task {
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(1)) } catch { return }
                    changes.yield()
                }
            }
            defer {
                reconciliation.cancel()
                observer.stop()
            }
            for await _ in updates {
                guard let self, !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return }
                guard let content = try? await ShareableContentQuery.content(excludingDesktopWindows: true, onScreenWindowsOnly: false) else { continue }
                guard !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return }
                guard let windows = try? await WindowCatalog.shareableWindows(for: processID, among: content.windows) else { continue }
                guard !Task.isCancelled, self.mediaID == id, !self.captureInvalidated else { return }
                let display = self.applicationDisplay(for: processID, windows: windows, displays: content.displays)
                if display != self.captureDisplay {
                    self.applicationWindowWatch = nil
                    await self.invalidateCapture(id: id, notifying: display == nil ? .targetUnavailable : .captureChanged)
                    return
                }
            }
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
            switch mediaTarget {
            case let .window(info, processID), let .windowControl(info, processID, _):
                if let windows = CGWindowListCopyWindowInfo([.optionAll, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]],
                   !windows.contains(where: {
                       ($0[kCGWindowNumber as String] as? NSNumber)?.uint32Value == info.id &&
                           ($0[kCGWindowOwnerPID as String] as? NSNumber)?.int32Value == processID
                   }) {
                    await invalidateCapture(id: id, notifying: .targetUnavailable)
                    return
                }
            default: break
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

    private func windowCaptureNeedsRefresh() -> Bool {
        guard let capture else { return false }
        switch mediaTarget {
        case let .window(info, processID), let .windowControl(info, processID, _):
            guard let window = ControlWindowSnapshot.window(withID: info.id), window.processID == processID else { return false }
            return capture.needsRefreshForWindowScale(at: window.bounds)
        default: return false
        }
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
        dragDispatcher?.close()
        keyDispatcher?.close()
        mediaSession?.audioCapture.setEnabled(false)
        do { try await server.sendCaptureNotice(message, sessionID: connection) }
        catch { mediaFailed(id: id, reason: .connection) }
    }

    private func scheduleWindowRefresh(_ current: ControlWindowSnapshot, id: UUID) {
        guard refreshingWindow?.bounds.size != current.bounds.size, let connection = mediaConnection, let server else { return }
        if dragDispatcher?.isDragging == true { dragDispatcher?.close() }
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
        if let audioSource, audioSource != source { resetAudioSharing() }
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
        guard let connection = connectedSession else { screenMonitor = nil; return }
        let id = mediaID, route = mediaGate
        screenMonitor = ScreenEnvironmentMonitor { [weak self] change in
            if change == .displayUnavailable || change == .inactiveSession { route?.close() }
            Task { @MainActor [weak self] in
                guard let self, self.connectedSession == connection else { return }
                switch change {
                case .inactiveSession: self.stopInactiveSession(id: self.mediaID)
                case .displayUnavailable: if route != nil { self.mediaFailed(id: id) }
                case .configurationChanged: if route != nil { await self.screenConfigurationChanged(id: id) }
                case .activeSpaceChanged:
                    guard self.mediaID == id, !self.captureInvalidated else { return }
                    do { try await self.capture?.refreshWindowSpace() }
                    catch { await self.screenConfigurationChanged(id: id, stopped: .failed) }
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

    private func receiveControl(_ input: ControlInput, id: UUID) {
        guard mediaID == id, let route = mediaGate, !route.captureEnded else { return }
        let confirmedText: KeyboardText?
        if case let .text(value) = input { confirmedText = value } else { confirmedText = nil }
        guard mediaTarget?.isControl == true,
              sharingScreen, sessionActive,
              let capture,
              input.sequence > lastHandledControlSequence else {
            if mediaID == id, confirmedText != nil || dragDispatcher?.isDragging == true { mediaFailed(id: id) }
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
        if case .preview = input, dragDispatcher?.isDragging == true { return }
        if case let .clipboard(request) = input {
            var delivered = false
            route.whileConnected {
                lastHandledControlSequence = request.sequence
                let result = clipboardTransfer.execute(request.operation, allowed: allowClipboardSharing,
                                                       busy: dragDispatcher?.isDragging == true,
                                                       automaticAllowed: allowClipboardAutomatic)
                delivered = mediaSession?.sendClipboardResponse(ClipboardResponse(sequence: request.sequence, result: result)) == true
            }
            if !delivered, !route.captureEnded { mediaFailed(id: id) }
            return
        }
        let coordinate = input.pointerCoordinate
        let mapping = coordinate.flatMap { _ in capture.frameMapping }
        let missingMapping = coordinate != nil && mapping == nil
        if missingMapping { dragDispatcher?.cancel() }
        if case let .drag(drag) = input {
            if drag.phase != .begin, dragDispatcher?.isDragging != true { return }
        } else if coordinate != nil, dragDispatcher?.isDragging == true {
            // 別のクリックの押下と解放をドラッグ中のボタンに混ぜない。
            return
        }
        if let confirmedText, case .discarding = textBatch {
            rejectText(confirmedText, route: route, id: id)
            return
        }
        let geometry: CaptureGeometry
        var textWindow: (element: AXUIElement, resolvedSheet: Bool)?
        var sheetWindow: AXUIElement?
        if let window = controlWindow {
            guard let windows = ControlWindowSnapshot.onScreen() else {
                if let confirmedText { rejectText(confirmedText, route: route, id: id) }
                else { dragDispatcher?.cancel() }
                return
            }
            guard let current = window.currentTarget(in: windows) else {
                route.endCapture()
                Task { [weak self] in await self?.invalidateCapture(id: id, notifying: .targetUnavailable) }
                return
            }
            if current.bounds.size != window.target.bounds.size || capture.needsNewWindowMapping { scheduleWindowRefresh(current, id: id) }
            if refreshingWindow != nil, coordinate != nil { return }
            let bounds: CGRect?
            if let mapping { bounds = window.captureBounds(for: current, mapping: mapping, windows: windows) }
            else { bounds = current.bounds }
            guard let bounds, let candidate = CaptureGeometry(revision: 1, bounds: bounds) else {
                dragDispatcher?.cancel()
                return
            }
            if case let .drag(drag) = input, let dispatcher = dragDispatcher {
                geometry = dispatcher.geometry(for: drag, current: candidate)
            } else {
                geometry = candidate
            }
            let allowed: Bool
            switch input {
            case .text, .preview, .key:
                if let focused = FocusedWindow.snapshot(resolveAttachedSheet: true, resolveMenu: input.isKey) {
                    allowed = window.matchesFocusedWindow(focusedProcessID: focused.processID,
                                                           focusedBounds: focused.bounds, focusedElement: focused.element, windows: windows)
                    if allowed, input.needsTextField { textWindow = (focused.element, focused.resolvedSheet) }
                    if allowed, focused.resolvedSheet { sheetWindow = focused.element }
                } else { allowed = false }
            case .click, .scroll, .drag, .move:
                if let coordinate, let mapping,
                   let normalized = mapping.normalizedContentPoint(x: Double(coordinate.x) / 1_000_000,
                                                                    y: Double(coordinate.y) / 1_000_000),
                   let point = geometry.point(x: normalized.x, y: normalized.y, captureRevision: input.captureRevision) {
                    let hit = ControlWindowSnapshot.at(point)
                    if window.permits(point: point, hit: hit, windows: windows) {
                        allowed = true
                    } else if mapping.sourceSize != nil, hit?.processID == current.processID,
                              let owner = FocusedWindow.overlayOwner(at: point, processID: current.processID) {
                        allowed = window.matchesFocusedWindow(focusedProcessID: current.processID, focusedBounds: owner.bounds,
                                                               focusedElement: owner.element, windows: windows)
                    } else { allowed = false }
                    if !allowed, case .click = input, let hit, hit.id != current.id, current.bounds.contains(point) {
                        route.whileConnected { mediaSession?.notifyInputBlocked(.pointerClick) }
                    }
                } else { allowed = false }
            case .clipboard: allowed = false
            }
            guard allowed else {
                rejectUnfocusedKeyboard(input, route: route, id: id)
                if confirmedText == nil { dragDispatcher?.cancel() }
                return
            }
        } else {
            guard let display = captureDisplay, CGDisplayIsActive(display.id) != 0,
                  CGDisplayBounds(display.id) == display.bounds, CGDisplayRotation(display.id) == display.rotation,
                  let candidate = CaptureGeometry(revision: 1, bounds: display.bounds) else {
                Task { await screenConfigurationChanged(id: id) }
                return
            }
            let bounds = display.bounds
            geometry = candidate
            if let application = controlApplication {
                guard let running = NSRunningApplication(processIdentifier: application.id), !running.isTerminated,
                      (running.bundleIdentifier ?? "") == application.bundleIdentifier else {
                    route.endCapture()
                    Task { [weak self] in await self?.invalidateCapture(id: id, notifying: .targetUnavailable) }
                    return
                }
                let allowed: Bool
                let safety = ApplicationControlSafety(processID: application.id)
                switch input {
                case .text, .preview, .key:
                    if let focused = FocusedWindow.snapshot(resolveAttachedSheet: input.needsTextField, resolveMenu: input.isKey) {
                        allowed = safety.permitsKeyboard(focusedProcessID: focused.processID, focusedBounds: focused.bounds, displayBounds: bounds)
                        if allowed {
                            if input.needsTextField {
                                textWindow = (focused.element, focused.resolvedSheet)
                            } else if let owner = FocusedWindow.windowOwningSheet(focused.element), !CFEqual(owner, focused.element) {
                                sheetWindow = owner
                            }
                        }
                    } else { allowed = false }
                case .click, .scroll, .drag, .move:
                    if let coordinate, let mapping,
                       let normalized = mapping.normalizedContentPoint(x: Double(coordinate.x) / 1_000_000,
                                                                        y: Double(coordinate.y) / 1_000_000),
                       let point = geometry.point(x: normalized.x, y: normalized.y, captureRevision: input.captureRevision) {
                        allowed = FocusedWindow.processID(at: point).map { safety.permits(hitProcessID: $0) } ?? false
                        if !allowed, case .click = input, let hit = ControlWindowSnapshot.at(point),
                           let windows = ControlWindowSnapshot.onScreen(), safety.isCovered(at: point, by: hit, windows: windows) {
                            route.whileConnected { mediaSession?.notifyInputBlocked(.pointerClick) }
                        }
                    } else { allowed = false }
                case .clipboard: allowed = false
                }
                guard allowed else {
                    rejectUnfocusedKeyboard(input, route: route, id: id)
                    if confirmedText == nil { dragDispatcher?.cancel() }
                    return
                }
            } else if input.needsTextField || input.isKey {
                guard let focused = FocusedWindow.snapshot(resolveAttachedSheet: input.needsTextField, resolveMenu: input.isKey),
                      bounds.contains(CGPoint(x: focused.bounds.midX, y: focused.bounds.midY)) else {
                    rejectUnfocusedKeyboard(input, route: route, id: id)
                    return
                }
                if input.needsTextField { textWindow = (focused.element, focused.resolvedSheet) }
            }
        }
        // 座標情報が欠けていても、共有先の消失は先に処理する。
        guard !missingMapping, coordinate == nil || capture.frameMapping == mapping else { dragDispatcher?.cancel(); return }
        var invalidDrag = false
        var executed = false
        var textPosted = false
        var textInserted: Bool?
        route.whileConnected {
            executed = true
            lastHandledControlSequence = input.sequence
            switch (input, mapping) {
            case let (.click(click), mapping?): _ = pointerDispatcher?.click(click, geometry: geometry, mapping: mapping, sessionAllowed: true)
            case let (.preview(preview), _):
                if let textWindow, FocusedWindow.allowsKeyboardPreview(in: textWindow.element) {
                    mediaSession?.confirmKeyboardPreview(preview)
                }
            case let (.text(text), _):
                guard let textWindow else { textInserted = false; break }
                let field = FocusedWindow.focusedField(in: textWindow.element)
                guard textBatch.accepts(text, window: textWindow.element, field: field) else { textInserted = false; break }
                let inserted = FocusedWindow.replaceSelectedText(text.text, of: textWindow.element, field: field,
                                                                sheetOnly: controlWindow == nil || textWindow.resolvedSheet)
                textInserted = textWindow.resolvedSheet ? (inserted ?? false) : inserted
                textPosted = textInserted ?? (textDispatcher?.send(text, captureRevision: geometry.revision, sessionAllowed: true) == true)
            case let (.key(key), _):
                let post: ((CGEvent) -> Void)?
                if let sheetWindow {
                    let displayBounds = controlApplication == nil ? nil : geometry.bounds
                    guard FocusedWindow.hasFocusedSheet(of: sheetWindow, displayBounds: displayBounds) else {
                        mediaSession?.notifyInputBlocked(.keyboardKey)
                        break
                    }
                    // 保存パネルは別プロセスで動くため、macOSにキーの配送を任せる。
                    post = { $0.post(tap: .cghidEventTap) }
                } else {
                    post = nil
                }
                _ = keyDispatcher?.send(key, captureRevision: geometry.revision, sessionAllowed: true, post: post)
            case let (.scroll(scroll), mapping?): _ = scrollDispatcher?.send(scroll, geometry: geometry, mapping: mapping, sessionAllowed: true)
            case let (.drag(drag), mapping?): invalidDrag = dragDispatcher?.send(drag, geometry: geometry, mapping: mapping, sessionAllowed: true) != true
            case let (.move(move), mapping?): _ = moveDispatcher?.send(move, geometry: geometry, mapping: mapping, sessionAllowed: true)
            default: break
            }
        }
        if !executed, route.captureEnded { return }
        if let confirmedText, textInserted == false {
            rejectText(confirmedText, route: route, id: id)
            return
        }
        if let confirmedText, (!executed || !textPosted ||
                              mediaSession?.sendTextResult(.init(sequence: confirmedText.sequence, status: .posted)) != true) {
            mediaFailed(id: id)
            return
        }
        if invalidDrag || (!executed && dragDispatcher?.isDragging == true) { mediaFailed(id: id) }
    }

    private func rejectUnfocusedKeyboard(_ input: ControlInput, route: MediaSessionGate, id: UUID) {
        if case let .text(text) = input {
            rejectText(text, route: route, id: id)
        } else if case .key = input {
            route.whileConnected { mediaSession?.notifyInputBlocked(.keyboardKey) }
        }
    }

    private func rejectText(_ text: KeyboardText, route: MediaSessionGate, id: UUID) {
        var sent = false
        route.whileConnected {
            // フォーカスが戻っても、途中で拒否した入力の残りは送らない。
            textBatch = text.isLastChunk ? .idle : .discarding
            lastHandledControlSequence = text.sequence
            sent = mediaSession?.sendTextResult(.init(sequence: text.sequence, status: .rejected)) == true
        }
        if !sent, !route.captureEnded { mediaFailed(id: id) }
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
        let preserveControl = reason == .switchTarget || refreshing
        let wasControl = mediaTarget?.isControl == true
        let stoppedID = UUID()
        mediaID = stoppedID
        if !refreshing { mediaConnection = nil }
        mediaTarget = nil
        if reason != .connectionLost { manuallyResizedWindow = nil }
        if wasControl && !preserveControl { allowClipboardSharing = false }
        pointerDispatcher?.close()
        textDispatcher?.close()
        keyDispatcher?.close()
        scrollDispatcher?.close()
        dragDispatcher?.close()
        moveDispatcher?.close()
        pointerDispatcher = nil
        textDispatcher = nil
        keyDispatcher = nil
        scrollDispatcher = nil
        dragDispatcher = nil
        moveDispatcher = nil
        lastHandledControlSequence = 0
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
