import ApplicationServices
import CoreGraphics

@MainActor
public func accessibleWindowBounds(of window: AXUIElement) -> CGRect? {
    var positionValue: CFTypeRef?, sizeValue: CFTypeRef?
    guard AXUIElementCopyAttributeValue(window, kAXPositionAttribute as CFString, &positionValue) == .success,
          AXUIElementCopyAttributeValue(window, kAXSizeAttribute as CFString, &sizeValue) == .success,
          let positionValue, CFGetTypeID(positionValue) == AXValueGetTypeID(),
          let sizeValue, CFGetTypeID(sizeValue) == AXValueGetTypeID() else { return nil }
    var position = CGPoint.zero, size = CGSize.zero
    guard AXValueGetValue(positionValue as! AXValue, .cgPoint, &position),
          AXValueGetValue(sizeValue as! AXValue, .cgSize, &size),
          position.x.isFinite, position.y.isFinite, size.width.isFinite, size.height.isFinite,
          size.width > 0, size.height > 0 else { return nil }
    return CGRect(origin: position, size: size)
}

/// AppKit can report a window in another Space as main or focused while omitting it from AXWindows.
@MainActor
public func accessibleWindows(of application: AXUIElement) -> [AXUIElement]? {
    var list: CFTypeRef?
    let status = AXUIElementCopyAttributeValue(application, kAXWindowsAttribute as CFString, &list)
    let reported = status == .success ? list as? [AXUIElement] : nil
    var windows = reported ?? []
    for attribute in [kAXMainWindowAttribute, kAXFocusedWindowAttribute] {
        var value: CFTypeRef?
        guard AXUIElementCopyAttributeValue(application, attribute as CFString, &value) == .success,
              let value, CFGetTypeID(value) == AXUIElementGetTypeID(),
              !windows.contains(where: { CFEqual($0, value) }) else { continue }
        let window = value as! AXUIElement
        windows.append(window)
    }
    return reported == nil && windows.isEmpty ? nil : windows
}
