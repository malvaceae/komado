import AppKit
import ApplicationServices
import KomadoCore
import ScreenCaptureKit

@MainActor
enum FocusedWindow {
    static func bringOnScreen(_ window: SCWindow, windows: [SCWindow]) async throws -> SCWindow? {
        guard let pid = window.owningApplication?.processID else { return nil }
        let application = AXUIElementCreateApplication(pid)
        let element = WindowActions.element(for: window, among: windows)
        if let element, !raise(element, in: application) { return nil }
        if window.isOnScreen, element.map({ bounds(of: $0) == window.frame }) ?? true { return window }
        if element == nil {
            _ = NSRunningApplication(processIdentifier: pid)?.activate(options: [])
            WindowActions.selectFromWindowMenu(window, among: windows, application: application)
        }

        let deadline = ContinuousClock.now + .seconds(5)
        var raised = element != nil
        repeat {
            try Task.checkCancellation()
            let content = try await SCShareableContent.excludingDesktopWindows(true, onScreenWindowsOnly: false)
            guard let current = content.windows.first(where: { $0.windowID == window.windowID && $0.owningApplication?.processID == pid }) else { return nil }
            if current.isOnScreen, let focused = snapshot(), focused.processID == pid, focused.bounds == current.frame {
                return current
            }
            if !raised, let element = WindowActions.element(for: current, among: content.windows) {
                guard raise(element, in: application) else { return nil }
                raised = true
            }
            try await Task.sleep(for: .milliseconds(100))
        } while ContinuousClock.now < deadline
        return nil
    }

    private static func raise(_ window: AXUIElement, in application: AXUIElement) -> Bool {
        var minimized: CFTypeRef?
        if AXUIElementCopyAttributeValue(window, kAXMinimizedAttribute as CFString, &minimized) == .success,
           minimized as? Bool == true,
           AXUIElementSetAttributeValue(window, kAXMinimizedAttribute as CFString, kCFBooleanFalse) != .success { return false }
        _ = AXUIElementPerformAction(window, kAXRaiseAction as CFString)
        _ = AXUIElementSetAttributeValue(application, kAXFrontmostAttribute as CFString, kCFBooleanTrue)
        return true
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
        guard let bounds = bounds(of: focused as! AXUIElement),
              NSWorkspace.shared.frontmostApplication?.processIdentifier == app.processIdentifier else { return nil }
        return (app.processIdentifier, bounds)
    }

    // メニューとポップオーバーにはAXWindowがない場合がある。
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
