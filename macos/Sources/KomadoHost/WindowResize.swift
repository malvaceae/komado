import AppKit
import ApplicationServices
import KomadoCore

@MainActor
final class WindowResize {
    enum Result: Equatable {
        case finished
        case changed(ControlWindowSnapshot)
        case retry
    }

    let target: ControlWindowSnapshot
    private let element: AXUIElement
    private var appliedBounds: CGRect
    private var restoringPosition: CGPoint?

    private init(target: ControlWindowSnapshot, element: AXUIElement, appliedBounds: CGRect) {
        self.target = target
        self.element = element
        self.appliedBounds = appliedBounds
    }

    static func start(target: ControlWindowSnapshot, desired: WindowSize) -> WindowResize? {
        guard desired.width > 0, desired.height > 0,
              let windows = ControlWindowSnapshot.onScreen(),
              WindowControlSafety(target: target).currentTarget(in: windows) == target,
              windows.filter({ $0.processID == target.processID && $0.bounds == target.bounds }).count == 1 else { return nil }
        let application = AXUIElementCreateApplication(target.processID)
        guard let elements = accessibleWindows(of: application) else { return nil }
        let matches = elements.filter { FocusedWindow.bounds(of: $0) == target.bounds }
        guard matches.count == 1, let element = matches.first else { return nil }
        var settable = DarwinBoolean(false)
        guard AXUIElementIsAttributeSettable(element, kAXSizeAttribute as CFString, &settable) == .success,
              settable.boolValue else { return nil }
        let screenSize = NSScreen.screens.first {
            guard let number = $0.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber else { return false }
            return CGDisplayBounds(number.uint32Value).contains(CGPoint(x: target.bounds.midX, y: target.bounds.midY))
        }?.visibleFrame.size ?? target.bounds.size
        let aspect = CGFloat(desired.width) / CGFloat(desired.height)
        let area = target.bounds.width * target.bounds.height
        let width = min(sqrt(area * aspect), screenSize.width, screenSize.height * aspect)
        var size = CGSize(width: max(1, width.rounded()), height: max(1, (width / aspect).rounded()))
        guard size != target.bounds.size, let encoded = AXValueCreate(.cgSize, &size) else { return nil }
        let status = AXUIElementSetAttributeValue(element, kAXSizeAttribute as CFString, encoded)
        guard status == .success || status == .cannotComplete else { return nil }
        let observed = FocusedWindow.bounds(of: element) ?? ControlWindowSnapshot.window(withID: target.id)
            .flatMap { $0.processID == target.processID ? $0.bounds : nil }
        // 書き込みの直後は、まだ以前のサイズが返る場合がある。
        let applied = observed.flatMap { $0.size != target.bounds.size ? $0 : nil } ?? CGRect(origin: target.bounds.origin, size: size)
        return WindowResize(target: target, element: element, appliedBounds: applied)
    }

    func restore() -> Result {
        guard NSRunningApplication(processIdentifier: target.processID) != nil else { return .finished }
        guard AXIsProcessTrusted() else { return .retry }
        var role: CFTypeRef?
        if AXUIElementCopyAttributeValue(element, kAXRoleAttribute as CFString, &role) == .invalidUIElement { return .finished }
        guard let bounds = FocusedWindow.bounds(of: element),
              let windows = ControlWindowSnapshot.onScreen(),
              let current = WindowControlSafety(target: target).currentTarget(in: windows),
              current.bounds == bounds,
              windows.filter({ $0.processID == current.processID && $0.bounds == current.bounds }).count == 1 else { return .retry }
        guard let destination = Self.restorationBounds(original: target.bounds, applied: appliedBounds, current: bounds) else {
            return .changed(current)
        }
        var size = destination.size
        var position = restoringPosition ?? destination.origin
        if bounds.size != size {
            guard let value = AXValueCreate(.cgSize, &size),
                  AXUIElementSetAttributeValue(element, kAXSizeAttribute as CFString, value) == .success else { return .retry }
            restoringPosition = position
            appliedBounds = CGRect(origin: bounds.origin, size: size)
        } else if bounds.origin != appliedBounds.origin {
            return .finished
        }
        guard let resized = FocusedWindow.bounds(of: element), resized.size == size else { return .retry }
        if resized.origin != position {
            appliedBounds = resized
            guard let value = AXValueCreate(.cgPoint, &position),
                  AXUIElementSetAttributeValue(element, kAXPositionAttribute as CFString, value) == .success,
                  FocusedWindow.bounds(of: element)?.origin == position else { return .retry }
        }
        return .finished
    }

    static func restorationBounds(original: CGRect, applied: CGRect, current: CGRect) -> CGRect? {
        guard current.size == applied.size else { return nil }
        return CGRect(origin: current.origin == applied.origin ? original.origin : current.origin, size: original.size)
    }
}
