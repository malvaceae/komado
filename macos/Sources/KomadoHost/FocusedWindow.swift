import AppKit
import ApplicationServices
import KomadoCore
import ScreenCaptureKit

/// Refuse keyboard input if the foreground application's focused window is
/// unknown or centered on a display other than the one being shared.
@MainActor
enum FocusedWindow {
    /// Wait for the selected Window Server ID to appear on the active desktop before accepting input.
    static func bringOnScreen(_ window: SCWindow, windows: [SCWindow]) async throws -> SCWindow? {
        guard let pid = window.owningApplication?.processID else { return nil }
        guard let element = WindowActions.element(for: window, among: windows) else {
            return window.isOnScreen ? window : nil
        }
        if !window.isOnScreen {
            var minimized: CFTypeRef?
            if AXUIElementCopyAttributeValue(element, kAXMinimizedAttribute as CFString, &minimized) == .success,
               minimized as? Bool == true,
               AXUIElementSetAttributeValue(element, kAXMinimizedAttribute as CFString, kCFBooleanFalse) != .success { return nil }
        }
        let raised = AXUIElementPerformAction(element, kAXRaiseAction as CFString)
        if raised == .success || !window.isOnScreen {
            let app = AXUIElementCreateApplication(pid)
            _ = AXUIElementSetAttributeValue(app, kAXFrontmostAttribute as CFString, kCFBooleanTrue)
        }
        if window.isOnScreen { return window }

        let deadline = ContinuousClock.now + .seconds(5)
        repeat {
            try Task.checkCancellation()
            let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: true)
            if let visible = content.windows.first(where: { $0.windowID == window.windowID && $0.owningApplication?.processID == pid }),
               let focused = snapshot(), focused.processID == pid, focused.bounds == visible.frame {
                return visible
            }
            try await Task.sleep(for: .milliseconds(100))
        } while ContinuousClock.now < deadline
        return nil
    }

    static func isOnDisplay(_ bounds: CGRect) -> Bool {
        guard let focused = snapshot() else { return false }
        return bounds.contains(CGPoint(x: focused.bounds.midX, y: focused.bounds.midY))
    }

    static func snapshot() -> (processID: Int32, bounds: CGRect)? {
        guard let app = NSWorkspace.shared.frontmostApplication else { return nil }
        let element = AXUIElementCreateApplication(app.processIdentifier)
        var focused: CFTypeRef?
        guard AXUIElementCopyAttributeValue(element, kAXFocusedWindowAttribute as CFString, &focused) == .success,
              let focused, CFGetTypeID(focused) == AXUIElementGetTypeID() else { return nil }
        guard let bounds = bounds(of: focused as! AXUIElement) else { return nil }
        return (app.processIdentifier, bounds)
    }

    /// Menus and popovers do not necessarily expose an AXWindow.
    static func processID(at point: CGPoint) -> Int32? {
        guard point.x.isFinite, point.y.isFinite, Float(point.x).isFinite, Float(point.y).isFinite else { return nil }
        var element: AXUIElement?
        guard AXUIElementCopyElementAtPosition(AXUIElementCreateSystemWide(), Float(point.x), Float(point.y), &element) == .success,
              let element else { return nil }
        var hitPID: pid_t = 0
        guard AXUIElementGetPid(element, &hitPID) == .success, hitPID > 0 else { return nil }
        return hitPID
    }

    static func bounds(of window: AXUIElement) -> CGRect? {
        accessibleWindowBounds(of: window)
    }
}
