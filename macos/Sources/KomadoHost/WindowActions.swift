import ApplicationServices
import KomadoCore
import ScreenCaptureKit

/// Match the selected ScreenCaptureKit window to one unambiguous AX window.
@MainActor
enum WindowActions {
    static func perform(_ action: WindowAction, window: SCWindow, windows: [SCWindow]) -> Bool {
        guard let element = element(for: window, among: windows) else { return false }
        switch action {
        case .minimize, .restore:
            return AXUIElementSetAttributeValue(element, kAXMinimizedAttribute as CFString,
                                                action == .minimize ? kCFBooleanTrue : kCFBooleanFalse) == .success
        case .close:
            var value: CFTypeRef?
            guard AXUIElementCopyAttributeValue(element, kAXCloseButtonAttribute as CFString, &value) == .success,
                  let value, CFGetTypeID(value) == AXUIElementGetTypeID() else { return false }
            return AXUIElementPerformAction(value as! AXUIElement, kAXPressAction as CFString) == .success
        }
    }

    static func element(for window: SCWindow, among windows: [SCWindow]) -> AXUIElement? {
        guard let pid = window.owningApplication?.processID, pid > 0,
              let elements = accessibleWindows(of: AXUIElementCreateApplication(pid)) else { return nil }
        let sameFrame = windows.filter { $0.owningApplication?.processID == pid && $0.frame == window.frame }
        let matches = elements.filter { accessibleWindowBounds(of: $0) == window.frame }
        guard sameFrame.contains(where: { $0.windowID == window.windowID }), !matches.isEmpty else { return nil }
        if sameFrame.count == 1, matches.count == 1 { return matches[0] }

        // Same-sized windows in different Spaces may share a frame. Use the title only to break a tie.
        guard let title = window.title, !title.isEmpty, sameFrame.filter({ $0.title == title }).count == 1 else { return nil }
        let titled = matches.filter {
            var value: CFTypeRef?
            return AXUIElementCopyAttributeValue($0, kAXTitleAttribute as CFString, &value) == .success && value as? String == title
        }
        return titled.count == 1 ? titled[0] : nil
    }
}
