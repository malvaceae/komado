import AppKit
import ApplicationServices
import Foundation

@MainActor
public final class WindowChangeMonitor {
    private nonisolated static let registrationQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "me.mallows.komado.window-observers"
        queue.qualityOfService = .utility
        queue.maxConcurrentOperationCount = 4
        return queue
    }()
    private final class Registration: @unchecked Sendable {
        let observer: AXObserver
        init(_ observer: AXObserver) { self.observer = observer }
    }
    private final class Lifetime: @unchecked Sendable {
        private let lock = NSLock()
        private var running = true
        var isRunning: Bool { lock.withLock { running } }
        func stop() { lock.withLock { running = false } }
    }

    private let processID: pid_t?
    private let focusOnly: Bool
    private let onChange: @Sendable () -> Void
    private let lifetime = Lifetime()
    private var applicationObservation: NSKeyValueObservation?
    private var workspaceObservers: [NSObjectProtocol] = []
    private var registrations: [pid_t: Registration] = [:]
    private var pending: Set<pid_t> = []
    private var running: Set<pid_t> = []
    private var stopped = false
    private var creationCheck: Task<Void, Never>?

    public init(processID: pid_t? = nil, focusOnly: Bool = false, onChange: @escaping @Sendable () -> Void) {
        self.processID = processID
        self.focusOnly = focusOnly
        self.onChange = onChange
    }

    public static func watch(processID: pid_t, focusOnly: Bool = false,
                             until finished: @escaping @MainActor () async -> Bool) -> Task<Void, Never> {
        Task {
            let (updates, changes) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
            let monitor = WindowChangeMonitor(processID: processID, focusOnly: focusOnly) { changes.yield() }
            monitor.start()
            changes.yield()
            // アクセシビリティ権限がない場合や、アプリが通知を送らない場合もウインドウを確認する。
            let reconciliation = Task {
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(1)) } catch { return }
                    changes.yield()
                }
            }
            defer {
                reconciliation.cancel()
                monitor.stop()
            }
            for await _ in updates {
                guard !Task.isCancelled else { return }
                if await finished() { return }
            }
        }
    }

    public func start() {
        guard !stopped, workspaceObservers.isEmpty else { return }
        let center = NSWorkspace.shared.notificationCenter
        for name in [NSWorkspace.activeSpaceDidChangeNotification, NSWorkspace.didActivateApplicationNotification] {
            workspaceObservers.append(center.addObserver(forName: name, object: nil, queue: nil) { [onChange] _ in onChange() })
        }
        guard AXIsProcessTrusted() else { return }
        applicationObservation = NSWorkspace.shared.observe(\.runningApplications, options: [.new]) { [weak self] _, _ in
            Task { @MainActor in self?.reconcile() }
        }
        reconcile()
    }

    public func stop() {
        stopped = true
        creationCheck?.cancel()
        lifetime.stop()
        let center = NSWorkspace.shared.notificationCenter
        for observer in workspaceObservers { center.removeObserver(observer) }
        workspaceObservers.removeAll()
        applicationObservation?.invalidate()
        applicationObservation = nil
        for registration in registrations.values {
            CFRunLoopRemoveSource(CFRunLoopGetMain(), AXObserverGetRunLoopSource(registration.observer), .commonModes)
        }
        registrations.removeAll()
        running.removeAll()
        pending.removeAll()
    }

    private func reconcile() {
        guard !stopped else { return }
        let current = Set(NSWorkspace.shared.runningApplications.compactMap { app -> pid_t? in
            let pid = app.processIdentifier
            guard pid > 0, app.activationPolicy != .prohibited, processID == nil || pid == processID else { return nil }
            return pid
        })
        if current != running, !running.isEmpty { onChange() }
        running = current
        for pid in Array(registrations.keys) where !current.contains(pid) {
            if let registration = registrations.removeValue(forKey: pid) {
                CFRunLoopRemoveSource(CFRunLoopGetMain(), AXObserverGetRunLoopSource(registration.observer), .commonModes)
            }
        }
        for pid in current where registrations[pid] == nil && !pending.contains(pid) {
            pending.insert(pid)
            let context = UInt(bitPattern: Unmanaged.passUnretained(self).toOpaque())
            Self.registrationQueue.addOperation { [weak self, lifetime, focusOnly] in
                guard lifetime.isRunning else { return }
                let registration = Self.register(pid: pid, context: context, focusOnly: focusOnly)
                guard lifetime.isRunning else { return }
                Task { @MainActor [weak self] in self?.registered(pid: pid, registration: registration) }
            }
        }
    }

    private nonisolated static func register(pid: pid_t, context: UInt, focusOnly: Bool) -> Registration? {
        var observer: AXObserver?
        guard AXObserverCreate(pid, { _, _, notification, pointer in
            guard let pointer else { return }
            let address = UInt(bitPattern: pointer)
            let created = notification as String == kAXWindowCreatedNotification
            MainActor.assumeIsolated {
                guard let address = UnsafeMutableRawPointer(bitPattern: address) else { return }
                let monitor = Unmanaged<WindowChangeMonitor>.fromOpaque(address).takeUnretainedValue()
                monitor.onChange()
                if created { monitor.checkCreatedWindow() }
            }
        }, &observer) == .success, let observer else { return nil }
        let app = AXUIElementCreateApplication(pid)
        let names = focusOnly
            ? [kAXFocusedUIElementChangedNotification, kAXFocusedWindowChangedNotification]
            : [kAXWindowCreatedNotification, kAXUIElementDestroyedNotification, kAXFocusedWindowChangedNotification,
               kAXTitleChangedNotification, kAXWindowResizedNotification, kAXWindowMovedNotification,
               kAXWindowMiniaturizedNotification, kAXWindowDeminiaturizedNotification,
               kAXApplicationHiddenNotification, kAXApplicationShownNotification]
        var registered = false
        for name in names {
            if AXObserverAddNotification(observer, app, name as CFString, UnsafeMutableRawPointer(bitPattern: context)) == .success {
                registered = true
            }
        }
        return registered ? Registration(observer) : nil
    }

    private func checkCreatedWindow() {
        guard processID != nil, !stopped else { return }
        // 変換候補の作成通知は、収録可能なウインドウの一覧に現れるより先に届くことがある。
        creationCheck?.cancel()
        creationCheck = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            self?.onChange()
        }
    }

    private func registered(pid: pid_t, registration: Registration?) {
        pending.remove(pid)
        guard !stopped, running.contains(pid), let registration else { return }
        registrations[pid] = registration
        CFRunLoopAddSource(CFRunLoopGetMain(), AXObserverGetRunLoopSource(registration.observer), .commonModes)
        // 対象アプリが通知の登録より先にウインドウを作ることがある。
        if processID != nil { onChange() }
    }
}
