import AppKit
@preconcurrency import ApplicationServices
import KomadoCore

@MainActor
final class KeyboardFocusMonitor {
    private static let queue: OperationQueue = {
        let queue = OperationQueue()
        queue.name = "me.mallows.komado.keyboard-focus"
        queue.qualityOfService = .userInitiated
        queue.maxConcurrentOperationCount = 2
        return queue
    }()

    private final class Callback: @unchecked Sendable {
        let changed: @MainActor () -> Void
        init(changed: @escaping @MainActor () -> Void) { self.changed = changed }
    }

    private final class Registration: @unchecked Sendable {
        let observer: AXObserver
        let callback: Callback
        init(observer: AXObserver, callback: Callback) {
            self.observer = observer
            self.callback = callback
        }
    }

    private let onChange: @MainActor (KeyboardInputType) -> Void
    private var activation: NSObjectProtocol?
    private var registration: Registration?
    private var processID: pid_t?
    private var generation = UUID()
    private var request = UUID()
    private var current: KeyboardInputType = .unknown
    private var stopped = false

    init(onChange: @escaping @MainActor (KeyboardInputType) -> Void) {
        self.onChange = onChange
    }

    func start() {
        guard !stopped, activation == nil else { return }
        activation = NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didActivateApplicationNotification, object: nil, queue: .main
        ) { [weak self] _ in
            Task { @MainActor in self?.observeForegroundApplication() }
        }
        observeForegroundApplication()
    }

    func stop() {
        stopped = true
        generation = UUID()
        request = UUID()
        if let activation { NSWorkspace.shared.notificationCenter.removeObserver(activation) }
        activation = nil
        removeObserver()
        processID = nil
    }

    private func observeForegroundApplication() {
        guard !stopped else { return }
        let pid = NSWorkspace.shared.frontmostApplication?.processIdentifier
        guard pid != processID else { return }
        generation = UUID()
        request = UUID()
        removeObserver()
        processID = pid
        publish(.unknown)
        guard let pid, pid > 0 else { return }
        let generation = generation
        let callback = Callback { [weak self] in self?.refresh(processID: pid) }
        Self.queue.addOperation { [weak self] in
            let registration = Self.register(processID: pid, callback: callback)
            Task { @MainActor [weak self] in
                guard let self, !self.stopped, self.generation == generation, self.processID == pid,
                      let registration else { return }
                self.registration = registration
                CFRunLoopAddSource(CFRunLoopGetMain(), AXObserverGetRunLoopSource(registration.observer), .commonModes)
                self.refresh(processID: pid)
            }
        }
    }

    private nonisolated static func register(processID: pid_t, callback: Callback) -> Registration? {
        var observer: AXObserver?
        guard AXObserverCreate(processID, { _, _, _, context in
            guard let context else { return }
            let callback = Unmanaged<Callback>.fromOpaque(context).takeUnretainedValue()
            MainActor.assumeIsolated { callback.changed() }
        }, &observer) == .success, let observer else { return nil }
        let application = AXUIElementCreateApplication(processID)
        AXUIElementSetMessagingTimeout(application, 0.25)
        // 一部のアプリはロールの取得を契機にアクセシビリティ情報を準備する。
        var role: CFTypeRef?
        _ = AXUIElementCopyAttributeValue(application, kAXRoleAttribute as CFString, &role)
        guard AXObserverAddNotification(observer, application, kAXFocusedUIElementChangedNotification as CFString,
                                        Unmanaged.passUnretained(callback).toOpaque()) == .success else { return nil }
        return Registration(observer: observer, callback: callback)
    }

    private func refresh(processID pid: pid_t) {
        guard !stopped, processID == pid else { return }
        request = UUID()
        let request = request
        let generation = generation
        Self.queue.addOperation { [weak self] in
            let value = Self.focusedInputType(processID: pid)
            Task { @MainActor [weak self] in
                guard let self, !self.stopped, self.generation == generation, self.request == request,
                      self.processID == pid, NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { return }
                self.publish(value)
            }
        }
    }

    private nonisolated static func focusedInputType(processID: pid_t) -> KeyboardInputType {
        let application = AXUIElementCreateApplication(processID)
        AXUIElementSetMessagingTimeout(application, 0.25)
        var focused: CFTypeRef?
        guard AXUIElementCopyAttributeValue(application, kAXFocusedUIElementAttribute as CFString, &focused) == .success,
              let focused, CFGetTypeID(focused) == AXUIElementGetTypeID() else { return .unknown }
        let field = focused as! AXUIElement
        AXUIElementSetMessagingTimeout(field, 0.25)
        var role: CFTypeRef?, subrole: CFTypeRef?
        guard AXUIElementCopyAttributeValue(field, kAXRoleAttribute as CFString, &role) == .success,
              let role = role as? String, role == kAXTextFieldRole as String || role == kAXTextAreaRole as String else {
            return .unknown
        }
        let result = AXUIElementCopyAttributeValue(field, kAXSubroleAttribute as CFString, &subrole)
        if result == .success { return (subrole as? String) == kAXSecureTextFieldSubrole as String ? .secure : .text }
        return result == .attributeUnsupported || result == .noValue ? .text : .unknown
    }

    private func publish(_ value: KeyboardInputType) {
        guard value != current else { return }
        current = value
        onChange(value)
    }

    private func removeObserver() {
        if let registration {
            CFRunLoopRemoveSource(CFRunLoopGetMain(), AXObserverGetRunLoopSource(registration.observer), .commonModes)
        }
        registration = nil
    }
}
