import CoreGraphics
import Foundation
import os
import Network

actor SignalingSession {
    enum SessionError: Error { case notAuthenticated, unexpectedState }
    private enum MediaState { case idle, preparingOffer, refreshingWindow, awaitingAnswer, complete, stopping, windowAction, launching }
    private let connection: NWConnection
    private let handshake: ServerHandshake
    private let queue: DispatchQueue
    private let sessionActive: @MainActor @Sendable () -> Bool
    private let claimAuthentication: @Sendable () async -> Bool
    private let onAuthenticated: @Sendable (PairedDevice, UUID?) async -> Void
    private let onMediaRequested: @Sendable (PairedDevice, MediaTarget, Bool) async -> Void
    private let canResume: @Sendable (PairedDevice) async -> Bool
    private let onMediaStopRequested: @Sendable (PairedDevice) async -> Void
    private let onWindowAction: @Sendable (PairedDevice, WindowSelection, WindowAction) async -> Void
    private let onLaunchApplication: @Sendable (PairedDevice, UInt32, URL) async -> Void
    private let onAnswer: @Sendable (PairedDevice, String) async -> Void
    private let onClosed: @Sendable () async -> Void
    private var decoder = SignalFrame.Decoder()
    private var timeout: Task<Void, Never>?
    private var closed = false
    private var ready = false
    private var device: PairedDevice?
    private var mediaState: MediaState = .idle
    private var controlledWindow: WindowSelection?
    private var canRefreshWindow = false
    private var resumeChecked = false
    private var resuming = false
    private var displaySnapshot: [DisplayInfo]?
    private var applicationSnapshot: [ApplicationSelection]?
    private var nextApplicationOffset: UInt16? = 0
    private var sentApplicationCount = 0
    private var launchableSnapshot: [LaunchableApplication]?
    private var nextLaunchableOffset: UInt16? = 0
    private var sentLaunchableCount = 0
    private var launchingID: UInt32?
    private var windowSnapshot: [WindowSelection]?
    private var nextWindowOffset: UInt16? = 0
    private var sentWindowCount = 0
    private var windowActionID: UInt32?
    private var windowWatchID: UUID?
    private var watchingWindows: Bool { windowWatchID != nil }
    private var changedWindows: [WindowSelection]?
    private var windowWatchReady = false
    private var awaitingWindowPong = false
    private var windowWatchDeadline = ContinuousClock.now
    private var windowIconDelivery: Task<Void, Never>?
    private var sentWindowIcons: [Int32: String] = [:]
    private var windowMonitor: WindowChangeMonitor?
    private var windowReconciliation: Task<Void, Never>?
    private var windowEventCheck: Task<Void, Never>?
    private var reconcilingWindows = false

    init(connection: NWConnection, handshake: ServerHandshake, queue: DispatchQueue,
         sessionActive: @escaping @MainActor @Sendable () -> Bool,
         claimAuthentication: @escaping @Sendable () async -> Bool,
         onAuthenticated: @escaping @Sendable (PairedDevice, UUID?) async -> Void,
         onMediaRequested: @escaping @Sendable (PairedDevice, MediaTarget, Bool) async -> Void,
         canResume: @escaping @Sendable (PairedDevice) async -> Bool,
         onMediaStopRequested: @escaping @Sendable (PairedDevice) async -> Void,
         onWindowAction: @escaping @Sendable (PairedDevice, WindowSelection, WindowAction) async -> Void,
         onLaunchApplication: @escaping @Sendable (PairedDevice, UInt32, URL) async -> Void,
         onAnswer: @escaping @Sendable (PairedDevice, String) async -> Void,
         onClosed: @escaping @Sendable () async -> Void) {
        self.connection = connection
        self.handshake = handshake
        self.queue = queue
        self.sessionActive = sessionActive
        self.claimAuthentication = claimAuthentication
        self.onAuthenticated = onAuthenticated
        self.onMediaRequested = onMediaRequested
        self.canResume = canResume
        self.onMediaStopRequested = onMediaStopRequested
        self.onWindowAction = onWindowAction
        self.onLaunchApplication = onLaunchApplication
        self.onAnswer = onAnswer
        self.onClosed = onClosed
    }

    func start() {
        guard !closed else { return }
        connection.stateUpdateHandler = { [weak self] state in
            Task { await self?.stateChanged(state) }
        }
        // 認証前の接続が枠を長く占めないよう、TLSと署名の往復に足りる時間で打ち切る。
        timeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(10)) } catch { return }
            await self?.close(reason: .timeout)
        }
        connection.start(queue: queue)
    }

    enum CloseReason: String {
        case host, timeout, connectionFailed, receiveFailed, sendFailed, peerClosed, invalidMessage, unsupportedProtocol
        case authenticationRejected, sessionInactive, permissionRequired, catalogFailed
    }

    func close(notifying notice: SignalMessage? = nil, reason: CloseReason = .host) async {
        guard !closed else { return }
        closed = true
        Diagnostics.signaling.notice("接続を終了: \(reason.rawValue, privacy: .public) 認証済み=\(self.device != nil, privacy: .public)")
        timeout?.cancel()
        timeout = nil
        windowReconciliation?.cancel()
        windowReconciliation = nil
        windowEventCheck?.cancel()
        windowEventCheck = nil
        let monitor = windowMonitor
        windowMonitor = nil
        await monitor?.stop()
        windowIconDelivery?.cancel()
        if let notice, device != nil { await sendFinal(notice) }
        connection.cancel()
        await handshake.disconnect()
        await onClosed()
    }

    private func rejectUnsupportedProtocol() async {
        if !closed { await sendFinal(.protocolUnsupported(SignalMessage.protocolVersion)) }
        await close(reason: .unsupportedProtocol)
    }

    // 受信を止めた端末には送信が完了しないため、期限を過ぎたら通知を諦めて切断する。
    private func sendFinal(_ message: SignalMessage) async {
        guard let data = try? SignalFrame.encode(message.encode()) else { return }
        let finished = OSAllocatedUnfairLock(initialState: false)
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            let resume: @Sendable () -> Void = {
                if finished.withLock({ done in defer { done = true }; return !done }) { continuation.resume() }
            }
            connection.send(content: data, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in resume() })
            queue.asyncAfter(deadline: .now() + Self.finalMessageTimeout, execute: resume)
        }
    }

    static let finalMessageTimeout: DispatchTimeInterval = .seconds(2)

    private func checkSession() async -> Bool {
        guard !closed else { return false }
        guard await sessionActive() else {
            await close(notifying: .sessionInactive, reason: .sessionInactive)
            return false
        }
        return !closed
    }

    func sendOffer(_ sdp: String) throws {
        guard !closed, device != nil else { throw SessionError.notAuthenticated }
        if mediaState == .stopping { return }
        guard mediaState == .preparingOffer || mediaState == .refreshingWindow else { throw SessionError.unexpectedState }
        let encoded = try SignalFrame.encode(SignalMessage.offer(sdp).encode())
        // 前の収録を止める前に端末がWebRTCを閉じると、通信断として扱われる。
        if mediaState == .refreshingWindow { try acknowledgeMediaStop() }
        mediaState = .awaitingAnswer
        timeout?.cancel()
        timeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(30)) } catch { return }
            await self?.close(reason: .timeout)
        }
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    func sendCaptureNotice(_ message: SignalMessage) throws {
        switch message {
        case .captureChanged, .targetUnavailable, .captureFailed, .windowTitle: break
        default: throw SessionError.unexpectedState
        }
        guard !closed, device != nil, mediaState == .complete else { return }
        if message == .captureChanged, controlledWindow != nil { canRefreshWindow = true }
        let encoded = try SignalFrame.encode(message.encode())
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    func sendMediaStopped() throws {
        guard !closed, device != nil, mediaState == .stopping else { throw SessionError.unexpectedState }
        try acknowledgeMediaStop()
        mediaState = .idle
        controlledWindow = nil
    }

    private func acknowledgeMediaStop() throws {
        let encoded = try SignalFrame.encode(SignalMessage.mediaStopped.encode())
        canRefreshWindow = false
        displaySnapshot = nil
        applicationSnapshot = nil
        nextApplicationOffset = 0
        sentApplicationCount = 0
        launchableSnapshot = nil
        nextLaunchableOffset = 0
        sentLaunchableCount = 0
        windowSnapshot = nil
        nextWindowOffset = 0
        sentWindowCount = 0
        timeout?.cancel()
        timeout = nil
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    func sendWindowActionResult(id: UInt32, success: Bool) throws {
        guard !closed, device != nil, mediaState == .windowAction, windowActionID == id else { throw SessionError.unexpectedState }
        let encoded = try SignalFrame.encode(SignalMessage.windowActionResult(id, success).encode())
        mediaState = .idle
        windowActionID = nil
        windowSnapshot = nil
        nextWindowOffset = 0
        sentWindowCount = 0
        timeout?.cancel()
        timeout = nil
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    func sendLaunchApplicationResult(id: UInt32, success: Bool) throws {
        guard !closed, device != nil, mediaState == .launching, launchingID == id else { throw SessionError.unexpectedState }
        let encoded = try SignalFrame.encode(SignalMessage.launchApplicationResult(id, success).encode())
        mediaState = .idle
        launchingID = nil
        launchableSnapshot = nil
        nextLaunchableOffset = 0
        sentLaunchableCount = 0
        applicationSnapshot = nil
        nextApplicationOffset = 0
        sentApplicationCount = 0
        timeout?.cancel()
        timeout = nil
        connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    private func stateChanged(_ state: NWConnection.State) async {
        guard !closed else { return }
        switch state {
        case .ready where !ready:
            ready = true
            receive()
        case let .failed(error):
            Diagnostics.signaling.error("接続が失敗: \(Diagnostics.describe(error), privacy: .public)")
            await close(reason: .connectionFailed)
        case .cancelled:
            await close(reason: .connectionFailed)
        default: break
        }
    }

    private func receive() {
        guard !closed else { return }
        // 共有の取り消しが開始要求と同時に届いても、順番に処理する。
        connection.receive(minimumIncompleteLength: 1, maximumLength: decoder.bytesToNextFrame) { [weak self] data, _, complete, error in
            Task { await self?.received(data: data, complete: complete, error: error) }
        }
    }

    private func received(data: Data?, complete: Bool, error: NWError?) async {
        guard !closed else { return }
        guard error == nil else { await close(reason: .receiveFailed); return }
        if let data, !data.isEmpty {
            do {
                let frames = try decoder.append(data)
                guard frames.count <= 1 else { await close(reason: .invalidMessage); return }
                guard let frame = frames.first else {
                    if complete { await close(reason: .peerClosed) } else { receive() }
                    return
                }
                let message: SignalMessage
                do { message = try SignalMessage.decode(frame) } catch SignalMessage.MessageError.unsupported {
                    await rejectUnsupportedProtocol()
                    return
                }
                if let device {
                    guard await checkSession() else { return }
                    if watchingWindows {
                        switch message {
                        case .windowPong where awaitingWindowPong:
                            awaitingWindowPong = false
                            windowWatchDeadline = .now + .seconds(10)
                            receive()
                            return
                        case .listWindows, .stopWatchingWindows: break
                        default: await close(reason: .invalidMessage); return
                        }
                    }
                    if resumeChecked && !resuming { await close(reason: .invalidMessage); return }
                    if message == .resumeCheck && mediaState == .idle && !resumeChecked {
                        resumeChecked = true
                        resuming = await canResume(device)
                        guard !closed, mediaState == .idle else { return }
                        try await sendCatalogResponse(resuming ? .resumeAllowed : .resumeDenied)
                        return
                    }
                    if message == .stopMedia {
                        switch mediaState {
                        case .idle:
                            mediaState = .stopping
                            try sendMediaStopped()
                        case .preparingOffer, .refreshingWindow, .awaitingAnswer, .complete:
                            mediaState = .stopping
                            timeout?.cancel()
                            timeout = Task { [weak self] in
                                do { try await Task.sleep(for: .seconds(20)) } catch { return }
                                await self?.close(reason: .timeout)
                            }
                            await onMediaStopRequested(device)
                        default: await close(reason: .invalidMessage); return
                        }
                        if !closed { receive() }
                        return
                    }
                    if message == .listDisplays && (mediaState == .idle || mediaState == .complete) {
                        displaySnapshot = nil
                        let displays = try await DisplayCatalog.active()
                        guard !closed else { return }
                        displaySnapshot = displays
                        try await sendCatalogResponse(.displays(displays))
                        return
                    }
                    if case let .listApplications(offset) = message, mediaState == .idle || mediaState == .complete {
                        if offset == 0 && nextApplicationOffset == nil {
                            applicationSnapshot = nil
                            nextApplicationOffset = 0
                            sentApplicationCount = 0
                        }
                        guard nextApplicationOffset == offset else { await close(reason: .invalidMessage); return }
                        let snapshot: [ApplicationSelection]
                        if let current = applicationSnapshot { snapshot = current }
                        else {
                            guard offset == 0 else { await close(reason: .invalidMessage); return }
                            snapshot = try await ApplicationCatalog.all()
                            guard !closed, mediaState == .idle || mediaState == .complete else { return }
                            applicationSnapshot = snapshot
                        }
                        let start = Int(offset), end = min(Int(offset) + 32, snapshot.count)
                        guard start <= end else { await close(reason: .invalidMessage); return }
                        let next = end < snapshot.count ? UInt16(end) : 0
                        nextApplicationOffset = next == 0 ? nil : next
                        sentApplicationCount = end
                        try await sendCatalogResponse(.applications(next: next,
                            values: snapshot[start..<end].map(\.info)))
                        return
                    }
                    if case let .applicationIcon(id) = message, mediaState == .idle || mediaState == .complete {
                        guard let snapshot = applicationSnapshot,
                              let selected = snapshot.prefix(sentApplicationCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        let icon = await ApplicationCatalog.icon(processID: Int32(id), bundleIdentifier: selected.bundleIdentifier)
                        guard !closed, mediaState == .idle || mediaState == .complete else { return }
                        try await sendCatalogResponse(.applicationIconResult(id, icon))
                        return
                    }
                    if case let .listLaunchableApplications(offset) = message, mediaState == .idle {
                        if offset == 0 && nextLaunchableOffset == nil {
                            launchableSnapshot = nil
                            nextLaunchableOffset = 0
                            sentLaunchableCount = 0
                        }
                        guard nextLaunchableOffset == offset else { await close(reason: .invalidMessage); return }
                        let snapshot: [LaunchableApplication]
                        if let current = launchableSnapshot { snapshot = current }
                        else {
                            guard offset == 0 else { await close(reason: .invalidMessage); return }
                            snapshot = try await LaunchableApplicationCatalog.all()
                            guard !closed, mediaState == .idle else { return }
                            launchableSnapshot = snapshot
                        }
                        let start = Int(offset), end = min(Int(offset) + 32, snapshot.count)
                        guard start <= end else { await close(reason: .invalidMessage); return }
                        let next = end < snapshot.count ? UInt16(end) : 0
                        nextLaunchableOffset = next == 0 ? nil : next
                        sentLaunchableCount = end
                        try await sendCatalogResponse(.launchableApplications(next: next,
                            values: snapshot[start..<end].map(\.info)))
                        return
                    }
                    if case let .launchableApplicationIcon(id) = message, mediaState == .idle {
                        guard let snapshot = launchableSnapshot,
                              let selected = snapshot.prefix(sentLaunchableCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        let icon = await LaunchableApplicationCatalog.icon(selected)
                        guard !closed, mediaState == .idle else { return }
                        try await sendCatalogResponse(.launchableApplicationIconResult(id, icon))
                        return
                    }
                    if case let .launchApplication(id) = message, mediaState == .idle {
                        guard let snapshot = launchableSnapshot,
                              let selected = snapshot.prefix(sentLaunchableCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        mediaState = .launching
                        launchingID = id
                        timeout = Task { [weak self] in
                            do { try await Task.sleep(for: .seconds(20)) } catch { return }
                            await self?.close(reason: .timeout)
                        }
                        receive()
                        await onLaunchApplication(device, id, selected.url)
                        return
                    }
                    if message == .watchWindows, mediaState == .idle, !watchingWindows,
                       let windows = windowSnapshot, nextWindowOffset == nil {
                        windowWatchID = UUID()
                        changedWindows = nil
                        windowWatchReady = false
                        let monitor = await MainActor.run {
                            let monitor = WindowChangeMonitor { [weak self] in
                                Task { await self?.scheduleWindowCheck() }
                            }
                            monitor.start()
                            return monitor
                        }
                        guard !closed, watchingWindows else { await monitor.stop(); return }
                        windowMonitor = monitor
                        try await sendCatalogResponse(.windowsWatching)
                        guard !closed else { return }
                        windowWatchReady = true
                        sendWindowIcons(for: windows)
                        if changedWindows != nil { try await notifyWindowsChanged() }
                        awaitingWindowPong = false
                        windowWatchDeadline = .now + .seconds(10)
                        windowReconciliation = Task { [weak self] in
                            while !Task.isCancelled {
                                await self?.checkWindowWatch()
                                await self?.reconcileWindows()
                                do { try await Task.sleep(for: .seconds(1)) } catch { return }
                            }
                        }
                        return
                    }
                    if message == .stopWatchingWindows, mediaState == .idle, watchingWindows {
                        windowIconDelivery?.cancel()
                        windowIconDelivery = nil
                        sentWindowIcons.removeAll()
                        windowWatchID = nil
                        changedWindows = nil
                        windowWatchReady = false
                        windowReconciliation?.cancel()
                        windowReconciliation = nil
                        windowEventCheck?.cancel()
                        windowEventCheck = nil
                        let monitor = windowMonitor
                        windowMonitor = nil
                        await monitor?.stop()
                        guard !closed else { return }
                        try await sendCatalogResponse(.windowsWatchStopped)
                        return
                    }
                    if case let .listWindows(offset) = message, mediaState == .idle {
                        if offset == 0 && nextWindowOffset == nil {
                            if changedWindows != nil && !CGPreflightScreenCaptureAccess() { throw HostPermission.screenRecording }
                            if let changedWindows { windowSnapshot = changedWindows }
                            else if !watchingWindows { windowSnapshot = nil }
                            changedWindows = nil
                            nextWindowOffset = 0
                            sentWindowCount = 0
                        }
                        guard nextWindowOffset == offset else { await close(reason: .invalidMessage); return }
                        let snapshot: [WindowSelection]
                        if let current = windowSnapshot { snapshot = current }
                        else {
                            guard offset == 0 else { await close(reason: .invalidMessage); return }
                            snapshot = try await WindowCatalog.all()
                            guard !closed, mediaState == .idle else { return }
                            windowSnapshot = snapshot
                        }
                        let start = Int(offset), end = min(Int(offset) + 32, snapshot.count)
                        guard start <= end else { await close(reason: .invalidMessage); return }
                        let next = end < snapshot.count ? UInt16(end) : 0
                        nextWindowOffset = next == 0 ? nil : next
                        sentWindowCount = end
                        try await sendCatalogResponse(.windows(next: next,
                            values: snapshot[start..<end].map(\.info)))
                        if !closed && watchingWindows && next == 0 { sendWindowIcons(for: snapshot) }
                        return
                    }
                    if case let .windowAction(id, action) = message, mediaState == .idle {
                        guard !watchingWindows else { await close(reason: .invalidMessage); return }
                        guard let snapshot = windowSnapshot,
                              let selected = snapshot.prefix(sentWindowCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        let exists: Bool
                        do { exists = try await WindowCatalog.matches(selected) }
                        catch is ShareableContentQuery.Failure { exists = false }
                        guard !closed, mediaState == .idle else { await close(reason: .invalidMessage); return }
                        mediaState = .windowAction
                        windowActionID = id
                        receive()
                        guard exists else {
                            try sendWindowActionResult(id: id, success: false)
                            return
                        }
                        timeout = Task { [weak self] in
                            do { try await Task.sleep(for: .seconds(20)) } catch { return }
                            await self?.close(reason: .timeout)
                        }
                        await onWindowAction(device, selected, action)
                        return
                    }
                    guard !watchingWindows else { await close(reason: .invalidMessage); return }
                    let target: MediaTarget?
                    switch message {
                    case .refreshWindow:
                        guard mediaState == .complete, canRefreshWindow, let controlledWindow else { await close(reason: .invalidMessage); return }
                        target = .windowControl(controlledWindow)
                    case .startMedia: target = .mainDisplay
                    case .startControl: target = .mainDisplayControl
                    case let .startDisplayControl(id), let .startDisplay(id):
                        guard mediaState == .idle, displaySnapshot?.contains(where: { $0.id == id }) == true else { await close(reason: .invalidMessage); return }
                        guard try await DisplayCatalog.active().contains(where: { $0.id == id }) else { try await sendCatalogResponse(.targetUnavailable); return }
                        if case .startDisplayControl = message { target = .displayControl(id) } else { target = .display(id) }
                    case let .startApplication(id), let .startApplicationControl(id):
                        guard mediaState == .idle, let snapshot = applicationSnapshot,
                              let selected = snapshot.prefix(sentApplicationCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        guard try await ApplicationCatalog.matches(selected) else { try await sendCatalogResponse(.targetUnavailable); return }
                        if case .startApplicationControl = message {
                            target = .applicationControl(info: selected.info, bundleIdentifier: selected.bundleIdentifier)
                        } else {
                            target = .application(info: selected.info, bundleIdentifier: selected.bundleIdentifier)
                        }
                    case let .startWindowControl(id, _), let .startWindow(id):
                        guard mediaState == .idle, let snapshot = windowSnapshot,
                              let selected = snapshot.prefix(sentWindowCount).first(where: { $0.info.id == id }) else { await close(reason: .invalidMessage); return }
                        guard try await WindowCatalog.matches(selected) else { try await sendCatalogResponse(.targetUnavailable); return }
                        if case let .startWindowControl(_, size) = message {
                            target = .windowControl(selected, size: size)
                        } else {
                            target = .window(selected)
                        }
                    default: target = nil
                    }
                    guard !closed else { return }
                    if let target, mediaState == .idle || message == .refreshWindow {
                        if resuming && message != .refreshWindow {
                            guard await canResume(device) else { await close(reason: .invalidMessage); return }
                            guard !closed, mediaState == .idle else { return }
                        }
                        if case let .windowControl(selection, _) = target {
                            controlledWindow = selection
                        }
                        mediaState = message == .refreshWindow ? .refreshingWindow : .preparingOffer
                        timeout = Task { [weak self] in
                            do { try await Task.sleep(for: .seconds(30)) } catch { return }
                            await self?.close(reason: .timeout)
                        }
                        await onMediaRequested(device, target, resuming)
                        if !closed { receive() }
                        return
                    }
                    guard case let .answer(sdp) = message, mediaState == .awaitingAnswer else { await close(reason: .invalidMessage); return }
                    mediaState = .complete
                    timeout?.cancel()
                    timeout = nil
                    await onAnswer(device, sdp)
                    if !closed { receive() }
                    return
                }
                let response = await handshake.receive(message)
                guard !closed else { return }
                guard let response else { await close(reason: .authenticationRejected); return }
                if case .accepted = response {
                    guard await claimAuthentication(), !closed else { await close(reason: .authenticationRejected); return }
                }
                let encoded = try SignalFrame.encode(response.encode())
                connection.send(content: encoded, completion: .contentProcessed { [weak self] error in
                    Task { await self?.sent(response: response, error: error) }
                })
            } catch let permission as HostPermission { await close(notifying: .permissionRequired(permission), reason: .permissionRequired) }
            catch is ShareableContentQuery.Failure, is DisplayCatalog.CatalogError,
                  is WindowCatalog.CatalogError, is LaunchableApplicationCatalog.CatalogError {
                do { try await sendCatalogResponse(.catalogUnavailable) }
                catch { await close(reason: .sendFailed) }
            }
            catch { await close(reason: .invalidMessage) }
        } else if complete {
            _ = try? decoder.finish()
            await close(reason: .peerClosed)
        } else { receive() }
    }

    private func sendCatalogResponse(_ message: SignalMessage) async throws {
        let frame = try SignalFrame.encode(message.encode())
        guard await checkSession() else { return }
        connection.send(content: frame, completion: .contentProcessed { [weak self] error in
            Task { await self?.sentCatalog(error: error) }
        })
    }

    private func sentCatalog(error: NWError?) async {
        guard !closed else { return }
        guard error == nil else { await close(reason: .sendFailed); return }
        receive()
    }

    private func sendWindowIcons(for windows: [WindowSelection]) {
        windowIconDelivery?.cancel()
        let visible = Set(windows.map(\.processID))
        sentWindowIcons = sentWindowIcons.filter { visible.contains($0.key) }
        windowIconDelivery = Task {
            for window in windows {
                guard !Task.isCancelled, !closed else { return }
                let pid = window.processID
                guard sentWindowIcons[pid] != window.bundleIdentifier else { continue }
                let icon = await ApplicationCatalog.icon(processID: pid, bundleIdentifier: window.bundleIdentifier)
                guard !Task.isCancelled, !closed else { return }
                sentWindowIcons[pid] = window.bundleIdentifier
                let message = SignalMessage.applicationIconResult(window.info.applicationID, icon)
                guard let frame = try? SignalFrame.encode(message.encode()) else { continue }
                guard await checkSession(), !Task.isCancelled else { return }
                let error: NWError? = await withCheckedContinuation { continuation in
                    connection.send(content: frame, completion: .contentProcessed { continuation.resume(returning: $0) })
                }
                if error != nil { await close(reason: .sendFailed); return }
            }
        }
    }

    private func scheduleWindowCheck() {
        guard !closed, watchingWindows, changedWindows == nil, windowEventCheck == nil else { return }
        windowEventCheck = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            await self?.checkWindowEvent()
        }
    }

    private func checkWindowEvent() async {
        windowEventCheck = nil
        await reconcileWindows()
    }

    private func checkWindowWatch() async {
        // 仮想回線や中継機器が端末との切断後もTCP接続を維持することがある。
        guard !closed, watchingWindows, ContinuousClock.now >= windowWatchDeadline else { return }
        guard !awaitingWindowPong else { await close(reason: .timeout); return }
        awaitingWindowPong = true
        windowWatchDeadline = .now + .seconds(20)
        do { try sendWindowEvent(.windowPing) } catch { await close(reason: .sendFailed) }
    }

    private func notifyWindowsChanged() async throws {
        guard await checkSession(), watchingWindows, changedWindows != nil else { return }
        try sendWindowEvent(.windowsChanged)
    }

    private func sendWindowEvent(_ event: SignalMessage) throws {
        let message = try SignalFrame.encode(event.encode())
        connection.send(content: message, completion: .contentProcessed { [weak self] error in
            if error != nil { Task { await self?.close(reason: .sendFailed) } }
        })
    }

    private func reconcileWindows() async {
        guard !closed, watchingWindows, changedWindows == nil, !reconcilingWindows,
              let snapshot = windowSnapshot, let watchID = windowWatchID else { return }
        reconcilingWindows = true
        defer { reconcilingWindows = false }
        do {
            guard await checkSession() else { return }
            let current = try await WindowCatalog.all()
            guard !closed, windowWatchID == watchID, windowSnapshot == snapshot, current != snapshot else { return }
            let previous = Dictionary(uniqueKeysWithValues: snapshot.map { ($0.info.id, $0) })
            changedWindows = current.map { window in
                guard let old = previous[window.info.id], old.processID == window.processID,
                      let reference = old.accessibility else { return window }
                var retained = window
                retained.accessibility = reference
                return retained
            }
            if windowWatchReady { try await notifyWindowsChanged() }
        } catch {
            guard !closed, windowWatchID == watchID,
                  !(error is ShareableContentQuery.Failure), !(error is WindowCatalog.CatalogError) else { return }
            if let permission = error as? HostPermission { await close(notifying: .permissionRequired(permission), reason: .permissionRequired) }
            else { await close(reason: .catalogFailed) }
        }
    }

    private func sent(response: SignalMessage, error: NWError?) async {
        guard !closed else { return }
        guard error == nil else { await close(reason: .sendFailed); return }
        guard response != .rejected else { await close(reason: .authenticationRejected); return }
        if case .accepted = response {
            timeout?.cancel()
            timeout = nil
            guard let authenticated = await handshake.authenticatedSession(), !closed else { await close(reason: .authenticationRejected); return }
            device = authenticated.device
            Diagnostics.signaling.notice("端末を認証")
            await onAuthenticated(authenticated.device, authenticated.sharingID)
            guard await checkSession() else { return }
        }
        if !closed { receive() }
    }
}
