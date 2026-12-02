import AppKit
import ApplicationServices
import KomadoCore

@MainActor
final class WindowResize {
    private let target: ControlWindowSnapshot
    private let element: AXUIElement
    private let appliedBounds: CGRect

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
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(application, kAXWindowsAttribute as CFString, &value) == .success,
              let elements = value as? [AXUIElement] else { return nil }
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
        guard let encoded = AXValueCreate(.cgSize, &size),
              AXUIElementSetAttributeValue(element, kAXSizeAttribute as CFString, encoded) == .success,
              let appliedBounds = FocusedWindow.bounds(of: element) else { return nil }
        return WindowResize(target: target, element: element, appliedBounds: appliedBounds)
    }

    @discardableResult
    func restore() -> ControlWindowSnapshot? {
        guard let bounds = FocusedWindow.bounds(of: element) else { return nil }
        if bounds.size != appliedBounds.size {
            return ControlWindowSnapshot(id: target.id, processID: target.processID, bounds: bounds)
        }
        guard let windows = ControlWindowSnapshot.onScreen(),
              let current = WindowControlSafety(target: target).currentTarget(in: windows),
              current.bounds == bounds,
              windows.filter({ $0.processID == current.processID && $0.bounds == current.bounds }).count == 1 else { return nil }
        var size = target.bounds.size
        guard let value = AXValueCreate(.cgSize, &size),
              AXUIElementSetAttributeValue(element, kAXSizeAttribute as CFString, value) == .success else { return nil }
        var position = bounds.origin == appliedBounds.origin ? target.bounds.origin : bounds.origin
        if let value = AXValueCreate(.cgPoint, &position) {
            _ = AXUIElementSetAttributeValue(element, kAXPositionAttribute as CFString, value)
        }
        return nil
    }
}
